package dev.minefriend.server;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.authlib.GameProfile;
import com.mojang.math.Transformation;
import dev.minefriend.Constants;
import dev.minefriend.MineFriendRuntime;
import dev.minefriend.brain.BotHardwareBridge;
import dev.minefriend.brain.DefaultBrainLibrary;
import dev.minefriend.brain.JsBrainEngine;
import dev.minefriend.brain.SkillPackService;
import dev.minefriend.config.MineFriendConfig;
import dev.minefriend.events.EventBusQueue;
import dev.minefriend.memory.AgentStateService;
import dev.minefriend.memory.AtomicFileStore;
import dev.minefriend.memory.WorldMapService;
import dev.minefriend.mixin.DisplayAccessor;
import dev.minefriend.mixin.TextDisplayAccessor;
import dev.minefriend.skin.SkinWorkshopService;
import dev.minefriend.world.WorldSnapshotService;
import net.minecraft.ChatFormatting;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.CommonListenerCookie;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.entity.Display;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.NeutralMob;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.monster.Enemy;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.portal.DimensionTransition;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import org.joml.Quaternionf;
import org.joml.Vector3f;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Isolated per-companion runtime holding its own workspace ({@code mine-friend/companions/<key>/}),
 * authentication token, PIANO memory, EventBusQueue, 20Hz JS brain, StateDiffTracker,
 * physical {@link CompanionServerPlayer} body, and floating vanilla {@link Display.TextDisplay} status indicator.
 */
public final class CompanionInstance {
    public static final String OVERHEAD_TAG = "minefriend_overhead_status";

    private static final Gson PRETTY_GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final SecureRandom SECURE_RNG = new SecureRandom();
    private static final long THINKING_TIMEOUT_MS = 90_000L;

    public record OverheadStatus(String kind, String text, ChatFormatting color) {}

    public record AuthRecord(String displayName, String token, long createdAtMs, boolean newlyCreated) {}

    private static final class CursorWaitState {
        final AtomicInteger active = new AtomicInteger(0);
        volatile boolean thinkingActive = false;
        volatile long lastExitMs = 0L;
    }

    private final String key;
    private volatile String displayName;
    private final Path workspaceDir;
    private final MineFriendConfig config;
    private final AgentStateService agentState;
    private final WorldMapService worldMap;
    private final EventBusQueue eventBus;
    private final JsBrainEngine jsBrain;
    private final StateDiffTracker stateDiffTracker;
    private final BotHardwareBridge hardwareBridge;
    private final ConcurrentHashMap<String, Long> recentSelfMessages = new ConcurrentHashMap<>();
    private static final long SELF_ECHO_TTL_MS = 8000L;
    private static final int MAX_SELF_ECHO_ENTRIES = 32;
    private final String authToken;
    private final boolean newlyCreated;

    // Physical server player lifecycle
    private CompanionServerPlayer companion;
    private FakeClientConnection fakeConnection;
    private boolean currentSlimArms = false;
    private SkinWorkshopService.SignedTextureProperty currentSignedSkin = null;
    private boolean awaitingRespawn = false;
    private int sessionDeathCount = 0;
    private String lastDeathMessage = "";
    private Vec3 lastDeathPos = null;
    private String lastDeathDimension = "";
    private float lastHealth = -1.0f;
    private long lastMinorDamageEventMs = 0L;
    private long lastDrownEventMs = 0L;
    private long lastConsumedBuildSeq = 0L;
    private final ActionStallTracker actionStallTracker = new ActionStallTracker();
    private long lastGoalEvalMs = 0L;
    private java.util.UUID lastObservedFriendUuid = null;
    private String lastObservedFriendDim = "";
    private boolean hasObservedFriendBaseline = false;
    private boolean lastObsFriendFlying = false;
    private boolean lastObsFriendFallFlying = false;
    private boolean lastObsFriendPassenger = false;
    private String lastObsFriendVehicle = "";
    private boolean lastObsFriendAlive = true;
    private int consecutiveAirborneHoverTicks = 0;
    private long lastFriendFlightEventMs = 0L;
    private long lastFriendGlideEventMs = 0L;
    private long lastFriendVehicleEventMs = 0L;
    private long lastFriendLosSeenMs = 0L;

    // Overhead TextDisplay status state
    private volatile String customStatusLabel = "";
    private volatile long customStatusExpiresAtMs = 0L;
    private volatile String learningSkillLabel = "";
    private volatile long learningSkillExpiresAtMs = 0L;
    private volatile long listeningUntilMs = 0L;
    private volatile UUID attentionSpeakerUuid = null;
    private volatile long attentionUntilMs = 0L;

    // Auto-respawn & death-loop guard
    private static final long MAX_RESPAWN_DEFERRAL_MS = 300_000L;
    private volatile long awaitingRespawnSinceMs = 0L;
    private volatile long awaitingRespawnInitialMs = 0L;
    private volatile long lastAliveSinceMs = 0L;
    private volatile int consecutiveAutoRespawns = 0;

    // Event-driven perception caches (item_received, hostile_noticed, novel_block_seen)
    private String pendingPickupFrom = "";
    private long pendingPickupWindowStartMs = 0L;
    private final Map<String, Integer> pendingPickupCounts = new LinkedHashMap<>();
    private final Map<Integer, Long> noticedHostilesExpiryMs = new LinkedHashMap<>();
    private long lastHostileCheckMs = 0L;
    private long lastHostileEventMs = 0L;
    private int novelBlockBaselineRemaining = 2;
    private boolean novelHasLastPos = false;
    private double novelLastX = 0.0;
    private double novelLastY = 0.0;
    private double novelLastZ = 0.0;
    private float novelLastYaw = 0.0f;
    private long lastNovelScanMs = 0L;
    private long lastNovelBlockEventMs = 0L;
    private final java.util.Map<String, CursorWaitState> cursorWaits = java.util.Collections.synchronizedMap(
            new java.util.LinkedHashMap<>(16, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(java.util.Map.Entry<String, CursorWaitState> eldest) {
                    return size() > 64;
                }
            });
    private Display.TextDisplay overheadDisplay;
    private String lastRenderedOverheadKey = "";

    public CompanionInstance(
            String key,
            String displayName,
            Path workspaceDir,
            MineFriendConfig rootConfig,
            MineFriendRuntime runtime,
            String optionalInitialToken
    ) {
        this(key, displayName, workspaceDir, rootConfig, runtime, optionalInitialToken, null, null);
    }

    public CompanionInstance(
            String key,
            String displayName,
            Path workspaceDir,
            MineFriendConfig rootConfig,
            MineFriendRuntime runtime,
            String optionalInitialToken,
            WorldMapService sharedWorldMap
    ) {
        this(key, displayName, workspaceDir, rootConfig, runtime, optionalInitialToken, sharedWorldMap, null);
    }

    public CompanionInstance(
            String key,
            String displayName,
            Path workspaceDir,
            MineFriendConfig rootConfig,
            MineFriendRuntime runtime,
            String optionalInitialToken,
            WorldMapService sharedWorldMap,
            String optionalBrainProfile
    ) {
        this.key = key;
        this.workspaceDir = workspaceDir;
        this.config = MineFriendConfig.loadCompanion(workspaceDir, rootConfig);

        String resolvedName = clampName(displayName);
        if (resolvedName.isEmpty() && !config.getLastCompanionName().isEmpty()) {
            resolvedName = clampName(config.getLastCompanionName());
        }
        AuthRecord auth = ensureAuthFile(workspaceDir, resolvedName, optionalInitialToken);
        if (resolvedName.isEmpty() && !auth.displayName().isEmpty()) {
            resolvedName = clampName(auth.displayName());
        }
        if (resolvedName.isEmpty()) {
            resolvedName = key;
        }
        this.displayName = resolvedName;
        this.authToken = auth.token();
        this.newlyCreated = auth.newlyCreated();

        if (this.newlyCreated && optionalBrainProfile != null && !optionalBrainProfile.isBlank()) {
            String cleanProfile = dev.minefriend.brain.SkillPackService.isTabulaRasaProfile(optionalBrainProfile)
                    ? dev.minefriend.brain.SkillPackService.PROFILE_TABULA_RASA
                    : optionalBrainProfile.trim().toLowerCase(Locale.ROOT);
            this.config.setBrainProfile(cleanProfile);
            Path externalPacksRoot = rootConfig != null && rootConfig.getBaseDir() != null
                    ? rootConfig.getBaseDir().resolve("skill_packs")
                    : null;
            this.config.setActiveBehavior(
                    dev.minefriend.brain.SkillPackService.resolveDefaultBehavior(cleanProfile, externalPacksRoot));
        }

        if (!this.displayName.equals(config.getLastCompanionName())) {
            config.setLastIdentity(this.displayName, config.isLastSlimArms());
        }
        SkinWorkshopService.registerModelPreference(this.displayName, config.isLastSlimArms());

        this.agentState = new AgentStateService(workspaceDir);
        this.worldMap = new WorldMapService(workspaceDir, sharedWorldMap);
        this.eventBus = new EventBusQueue();
        this.jsBrain = new JsBrainEngine(this.config, this.eventBus);
        this.jsBrain.setAgentStateService(this.agentState);
        this.agentState.demoteActiveSelfGoalsOnStartup();
        if (this.jsBrain.getTaskQueueSize() == 0 && "behaviors/kernel".equals(this.jsBrain.getActiveBehaviorName())) {
            JsonObject intent = this.agentState.getWmCopy().getAsJsonObject("intention");
            if (intent != null && intent.has("status") && "active".equals(intent.get("status").getAsString())) {
                this.agentState.patchIntentionStatus("idle", "restarted");
            }
        }
        this.stateDiffTracker = new StateDiffTracker();
        this.hardwareBridge = new BotHardwareBridge(
                runtime,
                null,
                this.agentState,
                this.eventBus,
                this.jsBrain,
                this.worldMap,
                this::markSelfChatSent
        );
    }

    public static AuthRecord ensureAuthFile(Path companionDir, String displayName, String optionalToken) {
        Path authFile = companionDir.resolve("auth.json");
        String rawAuth = AtomicFileStore.readStringWithBackupFallback(authFile, s -> {
            try {
                JsonObject obj = JsonParser.parseString(s).getAsJsonObject();
                return obj.has("token") && obj.get("token").isJsonPrimitive()
                        && !obj.get("token").getAsString().trim().isEmpty();
            } catch (Exception e) {
                return false;
            }
        });
        if (rawAuth != null) {
            try {
                JsonObject obj = JsonParser.parseString(rawAuth).getAsJsonObject();
                String storedName = obj.has("displayName") && obj.get("displayName").isJsonPrimitive()
                        ? obj.get("displayName").getAsString() : displayName;
                String token = obj.get("token").getAsString().trim();
                long created = obj.has("createdAtMs") && obj.get("createdAtMs").isJsonPrimitive()
                        ? obj.get("createdAtMs").getAsLong() : System.currentTimeMillis();
                return new AuthRecord(storedName, token, created, false);
            } catch (Exception e) {
                Constants.LOG.warn("Failed reading {}/auth.json, regenerating token", companionDir.getFileName(), e);
            }
        }

        String token = (optionalToken != null && !optionalToken.isBlank())
                ? optionalToken.trim()
                : generateRandomToken();
        long created = System.currentTimeMillis();
        try {
            Files.createDirectories(companionDir);
            JsonObject out = new JsonObject();
            out.addProperty("displayName", displayName == null ? "" : displayName);
            out.addProperty("token", token);
            out.addProperty("createdAtMs", created);
            AtomicFileStore.writeUtf8Atomic(authFile, PRETTY_GSON.toJson(out) + "\n");
        } catch (IOException e) {
            Constants.LOG.warn("Failed saving {}/auth.json", companionDir.getFileName(), e);
        }
        return new AuthRecord(displayName, token, created, true);
    }

    private static String generateRandomToken() {
        byte[] buf = new byte[16];
        SECURE_RNG.nextBytes(buf);
        StringBuilder sb = new StringBuilder(32);
        for (byte b : buf) {
            sb.append(String.format(Locale.ROOT, "%02x", b));
        }
        return sb.toString();
    }

    public String getKey() { return key; }
    public String getDisplayName() { return displayName; }
    public Path getWorkspaceDir() { return workspaceDir; }
    public MineFriendConfig getConfig() { return config; }
    public AgentStateService getAgentState() { return agentState; }
    public WorldMapService getWorldMap() { return worldMap; }
    public EventBusQueue getEventBus() { return eventBus; }
    public JsBrainEngine getJsBrain() { return jsBrain; }
    public StateDiffTracker getStateDiffTracker() { return stateDiffTracker; }
    public BotHardwareBridge getHardwareBridge() { return hardwareBridge; }
    public String getAuthToken() { return authToken; }
    public boolean isNewlyCreated() { return newlyCreated; }

    public boolean matchesToken(String candidate) {
        if (candidate == null || authToken == null || authToken.isEmpty()) return false;
        byte[] a = candidate.trim().getBytes(StandardCharsets.UTF_8);
        byte[] b = authToken.getBytes(StandardCharsets.UTF_8);
        return MessageDigest.isEqual(a, b);
    }

    public void markSelfChatSent(String text) {
        recordEchoMessage(recentSelfMessages, text);
    }

    public boolean isOwnChatMessage(String rawChatText) {
        return matchesRecordedEcho(recentSelfMessages, getCurrentIdentityName(), rawChatText);
    }

    public static void recordEchoMessage(ConcurrentHashMap<String, Long> echoMap, String text) {
        if (echoMap == null || text == null || text.isBlank()) return;
        long now = System.currentTimeMillis();
        pruneEchoMap(echoMap, now);
        while (echoMap.size() >= MAX_SELF_ECHO_ENTRIES) {
            String firstKey = echoMap.keySet().stream().findFirst().orElse(null);
            if (firstKey == null) break;
            echoMap.remove(firstKey);
        }
        echoMap.put(text.trim(), now);
    }

    public static boolean matchesRecordedEcho(ConcurrentHashMap<String, Long> echoMap, String identityName, String rawChatText) {
        if (rawChatText == null || rawChatText.isBlank()) return false;
        long now = System.currentTimeMillis();
        if (echoMap != null) {
            pruneEchoMap(echoMap, now);
        }
        String trimmed = rawChatText.trim();
        String name = identityName != null ? identityName.trim() : "";

        // Tagged player message: "<Name> body" or "[Name] body"
        if (trimmed.startsWith("<") || trimmed.startsWith("[")) {
            char closeChar = trimmed.startsWith("<") ? '>' : ']';
            int closeIdx = trimmed.indexOf(closeChar);
            if (closeIdx > 1 && closeIdx + 1 < trimmed.length() && trimmed.charAt(closeIdx + 1) == ' ') {
                String tagName = trimmed.substring(1, closeIdx).trim();
                String body = trimmed.substring(closeIdx + 2).trim();
                if (!name.isEmpty() && tagName.equalsIgnoreCase(name)) {
                    if (echoMap != null) echoMap.remove(body);
                    return true;
                }
                return false;
            }
        }
        if (!name.isEmpty() && (trimmed.startsWith("<" + name + ">") || trimmed.startsWith("[" + name + "]"))) {
            return true;
        }
        return echoMap != null && echoMap.remove(trimmed) != null;
    }

    private static void pruneEchoMap(ConcurrentHashMap<String, Long> echoMap, long nowMs) {
        echoMap.entrySet().removeIf(e -> nowMs - e.getValue() > SELF_ECHO_TTL_MS);
    }

    // ==================== LIFECYCLE & PRESENCE ====================

    public synchronized CompanionServerPlayer getCompanion() { return companion; }

    public synchronized boolean hasLivingCompanion() {
        return companion != null && !companion.isRemoved() && !companion.isDeadOrDying()
                && !awaitingRespawn && (fakeConnection == null || fakeConnection.isConnected());
    }

    public synchronized boolean isJoinedInSession() {
        return companion != null || awaitingRespawn;
    }

    public synchronized boolean isAwaitingRespawn() {
        return awaitingRespawn || (companion != null && companion.isDeadOrDying());
    }

    public synchronized String getCurrentIdentityName() {
        return companion != null ? companion.getGameProfile().getName() : displayName;
    }

    public synchronized Vec3 getLastDeathPos() { return lastDeathPos; }
    public synchronized String getLastDeathDimension() { return lastDeathDimension != null ? lastDeathDimension : ""; }
    public synchronized UUID getStableIdentityUuid() {
        if (companion != null) {
            return companion.getUUID();
        }
        String base = (displayName != null && !displayName.isBlank()) ? displayName : key;
        return UUID.nameUUIDFromBytes(("MineFriendIdentity:" + base).getBytes(StandardCharsets.UTF_8));
    }
    public synchronized int getSessionDeathCount() { return sessionDeathCount; }
    public synchronized String getLastDeathMessage() { return lastDeathMessage; }

    public synchronized CompanionServerPlayer joinWorld(
            MinecraftServer server,
            String chosenName,
            boolean slimArms,
            SkinWorkshopService.SignedTextureProperty signedSkinOrNull
    ) {
        String name = clampName(chosenName);
        if (name.isEmpty()) {
            name = this.displayName;
        }
        if (name.isEmpty()) {
            throw new IllegalArgumentException("Identity name is required to join the world.");
        }
        validateCompanionIdentityName(server, name, config);

        if (companion != null && !companion.isRemoved() && !companion.getGameProfile().getName().equalsIgnoreCase(name)) {
            leaveWorld(server);
        } else if (hasLivingCompanion()) {
            return companion;
        }
        discardOverheadDisplay();
        if (companion != null) {
            if (fakeConnection != null) {
                fakeConnection.markClosed();
            }
            server.getPlayerList().remove(companion);
            companion = null;
            fakeConnection = null;
        }
        if (awaitingRespawn) {
            this.awaitingRespawn = false;
            this.awaitingRespawnSinceMs = 0L;
            this.awaitingRespawnInitialMs = 0L;
            this.consecutiveAutoRespawns = 0;
            this.jsBrain.clearTaskQueueSilently();
            this.jsBrain.clearTransientGoalParams(true);
            this.jsBrain.resetActiveBranchToIdle();
            this.hardwareBridge.resetAll();
            this.agentState.patchIntentionStatus("idle", "rejoined");
            this.agentState.demoteActiveSelfGoalsOnStartup();
        }

        this.displayName = name;
        this.currentSlimArms = slimArms;
        if (signedSkinOrNull != null) {
            this.currentSignedSkin = signedSkinOrNull;
        }
        SkinWorkshopService.registerModelPreference(name, slimArms);
        config.setLastIdentity(name, slimArms);

        return spawnEntityInstance(server, false);
    }

    public synchronized CompanionServerPlayer respawnCompanion(MinecraftServer server) {
        return respawnCompanion(server, true);
    }

    private synchronized CompanionServerPlayer respawnCompanion(MinecraftServer server, boolean resetAutoRespawnCounter) {
        if (displayName == null || displayName.isEmpty()) {
            throw new IllegalStateException("Companion identity is not initialized.");
        }
        if (hasLivingCompanion()) {
            return companion;
        }
        stopActiveVoiceOutput();
        discardOverheadDisplay();
        if (companion != null) {
            if (fakeConnection != null) {
                fakeConnection.markClosed();
            }
            server.getPlayerList().remove(companion);
            companion = null;
            fakeConnection = null;
        }
        this.awaitingRespawn = false;
        this.awaitingRespawnSinceMs = 0L;
        this.awaitingRespawnInitialMs = 0L;
        if (resetAutoRespawnCounter) {
            this.consecutiveAutoRespawns = 0;
        }
        this.jsBrain.clearTaskQueueSilently();
        this.jsBrain.clearTransientGoalParams(true);
        this.jsBrain.resetActiveBranchToIdle();
        this.hardwareBridge.resetAll();
        this.agentState.patchIntentionStatus("idle", "respawned");
        this.agentState.demoteActiveSelfGoalsOnStartup();
        validateCompanionIdentityName(server, displayName, config);
        return spawnEntityInstance(server, true);
    }

    public static void validateCompanionIdentityName(MinecraftServer server, String candidateName, MineFriendConfig cfg) {
        if (candidateName == null || candidateName.isBlank()) {
            throw new IllegalArgumentException("Identity name is required to join the world.");
        }
        String name = candidateName.trim();
        if (cfg != null && cfg.getFriendUsername() != null && !cfg.getFriendUsername().isBlank()
                && name.equalsIgnoreCase(cfg.getFriendUsername().trim())) {
            throw new IllegalArgumentException("Companion cannot impersonate configured friend '" + cfg.getFriendUsername() + "'.");
        }
        if (server == null) {
            return;
        }
        GameProfile spOwner = server.getSingleplayerProfile();
        if (spOwner != null && spOwner.getName() != null && name.equalsIgnoreCase(spOwner.getName())) {
            throw new IllegalArgumentException("Companion cannot impersonate world owner '" + spOwner.getName() + "'.");
        }
        if (server.getPlayerList() != null) {
            for (ServerPlayer online : server.getPlayerList().getPlayers()) {
                if (!(online instanceof CompanionServerPlayer) && online.getGameProfile() != null
                        && online.getGameProfile().getName() != null
                        && name.equalsIgnoreCase(online.getGameProfile().getName())) {
                    throw new IllegalArgumentException("Companion cannot impersonate online player '" + online.getGameProfile().getName() + "'.");
                }
            }
            String[] ops = server.getPlayerList().getOps().getUserList();
            if (ops != null) {
                for (String opName : ops) {
                    if (opName != null && name.equalsIgnoreCase(opName)) {
                        throw new IllegalArgumentException("Companion cannot impersonate server operator '" + opName + "'.");
                    }
                }
            }
        }
    }

    private CompanionServerPlayer spawnEntityInstance(MinecraftServer server, boolean isRespawnAfterDeath) {
        ServerPlayer human = ServerCompanionManager.findHumanFriend(server, config);
        ServerLevel spawnLevel = (!isRespawnAfterDeath && human != null)
                ? human.serverLevel()
                : server.overworld();

        UUID offlineUuid = UUID.nameUUIDFromBytes(("MineFriendIdentity:" + displayName).getBytes(StandardCharsets.UTF_8));
        GameProfile profile = new GameProfile(offlineUuid, displayName);
        if (currentSignedSkin != null) {
            SkinWorkshopService.applySignedProperty(profile, currentSignedSkin);
        }

        CompanionServerPlayer bot = new CompanionServerPlayer(server, spawnLevel, profile);

        BlockPos worldSpawn = server.overworld().getSharedSpawnPos();
        if (!isRespawnAfterDeath && human != null) {
            double rad = Math.toRadians(human.getYRot());
            bot.moveTo(human.getX() - Math.sin(rad) * 2.5, human.getY(), human.getZ() + Math.cos(rad) * 2.5, human.getYRot() + 180.0f, 0.0f);
        } else {
            bot.moveTo(worldSpawn.getX() + 0.5, worldSpawn.getY(), worldSpawn.getZ() + 0.5, 0.0f, 0.0f);
        }

        bot.setDeathCallback((deadBot, dmgSource) -> onCompanionDiedInternal(deadBot, dmgSource));
        bot.setDamageCallback((damagedBot, dmgRecord) -> onCompanionDamagedInternal(damagedBot, dmgRecord));
        bot.setItemPickupListener(this::onCompanionItemPickedUpInternal);

        this.lastAliveSinceMs = System.currentTimeMillis();
        this.novelBlockBaselineRemaining = 2;
        this.novelHasLastPos = false;
        this.noticedHostilesExpiryMs.clear();

        FakeClientConnection conn = new FakeClientConnection();
        conn.setOwner(bot);
        CommonListenerCookie cookie = CommonListenerCookie.createInitial(profile, false);
        server.getPlayerList().placeNewPlayer(conn, bot, cookie);

        if (isRespawnAfterDeath || bot.getHealth() <= 0.0f || bot.isDeadOrDying()) {
            bot.setHealth(bot.getMaxHealth());
            bot.deathTime = 0;
            bot.clearFire();
            bot.removeAllEffects();
            bot.getFoodData().setFoodLevel(20);
            bot.getFoodData().setSaturation(5.0f);

            DimensionTransition tr = bot.findRespawnPositionAndUseSpawnBlock(true, DimensionTransition.DO_NOTHING);
            ServerLevel targetLevel = tr.newLevel() != null ? tr.newLevel() : server.overworld();
            bot.teleportTo(targetLevel, tr.pos().x, tr.pos().y, tr.pos().z, tr.yRot(), tr.xRot());
            bot.hasChangedDimension();
        }

        bot.setGameMode(GameType.SURVIVAL);

        this.companion = bot;
        this.fakeConnection = conn;
        this.awaitingRespawn = false;
        this.lastHealth = bot.getHealth();

        eventBus.logActivity((isRespawnAfterDeath ? "Respawned" : "Joined world") + " as " + displayName);
        Constants.LOG.info("MineFriend '{}' {} at ({}, {}, {})",
                displayName, isRespawnAfterDeath ? "respawned" : "joined",
                Math.round(bot.getX()), Math.round(bot.getY()), Math.round(bot.getZ()));
        return bot;
    }

    private static JsonArray buildActiveEffectsArray(CompanionServerPlayer bot) {
        JsonArray effs = new JsonArray();
        for (MobEffectInstance mei : bot.getActiveEffects()) {
            String effId = mei.getEffect().unwrapKey().map(k -> k.location().toString()).orElse("unknown");
            effs.add(effId + ":" + (mei.getAmplifier() + 1));
        }
        return effs;
    }

    private static void appendCausalFields(JsonObject dst, CompanionServerPlayer bot, CompanionServerPlayer.LastDamageRecord dmg, DamageSource fallbackSource) {
        String damageType = dmg != null ? dmg.damageType()
                : (fallbackSource != null ? fallbackSource.typeHolder().unwrapKey().map(k -> k.location().toString()).orElse(fallbackSource.getMsgId()) : "");
        String msgId = dmg != null ? dmg.msgId()
                : (fallbackSource != null && fallbackSource.getMsgId() != null ? fallbackSource.getMsgId()
                : (!damageType.isEmpty() ? damageType : "health_drop"));

        String attackerType = dmg != null ? dmg.attackerType() : "";
        int attackerId = dmg != null ? dmg.attackerId() : -1;
        String attackerName = dmg != null ? dmg.attackerName() : "";
        double ax = dmg != null ? dmg.attackerX() : 0.0;
        double ay = dmg != null ? dmg.attackerY() : 0.0;
        double az = dmg != null ? dmg.attackerZ() : 0.0;
        double attackerDist = dmg != null ? dmg.attackerDistance() : 0.0;
        if (dmg == null && fallbackSource != null) {
            Entity attacker = fallbackSource.getEntity() != null ? fallbackSource.getEntity() : fallbackSource.getDirectEntity();
            if (attacker != null && attacker != bot) {
                attackerType = BuiltInRegistries.ENTITY_TYPE.getKey(attacker.getType()).toString();
                attackerId = attacker.getId();
                attackerName = attacker.getName().getString();
                ax = attacker.getX();
                ay = attacker.getY();
                az = attacker.getZ();
                attackerDist = bot.distanceTo(attacker);
            }
        }
        BlockPos feetPos = bot.blockPosition();
        String blockAtFeet = dmg != null ? dmg.blockAtFeet()
                : (bot.level().isLoaded(feetPos)
                        ? BuiltInRegistries.BLOCK.getKey(bot.level().getBlockState(feetPos).getBlock()).toString()
                        : "unloaded");
        String blockBelow;
        if (dmg != null && dmg.blockBelow() != null && !dmg.blockBelow().isEmpty()) {
            blockBelow = dmg.blockBelow();
        } else {
            BlockPos supportPos = bot.getOnPos();
            if (supportPos.equals(feetPos) || !bot.level().isLoaded(supportPos) || bot.level().getBlockState(supportPos).isAir()) {
                supportPos = feetPos.below();
            }
            blockBelow = bot.level().isLoaded(supportPos)
                    ? BuiltInRegistries.BLOCK.getKey(bot.level().getBlockState(supportPos).getBlock()).toString()
                    : "unloaded";
        }
        boolean inLava = dmg != null ? dmg.inLava() : bot.isInLava();
        boolean onFire = dmg != null ? dmg.onFire() : bot.isOnFire();

        dst.addProperty("damage_type", damageType);
        dst.addProperty("msg_id", msgId);
        dst.addProperty("attacker_type", attackerType);
        dst.addProperty("attacker_id", attackerId);
        dst.addProperty("attacker_name", attackerName);
        dst.addProperty("attacker_distance", Math.round(attackerDist * 10.0) / 10.0);
        if (attackerId >= 0) {
            JsonObject ap = new JsonObject();
            ap.addProperty("x", Math.round(ax * 10.0) / 10.0);
            ap.addProperty("y", Math.round(ay * 10.0) / 10.0);
            ap.addProperty("z", Math.round(az * 10.0) / 10.0);
            dst.add("attacker_pos", ap);
        }
        dst.addProperty("block_at_feet", blockAtFeet);
        dst.addProperty("block_below", blockBelow);
        dst.addProperty("in_lava", inLava);
        dst.addProperty("on_fire", onFire);
        dst.add("active_effects", buildActiveEffectsArray(bot));
    }

    private synchronized void onCompanionDamagedInternal(CompanionServerPlayer bot, CompanionServerPlayer.LastDamageRecord dmg) {
        if (awaitingRespawn || bot.isDeadOrDying()) return;
        float hp = bot.getHealth();
        float lost = Math.round(dmg.amount() * 10.0f) / 10.0f;
        this.lastHealth = hp;

        JsonObject d = new JsonObject();
        d.addProperty("damage", lost);
        d.addProperty("health_remaining", Math.round(hp * 10.0f) / 10.0f);
        appendCausalFields(d, bot, dmg, null);

        long nowMs = System.currentTimeMillis();
        String src = !dmg.attackerType().isEmpty() ? dmg.attackerType() : dmg.msgId();
        if (hp <= 10.0f || lost >= 2.0f || dmg.inLava() || dmg.onFire()) {
            lastMinorDamageEventMs = nowMs;
            eventBus.publish("damage_taken", "Took " + lost + " damage from " + src + " (HP: " + Math.round(hp * 10.0f) / 10.0f + ")", d);
        } else if (lost > 0.0f && nowMs - lastMinorDamageEventMs >= 3000L) {
            lastMinorDamageEventMs = nowMs;
            eventBus.publish("damage_taken", "Took minor " + lost + " damage from " + src + " (HP: " + Math.round(hp * 10.0f) / 10.0f + ")", d);
        } else {
            eventBus.logActivity("Took " + lost + " damage [" + src + "] (HP now " + Math.round(hp * 10.0f) / 10.0f + ")");
        }
    }

    private synchronized void onCompanionDiedInternal(CompanionServerPlayer deadBot, DamageSource cause) {
        if (awaitingRespawn) return;
        this.awaitingRespawn = true;
        long deathNowMs = System.currentTimeMillis();
        this.awaitingRespawnSinceMs = deathNowMs;
        this.awaitingRespawnInitialMs = deathNowMs;
        this.jsBrain.clearTaskQueueWithNotice("companion_died");
        this.jsBrain.clearTransientGoalParams(true);
        this.jsBrain.resetActiveBranchToIdle();
        this.hardwareBridge.resetAll();
        this.agentState.patchIntentionStatus("idle", "died");
        this.agentState.demoteActiveSelfGoalsOnStartup();
        this.sessionDeathCount++;
        this.lastDeathPos = deadBot.position();
        this.lastDeathDimension = deadBot.serverLevel().dimension().location().toString();
        this.lastDeathMessage = cause != null ? cause.getLocalizedDeathMessage(deadBot).getString() : (displayName + " died");
        stopActiveVoiceOutput();
        discardOverheadDisplay();

        long dayTicks = deadBot.serverLevel().getDayTime() % 24000L;
        boolean night = dayTicks >= 13000L && dayTicks <= 23000L;

        JsonObject d = new JsonObject();
        d.addProperty("companion_name", displayName);
        d.addProperty("awaiting_respawn", true);
        d.addProperty("death_message", lastDeathMessage);
        d.addProperty("session_death_count", sessionDeathCount);
        d.addProperty("dimension", lastDeathDimension);
        d.addProperty("death_x", Math.round(lastDeathPos.x * 10.0) / 10.0);
        d.addProperty("death_y", Math.round(lastDeathPos.y * 10.0) / 10.0);
        d.addProperty("death_z", Math.round(lastDeathPos.z * 10.0) / 10.0);
        d.addProperty("day_time_ticks", dayTicks);
        d.addProperty("is_night", night);
        appendCausalFields(d, deadBot, null, cause);

        eventBus.publish("companion_died",
                "Died (#" + sessionDeathCount + "): " + lastDeathMessage + " at (" +
                Math.round(lastDeathPos.x) + ", " + Math.round(lastDeathPos.y) + ", " + Math.round(lastDeathPos.z) + ")",
                d);
        agentState.pushStm("death", "Died (#" + sessionDeathCount + "): " + lastDeathMessage, lastDeathPos.x, lastDeathPos.y, lastDeathPos.z);
    }

    public synchronized void leaveWorld(MinecraftServer server) {
        leaveWorld(server, "leave_world");
    }

    public synchronized void leaveWorld(MinecraftServer server, String reason) {
        stopActiveVoiceOutput();
        discardOverheadDisplay();
        String effReason = (reason == null || reason.isBlank()) ? "leave_world" : reason.trim();
        String oldName = getCurrentIdentityName();
        boolean wasJoined = (companion != null || awaitingRespawn);
        double lx = companion != null ? companion.getX() : 0.0;
        double ly = companion != null ? companion.getY() : 0.0;
        double lz = companion != null ? companion.getZ() : 0.0;
        if (companion != null) {
            if (fakeConnection != null) {
                fakeConnection.markClosed();
            }
            if (server != null) {
                server.getPlayerList().remove(companion);
                server.getPlayerList().broadcastSystemMessage(
                        Component.translatable("multiplayer.player.left", Component.literal(oldName)), false);
            }
        }
        companion = null;
        fakeConnection = null;
        awaitingRespawn = false;
        awaitingRespawnSinceMs = 0L;
        awaitingRespawnInitialMs = 0L;
        consecutiveAutoRespawns = 0;
        pendingPickupCounts.clear();
        pendingPickupFrom = "";
        lastHealth = -1.0f;
        actionStallTracker.reset();
        jsBrain.clearTaskQueueSilently();
        jsBrain.clearTransientGoalParams(false);
        config.saveSync();
        jsBrain.resetActiveBranchToIdle();
        hardwareBridge.resetAll();
        if (agentState != null) {
            agentState.patchIntentionStatus("idle", effReason);
            agentState.demoteActiveSelfGoalsOnStartup();
            if (wasJoined && !oldName.isEmpty()) {
                agentState.pushStm("presence", "Left world (" + oldName + ", reason=" + effReason + ")", lx, ly, lz);
            }
            agentState.flush();
        }
        if (worldMap != null) {
            worldMap.flush();
        }
        if (wasJoined) {
            JsonObject ev = new JsonObject();
            ev.addProperty("companion_name", oldName);
            ev.addProperty("reason", effReason);
            eventBus.publish("world_left", "Left world (" + oldName + ", " + effReason + ")", ev);
        }
        if (!oldName.isEmpty()) {
            eventBus.logActivity("Left the world (" + oldName + ", " + effReason + ")");
        }
    }

    public synchronized void onServerStopping() {
        discardOverheadDisplay();
        boolean wasJoined = (companion != null || awaitingRespawn);
        String oldName = getCurrentIdentityName();
        double lx = companion != null ? companion.getX() : 0.0;
        double ly = companion != null ? companion.getY() : 0.0;
        double lz = companion != null ? companion.getZ() : 0.0;
        jsBrain.clearTaskQueueSilently();
        jsBrain.clearTransientGoalParams(false);
        config.saveSync();
        jsBrain.resetActiveBranchToIdle();
        hardwareBridge.resetAll();
        stateDiffTracker.reset();
        if (agentState != null) {
            agentState.patchIntentionStatus("idle", "server_stopping");
            agentState.demoteActiveSelfGoalsOnStartup();
            if (wasJoined && !oldName.isEmpty()) {
                agentState.pushStm("presence", "World stopping (" + oldName + ")", lx, ly, lz);
            }
            agentState.flush();
        }
        if (worldMap != null) {
            worldMap.flush();
        }
        if (wasJoined) {
            JsonObject ev = new JsonObject();
            ev.addProperty("companion_name", oldName);
            ev.addProperty("reason", "server_stopping");
            eventBus.publish("world_left", "World stopping (" + oldName + ")", ev);
        }
        if (fakeConnection != null) {
            fakeConnection.markClosed();
        }
        companion = null;
        fakeConnection = null;
        awaitingRespawn = false;
        awaitingRespawnSinceMs = 0L;
        awaitingRespawnInitialMs = 0L;
        pendingPickupCounts.clear();
        pendingPickupFrom = "";
        lastHealth = -1.0f;
        actionStallTracker.reset();
    }

    private void stopActiveVoiceOutput() {
        UUID uuid = getStableIdentityUuid();
        var vb = dev.minefriend.api.MineFriendVoiceApi.getVoiceBridge();
        if (vb != null) {
            try { vb.interruptSpeech(uuid); } catch (Throwable ignored) {}
        }
        var tts = dev.minefriend.api.MineFriendVoiceApi.getTtsHook();
        if (tts != null) {
            try { tts.stopSpeaking(uuid); } catch (Throwable ignored) {}
        }
    }

    public synchronized void markAgentActivity() {
        this.consecutiveAutoRespawns = 0;
    }

    public synchronized void markActiveAgentInteraction() {
        this.consecutiveAutoRespawns = 0;
        if (this.awaitingRespawn && this.awaitingRespawnSinceMs > 0L) {
            long now = System.currentTimeMillis();
            if (this.awaitingRespawnInitialMs <= 0L || (now - this.awaitingRespawnInitialMs) < MAX_RESPAWN_DEFERRAL_MS) {
                this.awaitingRespawnSinceMs = now;
            }
        }
    }

    public void requestAttentionLook(UUID speakerUuid, long ttlMs) {
        if (speakerUuid == null) return;
        this.attentionSpeakerUuid = speakerUuid;
        this.attentionUntilMs = Math.max(this.attentionUntilMs,
                System.currentTimeMillis() + Math.max(400L, Math.min(8000L, ttlMs)));
    }

    public boolean isListeningNow() {
        return System.currentTimeMillis() < this.listeningUntilMs;
    }

    private synchronized void onCompanionItemPickedUpInternal(CompanionServerPlayer bot, ItemEntity ie, int amount) {
        if (bot == null || ie == null || amount <= 0) return;
        Entity owner = ie.getOwner();
        if (!(owner instanceof net.minecraft.world.entity.player.Player giver) || giver.getUUID().equals(bot.getUUID())) {
            return;
        }
        boolean canIdentify = !giver.isInvisibleTo(bot)
                && WorldSnapshotService.hasVisualEntityLos(bot.serverLevel(), bot, giver);
        String from = canIdentify ? giver.getGameProfile().getName() : "unknown";
        String itemId = BuiltInRegistries.ITEM.getKey(ie.getItem().getItem()).toString();
        long nowMs = System.currentTimeMillis();
        if (!pendingPickupCounts.isEmpty() && (!from.equals(pendingPickupFrom) || (nowMs - pendingPickupWindowStartMs) > 1500L)) {
            flushPendingItemPickupsLocked();
        }
        if (pendingPickupCounts.isEmpty()) {
            pendingPickupFrom = from;
            pendingPickupWindowStartMs = nowMs;
        }
        pendingPickupCounts.merge(itemId, amount, Integer::sum);
    }

    private void flushPendingItemPickupsLocked() {
        if (pendingPickupCounts.isEmpty()) return;
        JsonArray itemsArr = new JsonArray();
        List<String> summaryParts = new ArrayList<>();
        for (Map.Entry<String, Integer> e : pendingPickupCounts.entrySet()) {
            JsonObject o = new JsonObject();
            o.addProperty("id", e.getKey());
            o.addProperty("count", e.getValue());
            itemsArr.add(o);
            summaryParts.add(e.getValue() + "x " + e.getKey());
        }
        JsonObject evData = new JsonObject();
        evData.addProperty("from", pendingPickupFrom);
        evData.add("items", itemsArr);
        String summary = "Received from " + pendingPickupFrom + ": " + String.join(", ", summaryParts);
        pendingPickupCounts.clear();
        pendingPickupFrom = "";
        pendingPickupWindowStartMs = 0L;
        eventBus.publish("item_received", summary, evData);
    }

    private synchronized void tryAutoRespawnIfSilent(MinecraftServer server, long nowMs) {
        int delaySec = config.getAutoRespawnAfterSec();
        if (delaySec <= 0 || awaitingRespawnSinceMs <= 0L) {
            return;
        }
        if ((nowMs - awaitingRespawnSinceMs) < delaySec * 1000L) {
            return;
        }
        if (consecutiveAutoRespawns >= 2) {
            awaitingRespawnSinceMs = 0L;
            awaitingRespawnInitialMs = 0L;
            JsonObject haltData = new JsonObject();
            haltData.addProperty("consecutive_auto_respawns", consecutiveAutoRespawns);
            haltData.addProperty("reason", "no_llm_activity_after_retries");
            eventBus.publish("auto_respawn_halted",
                    "Auto-respawn halted after " + consecutiveAutoRespawns + " unacknowledged deaths.",
                    haltData);
            return;
        }
        consecutiveAutoRespawns++;
        awaitingRespawnSinceMs = 0L;
        awaitingRespawnInitialMs = 0L;
        try {
            CompanionServerPlayer bot = respawnCompanion(server, false);
            agentState.pushStm("presence", "Auto-respawned as " + bot.getGameProfile().getName()
                    + " after " + delaySec + "s LLM silence", bot.getX(), bot.getY(), bot.getZ());
            JsonObject evData = new JsonObject();
            evData.addProperty("companion_name", bot.getGameProfile().getName());
            evData.addProperty("delay_sec", delaySec);
            evData.addProperty("attempt", consecutiveAutoRespawns);
            evData.addProperty("x", Math.round(bot.getX() * 10.0) / 10.0);
            evData.addProperty("y", Math.round(bot.getY() * 10.0) / 10.0);
            evData.addProperty("z", Math.round(bot.getZ() * 10.0) / 10.0);
            eventBus.publish("auto_respawned",
                    "Auto-respawned (" + bot.getGameProfile().getName() + ") after " + delaySec + "s silence",
                    evData);
        } catch (Throwable t) {
            Constants.LOG.warn("Auto-respawn failed for {}: {}", key, t.toString());
            JsonObject failData = new JsonObject();
            failData.addProperty("consecutive_auto_respawns", consecutiveAutoRespawns);
            failData.addProperty("reason", "auto_respawn_error: " + t.getMessage());
            eventBus.publish("auto_respawn_halted",
                    "Auto-respawn halted due to error: " + t.getMessage(),
                    failData);
        }
    }

    public void shutdown() {
        onServerStopping();
        jsBrain.shutdown();
    }

    public synchronized void tickLifecycle(MinecraftServer server, MineFriendRuntime runtime) {
        long nowMs = System.currentTimeMillis();
        if (awaitingRespawn && companion == null) {
            tryAutoRespawnIfSilent(server, nowMs);
            return;
        }
        if (companion == null) {
            discardOverheadDisplay();
            return;
        }

        if (awaitingRespawn || companion.isDeadOrDying()) {
            discardOverheadDisplay();
            actionStallTracker.reset();
            if (companion.deathTime >= 20 || companion.isRemoved()) {
                if (fakeConnection != null) {
                    fakeConnection.markClosed();
                }
                server.getPlayerList().remove(companion);
                companion = null;
                fakeConnection = null;
            }
            if (awaitingRespawn) {
                tryAutoRespawnIfSilent(server, nowMs);
            }
            return;
        }

        if (companion.isRemoved() || (fakeConnection != null && !fakeConnection.isConnected())) {
            discardOverheadDisplay();
            String removalReason = fakeConnection != null ? fakeConnection.getExternalDisconnectReason() : "";
            double lx = companion.getX();
            double ly = companion.getY();
            double lz = companion.getZ();
            String oldName = getCurrentIdentityName();
            if (fakeConnection != null) {
                fakeConnection.markClosed();
            }
            server.getPlayerList().remove(companion);
            companion = null;
            fakeConnection = null;
            lastHealth = -1.0f;
            actionStallTracker.reset();
            jsBrain.clearTaskQueueWithNotice("removed_externally");
            jsBrain.clearTransientGoalParams(false);
            config.saveSync();
            jsBrain.resetActiveBranchToIdle();
            hardwareBridge.resetAll();
            if (agentState != null) {
                agentState.patchIntentionStatus("idle", "removed_externally");
                agentState.demoteActiveSelfGoalsOnStartup();
                agentState.pushStm("presence", "Removed from world externally (" + oldName + ")", lx, ly, lz);
                agentState.flush();
            }
            if (worldMap != null) {
                worldMap.flush();
            }
            JsonObject ev = new JsonObject();
            ev.addProperty("companion_name", oldName);
            ev.addProperty("reason", "removed_externally");
            if (removalReason != null && !removalReason.isBlank()) {
                ev.addProperty("removal_reason", removalReason);
            }
            eventBus.publish("world_left",
                    "Removed from world externally (" + oldName + ")"
                            + (removalReason != null && !removalReason.isBlank() ? ": " + removalReason : ""),
                    ev);
            eventBus.logActivity("Companion entity removed externally (" + oldName + ")");
            return;
        }

        nowMs = System.currentTimeMillis();
        float hp = companion.getHealth();
        if (lastHealth > 0.0f && hp < lastHealth - 0.5f) {
            float lost = Math.round((lastHealth - hp) * 10.0f) / 10.0f;
            JsonObject d = new JsonObject();
            d.addProperty("damage", lost);
            d.addProperty("health_remaining", Math.round(hp * 10.0f) / 10.0f);
            CompanionServerPlayer.LastDamageRecord rec = companion.getLastDamage();
            if (rec != null && (nowMs - rec.timestampMs()) > 2000L) {
                rec = null;
            }
            appendCausalFields(d, companion, rec, null);
            if (hp <= 8.0f || lost >= 4.0f) {
                lastMinorDamageEventMs = nowMs;
                eventBus.publish("damage_taken", "Took " + lost + " damage (HP: " + hp + ")", d);
            } else if (nowMs - lastMinorDamageEventMs >= 3000L) {
                lastMinorDamageEventMs = nowMs;
                eventBus.publish("damage_taken", "Took minor " + lost + " damage (HP: " + hp + ")", d);
            } else {
                eventBus.logActivity("Took " + lost + " damage (HP now " + Math.round(hp * 10.0f) / 10.0f + ")");
            }
        }
        lastHealth = hp;

        if (companion.isUnderWater() && companion.getAirSupply() <= 60 && nowMs - lastDrownEventMs >= 3000L) {
            lastDrownEventMs = nowMs;
            JsonObject d = new JsonObject();
            d.addProperty("msg_id", "drown_warning");
            d.addProperty("air_supply", companion.getAirSupply());
            d.addProperty("max_air_supply", companion.getMaxAirSupply());
            eventBus.publish("damage_taken",
                    "Air supply critically low underwater (" + companion.getAirSupply() + "/" + companion.getMaxAirSupply() + ")",
                    d);
        }

        if (!pendingPickupCounts.isEmpty() && (nowMs - pendingPickupWindowStartMs) >= 1000L) {
            flushPendingItemPickupsLocked();
        }
        if (consecutiveAutoRespawns > 0 && lastAliveSinceMs > 0L && (nowMs - lastAliveSinceMs) >= 180_000L) {
            consecutiveAutoRespawns = 0;
        }

        ServerPlayer human = ServerCompanionManager.findHumanFriend(server, config);
        if (config.isBrainEnabled()
                && !companion.isGestureActive()
                && !companion.isUsingItem()
                && !hardwareBridge.wasBusyLastTick()
                && (jsBrain.isPassiveBranchActive() || isPassiveBranch(jsBrain.getActiveBranchName()))
                && attentionSpeakerUuid != null
                && nowMs < attentionUntilMs) {
            ServerPlayer speaker = server.getPlayerList().getPlayer(attentionSpeakerUuid);
            if (speaker != null && !speaker.isRemoved() && speaker.serverLevel() == companion.serverLevel()
                    && WorldSnapshotService.hasVisualEntityLos(companion.serverLevel(), companion, speaker)) {
                companion.lookAtPoint(speaker.getEyePosition(), 24.0f);
            }
        }
        if (config.isBrainEnabled() && nowMs - lastGoalEvalMs >= 1000L) {
            lastGoalEvalMs = nowMs;
            long dayTicks = companion.serverLevel().getDayTime() % 24000L;
            boolean isNight = dayTicks >= 13000L && dayTicks <= 23000L;
            var promoted = agentState.evaluateDeferredGoals(isNight, jsBrain.getAvailableSkillIdsSnapshot());
            for (JsonObject goalObj : promoted) {
                String goalText = goalObj.has("title")
                        ? goalObj.get("title").getAsString()
                        : (goalObj.has("goal") ? goalObj.get("goal").getAsString() : "");
                String goalId = goalObj.has("id") ? goalObj.get("id").getAsString() : "";
                JsonObject evData = new JsonObject();
                evData.add("self_goal", goalObj);
                eventBus.publish("self_goal_ready",
                        "Deferred goal ready" + (!goalId.isEmpty() ? " [" + goalId + "]" : "") + ": " + goalText,
                        evData);
            }
            checkFriendStateTransitions(companion, human, nowMs);
            if (runtime != null && human != null && !human.isSpectator()
                    && !human.isInvisibleTo(companion)
                    && human.serverLevel() == companion.serverLevel()
                    && companion.distanceToSqr(human) <= 48.0 * 48.0
                    && WorldSnapshotService.isFriendVisible(companion.serverLevel(), companion, human)) {
                var cluster = runtime.getFriendActionTrackerFor(human).getLatestBuildCluster(lastConsumedBuildSeq);
                if (cluster != null) {
                    lastConsumedBuildSeq = cluster.seq();
                    JsonObject fb = new JsonObject();
                    fb.addProperty("friend", human.getGameProfile().getName());
                    fb.addProperty("count", cluster.count());
                    fb.addProperty("sample_block", cluster.sampleBlock());
                    JsonObject bbox = new JsonObject();
                    JsonArray bMin = new JsonArray();
                    bMin.add(cluster.minX());
                    bMin.add(cluster.minY());
                    bMin.add(cluster.minZ());
                    JsonArray bMax = new JsonArray();
                    bMax.add(cluster.maxX());
                    bMax.add(cluster.maxY());
                    bMax.add(cluster.maxZ());
                    bbox.add("min", bMin);
                    bbox.add("max", bMax);
                    fb.add("bbox", bbox);
                    eventBus.publish("friend_built",
                            human.getGameProfile().getName() + " placed " + cluster.count() + " blocks ("
                                    + cluster.sampleBlock() + ") in [" + cluster.minX() + "," + cluster.minY() + "," + cluster.minZ()
                                    + " .. " + cluster.maxX() + "," + cluster.maxY() + "," + cluster.maxZ() + "]",
                            fb);
                }
            }
            tickHostileNoticed(companion, nowMs);
            tickNovelBlockSeen(companion, nowMs);
            tickActionStallWatchdog(companion, nowMs);
        }

        companion.tickGesture(human);

        boolean speakingNow = runtime != null && runtime.isCompanionSpeaking(this);
        tickOverheadDisplay(speakingNow);
    }

    // ==================== OVERHEAD STATUS DISPLAY ====================

    public void setCustomStatus(String label, int ttlSec) {
        if (label == null || label.isBlank()) {
            this.customStatusLabel = "";
            this.customStatusExpiresAtMs = 0L;
            return;
        }
        int clampedTtl = Math.max(1, Math.min(3600, ttlSec <= 0 ? 30 : ttlSec));
        this.customStatusLabel = truncate(label.trim(), 48);
        this.customStatusExpiresAtMs = System.currentTimeMillis() + clampedTtl * 1000L;
    }

    public void markLearningSkill(String rawModuleOrLabel, long durationMs) {
        if (rawModuleOrLabel == null || rawModuleOrLabel.isBlank()) return;
        String clean = stripModulePrefix(rawModuleOrLabel.trim());
        this.learningSkillLabel = truncate(clean, 28);
        this.learningSkillExpiresAtMs = System.currentTimeMillis() + Math.max(1000L, durationMs);
    }

    public void markListening(long durationMs) {
        this.listeningUntilMs = Math.max(this.listeningUntilMs, System.currentTimeMillis() + Math.max(250L, durationMs));
    }

    public void markListeningEnded() {
        this.listeningUntilMs = 0L;
    }

    public void enterWaitForEvent() {
        enterWaitForEvent("default");
    }

    public void exitWaitForEvent() {
        exitWaitForEvent("default", true);
    }

    public void enterWaitForEvent(String rawCursor) {
        String cursor = (rawCursor == null || rawCursor.isBlank()) ? "default" : rawCursor.trim();
        CursorWaitState st = cursorWaits.computeIfAbsent(cursor, k -> new CursorWaitState());
        st.active.incrementAndGet();
        st.thinkingActive = false;
    }

    public void exitWaitForEvent(String rawCursor) {
        exitWaitForEvent(rawCursor, true);
    }

    public void exitWaitForEvent(String rawCursor, boolean hadEvents) {
        exitWaitForEvent(rawCursor, hadEvents, false);
    }

    public void exitWaitForEvent(String rawCursor, boolean hadEvents, boolean superseded) {
        String cursor = (rawCursor == null || rawCursor.isBlank()) ? "default" : rawCursor.trim();
        CursorWaitState st;
        synchronized (cursorWaits) {
            st = cursorWaits.computeIfAbsent(cursor, k -> new CursorWaitState());
        }
        st.active.updateAndGet(v -> Math.max(0, v - 1));
        if (!superseded) {
            st.thinkingActive = hadEvents;
            if (hadEvents) {
                st.lastExitMs = System.currentTimeMillis();
            }
        }
    }

    public OverheadStatus resolveOverheadStatus(boolean isSpeakingNow) {
        long now = System.currentTimeMillis();

        // 1. Custom MCP override with TTL
        String custom = this.customStatusLabel;
        if (custom != null && !custom.isEmpty() && now < this.customStatusExpiresAtMs) {
            return new OverheadStatus("custom", custom, ChatFormatting.AQUA);
        }

        // 2. Learning / writing a skill
        String learning = this.learningSkillLabel;
        if (learning != null && !learning.isEmpty() && now < this.learningSkillExpiresAtMs) {
            return new OverheadStatus("learning", "\u2726 \u0418\u0437\u0443\u0447\u0430\u0435\u0442 " + learning, ChatFormatting.GOLD);
        }

        // 3. Speaking 3D voice
        if (isSpeakingNow) {
            return new OverheadStatus("speaking", "\u266A Speaking", ChatFormatting.GREEN);
        }

        // 4. Listening incoming SVC voice packets
        if (now < this.listeningUntilMs) {
            return new OverheadStatus("listening", "\u25CF Listening", ChatFormatting.AQUA);
        }

        // 5. Paused
        if (!config.isBrainEnabled()) {
            return new OverheadStatus("paused", "\u23F8 Paused", ChatFormatting.GRAY);
        }

        // 6. Active non-idle JS branch / goal (never masked by background thinking)
        String branch = jsBrain != null ? jsBrain.getActiveBranchName() : "idle";
        if (branch != null && !(jsBrain != null && jsBrain.isPassiveBranchActive()) && !isPassiveBranch(branch)) {
            String cleanBranch = stripModulePrefix(branch);
            String goalText = agentState != null ? agentState.getActiveGoalText() : "";
            boolean vanillaPackInstalled = DefaultBrainLibrary.hasInstalledPack(workspaceDir, SkillPackService.PACK_VANILLA_SURVIVAL);
            String label = (!goalText.isBlank() && vanillaPackInstalled
                    && ("goal_planner".equals(cleanBranch) || "universal_agent".equals(cleanBranch)))
                    ? truncate(goalText.trim(), 28)
                    : truncate(cleanBranch, 28);
            return new OverheadStatus("acting", "\u2699 " + label, ChatFormatting.YELLOW);
        }

        // 7. Thinking (only when body is idle and a wait_for_event caller exited on real events)
        synchronized (cursorWaits) {
            for (CursorWaitState st : cursorWaits.values()) {
                if (st.thinkingActive && st.active.get() == 0 && (now - st.lastExitMs) < THINKING_TIMEOUT_MS) {
                    return new OverheadStatus("thinking", "\u2026 Thinking", ChatFormatting.LIGHT_PURPLE);
                }
            }
        }

        // 8. Default alive fallback
        return new OverheadStatus("observing", "\u25E6 Observing", ChatFormatting.GRAY);
    }

    private void checkFriendStateTransitions(CompanionServerPlayer bot, ServerPlayer human, long nowMs) {
        if (bot == null || human == null || human.isRemoved() || bot.serverLevel() != human.serverLevel()) {
            hasObservedFriendBaseline = false;
            lastObservedFriendUuid = null;
            lastObservedFriendDim = "";
            consecutiveAirborneHoverTicks = 0;
            return;
        }
        if (human.isSpectator() || human.isInvisibleTo(bot) || bot.distanceToSqr(human) > 48.0 * 48.0) {
            hasObservedFriendBaseline = false;
            lastObservedFriendUuid = null;
            lastObservedFriendDim = "";
            consecutiveAirborneHoverTicks = 0;
            return;
        }
        java.util.UUID huuid = human.getUUID();
        String dim = bot.serverLevel().dimension().location().toString();
        if (hasObservedFriendBaseline && (!java.util.Objects.equals(lastObservedFriendUuid, huuid)
                || !java.util.Objects.equals(lastObservedFriendDim, dim))) {
            hasObservedFriendBaseline = false;
            consecutiveAirborneHoverTicks = 0;
        }

        boolean alive = human.isAlive();
        boolean flyingNow = WorldSnapshotService.isFriendHoverOrCreativeFlying(bot.serverLevel(), human);
        boolean fallFlying = human.isFallFlying();
        boolean passenger = human.isPassenger();
        String vehicle = (passenger && human.getVehicle() != null)
                ? BuiltInRegistries.ENTITY_TYPE.getKey(human.getVehicle().getType()).toString()
                : "";

        if (!hasObservedFriendBaseline) {
            if (nowMs - lastFriendLosSeenMs < 2000L) {
                return;
            }
            lastFriendLosSeenMs = nowMs;
            if (!WorldSnapshotService.hasVisualEntityLos(bot.serverLevel(), bot, human)) {
                return;
            }
            hasObservedFriendBaseline = true;
            lastObservedFriendUuid = huuid;
            lastObservedFriendDim = dim;
            lastObsFriendFlying = flyingNow;
            lastObsFriendFallFlying = fallFlying;
            lastObsFriendPassenger = passenger;
            lastObsFriendVehicle = vehicle;
            lastObsFriendAlive = alive;
            consecutiveAirborneHoverTicks = 0;
            return;
        }

        if (flyingNow != lastObsFriendFlying) {
            consecutiveAirborneHoverTicks++;
        } else {
            consecutiveAirborneHoverTicks = 0;
        }
        boolean flyingTransition = (consecutiveAirborneHoverTicks >= 2);
        boolean fallFlyingChanged = (fallFlying != lastObsFriendFallFlying);
        boolean vehicleChanged = (passenger != lastObsFriendPassenger)
                || !java.util.Objects.equals(vehicle, lastObsFriendVehicle);
        if (!flyingTransition && !fallFlyingChanged && !vehicleChanged) {
            return;
        }
        if (!WorldSnapshotService.hasVisualEntityLos(bot.serverLevel(), bot, human)) {
            return;
        }

        boolean flightReady = flyingTransition && (nowMs - lastFriendFlightEventMs >= 120_000L);
        boolean glideReady = fallFlyingChanged && (nowMs - lastFriendGlideEventMs >= 25_000L);
        boolean vehicleReady = vehicleChanged && (nowMs - lastFriendVehicleEventMs >= 25_000L);

        com.google.gson.JsonArray changes = new com.google.gson.JsonArray();
        if (flyingTransition) {
            lastObsFriendFlying = flyingNow;
            consecutiveAirborneHoverTicks = 0;
            if (flightReady) {
                changes.add(flyingNow ? "started_hover_flying" : "stopped_hover_flying");
                lastFriendFlightEventMs = nowMs;
            }
        }
        if (fallFlyingChanged) {
            lastObsFriendFallFlying = fallFlying;
            if (glideReady) {
                changes.add(fallFlying ? "started_gliding" : "stopped_gliding");
                lastFriendGlideEventMs = nowMs;
            }
        }
        if (vehicleChanged) {
            lastObsFriendPassenger = passenger;
            lastObsFriendVehicle = vehicle;
            if (vehicleReady) {
                changes.add(passenger ? ("mounted:" + vehicle) : "dismounted");
                lastFriendVehicleEventMs = nowMs;
            }
        }
        lastObsFriendAlive = alive;
        if (changes.isEmpty()) {
            return;
        }

        double heightAboveGround = WorldSnapshotService.computeHeightAboveGround(bot.serverLevel(), human, 16);
        JsonObject evData = new JsonObject();
        evData.addProperty("friend_name", human.getGameProfile().getName());
        evData.addProperty("same_dimension", true);
        evData.addProperty("visible", true);
        evData.addProperty("flying", lastObsFriendFlying);
        evData.addProperty("fall_flying", lastObsFriendFallFlying);
        evData.addProperty("on_ground", human.onGround());
        evData.addProperty("height_above_ground", heightAboveGround);
        evData.addProperty("alive", lastObsFriendAlive);
        evData.addProperty("is_passenger", lastObsFriendPassenger);
        if (!lastObsFriendVehicle.isEmpty()) {
            evData.addProperty("vehicle_type", lastObsFriendVehicle);
        }
        evData.add("changes", changes);
        eventBus.publish("friend_state_changed",
                human.getGameProfile().getName() + " physical state changed: " + changes.toString(),
                evData);
    }

    private void tickActionStallWatchdog(CompanionServerPlayer bot, long nowMs) {
        if (bot == null || !config.isBrainEnabled()) {
            actionStallTracker.reset();
            return;
        }
        String branch = jsBrain != null ? jsBrain.getActiveBranchName() : "idle";
        int qSize = jsBrain != null ? jsBrain.getTaskQueueSize() : 0;
        boolean activeWork = qSize > 0
                || (jsBrain != null ? (!jsBrain.isPassiveBranchActive() && !isPassiveBranch(branch)) : !isPassiveBranch(branch));
        boolean sleeping = bot.isSleeping();
        if (!activeWork || sleeping) {
            actionStallTracker.reset();
            return;
        }
        boolean hasWaiter = eventBus.hasActiveWaiter();
        if (!hasWaiter && !actionStallTracker.hasBaseline()) {
            return;
        }

        boolean containerOpen = bot.containerMenu != null && bot.containerMenu != bot.inventoryMenu;
        String headTaskId = jsBrain != null ? jsBrain.getTaskQueueHeadId() : "";
        String progressKey = (qSize > 0 && headTaskId != null && !headTaskId.isEmpty())
                ? ("task:" + headTaskId)
                : branch;
        int customStallSec = jsBrain != null ? jsBrain.getTaskQueueHeadStallTimeoutSec() : 0;

        long totalBroken = hardwareBridge != null ? hardwareBridge.getTotalBlocksBroken() : 0L;
        long totalPlaced = hardwareBridge != null ? hardwareBridge.getTotalBlocksPlaced() : 0L;
        float miningProgress = hardwareBridge != null ? hardwareBridge.getServerMiningProgress() : 0.0f;
        int miningPct = Math.round(miningProgress * 100.0f);
        boolean usingItem = bot.isUsingItem();
        int usingTicks = usingItem ? Math.min(200, bot.getTicksUsingItem()) : 0;
        int xpTotal = bot.totalExperience;
        long invHash = computeInventoryFingerprint(bot, containerOpen);

        long stalledSec = actionStallTracker.sample(
                nowMs, hasWaiter, true, false, containerOpen, progressKey, customStallSec,
                bot.getX(), bot.getY(), bot.getZ(),
                totalBroken, totalPlaced, invHash,
                miningPct, usingTicks, xpTotal
        );
        if (stalledSec <= 0L) return;

        JsonObject d = new JsonObject();
        d.addProperty("active_branch", branch);
        d.addProperty("task_queue_size", qSize);
        d.addProperty("no_progress_sec", stalledSec);
        JsonArray pos = new JsonArray();
        pos.add(Math.round(bot.getX() * 10.0) / 10.0);
        pos.add(Math.round(bot.getY() * 10.0) / 10.0);
        pos.add(Math.round(bot.getZ() * 10.0) / 10.0);
        d.add("pos", pos);
        var mainStack = bot.getMainHandItem();
        String mainId = mainStack.isEmpty() ? "empty" : BuiltInRegistries.ITEM.getKey(mainStack.getItem()).toString();
        d.addProperty("main_hand", mainId);
        d.addProperty("mining_progress", Math.round(miningProgress * 1000.0f) / 1000.0f);
        d.addProperty("using_item", usingItem);
        d.addProperty("container_open", containerOpen);
        if (containerOpen) {
            d.addProperty("open_container", bot.containerMenu.getClass().getSimpleName());
            d.addProperty("hint", "If waiting on a slow container/machine, pass params.stallTimeoutSec (5-300).");
        }
        d.addProperty("in_water", bot.isInWater());
        d.addProperty("on_ground", bot.onGround());
        eventBus.publish("action_stalled",
                "No physical progress for " + stalledSec + "s during '" + branch + "'",
                d);
    }

    private static long computeInventoryFingerprint(CompanionServerPlayer bot, boolean containerOpen) {
        var inv = bot.getInventory();
        long h = 1125899906842597L;
        for (int i = 0; i < inv.items.size(); i++) {
            var s = inv.items.get(i);
            if (!s.isEmpty()) {
                h = 31L * h + i;
                h = 31L * h + BuiltInRegistries.ITEM.getId(s.getItem());
                h = 31L * h + s.getCount();
                h = 31L * h + s.getDamageValue();
                h = 31L * h + s.getComponentsPatch().hashCode();
            }
        }
        for (int i = 0; i < inv.offhand.size(); i++) {
            var s = inv.offhand.get(i);
            if (!s.isEmpty()) {
                h = 31L * h + (100 + i);
                h = 31L * h + BuiltInRegistries.ITEM.getId(s.getItem());
                h = 31L * h + s.getCount();
                h = 31L * h + s.getDamageValue();
                h = 31L * h + s.getComponentsPatch().hashCode();
            }
        }
        for (int i = 0; i < inv.armor.size(); i++) {
            var s = inv.armor.get(i);
            if (!s.isEmpty()) {
                h = 31L * h + (200 + i);
                h = 31L * h + BuiltInRegistries.ITEM.getId(s.getItem());
                h = 31L * h + s.getCount();
                h = 31L * h + s.getDamageValue();
                h = 31L * h + s.getComponentsPatch().hashCode();
            }
        }
        if (containerOpen && bot.containerMenu != null) {
            var carried = bot.containerMenu.getCarried();
            if (!carried.isEmpty()) {
                h = 31L * h + 999;
                h = 31L * h + BuiltInRegistries.ITEM.getId(carried.getItem());
                h = 31L * h + carried.getCount();
                h = 31L * h + carried.getDamageValue();
                h = 31L * h + carried.getComponentsPatch().hashCode();
            }
            var slots = bot.containerMenu.slots;
            int scanned = 0;
            for (int i = 0; i < slots.size(); i++) {
                var slot = slots.get(i);
                if (slot.container == inv) continue;
                var s = slot.getItem();
                if (!s.isEmpty()) {
                    h = 31L * h + (1000 + i);
                    h = 31L * h + BuiltInRegistries.ITEM.getId(s.getItem());
                    h = 31L * h + s.getCount();
                    h = 31L * h + s.getDamageValue();
                    h = 31L * h + s.getComponentsPatch().hashCode();
                }
                if (++scanned >= 128) break;
            }
        }
        return h;
    }

    private void tickHostileNoticed(CompanionServerPlayer bot, long nowMs) {
        if (bot == null || !eventBus.hasActiveWaiter()) return;
        if ((nowMs - lastHostileCheckMs) < 1000L || (nowMs - lastHostileEventMs) < 20_000L) {
            return;
        }
        lastHostileCheckMs = nowMs;
        noticedHostilesExpiryMs.entrySet().removeIf(e -> e.getValue() <= nowMs);

        ServerLevel level = bot.serverLevel();
        var box = bot.getBoundingBox().inflate(16.0);
        List<Mob> mobs = new ArrayList<>(level.getEntitiesOfClass(Mob.class, box,
                m -> m.isAlive() && !m.isInvisibleTo(bot)
                        && (m.getTarget() == bot || (m instanceof Enemy && !(m instanceof NeutralMob nm && nm.getTarget() == null)))));
        mobs.sort(Comparator.comparingDouble(bot::distanceToSqr));
        int checked = 0;
        for (Mob mob : mobs) {
            if (++checked > 8) break;
            if (noticedHostilesExpiryMs.containsKey(mob.getId())) continue;
            if (!WorldSnapshotService.hasVisualEntityLos(level, bot, mob)) continue;

            while (noticedHostilesExpiryMs.size() >= 64) {
                var it = noticedHostilesExpiryMs.keySet().iterator();
                if (!it.hasNext()) break;
                it.next();
                it.remove();
            }
            noticedHostilesExpiryMs.put(mob.getId(), nowMs + 60_000L);
            lastHostileEventMs = nowMs;

            String mobType = BuiltInRegistries.ENTITY_TYPE.getKey(mob.getType()).toString();
            double dist = Math.round(bot.distanceTo(mob) * 10.0) / 10.0;
            String bearing = WorldSnapshotService.computeBearing(bot, mob.position());
            JsonObject evData = new JsonObject();
            evData.addProperty("entity_id", mob.getId());
            evData.addProperty("type", mobType);
            evData.addProperty("distance", dist);
            evData.addProperty("bearing", bearing);
            evData.addProperty("targeting_self", mob.getTarget() == bot);
            eventBus.publish("hostile_noticed",
                    "Noticed hostile " + mobType + " (" + bearing + ", " + dist + "m)",
                    evData);
            break;
        }
    }

    private void tickNovelBlockSeen(CompanionServerPlayer bot, long nowMs) {
        if (bot == null) return;
        boolean baseline = novelBlockBaselineRemaining > 0;
        if (!baseline && !eventBus.hasActiveWaiter()) {
            return;
        }
        long phaseShiftMs = Math.abs(key.hashCode() % 60) * 50L;
        if ((nowMs - lastNovelScanMs) < (baseline ? 1000L : (3000L + (phaseShiftMs % 1000L)))) {
            return;
        }
        double bx = bot.getX();
        double by = bot.getY();
        double bz = bot.getZ();
        float byaw = bot.getYRot();
        if (!baseline && novelHasLastPos) {
            double moveSq = (bx - novelLastX) * (bx - novelLastX) + (by - novelLastY) * (by - novelLastY) + (bz - novelLastZ) * (bz - novelLastZ);
            float dyaw = Math.abs((((byaw - novelLastYaw) % 360.0f) + 540.0f) % 360.0f - 180.0f);
            if (moveSq < 4.0 && dyaw < 30.0f) {
                return;
            }
        }
        lastNovelScanMs = nowMs;
        novelHasLastPos = true;
        novelLastX = bx;
        novelLastY = by;
        novelLastZ = bz;
        novelLastYaw = byaw;

        ServerLevel level = bot.serverLevel();
        long deadlineNs = System.nanoTime() + 500_000L;
        List<JsonObject> newlySeen = new ArrayList<>(5);

        int bcx = bot.blockPosition().getX() >> 4;
        int bcz = bot.blockPosition().getZ() >> 4;
        outer:
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                if (System.nanoTime() > deadlineNs) break outer;
                if (!level.hasChunk(bcx + dx, bcz + dz)) continue;
                LevelChunk chunk = level.getChunk(bcx + dx, bcz + dz);
                for (BlockEntity be : chunk.getBlockEntities().values()) {
                    if (System.nanoTime() > deadlineNs) break outer;
                    BlockPos pos = be.getBlockPos();
                    if (pos.distSqr(bot.blockPosition()) > 144.0) continue;
                    if (!WorldSnapshotService.hasVisualBlockLos(level, bot, pos)) continue;
                    String blockId = BuiltInRegistries.BLOCK.getKey(be.getBlockState().getBlock()).toString();
                    if (agentState.markSeenBlockIdIfNew(blockId, 512) && !baseline && newlySeen.size() < 5) {
                        JsonObject bObj = new JsonObject();
                        bObj.addProperty("id", blockId);
                        bObj.addProperty("x", pos.getX());
                        bObj.addProperty("y", pos.getY());
                        bObj.addProperty("z", pos.getZ());
                        bObj.addProperty("has_block_entity", true);
                        newlySeen.add(bObj);
                    }
                }
            }
        }

        if (System.nanoTime() <= deadlineNs) {
            Vec3 eye = bot.getEyePosition();
            Vec3 end = eye.add(bot.getViewVector(1.0f).scale(12.0));
            BlockHitResult lookHit = level.clip(new ClipContext(eye, end, ClipContext.Block.OUTLINE, ClipContext.Fluid.NONE, bot));
            if (lookHit.getType() == HitResult.Type.BLOCK && level.isLoaded(lookHit.getBlockPos())) {
                BlockPos pos = lookHit.getBlockPos();
                if (!WorldSnapshotService.hasOpaqueLavaBetween(level, bot, eye, lookHit.getLocation(), pos, 32)
                        && WorldSnapshotService.hasVisualBlockLos(level, bot, pos, 32)) {
                    var st = level.getBlockState(pos);
                    String blockId = BuiltInRegistries.BLOCK.getKey(st.getBlock()).toString();
                    if (agentState.markSeenBlockIdIfNew(blockId, 512) && !baseline && newlySeen.size() < 5) {
                        JsonObject bObj = new JsonObject();
                        bObj.addProperty("id", blockId);
                        bObj.addProperty("x", pos.getX());
                        bObj.addProperty("y", pos.getY());
                        bObj.addProperty("z", pos.getZ());
                        bObj.addProperty("has_block_entity", st.hasBlockEntity());
                        newlySeen.add(bObj);
                    }
                }
            }
        }

        if (baseline) {
            novelBlockBaselineRemaining--;
            return;
        }
        if (!newlySeen.isEmpty() && (nowMs - lastNovelBlockEventMs) >= 45_000L) {
            lastNovelBlockEventMs = nowMs;
            JsonArray arr = new JsonArray();
            List<String> ids = new ArrayList<>();
            for (JsonObject o : newlySeen) {
                arr.add(o);
                ids.add(o.get("id").getAsString());
            }
            JsonObject evData = new JsonObject();
            evData.add("blocks", arr);
            eventBus.publish("novel_block_seen",
                    "Spotted unfamiliar block(s): " + String.join(", ", ids),
                    evData);
        }
    }

    private void tickOverheadDisplay(boolean isSpeakingNow) {
        if (!hasLivingCompanion() || !config.isShowOverheadStatus()) {
            discardOverheadDisplay();
            return;
        }
        ServerLevel level = companion.serverLevel();
        if (overheadDisplay == null || overheadDisplay.isRemoved() || overheadDisplay.level() != level) {
            discardOverheadDisplay();
            Display.TextDisplay display = new Display.TextDisplay(EntityType.TEXT_DISPLAY, level);
            display.addTag(OVERHEAD_TAG);
            display.setNoGravity(true);
            display.setInvulnerable(true);
            display.setSilent(true);

            DisplayAccessor da = (DisplayAccessor) display;
            da.minefriend$setBillboardConstraints(Display.BillboardConstraints.CENTER);
            da.minefriend$setTransformation(new Transformation(
                    new Vector3f(0.0f, 0.0f, 0.0f),
                    new Quaternionf(),
                    new Vector3f(0.75f, 0.75f, 0.75f),
                    new Quaternionf()
            ));
            da.minefriend$setViewRange(0.6f);
            da.minefriend$setPosRotInterpolationDuration(2);

            TextDisplayAccessor tda = (TextDisplayAccessor) display;
            tda.minefriend$setLineWidth(220);
            tda.minefriend$setBackgroundColor(0x66000000);
            tda.minefriend$setFlags(Display.TextDisplay.FLAG_SHADOW);

            display.setPos(companion.getX(), companion.getY() + companion.getBbHeight() + 0.52, companion.getZ());
            if (level.addFreshEntity(display)) {
                overheadDisplay = display;
                lastRenderedOverheadKey = "";
            } else {
                return;
            }
        }

        overheadDisplay.setPos(companion.getX(), companion.getY() + companion.getBbHeight() + 0.52, companion.getZ());

        OverheadStatus st = resolveOverheadStatus(isSpeakingNow);
        String renderKey = st.kind() + "|" + st.text();
        if (!renderKey.equals(lastRenderedOverheadKey)) {
            ((TextDisplayAccessor) overheadDisplay).minefriend$setText(
                    Component.literal(st.text()).withStyle(st.color())
            );
            lastRenderedOverheadKey = renderKey;
        }
    }

    public synchronized void discardOverheadDisplay() {
        if (overheadDisplay != null) {
            try {
                overheadDisplay.discard();
            } catch (Throwable ignored) {
            }
            overheadDisplay = null;
        }
        lastRenderedOverheadKey = "";
    }

    public synchronized boolean ownsOverheadEntity(Display.TextDisplay candidate) {
        return candidate != null && candidate == overheadDisplay;
    }

    public synchronized JsonObject getPresenceStatusJson() {
        JsonObject o = new JsonObject();
        o.addProperty("companion_key", key);
        o.addProperty("joined", isJoinedInSession());
        o.addProperty("alive", hasLivingCompanion());
        o.addProperty("awaiting_respawn", isAwaitingRespawn());
        o.addProperty("identity_name", getCurrentIdentityName());
        o.addProperty("slim_arms", currentSlimArms);
        o.addProperty("session_death_count", sessionDeathCount);
        if (!lastDeathMessage.isEmpty()) {
            o.addProperty("last_death_message", lastDeathMessage);
        }
        if (lastDeathPos != null) {
            JsonObject dp = new JsonObject();
            dp.addProperty("dimension", lastDeathDimension);
            dp.addProperty("x", Math.round(lastDeathPos.x * 10.0) / 10.0);
            dp.addProperty("y", Math.round(lastDeathPos.y * 10.0) / 10.0);
            dp.addProperty("z", Math.round(lastDeathPos.z * 10.0) / 10.0);
            o.add("last_death_pos", dp);
        }
        return o;
    }

    private static boolean isPassiveBranch(String branch) {
        String b = branch.trim().toLowerCase(Locale.ROOT);
        return b.isEmpty() || "idle".equals(b) || "paused".equals(b)
                || "kernel/idle".equals(b) || b.endsWith("/idle")
                || "idle_companion".equals(b) || b.endsWith("/idle_companion");
    }

    private static String stripModulePrefix(String raw) {
        String s = raw.replace('\\', '/');
        if (s.endsWith(".js")) s = s.substring(0, s.length() - 3);
        for (String prefix : new String[]{"skills/", "queries/", "projects/", "mechanics/", "cognition/", "motor/", "behaviors/"}) {
            if (s.startsWith(prefix)) {
                return s.substring(prefix.length());
            }
        }
        return s;
    }

    private static String truncate(String s, int maxLen) {
        if (s.length() <= maxLen) return s;
        return s.substring(0, Math.max(1, maxLen - 3)) + "...";
    }

    private static String clampName(String raw) {
        if (raw == null || raw.isBlank()) return "";
        String t = raw.trim();
        return t.length() > 16 ? t.substring(0, 16) : t;
    }
}
