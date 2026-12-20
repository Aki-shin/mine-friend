package dev.minefriend.brain;

import com.google.gson.Gson;
import dev.minefriend.MineFriendRuntime;
import dev.minefriend.client.ClientBridge;
import dev.minefriend.events.EventBusQueue;
import dev.minefriend.memory.AgentStateService;
import dev.minefriend.memory.ModKnowledgeService;
import dev.minefriend.memory.WorldMapService;
import dev.minefriend.server.CompanionServerPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.Holder;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.TagKey;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.CraftingMenu;
import net.minecraft.world.inventory.RecipeBookMenu;
import net.minecraft.world.inventory.RecipeBookType;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.pattern.BlockInWorld;
import net.minecraft.world.level.block.state.properties.Property;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * Package-private per-bridge tick, physical control, telemetry, and static datapack cache container.
 * MUST NEVER be exposed in {@link JsSandboxRuntime}'s ClassShutter allowlist, and MUST NEVER be shared
 * between a live {@link BotHardwareBridge} and a read-only query view.
 */
final class BridgeTickState {
    static final Gson COMPACT_GSON = new Gson();
    static final AtomicLong DATAPACK_EPOCH = new AtomicLong(1L);
    static final ConcurrentHashMap<Block, String> BLOCK_ID_CACHE = new ConcurrentHashMap<>();
    static final ConcurrentHashMap<String, Set<Block>> FILTER_BLOCK_CACHE = new ConcurrentHashMap<>();
    static final ConcurrentHashMap<String, Set<Block>> TAG_BLOCK_CACHE = new ConcurrentHashMap<>();
    static final ConcurrentHashMap<String, String> RECIPE_QUERY_CACHE = new ConcurrentHashMap<>();

    final MineFriendRuntime runtime;
    final AgentStateService agentStateOverride;
    final EventBusQueue eventBusOverride;
    final JsBrainEngine jsBrainOverride;
    final WorldMapService worldMapOverride;
    volatile ModKnowledgeService modKnowledgeOverride;
    final Consumer<String> selfChatMarker;

    volatile boolean readOnlyView = false;
    volatile boolean wasBusyLastTick = false;
    volatile boolean isListeningNow = false;

    boolean controlsOwnedByBrain = false;
    boolean holdingUse = false;
    BlockPos miningBlockPos = null;
    volatile float serverMiningProgress = 0.0f;

    BlockPos lastInteractedBlockPos = null;
    String lastInteractedBlockKind = "";
    long lastInteractedBlockMs = 0L;
    int lastIndexedContainerId = -1;
    int lastIndexedContainerHash = 0;

    final ConcurrentHashMap<String, Long> blocksBrokenCounts = new ConcurrentHashMap<>();
    final ConcurrentHashMap<String, Long> blocksPlacedCounts = new ConcurrentHashMap<>();
    final AtomicLong totalBlocksBroken = new AtomicLong(0L);
    final AtomicLong totalBlocksPlaced = new AtomicLong(0L);
    final AtomicLong notablePlacementSeq = new AtomicLong(0);
    final ArrayDeque<BotHardwareBridge.PlacedNotableBlock> recentNotablePlacements = new ArrayDeque<>();
    volatile String lastOutcomeJson = "";
    volatile long lastOutcomeAtMs = 0L;
    volatile double totalPathDistance = 0.0;
    volatile long jumpEvents = 0L;
    volatile long waterTicks = 0L;
    volatile long airTicks = 0L;
    boolean hasPrevMotionSample = false;
    double prevMotionX = 0.0;
    double prevMotionY = 0.0;
    double prevMotionZ = 0.0;
    double prevMotionDy = 0.0;
    boolean friendVisCachedThisTick = false;
    boolean friendVisibleThisTick = false;
    boolean friendHeightCachedThisTick = false;
    double friendHeightThisTick = 0.0;
    boolean prevMotionOnGround = true;
    int pathCallsThisTick = 0;
    volatile long lastJsSayMs = 0L;

    final Map<String, Long> notifyCooldowns = new HashMap<>();
    final Map<String, Long> peerMsgCooldowns = new HashMap<>();

    Player player;
    Level level;
    Player friendEntity;
    boolean serverMode = false;

    boolean controlsSetThisTick = false;
    boolean usedItemThisTick = false;
    boolean minedBlockThisTick = false;
    int creativeBreaksThisTick = 0;
    double creativeSlotTokens = 9.0;
    long creativeSlotLastRefillMs = 0L;

    volatile Runnable onBlockMutated = () -> {};

    BridgeTickState(
            MineFriendRuntime runtime,
            AgentStateService agentStateOverride,
            EventBusQueue eventBusOverride,
            JsBrainEngine jsBrainOverride,
            WorldMapService worldMapOverride,
            Consumer<String> selfChatMarker
    ) {
        this.runtime = runtime;
        this.agentStateOverride = agentStateOverride;
        this.eventBusOverride = eventBusOverride;
        this.jsBrainOverride = jsBrainOverride;
        this.worldMapOverride = worldMapOverride;
        this.selfChatMarker = selfChatMarker;
    }

    static void invalidateDatapackCaches() {
        DATAPACK_EPOCH.incrementAndGet();
        RECIPE_QUERY_CACHE.clear();
        TAG_BLOCK_CACHE.clear();
    }

    AgentStateService agentState() {
        if (agentStateOverride != null) return agentStateOverride;
        return runtime != null ? runtime.getAgentState() : null;
    }

    EventBusQueue eventBus() {
        if (eventBusOverride != null) return eventBusOverride;
        return runtime != null ? runtime.getEventBus() : null;
    }

    JsBrainEngine jsBrain() {
        if (jsBrainOverride != null) return jsBrainOverride;
        return runtime != null ? runtime.getJsBrain() : null;
    }

    WorldMapService worldMap() {
        if (worldMapOverride != null) return worldMapOverride;
        return runtime != null ? runtime.getWorldMap() : null;
    }

    ModKnowledgeService modKnowledge() {
        if (modKnowledgeOverride != null) return modKnowledgeOverride;
        return runtime != null ? runtime.getModKnowledge() : null;
    }

    ClientBridge clientBridge() {
        return runtime != null ? runtime.getClientBridge() : null;
    }

    String currentDimension() {
        return level != null ? level.dimension().location().toString() : "minecraft:overworld";
    }

    void commonBeginTick() {
        this.controlsSetThisTick = false;
        this.usedItemThisTick = false;
        this.minedBlockThisTick = false;
        this.creativeBreaksThisTick = 0;
        this.pathCallsThisTick = 0;
        this.friendVisCachedThisTick = false;
        this.friendVisibleThisTick = false;
        this.friendHeightCachedThisTick = false;
        this.friendHeightThisTick = 0.0;
    }

    void releaseUseInternal() {
        holdingUse = false;
        if (serverMode && player instanceof CompanionServerPlayer sp) {
            if (sp.isUsingItem()) {
                sp.releaseUsingItem();
            }
        } else if (!serverMode && clientBridge() != null) {
            clientBridge().releaseUse(player);
        }
    }

    void resetAll(Runnable visionCacheReset) {
        wasBusyLastTick = false;
        controlsOwnedByBrain = false;
        if (holdingUse) {
            releaseUseInternal();
        }
        if (miningBlockPos != null && serverMode && player instanceof CompanionServerPlayer sp) {
            sp.serverLevel().destroyBlockProgress(sp.getId(), miningBlockPos, -1);
        } else if (!serverMode && clientBridge() != null) {
            clientBridge().stopDestroyBlock();
        }
        miningBlockPos = null;
        serverMiningProgress = 0.0f;
        lastOutcomeJson = "";
        lastOutcomeAtMs = 0L;
        lastInteractedBlockPos = null;
        lastIndexedContainerId = -1;
        lastIndexedContainerHash = 0;
        hasPrevMotionSample = false;
        if (visionCacheReset != null) {
            visionCacheReset.run();
        }
        if (serverMode && player instanceof CompanionServerPlayer sp) {
            sp.clearMovementControls();
        } else if (!serverMode && clientBridge() != null) {
            clientBridge().clearAllVirtualInput();
        }
    }

    void recordProprioceptionTick() {
        if (player == null || player.isRemoved()) return;
        double x = player.getX();
        double y = player.getY();
        double z = player.getZ();
        boolean onGround = player.onGround();
        boolean inWater = player.isInWater();
        if (inWater) waterTicks++;
        if (!onGround && !inWater && !player.isPassenger()) airTicks++;
        if (hasPrevMotionSample) {
            double dx = x - prevMotionX;
            double dy = y - prevMotionY;
            double dz = z - prevMotionZ;
            double stepDist = Math.sqrt(dx * dx + dy * dy + dz * dz);
            if (stepDist > 0.005 && stepDist < 8.0) {
                totalPathDistance += stepDist;
            }
            if ((prevMotionOnGround && !onGround && dy > 0.08)
                    || (inWater && dy > 0.06 && prevMotionDy <= 0.02)) {
                jumpEvents++;
            }
            prevMotionDy = dy;
        } else {
            hasPrevMotionSample = true;
            prevMotionDy = 0.0;
        }
        prevMotionX = x;
        prevMotionY = y;
        prevMotionZ = z;
        prevMotionOnGround = onGround;
    }

    BotHardwareBridge.ActionTelemetrySnapshot snapshotActionTelemetry() {
        List<BotHardwareBridge.PlacedNotableBlock> notableCopy;
        synchronized (recentNotablePlacements) {
            notableCopy = List.copyOf(recentNotablePlacements);
        }
        JsBrainEngine jb = jsBrain();
        double taskAgeSec = jb != null ? jb.getCurrentTaskAgeSec() : 0.0;
        return new BotHardwareBridge.ActionTelemetrySnapshot(
                Map.copyOf(blocksBrokenCounts),
                Map.copyOf(blocksPlacedCounts),
                notableCopy,
                totalPathDistance,
                jumpEvents,
                waterTicks,
                airTicks,
                taskAgeSec
        );
    }

    void recordBlockBroken(String id) {
        onBlockMutated.run();
        if (id == null || id.isBlank() || id.endsWith(":air") || "unloaded".equals(id)) return;
        totalBlocksBroken.incrementAndGet();
        blocksBrokenCounts.merge(id, 1L, Long::sum);
    }

    void recordBlockPlaced(BlockState state, String id, BlockPos pos) {
        onBlockMutated.run();
        if (id == null || id.isBlank() || id.endsWith(":air") || "unloaded".equals(id)) return;
        totalBlocksPlaced.incrementAndGet();
        blocksPlacedCounts.merge(id, 1L, Long::sum);
        if (pos != null && isNotablePlacedBlock(state, id)) {
            long seq = notablePlacementSeq.incrementAndGet();
            BotHardwareBridge.PlacedNotableBlock rec = new BotHardwareBridge.PlacedNotableBlock(
                    seq, id, pos.getX(), pos.getY(), pos.getZ(), System.currentTimeMillis());
            synchronized (recentNotablePlacements) {
                while (recentNotablePlacements.size() >= 24) {
                    recentNotablePlacements.pollFirst();
                }
                recentNotablePlacements.addLast(rec);
            }
        }
    }

    private static boolean isNotablePlacedBlock(BlockState state, String rawId) {
        if (state != null && (state.hasBlockEntity() || state.is(BlockTags.BEDS) || state.is(BlockTags.ANVIL))) {
            return true;
        }
        String id = rawId.toLowerCase(Locale.ROOT);
        return id.contains("crafting_table")
                || id.contains("stonecutter")
                || id.contains("smithing")
                || id.contains("furnace")
                || id.contains("smoker")
                || id.contains("blast_furnace")
                || id.contains("chest")
                || id.contains("barrel")
                || id.contains("_bed")
                || id.contains("anvil")
                || id.contains("enchanting_table");
    }

    static ItemStack getInvStack(Player player, int slot) {
        if (player == null) return ItemStack.EMPTY;
        if (slot == 40) return player.getInventory().offhand.get(0);
        if (slot >= 36 && slot <= 39) return player.getInventory().armor.get(slot - 36);
        if (slot < 0 || slot >= 36) return ItemStack.EMPTY;
        return player.getInventory().getItem(slot);
    }

    static void setInvStack(Player player, int slot, ItemStack stack) {
        if (player == null) return;
        if (slot == 40) {
            player.getInventory().offhand.set(0, stack);
        } else if (slot >= 36 && slot <= 39) {
            player.getInventory().armor.set(slot - 36, stack);
        } else if (slot >= 0 && slot < 36) {
            player.getInventory().setItem(slot, stack);
        }
    }

    synchronized boolean tryConsumeCreativeSlotToken(long nowMs) {
        final double maxTokens = 9.0;
        final double refillPerMs = 4.0 / 1000.0;
        if (creativeSlotLastRefillMs <= 0L) {
            creativeSlotLastRefillMs = nowMs;
        } else if (nowMs > creativeSlotLastRefillMs) {
            double add = (nowMs - creativeSlotLastRefillMs) * refillPerMs;
            creativeSlotTokens = Math.min(maxTokens, creativeSlotTokens + add);
            creativeSlotLastRefillMs = nowMs;
        }
        if (creativeSlotTokens < 1.0) {
            return false;
        }
        creativeSlotTokens -= 1.0;
        return true;
    }

    static boolean isBlockActionRestricted(Player player, Level level, BlockPos bp) {
        if (player == null || level == null || bp == null || player.isSpectator()) return true;
        if (player instanceof ServerPlayer sp) {
            return sp.blockActionRestricted(level, bp, sp.gameMode.getGameModeForPlayer());
        }
        if (!player.getAbilities().mayBuild && !player.isCreative()) {
            return !player.getMainHandItem().canBreakBlockInAdventureMode(new BlockInWorld(level, bp, false));
        }
        return false;
    }

    static boolean canAttackBlockWithStack(Player player, Level level, BlockPos bp, BlockState st, ItemStack stack) {
        if (player == null || level == null || bp == null || st == null || player.isSpectator()) return false;
        if (st.isAir()) return true;
        if (!player.getAbilities().mayBuild && !player.isCreative()) {
            if (stack == null || stack.isEmpty()) return false;
            if (!stack.canBreakBlockInAdventureMode(new BlockInWorld(level, bp, false))) {
                return false;
            }
        }
        return stack == null || stack.isEmpty() || stack.getItem().canAttackBlock(st, level, bp, player);
    }

    static boolean isCrafting3x3Menu(AbstractContainerMenu menu) {
        if (menu == null) return false;
        if (menu instanceof CraftingMenu) return true;
        if (menu instanceof RecipeBookMenu<?, ?> rbm) {
            return rbm.getRecipeBookType() == RecipeBookType.CRAFTING
                    && rbm.getGridWidth() >= 3
                    && rbm.getGridHeight() >= 3;
        }
        return false;
    }

    static Direction parseDirection(String face) {
        if (face == null || face.isBlank()) return Direction.UP;
        Direction d = Direction.byName(face.trim().toLowerCase(Locale.ROOT));
        return d != null ? d : Direction.UP;
    }

    static String blockId(Block block) {
        if (block == null) return "minecraft:air";
        return BLOCK_ID_CACHE.computeIfAbsent(block, b -> BuiltInRegistries.BLOCK.getKey(b).toString());
    }

    static String itemId(ItemStack stack) {
        if (stack == null || stack.isEmpty()) return "minecraft:air";
        return BuiltInRegistries.ITEM.getKey(stack.getItem()).toString();
    }

    static Set<Block> resolveBlocksByTag(String rawTag) {
        if (rawTag == null || rawTag.isBlank()) return Set.of();
        String clean = rawTag.trim().toLowerCase(Locale.ROOT);
        if (clean.startsWith("#")) clean = clean.substring(1);
        ResourceLocation rl = ResourceLocation.tryParse(clean);
        if (rl == null) return Set.of();
        if (TAG_BLOCK_CACHE.size() > 256) {
            TAG_BLOCK_CACHE.clear();
        }
        return TAG_BLOCK_CACHE.computeIfAbsent(rl.toString(), k -> {
            TagKey<Block> key = TagKey.create(Registries.BLOCK, rl);
            List<Block> matched = new ArrayList<>();
            BuiltInRegistries.BLOCK.getTag(key).ifPresent(holders -> {
                for (Holder<Block> h : holders) {
                    Block b = h.value();
                    if (b == Blocks.AIR || b == Blocks.CAVE_AIR || b == Blocks.VOID_AIR) continue;
                    matched.add(b);
                }
            });
            return Set.copyOf(matched);
        });
    }

    static Set<Block> resolveMatchingBlocks(String needle) {
        if (needle == null || needle.isBlank()) return Set.of();
        if (needle.indexOf(',') >= 0) {
            LinkedHashSet<Block> union = new LinkedHashSet<>();
            for (String rawTok : needle.split(",")) {
                String tok = rawTok.trim();
                if (!tok.isEmpty()) {
                    union.addAll(resolveMatchingSingleToken(tok));
                }
            }
            return union.isEmpty() ? Set.of() : Set.copyOf(union);
        }
        return resolveMatchingSingleToken(needle.trim());
    }

    private static Set<Block> resolveMatchingSingleToken(String needle) {
        if (needle == null || needle.isBlank()) return Set.of();
        if (needle.startsWith("#")) {
            return resolveBlocksByTag(needle);
        }
        if (FILTER_BLOCK_CACHE.size() > 256) {
            FILTER_BLOCK_CACHE.clear();
        }
        return FILTER_BLOCK_CACHE.computeIfAbsent(needle, key -> {
            List<Block> matched = new ArrayList<>();
            for (Block b : BuiltInRegistries.BLOCK) {
                if (b == Blocks.AIR || b == Blocks.CAVE_AIR || b == Blocks.VOID_AIR) continue;
                if (blockId(b).contains(key)) {
                    matched.add(b);
                }
            }
            return Set.copyOf(matched);
        });
    }

    @SuppressWarnings("unchecked")
    static <T extends Comparable<T>> String formatPropertyValue(Property<T> prop, Comparable<?> raw) {
        try {
            return prop.getName(prop.getValueClass().cast(raw));
        } catch (Throwable ignored) {
            return String.valueOf(raw);
        }
    }
}
