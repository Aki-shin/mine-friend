package dev.minefriend.brain;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import dev.minefriend.world.WorldSnapshotService;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.tags.FluidTags;
import net.minecraft.tags.TagKey;
import net.minecraft.world.entity.Display;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.MobCategory;
import net.minecraft.world.entity.animal.Animal;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.monster.Enemy;
import net.minecraft.world.entity.npc.AbstractVillager;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.VoxelShape;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.IntPredicate;
import java.util.function.Predicate;

/**
 * Package-private honest perception & spatial scan implementation backed by per-bridge scan caches.
 * Must NEVER be added to {@link JsSandboxRuntime}'s ClassShutter allowlist.
 */
final class BotVisionScanner {
    private static final long SCAN_3D_CACHE_TTL_MS = 2500L;
    private static final long SCAN_VIS_CACHE_TTL_MS = 600L;
    private static final long SCAN_SURF_CACHE_TTL_MS = 1500L;
    private static final long SCAN_3D_BUDGET_NS = 2_500_000L;
    private static final long SCAN_VIS_BUDGET_NS = 3_500_000L;
    private static final long SCAN_VIS_QUERY_BUDGET_NS = 12_000_000L;
    private static final long SCAN_SURF_BUDGET_NS = 3_000_000L;

    private record BlockScanCacheEntry(
            long timeMs,
            double px,
            double py,
            double pz,
            String dim,
            BotHardwareBridge.BlockTarget[] results,
            boolean truncated
    ) {}

    private final BridgeTickState state;
    private final Map<String, BlockScanCacheEntry> blockScanCache = new ConcurrentHashMap<>();
    private volatile boolean lastScanTruncated = false;

    @FunctionalInterface
    private interface RadialShellCellVisitor {
        /** Returns {@code false} if a deadline expired inside the visitor and scanning must stop. */
        boolean visit(int wx, int wy, int wz, LevelChunkSection section);
    }

    BotVisionScanner(BridgeTickState state) {
        this.state = state;
    }

    boolean wasLastScanTruncated() {
        return lastScanTruncated;
    }

    void clearCache() {
        blockScanCache.clear();
    }

    private boolean isSoftOrHardExpired(long softDeadlineNs) {
        if (JsSandboxRuntime.isCurrentDeadlineExceeded()) {
            if (state.readOnlyView) {
                JsSandboxRuntime.throwIfDeadlineExceeded();
            }
            return true;
        }
        return (System.nanoTime() - softDeadlineNs) >= 0L;
    }

    private long computeSoftDeadline(long localBudgetNs) {
        long jsRemaining = JsSandboxRuntime.getRemainingBudgetNs();
        long effBudget = Math.min(localBudgetNs, jsRemaining);
        return System.nanoTime() + Math.max(0L, effBudget);
    }

    boolean isTransparentOrOpenFace(BlockPos nb, BlockState nState) {
        Level level = state.level;
        return nState.isAir()
                || !nState.getFluidState().isEmpty()
                || !nState.isCollisionShapeFullBlock(level, nb)
                || !nState.isSolidRender(level, nb);
    }

    private int effectiveLightAt(BlockPos pos) {
        Level level = state.level;
        int bL = level.getBrightness(LightLayer.BLOCK, pos);
        int effSky = Math.max(0, level.getBrightness(LightLayer.SKY, pos) - level.getSkyDarken());
        return Math.max(bL, effSky);
    }

    int getMaxExposedLightIfExposed(BlockPos pos) {
        Level level = state.level;
        if (level == null || !level.isLoaded(pos)) return -1;
        BlockState selfSt = level.getBlockState(pos);
        int best = isTransparentOrOpenFace(pos, selfSt) ? effectiveLightAt(pos) : 0;
        boolean exposed = false;
        BlockPos.MutableBlockPos nb = new BlockPos.MutableBlockPos();
        for (Direction dir : Direction.values()) {
            nb.setWithOffset(pos, dir);
            if (!level.isLoaded(nb)) continue;
            if (isTransparentOrOpenFace(nb, level.getBlockState(nb))) {
                exposed = true;
                int nl = effectiveLightAt(nb);
                if (nl > best) best = nl;
            }
        }
        return exposed ? best : -1;
    }

    boolean hasExposedFaceLoaded(BlockPos pos) {
        return getMaxExposedLightIfExposed(pos) >= 0;
    }

    int getMaxExposedLight(BlockPos pos) {
        return Math.max(0, getMaxExposedLightIfExposed(pos));
    }

    boolean hasOpaqueLavaBetween(Vec3 from, Vec3 to, BlockPos ignoreTarget) {
        return WorldSnapshotService.hasOpaqueLavaBetween(state.level, state.player, from, to, ignoreTarget, 64);
    }

    boolean hasEntityLos(Entity target) {
        return WorldSnapshotService.hasVisualEntityLos(state.level, state.player, target);
    }

    boolean hasBlockLos(int x, int y, int z) {
        return WorldSnapshotService.hasVisualBlockLos(state.level, state.player, new BlockPos(x, y, z), 64);
    }

    boolean canSenseBlockAt(int x, int y, int z) {
        Level level = state.level;
        Player player = state.player;
        if (level == null || player == null) return false;
        BlockPos bp = new BlockPos(x, y, z);
        if (!level.isLoaded(bp)) return false;
        double distSq = bp.distToCenterSqr(player.getEyePosition());
        if (distSq <= dev.minefriend.world.PerceptionPolicy.NEAR_BLOCK_RADIUS_SQ || bp.equals(player.blockPosition().below())) return true;
        boolean recentlyInteracted = bp.equals(state.lastInteractedBlockPos)
                && (System.currentTimeMillis() - state.lastInteractedBlockMs) <= 5000L;
        if (recentlyInteracted && distSq <= 256.0) return true;
        return distSq <= dev.minefriend.world.PerceptionPolicy.FRIEND_ACTION_LOS_MAX_DIST * dev.minefriend.world.PerceptionPolicy.FRIEND_ACTION_LOS_MAX_DIST
                && hasExposedFaceLoaded(bp);
    }

    BotHardwareBridge.BlockTarget[] scanVisibleBlocks(String filterSubstr, int radius, int verticalRange, int maxResults, int minLight) {
        Level level = state.level;
        Player player = state.player;
        if (level == null || player == null || filterSubstr == null || filterSubstr.isBlank()) {
            lastScanTruncated = false;
            return new BotHardwareBridge.BlockTarget[0];
        }
        String needle = filterSubstr.toLowerCase(Locale.ROOT).trim();
        Set<Block> matching = BridgeTickState.resolveMatchingBlocks(needle);
        if (matching.isEmpty()) {
            lastScanTruncated = false;
            return new BotHardwareBridge.BlockTarget[0];
        }

        int r = Math.max(1, Math.min(24, radius));
        int vr = Math.max(1, Math.min(12, verticalRange));
        int limit = Math.max(1, Math.min(64, maxResults));
        int minL = Math.max(0, Math.min(15, minLight));

        Vec3 playerPos = player.position();
        Vec3 eyePos = player.getEyePosition();
        String dim = level.dimension().location().toString();
        long nowMs = System.currentTimeMillis();
        String cacheKey = "vis:" + needle + ":" + r + ":" + vr + ":" + limit + ":" + minL;

        BotHardwareBridge.BlockTarget[] cached = tryRevalidateCache(
                cacheKey, matching, nowMs, SCAN_VIS_CACHE_TTL_MS, 0.25, eyePos, playerPos, dim, true, minL);
        if (cached != null) {
            BlockScanCacheEntry rawEntry = blockScanCache.get(cacheKey);
            lastScanTruncated = rawEntry != null && rawEntry.truncated;
            return cached;
        }

        BlockPos center = player.blockPosition();
        Predicate<BlockState> sectionPred = st -> matching.contains(st.getBlock());
        long deadlineNs = computeSoftDeadline(state.readOnlyView ? SCAN_VIS_QUERY_BUDGET_NS : SCAN_VIS_BUDGET_NS);

        BlockPos.MutableBlockPos cur = new BlockPos.MutableBlockPos();
        List<BotHardwareBridge.BlockTarget> found = new ArrayList<>();
        int[] losChecks = new int[]{0};

        boolean timedOut = visitChebyshevRadial(
                level, center, r, vr, deadlineNs, sectionPred,
                (wx, wy, wz, section) -> {
                    BlockState st = section.getBlockState(wx & 15, wy & 15, wz & 15);
                    Block blk = st.getBlock();
                    if (!matching.contains(blk)) return true;
                    cur.set(wx, wy, wz);
                    int exposedLight = getMaxExposedLightIfExposed(cur);
                    if (exposedLight < minL) return true;
                    if ((losChecks[0]++ & 15) == 0 && isSoftOrHardExpired(deadlineNs)) {
                        return false;
                    }
                    double dist = Math.sqrt(cur.distToCenterSqr(playerPos));
                    float spd = st.getDestroySpeed(level, cur);
                    found.add(new BotHardwareBridge.BlockTarget(cur.immutable(), BridgeTickState.blockId(blk), dist, spd));
                    return true;
                },
                shell -> {
                    if (found.size() <= limit) return false;
                    found.sort(Comparator.comparingDouble(b -> b.distance));
                    return shell > found.get(limit - 1).distance;
                }
        );

        found.sort(Comparator.comparingDouble(b -> b.distance));
        boolean countTruncated = found.size() > limit;
        List<BotHardwareBridge.BlockTarget> capped = countTruncated ? found.subList(0, limit) : found;
        boolean trunc = timedOut || countTruncated;
        lastScanTruncated = trunc;
        BotHardwareBridge.BlockTarget[] out = capped.toArray(new BotHardwareBridge.BlockTarget[0]);
        if (!timedOut) {
            putScanCache(cacheKey, nowMs, eyePos, dim, out, trunc);
        }
        return out;
    }

    boolean canInspectBlockDetails(int x, int y, int z) {
        Level level = state.level;
        Player player = state.player;
        BlockPos bp = new BlockPos(x, y, z);
        if (level == null || player == null || !level.isLoaded(bp)) return false;
        double distSq = bp.distToCenterSqr(player.getEyePosition());
        if (distSq > dev.minefriend.world.PerceptionPolicy.MAX_INSPECT_RADIUS * dev.minefriend.world.PerceptionPolicy.MAX_INSPECT_RADIUS) return false;
        if (dev.minefriend.world.PerceptionPolicy.canInspectBlock(player, bp)) return true;
        boolean recentlyInteracted = bp.equals(state.lastInteractedBlockPos)
                && (System.currentTimeMillis() - state.lastInteractedBlockMs) <= 5000L;
        return recentlyInteracted || hasExposedFaceLoaded(bp);
    }

    String getBlockEntityNbtJson(int x, int y, int z) {
        if (!canInspectBlockDetails(x, y, z)) {
            return "{}";
        }
        Level level = state.level;
        BlockPos bp = new BlockPos(x, y, z);
        BlockEntity be = level.getBlockEntity(bp);
        if (be == null) return "{}";

        JsonObject beObj = new JsonObject();
        var beKey = BuiltInRegistries.BLOCK_ENTITY_TYPE.getKey(be.getType());
        beObj.addProperty("type", beKey != null ? beKey.toString() : be.getClass().getName());
        try {
            CompoundTag tag = be.getUpdateTag(level.registryAccess());
            String nbtStr = tag != null ? tag.toString() : "{}";
            if (nbtStr.length() > 1600) {
                nbtStr = nbtStr.substring(0, 1600) + "...(truncated)";
            }
            beObj.addProperty("synced_nbt", nbtStr);
        } catch (Exception e) {
            beObj.addProperty("nbt_note", "Unavailable: " + e.getMessage());
        }
        return BridgeTickState.COMPACT_GSON.toJson(beObj);
    }

    BotHardwareBridge.BlockTarget[] scanBlockEntities(int radius, int verticalRange, int maxResults) {
        Level level = state.level;
        Player player = state.player;
        if (level == null || player == null) {
            lastScanTruncated = false;
            return new BotHardwareBridge.BlockTarget[0];
        }
        int r = Math.max(1, Math.min(24, radius));
        int vr = Math.max(1, Math.min(12, verticalRange));
        int limit = Math.max(1, Math.min(64, maxResults));

        Vec3 playerPos = player.position();
        BlockPos center = player.blockPosition();
        int minX = center.getX() - r;
        int maxX = center.getX() + r;
        int minZ = center.getZ() - r;
        int maxZ = center.getZ() + r;
        int minY = Math.max(level.getMinBuildHeight(), center.getY() - vr);
        int maxY = Math.min(level.getMaxBuildHeight() - 1, center.getY() + vr);

        List<int[]> chunks = collectSortedLoadedChunks(center.getX() >> 4, center.getZ() >> 4,
                minX >> 4, maxX >> 4, minZ >> 4, maxZ >> 4);
        long deadlineNs = computeSoftDeadline(state.readOnlyView ? SCAN_VIS_QUERY_BUDGET_NS : SCAN_VIS_BUDGET_NS);
        List<BotHardwareBridge.BlockTarget> found = new ArrayList<>();
        boolean timedOut = false;
        int checks = 0;

        outer:
        for (int[] cInfo : chunks) {
            if (found.size() >= limit) {
                found.sort(Comparator.comparingDouble(b -> b.distance));
                double kthDist = found.get(limit - 1).distance;
                int cMinX = cInfo[0] << 4;
                int cMaxX = cMinX + 15;
                int cMinZ = cInfo[1] << 4;
                int cMaxZ = cMinZ + 15;
                double dx = playerPos.x < cMinX ? (cMinX - playerPos.x) : (playerPos.x > cMaxX + 1 ? (playerPos.x - (cMaxX + 1)) : 0.0);
                double dz = playerPos.z < cMinZ ? (cMinZ - playerPos.z) : (playerPos.z > cMaxZ + 1 ? (playerPos.z - (cMaxZ + 1)) : 0.0);
                if (Math.hypot(dx, dz) > kthDist) {
                    break;
                }
            }
            if (isSoftOrHardExpired(deadlineNs)) {
                timedOut = true;
                break;
            }
            LevelChunk chunk = level.getChunk(cInfo[0], cInfo[1]);
            List<BlockPos> candidates = new ArrayList<>();
            for (BlockPos bePos : chunk.getBlockEntities().keySet()) {
                int bx = bePos.getX();
                int by = bePos.getY();
                int bz = bePos.getZ();
                if (bx < minX || bx > maxX || bz < minZ || bz > maxZ || by < minY || by > maxY) continue;
                candidates.add(bePos);
            }
            if (candidates.size() > 1) {
                candidates.sort(Comparator.comparingDouble(p -> p.distToCenterSqr(playerPos)));
            }
            for (BlockPos bePos : candidates) {
                int bx = bePos.getX();
                int by = bePos.getY();
                int bz = bePos.getZ();
                if ((checks++ & 15) == 0 && isSoftOrHardExpired(deadlineNs)) {
                    timedOut = true;
                    break outer;
                }
                if (!hasExposedFaceLoaded(bePos)) continue;
                BlockState st = level.getBlockState(bePos);
                double dist = Math.sqrt(bePos.distToCenterSqr(playerPos));
                found.add(new BotHardwareBridge.BlockTarget(bePos.immutable(), BridgeTickState.blockId(st.getBlock()), dist, st.getDestroySpeed(level, bePos)));
            }
        }
        found.sort(Comparator.comparingDouble(b -> b.distance));
        boolean countTruncated = found.size() > limit;
        if (countTruncated) {
            found = found.subList(0, limit);
        }
        lastScanTruncated = timedOut || countTruncated;
        return found.toArray(new BotHardwareBridge.BlockTarget[0]);
    }

    String scanDistinctBlocks(int radius, int verticalRange, int maxResults) {
        Level level = state.level;
        Player player = state.player;
        if (level == null || player == null) {
            lastScanTruncated = false;
            return "[]";
        }
        int r = Math.max(1, Math.min(16, radius));
        int vr = Math.max(1, Math.min(8, verticalRange));
        int limit = Math.max(1, Math.min(64, maxResults));

        Vec3 playerPos = player.position();
        BlockPos center = player.blockPosition();
        long deadlineNs = computeSoftDeadline(state.readOnlyView ? SCAN_VIS_QUERY_BUDGET_NS : SCAN_VIS_BUDGET_NS);

        final class BlockClusterAcc {
            final String id;
            int count = 0;
            int nx, ny, nz;
            double minDist = Double.MAX_VALUE;
            boolean hasBe = false;
            BlockClusterAcc(String id) { this.id = id; }
        }

        Map<String, BlockClusterAcc> byId = new LinkedHashMap<>();
        BlockPos.MutableBlockPos cur = new BlockPos.MutableBlockPos();
        int[] checks = new int[]{0};

        boolean timedOut = visitChebyshevRadial(
                level, center, r, vr, deadlineNs, null,
                (wx, wy, wz, section) -> {
                    BlockState st = section.getBlockState(wx & 15, wy & 15, wz & 15);
                    if (st.isAir()) return true;
                    cur.set(wx, wy, wz);
                    if (!hasExposedFaceLoaded(cur)) return true;
                    if ((checks[0]++ & 15) == 0 && isSoftOrHardExpired(deadlineNs)) {
                        return false;
                    }
                    String id = BridgeTickState.blockId(st.getBlock());
                    double dist = Math.sqrt(cur.distToCenterSqr(playerPos));
                    BlockClusterAcc acc = byId.computeIfAbsent(id, BlockClusterAcc::new);
                    acc.count++;
                    if (st.hasBlockEntity()) acc.hasBe = true;
                    if (dist < acc.minDist) {
                        acc.minDist = dist;
                        acc.nx = wx;
                        acc.ny = wy;
                        acc.nz = wz;
                    }
                    return true;
                },
                null
        );

        List<BlockClusterAcc> sorted = new ArrayList<>(byId.values());
        sorted.sort(Comparator.comparingDouble(a -> a.minDist));
        boolean countTruncated = sorted.size() > limit;
        if (countTruncated) sorted = sorted.subList(0, limit);
        lastScanTruncated = timedOut || countTruncated;

        JsonArray arr = new JsonArray();
        for (BlockClusterAcc a : sorted) {
            JsonObject o = new JsonObject();
            o.addProperty("id", a.id);
            o.addProperty("count", a.count);
            JsonObject nearest = new JsonObject();
            nearest.addProperty("x", a.nx);
            nearest.addProperty("y", a.ny);
            nearest.addProperty("z", a.nz);
            o.add("nearest", nearest);
            o.addProperty("dist", Math.round(a.minDist * 100.0) / 100.0);
            o.addProperty("hasBlockEntity", a.hasBe);
            arr.add(o);
        }
        return BridgeTickState.COMPACT_GSON.toJson(arr);
    }

    private boolean visitChebyshevRadial(
            Level level,
            BlockPos center,
            int r,
            int vr,
            long deadlineNs,
            Predicate<BlockState> sectionPred,
            RadialShellCellVisitor visitor,
            IntPredicate stopAfterShell
    ) {
        int minX = center.getX() - r;
        int maxX = center.getX() + r;
        int minZ = center.getZ() - r;
        int maxZ = center.getZ() + r;
        int minY = Math.max(level.getMinBuildHeight(), center.getY() - vr);
        int maxY = Math.min(level.getMaxBuildHeight() - 1, center.getY() + vr);
        if (minY > maxY) return false;

        int minCx = minX >> 4;
        int maxCx = maxX >> 4;
        int minCz = minZ >> 4;
        int maxCz = maxZ >> 4;
        int gw = maxCx - minCx + 1;
        int gd = maxCz - minCz + 1;
        LevelChunk[][] chunkGrid = new LevelChunk[gw][gd];
        int minSecIdx = Math.max(0, level.getSectionIndex(minY));
        int maxSecIdx = Math.min(level.getSectionsCount() - 1, level.getSectionIndex(maxY));
        int secSpan = Math.max(1, maxSecIdx - minSecIdx + 1);
        boolean[] sectionEligibleFlat = new boolean[gw * gd * secSpan];

        for (int cx = minCx; cx <= maxCx; cx++) {
            for (int cz = minCz; cz <= maxCz; cz++) {
                if (!level.hasChunk(cx, cz)) continue;
                LevelChunk chunk = level.getChunk(cx, cz);
                int gx = cx - minCx;
                int gz = cz - minCz;
                chunkGrid[gx][gz] = chunk;
                LevelChunkSection[] sections = chunk.getSections();
                int baseOffset = (gx * gd + gz) * secSpan;
                for (int si = minSecIdx; si <= maxSecIdx && si < sections.length; si++) {
                    LevelChunkSection sec = sections[si];
                    if (sec != null && !sec.hasOnlyAir() && (sectionPred == null || sec.maybeHas(sectionPred))) {
                        sectionEligibleFlat[baseOffset + (si - minSecIdx)] = true;
                    }
                }
            }
        }

        int totalY = maxY - minY + 1;
        int[] wyOrder = new int[totalY];
        int[] secRelOrder = new int[totalY];
        int yIdx = 0;
        int maxAbsDy = Math.max(center.getY() - minY, maxY - center.getY());
        if (center.getY() >= minY && center.getY() <= maxY) {
            wyOrder[yIdx] = center.getY();
            secRelOrder[yIdx] = level.getSectionIndex(center.getY()) - minSecIdx;
            yIdx++;
        }
        for (int d = 1; d <= maxAbsDy; d++) {
            int up = center.getY() + d;
            if (up >= minY && up <= maxY) {
                wyOrder[yIdx] = up;
                secRelOrder[yIdx] = level.getSectionIndex(up) - minSecIdx;
                yIdx++;
            }
            int down = center.getY() - d;
            if (down >= minY && down <= maxY) {
                wyOrder[yIdx] = down;
                secRelOrder[yIdx] = level.getSectionIndex(down) - minSecIdx;
                yIdx++;
            }
        }

        int[] checkCounter = new int[]{0};
        for (int shell = 0; shell <= r; shell++) {
            if (isSoftOrHardExpired(deadlineNs)) return true;
            if (shell == 0) {
                if (visitChebyshevColumn(center.getX(), center.getZ(), minCx, minCz, gd, minSecIdx, secSpan,
                        chunkGrid, sectionEligibleFlat, wyOrder, secRelOrder, deadlineNs, checkCounter, visitor)) {
                    return true;
                }
            } else {
                for (int dx = -shell; dx <= shell; dx++) {
                    if (visitChebyshevColumn(center.getX() + dx, center.getZ() - shell, minCx, minCz, gd, minSecIdx, secSpan,
                            chunkGrid, sectionEligibleFlat, wyOrder, secRelOrder, deadlineNs, checkCounter, visitor)) {
                        return true;
                    }
                    if (visitChebyshevColumn(center.getX() + dx, center.getZ() + shell, minCx, minCz, gd, minSecIdx, secSpan,
                            chunkGrid, sectionEligibleFlat, wyOrder, secRelOrder, deadlineNs, checkCounter, visitor)) {
                        return true;
                    }
                }
                for (int dz = -shell + 1; dz <= shell - 1; dz++) {
                    if (visitChebyshevColumn(center.getX() - shell, center.getZ() + dz, minCx, minCz, gd, minSecIdx, secSpan,
                            chunkGrid, sectionEligibleFlat, wyOrder, secRelOrder, deadlineNs, checkCounter, visitor)) {
                        return true;
                    }
                    if (visitChebyshevColumn(center.getX() + shell, center.getZ() + dz, minCx, minCz, gd, minSecIdx, secSpan,
                            chunkGrid, sectionEligibleFlat, wyOrder, secRelOrder, deadlineNs, checkCounter, visitor)) {
                        return true;
                    }
                }
            }
            if (stopAfterShell != null && stopAfterShell.test(shell)) {
                return false;
            }
        }
        return false;
    }

    private boolean visitChebyshevColumn(
            int wx, int wz, int minCx, int minCz, int gd, int minSecIdx, int secSpan,
            LevelChunk[][] chunkGrid, boolean[] sectionEligibleFlat,
            int[] wyOrder, int[] secRelOrder,
            long deadlineNs, int[] checkCounter,
            RadialShellCellVisitor visitor
    ) {
        int gx = (wx >> 4) - minCx;
        int gz = (wz >> 4) - minCz;
        if (gx < 0 || gx >= chunkGrid.length || gz < 0 || gz >= gd) return false;
        LevelChunk chunk = chunkGrid[gx][gz];
        if (chunk == null) return false;
        LevelChunkSection[] sections = chunk.getSections();
        int baseOffset = (gx * gd + gz) * secSpan;
        for (int i = 0; i < wyOrder.length; i++) {
            if ((checkCounter[0]++ & 255) == 0 && isSoftOrHardExpired(deadlineNs)) {
                return true;
            }
            int rel = secRelOrder[i];
            if (rel < 0 || rel >= secSpan || !sectionEligibleFlat[baseOffset + rel]) continue;
            if (!visitor.visit(wx, wyOrder[i], wz, sections[minSecIdx + rel])) {
                return true;
            }
        }
        return false;
    }

    BotHardwareBridge.BlockTarget[] scanBlocks(String filterSubstr, int radius, int verticalRange, int maxResults) {
        return scanVisibleBlocks(filterSubstr, radius, verticalRange, maxResults, 0);
    }

    BotHardwareBridge.BlockTarget[] scanSurfaceBlocks(String filterSubstr, int radius, int maxResults) {
        Level level = state.level;
        Player player = state.player;
        if (level == null || player == null || filterSubstr == null || filterSubstr.isBlank()) {
            lastScanTruncated = false;
            return new BotHardwareBridge.BlockTarget[0];
        }
        String needle = filterSubstr.toLowerCase(Locale.ROOT).trim();
        Set<Block> matching = BridgeTickState.resolveMatchingBlocks(needle);
        if (matching.isEmpty()) {
            lastScanTruncated = false;
            return new BotHardwareBridge.BlockTarget[0];
        }

        int r = Math.max(4, Math.min(48, radius));
        int limit = Math.max(1, Math.min(48, maxResults));

        Vec3 playerPos = player.position();
        String dim = level.dimension().location().toString();
        long nowMs = System.currentTimeMillis();
        String cacheKey = "surf:" + needle + ":" + r + ":" + limit;

        BotHardwareBridge.BlockTarget[] cached = tryRevalidateCache(
                cacheKey, matching, nowMs, SCAN_SURF_CACHE_TTL_MS, 2.25, playerPos, playerPos, dim, true, 0);
        if (cached != null) {
            BlockScanCacheEntry rawEntry = blockScanCache.get(cacheKey);
            lastScanTruncated = rawEntry != null && rawEntry.truncated;
            return cached;
        }

        BlockPos center = player.blockPosition();
        int minX = center.getX() - r;
        int maxX = center.getX() + r;
        int minZ = center.getZ() - r;
        int maxZ = center.getZ() + r;
        int minY = level.getMinBuildHeight();
        int maxY = level.getMaxBuildHeight() - 1;

        List<int[]> chunks = collectSortedLoadedChunks(center.getX() >> 4, center.getZ() >> 4,
                minX >> 4, maxX >> 4, minZ >> 4, maxZ >> 4);
        Predicate<BlockState> sectionPred = st -> matching.contains(st.getBlock());
        long deadlineNs = computeSoftDeadline(SCAN_SURF_BUDGET_NS);

        BlockPos.MutableBlockPos cur = new BlockPos.MutableBlockPos();
        List<BotHardwareBridge.BlockTarget> found = new ArrayList<>();
        boolean timedOut = false;
        int checks = 0;

        outer:
        for (int[] cInfo : chunks) {
            if (found.size() >= limit) {
                found.sort(Comparator.comparingDouble(b -> b.distance));
                double kthDist = found.get(limit - 1).distance;
                int cMinX = cInfo[0] << 4;
                int cMaxX = cMinX + 15;
                int cMinZ = cInfo[1] << 4;
                int cMaxZ = cMinZ + 15;
                double dx = playerPos.x < cMinX ? (cMinX - playerPos.x) : (playerPos.x > cMaxX + 1 ? (playerPos.x - (cMaxX + 1)) : 0.0);
                double dz = playerPos.z < cMinZ ? (cMinZ - playerPos.z) : (playerPos.z > cMaxZ + 1 ? (playerPos.z - (cMaxZ + 1)) : 0.0);
                if (Math.hypot(dx, dz) > kthDist) {
                    break;
                }
            }
            if (isSoftOrHardExpired(deadlineNs)) {
                timedOut = true;
                break;
            }
            int chunkX = cInfo[0];
            int chunkZ = cInfo[1];
            int chunkDistSq = cInfo[2];
            if (found.size() >= limit * 3 && chunkDistSq > 4) break;

            LevelChunk chunk = level.getChunk(chunkX, chunkZ);
            LevelChunkSection[] sections = chunk.getSections();

            boolean chunkHasMatch = false;
            for (LevelChunkSection sec : sections) {
                if (sec != null && !sec.hasOnlyAir() && sec.maybeHas(sectionPred)) {
                    chunkHasMatch = true;
                    break;
                }
            }
            if (!chunkHasMatch) continue;

            int baseWorldX = chunkX << 4;
            int baseWorldZ = chunkZ << 4;
            int lx0 = Math.max(0, minX - baseWorldX);
            int lx1 = Math.min(15, maxX - baseWorldX);
            int lz0 = Math.max(0, minZ - baseWorldZ);
            int lz1 = Math.min(15, maxZ - baseWorldZ);
            int step = chunkDistSq > 4 ? 2 : 1;

            for (int lx = lx0; lx <= lx1; lx += step) {
                int wx = baseWorldX + lx;
                for (int lz = lz0; lz <= lz1; lz += step) {
                    int hNoLeaves = chunk.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, lx, lz);
                    int hAll = chunk.getHeight(Heightmap.Types.MOTION_BLOCKING, lx, lz);
                    int yStart = Math.max(minY, Math.min(hNoLeaves, hAll) - 8);
                    int yEnd = Math.min(maxY, Math.max(hNoLeaves, hAll) + 2);
                    int wz = baseWorldZ + lz;

                    for (int wy = yStart; wy <= yEnd; wy++) {
                        if ((checks++ & 255) == 0 && isSoftOrHardExpired(deadlineNs)) {
                            timedOut = true;
                            break outer;
                        }
                        int sIdx = level.getSectionIndex(wy);
                        if (sIdx < 0 || sIdx >= sections.length) continue;
                        LevelChunkSection sec = sections[sIdx];
                        if (sec == null || sec.hasOnlyAir()) continue;
                        BlockState st = sec.getBlockState(lx, wy & 15, lz);
                        Block blk = st.getBlock();
                        if (matching.contains(blk)) {
                            cur.set(wx, wy, wz);
                            if (!hasExposedFaceLoaded(cur)) continue;
                            double dist = Math.sqrt(cur.distToCenterSqr(playerPos));
                            float spd = st.getDestroySpeed(level, cur);
                            found.add(new BotHardwareBridge.BlockTarget(cur.immutable(), BridgeTickState.blockId(blk), dist, spd));
                        }
                    }
                }
            }
        }

        found.sort(Comparator.comparingDouble(b -> b.distance));
        boolean countTruncated = found.size() > limit;
        if (countTruncated) {
            found = found.subList(0, limit);
        }
        boolean trunc = timedOut || countTruncated;
        lastScanTruncated = trunc;
        BotHardwareBridge.BlockTarget[] out = found.toArray(new BotHardwareBridge.BlockTarget[0]);
        if (!timedOut) {
            putScanCache(cacheKey, nowMs, playerPos, dim, out, trunc);
        }
        return out;
    }

    BotHardwareBridge.EntityView[] scanEntities(String filterOrCategory, double maxDist, boolean requireLos, int maxResults) {
        Level level = state.level;
        Player player = state.player;
        if (level == null || player == null) return new BotHardwareBridge.EntityView[0];
        double rad = Math.max(1.0, Math.min(48.0, maxDist));
        int limit = Math.max(1, Math.min(64, maxResults));
        String filt = filterOrCategory == null ? "all" : filterOrCategory.toLowerCase(Locale.ROOT).trim();
        TagKey<EntityType<?>> entityTagKey = null;
        if (filt.startsWith("#")) {
            ResourceLocation rl = ResourceLocation.tryParse(filt.substring(1).trim());
            if (rl == null) return new BotHardwareBridge.EntityView[0];
            entityTagKey = TagKey.create(Registries.ENTITY_TYPE, rl);
        }

        AABB box = player.getBoundingBox().inflate(rad);
        List<Entity> rawList = new ArrayList<>(level.getEntities(player, box,
                e -> e.isAlive() && !e.isSpectator() && !(e instanceof Display) && !e.isInvisibleTo(player)));
        rawList.sort(Comparator.comparingDouble(player::distanceToSqr));

        List<BotHardwareBridge.EntityView> out = new ArrayList<>();
        for (Entity e : rawList) {
            if (dev.minefriend.world.PerceptionPolicy.isFakePlayerClass(e.getClass())) continue;
            if (player.distanceTo(e) > rad) continue;
            boolean matches;
            if (entityTagKey != null) {
                matches = e.getType().is(entityTagKey);
            } else {
                matches = switch (filt) {
                    case "", "all" -> true;
                    case "monster", "hostile" -> (e instanceof Enemy) || e.getType().getCategory() == MobCategory.MONSTER;
                    case "animal" -> e instanceof Animal;
                    case "item", "drop" -> e instanceof ItemEntity;
                    case "villager" -> e instanceof AbstractVillager;
                    case "player" -> e instanceof Player;
                    default -> BuiltInRegistries.ENTITY_TYPE.getKey(e.getType()).toString().toLowerCase(Locale.ROOT).contains(filt);
                };
            }
            if (!matches) continue;
            boolean vis = hasEntityLos(e);
            if (e instanceof Player p && p != state.friendEntity
                    && dev.minefriend.world.PerceptionPolicy.isRealHumanPlayerInLevel(p) && !vis) {
                continue;
            }
            if (requireLos && !vis) continue;
            out.add(new BotHardwareBridge.EntityView(player, e, vis));
            if (out.size() >= limit) break;
        }
        return out.toArray(new BotHardwareBridge.EntityView[0]);
    }

    private List<int[]> collectSortedLoadedChunks(int pcx, int pcz, int minCx, int maxCx, int minCz, int maxCz) {
        Level level = state.level;
        Player player = state.player;
        double px = player != null ? player.getX() : ((pcx << 4) + 8.0);
        double pz = player != null ? player.getZ() : ((pcz << 4) + 8.0);
        List<int[]> chunks = new ArrayList<>();
        for (int cx = minCx; cx <= maxCx; cx++) {
            int cMinX = cx << 4;
            int cMaxX = cMinX + 16;
            double dx = px < cMinX ? (cMinX - px) : (px > cMaxX ? (px - cMaxX) : 0.0);
            for (int cz = minCz; cz <= maxCz; cz++) {
                if (!level.hasChunk(cx, cz)) continue;
                int cMinZ = cz << 4;
                int cMaxZ = cMinZ + 16;
                double dz = pz < cMinZ ? (cMinZ - pz) : (pz > cMaxZ ? (pz - cMaxZ) : 0.0);
                int key = (int) Math.min(Integer.MAX_VALUE, Math.round((dx * dx + dz * dz) * 16.0));
                chunks.add(new int[]{cx, cz, key});
            }
        }
        chunks.sort(Comparator.comparingInt(a -> a[2]));
        return chunks;
    }

    private BotHardwareBridge.BlockTarget[] tryRevalidateCache(
            String cacheKey, Set<Block> matching, long nowMs, long ttlMs,
            double moveThreshSq, Vec3 refPos, Vec3 distOrigin, String dim, boolean requireVisible, int minLight
    ) {
        Level level = state.level;
        BlockScanCacheEntry entry = blockScanCache.get(cacheKey);
        if (entry == null) return null;
        if (nowMs - entry.timeMs >= ttlMs || !dim.equals(entry.dim)) return null;
        double dx = refPos.x - entry.px;
        double dy = refPos.y - entry.py;
        double dz = refPos.z - entry.pz;
        if (dx * dx + dy * dy + dz * dz > moveThreshSq) return null;

        if (entry.results.length == 0) {
            return (!requireVisible && (nowMs - entry.timeMs) < 250L && (dx * dx + dy * dy + dz * dz) <= 0.25)
                    ? entry.results : null;
        }
        BlockPos.MutableBlockPos cur = new BlockPos.MutableBlockPos();
        List<BotHardwareBridge.BlockTarget> valid = new ArrayList<>(entry.results.length);
        for (BotHardwareBridge.BlockTarget t : entry.results) {
            cur.set(t.x, t.y, t.z);
            if (!level.isLoaded(cur)) continue;
            BlockState st = level.getBlockState(cur);
            if (matching.contains(st.getBlock())) {
                if (requireVisible) {
                    int exposedLight = getMaxExposedLightIfExposed(cur);
                    if (exposedLight < minLight) continue;
                }
                double dist = Math.sqrt(cur.distToCenterSqr(distOrigin));
                valid.add(new BotHardwareBridge.BlockTarget(cur.immutable(), t.id, dist, t.destroySpeed));
            }
        }
        if (valid.isEmpty()) {
            blockScanCache.remove(cacheKey);
            return null;
        }
        valid.sort(Comparator.comparingDouble(b -> b.distance));
        return valid.toArray(new BotHardwareBridge.BlockTarget[0]);
    }

    private void putScanCache(String key, long nowMs, Vec3 pos, String dim, BotHardwareBridge.BlockTarget[] results) {
        putScanCache(key, nowMs, pos, dim, results, false);
    }

    private void putScanCache(String key, long nowMs, Vec3 pos, String dim, BotHardwareBridge.BlockTarget[] results, boolean truncated) {
        if (blockScanCache.size() > 32) {
            blockScanCache.clear();
        }
        blockScanCache.put(key, new BlockScanCacheEntry(nowMs, pos.x, pos.y, pos.z, dim, results, truncated));
    }
}
