package dev.minefriend.server;

import com.mojang.authlib.GameProfile;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.protocol.game.ClientboundAnimatePacket;
import net.minecraft.network.protocol.game.ClientboundRotateHeadPacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ClientInformation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.stats.Stats;
import net.minecraft.util.Mth;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.PlayerRideableJumping;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.vehicle.Boat;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.portal.DimensionTransition;
import net.minecraft.world.phys.Vec3;

import java.util.function.BiConsumer;

/**
 * Full-physics server-side player entity representing the AI companion inside Singleplayer
 * (IntegratedServer) or DedicatedServer without touching the human player's controls.
 */
public final class CompanionServerPlayer extends ServerPlayer {

    public record LastDamageRecord(
            String damageType,
            String msgId,
            float amount,
            String attackerType,
            int attackerId,
            String attackerName,
            double attackerX,
            double attackerY,
            double attackerZ,
            double attackerDistance,
            String blockAtFeet,
            String blockBelow,
            boolean inLava,
            boolean onFire,
            long timestampMs
    ) {}

    private float forwardInput = 0.0f;
    private float leftInput = 0.0f;
    private boolean jumpInput = false;
    private boolean sneakInput = false;
    private boolean sprintInput = false;
    private boolean prevJumpInput = false;

    private boolean hasLookTarget = false;
    private float targetYaw = 0.0f;
    private float targetPitch = 0.0f;
    private float maxDegPerTick = 30.0f;

    private String activeGesture = null;
    private int gestureTick = 0;
    private float gestureBaseYaw = 0.0f;
    private float gestureBasePitch = 0.0f;

    public interface ItemPickupListener {
        void onItemPickedUp(CompanionServerPlayer bot, ItemEntity itemEntity, int amount);
    }

    private volatile LastDamageRecord lastDamage = null;
    private BiConsumer<CompanionServerPlayer, DamageSource> deathCallback;
    private BiConsumer<CompanionServerPlayer, LastDamageRecord> damageCallback;
    private ItemPickupListener itemPickupListener;

    public CompanionServerPlayer(MinecraftServer server, ServerLevel level, GameProfile profile) {
        super(server, level, profile, ClientInformation.createDefault());
    }

    public void setDeathCallback(BiConsumer<CompanionServerPlayer, DamageSource> deathCallback) {
        this.deathCallback = deathCallback;
    }

    public void setDamageCallback(BiConsumer<CompanionServerPlayer, LastDamageRecord> damageCallback) {
        this.damageCallback = damageCallback;
    }

    public void setItemPickupListener(ItemPickupListener itemPickupListener) {
        this.itemPickupListener = itemPickupListener;
    }

    public boolean isGestureActive() {
        return this.activeGesture != null;
    }

    @Override
    public void take(Entity entity, int amount) {
        if (!this.level().isClientSide && entity instanceof ItemEntity ie && itemPickupListener != null) {
            try {
                itemPickupListener.onItemPickedUp(this, ie, amount);
            } catch (Throwable ignored) {
            }
        }
        super.take(entity, amount);
    }

    public LastDamageRecord getLastDamage() {
        return lastDamage;
    }

    public void dismountVehicle() {
        this.stopRiding();
    }

    public boolean tryStartElytra() {
        return this.tryToStartFallFlying();
    }

    public void stopElytra() {
        this.stopFallFlying();
    }

    public boolean setCreativeFlying(boolean flying) {
        if (this.isDeadOrDying() || this.isPassenger()) {
            return false;
        }
        if (flying && !this.getAbilities().mayfly) {
            return false;
        }
        if (flying) {
            this.stopFallFlying();
            this.resetFallDistance();
        }
        this.getAbilities().flying = flying;
        this.onUpdateAbilities();
        return true;
    }

    @Override
    public boolean setGameMode(GameType gameMode) {
        boolean wasCreative = this.isCreative();
        boolean wasFlying = this.getAbilities().flying;
        boolean changed = super.setGameMode(gameMode);
        if (changed) {
            if (!this.getAbilities().mayfly && this.getAbilities().flying && !this.isSpectator()) {
                this.getAbilities().flying = false;
                this.onUpdateAbilities();
            }
            if ((wasCreative || wasFlying) && !this.getAbilities().flying) {
                this.resetFallDistance();
            }
        }
        return changed;
    }

    public void swapHands() {
        int sel = this.getInventory().selected;
        ItemStack main = this.getInventory().getItem(sel);
        ItemStack off = this.getInventory().offhand.get(0);
        this.getInventory().setItem(sel, off);
        this.getInventory().offhand.set(0, main);
        this.getInventory().setChanged();
        this.inventoryMenu.broadcastChanges();
    }

    @Override
    protected boolean wantsToStopRiding() {
        return this.sneakInput;
    }

    @Override
    public boolean hurt(DamageSource source, float amount) {
        float preHp = this.getHealth();
        boolean ok = super.hurt(source, amount);
        if (ok && !this.level().isClientSide) {
            float actualLost = Math.max(0.0f, preHp - this.getHealth());
            float effAmount = actualLost > 0.0f ? actualLost : amount;
            String dmgType = source.typeHolder().unwrapKey()
                    .map(k -> k.location().toString())
                    .orElse(source.getMsgId());
            String msgId = source.getMsgId() != null ? source.getMsgId() : dmgType;
            Entity attacker = source.getEntity() != null ? source.getEntity() : source.getDirectEntity();
            String attackerType = "";
            int attackerId = -1;
            String attackerName = "";
            double ax = 0.0, ay = 0.0, az = 0.0, aDist = 0.0;
            if (attacker != null && attacker != this) {
                attackerType = BuiltInRegistries.ENTITY_TYPE.getKey(attacker.getType()).toString();
                attackerId = attacker.getId();
                attackerName = attacker.getName().getString();
                ax = attacker.getX();
                ay = attacker.getY();
                az = attacker.getZ();
                aDist = this.distanceTo(attacker);
            }
            net.minecraft.core.BlockPos feetPos = this.blockPosition();
            String blockAtFeet = this.level().isLoaded(feetPos)
                    ? BuiltInRegistries.BLOCK.getKey(this.level().getBlockState(feetPos).getBlock()).toString()
                    : "unloaded";
            net.minecraft.core.BlockPos supportPos = this.getOnPos();
            if (supportPos.equals(feetPos) || !this.level().isLoaded(supportPos) || this.level().getBlockState(supportPos).isAir()) {
                supportPos = feetPos.below();
            }
            String blockBelow = this.level().isLoaded(supportPos)
                    ? BuiltInRegistries.BLOCK.getKey(this.level().getBlockState(supportPos).getBlock()).toString()
                    : "unloaded";
            LastDamageRecord rec = new LastDamageRecord(
                    dmgType,
                    msgId,
                    effAmount,
                    attackerType,
                    attackerId,
                    attackerName,
                    ax, ay, az,
                    aDist,
                    blockAtFeet,
                    blockBelow,
                    this.isInLava(),
                    this.isOnFire(),
                    System.currentTimeMillis()
            );
            this.lastDamage = rec;
            if (damageCallback != null && !this.isDeadOrDying()) {
                damageCallback.accept(this, rec);
            }
        }
        return ok;
    }

    @Override
    public boolean isControlledByLocalInstance() {
        return true;
    }

    private static float finiteOrZero(float v) {
        return Float.isFinite(v) ? v : 0.0f;
    }

    public void setMovementControls(float forward, float left, boolean jump, boolean sneak, boolean sprint) {
        this.forwardInput = Mth.clamp(finiteOrZero(forward), -1.0f, 1.0f);
        this.leftInput = Mth.clamp(finiteOrZero(left), -1.0f, 1.0f);
        this.jumpInput = jump;
        this.sneakInput = sneak;
        this.sprintInput = sprint;
    }

    public void clearMovementControls() {
        this.forwardInput = 0.0f;
        this.leftInput = 0.0f;
        this.jumpInput = false;
        this.sneakInput = false;
        this.sprintInput = false;
    }

    public void setLookTargetAngles(float yaw, float pitch, float degPerTick) {
        this.hasLookTarget = true;
        this.targetYaw = finiteOrZero(yaw);
        this.targetPitch = Mth.clamp(finiteOrZero(pitch), -90.0f, 90.0f);
        this.maxDegPerTick = Math.max(2.0f, finiteOrZero(degPerTick));
    }

    public void lookAtPoint(Vec3 point, float degPerTick) {
        Vec3 eye = this.getEyePosition();
        double dx = point.x - eye.x;
        double dy = point.y - eye.y;
        double dz = point.z - eye.z;
        double horiz = Math.sqrt(dx * dx + dz * dz);
        float yaw = (float) (Mth.atan2(dz, dx) * (180.0 / Math.PI)) - 90.0f;
        float pitch = (float) (-(Mth.atan2(dy, horiz) * (180.0 / Math.PI)));
        setLookTargetAngles(yaw, pitch, degPerTick);
    }

    public void startGesture(String gesture, ServerPlayer friendOrNull) {
        if (gesture == null || gesture.isBlank() || "none".equalsIgnoreCase(gesture)) return;
        this.activeGesture = gesture.trim().toLowerCase();
        this.gestureTick = 0;
        if (friendOrNull != null) {
            lookAtPoint(friendOrNull.getEyePosition(), 50.0f);
        }
        this.gestureBaseYaw = this.getYRot();
        this.gestureBasePitch = this.getXRot();
    }

    public void tickGesture(ServerPlayer friendOrNull) {
        if (activeGesture == null || this.isDeadOrDying()) return;
        gestureTick++;
        switch (activeGesture) {
            case "look_at_friend" -> {
                if (friendOrNull != null) lookAtPoint(friendOrNull.getEyePosition(), 32.0f);
                if (gestureTick >= 14) activeGesture = null;
            }
            case "nod" -> {
                float off = (float) (Math.sin(gestureTick * 0.65) * 22.0);
                setLookTargetAngles(this.getYRot(), gestureBasePitch + off, 36.0f);
                if (gestureTick >= 20) {
                    setLookTargetAngles(this.getYRot(), gestureBasePitch, 25.0f);
                    activeGesture = null;
                }
            }
            case "shake_head" -> {
                float off = (float) (Math.sin(gestureTick * 0.65) * 26.0);
                setLookTargetAngles(gestureBaseYaw + off, gestureBasePitch, 38.0f);
                if (gestureTick >= 20) {
                    setLookTargetAngles(gestureBaseYaw, gestureBasePitch, 25.0f);
                    activeGesture = null;
                }
            }
            case "happy_sneak" -> {
                if (Math.abs(this.forwardInput) > 0.05f || Math.abs(this.leftInput) > 0.05f || this.isUsingItem()) {
                    activeGesture = null;
                    break;
                }
                if (friendOrNull != null) lookAtPoint(friendOrNull.getEyePosition(), 32.0f);
                boolean crouch = (gestureTick % 6) < 3;
                setMovementControls(0.0f, 0.0f, false, crouch, false);
                if (gestureTick >= 24) {
                    clearMovementControls();
                    activeGesture = null;
                }
            }
            case "wave" -> {
                if (!this.isUsingItem() && friendOrNull != null
                        && Math.abs(this.forwardInput) <= 0.05f && Math.abs(this.leftInput) <= 0.05f) {
                    lookAtPoint(friendOrNull.getEyePosition(), 35.0f);
                }
                if (gestureTick == 2 || gestureTick == 10) {
                    swingBroadcast(InteractionHand.MAIN_HAND);
                }
                if (gestureTick >= 16) activeGesture = null;
            }
            case "jump_joy" -> {
                if (Math.abs(this.forwardInput) > 0.05f || Math.abs(this.leftInput) > 0.05f || this.isUsingItem()) {
                    activeGesture = null;
                    break;
                }
                if (friendOrNull != null) lookAtPoint(friendOrNull.getEyePosition(), 35.0f);
                boolean jmp = (gestureTick == 1 || gestureTick == 12);
                setMovementControls(0.0f, 0.0f, jmp, false, false);
                if (gestureTick == 3) swingBroadcast(InteractionHand.MAIN_HAND);
                if (gestureTick >= 18) {
                    clearMovementControls();
                    activeGesture = null;
                }
            }
            case "toss_selected" -> {
                if (friendOrNull != null && gestureTick < 6) {
                    lookAtPoint(friendOrNull.getEyePosition().add(0.0, 0.25, 0.0), 45.0f);
                }
                if (gestureTick == 6) {
                    this.drop(false);
                    swingBroadcast(InteractionHand.MAIN_HAND);
                }
                if (gestureTick >= 10) activeGesture = null;
            }
            default -> activeGesture = null;
        }
    }

    public void swingBroadcast(InteractionHand hand) {
        super.swing(hand, true);
        int animId = (hand == InteractionHand.MAIN_HAND) ? 0 : 3;
        this.serverLevel().getChunkSource().broadcastAndSend(this, new ClientboundAnimatePacket(this, animId));
    }

    @Override
    protected void serverAiStep() {
        super.serverAiStep();
        if (this.isDeadOrDying()) {
            this.zza = 0.0f;
            this.xxa = 0.0f;
            this.setJumping(false);
            return;
        }

        boolean usingItem = this.isUsingItem();
        if (this.getAbilities().flying && !this.getAbilities().mayfly && !this.isSpectator()) {
            this.getAbilities().flying = false;
            this.onUpdateAbilities();
            this.resetFallDistance();
        }
        boolean creativeFlying = this.getAbilities().flying && !this.isPassenger();
        if (creativeFlying && this.onGround() && sneakInput && !jumpInput) {
            this.getAbilities().flying = false;
            this.onUpdateAbilities();
            creativeFlying = false;
        }

        if (creativeFlying) {
            float mult = usingItem ? 0.2f : 1.0f;
            boolean canSprint = sprintInput && forwardInput > 0.1f && !sneakInput && !usingItem;
            this.setShiftKeyDown(sneakInput);
            this.setSprinting(canSprint);
            this.setJumping(false);

            int vert = (jumpInput ? 1 : 0) - (sneakInput ? 1 : 0);
            if (vert != 0) {
                double vyAdd = vert * (double) this.getAbilities().getFlyingSpeed() * 3.0;
                this.setDeltaMovement(this.getDeltaMovement().add(0.0, vyAdd, 0.0));
            }
            this.resetFallDistance();

            float baseSpeed = (float) this.getAttributeValue(Attributes.MOVEMENT_SPEED);
            this.setSpeed(baseSpeed);
            this.zza = forwardInput * mult;
            this.xxa = leftInput * mult;
            return;
        }

        float mult = sneakInput ? 0.3f : 1.0f;
        if (usingItem) {
            mult *= 0.2f;
        }
        boolean canSprint = sprintInput && forwardInput > 0.1f && !sneakInput && !usingItem
                && (this.getFoodData().getFoodLevel() > 6 || this.getAbilities().mayfly);
        this.setShiftKeyDown(sneakInput);
        this.setSprinting(canSprint);
        this.setJumping(jumpInput);

        // Set movement speed BEFORE LivingEntity.aiStep() calls travel(xxa, yya, zza)!
        float baseSpeed = (float) this.getAttributeValue(Attributes.MOVEMENT_SPEED);
        this.setSpeed(baseSpeed);
        this.zza = forwardInput * mult;
        this.xxa = leftInput * mult;
    }

    private void tickLookRotation() {
        if (!this.isDeadOrDying() && hasLookTarget) {
            float curYaw = this.getYRot();
            float curPitch = this.getXRot();
            float dYaw = Mth.wrapDegrees(targetYaw - curYaw);
            float dPitch = targetPitch - curPitch;
            float sYaw = Mth.clamp(dYaw, -maxDegPerTick, maxDegPerTick);
            float sPitch = Mth.clamp(dPitch, -maxDegPerTick, maxDegPerTick);

            this.setYRot(curYaw + sYaw);
            this.setXRot(Mth.clamp(curPitch + sPitch, -90.0f, 90.0f));
            this.yHeadRot = this.getYRot();
            this.yBodyRot = this.getYRot();

            byte headByte = (byte) Mth.floor(this.getYHeadRot() * 256.0F / 360.0F);
            this.serverLevel().getChunkSource().broadcast(this, new ClientboundRotateHeadPacket(this, headByte));

            if (Math.abs(dYaw) < 0.5f && Math.abs(dPitch) < 0.5f) {
                hasLookTarget = false;
            }
        }
    }

    @Override
    public Entity changeDimension(DimensionTransition transition) {
        Entity moved = super.changeDimension(transition);
        if (moved instanceof CompanionServerPlayer sp) {
            sp.hasChangedDimension();
        }
        return moved;
    }

    public int getTimeSinceRestTicks() {
        return this.getStats().getValue(Stats.CUSTOM.get(Stats.TIME_SINCE_REST));
    }

    @Override
    public void tick() {
        if (this.isChangingDimension()) {
            this.hasChangedDimension();
        }
        tickLookRotation();

        double preX = this.getX();
        double preY = this.getY();
        double preZ = this.getZ();

        super.tick();
        this.xo = this.getX();
        this.yo = this.getY();
        this.zo = this.getZ();
        this.doTick();
        if (this.getAbilities().flying) {
            this.resetFallDistance();
        } else if (!this.isPassenger() && !this.isDeadOrDying()) {
            this.doCheckFallDamage(this.getX() - preX, this.getY() - preY, this.getZ() - preZ, this.onGround());
        }
        this.serverLevel().getChunkSource().move(this);
    }

    @Override
    public void rideTick() {
        if (this.isChangingDimension()) {
            this.hasChangedDimension();
        }
        tickLookRotation();
        if (this.isPassenger() && !this.isDeadOrDying()) {
            Entity vehicle = this.getVehicle();
            if (this.sneakInput) {
                this.stopRiding();
            } else if (vehicle instanceof Boat boat) {
                boat.setInput(this.leftInput > 0.1f, this.leftInput < -0.1f, this.forwardInput > 0.1f, this.forwardInput < -0.1f);
            } else if (vehicle != null) {
                this.xxa = this.leftInput;
                this.zza = this.forwardInput;
                this.setJumping(this.jumpInput);
                if (vehicle instanceof PlayerRideableJumping prj) {
                    if (this.jumpInput && !this.prevJumpInput && prj.canJump()) {
                        prj.onPlayerJump(100);
                        prj.handleStartJump(100);
                    } else if (!this.jumpInput && this.prevJumpInput) {
                        prj.handleStopJump();
                    }
                }
            }
            this.prevJumpInput = this.jumpInput;
        } else {
            this.prevJumpInput = false;
        }
        super.rideTick();
        this.doTick();
        this.serverLevel().getChunkSource().move(this);
    }

    @Override
    public void die(DamageSource cause) {
        clearMovementControls();
        super.die(cause);
        if (deathCallback != null) {
            deathCallback.accept(this, cause);
        }
    }
}
