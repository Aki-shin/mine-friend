package dev.minefriend.config;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import dev.minefriend.Constants;
import dev.minefriend.memory.AtomicFileStore;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;

public final class MineFriendConfig {
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    private String mcpHost = "127.0.0.1";
    private int mcpPort = 25580;
    private List<String> mcpAllowedOrigins = new ArrayList<>();
    private boolean requireAuthToken = false;
    private String serverAdminToken = "";
    private boolean allowSlashCommands = false;
    private String defaultGameMode = "survival";
    private String friendUsername = "";
    private String lastCompanionName = "";
    private boolean lastSlimArms = false;
    private boolean standaloneClientBot = false;
    private boolean disablePauseOnLostFocus = true;
    private boolean throttleBackgroundFps = true;
    private int backgroundFpsLimit = 2;
    private boolean showOverheadStatus = true;

    // Optional Simple Voice Chat proximity-hearing settings (active only when Simple Voice Chat mod is installed)
    private double voiceHearDistance = 48.0;
    private int voiceSilenceMs = 1200;
    private int voiceEchoTailMs = 650;
    private int maxUtteranceSec = 45;
    private boolean muteListenWhileSpeaking = true;

    // JS Brain settings
    private volatile boolean brainEnabled = true;
    private String brainProfile = "tabula_rasa";
    private String activeBehavior = "behaviors/kernel";
    private String activeParamsJson = "{}";
    private int autoRespawnAfterSec = 75;
    private boolean autoRejoinOnServerStart = false;
    private int mcpMaxWaitSec = 55;
    private int contextPressureBytes = 180_000;
    private int contextPressureWakeups = 40;

    private transient Path baseDir;

    public static MineFriendConfig load(Path gameDir) {
        Path base = gameDir.resolve("mine-friend");
        try {
            Files.createDirectories(base);
            Files.createDirectories(base.resolve("companions"));
            Files.createDirectories(base.resolve("motor"));
            Files.createDirectories(base.resolve("cognition"));
            Files.createDirectories(base.resolve("mechanics"));
            Files.createDirectories(base.resolve("skills"));
            Files.createDirectories(base.resolve("projects"));
            Files.createDirectories(base.resolve("behaviors"));
            Files.createDirectories(base.resolve("memory"));
            Files.createDirectories(base.resolve("skins"));
            Files.createDirectories(base.resolve("api"));
            Files.createDirectories(base.resolve("voice_buffer"));
            Files.createDirectories(base.resolve("queries"));
            Files.createDirectories(base.resolve("skill_packs"));
        } catch (IOException e) {
            Constants.LOG.error("Failed to create mine-friend workspace directories", e);
        }

        Path cfgFile = base.resolve("config.json");
        MineFriendConfig cfg = readConfigWithBackup(cfgFile, "mine-friend/config.json");
        if (cfg == null) {
            cfg = new MineFriendConfig();
        }
        cfg.baseDir = base;
        cfg.defaultGameMode = sanitizeGameMode(cfg.defaultGameMode);
        if (cfg.serverAdminToken == null || cfg.serverAdminToken.isBlank()) {
            byte[] rnd = new byte[16];
            new SecureRandom().nextBytes(rnd);
            cfg.serverAdminToken = HexFormat.of().formatHex(rnd);
        }
        cfg.saveSync();
        return cfg;
    }

    public static MineFriendConfig loadCompanion(Path companionDir, MineFriendConfig rootDefaults) {
        try {
            Files.createDirectories(companionDir);
            Files.createDirectories(companionDir.resolve("motor"));
            Files.createDirectories(companionDir.resolve("cognition"));
            Files.createDirectories(companionDir.resolve("mechanics"));
            Files.createDirectories(companionDir.resolve("skills"));
            Files.createDirectories(companionDir.resolve("projects"));
            Files.createDirectories(companionDir.resolve("behaviors"));
            Files.createDirectories(companionDir.resolve("memory"));
            Files.createDirectories(companionDir.resolve("api"));
            Files.createDirectories(companionDir.resolve("voice_buffer"));
            Files.createDirectories(companionDir.resolve("queries"));
        } catch (IOException e) {
            Constants.LOG.error("Failed to create companion workspace directories at {}", companionDir, e);
        }

        Path cfgFile = companionDir.resolve("config.json");
        MineFriendConfig cfg = readConfigWithBackup(cfgFile, companionDir.getFileName() + "/config.json");
        if (cfg == null) {
            cfg = new MineFriendConfig();
            if (rootDefaults != null) {
                cfg.mcpHost = rootDefaults.getMcpHost();
                cfg.mcpPort = rootDefaults.getMcpPort();
                cfg.mcpAllowedOrigins = new ArrayList<>(rootDefaults.getMcpAllowedOrigins());
                cfg.requireAuthToken = rootDefaults.isRequireAuthToken();
                cfg.allowSlashCommands = rootDefaults.isAllowSlashCommands();
                cfg.defaultGameMode = rootDefaults.getDefaultGameMode();
                cfg.friendUsername = rootDefaults.getFriendUsername();
                cfg.voiceHearDistance = rootDefaults.getVoiceHearDistance();
                cfg.voiceSilenceMs = rootDefaults.getVoiceSilenceMs();
                cfg.voiceEchoTailMs = rootDefaults.getVoiceEchoTailMs();
                cfg.maxUtteranceSec = rootDefaults.getMaxUtteranceSec();
                cfg.muteListenWhileSpeaking = rootDefaults.isMuteListenWhileSpeaking();
                cfg.showOverheadStatus = rootDefaults.isShowOverheadStatus();
                cfg.brainEnabled = rootDefaults.isBrainEnabled();
                cfg.brainProfile = rootDefaults.getBrainProfile();
                cfg.activeBehavior = rootDefaults.getActiveBehavior();
                cfg.autoRejoinOnServerStart = rootDefaults.isAutoRejoinOnServerStart();
                cfg.mcpMaxWaitSec = rootDefaults.getMcpMaxWaitSec();
                cfg.contextPressureBytes = rootDefaults.getContextPressureBytes();
                cfg.contextPressureWakeups = rootDefaults.getContextPressureWakeups();
            }
        }
        cfg.baseDir = companionDir;
        cfg.defaultGameMode = sanitizeGameMode(cfg.defaultGameMode);
        cfg.saveSync();
        return cfg;
    }

    public static boolean isLoopbackHost(String host) {
        if (host == null || host.isBlank()) return true;
        String h = host.trim().toLowerCase(Locale.ROOT);
        return "127.0.0.1".equals(h) || "localhost".equals(h) || "::1".equals(h) || "[::1]".equals(h);
    }

    private static MineFriendConfig readConfigWithBackup(Path cfgFile, String label) {
        String raw = AtomicFileStore.readStringWithBackupFallback(cfgFile, s -> {
            try {
                return GSON.fromJson(s, MineFriendConfig.class) != null;
            } catch (Exception e) {
                return false;
            }
        });
        if (raw == null) return null;
        try {
            return GSON.fromJson(raw, MineFriendConfig.class);
        } catch (Exception e) {
            Constants.LOG.warn("Failed to parse {}, using defaults", label, e);
            return null;
        }
    }

    public synchronized void save() {
        if (baseDir == null) return;
        Path cfgFile = baseDir.resolve("config.json");
        AtomicFileStore.writeUtf8Async(cfgFile, GSON.toJson(this) + "\n");
    }

    public synchronized void saveSync() {
        if (baseDir == null) return;
        Path cfgFile = baseDir.resolve("config.json");
        try {
            AtomicFileStore.writeUtf8Atomic(cfgFile, GSON.toJson(this) + "\n");
        } catch (IOException e) {
            Constants.LOG.warn("Failed to save mine-friend/config.json", e);
        }
    }

    public Path getBaseDir() { return baseDir; }
    public synchronized String getMcpHost() { return mcpHost; }
    public synchronized int getMcpPort() { return mcpPort; }

    public synchronized List<String> getMcpAllowedOrigins() {
        return mcpAllowedOrigins == null ? List.of() : List.copyOf(mcpAllowedOrigins);
    }

    public synchronized void setMcpAllowedOrigins(List<String> origins) {
        if (origins == null || origins.isEmpty()) {
            this.mcpAllowedOrigins = new ArrayList<>();
        } else {
            List<String> cleaned = new ArrayList<>();
            for (String o : origins) {
                if (o != null && !o.isBlank()) {
                    cleaned.add(o.trim());
                }
            }
            this.mcpAllowedOrigins = cleaned;
        }
        save();
    }

    public synchronized boolean isRequireAuthToken() { return requireAuthToken; }

    public synchronized void setRequireAuthToken(boolean requireAuthToken) {
        this.requireAuthToken = requireAuthToken;
        save();
    }

    public synchronized String getServerAdminToken() {
        return serverAdminToken == null ? "" : serverAdminToken.trim();
    }

    public synchronized void setServerAdminToken(String serverAdminToken) {
        this.serverAdminToken = serverAdminToken == null ? "" : serverAdminToken.trim();
        save();
    }

    public synchronized boolean isAllowSlashCommands() {
        return allowSlashCommands;
    }

    public synchronized void setAllowSlashCommands(boolean allowSlashCommands) {
        this.allowSlashCommands = allowSlashCommands;
        save();
    }

    public static String sanitizeGameMode(String raw) {
        if (raw == null || raw.isBlank()) return "survival";
        String m = raw.trim().toLowerCase(Locale.ROOT);
        return switch (m) {
            case "creative", "adventure", "survival" -> m;
            default -> "survival";
        };
    }

    public synchronized String getDefaultGameMode() {
        return sanitizeGameMode(defaultGameMode);
    }

    public synchronized void setDefaultGameMode(String mode) {
        this.defaultGameMode = sanitizeGameMode(mode);
        save();
    }

    public synchronized boolean isAuthEnforced() {
        return requireAuthToken || !isLoopbackHost(mcpHost);
    }

    public synchronized boolean isShowOverheadStatus() { return showOverheadStatus; }

    public synchronized void setShowOverheadStatus(boolean showOverheadStatus) {
        this.showOverheadStatus = showOverheadStatus;
        save();
    }

    public synchronized String getFriendUsername() {
        return friendUsername == null ? "" : friendUsername.trim();
    }

    public synchronized void setFriendUsername(String friendUsername) {
        this.friendUsername = friendUsername == null ? "" : friendUsername.trim();
        save();
    }

    public synchronized String getLastCompanionName() {
        return lastCompanionName == null ? "" : lastCompanionName.trim();
    }

    public synchronized void setLastIdentity(String name, boolean slimArms) {
        this.lastCompanionName = name == null ? "" : name.trim();
        this.lastSlimArms = slimArms;
        save();
    }

    public synchronized boolean isLastSlimArms() {
        return lastSlimArms;
    }

    public synchronized boolean isStandaloneClientBot() { return standaloneClientBot; }

    public synchronized void setStandaloneClientBot(boolean standaloneClientBot) {
        this.standaloneClientBot = standaloneClientBot;
        save();
    }

    public synchronized boolean isDisablePauseOnLostFocus() { return disablePauseOnLostFocus; }
    public synchronized boolean isThrottleBackgroundFps() { return throttleBackgroundFps; }

    public synchronized int getBackgroundFpsLimit() {
        return Math.max(1, Math.min(60, backgroundFpsLimit));
    }

    public synchronized void setBackgroundFpsLimit(int backgroundFpsLimit) {
        this.backgroundFpsLimit = Math.max(1, Math.min(60, backgroundFpsLimit));
        save();
    }

    public synchronized double getVoiceHearDistance() {
        return Math.max(4.0, Math.min(256.0, voiceHearDistance <= 0 ? 48.0 : voiceHearDistance));
    }

    public synchronized void setVoiceHearDistance(double voiceHearDistance) {
        this.voiceHearDistance = Math.max(4.0, Math.min(256.0, voiceHearDistance));
        save();
    }

    public synchronized int getVoiceSilenceMs() {
        return Math.max(250, Math.min(4000, voiceSilenceMs <= 0 ? 1200 : voiceSilenceMs));
    }

    public synchronized void setVoiceSilenceMs(int voiceSilenceMs) {
        this.voiceSilenceMs = Math.max(250, Math.min(4000, voiceSilenceMs));
        save();
    }

    public synchronized int getVoiceEchoTailMs() {
        return Math.max(100, Math.min(3000, voiceEchoTailMs <= 0 ? 650 : voiceEchoTailMs));
    }

    public synchronized void setVoiceEchoTailMs(int voiceEchoTailMs) {
        this.voiceEchoTailMs = Math.max(100, Math.min(3000, voiceEchoTailMs));
        save();
    }

    public synchronized int getMaxUtteranceSec() {
        return Math.max(3, Math.min(60, maxUtteranceSec <= 0 ? 45 : maxUtteranceSec));
    }

    public synchronized boolean isMuteListenWhileSpeaking() {
        return muteListenWhileSpeaking;
    }

    public synchronized void setMuteListenWhileSpeaking(boolean muteListenWhileSpeaking) {
        this.muteListenWhileSpeaking = muteListenWhileSpeaking;
        save();
    }

    public boolean isBrainEnabled() { return brainEnabled; }
    public synchronized void setBrainEnabled(boolean brainEnabled) {
        this.brainEnabled = brainEnabled;
        save();
    }

    public synchronized String getBrainProfile() {
        return brainProfile == null || brainProfile.isBlank() ? "tabula_rasa" : brainProfile.trim();
    }

    public synchronized void setBrainProfile(String brainProfile) {
        this.brainProfile = (brainProfile == null || brainProfile.isBlank()) ? "tabula_rasa" : brainProfile.trim();
        save();
    }

    public synchronized String getActiveBehavior() {
        return activeBehavior == null || activeBehavior.isBlank() ? "behaviors/kernel" : activeBehavior.trim();
    }

    public synchronized void setActiveBehavior(String activeBehavior) {
        this.activeBehavior = activeBehavior == null ? "" : activeBehavior.trim();
        save();
    }

    public synchronized String getActiveParamsJson() {
        return validatePersistedParamsJson(activeParamsJson);
    }

    public synchronized void setActiveParamsJson(String raw) {
        setActiveParamsJson(raw, true);
    }

    public synchronized void setActiveParamsJson(String raw, boolean asyncSave) {
        this.activeParamsJson = validatePersistedParamsJson(raw);
        if (asyncSave) {
            save();
        }
    }

    public synchronized int getAutoRespawnAfterSec() {
        return Math.max(0, Math.min(600, autoRespawnAfterSec));
    }

    public synchronized void setAutoRespawnAfterSec(int sec) {
        this.autoRespawnAfterSec = Math.max(0, Math.min(600, sec));
        save();
    }

    public synchronized boolean isAutoRejoinOnServerStart() {
        return autoRejoinOnServerStart;
    }

    public synchronized void setAutoRejoinOnServerStart(boolean autoRejoinOnServerStart) {
        this.autoRejoinOnServerStart = autoRejoinOnServerStart;
        save();
    }

    public synchronized int getMcpMaxWaitSec() {
        return mcpMaxWaitSec <= 0 ? 55 : Math.max(5, Math.min(300, mcpMaxWaitSec));
    }

    public synchronized void setMcpMaxWaitSec(int sec) {
        this.mcpMaxWaitSec = sec <= 0 ? 55 : Math.max(5, Math.min(300, sec));
        save();
    }

    public synchronized int getContextPressureBytes() {
        return contextPressureBytes <= 0 ? 180_000 : Math.max(32_768, Math.min(2_000_000, contextPressureBytes));
    }

    public synchronized void setContextPressureBytes(int bytes) {
        this.contextPressureBytes = bytes <= 0 ? 180_000 : Math.max(32_768, Math.min(2_000_000, bytes));
        save();
    }

    public synchronized int getContextPressureWakeups() {
        return contextPressureWakeups <= 0 ? 40 : Math.max(10, Math.min(500, contextPressureWakeups));
    }

    public synchronized void setContextPressureWakeups(int wakeups) {
        this.contextPressureWakeups = wakeups <= 0 ? 40 : Math.max(10, Math.min(500, wakeups));
        save();
    }

    private static String validatePersistedParamsJson(String raw) {
        if (raw == null || raw.isBlank()) return "{}";
        String trimmed = raw.trim();
        if (trimmed.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 4096) {
            return "{}";
        }
        try {
            com.google.gson.JsonElement el = com.google.gson.JsonParser.parseString(trimmed);
            if (el == null || !el.isJsonObject() || exceedsJsonDepth(el, 0, 8)) {
                return "{}";
            }
            return trimmed;
        } catch (Exception e) {
            return "{}";
        }
    }

    private static boolean exceedsJsonDepth(com.google.gson.JsonElement el, int depth, int maxDepth) {
        if (depth > maxDepth) return true;
        if (el == null || el.isJsonPrimitive() || el.isJsonNull()) return false;
        if (el.isJsonArray()) {
            for (com.google.gson.JsonElement child : el.getAsJsonArray()) {
                if (exceedsJsonDepth(child, depth + 1, maxDepth)) return true;
            }
        } else if (el.isJsonObject()) {
            for (var entry : el.getAsJsonObject().entrySet()) {
                if (exceedsJsonDepth(entry.getValue(), depth + 1, maxDepth)) return true;
            }
        }
        return false;
    }
}
