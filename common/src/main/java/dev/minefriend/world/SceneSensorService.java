package dev.minefriend.world;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import dev.minefriend.memory.AgentStateService;
import dev.minefriend.memory.WorldMapService;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.level.material.MapColor;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Main-thread-only, zero-chunk-load, mod-agnostic scene &amp; far-field horizon sensor.
 * Produces a compact (&lt;= 2048 bytes UTF-8) spatial summary in compass coordinates ({@code N..NW})
 * paired with a coarse non-flapping signature for per-cursor {@code StateDiffTracker} gating.
 */
public final class SceneSensorService {
    public static final int MAX_SCENE_BYTES = 2_048;
    private static final int GRID_HALF = 4; // 9x9
    private static final int GRID_STEP = 4; // 36x36m
    private static final int HORIZON_MAX_DIST = 96;
    private static final int HORIZON_STEP = 8;
    private static final double ENCLOSED_RAY_DIST = 24.0;
    private static final String[] COMPASS = {"N", "NE", "E", "SE", "S", "SW", "W", "NW"};
    private static final double[][] COMPASS_VEC = {
            {0, -1},
            {0.70710678, -0.70710678},
            {1, 0},
            {0.70710678, 0.70710678},
            {0, 1},
            {-0.70710678, 0.70710678},
            {-1, 0},
            {-0.70710678, -0.70710678}
    };
    private static final String SYMBOL_POOL = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789";
    private static final Gson COMPACT_GSON = new Gson();

    public record SceneResult(JsonObject scene, String signature) {}
    public record RawLandmark(String name, String kind, double x, double y, double z) {}

    private SceneSensorService() {}

    public static SceneResult buildScene(
            Level level,
            Player observer,
            WorldMapService worldMapOrNull,
            AgentStateService agentStateOrNull
    ) {
        if (level == null || observer == null) {
            return new SceneResult(new JsonObject(), "");
        }
        String dim = level.dimension().location().toString();
        double ox = observer.getX();
        double oy = observer.getY();
        double oz = observer.getZ();
        int bx = (int) Math.floor(ox);
        int by = (int) Math.floor(oy);
        int bz = (int) Math.floor(oz);

        Map<Long, LevelChunk> chunkCache = new HashMap<>(64);
        LevelChunk selfChunk = getLoadedChunk(level, chunkCache, bx >> 4, bz >> 4);
        String biome = (selfChunk != null)
                ? selfChunk.getNoiseBiome((bx & 15) >> 2, Math.max(level.getMinBuildHeight(), by) >> 2, (bz & 15) >> 2)
                        .unwrapKey().map(k -> k.location().toString()).orElse("unknown")
                : "unknown";
        String mode = classifyMode(level, observer, chunkCache);

        JsonObject scene = new JsonObject();
        scene.addProperty("mode", mode);
        scene.addProperty("self_facing", compassFromYaw(observer.getYRot()));

        StringBuilder coarseSectorDigest = new StringBuilder();
        if ("outdoor".equals(mode)) {
            buildOutdoorScene(level, observer, bx, by, bz, biome, chunkCache, scene, coarseSectorDigest);
        } else {
            buildEnclosedScene(level, observer, chunkCache, scene, coarseSectorDigest);
        }

        // Landmarks + inside_zones (strictly same dimension, deduplicated <= 8m or same name)
        List<String> insideZones = List.of();
        List<RawLandmark> candidates = new ArrayList<>();
        if (worldMapOrNull != null) {
            WorldMapService.NearestLandmarksResult mapRes = worldMapOrNull.findNearestLandmarks(dim, ox, oy, oz, 8);
            insideZones = mapRes.insideZones();
            for (WorldMapService.LandmarkHit hit : mapRes.landmarks()) {
                candidates.add(new RawLandmark(hit.name(), hit.kind(), hit.x(), hit.y(), hit.z()));
            }
        }
        if (agentStateOrNull != null) {
            for (AgentStateService.LtmPlaceHit p : agentStateOrNull.findNearestLtmPlaces(dim, ox, oy, oz, 6)) {
                candidates.add(new RawLandmark(p.name(), "place", p.x(), p.y(), p.z()));
            }
        }
        List<RawLandmark> merged = dedupAndRankLandmarks(candidates, ox, oy, oz, 4);
        if (!insideZones.isEmpty()) {
            JsonArray izArr = new JsonArray();
            for (String z : insideZones) izArr.add(z);
            scene.add("inside_zones", izArr);
        }
        if (!merged.isEmpty()) {
            JsonArray lmArr = new JsonArray();
            for (RawLandmark lm : merged) {
                double dx = lm.x() - ox;
                double dz = lm.z() - oz;
                double dist = Math.sqrt(dx * dx + (lm.y() - oy) * (lm.y() - oy) + dz * dz);
                JsonObject lo = new JsonObject();
                lo.addProperty("name", lm.name());
                lo.addProperty("kind", lm.kind());
                lo.addProperty("dist", Math.round(dist));
                lo.addProperty("dir", dist < 1.5 ? "here" : compassFromDelta(dx, dz));
                int dy = (int) Math.round(lm.y() - oy);
                if (Math.abs(dy) >= 2) lo.addProperty("dy", dy);
                lmArr.add(lo);
            }
            scene.add("landmarks", lmArr);
        }

        List<String> sortedInside = new ArrayList<>(insideZones);
        Collections.sort(sortedInside);
        String sig = computeCoarseSignature(mode, dim, bx, by, bz, biome, sortedInside, coarseSectorDigest.toString());
        enforceByteCap(scene, MAX_SCENE_BYTES);
        return new SceneResult(scene, sig);
    }

    private static LevelChunk getLoadedChunk(Level level, Map<Long, LevelChunk> cache, int cx, int cz) {
        long key = (((long) cx) << 32) ^ (cz & 0xffffffffL);
        if (cache.containsKey(key)) {
            return cache.get(key);
        }
        LevelChunk chunk = level.getChunkSource().getChunkNow(cx, cz);
        cache.put(key, chunk);
        return chunk;
    }

    private static double clampDistToLoadedChunks(
            Level level,
            Map<Long, LevelChunk> chunkCache,
            Vec3 origin,
            double vx,
            double vz,
            double maxDist
    ) {
        double lastLoaded = 0.0;
        for (double d = 1.0; d <= maxDist; d += 1.0) {
            int cx = ((int) Math.floor(origin.x + vx * d)) >> 4;
            int cz = ((int) Math.floor(origin.z + vz * d)) >> 4;
            if (getLoadedChunk(level, chunkCache, cx, cz) == null) {
                return lastLoaded;
            }
            lastLoaded = d;
        }
        return lastLoaded;
    }

    private static String classifyMode(Level level, Player observer, Map<Long, LevelChunk> chunkCache) {
        var dimType = level.dimensionType();
        if (dimType.hasCeiling()) {
            return "ceiling_dim";
        }
        Vec3 eye = observer.getEyePosition();
        int bx = (int) Math.floor(eye.x);
        int bz = (int) Math.floor(eye.z);
        LevelChunk center = getLoadedChunk(level, chunkCache, bx >> 4, bz >> 4);
        if (center == null) {
            return "enclosed";
        }
        int hGround = center.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, bx & 15, bz & 15);
        // Check upward collider ray <= 16m (catches glass roofs & overhangs while skipping leaves).
        Vec3 upEnd = eye.add(0.0, 16.0, 0.0);
        BlockHitResult upHit = level.clip(new ClipContext(eye, upEnd, ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, observer));
        if (upHit.getType() == HitResult.Type.BLOCK) {
            BlockState hitState = level.getBlockState(upHit.getBlockPos());
            if (!hitState.is(BlockTags.LEAVES)) {
                return "enclosed";
            }
        }
        // In sky-lit dimensions, being below solid non-leaf ground height means underground or deep underwater.
        if (dimType.hasSkyLight() && eye.y < hGround - 1.0 && hGround >= level.getMinBuildHeight()) {
            return "enclosed";
        }
        // Check deep open-sky ravine / vertical shaft: walls close on >= 6 of 8 sides AND high surrounding ground.
        int highSurround = 0;
        for (int[] off : new int[][]{{8, 0}, {-8, 0}, {0, 8}, {0, -8}}) {
            LevelChunk nc = getLoadedChunk(level, chunkCache, (bx + off[0]) >> 4, (bz + off[1]) >> 4);
            if (nc != null) {
                int nh = nc.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, (bx + off[0]) & 15, (bz + off[1]) & 15);
                if (nh > eye.y + 12.0) highSurround++;
            }
        }
        if (highSurround >= 4) {
            int blocked = 0;
            for (double[] vec : COMPASS_VEC) {
                double safeD = clampDistToLoadedChunks(level, chunkCache, eye, vec[0], vec[1], 6.0);
                if (safeD < 0.5) continue;
                Vec3 end = eye.add(vec[0] * safeD, 0.0, vec[1] * safeD);
                BlockHitResult hr = level.clip(new ClipContext(eye, end, ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, observer));
                if (hr.getType() == HitResult.Type.BLOCK) blocked++;
            }
            if (blocked >= 6) return "enclosed";
        }
        return "outdoor";
    }

    private static void buildOutdoorScene(
            Level level,
            Player observer,
            int bx, int by, int bz,
            String selfBiome,
            Map<Long, LevelChunk> chunkCache,
            JsonObject scene,
            StringBuilder coarseDigest
    ) {
        int minBuild = level.getMinBuildHeight();
        Map<String, String> idToSym = new LinkedHashMap<>();
        int nextSymIdx = 0;
        int minY = Integer.MAX_VALUE;
        int maxY = Integer.MIN_VALUE;
        int canopyCells = 0;
        int loadedCells = 0;
        JsonArray gridRows = new JsonArray();
        BlockPos.MutableBlockPos mpos = new BlockPos.MutableBlockPos();

        for (int rz = -GRID_HALF; rz <= GRID_HALF; rz++) {
            StringBuilder row = new StringBuilder(9);
            int czWorld = bz + rz * GRID_STEP;
            for (int rx = -GRID_HALF; rx <= GRID_HALF; rx++) {
                int cxWorld = bx + rx * GRID_STEP;
                LevelChunk chunk = getLoadedChunk(level, chunkCache, cxWorld >> 4, czWorld >> 4);
                if (chunk == null) {
                    row.append('?');
                    continue;
                }
                loadedCells++;
                int lx = cxWorld & 15;
                int lz = czWorld & 15;
                int yNoLeaves = chunk.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, lx, lz);
                int yAll = chunk.getHeight(Heightmap.Types.MOTION_BLOCKING, lx, lz);
                if (yNoLeaves < minBuild) {
                    row.append(' ');
                    continue;
                }
                if (yAll > yNoLeaves + 1) canopyCells++;
                if (yNoLeaves < minY) minY = yNoLeaves;
                if (yNoLeaves > maxY) maxY = yNoLeaves;

                String surfId = resolveSurfaceTokenId(level, chunk, cxWorld, yNoLeaves, czWorld, minBuild, mpos);
                String sym = idToSym.get(surfId);
                if (sym == null) {
                    if (surfId.startsWith("fluid:") && !idToSym.containsValue("~")) {
                        sym = "~";
                    } else if (nextSymIdx < SYMBOL_POOL.length()) {
                        sym = String.valueOf(SYMBOL_POOL.charAt(nextSymIdx++));
                    } else {
                        sym = "*";
                    }
                    idToSym.put(surfId, sym);
                }
                row.append(sym);
            }
            gridRows.add(row.toString());
        }

        scene.add("grid", gridRows);
        JsonObject legend = new JsonObject();
        for (Map.Entry<String, String> e : idToSym.entrySet()) {
            if (!"*".equals(e.getValue())) {
                legend.addProperty(e.getValue(), e.getKey());
            }
        }
        scene.add("legend", legend);
        JsonObject relief = new JsonObject();
        relief.addProperty("self_y", by);
        if (minY != Integer.MAX_VALUE) {
            relief.addProperty("min_y", minY);
            relief.addProperty("max_y", maxY);
        }
        if (loadedCells > 0 && canopyCells > 0) {
            relief.addProperty("canopy_pct", Math.round((canopyCells * 100.0f) / loadedCells));
        }
        scene.add("relief", relief);

        // 8-sector far-field horizon out to 96m (step 8m, loaded chunks only, zero level.getBiome calls!)
        boolean hasSky = level.dimensionType().hasSkyLight();
        JsonObject horizon = new JsonObject();
        Map<Long, Boolean> visitedChunkKeys = new HashMap<>(64);
        int totalBeScanned = 0;
        for (int s = 0; s < 8; s++) {
            double vx = COMPASS_VEC[s][0];
            double vz = COMPASS_VEC[s][1];
            int maxDistLoaded = 0;
            int maxDy = Integer.MIN_VALUE;
            int maxDyDist = 0;
            int minDy = Integer.MAX_VALUE;
            int minDyDist = 0;
            String firstBiomeChange = "";
            int biomeChangeDist = 0;
            Map<String, Integer> domCounts = new HashMap<>();
            Map<String, Integer> beHintCounts = new HashMap<>();
            int beHintMinDist = Integer.MAX_VALUE;

            for (int d = HORIZON_STEP; d <= HORIZON_MAX_DIST; d += HORIZON_STEP) {
                int wx = (int) Math.floor(bx + vx * d);
                int wz = (int) Math.floor(bz + vz * d);
                int chX = wx >> 4;
                int chZ = wz >> 4;
                LevelChunk chunk = getLoadedChunk(level, chunkCache, chX, chZ);
                if (chunk == null) break;
                maxDistLoaded = d;
                int lx = wx & 15;
                int lz = wz & 15;
                int hy = chunk.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, lx, lz);
                if (hy >= minBuild) {
                    int dy = hy - by;
                    if (dy > maxDy) {
                        maxDy = dy;
                        maxDyDist = d;
                    }
                    if (dy < minDy) {
                        minDy = dy;
                        minDyDist = d;
                    }
                    if (d > 16) {
                        String tok = resolveSurfaceTokenId(level, chunk, wx, hy, wz, minBuild, mpos);
                        domCounts.merge(tok, 1, Integer::sum);
                    }
                    if (firstBiomeChange.isEmpty()) {
                        String bId = chunk.getNoiseBiome(lx >> 2, Math.max(minBuild, hy) >> 2, lz >> 2)
                                .unwrapKey().map(k -> k.location().toString()).orElse("");
                        if (!bId.isEmpty() && !bId.equals(selfBiome)) {
                            firstBiomeChange = bId;
                            biomeChangeDist = d;
                        }
                    }
                } else {
                    domCounts.merge("void", 1, Integer::sum);
                }

                // Surface-only BlockEntity hint scan per visited chunk (hoisted across sectors, capped 128 BEs).
                long cKey = (((long) chX) << 32) ^ (chZ & 0xffffffffL);
                if (d >= 16 && totalBeScanned < 128 && visitedChunkKeys.putIfAbsent(cKey, Boolean.TRUE) == null) {
                    for (BlockEntity be : chunk.getBlockEntities().values()) {
                        if (++totalBeScanned > 128) break;
                        BlockPos bp = be.getBlockPos();
                        int bh = chunk.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, bp.getX() & 15, bp.getZ() & 15);
                        int maxDepth = hasSky ? 6 : 2;
                        if (bh < minBuild || bp.getY() < bh - maxDepth) continue;
                        boolean visibleSurface = hasSky
                                ? maxAdjacentSkyLight(level, bp) > 0
                                : PerceptionPolicy.hasExposedFaceLoaded(level, bp);
                        if (!visibleSurface) continue;
                        double dx = bp.getX() - bx;
                        double dz = bp.getZ() - bz;
                        int beDist = (int) Math.round(Math.sqrt(dx * dx + dz * dz));
                        if (beDist < 16 || beDist > HORIZON_MAX_DIST) continue;
                        if (COMPASS[s].equals(compassFromDelta(dx, dz))) {
                            String bName = BuiltInRegistries.BLOCK.getKey(be.getBlockState().getBlock()).toString();
                            beHintCounts.merge(bName, 1, Integer::sum);
                            if (beDist < beHintMinDist) beHintMinDist = beDist;
                        }
                    }
                }
            }

            String dom = "";
            int domBest = 0;
            for (Map.Entry<String, Integer> e : domCounts.entrySet()) {
                if (e.getValue() > domBest) {
                    domBest = e.getValue();
                    dom = e.getKey();
                }
            }
            // Coarse signature uses dominant surface token only (excludes maxDistLoaded to prevent flapping!).
            coarseDigest.append(COMPASS[s]).append(':').append(dom).append(';');

            if (maxDistLoaded == 0) continue;
            JsonObject so = new JsonObject();
            so.addProperty("d", maxDistLoaded);
            if (!dom.isEmpty()) so.addProperty("dom", dom);
            if (maxDy != Integer.MIN_VALUE && Math.abs(maxDy) >= 4) {
                so.addProperty("hi", maxDy + "@" + maxDyDist);
            }
            if (minDy != Integer.MAX_VALUE && minDy <= -4) {
                so.addProperty("lo", minDy + "@" + minDyDist);
            }
            if (!firstBiomeChange.isEmpty()) {
                so.addProperty("b", firstBiomeChange + "@" + biomeChangeDist);
            }
            if (!beHintCounts.isEmpty()) {
                int totalBe = 0;
                String topBe = "";
                int topBeCount = 0;
                for (Map.Entry<String, Integer> e : beHintCounts.entrySet()) {
                    totalBe += e.getValue();
                    if (e.getValue() > topBeCount) {
                        topBeCount = e.getValue();
                        topBe = e.getKey();
                    }
                }
                int bucketDist = ((beHintMinDist + 8) / 16) * 16;
                so.addProperty("be", totalBe + "x" + topBe + "~" + bucketDist + "m");
            }
            horizon.add(COMPASS[s], so);
        }
        scene.add("horizon", horizon);
    }

    private static String resolveSurfaceTokenId(
            Level level,
            LevelChunk chunk,
            int wx,
            int y,
            int wz,
            int minBuild,
            BlockPos.MutableBlockPos mpos
    ) {
        for (int step = 0; step < 3 && y - step >= minBuild; step++) {
            mpos.set(wx, y - step, wz);
            BlockState st = chunk.getBlockState(mpos);
            FluidState fs = st.getFluidState();
            if (!fs.isEmpty()) {
                String fid = WorldSnapshotService.canonicalFluidId(fs);
                if (!fid.isEmpty()) return "fluid:" + fid;
            }
            if (step < 2 && st.getMapColor(level, mpos) == MapColor.NONE && !st.isSolidRender(level, mpos)) {
                continue;
            }
            return BuiltInRegistries.BLOCK.getKey(st.getBlock()).toString();
        }
        mpos.set(wx, Math.max(minBuild, y), wz);
        return BuiltInRegistries.BLOCK.getKey(chunk.getBlockState(mpos).getBlock()).toString();
    }

    private static int maxAdjacentSkyLight(Level level, BlockPos pos) {
        int best = 0;
        for (Direction d : Direction.values()) {
            BlockPos adj = pos.relative(d);
            if (!level.hasChunk(adj.getX() >> 4, adj.getZ() >> 4)) continue;
            int sl = level.getBrightness(LightLayer.SKY, adj);
            if (sl > best) best = sl;
            if (best >= 15) break;
        }
        return best;
    }

    private static void buildEnclosedScene(
            Level level,
            Player observer,
            Map<Long, LevelChunk> chunkCache,
            JsonObject scene,
            StringBuilder coarseDigest
    ) {
        Vec3 eye = observer.getEyePosition();
        JsonObject rays = new JsonObject();
        BlockPos.MutableBlockPos mpos = new BlockPos.MutableBlockPos();

        for (int s = 0; s < 8; s++) {
            double vx = COMPASS_VEC[s][0];
            double vz = COMPASS_VEC[s][1];
            double maxSafeDist = clampDistToLoadedChunks(level, chunkCache, eye, vx, vz, ENCLOSED_RAY_DIST);
            if (maxSafeDist < 0.5) {
                JsonObject unloadedRo = new JsonObject();
                unloadedRo.addProperty("d", 0.0);
                unloadedRo.addProperty("unloaded", true);
                rays.add(COMPASS[s], unloadedRo);
                coarseDigest.append(COMPASS[s]).append(":U;");
                continue;
            }
            Vec3 end = eye.add(vx * maxSafeDist, 0.0, vz * maxSafeDist);
            BlockHitResult hit = level.clip(new ClipContext(eye, end, ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, observer));
            boolean isHit = hit.getType() == HitResult.Type.BLOCK;
            double dist = isHit ? eye.distanceTo(hit.getLocation()) : maxSafeDist;

            BlockPos lightPos = isHit
                    ? hit.getBlockPos().relative(hit.getDirection())
                    : BlockPos.containing(end);
            int bl = level.hasChunk(lightPos.getX() >> 4, lightPos.getZ() >> 4)
                    ? level.getBrightness(LightLayer.BLOCK, lightPos) : 0;
            int sl = level.hasChunk(lightPos.getX() >> 4, lightPos.getZ() >> 4)
                    ? level.getBrightness(LightLayer.SKY, lightPos) : 0;

            JsonObject ro = new JsonObject();
            ro.addProperty("d", Math.round(dist * 10.0) / 10.0);
            if (bl > 0) ro.addProperty("bl", bl);
            if (sl > 0) ro.addProperty("sl", sl);
            if (isHit && dist <= 12.0) {
                BlockPos hp = hit.getBlockPos();
                BlockState hs = level.getBlockState(hp);
                ro.addProperty("blk", BuiltInRegistries.BLOCK.getKey(hs.getBlock()).toString());
                if (hs.hasProperty(BlockStateProperties.OPEN)) {
                    ro.addProperty("openable", true);
                } else if (!hs.isSolidRender(level, hp)) {
                    ro.addProperty("non_solid", true);
                }
            }

            // Cheap floor probes at 4m and 8m to catch cliffs / lava oceans in caves & Nether.
            for (double pd : new double[]{4.0, 8.0}) {
                if (dist < pd + 0.5) continue;
                int px = (int) Math.floor(eye.x + vx * pd);
                int pz = (int) Math.floor(eye.z + vz * pd);
                if (getLoadedChunk(level, chunkCache, px >> 4, pz >> 4) == null) continue;
                int feetY = (int) Math.floor(observer.getY());
                int airDown = 0;
                String floorFluid = "";
                for (int dy = 0; dy <= 3; dy++) {
                    mpos.set(px, feetY - dy, pz);
                    BlockState bs = level.getBlockState(mpos);
                    FluidState fs = bs.getFluidState();
                    if (!fs.isEmpty()) {
                        floorFluid = WorldSnapshotService.canonicalFluidId(fs);
                        break;
                    }
                    if (!bs.getCollisionShape(level, mpos).isEmpty()) {
                        break;
                    }
                    airDown++;
                }
                if (!floorFluid.isEmpty()) {
                    ro.addProperty("fluid", floorFluid);
                    break;
                }
                if (airDown >= 3) {
                    ro.addProperty("drop", Math.round(pd));
                    break;
                }
            }

            rays.add(COMPASS[s], ro);
            coarseDigest.append(COMPASS[s]).append(':').append(dist >= 12.0 ? 'O' : (dist >= 4.0 ? 'M' : 'C')).append(';');
        }
        scene.add("rays", rays);

        // Center ceiling height & floor drop (when airborne).
        Vec3 upEnd = eye.add(0.0, ENCLOSED_RAY_DIST, 0.0);
        BlockHitResult upHit = level.clip(new ClipContext(eye, upEnd, ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, observer));
        if (upHit.getType() == HitResult.Type.BLOCK) {
            scene.addProperty("ceil_d", Math.round(eye.distanceTo(upHit.getLocation()) * 10.0) / 10.0);
        }
        if (!observer.onGround()) {
            Vec3 dnEnd = eye.add(0.0, -ENCLOSED_RAY_DIST, 0.0);
            BlockHitResult dnHit = level.clip(new ClipContext(eye, dnEnd, ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, observer));
            if (dnHit.getType() == HitResult.Type.BLOCK) {
                scene.addProperty("floor_d", Math.round((observer.getY() - dnHit.getLocation().y) * 10.0) / 10.0);
            }
        }
    }

    public static List<RawLandmark> dedupAndRankLandmarks(
            List<RawLandmark> raw,
            double ox, double oy, double oz,
            int maxCount
    ) {
        if (raw == null || raw.isEmpty() || maxCount <= 0) return List.of();
        List<RawLandmark> sorted = new ArrayList<>(raw);
        sorted.sort(Comparator.comparingDouble(l -> {
            double dx = l.x() - ox;
            double dy = l.y() - oy;
            double dz = l.z() - oz;
            return dx * dx + dy * dy + dz * dz;
        }));
        List<RawLandmark> out = new ArrayList<>();
        for (RawLandmark cand : sorted) {
            boolean dup = false;
            String normName = cand.name().trim().toLowerCase(Locale.ROOT);
            for (RawLandmark kept : out) {
                if (normName.equals(kept.name().trim().toLowerCase(Locale.ROOT))) {
                    dup = true;
                    break;
                }
                double dx = cand.x() - kept.x();
                double dy = cand.y() - kept.y();
                double dz = cand.z() - kept.z();
                if (dx * dx + dy * dy + dz * dz <= 64.0) {
                    dup = true;
                    break;
                }
            }
            if (!dup) {
                out.add(cand);
                if (out.size() >= maxCount) break;
            }
        }
        return out;
    }

    public static String compassFromYaw(float yawDeg) {
        // Minecraft yaw: 0=S(+Z), 90=W(-X), 180=N(-Z), -90=E(+X)
        double rad = Math.toRadians(yawDeg);
        return compassFromDelta(-Math.sin(rad), Math.cos(rad));
    }

    public static String compassFromDelta(double dx, double dz) {
        double angle = Math.toDegrees(Math.atan2(dx, -dz)); // 0=N, 90=E, 180=S, -90=W
        if (angle < 0) angle += 360.0;
        int idx = ((int) Math.round(angle / 45.0)) & 7;
        return COMPASS[idx];
    }

    public static String computeCoarseSignature(
            String mode,
            String dim,
            int bx, int by, int bz,
            String biome,
            List<String> sortedInsideZones,
            String coarseDigest
    ) {
        return mode + "|" + dim + "|" + (bx >> 4) + "," + (by >> 4) + "," + (bz >> 4)
                + "|" + biome + "|" + String.join(",", sortedInsideZones) + "|" + coarseDigest;
    }

    public static void enforceByteCap(JsonObject scene, int maxBytes) {
        if (scene == null) return;
        if (COMPACT_GSON.toJson(scene).getBytes(StandardCharsets.UTF_8).length <= maxBytes) {
            return;
        }
        // Step 1: drop verbose BlockEntity/biome hints inside horizon
        if (scene.has("horizon") && scene.get("horizon").isJsonObject()) {
            JsonObject h = scene.getAsJsonObject("horizon");
            for (String k : h.keySet()) {
                if (h.get(k).isJsonObject()) {
                    JsonObject so = h.getAsJsonObject(k);
                    so.remove("be");
                    so.remove("b");
                    so.remove("lo");
                }
            }
        }
        if (COMPACT_GSON.toJson(scene).getBytes(StandardCharsets.UTF_8).length <= maxBytes) {
            return;
        }
        // Step 2: drop close block names inside enclosed rays
        if (scene.has("rays") && scene.get("rays").isJsonObject()) {
            JsonObject r = scene.getAsJsonObject("rays");
            for (String k : r.keySet()) {
                if (r.get(k).isJsonObject()) {
                    r.getAsJsonObject(k).remove("blk");
                }
            }
        }
        if (COMPACT_GSON.toJson(scene).getBytes(StandardCharsets.UTF_8).length <= maxBytes) {
            return;
        }
        // Step 3: trim legend entries beyond 8 and shorten horizon
        scene.remove("horizon");
        if (COMPACT_GSON.toJson(scene).getBytes(StandardCharsets.UTF_8).length <= maxBytes) {
            return;
        }
        scene.remove("landmarks");
        if (scene.has("inside_zones") && COMPACT_GSON.toJson(scene).getBytes(StandardCharsets.UTF_8).length > maxBytes) {
            scene.remove("inside_zones");
        }
        if (scene.has("legend") && scene.get("legend").isJsonObject()) {
            JsonObject leg = scene.getAsJsonObject("legend");
            List<String> keys = new ArrayList<>(leg.keySet());
            List<String> droppedSyms = new ArrayList<>();
            for (int i = keys.size() - 1; i >= 0 && (i >= 8 || COMPACT_GSON.toJson(scene).getBytes(StandardCharsets.UTF_8).length > maxBytes); i--) {
                String k = keys.get(i);
                leg.remove(k);
                droppedSyms.add(k);
            }
            if (!droppedSyms.isEmpty() && scene.has("grid") && scene.get("grid").isJsonArray()) {
                JsonArray oldGrid = scene.getAsJsonArray("grid");
                JsonArray newGrid = new JsonArray();
                for (int r = 0; r < oldGrid.size(); r++) {
                    String row = oldGrid.get(r).getAsString();
                    for (String ds : droppedSyms) {
                        row = row.replace(ds, "*");
                    }
                    newGrid.add(row);
                }
                scene.add("grid", newGrid);
            }
        }
        if (COMPACT_GSON.toJson(scene).getBytes(StandardCharsets.UTF_8).length > maxBytes) {
            scene.remove("grid");
            scene.remove("legend");
        }
    }
}
