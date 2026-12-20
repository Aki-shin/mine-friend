package dev.minefriend.brain;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.minefriend.Constants;
import dev.minefriend.memory.AtomicFileStore;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

/**
 * Per-companion skill reliability tracker persisted at {@code <workspaceDir>/memory/skill_stats.json}.
 * Separates environment/resource failures ({@code env_fail}, {@code timeout}) from code errors ({@code code_err})
 * and physical stalls ({@code stalls}), automatically resetting counters when a module's SHA-256 code hash changes.
 */
public final class SkillStatsService {
    private static final int STATS_VERSION = 1;
    private static final int MAX_ENTRIES = 256;
    private static final int MAX_KEY_LEN = 96;
    private static final int MAX_REASON_LEN = 160;
    private static final int MAX_SERIALIZED_BYTES = 65_536;
    private static final int MAX_RECENT_OUTCOMES = 16;
    private static final long SOFT_SAVE_DEBOUNCE_MS = 3_000L;

    public record RecentOutcome(String module, String kind, long durationMs, long atMs) {}

    private static final Gson PRETTY_GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final Gson COMPACT_GSON = new Gson();

    private static final class Entry {
        String codeHash = "";
        int okCount = 0;
        int envFailCount = 0;
        int codeErrorCount = 0;
        int stallCount = 0;
        long totalOkDurationMs = 0L;
        String lastFailKind = "";
        String lastFailReason = "";
        long lastUpdatedMs = 0L;

        void resetCounters(String nextHash, long nowMs) {
            this.codeHash = nextHash != null ? nextHash : "";
            this.okCount = 0;
            this.envFailCount = 0;
            this.codeErrorCount = 0;
            this.stallCount = 0;
            this.totalOkDurationMs = 0L;
            this.lastFailKind = "";
            this.lastFailReason = "";
            this.lastUpdatedMs = nowMs;
        }

        int totalEvents() {
            return okCount + envFailCount + codeErrorCount + stallCount;
        }

        JsonObject toPersistedJson() {
            JsonObject o = new JsonObject();
            if (!codeHash.isEmpty()) o.addProperty("code_hash", codeHash);
            o.addProperty("ok", okCount);
            o.addProperty("env_fail", envFailCount);
            o.addProperty("code_err", codeErrorCount);
            o.addProperty("stalls", stallCount);
            o.addProperty("total_ok_ms", totalOkDurationMs);
            if (!lastFailKind.isEmpty()) o.addProperty("last_fail_kind", lastFailKind);
            if (!lastFailReason.isEmpty()) o.addProperty("last_fail_reason", lastFailReason);
            o.addProperty("updated_at_ms", lastUpdatedMs);
            return o;
        }

        JsonObject toCompactCatalogJson() {
            JsonObject o = new JsonObject();
            o.addProperty("ok", okCount);
            o.addProperty("env_fail", envFailCount);
            o.addProperty("code_err", codeErrorCount);
            o.addProperty("stalls", stallCount);
            if (okCount > 0) {
                double avgSec = (totalOkDurationMs / (double) okCount) / 1000.0;
                o.addProperty("avg_ok_sec", Math.round(avgSec * 10.0) / 10.0);
            }
            if (!lastFailKind.isEmpty()) o.addProperty("last_fail_kind", lastFailKind);
            if (!lastFailReason.isEmpty()) o.addProperty("last_fail_reason", lastFailReason);
            return o;
        }
    }

    private final Path memoryDir;
    private final Path statsFile;
    private final LinkedHashMap<String, Entry> entries = new LinkedHashMap<>(32, 0.75f, true);
    private final Deque<RecentOutcome> recentOutcomes = new ArrayDeque<>(MAX_RECENT_OUTCOMES);
    private volatile String cachedSummaryJson = "{}";
    private volatile long statsVersion = 0L;
    private boolean dirty = false;
    private long lastSaveMs = 0L;

    public SkillStatsService(Path workspaceDir) {
        this.memoryDir = workspaceDir.resolve("memory");
        this.statsFile = memoryDir.resolve("skill_stats.json");
        load();
        rebuildSummaryCacheLocked();
    }

    public static String shortCodeHash(String source) {
        if (source == null || source.isBlank()) {
            return "";
        }
        String full = DefaultBrainLibrary.sha256Normalized(source);
        return full.length() > 16 ? full.substring(0, 16) : full;
    }

    public static String normalizeModuleKey(String raw) {
        if (raw == null) return "";
        String s = raw.trim().replace('\\', '/');
        while (s.startsWith("./")) s = s.substring(2);
        while (s.startsWith("/")) s = s.substring(1);
        if (s.endsWith(".js")) s = s.substring(0, s.length() - 3);
        if (s.length() > MAX_KEY_LEN) {
            s = s.substring(0, MAX_KEY_LEN);
        }
        return s;
    }

    private static String normalizeFailKind(String raw) {
        if (raw == null) return "env";
        return switch (raw.trim().toLowerCase()) {
            case "code" -> "code";
            case "timeout" -> "timeout";
            case "stall" -> "stall";
            default -> "env";
        };
    }

    private static String truncateReason(String raw) {
        if (raw == null) return "";
        String s = raw.replace('\r', ' ').replace('\n', ' ').trim();
        if (s.length() > MAX_REASON_LEN) {
            return s.substring(0, MAX_REASON_LEN - 3) + "...";
        }
        return s;
    }

    public static String classifyFailureReason(String reason) {
        if (reason == null || reason.isBlank()) return "env";
        String r = reason;
        String lower = r.toLowerCase();
        if (r.contains("Exception") || r.contains("Tick aborted")
                || r.contains("ReferenceError") || r.contains("TypeError")
                || r.contains("SyntaxError") || r.contains("RangeError")
                || r.contains("Error:") || lower.contains("script error")) {
            return "code";
        }
        if (r.contains("Timed out") || lower.contains("timeout") || lower.contains("timed out")) {
            return "timeout";
        }
        return "env";
    }

    private synchronized void load() {
        try {
            Files.createDirectories(memoryDir);
        } catch (IOException e) {
            Constants.LOG.warn("Failed creating memory directory for skill_stats", e);
        }
        String raw = AtomicFileStore.readStringWithBackupFallback(statsFile, s -> {
            try {
                JsonElement el = JsonParser.parseString(s);
                return el != null && el.isJsonObject();
            } catch (Exception e) {
                return false;
            }
        });
        if (raw == null) return;
        try {
            JsonObject root = JsonParser.parseString(raw).getAsJsonObject();
            if (!root.has("modules") || !root.get("modules").isJsonObject()) return;
            JsonObject mods = root.getAsJsonObject("modules");
            for (Map.Entry<String, JsonElement> e : mods.entrySet()) {
                if (e.getValue() == null || !e.getValue().isJsonObject()) continue;
                String key = normalizeModuleKey(e.getKey());
                if (key.isEmpty()) continue;
                JsonObject obj = e.getValue().getAsJsonObject();
                Entry entry = new Entry();
                if (obj.has("code_hash") && obj.get("code_hash").isJsonPrimitive()) {
                    entry.codeHash = obj.get("code_hash").getAsString();
                }
                entry.okCount = intOr(obj, "ok", 0);
                entry.envFailCount = intOr(obj, "env_fail", 0);
                entry.codeErrorCount = intOr(obj, "code_err", 0);
                entry.stallCount = intOr(obj, "stalls", 0);
                entry.totalOkDurationMs = longOr(obj, "total_ok_ms", 0L);
                if (obj.has("last_fail_kind") && obj.get("last_fail_kind").isJsonPrimitive()) {
                    entry.lastFailKind = obj.get("last_fail_kind").getAsString();
                }
                if (obj.has("last_fail_reason") && obj.get("last_fail_reason").isJsonPrimitive()) {
                    entry.lastFailReason = truncateReason(obj.get("last_fail_reason").getAsString());
                }
                entry.lastUpdatedMs = longOr(obj, "updated_at_ms", 0L);
                entries.put(key, entry);
            }
            if (root.has("recent_outcomes") && root.get("recent_outcomes").isJsonArray()) {
                for (JsonElement roEl : root.getAsJsonArray("recent_outcomes")) {
                    if (roEl == null || !roEl.isJsonObject()) continue;
                    JsonObject ro = roEl.getAsJsonObject();
                    String mod = ro.has("module") && ro.get("module").isJsonPrimitive()
                            ? normalizeModuleKey(ro.get("module").getAsString()) : "";
                    String kind = ro.has("kind") && ro.get("kind").isJsonPrimitive()
                            ? ro.get("kind").getAsString() : "env";
                    if (!mod.isEmpty()) {
                        pushRecentOutcomeLocked(mod, kind, longOr(ro, "duration_ms", 0L), longOr(ro, "at_ms", 0L));
                    }
                }
            }
            evictExcessLocked();
        } catch (Exception e) {
            Constants.LOG.warn("Failed parsing skill_stats.json: {}", e.getMessage());
        }
    }

    public synchronized void onModuleSourceChanged(String moduleId, String newSource) {
        String key = normalizeModuleKey(moduleId);
        if (key.isEmpty()) return;
        Entry entry = entries.get(key);
        if (entry == null) return;
        String hash = shortCodeHash(newSource);
        if (hash.isEmpty() || hash.equals(entry.codeHash)) return;
        entry.resetCounters(hash, System.currentTimeMillis());
        rebuildSummaryCacheLocked();
        markDirtyAndSave(true);
    }

    public synchronized void recordSuccess(String moduleId, String currentCodeHashOrNull, long durationMs) {
        String key = normalizeModuleKey(moduleId);
        if (key.isEmpty()) return;
        long now = System.currentTimeMillis();
        long safeDur = Math.max(0L, durationMs);
        Entry entry = getOrCreateResetIfHashChangedLocked(key, currentCodeHashOrNull, now);
        entry.okCount++;
        entry.totalOkDurationMs += safeDur;
        entry.lastUpdatedMs = now;
        pushRecentOutcomeLocked(key, "ok", safeDur, now);
        evictExcessLocked();
        rebuildSummaryCacheLocked();
        markDirtyAndSave(false);
    }

    public synchronized void recordFailure(String moduleId, String currentCodeHashOrNull, String kind, String reason) {
        String key = normalizeModuleKey(moduleId);
        if (key.isEmpty()) return;
        long now = System.currentTimeMillis();
        Entry entry = getOrCreateResetIfHashChangedLocked(key, currentCodeHashOrNull, now);
        String cleanKind = normalizeFailKind(kind);
        switch (cleanKind) {
            case "code" -> entry.codeErrorCount++;
            case "stall" -> entry.stallCount++;
            default -> entry.envFailCount++;
        }
        entry.lastFailKind = cleanKind;
        entry.lastFailReason = truncateReason(reason);
        entry.lastUpdatedMs = now;
        pushRecentOutcomeLocked(key, cleanKind, 0L, now);
        evictExcessLocked();
        rebuildSummaryCacheLocked();
        markDirtyAndSave(false);
    }

    public synchronized void removeModule(String moduleId) {
        String key = normalizeModuleKey(moduleId);
        if (key.isEmpty()) return;
        if (entries.remove(key) != null) {
            rebuildSummaryCacheLocked();
            markDirtyAndSave(true);
        }
    }

    public synchronized void clearAll() {
        recentOutcomes.clear();
        if (!entries.isEmpty() || Files.exists(statsFile)) {
            entries.clear();
            rebuildSummaryCacheLocked();
            markDirtyAndSave(true);
        } else {
            rebuildSummaryCacheLocked();
        }
    }

    public String getCachedSummaryJson() {
        return cachedSummaryJson;
    }

    public long getStatsVersion() {
        return statsVersion;
    }

    private void pushRecentOutcomeLocked(String moduleKey, String kind, long durationMs, long atMs) {
        while (recentOutcomes.size() >= MAX_RECENT_OUTCOMES) {
            recentOutcomes.pollFirst();
        }
        recentOutcomes.addLast(new RecentOutcome(moduleKey, kind, durationMs, atMs));
    }

    private void rebuildSummaryCacheLocked() {
        long nextVer = statsVersion + 1L;
        int lifetimeOk = 0;
        int lifetimeFail = 0;
        for (Entry e : entries.values()) {
            lifetimeOk += e.okCount;
            lifetimeFail += e.envFailCount + e.codeErrorCount + e.stallCount;
        }
        int recentOk = 0;
        int recentFail = 0;
        int recentStall = 0;
        int recentCodeErr = 0;
        int recentEnvFail = 0;
        List<RecentOutcome> rev = new ArrayList<>(recentOutcomes);
        for (RecentOutcome ro : rev) {
            boolean isOk = "ok".equals(ro.kind());
            if (isOk) {
                recentOk++;
            } else {
                recentFail++;
                if ("stall".equals(ro.kind())) recentStall++;
                else if ("code".equals(ro.kind())) recentCodeErr++;
                else recentEnvFail++;
            }
        }
        int recentStreak = 0;
        for (int i = rev.size() - 1; i >= 0; i--) {
            boolean isOk = "ok".equals(rev.get(i).kind());
            if (recentStreak == 0) {
                recentStreak = isOk ? 1 : -1;
            } else if ((recentStreak > 0) == isOk) {
                recentStreak += isOk ? 1 : -1;
            } else {
                break;
            }
        }

        JsonObject out = new JsonObject();
        out.addProperty("version", nextVer);
        out.addProperty("total_modules", entries.size());
        out.addProperty("lifetime_ok", lifetimeOk);
        out.addProperty("lifetime_fail", lifetimeFail);
        out.addProperty("recent_window_size", rev.size());
        out.addProperty("recent_ok", recentOk);
        out.addProperty("recent_fail", recentFail);
        out.addProperty("recent_stall", recentStall);
        out.addProperty("recent_code_err", recentCodeErr);
        out.addProperty("recent_env_fail", recentEnvFail);
        out.addProperty("recent_streak", recentStreak);
        if (!rev.isEmpty()) {
            RecentOutcome last = rev.get(rev.size() - 1);
            JsonObject lastObj = new JsonObject();
            lastObj.addProperty("module", last.module());
            lastObj.addProperty("kind", last.kind());
            lastObj.addProperty("at_ms", last.atMs());
            out.add("last_outcome", lastObj);
        }
        LinkedHashSet<String> seenMods = new LinkedHashSet<>();
        JsonArray recentMods = new JsonArray();
        for (int i = rev.size() - 1; i >= 0 && recentMods.size() < 4; i--) {
            String mk = rev.get(i).module();
            if (!seenMods.add(mk)) continue;
            Entry e = entries.get(mk);
            JsonObject mo = new JsonObject();
            mo.addProperty("module", mk);
            mo.addProperty("last_kind", rev.get(i).kind());
            if (e != null) {
                mo.addProperty("ok", e.okCount);
                mo.addProperty("fail", e.envFailCount + e.codeErrorCount + e.stallCount);
            }
            recentMods.add(mo);
        }
        out.add("recent_modules", recentMods);
        this.statsVersion = nextVer;
        this.cachedSummaryJson = COMPACT_GSON.toJson(out);
    }

    public synchronized boolean isModuleUnhealthy(String moduleId) {
        Entry e = entries.get(normalizeModuleKey(moduleId));
        return e != null && (e.codeErrorCount >= 2 || e.stallCount >= 2);
    }

    public synchronized void overlayStatsOntoCatalog(JsonArray catalog) {
        if (catalog == null || catalog.isEmpty() || entries.isEmpty()) return;
        for (JsonElement el : catalog) {
            if (el == null || !el.isJsonObject()) continue;
            JsonObject obj = el.getAsJsonObject();
            if (!obj.has("module") || !obj.get("module").isJsonPrimitive()) continue;
            String key = normalizeModuleKey(obj.get("module").getAsString());
            Entry entry = entries.get(key);
            if (entry != null && entry.totalEvents() > 0) {
                obj.add("stats", entry.toCompactCatalogJson());
            }
        }
    }

    public synchronized JsonObject toJson() {
        JsonObject root = new JsonObject();
        root.addProperty("version", STATS_VERSION);
        JsonObject mods = new JsonObject();
        for (Map.Entry<String, Entry> e : entries.entrySet()) {
            mods.add(e.getKey(), e.getValue().toPersistedJson());
        }
        root.add("modules", mods);
        if (!recentOutcomes.isEmpty()) {
            JsonArray roArr = new JsonArray();
            for (RecentOutcome ro : recentOutcomes) {
                JsonObject o = new JsonObject();
                o.addProperty("module", ro.module());
                o.addProperty("kind", ro.kind());
                o.addProperty("duration_ms", ro.durationMs());
                o.addProperty("at_ms", ro.atMs());
                roArr.add(o);
            }
            root.add("recent_outcomes", roArr);
        }
        return root;
    }

    public synchronized void flush() {
        if (dirty) {
            String serialized = serializeBoundedLocked();
            try {
                AtomicFileStore.writeUtf8Atomic(statsFile, serialized);
                dirty = false;
                lastSaveMs = System.currentTimeMillis();
            } catch (IOException e) {
                Constants.LOG.warn("Failed flushing skill_stats.json: {}", e.getMessage());
            }
        }
        AtomicFileStore.flush(statsFile);
    }

    private Entry getOrCreateResetIfHashChangedLocked(String key, String currentCodeHashOrNull, long now) {
        String hash = currentCodeHashOrNull != null ? currentCodeHashOrNull.trim() : "";
        Entry entry = entries.get(key);
        if (entry == null) {
            entry = new Entry();
            entry.codeHash = hash;
            entry.lastUpdatedMs = now;
            entries.put(key, entry);
            return entry;
        }
        if (!hash.isEmpty() && !entry.codeHash.isEmpty() && !hash.equals(entry.codeHash)) {
            entry.resetCounters(hash, now);
        } else if (!hash.isEmpty() && entry.codeHash.isEmpty()) {
            entry.codeHash = hash;
        }
        return entry;
    }

    private void evictExcessLocked() {
        while (entries.size() > MAX_ENTRIES) {
            Iterator<String> it = entries.keySet().iterator();
            if (!it.hasNext()) break;
            it.next();
            it.remove();
        }
    }

    public synchronized java.util.Set<String> getTrackedModuleKeys() {
        return java.util.Set.copyOf(entries.keySet());
    }

    private static int intOr(JsonObject obj, String key, int def) {
        if (obj != null && obj.has(key) && obj.get(key).isJsonPrimitive()
                && obj.get(key).getAsJsonPrimitive().isNumber()) {
            try {
                return Math.max(0, obj.get(key).getAsInt());
            } catch (NumberFormatException ignored) {
            }
        }
        return def;
    }

    private static long longOr(JsonObject obj, String key, long def) {
        if (obj != null && obj.has(key) && obj.get(key).isJsonPrimitive()
                && obj.get(key).getAsJsonPrimitive().isNumber()) {
            try {
                return Math.max(0L, obj.get(key).getAsLong());
            } catch (NumberFormatException ignored) {
            }
        }
        return def;
    }

    private String serializeBoundedLocked() {
        evictExcessLocked();
        JsonObject root = toJson();
        String compact = COMPACT_GSON.toJson(root);
        while (compact.getBytes(StandardCharsets.UTF_8).length > MAX_SERIALIZED_BYTES && !entries.isEmpty()) {
            Iterator<String> it = entries.keySet().iterator();
            if (!it.hasNext()) break;
            it.next();
            it.remove();
            root = toJson();
            compact = COMPACT_GSON.toJson(root);
        }
        String pretty = PRETTY_GSON.toJson(root);
        return pretty.getBytes(StandardCharsets.UTF_8).length <= MAX_SERIALIZED_BYTES ? pretty : compact;
    }

    private void markDirtyAndSave(boolean immediateAsync) {
        dirty = true;
        long now = System.currentTimeMillis();
        if (immediateAsync || (now - lastSaveMs) >= SOFT_SAVE_DEBOUNCE_MS) {
            String serialized = serializeBoundedLocked();
            AtomicFileStore.writeUtf8Async(statsFile, serialized);
            dirty = false;
            lastSaveMs = now;
        }
    }
}
