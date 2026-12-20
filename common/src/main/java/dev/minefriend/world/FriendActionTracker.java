package dev.minefriend.world;

import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Purely factual 15-second telemetry ring buffer observing the human friend's raw physical actions
 * (movement, swings, nearby block placements/breaks, damage, open containers) without hardcoded conclusions.
 * Open JS cognition scripts (`cognition/social_awareness.js`) interpret these facts.
 */
public final class FriendActionTracker {
    public record BuildCluster(
            long seq,
            int count,
            int minX, int minY, int minZ,
            int maxX, int maxY, int maxZ,
            String sampleBlock
    ) {}

    private static final int WINDOW_TICKS = 300; // 15 seconds at 20 Hz
    private static final int MAX_WATCHED_POSITIONS = 10;
    private static final int BUILD_CLUSTER_WINDOW_TICKS = 200; // 10 seconds
    private static final int BUILD_CLUSTER_COOLDOWN_TICKS = 600; // 30 seconds
    private static final int BUILD_CLUSTER_MIN_BLOCKS = 6;

    private record TickSample(double distMoved, int swings, int broken, int placed, int hurts) {}

    private record WatchedBlock(String blockId, long tickAdded) {}

    public static final class FriendTelemetryView {
        public final double distanceMoved15s;
        public final int handSwings15s;
        public final int blocksBroken15s;
        public final int blocksPlaced15s;
        public final int hurtEvents15s;
        public final boolean usingContainer;
        public final String lastChangedBlockId;
        public final String mainHandId;
        public final String offHandId;
        public final boolean crouching;
        public final boolean sprinting;
        public final double secondsTracked;

        FriendTelemetryView(
                double distanceMoved15s,
                int handSwings15s,
                int blocksBroken15s,
                int blocksPlaced15s,
                int hurtEvents15s,
                boolean usingContainer,
                String lastChangedBlockId,
                String mainHandId,
                String offHandId,
                boolean crouching,
                boolean sprinting,
                double secondsTracked
        ) {
            this.distanceMoved15s = distanceMoved15s;
            this.handSwings15s = handSwings15s;
            this.blocksBroken15s = blocksBroken15s;
            this.blocksPlaced15s = blocksPlaced15s;
            this.hurtEvents15s = hurtEvents15s;
            this.usingContainer = usingContainer;
            this.lastChangedBlockId = lastChangedBlockId;
            this.mainHandId = mainHandId;
            this.offHandId = offHandId;
            this.crouching = crouching;
            this.sprinting = sprinting;
            this.secondsTracked = secondsTracked;
        }
    }

    private final Deque<TickSample> samples = new ArrayDeque<>();
    private final Map<BlockPos, WatchedBlock> watchedBlocks = new LinkedHashMap<>();

    private UUID trackedFriendUuid = null;
    private Vec3 lastPos = null;
    private boolean prevSwinging = false;
    private float prevHealth = -1.0f;
    private int prevHurtTime = 0;
    private long tickCounter = 0L;

    private double sumDist = 0.0;
    private int sumSwings = 0;
    private int sumBroken = 0;
    private int sumPlaced = 0;
    private int sumHurts = 0;

    private boolean currentUsingContainer = false;
    private String lastChangedBlockId = "";
    private String currentMainHand = "minecraft:air";
    private String currentOffHand = "minecraft:air";
    private boolean currentCrouching = false;
    private boolean currentSprinting = false;

    private int buildClusterCount = 0;
    private int bMinX, bMinY, bMinZ, bMaxX, bMaxY, bMaxZ;
    private long buildClusterStartTick = 0L;
    private long lastBuildEmittedTick = -BUILD_CLUSTER_COOLDOWN_TICKS;
    private long buildClusterSeq = 0L;
    private BuildCluster latestPublishedCluster = null;
    private String buildSampleBlock = "";

    public synchronized void reset() {
        samples.clear();
        watchedBlocks.clear();
        trackedFriendUuid = null;
        lastPos = null;
        prevSwinging = false;
        prevHealth = -1.0f;
        prevHurtTime = 0;
        sumDist = 0.0;
        sumSwings = 0;
        sumBroken = 0;
        sumPlaced = 0;
        sumHurts = 0;
        currentUsingContainer = false;
        lastChangedBlockId = "";
        currentMainHand = "minecraft:air";
        currentOffHand = "minecraft:air";
        currentCrouching = false;
        currentSprinting = false;
        buildClusterCount = 0;
        buildClusterStartTick = 0L;
        lastBuildEmittedTick = -BUILD_CLUSTER_COOLDOWN_TICKS;
        latestPublishedCluster = null;
        buildSampleBlock = "";
    }

    public synchronized void tick(Level level, Player friend) {
        if (level == null || friend == null) {
            if (!samples.isEmpty()) reset();
            return;
        }

        if (trackedFriendUuid == null || !trackedFriendUuid.equals(friend.getUUID())) {
            reset();
            trackedFriendUuid = friend.getUUID();
        }

        tickCounter++;
        Vec3 pos = friend.position();
        double moved = 0.0;
        if (lastPos != null) {
            double d = pos.distanceTo(lastPos);
            if (d < 8.0) {
                moved = d;
            }
        }
        lastPos = pos;

        boolean swingNow = friend.swinging;
        int swingDelta = (swingNow && (!prevSwinging || friend.swingTime == 0)) ? 1 : 0;
        prevSwinging = swingNow;

        float hp = friend.getHealth();
        int hurtNow = friend.hurtTime;
        int hurtDelta = ((hurtNow > prevHurtTime) || (prevHealth > 0.0f && hp < prevHealth - 0.5f)) ? 1 : 0;
        prevHurtTime = hurtNow;
        prevHealth = hp;

        int brokenDelta = 0;
        int placedDelta = 0;
        // On server levels, exact Mixin hooks feed block counters & build clusters (zero double-counting).
        // Standalone client mode has no server Mixins, so retain raycast watchedBlocks fallback there.
        if (level.isClientSide) {
            Iterator<Map.Entry<BlockPos, WatchedBlock>> it = watchedBlocks.entrySet().iterator();
            while (it.hasNext()) {
                Map.Entry<BlockPos, WatchedBlock> entry = it.next();
                BlockPos bp = entry.getKey();
                WatchedBlock wb = entry.getValue();
                if (tickCounter - wb.tickAdded > 40 || bp.distToCenterSqr(pos) > 64.0 || !level.isLoaded(bp)) {
                    it.remove();
                    continue;
                }
                BlockState st = level.getBlockState(bp);
                String curId = BuiltInRegistries.BLOCK.getKey(st.getBlock()).toString();
                if (!curId.equals(wb.blockId)) {
                    boolean wasAir = "minecraft:air".equals(wb.blockId)
                            || "minecraft:cave_air".equals(wb.blockId)
                            || "minecraft:void_air".equals(wb.blockId);
                    boolean isAir = st.isAir();
                    if (!wasAir && isAir) {
                        brokenDelta++;
                        lastChangedBlockId = wb.blockId;
                    } else if (wasAir && !isAir && st.getFluidState().isEmpty()) {
                        placedDelta++;
                        lastChangedBlockId = curId;
                        recordBuildPlacement(bp, curId);
                    }
                    it.remove();
                }
            }

            // Watch the block the friend is looking at and the adjacent placement air cell
            Vec3 eye = friend.getEyePosition();
            Vec3 end = eye.add(friend.getViewVector(1.0f).scale(5.8));
            BlockHitResult hit = level.clip(new ClipContext(eye, end, ClipContext.Block.OUTLINE, ClipContext.Fluid.NONE, friend));
            if (hit.getType() == HitResult.Type.BLOCK) {
                BlockPos hitPos = hit.getBlockPos().immutable();
                String hitId = BuiltInRegistries.BLOCK.getKey(level.getBlockState(hitPos).getBlock()).toString();
                watchedBlocks.put(hitPos, new WatchedBlock(hitId, tickCounter));

                BlockPos placePos = hitPos.relative(hit.getDirection()).immutable();
                BlockState placeSt = level.getBlockState(placePos);
                if (placeSt.isAir()) {
                    watchedBlocks.put(placePos, new WatchedBlock("minecraft:air", tickCounter));
                }
                while (watchedBlocks.size() > MAX_WATCHED_POSITIONS) {
                    BlockPos oldest = watchedBlocks.keySet().iterator().next();
                    watchedBlocks.remove(oldest);
                }
            }
        }

        TickSample sample = new TickSample(moved, swingDelta, brokenDelta, placedDelta, hurtDelta);
        samples.addLast(sample);
        sumDist += sample.distMoved;
        sumSwings += sample.swings;
        sumBroken += sample.broken;
        sumPlaced += sample.placed;
        sumHurts += sample.hurts;

        while (samples.size() > WINDOW_TICKS) {
            TickSample removed = samples.removeFirst();
            sumDist -= removed.distMoved;
            sumSwings -= removed.swings;
            sumBroken -= removed.broken;
            sumPlaced -= removed.placed;
            sumHurts -= removed.hurts;
        }
        if (sumDist < 0.0) sumDist = 0.0;

        currentUsingContainer = friend.containerMenu != null && friend.containerMenu != friend.inventoryMenu;
        currentMainHand = itemId(friend.getMainHandItem());
        currentOffHand = itemId(friend.getOffhandItem());
        currentCrouching = friend.isCrouching();
        currentSprinting = friend.isSprinting();
    }

    public synchronized void recordServerBlockChange(BlockPos bp, String blockId, boolean placed) {
        if (blockId != null && !blockId.isEmpty()) {
            lastChangedBlockId = blockId;
        }
        TickSample tail = samples.peekLast();
        if (placed) {
            sumPlaced++;
            if (tail != null) {
                samples.removeLast();
                samples.addLast(new TickSample(tail.distMoved, tail.swings, tail.broken, tail.placed + 1, tail.hurts));
            }
            if (bp != null) {
                recordBuildPlacement(bp, blockId != null ? blockId : "unknown");
            }
        } else {
            sumBroken++;
            if (tail != null) {
                samples.removeLast();
                samples.addLast(new TickSample(tail.distMoved, tail.swings, tail.broken + 1, tail.placed, tail.hurts));
            }
        }
    }

    public synchronized FriendTelemetryView getSnapshot() {
        return new FriendTelemetryView(
                Math.round(sumDist * 10.0) / 10.0,
                sumSwings,
                sumBroken,
                sumPlaced,
                sumHurts,
                currentUsingContainer,
                lastChangedBlockId,
                currentMainHand,
                currentOffHand,
                currentCrouching,
                currentSprinting,
                Math.round((samples.size() / 20.0) * 10.0) / 10.0
        );
    }

    public synchronized BuildCluster getLatestBuildCluster(long afterSeq) {
        if (buildClusterCount > 0 && (tickCounter - buildClusterStartTick) > BUILD_CLUSTER_WINDOW_TICKS) {
            buildClusterCount = 0;
            buildClusterStartTick = 0L;
            buildSampleBlock = "";
        }
        if (latestPublishedCluster == null || latestPublishedCluster.seq() <= afterSeq) {
            return null;
        }
        if ((tickCounter - lastBuildEmittedTick) > BUILD_CLUSTER_WINDOW_TICKS) {
            return null;
        }
        return latestPublishedCluster;
    }

    private void recordBuildPlacement(BlockPos bp, String blockId) {
        if (buildClusterCount == 0 || (tickCounter - buildClusterStartTick) > BUILD_CLUSTER_WINDOW_TICKS) {
            buildClusterCount = 1;
            buildClusterStartTick = tickCounter;
            bMinX = bMaxX = bp.getX();
            bMinY = bMaxY = bp.getY();
            bMinZ = bMaxZ = bp.getZ();
            buildSampleBlock = blockId;
            return;
        }
        buildClusterCount++;
        if (bp.getX() < bMinX) bMinX = bp.getX();
        if (bp.getY() < bMinY) bMinY = bp.getY();
        if (bp.getZ() < bMinZ) bMinZ = bp.getZ();
        if (bp.getX() > bMaxX) bMaxX = bp.getX();
        if (bp.getY() > bMaxY) bMaxY = bp.getY();
        if (bp.getZ() > bMaxZ) bMaxZ = bp.getZ();
        if (buildSampleBlock.isEmpty()) buildSampleBlock = blockId;
        if (buildClusterCount >= BUILD_CLUSTER_MIN_BLOCKS
                && (tickCounter - lastBuildEmittedTick) >= BUILD_CLUSTER_COOLDOWN_TICKS) {
            buildClusterSeq++;
            lastBuildEmittedTick = tickCounter;
            latestPublishedCluster = new BuildCluster(
                    buildClusterSeq, buildClusterCount, bMinX, bMinY, bMinZ, bMaxX, bMaxY, bMaxZ, buildSampleBlock);
            buildClusterCount = 0;
            buildClusterStartTick = 0L;
            buildSampleBlock = "";
        }
    }

    private static String itemId(ItemStack st) {
        if (st == null || st.isEmpty()) return "minecraft:air";
        return BuiltInRegistries.ITEM.getKey(st.getItem()).toString();
    }
}
