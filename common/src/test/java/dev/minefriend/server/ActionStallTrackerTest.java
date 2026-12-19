package dev.minefriend.server;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ActionStallTrackerTest {

    @Test
    void jumpingInPlaceStillTriggersStallAndRespectsCooldown() {
        ActionStallTracker tracker = new ActionStallTracker();

        assertEquals(0L, tracker.sample(1_000L, true, false, false, "demolish_box", 10.0, 64.0, 10.0, 0, 0, 123L));
        // Jumping in place (dy = 1.25 < 1.5, zero horiz move) must NOT reset stall timer
        assertEquals(0L, tracker.sample(10_000L, true, false, false, "demolish_box", 10.1, 65.25, 10.1, 0, 0, 123L));
        assertEquals(0L, tracker.sample(20_999L, true, false, false, "demolish_box", 10.0, 64.0, 10.0, 0, 0, 123L));

        long fired = tracker.sample(21_000L, true, false, false, "demolish_box", 10.0, 64.0, 10.0, 0, 0, 123L);
        assertEquals(20L, fired);

        // Cooldown of 25s suppresses immediate re-emits
        assertEquals(0L, tracker.sample(35_000L, true, false, false, "demolish_box", 10.0, 64.0, 10.0, 0, 0, 123L));
        assertEquals(0L, tracker.sample(45_999L, true, false, false, "demolish_box", 10.0, 64.0, 10.0, 0, 0, 123L));
        long firedAgain = tracker.sample(46_000L, true, false, false, "demolish_box", 10.0, 64.0, 10.0, 0, 0, 123L);
        assertTrue(firedAgain >= 45L);
    }

    @Test
    void physicalProgressResetsStallTimer() {
        ActionStallTracker tracker = new ActionStallTracker();

        assertEquals(0L, tracker.sample(0L, true, false, false, "dig", 0.0, 64.0, 0.0, 0, 0, 1L));
        // Horizontal move >= 0.75m
        assertEquals(0L, tracker.sample(15_000L, true, false, false, "dig", 0.8, 64.0, 0.0, 0, 0, 1L));
        // Block broken
        assertEquals(0L, tracker.sample(30_000L, true, false, false, "dig", 0.8, 64.0, 0.0, 1, 0, 1L));
        // Block placed
        assertEquals(0L, tracker.sample(45_000L, true, false, false, "dig", 0.8, 64.0, 0.0, 1, 1, 1L));
        // Inventory change
        assertEquals(0L, tracker.sample(60_000L, true, false, false, "dig", 0.8, 64.0, 0.0, 1, 1, 2L));
        // Container toggle
        assertEquals(0L, tracker.sample(75_000L, true, false, true, "dig", 0.8, 64.0, 0.0, 1, 1, 2L));
    }

    @Test
    void openContainerUsesLongerThresholdAndIdleOrSleepResets() {
        ActionStallTracker tracker = new ActionStallTracker();

        assertEquals(0L, tracker.sample(0L, true, false, true, "smelt", 0.0, 64.0, 0.0, 0, 0, 1L));
        assertEquals(0L, tracker.sample(25_000L, true, false, true, "smelt", 0.0, 64.0, 0.0, 0, 0, 1L));
        assertEquals(35L, tracker.sample(35_000L, true, false, true, "smelt", 0.0, 64.0, 0.0, 0, 0, 1L));

        // Sleeping resets
        assertEquals(0L, tracker.sample(36_000L, true, true, false, "sleep", 0.0, 64.0, 0.0, 0, 0, 1L));
        assertEquals(0L, tracker.sample(40_000L, true, false, false, "work", 0.0, 64.0, 0.0, 0, 0, 1L));
        assertEquals(0L, tracker.sample(55_000L, true, false, false, "work", 0.0, 64.0, 0.0, 0, 0, 1L));

        // Becoming idle resets
        assertEquals(0L, tracker.sample(56_000L, false, false, false, "kernel/idle", 0.0, 64.0, 0.0, 0, 0, 1L));
        assertEquals(0L, tracker.sample(60_000L, true, false, false, "work", 0.0, 64.0, 0.0, 0, 0, 1L));
        assertEquals(20L, tracker.sample(80_000L, true, false, false, "work", 0.0, 64.0, 0.0, 0, 0, 1L));
    }
}
