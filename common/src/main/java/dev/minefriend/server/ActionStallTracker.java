package dev.minefriend.server;

/**
 * Purely factual, mod-agnostic 1 Hz progress watchdog for active companion tasks.
 * Detects zero physical progress (no horizontal travel, no vertical progress beyond jumping in place,
 * no blocks broken/placed, no inventory/hand change, and no container open/close toggle)
 * and signals {@code action_stalled} without hardcoded skill or mod assumptions.
 */
final class ActionStallTracker {
    static final long DEFAULT_STALL_MS = 20_000L;
    static final long CONTAINER_STALL_MS = 35_000L;
    static final long EMIT_COOLDOWN_MS = 25_000L;
    static final long MAX_EMIT_COOLDOWN_MS = 120_000L;
    static final long NO_WAITER_RESET_MS = 60_000L;
    static final double MIN_HORIZ_MOVE_SQ = 0.75 * 0.75;
    static final double MIN_VERT_MOVE = 1.5;

    private boolean initialized = false;
    private long lastProgressMs = 0L;
    private long lastEmitMs = 0L;
    private int consecutiveEmits = 0;
    private long noWaiterSinceMs = 0L;
    private String lastProgressKey = "";
    private double baseX = 0.0;
    private double baseY = 0.0;
    private double baseZ = 0.0;
    private long baseBroken = 0L;
    private long basePlaced = 0L;
    private long baseInvHash = 0L;
    private boolean baseContainerOpen = false;
    private int baseMiningPct = 0;
    private int baseUsingTicks = 0;
    private int baseXpTotal = 0;

    synchronized boolean hasBaseline() {
        return initialized;
    }

    synchronized void reset() {
        initialized = false;
        lastProgressMs = 0L;
        lastEmitMs = 0L;
        consecutiveEmits = 0;
        noWaiterSinceMs = 0L;
        lastProgressKey = "";
        baseX = 0.0;
        baseY = 0.0;
        baseZ = 0.0;
        baseBroken = 0L;
        basePlaced = 0L;
        baseInvHash = 0L;
        baseContainerOpen = false;
        baseMiningPct = 0;
        baseUsingTicks = 0;
        baseXpTotal = 0;
    }

    /**
     * Samples current companion state and returns seconds stalled if an {@code action_stalled}
     * event should be emitted, or {@code 0L} otherwise.
     */
    synchronized long sample(
            long nowMs,
            boolean hasWaiter,
            boolean activeWork,
            boolean sleeping,
            boolean containerOpen,
            String progressKey,
            int customStallTimeoutSec,
            double x,
            double y,
            double z,
            long totalBroken,
            long totalPlaced,
            long invHash,
            int miningPct,
            int usingTicks,
            int xpTotal
    ) {
        if (!activeWork || sleeping) {
            reset();
            return 0L;
        }
        if (!hasWaiter) {
            if (noWaiterSinceMs == 0L) {
                noWaiterSinceMs = nowMs;
            } else if ((nowMs - noWaiterSinceMs) >= NO_WAITER_RESET_MS) {
                reset();
                return 0L;
            }
        } else {
            noWaiterSinceMs = 0L;
        }

        String key = progressKey == null ? "" : progressKey;
        if (!initialized || !key.equals(lastProgressKey)) {
            updateBaseline(nowMs, key, x, y, z, totalBroken, totalPlaced, invHash, containerOpen, miningPct, usingTicks, xpTotal);
            lastEmitMs = 0L;
            consecutiveEmits = 0;
            return 0L;
        }

        double dx = x - baseX;
        double dy = Math.abs(y - baseY);
        double dz = z - baseZ;
        boolean progressed = (dx * dx + dz * dz >= MIN_HORIZ_MOVE_SQ)
                || (dy >= MIN_VERT_MOVE)
                || (totalBroken != baseBroken)
                || (totalPlaced != basePlaced)
                || (invHash != baseInvHash)
                || (containerOpen != baseContainerOpen)
                || (miningPct != baseMiningPct)
                || (usingTicks != baseUsingTicks)
                || (xpTotal != baseXpTotal);
        if (progressed) {
            updateBaseline(nowMs, key, x, y, z, totalBroken, totalPlaced, invHash, containerOpen, miningPct, usingTicks, xpTotal);
            lastEmitMs = 0L;
            consecutiveEmits = 0;
            return 0L;
        }

        if (!hasWaiter) {
            return 0L;
        }

        long thresholdMs = customStallTimeoutSec > 0
                ? (Math.max(5, Math.min(300, customStallTimeoutSec)) * 1000L)
                : (containerOpen ? CONTAINER_STALL_MS : DEFAULT_STALL_MS);
        long cooldownMs = consecutiveEmits == 0
                ? 0L
                : Math.min(MAX_EMIT_COOLDOWN_MS, EMIT_COOLDOWN_MS << Math.min(3, consecutiveEmits - 1));
        long stalledMs = nowMs - lastProgressMs;
        if (stalledMs >= thresholdMs && (lastEmitMs == 0L || (nowMs - lastEmitMs) >= cooldownMs)) {
            lastEmitMs = nowMs;
            consecutiveEmits++;
            return Math.max(1L, stalledMs / 1000L);
        }
        return 0L;
    }

    private void updateBaseline(
            long nowMs,
            String progressKey,
            double x,
            double y,
            double z,
            long totalBroken,
            long totalPlaced,
            long invHash,
            boolean containerOpen,
            int miningPct,
            int usingTicks,
            int xpTotal
    ) {
        this.initialized = true;
        this.lastProgressMs = nowMs;
        this.lastProgressKey = progressKey;
        this.baseX = x;
        this.baseY = y;
        this.baseZ = z;
        this.baseBroken = totalBroken;
        this.basePlaced = totalPlaced;
        this.baseInvHash = invHash;
        this.baseContainerOpen = containerOpen;
        this.baseMiningPct = miningPct;
        this.baseUsingTicks = usingTicks;
        this.baseXpTotal = xpTotal;
    }

    int getConsecutiveEmits() {
        return consecutiveEmits;
    }
}
