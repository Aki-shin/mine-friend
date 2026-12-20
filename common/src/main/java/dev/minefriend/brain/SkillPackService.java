package dev.minefriend.brain;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.minefriend.Constants;
import dev.minefriend.memory.AgentStateService;
import dev.minefriend.memory.AtomicFileStore;
import dev.minefriend.memory.ModKnowledgeService;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Manages installable and exportable companion Skill Packs: bundled {@code vanilla-survival} /
 * {@code living-mind} plus external packs under {@code <mine-friend>/skill_packs/<pack_id>/},
 * keeping the core {@code Tabula Rasa} profile completely clean.
 */
public final class SkillPackService {

    public static final String PACK_VANILLA_SURVIVAL = "vanilla-survival";
    public static final String PACK_LIVING_MIND = "living-mind";
    public static final String PROFILE_TABULA_RASA = "tabula_rasa";

    private static final List<String> BUNDLED_PACK_IDS = List.of(PACK_VANILLA_SURVIVAL, PACK_LIVING_MIND);
    private static final Set<String> RESERVED_EXPORT_IDS = Set.of(
            PACK_VANILLA_SURVIVAL, "vanilla_survival", "vanilla",
            PACK_LIVING_MIND, "living_mind",
            PROFILE_TABULA_RASA, "tabula-rasa"
    );
    private static final Set<String> CORE_KERNEL_FILES = Set.of(
            "behaviors/kernel.js",
            "behaviors/body_reflexes.js",
            "cognition/pipeline.js"
    );
    private static final Pattern SAFE_PACK_ID = Pattern.compile("^[a-z0-9][a-z0-9_-]{0,47}$");
    private static final Pattern SAFE_PATH_SEGMENT = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9_.-]{0,63}$");
    private static final Pattern REQUIRE_LITERAL = Pattern.compile("\\brequire\\s*\\(\\s*[\"']([^\"']+)[\"']\\s*\\)");
    private static final List<String> PACK_SUBDIRS = List.of(
            "motor", "cognition", "mechanics", "skills", "projects", "queries", "behaviors"
    );
    private static final int MAX_WALK_DEPTH = 4;
    private static final int MAX_EXPORT_FILES = 64;
    private static final int MAX_EXPORT_FILE_BYTES = 131_072;
    private static final int MAX_EXPORT_TOTAL_BYTES = 2_097_152;
    private static final int MAX_KNOWLEDGE_BUNDLE_BYTES = 262_144;
    private static final Gson PRETTY_GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final Gson COMPACT_GSON = new Gson();

    public record ExportOptions(
            String description,
            String version,
            String kind,
            List<String> modules,
            boolean overwrite,
            List<String> knowledgeKeys,
            String knowledgeNamespace
    ) {}

    private record PackSpec(
            String id,
            String version,
            String kind,
            String description,
            String defaultBehavior,
            List<String> cognitionHooks,
            List<String> files,
            Path externalDir
    ) {
        String readFile(String relPath) throws IOException {
            if (externalDir != null) {
                Path realRoot = externalDir.toRealPath();
                Path target = externalDir.resolve(relPath).normalize();
                if (!target.startsWith(externalDir.normalize())
                        || Files.isSymbolicLink(target)
                        || !Files.isRegularFile(target)) {
                    throw new IOException("Pack file not found or disallowed: " + target);
                }
                Path realTarget = target.toRealPath();
                if (!realTarget.startsWith(realRoot)) {
                    throw new IOException("Pack file escapes pack directory: " + relPath);
                }
                return Files.readString(realTarget, StandardCharsets.UTF_8);
            }
            return DefaultBrainLibrary.readClasspathResource("/skill_packs/" + id + "/" + relPath);
        }

        String source() {
            return externalDir != null ? "external" : "bundled";
        }
    }

    private SkillPackService() {}

    public static List<String> getBundledVanillaPackFilePaths() {
        try {
            PackSpec vanilla = loadBundledPackSpec(PACK_VANILLA_SURVIVAL);
            return List.copyOf(vanilla.files());
        } catch (IOException e) {
            Constants.LOG.warn("Failed reading bundled vanilla-survival pack.json", e);
            return List.of();
        }
    }

    public static JsonArray listAvailablePacksJson(Path externalPacksRoot) {
        JsonArray out = new JsonArray();
        Set<String> seenIds = new LinkedHashSet<>();
        for (String bundledId : BUNDLED_PACK_IDS) {
            try {
                PackSpec bundled = loadBundledPackSpec(bundledId);
                out.add(toPackSummaryJson(bundled));
                seenIds.add(bundled.id());
            } catch (IOException e) {
                Constants.LOG.warn("Unable to read bundled pack '{}' metadata", bundledId, e);
            }
        }

        if (externalPacksRoot != null && Files.isDirectory(externalPacksRoot) && !Files.isSymbolicLink(externalPacksRoot)) {
            try (Stream<Path> dirs = Files.list(externalPacksRoot)) {
                for (Path dir : dirs.filter(d -> Files.isDirectory(d) && !Files.isSymbolicLink(d)).sorted().toList()) {
                    String folderId = dir.getFileName().toString().trim().toLowerCase(Locale.ROOT);
                    if (!isSafePackId(folderId) || seenIds.contains(folderId)) continue;
                    PackSpec ext = loadExternalPackSpec(folderId, dir);
                    if (ext != null && !ext.files().isEmpty()) {
                        out.add(toPackSummaryJson(ext));
                        seenIds.add(folderId);
                    }
                }
            } catch (IOException e) {
                Constants.LOG.warn("Failed scanning external skill packs at {}", externalPacksRoot, e);
            }
        }
        return out;
    }

    public static JsonObject installPack(
            Path workspaceDir,
            String rawPackId,
            Path externalPacksRoot,
            boolean overwriteCustom
    ) throws IOException {
        return installPack(workspaceDir, rawPackId, externalPacksRoot, overwriteCustom, null);
    }

    public static JsonObject installPack(
            Path workspaceDir,
            String rawPackId,
            Path externalPacksRoot,
            boolean overwriteCustom,
            ModKnowledgeService knowledgeOrNull
    ) throws IOException {
        String packId = normalizePackId(rawPackId);
        if (!isSafePackId(packId)) {
            throw new IllegalArgumentException("Invalid skill pack id '" + rawPackId + "'. Expected [a-z0-9_-].");
        }

        PackSpec spec = resolvePackSpec(packId, externalPacksRoot);
        if (spec == null) {
            throw new IllegalArgumentException("Unknown skill pack: '" + packId + "'. Call manage_scripts(action='list_packs') to see available packs.");
        }

        DefaultBrainLibrary.ensureWorkspaceDirectories(workspaceDir);
        DefaultBrainLibrary.ManifestState prev = DefaultBrainLibrary.readManifestState(workspaceDir);
        Map<String, String> nextHashes = new LinkedHashMap<>(prev.fileHashes());
        Set<String> installedPacks = new LinkedHashSet<>(prev.installedPacks());
        List<String> cognitionHooks = new ArrayList<>(prev.cognitionHooks());

        int installedCount = 0;
        int upgradedCount = 0;
        int unchangedCount = 0;
        int skippedCustomCount = 0;
        JsonArray skippedProtected = new JsonArray();

        for (String relPath : spec.files()) {
            if (!isSafePackRelPath(relPath)) continue;
            if (DefaultBrainLibrary.isProtectedCoreRelPath(relPath)) {
                skippedProtected.add(relPath);
                Constants.LOG.warn("Skill pack '{}' attempted to touch protected core file '{}' — skipped.", packId, relPath);
                continue;
            }
            String content = spec.readFile(relPath);
            Path targetFile = workspaceDir.resolve(relPath).normalize();
            if (targetFile.getParent() != null) {
                Files.createDirectories(targetFile.getParent());
            }
            DefaultBrainLibrary.FileSyncResult syncRes = DefaultBrainLibrary.applyManifestManagedFile(
                    workspaceDir, relPath, content, prev.fileHashes(), nextHashes, overwriteCustom);
            switch (syncRes) {
                case INSTALLED -> installedCount++;
                case UPGRADED -> upgradedCount++;
                case UNCHANGED -> unchangedCount++;
                case SKIPPED_CUSTOM -> skippedCustomCount++;
            }
        }

        if (!"addon".equalsIgnoreCase(spec.kind())) {
            Set<String> keepPacks = new LinkedHashSet<>();
            for (String prevId : installedPacks) {
                try {
                    PackSpec prevSpec = resolvePackSpec(prevId, externalPacksRoot);
                    if (prevSpec != null && "addon".equalsIgnoreCase(prevSpec.kind())) {
                        keepPacks.add(prevId);
                    }
                } catch (IOException ignored) {
                }
            }
            installedPacks.clear();
            installedPacks.addAll(keepPacks);
            installedPacks.add(spec.id());
            cognitionHooks.clear();
            for (String activeId : installedPacks) {
                try {
                    PackSpec activeSpec = resolvePackSpec(activeId, externalPacksRoot);
                    if (activeSpec != null) {
                        for (String hook : activeSpec.cognitionHooks()) {
                            String cleanHook = normalizeHookId(hook);
                            if (!cleanHook.isEmpty() && !cognitionHooks.contains(cleanHook) && cognitionHooks.size() < 16) {
                                cognitionHooks.add(cleanHook);
                            }
                        }
                    }
                } catch (IOException ignored) {
                }
            }
        } else {
            installedPacks.add(spec.id());
            for (String hook : spec.cognitionHooks()) {
                String cleanHook = normalizeHookId(hook);
                if (!cleanHook.isEmpty() && !cognitionHooks.contains(cleanHook) && cognitionHooks.size() < 16) {
                    cognitionHooks.add(cleanHook);
                }
            }
        }
        DefaultBrainLibrary.writeManifestState(
                workspaceDir, DefaultBrainLibrary.MANIFEST_VERSION, installedPacks, cognitionHooks, nextHashes);

        JsonObject knowledgeMerge = null;
        if (spec.externalDir() != null && knowledgeOrNull != null) {
            Path kFile = spec.externalDir().resolve("mod_knowledge.json").normalize();
            if (kFile.startsWith(spec.externalDir().normalize())
                    && !Files.isSymbolicLink(kFile)
                    && Files.isRegularFile(kFile)
                    && kFile.toRealPath().startsWith(spec.externalDir().toRealPath())
                    && Files.size(kFile) <= MAX_KNOWLEDGE_BUNDLE_BYTES) {
                try {
                    JsonElement parsed = JsonParser.parseString(Files.readString(kFile, StandardCharsets.UTF_8));
                    if (parsed != null && parsed.isJsonObject()) {
                        knowledgeMerge = knowledgeOrNull.mergeImported(parsed.getAsJsonObject(), false);
                    }
                } catch (Exception e) {
                    Constants.LOG.warn("Failed merging mod_knowledge.json from pack '{}': {}", spec.id(), e.getMessage());
                }
            }
        }

        JsonArray hooksArr = new JsonArray();
        for (String h : cognitionHooks) hooksArr.add(h);

        JsonObject res = new JsonObject();
        res.addProperty("ok", true);
        res.addProperty("pack", spec.id());
        res.addProperty("kind", spec.kind());
        res.addProperty("version", spec.version());
        res.addProperty("source", spec.source());
        res.addProperty("installed_files", installedCount);
        res.addProperty("upgraded_files", upgradedCount);
        res.addProperty("unchanged_files", unchangedCount);
        res.addProperty("skipped_custom", skippedCustomCount);
        if (!skippedProtected.isEmpty()) {
            res.add("skipped_protected", skippedProtected);
        }
        res.addProperty("default_behavior", spec.defaultBehavior());
        res.add("cognition_hooks", hooksArr);
        if (knowledgeMerge != null) {
            res.add("mod_knowledge", knowledgeMerge);
        }
        return res;
    }

    public static JsonObject exportPack(
            Path workspaceDir,
            String rawPackId,
            Path externalPacksRoot,
            ExportOptions opts,
            Function<Map.Entry<String, String>, String> jsValidator,
            AgentStateService agentStateOrNull,
            ModKnowledgeService knowledgeOrNull
    ) throws IOException {
        String packId = normalizePackId(rawPackId);
        if (!isSafePackId(packId)) {
            throw new IllegalArgumentException("Invalid export pack id '" + rawPackId + "'. Expected [a-z0-9][a-z0-9_-]{0,47}.");
        }
        if (RESERVED_EXPORT_IDS.contains(packId)) {
            throw new IllegalArgumentException("Cannot export over reserved/bundled pack id '" + packId + "'.");
        }
        if (externalPacksRoot == null) {
            throw new IllegalArgumentException("External skill packs root is unavailable.");
        }
        if (Files.isSymbolicLink(externalPacksRoot)) {
            throw new SecurityException("External skill packs root cannot be a symlink.");
        }
        Files.createDirectories(externalPacksRoot);
        Path packsRootReal = externalPacksRoot.toRealPath();
        Path packDir = externalPacksRoot.resolve(packId).normalize();
        if (!packDir.startsWith(externalPacksRoot.normalize())) {
            throw new SecurityException("Export pack path escapes skill_packs directory.");
        }
        if (Files.isSymbolicLink(packDir)) {
            throw new SecurityException("Export target pack directory cannot be a symlink.");
        }
        boolean existed = Files.exists(packDir);
        if (existed && (opts == null || !opts.overwrite())) {
            throw new IllegalArgumentException("Skill pack '" + packId + "' already exists. Pass overwrite=true to replace it.");
        }

        if (workspaceDir == null || !Files.isDirectory(workspaceDir) || Files.isSymbolicLink(workspaceDir)) {
            throw new IllegalArgumentException("Workspace directory is invalid or a symlink.");
        }
        Path wsReal = workspaceDir.toRealPath();

        DefaultBrainLibrary.ManifestState manifest = DefaultBrainLibrary.readManifestState(workspaceDir);
        List<String> requestedModules = (opts != null && opts.modules() != null) ? opts.modules() : List.of();
        LinkedHashMap<String, String> collected = new LinkedHashMap<>();
        int totalBytes = 0;

        if (!requestedModules.isEmpty()) {
            for (String rawMod : requestedModules) {
                String rel = normalizeExportModuleRelPath(rawMod);
                if (!isSafePackRelPath(rel)) {
                    throw new IllegalArgumentException("Invalid or disallowed module path for export: '" + rawMod + "'.");
                }
                Path src = workspaceDir.resolve(rel).normalize();
                if (!src.startsWith(workspaceDir.normalize()) || Files.isSymbolicLink(src) || !Files.isRegularFile(src)) {
                    throw new IllegalArgumentException("Module file not found or disallowed (symlink): '" + rel + "'.");
                }
                Path srcReal = src.toRealPath();
                if (!srcReal.startsWith(wsReal)) {
                    throw new SecurityException("Source file escapes workspace: '" + rel + "'.");
                }
                if (collected.containsKey(rel)) continue;
                if (collected.size() >= MAX_EXPORT_FILES) {
                    throw new IllegalArgumentException("Export exceeds maximum file count (" + MAX_EXPORT_FILES + ").");
                }
                long fSize = Files.size(srcReal);
                if (fSize > MAX_EXPORT_FILE_BYTES) {
                    throw new IllegalArgumentException("File '" + rel + "' exceeds max export size (" + MAX_EXPORT_FILE_BYTES + " bytes).");
                }
                String content = Files.readString(srcReal, StandardCharsets.UTF_8);
                int bytes = content.getBytes(StandardCharsets.UTF_8).length;
                if (totalBytes + bytes > MAX_EXPORT_TOTAL_BYTES) {
                    throw new IllegalArgumentException("Export exceeds total size cap (" + MAX_EXPORT_TOTAL_BYTES + " bytes).");
                }
                collected.put(rel, content);
                totalBytes += bytes;
            }
        } else {
            for (String sub : PACK_SUBDIRS) {
                Path subDir = workspaceDir.resolve(sub).normalize();
                if (!Files.isDirectory(subDir) || Files.isSymbolicLink(subDir)) continue;
                if (!subDir.toRealPath().startsWith(wsReal)) continue;
                List<Path> candidates;
                try (Stream<Path> walk = Files.walk(subDir, MAX_WALK_DEPTH)) {
                    candidates = walk.filter(p -> !Files.isSymbolicLink(p)
                                    && Files.isRegularFile(p)
                                    && p.getFileName().toString().endsWith(".js"))
                            .sorted()
                            .toList();
                }
                for (Path p : candidates) {
                    Path pReal = p.toRealPath();
                    if (!pReal.startsWith(wsReal)) continue;
                    String rel = workspaceDir.relativize(p).toString().replace('\\', '/');
                    if (!isSafePackRelPath(rel) || CORE_KERNEL_FILES.contains(rel)) continue;
                    long fSize = Files.size(pReal);
                    if (fSize > MAX_EXPORT_FILE_BYTES) {
                        throw new IllegalArgumentException("File '" + rel + "' exceeds max export size (" + MAX_EXPORT_FILE_BYTES + " bytes).");
                    }
                    String content = Files.readString(pReal, StandardCharsets.UTF_8);
                    String knownHash = manifest.fileHashes().get(rel);
                    if (knownHash != null && !knownHash.isBlank()
                            && knownHash.equalsIgnoreCase(DefaultBrainLibrary.sha256Normalized(content))) {
                        continue;
                    }
                    if (collected.size() >= MAX_EXPORT_FILES) {
                        throw new IllegalArgumentException("Auto-export exceeds maximum file count (" + MAX_EXPORT_FILES + "). Specify 'modules' explicitly.");
                    }
                    int bytes = content.getBytes(StandardCharsets.UTF_8).length;
                    if (bytes > MAX_EXPORT_FILE_BYTES) {
                        throw new IllegalArgumentException("File '" + rel + "' exceeds max export size (" + MAX_EXPORT_FILE_BYTES + " bytes).");
                    }
                    if (totalBytes + bytes > MAX_EXPORT_TOTAL_BYTES) {
                        throw new IllegalArgumentException("Auto-export exceeds total size cap (" + MAX_EXPORT_TOTAL_BYTES + " bytes).");
                    }
                    collected.put(rel, content);
                    totalBytes += bytes;
                }
            }
        }

        if (collected.isEmpty()) {
            throw new IllegalArgumentException("No custom/eligible JS modules found to export for pack '" + packId + "'.");
        }

        // Validate every JS module BEFORE touching the target directory.
        if (jsValidator != null) {
            for (Map.Entry<String, String> entry : collected.entrySet()) {
                String modId = entry.getKey().endsWith(".js")
                        ? entry.getKey().substring(0, entry.getKey().length() - 3)
                        : entry.getKey();
                String err = jsValidator.apply(Map.entry(modId, entry.getValue()));
                if (err != null) {
                    throw new IllegalArgumentException("Export aborted — JS validation failed for '" + entry.getKey() + "': " + err);
                }
            }
        }

        // Derive cognition hooks from WM scratchpad + manifest + exported cognition/*.js modules
        Set<String> exportedModuleIds = new LinkedHashSet<>();
        for (String rel : collected.keySet()) {
            exportedModuleIds.add(rel.endsWith(".js") ? rel.substring(0, rel.length() - 3) : rel);
        }
        Set<String> derivedHooks = new LinkedHashSet<>();
        if (agentStateOrNull != null) {
            String rawHooks = agentStateOrNull.getScratchValue("cognition_hooks");
            if (rawHooks != null && !rawHooks.isBlank() && !"null".equals(rawHooks)) {
                try {
                    JsonElement parsed = JsonParser.parseString(rawHooks);
                    if (parsed != null && parsed.isJsonArray()) {
                        for (JsonElement el : parsed.getAsJsonArray()) {
                            if (el != null && el.isJsonPrimitive()) {
                                String h = normalizeHookId(el.getAsString());
                                if (!h.isEmpty() && exportedModuleIds.contains(h) && derivedHooks.size() < 16) {
                                    derivedHooks.add(h);
                                }
                            }
                        }
                    }
                } catch (Exception ignored) {
                }
            }
        }
        for (String mh : manifest.cognitionHooks()) {
            String h = normalizeHookId(mh);
            if (!h.isEmpty() && exportedModuleIds.contains(h) && derivedHooks.size() < 16) {
                derivedHooks.add(h);
            }
        }
        // Only auto-discover all cognition/* files as 1Hz hooks when neither scratchpad nor manifest
        // declared any exported hook (avoids forcing helper modules into 1Hz execution).
        if (derivedHooks.isEmpty()) {
            for (String modId : exportedModuleIds) {
                String h = normalizeHookId(modId);
                if (!h.isEmpty() && derivedHooks.size() < 16) {
                    derivedHooks.add(h);
                }
            }
        }

        // Static require("...") dependency check
        Set<String> unresolvedRequires = new LinkedHashSet<>();
        for (String src : collected.values()) {
            Matcher m = REQUIRE_LITERAL.matcher(src);
            while (m.find()) {
                String req = normalizeRel(m.group(1));
                while (req.startsWith("./")) req = req.substring(2);
                if (req.endsWith(".js")) req = req.substring(0, req.length() - 3);
                if (req.isEmpty() || req.startsWith("core/")) continue;
                if (!exportedModuleIds.contains(req)) {
                    unresolvedRequires.add(req);
                }
            }
        }

        // Optional mod_knowledge subset export
        JsonObject knowledgeBundle = null;
        int bundledKnowledgeCount = 0;
        if (knowledgeOrNull != null && opts != null) {
            List<String> kKeys = opts.knowledgeKeys() != null ? opts.knowledgeKeys() : List.of();
            String kNs = opts.knowledgeNamespace() != null ? opts.knowledgeNamespace().trim() : "";
            if (!kKeys.isEmpty() || !kNs.isEmpty()) {
                JsonObject candidate = knowledgeOrNull.exportSubset(kKeys, kNs);
                if (candidate.has("entries") && candidate.get("entries").isJsonObject()
                        && candidate.getAsJsonObject("entries").size() > 0) {
                    knowledgeBundle = candidate;
                    bundledKnowledgeCount = candidate.getAsJsonObject("entries").size();
                }
            }
        }

        // Clean existing .js files on overwrite (safe inside verified packDir)
        Files.createDirectories(packDir);
        Path packDirReal = packDir.toRealPath();
        if (!packDirReal.startsWith(packsRootReal)) {
            throw new SecurityException("Resolved export pack dir escapes skill_packs directory.");
        }
        if (existed) {
            for (String sub : PACK_SUBDIRS) {
                Path oldSub = packDir.resolve(sub);
                if (!Files.isDirectory(oldSub) || Files.isSymbolicLink(oldSub)) continue;
                try (Stream<Path> walk = Files.walk(oldSub, MAX_WALK_DEPTH)) {
                    for (Path p : walk.sorted(Comparator.reverseOrder()).toList()) {
                        if (Files.isSymbolicLink(p)) continue;
                        if (Files.isRegularFile(p) && p.getFileName().toString().endsWith(".js")) {
                            Files.deleteIfExists(p);
                        } else if (Files.isDirectory(p) && !p.equals(packDir)) {
                            try (Stream<Path> inner = Files.list(p)) {
                                if (inner.findAny().isEmpty()) {
                                    Files.deleteIfExists(p);
                                }
                            }
                        }
                    }
                }
            }
            Files.deleteIfExists(packDir.resolve("mod_knowledge.json"));
        }

        JsonArray filesArr = new JsonArray();
        for (Map.Entry<String, String> entry : collected.entrySet()) {
            Path dst = packDir.resolve(entry.getKey()).normalize();
            ensureNoSymlinkEscape(packDir, packDirReal, dst);
            AtomicFileStore.writeUtf8Atomic(dst, entry.getValue());
            filesArr.add(entry.getKey());
        }

        String kind = normalizePackKind((opts != null && opts.kind() != null && !opts.kind().isBlank()) ? opts.kind() : "addon");
        String version = (opts != null && opts.version() != null && !opts.version().isBlank())
                ? opts.version().trim() : "1.0.0";
        if (version.length() > 32) version = version.substring(0, 32);
        String description = (opts != null && opts.description() != null && !opts.description().isBlank())
                ? opts.description().trim() : ("Exported skill pack '" + packId + "'");
        if (description.length() > 512) description = description.substring(0, 512);
        String defaultBehavior = "addon".equals(kind) ? "" : "behaviors/kernel";

        JsonArray hooksArr = new JsonArray();
        for (String h : derivedHooks) hooksArr.add(h);
        JsonArray unresolvedArr = new JsonArray();
        for (String r : unresolvedRequires) unresolvedArr.add(r);

        JsonObject packMeta = new JsonObject();
        packMeta.addProperty("id", packId);
        packMeta.addProperty("version", version);
        packMeta.addProperty("kind", kind);
        packMeta.addProperty("description", description);
        packMeta.addProperty("defaultBehavior", defaultBehavior);
        packMeta.add("cognitionHooks", hooksArr);
        packMeta.add("files", filesArr);
        if (unresolvedArr.size() > 0) {
            packMeta.add("unresolved_requires", unresolvedArr);
        }
        if (knowledgeBundle != null) {
            String knowledgeText = PRETTY_GSON.toJson(knowledgeBundle);
            if (knowledgeText.getBytes(StandardCharsets.UTF_8).length > MAX_KNOWLEDGE_BUNDLE_BYTES) {
                knowledgeText = COMPACT_GSON.toJson(knowledgeBundle);
            }
            if (knowledgeText.getBytes(StandardCharsets.UTF_8).length <= MAX_KNOWLEDGE_BUNDLE_BYTES) {
                packMeta.addProperty("has_mod_knowledge", true);
                packMeta.addProperty("mod_knowledge_entries", bundledKnowledgeCount);
                Path kDst = packDir.resolve("mod_knowledge.json").normalize();
                ensureNoSymlinkEscape(packDir, packDirReal, kDst);
                AtomicFileStore.writeUtf8Atomic(kDst, knowledgeText);
            } else {
                bundledKnowledgeCount = 0;
            }
        }

        Path packJsonDst = packDir.resolve("pack.json").normalize();
        ensureNoSymlinkEscape(packDir, packDirReal, packJsonDst);
        AtomicFileStore.writeUtf8Atomic(packJsonDst, PRETTY_GSON.toJson(packMeta));

        JsonObject res = new JsonObject();
        res.addProperty("ok", true);
        res.addProperty("pack", packId);
        res.addProperty("kind", kind);
        res.addProperty("version", version);
        res.addProperty("path", packDir.toAbsolutePath().toString());
        res.addProperty("exported_files", collected.size());
        res.addProperty("total_bytes", totalBytes);
        res.add("files", filesArr.deepCopy());
        res.add("cognition_hooks", hooksArr.deepCopy());
        if (unresolvedArr.size() > 0) {
            res.add("unresolved_requires", unresolvedArr.deepCopy());
        }
        if (bundledKnowledgeCount > 0) {
            res.addProperty("mod_knowledge_entries", bundledKnowledgeCount);
        }
        return res;
    }

    public static JsonObject resetToTabulaRasa(Path workspaceDir, boolean keepLearnedSkills) throws IOException {
        List<String> cleanFolders = new ArrayList<>(List.of("motor", "mechanics", "queries", "cognition", "behaviors"));
        if (!keepLearnedSkills) {
            cleanFolders.add("skills");
            cleanFolders.add("projects");
        }
        int deletedFiles = 0;
        for (String folder : cleanFolders) {
            Path dir = workspaceDir.resolve(folder);
            if (!Files.isDirectory(dir) || Files.isSymbolicLink(dir)) continue;
            try (Stream<Path> s = Files.walk(dir, MAX_WALK_DEPTH)) {
                for (Path p : s.toList()) {
                    if (!Files.isSymbolicLink(p) && Files.isRegularFile(p) && p.getFileName().toString().endsWith(".js")) {
                        Files.deleteIfExists(p);
                        deletedFiles++;
                    }
                }
            }
        }

        Path manifestPath = workspaceDir.resolve(DefaultBrainLibrary.MANIFEST_FILE);
        Files.deleteIfExists(manifestPath);
        DefaultBrainLibrary.invalidateManifestCache(workspaceDir);

        DefaultBrainLibrary.ensureUnpacked(workspaceDir, PROFILE_TABULA_RASA, null);

        JsonObject res = new JsonObject();
        res.addProperty("ok", true);
        res.addProperty("brain_profile", PROFILE_TABULA_RASA);
        res.addProperty("active_behavior", "behaviors/kernel");
        res.addProperty("deleted_pack_files", deletedFiles);
        res.addProperty("kept_skills", keepLearnedSkills);
        return res;
    }

    public static boolean isTabulaRasaProfile(String profile) {
        return profile == null || profile.isBlank() || PROFILE_TABULA_RASA.equalsIgnoreCase(profile.trim());
    }

    static String normalizePackIdSafe(String raw) {
        String norm = normalizePackId(raw);
        return isSafePackId(norm) ? norm : "";
    }

    static boolean packProvidesFile(String rawPackId, String relPath, Path externalPacksRoot) {
        if (isTabulaRasaProfile(rawPackId)) return false;
        String norm = normalizePackId(rawPackId);
        if (!isSafePackId(norm)) return false;
        try {
            PackSpec spec = resolvePackSpec(norm, externalPacksRoot);
            return spec != null && spec.files().contains(relPath);
        } catch (IOException ignored) {
            return false;
        }
    }

    public static String resolveDefaultBehavior(String profileId, Path externalPacksRoot) {
        if (isTabulaRasaProfile(profileId)) {
            return "behaviors/kernel";
        }
        String norm = normalizePackId(profileId);
        if (!isSafePackId(norm)) {
            return "behaviors/kernel";
        }
        try {
            PackSpec spec = resolvePackSpec(norm, externalPacksRoot);
            if (spec != null && spec.defaultBehavior() != null && !spec.defaultBehavior().isBlank()) {
                return spec.defaultBehavior().trim();
            }
        } catch (IOException ignored) {
        }
        return "behaviors/kernel";
    }

    private static PackSpec resolvePackSpec(String packId, Path externalPacksRoot) throws IOException {
        if (BUNDLED_PACK_IDS.contains(packId)) {
            return loadBundledPackSpec(packId);
        }
        if (externalPacksRoot != null && !Files.isSymbolicLink(externalPacksRoot)) {
            Path dir = externalPacksRoot.resolve(packId).normalize();
            if (dir.startsWith(externalPacksRoot.normalize()) && Files.isDirectory(dir) && !Files.isSymbolicLink(dir)) {
                return loadExternalPackSpec(packId, dir);
            }
        }
        return null;
    }

    private static PackSpec loadBundledPackSpec(String packId) throws IOException {
        String raw = DefaultBrainLibrary.readClasspathResource("/skill_packs/" + packId + "/pack.json");
        JsonObject obj = JsonParser.parseString(raw).getAsJsonObject();
        String ver = obj.has("version") ? obj.get("version").getAsString() : DefaultBrainLibrary.MANIFEST_VERSION;
        String kind = normalizePackKind(obj.has("kind") ? obj.get("kind").getAsString() : "profile");
        String desc = obj.has("description") ? obj.get("description").getAsString() : "";
        String defBeh = obj.has("defaultBehavior") ? obj.get("defaultBehavior").getAsString()
                : ("addon".equals(kind) ? "" : "behaviors/kernel");
        List<String> hooks = parseCognitionHooksArray(obj.get("cognitionHooks"));
        List<String> files = new ArrayList<>();
        if (obj.has("files") && obj.get("files").isJsonArray()) {
            for (JsonElement el : obj.getAsJsonArray("files")) {
                if (el.isJsonPrimitive()) {
                    String f = normalizeRel(el.getAsString());
                    if (isSafePackRelPath(f)) files.add(f);
                }
            }
        }
        return new PackSpec(packId, ver, kind, desc, defBeh, List.copyOf(hooks), files, null);
    }

    private static PackSpec loadExternalPackSpec(String packId, Path dir) {
        Path realDir;
        try {
            realDir = dir.toRealPath();
        } catch (IOException e) {
            return null;
        }
        Path packJson = dir.resolve("pack.json");
        String version = "1.0.0";
        String kind = "profile";
        String description = "External skill pack '" + packId + "'";
        String defaultBehavior = "behaviors/kernel";
        List<String> hooks = new ArrayList<>();
        List<String> files = new ArrayList<>();

        if (Files.isRegularFile(packJson) && !Files.isSymbolicLink(packJson)) {
            try {
                JsonObject obj = JsonParser.parseString(Files.readString(packJson, StandardCharsets.UTF_8)).getAsJsonObject();
                if (obj.has("version") && obj.get("version").isJsonPrimitive()) version = obj.get("version").getAsString();
                if (obj.has("kind") && obj.get("kind").isJsonPrimitive()) kind = normalizePackKind(obj.get("kind").getAsString());
                if (obj.has("description") && obj.get("description").isJsonPrimitive()) description = obj.get("description").getAsString();
                if (obj.has("defaultBehavior") && obj.get("defaultBehavior").isJsonPrimitive()) {
                    defaultBehavior = obj.get("defaultBehavior").getAsString();
                } else if ("addon".equals(kind)) {
                    defaultBehavior = "";
                }
                hooks = parseCognitionHooksArray(obj.get("cognitionHooks"));
                if (obj.has("files") && obj.get("files").isJsonArray()) {
                    for (JsonElement el : obj.getAsJsonArray("files")) {
                        if (el.isJsonPrimitive()) {
                            String rel = normalizeRel(el.getAsString());
                            Path candidate = dir.resolve(rel).normalize();
                            if (isSafePackRelPath(rel)
                                    && candidate.startsWith(dir.normalize())
                                    && !Files.isSymbolicLink(candidate)
                                    && Files.isRegularFile(candidate)
                                    && candidate.toRealPath().startsWith(realDir)) {
                                files.add(rel);
                            }
                        }
                    }
                }
            } catch (Exception e) {
                Constants.LOG.warn("Failed reading external pack.json at {}", packJson, e);
            }
        }

        if (files.isEmpty()) {
            for (String sub : PACK_SUBDIRS) {
                Path subDir = dir.resolve(sub);
                if (!Files.isDirectory(subDir) || Files.isSymbolicLink(subDir)) continue;
                try (Stream<Path> s = Files.walk(subDir, MAX_WALK_DEPTH)) {
                    for (Path p : s.filter(f -> !Files.isSymbolicLink(f)
                                    && Files.isRegularFile(f)
                                    && f.getFileName().toString().endsWith(".js"))
                            .sorted()
                            .toList()) {
                        if (!p.toRealPath().startsWith(realDir)) continue;
                        String rel = dir.relativize(p).toString().replace('\\', '/');
                        if (isSafePackRelPath(rel) && files.size() < MAX_EXPORT_FILES) {
                            files.add(rel);
                        }
                    }
                } catch (IOException ignored) {
                }
            }
        }
        return new PackSpec(packId, version, kind, description, defaultBehavior, List.copyOf(hooks), files, dir);
    }

    private static List<String> parseCognitionHooksArray(JsonElement el) {
        List<String> out = new ArrayList<>();
        if (el == null || !el.isJsonArray()) return out;
        Set<String> seen = new LinkedHashSet<>();
        for (JsonElement item : el.getAsJsonArray()) {
            if (item != null && item.isJsonPrimitive()) {
                String clean = normalizeHookId(item.getAsString());
                if (!clean.isEmpty() && seen.add(clean) && out.size() < 16) {
                    out.add(clean);
                }
            }
        }
        return out;
    }

    private static String normalizePackKind(String raw) {
        return "addon".equalsIgnoreCase(raw == null ? "" : raw.trim()) ? "addon" : "profile";
    }

    static String normalizeHookId(String raw) {
        if (raw == null) return "";
        String s = raw.trim().replace('\\', '/');
        while (s.startsWith("./")) s = s.substring(2);
        while (s.startsWith("/")) s = s.substring(1);
        if (s.endsWith(".js")) s = s.substring(0, s.length() - 3);
        if (!s.startsWith("cognition/") || s.contains("..") || "cognition/pipeline".equals(s)) return "";
        String[] parts = s.split("/");
        if (parts.length < 2 || parts.length > 4) return "";
        for (int i = 1; i < parts.length; i++) {
            if (!SAFE_PATH_SEGMENT.matcher(parts[i]).matches()) return "";
        }
        return s;
    }

    private static JsonObject toPackSummaryJson(PackSpec spec) {
        JsonObject o = new JsonObject();
        o.addProperty("id", spec.id());
        o.addProperty("version", spec.version());
        o.addProperty("kind", spec.kind());
        o.addProperty("source", spec.source());
        o.addProperty("description", spec.description());
        o.addProperty("default_behavior", spec.defaultBehavior());
        o.addProperty("file_count", spec.files().size());
        return o;
    }

    private static String normalizePackId(String raw) {
        if (raw == null) return "";
        String norm = raw.trim().toLowerCase(Locale.ROOT);
        if ("vanilla_survival".equals(norm) || "vanilla".equals(norm)) {
            return PACK_VANILLA_SURVIVAL;
        }
        if ("living_mind".equals(norm)) {
            return PACK_LIVING_MIND;
        }
        return norm;
    }

    private static boolean isSafePackId(String id) {
        return id != null && SAFE_PACK_ID.matcher(id).matches();
    }

    private static String normalizeRel(String raw) {
        String s = raw == null ? "" : raw.trim().replace('\\', '/');
        while (s.startsWith("./")) s = s.substring(2);
        while (s.startsWith("/")) s = s.substring(1);
        return s;
    }

    private static String normalizeExportModuleRelPath(String raw) {
        String s = normalizeRel(raw);
        if (s.isEmpty()) return "";
        if (!s.endsWith(".js")) {
            s = s + ".js";
        }
        return s;
    }

    private static void ensureNoSymlinkEscape(Path packDir, Path packDirReal, Path dst) throws IOException {
        Path normRoot = packDir.normalize();
        Path normDst = dst.normalize();
        if (!normDst.startsWith(normRoot)) {
            throw new SecurityException("Target file escapes export pack directory: " + normDst.getFileName());
        }
        Path rel = normRoot.relativize(normDst);
        Path cur = normRoot;
        for (int i = 0; i < rel.getNameCount(); i++) {
            cur = cur.resolve(rel.getName(i));
            if (Files.isSymbolicLink(cur)) {
                throw new SecurityException("Refusing to write through symlink in export pack: " + rel);
            }
        }
        Path parent = normDst.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
            if (!parent.toRealPath().startsWith(packDirReal)) {
                throw new SecurityException("Target parent directory escapes export pack: " + rel);
            }
        }
        if (Files.exists(normDst) && !normDst.toRealPath().startsWith(packDirReal)) {
            throw new SecurityException("Target file escapes export pack: " + rel);
        }
    }

    private static boolean isSafePackRelPath(String rel) {
        if (rel == null || rel.isBlank() || rel.contains("..") || rel.contains("\\")
                || rel.startsWith("/") || !rel.endsWith(".js")) {
            return false;
        }
        String[] parts = rel.split("/");
        if (parts.length < 2 || parts.length > 4) {
            return false;
        }
        if (!PACK_SUBDIRS.contains(parts[0])) {
            return false;
        }
        for (int i = 1; i < parts.length; i++) {
            String seg = parts[i];
            if (seg.isEmpty() || ".".equals(seg) || "..".equals(seg)
                    || !SAFE_PATH_SEGMENT.matcher(seg).matches()) {
                return false;
            }
        }
        return true;
    }
}
