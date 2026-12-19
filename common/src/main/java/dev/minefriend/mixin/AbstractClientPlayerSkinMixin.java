package dev.minefriend.mixin;

import com.mojang.authlib.GameProfile;
import dev.minefriend.client.ClientSkinCache;
import net.minecraft.client.player.AbstractClientPlayer;
import net.minecraft.client.resources.PlayerSkin;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.Level;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(AbstractClientPlayer.class)
public abstract class AbstractClientPlayerSkinMixin extends Player {

    protected AbstractClientPlayerSkinMixin(Level level, BlockPos pos, float yRot, GameProfile gameProfile) {
        super(level, pos, yRot, gameProfile);
    }

    @Inject(method = "getSkin", at = @At("RETURN"), cancellable = true)
    private void minefriend$overrideCompanionSkin(CallbackInfoReturnable<PlayerSkin> cir) {
        String name = this.getGameProfile().getName();
        PlayerSkin custom = ClientSkinCache.getCustomSkinIfPresent(name, cir.getReturnValue());
        if (custom != null) {
            cir.setReturnValue(custom);
        }
    }
}
