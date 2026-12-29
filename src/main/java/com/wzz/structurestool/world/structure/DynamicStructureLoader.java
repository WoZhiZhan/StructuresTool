package com.wzz.structurestool.world.structure;

import com.wzz.structurestool.Structurestool;
import com.wzz.structurestool.world.nbt.OptimizedNBTReader;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.RandomSource;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.block.Mirror;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructurePlaceSettings;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplate;
import net.minecraft.world.phys.AABB;

import java.io.BufferedInputStream;
import java.io.InputStream;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

public class DynamicStructureLoader {
    public static class LoaderConfig {
        public static final int DEFAULT_LOAD_RADIUS = 20;
        public static final int MOVEMENT_THRESHOLD_SQR = 64;
        public static final long RETRY_DELAY_MS = 5000;
        public static final int MAX_RETRY_COUNT = 3;
        public static final int FORCE_LOAD_THRESHOLD = 40;
        public static final int BASE_CONCURRENT_LOADS = 8;
        public static final long POSITION_CHECK_INTERVAL_MS = 500;
    }

    private final ServerLevel level;
    private final AtomicReference<UUID> playerUUID = new AtomicReference<>();
    private final Set<ChunkCoord> placedChunks = ConcurrentHashMap.newKeySet();
    private final String baseName;
    private final BlockPos basePos;
    private final Rotation rotation;
    private final BlockPos rotationPivot;
    private final int xChunks, yChunks, zChunks, chunkSize;
    private final boolean isJar;

    private final int loadRadius;
    private final int maxConcurrentLoads;

    private final Set<ChunkCoord> loadedChunks = ConcurrentHashMap.newKeySet();
    private final Set<ChunkCoord> loadingChunks = ConcurrentHashMap.newKeySet();
    private final Map<ChunkCoord, Long> failedChunks = new ConcurrentHashMap<>();

    private final Map<String, StructureTemplate> templateCache = new ConcurrentHashMap<>();

    private ExecutorService loadingExecutor;
    private ScheduledExecutorService positionChecker;

    private volatile boolean active = true;
    private volatile boolean forceLoadingAll = false;
    private final AtomicReference<BlockPos> lastPlayerPos = new AtomicReference<>(null);
    private final AtomicInteger totalLoaded = new AtomicInteger(0);
    private final AtomicInteger retryCount = new AtomicInteger(0);

    private final BlockingQueue<ChunkCoord> loadQueue = new LinkedBlockingQueue<>();

    public DynamicStructureLoader(ServerLevel level, Player player, String baseName,
                                  BlockPos basePos, Rotation rotation, BlockPos rotationPivot,
                                  int xChunks, int yChunks, int zChunks, int chunkSize,
                                  boolean isJar, int loadRadius) {
        this.level = level;
        this.playerUUID.set(player != null ? player.getUUID() : null);
        this.baseName = baseName;
        this.basePos = basePos;
        this.rotation = rotation;
        this.rotationPivot = rotationPivot;
        this.xChunks = xChunks;
        this.yChunks = yChunks;
        this.zChunks = zChunks;
        this.chunkSize = chunkSize;
        this.isJar = isJar;
        this.loadRadius = loadRadius;
        this.maxConcurrentLoads = Math.min(
                LoaderConfig.BASE_CONCURRENT_LOADS,
                Runtime.getRuntime().availableProcessors() * 2
        );

        initializeExecutors();
        startPositionChecker();
        startBatchProcessor();
    }

    private void initializeExecutors() {
        this.loadingExecutor = new ThreadPoolExecutor(
                maxConcurrentLoads,
                maxConcurrentLoads * 2,
                60L, TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(200),
                r -> {
                    Thread t = new Thread(r, "DynamicLoader-" + baseName);
                    t.setDaemon(true);
                    t.setPriority(Thread.NORM_PRIORITY - 1);
                    return t;
                },
                new ThreadPoolExecutor.CallerRunsPolicy()
        );

        this.positionChecker = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "StructureChecker-" + baseName);
            t.setDaemon(true);
            return t;
        });
    }

    private void startPositionChecker() {
        this.positionChecker.scheduleAtFixedRate(
                this::checkPlayerPosition,
                0,
                LoaderConfig.POSITION_CHECK_INTERVAL_MS,
                TimeUnit.MILLISECONDS
        );
    }

    private void startBatchProcessor() {
        SHARED_EXECUTOR.execute(() -> {
            while (active) {
                try {
                    processBatchLoad();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                } catch (Exception e) {
                    Structurestool.LOGGER.error("批处理加载出错", e);
                }
            }
        });
    }

    private static final ExecutorService SHARED_EXECUTOR = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "StructureLoader-Shared");
        t.setDaemon(true);
        return t;
    });

    private void checkPlayerPosition() {
        if (!active) return;

        ServerPlayer player = getValidPlayer();
        if (player == null) return;

        int totalChunks = getTotalChunks();

        if (isLoadingComplete(totalChunks)) {
            notifyCompletionAndShutdown(player, totalChunks);
            return;
        }

        int remaining = totalChunks - loadedChunks.size();
        if (shouldForceLoad(remaining)) {
            initiateForceLoad(player, remaining);
            return;
        }

        if (!forceLoadingAll) {
            performProgressiveLoad(player);
        }
    }

    private void performProgressiveLoad(ServerPlayer player) {
        BlockPos currentPos = player.blockPosition();
        BlockPos lastPos = lastPlayerPos.get();

        if (!shouldUpdatePosition(currentPos, lastPos)) return;

        lastPlayerPos.set(currentPos);
        updateLoadedChunks(currentPos, player);
    }

    private void updateLoadedChunks(BlockPos playerPos, ServerPlayer player) {
        Set<ChunkCoord> chunksToLoad = getChunksInRange(playerPos, loadRadius);
        Set<ChunkCoord> newChunks = new HashSet<>(chunksToLoad);
        newChunks.removeAll(loadedChunks);
        newChunks.removeAll(loadingChunks);
        newChunks.removeAll(placedChunks);

        removeFailedChunksInCooldown(newChunks);

        if (newChunks.isEmpty()) return;

        List<ChunkCoord> sortedChunks = newChunks.stream()
                .sorted(Comparator.comparingDouble(coord -> getChunkDistanceSqr(coord, playerPos)))
                .limit(maxConcurrentLoads * 2L)
                .toList();

        loadQueue.addAll(sortedChunks);
    }

    private void processBatchLoad() throws InterruptedException {
        List<ChunkCoord> batch = new ArrayList<>();
        loadQueue.drainTo(batch, maxConcurrentLoads);

        if (batch.isEmpty()) {
            Thread.sleep(100);
            return;
        }

        List<CompletableFuture<Void>> futures = batch.stream()
                .map(coord -> CompletableFuture.runAsync(() ->
                                loadChunkAsync(coord, getValidPlayer()),
                        loadingExecutor
                ))
                .toList();

        CompletableFuture.allOf(futures.toArray(new CompletableFuture[0]))
                .orTimeout(30, TimeUnit.SECONDS)
                .exceptionally(throwable -> {
                    Structurestool.LOGGER.error("批处理加载超时", throwable);
                    return null;
                })
                .join();
    }

    private void loadAllRemainingChunks(ServerPlayer player) {
        Set<ChunkCoord> allChunks = getAllChunks();
        Set<ChunkCoord> remainingChunks = new HashSet<>(allChunks);
        remainingChunks.removeAll(loadedChunks);
        remainingChunks.removeAll(loadingChunks);
        remainingChunks.removeAll(placedChunks);

        removeFailedChunksInCooldown(remainingChunks);

        if (remainingChunks.isEmpty()) {
            forceLoadingAll = false;
            return;
        }

        player.displayClientMessage(
                Component.literal("§a正在加载 " + remainingChunks.size() + " 个剩余分块..."),
                false
        );

        List<ChunkCoord> sortedChunks = remainingChunks.stream()
                .sorted(Comparator.comparingInt((ChunkCoord c) -> c.y)
                        .thenComparingDouble(c -> getChunkDistanceSqr(c, player.blockPosition())))
                .toList();

        int batchSize = maxConcurrentLoads * 3;
        for (int i = 0; i < sortedChunks.size(); i += batchSize) {
            List<ChunkCoord> batch = sortedChunks.subList(
                    i,
                    Math.min(i + batchSize, sortedChunks.size())
            );

            loadQueue.addAll(batch);

            try {
                Thread.sleep(1000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
    }

    private void loadChunkAsync(ChunkCoord coord, ServerPlayer player) {
        if (!loadingChunks.add(coord)) return;

        try {
            TemplateLoadResult result = loadChunkTemplate(coord, player);

            if (result != null && active) {
                CompletableFuture.runAsync(() -> {
                            try {
                                if (loadedChunks.contains(coord) || placedChunks.contains(coord)) {
                                    return;
                                }

                                placeChunkInWorld(result);
                                cleanupItemEntitiesAround(result.placePos, chunkSize);

                                placedChunks.add(coord);
                                loadedChunks.add(coord);
                                totalLoaded.incrementAndGet();
                                failedChunks.remove(coord);

                                checkForceLoadCompletion(player);

                            } catch (Exception e) {
                                handleChunkLoadError(coord, e, player);
                            }
                        }, level.getServer()::execute)
                        .orTimeout(15, TimeUnit.SECONDS)
                        .exceptionally(throwable -> {
                            handleChunkLoadError(coord, throwable, player);
                            return null;
                        });
            }
        } catch (Exception e) {
            handleChunkLoadError(coord, e, player);
        } finally {
            loadingChunks.remove(coord);
        }
    }

    private void checkForceLoadCompletion(ServerPlayer player) {
        if (forceLoadingAll) {
            int totalChunks = getTotalChunks();
            if (loadedChunks.size() >= totalChunks) {
                if (player != null) {
                    player.displayClientMessage(
                            Component.literal("§a所有剩余分块已加载完成！"),
                            false
                    );
                }
                forceLoadingAll = false;
            }
        }
    }

    private TemplateLoadResult loadChunkTemplate(ChunkCoord coord, ServerPlayer player) {
        String chunkName = baseName + String.format("_part%02d%02d%02d", coord.x, coord.y, coord.z);

        try {
            StructureTemplate template = templateCache.computeIfAbsent(chunkName, name -> {
                try {
                    Optional<StructureTemplate> templateOpt = isJar ?
                            loadFromJar(name) : loadFromWorld(name);

                    if (templateOpt.isPresent()) {
                        StructureTemplate t = templateOpt.get();
                        t.setAuthor("WZZ");
                        return t;
                    }
                } catch (Exception e) {
                    Structurestool.LOGGER.error("加载template失败: {}", name, e);
                }
                return null;
            });

            if (template == null) return null;

            BlockPos placePos = getChunkWorldPosition(coord);
            return new TemplateLoadResult(template, placePos, coord);

        } catch (Exception e) {
            if (player != null) {
                Structurestool.LOGGER.error("分块 {} 加载失败", chunkName, e);
            }
            return null;
        }
    }

    private void placeChunkInWorld(TemplateLoadResult result) {
        StructurePlaceSettings settings = new StructurePlaceSettings()
                .setMirror(Mirror.NONE)
                .setRotation(rotation)
                .setIgnoreEntities(false)
                .setKeepLiquids(false);

        if (rotationPivot != null) {
            settings.setRotationPivot(rotationPivot);
        }

        try {
            result.template.placeInWorld(level, result.placePos, result.placePos,
                    settings, RandomSource.create(), 2 | 16);
        } catch (ClassCastException e) {
            ServerPlayer player = getValidPlayer();
            if (player != null) {
                player.displayClientMessage(
                        Component.literal("§c检测到损坏的方块实体，正在修复..."),
                        false
                );
            }
            level.removeBlockEntity(result.placePos);
            result.template.placeInWorld(level, result.placePos, result.placePos,
                    settings, RandomSource.create(), 2);
        } catch (Exception e) {
            Structurestool.LOGGER.error("放置结构失败", e);
            StructurePlaceSettings fallbackSettings = settings.copy().setIgnoreEntities(true);
            result.template.placeInWorld(level, result.placePos, result.placePos,
                    fallbackSettings, RandomSource.create(), 2);
        }
    }

    private void cleanupItemEntitiesAround(BlockPos center, int radius) {
        try {
            AABB box = createBoundingBox(center, radius);
            List<ItemEntity> items = level.getEntitiesOfClass(ItemEntity.class, box);

            items.stream()
                    .filter(item -> !item.isRemoved())
                    .forEach(ItemEntity::discard);

        } catch (Exception e) {
            Structurestool.LOGGER.warn("清理物品实体失败", e);
        }
    }

    private Set<ChunkCoord> getChunksInRange(BlockPos playerPos, int radius) {
        Set<ChunkCoord> chunks = new HashSet<>();
        double radiusSqr = (double) radius * radius * chunkSize * chunkSize;

        for (int x = 0; x < xChunks; x++) {
            for (int y = 0; y < yChunks; y++) {
                for (int z = 0; z < zChunks; z++) {
                    ChunkCoord coord = new ChunkCoord(x, y, z);
                    BlockPos chunkWorldPos = getChunkWorldPosition(coord);

                    if (chunkWorldPos.distSqr(playerPos) <= radiusSqr) {
                        chunks.add(coord);
                    }
                }
            }
        }
        return chunks;
    }

    private Set<ChunkCoord> getAllChunks() {
        Set<ChunkCoord> allChunks = new HashSet<>();
        for (int x = 0; x < xChunks; x++) {
            for (int y = 0; y < yChunks; y++) {
                for (int z = 0; z < zChunks; z++) {
                    allChunks.add(new ChunkCoord(x, y, z));
                }
            }
        }
        return allChunks;
    }

    private void removeFailedChunksInCooldown(Set<ChunkCoord> chunks) {
        long currentTime = System.currentTimeMillis();
        chunks.removeIf(coord -> {
            Long failTime = failedChunks.get(coord);
            return failTime != null && (currentTime - failTime) < LoaderConfig.RETRY_DELAY_MS;
        });
    }

    private double getChunkDistanceSqr(ChunkCoord chunk, BlockPos playerPos) {
        BlockPos chunkPos = getChunkWorldPosition(chunk);
        return chunkPos.distSqr(playerPos);
    }

    private BlockPos getChunkWorldPosition(ChunkCoord coord) {
        BlockPos originalOffset = new BlockPos(
                coord.x * chunkSize,
                coord.y * chunkSize,
                coord.z * chunkSize
        );
        BlockPos rotatedOffset = rotateOffset(originalOffset, rotation);
        return basePos.offset(rotatedOffset);
    }

    private AABB createBoundingBox(BlockPos center, int radius) {
        return new AABB(
                center.offset(-radius, -radius, -radius),
                center.offset(radius, radius, radius)
        );
    }

    private BlockPos rotateOffset(BlockPos offset, Rotation rotation) {
        return switch (rotation) {
            case NONE -> offset;
            case CLOCKWISE_90 -> new BlockPos(-offset.getZ(), offset.getY(), offset.getX());
            case CLOCKWISE_180 -> new BlockPos(-offset.getX(), offset.getY(), -offset.getZ());
            case COUNTERCLOCKWISE_90 -> new BlockPos(offset.getZ(), offset.getY(), -offset.getX());
        };
    }

    private ServerPlayer getValidPlayer() {
        UUID uuid = playerUUID.get();
        if (uuid == null) return null;

        ServerPlayer player = level.getServer().getPlayerList().getPlayer(uuid);
        return (player != null && player.level() == level && !player.isRemoved()) ? player : null;
    }

    private int getTotalChunks() {
        return xChunks * yChunks * zChunks;
    }

    private boolean isLoadingComplete(int totalChunks) {
        return loadedChunks.size() >= totalChunks;
    }

    private boolean shouldUpdatePosition(BlockPos current, BlockPos last) {
        return last == null || last.distSqr(current) >= LoaderConfig.MOVEMENT_THRESHOLD_SQR;
    }

    private boolean shouldForceLoad(int remaining) {
        return remaining < LoaderConfig.FORCE_LOAD_THRESHOLD && !forceLoadingAll;
    }

    private void initiateForceLoad(ServerPlayer player, int remaining) {
        forceLoadingAll = true;
        player.displayClientMessage(
                Component.literal("§e剩余分块数量较少（" + remaining + "），开始一次性加载..."),
                false
        );
        loadAllRemainingChunks(player);
    }

    private void notifyCompletionAndShutdown(ServerPlayer player, int totalChunks) {
        player.displayClientMessage(
                Component.literal("§a所有结构块已加载完成 (" + totalLoaded.get() + "/" + totalChunks + ")"),
                false
        );
        shutdown();
    }

    private void handleChunkLoadError(ChunkCoord coord, Throwable error, ServerPlayer player) {
        failedChunks.put(coord, System.currentTimeMillis());
        int currentRetries = retryCount.incrementAndGet();

        if (player != null && currentRetries <= LoaderConfig.MAX_RETRY_COUNT) {
            player.displayClientMessage(
                    Component.literal(String.format(
                            "§c结构块 %s 加载失败（重试 %d/%d）",
                            coord, currentRetries, LoaderConfig.MAX_RETRY_COUNT
                    )),
                    false
            );
        } else if (player != null) {
            player.displayClientMessage(
                    Component.literal("§c结构块 " + coord + " 加载失败次数过多，已跳过"),
                    false
            );
            Structurestool.LOGGER.error("结构块加载失败", error);
        }
    }

    private Optional<StructureTemplate> loadFromWorld(String chunkName) {
        try {
            ResourceLocation chunkId = new ResourceLocation(Structurestool.MODID, chunkName);
            return level.getStructureManager().get(chunkId);
        } catch (Exception e) {
            return Optional.empty();
        }
    }

    private Optional<StructureTemplate> loadFromJar(String chunkName) {
        String path = "/data/" + Structurestool.MODID + "/structures/" + chunkName + ".nbt";
        try (InputStream raw = getClass().getResourceAsStream(path)) {
            if (raw == null) return Optional.empty();
            try (InputStream in = new BufferedInputStream(raw, 8192)) {
                CompoundTag nbt = OptimizedNBTReader.readNBTFast(in);
                if (nbt == null) return Optional.empty();

                StructureTemplate template = new StructureTemplate();
                template.setAuthor("WZZ");
                template.load(level.holderLookup(Registries.BLOCK), nbt);
                return Optional.of(template);
            }
        } catch (Exception e) {
            return Optional.empty();
        }
    }

    public void forceLoadNearby() {
        ServerPlayer player = getValidPlayer();
        if (player != null) {
            updateLoadedChunks(player.blockPosition(), player);
        }
    }

    public void shutdown() {
        if (!active) return;

        active = false;
        forceLoadingAll = false;

        clearAllCaches();
        shutdownExecutors();
        notifyShutdown();
    }

    private void clearAllCaches() {
        loadingChunks.clear();
        loadedChunks.clear();
        placedChunks.clear();
        failedChunks.clear();
        loadQueue.clear();

        templateCache.values().forEach(StructureTemplateAccess::clearTemplate);
        templateCache.clear();
    }

    private void shutdownExecutors() {
        shutdownExecutor(positionChecker, "PositionChecker", 2);
        shutdownExecutor(loadingExecutor, "LoadingExecutor", 5);
    }

    private void shutdownExecutor(ExecutorService executor, String name, int timeoutSeconds) {
        try {
            executor.shutdown();
            if (!executor.awaitTermination(timeoutSeconds, TimeUnit.SECONDS)) {
                Structurestool.LOGGER.warn("{} 未在规定时间内关闭，强制关闭", name);
                executor.shutdownNow();
            }
        } catch (InterruptedException e) {
            Structurestool.LOGGER.error("{} 关闭时被中断", name, e);
            executor.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    private void notifyShutdown() {
        ServerPlayer player = getValidPlayer();
        if (player != null) {
            player.displayClientMessage(
                    Component.literal("§e结构加载器已关闭，共加载了 " + totalLoaded.get() + " 个结构块"),
                    false
            );
        }
    }

    private record ChunkCoord(int x, int y, int z) {}
    private record TemplateLoadResult(StructureTemplate template, BlockPos placePos, ChunkCoord coord) {}
}
