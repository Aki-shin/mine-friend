package dev.minefriend.server;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.minefriend.Constants;
import dev.minefriend.MineFriendRuntime;
import dev.minefriend.config.MineFriendConfig;
import dev.minefriend.memory.ModKnowledgeService;
import dev.minefriend.memory.WorldMapService;
import dev.minefriend.skin.SkinWorkshopService;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Display;
import net.minecraft.world.entity.EntityType;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;

/**
 * Multi-companion registry managing N simultaneous isolated {@link CompanionInstance}s
 * under {@code mine-friend/companions/<key>/}, plus zero-loss migration of legacy single-companion root workspaces.
 */
public final class ServerCompanionManager {
    private static final String MIGRATION_MARKER = ".migrated_v2";
    private static final String[] LEGACY_COPY_DIRS = {
            "memory", "skills", "projects", "behaviors", "mechanics", "motor", "cognition", "queries", "voice_buffer"
    };

    private volatile Path rootBaseDir;
    private volatile MineFriendConfig rootConfig;
    private volatile MineFriendRuntime runtime;
    private volatile WorldMapService sharedWorldMap;
    private volatile ModKnowledgeService sharedModKnowledge;

    private final ConcurrentHashMap<String, CompanionInstance> companions = new ConcurrentHashMap<>();
    private final Map<String, Integer> tickFailStreak = new ConcurrentHashMap<>();
    private final Map<String, Long> tickQuarantineUntilMs = new ConcurrentHashMap<>();
    private final Map<String, Integer> skippedBrainTicks = new ConcurrentHashMap<>();
    private final AtomicBoolean sweptOrphanDisplays = new AtomicBoolean(false);
    private final AtomicBoolean processedAutoRejoin = new AtomicBoolean(false);
    private int orphanSweepTicker = 0;
    private int roundRobinCursor = 0;
    private final Map<UUID, Boolean> lastSleepingByUuid = new HashMap<>();
    private final Map<UUID, Boolean> lastAliveByUuid = new HashMap<>();

    public synchronized void initialize(Path rootBaseDir, MineFriendConfig rootConfig, MineFriendRuntime runtime) {
        this.rootBaseDir = rootBaseDir;
        this.rootConfig = rootConfig;
        this.runtime = runtime;
        try {
            Files.createDirectories(rootBaseDir.resolve("companions"));
            Files.createDirectories(rootBaseDir.resolve("shared"));
        } catch (IOException e) {
            Constants.LOG.warn("Failed creating companions/shared directory", e);
        }
        this.sharedWorldMap = WorldMapService.forExactFile(rootBaseDir.resolve("shared").resolve("world_map.json"));
        this.sharedModKnowledge = ModKnowledgeService.forExactFile(rootBaseDir.resolve("shared").resolve("mod_knowledge.json"));
        migrateLegacyWorkspaceIfNeeded(rootBaseDir, rootConfig);
        preloadKnownSkinPreferences(rootBaseDir);
    }

    public WorldMapService getSharedWorldMap() {
        return sharedWorldMap;
    }

    public ModKnowledgeService getSharedModKnowledge() {
        return sharedModKnowledge;
    }

    /**
     * Copies legacy root v1.x data (`memory/`, `skills/`, `projects/`, scripts, `config.json`) into
     * `mine-friend/companions/<legacyName>/` once without deleting or modifying root files.
     */
    public static void migrateLegacyWorkspaceIfNeeded(Path rootDir, MineFriendConfig rootConfig) {
        if (rootDir == null) return;
        Path companionsDir = rootDir.resolve("companions");
        Path marker = companionsDir.resolve(MIGRATION_MARKER);
        if (Files.exists(marker)) {
            return;
        }

        boolean hasLegacyData = Files.exists(rootDir.resolve("memory/wm.json"))
                || Files.exists(rootDir.resolve("memory/ltm.json"))
                || Files.exists(rootDir.resolve("memory/memory.json"))
                || hasAnyJsFiles(rootDir.resolve("skills"))
                || hasAnyJsFiles(rootDir.resolve("projects"));

        try {
            Files.createDirectories(companionsDir);
            if (hasLegacyData) {
                String legacyName = (rootConfig != null && !rootConfig.getLastCompanionName().isBlank())
                        ? rootConfig.getLastCompanionName()
                        : "companion";
                String key = normalizeKey(legacyName);
                Path targetDir = companionsDir.resolve(key);
                Files.createDirectories(targetDir);

                for (String sub : LEGACY_COPY_DIRS) {
                    Path srcSub = rootDir.resolve(sub);
                    if (Files.isDirectory(srcSub)) {
                        copyDirectoryNonDestructive(srcSub, targetDir.resolve(sub));
                    }
                }

                MineFriendConfig compCfg = MineFriendConfig.loadCompanion(targetDir, rootConfig);
                compCfg.setLastIdentity(legacyName, rootConfig != null && rootConfig.isLastSlimArms());
                CompanionInstance.ensureAuthFile(targetDir, legacyName, null);
                Constants.LOG.info("Migrated legacy MineFriend workspace into companions/{} (zero data loss).", key);
            }
            Files.writeString(marker, "migrated_at=" + Instant.now() + "\n", StandardCharsets.UTF_8);
        } catch (Exception e) {
            Constants.LOG.warn("Legacy workspace migration into companions/ failed", e);
        }
    }

    private static void preloadKnownSkinPreferences(Path rootDir) {
        Path companionsDir = rootDir.resolve("companions");
        if (!Files.isDirectory(companionsDir)) return;
        try (Stream<Path> s = Files.list(companionsDir)) {
            for (Path sub : s.filter(Files::isDirectory).toList()) {
                Path cfgFile = sub.resolve("config.json");
                if (!Files.exists(cfgFile)) continue;
                try {
                    JsonObject obj = JsonParser.parseString(Files.readString(cfgFile, StandardCharsets.UTF_8)).getAsJsonObject();
                    String name = obj.has("lastCompanionName") && obj.get("lastCompanionName").isJsonPrimitive()
                            ? obj.get("lastCompanionName").getAsString() : "";
                    boolean slim = obj.has("lastSlimArms") && obj.get("lastSlimArms").getAsJsonPrimitive().isBoolean()
                            && obj.get("lastSlimArms").getAsBoolean();
                    if (!name.isBlank()) {
                        SkinWorkshopService.registerModelPreference(name, slim);
                    }
                } catch (Exception ignored) {
                }
            }
        } catch (IOException ignored) {
        }
    }

    private static boolean hasAnyJsFiles(Path dir) {
        if (!Files.isDirectory(dir)) return false;
        try (Stream<Path> s = Files.list(dir)) {
            return s.anyMatch(p -> p.getFileName().toString().endsWith(".js"));
        } catch (IOException e) {
            return false;
        }
    }

    private static void copyDirectoryNonDestructive(Path srcDir, Path dstDir) throws IOException {
        Files.createDirectories(dstDir);
        try (Stream<Path> walk = Files.walk(srcDir)) {
            for (Path src : walk.toList()) {
                Path rel = srcDir.relativize(src);
                Path dst = dstDir.resolve(rel);
                if (Files.isDirectory(src)) {
                    Files.createDirectories(dst);
                } else if (!Files.exists(dst)) {
                    if (dst.getParent() != null) Files.createDirectories(dst.getParent());
                    Files.copy(src, dst);
                }
            }
        }
    }

    public static String normalizeKey(String rawName) {
        if (rawName == null || rawName.isBlank()) {
            throw new IllegalArgumentException("Companion name cannot be blank.");
        }
        String clean = rawName.trim().toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9_-]+", "_");
        while (clean.startsWith("_")) clean = clean.substring(1);
        while (clean.endsWith("_")) clean = clean.substring(0, clean.length() - 1);
        if (clean.isEmpty()) {
            throw new IllegalArgumentException("Companion name must contain at least one ASCII letter or digit: '" + rawName + "'");
        }
        if (clean.length() > 16) {
            clean = clean.substring(0, 16);
        }
        if ("all".equals(clean)) {
            throw new IllegalArgumentException("Companion name 'all' is reserved.");
        }
        return clean;
    }

    public synchronized CompanionInstance getExistingCompanion(String rawNameOrKey) {
        if (rawNameOrKey == null || rawNameOrKey.isBlank()) return null;
        String trimmed = rawNameOrKey.trim();
        String key = normalizeKey(trimmed);
        String disp = trimmed.length() > 16 ? trimmed.substring(0, 16) : trimmed;
        CompanionInstance loaded = companions.get(key);
        if (loaded != null) return loaded;
        if (rootBaseDir == null) return null;
        Path dir = rootBaseDir.resolve("companions").resolve(key);
        if (!Files.isDirectory(dir)) {
            return null;
        }
        return companions.computeIfAbsent(key, k -> new CompanionInstance(k, disp, dir, rootConfig, runtime, null, sharedWorldMap));
    }

    public synchronized CompanionInstance getOrCreateCompanion(String chosenName, String optionalInitialToken) {
        return getOrCreateCompanion(chosenName, optionalInitialToken, null);
    }

    public synchronized CompanionInstance getOrCreateCompanion(
            String chosenName,
            String optionalInitialToken,
            String optionalBrainProfile
    ) {
        if (rootBaseDir == null) {
            throw new IllegalStateException("ServerCompanionManager is not initialized.");
        }
        if (chosenName == null || chosenName.isBlank()) {
            throw new IllegalArgumentException("Companion name is required.");
        }
        String trimmed = chosenName.trim();
        String disp = trimmed.length() > 16 ? trimmed.substring(0, 16) : trimmed;
        String key = normalizeKey(disp);
        Path dir = rootBaseDir.resolve("companions").resolve(key);
        return companions.computeIfAbsent(key, k -> new CompanionInstance(k, disp, dir, rootConfig, runtime, optionalInitialToken, sharedWorldMap, optionalBrainProfile));
    }

    public synchronized CompanionInstance resolveDefaultCompanionIfSingle() {
        List<CompanionInstance> joined = new ArrayList<>();
        for (CompanionInstance inst : companions.values()) {
            if (inst.isJoinedInSession()) joined.add(inst);
        }
        if (joined.size() == 1) {
            return joined.get(0);
        }
        if (joined.size() > 1) {
            return null;
        }
        Set<String> allKnown = new LinkedHashSet<>(companions.keySet());
        allKnown.addAll(listDiskKeys());
        if (allKnown.size() == 1) {
            return getExistingCompanion(allKnown.iterator().next());
        }
        return null;
    }

    private Set<String> listDiskKeys() {
        Set<String> keys = new LinkedHashSet<>();
        if (rootBaseDir == null) return keys;
        Path compRoot = rootBaseDir.resolve("companions");
        if (!Files.isDirectory(compRoot)) return keys;
        try (Stream<Path> s = Files.list(compRoot)) {
            s.filter(Files::isDirectory)
                    .map(p -> p.getFileName().toString())
                    .filter(name -> !name.startsWith("."))
                    .sorted()
                    .forEach(keys::add);
        } catch (IOException ignored) {
        }
        return keys;
    }

    public CompanionInstance findByEntityUuid(UUID uuid) {
        if (uuid == null) return null;
        for (CompanionInstance inst : companions.values()) {
            CompanionServerPlayer bot = inst.getCompanion();
            if (bot != null && uuid.equals(bot.getUUID())) {
                return inst;
            }
        }
        for (CompanionInstance inst : companions.values()) {
            if (inst.isAwaitingRespawn() && uuid.equals(inst.getStableIdentityUuid())) {
                return inst;
            }
        }
        return null;
    }

    public Collection<CompanionInstance> getLoadedCompanions() {
        return companions.values();
    }

    public boolean hasAnyLivingCompanion() {
        for (CompanionInstance inst : companions.values()) {
            if (inst.hasLivingCompanion()) return true;
        }
        return false;
    }

    public JsonArray listKnownCompanionSummaries() {
        Set<String> allKeys = new LinkedHashSet<>(listDiskKeys());
        allKeys.addAll(companions.keySet());

        JsonArray arr = new JsonArray();
        for (String key : allKeys) {
            CompanionInstance loaded = companions.get(key);
            JsonObject item = new JsonObject();
            item.addProperty("companion_key", key);
            if (loaded != null) {
                item.addProperty("display_name", loaded.getCurrentIdentityName());
                item.addProperty("loaded", true);
                item.addProperty("joined", loaded.isJoinedInSession());
                item.addProperty("alive", loaded.hasLivingCompanion());
                item.addProperty("awaiting_respawn", loaded.isAwaitingRespawn());
                item.addProperty("has_auth_token", !loaded.getAuthToken().isEmpty());
                item.addProperty("active_behavior", loaded.getJsBrain().getActiveBehaviorName());
                item.addProperty("active_branch", loaded.getJsBrain().getActiveBranchName());
            } else {
                Path dir = rootBaseDir != null ? rootBaseDir.resolve("companions").resolve(key) : null;
                String diskName = key;
                boolean hasToken = false;
                if (dir != null && Files.exists(dir.resolve("auth.json"))) {
                    hasToken = true;
                    try {
                        JsonObject a = JsonParser.parseString(Files.readString(dir.resolve("auth.json"), StandardCharsets.UTF_8)).getAsJsonObject();
                        if (a.has("displayName") && a.get("displayName").isJsonPrimitive()) {
                            String dn = a.get("displayName").getAsString();
                            if (!dn.isBlank()) diskName = dn;
                        }
                    } catch (Exception ignored) {
                    }
                }
                item.addProperty("display_name", diskName);
                item.addProperty("loaded", false);
                item.addProperty("joined", false);
                item.addProperty("alive", false);
                item.addProperty("awaiting_respawn", false);
                item.addProperty("has_auth_token", hasToken);
            }
            arr.add(item);
        }
        return arr;
    }

    public static ServerPlayer findHumanFriend(MinecraftServer server, MineFriendConfig config) {
        if (server == null) return null;
        String preferred = config != null ? config.getFriendUsername() : "";
        ServerPlayer fallback = null;
        for (ServerPlayer sp : server.getPlayerList().getPlayers()) {
            if (!dev.minefriend.world.PerceptionPolicy.isRealHumanPlayer(sp)) continue;
            if (!preferred.isEmpty() && preferred.equalsIgnoreCase(sp.getGameProfile().getName())) {
                return sp;
            }
            if (fallback == null) {
                fallback = sp;
            }
        }
        return fallback;
    }

    public void tickAll(MinecraftServer server, MineFriendRuntime rt) {
        if (server == null) return;
        orphanSweepTicker++;
        if (sweptOrphanDisplays.compareAndSet(false, true) || orphanSweepTicker >= 600) {
            orphanSweepTicker = 0;
            sweepOrphanOverheadDisplays(server);
        }
        if (processedAutoRejoin.compareAndSet(false, true)) {
            tryAutoRejoinCompanions(server);
        }
        checkSleepTransitions(server);
        checkPlayerDeathTransitions(server);
        long nowMs = System.currentTimeMillis();

        List<String> keys = new ArrayList<>(companions.keySet());
        java.util.Collections.sort(keys);
        int count = keys.size();
        if (count == 0) {
            return;
        }
        int startIdx = Math.floorMod(roundRobinCursor, count);
        roundRobinCursor = (startIdx + 1) % count;

        // 1. Always run lightweight lifecycle for every companion
        for (String key : keys) {
            CompanionInstance inst = companions.get(key);
            if (inst == null) continue;
            long quarantineUntil = tickQuarantineUntilMs.getOrDefault(key, 0L);
            if (quarantineUntil > nowMs) continue;
            try {
                inst.tickLifecycle(server, rt);
            } catch (Throwable t) {
                recordCompanionTickException(key, nowMs, t);
            }
        }

        // 2. Shared 16ms server tick budget for 20Hz JS brains (reduced to 8ms if server MSPT > 40)
        long totalBudgetMs = server.getCurrentSmoothedTickTime() > 40.0f ? 8L : 16L;
        long totalBudgetNs = totalBudgetMs * 1_000_000L;
        long totalDeadlineNs = System.nanoTime() + totalBudgetNs;
        int coldStartsThisTick = 0;

        for (int offset = 0; offset < count; offset++) {
            String key = keys.get((startIdx + offset) % count);
            CompanionInstance inst = companions.get(key);
            if (inst == null) continue;
            long quarantineUntil = tickQuarantineUntilMs.getOrDefault(key, 0L);
            if (quarantineUntil > nowMs) continue;
            if (!inst.hasLivingCompanion()) continue;
            CompanionServerPlayer bot = inst.getCompanion();
            if (bot == null) continue;

            boolean needsCold = inst.getJsBrain().needsColdStartTick();
            if (needsCold && coldStartsThisTick >= 1) {
                int skips = skippedBrainTicks.getOrDefault(key, 0) + 1;
                skippedBrainTicks.put(key, skips);
                if (skips >= 3) {
                    bot.clearMovementControls();
                }
                continue;
            }
            long remainingNs = totalDeadlineNs - System.nanoTime();
            if (!needsCold && remainingNs < 3_000_000L) {
                int skips = skippedBrainTicks.getOrDefault(key, 0) + 1;
                skippedBrainTicks.put(key, skips);
                if (skips >= 3) {
                    bot.clearMovementControls();
                }
                continue;
            }
            if (needsCold) {
                coldStartsThisTick++;
                remainingNs = Math.max(remainingNs, 25_000_000L);
            }
            skippedBrainTicks.remove(key);
            boolean priorBurned = (totalBudgetNs - remainingNs) > 1_000_000L;
            boolean isTruncatedSlice = (!needsCold && count > 1 && priorBurned && remainingNs < 12_000_000L);

            boolean beganTick = false;
            try {
                ServerPlayer human = findHumanFriend(server, inst.getConfig());
                inst.getHardwareBridge().setListeningNow(inst.isListeningNow());
                inst.getHardwareBridge().beginServerTick(bot, human);
                beganTick = true;
                inst.getJsBrain().tick(inst.getHardwareBridge(), remainingNs, isTruncatedSlice);
                tickFailStreak.remove(key);
                tickQuarantineUntilMs.remove(key);
            } catch (Throwable t) {
                recordCompanionTickException(key, nowMs, t);
            } finally {
                if (beganTick) {
                    try {
                        inst.getHardwareBridge().endTick();
                    } catch (Throwable ignored) {
                    }
                }
            }
        }
    }

    private void recordCompanionTickException(String key, long nowMs, Throwable t) {
        int streak = tickFailStreak.getOrDefault(key, 0) + 1;
        tickFailStreak.put(key, streak);
        if (streak >= 5) {
            tickQuarantineUntilMs.put(key, nowMs + 5_000L);
            tickFailStreak.put(key, 0);
            Constants.LOG.error("Quarantining companion '{}' tick for 5s after 5 consecutive exceptions", key, t);
        } else {
            Constants.LOG.warn("Companion '{}' tick failed (streak {}): {}", key, streak, t.toString());
        }
    }

    private void checkPlayerDeathTransitions(MinecraftServer server) {
        List<ServerPlayer> online = server.getPlayerList().getPlayers();
        Set<UUID> seen = new LinkedHashSet<>();
        for (ServerPlayer sp : online) {
            if (sp instanceof CompanionServerPlayer) continue;
            UUID id = sp.getUUID();
            seen.add(id);
            boolean aliveNow = sp.isAlive() && !sp.isDeadOrDying();
            Boolean prevAlive = lastAliveByUuid.put(id, aliveNow);
            if (Boolean.TRUE.equals(prevAlive) && !aliveNow) {
                String victimName = sp.getGameProfile().getName();
                String dim = sp.serverLevel().dimension().location().toString();
                for (CompanionInstance inst : companions.values()) {
                    if (!inst.isJoinedInSession()) continue;
                    ServerPlayer resolvedFriend = findHumanFriend(server, inst.getConfig());
                    if (resolvedFriend == null || !resolvedFriend.getUUID().equals(id)) continue;
                    CompanionServerPlayer bot = inst.getCompanion();
                    boolean visible = bot != null && !bot.isRemoved()
                            && bot.serverLevel() == sp.serverLevel()
                            && dev.minefriend.world.WorldSnapshotService.isFriendVisible(bot.serverLevel(), bot, sp);
                    JsonObject d = new JsonObject();
                    d.addProperty("friend_name", victimName);
                    d.addProperty("visible", visible);
                    if (visible) {
                        d.addProperty("dimension", dim);
                        d.addProperty("x", Math.round(sp.getX() * 10.0) / 10.0);
                        d.addProperty("y", Math.round(sp.getY() * 10.0) / 10.0);
                        d.addProperty("z", Math.round(sp.getZ() * 10.0) / 10.0);
                    }
                    inst.getEventBus().publish("friend_died", victimName + " died", d);
                }
            }
        }
        lastAliveByUuid.keySet().retainAll(seen);
    }

    private void checkSleepTransitions(MinecraftServer server) {
        List<ServerPlayer> online = server.getPlayerList().getPlayers();
        Set<UUID> aliveSet = new LinkedHashSet<>();
        for (ServerPlayer sp : online) {
            UUID id = sp.getUUID();
            aliveSet.add(id);
            boolean nowSleeping = sp.isSleeping();
            Boolean prev = lastSleepingByUuid.put(id, nowSleeping);
            if ((prev == null || !prev) && nowSleeping) {
                String sleeperName = sp.getGameProfile().getName();
                String sleeperType = (sp instanceof CompanionServerPlayer) ? "bot" : "human";
                String dim = sp.serverLevel().dimension().location().toString();
                long dayTicks = sp.serverLevel().getDayTime() % 24000L;

                for (CompanionInstance inst : companions.values()) {
                    if (!inst.hasLivingCompanion()) continue;
                    CompanionServerPlayer bot = inst.getCompanion();
                    if (bot == null || bot.getUUID().equals(id) || bot.isSleeping()) continue;
                    if (bot.serverLevel() != sp.serverLevel()) continue;
                    if (sp.isSpectator() || sp.isInvisibleTo(bot)) continue;

                    boolean visible = dev.minefriend.world.WorldSnapshotService.isFriendVisible(bot.serverLevel(), bot, sp);
                    JsonObject d = new JsonObject();
                    d.addProperty("sleeper", sleeperName);
                    d.addProperty("sleeper_type", sleeperType);
                    d.addProperty("dimension", dim);
                    d.addProperty("visible", visible);
                    if (visible) {
                        d.addProperty("x", Math.round(sp.getX() * 10.0) / 10.0);
                        d.addProperty("y", Math.round(sp.getY() * 10.0) / 10.0);
                        d.addProperty("z", Math.round(sp.getZ() * 10.0) / 10.0);
                    }
                    d.addProperty("day_time_ticks", dayTicks);
                    inst.getEventBus().publish("peer_sleeping", sleeperName + " went to sleep", d);
                }
            }
        }
        lastSleepingByUuid.keySet().retainAll(aliveSet);
    }

    private void sweepOrphanOverheadDisplays(MinecraftServer server) {
        try {
            for (ServerLevel level : server.getAllLevels()) {
                List<? extends Display.TextDisplay> tagged = level.getEntities(
                        EntityType.TEXT_DISPLAY,
                        d -> d.getTags().contains(CompanionInstance.OVERHEAD_TAG)
                );
                for (Display.TextDisplay disp : tagged) {
                    boolean owned = false;
                    for (CompanionInstance inst : companions.values()) {
                        if (inst.ownsOverheadEntity(disp)) {
                            owned = true;
                            break;
                        }
                    }
                    if (!owned) {
                        disp.discard();
                    }
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private void tryAutoRejoinCompanions(MinecraftServer server) {
        if (server == null || rootBaseDir == null) return;
        Set<String> claimedNames = new LinkedHashSet<>();
        for (String key : listDiskKeys()) {
            Path cfgFile = rootBaseDir.resolve("companions").resolve(key).resolve("config.json");
            String raw = dev.minefriend.memory.AtomicFileStore.readStringWithBackupFallback(cfgFile, s -> {
                try {
                    return JsonParser.parseString(s).isJsonObject();
                } catch (Exception e) {
                    return false;
                }
            });
            if (raw == null) continue;
            try {
                JsonObject obj = JsonParser.parseString(raw).getAsJsonObject();
                boolean wantRejoin = obj.has("autoRejoinOnServerStart")
                        && obj.get("autoRejoinOnServerStart").isJsonPrimitive()
                        && obj.get("autoRejoinOnServerStart").getAsBoolean();
                String lastName = obj.has("lastCompanionName") && obj.get("lastCompanionName").isJsonPrimitive()
                        ? obj.get("lastCompanionName").getAsString().trim() : "";
                if (!wantRejoin || lastName.isEmpty()) continue;
                String lowerName = lastName.toLowerCase(Locale.ROOT);
                if (!claimedNames.add(lowerName)) {
                    Constants.LOG.warn("Skipping duplicate auto-rejoin name '{}' for companion '{}'.", lastName, key);
                    continue;
                }
                CompanionInstance inst = getExistingCompanion(key);
                if (inst == null || inst.isJoinedInSession()) continue;
                inst.joinWorld(server, lastName, inst.getConfig().isLastSlimArms(), null);
                Constants.LOG.info("Auto-rejoined companion '{}' on server start.", lastName);
            } catch (Throwable t) {
                Constants.LOG.warn("Auto-rejoin failed for companion '{}': {}", key, t.toString());
            }
        }
    }

    public synchronized void onServerStopping() {
        sweptOrphanDisplays.set(false);
        processedAutoRejoin.set(false);
        orphanSweepTicker = 0;
        lastSleepingByUuid.clear();
        lastAliveByUuid.clear();
        skippedBrainTicks.clear();
        for (CompanionInstance inst : companions.values()) {
            inst.onServerStopping();
        }
        if (sharedWorldMap != null) {
            sharedWorldMap.flush();
        }
        if (sharedModKnowledge != null) {
            sharedModKnowledge.flush();
        }
    }

    public synchronized void shutdownAll() {
        sweptOrphanDisplays.set(false);
        processedAutoRejoin.set(false);
        orphanSweepTicker = 0;
        lastSleepingByUuid.clear();
        lastAliveByUuid.clear();
        skippedBrainTicks.clear();
        for (CompanionInstance inst : companions.values()) {
            inst.shutdown();
        }
        if (sharedWorldMap != null) {
            sharedWorldMap.flush();
        }
        if (sharedModKnowledge != null) {
            sharedModKnowledge.flush();
        }
        companions.clear();
    }
}
