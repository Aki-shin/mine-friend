package dev.minefriend.memory;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import dev.minefriend.brain.JsSkillCatalogService;
import dev.minefriend.world.SceneSensorService;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;

/**
 * Unified, zero-disk-I/O, mod-agnostic recall service across all 8 memory/knowledge stores:
 * {@code wm}, {@code stm}, {@code ltm}, {@code diary}, {@code world_map}, {@code mod_knowledge},
 * {@code skills}, and {@code queries}.
 * <p>
 * Acquires each backing service lock sequentially (never nested) and enforces strict diversity
 * and UTF-8 byte caps (8KB for MCP, 6KB + 2ms soft deadline for 20Hz JS callers).
 */
public final class MemoryRecallService {
    public static final int MCP_MAX_BYTES = 8_192;
    public static final int JS_MAX_BYTES = 6_144;
    private static final int MAX_SNIPPET_CHARS = 220;
    private static final Gson COMPACT_GSON = new Gson();
    private static final Set<String> ALL_STORES = Set.of(
            "wm", "stm", "ltm", "diary", "world_map", "mod_knowledge", "skills", "queries"
    );

    public record RecallHit(String store, String id, double score, String snippet, JsonObject meta) {}

    private MemoryRecallService() {}

    public static List<String> tokenize(String rawQuery) {
        if (rawQuery == null || rawQuery.isBlank()) return List.of();
        String lower = rawQuery.trim().toLowerCase(Locale.ROOT);
        LinkedHashSet<String> tokens = new LinkedHashSet<>();
        for (String part : lower.split("[\\s:;/_\\-,.!?()\\[\\]{}\"'`]+")) {
            if (part.length() >= 2) {
                tokens.add(part);
                if (tokens.size() >= 12) break;
            }
        }
        return new ArrayList<>(tokens);
    }

    public static JsonObject recall(
            String rawQuery,
            int rawLimit,
            Set<String> storeFilterOrNull,
            int maxBytes,
            long softBudgetMs,
            BooleanSupplier deadlineExceededOrNull,
            String dim,
            double x,
            double y,
            double z,
            AgentStateService agentStateOrNull,
            WorldMapService worldMapOrNull,
            ModKnowledgeService modKnowledgeOrNull,
            JsSkillCatalogService catalogOrNull,
            boolean allowSyncCatalogRebuild
    ) {
        long startNs = System.nanoTime();
        long softBudgetNs = softBudgetMs > 0 ? softBudgetMs * 1_000_000L : Long.MAX_VALUE;
        int limit = Math.max(1, Math.min(25, rawLimit <= 0 ? 10 : rawLimit));
        String query = rawQuery == null ? "" : rawQuery.trim();
        String queryLower = query.toLowerCase(Locale.ROOT);
        List<String> tokens = tokenize(query);
        boolean hasCoords = Double.isFinite(x) && Double.isFinite(z);
        String normDim = normalizeDimKey(dim);
        String echoQuery = query.length() > 128 ? query.substring(0, 128) : query;

        Set<String> enabled = (storeFilterOrNull == null || storeFilterOrNull.isEmpty())
                ? ALL_STORES
                : normalizeStoreSet(storeFilterOrNull);

        List<RecallHit> hits = new ArrayList<>(64);
        boolean partialBudgetHit = false;

        // 1-4: AgentStateService (WM without seenBlockIds, STM, LTM, in-memory diary tail ring)
        if (agentStateOrNull != null
                && (enabled.contains("wm") || enabled.contains("stm") || enabled.contains("ltm") || enabled.contains("diary"))) {
            if (!checkStop(startNs, softBudgetNs, deadlineExceededOrNull)) {
                AgentStateService.RecallDataSnapshot snap = agentStateOrNull.snapshotRecallData();
                if (enabled.contains("wm")) {
                    if (!checkStop(startNs, softBudgetNs, deadlineExceededOrNull)) scoreWm(snap.wmFiltered(), queryLower, tokens, hits);
                    else partialBudgetHit = true;
                }
                if (enabled.contains("stm")) {
                    if (!checkStop(startNs, softBudgetNs, deadlineExceededOrNull)) scoreStm(snap.stm(), queryLower, tokens, hits);
                    else partialBudgetHit = true;
                }
                if (enabled.contains("ltm")) {
                    if (!checkStop(startNs, softBudgetNs, deadlineExceededOrNull)) scoreLtm(snap.ltm(), queryLower, tokens, normDim, hasCoords, x, y, z, hits);
                    else partialBudgetHit = true;
                }
                if (enabled.contains("diary")) {
                    if (!checkStop(startNs, softBudgetNs, deadlineExceededOrNull)) scoreDiary(snap.diaryLines(), queryLower, tokens, hits);
                    else partialBudgetHit = true;
                }
            } else {
                partialBudgetHit = true;
            }
        }

        // 5: WorldMapService (companion + shared)
        if (worldMapOrNull != null && enabled.contains("world_map")) {
            if (!checkStop(startNs, softBudgetNs, deadlineExceededOrNull)) {
                WorldMapService.RecallMapSnapshot mapSnap = worldMapOrNull.snapshotRecallEntries();
                scoreWorldMap(mapSnap, queryLower, tokens, normDim, hasCoords, x, y, z, hits);
            } else {
                partialBudgetHit = true;
            }
        }

        // 6: ModKnowledgeService
        if (modKnowledgeOrNull != null && enabled.contains("mod_knowledge")) {
            if (!checkStop(startNs, softBudgetNs, deadlineExceededOrNull)) {
                scoreModKnowledge(modKnowledgeOrNull, query, queryLower, tokens, hits);
            } else {
                partialBudgetHit = true;
            }
        }

        // 7-8: JsSkillCatalogService (cached skills + queries — non-blocking on 20Hz JS thread!)
        if (catalogOrNull != null && (enabled.contains("skills") || enabled.contains("queries"))) {
            if (!checkStop(startNs, softBudgetNs, deadlineExceededOrNull)) {
                JsSkillCatalogService.SkillCatalogSnapshot catSnap = allowSyncCatalogRebuild
                        ? catalogOrNull.getOrBuildSnapshot(true)
                        : catalogOrNull.getCachedSnapshotNonBlocking();
                if (catSnap != null) {
                    if (enabled.contains("skills")) {
                        scoreCatalogArray("skills", catSnap.catalog(), queryLower, tokens, hits);
                    }
                    if (enabled.contains("queries")) {
                        scoreCatalogArray("queries", catSnap.queriesCatalog(), queryLower, tokens, hits);
                    }
                }
            } else {
                partialBudgetHit = true;
            }
        }

        hits.sort((a, b) -> Double.compare(b.score(), a.score()));

        // Per-store diversity cap: max ceil(limit/2) (min 2) per store while other stores still have hits.
        int perStoreCap = Math.max(2, (limit + 1) / 2);
        Map<String, Integer> chosenCounts = new LinkedHashMap<>();
        List<RecallHit> selected = new ArrayList<>(limit);
        List<RecallHit> deferred = new ArrayList<>();
        for (RecallHit h : hits) {
            int cur = chosenCounts.getOrDefault(h.store(), 0);
            if (cur < perStoreCap) {
                selected.add(h);
                chosenCounts.put(h.store(), cur + 1);
                if (selected.size() >= limit) break;
            } else {
                deferred.add(h);
            }
        }
        if (selected.size() < limit) {
            for (RecallHit h : deferred) {
                selected.add(h);
                if (selected.size() >= limit) break;
            }
        }

        JsonArray resultsArr = new JsonArray();
        boolean truncated = false;
        int bytes = 128 + echoQuery.getBytes(StandardCharsets.UTF_8).length;
        for (RecallHit h : selected) {
            JsonObject ho = new JsonObject();
            String safeId = h.id().length() > 96 ? h.id().substring(0, 96) : h.id();
            ho.addProperty("store", h.store());
            ho.addProperty("id", safeId);
            ho.addProperty("score", Math.round(h.score() * 10.0) / 10.0);
            ho.addProperty("snippet", h.snippet());
            if (h.meta() != null && h.meta().size() > 0) {
                ho.add("meta", h.meta());
            }
            int eb = COMPACT_GSON.toJson(ho).getBytes(StandardCharsets.UTF_8).length + 2;
            if (bytes + eb > maxBytes && !resultsArr.isEmpty()) {
                truncated = true;
                break;
            }
            if (bytes + eb > maxBytes) {
                ho.remove("meta");
            }
            bytes += eb;
            resultsArr.add(ho);
        }

        JsonObject out = new JsonObject();
        out.addProperty("ok", true);
        out.addProperty("query", echoQuery);
        out.addProperty("total_matched", hits.size());
        out.addProperty("count", resultsArr.size());
        if (truncated || hits.size() > resultsArr.size()) {
            out.addProperty("truncated", true);
        }
        if (partialBudgetHit) {
            out.addProperty("partial_budget", true);
        }
        out.add("results", resultsArr);
        return out;
    }

    private static boolean checkStop(long startNs, long softBudgetNs, BooleanSupplier deadlineOrNull) {
        if ((System.nanoTime() - startNs) >= softBudgetNs) return true;
        return deadlineOrNull != null && deadlineOrNull.getAsBoolean();
    }

    private static Set<String> normalizeStoreSet(Set<String> raw) {
        Set<String> out = new LinkedHashSet<>();
        for (String s : raw) {
            if (s == null) continue;
            String k = s.trim().toLowerCase(Locale.ROOT);
            if (ALL_STORES.contains(k)) out.add(k);
        }
        return out.isEmpty() ? ALL_STORES : out;
    }

    private static double scoreText(String text, String queryLower, List<String> tokens) {
        if (text == null || text.isEmpty()) return 0.0;
        String lower = text.toLowerCase(Locale.ROOT);
        if (queryLower.isEmpty()) return 1.0;
        double score = 0.0;
        if (lower.contains(queryLower)) {
            score += 40.0;
        }
        int matched = 0;
        for (String tok : tokens) {
            if (lower.contains(tok)) {
                matched++;
                score += (tok.length() >= 4 ? 14.0 : 11.0);
            }
        }
        if (matched > 0 && matched == tokens.size() && tokens.size() > 1) {
            score += 18.0;
        }
        return score;
    }

    private static String clampSnippet(String raw) {
        if (raw == null) return "";
        String s = raw.replace('\r', ' ').replace('\n', ' ').trim();
        return s.length() > MAX_SNIPPET_CHARS ? (s.substring(0, MAX_SNIPPET_CHARS - 3) + "...") : s;
    }

    private static void scoreWm(JsonObject wm, String qLower, List<String> tokens, List<RecallHit> out) {
        if (wm == null) return;
        for (Map.Entry<String, JsonElement> e : wm.entrySet()) {
            String key = e.getKey();
            JsonElement val = e.getValue();
            if (val == null || val.isJsonNull()) continue;
            String text = val.isJsonPrimitive() ? val.getAsString() : COMPACT_GSON.toJson(val);
            double s = scoreText(key + " " + text, qLower, tokens);
            if (s > 0.0) {
                out.add(new RecallHit("wm", key, s, clampSnippet(text), null));
            }
        }
    }

    private static void scoreStm(JsonObject stm, String qLower, List<String> tokens, List<RecallHit> out) {
        if (stm == null) return;
        String sum = strOr(stm, "sessionSummary", "");
        if (!sum.isEmpty()) {
            double s = scoreText(sum, qLower, tokens);
            if (s > 0.0) out.add(new RecallHit("stm", "session_summary", s + 4.0, clampSnippet(sum), null));
        }
        if (!stm.has("episodes") || !stm.get("episodes").isJsonArray()) return;
        JsonArray eps = stm.getAsJsonArray("episodes");
        for (int i = eps.size() - 1; i >= 0; i--) {
            JsonElement el = eps.get(i);
            if (el == null || !el.isJsonObject()) continue;
            JsonObject ep = el.getAsJsonObject();
            String text = strOr(ep, "text", "");
            String kind = strOr(ep, "kind", "note");
            double s = scoreText(kind + " " + text, qLower, tokens);
            if (s > 0.0) {
                JsonObject meta = new JsonObject();
                meta.addProperty("kind", kind);
                String ts = strOr(ep, "ts", "");
                if (!ts.isEmpty()) meta.addProperty("ts", ts);
                out.add(new RecallHit("stm", "ep_" + i, s, clampSnippet(text), meta));
            }
        }
    }

    private static void scoreLtm(
            JsonArray ltm,
            String qLower,
            List<String> tokens,
            String normDim,
            boolean hasCoords,
            double x, double y, double z,
            List<RecallHit> out
    ) {
        if (ltm == null) return;
        for (JsonElement el : ltm) {
            if (el == null || !el.isJsonObject()) continue;
            JsonObject obj = el.getAsJsonObject();
            String id = strOr(obj, "id", "");
            String name = strOr(obj, "name", id);
            String type = strOr(obj, "type", "memory");
            String text = strOr(obj, "text", "");
            String tags = obj.has("tags") ? obj.get("tags").toString() : "";
            double s = scoreText(type + " " + name + " " + text + " " + tags, qLower, tokens);
            if (s <= 0.0) continue;
            int imp = obj.has("importance") && obj.get("importance").isJsonPrimitive() ? obj.get("importance").getAsInt() : 3;
            s += imp * 1.5;
            JsonObject meta = new JsonObject();
            meta.addProperty("type", type);
            if (obj.has("hasPos") && obj.get("hasPos").getAsBoolean()) {
                double lx = dblOr(obj, "x", 0.0);
                double ly = dblOr(obj, "y", 64.0);
                double lz = dblOr(obj, "z", 0.0);
                String pDim = strOr(obj, "dimension", "");
                meta.addProperty("pos", Math.round(lx) + "," + Math.round(ly) + "," + Math.round(lz));
                if (!pDim.isEmpty()) meta.addProperty("dim", pDim);
                if (hasCoords && (normDim.isEmpty() || normalizeDimKey(pDim).equals(normDim))) {
                    double d = Math.sqrt((lx - x) * (lx - x) + (ly - y) * (ly - y) + (lz - z) * (lz - z));
                    if (d <= 64.0) s += (1.0 - d / 64.0) * 12.0;
                    meta.addProperty("dist", Math.round(d));
                    meta.addProperty("dir", SceneSensorService.compassFromDelta(lx - x, lz - z));
                }
            }
            out.add(new RecallHit("ltm", name.isEmpty() ? id : name, s, clampSnippet(text), meta));
        }
    }

    private static void scoreDiary(List<String> lines, String qLower, List<String> tokens, List<RecallHit> out) {
        if (lines == null || lines.isEmpty()) return;
        for (int i = lines.size() - 1; i >= 0; i--) {
            String line = lines.get(i);
            double s = scoreText(line, qLower, tokens);
            if (s > 0.0) {
                out.add(new RecallHit("diary", "line_" + (i + 1), s, clampSnippet(line), null));
            }
        }
    }

    private static void scoreWorldMap(
            WorldMapService.RecallMapSnapshot snap,
            String qLower,
            List<String> tokens,
            String normDim,
            boolean hasCoords,
            double x, double y, double z,
            List<RecallHit> out
    ) {
        if (snap == null) return;
        for (JsonElement el : snap.zones()) {
            JsonObject o = el.getAsJsonObject();
            String id = strOr(o, "id", "zone");
            String kind = strOr(o, "kind", "zone");
            String note = strOr(o, "note", "");
            double s = scoreText(id + " " + kind + " " + note, qLower, tokens);
            if (s > 0.0) {
                JsonObject meta = new JsonObject();
                meta.addProperty("kind", kind);
                meta.addProperty("dim", strOr(o, "dimension", ""));
                out.add(new RecallHit("world_map", "zone:" + id, s + 3.0, clampSnippet(note.isEmpty() ? (kind + " zone " + id) : note), meta));
            }
        }
        for (JsonElement el : snap.pois()) {
            JsonObject o = el.getAsJsonObject();
            String id = strOr(o, "id", "poi");
            String kind = strOr(o, "kind", "poi");
            String note = strOr(o, "note", "");
            String metaStr = o.has("meta") ? COMPACT_GSON.toJson(o.get("meta")) : "";
            double s = scoreText(id + " " + kind + " " + note + " " + metaStr, qLower, tokens);
            if (s <= 0.0) continue;
            JsonObject meta = new JsonObject();
            meta.addProperty("kind", kind);
            String pDim = strOr(o, "dimension", "");
            if (o.has("pos") && o.get("pos").isJsonArray() && o.getAsJsonArray("pos").size() >= 3) {
                JsonArray pos = o.getAsJsonArray("pos");
                double px = pos.get(0).getAsDouble();
                double py = pos.get(1).getAsDouble();
                double pz = pos.get(2).getAsDouble();
                meta.addProperty("pos", Math.round(px) + "," + Math.round(py) + "," + Math.round(pz));
                if (hasCoords && (normDim.isEmpty() || normalizeDimKey(pDim).equals(normDim))) {
                    double d = Math.sqrt((px - x) * (px - x) + (py - y) * (py - y) + (pz - z) * (pz - z));
                    if (d <= 96.0) s += (1.0 - d / 96.0) * 10.0;
                    meta.addProperty("dist", Math.round(d));
                    meta.addProperty("dir", SceneSensorService.compassFromDelta(px - x, pz - z));
                }
            }
            out.add(new RecallHit("world_map", "poi:" + id, s, clampSnippet(note.isEmpty() ? (kind + " " + id) : note), meta));
        }
        for (JsonElement el : snap.containers()) {
            JsonObject o = el.getAsJsonObject();
            String key = strOr(o, "key", "container");
            String kind = strOr(o, "kind", "container");
            String itemsStr = o.has("items") ? COMPACT_GSON.toJson(o.get("items")) : "";
            double s = scoreText(key + " " + kind + " " + itemsStr, qLower, tokens);
            if (s <= 0.0) continue;
            JsonObject meta = new JsonObject();
            meta.addProperty("kind", kind);
            out.add(new RecallHit("world_map", "container:" + key, s + 5.0, clampSnippet(kind + " items=" + itemsStr), meta));
        }
    }

    private static void scoreModKnowledge(
            ModKnowledgeService mk,
            String rawQuery,
            String qLower,
            List<String> tokens,
            List<RecallHit> out
    ) {
        JsonArray results = mk.query(rawQuery, "", 12);
        if (results == null) return;
        for (JsonElement el : results) {
            if (el == null || !el.isJsonObject()) continue;
            JsonObject o = el.getAsJsonObject();
            String id = strOr(o, "id", "");
            String summary = strOr(o, "summary", "");
            String factsStr = o.has("facts") ? COMPACT_GSON.toJson(o.get("facts")) : "";
            String caveatsStr = o.has("caveats") ? o.get("caveats").toString() : "";
            double s = scoreText(id + " " + summary + " " + factsStr + " " + caveatsStr, qLower, tokens);
            if (s <= 0.0) s = 8.0; // ModKnowledgeService already matched it.
            if ("verified".equals(strOr(o, "confidence", ""))) s += 8.0;
            JsonObject meta = new JsonObject();
            if (o.has("kind")) meta.add("kind", o.get("kind"));
            if (o.has("confidence")) meta.add("confidence", o.get("confidence"));
            out.add(new RecallHit("mod_knowledge", id, s, clampSnippet(summary.isEmpty() ? factsStr : summary), meta));
        }
    }

    private static void scoreCatalogArray(
            String storeName,
            JsonArray arr,
            String qLower,
            List<String> tokens,
            List<RecallHit> out
    ) {
        if (arr == null) return;
        for (JsonElement el : arr) {
            if (el == null || !el.isJsonObject()) continue;
            JsonObject o = el.getAsJsonObject();
            String mod = strOr(o, "module", "");
            String sum = strOr(o, "summary", "");
            String params = strOr(o, "params", "");
            String provides = strOr(o, "provides", "");
            String tier = strOr(o, "tier", "");
            double s = scoreText(mod + " " + sum + " " + params + " " + provides + " " + tier, qLower, tokens);
            if (s <= 0.0) continue;
            JsonObject meta = new JsonObject();
            if (!params.isEmpty()) meta.addProperty("params", clampSnippet(params));
            if (!tier.isEmpty()) meta.addProperty("tier", tier);
            if (o.has("is_coroutine") && o.get("is_coroutine").getAsBoolean()) {
                meta.addProperty("is_coroutine", true);
            }
            out.add(new RecallHit(storeName, mod, s + 2.0, clampSnippet(sum.isEmpty() ? provides : sum), meta));
        }
    }

    private static String normalizeDimKey(String dim) {
        if (dim == null || dim.isBlank()) return "";
        String d = dim.trim().toLowerCase(Locale.ROOT);
        return d.contains(":") ? d : ("minecraft:" + d);
    }

    private static String strOr(JsonObject obj, String key, String def) {
        return obj != null && obj.has(key) && obj.get(key).isJsonPrimitive() ? obj.get(key).getAsString() : def;
    }

    private static double dblOr(JsonObject obj, String key, double def) {
        return obj != null && obj.has(key) && obj.get(key).isJsonPrimitive() && obj.get(key).getAsJsonPrimitive().isNumber()
                ? obj.get(key).getAsDouble() : def;
    }
}
