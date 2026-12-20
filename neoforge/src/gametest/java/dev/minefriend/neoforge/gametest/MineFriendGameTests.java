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
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.network.CommonListenerCookie;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.monster.Zombie;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.block.Blocks;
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
            helper.assertTrue(estTicks > 0 && estTicks <= 20,
                    "Expected realistic dirt+iron_shovel estimateMineTicks in [1..20], got: " + estTicks);

            boolean broken = false;
            for (int tick = 0; tick < 30; tick++) {
                tb.bridge().beginServerTick(tb.player(), null);
                tb.bridge().raw.mineBlockFace(dirtAbs.getX(), dirtAbs.getY(), dirtAbs.getZ(), "north");
                if (helper.getLevel().getBlockState(dirtAbs).isAir()) {
                    broken = true;
                    break;
                }
            }
            helper.assertTrue(broken, "Dirt block should physically break within 30 ticks with iron shovel");
            helper.assertTrue(tb.bridge().getTotalBlocksBroken() >= 1L,
                    "totalBlocksBroken counter must increment after breaking dirt");

            // Build 5x5 closed oak fence pen around (5, 2, 6) with oak fence gate at (5, 2, 4)
            for (int x = 3; x <= 7; x++) {
                for (int z = 4; z <= 8; z++) {
                    boolean border = (x == 3 || x == 7 || z == 4 || z == 8);
                    helper.setBlock(new BlockPos(x, 2, z), border ? Blocks.OAK_FENCE : Blocks.AIR);
                }
            }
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
            helper.assertTrue(sealedJson.get("enclosed").getAsBoolean(),
                    "Sealed fence pen with closed gate must report enclosed==true, got: " + sealedJson);

            // Open gate -> must detect leak immediately
            helper.setBlock(gateRel, Blocks.OAK_FENCE_GATE.defaultBlockState().setValue(FenceGateBlock.OPEN, true));
            tb.bridge().beginServerTick(tb.player(), null);
            helper.assertTrue(tb.bridge().sensors.isBlockPassable(gateAbs.getX(), gateAbs.getY(), gateAbs.getZ()),
                    "Open fence gate must report isBlockPassable == true");
            JsonObject leakedJson = JsonParser.parseString(
                    tb.bridge().sensors.checkEnclosureJson(centerAbs.getX(), centerAbs.getY(), centerAbs.getZ(), 3, 128, 1.0))
                    .getAsJsonObject();
            helper.assertTrue(!leakedJson.get("enclosed").getAsBoolean() && leakedJson.get("escaped").getAsBoolean(),
                    "Fence pen with open gate must report enclosed==false & escaped==true, got: " + leakedJson);

            helper.succeed();
        } finally {
            removeTestBot(helper, tb);
        }
    }
}
