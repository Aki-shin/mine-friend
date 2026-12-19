package dev.minefriend.driver;

import net.minecraft.client.player.Input;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.util.Mth;
import net.minecraft.world.phys.Vec3;

public final class VirtualInputState {
    private boolean overrideMovement = false;
    private float forwardImpulse = 0.0f;
    private float leftImpulse = 0.0f;
    private boolean jumping = false;
    private boolean sneaking = false;
    private boolean sprinting = false;

    private boolean hasLookTarget = false;
    private float targetYaw = 0.0f;
    private float targetPitch = 0.0f;
    private float maxDegPerTick = 28.0f;

    public synchronized void clearAll() {
        overrideMovement = false;
        forwardImpulse = 0.0f;
        leftImpulse = 0.0f;
        jumping = false;
        sneaking = false;
        sprinting = false;
        hasLookTarget = false;
    }

    public synchronized void setMovement(float forward, float left, boolean jump, boolean sneak, boolean sprint) {
        this.overrideMovement = true;
        this.forwardImpulse = Mth.clamp(forward, -1.0f, 1.0f);
        this.leftImpulse = Mth.clamp(left, -1.0f, 1.0f);
        this.jumping = jump;
        this.sneaking = sneak;
        this.sprinting = sprint;
    }

    public synchronized void releaseMovement() {
        this.overrideMovement = false;
        this.forwardImpulse = 0.0f;
        this.leftImpulse = 0.0f;
        this.jumping = false;
        this.sneaking = false;
        this.sprinting = false;
    }

    public synchronized void setLookAngles(float yaw, float pitch, float degPerTick) {
        this.hasLookTarget = true;
        this.targetYaw = yaw;
        this.targetPitch = Mth.clamp(pitch, -90.0f, 90.0f);
        this.maxDegPerTick = Math.max(2.0f, degPerTick);
    }

    public synchronized void lookAtPoint(LocalPlayer player, Vec3 targetPos, float degPerTick) {
        Vec3 eye = player.getEyePosition();
        double dx = targetPos.x - eye.x;
        double dy = targetPos.y - eye.y;
        double dz = targetPos.z - eye.z;
        double horiz = Math.sqrt(dx * dx + dz * dz);
        float yaw = (float) (Mth.atan2(dz, dx) * (180.0 / Math.PI)) - 90.0f;
        float pitch = (float) (-(Mth.atan2(dy, horiz) * (180.0 / Math.PI)));
        setLookAngles(yaw, pitch, degPerTick);
    }

    public synchronized void clearLookTarget() {
        this.hasLookTarget = false;
    }

    public synchronized void applyToInput(Input input, float sneakingSpeedMultiplier) {
        if (!overrideMovement) return;
        float fwd = this.forwardImpulse;
        float left = this.leftImpulse;
        if (this.sneaking) {
            fwd *= sneakingSpeedMultiplier;
            left *= sneakingSpeedMultiplier;
        }
        input.forwardImpulse = fwd;
        input.leftImpulse = left;
        input.up = fwd > 0.05f;
        input.down = fwd < -0.05f;
        input.left = left > 0.05f;
        input.right = left < -0.05f;
        input.jumping = this.jumping;
        input.shiftKeyDown = this.sneaking;
    }

    public synchronized void tickPlayerRotationAndSprint(LocalPlayer player) {
        if (overrideMovement && sprinting && forwardImpulse > 0.1f && !sneaking) {
            player.setSprinting(true);
        }
        if (hasLookTarget) {
            float currentYaw = player.getYRot();
            float currentPitch = player.getXRot();
            float deltaYaw = Mth.wrapDegrees(targetYaw - currentYaw);
            float deltaPitch = targetPitch - currentPitch;

            float stepYaw = Mth.clamp(deltaYaw, -maxDegPerTick, maxDegPerTick);
            float stepPitch = Mth.clamp(deltaPitch, -maxDegPerTick, maxDegPerTick);

            player.setYRot(currentYaw + stepYaw);
            player.setXRot(Mth.clamp(currentPitch + stepPitch, -90.0f, 90.0f));
            player.yHeadRot = player.getYRot();

            if (Math.abs(deltaYaw) < 0.5f && Math.abs(deltaPitch) < 0.5f) {
                hasLookTarget = false;
            }
        }
    }
}
