package com.wzz.structurestool.world.nbt;

import com.wzz.structurestool.Structurestool;
import net.minecraft.nbt.*;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplateManager;

import java.io.*;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.zip.GZIPInputStream;

public class OptimizedNBTReader {

    private static final int BUFFER_SIZE = 65536;
    private static final int IO_THREADS = 8;
    private static final int PIPELINE_DEPTH = 30;

    private static final ExecutorService IO_EXECUTOR = new ThreadPoolExecutor(
            IO_THREADS,
            IO_THREADS,
            60L, TimeUnit.SECONDS,
            new LinkedBlockingQueue<>(200),
            r -> {
                Thread t = new Thread(r, "NBT-JAR-Loader");
                t.setDaemon(true);
                t.setPriority(Thread.MAX_PRIORITY);
                return t;
            },
            new ThreadPoolExecutor.CallerRunsPolicy()
    );

    public static CompoundTag readNBTFast(InputStream inputStream) throws IOException {
        try (DataInputStream dis = new DataInputStream(
                new BufferedInputStream(new GZIPInputStream(inputStream), BUFFER_SIZE))) {
            return (CompoundTag) readNBTTag(dis);
        } catch (IOException e) {
            Structurestool.LOGGER.warn("快速读取失败，使用标准方法");
            return NbtIo.readCompressed(inputStream);
        }
    }

    /**
     * 创建JAR资源流水线加载器
     */
    public static JarPipelineLoader createJarPipelineLoader(
            String basePath,
            String baseName,
            int xChunks,
            int yChunks,
            int zChunks,
            Class<?> resourceClass
    ) {
        return new JarPipelineLoader(
                basePath, baseName, xChunks, yChunks, zChunks,
                resourceClass::getResourceAsStream
        );
    }

    /**
     * 创建世界目录结构流水线加载器
     */
    public static JarPipelineLoader createWorldPipelineLoader(
            StructureTemplateManager manager,
            String namespace,
            String baseName,
            int xChunks,
            int yChunks,
            int zChunks
    ) {
        Function<String, InputStream> opener = entry -> {
            String cleanName = entry.endsWith(".nbt") ? entry.substring(0, entry.length() - 4) : entry;
            ResourceLocation id = new ResourceLocation(namespace, cleanName);
            Path path = manager.getPathToGeneratedStructure(id, ".nbt");
            if (!Files.exists(path)) {
                return null;
            }
            try {
                return Files.newInputStream(path);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        };
        return new JarPipelineLoader(null, baseName, xChunks, yChunks, zChunks, opener);
    }

    /**
     * 结构资源流水线加载器（支持 JAR 资源和世界目录 .nbt 文件）
     */
    public static class JarPipelineLoader implements AutoCloseable {
        private final List<String> allResourcePaths;
        private final Function<String, InputStream> streamOpener;
        private final BlockingQueue<LoadedNBT> readyQueue;

        private final AtomicInteger nextLoadIndex = new AtomicInteger(0);
        private final AtomicInteger loadedCount = new AtomicInteger(0);
        private final AtomicInteger failedCount = new AtomicInteger(0);

        private volatile boolean running = true;
        private final List<CompletableFuture<Void>> loaderTasks = new CopyOnWriteArrayList<>();

        public JarPipelineLoader(
                String basePath,
                String baseName,
                int xChunks,
                int yChunks,
                int zChunks,
                Function<String, InputStream> streamOpener
        ) {
            this.streamOpener = streamOpener;
            this.readyQueue = new LinkedBlockingQueue<>(PIPELINE_DEPTH);

            // 预先生成所有资源路径（按Y-X-Z顺序）
            this.allResourcePaths = generateResourcePaths(basePath, baseName, xChunks, yChunks, zChunks);

            Structurestool.LOGGER.info(
                    "初始化流水线加载器，共 {} 个NBT文件，流水线深度 {}",
                    allResourcePaths.size(), PIPELINE_DEPTH
            );

            // 启动多个加载任务
            startLoaderTasks();
        }

        private List<String> generateResourcePaths(
                String basePath,
                String baseName,
                int xChunks,
                int yChunks,
                int zChunks
        ) {
            List<String> paths = new ArrayList<>();

            // 按Y-X-Z顺序生成路径（从下往上，减少悬空方块更新）
            for (int y = 0; y < yChunks; y++) {
                for (int x = 0; x < xChunks; x++) {
                    for (int z = 0; z < zChunks; z++) {
                        String fileName = baseName + String.format("_part%02d%02d%02d.nbt", x, y, z);
                        String resourcePath = (basePath == null || basePath.isEmpty())
                                ? fileName
                                : basePath + "/" + fileName;
                        paths.add(resourcePath);
                    }
                }
            }

            return paths;
        }

        private void startLoaderTasks() {
            for (int i = 0; i < IO_THREADS; i++) {
                CompletableFuture<Void> task = CompletableFuture.runAsync(this::loaderLoop, IO_EXECUTOR);
                loaderTasks.add(task);
            }
        }

        private void loaderLoop() {
            while (running) {
                try {
                    int index = nextLoadIndex.getAndIncrement();

                    if (index >= allResourcePaths.size()) {
                        break;
                    }

                    String resourcePath = allResourcePaths.get(index);
                    LoadedNBT loaded = loadFromStream(resourcePath, index);

                    if (running) {
                        readyQueue.put(loaded);
                    }

                    int currentLoaded = loadedCount.get();
                    if (currentLoaded % 50 == 0) {
                        Structurestool.LOGGER.debug(
                                "流水线进度: {}/{}, 队列: {}, 失败: {}",
                                currentLoaded, allResourcePaths.size(),
                                readyQueue.size(), failedCount.get()
                        );
                    }

                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                } catch (Exception e) {
                    Structurestool.LOGGER.error("加载器循环异常", e);
                }
            }
        }

        private LoadedNBT loadFromStream(String resourcePath, int index) {
            try {
                InputStream inputStream = streamOpener.apply(resourcePath);

                if (inputStream == null) {
                    failedCount.incrementAndGet();
                    return new LoadedNBT(
                            resourcePath,
                            index,
                            null,
                            new FileNotFoundException("资源不存在: " + resourcePath)
                    );
                }

                CompoundTag tag;
                try (inputStream) {
                    tag = readNBTFast(inputStream);
                }

                loadedCount.incrementAndGet();
                return new LoadedNBT(resourcePath, index, tag, null);

            } catch (Exception e) {
                failedCount.incrementAndGet();
                Structurestool.LOGGER.error("加载结构资源失败: {}", resourcePath, e);
                return new LoadedNBT(resourcePath, index, null, e);
            }
        }

        public LoadedNBT getNext(long timeoutMs) {
            try {
                return readyQueue.poll(timeoutMs, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return null;
            }
        }

        public LoadedNBT getNextNonBlocking() {
            return readyQueue.poll();
        }

        public List<LoadedNBT> getNextBatch(int count, long timeoutMs) {
            List<LoadedNBT> batch = new ArrayList<>();
            long deadline = System.currentTimeMillis() + timeoutMs;

            for (int i = 0; i < count; i++) {
                long remainingTime = deadline - System.currentTimeMillis();
                if (remainingTime <= 0) break;

                LoadedNBT nbt = getNext(remainingTime);
                if (nbt == null) break;

                batch.add(nbt);
            }

            return batch;
        }

        public boolean hasMore() {
            return loadedCount.get() + failedCount.get() < allResourcePaths.size() || !readyQueue.isEmpty();
        }

        public int getTotalCount() {
            return allResourcePaths.size();
        }

        public LoaderStats getStats() {
            return new LoaderStats(
                    loadedCount.get(),
                    failedCount.get(),
                    allResourcePaths.size(),
                    readyQueue.size()
            );
        }

        @Override
        public void close() {
            running = false;

            for (CompletableFuture<Void> task : loaderTasks) {
                task.cancel(true);
            }

            readyQueue.clear();

            Structurestool.LOGGER.info(
                    "流水线加载器关闭，最终统计: {}",
                    getStats()
            );
        }
    }

    /**
     * 已加载的NBT数据
     */
    public static class LoadedNBT {
        public final String resourcePath;
        public final int index;
        public final CompoundTag tag;
        public final Exception error;
        public final ChunkCoord coord;

        public LoadedNBT(String resourcePath, int index, CompoundTag tag, Exception error) {
            this.resourcePath = resourcePath;
            this.index = index;
            this.tag = tag;
            this.error = error;
            this.coord = parseCoordFromPath(resourcePath);
        }

        private ChunkCoord parseCoordFromPath(String path) {
            try {
                // 从 ".../baseName_part010203.nbt" 或 "baseName_part010203.nbt" 提取坐标
                int partIndex = path.lastIndexOf("_part");
                if (partIndex == -1) return null;

                String coordStr = path.substring(partIndex + 5, path.length() - 4);
                int x = Integer.parseInt(coordStr.substring(0, 2));
                int y = Integer.parseInt(coordStr.substring(2, 4));
                int z = Integer.parseInt(coordStr.substring(4, 6));

                return new ChunkCoord(x, y, z);
            } catch (Exception e) {
                return null;
            }
        }

        public boolean isSuccess() {
            return tag != null && error == null;
        }

        public String getFileName() {
            int idx = resourcePath.lastIndexOf('/');
            return idx >= 0 ? resourcePath.substring(idx + 1) : resourcePath;
        }
    }

    /**
     * 分块坐标
     */
    public static class ChunkCoord {
        public final int x, y, z;

        public ChunkCoord(int x, int y, int z) {
            this.x = x;
            this.y = y;
            this.z = z;
        }

        @Override
        public String toString() {
            return String.format("[%d,%d,%d]", x, y, z);
        }
    }

    /**
     * 加载器统计信息
     */
    public static class LoaderStats {
        public final int loaded;
        public final int failed;
        public final int total;
        public final int queueSize;

        public LoaderStats(int loaded, int failed, int total, int queueSize) {
            this.loaded = loaded;
            this.failed = failed;
            this.total = total;
            this.queueSize = queueSize;
        }

        public int getProcessed() {
            return loaded + failed;
        }

        public int getProgress() {
            return total == 0 ? 100 : (getProcessed() * 100 / total);
        }

        @Override
        public String toString() {
            return String.format(
                    "进度: %d%% (%d/%d), 成功: %d, 失败: %d, 队列: %d",
                    getProgress(), getProcessed(), total, loaded, failed, queueSize
            );
        }
    }

    // ==================== NBT解析（核心）====================

    private static Tag readNBTTag(DataInputStream dis) throws IOException {
        byte type = dis.readByte();
        if (type == 0) return EndTag.INSTANCE;
        dis.readUTF();
        return readNBTPayload(dis, type);
    }

    private static Tag readNBTPayload(DataInputStream dis, byte type) throws IOException {
        return switch (type) {
            case 1 -> ByteTag.valueOf(dis.readByte());
            case 2 -> ShortTag.valueOf(dis.readShort());
            case 3 -> IntTag.valueOf(dis.readInt());
            case 4 -> LongTag.valueOf(dis.readLong());
            case 5 -> FloatTag.valueOf(dis.readFloat());
            case 6 -> DoubleTag.valueOf(dis.readDouble());
            case 7 -> new ByteArrayTag(readByteArrayFast(dis));
            case 8 -> StringTag.valueOf(dis.readUTF());
            case 9 -> readListTag(dis);
            case 10 -> readCompoundTag(dis);
            case 11 -> new IntArrayTag(readIntArray(dis));
            case 12 -> new LongArrayTag(readLongArray(dis));
            default -> throw new IOException("未知NBT标签类型: " + type);
        };
    }

    private static CompoundTag readCompoundTag(DataInputStream dis) throws IOException {
        CompoundTag compound = new CompoundTag();
        while (true) {
            byte type = dis.readByte();
            if (type == 0) break;
            String name = dis.readUTF();
            Tag value = readNBTPayload(dis, type);
            compound.put(name, value);
        }
        return compound;
    }

    private static ListTag readListTag(DataInputStream dis) throws IOException {
        ListTag list = new ListTag();
        byte elementType = dis.readByte();
        int length = dis.readInt();

        for (int i = 0; i < length; i++) {
            list.add(readNBTPayload(dis, elementType));
        }
        return list;
    }

    private static byte[] readByteArrayFast(DataInputStream dis) throws IOException {
        int length = dis.readInt();
        byte[] array = new byte[length];
        dis.readFully(array);
        return array;
    }

    private static int[] readIntArray(DataInputStream dis) throws IOException {
        int length = dis.readInt();
        int[] array = new int[length];
        for (int i = 0; i < length; i++) {
            array[i] = dis.readInt();
        }
        return array;
    }

    private static long[] readLongArray(DataInputStream dis) throws IOException {
        int length = dis.readInt();
        long[] array = new long[length];
        for (int i = 0; i < length; i++) {
            array[i] = dis.readLong();
        }
        return array;
    }

    public static void shutdown() {
        IO_EXECUTOR.shutdown();
        try {
            if (!IO_EXECUTOR.awaitTermination(5, TimeUnit.SECONDS)) {
                IO_EXECUTOR.shutdownNow();
            }
        } catch (InterruptedException e) {
            IO_EXECUTOR.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }
}
