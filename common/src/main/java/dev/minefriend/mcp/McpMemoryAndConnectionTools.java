package dev.minefriend.mcp;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import dev.minefriend.MineFriendRuntime;
import dev.minefriend.brain.DefaultBrainLibrary;
import dev.minefriend.brain.JsBrainEngine;
import dev.minefriend.client.ClientBridge;
import dev.minefriend.config.MineFriendConfig;
import dev.minefriend.events.EventBusQueue;
import dev.minefriend.memory.AgentStateService;
import dev.minefriend.memory.ModKnowledgeService;
import dev.minefriend.memory.WorldMapService;
import dev.minefriend.server.CompanionInstance;
import dev.minefriend.server.CompanionServerPlayer;
import dev.minefriend.server.ServerCompanionManager;
import net.minecraft.server.MinecraftServer;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Handles memory/world_map/signal mutations ({@code manage_memory}),
 * companion authentication/lifecycle/configuration ({@code manage_connection}),
 * and MCP {@code resources/read}.
 */
final class McpMemoryAndConnectionTools {
    private static final Set<String> VALID_SIGNAL_TARGETS = Set.of("brain", "sensory", "coder", "all");
    private static final int MAX_SIGNAL_KIND_LEN = 48;
    private static final int MAX_SIGNAL_TEXT_LEN = 1024;
    private static final int MAX_SIGNAL_META_BYTES = 4096;
    private static final int MAX_EXCLUDE_CURSOR_LEN = 64;

    private final MineFriendRuntime runtime;
    private final McpAuthAndSessionGuard guard;

    McpMemoryAndConnectionTools(MineFriendRuntime runtime, McpAuthAndSessionGuard guard) {
        this.runtime = runtime;
        this.guard = guard;
    }

    private static String requireOptionalString(JsonObject args, String key, String def) {
        if (!args.has(key) || args.get(key).isJsonNull()) {
            return def;
        }
        JsonElement el = args.get(key);
        if (!el.isJsonPrimitive() || !el.getAsJsonPrimitive().isString()) {
            throw new IllegalArgumentException(key + " must be a string for action='emit_signal'.");
        }
        return el.getAsString();
    }

    static JsonObject validateAndBuildSignalData(JsonObject args) {
        String target = requireOptionalString(args, "target", "all").trim().toLowerCase(Locale.ROOT);
        if (target.isEmpty()) target = "all";
        if (!VALID_SIGNAL_TARGETS.contains(target)) {
            throw new IllegalArgumentException("Invalid target for action='emit_signal'. Allowed: brain, sensory, coder, all.");
        }
        String kind = requireOptionalString(args, "kind", "notice").trim();
        if (kind.isEmpty()) kind = "notice";
        if (kind.length() > MAX_SIGNAL_KIND_LEN) {
            throw new IllegalArgumentException("kind exceeds max length (" + MAX_SIGNAL_KIND_LEN + " chars) for action='emit_signal'.");
        }
        String text = requireOptionalString(args, "text", "").trim();
        if (text.isBlank()) {
            throw new IllegalArgumentException("text is required for action='emit_signal'.");
        }
        if (text.length() > MAX_SIGNAL_TEXT_LEN) {
            throw new IllegalArgumentException("text exceeds max length (" + MAX_SIGNAL_TEXT_LEN + " chars) for action='emit_signal'.");
        }
        JsonObject sigData = new JsonObject();
        sigData.addProperty("target", target);
        sigData.addProperty("kind", kind);
        sigData.addProperty("text", text);
        String excludeCursor = requireOptionalString(args, "exclude_cursor", "").trim();
        if (!excludeCursor.isEmpty()) {
            if (excludeCursor.length() > MAX_EXCLUDE_CURSOR_LEN) {
                throw new IllegalArgumentException("exclude_cursor exceeds max length (" + MAX_EXCLUDE_CURSOR_LEN + " chars).");
            }
            sigData.addProperty("exclude_cursor", excludeCursor);
        }
        if (args.has("meta") && !args.get("meta").isJsonNull()) {
            JsonElement metaEl = args.get("meta");
            if (!metaEl.isJsonObject()) {
                throw new IllegalArgumentException("meta must be a JSON object for action='emit_signal'.");
            }
            int metaBytes = McpAuthAndSessionGuard.GSON.toJson(metaEl).getBytes(StandardCharsets.UTF_8).length;
            if (metaBytes > MAX_SIGNAL_META_BYTES) {
                throw new IllegalArgumentException("meta exceeds max size (" + MAX_SIGNAL_META_BYTES + " bytes) for action='emit_signal'.");
            }
            sigData.add("meta", metaEl.getAsJsonObject().deepCopy());
        }
        return sigData;
    }

    JsonObject handleResourcesRead(String sessionId, JsonObject params) throws IOException {
        String rawUri = McpAuthAndSessionGuard.strArg(params, "uri", "");
        String baseUri = rawUri;
        String compQuery = "";
        int qIdx = rawUri.indexOf('?');
        if (qIdx >= 0) {
            baseUri = rawUri.substring(0, qIdx);
            for (String kv : rawUri.substring(qIdx + 1).split("&")) {
                if (kv.startsWith("companion=")) {
                    compQuery = kv.substring("companion=".length());
                }
            }
        }

        JsonObject lookupArgs = new JsonObject();
        if (!compQuery.isBlank()) {
            lookupArgs.addProperty("companion", compQuery);
        }
        CompanionInstance comp = runtime != null ? guard.resolveCompanion(sessionId, lookupArgs, false, true) : null;
        AgentStateService st = comp != null ? comp.getAgentState() : (runtime != null ? runtime.getAgentState() : null);
        WorldMapService wm = comp != null ? comp.getWorldMap() : (runtime != null ? runtime.getWorldMap() : null);
        JsBrainEngine jb = comp != null ? comp.getJsBrain() : (runtime != null ? runtime.getJsBrain() : null);
        Path baseDir = comp != null ? comp.getWorkspaceDir() : (runtime != null && runtime.getConfig() != null ? runtime.getConfig().getBaseDir() : null);

        JsonArray contents = new JsonArray();
        JsonObject item = new JsonObject();
        item.addProperty("uri", rawUri);

        if ("minefriend://api/minefriend.d.ts".equals(baseUri)) {
            Path dts = baseDir != null ? baseDir.resolve("api/minefriend.d.ts") : null;
            String dtsText = (dts != null && Files.exists(dts))
                    ? Files.readString(dts, StandardCharsets.UTF_8)
                    : DefaultBrainLibrary.readBundledResource("api/minefriend.d.ts");
            item.addProperty("mimeType", "text/plain");
            item.addProperty("text", dtsText);
        } else if ("minefriend://memory/all".equals(baseUri) && st != null) {
            item.addProperty("mimeType", "application/json");
            item.addProperty("text", McpAuthAndSessionGuard.GSON.toJson(st.readAll()));
        } else if ("minefriend://memory/world_map".equals(baseUri) && wm != null) {
            item.addProperty("mimeType", "application/json");
            item.addProperty("text", McpAuthAndSessionGuard.GSON.toJson(wm.readAllJson()));
        } else if ("minefriend://memory/mod_knowledge".equals(baseUri)) {
            ModKnowledgeService mk = runtime != null ? runtime.getModKnowledge() : null;
            if (mk == null) throw new IllegalArgumentException("ModKnowledgeService is unavailable.");
            item.addProperty("mimeType", "application/json");
            item.addProperty("text", McpAuthAndSessionGuard.GSON.toJson(mk.readAllJson()));
        } else if ("minefriend://state/bottleneck".equals(baseUri) && st != null) {
            item.addProperty("mimeType", "application/json");
            item.addProperty("text", McpAuthAndSessionGuard.GSON.toJson(guard.buildEnrichedBottleneck(st, jb, 12)));
        } else {
            throw new IllegalArgumentException("Unknown resource URI or unavailable state: " + rawUri);
        }
        contents.add(item);
        JsonObject res = new JsonObject();
        res.add("contents", contents);
        return res;
    }

    JsonObject callManageMemory(String sessionId, JsonObject args) throws Exception {
        guard.ensureRuntime();
        CompanionInstance comp = guard.resolveCompanion(sessionId, args, false, true);
        AgentStateService mem = comp != null ? comp.getAgentState() : runtime.getAgentState();
        if (mem == null) {
            return McpAuthAndSessionGuard.toolError("AgentStateService is unavailable (specify 'companion' or authenticate first).");
        }
        String action = McpAuthAndSessionGuard.strArg(args, "action", "read");

        return switch (action) {
            case "read" -> McpAuthAndSessionGuard.toolTextSuccess(mem.readAll());
            case "save_waypoint" -> {
                String wpName = McpAuthAndSessionGuard.strArg(args, "name", "waypoint");
                String note = McpAuthAndSessionGuard.strArg(args, "text", "");
                double[] coords = resolveCurrentCoords(comp,
                        optDouble(args, "x"), optDouble(args, "y"), optDouble(args, "z"));
                String dim = resolveCurrentDimension(comp, McpAuthAndSessionGuard.strArg(args, "dimension", ""));
                yield McpAuthAndSessionGuard.toolTextSuccess(mem.saveWaypoint(
                        wpName, dim,
                        Double.isNaN(coords[0]) ? 0 : coords[0],
                        Double.isNaN(coords[1]) ? 64 : coords[1],
                        Double.isNaN(coords[2]) ? 0 : coords[2],
                        note
                ));
            }
            case "remove_waypoint" -> McpAuthAndSessionGuard.toolTextSuccess(mem.removeWaypoint(
                    McpAuthAndSessionGuard.strArg(args, "name", "")));
            case "add_fact" -> McpAuthAndSessionGuard.toolTextSuccess(mem.addFactOrGoal(
                    McpAuthAndSessionGuard.strArg(args, "text", "")));
            case "append_diary" -> McpAuthAndSessionGuard.toolTextSuccess(mem.appendDiary(
                    McpAuthAndSessionGuard.strArg(args, "text", "")));
            case "set_persona" -> McpAuthAndSessionGuard.toolTextSuccess(mem.setPersona(
                    McpAuthAndSessionGuard.strArg(args, "text", "")));
            case "add_self_goal" -> McpAuthAndSessionGuard.toolTextSuccess(mem.addSelfGoal(
                    McpAuthAndSessionGuard.strArg(args, "text", "")));
            case "upsert_self_goal" -> McpAuthAndSessionGuard.toolTextSuccess(mem.upsertSelfGoal(
                    McpAuthAndSessionGuard.strArg(args, "id", ""),
                    McpAuthAndSessionGuard.strArg(args, "text", McpAuthAndSessionGuard.strArg(args, "name", "")),
                    McpAuthAndSessionGuard.strArg(args, "priority", "normal"),
                    McpAuthAndSessionGuard.strArg(args, "status", ""),
                    McpAuthAndSessionGuard.strArg(args, "when", ""),
                    McpAuthAndSessionGuard.strArg(args, "blocked_by", "")
            ));
            case "remove_self_goal" -> McpAuthAndSessionGuard.toolTextSuccess(mem.removeSelfGoal(
                    McpAuthAndSessionGuard.strArg(args, "text",
                            McpAuthAndSessionGuard.strArg(args, "name",
                                    McpAuthAndSessionGuard.strArg(args, "id", "")))));
            case "set_self_goals" -> {
                if (args.has("goals") && args.get("goals").isJsonArray()) {
                    yield McpAuthAndSessionGuard.toolTextSuccess(mem.setSelfGoalsStructured(args.getAsJsonArray("goals")));
                }
                List<String> goals = new ArrayList<>();
                if (args.has("tags") && args.get("tags").isJsonArray()) {
                    for (JsonElement el : args.getAsJsonArray("tags")) {
                        if (el.isJsonPrimitive()) goals.add(el.getAsString());
                    }
                } else {
                    String raw = McpAuthAndSessionGuard.strArg(args, "text", "");
                    for (String part : raw.split("[\\r\\n;]+")) {
                        if (!part.isBlank()) goals.add(part.trim());
                    }
                }
                yield McpAuthAndSessionGuard.toolTextSuccess(mem.setSelfGoals(goals));
            }
            case "emit_signal" -> {
                EventBusQueue eb = comp != null ? comp.getEventBus() : runtime.getEventBus();
                if (eb == null) yield McpAuthAndSessionGuard.toolError("EventBusQueue is unavailable.");
                JsonObject sigData;
                try {
                    sigData = validateAndBuildSignalData(args);
                } catch (IllegalArgumentException e) {
                    yield McpAuthAndSessionGuard.toolError(e.getMessage());
                }
                String target = sigData.get("target").getAsString();
                String kind = sigData.get("kind").getAsString();
                String text = sigData.get("text").getAsString();
                var ev = eb.publish("internal_signal", "[" + target + "/" + kind + "] " + text, sigData);
                JsonObject res = new JsonObject();
                res.addProperty("ok", true);
                res.addProperty("event_id", ev.getId());
                res.addProperty("target", target);
                res.addProperty("kind", kind);
                yield McpAuthAndSessionGuard.toolTextSuccess(res);
            }
            case "remove_promise" -> McpAuthAndSessionGuard.toolTextSuccess(mem.removePromise(
                    McpAuthAndSessionGuard.strArg(args, "text", McpAuthAndSessionGuard.strArg(args, "name", ""))));
            case "set_promises" -> {
                List<String> proms = new ArrayList<>();
                if (args.has("tags") && args.get("tags").isJsonArray()) {
                    for (JsonElement el : args.getAsJsonArray("tags")) {
                        if (el.isJsonPrimitive()) proms.add(el.getAsString());
                    }
                } else {
                    String raw = McpAuthAndSessionGuard.strArg(args, "text", "");
                    for (String part : raw.split("[\\r\\n;]+")) {
                        if (!part.isBlank()) proms.add(part.trim());
                    }
                }
                yield McpAuthAndSessionGuard.toolTextSuccess(mem.setPromises(proms));
            }
            case "set_intention" -> {
                String id = McpAuthAndSessionGuard.strArg(args, "name", "");
                String goal = McpAuthAndSessionGuard.strArg(args, "text", "");
                String beh = McpAuthAndSessionGuard.strArg(args, "behavior", "");
                String prom = McpAuthAndSessionGuard.strArg(args, "promise", "");
                JsonObject exp = args.has("expected_delta") && args.get("expected_delta").isJsonObject()
                        ? args.getAsJsonObject("expected_delta") : null;
                mem.setIntentionFromMcp(id, goal, beh, exp, prom);
                yield McpAuthAndSessionGuard.toolTextSuccess(mem.getIntentionCompactJson());
            }
            case "patch_mood", "patch_relationship", "patch_drives", "patch_temperament" -> {
                String rawJson = null;
                if (args.has("meta") && args.get("meta").isJsonObject()) {
                    rawJson = McpAuthAndSessionGuard.GSON.toJson(args.getAsJsonObject("meta"));
                } else {
                    String txt = McpAuthAndSessionGuard.strArg(args, "text", "").trim();
                    if (!txt.isEmpty()) rawJson = txt;
                }
                if (rawJson == null || rawJson.isBlank()) {
                    yield McpAuthAndSessionGuard.toolError("Provide a JSON object in 'meta' for action='" + action + "'.");
                }
                try {
                    String playerArg = McpAuthAndSessionGuard.strArg(args, "player",
                            McpAuthAndSessionGuard.strArg(args, "name", "")).trim();
                    JsonObject res = new JsonObject();
                    res.addProperty("ok", true);
                    switch (action) {
                        case "patch_mood" -> res.add("mood", mem.patchMoodFromJson(rawJson, true));
                        case "patch_relationship" -> {
                            if (!playerArg.isEmpty()) res.addProperty("player", playerArg);
                            res.add("relationship", mem.patchRelationshipFromJson(rawJson, playerArg.isEmpty() ? null : playerArg, true));
                        }
                        case "patch_drives" -> res.add("drives", mem.patchDrivesFromJson(rawJson, true));
                        case "patch_temperament" -> res.add("temperament", mem.patchTemperamentFromJson(rawJson, true));
                    }
                    yield McpAuthAndSessionGuard.toolTextSuccess(res);
                } catch (IllegalArgumentException e) {
                    yield McpAuthAndSessionGuard.toolError(e.getMessage());
                }
            }
            case "store_ltm" -> {
                String ltmType = McpAuthAndSessionGuard.strArg(args, "type", "adventure_memory");
                String name = McpAuthAndSessionGuard.strArg(args, "name", "");
                String text = McpAuthAndSessionGuard.strArg(args, "text", "");
                List<String> tags = new ArrayList<>();
                if (args.has("tags") && args.get("tags").isJsonArray()) {
                    for (JsonElement el : args.getAsJsonArray("tags")) {
                        if (el.isJsonPrimitive()) tags.add(el.getAsString());
                    }
                }
                double rawX = optDouble(args, "x");
                double rawY = optDouble(args, "y");
                double rawZ = optDouble(args, "z");
                Double fx = null, fy = null, fz = null;
                String dim = McpAuthAndSessionGuard.strArg(args, "dimension", "");
                if (!Double.isNaN(rawX) || !Double.isNaN(rawZ) || "place".equals(ltmType)) {
                    double[] coords = resolveCurrentCoords(comp, rawX, rawY, rawZ);
                    if (!Double.isNaN(coords[0]) && !Double.isNaN(coords[2])) {
                        fx = coords[0];
                        fy = Double.isNaN(coords[1]) ? 64.0 : coords[1];
                        fz = coords[2];
                        dim = resolveCurrentDimension(comp, dim);
                    }
                }
                Double rad = args.has("radius") && !args.get("radius").isJsonNull() ? args.get("radius").getAsDouble() : null;
                Integer imp = args.has("importance") && !args.get("importance").isJsonNull() ? args.get("importance").getAsInt() : null;
                yield McpAuthAndSessionGuard.toolTextSuccess(mem.storeLtm(ltmType, name, text, tags, dim, fx, fy, fz, rad, imp));
            }
            case "query_ltm" -> {
                String query = McpAuthAndSessionGuard.strArg(args, "query", McpAuthAndSessionGuard.strArg(args, "text", ""));
                int limit = McpAuthAndSessionGuard.intArg(args, "limit", 10);
                double[] coords = resolveCurrentCoords(comp, Double.NaN, Double.NaN, Double.NaN);
                String dim = resolveCurrentDimension(comp, "");
                JsonObject res = new JsonObject();
                res.add("results", mem.queryLtm(query, dim, coords[0], coords[1], coords[2], limit));
                yield McpAuthAndSessionGuard.toolTextSuccess(res);
            }
            case "recall" -> {
                String query = McpAuthAndSessionGuard.strArg(args, "query", McpAuthAndSessionGuard.strArg(args, "text", ""));
                int limit = McpAuthAndSessionGuard.intArg(args, "limit", 10);
                java.util.Set<String> sources = null;
                if (args.has("sources") && args.get("sources").isJsonArray()) {
                    sources = new java.util.LinkedHashSet<>();
                    for (JsonElement el : args.getAsJsonArray("sources")) {
                        if (el != null && el.isJsonPrimitive()) sources.add(el.getAsString());
                    }
                }
                double[] coords = resolveCurrentCoords(comp, Double.NaN, Double.NaN, Double.NaN);
                String dim = resolveCurrentDimension(comp, "");
                WorldMapService wm = comp != null ? comp.getWorldMap() : runtime.getWorldMap();
                JsBrainEngine jb = comp != null ? comp.getJsBrain() : runtime.getJsBrain();
                JsonObject res = dev.minefriend.memory.MemoryRecallService.recall(
                        query,
                        limit,
                        sources,
                        dev.minefriend.memory.MemoryRecallService.MCP_MAX_BYTES,
                        0L,
                        null,
                        dim,
                        coords[0], coords[1], coords[2],
                        mem,
                        wm,
                        runtime.getModKnowledge(),
                        jb != null ? jb.getSkillCatalogService() : null,
                        true
                );
                yield McpAuthAndSessionGuard.toolTextSuccess(res);
            }
            case "summarize_stm" -> {
                String summary = McpAuthAndSessionGuard.strArg(args, "text", "");
                int keep = McpAuthAndSessionGuard.intArg(args, "keep_recent", 8);
                yield McpAuthAndSessionGuard.toolTextSuccess(mem.summarizeOlderStm(summary, keep));
            }
            case "read_map" -> {
                WorldMapService wm = comp != null ? comp.getWorldMap() : runtime.getWorldMap();
                if (wm == null) yield McpAuthAndSessionGuard.toolError("WorldMapService is unavailable.");
                yield McpAuthAndSessionGuard.toolTextSuccess(wm.readAllJson());
            }
            case "upsert_zone" -> {
                WorldMapService wm = comp != null ? comp.getWorldMap() : runtime.getWorldMap();
                if (wm == null) yield McpAuthAndSessionGuard.toolError("WorldMapService is unavailable.");
                String zoneId = McpAuthAndSessionGuard.strArg(args, "id", McpAuthAndSessionGuard.strArg(args, "name", ""));
                String kind = McpAuthAndSessionGuard.strArg(args, "kind", "zone");
                String dim = resolveCurrentDimension(comp, McpAuthAndSessionGuard.strArg(args, "dimension", ""));
                int[] min = readIntArray3(args.get("min"));
                int[] max = readIntArray3(args.get("max"));
                if ((min == null || max == null) && (args.has("x") || args.has("z"))) {
                    double[] coords = resolveCurrentCoords(comp, optDouble(args, "x"), optDouble(args, "y"), optDouble(args, "z"));
                    int cx = (int) Math.floor(Double.isNaN(coords[0]) ? 0 : coords[0]);
                    int cy = (int) Math.floor(Double.isNaN(coords[1]) ? 64 : coords[1]);
                    int cz = (int) Math.floor(Double.isNaN(coords[2]) ? 0 : coords[2]);
                    int rad = Math.max(1, McpAuthAndSessionGuard.intArg(args, "radius", 8));
                    min = new int[]{cx - rad, cy - 2, cz - rad};
                    max = new int[]{cx + rad, cy + 8, cz + rad};
                }
                if (min == null || max == null) {
                    yield McpAuthAndSessionGuard.toolError("min [x,y,z] and max [x,y,z] (or x/y/z/radius) are required for action='upsert_zone'.");
                }
                boolean isProt = McpAuthAndSessionGuard.boolArg(args, "protected", true);
                boolean shared = McpAuthAndSessionGuard.boolArg(args, "shared", isProt);
                int[] entrance = readIntArray3(args.get("entrance"));
                String note = McpAuthAndSessionGuard.strArg(args, "text", "");
                JsonObject saved = wm.upsertZone(zoneId, kind, dim, min[0], min[1], min[2], max[0], max[1], max[2], isProt, entrance, note, shared);
                JsonObject res = new JsonObject();
                res.addProperty("ok", true);
                res.add("zone", saved);
                res.add("summary", wm.readSummaryJson());
                yield McpAuthAndSessionGuard.toolTextSuccess(res);
            }
            case "upsert_poi" -> {
                WorldMapService wm = comp != null ? comp.getWorldMap() : runtime.getWorldMap();
                if (wm == null) yield McpAuthAndSessionGuard.toolError("WorldMapService is unavailable.");
                String poiId = McpAuthAndSessionGuard.strArg(args, "id", McpAuthAndSessionGuard.strArg(args, "name", ""));
                String kind = McpAuthAndSessionGuard.strArg(args, "kind", McpAuthAndSessionGuard.strArg(args, "type", "poi"));
                String dim = resolveCurrentDimension(comp, McpAuthAndSessionGuard.strArg(args, "dimension", ""));
                double[] coords = resolveCurrentCoords(comp, optDouble(args, "x"), optDouble(args, "y"), optDouble(args, "z"));
                int px = (int) Math.floor(Double.isNaN(coords[0]) ? 0 : coords[0]);
                int py = (int) Math.floor(Double.isNaN(coords[1]) ? 64 : coords[1]);
                int pz = (int) Math.floor(Double.isNaN(coords[2]) ? 0 : coords[2]);
                String note = McpAuthAndSessionGuard.strArg(args, "text", "");
                JsonObject meta = args.has("meta") && args.get("meta").isJsonObject() ? args.getAsJsonObject("meta") : null;
                boolean depleted = McpAuthAndSessionGuard.boolArg(args, "depleted", false);
                boolean shared = McpAuthAndSessionGuard.boolArg(args, "shared", false);
                JsonObject saved = wm.upsertPoi(poiId, kind, dim, px, py, pz, note, meta, depleted, shared);
                JsonObject res = new JsonObject();
                res.addProperty("ok", true);
                res.add("poi", saved);
                res.add("summary", wm.readSummaryJson());
                yield McpAuthAndSessionGuard.toolTextSuccess(res);
            }
            case "remove_map_entry" -> {
                WorldMapService wm = comp != null ? comp.getWorldMap() : runtime.getWorldMap();
                if (wm == null) yield McpAuthAndSessionGuard.toolError("WorldMapService is unavailable.");
                String cat = McpAuthAndSessionGuard.strArg(args, "kind", McpAuthAndSessionGuard.strArg(args, "type", ""));
                String idOrKey = McpAuthAndSessionGuard.strArg(args, "id",
                        McpAuthAndSessionGuard.strArg(args, "name", McpAuthAndSessionGuard.strArg(args, "text", "")));
                if (idOrKey.isBlank()) {
                    yield McpAuthAndSessionGuard.toolError("id (or name) is required for action='remove_map_entry'.");
                }
                Boolean sharedOnly = args.has("shared") && args.get("shared").isJsonPrimitive()
                        ? args.get("shared").getAsBoolean() : null;
                boolean removed = wm.removeEntry(cat, idOrKey, sharedOnly);
                JsonObject res = new JsonObject();
                res.addProperty("ok", true);
                res.addProperty("removed", removed);
                res.add("summary", wm.readSummaryJson());
                yield McpAuthAndSessionGuard.toolTextSuccess(res);
            }
            case "upsert_knowledge" -> {
                ModKnowledgeService mk = runtime.getModKnowledge();
                if (mk == null) yield McpAuthAndSessionGuard.toolError("ModKnowledgeService is unavailable.");
                String id = McpAuthAndSessionGuard.strArg(args, "id", McpAuthAndSessionGuard.strArg(args, "name", ""));
                if (id.isBlank()) {
                    yield McpAuthAndSessionGuard.toolError("id (or name) is required for action='upsert_knowledge'.");
                }
                JsonObject patch = new JsonObject();
                String kind = McpAuthAndSessionGuard.strArg(args, "kind", "");
                if (!kind.isBlank()) patch.addProperty("kind", kind);
                String summary = McpAuthAndSessionGuard.strArg(args, "summary", McpAuthAndSessionGuard.strArg(args, "text", ""));
                if (args.has("summary") || args.has("text")) patch.addProperty("summary", summary);
                String confidence = McpAuthAndSessionGuard.strArg(args, "confidence", "");
                if (!confidence.isBlank()) patch.addProperty("confidence", confidence);
                if (args.has("tags") && args.get("tags").isJsonArray()) patch.add("tags", args.getAsJsonArray("tags"));
                if (args.has("caveats") && args.get("caveats").isJsonArray()) patch.add("caveats", args.getAsJsonArray("caveats"));
                if (args.has("facts") && args.get("facts").isJsonObject()) {
                    patch.add("facts", args.getAsJsonObject("facts"));
                } else if (args.has("meta") && args.get("meta").isJsonObject()) {
                    patch.add("facts", args.getAsJsonObject("meta"));
                }
                if (args.has("replace_facts") && args.get("replace_facts").isJsonPrimitive()) {
                    patch.addProperty("replace_facts", args.get("replace_facts").getAsBoolean());
                }
                String actor = comp != null ? comp.getDisplayName() : "standalone";
                try {
                    JsonObject entry = mk.upsert(id, patch, actor);
                    JsonObject res = new JsonObject();
                    res.addProperty("ok", true);
                    res.add("entry", entry);
                    yield McpAuthAndSessionGuard.toolTextSuccess(res);
                } catch (IllegalArgumentException e) {
                    yield McpAuthAndSessionGuard.toolError(e.getMessage());
                }
            }
            case "query_knowledge" -> {
                ModKnowledgeService mk = runtime.getModKnowledge();
                if (mk == null) yield McpAuthAndSessionGuard.toolError("ModKnowledgeService is unavailable.");
                String id = McpAuthAndSessionGuard.strArg(args, "id",
                        McpAuthAndSessionGuard.strArg(args, "name", "")).trim();
                String query = McpAuthAndSessionGuard.strArg(args, "query", McpAuthAndSessionGuard.strArg(args, "text", ""));
                String kindOrTag = McpAuthAndSessionGuard.strArg(args, "kind", "");
                int limit = McpAuthAndSessionGuard.intArg(args, "limit", 8);
                JsonObject res = new JsonObject();
                res.addProperty("ok", true);
                if (!id.isEmpty() && query.isBlank()) {
                    JsonObject entry = mk.get(id);
                    if (entry != null) {
                        res.add("entry", entry);
                    } else {
                        res.add("entry", com.google.gson.JsonNull.INSTANCE);
                    }
                } else {
                    JsonArray results = mk.query(query, kindOrTag, limit);
                    res.addProperty("count", results.size());
                    res.add("results", results);
                }
                yield McpAuthAndSessionGuard.toolTextSuccess(res);
            }
            case "remove_knowledge" -> {
                ModKnowledgeService mk = runtime.getModKnowledge();
                if (mk == null) yield McpAuthAndSessionGuard.toolError("ModKnowledgeService is unavailable.");
                String id = McpAuthAndSessionGuard.strArg(args, "id", McpAuthAndSessionGuard.strArg(args, "name", ""));
                if (id.isBlank()) {
                    yield McpAuthAndSessionGuard.toolError("id (or name) is required for action='remove_knowledge'.");
                }
                JsonObject res = new JsonObject();
                res.addProperty("ok", true);
                res.addProperty("removed", mk.remove(id));
                res.addProperty("total", mk.size());
                yield McpAuthAndSessionGuard.toolTextSuccess(res);
            }
            default -> McpAuthAndSessionGuard.toolError("Unsupported manage_memory action: " + action);
        };
    }

    static String checkRestrictedConnectionArgs(JsonObject args) {
        if (args == null) return null;
        if (args.has("allow_slash_commands") && !args.get("allow_slash_commands").isJsonNull()) {
            return "allow_slash_commands cannot be modified via MCP; edit mine-friend/config.json manually on the server.";
        }
        if (args.has("default_game_mode") && !args.get("default_game_mode").isJsonNull()) {
            return "default_game_mode cannot be modified via MCP; use /minefriend gamemode as an operator or edit mine-friend/config.json on the server.";
        }
        if ((args.has("mcp_max_wait_sec") && !args.get("mcp_max_wait_sec").isJsonNull())
                || (args.has("mcpMaxWaitSec") && !args.get("mcpMaxWaitSec").isJsonNull())) {
            return "mcp_max_wait_sec cannot be modified via MCP; edit mine-friend/config.json manually on the server.";
        }
        if ((args.has("context_pressure_bytes") && !args.get("context_pressure_bytes").isJsonNull())
                || (args.has("contextPressureBytes") && !args.get("contextPressureBytes").isJsonNull())) {
            return "context_pressure_bytes cannot be modified via MCP; edit mine-friend/config.json manually on the server.";
        }
        if ((args.has("context_pressure_wakeups") && !args.get("context_pressure_wakeups").isJsonNull())
                || (args.has("contextPressureWakeups") && !args.get("contextPressureWakeups").isJsonNull())) {
            return "context_pressure_wakeups cannot be modified via MCP; edit mine-friend/config.json manually on the server.";
        }
        return null;
    }

    JsonObject callManageConnection(String sessionId, JsonObject args) throws Exception {
        String restrictedErr = checkRestrictedConnectionArgs(args);
        if (restrictedErr != null) {
            return McpAuthAndSessionGuard.toolError(restrictedErr);
        }
        if (runtime == null || runtime.getConfig() == null) {
            JsonObject mock = new JsonObject();
            mock.addProperty("ok", true);
            mock.addProperty("mode", "standalone_test");
            return McpAuthAndSessionGuard.toolTextSuccess(mock);
        }

        String action = McpAuthAndSessionGuard.strArg(args, "action", "status");
        MineFriendConfig rootCfg = runtime.getConfig();

        if ("list_companions".equals(action)) {
            if (rootCfg.isAuthEnforced() && !McpAuthAndSessionGuard.isValidAdminToken(rootCfg, args)) {
                CompanionInstance caller = null;
                try {
                    caller = guard.resolveCompanion(sessionId, args, false, true);
                } catch (RuntimeException ignored) {
                    caller = null;
                }
                if (caller == null) {
                    return McpAuthAndSessionGuard.toolError("admin_token or valid companion auth_token is required for action='list_companions' when network auth is enforced.");
                }
                JsonArray single = new JsonArray();
                for (JsonElement el : runtime.getServerCompanionManager().listKnownCompanionSummaries()) {
                    if (el.isJsonObject()
                            && el.getAsJsonObject().has("companion_key")
                            && caller.getKey().equals(el.getAsJsonObject().get("companion_key").getAsString())) {
                        single.add(el.getAsJsonObject());
                    }
                }
                JsonObject res = new JsonObject();
                res.addProperty("ok", true);
                res.addProperty("auth_enforced", true);
                res.addProperty("scoped_to_caller", true);
                res.addProperty("count", single.size());
                res.add("companions", single);
                return McpAuthAndSessionGuard.toolTextSuccess(res);
            }
            JsonArray list = runtime.getServerCompanionManager().listKnownCompanionSummaries();
            JsonObject res = new JsonObject();
            res.addProperty("ok", true);
            res.addProperty("auth_enforced", rootCfg.isAuthEnforced());
            res.addProperty("count", list.size());
            res.add("companions", list);
            return McpAuthAndSessionGuard.toolTextSuccess(res);
        }

        if ("authenticate".equals(action)) {
            String compName = McpAuthAndSessionGuard.strArg(args, "companion_name",
                    McpAuthAndSessionGuard.strArg(args, "companion", "")).trim();
            if (compName.isBlank()) {
                return McpAuthAndSessionGuard.toolError("companion_name (or companion) is required for action='authenticate'.");
            }
            McpAuthAndSessionGuard.ResolvedAuthResult authRes = guard.resolveCompanionDetailed(sessionId, args, true, false);
            CompanionInstance inst = authRes.companion();
            applyCommonConfigArgs(inst.getConfig(), args);

            JsonObject out = new JsonObject();
            out.addProperty("ok", true);
            out.addProperty("companion_key", inst.getKey());
            out.addProperty("companion_name", inst.getDisplayName());
            out.addProperty("brain_profile", inst.getConfig().getBrainProfile());
            out.addProperty("newly_created", authRes.createdNow());
            out.addProperty("joined", inst.isJoinedInSession());
            out.addProperty("alive", inst.hasLivingCompanion());
            out.addProperty("awaiting_respawn", inst.isAwaitingRespawn());
            out.addProperty("workspace_dir", inst.getWorkspaceDir().toAbsolutePath().toString());
            out.addProperty("auth_token", inst.getAuthToken());
            return McpAuthAndSessionGuard.toolTextSuccess(out);
        }

        if ("set_status".equals(action)) {
            CompanionInstance inst = guard.resolveCompanion(sessionId, args, false, false);
            inst.setCustomStatus(McpAuthAndSessionGuard.strArg(args, "status_label", ""),
                    McpAuthAndSessionGuard.intArg(args, "status_ttl_sec", 30));
            var oh = inst.resolveOverheadStatus(runtime.isCompanionSpeaking(inst));
            JsonObject out = new JsonObject();
            out.addProperty("ok", true);
            out.addProperty("companion", inst.getDisplayName());
            JsonObject ohJson = new JsonObject();
            ohJson.addProperty("kind", oh.kind());
            ohJson.addProperty("text", oh.text());
            out.add("overhead_status", ohJson);
            return McpAuthAndSessionGuard.toolTextSuccess(out);
        }

        if ("join_world".equals(action)) {
            McpAuthAndSessionGuard.ResolvedAuthResult authRes = guard.resolveCompanionDetailed(sessionId, args, true, false);
            CompanionInstance inst = authRes.companion();
            applyCommonConfigArgs(inst.getConfig(), args);
            String compName = McpAuthAndSessionGuard.strArg(args, "companion_name",
                    McpAuthAndSessionGuard.strArg(args, "companion", inst.getDisplayName())).trim();
            if (rootCfg.isAuthEnforced() && !McpAuthAndSessionGuard.isValidAdminToken(rootCfg, args)) {
                String clamped = compName.length() > 16 ? compName.substring(0, 16) : compName;
                if (!ServerCompanionManager.normalizeKey(clamped).equals(inst.getKey())) {
                    return McpAuthAndSessionGuard.toolError("Cannot join under another companion identity without admin_token when network auth is enforced.");
                }
            }
            boolean slim = McpAuthAndSessionGuard.boolArg(args, "slim_arms", inst.getConfig().isLastSlimArms());
            String mojangSkin = McpAuthAndSessionGuard.strArg(args, "mojang_skin_from", "");
            JsonObject res = runtime.joinAsIdentity(inst, compName, slim, mojangSkin);
            if (authRes.createdNow() || !rootCfg.isAuthEnforced()) {
                res.addProperty("auth_token", inst.getAuthToken());
            }
            res.addProperty("brain_profile", inst.getConfig().getBrainProfile());
            res.addProperty("newly_created", authRes.createdNow());
            return McpAuthAndSessionGuard.toolTextSuccess(res);
        }

        if ("connect".equals(action)) {
            if (rootCfg.isAuthEnforced() && !McpAuthAndSessionGuard.isValidAdminToken(rootCfg, args)) {
                return McpAuthAndSessionGuard.toolError("Valid admin_token is required for action='connect' when network auth is enforced.");
            }
            applyCommonConfigArgs(rootCfg, args);
            String host = McpAuthAndSessionGuard.strArg(args, "host", "127.0.0.1");
            int port = McpAuthAndSessionGuard.intArg(args, "port", 25565);
            boolean isLan = McpAuthAndSessionGuard.boolArg(args, "is_lan", true);
            return McpAuthAndSessionGuard.toolTextSuccess(runtime.connectToServer(host, port, isLan));
        }

        CompanionInstance comp = guard.resolveCompanion(sessionId, args, false, true);
        MineFriendConfig targetCfg = comp != null ? comp.getConfig() : rootCfg;
        applyCommonConfigArgs(targetCfg, args);
        if (args.has("friend_username") && !args.get("friend_username").isJsonNull()) {
            AgentStateService targetState = comp != null ? comp.getAgentState() : runtime.getAgentState();
            if (targetState != null) {
                targetState.setPrimaryFriendName(targetCfg.getFriendUsername());
            }
        }

        return switch (action) {
            case "respawn_companion" -> {
                if (comp == null) yield McpAuthAndSessionGuard.toolError("No companion selected for respawn_companion.");
                yield McpAuthAndSessionGuard.toolTextSuccess(runtime.respawnCompanion(comp));
            }
            case "leave_world" -> {
                if (comp == null) yield McpAuthAndSessionGuard.toolError("No companion selected for leave_world.");
                yield McpAuthAndSessionGuard.toolTextSuccess(runtime.leaveWorld(comp));
            }
            case "clear_events" -> {
                EventBusQueue eb = comp != null ? comp.getEventBus() : runtime.getEventBus();
                eb.clearAllEvents();
                JsonObject ok = new JsonObject();
                ok.addProperty("ok", true);
                yield McpAuthAndSessionGuard.toolTextSuccess(ok);
            }
            case "disconnect" -> {
                if (comp != null && runtime.getActiveServer() != null) {
                    yield McpAuthAndSessionGuard.toolTextSuccess(runtime.leaveWorld(comp));
                }
                yield McpAuthAndSessionGuard.toolTextSuccess(runtime.disconnectFromWorld());
            }
            case "configure", "status" -> {
                JsonObject s = new JsonObject();
                boolean spServerOpen = runtime.getActiveServer() != null;
                s.addProperty("version", EmbeddedMcpServer.MOD_VERSION);
                s.addProperty("mode", spServerOpen ? "singleplayer_or_local_server" : "standalone_client");
                s.addProperty("local_server_running", spServerOpen);
                s.addProperty("auth_enforced", rootCfg.isAuthEnforced());
                s.addProperty("allow_slash_commands", targetCfg.isAllowSlashCommands());
                s.addProperty("default_game_mode", targetCfg.getDefaultGameMode());
                s.addProperty("show_overhead_status", targetCfg.isShowOverheadStatus());
                s.addProperty("auto_rejoin_on_server_start", targetCfg.isAutoRejoinOnServerStart());
                if (comp != null) {
                    s.add("presence", comp.getPresenceStatusJson());
                    var oh = comp.resolveOverheadStatus(runtime.isCompanionSpeaking(comp));
                    JsonObject ohJson = new JsonObject();
                    ohJson.addProperty("kind", oh.kind());
                    ohJson.addProperty("text", oh.text());
                    s.add("overhead_status", ohJson);
                } else {
                    JsonObject emptyPres = new JsonObject();
                    emptyPres.addProperty("joined", false);
                    emptyPres.addProperty("alive", false);
                    emptyPres.addProperty("awaiting_respawn", false);
                    s.add("presence", emptyPres);
                }
                JsonArray known = runtime.getServerCompanionManager().listKnownCompanionSummaries();
                if (rootCfg.isAuthEnforced() && !McpAuthAndSessionGuard.isValidAdminToken(rootCfg, args)) {
                    JsonArray scoped = new JsonArray();
                    if (comp != null) {
                        for (JsonElement el : known) {
                            if (el.isJsonObject()
                                    && el.getAsJsonObject().has("companion_key")
                                    && comp.getKey().equals(el.getAsJsonObject().get("companion_key").getAsString())) {
                                scoped.add(el.getAsJsonObject());
                            }
                        }
                    }
                    s.add("known_companions", scoped);
                } else {
                    s.add("known_companions", known);
                }
                s.addProperty("friend_username", targetCfg.getFriendUsername());
                s.add("voice", runtime.getVoiceStatusJson(comp));
                JsBrainEngine jb = comp != null ? comp.getJsBrain() : runtime.getJsBrain();
                if (jb != null) {
                    s.add("brain", jb.getStatusJson());
                }
                ClientBridge cb = runtime.getClientBridge();
                if (cb != null) {
                    cb.populateClientStatus(s);
                }
                yield McpAuthAndSessionGuard.toolTextSuccess(s);
            }
            default -> McpAuthAndSessionGuard.toolError("Unsupported manage_connection action: " + action);
        };
    }

    private static void applyCommonConfigArgs(MineFriendConfig cfg, JsonObject args) {
        if (cfg == null) return;
        if (args.has("friend_username") && !args.get("friend_username").isJsonNull()) {
            cfg.setFriendUsername(args.get("friend_username").getAsString());
        }
        if (args.has("voice_hear_distance") && !args.get("voice_hear_distance").isJsonNull()) {
            cfg.setVoiceHearDistance(args.get("voice_hear_distance").getAsDouble());
        }
        if (args.has("voice_silence_ms") && !args.get("voice_silence_ms").isJsonNull()) {
            cfg.setVoiceSilenceMs(args.get("voice_silence_ms").getAsInt());
        }
        if (args.has("mute_listen_while_speaking") && !args.get("mute_listen_while_speaking").isJsonNull()) {
            cfg.setMuteListenWhileSpeaking(args.get("mute_listen_while_speaking").getAsBoolean());
        }
        if (args.has("background_fps") && !args.get("background_fps").isJsonNull()) {
            cfg.setBackgroundFpsLimit(args.get("background_fps").getAsInt());
        }
        if (args.has("show_overhead_status") && !args.get("show_overhead_status").isJsonNull()) {
            cfg.setShowOverheadStatus(args.get("show_overhead_status").getAsBoolean());
        }
        if (args.has("auto_rejoin_on_server_start") && !args.get("auto_rejoin_on_server_start").isJsonNull()) {
            cfg.setAutoRejoinOnServerStart(args.get("auto_rejoin_on_server_start").getAsBoolean());
        }
    }

    private static int[] readIntArray3(JsonElement el) {
        if (el == null || !el.isJsonArray()) return null;
        JsonArray arr = el.getAsJsonArray();
        if (arr.size() < 3) return null;
        try {
            return new int[]{
                    (int) Math.floor(arr.get(0).getAsDouble()),
                    (int) Math.floor(arr.get(1).getAsDouble()),
                    (int) Math.floor(arr.get(2).getAsDouble())
            };
        } catch (Exception e) {
            return null;
        }
    }

    private static double optDouble(JsonObject args, String key) {
        return args.has(key) && !args.get(key).isJsonNull() ? args.get(key).getAsDouble() : Double.NaN;
    }

    private double[] resolveCurrentCoords(CompanionInstance comp, double x, double y, double z) {
        if (!Double.isNaN(x) && !Double.isNaN(y) && !Double.isNaN(z)) {
            return new double[]{x, y, z};
        }
        MinecraftServer srv = runtime.getActiveServer();
        if (srv != null && comp != null && comp.hasLivingCompanion()) {
            CompanionServerPlayer bot = comp.getCompanion();
            if (Double.isNaN(x)) x = bot.getX();
            if (Double.isNaN(y)) y = bot.getY();
            if (Double.isNaN(z)) z = bot.getZ();
            return new double[]{x, y, z};
        }
        ClientBridge cb = runtime.getClientBridge();
        if (cb != null) {
            double[] posHolder = cb.getClientPlayerCoordsOrNull();
            if (posHolder != null) {
                if (Double.isNaN(x)) x = posHolder[0];
                if (Double.isNaN(y)) y = posHolder[1];
                if (Double.isNaN(z)) z = posHolder[2];
            }
        }
        return new double[]{x, y, z};
    }

    private String resolveCurrentDimension(CompanionInstance comp, String dim) {
        if (dim != null && !dim.isBlank()) return dim;
        MinecraftServer srv = runtime.getActiveServer();
        if (srv != null && comp != null && comp.hasLivingCompanion()) {
            return comp.getCompanion().serverLevel().dimension().location().toString();
        }
        ClientBridge cb = runtime.getClientBridge();
        if (cb != null) {
            return cb.getClientDimensionOrDefault("minecraft:overworld");
        }
        return "minecraft:overworld";
    }
}
