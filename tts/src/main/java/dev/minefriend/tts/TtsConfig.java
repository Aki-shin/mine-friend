package dev.minefriend.tts;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Hot-reloadable TTS configuration stored at shared {@code mine-friend/tts/config.json}
 * with optional per-companion overlay override at {@code mine-friend/companions/<key>/tts/config.json}.
 */
public final class TtsConfig {
    private static final Logger LOG = LoggerFactory.getLogger("minefriend_tts");
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    public static final long MAX_CONFIG_BYTES = 64L * 1024L;

    public String provider = "off"; // "off" | "command" | "http_openai"
    public String httpUrl = "http://127.0.0.1:8880/v1/audio/speech";
    public boolean allowRemoteHttp = false;
    public String apiKey = "";      // literal key or "env:MINEFRIEND_TTS_*" (arbitrary env requires allowRemoteHttp=true)
    public String model = "piper";
    public String voice = "default";
    public double speed = 1.0;

    public List<String> command = new ArrayList<>();
    public String commandOutputFormat = "wav"; // "wav" | "pcm16_16000" | "pcm16_22050" | "pcm16_24000" | "pcm16_48000"

    public float distance = 48.0f;
    public float volume = 1.0f;
    public boolean interruptOnNewSpeech = false;
    public boolean normalizeNumerals = true;
    public int timeoutSec = 20;

    public String normalizedProvider() {
        return provider == null ? "off" : provider.trim().toLowerCase(Locale.ROOT);
    }

    public String resolvedApiKey() {
        if (apiKey == null || apiKey.isBlank()) return "";
        String trimmed = apiKey.trim();
        if (trimmed.startsWith("env:")) {
            String envName = trimmed.substring(4).trim();
            if (envName.isEmpty()) return "";
            if (!allowRemoteHttp && !envName.startsWith("MINEFRIEND_TTS_")) {
                LOG.warn("Ignoring env var '{}' in TTS apiKey: only MINEFRIEND_TTS_* allowed unless allowRemoteHttp=true", envName);
                return "";
            }
            String envVal = System.getenv(envName);
            return envVal != null ? envVal.trim() : "";
        }
        return trimmed;
    }

    public static boolean isLoopbackHost(String rawHost) {
        if (rawHost == null || rawHost.isBlank()) return false;
        String h = rawHost.trim().toLowerCase(Locale.ROOT);
        if (h.startsWith("[") && h.endsWith("]") && h.length() >= 2) {
            h = h.substring(1, h.length() - 1);
        }
        if ("localhost".equals(h) || "127.0.0.1".equals(h) || "::1".equals(h) || "0:0:0:0:0:0:0:1".equals(h)) {
            return true;
        }
        try {
            InetAddress addr = InetAddress.getByName(h);
            return addr.isLoopbackAddress();
        } catch (Exception ignored) {
            return false;
        }
    }

    public boolean isConfiguredAndEnabled() {
        String p = normalizedProvider();
        if ("http_openai".equals(p)) {
            return httpUrl != null && !httpUrl.isBlank();
        }
        if ("command".equals(p)) {
            return command != null && !command.isEmpty() && command.get(0) != null && !command.get(0).isBlank();
        }
        return false;
    }

    public static Path configPath(Path workspaceDir) {
        return workspaceDir.resolve("tts").resolve("config.json");
    }

    public static Path resolveSharedConfigPath(Path workspaceDir) {
        if (workspaceDir == null) return null;
        Path norm = workspaceDir.toAbsolutePath().normalize();
        Path parent = norm.getParent();
        if (parent != null && parent.getFileName() != null
                && "companions".equals(parent.getFileName().toString())
                && parent.getParent() != null) {
            return configPath(parent.getParent());
        }
        return null;
    }

    /**
     * Resolves companion override {@code companions/<key>/tts/config.json} first; if absent,
     * falls back cleanly to shared root {@code mine-friend/tts/config.json} without creating a blank override file.
     */
    public static Path resolveEffectiveConfigPath(Path workspaceDir) {
        Path direct = configPath(workspaceDir);
        if (Files.exists(direct)) {
            return direct;
        }
        Path shared = resolveSharedConfigPath(workspaceDir);
        if (shared != null && Files.exists(shared)) {
            return shared;
        }
        return direct;
    }

    public static Path resolveCommandBaseDir(Path workspaceDir) {
        if (workspaceDir == null) return null;
        Path direct = configPath(workspaceDir);
        Path shared = resolveSharedConfigPath(workspaceDir);
        JsonObject directObj = Files.isRegularFile(direct) ? readConfigObjectBounded(direct) : null;
        if (directObj != null && directObj.has("command") && directObj.get("command").isJsonArray()
                && !directObj.getAsJsonArray("command").isEmpty()) {
            return workspaceDir.toAbsolutePath().normalize();
        }
        if (shared != null && Files.isRegularFile(shared) && shared.getParent() != null && shared.getParent().getParent() != null) {
            return shared.getParent().getParent().toAbsolutePath().normalize();
        }
        return workspaceDir.toAbsolutePath().normalize();
    }

    public static void ensureDefaultsUnpacked(Path workspaceDir) {
        if (workspaceDir == null) return;
        Path ttsDir = workspaceDir.resolve("tts");
        try {
            Files.createDirectories(ttsDir);
            Path cfgFile = ttsDir.resolve("config.json");
            if (!Files.exists(cfgFile)) {
                TtsConfig defaults = new TtsConfig();
                Files.writeString(cfgFile, GSON.toJson(defaults) + "\n", StandardCharsets.UTF_8);
            }
            Path readme = ttsDir.resolve("README.md");
            if (!Files.exists(readme)) {
                Files.writeString(readme, DEFAULT_README, StandardCharsets.UTF_8);
            }
        } catch (IOException e) {
            LOG.warn("Failed unpacking mine-friend/tts defaults", e);
        }
    }

    public static TtsConfig loadOrDefault(Path workspaceDir) {
        if (workspaceDir == null) return new TtsConfig();
        Path direct = configPath(workspaceDir);
        Path shared = resolveSharedConfigPath(workspaceDir);

        JsonObject sharedObj = (shared != null && Files.isRegularFile(shared)) ? readConfigObjectBounded(shared) : null;
        JsonObject directObj = Files.isRegularFile(direct) ? readConfigObjectBounded(direct) : null;

        JsonObject merged = null;
        if (sharedObj != null && directObj != null) {
            merged = sharedObj.deepCopy();
            for (Map.Entry<String, JsonElement> entry : directObj.entrySet()) {
                merged.add(entry.getKey(), entry.getValue().deepCopy());
            }
        } else if (directObj != null) {
            merged = directObj;
        } else if (sharedObj != null) {
            merged = sharedObj;
        }

        if (merged != null) {
            try {
                TtsConfig loaded = GSON.fromJson(merged, TtsConfig.class);
                if (loaded != null) {
                    return clampFields(loaded);
                }
            } catch (Exception e) {
                LOG.warn("Failed deserializing merged TTS config for {}: {}", workspaceDir, e.getMessage());
            }
        }
        return new TtsConfig();
    }

    private static JsonObject readConfigObjectBounded(Path cfgFile) {
        try {
            long size = Files.size(cfgFile);
            if (size > MAX_CONFIG_BYTES) {
                LOG.warn("Ignoring {} because size ({} bytes) exceeds 64 KB limit", cfgFile, size);
                return null;
            }
            String raw = Files.readString(cfgFile, StandardCharsets.UTF_8);
            JsonElement parsed = JsonParser.parseString(raw);
            return parsed != null && parsed.isJsonObject() ? parsed.getAsJsonObject() : null;
        } catch (Exception e) {
            LOG.warn("Failed parsing {}: {}", cfgFile, e.getMessage());
            return null;
        }
    }

    private static TtsConfig clampFields(TtsConfig loaded) {
        if (loaded.command == null) loaded.command = new ArrayList<>();
        loaded.distance = Math.max(4.0f, Math.min(256.0f, loaded.distance <= 0 ? 48.0f : loaded.distance));
        loaded.volume = Math.max(0.05f, Math.min(3.0f, loaded.volume <= 0 ? 1.0f : loaded.volume));
        loaded.speed = Math.max(0.5, Math.min(2.0, loaded.speed <= 0 ? 1.0 : loaded.speed));
        loaded.timeoutSec = Math.max(3, Math.min(60, loaded.timeoutSec <= 0 ? 20 : loaded.timeoutSec));
        return loaded;
    }

    private static final String DEFAULT_README = """
            # MineFriend TTS Addon (`mine-friend/tts/config.json`)

            This separate addon mod lets companions speak in 3D via **Simple Voice Chat** (`voice_text` in `send_chat_and_gesture`).
            Changes to `config.json` reload automatically on the fly — no Minecraft restart needed!

            Per-companion voice override: create `mine-friend/companions/<nick>/tts/config.json` to give a specific companion its own voice/provider, or leave it absent to inherit shared `mine-friend/tts/config.json`.

            ## Option 1: Local Piper CLI (Fast, Offline, Russian supported)
            ```json
            {
              "provider": "command",
              "voice": "ru_RU-ruslan-medium",
              "command": [
                "C:/Games/minefriend-tts-piper/piper/piper.exe",
                "--model", "C:/Games/minefriend-tts-piper/voices/ru_RU-ruslan-medium.onnx",
                "--espeak_data", "C:/Games/minefriend-tts-piper/piper/espeak-ng-data",
                "--output-raw"
              ],
              "commandOutputFormat": "pcm16_22050",
              "distance": 48.0,
              "volume": 1.15
            }
            ```

            ## Option 2: Local HTTP TTS Server (OpenedAI-Speech, Silero-API, AllTalk, Kokoro-FastAPI on localhost)
            ```json
            {
              "provider": "http_openai",
              "httpUrl": "http://127.0.0.1:8880/v1/audio/speech",
              "allowRemoteHttp": false,
              "apiKey": "env:MINEFRIEND_TTS_API_KEY",
              "model": "kokoro",
              "voice": "af_heart",
              "speed": 1.0,
              "distance": 48.0,
              "volume": 1.0
            }
            ```

            ## Option 3: Custom Python/CLI Script (e.g. Edge-TTS / Silero)
            Receives UTF-8 text on `stdin` (or `{text}` arg placeholder) and outputs standard PCM `WAV` bytes to `stdout`:
            ```json
            {
              "provider": "command",
              "command": ["python", "tts/my_tts.py"],
              "commandOutputFormat": "wav"
            }
            ```
            """;
}
