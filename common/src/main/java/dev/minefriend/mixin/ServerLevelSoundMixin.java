package dev.minefriend.mixin;

import dev.minefriend.MineFriendRuntime;
import dev.minefriend.world.WorldSoundTracker;
import net.minecraft.core.Holder;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.sounds.SoundEvent;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Player;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ServerLevel.class)
public abstract class ServerLevelSoundMixin {

    @Inject(
            method = "playSeededSound(Lnet/minecraft/world/entity/player/Player;DDDLnet/minecraft/core/Holder;Lnet/minecraft/sounds/SoundSource;FFJ)V",
            at = @At("HEAD")
    )
    private void minefriend$onPlaySeededSoundAtPos(
            Player except,
            double x,
            double y,
            double z,
            Holder<SoundEvent> sound,
            SoundSource source,
            float volume,
            float pitch,
            long seed,
            CallbackInfo ci
    ) {
        minefriend$recordSound(x, y, z, sound, source, volume, pitch);
    }

    @Inject(
            method = "playSeededSound(Lnet/minecraft/world/entity/player/Player;Lnet/minecraft/world/entity/Entity;Lnet/minecraft/core/Holder;Lnet/minecraft/sounds/SoundSource;FFJ)V",
            at = @At("HEAD")
    )
    private void minefriend$onPlaySeededSoundAtEntity(
            Player except,
            Entity entity,
            Holder<SoundEvent> sound,
            SoundSource source,
            float volume,
            float pitch,
            long seed,
            CallbackInfo ci
    ) {
        if (entity != null) {
            minefriend$recordSound(entity.getX(), entity.getY(), entity.getZ(), sound, source, volume, pitch);
        }
    }

    private void minefriend$recordSound(
            double x,
            double y,
            double z,
            Holder<SoundEvent> sound,
            SoundSource source,
            float volume,
            float pitch
    ) {
        if (sound == null) return;
        MineFriendRuntime rt = MineFriendRuntime.getInstance();
        if (rt == null || !rt.isInitialized() || rt.getServerCompanionManager().getLoadedCompanions().isEmpty()) {
            return;
        }
        String soundId = sound.unwrapKey()
                .map(k -> k.location().toString())
                .orElseGet(() -> sound.value().getLocation().toString());
        String dimId = ((ServerLevel) (Object) this).dimension().location().toString();
        String sourceName = source != null ? source.getName() : "neutral";
        WorldSoundTracker.record(dimId, soundId, sourceName, x, y, z, volume, pitch);
    }
}
