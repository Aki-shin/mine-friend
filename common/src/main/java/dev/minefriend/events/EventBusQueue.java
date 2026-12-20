package dev.minefriend.events;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import java.time.Instant;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

public final class EventBusQueue {
    private static final int MAX_PENDING_EVENTS = 256;
    public static final int MAX_BATCH_EVENTS = 24;
    private static final int MAX_AUDIO_EVENTS_IN_MEMORY = 8;
    private static final int MAX_ACTIVITY_LOG = 80;
    private static final int MAX_CURSORS = 64;
    private static final long STALE_EVENT_TTL_MS = 360_000L;
    private static final long CRITICAL_STALE_EVENT_TTL_MS = 600_000L;
    private static final DateTimeFormatter TIME_FMT = DateTimeFormatter.ofPattern("HH:mm:ss");
    private static final Set<String> CRITICAL_EVENT_TYPES = Set.of(
            "companion_died", "world_left", "chat_message", "voice_utterance", "self_goal_ready",
            "auto_respawned", "auto_respawn_halted", "queue_dropped", "task_failed", "task_stalled",
            "action_stalled", "script_error", "brain_paused", "brain_resumed", "internal_signal",
            "queue_completed", "core_file_diverged"
    );

    public record PendingEventSpec(String type, String summary, JsonObject data) {}

    private static final class CursorState {
        long defaultFloorSeq = 0L;
        final Map<String, Long> lastSeqByType = new LinkedHashMap<>();
        final Map<String, Integer> unseenDroppedByType = new LinkedHashMap<>();
        long lastReportedFilteredSeq = 0L;

        CursorState() {
        }
    }

    private record BatchReadResult(List<GameEvent> events, boolean morePending, long lastScannedId) {}

    private final AtomicLong seq = new AtomicLong(0);
    private final AtomicLong activitySeq = new AtomicLong(0);
    private final java.util.concurrent.atomic.AtomicInteger activeWaiterCount = new java.util.concurrent.atomic.AtomicInteger(0);
    private volatile long lastWaiterSeenMs = 0L;
    private final ReentrantLock lock = new ReentrantLock();
    private final Condition eventArrived = lock.newCondition();
    private final Deque<TimestampedEvent> pendingEvents = new ArrayDeque<>();
    private final Deque<ActivityEntry> recentActivityLog = new ArrayDeque<>();
    private final Map<String, Long> cursorActivitySeq = newCursorMap();
    private final Map<String, CursorState> cursorStates = newCursorMap();
    private final Map<String, Long> activeWaiterGenByCursor = new HashMap<>();
    private long waiterGenSeq = 0L;

    private static <V> Map<String, V> newCursorMap() {
        return new LinkedHashMap<>(16, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, V> eldest) {
                return size() > MAX_CURSORS;
            }
        };
    }

    private String consecutiveActivityText = "";
    private int consecutiveActivityCount = 0;
    private long consecutiveActivityUpdatedMs = 0L;
    private volatile long lastMeaningfulActivityMs = System.currentTimeMillis();
    private long droppedEventCount = 0L;

    public record RepeatedActivitySnapshot(String text, int count, long ageMs) {}
    public record WaitBatchResult(
            List<GameEvent> events,
            boolean superseded,
            boolean morePending,
            int droppedSinceLastWait,
            Map<String, Integer> filteredOutTypes
    ) {
        public WaitBatchResult(List<GameEvent> events, boolean superseded) {
            this(events, superseded, false, 0, Map.of());
        }

        public WaitBatchResult(List<GameEvent> events, boolean superseded, boolean morePending, int droppedSinceLastWait) {
            this(events, superseded, morePending, droppedSinceLastWait, Map.of());
        }
    }

    private static final class TimestampedEvent {
        GameEvent event;
        final long createdAtMs;

        TimestampedEvent(GameEvent event, long createdAtMs) {
            this.event = event;
            this.createdAtMs = createdAtMs;
        }
    }

    private static final class ActivityEntry {
        final String rawText;
        String timeStr;
        int count;
        long seqId;

        ActivityEntry(String rawText, String timeStr, long seqId) {
            this.rawText = rawText;
            this.timeStr = timeStr;
            this.count = 1;
            this.seqId = seqId;
        }

        String format() {
            return count > 1
                    ? "[" + timeStr + "] " + rawText + " (x" + count + ")"
                    : "[" + timeStr + "] " + rawText;
        }
    }

    public GameEvent publish(String type, String summary, JsonObject data) {
        return publishAudio(type, summary, data, null, null);
    }

    public GameEvent publishAudio(String type, String summary, JsonObject data, String audioBase64, String audioMimeType) {
        long now = System.currentTimeMillis();
        if (isMeaningfulActivityEventType(type)) {
            this.lastMeaningfulActivityMs = now;
        }
        GameEvent event;
        lock.lock();
        try {
            purgeStaleLocked(now);
            event = new GameEvent(seq.incrementAndGet(), type, summary, data, audioBase64, audioMimeType);
            if (event.hasAudio()) {
                enforceAudioRamBoundLocked();
            }
            while (pendingEvents.size() >= MAX_PENDING_EVENTS) {
                evictOneLocked(now);
            }
            pendingEvents.addLast(new TimestampedEvent(event, now));
            eventArrived.signalAll();
        } finally {
            lock.unlock();
        }
        return event;
    }

    public List<GameEvent> publishBatch(List<PendingEventSpec> specs) {
        if (specs == null || specs.isEmpty()) {
            return List.of();
        }
        long now = System.currentTimeMillis();
        for (PendingEventSpec spec : specs) {
            if (spec != null && isMeaningfulActivityEventType(spec.type())) {
                this.lastMeaningfulActivityMs = now;
                break;
            }
        }
        List<GameEvent> published = new ArrayList<>(specs.size());
        lock.lock();
        try {
            purgeStaleLocked(now);
            for (PendingEventSpec spec : specs) {
                if (spec == null) continue;
                while (pendingEvents.size() >= MAX_PENDING_EVENTS) {
                    evictOneLocked(now);
                }
                GameEvent event = new GameEvent(seq.incrementAndGet(), spec.type(), spec.summary(), spec.data(), null, null);
                pendingEvents.addLast(new TimestampedEvent(event, now));
                published.add(event);
            }
            if (!published.isEmpty()) {
                eventArrived.signalAll();
            }
        } finally {
            lock.unlock();
        }
        return published;
    }

    private static boolean isMeaningfulActivityEventType(String type) {
        return "voice_utterance".equals(type)
                || "chat_message".equals(type)
                || "world_joined".equals(type)
                || "peer_speech".equals(type)
                || "peer_message".equals(type);
    }

    private void evictOneLocked(long nowMs) {
        if (pendingEvents.isEmpty()) return;
        TimestampedEvent victim = null;
        for (TimestampedEvent te : pendingEvents) {
            if (!CRITICAL_EVENT_TYPES.contains(te.event.getType())) {
                victim = te;
                break;
            }
        }
        if (victim == null) {
            for (TimestampedEvent te : pendingEvents) {
                if (nowMs - te.createdAtMs > STALE_EVENT_TTL_MS) {
                    victim = te;
                    break;
                }
            }
        }
        TimestampedEvent removed = null;
        if (victim != null) {
            pendingEvents.remove(victim);
            removed = victim;
        } else {
            removed = pendingEvents.pollFirst();
        }
        if (removed != null) {
            recordPerCursorDropLocked(removed);
            droppedEventCount++;
        }
    }

    private void enforceAudioRamBoundLocked() {
        int audioCount = 0;
        for (TimestampedEvent te : pendingEvents) {
            if (te.event.hasAudio()) audioCount++;
        }
        if (audioCount < MAX_AUDIO_EVENTS_IN_MEMORY) return;
        for (TimestampedEvent te : pendingEvents) {
            if (te.event.hasAudio()) {
                te.event = te.event.withoutInlineAudio();
                audioCount--;
                if (audioCount < MAX_AUDIO_EVENTS_IN_MEMORY) break;
            }
        }
    }

    public void clearAllEvents() {
        lock.lock();
        try {
            pendingEvents.clear();
            consecutiveActivityText = "";
            consecutiveActivityCount = 0;
            consecutiveActivityUpdatedMs = 0L;
        } finally {
            lock.unlock();
        }
    }

    public void clearRepeatedActivity() {
        lock.lock();
        try {
            consecutiveActivityText = "";
            consecutiveActivityCount = 0;
            consecutiveActivityUpdatedMs = 0L;
        } finally {
            lock.unlock();
        }
    }

    public RepeatedActivitySnapshot getRepeatedActivitySnapshot() {
        long now = System.currentTimeMillis();
        lock.lock();
        try {
            if (consecutiveActivityCount <= 0 || consecutiveActivityText.isEmpty()) {
                return new RepeatedActivitySnapshot("", 0, 0L);
            }
            long age = Math.max(0L, now - consecutiveActivityUpdatedMs);
            if (age > 45_000L) {
                return new RepeatedActivitySnapshot("", 0, age);
            }
            return new RepeatedActivitySnapshot(consecutiveActivityText, consecutiveActivityCount, age);
        } finally {
            lock.unlock();
        }
    }

    public long getLastActivityAgeMs() {
        return Math.max(0L, System.currentTimeMillis() - lastMeaningfulActivityMs);
    }

    public void markActivityNow() {
        this.lastMeaningfulActivityMs = System.currentTimeMillis();
    }

    public void logActivity(String entry) {
        if (entry == null || entry.isBlank()) return;
        String clean = entry.trim();
        String nowStr = LocalTime.now().format(TIME_FMT);
        long nowMs = System.currentTimeMillis();
        this.lastMeaningfulActivityMs = nowMs;
        lock.lock();
        try {
            if (clean.equals(consecutiveActivityText) && (nowMs - consecutiveActivityUpdatedMs) <= 45_000L) {
                consecutiveActivityCount++;
            } else {
                consecutiveActivityText = clean;
                consecutiveActivityCount = 1;
            }
            consecutiveActivityUpdatedMs = nowMs;
            appendActivityEntryLocked(clean, nowStr);
        } finally {
            lock.unlock();
        }
    }

    /**
     * Records a passive observation (such as 1Hz peripheral sight) in {@code recent_activity_log}
     * without resetting idle/boredom timers or breaking consecutive action loop detection.
     */
    public void logPassiveActivity(String entry) {
        if (entry == null || entry.isBlank()) return;
        String clean = entry.trim();
        String nowStr = LocalTime.now().format(TIME_FMT);
        lock.lock();
        try {
            appendActivityEntryLocked(clean, nowStr);
        } finally {
            lock.unlock();
        }
    }

    private void appendActivityEntryLocked(String clean, String nowStr) {
        ActivityEntry last = recentActivityLog.peekLast();
        if (last != null && last.rawText.equals(clean)) {
            last.count++;
            last.timeStr = nowStr;
            last.seqId = activitySeq.incrementAndGet();
            return;
        }
        while (recentActivityLog.size() >= MAX_ACTIVITY_LOG) {
            recentActivityLog.pollFirst();
        }
        recentActivityLog.addLast(new ActivityEntry(clean, nowStr, activitySeq.incrementAndGet()));
    }

    public List<String> drainActivityLogForCursor(String rawCursor) {
        String cursor = (rawCursor == null || rawCursor.isBlank()) ? "default" : rawCursor.trim();
        lock.lock();
        try {
            long lastSeen = cursorActivitySeq.getOrDefault(cursor, 0L);
            long maxSeen = lastSeen;
            List<String> out = new ArrayList<>();
            for (ActivityEntry e : recentActivityLog) {
                if (e.seqId > lastSeen) {
                    out.add(e.format());
                    if (e.seqId > maxSeen) {
                        maxSeen = e.seqId;
                    }
                }
            }
            cursorActivitySeq.put(cursor, maxSeen);
            return out;
        } finally {
            lock.unlock();
        }
    }

    public List<String> drainActivityLog() {
        return drainActivityLogForCursor("default");
    }

    public JsonArray peekActivityLogJson() {
        lock.lock();
        try {
            JsonArray arr = new JsonArray();
            for (ActivityEntry e : recentActivityLog) {
                arr.add(e.format());
            }
            return arr;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Waits until at least one fresh event arrives for {@code rawCursor}, then returns ALL matching
     * unseen events in a non-destructive batch so multiple independent cursors (e.g. 'sensory' and 'brain')
     * never steal events from each other.
     */
    public List<GameEvent> waitForEventsBatch(long timeoutMs, Set<String> allowedTypes) throws InterruptedException {
        return waitForEventsBatch("default", timeoutMs, allowedTypes);
    }

    public List<GameEvent> waitForEventsBatch(String rawCursor, long timeoutMs, Set<String> allowedTypes) throws InterruptedException {
        return waitForEventsBatchDetailed(rawCursor, timeoutMs, allowedTypes).events();
    }

    /**
     * Waits for unseen events on {@code rawCursor}; if a newer caller starts waiting on the same
     * cursor, any previous waiter is immediately superseded and exits without advancing cursor state.
     */
    public WaitBatchResult waitForEventsBatchDetailed(String rawCursor, long timeoutMs, Set<String> allowedTypes) throws InterruptedException {
        String cursor = (rawCursor == null || rawCursor.isBlank()) ? "default" : rawCursor.trim();
        Set<String> normalizedAllowed = (allowedTypes == null || allowedTypes.isEmpty())
                ? Set.of()
                : Set.copyOf(allowedTypes);
        boolean unfiltered = normalizedAllowed.isEmpty();
        long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(Math.max(0, timeoutMs));
        activeWaiterCount.incrementAndGet();
        this.lastWaiterSeenMs = System.currentTimeMillis();
        lock.lock();
        long myGen = -1L;
        try {
            myGen = ++waiterGenSeq;
            activeWaiterGenByCursor.put(cursor, myGen);
            CursorState cs = cursorStates.get(cursor);
            if (cs == null) {
                cs = new CursorState();
                cursorStates.put(cursor, cs);
            }
            eventArrived.signalAll();
            while (true) {
                if (!Long.valueOf(myGen).equals(activeWaiterGenByCursor.get(cursor))) {
                    return new WaitBatchResult(List.of(), true, false, 0, Map.of());
                }
                purgeStaleLocked(System.currentTimeMillis());
                BatchReadResult batchRes = readMatchingForCursorLocked(cursor, normalizedAllowed);
                if (!batchRes.events().isEmpty()) {
                    if (!unfiltered && !batchRes.morePending()) {
                        cs.lastReportedFilteredSeq = Math.max(cs.lastReportedFilteredSeq, batchRes.lastScannedId());
                    }
                    int dropped = consumeDroppedDeltaLocked(cursor, normalizedAllowed);
                    return new WaitBatchResult(batchRes.events(), false, batchRes.morePending(), dropped, Map.of());
                }
                long remaining = deadlineNanos - System.nanoTime();
                if (remaining <= 0L) {
                    Map<String, Integer> filteredOut = unfiltered
                            ? Map.of()
                            : collectFilteredOutTypesLocked(cursor, normalizedAllowed);
                    int dropped = consumeDroppedDeltaLocked(cursor, normalizedAllowed);
                    return new WaitBatchResult(List.of(), false, false, dropped, filteredOut);
                }
                eventArrived.awaitNanos(remaining);
            }
        } finally {
            if (myGen >= 0L) {
                activeWaiterGenByCursor.remove(cursor, myGen);
            }
            lock.unlock();
            this.lastWaiterSeenMs = System.currentTimeMillis();
            activeWaiterCount.decrementAndGet();
        }
    }

    public boolean hasActiveWaiter() {
        return activeWaiterCount.get() > 0;
    }

    public boolean hadActiveWaiterWithin(long windowMs) {
        if (activeWaiterCount.get() > 0) {
            return true;
        }
        long last = this.lastWaiterSeenMs;
        return last > 0L && (System.currentTimeMillis() - last) <= Math.max(0L, windowMs);
    }

    void purgeStaleForTest(long nowMs) {
        lock.lock();
        try {
            purgeStaleLocked(nowMs);
        } finally {
            lock.unlock();
        }
    }

    private void recordPerCursorDropLocked(TimestampedEvent te) {
        if (te == null || te.event == null || cursorStates.isEmpty()) return;
        long id = te.event.getId();
        String type = te.event.getType();
        for (Map.Entry<String, CursorState> entry : cursorStates.entrySet()) {
            CursorState cs = entry.getValue();
            if (cs == null) continue;
            if (isExcludedForCursor(te.event, entry.getKey())) continue;
            long floor = Math.max(cs.defaultFloorSeq, cs.lastSeqByType.getOrDefault(type, 0L));
            if (id > floor) {
                if (cs.unseenDroppedByType.size() >= 64 && !cs.unseenDroppedByType.containsKey(type)) {
                    String evictKey = null;
                    for (String k : cs.unseenDroppedByType.keySet()) {
                        if (!CRITICAL_EVENT_TYPES.contains(k)) {
                            evictKey = k;
                            break;
                        }
                    }
                    if (evictKey != null) {
                        cs.unseenDroppedByType.remove(evictKey);
                    } else if (!CRITICAL_EVENT_TYPES.contains(type)) {
                        continue;
                    }
                }
                cs.unseenDroppedByType.merge(type, 1, Integer::sum);
            }
        }
    }

    private int consumeDroppedDeltaLocked(String cursor, Set<String> allowedTypes) {
        CursorState state = cursorStates.get(cursor);
        if (state == null) {
            state = new CursorState();
            cursorStates.put(cursor, state);
            return 0;
        }
        if (state.unseenDroppedByType.isEmpty()) {
            return 0;
        }
        int delta = 0;
        if (allowedTypes == null || allowedTypes.isEmpty()) {
            for (int v : state.unseenDroppedByType.values()) {
                delta += v;
            }
            state.unseenDroppedByType.clear();
        } else {
            Iterator<Map.Entry<String, Integer>> it = state.unseenDroppedByType.entrySet().iterator();
            while (it.hasNext()) {
                Map.Entry<String, Integer> e = it.next();
                if (allowedTypes.contains(e.getKey())) {
                    delta += e.getValue();
                    it.remove();
                }
            }
        }
        return delta;
    }

    private Map<String, Integer> collectFilteredOutTypesLocked(String cursor, Set<String> allowedTypes) {
        if (pendingEvents.isEmpty() || allowedTypes == null || allowedTypes.isEmpty()) {
            return Map.of();
        }
        CursorState state = cursorStates.get(cursor);
        if (state == null) {
            state = new CursorState();
            cursorStates.put(cursor, state);
        }
        Map<String, Integer> counts = null;
        long maxScannedId = state.lastReportedFilteredSeq;
        for (TimestampedEvent te : pendingEvents) {
            long id = te.event.getId();
            if (id > maxScannedId) {
                maxScannedId = id;
            }
            String type = te.event.getType();
            if (allowedTypes.contains(type)) continue;
            long floor = Math.max(state.defaultFloorSeq, state.lastSeqByType.getOrDefault(type, 0L));
            long minId = Math.max(floor, state.lastReportedFilteredSeq);
            if (id <= minId) continue;
            if (isExcludedForCursor(te.event, cursor)) continue;
            if (counts == null) {
                counts = new LinkedHashMap<>();
            }
            counts.merge(type, 1, Integer::sum);
        }
        state.lastReportedFilteredSeq = Math.max(state.lastReportedFilteredSeq, maxScannedId);
        return counts != null ? counts : Map.of();
    }

    private void purgeStaleLocked(long nowMs) {
        Iterator<TimestampedEvent> it = pendingEvents.iterator();
        while (it.hasNext()) {
            TimestampedEvent te = it.next();
            long age = nowMs - te.createdAtMs;
            boolean critical = CRITICAL_EVENT_TYPES.contains(te.event.getType());
            long ttl = critical ? CRITICAL_STALE_EVENT_TTL_MS : STALE_EVENT_TTL_MS;
            if (age > ttl) {
                it.remove();
                recordPerCursorDropLocked(te);
                droppedEventCount++;
            }
        }
    }

    private BatchReadResult readMatchingForCursorLocked(String cursor, Set<String> allowedTypes) {
        if (pendingEvents.isEmpty()) {
            return new BatchReadResult(List.of(), false, 0L);
        }
        long oldestPendingId = pendingEvents.peekFirst().event.getId();
        long maxScannedId = pendingEvents.peekLast().event.getId();
        CursorState state = cursorStates.get(cursor);
        boolean unfiltered = allowedTypes == null || allowedTypes.isEmpty();

        List<GameEvent> matched = new ArrayList<>();
        boolean morePending = false;
        long lastScannedId = 0L;
        for (TimestampedEvent te : pendingEvents) {
            long id = te.event.getId();
            String type = te.event.getType();
            long floor = state == null
                    ? 0L
                    : Math.max(state.defaultFloorSeq, state.lastSeqByType.getOrDefault(type, 0L));
            if (id <= floor) {
                if (id > lastScannedId) lastScannedId = id;
                continue;
            }
            if (isExcludedForCursor(te.event, cursor)) {
                if (id > lastScannedId) lastScannedId = id;
                continue;
            }
            if (unfiltered || allowedTypes.contains(type)) {
                if (matched.size() >= MAX_BATCH_EVENTS) {
                    morePending = true;
                    break;
                }
                matched.add(te.event);
            }
            if (id > lastScannedId) lastScannedId = id;
        }
        if (!matched.isEmpty()) {
            if (state == null) {
                state = new CursorState();
                cursorStates.put(cursor, state);
            }
            if (unfiltered) {
                long advanceTo = morePending ? matched.get(matched.size() - 1).getId() : maxScannedId;
                state.defaultFloorSeq = Math.max(state.defaultFloorSeq, advanceTo);
                final long newFloor = state.defaultFloorSeq;
                state.lastSeqByType.values().removeIf(v -> v <= newFloor);
            } else {
                for (GameEvent ev : matched) {
                    state.lastSeqByType.merge(ev.getType(), ev.getId(), Math::max);
                }
            }
            state.lastSeqByType.values().removeIf(v -> v < oldestPendingId);
        }
        return new BatchReadResult(matched, morePending, morePending ? lastScannedId : maxScannedId);
    }

    private static boolean isExcludedForCursor(GameEvent event, String cursor) {
        if (event == null || cursor == null || cursor.isBlank()) {
            return false;
        }
        JsonObject data = event.getData();
        if (data == null) {
            return false;
        }
        if (data.has("exclude_cursor") && data.get("exclude_cursor").isJsonPrimitive()
                && data.get("exclude_cursor").getAsString().equalsIgnoreCase(cursor)) {
            return true;
        }
        if ("internal_signal".equals(event.getType())
                && data.has("target") && data.get("target").isJsonPrimitive()) {
            String target = data.get("target").getAsString().trim();
            if (!target.isEmpty()
                    && !"all".equalsIgnoreCase(target)
                    && !"default".equalsIgnoreCase(cursor)
                    && !target.equalsIgnoreCase(cursor)) {
                return true;
            }
        }
        return "voice_transcript".equals(event.getType())
                && data.has("source") && data.get("source").isJsonPrimitive()
                && data.get("source").getAsString().equalsIgnoreCase(cursor);
    }
}
