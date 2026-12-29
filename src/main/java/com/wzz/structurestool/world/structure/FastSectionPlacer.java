package com.wzz.structurestool.world.structure;

import com.wzz.structurestool.Structurestool;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.DoubleTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.ThreadedLevelLightEngine;
import net.minecraft.util.RandomSource;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.MobSpawnType;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.EntityBlock;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.RandomizableContainerBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructurePlaceSettings;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplate;
import net.minecraft.world.phys.Vec3;

import java.util.*;

/**
 * 流水线式高速结构放置器（边放边收尾，恒定低内存）。
 * 所有 public 方法必须在【主线程】调用。
 */
public class FastSectionPlacer {

    private static final int FINISH_CHUNKS_PER_TICK = 16;

    private final ServerLevel level;
    private final StructurePlaceSettings settings;
    private final RandomSource random;
    private final BlockPos targetPos;
    private final int chunkSize;

    private final int minBuildHeight;
    private final int maxBuildHeight;

    private final Map<Long, Integer> remainingPartsPerChunk = new HashMap<>();
    private final Set<Long> finishedChunks = new HashSet<>();
    private final Map<Long, LevelChunk> chunkCache = new HashMap<>();

    private final List<DeferredBE> deferredBlockEntities = new ArrayList<>();
    private final List<CompoundTag> deferredEntities = new ArrayList<>();

    private record DeferredBE(BlockPos pos, CompoundTag nbt) {}

    public FastSectionPlacer(ServerLevel level, StructurePlaceSettings settings,
                             RandomSource random, BlockPos targetPos, int chunkSize) {
        this.level = level;
        this.settings = settings;
        this.random = random;
        this.targetPos = targetPos;
        this.chunkSize = chunkSize;
        this.minBuildHeight = level.getMinBuildHeight();
        this.maxBuildHeight = level.getMaxBuildHeight();
    }

    public void precomputeCoverage(int xChunks, int yChunks, int zChunks) {
        for (int px = 0; px < xChunks; px++) {
            for (int pz = 0; pz < zChunks; pz++) {
                for (long chunkKey : mcChunksForPart(px, pz)) {
                    remainingPartsPerChunk.merge(chunkKey, yChunks, Integer::sum);
                }
            }
        }
    }

    private Set<Long> mcChunksForPart(int px, int pz) {
        int lx0 = px * chunkSize;
        int lz0 = pz * chunkSize;
        int lx1 = lx0 + chunkSize - 1;
        int lz1 = lz0 + chunkSize - 1;

        int minWx = Integer.MAX_VALUE, minWz = Integer.MAX_VALUE;
        int maxWx = Integer.MIN_VALUE, maxWz = Integer.MIN_VALUE;
        int[][] corners = {{lx0, lz0}, {lx1, lz0}, {lx0, lz1}, {lx1, lz1}};
        for (int[] c : corners) {
            BlockPos local = new BlockPos(c[0], 0, c[1]);
            BlockPos world = StructureTemplate
                    .calculateRelativePosition(settings, local).offset(targetPos);
            minWx = Math.min(minWx, world.getX());
            maxWx = Math.max(maxWx, world.getX());
            minWz = Math.min(minWz, world.getZ());
            maxWz = Math.max(maxWz, world.getZ());
        }

        Set<Long> result = new HashSet<>();
        int cx0 = SectionPos.blockToSectionCoord(minWx);
        int cx1 = SectionPos.blockToSectionCoord(maxWx);
        int cz0 = SectionPos.blockToSectionCoord(minWz);
        int cz1 = SectionPos.blockToSectionCoord(maxWz);
        for (int cx = cx0; cx <= cx1; cx++) {
            for (int cz = cz0; cz <= cz1; cz++) {
                result.add(ChunkPos.asLong(cx, cz));
            }
        }
        return result;
    }

    public int placeTemplate(StructureTemplate template, BlockPos placePos) {
        List<StructureTemplate.Palette> palettes = StructureTemplateAccess.getPalettes(template);
        if (palettes.isEmpty()) return 0;

        List<StructureTemplate.StructureBlockInfo> blocks =
                settings.getRandomPalette(palettes, placePos).blocks();

        Set<Long> touched = new HashSet<>();
        int placed = 0;

        for (StructureTemplate.StructureBlockInfo info : blocks) {
            BlockPos worldPos = StructureTemplate
                    .calculateRelativePosition(settings, info.pos())
                    .offset(placePos);

            int y = worldPos.getY();
            if (y < minBuildHeight || y >= maxBuildHeight) continue;

            BlockState state = info.state()
                    .mirror(settings.getMirror())
                    .rotate(settings.getRotation());

            int cx = SectionPos.blockToSectionCoord(worldPos.getX());
            int cz = SectionPos.blockToSectionCoord(worldPos.getZ());
            long chunkKey = ChunkPos.asLong(cx, cz);
            touched.add(chunkKey);

            LevelChunk chunk = chunkCache.get(chunkKey);
            if (chunk == null) {
                chunk = level.getChunk(cx, cz);
                chunkCache.put(chunkKey, chunk);
            }

            int sectionIndex = chunk.getSectionIndex(y);
            if (sectionIndex < 0 || sectionIndex >= chunk.getSections().length) continue;
            LevelChunkSection section = chunk.getSection(sectionIndex);

            section.setBlockState(worldPos.getX() & 15, y & 15, worldPos.getZ() & 15, state, false);
            placed++;

            if (info.nbt() != null) {
                deferredBlockEntities.add(new DeferredBE(worldPos.immutable(), info.nbt().copy()));
            }
        }

        collectEntities(template, placePos);

        for (long chunkKey : touched) {
            Integer rem = remainingPartsPerChunk.get(chunkKey);
            if (rem == null) continue;
            rem -= 1;
            if (rem <= 0) {
                remainingPartsPerChunk.remove(chunkKey);
                finishChunkNow(chunkKey);
            } else {
                remainingPartsPerChunk.put(chunkKey, rem);
            }
        }

        return placed;
    }

    private void collectEntities(StructureTemplate template, BlockPos placePos) {
        try {
            List<StructureTemplate.StructureEntityInfo> list = StructureTemplateAccess.getEntityInfoList(template);
            if (list == null || list.isEmpty()) return;

            for (StructureTemplate.StructureEntityInfo entityInfo : list) {
                Vec3 pos = StructureTemplate.transformedVec3d(settings, entityInfo.pos)
                        .add(Vec3.atLowerCornerOf(placePos));
                CompoundTag tag = entityInfo.nbt.copy();
                ListTag posTag = new ListTag();
                posTag.add(DoubleTag.valueOf(pos.x));
                posTag.add(DoubleTag.valueOf(pos.y));
                posTag.add(DoubleTag.valueOf(pos.z));
                tag.put("Pos", posTag);
                tag.remove("UUID");
                tag.putDouble("_fsp_x", pos.x);
                tag.putDouble("_fsp_y", pos.y);
                tag.putDouble("_fsp_z", pos.z);

                fixHangingEntity(tag, placePos);

                deferredEntities.add(tag);
            }
        } catch (Exception e) {
            Structurestool.LOGGER.error("收集结构实体失败", e);
        }
    }

    private void fixHangingEntity(CompoundTag tag, BlockPos placePos) {
        if (!tag.contains("TileX") || !tag.contains("TileY") || !tag.contains("TileZ")) {
            return;
        }
        BlockPos localTile = new BlockPos(
                tag.getInt("TileX"), tag.getInt("TileY"), tag.getInt("TileZ"));
        BlockPos worldTile = StructureTemplate
                .calculateRelativePosition(settings, localTile)
                .offset(placePos);
        tag.putInt("TileX", worldTile.getX());
        tag.putInt("TileY", worldTile.getY());
        tag.putInt("TileZ", worldTile.getZ());

        if (tag.contains("facing")) {
            net.minecraft.core.Direction dir =
                    net.minecraft.core.Direction.from3DDataValue(tag.getInt("facing"));
            dir = applyDirectionTransform(dir);
            tag.putInt("facing", dir.get3DDataValue());
        } else if (tag.contains("Facing")) {
            net.minecraft.core.Direction dir =
                    net.minecraft.core.Direction.from2DDataValue(tag.getByte("Facing"));
            dir = applyDirectionTransform(dir);
            tag.putByte("Facing", (byte) dir.get2DDataValue());
        }
    }

    private net.minecraft.core.Direction applyDirectionTransform(net.minecraft.core.Direction dir) {
        dir = settings.getMirror().mirror(dir);
        dir = settings.getRotation().rotate(dir);
        return dir;
    }

    private void finishChunkNow(long chunkKey) {
        if (!finishedChunks.add(chunkKey)) return;

        LevelChunk chunk = chunkCache.get(chunkKey);
        if (chunk == null) {
            ChunkPos tmp = new ChunkPos(chunkKey);
            chunk = level.getChunk(tmp.x, tmp.z);
        }

        ChunkPos cp = chunk.getPos();

        Heightmap.primeHeightmaps(chunk, EnumSet.of(
                Heightmap.Types.MOTION_BLOCKING,
                Heightmap.Types.MOTION_BLOCKING_NO_LEAVES,
                Heightmap.Types.OCEAN_FLOOR,
                Heightmap.Types.WORLD_SURFACE
        ));
        chunk.setUnsaved(true);

        ThreadedLevelLightEngine lightEngine = level.getChunkSource().getLightEngine();
        LevelChunkSection[] sections = chunk.getSections();
        for (int i = 0; i < sections.length; i++) {
            boolean hasOnlyAir = sections[i].hasOnlyAir();
            int sectionY = level.getSectionYFromSectionIndex(i);
            lightEngine.updateSectionStatus(SectionPos.of(cp, sectionY), hasOnlyAir);
        }
        lightEngine.propagateLightSources(cp);

        net.minecraft.server.level.ChunkMap chunkMap = level.getChunkSource().chunkMap;
        ClientboundLevelChunkWithLightPacket packet =
                new ClientboundLevelChunkWithLightPacket(chunk, lightEngine, null, null);
        for (ServerPlayer player : chunkMap.getPlayers(cp, false)) {
            player.connection.send(packet);
        }

        chunkCache.remove(chunkKey);
    }

    public void finalizeAll() {
        loadBlockEntities();
        addEntities();

        List<Long> remaining = new ArrayList<>(remainingPartsPerChunk.keySet());
        remainingPartsPerChunk.clear();
        for (long key : remaining) {
            finishChunkNow(key);
        }

        level.getChunkSource().getLightEngine().tryScheduleUpdate();
    }

    private void loadBlockEntities() {
        for (DeferredBE be : deferredBlockEntities) {
            try {
                int cx = SectionPos.blockToSectionCoord(be.pos().getX());
                int cz = SectionPos.blockToSectionCoord(be.pos().getZ());
                LevelChunk chunk = level.getChunk(cx, cz);

                BlockState state = chunk.getBlockState(be.pos());
                if (!state.hasBlockEntity()) continue;

                BlockEntity blockEntity = chunk.getBlockEntity(be.pos(), LevelChunk.EntityCreationType.CHECK);
                if (blockEntity == null) {
                    blockEntity = ((EntityBlock) state.getBlock()).newBlockEntity(be.pos(), state);
                    if (blockEntity != null) chunk.addAndRegisterBlockEntity(blockEntity);
                }
                if (blockEntity != null) {
                    if (blockEntity instanceof RandomizableContainerBlockEntity) {
                        be.nbt().putLong("LootTableSeed", random.nextLong());
                    }
                    blockEntity.load(be.nbt());
                    blockEntity.setChanged();
                }
            } catch (Exception e) {
                Structurestool.LOGGER.error("加载方块实体失败: {}", be.pos(), e);
            }
        }
        deferredBlockEntities.clear();
    }

    private void addEntities() {
        for (CompoundTag tag : deferredEntities) {
            try {
                double x = tag.getDouble("_fsp_x");
                double y = tag.getDouble("_fsp_y");
                double z = tag.getDouble("_fsp_z");
                tag.remove("_fsp_x");
                tag.remove("_fsp_y");
                tag.remove("_fsp_z");

                boolean isHanging = tag.contains("TileX")
                        && tag.contains("TileY") && tag.contains("TileZ");

                EntityType.create(tag, level).ifPresent(entity -> {
                    if (!isHanging) {
                        float yaw = entity.rotate(settings.getRotation());
                        yaw += entity.mirror(settings.getMirror()) - entity.getYRot();
                        entity.moveTo(x, y, z, yaw, entity.getXRot());
                        if (settings.shouldFinalizeEntities() && entity instanceof Mob mob) {
                            mob.finalizeSpawn(level,
                                    level.getCurrentDifficultyAt(BlockPos.containing(x, y, z)),
                                    MobSpawnType.STRUCTURE, null, tag);
                        }
                    }
                    level.addFreshEntityWithPassengers(entity);
                });
            } catch (Exception e) {
                Structurestool.LOGGER.error("添加结构实体失败", e);
            }
        }
        deferredEntities.clear();
    }
}
