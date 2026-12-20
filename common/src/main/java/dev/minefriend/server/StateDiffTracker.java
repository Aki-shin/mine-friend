package dev.minefriend.server;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import dev.minefriend.brain.BotHardwareBridge;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;

/**
 * Tracks per-cursor baselines, dedup digests, epoch, and context-pressure counters
 * in a single LRU-bounded {@link CursorState} map across {@code wait_for_event} wakeups.
 */
public final class StateDiffTracker {
    private static final int MAX_CURSORS = 64;
    private static final int MAX_CURSOR_KEY_LEN = 64;
    private static final int MAX_NOTABLE_PER_DIFF = 16;
    private static final long AUDIO_PROXY_MAX_BYTES_PER_BLOCK = 8_000L;
    private static final long PRESSURE_REEMIT_BYTES = 50_000L;
    private static final int PRESSURE_REEMIT_WAKEUPS = 15;

    private static final class CursorState {
        int cursorEpoch = 1;
        long lastResyncMs = 0L;
        Baseline baseline = null;
        String lastSkillsIndexDigest = null;
        String lastActiveParamsDigest = null;
        String lastSceneSig = null;
        String lastSceneSectorKey = "";
        String lastPersonaDigest = null;
        String lastRecalledLtmDigest = null;
        String lastSessionSummaryDigest = null;
        long lastStmSeq = -1L;
        long maxFriendActionSeq = 0L;
        long bytesSent = 0L;
        int wakeups = 0;
        int idleTimeouts = 0;
        boolean pressureSignaled = false;
        long lastPressureBytes = 0L;
        int lastPressureWeightedWakeups = 0;
    }

    private static final class Baseline {
        final long timestampMs;
        final boolean joined;
        final boolean alive;
        final boolean awaitingRespawn;
        final String dimension;
        final String biome;
        final boolean hasSelf;
        final double x;
        final double y;
        final double z;
        final double health;
        final int food;
        final String activeBehavior;
        final String activeBranch;
        final String goalText;
        final Map<String, Integer> inventoryTotals;
        final Set<String> learnedSkills;
        final double friendDistance;
        final Map<String, Long> blocksBroken;
        final Map<String, Long> blocksPlaced;
        final long maxNotablePlacementSeq;
        final int nearbyDropStacks;
        final int nearbyDropItems;
        final double totalPathDistance;
        final long jumpEvents;
        final long waterTicks;
        final long airTicks;
        final boolean hasIsNight;
        final boolean isNight;
        final String mainHand;
        final int mainHandDurability;
        final boolean inWater;
        final String feetFluid;
        final boolean underWater;
        final int airSupply;
        final int blockLight;
        final int skyLight;
        final int hostilesCount;
        final boolean brainEnabled;
        final boolean hasVisibleFriend;
        final String friendName;
        final boolean friendFlying;
        final boolean friendFallFlying;
        final boolean friendSleeping;
        final String friendVehicle;
        final boolean hasFriendAlive;
        final boolean friendAlive;
        final boolean isRaining;
        final boolean isThundering;
        final boolean onFire;
        final boolean inLava;
        final boolean sleeping;
        final boolean externalContainerOpen;
        final String activeEffectsSig;
        final boolean friendPresent;
        final int nearbyPlayersCount;
        final String gameMode;
        final boolean flying;

        Baseline(
                long timestampMs,
                boolean joined,
                boolean alive,
                boolean awaitingRespawn,
                String dimension,
                String biome,
                boolean hasSelf,
                double x,
                double y,
                double z,
                double health,
                int food,
                String activeBehavior,
                String activeBranch,
                String goalText,
                Map<String, Integer> inventoryTotals,
                Set<String> learnedSkills,
                double friendDistance,
                Map<String, Long> blocksBroken,
                Map<String, Long> blocksPlaced,
                long maxNotablePlacementSeq,
                int nearbyDropStacks,
                int nearbyDropItems,
                double totalPathDistance,
                long jumpEvents,
                long waterTicks,
                long airTicks,
                boolean hasIsNight,
                boolean isNight,
                String mainHand,
                int mainHandDurability,
                boolean inWater,
                String feetFluid,
                boolean underWater,
                int airSupply,
                int blockLight,
                int skyLight,
                int hostilesCount,
                boolean brainEnabled,
                boolean hasVisibleFriend,
                String friendName,
                boolean friendFlying,
                boolean friendFallFlying,
                boolean friendSleeping,
                String friendVehicle,
                boolean hasFriendAlive,
                boolean friendAlive,
                boolean isRaining,
                boolean isThundering,
                boolean onFire,
                boolean inLava,
                boolean sleeping,
                boolean externalContainerOpen,
                String activeEffectsSig,
                boolean friendPresent,
                int nearbyPlayersCount,
                String gameMode,
                boolean flying
        ) {
            this.timestampMs = timestampMs;
            this.joined = joined;
            this.alive = alive;
            this.awaitingRespawn = awaitingRespawn;
            this.dimension = dimension;
            this.biome = biome;
            this.hasSelf = hasSelf;
            this.x = x;
            this.y = y;
            this.z = z;
            this.health = health;
            this.food = food;
            this.activeBehavior = activeBehavior;
            this.activeBranch = activeBranch;
            this.goalText = goalText;
            this.inventoryTotals = inventoryTotals;
            this.learnedSkills = learnedSkills;
            this.friendDistance = friendDistance;
            this.blocksBroken = blocksBroken;
            this.blocksPlaced = blocksPlaced;
            this.maxNotablePlacementSeq = maxNotablePlacementSeq;
            this.nearbyDropStacks = nearbyDropStacks;
            this.nearbyDropItems = nearbyDropItems;
            this.totalPathDistance = totalPathDistance;
            this.jumpEvents = jumpEvents;
            this.waterTicks = waterTicks;
            this.airTicks = airTicks;
            this.hasIsNight = hasIsNight;
            this.isNight = isNight;
            this.mainHand = mainHand;
            this.mainHandDurability = mainHandDurability;
            this.inWater = inWater;
            this.feetFluid = feetFluid != null ? feetFluid : "";
            this.underWater = underWater;
            this.airSupply = airSupply;
            this.blockLight = blockLight;
            this.skyLight = skyLight;
            this.hostilesCount = hostilesCount;
            this.brainEnabled = brainEnabled;
            this.hasVisibleFriend = hasVisibleFriend;
            this.friendName = friendName;
            this.friendFlying = friendFlying;
            this.friendFallFlying = friendFallFlying;
            this.friendSleeping = friendSleeping;
            this.friendVehicle = friendVehicle;
            this.hasFriendAlive = hasFriendAlive;
            this.friendAlive = friendAlive;
            this.isRaining = isRaining;
            this.isThundering = isThundering;
            this.onFire = onFire;
            this.inLava = inLava;
            this.sleeping = sleeping;
            this.externalContainerOpen = externalContainerOpen;
            this.activeEffectsSig = activeEffectsSig;
            this.friendPresent = friendPresent;
            this.nearbyPlayersCount = nearbyPlayersCount;
            this.gameMode = gameMode != null ? gameMode : "";
            this.flying = flying;
        }
        Baseline withMaxNotablePlacementSeq(long newMaxSeq) {
            return new Baseline(
                    timestampMs, joined, alive, awaitingRespawn, dimension, biome, hasSelf,
                    x, y, z, health, food, activeBehavior, activeBranch, goalText,
                    inventoryTotals, learnedSkills, friendDistance, blocksBroken, blocksPlaced,
                    newMaxSeq, nearbyDropStacks, nearbyDropItems,
                    totalPathDistance, jumpEvents, waterTicks, airTicks,
                    hasIsNight, isNight, mainHand, mainHandDurability, inWater, feetFluid, underWater, airSupply, blockLight, skyLight, hostilesCount, brainEnabled,
                    hasVisibleFriend, friendName, friendFlying, friendFallFlying, friendSleeping, friendVehicle, hasFriendAlive, friendAlive,
                    isRaining, isThundering, onFire, inLava, sleeping, externalContainerOpen, activeEffectsSig, friendPresent, nearbyPlayersCount, gameMode, flying
            );
        }
    }

    private final Object lock = new Object();
    private final Map<String, CursorState> cursors = new LinkedHashMap<>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, CursorState> eldest) {
            return size() > MAX_CURSORS;
        }
    };

    private static String normalizeCursor(String rawCursor) {
        if (rawCursor == null || rawCursor.isBlank()) return "default";
        String c = rawCursor.trim();
        if (c.length() <= MAX_CURSOR_KEY_LEN) return c;
        String suffix = sha256Hex(c).substring(0, 12);
        return c.substring(0, MAX_CURSOR_KEY_LEN - 13) + ":" + suffix;
    }

    private CursorState getOrCreateLocked(String rawCursor) {
        String key = normalizeCursor(rawCursor);
        CursorState cs = cursors.get(key);
        if (cs == null) {
            cs = new CursorState();
            cursors.put(key, cs);
        }
        return cs;
    }

    private static boolean epochMatches(CursorState cs, int expectedEpoch) {
        return expectedEpoch <= 0 || cs.cursorEpoch == expectedEpoch;
    }

    public static String sha256Hex(String value) {
        if (value == null) return "";
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(value.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (Exception e) {
            return Integer.toHexString(value.hashCode()) + ":" + value.length();
        }
    }

    public int getCursorEpoch(String rawCursor) {
        synchronized (lock) {
            CursorState cs = cursors.get(normalizeCursor(rawCursor));
            return cs != null ? cs.cursorEpoch : 1;
        }
    }

    public boolean hasBaseline(String rawCursor) {
        synchronized (lock) {
            CursorState cs = cursors.get(normalizeCursor(rawCursor));
            return cs != null && cs.baseline != null;
        }
    }

    public boolean isResyncCooldownActive(String rawCursor, long cooldownMs) {
        if (cooldownMs <= 0L) return false;
        synchronized (lock) {
            CursorState cs = cursors.get(normalizeCursor(rawCursor));
            return cs != null && cs.lastResyncMs > 0L && (System.currentTimeMillis() - cs.lastResyncMs) < cooldownMs;
        }
    }

    public int resyncCursor(String rawCursor) {
        synchronized (lock) {
            CursorState cs = getOrCreateLocked(rawCursor);
            cs.cursorEpoch++;
            cs.lastResyncMs = System.currentTimeMillis();
            cs.baseline = null;
            cs.lastSkillsIndexDigest = null;
            cs.lastActiveParamsDigest = null;
            cs.lastSceneSig = null;
            cs.lastSceneSectorKey = "";
            cs.lastPersonaDigest = null;
            cs.lastRecalledLtmDigest = null;
            cs.lastSessionSummaryDigest = null;
            cs.lastStmSeq = -1L;
            cs.maxFriendActionSeq = 0L;
            cs.bytesSent = 0L;
            cs.wakeups = 0;
            cs.idleTimeouts = 0;
            cs.pressureSignaled = false;
            cs.lastPressureBytes = 0L;
            cs.lastPressureWeightedWakeups = 0;
            return cs.cursorEpoch;
        }
    }

    public boolean shouldEmitScene(String rawCursor, String signature) {
        return shouldEmitScene(rawCursor, 0, signature);
    }

    public boolean shouldEmitScene(String rawCursor, int expectedEpoch, String signature) {
        if (signature == null || signature.isEmpty()) return false;
        String digest = sha256Hex(signature);
        synchronized (lock) {
            CursorState cs = getOrCreateLocked(rawCursor);
            if (!epochMatches(cs, expectedEpoch)) return false;
            String prev = cs.lastSceneSig;
            cs.lastSceneSig = digest;
            return !Objects.equals(prev, digest);
        }
    }

    public void recordSentSceneSig(String rawCursor, String signature) {
        recordSentSceneSig(rawCursor, 0, signature);
    }

    public void recordSentSceneSig(String rawCursor, int expectedEpoch, String signature) {
        if (signature == null || signature.isEmpty()) return;
        String digest = sha256Hex(signature);
        synchronized (lock) {
            CursorState cs = getOrCreateLocked(rawCursor);
            if (!epochMatches(cs, expectedEpoch)) return;
            cs.lastSceneSig = digest;
        }
    }

    public String getLastSceneSectorKey(String rawCursor) {
        synchronized (lock) {
            CursorState cs = cursors.get(normalizeCursor(rawCursor));
            return cs != null ? cs.lastSceneSectorKey : "";
        }
    }

    public void recordSentSceneSectorKey(String rawCursor, String sectorKey) {
        recordSentSceneSectorKey(rawCursor, 0, sectorKey);
    }

    public void recordSentSceneSectorKey(String rawCursor, int expectedEpoch, String sectorKey) {
        if (sectorKey == null || sectorKey.isEmpty()) return;
        synchronized (lock) {
            CursorState cs = getOrCreateLocked(rawCursor);
            if (!epochMatches(cs, expectedEpoch)) return;
            cs.lastSceneSectorKey = sectorKey;
        }
    }

    public long getMaxFriendActionSeq(String rawCursor) {
        synchronized (lock) {
            CursorState cs = cursors.get(normalizeCursor(rawCursor));
            return cs != null ? cs.maxFriendActionSeq : 0L;
        }
    }

    public void advanceFriendActionSeq(String rawCursor, long seq) {
        advanceFriendActionSeq(rawCursor, 0, seq);
    }

    public void advanceFriendActionSeq(String rawCursor, int expectedEpoch, long seq) {
        synchronized (lock) {
            CursorState cs = getOrCreateLocked(rawCursor);
            if (!epochMatches(cs, expectedEpoch)) return;
            if (seq > cs.maxFriendActionSeq) cs.maxFriendActionSeq = seq;
        }
    }

    public boolean shouldEmitSkillNames(String rawCursor, String serialized) {
        return shouldEmitSkillNames(rawCursor, 0, serialized);
    }

    public boolean shouldEmitSkillNames(String rawCursor, int expectedEpoch, String serialized) {
        String digest = sha256Hex(serialized == null ? "[]" : serialized);
        synchronized (lock) {
            CursorState cs = getOrCreateLocked(rawCursor);
            if (!epochMatches(cs, expectedEpoch)) return false;
            String prev = cs.lastSkillsIndexDigest;
            cs.lastSkillsIndexDigest = digest;
            return !Objects.equals(prev, digest);
        }
    }

    public boolean shouldEmitActiveParams(String rawCursor, String serialized) {
        return shouldEmitActiveParams(rawCursor, 0, serialized);
    }

    public boolean shouldEmitActiveParams(String rawCursor, int expectedEpoch, String serialized) {
        String digest = sha256Hex(serialized == null ? "{}" : serialized);
        synchronized (lock) {
            CursorState cs = getOrCreateLocked(rawCursor);
            if (!epochMatches(cs, expectedEpoch)) return false;
            String prev = cs.lastActiveParamsDigest;
            cs.lastActiveParamsDigest = digest;
            return !Objects.equals(prev, digest);
        }
    }

    public void recordSentHashes(String rawCursor, String skillNamesSerialized, String activeParamsSerialized) {
        recordSentHashes(rawCursor, 0, skillNamesSerialized, activeParamsSerialized);
    }

    public void recordSentHashes(String rawCursor, int expectedEpoch, String skillNamesSerialized, String activeParamsSerialized) {
        synchronized (lock) {
            CursorState cs = getOrCreateLocked(rawCursor);
            if (!epochMatches(cs, expectedEpoch)) return;
            if (skillNamesSerialized != null) {
                cs.lastSkillsIndexDigest = sha256Hex(skillNamesSerialized);
            }
            if (activeParamsSerialized != null) {
                cs.lastActiveParamsDigest = sha256Hex(activeParamsSerialized);
            }
        }
    }

    public boolean shouldEmitPersona(String rawCursor, int expectedEpoch, String persona) {
        String val = persona == null ? "" : persona;
        String digest = sha256Hex(val);
        synchronized (lock) {
            CursorState cs = getOrCreateLocked(rawCursor);
            if (!epochMatches(cs, expectedEpoch)) return false;
            String prev = cs.lastPersonaDigest;
            cs.lastPersonaDigest = digest;
            return prev == null || !Objects.equals(prev, digest);
        }
    }

    public void recordSentPersona(String rawCursor, int expectedEpoch, String persona) {
        String digest = sha256Hex(persona == null ? "" : persona);
        synchronized (lock) {
            CursorState cs = getOrCreateLocked(rawCursor);
            if (!epochMatches(cs, expectedEpoch)) return;
            cs.lastPersonaDigest = digest;
        }
    }

    public boolean shouldEmitRecalledLtm(String rawCursor, int expectedEpoch, String recalledJson) {
        String val = recalledJson == null ? "[]" : recalledJson;
        String digest = sha256Hex(val);
        synchronized (lock) {
            CursorState cs = getOrCreateLocked(rawCursor);
            if (!epochMatches(cs, expectedEpoch)) return false;
            String prev = cs.lastRecalledLtmDigest;
            cs.lastRecalledLtmDigest = digest;
            return prev == null || !Objects.equals(prev, digest);
        }
    }

    public void recordSentRecalledLtm(String rawCursor, int expectedEpoch, String recalledJson) {
        String digest = sha256Hex(recalledJson == null ? "[]" : recalledJson);
        synchronized (lock) {
            CursorState cs = getOrCreateLocked(rawCursor);
            if (!epochMatches(cs, expectedEpoch)) return;
            cs.lastRecalledLtmDigest = digest;
        }
    }

    public boolean shouldEmitSessionSummary(String rawCursor, int expectedEpoch, String summary) {
        String val = summary == null ? "" : summary;
        String digest = sha256Hex(val);
        synchronized (lock) {
            CursorState cs = getOrCreateLocked(rawCursor);
            if (!epochMatches(cs, expectedEpoch)) return false;
            String prev = cs.lastSessionSummaryDigest;
            cs.lastSessionSummaryDigest = digest;
            return prev == null || !Objects.equals(prev, digest);
        }
    }

    public void recordSentSessionSummary(String rawCursor, int expectedEpoch, String summary) {
        String digest = sha256Hex(summary == null ? "" : summary);
        synchronized (lock) {
            CursorState cs = getOrCreateLocked(rawCursor);
            if (!epochMatches(cs, expectedEpoch)) return;
            cs.lastSessionSummaryDigest = digest;
        }
    }

    public long getLastStmSeq(String rawCursor) {
        synchronized (lock) {
            CursorState cs = cursors.get(normalizeCursor(rawCursor));
            return cs != null ? cs.lastStmSeq : -1L;
        }
    }

    public void recordSentStmSeq(String rawCursor, int expectedEpoch, long seq) {
        synchronized (lock) {
            CursorState cs = getOrCreateLocked(rawCursor);
            if (!epochMatches(cs, expectedEpoch)) return;
            if (seq > cs.lastStmSeq) {
                cs.lastStmSeq = seq;
            }
        }
    }

    public void recordBytesOnly(String rawCursor, int expectedEpoch, long bytes) {
        if (bytes <= 0L) return;
        synchronized (lock) {
            CursorState cs = getOrCreateLocked(rawCursor);
            if (!epochMatches(cs, expectedEpoch)) return;
            cs.bytesSent += bytes;
        }
    }

    public JsonObject recordWaitDeliveryAndCheckPressure(
            String rawCursor,
            int expectedEpoch,
            long textBytes,
            int audioBlockCount,
            long audioBase64BytesTotal,
            boolean isIdleTimeout,
            int byteThreshold,
            int wakeupThreshold
    ) {
        int effBytes = byteThreshold <= 0 ? 180_000 : byteThreshold;
        int effWakeups = wakeupThreshold <= 0 ? 40 : wakeupThreshold;
        synchronized (lock) {
            CursorState cs = getOrCreateLocked(rawCursor);
            if (!epochMatches(cs, expectedEpoch)) return null;
            long audioProxy = audioBlockCount > 0
                    ? Math.min(Math.max(0L, audioBase64BytesTotal) / 8L, AUDIO_PROXY_MAX_BYTES_PER_BLOCK * audioBlockCount)
                    : 0L;
            cs.bytesSent += Math.max(0L, textBytes) + audioProxy;
            if (isIdleTimeout) {
                cs.idleTimeouts++;
            } else {
                cs.wakeups++;
            }
            int weightedWakeups = cs.wakeups + (cs.idleTimeouts / 4);
            boolean over = cs.bytesSent >= effBytes || weightedWakeups >= effWakeups;
            if (!over) return null;
            boolean shouldEmit = !cs.pressureSignaled
                    || (cs.bytesSent - cs.lastPressureBytes) >= PRESSURE_REEMIT_BYTES
                    || (weightedWakeups - cs.lastPressureWeightedWakeups) >= PRESSURE_REEMIT_WAKEUPS;
            if (!shouldEmit) return null;
            cs.pressureSignaled = true;
            cs.lastPressureBytes = cs.bytesSent;
            cs.lastPressureWeightedWakeups = weightedWakeups;
            JsonObject p = new JsonObject();
            p.addProperty("level", "rotate_recommended");
            p.addProperty("cursor_epoch", cs.cursorEpoch);
            p.addProperty("bytes_sent", cs.bytesSent);
            p.addProperty("wakeups", cs.wakeups);
            p.addProperty("idle_timeouts", cs.idleTimeouts);
            p.addProperty("hint", "Checkpoint WM/STM/diary after urgent events, rotate & call resync=true (single-agent: consolidate instead of exiting).");
            return p;
        }
    }

    public void seedBaseline(
            String rawCursor,
            int expectedEpoch,
            JsonObject worldSnapshot,
            JsonObject presenceJson,
            String activeBehavior,
            String activeBranch,
            String goalText,
            Set<String> learnedSkills,
            BotHardwareBridge.ActionTelemetrySnapshot telemetry,
            boolean brainEnabled
    ) {
        if (worldSnapshot == null) return;
        synchronized (lock) {
            CursorState cs = getOrCreateLocked(rawCursor);
            if (!epochMatches(cs, expectedEpoch)) return;
            cs.baseline = captureBaseline(worldSnapshot, presenceJson, activeBehavior, activeBranch, goalText, learnedSkills, telemetry, brainEnabled, cs.baseline);
        }
    }

    public JsonObject computeAndAdvance(
            String rawCursor,
            JsonObject worldSnapshot,
            JsonObject presenceJson,
            String activeBehavior,
            String activeBranch,
            String goalText,
            Set<String> learnedSkills
    ) {
        return computeAndAdvance(
                rawCursor, worldSnapshot, presenceJson, activeBehavior, activeBranch, goalText, learnedSkills, null
        );
    }

    public JsonObject computeAndAdvance(
            String rawCursor,
            JsonObject worldSnapshot,
            JsonObject presenceJson,
            String activeBehavior,
            String activeBranch,
            String goalText,
            Set<String> learnedSkills,
            BotHardwareBridge.ActionTelemetrySnapshot telemetry
    ) {
        return computeAndAdvance(
                rawCursor, worldSnapshot, presenceJson, activeBehavior, activeBranch, goalText, learnedSkills, telemetry, true
        );
    }

    public JsonObject computeAndAdvance(
            String rawCursor,
            JsonObject worldSnapshot,
            JsonObject presenceJson,
            String activeBehavior,
            String activeBranch,
            String goalText,
            Set<String> learnedSkills,
            BotHardwareBridge.ActionTelemetrySnapshot telemetry,
            boolean brainEnabled
    ) {
        return computeAndAdvance(
                rawCursor, worldSnapshot, presenceJson, activeBehavior, activeBranch, goalText,
                learnedSkills, telemetry, brainEnabled, 0
        );
    }

    public JsonObject computeAndAdvance(
            String rawCursor,
            JsonObject worldSnapshot,
            JsonObject presenceJson,
            String activeBehavior,
            String activeBranch,
            String goalText,
            Set<String> learnedSkills,
            BotHardwareBridge.ActionTelemetrySnapshot telemetry,
            boolean brainEnabled,
            int expectedEpoch
    ) {
        String cursor = normalizeCursor(rawCursor);
        Baseline prev;
        int curEpoch;
        synchronized (lock) {
            CursorState cs = getOrCreateLocked(cursor);
            if (!epochMatches(cs, expectedEpoch)) {
                JsonObject stale = new JsonObject();
                stale.addProperty("cursor", cursor);
                stale.addProperty("cursor_epoch", cs.cursorEpoch);
                stale.addProperty("stale_epoch", true);
                stale.addProperty("has_changes", false);
                return stale;
            }
            prev = cs.baseline;
            curEpoch = cs.cursorEpoch;
        }
        Baseline cur = captureBaseline(worldSnapshot, presenceJson, activeBehavior, activeBranch, goalText, learnedSkills, telemetry, brainEnabled, prev);

        JsonObject out = new JsonObject();
        out.addProperty("cursor", cursor);
        out.addProperty("cursor_epoch", curEpoch);
        if (prev == null) {
            if (worldSnapshot == null) {
                out.addProperty("snapshot_unavailable", true);
                out.addProperty("first_snapshot", true);
                out.addProperty("has_changes", false);
                return out;
            }
            synchronized (lock) {
                CursorState cs = getOrCreateLocked(cursor);
                if (epochMatches(cs, expectedEpoch)) {
                    cs.baseline = cur;
                }
            }
            out.addProperty("first_snapshot", true);
            out.addProperty("has_changes", false);
            return out;
        }

        if (worldSnapshot == null) {
            out.addProperty("snapshot_unavailable", true);
        }

        out.addProperty("first_snapshot", false);
        double elapsedSec = Math.round(Math.max(0L, cur.timestampMs - prev.timestampMs) / 100.0) / 10.0;
        out.addProperty("elapsed_sec", elapsedSec);

        boolean hasChanges = false;

        if (prev.joined != cur.joined || prev.alive != cur.alive || prev.awaitingRespawn != cur.awaitingRespawn) {
            JsonObject pc = new JsonObject();
            pc.addProperty("joined_from", prev.joined);
            pc.addProperty("joined_to", cur.joined);
            pc.addProperty("alive_from", prev.alive);
            pc.addProperty("alive_to", cur.alive);
            pc.addProperty("awaiting_respawn_from", prev.awaitingRespawn);
            pc.addProperty("awaiting_respawn_to", cur.awaitingRespawn);
            out.add("presence_changed", pc);
            hasChanges = true;
        }

        if (!Objects.equals(prev.dimension, cur.dimension) && (!prev.dimension.isEmpty() || !cur.dimension.isEmpty())) {
            JsonObject dc = new JsonObject();
            dc.addProperty("from", prev.dimension);
            dc.addProperty("to", cur.dimension);
            out.add("dimension_changed", dc);
            hasChanges = true;
        }

        if (!Objects.equals(prev.biome, cur.biome) && !prev.biome.isEmpty() && !cur.biome.isEmpty()) {
            JsonObject bc = new JsonObject();
            bc.addProperty("from", prev.biome);
            bc.addProperty("to", cur.biome);
            out.add("biome_changed", bc);
            hasChanges = true;
        }

        if (!prev.hasSelf && cur.hasSelf) {
            out.addProperty("self_appeared", true);
            hasChanges = true;
        }

        if (prev.hasSelf && cur.hasSelf && !Double.isNaN(prev.x) && !Double.isNaN(cur.x)) {
            double dx = cur.x - prev.x;
            double dy = cur.y - prev.y;
            double dz = cur.z - prev.z;
            double moved = Math.sqrt(dx * dx + dy * dy + dz * dz);
            if (moved >= 0.25) {
                out.addProperty("moved_blocks", round1(moved));
                hasChanges = true;
            }
        }

        if (prev.hasSelf && cur.hasSelf && !Double.isNaN(prev.health) && !Double.isNaN(cur.health)) {
            double dh = cur.health - prev.health;
            if (Math.abs(dh) >= 0.5) {
                out.addProperty("health_delta", round1(dh));
                hasChanges = true;
            }
        }

        if (prev.hasSelf && cur.hasSelf && prev.food >= 0 && cur.food >= 0 && prev.food != cur.food) {
            out.addProperty("food_delta", cur.food - prev.food);
            hasChanges = true;
        }

        if (prev.hasIsNight && cur.hasIsNight && prev.isNight != cur.isNight) {
            JsonObject nc = new JsonObject();
            nc.addProperty("from", prev.isNight);
            nc.addProperty("to", cur.isNight);
            out.add("is_night_changed", nc);
            hasChanges = true;
        }

        if (prev.hasSelf && cur.hasSelf) {
            if (!Objects.equals(prev.mainHand, cur.mainHand)) {
                JsonObject mhc = new JsonObject();
                mhc.addProperty("from", prev.mainHand);
                mhc.addProperty("to", cur.mainHand);
                out.add("main_hand_changed", mhc);
                hasChanges = true;
            }
            if (cur.mainHandDurability >= 0
                    && cur.mainHandDurability != prev.mainHandDurability
                    && (cur.mainHandDurability <= 20
                            || (prev.mainHandDurability >= 0 && prev.mainHandDurability - cur.mainHandDurability >= 10))) {
                out.addProperty("main_hand_durability", cur.mainHandDurability);
                hasChanges = true;
            }
            if (prev.inWater != cur.inWater) {
                out.addProperty("in_water", cur.inWater);
                hasChanges = true;
            }
            if (!Objects.equals(prev.feetFluid, cur.feetFluid)) {
                JsonObject ffc = new JsonObject();
                ffc.addProperty("from", prev.feetFluid);
                ffc.addProperty("to", cur.feetFluid);
                out.add("feet_fluid_changed", ffc);
                hasChanges = true;
            }
            if (prev.underWater != cur.underWater) {
                out.addProperty("under_water", cur.underWater);
                hasChanges = true;
            }
            if (cur.airSupply <= 120 && cur.airSupply != prev.airSupply) {
                out.addProperty("air_supply", cur.airSupply);
                hasChanges = true;
            }
            int prevEffectiveLight = Math.max(Math.max(0, prev.blockLight), prev.isNight ? 0 : Math.max(0, prev.skyLight));
            int curEffectiveLight = Math.max(Math.max(0, cur.blockLight), cur.isNight ? 0 : Math.max(0, cur.skyLight));
            if (cur.blockLight >= 0 && cur.blockLight <= 2 && prevEffectiveLight > 4 && curEffectiveLight <= 2) {
                out.addProperty("block_light", cur.blockLight);
                hasChanges = true;
            }
        }

        if (cur.hostilesCount != prev.hostilesCount) {
            JsonObject hc = new JsonObject();
            hc.addProperty("from", prev.hostilesCount);
            hc.addProperty("to", cur.hostilesCount);
            out.add("hostiles_count", hc);
            hasChanges = true;
        }
        if (prev.isRaining != cur.isRaining) {
            out.addProperty("is_raining_changed", cur.isRaining);
            hasChanges = true;
        }
        if (prev.isThundering != cur.isThundering) {
            out.addProperty("is_thundering_changed", cur.isThundering);
            hasChanges = true;
        }
        if (prev.hasSelf && cur.hasSelf) {
            if (prev.onFire != cur.onFire) {
                out.addProperty("on_fire_changed", cur.onFire);
                hasChanges = true;
            }
            if (prev.inLava != cur.inLava) {
                out.addProperty("in_lava_changed", cur.inLava);
                hasChanges = true;
            }
            if (prev.sleeping != cur.sleeping) {
                out.addProperty("sleeping_changed", cur.sleeping);
                hasChanges = true;
            }
            if (prev.externalContainerOpen != cur.externalContainerOpen) {
                out.addProperty("external_container_open_changed", cur.externalContainerOpen);
                hasChanges = true;
            }
            if (!Objects.equals(prev.activeEffectsSig, cur.activeEffectsSig)) {
                out.addProperty("active_effects_changed", cur.activeEffectsSig);
                hasChanges = true;
            }
            if (!prev.gameMode.isEmpty() && !cur.gameMode.isEmpty() && !Objects.equals(prev.gameMode, cur.gameMode)) {
                JsonObject gmc = new JsonObject();
                gmc.addProperty("from", prev.gameMode);
                gmc.addProperty("to", cur.gameMode);
                out.add("game_mode_changed", gmc);
                hasChanges = true;
            }
            if (prev.flying != cur.flying) {
                JsonObject fc = new JsonObject();
                fc.addProperty("from", prev.flying);
                fc.addProperty("to", cur.flying);
                out.add("flying_changed", fc);
                hasChanges = true;
            }
        }
        if (cur.nearbyPlayersCount != prev.nearbyPlayersCount) {
            JsonObject np = new JsonObject();
            np.addProperty("from", prev.nearbyPlayersCount);
            np.addProperty("to", cur.nearbyPlayersCount);
            out.add("nearby_players_count", np);
            hasChanges = true;
        }

        if (!Objects.equals(prev.activeBehavior, cur.activeBehavior)) {
            JsonObject behC = new JsonObject();
            behC.addProperty("from", prev.activeBehavior);
            behC.addProperty("to", cur.activeBehavior);
            out.add("behavior_changed", behC);
            hasChanges = true;
        }

        if (prev.brainEnabled != cur.brainEnabled) {
            JsonObject beC = new JsonObject();
            beC.addProperty("from", prev.brainEnabled);
            beC.addProperty("to", cur.brainEnabled);
            out.add("brain_enabled_changed", beC);
            hasChanges = true;
        }

        if (!Objects.equals(prev.activeBranch, cur.activeBranch)) {
            JsonObject brC = new JsonObject();
            brC.addProperty("from", prev.activeBranch);
            brC.addProperty("to", cur.activeBranch);
            out.add("branch_changed", brC);
            hasChanges = true;
        }

        if (!Objects.equals(prev.goalText, cur.goalText)) {
            JsonObject gC = new JsonObject();
            gC.addProperty("from", prev.goalText);
            gC.addProperty("to", cur.goalText);
            out.add("goal_changed", gC);
            hasChanges = true;
        }

        if (prev.hasSelf && cur.hasSelf) {
            JsonObject invDelta = new JsonObject();
            Set<String> allItems = new TreeSet<>(prev.inventoryTotals.keySet());
            allItems.addAll(cur.inventoryTotals.keySet());
            for (String item : allItems) {
                int delta = cur.inventoryTotals.getOrDefault(item, 0) - prev.inventoryTotals.getOrDefault(item, 0);
                if (delta != 0) {
                    invDelta.addProperty(item, delta);
                }
            }
            if (invDelta.size() > 0) {
                out.add("inventory_delta", invDelta);
                hasChanges = true;
            }
        }

        JsonArray skillsAdded = new JsonArray();
        for (String s : cur.learnedSkills) {
            if (!prev.learnedSkills.contains(s)) skillsAdded.add(s);
        }
        if (!skillsAdded.isEmpty()) {
            out.add("skills_added", skillsAdded);
            hasChanges = true;
        }

        JsonArray skillsRemoved = new JsonArray();
        for (String s : prev.learnedSkills) {
            if (!cur.learnedSkills.contains(s)) skillsRemoved.add(s);
        }
        if (!skillsRemoved.isEmpty()) {
            out.add("skills_removed", skillsRemoved);
            hasChanges = true;
        }

        if (!Double.isNaN(prev.friendDistance) && !Double.isNaN(cur.friendDistance)
                && prev.friendDistance >= 0.0 && cur.friendDistance >= 0.0) {
            double dd = cur.friendDistance - prev.friendDistance;
            if (Math.abs(dd) >= 1.0) {
                out.addProperty("friend_distance_delta", round1(dd));
                hasChanges = true;
            }
        }
        if (prev.friendPresent != cur.friendPresent) {
            out.addProperty("friend_present_changed", cur.friendPresent);
            hasChanges = true;
        }
        if (prev.hasVisibleFriend != cur.hasVisibleFriend) {
            out.addProperty("friend_visible_changed", cur.hasVisibleFriend);
            hasChanges = true;
        }
        if (prev.friendPresent && cur.friendPresent && Objects.equals(prev.friendName, cur.friendName)
                && prev.hasFriendAlive && cur.hasFriendAlive
                && prev.friendAlive != cur.friendAlive) {
            out.addProperty("friend_alive_changed", cur.friendAlive);
            hasChanges = true;
        }
        if (prev.hasVisibleFriend && cur.hasVisibleFriend && Objects.equals(prev.friendName, cur.friendName)) {
            if (prev.friendFlying != cur.friendFlying) {
                out.addProperty("friend_flying_changed", cur.friendFlying);
                hasChanges = true;
            }
            if (prev.friendFallFlying != cur.friendFallFlying) {
                out.addProperty("friend_fall_flying_changed", cur.friendFallFlying);
                hasChanges = true;
            }
            if (prev.friendSleeping != cur.friendSleeping) {
                out.addProperty("friend_sleeping_changed", cur.friendSleeping);
                hasChanges = true;
            }
            if (!Objects.equals(prev.friendVehicle, cur.friendVehicle)) {
                out.addProperty("friend_vehicle_changed", cur.friendVehicle);
                hasChanges = true;
            }
        }

        JsonObject brokenDelta = computeLongDeltaTop(prev.blocksBroken, cur.blocksBroken, 12);
        if (brokenDelta.size() > 0) {
            out.add("blocks_broken", brokenDelta);
            hasChanges = true;
        }

        JsonObject placedDelta = computeLongDeltaTop(prev.blocksPlaced, cur.blocksPlaced, 12);
        if (placedDelta.size() > 0) {
            out.add("blocks_placed", placedDelta);
            hasChanges = true;
        }

        Baseline nextBaseline = cur;
        if (telemetry != null && telemetry.recentNotablePlacements() != null) {
            JsonArray notableArr = new JsonArray();
            long emittedMaxSeq = prev.maxNotablePlacementSeq;
            boolean morePending = false;
            List<BotHardwareBridge.PlacedNotableBlock> list = telemetry.recentNotablePlacements();
            for (int i = 0; i < list.size(); i++) {
                BotHardwareBridge.PlacedNotableBlock nb = list.get(i);
                if (nb.seq() <= prev.maxNotablePlacementSeq) continue;
                if (notableArr.size() >= MAX_NOTABLE_PER_DIFF) {
                    morePending = true;
                    break;
                }
                JsonObject no = new JsonObject();
                no.addProperty("id", nb.blockId());
                no.addProperty("x", nb.x());
                no.addProperty("y", nb.y());
                no.addProperty("z", nb.z());
                notableArr.add(no);
                if (nb.seq() > emittedMaxSeq) {
                    emittedMaxSeq = nb.seq();
                }
            }
            if (!notableArr.isEmpty()) {
                out.add("notable_blocks_placed", notableArr);
                hasChanges = true;
            }
            if (morePending) {
                out.addProperty("notable_blocks_more_pending", true);
                nextBaseline = cur.withMaxNotablePlacementSeq(emittedMaxSeq);
            }
        }

        if (prev.hasSelf && cur.hasSelf && telemetry != null) {
            JsonObject motion = new JsonObject();
            double netDisp = (!Double.isNaN(prev.x) && !Double.isNaN(cur.x))
                    ? Math.sqrt(Math.pow(cur.x - prev.x, 2) + Math.pow(cur.y - prev.y, 2) + Math.pow(cur.z - prev.z, 2))
                    : 0.0;
            double pathDelta = Math.max(0.0, cur.totalPathDistance - prev.totalPathDistance);
            long jumpsDelta = Math.max(0L, cur.jumpEvents - prev.jumpEvents);
            double waterSec = Math.max(0L, cur.waterTicks - prev.waterTicks) / 20.0;
            double airSec = Math.max(0L, cur.airTicks - prev.airTicks) / 20.0;
            double taskAge = Math.max(0.0, telemetry.activeTaskAgeSec());
            if (netDisp >= 0.05 || pathDelta >= 0.05 || jumpsDelta > 0L
                    || waterSec >= 0.05 || airSec >= 0.05 || taskAge >= 0.05) {
                motion.addProperty("net_displacement", round1(netDisp));
                motion.addProperty("path_distance", round1(pathDelta));
                motion.addProperty("jumps", jumpsDelta);
                motion.addProperty("water_sec", round1(waterSec));
                motion.addProperty("air_sec", round1(airSec));
                motion.addProperty("task_age_sec", round1(taskAge));
                out.add("motion", motion);
                if (pathDelta >= 0.3 || jumpsDelta > 0L) {
                    hasChanges = true;
                }
            }
        }

        if (cur.nearbyDropStacks != prev.nearbyDropStacks
                || Math.abs(cur.nearbyDropItems - prev.nearbyDropItems) >= 4) {
            JsonObject dropsSummary = new JsonObject();
            dropsSummary.addProperty("stacks", cur.nearbyDropStacks);
            dropsSummary.addProperty("items", cur.nearbyDropItems);
            out.add("nearby_drops", dropsSummary);
            hasChanges = true;
        }

        if (hasChanges) {
            synchronized (lock) {
                CursorState cs = getOrCreateLocked(cursor);
                if (epochMatches(cs, expectedEpoch)) {
                    cs.baseline = nextBaseline;
                }
            }
        }
        out.addProperty("has_changes", hasChanges);
        return out;
    }

    private static JsonObject computeLongDeltaTop(Map<String, Long> prev, Map<String, Long> cur, int cap) {
        List<Map.Entry<String, Long>> deltas = new ArrayList<>();
        for (Map.Entry<String, Long> e : cur.entrySet()) {
            long diff = e.getValue() - prev.getOrDefault(e.getKey(), 0L);
            if (diff > 0L) {
                deltas.add(Map.entry(e.getKey(), diff));
            }
        }
        deltas.sort(Map.Entry.<String, Long>comparingByValue().reversed());
        JsonObject out = new JsonObject();
        int count = 0;
        for (Map.Entry<String, Long> d : deltas) {
            out.addProperty(d.getKey(), d.getValue());
            if (++count >= cap) break;
        }
        return out;
    }

    public void reset() {
        synchronized (lock) {
            cursors.clear();
        }
    }

    private static Baseline captureBaseline(
            JsonObject snap,
            JsonObject presenceJson,
            String activeBehavior,
            String activeBranch,
            String goalText,
            Set<String> learnedSkills,
            BotHardwareBridge.ActionTelemetrySnapshot telemetry,
            boolean brainEnabled,
            Baseline prevFallback
    ) {
        if (snap == null && prevFallback != null) {
            Map<String, Long> brokenMap = (telemetry != null && telemetry.blocksBroken() != null)
                    ? telemetry.blocksBroken() : prevFallback.blocksBroken;
            Map<String, Long> placedMap = (telemetry != null && telemetry.blocksPlaced() != null)
                    ? telemetry.blocksPlaced() : prevFallback.blocksPlaced;
            long maxSeq = prevFallback.maxNotablePlacementSeq;
            if (telemetry != null && telemetry.recentNotablePlacements() != null) {
                for (BotHardwareBridge.PlacedNotableBlock nb : telemetry.recentNotablePlacements()) {
                    if (nb.seq() > maxSeq) maxSeq = nb.seq();
                }
            }
            Set<String> skillsCopy = learnedSkills != null ? new LinkedHashSet<>(learnedSkills) : prevFallback.learnedSkills;
            return new Baseline(
                    System.currentTimeMillis(),
                    presenceJson != null ? boolOr(presenceJson, "joined", prevFallback.joined) : prevFallback.joined,
                    presenceJson != null ? boolOr(presenceJson, "alive", prevFallback.alive) : prevFallback.alive,
                    presenceJson != null ? boolOr(presenceJson, "awaiting_respawn", prevFallback.awaitingRespawn) : prevFallback.awaitingRespawn,
                    prevFallback.dimension,
                    prevFallback.biome,
                    prevFallback.hasSelf,
                    prevFallback.x, prevFallback.y, prevFallback.z,
                    prevFallback.health,
                    prevFallback.food,
                    activeBehavior == null ? "" : activeBehavior.trim(),
                    activeBranch == null ? "" : activeBranch.trim(),
                    goalText == null ? "" : goalText.trim(),
                    prevFallback.inventoryTotals,
                    Set.copyOf(skillsCopy),
                    prevFallback.friendDistance,
                    brokenMap,
                    placedMap,
                    maxSeq,
                    prevFallback.nearbyDropStacks,
                    prevFallback.nearbyDropItems,
                    telemetry != null ? telemetry.totalPathDistance() : prevFallback.totalPathDistance,
                    telemetry != null ? telemetry.jumpEvents() : prevFallback.jumpEvents,
                    telemetry != null ? telemetry.waterTicks() : prevFallback.waterTicks,
                    telemetry != null ? telemetry.airTicks() : prevFallback.airTicks,
                    prevFallback.hasIsNight,
                    prevFallback.isNight,
                    prevFallback.mainHand,
                    prevFallback.mainHandDurability,
                    prevFallback.inWater,
                    prevFallback.feetFluid,
                    prevFallback.underWater,
                    prevFallback.airSupply,
                    prevFallback.blockLight,
                    prevFallback.skyLight,
                    prevFallback.hostilesCount,
                    brainEnabled,
                    prevFallback.hasVisibleFriend,
                    prevFallback.friendName,
                    prevFallback.friendFlying,
                    prevFallback.friendFallFlying,
                    prevFallback.friendSleeping,
                    prevFallback.friendVehicle,
                    prevFallback.hasFriendAlive,
                    prevFallback.friendAlive,
                    prevFallback.isRaining,
                    prevFallback.isThundering,
                    prevFallback.onFire,
                    prevFallback.inLava,
                    prevFallback.sleeping,
                    prevFallback.externalContainerOpen,
                    prevFallback.activeEffectsSig,
                    prevFallback.friendPresent,
                    prevFallback.nearbyPlayersCount,
                    prevFallback.gameMode,
                    prevFallback.flying
            );
        }

        JsonObject pres = presenceJson;
        if (pres == null && snap != null && snap.has("presence") && snap.get("presence").isJsonObject()) {
            pres = snap.getAsJsonObject("presence");
        }
        boolean joined = boolOr(pres, "joined", snap != null && boolOr(snap, "in_world", false));
        boolean alive = boolOr(pres, "alive", snap != null && boolOr(snap, "in_world", false));
        boolean awaitingRespawn = boolOr(pres, "awaiting_respawn", false);

        String dimension = snap != null ? strOr(snap, "dimension", "") : "";
        String biome = snap != null ? strOr(snap, "biome", "") : "";
        boolean hasSkyLight = snap == null || !snap.has("has_sky_light") || boolOr(snap, "has_sky_light", true);
        boolean hasFixedTime = snap != null && snap.has("has_fixed_time") && boolOr(snap, "has_fixed_time", false);
        boolean hasCeiling = snap != null && snap.has("has_ceiling") && boolOr(snap, "has_ceiling", false);
        boolean hasIsNight = hasSkyLight && !hasFixedTime && snap != null && snap.has("is_night") && snap.get("is_night").isJsonPrimitive();
        boolean isNight = hasIsNight && snap.get("is_night").getAsBoolean();

        boolean hasSelf = snap != null && snap.has("self") && snap.get("self").isJsonObject();
        double x = Double.NaN, y = Double.NaN, z = Double.NaN, health = Double.NaN;
        int food = -1;
        String mainHand = "";
        int mainHandDurability = -1;
        boolean inWater = false;
        String feetFluid = "";
        boolean underWater = false;
        int airSupply = 300;
        int blockLight = -1;
        int skyLight = 15;
        boolean isRaining = hasSkyLight && !hasCeiling && snap != null && boolOr(snap, "is_raining", false);
        boolean isThundering = hasSkyLight && !hasCeiling && snap != null && boolOr(snap, "is_thundering", false);
        boolean onFire = false;
        boolean inLava = false;
        boolean sleeping = false;
        boolean externalContainerOpen = false;
        String activeEffectsSig = "";
        String gameMode = "";
        boolean flying = false;
        Map<String, Integer> inv = new LinkedHashMap<>();

        if (hasSelf) {
            JsonObject self = snap.getAsJsonObject("self");
            if (self.has("pos") && self.get("pos").isJsonObject()) {
                JsonObject p = self.getAsJsonObject("pos");
                x = dblOr(p, "x", Double.NaN);
                y = dblOr(p, "y", Double.NaN);
                z = dblOr(p, "z", Double.NaN);
            }
            health = dblOr(self, "health", Double.NaN);
            food = intOr(self, "food", -1);
            mainHand = strOr(self, "main_hand", "");
            mainHandDurability = intOr(self, "main_hand_durability", -1);
            inWater = boolOr(self, "in_water", false);
            feetFluid = strOr(self, "feet_fluid", "");
            underWater = boolOr(self, "under_water", false);
            airSupply = intOr(self, "air_supply", 300);
            blockLight = intOr(self, "block_light", -1);
            skyLight = intOr(self, "sky_light", 15);
            onFire = boolOr(self, "on_fire", false);
            inLava = boolOr(self, "in_lava", false);
            sleeping = boolOr(self, "sleeping", false);
            externalContainerOpen = boolOr(self, "external_container_open", false);
            gameMode = strOr(self, "game_mode", "");
            flying = boolOr(self, "flying", false);
            if (self.has("active_effects") && self.get("active_effects").isJsonArray()) {
                Set<String> sortedEff = new TreeSet<>();
                for (JsonElement el : self.getAsJsonArray("active_effects")) {
                    if (el == null || el.isJsonNull()) continue;
                    if (el.isJsonObject()) {
                        JsonObject eo = el.getAsJsonObject();
                        String effId = strOr(eo, "id", "");
                        if (!effId.isEmpty()) {
                            int amp = intOr(eo, "amplifier", 0);
                            sortedEff.add(amp > 0 ? (effId + ":" + amp) : effId);
                        }
                    } else if (el.isJsonPrimitive()) {
                        sortedEff.add(el.getAsString());
                    }
                }
                activeEffectsSig = String.join(",", sortedEff);
            }
            if (self.has("inventory_totals") && self.get("inventory_totals").isJsonObject()) {
                for (Map.Entry<String, JsonElement> e : self.getAsJsonObject("inventory_totals").entrySet()) {
                    if (e.getValue().isJsonPrimitive() && e.getValue().getAsJsonPrimitive().isNumber()) {
                        inv.put(e.getKey(), e.getValue().getAsInt());
                    }
                }
            }
        }

        double friendDist = Double.NaN;
        boolean friendPresent = false;
        boolean hasVisFriend = false;
        String friendName = "";
        boolean friendFlying = false;
        boolean friendFallFlying = false;
        boolean friendSleeping = false;
        String friendVehicle = "";
        boolean hasFriendAlive = false;
        boolean friendAlive = true;
        if (snap != null && snap.has("friend") && snap.get("friend").isJsonObject()) {
            JsonObject fObj = snap.getAsJsonObject("friend");
            friendPresent = true;
            friendDist = dblOr(fObj, "distance", Double.NaN);
            boolean sameDim = boolOr(fObj, "same_dimension", true);
            boolean vis = boolOr(fObj, "visible", true);
            hasVisFriend = sameDim && vis;
            friendName = strOr(fObj, "name", "");
            hasFriendAlive = fObj.has("is_alive") && fObj.get("is_alive").isJsonPrimitive();
            friendAlive = hasFriendAlive && boolOr(fObj, "is_alive", true);
            if (hasVisFriend) {
                friendFlying = boolOr(fObj, "flying", false);
                friendFallFlying = boolOr(fObj, "fall_flying", false);
                friendSleeping = boolOr(fObj, "sleeping", false);
                friendVehicle = strOr(fObj, "vehicle_type", "");
            }
        }
        int nearbyPlayersCount = (snap != null && snap.has("nearby_players") && snap.get("nearby_players").isJsonArray())
                ? snap.getAsJsonArray("nearby_players").size()
                : 0;

        int dropStacks = 0;
        int dropItems = 0;
        int hostilesCount = 0;
        if (snap != null && snap.has("nearby_entities") && snap.get("nearby_entities").isJsonObject()) {
            JsonObject ne = snap.getAsJsonObject("nearby_entities");
            if (ne.has("hostiles") && ne.get("hostiles").isJsonArray()) {
                hostilesCount = ne.getAsJsonArray("hostiles").size();
            }
            if (ne.has("dropped_stacks_total") && ne.get("dropped_stacks_total").isJsonPrimitive()) {
                dropStacks = Math.max(0, ne.get("dropped_stacks_total").getAsInt());
                dropItems = Math.max(dropStacks, intOr(ne, "dropped_items_total", dropStacks));
            } else if (ne.has("dropped_items") && ne.get("dropped_items").isJsonArray()) {
                JsonArray arr = ne.getAsJsonArray("dropped_items");
                dropStacks = arr.size();
                dropItems = arr.size();
            }
        }

        Map<String, Long> brokenMap = (telemetry != null && telemetry.blocksBroken() != null)
                ? telemetry.blocksBroken() : Map.of();
        Map<String, Long> placedMap = (telemetry != null && telemetry.blocksPlaced() != null)
                ? telemetry.blocksPlaced() : Map.of();
        long maxSeq = 0L;
        if (telemetry != null && telemetry.recentNotablePlacements() != null) {
            for (BotHardwareBridge.PlacedNotableBlock nb : telemetry.recentNotablePlacements()) {
                if (nb.seq() > maxSeq) maxSeq = nb.seq();
            }
        }

        Set<String> skillsCopy = learnedSkills != null ? new LinkedHashSet<>(learnedSkills) : Set.of();

        return new Baseline(
                System.currentTimeMillis(),
                joined,
                alive,
                awaitingRespawn,
                dimension,
                biome,
                hasSelf,
                x, y, z,
                health,
                food,
                activeBehavior == null ? "" : activeBehavior.trim(),
                activeBranch == null ? "" : activeBranch.trim(),
                goalText == null ? "" : goalText.trim(),
                Map.copyOf(inv),
                Set.copyOf(skillsCopy),
                friendDist,
                brokenMap,
                placedMap,
                maxSeq,
                dropStacks,
                dropItems,
                telemetry != null ? telemetry.totalPathDistance() : 0.0,
                telemetry != null ? telemetry.jumpEvents() : 0L,
                telemetry != null ? telemetry.waterTicks() : 0L,
                telemetry != null ? telemetry.airTicks() : 0L,
                hasIsNight,
                isNight,
                mainHand,
                mainHandDurability,
                inWater,
                feetFluid,
                underWater,
                airSupply,
                blockLight,
                skyLight,
                hostilesCount,
                brainEnabled,
                hasVisFriend,
                friendName,
                friendFlying,
                friendFallFlying,
                friendSleeping,
                friendVehicle,
                hasFriendAlive,
                friendAlive,
                isRaining,
                isThundering,
                onFire,
                inLava,
                sleeping,
                externalContainerOpen,
                activeEffectsSig,
                friendPresent,
                nearbyPlayersCount,
                gameMode,
                flying
        );
    }

    private static String strOr(JsonObject obj, String key, String def) {
        return obj != null && obj.has(key) && obj.get(key).isJsonPrimitive() ? obj.get(key).getAsString() : def;
    }

    private static boolean boolOr(JsonObject obj, String key, boolean def) {
        return obj != null && obj.has(key) && obj.get(key).isJsonPrimitive() ? obj.get(key).getAsBoolean() : def;
    }

    private static double dblOr(JsonObject obj, String key, double def) {
        return obj != null && obj.has(key) && obj.get(key).isJsonPrimitive() && obj.get(key).getAsJsonPrimitive().isNumber()
                ? obj.get(key).getAsDouble() : def;
    }

    private static int intOr(JsonObject obj, String key, int def) {
        return obj != null && obj.has(key) && obj.get(key).isJsonPrimitive() && obj.get(key).getAsJsonPrimitive().isNumber()
                ? obj.get(key).getAsInt() : def;
    }

    private static double round1(double v) {
        return Math.round(v * 10.0) / 10.0;
    }
}
