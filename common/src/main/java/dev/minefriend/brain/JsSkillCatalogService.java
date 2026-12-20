package dev.minefriend.brain;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Stream;

/**
 * Leaf-level, thread-safe skill catalog and module mtime scanner extracted from {@link JsBrainEngine}.
 * Holds zero back-reference to {@link JsBrainEngine} to eliminate lock-order cycles.
 * Supports bounded nested module paths (e.g. {@code skills/modx/crusher.js}).
 */
final class JsSkillCatalogService {
    private static final int MAX_WALK_DEPTH = 3;
    private static final int MAX_MODULES_PER_FOLDER = 256;
    private static final long CATALOG_TTL_MS = 30_000L;

    record SkillCatalogSnapshot(JsonArray catalog, Set<String> availableSkillIds, long revision, long dirStamp, long atMs) {}

    private final Path workspaceDir;
    private final ExecutorService reloadExecutor;
    private final Set<String> defaultBehaviorNames;
    private final List<String> scriptFolders;

    private final AtomicLong skillCatalogRevision = new AtomicLong(1L);
    private final Object catalogLock = new Object();
    private volatile SkillCatalogSnapshot cachedSkillSnapshot = null;
    private final AtomicBoolean skillCatalogRefreshing = new AtomicBoolean(false);

    JsSkillCatalogService(
            Path workspaceDir,
            ExecutorService reloadExecutor,
            Set<String> defaultBehaviorNames,
            List<String> scriptFolders
    ) {
        this.workspaceDir = workspaceDir;
        this.reloadExecutor = reloadExecutor;
        this.defaultBehaviorNames = defaultBehaviorNames != null ? Set.copyOf(defaultBehaviorNames) : Set.of();
        this.scriptFolders = scriptFolders != null ? List.copyOf(scriptFolders) : List.of();
    }

    void invalidate() {
        this.skillCatalogRevision.incrementAndGet();
    }

    void prewarmAsync() {
        if (reloadExecutor == null || reloadExecutor.isShutdown()) return;
        if (!skillCatalogRefreshing.compareAndSet(false, true)) return;
        try {
            reloadExecutor.execute(() -> {
                try {
                    SkillCatalogSnapshot rebuilt = buildSnapshot(skillCatalogRevision.get(), System.currentTimeMillis());
                    synchronized (catalogLock) {
                        this.cachedSkillSnapshot = rebuilt;
                    }
                } catch (Throwable ignored) {
                } finally {
                    skillCatalogRefreshing.set(false);
                }
            });
        } catch (Throwable ignored) {
            skillCatalogRefreshing.set(false);
        }
    }

    Set<String> getAvailableSkillIdsSnapshot() {
        SkillCatalogSnapshot snap = getOrBuildSnapshot(false);
        return snap != null ? snap.availableSkillIds() : Set.of();
    }

    JsonArray buildSkillCatalogJson() {
        SkillCatalogSnapshot snap = getOrBuildSnapshot(true);
        return snap != null ? snap.catalog().deepCopy() : new JsonArray();
    }

    SkillCatalogSnapshot getOrBuildSnapshot(boolean allowSyncRebuild) {
        long nowMs = System.currentTimeMillis();
        long rev = skillCatalogRevision.get();
        SkillCatalogSnapshot cur = cachedSkillSnapshot;
        if (!allowSyncRebuild) {
            if (cur == null) {
                prewarmAsync();
                return null;
            }
            if (cur.revision() != rev || (nowMs - cur.atMs()) >= CATALOG_TTL_MS) {
                prewarmAsync();
            }
            return cur;
        }
        long stamp = computeDirsStamp();
        if (cur != null) {
            boolean sameVersion = cur.revision() == rev && cur.dirStamp() == stamp;
            if (sameVersion) {
                if ((nowMs - cur.atMs()) >= CATALOG_TTL_MS) {
                    prewarmAsync();
                }
                return cur;
            }
        }
        synchronized (catalogLock) {
            cur = cachedSkillSnapshot;
            if (cur != null && cur.revision() == rev && cur.dirStamp() == stamp && (nowMs - cur.atMs()) < CATALOG_TTL_MS) {
                return cur;
            }
            SkillCatalogSnapshot rebuilt = buildSnapshot(rev, nowMs);
            cachedSkillSnapshot = rebuilt;
            return rebuilt;
        }
    }

    private SkillCatalogSnapshot buildSnapshot(long rev, long nowMs) {
        JsonArray out = new JsonArray();
        Set<String> availableIds = new LinkedHashSet<>();
        appendSkillEntries(out, "skills", true, Set.of());
        appendSkillEntries(out, "projects", true, Set.of());
        appendSkillEntries(out, "mechanics", false, Set.of());
        appendSkillEntries(out, "motor", false, Set.of());
        appendSkillEntries(out, "behaviors", false, Set.of("kernel", "body_reflexes"));
        for (var el : out) {
            if (el.isJsonObject() && el.getAsJsonObject().has("module")) {
                availableIds.add(el.getAsJsonObject().get("module").getAsString());
            }
        }
        return new SkillCatalogSnapshot(out, Set.copyOf(availableIds), rev, computeDirsStamp(), nowMs);
    }

    private long computeDirsStamp() {
        long h = 1125899906842597L;
        for (String sub : new String[]{"skills", "mechanics", "motor", "behaviors", "projects", "queries", "cognition"}) {
            Path dir = workspaceDir.resolve(sub);
            try {
                if (Files.isDirectory(dir)) {
                    h = 31L * h + Files.getLastModifiedTime(dir).toMillis();
                }
            } catch (IOException ignored) {
            }
        }
        return h;
    }

    void appendSkillEntries(JsonArray out, String folder, boolean forceLearned, Set<String> skipNames) {
        Path dir = workspaceDir.resolve(folder).normalize();
        if (!Files.isDirectory(dir)) return;
        try (Stream<Path> s = Files.walk(dir, MAX_WALK_DEPTH)) {
            List<Path> files = s.filter(f -> Files.isRegularFile(f) && f.getFileName().toString().endsWith(".js"))
                    .sorted()
                    .limit(MAX_MODULES_PER_FOLDER)
                    .toList();
            for (Path p : files) {
                String relInFolder = dir.relativize(p).toString().replace('\\', '/');
                String relNoExt = relInFolder.substring(0, relInFolder.length() - 3);
                if (skipNames.contains(relNoExt)) continue;

                boolean isCoreKernel = "behaviors".equals(folder) && ("kernel".equals(relNoExt) || "body_reflexes".equals(relNoExt));
                boolean isVanillaDefault = "behaviors".equals(folder)
                        && DefaultBrainLibrary.hasInstalledPack(workspaceDir, SkillPackService.PACK_VANILLA_SURVIVAL)
                        && defaultBehaviorNames.contains(relNoExt);
                boolean learned = forceLearned || ("behaviors".equals(folder) && !isCoreKernel && !isVanillaDefault);
                String summary = "";
                String provides = "";
                String paramsHint = "";
                String limits = "";

                try (var reader = Files.newBufferedReader(p, StandardCharsets.UTF_8)) {
                    for (int lineNo = 0; lineNo < 16; lineNo++) {
                        String line = reader.readLine();
                        if (line == null) break;
                        String trimmed = line.trim();
                        if (trimmed.startsWith("//")) {
                            String body = trimmed.substring(2).trim();
                            if (body.startsWith("@skill:")) {
                                summary = body.substring(7).trim();
                            } else if (body.startsWith("@provides:")) {
                                provides = body.substring(10).trim();
                            } else if (body.startsWith("@params:")) {
                                paramsHint = body.substring(8).trim();
                            } else if (body.startsWith("@limits:")) {
                                limits = body.substring(8).trim();
                            }
                        } else if (!trimmed.isEmpty() && !trimmed.startsWith("/*") && !trimmed.startsWith("*")) {
                            break;
                        }
                    }
                } catch (IOException ignored) {
                }

                if ("behaviors".equals(folder) && !learned && summary.isEmpty()) {
                    continue;
                }

                JsonObject entry = new JsonObject();
                entry.addProperty("module", folder + "/" + relNoExt);
                if (learned) entry.addProperty("learned", true);
                if (!summary.isEmpty()) entry.addProperty("summary", summary);
                if (!provides.isEmpty()) entry.addProperty("provides", provides);
                if (!paramsHint.isEmpty()) entry.addProperty("params", paramsHint);
                if (!limits.isEmpty()) entry.addProperty("limits", limits);
                out.add(entry);
            }
        } catch (IOException ignored) {
        }
    }

    JsonArray listJsModules(String subFolder) {
        JsonArray arr = new JsonArray();
        Path dir = workspaceDir.resolve(subFolder).normalize();
        if (!Files.isDirectory(dir)) return arr;
        try (Stream<Path> s = Files.walk(dir, MAX_WALK_DEPTH)) {
            s.filter(p -> Files.isRegularFile(p) && p.getFileName().toString().endsWith(".js"))
                    .sorted()
                    .limit(MAX_MODULES_PER_FOLDER)
                    .forEach(p -> {
                        String rel = dir.relativize(p).toString().replace('\\', '/');
                        arr.add(subFolder + "/" + rel.substring(0, rel.length() - 3));
                    });
        } catch (IOException ignored) {
        }
        return arr;
    }

    Map<String, Long> scanAllModuleMtimes() {
        Map<String, Long> mtimes = new HashMap<>();
        Path normalizedRoot = workspaceDir.normalize();
        for (String sub : scriptFolders) {
            Path dir = normalizedRoot.resolve(sub);
            if (!Files.isDirectory(dir)) continue;
            try (Stream<Path> s = Files.walk(dir, MAX_WALK_DEPTH)) {
                for (Path p : s.filter(f -> Files.isRegularFile(f) && f.getFileName().toString().endsWith(".js"))
                        .limit(MAX_MODULES_PER_FOLDER)
                        .toList()) {
                    String rel = normalizedRoot.relativize(p).toString().replace('\\', '/');
                    if (rel.endsWith(".js")) {
                        mtimes.put(rel.substring(0, rel.length() - 3), Files.getLastModifiedTime(p).toMillis());
                    }
                }
            } catch (IOException ignored) {
            }
        }
        return mtimes;
    }
}
