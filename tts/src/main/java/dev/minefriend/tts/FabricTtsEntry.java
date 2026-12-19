package dev.minefriend.tts;

import dev.minefriend.api.MineFriendVoiceApi;
import net.fabricmc.api.ModInitializer;

public final class FabricTtsEntry implements ModInitializer {
    @Override
    public void onInitialize() {
        MineFriendVoiceApi.registerTtsHook(MineFriendTtsAddon.getInstance());
    }
}
