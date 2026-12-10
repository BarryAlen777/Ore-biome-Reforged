package cn.blockforge.generated.orebiomereborn.worldgen;

import cn.blockforge.generated.orebiomereborn.config.OreBiomeSettings;
import cn.blockforge.generated.orebiomereborn.registry.ModBiomes;
import com.mojang.logging.LogUtils;
import net.minecraft.Util;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.QuartPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.Tag;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.chunk.ChunkStatus;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.levelgen.Heightmap;
import org.slf4j.Logger;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.event.server.ServerStoppingEvent;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/** 两个命令共用的定位：预筛只缩小范围，最后以实际区块的地表群系为准。 */
public final class OreBiomeLocator {
    public static final int SEARCH_RADIUS = 20_000;
    public static final int LANDING_RADIUS = 128;
    private static final int READ_BATCH = 64;
    private static final int MAX_CHUNK_LOADS = 32;
    private static final long TICK_BUDGET_NANOS = 4_000_000L;
    private static final long SEARCH_TIMEOUT_NANOS = 60_000_000_000L;
    // BiomeManager 对每轴先减 2，再检查相邻两格：取样点在水平面上最远约 7.1 格。
    private static final int BIOME_MARGIN = 8;
    private static final int BIOME_SAMPLE_SHIFT = 2;
    private static final String ORE_ID = ModBiomes.ORE_BIOME.location().toString();
    private static final Logger LOGGER = LogUtils.getLogger();
    private static final TicketType<ChunkPos> SEARCH_TICKET = TicketType.create(
            "ore_biome_search", Comparator.comparingLong(ChunkPos::toLong));
    private static final TicketType<Long> LANDING_TICKET = TicketType.create(
            "ore_biome_landing", Comparator.<Long>naturalOrder());
    private static long nextLandingTicket;

    public enum Start { STARTED, BUSY, UNAVAILABLE }
    public enum Failure { LIMIT, READ_ERROR }
    /** 两个字段都为空表示本次没有找到；有限额或读取错误时单独说明。 */
    public record Result(BlockPos position, Failure failure) {}

    // 命令、tick 和停止事件都在服务端线程上，只允许同时进行一次查询。
    private static Search active;

    private OreBiomeLocator() {}

    public static Start start(ServerLevel level, BlockPos origin, boolean requireSafeLanding,
            Consumer<Result> callback) {
        return start(level, origin, requireSafeLanding, false, callback);
    }

    /** 已经明确目标群系时，以该坐标为起点找落点，不再从玩家位置扫描两万格。 */
    public static Start startLandingNear(ServerLevel level, BlockPos located, Consumer<Result> callback) {
        return start(level, located, true, true, callback);
    }

    private static Start start(ServerLevel level, BlockPos origin, boolean requireSafeLanding,
            boolean local, Consumer<Result> callback) {
        if (level == null || !Level.OVERWORLD.equals(level.dimension()) || SpawnGuard.oreBiomeHolder() == null) {
            return Start.UNAVAILABLE;
        }
        if (active != null) {
            return Start.BUSY;
        }
        active = new Search(level, origin, requireSafeLanding, local, callback);
        return Start.STARTED;
    }

    public static void onServerTick(TickEvent.ServerTickEvent event) {
        Search search = active;
        if (event.phase != TickEvent.Phase.END || search == null || search.level.getServer() != event.getServer()) {
            return;
        }
        Result result;
        try {
            result = search.step();
        } catch (RuntimeException e) {
            LOGGER.warn("矿石群系定位失败", e);
            result = new Result(null, Failure.READ_ERROR);
        }
        if (result != null) {
            active = null;
            search.releaseLoading();
            try {
                search.callback.accept(result);
            } catch (RuntimeException e) {
                LOGGER.warn("无法返回矿石群系定位结果", e);
            }
        }
    }

    public static void onServerStopping(ServerStoppingEvent event) {
        if (active != null && active.level.getServer() == event.getServer()) {
            active.releaseLoading();
            active = null;
        }
    }

    /** 1.20.1 从主线程调用 getChunkFuture 仍可能等待；从工作线程提交才走异步路径。 */
    private static CompletableFuture<LevelChunk> requestChunk(ServerLevel level, ChunkPos pos) {
        var chunks = level.getChunkSource();
        return CompletableFuture.supplyAsync(
                        () -> chunks.getChunkFuture(pos.x, pos.z, ChunkStatus.FULL, true), Util.backgroundExecutor())
                .thenCompose(future -> future)
                .thenApply(result -> result.left().filter(LevelChunk.class::isInstance)
                        .map(LevelChunk.class::cast).orElse(null));
    }

    /** 加载目标后重新检查脚下群系与安全条件；保留区块直到回调结束。 */
    public static void verifyLanding(ServerLevel level, BlockPos target, Consumer<BlockPos> callback) {
        var chunks = level.getChunkSource();
        var pos = new ChunkPos(target);
        LevelChunk loaded = chunks.getChunkNow(pos.x, pos.z);
        if (loaded != null) {
            callback.accept(checkedSurfaceLanding(level, loaded, target));
            return;
        }
        long ticket = nextLandingTicket++;
        chunks.addRegionTicket(LANDING_TICKET, pos, 0, ticket);
        requestChunk(level, pos).orTimeout(15, TimeUnit.SECONDS).whenCompleteAsync((chunk, error) -> {
            try {
                callback.accept(error == null && chunk != null ? checkedSurfaceLanding(level, chunk, target) : null);
            } finally {
                chunks.removeRegionTicket(LANDING_TICKET, pos, 0, ticket);
            }
        }, level.getServer());
    }

    private static BlockPos checkedSurfaceLanding(ServerLevel level, LevelChunk chunk, BlockPos anchor) {
        try {
            var feet = new BlockPos(anchor.getX(), surfaceY(chunk, anchor.getX(), anchor.getZ()), anchor.getZ());
            return isOreSurface(level, feet) && isSafeLanding(level, feet) ? feet : null;
        } catch (RuntimeException e) {
            LOGGER.warn("无法核对矿石群系落点 {}", anchor, e);
            return null;
        }
    }

    private static int surfaceY(LevelChunk chunk, int x, int z) {
        return chunk.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x & 15, z & 15) + 1;
    }

    private static boolean isOreSurface(ServerLevel level, BlockPos feet) {
        return !level.isOutsideBuildHeight(feet.getY()) && level.getWorldBorder().isWithinBounds(feet)
                && SpawnGuard.isOreBiome(level.getBiome(feet));
    }

    private record Candidate(ChunkPos chunk, long minimumDistance) {}
    private record Read(Candidate candidate, CompletableFuture<Optional<CompoundTag>> saved) {}
    private record Loading(ChunkPos pos, CompletableFuture<LevelChunk> future) {}

    private static final class Search {
        private final ServerLevel level;
        private final ServerChunkCache chunks;
        private final BlockPos origin;
        private final boolean safeLanding;
        private final Consumer<Result> callback;
        private final CompletableFuture<List<Candidate>> planned;
        private final ArrayDeque<Read> reads = new ArrayDeque<>();
        private List<Candidate> candidates;
        private int next;
        private int loads;
        private Loading loading;
        private BlockPos best;
        private long bestDistance;
        private final long started = System.nanoTime();

        Search(ServerLevel level, BlockPos origin, boolean safeLanding, boolean local, Consumer<Result> callback) {
            this.level = level;
            this.origin = origin;
            this.safeLanding = safeLanding;
            this.callback = callback;
            this.chunks = level.getChunkSource();
            int radius = local ? LANDING_RADIUS : SEARCH_RADIUS;
            this.bestDistance = (long) radius * radius + 1;
            OreBiomeDiagnostics.noteBiomeSource(chunks.getGenerator().getBiomeSource().getClass().getName());
            var size = OreBiomeSettings.get().biomeSize();
            long seed = level.getSeed();
            this.planned = CompletableFuture.supplyAsync(() -> candidateChunks(origin, radius, size, seed, local),
                    Util.backgroundExecutor());
        }

        void releaseLoading() {
            if (loading != null) {
                ChunkPos pos = loading.pos();
                chunks.removeRegionTicket(SEARCH_TICKET, pos, 0, pos);
                loading = null;
            }
        }

        /** 只在主线程检查已完成的任务；磁盘读取、区块生成都不在这里同步等待。 */
        Result step() {
            long tickStarted = System.nanoTime();
            if (tickStarted - started >= SEARCH_TIMEOUT_NANOS) return new Result(null, Failure.LIMIT);
            if (candidates == null) {
                if (!planned.isDone()) return null;
                candidates = planned.join();
            }
            if (loading != null) {
                if (!loading.future().isDone()) return null;
                LevelChunk chunk = loading.future().join();
                if (chunk == null) return new Result(null, Failure.READ_ERROR);
                inspect(chunk);
                releaseLoading();
                // 传送找到安全位置就结束；只有定位命令需要继续证明坐标最近。
                if (safeLanding && best != null) return new Result(best, null);
            }
            // 在当前批次还没耗尽时就补充，避免每读完一批才开始下一批的磁盘请求。
            if (reads.size() <= READ_BATCH / 2) {
                while (next < candidates.size() && reads.size() < READ_BATCH) {
                    Candidate candidate = candidates.get(next);
                    if (candidate.minimumDistance() >= bestDistance) break;
                    next++;
                    ChunkPos pos = candidate.chunk();
                    var future = chunks.getChunkNow(pos.x, pos.z) == null ? chunks.chunkMap.read(pos) : null;
                    reads.addLast(new Read(candidate, future));
                }
            }
            while (!reads.isEmpty()) {
                if (System.nanoTime() - tickStarted >= TICK_BUDGET_NANOS) return null;
                Read read = reads.peekFirst();
                if (read.candidate().minimumDistance() >= bestDistance) return new Result(best, null);
                ChunkPos pos = read.candidate().chunk();
                LevelChunk loaded = chunks.getChunkNow(pos.x, pos.z);
                if (loaded != null) {
                    reads.removeFirst();
                    inspect(loaded);
                    if (safeLanding && best != null) return new Result(best, null);
                    continue;
                }
                if (read.saved() != null && !read.saved().isDone()) return null;
                reads.removeFirst();
                Optional<CompoundTag> saved = read.saved() == null ? Optional.empty() : read.saved().join();
                if (saved.isPresent()) {
                    if (savedWithoutOre(saved.get())) continue;
                } else if (read.saved() != null && !predictOreNearby(level, pos)) {
                    continue;
                }
                if (loads >= MAX_CHUNK_LOADS) return new Result(null, Failure.LIMIT);
                loads++;
                chunks.addRegionTicket(SEARCH_TICKET, pos, 0, pos);
                loading = new Loading(pos, requestChunk(level, pos));
                return null;
            }
            return next == candidates.size() || candidates.get(next).minimumDistance() >= bestDistance
                    ? new Result(best, null) : null;
        }

        private void inspect(LevelChunk chunk) {
            BlockPos.MutableBlockPos feet = new BlockPos.MutableBlockPos();
            ChunkPos pos = chunk.getPos();
            for (int x = pos.getMinBlockX(); x <= pos.getMaxBlockX(); x++) {
                for (int z = pos.getMinBlockZ(); z <= pos.getMaxBlockZ(); z++) {
                    long distance = distanceSquared(x, z, origin.getX(), origin.getZ());
                    if (distance >= bestDistance) continue;
                    feet.set(x, surfaceY(chunk, x, z), z);
                    if (!isOreSurface(level, feet)) {
                        continue;
                    }
                    if (safeLanding && !isSafeLanding(level, feet)) continue;
                    bestDistance = distance;
                    best = feet.immutable();
                }
            }
        }
    }

    /** 已经生成过群系且调色板里没有矿石群系，不按新配置重新猜测旧地形。 */
    private static boolean savedWithoutOre(CompoundTag saved) {
        if (!saved.contains("Status", Tag.TAG_STRING)) return false;
        ChunkStatus status = ChunkStatus.byName(saved.getString("Status"));
        if (status == null || !status.isOrAfter(ChunkStatus.BIOMES)) return false;
        boolean hasPalette = false;
        for (Tag section : saved.getList("sections", Tag.TAG_COMPOUND)) {
            var palette = ((CompoundTag) section).getCompound("biomes").getList("palette", Tag.TAG_STRING);
            if (!palette.isEmpty()) hasPalette = true;
            for (int i = 0; i < palette.size(); i++) {
                if (ORE_ID.equals(palette.getString(i))) return false;
            }
        }
        return hasPalette;
    }

    /** 未生成的区块先按整列陆地占多数来预筛；预筛通过也不等于定位成功。 */
    private static boolean predictOreNearby(ServerLevel level, ChunkPos chunk) {
        var chunks = level.getChunkSource();
        var source = chunks.getGenerator().getBiomeSource();
        var sampler = chunks.randomState().sampler();
        int minY = QuartPos.fromBlock(level.getMinBuildHeight());
        int maxY = QuartPos.fromBlock(level.getMaxBuildHeight() - 1);
        int total = maxY - minY + 1;
        int minX = minBiomeSample(chunk.getMinBlockX());
        int maxX = maxBiomeSample(chunk.getMaxBlockX());
        int minZ = minBiomeSample(chunk.getMinBlockZ());
        int maxZ = maxBiomeSample(chunk.getMaxBlockZ());
        for (int x = minX; x <= maxX; x++) {
            for (int z = minZ; z <= maxZ; z++) {
                if (!OreBiomeChunkPatcher.isPatchColumn(QuartPos.toBlock(x), QuartPos.toBlock(z), false)) continue;
                int land = 0;
                for (int y = minY; y <= maxY; y++) {
                    if (OreBiomeLandFilter.isReplaceableLand(source.getNoiseBiome(x, y, z, sampler))) land++;
                    if (OreBiomeChunkPatcher.hasLandMajority(land, total)) return true;
                    if (!OreBiomeChunkPatcher.hasLandMajority(land + maxY - y, total)) break;
                }
            }
        }
        return false;
    }

    private static List<Candidate> candidateChunks(BlockPos origin, int searchRadius,
            OreBiomeSettings.BiomeSize size, long seed, boolean local) {
        Set<Long> seen = new HashSet<>();
        List<Candidate> result = new ArrayList<>();
        if (local) {
            // 找旧群系的落点不套当前档位的遮罩；这片地可能是在另一档位下生成的。
            addCandidates(origin, searchRadius, origin.getX(), origin.getZ(), searchRadius,
                    size, seed, true, seen, result);
        } else {
            for (var patch : OreBiomePatchMask.intersectingPatches(
                    origin.getX(), origin.getZ(), searchRadius, size, seed)) {
                addCandidates(origin, searchRadius, patch.x(), patch.z(), patch.radius() + BIOME_MARGIN,
                        size, seed, false, seen, result);
            }
        }
        result.sort(Comparator.comparingLong(Candidate::minimumDistance)
                .thenComparingInt(candidate -> candidate.chunk().x)
                .thenComparingInt(candidate -> candidate.chunk().z));
        return result;
    }

    private static void addCandidates(BlockPos origin, int searchRadius, double centerX, double centerZ,
            double bound, OreBiomeSettings.BiomeSize size, long seed, boolean local,
            Set<Long> seen, List<Candidate> result) {
        int minX = (int) Math.floor((centerX - bound) / 16);
        int maxX = (int) Math.floor((centerX + bound) / 16);
        int minZ = (int) Math.floor((centerZ - bound) / 16);
        int maxZ = (int) Math.floor((centerZ + bound) / 16);
        long radiusSquared = (long) searchRadius * searchRadius;
        for (int x = minX; x <= maxX; x++) {
            for (int z = minZ; z <= maxZ; z++) {
                double dx = axisDistance(centerX, x * 16, x * 16 + 15);
                double dz = axisDistance(centerZ, z * 16, z * 16 + 15);
                if (dx * dx + dz * dz > bound * bound) continue;
                long ox = (long) axisDistance(origin.getX(), x * 16, x * 16 + 15);
                long oz = (long) axisDistance(origin.getZ(), z * 16, z * 16 + 15);
                long distance = ox * ox + oz * oz;
                if (distance > radiusSquared || !seen.add(ChunkPos.asLong(x, z))) continue;
                var pos = new ChunkPos(x, z);
                if (local || intersectsMask(pos, size, seed)) result.add(new Candidate(pos, distance));
            }
        }
    }

    /** 精筛保守圆斑的边缘，纯坐标计算，遮罩外的区块无需再读磁盘。 */
    private static boolean intersectsMask(ChunkPos pos, OreBiomeSettings.BiomeSize size, long seed) {
        int minX = minBiomeSample(pos.getMinBlockX());
        int maxX = maxBiomeSample(pos.getMaxBlockX());
        int minZ = minBiomeSample(pos.getMinBlockZ());
        int maxZ = maxBiomeSample(pos.getMaxBlockZ());
        for (int x = minX; x <= maxX; x++) {
            for (int z = minZ; z <= maxZ; z++) {
                if (OreBiomePatchMask.allows(QuartPos.toBlock(x), QuartPos.toBlock(z), size, seed)) return true;
            }
        }
        return false;
    }

    private static int minBiomeSample(int block) {
        return QuartPos.fromBlock(block - BIOME_SAMPLE_SHIFT);
    }

    private static int maxBiomeSample(int block) {
        return minBiomeSample(block) + 1;
    }

    private static double axisDistance(double point, int min, int max) {
        return Math.max(0, Math.max(min - point, point - max));
    }

    public static long distanceSquared(int x, int z, int originX, int originZ) {
        long dx = (long) x - originX;
        long dz = (long) z - originZ;
        return dx * dx + dz * dz;
    }

    /** 至少留两格空气、有结实的地面，并避开液体和常见危险地块。 */
    public static boolean isSafeLanding(ServerLevel level, BlockPos feet) {
        var floor = feet.below();
        var state = level.getBlockState(floor);
        return !level.isOutsideBuildHeight(feet.getY() + 1)
                && level.getBlockState(feet).isAir() && level.getBlockState(feet.above()).isAir()
                && state.isFaceSturdy(level, floor, Direction.UP)
                && state.getFluidState().isEmpty()
                && !state.is(Blocks.MAGMA_BLOCK)
                && !state.is(Blocks.CAMPFIRE)
                && !state.is(Blocks.SOUL_CAMPFIRE);
    }
}
