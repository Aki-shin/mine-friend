package dev.minefriend.world;

import dev.minefriend.server.CompanionServerPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

/**
 * Single source of truth for Pragmatic Perception radii, LOS guards, and real-player filtering.
 * Centralizes rules previously duplicated across {@code WorldSnapshotService}, {@code BotVisionScanner},
 * {@code ModdedInspectorService}, and {@code ServerCompanionManager}.
 */
public final class PerceptionPolicy {
    public static final double NEAR_BLOCK_RADIUS = 12.0;
    public static final double NEAR_BLOCK_RADIUS_SQ = NEAR_BLOCK_RADIUS * NEAR_BLOCK_RADIUS;
    public static final double NEAR_INSPECT_RADIUS = 8.0;
    public static final double MAX_INSPECT_RADIUS = 16.0;
    public static final double NEAR_DROP_RADIUS = 4.0;
    public static final double FRIEND_ACTION_LOS_MAX_DIST = 48.0;
    public static final double CHAT_ATTENTION_DIST = 32.0;
    public static final double CHAT_ATTENTION_DIST_SQ = CHAT_ATTENTION_DIST * CHAT_ATTENTION_DIST;
    public static final double NEARBY_PLAYER_MAX_DIST = 48.0;

    private static final ClassValue<Boolean> FAKE_PLAYER_CLASS_CACHE = new ClassValue<>() {
        @Override
        protected Boolean computeValue(Class<?> type) {
            Class<?> cur = type;
            while (cur != null && cur != Object.class) {
                String name = cur.getName();
                String simple = cur.getSimpleName();
                if ("net.neoforged.neoforge.common.util.FakePlayer".equals(name)
                        || "net.fabricmc.fabric.api.entity.FakePlayer".equals(name)
                        || "net.minecraftforge.common.util.FakePlayer".equals(name)
                        || simple.endsWith("FakePlayer")) {
                    return Boolean.TRUE;
                }
                cur = cur.getSuperclass();
            }
            return Boolean.FALSE;
        }
    };

    private PerceptionPolicy() {}

    /**
     * Loader-agnostic check for modded fake players (Create deployers, Mekanism, AE2, etc.).
     */
    public static boolean isFakePlayerClass(Class<?> cls) {
        return cls != null && Boolean.TRUE.equals(FAKE_PLAYER_CLASS_CACHE.get(cls));
    }

    /**
     * Returns true strictly for real, non-spectator human {@link ServerPlayer} instances
     * (excludes companions, spectators, disconnected players, and modded fake players).
     */
    public static boolean isRealHumanPlayer(Entity entity) {
        return entity instanceof ServerPlayer sp
                && !(sp instanceof CompanionServerPlayer)
                && !sp.isSpectator()
                && sp.connection != null
                && !isFakePlayerClass(sp.getClass());
    }

    /**
     * Works in both dedicated/integrated server ({@link ServerPlayer}) and standalone client ({@link Player}) levels.
     */
    public static boolean isRealHumanPlayerInLevel(Entity entity) {
        if (entity instanceof ServerPlayer) {
            return isRealHumanPlayer(entity);
        }
        return entity instanceof Player p
                && !(p instanceof CompanionServerPlayer)
                && !p.isSpectator()
                && !isFakePlayerClass(p.getClass());
    }

    public static boolean isTransparentOrOpenFace(Level level, BlockPos pos, BlockState state) {
        return state.isAir()
                || !state.getFluidState().isEmpty()
                || !state.isCollisionShapeFullBlock(level, pos)
                || !state.isSolidRender(level, pos);
    }

    public static boolean hasExposedFaceLoaded(Level level, BlockPos pos) {
        if (level == null || pos == null || !level.isLoaded(pos)) return false;
        BlockPos.MutableBlockPos nb = new BlockPos.MutableBlockPos();
        for (Direction dir : Direction.values()) {
            nb.setWithOffset(pos, dir);
            if (!level.isLoaded(nb)) continue;
            BlockState nState = level.getBlockState(nb);
            if (isTransparentOrOpenFace(level, nb, nState)) {
                return true;
            }
        }
        return false;
    }

    public static double effectiveBlockInspectRange(Player player) {
        if (player instanceof ServerPlayer sp) {
            return Math.max(NEAR_INSPECT_RADIUS, sp.blockInteractionRange() + 0.5);
        }
        return NEAR_INSPECT_RADIUS;
    }

    public static boolean canSenseBlock(Player player, BlockPos pos) {
        return player != null && pos != null
                && pos.distToCenterSqr(player.getEyePosition()) <= NEAR_BLOCK_RADIUS_SQ;
    }

    public static boolean canInspectBlock(Player player, BlockPos pos) {
        if (player == null || pos == null) return false;
        double range = effectiveBlockInspectRange(player);
        return pos.distToCenterSqr(player.getEyePosition()) <= range * range;
    }

    /**
     * Checks 3-point visual line of sight between observer and target in the same dimension.
     */
    public static boolean hasVisualEntityLos(Level level, Player observer, Entity target) {
        if (level == null || observer == null || target == null) return false;
        if (observer.level() != level || target.level() != level) return false;
        if (target.isSpectator() || target.isInvisibleTo(observer)) return false;
        Vec3 start = observer.getEyePosition();
        for (double frac : new double[]{0.88, 0.6, 0.3}) {
            Vec3 end = target.position().add(0.0, target.getBbHeight() * frac, 0.0);
            BlockHitResult hit = level.clip(new ClipContext(
                    start, end, ClipContext.Block.VISUAL, ClipContext.Fluid.NONE, observer));
            if (hit.getType() == HitResult.Type.MISS
                    && !WorldSnapshotService.hasOpaqueLavaBetween(level, observer, start, end, null, 32)) {
                return true;
            }
        }
        return false;
    }
}
