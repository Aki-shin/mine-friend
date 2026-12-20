package dev.minefriend.brain;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.minefriend.Constants;
import dev.minefriend.config.MineFriendConfig;
import dev.minefriend.events.EventBusQueue;
import dev.minefriend.memory.AgentStateService;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Thread-safe zero-stall 20Hz task queue extracted from {@link JsBrainEngine}.
 * Synchronizes strictly around deque and head-tracking state, running external
 * {@link EventBusQueue} and {@link AgentStateService} callbacks outside locks.
 */
final class JsTaskQueue {
    static final int MAX_TASK_QUEUE = 16;
    private static final int MAX_SOURCE_HISTORY = 16;
    private static final Gson COMPACT_GSON = new Gson();

    private record SourceHistoryEntry(String module, String label, String source, String outcome, double durationSec, long atMs) {}

    private final Map<String, Long> lastDirectHistoryAtMs = new java.util.HashMap<>();
    private final ArrayDeque<JsBrainEngine.QueuedTask> queue = new ArrayDeque<>(MAX_TASK_QUEUE);
    private final ArrayDeque<SourceHistoryEntry> sourceHistory = new ArrayDeque<>(MAX_SOURCE_HISTORY);
    private volatile boolean queueEmpty = true;
    private volatile String cachedSourceHistoryJson = "{\"active_source\":\"\",\"recent_self\":0,\"recent_friend\":0,\"recent_system\":0,\"recent\":[]}";
    private volatile String cachedIdleDirectSourceKey = "";
    private volatile String cachedIdleSourceHistoryJson = cachedSourceHistoryJson;
    private final AtomicLong taskSeq = new AtomicLong(0L);
    private volatile String trackedHeadTaskId = "";
    private volatile long trackedHeadStartedAtMs = 0L;
    private volatile long pausedAtMs = 0L;
    private volatile int trackedHeadStallTimeoutSec = 0;

    interface TaskOutcomeListener {
        void onComplete(String module, double durationSec);
        void onFail(String module, double durationSec, String reason);
    }

    private final MineFriendConfig config;
    private final EventBusQueue eventBus;
    private final Supplier<AgentStateService> agentStateSupplier;
    private final Function<String, String> moduleNormalizer;
    private final Runnable onQueueResetRecovery;
    private final TaskOutcomeListener outcomeListener;

    JsTaskQueue(
            MineFriendConfig config,
            EventBusQueue eventBus,
            Supplier<AgentStateService> agentStateSupplier,
            Function<String, String> moduleNormalizer,
            Runnable onQueueResetRecovery
    ) {
        this(config, eventBus, agentStateSupplier, moduleNormalizer, onQueueResetRecovery, null);
    }

    JsTaskQueue(
            MineFriendConfig config,
            EventBusQueue eventBus,
            Supplier<AgentStateService> agentStateSupplier,
            Function<String, String> moduleNormalizer,
            Runnable onQueueResetRecovery,
            TaskOutcomeListener outcomeListener
    ) {
        this.config = config;
        this.eventBus = eventBus;
        this.agentStateSupplier = agentStateSupplier;
        this.moduleNormalizer = moduleNormalizer;
        this.onQueueResetRecovery = onQueueResetRecovery;
        this.outcomeListener = outcomeListener;
    }

    record EnqueueOutcome(JsBrainEngine.QueuedTask task, JsBrainEngine.QueuedTask headAfter, boolean headChanged) {}
    record DroppedTaskSummary(String id, String module, String label) {}

    static String normalizeSource(String raw, String fallback) {
        String fb = ("friend".equals(fallback) || "system".equals(fallback) || "self".equals(fallback))
                ? fallback
                : "self";
        if (raw == null || raw.isBlank()) return fb;
        String clean = raw.trim().toLowerCase(Locale.ROOT);
        return switch (clean) {
            case "friend", "system", "self" -> clean;
            default -> fb;
        };
    }

    static String normalizePriority(String raw) {
        if (raw == null || raw.isBlank()) return "normal";
        return switch (raw.trim().toLowerCase(Locale.ROOT)) {
            case "critical", "urgent", "high" -> "high";
            case "low" -> "low";
            default -> "normal";
        };
    }

    static int priorityRank(String raw) {
        return switch (normalizePriority(raw)) {
            case "high" -> 2;
            case "low" -> 0;
            default -> 1;
        };
    }

    private JsBrainEngine.QueuedTask buildTaskFromJson(JsonObject obj, String defaultSource) {
        String rawMod = obj != null && obj.has("module") && obj.get("module").isJsonPrimitive()
                ? obj.get("module").getAsString()
                : "";
        String mod = moduleNormalizer.apply(rawMod);
        if (mod.isBlank()) {
            throw new IllegalArgumentException("Task module cannot be blank");
        }
        String id = (obj != null && obj.has("id") && obj.get("id").isJsonPrimitive() && !obj.get("id").getAsString().isBlank())
                ? obj.get("id").getAsString().trim()
                : ("task_" + taskSeq.incrementAndGet());
        JsonObject pObj = (obj != null && obj.has("params") && obj.get("params").isJsonObject())
                ? obj.getAsJsonObject("params")
                : new JsonObject();
        String label = (obj != null && obj.has("label") && obj.get("label").isJsonPrimitive() && !obj.get("label").getAsString().isBlank())
                ? obj.get("label").getAsString().trim()
                : mod;
        String priority = normalizePriority(
                (obj != null && obj.has("priority") && obj.get("priority").isJsonPrimitive())
                        ? obj.get("priority").getAsString()
                        : null
        );
        String rawSource = (obj != null && obj.has("source") && obj.get("source").isJsonPrimitive())
                ? obj.get("source").getAsString()
                : null;
        String source = normalizeSource(rawSource, defaultSource);
        boolean interruptible = obj == null || !obj.has("interruptible") || obj.get("interruptible").getAsBoolean();
        return new JsBrainEngine.QueuedTask(id, mod, COMPACT_GSON.toJson(pObj), label, priority, interruptible, System.currentTimeMillis(), source);
    }

    EnqueueOutcome enqueue(JsonObject taskObj, boolean front) {
        return enqueue(taskObj, front, "self");
    }

    EnqueueOutcome enqueue(JsonObject taskObj, boolean front, String defaultSource) {
        JsBrainEngine.QueuedTask task = buildTaskFromJson(taskObj, defaultSource);
        JsBrainEngine.QueuedTask headAfter;
        boolean headChanged;
        String evictedMsg = null;
        synchronized (queue) {
            JsBrainEngine.QueuedTask prevHead = queue.peekFirst();
            boolean respectUninterruptible = front && prevHead != null && !prevHead.interruptible();
            boolean effectiveFront = front && !respectUninterruptible;
            int incomingRank = priorityRank(task.priority());
            if (queue.size() >= MAX_TASK_QUEUE) {
                JsBrainEngine.QueuedTask tail = queue.peekLast();
                if (effectiveFront || respectUninterruptible) {
                    JsBrainEngine.QueuedTask evicted = queue.pollLast();
                    if (evicted != null) evictedMsg = "Evicted tail task '" + evicted.label() + "' for front insert";
                } else if (tail != null && queue.size() > 1 && incomingRank > priorityRank(tail.priority())) {
                    JsBrainEngine.QueuedTask evicted = queue.pollLast();
                    if (evicted != null) {
                        evictedMsg = "Evicted lower-priority task '" + evicted.label() + "' (" + evicted.priority() + ") for '" + task.label() + "' (" + task.priority() + ")";
                    }
                } else {
                    throw new IllegalStateException("Task queue is full (max " + MAX_TASK_QUEUE + " tasks)");
                }
            }
            if (queue.isEmpty()) {
                queue.addFirst(task);
            } else if (effectiveFront) {
                queue.addFirst(task);
            } else if (respectUninterruptible) {
                List<JsBrainEngine.QueuedTask> tmp = new ArrayList<>(queue);
                tmp.add(1, task);
                queue.clear();
                queue.addAll(tmp);
            } else {
                // Keep running head [0] intact; insert into [1..n] preserving FIFO within priority tier.
                List<JsBrainEngine.QueuedTask> tmp = new ArrayList<>(queue);
                int insertAt = tmp.size();
                for (int i = 1; i < tmp.size(); i++) {
                    if (priorityRank(tmp.get(i).priority()) < incomingRank) {
                        insertAt = i;
                        break;
                    }
                }
                tmp.add(insertAt, task);
                queue.clear();
                queue.addAll(tmp);
            }
            syncTrackedHeadLocked();
            headAfter = queue.peekFirst();
            headChanged = headAfter != null && (prevHead == null || !prevHead.id().equals(headAfter.id()));
            rebuildSourceHistoryCacheLocked();
        }
        if (evictedMsg != null) {
            eventBus.logActivity(evictedMsg);
        }
        onQueueResetRecovery.run();
        eventBus.clearRepeatedActivity();
        eventBus.markActivityNow();
        AgentStateService st = agentStateSupplier.get();
        if (headChanged && st != null) {
            st.syncQueueHeadIntention(headAfter.id(), headAfter.label(), headAfter.module(), headAfter.paramsJson());
        }
        return new EnqueueOutcome(task, headAfter, headChanged);
    }

    void recordDirectModuleHistory(String module, String source, String outcome, double durationSec, boolean isRepeat) {
        if (module == null || module.isBlank()) return;
        String cleanMod = moduleNormalizer.apply(module);
        if (cleanMod.isBlank()) return;
        String cleanSrc = normalizeSource(source, "self");
        String cleanOutcome = (outcome == null || outcome.isBlank()) ? "ok" : outcome.trim().toLowerCase(Locale.ROOT);
        long now = System.currentTimeMillis();
        synchronized (queue) {
            if (isRepeat) {
                String tKey = cleanMod + "|" + cleanSrc + "|" + cleanOutcome;
                Long prev = lastDirectHistoryAtMs.get(tKey);
                if (prev != null && (now - prev) < 30_000L) {
                    return;
                }
                if (lastDirectHistoryAtMs.size() > 64) {
                    lastDirectHistoryAtMs.clear();
                }
                lastDirectHistoryAtMs.put(tKey, now);
            }
            while (sourceHistory.size() >= MAX_SOURCE_HISTORY) {
                sourceHistory.pollFirst();
            }
            double roundedDur = Math.round(Math.max(0.0, durationSec) * 10.0) / 10.0;
            sourceHistory.addLast(new SourceHistoryEntry(cleanMod, cleanMod, cleanSrc, cleanOutcome, roundedDur, now));
            rebuildSourceHistoryCacheLocked();
        }
    }

    void replace(JsonArray tasksArr) {
        replaceAndReturnDropped(tasksArr);
    }

    List<DroppedTaskSummary> replaceAndReturnDropped(JsonArray tasksArr) {
        List<JsBrainEngine.QueuedTask> parsed = new ArrayList<>();
        if (tasksArr != null) {
            for (JsonElement el : tasksArr) {
                if (el != null && el.isJsonObject()) {
                    parsed.add(buildTaskFromJson(el.getAsJsonObject(), "self"));
                    if (parsed.size() >= MAX_TASK_QUEUE) break;
                }
            }
        }
        List<DroppedTaskSummary> dropped = new ArrayList<>();
        JsBrainEngine.QueuedTask headAfter;
        synchronized (queue) {
            double headDur = Math.max(0.0, getTrackedHeadAgeSecOrZero());
            JsBrainEngine.QueuedTask oldHead = queue.peekFirst();
            if (oldHead != null) {
                recordSourceHistoryLocked(oldHead, "preempted", headDur);
            }
            collectDroppedLocked(dropped);
            queue.clear();
            queue.addAll(parsed);
            syncTrackedHeadLocked();
            headAfter = queue.peekFirst();
            rebuildSourceHistoryCacheLocked();
        }
        onQueueResetRecovery.run();
        eventBus.clearRepeatedActivity();
        if (headAfter != null) {
            eventBus.markActivityNow();
        }
        AgentStateService st = agentStateSupplier.get();
        if (st != null) {
            if (headAfter != null) {
                st.syncQueueHeadIntention(headAfter.id(), headAfter.label(), headAfter.module(), headAfter.paramsJson());
            } else {
                st.patchIntentionStatus("idle", "queue_cleared");
            }
        }
        return dropped;
    }

    List<DroppedTaskSummary> clearAndReturnDropped(String reason) {
        List<DroppedTaskSummary> dropped = new ArrayList<>();
        synchronized (queue) {
            double headDur = Math.max(0.0, getTrackedHeadAgeSecOrZero());
            JsBrainEngine.QueuedTask oldHead = queue.peekFirst();
            if (oldHead != null) {
                recordSourceHistoryLocked(oldHead, "cleared", headDur);
            }
            collectDroppedLocked(dropped);
            queue.clear();
            syncTrackedHeadLocked();
            rebuildSourceHistoryCacheLocked();
        }
        onQueueResetRecovery.run();
        AgentStateService st = agentStateSupplier.get();
        if (st != null && !dropped.isEmpty()) {
            st.patchIntentionStatus("idle", reason != null ? reason : "queue_cleared");
        }
        return dropped;
    }

    private void collectDroppedLocked(List<DroppedTaskSummary> dst) {
        for (JsBrainEngine.QueuedTask t : queue) {
            if (dst.size() >= MAX_TASK_QUEUE) break;
            dst.add(new DroppedTaskSummary(t.id(), t.module(), t.label()));
        }
    }

    void clearSilently() {
        synchronized (queue) {
            queue.clear();
            syncTrackedHeadLocked();
            rebuildSourceHistoryCacheLocked();
        }
        onQueueResetRecovery.run();
    }

    private void syncTrackedHeadLocked() {
        JsBrainEngine.QueuedTask head = queue.peekFirst();
        if (head == null) {
            trackedHeadTaskId = "";
            trackedHeadStartedAtMs = 0L;
            trackedHeadStallTimeoutSec = 0;
        } else if (!head.id().equals(trackedHeadTaskId)) {
            trackedHeadTaskId = head.id();
            trackedHeadStartedAtMs = System.currentTimeMillis();
            trackedHeadStallTimeoutSec = parseStallTimeoutSec(head.paramsJson());
        }
    }

    static int parseStallTimeoutSec(String paramsJson) {
        if (paramsJson == null || paramsJson.isBlank()) {
            return 0;
        }
        try {
            JsonElement parsed = JsonParser.parseString(paramsJson);
            if (!parsed.isJsonObject()) return 0;
            JsonObject pObj = parsed.getAsJsonObject();
            int direct = extractStallTimeoutSec(pObj);
            if (direct > 0) return direct;
            if (pObj.has("moduleParams") && pObj.get("moduleParams").isJsonObject()) {
                return extractStallTimeoutSec(pObj.getAsJsonObject("moduleParams"));
            }
        } catch (Exception ignored) {
        }
        return 0;
    }

    private static int extractStallTimeoutSec(JsonObject pObj) {
        if (pObj != null && pObj.has("stallTimeoutSec") && pObj.get("stallTimeoutSec").isJsonPrimitive()) {
            double val = pObj.get("stallTimeoutSec").getAsDouble();
            if (Double.isFinite(val) && val > 0.0) {
                return (int) Math.max(5L, Math.min(300L, Math.round(val)));
            }
        }
        return 0;
    }

    String getTrackedHeadTaskId() {
        return trackedHeadTaskId != null ? trackedHeadTaskId : "";
    }

    int getTrackedHeadStallTimeoutSec() {
        return trackedHeadStallTimeoutSec;
    }

    void onPause() {
        synchronized (queue) {
            if (pausedAtMs == 0L) {
                pausedAtMs = System.currentTimeMillis();
            }
        }
    }

    void onResume() {
        synchronized (queue) {
            if (pausedAtMs > 0L) {
                long delta = Math.max(0L, System.currentTimeMillis() - pausedAtMs);
                if (trackedHeadStartedAtMs > 0L) {
                    trackedHeadStartedAtMs += delta;
                }
                pausedAtMs = 0L;
            }
        }
    }

    double getTrackedHeadAgeSecOrZero() {
        String id = trackedHeadTaskId;
        long started = trackedHeadStartedAtMs;
        long paused = pausedAtMs;
        if (id != null && !id.isEmpty() && started > 0L) {
            long ref = paused > 0L ? paused : System.currentTimeMillis();
            return Math.max(0.0, (ref - started) / 1000.0);
        }
        return -1.0;
    }

    int size() {
        synchronized (queue) {
            return queue.size();
        }
    }

    JsonObject getHeadSummary() {
        JsBrainEngine.QueuedTask head;
        synchronized (queue) {
            head = queue.peekFirst();
        }
        if (head == null) return null;
        JsonObject o = new JsonObject();
        o.addProperty("id", head.id());
        o.addProperty("module", head.module());
        o.addProperty("label", head.label());
        o.addProperty("priority", head.priority());
        o.addProperty("source", head.source());
        return o;
    }

    private void recordSourceHistoryLocked(JsBrainEngine.QueuedTask task, String outcome, double durationSec) {
        if (task == null) return;
        while (sourceHistory.size() >= MAX_SOURCE_HISTORY) {
            sourceHistory.pollFirst();
        }
        double roundedDur = Math.round(Math.max(0.0, durationSec) * 10.0) / 10.0;
        sourceHistory.addLast(new SourceHistoryEntry(
                task.module(),
                task.label(),
                normalizeSource(task.source(), "self"),
                outcome,
                roundedDur,
                System.currentTimeMillis()
        ));
    }

    private void rebuildSourceHistoryCacheLocked() {
        JsBrainEngine.QueuedTask head = queue.peekFirst();
        int selfCount = 0;
        int friendCount = 0;
        int systemCount = 0;
        JsonArray arr = new JsonArray();
        for (SourceHistoryEntry e : sourceHistory) {
            switch (e.source()) {
                case "friend" -> friendCount++;
                case "system" -> systemCount++;
                default -> selfCount++;
            }
            JsonObject eo = new JsonObject();
            eo.addProperty("module", e.module());
            eo.addProperty("label", e.label());
            eo.addProperty("source", e.source());
            eo.addProperty("outcome", e.outcome());
            eo.addProperty("duration_sec", e.durationSec());
            eo.addProperty("at_ms", e.atMs());
            arr.add(eo);
        }
        JsonObject out = new JsonObject();
        out.addProperty("active_source", head != null ? normalizeSource(head.source(), "self") : "");
        out.addProperty("recent_self", selfCount);
        out.addProperty("recent_friend", friendCount);
        out.addProperty("recent_system", systemCount);
        out.add("recent", arr);
        this.queueEmpty = queue.isEmpty();
        this.cachedSourceHistoryJson = COMPACT_GSON.toJson(out);
        this.cachedIdleDirectSourceKey = "";
        this.cachedIdleSourceHistoryJson = this.cachedSourceHistoryJson;
    }

    String getCachedSourceHistoryJson(String fallbackDirectSource) {
        String base = this.cachedSourceHistoryJson;
        if (!this.queueEmpty || fallbackDirectSource == null || fallbackDirectSource.isBlank()) {
            return base;
        }
        String norm = normalizeSource(fallbackDirectSource, "self");
        if (norm.equals(this.cachedIdleDirectSourceKey)) {
            return this.cachedIdleSourceHistoryJson;
        }
        try {
            JsonObject obj = JsonParser.parseString(base).getAsJsonObject();
            obj.addProperty("direct_module_source", norm);
            String rendered = COMPACT_GSON.toJson(obj);
            this.cachedIdleDirectSourceKey = norm;
            this.cachedIdleSourceHistoryJson = rendered;
            return rendered;
        } catch (Exception ignored) {
            return base;
        }
    }

    JsonArray toJsonArray() {
        List<JsBrainEngine.QueuedTask> snapshot;
        synchronized (queue) {
            snapshot = new ArrayList<>(queue);
        }
        JsonArray arr = new JsonArray();
        for (JsBrainEngine.QueuedTask t : snapshot) {
            arr.add(taskToJsonObject(t));
        }
        return arr;
    }

    static JsonObject taskToJsonObject(JsBrainEngine.QueuedTask t) {
        JsonObject o = new JsonObject();
        o.addProperty("id", t.id());
        o.addProperty("module", t.module());
        try {
            o.add("params", JsonParser.parseString(t.paramsJson() != null ? t.paramsJson() : "{}"));
        } catch (Exception e) {
            o.add("params", new JsonObject());
        }
        o.addProperty("label", t.label());
        o.addProperty("priority", t.priority());
        o.addProperty("source", normalizeSource(t.source(), "self"));
        o.addProperty("interruptible", t.interruptible());
        o.addProperty("enqueuedAtMs", t.enqueuedAtMs());
        return o;
    }

    String peekJsonForJs() {
        JsBrainEngine.QueuedTask head;
        synchronized (queue) {
            head = queue.peekFirst();
        }
        return head != null ? COMPACT_GSON.toJson(taskToJsonObject(head)) : "null";
    }

    String listJsonForJs() {
        return COMPACT_GSON.toJson(toJsonArray());
    }

    boolean completeCurrentFromJs(String outcomeJson) {
        JsBrainEngine.QueuedTask head;
        JsBrainEngine.QueuedTask nextHead;
        int remaining;
        double durationSec;
        synchronized (queue) {
            durationSec = Math.max(0.0, getTrackedHeadAgeSecOrZero());
            head = queue.pollFirst();
            if (head != null) {
                recordSourceHistoryLocked(head, "ok", durationSec);
            }
            nextHead = queue.peekFirst();
            remaining = queue.size();
            syncTrackedHeadLocked();
            rebuildSourceHistoryCacheLocked();
        }
        if (head == null) return false;
        if (outcomeListener != null) {
            try {
                outcomeListener.onComplete(head.module(), durationSec);
            } catch (Throwable ignored) {}
        }
        eventBus.clearRepeatedActivity();
        JsonObject data = new JsonObject();
        data.addProperty("task_id", head.id());
        data.addProperty("module", head.module());
        data.addProperty("label", head.label());
        data.addProperty("source", normalizeSource(head.source(), "self"));
        data.addProperty("remaining_queue_size", remaining);
        if (outcomeJson != null && !outcomeJson.isBlank()) {
            try {
                data.add("outcome", JsonParser.parseString(outcomeJson));
            } catch (Exception ignored) {
                data.addProperty("outcome_raw", outcomeJson);
            }
        }
        String summary = "Completed queued task '" + head.label() + "' (remaining=" + remaining + ")";
        eventBus.logActivity(summary);
        if (remaining == 0) {
            JsonObject qData = new JsonObject();
            qData.addProperty("task_id", head.id());
            qData.addProperty("module", head.module());
            qData.addProperty("label", head.label());
            qData.addProperty("source", normalizeSource(head.source(), "self"));
            qData.addProperty("remaining_queue_size", remaining);
            String qSummary = "Task queue completed (last task: '" + head.label() + "')";
            eventBus.publishBatch(List.of(
                    new EventBusQueue.PendingEventSpec("task_completed", summary, data),
                    new EventBusQueue.PendingEventSpec("queue_completed", qSummary, qData)
            ));
        } else {
            eventBus.publish("task_completed", summary, data);
        }
        AgentStateService st = agentStateSupplier.get();
        if (st != null) {
            if (nextHead != null) {
                st.syncQueueHeadIntention(nextHead.id(), nextHead.label(), nextHead.module(), nextHead.paramsJson());
            } else {
                st.patchIntentionStatus("idle", "task_completed:" + head.label());
            }
        }
        return true;
    }

    boolean failCurrentFromJs(String reason) {
        JsBrainEngine.QueuedTask head;
        JsBrainEngine.QueuedTask nextHead;
        int remaining;
        double durationSec;
        synchronized (queue) {
            durationSec = Math.max(0.0, getTrackedHeadAgeSecOrZero());
            head = queue.pollFirst();
            if (head != null) {
                recordSourceHistoryLocked(head, "fail", durationSec);
            }
            nextHead = queue.peekFirst();
            remaining = queue.size();
            syncTrackedHeadLocked();
            rebuildSourceHistoryCacheLocked();
        }
        if (head == null) return false;
        eventBus.clearRepeatedActivity();
        String cleanReason = (reason == null || reason.isBlank()) ? "failed" : reason;
        if (outcomeListener != null) {
            try {
                outcomeListener.onFail(head.module(), durationSec, cleanReason);
            } catch (Throwable ignored) {}
        }
        JsonObject data = new JsonObject();
        data.addProperty("task_id", head.id());
        data.addProperty("module", head.module());
        data.addProperty("label", head.label());
        data.addProperty("source", normalizeSource(head.source(), "self"));
        data.addProperty("reason", cleanReason);
        data.addProperty("remaining_queue_size", remaining);
        String summary = "Queued task '" + head.label() + "' failed: " + cleanReason;
        eventBus.logActivity(summary);
        eventBus.publish("task_failed", summary, data);
        AgentStateService st = agentStateSupplier.get();
        if (st != null) {
            if (nextHead != null) {
                st.syncQueueHeadIntention(nextHead.id(), nextHead.label(), nextHead.module(), nextHead.paramsJson());
            } else {
                st.patchIntentionStatus("idle", "task_failed:" + cleanReason);
            }
        }
        return true;
    }

    boolean pushFromJs(String taskJson) {
        return pushFromJs(taskJson, "self");
    }

    boolean pushFromJs(String taskJson, String fallbackDirectSource) {
        if (taskJson == null || taskJson.isBlank()) return false;
        try {
            JsonObject obj = JsonParser.parseString(taskJson).getAsJsonObject();
            boolean front = obj.has("front") && obj.get("front").getAsBoolean();
            String parentSource;
            synchronized (queue) {
                JsBrainEngine.QueuedTask head = queue.peekFirst();
                parentSource = head != null
                        ? normalizeSource(head.source(), "self")
                        : normalizeSource(fallbackDirectSource, "self");
            }
            enqueue(obj, front, parentSource);
            return true;
        } catch (Exception e) {
            Constants.LOG.warn("Invalid JS ctx.queue.push payload: {}", e.getMessage());
            return false;
        }
    }
}
