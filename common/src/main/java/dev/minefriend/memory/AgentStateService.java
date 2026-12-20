package dev.minefriend.memory;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import dev.minefriend.Constants;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * PIANO-lite persistent cognitive memory service storing:
 *  - WM (`memory/wm.json`): Working Memory (persona, active intention, promises, drives, friendState, scratchpad, recalledLtm)
 *  - STM (`memory/stm.json`): Short-Term Memory (rolling 30 session episodes + compressed sessionSummary)
 *  - LTM (`memory/ltm.json`): Long-Term Memory (typed & geo-indexed memories with zero-token spatial+tag Auto-Recall)
 *  - Diary (`memory/diary.md`): Human-readable adventure log
 *
 * Also migrates legacy `memory/memory.json` on first load and exposes full backward-compatible MCP memory operations.
 */
public final class AgentStateService {
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final Gson COMPACT_GSON = new GsonBuilder().create();
    private static final DateTimeFormatter TS_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");
    private static final DateTimeFormatter TIME_SEC_FMT = DateTimeFormatter.ofPattern("HH:mm:ss");
    private static final int MAX_STM_EPISODES = 30;
    private static final int MAX_LTM_ENTRIES = 300;
    private static final int MAX_PROTECTED_SCRATCH_KEYS = 32;
    private static final int MAX_REGULAR_SCRATCH_KEYS = 48;
    private static final int MAX_PROTECTED_SCRATCH_VALUE_CHARS = 8_192;
    private static final int MAX_REGULAR_SCRATCH_VALUE_CHARS = 4_096;
    private static final int MAX_TOTAL_SCRATCH_BYTES = 65_536;
    private static final int MAX_DEBUG_KEYS = 32;
    private static final int MAX_DEBUG_VALUE_CHARS = 1_024;
    private static final int MAX_DIARY_TAIL_LINES = 128;
    private static final int MAX_DIARY_TAIL_BYTES = 32_768;
    private final java.util.concurrent.atomic.AtomicLong wmVersion = new java.util.concurrent.atomic.AtomicLong(1L);
    private static final int MAX_DIARY_BYTES = 262_144;
    private static final int DIARY_KEEP_TAIL_CHARS = 32_768;
    private static final long PLACE_TRIGGER_COOLDOWN_MS = 300_000L;
    private static final int MAX_RELATIONSHIPS_PLAYERS = 16;
    private static final int MAX_RELATIONSHIP_KEYS_PER_PLAYER = 8;
    private static final int MAX_RELATIONSHIP_BYTES_PER_PLAYER = 512;
    private static final int MAX_RELATIONSHIPS_TOTAL_BYTES = 6_144;
    private static final int MAX_BOTTLENECK_RELATIONSHIPS = 4;
    private static final int MAX_BOTTLENECK_RELATIONSHIPS_BYTES = 1_536;
    private static final int MAX_PLAYER_KEY_LEN = 32;

    public record StmConsolidationMetrics(int episodesCount, int unconsolidatedCount, int newSinceLastSuggest, boolean diaryEmpty) {}
    public record StmSlice(JsonArray episodes, long maxAvailableSeq, long maxEmittedSeq, int omittedCount) {}
    public record LtmPlaceHit(String id, String name, String dimension, double x, double y, double z, String note) {}
    public record RecallDataSnapshot(JsonObject wmFiltered, JsonObject stm, JsonArray ltm, List<String> diaryLines) {}

    private volatile String primaryFriendName = "";

    private final Path memoryDir;
    private final Path wmFile;
    private final Path stmFile;
    private final Path ltmFile;
    private final Path diaryMdFile;
    private final Path legacyMemoryFile;

    private JsonObject wm;
    private JsonObject stm;
    private JsonArray ltm;

    private final Map<String, String> debugScratch = new java.util.LinkedHashMap<>(MAX_DEBUG_KEYS, 0.75f, true);
    private final java.util.ArrayDeque<String> diaryTailLines = new java.util.ArrayDeque<>(MAX_DIARY_TAIL_LINES);
    private int diaryTailBytes = 0;
    private volatile long diaryBytesApprox = 0L;
    private int newStmPushesSinceLastSuggest = 0;

    private final Map<String, Long> placeTriggerCooldowns = new HashMap<>();
    private final Set<String> currentlyInsidePlaceIds = new LinkedHashSet<>();
    private long lastSoftWmSaveMs = 0L;
    private boolean wmDirty = false;

    public AgentStateService(Path baseDir) {
        this.memoryDir = baseDir.resolve("memory");
        this.wmFile = memoryDir.resolve("wm.json");
        this.stmFile = memoryDir.resolve("stm.json");
        this.ltmFile = memoryDir.resolve("ltm.json");
        this.diaryMdFile = memoryDir.resolve("diary.md");
        this.legacyMemoryFile = memoryDir.resolve("memory.json");
        loadAll();
    }

    private synchronized void loadAll() {
        try {
            Files.createDirectories(memoryDir);
        } catch (IOException e) {
            Constants.LOG.warn("Failed creating memory directory", e);
        }

        boolean freshWm = !Files.exists(wmFile);
        boolean freshLtm = !Files.exists(ltmFile);

        wm = readJsonObject(wmFile);
        if (wm == null) wm = createDefaultWm();
        ensureWmStructure();

        stm = readJsonObject(stmFile);
        if (stm == null) stm = createDefaultStm();
        ensureStmStructure();

        ltm = readJsonArray(ltmFile);
        if (ltm == null) ltm = new JsonArray();

        // Seamless migration from v1.0-v1.2 `memory/memory.json`
        if ((freshWm || freshLtm) && Files.exists(legacyMemoryFile)) {
            migrateLegacyMemoryJson();
        }

        if (!Files.exists(diaryMdFile)) {
            try {
                Files.writeString(diaryMdFile, "# MineFriend Adventure Diary\n\n", StandardCharsets.UTF_8);
            } catch (IOException ignored) {
            }
        }
        reloadDiaryTailLocked();

        saveWmImmediate();
        saveStm();
        saveLtm();
        flush();
    }

    private void migrateLegacyMemoryJson() {
        JsonObject legacy = readJsonObject(legacyMemoryFile);
        if (legacy == null) return;

        if (legacy.has("companion_persona") && legacy.get("companion_persona").isJsonPrimitive()) {
            wm.addProperty("persona", legacy.get("companion_persona").getAsString());
        }
        if (legacy.has("waypoints") && legacy.get("waypoints").isJsonObject()) {
            for (Map.Entry<String, JsonElement> entry : legacy.getAsJsonObject("waypoints").entrySet()) {
                if (!entry.getValue().isJsonObject()) continue;
                JsonObject wp = entry.getValue().getAsJsonObject();
                String name = entry.getKey();
                String dim = strOr(wp, "dimension", "minecraft:overworld");
                double x = dblOr(wp, "x", 0.0);
                double y = dblOr(wp, "y", 64.0);
                double z = dblOr(wp, "z", 0.0);
                String note = strOr(wp, "note", "Saved location: " + name);
                upsertLtmLocked("place", name, note, List.of("waypoint", name.toLowerCase(Locale.ROOT)), dim, x, y, z, 32.0, 4);
            }
        }
        if (legacy.has("facts_and_goals") && legacy.get("facts_and_goals").isJsonArray()) {
            for (JsonElement el : legacy.getAsJsonArray("facts_and_goals")) {
                if (!el.isJsonPrimitive()) continue;
                String fact = el.getAsString().trim();
                if (!fact.isEmpty()) {
                    upsertLtmLocked("rule_or_promise", "", fact, extractWordsAsTags(fact, 4), "", null, null, null, null, 3);
                }
            }
        }
    }

    private static JsonObject createDefaultWm() {
        JsonObject o = new JsonObject();
        o.addProperty("persona", "");
        return o;
    }

    private void ensureWmStructure() {
        if (!wm.has("persona") || !wm.get("persona").isJsonPrimitive()) {
            wm.addProperty("persona", "");
        }
        if (!wm.has("intention") || !wm.get("intention").isJsonObject()) {
            JsonObject intent = new JsonObject();
            intent.addProperty("id", "idle");
            intent.addProperty("goal", "");
            intent.addProperty("behavior", "behaviors/kernel");
            intent.add("params", new JsonObject());
            intent.addProperty("status", "idle");
            intent.addProperty("statusReason", "");
            intent.addProperty("startedAtMs", System.currentTimeMillis());
            wm.add("intention", intent);
        }
        if (!wm.has("promises") || !wm.get("promises").isJsonArray()) {
            wm.add("promises", new JsonArray());
        }
        if (!wm.has("selfGoals") || !wm.get("selfGoals").isJsonArray()) {
            wm.add("selfGoals", new JsonArray());
        }
        if (!wm.has("drives") || !wm.get("drives").isJsonObject()) {
            wm.add("drives", new JsonObject());
        } else {
            wm.add("drives", sanitizeNumericObject(wm.getAsJsonObject("drives"), 0.0, 1.0, 16, 32, 1024));
        }
        if (wm.has("temperament") && wm.get("temperament").isJsonObject()) {
            wm.add("temperament", sanitizeNumericObject(wm.getAsJsonObject("temperament"), 0.1, 2.0, 12, 32, 512));
        } else if (wm.has("temperament")) {
            wm.remove("temperament");
        }
        if (!wm.has("friendState") || !wm.get("friendState").isJsonObject()) {
            JsonObject fs = new JsonObject();
            fs.addProperty("inferredActivity", "unknown");
            fs.addProperty("summary", "");
            fs.addProperty("updatedAtMs", 0L);
            wm.add("friendState", fs);
        }
        if (!wm.has("scratchpad") || !wm.get("scratchpad").isJsonObject()) {
            wm.add("scratchpad", new JsonObject());
        }
        if (!wm.has("scratchpadExpiry") || !wm.get("scratchpadExpiry").isJsonObject()) {
            wm.add("scratchpadExpiry", new JsonObject());
        }
        migrateAndPruneScratchpadLocked();
        if (!wm.has("recalledLtm") || !wm.get("recalledLtm").isJsonArray()) {
            wm.add("recalledLtm", new JsonArray());
        }
        if (!wm.has("mood") || !wm.get("mood").isJsonObject()) {
            wm.add("mood", new JsonObject());
        } else {
            wm.add("mood", enforceObjectBounds(wm.getAsJsonObject("mood"), 12, 1024));
        }
        if (!wm.has("relationship") || !wm.get("relationship").isJsonObject()) {
            wm.add("relationship", new JsonObject());
        } else {
            wm.add("relationship", enforceObjectBounds(wm.getAsJsonObject("relationship"), 16, 1536));
        }
        if (!wm.has("relationships") || !wm.get("relationships").isJsonObject()) {
            wm.add("relationships", new JsonObject());
        } else {
            wm.add("relationships", enforceRelationshipsBounds(wm.getAsJsonObject("relationships"), primaryFriendName));
        }
    }

    private static JsonObject createDefaultStm() {
        JsonObject o = new JsonObject();
        o.addProperty("sessionSummary", "");
        o.addProperty("unconsolidatedCount", 0);
        o.addProperty("nextSeq", 1L);
        o.add("episodes", new JsonArray());
        return o;
    }

    private void ensureStmStructure() {
        if (!stm.has("sessionSummary") || !stm.get("sessionSummary").isJsonPrimitive()) {
            stm.addProperty("sessionSummary", "");
        }
        if (!stm.has("unconsolidatedCount") || !stm.get("unconsolidatedCount").isJsonPrimitive()) {
            stm.addProperty("unconsolidatedCount", 0);
        }
        if (!stm.has("episodes") || !stm.get("episodes").isJsonArray()) {
            stm.add("episodes", new JsonArray());
        }
        long storedNext = 1L;
        if (stm.has("nextSeq") && stm.get("nextSeq").isJsonPrimitive()) {
            try {
                storedNext = Math.max(1L, stm.get("nextSeq").getAsLong());
            } catch (Exception ignored) {
                storedNext = 1L;
            }
        }
        JsonArray eps = stm.getAsJsonArray("episodes");
        long maxSeq = 0L;
        for (JsonElement el : eps) {
            if (el == null || !el.isJsonObject()) continue;
            JsonObject ep = el.getAsJsonObject();
            long seq = 0L;
            if (ep.has("seq") && ep.get("seq").isJsonPrimitive()) {
                try {
                    seq = ep.get("seq").getAsLong();
                } catch (Exception ignored) {
                    seq = 0L;
                }
            }
            if (seq <= maxSeq) {
                seq = ++maxSeq;
                ep.addProperty("seq", seq);
            } else {
                maxSeq = seq;
            }
        }
        stm.addProperty("nextSeq", Math.max(storedNext, maxSeq + 1L));
    }

    private long allocateNextStmSeqLocked() {
        long next = 1L;
        if (stm.has("nextSeq") && stm.get("nextSeq").isJsonPrimitive()) {
            try {
                next = Math.max(1L, stm.get("nextSeq").getAsLong());
            } catch (Exception ignored) {
                next = 1L;
            }
        }
        stm.addProperty("nextSeq", next + 1L);
        return next;
    }

    private static long readEpisodeSeq(JsonElement el) {
        if (el == null || !el.isJsonObject()) return 0L;
        JsonObject ep = el.getAsJsonObject();
        if (!ep.has("seq") || !ep.get("seq").isJsonPrimitive()) return 0L;
        try {
            return Math.max(0L, ep.get("seq").getAsLong());
        } catch (Exception ignored) {
            return 0L;
        }
    }

    // ==================== WORKING MEMORY (WM) ====================

    public synchronized String getWmJsonString() {
        return COMPACT_GSON.toJson(wm);
    }

    public long getWmVersion() {
        return wmVersion.get();
    }

    public synchronized JsonObject getWmCopy() {
        return wm.deepCopy();
    }

    public synchronized String getActiveGoalText() {
        if (wm == null || !wm.has("intention") || !wm.get("intention").isJsonObject()) {
            return "";
        }
        return strOr(wm.getAsJsonObject("intention"), "goal", "");
    }

    public synchronized void setIntentionFromJson(String jsonStr) {
        if (jsonStr == null || jsonStr.isBlank()) return;
        JsonObject incoming = JsonParser.parseString(jsonStr).getAsJsonObject();
        setIntentionObjectLocked(incoming);
        saveWmImmediate();
    }

    public synchronized void setIntentionFromMcp(
            String id,
            String goalText,
            String behavior,
            JsonObject expectedDelta,
            String promiseText
    ) {
        setIntentionFromMcp(id, goalText, behavior, expectedDelta, promiseText, null);
    }

    public synchronized void setIntentionFromMcp(
            String id,
            String goalText,
            String behavior,
            JsonObject expectedDelta,
            String promiseText,
            JsonObject params
    ) {
        JsonObject incoming = new JsonObject();
        incoming.addProperty("id", (id == null || id.isBlank()) ? "task_" + (System.currentTimeMillis() % 100000L) : id.trim());
        incoming.addProperty("goal", goalText == null ? "" : goalText.trim());
        incoming.addProperty("behavior", behavior == null ? "" : behavior.trim());
        incoming.addProperty("status", (goalText == null || goalText.isBlank()) && (params == null || params.size() == 0) ? "idle" : "active");
        incoming.addProperty("statusReason", "");
        incoming.addProperty("startedAtMs", System.currentTimeMillis());
        if (params != null && params.size() > 0) {
            incoming.add("params", params.deepCopy());
        } else {
            incoming.add("params", new JsonObject());
        }
        if (expectedDelta != null && expectedDelta.size() > 0) {
            incoming.add("expectedDelta", expectedDelta);
        }
        setIntentionObjectLocked(incoming);

        if (promiseText != null && !promiseText.isBlank()) {
            addPromiseLocked(promiseText.trim());
        }
        saveWmImmediate();
        if (goalText != null && !goalText.isBlank()) {
            pushStm("goal", "New intention: " + goalText.trim(), 0, 0, 0);
        }
    }

    public synchronized void patchIntentionParams(
            JsonObject newParams,
            String intentionId,
            String goalText,
            JsonObject expectedDelta,
            String promiseText
    ) {
        JsonObject intent = wm.getAsJsonObject("intention");
        if (intentionId != null && !intentionId.isBlank()) {
            intent.addProperty("id", intentionId.trim());
        }
        if (goalText != null && !goalText.isBlank()) {
            intent.addProperty("goal", goalText.trim());
        }
        if (newParams != null) {
            intent.add("params", newParams.deepCopy());
        }
        if (expectedDelta != null && expectedDelta.size() > 0) {
            intent.add("expectedDelta", expectedDelta.deepCopy());
        } else {
            intent.remove("expectedDelta");
        }
        intent.addProperty("status", "active");
        intent.addProperty("statusReason", "");
        intent.addProperty("startedAtMs", System.currentTimeMillis());
        if (promiseText != null && !promiseText.isBlank()) {
            addPromiseLocked(promiseText.trim());
        }
        saveWmImmediate();
        if (goalText != null && !goalText.isBlank()) {
            pushStm("goal", "Goal updated: " + goalText.trim(), 0, 0, 0);
        }
    }

    private void setIntentionObjectLocked(JsonObject incoming) {
        if (!incoming.has("startedAtMs")) {
            incoming.addProperty("startedAtMs", System.currentTimeMillis());
        }
        if (!incoming.has("status")) {
            incoming.addProperty("status", "active");
        }
        if (!incoming.has("statusReason")) {
            incoming.addProperty("statusReason", "");
        }
        if (!incoming.has("params")) {
            incoming.add("params", new JsonObject());
        }
        wm.add("intention", incoming);
    }

    private void addPromiseLocked(String promise) {
        JsonArray promises = wm.getAsJsonArray("promises");
        for (JsonElement el : promises) {
            if (el.isJsonPrimitive() && el.getAsString().equalsIgnoreCase(promise)) {
                return;
            }
        }
        promises.add(promise);
        while (promises.size() > 6) {
            promises.remove(0);
        }
    }

    public synchronized void patchIntentionStatus(String status, String reason) {
        JsonObject intent = wm.getAsJsonObject("intention");
        String prev = strOr(intent, "status", "idle");
        if (status != null && !status.isBlank()) {
            intent.addProperty("status", status.trim());
        }
        if (reason != null) {
            intent.addProperty("statusReason", reason);
        }
        intent.addProperty("updatedAtMs", System.currentTimeMillis());
        if (!prev.equals(strOr(intent, "status", "idle"))) {
            saveWmImmediate();
        } else {
            saveWmThrottled();
        }
    }

    public synchronized void syncQueueHeadIntention(String taskId, String labelOrGoal, String behaviorModule, String paramsJson) {
        JsonObject intent = wm.getAsJsonObject("intention");
        if (intent == null) {
            intent = new JsonObject();
            wm.add("intention", intent);
        }
        String cleanId = (taskId != null && !taskId.isBlank()) ? taskId.trim() : "task_queue_head";
        String cleanBeh = (behaviorModule != null) ? behaviorModule.trim() : "";
        String cleanGoal = (labelOrGoal != null && !labelOrGoal.isBlank()) ? labelOrGoal.trim() : cleanBeh;
        intent.addProperty("id", cleanId);
        intent.addProperty("goal", cleanGoal);
        intent.addProperty("behavior", cleanBeh);
        intent.addProperty("status", "active");
        intent.addProperty("statusReason", "");
        intent.addProperty("startedAtMs", System.currentTimeMillis());
        try {
            JsonElement parsedParams = (paramsJson != null && !paramsJson.isBlank())
                    ? JsonParser.parseString(paramsJson) : new JsonObject();
            intent.add("params", parsedParams.isJsonObject() ? parsedParams.getAsJsonObject() : new JsonObject());
        } catch (Exception ignored) {
            intent.add("params", new JsonObject());
        }
        intent.remove("expectedDelta");
        saveWmThrottled();
    }

    public synchronized void patchDrivesFromJson(String jsonStr) {
        patchDrivesFromJson(jsonStr, false);
    }

    public synchronized JsonObject patchDrivesFromJson(String jsonStr, boolean immediate) {
        JsonObject drives = wm.has("drives") && wm.get("drives").isJsonObject()
                ? wm.getAsJsonObject("drives").deepCopy()
                : new JsonObject();
        if (jsonStr != null && !jsonStr.isBlank()) {
            if (jsonStr.length() > 4096) {
                throw new IllegalArgumentException("drives patch exceeds 4096 chars.");
            }
            JsonElement parsed;
            try {
                parsed = JsonParser.parseString(jsonStr);
            } catch (Exception e) {
                throw new IllegalArgumentException("Invalid JSON for drives patch.");
            }
            if (parsed == null || !parsed.isJsonObject()) {
                throw new IllegalArgumentException("drives patch must be a JSON object.");
            }
            JsonObject patchObj = parsed.getAsJsonObject();
            if (patchObj.size() > 64) {
                throw new IllegalArgumentException("drives patch has too many keys (max 64).");
            }
            if (applyBoundedNumericPatch(drives, patchObj, 0.0, 1.0, 16, 32, 1024)) {
                wm.add("drives", drives);
                if (immediate) {
                    saveWmImmediate();
                } else {
                    saveWmThrottled();
                }
            }
        }
        return drives.deepCopy();
    }

    public synchronized JsonObject patchTemperamentFromJson(String jsonStr, boolean immediate) {
        if (jsonStr == null || jsonStr.isBlank()) {
            throw new IllegalArgumentException("Provide a JSON object for temperament patch.");
        }
        if (jsonStr.length() > 4096) {
            throw new IllegalArgumentException("temperament patch exceeds 4096 chars.");
        }
        JsonElement parsed;
        try {
            parsed = JsonParser.parseString(jsonStr);
        } catch (Exception e) {
            throw new IllegalArgumentException("Invalid JSON for temperament patch.");
        }
        if (parsed == null || !parsed.isJsonObject()) {
            throw new IllegalArgumentException("temperament patch must be a JSON object.");
        }
        JsonObject patchObj = parsed.getAsJsonObject();
        if (patchObj.size() > 48) {
            throw new IllegalArgumentException("temperament patch has too many keys (max 48).");
        }
        JsonObject temp = wm.has("temperament") && wm.get("temperament").isJsonObject()
                ? wm.getAsJsonObject("temperament").deepCopy()
                : new JsonObject();
        if (applyBoundedNumericPatch(temp, patchObj, 0.1, 2.0, 12, 32, 512)) {
            if (temp.size() == 0) {
                wm.remove("temperament");
            } else {
                wm.add("temperament", temp);
            }
            if (immediate) {
                saveWmImmediate();
            } else {
                saveWmThrottled();
            }
        }
        return temp.deepCopy();
    }

    public synchronized JsonObject getTemperamentCopy() {
        return (wm.has("temperament") && wm.get("temperament").isJsonObject())
                ? wm.getAsJsonObject("temperament").deepCopy()
                : new JsonObject();
    }

    private static JsonObject sanitizeNumericObject(JsonObject src, double minVal, double maxVal, int maxKeys, int maxKeyLen, int maxUtf8Bytes) {
        JsonObject out = new JsonObject();
        if (src == null) return out;
        applyBoundedNumericPatch(out, src, minVal, maxVal, maxKeys, maxKeyLen, maxUtf8Bytes);
        return out;
    }

    private static boolean applyBoundedNumericPatch(
            JsonObject target,
            JsonObject patch,
            double minVal,
            double maxVal,
            int maxKeys,
            int maxKeyLen,
            int maxUtf8Bytes
    ) {
        boolean changed = false;
        int processed = 0;
        for (Map.Entry<String, JsonElement> entry : patch.entrySet()) {
            if (++processed > maxKeys * 4) break;
            String rawKey = entry.getKey() == null ? "" : entry.getKey().trim();
            if (rawKey.isEmpty()) continue;
            String key = rawKey.length() > maxKeyLen ? rawKey.substring(0, maxKeyLen) : rawKey;
            JsonElement el = entry.getValue();
            if (el == null || el.isJsonNull()) {
                if (target.remove(key) != null) changed = true;
                continue;
            }
            if (!el.isJsonPrimitive() || !el.getAsJsonPrimitive().isNumber()) {
                continue;
            }
            double raw;
            try {
                raw = el.getAsDouble();
            } catch (Exception ignored) {
                continue;
            }
            if (!Double.isFinite(raw)) {
                continue;
            }
            double clamped = Math.max(minVal, Math.min(maxVal, raw));
            double rounded = Math.round(clamped * 1000.0) / 1000.0;
            JsonElement prev = target.get(key);
            if (prev == null || !prev.isJsonPrimitive() || !prev.getAsJsonPrimitive().isNumber()
                    || Double.compare(prev.getAsDouble(), rounded) != 0) {
                target.addProperty(key, rounded);
                changed = true;
            }
        }
        while (target.size() > maxKeys) {
            String oldestKey = target.keySet().iterator().next();
            target.remove(oldestKey);
            changed = true;
        }
        while (target.size() > 0 && COMPACT_GSON.toJson(target).getBytes(StandardCharsets.UTF_8).length > maxUtf8Bytes) {
            String oldestKey = target.keySet().iterator().next();
            target.remove(oldestKey);
            changed = true;
        }
        return changed;
    }

    public synchronized void setFriendStateFromJson(String jsonStr) {
        if (jsonStr == null || jsonStr.isBlank()) return;
        JsonObject incoming = JsonParser.parseString(jsonStr).getAsJsonObject();
        incoming.addProperty("updatedAtMs", System.currentTimeMillis());
        wm.add("friendState", incoming);
        saveWmThrottled();
    }

    public Path getBaseDir() {
        return memoryDir.getParent();
    }

    public synchronized void setPrimaryFriendName(String name) {
        String next = normalizePlayerKey(name);
        String prev = this.primaryFriendName;
        if (!prev.isEmpty() && !next.isEmpty() && !prev.equalsIgnoreCase(next)) {
            JsonObject rels = (wm.has("relationships") && wm.get("relationships").isJsonObject())
                    ? wm.getAsJsonObject("relationships").deepCopy()
                    : new JsonObject();
            JsonObject prevLegacy = (wm.has("relationship") && wm.get("relationship").isJsonObject())
                    ? wm.getAsJsonObject("relationship").deepCopy()
                    : new JsonObject();
            if (prevLegacy.size() > 0) {
                String oldKey = findExistingKeyIgnoreCase(rels, prev);
                String saveKey = oldKey != null ? oldKey : prev;
                JsonObject existingOld = (oldKey != null && rels.get(oldKey).isJsonObject())
                        ? rels.getAsJsonObject(oldKey).deepCopy()
                        : new JsonObject();
                for (Map.Entry<String, JsonElement> e : prevLegacy.entrySet()) {
                    if (!existingOld.has(e.getKey())) {
                        existingOld.add(e.getKey(), e.getValue().deepCopy());
                    }
                }
                if (oldKey != null) rels.remove(oldKey);
                rels.add(saveKey, enforceObjectBounds(existingOld, MAX_RELATIONSHIP_KEYS_PER_PLAYER, MAX_RELATIONSHIP_BYTES_PER_PLAYER));
                wm.add("relationships", enforceRelationshipsBounds(rels, next));
            }
            String newKey = findExistingKeyIgnoreCase(wm.getAsJsonObject("relationships"), next);
            if (newKey != null && wm.getAsJsonObject("relationships").get(newKey).isJsonObject()) {
                wm.add("relationship", enforceObjectBounds(
                        wm.getAsJsonObject("relationships").getAsJsonObject(newKey).deepCopy(), 16, 1536));
            } else {
                wm.add("relationship", new JsonObject());
            }
            saveWmThrottled();
        }
        this.primaryFriendName = next;
    }

    public String getPrimaryFriendName() {
        return primaryFriendName;
    }

    public synchronized JsonObject patchMoodFromJson(String jsonStr, boolean immediate) {
        return patchBoundedSection("mood", jsonStr, 12, 1024, immediate);
    }

    public synchronized JsonObject patchRelationshipFromJson(String jsonStr, boolean immediate) {
        return patchRelationshipFromJson(jsonStr, null, immediate);
    }

    public synchronized JsonObject patchRelationshipFromJson(String jsonStr, String playerOrNull, boolean immediate) {
        String targetPlayer = normalizePlayerKey(playerOrNull);
        String primary = this.primaryFriendName;

        if (targetPlayer.isEmpty()) {
            JsonObject updated = patchBoundedSection("relationship", jsonStr, 16, 1536, false);
            if (!primary.isEmpty() && jsonStr != null && !jsonStr.isBlank()) {
                patchNamedRelationshipLocked(primary, jsonStr, primary);
            }
            if (immediate) {
                saveWmImmediate();
            } else {
                saveWmThrottled();
            }
            return updated;
        }

        JsonObject updatedPlayer = patchNamedRelationshipLocked(targetPlayer, jsonStr, primary);
        if (!primary.isEmpty() && targetPlayer.equalsIgnoreCase(primary) && jsonStr != null && !jsonStr.isBlank()) {
            patchBoundedSection("relationship", jsonStr, 16, 1536, false);
        }
        if (immediate) {
            saveWmImmediate();
        } else {
            saveWmThrottled();
        }
        return updatedPlayer;
    }

    private static String normalizePlayerKey(String raw) {
        if (raw == null) return "";
        String s = raw.trim();
        if (s.length() > MAX_PLAYER_KEY_LEN) {
            s = s.substring(0, MAX_PLAYER_KEY_LEN);
        }
        return s;
    }

    private static String findExistingKeyIgnoreCase(JsonObject obj, String target) {
        if (obj == null || target == null || target.isEmpty()) return null;
        if (obj.has(target)) return target;
        for (String k : obj.keySet()) {
            if (k != null && k.equalsIgnoreCase(target)) {
                return k;
            }
        }
        return null;
    }

    private JsonObject patchNamedRelationshipLocked(String rawPlayer, String jsonStr, String primary) {
        JsonObject rels = (wm.has("relationships") && wm.get("relationships").isJsonObject())
                ? wm.getAsJsonObject("relationships").deepCopy()
                : new JsonObject();
        String existingKey = findExistingKeyIgnoreCase(rels, rawPlayer);
        String canonicalKey = existingKey != null ? existingKey : rawPlayer;
        JsonObject cur = (existingKey != null && rels.get(existingKey).isJsonObject())
                ? rels.getAsJsonObject(existingKey).deepCopy()
                : new JsonObject();

        if (jsonStr == null || jsonStr.isBlank()) {
            return cur;
        }
        if (jsonStr.length() > 4096) {
            throw new IllegalArgumentException("relationship patch exceeds 4096 character limit.");
        }
        JsonElement parsed = JsonParser.parseString(jsonStr);
        if (parsed == null || !parsed.isJsonObject()) {
            throw new IllegalArgumentException("relationship patch must be a JSON object.");
        }
        JsonObject patch = parsed.getAsJsonObject();
        for (Map.Entry<String, JsonElement> e : patch.entrySet()) {
            String key = e.getKey() == null ? "" : e.getKey().trim();
            if (key.isEmpty()) continue;
            if (key.length() > 48) key = key.substring(0, 48);
            JsonElement val = e.getValue();
            if (val == null || val.isJsonNull()) {
                cur.remove(key);
            } else {
                JsonElement cleanVal = sanitizeBoundedElement(val, 1);
                if (cleanVal != null) {
                    cur.remove(key);
                    cur.add(key, cleanVal);
                }
            }
        }
        JsonObject bounded = enforceObjectBounds(cur, MAX_RELATIONSHIP_KEYS_PER_PLAYER, MAX_RELATIONSHIP_BYTES_PER_PLAYER);
        if (existingKey != null) {
            rels.remove(existingKey);
        }
        if (bounded.size() > 0) {
            rels.add(canonicalKey, bounded);
        }
        wm.add("relationships", enforceRelationshipsBounds(rels, primary));
        return bounded.deepCopy();
    }

    private static JsonObject enforceRelationshipsBounds(JsonObject src, String primary) {
        JsonObject out = new JsonObject();
        if (src == null) return out;
        for (Map.Entry<String, JsonElement> e : src.entrySet()) {
            if (e.getValue() == null || !e.getValue().isJsonObject()) continue;
            String k = normalizePlayerKey(e.getKey());
            if (k.isEmpty()) continue;
            JsonObject cleaned = enforceObjectBounds(
                    e.getValue().getAsJsonObject(),
                    MAX_RELATIONSHIP_KEYS_PER_PLAYER,
                    MAX_RELATIONSHIP_BYTES_PER_PLAYER);
            if (cleaned.size() > 0) {
                String existing = findExistingKeyIgnoreCase(out, k);
                if (existing != null) out.remove(existing);
                out.add(existing != null ? existing : k, cleaned);
            }
        }
        while (out.size() > MAX_RELATIONSHIPS_PLAYERS) {
            String evict = pickOldestNonPinnedKey(out, primary);
            if (evict == null) break;
            out.remove(evict);
        }
        while (out.size() > 0 && COMPACT_GSON.toJson(out).getBytes(StandardCharsets.UTF_8).length > MAX_RELATIONSHIPS_TOTAL_BYTES) {
            String evict = pickOldestNonPinnedKey(out, primary);
            if (evict == null) break;
            out.remove(evict);
        }
        return out;
    }

    private static String pickOldestNonPinnedKey(JsonObject obj, String pinned) {
        String firstKey = null;
        for (String k : obj.keySet()) {
            if (firstKey == null) firstKey = k;
            if (pinned == null || pinned.isEmpty() || !k.equalsIgnoreCase(pinned)) {
                return k;
            }
        }
        return firstKey;
    }

    public synchronized void demoteActiveSelfGoalsOnStartup() {
        if (!wm.has("selfGoals") || !wm.get("selfGoals").isJsonArray()) return;
        boolean changed = false;
        for (JsonElement el : wm.getAsJsonArray("selfGoals")) {
            if (el != null && el.isJsonObject()) {
                JsonObject obj = el.getAsJsonObject();
                if ("active".equalsIgnoreCase(strOr(obj, "status", ""))) {
                    obj.addProperty("status", "queued");
                    changed = true;
                }
            }
        }
        if (changed) {
            saveWmImmediate();
        }
    }

    private JsonObject patchBoundedSection(String section, String jsonStr, int maxKeys, int maxUtf8Bytes, boolean immediate) {
        if (jsonStr == null || jsonStr.isBlank()) {
            JsonObject cur = wm.has(section) && wm.get(section).isJsonObject()
                    ? wm.getAsJsonObject(section) : new JsonObject();
            return cur.deepCopy();
        }
        if (jsonStr.length() > 4096) {
            throw new IllegalArgumentException(section + " patch exceeds 4096 character limit.");
        }
        JsonElement parsed = JsonParser.parseString(jsonStr);
        if (parsed == null || !parsed.isJsonObject()) {
            throw new IllegalArgumentException(section + " patch must be a JSON object.");
        }
        JsonObject patch = parsed.getAsJsonObject();
        JsonObject cur = wm.has(section) && wm.get(section).isJsonObject()
                ? wm.getAsJsonObject(section).deepCopy()
                : new JsonObject();
        for (Map.Entry<String, JsonElement> e : patch.entrySet()) {
            String key = e.getKey() == null ? "" : e.getKey().trim();
            if (key.isEmpty()) continue;
            if (key.length() > 48) key = key.substring(0, 48);
            JsonElement val = e.getValue();
            if (val == null || val.isJsonNull()) {
                cur.remove(key);
            } else {
                JsonElement cleanVal = sanitizeBoundedElement(val, 1);
                if (cleanVal != null) {
                    cur.remove(key);
                    cur.add(key, cleanVal);
                }
            }
        }
        JsonObject bounded = enforceObjectBounds(cur, maxKeys, maxUtf8Bytes);
        wm.add(section, bounded);
        if (immediate) {
            saveWmImmediate();
        } else {
            saveWmThrottled();
        }
        return bounded.deepCopy();
    }

    private static JsonElement sanitizeBoundedElement(JsonElement el, int depth) {
        if (el == null || el.isJsonNull()) return null;
        if (el.isJsonPrimitive()) {
            var p = el.getAsJsonPrimitive();
            if (p.isBoolean()) return p.deepCopy();
            if (p.isNumber()) {
                double d = p.getAsDouble();
                return Double.isFinite(d) ? p.deepCopy() : null;
            }
            String s = p.getAsString();
            int maxLen = depth <= 1 ? 160 : 80;
            return new JsonPrimitive(s.length() > maxLen ? s.substring(0, maxLen) : s);
        }
        if (depth >= 2) {
            String s = COMPACT_GSON.toJson(el);
            return new JsonPrimitive(s.length() > 80 ? s.substring(0, 80) : s);
        }
        if (el.isJsonArray()) {
            JsonArray arr = new JsonArray();
            for (JsonElement item : el.getAsJsonArray()) {
                if (arr.size() >= 8) break;
                JsonElement clean = sanitizeBoundedElement(item, depth + 1);
                if (clean != null) arr.add(clean);
            }
            return arr;
        }
        if (el.isJsonObject()) {
            JsonObject obj = new JsonObject();
            for (Map.Entry<String, JsonElement> e : el.getAsJsonObject().entrySet()) {
                if (obj.size() >= 8) break;
                String k = e.getKey() == null ? "" : e.getKey().trim();
                if (k.isEmpty()) continue;
                if (k.length() > 32) k = k.substring(0, 32);
                JsonElement clean = sanitizeBoundedElement(e.getValue(), depth + 1);
                if (clean != null) obj.add(k, clean);
            }
            return obj;
        }
        return null;
    }

    private static JsonObject enforceObjectBounds(JsonObject src, int maxKeys, int maxUtf8Bytes) {
        JsonObject out = new JsonObject();
        if (src == null) return out;
        for (Map.Entry<String, JsonElement> e : src.entrySet()) {
            String k = e.getKey() == null ? "" : e.getKey().trim();
            if (k.isEmpty()) continue;
            if (k.length() > 48) k = k.substring(0, 48);
            JsonElement clean = sanitizeBoundedElement(e.getValue(), 1);
            if (clean != null) {
                out.remove(k);
                out.add(k, clean);
            }
        }
        while (out.size() > maxKeys) {
            String oldestKey = out.keySet().iterator().next();
            out.remove(oldestKey);
        }
        while (out.size() > 0 && COMPACT_GSON.toJson(out).getBytes(StandardCharsets.UTF_8).length > maxUtf8Bytes) {
            String oldestKey = out.keySet().iterator().next();
            out.remove(oldestKey);
        }
        return out;
    }

    public static boolean isDebugScratchKey(String key) {
        if (key == null || key.isEmpty()) return false;
        return key.endsWith("_dbg") || key.startsWith("dbg_");
    }

    public static boolean isProtectedScratchKey(String key) {
        if (key == null || key.isEmpty()) return false;
        return key.startsWith("sys:")
                || key.startsWith("pack:")
                || "cognition_hooks".equals(key)
                || key.startsWith("lm_");
    }

    private void migrateAndPruneScratchpadLocked() {
        JsonObject sp = wm.getAsJsonObject("scratchpad");
        JsonObject exp = wm.getAsJsonObject("scratchpadExpiry");
        long now = System.currentTimeMillis();
        List<String> toMigrate = new ArrayList<>();
        List<String> toExpire = new ArrayList<>();
        for (String k : sp.keySet()) {
            if (isDebugScratchKey(k)) {
                toMigrate.add(k);
            } else if (exp.has(k) && exp.get(k).isJsonPrimitive() && exp.get(k).getAsLong() <= now) {
                toExpire.add(k);
            }
        }
        for (String k : toMigrate) {
            JsonElement v = sp.remove(k);
            exp.remove(k);
            if (v != null && !v.isJsonNull()) {
                setDebugValueLocked(k, COMPACT_GSON.toJson(v));
            }
        }
        for (String k : toExpire) {
            sp.remove(k);
            exp.remove(k);
        }
        List<String> orphanExp = new ArrayList<>();
        for (String k : exp.keySet()) {
            if (!sp.has(k)) orphanExp.add(k);
        }
        for (String k : orphanExp) exp.remove(k);
    }

    private int purgeExpiredScratchLocked(long now) {
        JsonObject sp = wm.getAsJsonObject("scratchpad");
        JsonObject exp = wm.getAsJsonObject("scratchpadExpiry");
        if (exp == null || exp.size() == 0) return 0;
        List<String> expired = new ArrayList<>();
        for (Map.Entry<String, JsonElement> e : exp.entrySet()) {
            if (e.getValue() == null || !e.getValue().isJsonPrimitive() || e.getValue().getAsLong() <= now) {
                expired.add(e.getKey());
            }
        }
        for (String k : expired) {
            exp.remove(k);
            sp.remove(k);
        }
        return expired.size();
    }

    private void setDebugValueLocked(String key, String jsonVal) {
        if (key == null || key.isBlank()) return;
        if (jsonVal == null || jsonVal.isBlank() || "undefined".equals(jsonVal) || "null".equals(jsonVal)) {
            debugScratch.remove(key);
            return;
        }
        String bounded = jsonVal.length() > MAX_DEBUG_VALUE_CHARS
                ? jsonVal.substring(0, MAX_DEBUG_VALUE_CHARS)
                : jsonVal;
        debugScratch.put(key, bounded);
        while (debugScratch.size() > MAX_DEBUG_KEYS) {
            String eldest = debugScratch.keySet().iterator().next();
            debugScratch.remove(eldest);
        }
    }

    public synchronized void setDebugValue(String key, String jsonVal) {
        setDebugValueLocked(key, jsonVal);
    }

    public synchronized String getDebugValue(String key) {
        if (key == null || key.isBlank()) return "null";
        String val = debugScratch.get(key);
        return val != null ? val : "null";
    }

    public synchronized void clearDebug() {
        debugScratch.clear();
    }

    public synchronized String dumpDebugJson() {
        JsonObject out = new JsonObject();
        for (Map.Entry<String, String> e : debugScratch.entrySet()) {
            try {
                out.add(e.getKey(), JsonParser.parseString(e.getValue()));
            } catch (Exception ignored) {
                out.addProperty(e.getKey(), e.getValue());
            }
        }
        return COMPACT_GSON.toJson(out);
    }

    public synchronized String getScratchValue(String key) {
        if (key == null || key.isBlank()) return "null";
        if (isDebugScratchKey(key)) {
            return getDebugValue(key);
        }
        JsonObject sp = wm.getAsJsonObject("scratchpad");
        JsonObject exp = wm.getAsJsonObject("scratchpadExpiry");
        if (exp != null && exp.has(key) && exp.get(key).isJsonPrimitive()) {
            if (exp.get(key).getAsLong() <= System.currentTimeMillis()) {
                exp.remove(key);
                sp.remove(key);
                saveWmThrottled();
                return "null";
            }
        }
        if (!sp.has(key)) return "null";
        return COMPACT_GSON.toJson(sp.get(key));
    }

    public synchronized void setScratchValue(String key, String jsonVal) {
        setScratchValue(key, jsonVal, 0);
    }

    public synchronized void setScratchValue(String key, String jsonVal, int ttlSec) {
        if (key == null || key.isBlank()) return;
        if (isDebugScratchKey(key)) {
            setDebugValueLocked(key, jsonVal);
            return;
        }
        long now = System.currentTimeMillis();
        JsonObject sp = wm.getAsJsonObject("scratchpad");
        JsonObject exp = wm.getAsJsonObject("scratchpadExpiry");
        purgeExpiredScratchLocked(now);
        if (jsonVal == null || jsonVal.isBlank() || "undefined".equals(jsonVal) || "null".equals(jsonVal)) {
            sp.remove(key);
            if (exp != null) exp.remove(key);
        } else {
            boolean isProt = isProtectedScratchKey(key);
            int maxChars = isProt ? MAX_PROTECTED_SCRATCH_VALUE_CHARS : MAX_REGULAR_SCRATCH_VALUE_CHARS;
            if (!sp.has(key)) {
                evictScratchIfNeededLocked(sp, exp, isProt);
            }
            String bounded = jsonVal.length() > maxChars ? jsonVal.substring(0, maxChars) : jsonVal;
            try {
                JsonElement parsed = JsonParser.parseString(bounded);
                String encoded = COMPACT_GSON.toJson(parsed);
                if (encoded.length() > maxChars) {
                    sp.addProperty(key, encoded.substring(0, maxChars));
                } else {
                    sp.add(key, parsed);
                }
            } catch (Exception e) {
                sp.addProperty(key, bounded);
            }
            if (!isProt) {
                enforceRegularScratchByteBudgetLocked(sp, exp, key);
            }
            if (exp != null) {
                if (ttlSec > 0) {
                    long clampedSec = Math.min(86_400L, ttlSec);
                    exp.addProperty(key, now + clampedSec * 1000L);
                } else {
                    exp.remove(key);
                }
            }
        }
        saveWmThrottled();
    }

    private void evictScratchIfNeededLocked(JsonObject sp, JsonObject exp, boolean incomingProtected) {
        int protCount = 0;
        int regCount = 0;
        String oldestProt = null;
        String oldestReg = null;
        for (String k : sp.keySet()) {
            if (isProtectedScratchKey(k)) {
                protCount++;
                if (oldestProt == null) oldestProt = k;
            } else {
                regCount++;
                if (oldestReg == null) oldestReg = k;
            }
        }
        if (incomingProtected) {
            if (protCount >= MAX_PROTECTED_SCRATCH_KEYS && oldestProt != null) {
                // Never evict core pinned keys (cognition_hooks, sys:*).
                String evictProt = null;
                for (String k : sp.keySet()) {
                    if (isProtectedScratchKey(k) && !"cognition_hooks".equals(k) && !k.startsWith("sys:")) {
                        evictProt = k;
                        break;
                    }
                }
                if (evictProt != null) {
                    sp.remove(evictProt);
                    if (exp != null) exp.remove(evictProt);
                }
            }
        } else {
            if (regCount >= MAX_REGULAR_SCRATCH_KEYS && oldestReg != null) {
                sp.remove(oldestReg);
                if (exp != null) exp.remove(oldestReg);
            }
        }
    }

    private void enforceRegularScratchByteBudgetLocked(JsonObject sp, JsonObject exp, String keepKey) {
        // Measure regular keys ONLY (once per key, O(N)) so protected pack keys cannot starve regular keys.
        int totalRegularBytes = 0;
        List<String> regKeys = new ArrayList<>();
        List<Integer> regSizes = new ArrayList<>();
        for (String k : sp.keySet()) {
            if (isProtectedScratchKey(k)) continue;
            int sz = k.length() + 4 + COMPACT_GSON.toJson(sp.get(k)).getBytes(StandardCharsets.UTF_8).length;
            regKeys.add(k);
            regSizes.add(sz);
            totalRegularBytes += sz;
        }
        for (int i = 0; i < regKeys.size() && totalRegularBytes > MAX_TOTAL_SCRATCH_BYTES; i++) {
            String k = regKeys.get(i);
            if (k.equals(keepKey)) continue;
            sp.remove(k);
            if (exp != null) exp.remove(k);
            totalRegularBytes -= regSizes.get(i);
        }
    }

    // ==================== SHORT-TERM MEMORY (STM) ====================

    public synchronized void pushStm(String kind, String text, double x, double y, double z) {
        if (text == null || text.isBlank()) return;
        String cleanText = text.trim();
        String cleanKind = (kind == null || kind.isBlank()) ? "note" : kind.trim();
        String nowStr = LocalDateTime.now().format(TIME_SEC_FMT);

        JsonArray eps = stm.getAsJsonArray("episodes");
        if (!eps.isEmpty() && eps.get(eps.size() - 1).isJsonObject()) {
            JsonObject last = eps.get(eps.size() - 1).getAsJsonObject();
            if (cleanKind.equals(strOr(last, "kind", "")) && cleanText.equals(strOr(last, "text", ""))) {
                last.addProperty("ts", nowStr);
                last.addProperty("repeat", (last.has("repeat") ? last.get("repeat").getAsInt() : 1) + 1);
                last.addProperty("seq", allocateNextStmSeqLocked());
                saveStm();
                return;
            }
        }

        JsonObject ep = new JsonObject();
        ep.addProperty("seq", allocateNextStmSeqLocked());
        ep.addProperty("ts", nowStr);
        ep.addProperty("kind", cleanKind);
        ep.addProperty("text", cleanText);
        if (x != 0 || y != 0 || z != 0) {
            ep.addProperty("x", Math.round(x));
            ep.addProperty("y", Math.round(y));
            ep.addProperty("z", Math.round(z));
        }
        eps.add(ep);
        while (eps.size() > MAX_STM_EPISODES) {
            eps.remove(0);
        }
        int uncon = intOr(stm, "unconsolidatedCount", 0) + 1;
        stm.addProperty("unconsolidatedCount", uncon);
        newStmPushesSinceLastSuggest++;
        saveStm();
    }

    public synchronized JsonObject summarizeOlderStm(String summaryText, int keepRecentCount) {
        if (summaryText != null && !summaryText.isBlank()) {
            stm.addProperty("sessionSummary", summaryText.trim());
        }
        int keep = Math.max(0, Math.min(MAX_STM_EPISODES, keepRecentCount));
        JsonArray eps = stm.getAsJsonArray("episodes");
        while (eps.size() > keep) {
            eps.remove(0);
        }
        stm.addProperty("unconsolidatedCount", 0);
        newStmPushesSinceLastSuggest = 0;
        saveStm();
        JsonObject res = compactMutationResponse("summarize_stm");
        res.addProperty("episodes_remaining", eps.size());
        return res;
    }

    public synchronized StmConsolidationMetrics getStmConsolidationMetrics() {
        JsonArray eps = stm.getAsJsonArray("episodes");
        int uncon = intOr(stm, "unconsolidatedCount", 0);
        boolean diaryEmpty = diaryTailLines.isEmpty();
        return new StmConsolidationMetrics(eps != null ? eps.size() : 0, uncon, newStmPushesSinceLastSuggest, diaryEmpty);
    }

    public synchronized long getLatestStmSeq() {
        JsonArray eps = stm.getAsJsonArray("episodes");
        long maxSeq = 0L;
        if (eps != null) {
            for (JsonElement el : eps) {
                long s = readEpisodeSeq(el);
                if (s > maxSeq) maxSeq = s;
            }
        }
        return maxSeq;
    }

    public synchronized StmSlice sliceRecentStm(int maxCount, long sinceSeq) {
        JsonArray eps = stm.getAsJsonArray("episodes");
        int n = Math.max(1, Math.min(20, maxCount));
        long maxAvailableSeq = 0L;
        if (eps == null || eps.isEmpty()) {
            return new StmSlice(new JsonArray(), 0L, 0L, 0);
        }
        for (JsonElement el : eps) {
            long s = readEpisodeSeq(el);
            if (s > maxAvailableSeq) maxAvailableSeq = s;
        }
        JsonArray emitted = new JsonArray();
        int omitted = 0;
        if (sinceSeq < 0L || maxAvailableSeq < sinceSeq) {
            int start = Math.max(0, eps.size() - n);
            for (int i = start; i < eps.size(); i++) {
                emitted.add(eps.get(i).deepCopy());
            }
        } else {
            List<JsonElement> unseen = new ArrayList<>();
            for (JsonElement el : eps) {
                if (readEpisodeSeq(el) > sinceSeq) {
                    unseen.add(el);
                }
            }
            if (unseen.size() > n) {
                omitted = unseen.size() - n;
            }
            int start = Math.max(0, unseen.size() - n);
            for (int i = start; i < unseen.size(); i++) {
                emitted.add(unseen.get(i).deepCopy());
            }
        }
        long maxEmitted = maxAvailableSeq;
        if (!emitted.isEmpty()) {
            long lastSeq = readEpisodeSeq(emitted.get(emitted.size() - 1));
            if (lastSeq > 0L) maxEmitted = lastSeq;
        }
        return new StmSlice(emitted, maxAvailableSeq, maxEmitted, omitted);
    }

    public synchronized void markConsolidationSuggested() {
        newStmPushesSinceLastSuggest = 0;
    }

    // ==================== LONG-TERM MEMORY (LTM) & AUTO-RECALL ====================

    public synchronized JsonObject storeLtm(
            String type,
            String name,
            String text,
            List<String> tags,
            String dimension,
            Double x,
            Double y,
            Double z,
            Double radius,
            Integer importance
    ) {
        upsertLtmLocked(type, name, text, tags, dimension, x, y, z, radius, importance);
        saveLtm();
        JsonObject res = compactMutationResponse("store_ltm");
        res.addProperty("type", type != null ? type : "adventure_memory");
        if (name != null && !name.isBlank()) {
            res.addProperty("name", name.trim());
        }
        res.addProperty("ltm_count", ltm.size());
        return res;
    }

    private void upsertLtmLocked(
            String type,
            String name,
            String text,
            List<String> tags,
            String dimension,
            Double x,
            Double y,
            Double z,
            Double radius,
            Integer importance
    ) {
        String cleanType = (type == null || type.isBlank()) ? "adventure_memory" : type.trim();
        String cleanName = name == null ? "" : name.trim();
        String cleanText = text == null ? "" : text.trim();
        int imp = importance == null ? 3 : Math.max(1, Math.min(5, importance));

        JsonObject existing = null;
        if (!cleanName.isEmpty()) {
            for (JsonElement el : ltm) {
                if (!el.isJsonObject()) continue;
                JsonObject obj = el.getAsJsonObject();
                if (cleanName.equalsIgnoreCase(strOr(obj, "name", ""))) {
                    existing = obj;
                    break;
                }
            }
        }

        JsonObject record = existing != null ? existing : new JsonObject();
        if (!record.has("id") || strOr(record, "id", "").isEmpty()) {
            record.addProperty("id", UUID.randomUUID().toString().substring(0, 8));
        }
        record.addProperty("type", cleanType);
        if (!cleanName.isEmpty()) {
            record.addProperty("name", cleanName);
        }
        record.addProperty("text", cleanText.isEmpty() ? cleanName : cleanText);
        record.addProperty("importance", imp);
        record.addProperty("createdAt", LocalDateTime.now().format(TS_FMT));

        Set<String> tagSet = new LinkedHashSet<>();
        if (tags != null) {
            for (String t : tags) {
                if (t != null && !t.isBlank()) tagSet.add(t.trim().toLowerCase(Locale.ROOT));
            }
        }
        if (!cleanName.isEmpty()) tagSet.add(cleanName.toLowerCase(Locale.ROOT));
        JsonArray tagArr = new JsonArray();
        for (String t : tagSet) tagArr.add(t);
        record.add("tags", tagArr);

        if (x != null && y != null && z != null && !Double.isNaN(x) && !Double.isNaN(y) && !Double.isNaN(z)) {
            record.addProperty("hasPos", true);
            record.addProperty("dimension", (dimension == null || dimension.isBlank()) ? "minecraft:overworld" : dimension.trim());
            record.addProperty("x", Math.round(x * 10.0) / 10.0);
            record.addProperty("y", Math.round(y * 10.0) / 10.0);
            record.addProperty("z", Math.round(z * 10.0) / 10.0);
            record.addProperty("radius", radius == null ? 32.0 : Math.max(4.0, Math.min(160.0, radius)));
        } else if (!record.has("hasPos")) {
            record.addProperty("hasPos", false);
        }

        if (existing == null) {
            ltm.add(record);
            while (ltm.size() > MAX_LTM_ENTRIES) {
                ltm.remove(0);
            }
        }
    }

    public synchronized JsonArray queryLtm(String query, String dimension, double x, double y, double z, int limit) {
        String qLower = query == null ? "" : query.trim().toLowerCase(Locale.ROOT);
        String[] tokens = qLower.isBlank() ? new String[0] : qLower.split("[\\s,;]+");

        List<ScoredLtm> scored = new ArrayList<>();
        for (JsonElement el : ltm) {
            if (!el.isJsonObject()) continue;
            JsonObject obj = el.getAsJsonObject();
            double score = scoreLtmEntry(obj, dimension, x, y, z, tokens, !Double.isNaN(x));
            if (tokens.length == 0 || score > 0.0) {
                scored.add(new ScoredLtm(obj, score));
            }
        }
        scored.sort(Comparator.comparingDouble(ScoredLtm::score).reversed());

        JsonArray out = new JsonArray();
        int cap = Math.max(1, Math.min(25, limit));
        for (int i = 0; i < Math.min(cap, scored.size()); i++) {
            out.add(scored.get(i).entry.deepCopy());
        }
        return out;
    }

    public synchronized String updateSpatialAndContextRecallJson(String dimension, double x, double y, double z, String contextHints) {
        long now = System.currentTimeMillis();
        String hintLower = contextHints == null ? "" : contextHints.toLowerCase(Locale.ROOT);
        String[] tokens = hintLower.isBlank() ? new String[0] : hintLower.split("[\\s,;:/|]+");

        List<ScoredLtm> scored = new ArrayList<>();
        Set<String> nowInside = new LinkedHashSet<>();
        JsonArray newlyEnteredPlaces = new JsonArray();

        for (JsonElement el : ltm) {
            if (!el.isJsonObject()) continue;
            JsonObject obj = el.getAsJsonObject();
            double score = scoreLtmEntry(obj, dimension, x, y, z, tokens, true);
            if (score > 0.0) {
                scored.add(new ScoredLtm(obj, score));
            }

            if (obj.has("hasPos") && obj.get("hasPos").getAsBoolean()) {
                String recDim = strOr(obj, "dimension", "minecraft:overworld");
                if (dimension != null && dimension.equals(recDim)) {
                    double dx = x - dblOr(obj, "x", 0.0);
                    double dz = z - dblOr(obj, "z", 0.0);
                    double dist = Math.sqrt(dx * dx + dz * dz);
                    double rad = dblOr(obj, "radius", 32.0);
                    String id = strOr(obj, "id", strOr(obj, "name", ""));
                    if (dist <= rad && !id.isEmpty()) {
                        nowInside.add(id);
                        if (!currentlyInsidePlaceIds.contains(id)) {
                            Long cooldownUntil = placeTriggerCooldowns.get(id);
                            if (cooldownUntil == null || now >= cooldownUntil) {
                                placeTriggerCooldowns.put(id, now + PLACE_TRIGGER_COOLDOWN_MS);
                                JsonObject entered = obj.deepCopy();
                                entered.addProperty("distance", Math.round(dist * 10.0) / 10.0);
                                newlyEnteredPlaces.add(entered);
                            }
                        }
                    }
                }
            }
        }

        currentlyInsidePlaceIds.clear();
        currentlyInsidePlaceIds.addAll(nowInside);

        scored.sort(Comparator.comparingDouble(ScoredLtm::score).reversed());
        JsonArray recalled = new JsonArray();
        for (int i = 0; i < Math.min(5, scored.size()); i++) {
            JsonObject rec = scored.get(i).entry;
            String label = strOr(rec, "name", "");
            String txt = strOr(rec, "text", "");
            String summary = label.isEmpty() ? txt : (label + ": " + txt);
            if (rec.has("hasPos") && rec.get("hasPos").getAsBoolean()) {
                summary += " (" + Math.round(dblOr(rec, "x", 0)) + ", " + Math.round(dblOr(rec, "y", 64)) + ", " + Math.round(dblOr(rec, "z", 0)) + ")";
            }
            recalled.add(summary);
        }
        wm.add("recalledLtm", recalled);
        return COMPACT_GSON.toJson(newlyEnteredPlaces);
    }

    private static double scoreLtmEntry(JsonObject obj, String dim, double x, double y, double z, String[] tokens, boolean hasCoords) {
        double score = dblOr(obj, "importance", 3.0) * 3.0;
        String text = (strOr(obj, "name", "") + " " + strOr(obj, "text", "")).toLowerCase(Locale.ROOT);

        if (obj.has("hasPos") && obj.get("hasPos").getAsBoolean() && hasCoords) {
            String recDim = strOr(obj, "dimension", "minecraft:overworld");
            if (dim != null && dim.equals(recDim)) {
                double dx = x - dblOr(obj, "x", 0.0);
                double dz = z - dblOr(obj, "z", 0.0);
                double dist = Math.sqrt(dx * dx + dz * dz);
                double rad = Math.max(8.0, dblOr(obj, "radius", 32.0));
                if (dist <= rad) {
                    score += 100.0 + (rad - dist);
                } else if (dist <= rad * 2.5) {
                    score += 25.0;
                }
            }
        }

        if (tokens != null && tokens.length > 0) {
            int hits = 0;
            StringBuilder tagsJoined = new StringBuilder();
            if (obj.has("tags") && obj.get("tags").isJsonArray()) {
                for (JsonElement t : obj.getAsJsonArray("tags")) {
                    tagsJoined.append(' ').append(t.getAsString().toLowerCase(Locale.ROOT));
                }
            }
            String hay = text + tagsJoined;
            for (String tok : tokens) {
                if (tok.length() >= 3 && hay.contains(tok)) {
                    hits++;
                }
            }
            score += hits * 18.0;
            if (hits == 0 && (!obj.has("hasPos") || !obj.get("hasPos").getAsBoolean())) {
                // Keep high-importance preferences/rules lightly weighted even without keyword match
                if ("friend_preference".equals(strOr(obj, "type", ""))) {
                    score += 5.0;
                }
            }
        }
        return score;
    }

    // ==================== BACKWARD-COMPATIBLE MCP MEMORY METHODS ====================

    public synchronized JsonObject readAll() {
        JsonObject out = new JsonObject();
        out.addProperty("companion_persona", strOr(wm, "persona", ""));
        out.add("waypoints", buildLegacyWaypointsJson());
        out.add("facts_and_goals", buildLegacyFactsArray());
        out.add("wm", wm.deepCopy());
        out.add("stm", stm.deepCopy());
        out.addProperty("ltm_count", ltm.size());
        out.add("ltm_preview", queryLtm("", "", Double.NaN, 0, 0, 12));
        try {
            String diary = Files.exists(diaryMdFile) ? Files.readString(diaryMdFile, StandardCharsets.UTF_8) : "";
            if (diary.length() > 3000) {
                diary = "...(older entries omitted)...\n" + diary.substring(diary.length() - 3000);
            }
            out.addProperty("recent_diary", diary);
        } catch (IOException ignored) {
        }
        return out;
    }

    public synchronized JsonObject buildCognitiveBottleneckJson(int recentStmCount) {
        return buildCognitiveBottleneckJson(recentStmCount, List.of());
    }

    public synchronized JsonObject buildCognitiveBottleneckJson(int recentStmCount, Collection<String> activeOrNearbyPlayers) {
        JsonObject b = new JsonObject();
        b.addProperty("persona", strOr(wm, "persona", ""));
        b.add("intention", wm.getAsJsonObject("intention").deepCopy());
        b.add("self_goals", getSortedSelfGoalsSnapshotLocked());
        b.add("promises", wm.getAsJsonArray("promises").deepCopy());
        b.add("drives", wm.getAsJsonObject("drives").deepCopy());
        JsonObject tempObj = wm.has("temperament") && wm.get("temperament").isJsonObject()
                ? wm.getAsJsonObject("temperament") : null;
        if (tempObj != null && tempObj.size() > 0) {
            b.add("temperament", tempObj.deepCopy());
        }
        b.add("friend_state", wm.getAsJsonObject("friendState").deepCopy());
        JsonObject moodObj = wm.has("mood") && wm.get("mood").isJsonObject() ? wm.getAsJsonObject("mood") : null;
        if (moodObj != null && moodObj.size() > 0) {
            b.add("mood", moodObj.deepCopy());
        }
        JsonObject relObj = wm.has("relationship") && wm.get("relationship").isJsonObject() ? wm.getAsJsonObject("relationship") : null;
        if (relObj != null && relObj.size() > 0) {
            b.add("relationship", relObj.deepCopy());
        }
        JsonObject relsObj = wm.has("relationships") && wm.get("relationships").isJsonObject()
                ? wm.getAsJsonObject("relationships") : null;
        if (relsObj != null && relsObj.size() > 0) {
            String primary = this.primaryFriendName;
            boolean onlyPrimaryDuplicate = relsObj.size() == 1
                    && !primary.isEmpty()
                    && findExistingKeyIgnoreCase(relsObj, primary) != null
                    && relObj != null && relObj.size() > 0;
            if (!onlyPrimaryDuplicate) {
                JsonObject compactRels = selectRelevantRelationshipsLocked(relsObj, primary, activeOrNearbyPlayers);
                if (compactRels.size() > 0) {
                    b.add("relationships", compactRels);
                }
            }
        }
        b.add("recalled_ltm", wm.getAsJsonArray("recalledLtm").deepCopy());

        String summary = strOr(stm, "sessionSummary", "");
        if (!summary.isEmpty()) {
            b.addProperty("session_summary", summary);
        }
        JsonArray eps = stm.getAsJsonArray("episodes");
        JsonArray recent = new JsonArray();
        int n = Math.max(1, Math.min(20, recentStmCount));
        int start = Math.max(0, eps.size() - n);
        for (int i = start; i < eps.size(); i++) {
            recent.add(eps.get(i).deepCopy());
        }
        b.add("recent_stm", recent);
        return b;
    }

    private static JsonObject selectRelevantRelationshipsLocked(
            JsonObject relsObj,
            String primary,
            Collection<String> activeOrNearbyPlayers
    ) {
        JsonObject selected = new JsonObject();
        int bytes = 2;
        // 1. Primary friend first
        if (primary != null && !primary.isEmpty()) {
            String pk = findExistingKeyIgnoreCase(relsObj, primary);
            if (pk != null) {
                bytes = addBoundedRelationshipEntry(selected, pk, relsObj.getAsJsonObject(pk), bytes);
            }
        }
        // 2. Active/nearby players
        if (activeOrNearbyPlayers != null) {
            for (String p : activeOrNearbyPlayers) {
                if (selected.size() >= MAX_BOTTLENECK_RELATIONSHIPS) break;
                String norm = normalizePlayerKey(p);
                if (norm.isEmpty()) continue;
                String key = findExistingKeyIgnoreCase(relsObj, norm);
                if (key == null || selected.has(key)) continue;
                bytes = addBoundedRelationshipEntry(selected, key, relsObj.getAsJsonObject(key), bytes);
            }
        }
        // 3. Most recently updated entries (tail of LinkedHashMap)
        if (selected.size() < MAX_BOTTLENECK_RELATIONSHIPS) {
            List<String> keys = new ArrayList<>(relsObj.keySet());
            for (int i = keys.size() - 1; i >= 0 && selected.size() < MAX_BOTTLENECK_RELATIONSHIPS; i--) {
                String key = keys.get(i);
                if (selected.has(key)) continue;
                bytes = addBoundedRelationshipEntry(selected, key, relsObj.getAsJsonObject(key), bytes);
            }
        }
        return selected;
    }

    private static int addBoundedRelationshipEntry(JsonObject dst, String key, JsonObject val, int currentBytes) {
        if (val == null || val.size() == 0) return currentBytes;
        int entryBytes = key.length() + 4 + COMPACT_GSON.toJson(val).getBytes(StandardCharsets.UTF_8).length;
        if (currentBytes + entryBytes > MAX_BOTTLENECK_RELATIONSHIPS_BYTES && dst.size() > 0) {
            return currentBytes;
        }
        dst.add(key, val.deepCopy());
        return currentBytes + entryBytes;
    }

    private static JsonObject compactMutationResponse(String action) {
        JsonObject out = new JsonObject();
        out.addProperty("ok", true);
        out.addProperty("action", action);
        return out;
    }

    public synchronized JsonObject saveWaypoint(String name, String dimension, double x, double y, double z, String note) {
        String cleanName = (name == null || name.isBlank()) ? "waypoint" : name.trim();
        String text = (note == null || note.isBlank()) ? ("Waypoint " + cleanName) : note.trim();
        upsertLtmLocked("place", cleanName, text, List.of("waypoint", cleanName.toLowerCase(Locale.ROOT)), dimension, x, y, z, 32.0, 4);
        saveLtm();
        pushStm("place", "Saved waypoint '" + cleanName + "' at (" + Math.round(x) + ", " + Math.round(y) + ", " + Math.round(z) + ")", x, y, z);
        JsonObject out = compactMutationResponse("save_waypoint");
        out.addProperty("name", cleanName);
        out.addProperty("dimension", dimension == null ? "" : dimension);
        out.addProperty("x", Math.round(x));
        out.addProperty("y", Math.round(y));
        out.addProperty("z", Math.round(z));
        return out;
    }

    public synchronized JsonObject removeWaypoint(String name) {
        String key = name == null ? "" : name.trim();
        int removed = 0;
        if (!key.isEmpty()) {
            for (int i = ltm.size() - 1; i >= 0; i--) {
                JsonObject obj = ltm.get(i).getAsJsonObject();
                if (key.equalsIgnoreCase(strOr(obj, "name", "")) || key.equalsIgnoreCase(strOr(obj, "id", ""))) {
                    ltm.remove(i);
                    removed++;
                }
            }
            if (removed > 0) saveLtm();
        }
        JsonObject out = compactMutationResponse("remove_waypoint");
        out.addProperty("name", key);
        out.addProperty("removed_count", removed);
        return out;
    }

    public synchronized JsonObject addFactOrGoal(String text) {
        String clean = text == null ? "" : text.trim();
        if (!clean.isEmpty()) {
            upsertLtmLocked("rule_or_promise", "", clean, extractWordsAsTags(clean, 5), "", null, null, null, null, 3);
            saveLtm();
            pushStm("fact", clean, 0, 0, 0);
        }
        JsonObject out = compactMutationResponse("add_fact");
        out.addProperty("added", !clean.isEmpty());
        out.addProperty("text", clean);
        return out;
    }

    public synchronized JsonObject setPersona(String persona) {
        if (persona != null && !persona.isBlank()) {
            wm.addProperty("persona", persona.trim());
            saveWmImmediate();
        }
        JsonObject out = compactMutationResponse("set_persona");
        out.addProperty("persona", strOr(wm, "persona", ""));
        return out;
    }

    public synchronized JsonObject addSelfGoal(String goalText) {
        boolean added = false;
        if (goalText != null && !goalText.isBlank()) {
            String clean = goalText.trim();
            JsonArray arr = wm.getAsJsonArray("selfGoals");
            boolean exists = false;
            for (JsonElement el : arr) {
                if (el.isJsonPrimitive() && el.getAsString().equalsIgnoreCase(clean)) {
                    exists = true;
                    break;
                }
                if (el.isJsonObject() && strOr(el.getAsJsonObject(), "title", "").equalsIgnoreCase(clean)) {
                    exists = true;
                    break;
                }
            }
            if (!exists) {
                arr.add(clean);
                trimSelfGoalsLocked(arr);
                saveWmImmediate();
                pushStm("self_goal", "Personal goal: " + clean, 0, 0, 0);
                added = true;
            }
        }
        JsonObject out = compactMutationResponse("add_self_goal");
        out.addProperty("added", added);
        out.add("self_goals", getSortedSelfGoalsSnapshotLocked());
        return out;
    }

    public synchronized JsonObject upsertSelfGoal(
            String id,
            String title,
            String priorityStr,
            String statusStr,
            String whenOrDefer,
            String blockedBy
    ) {
        String cleanId = id != null ? id.trim() : "";
        String cleanTitle = title != null ? title.trim() : "";
        if (cleanId.isEmpty() && cleanTitle.isEmpty()) {
            JsonObject out = compactMutationResponse("upsert_self_goal");
            out.addProperty("updated", false);
            out.add("self_goals", getSortedSelfGoalsSnapshotLocked());
            return out;
        }
        if (cleanId.isEmpty()) {
            cleanId = slugGoalId(cleanTitle);
        }

        long now = System.currentTimeMillis();
        JsonArray arr = wm.getAsJsonArray("selfGoals");
        JsonObject target = null;
        for (int i = 0; i < arr.size(); i++) {
            JsonElement el = arr.get(i);
            if (el.isJsonObject()) {
                JsonObject obj = el.getAsJsonObject();
                String existingId = strOr(obj, "id", "");
                String existingTitle = strOr(obj, "title", "");
                if ((!cleanId.isEmpty() && existingId.equalsIgnoreCase(cleanId))
                        || (!cleanTitle.isEmpty() && existingTitle.equalsIgnoreCase(cleanTitle))) {
                    target = obj;
                    break;
                }
            } else if (el.isJsonPrimitive() && !cleanTitle.isEmpty()
                    && el.getAsString().trim().equalsIgnoreCase(cleanTitle)) {
                target = new JsonObject();
                target.addProperty("id", cleanId);
                target.addProperty("title", cleanTitle);
                arr.set(i, target);
                break;
            }
        }

        if (target == null) {
            target = new JsonObject();
            target.addProperty("id", cleanId);
            target.addProperty("title", cleanTitle.isEmpty() ? cleanId : cleanTitle);
            arr.add(target);
        } else if (!cleanTitle.isEmpty()) {
            target.addProperty("title", cleanTitle);
        }

        int prio = parseGoalPriority(priorityStr, intOr(target, "priority", 50));
        target.addProperty("priority", prio);

        long deferUntilMs = parseWhenDeferUntilMs(whenOrDefer, now);
        String explicitStatus = normalizeGoalStatus(statusStr);
        String resolvedStatus = explicitStatus;
        if (resolvedStatus.isEmpty()) {
            if (deferUntilMs > now || (whenOrDefer != null && isSymbolicWhenCondition(whenOrDefer))) {
                resolvedStatus = "deferred";
            } else if (blockedBy != null && !blockedBy.isBlank()) {
                resolvedStatus = "blocked";
            } else {
                resolvedStatus = strOr(target, "status", "queued");
                if (resolvedStatus.isEmpty()) resolvedStatus = "queued";
            }
        }
        target.addProperty("status", resolvedStatus);
        if (whenOrDefer != null) {
            String cleanWhen = whenOrDefer.trim();
            if (!cleanWhen.isEmpty()) target.addProperty("when", cleanWhen);
            else target.remove("when");
        }
        if (deferUntilMs > now && "deferred".equals(resolvedStatus)) {
            target.addProperty("deferUntilMs", deferUntilMs);
        } else if (!"deferred".equals(resolvedStatus) || whenOrDefer != null) {
            target.remove("deferUntilMs");
        }
        if (blockedBy != null) {
            String cleanBlock = blockedBy.trim();
            if (!cleanBlock.isEmpty()) target.addProperty("blockedBy", cleanBlock);
            else target.remove("blockedBy");
        }
        target.addProperty("updatedAtMs", now);

        trimSelfGoalsLocked(arr);
        saveWmImmediate();
        pushStm("self_goal", "[" + resolvedStatus + "/p" + prio + "] " + strOr(target, "title", cleanId), 0, 0, 0);
        JsonObject out = compactMutationResponse("upsert_self_goal");
        out.add("goal", target.deepCopy());
        out.add("self_goals", getSortedSelfGoalsSnapshotLocked());
        return out;
    }

    public synchronized JsonObject removeSelfGoal(String matchText) {
        int removed = 0;
        if (matchText != null && !matchText.isBlank()) {
            String needle = matchText.trim().toLowerCase(Locale.ROOT);
            JsonArray arr = wm.getAsJsonArray("selfGoals");
            for (int i = arr.size() - 1; i >= 0; i--) {
                JsonElement el = arr.get(i);
                if (el.isJsonPrimitive() && el.getAsString().toLowerCase(Locale.ROOT).contains(needle)) {
                    arr.remove(i);
                    removed++;
                } else if (el.isJsonObject()) {
                    JsonObject obj = el.getAsJsonObject();
                    String id = strOr(obj, "id", "").toLowerCase(Locale.ROOT);
                    String title = strOr(obj, "title", "").toLowerCase(Locale.ROOT);
                    if (id.equals(needle) || title.contains(needle)) {
                        arr.remove(i);
                        removed++;
                    }
                }
            }
            if (removed > 0) saveWmImmediate();
        }
        JsonObject out = compactMutationResponse("remove_self_goal");
        out.addProperty("removed_count", removed);
        out.add("self_goals", getSortedSelfGoalsSnapshotLocked());
        return out;
    }

    public synchronized JsonObject setSelfGoals(List<String> goals) {
        JsonArray arr = new JsonArray();
        if (goals != null) {
            for (String g : goals) {
                if (g != null && !g.isBlank()) {
                    arr.add(g.trim());
                    if (arr.size() >= 16) break;
                }
            }
        }
        wm.add("selfGoals", arr);
        saveWmImmediate();
        JsonObject out = compactMutationResponse("set_self_goals");
        out.add("self_goals", getSortedSelfGoalsSnapshotLocked());
        return out;
    }

    public synchronized JsonObject setSelfGoalsStructured(JsonArray input) {
        JsonArray arr = new JsonArray();
        long now = System.currentTimeMillis();
        if (input != null) {
            for (JsonElement el : input) {
                if (arr.size() >= 16) break;
                if (el != null && el.isJsonPrimitive() && !el.getAsString().isBlank()) {
                    arr.add(el.getAsString().trim());
                } else if (el != null && el.isJsonObject()) {
                    JsonObject src = el.getAsJsonObject();
                    String title = strOr(src, "title", strOr(src, "text", ""));
                    String id = strOr(src, "id", slugGoalId(title));
                    if (title.isBlank() && id.isBlank()) continue;
                    JsonObject norm = new JsonObject();
                    norm.addProperty("id", id);
                    norm.addProperty("title", title.isBlank() ? id : title);
                    int prio = src.has("priority") && src.get("priority").isJsonPrimitive()
                            ? (src.get("priority").getAsJsonPrimitive().isNumber()
                            ? Math.max(1, Math.min(100, src.get("priority").getAsInt()))
                            : parseGoalPriority(src.get("priority").getAsString(), 50))
                            : 50;
                    norm.addProperty("priority", prio);
                    String whenStr = strOr(src, "when", "");
                    long deferMs = (src.has("deferUntilMs") && src.get("deferUntilMs").isJsonPrimitive()
                            && src.get("deferUntilMs").getAsJsonPrimitive().isNumber())
                            ? src.get("deferUntilMs").getAsLong()
                            : parseWhenDeferUntilMs(whenStr, now);
                    String status = normalizeGoalStatus(strOr(src, "status", ""));
                    if (status.isEmpty()) status = (deferMs > now || isSymbolicWhenCondition(whenStr)) ? "deferred" : "queued";
                    norm.addProperty("status", status);
                    if (!whenStr.isEmpty()) norm.addProperty("when", whenStr);
                    if (deferMs > 0L && "deferred".equals(status)) norm.addProperty("deferUntilMs", deferMs);
                    String blk = strOr(src, "blocked_by", strOr(src, "blockedBy", ""));
                    if (!blk.isEmpty()) norm.addProperty("blockedBy", blk);
                    norm.addProperty("updatedAtMs", now);
                    arr.add(norm);
                }
            }
        }
        wm.add("selfGoals", arr);
        saveWmImmediate();
        JsonObject out = compactMutationResponse("set_self_goals");
        out.add("self_goals", getSortedSelfGoalsSnapshotLocked());
        return out;
    }

    public synchronized JsonArray getSortedSelfGoalsSnapshot() {
        return getSortedSelfGoalsSnapshotLocked();
    }

    public synchronized List<JsonObject> evaluateDeferredGoals(boolean isNight, Set<String> availableSkills) {
        JsonArray src = wm.getAsJsonArray("selfGoals");
        long now = System.currentTimeMillis();
        List<JsonObject> promoted = new ArrayList<>();
        for (JsonElement el : src) {
            if (el == null || !el.isJsonObject()) continue;
            JsonObject obj = el.getAsJsonObject();
            if (!"deferred".equals(strOr(obj, "status", ""))) {
                if ("queued".equals(strOr(obj, "status", ""))
                        && obj.has("readyPending") && obj.get("readyPending").isJsonPrimitive()
                        && obj.get("readyPending").getAsBoolean()) {
                    obj.remove("readyPending");
                    obj.addProperty("updatedAtMs", now);
                    promoted.add(obj.deepCopy());
                }
                continue;
            }

            boolean ready = false;
            if (obj.has("deferUntilMs") && obj.get("deferUntilMs").isJsonPrimitive()) {
                long until = obj.get("deferUntilMs").getAsLong();
                if (until > 0L && until <= now) {
                    ready = true;
                }
            }
            String whenRaw = strOr(obj, "when", "").trim().toLowerCase(Locale.ROOT);
            if (!ready && !whenRaw.isEmpty()) {
                if ("day".equals(whenRaw) && !isNight) {
                    ready = true;
                } else if ("night".equals(whenRaw) && isNight) {
                    ready = true;
                } else if (whenRaw.startsWith("after_skill:")) {
                    String skillReq = whenRaw.substring("after_skill:".length()).trim();
                    if (!skillReq.isEmpty() && availableSkills != null) {
                        for (String avail : availableSkills) {
                            String normAvail = avail.toLowerCase(Locale.ROOT);
                            if (normAvail.equals(skillReq) || normAvail.endsWith("/" + skillReq)) {
                                ready = true;
                                break;
                            }
                        }
                    }
                }
            }
            if (ready) {
                obj.addProperty("status", "queued");
                obj.remove("deferUntilMs");
                obj.remove("readyPending");
                obj.addProperty("updatedAtMs", now);
                promoted.add(obj.deepCopy());
            }
        }
        if (!promoted.isEmpty()) {
            saveWmImmediate();
        }
        return promoted;
    }

    private static boolean isSymbolicWhenCondition(String raw) {
        if (raw == null || raw.isBlank()) return false;
        String clean = raw.trim().toLowerCase(Locale.ROOT);
        return "day".equals(clean) || "night".equals(clean) || clean.startsWith("after_skill:");
    }

    private JsonArray getSortedSelfGoalsSnapshotLocked() {
        JsonArray src = wm.getAsJsonArray("selfGoals");
        long now = System.currentTimeMillis();
        boolean promoted = false;
        List<JsonElement> items = new ArrayList<>();
        for (JsonElement el : src) {
            if (el == null) continue;
            if (el.isJsonObject()) {
                JsonObject obj = el.getAsJsonObject();
                if ("deferred".equals(strOr(obj, "status", ""))
                        && obj.has("deferUntilMs") && obj.get("deferUntilMs").isJsonPrimitive()) {
                    long until = obj.get("deferUntilMs").getAsLong();
                    if (until > 0L && until <= now) {
                        obj.addProperty("status", "queued");
                        obj.remove("deferUntilMs");
                        obj.addProperty("readyPending", true);
                        promoted = true;
                    }
                }
                JsonObject copy = obj.deepCopy();
                copy.remove("readyPending");
                items.add(copy);
            } else {
                items.add(el.deepCopy());
            }
        }
        if (promoted) {
            saveWmThrottled();
        }
        items.sort(Comparator
                .comparingInt(AgentStateService::goalReadinessRank)
                .thenComparing(Comparator.comparingInt(AgentStateService::goalNumericPriority).reversed()));
        JsonArray out = new JsonArray();
        for (JsonElement el : items) {
            out.add(el);
        }
        return out;
    }

    private static int goalReadinessRank(JsonElement el) {
        if (el == null || !el.isJsonObject()) return 1;
        return switch (strOr(el.getAsJsonObject(), "status", "queued")) {
            case "active" -> 0;
            case "queued" -> 1;
            case "blocked" -> 2;
            case "deferred" -> 3;
            case "done" -> 4;
            default -> 1;
        };
    }

    private static int goalNumericPriority(JsonElement el) {
        if (el == null || !el.isJsonObject()) return 50;
        return intOr(el.getAsJsonObject(), "priority", 50);
    }

    private static void trimSelfGoalsLocked(JsonArray arr) {
        while (arr.size() > 16) {
            int dropIdx = 0;
            int worstScore = Integer.MIN_VALUE;
            for (int i = 0; i < arr.size(); i++) {
                JsonElement el = arr.get(i);
                int rank = goalReadinessRank(el);
                int prio = goalNumericPriority(el);
                int score = rank * 1000 - prio;
                if (score > worstScore) {
                    worstScore = score;
                    dropIdx = i;
                }
            }
            arr.remove(dropIdx);
        }
    }

    private static int parseGoalPriority(String raw, int def) {
        if (raw == null || raw.isBlank()) return def;
        String clean = raw.trim().toLowerCase(Locale.ROOT);
        return switch (clean) {
            case "critical" -> 100;
            case "high" -> 75;
            case "normal", "medium" -> 50;
            case "low" -> 25;
            default -> {
                try {
                    yield Math.max(1, Math.min(100, Integer.parseInt(clean)));
                } catch (NumberFormatException e) {
                    yield def;
                }
            }
        };
    }

    private static String normalizeGoalStatus(String raw) {
        if (raw == null || raw.isBlank()) return "";
        String clean = raw.trim().toLowerCase(Locale.ROOT);
        return switch (clean) {
            case "active", "queued", "deferred", "blocked", "done" -> clean;
            default -> "";
        };
    }

    private static long parseWhenDeferUntilMs(String raw, long nowMs) {
        if (raw == null || raw.isBlank()) return 0L;
        String clean = raw.trim().toLowerCase(Locale.ROOT);
        if (!clean.startsWith("+") || clean.length() < 3) return 0L;
        char unit = clean.charAt(clean.length() - 1);
        long mult = switch (unit) {
            case 's' -> 1000L;
            case 'm' -> 60_000L;
            case 'h' -> 3_600_000L;
            default -> 0L;
        };
        if (mult == 0L) return 0L;
        try {
            long val = Long.parseLong(clean.substring(1, clean.length() - 1).trim());
            return val > 0L ? (nowMs + Math.min(val, 24 * 3600L) * mult) : 0L;
        } catch (NumberFormatException e) {
            return 0L;
        }
    }

    private static String slugGoalId(String title) {
        if (title == null || title.isBlank()) return "goal_" + UUID.randomUUID().toString().substring(0, 6);
        String s = title.trim().toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9а-яё]+", "_");
        s = s.replaceAll("^_+|_+$", "");
        if (s.length() > 36) s = s.substring(0, 36);
        return s.isEmpty() ? "goal_" + UUID.randomUUID().toString().substring(0, 6) : s;
    }

    public synchronized JsonObject removePromise(String matchText) {
        int removed = 0;
        if (matchText != null && !matchText.isBlank()) {
            String needle = matchText.trim().toLowerCase(Locale.ROOT);
            JsonArray arr = wm.getAsJsonArray("promises");
            for (int i = arr.size() - 1; i >= 0; i--) {
                if (arr.get(i).isJsonPrimitive()
                        && arr.get(i).getAsString().toLowerCase(Locale.ROOT).contains(needle)) {
                    arr.remove(i);
                    removed++;
                }
            }
            if (removed > 0) saveWmImmediate();
        }
        JsonObject out = compactMutationResponse("remove_promise");
        out.addProperty("removed_count", removed);
        out.add("promises", wm.getAsJsonArray("promises").deepCopy());
        return out;
    }

    public synchronized JsonObject setPromises(List<String> promises) {
        JsonArray arr = new JsonArray();
        if (promises != null) {
            for (String p : promises) {
                if (p != null && !p.isBlank()) {
                    arr.add(p.trim());
                    if (arr.size() >= 6) break;
                }
            }
        }
        wm.add("promises", arr);
        saveWmImmediate();
        JsonObject out = compactMutationResponse("set_promises");
        out.add("promises", arr.deepCopy());
        return out;
    }

    public synchronized JsonObject getIntentionCompactJson() {
        JsonObject intent = wm != null && wm.has("intention") && wm.get("intention").isJsonObject()
                ? wm.getAsJsonObject("intention").deepCopy() : new JsonObject();
        JsonObject out = compactMutationResponse("set_intention");
        out.add("intention", intent);
        return out;
    }

    public synchronized JsonObject appendDiary(String entry) {
        String clean = entry == null ? "" : entry.trim();
        boolean appended = false;
        if (!clean.isEmpty()) {
            String line = "- **[" + LocalDateTime.now().format(TS_FMT) + "]** " + clean + "\n";
            try {
                if (Files.exists(diaryMdFile) && Files.size(diaryMdFile) > MAX_DIARY_BYTES) {
                    rotateDiaryLocked();
                }
                Files.writeString(diaryMdFile, line, StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
                pushDiaryTailLineLocked(line.trim());
                diaryBytesApprox += line.getBytes(StandardCharsets.UTF_8).length;
                appended = true;
            } catch (IOException e) {
                Constants.LOG.warn("Failed appending diary.md", e);
            }
            pushStm("diary", clean, 0, 0, 0);
        }
        JsonObject out = compactMutationResponse("append_diary");
        out.addProperty("appended", appended);
        return out;
    }

    private void reloadDiaryTailLocked() {
        diaryTailLines.clear();
        diaryTailBytes = 0;
        diaryBytesApprox = 0L;
        if (!Files.isRegularFile(diaryMdFile)) return;
        try {
            diaryBytesApprox = Files.size(diaryMdFile);
            String content = Files.readString(diaryMdFile, StandardCharsets.UTF_8);
            String[] lines = content.split("\\r?\\n");
            int start = Math.max(0, lines.length - MAX_DIARY_TAIL_LINES);
            for (int i = start; i < lines.length; i++) {
                String trimmed = lines[i].trim();
                if (!trimmed.isEmpty() && !trimmed.startsWith("#")) {
                    pushDiaryTailLineLocked(trimmed);
                }
            }
        } catch (IOException ignored) {
        }
    }

    private void pushDiaryTailLineLocked(String trimmedLine) {
        if (trimmedLine == null || trimmedLine.isEmpty()) return;
        int len = trimmedLine.getBytes(StandardCharsets.UTF_8).length;
        diaryTailLines.addLast(trimmedLine);
        diaryTailBytes += len;
        while (diaryTailLines.size() > MAX_DIARY_TAIL_LINES || diaryTailBytes > MAX_DIARY_TAIL_BYTES) {
            String dropped = diaryTailLines.pollFirst();
            if (dropped == null) break;
            diaryTailBytes -= dropped.getBytes(StandardCharsets.UTF_8).length;
        }
    }

    private void rotateDiaryLocked() throws IOException {
        Path prev = memoryDir.resolve("diary.prev.md");
        Files.copy(diaryMdFile, prev, StandardCopyOption.REPLACE_EXISTING);
        String full = Files.readString(diaryMdFile, StandardCharsets.UTF_8);
        String tail = full;
        if (full.length() > DIARY_KEEP_TAIL_CHARS) {
            int cut = full.length() - DIARY_KEEP_TAIL_CHARS;
            int nl = full.indexOf('\n', cut);
            tail = (nl >= 0 && nl + 1 < full.length()) ? full.substring(nl + 1) : full.substring(cut);
        }
        String rotated = "# MineFriend Adventure Diary (rotated)\n\n" + tail;
        AtomicFileStore.writeUtf8Atomic(diaryMdFile, rotated);
        diaryBytesApprox = rotated.getBytes(StandardCharsets.UTF_8).length;
        diaryTailLines.clear();
        diaryTailBytes = 0;
        for (String ln : tail.split("\\r?\\n")) {
            String trimmed = ln.trim();
            if (!trimmed.isEmpty() && !trimmed.startsWith("#")) {
                pushDiaryTailLineLocked(trimmed);
            }
        }
    }

    private static String normalizeDimKey(String dim) {
        if (dim == null || dim.isBlank()) return "";
        String d = dim.trim().toLowerCase(Locale.ROOT);
        return d.contains(":") ? d : ("minecraft:" + d);
    }

    public synchronized List<LtmPlaceHit> findNearestLtmPlaces(String dimension, double x, double y, double z, int maxCount) {
        if (maxCount <= 0 || ltm == null || ltm.isEmpty()) return List.of();
        String normDim = normalizeDimKey(dimension);
        List<LtmPlaceHit> candidates = new ArrayList<>();
        for (JsonElement el : ltm) {
            if (el == null || !el.isJsonObject()) continue;
            JsonObject obj = el.getAsJsonObject();
            if (!"place".equals(strOr(obj, "type", ""))) continue;
            if (!obj.has("hasPos") || !obj.get("hasPos").getAsBoolean()) continue;
            String pDim = normalizeDimKey(strOr(obj, "dimension", "minecraft:overworld"));
            if (!normDim.isEmpty() && !pDim.isEmpty() && !pDim.equals(normDim)) continue;
            candidates.add(new LtmPlaceHit(
                    strOr(obj, "id", ""),
                    strOr(obj, "name", strOr(obj, "id", "place")),
                    pDim,
                    dblOr(obj, "x", 0.0),
                    dblOr(obj, "y", 64.0),
                    dblOr(obj, "z", 0.0),
                    strOr(obj, "text", "")
            ));
        }
        candidates.sort(Comparator.comparingDouble(p -> {
            double dx = p.x() - x;
            double dy = p.y() - y;
            double dz = p.z() - z;
            return dx * dx + dy * dy + dz * dz;
        }));
        if (candidates.size() > maxCount) {
            return List.copyOf(candidates.subList(0, maxCount));
        }
        return List.copyOf(candidates);
    }

    public synchronized RecallDataSnapshot snapshotRecallData() {
        JsonObject wmFiltered = new JsonObject();
        for (String key : new String[]{
                "persona", "intention", "promises", "selfGoals", "drives",
                "temperament", "friendState", "mood", "relationship", "relationships"
        }) {
            if (wm.has(key) && !wm.get(key).isJsonNull()) {
                wmFiltered.add(key, wm.get(key).deepCopy());
            }
        }
        return new RecallDataSnapshot(
                wmFiltered,
                stm.deepCopy(),
                ltm.deepCopy(),
                List.copyOf(diaryTailLines)
        );
    }

    public synchronized JsonElement getWaypointsJson() {
        return buildLegacyWaypointsJson();
    }

    private JsonObject buildLegacyWaypointsJson() {
        JsonObject wps = new JsonObject();
        for (JsonElement el : ltm) {
            if (!el.isJsonObject()) continue;
            JsonObject obj = el.getAsJsonObject();
            if ("place".equals(strOr(obj, "type", "")) && obj.has("hasPos") && obj.get("hasPos").getAsBoolean()) {
                String name = strOr(obj, "name", strOr(obj, "id", "place"));
                JsonObject wp = new JsonObject();
                wp.addProperty("dimension", strOr(obj, "dimension", "minecraft:overworld"));
                wp.addProperty("x", dblOr(obj, "x", 0));
                wp.addProperty("y", dblOr(obj, "y", 64));
                wp.addProperty("z", dblOr(obj, "z", 0));
                wp.addProperty("note", strOr(obj, "text", ""));
                wps.add(name, wp);
            }
        }
        return wps;
    }

    private JsonArray buildLegacyFactsArray() {
        JsonArray arr = new JsonArray();
        for (JsonElement el : ltm) {
            if (!el.isJsonObject()) continue;
            JsonObject obj = el.getAsJsonObject();
            if (!"place".equals(strOr(obj, "type", ""))) {
                arr.add(strOr(obj, "text", ""));
            }
        }
        return arr;
    }

    // ==================== IO HELPERS ====================

    public synchronized void flush() {
        if (wmDirty) {
            saveWmImmediate();
        }
        AtomicFileStore.flush(wmFile);
        AtomicFileStore.flush(stmFile);
        AtomicFileStore.flush(ltmFile);
    }

    private void saveWmThrottled() {
        wmVersion.incrementAndGet();
        wmDirty = true;
        long now = System.currentTimeMillis();
        if (now - lastSoftWmSaveMs >= 5000L) {
            saveWmImmediate();
        }
    }

    private void saveWmImmediate() {
        wmVersion.incrementAndGet();
        lastSoftWmSaveMs = System.currentTimeMillis();
        wmDirty = false;
        writeJsonFile(wmFile, wm);
    }

    private void saveStm() {
        writeJsonFile(stmFile, stm);
    }

    private void saveLtm() {
        writeJsonFile(ltmFile, ltm);
    }

    private static JsonObject readJsonObject(Path path) {
        String raw = AtomicFileStore.readStringWithBackupFallback(path, s -> {
            try {
                JsonElement parsed = JsonParser.parseString(s);
                return parsed != null && parsed.isJsonObject();
            } catch (Exception e) {
                return false;
            }
        });
        if (raw == null) return null;
        return JsonParser.parseString(raw).getAsJsonObject();
    }

    private static JsonArray readJsonArray(Path path) {
        String raw = AtomicFileStore.readStringWithBackupFallback(path, s -> {
            try {
                JsonElement parsed = JsonParser.parseString(s);
                return parsed != null && parsed.isJsonArray();
            } catch (Exception e) {
                return false;
            }
        });
        if (raw == null) return null;
        return JsonParser.parseString(raw).getAsJsonArray();
    }

    private static void writeJsonFile(Path path, JsonElement elem) {
        AtomicFileStore.writeUtf8Async(path, GSON.toJson(elem) + "\n");
    }

    private static List<String> extractWordsAsTags(String text, int max) {
        List<String> tags = new ArrayList<>();
        for (String w : text.toLowerCase(Locale.ROOT).split("[^\\p{L}\\p{N}_]+")) {
            if (w.length() >= 4 && !tags.contains(w)) {
                tags.add(w);
                if (tags.size() >= max) break;
            }
        }
        return tags;
    }

    private static String strOr(JsonObject obj, String key, String def) {
        return obj.has(key) && obj.get(key).isJsonPrimitive() ? obj.get(key).getAsString() : def;
    }

    private static double dblOr(JsonObject obj, String key, double def) {
        return obj.has(key) && obj.get(key).isJsonPrimitive() && obj.get(key).getAsJsonPrimitive().isNumber()
                ? obj.get(key).getAsDouble() : def;
    }

    private static int intOr(JsonObject obj, String key, int def) {
        return obj != null && obj.has(key) && obj.get(key).isJsonPrimitive() && obj.get(key).getAsJsonPrimitive().isNumber()
                ? obj.get(key).getAsInt() : def;
    }

    public synchronized boolean markSeenBlockIdIfNew(String blockId, int cap) {
        if (blockId == null || blockId.isBlank()) return false;
        String norm = blockId.trim().toLowerCase(Locale.ROOT);
        JsonArray arr = (wm.has("seenBlockIds") && wm.get("seenBlockIds").isJsonArray())
                ? wm.getAsJsonArray("seenBlockIds")
                : new JsonArray();
        int maxCap = Math.max(1, Math.min(2048, cap));
        int foundIdx = -1;
        for (int i = 0; i < arr.size(); i++) {
            JsonElement el = arr.get(i);
            if (el != null && el.isJsonPrimitive() && norm.equals(el.getAsString())) {
                foundIdx = i;
                break;
            }
        }
        if (foundIdx >= 0) {
            if (foundIdx < arr.size() - 1) {
                arr.remove(foundIdx);
                arr.add(norm);
                wm.add("seenBlockIds", arr);
            }
            return false;
        }
        int prevSize = arr.size();
        while (arr.size() >= maxCap) {
            arr.remove(0);
        }
        arr.add(norm);
        wm.add("seenBlockIds", arr);
        long prevTotal = (wm.has("seenBlocksTotal") && wm.get("seenBlocksTotal").isJsonPrimitive()
                && wm.get("seenBlocksTotal").getAsJsonPrimitive().isNumber())
                ? wm.get("seenBlocksTotal").getAsLong()
                : prevSize;
        wm.addProperty("seenBlocksTotal", Math.max(prevTotal + 1L, arr.size()));
        wm.addProperty("lastNovelBlock", norm);
        wm.addProperty("lastNovelBlockAtMs", System.currentTimeMillis());
        saveWmThrottled();
        return true;
    }

    public synchronized int getSeenBlockIdsCount() {
        return (wm.has("seenBlockIds") && wm.get("seenBlockIds").isJsonArray())
                ? wm.getAsJsonArray("seenBlockIds").size()
                : 0;
    }

    public synchronized long getSeenBlocksTotalCount() {
        long arrCount = getSeenBlockIdsCount();
        long stored = (wm.has("seenBlocksTotal") && wm.get("seenBlocksTotal").isJsonPrimitive()
                && wm.get("seenBlocksTotal").getAsJsonPrimitive().isNumber())
                ? wm.get("seenBlocksTotal").getAsLong()
                : 0L;
        return Math.max(stored, arrCount);
    }

    public synchronized String getLastNovelBlockId() {
        return strOr(wm, "lastNovelBlock", "");
    }

    public synchronized long getLastNovelBlockAtMs() {
        return (wm.has("lastNovelBlockAtMs") && wm.get("lastNovelBlockAtMs").isJsonPrimitive()
                && wm.get("lastNovelBlockAtMs").getAsJsonPrimitive().isNumber())
                ? wm.get("lastNovelBlockAtMs").getAsLong()
                : 0L;
    }

    private record ScoredLtm(JsonObject entry, double score) {}
}
