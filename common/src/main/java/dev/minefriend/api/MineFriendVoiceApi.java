package dev.minefriend.api;

import java.nio.file.Path;
import java.util.ServiceLoader;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Central static registry linking MineFriend Core, the optional Simple Voice Chat bridge,
 * and any optional external TTS addon mod (e.g. {@code minefriend-tts}).
 */
public final class MineFriendVoiceApi {
    private static volatile VoiceBridge voiceBridge;
    private static volatile MineFriendTtsHook ttsHook;
    private static volatile Path knownWorkspaceDir;
    private static final AtomicBoolean serviceLoaderProbed = new AtomicBoolean(false);

    private MineFriendVoiceApi() {}

    public static void registerVoiceBridge(VoiceBridge bridge) {
        voiceBridge = bridge;
    }

    public static VoiceBridge getVoiceBridge() {
        return voiceBridge;
    }

    public static void registerTtsHook(MineFriendTtsHook hook) {
        if (hook == null) return;
        ttsHook = hook;
        Path ws = knownWorkspaceDir;
        if (ws != null) {
            try {
                hook.onWorkspaceReady(ws);
            } catch (Throwable ignored) {
            }
        }
    }

    public static void notifyWorkspaceReady(Path workspaceDir) {
        knownWorkspaceDir = workspaceDir;
        MineFriendTtsHook hook = getTtsHook();
        if (hook != null && workspaceDir != null) {
            try {
                hook.onWorkspaceReady(workspaceDir);
            } catch (Throwable ignored) {
            }
        }
    }

    public static MineFriendTtsHook getTtsHook() {
        MineFriendTtsHook existing = ttsHook;
        if (existing != null) {
            return existing;
        }
        if (serviceLoaderProbed.compareAndSet(false, true)) {
            try {
                ServiceLoader<MineFriendTtsHook> loader = ServiceLoader.load(
                        MineFriendTtsHook.class,
                        MineFriendTtsHook.class.getClassLoader()
                );
                for (MineFriendTtsHook discovered : loader) {
                    registerTtsHook(discovered);
                    return discovered;
                }
            } catch (Throwable ignored) {
            }
        }
        return ttsHook;
    }
}
