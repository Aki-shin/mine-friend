package dev.minefriend.mixin;

import dev.minefriend.MineFriendRuntime;
import dev.minefriend.client.ClientBridgeImpl;
import net.minecraft.client.Minecraft;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(Minecraft.class)
public abstract class MinecraftClientMixin {

    @Shadow
    public abstract boolean isWindowActive();

    @Inject(method = "tick", at = @At("HEAD"))
    private void minefriend$onClientTick(CallbackInfo ci) {
        ClientBridgeImpl.onClientTick((Minecraft) (Object) this);
    }

    @Inject(method = "getFramerateLimit", at = @At("HEAD"), cancellable = true)
    private void minefriend$limitBackgroundFps(CallbackInfoReturnable<Integer> cir) {
        if (!this.isWindowActive() && MineFriendRuntime.getInstance().shouldThrottleBackgroundFps()) {
            cir.setReturnValue(MineFriendRuntime.getInstance().getBackgroundFpsLimit());
        }
    }
}
