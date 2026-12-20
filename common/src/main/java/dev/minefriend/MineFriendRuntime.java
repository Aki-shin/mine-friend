package dev.minefriend;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import dev.minefriend.api.MineFriendTtsHook;
import dev.minefriend.api.MineFriendVoiceApi;
import dev.minefriend.api.VoiceBridge;
import dev.minefriend.brain.BotHardwareBridge;
import dev.minefriend.brain.JsBrainEngine;
import dev.minefriend.client.ClientBridge;
import dev.minefriend.config.MineFriendConfig;
import dev.minefriend.events.EventBusQueue;
import dev.minefriend.mcp.EmbeddedMcpServer;
import dev.minefriend.memory.AgentStateService;
import dev.minefriend.memory.AtomicFileStore;
import dev.minefriend.memory.WorldMapService;
import dev.minefriend.server.CompanionInstance;
import dev.minefriend.server.CompanionPeerRelay;
import dev.minefriend.server.CompanionServerPlayer;
import dev.minefriend.server.ServerCompanionManager;
import dev.minefriend.skin.SkinWorkshopService;
import dev.minefriend.world.FriendActionTracker;
import dev.minefriend.world.WorldSoundTracker;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.contents.TranslatableContents;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.player.Player;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

public final class MineFriendRuntime {
    private static final MineFriendRuntime INSTANCE = new MineFriendRuntime();

    private final AtomicBoolean initialized = new AtomicBoolean(false);
    private volatile boolean serverServicesInitialized = false;
    private final EventBusQueue eventBus = new EventBusQueue();
    private final ServerCompanionManager serverCompanionManager = new ServerCompanionManager();
    private final FriendActionTracker friendActionTracker = new FriendActionTracker();
    private final ConcurrentHashMap<UUID, FriendActionTracker> friendTrackers = new ConcurrentHashMap<>();
    private final dev.minefriend.world.PlayerActionFeed playerActionFeed = new dev.minefriend.world.PlayerActionFeed();
    private final ConcurrentHashMap<String, Long> recentSelfMessages = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Long> recentServerMessages = new ConcurrentHashMap<>();
    private final java.util.concurrent.atomic.AtomicLong lastServerMessageEventMs = new java.util.concurrent.atomic.AtomicLong(0L);
    private final ConcurrentHashMap<String, Semaphore> probeSemaphores = new ConcurrentHashMap<>();

    private static final class ScheduledTickTask {
        int remainingTicks;
        final Runnable task;
        final Runnable onCancel;

        ScheduledTickTask(int remainingTicks, Runnable task, Runnable onCancel) {
            this.remainingTicks = remainingTicks;
            this.task = task;
            this.onCancel = onCancel;
        }
    }

    private final ConcurrentLinkedQueue<ScheduledTickTask> pendingTickTasks = new ConcurrentLinkedQueue<>();
    private final List<ScheduledTickTask> activeTickTasks = new ArrayList<>();

    private volatile ClientBridge clientBridge;
    private volatile MinecraftServer activeServer;

    private volatile MineFriendConfig config;
    private volatile JsBrainEngine jsBrain;
    private volatile AgentStateService agentState;
    private volatile WorldMapService worldMap;
    private volatile dev.minefriend.memory.ModKnowledgeService modKnowledge;
    private volatile EmbeddedMcpServer mcpServer;

    private MineFriendRuntime() {}

    public static MineFriendRuntime getInstance() {
        return INSTANCE;
    }

    public void registerClientBridge(ClientBridge bridge) {
        if (bridge != null) {
            this.clientBridge = bridge;
        }
    }

    public ClientBridge getClientBridge() {
        return clientBridge;
    }

    public boolean isInitialized() {
        return serverServicesInitialized;
    }

    public void initializeClient() {
        ClientBridge cb = this.clientBridge;
        if (cb == null) return;
        initializeClientPassive(cb.getClientGameDir());
    }

    public synchronized void initializeClientPassive(Path gameDir) {
        if (this.config == null) {
            this.config = MineFriendConfig.load(gameDir);
            SkinWorkshopService.init(config.getBaseDir());
            if (!config.getLastCompanionName().isEmpty()) {
                SkinWorkshopService.registerModelPreference(config.getLastCompanionName(), config.isLastSlimArms());
            }
        }
        if (this.config.isStandaloneClientBot()) {
            initializeHeadlessOrClient(gameDir);
        }
    }

    public synchronized void initializeHeadlessOrClient(Path gameDir) {
        if (this.serverServicesInitialized) return;
        this.serverServicesInitialized = true;
        initialized.set(true);
        if (this.config == null) {
            this.config = MineFriendConfig.load(gameDir);
            SkinWorkshopService.init(config.getBaseDir());
            if (!config.getLastCompanionName().isEmpty()) {
                SkinWorkshopService.registerModelPreference(config.getLastCompanionName(), config.isLastSlimArms());
            }
        }

        // Run zero-loss legacy root -> companions/<key>/ migration BEFORE starting MCP
        this.serverCompanionManager.initialize(config.getBaseDir(), config, this);
        if (isStandaloneRootAllowed()) {
            ensureStandaloneRootServices();
        }
        MineFriendVoiceApi.notifyWorkspaceReady(config.getBaseDir());

        if (!Boolean.getBoolean("minefriend.mcp.disabled")) {
            this.mcpServer = new EmbeddedMcpServer(this);
            this.mcpServer.start(config.getMcpHost(), config.getMcpPort());
            Constants.LOG.info("MineFriend v{} ready! MCP: http://{}:{}/mcp | Workspace: {}",
                    EmbeddedMcpServer.MOD_VERSION, config.getMcpHost(), config.getMcpPort(), config.getBaseDir().toAbsolutePath());
        } else {
            Constants.LOG.info("MineFriend v{} ready (MCP HTTP disabled via -Dminefriend.mcp.disabled=true) | Workspace: {}",
                    EmbeddedMcpServer.MOD_VERSION, config.getBaseDir().toAbsolutePath());
        }
    }

    private boolean isStandaloneRootAllowed() {
        MineFriendConfig cfg = this.config;
        return this.clientBridge != null && this.activeServer == null && cfg != null && cfg.isStandaloneClientBot();
    }

    private synchronized void ensureStandaloneRootServices() {
        if (!isStandaloneRootAllowed()) return;
        if (this.agentState == null) {
            this.agentState = new AgentStateService(config.getBaseDir());
            this.agentState.setPrimaryFriendName(config.getFriendUsername());
        }
        if (this.worldMap == null) {
            this.worldMap = new WorldMapService(config.getBaseDir());
        }
        if (this.jsBrain == null) {
            this.jsBrain = new JsBrainEngine(config, eventBus, getModKnowledge());
            this.jsBrain.setAgentStateService(this.agentState);
        }
    }

    public MineFriendConfig getConfig() { return config; }
    public EventBusQueue getEventBus() { return eventBus; }

    public JsBrainEngine getJsBrain() {
        if (this.jsBrain == null && isStandaloneRootAllowed()) {
            ensureStandaloneRootServices();
        }
        return this.jsBrain;
    }

    public AgentStateService getAgentState() {
        if (this.agentState == null && isStandaloneRootAllowed()) {
            ensureStandaloneRootServices();
        }
        return this.agentState;
    }

    public WorldMapService getWorldMap() {
        if (this.worldMap == null && isStandaloneRootAllowed()) {
            ensureStandaloneRootServices();
        }
        return this.worldMap;
    }

    public dev.minefriend.memory.ModKnowledgeService getModKnowledge() {
        dev.minefriend.memory.ModKnowledgeService shared = serverCompanionManager.getSharedModKnowledge();
        if (shared != null) {
            return shared;
        }
        if (this.modKnowledge == null && config != null && config.getBaseDir() != null) {
            synchronized (this) {
                if (this.modKnowledge == null) {
                    this.modKnowledge = new dev.minefriend.memory.ModKnowledgeService(config.getBaseDir());
                }
            }
        }
        return this.modKnowledge;
    }
    public FriendActionTracker getFriendActionTracker() { return friendActionTracker; }
    public dev.minefriend.world.PlayerActionFeed getPlayerActionFeed() { return playerActionFeed; }
    public ServerCompanionManager getServerCompanionManager() { return serverCompanionManager; }
    public MinecraftServer getActiveServer() { return activeServer; }

    public FriendActionTracker getFriendActionTrackerFor(Player human) {
        if (human == null) return friendActionTracker;
        if (friendTrackers.size() > 64 && !friendTrackers.containsKey(human.getUUID())) {
            var it = friendTrackers.keySet().iterator();
            if (it.hasNext()) {
                it.next();
                it.remove();
            }
        }
        return friendTrackers.computeIfAbsent(human.getUUID(), id -> new FriendActionTracker());
    }

    public void onServerPlayerLoggedOut(UUID playerUuid) {
        if (playerUuid == null) return;
        friendTrackers.remove(playerUuid);
        playerActionFeed.removePlayer(playerUuid);
    }

    public void markSelfChatSent(String text) {
        CompanionInstance.recordEchoMessage(recentSelfMessages, text);
    }

    public boolean shouldThrottleBackgroundFps() {
        if (activeServer != null) {
            return false;
        }
        MineFriendConfig cfg = this.config;
        return cfg != null && cfg.isStandaloneClientBot() && cfg.isThrottleBackgroundFps();
    }

    public int getBackgroundFpsLimit() {
        MineFriendConfig cfg = this.config;
        return cfg != null ? cfg.getBackgroundFpsLimit() : 2;
    }

    public boolean isCompanionSpeaking(CompanionInstance inst) {
        if (inst == null || !inst.hasLivingCompanion()) return false;
        CompanionServerPlayer bot = inst.getCompanion();
        if (bot == null || bot.isRemoved()) return false;
        UUID botUuid = bot.getUUID();
        VoiceBridge bridge = MineFriendVoiceApi.getVoiceBridge();
        MineFriendTtsHook tts = MineFriendVoiceApi.getTtsHook();
        return (bridge != null && bridge.isSpeaking(botUuid)) || (tts != null && tts.isSpeaking(botUuid));
    }

    public JsonObject getVoiceStatusJson() {
        return getVoiceStatusJson(serverCompanionManager.resolveDefaultCompanionIfSingle());
    }

    public JsonObject getVoiceStatusJson(CompanionInstance targetOrNull) {
        VoiceBridge bridge = MineFriendVoiceApi.getVoiceBridge();
        MineFriendTtsHook tts = MineFriendVoiceApi.getTtsHook();
        Path workspace = targetOrNull != null
                ? targetOrNull.getWorkspaceDir()
                : (config != null ? config.getBaseDir() : null);
        MineFriendConfig effCfg = targetOrNull != null ? targetOrNull.getConfig() : config;

        boolean svcInstalled = bridge != null && bridge.isSvcInstalled();
        boolean svcActive = bridge != null && bridge.isSvcActive();
        boolean ttsInstalled = tts != null;
        boolean ttsReady = tts != null && workspace != null && tts.isReady(workspace);
        boolean speakingNow = targetOrNull != null
                ? isCompanionSpeaking(targetOrNull)
                : ((bridge != null && bridge.isSpeaking()) || (tts != null && tts.isSpeaking()));

        JsonObject out = new JsonObject();
        out.addProperty("transport", svcInstalled ? "simple_voice_chat" : "none");
        out.addProperty("svc_installed", svcInstalled);
        out.addProperty("svc_active", svcActive);
        out.addProperty("can_listen_voice", svcActive);
        out.addProperty("tts_mod_installed", ttsInstalled);
        out.addProperty("tts_ready", ttsReady);
        out.addProperty("can_speak_voice", svcActive && ttsReady);
        out.addProperty("speaking", speakingNow);
        if (effCfg != null) {
            out.addProperty("voice_hear_distance", effCfg.getVoiceHearDistance());
            out.addProperty("voice_silence_ms", effCfg.getVoiceSilenceMs());
            out.addProperty("mute_listen_while_speaking", effCfg.isMuteListenWhileSpeaking());
        }
        if (bridge != null) {
            out.add("svc", bridge.getStatusJson());
        }
        if (tts != null && workspace != null) {
            out.add("tts", tts.getStatusJson(workspace));
        }
        return out;
    }

    public void onVoiceUtteranceCaptured(CompanionInstance target, String speakerName, UUID speakerUuid, int durationMs, double distanceBlocks) {
        if (target != null && speakerUuid != null) {
            target.requestAttentionLook(speakerUuid, 2500L);
        }
    }

    // ==================== SINGLEPLAYER / SERVER TICK (20 Hz) ====================
    public void onServerTick(MinecraftServer server) {
        if (!this.serverServicesInitialized) {
            initializeHeadlessOrClient(server.getServerDirectory());
        }
        this.activeServer = server;

        for (ServerPlayer sp : server.getPlayerList().getPlayers()) {
            if (!dev.minefriend.world.PerceptionPolicy.isRealHumanPlayer(sp) || sp.isSpectator()) continue;
            getFriendActionTrackerFor(sp).tick(sp.serverLevel(), sp);
        }
        serverCompanionManager.tickAll(server, this);
        drainScheduledTickTasks();
    }

    public Semaphore tryAcquireProbePermit(String companionKey) {
        String key = (companionKey == null || companionKey.isBlank()) ? "default" : companionKey;
        Semaphore sem = probeSemaphores.computeIfAbsent(key, k -> new Semaphore(1));
        return sem.tryAcquire() ? sem : null;
    }

    public void scheduleServerTicks(MinecraftServer server, int delayTicks, Runnable task) {
        scheduleServerTicks(server, delayTicks, task, null);
    }

    public void scheduleServerTicks(MinecraftServer server, int delayTicks, Runnable task, Runnable onCancel) {
        if (task == null) return;
        int clamped = Math.max(0, Math.min(40, delayTicks));
        if (clamped == 0 || server == null) {
            if (server != null) {
                server.execute(task);
            } else {
                task.run();
            }
            return;
        }
        pendingTickTasks.add(new ScheduledTickTask(clamped, task, onCancel));
    }

    private void drainScheduledTickTasks() {
        ScheduledTickTask incoming;
        while ((incoming = pendingTickTasks.poll()) != null) {
            activeTickTasks.add(incoming);
        }
        if (activeTickTasks.isEmpty()) return;
        Iterator<ScheduledTickTask> it = activeTickTasks.iterator();
        while (it.hasNext()) {
            ScheduledTickTask st = it.next();
            st.remainingTicks--;
            if (st.remainingTicks <= 0) {
                it.remove();
                try {
                    st.task.run();
                } catch (Throwable t) {
                    Constants.LOG.warn("Scheduled server tick task failed: {}", t.getMessage());
                }
            }
        }
    }

    public void onServerStopping(MinecraftServer server) {
        MineFriendTtsHook tts = MineFriendVoiceApi.getTtsHook();
        if (tts != null) {
            try { tts.stopSpeaking(); } catch (Throwable ignored) {}
        }
        VoiceBridge vb = MineFriendVoiceApi.getVoiceBridge();
        if (vb != null) {
            try { vb.interruptSpeech(); } catch (Throwable ignored) {}
        }
        friendTrackers.clear();
        friendActionTracker.reset();
        playerActionFeed.clear();
        recentServerMessages.clear();
        lastServerMessageEventMs.set(0L);
        ScheduledTickTask canceled;
        while ((canceled = pendingTickTasks.poll()) != null) {
            if (canceled.onCancel != null) {
                try { canceled.onCancel.run(); } catch (Throwable ignored) {}
            }
        }
        for (ScheduledTickTask act : activeTickTasks) {
            if (act.onCancel != null) {
                try { act.onCancel.run(); } catch (Throwable ignored) {}
            }
        }
        activeTickTasks.clear();
        probeSemaphores.clear();
        WorldSoundTracker.clearAll();
        BotHardwareBridge.invalidateDatapackCaches();
        serverCompanionManager.onServerStopping();
        if (this.agentState != null) {
            this.agentState.flush();
        }
        if (this.worldMap != null) {
            this.worldMap.flush();
        }
        if (this.modKnowledge != null) {
            this.modKnowledge.flush();
        }
        if (this.jsBrain != null) {
            this.jsBrain.flushSkillStats();
        }
        AtomicFileStore.flushAll();
        if (this.activeServer == server) {
            this.activeServer = null;
        }
        if ((server != null && server.isDedicatedServer()) || clientBridge == null) {
            serverCompanionManager.shutdownAll();
            if (this.jsBrain != null) {
                this.jsBrain.shutdown();
            }
            if (mcpServer != null) {
                mcpServer.stop();
            }
        }
    }

    // ==================== SERVER CHAT INTERCEPTION (20 Hz / Integrated + Dedicated) ====================
    public void onServerPlayerChat(ServerPlayer sender, String rawText) {
        if (sender == null || sender instanceof CompanionServerPlayer) return;
        if (rawText == null || rawText.isBlank()) return;
        String text = rawText.trim();
        MinecraftServer srv = sender.server;
        if (srv == null) return;

        Runnable handle = () -> {
            String[] mfCmd = parseMfControlCommand(text);
            if (mfCmd != null) {
                String verb = mfCmd[0];
                String targetArg = mfCmd[1];
                boolean isLeave = "leave".equals(verb) || "despawn".equals(verb);
                boolean isPause = "pause".equals(verb);
                boolean isResume = "resume".equals(verb);
                boolean handledControl = false;
                for (CompanionInstance inst : serverCompanionManager.getLoadedCompanions()) {
                    if (!inst.isJoinedInSession()) continue;
                    if (!canControlCompanions(sender, inst)) continue;
                    boolean matchesTarget = matchesMfTarget(targetArg, inst.getKey(), inst.getCurrentIdentityName());
                    if (!matchesTarget) continue;
                    if (isLeave) {
                        inst.leaveWorld(srv, "player_command");
                        handledControl = true;
                    } else if (isPause) {
                        inst.setBrainPaused(true, "player_command", sender.getGameProfile().getName());
                        handledControl = true;
                    } else if (isResume) {
                        inst.setBrainPaused(false, "player_command", sender.getGameProfile().getName());
                        handledControl = true;
                    }
                }
                if (handledControl) {
                    return;
                }
            }

            String senderName = sender.getGameProfile().getName();
            String senderDim = sender.serverLevel().dimension().location().toString();
            for (CompanionInstance inst : serverCompanionManager.getLoadedCompanions()) {
                if (!inst.isJoinedInSession()) continue;
                CompanionServerPlayer bot = inst.getCompanion();
                JsonObject data = new JsonObject();
                data.addProperty("sender", senderName);
                data.addProperty("sender_type", "human");
                data.addProperty("text", text);
                data.addProperty("dimension", senderDim);
                if (bot != null && !bot.isRemoved()
                        && !sender.isSpectator()
                        && !sender.isInvisibleTo(bot)
                        && bot.serverLevel() == sender.serverLevel()) {
                    double distSq = bot.distanceToSqr(sender);
                    if (distSq <= dev.minefriend.world.PerceptionPolicy.CHAT_ATTENTION_DIST_SQ) {
                        data.addProperty("distance", Math.round(Math.sqrt(distSq) * 10.0) / 10.0);
                        inst.requestAttentionLook(sender.getUUID(), 3500L);
                    }
                }
                inst.getEventBus().publish("chat_message", senderName + ": " + text, data);
                inst.getAgentState().pushStm("chat_in", senderName + ": " + text,
                        bot != null ? bot.getX() : 0.0,
                        bot != null ? bot.getY() : 0.0,
                        bot != null ? bot.getZ() : 0.0);
            }
        };

        if (srv.isSameThread()) {
            handle.run();
        } else {
            srv.execute(handle);
        }
    }

    public void onServerSystemMessage(MinecraftServer server, Component message, boolean bypassHiddenChat) {
        if (server == null || message == null || bypassHiddenChat) return;
        if (message.getContents() instanceof TranslatableContents tc) {
            String key = tc.getKey();
            if (key != null && (key.startsWith("multiplayer.player.joined")
                    || key.startsWith("multiplayer.player.left")
                    || key.startsWith("death.")
                    || key.startsWith("chat.type.advancement"))) {
                return;
            }
        }
        String text = message.getString().trim();
        if (text.isBlank()) return;
        if (text.length() > 512) {
            text = text.substring(0, 512);
        }
        if (CompanionInstance.matchesRecordedEcho(recentSelfMessages, "", text)) {
            return;
        }
        String lowerText = text.toLowerCase(Locale.ROOT);
        for (CompanionInstance inst : serverCompanionManager.getLoadedCompanions()) {
            if (!inst.isJoinedInSession()) continue;
            String idName = inst.getCurrentIdentityName();
            if (idName != null && !idName.isBlank()) {
                String ln = idName.toLowerCase(Locale.ROOT);
                if (lowerText.startsWith("<" + ln + "> ") || lowerText.startsWith("[" + ln + "] ")) {
                    return;
                }
            }
        }
        long nowMs = System.currentTimeMillis();
        long prevGlobal = lastServerMessageEventMs.get();
        if ((nowMs - prevGlobal) < 1_500L || !lastServerMessageEventMs.compareAndSet(prevGlobal, nowMs)) {
            return;
        }
        if (recentServerMessages.size() >= 128) {
            recentServerMessages.entrySet().removeIf(e -> (nowMs - e.getValue()) > 10_000L);
            if (recentServerMessages.size() >= 128) {
                recentServerMessages.clear();
            }
        }
        Long prevSame = recentServerMessages.put(text, nowMs);
        if (prevSame != null && (nowMs - prevSame) < 10_000L) {
            return;
        }

        final String msgText = text;
        Runnable handle = () -> {
            JsonObject data = new JsonObject();
            data.addProperty("text", msgText);
            for (CompanionInstance inst : serverCompanionManager.getLoadedCompanions()) {
                if (!inst.isJoinedInSession()) continue;
                inst.getEventBus().publish("server_message", msgText, data.deepCopy());
            }
        };
        if (server.isSameThread()) {
            handle.run();
        } else {
            server.execute(handle);
        }
    }

    private boolean canControlCompanions(ServerPlayer sender, CompanionInstance target) {
        if (sender == null || sender.server == null) return false;
        if (sender.hasPermissions(2) || sender.server.isSingleplayerOwner(sender.getGameProfile())) {
            return true;
        }
        String senderName = sender.getGameProfile().getName();
        if (senderName == null || senderName.isBlank()) return false;
        if (target != null) {
            String friend = target.getConfig().getFriendUsername();
            return !friend.isEmpty() && friend.equalsIgnoreCase(senderName);
        }
        String rootFriend = config != null ? config.getFriendUsername() : "";
        return !rootFriend.isEmpty() && rootFriend.equalsIgnoreCase(senderName);
    }

    public void onChatMessageAdded(Component message) {
        if (message == null || this.activeServer != null) return;
        MineFriendConfig cfg = this.config;
        if (cfg == null || !cfg.isStandaloneClientBot()) return;

        // 1. Filter out vanilla system join/leave/death/advancement noise across ALL languages!
        if (message.getContents() instanceof TranslatableContents tc) {
            String key = tc.getKey();
            if (key != null && (key.startsWith("multiplayer.player.joined")
                    || key.startsWith("multiplayer.player.left")
                    || key.startsWith("death.")
                    || key.startsWith("chat.type.advancement")
                    || key.startsWith("commands."))) {
                return;
            }
        }

        String text = message.getString();
        if (text == null || text.isBlank()) return;

        // 2. Standalone client mode strict echo guard BEFORE any control command evaluation
        if (CompanionInstance.matchesRecordedEcho(recentSelfMessages, config.getLastCompanionName(), text)) {
            return;
        }

        // 3. Instant 0ms local emergency commands in standalone client mode (`!mf pause`, `!mf resume`)
        // Strictly scoped to configured friendUsername sender & exact `!mf` body prefix (never arbitrary public chat)
        String friend = cfg.getFriendUsername();
        String parsedSender = extractStandaloneChatSender(text);
        String body = extractStandaloneChatBody(text);
        String[] mfCmd = parseMfControlCommand(body);
        boolean authorizedFriend = !friend.isEmpty() && !parsedSender.isEmpty() && parsedSender.equalsIgnoreCase(friend);
        if (authorizedFriend && mfCmd != null && ("pause".equals(mfCmd[0]) || "resume".equals(mfCmd[0]))) {
            boolean pause = "pause".equals(mfCmd[0]);
            if (jsBrain != null) {
                jsBrain.setPaused(pause);
            }
            JsonObject ctlData = new JsonObject();
            ctlData.addProperty("source", "player_command");
            ctlData.addProperty("sender", parsedSender);
            eventBus.publish(pause ? "brain_paused" : "brain_resumed",
                    parsedSender + (pause ? " paused companion via !mf pause" : " resumed companion via !mf resume"),
                    ctlData);
            return;
        }

        JsonObject data = new JsonObject();
        data.addProperty("text", text);
        eventBus.publish("chat_message", text, data);
        if (agentState != null) {
            agentState.pushStm("chat_in", text, 0, 0, 0);
        }
    }

    /**
     * Parses a canonical {@code !mf <leave|despawn|pause|resume> [target...]} control command at exact token boundaries.
     * Returns a 2-element array {@code [verb, normalizedTargetArg]} or {@code null}.
     */
    public static String[] parseMfControlCommand(String raw) {
        if (raw == null) return null;
        String trimmed = raw.trim().toLowerCase(Locale.ROOT);
        if (!trimmed.startsWith("!mf") || trimmed.length() <= 3 || !Character.isWhitespace(trimmed.charAt(3))) {
            return null;
        }
        String afterPrefix = trimmed.substring(4).trim();
        if (afterPrefix.isEmpty()) return null;
        int spaceIdx = -1;
        for (int i = 0; i < afterPrefix.length(); i++) {
            if (Character.isWhitespace(afterPrefix.charAt(i))) {
                spaceIdx = i;
                break;
            }
        }
        String verb = spaceIdx >= 0 ? afterPrefix.substring(0, spaceIdx) : afterPrefix;
        if (!"leave".equals(verb) && !"despawn".equals(verb) && !"pause".equals(verb) && !"resume".equals(verb)) {
            return null;
        }
        String targetArg = spaceIdx >= 0 ? afterPrefix.substring(spaceIdx).trim() : "";
        return new String[]{verb, targetArg};
    }

    public static boolean matchesMfTarget(String targetArg, String key, String displayName) {
        if (targetArg == null || targetArg.isBlank()) {
            return true;
        }
        java.util.Set<String> tokens = new java.util.HashSet<>(
                java.util.Arrays.asList(targetArg.trim().toLowerCase(Locale.ROOT).split("\\s+")));
        String keyLower = key == null ? "" : key.trim().toLowerCase(Locale.ROOT);
        String dispLower = displayName == null ? "" : displayName.trim().toLowerCase(Locale.ROOT);
        return (!keyLower.isEmpty() && tokens.contains(keyLower))
                || (!dispLower.isEmpty() && tokens.contains(dispLower));
    }

    public static String extractStandaloneChatSender(String raw) {
        String s = raw == null ? "" : raw.trim();
        if (s.startsWith("<")) {
            int close = s.indexOf('>');
            if (close > 1) return s.substring(1, close).trim();
        }
        if (s.startsWith("[")) {
            int close = s.indexOf(']');
            if (close > 1) return s.substring(1, close).trim();
        }
        int colon = s.indexOf(": ");
        if (colon > 0 && colon <= 24) {
            return s.substring(0, colon).trim();
        }
        return "";
    }

    public static String extractStandaloneChatBody(String raw) {
        String s = raw == null ? "" : raw.trim();
        if (s.startsWith("<")) {
            int close = s.indexOf('>');
            if (close > 1 && close + 1 < s.length()) return s.substring(close + 1).trim();
        }
        if (s.startsWith("[")) {
            int close = s.indexOf(']');
            if (close > 1 && close + 1 < s.length()) return s.substring(close + 1).trim();
        }
        int colon = s.indexOf(": ");
        if (colon > 0 && colon <= 24) {
            return s.substring(colon + 2).trim();
        }
        return s;
    }

    public <T> T callOnServerThread(MinecraftServer server, Callable<T> task, long timeoutMs) throws Exception {
        if (server.isSameThread()) {
            return task.call();
        }
        CompletableFuture<T> future = new CompletableFuture<>();
        server.execute(() -> {
            if (future.isCancelled()) {
                return;
            }
            try {
                future.complete(task.call());
            } catch (Throwable t) {
                future.completeExceptionally(t);
            }
        });
        try {
            return future.get(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (TimeoutException te) {
            future.cancel(false);
            throw te;
        } catch (InterruptedException ie) {
            future.cancel(false);
            Thread.currentThread().interrupt();
            throw ie;
        }
    }

    public <T> T callOnMainThread(Callable<T> task, long timeoutMs) throws Exception {
        ClientBridge cb = this.clientBridge;
        if (cb == null) {
            throw new IllegalStateException("Standalone client runtime is unavailable on a Dedicated Server.");
        }
        return cb.callOnMainThread(task, timeoutMs);
    }

    public JsonObject buildCurrentWorldSnapshot(int entityRadius, int blockRadius) throws Exception {
        return buildCurrentWorldSnapshot(serverCompanionManager.resolveDefaultCompanionIfSingle(), entityRadius, blockRadius);
    }

    public JsonObject buildCurrentWorldSnapshot(CompanionInstance target, int entityRadius, int blockRadius) throws Exception {
        return buildCurrentWorldSnapshot(target, entityRadius, blockRadius, true);
    }

    public JsonObject buildCurrentWorldSnapshot(CompanionInstance target, int entityRadius, int blockRadius, boolean includeScene) throws Exception {
        MinecraftServer srv = this.activeServer;
        if (srv != null) {
            return callOnServerThread(srv, () -> {
                if (target != null && target.hasLivingCompanion()) {
                    CompanionServerPlayer bot = target.getCompanion();
                    ServerPlayer human = ServerCompanionManager.findHumanFriend(srv, target.getConfig());
                    JsonObject snap = dev.minefriend.world.WorldSnapshotService.buildServerCompanionSnapshot(bot, human, entityRadius, blockRadius);
                    snap.add("presence", target.getPresenceStatusJson());
                    snap.add("nearby_companions", buildNearbyCompanionsJson(target));
                    if (includeScene) {
                        var sc = dev.minefriend.world.SceneSensorService.buildScene(
                                bot.serverLevel(), bot, target.getWorldMap(), target.getAgentState());
                        snap.add("scene", sc.scene());
                        snap.addProperty("_scene_sig", sc.signature());
                    }
                    return snap;
                }
                JsonObject unspawned = new JsonObject();
                unspawned.addProperty("mode", "singleplayer_or_local_server");
                unspawned.addProperty("in_world", false);
                if (target != null) {
                    unspawned.add("presence", target.getPresenceStatusJson());
                } else {
                    JsonObject emptyPres = new JsonObject();
                    emptyPres.addProperty("joined", false);
                    emptyPres.addProperty("alive", false);
                    emptyPres.addProperty("awaiting_respawn", false);
                    unspawned.add("presence", emptyPres);
                }
                unspawned.add("nearby_companions", buildNearbyCompanionsJson(target));
                MineFriendConfig effCfg = target != null ? target.getConfig() : config;
                ServerPlayer human = ServerCompanionManager.findHumanFriend(srv, effCfg);
                if (human != null) {
                    var dimType = human.serverLevel().dimensionType();
                    long dayTicks = human.serverLevel().getDayTime() % 24000L;
                    unspawned.addProperty("host_player", human.getGameProfile().getName());
                    unspawned.addProperty("dimension", human.serverLevel().dimension().location().toString());
                    unspawned.addProperty("day_time_ticks", dayTicks);
                    unspawned.addProperty("has_sky_light", dimType.hasSkyLight());
                    unspawned.addProperty("has_fixed_time", dimType.hasFixedTime());
                    unspawned.addProperty("has_ceiling", dimType.hasCeiling());
                    unspawned.addProperty("is_night", dimType.hasSkyLight() && !dimType.hasFixedTime() && dayTicks >= 13000L && dayTicks <= 23000L);
                }
                return unspawned;
            }, 5000L);
        }
        ClientBridge cb = this.clientBridge;
        if (cb == null) {
            throw new IllegalStateException("Standalone client runtime is unavailable.");
        }
        return cb.buildStandaloneSnapshot(this, entityRadius, blockRadius);
    }

    public dev.minefriend.world.SceneSensorService.SceneResult buildSceneOnMainThread(CompanionInstance target) {
        MinecraftServer srv = this.activeServer;
        if (srv == null || target == null || !target.hasLivingCompanion()) {
            return null;
        }
        try {
            return callOnServerThread(srv, () -> {
                CompanionServerPlayer bot = target.getCompanion();
                if (bot == null || bot.isRemoved()) return null;
                return dev.minefriend.world.SceneSensorService.buildScene(
                        bot.serverLevel(), bot, target.getWorldMap(), target.getAgentState());
            }, 2000L);
        } catch (Exception ignored) {
            return null;
        }
    }

    public JsonArray buildNearbyCompanionsJson(CompanionInstance selfTarget) {
        return CompanionPeerRelay.buildNearbyCompanionsJson(this, serverCompanionManager, selfTarget);
    }

    public void dispatchCompanionChatToPeers(CompanionInstance sender, CompanionServerPlayer senderBot, String text) {
        CompanionPeerRelay.dispatchCompanionChatToPeers(serverCompanionManager, sender, senderBot, text);
    }

    public List<String> dispatchPeerSpeechToNearbyPeers(
            CompanionInstance sender,
            CompanionServerPlayer senderBot,
            String voiceText,
            boolean voiceAudioPlayed
    ) {
        return CompanionPeerRelay.dispatchPeerSpeechToNearbyPeers(
                serverCompanionManager, sender, senderBot, voiceText, voiceAudioPlayed);
    }

    public List<String> dispatchPeerMessage(
            CompanionInstance sender,
            String rawTo,
            String text,
            JsonObject payloadOrNull
    ) {
        return CompanionPeerRelay.dispatchPeerMessage(serverCompanionManager, sender, rawTo, text, payloadOrNull);
    }

    public JsonObject sendChatAndGesture(CompanionInstance target, String chatText, String voiceText, String gesture, String heardSummary) throws Exception {
        return sendChatAndGesture(target, chatText, voiceText, gesture, heardSummary, null, null);
    }

    public JsonObject sendChatAndGesture(
            CompanionInstance target,
            String chatText,
            String voiceText,
            String gesture,
            String heardSummary,
            String toPeer,
            JsonObject peerPayload
    ) throws Exception {
        MinecraftServer srv = this.activeServer;
        if (srv != null) {
            if (target == null) {
                throw new IllegalArgumentException("No companion target resolved for send_chat_and_gesture.");
            }
            return callOnServerThread(srv, () -> {
                String speakerName = target.getCurrentIdentityName();
                CompanionServerPlayer livingBot = target.hasLivingCompanion() ? target.getCompanion() : null;
                double bx = livingBot != null ? livingBot.getX() : 0.0;
                double by = livingBot != null ? livingBot.getY() : 0.0;
                double bz = livingBot != null ? livingBot.getZ() : 0.0;

                boolean recordedVoiceStm = false;
                if (heardSummary != null && !heardSummary.isBlank()) {
                    String cleanHeard = heardSummary.trim();
                    target.getAgentState().pushStm("voice_in", cleanHeard, bx, by, bz);
                    JsonObject vtData = new JsonObject();
                    vtData.addProperty("transcript", cleanHeard);
                    vtData.addProperty("source", "sensory");
                    vtData.addProperty("exclude_cursor", "sensory");
                    target.getEventBus().publish("voice_transcript", cleanHeard, vtData);
                    recordedVoiceStm = true;
                }

                String trimmedChat = chatText != null ? chatText.trim() : "";
                String trimmedTo = toPeer != null ? toPeer.trim() : "";
                List<String> deliveredPeers = List.of();
                boolean commandBlocked = false;
                if (!trimmedTo.isEmpty()) {
                    deliveredPeers = dispatchPeerMessage(target, trimmedTo, trimmedChat, peerPayload);
                } else if (!trimmedChat.isEmpty()) {
                    if (trimmedChat.startsWith("/")) {
                        boolean allowedCmd = this.config != null && this.config.isAllowSlashCommands();
                        if (!allowedCmd) {
                            commandBlocked = true;
                            Constants.LOG.warn("Blocked slash command from companion '{}': {} (allowSlashCommands=false)",
                                    speakerName, trimmedChat);
                        } else if (livingBot != null) {
                            target.markSelfChatSent(trimmedChat);
                            srv.getCommands().performPrefixedCommand(
                                    livingBot.createCommandSourceStack().withPermission(Math.min(2, srv.getProfilePermissions(livingBot.getGameProfile()))),
                                    trimmedChat.substring(1));
                            target.getEventBus().logActivity("Executed command: " + trimmedChat);
                        }
                    } else {
                        target.markSelfChatSent(trimmedChat);
                        srv.getPlayerList().broadcastSystemMessage(
                                Component.literal("<" + speakerName + "> " + trimmedChat), false);
                        dispatchCompanionChatToPeers(target, livingBot, trimmedChat);
                        target.getEventBus().logActivity("Said in chat: " + trimmedChat);
                        target.getAgentState().pushStm("chat_out", speakerName + ": " + trimmedChat, bx, by, bz);
                    }
                }

                // Optional 3D voice output via external TTS addon mod + Simple Voice Chat
                String trimmedVoice = voiceText != null ? voiceText.trim() : "";
                boolean voiceSpoken = false;
                String voiceNote = "";
                List<String> heardByPeers = List.of();
                if (!trimmedVoice.isEmpty()) {
                    VoiceBridge bridge = MineFriendVoiceApi.getVoiceBridge();
                    MineFriendTtsHook tts = MineFriendVoiceApi.getTtsHook();
                    boolean canSpeakAtDeath = livingBot == null && target.isAwaitingRespawn() && target.getLastDeathPos() != null;
                    if (livingBot == null && !canSpeakAtDeath) {
                        voiceNote = "Companion must be joined in the world (alive or awaiting respawn) to speak in 3D voice.";
                    } else if (bridge == null || !bridge.isSvcActive()) {
                        voiceNote = "Simple Voice Chat mod is not installed or active in this world.";
                    } else if (tts == null) {
                        voiceNote = "Optional minefriend-tts addon mod is not installed in mods/.";
                    } else if (!tts.isReady(target.getWorkspaceDir())) {
                        voiceNote = "TTS addon is installed but currently disabled or unconfigured (check mine-friend/tts/config.json).";
                    } else {
                        UUID voiceUuid = livingBot != null ? livingBot.getUUID() : target.getStableIdentityUuid();
                        voiceSpoken = tts.speakAsync(voiceUuid, speakerName, trimmedVoice, target.getWorkspaceDir(), bridge);
                        if (voiceSpoken) {
                            target.getEventBus().logActivity("Spoke in 3D voice: " + trimmedVoice);
                            if (!trimmedVoice.equals(trimmedChat)) {
                                target.getAgentState().pushStm("voice_out", speakerName + " (voice): " + trimmedVoice, bx, by, bz);
                            }
                        } else {
                            voiceNote = "TTS addon declined to queue speech.";
                        }
                    }
                    if (livingBot != null) {
                        heardByPeers = dispatchPeerSpeechToNearbyPeers(target, livingBot, trimmedVoice, voiceSpoken);
                        if (!voiceSpoken && !heardByPeers.isEmpty()) {
                            target.getEventBus().logActivity("Spoke nearby (peer transcript): " + trimmedVoice);
                            if (!trimmedVoice.equals(trimmedChat)) {
                                target.getAgentState().pushStm("voice_out", speakerName + " (voice): " + trimmedVoice, bx, by, bz);
                            }
                        }
                    }
                }

                boolean gesturePlayed = false;
                if (gesture != null && !gesture.isBlank() && !"none".equalsIgnoreCase(gesture)
                        && livingBot != null) {
                    ServerPlayer human = ServerCompanionManager.findHumanFriend(srv, target.getConfig());
                    livingBot.startGesture(gesture, human);
                    gesturePlayed = true;
                    target.getEventBus().logActivity("Performed gesture: " + gesture);
                }

                JsonObject res = new JsonObject();
                res.addProperty("ok", true);
                res.addProperty("companion", speakerName);
                res.addProperty("speaker", speakerName);
                res.addProperty("alive", livingBot != null);
                res.addProperty("awaiting_respawn", target.isAwaitingRespawn());
                if (commandBlocked) {
                    res.addProperty("command_blocked", true);
                    res.addProperty("sent_text", "");
                } else {
                    res.addProperty("sent_text", trimmedTo.isEmpty() ? trimmedChat : "");
                }
                if (!trimmedTo.isEmpty()) {
                    res.addProperty("to", trimmedTo);
                    JsonArray pmArr = new JsonArray();
                    for (String p : deliveredPeers) pmArr.add(p);
                    res.add("peer_message_delivered_to", pmArr);
                }
                res.addProperty("voice_spoken", voiceSpoken);
                if (!trimmedVoice.isEmpty()) {
                    res.addProperty("voice_text", trimmedVoice);
                    JsonArray psArr = new JsonArray();
                    for (String p : heardByPeers) psArr.add(p);
                    res.add("peer_speech_delivered_to", psArr);
                }
                if (!voiceNote.isEmpty()) {
                    res.addProperty("voice_note", voiceNote);
                }
                res.addProperty("gesture_played", gesturePlayed ? gesture : "none");
                if (recordedVoiceStm) {
                    res.addProperty("recorded_voice_stm", true);
                }
                return res;
            }, 5000L);
        }

        if (toPeer != null && !toPeer.isBlank()) {
            throw new IllegalArgumentException("Direct peer messaging ('to') requires a running local or dedicated server.");
        }
        ClientBridge cb = this.clientBridge;
        if (cb == null) {
            throw new IllegalStateException("Bot is not currently inside a world.");
        }
        return cb.sendStandaloneChatAndGesture(this, chatText, voiceText, gesture, heardSummary);
    }

    public JsonObject joinAsIdentity(CompanionInstance target, String name, boolean slimArms, String mojangSkinUsername) throws Exception {
        MinecraftServer srv = this.activeServer;
        if (srv == null) {
            throw new IllegalStateException("No Singleplayer world or local server is open yet. Wait for the player to open their world, or use action='connect' for a remote server.");
        }
        SkinWorkshopService.SignedTextureProperty signed = null;
        if (mojangSkinUsername != null && !mojangSkinUsername.isBlank()) {
            signed = SkinWorkshopService.fetchMojangSignedSkin(mojangSkinUsername);
        }
        final var finalSigned = signed;
        return callOnServerThread(srv, () -> {
            CompanionServerPlayer bot = target.joinWorld(srv, name, slimArms, finalSigned);
            target.getAgentState().pushStm("presence", "Joined world as " + bot.getGameProfile().getName(), bot.getX(), bot.getY(), bot.getZ());
            if (config != null) {
                config.setLastIdentity(bot.getGameProfile().getName(), slimArms);
            }
            JsonObject res = new JsonObject();
            res.addProperty("ok", true);
            res.addProperty("companion_key", target.getKey());
            res.addProperty("joined_as", bot.getGameProfile().getName());
            res.addProperty("slim_arms", slimArms);
            res.addProperty("x", Math.round(bot.getX() * 10.0) / 10.0);
            res.addProperty("y", Math.round(bot.getY() * 10.0) / 10.0);
            res.addProperty("z", Math.round(bot.getZ() * 10.0) / 10.0);
            return res;
        }, 6000L);
    }

    public JsonObject respawnCompanion(CompanionInstance target) throws Exception {
        MinecraftServer srv = this.activeServer;
        if (srv == null) {
            throw new IllegalStateException("No local server is running.");
        }
        return callOnServerThread(srv, () -> {
            CompanionServerPlayer bot = target.respawnCompanion(srv);
            target.getAgentState().pushStm("presence", "Respawned as " + bot.getGameProfile().getName(), bot.getX(), bot.getY(), bot.getZ());
            JsonObject res = new JsonObject();
            res.addProperty("ok", true);
            res.addProperty("companion_key", target.getKey());
            res.addProperty("respawned_as", bot.getGameProfile().getName());
            res.addProperty("health", bot.getHealth());
            res.addProperty("x", Math.round(bot.getX() * 10.0) / 10.0);
            res.addProperty("y", Math.round(bot.getY() * 10.0) / 10.0);
            res.addProperty("z", Math.round(bot.getZ() * 10.0) / 10.0);
            return res;
        }, 5000L);
    }

    public JsonObject leaveWorld(CompanionInstance target) throws Exception {
        MinecraftServer srv = this.activeServer;
        if (srv == null) {
            JsonObject res = new JsonObject();
            res.addProperty("ok", true);
            res.addProperty("status", "not_in_world");
            return res;
        }
        return callOnServerThread(srv, () -> {
            target.leaveWorld(srv);
            target.getAgentState().pushStm("presence", "Left world (" + target.getDisplayName() + ")", 0, 0, 0);
            JsonObject res = new JsonObject();
            res.addProperty("ok", true);
            res.addProperty("companion_key", target.getKey());
            res.addProperty("status", "left_world");
            return res;
        }, 5000L);
    }

    public JsonObject connectToServer(String host, int port, boolean isLan) throws Exception {
        ClientBridge cb = this.clientBridge;
        if (cb == null) {
            throw new IllegalStateException("connect is only supported on a Minecraft client.");
        }
        return cb.connectToServer(host, port, isLan);
    }

    public JsonObject disconnectFromWorld() throws Exception {
        if (activeServer != null) {
            CompanionInstance def = serverCompanionManager.resolveDefaultCompanionIfSingle();
            if (def != null) {
                return leaveWorld(def);
            }
            for (CompanionInstance inst : serverCompanionManager.getLoadedCompanions()) {
                leaveWorld(inst);
            }
            JsonObject res = new JsonObject();
            res.addProperty("ok", true);
            res.addProperty("status", "left_world");
            return res;
        }
        ClientBridge cb = this.clientBridge;
        if (cb == null) {
            throw new IllegalStateException("Standalone client runtime is unavailable.");
        }
        return cb.disconnectStandalone();
    }
}
