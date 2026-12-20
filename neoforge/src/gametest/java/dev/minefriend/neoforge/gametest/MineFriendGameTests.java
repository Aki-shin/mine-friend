package dev.minefriend.neoforge.gametest;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.authlib.GameProfile;
import dev.minefriend.Constants;
import dev.minefriend.brain.BotHardwareBridge;
import dev.minefriend.events.EventBusQueue;
import dev.minefriend.events.GameEvent;
import dev.minefriend.server.CompanionPerceptionMonitor;
import dev.minefriend.server.CompanionServerPlayer;
import dev.minefriend.server.FakeClientConnection;
import net.minecraft.core.BlockPos;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ClientInformation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.CommonListenerCookie;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.monster.Zombie;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.FenceGateBlock;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.gametest.GameTestHolder;
import net.neoforged.neoforge.gametest.PrefixGameTestTemplate;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Deterministic, zero-LLM in-world NeoForge GameTests verifying MineFriend physics,
 * pragmatic perception, anti-xray scanning, visual LOS event suppression, and enclosure checks.
 */
@GameTestHolder(Constants.MOD_ID)
@PrefixGameTestTemplate(false)
public final class MineFriendGameTests {
    private static final AtomicInteger BOT_SEQ = new AtomicInteger(1);

    private record TestBot(CompanionServerPlayer player, FakeClientConnection conn, BotHardwareBridge bridge) {}

    private static TestBot spawnTestBot(GameTestHelper helper, double relX, double relY, double relZ) {
        ServerLevel level = helper.getLevel();
        MinecraftServer server = level.getServer();
        String name = "MfGt" + BOT_SEQ.getAndIncrement();
        UUID uuid = UUID.nameUUIDFromBytes(("MineFriendGameTest:" + name).getBytes(StandardCharsets.UTF_8));
        GameProfile profile = new GameProfile(uuid, name);

        CompanionServerPlayer bot = new CompanionServerPlayer(server, level, profile);
        FakeClientConnection conn = new FakeClientConnection();
        conn.setOwner(bot);
        server.getPlayerList().placeNewPlayer(conn, bot, CommonListenerCookie.createInitial(profile, false));
        bot.getInventory().clearContent();
        bot.removeAllEffects();

        Vec3 abs = helper.absoluteVec(new Vec3(relX, relY, relZ));
        bot.teleportTo(level, abs.x, abs.y, abs.z, 0.0f, 0.0f);
        bot.setGameMode(GameType.SURVIVAL);
        bot.setInvulnerable(true);

        EventBusQueue bus = new EventBusQueue();
        BotHardwareBridge bridge = new BotHardwareBridge(null, null, null, bus, null, null, null);
        bridge.beginServerTick(bot, null);
        return new TestBot(bot, conn, bridge);
    }

    private static void removeTestBot(GameTestHelper helper, TestBot tb) {
        if (tb == null) return;
        try {
            tb.conn().markClosed();
            helper.getLevel().getServer().getPlayerList().remove(tb.player());
        } catch (Throwable ignored) {
        }
    }

    private static void fillStoneFloor(GameTestHelper helper, int minX, int maxX, int y, int minZ, int maxZ) {
        for (int x = minX; x <= maxX; x++) {
            for (int z = minZ; z <= maxZ; z++) {
                helper.setBlock(new BlockPos(x, y, z), Blocks.STONE);
            }
        }
    }

    private static void fillWall(GameTestHelper helper, int minX, int maxX, int minY, int maxY, int z, net.minecraft.world.level.block.Block block) {
        for (int x = minX; x <= maxX; x++) {
            for (int y = minY; y <= maxY; y++) {
                helper.setBlock(new BlockPos(x, y, z), block);
            }
        }
    }

    private static Thread startWaiter(EventBusQueue bus, String cursor, long timeoutMs) {
        Thread t = new Thread(() -> {
            try {
                bus.waitForEventsBatch(cursor, timeoutMs, Set.of());
            } catch (InterruptedException ignored) {
            }
        }, "mf-gametest-waiter");
        t.setDaemon(true);
        t.start();
        long deadline = System.currentTimeMillis() + 1000L;
        while (!bus.hasActiveWaiter() && System.currentTimeMillis() < deadline) {
            Thread.yield();
        }
        return t;
    }

    @GameTest(template = "empty_11x11", timeoutTicks = 100)
    public static void mineBlockFaceWallLeakAndExposedFence(GameTestHelper helper) {
        fillStoneFloor(helper, 2, 8, 1, 2, 8);
        fillWall(helper, 3, 7, 2, 4, 5, Blocks.STONE);
        BlockPos occludedRel = new BlockPos(5, 2, 6);
        helper.setBlock(occludedRel, Blocks.DIRT);
        BlockPos fenceRel = new BlockPos(5, 2, 4);
        helper.setBlock(fenceRel, Blocks.OAK_FENCE);

        TestBot tb = spawnTestBot(helper, 5.5, 2.0, 3.0);
        try {
            BlockPos occludedAbs = helper.absolutePos(occludedRel);
            BlockPos fenceAbs = helper.absolutePos(fenceRel);

            tb.bridge().beginServerTick(tb.player(), null);
            boolean wallHit = tb.bridge().raw.mineBlockFace(occludedAbs.getX(), occludedAbs.getY(), occludedAbs.getZ(), "north");
            helper.assertTrue(!wallHit && tb.bridge().getServerMiningProgress() == 0.0f,
                    "mineBlockFace must NOT break/progress block behind solid stone wall");

            tb.bridge().beginServerTick(tb.player(), null);
            tb.bridge().raw.mineBlockFace(fenceAbs.getX(), fenceAbs.getY(), fenceAbs.getZ(), "north");
            helper.assertTrue(tb.bridge().getServerMiningProgress() > 0.0f,
                    "mineBlockFace must advance mining progress on exposed non-full oak fence VoxelShape");

            helper.succeed();
        } finally {
            removeTestBot(helper, tb);
        }
    }

    @GameTest(template = "empty_11x11", timeoutTicks = 100)
    public static void exposedFaceHidesBuriedOreAndRevealsExposedOre(GameTestHelper helper) {
        fillStoneFloor(helper, 1, 9, 1, 1, 9);
        // 3x3x3 solid stone cube centered at (5, 3, 6) with buried diamond ore
        for (int x = 4; x <= 6; x++) {
            for (int y = 2; y <= 4; y++) {
                for (int z = 5; z <= 7; z++) {
                    helper.setBlock(new BlockPos(x, y, z), Blocks.STONE);
                }
            }
        }
        BlockPos buriedRel = new BlockPos(5, 3, 6);
        helper.setBlock(buriedRel, Blocks.DIAMOND_ORE);
        BlockPos exposedRel = new BlockPos(5, 2, 4);
        helper.setBlock(exposedRel, Blocks.GOLD_ORE);

        TestBot tb = spawnTestBot(helper, 5.5, 2.0, 2.0);
        try {
            tb.bridge().beginServerTick(tb.player(), null);
            BlockPos buriedAbs = helper.absolutePos(buriedRel);

            String directId = tb.bridge().sensors.getBlockId(buriedAbs.getX(), buriedAbs.getY(), buriedAbs.getZ());
            helper.assertTrue("minecraft:diamond_ore".equals(directId),
                    "Close-range getBlockId (<=12m) should read buried ore directly, got: " + directId);

            BotHardwareBridge.BlockTarget[] buriedHits = tb.bridge().sensors.scanBlocks("diamond_ore", 10, 6, 8);
            helper.assertTrue(buriedHits.length == 0,
                    "scanBlocks must hide fully buried diamond_ore (found " + buriedHits.length + ")");

            BotHardwareBridge.BlockTarget[] exposedHits = tb.bridge().sensors.scanBlocks("gold_ore", 10, 6, 8);
            helper.assertTrue(exposedHits.length >= 1,
                    "scanBlocks must reveal exposed gold_ore");

            helper.succeed();
        } finally {
            removeTestBot(helper, tb);
        }
    }

    @GameTest(template = "empty_11x11", timeoutTicks = 100)
    public static void hostileNoticedSuppressesBehindWallAndFiresOnOpenLos(GameTestHelper helper) {
        fillStoneFloor(helper, 2, 8, 1, 2, 8);
        fillWall(helper, 2, 8, 2, 5, 5, Blocks.STONE);

        Zombie zombie = helper.spawnWithNoFreeWill(EntityType.ZOMBIE, new BlockPos(5, 2, 7));
        TestBot tb = spawnTestBot(helper, 5.5, 2.0, 3.0);
        EventBusQueue bus = new EventBusQueue();
        AtomicLong clock = new AtomicLong(100_000L);
        CompanionPerceptionMonitor monitor = new CompanionPerceptionMonitor(clock::get);
        Thread waiter = startWaiter(bus, "gt_hostile", 5000L);
        try {
            // Negative: behind wall -> must emit zero hostile_noticed events
            monitor.tickHostileNoticed(tb.player(), clock.get(), bus);
            List<GameEvent> behindEvents = bus.waitForEventsBatch("gt_poll_neg", 20L, Set.of("hostile_noticed"));
            helper.assertTrue(behindEvents.isEmpty(), "Zombie behind solid wall must NOT trigger hostile_noticed");

            // Positive: remove wall, advance clock -> must trigger hostile_noticed
            fillWall(helper, 2, 8, 2, 5, 5, Blocks.AIR);
            clock.addAndGet(5_000L);
            monitor.tickHostileNoticed(tb.player(), clock.get(), bus);
            List<GameEvent> openEvents = bus.waitForEventsBatch("gt_poll_pos", 50L, Set.of("hostile_noticed"));
            helper.assertTrue(!openEvents.isEmpty(), "Visible zombie with open LOS MUST trigger hostile_noticed");
            GameEvent ev = openEvents.get(0);
            helper.assertTrue("minecraft:zombie".equals(ev.getData().get("type").getAsString()),
                    "Expected minecraft:zombie in hostile_noticed data");

            helper.succeed();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            helper.fail("Interrupted during hostileNoticed test: " + e.getMessage());
        } finally {
            waiter.interrupt();
            try { waiter.join(200L); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
            zombie.discard();
            removeTestBot(helper, tb);
        }
    }

    @GameTest(template = "empty_11x11", timeoutTicks = 100)
    public static void itemReceivedHidesOccludedGiverAndRevealsVisibleGiver(GameTestHelper helper) {
        fillStoneFloor(helper, 2, 8, 1, 2, 8);
        fillWall(helper, 2, 8, 2, 5, 5, Blocks.STONE);

        TestBot tb = spawnTestBot(helper, 5.5, 2.0, 3.0);
        TestBot giver = spawnTestBot(helper, 5.5, 2.0, 7.0);
        EventBusQueue bus = new EventBusQueue();
        AtomicLong clock = new AtomicLong(200_000L);
        CompanionPerceptionMonitor monitor = new CompanionPerceptionMonitor(clock::get);
        try {
            // Negative: giver occluded by wall -> from == "unknown"
            ItemEntity hiddenDrop = new ItemEntity(helper.getLevel(), tb.player().getX(), tb.player().getY(), tb.player().getZ(),
                    new ItemStack(Items.APPLE, 1));
            hiddenDrop.setThrower(giver.player());
            monitor.onCompanionItemPickedUp(tb.player(), hiddenDrop, 1, bus);
            clock.addAndGet(2_000L);
            monitor.maybeFlushPendingPickups(clock.get(), bus);
            List<GameEvent> hiddenEvs = bus.waitForEventsBatch("gt_item", 20L, Set.of("item_received"));
            helper.assertTrue(!hiddenEvs.isEmpty(), "Expected item_received event for occluded drop");
            String hiddenFrom = hiddenEvs.get(0).getData().get("from").getAsString();
            helper.assertTrue("unknown".equals(hiddenFrom),
                    "Occluded giver must be reported as 'unknown', got: " + hiddenFrom);

            // Positive: remove wall -> from == giver username (same cursor reads only new event)
            fillWall(helper, 2, 8, 2, 5, 5, Blocks.AIR);
            ItemEntity visibleDrop = new ItemEntity(helper.getLevel(), tb.player().getX(), tb.player().getY(), tb.player().getZ(),
                    new ItemStack(Items.BREAD, 2));
            visibleDrop.setThrower(giver.player());
            monitor.onCompanionItemPickedUp(tb.player(), visibleDrop, 2, bus);
            clock.addAndGet(2_000L);
            monitor.maybeFlushPendingPickups(clock.get(), bus);
            List<GameEvent> visEvs = bus.waitForEventsBatch("gt_item", 20L, Set.of("item_received"));
            helper.assertTrue(!visEvs.isEmpty(), "Expected item_received event for visible drop");
            String visFrom = visEvs.get(0).getData().get("from").getAsString();
            Player giverPlayer = giver.player();
            helper.assertTrue(giverPlayer.getGameProfile().getName().equals(visFrom),
                    "Visible giver must be identified by username, got: " + visFrom);

            helper.succeed();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            helper.fail("Interrupted during itemReceived test: " + e.getMessage());
        } finally {
            removeTestBot(helper, giver);
            removeTestBot(helper, tb);
        }
    }

    @GameTest(template = "empty_11x11", timeoutTicks = 120)
    public static void physicalMineProgressEstimateAndEnclosureGateIntegrity(GameTestHelper helper) {
        fillStoneFloor(helper, 1, 9, 1, 1, 9);
        BlockPos dirtRel = new BlockPos(5, 2, 4);
        helper.setBlock(dirtRel, Blocks.DIRT);

        TestBot tb = spawnTestBot(helper, 5.5, 2.0, 2.8);
        try {
            tb.player().getInventory().setItem(0, new ItemStack(Items.IRON_SHOVEL));
            tb.player().getInventory().selected = 0;
            tb.bridge().beginServerTick(tb.player(), null);

            BlockPos dirtAbs = helper.absolutePos(dirtRel);
            int estTicks = tb.bridge().sensors.estimateMineTicks(dirtAbs.getX(), dirtAbs.getY(), dirtAbs.getZ());
            float dirtProgress = tb.bridge().sensors.getDestroyProgressPerTick(dirtAbs.getX(), dirtAbs.getY(), dirtAbs.getZ());
            helper.assertTrue(dirtProgress > 0.0f && estTicks > 0 && estTicks <= 20,
                    "Expected realistic dirt+iron_shovel estimateMineTicks in [1..20], got: " + estTicks + " (progress=" + dirtProgress + ")");

            boolean broken = false;
            int actualTicks = 0;
            for (int tick = 1; tick <= 30; tick++) {
                tb.bridge().beginServerTick(tb.player(), null);
                tb.bridge().raw.mineBlockFace(dirtAbs.getX(), dirtAbs.getY(), dirtAbs.getZ(), "north");
                if (helper.getLevel().getBlockState(dirtAbs).isAir()) {
                    broken = true;
                    actualTicks = tick;
                    break;
                }
            }
            helper.assertTrue(broken && Math.abs(actualTicks - estTicks) <= 1,
                    "Dirt break ticks must match estimate within +/-1 (actual=" + actualTicks + ", est=" + estTicks + ")");
            helper.assertTrue(tb.bridge().getTotalBlocksBroken() >= 1L,
                    "totalBlocksBroken counter must increment after breaking dirt");

            // Edge cases: bedrock (-1 / 0.0f) and instant-break torch (1 / 1.0f)
            BlockPos bedrockRel = new BlockPos(6, 2, 4);
            BlockPos torchRel = new BlockPos(4, 2, 4);
            helper.setBlock(bedrockRel, Blocks.BEDROCK);
            helper.setBlock(torchRel, Blocks.TORCH);
            BlockPos bedrockAbs = helper.absolutePos(bedrockRel);
            BlockPos torchAbs = helper.absolutePos(torchRel);
            tb.bridge().beginServerTick(tb.player(), null);
            helper.assertTrue(tb.bridge().sensors.estimateMineTicks(bedrockAbs.getX(), bedrockAbs.getY(), bedrockAbs.getZ()) == -1
                            && tb.bridge().sensors.getDestroyProgressPerTick(bedrockAbs.getX(), bedrockAbs.getY(), bedrockAbs.getZ()) == 0.0f,
                    "Bedrock must report estimateMineTicks==-1 and progress==0.0");
            helper.assertTrue(tb.bridge().sensors.estimateMineTicks(torchAbs.getX(), torchAbs.getY(), torchAbs.getZ()) == 1
                            && tb.bridge().sensors.getDestroyProgressPerTick(torchAbs.getX(), torchAbs.getY(), torchAbs.getZ()) == 1.0f,
                    "Instant-break torch must report estimateMineTicks==1 and progress==1.0");
            helper.setBlock(bedrockRel, Blocks.AIR);
            helper.setBlock(torchRel, Blocks.AIR);

            // Build 5x5 closed oak fence pen around (5, 2, 6) with oak fence gate at (5, 2, 4) + carpet inside
            for (int x = 3; x <= 7; x++) {
                for (int z = 4; z <= 8; z++) {
                    boolean border = (x == 3 || x == 7 || z == 4 || z == 8);
                    helper.setBlock(new BlockPos(x, 2, z), border ? Blocks.OAK_FENCE : Blocks.AIR);
                }
            }
            helper.setBlock(new BlockPos(5, 2, 6), Blocks.WHITE_CARPET);
            BlockPos gateRel = new BlockPos(5, 2, 4);
            helper.setBlock(gateRel, Blocks.OAK_FENCE_GATE.defaultBlockState().setValue(FenceGateBlock.OPEN, false));
            BlockPos gateAbs = helper.absolutePos(gateRel);
            BlockPos centerAbs = helper.absolutePos(new BlockPos(5, 2, 6));

            tb.bridge().beginServerTick(tb.player(), null);
            helper.assertTrue(!tb.bridge().sensors.isBlockPassable(gateAbs.getX(), gateAbs.getY(), gateAbs.getZ()),
                    "Closed fence gate must report isBlockPassable == false");
            JsonObject sealedJson = JsonParser.parseString(
                    tb.bridge().sensors.checkEnclosureJson(centerAbs.getX(), centerAbs.getY(), centerAbs.getZ(), 3, 128, 1.0))
                    .getAsJsonObject();
            helper.assertTrue(sealedJson.get("enclosed").getAsBoolean() && sealedJson.get("visited_cells").getAsInt() >= 9,
                    "Sealed carpeted fence pen with closed gate must report enclosed==true & visited>=9, got: " + sealedJson);
            helper.assertTrue(sealedJson.getAsJsonArray("leak_blocks").isEmpty(),
                    "Sealed pen must not report interior leak_blocks, got: " + sealedJson);

            // Open fence gate -> must detect leak immediately
            helper.setBlock(gateRel, Blocks.OAK_FENCE_GATE.defaultBlockState().setValue(FenceGateBlock.OPEN, true));
            tb.bridge().beginServerTick(tb.player(), null);
            helper.assertTrue(tb.bridge().sensors.isBlockPassable(gateAbs.getX(), gateAbs.getY(), gateAbs.getZ()),
                    "Open fence gate must report isBlockPassable == true");
            JsonObject leakedJson = JsonParser.parseString(
                    tb.bridge().sensors.checkEnclosureJson(centerAbs.getX(), centerAbs.getY(), centerAbs.getZ(), 3, 128, 1.0))
                    .getAsJsonObject();
            helper.assertTrue(!leakedJson.get("enclosed").getAsBoolean() && leakedJson.get("escaped").getAsBoolean(),
                    "Fence pen with open gate must report enclosed==false & escaped==true, got: " + leakedJson);

            // Open oak door (non-empty hinge VoxelShape!) -> must report passable & detect enclosure leak
            helper.setBlock(gateRel, Blocks.OAK_DOOR.defaultBlockState().setValue(DoorBlock.OPEN, true));
            tb.bridge().beginServerTick(tb.player(), null);
            helper.assertTrue(tb.bridge().sensors.isBlockPassable(gateAbs.getX(), gateAbs.getY(), gateAbs.getZ()),
                    "Open oak door must report isBlockPassable == true despite hinge VoxelShape");
            JsonObject doorLeaked = JsonParser.parseString(
                    tb.bridge().sensors.checkEnclosureJson(centerAbs.getX(), centerAbs.getY(), centerAbs.getZ(), 3, 128, 1.0))
                    .getAsJsonObject();
            helper.assertTrue(!doorLeaked.get("enclosed").getAsBoolean() && doorLeaked.get("escaped").getAsBoolean(),
                    "Fence pen with open oak door must report enclosed==false & escaped==true, got: " + doorLeaked);

            helper.succeed();
        } finally {
            removeTestBot(helper, tb);
        }
    }

    @GameTest(template = "empty_11x11", timeoutTicks = 100)
    public static void nearbyPlayersAndScanEntitiesEnforceLosAndHideSpectatorInvisible(GameTestHelper helper) {
        fillStoneFloor(helper, 2, 8, 1, 2, 8);
        fillWall(helper, 2, 8, 2, 5, 5, Blocks.STONE);

        ServerLevel level = helper.getLevel();
        MinecraftServer server = level.getServer();
        TestBot tb = spawnTestBot(helper, 5.5, 2.0, 3.0);

        String humanName = "GtHuman" + BOT_SEQ.getAndIncrement();
        UUID humanUuid = UUID.nameUUIDFromBytes(("MineFriendGameTest:" + humanName).getBytes(StandardCharsets.UTF_8));
        GameProfile humanProfile = new GameProfile(humanUuid, humanName);
        ServerPlayer human = new ServerPlayer(server, level, humanProfile, ClientInformation.createDefault());
        FakeClientConnection humanConn = new FakeClientConnection();
        server.getPlayerList().placeNewPlayer(humanConn, human, CommonListenerCookie.createInitial(humanProfile, false));
        Vec3 hPos = helper.absoluteVec(new Vec3(5.5, 2.0, 7.0));
        human.teleportTo(level, hPos.x, hPos.y, hPos.z, 0.0f, 0.0f);
        human.setGameMode(GameType.SURVIVAL);

        try {
            // 1. Behind solid wall -> MUST be hidden from getNearbyPlayers(), scanEntities(requireLos=false), and WorldSnapshotService
            tb.bridge().beginServerTick(tb.player(), null);
            helper.assertTrue(tb.bridge().sensors.getNearbyPlayers().length == 0,
                    "Occluded human player must be hidden from getNearbyPlayers()");
            helper.assertTrue(tb.bridge().sensors.scanEntities("player", 24.0, false, 8).length == 0,
                    "Occluded non-friend human player must be hidden from scanEntities('player', ..., false)");
            JsonObject snapOccluded = dev.minefriend.world.WorldSnapshotService.buildServerCompanionSnapshot(tb.player(), null, 24, 0);
            helper.assertTrue(!snapOccluded.has("nearby_players") || snapOccluded.getAsJsonArray("nearby_players").isEmpty(),
                    "Occluded human player must be hidden from snapshot.nearby_players");

            // 2. Open LOS -> MUST appear in all three
            fillWall(helper, 2, 8, 2, 5, 5, Blocks.AIR);
            tb.bridge().beginServerTick(tb.player(), null);
            BotHardwareBridge.PlayerView[] visPlayers = tb.bridge().sensors.getNearbyPlayers();
            helper.assertTrue(visPlayers.length == 1 && humanName.equals(visPlayers[0].name),
                    "Visible human player must appear in getNearbyPlayers()");
            helper.assertTrue(tb.bridge().sensors.scanEntities("player", 24.0, false, 8).length == 1,
                    "Visible human player must appear in scanEntities('player', ..., false)");
            JsonObject snapVis = dev.minefriend.world.WorldSnapshotService.buildServerCompanionSnapshot(tb.player(), null, 24, 0);
            helper.assertTrue(snapVis.has("nearby_players") && snapVis.getAsJsonArray("nearby_players").size() == 1,
                    "Visible human player must appear in snapshot.nearby_players");

            // 3. Spectator -> MUST be hidden from all three
            human.setGameMode(GameType.SPECTATOR);
            tb.bridge().beginServerTick(tb.player(), null);
            helper.assertTrue(tb.bridge().sensors.getNearbyPlayers().length == 0,
                    "Spectator player must be hidden from getNearbyPlayers()");
            helper.assertTrue(tb.bridge().sensors.scanEntities("player", 24.0, false, 8).length == 0,
                    "Spectator player must be hidden from scanEntities('player', ..., false)");

            // 4. Invisible -> MUST be hidden from all three
            human.setGameMode(GameType.SURVIVAL);
            human.setInvisible(true);
            tb.bridge().beginServerTick(tb.player(), null);
            helper.assertTrue(tb.bridge().sensors.getNearbyPlayers().length == 0,
                    "Invisible player must be hidden from getNearbyPlayers()");
            helper.assertTrue(tb.bridge().sensors.scanEntities("player", 24.0, false, 8).length == 0,
                    "Invisible player must be hidden from scanEntities('player', ..., false)");

            helper.succeed();
        } finally {
            try { humanConn.markClosed(); server.getPlayerList().remove(human); } catch (Throwable ignored) {}
            removeTestBot(helper, tb);
        }
    }

    @GameTest(template = "empty_11x11", timeoutTicks = 100)
    public static void creativeInstantBreakAndSensors(GameTestHelper helper) {
        fillStoneFloor(helper, 1, 9, 1, 1, 9);
        BlockPos bedrockRel = new BlockPos(5, 2, 4);
        BlockPos stoneRel = new BlockPos(4, 2, 4);
        helper.setBlock(bedrockRel, Blocks.BEDROCK);
        helper.setBlock(stoneRel, Blocks.STONE);

        TestBot tb = spawnTestBot(helper, 5.5, 2.0, 2.5);
        try {
            tb.player().setGameMode(GameType.CREATIVE);
            tb.player().getInventory().setItem(0, ItemStack.EMPTY);
            tb.player().getInventory().selected = 0;
            tb.bridge().beginServerTick(tb.player(), null);

            BlockPos bedrockAbs = helper.absolutePos(bedrockRel);
            BlockPos stoneAbs = helper.absolutePos(stoneRel);

            helper.assertTrue(tb.bridge().sensors.estimateMineTicks(bedrockAbs.getX(), bedrockAbs.getY(), bedrockAbs.getZ()) == 1
                            && tb.bridge().sensors.getDestroyProgressPerTick(bedrockAbs.getX(), bedrockAbs.getY(), bedrockAbs.getZ()) == 1.0f
                            && tb.bridge().sensors.canBreakWithHeldItem(bedrockAbs.getX(), bedrockAbs.getY(), bedrockAbs.getZ()),
                    "Creative must report bedrock estimateMineTicks==1, progress==1.0, canBreak==true with empty hand");

            boolean brokeBedrock = tb.bridge().raw.mineBlockFace(bedrockAbs.getX(), bedrockAbs.getY(), bedrockAbs.getZ(), "north");
            helper.assertTrue(brokeBedrock && helper.getLevel().getBlockState(bedrockAbs).isAir(),
                    "Creative mineBlockFace must break bedrock in 1 tick");

            // Second break in the SAME tick must be rejected by 1-break/tick cap (no survival fall-through)
            boolean secondSameTick = tb.bridge().raw.mineBlockFace(stoneAbs.getX(), stoneAbs.getY(), stoneAbs.getZ(), "north");
            helper.assertTrue(!secondSameTick && !helper.getLevel().getBlockState(stoneAbs).isAir(),
                    "Creative mineBlockFace must enforce 1 creative break per tick");

            // Next tick with iron_sword: canAttackBlock==false in Creative -> sensors -1/0.0/false & break refused
            tb.player().getInventory().setItem(0, new ItemStack(Items.IRON_SWORD));
            tb.bridge().beginServerTick(tb.player(), null);
            helper.assertTrue(tb.bridge().sensors.estimateMineTicks(stoneAbs.getX(), stoneAbs.getY(), stoneAbs.getZ()) == -1
                            && tb.bridge().sensors.getDestroyProgressPerTick(stoneAbs.getX(), stoneAbs.getY(), stoneAbs.getZ()) == 0.0f
                            && tb.bridge().sensors.getEffectiveDestroySpeed(0, stoneAbs.getX(), stoneAbs.getY(), stoneAbs.getZ()) == 0.0f
                            && !tb.bridge().sensors.canBreakWithHeldItem(stoneAbs.getX(), stoneAbs.getY(), stoneAbs.getZ()),
                    "Creative sword must report -1/0.0/false across sensors");
            boolean swordBreak = tb.bridge().raw.mineBlockFace(stoneAbs.getX(), stoneAbs.getY(), stoneAbs.getZ(), "north");
            helper.assertTrue(!swordBreak && !helper.getLevel().getBlockState(stoneAbs).isAir(),
                    "Creative mineBlockFace must NOT break block with sword");

            // Empty hand on next tick breaks stone in 1 tick
            tb.player().getInventory().setItem(0, ItemStack.EMPTY);
            tb.bridge().beginServerTick(tb.player(), null);
            helper.assertTrue(tb.bridge().raw.mineBlockFace(stoneAbs.getX(), stoneAbs.getY(), stoneAbs.getZ(), "north")
                            && helper.getLevel().getBlockState(stoneAbs).isAir(),
                    "Creative mineBlockFace must break stone in 1 tick on next tick");

            // Switching back to Survival restores bedrock unbreakable
            helper.setBlock(bedrockRel, Blocks.BEDROCK);
            tb.player().setGameMode(GameType.SURVIVAL);
            tb.bridge().beginServerTick(tb.player(), null);
            helper.assertTrue(tb.bridge().sensors.estimateMineTicks(bedrockAbs.getX(), bedrockAbs.getY(), bedrockAbs.getZ()) == -1,
                    "Survival must report bedrock estimateMineTicks==-1");
            helper.assertTrue(!tb.bridge().raw.mineBlockFace(bedrockAbs.getX(), bedrockAbs.getY(), bedrockAbs.getZ(), "north"),
                    "Survival must not break bedrock");

            helper.succeed();
        } finally {
            removeTestBot(helper, tb);
        }
    }

    @GameTest(template = "empty_11x11", timeoutTicks = 100)
    public static void creativeFlightAndSafeSurvivalExit(GameTestHelper helper) {
        fillStoneFloor(helper, 1, 9, 1, 1, 9);
        TestBot tb = spawnTestBot(helper, 5.5, 2.0, 5.5);
        try {
            tb.player().setGameMode(GameType.CREATIVE);
            tb.bridge().beginServerTick(tb.player(), null);
            helper.assertTrue(tb.bridge().self.isCreative() && tb.bridge().self.mayFly(),
                    "Creative companion must report isCreative and mayFly");
            helper.assertTrue(tb.bridge().raw.setFlying(true) && tb.bridge().self.isFlying(),
                    "setFlying(true) must succeed in Creative");

            double startY = tb.player().getY();
            tb.bridge().raw.setControls(0.0f, 0.0f, true, false, false);
            for (int i = 0; i < 10; i++) {
                tb.player().tick();
            }
            double ascendedY = tb.player().getY();
            helper.assertTrue(ascendedY > startY + 0.5,
                    "Creative flight jump must ascend Y (start=" + startY + ", ascended=" + ascendedY + ")");

            tb.bridge().raw.setControls(0.0f, 0.0f, false, true, false);
            for (int i = 0; i < 6; i++) {
                tb.player().tick();
            }
            double descendedY = tb.player().getY();
            helper.assertTrue(descendedY < ascendedY - 0.1,
                    "Creative flight sneak must descend Y (ascended=" + ascendedY + ", descended=" + descendedY + ")");
            helper.assertTrue(tb.player().fallDistance == 0.0f,
                    "Creative flight must keep fallDistance at 0.0, got: " + tb.player().fallDistance);

            // Switch to Survival mid-air -> clears mayfly/flying, resets fallDistance, refuses setFlying(true)
            tb.player().setGameMode(GameType.SURVIVAL);
            tb.bridge().beginServerTick(tb.player(), null);
            helper.assertTrue(!tb.bridge().self.mayFly() && !tb.bridge().self.isFlying(),
                    "Survival switch must clear mayFly and flying (mode=" + tb.bridge().self.getGameMode()
                            + ", mayFly=" + tb.bridge().self.mayFly()
                            + ", flying=" + tb.bridge().self.isFlying()
                            + ", abMayfly=" + tb.player().getAbilities().mayfly
                            + ", abFlying=" + tb.player().getAbilities().flying
                            + ", creative=" + tb.player().isCreative() + ")");
            helper.assertTrue(tb.player().fallDistance == 0.0f,
                    "Exiting Creative mid-air must reset fallDistance to 0.0");
            helper.assertTrue(!tb.bridge().raw.setFlying(true),
                    "setFlying(true) must return false in Survival");

            helper.succeed();
        } finally {
            removeTestBot(helper, tb);
        }
    }

    @GameTest(template = "empty_11x11", timeoutTicks = 100)
    public static void creativeSetSlotComponentsAndSecurity(GameTestHelper helper) {
        TestBot tb = spawnTestBot(helper, 5.5, 2.0, 5.5);
        try {
            // Strictly rejected in Survival
            tb.player().setGameMode(GameType.SURVIVAL);
            tb.bridge().beginServerTick(tb.player(), null);
            helper.assertTrue(!tb.bridge().raw.creativeSetSlot(0, "minecraft:stone", 64),
                    "creativeSetSlot must return false in Survival");
            helper.assertTrue(tb.player().getInventory().getItem(0).isEmpty(),
                    "Survival inventory slot must remain empty after rejected creativeSetSlot");

            // Creative valid set + offhand + DataComponents + clearing
            tb.player().setGameMode(GameType.CREATIVE);
            tb.bridge().beginServerTick(tb.player(), null);
            helper.assertTrue(tb.bridge().raw.creativeSetSlot(0, "minecraft:stone", 64),
                    "creativeSetSlot must set slot 0 to 64 stone in Creative");
            helper.assertTrue(tb.player().getInventory().getItem(0).is(Items.STONE)
                            && tb.player().getInventory().getItem(0).getCount() == 64,
                    "Slot 0 must hold 64 stone");

            helper.assertTrue(tb.bridge().raw.creativeSetSlot(40, "minecraft:stick", 99, "{\"minecraft:max_stack_size\":16}"),
                    "creativeSetSlot must apply DataComponents and set offhand slot 40");
            ItemStack off = tb.player().getInventory().offhand.get(0);
            helper.assertTrue(off.is(Items.STICK) && off.getCount() == 16,
                    "Offhand stack must clamp to DataComponents max_stack_size=16, got count=" + off.getCount());

            // Clearing via count=0 and minecraft:air
            helper.assertTrue(tb.bridge().raw.creativeSetSlot(0, "minecraft:stone", 0)
                            && tb.player().getInventory().getItem(0).isEmpty(),
                    "count=0 must clear slot 0");
            helper.assertTrue(tb.bridge().raw.creativeSetSlot(40, "minecraft:air", 1)
                            && tb.player().getInventory().offhand.get(0).isEmpty(),
                    "minecraft:air must clear offhand slot 40");

            // Blocked unknown / OP / crash items
            helper.assertTrue(!tb.bridge().raw.creativeSetSlot(1, "nonexistent:foo_item", 1),
                    "Unknown item ID must be rejected (no silent AIR)");
            helper.assertTrue(!tb.bridge().raw.creativeSetSlot(1, "minecraft:command_block", 1),
                    "command_block must be blocked");
            helper.assertTrue(!tb.bridge().raw.creativeSetSlot(1, "minecraft:command_block_minecart", 1),
                    "command_block_minecart must be blocked");
            helper.assertTrue(!tb.bridge().raw.creativeSetSlot(1, "minecraft:debug_stick", 1),
                    "debug_stick must be blocked");
            helper.assertTrue(!tb.bridge().raw.creativeSetSlot(41, "minecraft:stone", 1),
                    "Out-of-range slot 41 must be rejected");

            // Verify ModdedInspectorService.searchItems
            JsonObject stoneRes = dev.minefriend.modded.ModdedInspectorService.searchItems(
                    helper.getLevel(), "command_block", "minecraft", "", 10);
            boolean sawBlockedCmd = false;
            for (var el : stoneRes.getAsJsonArray("items")) {
                JsonObject o = el.getAsJsonObject();
                if ("minecraft:command_block".equals(o.get("id").getAsString())
                        && o.has("creative_blocked") && o.get("creative_blocked").getAsBoolean()) {
                    sawBlockedCmd = true;
                }
            }
            helper.assertTrue(sawBlockedCmd, "searchItems must find minecraft:command_block and flag creative_blocked=true");

            JsonObject logsRes = dev.minefriend.modded.ModdedInspectorService.searchItems(
                    helper.getLevel(), "", "minecraft", "logs", 5);
            helper.assertTrue(logsRes.getAsJsonArray("items").size() >= 1,
                    "searchItems tag='logs' filter must return matching log items");

            helper.succeed();
        } finally {
            removeTestBot(helper, tb);
        }
    }

    @GameTest(template = "empty_11x11", timeoutTicks = 100)
    public static void creativePlacementAndAdventureRestriction(GameTestHelper helper) {
        fillStoneFloor(helper, 1, 9, 1, 1, 9);
        BlockPos supportRel = new BlockPos(5, 1, 4);
        BlockPos aboveRel = new BlockPos(5, 2, 4);
        helper.setBlock(aboveRel, Blocks.AIR);

        TestBot tb = spawnTestBot(helper, 5.5, 2.0, 2.5);
        try {
            tb.player().setGameMode(GameType.CREATIVE);
            tb.player().getInventory().setItem(0, new ItemStack(Items.COBBLESTONE, 1));
            tb.player().getInventory().selected = 0;
            tb.bridge().beginServerTick(tb.player(), null);

            BlockPos supAbs = helper.absolutePos(supportRel);
            BlockPos aboveAbs = helper.absolutePos(aboveRel);
            boolean placed = tb.bridge().raw.placeBlockFace(
                    supAbs.getX(), supAbs.getY(), supAbs.getZ(), "up",
                    supAbs.getX() + 0.5, supAbs.getY() + 1.0, supAbs.getZ() + 0.5,
                    "main", false);
            helper.assertTrue(placed && helper.getLevel().getBlockState(aboveAbs).is(Blocks.COBBLESTONE),
                    "Creative placeBlockFace must place cobblestone");
            helper.assertTrue(tb.player().getInventory().getItem(0).getCount() == 1,
                    "Creative placement must NOT consume stack count");

            // Adventure mode without can_break -> sensors report -1 and mineBlockFace returns false
            tb.player().setGameMode(GameType.ADVENTURE);
            tb.player().getInventory().setItem(0, new ItemStack(Items.IRON_PICKAXE));
            tb.bridge().beginServerTick(tb.player(), null);
            helper.assertTrue(tb.bridge().sensors.estimateMineTicks(aboveAbs.getX(), aboveAbs.getY(), aboveAbs.getZ()) == -1
                            && tb.bridge().sensors.getDestroyProgressPerTick(aboveAbs.getX(), aboveAbs.getY(), aboveAbs.getZ()) == 0.0f
                            && !tb.bridge().sensors.canBreakWithHeldItem(aboveAbs.getX(), aboveAbs.getY(), aboveAbs.getZ()),
                    "Adventure mode without can_break must report -1/0.0/false");
            helper.assertTrue(!tb.bridge().raw.mineBlockFace(aboveAbs.getX(), aboveAbs.getY(), aboveAbs.getZ(), "north")
                            && helper.getLevel().getBlockState(aboveAbs).is(Blocks.COBBLESTONE),
                    "Adventure mode without can_break must NOT break cobblestone");

            helper.succeed();
        } finally {
            removeTestBot(helper, tb);
        }
    }

    @GameTest(template = "empty_11x11", timeoutTicks = 100)
    public static void containerSlotMayPlaceProbesAndDimensionSensors(GameTestHelper helper) {
        fillStoneFloor(helper, 1, 9, 1, 1, 9);
        TestBot tb = spawnTestBot(helper, 5.5, 2.0, 2.5);
        try {
            // 1. DimensionType capability sensors in Overworld
            tb.bridge().beginServerTick(tb.player(), null);
            helper.assertTrue(tb.bridge().sensors.hasSkyLight(), "Overworld must report hasSkyLight==true");
            helper.assertTrue(!tb.bridge().sensors.hasFixedTime(), "Overworld must report hasFixedTime==false");
            helper.assertTrue(!tb.bridge().sensors.hasCeiling(), "Overworld must report hasCeiling==false");
            BlockPos botPos = tb.player().blockPosition();
            // Safe call inside loaded Overworld
            tb.bridge().sensors.isRainingAt(botPos.getX(), botPos.getY(), botPos.getZ());

            // 2. ChestMenu mayPlace with empty cursor & empty mainHand (empty inventory fallback AND inventory item probe)
            net.minecraft.world.SimpleContainer chest = new net.minecraft.world.SimpleContainer(27);
            tb.player().containerMenu = net.minecraft.world.inventory.ChestMenu.threeRows(
                    1, tb.player().getInventory(), chest);
            tb.player().getInventory().clearContent();
            tb.bridge().beginServerTick(tb.player(), null);
            BotHardwareBridge.ContainerSlotLayoutView[] emptyInvLayout = tb.bridge().sensors.getContainerSlotLayout();
            helper.assertTrue(emptyInvLayout.length > 0 && emptyInvLayout[0].mayPlace,
                    "Chest slot 0 must report mayPlace==true even when cursor, mainHand, and inventory are empty");
            helper.assertTrue(tb.bridge().sensors.canPlaceItemId(0, "minecraft:oak_planks"),
                    "canPlaceItemId must return true for minecraft:oak_planks in chest slot 0");

            // Add an inventory item -> multi-sample probe still reports mayPlace==true
            tb.player().getInventory().setItem(5, new ItemStack(Items.OAK_PLANKS, 4));
            tb.bridge().beginServerTick(tb.player(), null);
            BotHardwareBridge.ContainerSlotLayoutView[] withInvLayout = tb.bridge().sensors.getContainerSlotLayout();
            helper.assertTrue(withInvLayout[0].mayPlace,
                    "Chest slot 0 must report mayPlace==true when cursor & mainHand are empty but inventory has items");

            // 3. ResultSlot (crafting output) must return mayPlace==false and canPlaceItemId==false
            net.minecraft.world.inventory.CraftingMenu craftMenu = new net.minecraft.world.inventory.CraftingMenu(
                    2, tb.player().getInventory());
            tb.player().containerMenu = craftMenu;
            tb.bridge().beginServerTick(tb.player(), null);
            helper.assertTrue(!tb.bridge().sensors.canPlaceItemId(0, "minecraft:oak_planks"),
                    "Crafting ResultSlot 0 must report canPlaceItemId==false");
            BotHardwareBridge.ContainerSlotLayoutView[] craftLayout = tb.bridge().sensors.getContainerSlotLayout();
            helper.assertTrue(!craftLayout[0].mayPlace,
                    "Crafting ResultSlot 0 must report mayPlace==false");

            helper.succeed();
        } finally {
            removeTestBot(helper, tb);
        }
    }

    @GameTest(template = "empty_11x11", timeoutTicks = 100)
    public static void canonicalFluidDetectionHandlesFlowingSoulSandAndBoat(GameTestHelper helper) {
        fillStoneFloor(helper, 1, 9, 1, 1, 9);
        // Pool with flowing water
        BlockPos waterRel = new BlockPos(5, 2, 5);
        helper.setBlock(waterRel, Blocks.WATER);
        BlockPos flowingRel = new BlockPos(6, 2, 5);
        helper.setBlock(flowingRel, Blocks.WATER.defaultBlockState().setValue(
                net.minecraft.world.level.block.LiquidBlock.LEVEL, 3));
        // Soul sand underwater (base of bubble column)
        BlockPos soulRel = new BlockPos(4, 1, 5);
        helper.setBlock(soulRel, Blocks.SOUL_SAND);
        helper.setBlock(new BlockPos(4, 2, 5), Blocks.WATER);

        TestBot tb = spawnTestBot(helper, 5.5, 2.0, 5.5);
        try {
            ServerLevel level = helper.getLevel();
            var stillId = dev.minefriend.world.WorldSnapshotService.canonicalFluidId(
                    level.getFluidState(helper.absolutePos(waterRel)));
            var flowId = dev.minefriend.world.WorldSnapshotService.canonicalFluidId(
                    level.getFluidState(helper.absolutePos(flowingRel)));
            helper.assertTrue("minecraft:water".equals(stillId) && "minecraft:water".equals(flowId),
                    "Flowing and source water must canonicalize to minecraft:water (still=" + stillId + ", flow=" + flowId + ")");

            // Feet in water -> detects minecraft:water
            var feetFs = dev.minefriend.world.WorldSnapshotService.detectFeetFluidState(level, tb.player());
            helper.assertTrue("minecraft:water".equals(dev.minefriend.world.WorldSnapshotService.canonicalFluidId(feetFs)),
                    "Bot standing in water must report feet_fluid=minecraft:water");

            // Bot standing on soul sand underwater -> still detects minecraft:water
            Vec3 soulPos = helper.absoluteVec(new Vec3(4.5, 1.875, 5.5));
            tb.player().teleportTo(level, soulPos.x, soulPos.y, soulPos.z, 0f, 0f);
            var soulFs = dev.minefriend.world.WorldSnapshotService.detectFeetFluidState(level, tb.player());
            helper.assertTrue("minecraft:water".equals(dev.minefriend.world.WorldSnapshotService.canonicalFluidId(soulFs)),
                    "Bot standing on submerged soul sand must still report feet_fluid=minecraft:water");

            // Riding a dry boat above water -> feet_fluid must be empty
            net.minecraft.world.entity.vehicle.Boat boat = new net.minecraft.world.entity.vehicle.Boat(
                    EntityType.BOAT, level);
            Vec3 boatPos = helper.absoluteVec(new Vec3(5.5, 2.6, 5.5));
            boat.setPos(boatPos.x, boatPos.y, boatPos.z);
            level.addFreshEntity(boat);
            tb.player().startRiding(boat, true);
            var boatFs = dev.minefriend.world.WorldSnapshotService.detectFeetFluidState(level, tb.player());
            helper.assertTrue(boatFs.isEmpty(),
                    "Bot riding a dry boat must NOT report feet_fluid");
            tb.player().stopRiding();
            boat.discard();

            helper.succeed();
        } finally {
            removeTestBot(helper, tb);
        }
    }

    @GameTest(template = "empty_11x11", timeoutTicks = 100)
    public static void sceneSensorOutdoorAndEnclosed(GameTestHelper helper) {
        fillStoneFloor(helper, 2, 8, 1, 2, 8);
        TestBot tb = spawnTestBot(helper, 5.5, 2.0, 5.5);
        try {
            ServerLevel level = helper.getLevel();
            // GameTest wraps empty_11x11 in an invisible minecraft:barrier cage; clear roof barriers above the bot for open sky!
            for (int ry = 10; ry <= 14; ry++) {
                BlockPos abs = helper.absolutePos(new BlockPos(5, ry, 5));
                if (level.getBlockState(abs).is(Blocks.BARRIER)) {
                    level.setBlockAndUpdate(abs, Blocks.AIR.defaultBlockState());
                }
            }
            var outdoor = dev.minefriend.world.SceneSensorService.buildScene(level, tb.player(), null, null);
            helper.assertTrue("outdoor".equals(outdoor.scene().get("mode").getAsString()),
                    "Open sky must classify as outdoor, got: " + outdoor.scene());
            helper.assertTrue(outdoor.scene().has("grid") && outdoor.scene().getAsJsonArray("grid").size() == 9,
                    "Outdoor scene must emit 9x9 grid");
            helper.assertTrue(outdoor.scene().has("legend") && outdoor.scene().getAsJsonObject("legend").size() > 0,
                    "Outdoor scene must emit dynamic legend");
            int outBytes = outdoor.scene().toString().getBytes(StandardCharsets.UTF_8).length;
            helper.assertTrue(outBytes <= dev.minefriend.world.SceneSensorService.MAX_SCENE_BYTES,
                    "Outdoor scene exceeds 2048B cap: " + outBytes);

            // Place solid stone roof directly above bot -> switches to enclosed with 8 rays + ceil_d
            fillStoneFloor(helper, 3, 7, 5, 3, 7);
            var enclosed = dev.minefriend.world.SceneSensorService.buildScene(level, tb.player(), null, null);
            helper.assertTrue("enclosed".equals(enclosed.scene().get("mode").getAsString()),
                    "Roofed room must classify as enclosed, got: " + enclosed.scene());
            helper.assertTrue(enclosed.scene().has("rays") && enclosed.scene().getAsJsonObject("rays").size() == 8,
                    "Enclosed scene must emit 8 compass rays");
            helper.assertTrue(enclosed.scene().has("ceil_d"),
                    "Enclosed scene must report ceil_d");
            int encBytes = enclosed.scene().toString().getBytes(StandardCharsets.UTF_8).length;
            helper.assertTrue(encBytes <= dev.minefriend.world.SceneSensorService.MAX_SCENE_BYTES,
                    "Enclosed scene exceeds 2048B cap: " + encBytes);

            helper.succeed();
        } finally {
            removeTestBot(helper, tb);
        }
    }
}
