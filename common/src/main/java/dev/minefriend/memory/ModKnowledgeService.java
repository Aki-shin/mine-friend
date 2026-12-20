package dev.minefriend.memory;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import dev.minefriend.Constants;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Instance-shared persistent structured knowledge base for modded/vanilla mechanics, blocks,
 * items, entities, and recipe discoveries. Supports open bounded nested {@code facts} JSON
 * (depth &lt;= 4) with merge-patch updates, O(1) lookup, substring query ranking, LRU eviction,
 * and non-destructive pack import/merge preserving local {@code verified} entries.
 */
public final class ModKnowledgeService {
    private static final int SCHEMA_VERSION = 1;
    private static final int MAX_ENTRIES = 512;
    private static final int MAX_ID_LEN = 128;
    private static final int MAX_KIND_LEN = 32;
    private static final int MAX_SUMMARY_LEN = 256;
    private static final int MAX_TAGS = 8;
    private static final int MAX_TAG_LEN = 32;
    private static final int MAX_CAVEATS = 8;
    private static final int MAX_CAVEAT_LEN = 160;
    private static final int MAX_ACTOR_LEN = 32;
    private static final int MAX_FACT_DEPTH = 4;
    private static final int MAX_FACT_KEYS = 24;
    private static final int MAX_FACT_ARRAY_ITEMS = 24;
    private static final int MAX_FACT_STRING_LEN = 256;
    private static final int MAX_ENTRY_BYTES = 4_096;
    private static final int MAX_FILE_BYTES = 262_144;
    private static final int MAX_EXPORT_ENTRIES = 128;
    private static final int MAX_EXPORT_BYTES = 131_072;
    private static final long SOFT_SAVE_DEBOUNCE_MS = 3_000L;

    private static final Gson PRETTY_GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final Gson COMPACT_GSON = new Gson();

    private final Path parentDir;
    private final Path storeFile;
    private final LinkedHashMap<String, JsonObject> entries = new LinkedHashMap<>(64, 0.75f, true);
    private final java.util.HashMap<String, String> searchBlobCache = new java.util.HashMap<>();
    private boolean dirty = false;
    private long lastSaveMs = 0L;

    public ModKnowledgeService(Path workspaceDir) {
        this(workspaceDir.resolve("memory"), workspaceDir.resolve("memory").resolve("mod_knowledge.json"));
    }

    private ModKnowledgeService(Path parentDir, Path storeFile) {
        this.parentDir = parentDir;
        this.storeFile = storeFile;
        load();
    }

    public static ModKnowledgeService forExactFile(Path file) {
        Path abs = file.toAbsolutePath().normalize();
        return new ModKnowledgeService(abs.getParent(), abs);
    }

    public static String normalizeId(String raw) {
        if (raw == null) return "";
        String s = raw.trim().toLowerCase(Locale.ROOT);
        if (s.length() > MAX_ID_LEN) {
            s = s.substring(0, MAX_ID_LEN);
        }
        return s;
    }

    private static String normalizeConfidence(String raw, String fallback) {
        if (raw == null || raw.isBlank()) return fallback;
        return switch (raw.trim().toLowerCase(Locale.ROOT)) {
            case "verified" -> "verified";
            case "hypothesis" -> "hypothesis";
            case "observed" -> "observed";
            default -> fallback;
        };
    }

    private static int confidenceRank(String conf) {
        if ("verified".equals(conf)) return 3;
        if ("observed".equals(conf)) return 2;
        return 1;
    }

    private static String clampStr(String raw, int maxLen) {
        if (raw == null) return "";
        String s = raw.trim();
        return s.length() > maxLen ? s.substring(0, maxLen) : s;
    }

    private synchronized void load() {
        try {
            if (parentDir != null) {
                Files.createDirectories(parentDir);
            }
        } catch (IOException e) {
            Constants.LOG.warn("Failed creating directory for mod_knowledge", e);
        }
        String raw = AtomicFileStore.readStringWithBackupFallback(storeFile, s -> {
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
            if (!root.has("entries") || !root.get("entries").isJsonObject()) return;
            JsonObject mapObj = root.getAsJsonObject("entries");
            for (Map.Entry<String, JsonElement> e : mapObj.entrySet()) {
                if (e.getValue() == null || !e.getValue().isJsonObject()) continue;
                String id = normalizeId(e.getKey());
                if (id.isEmpty()) continue;
                JsonObject sanitized = sanitizeFullEntry(id, e.getValue().getAsJsonObject());
                entries.put(id, sanitized);
                searchBlobCache.put(id, buildSearchBlob(id, sanitized));
            }
            evictExcessLocked();
        } catch (Exception e) {
            Constants.LOG.warn("Failed parsing mod_knowledge.json: {}", e.getMessage());
        }
    }

    public synchronized JsonObject upsert(String rawId, JsonObject patch, String actor) {
        String id = normalizeId(rawId);
        if (id.isEmpty()) {
            throw new IllegalArgumentException("Knowledge entry 'id' cannot be blank.");
        }
        JsonObject p = patch != null ? patch : new JsonObject();
        JsonObject existing = entries.get(id);
        JsonObject merged = existing != null ? existing.deepCopy() : defaultEntry(id);

        if (p.has("kind") && p.get("kind").isJsonPrimitive()) {
            String k = clampStr(p.get("kind").getAsString(), MAX_KIND_LEN);
            if (!k.isEmpty()) merged.addProperty("kind", k);
        }
        if (p.has("summary") && p.get("summary").isJsonPrimitive()) {
            merged.addProperty("summary", clampStr(p.get("summary").getAsString(), MAX_SUMMARY_LEN));
        }
        if (p.has("confidence") && p.get("confidence").isJsonPrimitive()) {
            String curConf = strOr(merged, "confidence", "observed");
            merged.addProperty("confidence", normalizeConfidence(p.get("confidence").getAsString(), curConf));
        }
        if (p.has("tags") && p.get("tags").isJsonArray()) {
            merged.add("tags", sanitizeStringList(p.getAsJsonArray("tags"), MAX_TAGS, MAX_TAG_LEN, true));
        }
        if (p.has("caveats") && p.get("caveats").isJsonArray()) {
            merged.add("caveats", sanitizeStringList(p.getAsJsonArray("caveats"), MAX_CAVEATS, MAX_CAVEAT_LEN, false));
        }
        if (p.has("facts") && p.get("facts").isJsonObject()) {
            boolean replaceFacts = p.has("replace_facts")
                    && p.get("replace_facts").isJsonPrimitive()
                    && p.get("replace_facts").getAsBoolean();
            JsonObject patchFacts = p.getAsJsonObject("facts");
            JsonObject baseFacts = (!replaceFacts && merged.has("facts") && merged.get("facts").isJsonObject())
                    ? merged.getAsJsonObject("facts").deepCopy()
                    : new JsonObject();
            mergeFactObjects(baseFacts, patchFacts, 0);
            merged.add("facts", sanitizeJsonObject(baseFacts, 0));
        }
        merged.addProperty("id", id);
        if (actor != null && !actor.isBlank()) {
            merged.addProperty("updated_by", clampStr(actor, MAX_ACTOR_LEN));
        } else if (!merged.has("updated_by")) {
            merged.addProperty("updated_by", "agent");
        }
        merged.addProperty("updated_at_ms", System.currentTimeMillis());

        enforceEntrySizeCap(merged);
        entries.put(id, merged);
        searchBlobCache.put(id, buildSearchBlob(id, merged));
        evictExcessLocked();
        markDirtyAndSave(true);
        return merged.deepCopy();
    }

    public synchronized JsonObject get(String rawId) {
        String id = normalizeId(rawId);
        if (id.isEmpty()) return null;
        JsonObject found = entries.get(id);
        return found != null ? found.deepCopy() : null;
    }

    public synchronized JsonArray query(String rawQuery, String kindOrTag, int limit) {
        return query(rawQuery, kindOrTag, limit, null);
    }

    public synchronized JsonArray query(String rawQuery, String kindOrTag, int limit, java.util.function.BooleanSupplier cancelCheck) {
        int effLimit = Math.max(1, Math.min(16, limit <= 0 ? 8 : limit));
        String q = rawQuery == null ? "" : rawQuery.trim().toLowerCase(Locale.ROOT);
        String filter = kindOrTag == null ? "" : kindOrTag.trim().toLowerCase(Locale.ROOT);

        record Scored(JsonObject entry, int score, long updatedMs) {}
        List<Scored> matches = new ArrayList<>();
        String[] tokens = q.isEmpty() ? new String[0] : q.split("[\\s:;/_-]+");

        for (Map.Entry<String, JsonObject> e : entries.entrySet()) {
            if (cancelCheck != null && cancelCheck.getAsBoolean()) {
                break;
            }
            JsonObject obj = e.getValue();
            String id = e.getKey();
            String kind = strOr(obj, "kind", "").toLowerCase(Locale.ROOT);
            String summary = strOr(obj, "summary", "").toLowerCase(Locale.ROOT);
            String conf = strOr(obj, "confidence", "observed");
            long updatedMs = longOr(obj, "updated_at_ms", 0L);

            if (!filter.isEmpty()) {
                boolean filterHit = kind.equals(filter) || arrayContainsLower(obj.getAsJsonArray("tags"), filter);
                if (!filterHit) continue;
            }

            int score = 0;
            if (q.isEmpty()) {
                score = 10;
            } else {
                if (id.equals(q)) {
                    score += 200;
                } else if (id.startsWith(q)) {
                    score += 120;
                } else if (id.contains(q)) {
                    score += 80;
                }
                if (kind.contains(q)) score += 30;
                if (summary.contains(q)) score += 40;
                if (arrayContainsSubstrLower(obj.getAsJsonArray("tags"), q)) score += 50;
                if (arrayContainsSubstrLower(obj.getAsJsonArray("caveats"), q)) score += 25;
                String blob = searchBlobCache.get(id);
                if (score == 0 && blob != null && blob.contains(q)) {
                    score += 20;
                }
                if (score == 0 && tokens.length > 1 && blob != null) {
                    int tokHits = 0;
                    for (String tok : tokens) {
                        if (tok.length() >= 2 && blob.contains(tok)) {
                            tokHits++;
                        }
                    }
                    if (tokHits > 0) {
                        score += tokHits * 15;
                    }
                }
                if (score == 0) continue;
            }

            score += confidenceRank(conf) * 5;
            matches.add(new Scored(obj, score, updatedMs));
        }

        matches.sort(Comparator.comparingInt(Scored::score)
                .thenComparingLong(Scored::updatedMs)
                .reversed());

        JsonArray out = new JsonArray();
        int count = Math.min(effLimit, matches.size());
        for (int i = 0; i < count; i++) {
            out.add(matches.get(i).entry().deepCopy());
        }
        return out;
    }

    public synchronized boolean remove(String rawId) {
        String id = normalizeId(rawId);
        if (id.isEmpty()) return false;
        if (entries.remove(id) != null) {
            searchBlobCache.remove(id);
            markDirtyAndSave(true);
            return true;
        }
        return false;
    }

    public synchronized JsonObject exportSubset(List<String> keys, String namespacePrefix) {
        JsonObject out = new JsonObject();
        out.addProperty("version", SCHEMA_VERSION);
        JsonObject exported = new JsonObject();

        Set<String> keySet = new LinkedHashSet<>();
        if (keys != null) {
            for (String k : keys) {
                String norm = normalizeId(k);
                if (!norm.isEmpty()) keySet.add(norm);
            }
        }
        String ns = namespacePrefix == null ? "" : namespacePrefix.trim().toLowerCase(Locale.ROOT);
        while (ns.endsWith(":")) ns = ns.substring(0, ns.length() - 1);
        String nsPrefix = ns.isEmpty() ? "" : (ns + ":");
        boolean exportAll = keySet.isEmpty() && nsPrefix.isEmpty();

        int bytes = 32;
        int count = 0;
        for (Map.Entry<String, JsonObject> e : entries.entrySet()) {
            if (count >= MAX_EXPORT_ENTRIES) break;
            String id = e.getKey();
            boolean match = exportAll || keySet.contains(id) || (!nsPrefix.isEmpty() && id.startsWith(nsPrefix));
            if (!match) continue;
            JsonObject copy = e.getValue().deepCopy();
            int entryBytes = COMPACT_GSON.toJson(copy).getBytes(StandardCharsets.UTF_8).length + id.length() + 8;
            if (bytes + entryBytes > MAX_EXPORT_BYTES) break;
            exported.add(id, copy);
            bytes += entryBytes;
            count++;
        }
        out.add("entries", exported);
        return out;
    }

    public synchronized JsonObject mergeImported(JsonObject bundle, boolean overwriteVerified) {
        int imported = 0;
        int updated = 0;
        int skippedVerified = 0;

        if (bundle != null && bundle.has("entries") && bundle.get("entries").isJsonObject()) {
            JsonObject mapObj = bundle.getAsJsonObject("entries");
            for (Map.Entry<String, JsonElement> e : mapObj.entrySet()) {
                if (e.getValue() == null || !e.getValue().isJsonObject()) continue;
                String id = normalizeId(e.getKey());
                if (id.isEmpty()) continue;
                JsonObject incoming = sanitizeFullEntry(id, e.getValue().getAsJsonObject());
                JsonObject existing = entries.get(id);
                if (existing == null) {
                    entries.put(id, incoming);
                    searchBlobCache.put(id, buildSearchBlob(id, incoming));
                    imported++;
                    continue;
                }
                String localConf = strOr(existing, "confidence", "observed");
                String inConf = strOr(incoming, "confidence", "observed");
                if ("verified".equals(localConf) && !overwriteVerified) {
                    skippedVerified++;
                    continue;
                }
                if (COMPACT_GSON.toJson(existing).equals(COMPACT_GSON.toJson(incoming))) {
                    continue;
                }
                if (confidenceRank(inConf) >= confidenceRank(localConf) || overwriteVerified) {
                    entries.put(id, incoming);
                    searchBlobCache.put(id, buildSearchBlob(id, incoming));
                    updated++;
                }
            }
            if (imported > 0 || updated > 0) {
                evictExcessLocked();
                markDirtyAndSave(true);
            }
        }

        JsonObject res = new JsonObject();
        res.addProperty("imported", imported);
        res.addProperty("updated", updated);
        res.addProperty("skipped_verified", skippedVerified);
        res.addProperty("total", entries.size());
        return res;
    }

    public synchronized JsonObject readAllJson() {
        JsonObject root = new JsonObject();
        root.addProperty("version", SCHEMA_VERSION);
        JsonObject mapObj = new JsonObject();
        for (Map.Entry<String, JsonObject> e : entries.entrySet()) {
            mapObj.add(e.getKey(), e.getValue().deepCopy());
        }
        root.add("entries", mapObj);
        return root;
    }

    public synchronized int size() {
        return entries.size();
    }

    public void flush() {
        String toWrite = null;
        synchronized (this) {
            if (dirty) {
                toWrite = serializeBoundedLocked();
                dirty = false;
                lastSaveMs = System.currentTimeMillis();
            }
        }
        if (toWrite != null) {
            try {
                AtomicFileStore.writeUtf8Atomic(storeFile, toWrite);
            } catch (IOException e) {
                Constants.LOG.warn("Failed flushing mod_knowledge.json: {}", e.getMessage());
            }
        }
        AtomicFileStore.flush(storeFile);
    }

    private static JsonObject defaultEntry(String id) {
        JsonObject o = new JsonObject();
        o.addProperty("id", id);
        o.addProperty("kind", "mechanic");
        o.addProperty("summary", "");
        o.addProperty("confidence", "observed");
        o.add("tags", new JsonArray());
        o.add("caveats", new JsonArray());
        o.add("facts", new JsonObject());
        return o;
    }

    private static JsonObject sanitizeFullEntry(String id, JsonObject raw) {
        JsonObject o = defaultEntry(id);
        if (raw.has("kind") && raw.get("kind").isJsonPrimitive()) {
            String k = clampStr(raw.get("kind").getAsString(), MAX_KIND_LEN);
            if (!k.isEmpty()) o.addProperty("kind", k);
        }
        if (raw.has("summary") && raw.get("summary").isJsonPrimitive()) {
            o.addProperty("summary", clampStr(raw.get("summary").getAsString(), MAX_SUMMARY_LEN));
        }
        if (raw.has("confidence") && raw.get("confidence").isJsonPrimitive()) {
            o.addProperty("confidence", normalizeConfidence(raw.get("confidence").getAsString(), "observed"));
        }
        if (raw.has("tags") && raw.get("tags").isJsonArray()) {
            o.add("tags", sanitizeStringList(raw.getAsJsonArray("tags"), MAX_TAGS, MAX_TAG_LEN, true));
        }
        if (raw.has("caveats") && raw.get("caveats").isJsonArray()) {
            o.add("caveats", sanitizeStringList(raw.getAsJsonArray("caveats"), MAX_CAVEATS, MAX_CAVEAT_LEN, false));
        }
        if (raw.has("facts") && raw.get("facts").isJsonObject()) {
            o.add("facts", sanitizeJsonObject(raw.getAsJsonObject("facts"), 0));
        }
        if (raw.has("updated_by") && raw.get("updated_by").isJsonPrimitive()) {
            o.addProperty("updated_by", clampStr(raw.get("updated_by").getAsString(), MAX_ACTOR_LEN));
        } else {
            o.addProperty("updated_by", "agent");
        }
        long ts = longOr(raw, "updated_at_ms", System.currentTimeMillis());
        o.addProperty("updated_at_ms", Math.max(0L, ts));
        enforceEntrySizeCap(o);
        return o;
    }

    private static JsonArray sanitizeStringList(JsonArray arr, int maxItems, int maxLen, boolean lower) {
        JsonArray out = new JsonArray();
        Set<String> seen = new LinkedHashSet<>();
        for (JsonElement el : arr) {
            if (out.size() >= maxItems) break;
            if (el == null || !el.isJsonPrimitive()) continue;
            String s = clampStr(el.getAsString(), maxLen);
            if (lower) s = s.toLowerCase(Locale.ROOT);
            if (!s.isEmpty() && seen.add(s)) {
                out.add(s);
            }
        }
        return out;
    }

    private static void mergeFactObjects(JsonObject target, JsonObject patch, int depth) {
        if (depth >= MAX_FACT_DEPTH) return;
        for (Map.Entry<String, JsonElement> e : patch.entrySet()) {
            String k = clampStr(e.getKey(), 48);
            if (k.isEmpty()) continue;
            JsonElement val = e.getValue();
            if (val == null || val.isJsonNull()) {
                target.remove(k);
                continue;
            }
            if (!target.has(k) && target.size() >= MAX_FACT_KEYS) {
                continue;
            }
            if (val.isJsonObject() && target.has(k) && target.get(k).isJsonObject() && depth + 1 < MAX_FACT_DEPTH) {
                JsonObject nextTarget = target.getAsJsonObject(k).deepCopy();
                mergeFactObjects(nextTarget, val.getAsJsonObject(), depth + 1);
                target.add(k, nextTarget);
            } else {
                JsonElement clean = sanitizeElement(val, depth + 1);
                if (clean != null && !clean.isJsonNull()) {
                    target.add(k, clean);
                }
            }
        }
    }

    private static JsonObject sanitizeJsonObject(JsonObject src, int depth) {
        JsonObject out = new JsonObject();
        if (src == null || depth >= MAX_FACT_DEPTH) return out;
        int count = 0;
        for (Map.Entry<String, JsonElement> e : src.entrySet()) {
            if (count >= MAX_FACT_KEYS) break;
            String k = clampStr(e.getKey(), 48);
            if (k.isEmpty()) continue;
            JsonElement clean = sanitizeElement(e.getValue(), depth + 1);
            if (clean != null && !clean.isJsonNull()) {
                out.add(k, clean);
                count++;
            }
        }
        return out;
    }

    private static JsonElement sanitizeElement(JsonElement el, int nextDepth) {
        if (el == null || el.isJsonNull()) return JsonNull.INSTANCE;
        if (el.isJsonPrimitive()) {
            JsonPrimitive prim = el.getAsJsonPrimitive();
            if (prim.isString()) {
                return new JsonPrimitive(clampStr(prim.getAsString(), MAX_FACT_STRING_LEN));
            }
            if (prim.isNumber()) {
                double d = prim.getAsDouble();
                return Double.isFinite(d) ? prim : JsonNull.INSTANCE;
            }
            return prim;
        }
        if (nextDepth > MAX_FACT_DEPTH) {
            return new JsonPrimitive(clampStr(COMPACT_GSON.toJson(el), MAX_FACT_STRING_LEN));
        }
        if (el.isJsonObject()) {
            if (nextDepth == MAX_FACT_DEPTH) {
                return new JsonPrimitive(clampStr(COMPACT_GSON.toJson(el), MAX_FACT_STRING_LEN));
            }
            return sanitizeJsonObject(el.getAsJsonObject(), nextDepth);
        }
        if (el.isJsonArray()) {
            JsonArray out = new JsonArray();
            JsonArray src = el.getAsJsonArray();
            for (int i = 0; i < src.size() && out.size() < MAX_FACT_ARRAY_ITEMS; i++) {
                JsonElement item = sanitizeElement(src.get(i), nextDepth + 1);
                if (item != null && !item.isJsonNull()) {
                    out.add(item);
                }
            }
            return out;
        }
        return JsonNull.INSTANCE;
    }

    private static void enforceEntrySizeCap(JsonObject entry) {
        if (COMPACT_GSON.toJson(entry).getBytes(StandardCharsets.UTF_8).length <= MAX_ENTRY_BYTES) {
            return;
        }
        if (entry.has("facts") && entry.get("facts").isJsonObject()) {
            JsonObject facts = entry.getAsJsonObject("facts");
            List<String> keys = new ArrayList<>(facts.keySet());
            for (int i = keys.size() - 1; i >= 0; i--) {
                facts.remove(keys.get(i));
                if (COMPACT_GSON.toJson(entry).getBytes(StandardCharsets.UTF_8).length <= MAX_ENTRY_BYTES) {
                    return;
                }
            }
        }
        if (COMPACT_GSON.toJson(entry).getBytes(StandardCharsets.UTF_8).length > MAX_ENTRY_BYTES) {
            entry.add("caveats", new JsonArray());
            entry.addProperty("summary", clampStr(strOr(entry, "summary", ""), 128));
        }
    }

    private void evictExcessLocked() {
        while (entries.size() > MAX_ENTRIES) {
            Iterator<String> it = entries.keySet().iterator();
            if (!it.hasNext()) break;
            String evicted = it.next();
            it.remove();
            searchBlobCache.remove(evicted);
        }
    }

    private String serializeBoundedLocked() {
        evictExcessLocked();
        JsonObject root = readAllJson();
        String compact = COMPACT_GSON.toJson(root);
        while (compact.getBytes(StandardCharsets.UTF_8).length > MAX_FILE_BYTES && !entries.isEmpty()) {
            Iterator<String> it = entries.keySet().iterator();
            if (!it.hasNext()) break;
            String evicted = it.next();
            it.remove();
            searchBlobCache.remove(evicted);
            root = readAllJson();
            compact = COMPACT_GSON.toJson(root);
        }
        String pretty = PRETTY_GSON.toJson(root);
        return pretty.getBytes(StandardCharsets.UTF_8).length <= MAX_FILE_BYTES ? pretty : compact;
    }

    private static String buildSearchBlob(String id, JsonObject obj) {
        StringBuilder sb = new StringBuilder(128);
        sb.append(id).append(' ');
        sb.append(strOr(obj, "kind", "")).append(' ');
        sb.append(strOr(obj, "summary", "")).append(' ');
        if (obj.has("tags") && obj.get("tags").isJsonArray()) {
            sb.append(COMPACT_GSON.toJson(obj.get("tags"))).append(' ');
        }
        if (obj.has("caveats") && obj.get("caveats").isJsonArray()) {
            sb.append(COMPACT_GSON.toJson(obj.get("caveats"))).append(' ');
        }
        if (obj.has("facts") && obj.get("facts").isJsonObject()) {
            sb.append(COMPACT_GSON.toJson(obj.get("facts")));
        }
        return sb.toString().toLowerCase(Locale.ROOT);
    }

    private static long longOr(JsonObject obj, String key, long def) {
        if (obj != null && obj.has(key) && obj.get(key).isJsonPrimitive()) {
            JsonPrimitive p = obj.get(key).getAsJsonPrimitive();
            if (p.isNumber()) {
                try {
                    return p.getAsLong();
                } catch (NumberFormatException ignored) {
                }
            }
        }
        return def;
    }

    private void markDirtyAndSave(boolean immediateAsync) {
        dirty = true;
        long now = System.currentTimeMillis();
        if (immediateAsync || (now - lastSaveMs) >= SOFT_SAVE_DEBOUNCE_MS) {
            String serialized = serializeBoundedLocked();
            AtomicFileStore.writeUtf8Async(storeFile, serialized);
            dirty = false;
            lastSaveMs = now;
        }
    }

    private static boolean arrayContainsLower(JsonArray arr, String needle) {
        if (arr == null) return false;
        for (JsonElement el : arr) {
            if (el != null && el.isJsonPrimitive() && el.getAsString().toLowerCase(Locale.ROOT).equals(needle)) {
                return true;
            }
        }
        return false;
    }

    private static boolean arrayContainsSubstrLower(JsonArray arr, String needle) {
        if (arr == null) return false;
        for (JsonElement el : arr) {
            if (el != null && el.isJsonPrimitive() && el.getAsString().toLowerCase(Locale.ROOT).contains(needle)) {
                return true;
            }
        }
        return false;
    }

    private static String strOr(JsonObject obj, String key, String def) {
        if (obj != null && obj.has(key) && obj.get(key).isJsonPrimitive()) {
            return obj.get(key).getAsString();
        }
        return def;
    }
}
