package dev.minefriend.brain;

import com.google.gson.JsonObject;
import dev.minefriend.config.MineFriendConfig;
import dev.minefriend.events.EventBusQueue;
import dev.minefriend.memory.AgentStateService;
import dev.minefriend.memory.WorldMapService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MultiPlayerSocialTest {

    @Test
    void relationshipsSupportMirroringLruPinningCapsAndCompactBottleneck(@TempDir Path tmp) {
        AgentStateService state = new AgentStateService(tmp.resolve("bot_social"));
        state.setPrimaryFriendName("Triminum");

        // Legacy patch mirrors into WM.relationships["Triminum"]
        state.patchRelationshipFromJson("{\"warmth\":0.8,\"note\":\"main\"}", true);
        JsonObject wm1 = state.getWmCopy();
        assertEquals(0.8, wm1.getAsJsonObject("relationship").get("warmth").getAsDouble(), 0.001);
        assertEquals(0.8, wm1.getAsJsonObject("relationships").getAsJsonObject("Triminum").get("warmth").getAsDouble(), 0.001);

        // Single-player bottleneck omits redundant `relationships`
        JsonObject bnSingle = state.buildCognitiveBottleneckJson(4);
        assertTrue(bnSingle.has("relationship"));
        assertFalse(bnSingle.has("relationships"));

        // Case-insensitive update preserves canonical key and mirrors back to legacy `relationship`
        state.patchRelationshipFromJson("{\"trust\":0.95}", "triminum", true);
        JsonObject wm2 = state.getWmCopy();
        assertEquals(1, wm2.getAsJsonObject("relationships").size());
        assertTrue(wm2.getAsJsonObject("relationships").has("Triminum"));
        assertEquals(0.95, wm2.getAsJsonObject("relationship").get("trust").getAsDouble(), 0.001);

        // Per-player key cap (8 keys max)
        StringBuilder manyKeys = new StringBuilder("{");
        for (int i = 0; i < 12; i++) {
            if (i > 0) manyKeys.append(',');
            manyKeys.append("\"k").append(i).append("\":").append(i);
        }
        manyKeys.append('}');
        JsonObject aliceRes = state.patchRelationshipFromJson(manyKeys.toString(), "Alice", true);
        assertEquals(8, aliceRes.size());

        // Null deletes key, removing all keys deletes player entry
        state.patchRelationshipFromJson("{\"note\":\"temp\"}", "Ghost", true);
        assertTrue(state.getWmCopy().getAsJsonObject("relationships").has("Ghost"));
        state.patchRelationshipFromJson("{\"note\":null}", "Ghost", true);
        assertFalse(state.getWmCopy().getAsJsonObject("relationships").has("Ghost"));

        // LRU cap (16 players) pins primary friend "Triminum"
        for (int i = 0; i < 20; i++) {
            state.patchRelationshipFromJson("{\"seen\":" + i + "}", "Player" + i, false);
        }
        JsonObject rels = state.getWmCopy().getAsJsonObject("relationships");
        assertTrue(rels.size() <= 16);
        assertTrue(rels.has("Triminum"), "Primary friend must stay pinned during LRU eviction");

        // Bottleneck selects <= 4 entries prioritizing primary + nearby players
        JsonObject bnMulti = state.buildCognitiveBottleneckJson(4, List.of("Player5", "Player7"));
        assertTrue(bnMulti.has("relationships"));
        JsonObject bnRels = bnMulti.getAsJsonObject("relationships");
        assertTrue(bnRels.size() <= 4);
        assertTrue(bnRels.has("Triminum"));
        assertTrue(bnRels.has("Player5"));
        assertTrue(bnRels.has("Player7"));
        assertTrue(bnRels.toString().getBytes(StandardCharsets.UTF_8).length <= 1536);

        // Switching primary friend isolates legacy WM.relationship (zero cross-player contamination)
        state.setPrimaryFriendName("Player5");
        JsonObject p5Legacy = state.getWmCopy().getAsJsonObject("relationship");
        assertEquals(5, p5Legacy.get("seen").getAsInt());
        assertFalse(p5Legacy.has("trust"), "Switching primary to Player5 must not leak Triminum's legacy fields");
        state.setPrimaryFriendName("Triminum");
        assertEquals(0.95, state.getWmCopy().getAsJsonObject("relationship").get("trust").getAsDouble(), 0.001);

        state.flush();
    }

    @Test
    void jsSandboxAllowsPlayerViewAndPatchRelationshipAcceptsPlayerName(@TempDir Path tmp) throws Exception {
        assertTrue(JsSandboxRuntime.isAllowedSandboxClass("dev.minefriend.brain.BotHardwareBridge$PlayerView"));
        assertTrue(JsSandboxRuntime.isAllowedSandboxClass("[Ldev.minefriend.brain.BotHardwareBridge$PlayerView;"));

        MineFriendConfig cfg = MineFriendConfig.load(tmp.resolve("bot_js_social"));
        Path ws = cfg.getBaseDir();
        EventBusQueue bus = new EventBusQueue();
        AgentStateService state = new AgentStateService(ws);
        state.setPrimaryFriendName("Triminum");
        WorldMapService map = new WorldMapService(ws);
        JsBrainEngine engine = new JsBrainEngine(cfg, bus);
        try {
            BotHardwareBridge bridge = new BotHardwareBridge(null, null, state, bus, engine, map, null);
            Path skill = ws.resolve("skills/social_probe.js");
            Files.createDirectories(skill.getParent());
            Files.writeString(skill,
                    "module.exports = function(ctx) { " +
                            "ctx.state.patchRelationship({ rapport: 0.7 }, 'Alice'); " +
                            "var ps = ctx.sensors.getNearbyPlayers(24); " +
                            "ctx.state.setScratch('nearby_count', ps.length); " +
                            "return 'SUCCESS'; };\n",
                    StandardCharsets.UTF_8);
            JsonObject task = new JsonObject();
            task.addProperty("module", "skills/social_probe");
            engine.enqueueTask(task, false);
            engine.tick(bridge);

            JsonObject wm = state.getWmCopy();
            assertEquals(0.7, wm.getAsJsonObject("relationships").getAsJsonObject("Alice").get("rapport").getAsDouble(), 0.001);
            assertEquals(0, wm.getAsJsonObject("scratchpad").get("nearby_count").getAsInt());
        } finally {
            engine.shutdown();
            state.flush();
        }
    }
}
