package dev.minefriend.brain;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.minefriend.Constants;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Manages installable companion Skill Packs: bundled {@code vanilla-survival} plus optional user-dropped packs
 * under {@code <mine-friend>/skill_packs/<pack_id>/}, keeping the core {@code Tabula Rasa} profile completely clean.
 */
public final class SkillPackService {

    public static final String PACK_VANILLA_SURVIVAL = "vanilla-survival";
    public static final String PACK_LIVING_MIND = "living-mind";
    public static final String PROFILE_TABULA_RASA = "tabula_rasa";

    private static final List<String> BUNDLED_PACK_IDS = List.of(PACK_VANILLA_SURVIVAL, PACK_LIVING_MIND);
    private static final Pattern SAFE_PACK_ID = Pattern.compile("^[a-z0-9][a-z0-9_-]{0,47}$");
    private static final List<String> PACK_SUBDIRS = List.of("motor", "cognition", "mechanics", "skills", "queries", "behaviors");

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
                Path target = externalDir.resolve(relPath).normalize();
                if (!target.startsWith(externalDir.normalize()) || !Files.isRegularFile(target)) {
                    throw new IOException("Pack file not found: " + target);
                }
                return Files.readString(target, StandardCharsets.UTF_8);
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

        if (externalPacksRoot != null && Files.isDirectory(externalPacksRoot)) {
            try (Stream<Path> dirs = Files.list(externalPacksRoot)) {
                for (Path dir : dirs.filter(Files::isDirectory).sorted().toList()) {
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

        for (String relPath : spec.files()) {
            if (!isSafePackRelPath(relPath)) continue;
            String content = spec.readFile(relPath);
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
        res.addProperty("default_behavior", spec.defaultBehavior());
        res.add("cognition_hooks", hooksArr);
        return res;
    }

    public static JsonObject resetToTabulaRasa(Path workspaceDir, boolean keepLearnedSkills) throws IOException {
        List<String> cleanFolders = new ArrayList<>(List.of("motor", "mechanics", "queries", "cognition", "behaviors"));
        if (!keepLearnedSkills) {
            cleanFolders.add("skills");
        }
        int deletedFiles = 0;
        for (String folder : cleanFolders) {
            Path dir = workspaceDir.resolve(folder);
            if (!Files.isDirectory(dir)) continue;
            try (Stream<Path> s = Files.list(dir)) {
                for (Path p : s.toList()) {
                    if (Files.isRegularFile(p) && p.getFileName().toString().endsWith(".js")) {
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

    /**
     * Resolves the pack-declared default behavior module for {@code profileId}, falling back cleanly
     * to {@code behaviors/kernel} for {@code tabula_rasa} or unknown profiles.
     */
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
        if (externalPacksRoot != null) {
            Path dir = externalPacksRoot.resolve(packId).normalize();
            if (dir.startsWith(externalPacksRoot.normalize()) && Files.isDirectory(dir)) {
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
        Path packJson = dir.resolve("pack.json");
        String version = "1.0.0";
        String kind = "profile";
        String description = "External skill pack '" + packId + "'";
        String defaultBehavior = "behaviors/kernel";
        List<String> hooks = new ArrayList<>();
        List<String> files = new ArrayList<>();

        if (Files.isRegularFile(packJson)) {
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
                            if (isSafePackRelPath(rel) && Files.isRegularFile(dir.resolve(rel))) {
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
                if (!Files.isDirectory(subDir)) continue;
                try (Stream<Path> s = Files.list(subDir)) {
                    for (Path p : s.filter(f -> Files.isRegularFile(f) && f.getFileName().toString().endsWith(".js")).sorted().toList()) {
                        files.add(sub + "/" + p.getFileName().toString());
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
        String rest = s.substring("cognition/".length());
        return (!rest.isEmpty() && !rest.contains("/")) ? s : "";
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
        while (s.startsWith("/")) s = s.substring(1);
        return s;
    }

    private static boolean isSafePackRelPath(String rel) {
        if (rel == null || rel.isBlank() || rel.contains("..") || !rel.endsWith(".js")) return false;
        for (String sub : PACK_SUBDIRS) {
            if (rel.startsWith(sub + "/")) {
                String rest = rel.substring(sub.length() + 1);
                return !rest.isEmpty() && !rest.contains("/");
            }
        }
        return false;
    }
}
