package dev.minefriend.api;

import com.google.gson.JsonObject;

import java.util.UUID;

/**
 * Loader-neutral bridge to optional Simple Voice Chat (SVC) hearing & 3D entity playback.
 * Implemented only when Simple Voice Chat is installed; core runtime never imports SVC classes directly.
 */
public interface VoiceBridge {
    boolean isSvcInstalled();
    boolean isSvcActive();
    boolean isSpeaking();

    default boolean isSpeaking(UUID speakerUuid) {
        return isSpeaking();
    }

    /**
     * Enqueues 48 kHz 16-bit mono PCM audio frames to play in 3D from the given entity's position.
     *
     * @param speakerUuid UUID of the companion entity speaking in the world.
     * @param pcm48k      48 kHz signed 16-bit mono PCM samples.
     * @param distance    3D hearing distance in blocks (<= 0 uses server default).
     * @return true if accepted for 3D playback, false if SVC server/channel is unavailable.
     */
    boolean enqueueEntityPcm48k(UUID speakerUuid, short[] pcm48k, float distance);

    /**
     * Immediately stops any currently playing / queued speech audio on the companion's channel.
     */
    void interruptSpeech();

    default void interruptSpeech(UUID speakerUuid) {
        interruptSpeech();
    }

    JsonObject getStatusJson();
}
