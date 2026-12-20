package dev.minefriend.world;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import dev.minefriend.MineFriendRuntime;
import dev.minefriend.server.CompanionInstance;
import dev.minefriend.server.CompanionServerPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Capture-time witnessed ring buffer of real human player actions (mod-agnostic, zero X-ray).
 *
 * <p>Per-companion visibility ({@code companionUuid -> actorVisible}) is evaluated strictly at
 * capture time with a short 250ms entity-LOS cache so occluded/invisible actions can never leak
 * retroactively when an actor later walks into view or loses invisibility, and veinminer bursts
 * never issue redundant raycasts.
 */
public final class PlayerActionFeed {
    public static final int MAX_ENTRIES_PER_PLAYER = 24;
    public static final int MAX_TRACKED_PLAYERS = 64;
    public static final long ENTRY_TTL_MS = 30_000L;
    public static final double WITNESS_MAX_DIST = 24.0;
    public static final double WITNESS_MAX_DIST_SQ = WITNESS_MAX_DIST * WITNESS_MAX_DIST;
    private static final long COALESCE_WINDOW_MS = 1_500L;
    private static final double COALESCE_DIST_SQ = 36.0;
    private static final long LOS_CACHE_TTL_MS = 250L;

    private static final Set<String> HIGH_SALIENCE_KINDS = Set.of(
            "placed_fluid", "picked_fluid", "attacked_entity", "interacted_entity", "dropped_item", "dismantled_block"
    );

    public record SnapshotResult(List<JsonObject> entries, long maxSeq, boolean hasHighSalience, double minDist) {}

    public record DestroyPre(BlockPos pos, net.minecraft.world.level.block.state.BlockState preState, boolean preFluidEmpty, String itemId) {}
    public record UseOnPre(
            BlockPos hitPos,
            BlockPos placePos,
            net.minecraft.world.level.block.state.BlockState beforeHitState,
            net.minecraft.world.level.material.FluidState beforeHitFluid,
            net.minecraft.world.level.block.state.BlockState beforePlaceState,
            net.minecraft.world.level.material.FluidState beforePlaceFluid,
            int beforeContainerId,
            String itemId
    ) {}
    public record AttackPre(Entity target, int hurtTime, float health, boolean removed, boolean hurtMarked, String itemId) {}

    private record LosCacheEntry(long timestampMs, boolean visible) {}

    private static final class Entry {
        long seq;
        long timestampMs;
        final UUID actorUuid;
        final String actorName;
        final String dimension;
        final String kind;
        final String targetId;
        final String itemId;
        final int x;
        final int y;
        final int z;
        int count;
        final String fluidId;
        final String menuId;
        final boolean highSalience;
        final Map<UUID, Boolean> witnesses;

        Entry(
                long seq,
                long timestampMs,
                UUID actorUuid,
                String actorName,
                String dimension,
                String kind,
                String targetId,
                String itemId,
                int x,
                int y,
                int z,
                String fluidId,
                String menuId,
                boolean highSalience,
                Map<UUID, Boolean> witnesses
        ) {
            this.seq = seq;
            this.timestampMs = timestampMs;
            this.actorUuid = actorUuid;
            this.actorName = actorName != null ? actorName : "unknown";
            this.dimension = dimension != null ? dimension : "";
            this.kind = kind != null ? kind : "used_block";
            this.targetId = targetId != null ? targetId : "";
            this.itemId = itemId != null ? itemId : "";
            this.x = x;
            this.y = y;
            this.z = z;
            this.count = 1;
            this.fluidId = fluidId != null ? fluidId : "";
            this.menuId = menuId != null ? menuId : "";
            this.highSalience = highSalience;
            this.witnesses = witnesses;
        }

        double distSqTo(double bx, double by, double bz) {
            double dx = (x + 0.5) - bx;
            double dy = (y + 0.5) - by;
            double dz = (z + 0.5) - bz;
            return dx * dx + dy * dy + dz * dz;
        }

        JsonObject toJsonFor(UUID companionUuid) {
            Boolean actorVis = witnesses.get(companionUuid);
            JsonObject o = new JsonObject();
            o.addProperty("seq", seq);
            o.addProperty("actor", Boolean.TRUE.equals(actorVis) ? actorName : "unknown");
            o.addProperty("actor_visible", Boolean.TRUE.equals(actorVis));
            o.addProperty("kind", kind);
            if (!targetId.isEmpty()) o.addProperty("target", targetId);
            if (!itemId.isEmpty() && !"minecraft:air".equals(itemId)) o.addProperty("item", itemId);
            if (count > 1) o.addProperty("count", count);
            if (!fluidId.isEmpty()) o.addProperty("fluid", fluidId);
            if (!menuId.isEmpty()) o.addProperty("menu", menuId);
            JsonArray pos = new JsonArray();
            pos.add(x);
            pos.add(y);
            pos.add(z);
            o.add("pos", pos);
            return o;
        }
    }

    private final AtomicLong seq = new AtomicLong(0L);
    private final LinkedHashMap<UUID, Deque<Entry>> buffers = new LinkedHashMap<>(16, 0.75f, true);
    private final ConcurrentHashMap<String, LosCacheEntry> losCache = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, long[]> blockLosBudget = new ConcurrentHashMap<>();

    public static boolean isHighSalience(String kind, String fluidId) {
        return HIGH_SALIENCE_KINDS.contains(kind) || (fluidId != null && !fluidId.isEmpty());
    }

    public void recordServerAction(
            ServerLevel level,
            ServerPlayer actor,
            String kind,
            String targetId,
            String itemId,
            BlockPos actionPos,
            boolean allowBlockPosFallback,
            Entity targetEntityOrNull,
            String fluidId,
            String menuId
    ) {
        if (level == null || actor == null) return;
        MineFriendRuntime rt = MineFriendRuntime.getInstance();
        if (rt == null || !rt.isInitialized()) return;
        var companions = rt.getServerCompanionManager().getLoadedCompanions();
        if (companions.isEmpty()) return;
        if (!PerceptionPolicy.isRealHumanPlayer(actor) || actor.isSpectator() || !actor.isAlive()) {
            return;
        }

        long nowMs = System.currentTimeMillis();
        BlockPos pos = actionPos != null ? actionPos : actor.blockPosition();
        String dim = level.dimension().location().toString();
        Map<UUID, Boolean> witnesses = null;

        for (CompanionInstance comp : companions) {
            CompanionServerPlayer bot = comp.getCompanion();
            if (bot == null || !bot.isAlive() || bot.serverLevel() != level) continue;
            double actorDistSq = bot.distanceToSqr(actor);
            double blockDistSq = pos != null ? bot.blockPosition().distSqr(pos) : Double.MAX_VALUE;
            if (actorDistSq > WITNESS_MAX_DIST_SQ && (!allowBlockPosFallback || blockDistSq > WITNESS_MAX_DIST_SQ)) {
                continue;
            }
            if (targetEntityOrNull != null && (targetEntityOrNull.isSpectator() || targetEntityOrNull.isInvisibleTo(bot))) {
                continue;
            }
            boolean actorVisible = false;
            if (actorDistSq <= WITNESS_MAX_DIST_SQ && !actor.isInvisibleTo(bot)) {
                actorVisible = cachedEntityLos(level, bot, actor, nowMs);
            }
            if (actorVisible) {
                if (witnesses == null) witnesses = new HashMap<>(4);
                witnesses.put(bot.getUUID(), Boolean.TRUE);
            } else if (allowBlockPosFallback && pos != null && blockDistSq <= WITNESS_MAX_DIST_SQ
                    && tryConsumeBlockLosBudget(bot.getUUID(), nowMs)
                    && WorldSnapshotService.hasVisualBlockLos(level, bot, pos)) {
                if (witnesses == null) witnesses = new HashMap<>(4);
                witnesses.put(bot.getUUID(), Boolean.FALSE);
            }
        }
        if (witnesses == null || witnesses.isEmpty()) {
            return;
        }

        appendEntry(
                nowMs,
                actor.getUUID(),
                actor.getGameProfile().getName(),
                dim,
                kind,
                targetId,
                itemId,
                pos.getX(),
                pos.getY(),
                pos.getZ(),
                fluidId,
                menuId,
                witnesses
        );
    }

    /**
     * Pure unit-test entry point bypassing Minecraft entity raycasts.
     */
    public void recordRawForTest(
            long nowMs,
            UUID actorUuid,
            String actorName,
            String dimension,
            String kind,
            String targetId,
            String itemId,
            int x,
            int y,
            int z,
            String fluidId,
            String menuId,
            Map<UUID, Boolean> witnesses
    ) {
        if (actorUuid == null || witnesses == null || witnesses.isEmpty()) return;
        appendEntry(nowMs, actorUuid, actorName, dimension, kind, targetId, itemId, x, y, z, fluidId, menuId,
                new HashMap<>(witnesses));
    }

    private boolean tryConsumeBlockLosBudget(UUID botUuid, long nowMs) {
        long tickBucket = nowMs / 50L;
        long[] state = blockLosBudget.computeIfAbsent(botUuid, k -> new long[]{tickBucket, 0L});
        synchronized (state) {
            if (state[0] != tickBucket) {
                state[0] = tickBucket;
                state[1] = 0L;
            }
            if (state[1] >= 4L) {
                return false;
            }
            state[1]++;
            return true;
        }
    }

    private boolean cachedEntityLos(ServerLevel level, CompanionServerPlayer bot, ServerPlayer actor, long nowMs) {
        String key = bot.getUUID() + "|" + actor.getUUID();
        LosCacheEntry cached = losCache.get(key);
        if (cached != null && (nowMs - cached.timestampMs) <= LOS_CACHE_TTL_MS && nowMs >= cached.timestampMs) {
            return cached.visible;
        }
        boolean vis = PerceptionPolicy.hasVisualEntityLos(level, bot, actor);
        if (losCache.size() > 256) {
            losCache.entrySet().removeIf(e -> (nowMs - e.getValue().timestampMs) > LOS_CACHE_TTL_MS * 4L);
            if (losCache.size() > 256) {
                losCache.clear();
            }
        }
        losCache.put(key, new LosCacheEntry(nowMs, vis));
        return vis;
    }

    private synchronized void appendEntry(
            long nowMs,
            UUID actorUuid,
            String actorName,
            String dimension,
            String kind,
            String targetId,
            String itemId,
            int x,
            int y,
            int z,
            String fluidId,
            String menuId,
            Map<UUID, Boolean> witnesses
    ) {
        Deque<Entry> q = buffers.get(actorUuid);
        if (q == null) {
            while (buffers.size() >= MAX_TRACKED_PLAYERS) {
                Iterator<UUID> it = buffers.keySet().iterator();
                if (!it.hasNext()) break;
                it.next();
                it.remove();
            }
            q = new ArrayDeque<>(MAX_ENTRIES_PER_PLAYER);
            buffers.put(actorUuid, q);
        }
        purgeExpiredLocked(q, nowMs);

        boolean highSalience = isHighSalience(kind, fluidId);
        Entry tail = q.peekLast();
        if (tail != null
                && tail.dimension.equals(dimension)
                && tail.kind.equals(kind)
                && tail.targetId.equals(targetId != null ? targetId : "")
                && tail.fluidId.equals(fluidId != null ? fluidId : "")
                && tail.menuId.equals(menuId != null ? menuId : "")
                && (nowMs - tail.timestampMs) <= COALESCE_WINDOW_MS
                && tail.distSqTo(x + 0.5, y + 0.5, z + 0.5) <= COALESCE_DIST_SQ
                && tail.witnesses.equals(witnesses)) {
            tail.count++;
            tail.timestampMs = nowMs;
            tail.seq = seq.incrementAndGet();
            return;
        }

        while (q.size() >= MAX_ENTRIES_PER_PLAYER) {
            q.pollFirst();
        }
        q.addLast(new Entry(
                seq.incrementAndGet(),
                nowMs,
                actorUuid,
                actorName,
                dimension,
                kind,
                targetId,
                itemId,
                x, y, z,
                fluidId,
                menuId,
                highSalience,
                witnesses
        ));
    }

    private static void purgeExpiredLocked(Deque<Entry> q, long nowMs) {
        while (!q.isEmpty() && (nowMs - q.peekFirst().timestampMs) > ENTRY_TTL_MS) {
            q.pollFirst();
        }
    }

    public synchronized SnapshotResult snapshotForCompanion(
            UUID botUuid,
            String dimension,
            double bx,
            double by,
            double bz,
            long afterSeq,
            int maxAgeSec,
            double maxDist,
            int maxItems,
            UUID primaryFriendUuidOrNull
    ) {
        return snapshotForCompanionAt(System.currentTimeMillis(), botUuid, dimension, bx, by, bz,
                afterSeq, maxAgeSec, maxDist, maxItems, primaryFriendUuidOrNull);
    }

    public synchronized SnapshotResult snapshotForCompanionAt(
            long nowMs,
            UUID botUuid,
            String dimension,
            double bx,
            double by,
            double bz,
            long afterSeq,
            int maxAgeSec,
            double maxDist,
            int maxItems,
            UUID primaryFriendUuidOrNull
    ) {
        if (botUuid == null || buffers.isEmpty()) {
            return new SnapshotResult(List.of(), afterSeq, false, Double.MAX_VALUE);
        }
        long maxAgeMs = Math.max(1L, Math.min(30L, maxAgeSec)) * 1000L;
        double rawDist = Double.isFinite(maxDist) ? maxDist : WITNESS_MAX_DIST;
        double safeDistSq = Math.max(1.0, Math.min(WITNESS_MAX_DIST, rawDist));
        safeDistSq = safeDistSq * safeDistSq;
        int limit = Math.max(1, Math.min(24, maxItems));
        String dim = dimension != null ? dimension : "";

        List<Entry> matched = new ArrayList<>();
        long maxSeq = afterSeq;
        boolean hasHighSalience = false;
        double minDistSq = Double.MAX_VALUE;

        for (Deque<Entry> q : buffers.values()) {
            purgeExpiredLocked(q, nowMs);
            for (Entry e : q) {
                if (e.seq <= afterSeq) continue;
                if ((nowMs - e.timestampMs) > maxAgeMs) continue;
                if (primaryFriendUuidOrNull != null && !primaryFriendUuidOrNull.equals(e.actorUuid)) continue;
                if (!dim.isEmpty() && !dim.equals(e.dimension)) continue;
                if (!e.witnesses.containsKey(botUuid)) continue;
                double dSq = e.distSqTo(bx, by, bz);
                if (dSq > safeDistSq) continue;
                matched.add(e);
                if (e.seq > maxSeq) maxSeq = e.seq;
                if (e.highSalience) hasHighSalience = true;
                if (dSq < minDistSq) minDistSq = dSq;
            }
        }
        if (matched.isEmpty()) {
            return new SnapshotResult(List.of(), afterSeq, false, Double.MAX_VALUE);
        }
        matched.sort((a, b) -> Long.compare(a.seq, b.seq));
        int start = Math.max(0, matched.size() - limit);
        List<JsonObject> out = new ArrayList<>(matched.size() - start);
        for (int i = start; i < matched.size(); i++) {
            out.add(matched.get(i).toJsonFor(botUuid));
        }
        return new SnapshotResult(out, maxSeq, hasHighSalience,
                minDistSq == Double.MAX_VALUE ? Double.MAX_VALUE : Math.sqrt(minDistSq));
    }

    public synchronized void removePlayer(UUID playerUuid) {
        if (playerUuid == null) return;
        buffers.remove(playerUuid);
        String suffix = "|" + playerUuid;
        losCache.keySet().removeIf(k -> k.endsWith(suffix));
    }

    public synchronized void clear() {
        buffers.clear();
        losCache.clear();
        blockLosBudget.clear();
    }
}
