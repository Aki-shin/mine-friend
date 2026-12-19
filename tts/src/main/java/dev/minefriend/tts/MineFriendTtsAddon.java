package dev.minefriend.tts;

import com.google.gson.JsonObject;
import dev.minefriend.api.MineFriendTtsHook;
import dev.minefriend.api.VoiceBridge;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Separate optional TTS addon implementation discovered via NeoForge {@code @Mod},
 * Fabric {@code ModInitializer}, or standard {@link java.util.ServiceLoader}.
 * Supports multiple simultaneous companions with shared or per-companion voice configs
 * and strict per-companion sequential synthesis playback ordering.
 */
public final class MineFriendTtsAddon implements MineFriendTtsHook {
    private static final Logger LOG = LoggerFactory.getLogger("minefriend_tts");
    private static final MineFriendTtsAddon INSTANCE = new MineFriendTtsAddon();

    private static final long CONFIG_STAT_INTERVAL_MS = 1000L;

    private static final class CachedConfigEntry {
        final long sharedMtimeMs;
        final long directMtimeMs;
        volatile long checkedAtMs;
        final TtsConfig config;

        CachedConfigEntry(long sharedMtimeMs, long directMtimeMs, long checkedAtMs, TtsConfig config) {
            this.sharedMtimeMs = sharedMtimeMs;
            this.directMtimeMs = directMtimeMs;
            this.checkedAtMs = checkedAtMs;
            this.config = config;
        }
    }

    private record SpeechTask(
            UUID speakerUuid,
            String speakerName,
            List<String> sentences,
            TtsConfig config,
            Path cmdWorkDir,
            Path errorKey,
            VoiceBridge voiceBridge,
            long generation
    ) {}

    private static final class CompanionSpeechState {
        final AtomicLong generation = new AtomicLong(0L);
        final AtomicBoolean active = new AtomicBoolean(false);
        final AtomicBoolean draining = new AtomicBoolean(false);
        final ConcurrentLinkedQueue<SpeechTask> queue = new ConcurrentLinkedQueue<>();
        final AtomicReference<Process> activeProcess = new AtomicReference<>();
        volatile VoiceBridge activeBridge;
    }

    private final TtsSynthesizer synthesizer = new TtsSynthesizer();
    private final ExecutorService worker = Executors.newVirtualThreadPerTaskExecutor();

    private final ConcurrentHashMap<Path, CachedConfigEntry> configCache = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, CompanionSpeechState> states = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Path, String> lastErrors = new ConcurrentHashMap<>();

    public MineFriendTtsAddon() {}

    public static MineFriendTtsAddon getInstance() {
        return INSTANCE;
    }

    @Override
    public String getAddonId() {
        return "minefriend_tts";
    }

    @Override
    public void onWorkspaceReady(Path rootWorkspaceDir) {
        if (rootWorkspaceDir == null) return;
        TtsConfig.ensureDefaultsUnpacked(rootWorkspaceDir);
        TtsConfig cfg = getConfigForWorkspace(rootWorkspaceDir);
        LOG.info("MineFriend TTS addon ready (provider={}, config={})",
                cfg.normalizedProvider(), TtsConfig.resolveEffectiveConfigPath(rootWorkspaceDir).toAbsolutePath());
    }

    private static Path normalizeWorkspaceKey(Path workspaceDir) {
        return workspaceDir == null ? Path.of("__global__") : workspaceDir.toAbsolutePath().normalize();
    }

    static String redactSecrets(String raw) {
        return redactSecrets(raw, null);
    }

    static String redactSecrets(String raw, String resolvedApiKey) {
        if (raw == null || raw.isEmpty()) return "";
        String s = raw;
        if (resolvedApiKey != null && !resolvedApiKey.isBlank()) {
            s = s.replace(resolvedApiKey, "***");
        }
        s = s.replaceAll("(?i)(Bearer|Api-Key)\\s+[A-Za-z0-9._\\-+/=]+", "$1 ***");
        s = s.replaceAll("(?i)((?:x-api-key|apiKey|api_key|authorization)\\s*[:=]\\s*\"?)[^\"\\s,}]+", "$1***");
        s = s.replaceAll("(?i)([?&](?:key|api_key|apiKey|token)=)[^&\\s]+", "$1***");
        return s;
    }

    TtsConfig getConfigForWorkspace(Path workspaceDir) {
        if (workspaceDir == null) return new TtsConfig();
        Path wsKey = normalizeWorkspaceKey(workspaceDir);
        long now = System.currentTimeMillis();
        CachedConfigEntry cached = configCache.get(wsKey);
        if (cached != null && (now - cached.checkedAtMs) < CONFIG_STAT_INTERVAL_MS) {
            return cached.config;
        }
        Path sharedPath = TtsConfig.resolveSharedConfigPath(workspaceDir);
        Path directPath = TtsConfig.configPath(workspaceDir);
        try {
            long sharedMtime = (sharedPath != null && Files.exists(sharedPath))
                    ? Files.getLastModifiedTime(sharedPath).toMillis() : -1L;
            long directMtime = Files.exists(directPath)
                    ? Files.getLastModifiedTime(directPath).toMillis() : -1L;
            if (cached != null && cached.sharedMtimeMs == sharedMtime && cached.directMtimeMs == directMtime) {
                cached.checkedAtMs = now;
                return cached.config;
            }
            TtsConfig loaded = TtsConfig.loadOrDefault(workspaceDir);
            configCache.put(wsKey, new CachedConfigEntry(sharedMtime, directMtime, now, loaded));
            lastErrors.remove(wsKey);
            return loaded;
        } catch (Exception e) {
            LOG.warn("Failed checking TTS config {}: {}", directPath, redactSecrets(e.getMessage()));
            return TtsConfig.loadOrDefault(workspaceDir);
        }
    }

    @Override
    public boolean isReady(Path workspaceDir) {
        TtsConfig cfg = getConfigForWorkspace(workspaceDir);
        return cfg != null && cfg.isConfiguredAndEnabled();
    }

    @Override
    public boolean isSpeaking() {
        for (CompanionSpeechState st : states.values()) {
            if (st.active.get() || !st.queue.isEmpty()) return true;
        }
        return false;
    }

    @Override
    public boolean isSpeaking(UUID speakerUuid) {
        if (speakerUuid == null) return isSpeaking();
        CompanionSpeechState st = states.get(speakerUuid);
        return st != null && (st.active.get() || !st.queue.isEmpty());
    }

    @Override
    public JsonObject getStatusJson(Path workspaceDir) {
        TtsConfig cfg = getConfigForWorkspace(workspaceDir);
        JsonObject o = new JsonObject();
        o.addProperty("addon_id", getAddonId());
        o.addProperty("provider", cfg.normalizedProvider());
        o.addProperty("ready", cfg.isConfiguredAndEnabled());
        o.addProperty("synthesizing", isSpeaking());
        o.addProperty("voice", cfg.voice != null ? cfg.voice : "");
        o.addProperty("distance", cfg.distance);
        if (workspaceDir != null) {
            o.addProperty("config_path", TtsConfig.resolveEffectiveConfigPath(workspaceDir).toAbsolutePath().toString());
        }
        String err = lastErrors.get(normalizeWorkspaceKey(workspaceDir));
        if (err != null && !err.isEmpty()) {
            o.addProperty("last_error", err);
        }
        return o;
    }

    @Override
    public boolean speakAsync(UUID speakerUuid, String speakerName, String text, Path workspaceDir, VoiceBridge voiceBridge) {
        if (speakerUuid == null || text == null || text.isBlank() || voiceBridge == null || !voiceBridge.isSvcActive()) {
            return false;
        }
        TtsConfig cfg = getConfigForWorkspace(workspaceDir);
        if (!cfg.isConfiguredAndEnabled()) {
            return false;
        }

        List<String> sentences = WavAudioUtils.splitSentences(text);
        if (sentences.isEmpty()) return false;

        CompanionSpeechState state = states.computeIfAbsent(speakerUuid, id -> new CompanionSpeechState());
        state.activeBridge = voiceBridge;

        if (cfg.interruptOnNewSpeech) {
            state.generation.incrementAndGet();
            state.queue.clear();
            destroyActiveProcess(state);
            try {
                voiceBridge.interruptSpeech(speakerUuid);
            } catch (Throwable ignored) {
            }
        }
        final long myGen = state.generation.get();

        Path cmdWorkDir = TtsConfig.resolveCommandBaseDir(workspaceDir);

        state.queue.add(new SpeechTask(
                speakerUuid, speakerName, sentences, cfg, cmdWorkDir, normalizeWorkspaceKey(workspaceDir), voiceBridge, myGen));
        scheduleDrainIfIdle(state);
        return true;
    }

    private void scheduleDrainIfIdle(CompanionSpeechState state) {
        if (!state.draining.compareAndSet(false, true)) {
            return;
        }
        worker.execute(() -> drainCompanionQueue(state));
    }

    private void drainCompanionQueue(CompanionSpeechState state) {
        try {
            while (true) {
                SpeechTask task = state.queue.poll();
                if (task == null) {
                    state.active.set(false);
                    state.draining.set(false);
                    if (state.queue.isEmpty() || !state.draining.compareAndSet(false, true)) {
                        return;
                    }
                    continue;
                }
                if (state.generation.get() != task.generation) {
                    continue;
                }
                state.active.set(true);
                try {
                    for (String sentence : task.sentences) {
                        if (state.generation.get() != task.generation) break;
                        short[] pcm48k = synthesizer.synthesizeToPcm48k(
                                sentence, task.config, task.cmdWorkDir, state.activeProcess);
                        if (state.generation.get() != task.generation) break;
                        if (pcm48k != null && pcm48k.length > 0) {
                            task.voiceBridge.enqueueEntityPcm48k(task.speakerUuid, pcm48k, task.config.distance);
                        }
                    }
                    lastErrors.remove(task.errorKey);
                } catch (Throwable t) {
                    if (state.generation.get() == task.generation) {
                        String sanitizedErr = redactSecrets(
                                t.getMessage() != null ? t.getMessage() : t.toString(),
                                task.config.resolvedApiKey());
                        lastErrors.put(task.errorKey, sanitizedErr);
                        LOG.warn("MineFriend TTS synthesis failed for {} ({}): {}",
                                task.speakerName, task.config.normalizedProvider(), sanitizedErr);
                    }
                } finally {
                    destroyActiveProcess(state);
                    state.active.set(false);
                }
            }
        } catch (Throwable t) {
            state.active.set(false);
            state.draining.set(false);
        }
    }

    private static void destroyActiveProcess(CompanionSpeechState state) {
        Process proc = state.activeProcess.getAndSet(null);
        if (proc != null) {
            try {
                proc.descendants().forEach(ph -> {
                    try { ph.destroyForcibly(); } catch (Throwable ignored) {}
                });
            } catch (Throwable ignored) {
            }
            if (proc.isAlive()) {
                try {
                    proc.destroyForcibly();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    @Override
    public void stopSpeaking() {
        for (Map.Entry<UUID, CompanionSpeechState> entry : states.entrySet()) {
            stopState(entry.getKey(), entry.getValue());
        }
    }

    @Override
    public void stopSpeaking(UUID speakerUuid) {
        if (speakerUuid == null) {
            stopSpeaking();
            return;
        }
        CompanionSpeechState state = states.get(speakerUuid);
        if (state != null) {
            stopState(speakerUuid, state);
        }
    }

    private static void stopState(UUID speakerUuid, CompanionSpeechState state) {
        state.generation.incrementAndGet();
        state.queue.clear();
        state.active.set(false);
        destroyActiveProcess(state);
        VoiceBridge vb = state.activeBridge;
        if (vb != null) {
            try {
                vb.interruptSpeech(speakerUuid);
            } catch (Throwable ignored) {
            }
        }
    }
}
