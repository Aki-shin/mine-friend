package dev.minefriend.brain;

import com.google.gson.JsonElement;
import com.google.gson.JsonParser;
import com.mojang.serialization.JsonOps;
import dev.minefriend.client.ClientBridge;
import dev.minefriend.modded.ModdedInspectorService;
import dev.minefriend.server.CompanionInstance;
import dev.minefriend.server.CompanionServerPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.NonNullList;
import net.minecraft.core.component.DataComponentPatch;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.AnvilMenu;
import net.minecraft.world.inventory.MerchantMenu;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.GameMasterBlockItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.crafting.CraftingInput;
import net.minecraft.world.item.crafting.CraftingRecipe;
import net.minecraft.world.item.crafting.Ingredient;
import net.minecraft.world.item.crafting.Recipe;
import net.minecraft.world.item.crafting.RecipeHolder;
import net.minecraft.world.item.crafting.ShapedRecipe;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.VoxelShape;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Low-level hardware actuator API exposed to JS as {@code ctx.raw} / {@code bridge.raw}.
 * Contains zero behavioral opinions; only executes physical inputs and UI/crafting primitives.
 */
public final class BotActuatorApi {
    private static final String WORKBENCH_NEEDLE =
            "crafting_table,#c:player_workstations/crafting_tables,#c:workbenches,#c:crafting_tables,#forge:workbench";

    private record CraftPlan(CraftingInput input, Map<Integer, Integer> consumePlan) {}

    private final BridgeTickState state;
    private final BotVisionScanner vision;

    BotActuatorApi(BridgeTickState state, BotVisionScanner vision) {
        this.state = state;
        this.vision = vision;
    }

    public void setControls(float forward, float left, boolean jump, boolean sneak, boolean sprint) {
        state.controlsSetThisTick = true;
        state.controlsOwnedByBrain = true;
        if (state.serverMode && state.player instanceof CompanionServerPlayer sp) {
            sp.setMovementControls(forward, left, jump, sneak, sprint);
        } else if (!state.serverMode && state.clientBridge() != null) {
            state.clientBridge().setVirtualControls(forward, left, jump, sneak, sprint);
        }
    }

    public void clearControls() {
        state.controlsSetThisTick = false;
        state.controlsOwnedByBrain = false;
        if (state.serverMode && state.player instanceof CompanionServerPlayer sp) {
            sp.clearMovementControls();
        } else if (!state.serverMode && state.clientBridge() != null) {
            state.clientBridge().clearVirtualMovement();
        }
    }

    public void setRotation(float yaw, float pitch, float maxDegPerTick) {
        if (state.serverMode && state.player instanceof CompanionServerPlayer sp) {
            sp.setLookTargetAngles(yaw, pitch, maxDegPerTick);
        } else if (!state.serverMode && state.clientBridge() != null) {
            state.clientBridge().setVirtualRotation(yaw, pitch, maxDegPerTick);
        }
    }

    public void lookAt(double x, double y, double z, float maxDegPerTick) {
        Vec3 target = new Vec3(x, y, z);
        if (state.serverMode && state.player instanceof CompanionServerPlayer sp) {
            sp.lookAtPoint(target, maxDegPerTick);
        } else if (!state.serverMode && state.clientBridge() != null) {
            state.clientBridge().lookAtVirtual(state.player, x, y, z, maxDegPerTick);
        }
    }

    public void swing(String hand) {
        InteractionHand ih = "off".equalsIgnoreCase(hand) ? InteractionHand.OFF_HAND : InteractionHand.MAIN_HAND;
        if (state.serverMode && state.player instanceof CompanionServerPlayer sp) {
            sp.swingBroadcast(ih);
        } else if (!state.serverMode && state.player != null) {
            state.player.swing(ih);
        }
    }

    public void startUse(String hand) {
        state.usedItemThisTick = true;
        InteractionHand ih = "off".equalsIgnoreCase(hand) ? InteractionHand.OFF_HAND : InteractionHand.MAIN_HAND;
        if (state.serverMode && state.player instanceof CompanionServerPlayer sp) {
            state.holdingUse = true;
            if (sp.isUsingItem() && sp.getUsedItemHand() != ih) {
                sp.releaseUsingItem();
            }
            if (!sp.isUsingItem()) {
                sp.gameMode.useItem(sp, sp.serverLevel(), sp.getItemInHand(ih), ih);
            }
        } else if (!state.serverMode && state.clientBridge() != null) {
            boolean wasHolding = state.holdingUse;
            state.holdingUse = true;
            state.clientBridge().startUse(state.player, ih, wasHolding);
        }
    }

    public void releaseUse() {
        state.usedItemThisTick = false;
        state.releaseUseInternal();
    }

    public boolean attackEntity(int entityId) {
        if (state.level == null || state.player == null) return false;
        Entity target = state.level.getEntity(entityId);
        if (target == null || target == state.player || !target.isAlive() || state.player.distanceTo(target) > 3.8) {
            return false;
        }
        if (!vision.hasEntityLos(target)) {
            return false;
        }
        if (state.serverMode && state.player instanceof CompanionServerPlayer sp) {
            sp.attack(target);
            sp.swingBroadcast(InteractionHand.MAIN_HAND);
            sp.resetAttackStrengthTicker();
            return true;
        }
        ClientBridge cb = state.clientBridge();
        return !state.serverMode && cb != null && cb.attackEntity(state.player, target);
    }

    public boolean interactEntity(int entityId, String hand) {
        return interactEntity(entityId, hand, false);
    }

    public boolean interactEntity(int entityId, String hand, boolean sneak) {
        if (state.level == null || state.player == null) return false;
        Entity target = state.level.getEntity(entityId);
        if (target == null || target == state.player || !target.isAlive() || state.player.distanceTo(target) > 5.0) {
            return false;
        }
        state.lastInteractedBlockPos = null;
        InteractionHand ih = "off".equalsIgnoreCase(hand) ? InteractionHand.OFF_HAND : InteractionHand.MAIN_HAND;
        if (state.serverMode && state.player instanceof CompanionServerPlayer sp) {
            boolean prevShift = sp.isShiftKeyDown();
            try {
                sp.setShiftKeyDown(sneak);
                Vec3 localHit = target.getBoundingBox().getCenter().subtract(target.position());
                var res = target.interactAt(sp, localHit, ih);
                if (!res.consumesAction()) {
                    res = sp.interactOn(target, ih);
                }
                sp.swingBroadcast(ih);
                return res.consumesAction();
            } finally {
                sp.setShiftKeyDown(prevShift);
            }
        }
        ClientBridge cb = state.clientBridge();
        return !state.serverMode && cb != null && cb.interactEntity(state.player, target, ih, sneak);
    }

    public boolean mineBlockFace(int x, int y, int z, String face) {
        if (state.readOnlyView) return false;
        Level level = state.level;
        Player player = state.player;
        BlockPos bp = new BlockPos(x, y, z);
        if (level == null || player == null || !level.isLoaded(bp)) {
            return false;
        }
        double maxReach = (player instanceof ServerPlayer spReach) ? (spReach.blockInteractionRange() + 0.5) : 5.0;
        if (bp.distToCenterSqr(player.getEyePosition()) > maxReach * maxReach) {
            return false;
        }
        BlockState st = level.getBlockState(bp);
        if (st.isAir()) {
            if (state.miningBlockPos != null && state.serverMode && player instanceof CompanionServerPlayer spClear) {
                spClear.serverLevel().destroyBlockProgress(spClear.getId(), state.miningBlockPos, -1);
            }
            state.miningBlockPos = null;
            state.serverMiningProgress = 0.0f;
            return true;
        }
        Direction dir = BridgeTickState.parseDirection(face);
        Direction matchedDir = findUnobstructedMineFace(level, player, bp, st, dir);
        if (matchedDir == null) {
            return false;
        }
        dir = matchedDir;
        String targetBlockId = BridgeTickState.blockId(st.getBlock());
        state.minedBlockThisTick = true;

        if (state.serverMode && player instanceof CompanionServerPlayer sp) {
            if (sp.blockActionRestricted(sp.serverLevel(), bp, sp.gameMode.getGameModeForPlayer())) {
                return false;
            }
            if (sp.isCreative() && sp.getAbilities().instabuild) {
                if (state.creativeBreaksThisTick >= 1) {
                    return false;
                }
                if (!sp.getMainHandItem().getItem().canAttackBlock(st, sp.serverLevel(), bp, sp)) {
                    return false;
                }
                if (state.miningBlockPos != null) {
                    sp.serverLevel().destroyBlockProgress(sp.getId(), state.miningBlockPos, -1);
                }
                state.creativeBreaksThisTick++;
                sp.swingBroadcast(InteractionHand.MAIN_HAND);
                boolean broken = sp.gameMode.destroyBlock(bp);
                if (broken) {
                    state.recordBlockBroken(targetBlockId);
                }
                state.miningBlockPos = null;
                state.serverMiningProgress = 0.0f;
                return broken;
            }
            if (!bp.equals(state.miningBlockPos)) {
                if (state.miningBlockPos != null) {
                    sp.serverLevel().destroyBlockProgress(sp.getId(), state.miningBlockPos, -1);
                }
                state.miningBlockPos = bp;
                state.serverMiningProgress = 0.0f;
            }
            float delta = st.getDestroyProgress(sp, sp.serverLevel(), bp);
            if (delta <= 0.0f) {
                return false;
            }
            state.serverMiningProgress += delta;
            sp.swingBroadcast(InteractionHand.MAIN_HAND);
            sp.serverLevel().destroyBlockProgress(sp.getId(), bp, Math.min(9, (int) (state.serverMiningProgress * 10.0f)));
            if (state.serverMiningProgress >= 1.0f) {
                sp.serverLevel().destroyBlockProgress(sp.getId(), bp, -1);
                boolean broken = sp.gameMode.destroyBlock(bp);
                if (broken) {
                    state.recordBlockBroken(targetBlockId);
                }
                state.miningBlockPos = null;
                state.serverMiningProgress = 0.0f;
                return broken;
            }
            return false;
        }

        ClientBridge cb = state.clientBridge();
        if (cb == null) return false;
        if (player.isCreative() && state.creativeBreaksThisTick >= 1) {
            return false;
        }
        if (player.isCreative() && !player.getMainHandItem().getItem().canAttackBlock(st, level, bp, player)) {
            return false;
        }
        boolean newTarget = !bp.equals(state.miningBlockPos);
        state.miningBlockPos = bp;
        boolean gone = cb.mineBlockFace(player, level, bp, dir, newTarget);
        if (gone) {
            if (player.isCreative()) {
                state.creativeBreaksThisTick++;
            }
            state.recordBlockBroken(targetBlockId);
        }
        return gone;
    }

    private static Direction findUnobstructedMineFace(
            Level level,
            Player player,
            BlockPos bp,
            BlockState st,
            Direction requestedDir
    ) {
        Vec3 eye = player.getEyePosition();
        VoxelShape colShape = st.getCollisionShape(level, bp);
        boolean hasCollider = !colShape.isEmpty();
        VoxelShape refShape = hasCollider ? colShape : st.getShape(level, bp);
        AABB localBb = refShape.isEmpty() ? new AABB(0.25, 0.25, 0.25, 0.75, 0.75, 0.75) : clampUnitBox(refShape.bounds());
        AABB worldBb = localBb.move(bp);
        Vec3 center = worldBb.getCenter();
        Vec3 toEye = eye.subtract(center);

        List<Vec3> candPoints = new ArrayList<>(7);
        List<Direction> candDirs = new ArrayList<>(7);
        candPoints.add(center);
        candDirs.add(requestedDir);
        candPoints.add(insetFacePoint(worldBb, requestedDir));
        candDirs.add(requestedDir);
        for (Direction d : Direction.values()) {
            if (d == requestedDir) continue;
            double dot = toEye.x * d.getStepX() + toEye.y * d.getStepY() + toEye.z * d.getStepZ();
            if (dot > -0.05) {
                candPoints.add(insetFacePoint(worldBb, d));
                candDirs.add(d);
            }
        }

        for (int i = 0; i < candPoints.size(); i++) {
            BlockHitResult hit = level.clip(new ClipContext(
                    eye, candPoints.get(i), ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, player));
            if (hasCollider) {
                if (hit.getType() == HitResult.Type.BLOCK && hit.getBlockPos().equals(bp)) {
                    return candDirs.get(i);
                }
            } else {
                if (hit.getType() == HitResult.Type.MISS
                        || (hit.getType() == HitResult.Type.BLOCK && hit.getBlockPos().equals(bp))) {
                    return candDirs.get(i);
                }
            }
        }
        if (hasCollider) {
            List<AABB> boxes = colShape.toAabbs();
            if (boxes.size() > 1) {
                int limit = Math.min(12, boxes.size());
                for (int i = 0; i < limit; i++) {
                    Vec3 subCenter = clampUnitBox(boxes.get(i)).move(bp).getCenter();
                    BlockHitResult hit = level.clip(new ClipContext(
                            eye, subCenter, ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, player));
                    if (hit.getType() == HitResult.Type.BLOCK && hit.getBlockPos().equals(bp)) {
                        return requestedDir;
                    }
                }
            }
        }
        return null;
    }

    private static AABB clampUnitBox(AABB b) {
        double minX = Math.max(0.0, Math.min(1.0, b.minX));
        double minY = Math.max(0.0, Math.min(1.0, b.minY));
        double minZ = Math.max(0.0, Math.min(1.0, b.minZ));
        double maxX = Math.max(minX, Math.min(1.0, b.maxX));
        double maxY = Math.max(minY, Math.min(1.0, b.maxY));
        double maxZ = Math.max(minZ, Math.min(1.0, b.maxZ));
        return new AABB(minX, minY, minZ, maxX, maxY, maxZ);
    }

    private static Vec3 insetFacePoint(AABB bb, Direction dir) {
        double eps = Math.min(0.02, Math.min(bb.getXsize(), Math.min(bb.getYsize(), bb.getZsize())) * 0.25);
        double cx = (bb.minX + bb.maxX) * 0.5;
        double cy = (bb.minY + bb.maxY) * 0.5;
        double cz = (bb.minZ + bb.maxZ) * 0.5;
        return switch (dir) {
            case DOWN -> new Vec3(cx, bb.minY + eps, cz);
            case UP -> new Vec3(cx, bb.maxY - eps, cz);
            case NORTH -> new Vec3(cx, cy, bb.minZ + eps);
            case SOUTH -> new Vec3(cx, cy, bb.maxZ - eps);
            case WEST -> new Vec3(bb.minX + eps, cy, cz);
            case EAST -> new Vec3(bb.maxX - eps, cy, cz);
        };
    }

    public void abortMine() {
        state.minedBlockThisTick = false;
        if (state.miningBlockPos != null) {
            if (state.serverMode && state.player instanceof CompanionServerPlayer sp) {
                sp.serverLevel().destroyBlockProgress(sp.getId(), state.miningBlockPos, -1);
            } else if (!state.serverMode && state.clientBridge() != null) {
                state.clientBridge().stopDestroyBlock();
            }
            state.miningBlockPos = null;
            state.serverMiningProgress = 0.0f;
        }
    }

    public boolean interactBlockFace(
            int x, int y, int z, String face,
            double hitX, double hitY, double hitZ,
            String hand, boolean insideBlock
    ) {
        Level level = state.level;
        Player player = state.player;
        BlockPos bp = new BlockPos(x, y, z);
        if (level == null || player == null || !level.isLoaded(bp)) return false;
        double maxReach = (player instanceof ServerPlayer spReach) ? (spReach.blockInteractionRange() + 0.5) : 5.0;
        if (bp.distToCenterSqr(player.getEyePosition()) > maxReach * maxReach) return false;
        Direction dir = BridgeTickState.parseDirection(face);
        InteractionHand ih = "off".equalsIgnoreCase(hand) ? InteractionHand.OFF_HAND : InteractionHand.MAIN_HAND;
        BlockHitResult hit = new BlockHitResult(new Vec3(hitX, hitY, hitZ), dir, bp, insideBlock);

        ItemStack held = player.getItemInHand(ih);
        boolean holdingBlock = !held.isEmpty() && held.getItem() instanceof BlockItem;
        int countBefore = held.getCount();
        BlockPos adjPos = bp.relative(dir);
        BlockState beforeAdj = (holdingBlock && level.isLoaded(adjPos)) ? level.getBlockState(adjPos) : null;
        BlockState beforeTarget = (holdingBlock && level.isLoaded(bp)) ? level.getBlockState(bp) : null;

        boolean consumed;
        if (state.serverMode && player instanceof CompanionServerPlayer sp) {
            var res = sp.gameMode.useItemOn(sp, sp.serverLevel(), sp.getItemInHand(ih), ih, hit);
            sp.swingBroadcast(ih);
            consumed = res.consumesAction();
        } else {
            ClientBridge cb = state.clientBridge();
            if (cb == null) return false;
            consumed = cb.interactBlockFace(player, ih, hit);
        }
        if (consumed && !player.isShiftKeyDown()) {
            state.lastInteractedBlockPos = bp.immutable();
            state.lastInteractedBlockKind = BridgeTickState.blockId(level.getBlockState(bp).getBlock());
            state.lastInteractedBlockMs = System.currentTimeMillis();
        }

        ItemStack heldAfter = player.getItemInHand(ih);
        boolean stackConsumed = player.isCreative() || heldAfter.isEmpty() || heldAfter.getCount() < countBefore;
        if (consumed && holdingBlock && stackConsumed) {
            BlockState afterAdj = (beforeAdj != null && level.isLoaded(adjPos)) ? level.getBlockState(adjPos) : null;
            if (afterAdj != null && !afterAdj.isAir() && afterAdj.getBlock() != beforeAdj.getBlock()) {
                state.recordBlockPlaced(afterAdj, BridgeTickState.blockId(afterAdj.getBlock()), adjPos);
            } else if (beforeTarget != null && level.isLoaded(bp)) {
                BlockState afterTarget = level.getBlockState(bp);
                if (!afterTarget.isAir() && afterTarget.getBlock() != beforeTarget.getBlock()) {
                    state.recordBlockPlaced(afterTarget, BridgeTickState.blockId(afterTarget.getBlock()), bp);
                }
            }
        }
        return consumed;
    }

    public boolean placeBlockFace(
            int x, int y, int z, String face,
            double hitX, double hitY, double hitZ,
            String hand, boolean insideBlock
    ) {
        boolean prevShift = state.player.isShiftKeyDown();
        state.player.setShiftKeyDown(true);
        try {
            return interactBlockFace(x, y, z, face, hitX, hitY, hitZ, hand, insideBlock);
        } finally {
            state.player.setShiftKeyDown(prevShift);
        }
    }

    public boolean dropSelected(boolean fullStack) {
        if (state.player instanceof ServerPlayer sp) {
            return sp.drop(fullStack);
        }
        ClientBridge cb = state.clientBridge();
        return cb != null && cb.dropSelected(state.player, fullStack);
    }

    public boolean selectHotbar(int slot) {
        if (slot < 0 || slot > 8) return false;
        state.player.getInventory().selected = slot;
        return true;
    }

    public boolean swapSlots(int fromInventorySlot, int toHotbarOrOffhand) {
        if (fromInventorySlot < 0 || fromInventorySlot >= 41) return false;
        if ((toHotbarOrOffhand < 0 || toHotbarOrOffhand > 8) && toHotbarOrOffhand != 40) return false;
        if (fromInventorySlot == toHotbarOrOffhand) return true;

        if (state.serverMode) {
            ItemStack a = BridgeTickState.getInvStack(state.player, fromInventorySlot);
            ItemStack b = BridgeTickState.getInvStack(state.player, toHotbarOrOffhand);
            BridgeTickState.setInvStack(state.player, toHotbarOrOffhand, a);
            BridgeTickState.setInvStack(state.player, fromInventorySlot, b);
            state.player.getInventory().setChanged();
            if (state.player.containerMenu != null && state.player.containerMenu != state.player.inventoryMenu) {
                state.player.containerMenu.broadcastChanges();
            } else {
                state.player.inventoryMenu.broadcastChanges();
            }
            return true;
        }
        ClientBridge cb = state.clientBridge();
        return cb != null && cb.swapInventorySlot(state.player, fromInventorySlot, toHotbarOrOffhand);
    }

    public boolean clickContainerSlot(int slotIndex, int mouseButton, String clickMode) {
        if (state.player == null || state.player.containerMenu == null) return false;
        if (slotIndex < 0 || slotIndex >= state.player.containerMenu.slots.size()) return false;
        ModdedInspectorService.performContainerClick(state.player, state.serverMode, slotIndex, mouseButton, clickMode);
        return true;
    }

    public void closeContainer() {
        state.lastInteractedBlockPos = null;
        if (state.serverMode && state.player instanceof CompanionServerPlayer sp) {
            sp.closeContainer();
        } else if (!state.serverMode && state.clientBridge() != null) {
            state.clientBridge().closeContainer(state.player);
        }
    }

    public int craftSimple(String outputOrRecipeSubstr, int times) {
        if (state.level == null || state.player == null || outputOrRecipeSubstr == null || outputOrRecipeSubstr.isBlank()) {
            return 0;
        }
        String needle = outputOrRecipeSubstr.toLowerCase(Locale.ROOT).trim();
        String mcNeedle = needle.contains(":") ? needle : ("minecraft:" + needle);
        int repeat = Math.max(1, Math.min(64, times));
        boolean hasTableOpenOrNear = BridgeTickState.isCrafting3x3Menu(state.player.containerMenu)
                || hasNearbyBlock(WORKBENCH_NEEDLE, 4.8);

        List<RecipeHolder<?>> tier0ExactRec = new ArrayList<>();
        List<RecipeHolder<?>> tier1ExactOut = new ArrayList<>();
        List<RecipeHolder<?>> tier2Substr = new ArrayList<>();

        for (RecipeHolder<?> holder : state.level.getRecipeManager().getRecipes()) {
            Recipe<?> recipe = holder.value();
            if (!(recipe instanceof CraftingRecipe cr)) continue;
            boolean fits2x2 = cr.canCraftInDimensions(2, 2);
            if (!fits2x2 && !hasTableOpenOrNear) continue;

            ItemStack out = cr.getResultItem(state.level.registryAccess());
            if (out.isEmpty()) continue;

            String recId = holder.id().toString().toLowerCase(Locale.ROOT);
            String outId = BridgeTickState.itemId(out).toLowerCase(Locale.ROOT);
            if (recId.equals(needle) || recId.equals(mcNeedle)) {
                tier0ExactRec.add(holder);
            } else if (outId.equals(needle) || outId.equals(mcNeedle)) {
                tier1ExactOut.add(holder);
            } else if (recId.contains(needle) || outId.contains(needle)) {
                tier2Substr.add(holder);
            }
        }

        List<RecipeHolder<?>> candidates = new ArrayList<>(tier0ExactRec.size() + tier1ExactOut.size() + tier2Substr.size());
        candidates.addAll(tier0ExactRec);
        candidates.addAll(tier1ExactOut);
        candidates.addAll(tier2Substr);
        return craftFromCandidates(candidates, repeat);
    }

    public int craftRecipe(String exactRecipeId, int times) {
        if (state.level == null || state.player == null || exactRecipeId == null || exactRecipeId.isBlank()) {
            return 0;
        }
        String needle = exactRecipeId.toLowerCase(Locale.ROOT).trim();
        String mcNeedle = needle.contains(":") ? needle : ("minecraft:" + needle);
        int repeat = Math.max(1, Math.min(64, times));
        boolean hasTableOpenOrNear = BridgeTickState.isCrafting3x3Menu(state.player.containerMenu)
                || hasNearbyBlock(WORKBENCH_NEEDLE, 4.8);

        List<RecipeHolder<?>> candidates = new ArrayList<>();
        for (RecipeHolder<?> holder : state.level.getRecipeManager().getRecipes()) {
            Recipe<?> recipe = holder.value();
            if (!(recipe instanceof CraftingRecipe cr)) continue;
            if (!cr.canCraftInDimensions(2, 2) && !hasTableOpenOrNear) continue;
            String recId = holder.id().toString().toLowerCase(Locale.ROOT);
            if (recId.equals(needle) || recId.equals(mcNeedle)) {
                candidates.add(holder);
                break;
            }
        }
        return craftFromCandidates(candidates, repeat);
    }

    private int craftFromCandidates(List<RecipeHolder<?>> candidates, int repeat) {
        if (candidates.isEmpty()) return 0;

        if (!state.serverMode) {
            ClientBridge cb = state.clientBridge();
            if (cb == null) return 0;
            return cb.craftSimpleClient(state.player, candidates, repeat, cr -> planRecipeConsume(cr) != null);
        }

        int crafted = 0;
        for (int t = 0; t < repeat; t++) {
            CraftingRecipe chosen = null;
            CraftPlan plan = null;
            for (RecipeHolder<?> holder : candidates) {
                CraftingRecipe cr = (CraftingRecipe) holder.value();
                CraftPlan candidatePlan = planRecipeConsume(cr);
                if (candidatePlan != null) {
                    chosen = cr;
                    plan = candidatePlan;
                    break;
                }
            }
            if (chosen == null || plan == null) break;

            ItemStack result = chosen.assemble(plan.input(), state.level.registryAccess()).copy();
            if (result.isEmpty()) break;
            NonNullList<ItemStack> remList = chosen.getRemainingItems(plan.input());

            for (Map.Entry<Integer, Integer> entry : plan.consumePlan().entrySet()) {
                state.player.getInventory().removeItem(entry.getKey(), entry.getValue());
            }
            for (ItemStack rem : remList) {
                if (rem != null && !rem.isEmpty()) {
                    state.player.getInventory().placeItemBackInInventory(rem.copy());
                }
            }
            state.player.getInventory().placeItemBackInInventory(result);
            crafted++;
        }
        if (crafted > 0) {
            state.player.getInventory().setChanged();
            state.player.inventoryMenu.broadcastChanges();
        }
        return crafted;
    }

    private CraftPlan planRecipeConsume(CraftingRecipe cr) {
        var ingredients = cr.getIngredients();
        if (ingredients.isEmpty()) return null;

        Map<Integer, Integer> consumePlan = new HashMap<>();
        int width;
        int height;
        List<ItemStack> grid;
        if (cr instanceof ShapedRecipe sr) {
            width = Math.max(1, sr.getWidth());
            height = Math.max(1, sr.getHeight());
            int totalSlots = width * height;
            grid = new ArrayList<>(totalSlots);
            for (int idx = 0; idx < totalSlots; idx++) {
                Ingredient ing = idx < ingredients.size() ? ingredients.get(idx) : Ingredient.EMPTY;
                if (ing.isEmpty()) {
                    grid.add(ItemStack.EMPTY);
                    continue;
                }
                int slot = findMatchingInvSlot(ing, consumePlan);
                if (slot < 0) return null;
                consumePlan.merge(slot, 1, Integer::sum);
                ItemStack one = state.player.getInventory().getItem(slot).copy();
                one.setCount(1);
                grid.add(one);
            }
        } else {
            List<ItemStack> nonEmpty = new ArrayList<>();
            for (Ingredient ing : ingredients) {
                if (ing.isEmpty()) continue;
                int slot = findMatchingInvSlot(ing, consumePlan);
                if (slot < 0) return null;
                consumePlan.merge(slot, 1, Integer::sum);
                ItemStack one = state.player.getInventory().getItem(slot).copy();
                one.setCount(1);
                nonEmpty.add(one);
            }
            if (nonEmpty.isEmpty()) return null;
            int dim = nonEmpty.size() <= 4 ? 2 : 3;
            width = dim;
            height = dim;
            grid = new ArrayList<>(dim * dim);
            for (int i = 0; i < dim * dim; i++) {
                grid.add(i < nonEmpty.size() ? nonEmpty.get(i) : ItemStack.EMPTY);
            }
        }

        if (consumePlan.isEmpty()) return null;
        CraftingInput input = CraftingInput.of(width, height, grid);
        try {
            if (!cr.matches(input, state.level)) {
                return null;
            }
        } catch (Throwable t) {
            return null;
        }
        return new CraftPlan(input, consumePlan);
    }

    private int findMatchingInvSlot(Ingredient ing, Map<Integer, Integer> reservedCounts) {
        for (int s = 0; s < 36; s++) {
            ItemStack st = state.player.getInventory().getItem(s);
            if (st.isEmpty()) continue;
            int reserved = reservedCounts.getOrDefault(s, 0);
            if (st.getCount() - reserved <= 0) continue;
            if (ing.test(st)) {
                return s;
            }
        }
        return -1;
    }

    public void wakeUp() {
        if (state.player instanceof ServerPlayer sp && sp.isSleeping()) {
            sp.stopSleepInBed(true, true);
        }
    }

    public void dismount() {
        if (state.player instanceof CompanionServerPlayer sp) {
            sp.dismountVehicle();
        } else if (state.player != null) {
            state.player.stopRiding();
        }
    }

    public boolean startFallFlying() {
        if (state.player instanceof CompanionServerPlayer sp) {
            return sp.tryStartElytra();
        }
        return state.player != null && state.player.tryToStartFallFlying();
    }

    public void stopFallFlying() {
        if (state.player instanceof CompanionServerPlayer sp) {
            sp.stopElytra();
        } else if (state.player != null) {
            state.player.stopFallFlying();
        }
    }

    public boolean setFlying(boolean flying) {
        if (state.readOnlyView || state.player == null) return false;
        if (state.serverMode && state.player instanceof CompanionServerPlayer sp) {
            return sp.setCreativeFlying(flying);
        }
        if (state.player.isDeadOrDying() || state.player.isPassenger()) return false;
        if (flying && !state.player.getAbilities().mayfly) return false;
        if (flying) {
            state.player.stopFallFlying();
            state.player.resetFallDistance();
        }
        state.player.getAbilities().flying = flying;
        state.player.onUpdateAbilities();
        return true;
    }

    public boolean creativeSetSlot(int slot, String itemId, int count) {
        return creativeSetSlot(slot, itemId, count, null);
    }

    public boolean creativeSetSlot(int slot, String itemId, int count, String componentsJson) {
        if (state.readOnlyView || !state.serverMode || !(state.player instanceof CompanionServerPlayer sp)) {
            return false;
        }
        if (!sp.isCreative() || !sp.getAbilities().instabuild) {
            return false;
        }
        if (slot < 0 || slot > 40) {
            return false;
        }
        if (!state.tryConsumeCreativeSlotToken(System.currentTimeMillis())) {
            return false;
        }
        String cleanId = itemId == null ? "" : itemId.trim().toLowerCase(Locale.ROOT);
        if (count <= 0 || cleanId.isEmpty() || "minecraft:air".equals(cleanId) || "air".equals(cleanId)) {
            BridgeTickState.setInvStack(sp, slot, ItemStack.EMPTY);
            sp.getInventory().setChanged();
            sp.inventoryMenu.broadcastChanges();
            if (sp.containerMenu != null && sp.containerMenu != sp.inventoryMenu) {
                sp.containerMenu.broadcastChanges();
            }
            return true;
        }
        ResourceLocation rl = ResourceLocation.tryParse(cleanId);
        if (rl == null || !BuiltInRegistries.ITEM.containsKey(rl)) {
            return false;
        }
        Item item = BuiltInRegistries.ITEM.get(rl);
        if (item == Items.AIR
                || item instanceof GameMasterBlockItem
                || item == Items.DEBUG_STICK
                || item == Items.COMMAND_BLOCK_MINECART) {
            return false;
        }
        ItemStack stack = new ItemStack(item, 1);
        if (componentsJson != null && !componentsJson.isBlank()) {
            if (componentsJson.length() > 8192) {
                return false;
            }
            try {
                JsonElement el = JsonParser.parseString(componentsJson);
                if (el == null || !el.isJsonObject()) {
                    return false;
                }
                var parsed = DataComponentPatch.CODEC.parse(
                        sp.registryAccess().createSerializationContext(JsonOps.INSTANCE), el);
                if (parsed.error().isPresent() || parsed.result().isEmpty()) {
                    return false;
                }
                stack.applyComponentsAndValidate(parsed.result().get());
            } catch (Throwable t) {
                return false;
            }
        }
        if (stack.isEmpty()) {
            return false;
        }
        int maxStack = Math.max(1, stack.getMaxStackSize());
        stack.setCount(Math.min(count, maxStack));
        BridgeTickState.setInvStack(sp, slot, stack);
        sp.getInventory().setChanged();
        sp.inventoryMenu.broadcastChanges();
        if (sp.containerMenu != null && sp.containerMenu != sp.inventoryMenu) {
            sp.containerMenu.broadcastChanges();
        }
        return true;
    }

    public void setSwimming(boolean swimming) {
        if (state.player != null) {
            state.player.setSwimming(swimming);
        }
    }

    public boolean swapOffhand() {
        if (state.serverMode && state.player instanceof CompanionServerPlayer sp) {
            sp.swapHands();
            return true;
        }
        return swapSlots(state.player.getInventory().selected, 40);
    }

    public boolean useItemOnce(String hand) {
        InteractionHand ih = "off".equalsIgnoreCase(hand) ? InteractionHand.OFF_HAND : InteractionHand.MAIN_HAND;
        if (state.serverMode && state.player instanceof CompanionServerPlayer sp) {
            var res = sp.gameMode.useItem(sp, sp.serverLevel(), sp.getItemInHand(ih), ih);
            sp.swingBroadcast(ih);
            return res.consumesAction();
        }
        ClientBridge cb = state.clientBridge();
        if (!state.serverMode && cb != null) {
            cb.startUse(state.player, ih, false);
            cb.releaseUse(state.player);
            return true;
        }
        return false;
    }

    public boolean clickMenuButton(int buttonId) {
        if (state.player == null || state.player.containerMenu == null) return false;
        if (!state.serverMode) {
            ClientBridge cb = state.clientBridge();
            return cb != null && cb.clickMenuButton(state.player, buttonId);
        }
        boolean ok = state.player.containerMenu.clickMenuButton(state.player, buttonId);
        if (ok) {
            state.player.containerMenu.broadcastChanges();
        }
        return ok;
    }

    public boolean selectMerchantTrade(int tradeIndex) {
        if (state.player == null) return false;
        if (!state.serverMode) {
            ClientBridge cb = state.clientBridge();
            return cb != null && cb.selectMerchantTrade(state.player, tradeIndex);
        }
        if (!(state.player.containerMenu instanceof MerchantMenu mm)) return false;
        var offers = mm.getOffers();
        if (tradeIndex < 0 || tradeIndex >= offers.size()) return false;
        mm.setSelectionHint(tradeIndex);
        mm.tryMoveItems(tradeIndex);
        mm.broadcastChanges();
        return true;
    }

    public boolean setAnvilItemName(String name) {
        if (state.player == null) return false;
        if (!state.serverMode) {
            ClientBridge cb = state.clientBridge();
            return cb != null && cb.setAnvilItemName(state.player, name);
        }
        if (!(state.player.containerMenu instanceof AnvilMenu am)) return false;
        boolean ok = am.setItemName(name != null ? name : "");
        am.broadcastChanges();
        return ok;
    }

    public void gesture(String name) {
        if (state.serverMode && state.player instanceof CompanionServerPlayer sp) {
            sp.startGesture(name, state.friendEntity instanceof ServerPlayer fsp ? fsp : null);
        } else if (!state.serverMode && state.clientBridge() != null) {
            state.clientBridge().startClientGesture(name, state.player, state.friendEntity);
        }
    }

    public void say(String chatMessage) {
        if (chatMessage == null || chatMessage.isBlank()) return;
        long now = System.currentTimeMillis();
        if (now - state.lastJsSayMs < 1500L) return;
        state.lastJsSayMs = now;
        String trimmed = chatMessage.trim();
        if (state.selfChatMarker != null) {
            state.selfChatMarker.accept(trimmed);
        } else if (state.runtime != null) {
            state.runtime.markSelfChatSent(trimmed);
        }
        if (state.serverMode && state.player instanceof CompanionServerPlayer sp) {
            sp.server.getPlayerList().broadcastSystemMessage(
                    Component.literal("<" + sp.getName().getString() + "> " + trimmed), false);
            if (state.runtime != null) {
                CompanionInstance senderInst = state.runtime.getServerCompanionManager().findByEntityUuid(sp.getUUID());
                state.runtime.dispatchCompanionChatToPeers(senderInst, sp, trimmed);
            }
        } else if (!state.serverMode && state.clientBridge() != null && state.player != null) {
            state.player.sendSystemMessage(Component.literal("<Bot> " + trimmed));
        }
    }

    private boolean hasNearbyBlock(String needle, double maxDist) {
        if (state.level == null || state.player == null || needle == null || needle.isBlank()) {
            return false;
        }
        Set<Block> matching = BridgeTickState.resolveMatchingBlocks(needle.toLowerCase(Locale.ROOT).trim());
        if (matching.isEmpty()) return false;
        int r = (int) Math.ceil(maxDist);
        BlockPos c = state.player.blockPosition();
        double maxSq = maxDist * maxDist;
        BlockPos.MutableBlockPos cur = new BlockPos.MutableBlockPos();
        for (int dx = -r; dx <= r; dx++) {
            for (int dy = -r; dy <= r; dy++) {
                for (int dz = -r; dz <= r; dz++) {
                    cur.set(c.getX() + dx, c.getY() + dy, c.getZ() + dz);
                    if (!vision.canSenseBlockAt(cur.getX(), cur.getY(), cur.getZ())) continue;
                    if (cur.distToCenterSqr(state.player.getEyePosition()) > maxSq) continue;
                    BlockState st = state.level.getBlockState(cur);
                    if (!st.isAir() && matching.contains(st.getBlock())) {
                        return true;
                    }
                }
            }
        }
        return false;
    }
}
