package dev.minefriend.driver;

import net.minecraft.client.player.LocalPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.player.Player;

public final class GestureController {
    private String activeGesture = null;
    private int tickIndex = 0;
    private float baseYaw = 0.0f;
    private float basePitch = 0.0f;

    public synchronized void startGesture(String gesture, LocalPlayer player, Player friendOrNull, VirtualInputState input) {
        if (gesture == null || gesture.isBlank() || "none".equalsIgnoreCase(gesture)) {
            return;
        }
        this.activeGesture = gesture.trim().toLowerCase();
        this.tickIndex = 0;

        if (friendOrNull != null && friendOrNull != player) {
            input.lookAtPoint(player, friendOrNull.getEyePosition(), 45.0f);
        }
        this.baseYaw = player.getYRot();
        this.basePitch = player.getXRot();
    }

    public synchronized void tick(LocalPlayer player, Player friendOrNull, VirtualInputState input) {
        if (activeGesture == null) return;
        tickIndex++;

        switch (activeGesture) {
            case "look_at_friend" -> {
                if (friendOrNull != null) {
                    input.lookAtPoint(player, friendOrNull.getEyePosition(), 30.0f);
                }
                if (tickIndex >= 12) {
                    finish(input, false);
                }
            }
            case "nod" -> {
                if (friendOrNull != null && tickIndex == 1) {
                    input.lookAtPoint(player, friendOrNull.getEyePosition(), 60.0f);
                    baseYaw = player.getYRot();
                    basePitch = player.getXRot();
                }
                float offset = (float) (Math.sin(tickIndex * 0.65) * 22.0);
                input.setLookAngles(player.getYRot(), basePitch + offset, 35.0f);
                if (tickIndex >= 20) {
                    input.setLookAngles(player.getYRot(), basePitch, 25.0f);
                    finish(input, false);
                }
            }
            case "shake_head" -> {
                float offset = (float) (Math.sin(tickIndex * 0.65) * 26.0);
                input.setLookAngles(baseYaw + offset, basePitch, 38.0f);
                if (tickIndex >= 20) {
                    input.setLookAngles(baseYaw, basePitch, 25.0f);
                    finish(input, false);
                }
            }
            case "happy_sneak" -> {
                if (friendOrNull != null) {
                    input.lookAtPoint(player, friendOrNull.getEyePosition(), 32.0f);
                }
                boolean crouch = (tickIndex % 6) < 3;
                input.setMovement(0.0f, 0.0f, false, crouch, false);
                if (tickIndex >= 24) {
                    finish(input, true);
                }
            }
            case "wave" -> {
                if (friendOrNull != null) {
                    input.lookAtPoint(player, friendOrNull.getEyePosition(), 35.0f);
                }
                if (tickIndex == 2 || tickIndex == 10) {
                    player.swing(InteractionHand.MAIN_HAND);
                }
                if (tickIndex >= 16) {
                    finish(input, false);
                }
            }
            case "jump_joy" -> {
                if (friendOrNull != null) {
                    input.lookAtPoint(player, friendOrNull.getEyePosition(), 35.0f);
                }
                boolean jump = (tickIndex == 1 || tickIndex == 12);
                input.setMovement(0.0f, 0.0f, jump, false, false);
                if (tickIndex == 3) {
                    player.swing(InteractionHand.MAIN_HAND);
                }
                if (tickIndex >= 18) {
                    finish(input, true);
                }
            }
            case "toss_selected" -> {
                if (friendOrNull != null && tickIndex < 6) {
                    input.lookAtPoint(player, friendOrNull.getEyePosition().add(0.0, 0.25, 0.0), 45.0f);
                }
                if (tickIndex == 6) {
                    player.drop(false);
                    player.swing(InteractionHand.MAIN_HAND);
                }
                if (tickIndex >= 10) {
                    finish(input, false);
                }
            }
            default -> finish(input, false);
        }
    }

    private void finish(VirtualInputState input, boolean releaseMove) {
        activeGesture = null;
        tickIndex = 0;
        if (releaseMove) {
            input.releaseMovement();
        }
    }
}
