package dev.minefriend.mcp;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import dev.minefriend.MineFriendRuntime;
import dev.minefriend.brain.BotHardwareBridge;
import dev.minefriend.brain.DefaultBrainLibrary;
import dev.minefriend.brain.JsBrainEngine;
import dev.minefriend.brain.SkillPackService;
import dev.minefriend.client.ClientBridge;
import dev.minefriend.config.MineFriendConfig;
import dev.minefriend.events.EventBusQueue;
import dev.minefriend.events.GameEvent;
import dev.minefriend.memory.AgentStateService;
import dev.minefriend.memory.AtomicFileStore;
import dev.minefriend.memory.WorldMapService;
import dev.minefriend.modded.ModdedInspectorService;
import dev.minefriend.server.CompanionInstance;
import dev.minefriend.server.CompanionServerPlayer;
import dev.minefriend.server.ServerCompanionManager;
import dev.minefriend.server.StateDiffTracker;
import dev.minefriend.skin.SkinWorkshopService;
import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/**
 * Handles world observation, spatial query, skin design, behavior queue control,
 * script/skill-pack CRUD, chat/gesture, and modded block/GUI inspection MCP tools.
 */
final class McpWorldAndScriptTools {
    private final MineFriendRuntime runtime;
    private final McpAuthAndSessionGuard guard;
    private final StateDiffTracker standaloneDiffTracker;
    private final ConcurrentHashMap<String, Semaphore> querySemaphores = new ConcurrentHashMap<>();

    McpWorldAndScriptTools(
            MineFriendRuntime runtime,
            McpAuthAndSessionGuard guard,
            StateDiffTracker standaloneDiffTracker
    ) {
        this.runtime = runtime;
        this.guard = guard;
        this.standaloneDiffTracker = standaloneDiffTracker;
    }

    private static final long RESYNC_COOLDOWN_MS = 5_000L;
    private static final Set<String> ALLOWED_SNAPSHOT_SECTIONS = Set.of(
            "core", "scene", "entities", "blocks", "bottleneck",
            "skills_index", "learned_skills", "queries", "voice", "map",
            "brain_full", "activity_full", "all"
    );
    private static final Set<String> DEFAULT_SNAPSHOT_SECTIONS = Set.of(
            "core", "scene", "entities", "blocks", "bottleneck",
            "skills_index", "voice", "map"
    );
    private static final int MAX_SNAPSHOT_SECTIONS = 16;
    private static final int DEFAULT_SNAPSHOT_ACTIVITY_CAP = 16;

    JsonObject callWaitForEvent(String sessionId, JsonObject args) throws Exception {
        guard.ensureRuntime();
        CompanionInstance comp = guard.resolveCompanion(sessionId, args, false, runtime.getActiveServer() == null);
        EventBusQueue eb = comp != null ? comp.getEventBus() : runtime.getEventBus();
        AgentStateService st = comp != null ? comp.getAgentState() : runtime.getAgentState();
        JsBrainEngine jb = comp != null ? comp.getJsBrain() : runtime.getJsBrain();
        StateDiffTracker dt = comp != null ? comp.getStateDiffTracker() : standaloneDiffTracker;

        MineFriendConfig rootCfg = runtime != null ? runtime.getConfig() : null;
        int maxWait = rootCfg != null ? rootCfg.getMcpMaxWaitSec() : 55;
        int pressureBytes = rootCfg != null ? rootCfg.getContextPressureBytes() : 180_000;
        int pressureWakeups = rootCfg != null ? rootCfg.getContextPressureWakeups() : 40;
        int requestedTimeoutSec = Math.max(1, McpAuthAndSessionGuard.intArg(args, "timeout_sec", 45));
        int timeoutSec = Math.min(maxWait, requestedTimeoutSec);
        String diffCursor = McpAuthAndSessionGuard.strArg(args, "diff_cursor", "default");
        boolean includeFull = McpAuthAndSessionGuard.boolArg(args, "include_full_snapshot", false);
        boolean includeAudio = McpAuthAndSessionGuard.boolArg(args, "include_audio", true);
        boolean resync = McpAuthAndSessionGuard.boolArg(args, "resync", false);
        Set<String> filter = new HashSet<>();
        if (args.has("event_types") && args.get("event_types").isJsonArray()) {
            for (JsonElement el : args.getAsJsonArray("event_types")) {
                if (el.isJsonPrimitive()) {
                    String t = el.getAsString().trim();
                    if (!t.isEmpty()) filter.add(t);
                }
            }
        }

        boolean immediateResync = resync && (dt == null || !dt.isResyncCooldownActive(diffCursor, RESYNC_COOLDOWN_MS));
        long waitTimeoutMs = immediateResync ? 0L : timeoutSec * 1000L;

        EventBusQueue.WaitBatchResult waitResult = null;
        if (comp != null) comp.enterWaitForEvent(diffCursor);
        try {
            waitResult = eb.waitForEventsBatchDetailed(diffCursor, waitTimeoutMs, filter);
        } finally {
            boolean supersededNow = waitResult != null && waitResult.superseded();
            boolean hadRealEvents = waitResult != null && !supersededNow && !waitResult.events().isEmpty();
            if (comp != null) comp.exitWaitForEvent(diffCursor, hadRealEvents, supersededNow);
        }
        boolean superseded = waitResult != null && waitResult.superseded();
        List<GameEvent> batch = waitResult != null ? waitResult.events() : List.of();
        boolean morePending = waitResult != null && waitResult.morePending();
        int droppedSinceLastWait = waitResult != null ? waitResult.droppedSinceLastWait() : 0;
        java.util.Map<String, Integer> filteredOutTypes = (waitResult != null && waitResult.filteredOutTypes() != null)
                ? waitResult.filteredOutTypes()
                : java.util.Map.of();
        if (superseded) {
            JsonObject supPayload = new JsonObject();
            if (comp != null) {
                supPayload.addProperty("companion", comp.getDisplayName());
            }
            supPayload.addProperty("superseded", true);
            supPayload.addProperty("timed_out", false);
            supPayload.addProperty("event_count", 0);
            supPayload.add("events", new JsonArray());
            return McpAuthAndSessionGuard.toolTextSuccess(supPayload);
        }
        int cursorEpoch;
        if (dt != null) {
            boolean doResync = resync && (immediateResync || !dt.hasBaseline(diffCursor));
            cursorEpoch = doResync ? dt.resyncCursor(diffCursor) : dt.getCursorEpoch(diffCursor);
        } else {
            cursorEpoch = 1;
        }
        boolean needsInitialFullContext = resync || (dt != null && !dt.hasBaseline(diffCursor));

        List<String> activities = eb.drainActivityLogForCursor(diffCursor);

        JsonObject payload = new JsonObject();
        if (comp != null) {
            payload.addProperty("companion", comp.getDisplayName());
        }
        payload.addProperty("timed_out", batch.isEmpty());
        payload.addProperty("event_count", batch.size());
        if (resync) {
            payload.addProperty("resynced", true);
            payload.addProperty("cursor_epoch", cursorEpoch);
            if (!immediateResync) {
                payload.addProperty("resync_cooldown_applied", true);
            }
        }
        if (morePending) {
            payload.addProperty("more_pending", true);
        }
        if (droppedSinceLastWait > 0) {
            payload.addProperty("dropped_since_last_wait", droppedSinceLastWait);
        }
        if (timeoutSec < requestedTimeoutSec) {
            payload.addProperty("effective_timeout_sec", timeoutSec);
        }
        if (!filteredOutTypes.isEmpty()) {
            JsonObject foObj = new JsonObject();
            for (var entry : filteredOutTypes.entrySet()) {
                foObj.addProperty(entry.getKey(), entry.getValue());
            }
            payload.add("filtered_out_types", foObj);
        }

        JsonArray eventsArr = new JsonArray();
        for (GameEvent ev : batch) {
            eventsArr.add(ev.toJson());
        }
        payload.add("events", eventsArr);

        JsonArray actArr = new JsonArray();
        int actStart = includeFull ? 0 : Math.max(0, activities.size() - 16);
        for (int i = actStart; i < activities.size(); i++) {
            actArr.add(activities.get(i));
        }

        JsonObject snap = null;
        boolean needSceneNow = includeFull || needsInitialFullContext || !batch.isEmpty();
        try {
            snap = runtime.buildCurrentWorldSnapshot(comp, 20, includeFull ? 8 : 0, needSceneNow);
        } catch (Throwable ignored) {
        }
        String sceneSig = "";
        if (snap != null && snap.has("_scene_sig") && snap.get("_scene_sig").isJsonPrimitive()) {
            sceneSig = snap.get("_scene_sig").getAsString();
            snap.remove("_scene_sig");
        }

        Set<String> learnedIds = McpAuthAndSessionGuard.extractLearnedSkillIds(jb);
        BotHardwareBridge.ActionTelemetrySnapshot actionTelemetry =
                (comp != null && comp.getHardwareBridge() != null)
                        ? comp.getHardwareBridge().snapshotActionTelemetry()
                        : null;
        JsonObject diff = dt.computeAndAdvance(
                diffCursor,
                snap,
                comp != null ? comp.getPresenceStatusJson() : null,
                jb != null ? jb.getActiveBehaviorName() : "",
                jb != null ? jb.getActiveBranchName() : "",
                st != null ? st.getActiveGoalText() : "",
                learnedIds,
                actionTelemetry,
                jb == null || jb.isBrainEnabled(),
                cursorEpoch
        );
        boolean hasDiffChanges = diff != null && diff.has("has_changes") && diff.get("has_changes").getAsBoolean();
        boolean firstSnapshot = diff != null && diff.has("first_snapshot") && diff.get("first_snapshot").getAsBoolean();
        boolean snapUnavailable = diff != null && diff.has("snapshot_unavailable") && diff.get("snapshot_unavailable").getAsBoolean();
        boolean hasActiveTaskMotion = diff != null && diff.has("motion") && diff.get("motion").isJsonObject()
                && diff.getAsJsonObject("motion").has("task_age_sec")
                && diff.getAsJsonObject("motion").get("task_age_sec").isJsonPrimitive()
                && diff.getAsJsonObject("motion").get("task_age_sec").getAsDouble() >= 0.05;
        boolean hasSignificantFiltered = false;
        for (String fk : filteredOutTypes.keySet()) {
            if (!"friend_action".equals(fk)) {
                hasSignificantFiltered = true;
                break;
            }
        }
        boolean cheapIdleTimeout = !includeFull && !resync && !needsInitialFullContext
                && batch.isEmpty() && !hasDiffChanges && actArr.isEmpty()
                && !morePending && droppedSinceLastWait == 0 && !hasSignificantFiltered
                && !firstSnapshot && !snapUnavailable && !hasActiveTaskMotion;
        if (cheapIdleTimeout) {
            JsonObject minimal = new JsonObject();
            if (comp != null) {
                minimal.addProperty("companion", comp.getDisplayName());
            }
            minimal.addProperty("timed_out", true);
            minimal.addProperty("has_changes", false);
            if (timeoutSec < requestedTimeoutSec) {
                minimal.addProperty("effective_timeout_sec", timeoutSec);
            }
            if (diff != null && diff.has("elapsed_sec")) {
                minimal.add("elapsed_sec", diff.get("elapsed_sec"));
            }
            payload = minimal;
        } else {
            // Attach passive Layer-1 friend_recent_actions (<=6 collapsed, <=24m, witnessed at capture time)
            // without ever breaking cheapIdleTimeout by itself.
            if (comp != null && comp.hasLivingCompanion() && runtime != null && dt != null) {
                var bot = comp.getCompanion();
                if (bot != null) {
                    long prevActionSeq = dt.getMaxFriendActionSeq(diffCursor);
                    var actSnap = runtime.getPlayerActionFeed().snapshotForCompanion(
                            bot.getUUID(),
                            bot.serverLevel().dimension().location().toString(),
                            bot.getX(), bot.getY(), bot.getZ(),
                            prevActionSeq, 30, 24.0, 6, null
                    );
                    if (!actSnap.entries().isEmpty() && diff != null) {
                        JsonArray fra = new JsonArray();
                        for (JsonObject eo : actSnap.entries()) fra.add(eo);
                        diff.add("friend_recent_actions", fra);
                        dt.advanceFriendActionSeq(diffCursor, cursorEpoch, actSnap.maxSeq());
                    }
                }
            }
            payload.add("recent_activity_log", actArr);
            payload.add("state_diff", diff);

            if (includeFull) {
                if (st != null) {
                    JsonObject fullB = guard.buildEnrichedBottleneck(st, jb, 10, extractActivePlayerNames(snap, batch));
                    payload.add("cognitive_bottleneck", fullB);
                    if (dt != null) {
                        recordBottleneckSentState(dt, diffCursor, cursorEpoch, fullB);
                        if (jb != null) {
                            JsonObject apObj = jb.getActiveParamsObject();
                            dt.recordSentHashes(diffCursor, cursorEpoch, null, apObj != null ? apObj.toString() : "{}");
                        }
                    }
                }
                if (dt != null && !sceneSig.isEmpty()) {
                    dt.recordSentSceneSig(diffCursor, cursorEpoch, sceneSig);
                    String secKey = extractSceneSectorKey(snap);
                    if (!secKey.isEmpty()) dt.recordSentSceneSectorKey(diffCursor, cursorEpoch, secKey);
                }
                if (snap != null) {
                    if (jb != null) {
                        snap.add("brain", jb.getStatusJson());
                    }
                    payload.add("world_snapshot", snap);
                }
            } else if (batch.isEmpty() && !needsInitialFullContext) {
                JsonObject statusSum = buildCompactStatusSummary(snap, comp, st, jb);
                String curSecKey = extractSceneSectorKey(snap);
                if (dt != null && !curSecKey.isEmpty() && !curSecKey.equals(dt.getLastSceneSectorKey(diffCursor))) {
                    var scRes = runtime.buildSceneOnMainThread(comp);
                    if (scRes != null) {
                        if (dt.shouldEmitScene(diffCursor, cursorEpoch, scRes.signature())) {
                            statusSum.add("scene", scRes.scene());
                        }
                        dt.recordSentSceneSectorKey(diffCursor, cursorEpoch, curSecKey);
                    }
                }
                payload.add("status_summary", statusSum);
            } else {
                if (st != null) {
                    payload.add("cognitive_bottleneck",
                            buildCompactBottleneck(st, jb, snap, batch, 6, dt, diffCursor, cursorEpoch));
                }
                boolean selfAppeared = diff != null && diff.has("self_appeared") && diff.get("self_appeared").getAsBoolean();
                payload.add("world_summary",
                        buildCompactWorldSummary(snap, sceneSig, jb, dt, diffCursor, cursorEpoch, needsInitialFullContext || selfAppeared));
            }
        }

        JsonArray content = new JsonArray();
        int audioBlockCount = 0;
        long audioBase64Bytes = 0L;
        if (includeAudio && !batch.isEmpty()) {
            java.util.List<GameEvent> audioEvents = new java.util.ArrayList<>();
            for (GameEvent ev : batch) {
                if (ev.hasAudio()) audioEvents.add(ev);
            }
            int audioStart = Math.max(0, audioEvents.size() - 2);
            for (int i = audioStart; i < audioEvents.size(); i++) {
                GameEvent ev = audioEvents.get(i);
                String b64 = ev.getAudioBase64();
                audioBlockCount++;
                audioBase64Bytes += b64 != null ? b64.length() : 0L;
                JsonObject audioBlock = new JsonObject();
                audioBlock.addProperty("type", "audio");
                audioBlock.addProperty("data", b64);
                audioBlock.addProperty("mimeType", ev.getAudioMimeType());
                content.add(audioBlock);
            }
        }
        String payloadText = McpAuthAndSessionGuard.GSON.toJson(payload);
        if (dt != null) {
            long textBytes = payloadText.getBytes(StandardCharsets.UTF_8).length;
            JsonObject pressure = dt.recordWaitDeliveryAndCheckPressure(
                    diffCursor, cursorEpoch, textBytes, audioBlockCount, audioBase64Bytes,
                    cheapIdleTimeout, pressureBytes, pressureWakeups
            );
            if (pressure != null) {
                payload.add("context_pressure", pressure);
                payloadText = McpAuthAndSessionGuard.GSON.toJson(payload);
            }
        }
        JsonObject textBlock = new JsonObject();
        textBlock.addProperty("type", "text");
        textBlock.addProperty("text", payloadText);
        content.add(textBlock);

        JsonObject res = new JsonObject();
        res.add("content", content);
        res.addProperty("isError", false);
        return res;
    }

    JsonObject callGetWorldSnapshot(String sessionId, JsonObject args) throws Exception {
        guard.ensureRuntime();
        CompanionInstance comp = guard.resolveCompanion(sessionId, args, false, true);
        AgentStateService st = comp != null ? comp.getAgentState() : runtime.getAgentState();
        JsBrainEngine jb = comp != null ? comp.getJsBrain() : runtime.getJsBrain();
        EventBusQueue eb = comp != null ? comp.getEventBus() : runtime.getEventBus();
        StateDiffTracker dt = comp != null ? comp.getStateDiffTracker() : standaloneDiffTracker;

        boolean hasExplicitSections = args.has("sections") && !args.get("sections").isJsonNull();
        Set<String> activeSections = new HashSet<>();
        if (hasExplicitSections) {
            if (!args.get("sections").isJsonArray()) {
                return McpAuthAndSessionGuard.toolError("sections must be an array of section names.");
            }
            JsonArray secArr = args.getAsJsonArray("sections");
            if (secArr.size() > MAX_SNAPSHOT_SECTIONS) {
                return McpAuthAndSessionGuard.toolError("sections cannot contain more than " + MAX_SNAPSHOT_SECTIONS + " items.");
            }
            for (JsonElement el : secArr) {
                if (el == null || !el.isJsonPrimitive()) {
                    return McpAuthAndSessionGuard.toolError("Each item in sections must be a string.");
                }
                String name = el.getAsString().trim().toLowerCase(java.util.Locale.ROOT);
                if (!ALLOWED_SNAPSHOT_SECTIONS.contains(name)) {
                    return McpAuthAndSessionGuard.toolError("Unknown snapshot section: '" + name + "'. Allowed: " + ALLOWED_SNAPSHOT_SECTIONS);
                }
                activeSections.add(name);
            }
            if (activeSections.isEmpty()) {
                activeSections.addAll(DEFAULT_SNAPSHOT_SECTIONS);
            }
        } else {
            activeSections.addAll(DEFAULT_SNAPSHOT_SECTIONS);
        }
        boolean wantAll = activeSections.contains("all");
        boolean wantsCore = wantAll || activeSections.contains("core");
        boolean wantsScene = wantAll || activeSections.contains("scene");
        boolean wantsEntities = wantAll || activeSections.contains("entities");
        boolean wantsBlocks = wantAll || activeSections.contains("blocks");
        boolean wantsBottleneck = wantAll || activeSections.contains("bottleneck");
        boolean wantsSkillsIndex = wantAll || activeSections.contains("skills_index");
        boolean wantsLearnedSkills = wantAll || activeSections.contains("learned_skills");
        boolean wantsQueries = wantAll || activeSections.contains("queries");
        boolean wantsVoice = wantAll || activeSections.contains("voice");
        boolean wantsMap = wantAll || activeSections.contains("map");
        boolean wantsBrainFull = wantAll || activeSections.contains("brain_full");
        boolean wantsActivityFull = wantAll || activeSections.contains("activity_full");

        String diffCursor = McpAuthAndSessionGuard.strArg(args, "diff_cursor", "").trim();
        boolean hasCursor = !diffCursor.isEmpty();
        boolean resync = hasCursor && McpAuthAndSessionGuard.boolArg(args, "resync", false);

        boolean needWorldBuild = wantsCore || wantsScene || wantsEntities || wantsBlocks;
        int entityRad = wantsEntities ? McpAuthAndSessionGuard.intArg(args, "entity_radius", 24) : 4;
        int blockRad = wantsBlocks ? McpAuthAndSessionGuard.intArg(args, "block_radius", 10) : 0;

        JsonObject snap = null;
        if (needWorldBuild) {
            snap = runtime.buildCurrentWorldSnapshot(comp, entityRad, blockRad, wantsScene);
        }
        if (snap == null) {
            snap = new JsonObject();
        }
        String sceneSig = "";
        if (snap.has("_scene_sig") && snap.get("_scene_sig").isJsonPrimitive()) {
            sceneSig = snap.get("_scene_sig").getAsString();
            snap.remove("_scene_sig");
        }
        boolean snapHadSelf = snap.has("self") && snap.get("self").isJsonObject();
        String preRemovedSectorKey = extractSceneSectorKey(snap);
        if (hasExplicitSections && !wantAll) {
            if (!wantsBlocks) snap.remove("notable_blocks");
            if (!wantsEntities) snap.remove("nearby_entities");
            if (!wantsScene) snap.remove("scene");
            if (!wantsCore) {
                snap.remove("self");
                snap.remove("friend");
                snap.remove("nearby_players");
                snap.remove("nearby_companions");
            }
        }

        if (jb != null && (wantsCore || wantsBrainFull)) {
            snap.add("brain", wantsBrainFull ? jb.getStatusJson() : jb.getCompactSnapshotBrainJson());
        }
        if (comp != null && wantsCore) {
            var oh = comp.resolveOverheadStatus(runtime.isCompanionSpeaking(comp));
            JsonObject ohJson = new JsonObject();
            ohJson.addProperty("kind", oh.kind());
            ohJson.addProperty("text", oh.text());
            snap.add("overhead_status", ohJson);
        }
        if (wantsVoice) {
            snap.add("voice", runtime.getVoiceStatusJson(comp));
        }
        if (wantsMap) {
            WorldMapService wm = comp != null ? comp.getWorldMap() : runtime.getWorldMap();
            if (wm != null) {
                snap.add("world_map_summary", wm.readSummaryJson());
            }
        }
        if (wantsQueries && jb != null) {
            snap.add("queries", jb.buildQueriesCatalogJson());
        }
        JsonObject emittedBottleneck = null;
        String emittedSkillsHash = null;
        if (st != null && wantsBottleneck) {
            int stmCap = wantAll ? 10 : 6;
            emittedBottleneck = st.buildCognitiveBottleneckJson(stmCap, extractNearbyPlayerNames(snap));
            if (wantsLearnedSkills && jb != null) {
                emittedBottleneck.add("learned_skills", jb.buildLearnedSkillsCatalogJson());
            } else if (wantsSkillsIndex && jb != null) {
                JsonArray idx = jb.buildCompactSkillsIndexJson();
                emittedBottleneck.add("skills_index", idx);
                emittedSkillsHash = idx.toString();
            }
            snap.add("cognitive_bottleneck", emittedBottleneck);
        } else if ((wantsLearnedSkills || wantsSkillsIndex) && jb != null) {
            if (wantsLearnedSkills) {
                snap.add("learned_skills", jb.buildLearnedSkillsCatalogJson());
            } else {
                JsonArray idx = jb.buildCompactSkillsIndexJson();
                snap.add("skills_index", idx);
                emittedSkillsHash = idx.toString();
            }
        }
        if (eb != null && (wantsCore || wantsActivityFull)) {
            JsonArray fullAct = eb.peekActivityLogJson();
            if (wantsActivityFull || fullAct == null || fullAct.size() <= DEFAULT_SNAPSHOT_ACTIVITY_CAP) {
                snap.add("recent_activity_log", fullAct != null ? fullAct : new JsonArray());
            } else {
                JsonArray capped = new JsonArray();
                int start = fullAct.size() - DEFAULT_SNAPSHOT_ACTIVITY_CAP;
                for (int i = start; i < fullAct.size(); i++) {
                    capped.add(fullAct.get(i));
                }
                snap.add("recent_activity_log", capped);
            }
        }

        int cursorEpoch = 0;
        if (hasCursor && dt != null) {
            cursorEpoch = resync ? dt.resyncCursor(diffCursor) : dt.getCursorEpoch(diffCursor);
            snap.addProperty("cursor_epoch", cursorEpoch);

            // Seed Baseline ONLY when core, entities, and live self are present
            if (wantsCore && wantsEntities && snapHadSelf) {
                Set<String> learnedIds = McpAuthAndSessionGuard.extractLearnedSkillIds(jb);
                BotHardwareBridge.ActionTelemetrySnapshot actionTelemetry =
                        (comp != null && comp.getHardwareBridge() != null)
                                ? comp.getHardwareBridge().snapshotActionTelemetry()
                                : null;
                dt.seedBaseline(
                        diffCursor,
                        cursorEpoch,
                        snap,
                        comp != null ? comp.getPresenceStatusJson() : null,
                        jb != null ? jb.getActiveBehaviorName() : "",
                        jb != null ? jb.getActiveBranchName() : "",
                        st != null ? st.getActiveGoalText() : "",
                        learnedIds,
                        actionTelemetry,
                        jb == null || jb.isBrainEnabled()
                );
            }
            if (wantsScene && !sceneSig.isEmpty()) {
                dt.recordSentSceneSig(diffCursor, cursorEpoch, sceneSig);
                if (!preRemovedSectorKey.isEmpty()) dt.recordSentSceneSectorKey(diffCursor, cursorEpoch, preRemovedSectorKey);
            }
            if (emittedBottleneck != null) {
                recordBottleneckSentState(dt, diffCursor, cursorEpoch, emittedBottleneck);
            }
            if (emittedSkillsHash != null) {
                dt.recordSentHashes(diffCursor, cursorEpoch, emittedSkillsHash, null);
            }
            if (jb != null && snap.has("brain") && snap.get("brain").isJsonObject()
                    && snap.getAsJsonObject("brain").has("active_params")) {
                JsonObject apObj = jb.getActiveParamsObject();
                dt.recordSentHashes(diffCursor, cursorEpoch, null, apObj != null ? apObj.toString() : "{}");
            }
        }

        String snapText = McpAuthAndSessionGuard.GSON.toJson(snap);
        if (hasCursor && dt != null) {
            dt.recordBytesOnly(diffCursor, cursorEpoch, snapText.getBytes(StandardCharsets.UTF_8).length);
        }
        JsonArray content = new JsonArray();
        JsonObject block = new JsonObject();
        block.addProperty("type", "text");
        block.addProperty("text", snapText);
        content.add(block);
        JsonObject res = new JsonObject();
        res.add("content", content);
        res.addProperty("isError", false);
        return res;
    }

    JsonObject callQueryWorld(String sessionId, JsonObject args) throws Exception {
        guard.ensureRuntime();
        CompanionInstance comp = guard.resolveCompanion(sessionId, args, false, true);
        JsBrainEngine jb = comp != null ? comp.getJsBrain() : runtime.getJsBrain();
        WorldMapService wm = comp != null ? comp.getWorldMap() : runtime.getWorldMap();
        if (jb == null) {
            return McpAuthAndSessionGuard.toolError("JS brain engine is not available.");
        }

        String action = McpAuthAndSessionGuard.strArg(args, "action", "list");
        if ("list".equals(action)) {
            JsonObject out = new JsonObject();
            out.addProperty("ok", true);
            out.add("queries", jb.buildQueriesCatalogJson());
            if (wm != null) {
                out.add("map_summary", wm.readSummaryJson());
            }
            return McpAuthAndSessionGuard.toolTextSuccess(out);
        }

        boolean isInline = "run_inline".equals(action);
        if (!isInline && !"run_module".equals(action)) {
            return McpAuthAndSessionGuard.toolError("Unsupported query_world action: " + action);
        }

        final String modOrCode;
        if (isInline) {
            String rawJs = McpAuthAndSessionGuard.strArg(args, "inline_js", "");
            if (rawJs.isBlank()) {
                return McpAuthAndSessionGuard.toolError("inline_js is required for action='run_inline'.");
            }
            modOrCode = rawJs;
        } else {
            String rawMod = McpAuthAndSessionGuard.strArg(args, "module", "");
            if (rawMod.isBlank()) {
                return McpAuthAndSessionGuard.toolError("module is required for action='run_module'.");
            }
            String norm = rawMod.trim().replace('\\', '/');
            while (norm.startsWith("/")) norm = norm.substring(1);
            if (!norm.startsWith("queries/")) {
                norm = "queries/" + norm;
            }
            Path base = (comp != null ? comp.getWorkspaceDir() : runtime.getConfig().getBaseDir()).normalize();
            McpAuthAndSessionGuard.resolveSafeScriptPath(base, norm);
            modOrCode = norm;
        }

        JsonObject queryParams = args.has("params") && args.get("params").isJsonObject()
                ? args.getAsJsonObject("params")
                : new JsonObject();
        int timeoutMs = McpAuthAndSessionGuard.intArg(args, "timeout_ms", 100);

        String semKey = comp != null ? comp.getKey() : "_standalone";
        Semaphore sem = querySemaphores.computeIfAbsent(semKey, k -> new Semaphore(1));
        if (!sem.tryAcquire()) {
            return McpAuthAndSessionGuard.toolError("Companion is already executing a spatial query (busy). Retry shortly.");
        }
        try {
            MinecraftServer srv = runtime.getActiveServer();
            if (srv != null) {
                if (comp == null || !comp.hasLivingCompanion()) {
                    return McpAuthAndSessionGuard.toolError("Companion must be alive in the world to run spatial queries.");
                }
                JsonObject res = runtime.callOnServerThread(srv, () -> {
                    CompanionServerPlayer bot = comp.getCompanion();
                    if (bot == null || bot.isRemoved()) {
                        throw new IllegalStateException("Companion entity is not alive.");
                    }
                    ServerPlayer human = ServerCompanionManager.findHumanFriend(srv, comp.getConfig());
                    BotHardwareBridge qView = comp.getHardwareBridge().createReadOnlyQueryView(bot, bot.serverLevel(), human, true);
                    return jb.executeReadOnlyQuery(qView, modOrCode, isInline, queryParams, timeoutMs);
                }, 3000L);
                return McpAuthAndSessionGuard.toolTextSuccess(res);
            }

            ClientBridge cb = runtime.getClientBridge();
            if (cb == null) {
                return McpAuthAndSessionGuard.toolError("World query requires an active local server or standalone client.");
            }
            JsonObject res = cb.executeStandaloneQuery(runtime, jb, modOrCode, isInline, queryParams, timeoutMs);
            return McpAuthAndSessionGuard.toolTextSuccess(res);
        } finally {
            sem.release();
        }
    }

    JsonObject callDesignSkin(String sessionId, JsonObject args) throws Exception {
        guard.ensureRuntime();
        String action = McpAuthAndSessionGuard.strArg(args, "action", "compose");
        MineFriendConfig rootCfg = runtime.getConfig();
        boolean authEnforced = rootCfg != null && rootCfg.isAuthEnforced();
        CompanionInstance existing = guard.resolveCompanion(sessionId, args, false, !authEnforced);
        String name = McpAuthAndSessionGuard.strArg(args, "companion_name",
                McpAuthAndSessionGuard.strArg(args, "companion", "")).trim();
        if (name.isBlank() && existing != null) {
            name = existing.getDisplayName();
        }
        if (name.isBlank()) {
            return McpAuthAndSessionGuard.toolError("companion_name is required for design_skin.");
        }
        if (authEnforced) {
            if (existing == null) {
                throw new SecurityException("Authentication required to update companion skin.");
            }
            String clamped = name.length() > 16 ? name.substring(0, 16) : name;
            String reqKey = ServerCompanionManager.normalizeKey(clamped);
            if (!reqKey.equals(existing.getKey())) {
                throw new SecurityException("Authenticated companion '" + existing.getDisplayName()
                        + "' cannot modify skin for '" + name + "'.");
            }
        }
        boolean slim = McpAuthAndSessionGuard.boolArg(args, "slim_arms", false);
        if (existing != null) {
            existing.getConfig().setLastIdentity(name, slim);
        }

        Path saved = switch (action) {
            case "compose" -> SkinWorkshopService.composeProceduralSkin(name, slim, args);
            case "from_png_base64" -> SkinWorkshopService.saveRawPngSkin(name, slim,
                    McpAuthAndSessionGuard.strArg(args, "png_base64", ""));
            default -> throw new IllegalArgumentException("Unsupported design_skin action: " + action);
        };

        JsonObject out = new JsonObject();
        out.addProperty("ok", true);
        out.addProperty("companion_name", name);
        out.addProperty("slim_arms", slim);
        out.addProperty("skin_png_path", saved.toAbsolutePath().toString());
        return McpAuthAndSessionGuard.toolTextSuccess(out);
    }

    JsonObject callActivateBehavior(String sessionId, JsonObject args) {
        guard.ensureRuntime();
        CompanionInstance comp = guard.resolveCompanion(sessionId, args, false, true);
        AgentStateService st = comp != null ? comp.getAgentState() : runtime.getAgentState();
        JsBrainEngine jb = comp != null ? comp.getJsBrain() : runtime.getJsBrain();
        if (jb == null) {
            return McpAuthAndSessionGuard.toolError("JS brain engine is not available.");
        }

        String action = McpAuthAndSessionGuard.strArg(args, "action", "status");
        if (!jb.isBrainEnabled() && ("switch_module".equals(action)
                || "set_params".equals(action)
                || "enqueue".equals(action)
                || "replace_queue".equals(action)
                || "run_inline".equals(action))) {
            return McpAuthAndSessionGuard.toolError(
                    "Brain is paused (brain_paused / !mf pause). Call activate_behavior(action='resume') explicitly to unpause.");
        }
        if (comp != null && args.has("status_label") && !args.get("status_label").isJsonNull()) {
            comp.setCustomStatus(args.get("status_label").getAsString(), McpAuthAndSessionGuard.intArg(args, "status_ttl_sec", 30));
        }
        JsonObject behParams = args.has("params") && args.get("params").isJsonObject()
                ? args.getAsJsonObject("params") : null;
        Path compWs = comp != null ? comp.getWorkspaceDir() : runtime.getConfig().getBaseDir();
        return switch (action) {
            case "status" -> McpAuthAndSessionGuard.toolTextSuccess(jb.getStatusJson());
            case "switch_module" -> {
                String fallbackMod = Files.exists(compWs.resolve("behaviors/kernel.js"))
                        ? "behaviors/kernel" : "behaviors/universal_agent";
                String mod = McpAuthAndSessionGuard.strArg(args, "module", fallbackMod);
                JsonObject actRes = jb.activateBehavior(mod, false, behParams);
                if (!actRes.has("preserved_live_runtime") || !actRes.get("preserved_live_runtime").getAsBoolean()) {
                    String srcArg = args.has("source") && args.get("source").isJsonPrimitive()
                            ? args.get("source").getAsString()
                            : "self";
                    jb.setActiveDirectModuleSource(srcArg);
                    syncIntentionIfProvided(st, args, mod, behParams);
                }
                yield McpAuthAndSessionGuard.toolTextSuccess(actRes);
            }
            case "set_params" -> {
                String intentId = McpAuthAndSessionGuard.strArg(args, "intention_id", "");
                String goalText = McpAuthAndSessionGuard.strArg(args, "goal_text", "");
                String promise = McpAuthAndSessionGuard.strArg(args, "promise", "");
                JsonObject expectedDelta = args.has("expected_delta") && args.get("expected_delta").isJsonObject()
                        ? args.getAsJsonObject("expected_delta") : null;
                boolean hasTransientParams = false;
                if (behParams != null) {
                    for (String k : behParams.keySet()) {
                        if (!"reflexes".equals(k) && !"fallback".equals(k) && !"fallbackParams".equals(k)) {
                            hasTransientParams = true;
                            break;
                        }
                    }
                }
                if (st != null && (!intentId.isBlank() || !goalText.isBlank() || !promise.isBlank()
                        || expectedDelta != null || hasTransientParams)) {
                    st.patchIntentionParams(
                            behParams != null ? behParams : new JsonObject(),
                            intentId,
                            goalText,
                            expectedDelta,
                            promise
                    );
                }
                if (args.has("source") && args.get("source").isJsonPrimitive()) {
                    jb.setActiveDirectModuleSource(args.get("source").getAsString());
                }
                yield McpAuthAndSessionGuard.toolTextSuccess(jb.setActiveParams(behParams));
            }
            case "enqueue" -> {
                String mod = McpAuthAndSessionGuard.strArg(args, "module", "").trim();
                if (mod.isBlank()) yield McpAuthAndSessionGuard.toolError("module is required for action='enqueue'");
                JsonObject taskObj = new JsonObject();
                taskObj.addProperty("module", mod);
                if (behParams != null) taskObj.add("params", behParams);
                String label = McpAuthAndSessionGuard.strArg(args, "goal_text",
                        McpAuthAndSessionGuard.strArg(args, "status_label", ""));
                if (!label.isBlank()) taskObj.addProperty("label", label);
                if (args.has("intention_id") && args.get("intention_id").isJsonPrimitive()
                        && !args.get("intention_id").getAsString().isBlank()) {
                    taskObj.add("id", args.get("intention_id"));
                }
                if (args.has("priority") && args.get("priority").isJsonPrimitive()) {
                    taskObj.add("priority", args.get("priority"));
                }
                if (args.has("source") && args.get("source").isJsonPrimitive()) {
                    taskObj.add("source", args.get("source"));
                }
                if (args.has("interruptible") && args.get("interruptible").isJsonPrimitive()) {
                    taskObj.add("interruptible", args.get("interruptible"));
                }
                boolean front = McpAuthAndSessionGuard.boolArg(args, "front", false);
                ensureKernelActiveForQueue(compWs, jb);
                JsonObject enqRes = jb.enqueueTask(taskObj, front);
                JsonObject qHead = jb.getTaskQueueHeadSummary();
                String enqId = McpAuthAndSessionGuard.strArg(enqRes, "enqueued_task_id", "");
                String headId = qHead != null ? McpAuthAndSessionGuard.strArg(qHead, "id", "") : "";
                if (!enqId.isEmpty() && enqId.equals(headId)) {
                    syncIntentionIfProvided(st, args, mod, behParams);
                }
                yield McpAuthAndSessionGuard.toolTextSuccess(enqRes);
            }
            case "replace_queue" -> {
                JsonArray tasksArr = args.has("tasks") && args.get("tasks").isJsonArray()
                        ? args.getAsJsonArray("tasks") : new JsonArray();
                ensureKernelActiveForQueue(compWs, jb);
                JsonObject queueStatus = jb.replaceTaskQueue(tasksArr);
                if (tasksArr.size() > 0 && tasksArr.get(0).isJsonObject()) {
                    JsonObject first = tasksArr.get(0).getAsJsonObject();
                    String firstMod = McpAuthAndSessionGuard.strArg(first, "module", "");
                    JsonObject firstParams = first.has("params") && first.get("params").isJsonObject()
                            ? first.getAsJsonObject("params") : null;
                    if (!firstMod.isBlank()) {
                        syncIntentionIfProvided(st, args, firstMod, firstParams);
                    }
                }
                yield McpAuthAndSessionGuard.toolTextSuccess(queueStatus);
            }
            case "clear_queue" -> McpAuthAndSessionGuard.toolTextSuccess(jb.clearTaskQueue());
            case "run_inline" -> {
                String js = McpAuthAndSessionGuard.strArg(args, "inline_js", "");
                if (js.isBlank()) yield McpAuthAndSessionGuard.toolError("inline_js is required for action='run_inline'");
                JsonObject actRes = jb.activateBehavior(js, true, behParams);
                if (!actRes.has("preserved_live_runtime") || !actRes.get("preserved_live_runtime").getAsBoolean()) {
                    syncIntentionIfProvided(st, args, "inline_custom_tree", behParams);
                }
                yield McpAuthAndSessionGuard.toolTextSuccess(actRes);
            }
            case "pause" -> {
                if (comp != null) {
                    yield McpAuthAndSessionGuard.toolTextSuccess(comp.setBrainPaused(true, "mcp", "agent"));
                }
                boolean wasEnabled = jb.isBrainEnabled();
                JsonObject pRes = jb.setPaused(true);
                if (wasEnabled && runtime.getEventBus() != null) {
                    JsonObject evData = new JsonObject();
                    evData.addProperty("source", "mcp");
                    evData.addProperty("actor", "agent");
                    runtime.getEventBus().publish("brain_paused", "agent paused companion (mcp)", evData);
                }
                yield McpAuthAndSessionGuard.toolTextSuccess(pRes);
            }
            case "resume" -> {
                if (comp != null) {
                    yield McpAuthAndSessionGuard.toolTextSuccess(comp.setBrainPaused(false, "mcp", "agent"));
                }
                boolean wasEnabled = jb.isBrainEnabled();
                JsonObject rRes = jb.setPaused(false);
                if (!wasEnabled && runtime.getEventBus() != null) {
                    JsonObject evData = new JsonObject();
                    evData.addProperty("source", "mcp");
                    evData.addProperty("actor", "agent");
                    runtime.getEventBus().publish("brain_resumed", "agent resumed companion (mcp)", evData);
                }
                yield McpAuthAndSessionGuard.toolTextSuccess(rRes);
            }
            default -> McpAuthAndSessionGuard.toolError("Unsupported activate_behavior action: " + action);
        };
    }

    private static void ensureKernelActiveForQueue(Path compWs, JsBrainEngine jb) {
        if (jb != null && !"behaviors/kernel".equals(jb.getActiveBehaviorName())
                && compWs != null && Files.exists(compWs.resolve("behaviors/kernel.js"))) {
            JsonObject existingParams = null;
            try {
                existingParams = jb.getActiveParamsObject();
            } catch (Exception ignored) {
            }
            jb.activateBehavior("behaviors/kernel", false, existingParams);
        }
    }

    private static void syncIntentionIfProvided(AgentStateService st, JsonObject args, String behaviorModule, JsonObject behParams) {
        if (st == null) return;
        String goalText = McpAuthAndSessionGuard.strArg(args, "goal_text", "");
        String promise = McpAuthAndSessionGuard.strArg(args, "promise", "");
        String intentId = McpAuthAndSessionGuard.strArg(args, "intention_id", "");
        JsonObject expectedDelta = args.has("expected_delta") && args.get("expected_delta").isJsonObject()
                ? args.getAsJsonObject("expected_delta") : null;
        if (!goalText.isBlank() || expectedDelta != null || !promise.isBlank() || (behParams != null && behParams.size() > 0)) {
            st.setIntentionFromMcp(intentId, goalText, behaviorModule, expectedDelta, promise, behParams);
        }
    }

    JsonObject callManageScripts(String sessionId, JsonObject args) throws IOException {
        guard.ensureRuntime();
        CompanionInstance comp = guard.resolveCompanion(sessionId, args, false, true);
        String action = McpAuthAndSessionGuard.strArg(args, "action", "list");

        if ("read_dts".equals(action)) {
            Path base = (comp != null ? comp.getWorkspaceDir() : runtime.getConfig().getBaseDir()).normalize();
            Path dts = base.resolve("api/minefriend.d.ts");
            JsonObject res = new JsonObject();
            res.addProperty("path", Files.exists(dts) ? dts.toAbsolutePath().toString() : "bundled:/default_brain/api/minefriend.d.ts");
            String content = Files.exists(dts)
                    ? Files.readString(dts, StandardCharsets.UTF_8)
                    : DefaultBrainLibrary.readBundledResource("api/minefriend.d.ts");
            res.addProperty("content", content);
            return McpAuthAndSessionGuard.toolTextSuccess(res);
        }

        if ("list_packs".equals(action)) {
            Path base = (comp != null ? comp.getWorkspaceDir() : runtime.getConfig().getBaseDir()).normalize();
            Path externalPacksRoot = runtime.getConfig().getBaseDir().resolve("skill_packs");
            JsonObject res = new JsonObject();
            res.add("packs", SkillPackService.listAvailablePacksJson(externalPacksRoot));
            DefaultBrainLibrary.ManifestState manifest = DefaultBrainLibrary.readManifestState(base);
            JsonArray installed = new JsonArray();
            for (String p : manifest.installedPacks()) installed.add(p);
            res.add("installed_packs", installed);
            MineFriendConfig targetCfg = comp != null ? comp.getConfig() : runtime.getConfig();
            res.addProperty("brain_profile", targetCfg.getBrainProfile());
            return McpAuthAndSessionGuard.toolTextSuccess(res);
        }

        JsBrainEngine jb = comp != null ? comp.getJsBrain() : runtime.getJsBrain();
        if (jb == null || (comp == null && runtime.getActiveServer() != null)) {
            return McpAuthAndSessionGuard.toolError(
                    "No companion selected or JS brain unavailable. Authenticate or pass 'companion' before managing scripts.");
        }
        Path base = (comp != null ? comp.getWorkspaceDir() : runtime.getConfig().getBaseDir()).normalize();

        return switch (action) {
            case "list" -> {
                JsonObject out = jb.getStatusJson();
                out.add("catalog", jb.buildLearnedSkillsCatalogJson());
                yield McpAuthAndSessionGuard.toolTextSuccess(out);
            }
            case "reload" -> McpAuthAndSessionGuard.toolTextSuccess(jb.rebuildRuntime());
            case "sync_core" -> {
                try {
                    JsonObject syncRes = DefaultBrainLibrary.syncProtectedCoreFiles(base);
                    jb.refreshDivergedCoreFiles();
                    syncRes.add("brain", jb.rebuildRuntime());
                    yield McpAuthAndSessionGuard.toolTextSuccess(syncRes);
                } catch (SecurityException se) {
                    yield McpAuthAndSessionGuard.toolError(se.getMessage());
                }
            }
            case "read" -> {
                Path target = McpAuthAndSessionGuard.resolveSafeScriptPath(base, McpAuthAndSessionGuard.strArg(args, "module", ""));
                if (!Files.exists(target)) yield McpAuthAndSessionGuard.toolError("Script does not exist: " + target);
                JsonObject res = new JsonObject();
                res.addProperty("path", target.toAbsolutePath().toString());
                res.addProperty("code", Files.readString(target, StandardCharsets.UTF_8));
                yield McpAuthAndSessionGuard.toolTextSuccess(res);
            }
            case "write" -> {
                String modArg = McpAuthAndSessionGuard.strArg(args, "module", "");
                Path target = McpAuthAndSessionGuard.resolveSafeScriptPath(base, modArg);
                DefaultBrainLibrary.assertNoSymlinkEscape(base, target);
                String normMod = base.toAbsolutePath().normalize().relativize(target.toAbsolutePath().normalize()).toString().replace('\\', '/');
                if (DefaultBrainLibrary.isProtectedCoreRelPath(normMod)) {
                    yield McpAuthAndSessionGuard.toolError(
                            "Protected core file '" + normMod + "' cannot be modified via manage_scripts. Extend via reflexes, fallback, skills/*, or cognition/* hooks, or call action='sync_core' to restore defaults.");
                }
                boolean isQueryScript = normMod.startsWith("queries/");

                String code = McpAuthAndSessionGuard.strArg(args, "code", "");
                if (code.isBlank()) yield McpAuthAndSessionGuard.toolError("code cannot be empty for action='write'");
                var existingMeta = dev.minefriend.brain.JsSkillCatalogService.scanModuleSource(code);
                String summary = McpAuthAndSessionGuard.strArg(args, "summary", "").trim();
                String provides = McpAuthAndSessionGuard.strArg(args, "provides", "").trim();
                String paramsDoc = McpAuthAndSessionGuard.strArg(args, "params", "").trim();
                String tierDoc = McpAuthAndSessionGuard.strArg(args, "tier", "").trim();
                String limits = McpAuthAndSessionGuard.strArg(args, "limits", "").trim();
                StringBuilder finalCode = new StringBuilder();
                if (!summary.isEmpty() && existingMeta.summary.isEmpty() && existingMeta.querySummary.isEmpty()) {
                    finalCode.append(isQueryScript ? "// @query: " : "// @skill: ")
                            .append(summary.replace('\n', ' ')).append('\n');
                }
                if (!paramsDoc.isEmpty() && existingMeta.paramsHint.isEmpty()) {
                    finalCode.append("// @params: ").append(paramsDoc.replace('\n', ' ')).append('\n');
                }
                if (!provides.isEmpty() && existingMeta.provides.isEmpty()) {
                    finalCode.append("// @provides: ").append(provides.replace('\n', ' ')).append('\n');
                }
                if (!tierDoc.isEmpty() && existingMeta.tier.isEmpty()) {
                    finalCode.append("// @tier: ").append(tierDoc.replace('\n', ' ')).append('\n');
                }
                if (!limits.isEmpty() && existingMeta.limits.isEmpty()) {
                    finalCode.append("// @limits: ").append(limits.replace('\n', ' ')).append('\n');
                }
                finalCode.append(code);
                String finalSrc = finalCode.toString();

                // Enforce @params doc on runnable skills/* and projects/* (exempt @library, motor/*, mechanics/*, etc.)
                var parsedMeta = dev.minefriend.brain.JsSkillCatalogService.scanModuleSource(finalSrc);
                boolean isLibraryDoc = parsedMeta.isLibrary || "library".equalsIgnoreCase(parsedMeta.tier);
                boolean requiresParamsDoc = (normMod.startsWith("skills/") || normMod.startsWith("projects/")) && !isLibraryDoc;
                if (requiresParamsDoc && parsedMeta.paramsHint.isEmpty()) {
                    yield McpAuthAndSessionGuard.toolError(
                            "Missing // @params: header (or 'params' arg). Add '// @params: { ... }' (or '// @params: {}' if parameterless, or '// @library' for helper libraries).");
                }
                JsonArray warnings = new JsonArray();
                if (normMod.startsWith("mechanics/") && !isLibraryDoc && parsedMeta.paramsHint.isEmpty()) {
                    warnings.add("missing_params_doc");
                }

                String syntaxErr = jb.validateModuleSource(normMod, finalSrc);
                if (syntaxErr != null) {
                    yield McpAuthAndSessionGuard.toolError("Script syntax validation failed (file NOT written): " + syntaxErr);
                }
                if (McpAuthAndSessionGuard.boolArg(args, "dry_run", false)) {
                    JsonObject dryRes = new JsonObject();
                    dryRes.addProperty("ok", true);
                    dryRes.addProperty("dry_run", true);
                    dryRes.addProperty("valid", true);
                    dryRes.addProperty("module", normMod);
                    if (!warnings.isEmpty()) dryRes.add("warnings", warnings);
                    yield McpAuthAndSessionGuard.toolTextSuccess(dryRes);
                }
                if (comp != null) {
                    String statusLabel = McpAuthAndSessionGuard.strArg(args, "status_label", "").trim();
                    comp.markLearningSkill(!statusLabel.isEmpty() ? statusLabel : modArg, 8000L);
                }
                AtomicFileStore.writeUtf8Atomic(target, finalSrc);
                jb.onModuleSourceWritten(normMod, finalSrc);
                Path bak = target.resolveSibling(target.getFileName().toString() + ".bak");
                jb.invalidateSkillCatalogCache();
                JsonObject status = jb.reloadSingleOrValidateModule(normMod);
                status.addProperty("written_file", target.toAbsolutePath().toString());
                status.addProperty("has_backup", Files.exists(bak));
                if (!warnings.isEmpty()) status.add("warnings", warnings);
                yield McpAuthAndSessionGuard.toolTextSuccess(status);
            }
            case "revert" -> {
                String modArg = McpAuthAndSessionGuard.strArg(args, "module", "");
                Path target = McpAuthAndSessionGuard.resolveSafeScriptPath(base, modArg);
                DefaultBrainLibrary.assertNoSymlinkEscape(base, target);
                String normMod = base.toAbsolutePath().normalize().relativize(target.toAbsolutePath().normalize()).toString().replace('\\', '/');
                if (DefaultBrainLibrary.isProtectedCoreRelPath(normMod)) {
                    yield McpAuthAndSessionGuard.toolError(
                            "Protected core file '" + normMod + "' cannot be reverted via manage_scripts. Use action='sync_core'.");
                }
                Path bak = target.resolveSibling(target.getFileName().toString() + ".bak");
                if (!Files.exists(bak)) {
                    yield McpAuthAndSessionGuard.toolError("No backup (.bak) exists for module: " + modArg);
                }
                String bakSource = Files.readString(bak, StandardCharsets.UTF_8);
                String syntaxErr = jb.validateModuleSource(normMod, bakSource);
                if (syntaxErr != null) {
                    yield McpAuthAndSessionGuard.toolError("Backup validation failed (file NOT reverted): " + syntaxErr);
                }
                Files.copy(bak, target, StandardCopyOption.REPLACE_EXISTING);
                jb.onModuleSourceWritten(normMod, bakSource);
                jb.invalidateSkillCatalogCache();
                JsonObject status = jb.reloadSingleOrValidateModule(normMod);
                status.addProperty("reverted", true);
                status.addProperty("written_file", target.toAbsolutePath().toString());
                yield McpAuthAndSessionGuard.toolTextSuccess(status);
            }
            case "delete" -> {
                String rawModArg = McpAuthAndSessionGuard.strArg(args, "module", "");
                Path target = McpAuthAndSessionGuard.resolveSafeScriptPath(base, rawModArg);
                DefaultBrainLibrary.assertNoSymlinkEscape(base, target);
                String rawMod = base.toAbsolutePath().normalize().relativize(target.toAbsolutePath().normalize()).toString().replace('\\', '/');
                if (DefaultBrainLibrary.isProtectedCoreRelPath(rawMod)) {
                    yield McpAuthAndSessionGuard.toolError(
                            "Protected core file '" + rawMod + "' cannot be deleted via manage_scripts.");
                }
                if (!rawMod.startsWith("projects/") && !rawMod.startsWith("skills/")
                        && !rawMod.startsWith("queries/") && !rawMod.startsWith("behaviors/")) {
                    yield McpAuthAndSessionGuard.toolError("action='delete' is allowed only for 'projects/', 'skills/', 'queries/', or custom 'behaviors/' scripts.");
                }
                if (!Files.exists(target)) yield McpAuthAndSessionGuard.toolError("Script does not exist: " + target);
                String modId = rawMod.endsWith(".js") ? rawMod.substring(0, rawMod.length() - 3) : rawMod;
                Files.delete(target);
                jb.getSkillStatsService().removeModule(modId);
                jb.invalidateSkillCatalogCache();
                jb.pruneMissingReflexes(true);
                JsonObject status;
                if (rawMod.startsWith("queries/")) {
                    status = jb.getStatusJson();
                } else if (modId.equals(jb.getActiveBehaviorName())) {
                    String fallbackBeh = Files.exists(base.resolve("behaviors/kernel.js"))
                            ? "behaviors/kernel" : "behaviors/free_will";
                    status = jb.activateBehavior(fallbackBeh, false, null);
                } else {
                    status = jb.rebuildRuntime();
                }
                status.addProperty("deleted_file", target.toAbsolutePath().toString());
                yield McpAuthAndSessionGuard.toolTextSuccess(status);
            }
            case "install_pack" -> {
                String packId = McpAuthAndSessionGuard.strArg(args, "pack", SkillPackService.PACK_VANILLA_SURVIVAL);
                boolean overwriteCustom = McpAuthAndSessionGuard.boolArg(args, "overwrite_custom", false);
                Path externalPacksRoot = runtime.getConfig().getBaseDir().resolve("skill_packs");
                JsonObject packRes = SkillPackService.installPack(
                        base, packId, externalPacksRoot, overwriteCustom, runtime.getModKnowledge());
                MineFriendConfig targetCfg = comp != null ? comp.getConfig() : runtime.getConfig();
                String packKind = McpAuthAndSessionGuard.strArg(packRes, "kind", "profile");
                if (!"addon".equalsIgnoreCase(packKind)) {
                    targetCfg.setBrainProfile(packId);
                }
                packRes.addProperty("brain_profile", targetCfg.getBrainProfile());
                jb.reconcileSkillStatsWithWorkspace();
                packRes.add("brain", jb.rebuildRuntime());
                yield McpAuthAndSessionGuard.toolTextSuccess(packRes);
            }
            case "export_pack" -> {
                MineFriendConfig rootCfg = runtime.getConfig();
                if (rootCfg != null && rootCfg.isAuthEnforced()
                        && !McpAuthAndSessionGuard.isValidAdminToken(rootCfg, args)) {
                    yield McpAuthAndSessionGuard.toolError("Valid admin_token is required for action='export_pack' when network auth is enforced.");
                }
                String packId = McpAuthAndSessionGuard.strArg(args, "pack", "");
                if (packId.isBlank()) {
                    yield McpAuthAndSessionGuard.toolError("pack is required for action='export_pack'.");
                }
                List<String> modules = new ArrayList<>();
                if (args.has("modules") && args.get("modules").isJsonArray()) {
                    for (JsonElement el : args.getAsJsonArray("modules")) {
                        if (el != null && el.isJsonPrimitive()) {
                            modules.add(el.getAsString());
                        }
                    }
                }
                List<String> knowledgeKeys = new ArrayList<>();
                if (args.has("knowledge_keys") && args.get("knowledge_keys").isJsonArray()) {
                    for (JsonElement el : args.getAsJsonArray("knowledge_keys")) {
                        if (el != null && el.isJsonPrimitive()) {
                            knowledgeKeys.add(el.getAsString());
                        }
                    }
                }
                SkillPackService.ExportOptions opts = new SkillPackService.ExportOptions(
                        McpAuthAndSessionGuard.strArg(args, "description", ""),
                        McpAuthAndSessionGuard.strArg(args, "version", "1.0.0"),
                        McpAuthAndSessionGuard.strArg(args, "kind", "addon"),
                        modules,
                        McpAuthAndSessionGuard.boolArg(args, "overwrite", false),
                        knowledgeKeys,
                        McpAuthAndSessionGuard.strArg(args, "knowledge_namespace", "")
                );
                Path externalPacksRoot = runtime.getConfig().getBaseDir().resolve("skill_packs");
                AgentStateService st = comp != null ? comp.getAgentState() : runtime.getAgentState();
                try {
                    JsonObject exportRes = SkillPackService.exportPack(
                            base,
                            packId,
                            externalPacksRoot,
                            opts,
                            entry -> jb.validateModuleSource(entry.getKey(), entry.getValue()),
                            st,
                            runtime.getModKnowledge()
                    );
                    yield McpAuthAndSessionGuard.toolTextSuccess(exportRes);
                } catch (IllegalArgumentException | SecurityException e) {
                    yield McpAuthAndSessionGuard.toolError(e.getMessage());
                }
            }
            case "reset_tabula_rasa" -> {
                boolean keepSkills = McpAuthAndSessionGuard.boolArg(args, "keep_skills", true);
                jb.clearTaskQueue();
                jb.clearAllParamsOnReset();
                if (!keepSkills) {
                    jb.getSkillStatsService().clearAll();
                }
                JsonObject resetRes = SkillPackService.resetToTabulaRasa(base, keepSkills);
                jb.reconcileSkillStatsWithWorkspace();
                MineFriendConfig targetCfg = comp != null ? comp.getConfig() : runtime.getConfig();
                targetCfg.setActiveParamsJson("{}", false);
                targetCfg.setBrainProfile(SkillPackService.PROFILE_TABULA_RASA);
                targetCfg.saveSync();
                resetRes.add("brain", jb.activateBehavior("behaviors/kernel", false, null));
                yield McpAuthAndSessionGuard.toolTextSuccess(resetRes);
            }
            default -> McpAuthAndSessionGuard.toolError("Unsupported manage_scripts action: " + action);
        };
    }

    JsonObject callSendChatAndGesture(String sessionId, JsonObject args) throws Exception {
        guard.ensureRuntime();
        CompanionInstance comp = guard.resolveCompanion(sessionId, args, false, runtime.getActiveServer() == null);
        String text = McpAuthAndSessionGuard.strArg(args, "text", "");
        String voiceText = McpAuthAndSessionGuard.strArg(args, "voice_text", "");
        String gesture = McpAuthAndSessionGuard.strArg(args, "gesture", "none");
        String heardSummary = McpAuthAndSessionGuard.strArg(args, "heard_summary", "");
        String toPeer = McpAuthAndSessionGuard.strArg(args, "to", "");
        JsonObject payload = args.has("payload") && args.get("payload").isJsonObject()
                ? args.getAsJsonObject("payload") : null;
        return McpAuthAndSessionGuard.toolTextSuccess(
                runtime.sendChatAndGesture(comp, text, voiceText, gesture, heardSummary, toPeer, payload));
    }

    JsonObject callInspectModdedContent(String sessionId, JsonObject args) throws Exception {
        guard.ensureRuntime();
        CompanionInstance comp = guard.resolveCompanion(sessionId, args, false, true);
        String action = McpAuthAndSessionGuard.strArg(args, "action", "inspect_friend_look_block");

        MinecraftServer srv = runtime.getActiveServer();
        String recipeQuery = McpAuthAndSessionGuard.strArg(args, "query", "");
        String recipeMode = McpAuthAndSessionGuard.strArg(args, "mode", "produces");
        String recipeType = McpAuthAndSessionGuard.strArg(args, "recipe_type", "");
        String modIdFilter = McpAuthAndSessionGuard.strArg(args, "mod_id", "");
        String tagFilter = McpAuthAndSessionGuard.strArg(args, "tag", "");
        int recipeLimit = McpAuthAndSessionGuard.intArg(args, "max_results", 20);
        int x = McpAuthAndSessionGuard.intArg(args, "x", 0);
        int y = McpAuthAndSessionGuard.intArg(args, "y", 64);
        int z = McpAuthAndSessionGuard.intArg(args, "z", 0);
        String face = McpAuthAndSessionGuard.strArg(args, "face", "up");
        String hand = McpAuthAndSessionGuard.strArg(args, "hand", "main");
        boolean sneak = McpAuthAndSessionGuard.boolArg(args, "sneak", false);
        int entityId = McpAuthAndSessionGuard.intArg(args, "entity_id", -1);
        int afterTicks = Math.max(0, Math.min(40, McpAuthAndSessionGuard.intArg(args, "after_ticks", 0)));
        boolean includeFluids = McpAuthAndSessionGuard.boolArg(args, "include_fluids", false);
        int slot = McpAuthAndSessionGuard.intArg(args, "slot", 0);
        int mouseButton = McpAuthAndSessionGuard.intArg(args, "mouse_button", 0);
        String clickMode = McpAuthAndSessionGuard.strArg(args, "click_mode", "pickup");

        if (srv != null && comp != null && comp.hasLivingCompanion()) {
            if ("probe_block_interaction".equals(action) || "probe_entity_interaction".equals(action)) {
                Semaphore probePermit = runtime.tryAcquireProbePermit(comp.getKey());
                if (probePermit == null) {
                    return McpAuthAndSessionGuard.toolError(
                            "Another interaction probe is already in progress for companion '" + comp.getDisplayName() + "'.");
                }
                java.util.concurrent.atomic.AtomicBoolean permitReleased = new java.util.concurrent.atomic.AtomicBoolean(false);
                Runnable releaseOnce = () -> {
                    if (permitReleased.compareAndSet(false, true)) {
                        probePermit.release();
                    }
                };
                boolean scheduledDelayed = false;
                try {
                    if (afterTicks <= 0) {
                        JsonObject result = runtime.callOnServerThread(srv, () -> {
                            CompanionServerPlayer bot = comp.getCompanion();
                            if ("probe_entity_interaction".equals(action)) {
                                return ModdedInspectorService.probeEntityInteraction(
                                        bot.serverLevel(), bot, true, entityId, hand, sneak);
                            }
                            return ModdedInspectorService.probeBlockInteraction(
                                    bot.serverLevel(), bot, true, new BlockPos(x, y, z), face, hand, sneak);
                        }, 5000L);
                        return McpAuthAndSessionGuard.toolTextSuccess(result);
                    }
                    if ("probe_entity_interaction".equals(action)) {
                        record EntHop1(ModdedInspectorService.EntityProbeBeforeSnapshot before, String resultStr) {}
                        EntHop1 hop1 = runtime.callOnServerThread(srv, () -> {
                            CompanionServerPlayer bot = comp.getCompanion();
                            ModdedInspectorService.EntityProbeBeforeSnapshot before =
                                    ModdedInspectorService.captureEntityProbeBefore(bot.serverLevel(), bot, entityId, hand);
                            if (before.errorOrNull() != null) {
                                return new EntHop1(before, "");
                            }
                            String resStr = ModdedInspectorService.executeEntityProbeInteract(
                                    bot.serverLevel(), bot, true, before, sneak);
                            return new EntHop1(before, resStr);
                        }, 5000L);
                        if (hop1.before().errorOrNull() != null) {
                            return McpAuthAndSessionGuard.toolTextSuccess(hop1.before().errorOrNull());
                        }
                        CompletableFuture<JsonObject> phase2 = new CompletableFuture<>();
                        Runnable onCancel = () -> {
                            releaseOnce.run();
                            JsonObject stopped = new JsonObject();
                            stopped.addProperty("ok", false);
                            stopped.addProperty("reason", "server_stopping");
                            phase2.complete(stopped);
                        };
                        runtime.scheduleServerTicks(srv, afterTicks, () -> {
                            try {
                                CompanionServerPlayer botNow = comp.getCompanion();
                                if (botNow == null || botNow.isRemoved()) {
                                    JsonObject gone = new JsonObject();
                                    gone.addProperty("ok", false);
                                    gone.addProperty("reason", "companion_unavailable_after_ticks");
                                    phase2.complete(gone);
                                    return;
                                }
                                phase2.complete(ModdedInspectorService.finishEntityProbeAfter(
                                        botNow.serverLevel(), botNow, hop1.before(), hop1.resultStr(), sneak, null, afterTicks));
                            } catch (Throwable t) {
                                phase2.completeExceptionally(t);
                            } finally {
                                releaseOnce.run();
                            }
                        }, onCancel);
                        scheduledDelayed = true;
                        JsonObject result = phase2.get(5000L + afterTicks * 100L, TimeUnit.MILLISECONDS);
                        return McpAuthAndSessionGuard.toolTextSuccess(result);
                    } else {
                        record BlkHop1(ModdedInspectorService.ProbeBeforeSnapshot before, String resultStr) {}
                        BlkHop1 hop1 = runtime.callOnServerThread(srv, () -> {
                            CompanionServerPlayer bot = comp.getCompanion();
                            ModdedInspectorService.ProbeBeforeSnapshot before =
                                    ModdedInspectorService.captureProbeBefore(bot.serverLevel(), bot, new BlockPos(x, y, z), face, hand);
                            if (before.errorOrNull() != null) {
                                return new BlkHop1(before, "");
                            }
                            String resStr = ModdedInspectorService.executeBlockProbeInteract(
                                    bot.serverLevel(), bot, true, before, sneak);
                            return new BlkHop1(before, resStr);
                        }, 5000L);
                        if (hop1.before().errorOrNull() != null) {
                            return McpAuthAndSessionGuard.toolTextSuccess(hop1.before().errorOrNull());
                        }
                        CompletableFuture<JsonObject> phase2 = new CompletableFuture<>();
                        Runnable onCancel = () -> {
                            releaseOnce.run();
                            JsonObject stopped = new JsonObject();
                            stopped.addProperty("ok", false);
                            stopped.addProperty("reason", "server_stopping");
                            phase2.complete(stopped);
                        };
                        runtime.scheduleServerTicks(srv, afterTicks, () -> {
                            try {
                                CompanionServerPlayer botNow = comp.getCompanion();
                                if (botNow == null || botNow.isRemoved()) {
                                    JsonObject gone = new JsonObject();
                                    gone.addProperty("ok", false);
                                    gone.addProperty("reason", "companion_unavailable_after_ticks");
                                    phase2.complete(gone);
                                    return;
                                }
                                phase2.complete(ModdedInspectorService.finishProbeAfter(
                                        botNow.serverLevel(), botNow, hop1.before(), hop1.resultStr(), sneak, null, afterTicks));
                            } catch (Throwable t) {
                                phase2.completeExceptionally(t);
                            } finally {
                                releaseOnce.run();
                            }
                        }, onCancel);
                        scheduledDelayed = true;
                        JsonObject result = phase2.get(5000L + afterTicks * 100L, TimeUnit.MILLISECONDS);
                        return McpAuthAndSessionGuard.toolTextSuccess(result);
                    }
                } finally {
                    if (!scheduledDelayed) {
                        releaseOnce.run();
                    }
                }
            }
            JsonObject result = runtime.callOnServerThread(srv, () -> {
                CompanionServerPlayer bot = comp.getCompanion();
                ServerPlayer human = ServerCompanionManager.findHumanFriend(srv, comp.getConfig());
                return switch (action) {
                    case "inspect_friend_look_block" -> ModdedInspectorService.inspectBlock(bot.serverLevel(), bot, human, "friend_look", null, includeFluids);
                    case "inspect_bot_look_block" -> ModdedInspectorService.inspectBlock(bot.serverLevel(), bot, human, "bot_look", null, includeFluids);
                    case "inspect_coords" -> ModdedInspectorService.inspectBlock(
                            bot.serverLevel(), bot, human, "coords", new BlockPos(x, y, z), includeFluids);
                    case "inspect_open_container" -> ModdedInspectorService.inspectOpenContainer(bot, null);
                    case "click_container_slot" -> ModdedInspectorService.clickContainerSlot(
                            bot, true, slot, mouseButton, clickMode);
                    case "search_recipes" -> ModdedInspectorService.searchRecipes(
                            bot.serverLevel(), srv.getRecipeManager(), recipeQuery, recipeMode, recipeType, recipeLimit);
                    case "list_recipe_types" -> ModdedInspectorService.listRecipeTypes(srv.getRecipeManager());
                    case "search_items" -> ModdedInspectorService.searchItems(
                            bot.serverLevel(), recipeQuery, modIdFilter, tagFilter, recipeLimit);
                    default -> throw new IllegalArgumentException("Unsupported inspect_modded_content action: " + action);
                };
            }, 5000L);
            return McpAuthAndSessionGuard.toolTextSuccess(result);
        }

        if (srv != null && "search_recipes".equals(action)) {
            JsonObject result = runtime.callOnServerThread(srv, () ->
                    ModdedInspectorService.searchRecipes(srv.overworld(), srv.getRecipeManager(), recipeQuery, recipeMode, recipeType, recipeLimit), 5000L);
            return McpAuthAndSessionGuard.toolTextSuccess(result);
        }
        if (srv != null && "list_recipe_types".equals(action)) {
            JsonObject result = runtime.callOnServerThread(srv, () ->
                    ModdedInspectorService.listRecipeTypes(srv.getRecipeManager()), 5000L);
            return McpAuthAndSessionGuard.toolTextSuccess(result);
        }
        if (srv != null && "search_items".equals(action)) {
            JsonObject result = runtime.callOnServerThread(srv, () ->
                    ModdedInspectorService.searchItems(srv.overworld(), recipeQuery, modIdFilter, tagFilter, recipeLimit), 5000L);
            return McpAuthAndSessionGuard.toolTextSuccess(result);
        }
        if (srv != null) {
            return McpAuthAndSessionGuard.toolError("Companion must be alive in the world to inspect blocks or containers.");
        }

        ClientBridge cb = runtime.getClientBridge();
        if (cb == null) {
            return McpAuthAndSessionGuard.toolError("Standalone client runtime is unavailable.");
        }
        JsonObject result = cb.inspectStandaloneModdedContent(
                runtime,
                action,
                x, y, z,
                face, hand, sneak,
                entityId, afterTicks,
                slot, mouseButton, clickMode,
                recipeQuery, recipeMode, recipeType, recipeLimit,
                modIdFilter, tagFilter,
                includeFluids
        );
        return McpAuthAndSessionGuard.toolTextSuccess(result);
    }

    private static Double readFiniteNumber(JsonElement el) {
        if (el == null || !el.isJsonPrimitive() || !el.getAsJsonPrimitive().isNumber()) return null;
        double d = el.getAsDouble();
        return Double.isFinite(d) ? d : null;
    }

    static String extractSceneSectorKey(JsonObject snap) {
        if (snap == null || !snap.has("self") || !snap.get("self").isJsonObject()) return "";
        JsonObject self = snap.getAsJsonObject("self");
        if (!self.has("pos")) return "";
        JsonElement posEl = self.get("pos");
        Double px;
        Double py;
        Double pz;
        if (posEl.isJsonObject()) {
            JsonObject posObj = posEl.getAsJsonObject();
            px = readFiniteNumber(posObj.get("x"));
            py = readFiniteNumber(posObj.get("y"));
            pz = readFiniteNumber(posObj.get("z"));
        } else if (posEl.isJsonArray()) {
            JsonArray pos = posEl.getAsJsonArray();
            if (pos.size() < 3) return "";
            px = readFiniteNumber(pos.get(0));
            py = readFiniteNumber(pos.get(1));
            pz = readFiniteNumber(pos.get(2));
        } else {
            return "";
        }
        if (px == null || py == null || pz == null) return "";
        int sx = ((int) Math.floor(px)) >> 4;
        int sy = ((int) Math.floor(py)) >> 4;
        int sz = ((int) Math.floor(pz)) >> 4;
        String dim = snap.has("dimension") && snap.get("dimension").isJsonPrimitive() ? snap.get("dimension").getAsString() : "";
        String biome = snap.has("biome") && snap.get("biome").isJsonPrimitive() ? snap.get("biome").getAsString() : "";
        return dim + "|" + sx + "," + sy + "," + sz + "|" + biome;
    }

    private static void recordBottleneckSentState(StateDiffTracker dt, String diffCursor, int cursorEpoch,
                                                  JsonObject bottleneck) {
        if (dt == null || bottleneck == null) return;
        String persona = bottleneck.has("persona") && bottleneck.get("persona").isJsonPrimitive()
                ? bottleneck.get("persona").getAsString() : "";
        if (!persona.isEmpty()) {
            dt.recordSentPersona(diffCursor, cursorEpoch, persona);
        }
        if (bottleneck.has("recalled_ltm") && bottleneck.get("recalled_ltm").isJsonArray()) {
            JsonArray r = bottleneck.getAsJsonArray("recalled_ltm");
            if (!r.isEmpty()) {
                dt.recordSentRecalledLtm(diffCursor, cursorEpoch, r.toString());
            }
        }
        if (bottleneck.has("session_summary") && bottleneck.get("session_summary").isJsonPrimitive()) {
            String sum = bottleneck.get("session_summary").getAsString();
            if (!sum.isEmpty()) {
                dt.recordSentSessionSummary(diffCursor, cursorEpoch, sum);
            }
        }
        long maxEmittedStmSeq = 0L;
        if (bottleneck.has("recent_stm") && bottleneck.get("recent_stm").isJsonArray()) {
            for (JsonElement el : bottleneck.getAsJsonArray("recent_stm")) {
                if (el != null && el.isJsonObject()) {
                    JsonObject ep = el.getAsJsonObject();
                    if (ep.has("seq") && ep.get("seq").isJsonPrimitive() && ep.get("seq").getAsJsonPrimitive().isNumber()) {
                        long s = ep.get("seq").getAsLong();
                        if (s > maxEmittedStmSeq) maxEmittedStmSeq = s;
                    }
                }
            }
        }
        if (maxEmittedStmSeq > 0L) {
            dt.recordSentStmSeq(diffCursor, cursorEpoch, maxEmittedStmSeq);
        }
    }

    static JsonObject buildCompactBottleneck(AgentStateService st, JsBrainEngine jb, JsonObject snap,
                                             List<GameEvent> batch, int recentStmCount, StateDiffTracker dt,
                                             String diffCursor, int cursorEpoch) {
        // Lock order: read AgentStateService completely FIRST (releasing its monitor),
        // then consult/update StateDiffTracker.
        JsonObject b = st.buildCognitiveBottleneckJson(recentStmCount, extractActivePlayerNames(snap, batch));
        long prevStmSeq = dt != null ? dt.getLastStmSeq(diffCursor) : -1L;
        AgentStateService.StmSlice stmSlice = st.sliceRecentStm(recentStmCount, prevStmSeq);

        if (dt != null) {
            // 1. persona — never emit persona_unchanged for empty ""
            String persona = b.has("persona") && b.get("persona").isJsonPrimitive() ? b.get("persona").getAsString() : "";
            if (!persona.isEmpty() && !dt.shouldEmitPersona(diffCursor, cursorEpoch, persona)) {
                b.remove("persona");
                b.addProperty("persona_unchanged", true);
            } else if (persona.isEmpty()) {
                dt.recordSentPersona(diffCursor, cursorEpoch, "");
            }

            // 2. recalled_ltm — emit [] directly when empty, only emit recalled_ltm_unchanged for non-empty unchanged
            if (b.has("recalled_ltm") && b.get("recalled_ltm").isJsonArray()) {
                JsonArray r = b.getAsJsonArray("recalled_ltm");
                String rJson = r.toString();
                if (!r.isEmpty() && !dt.shouldEmitRecalledLtm(diffCursor, cursorEpoch, rJson)) {
                    b.remove("recalled_ltm");
                    b.addProperty("recalled_ltm_unchanged", true);
                } else if (r.isEmpty()) {
                    dt.recordSentRecalledLtm(diffCursor, cursorEpoch, "[]");
                }
            }

            // 3. session_summary — omit when empty, only emit session_summary_unchanged for non-empty unchanged
            if (b.has("session_summary") && b.get("session_summary").isJsonPrimitive()) {
                String sum = b.get("session_summary").getAsString();
                if (!sum.isEmpty() && !dt.shouldEmitSessionSummary(diffCursor, cursorEpoch, sum)) {
                    b.remove("session_summary");
                    b.addProperty("session_summary_unchanged", true);
                } else if (sum.isEmpty()) {
                    b.remove("session_summary");
                    dt.recordSentSessionSummary(diffCursor, cursorEpoch, "");
                }
            } else {
                dt.recordSentSessionSummary(diffCursor, cursorEpoch, "");
            }

            // 4. incremental recent_stm by monotonic seq (-1L = unsent cursor)
            if (prevStmSeq >= 0L && stmSlice.maxAvailableSeq() >= prevStmSeq && stmSlice.episodes().isEmpty()) {
                b.remove("recent_stm");
                if (stmSlice.maxAvailableSeq() > 0L) {
                    b.addProperty("recent_stm_unchanged", true);
                } else {
                    b.add("recent_stm", new JsonArray());
                }
            } else {
                b.add("recent_stm", stmSlice.episodes());
                if (stmSlice.omittedCount() > 0) {
                    b.addProperty("recent_stm_omitted", stmSlice.omittedCount());
                }
            }
            dt.recordSentStmSeq(diffCursor, cursorEpoch, stmSlice.maxEmittedSeq());
        } else {
            b.add("recent_stm", stmSlice.episodes());
        }

        if (jb != null) {
            JsonArray idx = jb.buildCompactSkillsIndexJson();
            if (dt == null || dt.shouldEmitSkillNames(diffCursor, cursorEpoch, idx.toString())) {
                b.add("skills_index", idx);
            } else {
                b.addProperty("skills_index_unchanged", true);
            }
        }
        return b;
    }

    private static List<String> extractActivePlayerNames(JsonObject snap, List<GameEvent> batch) {
        java.util.LinkedHashSet<String> names = new java.util.LinkedHashSet<>(extractNearbyPlayerNames(snap));
        if (batch != null) {
            for (GameEvent ev : batch) {
                if (ev == null || ev.getData() == null) continue;
                JsonObject d = ev.getData();
                for (String key : new String[]{"sender", "speaker", "from"}) {
                    if (d.has(key) && d.get(key).isJsonPrimitive()) {
                        String n = d.get(key).getAsString().trim();
                        if (!n.isEmpty() && !"unknown".equalsIgnoreCase(n)) {
                            names.add(n);
                        }
                    }
                }
            }
        }
        return new ArrayList<>(names);
    }

    private static List<String> extractNearbyPlayerNames(JsonObject snap) {
        if (snap == null || !snap.has("nearby_players") || !snap.get("nearby_players").isJsonArray()) {
            return List.of();
        }
        List<String> names = new ArrayList<>();
        for (JsonElement el : snap.getAsJsonArray("nearby_players")) {
            if (el != null && el.isJsonObject() && el.getAsJsonObject().has("name")) {
                names.add(el.getAsJsonObject().get("name").getAsString());
            }
        }
        return names;
    }

    private static JsonObject buildCompactStatusSummary(
            JsonObject snap,
            CompanionInstance comp,
            AgentStateService st,
            JsBrainEngine jb
    ) {
        JsonObject s = new JsonObject();
        boolean alive = comp != null ? comp.hasLivingCompanion()
                : (snap != null && snap.has("in_world") && snap.get("in_world").getAsBoolean());
        s.addProperty("alive", alive);
        s.addProperty("awaiting_respawn", comp != null && comp.isAwaitingRespawn());
        if (snap != null) {
            if (snap.has("is_night")) s.add("is_night", snap.get("is_night"));
            if (snap.has("has_sky_light")) s.add("has_sky_light", snap.get("has_sky_light"));
            if (snap.has("has_fixed_time")) s.add("has_fixed_time", snap.get("has_fixed_time"));
            if (snap.has("has_ceiling")) s.add("has_ceiling", snap.get("has_ceiling"));
            if (snap.has("self") && snap.get("self").isJsonObject()) {
                JsonObject self = snap.getAsJsonObject("self");
                for (String sk : new String[]{
                        "pos", "health", "food", "armor_value", "xp_level", "game_mode", "is_creative", "may_fly", "flying",
                        "on_ground", "height_above_ground", "in_lava", "on_fire",
                        "is_passenger", "external_container_open", "open_container", "main_hand_durability", "in_water", "feet_fluid", "under_water", "air_supply",
                        "block_light", "sky_light", "active_effects", "last_damage"
                }) {
                    if (self.has(sk)) s.add(sk, self.get(sk));
                }
            }
            if (snap.has("friend") && snap.get("friend").isJsonObject()) {
                JsonObject srcF = snap.getAsJsonObject("friend");
                JsonObject cf = new JsonObject();
                for (String fk : new String[]{
                        "name", "same_dimension", "visible", "distance", "bearing", "looking_at_me",
                        "flying", "fall_flying", "sleeping", "vehicle_type", "height_above_ground"
                }) {
                    if (srcF.has(fk)) cf.add(fk, srcF.get(fk));
                }
                s.add("friend", cf);
            }
        }
        if (comp != null && comp.getConfig() != null) {
            s.addProperty("brain_profile", comp.getConfig().getBrainProfile());
        }
        if (jb != null) {
            s.addProperty("brain_enabled", jb.isBrainEnabled());
            s.addProperty("active_behavior", jb.getActiveBehaviorName());
            s.addProperty("active_branch", jb.getActiveBranchName());
            s.addProperty("task_queue_size", jb.getTaskQueueSize());
            JsonObject qHead = jb.getTaskQueueHeadSummary();
            if (qHead != null) s.add("task_queue_head", qHead);
            List<String> div = jb.getDivergedCoreFiles();
            if (!div.isEmpty()) {
                JsonArray da = new JsonArray();
                for (String f : div) da.add(f);
                s.add("diverged_core_files", da);
            }
        }
        if (st != null) {
            s.addProperty("goal", st.getActiveGoalText());
            JsonObject wm = st.getWmCopy();
            if (wm.has("drives")) s.add("drives", wm.get("drives"));
            if (wm.has("mood") && wm.get("mood").isJsonObject() && !wm.getAsJsonObject("mood").isEmpty()) {
                s.add("mood", wm.get("mood"));
            }
            s.add("self_goals", st.getSortedSelfGoalsSnapshot());
        }
        return s;
    }

    static JsonObject buildCompactWorldSummary(JsonObject snap, String sceneSig, JsBrainEngine jb,
                                               StateDiffTracker dt, String diffCursor, int cursorEpoch,
                                               boolean includeInitialInventory) {
        JsonObject w = new JsonObject();
        if (snap != null) {
            for (String k : new String[]{
                    "in_world", "dimension", "biome", "day_time_ticks", "is_night", "has_sky_light", "has_fixed_time", "has_ceiling",
                    "is_raining", "is_thundering",
                    "friend", "presence"
            }) {
                if (snap.has(k)) w.add(k, snap.get(k));
            }
            if (snap.has("scene") && snap.get("scene").isJsonObject()) {
                if (dt == null || sceneSig == null || sceneSig.isEmpty() || dt.shouldEmitScene(diffCursor, cursorEpoch, sceneSig)) {
                    w.add("scene", snap.get("scene"));
                    if (dt != null) {
                        String secKey = extractSceneSectorKey(snap);
                        if (!secKey.isEmpty()) dt.recordSentSceneSectorKey(diffCursor, cursorEpoch, secKey);
                    }
                } else {
                    w.addProperty("scene_unchanged", true);
                }
            }
            if (snap.has("self") && snap.get("self").isJsonObject()) {
                JsonObject srcSelf = snap.getAsJsonObject("self");
                JsonObject compactSelf = new JsonObject();
                for (String sk : new String[]{
                        "pos", "health", "max_health", "food", "main_hand", "off_hand", "armor",
                        "armor_value", "xp_level", "game_mode", "is_creative", "may_fly", "flying",
                        "on_ground", "height_above_ground", "in_lava", "on_fire", "is_passenger", "external_container_open",
                        "main_hand_durability", "in_water", "feet_fluid", "under_water", "air_supply", "block_light", "sky_light",
                        "active_effects", "last_damage"
                }) {
                    if (srcSelf.has(sk)) compactSelf.add(sk, srcSelf.get(sk));
                }
                if (srcSelf.has("external_container_open") && srcSelf.get("external_container_open").getAsBoolean()
                        && srcSelf.has("open_container")) {
                    compactSelf.add("open_container", srcSelf.get("open_container"));
                }
                if (includeInitialInventory && srcSelf.has("inventory_totals")) {
                    compactSelf.add("inventory_totals", srcSelf.get("inventory_totals"));
                }
                w.add("self", compactSelf);
            }
            if (snap.has("nearby_entities") && snap.get("nearby_entities").isJsonObject()) {
                JsonObject ne = snap.getAsJsonObject("nearby_entities");
                if (ne.has("hostiles")) {
                    w.add("nearby_hostiles", ne.get("hostiles"));
                }
                if (ne.has("creatures_summary")) {
                    w.add("creatures_summary", ne.get("creatures_summary"));
                }
                if (ne.has("drops_summary")) {
                    w.add("drops_summary", ne.get("drops_summary"));
                }
            }
            if (snap.has("nearby_companions") && snap.get("nearby_companions").isJsonArray()
                    && !snap.getAsJsonArray("nearby_companions").isEmpty()) {
                w.add("nearby_companions", snap.get("nearby_companions"));
            }
            if (snap.has("nearby_players") && snap.get("nearby_players").isJsonArray()
                    && !snap.getAsJsonArray("nearby_players").isEmpty()) {
                w.add("nearby_players", snap.get("nearby_players"));
            }
        }
        if (jb != null) {
            w.addProperty("brain_enabled", jb.isBrainEnabled());
            w.addProperty("active_behavior", jb.getActiveBehaviorName());
            w.addProperty("active_branch", jb.getActiveBranchName());
            w.addProperty("task_queue_size", jb.getTaskQueueSize());
            JsonObject qHead = jb.getTaskQueueHeadSummary();
            if (qHead != null) {
                w.add("task_queue_head", qHead);
            }
            w.addProperty("brain_profile", jb.getBrainProfile());
            w.addProperty("last_tick_ms", jb.getLastTickMs());
            List<String> div = jb.getDivergedCoreFiles();
            if (!div.isEmpty()) {
                JsonArray da = new JsonArray();
                for (String f : div) da.add(f);
                w.add("diverged_core_files", da);
            }
            JsonObject ap = jb.getActiveParamsObject();
            if (ap != null) {
                String apStr = ap.toString();
                if (dt == null || dt.shouldEmitActiveParams(diffCursor, cursorEpoch, apStr)) {
                    if (apStr.length() <= 1024) {
                        w.add("active_params", ap);
                    } else {
                        JsonObject compactAp = new JsonObject();
                        compactAp.addProperty("truncated", true);
                        compactAp.addProperty("bytes", apStr.length());
                        if (ap.has("reflexes")) compactAp.add("reflexes", ap.get("reflexes"));
                        if (ap.has("fallback")) compactAp.add("fallback", ap.get("fallback"));
                        w.add("active_params", compactAp);
                    }
                } else {
                    w.addProperty("active_params_unchanged", true);
                }
            }
        }
        return w;
    }
}
