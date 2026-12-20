package dev.minefriend.mcp;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.minefriend.MineFriendRuntime;
import dev.minefriend.config.MineFriendConfig;
import dev.minefriend.memory.AgentStateService;
import dev.minefriend.memory.AtomicFileStore;
import dev.minefriend.server.CompanionInstance;
import dev.minefriend.server.ServerCompanionManager;
import dev.minefriend.skin.SkinWorkshopService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PersistenceAndSecurityTest {

    @AfterEach
    void flushDiskIo() {
        AtomicFileStore.flushAll();
    }

    @Test
    void atomicFileStoreBackupAndAgentStateBounds(@TempDir Path tmp) throws Exception {
        Path ws = tmp.resolve("comp");
        AgentStateService st = new AgentStateService(ws);
        st.setPersona("Curious survivor");
        st.flush();

        // Write 70 scratchpad keys (cap = 64) + oversized value (cap = 8192)
        String bigVal = "x".repeat(10_000);
        st.setScratchValue("oversized", bigVal);
        for (int i = 0; i < 70; i++) {
            st.setScratchValue("k" + i, String.valueOf(i));
        }
        st.flush();

        JsonObject wm = JsonParser.parseString(st.getWmJsonString()).getAsJsonObject();
        assertTrue(wm.getAsJsonObject("scratchpad").size() <= 64);

        // Corrupt wm.json and ensure .bak recovery works
        Path wmFile = ws.resolve("memory/wm.json");
        assertTrue(Files.exists(ws.resolve("memory/wm.json.bak")));
        Files.writeString(wmFile, "{corrupted!", StandardCharsets.UTF_8);

        AgentStateService reloaded = new AgentStateService(ws);
        assertEquals("Curious survivor", JsonParser.parseString(reloaded.getWmJsonString()).getAsJsonObject().get("persona").getAsString());

        // Verify MineFriendConfig .bak recovery
        MineFriendConfig cfg = MineFriendConfig.load(tmp.resolve("root"));
        cfg.setFriendUsername("PlayerOne");
        cfg.setVoiceHearDistance(64.0);
        cfg.saveSync(); // ensures previous snapshot (.bak) also carries 64.0 before corrupting primary
        AtomicFileStore.flushAll();
        Path cfgFile = tmp.resolve("root/mine-friend/config.json");
        assertTrue(Files.exists(tmp.resolve("root/mine-friend/config.json.bak")));
        Files.writeString(cfgFile, "{bad", StandardCharsets.UTF_8);
        MineFriendConfig cfgReloaded = MineFriendConfig.load(tmp.resolve("root"));
        assertEquals("PlayerOne", cfgReloaded.getFriendUsername());
        assertEquals(64.0, cfgReloaded.getVoiceHearDistance());
        AtomicFileStore.flushAll();
    }

    @Test
    void standaloneClientBotDefaultsToFalse(@TempDir Path tmp) {
        Path root = tmp.resolve("client");
        MineFriendConfig cfg = MineFriendConfig.load(root);
        assertFalse(cfg.isStandaloneClientBot());
        cfg.setStandaloneClientBot(true);
        AtomicFileStore.flushAll();

        MineFriendConfig reloaded = MineFriendConfig.load(root);
        assertTrue(reloaded.isStandaloneClientBot());
        AtomicFileStore.flushAll();
    }

    @Test
    void httpOriginHostAndScriptPathGuards(@TempDir Path base) {
        assertTrue(EmbeddedMcpServer.isAllowedOrigin(null, true));
        assertTrue(EmbeddedMcpServer.isAllowedOrigin("http://127.0.0.1:3000", true));
        assertTrue(EmbeddedMcpServer.isAllowedOrigin("http://localhost:5173", true));
        assertFalse(EmbeddedMcpServer.isAllowedOrigin("https://evil.example", true));
        assertFalse(EmbeddedMcpServer.isAllowedOrigin("null", true));
        assertFalse(EmbeddedMcpServer.isAllowedOrigin("file://localhost", true));
        assertFalse(EmbeddedMcpServer.isAllowedOrigin("http://user@localhost:25580", true));
        assertFalse(EmbeddedMcpServer.isAllowedOrigin("http://localhost:25580/evil", true));
        assertFalse(EmbeddedMcpServer.isAllowedOrigin("http://localhost:25580?x=1", true));
        assertFalse(EmbeddedMcpServer.isAllowedOrigin("http://localhost:25580#frag", true));
        assertFalse(EmbeddedMcpServer.isAllowedOrigin("*", true));
        assertFalse(EmbeddedMcpServer.isAllowedOrigin("http://localhost:3000, https://evil.example", true));
        assertTrue(EmbeddedMcpServer.isAllowedOrigin(
                "https://ui.example.com:8443", false, java.util.List.of("https://UI.Example.Com:8443", "*")));
        assertFalse(EmbeddedMcpServer.isAllowedOrigin(
                "https://ui.example.com:8444", false, java.util.List.of("https://UI.Example.Com:8443", "*")));

        assertTrue(EmbeddedMcpServer.isAllowedHost("127.0.0.1:25580", "127.0.0.1"));
        assertTrue(EmbeddedMcpServer.isAllowedHost("[::1]:25580", "127.0.0.1"));
        assertFalse(EmbeddedMcpServer.isAllowedHost("evil.example:25580", "127.0.0.1"));
        assertTrue(EmbeddedMcpServer.isAllowedHost("192.168.1.5:25580", "0.0.0.0"));

        Path ok = EmbeddedMcpServer.resolveSafeScriptPath(base, "skills/my_miner");
        assertTrue(ok.startsWith(base.resolve("skills").toAbsolutePath().normalize()));

        assertThrows(IllegalArgumentException.class,
                () -> EmbeddedMcpServer.resolveSafeScriptPath(base, "skills/../auth.json"));
        assertThrows(IllegalArgumentException.class,
                () -> EmbeddedMcpServer.resolveSafeScriptPath(base, "../config.json"));
        assertThrows(IllegalArgumentException.class,
                () -> EmbeddedMcpServer.resolveSafeScriptPath(base, "skills/"));
    }

    @Test
    void pureJdkBridgeParserAndOfflineReplies() {
        String nestedIdReq = "{\"jsonrpc\":\"2.0\",\"params\":{\"id\":\"wrong_nested\",\"protocolVersion\":\"2024-11-05\"},\"id\":42,\"method\":\"initialize\"}";
        assertEquals("42", McpStdioBridge.extractTopLevelRawField(nestedIdReq, "id"));
        assertEquals("initialize", McpStdioBridge.extractTopLevelStringField(nestedIdReq, "method"));
        assertEquals("2024-11-05", McpStdioBridge.extractNestedStringField(nestedIdReq, "params", "protocolVersion"));

        String escapedReq = "{\"id\":\"str\\\"id\",\"method\":\"ping\"}";
        assertEquals("\"str\\\"id\"", McpStdioBridge.extractTopLevelRawField(escapedReq, "id"));

        String notif = "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}";
        assertNull(McpStdioBridge.handleOfflineRpc(notif, "http://127.0.0.1:25580/mcp", "{\"tools\":[]}"));

        String initReply = McpStdioBridge.handleOfflineRpc(nestedIdReq, "http://127.0.0.1:25580/mcp", "{\"tools\":[]}");
        JsonObject initJson = JsonParser.parseString(initReply).getAsJsonObject();
        assertEquals(42, initJson.get("id").getAsInt());
        assertEquals(EmbeddedMcpServer.MOD_VERSION, initJson.getAsJsonObject("result").getAsJsonObject("serverInfo").get("version").getAsString());
        assertEquals("2024-11-05", initJson.getAsJsonObject("result").get("protocolVersion").getAsString());

        String callReply = McpStdioBridge.handleOfflineRpc(
                "{\"id\":\"c1\",\"method\":\"tools/call\",\"params\":{\"name\":\"get_world_snapshot\"}}",
                "http://127.0.0.1:25580/mcp", "{\"tools\":[]}");
        JsonObject callJson = JsonParser.parseString(callReply).getAsJsonObject();
        assertTrue(callJson.getAsJsonObject("result").get("isError").getAsBoolean());
    }

    @Test
    void offlineToolsSchemaMatchesEmbeddedMcpServer() throws Exception {
        String expected = EmbeddedMcpServer.serializeToolsListCompact();
        if (Boolean.getBoolean("minefriend.updateToolsSchema")) {
            Path srcSchema = Path.of("src/main/resources/minefriend-tools-schema.json");
            if (!Files.exists(srcSchema) && Files.exists(Path.of("common/src/main/resources/minefriend-tools-schema.json"))) {
                srcSchema = Path.of("common/src/main/resources/minefriend-tools-schema.json");
            }
            Files.writeString(srcSchema, expected, StandardCharsets.UTF_8);
            assertEquals(expected, Files.readString(srcSchema, StandardCharsets.UTF_8).trim());
            return;
        }
        try (InputStream in = EmbeddedMcpServer.class.getResourceAsStream("/minefriend-tools-schema.json")) {
            assertNotNull(in, "Missing bundled /minefriend-tools-schema.json");
            String bundled = new String(in.readAllBytes(), StandardCharsets.UTF_8).trim();
            assertEquals(expected, bundled);
        }
    }

    @Test
    void chatEchoGuardAndSecurityDefaultsAndRankedGoals(@TempDir Path tmp) throws Exception {
        ConcurrentHashMap<String, Long> echoes = new ConcurrentHashMap<>();
        CompanionInstance.recordEchoMessage(echoes, "да");
        CompanionInstance.recordEchoMessage(echoes, "ok");

        // Must never swallow human chat just because it contains a word the bot previously said
        assertFalse(CompanionInstance.matchesRecordedEcho(echoes, "Vex", "<triminum> да, пошли в шахту"));
        assertFalse(CompanionInstance.matchesRecordedEcho(echoes, "Vex", "<triminum> да"));
        assertTrue(CompanionInstance.matchesRecordedEcho(echoes, "Vex", "<Vex> привет"));
        assertTrue(CompanionInstance.matchesRecordedEcho(echoes, "Vex", "да"));
        assertFalse(CompanionInstance.matchesRecordedEcho(echoes, "Vex", "да"));

        // Slash commands disabled by default; network bind auto-generates admin token
        Path netRoot = tmp.resolve("netroot");
        MineFriendConfig initCfg = MineFriendConfig.load(netRoot);
        assertFalse(initCfg.isAllowSlashCommands());
        Path cfgJsonPath = netRoot.resolve("mine-friend/config.json");
        JsonObject cfgObj = JsonParser.parseString(Files.readString(cfgJsonPath, StandardCharsets.UTF_8)).getAsJsonObject();
        cfgObj.addProperty("mcpHost", "0.0.0.0");
        Files.writeString(cfgJsonPath, cfgObj.toString(), StandardCharsets.UTF_8);
        MineFriendConfig networkCfg = MineFriendConfig.load(netRoot);
        assertTrue(networkCfg.isAuthEnforced());
        assertFalse(networkCfg.getServerAdminToken().isBlank());

        // Ranked and deferred goals sorting + expired deferUntilMs auto-promotion
        AgentStateService st = new AgentStateService(tmp.resolve("goals_ws"));
        JsonArray goals = new JsonArray();
        JsonObject deferredExpired = new JsonObject();
        deferredExpired.addProperty("id", "check_farm");
        deferredExpired.addProperty("title", "Check farm");
        deferredExpired.addProperty("priority", "high");
        deferredExpired.addProperty("status", "deferred");
        deferredExpired.addProperty("deferUntilMs", System.currentTimeMillis() - 1000L);
        goals.add(deferredExpired);

        JsonObject lowQueued = new JsonObject();
        lowQueued.addProperty("id", "tidy_chest");
        lowQueued.addProperty("title", "Tidy chests");
        lowQueued.addProperty("priority", "low");
        lowQueued.addProperty("status", "queued");
        goals.add(lowQueued);

        st.setSelfGoalsStructured(goals);
        st.upsertSelfGoal("mine_iron", "Mine iron", "critical", "active", "", "");
        st.upsertSelfGoal("night_hunt", "Hunt skeletons", "critical", "deferred", "+30m", "");

        JsonArray ranked = st.buildCognitiveBottleneckJson(4).getAsJsonArray("self_goals");
        assertEquals("mine_iron", ranked.get(0).getAsJsonObject().get("id").getAsString());
        assertEquals("check_farm", ranked.get(1).getAsJsonObject().get("id").getAsString());
        assertEquals("queued", ranked.get(1).getAsJsonObject().get("status").getAsString());
        assertEquals("tidy_chest", ranked.get(2).getAsJsonObject().get("id").getAsString());
        assertEquals("night_hunt", ranked.get(3).getAsJsonObject().get("id").getAsString());

        // Skin PNG IHDR dimension rejection before decoding + procedural rects cap
        SkinWorkshopService.init(tmp.resolve("skins"));
        byte[] badHeader = "not-a-png-payload-at-all-123456".getBytes(StandardCharsets.UTF_8);
        assertThrows(IllegalArgumentException.class, () ->
                SkinWorkshopService.saveRawPngSkin("Vex", false, Base64.getEncoder().encodeToString(badHeader)));

        byte[] oversizedIhdr = new byte[]{
                (byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
                0x00, 0x00, 0x00, 0x0D, 'I', 'H', 'D', 'R',
                0x00, 0x00, 0x02, 0x00, // width = 512
                0x00, 0x00, 0x02, 0x00, // height = 512
                0x08, 0x06, 0x00, 0x00, 0x00
        };
        IllegalArgumentException dimEx = assertThrows(IllegalArgumentException.class, () ->
                SkinWorkshopService.saveRawPngSkin("Vex", false, Base64.getEncoder().encodeToString(oversizedIhdr)));
        assertTrue(dimEx.getMessage().contains("512x512"));

        JsonObject tooManyRectsSpec = new JsonObject();
        JsonArray rects = new JsonArray();
        for (int i = 0; i < 260; i++) {
            JsonObject r = new JsonObject();
            r.addProperty("x", 0);
            r.addProperty("y", 0);
            r.addProperty("w", 1);
            r.addProperty("h", 1);
            rects.add(r);
        }
        tooManyRectsSpec.add("rects", rects);
        assertThrows(IllegalArgumentException.class, () ->
                SkinWorkshopService.composeProceduralSkin("Vex", false, tooManyRectsSpec));
    }

    @Test
    void resolveDefaultCompanionChecksAllKnownDiskAndMemoryCompanions(@TempDir Path tmp) throws Exception {
        MineFriendConfig rootCfg = MineFriendConfig.load(tmp.resolve("srv"));
        rootCfg.setLastIdentity("Ghost", false);
        Path baseDir = rootCfg.getBaseDir();
        ServerCompanionManager mgr = new ServerCompanionManager();
        mgr.initialize(baseDir, rootCfg, null);
        try {
            // 1. Empty workspace must never auto-create or return lastCompanionName before join
            assertNull(mgr.resolveDefaultCompanionIfSingle());
            assertFalse(Files.exists(baseDir.resolve("companions/ghost")));

            // 2. Single disk companion resolves when 0 joined and 1 total known
            Path alphaDir = baseDir.resolve("companions/alpha");
            Files.createDirectories(alphaDir);
            CompanionInstance sole = mgr.resolveDefaultCompanionIfSingle();
            assertNotNull(sole);
            assertEquals("alpha", sole.getKey());

            // 3. Second companion on disk must prevent resolving cached sole companion in memory
            Path betaDir = baseDir.resolve("companions/beta");
            Files.createDirectories(betaDir);
            assertNotNull(mgr.getExistingCompanion("alpha"));
            assertNull(mgr.resolveDefaultCompanionIfSingle());
        } finally {
            mgr.shutdownAll();
        }
    }

    @Test
    void strictJsonSchemasAndEmbeddedServer404WithBridgeAutoReinit() throws Exception {
        // 1. Validate strict OpenAI/Codex/Gemini schema compatibility across all MCP tools
        JsonObject toolsObj = EmbeddedMcpServer.buildToolsListObject();
        JsonArray tools = toolsObj.getAsJsonArray("tools");
        assertTrue(tools.size() >= 10);
        boolean checkedManageScriptsDoc = false;
        for (var el : tools) {
            JsonObject tool = el.getAsJsonObject();
            String name = tool.get("name").getAsString();
            if ("manage_scripts".equals(name)) {
                assertTrue(tool.get("description").getAsString().contains("read_dts"));
                checkedManageScriptsDoc = true;
            }
            assertStrictJsonSchemaNode(name + ".inputSchema", tool.getAsJsonObject("inputSchema"));
        }
        assertTrue(checkedManageScriptsDoc);

        // 2. Verify /health boot_id & world_open, strict 404 with matching rpc id on stale session,
        // and McpStdioBridge transparent re-init + replay on 404 after server restart
        EmbeddedMcpServer srv1 = new EmbeddedMcpServer(null);
        EmbeddedMcpServer srv2 = null;
        srv1.start("127.0.0.1", 0);
        try {
            int port1 = srv1.getBoundPort();
            java.net.http.HttpClient http = java.net.http.HttpClient.newHttpClient();
            java.net.URI healthUri = java.net.URI.create("http://127.0.0.1:" + port1 + "/health");
            var healthResp = http.send(java.net.http.HttpRequest.newBuilder(healthUri).GET().build(),
                    java.net.http.HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            assertEquals(200, healthResp.statusCode());
            JsonObject healthJson = JsonParser.parseString(healthResp.body()).getAsJsonObject();
            assertEquals(EmbeddedMcpServer.MOD_VERSION, healthJson.get("version").getAsString());
            assertFalse(healthJson.get("boot_id").getAsString().isBlank());
            assertFalse(healthJson.get("world_open").getAsBoolean());

            java.net.URI mcpUri1 = java.net.URI.create("http://127.0.0.1:" + port1 + "/mcp");
            var staleResp = http.send(
                    java.net.http.HttpRequest.newBuilder(mcpUri1)
                            .header("Content-Type", "application/json")
                            .header("Mcp-Session-Id", "stale-sid-999")
                            .POST(java.net.http.HttpRequest.BodyPublishers.ofString("{\"jsonrpc\":\"2.0\",\"id\":99,\"method\":\"tools/list\"}"))
                            .build(),
                    java.net.http.HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            assertEquals(404, staleResp.statusCode());
            JsonObject errJson = JsonParser.parseString(staleResp.body()).getAsJsonObject();
            assertEquals(99, errJson.get("id").getAsInt());

            // Simulate server restart on a second EmbeddedMcpServer with stale sid held by McpStdioBridge
            java.util.concurrent.atomic.AtomicReference<String> sidRef = new java.util.concurrent.atomic.AtomicReference<>("stale-sid-from-prev-boot");
            Object reinitLock = new Object();
            String replayed = McpStdioBridge.forwardHttpRpc(
                    http, mcpUri1, "{\"jsonrpc\":\"2.0\",\"id\":77,\"method\":\"tools/list\"}", sidRef, reinitLock);
            assertNotNull(replayed);
            JsonObject replayedJson = JsonParser.parseString(replayed).getAsJsonObject();
            assertEquals(77, replayedJson.get("id").getAsInt());
            assertTrue(replayedJson.has("result") && replayedJson.getAsJsonObject("result").has("tools"));
            assertFalse(sidRef.get().isBlank());
            assertFalse("stale-sid-from-prev-boot".equals(sidRef.get()));

            srv2 = new EmbeddedMcpServer(null);
            srv2.start("127.0.0.1", 0);
            java.net.URI mcpUri2 = java.net.URI.create("http://127.0.0.1:" + srv2.getBoundPort() + "/mcp");
            String sidFromSrv1 = sidRef.get();
            String replayedAfterRestart = McpStdioBridge.forwardHttpRpc(
                    http, mcpUri2, "{\"jsonrpc\":\"2.0\",\"id\":88,\"method\":\"ping\"}", sidRef, reinitLock);
            JsonObject pingJson = JsonParser.parseString(replayedAfterRestart).getAsJsonObject();
            assertEquals(88, pingJson.get("id").getAsInt());
            assertTrue(pingJson.has("result"));
            assertFalse(sidFromSrv1.equals(sidRef.get()));

            // 3. Offline-start case: bridge started with empty sessionIdRef before Minecraft came up
            java.util.concurrent.atomic.AtomicReference<String> emptySidRef = new java.util.concurrent.atomic.AtomicReference<>("");
            String offlineRecovered = McpStdioBridge.forwardHttpRpc(
                    http, mcpUri2, "{\"jsonrpc\":\"2.0\",\"id\":101,\"method\":\"tools/list\"}", emptySidRef, reinitLock);
            JsonObject recoveredJson = JsonParser.parseString(offlineRecovered).getAsJsonObject();
            assertEquals(101, recoveredJson.get("id").getAsInt());
            assertTrue(recoveredJson.has("result") && recoveredJson.getAsJsonObject("result").has("tools"));
            assertFalse(emptySidRef.get().isBlank());
        } finally {
            srv1.stop();
            if (srv2 != null) srv2.stop();
        }
    }

    @Test
    void mfControlCommandAndStandaloneSenderParsingEnforceTokenBoundaries() {
        assertNull(MineFriendRuntime.parseMfControlCommand("!mf paused vex"));
        assertNull(MineFriendRuntime.parseMfControlCommand("!mf"));
        assertNull(MineFriendRuntime.parseMfControlCommand("please !mf pause"));

        String[] cmd = MineFriendRuntime.parseMfControlCommand("  !mf   pause  Vex  vex  ");
        assertNotNull(cmd);
        assertEquals("pause", cmd[0]);
        assertTrue(MineFriendRuntime.matchesMfTarget(cmd[1], "vex", "Vex"));
        assertFalse(MineFriendRuntime.matchesMfTarget("vex", "vex_alpha", "VexAlpha"));

        assertEquals("PlayerOne", MineFriendRuntime.extractStandaloneChatSender("<PlayerOne> !mf pause"));
        assertEquals("!mf pause", MineFriendRuntime.extractStandaloneChatBody("<PlayerOne> !mf pause"));
        assertEquals("PlayerTwo", MineFriendRuntime.extractStandaloneChatSender("[PlayerTwo] !mf resume"));
        assertEquals("!mf resume", MineFriendRuntime.extractStandaloneChatBody("[PlayerTwo] !mf resume"));
        assertEquals("", MineFriendRuntime.extractStandaloneChatSender("public text !mf pause"));
    }

    @Test
    void moodAndRelationshipAreBoundedNullDeletableAndOmittedWhenEmpty(@TempDir Path tmp) {
        Path rootDir = tmp.resolve("mine-friend-root");
        MineFriendConfig rootCfg = MineFriendConfig.load(rootDir);
        rootCfg.setActiveParamsJson("{\"reflexes\":[\"skills/should_not_inherit\"]}", true);
        MineFriendConfig compCfg = MineFriendConfig.loadCompanion(rootDir.resolve("companions/nova"), rootCfg);
        assertEquals("{}", compCfg.getActiveParamsJson(), "Companion config must never inherit root activeParamsJson");

        AgentStateService st = new AgentStateService(compCfg.getBaseDir());
        JsonObject emptyBn = st.buildCognitiveBottleneckJson(5);
        assertFalse(emptyBn.has("mood"), "Empty mood must be omitted from cognitive_bottleneck");
        assertFalse(emptyBn.has("relationship"), "Empty relationship must be omitted from cognitive_bottleneck");

        st.patchMoodFromJson("{\"feeling\":\"irritable\",\"note\":\"short\"}", true);
        JsonObject populatedBn = st.buildCognitiveBottleneckJson(5);
        assertTrue(populatedBn.has("mood"));
        assertEquals("irritable", populatedBn.getAsJsonObject("mood").get("feeling").getAsString());

        st.patchMoodFromJson("{\"note\":null}", true);
        JsonObject afterDel = st.buildCognitiveBottleneckJson(5).getAsJsonObject("mood");
        assertFalse(afterDel.has("note"), "null value must delete key from mood");
        assertTrue(afterDel.has("feeling"));

        StringBuilder many = new StringBuilder("{");
        for (int i = 0; i < 18; i++) {
            if (i > 0) many.append(",");
            many.append("\"k").append(i).append("\":\"v").append(i).append("\"");
        }
        many.append("}");
        JsonObject capped = st.patchMoodFromJson(many.toString(), true);
        assertTrue(capped.size() <= 12, "mood keys must be capped at 12, got " + capped.size());

        String huge = "{\"big\":\"" + "x".repeat(4100) + "\"}";
        assertThrows(IllegalArgumentException.class, () -> st.patchRelationshipFromJson(huge, true));

        st.upsertSelfGoal("g1", "Build shelter", "high", "active", "", "");
        st.demoteActiveSelfGoalsOnStartup();
        JsonObject afterDemote = st.buildCognitiveBottleneckJson(5);
        JsonArray goals = afterDemote.getAsJsonArray("self_goals");
        assertEquals(1, goals.size());
        assertEquals("queued", goals.get(0).getAsJsonObject().get("status").getAsString());
    }

    @Test
    void hardeningSecurityPoliciesKeyLengthAndSlashLockout(@TempDir Path tmp) throws Exception {
        MineFriendConfig rootCfg = MineFriendConfig.load(tmp.resolve("sec_root"));
        assertFalse(rootCfg.getServerAdminToken().isBlank(),
                "serverAdminToken must always be pre-generated even on loopback");
        assertFalse(rootCfg.isAllowSlashCommands());

        // 16-char companion key normalization matches both create and lookup
        ServerCompanionManager mgr = new ServerCompanionManager();
        mgr.initialize(rootCfg.getBaseDir(), rootCfg, null);
        CompanionInstance created = mgr.getOrCreateCompanion("VeryLongCompanionNick20", "tok", "tabula_rasa");
        assertNotNull(created);
        assertEquals(16, created.getKey().length());
        CompanionInstance found = mgr.getExistingCompanion("VeryLongCompanionNick20");
        assertEquals(created, found, "Lookup with 20-char name must resolve 16-char normalized companion key");

        // Identity validation blocks impersonating configured friend
        rootCfg.setFriendUsername("triminum");
        assertThrows(IllegalArgumentException.class,
                () -> CompanionInstance.validateCompanionIdentityName(null, "TriMinuM", rootCfg));
        CompanionInstance.validateCompanionIdentityName(null, "Nova", rootCfg);

        // Offline tools schema omits MCP allow_slash_commands toggle
        try (InputStream in = PersistenceAndSecurityTest.class.getResourceAsStream("/minefriend-tools-schema.json")) {
            assertNotNull(in);
            JsonObject doc = JsonParser.parseString(new String(in.readAllBytes(), StandardCharsets.UTF_8)).getAsJsonObject();
            JsonObject connProps = null;
            for (var el : doc.getAsJsonArray("tools")) {
                JsonObject t = el.getAsJsonObject();
                if ("manage_connection".equals(t.get("name").getAsString())) {
                    connProps = t.getAsJsonObject("inputSchema").getAsJsonObject("properties");
                }
            }
            assertNotNull(connProps);
            assertFalse(connProps.has("allow_slash_commands"),
                    "allow_slash_commands toggle must not be exposed via MCP schema");
        }
    }

    private static void assertStrictJsonSchemaNode(String path, JsonObject node) {
        if (node == null) return;
        String type = node.has("type") && node.get("type").isJsonPrimitive() ? node.get("type").getAsString() : "";
        if ("array".equals(type)) {
            assertTrue(node.has("items") && node.get("items").isJsonObject(), path + " array must declare 'items'");
            assertStrictJsonSchemaNode(path + ".items", node.getAsJsonObject("items"));
        } else if ("object".equals(type)) {
            boolean hasProps = node.has("properties") && node.get("properties").isJsonObject()
                    && node.getAsJsonObject("properties").size() > 0;
            boolean hasAddProps = node.has("additionalProperties") && node.get("additionalProperties").isJsonPrimitive()
                    && node.get("additionalProperties").getAsBoolean();
            assertTrue(hasProps || hasAddProps, path + " object must declare non-empty properties or additionalProperties=true");
            if (node.has("properties") && node.get("properties").isJsonObject()) {
                for (var entry : node.getAsJsonObject("properties").entrySet()) {
                    if (entry.getValue().isJsonObject()) {
                        assertStrictJsonSchemaNode(path + "." + entry.getKey(), entry.getValue().getAsJsonObject());
                    }
                }
            }
        }
    }

    @Test
    void autoRespawnClampAndSeenBlockIdsLruPersistence(@TempDir Path tmp) {
        MineFriendConfig cfg = MineFriendConfig.load(tmp.resolve("cfg_v36"));
        assertEquals(75, cfg.getAutoRespawnAfterSec());
        cfg.setAutoRespawnAfterSec(999);
        assertEquals(600, cfg.getAutoRespawnAfterSec());
        cfg.setAutoRespawnAfterSec(-5);
        assertEquals(0, cfg.getAutoRespawnAfterSec());
        cfg.setAutoRespawnAfterSec(90);
        cfg.saveSync();
        assertEquals(90, MineFriendConfig.load(tmp.resolve("cfg_v36")).getAutoRespawnAfterSec());

        AgentStateService st = new AgentStateService(cfg.getBaseDir());
        assertTrue(st.markSeenBlockIdIfNew("mod:a", 3));
        assertFalse(st.markSeenBlockIdIfNew("mod:a", 3));
        assertTrue(st.markSeenBlockIdIfNew("mod:b", 3));
        assertTrue(st.markSeenBlockIdIfNew("mod:c", 3));
        assertTrue(st.markSeenBlockIdIfNew("mod:d", 3)); // evicts mod:a
        assertEquals(3, st.getSeenBlockIdsCount());
        st.flush();

        AgentStateService reloaded = new AgentStateService(cfg.getBaseDir());
        assertFalse(reloaded.markSeenBlockIdIfNew("mod:b", 3), "LRU entries should survive disk reload");
        assertTrue(reloaded.markSeenBlockIdIfNew("mod:a", 3), "Evicted entry mod:a should count as new again");
    }

    @Test
    void v361AutoRejoinStdioTokenAndSchemaParity(@TempDir Path tmp) throws Exception {
        Path cfgRoot = tmp.resolve("cfg_v361");
        MineFriendConfig cfg = MineFriendConfig.load(cfgRoot);
        assertFalse(cfg.isAutoRejoinOnServerStart());
        cfg.setAutoRejoinOnServerStart(true);
        cfg.saveSync();
        assertTrue(MineFriendConfig.load(cfgRoot).isAutoRejoinOnServerStart());

        // McpStdioBridge reads serverAdminToken from config.json cleanly
        Path cfgFile = cfg.getBaseDir().resolve("config.json");
        assertEquals(cfg.getServerAdminToken(), McpStdioBridge.readTokenFromConfigFile(cfgFile));
        assertEquals("", McpStdioBridge.resolveAuthToken(new String[0], "http://example.com:25580/mcp"),
                "Default config token must not auto-send to non-loopback endpoints");

        // EmbeddedMcpServer allows Authorization: Bearer header in CORS and forwards bearer token cleanly
        EmbeddedMcpServer srv = new EmbeddedMcpServer(null);
        srv.start("127.0.0.1", 0);
        try {
            java.net.URI mcpUri = java.net.URI.create("http://127.0.0.1:" + srv.getBoundPort() + "/mcp");
            java.net.http.HttpClient http = java.net.http.HttpClient.newHttpClient();
            java.util.concurrent.atomic.AtomicReference<String> sid = new java.util.concurrent.atomic.AtomicReference<>("");
            String reply = McpStdioBridge.forwardHttpRpc(
                    http, mcpUri, "{\"jsonrpc\":\"2.0\",\"id\":202,\"method\":\"ping\"}",
                    sid, new Object(), cfg.getServerAdminToken());
            assertNotNull(reply);
            assertTrue(JsonParser.parseString(reply).getAsJsonObject().has("result"));
        } finally {
            srv.stop();
        }

        // Schema resource matches runtime McpToolSchemaRegistry verbatim
        try (InputStream in = PersistenceAndSecurityTest.class.getResourceAsStream("/minefriend-tools-schema.json")) {
            assertNotNull(in);
            JsonObject diskSchema = JsonParser.parseString(new String(in.readAllBytes(), StandardCharsets.UTF_8)).getAsJsonObject();
            JsonObject liveSchema = JsonParser.parseString(EmbeddedMcpServer.serializeToolsListCompact()).getAsJsonObject();
            assertEquals(liveSchema, diskSchema, "minefriend-tools-schema.json must match McpToolSchemaRegistry");
        }
    }

    @Test
    void emitSignalValidatesTargetCapsAndExcludeCursor() {
        JsonObject ok = new JsonObject();
        ok.addProperty("target", "all");
        ok.addProperty("kind", "brain_update");
        ok.addProperty("text", "Finished sorting");
        ok.addProperty("exclude_cursor", "brain");
        JsonObject metaOk = new JsonObject();
        metaOk.addProperty("count", 6);
        ok.add("meta", metaOk);
        JsonObject built = McpMemoryAndConnectionTools.validateAndBuildSignalData(ok);
        assertEquals("all", built.get("target").getAsString());
        assertEquals("brain", built.get("exclude_cursor").getAsString());

        JsonObject badTarget = new JsonObject();
        badTarget.addProperty("target", "evil_loop");
        badTarget.addProperty("text", "hi");
        assertThrows(IllegalArgumentException.class, () -> McpMemoryAndConnectionTools.validateAndBuildSignalData(badTarget));

        JsonObject badText = new JsonObject();
        badText.addProperty("target", "brain");
        badText.addProperty("text", "x".repeat(1025));
        assertThrows(IllegalArgumentException.class, () -> McpMemoryAndConnectionTools.validateAndBuildSignalData(badText));

        JsonObject badMeta = new JsonObject();
        badMeta.addProperty("target", "brain");
        badMeta.addProperty("text", "hi");
        JsonObject hugeMeta = new JsonObject();
        hugeMeta.addProperty("blob", "z".repeat(4100));
        badMeta.add("meta", hugeMeta);
        assertThrows(IllegalArgumentException.class, () -> McpMemoryAndConnectionTools.validateAndBuildSignalData(badMeta));

        JsonObject nonObjectMeta = new JsonObject();
        nonObjectMeta.addProperty("target", "brain");
        nonObjectMeta.addProperty("text", "hi");
        nonObjectMeta.addProperty("meta", "not-an-object");
        assertThrows(IllegalArgumentException.class, () -> McpMemoryAndConnectionTools.validateAndBuildSignalData(nonObjectMeta));

        JsonObject nonPrimText = new JsonObject();
        nonPrimText.addProperty("target", "brain");
        nonPrimText.add("text", new JsonObject());
        assertThrows(IllegalArgumentException.class, () -> McpMemoryAndConnectionTools.validateAndBuildSignalData(nonPrimText));
    }

    @Test
    void defaultGameModeWhitelistInheritanceAndMcpEarlyRejection(@TempDir Path tmp) throws Exception {
        Path rootDir = tmp.resolve("gm_srv");
        MineFriendConfig rootCfg = MineFriendConfig.load(rootDir);
        assertEquals("survival", rootCfg.getDefaultGameMode());
        assertEquals("survival", MineFriendConfig.sanitizeGameMode("spectator"));
        assertEquals("survival", MineFriendConfig.sanitizeGameMode("invalid_mode"));
        assertEquals("creative", MineFriendConfig.sanitizeGameMode("  CREATIVE "));
        assertEquals("adventure", MineFriendConfig.sanitizeGameMode("Adventure"));

        rootCfg.setDefaultGameMode("creative");
        assertEquals("creative", rootCfg.getDefaultGameMode());
        MineFriendConfig compCfg = MineFriendConfig.loadCompanion(rootDir.resolve("mine-friend/companions/nova"), rootCfg);
        assertEquals("creative", compCfg.getDefaultGameMode());

        // Direct config.json tampering with "spectator" must sanitize back to "survival"
        Path tampered = rootDir.resolve("mine-friend/config.json");
        JsonObject raw = JsonParser.parseString(Files.readString(tampered, StandardCharsets.UTF_8)).getAsJsonObject();
        raw.addProperty("defaultGameMode", "spectator");
        Files.writeString(tampered, raw.toString(), StandardCharsets.UTF_8);
        assertEquals("survival", MineFriendConfig.load(rootDir).getDefaultGameMode());

        // MCP must reject default_game_mode and allow_slash_commands on every action (before early returns)
        McpMemoryAndConnectionTools tools = new McpMemoryAndConnectionTools(null, null);
        for (String act : java.util.List.of("join_world", "authenticate", "configure", "list_companions", "connect")) {
            JsonObject gmArg = new JsonObject();
            gmArg.addProperty("action", act);
            gmArg.addProperty("default_game_mode", "creative");
            JsonObject gmRes = tools.callManageConnection("sid", gmArg);
            assertTrue(gmRes.has("isError") && gmRes.get("isError").getAsBoolean(),
                    "Expected default_game_mode rejection on action=" + act + ", got: " + gmRes);

            JsonObject cmdArg = new JsonObject();
            cmdArg.addProperty("action", act);
            cmdArg.addProperty("allow_slash_commands", true);
            JsonObject cmdRes = tools.callManageConnection("sid", cmdArg);
            assertTrue(cmdRes.has("isError") && cmdRes.get("isError").getAsBoolean(),
                    "Expected allow_slash_commands rejection on action=" + act + ", got: " + cmdRes);
        }
    }

    @Test
    void v381McpMaxWaitTemperamentDrivesRollingStatsAndTaskSource(@TempDir Path rootDir) throws Exception {
        // 1. mcpMaxWaitSec default, clamping, and MCP lockout
        MineFriendConfig cfg = MineFriendConfig.load(rootDir);
        assertEquals(55, cfg.getMcpMaxWaitSec());
        cfg.setMcpMaxWaitSec(1);
        assertEquals(5, cfg.getMcpMaxWaitSec());
        cfg.setMcpMaxWaitSec(999);
        assertEquals(300, cfg.getMcpMaxWaitSec());
        cfg.setMcpMaxWaitSec(0);
        assertEquals(55, cfg.getMcpMaxWaitSec());

        McpMemoryAndConnectionTools connTools = new McpMemoryAndConnectionTools(null, null);
        for (String key : java.util.List.of("mcp_max_wait_sec", "mcpMaxWaitSec")) {
            JsonObject arg = new JsonObject();
            arg.addProperty("action", "configure");
            arg.addProperty(key, 200);
            JsonObject res = connTools.callManageConnection("sid", arg);
            assertTrue(res.has("isError") && res.get("isError").getAsBoolean(),
                    "Expected rejection for " + key + ", got: " + res);
        }

        // 2. AgentStateService drives NaN/Infinity safety, null deletion, bounds, and temperament omission
        Path ws = cfg.getBaseDir();
        AgentStateService st = new AgentStateService(ws);
        assertFalse(st.buildCognitiveBottleneckJson(4).has("temperament"),
                "Empty temperament must be omitted from cognitive_bottleneck");

        JsonObject dUpdated = st.patchDrivesFromJson(
                "{\"autonomy\":0.82,\"legacy\":0.5,\"over\":2.5,\"under\":-1.0,\"bad\":\"str\"}", true);
        assertEquals(0.82, dUpdated.get("autonomy").getAsDouble(), 0.001);
        assertEquals(1.0, dUpdated.get("over").getAsDouble(), 0.001);
        assertEquals(0.0, dUpdated.get("under").getAsDouble(), 0.001);
        assertFalse(dUpdated.has("bad"));
        JsonObject dDel = st.patchDrivesFromJson("{\"legacy\":null}", true);
        assertFalse(dDel.has("legacy"));

        // Non-finite numbers passed directly into patchDrivesFromJson must be ignored and never break GSON serialization
        st.patchDrivesFromJson("{\"autonomy\":1e500}", true);
        assertEquals(0.82, st.readAll().getAsJsonObject("wm").getAsJsonObject("drives").get("autonomy").getAsDouble(), 0.001);

        JsonObject tUpdated = st.patchTemperamentFromJson("{\"exploration\":1.6,\"low\":0.01,\"high\":5.0,\"rm\":1.0}", true);
        assertEquals(1.6, tUpdated.get("exploration").getAsDouble(), 0.001);
        assertEquals(0.1, tUpdated.get("low").getAsDouble(), 0.001);
        assertEquals(2.0, tUpdated.get("high").getAsDouble(), 0.001);
        assertTrue(st.buildCognitiveBottleneckJson(4).has("temperament"));
        JsonObject tDel = st.patchTemperamentFromJson("{\"rm\":null}", true);
        assertFalse(tDel.has("rm"));

        // 3. Monotonic seenBlocksTotal past LRU cap
        for (int i = 0; i < 5; i++) {
            assertTrue(st.markSeenBlockIdIfNew("mod:block_" + i, 3));
        }
        assertEquals(3, st.getSeenBlockIdsCount());
        assertEquals(5L, st.getSeenBlocksTotalCount());
        assertEquals("mod:block_4", st.getLastNovelBlockId());
        assertTrue(st.getLastNovelBlockAtMs() > 0L);

        // 4. SkillStatsService rolling 16-outcome buffer survives code hash reset
        dev.minefriend.brain.SkillStatsService stats = new dev.minefriend.brain.SkillStatsService(ws);
        stats.recordSuccess("skills/chop", "hash1", 1200L);
        stats.recordFailure("skills/chop", "hash1", "stall", "stuck");
        stats.onModuleSourceChanged("skills/chop", "module.exports = { tick: function() { return 'SUCCESS'; } };");
        JsonObject sum = JsonParser.parseString(stats.getCachedSummaryJson()).getAsJsonObject();
        assertEquals(2, sum.get("recent_window_size").getAsInt());
        assertEquals(1, sum.get("recent_ok").getAsInt());
        assertEquals(1, sum.get("recent_fail").getAsInt());
        assertEquals(1, sum.get("recent_stall").getAsInt());
        assertEquals(-1, sum.get("recent_streak").getAsInt());

        // 5. JsTaskQueue source whitelist, parent inheritance on pushFromJs, and history
        dev.minefriend.events.EventBusQueue bus = new dev.minefriend.events.EventBusQueue();
        dev.minefriend.brain.JsBrainEngine jb = new dev.minefriend.brain.JsBrainEngine(cfg, bus);
        try {
            jb.setAgentStateService(st);
            JsonObject parent = new JsonObject();
            parent.addProperty("module", "skills/parent");
            parent.addProperty("source", "friend");
            jb.enqueueTask(parent, false);
            assertEquals("friend", jb.getTaskQueueHeadSummary().get("source").getAsString());

            JsonObject invalidSrc = new JsonObject();
            invalidSrc.addProperty("module", "skills/sub");
            invalidSrc.addProperty("source", "evil_override");
            jb.enqueueTask(invalidSrc, false);
            JsonObject hist = JsonParser.parseString(jb.getTaskSourceHistoryJson()).getAsJsonObject();
            assertEquals("friend", hist.get("active_source").getAsString());
        } finally {
            jb.shutdown();
        }
    }

    @Test
    void perceptionPolicyFakePlayerFilterAndNullSafety() {
        assertFalse(dev.minefriend.world.PerceptionPolicy.isRealHumanPlayer(null));
        assertFalse(dev.minefriend.world.PerceptionPolicy.isFakePlayerClass(null));
        assertFalse(dev.minefriend.world.PerceptionPolicy.isFakePlayerClass(String.class));
        assertTrue(dev.minefriend.world.PerceptionPolicy.isFakePlayerClass(TestFakePlayer.class));
        assertFalse(dev.minefriend.world.PerceptionPolicy.hasVisualEntityLos(null, null, null));
    }

    private static final class TestFakePlayer {}
}
