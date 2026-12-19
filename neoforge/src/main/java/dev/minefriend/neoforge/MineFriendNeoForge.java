package dev.minefriend.neoforge;

import dev.minefriend.Constants;
import dev.minefriend.modded.PlatformCapabilitiesBridge;
import net.neoforged.fml.common.Mod;

@Mod(Constants.MOD_ID)
public final class MineFriendNeoForge {
    public MineFriendNeoForge() {
        PlatformCapabilitiesBridge.register(new NeoForgeCapabilitiesBridge());
        Constants.LOG.info("MineFriend (NeoForge 1.21.1) entrypoint loaded.");
    }
}
