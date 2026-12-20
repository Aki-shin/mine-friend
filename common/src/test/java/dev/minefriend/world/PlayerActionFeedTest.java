package dev.minefriend.world;

import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PlayerActionFeedTest {

    @Test
    void captureTimeWitnessIsolationMaskingCoalescingAndLogoutEviction() {
        PlayerActionFeed feed = new PlayerActionFeed();
        UUID botA = UUID.randomUUID();
        UUID botB = UUID.randomUUID();
        UUID player = UUID.randomUUID();
        long t0 = 1_000_000L;

        // Action witnessed by botA (actor visible) and NOT by botB
        feed.recordRawForTest(t0, player, "triminum", "minecraft:overworld",
                "broke_block", "minecraft:stone", "minecraft:iron_pickaxe",
                10, 64, 10, "", "", Map.of(botA, true));
        // Second identical break within 1.5s & 6m with identical witnesses coalesces into count=2
        feed.recordRawForTest(t0 + 400L, player, "triminum", "minecraft:overworld",
                "broke_block", "minecraft:stone", "minecraft:iron_pickaxe",
                11, 64, 10, "", "", Map.of(botA, true));
        // Third break with DIFFERENT witness set must NOT coalesce into prior entry
        feed.recordRawForTest(t0 + 800L, player, "triminum", "minecraft:overworld",
                "broke_block", "minecraft:stone", "minecraft:iron_pickaxe",
                12, 64, 10, "", "", Map.of(botA, false, botB, true));

        var snapA = feed.snapshotForCompanionAt(t0 + 1000L, botA, "minecraft:overworld", 10, 64, 10, 0L, 30, 24.0, 10, null);
        assertEquals(2, snapA.entries().size());
        assertEquals(2, snapA.entries().get(0).get("count").getAsInt());
        assertEquals("triminum", snapA.entries().get(0).get("actor").getAsString());
        assertTrue(snapA.entries().get(0).get("actor_visible").getAsBoolean());
        // Entry 2 was witnessed as block-only by botA -> actor must be masked as "unknown"
        assertEquals("unknown", snapA.entries().get(1).get("actor").getAsString());
        assertFalse(snapA.entries().get(1).get("actor_visible").getAsBoolean());

        // botB MUST NOT see entry 1 (zero retroactive leakage!)
        var snapB = feed.snapshotForCompanionAt(t0 + 1000L, botB, "minecraft:overworld", 10, 64, 10, 0L, 30, 24.0, 10, null);
        assertEquals(1, snapB.entries().size());
        assertEquals("triminum", snapB.entries().get(0).get("actor").getAsString());

        // Dimension filter blocks cross-dim leaks
        var wrongDim = feed.snapshotForCompanionAt(t0 + 1000L, botA, "minecraft:the_nether", 10, 64, 10, 0L, 30, 24.0, 10, null);
        assertTrue(wrongDim.entries().isEmpty());

        // TTL expiry hides actions older than 30s
        var expired = feed.snapshotForCompanionAt(t0 + 35_000L, botA, "minecraft:overworld", 10, 64, 10, 0L, 30, 24.0, 10, null);
        assertTrue(expired.entries().isEmpty());

        // Logout eviction clears player's buffer immediately
        feed.removePlayer(player);
        var afterLogout = feed.snapshotForCompanionAt(t0 + 1000L, botA, "minecraft:overworld", 10, 64, 10, 0L, 30, 24.0, 10, null);
        assertTrue(afterLogout.entries().isEmpty());
    }
}
