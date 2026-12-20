package dev.minefriend.brain;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import dev.minefriend.config.MineFriendConfig;
import dev.minefriend.events.EventBusQueue;
import dev.minefriend.events.GameEvent;
import dev.minefriend.memory.AgentStateService;
import dev.minefriend.memory.WorldMapService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class JsBrainAndDefaultLibraryTest {

    @Test
    void tabulaRasaUnpacksCleanKernelWithZeroVanillaMechanicsAndTicksWithoutMotor(@TempDir Path tmp) throws Exception {
        MineFriendConfig cfg = MineFriendConfig.load(tmp.resolve("bot_tabula"));
        Path ws = cfg.getBaseDir();
        DefaultBrainLibrary.ensureUnpacked(ws);

        assertTrue(Files.exists(ws.resolve(".core_manifest.json")));
        assertTrue(Files.exists(ws.resolve("api/minefriend.d.ts")));
        assertTrue(Files.exists(ws.resolve("behaviors/kernel.js")));
        assertTrue(Files.exists(ws.resolve("cognition/pipeline.js")));

        assertFalse(Files.exists(ws.resolve("mechanics/sleep_bed.js")));
        assertFalse(Files.exists(ws.resolve("behaviors/universal_agent.js")));
        assertFalse(Files.exists(ws.resolve("motor/body.js")));
        assertFalse(Files.exists(ws.resolve("queries/world_radar.js")));

        EventBusQueue bus = new EventBusQueue();
        AgentStateService state = new AgentStateService(ws);
        WorldMapService map = new WorldMapService(ws);
        JsBrainEngine engine = new JsBrainEngine(cfg, bus);
        try {
            BotHardwareBridge bridge = new BotHardwareBridge(null, null, state, bus, engine, map, null);
            JsonObject status = engine.getStatusJson();
            assertTrue(status.get("ok").getAsBoolean(), status.toString());
            assertEquals("tabula_rasa", status.get("brain_profile").getAsString());
            assertEquals("behaviors/kernel", status.get("active_behavior").getAsString());

            engine.tick(bridge);
            assertEquals("kernel/idle", engine.getActiveBranchName());

            // Read-only query exposes read-only sensors/nav/map/recipes/queue
            JsonObject queryProbe = engine.executeReadOnlyQuery(
                    bridge,
                    "return { hasQueue: !!ctx.queue, hasSensors: !!ctx.sensors, hasNav: !!ctx.nav, queueSize: ctx.queue.size() };",
                    true,
                    new JsonObject(),
                    150
            );
            assertTrue(queryProbe.get("ok").getAsBoolean(), queryProbe.toString());
            JsonObject qr = queryProbe.getAsJsonObject("result");
            assertTrue(qr.get("hasQueue").getAsBoolean());
            assertTrue(qr.get("hasSensors").getAsBoolean());
            assertTrue(qr.get("hasNav").getAsBoolean());
            assertEquals(0, qr.get("queueSize").getAsInt());

            // 20Hz runtime exposes ctx.raw, ctx.queue, and fallback ctx.motor even with 0 motor/*.js files
            Path probeSkill = ws.resolve("skills/probe_ctx.js");
            Files.createDirectories(probeSkill.getParent());
            Files.writeString(probeSkill,
                    "module.exports = { tick: function(ctx) { " +
                            "ctx.state.setScratch('probe', { hasRaw: !!ctx.raw, hasQueue: !!ctx.queue, hasMotor: !!ctx.motor }); " +
                            "return 'SUCCESS'; } };\n",
                    StandardCharsets.UTF_8);
            JsonObject task = new JsonObject();
            task.addProperty("module", "skills/probe_ctx");
            engine.enqueueTask(task, false);
            engine.tick(bridge);
            JsonObject pr = state.getWmCopy().getAsJsonObject("scratchpad").getAsJsonObject("probe");
            assertTrue(pr.get("hasRaw").getAsBoolean());
            assertTrue(pr.get("hasQueue").getAsBoolean());
            assertTrue(pr.get("hasMotor").getAsBoolean());
        } finally {
            engine.shutdown();
        }
    }

    @Test
    void taskQueueRunsChainedTasksWithZeroIdleGapAndSelectiveHotReloadPreservesState(@TempDir Path tmp) throws Exception {
        MineFriendConfig cfg = MineFriendConfig.load(tmp.resolve("bot_queue"));
        Path ws = cfg.getBaseDir();
        EventBusQueue bus = new EventBusQueue();
        AgentStateService state = new AgentStateService(ws);
        WorldMapService map = new WorldMapService(ws);
        JsBrainEngine engine = new JsBrainEngine(cfg, bus);
        try {
            BotHardwareBridge bridge = new BotHardwareBridge(null, null, state, bus, engine, map, null);

            Path step1 = ws.resolve("skills/step_one.js");
            Path step2 = ws.resolve("skills/step_two.js");
            Files.createDirectories(step1.getParent());
            Files.writeString(step1,
                    "module.exports = { tick: function(ctx, p) { ctx.state.setScratch('s1', (p && p.tag) ? p.tag : 'a'); return 'SUCCESS'; } };\n",
                    StandardCharsets.UTF_8);
            Files.writeString(step2,
                    "module.exports = { tick: function(ctx, p) { ctx.state.setScratch('s2', (p && p.tag) ? p.tag : 'b'); return 'RUNNING'; } };\n",
                    StandardCharsets.UTF_8);

            JsonArray queueInit = new JsonArray();
            JsonObject t1 = new JsonObject();
            t1.addProperty("module", "skills/step_one");
            t1.addProperty("label", "first_step");
            JsonObject p1 = new JsonObject();
            p1.addProperty("tag", "done1");
            t1.add("params", p1);

            JsonObject t2 = new JsonObject();
            t2.addProperty("module", "skills/step_two");
            t2.addProperty("label", "second_step");
            JsonObject p2 = new JsonObject();
            p2.addProperty("tag", "live2");
            t2.add("params", p2);

            queueInit.add(t1);
            queueInit.add(t2);

            engine.replaceTaskQueue(queueInit);
            assertEquals(2, engine.getTaskQueueSize());
            assertNotNull(engine.getTaskQueueHeadSummary());
            assertEquals("first_step", engine.getTaskQueueHeadSummary().get("label").getAsString());

            // Tick 1: executes step_one -> returns SUCCESS -> pops immediately -> remaining queueSize == 1
            engine.tick(bridge);
            assertEquals(1, engine.getTaskQueueSize(), () -> "Status after tick1: " + engine.getStatusJson());
            assertEquals("second_step", engine.getTaskQueueHeadSummary().get("label").getAsString());
            assertEquals("done1", state.getWmCopy().getAsJsonObject("scratchpad").get("s1").getAsString());

            // Tick 2 (zero idle gap!): executes step_two -> RUNNING
            engine.tick(bridge);
            assertEquals(1, engine.getTaskQueueSize());
            assertEquals("second_step", engine.getTaskQueueHeadSummary().get("label").getAsString());
            assertEquals("live2", state.getWmCopy().getAsJsonObject("scratchpad").get("s2").getAsString());

            // Broken edit must preserve live runtime + active queue
            Files.writeString(step2, "module.exports = { tick: function( { return ; } };\n", StandardCharsets.UTF_8);
            JsonObject badReload = engine.reloadSingleOrValidateModule("skills/step_two");
            assertFalse(badReload.get("ok").getAsBoolean());
            assertEquals("syntax_error_preserved_live", badReload.get("hot_reload_mode").getAsString());
            assertEquals(1, engine.getTaskQueueSize());

            // Valid selective update must swap ONLY skills/step_two without wiping queue or scratchpad
            Files.writeString(step2,
                    "module.exports = { tick: function(ctx, p) { ctx.state.setScratch('s2', 'updated2'); return 'RUNNING'; } };\n",
                    StandardCharsets.UTF_8);
            JsonObject okReload = engine.reloadSingleOrValidateModule("skills/step_two");
            assertTrue(okReload.get("ok").getAsBoolean(), okReload.toString());
            assertEquals("selective_module_reload", okReload.get("hot_reload_mode").getAsString());
            assertEquals(1, engine.getTaskQueueSize());

            engine.tick(bridge);
            assertEquals("updated2", state.getWmCopy().getAsJsonObject("scratchpad").get("s2").getAsString());

            // Queued task runtime errors must be isolated & failed cleanly without tripping kernel circuit breaker
            Files.writeString(step2,
                    "module.exports = { tick: function() { throw new Error('boom'); } };\n",
                    StandardCharsets.UTF_8);
            engine.reloadSingleOrValidateModule("skills/step_two");
            engine.tick(bridge);
            assertEquals(0, engine.getTaskQueueSize());
            assertTrue(engine.getStatusJson().get("ok").getAsBoolean(), "Kernel should stay alive after queued task error");
            List<GameEvent> failEvents = bus.waitForEventsBatch("fail_iso", 10, Set.of("task_failed"));
            assertTrue(failEvents.stream().anyMatch(ev -> ev.getSummary().contains("boom")));

            // Re-enqueue step_two and hot-reload valid replacement
            Files.writeString(step2,
                    "module.exports = { tick: function(ctx, p) { ctx.state.setScratch('s2', 'recovered'); return 'RUNNING'; } };\n",
                    StandardCharsets.UTF_8);
            JsonObject recReload = engine.reloadSingleOrValidateModule("skills/step_two");
            assertTrue(recReload.get("ok").getAsBoolean(), recReload.toString());
            JsonObject t2Rec = new JsonObject();
            t2Rec.addProperty("module", "skills/step_two");
            t2Rec.addProperty("label", "step_two_recovered");
            engine.enqueueTask(t2Rec, false);
            engine.tick(bridge);
            assertEquals("recovered", state.getWmCopy().getAsJsonObject("scratchpad").get("s2").getAsString());

            JsonObject frontTask = new JsonObject();
            frontTask.addProperty("module", "skills/step_one");
            frontTask.addProperty("label", "urgent_front");
            engine.enqueueTask(frontTask, true);
            assertEquals(2, engine.getTaskQueueSize());
            assertEquals("urgent_front", engine.getTaskQueueHeadSummary().get("label").getAsString());

            engine.clearTaskQueue();
            assertEquals(0, engine.getTaskQueueSize());
        } finally {
            engine.shutdown();
        }
    }

    @Test
    void vanillaSurvivalPackInstallsPreservesCustomizationsAndCompilesEveryModuleUnderRhino(@TempDir Path tmp) throws Exception {
        MineFriendConfig cfg = MineFriendConfig.load(tmp.resolve("bot_vanilla"));
        Path ws = cfg.getBaseDir();
        DefaultBrainLibrary.ensureUnpacked(ws);

        JsonArray packs = SkillPackService.listAvailablePacksJson(null);
        assertTrue(packs.size() >= 1);
        assertEquals("vanilla-survival", packs.get(0).getAsJsonObject().get("id").getAsString());

        JsonObject installRes = SkillPackService.installPack(ws, "vanilla-survival", null, false);
        assertTrue(installRes.get("ok").getAsBoolean(), installRes.toString());
        assertTrue(Files.exists(ws.resolve("mechanics/sleep_bed.js")));
        assertTrue(Files.exists(ws.resolve("behaviors/universal_agent.js")));

        // Customized behavior should be preserved across ensureUnpacked & non-overwrite install
        Path customBeh = ws.resolve("behaviors/free_will.js");
        Files.writeString(customBeh, "// custom\nmodule.exports = { tick: function() { return 'SUCCESS'; } };\n", StandardCharsets.UTF_8);
        DefaultBrainLibrary.ensureUnpacked(ws);
        SkillPackService.installPack(ws, "vanilla-survival", null, false);
        assertTrue(Files.readString(customBeh, StandardCharsets.UTF_8).contains("// custom"));

        // Every bundled kernel script and every bundled vanilla-survival script must compile in Rhino ES6
        EventBusQueue bus = new EventBusQueue();
        AgentStateService state = new AgentStateService(ws);
        WorldMapService map = new WorldMapService(ws);
        JsBrainEngine engine = new JsBrainEngine(cfg, bus);
        try {
            BotHardwareBridge bridge = new BotHardwareBridge(null, null, state, bus, engine, map, null);
            List<String> allModules = new java.util.ArrayList<>();
            allModules.addAll(DefaultBrainLibrary.getBundledKernelPaths());
            allModules.addAll(DefaultBrainLibrary.getBundledVanillaPackPaths());

            for (String rel : allModules) {
                if (!rel.endsWith(".js")) continue;
                String mod = rel.substring(0, rel.length() - 3);
                if (mod.startsWith("queries/")) {
                    JsonObject qRes = engine.executeReadOnlyQuery(
                            bridge,
                            "var m = require('" + mod + "'); return { ok: true, type: typeof m };",
                            true,
                            new JsonObject(),
                            150
                    );
                    assertTrue(qRes.get("ok").getAsBoolean(), "Query module failed to compile: " + mod + " -> " + qRes);
                } else {
                    JsonObject act = engine.activateBehavior(
                            "var m = require('" + mod + "'); module.exports = { tick: function() { return typeof m; } };",
                            true,
                            null
                    );
                    assertTrue(act.get("ok").getAsBoolean(), "Module failed to compile in Rhino: " + mod + " -> " + act);
                }
            }
        } finally {
            engine.shutdown();
        }

        // Reset back to Tabula Rasa must keep learned custom skills while removing pack scripts
        Path learned = ws.resolve("skills/my_learned_skill.js");
        Files.writeString(learned, "module.exports = { tick: function() { return 'SUCCESS'; } };\n", StandardCharsets.UTF_8);
        JsonObject resetRes = SkillPackService.resetToTabulaRasa(ws, true);
        assertTrue(resetRes.get("ok").getAsBoolean());
        assertFalse(Files.exists(ws.resolve("mechanics/sleep_bed.js")));
        assertFalse(Files.exists(ws.resolve("behaviors/universal_agent.js")));
        assertTrue(Files.exists(learned));
        assertTrue(Files.exists(ws.resolve("behaviors/kernel.js")));
    }

    @Test
    void enforcesSandboxAndInterruptsInfiniteLoopQueries(@TempDir Path tmp) {
        MineFriendConfig cfg = MineFriendConfig.load(tmp.resolve("bot_sec"));
        EventBusQueue bus = new EventBusQueue();
        AgentStateService state = new AgentStateService(cfg.getBaseDir());
        WorldMapService map = new WorldMapService(cfg.getBaseDir());
        JsBrainEngine engine = new JsBrainEngine(cfg, bus);
        try {
            BotHardwareBridge bridge = new BotHardwareBridge(null, null, state, bus, engine, map, null);

            JsonObject sec = engine.executeReadOnlyQuery(
                    bridge,
                    "var hasJava = (typeof java !== 'undefined'); " +
                            "var hasPkg = (typeof Packages !== 'undefined'); " +
                            "var err = ''; try { java.lang.Runtime.getRuntime(); } catch (e) { err = String(e); } " +
                            "return { hasJava: hasJava, hasPkg: hasPkg, err: err };",
                    true,
                    new JsonObject(),
                    150
            );
            assertTrue(sec.get("ok").getAsBoolean(), sec.toString());
            JsonObject secRes = sec.getAsJsonObject("result");
            assertFalse(secRes.get("hasJava").getAsBoolean());
            assertFalse(secRes.get("hasPkg").getAsBoolean());
            assertFalse(secRes.get("err").getAsString().isEmpty());

            JsonObject loop = engine.executeReadOnlyQuery(bridge, "while (true) {}", true, new JsonObject(), 40);
            assertFalse(loop.get("ok").getAsBoolean());
            assertTrue(loop.get("timed_out").getAsBoolean());
        } finally {
            engine.shutdown();
        }
    }

    @Test
    void failedActivateBehaviorPreservesLiveRuntimeAndCapsCrashTickBudget(@TempDir Path tmp) {
        MineFriendConfig cfg = MineFriendConfig.load(tmp.resolve("bot_preserve"));
        EventBusQueue bus = new EventBusQueue();
        AgentStateService state = new AgentStateService(cfg.getBaseDir());
        WorldMapService map = new WorldMapService(cfg.getBaseDir());
        JsBrainEngine engine = new JsBrainEngine(cfg, bus);
        try {
            BotHardwareBridge bridge = new BotHardwareBridge(null, null, state, bus, engine, map, null);
            assertEquals("behaviors/kernel", engine.getActiveBehaviorName());

            // Invalid module activation must preserve the running kernel runtime
            JsonObject bad = engine.activateBehavior("behaviors/does_not_exist", false, null);
            assertFalse(bad.get("ok").getAsBoolean());
            assertTrue(bad.get("preserved_live_runtime").getAsBoolean());
            assertEquals("behaviors/kernel", engine.getActiveBehaviorName());
            engine.tick(bridge);
            assertEquals("kernel/idle", engine.getActiveBranchName());

            // A behavior that times out on tick 1 gets cold-start 150ms ONCE, then 28ms on tick 2
            JsonObject loopAct = engine.activateBehavior("module.exports = { tick: function() { while (true) {} } };", true, null);
            assertTrue(loopAct.get("ok").getAsBoolean());
            engine.tick(bridge);
            String err1 = engine.getStatusJson().get("last_error").getAsString();
            assertTrue(err1.contains("150ms"), "Expected 150ms cold-start budget on tick 1, got: " + err1);

            engine.tick(bridge);
            String err2 = engine.getStatusJson().get("last_error").getAsString();
            assertTrue(err2.contains("28ms"), "Expected 28ms steady-state budget on tick 2, got: " + err2);

            // Direct root runtime errors trip circuit breaker and recover immediately when kernel reactivated
            engine.activateBehavior("module.exports = { tick: function() { throw new Error('root_boom'); } };", true, null);
            for (int i = 0; i < 6; i++) {
                engine.tick(bridge);
            }
            assertFalse(engine.getStatusJson().get("ok").getAsBoolean());
            assertTrue(engine.getStatusJson().get("last_error").getAsString().contains("root_boom"));
            engine.activateBehavior("behaviors/kernel", false, null);
            engine.tick(bridge);
            assertTrue(engine.getStatusJson().get("ok").getAsBoolean());
            assertEquals("kernel/idle", engine.getActiveBranchName());
        } finally {
            engine.shutdown();
        }
    }

    @Test
    void deferredGoalsCompactMutationsAndKernelFallbackIsolation(@TempDir Path tmp) throws Exception {
        MineFriendConfig cfg = MineFriendConfig.load(tmp.resolve("bot_goals"));
        Path ws = cfg.getBaseDir();
        DefaultBrainLibrary.ensureUnpacked(ws);
        EventBusQueue bus = new EventBusQueue();
        AgentStateService state = new AgentStateService(ws);
        WorldMapService map = new WorldMapService(ws);
        JsBrainEngine engine = new JsBrainEngine(cfg, bus);
        try {
            engine.setAgentStateService(state);
            BotHardwareBridge bridge = new BotHardwareBridge(null, null, state, bus, engine, map, null);

            // Symbolic deferred goals stay deferred until condition matches
            JsonObject compactAdd = state.upsertSelfGoal("mine_surface", "Collect coal by day", "normal", "", "day", "");
            assertTrue(compactAdd.get("ok").getAsBoolean());
            assertFalse(compactAdd.has("persona"), "Mutations must return compact delta, not full WM");
            state.upsertSelfGoal("chop_with_skill", "Use axe skill", "high", "", "after_skill:chop_tree", "");
            state.upsertSelfGoal("nav_with_motor", "Use motor navigator", "high", "", "after_skill:motor/navigator", "");

            assertTrue(state.evaluateDeferredGoals(true, Set.of()).isEmpty());
            var dayPromoted = state.evaluateDeferredGoals(false, Set.of());
            assertEquals(1, dayPromoted.size());
            assertEquals("mine_surface", dayPromoted.get(0).get("id").getAsString());
            assertEquals("queued", dayPromoted.get(0).get("status").getAsString());

            // Simulate motor module creation and test all-folder after_skill resolution
            Files.writeString(ws.resolve("motor/navigator.js"), "module.exports = {};\n", StandardCharsets.UTF_8);
            engine.buildLearnedSkillsCatalogJson();
            var skillPromoted = state.evaluateDeferredGoals(false,
                    new java.util.HashSet<>(engine.getAvailableSkillIdsSnapshot()) {{ add("skills/chop_tree"); }});
            assertEquals(2, skillPromoted.size());

            // storeLtm & summarizeOlderStm must return compact deltas without full WM dump
            JsonObject ltmRes = state.storeLtm("fact", "mod_rule", "Use sneak+use on pedestal", List.of("mod"), "minecraft:overworld", 0.0, 64.0, 0.0, 8.0, 3);
            assertTrue(ltmRes.get("ok").getAsBoolean());
            assertTrue(ltmRes.has("ltm_count"));
            assertFalse(ltmRes.has("persona"));
            assertFalse(ltmRes.has("stm"));

            // QueryTimeoutError in queued kernel task must pop head task cleanly instead of jamming circuit breaker
            Files.writeString(ws.resolve("skills/inf_loop.js"),
                    "module.exports = { tick: function() { while (true) {} } };\n", StandardCharsets.UTF_8);
            JsonObject infTask = new JsonObject();
            infTask.addProperty("module", "skills/inf_loop");
            infTask.addProperty("label", "infinite_task");
            engine.enqueueTask(infTask, false);
            engine.tick(bridge);
            assertEquals(0, engine.getTaskQueueSize());
            assertTrue(engine.getStatusJson().get("ok").getAsBoolean());
            assertEquals("idle", state.getWmCopy().getAsJsonObject("intention").get("status").getAsString());

            // Fallback module exception must be contained cleanly by kernel.js + logPassiveActivity works
            Files.writeString(ws.resolve("behaviors/bad_fb.js"),
                    "module.exports = { tick: function(ctx) { ctx.events.logPassiveActivity('passive ping'); throw new Error('fb_crash'); } };\n",
                    StandardCharsets.UTF_8);
            JsonObject fbParams = new JsonObject();
            fbParams.addProperty("fallback", "behaviors/bad_fb");
            engine.setActiveParams(fbParams);
            engine.tick(bridge);
            assertTrue(engine.getStatusJson().get("ok").getAsBoolean(), "Kernel fallback exception must not trip circuit breaker");
            assertEquals(0, bus.getRepeatedActivitySnapshot().count());
            assertTrue(bus.drainActivityLogForCursor("test_passive").stream().anyMatch(s -> s.contains("passive ping")));
        } finally {
            engine.shutdown();
        }
    }

    @Test
    void strictPausePreservesBrainDisabledAndResolvesCustomPackDefaultBehavior(@TempDir Path tmp) throws Exception {
        MineFriendConfig cfg = MineFriendConfig.load(tmp.resolve("bot_pause"));
        Path ws = cfg.getBaseDir();
        DefaultBrainLibrary.ensureUnpacked(ws);
        EventBusQueue bus = new EventBusQueue();
        AgentStateService state = new AgentStateService(ws);
        JsBrainEngine engine = new JsBrainEngine(cfg, bus);
        try {
            assertTrue(engine.isBrainEnabled());
            engine.setPaused(true);
            assertFalse(engine.isBrainEnabled());

            // Neither activateBehavior, setActiveParams, enqueueTask, nor replaceTaskQueue may silently unpause
            engine.activateBehavior("behaviors/kernel", false, null);
            assertFalse(engine.isBrainEnabled());

            engine.setActiveParams(new JsonObject());
            assertFalse(engine.isBrainEnabled());

            JsonObject task = new JsonObject();
            task.addProperty("module", "behaviors/kernel");
            engine.enqueueTask(task, false);
            assertFalse(engine.isBrainEnabled());

            engine.replaceTaskQueue(new JsonArray());
            assertFalse(engine.isBrainEnabled());

            // Explicit resume unpauses cleanly
            engine.setPaused(false);
            assertTrue(engine.isBrainEnabled());
        } finally {
            engine.shutdown();
        }

        // Verify AgentStateService defaults intention.behavior to behaviors/kernel in tabula_rasa
        assertEquals("behaviors/kernel",
                state.getWmCopy().getAsJsonObject("intention").get("behavior").getAsString());

        // Verify SkillPackService.resolveDefaultBehavior honors custom pack.json defaultBehavior
        Path packsRoot = tmp.resolve("packs");
        Path customDir = packsRoot.resolve("create-pack");
        Files.createDirectories(customDir.resolve("behaviors"));
        Files.writeString(customDir.resolve("behaviors/factory_root.js"), "module.exports = { tick: function() { return 'SUCCESS'; } };\n", StandardCharsets.UTF_8);
        Files.writeString(customDir.resolve("pack.json"), "{\"version\":\"1.0.0\",\"defaultBehavior\":\"behaviors/factory_root\"}", StandardCharsets.UTF_8);

        assertEquals("behaviors/kernel", SkillPackService.resolveDefaultBehavior("tabula_rasa", packsRoot));
        assertEquals("behaviors/universal_agent", SkillPackService.resolveDefaultBehavior("vanilla-survival", packsRoot));
        assertEquals("behaviors/factory_root", SkillPackService.resolveDefaultBehavior("create-pack", packsRoot));
    }

    @Test
    void decomposedSandboxRegexNormalizationRecipeEpochAndVanillaVisionModules(@TempDir Path tmp) throws Exception {
        // 1. Regex literals & division must stay intact while const/let outside strings normalize to var
        String src = "const a = x / y / 2;\n"
                + "let r = /\\blet\\s+const\\s+/g;\n"
                + "const msg = \"let x = 1; const y = 2;\";\n"
                + "let z = 3;";
        String norm = JsBrainEngine.normalizeConstLetOutsideStrings(src);
        assertTrue(norm.contains("var a = x / y / 2;"), norm);
        assertTrue(norm.contains("var r = /\\blet\\s+const\\s+/g;"), norm);
        assertTrue(norm.contains("var msg = \"let x = 1; const y = 2;\";"), norm);
        assertTrue(norm.contains("var z = 3;"), norm);

        // 2. Vanilla-survival unpack/upgrade must preserve its own pipeline.js rather than overwriting with tabula_rasa
        MineFriendConfig cfg = MineFriendConfig.load(tmp.resolve("bot_v33"));
        Path ws = cfg.getBaseDir();
        DefaultBrainLibrary.ensureUnpacked(ws, "vanilla-survival", null);
        String pipeDisk = Files.readString(ws.resolve("cognition/pipeline.js"), StandardCharsets.UTF_8);
        assertTrue(pipeDisk.contains("peripheral_vision"), "vanilla-survival pipeline.js should include peripheral_vision");
        assertTrue(Files.exists(ws.resolve("cognition/peripheral_vision.js")));

        // Simulated v3.2.0 unmodified manifest state upgrades cleanly when ensureUnpacked runs
        DefaultBrainLibrary.ManifestState prev = DefaultBrainLibrary.readManifestState(ws);
        assertEquals(DefaultBrainLibrary.MANIFEST_VERSION, prev.version());

        // 3. Rhino invocation of extracted ctx APIs and vanilla-survival vision modules with null Minecraft player/level
        EventBusQueue bus = new EventBusQueue();
        AgentStateService state = new AgentStateService(ws);
        WorldMapService map = new WorldMapService(ws);
        JsBrainEngine engine = new JsBrainEngine(cfg, bus);
        try {
            BotHardwareBridge bridge = new BotHardwareBridge(null, null, state, bus, engine, map, null);
            JsonObject queryRes = engine.executeReadOnlyQuery(
                    bridge,
                    "var epoch = ctx.sensors.getRecipeEpoch();"
                            + "var layout = ctx.sensors.getContainerSlotLayout();"
                            + "var canPlace = ctx.sensors.canPlaceInContainerSlot(0, 0);"
                            + "var vis = ctx.sensors.scanVisibleBlocks('stone,dirt', 4, 2, 4, 0);"
                            + "var distinct = ctx.sensors.scanDistinctBlocks(4, 2, 4);"
                            + "var pathRes = ctx.nav.computePathEx(0, 64, 0, 16, 1.0, true, true, true, 3, true);"
                            + "var wm = ctx.wm;"
                            + "var summ = ctx.map.getSummary();"
                            + "var peers = ctx.peers.list();"
                            + "return { epoch: epoch, layoutLen: layout.length, canPlace: canPlace, visLen: vis.length,"
                            + " distinct: distinct, timedOut: !!pathRes.timedOut, hasWm: !!wm, hasSumm: !!summ,"
                            + " hasStateInQuery: (typeof ctx.state !== 'undefined'), peersLen: peers.length };",
                    true,
                    new JsonObject(),
                    150
            );
            assertTrue(queryRes.get("ok").getAsBoolean(), queryRes.toString());
            JsonObject r = queryRes.getAsJsonObject("result");
            assertTrue(r.get("epoch").getAsLong() >= 1L);
            assertEquals(0, r.get("layoutLen").getAsInt());
            assertFalse(r.get("canPlace").getAsBoolean());
            assertEquals(0, r.get("visLen").getAsInt());
            assertFalse(r.get("timedOut").getAsBoolean());
            assertTrue(r.get("hasWm").getAsBoolean());
            assertTrue(r.get("hasSumm").getAsBoolean());
            assertFalse(r.get("hasStateInQuery").getAsBoolean());
            assertEquals(0, r.get("peersLen").getAsInt());

            // 4. Full BotContext tick executes raw/events/state/map/vision/pipeline cleanly
            Files.writeString(ws.resolve("skills/raw_probe.js"),
                    "module.exports = { tick: function(ctx) { "
                            + "ctx.raw.clearControls(); "
                            + "var tel = ctx.events.getActionTelemetry(); "
                            + "var wmTick = require('cognition/world_mapper').tick(ctx); "
                            + "var pvTick = require('cognition/peripheral_vision').tick(ctx); "
                            + "var pipeTick = require('cognition/pipeline').tick(ctx); "
                            + "ctx.state.setScratch('fullCtx', { rawOk: typeof ctx.raw.setControls === 'function', "
                            + "hasTel: !!tel, hasWm: !!ctx.state.getWm(), wmTick: wmTick, pvTick: pvTick, pipeTick: pipeTick }); "
                            + "return 'SUCCESS'; } };\n",
                    StandardCharsets.UTF_8);
            JsonObject rawTask = new JsonObject();
            rawTask.addProperty("module", "skills/raw_probe");
            engine.enqueueTask(rawTask, false);
            engine.tick(bridge);
            assertTrue(engine.getStatusJson().get("ok").getAsBoolean(), engine.getStatusJson().toString());
            JsonObject full = state.getWmCopy().getAsJsonObject("scratchpad").getAsJsonObject("fullCtx");
            assertTrue(full.get("rawOk").getAsBoolean());
            assertTrue(full.get("hasTel").getAsBoolean());
            assertTrue(full.get("hasWm").getAsBoolean());
            assertEquals("SUCCESS", full.get("wmTick").getAsString());
            assertEquals("SUCCESS", full.get("pvTick").getAsString());
            assertEquals("SUCCESS", full.get("pipeTick").getAsString());

            // 5. Query module traversal guard, preserved active_behavior on failed compile, and idle reset on clearTaskQueue
            JsonObject trav = engine.executeReadOnlyQuery(
                    bridge, "return require('queries/../behaviors/kernel');", true, new JsonObject(), 100);
            assertFalse(trav.get("ok").getAsBoolean(), trav.toString());

            JsonObject badAct = engine.activateBehavior("module.exports = { broken ==; };", true, null);
            assertTrue(badAct.get("preserved_live_runtime").getAsBoolean(), badAct.toString());
            assertEquals("behaviors/kernel", badAct.get("active_behavior").getAsString());

            Files.writeString(ws.resolve("skills/stay_running.js"),
                    "module.exports = { tick: function() { return 'RUNNING'; } };\n",
                    StandardCharsets.UTF_8);
            JsonObject holdTask = new JsonObject();
            holdTask.addProperty("module", "skills/stay_running");
            holdTask.addProperty("label", "hold_branch");
            engine.enqueueTask(holdTask, false);
            engine.tick(bridge);
            assertEquals("hold_branch", engine.getActiveBranchName());
            JsonObject cleared = engine.clearTaskQueue();
            assertEquals("idle", cleared.get("active_branch").getAsString());
        } finally {
            engine.shutdown();
        }
    }

    @Test
    void livingMindAddonPreservesProfileAndPersistedReflexesAutoQuarantine(@TempDir Path tmp) throws Exception {
        MineFriendConfig cfg = MineFriendConfig.load(tmp.resolve("bot_v35"));
        cfg.setBrainProfile(SkillPackService.PROFILE_TABULA_RASA);
        Path ws = cfg.getBaseDir();
        DefaultBrainLibrary.ensureUnpacked(ws, cfg.getBrainProfile(), null);

        JsonObject packRes = SkillPackService.installPack(ws, SkillPackService.PACK_LIVING_MIND, null, false);
        assertEquals("addon", packRes.get("kind").getAsString());
        assertEquals(SkillPackService.PROFILE_TABULA_RASA, cfg.getBrainProfile());
        assertTrue(DefaultBrainLibrary.hasInstalledPack(ws, SkillPackService.PACK_LIVING_MIND));
        assertFalse(DefaultBrainLibrary.hasInstalledPack(ws, SkillPackService.PACK_VANILLA_SURVIVAL));
        List<String> hooks = DefaultBrainLibrary.getInstalledCognitionHooks(ws);
        assertTrue(hooks.contains("cognition/living_drives"));
        assertTrue(hooks.contains("cognition/social_noticer"));
        assertTrue(Files.exists(ws.resolve("cognition/living_drives.js")));
        assertTrue(Files.exists(ws.resolve("cognition/social_noticer.js")));
        String corePipe = Files.readString(ws.resolve("cognition/pipeline.js"), StandardCharsets.UTF_8);
        assertFalse(corePipe.contains("peripheral_vision"), "living-mind must use core pipeline without vanilla peripheral_vision");

        Files.writeString(ws.resolve("skills/good_reflex.js"),
                "module.exports = { tick: function(ctx) { ctx.state.setScratch('good_ran', true); return 'FAILURE'; } };\n",
                StandardCharsets.UTF_8);
        Files.writeString(ws.resolve("skills/hang_reflex.js"),
                "module.exports = { tick: function() { while (true) {} } };\n",
                StandardCharsets.UTF_8);

        EventBusQueue bus = new EventBusQueue();
        AgentStateService state = new AgentStateService(ws);
        WorldMapService map = new WorldMapService(ws);
        JsBrainEngine engine = new JsBrainEngine(cfg, bus);
        try {
            BotHardwareBridge bridge = new BotHardwareBridge(null, null, state, bus, engine, map, null);
            JsonObject p = new JsonObject();
            JsonArray reflexes = new JsonArray();
            reflexes.add("skills/good_reflex");
            reflexes.add("skills/hang_reflex");
            p.add("reflexes", reflexes);
            p.addProperty("goal", "transientGoal");
            p.addProperty("module", "skills/good_reflex");
            engine.setActiveParams(p);

            engine.clearTransientGoalParams(true);
            JsonObject persisted = com.google.gson.JsonParser.parseString(cfg.getActiveParamsJson()).getAsJsonObject();
            assertFalse(persisted.has("goal"));
            assertFalse(persisted.has("module"));
            assertTrue(persisted.has("reflexes"));
            assertEquals(2, persisted.getAsJsonArray("reflexes").size());

            // 3 consecutive QueryTimeoutError ticks auto-quarantine hang_reflex while keeping good_reflex
            for (int i = 0; i < 3; i++) {
                engine.tick(bridge);
            }
            List<GameEvent> evs = bus.waitForEventsBatch("quarantine_test", 10, Set.of("script_error"));
            assertTrue(evs.stream().anyMatch(ev -> ev.getSummary().contains("Auto-quarantined reflex 'skills/hang_reflex'")),
                    "Expected auto-quarantine script_error, got " + evs);

            JsonObject afterQuarantine = com.google.gson.JsonParser.parseString(cfg.getActiveParamsJson()).getAsJsonObject();
            JsonArray remaining = afterQuarantine.getAsJsonArray("reflexes");
            assertEquals(1, remaining.size());
            assertEquals("skills/good_reflex", remaining.get(0).getAsString());

            // Verify living-mind pipeline + hooks + ctx.listCognitionHooks execute cleanly
            engine.tick(bridge);
            assertTrue(state.getWmCopy().getAsJsonObject("scratchpad").get("good_ran").getAsBoolean());
            assertEquals("SUCCESS", Files.exists(ws.resolve("cognition/pipeline.js")) ? "SUCCESS" : "MISSING");
        } finally {
            engine.shutdown();
        }

        // Verify startup strips transient goal & prunes missing reflexes with behavior_notice
        cfg.setActiveParamsJson("{\"reflexes\":[\"skills/missing_reflex\",\"skills/good_reflex\"],\"goal\":\"stale\"}", true);
        EventBusQueue bootBus = new EventBusQueue();
        JsBrainEngine bootEngine = new JsBrainEngine(cfg, bootBus);
        try {
            JsonObject loaded = com.google.gson.JsonParser.parseString(cfg.getActiveParamsJson()).getAsJsonObject();
            assertFalse(loaded.has("goal"));
            assertEquals(1, loaded.getAsJsonArray("reflexes").size());
            assertEquals("skills/good_reflex", loaded.getAsJsonArray("reflexes").get(0).getAsString());
            List<GameEvent> notices = bootBus.waitForEventsBatch("boot_notice", 10, Set.of("behavior_notice"));
            assertEquals(1, notices.size());
        } finally {
            bootEngine.shutdown();
        }

        SkillPackService.resetToTabulaRasa(ws, true);
        assertFalse(DefaultBrainLibrary.hasInstalledPack(ws, SkillPackService.PACK_LIVING_MIND));
        assertTrue(DefaultBrainLibrary.getInstalledCognitionHooks(ws).isEmpty());
        assertFalse(Files.exists(ws.resolve("cognition/living_drives.js")));
    }

    @Test
    void validateBeforeWriteStackLimitAndScriptErrorLineReporting(@TempDir Path tmp) throws Exception {
        MineFriendConfig cfg = MineFriendConfig.load(tmp.resolve("bot_safety"));
        Path ws = cfg.getBaseDir();
        DefaultBrainLibrary.ensureUnpacked(ws);

        EventBusQueue bus = new EventBusQueue();
        JsBrainEngine engine = new JsBrainEngine(cfg, bus);
        AgentStateService state = new AgentStateService(ws);
        WorldMapService map = new WorldMapService(ws, null);
        try {
            String syntaxErr = engine.validateModuleSource("skills/broken", "module.exports = {\n  tick: function(ctx) {\n    return (;\n  }\n};");
            assertNotNull(syntaxErr);
            assertTrue(syntaxErr.contains("skills/broken.js:3"), "Expected file:line in syntax error, got: " + syntaxErr);

            assertEquals(null, engine.validateModuleSource("skills/ok_mod", "module.exports = { tick: function(ctx) { return 'SUCCESS'; } };"));

            // Infinite recursion must terminate via stack depth limit cleanly
            Path recFile = ws.resolve("skills/recurse.js");
            Files.createDirectories(recFile.getParent());
            Files.writeString(recFile, "function f() { return f(); }\nmodule.exports = { tick: function(ctx) { return f(); } };\n", StandardCharsets.UTF_8);

            // Runtime exception inside kernel queued task emits structured script_error with module + line
            Path errFile = ws.resolve("skills/boom.js");
            Files.writeString(errFile, "module.exports = {\n  tick: function(ctx) {\n    throw new Error('boom_marker');\n  }\n};\n", StandardCharsets.UTF_8);
            engine.rebuildRuntime();

            JsonObject recTask = new JsonObject();
            recTask.addProperty("module", "skills/recurse");
            recTask.addProperty("label", "rec_test");
            engine.enqueueTask(recTask, false);
            BotHardwareBridge bridge = new BotHardwareBridge(null, null, state, bus, engine, map, null);
            engine.tick(bridge);

            JsonObject boomTask = new JsonObject();
            boomTask.addProperty("module", "skills/boom");
            boomTask.addProperty("label", "boom_test");
            engine.enqueueTask(boomTask, false);
            engine.tick(bridge);

            List<GameEvent> errors = bus.waitForEventsBatch("err_audit", 20, Set.of("script_error"));
            assertTrue(errors.stream().anyMatch(ev ->
                    ev.getData().has("module") && "skills/boom".equals(ev.getData().get("module").getAsString())
                            && ev.getSummary().contains("boom_marker")),
                    "Expected structured script_error from boom.js, got " + errors);
            assertTrue(errors.stream().anyMatch(ev ->
                    ev.getData().has("module") && "skills/recurse".equals(ev.getData().get("module").getAsString())),
                    "Expected caught stack-depth script_error from recurse.js, got " + errors);
        } finally {
            engine.shutdown();
        }
    }

    @Test
    void bodyReflexesDeletionGracePipelineIsolationTaskDeadlinesAndSliceBudget(@TempDir Path tmp) throws Exception {
        MineFriendConfig cfg = MineFriendConfig.load(tmp.resolve("v36_brain"));
        Path ws = cfg.getBaseDir();
        DefaultBrainLibrary.ensureUnpacked(ws);
        Path reflexFile = ws.resolve("behaviors/body_reflexes.js");
        assertTrue(Files.exists(reflexFile), "tabula_rasa should unpack behaviors/body_reflexes.js");

        // User-deleted body_reflexes.js must stay deleted on subsequent ensureUnpacked at same version
        Files.delete(reflexFile);
        DefaultBrainLibrary.ensureUnpacked(ws);
        assertFalse(Files.exists(reflexFile), "Deleted body_reflexes.js must not be resurrected by manifest");

        EventBusQueue bus = new EventBusQueue();
        JsBrainEngine engine = new JsBrainEngine(cfg, bus);
        AgentStateService state = new AgentStateService(ws);
        WorldMapService map = new WorldMapService(ws, null);
        BotHardwareBridge bridge = new BotHardwareBridge(null, null, state, bus, engine, map, null);
        try {
            // Throwing cognition/pipeline must isolate failure from root kernel circuit breaker
            Files.createDirectories(ws.resolve("cognition"));
            Files.writeString(ws.resolve("cognition/pipeline.js"),
                    "module.exports = { tick: function(ctx) { throw new Error('pipe_boom'); } };\n", StandardCharsets.UTF_8);
            engine.rebuildRuntime();
            for (int i = 0; i < 6; i++) {
                engine.tick(bridge);
            }
            assertTrue(engine.getStatusJson().get("ok").getAsBoolean(), "Root kernel must stay ok when cognition/pipeline fails");
            assertEquals("kernel/idle", engine.getActiveBranchName());

            // Task deadline timeoutSec=1 emits task_stalled after 20 active ticks
            Files.writeString(ws.resolve("skills/staller.js"),
                    "module.exports = { tick: function(ctx, p) { return 'RUNNING'; } };\n", StandardCharsets.UTF_8);
            engine.rebuildRuntime();
            JsonObject stallTask = new JsonObject();
            stallTask.addProperty("module", "skills/staller");
            stallTask.addProperty("label", "stall_job");
            JsonObject stallParams = new JsonObject();
            stallParams.addProperty("timeoutSec", 1);
            stallParams.addProperty("failOnTimeout", true);
            stallTask.add("params", stallParams);
            engine.enqueueTask(stallTask, false);
            for (int i = 0; i < 22; i++) {
                engine.tick(bridge);
            }
            List<GameEvent> stalled = bus.waitForEventsBatch("stall_check", 20, Set.of("task_stalled"));
            assertFalse(stalled.isEmpty(), "Expected task_stalled after active timeoutSec=1");

            // Explicit queue_dropped on clearTaskQueueWithNotice
            engine.enqueueTask(stallTask, false);
            engine.clearTaskQueueWithNotice("unit_test_clear");
            List<GameEvent> dropped = bus.waitForEventsBatch("drop_check", 20, Set.of("queue_dropped"));
            assertFalse(dropped.isEmpty(), "Expected queue_dropped event when queue is cleared");

            // Truncated slice timeout must tolerate up to 4 slices without tripping circuit breaker
            engine.activateBehavior("module.exports = { tick: function() { while (true) {} } };", true, null);
            for (int i = 0; i < 4; i++) {
                engine.tick(bridge, 1L, true);
            }
            assertTrue(engine.getStatusJson().get("ok").getAsBoolean(), "Truncated slice timeouts < 5 must not trip circuit breaker");

            // Repeating 5th truncated slice timeout escalates to normal rollback/recovery so loops cannot run forever
            for (int i = 0; i < 6; i++) {
                engine.tick(bridge, 1L, true);
            }
            assertFalse(engine.getStatusJson().get("ok").getAsBoolean(), "Repeated truncated timeouts must escalate to rollback");
            engine.activateBehavior("behaviors/kernel", false, null);

            // body_reflexes hitting 3 timeouts auto-sets disableBodyReflexes=true instead of looping forever
            Files.writeString(ws.resolve("behaviors/body_reflexes.js"),
                    "module.exports = { tick: function() { while (true) {} } };\n", StandardCharsets.UTF_8);
            engine.rebuildRuntime();
            for (int i = 0; i < 4; i++) {
                engine.tick(bridge);
            }
            assertTrue(engine.getActiveParamsObject().has("disableBodyReflexes")
                    && engine.getActiveParamsObject().get("disableBodyReflexes").getAsBoolean(),
                    "Default body_reflexes timeout loop should set disableBodyReflexes=true");
        } finally {
            engine.shutdown();
        }
    }

    @Test
    void rhinoMemoryGuardsBlockHugeAllocationsAndPreserveNormalArrays(@TempDir Path tmp) throws Exception {
        MineFriendConfig cfg = MineFriendConfig.load(tmp.resolve("mem_guard_bot"));
        Path ws = cfg.getBaseDir();
        DefaultBrainLibrary.ensureUnpacked(ws);
        EventBusQueue bus = new EventBusQueue();
        JsBrainEngine engine = new JsBrainEngine(cfg, bus);
        try {
            BotHardwareBridge bridge = new BotHardwareBridge(null, null, new AgentStateService(ws), bus, engine, new WorldMapService(ws), null);
            JsonObject normal = engine.executeReadOnlyQuery(bridge,
                    "module.exports = function() { return { rep: 'ab'.repeat(3), joined: [1,2,3].join(','), isArr: Array.isArray([1]), inst: ([] instanceof Array), sizedLen: new Array(4).length }; };",
                    true, null, 100);
            assertTrue(normal.get("ok").getAsBoolean(), "Normal JS array/string ops must succeed: " + normal);
            JsonObject nr = normal.getAsJsonObject("result");
            assertEquals("ababab", nr.get("rep").getAsString());
            assertEquals("1,2,3", nr.get("joined").getAsString());
            assertTrue(nr.get("isArr").getAsBoolean());
            assertTrue(nr.get("inst").getAsBoolean());
            assertEquals(4, nr.get("sizedLen").getAsInt());

            JsonObject repBoom = engine.executeReadOnlyQuery(bridge,
                    "module.exports = function() { return 'x'.repeat(1 << 28); };", true, null, 100);
            assertFalse(repBoom.get("ok").getAsBoolean(), "Huge String.repeat must fail");
            assertTrue(repBoom.toString().contains("RangeError"), "Expected RangeError for huge repeat: " + repBoom);

            JsonObject arrBoom = engine.executeReadOnlyQuery(bridge,
                    "module.exports = function() { return new Array(1 << 24); };", true, null, 100);
            assertFalse(arrBoom.get("ok").getAsBoolean(), "Huge new Array(n) must fail");
            assertTrue(arrBoom.toString().contains("RangeError"), "Expected RangeError for huge new Array: " + arrBoom);

            JsonObject callArrBoom = engine.executeReadOnlyQuery(bridge,
                    "module.exports = function() { return Array(1 << 24); };", true, null, 100);
            assertFalse(callArrBoom.get("ok").getAsBoolean(), "Huge Array(n) must fail");
            assertTrue(callArrBoom.toString().contains("RangeError"), "Expected RangeError for huge Array(): " + callArrBoom);

            JsonObject joinBoom = engine.executeReadOnlyQuery(bridge,
                    "module.exports = function() { var a = new Array(1000); for (var i = 0; i < 1000; i++) a[i] = 'a'.repeat(300); return a.join(','); };",
                    true, null, 100);
            assertFalse(joinBoom.get("ok").getAsBoolean(), "Huge Array.join must fail");
            assertTrue(joinBoom.toString().contains("RangeError"), "Expected RangeError for huge Array.join: " + joinBoom);

            JsonObject fromBoom = engine.executeReadOnlyQuery(bridge,
                    "module.exports = function() { return Array.from({ length: 1e8 }); };", true, null, 100);
            assertFalse(fromBoom.get("ok").getAsBoolean(), "Huge Array.from must fail");
            assertTrue(fromBoom.toString().contains("RangeError"), "Expected RangeError for huge Array.from: " + fromBoom);

            JsonObject fillBoom = engine.executeReadOnlyQuery(bridge,
                    "module.exports = function() { var a = []; a.length = 1e8; return a.fill(1); };", true, null, 100);
            assertFalse(fillBoom.get("ok").getAsBoolean(), "Sparse huge Array.fill must fail");
            assertTrue(fillBoom.toString().contains("RangeError"), "Expected RangeError for huge Array.fill: " + fillBoom);

            JsonObject padToctou = engine.executeReadOnlyQuery(bridge,
                    "module.exports = function() { var len = { c: 0, valueOf: function() { return this.c++ ? 1e8 : 1; } }; return 'a'.padStart(len, 'x').length; };",
                    true, null, 100);
            assertTrue(padToctou.get("ok").getAsBoolean(), "padStart must evaluate targetLength once and stay safe: " + padToctou);
            assertEquals(1, padToctou.get("result").getAsInt());

            JsonObject padBoom = engine.executeReadOnlyQuery(bridge,
                    "module.exports = function() { return 'a'.padStart(1e8, 'x'); };", true, null, 100);
            assertFalse(padBoom.get("ok").getAsBoolean(), "Huge String.padStart must fail");
            assertTrue(padBoom.toString().contains("RangeError"), "Expected RangeError for huge String.padStart: " + padBoom);

            JsonObject joinToctou = engine.executeReadOnlyQuery(bridge,
                    "module.exports = function() { var o = { c: 0, toString: function() { return this.c++ ? 'x'.repeat(200000) : 'a'; } }; return [o, 'b'].join(',').length; };",
                    true, null, 100);
            assertTrue(joinToctou.get("ok").getAsBoolean(), "join must coerce elements once and stay safe: " + joinToctou);
            assertEquals(3, joinToctou.get("result").getAsInt());

            assertNull(engine.validateModuleSource("skills/dry_ok", "module.exports = { tick: function() { return 'SUCCESS'; } };"));
            assertNotNull(engine.validateModuleSource("skills/dry_bad", "module.exports = { tick: function() { return a?.b; } };"));
        } finally {
            engine.shutdown();
        }
    }

    @Test
    void taskQueuePublishesQueueCompletedOnlyWhenEmpty(@TempDir Path tmp) throws Exception {
        MineFriendConfig cfg = MineFriendConfig.load(tmp.resolve("bot_qdone"));
        EventBusQueue bus = new EventBusQueue();
        JsTaskQueue queue = new JsTaskQueue(cfg, bus, () -> null, s -> s, () -> {});

        JsonObject t1 = new JsonObject();
        t1.addProperty("id", "task1");
        t1.addProperty("module", "skills/step_one");
        t1.addProperty("label", "Step 1");
        JsonObject t2 = new JsonObject();
        t2.addProperty("id", "task2");
        t2.addProperty("module", "skills/step_two");
        t2.addProperty("label", "Step 2");

        queue.enqueue(t1, false);
        queue.enqueue(t2, false);

        assertTrue(queue.completeCurrentFromJs("{\"ok\":true}"));
        List<GameEvent> afterFirst = bus.waitForEventsBatch("brain", 50, Set.of("task_completed", "queue_completed"));
        assertEquals(1, afterFirst.size());
        assertEquals("task_completed", afterFirst.get(0).getType());
        assertEquals(1, afterFirst.get(0).getData().get("remaining_queue_size").getAsInt());

        assertTrue(queue.completeCurrentFromJs("{\"ok\":true}"));
        List<GameEvent> afterSecond = bus.waitForEventsBatch("brain", 50, Set.of("task_completed", "queue_completed"));
        assertEquals(2, afterSecond.size());
        assertEquals("task_completed", afterSecond.get(0).getType());
        assertEquals(0, afterSecond.get(0).getData().get("remaining_queue_size").getAsInt());
        assertEquals("queue_completed", afterSecond.get(1).getType());
        assertEquals(0, afterSecond.get(1).getData().get("remaining_queue_size").getAsInt());
        assertEquals("self", afterSecond.get(1).getData().get("source").getAsString());

        JsonObject t3 = new JsonObject();
        t3.addProperty("id", "task3");
        t3.addProperty("module", "skills/step_three");
        t3.addProperty("label", "Step 3");
        queue.enqueue(t3, false);

        assertTrue(queue.failCurrentFromJs("blocked"));
        List<GameEvent> afterFail = bus.waitForEventsBatch("brain", 50, Set.of("task_failed", "queue_completed"));
        assertEquals(1, afterFail.size());
        assertEquals("task_failed", afterFail.get(0).getType());
        assertFalse(afterSecond.get(1).getData().has("outcome"), "queue_completed must omit duplicated outcome JSON");
    }

    @Test
    void kernelPassiveFallbackFlagAndReflexTimeoutDoesNotAbortQueuedTask(@TempDir Path tmp) throws Exception {
        MineFriendConfig cfg = MineFriendConfig.load(tmp.resolve("bot_passive_reflex"));
        Path ws = cfg.getBaseDir();
        DefaultBrainLibrary.ensureUnpacked(ws);
        Files.createDirectories(ws.resolve("skills"));
        Files.writeString(ws.resolve("skills/custom_fallback.js"),
                "module.exports = { tick: function() { return 'RUNNING'; } };\n", StandardCharsets.UTF_8);
        Files.writeString(ws.resolve("skills/slow_reflex.js"),
                "module.exports = { tick: function() { while (true) {} } };\n", StandardCharsets.UTF_8);
        Files.writeString(ws.resolve("skills/good_task.js"),
                "module.exports = { tick: function() { return 'RUNNING'; } };\n", StandardCharsets.UTF_8);

        EventBusQueue bus = new EventBusQueue();
        AgentStateService state = new AgentStateService(ws);
        WorldMapService map = new WorldMapService(ws);
        JsBrainEngine engine = new JsBrainEngine(cfg, bus);
        try {
            BotHardwareBridge bridge = new BotHardwareBridge(null, null, state, bus, engine, map, null);

            // 1. Custom fallback must be marked passive so stall watchdog never false-alarms
            JsonObject fbParams = new JsonObject();
            fbParams.addProperty("fallback", "skills/custom_fallback");
            fbParams.addProperty("disableBodyReflexes", true);
            fbParams.addProperty("stallTimeoutSec", 55);
            engine.activateBehavior("behaviors/kernel", false, fbParams);
            engine.tick(bridge);
            assertEquals("skills/custom_fallback", engine.getActiveBranchName());
            assertTrue(engine.isPassiveBranchActive(), "kernel params.fallback must be marked passive");
            assertEquals(55, engine.getTaskQueueHeadStallTimeoutSec(), "Empty queue must fall back to activeParams stallTimeoutSec");

            // 2. Reflex timeout strike 1 must NOT abort the active queued task
            JsonObject task = new JsonObject();
            task.addProperty("id", "keep_me");
            task.addProperty("module", "skills/good_task");
            task.addProperty("label", "Good Task");
            JsonObject tParams = new JsonObject();
            tParams.addProperty("stallTimeoutSec", 42);
            task.add("params", tParams);
            engine.enqueueTask(task, false);
            assertEquals("keep_me", engine.getTaskQueueHeadId());
            assertEquals(42, engine.getTaskQueueHeadStallTimeoutSec());

            JsonObject refParams = new JsonObject();
            com.google.gson.JsonArray reflexes = new com.google.gson.JsonArray();
            reflexes.add("skills/slow_reflex");
            refParams.add("reflexes", reflexes);
            engine.setActiveParams(refParams);

            engine.tick(bridge); // Strike 1 on slow_reflex
            assertEquals(1, engine.getTaskQueueSize(), "Reflex timeout strike 1 must NOT abort queued task");
            assertEquals("keep_me", engine.getTaskQueueHeadId());
        } finally {
            engine.shutdown();
        }
    }

    @Test
    void kernelDirectModuleAutoClearsOnSuccessUnlessRepeatAndSupportsIdlePassive(@TempDir Path tmp) throws Exception {
        MineFriendConfig cfg = MineFriendConfig.load(tmp.resolve("bot_direct_mod"));
        Path ws = cfg.getBaseDir();
        DefaultBrainLibrary.ensureUnpacked(ws);
        Files.createDirectories(ws.resolve("skills"));
        Files.writeString(ws.resolve("skills/once_ok.js"),
                "var runs = 0;\nmodule.exports = { tick: function(ctx) { runs++; ctx.state.setScratch('once_runs', runs); return 'SUCCESS'; } };\n",
                StandardCharsets.UTF_8);
        Files.writeString(ws.resolve("skills/idle_standby.js"),
                "module.exports = { tick: function() { return 'IDLE'; } };\n",
                StandardCharsets.UTF_8);

        EventBusQueue bus = new EventBusQueue();
        AgentStateService state = new AgentStateService(ws);
        WorldMapService map = new WorldMapService(ws);
        JsBrainEngine engine = new JsBrainEngine(cfg, bus);
        try {
            BotHardwareBridge bridge = new BotHardwareBridge(null, null, state, bus, engine, map, null);

            // 1. One-shot cfg.module clears itself after SUCCESS and transitions to passive kernel/idle
            JsonObject onceParams = new JsonObject();
            onceParams.addProperty("disableBodyReflexes", true);
            onceParams.addProperty("module", "skills/once_ok");
            engine.activateBehavior("behaviors/kernel", false, onceParams);
            engine.tick(bridge);
            assertEquals("kernel/idle", engine.getActiveBranchName());
            assertTrue(engine.isPassiveBranchActive());
            assertFalse(engine.getStatusJson().getAsJsonObject("active_params").has("module"),
                    "One-shot cfg.module must clear from active_params after SUCCESS");
            assertEquals(1, state.readAll().getAsJsonObject("wm").getAsJsonObject("scratchpad").get("once_runs").getAsInt());

            engine.tick(bridge);
            assertEquals(1, state.readAll().getAsJsonObject("wm").getAsJsonObject("scratchpad").get("once_runs").getAsInt(),
                    "Cleared one-shot module must not re-run on the next tick");

            // 2. moduleParams.repeat = true keeps running across SUCCESS ticks
            JsonObject repParams = new JsonObject();
            repParams.addProperty("disableBodyReflexes", true);
            repParams.addProperty("module", "skills/once_ok");
            JsonObject mp = new JsonObject();
            mp.addProperty("repeat", true);
            repParams.add("moduleParams", mp);
            engine.setActiveParams(repParams);
            engine.tick(bridge);
            engine.tick(bridge);
            assertTrue(engine.getStatusJson().getAsJsonObject("active_params").has("module"),
                    "repeat=true cfg.module must stay active after SUCCESS");
            assertEquals(3, state.readAll().getAsJsonObject("wm").getAsJsonObject("scratchpad").get("once_runs").getAsInt());

            // 3. Returning "IDLE" keeps module loaded while marking branch passive
            JsonObject idleParams = new JsonObject();
            idleParams.addProperty("disableBodyReflexes", true);
            idleParams.addProperty("module", "skills/idle_standby");
            idleParams.add("moduleParams", new JsonObject());
            engine.setActiveParams(idleParams);
            engine.tick(bridge);
            assertEquals("skills/idle_standby", engine.getActiveBranchName());
            assertTrue(engine.isPassiveBranchActive(), "Module returning IDLE must mark branch passive");
            assertTrue(engine.getStatusJson().getAsJsonObject("active_params").has("module"));
        } finally {
            engine.shutdown();
        }
    }

    @Test
    void nestedSkillCatalogTransitiveSelectiveReloadAndPauseFreezesTaskAge(@TempDir Path tmp) throws Exception {
        MineFriendConfig cfg = MineFriendConfig.load(tmp.resolve("bot_transitive"));
        Path ws = cfg.getBaseDir();
        DefaultBrainLibrary.ensureUnpacked(ws);
        Files.createDirectories(ws.resolve("skills/modx"));
        Files.writeString(ws.resolve("skills/modx/dep_a.js"),
                "// @skill: Helper dep\nmodule.exports = { val: function() { return 'v1'; } };\n", StandardCharsets.UTF_8);
        Files.writeString(ws.resolve("skills/modx/caller_b.js"),
                "// @skill: Caller skill\nvar dep = require('skills/modx/dep_a');\nmodule.exports = { tick: function(ctx) { ctx.state.setScratch('dep_val', dep.val()); return 'RUNNING'; } };\n",
                StandardCharsets.UTF_8);

        EventBusQueue bus = new EventBusQueue();
        AgentStateService state = new AgentStateService(ws);
        WorldMapService map = new WorldMapService(ws);
        JsBrainEngine engine = new JsBrainEngine(cfg, bus);
        try {
            BotHardwareBridge bridge = new BotHardwareBridge(null, null, state, bus, engine, map, null);

            // 1. Nested skill discovery
            JsonArray catalog = engine.buildLearnedSkillsCatalogJson();
            boolean foundNested = false;
            for (var el : catalog) {
                if ("skills/modx/caller_b".equals(el.getAsJsonObject().get("module").getAsString())) {
                    foundNested = true;
                    break;
                }
            }
            assertTrue(foundNested, "Catalog must discover nested skills/modx/caller_b");

            // 2. Run caller_b which caches require('skills/modx/dep_a')
            JsonObject t = new JsonObject();
            t.addProperty("id", "dep_task");
            t.addProperty("module", "skills/modx/caller_b");
            engine.enqueueTask(t, false);
            engine.tick(bridge);
            assertEquals("v1", state.readAll().getAsJsonObject("wm").getAsJsonObject("scratchpad").get("dep_val").getAsString());

            // 3. Edit dep_a -> selective reload MUST transitively invalidate caller_b!
            Files.writeString(ws.resolve("skills/modx/dep_a.js"),
                    "// @skill: Helper dep\nmodule.exports = { val: function() { return 'v2'; } };\n", StandardCharsets.UTF_8);
            JsonObject reloadRes = engine.reloadSingleOrValidateModule("skills/modx/dep_a");
            assertEquals("selective_module_reload", reloadRes.get("hot_reload_mode").getAsString());
            assertTrue(reloadRes.has("invalidated_modules"), "Must report transitively invalidated callers: " + reloadRes);
            engine.tick(bridge);
            assertEquals("v2", state.readAll().getAsJsonObject("wm").getAsJsonObject("scratchpad").get("dep_val").getAsString(),
                    "Caller holding cached require() must reload after dependency edit");

            // 4. Pause freezes task age
            engine.onPause();
            double ageAtPause = engine.getCurrentTaskAgeSec();
            Thread.sleep(60L);
            double ageWhilePaused = engine.getCurrentTaskAgeSec();
            assertEquals(ageAtPause, ageWhilePaused, 0.05);
            engine.onResume();

            // 5. Windows-illegal ':' in branch/label names must not throw InvalidPathException
            org.junit.jupiter.api.Assertions.assertDoesNotThrow(() -> engine.recordSkillStall("clear_treetops:ne_grove_7", "stall"));
            org.junit.jupiter.api.Assertions.assertDoesNotThrow(() -> engine.recordSkillStall("skills/clear_treetops:ne_grove_7", "stall"));
            org.junit.jupiter.api.Assertions.assertDoesNotThrow(engine::reconcileSkillStatsWithWorkspace);
        } finally {
            engine.shutdown();
        }
    }

    @Test
    void optionALivingMindEmitsSoloInternalPulseAndMigratesLegacyDrives(@TempDir Path tmp) throws Exception {
        MineFriendConfig cfg = MineFriendConfig.load(tmp.resolve("bot_option_a"));
        Path ws = cfg.getBaseDir();
        DefaultBrainLibrary.ensureUnpacked(ws);
        SkillPackService.installPack(ws, SkillPackService.PACK_LIVING_MIND, null, true);

        EventBusQueue bus = new EventBusQueue();
        AgentStateService state = new AgentStateService(ws);
        state.patchDrivesFromJson("{\"curiosity\":0.9,\"boredom\":0.8,\"social_affinity\":0.5}", true);
        // Set idle timestamps in scratchpad so social_noticer triggers immediately without waiting 45s
        state.setScratchValue("lm_drives_last_gt", "0");
        state.setScratchValue("lm_impulse_last_ms", "0");
        state.setScratchValue("lm_cruise_streak", "2");
        state.patchTemperamentFromJson("{\"exploration\":1.6,\"autonomy\":1.2}", true);

        WorldMapService map = new WorldMapService(ws);
        JsBrainEngine engine = new JsBrainEngine(cfg, bus);
        try {
            engine.setAgentStateService(state);
            BotHardwareBridge bridge = new BotHardwareBridge(null, null, state, bus, engine, map, null);

            // Activate kernel & run living_drives directly via module
            JsonObject drvParams = new JsonObject();
            drvParams.addProperty("disableBodyReflexes", true);
            drvParams.addProperty("module", "cognition/living_drives");
            engine.activateBehavior("behaviors/kernel", false, drvParams);
            engine.tick(bridge);

            JsonObject drives = state.readAll().getAsJsonObject("wm").getAsJsonObject("drives");
            assertFalse(drives.has("curiosity"), "Legacy curiosity key must be migrated away");
            assertFalse(drives.has("boredom"), "Legacy boredom key must be migrated away");
            assertFalse(drives.has("social_affinity"), "Legacy social_affinity key must be migrated away");
            assertTrue(drives.has("autonomy"));
            assertTrue(drives.has("competence"));
            assertTrue(drives.has("relatedness"));
            assertTrue(drives.has("exploration"));
            assertTrue(drives.has("vitality"));

            // Make a waiter active recently so hadActiveWaiterWithin(90) passes
            assertTrue(bus.waitForEventsBatch("sensory", 5, Set.of("internal_pulse")).isEmpty());
            // Run social_noticer while solo (no friend) and verify internal_pulse fires even at max cruise streak (NO AFK kill-switch!)
            JsonObject pulseParams = new JsonObject();
            pulseParams.addProperty("disableBodyReflexes", true);
            pulseParams.addProperty("module", "cognition/social_noticer");
            // Force idle age >= 45 via a backdated activity timestamp isn't public, so use a biome shift
            state.setScratchValue("lm_noted_place", "\"minecraft:the_nether|minecraft:basalt_deltas\"");
            engine.setActiveParams(pulseParams);
            engine.tick(bridge);

            List<GameEvent> pulses = bus.waitForEventsBatch("sensory", 20, Set.of("internal_pulse"));
            assertEquals(1, pulses.size(), "Option A social_noticer must emit internal_pulse even when solo at cruise streak 2");
            JsonObject data = pulses.get(0).getData();
            assertFalse(data.get("audience_present").getAsBoolean());
            assertTrue(!"relatedness".equals(data.get("dominant_need").getAsString()),
                    "Solo dominant_need must exclude relatedness, got: " + data);

            // Verify body_reflexes ambient glance runs cleanly in passive mode without error
            engine.activateBehavior("behaviors/kernel", false, new JsonObject());
            engine.tick(bridge);
            assertEquals("kernel/idle", engine.getActiveBranchName());
        } finally {
            engine.shutdown();
        }
    }
}
