package dev.minefriend.mixin;

import dev.minefriend.client.ClientBridgeImpl;
import net.minecraft.client.player.Input;
import net.minecraft.client.player.KeyboardInput;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(KeyboardInput.class)
public abstract class KeyboardInputMixin {

    @Inject(method = "tick", at = @At("TAIL"))
    private void minefriend$applyVirtualInput(boolean isMovingSlowly, float sneakingSpeedMultiplier, CallbackInfo ci) {
        ClientBridgeImpl.getVirtualInput().applyToInput((Input) (Object) this, sneakingSpeedMultiplier);
    }
}
