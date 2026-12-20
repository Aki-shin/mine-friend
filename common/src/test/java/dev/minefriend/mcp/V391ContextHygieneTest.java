package dev.minefriend.mcp;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.minefriend.brain.DefaultBrainLibrary;
import dev.minefriend.brain.JsBrainEngine;
import dev.minefriend.brain.JsSkillCatalogService;
import dev.minefriend.config.MineFriendConfig;
import dev.minefriend.events.EventBusQueue;
import dev.minefriend.memory.AgentStateService;
import dev.minefriend.memory.AtomicFileStore;
import dev.minefriend.server.StateDiffTracker;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Executors;

import static org.junit.jupiter.api.Assertions.*;

class V391ContextHygieneTest {

    private static JsonObject baseSnap(String dim, String biome, double x, double y, double z, boolean objPos) {
        JsonObject snap = new JsonObject();
        snap.addProperty("in_world", true);
        snap.addProperty("dimension", dim);
        snap.addProperty("biome", biome);
        JsonObject self = new JsonObject();
        if (objPos) {
            JsonObject pos = new JsonObject();
            pos.addProperty("x", x);
            pos.addProperty("y", y);
            pos.addProperty("z", z);
            self.add("pos", pos);
        } else {
            JsonArray pos = new JsonArray();
            pos.add(x);
            pos.add(y);
            pos.add(z);
            self.add("pos", pos);
        }
        self.addProperty("health", 20.0);
        self.addProperty("food", 20);
        JsonObject inv = new JsonObject();
        inv.addProperty("minecraft:cobblestone", 12);
        self.add("inventory_totals", inv);
        snap.add("self", self);
        JsonObject scene = new JsonObject();
        scene.addProperty("mode", "outdoor");
        snap.add("scene", scene);
        return snap;
    }

    @Test
    void stateDiffTrackerResyncEpochStaleGuardAndReset() {
        StateDiffTracker dt = new StateDiffTracker();
        assertEquals(1, dt.getCursorEpoch("brain"));
        assertFalse(dt.hasBaseline("brain"));

        JsonObject snap1 = baseSnap("minecraft:overworld", "minecraft:plains", 10, 64, 20, true);
        JsonObject d1 = dt.computeAndAdvance("brain", snap1, null, "behaviors/kernel", "idle", "", Set.of(), null, true, 1);
        assertTrue(d1.get("first_snapshot").getAsBoolean());
        assertEquals(1, d1.get("cursor_epoch").getAsInt());
        assertTrue(dt.hasBaseline("brain"));

        assertTrue(dt.shouldEmitPersona("brain", 1, "I am Nova."));
        assertFalse(dt.shouldEmitPersona("brain", 1, "I am Nova."));
        assertTrue(dt.shouldEmitRecalledLtm("brain", 1, "[{\"id\":\"base\"}]"));
        assertFalse(dt.shouldEmitRecalledLtm("brain", 1, "[{\"id\":\"base\"}]"));
        assertTrue(dt.shouldEmitScene("brain", 1, "sig-1"));
        assertFalse(dt.shouldEmitScene("brain", 1, "sig-1"));
        dt.recordSentSceneSectorKey("brain", 1, "minecraft:overworld|0,4,1|minecraft:plains");
        dt.advanceFriendActionSeq("brain", 1, 7L);
        dt.recordSentStmSeq("brain", 1, 42L);
        dt.recordBytesOnly("brain", 1, 150_000L);

        // Resync increments epoch and clears everything in-place
        int epoch2 = dt.resyncCursor("brain");
        assertEquals(2, epoch2);
        assertFalse(dt.hasBaseline("brain"));
        assertEquals(-1L, dt.getLastStmSeq("brain"));
        assertEquals(0L, dt.getMaxFriendActionSeq("brain"));
        assertEquals("", dt.getLastSceneSectorKey("brain"));

        // Stale epoch-1 request MUST NOT poison epoch 2
        JsonObject stale = dt.computeAndAdvance("brain", snap1, null, "behaviors/kernel", "idle", "", Set.of(), null, true, 1);
        assertTrue(stale.has("stale_epoch") && stale.get("stale_epoch").getAsBoolean());
        assertFalse(dt.hasBaseline("brain"));
        dt.recordSentPersona("brain", 1, "OLD_STALE");
        dt.recordSentStmSeq("brain", 1, 999L);
        assertEquals(-1L, dt.getLastStmSeq("brain"));
        assertTrue(dt.shouldEmitPersona("brain", 2, "OLD_STALE"));
        assertTrue(dt.shouldEmitScene("brain", 2, "sig-1"));

        // First snapshot with null worldSnapshot still reports snapshot_unavailable and MUST NOT commit a hollow baseline
        JsonObject nullDiff = dt.computeAndAdvance("fresh_null", null, null, "", "", "", Set.of(), null, true, 1);
        assertTrue(nullDiff.get("first_snapshot").getAsBoolean());
        assertTrue(nullDiff.get("snapshot_unavailable").getAsBoolean());
        assertFalse(dt.hasBaseline("fresh_null"));

        // hasSelf: false -> true emits self_appeared
        JsonObject noSelfSnap = new JsonObject();
        noSelfSnap.addProperty("in_world", false);
        dt.computeAndAdvance("respawn_c", noSelfSnap, null, "", "", "", Set.of(), null, true, 1);
        JsonObject spawnedDiff = dt.computeAndAdvance("respawn_c", snap1, null, "behaviors/kernel", "idle", "", Set.of(), null, true, 1);
        assertTrue(spawnedDiff.has("self_appeared") && spawnedDiff.get("self_appeared").getAsBoolean());

        // recordSentStmSeq is monotonic
        dt.recordSentStmSeq("brain", 2, 10L);
        dt.recordSentStmSeq("brain", 2, 5L);
        assertEquals(10L, dt.getLastStmSeq("brain"));

        // Long cursor keys sharing a 64-char prefix do NOT collide
        String prefix = "a".repeat(70);
        dt.recordSentStmSeq(prefix + "_one", 1, 11L);
        dt.recordSentStmSeq(prefix + "_two", 1, 22L);
        assertEquals(11L, dt.getLastStmSeq(prefix + "_one"));
        assertEquals(22L, dt.getLastStmSeq(prefix + "_two"));

        // reset() clears all cursors completely
        dt.reset();
        assertFalse(dt.hasBaseline("brain"));
        assertEquals(1, dt.getCursorEpoch("brain"));
        assertEquals(-1L, dt.getLastStmSeq("brain"));
    }

    @Test
    void extractSceneSectorKeyHandlesJsonObjectAndJsonArray() {
        JsonObject objSnap = baseSnap("minecraft:overworld", "minecraft:savanna", 33.4, 63.0, -17.2, true);
        assertEquals("minecraft:overworld|2,3,-2|minecraft:savanna", McpWorldAndScriptTools.extractSceneSectorKey(objSnap));

        JsonObject arrSnap = baseSnap("minecraft:the_nether", "minecraft:crimson_forest", 16.0, 80.0, 0.0, false);
        assertEquals("minecraft:the_nether|1,5,0|minecraft:crimson_forest", McpWorldAndScriptTools.extractSceneSectorKey(arrSnap));

        JsonObject badSnap = baseSnap("minecraft:overworld", "minecraft:plains", 0, 0, 0, true);
        badSnap.getAsJsonObject("self").getAsJsonObject("pos").addProperty("x", "not_a_number");
        assertEquals("", McpWorldAndScriptTools.extractSceneSectorKey(badSnap));
    }

    @Test
    void agentStateStmLegacyMigrationRepeatBumpAndMonotonicSummarize(@TempDir Path tmp) throws Exception {
        Path memDir = tmp.resolve("memory");
        Files.createDirectories(memDir);
        // Simulate pre-v3.9.1 stm.json without nextSeq or episode seq
        String legacyStm = "{\"sessionSummary\":\"Old summary\",\"unconsolidatedCount\":2,\"episodes\":["
                + "{\"ts\":\"10:00:00\",\"kind\":\"chat\",\"text\":\"hi\"},"
                + "{\"ts\":\"10:01:00\",\"kind\":\"note\",\"text\":\"found iron\"}"
                + "]}";
        Files.writeString(memDir.resolve("stm.json"), legacyStm, StandardCharsets.UTF_8);

        AgentStateService st = new AgentStateService(tmp);
        try {
            AgentStateService.StmSlice first = st.sliceRecentStm(6, -1L);
            assertEquals(2, first.episodes().size());
            assertEquals(1L, first.episodes().get(0).getAsJsonObject().get("seq").getAsLong());
            assertEquals(2L, first.episodes().get(1).getAsJsonObject().get("seq").getAsLong());
            assertEquals(2L, first.maxEmittedSeq());

            // No new episodes since seq 2
            AgentStateService.StmSlice none = st.sliceRecentStm(6, 2L);
            assertEquals(0, none.episodes().size());
            assertEquals(0, none.omittedCount());

            // Repeat coalescing bumps seq so incremental cursors still see repeat++
            st.pushStm("note", "found iron", 0, 0, 0);
            AgentStateService.StmSlice afterRepeat = st.sliceRecentStm(6, 2L);
            assertEquals(1, afterRepeat.episodes().size());
            assertEquals(2, afterRepeat.episodes().get(0).getAsJsonObject().get("repeat").getAsInt());
            assertEquals(3L, afterRepeat.episodes().get(0).getAsJsonObject().get("seq").getAsLong());

            // summarizeOlderStm(keepRecent=0) MUST NOT reset nextSeq
            st.summarizeOlderStm("Consolidated", 0);
            st.pushStm("note", "after summarize", 0, 0, 0);
            AgentStateService.StmSlice afterSum = st.sliceRecentStm(6, 3L);
            assertEquals(1, afterSum.episodes().size());
            assertEquals(4L, afterSum.episodes().get(0).getAsJsonObject().get("seq").getAsLong());

            // Omitted count when unseen > cap
            for (int i = 0; i < 8; i++) {
                st.pushStm("note", "ep-" + i, 0, 0, 0);
            }
            AgentStateService.StmSlice capped = st.sliceRecentStm(3, 4L);
            assertEquals(3, capped.episodes().size());
            assertEquals(5, capped.omittedCount());
        } finally {
            st.flush();
            AtomicFileStore.flushAll();
        }
    }

    @Test
    void compactBottleneckDedupsWithoutEmptySentinelsAndWorldSummaryIncludesInitialInventory(@TempDir Path tmp) {
        AgentStateService st = new AgentStateService(tmp);
        try {
            StateDiffTracker dt = new StateDiffTracker();
            // Empty persona/recalled_ltm/session_summary must NOT produce *_unchanged: true
            JsonObject bEmpty1 = McpWorldAndScriptTools.buildCompactBottleneck(st, null, null, List.of(), 6, dt, "brain", 1);
            JsonObject bEmpty2 = McpWorldAndScriptTools.buildCompactBottleneck(st, null, null, List.of(), 6, dt, "brain", 1);
            assertFalse(bEmpty2.has("persona_unchanged"));
            assertFalse(bEmpty2.has("recalled_ltm_unchanged"));
            assertFalse(bEmpty2.has("session_summary_unchanged"));
            assertFalse(bEmpty2.has("recent_stm_unchanged"));
            assertEquals(0, bEmpty1.getAsJsonArray("recent_stm").size());

            // Populate non-empty persona, summary, STM
            st.setPersona("Curious builder");
            st.pushStm("note", "built bridge", 1, 64, 2);
            st.summarizeOlderStm("Session A", 1);

            JsonObject bFull = McpWorldAndScriptTools.buildCompactBottleneck(st, null, null, List.of(), 6, dt, "brain", 1);
            assertEquals("Curious builder", bFull.get("persona").getAsString());
            assertEquals("Session A", bFull.get("session_summary").getAsString());
            assertEquals(1, bFull.getAsJsonArray("recent_stm").size());

            JsonObject bDedup = McpWorldAndScriptTools.buildCompactBottleneck(st, null, null, List.of(), 6, dt, "brain", 1);
            assertTrue(bDedup.get("persona_unchanged").getAsBoolean());
            assertFalse(bDedup.has("persona"));
            assertTrue(bDedup.get("session_summary_unchanged").getAsBoolean());
            assertTrue(bDedup.get("recent_stm_unchanged").getAsBoolean());

            // Resync forces full re-emission
            int ep2 = dt.resyncCursor("brain");
            JsonObject bAfterResync = McpWorldAndScriptTools.buildCompactBottleneck(st, null, null, List.of(), 6, dt, "brain", ep2);
            assertEquals("Curious builder", bAfterResync.get("persona").getAsString());
            assertEquals(1, bAfterResync.getAsJsonArray("recent_stm").size());

            // Initial world_summary includes inventory_totals
            JsonObject snap = baseSnap("minecraft:overworld", "minecraft:plains", 10, 64, 20, true);
            JsonObject wsInitial = McpWorldAndScriptTools.buildCompactWorldSummary(snap, "s1", null, dt, "brain", ep2, true);
            assertTrue(wsInitial.getAsJsonObject("self").has("inventory_totals"));
            assertTrue(wsInitial.has("scene"));
            JsonObject wsLater = McpWorldAndScriptTools.buildCompactWorldSummary(snap, "s1", null, dt, "brain", ep2, false);
            assertFalse(wsLater.getAsJsonObject("self").has("inventory_totals"));
            assertTrue(wsLater.get("scene_unchanged").getAsBoolean());
        } finally {
            st.flush();
            AtomicFileStore.flushAll();
        }
    }

    @Test
    void skillsIndexIncludesQueriesCustomCognitionAndPreventsFolderStarvation(@TempDir Path tmp) throws Exception {
        DefaultBrainLibrary.ensureUnpacked(tmp);
        Files.createDirectories(tmp.resolve("skills"));
        Files.createDirectories(tmp.resolve("mechanics"));
        Files.createDirectories(tmp.resolve("motor"));
        Files.createDirectories(tmp.resolve("queries"));
        Files.createDirectories(tmp.resolve("cognition"));

        // Write 65 skills to trigger truncation
        for (int i = 0; i < 65; i++) {
            Files.writeString(tmp.resolve("skills/s_" + String.format("%02d", i) + ".js"),
                    "// @skill: Skill " + i + "\n// @params: {n?:int}\nmodule.exports = { tick: function() { return 'SUCCESS'; } };\n",
                    StandardCharsets.UTF_8);
        }
        Files.writeString(tmp.resolve("mechanics/mod_io.js"),
                "// @library\n// @skill: Mod IO\nmodule.exports = { ok: true };\n", StandardCharsets.UTF_8);
        Files.writeString(tmp.resolve("motor/nav.js"),
                "// @library\n// @skill: Nav\nmodule.exports = { ok: true };\n", StandardCharsets.UTF_8);
        Files.writeString(tmp.resolve("queries/scan_ores.js"),
                "// @query: Scan ores\n// @params: {r?:int}\nmodule.exports = function() { return []; };\n", StandardCharsets.UTF_8);
        Files.writeString(tmp.resolve("cognition/custom_watch.js"),
                "// @skill: Custom watch\nmodule.exports = { tick: function() { return 'SUCCESS'; } };\n", StandardCharsets.UTF_8);

        var exec = Executors.newSingleThreadExecutor();
        try {
            JsSkillCatalogService svc = new JsSkillCatalogService(
                    tmp, exec, Set.of("kernel", "body_reflexes"),
                    List.of("skills", "projects", "mechanics", "motor", "behaviors", "queries", "cognition")
            );
            JsonArray idx = svc.buildCompactSkillsIndexJson(null);
            boolean sawMech = false, sawMotor = false, sawQuery = false, sawCog = false, sawTrunc = false;
            for (var el : idx) {
                JsonObject o = el.getAsJsonObject();
                if (o.has("m")) {
                    String m = o.get("m").getAsString();
                    if ("mechanics/mod_io".equals(m)) sawMech = true;
                    if ("motor/nav".equals(m)) sawMotor = true;
                    if ("queries/scan_ores".equals(m)) sawQuery = true;
                    if ("cognition/custom_watch".equals(m)) sawCog = true;
                }
                if (o.has("truncated") && o.get("truncated").getAsBoolean()) {
                    sawTrunc = true;
                    assertTrue(o.has("omitted_by_folder"));
                    assertTrue(o.getAsJsonObject("omitted_by_folder").has("skills"));
                }
            }
            assertTrue(sawMech, "mechanics/* must not be starved by 65 skills");
            assertTrue(sawMotor, "motor/* must not be starved by 65 skills");
            assertTrue(sawQuery, "queries/* must be visible in skills_index");
            assertTrue(sawCog, "custom cognition/* must be visible in skills_index");
            assertTrue(sawTrunc, "truncation marker must be present when >60 entries");
        } finally {
            exec.shutdownNow();
        }
    }

    @Test
    void compactActionStatusOmitsAvailableListsAndWorkspaceDir(@TempDir Path tmp) throws Exception {
        DefaultBrainLibrary.ensureUnpacked(tmp);
        MineFriendConfig cfg = MineFriendConfig.load(tmp);
        EventBusQueue eb = new EventBusQueue();
        JsBrainEngine jb = new JsBrainEngine(cfg, eb);
        try {
            JsonObject task = new JsonObject();
            task.addProperty("module", "skills/nonexistent_noop");
            JsonObject enq = jb.enqueueTask(task, false);
            assertTrue(enq.has("enqueued_task_id"));
            assertTrue(enq.has("task_queue"));
            assertFalse(enq.has("available_skills"));
            assertFalse(enq.has("available_behaviors"));
            assertFalse(enq.has("workspace_dir"));

            JsonObject full = jb.getStatusJson();
            assertTrue(full.has("available_skills"));
            assertTrue(full.has("workspace_dir"));

            JsonObject cleared = jb.clearTaskQueue();
            assertTrue(cleared.has("cleared_tasks"));
            assertTrue(cleared.has("dropped_tasks"));
            assertFalse(cleared.has("available_skills"));
        } finally {
            jb.shutdown();
        }
    }

    @Test
    void contextPressureAudioProxyIdleWeightIsolationAndConfigGuards(@TempDir Path tmp) {
        StateDiffTracker dt = new StateDiffTracker();
        // Single 5-sec WAV base64 (~213 KB) must NOT trigger 180 KB pressure on wakeup 1
        JsonObject p1 = dt.recordWaitDeliveryAndCheckPressure("sensory", 1, 2_000L, 1, 213_000L, false, 180_000, 40);
        assertNull(p1, "Audio proxy must prevent raw base64 WAV from triggering wakeup-1 rotation");

        // Brain cursor isolated from sensory
        JsonObject pb = dt.recordWaitDeliveryAndCheckPressure("brain", 1, 185_000L, 0, 0L, false, 180_000, 40);
        assertNotNull(pb);
        assertEquals("rotate_recommended", pb.get("level").getAsString());
        assertEquals(1, pb.get("cursor_epoch").getAsInt());

        // Re-throttle: small extra delivery does NOT re-emit immediately
        assertNull(dt.recordWaitDeliveryAndCheckPressure("brain", 1, 5_000L, 0, 0L, false, 180_000, 40));
        // +50 KB re-emits
        assertNotNull(dt.recordWaitDeliveryAndCheckPressure("brain", 1, 55_000L, 0, 0L, false, 180_000, 40));

        // Reset on resync
        int ep2 = dt.resyncCursor("brain");
        assertNull(dt.recordWaitDeliveryAndCheckPressure("brain", ep2, 1_000L, 0, 0L, false, 180_000, 40));

        // Weighted idle timeouts trigger pressure (40 * 4 = 160 idle timeouts)
        JsonObject idleP = null;
        for (int i = 0; i < 160 && idleP == null; i++) {
            idleP = dt.recordWaitDeliveryAndCheckPressure("idle_bot", 1, 100L, 0, 0L, true, 180_000, 40);
        }
        assertNotNull(idleP, "Long idle stretches must eventually trigger context_pressure");

        // Config clamping & MCP restriction
        MineFriendConfig cfg = MineFriendConfig.load(tmp);
        cfg.setContextPressureBytes(100);
        assertEquals(32_768, cfg.getContextPressureBytes());
        cfg.setContextPressureBytes(0);
        assertEquals(180_000, cfg.getContextPressureBytes());
        cfg.setContextPressureWakeups(1);
        assertEquals(10, cfg.getContextPressureWakeups());
        cfg.setContextPressureWakeups(0);
        assertEquals(40, cfg.getContextPressureWakeups());

        JsonObject bad = JsonParser.parseString("{\"context_pressure_bytes\":50000}").getAsJsonObject();
        assertNotNull(McpMemoryAndConnectionTools.checkRestrictedConnectionArgs(bad));
        JsonObject bad2 = JsonParser.parseString("{\"contextPressureWakeups\":20}").getAsJsonObject();
        assertNotNull(McpMemoryAndConnectionTools.checkRestrictedConnectionArgs(bad2));
        AtomicFileStore.flushAll();
    }
}
