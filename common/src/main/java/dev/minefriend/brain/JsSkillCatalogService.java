package dev.minefriend.brain;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Stream;

/**
 * Leaf-level, thread-safe skill & query catalog and module mtime scanner extracted from {@link JsBrainEngine}.
 * Holds zero back-reference to {@link JsBrainEngine} to eliminate lock-order cycles.
 * Supports bounded nested module paths (e.g. {@code skills/modx/crusher.js}).
 */
public final class JsSkillCatalogService {
    private static final int MAX_WALK_DEPTH = 3;
    private static final int MAX_MODULES_PER_FOLDER = 256;
    private static final int MAX_SCAN_BYTES = 65_536;
    private static final int MAX_HEADER_LINES = 32;
    private static final int MAX_EXTRACTED_DEPS = 12;
    private static final int MAX_COMPACT_INDEX_BYTES = 6_144;
    private static final int MAX_COMPACT_INDEX_ITEMS = 60;
    private static final long CATALOG_TTL_MS = 30_000L;
    private static final Gson COMPACT_GSON = new Gson();

    public record SkillCatalogSnapshot(
            JsonArray catalog,
            JsonArray queriesCatalog,
            JsonArray cognitionCatalog,
            Set<String> availableSkillIds,
            long revision,
            long dirStamp,
            long atMs
    ) {}

    private final Path workspaceDir;
    private final ExecutorService reloadExecutor;
    private final Set<String> defaultBehaviorNames;
    private final List<String> scriptFolders;

    private final AtomicLong skillCatalogRevision = new AtomicLong(1L);
    private final Object catalogLock = new Object();
    private volatile SkillCatalogSnapshot cachedSkillSnapshot = null;
    private final AtomicBoolean skillCatalogRefreshing = new AtomicBoolean(false);

    public JsSkillCatalogService(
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

    JsonArray buildQueriesCatalogJson() {
        SkillCatalogSnapshot snap = getOrBuildSnapshot(true);
        return snap != null ? snap.queriesCatalog().deepCopy() : new JsonArray();
    }

    /**
     * Non-blocking snapshot access for zero-disk-I/O 20Hz JS {@code ctx.state.recall}.
     */
    public SkillCatalogSnapshot getCachedSnapshotNonBlocking() {
        return getOrBuildSnapshot(false);
    }

    /**
     * Compact structural skills index for {@code wait_for_event} wakeups and default snapshots.
     * Deliberately excludes volatile ok/fail counters so routine task completions don't bust the hash.
     * Includes {@code queries/*} and custom {@code cognition/*} and allocates slots fairly across
     * folders so one large folder cannot starve {@code mechanics/*}, {@code motor/*}, or {@code queries/*}.
     */
    public JsonArray buildCompactSkillsIndexJson(SkillStatsService statsOrNull) {
        SkillCatalogSnapshot snap = getOrBuildSnapshot(true);
        JsonArray out = new JsonArray();
        if (snap == null) return out;

        String[] bucketOrder = {"skills", "projects", "mechanics", "motor", "behaviors", "queries", "cognition"};
        Map<String, java.util.List<JsonObject>> buckets = new java.util.LinkedHashMap<>();
        for (String b : bucketOrder) {
            buckets.put(b, new java.util.ArrayList<>());
        }

        for (int i = 0; i < snap.catalog().size(); i++) {
            JsonElement el = snap.catalog().get(i);
            if (el == null || !el.isJsonObject()) continue;
            JsonObject src = el.getAsJsonObject();
            String mod = src.has("module") && src.get("module").isJsonPrimitive() ? src.get("module").getAsString() : "";
            if (mod.isEmpty()) continue;
            String folder = extractFolderKey(mod);
            JsonObject compact = buildCompactEntry(src, mod, null, statsOrNull);
            buckets.computeIfAbsent(folder, k -> new java.util.ArrayList<>()).add(compact);
        }
        for (int i = 0; i < snap.queriesCatalog().size(); i++) {
            JsonElement el = snap.queriesCatalog().get(i);
            if (el == null || !el.isJsonObject()) continue;
            JsonObject src = el.getAsJsonObject();
            String mod = src.has("module") && src.get("module").isJsonPrimitive() ? src.get("module").getAsString() : "";
            if (mod.isEmpty()) continue;
            buckets.get("queries").add(buildCompactEntry(src, mod, "query", statsOrNull));
        }
        if (snap.cognitionCatalog() != null) {
            for (int i = 0; i < snap.cognitionCatalog().size(); i++) {
                JsonElement el = snap.cognitionCatalog().get(i);
                if (el == null || !el.isJsonObject()) continue;
                JsonObject src = el.getAsJsonObject();
                String mod = src.has("module") && src.get("module").isJsonPrimitive() ? src.get("module").getAsString() : "";
                if (mod.isEmpty()) continue;
                buckets.get("cognition").add(buildCompactEntry(src, mod, "cognition", statsOrNull));
            }
        }

        // Fair allocation: round-robin reserve up to 4 entries across ALL buckets (incl. skills),
        // then fill remaining budget round-robin across buckets.
        Map<String, Integer> taken = new java.util.LinkedHashMap<>();
        int totalEntries = 0;
        for (Map.Entry<String, java.util.List<JsonObject>> e : buckets.entrySet()) {
            taken.put(e.getKey(), 0);
            totalEntries += e.getValue().size();
        }
        java.util.List<String> allBuckets = new java.util.ArrayList<>(buckets.keySet());
        int totalBytes = 2;
        int selectedCount = 0;
        int budgetBytes = MAX_COMPACT_INDEX_BYTES - 192;

        // Pass 1: round-robin reserve across all buckets so neither skills nor queries/cognition starve
        int reservePerBucket = 4;
        for (int slot = 0; slot < reservePerBucket && selectedCount < MAX_COMPACT_INDEX_ITEMS; slot++) {
            for (String b : allBuckets) {
                java.util.List<JsonObject> list = buckets.get(b);
                if (list == null || slot >= list.size()) continue;
                if (selectedCount >= MAX_COMPACT_INDEX_ITEMS) break;
                JsonObject item = list.get(slot);
                int entryBytes = COMPACT_GSON.toJson(item).getBytes(StandardCharsets.UTF_8).length + 2;
                if (totalBytes + entryBytes > budgetBytes && selectedCount > 0) continue;
                totalBytes += entryBytes;
                taken.put(b, slot + 1);
                selectedCount++;
            }
        }
        // Pass 2: round-robin remaining items across all buckets
        boolean progressed = true;
        while (progressed && selectedCount < MAX_COMPACT_INDEX_ITEMS) {
            progressed = false;
            for (String b : allBuckets) {
                java.util.List<JsonObject> list = buckets.get(b);
                if (list == null) continue;
                int idx = taken.getOrDefault(b, 0);
                if (idx >= list.size()) continue;
                if (selectedCount >= MAX_COMPACT_INDEX_ITEMS) break;
                JsonObject item = list.get(idx);
                int entryBytes = COMPACT_GSON.toJson(item).getBytes(StandardCharsets.UTF_8).length + 2;
                if (totalBytes + entryBytes > budgetBytes && selectedCount > 0) continue;
                totalBytes += entryBytes;
                taken.put(b, idx + 1);
                selectedCount++;
                progressed = true;
            }
        }

        // Emit in deterministic bucket order
        int omittedTotal = 0;
        JsonObject omittedByFolder = new JsonObject();
        for (String b : allBuckets) {
            java.util.List<JsonObject> list = buckets.get(b);
            if (list == null || list.isEmpty()) continue;
            int count = taken.getOrDefault(b, 0);
            for (int i = 0; i < count; i++) {
                out.add(list.get(i));
            }
            int omitted = list.size() - count;
            if (omitted > 0) {
                omittedTotal += omitted;
                omittedByFolder.addProperty(b, omitted);
            }
        }
        if (omittedTotal > 0) {
            JsonObject more = new JsonObject();
            more.addProperty("truncated", true);
            more.addProperty("omitted", omittedTotal);
            more.add("omitted_by_folder", omittedByFolder);
            out.add(more);
        }
        return out;
    }

    private static String extractFolderKey(String mod) {
        int slash = mod.indexOf('/');
        return slash > 0 ? mod.substring(0, slash) : "skills";
    }

    private static JsonObject buildCompactEntry(JsonObject src, String mod, String defaultTier, SkillStatsService statsOrNull) {
        JsonObject compact = new JsonObject();
        compact.addProperty("m", mod);
        if (src.has("params")) {
            String p = src.get("params").getAsString();
            if (p.length() > 140) p = p.substring(0, 137) + "...";
            compact.addProperty("p", p);
        }
        if (src.has("tier")) {
            compact.add("t", src.get("tier"));
        } else if (defaultTier != null) {
            compact.addProperty("t", defaultTier);
        }
        if (src.has("is_coroutine") && src.get("is_coroutine").getAsBoolean()) {
            compact.addProperty("coro", true);
        }
        if (src.has("library") && src.get("library").getAsBoolean()) {
            compact.addProperty("lib", true);
        }
        if (statsOrNull != null && statsOrNull.isModuleUnhealthy(mod)) {
            compact.addProperty("unhealthy", true);
        }
        return compact;
    }

    public String getCompactSkillsIndexHash(SkillStatsService statsOrNull) {
        return buildCompactSkillsIndexJson(statsOrNull).toString();
    }

    public SkillCatalogSnapshot getOrBuildSnapshot(boolean allowSyncRebuild) {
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
        JsonArray queriesOut = new JsonArray();
        JsonArray cognitionOut = new JsonArray();
        Set<String> availableIds = new LinkedHashSet<>();
        appendSkillEntries(out, "skills", true, Set.of());
        appendSkillEntries(out, "projects", true, Set.of());
        appendSkillEntries(out, "mechanics", false, Set.of());
        appendSkillEntries(out, "motor", false, Set.of());
        appendSkillEntries(out, "behaviors", false, Set.of("kernel", "body_reflexes"));
        appendQueryEntries(queriesOut);
        appendCognitionEntries(cognitionOut);
        for (var el : out) {
            if (el.isJsonObject() && el.getAsJsonObject().has("module")) {
                availableIds.add(el.getAsJsonObject().get("module").getAsString());
            }
        }
        return new SkillCatalogSnapshot(out, queriesOut, cognitionOut, Set.copyOf(availableIds), rev, computeDirsStamp(), nowMs);
    }

    private void appendCognitionEntries(JsonArray out) {
        Path dir = workspaceDir.resolve("cognition").normalize();
        if (!Files.isDirectory(dir)) return;
        try (Stream<Path> s = Files.walk(dir, MAX_WALK_DEPTH)) {
            List<Path> files = s.filter(f -> Files.isRegularFile(f) && f.getFileName().toString().endsWith(".js"))
                    .sorted()
                    .limit(MAX_MODULES_PER_FOLDER)
                    .toList();
            for (Path p : files) {
                String relInFolder = dir.relativize(p).toString().replace('\\', '/');
                String relNoExt = relInFolder.substring(0, relInFolder.length() - 3);
                if ("pipeline".equals(relNoExt)) continue;
                ParsedMeta meta = scanModuleFile(p);
                JsonObject entry = new JsonObject();
                entry.addProperty("module", "cognition/" + relNoExt);
                if (!meta.summary.isEmpty()) entry.addProperty("summary", meta.summary);
                if (!meta.paramsHint.isEmpty()) entry.addProperty("params", meta.paramsHint);
                if (!meta.provides.isEmpty()) entry.addProperty("provides", meta.provides);
                if (!meta.limits.isEmpty()) entry.addProperty("limits", meta.limits);
                entry.addProperty("tier", !meta.tier.isEmpty() ? meta.tier : "cognition");
                if (meta.isCoroutine) entry.addProperty("is_coroutine", true);
                if (meta.isLibrary) entry.addProperty("library", true);
                if (!meta.deps.isEmpty()) {
                    JsonArray depsArr = new JsonArray();
                    for (String d : meta.deps) depsArr.add(d);
                    entry.add("deps", depsArr);
                }
                out.add(entry);
            }
        } catch (IOException ignored) {
        }
    }

    private void appendQueryEntries(JsonArray out) {
        Path dir = workspaceDir.resolve("queries").normalize();
        if (!Files.isDirectory(dir)) return;
        try (Stream<Path> s = Files.walk(dir, MAX_WALK_DEPTH)) {
            List<Path> files = s.filter(f -> Files.isRegularFile(f) && f.getFileName().toString().endsWith(".js"))
                    .sorted()
                    .limit(MAX_MODULES_PER_FOLDER)
                    .toList();
            for (Path p : files) {
                String relInFolder = dir.relativize(p).toString().replace('\\', '/');
                String relNoExt = relInFolder.substring(0, relInFolder.length() - 3);
                ParsedMeta meta = scanModuleFile(p);
                JsonObject entry = new JsonObject();
                entry.addProperty("module", "queries/" + relNoExt);
                String summary = !meta.querySummary.isEmpty() ? meta.querySummary : meta.summary;
                if (!summary.isEmpty()) entry.addProperty("summary", summary);
                if (!meta.paramsHint.isEmpty()) entry.addProperty("params", meta.paramsHint);
                if (!meta.provides.isEmpty()) entry.addProperty("provides", meta.provides);
                if (!meta.limits.isEmpty()) entry.addProperty("limits", meta.limits);
                out.add(entry);
            }
        } catch (IOException ignored) {
        }
    }

    private long computeDirsStamp() {
        long h = 1125899906842597L;
        Set<String> folders = new LinkedHashSet<>(scriptFolders);
        folders.add("queries");
        folders.add("cognition");
        for (String sub : folders) {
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
                ParsedMeta meta = scanModuleFile(p);
                String summary = meta.summary;
                if ("behaviors".equals(folder) && !learned && summary.isEmpty()) {
                    continue;
                }

                String inferredTier = switch (folder) {
                    case "motor" -> "primitive";
                    case "projects" -> "oneshot";
                    case "skills", "mechanics" -> "composite";
                    default -> "";
                };
                String finalTier = !meta.tier.isEmpty() ? meta.tier : (meta.isLibrary ? "library" : inferredTier);

                JsonObject entry = new JsonObject();
                entry.addProperty("module", folder + "/" + relNoExt);
                if (learned) entry.addProperty("learned", true);
                if (!summary.isEmpty()) entry.addProperty("summary", summary);
                if (!meta.provides.isEmpty()) entry.addProperty("provides", meta.provides);
                if (!meta.paramsHint.isEmpty()) entry.addProperty("params", meta.paramsHint);
                if (!meta.limits.isEmpty()) entry.addProperty("limits", meta.limits);
                if (!finalTier.isEmpty()) entry.addProperty("tier", finalTier);
                if (meta.isLibrary) entry.addProperty("library", true);
                if (meta.isCoroutine) entry.addProperty("is_coroutine", true);
                if (!meta.deps.isEmpty()) {
                    JsonArray depsArr = new JsonArray();
                    for (String d : meta.deps) depsArr.add(d);
                    entry.add("deps", depsArr);
                }
                if (("skills".equals(folder) || "projects".equals(folder))
                        && meta.paramsHint.isEmpty() && !meta.isLibrary && !"library".equalsIgnoreCase(finalTier)) {
                    entry.addProperty("missing_params_doc", true);
                }
                out.add(entry);
            }
        } catch (IOException ignored) {
        }
    }

    public static final class ParsedMeta {
        public String summary = "";
        public String querySummary = "";
        public String provides = "";
        public String paramsHint = "";
        public String limits = "";
        public String tier = "";
        public boolean isLibrary = false;
        public boolean isCoroutine = false;
        public final Set<String> deps = new LinkedHashSet<>();
    }

    public static ParsedMeta scanModuleFile(Path p) {
        try (InputStream in = Files.newInputStream(p)) {
            byte[] buf = in.readNBytes(MAX_SCAN_BYTES);
            return scanModuleSource(new String(buf, StandardCharsets.UTF_8));
        } catch (IOException ignored) {
            return new ParsedMeta();
        }
    }

    public static ParsedMeta scanModuleSource(String source) {
        ParsedMeta meta = new ParsedMeta();
        if (source == null || source.isEmpty()) return meta;

        // 1. Header tag scan (first 32 lines, stopping at first code statement)
        int pos = 0;
        int len = source.length();
        for (int lineNo = 0; lineNo < MAX_HEADER_LINES && pos < len; lineNo++) {
            int nl = source.indexOf('\n', pos);
            String line = (nl >= 0 ? source.substring(pos, nl) : source.substring(pos)).trim();
            pos = (nl >= 0) ? nl + 1 : len;
            if (line.isEmpty()) continue;
            if (line.startsWith("//")) {
                String body = line.substring(2).trim();
                parseMetaTag(meta, body);
            } else if (line.startsWith("/*") || line.startsWith("*")) {
                String body = line.startsWith("/*") ? line.substring(2).trim() : line.substring(1).trim();
                if (body.endsWith("*/")) body = body.substring(0, body.length() - 2).trim();
                parseMetaTag(meta, body);
            } else {
                break;
            }
        }

        // 2. Bounded linear comment/string-aware body scan for require("...") and coroutine markers
        int i = 0;
        boolean inLineComment = false;
        boolean inBlockComment = false;
        char inString = 0;
        StringBuilder ident = new StringBuilder(16);
        char prevNonWs = 0;

        while (i < len) {
            char c = source.charAt(i);
            if (inLineComment) {
                if (c == '\n') inLineComment = false;
                i++;
                continue;
            }
            if (inBlockComment) {
                if (c == '*' && i + 1 < len && source.charAt(i + 1) == '/') {
                    inBlockComment = false;
                    i += 2;
                } else {
                    i++;
                }
                continue;
            }
            if (inString != 0) {
                if (c == '\\' && i + 1 < len) {
                    i += 2;
                    continue;
                }
                if (c == inString) {
                    inString = 0;
                }
                i++;
                continue;
            }
            if (c == '/' && i + 1 < len) {
                char nxt = source.charAt(i + 1);
                if (nxt == '/') {
                    inLineComment = true;
                    i += 2;
                    continue;
                }
                if (nxt == '*') {
                    inBlockComment = true;
                    i += 2;
                    continue;
                }
            }
            if (c == '"' || c == '\'' || c == '`') {
                inString = c;
                ident.setLength(0);
                i++;
                continue;
            }
            if (Character.isJavaIdentifierPart(c)) {
                ident.append(c);
                i++;
                continue;
            }
            if (ident.length() > 0) {
                String word = ident.toString();
                ident.setLength(0);
                if ("require".equals(word) && meta.deps.size() < MAX_EXTRACTED_DEPS) {
                    int k = skipWs(source, i, len);
                    if (k < len && source.charAt(k) == '(') {
                        k = skipWs(source, k + 1, len);
                        if (k < len && (source.charAt(k) == '"' || source.charAt(k) == '\'')) {
                            char q = source.charAt(k);
                            int endQ = source.indexOf(q, k + 1);
                            if (endQ > k + 1 && endQ - k <= 96) {
                                int afterQ = skipWs(source, endQ + 1, len);
                                if (afterQ < len && source.charAt(afterQ) == ')') {
                                    String req = source.substring(k + 1, endQ).trim().replace('\\', '/');
                                    while (req.startsWith("./")) req = req.substring(2);
                                    if (req.endsWith(".js")) req = req.substring(0, req.length() - 3);
                                    if (!req.isEmpty() && !req.startsWith("core/")) {
                                        meta.deps.add(req);
                                    }
                                }
                            }
                        }
                    }
                } else if ("function".equals(word) && !meta.isCoroutine) {
                    int k = skipWs(source, i, len);
                    if (k < len && source.charAt(k) == '*') {
                        meta.isCoroutine = true;
                    }
                } else if (("run".equals(word) || "tick".equals(word)) && prevNonWs == '*' && !meta.isCoroutine) {
                    int k = skipWs(source, i, len);
                    if (k < len && source.charAt(k) == '(') {
                        meta.isCoroutine = true;
                    }
                }
            }
            if (!Character.isWhitespace(c)) {
                prevNonWs = c;
            }
            i++;
        }
        return meta;
    }

    private static int skipWs(String s, int i, int len) {
        while (i < len && Character.isWhitespace(s.charAt(i))) i++;
        return i;
    }

    private static void parseMetaTag(ParsedMeta meta, String body) {
        if (body.startsWith("@skill:")) {
            if (meta.summary.isEmpty()) meta.summary = body.substring(7).trim();
        } else if (body.startsWith("@query:")) {
            if (meta.querySummary.isEmpty()) meta.querySummary = body.substring(7).trim();
        } else if (body.startsWith("@provides:")) {
            if (meta.provides.isEmpty()) meta.provides = body.substring(10).trim();
        } else if (body.startsWith("@params:")) {
            if (meta.paramsHint.isEmpty()) meta.paramsHint = body.substring(8).trim();
        } else if (body.startsWith("@limits:")) {
            if (meta.limits.isEmpty()) meta.limits = body.substring(8).trim();
        } else if (body.startsWith("@tier:")) {
            String t = body.substring(6).trim();
            if (t.length() > 24) t = t.substring(0, 24);
            meta.tier = t;
            if ("library".equalsIgnoreCase(t)) meta.isLibrary = true;
        } else if ("@library".equals(body) || body.startsWith("@library ") || body.startsWith("@library:") || body.startsWith("@library\t")) {
            meta.isLibrary = true;
        } else if (body.startsWith("@deps:")) {
            String raw = body.substring(6).trim();
            for (String part : raw.split("[,\\s]+")) {
                String clean = part.trim().replace('\\', '/');
                if (!clean.isEmpty() && meta.deps.size() < MAX_EXTRACTED_DEPS) {
                    meta.deps.add(clean);
                }
            }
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
