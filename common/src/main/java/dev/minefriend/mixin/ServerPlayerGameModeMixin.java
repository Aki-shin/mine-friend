package dev.minefriend.mixin;

import dev.minefriend.MineFriendRuntime;
import dev.minefriend.world.PerceptionPolicy;
import dev.minefriend.world.WorldSnapshotService;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.ServerPlayerGameMode;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.InteractionResultHolder;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.shapes.Shapes;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.ArrayDeque;

@Mixin(value = ServerPlayerGameMode.class, priority = 100)
public abstract class ServerPlayerGameModeMixin {
    @Shadow protected ServerLevel level;
    @Shadow protected ServerPlayer player;

    @Unique private static final ThreadLocal<ArrayDeque<dev.minefriend.world.PlayerActionFeed.DestroyPre>> MF_DESTROY_STACK = ThreadLocal.withInitial(ArrayDeque::new);
    @Unique private static final ThreadLocal<ArrayDeque<dev.minefriend.world.PlayerActionFeed.UseOnPre>> MF_USE_ON_STACK = ThreadLocal.withInitial(ArrayDeque::new);
    @Unique private static final ThreadLocal<ArrayDeque<String>> MF_USE_ITEM_STACK = ThreadLocal.withInitial(ArrayDeque::new);

    @Unique
    private static boolean mf$activeFor(ServerPlayer sp) {
        if (sp == null) return false;
        MineFriendRuntime rt = MineFriendRuntime.getInstance();
        return rt != null && rt.isInitialized()
                && !rt.getServerCompanionManager().getLoadedCompanions().isEmpty()
                && PerceptionPolicy.isRealHumanPlayer(sp)
                && !sp.isSpectator()
                && sp.isAlive();
    }

    @Unique
    private static String mf$blockId(BlockState st) {
        if (st == null) return "";
        return BuiltInRegistries.BLOCK.getKey(st.getBlock()).toString();
    }

    @Unique
    private static String mf$itemId(ItemStack st) {
        if (st == null || st.isEmpty()) return "minecraft:air";
        return BuiltInRegistries.ITEM.getKey(st.getItem()).toString();
    }

    @Unique
    private static String mf$menuId(ServerPlayer sp) {
        try {
            var type = sp.containerMenu.getType();
            var key = BuiltInRegistries.MENU.getKey(type);
            return key != null ? key.toString() : sp.containerMenu.getClass().getSimpleName();
        } catch (Throwable ignored) {
            return sp.containerMenu != null ? sp.containerMenu.getClass().getSimpleName() : "container";
        }
    }

    @Unique
    private static String mf$detectBreachedFluid(ServerLevel lvl, BlockPos pos, BlockState postState, boolean preFluidEmpty) {
        if (!preFluidEmpty || lvl == null || pos == null || !lvl.isLoaded(pos)) return "";
        FluidState postFluid = postState.getFluidState();
        if (!postFluid.isEmpty()) {
            return WorldSnapshotService.canonicalFluidId(postFluid);
        }
        if (!postState.getCollisionShape(lvl, pos).isEmpty()) {
            return "";
        }
        boolean belowOpen = false;
        BlockPos below = pos.below();
        if (lvl.isLoaded(below)) {
            belowOpen = lvl.getBlockState(below).getCollisionShape(lvl, below).isEmpty();
        }
        // Check strictly UP and horizontal neighbors (never DOWN — MC fluids never flow upward)
        Direction[] dirs = {Direction.UP, Direction.NORTH, Direction.SOUTH, Direction.EAST, Direction.WEST};
        for (Direction dir : dirs) {
            BlockPos nb = pos.relative(dir);
            if (!lvl.isLoaded(nb)) continue;
            BlockState nbState = lvl.getBlockState(nb);
            FluidState nbFluid = nbState.getFluidState();
            if (nbFluid.isEmpty()) continue;
            if (Shapes.faceShapeOccludes(nbState.getFaceOcclusionShape(lvl, nb, dir.getOpposite()), Shapes.empty())) {
                continue;
            }
            if (dir == Direction.UP || nbFluid.isSource() || nbFluid.getAmount() > 1 || belowOpen) {
                return WorldSnapshotService.canonicalFluidId(nbFluid);
            }
        }
        return "";
    }

    @Inject(method = "destroyBlock(Lnet/minecraft/core/BlockPos;)Z", at = @At("HEAD"))
    private void minefriend$onDestroyBlockHead(BlockPos pos, CallbackInfoReturnable<Boolean> cir) {
        try {
            if (!mf$activeFor(this.player) || this.level == null || pos == null || !this.level.isLoaded(pos)) {
                MF_DESTROY_STACK.get().push(new dev.minefriend.world.PlayerActionFeed.DestroyPre(null, null, false, ""));
                return;
            }
            BlockState pre = this.level.getBlockState(pos);
            MF_DESTROY_STACK.get().push(new dev.minefriend.world.PlayerActionFeed.DestroyPre(pos.immutable(), pre, pre.getFluidState().isEmpty(), mf$itemId(this.player.getMainHandItem())));
        } catch (Throwable ignored) {
            MF_DESTROY_STACK.get().push(new dev.minefriend.world.PlayerActionFeed.DestroyPre(null, null, false, ""));
        }
    }

    @Inject(method = "destroyBlock(Lnet/minecraft/core/BlockPos;)Z", at = @At("RETURN"))
    private void minefriend$onDestroyBlockReturn(BlockPos pos, CallbackInfoReturnable<Boolean> cir) {
        ArrayDeque<dev.minefriend.world.PlayerActionFeed.DestroyPre> stack = MF_DESTROY_STACK.get();
        dev.minefriend.world.PlayerActionFeed.DestroyPre pre = stack.isEmpty() ? null : stack.pop();
        if (stack.isEmpty()) MF_DESTROY_STACK.remove();
        if (pre == null || pre.pos() == null || !Boolean.TRUE.equals(cir.getReturnValue())) return;
        try {
            MineFriendRuntime rt = MineFriendRuntime.getInstance();
            if (rt == null || !rt.isInitialized()) return;
            BlockState post = this.level.isLoaded(pre.pos()) ? this.level.getBlockState(pre.pos()) : pre.preState();
            String preBlockId = mf$blockId(pre.preState());
            String fluidId = mf$detectBreachedFluid(this.level, pre.pos(), post, pre.preFluidEmpty());
            rt.getFriendActionTrackerFor(this.player).recordServerBlockChange(pre.pos(), preBlockId, false);
            rt.getPlayerActionFeed().recordServerAction(
                    this.level,
                    this.player,
                    "broke_block",
                    preBlockId,
                    pre.itemId(),
                    pre.pos(),
                    true,
                    null,
                    fluidId,
                    ""
            );
        } catch (Throwable ignored) {
        }
    }

    @Inject(
            method = "useItemOn(Lnet/minecraft/server/level/ServerPlayer;Lnet/minecraft/world/level/Level;Lnet/minecraft/world/item/ItemStack;Lnet/minecraft/world/InteractionHand;Lnet/minecraft/world/phys/BlockHitResult;)Lnet/minecraft/world/InteractionResult;",
            at = @At("HEAD")
    )
    private void minefriend$onUseItemOnHead(
            ServerPlayer sp,
            Level lvl,
            ItemStack itemStack,
            InteractionHand hand,
            BlockHitResult hitResult,
            CallbackInfoReturnable<InteractionResult> cir
    ) {
        try {
            if (!mf$activeFor(sp) || !(lvl instanceof ServerLevel) || hitResult == null) {
                MF_USE_ON_STACK.get().push(new dev.minefriend.world.PlayerActionFeed.UseOnPre(null, null, null, null, null, null, -1, ""));
                return;
            }
            BlockPos hitPos = hitResult.getBlockPos().immutable();
            BlockPos placePos = hitPos.relative(hitResult.getDirection()).immutable();
            if (!lvl.isLoaded(hitPos) || !lvl.isLoaded(placePos)) {
                MF_USE_ON_STACK.get().push(new dev.minefriend.world.PlayerActionFeed.UseOnPre(null, null, null, null, null, null, -1, ""));
                return;
            }
            BlockState bHit = lvl.getBlockState(hitPos);
            BlockState bPlace = lvl.getBlockState(placePos);
            int cId = sp.containerMenu != null ? sp.containerMenu.containerId : -1;
            MF_USE_ON_STACK.get().push(new dev.minefriend.world.PlayerActionFeed.UseOnPre(
                    hitPos, placePos, bHit, bHit.getFluidState(), bPlace, bPlace.getFluidState(), cId, mf$itemId(itemStack)
            ));
        } catch (Throwable ignored) {
            MF_USE_ON_STACK.get().push(new dev.minefriend.world.PlayerActionFeed.UseOnPre(null, null, null, null, null, null, -1, ""));
        }
    }

    @Inject(
            method = "useItemOn(Lnet/minecraft/server/level/ServerPlayer;Lnet/minecraft/world/level/Level;Lnet/minecraft/world/item/ItemStack;Lnet/minecraft/world/InteractionHand;Lnet/minecraft/world/phys/BlockHitResult;)Lnet/minecraft/world/InteractionResult;",
            at = @At("RETURN")
    )
    private void minefriend$onUseItemOnReturn(
            ServerPlayer sp,
            Level lvl,
            ItemStack itemStack,
            InteractionHand hand,
            BlockHitResult hitResult,
            CallbackInfoReturnable<InteractionResult> cir
    ) {
        ArrayDeque<dev.minefriend.world.PlayerActionFeed.UseOnPre> stack = MF_USE_ON_STACK.get();
        dev.minefriend.world.PlayerActionFeed.UseOnPre pre = stack.isEmpty() ? null : stack.pop();
        if (stack.isEmpty()) MF_USE_ON_STACK.remove();
        InteractionResult res = cir.getReturnValue();
        if (pre == null || pre.hitPos() == null || res == null || !res.consumesAction() || !(lvl instanceof ServerLevel sl)) {
            return;
        }
        try {
            MineFriendRuntime rt = MineFriendRuntime.getInstance();
            if (rt == null || !rt.isInitialized()) return;
            if (!sl.isLoaded(pre.hitPos()) || !sl.isLoaded(pre.placePos())) return;

            BlockState aHit = sl.getBlockState(pre.hitPos());
            FluidState aHitFluid = aHit.getFluidState();
            BlockState aPlace = sl.getBlockState(pre.placePos());
            FluidState aPlaceFluid = aPlace.getFluidState();
            int aContainerId = sp.containerMenu != null ? sp.containerMenu.containerId : -1;

            String kind;
            String targetId;
            BlockPos actionPos;
            boolean allowBlockPosFallback;
            String fluidId = "";
            String menuId = "";

            if (aContainerId != pre.beforeContainerId() && sp.containerMenu != sp.inventoryMenu) {
                kind = "opened_container";
                targetId = mf$blockId(aHit);
                menuId = mf$menuId(sp);
                actionPos = pre.hitPos();
                allowBlockPosFallback = false;
            } else if (!aPlace.equals(pre.beforePlaceState())) {
                actionPos = pre.placePos();
                allowBlockPosFallback = true;
                if (pre.beforePlaceFluid().isEmpty() && !aPlaceFluid.isEmpty()) {
                    kind = "placed_fluid";
                    fluidId = WorldSnapshotService.canonicalFluidId(aPlaceFluid);
                    targetId = fluidId;
                } else if (!aPlace.isAir() && (aPlaceFluid.isEmpty()
                        || (!aPlace.getBlock().equals(pre.beforePlaceState().getBlock())
                        && !(aPlace.getBlock() instanceof net.minecraft.world.level.block.LiquidBlock)))) {
                    kind = "placed_block";
                    targetId = mf$blockId(aPlace);
                    rt.getFriendActionTrackerFor(sp).recordServerBlockChange(pre.placePos(), targetId, true);
                } else {
                    kind = "modified_block";
                    targetId = mf$blockId(aPlace);
                }
            } else if (!aHit.equals(pre.beforeHitState())) {
                actionPos = pre.hitPos();
                allowBlockPosFallback = true;
                if (pre.beforeHitState().canBeReplaced() && !aHit.isAir() && aHitFluid.isEmpty()) {
                    kind = "placed_block";
                    targetId = mf$blockId(aHit);
                    rt.getFriendActionTrackerFor(sp).recordServerBlockChange(pre.hitPos(), targetId, true);
                } else if (!pre.beforeHitState().isAir() && aHit.isAir()) {
                    kind = "dismantled_block";
                    targetId = mf$blockId(pre.beforeHitState());
                    rt.getFriendActionTrackerFor(sp).recordServerBlockChange(pre.hitPos(), targetId, false);
                } else if (pre.beforeHitFluid().isEmpty() && !aHitFluid.isEmpty()) {
                    kind = "placed_fluid";
                    fluidId = WorldSnapshotService.canonicalFluidId(aHitFluid);
                    targetId = fluidId;
                } else if (!pre.beforeHitFluid().isEmpty() && aHitFluid.isEmpty()) {
                    kind = "picked_fluid";
                    fluidId = WorldSnapshotService.canonicalFluidId(pre.beforeHitFluid());
                    targetId = fluidId;
                } else {
                    kind = "modified_block";
                    targetId = mf$blockId(aHit);
                }
            } else {
                kind = "used_block";
                targetId = mf$blockId(aHit);
                actionPos = pre.hitPos();
                allowBlockPosFallback = false;
            }

            rt.getPlayerActionFeed().recordServerAction(
                    sl, sp, kind, targetId, pre.itemId(), actionPos, allowBlockPosFallback, null, fluidId, menuId
            );
        } catch (Throwable ignored) {
        }
    }

    @Inject(
            method = "useItem(Lnet/minecraft/server/level/ServerPlayer;Lnet/minecraft/world/level/Level;Lnet/minecraft/world/item/ItemStack;Lnet/minecraft/world/InteractionHand;)Lnet/minecraft/world/InteractionResult;",
            at = @At("HEAD")
    )
    private void minefriend$onUseItemHead(
            ServerPlayer sp,
            Level lvl,
            ItemStack itemStack,
            InteractionHand hand,
            CallbackInfoReturnable<InteractionResult> cir
    ) {
        try {
            if (!mf$activeFor(sp) || !(lvl instanceof ServerLevel)) {
                MF_USE_ITEM_STACK.get().push("");
                return;
            }
            MF_USE_ITEM_STACK.get().push(mf$itemId(itemStack));
        } catch (Throwable ignored) {
            MF_USE_ITEM_STACK.get().push("");
        }
    }

    @Inject(
            method = "useItem(Lnet/minecraft/server/level/ServerPlayer;Lnet/minecraft/world/level/Level;Lnet/minecraft/world/item/ItemStack;Lnet/minecraft/world/InteractionHand;)Lnet/minecraft/world/InteractionResult;",
            at = @At("RETURN")
    )
    private void minefriend$onUseItemReturn(
            ServerPlayer sp,
            Level lvl,
            ItemStack itemStack,
            InteractionHand hand,
            CallbackInfoReturnable<InteractionResult> cir
    ) {
        ArrayDeque<String> stack = MF_USE_ITEM_STACK.get();
        String itemId = stack.isEmpty() ? "" : stack.pop();
        if (stack.isEmpty()) MF_USE_ITEM_STACK.remove();
        if (itemId.isEmpty() || "minecraft:air".equals(itemId) || !(lvl instanceof ServerLevel sl)) return;
        InteractionResult res = cir.getReturnValue();
        if (res == null || !res.consumesAction()) return;
        try {
            MineFriendRuntime rt = MineFriendRuntime.getInstance();
            if (rt == null || !rt.isInitialized()) return;
            rt.getPlayerActionFeed().recordServerAction(
                    sl, sp, "used_item", itemId, itemId, sp.blockPosition(), false, null, "", ""
            );
        } catch (Throwable ignored) {
        }
    }
}
