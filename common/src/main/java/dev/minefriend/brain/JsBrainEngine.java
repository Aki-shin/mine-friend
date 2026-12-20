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
import dev.minefriend.shaded.mozilla.javascript.BaseFunction;
import dev.minefriend.shaded.mozilla.javascript.Context;
import dev.minefriend.shaded.mozilla.javascript.Function;
import dev.minefriend.shaded.mozilla.javascript.RhinoException;
import dev.minefriend.shaded.mozilla.javascript.Scriptable;
import dev.minefriend.shaded.mozilla.javascript.ScriptableObject;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Stream;

/**
 * Embedded Rhino ES6 reactive behavior + PIANO cognition engine with automatic 1-second Hot-Reload
 * of open {@code motor/*.js}, {@code cognition/*.js}, {@code mechanics/*.js}, {@code skills/*.js},
 * {@code projects/*.js}, {@code queries/*.js}, and {@code behaviors/*.js} files.
 */
public final class JsBrainEngine {

    private static final int MAX_QUERY_OUTPUT_BYTES = 12_288;
    private static final int TICK_BUDGET_MS = 28;
    private static final int COLD_START_TICK_BUDGET_MS = 150;
    private static final int COGNITION_BUDGET_MS = 18;
    private static final int TOTAL_TICK_CEILING_MS = 35;
    private static final int COMPILE_BUDGET_MS = 2_000;
    private static final int CIRCUIT_BREAKER_THRESHOLD = 5;
    private static final long CIRCUIT_BREAKER_BACKOFF_MS = 5_000L;
    private static final long ERROR_WINDOW_MS = 10_000L;

    private static final Gson COMPACT_GSON = new Gson();
    private static final String[] SCRIPT_FOLDERS = {"motor", "cognition", "mechanics", "skills", "behaviors", "projects"};
    private static final String[] ALL_SKILL_ID_FOLDERS = {"skills", "behaviors", "mechanics", "motor", "cognition", "projects", "queries"};
    private static final Set<String> DEFAULT_BEHAVIOR_NAMES = Set.of(
            "kernel", "common_survival", "free_will", "universal_agent", "archer_escort",
            "miner_companion", "lumberjack_escort", "builder_survival", "passive_chill"
    );

    public record QueuedTask(
            String id,
            String module,
            String paramsJson,
            String label,
            String priority,
            boolean interruptible,
            long enqueuedAtMs,
            String source
    ) {
        public QueuedTask(
                String id,
                String module,
                String paramsJson,
                String label,
                String priority,
                boolean interruptible,
                long enqueuedAtMs
        ) {
            this(id, module, paramsJson, label, priority, interruptible, enqueuedAtMs, "self");
        }
    }

    private static final class CompiledRuntime {
        final Scriptable rootScope;
        final Object rootNode;
        final Object cognitionNode;
        final Function contextWrapFn;
        final Scriptable contextModObj;
        final Map<String, Object> moduleCache;
        final Set<String> loadedModules;
        final Map<String, Set<String>> reverseDeps;
        final Set<String> pendingInvalidations = ConcurrentHashMap.newKeySet();
        final String compileError;
        final String cognitionCompileError;

        BotHardwareBridge lastWrappedBridge;
        Object cachedJsCtx;
        long cachedParamsVersion = -1L;
        Object cachedParamsObj;
        boolean warmedUp = false;
        volatile boolean cognitionWarmedUp = false;

        CompiledRuntime(
                Scriptable rootScope,
                Object rootNode,
                Object cognitionNode,
                Function contextWrapFn,
                Scriptable contextModObj,
                Map<String, Object> moduleCache,
                Set<String> loadedModules,
                Map<String, Set<String>> reverseDeps,
                String compileError,
                String cognitionCompileError
        ) {
            this.rootScope = rootScope;
            this.rootNode = rootNode;
            this.cognitionNode = cognitionNode;
            this.contextWrapFn = contextWrapFn;
            this.contextModObj = contextModObj;
            this.moduleCache = moduleCache;
            this.loadedModules = loadedModules;
            this.reverseDeps = reverseDeps != null ? reverseDeps : new ConcurrentHashMap<>();
            this.compileError = compileError;
            this.cognitionCompileError = cognitionCompileError;
        }
    }


    private final MineFriendConfig config;
    private final EventBusQueue eventBus;
    private final Path workspaceDir;
    private final Object compileLock = new Object();
    private final ExecutorService reloadExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "MineFriend-JS-Compiler");
        t.setDaemon(true);
        return t;
    });
    private final AtomicBoolean asyncReloadCheckRunning = new AtomicBoolean(false);
    private final ThreadLocal<Set<String>> activeLoadingStack = new ThreadLocal<>();
    private final ThreadLocal<ArrayDeque<String>> activeModuleCallerStack = new ThreadLocal<>();

    private volatile CompiledRuntime activeRuntime;
    private final Map<String, Long> moduleMtimes = new ConcurrentHashMap<>();
    private int reloadCheckCounter = 0;
    private int cognitionTickCounter = 0;
    private boolean executingQueuedTask = false;

    private final JsTaskQueue taskQueue;

    private volatile String activeBehaviorName;
    private volatile String activeDirectModuleSource = "self";
    private volatile String inlineScriptOverride = null;
    private volatile String activeParamsJson = "{}";
    private volatile int activeParamsStallTimeoutSec = 0;
    private final AtomicLong activeParamsVersion = new AtomicLong(1L);

    private volatile String activeBranchName = "idle";
    private volatile boolean passiveBranch = true;
    private volatile String lastStatus = "IDLE";
    private volatile String lastRuntimeError = null;
    private volatile String lastCognitionRuntimeError = null;
    private volatile int consecutiveTickErrors = 0;
    private volatile long circuitBreakerUntilMs = 0L;
    private volatile boolean holdErrorAfterRollback = false;
    private volatile AgentStateService agentStateRef = null;
    private volatile long activeBehaviorStartedAtMs = System.currentTimeMillis();
    private volatile String executingReflexName = null;
    private final Map<String, Integer> reflexConsecutiveTimeouts = new ConcurrentHashMap<>();
    private final ArrayDeque<Long> recentErrorTimestampsMs = new ArrayDeque<>(8);
    private volatile double lastTickMs = 0.0;
    private final AtomicInteger consecutiveTruncatedTimeouts = new AtomicInteger(0);

    private final JsSkillCatalogService skillCatalogService;
    private final SkillStatsService skillStatsService;
    private final ConcurrentHashMap<String, String> moduleCodeHashes = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Long> repeatedOutcomeThrottleMs = new ConcurrentHashMap<>();
    private volatile long behaviorPausedAtMs = 0L;
    private volatile List<String> divergedCoreFiles = List.of();
    private volatile boolean executingCancellingTask = false;
    private volatile String cancellingFromTimeoutTaskId = "";
    private final AtomicLong kernelResetEpoch = new AtomicLong(1L);
    private final AtomicLong cancelAbortEpoch = new AtomicLong(0L);
    private final ConcurrentHashMap<String, AtomicLong> moduleRevisions = new ConcurrentHashMap<>();

    public List<String> getDivergedCoreFiles() {
        return divergedCoreFiles;
    }

    public List<String> refreshDivergedCoreFiles() {
        List<String> found = DefaultBrainLibrary.detectDivergedCoreFiles(workspaceDir);
        this.divergedCoreFiles = List.copyOf(found);
        return this.divergedCoreFiles;
    }

    public void hardResetCoroutines() {
        this.kernelResetEpoch.incrementAndGet();
        this.executingCancellingTask = false;
    }

    public JsSkillCatalogService getSkillCatalogService() {
        return skillCatalogService;
    }

    public JsonArray buildCompactSkillsIndexJson() {
        return skillCatalogService.buildCompactSkillsIndexJson(skillStatsService);
    }

    public String getCompactSkillsIndexHash() {
        return skillCatalogService.getCompactSkillsIndexHash(skillStatsService);
    }

    static boolean isAllowedSandboxClass(String rawName) {
        return JsSandboxRuntime.isAllowedSandboxClass(rawName);
    }

    public static String normalizeConstLetOutsideStrings(String code) {
        return JsSandboxRuntime.normalizeConstLetOutsideStrings(code);
    }

    public void setAgentStateService(AgentStateService agentState) {
        this.agentStateRef = agentState;
    }

    public void invalidateSkillCatalogCache() {
        this.skillCatalogService.invalidate();
    }

    public JsBrainEngine(MineFriendConfig config, EventBusQueue eventBus) {
        this(config, eventBus, null);
    }

    public JsBrainEngine(MineFriendConfig config, EventBusQueue eventBus, dev.minefriend.memory.ModKnowledgeService modKnowledgeOrNull) {
        this.config = config;
        this.eventBus = eventBus;
        this.workspaceDir = config.getBaseDir();
        this.activeBehaviorName = config.getActiveBehavior();
        this.skillStatsService = new SkillStatsService(workspaceDir);
        this.taskQueue = new JsTaskQueue(
                config,
                eventBus,
                () -> this.agentStateRef,
                JsBrainEngine::normalizeModuleId,
                this::resetCircuitBreaker,
                new JsTaskQueue.TaskOutcomeListener() {
                    @Override
                    public void onComplete(String module, double durationSec) {
                        recordSkillSuccess(module, Math.round(Math.max(0.0, durationSec) * 1000.0));
                    }

                    @Override
                    public void onFail(String module, double durationSec, String reason) {
                        String kind = SkillStatsService.classifyFailureReason(reason);
                        recordSkillFailure(module, kind, reason);
                    }
                }
        );

        Path externalPacksDir = resolveExternalPacksRoot(workspaceDir);
        DefaultBrainLibrary.ensureUnpacked(workspaceDir, config.getBrainProfile(), externalPacksDir, modKnowledgeOrNull);
        List<String> diverged = refreshDivergedCoreFiles();
        if (!diverged.isEmpty()) {
            JsonObject divData = new JsonObject();
            JsonArray fArr = new JsonArray();
            for (String f : diverged) fArr.add(f);
            divData.add("files", fArr);
            eventBus.publish("core_file_diverged",
                    "Protected core file(s) diverged from bundled v" + DefaultBrainLibrary.MANIFEST_VERSION
                            + ": " + String.join(", ", diverged) + ". Call manage_scripts(action='sync_core') to update safely.",
                    divData);
        }
        Path initBehPath = (this.activeBehaviorName != null && !this.activeBehaviorName.isBlank())
                ? resolveSafeWorkspaceJsPath(normalizeModuleId(this.activeBehaviorName)) : null;
        if (initBehPath == null || !Files.exists(initBehPath)) {
            this.activeBehaviorName = Files.exists(workspaceDir.resolve("behaviors/kernel.js"))
                    ? "behaviors/kernel"
                    : "behaviors/universal_agent";
            config.setActiveBehavior(this.activeBehaviorName);
        }
        this.skillCatalogService = new JsSkillCatalogService(
                workspaceDir,
                reloadExecutor,
                DEFAULT_BEHAVIOR_NAMES,
                List.of(SCRIPT_FOLDERS)
        );
        loadAndSanitizePersistedParamsOnStartup();
        rebuildRuntime();
        this.skillCatalogService.prewarmAsync();
    }

    private static Path resolveExternalPacksRoot(Path ws) {
        if (ws == null) return null;
        Path parent = ws.getParent();
        if (parent != null && "companions".equals(parent.getFileName().toString()) && parent.getParent() != null) {
            return parent.getParent().resolve("skill_packs");
        }
        return ws.resolve("skill_packs");
    }

    public void shutdown() {
        flushSkillStats();
        reloadExecutor.shutdownNow();
    }

    public SkillStatsService getSkillStatsService() {
        return skillStatsService;
    }

    public void flushSkillStats() {
        skillStatsService.flush();
    }

    public void recordSkillStall(String moduleOrBranch, String reason) {
        String modId = normalizeModuleId(moduleOrBranch);
        // 1. Prefer moduleOrBranch itself if it resolves to an actual JS module (e.g. a stalled reflex).
        boolean branchIsFile = isExistingWorkspaceModule(modId);
        if (!branchIsFile) {
            if (taskQueue.size() > 0) {
                JsonObject head = taskQueue.getHeadSummary();
                if (head != null && head.has("module") && head.get("module").isJsonPrimitive()) {
                    modId = normalizeModuleId(head.get("module").getAsString());
                }
            } else if (activeBehaviorName != null && !activeBehaviorName.isBlank()
                    && !"behaviors/kernel".equals(activeBehaviorName)) {
                modId = normalizeModuleId(activeBehaviorName);
            }
        }
        if (modId.isEmpty() || "idle".equals(modId) || "kernel/idle".equals(modId) || "paused".equals(modId)) {
            return;
        }
        if (!isExistingWorkspaceModule(modId)) {
            return;
        }
        recordSkillFailure(modId, "stall", reason);
    }

    private Path resolveSafeWorkspaceJsPath(String modId) {
        if (modId == null || modId.isEmpty()) return null;
        try {
            Path normRoot = workspaceDir.normalize();
            Path p = normRoot.resolve(modId + ".js").normalize();
            return p.startsWith(normRoot) ? p : null;
        } catch (java.nio.file.InvalidPathException e) {
            return null;
        }
    }

    private boolean isExistingWorkspaceModule(String modId) {
        Path p = resolveSafeWorkspaceJsPath(modId);
        return p != null && Files.isRegularFile(p);
    }

    public void onModuleSourceWritten(String rawModId, String source) {
        String id = normalizeModuleId(rawModId);
        if (id.isEmpty()) return;
        moduleCodeHashes.put(id, SkillStatsService.shortCodeHash(source));
        skillStatsService.onModuleSourceChanged(id, source);
    }

    public void reconcileSkillStatsWithWorkspace() {
        for (String key : skillStatsService.getTrackedModuleKeys()) {
            Path p = resolveSafeWorkspaceJsPath(key);
            if (p == null || !Files.isRegularFile(p)) {
                moduleCodeHashes.remove(key);
                skillStatsService.removeModule(key);
            } else {
                try {
                    String src = Files.readString(p, StandardCharsets.UTF_8);
                    moduleCodeHashes.put(key, SkillStatsService.shortCodeHash(src));
                    skillStatsService.onModuleSourceChanged(key, src);
                } catch (IOException ignored) {
                }
            }
        }
    }

    private void recordSkillSuccess(String rawModId, long durationMs) {
        String modId = normalizeModuleId(rawModId);
        if (modId.isEmpty()) return;
        skillStatsService.recordSuccess(modId, computeModuleShortHash(modId), durationMs);
    }

    private void recordSkillFailure(String rawModId, String kind, String reason) {
        String modId = normalizeModuleId(rawModId);
        if (modId.isEmpty()) return;
        skillStatsService.recordFailure(modId, computeModuleShortHash(modId), kind, reason);
    }

    private String computeModuleShortHash(String moduleId) {
        // Zero disk I/O on the 20Hz server tick thread; populated on module load/write/reload.
        return moduleCodeHashes.getOrDefault(moduleId, "");
    }

    public String getSkillStatsSummaryJson() {
        return skillStatsService != null ? skillStatsService.getCachedSummaryJson() : "{}";
    }

    public String getTaskSourceHistoryJson() {
        return taskQueue != null ? taskQueue.getCachedSourceHistoryJson(activeDirectModuleSource) : "{}";
    }

    public void setActiveDirectModuleSource(String rawSource) {
        this.activeDirectModuleSource = JsTaskQueue.normalizeSource(rawSource, "self");
    }

    public String getActiveDirectModuleSource() {
        return this.activeDirectModuleSource;
    }

    public String getActiveBehaviorName() {
        return activeBehaviorName != null ? activeBehaviorName : "";
    }

    public String getActiveBranchName() {
        return activeBranchName != null ? activeBranchName : "idle";
    }

    public boolean isPassiveBranchActive() {
        return passiveBranch;
    }

    public void resetActiveBranchToIdle() {
        this.activeBranchName = "idle";
        this.passiveBranch = true;
    }

    public String getTaskQueueHeadId() {
        return taskQueue.getTrackedHeadTaskId();
    }

    public int getTaskQueueHeadStallTimeoutSec() {
        return taskQueue.size() > 0 ? taskQueue.getTrackedHeadStallTimeoutSec() : activeParamsStallTimeoutSec;
    }

    private void updateActiveParamsJson(String nextJson) {
        String clean = (nextJson != null && !nextJson.isBlank()) ? nextJson : "{}";
        this.activeParamsJson = clean;
        this.activeParamsStallTimeoutSec = JsTaskQueue.parseStallTimeoutSec(clean);
    }

    public void tick(BotHardwareBridge bridge) {
        tick(bridge, -1L, false);
    }

    public boolean needsColdStartTick() {
        CompiledRuntime rt = this.activeRuntime;
        return rt != null && (!rt.warmedUp || !rt.pendingInvalidations.isEmpty());
    }

    public double getLastTickMs() {
        return lastTickMs;
    }

    public String getBrainProfile() {
        return config.getBrainProfile();
    }

    public JsonObject getActiveParamsObject() {
        return parseJsonObjectSafe(this.activeParamsJson);
    }

    public void tick(BotHardwareBridge bridge, long remainingBudgetNs, boolean isTruncatedSlice) {
        if (!config.isBrainEnabled()) {
            activeBranchName = "paused";
            this.lastTickMs = 0.0;
            return;
        }

        long wallStartNs = System.nanoTime();
        try {
            reloadCheckCounter++;
            if (reloadCheckCounter >= 20) {
                reloadCheckCounter = 0;
                if (asyncReloadCheckRunning.compareAndSet(false, true)) {
                    reloadExecutor.execute(() -> {
                        try {
                            checkSelectiveFileChanges();
                        } catch (Throwable t) {
                            Constants.LOG.warn("Async JS hot-reload check failed", t);
                        } finally {
                            asyncReloadCheckRunning.set(false);
                        }
                    });
                }
            }

            CompiledRuntime rt = this.activeRuntime;
            if (rt == null) {
                return;
            }

            boolean hadInvalidation = false;
            if (!rt.pendingInvalidations.isEmpty()) {
                for (String inv : rt.pendingInvalidations) {
                    if (rt.pendingInvalidations.remove(inv)) {
                        rt.moduleCache.remove(inv);
                        moduleRevisions.computeIfAbsent(inv, k -> new AtomicLong(0L)).incrementAndGet();
                        hadInvalidation = true;
                    }
                }
            }

            cognitionTickCounter++;
            boolean runCognitionNow = false;
            if (cognitionTickCounter >= 20) {
                cognitionTickCounter = 0;
                runCognitionNow = (rt.cognitionNode != null);
            }

            final boolean coldTick = !rt.warmedUp || hadInvalidation;
            long nowMs = System.currentTimeMillis();
            if (rt.rootNode != null && nowMs >= this.circuitBreakerUntilMs) {
                int desiredBudget = coldTick ? COLD_START_TICK_BUDGET_MS : TICK_BUDGET_MS;
                int tickBudget = desiredBudget;
                if (remainingBudgetNs > 0L) {
                    int maxSliceMs = (int) Math.max(1L, remainingBudgetNs / 1_000_000L);
                    tickBudget = Math.min(desiredBudget, maxSliceMs);
                }
                long behaviorStartNs = System.nanoTime();
                this.executingQueuedTask = false;
                this.executingReflexName = null;
                this.executingCancellingTask = false;
                this.cancellingFromTimeoutTaskId = "";
                try (Context cx = JsSandboxRuntime.enterExplicitContext(tickBudget, behaviorStartNs)) {
                    rt.warmedUp = true;
                    Object jsCtx = getOrWrapContext(cx, rt, bridge);
                    Object paramsObj = getOrParseParams(cx, rt);
                    Object statusObj = invokeNodeTick(cx, rt.rootScope, rt.rootNode, jsCtx, paramsObj);
                    this.executingQueuedTask = false;
                    this.executingReflexName = null;
                    this.executingCancellingTask = false;
                    this.cancellingFromTimeoutTaskId = "";
                    lastStatus = statusObj != null ? Context.toString(statusObj) : "NONE";
                    if (!this.holdErrorAfterRollback) {
                        lastRuntimeError = null;
                    }
                    consecutiveTickErrors = 0;
                    consecutiveTruncatedTimeouts.set(0);
                    synchronized (recentErrorTimestampsMs) {
                        recentErrorTimestampsMs.clear();
                    }
                    if (!reflexConsecutiveTimeouts.isEmpty()) {
                        reflexConsecutiveTimeouts.clear();
                    }
                } catch (Throwable e) {
                    String failedReflex = this.executingReflexName;
                    this.executingReflexName = null;
                    boolean wasQueuedTask = this.executingQueuedTask;
                    this.executingQueuedTask = false;
                    boolean wasCancelling = this.executingCancellingTask;
                    String wasCancellingTimeoutId = this.cancellingFromTimeoutTaskId;
                    this.executingCancellingTask = false;
                    this.cancellingFromTimeoutTaskId = "";
                    bridge.resetAll();
                    String msg = e.getMessage() != null ? e.getMessage() : e.toString();

                    if (wasCancelling) {
                        this.cancelAbortEpoch.incrementAndGet();
                        if (wasCancellingTimeoutId != null && !wasCancellingTimeoutId.isEmpty()
                                && wasCancellingTimeoutId.equals(taskQueue.getTrackedHeadTaskId())) {
                            taskQueue.failCurrentFromJs("Coroutine finally aborted after timeout: " + msg);
                            if (getTaskQueueSize() == 0) {
                                resetActiveBranchToIdle();
                            }
                        }
                        eventBus.logActivity("Aborted coroutine finally cleanup after error/timeout: " + msg);
                        return;
                    }

                    if (e instanceof JsSandboxRuntime.QueryTimeoutError && isTruncatedSlice) {
                        if (consecutiveTruncatedTimeouts.incrementAndGet() < 5) {
                            return;
                        }
                        consecutiveTruncatedTimeouts.set(0);
                    }

                    if (failedReflex != null && "behaviors/kernel".equals(activeBehaviorName)
                            && e instanceof JsSandboxRuntime.QueryTimeoutError) {
                        int strikes = reflexConsecutiveTimeouts.merge(failedReflex, 1, Integer::sum);
                        if (strikes >= 3) {
                            reflexConsecutiveTimeouts.remove(failedReflex);
                            if (removeReflexFromActiveParams(failedReflex)) {
                                resetCircuitBreaker();
                                Constants.LOG.warn("Auto-quarantined reflex '{}' after {} consecutive timeouts", failedReflex, strikes);
                                JsonObject errData = new JsonObject();
                                errData.addProperty("behavior", activeBehaviorName);
                                errData.addProperty("quarantined_reflex", failedReflex);
                                errData.addProperty("error", msg);
                                eventBus.publish("script_error",
                                        "Auto-quarantined reflex '" + failedReflex + "' after 3 consecutive QueryTimeoutError timeouts: " + msg,
                                        errData);
                                return;
                            }
                        }
                    }
                    if (failedReflex == null && wasQueuedTask && "behaviors/kernel".equals(activeBehaviorName) && getTaskQueueSize() > 0
                            && (e instanceof JsSandboxRuntime.QueryTimeoutError || consecutiveTickErrors + 1 >= 3)) {
                        Constants.LOG.warn("JS queued task aborted in {}: {}", activeBehaviorName, msg);
                        hardResetCoroutines();
                        taskQueue.failCurrentFromJs("Tick aborted: " + msg);
                        if (getTaskQueueSize() == 0) {
                            resetActiveBranchToIdle();
                        }
                        resetCircuitBreaker();
                        return;
                    }
                    consecutiveTickErrors++;
                    int errorsInWindow;
                    synchronized (recentErrorTimestampsMs) {
                        while (!recentErrorTimestampsMs.isEmpty() && (nowMs - recentErrorTimestampsMs.peekFirst()) > ERROR_WINDOW_MS) {
                            recentErrorTimestampsMs.pollFirst();
                        }
                        recentErrorTimestampsMs.addLast(nowMs);
                        errorsInWindow = recentErrorTimestampsMs.size();
                    }
                    if (consecutiveTickErrors >= CIRCUIT_BREAKER_THRESHOLD || errorsInWindow >= CIRCUIT_BREAKER_THRESHOLD) {
                        synchronized (recentErrorTimestampsMs) {
                            recentErrorTimestampsMs.clear();
                        }
                        if (failedReflex != null) {
                            recordSkillFailure(failedReflex, "code", msg);
                        } else if (activeBehaviorName != null && !"behaviors/kernel".equals(activeBehaviorName)) {
                            recordSkillFailure(activeBehaviorName, "code", msg);
                        }
                        performAutoRollback(msg);
                    } else if (!msg.equals(lastRuntimeError)) {
                        lastRuntimeError = msg;
                        if (failedReflex != null) {
                            recordSkillFailure(failedReflex, "code", msg);
                        } else if (activeBehaviorName != null && !"behaviors/kernel".equals(activeBehaviorName)) {
                            recordSkillFailure(activeBehaviorName, "code", msg);
                        }
                        Constants.LOG.warn("JS Brain tick error in {}: {}", activeBehaviorName, msg);
                        JsonObject errData = new JsonObject();
                        errData.addProperty("behavior", activeBehaviorName);
                        errData.addProperty("error", msg);
                        eventBus.publish("script_error", "JS behavior runtime error: " + msg, errData);
                    }
                }
            }

            if (runCognitionNow && rt.cognitionNode != null) {
                boolean coldCognition = coldTick || !rt.cognitionWarmedUp;
                long nowNs = System.nanoTime();
                long elapsedNs = Math.max(0L, nowNs - wallStartNs);
                long cogNs = coldCognition
                        ? ((long) COLD_START_TICK_BUDGET_MS * 1_000_000L)
                        : ((long) COGNITION_BUDGET_MS * 1_000_000L);
                if (!coldCognition) {
                    long remainingCeilingNs = Math.max(1_000_000L, (long) TOTAL_TICK_CEILING_MS * 1_000_000L - elapsedNs);
                    cogNs = Math.min(cogNs, remainingCeilingNs);
                }
                if (remainingBudgetNs > 0L) {
                    long budgetLeftNs = Math.max(1_000_000L, remainingBudgetNs - elapsedNs);
                    cogNs = Math.min(cogNs, budgetLeftNs);
                }
                int cogMs = Math.max(1, (int) Math.ceil(cogNs / 1_000_000.0));
                try (Context cogCx = JsSandboxRuntime.enterExplicitContext(cogMs, nowNs)) {
                    Object jsCtx = getOrWrapContext(cogCx, rt, bridge);
                    Object paramsObj = getOrParseParams(cogCx, rt);
                    rt.cognitionWarmedUp = true;
                    invokeNodeTick(cogCx, rt.rootScope, rt.cognitionNode, jsCtx, paramsObj);
                    lastCognitionRuntimeError = null;
                } catch (Throwable ce) {
                    String cMsg = ce.getMessage() != null ? ce.getMessage() : ce.toString();
                    if (!cMsg.equals(lastCognitionRuntimeError)) {
                        lastCognitionRuntimeError = cMsg;
                        Constants.LOG.warn("JS Cognition tick error: {}", cMsg);
                        JsonObject errData = new JsonObject();
                        errData.addProperty("behavior", "cognition/pipeline");
                        errData.addProperty("error", cMsg);
                        eventBus.publish("script_error", "JS cognition error: " + cMsg, errData);
                    }
                }
            }
        } finally {
            this.executingCancellingTask = false;
            this.cancellingFromTimeoutTaskId = "";
            this.lastTickMs = Math.round(((System.nanoTime() - wallStartNs) / 1_000_000.0) * 100.0) / 100.0;
        }
    }

    private void performAutoRollback(String causeMsg) {
        synchronized (compileLock) {
            hardResetCoroutines();
            clearTaskQueueWithNotice("auto_rollback");
            String prevBeh = this.activeBehaviorName;
            boolean switchedToKernel = !"behaviors/kernel".equals(prevBeh) || this.inlineScriptOverride != null;
            JsonObject errData = new JsonObject();
            errData.addProperty("previous_behavior", prevBeh);
            errData.addProperty("rolled_back_to", "behaviors/kernel");
            errData.addProperty("error", causeMsg);

            if (switchedToKernel && Files.exists(workspaceDir.resolve("behaviors/kernel.js"))) {
                this.activeBehaviorName = "behaviors/kernel";
                this.inlineScriptOverride = null;
                config.setActiveBehavior("behaviors/kernel");
                clearTransientGoalParams(true);
                rebuildRuntimeLocked();
            } else {
                JsonObject curParams = parseJsonObjectSafe(this.activeParamsJson);
                if (curParams.has("fallback") && curParams.get("fallback").isJsonPrimitive()) {
                    errData.addProperty("quarantined_fallback", curParams.get("fallback").getAsString());
                    curParams.remove("fallback");
                    curParams.remove("fallbackParams");
                    updateActiveParamsJson(curParams.size() > 0 ? COMPACT_GSON.toJson(curParams) : "{}");
                    config.setActiveParamsJson(this.activeParamsJson, true);
                    this.activeParamsVersion.incrementAndGet();
                }
                clearTransientGoalParams(true);
                this.circuitBreakerUntilMs = System.currentTimeMillis() + CIRCUIT_BREAKER_BACKOFF_MS;
            }
            if (this.agentStateRef != null) {
                this.agentStateRef.patchIntentionStatus("failed", "auto_rollback");
            }
            this.lastRuntimeError = "Auto-rolled back to behaviors/kernel: " + causeMsg;
            this.holdErrorAfterRollback = true;
            Constants.LOG.error("Auto-rolled back companion '{}' from '{}' after repeated errors: {}",
                    workspaceDir.getFileName(), prevBeh, causeMsg);
            eventBus.publish("script_error",
                    "Auto-rolled back from '" + prevBeh + "' to 'behaviors/kernel': " + causeMsg,
                    errData);
        }
    }

    private void checkSelectiveFileChanges() {
        Map<String, Long> scanned = scanAllModuleMtimes();
        List<String> changed = new ArrayList<>();
        boolean deletedLoaded = false;

        for (Map.Entry<String, Long> e : scanned.entrySet()) {
            Long prev = moduleMtimes.get(e.getKey());
            if (prev == null || e.getValue() > prev) {
                changed.add(e.getKey());
            }
        }
        CompiledRuntime rt = this.activeRuntime;
        boolean anyRemoved = false;
        for (String existing : List.copyOf(moduleMtimes.keySet())) {
            if (!scanned.containsKey(existing)) {
                moduleMtimes.remove(existing);
                anyRemoved = true;
                if (rt != null && rt.loadedModules.contains(existing)) {
                    deletedLoaded = true;
                }
            }
        }
        if (anyRemoved) {
            pruneMissingReflexes(true);
        }
        if (!changed.isEmpty() || deletedLoaded) {
            invalidateSkillCatalogCache();
        }
        if (deletedLoaded) {
            Constants.LOG.info("Loaded JS module deleted, rebuilding MineFriend runtime...");
            rebuildRuntime();
            return;
        }
        for (String modId : changed) {
            Constants.LOG.info("Selective hot-reload check for modified module '{}'...", modId);
            reloadSingleOrValidateModule(modId);
        }
    }

    private static Object getOrWrapContext(Context cx, CompiledRuntime rt, BotHardwareBridge bridge) {
        if (bridge == rt.lastWrappedBridge && rt.cachedJsCtx != null) {
            return rt.cachedJsCtx;
        }
        Object javaBridge = Context.javaToJS(bridge, rt.rootScope);
        if (rt.contextWrapFn != null && rt.contextModObj != null) {
            rt.cachedJsCtx = rt.contextWrapFn.call(cx, rt.rootScope, rt.contextModObj, new Object[]{javaBridge});
        } else {
            rt.cachedJsCtx = javaBridge;
        }
        rt.lastWrappedBridge = bridge;
        return rt.cachedJsCtx;
    }

    private Object getOrParseParams(Context cx, CompiledRuntime rt) {
        long ver = activeParamsVersion.get();
        if (rt.cachedParamsObj != null && rt.cachedParamsVersion == ver) {
            return rt.cachedParamsObj;
        }
        String raw = this.activeParamsJson;
        Object parsed;
        try {
            Object jsonGlobal = ScriptableObject.getProperty(rt.rootScope, "JSON");
            if (jsonGlobal instanceof Scriptable jObj
                    && ScriptableObject.getProperty(jObj, "parse") instanceof Function parseFn) {
                parsed = parseFn.call(cx, rt.rootScope, jObj, new Object[]{
                        (raw != null && !raw.isBlank()) ? raw : "{}"
                });
            } else {
                parsed = cx.newObject(rt.rootScope);
            }
        } catch (Exception e) {
            parsed = cx.newObject(rt.rootScope);
        }
        rt.cachedParamsObj = parsed;
        rt.cachedParamsVersion = ver;
        return parsed;
    }

    public JsonObject activateBehavior(String behaviorModuleOrInlineJs, boolean isInlineCode) {
        return activateBehavior(behaviorModuleOrInlineJs, isInlineCode, null);
    }

    public JsonObject activateBehavior(String behaviorModuleOrInlineJs, boolean isInlineCode, JsonObject params) {
        synchronized (compileLock) {
            String prevBehavior = this.activeBehaviorName;
            String prevInline = this.inlineScriptOverride;
            if (isInlineCode) {
                this.inlineScriptOverride = behaviorModuleOrInlineJs;
                this.activeBehaviorName = "inline_custom_tree";
            } else {
                this.inlineScriptOverride = null;
                String normalized = normalizeModuleId(behaviorModuleOrInlineJs);
                this.activeBehaviorName = normalized;
            }
            JsonObject res = rebuildRuntimeLocked();
            if (res.has("preserved_live_runtime") && res.get("preserved_live_runtime").getAsBoolean()) {
                this.activeBehaviorName = prevBehavior;
                this.inlineScriptOverride = prevInline;
                JsonObject compactErr = getCompactActionStatusJson();
                compactErr.addProperty("ok", false);
                if (res.has("last_error")) compactErr.add("last_error", res.get("last_error"));
                compactErr.addProperty("preserved_live_runtime", true);
                return compactErr;
            }
            if (!isInlineCode) {
                config.setActiveBehavior(this.activeBehaviorName);
            }
            this.activeBehaviorStartedAtMs = System.currentTimeMillis();
            if (isInlineCode || !"behaviors/kernel".equals(this.activeBehaviorName)) {
                clearTaskQueueWithNotice("switch_behavior:" + this.activeBehaviorName);
            }
            if (isInlineCode) {
                updateActiveParamsJson((params != null && params.size() > 0) ? COMPACT_GSON.toJson(params) : "{}");
            } else {
                JsonObject merged = buildMergedParams(params);
                updateActiveParamsJson(merged.size() > 0 ? COMPACT_GSON.toJson(merged) : "{}");
                config.setActiveParamsJson(this.activeParamsJson, true);
            }
            this.activeParamsVersion.incrementAndGet();
            eventBus.markActivityNow();
            eventBus.clearRepeatedActivity();
            return getCompactActionStatusJson();
        }
    }

    /**
     * Hot-swaps runtime goal/parameters on the active behavior with ZERO Rhino recompilation.
     */
    public JsonObject setActiveParams(JsonObject params) {
        JsonObject merged = buildMergedParams(params);
        updateActiveParamsJson(merged.size() > 0 ? COMPACT_GSON.toJson(merged) : "{}");
        config.setActiveParamsJson(this.activeParamsJson, true);
        this.activeParamsVersion.incrementAndGet();
        this.activeBehaviorStartedAtMs = System.currentTimeMillis();
        eventBus.markActivityNow();
        eventBus.clearRepeatedActivity();
        return getCompactActionStatusJson();
    }

    public boolean isBrainEnabled() {
        return config.isBrainEnabled();
    }

    public void clearTransientGoalParams() {
        clearTransientGoalParams(true);
    }

    public void clearTransientGoalParams(boolean asyncSave) {
        JsonObject obj = parseJsonObjectSafe(this.activeParamsJson);
        obj.remove("goal");
        obj.remove("module");
        obj.remove("moduleParams");
        String nextJson = obj.size() > 0 ? COMPACT_GSON.toJson(obj) : "{}";
        updateActiveParamsJson(nextJson);
        config.setActiveParamsJson(nextJson, asyncSave);
        this.activeParamsVersion.incrementAndGet();
    }

    public void clearAllParamsOnReset() {
        updateActiveParamsJson("{}");
        this.reflexConsecutiveTimeouts.clear();
        config.setActiveParamsJson("{}", false);
        this.activeParamsVersion.incrementAndGet();
    }

    public boolean pruneMissingReflexes(boolean emitNotice) {
        JsonObject obj = parseJsonObjectSafe(this.activeParamsJson);
        List<String> pruned = pruneMissingReflexesFromObject(obj);
        if (pruned.isEmpty()) return false;
        String nextJson = obj.size() > 0 ? COMPACT_GSON.toJson(obj) : "{}";
        updateActiveParamsJson(nextJson);
        this.activeParamsVersion.incrementAndGet();
        config.setActiveParamsJson(nextJson, true);
        if (emitNotice) {
            JsonObject evData = new JsonObject();
            JsonArray arr = new JsonArray();
            for (String r : pruned) arr.add(r);
            evData.add("pruned_reflexes", arr);
            eventBus.publish("behavior_notice",
                    "Pruned missing reflex modules: " + String.join(", ", pruned),
                    evData);
        }
        return true;
    }

    private void loadAndSanitizePersistedParamsOnStartup() {
        String persisted = config.getActiveParamsJson();
        JsonObject obj = parseJsonObjectSafe(persisted);
        obj.remove("goal");
        obj.remove("module");
        obj.remove("moduleParams");
        List<String> pruned = pruneMissingReflexesFromObject(obj);
        String nextJson = obj.size() > 0 ? COMPACT_GSON.toJson(obj) : "{}";
        updateActiveParamsJson(nextJson);
        this.activeParamsVersion.incrementAndGet();
        if (!nextJson.equals(persisted)) {
            config.setActiveParamsJson(nextJson, true);
        }
        if (!pruned.isEmpty()) {
            JsonObject evData = new JsonObject();
            JsonArray arr = new JsonArray();
            for (String r : pruned) arr.add(r);
            evData.add("pruned_reflexes", arr);
            eventBus.publish("behavior_notice",
                    "Pruned missing reflex modules on startup: " + String.join(", ", pruned),
                    evData);
        }
    }

    private JsonObject buildMergedParams(JsonObject incoming) {
        JsonObject existing = parseJsonObjectSafe(this.activeParamsJson);
        JsonObject out = new JsonObject();
        if (incoming != null) {
            for (Map.Entry<String, JsonElement> e : incoming.entrySet()) {
                if (e.getValue() != null && !e.getValue().isJsonNull()) {
                    out.add(e.getKey(), e.getValue().deepCopy());
                }
            }
        }
        if ((incoming == null || !incoming.has("reflexes")) && existing.has("reflexes")) {
            out.add("reflexes", existing.get("reflexes").deepCopy());
        }
        if ((incoming == null || !incoming.has("fallback")) && existing.has("fallback")) {
            out.add("fallback", existing.get("fallback").deepCopy());
        }
        if ((incoming == null || !incoming.has("fallbackParams")) && existing.has("fallbackParams")
                && out.has("fallback")) {
            out.add("fallbackParams", existing.get("fallbackParams").deepCopy());
        }
        return out;
    }

    private static JsonObject parseJsonObjectSafe(String raw) {
        if (raw == null || raw.isBlank()) return new JsonObject();
        try {
            JsonElement el = JsonParser.parseString(raw);
            return (el != null && el.isJsonObject()) ? el.getAsJsonObject().deepCopy() : new JsonObject();
        } catch (Exception e) {
            return new JsonObject();
        }
    }

    private List<String> pruneMissingReflexesFromObject(JsonObject obj) {
        List<String> pruned = new ArrayList<>();
        if (obj == null) return pruned;
        if (obj.has("reflexes") && obj.get("reflexes").isJsonArray()) {
            JsonArray kept = new JsonArray();
            for (JsonElement el : obj.getAsJsonArray("reflexes")) {
                String mod = extractReflexModuleId(el);
                if (mod.isEmpty()) continue;
                Path p = resolveSafeWorkspaceJsPath(mod);
                if (p != null && Files.isRegularFile(p)) {
                    kept.add(el.deepCopy());
                } else {
                    pruned.add(mod);
                }
            }
            if (!pruned.isEmpty()) {
                if (kept.size() > 0) {
                    obj.add("reflexes", kept);
                } else {
                    obj.remove("reflexes");
                }
            }
        }
        if (obj.has("fallback") && obj.get("fallback").isJsonPrimitive()) {
            String fbMod = normalizeModuleId(obj.get("fallback").getAsString());
            Path fbPath = !fbMod.isEmpty() ? resolveSafeWorkspaceJsPath(fbMod) : null;
            if (fbMod.isEmpty() || fbPath == null || !Files.isRegularFile(fbPath)) {
                obj.remove("fallback");
                obj.remove("fallbackParams");
                if (!fbMod.isEmpty()) pruned.add("fallback:" + fbMod);
            }
        }
        return pruned;
    }

    private boolean removeReflexFromActiveParams(String reflexModuleId) {
        String target = normalizeModuleId(reflexModuleId);
        if (target.isEmpty()) return false;
        JsonObject obj = parseJsonObjectSafe(this.activeParamsJson);
        boolean removed = false;
        if (obj.has("reflexes") && obj.get("reflexes").isJsonArray()) {
            JsonArray kept = new JsonArray();
            for (JsonElement el : obj.getAsJsonArray("reflexes")) {
                String mod = extractReflexModuleId(el);
                if (target.equals(mod)) {
                    removed = true;
                } else if (!mod.isEmpty()) {
                    kept.add(el.deepCopy());
                }
            }
            if (removed) {
                if (kept.size() > 0) obj.add("reflexes", kept);
                else obj.remove("reflexes");
            }
        }
        if (!removed && "behaviors/body_reflexes".equals(target)) {
            boolean alreadyDisabled = obj.has("disableBodyReflexes")
                    && obj.get("disableBodyReflexes").isJsonPrimitive()
                    && obj.get("disableBodyReflexes").getAsBoolean();
            if (!alreadyDisabled) {
                obj.addProperty("disableBodyReflexes", true);
                removed = true;
            }
        }
        if (!removed) return false;
        String nextJson = obj.size() > 0 ? COMPACT_GSON.toJson(obj) : "{}";
        updateActiveParamsJson(nextJson);
        this.activeParamsVersion.incrementAndGet();
        config.setActiveParamsJson(nextJson, true);
        return true;
    }

    private static String extractReflexModuleId(JsonElement el) {
        if (el == null || el.isJsonNull()) return "";
        if (el.isJsonPrimitive()) {
            return normalizeModuleId(el.getAsString());
        }
        if (el.isJsonObject()) {
            JsonObject o = el.getAsJsonObject();
            if (o.has("module") && o.get("module").isJsonPrimitive()) {
                return normalizeModuleId(o.get("module").getAsString());
            }
        }
        return "";
    }

    public void onPause() {
        long now = System.currentTimeMillis();
        if (behaviorPausedAtMs == 0L) {
            behaviorPausedAtMs = now;
        }
        taskQueue.onPause();
    }

    public void onResume() {
        long pausedAt = behaviorPausedAtMs;
        if (pausedAt > 0L) {
            long delta = Math.max(0L, System.currentTimeMillis() - pausedAt);
            if (activeBehaviorStartedAtMs > 0L) {
                activeBehaviorStartedAtMs += delta;
            }
            behaviorPausedAtMs = 0L;
        }
        taskQueue.onResume();
    }

    public JsonObject setPaused(boolean paused) {
        boolean prevEnabled = config.isBrainEnabled();
        config.setBrainEnabled(!paused);
        if (prevEnabled && paused) {
            onPause();
        } else if (!prevEnabled && !paused) {
            onResume();
        }
        JsonObject res = new JsonObject();
        res.addProperty("ok", true);
        res.addProperty("brain_enabled", config.isBrainEnabled());
        res.addProperty("active_behavior", activeBehaviorName);
        return res;
    }

    // ==================== ZERO-STALL 20HZ TASK QUEUE ====================

    public JsonObject enqueueTask(JsonObject taskObj, boolean front) {
        JsTaskQueue.EnqueueOutcome outcome = taskQueue.enqueue(taskObj, front);
        JsonObject status = getCompactActionStatusJson();
        status.addProperty("enqueued_task_id", outcome.task().id());
        status.addProperty("enqueued_module", outcome.task().module());
        return status;
    }

    public JsonObject replaceTaskQueue(JsonArray tasksArr) {
        List<JsTaskQueue.DroppedTaskSummary> dropped = taskQueue.replaceAndReturnDropped(tasksArr);
        if (taskQueue.size() == 0) {
            resetActiveBranchToIdle();
        }
        JsonObject status = getCompactActionStatusJson();
        status.add("dropped_tasks", droppedToJsonArray(dropped));
        return status;
    }

    public JsonObject clearTaskQueue() {
        List<JsTaskQueue.DroppedTaskSummary> dropped = taskQueue.clearAndReturnDropped("queue_cleared");
        resetActiveBranchToIdle();
        JsonObject status = getCompactActionStatusJson();
        status.addProperty("cleared_tasks", dropped.size());
        status.add("dropped_tasks", droppedToJsonArray(dropped));
        return status;
    }

    public JsonArray clearTaskQueueWithNotice(String reason) {
        hardResetCoroutines();
        List<JsTaskQueue.DroppedTaskSummary> dropped = taskQueue.clearAndReturnDropped(reason);
        JsonArray arr = droppedToJsonArray(dropped);
        if (!dropped.isEmpty()) {
            JsonObject evData = new JsonObject();
            evData.addProperty("reason", reason != null ? reason : "queue_dropped");
            evData.addProperty("dropped_count", dropped.size());
            evData.add("dropped_tasks", arr);
            eventBus.publish("queue_dropped",
                    "Dropped " + dropped.size() + " queued task(s) (" + reason + ")",
                    evData);
        }
        return arr;
    }

    private static JsonArray droppedToJsonArray(List<JsTaskQueue.DroppedTaskSummary> dropped) {
        JsonArray arr = new JsonArray();
        for (JsTaskQueue.DroppedTaskSummary t : dropped) {
            JsonObject o = new JsonObject();
            o.addProperty("id", t.id());
            o.addProperty("module", t.module());
            o.addProperty("label", t.label());
            arr.add(o);
        }
        return arr;
    }

    public void clearTaskQueueSilently() {
        hardResetCoroutines();
        taskQueue.clearSilently();
    }

    public double getCurrentTaskAgeSec() {
        double headAge = taskQueue.getTrackedHeadAgeSecOrZero();
        if (headAge >= 0.0) {
            return headAge;
        }
        long behStarted = activeBehaviorStartedAtMs;
        String branch = activeBranchName != null ? activeBranchName.trim().toLowerCase(Locale.ROOT) : "idle";
        if (behStarted > 0L
                && !"idle".equals(branch)
                && !"kernel/idle".equals(branch)
                && !"idle_companion".equals(branch)
                && !"paused".equals(branch)
                && !branch.endsWith("/idle")
                && !branch.endsWith("/idle_companion")) {
            long ref = behaviorPausedAtMs > 0L ? behaviorPausedAtMs : System.currentTimeMillis();
            return Math.max(0.0, (ref - behStarted) / 1000.0);
        }
        return 0.0;
    }

    public int getTaskQueueSize() {
        return taskQueue.size();
    }

    public JsonObject getTaskQueueHeadSummary() {
        return taskQueue.getHeadSummary();
    }

    public JsonArray getTaskQueueJson() {
        return taskQueue.toJsonArray();
    }

    // ==================== SELECTIVE NON-DISRUPTIVE HOT-RELOAD ====================

    public String validateModuleSource(String rawModuleId, String source) {
        String id = normalizeModuleId(rawModuleId);
        if (id.isBlank()) {
            id = "inline_module";
        }
        String src = source != null ? source : "";
        try (Context cx = JsSandboxRuntime.enterSafeContext(COMPILE_BUDGET_MS)) {
            String safeCode = JsSandboxRuntime.normalizeConstLetOutsideStrings(src);
            String wrapped = "(function(require, module, exports, __recordActiveBranch) {\n" + safeCode + "\n})";
            cx.compileString(wrapped, id + ".js", 0, null);
            return null;
        } catch (Throwable syntaxErr) {
            int line = 0;
            String msg = syntaxErr.getMessage() != null ? syntaxErr.getMessage() : syntaxErr.toString();
            if (syntaxErr instanceof RhinoException re) {
                line = Math.max(0, re.lineNumber());
                if (re.details() != null && !re.details().isBlank()) {
                    msg = re.details();
                }
            }
            return id + ".js" + (line > 0 ? ":" + line : "") + " - " + msg;
        }
    }

    public JsonObject reloadSingleOrValidateModule(String rawModuleId) {
        String id = normalizeModuleId(rawModuleId);
        if (id.isBlank()) {
            return rebuildRuntime();
        }
        Path filePath = resolveSafeWorkspaceJsPath(id);
        if (filePath == null || !Files.isRegularFile(filePath)) {
            return rebuildRuntime();
        }

        String source;
        long mtime;
        try {
            source = Files.readString(filePath, StandardCharsets.UTF_8);
            mtime = Files.getLastModifiedTime(filePath).toMillis();
        } catch (IOException e) {
            JsonObject err = getStatusJson();
            err.addProperty("ok", false);
            err.addProperty("hot_reload_mode", "read_error_preserved_live");
            err.addProperty("last_error", "Failed reading " + id + ".js: " + e.getMessage());
            return err;
        }

        try (Context cx = JsSandboxRuntime.enterSafeContext(COMPILE_BUDGET_MS)) {
            String safeCode = JsSandboxRuntime.normalizeConstLetOutsideStrings(source);
            String wrapped = "(function(require, module, exports, __recordActiveBranch) {\n" + safeCode + "\n})";
            cx.compileString(wrapped, id + ".js", 0, null);
        } catch (Throwable syntaxErr) {
            String errMsg = syntaxErr.getMessage() != null ? syntaxErr.getMessage() : syntaxErr.toString();
            Constants.LOG.warn("Hot-reload syntax validation failed for {} (live runtime preserved): {}", id, errMsg);
            JsonObject err = getStatusJson();
            err.addProperty("ok", false);
            err.addProperty("validated_module", id);
            err.addProperty("hot_reload_mode", "syntax_error_preserved_live");
            err.addProperty("last_error", errMsg);
            return err;
        }

        moduleMtimes.put(id, mtime);
        moduleCodeHashes.put(id, SkillStatsService.shortCodeHash(source));
        skillStatsService.onModuleSourceChanged(id, source);
        invalidateSkillCatalogCache();
        if (id.startsWith("queries/")) {
            JsonObject res = getStatusJson();
            res.addProperty("hot_reload_mode", "query_validated");
            res.addProperty("validated_module", id);
            return res;
        }

        synchronized (compileLock) {
            CompiledRuntime rt = this.activeRuntime;
            boolean requiresFullRebuild = (rt == null)
                    || id.equals(this.activeBehaviorName)
                    || "cognition/pipeline".equals(id)
                    || id.startsWith("motor/")
                    || "behaviors/common_survival".equals(id);

            if (requiresFullRebuild) {
                JsonObject res = rebuildRuntimeLocked();
                res.addProperty("hot_reload_mode", "full_rebuild");
                res.addProperty("reloaded_module", id);
                return res;
            }

            if (rt.loadedModules.contains(id)) {
                Set<String> toInvalidate = collectTransitiveDependents(rt, id);
                boolean depNeedsFullRebuild = false;
                for (String dep : toInvalidate) {
                    if (dep.equals(this.activeBehaviorName)
                            || "cognition/pipeline".equals(dep)
                            || dep.startsWith("motor/")
                            || "behaviors/common_survival".equals(dep)) {
                        depNeedsFullRebuild = true;
                        break;
                    }
                }
                if (depNeedsFullRebuild) {
                    JsonObject res = rebuildRuntimeLocked();
                    res.addProperty("hot_reload_mode", "full_rebuild");
                    res.addProperty("reloaded_module", id);
                    return res;
                }
                rt.pendingInvalidations.addAll(toInvalidate);
                for (String dep : toInvalidate) {
                    moduleRevisions.computeIfAbsent(dep, k -> new AtomicLong(0L)).incrementAndGet();
                }
                resetCircuitBreaker();
                for (String dep : toInvalidate) {
                    if (dep.startsWith("cognition/")) {
                        rt.cognitionWarmedUp = false;
                        this.lastCognitionRuntimeError = null;
                        break;
                    }
                }
                JsonObject res = getStatusJson();
                res.addProperty("hot_reload_mode", "selective_module_reload");
                res.addProperty("reloaded_module", id);
                if (toInvalidate.size() > 1) {
                    JsonArray invArr = new JsonArray();
                    for (String dep : toInvalidate) invArr.add(dep);
                    res.add("invalidated_modules", invArr);
                }
                return res;
            }

            resetCircuitBreaker();
            if (id.startsWith("cognition/")) {
                this.lastCognitionRuntimeError = null;
            }
            JsonObject res = getStatusJson();
            res.addProperty("hot_reload_mode", "validated_non_disruptive");
            res.addProperty("validated_module", id);
            return res;
        }
    }

    private void resetCircuitBreaker() {
        this.lastRuntimeError = null;
        this.holdErrorAfterRollback = false;
        this.consecutiveTickErrors = 0;
        this.consecutiveTruncatedTimeouts.set(0);
        this.circuitBreakerUntilMs = 0L;
    }

    public JsonObject rebuildRuntime() {
        synchronized (compileLock) {
            return rebuildRuntimeLocked();
        }
    }

    private static Set<String> collectTransitiveDependents(CompiledRuntime rt, String rootId) {
        Set<String> visited = new java.util.LinkedHashSet<>();
        ArrayDeque<String> bfs = new ArrayDeque<>();
        visited.add(rootId);
        bfs.addLast(rootId);
        while (!bfs.isEmpty()) {
            String cur = bfs.pollFirst();
            Set<String> callers = rt.reverseDeps.get(cur);
            if (callers == null || callers.isEmpty()) continue;
            for (String caller : callers) {
                if (visited.add(caller)) {
                    bfs.addLast(caller);
                }
            }
        }
        return visited;
    }

    private void bindHostFunctions(Scriptable scopeRef, Map<String, Object> moduleCache, Set<String> loadedModules,
                                   Map<String, Set<String>> reverseDeps, boolean readOnly) {
        ScriptableObject.putProperty(scopeRef, "require", new BaseFunction() {
            @Override
            public Object call(Context innerCx, Scriptable scope, Scriptable thisObj, Object[] args) {
                if (args.length == 0 || args[0] == null) {
                    throw Context.reportRuntimeError("require() expects a module path");
                }
                Set<String> stack = activeLoadingStack.get();
                boolean owner = (stack == null);
                if (owner) {
                    stack = new HashSet<>();
                    activeLoadingStack.set(stack);
                }
                try {
                    return loadModule(innerCx, scopeRef, moduleCache, loadedModules, reverseDeps, stack, Context.toString(args[0]));
                } finally {
                    if (owner) activeLoadingStack.remove();
                }
            }
        });

        ScriptableObject.putProperty(scopeRef, "__recordActiveBranch", new BaseFunction() {
            @Override
            public Object call(Context innerCx, Scriptable scope, Scriptable thisObj, Object[] args) {
                if (!readOnly && args.length > 0 && args[0] != null) {
                    String br = Context.toString(args[0]);
                    activeBranchName = br;
                    boolean passive = (args.length > 1 && args[1] != null && Context.toBoolean(args[1]))
                            || "kernel/idle".equals(br) || "idle".equals(br);
                    passiveBranch = passive;
                    if ("kernel/idle".equals(br)) {
                        executingQueuedTask = false;
                    }
                }
                return null;
            }
        });

        ScriptableObject.putProperty(scopeRef, "__recordRunningReflex", new BaseFunction() {
            @Override
            public Object call(Context innerCx, Scriptable scope, Scriptable thisObj, Object[] args) {
                if (!readOnly) {
                    executingReflexName = (args.length > 0 && args[0] != null && !(args[0] instanceof dev.minefriend.shaded.mozilla.javascript.Undefined))
                            ? normalizeModuleId(Context.toString(args[0]))
                            : null;
                }
                return null;
            }
        });

        ScriptableObject.putProperty(scopeRef, "__recordCancellingTask", new BaseFunction() {
            @Override
            public Object call(Context innerCx, Scriptable scope, Scriptable thisObj, Object[] args) {
                if (!readOnly) {
                    boolean active = args.length > 0 && Context.toBoolean(args[0]);
                    executingCancellingTask = active;
                    cancellingFromTimeoutTaskId = (active && args.length >= 2 && args[1] != null
                            && !(args[1] instanceof dev.minefriend.shaded.mozilla.javascript.Undefined))
                            ? Context.toString(args[1])
                            : "";
                }
                return null;
            }
        });

        ScriptableObject.putProperty(scopeRef, "__getKernelResetEpoch", new BaseFunction() {
            @Override
            public Object call(Context innerCx, Scriptable scope, Scriptable thisObj, Object[] args) {
                return (double) kernelResetEpoch.get();
            }
        });

        ScriptableObject.putProperty(scopeRef, "__getCancelAbortEpoch", new BaseFunction() {
            @Override
            public Object call(Context innerCx, Scriptable scope, Scriptable thisObj, Object[] args) {
                return (double) cancelAbortEpoch.get();
            }
        });

        ScriptableObject.putProperty(scopeRef, "__getModuleRevision", new BaseFunction() {
            @Override
            public Object call(Context innerCx, Scriptable scope, Scriptable thisObj, Object[] args) {
                if (args.length == 0 || args[0] == null) return 0.0;
                String m = normalizeModuleId(Context.toString(args[0]));
                AtomicLong rev = moduleRevisions.get(m);
                return rev != null ? (double) rev.get() : 0.0;
            }
        });

        ScriptableObject.putProperty(scopeRef, "__listSkillModules", new BaseFunction() {
            @Override
            public Object call(Context innerCx, Scriptable scope, Scriptable thisObj, Object[] args) {
                return COMPACT_GSON.toJson(listJsModules("skills"));
            }
        });

        ScriptableObject.putProperty(scopeRef, "__listQueryModules", new BaseFunction() {
            @Override
            public Object call(Context innerCx, Scriptable scope, Scriptable thisObj, Object[] args) {
                return COMPACT_GSON.toJson(listJsModules("queries"));
            }
        });

        ScriptableObject.putProperty(scopeRef, "__queuePeek", new BaseFunction() {
            @Override
            public Object call(Context innerCx, Scriptable scope, Scriptable thisObj, Object[] args) {
                String json = taskQueue.peekJsonForJs();
                if (!readOnly) {
                    executingQueuedTask = !"null".equals(json);
                }
                return json;
            }
        });
        ScriptableObject.putProperty(scopeRef, "__queueList", new BaseFunction() {
            @Override
            public Object call(Context innerCx, Scriptable scope, Scriptable thisObj, Object[] args) {
                return taskQueue.listJsonForJs();
            }
        });
        ScriptableObject.putProperty(scopeRef, "__queueSize", new BaseFunction() {
            @Override
            public Object call(Context innerCx, Scriptable scope, Scriptable thisObj, Object[] args) {
                return taskQueue.size();
            }
        });

        if (!readOnly) {
            ScriptableObject.putProperty(scopeRef, "__queueComplete", new BaseFunction() {
                @Override
                public Object call(Context innerCx, Scriptable scope, Scriptable thisObj, Object[] args) {
                    if (executingCancellingTask) return false;
                    String out = (args.length > 0 && args[0] != null) ? Context.toString(args[0]) : "";
                    boolean done = taskQueue.completeCurrentFromJs(out);
                    executingQueuedTask = false;
                    return done;
                }
            });
            ScriptableObject.putProperty(scopeRef, "__queueFail", new BaseFunction() {
                @Override
                public Object call(Context innerCx, Scriptable scope, Scriptable thisObj, Object[] args) {
                    if (executingCancellingTask) return false;
                    String r = (args.length > 0 && args[0] != null) ? Context.toString(args[0]) : "failed";
                    boolean done = taskQueue.failCurrentFromJs(r);
                    executingQueuedTask = false;
                    return done;
                }
            });
            ScriptableObject.putProperty(scopeRef, "__queuePush", new BaseFunction() {
                @Override
                public Object call(Context innerCx, Scriptable scope, Scriptable thisObj, Object[] args) {
                    String payload = (args.length > 0 && args[0] != null) ? Context.toString(args[0]) : "";
                    return taskQueue.pushFromJs(payload, activeDirectModuleSource);
                }
            });
            ScriptableObject.putProperty(scopeRef, "__clearDirectModule", new BaseFunction() {
                @Override
                public Object call(Context innerCx, Scriptable scope, Scriptable thisObj, Object[] args) {
                    if (args.length >= 2 && args[0] != null && args[1] != null) {
                        String directMod = normalizeModuleId(Context.toString(args[0]));
                        String outcome = Context.toString(args[1]).trim().toLowerCase(Locale.ROOT);
                        String reason = (args.length >= 3 && args[2] != null) ? Context.toString(args[2]) : "";
                        long durMs = 0L;
                        if (args.length >= 4 && args[3] != null) {
                            double d = Context.toNumber(args[3]);
                            if (Double.isFinite(d) && d > 0.0) durMs = Math.round(d);
                        }
                        if (!directMod.isEmpty()) {
                            String prevSrc = activeDirectModuleSource;
                            double durSec = durMs / 1000.0;
                            if ("ok".equals(outcome) || "success".equals(outcome)) {
                                recordSkillSuccess(directMod, durMs);
                                taskQueue.recordDirectModuleHistory(directMod, prevSrc, "ok", durSec, false);
                            } else if ("code".equals(outcome) || "timeout".equals(outcome) || "stall".equals(outcome) || "env".equals(outcome)) {
                                recordSkillFailure(directMod, outcome, reason);
                                taskQueue.recordDirectModuleHistory(directMod, prevSrc, outcome, durSec, false);
                            }
                        }
                    }
                    clearTransientGoalParams(true);
                    activeDirectModuleSource = "self";
                    activeBranchName = "kernel/idle";
                    passiveBranch = true;
                    return true;
                }
            });
            ScriptableObject.putProperty(scopeRef, "__recordDirectModuleHistory", new BaseFunction() {
                @Override
                public Object call(Context innerCx, Scriptable scope, Scriptable thisObj, Object[] args) {
                    if (args.length < 2 || args[0] == null || args[1] == null) return false;
                    String mod = normalizeModuleId(Context.toString(args[0]));
                    String outcome = Context.toString(args[1]).trim().toLowerCase(Locale.ROOT);
                    long durMs = 0L;
                    if (args.length >= 3 && args[2] != null) {
                        double d = Context.toNumber(args[2]);
                        if (Double.isFinite(d) && d > 0.0) durMs = Math.round(d);
                    }
                    boolean isRepeat = args.length >= 4 && Context.toBoolean(args[3]);
                    taskQueue.recordDirectModuleHistory(mod, activeDirectModuleSource, outcome, durMs / 1000.0, isRepeat);
                    return true;
                }
            });
            ScriptableObject.putProperty(scopeRef, "__recordSkillOutcome", new BaseFunction() {
                @Override
                public Object call(Context innerCx, Scriptable scope, Scriptable thisObj, Object[] args) {
                    if (args.length < 2 || args[0] == null || args[1] == null) return false;
                    String mod = normalizeModuleId(Context.toString(args[0]));
                    String outcome = Context.toString(args[1]).trim().toLowerCase(Locale.ROOT);
                    String reason = (args.length >= 3 && args[2] != null) ? Context.toString(args[2]) : "";
                    long durMs = 0L;
                    if (args.length >= 4 && args[3] != null) {
                        double d = Context.toNumber(args[3]);
                        if (Double.isFinite(d) && d > 0.0) durMs = Math.round(d);
                    }
                    if (mod.isEmpty()) return false;
                    long now = System.currentTimeMillis();
                    String tKey = mod + "|" + outcome;
                    Long lastAt = repeatedOutcomeThrottleMs.get(tKey);
                    if (lastAt != null && (now - lastAt) < 5_000L) {
                        return false;
                    }
                    if (repeatedOutcomeThrottleMs.size() > 128) {
                        repeatedOutcomeThrottleMs.clear();
                    }
                    repeatedOutcomeThrottleMs.put(tKey, now);
                    if ("ok".equals(outcome) || "success".equals(outcome)) {
                        recordSkillSuccess(mod, durMs);
                    } else if ("code".equals(outcome) || "timeout".equals(outcome) || "stall".equals(outcome) || "env".equals(outcome)) {
                        recordSkillFailure(mod, outcome, reason);
                    }
                    return true;
                }
            });
        }
    }

    private JsonObject rebuildRuntimeLocked() {
        Map<String, Long> scannedMtimes = scanAllModuleMtimes();
        String targetBehavior = this.activeBehaviorName;
        String targetInline = this.inlineScriptOverride;

        Map<String, Object> localModuleCache = new ConcurrentHashMap<>();
        Set<String> loadedModules = ConcurrentHashMap.newKeySet();
        Map<String, Set<String>> reverseDeps = new ConcurrentHashMap<>();
        Set<String> loadingStack = new HashSet<>();
        Scriptable newScope = null;
        Object newRootNode = null;
        Object newCognitionNode = null;
        Function newWrapFn = null;
        Scriptable newContextMod = null;
        String newCompileError = null;
        String newCogCompileError = null;

        try (Context cx = JsSandboxRuntime.enterSafeContext(COMPILE_BUDGET_MS)) {
            newScope = cx.initSafeStandardObjects();
            JsSandboxRuntime.installMemoryGuards(cx, newScope);
            final Scriptable scopeRef = newScope;

            bindHostFunctions(scopeRef, localModuleCache, loadedModules, reverseDeps, false);

            Object ctxMod = loadModule(cx, scopeRef, localModuleCache, loadedModules, reverseDeps, loadingStack, "core/context");
            if (ctxMod instanceof Scriptable sc) {
                Object wrapProp = ScriptableObject.getProperty(sc, "wrap");
                if (wrapProp instanceof Function wf) {
                    newContextMod = sc;
                    newWrapFn = wf;
                }
            }

            try {
                if (targetInline != null && !targetInline.isBlank()) {
                    newRootNode = evaluateCommonJsModule(cx, scopeRef, "inline_custom_tree.js", targetInline);
                } else {
                    newRootNode = loadModule(cx, scopeRef, localModuleCache, loadedModules, reverseDeps, loadingStack, targetBehavior);
                    if ("behaviors/kernel".equals(targetBehavior)
                            && Files.exists(workspaceDir.resolve("behaviors/body_reflexes.js"))) {
                        try {
                            loadModule(cx, scopeRef, localModuleCache, loadedModules, reverseDeps, loadingStack, "behaviors/body_reflexes");
                        } catch (Throwable ignored) {
                        }
                    }
                }
            } catch (Throwable e) {
                newCompileError = e.getMessage() != null ? e.getMessage() : e.toString();
                Constants.LOG.warn("Failed to compile JS behavior '{}': {}", targetBehavior, newCompileError);
            }

            if (Files.exists(workspaceDir.resolve("cognition/pipeline.js"))) {
                try {
                    newCognitionNode = loadModule(cx, scopeRef, localModuleCache, loadedModules, reverseDeps, loadingStack, "cognition/pipeline");
                } catch (Throwable ce) {
                    newCogCompileError = ce.getMessage() != null ? ce.getMessage() : ce.toString();
                    Constants.LOG.warn("Failed compiling cognition/pipeline.js: {}", newCogCompileError);
                }
            }
        } catch (Throwable e) {
            newCompileError = e.getMessage() != null ? e.getMessage() : e.toString();
            Constants.LOG.warn("Failed to initialize JS runtime for '{}': {}", targetBehavior, newCompileError);
        }

        if (newCompileError != null && this.activeRuntime != null && this.activeRuntime.compileError == null) {
            this.moduleMtimes.clear();
            this.moduleMtimes.putAll(scannedMtimes);
            JsonObject status = getStatusJson();
            status.addProperty("ok", false);
            status.addProperty("last_error", newCompileError);
            status.addProperty("preserved_live_runtime", true);
            return status;
        }

        this.activeRuntime = new CompiledRuntime(
                newScope, newRootNode, newCognitionNode, newWrapFn, newContextMod,
                localModuleCache, loadedModules, reverseDeps, newCompileError, newCogCompileError
        );
        this.moduleMtimes.clear();
        this.moduleMtimes.putAll(scannedMtimes);
        invalidateSkillCatalogCache();
        resetCircuitBreaker();
        this.lastCognitionRuntimeError = null;

        return getStatusJson();
    }

    public JsonObject getStatusJson() {
        CompiledRuntime rt = this.activeRuntime;
        String effectiveErr = lastRuntimeError != null ? lastRuntimeError : (rt != null ? rt.compileError : null);
        String effectiveCogErr = lastCognitionRuntimeError != null
                ? lastCognitionRuntimeError
                : (rt != null ? rt.cognitionCompileError : null);

        JsonObject obj = new JsonObject();
        obj.addProperty("ok", effectiveErr == null);
        obj.addProperty("brain_enabled", config.isBrainEnabled());
        obj.addProperty("brain_profile", config.getBrainProfile());
        obj.addProperty("active_behavior", activeBehaviorName);
        obj.addProperty("active_branch", activeBranchName);
        obj.addProperty("last_tick_status", lastStatus);
        obj.addProperty("last_tick_ms", lastTickMs);
        obj.addProperty("task_queue_size", getTaskQueueSize());
        obj.add("task_queue", getTaskQueueJson());
        obj.addProperty("workspace_dir", workspaceDir.toAbsolutePath().toString());
        if (effectiveErr != null) {
            obj.addProperty("last_error", effectiveErr);
        }
        if (effectiveCogErr != null) {
            obj.addProperty("last_cognition_error", effectiveCogErr);
        }
        if (!divergedCoreFiles.isEmpty()) {
            JsonArray divArr = new JsonArray();
            for (String f : divergedCoreFiles) divArr.add(f);
            obj.add("diverged_core_files", divArr);
        }
        obj.add("available_motor", listJsModules("motor"));
        obj.add("available_cognition", listJsModules("cognition"));
        obj.add("available_mechanics", listJsModules("mechanics"));
        obj.add("available_skills", listJsModules("skills"));
        obj.add("available_behaviors", listJsModules("behaviors"));
        obj.add("available_projects", listJsModules("projects"));
        obj.add("available_queries", listJsModules("queries"));
        try {
            obj.add("active_params", JsonParser.parseString(activeParamsJson != null ? activeParamsJson : "{}"));
        } catch (Exception e) {
            obj.add("active_params", new JsonObject());
        }
        return obj;
    }

    /**
     * Compact status returned by mutation actions on {@code activate_behavior}
     * (omits verbose {@code available_*} arrays and host {@code workspace_dir}).
     */
    public JsonObject getCompactActionStatusJson() {
        CompiledRuntime rt = this.activeRuntime;
        String effectiveErr = lastRuntimeError != null ? lastRuntimeError : (rt != null ? rt.compileError : null);
        String effectiveCogErr = lastCognitionRuntimeError != null
                ? lastCognitionRuntimeError
                : (rt != null ? rt.cognitionCompileError : null);

        JsonObject obj = new JsonObject();
        obj.addProperty("ok", effectiveErr == null);
        obj.addProperty("brain_enabled", config.isBrainEnabled());
        obj.addProperty("brain_profile", config.getBrainProfile());
        obj.addProperty("active_behavior", activeBehaviorName);
        obj.addProperty("active_branch", activeBranchName);
        obj.addProperty("last_tick_status", lastStatus);
        obj.addProperty("last_tick_ms", lastTickMs);
        obj.addProperty("task_queue_size", getTaskQueueSize());
        obj.add("task_queue", getTaskQueueJson());
        if (effectiveErr != null) {
            obj.addProperty("last_error", effectiveErr);
        }
        if (effectiveCogErr != null) {
            obj.addProperty("last_cognition_error", effectiveCogErr);
        }
        if (!divergedCoreFiles.isEmpty()) {
            JsonArray divArr = new JsonArray();
            for (String f : divergedCoreFiles) divArr.add(f);
            obj.add("diverged_core_files", divArr);
        }
        return obj;
    }

    /**
     * Compact {@code brain} section for default {@code get_world_snapshot} (includes bounded {@code active_params}).
     */
    public JsonObject getCompactSnapshotBrainJson() {
        JsonObject obj = getCompactActionStatusJson();
        JsonObject ap = getActiveParamsObject();
        if (ap != null && ap.size() > 0) {
            String apStr = ap.toString();
            if (apStr.length() <= 1024) {
                obj.add("active_params", ap);
            } else {
                JsonObject compactAp = new JsonObject();
                compactAp.addProperty("truncated", true);
                compactAp.addProperty("bytes", apStr.length());
                if (ap.has("reflexes")) compactAp.add("reflexes", ap.get("reflexes"));
                if (ap.has("fallback")) compactAp.add("fallback", ap.get("fallback"));
                obj.add("active_params", compactAp);
            }
        }
        return obj;
    }

    public JsonArray buildLearnedSkillsCatalogJson() {
        JsonArray catalog = skillCatalogService.buildSkillCatalogJson();
        skillStatsService.overlayStatsOntoCatalog(catalog);
        return catalog;
    }

    public Set<String> getAvailableSkillIdsSnapshot() {
        return skillCatalogService.getAvailableSkillIdsSnapshot();
    }


    public JsonArray buildQueriesCatalogJson() {
        return skillCatalogService.buildQueriesCatalogJson();
    }

    public JsonObject executeReadOnlyQuery(
            Object bridgeLike,
            String moduleOrInlineJs,
            boolean isInline,
            JsonObject params,
            int timeoutMs
    ) {
        int budgetMs = Math.max(25, Math.min(150, timeoutMs <= 0 ? 100 : timeoutMs));
        long startNs = System.nanoTime();
        String label = isInline ? "inline_query" : normalizeModuleId(moduleOrInlineJs);

        try (Context cx = JsSandboxRuntime.enterExplicitContext(budgetMs, startNs)) {
            Scriptable queryScope = cx.initSafeStandardObjects();
            JsSandboxRuntime.installMemoryGuards(cx, queryScope);
            Map<String, Object> queryModuleCache = new HashMap<>();
            Set<String> queryLoadingStack = new HashSet<>();

            ScriptableObject.putProperty(queryScope, "require", new BaseFunction() {
                @Override
                public Object call(Context innerCx, Scriptable scope, Scriptable thisObj, Object[] args) {
                    if (args.length == 0 || args[0] == null) {
                        throw Context.reportRuntimeError("require() expects a module path");
                    }
                    return loadQueryModule(innerCx, queryScope, queryModuleCache, queryLoadingStack, Context.toString(args[0]));
                }
            });
            ScriptableObject.putProperty(queryScope, "__recordActiveBranch", new BaseFunction() {
                @Override
                public Object call(Context innerCx, Scriptable scope, Scriptable thisObj, Object[] args) {
                    return null;
                }
            });
            ScriptableObject.putProperty(queryScope, "__listSkillModules", new BaseFunction() {
                @Override
                public Object call(Context innerCx, Scriptable scope, Scriptable thisObj, Object[] args) {
                    return COMPACT_GSON.toJson(listJsModules("skills"));
                }
            });
            ScriptableObject.putProperty(queryScope, "__listQueryModules", new BaseFunction() {
                @Override
                public Object call(Context innerCx, Scriptable scope, Scriptable thisObj, Object[] args) {
                    return COMPACT_GSON.toJson(listJsModules("queries"));
                }
            });
            ScriptableObject.putProperty(queryScope, "__queuePeek", new BaseFunction() {
                @Override
                public Object call(Context innerCx, Scriptable scope, Scriptable thisObj, Object[] args) {
                    return taskQueue.peekJsonForJs();
                }
            });
            ScriptableObject.putProperty(queryScope, "__queueList", new BaseFunction() {
                @Override
                public Object call(Context innerCx, Scriptable scope, Scriptable thisObj, Object[] args) {
                    return taskQueue.listJsonForJs();
                }
            });
            ScriptableObject.putProperty(queryScope, "__queueSize", new BaseFunction() {
                @Override
                public Object call(Context innerCx, Scriptable scope, Scriptable thisObj, Object[] args) {
                    return taskQueue.size();
                }
            });

            Object qCtxMod = loadQueryModule(cx, queryScope, queryModuleCache, queryLoadingStack, "core/query_context");
            Object jsCtx;
            Object javaBridge = Context.javaToJS(bridgeLike, queryScope);
            if (qCtxMod instanceof Scriptable qCtxSc
                    && ScriptableObject.getProperty(qCtxSc, "wrap") instanceof Function wrapFn) {
                jsCtx = wrapFn.call(cx, queryScope, qCtxSc, new Object[]{javaBridge});
            } else {
                throw new IllegalStateException("Read-only query wrapper core/query_context unavailable");
            }

            Object parsedParams;
            String rawParams = (params != null && params.size() > 0) ? COMPACT_GSON.toJson(params) : "{}";
            Object jsonGlobal = ScriptableObject.getProperty(queryScope, "JSON");
            if (jsonGlobal instanceof Scriptable jObj
                    && ScriptableObject.getProperty(jObj, "parse") instanceof Function parseFn) {
                parsedParams = parseFn.call(cx, queryScope, jObj, new Object[]{rawParams});
            } else {
                parsedParams = cx.newObject(queryScope);
            }

            Object exported;
            if (isInline) {
                String code = moduleOrInlineJs == null ? "" : moduleOrInlineJs;
                if (!code.contains("module.exports") && !code.contains("exports.")) {
                    code = "module.exports = function(ctx, params) {\n" + code + "\n};";
                }
                exported = evaluateCommonJsModule(cx, queryScope, "inline_query.js", code);
            } else {
                if (!label.startsWith("queries/")) {
                    throw new IllegalArgumentException("Query module must start with 'queries/' (got: '" + label + "')");
                }
                exported = loadQueryModule(cx, queryScope, queryModuleCache, queryLoadingStack, label);
            }

            Object rawResult;
            if (exported instanceof Function fn) {
                rawResult = fn.call(cx, queryScope, queryScope, new Object[]{jsCtx, parsedParams});
            } else if (exported instanceof Scriptable sc) {
                Object runProp = ScriptableObject.getProperty(sc, "run");
                Object queryProp = ScriptableObject.getProperty(sc, "query");
                Object tickProp = ScriptableObject.getProperty(sc, "tick");
                if (runProp instanceof Function fn) {
                    rawResult = fn.call(cx, queryScope, sc, new Object[]{jsCtx, parsedParams});
                } else if (queryProp instanceof Function fn) {
                    rawResult = fn.call(cx, queryScope, sc, new Object[]{jsCtx, parsedParams});
                } else if (tickProp instanceof Function fn) {
                    rawResult = fn.call(cx, queryScope, sc, new Object[]{jsCtx, parsedParams});
                } else {
                    throw new IllegalArgumentException("Query module must export a function(ctx, params) or { run(ctx, params) }");
                }
            } else {
                throw new IllegalArgumentException("Query module must export a function(ctx, params) or { run(ctx, params) }");
            }

            long durationMs = (System.nanoTime() - startNs) / 1_000_000L;
            JsonElement jsonResult = JsSandboxRuntime.rhinoToJsonElement(rawResult, 0, new int[]{4096});
            String serialized = COMPACT_GSON.toJson(jsonResult);
            byte[] utf8 = serialized.getBytes(StandardCharsets.UTF_8);

            JsonObject out = new JsonObject();
            out.addProperty("ok", true);
            out.addProperty("module", label);
            out.addProperty("duration_ms", durationMs);
            if (utf8.length > MAX_QUERY_OUTPUT_BYTES) {
                out.addProperty("truncated", true);
                out.addProperty("original_bytes", utf8.length);
                out.addProperty("result_preview", JsSandboxRuntime.truncateUtf8(serialized, 11_000));
            } else {
                out.add("result", jsonResult);
            }
            return out;
        } catch (JsSandboxRuntime.QueryTimeoutError te) {
            long durationMs = (System.nanoTime() - startNs) / 1_000_000L;
            JsonObject out = new JsonObject();
            out.addProperty("ok", false);
            out.addProperty("timed_out", true);
            out.addProperty("module", label);
            out.addProperty("duration_ms", durationMs);
            out.addProperty("error", te.getMessage());
            return out;
        } catch (Throwable e) {
            long durationMs = (System.nanoTime() - startNs) / 1_000_000L;
            JsonObject out = new JsonObject();
            out.addProperty("ok", false);
            out.addProperty("timed_out", false);
            out.addProperty("module", label);
            out.addProperty("duration_ms", durationMs);
            out.addProperty("error", e.getMessage() != null ? e.getMessage() : e.toString());
            return out;
        }
    }

    private Object loadQueryModule(Context cx, Scriptable scope, Map<String, Object> moduleCache, Set<String> loadingStack, String rawId) {
        String id = normalizeModuleId(rawId);
        if (moduleCache.containsKey(id)) {
            return moduleCache.get(id);
        }
        if (!loadingStack.add(id)) {
            throw Context.reportRuntimeError("Circular require() detected in query: " + id);
        }
        try {
            if ("core/query_context".equals(id)) {
                Object qCtx = evaluateCommonJsModule(cx, scope, "core/query_context.js", JsCoreShims.CORE_QUERY_CONTEXT_JS);
                moduleCache.put(id, qCtx);
                return qCtx;
            }
            if (!id.startsWith("queries/")) {
                throw Context.reportRuntimeError("Read-only spatial queries may only require 'queries/*' (requested: " + id + ")");
            }
            Path queriesRoot = workspaceDir.normalize().resolve("queries");
            Path filePath = resolveSafeWorkspaceJsPath(id);
            if (filePath == null || !filePath.startsWith(queriesRoot) || filePath.equals(queriesRoot) || !Files.exists(filePath)) {
                throw Context.reportRuntimeError("Query module not found: " + id);
            }
            String source;
            try {
                source = Files.readString(filePath, StandardCharsets.UTF_8);
                moduleCodeHashes.put(id, SkillStatsService.shortCodeHash(source));
            } catch (IOException e) {
                throw Context.reportRuntimeError("Failed reading " + filePath + ": " + e.getMessage());
            }
            Object exported = evaluateCommonJsModule(cx, scope, id + ".js", source);
            moduleCache.put(id, exported);
            return exported;
        } finally {
            loadingStack.remove(id);
        }
    }


    private JsonArray listJsModules(String subFolder) {
        return skillCatalogService.listJsModules(subFolder);
    }

    private Object loadModule(Context cx, Scriptable scope, Map<String, Object> moduleCache,
                              Set<String> loadedModules, Map<String, Set<String>> reverseDeps,
                              Set<String> loadingStack, String rawId) {
        String id = normalizeModuleId(rawId);
        ArrayDeque<String> callerStack = activeModuleCallerStack.get();
        String caller = (callerStack != null && !callerStack.isEmpty()) ? callerStack.peekLast() : null;
        if (caller != null && !caller.equals(id) && reverseDeps != null
                && !"core/bt".equals(id) && !"core/context".equals(id) && !"core/coro".equals(id)) {
            reverseDeps.computeIfAbsent(id, k -> ConcurrentHashMap.newKeySet()).add(caller);
        }
        if (moduleCache.containsKey(id)) {
            if (loadedModules != null && !"core/bt".equals(id) && !"core/context".equals(id) && !"core/coro".equals(id)) {
                loadedModules.add(id);
            }
            return moduleCache.get(id);
        }
        if (!loadingStack.add(id)) {
            throw Context.reportRuntimeError("Circular require() detected: " + id);
        }
        boolean pushedCaller = false;
        boolean ownerStack = (callerStack == null);
        if (ownerStack) {
            callerStack = new ArrayDeque<>();
            activeModuleCallerStack.set(callerStack);
        }
        callerStack.addLast(id);
        pushedCaller = true;
        try {
            if ("core/bt".equals(id)) {
                Object core = evaluateCommonJsModule(cx, scope, "core/bt.js", JsCoreShims.CORE_BT_JS);
                moduleCache.put(id, core);
                return core;
            }
            if ("core/context".equals(id)) {
                Object ctxCore = evaluateCommonJsModule(cx, scope, "core/context.js", JsCoreShims.CORE_CONTEXT_JS);
                moduleCache.put(id, ctxCore);
                return ctxCore;
            }
            if ("core/coro".equals(id)) {
                Object coroCore = evaluateCommonJsModule(cx, scope, "core/coro.js", JsCoreShims.CORE_CORO_JS);
                moduleCache.put(id, coroCore);
                return coroCore;
            }

            Path filePath = resolveSafeWorkspaceJsPath(id);
            if (filePath == null || !Files.exists(filePath)) {
                throw Context.reportRuntimeError("JS module not found: " + id);
            }

            String source;
            try {
                source = Files.readString(filePath, StandardCharsets.UTF_8);
                moduleCodeHashes.put(id, SkillStatsService.shortCodeHash(source));
            } catch (IOException e) {
                throw Context.reportRuntimeError("Failed reading " + filePath + ": " + e.getMessage());
            }

            Object exported = evaluateCommonJsModule(cx, scope, id + ".js", source);
            moduleCache.put(id, exported);
            if (loadedModules != null) {
                loadedModules.add(id);
            }
            return exported;
        } finally {
            if (pushedCaller) {
                callerStack.pollLast();
            }
            if (ownerStack) {
                activeModuleCallerStack.remove();
            }
            loadingStack.remove(id);
        }
    }

    private Object evaluateCommonJsModule(Context cx, Scriptable scope, String sourceName, String code) {
        String safeCode = JsSandboxRuntime.normalizeConstLetOutsideStrings(code);
        String wrapped = "(function(require, module, exports, __recordActiveBranch) {\n" + safeCode + "\n})";

        Function moduleFn = (Function) cx.evaluateString(scope, wrapped, sourceName, 0, null);

        Scriptable moduleObj = cx.newObject(scope);
        Scriptable exportsObj = cx.newObject(scope);
        ScriptableObject.putProperty(moduleObj, "exports", exportsObj);

        Object reqProp = ScriptableObject.getProperty(scope, "require");
        Object recProp = ScriptableObject.getProperty(scope, "__recordActiveBranch");
        moduleFn.call(cx, scope, scope, new Object[]{reqProp, moduleObj, exportsObj, recProp});

        return ScriptableObject.getProperty(moduleObj, "exports");
    }

    private static Object invokeNodeTick(Context cx, Scriptable scope, Object node, Object jsCtx, Object paramsObj) {
        Object p = paramsObj != null ? paramsObj : cx.newObject(scope);
        if (node instanceof Function fn) {
            return fn.call(cx, scope, scope, new Object[]{jsCtx, p});
        }
        if (node instanceof Scriptable scriptable) {
            Object tickProp = ScriptableObject.getProperty(scriptable, "tick");
            if (tickProp instanceof Function tickFn) {
                return tickFn.call(cx, scope, scriptable, new Object[]{jsCtx, p});
            }
        }
        throw Context.reportRuntimeError("Behavior root must export a function or an object with tick(ctx, params)");
    }

    private static String normalizeModuleId(String raw) {
        if (raw == null) return "";
        String s = raw.trim().replace('\\', '/');
        while (s.startsWith("./")) s = s.substring(2);
        while (s.startsWith("/")) s = s.substring(1);
        if (s.endsWith(".js")) s = s.substring(0, s.length() - 3);
        return s;
    }

    private Map<String, Long> scanAllModuleMtimes() {
        return skillCatalogService.scanAllModuleMtimes();
    }
}
