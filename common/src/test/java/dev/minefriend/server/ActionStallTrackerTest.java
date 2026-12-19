package dev.minefriend.server;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ActionStallTrackerTest {

    @Test
    void jumpingInPlaceStillTriggersStallAndRespectsExponentialBackoff() {
        ActionStallTracker tracker = new ActionStallTracker();

        assertEquals(0L, tracker.sample(1_000L, true, true, false, false, "task:t1", 0, 10.0, 64.0, 10.0, 0, 0, 123L, 0, 0, 0));
        // Jumping in place (dy = 1.25 < 1.5, zero horiz move) must NOT reset stall timer
        assertEquals(0L, tracker.sample(10_000L, true, true, false, false, "task:t1", 0, 10.1, 65.25, 10.1, 0, 0, 123L, 0, 0, 0));
        assertEquals(0L, tracker.sample(20_999L, true, true, false, false, "task:t1", 0, 10.0, 64.0, 10.0, 0, 0, 123L, 0, 0, 0));

        long fired1 = tracker.sample(21_000L, true, true, false, false, "task:t1", 0, 10.0, 64.0, 10.0, 0, 0, 123L, 0, 0, 0);
        assertEquals(20L, fired1);

        // First backoff cooldown = 25s
        assertEquals(0L, tracker.sample(45_999L, true, true, false, false, "task:t1", 0, 10.0, 64.0, 10.0, 0, 0, 123L, 0, 0, 0));
        long fired2 = tracker.sample(46_000L, true, true, false, false, "task:t1", 0, 10.0, 64.0, 10.0, 0, 0, 123L, 0, 0, 0);
        assertEquals(45L, fired2);

        // Second backoff cooldown = 50s
        assertEquals(0L, tracker.sample(95_999L, true, true, false, false, "task:t1", 0, 10.0, 64.0, 10.0, 0, 0, 123L, 0, 0, 0));
        long fired3 = tracker.sample(96_000L, true, true, false, false, "task:t1", 0, 10.0, 64.0, 10.0, 0, 0, 123L, 0, 0, 0);
        assertEquals(95L, fired3);

        // Third backoff cooldown = 100s
        assertEquals(0L, tracker.sample(195_999L, true, true, false, false, "task:t1", 0, 10.0, 64.0, 10.0, 0, 0, 123L, 0, 0, 0));
        long fired4 = tracker.sample(196_000L, true, true, false, false, "task:t1", 0, 10.0, 64.0, 10.0, 0, 0, 123L, 0, 0, 0);
        assertEquals(195L, fired4);

        // Capped backoff cooldown = 120s
        assertEquals(0L, tracker.sample(315_999L, true, true, false, false, "task:t1", 0, 10.0, 64.0, 10.0, 0, 0, 123L, 0, 0, 0));
        long fired5 = tracker.sample(316_000L, true, true, false, false, "task:t1", 0, 10.0, 64.0, 10.0, 0, 0, 123L, 0, 0, 0);
        assertEquals(315L, fired5);
    }

    @Test
    void physicalAndActionProgressResetsStallTimer() {
        ActionStallTracker tracker = new ActionStallTracker();

        assertEquals(0L, tracker.sample(0L, true, true, false, false, "dig", 0, 0.0, 64.0, 0.0, 0, 0, 1L, 0, 0, 0));
        // Horizontal move >= 0.75m
        assertEquals(0L, tracker.sample(15_000L, true, true, false, false, "dig", 0, 0.8, 64.0, 0.0, 0, 0, 1L, 0, 0, 0));
        // Block broken
        assertEquals(0L, tracker.sample(30_000L, true, true, false, false, "dig", 0, 0.8, 64.0, 0.0, 1, 0, 1L, 0, 0, 0));
        // Block placed
        assertEquals(0L, tracker.sample(45_000L, true, true, false, false, "dig", 0, 0.8, 64.0, 0.0, 1, 1, 1L, 0, 0, 0));
        // Inventory change
        assertEquals(0L, tracker.sample(60_000L, true, true, false, false, "dig", 0, 0.8, 64.0, 0.0, 1, 1, 2L, 0, 0, 0));
        // Container toggle
        assertEquals(0L, tracker.sample(75_000L, true, true, false, true, "dig", 0, 0.8, 64.0, 0.0, 1, 1, 2L, 0, 0, 0));
        // Mining progress
        assertEquals(0L, tracker.sample(90_000L, true, true, false, true, "dig", 0, 0.8, 64.0, 0.0, 1, 1, 2L, 35, 0, 0));
        // Using item ticks
        assertEquals(0L, tracker.sample(105_000L, true, true, false, true, "dig", 0, 0.8, 64.0, 0.0, 1, 1, 2L, 35, 18, 0));
        // XP progress
        assertEquals(0L, tracker.sample(120_000L, true, true, false, true, "dig", 0, 0.8, 64.0, 0.0, 1, 1, 2L, 35, 18, 5));
        assertEquals(0L, tracker.sample(139_000L, true, true, false, true, "dig", 0, 0.8, 64.0, 0.0, 1, 1, 2L, 35, 18, 5));
    }

    @Test
    void shortWaiterGapPreservesTimerLongGapResetsAndTaskKeyChangeResets() {
        ActionStallTracker tracker = new ActionStallTracker();

        // Start tracking task:a with waiter
        assertEquals(0L, tracker.sample(1_000L, true, true, false, false, "task:a", 0, 0.0, 64.0, 0.0, 0, 0, 1L, 0, 0, 0));
        // Short disconnect/LLM turn (25s < 60s): must NOT fire while disconnected, and must preserve baseline
        assertEquals(0L, tracker.sample(10_000L, false, true, false, false, "task:a", 0, 0.0, 64.0, 0.0, 0, 0, 1L, 0, 0, 0));
        assertEquals(0L, tracker.sample(25_000L, false, true, false, false, "task:a", 0, 0.0, 64.0, 0.0, 0, 0, 1L, 0, 0, 0));
        // Waiter returns -> immediately reports stall (26s)
        assertEquals(26L, tracker.sample(27_000L, true, true, false, false, "task:a", 0, 0.0, 64.0, 0.0, 0, 0, 1L, 0, 0, 0));

        // Task ID change resets baseline even if label/branch would have matched
        assertEquals(0L, tracker.sample(28_000L, true, true, false, false, "task:b", 0, 0.0, 64.0, 0.0, 0, 0, 1L, 0, 0, 0));
        assertEquals(0L, tracker.sample(47_000L, true, true, false, false, "task:b", 0, 0.0, 64.0, 0.0, 0, 0, 1L, 0, 0, 0));
        assertEquals(20L, tracker.sample(48_000L, true, true, false, false, "task:b", 0, 0.0, 64.0, 0.0, 0, 0, 1L, 0, 0, 0));

        // Long no-waiter gap (>= 60s) resets baseline
        assertEquals(0L, tracker.sample(50_000L, false, true, false, false, "task:b", 0, 0.0, 64.0, 0.0, 0, 0, 1L, 0, 0, 0));
        assertTrue(tracker.hasBaseline());
        assertEquals(0L, tracker.sample(111_000L, false, true, false, false, "task:b", 0, 0.0, 64.0, 0.0, 0, 0, 1L, 0, 0, 0));
        assertTrue(!tracker.hasBaseline());
        assertEquals(0L, tracker.sample(112_000L, true, true, false, false, "task:b", 0, 0.0, 64.0, 0.0, 0, 0, 1L, 0, 0, 0));
    }

    @Test
    void customTimeoutOpenContainerAndIdleOrSleepResets() {
        ActionStallTracker tracker = new ActionStallTracker();

        // Custom timeout overrides default
        assertEquals(0L, tracker.sample(0L, true, true, false, false, "task:slow", 40, 0.0, 64.0, 0.0, 0, 0, 1L, 0, 0, 0));
        assertEquals(0L, tracker.sample(39_000L, true, true, false, false, "task:slow", 40, 0.0, 64.0, 0.0, 0, 0, 1L, 0, 0, 0));
        assertEquals(40L, tracker.sample(40_000L, true, true, false, false, "task:slow", 40, 0.0, 64.0, 0.0, 0, 0, 1L, 0, 0, 0));

        // Open container uses 35s threshold
        assertEquals(0L, tracker.sample(50_000L, true, true, false, true, "smelt", 0, 0.0, 64.0, 0.0, 0, 0, 1L, 0, 0, 0));
        assertEquals(0L, tracker.sample(75_000L, true, true, false, true, "smelt", 0, 0.0, 64.0, 0.0, 0, 0, 1L, 0, 0, 0));
        assertEquals(35L, tracker.sample(85_000L, true, true, false, true, "smelt", 0, 0.0, 64.0, 0.0, 0, 0, 1L, 0, 0, 0));

        // Sleeping resets
        assertEquals(0L, tracker.sample(86_000L, true, true, true, false, "sleep", 0, 0.0, 64.0, 0.0, 0, 0, 1L, 0, 0, 0));
        assertEquals(0L, tracker.sample(90_000L, true, true, false, false, "work", 0, 0.0, 64.0, 0.0, 0, 0, 1L, 0, 0, 0));
        assertEquals(0L, tracker.sample(105_000L, true, true, false, false, "work", 0, 0.0, 64.0, 0.0, 0, 0, 1L, 0, 0, 0));

        // Becoming idle resets
        assertEquals(0L, tracker.sample(106_000L, true, false, false, false, "kernel/idle", 0, 0.0, 64.0, 0.0, 0, 0, 1L, 0, 0, 0));
        assertEquals(0L, tracker.sample(110_000L, true, true, false, false, "work", 0, 0.0, 64.0, 0.0, 0, 0, 1L, 0, 0, 0));
        assertEquals(20L, tracker.sample(130_000L, true, true, false, false, "work", 0, 0.0, 64.0, 0.0, 0, 0, 1L, 0, 0, 0));
    }
}
