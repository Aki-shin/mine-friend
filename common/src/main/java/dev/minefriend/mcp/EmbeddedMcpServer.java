package dev.minefriend.mcp;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.minefriend.Constants;
import dev.minefriend.MineFriendRuntime;
import dev.minefriend.server.StateDiffTracker;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executors;

/**
 * Embedded Streamable HTTP MCP transport & JSON-RPC router delegating schemas, authentication,
 * and tool handlers to focused package classes.
 */
public final class EmbeddedMcpServer {
    private static final String DEFAULT_PROTOCOL_VERSION = "2025-03-26";
    public static final String MOD_VERSION = "3.8.2";
    private static final int MAX_HTTP_BODY_BYTES = 2 * 1024 * 1024;
    private static final int MAX_RPC_BATCH_SIZE = 32;

    private final String bootId = UUID.randomUUID().toString();
    private final MineFriendRuntime runtime;
    private final StateDiffTracker standaloneDiffTracker = new StateDiffTracker();
    private final McpAuthAndSessionGuard guard;
    private final McpWorldAndScriptTools worldTools;
    private final McpMemoryAndConnectionTools memoryTools;
    private HttpServer server;

    public EmbeddedMcpServer(MineFriendRuntime runtime) {
        this.runtime = runtime;
        this.guard = new McpAuthAndSessionGuard(runtime);
        this.worldTools = new McpWorldAndScriptTools(runtime, this.guard, this.standaloneDiffTracker);
        this.memoryTools = new McpMemoryAndConnectionTools(runtime, this.guard);
    }

    public synchronized void start(String host, int port) {
        if (server != null) return;
        try {
            server = HttpServer.create(new InetSocketAddress(host, port), 0);
            server.createContext("/health", this::handleHealth);
            server.createContext("/mcp", this::handleMcp);
            server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
            server.start();
        } catch (IOException e) {
            Constants.LOG.error("Failed to start MineFriend Embedded MCP server on {}:{}", host, port, e);
        }
    }

    public synchronized void stop() {
        if (server != null) {
            server.stop(0);
            server = null;
        }
    }

    synchronized int getBoundPort() {
        return server != null ? server.getAddress().getPort() : -1;
    }

    private void handleHealth(HttpExchange exchange) throws IOException {
        if (!guard.enforceHttpOriginAndHost(exchange, false)) {
            return;
        }
        if ("OPTIONS".equalsIgnoreCase(exchange.getRequestMethod())) {
            exchange.sendResponseHeaders(204, -1);
            exchange.close();
            return;
        }
        JsonObject status = new JsonObject();
        status.addProperty("status", "ok");
        status.addProperty("server", "mine-friend");
        status.addProperty("version", MOD_VERSION);
        status.addProperty("boot_id", bootId);
        boolean worldOpen = false;
        if (runtime != null) {
            worldOpen = runtime.getActiveServer() != null
                    || (runtime.getClientBridge() != null && runtime.getClientBridge().isClientInWorld());
            status.addProperty("companions_loaded", runtime.getServerCompanionManager().getLoadedCompanions().size());
        }
        status.addProperty("world_open", worldOpen);
        McpAuthAndSessionGuard.writeJson(exchange, 200, status);
    }

    private void handleMcp(HttpExchange exchange) throws IOException {
        if (!guard.enforceHttpOriginAndHost(exchange, true)) {
            return;
        }
        exchange.getResponseHeaders().add("Access-Control-Allow-Methods", "GET, POST, DELETE, OPTIONS");
        exchange.getResponseHeaders().add("Access-Control-Allow-Headers", "Content-Type, Accept, Mcp-Session-Id, Authorization");
        exchange.getResponseHeaders().add("Access-Control-Expose-Headers", "Mcp-Session-Id");

        String reqSession = exchange.getRequestHeaders().getFirst("Mcp-Session-Id");
        String sessionId = (reqSession != null && !reqSession.isBlank()) ? reqSession.trim() : null;
        String authHeader = exchange.getRequestHeaders().getFirst("Authorization");
        String bearerToken = extractBearerToken(authHeader);

        String method = exchange.getRequestMethod();
        if ("DELETE".equalsIgnoreCase(method)) {
            if (sessionId != null) {
                guard.removeSessionBinding(sessionId);
            }
            exchange.sendResponseHeaders(204, -1);
            exchange.close();
            return;
        }
        if ("OPTIONS".equalsIgnoreCase(method)) {
            exchange.sendResponseHeaders(204, -1);
            exchange.close();
            return;
        }
        if (!"POST".equalsIgnoreCase(method)) {
            exchange.sendResponseHeaders(405, -1);
            exchange.close();
            return;
        }

        byte[] rawBytes;
        try (InputStream is = exchange.getRequestBody()) {
            rawBytes = readBoundedBody(is, MAX_HTTP_BODY_BYTES);
        }
        if (rawBytes == null) {
            McpAuthAndSessionGuard.writeJson(exchange, 413,
                    McpAuthAndSessionGuard.jsonRpcError(null, -32600, "Request body exceeds 2 MB limit"));
            return;
        }
        String body = new String(rawBytes, StandardCharsets.UTF_8);

        JsonElement parsed;
        try {
            parsed = JsonParser.parseString(body);
        } catch (Exception e) {
            McpAuthAndSessionGuard.writeJson(exchange, 400,
                    McpAuthAndSessionGuard.jsonRpcError(null, -32700, "Parse error: " + e.getMessage()));
            return;
        }

        boolean hasInitialize = containsInitialize(parsed);
        if (hasInitialize) {
            sessionId = UUID.randomUUID().toString();
            guard.registerIssuedSession(sessionId);
        } else if (sessionId != null && !guard.isIssuedSession(sessionId)) {
            JsonElement reqId = extractRpcId(parsed);
            McpAuthAndSessionGuard.writeJson(exchange, 404,
                    McpAuthAndSessionGuard.jsonRpcError(reqId, -32001, "Unknown or expired Mcp-Session-Id; call initialize first."));
            return;
        }
        if (sessionId != null) {
            exchange.getResponseHeaders().set("Mcp-Session-Id", sessionId);
        }

        if (parsed.isJsonArray()) {
            JsonArray batchReq = parsed.getAsJsonArray();
            if (batchReq.size() > MAX_RPC_BATCH_SIZE) {
                McpAuthAndSessionGuard.writeJson(exchange, 400,
                        McpAuthAndSessionGuard.jsonRpcError(null, -32600, "JSON-RPC batch size exceeds limit (32)"));
                return;
            }
            JsonArray responses = new JsonArray();
            for (JsonElement elem : batchReq) {
                if (elem.isJsonObject()) {
                    JsonObject resp = processSingleRpc(elem.getAsJsonObject(), sessionId, bearerToken);
                    if (resp != null) responses.add(resp);
                }
            }
            if (responses.isEmpty()) {
                exchange.sendResponseHeaders(202, -1);
                exchange.close();
            } else {
                McpAuthAndSessionGuard.writeJson(exchange, 200, responses);
            }
            return;
        }

        if (!parsed.isJsonObject()) {
            McpAuthAndSessionGuard.writeJson(exchange, 400,
                    McpAuthAndSessionGuard.jsonRpcError(null, -32600, "Invalid Request"));
            return;
        }

        JsonObject response = processSingleRpc(parsed.getAsJsonObject(), sessionId, bearerToken);
        if (response == null) {
            exchange.sendResponseHeaders(202, -1);
            exchange.close();
        } else {
            McpAuthAndSessionGuard.writeJson(exchange, 200, response);
        }
    }

    private static JsonElement extractRpcId(JsonElement elem) {
        if (elem != null && elem.isJsonObject() && elem.getAsJsonObject().has("id")) {
            return elem.getAsJsonObject().get("id");
        }
        if (elem != null && elem.isJsonArray() && !elem.getAsJsonArray().isEmpty()) {
            JsonElement first = elem.getAsJsonArray().get(0);
            if (first != null && first.isJsonObject() && first.getAsJsonObject().has("id")) {
                return first.getAsJsonObject().get("id");
            }
        }
        return null;
    }

    private static boolean containsInitialize(JsonElement elem) {
        if (elem.isJsonObject()) {
            JsonObject obj = elem.getAsJsonObject();
            return obj.has("method") && obj.get("method").isJsonPrimitive()
                    && "initialize".equals(obj.get("method").getAsString());
        }
        if (elem.isJsonArray()) {
            for (JsonElement item : elem.getAsJsonArray()) {
                if (containsInitialize(item)) return true;
            }
        }
        return false;
    }

    public JsonObject processSingleRpc(JsonObject req) {
        return processSingleRpc(req, null, "");
    }

    public JsonObject processSingleRpc(JsonObject req, String sessionId) {
        return processSingleRpc(req, sessionId, "");
    }

    public JsonObject processSingleRpc(JsonObject req, String sessionId, String bearerToken) {
        McpAuthAndSessionGuard.setRequestBearerToken(bearerToken);
        try {
            return processSingleRpcInternal(req, sessionId);
        } finally {
            McpAuthAndSessionGuard.clearRequestBearerToken();
        }
    }

    private static String extractBearerToken(String authHeader) {
        if (authHeader == null || authHeader.isBlank()) return "";
        String trimmed = authHeader.trim();
        if (trimmed.length() > 7 && trimmed.regionMatches(true, 0, "Bearer ", 0, 7)) {
            return trimmed.substring(7).trim();
        }
        return "";
    }

    private JsonObject processSingleRpcInternal(JsonObject req, String sessionId) {
        JsonElement id = req.get("id");
        boolean isNotification = (id == null || id.isJsonNull());
        String rpcMethod = req.has("method") && !req.get("method").isJsonNull()
                ? req.get("method").getAsString()
                : "";
        JsonObject params = req.has("params") && req.get("params").isJsonObject()
                ? req.getAsJsonObject("params")
                : new JsonObject();

        if (isNotification) {
            return null;
        }

        try {
            return switch (rpcMethod) {
                case "initialize" -> McpAuthAndSessionGuard.jsonRpcResult(id, handleInitialize(params));
                case "ping" -> McpAuthAndSessionGuard.jsonRpcResult(id, new JsonObject());
                case "tools/list" -> McpAuthAndSessionGuard.jsonRpcResult(id, buildToolsListObject());
                case "tools/call" -> McpAuthAndSessionGuard.jsonRpcResult(id, handleToolsCall(sessionId, params));
                case "resources/list" -> McpAuthAndSessionGuard.jsonRpcResult(id, handleResourcesList());
                case "resources/read" -> McpAuthAndSessionGuard.jsonRpcResult(id, memoryTools.handleResourcesRead(sessionId, params));
                case "prompts/list" -> McpAuthAndSessionGuard.jsonRpcResult(id, handlePromptsList());
                case "prompts/get" -> McpAuthAndSessionGuard.jsonRpcResult(id, handlePromptsGet(params));
                default -> McpAuthAndSessionGuard.jsonRpcError(id, -32601, "Method not found: " + rpcMethod);
            };
        } catch (Throwable e) {
            Constants.LOG.warn("Error handling MCP RPC method {}", rpcMethod, e);
            return McpAuthAndSessionGuard.jsonRpcError(id, -32603,
                    e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName());
        }
    }

    private JsonObject handleInitialize(JsonObject params) {
        String requestedVersion = params.has("protocolVersion") && !params.get("protocolVersion").isJsonNull()
                ? params.get("protocolVersion").getAsString()
                : DEFAULT_PROTOCOL_VERSION;

        JsonObject result = new JsonObject();
        result.addProperty("protocolVersion", requestedVersion);

        JsonObject capabilities = new JsonObject();
        JsonObject toolsCap = new JsonObject();
        toolsCap.addProperty("listChanged", true);
        capabilities.add("tools", toolsCap);
        capabilities.add("resources", new JsonObject());
        capabilities.add("prompts", new JsonObject());
        result.add("capabilities", capabilities);

        JsonObject serverInfo = new JsonObject();
        serverInfo.addProperty("name", "mine-friend");
        serverInfo.addProperty("version", MOD_VERSION);
        result.add("serverInfo", serverInfo);
        result.addProperty("instructions",
                "MineFriend v3.8.2 multi-companion MCP platform for Minecraft 1.21.1 (Tabula Rasa kernel + installable/exportable Skill Packs). " +
                "Authenticate or join under a chosen companion nickname (`manage_connection(action='authenticate'|'join_world', companion_name=..., brain_profile='tabula_rasa'|'vanilla-survival', auth_token=..., admin_token=...)`) with an isolated `companions/<key>/` workspace, " +
                "manage hot-reloadable JS modules (`behaviors/*.js`, `skills/*.js`, `projects/*.js`, `queries/*.js`, `motor/`, `cognition/`, `mechanics/`) and Skill Packs via `manage_scripts`, " +
                "drive 20Hz task queues (`enqueue`/`replace_queue`/`clear_queue`) via `activate_behavior`, " +
                "run on-demand read-only spatial queries (`query_world`), inspect/click containers (`inspect_modded_content`), manage ranked/deferred `self_goals`, spatial `world_map`, and cross-loop `emit_signal` wakes (`manage_memory`), observe `state_diff` including `motion` proprioception via `wait_for_event`, " +
                "set overhead status (`set_status`), and communicate via chat (`text`), 3D voice (`voice_text`), or gestures.");
        return result;
    }

    private JsonObject handleResourcesList() {
        JsonArray resources = new JsonArray();
        resources.add(resourceDef("minefriend://api/minefriend.d.ts", "TypeScript API Definitions", "text/plain",
                "Complete API types for motor/*.js, cognition/*.js, mechanics/*.js, skills/*.js, queries/*.js, and behaviors/*.js."));
        resources.add(resourceDef("minefriend://memory/all", "Companion Memory & Diary", "application/json",
                "WM, STM, LTM, waypoints, persona, goals, and recent diary (supports optional ?companion=<key>)."));
        resources.add(resourceDef("minefriend://memory/world_map", "Spatial World Map", "application/json",
                "Structured spatial zones, indexed containers, and POIs (`world_map.json`, supports optional ?companion=<key>)."));
        resources.add(resourceDef("minefriend://memory/mod_knowledge", "Shared Mod Knowledge", "application/json",
                "Instance-shared discovered modded/vanilla mechanics, blocks, items, entities, and caveats (`mod_knowledge.json`)."));
        resources.add(resourceDef("minefriend://state/bottleneck", "PIANO Cognitive Bottleneck", "application/json",
                "Compact cognitive snapshot (supports optional ?companion=<key>)."));
        JsonObject out = new JsonObject();
        out.add("resources", resources);
        return out;
    }

    private JsonObject handlePromptsList() {
        JsonArray prompts = new JsonArray();
        JsonObject p = new JsonObject();
        p.addProperty("name", "companion-loop");
        p.addProperty("description", "Connect under a companion identity, inspect state/memory, and run an event-driven MCP loop.");
        prompts.add(p);
        JsonObject out = new JsonObject();
        out.add("prompts", prompts);
        return out;
    }

    private JsonObject handlePromptsGet(JsonObject params) {
        JsonObject msg = new JsonObject();
        msg.addProperty("role", "user");
        JsonObject content = new JsonObject();
        content.addProperty("type", "text");
        content.addProperty("text",
                "Authenticate or join under a companion nickname (`manage_connection`), " +
                "inspect `manage_memory` and `get_world_snapshot`, stay subscribed via `wait_for_event` (using `state_diff`), " +
                "and manage `skills/`, `projects/`, `behaviors/`, voice, and chat through MCP tools.");
        msg.add("content", content);
        JsonArray messages = new JsonArray();
        messages.add(msg);
        JsonObject res = new JsonObject();
        res.addProperty("description", "MineFriend companion MCP loop");
        res.add("messages", messages);
        return res;
    }

    private JsonObject handleToolsCall(String sessionId, JsonObject params) {
        String name = McpAuthAndSessionGuard.strArg(params, "name", "");
        JsonObject args = params.has("arguments") && params.get("arguments").isJsonObject()
                ? params.getAsJsonObject("arguments")
                : new JsonObject();

        boolean activeTool = !"wait_for_event".equals(name);
        McpAuthAndSessionGuard.setRequestActiveInteraction(activeTool);
        try {
            return switch (name) {
                case "wait_for_event" -> worldTools.callWaitForEvent(sessionId, args);
                case "get_world_snapshot" -> worldTools.callGetWorldSnapshot(sessionId, args);
                case "query_world" -> worldTools.callQueryWorld(sessionId, args);
                case "design_skin" -> worldTools.callDesignSkin(sessionId, args);
                case "activate_behavior" -> worldTools.callActivateBehavior(sessionId, args);
                case "manage_scripts" -> worldTools.callManageScripts(sessionId, args);
                case "send_chat_and_gesture" -> worldTools.callSendChatAndGesture(sessionId, args);
                case "inspect_modded_content" -> worldTools.callInspectModdedContent(sessionId, args);
                case "manage_memory" -> memoryTools.callManageMemory(sessionId, args);
                case "manage_connection" -> memoryTools.callManageConnection(sessionId, args);
                default -> McpAuthAndSessionGuard.toolError("Unknown tool: " + name);
            };
        } catch (Throwable e) {
            return McpAuthAndSessionGuard.toolError(
                    "Tool '" + name + "' failed: " + (e.getMessage() != null ? e.getMessage() : e.toString()));
        } finally {
            McpAuthAndSessionGuard.clearRequestActiveInteraction();
        }
    }

    private static JsonObject resourceDef(String uri, String name, String mimeType, String description) {
        JsonObject r = new JsonObject();
        r.addProperty("uri", uri);
        r.addProperty("name", name);
        r.addProperty("mimeType", mimeType);
        r.addProperty("description", description);
        return r;
    }

    private static byte[] readBoundedBody(InputStream is, int maxBytes) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream(4096);
        byte[] buf = new byte[8192];
        int total = 0;
        int n;
        while ((n = is.read(buf)) >= 0) {
            if (n == 0) continue;
            total += n;
            if (total > maxBytes) {
                return null;
            }
            baos.write(buf, 0, n);
        }
        return baos.toByteArray();
    }

    // ==================== COMPATIBILITY & TEST DELEGATORS ====================

    public static JsonObject buildToolsListObject() {
        return McpToolSchemaRegistry.buildToolsListObject();
    }

    public static String serializeToolsListCompact() {
        return McpToolSchemaRegistry.serializeToolsListCompact();
    }

    static boolean isAllowedHost(String hostHeader, String configuredHost) {
        return McpAuthAndSessionGuard.isAllowedHost(hostHeader, configuredHost);
    }

    static boolean isAllowedOrigin(String origin, boolean loopbackOnly) {
        return McpAuthAndSessionGuard.isAllowedOrigin(origin, loopbackOnly);
    }

    static boolean isAllowedOrigin(String origin, boolean loopbackOnly, List<String> allowedOrigins) {
        return McpAuthAndSessionGuard.isAllowedOrigin(origin, loopbackOnly, allowedOrigins);
    }

    static Path resolveSafeScriptPath(Path base, String rawModule) {
        return McpAuthAndSessionGuard.resolveSafeScriptPath(base, rawModule);
    }
}
