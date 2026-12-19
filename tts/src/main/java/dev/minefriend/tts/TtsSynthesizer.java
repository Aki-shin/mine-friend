package dev.minefriend.tts;

import com.google.gson.JsonObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Pluggable TTS synthesizer supporting:
 *  - {@code http_openai}: OpenAI-compatible {@code POST /v1/audio/speech} (OpenAI, OpenedAI-Speech/Piper, Silero-API, AllTalk, Kokoro-FastAPI)
 *  - {@code command}: any local CLI/script (Piper, Edge-TTS, Silero) taking UTF-8 text via stdin or {@code {text}} and writing WAV/PCM to stdout.
 */
public final class TtsSynthesizer {

    public static final int MAX_AUDIO_BYTES = 16 * 1024 * 1024;
    public static final int MAX_STDERR_BYTES = 64 * 1024;
    public static final int MAX_TEXT_CHARS = 2000;

    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(6))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();

    public short[] synthesizeToPcm48k(String text, TtsConfig cfg, Path workspaceDir) throws Exception {
        return synthesizeToPcm48k(text, cfg, workspaceDir, null);
    }

    public short[] synthesizeToPcm48k(
            String text,
            TtsConfig cfg,
            Path workspaceDir,
            AtomicReference<Process> activeProcessSlot
    ) throws Exception {
        String safeText = prepareSpeechText(text, cfg);
        if (safeText.isEmpty()) return new short[0];
        String provider = cfg.normalizedProvider();
        return switch (provider) {
            case "http_openai" -> synthesizeHttpOpenAi(safeText, cfg);
            case "command" -> synthesizeCommand(safeText, cfg, workspaceDir, activeProcessSlot);
            default -> new short[0];
        };
    }

    public static String prepareSpeechText(String raw, TtsConfig cfg) {
        String safeText = sanitizeSpeechText(raw);
        if (safeText.isEmpty()) {
            return "";
        }
        if (cfg != null && cfg.normalizeNumerals && RussianNumeralNormalizer.shouldApply(safeText, cfg.voice)) {
            String normalized = RussianNumeralNormalizer.normalize(safeText);
            return sanitizeSpeechText(normalized);
        }
        return safeText;
    }

    public static String sanitizeSpeechText(String raw) {
        if (raw == null) return "";
        StringBuilder sb = new StringBuilder(Math.min(raw.length(), MAX_TEXT_CHARS));
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c == '\0' || (c < 0x20 && c != ' ' && c != '\t')) {
                sb.append(' ');
            } else {
                sb.append(c);
            }
        }
        String clean = sb.toString().replaceAll("\\s+", " ").trim();
        if (clean.length() > MAX_TEXT_CHARS) {
            clean = clean.substring(0, MAX_TEXT_CHARS).trim();
        }
        return clean;
    }

    static URI validateHttpUrl(String rawUrl) {
        return validateHttpUrl(rawUrl, false);
    }

    static URI validateHttpUrl(String rawUrl, boolean allowRemoteHttp) {
        if (rawUrl == null || rawUrl.isBlank()) {
            throw new IllegalArgumentException("TTS httpUrl cannot be blank");
        }
        URI uri = URI.create(rawUrl.trim());
        String scheme = uri.getScheme();
        if (scheme == null || (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme))) {
            throw new IllegalArgumentException("Unsupported TTS URL scheme (only http/https allowed): " + scheme);
        }
        if (uri.getRawUserInfo() != null || uri.getUserInfo() != null) {
            throw new IllegalArgumentException("TTS httpUrl must not contain userInfo credentials");
        }
        if (uri.getHost() == null || uri.getHost().isBlank()) {
            throw new IllegalArgumentException("TTS httpUrl must include a valid host");
        }
        if (!allowRemoteHttp && !TtsConfig.isLoopbackHost(uri.getHost())) {
            throw new IllegalArgumentException("Remote TTS httpUrl is disabled (localhost/loopback only unless allowRemoteHttp=true): " + uri.getHost());
        }
        return uri;
    }

    private short[] synthesizeHttpOpenAi(String text, TtsConfig cfg) throws Exception {
        URI uri = validateHttpUrl(cfg.httpUrl, cfg.allowRemoteHttp);
        JsonObject payload = new JsonObject();
        payload.addProperty("model", cfg.model != null && !cfg.model.isBlank() ? cfg.model : "piper");
        payload.addProperty("input", text);
        payload.addProperty("voice", cfg.voice != null && !cfg.voice.isBlank() ? cfg.voice : "default");
        payload.addProperty("response_format", "wav");
        payload.addProperty("speed", cfg.speed);

        HttpRequest.Builder reqBuilder = HttpRequest.newBuilder()
                .uri(uri)
                .timeout(Duration.ofSeconds(cfg.timeoutSec))
                .header("Content-Type", "application/json")
                .header("Accept", "audio/wav, audio/x-wav, application/octet-stream")
                .POST(HttpRequest.BodyPublishers.ofString(payload.toString(), StandardCharsets.UTF_8));

        String key = cfg.resolvedApiKey();
        if (!key.isEmpty()) {
            reqBuilder.header("Authorization", "Bearer " + key);
        }

        HttpResponse<InputStream> resp = httpClient.send(reqBuilder.build(), HttpResponse.BodyHandlers.ofInputStream());
        byte[] bodyBytes;
        try (InputStream bodyStream = resp.body()) {
            if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                byte[] errBytes = bodyStream != null ? readBoundedStream(bodyStream, MAX_STDERR_BYTES, null, true) : new byte[0];
                String errBody = new String(errBytes, StandardCharsets.UTF_8);
                if (errBody.length() > 240) errBody = errBody.substring(0, 240);
                throw new IllegalStateException("TTS HTTP " + resp.statusCode() + ": " + errBody);
            }
            AtomicBoolean overflow = new AtomicBoolean(false);
            bodyBytes = bodyStream != null ? readBoundedStream(bodyStream, MAX_AUDIO_BYTES, overflow, true) : new byte[0];
            if (overflow.get()) {
                throw new IllegalStateException("TTS HTTP response exceeded " + MAX_AUDIO_BYTES + " bytes limit");
            }
        }
        return WavAudioUtils.decodeWavToPcm48kMono(bodyBytes, cfg.volume);
    }

    private short[] synthesizeCommand(
            String text,
            TtsConfig cfg,
            Path workspaceDir,
            AtomicReference<Process> activeProcessSlot
    ) throws Exception {
        if (cfg.command == null || cfg.command.isEmpty()) {
            throw new IllegalStateException("TTS command list is empty");
        }
        boolean usedPlaceholder = false;
        List<String> cmdArgs = new ArrayList<>(cfg.command.size());
        for (String arg : cfg.command) {
            if (arg == null) continue;
            if (arg.contains("{text}")) {
                String replacement = ("{text}".equals(arg) && text.startsWith("-")) ? (" " + text) : text;
                cmdArgs.add(arg.replace("{text}", replacement));
                usedPlaceholder = true;
            } else {
                cmdArgs.add(arg);
            }
        }

        ProcessBuilder pb = new ProcessBuilder(cmdArgs);
        if (workspaceDir != null) {
            pb.directory(workspaceDir.toFile());
        }
        Process proc = pb.start();
        if (activeProcessSlot != null) {
            activeProcessSlot.set(proc);
        }

        try {
            // Drain stdout & stderr concurrently so large WAV outputs never deadlock OS pipes
            ByteArrayOutputStream stdoutBuf = new ByteArrayOutputStream(65536);
            ByteArrayOutputStream stderrBuf = new ByteArrayOutputStream(2048);
            AtomicBoolean stdoutOverflow = new AtomicBoolean(false);

            Thread outReader = Thread.ofPlatform().daemon(true).start(() ->
                    copyStreamBounded(proc.getInputStream(), stdoutBuf, MAX_AUDIO_BYTES, stdoutOverflow, proc, true));
            Thread errReader = Thread.ofPlatform().daemon(true).start(() ->
                    copyStreamBounded(proc.getErrorStream(), stderrBuf, MAX_STDERR_BYTES, null, null, false));

            try (OutputStream stdin = proc.getOutputStream()) {
                if (!usedPlaceholder) {
                    stdin.write(text.getBytes(StandardCharsets.UTF_8));
                    stdin.write('\n');
                    stdin.flush();
                }
            } catch (Exception ignored) {
            }

            boolean finished = proc.waitFor(cfg.timeoutSec, TimeUnit.SECONDS);
            if (!finished) {
                proc.destroyForcibly();
                throw new IllegalStateException("TTS command timed out after " + cfg.timeoutSec + "s");
            }
            outReader.join(2000L);
            errReader.join(2000L);

            if (stdoutOverflow.get()) {
                throw new IllegalStateException("TTS command stdout exceeded 16 MB limit");
            }

            int code = proc.exitValue();
            if (code != 0) {
                String err = stderrBuf.toString(StandardCharsets.UTF_8).trim();
                if (err.length() > 240) err = err.substring(0, 240);
                throw new IllegalStateException("TTS command exited with code " + code + (err.isEmpty() ? "" : ": " + err));
            }

            byte[] rawBytes = stdoutBuf.toByteArray();
            if (rawBytes.length == 0) {
                return new short[0];
            }

            String fmt = cfg.commandOutputFormat == null ? "wav" : cfg.commandOutputFormat.trim().toLowerCase(Locale.ROOT);
            if (fmt.startsWith("pcm16_")) {
                int rate = Integer.parseInt(fmt.substring("pcm16_".length()));
                return WavAudioUtils.resampleRawPcm16MonoTo48k(rawBytes, rate, cfg.volume);
            }
            return WavAudioUtils.decodeWavToPcm48kMono(rawBytes, cfg.volume);
        } finally {
            try {
                proc.descendants().forEach(ph -> {
                    try { ph.destroyForcibly(); } catch (Throwable ignored) {}
                });
            } catch (Throwable ignored) {
            }
            try {
                if (proc.isAlive()) {
                    proc.destroyForcibly();
                }
            } catch (Throwable ignored) {
            }
            closeQuietly(proc.getOutputStream());
            closeQuietly(proc.getInputStream());
            closeQuietly(proc.getErrorStream());
            if (activeProcessSlot != null) {
                activeProcessSlot.compareAndSet(proc, null);
            }
        }
    }

    private static void closeQuietly(AutoCloseable c) {
        if (c == null) return;
        try {
            c.close();
        } catch (Exception ignored) {
        }
    }

    private static byte[] readBoundedStream(InputStream in, int maxBytes, AtomicBoolean overflowFlag, boolean breakOnOverflow) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(Math.min(65536, maxBytes));
        copyStreamBounded(in, out, maxBytes, overflowFlag, null, breakOnOverflow);
        return out.toByteArray();
    }

    private static void copyStreamBounded(
            InputStream in,
            ByteArrayOutputStream out,
            int maxBytes,
            AtomicBoolean overflowFlag,
            Process destroyOnOverflow,
            boolean breakOnOverflow
    ) {
        byte[] buf = new byte[8192];
        int total = 0;
        try {
            int n;
            while ((n = in.read(buf)) >= 0) {
                if (n == 0) continue;
                int remaining = maxBytes - total;
                if (remaining <= 0) {
                    if (overflowFlag != null) {
                        overflowFlag.compareAndSet(false, true);
                    }
                    if (destroyOnOverflow != null) {
                        try { destroyOnOverflow.destroyForcibly(); } catch (Throwable ignored) {}
                    }
                    if (breakOnOverflow) break;
                    continue;
                }
                int toWrite = Math.min(n, remaining);
                out.write(buf, 0, toWrite);
                total += toWrite;
                if (toWrite < n) {
                    if (overflowFlag != null) {
                        overflowFlag.compareAndSet(false, true);
                    }
                    if (destroyOnOverflow != null) {
                        try { destroyOnOverflow.destroyForcibly(); } catch (Throwable ignored) {}
                    }
                    if (breakOnOverflow) break;
                }
            }
        } catch (Exception ignored) {
        }
    }
}
