package dev.minefriend.brain;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import dev.minefriend.mixin.AbstractContainerMenuAccessor;
import dev.minefriend.modded.ModdedInspectorService;
import dev.minefriend.world.WorldSoundTracker;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.FluidTags;
import net.minecraft.tags.TagKey;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.inventory.DataSlot;
import net.minecraft.world.inventory.InventoryMenu;
import net.minecraft.world.inventory.MerchantMenu;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.ProjectileWeaponItem;
import net.minecraft.world.item.component.WritableBookContent;
import net.minecraft.world.item.component.WrittenBookContent;
import net.minecraft.world.item.crafting.AbstractCookingRecipe;
import net.minecraft.world.item.crafting.BlastingRecipe;
import net.minecraft.world.item.crafting.CampfireCookingRecipe;
import net.minecraft.world.item.crafting.CraftingRecipe;
import net.minecraft.world.item.crafting.Ingredient;
import net.minecraft.world.item.crafting.Recipe;
import net.minecraft.world.item.crafting.RecipeHolder;
import net.minecraft.world.item.crafting.SmeltingRecipe;
import net.minecraft.world.item.crafting.SmithingRecipe;
import net.minecraft.world.item.crafting.SmokingRecipe;
import net.minecraft.world.item.crafting.StonecutterRecipe;
import net.minecraft.world.item.trading.MerchantOffer;
import net.minecraft.world.level.block.BedBlock;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.LecternBlockEntity;
import net.minecraft.world.level.block.entity.SignBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.Property;
import net.minecraft.world.phys.shapes.VoxelShape;

import java.util.ArrayDeque;
import java.util.HashSet;
import java.util.LinkedHashMap;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.level.LightLayer;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Predicate;

/**
 * Read-only world, inventory, container layout, sound, and recipe perception API exposed to JS as {@code ctx.sensors}.
 * Never holds any reference to {@link BotActuatorApi}.
 */
public final class BotSensorsApi {
    private final BridgeTickState state;
    private final BotVisionScanner vision;

    BotSensorsApi(BridgeTickState state, BotVisionScanner vision) {
        this.state = state;
        this.vision = vision;
    }

    public long getRecipeEpoch() {
        return BridgeTickState.DATAPACK_EPOCH.get();
    }

    public long getDayTime() {
        return state.level != null ? state.level.getDayTime() % 24000L : 0L;
    }

    public long getGameTime() {
        return state.level != null ? state.level.getGameTime() : 0L;
    }

    public boolean hasSkyLight() {
        return state.level != null && state.level.dimensionType().hasSkyLight();
    }

    public boolean hasFixedTime() {
        return state.level != null && state.level.dimensionType().hasFixedTime();
    }

    public boolean hasCeiling() {
        return state.level != null && state.level.dimensionType().hasCeiling();
    }

    public boolean isNight() {
        if (!hasSkyLight() || hasFixedTime()) return false;
        long t = getDayTime();
        return t >= 13000L && t <= 23000L;
    }

    public boolean isRaining() {
        return hasSkyLight() && !hasCeiling() && state.level != null && state.level.isRaining();
    }

    public boolean isRainingAt(int x, int y, int z) {
        if (!hasSkyLight() || hasCeiling() || state.level == null || !vision.canSenseBlockAt(x, y, z)) return false;
        return state.level.isRainingAt(new BlockPos(x, y, z));
    }

    public boolean isThundering() {
        return hasSkyLight() && !hasCeiling() && state.level != null && state.level.isThundering();
    }

    public boolean isLoaded(int x, int z) {
        return state.level != null && state.level.hasChunk(x >> 4, z >> 4);
    }

    public int getSurfaceY(int x, int z) {
        if (state.level == null || !state.level.hasChunk(x >> 4, z >> 4)) {
            return state.level != null ? state.level.getMinBuildHeight() - 1 : -9999;
        }
        return state.level.getChunk(x >> 4, z >> 4).getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x & 15, z & 15) + 1;
    }

    public String getBiomeAt(int x, int y, int z) {
        BlockPos bp = new BlockPos(x, y, z);
        if (state.level == null || !state.level.isLoaded(bp)) return "unloaded";
        return state.level.getBiome(bp).unwrapKey().map(k -> k.location().toString()).orElse("unknown");
    }

    public int getBlockLight(int x, int y, int z) {
        if (!vision.canSenseBlockAt(x, y, z)) return 0;
        return state.level.getBrightness(LightLayer.BLOCK, new BlockPos(x, y, z));
    }

    public int getSkyLight(int x, int y, int z) {
        if (!vision.canSenseBlockAt(x, y, z)) return 0;
        return state.level.getBrightness(LightLayer.SKY, new BlockPos(x, y, z));
    }

    public String getBlockId(int x, int y, int z) {
        BlockPos bp = new BlockPos(x, y, z);
        if (state.level == null || !state.level.isLoaded(bp)) return "unloaded";
        if (!vision.canSenseBlockAt(x, y, z)) return "occluded";
        BlockState st = state.level.getBlockState(bp);
        return BridgeTickState.blockId(st.getBlock());
    }

    public BotHardwareBridge.FluidView getFluidAt(int x, int y, int z) {
        BlockPos bp = new BlockPos(x, y, z);
        if (state.level == null || !state.level.isLoaded(bp)) {
            return new BotHardwareBridge.FluidView("unloaded", true, false, 0, 0, false, false);
        }
        if (!vision.canSenseBlockAt(x, y, z)) {
            return new BotHardwareBridge.FluidView("occluded", true, false, 0, 0, false, false);
        }
        FluidState fs = state.level.getFluidState(bp);
        if (fs.isEmpty()) {
            return new BotHardwareBridge.FluidView("minecraft:empty", true, false, 0, 0, false, false);
        }
        String fid = BuiltInRegistries.FLUID.getKey(fs.getType()).toString();
        int amt = fs.getAmount();
        int lvl = fs.isSource() ? 0 : Math.max(0, 8 - amt);
        return new BotHardwareBridge.FluidView(fid, false, fs.isSource(), lvl, amt, fs.is(FluidTags.WATER), fs.is(FluidTags.LAVA));
    }

    public String getBlockStatePropsJson(int x, int y, int z) {
        if (!vision.canSenseBlockAt(x, y, z)) return "{}";
        BlockPos bp = new BlockPos(x, y, z);
        BlockState st = state.level.getBlockState(bp);
        var vals = st.getValues();
        if (vals.isEmpty()) return "{}";
        JsonObject obj = new JsonObject();
        for (Map.Entry<Property<?>, Comparable<?>> entry : vals.entrySet()) {
            obj.addProperty(entry.getKey().getName(), BridgeTickState.formatPropertyValue(entry.getKey(), entry.getValue()));
        }
        return BridgeTickState.COMPACT_GSON.toJson(obj);
    }

    public String getBlockTextJson(int x, int y, int z) {
        if (!vision.canInspectBlockDetails(x, y, z)) return "{}";
        BlockPos bp = new BlockPos(x, y, z);
        BlockEntity be = state.level.getBlockEntity(bp);
        if (be instanceof SignBlockEntity sign) {
            JsonObject obj = new JsonObject();
            obj.addProperty("kind", "sign");
            JsonArray front = new JsonArray();
            for (Component c : sign.getFrontText().getMessages(false)) {
                front.add(c != null ? c.getString() : "");
            }
            JsonArray back = new JsonArray();
            for (Component c : sign.getBackText().getMessages(false)) {
                back.add(c != null ? c.getString() : "");
            }
            obj.add("front", front);
            obj.add("back", back);
            return BridgeTickState.COMPACT_GSON.toJson(obj);
        }
        if (be instanceof LecternBlockEntity lectern) {
            JsonObject obj = new JsonObject();
            obj.addProperty("kind", "lectern");
            obj.addProperty("page", lectern.getPage());
            ItemStack book = lectern.getBook();
            JsonArray pagesArr = new JsonArray();
            if (!book.isEmpty()) {
                WrittenBookContent written = book.get(DataComponents.WRITTEN_BOOK_CONTENT);
                if (written != null) {
                    obj.addProperty("title", written.title() != null ? written.title().raw() : "");
                    obj.addProperty("author", written.author() != null ? written.author() : "");
                    for (Component pageComp : written.getPages(false)) {
                        pagesArr.add(pageComp != null ? pageComp.getString() : "");
                    }
                } else {
                    WritableBookContent writable = book.get(DataComponents.WRITABLE_BOOK_CONTENT);
                    if (writable != null) {
                        writable.getPages(false).forEach(pagesArr::add);
                    }
                }
            }
            obj.add("pages", pagesArr);
            return BridgeTickState.COMPACT_GSON.toJson(obj);
        }
        return "{}";
    }

    public BotHardwareBridge.SoundEventView[] getRecentSounds(int maxAgeMs, double maxDist) {
        if (state.level == null || state.player == null) return new BotHardwareBridge.SoundEventView[0];
        long nowMs = System.currentTimeMillis();
        List<WorldSoundTracker.RecordedSound> list = WorldSoundTracker.query(
                state.currentDimension(), state.player.getX(), state.player.getY(), state.player.getZ(), maxAgeMs, maxDist, 32, nowMs);
        if (list.isEmpty()) return new BotHardwareBridge.SoundEventView[0];
        BotHardwareBridge.SoundEventView[] out = new BotHardwareBridge.SoundEventView[list.size()];
        for (int i = 0; i < list.size(); i++) {
            WorldSoundTracker.RecordedSound r = list.get(i);
            double d = Math.sqrt(state.player.distanceToSqr(r.x(), r.y(), r.z()));
            out[i] = new BotHardwareBridge.SoundEventView(
                    r.soundId(), r.source(), r.x(), r.y(), r.z(), d, r.volume(), r.pitch(), Math.max(0L, nowMs - r.timestampMs()));
        }
        return out;
    }

    public boolean isBlockOpen(int x, int y, int z) {
        if (!vision.canSenseBlockAt(x, y, z)) return false;
        BlockState st = state.level.getBlockState(new BlockPos(x, y, z));
        return st.hasProperty(BlockStateProperties.OPEN) && st.getValue(BlockStateProperties.OPEN);
    }

    /**
     * Returns true when the block at (x, y, z) has an empty collision shape (air, open fence gate,
     * open door/trapdoor, tall grass, signs, etc.) and false for closed gates, fences, walls, or solids.
     */
    public boolean isBlockPassable(int x, int y, int z) {
        if (!vision.canSenseBlockAt(x, y, z)) return false;
        BlockPos bp = new BlockPos(x, y, z);
        BlockState st = state.level.getBlockState(bp);
        if (st.hasProperty(BlockStateProperties.OPEN) && st.getValue(BlockStateProperties.OPEN)) {
            return true;
        }
        return st.getCollisionShape(state.level, bp).isEmpty();
    }

    /**
     * Exact server/client destroy progress per 20Hz tick for the companion's current main-hand tool,
     * enchantments, effects, and water/air state. Returns 1.0 for air, instant-break zero-hardness blocks,
     * or Creative breakable blocks; 0.0 for occluded/unloaded/unbreakable/restricted/sword-in-creative.
     */
    public float getDestroyProgressPerTick(int x, int y, int z) {
        if (state.level == null || state.player == null || !vision.canSenseBlockAt(x, y, z)) {
            return 0.0f;
        }
        BlockPos bp = new BlockPos(x, y, z);
        BlockState st = state.level.getBlockState(bp);
        if (st.isAir()) return 1.0f;
        if (BridgeTickState.isBlockActionRestricted(state.player, state.level, bp)) {
            return 0.0f;
        }
        if (state.player.isCreative() && state.player.getAbilities().instabuild) {
            return state.player.getMainHandItem().getItem().canAttackBlock(st, state.level, bp, state.player)
                    ? 1.0f : 0.0f;
        }
        float delta = st.getDestroyProgress(state.player, state.level, bp);
        if (Float.isInfinite(delta) && delta > 0.0f) return 1.0f;
        return Float.isFinite(delta) && delta > 0.0f ? delta : 0.0f;
    }

    /**
     * Estimated 20Hz ticks to break (x, y, z) with the current main-hand tool and physics state.
     * Returns 0 for air, 1 for instant-break zero-hardness or Creative breakable blocks,
     * -1 for occluded/unloaded/unbreakable/restricted/sword-in-creative.
     */
    public int estimateMineTicks(int x, int y, int z) {
        if (state.level == null || state.player == null || !vision.canSenseBlockAt(x, y, z)) {
            return -1;
        }
        BlockPos bp = new BlockPos(x, y, z);
        BlockState st = state.level.getBlockState(bp);
        if (st.isAir()) return 0;
        if (BridgeTickState.isBlockActionRestricted(state.player, state.level, bp)) {
            return -1;
        }
        if (state.player.isCreative() && state.player.getAbilities().instabuild) {
            return state.player.getMainHandItem().getItem().canAttackBlock(st, state.level, bp, state.player)
                    ? 1 : -1;
        }
        float delta = st.getDestroyProgress(state.player, state.level, bp);
        if (Float.isInfinite(delta) && delta > 0.0f) return 1;
        if (!Float.isFinite(delta) || delta <= 0.0f) return -1;
        return Math.max(1, (int) Math.ceil(1.0 / delta));
    }

    public boolean canAttackBlockWith(int invSlot, int x, int y, int z) {
        if (state.level == null || state.player == null || !vision.canSenseBlockAt(x, y, z)) {
            return false;
        }
        BlockPos bp = new BlockPos(x, y, z);
        BlockState st = state.level.getBlockState(bp);
        ItemStack stack = BridgeTickState.getInvStack(state.player, invSlot);
        return BridgeTickState.canAttackBlockWithStack(state.player, state.level, bp, st, stack);
    }

    public boolean canBreakWithHeldItem(int x, int y, int z) {
        if (state.player == null) return false;
        return canAttackBlockWith(state.player.getInventory().selected, x, y, z);
    }

    /**
     * Bounded, mod-agnostic 3D VoxelShape walking/stepping flood-fill to verify spatial enclosure integrity.
     * Detects open fence gates, doors, low walls, missing blocks, or step-out leaks without hardcoding block IDs.
     */
    public String checkEnclosureJson(int startX, int startY, int startZ, int maxRadius, int maxCells, double entityHeight) {
        JsonObject out = new JsonObject();
        if (state.level == null || state.player == null) {
            out.addProperty("enclosed", false);
            out.addProperty("escaped", false);
            out.addProperty("timed_out", false);
            out.addProperty("visited_cells", 0);
            out.add("leak_cells", new JsonArray());
            out.add("leak_blocks", new JsonArray());
            return BridgeTickState.COMPACT_GSON.toJson(out);
        }
        int rad = Math.max(2, Math.min(24, maxRadius));
        int cap = Math.max(16, Math.min(1024, maxCells));
        double entH = Double.isFinite(entityHeight) ? Math.max(0.4, Math.min(2.5, entityHeight)) : 1.0;
        int clearanceBlocks = Math.max(1, (int) Math.ceil(entH - 1e-6));
        long remBudget = JsSandboxRuntime.getRemainingBudgetNs();
        long localBudgetNs = remBudget > 0L ? Math.min(3_000_000L, remBudget) : 3_000_000L;
        long deadlineNs = System.nanoTime() + localBudgetNs;

        ArrayDeque<long[]> q = new ArrayDeque<>();
        HashSet<Long> visited = new HashSet<>();
        JsonArray leakCells = new JsonArray();
        LinkedHashMap<Long, JsonObject> leakBlocks = new LinkedHashMap<>();
        boolean escaped = false;
        boolean timedOut = false;

        int minX = startX, maxX = startX, minY = startY, maxY = startY, minZ = startZ, maxZ = startZ;
        long startKey = BlockPos.asLong(startX, startY, startZ);
        visited.add(startKey);
        q.addLast(new long[]{startX, startY, startZ});
        Direction[] horizDirs = {Direction.NORTH, Direction.SOUTH, Direction.WEST, Direction.EAST};

        while (!q.isEmpty()) {
            if (System.nanoTime() > deadlineNs) {
                timedOut = true;
                break;
            }
            long[] cur = q.pollFirst();
            int cx = (int) cur[0], cy = (int) cur[1], cz = (int) cur[2];
            if (cx < minX) minX = cx;
            if (cx > maxX) maxX = cx;
            if (cy < minY) minY = cy;
            if (cy > maxY) maxY = cy;
            if (cz < minZ) minZ = cz;
            if (cz > maxZ) maxZ = cz;

            double curFloorTop = getFloorCollisionTop(cx, cy - 1, cz);
            for (Direction d : horizDirs) {
                int nx = cx + d.getStepX();
                int nz = cz + d.getStepZ();
                int cheb = Math.max(Math.abs(nx - startX), Math.abs(nz - startZ));

                if (!vision.canSenseBlockAt(nx, cy, nz)) {
                    escaped = true;
                    if (leakCells.size() < 8) {
                        JsonArray lc = new JsonArray();
                        lc.add(nx);
                        lc.add(cy);
                        lc.add(nz);
                        leakCells.add(lc);
                    }
                    continue;
                }

                boolean foundFloorStep = false;
                for (int dy = -1; dy <= 1; dy++) {
                    int ny = cy + dy;
                    if (!vision.canSenseBlockAt(nx, ny, nz)) continue;
                    double targetFloorTop = getFloorCollisionTop(nx, ny - 1, nz);
                    if (targetFloorTop <= 0.0) continue;
                    // Reject stepping onto tall colliders (>1.05 rise such as fences/walls) unless already at comparable height
                    double rise = (ny + targetFloorTop - 1.0) - (cy + curFloorTop - 1.0);
                    if (rise > 1.05) continue;
                    if (!hasVerticalClearance(nx, ny, nz, clearanceBlocks)) continue;
                    if (dy == 1 && !hasVerticalClearance(cx, cy + 1, cz, clearanceBlocks)) continue;

                    foundFloorStep = true;
                    long nKey = BlockPos.asLong(nx, ny, nz);
                    if (cheb > rad) {
                        escaped = true;
                        if (leakCells.size() < 8) {
                            JsonArray lc = new JsonArray();
                            lc.add(nx);
                            lc.add(ny);
                            lc.add(nz);
                            leakCells.add(lc);
                        }
                        recordLeakBlockIfNonAir(leakBlocks, nx, ny, nz);
                        continue;
                    }
                    recordLeakBlockIfNonAir(leakBlocks, nx, ny, nz);
                    if (!visited.add(nKey)) continue;
                    if (visited.size() >= cap) {
                        escaped = true;
                        break;
                    }
                    q.addLast(new long[]{nx, ny, nz});
                }
                if (!foundFloorStep
                        && hasVerticalClearance(nx, cy, nz, clearanceBlocks)
                        && getFloorCollisionTop(nx, cy - 1, nz) <= 0.0
                        && getFloorCollisionTop(nx, cy - 2, nz) <= 0.0) {
                    // Open drop-off / cliff (>= 2 blocks) counts as a leak/escape
                    escaped = true;
                    if (leakCells.size() < 8) {
                        JsonArray lc = new JsonArray();
                        lc.add(nx);
                        lc.add(cy);
                        lc.add(nz);
                        leakCells.add(lc);
                    }
                    recordLeakBlockIfNonAir(leakBlocks, nx, cy, nz);
                }
                if (visited.size() >= cap) break;
            }
            if (visited.size() >= cap) break;
        }

        out.addProperty("enclosed", !escaped && !timedOut);
        out.addProperty("escaped", escaped);
        out.addProperty("timed_out", timedOut);
        out.addProperty("visited_cells", visited.size());
        JsonObject bounds = new JsonObject();
        JsonArray bMin = new JsonArray();
        bMin.add(minX); bMin.add(minY); bMin.add(minZ);
        JsonArray bMax = new JsonArray();
        bMax.add(maxX); bMax.add(maxY); bMax.add(maxZ);
        bounds.add("min", bMin);
        bounds.add("max", bMax);
        out.add("bounds", bounds);
        out.add("leak_cells", leakCells);
        JsonArray lbArr = new JsonArray();
        if (escaped || timedOut) {
            for (JsonObject lb : leakBlocks.values()) {
                lbArr.add(lb);
            }
        }
        out.add("leak_blocks", lbArr);
        return BridgeTickState.COMPACT_GSON.toJson(out);
    }

    private double getFloorCollisionTop(int x, int y, int z) {
        BlockPos bp = new BlockPos(x, y, z);
        if (state.level == null || !state.level.isLoaded(bp)) return -1.0;
        VoxelShape shape = state.level.getBlockState(bp).getCollisionShape(state.level, bp);
        if (shape.isEmpty()) return 0.0;
        return shape.max(Direction.Axis.Y);
    }

    private boolean hasVerticalClearance(int x, int y, int z, int blocks) {
        for (int i = 0; i < blocks; i++) {
            BlockPos bp = new BlockPos(x, y + i, z);
            if (state.level == null || !state.level.isLoaded(bp)) return false;
            BlockState st = state.level.getBlockState(bp);
            if (st.hasProperty(BlockStateProperties.OPEN) && st.getValue(BlockStateProperties.OPEN)) {
                continue;
            }
            VoxelShape shape = st.getCollisionShape(state.level, bp);
            if (!shape.isEmpty()) {
                if (i == 0 && shape.max(Direction.Axis.Y) <= 0.125) {
                    continue;
                }
                return false;
            }
        }
        return true;
    }

    private void recordLeakBlockIfNonAir(LinkedHashMap<Long, JsonObject> out, int x, int y, int z) {
        if (out.size() >= 8) return;
        long key = BlockPos.asLong(x, y, z);
        if (out.containsKey(key)) return;
        BlockPos bp = new BlockPos(x, y, z);
        if (state.level == null || !state.level.isLoaded(bp)) return;
        BlockState st = state.level.getBlockState(bp);
        if (st.isAir()) return;
        if (!st.hasProperty(BlockStateProperties.OPEN)) return;
        if (!st.getValue(BlockStateProperties.OPEN)) return;
        JsonObject lb = new JsonObject();
        lb.addProperty("x", x);
        lb.addProperty("y", y);
        lb.addProperty("z", z);
        lb.addProperty("id", BridgeTickState.blockId(st.getBlock()));
        lb.addProperty("open", true);
        out.put(key, lb);
    }

    public boolean canBeReplaced(int x, int y, int z) {
        return vision.canSenseBlockAt(x, y, z) && state.level.getBlockState(new BlockPos(x, y, z)).canBeReplaced();
    }

    public boolean isFullSolid(int x, int y, int z) {
        if (!vision.canSenseBlockAt(x, y, z)) return false;
        BlockPos bp = new BlockPos(x, y, z);
        return state.level.getBlockState(bp).isCollisionShapeFullBlock(state.level, bp);
    }

    public boolean isClimbable(int x, int y, int z) {
        return vision.canSenseBlockAt(x, y, z) && state.level.getBlockState(new BlockPos(x, y, z)).is(BlockTags.CLIMBABLE);
    }

    public boolean hasBlockEntity(int x, int y, int z) {
        return vision.canSenseBlockAt(x, y, z) && state.level.getBlockState(new BlockPos(x, y, z)).hasBlockEntity();
    }

    public boolean isBedSafeInDimension() {
        return state.level != null && BedBlock.canSetSpawn(state.level);
    }

    public boolean isBedOccupied(int x, int y, int z) {
        if (!vision.canSenseBlockAt(x, y, z)) return false;
        BlockState st = state.level.getBlockState(new BlockPos(x, y, z));
        return st.hasProperty(BedBlock.OCCUPIED) && st.getValue(BedBlock.OCCUPIED);
    }

    public String[] getBlockTags(int x, int y, int z) {
        if (!vision.canSenseBlockAt(x, y, z)) return new String[0];
        return state.level.getBlockState(new BlockPos(x, y, z)).getTags().map(t -> "#" + t.location()).limit(24).toArray(String[]::new);
    }

    public boolean hasBlockTag(int x, int y, int z, String tagId) {
        if (tagId == null || tagId.isBlank() || !vision.canSenseBlockAt(x, y, z)) return false;
        String clean = tagId.trim().toLowerCase(Locale.ROOT);
        if (clean.startsWith("#")) clean = clean.substring(1);
        ResourceLocation rl = ResourceLocation.tryParse(clean);
        if (rl == null) return false;
        return state.level.getBlockState(new BlockPos(x, y, z)).is(TagKey.create(Registries.BLOCK, rl));
    }

    public BotHardwareBridge.BlockTarget[] scanBlocksByTag(String tagId, int radius, int verticalRange, int maxResults) {
        if (tagId == null || tagId.isBlank()) return new BotHardwareBridge.BlockTarget[0];
        String norm = tagId.trim().toLowerCase(Locale.ROOT);
        if (!norm.startsWith("#")) norm = "#" + norm;
        return scanBlocks(norm, radius, verticalRange, maxResults);
    }

    public BotHardwareBridge.BlockTarget[] scanSurfaceBlocksByTag(String tagId, int radius, int maxResults) {
        if (tagId == null || tagId.isBlank()) return new BotHardwareBridge.BlockTarget[0];
        String norm = tagId.trim().toLowerCase(Locale.ROOT);
        if (!norm.startsWith("#")) norm = "#" + norm;
        return scanSurfaceBlocks(norm, radius, maxResults);
    }

    public boolean hasBlockLos(int x, int y, int z) {
        return vision.hasBlockLos(x, y, z);
    }

    public BotHardwareBridge.BlockTarget[] scanVisibleBlocks(String filterSubstr, int radius, int verticalRange, int maxResults) {
        return vision.scanVisibleBlocks(filterSubstr, radius, verticalRange, maxResults, 0);
    }

    public BotHardwareBridge.BlockTarget[] scanVisibleBlocks(String filterSubstr, int radius, int verticalRange, int maxResults, int minLight) {
        return vision.scanVisibleBlocks(filterSubstr, radius, verticalRange, maxResults, minLight);
    }

    public String getBlockEntityNbtJson(int x, int y, int z) {
        return vision.getBlockEntityNbtJson(x, y, z);
    }

    public String getBlockCapabilitiesJson(int x, int y, int z) {
        if (!vision.canInspectBlockDetails(x, y, z)) return "{}";
        dev.minefriend.modded.PlatformCapabilitiesBridge capBridge = dev.minefriend.modded.PlatformCapabilitiesBridge.get();
        if (capBridge == null) return "{}";
        JsonObject caps = capBridge.inspectBlockCapabilities(state.level, new BlockPos(x, y, z));
        return (caps != null && !caps.isEmpty()) ? BridgeTickState.COMPACT_GSON.toJson(caps) : "{}";
    }

    public BotHardwareBridge.BlockTarget[] scanBlockEntities(int radius, int verticalRange, int maxResults) {
        return vision.scanBlockEntities(radius, verticalRange, maxResults);
    }

    public String scanDistinctBlocks(int radius, int verticalRange, int maxResults) {
        return vision.scanDistinctBlocks(radius, verticalRange, maxResults);
    }

    public boolean wasLastScanTruncated() {
        return vision.wasLastScanTruncated();
    }

    public BotHardwareBridge.BlockTarget[] scanBlocks(String filterSubstr, int radius, int verticalRange, int maxResults) {
        return vision.scanBlocks(filterSubstr, radius, verticalRange, maxResults);
    }

    public BotHardwareBridge.BlockTarget[] scanSurfaceBlocks(String filterSubstr, int radius, int maxResults) {
        return vision.scanSurfaceBlocks(filterSubstr, radius, maxResults);
    }

    public BotHardwareBridge.EntityView[] scanEntities(String filterOrCategory, double maxDist, boolean requireLos, int maxResults) {
        return vision.scanEntities(filterOrCategory, maxDist, requireLos, maxResults);
    }

    public BotHardwareBridge.SlotView[] getInventorySlots() {
        if (state.player == null) return new BotHardwareBridge.SlotView[0];
        List<BotHardwareBridge.SlotView> out = new ArrayList<>();
        for (int i = 0; i < 36; i++) {
            ItemStack st = state.player.getInventory().getItem(i);
            if (!st.isEmpty()) out.add(new BotHardwareBridge.SlotView(i, st, state.player));
        }
        for (int a = 0; a < 4; a++) {
            ItemStack st = state.player.getInventory().armor.get(a);
            if (!st.isEmpty()) out.add(new BotHardwareBridge.SlotView(36 + a, st, state.player));
        }
        ItemStack off = state.player.getInventory().offhand.get(0);
        if (!off.isEmpty()) out.add(new BotHardwareBridge.SlotView(40, off, state.player));
        return out.toArray(new BotHardwareBridge.SlotView[0]);
    }

    public BotHardwareBridge.SlotView[] getContainerSlots() {
        if (state.player == null || state.player.containerMenu == null || state.player.containerMenu == state.player.inventoryMenu) {
            return new BotHardwareBridge.SlotView[0];
        }
        if (!state.readOnlyView) {
            BotCognitionBridges.syncOpenContainerToWorldMap(state);
        }
        List<BotHardwareBridge.SlotView> out = new ArrayList<>();
        var slots = state.player.containerMenu.slots;
        for (int i = 0; i < slots.size(); i++) {
            ItemStack st = slots.get(i).getItem();
            if (!st.isEmpty()) out.add(new BotHardwareBridge.SlotView(i, st, state.player));
        }
        return out.toArray(new BotHardwareBridge.SlotView[0]);
    }

    public BotHardwareBridge.ContainerSlotLayoutView[] getContainerSlotLayout() {
        return getContainerSlotLayout(null);
    }

    public BotHardwareBridge.ContainerSlotLayoutView[] getContainerSlotLayout(String probeItemId) {
        if (state.player == null || state.player.containerMenu == null) {
            return new BotHardwareBridge.ContainerSlotLayoutView[0];
        }
        var menu = state.player.containerMenu;
        java.util.List<ItemStack> probes = resolveContainerMayPlaceProbes(menu, probeItemId);

        var slots = menu.slots;
        BotHardwareBridge.ContainerSlotLayoutView[] out = new BotHardwareBridge.ContainerSlotLayoutView[slots.size()];
        for (int i = 0; i < slots.size(); i++) {
            Slot sl = slots.get(i);
            ItemStack st = sl.getItem();
            boolean isPlayerInv = sl.container instanceof Inventory;
            boolean empty = st == null || st.isEmpty();
            String id = empty ? "minecraft:air" : BridgeTickState.itemId(st);
            int count = empty ? 0 : st.getCount();
            int maxStack = 64;
            boolean mayPickup = false;
            boolean mayPlace = false;
            boolean active = true;
            boolean fake = false;
            try { maxStack = sl.getMaxStackSize(); } catch (Throwable ignored) {}
            try { mayPickup = sl.mayPickup(state.player); } catch (Throwable ignored) {}
            try {
                for (ItemStack sample : probes) {
                    if (sample != null && !sample.isEmpty() && sl.mayPlace(sample.copy())) {
                        mayPlace = true;
                        break;
                    }
                }
            } catch (Throwable ignored) {}
            try { active = sl.isActive(); } catch (Throwable ignored) {}
            try { fake = sl.isFake(); } catch (Throwable ignored) {}
            out[i] = new BotHardwareBridge.ContainerSlotLayoutView(
                    i,
                    isPlayerInv,
                    empty,
                    id,
                    count,
                    maxStack,
                    active,
                    fake,
                    sl.x,
                    sl.y,
                    sl.getContainerSlot(),
                    dev.minefriend.modded.ModdedInspectorService.safeSlotClassName(sl),
                    mayPickup,
                    mayPlace
            );
        }
        return out;
    }

    private java.util.List<ItemStack> resolveContainerMayPlaceProbes(net.minecraft.world.inventory.AbstractContainerMenu menu, String probeItemId) {
        java.util.List<ItemStack> probes = new java.util.ArrayList<>(16);
        if (probeItemId != null && !probeItemId.isBlank()) {
            ResourceLocation rl = ResourceLocation.tryParse(probeItemId.trim());
            if (rl != null) {
                var opt = BuiltInRegistries.ITEM.getOptional(rl);
                if (opt.isPresent() && opt.get() != Items.AIR) {
                    probes.add(new ItemStack(opt.get()));
                }
            }
            return probes;
        }
        ItemStack carried = menu.getCarried();
        if (carried != null && !carried.isEmpty()) {
            probes.add(carried);
            return probes;
        }
        java.util.Set<Item> seen = new java.util.HashSet<>();
        ItemStack mainHand = state.player.getMainHandItem();
        if (mainHand != null && !mainHand.isEmpty() && seen.add(mainHand.getItem())) {
            probes.add(mainHand);
        }
        Inventory inv = state.player.getInventory();
        for (int i = 0; i < inv.getContainerSize() && probes.size() < 36; i++) {
            ItemStack st = inv.getItem(i);
            if (st != null && !st.isEmpty() && seen.add(st.getItem())) {
                probes.add(st);
            }
        }
        if (probes.isEmpty()) {
            // Empty-inventory structural fallback solely to distinguish open storage slots from ResultSlot/output-only slots.
            probes.add(new ItemStack(Items.STONE));
        }
        return probes;
    }

    public boolean canPlaceItemId(int containerSlotIndex, String itemId) {
        if (state.player == null || state.player.containerMenu == null || itemId == null || itemId.isBlank()) {
            return false;
        }
        var slots = state.player.containerMenu.slots;
        if (containerSlotIndex < 0 || containerSlotIndex >= slots.size()) return false;
        ResourceLocation rl = ResourceLocation.tryParse(itemId.trim());
        if (rl == null) return false;
        var opt = BuiltInRegistries.ITEM.getOptional(rl);
        if (opt.isEmpty() || opt.get() == Items.AIR) return false;
        try {
            return slots.get(containerSlotIndex).mayPlace(new ItemStack(opt.get()));
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * Returns compact JSON array of recent real human player actions witnessed by this companion
     * within {@code maxAgeSec} (1..30) and {@code maxDist} (1..24m). Always returns valid JSON ("[]" when empty).
     */
    public String getRecentPlayerActionsJson(int maxAgeSec, double maxDist) {
        if (state.player == null || state.level == null || state.runtime == null) {
            return "[]";
        }
        try {
            var snap = state.runtime.getPlayerActionFeed().snapshotForCompanion(
                    state.player.getUUID(),
                    state.level.dimension().location().toString(),
                    state.player.getX(), state.player.getY(), state.player.getZ(),
                    0L, maxAgeSec, maxDist, 12, null
            );
            if (snap.entries().isEmpty()) return "[]";
            JsonArray arr = new JsonArray();
            for (JsonObject eo : snap.entries()) arr.add(eo);
            return BridgeTickState.COMPACT_GSON.toJson(arr);
        } catch (Throwable ignored) {
            return "[]";
        }
    }

    public boolean canPlaceInContainerSlot(int containerSlotIndex, int playerInvSlot) {
        if (state.player == null || state.player.containerMenu == null) return false;
        var slots = state.player.containerMenu.slots;
        if (containerSlotIndex < 0 || containerSlotIndex >= slots.size()) return false;
        ItemStack st = BridgeTickState.getInvStack(state.player, playerInvSlot);
        if (st == null || st.isEmpty()) return false;
        try {
            return slots.get(containerSlotIndex).mayPlace(st.copy());
        } catch (Throwable ignored) {
            return false;
        }
    }

    public int getContainerSize() {
        if (state.player == null || state.player.containerMenu == null || state.player.containerMenu == state.player.inventoryMenu) {
            return 0;
        }
        int count = 0;
        for (Slot slot : state.player.containerMenu.slots) {
            if (!(slot.container instanceof Inventory)) {
                count++;
            }
        }
        return count;
    }

    public String getContainerType() {
        if (state.player == null) return "minecraft:inventory";
        var menu = state.player.containerMenu;
        if (menu == null || menu == state.player.inventoryMenu || menu instanceof InventoryMenu) {
            return "minecraft:inventory";
        }
        try {
            var mt = menu.getType();
            var key = BuiltInRegistries.MENU.getKey(mt);
            return key != null ? key.toString() : menu.getClass().getSimpleName();
        } catch (Throwable ignored) {
            return menu.getClass().getSimpleName();
        }
    }

    public BotHardwareBridge.SlotView getContainerCarried() {
        if (state.player == null) return null;
        var menu = state.player.containerMenu;
        if (menu == null) return null;
        ItemStack carried = menu.getCarried();
        if (carried == null || carried.isEmpty()) return null;
        return new BotHardwareBridge.SlotView(-1, carried, state.player);
    }

    public int[] getContainerData() {
        if (state.player == null) return new int[0];
        var menu = state.player.containerMenu;
        if (menu == null) return new int[0];
        try {
            List<DataSlot> ds = ((AbstractContainerMenuAccessor) menu).minefriend$getDataSlots();
            if (ds == null || ds.isEmpty()) return new int[0];
            int[] out = new int[ds.size()];
            for (int i = 0; i < ds.size(); i++) {
                out[i] = ds.get(i).get();
            }
            return out;
        } catch (Throwable ignored) {
            return new int[0];
        }
    }

    public BotHardwareBridge.MerchantOfferView[] getMerchantOffers() {
        if (state.player == null || !(state.player.containerMenu instanceof MerchantMenu mm)) {
            return new BotHardwareBridge.MerchantOfferView[0];
        }
        var offers = mm.getOffers();
        if (offers == null || offers.isEmpty()) {
            return new BotHardwareBridge.MerchantOfferView[0];
        }
        BotHardwareBridge.MerchantOfferView[] out = new BotHardwareBridge.MerchantOfferView[offers.size()];
        for (int i = 0; i < offers.size(); i++) {
            MerchantOffer o = offers.get(i);
            ItemStack cA = o.getCostA();
            ItemStack cB = o.getCostB();
            ItemStack res = o.getResult();
            out[i] = new BotHardwareBridge.MerchantOfferView(
                    i,
                    BridgeTickState.itemId(cA), cA.isEmpty() ? 0 : cA.getCount(),
                    cA.isEmpty() ? "" : cA.getHoverName().getString(),
                    cA.isEmpty() ? "{}" : dev.minefriend.modded.ModdedInspectorService.serializeNonEmptyComponentsJson(state.level, cA, 512),
                    BridgeTickState.itemId(cB), cB.isEmpty() ? 0 : cB.getCount(),
                    cB.isEmpty() ? "" : cB.getHoverName().getString(),
                    cB.isEmpty() ? "{}" : dev.minefriend.modded.ModdedInspectorService.serializeNonEmptyComponentsJson(state.level, cB, 512),
                    BridgeTickState.itemId(res), res.isEmpty() ? 0 : res.getCount(),
                    res.isEmpty() ? "" : res.getHoverName().getString(),
                    res.isEmpty() ? "{}" : dev.minefriend.modded.ModdedInspectorService.serializeNonEmptyComponentsJson(state.level, res, 512),
                    o.getUses(), o.getMaxUses(), o.isOutOfStock(), o.getXp()
            );
        }
        return out;
    }

    public float getItemCooldown(String itemIdOrSubstr) {
        if (state.player == null) return 0.0f;
        var cds = state.player.getCooldowns();
        if (itemIdOrSubstr == null || itemIdOrSubstr.isBlank()) {
            ItemStack main = state.player.getMainHandItem();
            return main.isEmpty() ? 0.0f : cds.getCooldownPercent(main.getItem(), 0.0f);
        }
        String needle = itemIdOrSubstr.trim().toLowerCase(Locale.ROOT);
        String mcNeedle = needle.contains(":") ? needle : ("minecraft:" + needle);
        float maxCd = 0.0f;
        ResourceLocation exactRl = ResourceLocation.tryParse(mcNeedle);
        if (exactRl != null && BuiltInRegistries.ITEM.containsKey(exactRl)) {
            Item exactItem = BuiltInRegistries.ITEM.get(exactRl);
            maxCd = Math.max(maxCd, cds.getCooldownPercent(exactItem, 0.0f));
        }
        for (int i = 0; i < 41; i++) {
            ItemStack st = BridgeTickState.getInvStack(state.player, i);
            if (st.isEmpty()) continue;
            String id = BridgeTickState.itemId(st).toLowerCase(Locale.ROOT);
            if (id.equals(needle) || id.equals(mcNeedle) || id.contains(needle)) {
                maxCd = Math.max(maxCd, cds.getCooldownPercent(st.getItem(), 0.0f));
            }
        }
        return maxCd;
    }

    public float getDestroySpeed(int invSlot, int x, int y, int z) {
        ItemStack st = BridgeTickState.getInvStack(state.player, invSlot);
        if (st.isEmpty() || !vision.canSenseBlockAt(x, y, z)) return 1.0f;
        BlockState bs = state.level.getBlockState(new BlockPos(x, y, z));
        return st.getDestroySpeed(bs);
    }

    public boolean canHarvestWith(int invSlot, int x, int y, int z) {
        if (state.level == null || state.player == null || !vision.canSenseBlockAt(x, y, z)) return false;
        BlockPos bp = new BlockPos(x, y, z);
        BlockState bs = state.level.getBlockState(bp);
        if (bs.isAir()) return false;
        ItemStack st = BridgeTickState.getInvStack(state.player, invSlot);
        if (!BridgeTickState.canAttackBlockWithStack(state.player, state.level, bp, bs, st)) return false;
        if (state.player.isCreative() && state.player.getAbilities().instabuild) return true;
        if (bs.getDestroySpeed(state.level, bp) < 0.0f) return false;
        if (!bs.requiresCorrectToolForDrops()) return true;
        return !st.isEmpty() && st.isCorrectToolForDrops(bs);
    }

    public boolean canHarvestBlock(int x, int y, int z) {
        if (state.level == null || state.player == null || !vision.canSenseBlockAt(x, y, z)) return false;
        BlockPos bp = new BlockPos(x, y, z);
        BlockState bs = state.level.getBlockState(bp);
        if (bs.isAir() || state.player.isSpectator()) return false;
        if (state.player.isCreative() && state.player.getAbilities().instabuild) {
            for (int i = 0; i < 36; i++) {
                ItemStack st = state.player.getInventory().getItem(i);
                if (st.isEmpty() || BridgeTickState.canAttackBlockWithStack(state.player, state.level, bp, bs, st)) {
                    return true;
                }
            }
            return false;
        }
        if (bs.getDestroySpeed(state.level, bp) < 0.0f) return false;
        boolean adventure = !state.player.getAbilities().mayBuild;
        if (!adventure && !bs.requiresCorrectToolForDrops()) return true;
        for (int i = 0; i < 36; i++) {
            ItemStack st = state.player.getInventory().getItem(i);
            if (st.isEmpty()) continue;
            if (adventure && !BridgeTickState.canAttackBlockWithStack(state.player, state.level, bp, bs, st)) continue;
            if (st.isDamageableItem() && (st.getMaxDamage() - st.getDamageValue()) <= 1) continue;
            if (!bs.requiresCorrectToolForDrops() || st.isCorrectToolForDrops(bs)) return true;
        }
        return false;
    }

    /**
     * Destroy progress per 20Hz tick (0.0..1.0, NOT raw tool speed multiplier >1) for the given inventory slot.
     */
    public float getEffectiveDestroySpeed(int invSlot, int x, int y, int z) {
        if (state.level == null || state.player == null || !vision.canSenseBlockAt(x, y, z)) return 0.0f;
        BlockPos bp = new BlockPos(x, y, z);
        BlockState bs = state.level.getBlockState(bp);
        if (bs.isAir()) return 1.0f;
        ItemStack st = BridgeTickState.getInvStack(state.player, invSlot);
        boolean canAttack = BridgeTickState.canAttackBlockWithStack(state.player, state.level, bp, bs, st);
        if (state.player.isCreative() && state.player.getAbilities().instabuild) {
            return canAttack ? 1.0f : 0.0f;
        }
        if (!canAttack) {
            return 0.0f;
        }
        float hardness = bs.getDestroySpeed(state.level, bp);
        if (hardness < 0.0f) return 0.0f;
        if (hardness == 0.0f) return 1.0f;
        float toolSpd = st.isEmpty() ? 1.0f : st.getDestroySpeed(bs);
        boolean correct = !bs.requiresCorrectToolForDrops() || (!st.isEmpty() && st.isCorrectToolForDrops(bs));
        return toolSpd / hardness / (correct ? 30.0f : 100.0f);
    }

    public boolean hasAmmoForWeapon(int weaponSlot) {
        ItemStack st = BridgeTickState.getInvStack(state.player, weaponSlot);
        if (st.isEmpty() || !(st.getItem() instanceof ProjectileWeaponItem pwi)) return false;
        Predicate<ItemStack> pred = pwi.getAllSupportedProjectiles();
        for (int i = 0; i < 36; i++) {
            ItemStack cand = state.player.getInventory().getItem(i);
            if (!cand.isEmpty() && pred.test(cand)) return true;
        }
        ItemStack off = state.player.getInventory().offhand.get(0);
        return !off.isEmpty() && pred.test(off);
    }

    public String getRecipesForJson(String itemIdOrSubstr) {
        return getRecipesByFilterJson(itemIdOrSubstr, "produces", "", 48);
    }

    public String getRecipesUsingJson(String itemIdOrSubstr, int maxResults) {
        return getRecipesByFilterJson(itemIdOrSubstr, "uses", "", maxResults);
    }

    public String getRecipesByTypeJson(String recipeTypeFilter, String query, int maxResults) {
        return getRecipesByFilterJson(query, "all", recipeTypeFilter, maxResults);
    }

    public String getRecipesByFilterJson(String query, String mode, String recipeTypeFilter, int maxResults) {
        if (state.level == null) return "[]";
        String effMode = (mode == null || mode.isBlank()) ? "produces" : mode.trim().toLowerCase(Locale.ROOT);
        String needle = query == null ? "" : query.trim().toLowerCase(Locale.ROOT);
        if (!"all".equals(effMode) && needle.isEmpty()) return "[]";
        String typeNeedle = recipeTypeFilter == null ? "" : recipeTypeFilter.trim().toLowerCase(Locale.ROOT);
        if ("all".equals(effMode) && needle.isEmpty() && typeNeedle.isEmpty()) return "[]";
        String mcNeedle = needle.contains(":") ? needle : ("minecraft:" + needle);
        int limit = Math.max(1, Math.min(48, maxResults <= 0 ? 24 : maxResults));

        var rm = state.level.getRecipeManager();
        String cacheKey = BridgeTickState.DATAPACK_EPOCH.get() + ":" + System.identityHashCode(rm)
                + ":" + effMode + ":" + typeNeedle + ":" + limit + ":" + needle;
        String cached = BridgeTickState.RECIPE_QUERY_CACHE.get(cacheKey);
        if (cached != null) return cached;

        List<JsonObject> exactPrimary = new ArrayList<>();
        List<JsonObject> exactSecondary = new ArrayList<>();
        List<JsonObject> substrPrimary = new ArrayList<>();
        List<JsonObject> substrSecondary = new ArrayList<>();
        boolean cacheable = true;
        int scannedRecipes = 0;

        for (RecipeHolder<?> holder : rm.getRecipes()) {
            if ((++scannedRecipes & 127) == 0 && JsSandboxRuntime.isCurrentDeadlineExceeded()) {
                if (state.readOnlyView) {
                    JsSandboxRuntime.throwIfDeadlineExceeded();
                }
                cacheable = false;
                break;
            }
            Recipe<?> recipe = holder.value();
            var rtKey = BuiltInRegistries.RECIPE_TYPE.getKey(recipe.getType());
            String recipeTypeStr = rtKey != null ? rtKey.toString() : recipe.getClass().getSimpleName();
            if (!typeNeedle.isEmpty() && !recipeTypeStr.toLowerCase(Locale.ROOT).contains(typeNeedle)) {
                continue;
            }
            var serKey = BuiltInRegistries.RECIPE_SERIALIZER.getKey(recipe.getSerializer());
            boolean isVanillaSerializer = serKey != null && "minecraft".equals(serKey.getNamespace());

            String kind;
            boolean needsTable = false;
            if (recipe instanceof CraftingRecipe cr) {
                kind = "crafting";
                needsTable = !cr.canCraftInDimensions(2, 2);
            } else if (recipe instanceof SmeltingRecipe) {
                kind = "smelting";
            } else if (recipe instanceof BlastingRecipe) {
                kind = "blasting";
            } else if (recipe instanceof SmokingRecipe) {
                kind = "smoking";
            } else if (recipe instanceof CampfireCookingRecipe) {
                kind = "campfire";
            } else if (recipe instanceof AbstractCookingRecipe) {
                kind = "cooking";
            } else if (recipe instanceof StonecutterRecipe) {
                kind = "stonecutting";
            } else if (recipe instanceof SmithingRecipe) {
                kind = "smithing";
            } else {
                kind = recipeTypeStr;
            }

            ItemStack out = ItemStack.EMPTY;
            try {
                out = recipe.getResultItem(state.level.registryAccess());
            } catch (Exception ignored) {
            }
            String outId = out.isEmpty() ? "" : BridgeTickState.itemId(out).toLowerCase(Locale.ROOT);
            String outputComponents = out.isEmpty()
                    ? "{}"
                    : ModdedInspectorService.serializeNonEmptyComponentsJson(state.level, out, 512);
            boolean hasOutputComponents = !"{}".equals(outputComponents);

            LinkedHashMap<String, Integer> groupCounts = new LinkedHashMap<>();
            LinkedHashMap<String, List<String>> groupChoices = new LinkedHashMap<>();
            LinkedHashMap<String, List<String>> groupComponents = new LinkedHashMap<>();
            LinkedHashSet<String> allIngredientIds = new LinkedHashSet<>();
            LinkedHashSet<String> allIngredientComponents = new LinkedHashSet<>();
            boolean anyIngHasComponents = false;
            try {
                for (Ingredient ing : recipe.getIngredients()) {
                    if (ing.isEmpty()) continue;
                    ItemStack[] items = ing.getItems();
                    if (items.length == 0) continue;
                    LinkedHashSet<String> choices = new LinkedHashSet<>();
                    LinkedHashSet<String> compEntries = new LinkedHashSet<>();
                    StringBuilder sigBuilder = new StringBuilder();
                    for (ItemStack it : items) {
                        if (it.isEmpty()) continue;
                        String itId = BridgeTickState.itemId(it);
                        allIngredientIds.add(itId.toLowerCase(Locale.ROOT));
                        String itComp = ModdedInspectorService.serializeNonEmptyComponentsJson(state.level, it, 256);
                        boolean itemHasComp = !"{}".equals(itComp);
                        if (itemHasComp) {
                            anyIngHasComponents = true;
                            String compEntry = itId + "=" + itComp;
                            allIngredientComponents.add(compEntry.toLowerCase(Locale.ROOT));
                            if (compEntries.size() < 16) {
                                compEntries.add(compEntry);
                            }
                        }
                        if (choices.size() < 16 && choices.add(itId)) {
                            if (sigBuilder.length() > 0) sigBuilder.append('|');
                            sigBuilder.append(itId);
                            if (itemHasComp) {
                                sigBuilder.append('@').append(itComp);
                            }
                        }
                    }
                    if (choices.isEmpty()) continue;
                    List<String> choiceList = new ArrayList<>(choices);
                    String sig = sigBuilder.toString();
                    groupCounts.merge(sig, 1, Integer::sum);
                    groupChoices.putIfAbsent(sig, choiceList);
                    if (!compEntries.isEmpty()) {
                        groupComponents.putIfAbsent(sig, new ArrayList<>(compEntries));
                    }
                }
            } catch (Exception ignored) {
            }

            boolean isVanillaType = recipeTypeStr.startsWith("minecraft:");
            boolean needsCodecMetadata = groupCounts.isEmpty() || !isVanillaType || !isVanillaSerializer || hasOutputComponents || anyIngHasComponents;
            if (groupCounts.isEmpty() && !needsCodecMetadata && outId.isEmpty()) continue;

            boolean isExact = false;
            boolean isMatch = false;
            if ("produces".equals(effMode)) {
                if (!outId.isEmpty()) {
                    isExact = outId.equals(needle) || outId.equals(mcNeedle);
                    isMatch = isExact || outId.contains(needle)
                            || (hasOutputComponents && outputComponents.toLowerCase(Locale.ROOT).contains(needle));
                }
            } else if ("uses".equals(effMode)) {
                for (String ch : allIngredientIds) {
                    if (ch.equals(needle) || ch.equals(mcNeedle)) {
                        isExact = true;
                        isMatch = true;
                        break;
                    }
                    if (ch.contains(needle)) {
                        isMatch = true;
                    }
                }
                if (!isExact && !allIngredientComponents.isEmpty()) {
                    for (String cc : allIngredientComponents) {
                        if (cc.contains(needle)) {
                            isMatch = true;
                            break;
                        }
                    }
                }
            } else {
                if (needle.isEmpty()) {
                    isMatch = true;
                } else {
                    String recId = holder.id().toString().toLowerCase(Locale.ROOT);
                    isExact = outId.equals(needle) || outId.equals(mcNeedle) || recId.equals(needle) || recId.equals(mcNeedle);
                    isMatch = isExact || outId.contains(needle) || recId.contains(needle)
                            || (hasOutputComponents && outputComponents.toLowerCase(Locale.ROOT).contains(needle));
                    if (!isMatch) {
                        for (String ch : allIngredientIds) {
                            if (ch.contains(needle)) {
                                isMatch = true;
                                break;
                            }
                        }
                    }
                    if (!isMatch && !allIngredientComponents.isEmpty()) {
                        for (String cc : allIngredientComponents) {
                            if (cc.contains(needle)) {
                                isMatch = true;
                                break;
                            }
                        }
                    }
                }
            }

            boolean allowCodecFallback = "uses".equals(effMode) || "all".equals(effMode)
                    || ("produces".equals(effMode) && outId.isEmpty());
            String rawCodecJson = "";
            if (!isMatch && allowCodecFallback && !needle.isEmpty()
                    && (needsCodecMetadata || allIngredientIds.isEmpty())) {
                rawCodecJson = ModdedInspectorService.tryEncodeRecipeCodec(state.level, recipe, 0);
                if (!rawCodecJson.isEmpty() && rawCodecJson.toLowerCase(Locale.ROOT).contains(needle)) {
                    isMatch = true;
                }
            } else if (!isMatch && "produces".equals(effMode) && outId.isEmpty() && needle.isEmpty()) {
                rawCodecJson = ModdedInspectorService.tryEncodeRecipeCodec(state.level, recipe, 0);
                isMatch = !rawCodecJson.isEmpty();
            }
            if (!isMatch) continue;

            if (rawCodecJson.isEmpty() && needsCodecMetadata) {
                rawCodecJson = ModdedInspectorService.tryEncodeRecipeCodec(state.level, recipe, 0);
            }
            if (groupCounts.isEmpty() && rawCodecJson.isEmpty() && outId.isEmpty()) continue;

            JsonObject obj = new JsonObject();
            obj.addProperty("recipeId", holder.id().toString());
            obj.addProperty("recipeType", recipeTypeStr);
            obj.addProperty("kind", kind);
            obj.addProperty("result", outId);
            obj.addProperty("resultCount", out.isEmpty() ? 0 : out.getCount());
            if (hasOutputComponents) {
                obj.addProperty("outputComponents", outputComponents);
            }
            obj.addProperty("needsTable", needsTable);
            JsonArray ingsArr = new JsonArray();
            for (Map.Entry<String, Integer> e : groupCounts.entrySet()) {
                JsonObject ingObj = new JsonObject();
                ingObj.addProperty("count", e.getValue());
                JsonArray chArr = new JsonArray();
                for (String ch : groupChoices.get(e.getKey())) {
                    chArr.add(ch);
                }
                ingObj.add("choices", chArr);
                List<String> comps = groupComponents.get(e.getKey());
                if (comps != null && !comps.isEmpty()) {
                    JsonArray compArr = new JsonArray();
                    for (String c : comps) compArr.add(c);
                    ingObj.add("components", compArr);
                }
                ingsArr.add(ingObj);
            }
            obj.add("ingredients", ingsArr);
            if (!rawCodecJson.isEmpty()) {
                String trunc = rawCodecJson.length() > 800 ? rawCodecJson.substring(0, 800) + "...(truncated)" : rawCodecJson;
                obj.addProperty("rawRecipeJson", trunc);
            }

            boolean isPrimaryKind = "crafting".equals(kind) || "smelting".equals(kind);
            if (isExact) {
                if (isPrimaryKind) exactPrimary.add(obj);
                else exactSecondary.add(obj);
            } else {
                if (isPrimaryKind) substrPrimary.add(obj);
                else substrSecondary.add(obj);
            }
        }

        JsonArray resultArr = new JsonArray();
        for (List<JsonObject> bucket : List.of(exactPrimary, exactSecondary, substrPrimary, substrSecondary)) {
            for (JsonObject o : bucket) {
                if (resultArr.size() >= limit) break;
                resultArr.add(o);
            }
            if (resultArr.size() >= limit) break;
        }

        String json = BridgeTickState.COMPACT_GSON.toJson(resultArr);
        if (cacheable) {
            if (BridgeTickState.RECIPE_QUERY_CACHE.size() > 256) {
                BridgeTickState.RECIPE_QUERY_CACHE.clear();
            }
            BridgeTickState.RECIPE_QUERY_CACHE.put(cacheKey, json);
        }
        return json;
    }

    public BotHardwareBridge.PlayerView[] getNearbyPlayers() {
        return getNearbyPlayers(32.0);
    }

    public BotHardwareBridge.PlayerView[] getNearbyPlayers(double maxDist) {
        if (state.level == null || state.player == null) {
            return new BotHardwareBridge.PlayerView[0];
        }
        double rawDist = (Double.isFinite(maxDist) && maxDist > 0.0) ? maxDist : 32.0;
        double dist = Math.max(1.0, Math.min(dev.minefriend.world.PerceptionPolicy.NEARBY_PLAYER_MAX_DIST, rawDist));
        double distSq = dist * dist;

        List<net.minecraft.world.entity.player.Player> candidates = new ArrayList<>();
        for (net.minecraft.world.entity.player.Player p : state.level.players()) {
            if (p == state.player || !p.isAlive() || p.isInvisibleTo(state.player)) continue;
            if (!dev.minefriend.world.PerceptionPolicy.isRealHumanPlayerInLevel(p)) continue;
            if (state.player.distanceToSqr(p) <= distSq) {
                candidates.add(p);
            }
        }
        candidates.sort(java.util.Comparator.comparingDouble(state.player::distanceToSqr));

        List<BotHardwareBridge.PlayerView> out = new ArrayList<>(Math.min(8, candidates.size()));
        int checked = 0;
        for (net.minecraft.world.entity.player.Player p : candidates) {
            if (out.size() >= 8 || ++checked > 16) break;
            if (!dev.minefriend.world.PerceptionPolicy.hasVisualEntityLos(state.level, state.player, p)) {
                continue;
            }
            out.add(new BotHardwareBridge.PlayerView(
                    p.getGameProfile().getName(),
                    p.getX(),
                    p.getY(),
                    p.getZ(),
                    state.player.distanceTo(p),
                    p.getHealth(),
                    BridgeTickState.itemId(p.getMainHandItem()),
                    p.isCrouching(),
                    dev.minefriend.world.WorldSnapshotService.isFriendHoverOrCreativeFlying(state.level, p),
                    p.isSleeping(),
                    true
            ));
        }
        return out.toArray(new BotHardwareBridge.PlayerView[0]);
    }

    private transient String cachedSceneKey = "";
    private transient long cachedSceneAtMs = 0L;
    private transient String cachedSceneJson = "{}";

    public String getSceneJson() {
        if (state.level == null || state.player == null) {
            return "{}";
        }
        if (JsSandboxRuntime.isCurrentDeadlineExceeded()) {
            return cachedSceneJson != null ? cachedSceneJson : "{}";
        }
        long now = System.currentTimeMillis();
        String key = state.currentDimension() + "|"
                + (((int) Math.floor(state.player.getX())) >> 1) + ","
                + (((int) Math.floor(state.player.getY())) >> 1) + ","
                + (((int) Math.floor(state.player.getZ())) >> 1);
        if (key.equals(cachedSceneKey) && (now - cachedSceneAtMs) < 1_000L && cachedSceneJson != null) {
            return cachedSceneJson;
        }
        var res = dev.minefriend.world.SceneSensorService.buildScene(
                state.level, state.player, state.worldMap(), state.agentState());
        String encoded = BridgeTickState.COMPACT_GSON.toJson(res.scene());
        this.cachedSceneKey = key;
        this.cachedSceneAtMs = now;
        this.cachedSceneJson = encoded;
        return encoded;
    }
}
