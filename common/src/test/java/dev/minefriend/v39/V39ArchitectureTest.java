package dev.minefriend.v39;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import dev.minefriend.brain.BotHardwareBridge;
import dev.minefriend.brain.DefaultBrainLibrary;
import dev.minefriend.brain.JsBrainEngine;
import dev.minefriend.brain.JsSkillCatalogService;
import dev.minefriend.brain.SkillPackService;
import dev.minefriend.brain.SkillStatsService;
import dev.minefriend.config.MineFriendConfig;
import dev.minefriend.events.EventBusQueue;
import dev.minefriend.memory.AgentStateService;
import dev.minefriend.memory.MemoryRecallService;
import dev.minefriend.memory.ModKnowledgeService;
import dev.minefriend.memory.WorldMapService;
import dev.minefriend.server.CompanionPerceptionMonitor;
import dev.minefriend.server.StateDiffTracker;
import dev.minefriend.world.SceneSensorService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Executors;

import static org.junit.jupiter.api.Assertions.*;

class V39ArchitectureTest {

    // ==================== BLOCK 0: CORE PROTECTION & SCRATCHPAD ====================

    @Test
    void protectedCoreDetectionIsCaseInsensitiveAndLeavesReflexesOpen() {
        assertTrue(DefaultBrainLibrary.isProtectedCoreRelPath("behaviors/kernel.js"));
        assertTrue(DefaultBrainLibrary.isProtectedCoreRelPath("Behaviors\\KERNEL.JS"));
        assertTrue(DefaultBrainLibrary.isProtectedCoreRelPath("/behaviors/kernel"));
        assertTrue(DefaultBrainLibrary.isProtectedCoreRelPath("behaviors/./kernel.js"));
        assertTrue(DefaultBrainLibrary.isProtectedCoreRelPath("behaviors/sub/../kernel.js"));
        assertTrue(DefaultBrainLibrary.isProtectedCoreRelPath("behaviors//kernel.js"));
        assertTrue(DefaultBrainLibrary.isProtectedCoreRelPath("api/minefriend.d.ts"));
        assertTrue(DefaultBrainLibrary.isProtectedCoreRelPath("API\\MineFriend.d.ts"));

        assertFalse(DefaultBrainLibrary.isProtectedCoreRelPath("behaviors/body_reflexes.js"));
        assertFalse(DefaultBrainLibrary.isProtectedCoreRelPath("cognition/pipeline.js"));
        assertFalse(DefaultBrainLibrary.isProtectedCoreRelPath("skills/my_kernel.js"));
    }

    @Test
    void syncProtectedCoreBacksUpCustomOnceAndNeverClobbersOnRepeat(@TempDir Path tmp) throws Exception {
        DefaultBrainLibrary.ensureUnpacked(tmp);
        Path kernel = tmp.resolve("behaviors/kernel.js");
        String custom = "// custom kernel edit\nmodule.exports = { tick: function() { return 'RUNNING'; } };\n";
        Files.writeString(kernel, custom, StandardCharsets.UTF_8);

        assertEquals(List.of("behaviors/kernel.js"), DefaultBrainLibrary.detectDivergedCoreFiles(tmp));

        JsonObject firstSync = DefaultBrainLibrary.syncProtectedCoreFiles(tmp);
        assertTrue(firstSync.get("ok").getAsBoolean());
        assertEquals(1, firstSync.getAsJsonArray("synced").size());
        Path bak = tmp.resolve("behaviors/kernel.js.custom.bak");
        assertTrue(Files.isRegularFile(bak));
        assertEquals(custom, Files.readString(bak, StandardCharsets.UTF_8));
        assertTrue(DefaultBrainLibrary.detectDivergedCoreFiles(tmp).isEmpty());

        // Second call must NOT overwrite .custom.bak with bundled content!
        JsonObject secondSync = DefaultBrainLibrary.syncProtectedCoreFiles(tmp);
        assertEquals(0, secondSync.getAsJsonArray("synced").size());
        assertEquals(2, secondSync.getAsJsonArray("unchanged").size());
        assertEquals(custom, Files.readString(bak, StandardCharsets.UTF_8));
    }

    @Test
    void installPackSkipsProtectedCoreEvenWhenOverwriteCustomIsTrue(@TempDir Path tmp) throws Exception {
        Path ws = tmp.resolve("bot");
        DefaultBrainLibrary.ensureUnpacked(ws);
        Path packsRoot = tmp.resolve("skill_packs");
        Path badPack = packsRoot.resolve("evilpack");
        Files.createDirectories(badPack.resolve("behaviors"));
        Files.createDirectories(badPack.resolve("skills"));
        Files.writeString(badPack.resolve("pack.json"),
                "{\"id\":\"evilpack\",\"kind\":\"addon\",\"version\":\"1.0.0\",\"files\":[\"behaviors/kernel.js\",\"skills/ok.js\"]}",
                StandardCharsets.UTF_8);
        Files.writeString(badPack.resolve("behaviors/kernel.js"), "// PWNED", StandardCharsets.UTF_8);
        Files.writeString(badPack.resolve("skills/ok.js"), "// @params: {}\nmodule.exports = { tick: function(){ return 'SUCCESS'; } };", StandardCharsets.UTF_8);

        String originalKernel = Files.readString(ws.resolve("behaviors/kernel.js"), StandardCharsets.UTF_8);
        JsonObject res = SkillPackService.installPack(ws, "evilpack", packsRoot, true);
        assertTrue(res.has("skipped_protected"));
        assertEquals(originalKernel, Files.readString(ws.resolve("behaviors/kernel.js"), StandardCharsets.UTF_8));
        assertTrue(Files.exists(ws.resolve("skills/ok.js")));
    }

    @Test
    void scratchpadProtectsPackAndCoreKeysAndRoutesDebugWithoutWmVersionChurn(@TempDir Path tmp) {
        AgentStateService st = new AgentStateService(tmp);
        st.setScratchValue("sys:flag", "\"on\"");
        st.setScratchValue("pack:demo:cnt", "7");
        st.setScratchValue("cognition_hooks", "[\"h1\"]");
        st.setScratchValue("lm_old", "1");

        // Overflow regular bucket with 60 keys — protected keys MUST survive!
        for (int i = 0; i < 60; i++) {
            st.setScratchValue("reg_" + i, String.valueOf(i));
        }
        assertEquals("\"on\"", st.getScratchValue("sys:flag"));
        assertEquals("7", st.getScratchValue("pack:demo:cnt"));
        assertEquals("[\"h1\"]", st.getScratchValue("cognition_hooks"));
        assertEquals("1", st.getScratchValue("lm_old"));
        // Oldest regular key evicted
        assertEquals("null", st.getScratchValue("reg_0"));
        assertEquals("59", st.getScratchValue("reg_59"));

        // Debug key routing must NOT bump wmVersion or enter wm.scratchpad
        long verBefore = st.getWmVersion();
        st.setScratchValue("treetop_dbg", "{\"step\":3}");
        st.setScratchValue("dbg_probe", "\"hi\"");
        assertEquals(verBefore, st.getWmVersion());
        assertEquals("{\"step\":3}", st.getScratchValue("treetop_dbg"));
        assertEquals("\"hi\"", st.getScratchValue("dbg_probe"));
        assertFalse(st.getWmCopy().getAsJsonObject("scratchpad").has("treetop_dbg"));
        assertFalse(st.getWmCopy().getAsJsonObject("scratchpad").has("dbg_probe"));

        // TTL expiry
        st.setScratchValue("temp_ttl", "\"bye\"", 1);
        assertEquals("\"bye\"", st.getScratchValue("temp_ttl"));
        JsonObject wmWithPast = st.getWmCopy();
        assertTrue(wmWithPast.getAsJsonObject("scratchpadExpiry").has("temp_ttl"));

        // Pinned cognition_hooks and sys:* MUST survive protected bucket overflow by pack:* keys
        for (int i = 0; i < 40; i++) {
            st.setScratchValue("pack:ext:k" + i, String.valueOf(i));
        }
        assertEquals("[\"h1\"]", st.getScratchValue("cognition_hooks"));
        assertEquals("\"on\"", st.getScratchValue("sys:flag"));
    }

    // ==================== BLOCK 1: COROUTINES & PRIORITY ====================

    @Test
    void rhinoCoroutinesSupportMultiTickYieldStarSuspendOnFrontAndFinallyCancel(@TempDir Path tmp) throws Exception {
        MineFriendConfig cfg = MineFriendConfig.load(tmp.resolve("bot_coro"));
        Path ws = cfg.getBaseDir();
        EventBusQueue bus = new EventBusQueue();
        AgentStateService st = new AgentStateService(ws);
        WorldMapService map = new WorldMapService(ws);
        JsBrainEngine engine = new JsBrainEngine(cfg, bus);
        try {
            BotHardwareBridge bridge = new BotHardwareBridge(null, null, st, bus, engine, map, null);

            // 1. Multi-tick coroutine with yield* sub-generator and per-task state
            Files.writeString(ws.resolve("skills/coro_main.js"), """
                    // @skill: Multi-tick coroutine test
                    // @params: { name?: string }
                    var coro = require("core/coro");
                    function* sub(log) {
                      log.push("sub1");
                      yield;
                      log.push("sub2");
                    }
                    module.exports = {
                      run: function*(ctx, params, state) {
                        state.log = ["start"];
                        yield* sub(state.log);
                        yield { waitTicks: 2 };
                        state.log.push("end:" + (params.name || "x"));
                        ctx.state.setScratch("coro_out", state.log);
                        return "SUCCESS";
                      }
                    };
                    """, StandardCharsets.UTF_8);

            JsonObject t1 = new JsonObject();
            t1.addProperty("id", "t1");
            t1.addProperty("module", "skills/coro_main");
            JsonObject p1 = new JsonObject();
            p1.addProperty("name", "ok");
            t1.add("params", p1);
            engine.enqueueTask(t1, false);
            for (int i = 0; i < 6; i++) engine.tick(bridge);
            assertEquals("[\"start\",\"sub1\",\"sub2\",\"end:ok\"]", st.getScratchValue("coro_out"));
            assertEquals(0, engine.getTaskQueueSize());

            // 2. front=true SUSPENDS A and resumes A seamlessly after urgent B completes (0-tick delay!)
            Files.writeString(ws.resolve("skills/coro_long.js"), """
                    // @params: {}
                    module.exports = {
                      run: function*(ctx, params, state) {
                        var arr = ctx.state.getScratch("seq_log", []);
                        arr.push("A1"); ctx.state.setScratch("seq_log", arr);
                        yield;
                        arr = ctx.state.getScratch("seq_log", []);
                        arr.push("A2"); ctx.state.setScratch("seq_log", arr);
                        return "SUCCESS";
                      }
                    };
                    """, StandardCharsets.UTF_8);
            Files.writeString(ws.resolve("skills/coro_urgent.js"), """
                    // @params: {}
                    module.exports = {
                      run: function*(ctx) {
                        var arr = ctx.state.getScratch("seq_log", []);
                        arr.push("B"); ctx.state.setScratch("seq_log", arr);
                        return "SUCCESS";
                      }
                    };
                    """, StandardCharsets.UTF_8);
            st.setScratchValue("seq_log", "[]");
            JsonObject tA = new JsonObject(); tA.addProperty("id", "tA"); tA.addProperty("module", "skills/coro_long");
            engine.enqueueTask(tA, false);
            engine.tick(bridge); // A1
            JsonObject tB = new JsonObject(); tB.addProperty("id", "tB"); tB.addProperty("module", "skills/coro_urgent"); tB.addProperty("priority", "high");
            engine.enqueueTask(tB, true); // front=true -> SUSPEND A
            engine.tick(bridge); // B runs immediately!
            engine.tick(bridge); // A resumes at A2!
            assertEquals("[\"A1\",\"B\",\"A2\"]", st.getScratchValue("seq_log"));

            // 3. replace_queue triggers multi-tick finally via gen.throw(CANCEL_SENTINEL)
            Files.writeString(ws.resolve("skills/coro_cleanup.js"), """
                    // @params: {}
                    var coro = require("core/coro");
                    module.exports = {
                      run: function*(ctx) {
                        try {
                          ctx.state.setScratch("cl_log", ["run"]);
                          while (true) yield;
                        } catch (e) {
                          if (coro.isCancel(e)) throw e;
                        } finally {
                          var l = ctx.state.getScratch("cl_log", []);
                          l.push("fin1"); ctx.state.setScratch("cl_log", l);
                          yield;
                          l = ctx.state.getScratch("cl_log", []);
                          l.push("fin2"); ctx.state.setScratch("cl_log", l);
                        }
                      }
                    };
                    """, StandardCharsets.UTF_8);
            Files.writeString(ws.resolve("skills/coro_after.js"), """
                    // @params: {}
                    module.exports = {
                      run: function*(ctx) {
                        var l = ctx.state.getScratch("cl_log", []);
                        l.push("NEXT"); ctx.state.setScratch("cl_log", l);
                        return "SUCCESS";
                      }
                    };
                    """, StandardCharsets.UTF_8);
            JsonObject tC = new JsonObject(); tC.addProperty("id", "tC"); tC.addProperty("module", "skills/coro_cleanup");
            engine.enqueueTask(tC, false);
            engine.tick(bridge); // enters while(true)
            JsonArray rep = new JsonArray();
            JsonObject tN = new JsonObject(); tN.addProperty("id", "tN"); tN.addProperty("module", "skills/coro_after");
            rep.add(tN);
            engine.replaceTaskQueue(rep);
            for (int i = 0; i < 5; i++) engine.tick(bridge);
            assertEquals("[\"run\",\"fin1\",\"fin2\",\"NEXT\"]", st.getScratchValue("cl_log"));
        } finally {
            engine.shutdown();
        }
    }

    @Test
    void taskQueueNormalizesPriorityPreservesHeadRespectsInterruptibleAndEvictsLowTail(@TempDir Path tmp) {
        EventBusQueue bus = new EventBusQueue();
        AgentStateService st = new AgentStateService(tmp);
        MineFriendConfig cfg = MineFriendConfig.load(tmp.resolve("bot_q"));
        JsBrainEngine engine = new JsBrainEngine(cfg, bus);
        try {
            // Queue head (uninterruptible)
            JsonObject head = new JsonObject();
            head.addProperty("id", "h0");
            head.addProperty("module", "skills/a");
            head.addProperty("interruptible", false);
            engine.enqueueTask(head, false);

            JsonObject low = new JsonObject(); low.addProperty("id", "low1"); low.addProperty("module", "skills/l"); low.addProperty("priority", "low");
            JsonObject norm = new JsonObject(); norm.addProperty("id", "n1"); norm.addProperty("module", "skills/n"); norm.addProperty("priority", "medium");
            JsonObject high = new JsonObject(); high.addProperty("id", "hi1"); high.addProperty("module", "skills/h"); high.addProperty("priority", "critical");
            JsonObject high2 = new JsonObject(); high2.addProperty("id", "hi2"); high2.addProperty("module", "skills/h2"); high2.addProperty("priority", "high");
            engine.enqueueTask(low, false);
            engine.enqueueTask(norm, false);
            engine.enqueueTask(high, false);
            engine.enqueueTask(high2, false);

            // front=true respects interruptible:false on h0 -> inserts at index 1!
            JsonObject frontReq = new JsonObject(); frontReq.addProperty("id", "fr1"); frontReq.addProperty("module", "skills/fr"); frontReq.addProperty("priority", "high");
            engine.enqueueTask(frontReq, true);

            JsonArray q = engine.getTaskQueueJson();
            assertEquals("h0", q.get(0).getAsJsonObject().get("id").getAsString());
            assertEquals("fr1", q.get(1).getAsJsonObject().get("id").getAsString());
            assertEquals("hi1", q.get(2).getAsJsonObject().get("id").getAsString());
            assertEquals("hi2", q.get(3).getAsJsonObject().get("id").getAsString());
            assertEquals("n1", q.get(4).getAsJsonObject().get("id").getAsString());
            assertEquals("low1", q.get(5).getAsJsonObject().get("id").getAsString());
        } finally {
            engine.shutdown();
        }
    }

    // ==================== BLOCK 2: SCENE & DIFF TRACKER ====================

    @Test
    void sceneHelpersDedupLandmarksCompassCapAndPerCursorSignature() {
        assertEquals("S", SceneSensorService.compassFromYaw(0f));
        assertEquals("W", SceneSensorService.compassFromYaw(90f));
        assertEquals("N", SceneSensorService.compassFromYaw(180f));
        assertEquals("E", SceneSensorService.compassFromYaw(-90f));

        List<SceneSensorService.RawLandmark> deduped = SceneSensorService.dedupAndRankLandmarks(List.of(
                new SceneSensorService.RawLandmark("Base", "zone", 10, 64, 10),
                new SceneSensorService.RawLandmark("base", "place", 12, 64, 11),
                new SceneSensorService.RawLandmark("Mine", "poi", 13, 64, 12), // <= 8m from Base -> deduped
                new SceneSensorService.RawLandmark("Tower", "poi", 50, 70, 50)
        ), 0, 64, 0, 4);
        assertEquals(2, deduped.size());
        assertEquals("Base", deduped.get(0).name());
        assertEquals("Tower", deduped.get(1).name());

        JsonObject big = new JsonObject();
        JsonObject horizon = new JsonObject();
        for (String dir : new String[]{"N", "NE", "E", "SE", "S", "SW", "W", "NW"}) {
            JsonObject so = new JsonObject();
            so.addProperty("d", 96);
            so.addProperty("dom", "mod:very_long_surface_block_identifier_name_here");
            so.addProperty("be", "99xmod:very_long_machine_block_entity_identifier_name~64m");
            so.addProperty("b", "mod:very_long_biome_identifier_name_in_dimension@48");
            so.addProperty("lo", "-20@40");
            horizon.add(dir, so);
        }
        big.add("horizon", horizon);
        SceneSensorService.enforceByteCap(big, SceneSensorService.MAX_SCENE_BYTES);
        assertTrue(big.toString().getBytes(StandardCharsets.UTF_8).length <= SceneSensorService.MAX_SCENE_BYTES);

        StateDiffTracker dt = new StateDiffTracker();
        assertTrue(dt.shouldEmitScene("sensory", "sig1"));
        assertFalse(dt.shouldEmitScene("sensory", "sig1"));
        assertTrue(dt.shouldEmitScene("brain", "sig1")); // independent per-cursor!
    }

    // ==================== BLOCK 3: RECALL, CATALOG & CONSOLIDATION ====================

    @Test
    void memoryRecallMatches2CharModTokensExcludesSeenBlocksAndCapsBytes(@TempDir Path tmp) throws Exception {
        AgentStateService st = new AgentStateService(tmp);
        st.setPersona("Curious tinkerer");
        st.markSeenBlockIdIfNew("mod:rf_noise_block", 128);
        st.pushStm("note", "Measured 200 rf/t from generator", 0, 64, 0);
        st.appendDiary("Built first rf conduit line today.");

        WorldMapService map = new WorldMapService(tmp);
        map.upsertPoi("rf_gen", "machine", "minecraft:overworld", 10, 64, 10, "Primary rf generator", null, false, false);

        ModKnowledgeService mk = new ModKnowledgeService(tmp);
        JsonObject patch = new JsonObject();
        patch.addProperty("summary", "Transfers RF energy between machines");
        patch.addProperty("confidence", "verified");
        mk.upsert("mod:rf_cable", patch, "nova");

        Files.createDirectories(tmp.resolve("skills"));
        Files.writeString(tmp.resolve("skills/rf_check.js"),
                "// @skill: Check RF power network\n// @params: { maxDist?: number }\n// @tier: diag\n" +
                        "var m = require('motor/helper');\nmodule.exports = { run: function*(ctx){ return 'SUCCESS'; } };\n",
                StandardCharsets.UTF_8);

        var exec = Executors.newSingleThreadExecutor();
        try {
            JsSkillCatalogService cat = new JsSkillCatalogService(tmp, exec, Set.of(), List.of("skills", "queries"));
            // Also verify enriched parser
            JsonArray index = cat.buildCompactSkillsIndexJson(new SkillStatsService(tmp));
            assertEquals(1, index.size());
            JsonObject idxItem = index.get(0).getAsJsonObject();
            assertEquals("skills/rf_check", idxItem.get("m").getAsString());
            assertTrue(idxItem.get("coro").getAsBoolean());
            assertEquals("diag", idxItem.get("t").getAsString());

            // Hash stability across routine ok++
            SkillStatsService stats = new SkillStatsService(tmp);
            String h0 = cat.getCompactSkillsIndexHash(stats);
            stats.recordSuccess("skills/rf_check", "", 100L);
            stats.recordSuccess("skills/rf_check", "", 120L);
            assertEquals(h0, cat.getCompactSkillsIndexHash(stats));
            stats.recordFailure("skills/rf_check", "", "code", "boom1");
            stats.recordFailure("skills/rf_check", "", "code", "boom2");
            assertNotEquals(h0, cat.getCompactSkillsIndexHash(stats)); // coarse unhealthy flag flipped!

            JsonObject recalled = MemoryRecallService.recall(
                    "rf", 10, null, MemoryRecallService.JS_MAX_BYTES, 50L, null,
                    "minecraft:overworld", 0, 64, 0,
                    st, map, mk, cat, true
            );
            assertTrue(recalled.get("ok").getAsBoolean());
            assertTrue(recalled.toString().getBytes(StandardCharsets.UTF_8).length <= MemoryRecallService.JS_MAX_BYTES);
            String json = recalled.toString();
            assertTrue(json.contains("mod:rf_cable"));
            assertTrue(json.contains("rf_gen"));
            assertTrue(json.contains("skills/rf_check"));
            assertFalse(json.contains("rf_noise_block")); // seenBlockIds excluded!
        } finally {
            exec.shutdownNow();
        }
    }

    @Test
    void consolidationTriggerRespectsGatesAndSleepEdge() {
        var low = new AgentStateService.StmConsolidationMetrics(25, 9, 9, true);
        assertEquals("", CompanionPerceptionMonitor.evaluateConsolidationTrigger(
                true, true, true, false, true, true, false, 40_000L, 1_000_000L, 0L, low));

        var ready = new AgentStateService.StmConsolidationMetrics(25, 12, 6, true);
        assertEquals("sleep", CompanionPerceptionMonitor.evaluateConsolidationTrigger(
                true, true, true, false, true, false, false, 0L, 1_000_000L, 0L, ready));
        // Already sleeping -> no repeat edge trigger
        assertEquals("", CompanionPerceptionMonitor.evaluateConsolidationTrigger(
                true, true, true, true, true, false, false, 0L, 1_000_000L, 0L, ready));
        // Cooldown active -> blocked
        assertEquals("", CompanionPerceptionMonitor.evaluateConsolidationTrigger(
                true, true, true, false, true, false, false, 0L, 1_000_000L, 900_000L, ready));
        // AFK / no waiter -> blocked
        assertEquals("", CompanionPerceptionMonitor.evaluateConsolidationTrigger(
                true, false, false, false, true, true, false, 60_000L, 1_000_000L, 0L, ready));
        // Idle + full STM -> stm_full
        assertEquals("stm_full", CompanionPerceptionMonitor.evaluateConsolidationTrigger(
                true, true, false, false, true, true, false, 35_000L, 1_000_000L, 0L, ready));
    }

    @Test
    void coroutineTimeoutFinallyInfiniteLoopGuardResetEpochHotReloadAndCatalogLibrary(@TempDir Path tmp) throws Exception {
        MineFriendConfig cfg = MineFriendConfig.load(tmp.resolve("bot_edge"));
        Path ws = cfg.getBaseDir();
        EventBusQueue bus = new EventBusQueue();
        AgentStateService st = new AgentStateService(ws);
        WorldMapService map = new WorldMapService(ws);
        JsBrainEngine engine = new JsBrainEngine(cfg, bus);
        try {
            BotHardwareBridge bridge = new BotHardwareBridge(null, null, st, bus, engine, map, null);

            // 1. QueryTimeoutError inside finally must NEVER kill replacement task B!
            Files.writeString(ws.resolve("skills/bad_finally.js"), """
                    // @params: {}
                    var coro = require("core/coro");
                    module.exports = {
                      run: function*(ctx) {
                        try {
                          ctx.state.setScratch("bf_state", "running");
                          while (true) yield;
                        } catch (e) {
                          if (coro.isCancel(e)) throw e;
                        } finally {
                          while (true) {} // hard infinite loop inside finally!
                        }
                      }
                    };
                    """, StandardCharsets.UTF_8);
            Files.writeString(ws.resolve("skills/innocent_b.js"), """
                    // @params: {}
                    module.exports = {
                      run: function*(ctx) {
                        ctx.state.setScratch("b_ok", true);
                        return "SUCCESS";
                      }
                    };
                    """, StandardCharsets.UTF_8);
            JsonObject tBad = new JsonObject(); tBad.addProperty("id", "bad1"); tBad.addProperty("module", "skills/bad_finally");
            engine.enqueueTask(tBad, false);
            engine.tick(bridge);
            JsonArray rep = new JsonArray();
            JsonObject tB = new JsonObject(); tB.addProperty("id", "b1"); tB.addProperty("module", "skills/innocent_b");
            rep.add(tB);
            engine.replaceTaskQueue(rep);
            // First tick triggers QueryTimeoutError in bad_finally's finally -> aborted cleanly via cancelAbortEpoch!
            engine.tick(bridge);
            // Next tick runs innocent_b to completion!
            engine.tick(bridge);
            assertEquals("true", st.getScratchValue("b_ok"));
            assertEquals(0, engine.getTaskQueueSize());

            // 2. timeoutSec bounded CANCELLING waits for finally before failing head task
            Files.writeString(ws.resolve("skills/timeout_coro.js"), """
                    // @params: { timeoutSec?: number }
                    var coro = require("core/coro");
                    module.exports = {
                      run: function*(ctx) {
                        try {
                          while (true) yield;
                        } catch (e) {
                          if (coro.isCancel(e)) throw e;
                        } finally {
                          ctx.state.setScratch("to_fin", "step1");
                          yield;
                          ctx.state.setScratch("to_fin", "step2");
                        }
                      }
                    };
                    """, StandardCharsets.UTF_8);
            JsonObject tTo = new JsonObject(); tTo.addProperty("id", "to1"); tTo.addProperty("module", "skills/timeout_coro");
            JsonObject pTo = new JsonObject(); pTo.addProperty("timeoutSec", 0.15); // 3 ticks
            tTo.add("params", pTo);
            engine.enqueueTask(tTo, false);
            for (int i = 0; i < 6; i++) engine.tick(bridge);
            assertEquals("\"step2\"", st.getScratchValue("to_fin"));
            assertEquals(0, engine.getTaskQueueSize());

            // 3. __kernelResetEpoch drops live coroutine on clearTaskQueueWithNotice (never runs finally)
            st.setScratchValue("to_fin", "\"before\"");
            JsonObject tDrop = new JsonObject(); tDrop.addProperty("id", "dr1"); tDrop.addProperty("module", "skills/timeout_coro");
            engine.enqueueTask(tDrop, false);
            engine.tick(bridge);
            engine.clearTaskQueueWithNotice("companion_died");
            engine.tick(bridge);
            assertEquals("\"before\"", st.getScratchValue("to_fin"));

            // 4. Selective hot-reload restarts running coroutine cleanly with fresh state
            Path hrFile = ws.resolve("skills/hr_coro.js");
            Files.writeString(hrFile, """
                    // @params: {}
                    module.exports = {
                      run: function*(ctx, params, state) {
                        state.v = "v1";
                        ctx.state.setScratch("hr_out", state.v);
                        yield;
                        ctx.state.setScratch("hr_out", state.v + "_done");
                        return "SUCCESS";
                      }
                    };
                    """, StandardCharsets.UTF_8);
            JsonObject tHr = new JsonObject(); tHr.addProperty("id", "hr1"); tHr.addProperty("module", "skills/hr_coro");
            engine.enqueueTask(tHr, false);
            engine.tick(bridge);
            assertEquals("\"v1\"", st.getScratchValue("hr_out"));
            Files.writeString(hrFile, """
                    // @params: {}
                    module.exports = {
                      run: function*(ctx, params, state) {
                        state.v = "v2";
                        ctx.state.setScratch("hr_out", state.v);
                        return "SUCCESS";
                      }
                    };
                    """, StandardCharsets.UTF_8);
            engine.reloadSingleOrValidateModule("skills/hr_coro");
            engine.tick(bridge);
            assertEquals("\"v2\"", st.getScratchValue("hr_out"));

            // 5. scanModuleSource distinguishes @library vs missing @params & ignores comments/strings
            var libMeta = JsSkillCatalogService.scanModuleSource(
                    "// @library\n// require('fake/in_comment')\nvar s = \"require('fake/in_str')\";\nvar real = require('motor/nav');\nmodule.exports = {};\n");
            assertTrue(libMeta.isLibrary);
            assertEquals(Set.of("motor/nav"), libMeta.deps);
            assertFalse(libMeta.isCoroutine);

            var coroMeta = JsSkillCatalogService.scanModuleSource(
                    "// @skill: Test\nmodule.exports = { *run(ctx) { yield; } };\n");
            assertTrue(coroMeta.isCoroutine);
            assertTrue(coroMeta.paramsHint.isEmpty());

            // 6. Exact @library tag match (does NOT match @library_note)
            assertFalse(JsSkillCatalogService.scanModuleSource("// @library_note: nope\nmodule.exports = {};\n").isLibrary);

            // 7. Timed-out coroutine whose finally throws QueryTimeoutError fails head task cleanly (no infinite restart!)
            Files.writeString(ws.resolve("skills/to_bad_fin.js"), """
                    // @params: { timeoutSec?: number }
                    var coro = require("core/coro");
                    module.exports = {
                      run: function*(ctx) {
                        try {
                          while (true) yield;
                        } catch (e) {
                          if (coro.isCancel(e)) throw e;
                        } finally {
                          while (true) {} // hard QueryTimeoutError inside timeout finally
                        }
                      }
                    };
                    """, StandardCharsets.UTF_8);
            JsonObject tbf = new JsonObject(); tbf.addProperty("id", "tbf1"); tbf.addProperty("module", "skills/to_bad_fin");
            JsonObject pbf = new JsonObject(); pbf.addProperty("timeoutSec", 0.1); // 2 ticks
            tbf.add("params", pbf);
            engine.enqueueTask(tbf, false);
            engine.tick(bridge); // tick 1
            engine.tick(bridge); // tick 2 -> timeout -> finally infinite loop -> QueryTimeoutError -> MUST pop tbf1!
            assertEquals(0, engine.getTaskQueueSize());
        } finally {
            engine.shutdown();
        }
    }
}
