package dev.minefriend.memory;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WorldMapServiceTest {

    @AfterEach
    void flushDiskIo() {
        AtomicFileStore.flushAll();
    }

    @Test
    void sharedLayerMergesZonesAndRespectsRemoval(@TempDir Path tmp) {
        WorldMapService shared = WorldMapService.forExactFile(tmp.resolve("shared/world_map.json"));
        WorldMapService vex = new WorldMapService(tmp.resolve("companions/vex"), shared);
        WorldMapService nova = new WorldMapService(tmp.resolve("companions/nova"), shared);

        JsonObject saved = vex.upsertZone(
                "team_base", "base", "minecraft:overworld",
                10, 60, 10, 20, 70, 20, true, new int[]{15, 64, 10}, "Shared home", true
        );
        assertTrue(saved.get("shared").getAsBoolean());

        assertTrue(nova.isProtected("minecraft:overworld", 15, 64, 15));
        JsonArray novaZones = JsonParser.parseString(nova.getZonesJson("minecraft:overworld", "base")).getAsJsonArray();
        assertEquals(1, novaZones.size());
        assertTrue(novaZones.get(0).getAsJsonObject().get("shared").getAsBoolean());

        assertTrue(nova.removeZone("team_base"));
        assertFalse(vex.isProtected("minecraft:overworld", 15, 64, 15));
    }

    @Test
    void passiveContainerSightDoesNotOverwriteInspectedItems(@TempDir Path tmp) {
        WorldMapService map = new WorldMapService(tmp);
        map.recordContainer("minecraft:overworld", 1, 64, 2, "minecraft:chest", Map.of("minecraft:diamond", 5), true);
        map.recordContainer("minecraft:overworld", 1, 64, 2, "minecraft:chest", null, false);

        JsonArray found = JsonParser.parseString(map.findItemInContainersJson("diamond", "minecraft:overworld")).getAsJsonArray();
        assertEquals(1, found.size());
        assertEquals(5, found.get(0).getAsJsonObject().get("count").getAsInt());
    }

    @Test
    void protectedZoneNeverEvictedBeforeUnprotectedZones(@TempDir Path tmp) {
        WorldMapService map = new WorldMapService(tmp);
        map.upsertZone("core_base", "base", "minecraft:overworld", 0, 60, 0, 10, 70, 10, true, null, "Keep safe");

        for (int i = 0; i < 140; i++) {
            map.upsertZone("temp_" + i, "temp", "minecraft:overworld", 100 + i, 60, 0, 101 + i, 70, 1, false, null, "");
        }
        assertTrue(map.isProtected("minecraft:overworld", 5, 65, 5));
    }

    @Test
    void recoversFromCorruptPrimaryUsingBakBackup(@TempDir Path tmp) throws Exception {
        Path ws = tmp.resolve("bot");
        WorldMapService map = new WorldMapService(ws);
        map.upsertPoi("bed1", "bed", "minecraft:overworld", 10, 64, 10, "Bed 1", null, false);
        map.flush();
        map.upsertPoi("bed2", "bed", "minecraft:overworld", 12, 64, 12, "Bed 2", null, false);
        map.flush();

        Path mapFile = ws.resolve("memory/world_map.json");
        assertTrue(Files.exists(ws.resolve("memory/world_map.json.bak")));
        Files.writeString(mapFile, "{corrupt json", StandardCharsets.UTF_8);

        WorldMapService reloaded = new WorldMapService(ws);
        JsonArray pois = JsonParser.parseString(reloaded.getPoisJson("bed", "minecraft:overworld", true)).getAsJsonArray();
        assertTrue(pois.size() >= 1);
    }
}
