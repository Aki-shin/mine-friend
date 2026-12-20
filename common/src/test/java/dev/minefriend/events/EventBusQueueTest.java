package dev.minefriend.events;

import com.google.gson.JsonObject;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class EventBusQueueTest {

    @Test
    void multiCursorWaitIsNonDestructiveAndIsolated() throws Exception {
        EventBusQueue bus = new EventBusQueue();
        JsonObject payload = new JsonObject();
        payload.addProperty("sender", "Nova");
        bus.publish("chat_message", "Nova: hello", payload);

        List<GameEvent> sensory = bus.waitForEventsBatch("sensory", 500, Set.of());
        List<GameEvent> brain = bus.waitForEventsBatch("brain", 500, Set.of());

        assertEquals(1, sensory.size());
        assertEquals(1, brain.size());
        assertEquals("chat_message", sensory.get(0).getType());
        assertEquals("chat_message", brain.get(0).getType());

        List<GameEvent> sensoryAgain = bus.waitForEventsBatch("sensory", 20, Set.of());
        assertTrue(sensoryAgain.isEmpty());
    }

    @Test
    void allowedTypesFilterDoesNotSkipOtherTypes() throws Exception {
        EventBusQueue bus = new EventBusQueue();
        bus.publish("peer_speech", "Nova said hi", new JsonObject());
        bus.publish("chat_message", "Alice: test", new JsonObject());

        List<GameEvent> onlyChat = bus.waitForEventsBatch("chat_only", 100, Set.of("chat_message"));
        assertEquals(1, onlyChat.size());
        assertEquals("chat_message", onlyChat.get(0).getType());

        List<GameEvent> allForOtherCursor = bus.waitForEventsBatch("all_cursor", 100, Set.of());
        assertEquals(2, allForOtherCursor.size());
    }

    @Test
    void activityLogIsIsolatedPerCursorAndBounded() {
        EventBusQueue bus = new EventBusQueue();
        bus.logActivity("Chopped oak");
        bus.logActivity("Chopped oak");

        List<String> c1 = bus.drainActivityLogForCursor("c1");
        List<String> c2 = bus.drainActivityLogForCursor("c2");
        assertEquals(1, c1.size());
        assertTrue(c1.get(0).contains("(x2)"));
        assertEquals(1, c2.size());
        assertTrue(bus.drainActivityLogForCursor("c1").isEmpty());

        for (int i = 0; i < 80; i++) {
            bus.drainActivityLogForCursor("cursor_" + i);
        }
        assertEquals(2, bus.getRepeatedActivitySnapshot().count());
    }

    @Test
    void concurrentPublishMaintainsMonotonicSeqAndBoundsAudioMemory() throws Exception {
        EventBusQueue bus = new EventBusQueue();
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch start = new CountDownLatch(1);
        try {
            Future<?> t1 = pool.submit(() -> {
                start.await();
                for (int i = 0; i < 14; i++) {
                    JsonObject d = new JsonObject();
                    d.addProperty("wav_path", "clip_" + i + ".wav");
                    bus.publishAudio("voice_utterance", "voice " + i, d, "AAAA", "audio/wav");
                }
                return null;
            });
            Future<?> t2 = pool.submit(() -> {
                start.await();
                for (int i = 0; i < 10; i++) {
                    bus.publish("chat_message", "chat " + i, new JsonObject());
                }
                return null;
            });
            start.countDown();
            t1.get();
            t2.get();
        } finally {
            pool.shutdownNow();
        }

        List<GameEvent> all = bus.waitForEventsBatch("audit_all", 50, Set.of());
        assertEquals(24, all.size());
        long prevId = 0L;
        int inlineAudioCount = 0;
        for (GameEvent ev : all) {
            assertTrue(ev.getId() > prevId, "Event seq must be strictly monotonic under concurrency");
            prevId = ev.getId();
            if (ev.hasAudio()) inlineAudioCount++;
        }
        assertTrue(inlineAudioCount <= 8, "Inline audio payloads must stay bounded, got " + inlineAudioCount);
        assertFalse(all.get(0).hasAudio(), "Oldest audio payload should have inline base64 stripped while preserving metadata");
        assertTrue(all.get(0).getData().has("wav_path") || "chat_message".equals(all.get(0).getType()));
    }

    @Test
    void passiveActivityLogsWithoutResettingRepeatedActivityOrMeaningfulTimer() {
        EventBusQueue bus = new EventBusQueue();
        bus.logActivity("Mined iron_ore");
        assertEquals(1, bus.getRepeatedActivitySnapshot().count());

        bus.logPassiveActivity("[vision] blocks: coal_ore");
        bus.logPassiveActivity("[vision] blocks: coal_ore");

        assertEquals(1, bus.getRepeatedActivitySnapshot().count());
        assertEquals("Mined iron_ore", bus.getRepeatedActivitySnapshot().text());

        List<String> drained = bus.drainActivityLogForCursor("v_cursor");
        assertEquals(2, drained.size());
        assertTrue(drained.get(0).contains("Mined iron_ore"));
        assertTrue(drained.get(1).contains("[vision] blocks: coal_ore (x2)"));
    }

    @Test
    void filteredPollThenUnfilteredDoesNotDuplicateOrLoseSkippedEvents() throws Exception {
        EventBusQueue bus = new EventBusQueue();
        bus.publish("state_note", "skip1", new JsonObject());
        bus.publish("chat_message", "chat1", new JsonObject());
        bus.publish("state_note", "skip2", new JsonObject());

        List<GameEvent> chats = bus.waitForEventsBatch("mixed_cursor", 50, Set.of("chat_message"));
        assertEquals(1, chats.size());
        assertEquals("chat1", chats.get(0).getSummary());

        List<GameEvent> remaining = bus.waitForEventsBatch("mixed_cursor", 50, Set.of());
        assertEquals(2, remaining.size());
        assertEquals("skip1", remaining.get(0).getSummary());
        assertEquals("skip2", remaining.get(1).getSummary());

        assertTrue(bus.waitForEventsBatch("mixed_cursor", 20, Set.of()).isEmpty());
    }

    @Test
    void priorityEvictionPreservesCriticalEventsUnderNoiseBurst() throws Exception {
        EventBusQueue bus = new EventBusQueue();
        bus.publish("companion_died", "died", new JsonObject());
        bus.publish("auto_respawned", "respawned", new JsonObject());
        bus.publish("queue_dropped", "dropped", new JsonObject());
        bus.publish("task_stalled", "stalled", new JsonObject());
        bus.publish("world_left", "left", new JsonObject());
        bus.publish("chat_message", "player chat", new JsonObject());
        bus.publish("voice_utterance", "voice", new JsonObject());
        bus.publish("self_goal_ready", "goal ready", new JsonObject());

        for (int i = 0; i < 320; i++) {
            bus.publish("telemetry_noise", "noise_" + i, new JsonObject());
        }

        List<GameEvent> survived = bus.waitForEventsBatch("critical_check", 50, Set.of());
        List<String> types = survived.stream().map(GameEvent::getType).toList();
        assertTrue(types.contains("companion_died"));
        assertTrue(types.contains("auto_respawned"));
        assertTrue(types.contains("queue_dropped"));
        assertTrue(types.contains("task_stalled"));
        assertTrue(types.contains("world_left"));
        assertTrue(types.contains("chat_message"));
        assertTrue(types.contains("voice_utterance"));
        assertTrue(types.contains("self_goal_ready"));
    }

    @Test
    void zombieWaiterOnSameCursorIsSupersededWithoutStealingEvents() throws Exception {
        EventBusQueue bus = new EventBusQueue();
        ExecutorService pool = Executors.newSingleThreadExecutor();
        CountDownLatch zombieEntered = new CountDownLatch(1);
        CountDownLatch liveEntered = new CountDownLatch(1);
        CompletableFuture<EventBusQueue.WaitBatchResult> zombieFuture = new CompletableFuture<>();
        Thread zombieThread = new Thread(() -> {
            zombieEntered.countDown();
            try {
                zombieFuture.complete(bus.waitForEventsBatchDetailed("same_cursor", 5000, Set.of()));
            } catch (Throwable t) {
                zombieFuture.completeExceptionally(t);
            }
        }, "zombie-waiter-test");
        zombieThread.setDaemon(true);
        try {
            zombieThread.start();
            assertTrue(zombieEntered.await(2, java.util.concurrent.TimeUnit.SECONDS));
            long parkDeadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(2);
            while (System.nanoTime() < parkDeadline) {
                Thread.State st = zombieThread.getState();
                if (st == Thread.State.WAITING || st == Thread.State.TIMED_WAITING) {
                    break;
                }
                Thread.yield();
            }
            Thread.State parkedState = zombieThread.getState();
            assertTrue(parkedState == Thread.State.WAITING || parkedState == Thread.State.TIMED_WAITING,
                    "Zombie waiter must be parked before launching replacement waiter, state=" + parkedState);

            Future<EventBusQueue.WaitBatchResult> liveFuture = pool.submit(() -> {
                liveEntered.countDown();
                return bus.waitForEventsBatchDetailed("same_cursor", 5000, Set.of());
            });
            assertTrue(liveEntered.await(2, java.util.concurrent.TimeUnit.SECONDS));

            EventBusQueue.WaitBatchResult zombieRes = zombieFuture.get(3, java.util.concurrent.TimeUnit.SECONDS);
            assertTrue(zombieRes.superseded(), "Older waiter on same cursor must be marked superseded");
            assertTrue(zombieRes.events().isEmpty(), "Superseded waiter must not steal or return events");

            bus.publish("chat_message", "Alice: alive", new JsonObject());
            EventBusQueue.WaitBatchResult liveRes = liveFuture.get(3, java.util.concurrent.TimeUnit.SECONDS);
            assertFalse(liveRes.superseded());
            assertEquals(1, liveRes.events().size());
            assertEquals("Alice: alive", liveRes.events().get(0).getSummary());
        } finally {
            zombieThread.interrupt();
            zombieThread.join(1000);
            pool.shutdownNow();
        }
    }

    @Test
    void hasActiveWaiterReflectsBlockingWaiters() throws Exception {
        EventBusQueue bus = new EventBusQueue();
        assertFalse(bus.hasActiveWaiter());

        CountDownLatch entered = new CountDownLatch(1);
        CompletableFuture<List<GameEvent>> fut = new CompletableFuture<>();
        Thread waiter = new Thread(() -> {
            entered.countDown();
            try {
                fut.complete(bus.waitForEventsBatch("waiter_probe", 2000, Set.of()));
            } catch (Throwable t) {
                fut.completeExceptionally(t);
            }
        }, "waiter-probe-test");
        waiter.setDaemon(true);
        waiter.start();
        try {
            assertTrue(entered.await(2, java.util.concurrent.TimeUnit.SECONDS));
            long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(2);
            while (System.nanoTime() < deadline && !bus.hasActiveWaiter()) {
                Thread.yield();
            }
            assertTrue(bus.hasActiveWaiter(), "Expected hasActiveWaiter() == true while waiter thread blocks");

            bus.publish("chat_message", "hi", new JsonObject());
            List<GameEvent> evs = fut.get(2, java.util.concurrent.TimeUnit.SECONDS);
            assertEquals(1, evs.size());
            waiter.join(1000);
            assertFalse(bus.hasActiveWaiter(), "Expected hasActiveWaiter() == false after waiter exits");
        } finally {
            waiter.interrupt();
            waiter.join(500);
        }
    }

    @Test
    void excludedCursorEventsDoNotWakeOriginatingCursorButDeliverToPeers() throws Exception {
        EventBusQueue bus = new EventBusQueue();
        JsonObject vt = new JsonObject();
        vt.addProperty("transcript", "Привет Нова");
        vt.addProperty("source", "sensory");
        vt.addProperty("exclude_cursor", "sensory");
        bus.publish("voice_transcript", "Привет Нова", vt);

        assertTrue(bus.waitForEventsBatch("sensory", 30, Set.of()).isEmpty());
        assertTrue(bus.waitForEventsBatch("sensory", 30, Set.of("voice_transcript")).isEmpty());

        List<GameEvent> brainEvents = bus.waitForEventsBatch("brain", 50, Set.of());
        assertEquals(1, brainEvents.size());
        assertEquals("voice_transcript", brainEvents.get(0).getType());
        assertEquals("Привет Нова", brainEvents.get(0).getSummary());

        bus.publish("chat_message", "triminum: тест", new JsonObject());
        List<GameEvent> sensoryAfter = bus.waitForEventsBatch("sensory", 50, Set.of());
        assertEquals(1, sensoryAfter.size());
        assertEquals("chat_message", sensoryAfter.get(0).getType());
        assertTrue(bus.waitForEventsBatch("sensory", 20, Set.of()).isEmpty());
    }

    @Test
    void criticalEventsSurviveTtlAndBatchPaginatesWithDroppedDelta() throws Exception {
        EventBusQueue bus = new EventBusQueue();
        bus.publish("companion_died", "Nova died", new JsonObject());
        bus.publish("state_note", "transient note", new JsonObject());

        // Initialize cursor baseline
        assertTrue(bus.waitForEventsBatchDetailed("long_sleep", 5, Set.of("chat_message")).events().isEmpty());

        // Advance time well past 360s TTL (sized above 300s max wait_for_event timeout)
        bus.purgeStaleForTest(System.currentTimeMillis() + 370_000L);

        EventBusQueue.WaitBatchResult afterTtl = bus.waitForEventsBatchDetailed("long_sleep", 20, Set.of());
        assertEquals(1, afterTtl.events().size(), "Critical companion_died must survive 360s TTL");
        assertEquals("companion_died", afterTtl.events().get(0).getType());
        assertEquals(1, afterTtl.droppedSinceLastWait(), "Non-critical stale note should increment dropped count");

        // Publish 30 events (> MAX_BATCH_EVENTS=24) and verify paginated delivery without loss
        for (int i = 0; i < 30; i++) {
            bus.publish("state_note", "note_" + i, new JsonObject());
        }
        EventBusQueue.WaitBatchResult page1 = bus.waitForEventsBatchDetailed("long_sleep", 20, Set.of());
        assertEquals(EventBusQueue.MAX_BATCH_EVENTS, page1.events().size());
        assertTrue(page1.morePending());
        assertEquals("note_0", page1.events().get(0).getSummary());

        EventBusQueue.WaitBatchResult page2 = bus.waitForEventsBatchDetailed("long_sleep", 20, Set.of());
        assertEquals(30 - EventBusQueue.MAX_BATCH_EVENTS, page2.events().size());
        assertFalse(page2.morePending());
        assertEquals("note_" + EventBusQueue.MAX_BATCH_EVENTS, page2.events().get(0).getSummary());
        assertEquals("note_29", page2.events().get(page2.events().size() - 1).getSummary());
    }

    @Test
    void internalSignalRoutesStrictlyByTargetCursorAndAllowsDefaultAndAll() throws Exception {
        EventBusQueue bus = new EventBusQueue();

        JsonObject toSensory = new JsonObject();
        toSensory.addProperty("target", "sensory");
        toSensory.addProperty("kind", "brain_update");
        bus.publish("internal_signal", "[sensory/brain_update] hi sensory", toSensory);

        JsonObject toBrain = new JsonObject();
        toBrain.addProperty("target", "brain");
        toBrain.addProperty("kind", "task_request");
        bus.publish("internal_signal", "[brain/task_request] hi brain", toBrain);

        JsonObject toCoder = new JsonObject();
        toCoder.addProperty("target", "coder");
        toCoder.addProperty("kind", "code_request");
        bus.publish("internal_signal", "[coder/code_request] hi coder", toCoder);

        JsonObject toAll = new JsonObject();
        toAll.addProperty("target", "all");
        toAll.addProperty("kind", "notice");
        bus.publish("internal_signal", "[all/notice] hi all", toAll);

        List<GameEvent> sensory = bus.waitForEventsBatch("sensory", 50, Set.of("internal_signal"));
        assertEquals(2, sensory.size());
        assertEquals("[sensory/brain_update] hi sensory", sensory.get(0).getSummary());
        assertEquals("[all/notice] hi all", sensory.get(1).getSummary());

        List<GameEvent> brain = bus.waitForEventsBatch("brain", 50, Set.of("internal_signal"));
        assertEquals(2, brain.size());
        assertEquals("[brain/task_request] hi brain", brain.get(0).getSummary());
        assertEquals("[all/notice] hi all", brain.get(1).getSummary());

        List<GameEvent> coder = bus.waitForEventsBatch("coder", 50, Set.of("internal_signal"));
        assertEquals(2, coder.size());
        assertEquals("[coder/code_request] hi coder", coder.get(0).getSummary());
        assertEquals("[all/notice] hi all", coder.get(1).getSummary());

        List<GameEvent> singleLoop = bus.waitForEventsBatch("default", 50, Set.of("internal_signal"));
        assertEquals(4, singleLoop.size());
    }

    @Test
    void criticalEventsExpireAfterCriticalTtlAndNewCriticalTypesAreProtected() throws Exception {
        EventBusQueue bus = new EventBusQueue();
        bus.publish("task_failed", "tf", new JsonObject());
        bus.publish("auto_respawn_halted", "arh", new JsonObject());
        bus.publish("script_error", "se", new JsonObject());
        bus.publish("brain_paused", "bp", new JsonObject());
        bus.publish("brain_resumed", "br", new JsonObject());
        for (int i = 0; i < 300; i++) {
            bus.publish("telemetry_noise", "n" + i, new JsonObject());
        }
        List<GameEvent> survived = bus.waitForEventsBatch("crit_new", 50, Set.of());
        List<String> types = survived.stream().map(GameEvent::getType).toList();
        assertTrue(types.contains("task_failed"));
        assertTrue(types.contains("auto_respawn_halted"));
        assertTrue(types.contains("script_error"));
        assertTrue(types.contains("brain_paused"));
        assertTrue(types.contains("brain_resumed"));

        // After 10+ minutes critical events expire instead of pinning the 256-slot buffer forever
        bus.purgeStaleForTest(System.currentTimeMillis() + 601_000L);
        assertTrue(bus.waitForEventsBatch("after_crit_ttl", 20, Set.of()).isEmpty());
    }

    @Test
    void publishBatchAndExcludeCursorWorkAtomically() throws Exception {
        EventBusQueue bus = new EventBusQueue();
        JsonObject d1 = new JsonObject();
        d1.addProperty("target", "all");
        d1.addProperty("exclude_cursor", "sensory");
        JsonObject d2 = new JsonObject();
        d2.addProperty("k", "v");

        List<GameEvent> batch = bus.publishBatch(List.of(
                new EventBusQueue.PendingEventSpec("internal_signal", "broadcast", d1),
                new EventBusQueue.PendingEventSpec("custom_ev", "second", d2)
        ));
        assertEquals(2, batch.size());

        List<GameEvent> sensory = bus.waitForEventsBatch("sensory", 50, Set.of());
        assertEquals(1, sensory.size());
        assertEquals("custom_ev", sensory.get(0).getType());

        List<GameEvent> brain = bus.waitForEventsBatch("brain", 50, Set.of());
        assertEquals(2, brain.size());
    }

    @Test
    void filteredCursorIgnoresUnsubscribedDropsAndReportsFilteredOutTypesOnce() throws Exception {
        EventBusQueue bus = new EventBusQueue();
        assertFalse(bus.hadActiveWaiterWithin(1000L));

        // Publish unsubscribed event types while cursor subscribes only to "chat_message"
        bus.publish("peripheral_sight", "saw cow", new JsonObject());
        bus.publish("peripheral_sight", "saw sheep", new JsonObject());
        JsonObject excluded = new JsonObject();
        excluded.addProperty("exclude_cursor", "brain");
        bus.publish("internal_signal", "self echo", excluded);

        EventBusQueue.WaitBatchResult t1 = bus.waitForEventsBatchDetailed("brain", 10, Set.of("chat_message"));
        assertTrue(t1.events().isEmpty());
        assertEquals(2, t1.filteredOutTypes().get("peripheral_sight"));
        assertFalse(t1.filteredOutTypes().containsKey("internal_signal"), "exclude_cursor events must not appear in filtered_out_types");
        assertTrue(bus.hadActiveWaiterWithin(5000L));

        // Second timeout with no new events must NOT re-report already-reported filtered types
        EventBusQueue.WaitBatchResult t2 = bus.waitForEventsBatchDetailed("brain", 10, Set.of("chat_message"));
        assertTrue(t2.filteredOutTypes().isEmpty());

        // Expiring unsubscribed peripheral_sight must NOT inflate droppedSinceLastWait for filtered "brain"
        bus.purgeStaleForTest(System.currentTimeMillis() + 370_000L);
        EventBusQueue.WaitBatchResult afterExpire = bus.waitForEventsBatchDetailed("brain", 10, Set.of("chat_message"));
        assertEquals(0, afterExpire.droppedSinceLastWait());

        // Expiring subscribed chat_message MUST increment droppedSinceLastWait
        bus.publish("chat_message", "missed msg", new JsonObject());
        bus.purgeStaleForTest(System.currentTimeMillis() + 700_000L);
        EventBusQueue.WaitBatchResult afterSubExpire = bus.waitForEventsBatchDetailed("brain", 10, Set.of("chat_message"));
        assertEquals(1, afterSubExpire.droppedSinceLastWait());
    }
}
