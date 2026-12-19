package dev.minefriend.mixin;

import dev.minefriend.MineFriendRuntime;
import dev.minefriend.brain.BotHardwareBridge;
import net.minecraft.server.MinecraftServer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.Collection;
import java.util.concurrent.CompletableFuture;
import java.util.function.BooleanSupplier;

@Mixin(MinecraftServer.class)
public abstract class MinecraftServerMixin {

    @Inject(method = "tickChildren", at = @At("HEAD"))
    private void minefriend$onServerTick(BooleanSupplier hasTimeLeft, CallbackInfo ci) {
        MineFriendRuntime.getInstance().onServerTick((MinecraftServer) (Object) this);
    }

    @Inject(method = "stopServer", at = @At("HEAD"))
    private void minefriend$onServerStop(CallbackInfo ci) {
        MineFriendRuntime.getInstance().onServerStopping((MinecraftServer) (Object) this);
    }

    @Inject(method = "reloadResources", at = @At("RETURN"))
    private void minefriend$onReloadResources(
            Collection<String> selectedIds,
            CallbackInfoReturnable<CompletableFuture<Void>> cir
    ) {
        BotHardwareBridge.invalidateDatapackCaches();
        CompletableFuture<Void> fut = cir.getReturnValue();
        if (fut != null) {
            fut.whenComplete((v, err) -> BotHardwareBridge.invalidateDatapackCaches());
        }
    }
}
