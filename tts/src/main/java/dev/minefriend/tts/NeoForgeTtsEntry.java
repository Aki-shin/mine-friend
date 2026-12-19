package dev.minefriend.tts;

import dev.minefriend.api.MineFriendVoiceApi;
import net.neoforged.fml.common.Mod;

@Mod("minefriend_tts")
public final class NeoForgeTtsEntry {
    public NeoForgeTtsEntry() {
        MineFriendVoiceApi.registerTtsHook(MineFriendTtsAddon.getInstance());
    }
}
