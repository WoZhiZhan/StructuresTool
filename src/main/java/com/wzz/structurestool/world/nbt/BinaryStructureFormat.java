package com.wzz.structurestool.world.nbt;

import com.wzz.structurestool.Structurestool;
import net.minecraft.nbt.*;
import org.slf4j.Logger;

import java.io.*;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.ForkJoinPool;
import java.util.stream.Stream;

public class BinaryStructureFormat {
    private static final int FORMAT_VERSION = 1;
    private static final int MAGIC_NUMBER = 0x53545243; // "STRC"
    private static final Logger LOGGER = Structurestool.LOGGER;

    // 写入二进制结构
    public static void writeBinaryStructure(Path binaryFile, CompoundTag nbt) throws IOException {
        try (DataOutputStream dos = new DataOutputStream(new BufferedOutputStream(new FileOutputStream(binaryFile.toFile())))) {
            // 文件头
            dos.writeInt(MAGIC_NUMBER);
            dos.writeInt(FORMAT_VERSION);

            // 尺寸
            ListTag sizeList = nbt.getList("size", 3);
            int sizeX = sizeList.getInt(0);
            int sizeY = sizeList.getInt(1);
            int sizeZ = sizeList.getInt(2);
            dos.writeInt(sizeX);
            dos.writeInt(sizeY);
            dos.writeInt(sizeZ);

            // palette
            ListTag palette = nbt.getList("palette", 10);
            dos.writeShort(palette.size());
            for (int i = 0; i < palette.size(); i++) {
                CompoundTag state = palette.getCompound(i);
                dos.writeUTF(state.getString("Name"));
                CompoundTag props = state.getCompound("Properties");
                dos.writeShort(props.size());
                for (String key : props.getAllKeys()) {
                    dos.writeUTF(key);
                    dos.writeUTF(props.getString(key));
                }
            }

            // blocks（RLE压缩）
            ListTag blocks = nbt.getList("blocks", 10);
            dos.writeInt(blocks.size());
            int lastState = -1, runLen = 0;
            for (int i = 0; i < blocks.size(); i++) {
                int state = blocks.getCompound(i).getInt("state");
                if (i < 10) LOGGER.debug("block #{} state={}", i, state);
                if (state == lastState) {
                    runLen++;
                } else {
                    if (runLen > 0) {
                        dos.writeShort((short) lastState);
                        dos.writeInt(runLen);
                    }
                    lastState = state;
                    runLen = 1;
                }
            }
            if (runLen > 0) {
                dos.writeShort((short) lastState);
                dos.writeInt(runLen);
            }
            dos.writeShort((short) -1); // 结束标记

            // entities（可选）
            if (nbt.contains("entities")) {
                ListTag entities = nbt.getList("entities", 10);
                dos.writeShort(entities.size());
                for (int i = 0; i < entities.size(); i++) {
                    CompoundTag entity = entities.getCompound(i);
                    ListTag pos = entity.getList("pos", 6);
                    dos.writeDouble(pos.getDouble(0));
                    dos.writeDouble(pos.getDouble(1));
                    dos.writeDouble(pos.getDouble(2));
                    dos.writeUTF(entity.getString("id"));
                    CompoundTag nbtData = entity.getCompound("nbt");
                    byte[] nbtBytes = serializeNBT(nbtData);
                    dos.writeInt(nbtBytes.length);
                    dos.write(nbtBytes);
                }
            } else {
                dos.writeShort(0);
            }
        }
    }

    public static void convertAllNBTToBinary(Path nbtDirectory, Path binaryDirectory, int threadCount) {
        try {
            Files.createDirectories(binaryDirectory);
        } catch (IOException e) {
            LOGGER.error("Failed to create output directory: {}", binaryDirectory, e);
            return;
        }
        try (Stream<Path> paths = Files.walk(nbtDirectory)) {
            List<Path> nbtFiles = paths
                    .filter(path -> path.toString().endsWith(".nbt"))
                    .filter(path -> !path.getFileName().toString().contains("main")) // 跳过头文件
                    .toList();

            ForkJoinPool customThreadPool = new ForkJoinPool(threadCount);
            try {
                customThreadPool.submit(() ->
                        nbtFiles.parallelStream().forEach(nbtFile -> {
                            try {
                                CompoundTag nbt = NbtIo.readCompressed(nbtFile.toFile());
                                String fileName = nbtFile.getFileName().toString();
                                String binaryFileName = fileName.replace(".nbt", ".strc");
                                Path binaryFile = binaryDirectory.resolve(binaryFileName);
                                writeBinaryStructure(binaryFile, nbt);
                                LOGGER.info("Converted: " + fileName);
                            } catch (Exception e) {
                                LOGGER.error("Failed to convert: " + nbtFile, e);
                            }
                        })
                ).get();
            } finally {
                customThreadPool.shutdown();
            }
        } catch (Exception e) {
            LOGGER.error("Batch conversion failed", e);
        }
    }

    // 读取二进制结构
    public static CompoundTag readBinaryStructure(Path binaryFile) throws IOException {
        try (DataInputStream dis = new DataInputStream(new BufferedInputStream(new FileInputStream(binaryFile.toFile())))) {
            return readBinaryStructure(dis);
        }
    }

    public static CompoundTag readBinaryStructure(DataInputStream dis) throws IOException {

        // 文件头
        int magic = dis.readInt();
        if (magic != MAGIC_NUMBER) throw new IOException("Magic number mismatch");
        int version = dis.readInt();
        if (version != FORMAT_VERSION) throw new IOException("Version mismatch");

        // 尺寸
        int sizeX = dis.readInt();
        int sizeY = dis.readInt();
        int sizeZ = dis.readInt();

        // palette
        short paletteSize = dis.readShort();
        ListTag palette = new ListTag();
        for (int i = 0; i < paletteSize; i++) {
            CompoundTag state = new CompoundTag();
            state.putString("Name", dis.readUTF());
            short propCount = dis.readShort();
            if (propCount > 0) {
                CompoundTag props = new CompoundTag();
                for (int j = 0; j < propCount; j++) {
                    props.putString(dis.readUTF(), dis.readUTF());
                }
                state.put("Properties", props);
            }
            palette.add(state);
        }

        // blocks（RLE解压）
        int blockCount = dis.readInt();
        ListTag blocks = new ListTag();
        int currentIndex = 0;
        while (true) {
            short state = dis.readShort();
            if (state == -1) break;
            int runLen = dis.readInt();
            for (int i = 0; i < runLen; i++) {
                CompoundTag block = new CompoundTag();
                block.putInt("state", state);
                int z = currentIndex % sizeZ;
                int y = (currentIndex / sizeZ) % sizeY;
                int x = currentIndex / (sizeZ * sizeY);
                ListTag pos = new ListTag();
                pos.add(IntTag.valueOf(x));
                pos.add(IntTag.valueOf(y));
                pos.add(IntTag.valueOf(z));
                block.put("pos", pos);
                blocks.add(block);
                currentIndex++;
            }
        }
        if (currentIndex != blockCount) throw new IOException("Block count mismatch!");

        // entities（可选）
        ListTag entities = new ListTag();
        short entityCount = dis.readShort();
        for (int i = 0; i < entityCount; i++) {
            CompoundTag entity = new CompoundTag();
            ListTag pos = new ListTag();
            pos.add(DoubleTag.valueOf(dis.readDouble()));
            pos.add(DoubleTag.valueOf(dis.readDouble()));
            pos.add(DoubleTag.valueOf(dis.readDouble()));
            entity.put("pos", pos);
            entity.putString("id", dis.readUTF());
            int nbtLen = dis.readInt();
            byte[] nbtBytes = new byte[nbtLen];
            dis.readFully(nbtBytes);
            entity.put("nbt", deserializeNBT(nbtBytes));
            entities.add(entity);
        }

        // 组装NBT
        CompoundTag result = new CompoundTag();
        ListTag sizeList = new ListTag();
        sizeList.add(IntTag.valueOf(sizeX));
        sizeList.add(IntTag.valueOf(sizeY));
        sizeList.add(IntTag.valueOf(sizeZ));
        result.put("size", sizeList);
        result.put("palette", palette);
        result.put("blocks", blocks);
        if (!entities.isEmpty()) result.put("entities", entities);
        return result;

    }

    // NBT序列化/反序列化
    private static byte[] serializeNBT(CompoundTag nbt) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (DataOutputStream dos = new DataOutputStream(baos)) {
            NbtIo.write(nbt, dos);
        }
        return baos.toByteArray();
    }

    private static CompoundTag deserializeNBT(byte[] data) throws IOException {
        ByteArrayInputStream bais = new ByteArrayInputStream(data);
        try (DataInputStream dis = new DataInputStream(bais)) {
            return NbtIo.read(dis);
        }
    }
}
