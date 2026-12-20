package dev.minefriend.mixin;

import dev.minefriend.MineFriendRuntime;
import dev.minefriend.world.PerceptionPolicy;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.ItemStack;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(ServerPlayer.class)
public abstract class ServerPlayerActionMixin {

    @Inject(method = "completeUsingItem()V", at = @At("HEAD"))
    private void minefriend$onCompleteUsingItem(CallbackInfo ci) {
        try {
            ServerPlayer self = (ServerPlayer) (Object) this;
            MineFriendRuntime rt = MineFriendRuntime.getInstance();
            if (rt == null || !rt.isInitialized() || rt.getServerCompanionManager().getLoadedCompanions().isEmpty()) {
                return;
            }
            if (!PerceptionPolicy.isRealHumanPlayer(self) || self.isSpectator() || !self.isAlive() || !self.isUsingItem()) {
                return;
            }
            ItemStack used = self.getUseItem();
            if (used == null || used.isEmpty()) return;
            String itemId = BuiltInRegistries.ITEM.getKey(used.getItem()).toString();
            rt.getPlayerActionFeed().recordServerAction(
                    self.serverLevel(), self, "finished_using_item", itemId, itemId,
                    self.blockPosition(), false, null, "", ""
            );
        } catch (Throwable ignored) {
        }
    }

    @Inject(
            method = "drop(Lnet/minecraft/world/item/ItemStack;ZZ)Lnet/minecraft/world/entity/item/ItemEntity;",
            at = @At("RETURN")
    )
    private void minefriend$onDropItemReturn(
            ItemStack stack,
            boolean dropAround,
            boolean includeThrowerName,
            CallbackInfoReturnable<ItemEntity> cir
    ) {
        try {
            ItemEntity spawned = cir.getReturnValue();
            if (!includeThrowerName || spawned == null) return;
            ServerPlayer self = (ServerPlayer) (Object) this;
            MineFriendRuntime rt = MineFriendRuntime.getInstance();
            if (rt == null || !rt.isInitialized() || rt.getServerCompanionManager().getLoadedCompanions().isEmpty()) {
                return;
            }
            if (!PerceptionPolicy.isRealHumanPlayer(self) || self.isSpectator() || !self.isAlive()) {
                return;
            }
            ItemStack dropped = spawned.getItem();
            if (dropped == null || dropped.isEmpty()) return;
            String itemId = BuiltInRegistries.ITEM.getKey(dropped.getItem()).toString();
            rt.getPlayerActionFeed().recordServerAction(
                    self.serverLevel(), self, "dropped_item", itemId, itemId,
                    self.blockPosition(), false, null, "", ""
            );
        } catch (Throwable ignored) {
        }
    }
}
