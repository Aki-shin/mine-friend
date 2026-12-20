package dev.minefriend.server;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import dev.minefriend.brain.BotHardwareBridge;
import dev.minefriend.brain.JsBrainEngine;
import dev.minefriend.events.EventBusQueue;
import dev.minefriend.memory.AgentStateService;
import dev.minefriend.world.PerceptionPolicy;
import dev.minefriend.world.WorldSnapshotService;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.NeutralMob;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.monster.Enemy;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.LongSupplier;

/**
 * Lock-free, caller-confined perception/watchdog monitor extracted from {@link CompanionInstance}.
 * MUST NEVER introduce its own {@code synchronized} lock or hold a back-reference to {@link CompanionInstance}.
 * All state-mutating methods are invoked under {@link CompanionInstance}'s existing lifecycle synchronization.
 */
public final class CompanionPerceptionMonitor {
    private record AttentionTarget(UUID speakerUuid, long untilMs) {}

    private final LongSupplier clockMs;
    private final ActionStallTracker actionStallTracker = new ActionStallTracker();

    private volatile AttentionTarget attentionTarget = null;

    // Friend state baseline + per-category cooldowns
    private UUID lastObservedFriendUuid = null;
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

    // Fluid-contact tracking (trailing 15-tick horizontal position ring + 2s dry hysteresis)
    private static final int POS_HIST_LEN = 16;
    private final double[] posHistX = new double[POS_HIST_LEN];
    private final double[] posHistY = new double[POS_HIST_LEN];
    private final double[] posHistZ = new double[POS_HIST_LEN];
    private int posHistIdx = 0;
    private int posHistCount = 0;
    private boolean fluidBaselineSeeded = false;
    private String lastFluidDim = "";
    private String lastCanonicalFluidId = "";
    private boolean wasInFluid = false;
    private long lastDrySinceMs = 0L;
    private long lastFluidContactEventMs = 0L;

    // Player Action Feed proactive friend_action state (1.5s micro-batch + adaptive habituation)
    private long lastActionFeedEmittedSeq = 0L;
    private long lastActionFeedEventMs = 0L;
    private long pendingActionBatchStartMs = 0L;
    private String lastActionFeedKindSig = "";
    private int actionFeedRepeatStreak = 0;

    // Non-hardcoded memory consolidation nudge state
    private boolean consolidationWasSleeping = false;
    private long consolidationIdleSinceMs = 0L;
    private long lastConsolidationSuggestMs = 0L;

    public CompanionPerceptionMonitor() {
        this(System::currentTimeMillis);
    }

    public CompanionPerceptionMonitor(LongSupplier clockMs) {
        this.clockMs = clockMs != null ? clockMs : System::currentTimeMillis;
    }

    void resetOnSpawn() {
        this.novelBlockBaselineRemaining = 2;
        this.novelHasLastPos = false;
        this.noticedHostilesExpiryMs.clear();
        this.pendingPickupCounts.clear();
        this.pendingPickupFrom = "";
        this.pendingPickupWindowStartMs = 0L;
        this.hasObservedFriendBaseline = false;
        this.lastObservedFriendUuid = null;
        this.lastObservedFriendDim = "";
        this.consecutiveAirborneHoverTicks = 0;
        this.attentionTarget = null;
        this.actionStallTracker.reset();
        this.posHistCount = 0;
        this.posHistIdx = 0;
        this.fluidBaselineSeeded = false;
        this.lastFluidDim = "";
        this.lastCanonicalFluidId = "";
        this.wasInFluid = false;
        this.lastDrySinceMs = 0L;
        this.pendingActionBatchStartMs = 0L;
        this.lastActionFeedKindSig = "";
        this.actionFeedRepeatStreak = 0;
        this.consolidationWasSleeping = false;
        this.consolidationIdleSinceMs = 0L;
    }

    void resetOnLeaveOrDeath() {
        this.pendingPickupCounts.clear();
        this.pendingPickupFrom = "";
        this.pendingPickupWindowStartMs = 0L;
        this.noticedHostilesExpiryMs.clear();
        this.hasObservedFriendBaseline = false;
        this.lastObservedFriendUuid = null;
        this.lastObservedFriendDim = "";
        this.consecutiveAirborneHoverTicks = 0;
        this.attentionTarget = null;
        this.novelHasLastPos = false;
        this.actionStallTracker.reset();
        this.posHistCount = 0;
        this.posHistIdx = 0;
        this.fluidBaselineSeeded = false;
        this.lastFluidDim = "";
        this.lastCanonicalFluidId = "";
        this.wasInFluid = false;
        this.lastDrySinceMs = 0L;
        this.pendingActionBatchStartMs = 0L;
        this.lastActionFeedKindSig = "";
        this.actionFeedRepeatStreak = 0;
        this.consolidationWasSleeping = false;
        this.consolidationIdleSinceMs = 0L;
    }

    void resetStallTracker() {
        this.actionStallTracker.reset();
    }

    void requestAttentionLook(UUID speakerUuid, long ttlMs) {
        if (speakerUuid == null) return;
        long now = clockMs.getAsLong();
        long until = now + Math.max(400L, Math.min(8000L, ttlMs));
        AttentionTarget cur = this.attentionTarget;
        if (cur != null && speakerUuid.equals(cur.speakerUuid())) {
            until = Math.max(cur.untilMs(), until);
        }
        this.attentionTarget = new AttentionTarget(speakerUuid, until);
    }

    void tickAttentionLook(MinecraftServer server, CompanionServerPlayer bot, boolean allowed, long nowMs) {
        if (!allowed || server == null || bot == null) return;
        AttentionTarget tgt = this.attentionTarget;
        if (tgt == null || nowMs >= tgt.untilMs()) return;
        ServerPlayer speaker = server.getPlayerList().getPlayer(tgt.speakerUuid());
        if (speaker == null || speaker.isRemoved() || speaker.isSpectator()
                || speaker.isInvisibleTo(bot) || speaker.serverLevel() != bot.serverLevel()) {
            return;
        }
        if (bot.distanceToSqr(speaker) > PerceptionPolicy.CHAT_ATTENTION_DIST_SQ) {
            return;
        }
        if (PerceptionPolicy.hasVisualEntityLos(bot.serverLevel(), bot, speaker)) {
            bot.lookAtPoint(speaker.getEyePosition(), 24.0f);
        }
    }

    public void onCompanionItemPickedUp(CompanionServerPlayer bot, ItemEntity ie, int amount, EventBusQueue eventBus) {
        if (bot == null || ie == null || amount <= 0 || eventBus == null) return;
        Entity owner = ie.getOwner();
        if (!(owner instanceof Player giver) || giver.getUUID().equals(bot.getUUID())) {
            return;
        }
        boolean canIdentify = !giver.isInvisibleTo(bot)
                && PerceptionPolicy.hasVisualEntityLos(bot.serverLevel(), bot, giver);
        String from = canIdentify ? giver.getGameProfile().getName() : "unknown";
        String itemId = BuiltInRegistries.ITEM.getKey(ie.getItem().getItem()).toString();
        long nowMs = clockMs.getAsLong();
        if (!pendingPickupCounts.isEmpty() && (!from.equals(pendingPickupFrom) || (nowMs - pendingPickupWindowStartMs) > 1500L)) {
            flushPendingItemPickups(eventBus);
        }
        if (pendingPickupCounts.isEmpty()) {
            pendingPickupFrom = from;
            pendingPickupWindowStartMs = nowMs;
        }
        pendingPickupCounts.merge(itemId, amount, Integer::sum);
    }

    public void maybeFlushPendingPickups(long nowMs, EventBusQueue eventBus) {
        if (!pendingPickupCounts.isEmpty() && (nowMs - pendingPickupWindowStartMs) >= 1000L) {
            flushPendingItemPickups(eventBus);
        }
    }

    void flushPendingItemPickups(EventBusQueue eventBus) {
        if (pendingPickupCounts.isEmpty() || eventBus == null) return;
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

    void checkFriendStateTransitions(
            CompanionServerPlayer bot,
            ServerPlayer human,
            long nowMs,
            EventBusQueue eventBus
    ) {
        if (bot == null || human == null || eventBus == null || human.serverLevel() != bot.serverLevel()) {
            hasObservedFriendBaseline = false;
            lastObservedFriendUuid = null;
            lastObservedFriendDim = "";
            consecutiveAirborneHoverTicks = 0;
            return;
        }
        if (human.isSpectator() || human.isInvisibleTo(bot)
                || bot.distanceToSqr(human) > PerceptionPolicy.FRIEND_ACTION_LOS_MAX_DIST * PerceptionPolicy.FRIEND_ACTION_LOS_MAX_DIST) {
            hasObservedFriendBaseline = false;
            lastObservedFriendUuid = null;
            lastObservedFriendDim = "";
            consecutiveAirborneHoverTicks = 0;
            return;
        }
        UUID huuid = human.getUUID();
        String dim = bot.serverLevel().dimension().location().toString();
        if (hasObservedFriendBaseline && (!Objects.equals(lastObservedFriendUuid, huuid)
                || !Objects.equals(lastObservedFriendDim, dim))) {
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
            if (!PerceptionPolicy.hasVisualEntityLos(bot.serverLevel(), bot, human)) {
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
                || !Objects.equals(vehicle, lastObsFriendVehicle);
        if (!flyingTransition && !fallFlyingChanged && !vehicleChanged) {
            return;
        }
        if (!PerceptionPolicy.hasVisualEntityLos(bot.serverLevel(), bot, human)) {
            return;
        }

        boolean flightReady = flyingTransition && (nowMs - lastFriendFlightEventMs >= 120_000L);
        boolean glideReady = fallFlyingChanged && (nowMs - lastFriendGlideEventMs >= 25_000L);
        boolean vehicleReady = vehicleChanged && (nowMs - lastFriendVehicleEventMs >= 25_000L);

        JsonArray changes = new JsonArray();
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

    void tickActionStallWatchdog(
            CompanionServerPlayer bot,
            long nowMs,
            boolean brainEnabled,
            JsBrainEngine jsBrain,
            BotHardwareBridge hardwareBridge,
            EventBusQueue eventBus
    ) {
        if (bot == null || !brainEnabled || eventBus == null) {
            actionStallTracker.reset();
            return;
        }
        String branch = jsBrain != null ? jsBrain.getActiveBranchName() : "idle";
        int qSize = jsBrain != null ? jsBrain.getTaskQueueSize() : 0;
        boolean activeWork = qSize > 0
                || (jsBrain != null ? (!jsBrain.isPassiveBranchActive() && !CompanionInstance.isPassiveBranch(branch)) : !CompanionInstance.isPassiveBranch(branch));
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
        if (jsBrain != null && actionStallTracker.getConsecutiveEmits() == 1) {
            jsBrain.recordSkillStall(branch, "action_stalled:" + stalledSec + "s");
        }
        eventBus.publish("action_stalled",
                "No physical progress for " + stalledSec + "s during '" + branch + "'",
                d);
    }

    static long computeInventoryFingerprint(CompanionServerPlayer bot, boolean containerOpen) {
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

    public void tickHostileNoticed(CompanionServerPlayer bot, long nowMs, EventBusQueue eventBus) {
        if (bot == null || eventBus == null || !eventBus.hasActiveWaiter()) return;
        if ((nowMs - lastHostileCheckMs) < 1000L || (nowMs - lastHostileEventMs) < 20_000L) {
            return;
        }
        lastHostileCheckMs = nowMs;
        noticedHostilesExpiryMs.entrySet().removeIf(e -> e.getValue() <= nowMs);

        ServerLevel level = bot.serverLevel();
        var box = bot.getBoundingBox().inflate(16.0);
        boolean invulnOrCreative = bot.isCreative() || bot.getAbilities().invulnerable;
        List<Mob> mobs = new ArrayList<>(level.getEntitiesOfClass(Mob.class, box,
                m -> m.isAlive() && !m.isInvisibleTo(bot)
                        && (m.getTarget() == bot
                            || (!invulnOrCreative && m instanceof Enemy && !(m instanceof NeutralMob nm && nm.getTarget() == null)))));
        mobs.sort(Comparator.comparingDouble(bot::distanceToSqr));
        int checked = 0;
        for (Mob mob : mobs) {
            if (++checked > 8) break;
            if (noticedHostilesExpiryMs.containsKey(mob.getId())) continue;
            if (!PerceptionPolicy.hasVisualEntityLos(level, bot, mob)) continue;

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

    void tickNovelBlockSeen(
            CompanionServerPlayer bot,
            long nowMs,
            String companionKey,
            AgentStateService agentState,
            EventBusQueue eventBus
    ) {
        if (bot == null || agentState == null || eventBus == null) return;
        boolean baseline = novelBlockBaselineRemaining > 0;
        if (!baseline && !eventBus.hadActiveWaiterWithin(90_000L)) {
            return;
        }
        long phaseShiftMs = Math.abs((companionKey == null ? "" : companionKey).hashCode() % 60) * 50L;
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
                    if (pos.distSqr(bot.blockPosition()) > PerceptionPolicy.NEAR_BLOCK_RADIUS_SQ) continue;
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
            Vec3 end = eye.add(bot.getViewVector(1.0f).scale(PerceptionPolicy.NEAR_BLOCK_RADIUS));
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
        if (!newlySeen.isEmpty()
                && eventBus.hadActiveWaiterWithin(90_000L)
                && (nowMs - lastNovelBlockEventMs) >= 45_000L) {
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

    void tickBotMotionHistory(CompanionServerPlayer bot) {
        if (bot == null) return;
        posHistX[posHistIdx] = bot.getX();
        posHistY[posHistIdx] = bot.getY();
        posHistZ[posHistIdx] = bot.getZ();
        posHistIdx = (posHistIdx + 1) % POS_HIST_LEN;
        if (posHistCount < POS_HIST_LEN) posHistCount++;
    }

    private boolean wasBotStationary(CompanionServerPlayer bot) {
        if (posHistCount < 8) return true;
        int oldestIdx = (posHistIdx - posHistCount + POS_HIST_LEN) % POS_HIST_LEN;
        double dx = bot.getX() - posHistX[oldestIdx];
        double dy = bot.getY() - posHistY[oldestIdx];
        double dz = bot.getZ() - posHistZ[oldestIdx];
        return (dx * dx + dy * dy + dz * dz) <= 0.49; // <= 0.7 blocks 3D over ~15 ticks
    }

    void tickFluidContact(
            CompanionServerPlayer bot,
            long nowMs,
            boolean brainEnabled,
            String activeBranch,
            boolean passiveBranch,
            EventBusQueue eventBus
    ) {
        if (bot == null || eventBus == null) return;
        ServerLevel level = bot.serverLevel();
        String dim = level.dimension().location().toString();
        var feetFs = WorldSnapshotService.detectFeetFluidState(level, bot);
        var eyeFs = WorldSnapshotService.detectEyeFluidState(level, bot);
        String feetFluidId = WorldSnapshotService.canonicalFluidId(feetFs);
        String eyeFluidId = WorldSnapshotService.canonicalFluidId(eyeFs);
        String canonicalFluid = !eyeFluidId.isEmpty() ? eyeFluidId : feetFluidId;
        if (canonicalFluid.isEmpty()) {
            if (bot.isInLava()) canonicalFluid = "minecraft:lava";
            else if (bot.isInWater()) canonicalFluid = "minecraft:water";
        }
        boolean inFluid = !canonicalFluid.isEmpty();
        boolean flowing = (!feetFs.isEmpty() && !feetFs.isSource()) || (!eyeFs.isEmpty() && !eyeFs.isSource());

        if (!fluidBaselineSeeded || !Objects.equals(lastFluidDim, dim)) {
            fluidBaselineSeeded = true;
            lastFluidDim = dim;
            lastCanonicalFluidId = canonicalFluid;
            wasInFluid = inFluid;
            lastDrySinceMs = inFluid ? 0L : nowMs;
            return;
        }

        if (!inFluid) {
            if (wasInFluid) {
                wasInFluid = false;
                lastDrySinceMs = nowMs;
            } else if (lastDrySinceMs == 0L) {
                lastDrySinceMs = nowMs;
            }
            return;
        }

        boolean switchedFluidType = !lastCanonicalFluidId.isEmpty() && !lastCanonicalFluidId.equals(canonicalFluid);
        boolean inLavaNow = bot.isInLava() || "minecraft:lava".equals(canonicalFluid);
        boolean switchDebounced = switchedFluidType && (inLavaNow || (nowMs - lastFluidContactEventMs) >= 2_500L);
        boolean dryLongEnough = !wasInFluid && lastDrySinceMs > 0L && (nowMs - lastDrySinceMs) >= 2_000L;
        boolean cooledDown = (nowMs - lastFluidContactEventMs) >= 15_000L;
        boolean shouldEmit = switchDebounced || (dryLongEnough && cooledDown);

        wasInFluid = true;
        lastCanonicalFluidId = canonicalFluid;
        lastDrySinceMs = 0L;

        if (!shouldEmit || !brainEnabled || !eventBus.hadActiveWaiterWithin(90_000L)) {
            return;
        }
        lastFluidContactEventMs = nowMs;
        boolean stationary = wasBotStationary(bot);
        boolean inLava = bot.isInLava() || "minecraft:lava".equals(canonicalFluid);
        boolean underWater = bot.isUnderWater() || !eyeFluidId.isEmpty();
        boolean creative = bot.isCreative();
        boolean severe = !creative && (inLava || !"minecraft:water".equals(canonicalFluid) || stationary || underWater);

        JsonObject d = new JsonObject();
        d.addProperty("fluid_id", canonicalFluid);
        d.addProperty("flowing", flowing);
        d.addProperty("under_water", underWater);
        if (!eyeFluidId.isEmpty()) d.addProperty("eye_fluid", eyeFluidId);
        d.addProperty("in_lava", inLava);
        d.addProperty("bot_was_stationary", stationary);
        d.addProperty("severe", severe);
        d.addProperty("is_idle", passiveBranch);
        d.addProperty("active_branch", activeBranch != null ? activeBranch : "idle");
        d.addProperty("creative", creative);
        JsonArray pos = new JsonArray();
        pos.add(Math.round(bot.getX() * 10.0) / 10.0);
        pos.add(Math.round(bot.getY() * 10.0) / 10.0);
        pos.add(Math.round(bot.getZ() * 10.0) / 10.0);
        d.add("pos", pos);

        String summary = (stationary ? "Flooded by " : "Entered ") + canonicalFluid
                + (flowing ? " (flowing)" : "")
                + (underWater ? " — submerged" : "");
        eventBus.publish("fluid_contact", summary, d);
    }

    void tickPlayerActionFeed(
            CompanionServerPlayer bot,
            dev.minefriend.MineFriendRuntime runtime,
            long nowMs,
            boolean brainEnabled,
            boolean passiveBranch,
            EventBusQueue eventBus
    ) {
        if (bot == null || runtime == null || eventBus == null || !brainEnabled || !eventBus.hadActiveWaiterWithin(90_000L)) {
            return;
        }
        var snap = runtime.getPlayerActionFeed().snapshotForCompanionAt(
                nowMs,
                bot.getUUID(),
                bot.serverLevel().dimension().location().toString(),
                bot.getX(), bot.getY(), bot.getZ(),
                lastActionFeedEmittedSeq,
                30,
                16.0,
                6,
                null
        );
        if (snap.entries().isEmpty()) {
            pendingActionBatchStartMs = 0L;
            return;
        }
        if (pendingActionBatchStartMs == 0L) {
            pendingActionBatchStartMs = nowMs;
        }
        // 1.5s micro-batch debounce so rapid breaks/places coalesce cleanly
        if ((nowMs - pendingActionBatchStartMs) < 1_500L) {
            return;
        }

        java.util.TreeSet<String> distinctKinds = new java.util.TreeSet<>();
        for (JsonObject eo : snap.entries()) {
            distinctKinds.add(eo.get("kind").getAsString());
        }
        String sig = String.join(",", distinctKinds);
        boolean isHighSalience = snap.hasHighSalience() || snap.minDist() <= 5.0 || !sig.equals(lastActionFeedKindSig);
        long baseCooldownMs;
        if (isHighSalience) {
            baseCooldownMs = 6_000L;
        } else {
            long[] tiers = {8_000L, 20_000L, 45_000L};
            baseCooldownMs = tiers[Math.min(actionFeedRepeatStreak, tiers.length - 1)];
        }
        if (!passiveBranch && !isHighSalience) {
            baseCooldownMs *= 2L;
        }
        if (lastActionFeedEventMs > 0L && (nowMs - lastActionFeedEventMs) < baseCooldownMs) {
            return;
        }

        lastActionFeedEmittedSeq = snap.maxSeq();
        lastActionFeedEventMs = nowMs;
        pendingActionBatchStartMs = 0L;
        if (sig.equals(lastActionFeedKindSig) && !isHighSalience) {
            actionFeedRepeatStreak = Math.min(2, actionFeedRepeatStreak + 1);
        } else {
            lastActionFeedKindSig = sig;
            actionFeedRepeatStreak = 0;
        }

        JsonArray actionsArr = new JsonArray();
        List<String> parts = new ArrayList<>(snap.entries().size());
        for (JsonObject eo : snap.entries()) {
            actionsArr.add(eo);
            String actor = eo.get("actor").getAsString();
            String kind = eo.get("kind").getAsString();
            String target = eo.has("target") ? eo.get("target").getAsString() : "";
            int cnt = eo.has("count") ? eo.get("count").getAsInt() : 1;
            String fl = eo.has("fluid") ? (" [fluid=" + eo.get("fluid").getAsString() + "]") : "";
            parts.add(actor + " " + kind + (cnt > 1 ? " x" + cnt : "") + (target.isEmpty() ? "" : " " + target) + fl);
        }
        JsonObject payload = new JsonObject();
        payload.add("actions", actionsArr);
        payload.addProperty("high_salience", isHighSalience);
        payload.addProperty("min_dist", Math.round(snap.minDist() * 10.0) / 10.0);
        eventBus.publish("friend_action", String.join("; ", parts), payload);
    }

    public static String evaluateConsolidationTrigger(
            boolean brainEnabled,
            boolean hadRecentWaiter,
            boolean isSleeping,
            boolean wasSleeping,
            boolean isAlive,
            boolean isIdle,
            boolean isThinking,
            long idleDurationMs,
            long nowMs,
            long lastSuggestMs,
            AgentStateService.StmConsolidationMetrics metrics
    ) {
        if (!brainEnabled || !hadRecentWaiter || metrics == null) return "";
        if (lastSuggestMs > 0L && (nowMs - lastSuggestMs) < 600_000L) return "";
        if (metrics.unconsolidatedCount() < 10 || metrics.newSinceLastSuggest() < 6) return "";
        if (!wasSleeping && isSleeping) return "sleep";
        if (isAlive && isIdle && !isThinking && idleDurationMs >= 30_000L && metrics.episodesCount() >= 24) {
            return "stm_full";
        }
        return "";
    }

    void tickMemoryConsolidationCheck(
            CompanionServerPlayer bot,
            AgentStateService agentState,
            JsBrainEngine jsBrain,
            EventBusQueue eventBus,
            boolean isThinking,
            long nowMs
    ) {
        if (bot == null || agentState == null || jsBrain == null || eventBus == null) return;
        boolean sleepingNow = bot.isSleeping();
        boolean isIdle = jsBrain.isPassiveBranchActive() && jsBrain.getTaskQueueSize() == 0;
        if (isIdle && !isThinking) {
            if (consolidationIdleSinceMs == 0L) {
                consolidationIdleSinceMs = nowMs;
            }
        } else {
            consolidationIdleSinceMs = 0L;
        }
        long idleDur = consolidationIdleSinceMs > 0L ? (nowMs - consolidationIdleSinceMs) : 0L;
        AgentStateService.StmConsolidationMetrics metrics = agentState.getStmConsolidationMetrics();
        String trigger = evaluateConsolidationTrigger(
                jsBrain.isBrainEnabled(),
                eventBus.hadActiveWaiterWithin(90_000L),
                sleepingNow,
                consolidationWasSleeping,
                bot.isAlive(),
                isIdle,
                isThinking,
                idleDur,
                nowMs,
                lastConsolidationSuggestMs,
                metrics
        );
        consolidationWasSleeping = sleepingNow;
        if (!trigger.isEmpty()) {
            lastConsolidationSuggestMs = nowMs;
            agentState.markConsolidationSuggested();
            JsonObject evData = new JsonObject();
            evData.addProperty("trigger", trigger);
            evData.addProperty("stm_count", metrics.episodesCount());
            evData.addProperty("unconsolidated_count", metrics.unconsolidatedCount());
            evData.addProperty("diary_empty", metrics.diaryEmpty());
            eventBus.publish(
                    "memory_consolidation_suggested",
                    "Memory consolidation suggested (" + trigger + ", unconsolidated=" + metrics.unconsolidatedCount() + ")",
                    evData
            );
        }
    }
}
