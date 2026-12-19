package dev.minefriend.voice;

import com.google.gson.JsonObject;
import de.maxhenkel.voicechat.api.VoicechatApi;
import de.maxhenkel.voicechat.api.VoicechatConnection;
import de.maxhenkel.voicechat.api.VoicechatPlugin;
import de.maxhenkel.voicechat.api.VoicechatServerApi;
import de.maxhenkel.voicechat.api.audiochannel.AudioChannel;
import de.maxhenkel.voicechat.api.audiochannel.AudioPlayer;
import de.maxhenkel.voicechat.api.audiochannel.EntityAudioChannel;
import de.maxhenkel.voicechat.api.audiochannel.LocationalAudioChannel;
import de.maxhenkel.voicechat.api.events.EventRegistration;
import de.maxhenkel.voicechat.api.events.MicrophonePacketEvent;
import de.maxhenkel.voicechat.api.events.PlayerDisconnectedEvent;
import de.maxhenkel.voicechat.api.events.VoicechatServerStartedEvent;
import de.maxhenkel.voicechat.api.events.VoicechatServerStoppedEvent;
import de.maxhenkel.voicechat.api.opus.OpusDecoder;
import de.maxhenkel.voicechat.api.opus.OpusEncoder;
import dev.minefriend.Constants;
import dev.minefriend.MineFriendRuntime;
import dev.minefriend.api.MineFriendVoiceApi;
import dev.minefriend.api.VoiceBridge;
import dev.minefriend.config.MineFriendConfig;
import dev.minefriend.server.CompanionInstance;
import dev.minefriend.server.CompanionServerPlayer;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

/**
 * Optional Simple Voice Chat (SVC) integration plugin supporting multiple simultaneous companions:
 *  - Server-side proximity hearing of speaking human players dispatched to every companion in hearing range
 *  - Parallel per-companion 3D spatial EntityAudioChannel + AudioPlayer speech output for optional TTS addons.
 */
public class MineFriendVoicechatPlugin implements VoicechatPlugin, VoiceBridge {

    private static final int SVC_SAMPLE_RATE = 48000;
    private static final int SVC_FRAME_SAMPLES = 960; // 20ms @ 48kHz
    private static final int WAV_OUT_RATE = 16000;    // 48000 / 3
    private static final int MIN_UTTERANCE_MS = 280;
    private static final long DEFAULT_ECHO_TAIL_MS = 650L;
    static final int PLAYBACK_TAIL_SILENCE_FRAMES = 10; // 200ms tail silence for Opus/jitter flush
    private static final short[] ZERO_SVC_FRAME = new short[SVC_FRAME_SAMPLES];

    private volatile VoicechatApi api;
    private volatile VoicechatServerApi serverApi;

    private final Map<UUID, SpeakerSession> sessions = new ConcurrentHashMap<>();
    private final Map<UUID, EntityPlaybackSlot> playbackSlots = new ConcurrentHashMap<>();
    private final AtomicInteger utteranceRotateIdx = new AtomicInteger(0);
    private volatile ScheduledExecutorService silenceSweeper;
    private volatile ExecutorService wavIoExecutor;

    private static final class EntityPlaybackSlot {
        final Object lock = new Object();
        final ConcurrentLinkedQueue<short[]> playbackFrames = new ConcurrentLinkedQueue<>();
        final AtomicInteger tailSilenceRemaining = new AtomicInteger(0);
        volatile AudioChannel channel;
        volatile AudioPlayer player;
        volatile OpusEncoder encoder;
        volatile int boundEntityId = -1;
        volatile boolean locationalMode = false;
        volatile String boundDimension = "";
        volatile long lastSpeechActiveMs = 0L;
        volatile boolean supplierExhausted = false;

        boolean isPlayingNow() {
            AudioPlayer p = player;
            return (p != null && p.isPlaying() && !supplierExhausted) || !playbackFrames.isEmpty();
        }
    }

    private static final class SpeakerSession {
        final UUID playerUuid;
        volatile String playerName;
        OpusDecoder decoder;
        final ByteArrayOutputStream pcm16kBytes = new ByteArrayOutputStream(WAV_OUT_RATE * 2 * 4);
        final Map<String, Double> targetDistances = new ConcurrentHashMap<>();
        volatile int silenceMs = 1200;
        double noiseFloorRms = 0.002;
        long firstPacketMs = 0L;
        long lastPacketMs = 0L;
        long lastVoiceMs = 0L;
        volatile long lastAttentionSignalMs = 0L;
        int recordedMs = 0;
        double maxRms = 0.0;

        SpeakerSession(UUID uuid, String name) {
            this.playerUuid = uuid;
            this.playerName = name;
        }
    }

    @Override
    public String getPluginId() {
        return Constants.MOD_ID;
    }

    @Override
    public void initialize(VoicechatApi api) {
        this.api = api;
        MineFriendVoiceApi.registerVoiceBridge(this);
        Constants.LOG.info("MineFriend Simple Voice Chat plugin initialized (multi-companion voice transport ready).");
    }

    @Override
    public void registerEvents(EventRegistration registration) {
        registration.registerEvent(VoicechatServerStartedEvent.class, this::onServerStarted);
        registration.registerEvent(VoicechatServerStoppedEvent.class, this::onServerStopped);
        registration.registerEvent(MicrophonePacketEvent.class, this::onMicrophonePacket);
        registration.registerEvent(PlayerDisconnectedEvent.class, this::onPlayerDisconnected);
    }

    private void onServerStarted(VoicechatServerStartedEvent event) {
        this.serverApi = event.getVoicechat();
        startSweeper();
        Constants.LOG.info("MineFriend SVC server API connected — multi-companion proximity hearing & 3D audio ready.");
    }

    private void onServerStopped(VoicechatServerStoppedEvent event) {
        stopSweeper();
        interruptSpeech();
        playbackSlots.clear();
        for (SpeakerSession s : sessions.values()) {
            synchronized (s) {
                if (s.decoder != null) {
                    try { s.decoder.close(); } catch (Throwable ignored) {}
                    s.decoder = null;
                }
            }
        }
        sessions.clear();
        this.serverApi = null;
    }

    private void onPlayerDisconnected(PlayerDisconnectedEvent event) {
        UUID id = event.getPlayerUuid();
        if (id == null) return;
        SpeakerSession removed = sessions.remove(id);
        if (removed != null) {
            synchronized (removed) {
                if (removed.decoder != null) {
                    try { removed.decoder.close(); } catch (Throwable ignored) {}
                    removed.decoder = null;
                }
            }
        }
    }

    private void onMicrophonePacket(MicrophonePacketEvent event) {
        VoicechatServerApi sApi = this.serverApi;
        if (sApi == null) return;

        MineFriendRuntime runtime = MineFriendRuntime.getInstance();
        MineFriendConfig rootCfg = runtime.getConfig();
        if (rootCfg == null) return;

        VoicechatConnection conn = event.getSenderConnection();
        if (conn == null || conn.getPlayer() == null) return;

        Object rawPlayer = conn.getPlayer().getPlayer();
        if (!(rawPlayer instanceof ServerPlayer human) || rawPlayer instanceof CompanionServerPlayer) {
            return;
        }

        // Determine every joined companion within hearing range and not echo-muted
        Map<String, Double> hearingMap = new LinkedHashMap<>();
        java.util.Set<String> mutedKeys = new java.util.HashSet<>();
        int effectiveSilenceMs = Integer.MAX_VALUE;
        int effectiveMaxSec = 0;
        for (CompanionInstance inst : runtime.getServerCompanionManager().getLoadedCompanions()) {
            if (!inst.isJoinedInSession()) continue;
            MineFriendConfig instCfg = inst.getConfig();
            CompanionServerPlayer bot = inst.getCompanion();
            if (bot != null && !bot.isRemoved() && !bot.isDeadOrDying()) {
                if (instCfg.isMuteListenWhileSpeaking() && isSpeakingWithTail(bot.getUUID(), instCfg.getVoiceEchoTailMs())) {
                    mutedKeys.add(inst.getKey());
                    continue;
                }
                if (bot.serverLevel() != human.serverLevel()) {
                    continue;
                }
                double d = bot.distanceTo(human);
                if (d > instCfg.getVoiceHearDistance()) {
                    continue;
                }
                hearingMap.put(inst.getKey(), d);
                effectiveSilenceMs = Math.min(effectiveSilenceMs, instCfg.getVoiceSilenceMs());
                effectiveMaxSec = Math.max(effectiveMaxSec, instCfg.getMaxUtteranceSec());
                inst.markListening(Math.max(1500L, instCfg.getVoiceSilenceMs() + 600L));
            } else if (inst.isAwaitingRespawn()) {
                UUID idUuid = inst.getStableIdentityUuid();
                if (instCfg.isMuteListenWhileSpeaking() && isSpeakingWithTail(idUuid, instCfg.getVoiceEchoTailMs())) {
                    mutedKeys.add(inst.getKey());
                    continue;
                }
                net.minecraft.world.phys.Vec3 dp = inst.getLastDeathPos();
                String deathDim = inst.getLastDeathDimension();
                String humanDim = human.serverLevel().dimension().location().toString();
                if (dp != null && !deathDim.isEmpty() && !deathDim.equals(humanDim)) {
                    continue;
                }
                double d = dp != null ? Math.sqrt(human.distanceToSqr(dp)) : 0.0;
                if (dp != null && d > instCfg.getVoiceHearDistance()) {
                    continue;
                }
                hearingMap.put(inst.getKey(), d);
                effectiveSilenceMs = Math.min(effectiveSilenceMs, instCfg.getVoiceSilenceMs());
                effectiveMaxSec = Math.max(effectiveMaxSec, instCfg.getMaxUtteranceSec());
            }
        }
        UUID uuid = human.getUUID();
        if (!mutedKeys.isEmpty()) {
            SpeakerSession existing = sessions.get(uuid);
            if (existing != null) {
                synchronized (existing) {
                    existing.targetDistances.keySet().removeAll(mutedKeys);
                    if (existing.targetDistances.isEmpty() && existing.recordedMs < MIN_UTTERANCE_MS) {
                        resetSessionLocked(existing);
                    }
                }
            }
        }
        if (hearingMap.isEmpty()) {
            return;
        }
        if (effectiveSilenceMs == Integer.MAX_VALUE) effectiveSilenceMs = rootCfg.getVoiceSilenceMs();
        if (effectiveMaxSec <= 0) effectiveMaxSec = rootCfg.getMaxUtteranceSec();

        byte[] opusData = event.getPacket().getOpusEncodedData();
        String name = human.getGameProfile().getName();
        SpeakerSession session = sessions.computeIfAbsent(uuid, k -> new SpeakerSession(k, name));
        session.playerName = name;

        long now = System.currentTimeMillis();
        synchronized (session) {
            if (!mutedKeys.isEmpty()) {
                session.targetDistances.keySet().removeAll(mutedKeys);
            }
            session.targetDistances.putAll(hearingMap);
            session.silenceMs = effectiveSilenceMs;

            if (opusData == null || opusData.length == 0) {
                if (session.decoder != null) {
                    session.decoder.resetState();
                }
                return;
            }

            if (session.decoder == null) {
                session.decoder = sApi.createDecoder();
            }
            short[] pcm48k;
            try {
                pcm48k = session.decoder.decode(opusData);
            } catch (Throwable t) {
                return;
            }
            if (pcm48k == null || pcm48k.length == 0) return;

            double rms = computeRms(pcm48k);
            if (session.recordedMs == 0) {
                session.firstPacketMs = now;
            } else {
                long gapMs = now - session.lastPacketMs;
                if (gapMs > 80L && gapMs < effectiveSilenceMs) {
                    long padMs = Math.min(gapMs, 400L);
                    int gapSamples = (int) ((padMs * WAV_OUT_RATE) / 1000L);
                    if (gapSamples > 0) {
                        session.pcm16kBytes.writeBytes(new byte[gapSamples * 2]);
                        session.recordedMs += (int) padMs;
                    }
                }
            }
            session.lastPacketMs = now;
            double voiceThresh = Math.max(0.004, session.noiseFloorRms * 2.5);
            if (rms < Math.max(0.008, session.noiseFloorRms * 2.2)) {
                session.noiseFloorRms = session.noiseFloorRms * 0.92 + rms * 0.08;
            }
            if (rms > voiceThresh) {
                session.lastVoiceMs = now;
                if ((now - session.lastAttentionSignalMs) >= 300L) {
                    session.lastAttentionSignalMs = now;
                    for (String cKey : session.targetDistances.keySet()) {
                        CompanionInstance ci = runtime.getServerCompanionManager().getExistingCompanion(cKey);
                        if (ci != null) {
                            ci.requestAttentionLook(uuid, 3500L);
                        }
                    }
                }
            }
            if (rms > session.maxRms) {
                session.maxRms = rms;
            }

            appendDownsampled16k(session.pcm16kBytes, pcm48k);
            session.recordedMs += (int) Math.round((pcm48k.length * 1000.0) / SVC_SAMPLE_RATE);

            int maxMs = effectiveMaxSec * 1000;
            if (session.recordedMs >= maxMs) {
                flushSessionLocked(session, runtime);
            }
        }
    }

    private void startSweeper() {
        stopSweeper();
        ScheduledExecutorService exec = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "minefriend-svc-sweeper");
            t.setDaemon(true);
            return t;
        });
        exec.scheduleAtFixedRate(this::sweepInactiveSessions, 120L, 120L, TimeUnit.MILLISECONDS);
        this.silenceSweeper = exec;
        this.wavIoExecutor = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "minefriend-svc-wav-io");
            t.setDaemon(true);
            return t;
        });
    }

    private void stopSweeper() {
        ScheduledExecutorService exec = this.silenceSweeper;
        this.silenceSweeper = null;
        if (exec != null) {
            exec.shutdownNow();
        }
        ExecutorService io = this.wavIoExecutor;
        this.wavIoExecutor = null;
        if (io != null) {
            io.shutdownNow();
        }
    }

    private void sweepInactiveSessions() {
        MineFriendRuntime runtime = MineFriendRuntime.getInstance();
        MineFriendConfig cfg = runtime.getConfig();
        if (cfg == null) return;

        long now = System.currentTimeMillis();
        for (SpeakerSession session : sessions.values()) {
            synchronized (session) {
                if (session.recordedMs <= 0) continue;
                long silenceLimit = session.silenceMs > 0 ? session.silenceMs : cfg.getVoiceSilenceMs();
                boolean packetTimedOut = (now - session.lastPacketMs) >= silenceLimit;
                boolean voiceTimedOut = session.lastVoiceMs > 0 && (now - session.lastVoiceMs) >= silenceLimit + 250L;
                double minPeak = Math.max(0.005, session.noiseFloorRms * 1.8);
                if (packetTimedOut || voiceTimedOut) {
                    if (session.recordedMs >= MIN_UTTERANCE_MS && session.maxRms >= minPeak) {
                        flushSessionLocked(session, runtime);
                    } else {
                        resetSessionLocked(session);
                    }
                }
            }
        }
    }

    private void flushSessionLocked(SpeakerSession session, MineFriendRuntime runtime) {
        byte[] pcm16k = session.pcm16kBytes.toByteArray();
        String speakerName = session.playerName;
        UUID speakerUuid = session.playerUuid;
        double peakRms = session.maxRms;
        double noiseFloor = session.noiseFloorRms;
        Map<String, Double> listeners = new LinkedHashMap<>(session.targetDistances);
        resetSessionLocked(session);

        double minPeak = Math.max(0.005, noiseFloor * 1.8);
        if (listeners.isEmpty() || pcm16k.length < (WAV_OUT_RATE * 2 * MIN_UTTERANCE_MS) / 1000 || peakRms < minPeak) {
            return;
        }

        double trimThresh = Math.max(0.004, noiseFloor * 2.5);
        Runnable ioTask = () -> {
            byte[] trimmedPcm = trimLeadingTrailingSilence16k(pcm16k, trimThresh);
            if (trimmedPcm.length < (WAV_OUT_RATE * 2 * MIN_UTTERANCE_MS) / 1000) {
                return;
            }
            int durationMs = (int) Math.round(((trimmedPcm.length / 2.0) * 1000.0) / WAV_OUT_RATE);
            byte[] wavBytes = buildWav16kMono(trimmedPcm);
            String b64 = Base64.getEncoder().encodeToString(wavBytes);
            int idx = Math.floorMod(utteranceRotateIdx.getAndIncrement(), 16) + 1;

            for (Map.Entry<String, Double> entry : listeners.entrySet()) {
                CompanionInstance target = runtime.getServerCompanionManager().getExistingCompanion(entry.getKey());
                if (target == null) continue;
                double dist = entry.getValue();
                try {
                    Path voiceDir = target.getWorkspaceDir().resolve("voice_buffer");
                    Files.createDirectories(voiceDir);
                    Path wavPath = voiceDir.resolve("utterance_" + idx + ".wav");
                    Files.write(wavPath, wavBytes);
                    Path latestPath = voiceDir.resolve("latest_utterance.wav");
                    Files.write(latestPath, wavBytes);

                    JsonObject meta = new JsonObject();
                    meta.addProperty("speaker", speakerName);
                    meta.addProperty("speaker_uuid", speakerUuid.toString());
                    meta.addProperty("companion", target.getDisplayName());
                    meta.addProperty("distance", Math.round(dist * 10.0) / 10.0);
                    meta.addProperty("transport", "simple_voice_chat");
                    meta.addProperty("duration_ms", durationMs);
                    meta.addProperty("sample_rate", WAV_OUT_RATE);
                    meta.addProperty("wav_path", wavPath.toAbsolutePath().toString());

                    String summary = "Voice from " + speakerName + " via Simple Voice Chat ("
                            + String.format(java.util.Locale.US, "%.1fs", durationMs / 1000.0)
                            + ", dist=" + Math.round(dist) + "m).";
                    target.getEventBus().publishAudio("voice_utterance", summary, meta, b64, "audio/wav");
                    target.markListeningEnded();
                    runtime.onVoiceUtteranceCaptured(target, speakerName, speakerUuid, durationMs, dist);
                } catch (IOException e) {
                    Constants.LOG.warn("Failed saving SVC voice utterance WAV for {}", entry.getKey(), e);
                }
            }
        };

        ExecutorService exec = this.wavIoExecutor;
        if (exec != null && !exec.isShutdown()) {
            try {
                exec.execute(ioTask);
                return;
            } catch (Exception ignored) {
            }
        }
        ioTask.run();
    }

    private static void resetSessionLocked(SpeakerSession s) {
        s.pcm16kBytes.reset();
        s.targetDistances.clear();
        s.recordedMs = 0;
        s.firstPacketMs = 0L;
        s.lastPacketMs = 0L;
        s.lastVoiceMs = 0L;
        s.maxRms = 0.0;
    }

    // ==================== VoiceBridge (3D Entity Audio Playback) ====================

    @Override
    public boolean isSvcInstalled() {
        return api != null;
    }

    @Override
    public boolean isSvcActive() {
        return serverApi != null;
    }

    @Override
    public boolean isSpeaking() {
        for (EntityPlaybackSlot slot : playbackSlots.values()) {
            if (slot.isPlayingNow()) return true;
        }
        return false;
    }

    @Override
    public boolean isSpeaking(UUID speakerUuid) {
        if (speakerUuid == null) return isSpeaking();
        EntityPlaybackSlot slot = playbackSlots.get(speakerUuid);
        return slot != null && slot.isPlayingNow();
    }

    private boolean isSpeakingWithTail(UUID speakerUuid, long tailMs) {
        EntityPlaybackSlot slot = playbackSlots.get(speakerUuid);
        if (slot == null) return false;
        if (slot.isPlayingNow()) {
            slot.lastSpeechActiveMs = System.currentTimeMillis();
            return true;
        }
        long effTail = tailMs > 0L ? tailMs : DEFAULT_ECHO_TAIL_MS;
        return (System.currentTimeMillis() - slot.lastSpeechActiveMs) < effTail;
    }

    @Override
    public boolean enqueueEntityPcm48k(UUID speakerUuid, short[] pcm48k, float distance) {
        VoicechatServerApi sApi = this.serverApi;
        if (sApi == null || speakerUuid == null || pcm48k == null || pcm48k.length == 0) {
            return false;
        }

        MineFriendRuntime runtime = MineFriendRuntime.getInstance();
        MinecraftServer srv = runtime.getActiveServer();
        if (srv == null) return false;

        CompanionInstance inst = runtime.getServerCompanionManager().findByEntityUuid(speakerUuid);
        ServerPlayer targetEntity = inst != null ? inst.getCompanion() : null;
        if (targetEntity == null) {
            try {
                targetEntity = runtime.callOnServerThread(srv, () -> srv.getPlayerList().getPlayer(speakerUuid), 250L);
            } catch (Throwable ignored) {
            }
        }
        boolean useLocational = false;
        net.minecraft.world.phys.Vec3 deathPos = null;
        net.minecraft.server.level.ServerLevel deathLevel = null;
        String targetDim = "";
        if (targetEntity == null || targetEntity.isRemoved() || targetEntity.isDeadOrDying()
                || (inst != null && inst.isAwaitingRespawn())) {
            if (inst != null && inst.isAwaitingRespawn() && inst.getLastDeathPos() != null) {
                useLocational = true;
                deathPos = inst.getLastDeathPos();
                String deathDim = inst.getLastDeathDimension();
                for (net.minecraft.server.level.ServerLevel sl : srv.getAllLevels()) {
                    if (sl.dimension().location().toString().equals(deathDim)) {
                        deathLevel = sl;
                        break;
                    }
                }
                if (deathLevel == null) {
                    deathLevel = srv.overworld();
                }
                targetDim = deathLevel.dimension().location().toString();
            } else {
                return false;
            }
        } else {
            targetDim = targetEntity.serverLevel().dimension().location().toString();
        }

        // Cleanly flush or detach any pre-speech human mic capture BEFORE activating playback frames / tail window
        if (inst != null && inst.getConfig().isMuteListenWhileSpeaking()) {
            String speakerKey = inst.getKey();
            for (SpeakerSession session : sessions.values()) {
                synchronized (session) {
                    if (session.targetDistances.containsKey(speakerKey)) {
                        if (session.recordedMs >= MIN_UTTERANCE_MS) {
                            flushSessionLocked(session, runtime);
                        } else {
                            session.targetDistances.remove(speakerKey);
                            if (session.targetDistances.isEmpty()) {
                                resetSessionLocked(session);
                            }
                        }
                    }
                }
            }
        }

        EntityPlaybackSlot slot = playbackSlots.computeIfAbsent(speakerUuid, id -> new EntityPlaybackSlot());

        synchronized (slot.lock) {
            for (int off = 0; off < pcm48k.length; off += SVC_FRAME_SAMPLES) {
                short[] frame = new short[SVC_FRAME_SAMPLES];
                int copyLen = Math.min(SVC_FRAME_SAMPLES, pcm48k.length - off);
                System.arraycopy(pcm48k, off, frame, 0, copyLen);
                slot.playbackFrames.add(frame);
            }
            slot.tailSilenceRemaining.set(PLAYBACK_TAIL_SILENCE_FRAMES);
            slot.lastSpeechActiveMs = System.currentTimeMillis();

            int expectedEntityId = useLocational ? -2 : targetEntity.getId();
            if (slot.channel != null && (slot.locationalMode != useLocational
                    || slot.boundEntityId != expectedEntityId
                    || !targetDim.equals(slot.boundDimension))) {
                if (slot.player != null) {
                    try { slot.player.stopPlaying(); } catch (Throwable ignored) {}
                    slot.player = null;
                }
                if (slot.encoder != null) {
                    try {
                        if (!slot.encoder.isClosed()) slot.encoder.close();
                    } catch (Throwable ignored) {
                    }
                    slot.encoder = null;
                }
                slot.channel = null;
                slot.boundEntityId = -1;
                slot.locationalMode = false;
                slot.boundDimension = "";
            }
            float effDist = distance > 0.0f ? distance : 48.0f;
            if (slot.channel == null) {
                if (useLocational) {
                    de.maxhenkel.voicechat.api.ServerLevel svcLvl = sApi.fromServerLevel(deathLevel);
                    de.maxhenkel.voicechat.api.Position pos = sApi.createPosition(deathPos.x, deathPos.y + 1.0, deathPos.z);
                    LocationalAudioChannel locCh = sApi.createLocationalAudioChannel(UUID.randomUUID(), svcLvl, pos);
                    if (locCh == null) {
                        slot.playbackFrames.clear();
                        return false;
                    }
                    locCh.setDistance(effDist);
                    slot.channel = locCh;
                    slot.boundEntityId = -2;
                    slot.locationalMode = true;
                    slot.boundDimension = targetDim;
                } else {
                    de.maxhenkel.voicechat.api.Entity svcEntity = sApi.fromEntity(targetEntity);
                    EntityAudioChannel ch = sApi.createEntityAudioChannel(UUID.randomUUID(), svcEntity);
                    if (ch == null) {
                        slot.playbackFrames.clear();
                        return false;
                    }
                    ch.setDistance(effDist);
                    slot.channel = ch;
                    slot.boundEntityId = targetEntity.getId();
                    slot.locationalMode = false;
                    slot.boundDimension = targetDim;
                }
            } else if (useLocational && slot.channel instanceof LocationalAudioChannel locCh) {
                locCh.updateLocation(sApi.createPosition(deathPos.x, deathPos.y + 1.0, deathPos.z));
                locCh.setDistance(effDist);
            } else if (!useLocational && slot.channel instanceof EntityAudioChannel entCh && distance > 0.0f) {
                entCh.setDistance(distance);
            }

            if (slot.player == null || !slot.player.isPlaying() || slot.supplierExhausted) {
                if (slot.player != null && slot.supplierExhausted) {
                    try { slot.player.stopPlaying(); } catch (Throwable ignored) {}
                    slot.player = null;
                }
                if (slot.encoder != null) {
                    try {
                        if (!slot.encoder.isClosed()) slot.encoder.close();
                    } catch (Throwable ignored) {
                    }
                    slot.encoder = null;
                }
                slot.supplierExhausted = false;
                Supplier<short[]> supplier = createPaddedFrameSupplier(
                        slot.playbackFrames,
                        slot.tailSilenceRemaining,
                        () -> slot.lastSpeechActiveMs = System.currentTimeMillis(),
                        () -> slot.supplierExhausted = true);
                OpusEncoder enc = sApi.createEncoder();
                slot.encoder = enc;
                AudioPlayer player = sApi.createAudioPlayer(slot.channel, enc, supplier);
                slot.player = player;
                player.startPlaying();
            }
        }
        return true;
    }

    @Override
    public void interruptSpeech() {
        for (EntityPlaybackSlot slot : playbackSlots.values()) {
            interruptSlot(slot);
        }
    }

    @Override
    public void interruptSpeech(UUID speakerUuid) {
        if (speakerUuid == null) {
            interruptSpeech();
            return;
        }
        EntityPlaybackSlot slot = playbackSlots.get(speakerUuid);
        if (slot != null) {
            interruptSlot(slot);
        }
    }

    static Supplier<short[]> createPaddedFrameSupplier(
            ConcurrentLinkedQueue<short[]> frames,
            AtomicInteger tailSilenceRemaining,
            Runnable onActiveFrame,
            Runnable onExhausted
    ) {
        return () -> {
            short[] next = frames.poll();
            if (next != null) {
                if (onActiveFrame != null) onActiveFrame.run();
                return next;
            }
            if (tailSilenceRemaining != null && tailSilenceRemaining.getAndUpdate(v -> v > 0 ? v - 1 : 0) > 0) {
                if (onActiveFrame != null) onActiveFrame.run();
                return ZERO_SVC_FRAME;
            }
            if (onExhausted != null) onExhausted.run();
            return null;
        };
    }

    private static void interruptSlot(EntityPlaybackSlot slot) {
        slot.playbackFrames.clear();
        slot.tailSilenceRemaining.set(0);
        slot.supplierExhausted = false;
        synchronized (slot.lock) {
            if (slot.player != null) {
                try { slot.player.stopPlaying(); } catch (Throwable ignored) {}
                slot.player = null;
            }
            if (slot.encoder != null) {
                try {
                    if (!slot.encoder.isClosed()) slot.encoder.close();
                } catch (Throwable ignored) {
                }
                slot.encoder = null;
            }
        }
    }

    @Override
    public JsonObject getStatusJson() {
        JsonObject o = new JsonObject();
        o.addProperty("plugin_loaded", api != null);
        o.addProperty("server_connected", serverApi != null);
        o.addProperty("active_speakers_buffered", sessions.size());
        o.addProperty("active_3d_channels", playbackSlots.size());
        o.addProperty("playing_3d_audio", isSpeaking());
        return o;
    }

    // ==================== Pure Audio Helpers ====================

    private static void appendDownsampled16k(ByteArrayOutputStream out, short[] pcm48k) {
        int outSamples = pcm48k.length / 3;
        byte[] buf = new byte[outSamples * 2];
        for (int i = 0; i < outSamples; i++) {
            int base = i * 3;
            int avg = (pcm48k[base] + pcm48k[base + 1] + pcm48k[base + 2]) / 3;
            short s = (short) Math.max(Short.MIN_VALUE, Math.min(Short.MAX_VALUE, avg));
            buf[i * 2] = (byte) (s & 0xFF);
            buf[i * 2 + 1] = (byte) ((s >> 8) & 0xFF);
        }
        out.write(buf, 0, buf.length);
    }

    private static double computeRms(short[] samples) {
        if (samples == null || samples.length == 0) return 0.0;
        double sumSq = 0.0;
        for (short s : samples) {
            double norm = s / 32768.0;
            sumSq += norm * norm;
        }
        return Math.sqrt(sumSq / samples.length);
    }

    private static byte[] trimLeadingTrailingSilence16k(byte[] pcm16k, double rmsThreshold) {
        int winBytes = (WAV_OUT_RATE / 50) * 2; // 20ms @ 16kHz = 640 bytes
        if (pcm16k == null || pcm16k.length < winBytes * 4) {
            return pcm16k != null ? pcm16k : new byte[0];
        }
        int numWins = pcm16k.length / winBytes;
        int firstVoice = -1;
        int lastVoice = -1;
        for (int w = 0; w < numWins; w++) {
            int startByte = w * winBytes;
            double sumSq = 0.0;
            int samples = winBytes / 2;
            for (int i = 0; i < samples; i++) {
                int lo = pcm16k[startByte + i * 2] & 0xFF;
                int hi = pcm16k[startByte + i * 2 + 1];
                short s = (short) ((hi << 8) | lo);
                double norm = s / 32768.0;
                sumSq += norm * norm;
            }
            double rms = Math.sqrt(sumSq / samples);
            if (rms >= rmsThreshold) {
                if (firstVoice < 0) firstVoice = w;
                lastVoice = w;
            }
        }
        if (firstVoice < 0) {
            return new byte[0];
        }
        int startWin = Math.max(0, firstVoice - 6); // 120ms pre-pad
        int endWin = Math.min(numWins - 1, lastVoice + 6); // 120ms post-pad
        int startOff = startWin * winBytes;
        int endOff = Math.min(pcm16k.length, (endWin + 1) * winBytes);
        int len = Math.max(0, endOff - startOff);
        byte[] trimmed = new byte[len];
        System.arraycopy(pcm16k, startOff, trimmed, 0, len);
        return trimmed;
    }

    private static byte[] buildWav16kMono(byte[] pcm16k) {
        int dataSize = pcm16k.length;
        int byteRate = WAV_OUT_RATE * 2;
        ByteBuffer hdr = ByteBuffer.allocate(44 + dataSize).order(ByteOrder.LITTLE_ENDIAN);
        hdr.put("RIFF".getBytes(java.nio.charset.StandardCharsets.US_ASCII));
        hdr.putInt(36 + dataSize);
        hdr.put("WAVE".getBytes(java.nio.charset.StandardCharsets.US_ASCII));
        hdr.put("fmt ".getBytes(java.nio.charset.StandardCharsets.US_ASCII));
        hdr.putInt(16);
        hdr.putShort((short) 1);
        hdr.putShort((short) 1);
        hdr.putInt(WAV_OUT_RATE);
        hdr.putInt(byteRate);
        hdr.putShort((short) 2);
        hdr.putShort((short) 16);
        hdr.put("data".getBytes(java.nio.charset.StandardCharsets.US_ASCII));
        hdr.putInt(dataSize);
        hdr.put(pcm16k);
        return hdr.array();
    }
}
