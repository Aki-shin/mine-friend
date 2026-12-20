package dev.minefriend.brain;

import dev.minefriend.MineFriendRuntime;
import dev.minefriend.events.EventBusQueue;
import dev.minefriend.memory.AgentStateService;
import dev.minefriend.memory.WorldMapService;
import dev.minefriend.modded.ModdedInspectorService;
import dev.minefriend.navigation.VoxelPathfinder;
import dev.minefriend.server.CompanionServerPlayer;
import dev.minefriend.world.FriendActionTracker;
import dev.minefriend.world.WorldSnapshotService;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.effect.MobEffectCategory;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.MobCategory;
import net.minecraft.world.entity.PlayerRideable;
import net.minecraft.world.entity.TamableAnimal;
import net.minecraft.world.entity.ai.attributes.Attribute;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.animal.Animal;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.monster.Creeper;
import net.minecraft.world.entity.monster.Enemy;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.entity.projectile.Projectile;
import net.minecraft.world.entity.projectile.ProjectileUtil;
import net.minecraft.world.entity.vehicle.AbstractMinecart;
import net.minecraft.world.entity.vehicle.Boat;
import net.minecraft.world.food.FoodProperties;
import net.minecraft.world.inventory.InventoryMenu;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.Equipable;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.ProjectileWeaponItem;
import net.minecraft.world.item.enchantment.ItemEnchantments;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.FallingBlock;
import net.minecraft.world.level.block.TntBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.EntityHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

/**
 * Dual-mode low-level hardware syscall & fast native scanner facade exposed to JS as {@code ctx}.
 * Delegates state, actuation, perception, and cognition bridges to focused package classes while
 * keeping all JS-visible DTO View classes public and static here for Rhino & test compatibility.
 */
public final class BotHardwareBridge {

    public record PlacedNotableBlock(long seq, String blockId, int x, int y, int z, long timestampMs) {}

    public static final class PlayerView {
        public final String name;
        public final double x;
        public final double y;
        public final double z;
        public final double distance;
        public final float health;
        public final String mainHand;
        public final boolean crouching;
        public final boolean flying;
        public final boolean sleeping;
        public final boolean visible;

        public PlayerView(
                String name,
                double x,
                double y,
                double z,
                double distance,
                float health,
                String mainHand,
                boolean crouching,
                boolean flying,
                boolean sleeping,
                boolean visible
        ) {
            this.name = name;
            this.x = x;
            this.y = y;
            this.z = z;
            this.distance = distance;
            this.health = health;
            this.mainHand = mainHand;
            this.crouching = crouching;
            this.flying = flying;
            this.sleeping = sleeping;
            this.visible = visible;
        }
    }

    public record ActionTelemetrySnapshot(
            Map<String, Long> blocksBroken,
            Map<String, Long> blocksPlaced,
            List<PlacedNotableBlock> recentNotablePlacements,
            double totalPathDistance,
            long jumpEvents,
            long waterTicks,
            long airTicks,
            double activeTaskAgeSec
    ) {
        public ActionTelemetrySnapshot(
                Map<String, Long> blocksBroken,
                Map<String, Long> blocksPlaced,
                List<PlacedNotableBlock> recentNotablePlacements
        ) {
            this(blocksBroken, blocksPlaced, recentNotablePlacements, 0.0, 0L, 0L, 0L, 0.0);
        }
    }

    private final BridgeTickState tickState;
    private final BotVisionScanner visionScanner;

    void setModKnowledgeOverride(dev.minefriend.memory.ModKnowledgeService modKnowledge) {
        this.tickState.modKnowledgeOverride = modKnowledge;
    }

    public final SelfApi self;
    public final FriendApi friend;
    public final BotCognitionBridges.PeersApi peers;
    public final BotActuatorApi raw;
    public final NavComputeApi nav;
    public final BotSensorsApi sensors;
    public final BotCognitionBridges.StateBridgeApi state;
    public final BotCognitionBridges.MapBridgeApi map;
    public final BotCognitionBridges.EventsApi events;

    public BotHardwareBridge(MineFriendRuntime runtime, Object ignoredClientGestureController) {
        this(runtime, ignoredClientGestureController, null, null, null, null, null);
    }

    public BotHardwareBridge(
            MineFriendRuntime runtime,
            Object ignoredClientGestureController,
            AgentStateService agentStateOverride,
            EventBusQueue eventBusOverride,
            JsBrainEngine jsBrainOverride,
            Consumer<String> selfChatMarker
    ) {
        this(runtime, ignoredClientGestureController, agentStateOverride, eventBusOverride, jsBrainOverride, null, selfChatMarker);
    }

    public BotHardwareBridge(
            MineFriendRuntime runtime,
            Object ignoredClientGestureController,
            AgentStateService agentStateOverride,
            EventBusQueue eventBusOverride,
            JsBrainEngine jsBrainOverride,
            WorldMapService worldMapOverride,
            Consumer<String> selfChatMarker
    ) {
        this.tickState = new BridgeTickState(
                runtime,
                agentStateOverride,
                eventBusOverride,
                jsBrainOverride,
                worldMapOverride,
                selfChatMarker
        );
        this.visionScanner = new BotVisionScanner(this.tickState);
        this.tickState.onBlockMutated = this.visionScanner::clearCache;

        this.self = new SelfApi();
        this.friend = new FriendApi();
        this.peers = new BotCognitionBridges.PeersApi(this.tickState);
        this.raw = new BotActuatorApi(this.tickState, this.visionScanner);
        this.nav = new NavComputeApi();
        this.sensors = new BotSensorsApi(this.tickState, this.visionScanner);
        this.state = new BotCognitionBridges.StateBridgeApi(this.tickState);
        this.map = new BotCognitionBridges.MapBridgeApi(this.tickState);
        this.events = new BotCognitionBridges.EventsApi(this.tickState);
    }

    public static void invalidateDatapackCaches() {
        BridgeTickState.invalidateDatapackCaches();
    }

    public static boolean isCrafting3x3Menu(net.minecraft.world.inventory.AbstractContainerMenu menu) {
        return BridgeTickState.isCrafting3x3Menu(menu);
    }

    public long getTotalBlocksBroken() {
        return tickState.totalBlocksBroken.get();
    }

    public long getTotalBlocksPlaced() {
        return tickState.totalBlocksPlaced.get();
    }

    public float getServerMiningProgress() {
        return tickState.serverMiningProgress;
    }

    public void bindReadOnlyTarget(Player botPlayer, Level worldLevel, Player humanFriend, boolean isServerMode) {
        this.tickState.player = botPlayer;
        this.tickState.level = worldLevel;
        this.tickState.friendEntity = humanFriend;
        this.tickState.serverMode = isServerMode;
        this.tickState.readOnlyView = true;
        this.tickState.pathCallsThisTick = 0;
        this.tickState.friendVisCachedThisTick = false;
        this.tickState.friendVisibleThisTick = false;
        this.tickState.friendHeightCachedThisTick = false;
        this.tickState.friendHeightThisTick = 0.0;
    }

    public BotHardwareBridge createReadOnlyQueryView(Player botPlayer, Level worldLevel, Player humanFriend, boolean isServerMode) {
        BotHardwareBridge view = new BotHardwareBridge(
                this.tickState.runtime,
                null,
                this.tickState.agentStateOverride,
                this.tickState.eventBusOverride,
                this.tickState.jsBrainOverride,
                this.tickState.worldMapOverride,
                null
        );
        view.bindReadOnlyTarget(botPlayer, worldLevel, humanFriend, isServerMode);
        view.tickState.modKnowledgeOverride = this.tickState.modKnowledgeOverride;
        view.nav.setExtraHazards(this.nav.getExtraHazards());
        return view;
    }

    public void beginServerTick(CompanionServerPlayer botPlayer, Player humanFriend) {
        this.tickState.player = botPlayer;
        this.tickState.level = botPlayer.serverLevel();
        this.tickState.friendEntity = humanFriend;
        this.tickState.serverMode = true;
        this.tickState.commonBeginTick();
    }

    public void beginClientTick(Player clientPlayer, Level clientLevel, Player friend) {
        this.tickState.player = clientPlayer;
        this.tickState.level = clientLevel;
        this.tickState.friendEntity = friend;
        this.tickState.serverMode = false;
        this.tickState.commonBeginTick();
    }

    public boolean wasBusyLastTick() {
        return this.tickState.wasBusyLastTick;
    }

    public void setListeningNow(boolean listeningNow) {
        this.tickState.isListeningNow = listeningNow;
    }

    public void endTick() {
        this.tickState.wasBusyLastTick = this.tickState.minedBlockThisTick
                || this.tickState.usedItemThisTick
                || this.tickState.controlsSetThisTick;
        this.tickState.recordProprioceptionTick();
        BotCognitionBridges.syncOpenContainerToWorldMap(this.tickState);
        if (!this.tickState.controlsSetThisTick && this.tickState.controlsOwnedByBrain) {
            this.tickState.controlsOwnedByBrain = false;
            if (this.tickState.serverMode && this.tickState.player instanceof CompanionServerPlayer sp) {
                sp.clearMovementControls();
            } else if (!this.tickState.serverMode && this.tickState.clientBridge() != null) {
                this.tickState.clientBridge().clearVirtualMovement();
            }
        }
        if (!this.tickState.usedItemThisTick && this.tickState.holdingUse) {
            this.tickState.releaseUseInternal();
        }
        if (!this.tickState.minedBlockThisTick && this.tickState.miningBlockPos != null) {
            if (this.tickState.serverMode && this.tickState.player instanceof CompanionServerPlayer sp) {
                sp.serverLevel().destroyBlockProgress(sp.getId(), this.tickState.miningBlockPos, -1);
            } else if (!this.tickState.serverMode && this.tickState.clientBridge() != null) {
                this.tickState.clientBridge().stopDestroyBlock();
            }
            this.tickState.miningBlockPos = null;
            this.tickState.serverMiningProgress = 0.0f;
        }
    }

    public String[] listCognitionHooks() {
        dev.minefriend.memory.AgentStateService st = tickState.agentState();
        java.nio.file.Path ws = st != null ? st.getBaseDir() : null;
        return DefaultBrainLibrary.getInstalledCognitionHooks(ws).toArray(new String[0]);
    }

    public void resetAll() {
        this.tickState.resetAll(this.visionScanner::clearCache);
    }

    public ActionTelemetrySnapshot snapshotActionTelemetry() {
        return this.tickState.snapshotActionTelemetry();
    }

    // ==================== 1. SELF & FRIEND ====================

    public static final class StatusEffectView {
        public final String id;
        public final int amplifier;
        public final int durationTicks;
        public final boolean beneficial;
        public final boolean harmful;

        public StatusEffectView(String id, int amplifier, int durationTicks, boolean beneficial, boolean harmful) {
            this.id = id;
            this.amplifier = amplifier;
            this.durationTicks = durationTicks;
            this.beneficial = beneficial;
            this.harmful = harmful;
        }
    }

    public static final class LastDamageView {
        public final String damageType;
        public final String msgId;
        public final float amount;
        public final String attackerType;
        public final int attackerId;
        public final String attackerName;
        public final double attackerX, attackerY, attackerZ;
        public final double attackerDistance;
        public final String blockAtFeet;
        public final String blockBelow;
        public final boolean inLava;
        public final boolean onFire;
        public final long ageMs;

        public LastDamageView(
                String damageType, String msgId, float amount,
                String attackerType, int attackerId, String attackerName,
                double attackerX, double attackerY, double attackerZ, double attackerDistance,
                String blockAtFeet, String blockBelow, boolean inLava, boolean onFire, long ageMs
        ) {
            this.damageType = damageType;
            this.msgId = msgId;
            this.amount = amount;
            this.attackerType = attackerType;
            this.attackerId = attackerId;
            this.attackerName = attackerName;
            this.attackerX = attackerX;
            this.attackerY = attackerY;
            this.attackerZ = attackerZ;
            this.attackerDistance = attackerDistance;
            this.blockAtFeet = blockAtFeet;
            this.blockBelow = blockBelow;
            this.inLava = inLava;
            this.onFire = onFire;
            this.ageMs = ageMs;
        }
    }

    public static final class FluidView {
        public final String id;
        public final boolean empty;
        public final boolean isSource;
        public final int level;
        public final int amount;
        public final boolean isWater;
        public final boolean isLava;

        public FluidView(String id, boolean empty, boolean isSource, int level, int amount, boolean isWater, boolean isLava) {
            this.id = id;
            this.empty = empty;
            this.isSource = isSource;
            this.level = level;
            this.amount = amount;
            this.isWater = isWater;
            this.isLava = isLava;
        }
    }

    public static final class SoundEventView {
        public final String soundId;
        public final String source;
        public final double x, y, z;
        public final double distance;
        public final float volume;
        public final float pitch;
        public final long ageMs;

        public SoundEventView(String soundId, String source, double x, double y, double z, double distance, float volume, float pitch, long ageMs) {
            this.soundId = soundId;
            this.source = source;
            this.x = x;
            this.y = y;
            this.z = z;
            this.distance = distance;
            this.volume = volume;
            this.pitch = pitch;
            this.ageMs = ageMs;
        }
    }

    public static final class MerchantOfferView {
        public final int index;
        public final String costAId;
        public final int costACount;
        public final String costAName;
        public final String costAComponentsJson;
        public final String costBId;
        public final int costBCount;
        public final String costBName;
        public final String costBComponentsJson;
        public final String resultId;
        public final int resultCount;
        public final String resultDisplayName;
        public final String resultComponentsJson;
        public final int uses;
        public final int maxUses;
        public final boolean outOfStock;
        public final int xp;

        public MerchantOfferView(
                int index, String costAId, int costACount, String costBId, int costBCount,
                String resultId, int resultCount, int uses, int maxUses, boolean outOfStock, int xp
        ) {
            this(index, costAId, costACount, "", "{}", costBId, costBCount, "", "{}",
                    resultId, resultCount, "", "{}", uses, maxUses, outOfStock, xp);
        }

        public MerchantOfferView(
                int index, String costAId, int costACount, String costAName, String costAComponentsJson,
                String costBId, int costBCount, String costBName, String costBComponentsJson,
                String resultId, int resultCount, String resultDisplayName, String resultComponentsJson,
                int uses, int maxUses, boolean outOfStock, int xp
        ) {
            this.index = index;
            this.costAId = costAId;
            this.costACount = costACount;
            this.costAName = costAName != null ? costAName : "";
            this.costAComponentsJson = costAComponentsJson != null ? costAComponentsJson : "{}";
            this.costBId = costBId;
            this.costBCount = costBCount;
            this.costBName = costBName != null ? costBName : "";
            this.costBComponentsJson = costBComponentsJson != null ? costBComponentsJson : "{}";
            this.resultId = resultId;
            this.resultCount = resultCount;
            this.resultDisplayName = resultDisplayName != null ? resultDisplayName : "";
            this.resultComponentsJson = resultComponentsJson != null ? resultComponentsJson : "{}";
            this.uses = uses;
            this.maxUses = maxUses;
            this.outOfStock = outOfStock;
            this.xp = xp;
        }
    }

    public static final class PathResultView {
        public final boolean complete;
        public final boolean partial;
        public final boolean timedOut;
        public final double finalDistToGoal;
        public final WaypointView[] waypoints;

        public PathResultView(boolean complete, boolean partial, boolean timedOut, double finalDistToGoal, WaypointView[] waypoints) {
            this.complete = complete;
            this.partial = partial;
            this.timedOut = timedOut;
            this.finalDistToGoal = finalDistToGoal;
            this.waypoints = waypoints;
        }
    }

    public static final class WaypointView {
        public final int x, y, z;

        WaypointView(BlockPos pos) {
            this.x = pos.getX();
            this.y = pos.getY();
            this.z = pos.getZ();
        }
    }

    public static final class BlockTarget {
        public final int x, y, z;
        public final String id;
        public final double distance;
        public final float destroySpeed;

        BlockTarget(BlockPos pos, String id, double distance, float destroySpeed) {
            this.x = pos.getX();
            this.y = pos.getY();
            this.z = pos.getZ();
            this.id = id;
            this.distance = distance;
            this.destroySpeed = destroySpeed;
        }
    }

    public static final class EntityView {
        public final int id;
        public final String type;
        public final String category;
        public final double x, y, z;
        public final double vx, vy, vz;
        public final float bbWidth, bbHeight;
        public final double distance;
        public final float health;
        public final float maxHealth;
        public final boolean visible;
        public final boolean isMonster;
        public final boolean isHostile;
        public final boolean isAnimal;
        public final boolean isItem;
        public final boolean isProjectile;
        public final boolean isVehicle;
        public final boolean isLiving;
        public final boolean isOnFire;
        public final boolean isSneaking;
        public final boolean isSprinting;
        public final boolean isAggressive;
        public final boolean isTamed;
        public final boolean isPassenger;
        public final int vehicleId;
        public final String mainHandId;
        public final String offHandId;
        public final float yaw;
        public final float pitch;
        public final String pose;
        public final String[] entityTags;
        public final String itemId;
        public final int itemCount;
        public final boolean isCreeper;
        public final float creeperSwell;

        EntityView(Player self, Entity e, boolean visible) {
            this.id = e.getId();
            this.type = BuiltInRegistries.ENTITY_TYPE.getKey(e.getType()).toString();
            MobCategory cat = e.getType().getCategory();
            this.category = cat.getName();
            this.x = e.getX();
            this.y = e.getY();
            this.z = e.getZ();
            Vec3 vel = e.getDeltaMovement();
            this.vx = vel.x;
            this.vy = vel.y;
            this.vz = vel.z;
            this.bbWidth = e.getBbWidth();
            this.bbHeight = e.getBbHeight();
            this.distance = self.distanceTo(e);
            if (e instanceof LivingEntity le) {
                this.isLiving = true;
                this.health = le.getHealth();
                this.maxHealth = le.getMaxHealth();
                this.mainHandId = BridgeTickState.itemId(le.getMainHandItem());
                this.offHandId = BridgeTickState.itemId(le.getOffhandItem());
            } else {
                this.isLiving = false;
                this.health = 1.0f;
                this.maxHealth = 1.0f;
                this.mainHandId = "minecraft:air";
                this.offHandId = "minecraft:air";
            }
            this.visible = visible;
            this.isMonster = cat == MobCategory.MONSTER;
            this.isHostile = (e instanceof Enemy) || cat == MobCategory.MONSTER;
            this.isAnimal = e instanceof Animal;
            this.isProjectile = e instanceof Projectile;
            this.isVehicle = (e instanceof Boat) || (e instanceof AbstractMinecart)
                    || (e instanceof PlayerRideable) || !e.getPassengers().isEmpty();
            this.isOnFire = e.isOnFire();
            this.isSneaking = e.isShiftKeyDown();
            this.isSprinting = e.isSprinting();
            this.isAggressive = (e instanceof Mob m) && m.isAggressive();
            this.isTamed = (e instanceof TamableAnimal ta) && ta.isTame();
            this.isPassenger = e.isPassenger();
            this.vehicleId = e.getVehicle() != null ? e.getVehicle().getId() : -1;
            this.yaw = e.getYRot();
            this.pitch = e.getXRot();
            this.pose = e.getPose().name().toLowerCase(Locale.ROOT);
            LinkedHashSet<String> tagSet = new LinkedHashSet<>();
            try {
                e.getType().builtInRegistryHolder().tags().limit(20).forEach(t -> tagSet.add("#" + t.location()));
            } catch (Throwable ignored) {}
            if (!e.getTags().isEmpty()) {
                for (String st : e.getTags()) {
                    if (tagSet.size() >= 24) break;
                    tagSet.add(st);
                }
            }
            this.entityTags = tagSet.isEmpty() ? new String[0] : tagSet.toArray(new String[0]);
            if (e instanceof ItemEntity ie) {
                this.isItem = true;
                this.itemId = BridgeTickState.itemId(ie.getItem());
                this.itemCount = ie.getItem().getCount();
            } else {
                this.isItem = false;
                this.itemId = "";
                this.itemCount = 0;
            }
            if (e instanceof Creeper c) {
                this.isCreeper = true;
                this.creeperSwell = c.getSwelling(1.0f);
            } else {
                this.isCreeper = false;
                this.creeperSwell = 0.0f;
            }
        }
    }

    public static final class SlotView {
        public final int slot;
        public final String id;
        public final int count;
        public final int maxCount;
        public final int damage;
        public final int maxDamage;
        public final int durabilityLeft;
        public final int nutrition;
        public final float saturation;
        public final boolean hasHarmfulEffect;
        public final double attackDamage;
        public final double attackSpeed;
        public final double armorValue;
        public final double armorToughness;
        public final String armorSlot;
        public final String useAction;
        public final int useDuration;
        public final boolean isProjectileWeapon;
        public final boolean hasBlockEntity;
        public final boolean isFallingBlock;
        public final boolean isFullSolidBlock;
        public final boolean isBlock;
        public final boolean isFood;
        public final String[] tags;
        public final String[] enchantments;
        public final String componentsJson;
        private final Set<String> allTags;

        SlotView(int slot, ItemStack st, Player player) {
            this.slot = slot;
            this.id = BridgeTickState.itemId(st);
            this.count = st.getCount();
            this.maxCount = st.getMaxStackSize();
            if (st.isDamageableItem()) {
                this.damage = st.getDamageValue();
                this.maxDamage = st.getMaxDamage();
                this.durabilityLeft = Math.max(0, this.maxDamage - this.damage);
            } else {
                this.damage = 0;
                this.maxDamage = 0;
                this.durabilityLeft = 0;
            }
            FoodProperties food = st.get(DataComponents.FOOD);
            this.isFood = food != null;
            this.nutrition = food != null ? food.nutrition() : 0;
            this.saturation = food != null ? food.saturation() : 0.0f;
            boolean harmful = false;
            if (food != null) {
                for (FoodProperties.PossibleEffect pe : food.effects()) {
                    var effInst = pe.effect();
                    if (effInst != null && effInst.getEffect() != null
                            && effInst.getEffect().value().getCategory() == MobEffectCategory.HARMFUL) {
                        harmful = true;
                        break;
                    }
                }
            }
            this.hasHarmfulEffect = harmful;

            this.attackDamage = computeAttributeValue(st, EquipmentSlot.MAINHAND, Attributes.ATTACK_DAMAGE, 1.0);
            this.attackSpeed = computeAttributeValue(st, EquipmentSlot.MAINHAND, Attributes.ATTACK_SPEED, 4.0);

            EquipmentSlot resolvedArmorSlot = resolveArmorSlot(st);
            this.armorSlot = resolvedArmorSlot != null ? resolvedArmorSlot.getName() : "";
            if (resolvedArmorSlot != null) {
                this.armorValue = computeAttributeValue(st, resolvedArmorSlot, Attributes.ARMOR, 0.0);
                this.armorToughness = computeAttributeValue(st, resolvedArmorSlot, Attributes.ARMOR_TOUGHNESS, 0.0);
            } else {
                this.armorValue = 0.0;
                this.armorToughness = 0.0;
            }

            this.useAction = st.getUseAnimation().name().toLowerCase(Locale.ROOT);
            this.useDuration = player != null ? st.getUseDuration(player) : 0;
            this.isProjectileWeapon = st.getItem() instanceof ProjectileWeaponItem;

            if (st.getItem() instanceof BlockItem bi) {
                this.isBlock = true;
                Block blk = bi.getBlock();
                BlockState def = blk.defaultBlockState();
                this.hasBlockEntity = def.hasBlockEntity();
                this.isFallingBlock = blk instanceof FallingBlock;
                boolean fullSolid = false;
                if (!this.hasBlockEntity && !this.isFallingBlock && !(blk instanceof TntBlock)) {
                    try {
                        fullSolid = Block.isShapeFullBlock(def.getCollisionShape(EmptyBlockGetter.INSTANCE, BlockPos.ZERO));
                    } catch (Exception ignored) {
                        fullSolid = false;
                    }
                }
                this.isFullSolidBlock = fullSolid;
            } else {
                this.isBlock = false;
                this.hasBlockEntity = false;
                this.isFallingBlock = false;
                this.isFullSolidBlock = false;
            }

            LinkedHashSet<String> fullTagSet = new LinkedHashSet<>();
            st.getTags().forEach(t -> fullTagSet.add("#" + t.location().toString().toLowerCase(Locale.ROOT)));
            this.allTags = Set.copyOf(fullTagSet);
            this.tags = st.getTags().map(t -> "#" + t.location()).limit(24).toArray(String[]::new);
            this.componentsJson = ModdedInspectorService.serializeNonEmptyComponentsJson(
                    player != null ? player.level() : null, st, 1024);

            ItemEnchantments ench = st.getOrDefault(DataComponents.ENCHANTMENTS, ItemEnchantments.EMPTY);
            if (ench.isEmpty()) {
                this.enchantments = new String[0];
            } else {
                List<String> eList = new ArrayList<>();
                for (var entry : ench.entrySet()) {
                    String eId = entry.getKey().unwrapKey()
                            .map(k -> k.location().toString())
                            .orElse("unknown");
                    eList.add(eId + ":" + entry.getIntValue());
                }
                this.enchantments = eList.toArray(new String[0]);
            }
        }

        public boolean hasTag(String tagId) {
            if (tagId == null || tagId.isBlank() || allTags.isEmpty()) return false;
            String norm = tagId.trim().toLowerCase(Locale.ROOT);
            if (!norm.startsWith("#")) norm = "#" + norm;
            return allTags.contains(norm);
        }

        private static EquipmentSlot resolveArmorSlot(ItemStack st) {
            Equipable eq = Equipable.get(st);
            if (eq != null && eq.getEquipmentSlot().isArmor()) {
                return eq.getEquipmentSlot();
            }
            EquipmentSlot[] armorSlots = {EquipmentSlot.HEAD, EquipmentSlot.CHEST, EquipmentSlot.LEGS, EquipmentSlot.FEET};
            for (EquipmentSlot s : armorSlots) {
                boolean[] hasMod = {false};
                st.forEachModifier(s, (attr, mod) -> hasMod[0] = true);
                if (hasMod[0]) return s;
            }
            return null;
        }

        private static double computeAttributeValue(ItemStack st, EquipmentSlot slot, Holder<Attribute> targetAttr, double base) {
            double[] addVal = {base};
            double[] mulBase = {0.0};
            double[] mulTotal = {1.0};
            st.forEachModifier(slot, (attr, mod) -> {
                if (attr.equals(targetAttr) || attr.value() == targetAttr.value()) {
                    switch (mod.operation()) {
                        case ADD_VALUE -> addVal[0] += mod.amount();
                        case ADD_MULTIPLIED_BASE -> mulBase[0] += mod.amount();
                        case ADD_MULTIPLIED_TOTAL -> mulTotal[0] *= (1.0 + mod.amount());
                    }
                }
            });
            return addVal[0] * (1.0 + mulBase[0]) * mulTotal[0];
        }
    }

    public static final class ContainerSlotLayoutView {
        public final int slot;
        public final boolean isPlayerInventory;
        public final boolean empty;
        public final String itemId;
        public final int count;
        public final int maxStackSize;
        public final boolean active;
        public final boolean fake;
        public final int x;
        public final int y;
        public final int containerSlot;
        public final String slotClass;
        public final boolean mayPickup;
        public final boolean mayPlace;

        ContainerSlotLayoutView(
                int slot, boolean isPlayerInventory, boolean empty, String itemId, int count, int maxStackSize,
                boolean active, boolean fake, int x, int y, int containerSlot, String slotClass,
                boolean mayPickup, boolean mayPlace
        ) {
            this.slot = slot;
            this.isPlayerInventory = isPlayerInventory;
            this.empty = empty;
            this.itemId = itemId;
            this.count = count;
            this.maxStackSize = maxStackSize;
            this.active = active;
            this.fake = fake;
            this.x = x;
            this.y = y;
            this.containerSlot = containerSlot;
            this.slotClass = slotClass;
            this.mayPickup = mayPickup;
            this.mayPlace = mayPlace;
        }
    }

    public static final class LookHitView {
        public final boolean hit;
        public final String kind;
        public final int x, y, z;
        public final String face;
        public final String id;
        public final int entityId;
        public final double distance;

        LookHitView(boolean hit, String kind, int x, int y, int z, String face, String id, int entityId, double distance) {
            this.hit = hit;
            this.kind = kind;
            this.x = x;
            this.y = y;
            this.z = z;
            this.face = face;
            this.id = id;
            this.entityId = entityId;
            this.distance = distance;
        }
    }

    public static final class PeerView {
        public final String key;
        public final String name;
        public final String dimension;
        public final boolean sameDimension;
        public final boolean alive;
        public final boolean sleeping;
        public final double distance;
        public final double x, y, z;
        public final float health;
        public final float maxHealth;
        public final int food;
        public final String activeBehavior;
        public final String activeBranch;
        public final String activeGoal;
        public final String mainHandId;

        PeerView(
                String key, String name, String dimension, boolean sameDimension, boolean alive, boolean sleeping,
                double distance, double x, double y, double z, float health, float maxHealth, int food,
                String activeBehavior, String activeBranch, String activeGoal, String mainHandId
        ) {
            this.key = key;
            this.name = name;
            this.dimension = dimension;
            this.sameDimension = sameDimension;
            this.alive = alive;
            this.sleeping = sleeping;
            this.distance = distance;
            this.x = x;
            this.y = y;
            this.z = z;
            this.health = health;
            this.maxHealth = maxHealth;
            this.food = food;
            this.activeBehavior = activeBehavior;
            this.activeBranch = activeBranch;
            this.activeGoal = activeGoal;
            this.mainHandId = mainHandId;
        }
    }

    public static final class RepeatedActivityView {
        public final String text;
        public final int count;
        public final long ageMs;

        RepeatedActivityView(String text, int count, long ageMs) {
            this.text = text;
            this.count = count;
            this.ageMs = ageMs;
        }
    }

    public final class SelfApi {
        public double getX() { return tickState.player != null ? tickState.player.getX() : 0.0; }
        public double getY() { return tickState.player != null ? tickState.player.getY() : 0.0; }
        public double getZ() { return tickState.player != null ? tickState.player.getZ() : 0.0; }
        public double getEyeY() { return tickState.player != null ? tickState.player.getEyeY() : 1.62; }
        public double getBbMinY() { return tickState.player != null ? tickState.player.getBoundingBox().minY : 0.0; }
        public double getVx() { return tickState.player != null ? tickState.player.getDeltaMovement().x : 0.0; }
        public double getVy() { return tickState.player != null ? tickState.player.getDeltaMovement().y : 0.0; }
        public double getVz() { return tickState.player != null ? tickState.player.getDeltaMovement().z : 0.0; }
        public float getYaw() { return tickState.player != null ? tickState.player.getYRot() : 0.0f; }
        public float getPitch() { return tickState.player != null ? tickState.player.getXRot() : 0.0f; }
        public float getHealth() { return tickState.player != null ? tickState.player.getHealth() : 20.0f; }
        public float getMaxHealth() { return tickState.player != null ? tickState.player.getMaxHealth() : 20.0f; }
        public int getFood() { return tickState.player != null ? tickState.player.getFoodData().getFoodLevel() : 20; }
        public float getSaturation() { return tickState.player != null ? tickState.player.getFoodData().getSaturationLevel() : 5.0f; }
        public boolean isInWater() { return tickState.player != null && tickState.player.isInWater(); }
        public boolean isUnderWater() { return tickState.player != null && tickState.player.isUnderWater(); }
        public boolean isInLava() { return tickState.player != null && tickState.player.isInLava(); }
        public boolean isOnFire() { return tickState.player != null && tickState.player.isOnFire(); }
        public int getRemainingFireTicks() { return tickState.player != null ? tickState.player.getRemainingFireTicks() : 0; }
        public int getAirSupply() { return tickState.player != null ? tickState.player.getAirSupply() : 300; }
        public int getMaxAirSupply() { return tickState.player != null ? tickState.player.getMaxAirSupply() : 300; }
        public int getTicksFrozen() { return tickState.player != null ? tickState.player.getTicksFrozen() : 0; }
        public boolean isFullyFrozen() { return tickState.player != null && tickState.player.isFullyFrozen(); }
        public float getFallDistance() { return tickState.player != null ? tickState.player.fallDistance : 0.0f; }
        public boolean isBlocking() { return tickState.player != null && tickState.player.isBlocking(); }
        public boolean isPassenger() { return tickState.player != null && tickState.player.isPassenger(); }
        public int getVehicleId() { return tickState.player != null && tickState.player.getVehicle() != null ? tickState.player.getVehicle().getId() : -1; }
        public String getVehicleType() {
            Entity v = tickState.player != null ? tickState.player.getVehicle() : null;
            return v != null ? BuiltInRegistries.ENTITY_TYPE.getKey(v.getType()).toString() : "";
        }
        public boolean isSwimming() { return tickState.player != null && tickState.player.isSwimming(); }
        public boolean isFallFlying() { return tickState.player != null && tickState.player.isFallFlying(); }
        public boolean isInPowderSnow() { return tickState.player != null && tickState.player.isInPowderSnow; }
        public int getXpLevel() { return tickState.player != null ? tickState.player.experienceLevel : 0; }
        public float getXpProgress() { return tickState.player != null ? tickState.player.experienceProgress : 0.0f; }
        public int getArmorValue() { return tickState.player != null ? tickState.player.getArmorValue() : 0; }
        public float getAbsorption() { return tickState.player != null ? tickState.player.getAbsorptionAmount() : 0.0f; }
        public StatusEffectView[] getActiveEffects() {
            if (tickState.player == null) return new StatusEffectView[0];
            var effs = tickState.player.getActiveEffects();
            if (effs.isEmpty()) return new StatusEffectView[0];
            List<StatusEffectView> out = new ArrayList<>(effs.size());
            for (MobEffectInstance mei : effs) {
                String effId = mei.getEffect().unwrapKey().map(k -> k.location().toString()).orElse("unknown");
                var cat = mei.getEffect().value().getCategory();
                out.add(new StatusEffectView(
                        effId, mei.getAmplifier(), mei.getDuration(),
                        cat == MobEffectCategory.BENEFICIAL, cat == MobEffectCategory.HARMFUL
                ));
            }
            return out.toArray(new StatusEffectView[0]);
        }
        public LastDamageView getLastDamage() {
            if (tickState.player instanceof CompanionServerPlayer sp) {
                CompanionServerPlayer.LastDamageRecord rec = sp.getLastDamage();
                if (rec == null) return null;
                long ageMs = Math.max(0L, System.currentTimeMillis() - rec.timestampMs());
                return new LastDamageView(
                        rec.damageType(), rec.msgId(), rec.amount(),
                        rec.attackerType(), rec.attackerId(), rec.attackerName(),
                        rec.attackerX(), rec.attackerY(), rec.attackerZ(), rec.attackerDistance(),
                        rec.blockAtFeet(), rec.blockBelow(), rec.inLava(), rec.onFire(), ageMs
                );
            }
            return null;
        }
        public LookHitView raycastLook(double maxDist) {
            return raycastFromEntity(tickState.player, tickState.level, maxDist, false);
        }
        public LookHitView raycastLook(double maxDist, boolean includeFluids) {
            return raycastFromEntity(tickState.player, tickState.level, maxDist, includeFluids);
        }
        public boolean isOnGround() { return tickState.player != null && tickState.player.onGround(); }
        public String getGameMode() { return WorldSnapshotService.resolveGameModeName(tickState.player); }
        public boolean isCreative() { return tickState.player != null && tickState.player.isCreative(); }
        public boolean mayFly() { return tickState.player != null && tickState.player.getAbilities().mayfly; }
        public boolean isFlying() { return tickState.player != null && tickState.player.getAbilities().flying; }
        public boolean isInvulnerable() {
            return tickState.player != null && (tickState.player.getAbilities().invulnerable || tickState.player.isInvulnerable());
        }
        public double getHeightAboveGround() {
            if (tickState.level == null || tickState.player == null) return 0.0;
            return WorldSnapshotService.computeHeightAboveGround(tickState.level, tickState.player, 64);
        }
        public double getBlockInteractionRange() {
            return tickState.player != null ? tickState.player.blockInteractionRange() : 4.5;
        }
        public double getEntityInteractionRange() {
            return tickState.player != null ? tickState.player.entityInteractionRange() : 3.0;
        }
        public boolean isSleeping() { return tickState.player != null && tickState.player.isSleeping(); }
        public int getTimeSinceRest() {
            return (tickState.player instanceof CompanionServerPlayer sp) ? sp.getTimeSinceRestTicks() : 0;
        }
        public boolean getHasRespawnBed() {
            return (tickState.player instanceof ServerPlayer sp) && sp.getRespawnPosition() != null;
        }
        public int getRespawnX() {
            if (tickState.player instanceof ServerPlayer sp && sp.getRespawnPosition() != null) {
                return sp.getRespawnPosition().getX();
            }
            return 0;
        }
        public int getRespawnY() {
            if (tickState.player instanceof ServerPlayer sp && sp.getRespawnPosition() != null) {
                return sp.getRespawnPosition().getY();
            }
            return 0;
        }
        public int getRespawnZ() {
            if (tickState.player instanceof ServerPlayer sp && sp.getRespawnPosition() != null) {
                return sp.getRespawnPosition().getZ();
            }
            return 0;
        }
        public int getHurtTime() { return tickState.player != null ? tickState.player.hurtTime : 0; }
        public boolean isGestureActive() {
            return tickState.player instanceof CompanionServerPlayer sp && sp.isGestureActive();
        }
        public boolean isListening() { return tickState.isListeningNow; }
        public boolean isUsingItem() { return tickState.player != null && tickState.player.isUsingItem(); }
        public int getItemUseTicks() { return tickState.player != null ? tickState.player.getTicksUsingItem() : 0; }
        public float getAttackCharge() { return tickState.player != null ? tickState.player.getAttackStrengthScale(0.5f) : 1.0f; }
        public float getMiningProgress() { return tickState.serverMiningProgress; }
        public int getSelectedSlot() { return tickState.player != null ? tickState.player.getInventory().selected : 0; }
        public String getMainHandId() { return tickState.player != null ? BridgeTickState.itemId(tickState.player.getMainHandItem()) : "minecraft:air"; }
        public String getOffHandId() { return tickState.player != null ? BridgeTickState.itemId(tickState.player.getOffhandItem()) : "minecraft:air"; }
        public String getDimension() { return tickState.level != null ? tickState.level.dimension().location().toString() : "minecraft:overworld"; }
        public String getBiome() {
            if (tickState.level == null || tickState.player == null) return "unknown";
            return tickState.level.getBiome(tickState.player.blockPosition())
                    .unwrapKey().map(k -> k.location().toString()).orElse("unknown");
        }
        public String getOpenContainerClass() {
            return (tickState.player != null && tickState.player.containerMenu != null)
                    ? tickState.player.containerMenu.getClass().getSimpleName() : "InventoryMenu";
        }
        public boolean isExternalContainerOpen() {
            return tickState.player != null
                    && tickState.player.containerMenu != null
                    && tickState.player.containerMenu != tickState.player.inventoryMenu
                    && !(tickState.player.containerMenu instanceof InventoryMenu);
        }
        public String getActiveBehavior() {
            JsBrainEngine jb = tickState.jsBrain();
            return jb != null ? jb.getActiveBehaviorName() : "";
        }
        public String getActiveBranch() {
            JsBrainEngine jb = tickState.jsBrain();
            return jb != null ? jb.getActiveBranchName() : "idle";
        }
        public boolean isPassiveBranch() {
            JsBrainEngine jb = tickState.jsBrain();
            return jb != null && jb.isPassiveBranchActive();
        }
        public double getLastActivityAgeSec() {
            EventBusQueue eb = tickState.eventBus();
            return eb != null ? (eb.getLastActivityAgeMs() / 1000.0) : 0.0;
        }
    }

    public final class FriendApi {
        public boolean isPresent() { return tickState.friendEntity != null; }
        public String getName() { return tickState.friendEntity != null ? tickState.friendEntity.getGameProfile().getName() : ""; }
        public boolean isSameDimension() {
            return tickState.friendEntity != null && tickState.level != null && tickState.friendEntity.level() == tickState.level;
        }
        public boolean isVisible() {
            if (!tickState.friendVisCachedThisTick) {
                tickState.friendVisibleThisTick = WorldSnapshotService.isFriendVisible(
                        tickState.level, tickState.player, tickState.friendEntity);
                tickState.friendVisCachedThisTick = true;
            }
            return tickState.friendVisibleThisTick;
        }
        public boolean isAlive() {
            return isSameDimension() && tickState.friendEntity != null && tickState.friendEntity.isAlive();
        }
        public double getX() { return isVisible() ? tickState.friendEntity.getX() : (tickState.player != null ? tickState.player.getX() : 0.0); }
        public double getY() { return isVisible() ? tickState.friendEntity.getY() : (tickState.player != null ? tickState.player.getY() : 0.0); }
        public double getZ() { return isVisible() ? tickState.friendEntity.getZ() : (tickState.player != null ? tickState.player.getZ() : 0.0); }
        private Vec3 visibleFriendVelocity() {
            if (!isVisible() || tickState.friendEntity == null) {
                return Vec3.ZERO;
            }
            Player f = tickState.friendEntity;
            if (f instanceof ServerPlayer sp) {
                Vec3 km = sp.getKnownMovement();
                if (km != null && km.lengthSqr() > 1e-9) {
                    return km;
                }
                return new Vec3(sp.getX() - sp.xo, sp.getY() - sp.yo, sp.getZ() - sp.zo);
            }
            Vec3 dm = f.getDeltaMovement();
            if (dm != null && dm.lengthSqr() > 1e-9) {
                return dm;
            }
            return new Vec3(f.getX() - f.xo, f.getY() - f.yo, f.getZ() - f.zo);
        }
        public double getVx() { return visibleFriendVelocity().x; }
        public double getVy() { return visibleFriendVelocity().y; }
        public double getVz() { return visibleFriendVelocity().z; }
        public float getYaw() { return isVisible() ? tickState.friendEntity.getYRot() : 0.0f; }
        public float getPitch() { return isVisible() ? tickState.friendEntity.getXRot() : 0.0f; }
        public double getDistance() {
            if (!isSameDimension() || tickState.player == null
                    || tickState.friendEntity.isSpectator()
                    || tickState.friendEntity.isInvisibleTo(tickState.player)) {
                return -1.0;
            }
            return tickState.player.distanceTo(tickState.friendEntity);
        }
        public float getHealth() { return isVisible() ? tickState.friendEntity.getHealth() : 20.0f; }
        public boolean isCrouching() { return isVisible() && tickState.friendEntity.isCrouching(); }
        public boolean isSprinting() { return isVisible() && tickState.friendEntity.isSprinting(); }
        public boolean isUnderAttack() { return isVisible() && tickState.friendEntity.hurtTime > 0; }
        public boolean isFlying() { return isVisible() && WorldSnapshotService.isFriendHoverOrCreativeFlying(tickState.level, tickState.friendEntity); }
        public boolean isFallFlying() { return isVisible() && tickState.friendEntity.isFallFlying(); }
        public boolean isOnGround() { return !isVisible() || tickState.friendEntity.onGround(); }
        public boolean isOnClimbable() { return isVisible() && tickState.friendEntity.onClimbable(); }
        public double getHeightAboveGround() {
            if (!isVisible()) return 0.0;
            if (!tickState.friendHeightCachedThisTick) {
                tickState.friendHeightThisTick = WorldSnapshotService.computeHeightAboveGround(
                        tickState.level, tickState.friendEntity, 16);
                tickState.friendHeightCachedThisTick = true;
            }
            return tickState.friendHeightThisTick;
        }
        public boolean isInWater() { return isVisible() && tickState.friendEntity.isInWater(); }
        public boolean isUnderWater() { return isVisible() && tickState.friendEntity.isUnderWater(); }
        public boolean isSleeping() { return isVisible() && tickState.friendEntity.isSleeping(); }
        public boolean isPassenger() { return isVisible() && tickState.friendEntity.isPassenger(); }
        public String getVehicleType() {
            if (!isVisible() || !tickState.friendEntity.isPassenger()) return "";
            Entity v = tickState.friendEntity.getVehicle();
            return v != null ? BuiltInRegistries.ENTITY_TYPE.getKey(v.getType()).toString() : "";
        }
        public int getArmorValue() { return isVisible() ? tickState.friendEntity.getArmorValue() : 0; }
        public String getMainHandId() {
            return isVisible() ? BridgeTickState.itemId(tickState.friendEntity.getMainHandItem()) : "minecraft:air";
        }
        public String getOffHandId() {
            return isVisible() ? BridgeTickState.itemId(tickState.friendEntity.getOffhandItem()) : "minecraft:air";
        }
        public LookHitView raycastLook(double maxDist) {
            return raycastLook(maxDist, false);
        }
        public LookHitView raycastLook(double maxDist, boolean includeFluids) {
            if (!isVisible()) {
                return new LookHitView(false, "miss", 0, 0, 0, "none", "minecraft:air", -1, maxDist);
            }
            return raycastFromEntity(tickState.friendEntity, tickState.level, maxDist, includeFluids);
        }
        public FriendActionTracker.FriendTelemetryView getRecentTelemetry() {
            if (tickState.runtime == null || !isSameDimension() || tickState.player == null) return null;
            if (!isVisible()) return null;
            FriendActionTracker tracker = tickState.runtime.getFriendActionTrackerFor(tickState.friendEntity);
            return tracker != null ? tracker.getSnapshot() : null;
        }
    }

    public final class NavComputeApi {
        private volatile Set<String> extraHazardPatterns = Set.of();

        public void setExtraHazards(String[] patterns) {
            if (patterns == null || patterns.length == 0) {
                this.extraHazardPatterns = Set.of();
                return;
            }
            LinkedHashSet<String> clean = new LinkedHashSet<>();
            for (String p : patterns) {
                if (p == null) continue;
                String s = p.trim().toLowerCase(Locale.ROOT);
                if (!s.isEmpty()) {
                    clean.add(s);
                    if (clean.size() >= 64) break;
                }
            }
            this.extraHazardPatterns = clean.isEmpty() ? Set.of() : Set.copyOf(clean);
        }

        public String[] getExtraHazards() {
            return extraHazardPatterns.toArray(new String[0]);
        }

        private VoxelPathfinder.PathOptions defaultNavOpts() {
            return new VoxelPathfinder.PathOptions(true, true, true, 3, true, true, extraHazardPatterns);
        }

        private long computeRemainingPathDeadlineNs() {
            long localNs = tickState.readOnlyView ? 15_000_000L : 8_000_000L;
            long effNs = Math.min(localNs, JsSandboxRuntime.getRemainingBudgetNs());
            return System.nanoTime() + Math.max(0L, effNs);
        }

        public WaypointView[] computePath(double gx, double gy, double gz, int maxNodes, double acceptDist) {
            if (tickState.level == null || tickState.player == null) {
                return new WaypointView[0];
            }
            int limit = tickState.readOnlyView ? 8 : 4;
            if (++tickState.pathCallsThisTick > limit) {
                return new WaypointView[0];
            }
            int nodes = Math.max(100, Math.min(tickState.readOnlyView ? 1500 : 4000, maxNodes));
            double acc = Math.max(0.5, acceptDist);
            long deadlineNs = computeRemainingPathDeadlineNs();
            VoxelPathfinder.PathResult res = VoxelPathfinder.findPathEx(
                    tickState.level, tickState.player.blockPosition(), BlockPos.containing(gx, gy, gz),
                    nodes, acc, defaultNavOpts(), true, deadlineNs);
            if (res.timedOut() && tickState.readOnlyView && JsSandboxRuntime.isCurrentDeadlineExceeded()) {
                JsSandboxRuntime.throwIfDeadlineExceeded();
            }
            List<BlockPos> path = res.waypoints();
            WaypointView[] out = new WaypointView[path.size()];
            for (int i = 0; i < path.size(); i++) {
                out[i] = new WaypointView(path.get(i));
            }
            return out;
        }

        public PathResultView computePathEx(
                double gx, double gy, double gz, int maxNodes, double acceptDist,
                boolean allowWater, boolean allowDoors, boolean avoidHazards, int maxDrop, boolean allowPartial
        ) {
            if (tickState.level == null || tickState.player == null) {
                return new PathResultView(false, false, false, Double.POSITIVE_INFINITY, new WaypointView[0]);
            }
            int limit = tickState.readOnlyView ? 8 : 4;
            if (++tickState.pathCallsThisTick > limit) {
                return new PathResultView(false, false, false, -1.0, new WaypointView[0]);
            }
            int nodes = Math.max(100, Math.min(tickState.readOnlyView ? 1500 : 4000, maxNodes));
            double acc = Math.max(0.5, acceptDist);
            var opts = new VoxelPathfinder.PathOptions(
                    allowWater, allowDoors, avoidHazards, maxDrop, true, allowPartial, extraHazardPatterns);
            long deadlineNs = computeRemainingPathDeadlineNs();
            VoxelPathfinder.PathResult res = VoxelPathfinder.findPathEx(
                    tickState.level, tickState.player.blockPosition(), BlockPos.containing(gx, gy, gz),
                    nodes, acc, opts, true, deadlineNs);
            if (res.timedOut() && tickState.readOnlyView && JsSandboxRuntime.isCurrentDeadlineExceeded()) {
                JsSandboxRuntime.throwIfDeadlineExceeded();
            }
            WaypointView[] out = new WaypointView[res.waypoints().size()];
            for (int i = 0; i < res.waypoints().size(); i++) {
                out[i] = new WaypointView(res.waypoints().get(i));
            }
            return new PathResultView(res.complete(), res.partial(), res.timedOut(), res.finalDistToGoal(), out);
        }

        public boolean canStandAt(int x, int y, int z) {
            return VoxelPathfinder.canStandAt(tickState.level, new BlockPos(x, y, z), defaultNavOpts());
        }

        public boolean isPassable(int x, int y, int z) {
            return VoxelPathfinder.isPassable(tickState.level, new BlockPos(x, y, z), defaultNavOpts());
        }

        public boolean isSolidSupport(int x, int y, int z) {
            return VoxelPathfinder.isSolidSupport(tickState.level, new BlockPos(x, y, z));
        }

        public boolean isHazard(int x, int y, int z) {
            return VoxelPathfinder.isHazardBlock(tickState.level, new BlockPos(x, y, z), extraHazardPatterns);
        }
    }

    private static LookHitView raycastFromEntity(Entity observer, Level lvl, double maxDist, boolean includeFluids) {
        if (observer == null || lvl == null) {
            return new LookHitView(false, "none", 0, 0, 0, "up", "", -1, 0.0);
        }
        double dist = Math.max(1.0, Math.min(48.0, maxDist));
        Vec3 eye = observer.getEyePosition();
        Vec3 view = observer.getViewVector(1.0f);
        Vec3 end = eye.add(view.scale(dist));

        ClipContext.Fluid fluidMode = includeFluids ? ClipContext.Fluid.ANY : ClipContext.Fluid.NONE;
        BlockHitResult bHit = lvl.clip(new ClipContext(eye, end, ClipContext.Block.OUTLINE, fluidMode, observer));
        if (!includeFluids) {
            BlockHitResult lavaHit = lvl.clip(new ClipContext(eye, end, ClipContext.Block.OUTLINE, ClipContext.Fluid.ANY, observer));
            if (lavaHit.getType() == HitResult.Type.BLOCK
                    && lvl.getFluidState(lavaHit.getBlockPos()).is(net.minecraft.tags.FluidTags.LAVA)
                    && (bHit.getType() != HitResult.Type.BLOCK
                    || lavaHit.getLocation().distanceToSqr(eye) < bHit.getLocation().distanceToSqr(eye))) {
                bHit = lavaHit;
            }
        }
        double maxEntSq = dist * dist;
        if (bHit.getType() != HitResult.Type.MISS) {
            maxEntSq = bHit.getLocation().distanceToSqr(eye);
        }
        AABB searchBox = observer.getBoundingBox().expandTowards(view.scale(dist)).inflate(1.0);
        EntityHitResult eHit = ProjectileUtil.getEntityHitResult(
                observer, eye, end, searchBox,
                e -> e != observer && !e.isSpectator() && e.isPickable()
                        && (observer instanceof Player obsPlayer ? !e.isInvisibleTo(obsPlayer) : !e.isInvisible()),
                maxEntSq);
        if (eHit != null) {
            Entity tgt = eHit.getEntity();
            BlockPos bp = tgt.blockPosition();
            return new LookHitView(
                    true, "entity", bp.getX(), bp.getY(), bp.getZ(), "up",
                    BuiltInRegistries.ENTITY_TYPE.getKey(tgt.getType()).toString(),
                    tgt.getId(), Math.sqrt(eHit.getLocation().distanceToSqr(eye))
            );
        }
        if (bHit.getType() == HitResult.Type.BLOCK) {
            BlockPos bp = bHit.getBlockPos();
            return new LookHitView(
                    true, "block", bp.getX(), bp.getY(), bp.getZ(),
                    bHit.getDirection().getName(),
                    BridgeTickState.blockId(lvl.getBlockState(bp).getBlock()),
                    -1, Math.sqrt(bHit.getLocation().distanceToSqr(eye))
            );
        }
        return new LookHitView(false, "miss", 0, 0, 0, "up", "", -1, dist);
    }
}
