package dev.minefriend.brain;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.minefriend.Constants;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Unpacks and safely upgrades the minimal zero-hardcode Tabula Rasa JS execution kernel
 * ({@code api/minefriend.d.ts}, {@code behaviors/kernel.js}, {@code cognition/pipeline.js}),
 * and optionally installs named Skill Packs (e.g. {@code vanilla-survival}) without overwriting
 * agent/user customizations tracked via SHA-256 in {@code .core_manifest.json}.
 */
public final class DefaultBrainLibrary {

    public static final String MANIFEST_FILE = ".core_manifest.json";
    public static final String MANIFEST_VERSION = "3.9.0";
    private static final Gson PRETTY_GSON = new GsonBuilder().setPrettyPrinting().create();

    public record ManifestState(
            String version,
            Set<String> installedPacks,
            List<String> cognitionHooks,
            Map<String, String> fileHashes
    ) {}

    private record CachedManifest(long mtimeMs, ManifestState state) {}
    private static final Map<Path, CachedManifest> MANIFEST_CACHE = new ConcurrentHashMap<>();

    private static final List<String> WORKSPACE_DIRS = List.of(
            "api", "motor", "cognition", "mechanics", "skills", "queries", "projects", "behaviors"
    );

    private static final List<String> BUNDLED_KERNEL_FILES = List.of(
            "api/minefriend.d.ts",
            "behaviors/kernel.js",
            "behaviors/body_reflexes.js",
            "cognition/pipeline.js"
    );

    private static final Set<String> PROTECTED_CORE_FILES_LOWER = Set.of(
            "behaviors/kernel.js",
            "api/minefriend.d.ts"
    );

    private DefaultBrainLibrary() {}

    /**
     * Returns true for immutable core files that neither MCP scripts nor external packs may overwrite.
     * Keeps {@code behaviors/body_reflexes.js} and {@code cognition/pipeline.js} customizable.
     */
    public static boolean isProtectedCoreRelPath(String rawRelPath) {
        if (rawRelPath == null || rawRelPath.isBlank()) {
            return false;
        }
        String norm = rawRelPath.trim().replace('\\', '/');
        while (norm.startsWith("/")) norm = norm.substring(1);
        // Normalize internal ".", "..", and empty segments cleanly (blocks behaviors/./kernel.js, behaviors/sub/../kernel.js, behaviors//kernel.js).
        String normalized;
        try {
            normalized = Path.of(norm).normalize().toString().replace('\\', '/');
        } catch (Exception e) {
            return false;
        }
        while (normalized.startsWith("./")) normalized = normalized.substring(2);
        while (normalized.startsWith("/")) normalized = normalized.substring(1);
        String lower = normalized.toLowerCase(Locale.ROOT);
        if (PROTECTED_CORE_FILES_LOWER.contains(lower)) {
            return true;
        }
        if (!lower.endsWith(".js") && !lower.endsWith(".ts")) {
            return PROTECTED_CORE_FILES_LOWER.contains(lower + ".js");
        }
        return false;
    }

    public static void assertNoSymlinkEscape(Path baseDir, Path target) {
        Path normBase = baseDir.toAbsolutePath().normalize();
        Path normTarget = target.toAbsolutePath().normalize();
        if (!normTarget.startsWith(normBase)) {
            throw new SecurityException("Path escapes workspace: " + normTarget);
        }
        Path cur = normBase;
        Path rel = normBase.relativize(normTarget);
        for (int i = 0; i < rel.getNameCount(); i++) {
            cur = cur.resolve(rel.getName(i));
            if (Files.isSymbolicLink(cur)) {
                throw new SecurityException("Refusing to traverse symlinked path: " + cur);
            }
        }
    }

    public static List<String> detectDivergedCoreFiles(Path baseDir) {
        if (baseDir == null) return List.of();
        List<String> diverged = new ArrayList<>();
        for (String relPath : List.of("behaviors/kernel.js", "api/minefriend.d.ts")) {
            try {
                Path target = baseDir.resolve(relPath);
                if (!Files.isRegularFile(target) || Files.isSymbolicLink(target)) {
                    diverged.add(relPath);
                    continue;
                }
                String bundled = readBundledResource(relPath);
                String disk = Files.readString(target, StandardCharsets.UTF_8);
                if (!sha256Normalized(disk).equals(sha256Normalized(bundled))) {
                    diverged.add(relPath);
                }
            } catch (IOException e) {
                diverged.add(relPath);
            }
        }
        return diverged;
    }

    public static JsonObject syncProtectedCoreFiles(Path baseDir) throws IOException {
        ensureWorkspaceDirectories(baseDir);
        ManifestState prev = readManifestState(baseDir);
        Map<String, String> nextHashes = new LinkedHashMap<>(prev.fileHashes());
        JsonArray synced = new JsonArray();
        JsonArray unchanged = new JsonArray();
        JsonArray backups = new JsonArray();
        Path normBase = baseDir.toAbsolutePath().normalize();

        for (String relPath : List.of("behaviors/kernel.js", "api/minefriend.d.ts")) {
            Path target = normBase.resolve(relPath).normalize();
            assertNoSymlinkEscape(normBase, target);
            Path backup = target.resolveSibling(target.getFileName().toString() + ".custom.bak");
            assertNoSymlinkEscape(normBase, backup);

            String bundled = readBundledResource(relPath);
            String bundledHash = sha256Normalized(bundled);
            if (Files.isRegularFile(target)) {
                String disk = Files.readString(target, StandardCharsets.UTF_8);
                String diskHash = sha256Normalized(disk);
                if (diskHash.equals(bundledHash)) {
                    nextHashes.put(relPath, bundledHash);
                    unchanged.add(relPath);
                    continue;
                }
                if (!Files.exists(backup)) {
                    Files.copy(target, backup, StandardCopyOption.REPLACE_EXISTING);
                    backups.add(relPath + ".custom.bak");
                }
            }
            if (target.getParent() != null) {
                Files.createDirectories(target.getParent());
            }
            dev.minefriend.memory.AtomicFileStore.writeUtf8Atomic(target, bundled);
            nextHashes.put(relPath, bundledHash);
            synced.add(relPath);
        }

        writeManifestState(baseDir, MANIFEST_VERSION, prev.installedPacks(), prev.cognitionHooks(), nextHashes);
        JsonObject out = new JsonObject();
        out.addProperty("ok", true);
        out.add("synced", synced);
        out.add("unchanged", unchanged);
        out.add("backups", backups);
        out.addProperty("manifest_version", MANIFEST_VERSION);
        return out;
    }

    public static List<String> getBundledKernelPaths() {
        return BUNDLED_KERNEL_FILES;
    }

    public static List<String> getBundledRelativePaths() {
        return BUNDLED_KERNEL_FILES;
    }

    public static List<String> getBundledVanillaPackPaths() {
        return SkillPackService.getBundledVanillaPackFilePaths();
    }

    public static String readBundledResource(String relPath) throws IOException {
        return readClasspathResource("/default_brain/" + relPath);
    }

    public static String readClasspathResource(String resourcePath) throws IOException {
        try (InputStream in = DefaultBrainLibrary.class.getResourceAsStream(resourcePath)) {
            if (in == null) {
                throw new IOException("Missing bundled resource: " + resourcePath);
            }
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    public static void ensureUnpacked(Path baseDir) {
        String detected = Files.exists(baseDir.resolve("behaviors/universal_agent.js"))
                ? "vanilla-survival"
                : "tabula_rasa";
        ensureUnpacked(baseDir, detected, null);
    }

    public static void ensureUnpacked(Path baseDir, String brainProfile, Path externalPacksRoot) {
        ensureUnpacked(baseDir, brainProfile, externalPacksRoot, null);
    }

    public static void ensureUnpacked(
            Path baseDir,
            String brainProfile,
            Path externalPacksRoot,
            dev.minefriend.memory.ModKnowledgeService knowledgeOrNull
    ) {
        try {
            ensureWorkspaceDirectories(baseDir);

            ManifestState prev = readManifestState(baseDir);
            Map<String, String> nextHashes = new LinkedHashMap<>(prev.fileHashes());
            Set<String> installedPacks = new LinkedHashSet<>(prev.installedPacks());
            List<String> cognitionHooks = new ArrayList<>(prev.cognitionHooks());
            boolean isTabulaRasa = SkillPackService.isTabulaRasaProfile(brainProfile);
            Set<String> packsToUpgrade = new LinkedHashSet<>(installedPacks);
            if (!isTabulaRasa) {
                String normProfile = SkillPackService.normalizePackIdSafe(brainProfile);
                if (!normProfile.isEmpty()) {
                    packsToUpgrade.add(normProfile);
                }
            }
            boolean preservePackPipeline = false;
            for (String pId : packsToUpgrade) {
                if (SkillPackService.packProvidesFile(pId, "cognition/pipeline.js", externalPacksRoot)) {
                    preservePackPipeline = true;
                    break;
                }
            }

            for (String relPath : BUNDLED_KERNEL_FILES) {
                if (preservePackPipeline && "cognition/pipeline.js".equals(relPath)) {
                    continue;
                }
                String bundledContent = readBundledResource(relPath);
                if ("api/minefriend.d.ts".equals(relPath)) {
                    Path target = baseDir.resolve(relPath);
                    Files.writeString(target, bundledContent, StandardCharsets.UTF_8);
                    nextHashes.put(relPath, sha256Normalized(bundledContent));
                } else {
                    applyManifestManagedFile(baseDir, relPath, bundledContent, prev.fileHashes(), nextHashes, false);
                }
            }

            writeManifestState(baseDir, MANIFEST_VERSION, installedPacks, cognitionHooks, nextHashes);
            for (String packId : packsToUpgrade) {
                if (packId == null || packId.isBlank() || SkillPackService.isTabulaRasaProfile(packId)) {
                    continue;
                }
                try {
                    SkillPackService.installPack(baseDir, packId, externalPacksRoot, false, knowledgeOrNull);
                } catch (IllegalArgumentException packErr) {
                    Constants.LOG.warn("Unable to install/upgrade skill pack '{}': {}", packId, packErr.getMessage());
                }
            }
            if (!Files.exists(baseDir.resolve("cognition/pipeline.js"))) {
                ManifestState afterPack = readManifestState(baseDir);
                Map<String, String> fallbackHashes = new LinkedHashMap<>(afterPack.fileHashes());
                String bundledPipeline = readBundledResource("cognition/pipeline.js");
                applyManifestManagedFile(baseDir, "cognition/pipeline.js", bundledPipeline, afterPack.fileHashes(), fallbackHashes, false);
                writeManifestState(baseDir, MANIFEST_VERSION, afterPack.installedPacks(), afterPack.cognitionHooks(), fallbackHashes);
            }
        } catch (IOException e) {
            Constants.LOG.warn("Failed unpacking MineFriend JS kernel at {}", baseDir, e);
        }
    }

    public static void ensureWorkspaceDirectories(Path baseDir) throws IOException {
        for (String dir : WORKSPACE_DIRS) {
            Files.createDirectories(baseDir.resolve(dir));
        }
    }

    public enum FileSyncResult {
        INSTALLED,
        UPGRADED,
        UNCHANGED,
        SKIPPED_CUSTOM
    }

    public static FileSyncResult applyManifestManagedFile(
            Path baseDir,
            String relPath,
            String sourceContent,
            Map<String, String> prevHashes,
            Map<String, String> nextHashes,
            boolean overwriteCustom
    ) throws IOException {
        String bundledHash = sha256Normalized(sourceContent);
        Path target = baseDir.resolve(relPath);
        if (target.getParent() != null) {
            Files.createDirectories(target.getParent());
        }

        if (!Files.exists(target)) {
            if (!overwriteCustom && "behaviors/body_reflexes.js".equals(relPath) && prevHashes.containsKey(relPath)) {
                return FileSyncResult.SKIPPED_CUSTOM;
            }
            Files.writeString(target, sourceContent, StandardCharsets.UTF_8);
            nextHashes.put(relPath, bundledHash);
            return FileSyncResult.INSTALLED;
        }

        String diskContent = Files.readString(target, StandardCharsets.UTF_8);
        String diskHash = sha256Normalized(diskContent);
        String prevHash = prevHashes.get(relPath);

        if (diskHash.equals(bundledHash)) {
            nextHashes.put(relPath, bundledHash);
            return FileSyncResult.UNCHANGED;
        }
        if (overwriteCustom || (prevHash != null && !prevHash.isEmpty() && diskHash.equals(prevHash))) {
            Files.writeString(target, sourceContent, StandardCharsets.UTF_8);
            nextHashes.put(relPath, bundledHash);
            return FileSyncResult.UPGRADED;
        }

        nextHashes.put(relPath, prevHash != null ? prevHash : "");
        return FileSyncResult.SKIPPED_CUSTOM;
    }

    public static ManifestState readManifestStateCached(Path workspaceDir) {
        if (workspaceDir == null) {
            return new ManifestState("", Set.of(), List.of(), Map.of());
        }
        Path norm = workspaceDir.toAbsolutePath().normalize();
        Path manifestPath = norm.resolve(MANIFEST_FILE);
        long stamp = -1L;
        try {
            if (Files.isRegularFile(manifestPath)) {
                stamp = Files.getLastModifiedTime(manifestPath).toMillis();
            }
        } catch (IOException ignored) {
        }
        CachedManifest cached = MANIFEST_CACHE.get(norm);
        if (cached != null && cached.mtimeMs() == stamp) {
            return cached.state();
        }
        ManifestState loaded = readManifestState(norm);
        MANIFEST_CACHE.put(norm, new CachedManifest(stamp, loaded));
        return loaded;
    }

    public static void invalidateManifestCache(Path workspaceDir) {
        if (workspaceDir != null) {
            MANIFEST_CACHE.remove(workspaceDir.toAbsolutePath().normalize());
        }
    }

    public static boolean hasInstalledPack(Path workspaceDir, String packId) {
        if (workspaceDir == null || packId == null || packId.isBlank()) return false;
        return readManifestStateCached(workspaceDir).installedPacks().contains(packId.trim().toLowerCase(Locale.ROOT));
    }

    public static List<String> getInstalledCognitionHooks(Path workspaceDir) {
        if (workspaceDir == null) return List.of();
        return readManifestStateCached(workspaceDir).cognitionHooks();
    }

    public static ManifestState readManifestState(Path baseDir) {
        Path manifestPath = baseDir.resolve(MANIFEST_FILE);
        Map<String, String> hashes = new LinkedHashMap<>();
        Set<String> packs = new LinkedHashSet<>();
        List<String> hooks = new ArrayList<>();
        String version = "";
        if (!Files.isRegularFile(manifestPath)) {
            return new ManifestState(version, packs, hooks, hashes);
        }
        try {
            String raw = Files.readString(manifestPath, StandardCharsets.UTF_8);
            JsonObject root = JsonParser.parseString(raw).getAsJsonObject();
            if (root.has("version") && root.get("version").isJsonPrimitive()) {
                version = root.get("version").getAsString();
            }
            if (root.has("installed_packs") && root.get("installed_packs").isJsonArray()) {
                for (JsonElement el : root.getAsJsonArray("installed_packs")) {
                    if (el.isJsonPrimitive()) {
                        String p = el.getAsString().trim().toLowerCase(Locale.ROOT);
                        if (!p.isEmpty()) packs.add(p);
                    }
                }
            }
            if (root.has("cognition_hooks") && root.get("cognition_hooks").isJsonArray()) {
                Set<String> seenHooks = new LinkedHashSet<>();
                for (JsonElement el : root.getAsJsonArray("cognition_hooks")) {
                    if (el.isJsonPrimitive()) {
                        String h = SkillPackService.normalizeHookId(el.getAsString());
                        if (!h.isEmpty() && seenHooks.add(h)) {
                            hooks.add(h);
                        }
                    }
                }
            }
            if (root.has("files") && root.get("files").isJsonObject()) {
                JsonObject files = root.getAsJsonObject("files");
                for (Map.Entry<String, JsonElement> e : files.entrySet()) {
                    if (e.getValue() != null && e.getValue().isJsonPrimitive()) {
                        hashes.put(e.getKey(), e.getValue().getAsString());
                    }
                }
            }
        } catch (Exception e) {
            Constants.LOG.warn("Failed reading {}", manifestPath, e);
        }
        return new ManifestState(version, packs, List.copyOf(hooks), hashes);
    }

    public static void writeManifestState(
            Path baseDir,
            String version,
            Set<String> installedPacks,
            Map<String, String> fileHashes
    ) throws IOException {
        writeManifestState(baseDir, version, installedPacks, List.of(), fileHashes);
    }

    public static void writeManifestState(
            Path baseDir,
            String version,
            Set<String> installedPacks,
            List<String> cognitionHooks,
            Map<String, String> fileHashes
    ) throws IOException {
        JsonObject manifest = new JsonObject();
        manifest.addProperty("version", version);
        JsonArray packsArr = new JsonArray();
        if (installedPacks != null) {
            for (String p : installedPacks) {
                if (p != null && !p.isBlank()) packsArr.add(p);
            }
        }
        manifest.add("installed_packs", packsArr);
        JsonArray hooksArr = new JsonArray();
        if (cognitionHooks != null) {
            Set<String> seen = new LinkedHashSet<>();
            for (String h : cognitionHooks) {
                String clean = SkillPackService.normalizeHookId(h);
                if (!clean.isEmpty() && seen.add(clean)) {
                    hooksArr.add(clean);
                }
            }
        }
        manifest.add("cognition_hooks", hooksArr);
        JsonObject filesObj = new JsonObject();
        if (fileHashes != null) {
            for (Map.Entry<String, String> e : fileHashes.entrySet()) {
                filesObj.addProperty(e.getKey(), e.getValue() != null ? e.getValue() : "");
            }
        }
        manifest.add("files", filesObj);

        Path target = baseDir.resolve(MANIFEST_FILE);
        Path tmp = target.resolveSibling(MANIFEST_FILE + ".tmp");
        Files.writeString(tmp, PRETTY_GSON.toJson(manifest), StandardCharsets.UTF_8);
        try {
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
        }
        invalidateManifestCache(baseDir);
    }

    public static String sha256Normalized(String raw) {
        String normalized = raw == null ? "" : raw.replace("\r\n", "\n");
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(normalized.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                sb.append(Character.forDigit((b >>> 4) & 0xF, 16));
                sb.append(Character.forDigit(b & 0xF, 16));
            }
            return sb.toString();
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }
}
