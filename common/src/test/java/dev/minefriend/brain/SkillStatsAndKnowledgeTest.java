package dev.minefriend.brain;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.minefriend.config.MineFriendConfig;
import dev.minefriend.events.EventBusQueue;
import dev.minefriend.memory.AgentStateService;
import dev.minefriend.memory.ModKnowledgeService;
import dev.minefriend.memory.WorldMapService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SkillStatsAndKnowledgeTest {

    @Test
    void skillStatsTracksOutcomesResetsOnCodeHashChangeAndOverlaysCatalog(@TempDir Path tmp) throws Exception {
        Path ws = tmp.resolve("bot_stats");
        Files.createDirectories(ws.resolve("skills"));
        Path skillFile = ws.resolve("skills/gather.js");
        String srcV1 = "module.exports = function() { return 'SUCCESS'; };\n";
        Files.writeString(skillFile, srcV1, StandardCharsets.UTF_8);
        String hashV1 = SkillStatsService.shortCodeHash(srcV1);

        SkillStatsService stats = new SkillStatsService(ws);
        stats.recordSuccess("skills/gather", hashV1, 2_000L);
        stats.recordSuccess("skills/gather", hashV1, 4_000L);
        stats.recordFailure("skills/gather", hashV1, "env", "no target nearby");
        stats.recordFailure("skills/gather", hashV1, "code", "TypeError: x is undefined");
        stats.recordFailure("skills/gather", hashV1, "stall", "action_stalled:20s");
        stats.flush();

        // Reload from disk and verify overlay
        SkillStatsService reloaded = new SkillStatsService(ws);
        JsonArray catalog = new JsonArray();
        JsonObject entry = new JsonObject();
        entry.addProperty("module", "skills/gather");
        catalog.add(entry);
        reloaded.overlayStatsOntoCatalog(catalog);

        JsonObject sObj = catalog.get(0).getAsJsonObject().getAsJsonObject("stats");
        assertNotNull(sObj);
        assertEquals(2, sObj.get("ok").getAsInt());
        assertEquals(1, sObj.get("env_fail").getAsInt());
        assertEquals(1, sObj.get("code_err").getAsInt());
        assertEquals(1, sObj.get("stalls").getAsInt());
        assertEquals(3.0, sObj.get("avg_ok_sec").getAsDouble(), 0.01);
        assertEquals("stall", sObj.get("last_fail_kind").getAsString());

        // Code edit resets counters cleanly
        String srcV2 = "module.exports = function() { var ok = true; return ok ? 'SUCCESS' : 'FAILURE'; };\n";
        reloaded.onModuleSourceChanged("skills/gather", srcV2);
        reloaded.flush();

        JsonArray afterResetCatalog = new JsonArray();
        JsonObject entry2 = new JsonObject();
        entry2.addProperty("module", "skills/gather");
        afterResetCatalog.add(entry2);
        reloaded.overlayStatsOntoCatalog(afterResetCatalog);
        assertFalse(afterResetCatalog.get(0).getAsJsonObject().has("stats"));

        // New outcome under V2 hash records fresh count
        reloaded.recordSuccess("skills/gather", SkillStatsService.shortCodeHash(srcV2), 1_000L);
        JsonObject persisted = reloaded.toJson().getAsJsonObject("modules").getAsJsonObject("skills/gather");
        assertEquals(1, persisted.get("ok").getAsInt());
        assertEquals(0, persisted.get("code_err").getAsInt());
        assertEquals(0, persisted.get("stalls").getAsInt());

        // Failure reason classifier separates code errors from timeouts and env failures
        assertEquals("code", SkillStatsService.classifyFailureReason("Tick aborted: ReferenceError"));
        assertEquals("timeout", SkillStatsService.classifyFailureReason("Timed out after 15s"));
        assertEquals("env", SkillStatsService.classifyFailureReason("target_unreachable"));

        // Remove clears module entry
        reloaded.removeModule("skills/gather");
        reloaded.flush();
        assertFalse(reloaded.toJson().getAsJsonObject("modules").has("skills/gather"));
    }

    @Test
    void modKnowledgeSupportsNestedFactsMergePatchRankingAndNonDestructiveMerge(@TempDir Path tmp) {
        Path file = tmp.resolve("shared/mod_knowledge.json");
        ModKnowledgeService mk = ModKnowledgeService.forExactFile(file);

        JsonObject facts1 = new JsonObject();
        JsonObject power = new JsonObject();
        JsonObject sides = new JsonObject();
        sides.addProperty("back", "fe_input");
        sides.addProperty("front", "output");
        power.add("sides", sides);
        power.addProperty("fe_per_tick", 20);
        facts1.add("power", power);
        facts1.addProperty("gui_slots", 3);

        JsonObject patch1 = new JsonObject();
        patch1.addProperty("kind", "machine");
        patch1.addProperty("summary", "Crushes ingots into dust");
        patch1.addProperty("confidence", "verified");
        JsonArray tags = new JsonArray();
        tags.add("mekanism");
        tags.add("processing");
        patch1.add("tags", tags);
        JsonArray caveats = new JsonArray();
        caveats.add("Requires side config for auto-eject");
        patch1.add("caveats", caveats);
        patch1.add("facts", facts1);

        mk.upsert("mekanism:crusher", patch1, "Nova");

        // Deep merge-patch preserves nested keys and removes null keys
        JsonObject patch2 = new JsonObject();
        JsonObject facts2 = new JsonObject();
        JsonObject power2 = new JsonObject();
        power2.addProperty("max_fe", 20_000);
        power2.add("fe_per_tick", com.google.gson.JsonNull.INSTANCE);
        facts2.add("power", power2);
        patch2.add("facts", facts2);
        mk.upsert("mekanism:crusher", patch2, "Vex");

        JsonObject got = mk.get("mekanism:crusher");
        assertNotNull(got);
        assertEquals("verified", got.get("confidence").getAsString());
        assertEquals(3, got.getAsJsonObject("facts").get("gui_slots").getAsInt());
        JsonObject mergedPower = got.getAsJsonObject("facts").getAsJsonObject("power");
        assertEquals(20_000, mergedPower.get("max_fe").getAsInt());
        assertFalse(mergedPower.has("fe_per_tick"));
        assertEquals("fe_input", mergedPower.getAsJsonObject("sides").get("back").getAsString());

        // Add second entry & verify query ranking + multi-word tokenized query
        JsonObject obsPatch = new JsonObject();
        obsPatch.addProperty("kind", "machine");
        obsPatch.addProperty("summary", "Presses plates in create");
        obsPatch.addProperty("confidence", "hypothesis");
        mk.upsert("create:mechanical_press", obsPatch, "Nova");
        mk.flush();

        // Persistence round-trip
        ModKnowledgeService reloaded = ModKnowledgeService.forExactFile(file);
        assertEquals(2, reloaded.size());
        JsonArray ranked = reloaded.query("machine", "machine", 8);
        assertEquals(2, ranked.size());
        assertEquals("mekanism:crusher", ranked.get(0).getAsJsonObject().get("id").getAsString());
        JsonArray multiWord = reloaded.query("mekanism dust", "", 8);
        assertEquals(1, multiWord.size());
        assertEquals("mekanism:crusher", multiWord.get(0).getAsJsonObject().get("id").getAsString());

        // Non-destructive import preserves local verified entry while upgrading hypothesis and inserting new (and ignores bad numeric strings)
        JsonObject bundle = new JsonObject();
        JsonObject entries = new JsonObject();
        JsonObject overwriteCrusher = new JsonObject();
        overwriteCrusher.addProperty("summary", "BAD OVERWRITE");
        overwriteCrusher.addProperty("confidence", "hypothesis");
        entries.add("mekanism:crusher", overwriteCrusher);

        JsonObject upgradePress = new JsonObject();
        upgradePress.addProperty("summary", "Confirmed mechanical press");
        upgradePress.addProperty("confidence", "observed");
        upgradePress.addProperty("updated_at_ms", "2026-01-01");
        entries.add("create:mechanical_press", upgradePress);

        JsonObject newEntry = new JsonObject();
        newEntry.addProperty("summary", "Enriches ore");
        newEntry.addProperty("confidence", "verified");
        entries.add("mekanism:enrichment_chamber", newEntry);
        bundle.add("entries", entries);

        JsonObject mergeRes = reloaded.mergeImported(bundle, false);
        assertEquals(1, mergeRes.get("imported").getAsInt());
        assertEquals(1, mergeRes.get("updated").getAsInt());
        assertEquals(1, mergeRes.get("skipped_verified").getAsInt());
        assertEquals("Crushes ingots into dust", reloaded.get("mekanism:crusher").get("summary").getAsString());
        assertEquals("observed", reloaded.get("create:mechanical_press").get("confidence").getAsString());
        assertNotNull(reloaded.get("mekanism:enrichment_chamber"));

        // Export subset by namespace
        JsonObject subset = reloaded.exportSubset(List.of(), "mekanism");
        JsonObject subEntries = subset.getAsJsonObject("entries");
        assertEquals(2, subEntries.size());
        assertTrue(subEntries.has("mekanism:crusher"));
        assertTrue(subEntries.has("mekanism:enrichment_chamber"));
        reloaded.flush();
    }

    @Test
    void exportAndInstallPackSupportsNestedPathsProjectsKnowledgeAndSecurityGuards(@TempDir Path tmp) throws Exception {
        Path ws1 = tmp.resolve("bot_author");
        Path ws2 = tmp.resolve("bot_consumer");
        Path packsRoot = tmp.resolve("skill_packs");
        DefaultBrainLibrary.ensureUnpacked(ws1, SkillPackService.PROFILE_TABULA_RASA, packsRoot);

        // Nested skill + project + cognition hook + unresolved require
        Path nestedSkill = ws1.resolve("skills/mekanism/crusher.js");
        Files.createDirectories(nestedSkill.getParent());
        Files.writeString(nestedSkill,
                "var dep = require('skills/external_helper');\nmodule.exports = function() { return dep ? 'SUCCESS' : 'FAILURE'; };\n",
                StandardCharsets.UTF_8);

        Path projectFile = ws1.resolve("projects/ore_line.js");
        Files.createDirectories(projectFile.getParent());
        Files.writeString(projectFile,
                "var crusher = require('skills/mekanism/crusher');\nmodule.exports = crusher;\n",
                StandardCharsets.UTF_8);

        Path cogHook = ws1.resolve("cognition/mod_watch.js");
        Files.createDirectories(cogHook.getParent());
        Files.writeString(cogHook,
                "module.exports = function() {};\n",
                StandardCharsets.UTF_8);

        AgentStateService authorState = new AgentStateService(ws1);
        authorState.setScratchValue("cognition_hooks", "[\"cognition/mod_watch\",\"cognition/missing\"]");

        ModKnowledgeService authorKb = ModKnowledgeService.forExactFile(tmp.resolve("author_kb.json"));
        JsonObject kPatch = new JsonObject();
        kPatch.addProperty("kind", "machine");
        kPatch.addProperty("summary", "Mekanism crusher notes");
        kPatch.addProperty("confidence", "verified");
        authorKb.upsert("mekanism:crusher", kPatch, "Nova");

        SkillPackService.ExportOptions opts = new SkillPackService.ExportOptions(
                "Mekanism helpers", "1.2.0", "addon", List.of(), false, List.of(), "mekanism"
        );

        // Reject reserved pack IDs
        assertThrows(IllegalArgumentException.class, () ->
                SkillPackService.exportPack(ws1, "vanilla-survival", packsRoot, opts, null, authorState, authorKb));
        assertThrows(IllegalArgumentException.class, () ->
                SkillPackService.exportPack(ws1, "tabula_rasa", packsRoot, opts, null, authorState, authorKb));

        // Reject export if validator reports JS error (nothing written)
        assertThrows(IllegalArgumentException.class, () ->
                SkillPackService.exportPack(ws1, "bad-pack", packsRoot, opts,
                        entry -> "syntax error", authorState, authorKb));
        assertFalse(Files.exists(packsRoot.resolve("bad-pack")));

        // Valid export
        JsonObject exp = SkillPackService.exportPack(ws1, "mek-helpers", packsRoot, opts, entry -> null, authorState, authorKb);
        assertTrue(exp.get("ok").getAsBoolean());
        assertEquals("addon", exp.get("kind").getAsString());
        assertEquals(3, exp.get("exported_files").getAsInt());
        assertEquals(1, exp.get("mod_knowledge_entries").getAsInt());

        JsonObject packJson = JsonParser.parseString(
                Files.readString(packsRoot.resolve("mek-helpers/pack.json"), StandardCharsets.UTF_8)).getAsJsonObject();
        assertTrue(packJson.getAsJsonArray("cognitionHooks").toString().contains("cognition/mod_watch"));
        assertFalse(packJson.getAsJsonArray("cognitionHooks").toString().contains("cognition/missing"));
        assertTrue(packJson.getAsJsonArray("unresolved_requires").toString().contains("skills/external_helper"));
        // Core files excluded
        assertFalse(packJson.getAsJsonArray("files").toString().contains("behaviors/kernel.js"));

        // Overwrite protection
        assertThrows(IllegalArgumentException.class, () ->
                SkillPackService.exportPack(ws1, "mek-helpers", packsRoot, opts, entry -> null, authorState, authorKb));

        // Install round-trip into clean consumer workspace with fresh knowledge store
        DefaultBrainLibrary.ensureUnpacked(ws2, SkillPackService.PROFILE_TABULA_RASA, packsRoot);
        ModKnowledgeService consumerKb = ModKnowledgeService.forExactFile(tmp.resolve("consumer_kb.json"));
        JsonObject inst = SkillPackService.installPack(ws2, "mek-helpers", packsRoot, false, consumerKb);
        assertTrue(inst.get("ok").getAsBoolean());
        assertEquals(3, inst.get("installed_files").getAsInt());
        assertTrue(Files.isRegularFile(ws2.resolve("skills/mekanism/crusher.js")));
        assertTrue(Files.isRegularFile(ws2.resolve("projects/ore_line.js")));
        assertTrue(Files.isRegularFile(ws2.resolve("cognition/mod_watch.js")));
        assertEquals(1, inst.getAsJsonObject("mod_knowledge").get("imported").getAsInt());
        assertNotNull(consumerKb.get("mekanism:crusher"));

        // Reset tabula_rasa removes nested projects/skills when keepSkills=false
        JsonObject reset = SkillPackService.resetToTabulaRasa(ws2, false);
        assertTrue(reset.get("ok").getAsBoolean());
        assertFalse(Files.exists(ws2.resolve("skills/mekanism/crusher.js")));
        assertFalse(Files.exists(ws2.resolve("projects/ore_line.js")));
        assertFalse(Files.exists(ws2.resolve("cognition/mod_watch.js")));
        authorKb.flush();
        consumerKb.flush();
    }

    @Test
    void jsReadOnlyQueryExposesCtxKnowledgeGetAndQuery(@TempDir Path tmp) throws Exception {
        MineFriendConfig cfg = MineFriendConfig.load(tmp.resolve("bot_js_kb"));
        Path ws = cfg.getBaseDir();
        EventBusQueue bus = new EventBusQueue();
        AgentStateService state = new AgentStateService(ws);
        WorldMapService map = new WorldMapService(ws);
        ModKnowledgeService kb = ModKnowledgeService.forExactFile(tmp.resolve("kb.json"));

        JsonObject patch = new JsonObject();
        patch.addProperty("kind", "block");
        patch.addProperty("summary", "Needs silk touch");
        patch.addProperty("confidence", "verified");
        kb.upsert("minecraft:spawner", patch, "Nova");

        JsBrainEngine engine = new JsBrainEngine(cfg, bus);
        try {
            BotHardwareBridge bridge = new BotHardwareBridge(null, null, state, bus, engine, map, null);
            bridge.setModKnowledgeOverride(kb);

            JsonObject qRes = engine.executeReadOnlyQuery(
                    bridge,
                    "var e = ctx.knowledge.get('minecraft:spawner'); " +
                            "var hits = ctx.knowledge.query('silk', 4); " +
                            "var miss = ctx.knowledge.get('unknown:thing'); " +
                            "return { summary: e ? e.summary : null, hitsCount: hits.length, missIsNull: miss === null };",
                    true,
                    new JsonObject(),
                    150
            );
            assertTrue(qRes.get("ok").getAsBoolean(), qRes.toString());
            JsonObject result = qRes.getAsJsonObject("result");
            assertEquals("Needs silk touch", result.get("summary").getAsString());
            assertEquals(1, result.get("hitsCount").getAsInt());
            assertTrue(result.get("missIsNull").getAsBoolean());
        } finally {
            engine.shutdown();
            kb.flush();
        }
    }
}
