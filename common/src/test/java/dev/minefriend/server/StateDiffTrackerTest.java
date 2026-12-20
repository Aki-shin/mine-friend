package dev.minefriend.server;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import dev.minefriend.brain.BotHardwareBridge;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class StateDiffTrackerTest {

    private static JsonObject snapshot(double x, double health, int dropStacks, int dropItems) {
        JsonObject pos = new JsonObject();
        pos.addProperty("x", x);
        pos.addProperty("y", 64.0);
        pos.addProperty("z", 0.0);

        JsonObject self = new JsonObject();
        self.add("pos", pos);
        self.addProperty("health", health);
        self.addProperty("food", 20);
        self.add("inventory_totals", new JsonObject());

        JsonObject ne = new JsonObject();
        ne.addProperty("dropped_stacks_total", dropStacks);
        ne.addProperty("dropped_items_total", dropItems);

        JsonObject root = new JsonObject();
        root.addProperty("in_world", true);
        root.addProperty("dimension", "minecraft:overworld");
        root.addProperty("biome", "minecraft:plains");
        root.add("self", self);
        root.add("nearby_entities", ne);
        return root;
    }

    private static JsonObject presence(boolean alive) {
        JsonObject p = new JsonObject();
        p.addProperty("joined", true);
        p.addProperty("alive", alive);
        p.addProperty("awaiting_respawn", !alive);
        return p;
    }

    @Test
    void nullSnapshotPreservesSpatialBaselineWithoutFalseDeltas() {
        StateDiffTracker tracker = new StateDiffTracker();
        JsonObject first = tracker.computeAndAdvance("c", snapshot(10, 20, 0, 0), presence(true), "beh", "br", "goal", Set.of());
        assertTrue(first.get("first_snapshot").getAsBoolean());

        JsonObject unavailable = tracker.computeAndAdvance("c", null, presence(true), "beh", "br", "goal", Set.of());
        assertTrue(unavailable.get("snapshot_unavailable").getAsBoolean());
        assertFalse(unavailable.get("has_changes").getAsBoolean());

        JsonObject moved = tracker.computeAndAdvance("c", snapshot(14, 20, 0, 0), presence(true), "beh", "br", "goal", Set.of());
        assertTrue(moved.get("has_changes").getAsBoolean());
        assertEquals(4.0, moved.get("moved_blocks").getAsDouble());
    }

    @Test
    void detectsDropDecreasesItemCountDeltaAndPaginatesNotablePlacements() {
        StateDiffTracker tracker = new StateDiffTracker();
        tracker.computeAndAdvance("c", snapshot(0, 20, 3, 10), presence(true), "beh", "br", "g", Set.of(),
                new BotHardwareBridge.ActionTelemetrySnapshot(Map.of(), Map.of(), List.of()));

        JsonObject dropShrink = tracker.computeAndAdvance("c", snapshot(0, 20, 1, 2), presence(true), "beh", "br", "g", Set.of(),
                new BotHardwareBridge.ActionTelemetrySnapshot(Map.of(), Map.of(), List.of()));
        assertTrue(dropShrink.has("nearby_drops"));
        assertEquals(1, dropShrink.getAsJsonObject("nearby_drops").get("stacks").getAsInt());

        JsonObject dropMerge = tracker.computeAndAdvance("c", snapshot(0, 20, 1, 18), presence(true), "beh", "br", "g", Set.of(),
                new BotHardwareBridge.ActionTelemetrySnapshot(Map.of(), Map.of(), List.of()));
        assertTrue(dropMerge.has("nearby_drops"));
        assertEquals(18, dropMerge.getAsJsonObject("nearby_drops").get("items").getAsInt());

        List<BotHardwareBridge.PlacedNotableBlock> placements = new ArrayList<>();
        for (int i = 1; i <= 20; i++) {
            placements.add(new BotHardwareBridge.PlacedNotableBlock(i, "minecraft:chest", i, 64, 0, 1000L + i));
        }
        BotHardwareBridge.ActionTelemetrySnapshot snapTele = new BotHardwareBridge.ActionTelemetrySnapshot(Map.of(), Map.of("minecraft:chest", 20L), placements);

        JsonObject batch1 = tracker.computeAndAdvance("c", snapshot(0, 20, 1, 18), presence(true), "beh", "br", "g", Set.of(), snapTele);
        assertEquals(16, batch1.getAsJsonArray("notable_blocks_placed").size());
        assertTrue(batch1.get("notable_blocks_more_pending").getAsBoolean());

        JsonObject batch2 = tracker.computeAndAdvance("c", snapshot(0, 20, 1, 18), presence(true), "beh", "br", "g", Set.of(), snapTele);
        assertEquals(4, batch2.getAsJsonArray("notable_blocks_placed").size());
        assertFalse(batch2.has("notable_blocks_more_pending"));
    }

    @Test
    void emitsMotionProprioceptionDeltasWithoutHardcodedStalls() {
        StateDiffTracker tracker = new StateDiffTracker();
        BotHardwareBridge.ActionTelemetrySnapshot t1 = new BotHardwareBridge.ActionTelemetrySnapshot(
                Map.of(), Map.of(), List.of(), 0.0, 0L, 0L, 0L, 0.0);
        tracker.computeAndAdvance("m", snapshot(10.0, 20, 0, 0), presence(true), "behaviors/kernel", "step", "g", Set.of(), t1);

        BotHardwareBridge.ActionTelemetrySnapshot t2 = new BotHardwareBridge.ActionTelemetrySnapshot(
                Map.of(), Map.of(), List.of(), 12.4, 6L, 40L, 20L, 14.5);
        JsonObject diff = tracker.computeAndAdvance("m", snapshot(10.5, 20, 0, 0), presence(true), "behaviors/kernel", "step", "g", Set.of(), t2);

        assertTrue(diff.get("has_changes").getAsBoolean());
        assertTrue(diff.has("motion"));
        JsonObject motion = diff.getAsJsonObject("motion");
        assertEquals(0.5, motion.get("net_displacement").getAsDouble());
        assertEquals(12.4, motion.get("path_distance").getAsDouble());
        assertEquals(6L, motion.get("jumps").getAsLong());
        assertEquals(2.0, motion.get("water_sec").getAsDouble());
        assertEquals(1.0, motion.get("air_sec").getAsDouble());
        assertEquals(14.5, motion.get("task_age_sec").getAsDouble());
    }

    @Test
    void detectsNightMainHandDurabilityWaterLightAndHostileDeltas() {
        StateDiffTracker tracker = new StateDiffTracker();
        JsonObject s1 = snapshot(0, 20, 0, 0);
        s1.addProperty("is_night", false);
        JsonObject self1 = s1.getAsJsonObject("self");
        self1.addProperty("main_hand", "minecraft:iron_pickaxe x1");
        self1.addProperty("main_hand_durability", 100);
        self1.addProperty("under_water", false);
        self1.addProperty("air_supply", 300);
        self1.addProperty("block_light", 10);
        s1.getAsJsonObject("nearby_entities").add("hostiles", new JsonArray());

        tracker.computeAndAdvance("env", s1, presence(true), "behaviors/kernel", "idle", "g", Set.of());

        JsonObject s2 = snapshot(0, 20, 0, 0);
        s2.addProperty("is_night", true);
        JsonObject self2 = s2.getAsJsonObject("self");
        self2.addProperty("main_hand", "minecraft:stone_pickaxe x1");
        self2.addProperty("main_hand_durability", 18);
        self2.addProperty("under_water", true);
        self2.addProperty("air_supply", 90);
        self2.addProperty("block_light", 1);
        JsonArray hostiles2 = new JsonArray();
        hostiles2.add(new JsonObject());
        hostiles2.add(new JsonObject());
        s2.getAsJsonObject("nearby_entities").add("hostiles", hostiles2);

        JsonObject diff = tracker.computeAndAdvance("env", s2, presence(true), "behaviors/kernel", "idle", "g", Set.of());
        assertTrue(diff.get("has_changes").getAsBoolean());
        assertTrue(diff.getAsJsonObject("is_night_changed").get("to").getAsBoolean());
        assertEquals("minecraft:stone_pickaxe x1", diff.getAsJsonObject("main_hand_changed").get("to").getAsString());
        assertEquals(18, diff.get("main_hand_durability").getAsInt());
        assertTrue(diff.get("under_water").getAsBoolean());
        assertEquals(90, diff.get("air_supply").getAsInt());
        assertEquals(1, diff.get("block_light").getAsInt());
        assertEquals(2, diff.getAsJsonObject("hostiles_count").get("to").getAsInt());

        // Daylight outdoors must NOT fire false block_light darkness transition when leaving a torch
        StateDiffTracker dayTracker = new StateDiffTracker();
        JsonObject d1 = snapshot(0, 20, 0, 0);
        d1.addProperty("is_night", false);
        d1.getAsJsonObject("self").addProperty("block_light", 10);
        d1.getAsJsonObject("self").addProperty("sky_light", 15);
        dayTracker.computeAndAdvance("day", d1, presence(true), "behaviors/kernel", "idle", "g", Set.of());

        JsonObject d2 = snapshot(0, 20, 0, 0);
        d2.addProperty("is_night", false);
        d2.getAsJsonObject("self").addProperty("block_light", 0);
        d2.getAsJsonObject("self").addProperty("sky_light", 15);
        JsonObject dayDiff = dayTracker.computeAndAdvance("day", d2, presence(true), "behaviors/kernel", "idle", "g", Set.of());
        assertFalse(dayDiff.has("block_light"), "Sunlit noon must not report low-light delta");

        // Stepping from sunlit outdoors into an unlit cave during daytime MUST report darkness transition
        JsonObject d3 = snapshot(0, 20, 0, 0);
        d3.addProperty("is_night", false);
        d3.getAsJsonObject("self").addProperty("block_light", 0);
        d3.getAsJsonObject("self").addProperty("sky_light", 0);
        JsonObject caveDiff = dayTracker.computeAndAdvance("day", d3, presence(true), "behaviors/kernel", "idle", "g", Set.of());
        assertEquals(0, caveDiff.get("block_light").getAsInt());
    }

    @Test
    void emitsBrainEnabledChangedDelta() {
        StateDiffTracker tracker = new StateDiffTracker();
        tracker.computeAndAdvance("p", snapshot(0, 20, 0, 0), presence(true), "behaviors/kernel", "idle", "g", Set.of(), null, true);

        JsonObject paused = tracker.computeAndAdvance("p", snapshot(0, 20, 0, 0), presence(true), "behaviors/kernel", "idle", "g", Set.of(), null, false);
        assertTrue(paused.get("has_changes").getAsBoolean());
        assertTrue(paused.has("brain_enabled_changed"));
        assertTrue(paused.getAsJsonObject("brain_enabled_changed").get("from").getAsBoolean());
        assertFalse(paused.getAsJsonObject("brain_enabled_changed").get("to").getAsBoolean());

        JsonObject resumed = tracker.computeAndAdvance("p", snapshot(0, 20, 0, 0), presence(true), "behaviors/kernel", "idle", "g", Set.of(), null, true);
        assertTrue(resumed.get("has_changes").getAsBoolean());
        assertFalse(resumed.getAsJsonObject("brain_enabled_changed").get("from").getAsBoolean());
        assertTrue(resumed.getAsJsonObject("brain_enabled_changed").get("to").getAsBoolean());
    }

    @Test
    void emitsFriendStateDeltaOnlyWhenVisibleAndOmitsGamemode() {
        StateDiffTracker tracker = new StateDiffTracker();

        JsonObject s1 = snapshot(0, 20, 0, 0);
        JsonObject f1 = new JsonObject();
        f1.addProperty("name", "Alex");
        f1.addProperty("same_dimension", true);
        f1.addProperty("visible", true);
        f1.addProperty("flying", false);
        f1.addProperty("fall_flying", false);
        f1.addProperty("is_alive", true);
        s1.add("friend", f1);
        tracker.computeAndAdvance("fv", s1, presence(true), "behaviors/kernel", "idle", "g", Set.of());

        JsonObject s2 = snapshot(0, 20, 0, 0);
        JsonObject f2 = new JsonObject();
        f2.addProperty("name", "Alex");
        f2.addProperty("same_dimension", true);
        f2.addProperty("visible", true);
        f2.addProperty("flying", true);
        f2.addProperty("fall_flying", false);
        f2.addProperty("is_passenger", true);
        f2.addProperty("vehicle_type", "minecraft:boat");
        f2.addProperty("is_alive", true);
        s2.add("friend", f2);
        JsonObject diff2 = tracker.computeAndAdvance("fv", s2, presence(true), "behaviors/kernel", "idle", "g", Set.of());
        assertTrue(diff2.has("friend_flying_changed"));
        assertTrue(diff2.get("friend_flying_changed").getAsBoolean());
        assertTrue(diff2.has("friend_vehicle_changed"));
        assertEquals("minecraft:boat", diff2.get("friend_vehicle_changed").getAsString());
        assertFalse(diff2.has("friend_gamemode_changed"));

        // Hidden behind wall (visible=false): must NOT emit flying delta from stale/invisible state
        JsonObject s3 = snapshot(0, 20, 0, 0);
        JsonObject f3 = new JsonObject();
        f3.addProperty("name", "Alex");
        f3.addProperty("same_dimension", true);
        f3.addProperty("visible", false);
        f3.addProperty("flying", false);
        f3.addProperty("is_alive", true);
        s3.add("friend", f3);
        JsonObject diff3 = tracker.computeAndAdvance("fv", s3, presence(true), "behaviors/kernel", "idle", "g", Set.of());
        assertFalse(diff3.has("friend_flying_changed"), "Must not emit flying delta while friend is not visible");
    }

    @Test
    void deduplicatesSkillNamesAndActiveParamsPerCursorAndOmitsZeroMotion() {
        StateDiffTracker tracker = new StateDiffTracker();
        assertTrue(tracker.shouldEmitSkillNames("c1", "[\"skills/a\"]"));
        assertFalse(tracker.shouldEmitSkillNames("c1", "[\"skills/a\"]"));
        assertTrue(tracker.shouldEmitSkillNames("c2", "[\"skills/a\"]"));
        assertTrue(tracker.shouldEmitSkillNames("c1", "[\"skills/a\",\"skills/b\"]"));

        assertTrue(tracker.shouldEmitActiveParams("c1", "{\"k\":1}"));
        assertFalse(tracker.shouldEmitActiveParams("c1", "{\"k\":1}"));
        assertTrue(tracker.shouldEmitActiveParams("c1", "{\"k\":2}"));

        tracker.recordSentHashes("c1", "[\"skills/z\"]", "{\"m\":1}");
        assertFalse(tracker.shouldEmitSkillNames("c1", "[\"skills/z\"]"));
        assertFalse(tracker.shouldEmitActiveParams("c1", "{\"m\":1}"));

        // Zero-motion when stationary and activeTaskAgeSec < 0.05
        BotHardwareBridge.ActionTelemetrySnapshot idle = new BotHardwareBridge.ActionTelemetrySnapshot(
                Map.of(), Map.of(), List.of(), 0.0, 0L, 0L, 0L, 0.01);
        tracker.computeAndAdvance("zm", snapshot(5.0, 20, 0, 0), presence(true), "behaviors/kernel", "idle", "g", Set.of(), idle);
        JsonObject idleDiff = tracker.computeAndAdvance("zm", snapshot(5.0, 20, 0, 0), presence(true), "behaviors/kernel", "idle", "g", Set.of(), idle);
        assertFalse(idleDiff.has("motion"), "Zero-motion block must be omitted when stationary and task_age_sec < 0.05");

        BotHardwareBridge.ActionTelemetrySnapshot active = new BotHardwareBridge.ActionTelemetrySnapshot(
                Map.of(), Map.of(), List.of(), 0.0, 0L, 0L, 0L, 0.2);
        JsonObject activeDiff = tracker.computeAndAdvance("zm", snapshot(5.0, 20, 0, 0), presence(true), "behaviors/kernel", "idle", "g", Set.of(), active);
        assertTrue(activeDiff.has("motion"), "Motion block must be kept when task_age_sec >= 0.05");
    }

    @Test
    void quietTimeoutDoesNotRatchetBaselineAndTracksWeatherHazardsAndUnconditionalFriendAlive() {
        StateDiffTracker tracker = new StateDiffTracker();
        BotHardwareBridge.ActionTelemetrySnapshot idle = new BotHardwareBridge.ActionTelemetrySnapshot(
                Map.of(), Map.of(), List.of(), 0.0, 0L, 0L, 0L, 0.0);

        JsonObject s0 = snapshot(10.0, 20, 0, 0);
        s0.addProperty("is_raining", false);
        JsonObject f0 = new JsonObject();
        f0.addProperty("name", "Alex");
        f0.addProperty("same_dimension", true);
        f0.addProperty("visible", false);
        f0.addProperty("is_alive", true);
        f0.addProperty("distance", 20.0);
        s0.add("friend", f0);
        tracker.computeAndAdvance("drift", s0, presence(true), "behaviors/kernel", "idle", "g", Set.of(), idle);

        // First sub-threshold move (+0.15m < 0.25m) -> no change, MUST keep baseline at 10.0
        JsonObject s1 = s0.deepCopy();
        s1.getAsJsonObject("self").getAsJsonObject("pos").addProperty("x", 10.15);
        JsonObject d1 = tracker.computeAndAdvance("drift", s1, presence(true), "behaviors/kernel", "idle", "g", Set.of(), idle);
        assertFalse(d1.get("has_changes").getAsBoolean());

        // Second sub-threshold move (+0.15m more -> 10.30m vs 10.0m anchor) -> MUST report moved_blocks
        JsonObject s2 = s0.deepCopy();
        s2.getAsJsonObject("self").getAsJsonObject("pos").addProperty("x", 10.30);
        JsonObject d2 = tracker.computeAndAdvance("drift", s2, presence(true), "behaviors/kernel", "idle", "g", Set.of(), idle);
        assertTrue(d2.get("has_changes").getAsBoolean());
        assertTrue(d2.has("moved_blocks"));

        // Weather, self hazard, and occluded friend death must emit deltas
        JsonObject s3 = s2.deepCopy();
        s3.addProperty("is_raining", true);
        s3.getAsJsonObject("self").addProperty("on_fire", true);
        s3.getAsJsonObject("friend").addProperty("is_alive", false);
        JsonObject d3 = tracker.computeAndAdvance("drift", s3, presence(true), "behaviors/kernel", "idle", "g", Set.of(), idle);
        assertTrue(d3.get("has_changes").getAsBoolean());
        assertTrue(d3.get("is_raining_changed").getAsBoolean());
        assertTrue(d3.get("on_fire_changed").getAsBoolean());
        assertFalse(d3.get("friend_alive_changed").getAsBoolean());
    }

    @Test
    void detectsObjectShapedActiveEffectsAndIgnoresOmittedFriendAlive() {
        StateDiffTracker tracker = new StateDiffTracker();
        JsonObject s0 = snapshot(0, 20, 0, 0);
        JsonObject f0 = new JsonObject();
        f0.addProperty("name", "Alex");
        f0.addProperty("same_dimension", true);
        f0.addProperty("visible", true);
        f0.addProperty("is_alive", false);
        s0.add("friend", f0);
        s0.getAsJsonObject("self").add("active_effects", new com.google.gson.JsonArray());
        tracker.computeAndAdvance("eff", s0, presence(true), "behaviors/kernel", "idle", "g", Set.of());

        // Object-shaped active_effects (matching WorldSnapshotService) + omitted is_alive on cross-dim switch
        JsonObject s1 = snapshot(0, 20, 0, 0);
        com.google.gson.JsonArray effArr = new com.google.gson.JsonArray();
        JsonObject poison = new JsonObject();
        poison.addProperty("id", "minecraft:poison");
        poison.addProperty("amplifier", 1);
        poison.addProperty("duration_ticks", 120);
        poison.addProperty("harmful", true);
        effArr.add(poison);
        s1.getAsJsonObject("self").add("active_effects", effArr);
        JsonObject f1 = new JsonObject();
        f1.addProperty("name", "Alex");
        f1.addProperty("same_dimension", false);
        s1.add("friend", f1);

        JsonObject d1 = tracker.computeAndAdvance("eff", s1, presence(true), "behaviors/kernel", "idle", "g", Set.of());
        assertTrue(d1.get("has_changes").getAsBoolean());
        assertTrue(d1.has("active_effects_changed"));
        assertFalse(d1.has("friend_alive_changed"), "Omitted friend.is_alive must not fabricate friend_alive_changed");
    }

    @Test
    void emitsGameModeAndFlyingDeltasWithHasSelfAndNullFallbackGuards() {
        StateDiffTracker tracker = new StateDiffTracker();

        // Pre-spawn (no self) -> spawn (survival): must NOT emit spurious game_mode_changed
        JsonObject noSelf = new JsonObject();
        noSelf.addProperty("in_world", false);
        tracker.computeAndAdvance("gm", noSelf, presence(false), "behaviors/kernel", "idle", "g", Set.of());

        JsonObject s1 = snapshot(0, 20, 0, 0);
        s1.getAsJsonObject("self").addProperty("game_mode", "survival");
        JsonObject spawnDiff = tracker.computeAndAdvance("gm", s1, presence(true), "behaviors/kernel", "idle", "g", Set.of());
        assertFalse(spawnDiff.has("game_mode_changed"), "Spawn from no-self must not emit game_mode_changed");
        assertFalse(spawnDiff.has("flying_changed"), "Spawn from no-self must not emit flying_changed");

        // Transient null snapshot preserves baseline without flipping mode/flying
        JsonObject nullDiff = tracker.computeAndAdvance("gm", null, presence(true), "behaviors/kernel", "idle", "g", Set.of());
        assertFalse(nullDiff.has("game_mode_changed"));
        assertFalse(nullDiff.has("flying_changed"));

        // Real transition: survival -> creative + flying=true
        JsonObject s2 = snapshot(0, 20, 0, 0);
        s2.getAsJsonObject("self").addProperty("game_mode", "creative");
        s2.getAsJsonObject("self").addProperty("flying", true);
        JsonObject d2 = tracker.computeAndAdvance("gm", s2, presence(true), "behaviors/kernel", "idle", "g", Set.of());
        assertTrue(d2.has("game_mode_changed"));
        assertEquals("survival", d2.getAsJsonObject("game_mode_changed").get("from").getAsString());
        assertEquals("creative", d2.getAsJsonObject("game_mode_changed").get("to").getAsString());
        assertTrue(d2.has("flying_changed"));
        assertFalse(d2.getAsJsonObject("flying_changed").get("from").getAsBoolean());
        assertTrue(d2.getAsJsonObject("flying_changed").get("to").getAsBoolean());

        // Real transition back: creative -> survival + flying omitted (false)
        JsonObject s3 = snapshot(0, 20, 0, 0);
        s3.getAsJsonObject("self").addProperty("game_mode", "survival");
        JsonObject d3 = tracker.computeAndAdvance("gm", s3, presence(true), "behaviors/kernel", "idle", "g", Set.of());
        assertEquals("survival", d3.getAsJsonObject("game_mode_changed").get("to").getAsString());
        assertFalse(d3.getAsJsonObject("flying_changed").get("to").getAsBoolean());
    }
}
