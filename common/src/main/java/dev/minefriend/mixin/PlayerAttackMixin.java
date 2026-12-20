package dev.minefriend.mixin;

import dev.minefriend.MineFriendRuntime;
import dev.minefriend.world.PerceptionPolicy;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.ArrayDeque;

@Mixin(value = Player.class, priority = 100)
public abstract class PlayerAttackMixin {
    @Unique private static final ThreadLocal<ArrayDeque<dev.minefriend.world.PlayerActionFeed.AttackPre>> MF_ATTACK_STACK = ThreadLocal.withInitial(ArrayDeque::new);

    @Inject(method = "attack(Lnet/minecraft/world/entity/Entity;)V", at = @At("HEAD"))
    private void minefriend$onAttackHead(Entity target, CallbackInfo ci) {
        try {
            if (!((Object) this instanceof ServerPlayer sp)) {
                MF_ATTACK_STACK.get().push(new dev.minefriend.world.PlayerActionFeed.AttackPre(null, 0, 0f, false, false, ""));
                return;
            }
            MineFriendRuntime rt = MineFriendRuntime.getInstance();
            if (rt == null || !rt.isInitialized() || rt.getServerCompanionManager().getLoadedCompanions().isEmpty()
                    || !PerceptionPolicy.isRealHumanPlayer(sp) || sp.isSpectator() || !sp.isAlive()
                    || target == null || !target.isAttackable()) {
                MF_ATTACK_STACK.get().push(new dev.minefriend.world.PlayerActionFeed.AttackPre(null, 0, 0f, false, false, ""));
                return;
            }
            int ht = (target instanceof LivingEntity le) ? le.hurtTime : 0;
            float hp = (target instanceof LivingEntity le) ? le.getHealth() : 0f;
            ItemStack main = sp.getMainHandItem();
            String itemId = (main != null && !main.isEmpty()) ? BuiltInRegistries.ITEM.getKey(main.getItem()).toString() : "minecraft:air";
            MF_ATTACK_STACK.get().push(new dev.minefriend.world.PlayerActionFeed.AttackPre(target, ht, hp, target.isRemoved(), target.hurtMarked, itemId));
        } catch (Throwable ignored) {
            MF_ATTACK_STACK.get().push(new dev.minefriend.world.PlayerActionFeed.AttackPre(null, 0, 0f, false, false, ""));
        }
    }

    @Inject(method = "attack(Lnet/minecraft/world/entity/Entity;)V", at = @At("RETURN"))
    private void minefriend$onAttackReturn(Entity target, CallbackInfo ci) {
        ArrayDeque<dev.minefriend.world.PlayerActionFeed.AttackPre> stack = MF_ATTACK_STACK.get();
        dev.minefriend.world.PlayerActionFeed.AttackPre pre = stack.isEmpty() ? null : stack.pop();
        if (stack.isEmpty()) MF_ATTACK_STACK.remove();
        if (pre == null || pre.target() == null || !((Object) this instanceof ServerPlayer sp)) return;
        try {
            boolean connected;
            if (target instanceof LivingEntity le) {
                connected = le.isRemoved() || !le.isAlive()
                        || le.hurtTime > pre.hurtTime()
                        || le.getHealth() < pre.health()
                        || (!pre.hurtMarked() && le.hurtMarked);
            } else {
                connected = target.isRemoved() || (!pre.hurtMarked() && target.hurtMarked);
            }
            if (!connected) return;
            MineFriendRuntime rt = MineFriendRuntime.getInstance();
            if (rt == null || !rt.isInitialized()) return;
            String targetId = BuiltInRegistries.ENTITY_TYPE.getKey(target.getType()).toString();
            rt.getPlayerActionFeed().recordServerAction(
                    sp.serverLevel(), sp, "attacked_entity", targetId, pre.itemId(),
                    target.blockPosition(), false, target, "", ""
            );
        } catch (Throwable ignored) {
        }
    }
}
