package com.wzz.structurestool.world.structure;

import com.wzz.structurestool.Structurestool;
import com.wzz.structurestool.world.nbt.OptimizedNBTReader;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.MemoryReserve;
import net.minecraft.util.RandomSource;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.block.Mirror;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructurePlaceSettings;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplate;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplateManager;
import net.minecraft.world.phys.AABB;

import java.io.*;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

public class StructureLoader {
    private static final int PROGRESS_UPDATE_INTERVAL = 30;
    private static final double MEMORY_WARNING_THRESHOLD = 0.910;
    private static final int MEMORY_CHECK_INTERVAL = 80;

    public static volatile boolean useConcurrentMode = true;

    private static final Map<UUID, LoadTask> activeLoads = new ConcurrentHashMap<>();
    private static final ExecutorService SHARED_EXECUTOR = createSharedExecutor();

    private static ExecutorService createSharedExecutor() {
        int processors = Runtime.getRuntime().availableProcessors();
        int maxThreads = Math.max(12, processors * 3);

        return new ThreadPoolExecutor(
                maxThreads,
                maxThreads,
                60L, TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(5000),
                r -> {
                    Thread t = new Thread(r, "StructureLoader-Worker");
                    t.setDaemon(true);
                    t.setPriority(Thread.NORM_PRIORITY);
                    return t;
                },
                new ThreadPoolExecutor.CallerRunsPolicy()
        );
    }

    public static boolean beginLoading(ServerLevel level, Player player, String baseName, BlockPos targetPos, boolean isJar) {
        return beginLoading(level, player, baseName, targetPos, Rotation.NONE, null, isJar, false);
    }

    public static boolean beginLoading(ServerLevel level, Player player, String baseName, BlockPos targetPos, boolean isJar, boolean useOld) {
        return beginLoading(level, player, baseName, targetPos, Rotation.NONE, null, isJar, useOld);
    }

    public static boolean beginLoading(ServerLevel level, Player player, String baseName, BlockPos targetPos, Rotation rotation, BlockPos rotationPivot, boolean isJar) {
        return beginLoading(level, player, baseName, targetPos, rotation, rotationPivot, isJar, false);
    }

    public static boolean beginLoading(ServerLevel level, Player player, String baseName, BlockPos targetPos, Rotation rotation, BlockPos rotationPivot, boolean isJar, boolean useOld) {
        StructureTemplateManager manager = level.getStructureManager();
        try {
            CompoundTag metadata = loadMetadata(manager, baseName + "_main", isJar);
            int xChunks, yChunks, zChunks, chunkSize;

            if (!metadata.isEmpty() &&
                    metadata.contains("totalXChunks") &&
                    metadata.contains("totalYChunks") &&
                    metadata.contains("totalZChunks") &&
                    metadata.contains("chunkSize") &&
                    "multi_part_structure".equals(metadata.getString("type"))) {
                xChunks = metadata.getInt("totalXChunks");
                yChunks = metadata.getInt("totalYChunks");
                zChunks = metadata.getInt("totalZChunks");
                chunkSize = metadata.getInt("chunkSize");
            } else {
                chunkSize = 0;
                zChunks = 0;
                xChunks = 0;
                yChunks = 0;
            }

            if (xChunks <= 0 || yChunks <= 0 || zChunks <= 0 || chunkSize <= 0) {
                if (player != null) {
                    player.displayClientMessage(Component.literal("§c未找到结构元数据或结构为空: " + baseName), false);
                }
                return false;
            }

            boolean concurrent = useConcurrentMode || useOld || player == null;
            if (concurrent) {
                LoadTask task = new LoadTask(level, player, baseName, targetPos, rotation, rotationPivot, xChunks, yChunks, zChunks, chunkSize, isJar);
                UUID taskId = UUID.randomUUID();
                activeLoads.put(taskId, task);
                SHARED_EXECUTOR.execute(() -> {
                    task.run();
                    activeLoads.remove(taskId);
                });
            } else {
                new DynamicStructureLoader(
                        level, player, baseName, targetPos, rotation, rotationPivot,
                        xChunks, yChunks, zChunks, chunkSize, isJar,
                        DynamicStructureLoader.LoaderConfig.DEFAULT_LOAD_RADIUS
                );
            }

            if (player != null) {
                if (concurrent) {
                    player.displayClientMessage(Component.literal("§a分块结构加载中...（并发模式）"), false);
                } else {
                    player.displayClientMessage(Component.literal("§a当前为动态加载模式，靠近区块自动加载（全部生成完毕会有提示）"), false);
                }
            }
            return true;
        } catch (Exception e) {
            if (player != null) {
                player.displayClientMessage(Component.literal("§c加载失败: " + e.getMessage()), false);
            }
            Structurestool.LOGGER.error("结构加载失败", e);
            return false;
        }
    }

    public static CompoundTag loadMetadata(StructureTemplateManager manager, String name, Player player) {
        return loadMetadata(manager, name, false);
    }

    public static CompoundTag loadMetadata(StructureTemplateManager manager, String name, boolean isJar) {
        if (isJar) {
            CompoundTag jarData = tryLoadFromJar(name);
            if (jarData != null) {
                return jarData;
            }
            if (manager != null) {
                CompoundTag worldData = tryLoadFromWorld(manager, name);
                if (worldData != null) {
                    return worldData;
                }
            }
        } else {
            if (manager != null) {
                CompoundTag worldData = tryLoadFromWorld(manager, name);
                if (worldData != null) {
                    return worldData;
                }
            }
            CompoundTag jarData = tryLoadFromJar(name);
            if (jarData != null) {
                return jarData;
            }
        }

        return new CompoundTag();
    }

    private static CompoundTag tryLoadFromJar(String name) {
        ResourceLocation metaId = new ResourceLocation(Structurestool.MODID, name);
        String jarPath = "/data/" + metaId.getNamespace() + "/structures/" + metaId.getPath() + ".nbt";

        try (InputStream raw = StructureLoader.class.getResourceAsStream(jarPath)) {
            if (raw != null) {
                try (InputStream input = new BufferedInputStream(raw, 8192)) {
                    return OptimizedNBTReader.readNBTFast(input);
                }
            }
        } catch (IOException e) {
            Structurestool.LOGGER.error("从JAR加载失败: {}", jarPath, e);
        }
        return null;
    }

    private static CompoundTag tryLoadFromWorld(StructureTemplateManager manager, String name) {
        try {
            ResourceLocation metaId = new ResourceLocation(Structurestool.MODID, name);
            Path path = manager.getPathToGeneratedStructure(metaId, ".nbt");
            if (Files.exists(path)) {
                try (InputStream input = new BufferedInputStream(Files.newInputStream(path), 8192)) {
                    return OptimizedNBTReader.readNBTFast(input);
                }
            }
        } catch (IOException e) {
            Structurestool.LOGGER.error("从世界目录加载失败: {}", name, e);
        }
        return null;
    }

    public static void saveMetadata(StructureTemplateManager manager, String name, CompoundTag metadata) {
        try {
            String cleanName = name.endsWith(".nbt") ? name.substring(0, name.length() - 4) : name;
            ResourceLocation metaId = new ResourceLocation(Structurestool.MODID, cleanName);
            Path path = manager.getPathToGeneratedStructure(metaId, ".nbt");

            Files.createDirectories(path.getParent());
            try (OutputStream output = new BufferedOutputStream(Files.newOutputStream(path), 8192)) {
                NbtIo.writeCompressed(metadata, output);
            }
        } catch (IOException e) {
            Structurestool.LOGGER.error("保存元数据失败", e);
        }
    }

    public static boolean cancelLoading(UUID taskId) {
        LoadTask task = activeLoads.get(taskId);
        if (task != null) {
            task.cancel();
            return true;
        }
        return false;
    }

    // ==================== LoadTask 类（完全并发版本）====================
    public static class LoadTask implements Runnable {
        private final ServerLevel level;
        private final Player player;
        private final String baseName;
        private final BlockPos targetPos;
        private final Rotation rotation;
        private final BlockPos rotationPivot;
        private final int xChunks, yChunks, zChunks, chunkSize;
        private final boolean isJar;
        private volatile boolean cancelled = false;
        private final long startTime;
        private FastSectionPlacer fastPlacer;
        private final AtomicInteger savedTickCounter = new AtomicInteger(0);
        private final AtomicInteger enqueuedCount = new AtomicInteger(0);
        private final AtomicInteger placedCount = new AtomicInteger(0);

        private final AtomicInteger successCount = new AtomicInteger(0);
        private final AtomicInteger failCount = new AtomicInteger(0);

        private final LinkedBlockingQueue<PlaceTask> placeQueue =
                new LinkedBlockingQueue<>(computeQueueCapacity());

        private volatile boolean pipelineFinished = false;

        private OptimizedNBTReader.JarPipelineLoader nbtLoader;

        private record PlaceTask(StructureTemplate template, BlockPos placePos) {
        }

        private static final RandomSource STATIC_RANDOM = RandomSource.create(0);

        public LoadTask(ServerLevel level, Player player, String baseName, BlockPos targetPos,
                        Rotation rotation, BlockPos rotationPivot,
                        int xChunks, int yChunks, int zChunks, int chunkSize, boolean isJar) {
            this.level = level;
            this.player = player;
            this.baseName = baseName;
            this.targetPos = targetPos;
            this.rotation = rotation;
            this.rotationPivot = rotationPivot;
            this.xChunks = xChunks;
            this.yChunks = yChunks;
            this.zChunks = zChunks;
            this.chunkSize = chunkSize;
            this.isJar = isJar;
            this.startTime = System.currentTimeMillis();
        }

        private static final long EST_BYTES_PER_TEMPLATE = 20L * 1024 * 1024;
        private static final double QUEUE_HEAP_FRACTION = 0.15;
        private static final int QUEUE_MIN = 16;
        private static final int QUEUE_MAX = 256;

        public static int computeQueueCapacity() {
            long maxHeap = Runtime.getRuntime().maxMemory();
            long budget = (long) (maxHeap * QUEUE_HEAP_FRACTION);
            int cap = (int) (budget / EST_BYTES_PER_TEMPLATE);
            cap = Math.max(QUEUE_MIN, Math.min(QUEUE_MAX, cap));
            return cap;
        }

        @Override
        public void run() {
            final int totalChunks = xChunks * yChunks * zChunks;

            notifyStart(totalChunks);

            final StructurePlaceSettings settings = createPlaceSettings();
            final AABB structureBounds = calculateStructureBounds();

            try {
                if (isJar) {
                    nbtLoader = OptimizedNBTReader.createJarPipelineLoader(
                            "/data/" + Structurestool.MODID + "/structures",
                            baseName,
                            xChunks, yChunks, zChunks,
                            this.getClass()
                    );
                } else {
                    nbtLoader = OptimizedNBTReader.createWorldPipelineLoader(
                            level.getStructureManager(),
                            Structurestool.MODID,
                            baseName,
                            xChunks, yChunks, zChunks
                    );
                }

                startMainThreadPlacer(settings, structureBounds);
                loadWithPipeline(settings, structureBounds, totalChunks);
            } catch (Exception e) {
                Structurestool.LOGGER.error("结构加载过程出错", e);
                if (player != null) {
                    player.displayClientMessage(Component.literal("§c结构加载出错: " + e.getMessage()), false);
                }
            } finally {
                pipelineFinished = true;

                if (nbtLoader != null) {
                    try {
                        nbtLoader.close();
                    } catch (Exception ignore) {
                    }
                }
            }

            finalizeLoadingWhenDone(totalChunks);
        }

        private void finalizeLoadingWhenDone(int totalChunks) {
            level.getServer().execute(() -> {
                if (cancelled) {
                    if (player != null) player.displayClientMessage(
                            Component.literal("§6结构加载已取消"), false);
                    cleanup();
                    return;
                }

                boolean done = pipelineFinished
                        && placeQueue.isEmpty()
                        && placedCount.get() >= enqueuedCount.get();

                if (!done) {
                    level.getServer().execute(() -> finalizeLoadingWhenDone(totalChunks));
                    return;
                }

                finalizeLoading(totalChunks);
                cleanup();
            });
        }

        private void loadWithPipeline(StructurePlaceSettings settings, AABB structureBounds, int totalChunks) {
            int enqueued = 0;
            long lastProgressTime = System.currentTimeMillis();

            Structurestool.LOGGER.info("开始使用流水线加载，总计 {} 个分块 (来源: {})",
                    totalChunks, isJar ? "JAR" : "世界目录");

            while (!cancelled && nbtLoader.hasMore()) {
                OptimizedNBTReader.LoadedNBT loadedNBT = nbtLoader.getNext(20000);

                if (loadedNBT == null) {
                    Structurestool.LOGGER.warn("获取NBT超时，流水线状态: {}", nbtLoader.getStats());
                    continue;
                }

                if (!loadedNBT.isSuccess()) {
                    Structurestool.LOGGER.error(
                            "NBT加载失败 [{}]: {}",
                            loadedNBT.getFileName(),
                            loadedNBT.error != null ? loadedNBT.error.getMessage() : "未知错误"
                    );
                    failCount.incrementAndGet();
                    continue;
                }

                if (loadedNBT.coord == null) {
                    Structurestool.LOGGER.error("无法解析坐标: {}", loadedNBT.getFileName());
                    failCount.incrementAndGet();
                    continue;
                }

                try {
                    StructureTemplate template = new StructureTemplate();
                    template.setAuthor("WZZ");
                    template.load(level.holderLookup(Registries.BLOCK), loadedNBT.tag);

                    BlockPos originalOffset = new BlockPos(
                            loadedNBT.coord.x * chunkSize,
                            loadedNBT.coord.y * chunkSize,
                            loadedNBT.coord.z * chunkSize
                    );
                    BlockPos rotatedOffset = rotateOffset(originalOffset, rotation);
                    BlockPos placePos = targetPos.offset(rotatedOffset);

                    try {
                        placeQueue.put(new PlaceTask(template, placePos));
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                    enqueuedCount.incrementAndGet();
                    enqueued++;

                    long now = System.currentTimeMillis();
                    if (enqueued % PROGRESS_UPDATE_INTERVAL == 0 || now - lastProgressTime > 15000) {
                        updateProgressWithPipeline(enqueued, totalChunks, nbtLoader.getStats());
                        lastProgressTime = now;
                    }

                    if (enqueued % MEMORY_CHECK_INTERVAL == 0) {
                        checkMemoryUsage();
                    }
                } catch (Exception e) {
                    Structurestool.LOGGER.error("入队分块失败: {}", loadedNBT.getFileName(), e);
                    failCount.incrementAndGet();
                }
            }

            Structurestool.LOGGER.info(
                    "流水线入队完成: 已入队: {}/{}，当前已放置: {}，失败: {}",
                    enqueued, totalChunks, placedCount.get(), failCount.get()
            );
        }

        private void startMainThreadPlacer(StructurePlaceSettings settings, AABB structureBounds) {
            level.getServer().execute(new Runnable() {
                @Override
                public void run() {
                    if (cancelled) return;

                    if (fastPlacer == null) {
                        fastPlacer = new FastSectionPlacer(
                                level, settings, STATIC_RANDOM, targetPos, chunkSize);
                        fastPlacer.precomputeCoverage(xChunks, yChunks, zChunks);
                    }

                    final int MAX_PER_RUN = computeMaxPerRun();
                    int processed = 0;

                    while (processed < MAX_PER_RUN) {
                        PlaceTask task = placeQueue.poll();
                        if (task == null) break;

                        try {
                            fastPlacer.placeTemplate(task.template(), task.placePos());
                            successCount.incrementAndGet();
                            if (useConcurrentMode && (placedCount.get() & 127) == 0) {
                                AABB localBounds = new AABB(task.placePos(), task.placePos().offset(chunkSize, chunkSize, chunkSize));
                                cleanupItemEntities(localBounds);
                            }
                        } catch (Exception e) {
                            failCount.incrementAndGet();
                            Structurestool.LOGGER.error("放置分块失败: {}", task.placePos(), e);
                        } finally {
                            StructureTemplateAccess.clearTemplate(task.template());
                        }
                        placedCount.incrementAndGet();
                        processed++;
                    }

                    if (savedTickCounter.incrementAndGet() % 100 == 0) {
                        try {
                            level.getChunkSource().save(false);
                        } catch (Exception ignore) {
                        }
                    }

                    if (!placeQueue.isEmpty() || !pipelineFinished) {
                        level.getServer().execute(this);
                    } else {
                        try {
                            if (fastPlacer != null) {
                                fastPlacer.finalizeAll();
                            }
                            level.getChunkSource().save(false);
                        } catch (Exception e) {
                            Structurestool.LOGGER.error("收尾结构放置失败", e);
                        }
                    }
                }
            });
        }

        private int computeMaxPerRun() {
            int total = xChunks * yChunks * zChunks;
            if (total <= 64)   return total;
            if (total <= 256)  return 64;
            if (total <= 512)  return 48;
            if (total <= 2048) return 24;
            return 16;
        }

        private void updateProgressWithPipeline(int enqueued, int total, OptimizedNBTReader.LoaderStats stats) {
            int progress = total == 0 ? 100 : (enqueued * 100 / total);
            if (player != null) {
                player.displayClientMessage(
                        Component.literal(String.format(
                                "§b加载进度: %d%% (入队 %d/%d) | 流水线: %d%% | 已放置: %d | 成功: %d, 失败: %d",
                                progress, enqueued, total,
                                stats.getProgress(),
                                placedCount.get(),
                                successCount.get(), failCount.get()
                        )),
                        true
                );
            }
        }

        private StructurePlaceSettings createPlaceSettings() {
            StructurePlaceSettings settings = new StructurePlaceSettings()
                    .setMirror(Mirror.NONE)
                    .setRotation(rotation)
                    .setIgnoreEntities(false)
                    .setKeepLiquids(false);

            if (rotationPivot != null) {
                settings.setRotationPivot(rotationPivot);
            }
            return settings;
        }

        private AABB calculateStructureBounds() {
            BlockPos structureEnd = targetPos.offset(
                    xChunks * chunkSize,
                    yChunks * chunkSize,
                    zChunks * chunkSize
            );
            return new AABB(targetPos, structureEnd);
        }

        private void notifyStart(int totalChunks) {
            if (player != null) {
                player.displayClientMessage(
                        Component.literal("§e开始加载结构 (共 " + totalChunks + " 个分块)..."),
                        false
                );
            }
        }

        private void checkMemoryUsage() {
            Runtime runtime = Runtime.getRuntime();
            long maxMemory = runtime.maxMemory();
            long usedMemory = runtime.totalMemory() - runtime.freeMemory();
            double usedRatio = (double) usedMemory / maxMemory;

            if (usedRatio > MEMORY_WARNING_THRESHOLD) {
                if (player != null) {
                    player.displayClientMessage(
                            Component.literal(String.format("§e内存使用率 %.1f%%，释放缓存中...", usedRatio * 100)),
                            false
                    );
                }
                clearCaches();
            }
        }

        private void clearCaches() {
            System.gc();
            MemoryReserve.release();
        }

        private void finalizeLoading(int totalChunks) {
            if (!cancelled && player != null) {
                long elapsed = System.currentTimeMillis() - startTime;

                player.displayClientMessage(
                        Component.literal(String.format(
                                "§a结构加载完成! 总计: %d, 成功: %d, 失败: %d, 用时: %d 秒",
                                totalChunks, successCount.get(), failCount.get(), elapsed / 1000
                        )),
                        false
                );
            } else if (cancelled && player != null) {
                player.displayClientMessage(Component.literal("§6结构加载已取消"), false);
            }
        }

        private void cleanup() {
            clearCaches();
        }

        private void cleanupItemEntities(AABB bounds) {
            level.getEntitiesOfClass(ItemEntity.class, bounds).forEach(ItemEntity::discard);
        }

        private BlockPos rotateOffset(BlockPos offset, Rotation rotation) {
            return switch (rotation) {
                case NONE -> offset;
                case CLOCKWISE_90 -> new BlockPos(-offset.getZ(), offset.getY(), offset.getX());
                case CLOCKWISE_180 -> new BlockPos(-offset.getX(), offset.getY(), -offset.getZ());
                case COUNTERCLOCKWISE_90 -> new BlockPos(offset.getZ(), offset.getY(), -offset.getX());
            };
        }

        public void cancel() {
            this.cancelled = true;
        }
    }
}
