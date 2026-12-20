package dev.minefriend.mcp;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.sun.net.httpserver.HttpExchange;
import dev.minefriend.MineFriendRuntime;
import dev.minefriend.brain.JsBrainEngine;
import dev.minefriend.config.MineFriendConfig;
import dev.minefriend.memory.AgentStateService;
import dev.minefriend.server.CompanionInstance;
import dev.minefriend.server.ServerCompanionManager;

import java.io.IOException;
import java.io.OutputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Shared authentication, session binding, Origin/Host/path validation, and JSON response helpers
 * shared across MCP HTTP handling and both MCP tool delegates.
 */
final class McpAuthAndSessionGuard {
    static final Gson GSON = new GsonBuilder().serializeNulls().create();
    private static final int MAX_SESSIONS = 256;

    record SessionBinding(String companionKey, String authToken) {}
    record ResolvedAuthResult(CompanionInstance companion, boolean createdNow) {}

    private static final ThreadLocal<String> REQUEST_BEARER_TOKEN = new ThreadLocal<>();
    private static final ThreadLocal<Boolean> REQUEST_ACTIVE_INTERACTION = new ThreadLocal<>();

    static void setRequestActiveInteraction(boolean active) {
        if (active) {
            REQUEST_ACTIVE_INTERACTION.set(Boolean.TRUE);
        } else {
            REQUEST_ACTIVE_INTERACTION.remove();
        }
    }

    static void clearRequestActiveInteraction() {
        REQUEST_ACTIVE_INTERACTION.remove();
    }

    static void setRequestBearerToken(String token) {
        if (token == null || token.isBlank()) {
            REQUEST_BEARER_TOKEN.remove();
        } else {
            REQUEST_BEARER_TOKEN.set(token.trim());
        }
    }

    static void clearRequestBearerToken() {
        REQUEST_BEARER_TOKEN.remove();
    }

    static String getRequestBearerToken() {
        String t = REQUEST_BEARER_TOKEN.get();
        return t == null ? "" : t;
    }

    private final MineFriendRuntime runtime;
    private final Map<String, Boolean> issuedSessions = new LinkedHashMap<>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Boolean> eldest) {
            return size() > MAX_SESSIONS;
        }
    };
    private final Map<String, SessionBinding> sessionBindings = new LinkedHashMap<>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, SessionBinding> eldest) {
            return size() > MAX_SESSIONS;
        }
    };

    McpAuthAndSessionGuard(MineFriendRuntime runtime) {
        this.runtime = runtime;
    }

    MineFriendRuntime getRuntime() {
        return runtime;
    }

    void registerIssuedSession(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) return;
        synchronized (sessionBindings) {
            issuedSessions.put(sessionId, Boolean.TRUE);
        }
    }

    boolean isIssuedSession(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) return false;
        synchronized (sessionBindings) {
            return sessionBindings.get(sessionId) != null || issuedSessions.get(sessionId) != null;
        }
    }

    void ensureRuntime() {
        if (runtime == null || runtime.getConfig() == null) {
            throw new IllegalStateException("MineFriend runtime is not initialized.");
        }
    }

    SessionBinding getSessionBinding(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) return null;
        synchronized (sessionBindings) {
            return sessionBindings.get(sessionId);
        }
    }

    void putSessionBinding(String sessionId, SessionBinding binding) {
        if (sessionId == null || sessionId.isBlank() || binding == null) return;
        synchronized (sessionBindings) {
            issuedSessions.put(sessionId, Boolean.TRUE);
            sessionBindings.put(sessionId, binding);
        }
    }

    void removeSessionBinding(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) return;
        synchronized (sessionBindings) {
            issuedSessions.remove(sessionId);
            sessionBindings.remove(sessionId);
        }
    }

    CompanionInstance resolveCompanion(String sessionId, JsonObject args, boolean allowCreate, boolean allowNull) {
        return resolveCompanionDetailed(sessionId, args, allowCreate, allowNull).companion();
    }

    ResolvedAuthResult resolveCompanionDetailed(String sessionId, JsonObject args, boolean allowCreate, boolean allowNull) {
        ServerCompanionManager mgr = runtime.getServerCompanionManager();
        MineFriendConfig rootCfg = runtime.getConfig();
        String requested = strArg(args, "companion", strArg(args, "companion_name", "")).trim();
        String explicitToken = strArg(args, "auth_token", "").trim();
        String bearerToken = getRequestBearerToken();
        String providedToken = !explicitToken.isBlank() ? explicitToken : "";

        SessionBinding binding = getSessionBinding(sessionId);

        CompanionInstance inst = null;
        boolean createdNow = false;

        if (!requested.isBlank()) {
            inst = mgr.getExistingCompanion(requested);
            if (inst == null) {
                if (!allowCreate) {
                    throw new IllegalArgumentException("Unknown companion '" + requested
                            + "'. Call manage_connection(action='authenticate' or 'join_world', companion_name='" + requested + "') first.");
                }
                if (rootCfg != null && rootCfg.isAuthEnforced()) {
                    if (!isValidAdminToken(rootCfg, args)) {
                        throw new SecurityException("Valid admin_token is required to create new companions when network auth is enforced.");
                    }
                }
                inst = mgr.getOrCreateCompanion(requested, providedToken, strArg(args, "brain_profile", ""));
                createdNow = true;
            }
        } else if (binding != null && !binding.companionKey().isBlank()) {
            inst = mgr.getExistingCompanion(binding.companionKey());
        } else if (rootCfg == null || !rootCfg.isAuthEnforced()) {
            inst = mgr.resolveDefaultCompanionIfSingle();
        }

        if (inst == null) {
            if (rootCfg != null && rootCfg.isAuthEnforced()) {
                throw new SecurityException("Authentication required: pass 'companion' and 'auth_token' or authenticate first.");
            }
            if (allowNull) return new ResolvedAuthResult(null, false);
            throw new IllegalArgumentException("No companion specified or bound to this session. Pass 'companion' or call manage_connection(action='authenticate' | 'join_world').");
        }

        String effectiveToken = !providedToken.isBlank()
                ? providedToken
                : (binding != null && inst.getKey().equals(binding.companionKey()) ? binding.authToken() : "");

        boolean authorizedByBearerAdmin = false;
        if (effectiveToken.isBlank() && !bearerToken.isBlank()) {
            if (inst.matchesToken(bearerToken)) {
                effectiveToken = bearerToken;
            } else if (isValidAdminToken(rootCfg, args)) {
                authorizedByBearerAdmin = true;
            }
        }

        if (!effectiveToken.isBlank()) {
            if (!inst.matchesToken(effectiveToken)) {
                throw new SecurityException("Invalid auth_token for companion '" + inst.getDisplayName() + "'.");
            }
        } else if (rootCfg != null && rootCfg.isAuthEnforced() && !createdNow && !authorizedByBearerAdmin) {
            throw new SecurityException("auth_token is required for companion '" + inst.getDisplayName() + "'.");
        }

        if (sessionId != null && !sessionId.isBlank()) {
            if (!effectiveToken.isBlank() || authorizedByBearerAdmin || rootCfg == null || !rootCfg.isAuthEnforced() || createdNow) {
                putSessionBinding(sessionId, new SessionBinding(inst.getKey(), inst.getAuthToken()));
            }
        }
        if (Boolean.TRUE.equals(REQUEST_ACTIVE_INTERACTION.get())) {
            inst.markActiveAgentInteraction();
        }

        return new ResolvedAuthResult(inst, createdNow);
    }

    static boolean isValidAdminToken(MineFriendConfig rootCfg, JsonObject args) {
        if (rootCfg == null) return false;
        String expected = rootCfg.getServerAdminToken();
        if (expected.isEmpty()) return false;
        String supplied = strArg(args, "admin_token", strArg(args, "auth_token", "")).trim();
        if (supplied.isEmpty()) {
            supplied = getRequestBearerToken();
        }
        if (supplied.isEmpty()) return false;
        return MessageDigest.isEqual(
                expected.getBytes(StandardCharsets.UTF_8),
                supplied.getBytes(StandardCharsets.UTF_8)
        );
    }

    boolean enforceHttpOriginAndHost(HttpExchange exchange, boolean isJsonRpc) throws IOException {
        MineFriendConfig cfg = runtime != null ? runtime.getConfig() : null;
        String cfgHost = cfg != null ? cfg.getMcpHost() : "127.0.0.1";
        List<String> allowedOrigins = cfg != null ? cfg.getMcpAllowedOrigins() : List.of();
        boolean loopbackOnly = MineFriendConfig.isLoopbackHost(cfgHost);
        List<String> hostHeaders = exchange.getRequestHeaders().get("Host");
        if (hostHeaders != null && hostHeaders.size() > 1) {
            writeForbidden(exchange, isJsonRpc);
            return false;
        }
        String hostHeader = (hostHeaders != null && hostHeaders.size() == 1) ? hostHeaders.get(0) : null;
        List<String> originHeaders = exchange.getRequestHeaders().get("Origin");
        if (originHeaders != null && originHeaders.size() > 1) {
            writeForbidden(exchange, isJsonRpc);
            return false;
        }
        String origin = (originHeaders != null && originHeaders.size() == 1) ? originHeaders.get(0) : null;

        if (!isAllowedHost(hostHeader, cfgHost) || !isAllowedOrigin(origin, loopbackOnly, allowedOrigins)) {
            writeForbidden(exchange, isJsonRpc);
            return false;
        }
        if (origin != null && !origin.isBlank()) {
            exchange.getResponseHeaders().set("Access-Control-Allow-Origin", origin.trim());
            exchange.getResponseHeaders().set("Vary", "Origin");
        }
        return true;
    }

    private static void writeForbidden(HttpExchange exchange, boolean isJsonRpc) throws IOException {
        JsonObject errPayload;
        if (isJsonRpc) {
            errPayload = jsonRpcError(null, -32600, "Forbidden Origin or Host");
        } else {
            errPayload = new JsonObject();
            errPayload.addProperty("error", "Forbidden Origin or Host");
        }
        writeJson(exchange, 403, errPayload);
    }

    static boolean isAllowedHost(String hostHeader, String configuredHost) {
        if (hostHeader == null || hostHeader.isBlank()) return true;
        String raw = hostHeader.trim().toLowerCase(Locale.ROOT);
        String hostOnly;
        if (raw.startsWith("[")) {
            int close = raw.indexOf(']');
            if (close < 0) return false;
            hostOnly = raw.substring(1, close);
        } else {
            int firstColon = raw.indexOf(':');
            int lastColon = raw.lastIndexOf(':');
            if (firstColon >= 0 && firstColon == lastColon) {
                hostOnly = raw.substring(0, firstColon);
            } else {
                hostOnly = raw;
            }
        }
        String cfg = configuredHost == null ? "127.0.0.1" : configuredHost.trim().toLowerCase(Locale.ROOT);
        if ("0.0.0.0".equals(cfg) || "::".equals(cfg) || "[::]".equals(cfg) || "*".equals(cfg)) {
            return true;
        }
        if (MineFriendConfig.isLoopbackHost(cfg)) {
            return MineFriendConfig.isLoopbackHost(hostOnly);
        }
        return MineFriendConfig.isLoopbackHost(hostOnly) || cfg.equals(hostOnly);
    }

    static boolean isAllowedOrigin(String origin, boolean loopbackOnly) {
        return isAllowedOrigin(origin, loopbackOnly, List.of());
    }

    static boolean isAllowedOrigin(String origin, boolean loopbackOnly, List<String> allowedOrigins) {
        if (origin == null || origin.isBlank()) return true;
        String canonical = normalizeCanonicalOrigin(origin);
        if (canonical == null) return false;

        URI uri = URI.create(origin.trim());
        if (MineFriendConfig.isLoopbackHost(uri.getHost())) {
            return true;
        }
        if (loopbackOnly || allowedOrigins == null || allowedOrigins.isEmpty()) {
            return false;
        }
        for (String candidate : allowedOrigins) {
            if (candidate == null || candidate.isBlank() || "*".equals(candidate.trim())) continue;
            String candNorm = normalizeCanonicalOrigin(candidate);
            if (candNorm != null && candNorm.equals(canonical)) {
                return true;
            }
        }
        return false;
    }

    private static String normalizeCanonicalOrigin(String rawOrigin) {
        if (rawOrigin == null) return null;
        String trimmed = rawOrigin.trim();
        if (trimmed.isEmpty() || "null".equalsIgnoreCase(trimmed) || "*".equals(trimmed)) return null;
        try {
            URI uri = URI.create(trimmed);
            if (uri.getRawUserInfo() != null || uri.getUserInfo() != null) return null;
            if (uri.getRawQuery() != null || uri.getRawFragment() != null) return null;
            String rawPath = uri.getRawPath();
            if (rawPath != null && !rawPath.isEmpty()) return null;
            String scheme = uri.getScheme();
            if (scheme == null) return null;
            String sl = scheme.toLowerCase(Locale.ROOT);
            if (!"http".equals(sl) && !"https".equals(sl)) return null;
            String host = uri.getHost();
            if (host == null || host.isBlank()) return null;
            int port = uri.getPort();
            if (port != -1 && (port < 1 || port > 65535)) return null;
            boolean isDefaultPort = (port == -1)
                    || ("http".equals(sl) && port == 80)
                    || ("https".equals(sl) && port == 443);
            StringBuilder sb = new StringBuilder();
            sb.append(sl).append("://").append(host.toLowerCase(Locale.ROOT));
            if (!isDefaultPort) {
                sb.append(':').append(port);
            }
            return sb.toString();
        } catch (Exception e) {
            return null;
        }
    }

    static Path resolveSafeScriptPath(Path base, String rawModule) {
        if (rawModule == null || rawModule.isBlank()) {
            throw new IllegalArgumentException("Module path cannot be blank");
        }
        String cleaned = rawModule.trim().replace('\\', '/');
        while (cleaned.startsWith("/")) cleaned = cleaned.substring(1);
        String[] allowedRoots = {"skills/", "queries/", "projects/", "motor/", "cognition/", "mechanics/", "behaviors/"};
        String matchedRoot = null;
        for (String root : allowedRoots) {
            if (cleaned.startsWith(root)) {
                matchedRoot = root.substring(0, root.length() - 1);
                break;
            }
        }
        if (matchedRoot == null) {
            throw new IllegalArgumentException("Module path must start with 'skills/', 'queries/', 'projects/', 'motor/', 'cognition/', 'mechanics/', or 'behaviors/'");
        }
        String relInside = cleaned.substring(matchedRoot.length() + 1).trim();
        if (relInside.isEmpty() || relInside.endsWith("/") || ".js".equals(relInside)) {
            throw new IllegalArgumentException("Module script name cannot be empty inside '" + matchedRoot + "/'");
        }
        if (!cleaned.endsWith(".js")) {
            cleaned = cleaned + ".js";
        }
        Path normBase = base.toAbsolutePath().normalize();
        Path allowedFolder = normBase.resolve(matchedRoot).normalize();
        Path target = normBase.resolve(cleaned).normalize();
        if (!target.startsWith(allowedFolder) || target.equals(allowedFolder)) {
            throw new IllegalArgumentException("Path escapes allowed module folder '" + matchedRoot + "/'");
        }
        return target;
    }

    JsonObject buildEnrichedBottleneck(AgentStateService st, JsBrainEngine jb, int recentStmCount) {
        return buildEnrichedBottleneck(st, jb, recentStmCount, List.of());
    }

    JsonObject buildEnrichedBottleneck(AgentStateService st, JsBrainEngine jb, int recentStmCount, List<String> nearbyPlayers) {
        JsonObject b = st.buildCognitiveBottleneckJson(recentStmCount, nearbyPlayers);
        if (jb != null) {
            b.add("learned_skills", jb.buildLearnedSkillsCatalogJson());
        }
        return b;
    }

    static Set<String> extractLearnedSkillIds(JsBrainEngine jb) {
        Set<String> ids = new LinkedHashSet<>();
        if (jb == null) return ids;
        JsonArray catalog = jb.buildLearnedSkillsCatalogJson();
        for (JsonElement el : catalog) {
            if (!el.isJsonObject()) continue;
            JsonObject obj = el.getAsJsonObject();
            if (obj.has("module") && obj.get("module").isJsonPrimitive()) {
                ids.add(obj.get("module").getAsString());
            }
        }
        return ids;
    }

    static JsonObject toolTextSuccess(JsonObject data) {
        JsonArray content = new JsonArray();
        JsonObject block = new JsonObject();
        block.addProperty("type", "text");
        block.addProperty("text", GSON.toJson(data));
        content.add(block);

        JsonObject res = new JsonObject();
        res.add("content", content);
        res.addProperty("isError", false);
        return res;
    }

    static JsonObject toolError(String message) {
        JsonArray content = new JsonArray();
        JsonObject block = new JsonObject();
        block.addProperty("type", "text");
        block.addProperty("text", message);
        content.add(block);

        JsonObject res = new JsonObject();
        res.add("content", content);
        res.addProperty("isError", true);
        return res;
    }

    static String strArg(JsonObject args, String key, String def) {
        return args.has(key) && !args.get(key).isJsonNull() ? args.get(key).getAsString() : def;
    }

    static int intArg(JsonObject args, String key, int def) {
        return args.has(key) && !args.get(key).isJsonNull() ? args.get(key).getAsInt() : def;
    }

    static boolean boolArg(JsonObject args, String key, boolean def) {
        return args.has(key) && !args.get(key).isJsonNull() ? args.get(key).getAsBoolean() : def;
    }

    static JsonObject jsonRpcResult(JsonElement id, JsonObject result) {
        JsonObject resp = new JsonObject();
        resp.addProperty("jsonrpc", "2.0");
        resp.add("id", id);
        resp.add("result", result);
        return resp;
    }

    static JsonObject jsonRpcError(JsonElement id, int code, String message) {
        JsonObject err = new JsonObject();
        err.addProperty("code", code);
        err.addProperty("message", message);

        JsonObject resp = new JsonObject();
        resp.addProperty("jsonrpc", "2.0");
        resp.add("id", id);
        resp.add("error", err);
        return resp;
    }

    static void writeJson(HttpExchange exchange, int statusCode, JsonElement payload) throws IOException {
        byte[] bytes = GSON.toJson(payload).getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.sendResponseHeaders(statusCode, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
    }
}
