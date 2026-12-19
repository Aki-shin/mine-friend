package dev.minefriend.api;

import com.google.gson.JsonObject;

import java.nio.file.Path;
import java.util.UUID;

/**
 * Optional Text-to-Speech addon contract implemented by external TTS mods (e.g. {@code minefriend-tts}).
 * Intentionally uses zero {@code net.minecraft.*} types so one universal addon JAR works across NeoForge and Fabric.
 */
public interface MineFriendTtsHook {
    String getAddonId();

    /**
     * Called once the {@code mine-friend/} workspace directory is ready (so the addon can unpack its own config/README).
     */
    default void onWorkspaceReady(Path workspaceDir) {}

    /**
     * @return true if the TTS addon is configured and ready to synthesize speech right now.
     */
    boolean isReady(Path workspaceDir);

    boolean isSpeaking();

    default boolean isSpeaking(UUID speakerUuid) {
        return isSpeaking();
    }

    JsonObject getStatusJson(Path workspaceDir);

    /**
     * Asynchronously synthesizes {@code text} and streams 48 kHz mono PCM into {@code voiceBridge}.
     * Must NEVER block the calling game thread.
     *
     * @return true if synthesis was accepted/queued, false if unavailable/disabled.
     */
    boolean speakAsync(UUID speakerUuid, String speakerName, String text, Path workspaceDir, VoiceBridge voiceBridge);

    void stopSpeaking();

    default void stopSpeaking(UUID speakerUuid) {
        stopSpeaking();
    }
}
