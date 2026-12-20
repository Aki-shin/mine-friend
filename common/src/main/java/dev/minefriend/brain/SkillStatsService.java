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
import java.util.Iterator;
import java.util.LinkedHashMap;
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
    private static final long SOFT_SAVE_DEBOUNCE_MS = 3_000L;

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
    private boolean dirty = false;
    private long lastSaveMs = 0L;

    public SkillStatsService(Path workspaceDir) {
        this.memoryDir = workspaceDir.resolve("memory");
        this.statsFile = memoryDir.resolve("skill_stats.json");
        load();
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
        markDirtyAndSave(true);
    }

    public synchronized void recordSuccess(String moduleId, String currentCodeHashOrNull, long durationMs) {
        String key = normalizeModuleKey(moduleId);
        if (key.isEmpty()) return;
        long now = System.currentTimeMillis();
        Entry entry = getOrCreateResetIfHashChangedLocked(key, currentCodeHashOrNull, now);
        entry.okCount++;
        entry.totalOkDurationMs += Math.max(0L, durationMs);
        entry.lastUpdatedMs = now;
        evictExcessLocked();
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
        evictExcessLocked();
        markDirtyAndSave(false);
    }

    public synchronized void removeModule(String moduleId) {
        String key = normalizeModuleKey(moduleId);
        if (key.isEmpty()) return;
        if (entries.remove(key) != null) {
            markDirtyAndSave(true);
        }
    }

    public synchronized void clearAll() {
        if (!entries.isEmpty() || Files.exists(statsFile)) {
            entries.clear();
            markDirtyAndSave(true);
        }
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
