package dev.minefriend.world;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import dev.minefriend.config.MineFriendConfig;
import dev.minefriend.server.CompanionServerPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.effect.MobEffectCategory;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.entity.Display;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.ExperienceOrb;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.MobCategory;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.monster.Enemy;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.entity.projectile.FishingHook;
import net.minecraft.world.entity.projectile.Projectile;
import net.minecraft.world.entity.projectile.ProjectileUtil;
import net.minecraft.world.entity.projectile.ThrownEnderpearl;
import net.minecraft.world.entity.projectile.ThrownExperienceBottle;
import net.minecraft.world.entity.vehicle.Boat;
import net.minecraft.world.inventory.InventoryMenu;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.material.FlowingFluid;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.level.material.Fluids;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.EntityHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.VoxelShape;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public final class WorldSnapshotService {

    public static Player findFriendPlayer(Level level, Player self, MineFriendConfig config) {
        if (level == null || self == null) return null;
        String preferred = config.getFriendUsername();
        Player nearestOther = null;
        double bestDistSq = Double.MAX_VALUE;

        for (Player p : level.players()) {
            if (p == self || p.getUUID().equals(self.getUUID()) || !PerceptionPolicy.isRealHumanPlayerInLevel(p)) {
                continue;
            }
            String name = p.getGameProfile().getName();
            if (!preferred.isEmpty() && preferred.equalsIgnoreCase(name)) {
                return p;
            }
            double d = p.distanceToSqr(self);
            if (d < bestDistSq) {
                bestDistSq = d;
                nearestOther = p;
            }
        }
        return nearestOther;
    }

    public static JsonObject buildServerCompanionSnapshot(
            CompanionServerPlayer bot,
            Player humanFriend,
            int entityRadius,
            int blockRadius
    ) {
        JsonObject root = new JsonObject();
        root.addProperty("mode", "in_world_companion");
        root.addProperty("bot_username", bot.getGameProfile().getName());
        root.addProperty("in_world", true);
        populateCommonWorldSnapshot(root, bot, humanFriend, bot.serverLevel(), entityRadius, blockRadius);
        return root;
    }

    public static void populateCommonWorldSnapshot(
            JsonObject root,
            Player player,
            Player friend,
            Level level,
            int entityRadius,
            int blockRadius
    ) {
        root.addProperty("dimension", level.dimension().location().toString());
        root.addProperty("biome", level.getBiome(player.blockPosition())
                .unwrapKey().map(k -> k.location().toString()).orElse("unknown"));
        long dayTime = level.getDayTime() % 24000L;
        var dimType = level.dimensionType();
        boolean hasSkyLight = dimType.hasSkyLight();
        boolean hasFixedTime = dimType.hasFixedTime();
        boolean hasCeiling = dimType.hasCeiling();
        root.addProperty("day_time_ticks", dayTime);
        root.addProperty("has_sky_light", hasSkyLight);
        root.addProperty("has_fixed_time", hasFixedTime);
        root.addProperty("has_ceiling", hasCeiling);
        root.addProperty("is_night", hasSkyLight && !hasFixedTime && dayTime >= 13000L && dayTime <= 23000L);
        boolean canHaveWeather = hasSkyLight && !hasCeiling;
        root.addProperty("is_raining", canHaveWeather && level.isRaining());
        root.addProperty("is_thundering", canHaveWeather && level.isThundering());

        JsonObject self = new JsonObject();
        self.add("pos", posJson(player.position()));
        self.addProperty("yaw", round1(player.getYRot()));
        self.addProperty("pitch", round1(player.getXRot()));
        self.addProperty("health", round1(player.getHealth()));
        self.addProperty("max_health", round1(player.getMaxHealth()));
        self.addProperty("food", player.getFoodData().getFoodLevel());
        self.addProperty("saturation", round1(player.getFoodData().getSaturationLevel()));
        self.addProperty("main_hand", itemSummary(player.getMainHandItem()));
        self.addProperty("off_hand", itemSummary(player.getOffhandItem()));

        JsonObject armor = new JsonObject();
        armor.addProperty("head", itemSummary(player.getItemBySlot(EquipmentSlot.HEAD)));
        armor.addProperty("chest", itemSummary(player.getItemBySlot(EquipmentSlot.CHEST)));
        armor.addProperty("legs", itemSummary(player.getItemBySlot(EquipmentSlot.LEGS)));
        armor.addProperty("feet", itemSummary(player.getItemBySlot(EquipmentSlot.FEET)));
        self.add("armor", armor);
        self.addProperty("armor_value", player.getArmorValue());
        self.addProperty("xp_level", player.experienceLevel);
        self.addProperty("game_mode", resolveGameModeName(player));
        self.addProperty("is_creative", player.isCreative());
        self.addProperty("may_fly", player.getAbilities().mayfly);
        if (player.getAbilities().flying) {
            self.addProperty("flying", true);
        }
        self.addProperty("on_ground", player.onGround());
        if (!player.onGround()) {
            double hag = computeHeightAboveGround(level, player, 64);
            if (hag >= 0.0) {
                self.addProperty("height_above_ground", round1(hag));
            }
        }
        self.addProperty("in_lava", player.isInLava());
        self.addProperty("on_fire", player.isOnFire());
        self.addProperty("sleeping", player.isSleeping());
        self.addProperty("is_passenger", player.isPassenger());
        if (player.isPassenger() && player.getVehicle() != null) {
            self.addProperty("vehicle_type", BuiltInRegistries.ENTITY_TYPE.getKey(player.getVehicle().getType()).toString());
        }
        FluidState feetFluid = detectFeetFluidState(level, player);
        String feetFluidId = canonicalFluidId(feetFluid);
        boolean inWaterNow = player.isInWater();
        self.addProperty("in_water", inWaterNow);
        if (!feetFluidId.isEmpty()) {
            self.addProperty("feet_fluid", feetFluidId);
        }
        self.addProperty("under_water", player.isUnderWater());
        self.addProperty("air_supply", player.getAirSupply());
        self.addProperty("max_air_supply", player.getMaxAirSupply());
        self.addProperty("in_powder_snow", player.isInPowderSnow);
        BlockPos feetBp = player.blockPosition();
        BlockPos eyeBp = BlockPos.containing(player.getX(), player.getEyeY(), player.getZ());
        self.addProperty("block_light", Math.max(
                level.getBrightness(LightLayer.BLOCK, feetBp),
                level.getBrightness(LightLayer.BLOCK, eyeBp)));
        self.addProperty("sky_light", Math.max(
                level.getBrightness(LightLayer.SKY, feetBp),
                level.getBrightness(LightLayer.SKY, eyeBp)));

        JsonArray effectsArr = new JsonArray();
        for (MobEffectInstance inst : player.getActiveEffects()) {
            JsonObject eo = new JsonObject();
            var effKey = BuiltInRegistries.MOB_EFFECT.getKey(inst.getEffect().value());
            eo.addProperty("id", effKey != null ? effKey.toString() : inst.getDescriptionId());
            eo.addProperty("amplifier", inst.getAmplifier());
            eo.addProperty("duration_ticks", inst.getDuration());
            eo.addProperty("harmful", inst.getEffect().value().getCategory() == MobEffectCategory.HARMFUL);
            effectsArr.add(eo);
        }
        self.add("active_effects", effectsArr);

        if (player instanceof CompanionServerPlayer sp) {
            CompanionServerPlayer.LastDamageRecord rec = sp.getLastDamage();
            long ageMs = rec != null ? (System.currentTimeMillis() - rec.timestampMs()) : Long.MAX_VALUE;
            if (rec != null && ageMs >= 0L && ageMs <= 15_000L) {
                JsonObject ld = new JsonObject();
                ld.addProperty("damage_type", rec.damageType());
                ld.addProperty("msg_id", rec.msgId());
                ld.addProperty("attacker_type", rec.attackerType());
                ld.addProperty("amount", round1(rec.amount()));
                ld.addProperty("block_at_feet", rec.blockAtFeet());
                ld.addProperty("block_below", rec.blockBelow());
                ld.addProperty("age_ms", ageMs);
                self.add("last_damage", ld);
            }
        }

        ItemStack mainHand = player.getMainHandItem();
        if (!mainHand.isEmpty() && mainHand.isDamageableItem()) {
            self.addProperty("main_hand_durability", Math.max(0, mainHand.getMaxDamage() - mainHand.getDamageValue()));
        }
        boolean extOpen = player.containerMenu != null
                && player.containerMenu != player.inventoryMenu
                && !(player.containerMenu instanceof InventoryMenu);
        self.addProperty("external_container_open", extOpen);
        if (extOpen) {
            self.addProperty("open_container", player.containerMenu.getClass().getSimpleName());
        }
        self.add("inventory_totals", summarizeInventory(player));
        root.add("self", self);

        if (friend != null) {
            JsonObject fObj = new JsonObject();
            fObj.addProperty("name", friend.getGameProfile().getName());
            boolean sameDim = friend.level() == level;
            fObj.addProperty("same_dimension", sameDim);
            if (!sameDim) {
                fObj.addProperty("dimension", friend.level().dimension().location().toString());
            } else {
                boolean vis = isFriendVisible(level, player, friend);
                fObj.addProperty("visible", vis);
                if (!friend.isSpectator() && !friend.isInvisibleTo(player)) {
                    fObj.add("pos", posJson(friend.position()));
                    fObj.addProperty("distance", round1(friend.distanceTo(player)));
                    fObj.addProperty("bearing", computeBearing(player, friend.position()));
                    fObj.addProperty("is_alive", friend.isAlive());
                }
                if (vis) {
                    fObj.addProperty("health", round1(friend.getHealth()));
                    fObj.addProperty("main_hand", itemSummary(friend.getMainHandItem()));
                    String offHandStr = itemSummary(friend.getOffhandItem());
                    if (!"empty".equals(offHandStr)) {
                        fObj.addProperty("off_hand", offHandStr);
                    }
                    fObj.addProperty("armor_value", friend.getArmorValue());
                    fObj.addProperty("crouching", friend.isCrouching());
                    fObj.addProperty("sprinting", friend.isSprinting());
                    boolean onGround = friend.onGround();
                    fObj.addProperty("on_ground", onGround);
                    if (friend.onClimbable()) fObj.addProperty("on_climbable", true);
                    if (isFriendHoverOrCreativeFlying(level, friend)) fObj.addProperty("flying", true);
                    if (friend.isFallFlying()) fObj.addProperty("fall_flying", true);
                    if (friend.isInWater()) fObj.addProperty("in_water", true);
                    if (friend.isUnderWater()) fObj.addProperty("under_water", true);
                    if (friend.isSleeping()) fObj.addProperty("sleeping", true);
                    if (friend.isPassenger()) {
                        fObj.addProperty("is_passenger", true);
                        Entity veh = friend.getVehicle();
                        if (veh != null) {
                            fObj.addProperty("vehicle_type", BuiltInRegistries.ENTITY_TYPE.getKey(veh.getType()).toString());
                        }
                    }
                    if (!onGround) {
                        fObj.addProperty("height_above_ground", computeHeightAboveGround(level, friend, 16));
                    }
                    fObj.add("looking_at", raycastPlayerLook(level, friend, 32.0));
                    fObj.addProperty("looking_at_me", isLookingAtTarget(level, friend, player, 32.0));
                }
            }
            root.add("friend", fObj);
        } else {
            root.add("friend", null);
        }

        int eRad = Math.max(4, Math.min(48, entityRadius));
        AABB box = player.getBoundingBox().inflate(eRad);
        List<Entity> entities = new ArrayList<>(level.getEntities(player, box,
                e -> e.isAlive() && !e.isSpectator() && !(e instanceof Display) && !e.isInvisibleTo(player)));
        entities.sort(Comparator.comparingDouble(player::distanceToSqr));

        JsonArray hostiles = new JsonArray();
        JsonArray others = new JsonArray();
        JsonArray drops = new JsonArray();
        JsonArray nearbyPlayers = new JsonArray();
        LinkedHashMap<String, Integer> creatureCounts = new LinkedHashMap<>();
        LinkedHashMap<String, Integer> dropCounts = new LinkedHashMap<>();
        int scannedDrops = 0;
        int scannedCreatures = 0;
        int nearbyXpOrbs = 0;
        double nearbyPlayerMaxDistSq = PerceptionPolicy.NEARBY_PLAYER_MAX_DIST * PerceptionPolicy.NEARBY_PLAYER_MAX_DIST;
        double nearDropDistSq = PerceptionPolicy.NEAR_DROP_RADIUS * PerceptionPolicy.NEAR_DROP_RADIUS;
        int droppedStacksTotal = 0;
        int droppedItemsTotal = 0;
        for (Entity e : entities) {
            if (friend != null && e == friend) continue;
            if (PerceptionPolicy.isFakePlayerClass(e.getClass())) continue;
            if (e instanceof ExperienceOrb) {
                if (player.distanceToSqr(e) <= 144.0) nearbyXpOrbs++;
                continue;
            }
            if (e instanceof Player otherPlayer && PerceptionPolicy.isRealHumanPlayerInLevel(otherPlayer)) {
                if (nearbyPlayers.size() < 8
                        && player.distanceToSqr(otherPlayer) <= nearbyPlayerMaxDistSq
                        && hasVisualEntityLos(level, player, otherPlayer)) {
                    JsonObject po = new JsonObject();
                    po.addProperty("name", otherPlayer.getGameProfile().getName());
                    po.addProperty("visible", true);
                    po.addProperty("distance", round1(player.distanceTo(otherPlayer)));
                    po.addProperty("bearing", computeBearing(player, otherPlayer.position()));
                    po.add("pos", posJson(otherPlayer.position()));
                    po.addProperty("health", round1(otherPlayer.getHealth()));
                    po.addProperty("main_hand", itemSummary(otherPlayer.getMainHandItem()));
                    if (otherPlayer.isCrouching()) po.addProperty("crouching", true);
                    if (isFriendHoverOrCreativeFlying(level, otherPlayer)) po.addProperty("flying", true);
                    if (otherPlayer.isSleeping()) po.addProperty("sleeping", true);
                    nearbyPlayers.add(po);
                }
                continue;
            }
            if (e instanceof ItemEntity itemEnt) {
                boolean nearDrop = player.distanceToSqr(itemEnt) <= nearDropDistSq;
                boolean visible = nearDrop
                        ? !isFullyOccludedBySolidBlock(level, player, itemEnt)
                        : hasVisualEntityLos(level, player, itemEnt);
                if (!visible) {
                    continue;
                }
                int cnt = Math.max(1, itemEnt.getItem().getCount());
                droppedStacksTotal++;
                droppedItemsTotal += cnt;
                if (scannedDrops < 96) {
                    scannedDrops++;
                    String itemId = BuiltInRegistries.ITEM.getKey(itemEnt.getItem().getItem()).toString();
                    dropCounts.merge(itemId, cnt, Integer::sum);
                }
                if (drops.size() < 12) {
                    JsonObject d = new JsonObject();
                    d.addProperty("item", itemSummary(itemEnt.getItem()));
                    d.addProperty("distance", round1(player.distanceTo(itemEnt)));
                    d.add("pos", blockPosJson(itemEnt.blockPosition()));
                    drops.add(d);
                }
                continue;
            }
            // Exclude stuck / ground-resting projectiles (including own stuck arrows) from creature summaries.
            if (e instanceof Projectile projCheck
                    && !(projCheck instanceof FishingHook)
                    && (projCheck.onGround() || projCheck.getDeltaMovement().lengthSqr() <= 0.01)) {
                continue;
            }
            boolean movingProjectile = (e instanceof Projectile proj)
                    && !(proj instanceof FishingHook)
                    && !(proj instanceof ThrownExperienceBottle)
                    && !(proj instanceof ThrownEnderpearl)
                    && proj.getOwner() != player
                    && !proj.onGround()
                    && proj.getDeltaMovement().lengthSqr() > 0.01
                    && player.distanceToSqr(e) <= 144.0;
            boolean hostile = (e.getType().getCategory() == MobCategory.MONSTER)
                    || (e instanceof Enemy)
                    || movingProjectile;
            if (!hasVisualEntityLos(level, player, e)) {
                continue;
            }
            String typeId = BuiltInRegistries.ENTITY_TYPE.getKey(e.getType()).toString();
            if (!hostile && !(e instanceof Player) && scannedCreatures < 96) {
                scannedCreatures++;
                creatureCounts.merge(typeId, 1, Integer::sum);
            }
            JsonArray bucket = hostile ? hostiles : others;
            if (bucket.size() < 12) {
                JsonObject eo = new JsonObject();
                eo.addProperty("id", e.getId());
                eo.addProperty("type", typeId);
                if (e instanceof Player p) {
                    eo.addProperty("name", p.getGameProfile().getName());
                } else if (e.hasCustomName() && e.getCustomName() != null) {
                    eo.addProperty("name", e.getCustomName().getString());
                }
                eo.addProperty("distance", round1(player.distanceTo(e)));
                eo.addProperty("bearing", computeBearing(player, e.position()));
                eo.add("pos", posJson(e.position()));
                if (e instanceof LivingEntity le) {
                    eo.addProperty("health", round1(le.getHealth()));
                }
                bucket.add(eo);
            }
        }
        JsonObject nearbyEntities = new JsonObject();
        nearbyEntities.add("hostiles", hostiles);
        nearbyEntities.add("creatures_and_players", others);
        nearbyEntities.add("dropped_items", drops);
        nearbyEntities.addProperty("dropped_stacks_total", droppedStacksTotal);
        nearbyEntities.addProperty("dropped_items_total", droppedItemsTotal);
        if (nearbyXpOrbs > 0) {
            nearbyEntities.addProperty("nearby_xp_orbs", nearbyXpOrbs);
        }
        if (!creatureCounts.isEmpty()) {
            nearbyEntities.add("creatures_summary", topCountsJson(creatureCounts, 8));
        }
        if (!dropCounts.isEmpty()) {
            nearbyEntities.add("drops_summary", topCountsJson(dropCounts, 6));
        }
        root.add("nearby_entities", nearbyEntities);
        if (!nearbyPlayers.isEmpty()) {
            root.add("nearby_players", nearbyPlayers);
        }

        if (blockRadius <= 0) {
            root.add("notable_blocks", new JsonArray());
        } else {
            int bRad = Math.max(3, Math.min(16, blockRadius));
            root.add("notable_blocks", scanNotableBlocks(level, player, player.blockPosition(), bRad));
        }
    }

    private static JsonObject topCountsJson(Map<String, Integer> counts, int maxEntries) {
        List<Map.Entry<String, Integer>> sorted = new ArrayList<>(counts.entrySet());
        sorted.sort((a, b) -> Integer.compare(b.getValue(), a.getValue()));
        JsonObject out = new JsonObject();
        int n = Math.min(maxEntries, sorted.size());
        for (int i = 0; i < n; i++) {
            out.addProperty(sorted.get(i).getKey(), sorted.get(i).getValue());
        }
        return out;
    }

    private static boolean isFullyOccludedBySolidBlock(Level level, Player observer, Entity target) {
        Vec3 eye = observer.getEyePosition();
        Vec3 center = target.getBoundingBox().getCenter();
        BlockHitResult hit = level.clip(new ClipContext(eye, center, ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, observer));
        if (hit.getType() != HitResult.Type.BLOCK) return false;
        BlockPos hp = hit.getBlockPos();
        return level.getBlockState(hp).isSolidRender(level, hp);
    }

    private static JsonObject raycastPlayerLook(Level level, Player observer, double maxDist) {
        JsonObject out = new JsonObject();
        Vec3 eye = observer.getEyePosition();
        Vec3 view = observer.getViewVector(1.0f);
        Vec3 end = eye.add(view.scale(maxDist));

        BlockHitResult blockHit = level.clip(new ClipContext(
                eye, end, ClipContext.Block.OUTLINE, ClipContext.Fluid.NONE, observer));
        BlockHitResult fluidClip = level.clip(new ClipContext(
                eye, end, ClipContext.Block.OUTLINE, ClipContext.Fluid.ANY, observer));
        JsonObject fluidHint = null;
        if (fluidClip.getType() == HitResult.Type.BLOCK) {
            BlockPos fp = fluidClip.getBlockPos();
            net.minecraft.world.level.material.FluidState fs = level.getFluidState(fp);
            boolean fluidCloser = !fs.isEmpty() && (blockHit.getType() != HitResult.Type.BLOCK
                    || fluidClip.getLocation().distanceToSqr(eye) < blockHit.getLocation().distanceToSqr(eye) - 1e-4);
            if (fluidCloser) {
                fluidHint = new JsonObject();
                fluidHint.addProperty("id", BuiltInRegistries.FLUID.getKey(fs.getType()).toString());
                fluidHint.addProperty("source", fs.isSource());
                fluidHint.add("pos", blockPosJson(fp));
                if (fs.is(FluidTags.LAVA)) {
                    blockHit = fluidClip;
                }
            }
        }

        double maxEntityDistSq = maxDist * maxDist;
        if (blockHit.getType() != HitResult.Type.MISS) {
            maxEntityDistSq = blockHit.getLocation().distanceToSqr(eye);
        }

        AABB searchBox = observer.getBoundingBox().expandTowards(view.scale(maxDist)).inflate(1.0);
        EntityHitResult entityHit = ProjectileUtil.getEntityHitResult(
                observer, eye, end, searchBox,
                e -> e != observer && !e.isSpectator() && e.isPickable() && !e.isInvisibleTo(observer),
                maxEntityDistSq);

        if (entityHit != null) {
            Entity target = entityHit.getEntity();
            out.addProperty("kind", "entity");
            out.addProperty("type", BuiltInRegistries.ENTITY_TYPE.getKey(target.getType()).toString());
            out.addProperty("entity_id", target.getId());
            out.addProperty("distance", round1(Math.sqrt(entityHit.getLocation().distanceToSqr(eye))));
            out.add("pos", posJson(target.position()));
            if (fluidHint != null) out.add("fluid_hit", fluidHint);
            return out;
        }

        if (blockHit.getType() == HitResult.Type.BLOCK) {
            BlockPos bp = blockHit.getBlockPos();
            BlockState st = level.getBlockState(bp);
            BlockEntity be = level.getBlockEntity(bp);
            out.addProperty("kind", "block");
            out.addProperty("block", BuiltInRegistries.BLOCK.getKey(st.getBlock()).toString());
            out.addProperty("face", blockHit.getDirection().getName());
            out.addProperty("has_block_entity", be != null);
            out.addProperty("distance", round1(Math.sqrt(blockHit.getLocation().distanceToSqr(eye))));
            out.add("pos", blockPosJson(bp));
            if (fluidHint != null) out.add("fluid_hit", fluidHint);
            return out;
        }

        out.addProperty("kind", "sky_or_far");
        if (fluidHint != null) out.add("fluid_hit", fluidHint);
        return out;
    }

    private static JsonArray scanNotableBlocks(Level level, Player player, BlockPos center, int radius) {
        List<JsonObject> found = new ArrayList<>();
        BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
        for (int dx = -radius; dx <= radius; dx++) {
            for (int dy = -Math.min(radius, 6); dy <= Math.min(radius, 6); dy++) {
                for (int dz = -radius; dz <= radius; dz++) {
                    cursor.set(center.getX() + dx, center.getY() + dy, center.getZ() + dz);
                    if (!level.isLoaded(cursor)) continue;
                    BlockState state = level.getBlockState(cursor);
                    if (state.isAir()) continue;

                    Block block = state.getBlock();
                    boolean hasBe = state.hasBlockEntity();
                    String key = BuiltInRegistries.BLOCK.getKey(block).toString();
                    if ((hasBe || isNotableBlockKey(key, block))
                            && hasExposedFace(level, cursor)
                            && hasVisualBlockLos(level, player, cursor)) {
                        JsonObject b = new JsonObject();
                        b.addProperty("block", key);
                        b.add("pos", blockPosJson(cursor));
                        b.addProperty("dist", round1(Math.sqrt(dx * dx + dy * dy + dz * dz)));
                        if (hasBe) {
                            b.addProperty("block_entity", true);
                        }
                        found.add(b);
                    }
                }
            }
        }
        found.sort(Comparator.comparingDouble(o -> o.get("dist").getAsDouble()));
        JsonArray arr = new JsonArray();
        for (int i = 0; i < Math.min(24, found.size()); i++) {
            arr.add(found.get(i));
        }
        return arr;
    }

    private static boolean hasExposedFace(Level level, BlockPos pos) {
        return PerceptionPolicy.hasExposedFaceLoaded(level, pos);
    }

    public static String canonicalFluidId(FluidState fs) {
        if (fs == null || fs.isEmpty()) return "";
        var fluid = fs.getType() instanceof FlowingFluid ff ? ff.getSource() : fs.getType();
        var key = BuiltInRegistries.FLUID.getKey(fluid);
        return key != null ? key.toString() : "";
    }

    public static FluidState detectFeetFluidState(Level level, Entity entity) {
        if (level == null || entity == null) return Fluids.EMPTY.defaultFluidState();
        if (entity.getVehicle() instanceof Boat && !entity.isInWater() && !entity.isInLava()) {
            return Fluids.EMPTY.defaultFluidState();
        }
        double minY = entity.getBoundingBox().minY;
        BlockPos bp0 = entity.blockPosition();
        BlockPos bp1 = BlockPos.containing(entity.getX(), entity.getY() + 0.15, entity.getZ());
        for (BlockPos bp : new BlockPos[]{bp0, bp1}) {
            if (!level.isLoaded(bp)) continue;
            FluidState fs = level.getFluidState(bp);
            if (!fs.isEmpty() && minY < bp.getY() + fs.getHeight(level, bp)) {
                return fs;
            }
        }
        return Fluids.EMPTY.defaultFluidState();
    }

    public static FluidState detectEyeFluidState(Level level, Entity entity) {
        if (level == null || entity == null) return Fluids.EMPTY.defaultFluidState();
        double eyeY = entity.getEyeY();
        BlockPos eyeBp = BlockPos.containing(entity.getX(), eyeY, entity.getZ());
        if (!level.isLoaded(eyeBp)) return Fluids.EMPTY.defaultFluidState();
        FluidState fs = level.getFluidState(eyeBp);
        if (!fs.isEmpty() && eyeY < eyeBp.getY() + fs.getHeight(level, eyeBp)) {
            return fs;
        }
        return Fluids.EMPTY.defaultFluidState();
    }

    public static boolean isFriendHoverOrCreativeFlying(Level level, Player friend) {
        if (level == null || friend == null || friend.level() != level) return false;
        if (friend.getAbilities().flying) return true;
        return !friend.onGround()
                && !friend.onClimbable()
                && !friend.isInWater()
                && detectFeetFluidState(level, friend).isEmpty()
                && !friend.isPassenger()
                && !friend.isFallFlying()
                && friend.getDeltaMovement().y >= -0.25
                && computeHeightAboveGround(level, friend, 6) >= 2.5;
    }

    public static boolean isFriendVisible(Level botLevel, Player bot, Player friend) {
        if (botLevel == null || bot == null || friend == null) return false;
        if (friend.level() != botLevel) return false;
        if (friend.isSpectator() || friend.isInvisibleTo(bot)) return false;
        if (bot.distanceToSqr(friend) > 48.0 * 48.0) return false;
        return hasVisualEntityLos(botLevel, bot, friend);
    }

    public static String resolveGameModeName(Player player) {
        if (player == null) return "survival";
        if (player instanceof ServerPlayer sp) {
            return sp.gameMode.getGameModeForPlayer().getName();
        }
        if (player.isSpectator()) return "spectator";
        if (player.isCreative()) return "creative";
        if (!player.getAbilities().mayBuild) return "adventure";
        return "survival";
    }

    public static double computeHeightAboveGround(Level level, Entity entity, int maxDepth) {
        if (level == null || entity == null || entity.level() != level || entity.onGround()) {
            return 0.0;
        }
        int cap = Math.max(1, Math.min(64, maxDepth));
        BlockPos.MutableBlockPos cur = new BlockPos.MutableBlockPos();
        BlockPos base = entity.blockPosition();
        int minY = level.getMinBuildHeight();
        for (int dy = 0; dy <= cap; dy++) {
            int y = base.getY() - dy;
            if (y < minY) {
                return Math.min(cap, Math.max(0.0, round1(entity.getY() - minY)));
            }
            cur.set(base.getX(), y, base.getZ());
            if (!level.isLoaded(cur)) {
                return 0.0;
            }
            BlockState st = level.getBlockState(cur);
            var shape = st.getCollisionShape(level, cur);
            boolean hasFluid = !st.getFluidState().isEmpty();
            if (!shape.isEmpty() || hasFluid) {
                double surfaceTop = y + (shape.isEmpty()
                        ? Math.max(0.1, st.getFluidState().getOwnHeight())
                        : shape.max(Direction.Axis.Y));
                if (dy == 0 && surfaceTop > entity.getY() + 0.05) {
                    continue;
                }
                return Math.max(0.0, round1(entity.getY() - surfaceTop));
            }
        }
        return cap;
    }

    public static boolean hasVisualEntityLos(Level level, Player player, Entity target) {
        return PerceptionPolicy.hasVisualEntityLos(level, player, target);
    }

    public static boolean hasOpaqueLavaBetween(Level level, Player player, Vec3 from, Vec3 to, BlockPos ignoreTarget, int maxHops) {
        if (level == null || player == null) return false;
        Vec3 total = to.subtract(from);
        double totalLenSq = total.lengthSqr();
        if (totalLenSq < 1e-6) return false;
        Vec3 dir = total.normalize();
        BlockPos startBp = BlockPos.containing(from);
        Vec3 cur = from;
        for (int hop = 0; hop < maxHops; hop++) {
            if (cur.distanceToSqr(to) < 0.02) return false;
            BlockHitResult fluidHit = level.clip(new ClipContext(
                    cur, to, ClipContext.Block.VISUAL, ClipContext.Fluid.ANY, player));
            if (fluidHit.getType() != HitResult.Type.BLOCK) return false;
            BlockPos hitPos = fluidHit.getBlockPos();
            if (ignoreTarget != null && hitPos.equals(ignoreTarget)) return false;
            if (!hitPos.equals(startBp) && level.getFluidState(hitPos).is(FluidTags.LAVA)) return true;
            Vec3 next = fluidHit.getLocation().add(dir.scale(0.08));
            if (next.distanceToSqr(from) >= totalLenSq || next.distanceToSqr(cur) < 1e-5) return false;
            cur = next;
        }
        return false;
    }

    public static String computeBearing(Player observer, Vec3 targetPos) {
        if (observer == null || targetPos == null) return "front";
        Vec3 view = observer.getViewVector(1.0f);
        double fx = view.x;
        double fz = view.z;
        double fLen = Math.hypot(fx, fz);
        if (fLen < 1e-4) {
            double yawRad = Math.toRadians(observer.getYRot());
            fx = -Math.sin(yawRad);
            fz = Math.cos(yawRad);
            fLen = Math.hypot(fx, fz);
            if (fLen < 1e-4) return "front";
        }
        fx /= fLen;
        fz /= fLen;
        double dx = targetPos.x - observer.getX();
        double dz = targetPos.z - observer.getZ();
        double dLen = Math.hypot(dx, dz);
        if (dLen < 0.05) return "front";
        dx /= dLen;
        dz /= dLen;
        // Right vector in XZ matches MC clockwise yaw rotation: (-fz, fx).
        double dotForward = dx * fx + dz * fz;
        double dotRight = dx * (-fz) + dz * fx;
        double deg = Math.toDegrees(Math.atan2(dotRight, dotForward));
        if (deg >= -22.5 && deg <= 22.5) return "front";
        if (deg > 22.5 && deg <= 67.5) return "front_right";
        if (deg > 67.5 && deg <= 112.5) return "right";
        if (deg > 112.5 && deg <= 157.5) return "back_right";
        if (deg < -22.5 && deg >= -67.5) return "front_left";
        if (deg < -67.5 && deg >= -112.5) return "left";
        if (deg < -112.5 && deg >= -157.5) return "back_left";
        return "back";
    }

    public static boolean isLookingAtTarget(Level level, Player observer, Entity target, double maxDist) {
        if (level == null || observer == null || target == null || observer.level() != level || target.level() != level) {
            return false;
        }
        if (observer.distanceToSqr(target) > maxDist * maxDist) return false;
        Vec3 eye = observer.getEyePosition();
        Vec3 view = observer.getViewVector(1.0f);
        Vec3 end = eye.add(view.scale(maxDist));
        AABB inflated = target.getBoundingBox().inflate(0.35);
        var rayHit = inflated.clip(eye, end);
        if (rayHit.isEmpty()) return false;
        Vec3 hitPos = rayHit.get();
        BlockHitResult blockHit = level.clip(new ClipContext(
                eye, hitPos, ClipContext.Block.VISUAL, ClipContext.Fluid.NONE, observer));
        if (blockHit.getType() == HitResult.Type.BLOCK
                && blockHit.getLocation().distanceToSqr(eye) < hitPos.distanceToSqr(eye) - 0.04) {
            return false;
        }
        return !hasOpaqueLavaBetween(level, observer, eye, hitPos, null, 32);
    }

    public static boolean isTransparentOrOpenFace(Level level, BlockPos nb, BlockState nState) {
        return PerceptionPolicy.isTransparentOrOpenFace(level, nb, nState);
    }

    public static boolean hasVisualBlockLos(Level level, Player player, BlockPos target) {
        return hasVisualBlockLos(level, player, target, 32);
    }

    public static boolean hasVisualBlockLos(Level level, Player player, BlockPos target, int maxLavaHops) {
        if (level == null || player == null || target == null || player.level() != level || !level.isLoaded(target)) {
            return false;
        }
        int x = target.getX();
        int y = target.getY();
        int z = target.getZ();
        Vec3 eye = player.getEyePosition();
        BlockState st = level.getBlockState(target);
        VoxelShape shape = st.getShape(level, target);
        AABB bounds = shape.isEmpty() ? null : shape.bounds();
        double minX = bounds != null ? Math.max(0.01, Math.min(0.98, bounds.minX)) : 0.01;
        double maxX = bounds != null ? Math.max(minX + 0.01, Math.min(0.99, bounds.maxX)) : 0.99;
        double minY = bounds != null ? Math.max(0.01, Math.min(0.98, bounds.minY)) : 0.01;
        double maxY = bounds != null ? Math.max(minY + 0.01, Math.min(0.99, bounds.maxY)) : 0.99;
        double minZ = bounds != null ? Math.max(0.01, Math.min(0.98, bounds.minZ)) : 0.01;
        double maxZ = bounds != null ? Math.max(minZ + 0.01, Math.min(0.99, bounds.maxZ)) : 0.99;
        double cx = (minX + maxX) * 0.5;
        double cy = (minY + maxY) * 0.5;
        double cz = (minZ + maxZ) * 0.5;
        Vec3 centerAim = new Vec3(x + cx, y + cy, z + cz);
        if (probeBlockFaceAim(level, player, eye, centerAim, target, st, true, maxLavaHops)) {
            return true;
        }

        BlockPos.MutableBlockPos nb = new BlockPos.MutableBlockPos();
        Direction bestDir = null;
        double bestDistSq = Double.MAX_VALUE;
        Direction secondDir = null;
        double secondDistSq = Double.MAX_VALUE;
        boolean upOpen = false;
        for (Direction dir : Direction.values()) {
            nb.setWithOffset(target, dir);
            if (!level.isLoaded(nb)) continue;
            if (!isTransparentOrOpenFace(level, nb, level.getBlockState(nb))) continue;
            if (dir == Direction.UP) upOpen = true;
            Vec3 facePt = blockFaceCenter(x, y, z, minX, maxX, minY, maxY, minZ, maxZ, cx, cy, cz, dir);
            double dSq = facePt.distanceToSqr(eye);
            if (dSq < bestDistSq) {
                secondDir = bestDir;
                secondDistSq = bestDistSq;
                bestDir = dir;
                bestDistSq = dSq;
            } else if (dSq < secondDistSq) {
                secondDir = dir;
                secondDistSq = dSq;
            }
        }
        Direction thirdDir = (upOpen && eye.y >= (y + minY)
                && bestDir != Direction.UP && secondDir != Direction.UP) ? Direction.UP : null;
        for (Direction dir : new Direction[]{bestDir, secondDir, thirdDir}) {
            if (dir == null) continue;
            Vec3 faceAim = blockFaceCenter(x, y, z, minX, maxX, minY, maxY, minZ, maxZ, cx, cy, cz, dir);
            if (probeBlockFaceAim(level, player, eye, faceAim, target, st, false, maxLavaHops)) {
                return true;
            }
        }
        if (bestDir != null && centerAim.distanceToSqr(eye) <= 256.0) {
            double x0 = Math.min(cx, minX + 0.02);
            double x1 = Math.max(cx, maxX - 0.02);
            double y0 = Math.min(cy, minY + 0.02);
            double y1 = Math.max(cy, maxY - 0.02);
            double z0 = Math.min(cz, minZ + 0.02);
            double z1 = Math.max(cz, maxZ - 0.02);
            Vec3[] corners = switch (bestDir) {
                case UP -> {
                    double fy = y + Math.max(minY, maxY - 0.005);
                    yield new Vec3[]{
                        new Vec3(x + x0, fy, z + z0), new Vec3(x + x1, fy, z + z0),
                        new Vec3(x + x0, fy, z + z1), new Vec3(x + x1, fy, z + z1)
                    };
                }
                case DOWN -> {
                    double fy = y + Math.min(maxY, minY + 0.005);
                    yield new Vec3[]{
                        new Vec3(x + x0, fy, z + z0), new Vec3(x + x1, fy, z + z0),
                        new Vec3(x + x0, fy, z + z1), new Vec3(x + x1, fy, z + z1)
                    };
                }
                case EAST -> {
                    double fx = x + Math.max(minX, maxX - 0.005);
                    yield new Vec3[]{
                        new Vec3(fx, y + y0, z + z0), new Vec3(fx, y + y1, z + z0),
                        new Vec3(fx, y + y0, z + z1), new Vec3(fx, y + y1, z + z1)
                    };
                }
                case WEST -> {
                    double fx = x + Math.min(maxX, minX + 0.005);
                    yield new Vec3[]{
                        new Vec3(fx, y + y0, z + z0), new Vec3(fx, y + y1, z + z0),
                        new Vec3(fx, y + y0, z + z1), new Vec3(fx, y + y1, z + z1)
                    };
                }
                case SOUTH -> {
                    double fz = z + Math.max(minZ, maxZ - 0.005);
                    yield new Vec3[]{
                        new Vec3(x + x0, y + y0, fz), new Vec3(x + x1, y + y0, fz),
                        new Vec3(x + x0, y + y1, fz), new Vec3(x + x1, y + y1, fz)
                    };
                }
                case NORTH -> {
                    double fz = z + Math.min(maxZ, minZ + 0.005);
                    yield new Vec3[]{
                        new Vec3(x + x0, y + y0, fz), new Vec3(x + x1, y + y0, fz),
                        new Vec3(x + x0, y + y1, fz), new Vec3(x + x1, y + y1, fz)
                    };
                }
            };
            for (Vec3 cornerAim : corners) {
                if (probeBlockFaceAim(level, player, eye, cornerAim, target, st, false, maxLavaHops)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static Vec3 blockFaceCenter(
            int x, int y, int z,
            double minX, double maxX, double minY, double maxY, double minZ, double maxZ,
            double cx, double cy, double cz, Direction dir) {
        return switch (dir) {
            case UP -> new Vec3(x + cx, y + Math.max(minY, maxY - 0.005), z + cz);
            case DOWN -> new Vec3(x + cx, y + Math.min(maxY, minY + 0.005), z + cz);
            case EAST -> new Vec3(x + Math.max(minX, maxX - 0.005), y + cy, z + cz);
            case WEST -> new Vec3(x + Math.min(maxX, minX + 0.005), y + cy, z + cz);
            case SOUTH -> new Vec3(x + cx, y + cy, z + Math.max(minZ, maxZ - 0.005));
            case NORTH -> new Vec3(x + cx, y + cy, z + Math.min(maxZ, minZ + 0.005));
        };
    }

    private static boolean probeBlockFaceAim(
            Level level, Player player, Vec3 eye, Vec3 aim, BlockPos target, BlockState targetState,
            boolean allowTransparentThrough, int maxLavaHops) {
        BlockHitResult hit = level.clip(new ClipContext(
                eye, aim, ClipContext.Block.VISUAL, ClipContext.Fluid.NONE, player));
        if (hit.getType() == HitResult.Type.MISS || hit.getBlockPos().equals(target)) {
            return !hasOpaqueLavaBetween(level, player, eye, aim, target, maxLavaHops);
        }
        if (allowTransparentThrough && isTransparentOrOpenFace(level, target, targetState)
                && hit.getLocation().distanceToSqr(eye) >= aim.distanceToSqr(eye) - 0.09) {
            return !hasOpaqueLavaBetween(level, player, eye, aim, target, maxLavaHops);
        }
        return false;
    }

    private static boolean isNotableBlockKey(String key, Block block) {
        if (block == Blocks.LAVA || block == Blocks.NETHER_PORTAL || block == Blocks.CRAFTING_TABLE) {
            return true;
        }
        return key.endsWith("_ore")
                || key.contains("ancient_debris")
                || key.contains("chest")
                || key.contains("furnace")
                || key.contains("anvil")
                || key.contains("bed");
    }

    private static JsonObject summarizeInventory(Player player) {
        Map<String, Integer> counts = new LinkedHashMap<>();
        for (int i = 0; i < player.getInventory().getContainerSize(); i++) {
            ItemStack st = player.getInventory().getItem(i);
            if (st.isEmpty()) continue;
            String id = BuiltInRegistries.ITEM.getKey(st.getItem()).toString();
            counts.merge(id, st.getCount(), Integer::sum);
        }
        JsonObject obj = new JsonObject();
        for (Map.Entry<String, Integer> entry : counts.entrySet()) {
            obj.addProperty(entry.getKey(), entry.getValue());
        }
        return obj;
    }

    private static String itemSummary(ItemStack stack) {
        if (stack == null || stack.isEmpty()) return "empty";
        String id = BuiltInRegistries.ITEM.getKey(stack.getItem()).toString();
        return stack.getCount() > 1 ? id + " x" + stack.getCount() : id;
    }

    private static JsonObject posJson(Vec3 v) {
        JsonObject o = new JsonObject();
        o.addProperty("x", round1(v.x));
        o.addProperty("y", round1(v.y));
        o.addProperty("z", round1(v.z));
        return o;
    }

    private static JsonObject blockPosJson(BlockPos p) {
        JsonObject o = new JsonObject();
        o.addProperty("x", p.getX());
        o.addProperty("y", p.getY());
        o.addProperty("z", p.getZ());
        return o;
    }

    private static double round1(double val) {
        return Math.round(val * 10.0) / 10.0;
    }
}
