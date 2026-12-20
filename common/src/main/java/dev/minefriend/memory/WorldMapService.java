package dev.minefriend.memory;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.minefriend.Constants;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * Persistent structured spatial world map stored per companion at {@code memory/world_map.json}.
 * Holds three entity categories:
 * - {@code zones}: 3D AABB regions (base, farm, mine, etc.) with {@code protected} flags and optional {@code entrance}.
 * - {@code containers}: indexed chests/barrels/furnaces keyed by {@code <dimension>:<x>,<y>,<z>}.
 *   Passive scans only register location/kind without overwriting inspected contents; opening a container sets {@code inspected=true}.
 * - {@code pois}: points of interest (ore, cave, hazard, spawner, bed, station, portal, route) with optional {@code depleted}.
 */
public final class WorldMapService {
    private static final Gson PRETTY_GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final Gson COMPACT_GSON = new GsonBuilder().create();

    private static final int MAP_VERSION = 1;
    private static final int MAX_ZONES = 128;
    private static final int MAX_CONTAINERS = 256;
    private static final int MAX_POIS = 512;
    private static final long SOFT_SAVE_DEBOUNCE_MS = 3000L;

    private final Path memoryDir;
    private final Path mapFile;
    private final WorldMapService sharedLayer;

    private JsonObject root;
    private long lastSaveMs = 0L;
    private boolean dirty = false;

    public WorldMapService(Path workspaceDir) {
        this(workspaceDir, null);
    }

    public WorldMapService(Path workspaceDir, WorldMapService sharedLayer) {
        this(workspaceDir.resolve("memory"), workspaceDir.resolve("memory").resolve("world_map.json"), sharedLayer);
    }

    private WorldMapService(Path memoryDir, Path mapFile, WorldMapService sharedLayer) {
        this.memoryDir = memoryDir;
        this.mapFile = mapFile;
        this.sharedLayer = sharedLayer;
        load();
    }

    public static WorldMapService forExactFile(Path mapFile) {
        Path abs = mapFile.toAbsolutePath();
        return new WorldMapService(abs.getParent(), abs, null);
    }

    private synchronized void load() {
        try {
            Files.createDirectories(memoryDir);
        } catch (IOException e) {
            Constants.LOG.warn("Failed creating memory directory for world_map", e);
        }

        String raw = AtomicFileStore.readStringWithBackupFallback(mapFile, s -> {
            try {
                JsonElement parsed = JsonParser.parseString(s);
                return parsed != null && parsed.isJsonObject();
            } catch (Exception e) {
                return false;
            }
        });
        JsonObject loaded = raw != null ? JsonParser.parseString(raw).getAsJsonObject() : null;
        this.root = loaded != null ? loaded : new JsonObject();
        ensureStructure();
        if (!Files.exists(mapFile)) {
            saveImmediate();
            AtomicFileStore.flush(mapFile);
        }
    }

    private void ensureStructure() {
        if (!root.has("version") || !root.get("version").isJsonPrimitive()) {
            root.addProperty("version", MAP_VERSION);
        }
        if (!root.has("zones") || !root.get("zones").isJsonArray()) {
            root.add("zones", new JsonArray());
        }
        if (!root.has("containers") || !root.get("containers").isJsonArray()) {
            root.add("containers", new JsonArray());
        }
        if (!root.has("pois") || !root.get("pois").isJsonArray()) {
            root.add("pois", new JsonArray());
        }
    }

    // ==================== ZONES ====================

    public synchronized boolean isProtected(String dimension, int x, int y, int z) {
        String normDim = normalizeDim(dimension);
        JsonArray zones = root.getAsJsonArray("zones");
        for (JsonElement el : zones) {
            if (!el.isJsonObject()) continue;
            JsonObject zObj = el.getAsJsonObject();
            if (!boolOr(zObj, "protected", false)) continue;
            String zDim = normalizeDim(strOr(zObj, "dimension", "minecraft:overworld"));
            if (!normDim.isEmpty() && !zDim.equals(normDim)) continue;
            if (pointInsideZone(zObj, x, y, z)) {
                return true;
            }
        }
        return sharedLayer != null && sharedLayer.isProtected(dimension, x, y, z);
    }

    private static boolean pointInsideZone(JsonObject zObj, int x, int y, int z) {
        if (!zObj.has("min") || !zObj.get("min").isJsonArray() || !zObj.has("max") || !zObj.get("max").isJsonArray()) {
            return false;
        }
        JsonArray mn = zObj.getAsJsonArray("min");
        JsonArray mx = zObj.getAsJsonArray("max");
        if (mn.size() < 3 || mx.size() < 3) return false;
        int minX = mn.get(0).getAsInt();
        int minY = mn.get(1).getAsInt();
        int minZ = mn.get(2).getAsInt();
        int maxX = mx.get(0).getAsInt();
        int maxY = mx.get(1).getAsInt();
        int maxZ = mx.get(2).getAsInt();
        return x >= Math.min(minX, maxX) && x <= Math.max(minX, maxX)
                && y >= Math.min(minY, maxY) && y <= Math.max(minY, maxY)
                && z >= Math.min(minZ, maxZ) && z <= Math.max(minZ, maxZ);
    }

    private synchronized List<JsonObject> snapshotZones(String filterDim, String filterKind, boolean isSharedLayer) {
        List<JsonObject> list = new ArrayList<>();
        for (JsonElement el : root.getAsJsonArray("zones")) {
            if (!el.isJsonObject()) continue;
            JsonObject zObj = el.getAsJsonObject();
            if (!filterDim.isEmpty() && !normalizeDim(strOr(zObj, "dimension", "minecraft:overworld")).equals(filterDim)) {
                continue;
            }
            if (!filterKind.isEmpty() && !strOr(zObj, "kind", "").toLowerCase(Locale.ROOT).contains(filterKind)) {
                continue;
            }
            JsonObject copy = zObj.deepCopy();
            copy.addProperty("shared", isSharedLayer);
            list.add(copy);
        }
        return list;
    }

    private synchronized JsonArray getZonesMerged(String dimensionOrNull, String kindOrNull) {
        String filterDim = (dimensionOrNull == null || dimensionOrNull.isBlank()) ? "" : normalizeDim(dimensionOrNull);
        String filterKind = (kindOrNull == null || kindOrNull.isBlank()) ? "" : kindOrNull.trim().toLowerCase(Locale.ROOT);
        Map<String, JsonObject> byId = new LinkedHashMap<>();
        for (JsonObject local : snapshotZones(filterDim, filterKind, false)) {
            String key = strOr(local, "id", "").toLowerCase(Locale.ROOT);
            byId.put(key, local);
        }
        if (sharedLayer != null) {
            for (JsonObject shared : sharedLayer.snapshotZones(filterDim, filterKind, true)) {
                String key = strOr(shared, "id", "").toLowerCase(Locale.ROOT);
                byId.put(key, shared);
            }
        }
        JsonArray out = new JsonArray();
        for (JsonObject z : byId.values()) out.add(z);
        return out;
    }

    public synchronized String getZonesJson(String dimensionOrNull, String kindOrNull) {
        return COMPACT_GSON.toJson(getZonesMerged(dimensionOrNull, kindOrNull));
    }

    public synchronized JsonObject upsertZone(
            String id,
            String kind,
            String dimension,
            int minX, int minY, int minZ,
            int maxX, int maxY, int maxZ,
            boolean isProtected,
            int[] entranceOrNull,
            String note
    ) {
        return upsertZone(id, kind, dimension, minX, minY, minZ, maxX, maxY, maxZ, isProtected, entranceOrNull, note, false);
    }

    public synchronized JsonObject upsertZone(
            String id,
            String kind,
            String dimension,
            int minX, int minY, int minZ,
            int maxX, int maxY, int maxZ,
            boolean isProtected,
            int[] entranceOrNull,
            String note,
            boolean shared
    ) {
        if (shared && sharedLayer != null) {
            JsonObject saved = sharedLayer.upsertZone(
                    id, kind, dimension, minX, minY, minZ, maxX, maxY, maxZ, isProtected, entranceOrNull, note, false);
            removeZoneLocal(strOr(saved, "id", id));
            saved.addProperty("shared", true);
            return saved;
        }

        String cleanId = (id == null || id.isBlank())
                ? "zone_" + UUID.randomUUID().toString().substring(0, 8)
                : id.trim();
        String cleanKind = (kind == null || kind.isBlank()) ? "zone" : kind.trim();
        String cleanDim = normalizeDim(dimension);
        int loX = Math.min(minX, maxX), hiX = Math.max(minX, maxX);
        int loY = Math.min(minY, maxY), hiY = Math.max(minY, maxY);
        int loZ = Math.min(minZ, maxZ), hiZ = Math.max(minZ, maxZ);

        JsonArray minArr = new JsonArray();
        minArr.add(loX);
        minArr.add(loY);
        minArr.add(loZ);

        JsonArray maxArr = new JsonArray();
        maxArr.add(hiX);
        maxArr.add(hiY);
        maxArr.add(hiZ);

        JsonObject zoneObj = null;
        JsonArray zones = root.getAsJsonArray("zones");
        for (JsonElement el : zones) {
            if (!el.isJsonObject()) continue;
            JsonObject cand = el.getAsJsonObject();
            if (cleanId.equalsIgnoreCase(strOr(cand, "id", ""))) {
                zoneObj = cand;
                break;
            }
        }
        boolean isNew = (zoneObj == null);
        if (isNew) {
            zoneObj = new JsonObject();
            zones.add(zoneObj);
        }

        zoneObj.addProperty("id", cleanId);
        zoneObj.addProperty("kind", cleanKind);
        zoneObj.addProperty("dimension", cleanDim);
        zoneObj.add("min", minArr);
        zoneObj.add("max", maxArr);
        zoneObj.addProperty("protected", isProtected);
        if (entranceOrNull != null && entranceOrNull.length >= 3) {
            JsonArray ent = new JsonArray();
            ent.add(entranceOrNull[0]);
            ent.add(entranceOrNull[1]);
            ent.add(entranceOrNull[2]);
            zoneObj.add("entrance", ent);
        }
        zoneObj.addProperty("note", note == null ? "" : note.trim());
        zoneObj.addProperty("updatedAtMs", System.currentTimeMillis());

        if (isNew) {
            trimZonesLocked(zones);
        }
        saveImmediate();
        JsonObject out = zoneObj.deepCopy();
        out.addProperty("shared", false);
        return out;
    }

    public synchronized boolean upsertZoneFromJson(String jsonStr, String defaultDim) {
        if (jsonStr == null || jsonStr.isBlank()) return false;
        try {
            JsonObject obj = JsonParser.parseString(jsonStr).getAsJsonObject();
            String id = strOr(obj, "id", strOr(obj, "name", ""));
            String kind = strOr(obj, "kind", "zone");
            String dim = strOr(obj, "dimension", defaultDim);
            int[] min = readIntVec3(obj.get("min"));
            int[] max = readIntVec3(obj.get("max"));
            if (min == null && obj.has("x") && obj.has("z")) {
                int cx = intOr(obj, "x", 0);
                int cy = intOr(obj, "y", 64);
                int cz = intOr(obj, "z", 0);
                int r = Math.max(0, intOr(obj, "radius", 8));
                int h = Math.max(0, intOr(obj, "height", 8));
                min = new int[]{cx - r, cy - 2, cz - r};
                max = new int[]{cx + r, cy + h, cz + r};
            }
            if (min == null || max == null) {
                return false;
            }
            boolean isProt = boolOr(obj, "protected", true);
            boolean shared = boolOr(obj, "shared", isProt);
            int[] entrance = readIntVec3(obj.get("entrance"));
            String note = strOr(obj, "note", "");
            upsertZone(id, kind, dim, min[0], min[1], min[2], max[0], max[1], max[2], isProt, entrance, note, shared);
            return true;
        } catch (Exception e) {
            Constants.LOG.warn("upsertZoneFromJson failed: {}", e.getMessage());
            return false;
        }
    }

    private synchronized boolean removeZoneLocal(String id) {
        if (id == null || id.isBlank()) return false;
        String target = id.trim();
        JsonArray zones = root.getAsJsonArray("zones");
        for (int i = zones.size() - 1; i >= 0; i--) {
            JsonElement el = zones.get(i);
            if (!el.isJsonObject()) continue;
            if (target.equalsIgnoreCase(strOr(el.getAsJsonObject(), "id", ""))) {
                zones.remove(i);
                saveImmediate();
                return true;
            }
        }
        return false;
    }

    public synchronized boolean removeZone(String id) {
        boolean localRemoved = removeZoneLocal(id);
        boolean sharedRemoved = sharedLayer != null && sharedLayer.removeZone(id);
        return localRemoved || sharedRemoved;
    }

    // ==================== CONTAINERS ====================

    public synchronized JsonObject recordContainer(
            String dimension,
            int x, int y, int z,
            String kind,
            Map<String, Integer> itemsOrNull,
            boolean replaceItems
    ) {
        return recordContainer(dimension, x, y, z, kind, itemsOrNull, replaceItems, false);
    }

    public synchronized JsonObject recordContainer(
            String dimension,
            int x, int y, int z,
            String kind,
            Map<String, Integer> itemsOrNull,
            boolean replaceItems,
            boolean shared
    ) {
        if (shared && sharedLayer != null) {
            JsonObject saved = sharedLayer.recordContainer(dimension, x, y, z, kind, itemsOrNull, replaceItems, false);
            saved.addProperty("shared", true);
            return saved;
        }

        String cleanDim = normalizeDim(dimension);
        String key = containerKey(cleanDim, x, y, z);
        String cleanKind = kind == null ? "" : kind.trim();
        long now = System.currentTimeMillis();

        JsonArray containers = root.getAsJsonArray("containers");
        JsonObject entry = null;
        for (JsonElement el : containers) {
            if (!el.isJsonObject()) continue;
            JsonObject cand = el.getAsJsonObject();
            if (key.equals(strOr(cand, "key", ""))) {
                entry = cand;
                break;
            }
        }

        boolean isNew = (entry == null);
        boolean changed = isNew || replaceItems;

        if (isNew) {
            entry = new JsonObject();
            entry.addProperty("key", key);
            entry.addProperty("dimension", cleanDim);
            entry.addProperty("x", x);
            entry.addProperty("y", y);
            entry.addProperty("z", z);
            entry.addProperty("kind", cleanKind.isEmpty() ? "container" : cleanKind);
            entry.addProperty("inspected", false);
            entry.add("items", new JsonObject());
            entry.addProperty("empty", true);
            entry.addProperty("updatedAtMs", now);
            containers.add(entry);
        } else if (!cleanKind.isEmpty() && !cleanKind.equals(strOr(entry, "kind", ""))) {
            entry.addProperty("kind", cleanKind);
            changed = true;
        }

        if (replaceItems) {
            JsonObject itemsObj = new JsonObject();
            if (itemsOrNull != null) {
                for (Map.Entry<String, Integer> e : itemsOrNull.entrySet()) {
                    if (e.getKey() == null || e.getKey().isBlank() || e.getValue() == null || e.getValue() <= 0) {
                        continue;
                    }
                    itemsObj.addProperty(e.getKey().trim(), e.getValue());
                }
            }
            entry.addProperty("inspected", true);
            entry.add("items", itemsObj);
            entry.addProperty("empty", itemsObj.size() == 0);
            entry.addProperty("updatedAtMs", now);
        } else if (!isNew) {
            // Passive sight update: NEVER overwrite inspected contents!
            if (now - longOr(entry, "updatedAtMs", 0L) >= 30_000L) {
                entry.addProperty("updatedAtMs", now);
                changed = true;
            }
        }

        if (isNew) {
            trimContainersLocked(containers);
        }
        if (replaceItems || isNew || changed) {
            saveThrottled();
        }
        JsonObject out = entry.deepCopy();
        out.addProperty("shared", false);
        return out;
    }

    public synchronized boolean recordContainerFromJson(String jsonStr, String defaultDim) {
        if (jsonStr == null || jsonStr.isBlank()) return false;
        try {
            JsonObject obj = JsonParser.parseString(jsonStr).getAsJsonObject();
            if (!obj.has("x") || !obj.has("y") || !obj.has("z")) return false;
            String dim = strOr(obj, "dimension", defaultDim);
            int x = obj.get("x").getAsInt();
            int y = obj.get("y").getAsInt();
            int z = obj.get("z").getAsInt();
            String kind = strOr(obj, "kind", "");
            boolean inspected = boolOr(obj, "inspected", obj.has("items") && obj.get("items").isJsonObject());
            boolean shared = boolOr(obj, "shared", inspected);
            Map<String, Integer> itemsMap = null;
            if (inspected && obj.has("items") && obj.get("items").isJsonObject()) {
                itemsMap = new LinkedHashMap<>();
                for (Map.Entry<String, JsonElement> e : obj.getAsJsonObject("items").entrySet()) {
                    if (e.getValue().isJsonPrimitive() && e.getValue().getAsJsonPrimitive().isNumber()) {
                        itemsMap.put(e.getKey(), e.getValue().getAsInt());
                    }
                }
            }
            recordContainer(dim, x, y, z, kind, itemsMap, inspected, shared);
            return true;
        } catch (Exception e) {
            Constants.LOG.warn("recordContainerFromJson failed: {}", e.getMessage());
            return false;
        }
    }

    public synchronized boolean removeContainer(String dimension, int x, int y, int z) {
        return removeContainerByKey(containerKey(normalizeDim(dimension), x, y, z));
    }

    private synchronized boolean removeContainerLocalByKey(String key) {
        if (key == null || key.isBlank()) return false;
        String target = key.trim();
        JsonArray containers = root.getAsJsonArray("containers");
        for (int i = containers.size() - 1; i >= 0; i--) {
            JsonElement el = containers.get(i);
            if (!el.isJsonObject()) continue;
            if (target.equals(strOr(el.getAsJsonObject(), "key", ""))) {
                containers.remove(i);
                saveImmediate();
                return true;
            }
        }
        return false;
    }

    public synchronized boolean removeContainerByKey(String key) {
        boolean localRemoved = removeContainerLocalByKey(key);
        boolean sharedRemoved = sharedLayer != null && sharedLayer.removeContainerByKey(key);
        return localRemoved || sharedRemoved;
    }

    private synchronized List<JsonObject> snapshotContainers(String filterDim, String filterKind, boolean isSharedLayer) {
        List<JsonObject> list = new ArrayList<>();
        for (JsonElement el : root.getAsJsonArray("containers")) {
            if (!el.isJsonObject()) continue;
            JsonObject c = el.getAsJsonObject();
            if (!filterDim.isEmpty() && !normalizeDim(strOr(c, "dimension", "minecraft:overworld")).equals(filterDim)) {
                continue;
            }
            if (!filterKind.isEmpty() && !strOr(c, "kind", "").toLowerCase(Locale.ROOT).contains(filterKind)) {
                continue;
            }
            JsonObject copy = c.deepCopy();
            copy.addProperty("shared", isSharedLayer);
            list.add(copy);
        }
        return list;
    }

    private synchronized JsonArray getContainersMerged(String dimensionOrNull, String kindOrNull) {
        String filterDim = (dimensionOrNull == null || dimensionOrNull.isBlank()) ? "" : normalizeDim(dimensionOrNull);
        String filterKind = (kindOrNull == null || kindOrNull.isBlank()) ? "" : kindOrNull.trim().toLowerCase(Locale.ROOT);
        Map<String, JsonObject> byKey = new LinkedHashMap<>();
        for (JsonObject local : snapshotContainers(filterDim, filterKind, false)) {
            byKey.put(strOr(local, "key", ""), local);
        }
        if (sharedLayer != null) {
            for (JsonObject shared : sharedLayer.snapshotContainers(filterDim, filterKind, true)) {
                String k = strOr(shared, "key", "");
                JsonObject prev = byKey.get(k);
                if (prev == null) {
                    byKey.put(k, shared);
                } else {
                    boolean prevInsp = boolOr(prev, "inspected", false);
                    boolean shInsp = boolOr(shared, "inspected", false);
                    if ((shInsp && !prevInsp) || (shInsp == prevInsp && longOr(shared, "updatedAtMs", 0L) >= longOr(prev, "updatedAtMs", 0L))) {
                        byKey.put(k, shared);
                    }
                }
            }
        }
        JsonArray out = new JsonArray();
        for (JsonObject c : byKey.values()) out.add(c);
        return out;
    }

    public synchronized String getContainersJson(String dimensionOrNull, String kindOrNull) {
        return COMPACT_GSON.toJson(getContainersMerged(dimensionOrNull, kindOrNull));
    }

    public synchronized String findItemInContainersJson(String itemSubstr, String dimensionOrNull) {
        String needle = itemSubstr == null ? "" : itemSubstr.trim().toLowerCase(Locale.ROOT);
        if (needle.isEmpty()) return "[]";

        List<JsonObject> matches = new ArrayList<>();
        for (JsonElement el : getContainersMerged(dimensionOrNull, null)) {
            if (!el.isJsonObject()) continue;
            JsonObject c = el.getAsJsonObject();
            String dim = normalizeDim(strOr(c, "dimension", "minecraft:overworld"));
            if (!c.has("items") || !c.get("items").isJsonObject()) continue;
            JsonObject items = c.getAsJsonObject("items");
            for (Map.Entry<String, JsonElement> entry : items.entrySet()) {
                if (!entry.getValue().isJsonPrimitive() || !entry.getValue().getAsJsonPrimitive().isNumber()) continue;
                int count = entry.getValue().getAsInt();
                if (count <= 0) continue;
                String itemId = entry.getKey();
                if (itemId.toLowerCase(Locale.ROOT).contains(needle)) {
                    JsonObject hit = new JsonObject();
                    hit.addProperty("key", strOr(c, "key", ""));
                    hit.addProperty("dimension", dim);
                    hit.addProperty("x", intOr(c, "x", 0));
                    hit.addProperty("y", intOr(c, "y", 0));
                    hit.addProperty("z", intOr(c, "z", 0));
                    hit.addProperty("kind", strOr(c, "kind", ""));
                    hit.addProperty("item", itemId);
                    hit.addProperty("count", count);
                    hit.addProperty("shared", boolOr(c, "shared", false));
                    hit.addProperty("updatedAtMs", longOr(c, "updatedAtMs", 0L));
                    matches.add(hit);
                }
            }
        }
        matches.sort(Comparator.comparingInt((JsonObject o) -> intOr(o, "count", 0)).reversed());
        JsonArray out = new JsonArray();
        for (JsonObject m : matches) out.add(m);
        return COMPACT_GSON.toJson(out);
    }

    // ==================== POIS ====================

    public synchronized JsonObject upsertPoi(
            String idOrNull,
            String kind,
            String dimension,
            int x, int y, int z,
            String note,
            JsonObject metaOrNull,
            boolean depleted
    ) {
        return upsertPoi(idOrNull, kind, dimension, x, y, z, note, metaOrNull, depleted, false);
    }

    public synchronized JsonObject upsertPoi(
            String idOrNull,
            String kind,
            String dimension,
            int x, int y, int z,
            String note,
            JsonObject metaOrNull,
            boolean depleted,
            boolean shared
    ) {
        if (shared && sharedLayer != null) {
            JsonObject saved = sharedLayer.upsertPoi(idOrNull, kind, dimension, x, y, z, note, metaOrNull, depleted, false);
            removePoiLocal(strOr(saved, "id", idOrNull));
            saved.addProperty("shared", true);
            return saved;
        }

        String cleanKind = (kind == null || kind.isBlank()) ? "poi" : kind.trim().toLowerCase(Locale.ROOT);
        String cleanDim = normalizeDim(dimension);
        String explicitId = idOrNull == null ? "" : idOrNull.trim();
        String cleanNote = note == null ? "" : note.trim();
        long now = System.currentTimeMillis();

        JsonArray pois = root.getAsJsonArray("pois");
        JsonObject existing = null;

        if (!explicitId.isEmpty()) {
            for (JsonElement el : pois) {
                if (!el.isJsonObject()) continue;
                JsonObject cand = el.getAsJsonObject();
                if (explicitId.equalsIgnoreCase(strOr(cand, "id", ""))) {
                    existing = cand;
                    break;
                }
            }
        } else {
            for (JsonElement el : pois) {
                if (!el.isJsonObject()) continue;
                JsonObject cand = el.getAsJsonObject();
                if (!cleanKind.equalsIgnoreCase(strOr(cand, "kind", ""))) continue;
                if (!cleanDim.equals(normalizeDim(strOr(cand, "dimension", "minecraft:overworld")))) continue;
                int dist = Math.abs(intOr(cand, "x", 0) - x)
                        + Math.abs(intOr(cand, "y", 0) - y)
                        + Math.abs(intOr(cand, "z", 0) - z);
                if (dist <= 2) {
                    existing = cand;
                    break;
                }
            }
        }

        boolean isNew = (existing == null);
        String finalId = !explicitId.isEmpty()
                ? explicitId
                : (isNew ? (cleanKind + "@" + x + "," + y + "," + z) : strOr(existing, "id", cleanKind + "@" + x + "," + y + "," + z));

        boolean changed = isNew;
        JsonObject target = isNew ? new JsonObject() : existing;
        if (isNew) {
            pois.add(target);
        } else {
            if (!cleanKind.equals(strOr(target, "kind", ""))
                    || !cleanDim.equals(strOr(target, "dimension", ""))
                    || intOr(target, "x", 0) != x
                    || intOr(target, "y", 0) != y
                    || intOr(target, "z", 0) != z
                    || boolOr(target, "depleted", false) != depleted
                    || (!cleanNote.isEmpty() && !cleanNote.equals(strOr(target, "note", "")))
                    || (metaOrNull != null && metaOrNull.size() > 0)) {
                changed = true;
            }
        }

        target.addProperty("id", finalId);
        target.addProperty("kind", cleanKind);
        target.addProperty("dimension", cleanDim);
        target.addProperty("x", x);
        target.addProperty("y", y);
        target.addProperty("z", z);
        target.addProperty("depleted", depleted);
        target.addProperty("note", cleanNote.isEmpty() ? strOr(target, "note", "") : cleanNote);
        if (metaOrNull != null) {
            target.add("meta", metaOrNull.deepCopy());
        } else if (!target.has("meta") || !target.get("meta").isJsonObject()) {
            target.add("meta", new JsonObject());
        }

        if (isNew || changed || (now - longOr(target, "updatedAtMs", 0L) >= 30_000L)) {
            target.addProperty("updatedAtMs", now);
            changed = true;
        }

        if (isNew) {
            trimByOldest(pois, MAX_POIS, true);
        }

        if (!explicitId.isEmpty() || isNew || depleted || changed) {
            saveThrottled();
        }
        JsonObject out = target.deepCopy();
        out.addProperty("shared", false);
        return out;
    }

    public synchronized boolean upsertPoiFromJson(String jsonStr, String defaultDim) {
        if (jsonStr == null || jsonStr.isBlank()) return false;
        try {
            JsonObject obj = JsonParser.parseString(jsonStr).getAsJsonObject();
            if (!obj.has("x") || !obj.has("y") || !obj.has("z")) return false;
            String id = strOr(obj, "id", strOr(obj, "name", ""));
            String kind = strOr(obj, "kind", "poi");
            String dim = strOr(obj, "dimension", defaultDim);
            int x = obj.get("x").getAsInt();
            int y = obj.get("y").getAsInt();
            int z = obj.get("z").getAsInt();
            String note = strOr(obj, "note", strOr(obj, "text", ""));
            JsonObject meta = obj.has("meta") && obj.get("meta").isJsonObject()
                    ? obj.getAsJsonObject("meta") : null;
            boolean depleted = boolOr(obj, "depleted", false);
            boolean shared = boolOr(obj, "shared", false);
            upsertPoi(id, kind, dim, x, y, z, note, meta, depleted, shared);
            return true;
        } catch (Exception e) {
            Constants.LOG.warn("upsertPoiFromJson failed: {}", e.getMessage());
            return false;
        }
    }

    private synchronized boolean removePoiLocal(String id) {
        if (id == null || id.isBlank()) return false;
        String target = id.trim();
        JsonArray pois = root.getAsJsonArray("pois");
        for (int i = pois.size() - 1; i >= 0; i--) {
            JsonElement el = pois.get(i);
            if (!el.isJsonObject()) continue;
            if (target.equalsIgnoreCase(strOr(el.getAsJsonObject(), "id", ""))) {
                pois.remove(i);
                saveImmediate();
                return true;
            }
        }
        return false;
    }

    public synchronized boolean removePoi(String id) {
        boolean localRemoved = removePoiLocal(id);
        boolean sharedRemoved = sharedLayer != null && sharedLayer.removePoi(id);
        return localRemoved || sharedRemoved;
    }

    private synchronized List<JsonObject> snapshotPois(String filterKind, String filterDim, boolean includeDepleted, boolean isSharedLayer) {
        List<JsonObject> list = new ArrayList<>();
        for (JsonElement el : root.getAsJsonArray("pois")) {
            if (!el.isJsonObject()) continue;
            JsonObject p = el.getAsJsonObject();
            if (!includeDepleted && boolOr(p, "depleted", false)) continue;
            if (!filterDim.isEmpty() && !normalizeDim(strOr(p, "dimension", "minecraft:overworld")).equals(filterDim)) {
                continue;
            }
            if (!filterKind.isEmpty() && !strOr(p, "kind", "").toLowerCase(Locale.ROOT).contains(filterKind)) {
                continue;
            }
            JsonObject copy = p.deepCopy();
            copy.addProperty("shared", isSharedLayer);
            list.add(copy);
        }
        return list;
    }

    private synchronized JsonArray getPoisMerged(String kindOrNull, String dimensionOrNull, boolean includeDepleted) {
        String filterKind = (kindOrNull == null || kindOrNull.isBlank()) ? "" : kindOrNull.trim().toLowerCase(Locale.ROOT);
        String filterDim = (dimensionOrNull == null || dimensionOrNull.isBlank()) ? "" : normalizeDim(dimensionOrNull);
        Map<String, JsonObject> byId = new LinkedHashMap<>();
        for (JsonObject local : snapshotPois(filterKind, filterDim, includeDepleted, false)) {
            byId.put(strOr(local, "id", "").toLowerCase(Locale.ROOT), local);
        }
        if (sharedLayer != null) {
            for (JsonObject shared : sharedLayer.snapshotPois(filterKind, filterDim, includeDepleted, true)) {
                byId.put(strOr(shared, "id", "").toLowerCase(Locale.ROOT), shared);
            }
        }
        JsonArray out = new JsonArray();
        for (JsonObject p : byId.values()) out.add(p);
        return out;
    }

    public synchronized String getPoisJson(String kindOrNull, String dimensionOrNull, boolean includeDepleted) {
        return COMPACT_GSON.toJson(getPoisMerged(kindOrNull, dimensionOrNull, includeDepleted));
    }

    public synchronized boolean removeEntry(String category, String idOrKey) {
        return removeEntry(category, idOrKey, null);
    }

    public synchronized boolean removeEntry(String category, String idOrKey, Boolean sharedOnlyOrNull) {
        if (idOrKey == null || idOrKey.isBlank()) return false;
        String cat = category == null ? "" : category.trim().toLowerCase(Locale.ROOT);
        if (Boolean.TRUE.equals(sharedOnlyOrNull)) {
            return sharedLayer != null && sharedLayer.removeEntry(category, idOrKey, null);
        }
        if (Boolean.FALSE.equals(sharedOnlyOrNull)) {
            if (cat.isEmpty()) {
                return removeZoneLocal(idOrKey) || removePoiLocal(idOrKey) || removeContainerLocalByKey(idOrKey);
            }
            return switch (cat) {
                case "zone", "zones" -> removeZoneLocal(idOrKey);
                case "container", "containers" -> removeContainerLocalByKey(idOrKey);
                case "poi", "pois" -> removePoiLocal(idOrKey);
                default -> false;
            };
        }
        if (cat.isEmpty()) {
            return removeZone(idOrKey) || removePoi(idOrKey) || removeContainerByKey(idOrKey);
        }
        return switch (cat) {
            case "zone", "zones" -> removeZone(idOrKey);
            case "container", "containers" -> removeContainerByKey(idOrKey);
            case "poi", "pois" -> removePoi(idOrKey);
            default -> false;
        };
    }

    // ==================== READ & PERSISTENCE ====================

    public synchronized JsonObject readSummaryJson() {
        JsonArray zones = getZonesMerged(null, null);
        int protectedZones = 0;
        for (JsonElement el : zones) {
            if (el.isJsonObject() && boolOr(el.getAsJsonObject(), "protected", false)) {
                protectedZones++;
            }
        }
        JsonArray containers = getContainersMerged(null, null);
        int inspectedContainers = 0;
        for (JsonElement el : containers) {
            if (el.isJsonObject() && boolOr(el.getAsJsonObject(), "inspected", false)) {
                inspectedContainers++;
            }
        }
        JsonArray pois = getPoisMerged(null, null, true);

        JsonObject s = new JsonObject();
        s.addProperty("zones", zones.size());
        s.addProperty("protected_zones", protectedZones);
        s.addProperty("containers", containers.size());
        s.addProperty("inspected_containers", inspectedContainers);
        s.addProperty("pois", pois.size());
        if (sharedLayer != null) {
            JsonObject sh = sharedLayer.readSummaryJson();
            s.addProperty("shared_zones", intOr(sh, "zones", 0));
            s.addProperty("shared_containers", intOr(sh, "containers", 0));
            s.addProperty("shared_pois", intOr(sh, "pois", 0));
        }
        return s;
    }

    public synchronized JsonObject readAllJson() {
        JsonObject out = new JsonObject();
        out.addProperty("version", MAP_VERSION);
        out.add("zones", getZonesMerged(null, null));
        out.add("containers", getContainersMerged(null, null));
        out.add("pois", getPoisMerged(null, null, true));
        out.add("summary", readSummaryJson());
        return out;
    }

    public synchronized void flush() {
        if (dirty || !Files.exists(mapFile)) {
            saveImmediate();
        }
        AtomicFileStore.flush(mapFile);
        if (sharedLayer != null) {
            sharedLayer.flush();
        }
    }

    private void saveThrottled() {
        dirty = true;
        long now = System.currentTimeMillis();
        if (now - lastSaveMs >= SOFT_SAVE_DEBOUNCE_MS) {
            saveImmediate();
        }
    }

    private void saveImmediate() {
        lastSaveMs = System.currentTimeMillis();
        dirty = false;
        AtomicFileStore.writeUtf8Async(mapFile, PRETTY_GSON.toJson(root) + "\n");
    }

    private static void trimZonesLocked(JsonArray zones) {
        while (zones.size() > MAX_ZONES) {
            int evictIdx = -1;
            long oldestUnprotected = Long.MAX_VALUE;
            int oldestAnyIdx = 0;
            long oldestAny = Long.MAX_VALUE;
            for (int i = 0; i < zones.size(); i++) {
                JsonElement el = zones.get(i);
                if (!el.isJsonObject()) {
                    evictIdx = i;
                    break;
                }
                JsonObject obj = el.getAsJsonObject();
                long ts = longOr(obj, "updatedAtMs", 0L);
                if (!boolOr(obj, "protected", false) && ts < oldestUnprotected) {
                    oldestUnprotected = ts;
                    evictIdx = i;
                }
                if (ts < oldestAny) {
                    oldestAny = ts;
                    oldestAnyIdx = i;
                }
            }
            zones.remove(evictIdx >= 0 ? evictIdx : oldestAnyIdx);
        }
    }

    public record LandmarkHit(String id, String kind, String name, String dimension, double x, double y, double z, String note) {}
    public record NearestLandmarksResult(List<String> insideZones, List<LandmarkHit> landmarks) {}
    public record RecallMapSnapshot(JsonArray zones, JsonArray containers, JsonArray pois) {}

    public NearestLandmarksResult findNearestLandmarks(String dimension, double x, double y, double z, int maxCount) {
        String normDim = normalizeDim(dimension);
        List<String> inside = new ArrayList<>();
        List<LandmarkHit> candidates = new ArrayList<>();
        collectLandmarksLocal(normDim, x, y, z, inside, candidates);
        if (sharedLayer != null) {
            sharedLayer.collectLandmarksLocal(normDim, x, y, z, inside, candidates);
        }
        // Deduplicate inside zones case-insensitively
        List<String> uniqueInside = new ArrayList<>();
        for (String zId : inside) {
            boolean dup = false;
            for (String existing : uniqueInside) {
                if (existing.equalsIgnoreCase(zId)) {
                    dup = true;
                    break;
                }
            }
            if (!dup) uniqueInside.add(zId);
        }
        candidates.sort(Comparator.comparingDouble(l -> {
            double dx = l.x() - x;
            double dy = l.y() - y;
            double dz = l.z() - z;
            return dx * dx + dy * dy + dz * dz;
        }));
        if (maxCount > 0 && candidates.size() > maxCount) {
            candidates = candidates.subList(0, maxCount);
        }
        return new NearestLandmarksResult(List.copyOf(uniqueInside), List.copyOf(candidates));
    }

    private synchronized void collectLandmarksLocal(
            String normDim,
            double x, double y, double z,
            List<String> insideOut,
            List<LandmarkHit> candidatesOut
    ) {
        int ix = (int) Math.floor(x);
        int iy = (int) Math.floor(y);
        int iz = (int) Math.floor(z);
        JsonArray zones = root.getAsJsonArray("zones");
        if (zones != null) {
            for (JsonElement el : zones) {
                if (el == null || !el.isJsonObject()) continue;
                JsonObject zObj = el.getAsJsonObject();
                String zDim = normalizeDim(strOr(zObj, "dimension", "minecraft:overworld"));
                if (!normDim.isEmpty() && !zDim.equals(normDim)) continue;
                String id = strOr(zObj, "id", "zone");
                if (pointInsideZone(zObj, ix, iy, iz)) {
                    insideOut.add(id);
                }
                int[] ent = readIntVec3(zObj.get("entrance"));
                double lx, ly, lz;
                if (ent != null) {
                    lx = ent[0];
                    ly = ent[1];
                    lz = ent[2];
                } else {
                    int[] mn = readIntVec3(zObj.get("min"));
                    int[] mx = readIntVec3(zObj.get("max"));
                    if (mn == null || mx == null) continue;
                    lx = (mn[0] + mx[0]) * 0.5;
                    ly = (mn[1] + mx[1]) * 0.5;
                    lz = (mn[2] + mx[2]) * 0.5;
                }
                candidatesOut.add(new LandmarkHit(id, strOr(zObj, "kind", "zone"), id, zDim, lx, ly, lz, strOr(zObj, "note", "")));
            }
        }
        JsonArray pois = root.getAsJsonArray("pois");
        if (pois != null) {
            for (JsonElement el : pois) {
                if (el == null || !el.isJsonObject()) continue;
                JsonObject pObj = el.getAsJsonObject();
                if (boolOr(pObj, "depleted", false)) continue;
                String pDim = normalizeDim(strOr(pObj, "dimension", "minecraft:overworld"));
                if (!normDim.isEmpty() && !pDim.equals(normDim)) continue;
                String id = strOr(pObj, "id", "poi");
                int[] pos = readIntVec3(pObj.get("pos"));
                double px = pos != null ? pos[0] : intOr(pObj, "x", 0);
                double py = pos != null ? pos[1] : intOr(pObj, "y", 64);
                double pz = pos != null ? pos[2] : intOr(pObj, "z", 0);
                candidatesOut.add(new LandmarkHit(id, strOr(pObj, "kind", "poi"), id, pDim, px, py, pz, strOr(pObj, "note", "")));
            }
        }
    }

    public RecallMapSnapshot snapshotRecallEntries() {
        JsonArray zones = new JsonArray();
        JsonArray containers = new JsonArray();
        JsonArray pois = new JsonArray();
        copyRecallArraysLocal(zones, containers, pois);
        if (sharedLayer != null) {
            sharedLayer.copyRecallArraysLocal(zones, containers, pois);
        }
        return new RecallMapSnapshot(zones, containers, pois);
    }

    private synchronized void copyRecallArraysLocal(JsonArray zOut, JsonArray cOut, JsonArray pOut) {
        JsonArray z = root.getAsJsonArray("zones");
        if (z != null) {
            for (JsonElement el : z) {
                if (el != null && el.isJsonObject()) zOut.add(el.deepCopy());
            }
        }
        JsonArray c = root.getAsJsonArray("containers");
        if (c != null) {
            for (JsonElement el : c) {
                if (el != null && el.isJsonObject()) cOut.add(el.deepCopy());
            }
        }
        JsonArray p = root.getAsJsonArray("pois");
        if (p != null) {
            for (JsonElement el : p) {
                if (el != null && el.isJsonObject()) pOut.add(el.deepCopy());
            }
        }
    }

    private static void trimContainersLocked(JsonArray containers) {
        while (containers.size() > MAX_CONTAINERS) {
            int evictIdx = -1;
            long oldestUninspected = Long.MAX_VALUE;
            int oldestAnyIdx = 0;
            long oldestAny = Long.MAX_VALUE;
            for (int i = 0; i < containers.size(); i++) {
                JsonElement el = containers.get(i);
                if (!el.isJsonObject()) {
                    evictIdx = i;
                    break;
                }
                JsonObject obj = el.getAsJsonObject();
                long ts = longOr(obj, "updatedAtMs", 0L);
                if (!boolOr(obj, "inspected", false) && ts < oldestUninspected) {
                    oldestUninspected = ts;
                    evictIdx = i;
                }
                if (ts < oldestAny) {
                    oldestAny = ts;
                    oldestAnyIdx = i;
                }
            }
            containers.remove(evictIdx >= 0 ? evictIdx : oldestAnyIdx);
        }
    }

    private static void trimByOldest(JsonArray arr, int maxSize, boolean preferDepleted) {
        while (arr.size() > maxSize) {
            int evictIdx = -1;
            long oldestPref = Long.MAX_VALUE;
            int oldestAnyIdx = 0;
            long oldestAny = Long.MAX_VALUE;
            for (int i = 0; i < arr.size(); i++) {
                JsonElement el = arr.get(i);
                if (!el.isJsonObject()) {
                    evictIdx = i;
                    break;
                }
                JsonObject obj = el.getAsJsonObject();
                long ts = longOr(obj, "updatedAtMs", 0L);
                if (preferDepleted && boolOr(obj, "depleted", false) && ts < oldestPref) {
                    oldestPref = ts;
                    evictIdx = i;
                }
                if (ts < oldestAny) {
                    oldestAny = ts;
                    oldestAnyIdx = i;
                }
            }
            arr.remove(evictIdx >= 0 ? evictIdx : oldestAnyIdx);
        }
    }

    private static String normalizeDim(String dim) {
        if (dim == null || dim.isBlank()) return "minecraft:overworld";
        String d = dim.trim();
        return d.contains(":") ? d : ("minecraft:" + d);
    }

    private static String containerKey(String normDim, int x, int y, int z) {
        return normDim + ":" + x + "," + y + "," + z;
    }

    private static int[] readIntVec3(JsonElement el) {
        if (el == null || !el.isJsonArray()) return null;
        JsonArray arr = el.getAsJsonArray();
        if (arr.size() < 3) return null;
        try {
            return new int[]{
                    (int) Math.floor(arr.get(0).getAsDouble()),
                    (int) Math.floor(arr.get(1).getAsDouble()),
                    (int) Math.floor(arr.get(2).getAsDouble())
            };
        } catch (Exception e) {
            return null;
        }
    }

    private static String strOr(JsonObject obj, String key, String def) {
        return obj.has(key) && obj.get(key).isJsonPrimitive() ? obj.get(key).getAsString() : def;
    }

    private static int intOr(JsonObject obj, String key, int def) {
        return obj.has(key) && obj.get(key).isJsonPrimitive() && obj.get(key).getAsJsonPrimitive().isNumber()
                ? obj.get(key).getAsInt() : def;
    }

    private static long longOr(JsonObject obj, String key, long def) {
        return obj.has(key) && obj.get(key).isJsonPrimitive() && obj.get(key).getAsJsonPrimitive().isNumber()
                ? obj.get(key).getAsLong() : def;
    }

    private static boolean boolOr(JsonObject obj, String key, boolean def) {
        return obj.has(key) && obj.get(key).isJsonPrimitive() && obj.get(key).getAsJsonPrimitive().isBoolean()
                ? obj.get(key).getAsBoolean() : def;
    }
}
