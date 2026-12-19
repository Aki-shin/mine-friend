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
    static final double MIN_HORIZ_MOVE_SQ = 0.75 * 0.75;
    static final double MIN_VERT_MOVE = 1.5;

    private boolean initialized = false;
    private long lastProgressMs = 0L;
    private long lastEmitMs = 0L;
    private String lastBranch = "";
    private double baseX = 0.0;
    private double baseY = 0.0;
    private double baseZ = 0.0;
    private long baseBroken = 0L;
    private long basePlaced = 0L;
    private long baseInvHash = 0L;
    private boolean baseContainerOpen = false;

    synchronized void reset() {
        initialized = false;
        lastProgressMs = 0L;
        lastEmitMs = 0L;
        lastBranch = "";
        baseX = 0.0;
        baseY = 0.0;
        baseZ = 0.0;
        baseBroken = 0L;
        basePlaced = 0L;
        baseInvHash = 0L;
        baseContainerOpen = false;
    }

    /**
     * Samples current companion state and returns seconds stalled if an {@code action_stalled}
     * event should be emitted, or {@code 0L} otherwise.
     */
    synchronized long sample(
            long nowMs,
            boolean activeWork,
            boolean sleeping,
            boolean containerOpen,
            String activeBranch,
            double x,
            double y,
            double z,
            long totalBroken,
            long totalPlaced,
            long invHash
    ) {
        if (!activeWork || sleeping) {
            reset();
            return 0L;
        }
        String branch = activeBranch == null ? "" : activeBranch;
        if (!initialized || !branch.equals(lastBranch)) {
            updateBaseline(nowMs, branch, x, y, z, totalBroken, totalPlaced, invHash, containerOpen);
            lastEmitMs = 0L;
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
                || (containerOpen != baseContainerOpen);
        if (progressed) {
            updateBaseline(nowMs, branch, x, y, z, totalBroken, totalPlaced, invHash, containerOpen);
            return 0L;
        }

        long thresholdMs = containerOpen ? CONTAINER_STALL_MS : DEFAULT_STALL_MS;
        long stalledMs = nowMs - lastProgressMs;
        if (stalledMs >= thresholdMs && (lastEmitMs == 0L || (nowMs - lastEmitMs) >= EMIT_COOLDOWN_MS)) {
            lastEmitMs = nowMs;
            return Math.max(1L, stalledMs / 1000L);
        }
        return 0L;
    }

    private void updateBaseline(
            long nowMs,
            String branch,
            double x,
            double y,
            double z,
            long totalBroken,
            long totalPlaced,
            long invHash,
            boolean containerOpen
    ) {
        this.initialized = true;
        this.lastProgressMs = nowMs;
        this.lastBranch = branch;
        this.baseX = x;
        this.baseY = y;
        this.baseZ = z;
        this.baseBroken = totalBroken;
        this.basePlaced = totalPlaced;
        this.baseInvHash = invHash;
        this.baseContainerOpen = containerOpen;
    }
}
