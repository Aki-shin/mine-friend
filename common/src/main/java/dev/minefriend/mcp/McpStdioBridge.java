package dev.minefriend.mcp;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Pure-JDK zero-dependency concurrent stdio <-> Streamable HTTP MCP bridge embedded inside the mod JAR.
 * Processes each incoming JSON-RPC line on a Java 21 virtual thread so a blocking `wait_for_event`
 * long-poll never stalls parallel tool calls such as `manage_scripts`, `manage_memory`, or `activate_behavior`.
 * Also serves offline `initialize` and `tools/list` discovery before Minecraft is launched.
 * <p>
 * IMPORTANT: Must NEVER import third-party classes (e.g. Gson) because the standalone JAR runs via `java -jar`
 * without Minecraft's dependency libraries on the classpath.
 */
public final class McpStdioBridge {
    private static final String BRIDGE_VERSION = "3.9.1";

    public static void main(String[] args) throws Exception {
        String endpoint = "http://127.0.0.1:25580/mcp";
        for (String arg : args) {
            if (arg.startsWith("http://") || arg.startsWith("https://")) {
                endpoint = arg;
            }
        }
        final String authToken = resolveAuthToken(args, endpoint);

        final String targetEndpoint = endpoint;
        final String offlineToolsJson = loadBundledToolsSchema();

        final HttpClient client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofMillis(900))
                .build();
        final URI uri = URI.create(targetEndpoint);

        final BufferedReader reader = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
        final PrintStream out = new PrintStream(System.out, true, StandardCharsets.UTF_8);
        final Object outLock = new Object();
        final Object reinitLock = new Object();
        final AtomicReference<String> sessionIdRef = new AtomicReference<>("");

        ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
        try {
            String line;
            while ((line = reader.readLine()) != null) {
                final String trimmed = line.trim();
                if (trimmed.isEmpty()) continue;

                executor.submit(() -> {
                    try {
                        String reply = forwardHttpRpc(client, uri, trimmed, sessionIdRef, reinitLock, authToken);
                        if (reply != null) {
                            synchronized (outLock) {
                                out.println(reply);
                            }
                        }
                    } catch (java.net.http.HttpTimeoutException timeoutEx) {
                        String rawId = extractTopLevelRawField(trimmed, "id");
                        if (rawId != null && !rawId.isBlank() && !"null".equals(rawId)) {
                            String timeoutReply = "{\"jsonrpc\":\"2.0\",\"id\":" + rawId
                                    + ",\"error\":{\"code\":-32001,\"message\":\"MCP request timed out waiting for server response (server is still running; retry wait_for_event).\"}}";
                            synchronized (outLock) {
                                out.println(timeoutReply);
                            }
                        }
                    } catch (Exception offlineEx) {
                        String offlineReply = handleOfflineRpc(trimmed, targetEndpoint, offlineToolsJson);
                        if (offlineReply != null) {
                            synchronized (outLock) {
                                out.println(offlineReply);
                            }
                        }
                    }
                });
            }
        } finally {
            executor.shutdown();
            try {
                if (!executor.awaitTermination(250, TimeUnit.MILLISECONDS)) {
                    executor.shutdownNow();
                }
            } catch (InterruptedException ie) {
                executor.shutdownNow();
                Thread.currentThread().interrupt();
            }
        }
    }

    static String forwardHttpRpc(
            HttpClient client,
            URI uri,
            String trimmedJsonLine,
            AtomicReference<String> sessionIdRef,
            Object reinitLock
    ) throws Exception {
        return forwardHttpRpc(client, uri, trimmedJsonLine, sessionIdRef, reinitLock, "");
    }

    static String forwardHttpRpc(
            HttpClient client,
            URI uri,
            String trimmedJsonLine,
            AtomicReference<String> sessionIdRef,
            Object reinitLock,
            String authToken
    ) throws Exception {
        String rawId = extractTopLevelRawField(trimmedJsonLine, "id");
        String method = extractTopLevelStringField(trimmedJsonLine, "method");
        String currentSid = sessionIdRef.get();
        if ((currentSid == null || currentSid.isEmpty()) && !"initialize".equals(method)) {
            currentSid = reinitSession(client, uri, sessionIdRef, "", reinitLock, authToken);
        }

        HttpResponse<String> resp;
        try {
            resp = sendRpcPost(client, uri, trimmedJsonLine, currentSid, authToken);
        } catch (java.net.http.HttpTimeoutException timeoutEx) {
            throw timeoutEx;
        } catch (Exception ex) {
            if (currentSid != null && !currentSid.isEmpty()) {
                sessionIdRef.compareAndSet(currentSid, "");
            }
            throw ex;
        }
        int code = resp.statusCode();

        if (code == 404 && currentSid != null && !currentSid.isEmpty() && !"initialize".equals(method)) {
            currentSid = reinitSession(client, uri, sessionIdRef, currentSid, reinitLock, authToken);
            try {
                resp = sendRpcPost(client, uri, trimmedJsonLine, currentSid, authToken);
            } catch (java.net.http.HttpTimeoutException timeoutEx) {
                throw timeoutEx;
            } catch (Exception ex) {
                if (currentSid != null && !currentSid.isEmpty()) {
                    sessionIdRef.compareAndSet(currentSid, "");
                }
                throw ex;
            }
            code = resp.statusCode();
        }

        if (code == 401 || code == 403 || code == 404) {
            if (currentSid != null && !currentSid.isEmpty()) {
                sessionIdRef.compareAndSet(currentSid, "");
            }
        } else if (code < 400) {
            resp.headers().firstValue("Mcp-Session-Id").ifPresent(sid -> {
                if (sid != null && !sid.isBlank()) {
                    sessionIdRef.set(sid.trim());
                }
            });
        }

        String body = resp.body() != null ? resp.body().trim() : "";
        if (code == 202 || code == 204) {
            return null;
        }
        if (!body.isEmpty() && (body.startsWith("{") || body.startsWith("["))) {
            return body.replace("\r", "").replace("\n", "");
        }
        if (code >= 400 && rawId != null) {
            String errMsg = body.isEmpty() ? ("HTTP " + code + " from MCP endpoint") : body;
            if (errMsg.length() > 300) errMsg = errMsg.substring(0, 300);
            return "{\"jsonrpc\":\"2.0\",\"id\":" + rawId + ",\"error\":{\"code\":-32603,\"message\":\""
                    + jsonEscape(errMsg) + "\"}}";
        }
        return null;
    }

    static String resolveAuthToken(String[] args) {
        return resolveAuthToken(args, "http://127.0.0.1:25580/mcp");
    }

    static String resolveAuthToken(String[] args, String endpoint) {
        if (args != null) {
            for (String arg : args) {
                if (arg != null && arg.startsWith("--token=")) {
                    String t = sanitizeHeaderToken(arg.substring("--token=".length()));
                    if (!t.isEmpty()) return t;
                }
            }
        }
        String envTok = System.getenv("MINEFRIEND_AUTH_TOKEN");
        if (envTok != null && !envTok.isBlank()) {
            return sanitizeHeaderToken(envTok);
        }
        String configPath = null;
        if (args != null) {
            for (String arg : args) {
                if (arg != null && arg.startsWith("--config=")) {
                    configPath = arg.substring("--config=".length()).trim();
                }
            }
        }
        if (configPath == null || configPath.isBlank()) {
            configPath = System.getenv("MINEFRIEND_CONFIG_PATH");
        }
        if (configPath == null || configPath.isBlank()) {
            if (!isLoopbackEndpoint(endpoint)) {
                return "";
            }
            configPath = "mine-friend/config.json";
        }
        return sanitizeHeaderToken(readTokenFromConfigFile(java.nio.file.Path.of(configPath)));
    }

    private static boolean isLoopbackEndpoint(String endpoint) {
        try {
            String host = URI.create(endpoint).getHost();
            if (host == null) return false;
            String h = host.toLowerCase(java.util.Locale.ROOT);
            return "127.0.0.1".equals(h) || "localhost".equals(h) || "::1".equals(h) || "[::1]".equals(h);
        } catch (Exception ignored) {
            return false;
        }
    }

    private static String sanitizeHeaderToken(String raw) {
        if (raw == null) return "";
        return raw.replace("\r", "").replace("\n", "").trim();
    }

    static String readTokenFromConfigFile(java.nio.file.Path configFile) {
        if (configFile == null || !java.nio.file.Files.isRegularFile(configFile)) {
            return "";
        }
        try {
            String raw = java.nio.file.Files.readString(configFile, StandardCharsets.UTF_8);
            String tok = extractTopLevelStringField(raw, "serverAdminToken");
            if (tok == null || tok.isBlank()) {
                tok = extractTopLevelStringField(raw, "token");
            }
            return tok == null ? "" : tok.trim();
        } catch (Exception ignored) {
            return "";
        }
    }

    private static HttpResponse<String> sendRpcPost(HttpClient client, URI uri, String body, String sessionId, String authToken) throws Exception {
        HttpRequest.Builder reqBuilder = HttpRequest.newBuilder(uri)
                .timeout(Duration.ofSeconds(330))
                .header("Content-Type", "application/json; charset=utf-8");
        if (sessionId != null && !sessionId.isEmpty()) {
            reqBuilder.header("Mcp-Session-Id", sessionId);
        }
        if (authToken != null && !authToken.isEmpty()) {
            reqBuilder.header("Authorization", "Bearer " + authToken);
        }
        HttpRequest req = reqBuilder
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                .build();
        return client.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private static String reinitSession(
            HttpClient client,
            URI uri,
            AtomicReference<String> sessionIdRef,
            String staleSid,
            Object reinitLock,
            String authToken
    ) throws Exception {
        synchronized (reinitLock) {
            String current = sessionIdRef.get();
            if (current != null && !current.isEmpty() && !current.equals(staleSid)) {
                return current;
            }
            sessionIdRef.compareAndSet(staleSid, "");
            String initBody = "{\"jsonrpc\":\"2.0\",\"id\":\"__bridge_reinit__\",\"method\":\"initialize\","
                    + "\"params\":{\"protocolVersion\":\"2025-03-26\",\"capabilities\":{},"
                    + "\"clientInfo\":{\"name\":\"minefriend-stdio-bridge\",\"version\":\"" + BRIDGE_VERSION + "\"}}}";
            HttpResponse<String> initResp = sendRpcPost(client, uri, initBody, "", authToken);
            if (initResp.statusCode() < 400) {
                String newSid = initResp.headers().firstValue("Mcp-Session-Id").orElse("").trim();
                if (!newSid.isEmpty()) {
                    sessionIdRef.set(newSid);
                }
                return newSid;
            }
            return "";
        }
    }

    static String handleOfflineRpc(String jsonLine, String endpoint, String offlineToolsJson) {
        String rawId = extractTopLevelRawField(jsonLine, "id");
        if (rawId == null || "null".equals(rawId)) {
            return null;
        }

        String method = extractTopLevelStringField(jsonLine, "method");
        if (method == null) method = "";

        return switch (method) {
            case "initialize" -> {
                String proto = extractNestedStringField(jsonLine, "params", "protocolVersion");
                if (proto == null || proto.isBlank()) proto = "2025-03-26";
                yield "{\"jsonrpc\":\"2.0\",\"id\":" + rawId + ",\"result\":{" +
                        "\"protocolVersion\":\"" + jsonEscape(proto) + "\"," +
                        "\"capabilities\":{\"tools\":{\"listChanged\":true},\"resources\":{},\"prompts\":{}}," +
                        "\"serverInfo\":{\"name\":\"mine-friend\",\"version\":\"" + BRIDGE_VERSION + "\"}," +
                        "\"instructions\":\"MineFriend v" + BRIDGE_VERSION + " multi-companion MCP platform for Minecraft 1.21.1.\"}}";
            }
            case "ping" -> "{\"jsonrpc\":\"2.0\",\"id\":" + rawId + ",\"result\":{}}";
            case "tools/list" -> "{\"jsonrpc\":\"2.0\",\"id\":" + rawId + ",\"result\":" + offlineToolsJson + "}";
            case "resources/list" -> "{\"jsonrpc\":\"2.0\",\"id\":" + rawId + ",\"result\":{\"resources\":[]}}";
            case "prompts/list" -> "{\"jsonrpc\":\"2.0\",\"id\":" + rawId + ",\"result\":{\"prompts\":[]}}";
            case "tools/call" -> "{\"jsonrpc\":\"2.0\",\"id\":" + rawId + ",\"result\":{" +
                    "\"content\":[{\"type\":\"text\",\"text\":\"" + jsonEscape(
                    "Minecraft с модом MineFriend сейчас ещё не запущен (недоступен " + endpoint
                            + "). Запусти свой профиль 1.21.1 в PolyMC и зайди в мир!") + "\"}]," +
                    "\"isError\":true}}";
            default -> "{\"jsonrpc\":\"2.0\",\"id\":" + rawId + ",\"error\":{\"code\":-32601,\"message\":\""
                    + jsonEscape("Offline method not available: " + method) + "\"}}";
        };
    }

    static String extractTopLevelRawField(String json, String targetField) {
        if (json == null || targetField == null) return null;
        int n = json.length();
        int i = skipWs(json, 0, n);
        if (i >= n || json.charAt(i) != '{') return null;
        i++;

        while (i < n) {
            i = skipWs(json, i, n);
            if (i >= n) return null;
            char c = json.charAt(i);
            if (c == '}') return null;
            if (c == ',') {
                i++;
                continue;
            }
            if (c != '"') return null;

            int keyEnd = scanStringEnd(json, i, n);
            if (keyEnd < 0) return null;
            String key = unescapeJsonString(json.substring(i + 1, keyEnd - 1));
            i = skipWs(json, keyEnd, n);
            if (i >= n || json.charAt(i) != ':') return null;
            i = skipWs(json, i + 1, n);
            if (i >= n) return null;

            int valEnd = scanValueEnd(json, i, n);
            if (valEnd < 0) return null;
            if (targetField.equals(key)) {
                return json.substring(i, valEnd).trim();
            }
            i = valEnd;
        }
        return null;
    }

    static String extractTopLevelStringField(String json, String targetField) {
        String raw = extractTopLevelRawField(json, targetField);
        if (raw == null || raw.length() < 2 || raw.charAt(0) != '"' || raw.charAt(raw.length() - 1) != '"') {
            return null;
        }
        return unescapeJsonString(raw.substring(1, raw.length() - 1));
    }

    static String extractNestedStringField(String json, String parentField, String childField) {
        String parentRaw = extractTopLevelRawField(json, parentField);
        if (parentRaw == null || !parentRaw.startsWith("{")) return null;
        return extractTopLevelStringField(parentRaw, childField);
    }

    private static int skipWs(String s, int i, int n) {
        while (i < n) {
            char c = s.charAt(i);
            if (c == ' ' || c == '\t' || c == '\r' || c == '\n') {
                i++;
            } else {
                break;
            }
        }
        return i;
    }

    private static int scanStringEnd(String s, int quoteStart, int n) {
        int i = quoteStart + 1;
        while (i < n) {
            char c = s.charAt(i);
            if (c == '\\') {
                i += 2;
                continue;
            }
            if (c == '"') {
                return i + 1;
            }
            i++;
        }
        return -1;
    }

    private static int scanValueEnd(String s, int start, int n) {
        char first = s.charAt(start);
        if (first == '"') {
            return scanStringEnd(s, start, n);
        }
        if (first == '{' || first == '[') {
            int depth = 0;
            int i = start;
            while (i < n) {
                char c = s.charAt(i);
                if (c == '"') {
                    int end = scanStringEnd(s, i, n);
                    if (end < 0) return -1;
                    i = end;
                    continue;
                }
                if (c == '{' || c == '[') depth++;
                else if (c == '}' || c == ']') {
                    depth--;
                    if (depth == 0) return i + 1;
                }
                i++;
            }
            return -1;
        }
        int i = start;
        while (i < n) {
            char c = s.charAt(i);
            if (c == ',' || c == '}' || c == ']') {
                return i;
            }
            i++;
        }
        return n;
    }

    private static String unescapeJsonString(String raw) {
        if (raw.indexOf('\\') < 0) return raw;
        StringBuilder sb = new StringBuilder(raw.length());
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c != '\\' || i + 1 >= raw.length()) {
                sb.append(c);
                continue;
            }
            char next = raw.charAt(++i);
            switch (next) {
                case '"' -> sb.append('"');
                case '\\' -> sb.append('\\');
                case '/' -> sb.append('/');
                case 'b' -> sb.append('\b');
                case 'f' -> sb.append('\f');
                case 'n' -> sb.append('\n');
                case 'r' -> sb.append('\r');
                case 't' -> sb.append('\t');
                case 'u' -> {
                    if (i + 4 < raw.length()) {
                        try {
                            int code = Integer.parseInt(raw.substring(i + 1, i + 5), 16);
                            sb.append((char) code);
                            i += 4;
                        } catch (NumberFormatException ignored) {
                            sb.append("\\u");
                        }
                    } else {
                        sb.append("\\u");
                    }
                }
                default -> sb.append(next);
            }
        }
        return sb.toString();
    }

    private static String jsonEscape(String s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder(s.length() + 8);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\b' -> sb.append("\\b");
                case '\f' -> sb.append("\\f");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        return sb.toString();
    }

    private static String loadBundledToolsSchema() {
        try (InputStream is = McpStdioBridge.class.getResourceAsStream("/minefriend-tools-schema.json")) {
            if (is != null) {
                return new String(is.readAllBytes(), StandardCharsets.UTF_8).replace("\r", "").replace("\n", "");
            }
        } catch (Exception ignored) {
        }
        return "{\"tools\":[]}";
    }
}
