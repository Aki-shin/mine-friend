package dev.minefriend.mixin;

import dev.minefriend.MineFriendRuntime;
import dev.minefriend.world.PerceptionPolicy;
import net.minecraft.advancements.CriteriaTriggers;
import net.minecraft.advancements.critereon.PlayerInteractTrigger;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.item.ItemStack;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(PlayerInteractTrigger.class)
public abstract class PlayerInteractTriggerMixin {

    @Inject(
            method = "trigger(Lnet/minecraft/server/level/ServerPlayer;Lnet/minecraft/world/item/ItemStack;Lnet/minecraft/world/entity/Entity;)V",
            at = @At("HEAD")
    )
    private void minefriend$onInteractEntity(ServerPlayer player, ItemStack item, Entity entity, CallbackInfo ci) {
        try {
            if ((Object) this != CriteriaTriggers.PLAYER_INTERACTED_WITH_ENTITY || entity == null || player == null) {
                return;
            }
            MineFriendRuntime rt = MineFriendRuntime.getInstance();
            if (rt == null || !rt.isInitialized() || rt.getServerCompanionManager().getLoadedCompanions().isEmpty()) {
                return;
            }
            if (!PerceptionPolicy.isRealHumanPlayer(player) || player.isSpectator() || !player.isAlive()) {
                return;
            }
            String targetId = BuiltInRegistries.ENTITY_TYPE.getKey(entity.getType()).toString();
            String itemId = (item != null && !item.isEmpty()) ? BuiltInRegistries.ITEM.getKey(item.getItem()).toString() : "minecraft:air";
            rt.getPlayerActionFeed().recordServerAction(
                    player.serverLevel(), player, "interacted_entity", targetId, itemId,
                    entity.blockPosition(), false, entity, "", ""
            );
        } catch (Throwable ignored) {
        }
    }
}
