package dev.minefriend.world;

import dev.minefriend.brain.BotActuatorApi;
import dev.minefriend.brain.BotCognitionBridges;
import dev.minefriend.brain.BotHardwareBridge;
import dev.minefriend.brain.BotSensorsApi;
import dev.minefriend.brain.JsBrainEngine;
import dev.minefriend.navigation.VoxelPathfinder;
import net.minecraft.core.BlockPos;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BodyPrimitivesTest {

    @AfterEach
    void cleanupSounds() {
        WorldSoundTracker.clearAll();
    }

    @Test
    void soundTrackerRespectsCapAgeDistanceAndDimension() {
        String ow = "minecraft:overworld";
        String nether = "minecraft:the_nether";
        long now = 100_000L;

        // Push 70 sounds -> oldest 6 should be evicted (cap = 64)
        for (int i = 0; i < 70; i++) {
            WorldSoundTracker.record(ow, "minecraft:entity.zombie.ambient#" + i, "hostile", 10.0, 64.0, 10.0, 1.0f, 1.0f, now + i);
        }
        List<WorldSoundTracker.RecordedSound> latest = WorldSoundTracker.query(ow, 10.0, 64.0, 10.0, 15_000, 32.0, 64, now + 70);
        assertEquals(64, latest.size());
        assertEquals("minecraft:entity.zombie.ambient#69", latest.get(0).soundId());
        assertEquals("minecraft:entity.zombie.ambient#6", latest.get(63).soundId());

        // Far away (volume 3.0 -> 48m audible range) & quiet (volume 0.15 -> 16m audible) & wrong dimension checks
        WorldSoundTracker.record(ow, "minecraft:entity.creeper.primed", "hostile", 50.0, 64.0, 10.0, 3.0f, 1.0f, now + 80);
        WorldSoundTracker.record(ow, "minecraft:block.stone.step", "neutral", 30.0, 64.0, 10.0, 0.15f, 1.0f, now + 81);
        WorldSoundTracker.record(nether, "minecraft:entity.ghast.scream", "hostile", 10.0, 64.0, 10.0, 1.0f, 1.0f, now + 80);

        List<WorldSoundTracker.RecordedSound> nearNow = WorldSoundTracker.query(ow, 10.0, 64.0, 10.0, 5_000, 16.0, 64, now + 85);
        assertEquals(62, nearNow.size()); // Two new overworld sounds evicted #6 and #7, leaving 62 nearby sounds outside 16m

        List<WorldSoundTracker.RecordedSound> wideNow = WorldSoundTracker.query(ow, 10.0, 64.0, 10.0, 5_000, 64.0, 64, now + 85);
        assertEquals(63, wideNow.size()); // Quiet stone.step at 20m (audible 16m) filtered out; loud 3.0f creeper at 40m (audible 48m) kept
        assertEquals("minecraft:entity.creeper.primed", wideNow.get(0).soundId());

        List<WorldSoundTracker.RecordedSound> expired = WorldSoundTracker.query(ow, 10.0, 64.0, 10.0, 200, 64.0, 64, now + 10_000);
        assertTrue(expired.isEmpty());
    }

    @Test
    void pathOptionsDefaultsAndNullSafeFindPathEx() {
        assertTrue(VoxelPathfinder.PathOptions.DEFAULT.allowWater());
        assertTrue(VoxelPathfinder.PathOptions.DEFAULT.allowDoors());
        assertTrue(VoxelPathfinder.PathOptions.DEFAULT.avoidHazards());
        assertEquals(3, VoxelPathfinder.PathOptions.DEFAULT.maxDrop());
        assertTrue(VoxelPathfinder.PathOptions.DEFAULT.allowPartial());

        VoxelPathfinder.PathResult res = VoxelPathfinder.findPathEx(
                null,
                new BlockPos(0, 64, 0),
                new BlockPos(10, 64, 10),
                500,
                1.5,
                VoxelPathfinder.PathOptions.DEFAULT
        );
        assertFalse(res.complete());
        assertFalse(res.partial());
        assertTrue(res.waypoints().isEmpty());
    }

    @Test
    void jsSandboxAllowsNewBodyViewClasses() throws Exception {
        var method = JsBrainEngine.class.getDeclaredMethod("isAllowedSandboxClass", String.class);
        method.setAccessible(true);

        String[] allowedClasses = {
                BotHardwareBridge.StatusEffectView.class.getName(),
                BotHardwareBridge.LastDamageView.class.getName(),
                BotHardwareBridge.FluidView.class.getName(),
                BotHardwareBridge.SoundEventView.class.getName(),
                BotHardwareBridge.MerchantOfferView.class.getName(),
                BotHardwareBridge.PathResultView.class.getName(),
                BotHardwareBridge.ContainerSlotLayoutView.class.getName(),
                BotActuatorApi.class.getName(),
                BotSensorsApi.class.getName(),
                BotCognitionBridges.class.getName(),
                BotCognitionBridges.StateBridgeApi.class.getName(),
                BotCognitionBridges.MapBridgeApi.class.getName(),
                BotCognitionBridges.PeersApi.class.getName(),
                BotCognitionBridges.EventsApi.class.getName()
        };
        for (String cls : allowedClasses) {
            assertTrue((Boolean) method.invoke(null, cls), "Sandbox must allow " + cls);
        }

        String[] deniedClasses = {
                "dev.minefriend.brain.BridgeTickState",
                "dev.minefriend.brain.BotVisionScanner",
                "dev.minefriend.brain.JsSandboxRuntime",
                "dev.minefriend.brain.JsBrainEngine",
                "dev.minefriend.brain.JsTaskQueue",
                "dev.minefriend.brain.JsCoreShims"
        };
        for (String cls : deniedClasses) {
            assertFalse((Boolean) method.invoke(null, cls), "Sandbox must deny internal class " + cls);
        }
    }

    @Test
    void pathfinderDeadlineTimeoutAndAdmissibleStepCosts() {
        VoxelPathfinder.PathResult timedOutRes = VoxelPathfinder.findPathEx(
                null,
                BlockPos.ZERO,
                new BlockPos(10, 64, 10),
                128,
                1.0,
                VoxelPathfinder.PathOptions.DEFAULT,
                true,
                System.nanoTime() - 1_000_000L
        );
        assertFalse(timedOutRes.complete());
        assertFalse(timedOutRes.partial());
        assertTrue(timedOutRes.timedOut());
        assertTrue(timedOutRes.waypoints().isEmpty());

        VoxelPathfinder.PathResult compat4Arg = new VoxelPathfinder.PathResult(false, false, 3.0, List.of());
        assertFalse(compat4Arg.timedOut());

        double diag = VoxelPathfinder.diagonalMoveCost();
        assertTrue(diag >= Math.hypot(1.0, 1.0) && diag < 1.42, "Admissible diagonal cost out of bounds: " + diag);

        double drop1 = VoxelPathfinder.dropMoveCost(1.0, 1);
        double drop2 = VoxelPathfinder.dropMoveCost(1.0, 2);
        assertTrue(drop1 >= Math.hypot(1.0, 1) && drop2 >= Math.hypot(1.0, 2));
        assertTrue(drop2 < 1.0 + drop1 + 1.0, "Direct 2-block drop must stay cheaper than extra detour");
    }

    @Test
    void nullSafeGenericFluidAndFriendRaycastOverload() throws Exception {
        assertFalse(VoxelPathfinder.isFluid(null, BlockPos.ZERO));
        assertFalse(VoxelPathfinder.isPassable(null, BlockPos.ZERO, VoxelPathfinder.PathOptions.DEFAULT));

        java.lang.reflect.Method friendRay1 = BotHardwareBridge.FriendApi.class.getMethod("raycastLook", double.class);
        java.lang.reflect.Method friendRay2 = BotHardwareBridge.FriendApi.class.getMethod("raycastLook", double.class, boolean.class);
        assertEquals(BotHardwareBridge.LookHitView.class, friendRay1.getReturnType());
        assertEquals(BotHardwareBridge.LookHitView.class, friendRay2.getReturnType());
    }
}
