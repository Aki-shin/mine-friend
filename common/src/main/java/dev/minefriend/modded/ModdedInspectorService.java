package dev.minefriend.modded;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.serialization.JsonOps;
import dev.minefriend.MineFriendRuntime;
import dev.minefriend.client.ClientBridge;
import dev.minefriend.mixin.AbstractContainerMenuAccessor;
import dev.minefriend.server.CompanionServerPlayer;
import dev.minefriend.world.WorldSnapshotService;
import dev.minefriend.world.WorldSoundTracker;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.component.DataComponentPatch;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.ClickType;
import net.minecraft.world.inventory.DataSlot;
import net.minecraft.world.inventory.InventoryMenu;
import net.minecraft.world.inventory.MerchantMenu;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.GameMasterBlockItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.SpawnEggItem;
import net.minecraft.world.item.trading.MerchantOffer;
import net.minecraft.world.item.trading.MerchantOffers;
import net.minecraft.world.item.crafting.Ingredient;
import net.minecraft.world.item.crafting.Recipe;
import net.minecraft.world.item.crafting.RecipeHolder;
import net.minecraft.world.item.crafting.RecipeManager;
import net.minecraft.world.item.crafting.RecipeSerializer;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.pattern.BlockInWorld;
import net.minecraft.world.level.block.state.properties.Property;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

public final class ModdedInspectorService {

    private ModdedInspectorService() {}

    @SuppressWarnings({"unchecked", "rawtypes"})
    public static String tryEncodeRecipeCodec(Level level, Recipe<?> recipe, int maxChars) {
        if (level == null || recipe == null) return "";
        try {
            RecipeSerializer rawSer = recipe.getSerializer();
            var ops = level.registryAccess().createSerializationContext(JsonOps.INSTANCE);
            JsonElement encoded = ((RecipeSerializer<Recipe<?>>) rawSer)
                    .codec()
                    .codec()
                    .encodeStart(ops, recipe)
                    .result()
                    .orElse(null);
            if (encoded == null) return "";
            String raw = encoded.toString();
            if (maxChars > 0 && raw.length() > maxChars) {
                return raw.substring(0, maxChars) + "...(truncated)";
            }
            return raw;
        } catch (Throwable ignored) {
            return "";
        }
    }

    public static JsonObject inspectBlock(Level level, Player self, Player friend, String source, BlockPos explicitPos) {
        return inspectBlock(level, self, friend, source, explicitPos, false);
    }

    public static JsonObject inspectBlock(
            Level level,
            Player self,
            Player friend,
            String source,
            BlockPos explicitPos,
            boolean includeFluids
    ) {
        if (level == null || self == null) {
            throw new IllegalStateException("Bot is not in a world.");
        }

        BlockPos pos = explicitPos;
        JsonObject fluidHitHint = null;
        if (pos == null) {
            Player observer;
            if ("friend_look".equalsIgnoreCase(source)) {
                if (friend == null || !dev.minefriend.world.WorldSnapshotService.isFriendVisible(level, self, friend)) {
                    JsonObject hidden = new JsonObject();
                    hidden.addProperty("found", false);
                    hidden.addProperty("reason", "Friend is not visible (different dimension, >48m, invisible/spectator, or occluded)");
                    return hidden;
                }
                observer = friend;
            } else {
                observer = self;
            }
            Vec3 eye = observer.getEyePosition();
            Vec3 end = eye.add(observer.getViewVector(1.0f).scale(32.0));
            BlockHitResult hit = level.clip(new ClipContext(
                    eye, end, ClipContext.Block.OUTLINE,
                    includeFluids ? ClipContext.Fluid.ANY : ClipContext.Fluid.NONE, observer));
            if (!includeFluids) {
                BlockHitResult fHit = level.clip(new ClipContext(
                        eye, end, ClipContext.Block.OUTLINE, ClipContext.Fluid.ANY, observer));
                if (fHit.getType() == HitResult.Type.BLOCK) {
                    BlockPos fp = fHit.getBlockPos();
                    FluidState fsHit = level.isLoaded(fp) ? level.getFluidState(fp) : null;
                    boolean closerThanSolid = hit.getType() != HitResult.Type.BLOCK
                            || fHit.getLocation().distanceToSqr(eye) < hit.getLocation().distanceToSqr(eye) - 1e-4;
                    if (fsHit != null && !fsHit.isEmpty() && closerThanSolid) {
                        fluidHitHint = new JsonObject();
                        JsonObject fPosObj = new JsonObject();
                        fPosObj.addProperty("x", fp.getX());
                        fPosObj.addProperty("y", fp.getY());
                        fPosObj.addProperty("z", fp.getZ());
                        fluidHitHint.add("pos", fPosObj);
                        fluidHitHint.addProperty("id", BuiltInRegistries.FLUID.getKey(fsHit.getType()).toString());
                        fluidHitHint.addProperty("source", fsHit.isSource());
                    }
                }
            }
            if (hit.getType() != HitResult.Type.BLOCK) {
                JsonObject miss = new JsonObject();
                miss.addProperty("found", false);
                miss.addProperty("reason", "Observer is not looking at a block within 32m");
                if (fluidHitHint != null) {
                    miss.add("fluid_hit", fluidHitHint);
                }
                return miss;
            }
            pos = hit.getBlockPos();
        }

        if (!level.isLoaded(pos)) {
            JsonObject unloaded = new JsonObject();
            unloaded.addProperty("found", false);
            unloaded.addProperty("reason", "Target chunk is not loaded");
            return unloaded;
        }
        if (explicitPos != null) {
            double maxDist = dev.minefriend.world.PerceptionPolicy.MAX_INSPECT_RADIUS;
            double distSq = self.getEyePosition().distanceToSqr(Vec3.atCenterOf(pos));
            if (distSq > maxDist * maxDist) {
                JsonObject far = new JsonObject();
                far.addProperty("found", false);
                far.addProperty("reason", "Target coordinates are farther than 16m");
                return far;
            }
            if (!dev.minefriend.world.PerceptionPolicy.canInspectBlock(self, pos) && !isBlockExposed(level, pos)) {
                JsonObject buried = new JsonObject();
                buried.addProperty("found", false);
                buried.addProperty("reason", "Target block is buried/not exposed beyond 8m");
                return buried;
            }
        }

        BlockState state = level.getBlockState(pos);
        JsonObject out = new JsonObject();
        out.addProperty("found", true);
        JsonObject pObj = new JsonObject();
        pObj.addProperty("x", pos.getX());
        pObj.addProperty("y", pos.getY());
        pObj.addProperty("z", pos.getZ());
        out.add("pos", pObj);

        float hardness = state.getDestroySpeed(level, pos);
        out.addProperty("block_id", BuiltInRegistries.BLOCK.getKey(state.getBlock()).toString());
        out.addProperty("display_name", state.getBlock().getName().getString());
        out.addProperty("destroy_speed", hardness);
        out.addProperty("can_be_replaced", state.canBeReplaced());
        out.addProperty("is_full_solid", state.isCollisionShapeFullBlock(level, pos));
        out.addProperty("requires_correct_tool", state.requiresCorrectToolForDrops());
        out.addProperty("has_block_entity", state.hasBlockEntity());

        FluidState fs = state.getFluidState();
        JsonObject fluidObj = new JsonObject();
        if (fs.isEmpty()) {
            fluidObj.addProperty("id", "minecraft:empty");
            fluidObj.addProperty("empty", true);
            fluidObj.addProperty("source", false);
            fluidObj.addProperty("level", 0);
            fluidObj.addProperty("amount", 0);
            fluidObj.addProperty("is_water", false);
            fluidObj.addProperty("is_lava", false);
        } else {
            String fid = BuiltInRegistries.FLUID.getKey(fs.getType()).toString();
            int amt = fs.getAmount();
            int lvl = fs.isSource() ? 0 : Math.max(0, 8 - amt);
            fluidObj.addProperty("id", fid);
            fluidObj.addProperty("empty", false);
            fluidObj.addProperty("source", fs.isSource());
            fluidObj.addProperty("level", lvl);
            fluidObj.addProperty("amount", amt);
            fluidObj.addProperty("is_water", fs.is(FluidTags.WATER));
            fluidObj.addProperty("is_lava", fs.is(FluidTags.LAVA));
        }
        out.add("fluid_state", fluidObj);
        if (fluidHitHint != null) {
            out.add("fluid_hit", fluidHitHint);
        }

        boolean isCreativeInstabuild = self.isCreative() && self.getAbilities().instabuild;
        boolean adventureMode = !self.getAbilities().mayBuild && !self.isCreative();
        boolean canHarvest = !self.isSpectator() && !state.isAir()
                && !isCreativeInstabuild && !adventureMode
                && hardness >= 0.0f && !state.requiresCorrectToolForDrops();
        int bestSlot = -1;
        String bestToolId = "";
        float bestSpeed = 1.0f;
        for (int i = 0; i < 36; i++) {
            ItemStack st = self.getInventory().getItem(i);
            if (isCreativeInstabuild) {
                if (st.isEmpty() || st.getItem().canAttackBlock(state, level, pos, self)) {
                    canHarvest = true;
                }
                if (st.isEmpty()) continue;
            } else {
                if (st.isEmpty()) continue;
                if (st.isDamageableItem() && (st.getMaxDamage() - st.getDamageValue()) <= 1) continue;
                if (!self.isSpectator() && !state.isAir() && hardness >= 0.0f) {
                    boolean advOk = !adventureMode || st.canBreakBlockInAdventureMode(new BlockInWorld(level, pos, false));
                    if (advOk && (!state.requiresCorrectToolForDrops() || st.isCorrectToolForDrops(state))) {
                        canHarvest = true;
                    }
                }
            }
            float spd = st.getDestroySpeed(state);
            if (spd > bestSpeed) {
                bestSpeed = spd;
                bestSlot = i;
                bestToolId = BuiltInRegistries.ITEM.getKey(st.getItem()).toString();
            }
        }
        out.addProperty("can_harvest_with_inventory", canHarvest);
        if (bestSlot >= 0) {
            JsonObject btObj = new JsonObject();
            btObj.addProperty("slot", bestSlot);
            btObj.addProperty("item_id", bestToolId);
            btObj.addProperty("destroy_speed", bestSpeed);
            out.add("best_tool", btObj);
        }

        out.add("block_state_properties", readBlockStateProperties(state));

        JsonArray tags = new JsonArray();
        state.getTags().limit(32).forEach(t -> tags.add("#" + t.location()));
        out.add("tags", tags);

        JsonObject beObj = readBlockEntitySummary(level, pos, 2400, false);
        if (beObj != null) {
            out.add("block_entity", beObj);
        }
        PlatformCapabilitiesBridge capBridge = PlatformCapabilitiesBridge.get();
        double capDistSq = self.distanceToSqr(Vec3.atCenterOf(pos));
        if (capBridge != null && capDistSq <= 256.0 && (capDistSq <= 64.0 || isBlockExposed(level, pos))) {
            JsonObject caps = capBridge.inspectBlockCapabilities(level, pos);
            if (caps != null && !caps.isEmpty()) {
                out.add("capabilities", caps);
            }
        }
        return out;
    }

    private static boolean isBlockExposed(Level level, BlockPos pos) {
        return dev.minefriend.world.PerceptionPolicy.hasExposedFaceLoaded(level, pos);
    }

    public static JsonObject inspectOpenContainer(Player player, String screenTitle) {
        if (player == null) {
            throw new IllegalStateException("Bot is not in a world.");
        }
        AbstractContainerMenu menu = player.containerMenu;
        JsonObject out = new JsonObject();
        out.addProperty("container_id", menu.containerId);
        out.addProperty("menu_class", menu.getClass().getName());
        String menuTypeId = "minecraft:inventory";
        if (menu != player.inventoryMenu && !(menu instanceof InventoryMenu)) {
            try {
                var mt = menu.getType();
                var key = BuiltInRegistries.MENU.getKey(mt);
                if (key != null) menuTypeId = key.toString();
            } catch (Throwable ignored) {
                menuTypeId = "unknown";
            }
        }
        out.addProperty("menu_type", menuTypeId);
        out.addProperty("screen_title", screenTitle != null ? screenTitle : "Inventory");
        out.addProperty("total_slots", menu.slots.size());
        out.addProperty("carried_item", itemSummary(menu.getCarried()));

        JsonArray dataSlotsArr = new JsonArray();
        try {
            List<DataSlot> dsList = ((AbstractContainerMenuAccessor) menu).minefriend$getDataSlots();
            if (dsList != null) {
                for (DataSlot ds : dsList) {
                    dataSlotsArr.add(ds.get());
                }
            }
        } catch (Throwable ignored) {
        }
        out.add("data_slots", dataSlotsArr);

        int playerSlotStart = -1;
        List<ItemStack> sampleItems = collectDistinctInventorySamples(player, 16);

        JsonArray nonEmptySlots = new JsonArray();
        JsonArray containerSlots = new JsonArray();

        for (int i = 0; i < menu.slots.size(); i++) {
            Slot slot = menu.slots.get(i);
            ItemStack st = slot.getItem();
            boolean isPlayerInv = slot.container instanceof Inventory;
            if (isPlayerInv && playerSlotStart < 0) {
                playerSlotStart = i;
            }

            if (!st.isEmpty()) {
                nonEmptySlots.add(buildOccupiedSlotJson(player.level(), i, st));
            }

            if (!isPlayerInv) {
                JsonObject cs = new JsonObject();
                cs.addProperty("slot", i);
                int maxStackSize = 64;
                try { maxStackSize = slot.getMaxStackSize(); } catch (Throwable ignored) {}
                cs.addProperty("max_stack_size", maxStackSize);
                boolean slotActive = true;
                boolean slotFake = false;
                try { slotActive = slot.isActive(); } catch (Throwable ignored) {}
                try { slotFake = slot.isFake(); } catch (Throwable ignored) {}
                cs.addProperty("active", slotActive);
                cs.addProperty("fake", slotFake);
                cs.addProperty("x", slot.x);
                cs.addProperty("y", slot.y);
                cs.addProperty("container_slot", slot.getContainerSlot());
                cs.addProperty("slot_class", safeSlotClassName(slot));
                boolean mayPickup = false;
                try { mayPickup = slot.mayPickup(player); } catch (Throwable ignored) {}
                cs.addProperty("may_pickup", mayPickup);
                if (!st.isEmpty()) {
                    cs.add("item", buildSlotItemJson(player.level(), st));
                }
                if (!sampleItems.isEmpty()) {
                    int passCount = 0;
                    List<String> accepted = new ArrayList<>();
                    for (ItemStack sample : sampleItems) {
                        boolean ok = false;
                        try {
                            ok = slot.mayPlace(sample);
                        } catch (Exception ignored) {
                        }
                        if (ok) {
                            passCount++;
                            accepted.add(BuiltInRegistries.ITEM.getKey(sample.getItem()).toString());
                        }
                    }
                    if (passCount == sampleItems.size() && sampleItems.size() >= 2) {
                        cs.addProperty("accepts_policy", "any_tested");
                    } else if (passCount == 0) {
                        cs.addProperty("accepts_policy", "none_tested");
                    } else {
                        cs.addProperty("accepts_policy", "filtered");
                        JsonArray accArr = new JsonArray();
                        for (String id : accepted) accArr.add(id);
                        cs.add("accepts_from_inventory", accArr);
                    }
                }
                containerSlots.add(cs);
            }
        }
        out.addProperty("player_slot_start", playerSlotStart);
        out.add("occupied_slots", nonEmptySlots);
        out.add("container_slots", containerSlots);
        if (menu instanceof MerchantMenu mm) {
            MerchantOffers offers = mm.getOffers();
            if (offers != null) {
                JsonArray offersArr = new JsonArray();
                for (int idx = 0; idx < offers.size(); idx++) {
                    MerchantOffer offer = offers.get(idx);
                    if (offer == null) continue;
                    JsonObject oo = new JsonObject();
                    oo.addProperty("index", idx);
                    ItemStack costA = offer.getCostA();
                    oo.addProperty("cost_a", itemSummary(costA));
                    if (costA != null && !costA.isEmpty()) {
                        oo.addProperty("cost_a_name", costA.getHoverName().getString());
                        String caComp = serializeNonEmptyComponentsJson(player.level(), costA, 512);
                        if (!"{}".equals(caComp)) oo.addProperty("cost_a_components", caComp);
                    }
                    ItemStack costB = offer.getCostB();
                    if (costB != null && !costB.isEmpty()) {
                        oo.addProperty("cost_b", itemSummary(costB));
                        oo.addProperty("cost_b_name", costB.getHoverName().getString());
                        String cbComp = serializeNonEmptyComponentsJson(player.level(), costB, 512);
                        if (!"{}".equals(cbComp)) oo.addProperty("cost_b_components", cbComp);
                    }
                    ItemStack resStack = offer.getResult();
                    oo.addProperty("result", itemSummary(resStack));
                    if (resStack != null && !resStack.isEmpty()) {
                        oo.addProperty("result_name", resStack.getHoverName().getString());
                        String rComp = serializeNonEmptyComponentsJson(player.level(), resStack, 512);
                        if (!"{}".equals(rComp)) oo.addProperty("result_components", rComp);
                    }
                    oo.addProperty("uses", offer.getUses());
                    oo.addProperty("max_uses", offer.getMaxUses());
                    oo.addProperty("out_of_stock", offer.isOutOfStock());
                    oo.addProperty("xp", offer.getXp());
                    oo.addProperty("special_price_diff", offer.getSpecialPriceDiff());
                    offersArr.add(oo);
                }
                out.add("merchant_offers", offersArr);
            }
        }
        return out;
    }

    public static void performContainerClick(Player player, boolean serverSide, int slotIndex, int mouseButton, String clickMode) {
        if (player == null) {
            throw new IllegalStateException("Bot is not in a world.");
        }
        AbstractContainerMenu menu = player.containerMenu;
        if (slotIndex < 0 || slotIndex >= menu.slots.size()) {
            throw new IllegalArgumentException("Slot index out of range (0.." + (menu.slots.size() - 1) + ")");
        }
        ClickType type = switch (clickMode == null ? "pickup" : clickMode.toLowerCase(Locale.ROOT)) {
            case "quick_move", "shift_click" -> ClickType.QUICK_MOVE;
            case "swap" -> ClickType.SWAP;
            case "throw" -> ClickType.THROW;
            case "pickup_all" -> ClickType.PICKUP_ALL;
            case "clone" -> ClickType.CLONE;
            case "quick_craft" -> ClickType.QUICK_CRAFT;
            default -> ClickType.PICKUP;
        };
        if (serverSide) {
            menu.clicked(slotIndex, mouseButton, type, player);
            menu.broadcastChanges();
        } else {
            ClientBridge cb = MineFriendRuntime.getInstance().getClientBridge();
            if (cb != null) {
                cb.clickContainerSlot(player, slotIndex, mouseButton, type);
            }
        }
    }

    public static JsonObject clickContainerSlot(Player player, boolean serverSide, int slotIndex, int mouseButton, String clickMode) {
        performContainerClick(player, serverSide, slotIndex, mouseButton, clickMode);
        return inspectOpenContainer(player, null);
    }

    public static JsonObject searchRecipes(Level level, RecipeManager recipeManager, String query, int maxResults) {
        return searchRecipes(level, recipeManager, query, "produces", "", maxResults);
    }

    public static JsonObject searchRecipes(
            Level level,
            RecipeManager recipeManager,
            String query,
            String mode,
            String recipeTypeFilter,
            int maxResults
    ) {
        if (level == null || recipeManager == null) {
            throw new IllegalStateException("Bot is not in a world.");
        }
        String needle = (query == null ? "" : query.trim().toLowerCase(Locale.ROOT));
        String mcNeedle = needle.isEmpty() || needle.contains(":") ? needle : ("minecraft:" + needle);
        String effMode = (mode == null || mode.isBlank()) ? "produces" : mode.trim().toLowerCase(Locale.ROOT);
        String typeNeedle = (recipeTypeFilter == null ? "" : recipeTypeFilter.trim().toLowerCase(Locale.ROOT));
        int limit = Math.max(1, Math.min(48, maxResults <= 0 ? 20 : maxResults));

        List<JsonObject> exactMatches = new ArrayList<>();
        List<JsonObject> nameMatches = new ArrayList<>();
        List<JsonObject> substringMatches = new ArrayList<>();
        for (RecipeHolder<?> holder : recipeManager.getRecipes()) {
            if (exactMatches.size() >= limit) break;

            Recipe<?> recipe = holder.value();
            var typeKey = BuiltInRegistries.RECIPE_TYPE.getKey(recipe.getType());
            String typeStr = typeKey != null ? typeKey.toString() : recipe.getClass().getSimpleName();
            if (!typeNeedle.isEmpty() && !typeStr.toLowerCase(Locale.ROOT).contains(typeNeedle)) {
                continue;
            }
            var serKey = BuiltInRegistries.RECIPE_SERIALIZER.getKey(recipe.getSerializer());
            boolean isVanillaSerializer = serKey != null && "minecraft".equals(serKey.getNamespace());

            ItemStack result = ItemStack.EMPTY;
            try {
                result = recipe.getResultItem(level.registryAccess());
            } catch (Exception ignored) {
            }

            String recipeId = holder.id().toString();
            String recipeIdLower = recipeId.toLowerCase(Locale.ROOT);
            String resultId = result.isEmpty() ? "" : BuiltInRegistries.ITEM.getKey(result.getItem()).toString();
            String resultIdLower = resultId.toLowerCase(Locale.ROOT);
            String resultName = result.isEmpty() ? "" : result.getHoverName().getString().toLowerCase(Locale.ROOT);
            String outputComponents = result.isEmpty() ? "{}" : serializeNonEmptyComponentsJson(level, result, 512);
            boolean hasOutputComponents = !"{}".equals(outputComponents);

            JsonArray ingArr = new JsonArray();
            List<String> flatIngredientIds = new ArrayList<>();
            List<String> flatIngredientComponents = new ArrayList<>();
            boolean anyIngHasComponents = false;
            try {
                for (Ingredient ing : recipe.getIngredients()) {
                    if (ing.isEmpty()) continue;
                    ItemStack[] opts = ing.getItems();
                    if (opts.length == 0) continue;
                    int totalOpts = opts.length;
                    StringBuilder sb = new StringBuilder();
                    int displayIdx = 0;
                    for (int i = 0; i < totalOpts; i++) {
                        if (opts[i].isEmpty()) continue;
                        String oid = BuiltInRegistries.ITEM.getKey(opts[i].getItem()).toString();
                        flatIngredientIds.add(oid.toLowerCase(Locale.ROOT));
                        String iComp = serializeNonEmptyComponentsJson(level, opts[i], 256);
                        if (!"{}".equals(iComp)) {
                            anyIngHasComponents = true;
                            flatIngredientComponents.add(iComp.toLowerCase(Locale.ROOT));
                        }
                        if (displayIdx < 6) {
                            if (displayIdx > 0) sb.append(" | ");
                            sb.append(oid);
                            if (!"{}".equals(iComp)) {
                                sb.append(iComp);
                            }
                        }
                        displayIdx++;
                    }
                    if (displayIdx > 6) sb.append(" (+").append(displayIdx - 6).append(")");
                    ingArr.add(sb.toString());
                }
            } catch (Exception ignored) {
            }

            boolean isVanillaType = typeStr.startsWith("minecraft:");
            boolean needsCodecMetadata = ingArr.isEmpty() || !isVanillaType || !isVanillaSerializer || hasOutputComponents || anyIngHasComponents;
            String rawCodecJson = "";

            boolean matched;
            boolean ingExact = false;
            boolean ingTailMatch = false;
            if (needle.isEmpty()) {
                matched = true;
            } else if ("uses".equals(effMode)) {
                boolean ingHit = false;
                for (String oid : flatIngredientIds) {
                    if (oid.equals(needle) || oid.equals(mcNeedle)) {
                        ingHit = true;
                        ingExact = true;
                        break;
                    }
                    if (oid.endsWith(":" + needle)) {
                        ingHit = true;
                        ingTailMatch = true;
                    } else if (oid.contains(needle)) {
                        ingHit = true;
                    }
                }
                if (!ingHit) {
                    for (String ic : flatIngredientComponents) {
                        if (ic.contains(needle)) {
                            ingHit = true;
                            break;
                        }
                    }
                }
                if (!ingHit && needsCodecMetadata) {
                    rawCodecJson = tryEncodeRecipeCodec(level, recipe, 0);
                    ingHit = !rawCodecJson.isEmpty() && rawCodecJson.toLowerCase(Locale.ROOT).contains(needle);
                }
                matched = ingHit;
            } else if ("all".equals(effMode)) {
                boolean headHit = recipeIdLower.contains(needle)
                        || resultIdLower.contains(needle)
                        || resultName.contains(needle)
                        || (hasOutputComponents && outputComponents.toLowerCase(Locale.ROOT).contains(needle));
                boolean ingHit = false;
                for (String oid : flatIngredientIds) {
                    if (oid.equals(needle) || oid.equals(mcNeedle)) {
                        ingHit = true;
                        ingExact = true;
                        break;
                    }
                    if (oid.endsWith(":" + needle)) {
                        ingHit = true;
                        ingTailMatch = true;
                    } else if (oid.contains(needle)) {
                        ingHit = true;
                    }
                }
                matched = headHit || ingHit;
                if (!matched) {
                    for (String ic : flatIngredientComponents) {
                        if (ic.contains(needle)) {
                            matched = true;
                            break;
                        }
                    }
                }
                if (!matched && needsCodecMetadata) {
                    rawCodecJson = tryEncodeRecipeCodec(level, recipe, 0);
                    matched = !rawCodecJson.isEmpty() && rawCodecJson.toLowerCase(Locale.ROOT).contains(needle);
                }
            } else {
                matched = recipeIdLower.contains(needle)
                        || resultIdLower.contains(needle)
                        || resultName.contains(needle)
                        || (hasOutputComponents && outputComponents.toLowerCase(Locale.ROOT).contains(needle));
                if (!matched && result.isEmpty()) {
                    rawCodecJson = tryEncodeRecipeCodec(level, recipe, 0);
                    matched = !rawCodecJson.isEmpty() && rawCodecJson.toLowerCase(Locale.ROOT).contains(needle);
                }
            }
            if (!matched) continue;

            int tier;
            if (needle.isEmpty()) {
                tier = 0;
            } else if (recipeIdLower.equals(needle) || recipeIdLower.equals(mcNeedle)
                    || resultIdLower.equals(needle) || resultIdLower.equals(mcNeedle)
                    || (("uses".equals(effMode) || "all".equals(effMode)) && ingExact)) {
                tier = 0;
            } else if (resultName.equals(needle) || recipeIdLower.endsWith(":" + needle)
                    || resultIdLower.endsWith(":" + needle)
                    || (("uses".equals(effMode) || "all".equals(effMode)) && ingTailMatch)) {
                tier = 1;
            } else {
                tier = 2;
            }

            List<JsonObject> targetBucket = tier == 0 ? exactMatches : (tier == 1 ? nameMatches : substringMatches);
            if (targetBucket.size() >= limit) continue;

            if (rawCodecJson.isEmpty() && (!isVanillaType || !isVanillaSerializer || ingArr.isEmpty() || "uses".equals(effMode) || hasOutputComponents || anyIngHasComponents)) {
                rawCodecJson = tryEncodeRecipeCodec(level, recipe, 0);
            }

            JsonObject rObj = new JsonObject();
            rObj.addProperty("recipe_id", recipeId);
            rObj.addProperty("type", typeStr);
            if (!result.isEmpty()) {
                rObj.addProperty("output", resultId + " x" + result.getCount());
            }
            if (hasOutputComponents) {
                rObj.addProperty("output_components", outputComponents);
            }
            rObj.add("ingredients", ingArr);
            if ((!isVanillaType || !isVanillaSerializer || ingArr.isEmpty() || "uses".equals(effMode) || hasOutputComponents || anyIngHasComponents)
                    && !rawCodecJson.isEmpty()) {
                String trunc = rawCodecJson.length() > 900 ? rawCodecJson.substring(0, 900) + "...(truncated)" : rawCodecJson;
                rObj.addProperty("raw_recipe_json", trunc);
            }
            targetBucket.add(rObj);
        }

        JsonArray matches = new JsonArray();
        for (JsonObject rObj : exactMatches) {
            if (matches.size() >= limit) break;
            matches.add(rObj);
        }
        for (JsonObject rObj : nameMatches) {
            if (matches.size() >= limit) break;
            matches.add(rObj);
        }
        for (JsonObject rObj : substringMatches) {
            if (matches.size() >= limit) break;
            matches.add(rObj);
        }

        JsonObject out = new JsonObject();
        out.addProperty("query", query);
        out.addProperty("mode", effMode);
        if (!typeNeedle.isEmpty()) out.addProperty("recipe_type", recipeTypeFilter);
        out.addProperty("count", matches.size());
        out.add("recipes", matches);
        return out;
    }

    public static JsonObject listRecipeTypes(RecipeManager recipeManager) {
        if (recipeManager == null) {
            throw new IllegalStateException("RecipeManager is unavailable.");
        }
        Map<String, Integer> counts = new HashMap<>();
        int total = 0;
        for (RecipeHolder<?> holder : recipeManager.getRecipes()) {
            total++;
            var key = BuiltInRegistries.RECIPE_TYPE.getKey(holder.value().getType());
            String typeStr = key != null ? key.toString() : holder.value().getClass().getSimpleName();
            counts.merge(typeStr, 1, Integer::sum);
        }
        List<Map.Entry<String, Integer>> sorted = new ArrayList<>(counts.entrySet());
        sorted.sort((a, b) -> Integer.compare(b.getValue(), a.getValue()));

        JsonArray arr = new JsonArray();
        for (Map.Entry<String, Integer> e : sorted) {
            JsonObject o = new JsonObject();
            o.addProperty("type", e.getKey());
            o.addProperty("count", e.getValue());
            arr.add(o);
        }
        JsonObject out = new JsonObject();
        out.addProperty("total_recipes", total);
        out.add("recipe_types", arr);
        return out;
    }

    public static JsonObject searchItems(
            Level level,
            String query,
            String modIdFilter,
            String tagFilter,
            int maxResults
    ) {
        String q = query == null ? "" : query.trim().toLowerCase(Locale.ROOT);
        String modF = modIdFilter == null ? "" : modIdFilter.trim().toLowerCase(Locale.ROOT);
        String tagF = tagFilter == null ? "" : tagFilter.trim().toLowerCase(Locale.ROOT);
        if (tagF.startsWith("#")) tagF = tagF.substring(1);
        int limit = Math.max(1, Math.min(50, maxResults));

        JsonArray results = new JsonArray();
        int totalMatches = 0;
        boolean matchesCapped = false;
        final int maxCountScan = 500;
        for (var entry : BuiltInRegistries.ITEM.entrySet()) {
            var rl = entry.getKey().location();
            Item item = entry.getValue();
            if (item == Items.AIR) continue;
            String id = rl.toString();
            String ns = rl.getNamespace();
            if (!modF.isEmpty() && !ns.equals(modF) && !ns.contains(modF)) continue;

            boolean idMatched = q.isEmpty() || id.toLowerCase(Locale.ROOT).contains(q);
            ItemStack defStack = null;
            String displayName = "";
            if (!idMatched || results.size() < limit) {
                defStack = item.getDefaultInstance();
                try {
                    displayName = defStack.getHoverName().getString();
                } catch (Throwable ignored) {
                }
            }
            if (!q.isEmpty() && !idMatched && !displayName.toLowerCase(Locale.ROOT).contains(q)) {
                continue;
            }
            List<String> tagNames = null;
            if (!tagF.isEmpty()) {
                boolean tagMatched = false;
                tagNames = new ArrayList<>();
                var holder = BuiltInRegistries.ITEM.wrapAsHolder(item);
                var it = holder.tags().iterator();
                while (it.hasNext()) {
                    String tk = it.next().location().toString();
                    if (tk.toLowerCase(Locale.ROOT).contains(tagF)) {
                        tagMatched = true;
                    }
                    if (tagNames.size() < 8) {
                        tagNames.add(tk);
                    }
                }
                if (!tagMatched) continue;
            }
            totalMatches++;
            if (results.size() >= limit) {
                if (totalMatches >= maxCountScan) {
                    matchesCapped = true;
                    break;
                }
                continue;
            }
            if (defStack == null) {
                defStack = item.getDefaultInstance();
            }

            JsonObject o = new JsonObject();
            o.addProperty("id", id);
            o.addProperty("mod", ns);
            if (!displayName.isEmpty()) o.addProperty("name", displayName);
            o.addProperty("is_block", item instanceof BlockItem);
            o.addProperty("max_stack", Math.max(1, defStack.getMaxStackSize()));
            if (item instanceof SpawnEggItem egg) {
                o.addProperty("is_spawn_egg", true);
                var etKey = BuiltInRegistries.ENTITY_TYPE.getKey(egg.getType(defStack));
                if (etKey != null) o.addProperty("spawns_entity", etKey.toString());
            }
            boolean blocked = item instanceof GameMasterBlockItem
                    || item == Items.DEBUG_STICK
                    || item == Items.COMMAND_BLOCK_MINECART;
            if (blocked) o.addProperty("creative_blocked", true);

            if (tagNames == null) {
                tagNames = new ArrayList<>();
                var holder = BuiltInRegistries.ITEM.wrapAsHolder(item);
                var it = holder.tags().iterator();
                while (it.hasNext() && tagNames.size() < 8) {
                    tagNames.add(it.next().location().toString());
                }
            }
            if (!tagNames.isEmpty()) {
                JsonArray ta = new JsonArray();
                for (String t : tagNames) ta.add(t);
                o.add("tags", ta);
            }
            String compJson = serializeNonEmptyComponentsJson(level, defStack, 2048);
            if (!"{}".equals(compJson)) {
                if (compJson.endsWith("...(truncated)")) {
                    o.addProperty("default_components_truncated", true);
                } else {
                    o.addProperty("default_components", compJson);
                }
            }
            results.add(o);
        }

        JsonObject out = new JsonObject();
        out.addProperty("total_matches", totalMatches);
        if (matchesCapped) out.addProperty("total_matches_capped", true);
        out.addProperty("returned", results.size());
        out.add("items", results);
        return out;
    }

    public static JsonObject probeBlockInteraction(
            Level level,
            Player player,
            boolean serverSide,
            BlockPos pos,
            String face,
            String hand
    ) {
        return probeBlockInteraction(level, player, serverSide, pos, face, hand, false);
    }

    public record ProbeBeforeSnapshot(
            JsonObject errorOrNull,
            BlockPos pos,
            InteractionHand hand,
            BlockHitResult hit,
            String beforeBlockId,
            JsonObject beforeProps,
            String beforeNbt,
            String beforeNbtHash,
            String beforeCapabilitiesJson,
            long probeStartMs,
            Map<String, Integer> dropsBefore,
            Map<String, Integer> invBefore,
            String heldBefore,
            String heldComponentsBefore,
            int containerBefore,
            boolean sleepingBefore
    ) {}

    public record EntityProbeBeforeSnapshot(
            JsonObject errorOrNull,
            int entityId,
            String entityType,
            boolean entityAliveBefore,
            Vec3 entityPosBefore,
            double entityHealthBefore,
            String entityNbtHashBefore,
            int botVehicleIdBefore,
            InteractionHand hand,
            long probeStartMs,
            Map<String, Integer> dropsBefore,
            Map<String, Integer> invBefore,
            String heldBefore,
            String heldComponentsBefore,
            int containerBefore
    ) {}

    public static ProbeBeforeSnapshot captureProbeBefore(
            Level level,
            Player player,
            BlockPos pos,
            String face,
            String hand
    ) {
        if (level == null || player == null || pos == null) {
            throw new IllegalStateException("Bot is not in a world.");
        }
        if (!level.isLoaded(pos)) {
            JsonObject fail = new JsonObject();
            fail.addProperty("ok", false);
            fail.addProperty("reason", "chunk_not_loaded");
            return new ProbeBeforeSnapshot(fail, pos, InteractionHand.MAIN_HAND, null, "", new JsonObject(), "", "", "", 0L, Map.of(), Map.of(), "", "{}", -1, false);
        }
        double distSq = pos.distToCenterSqr(player.getEyePosition());
        if (distSq > 5.5 * 5.5) {
            JsonObject fail = new JsonObject();
            fail.addProperty("ok", false);
            fail.addProperty("reason", "out_of_reach");
            fail.addProperty("distance", Math.round(Math.sqrt(distSq) * 100.0) / 100.0);
            return new ProbeBeforeSnapshot(fail, pos, InteractionHand.MAIN_HAND, null, "", new JsonObject(), "", "", "", 0L, Map.of(), Map.of(), "", "{}", -1, false);
        }

        BlockState beforeState = level.getBlockState(pos);
        String beforeBlockId = BuiltInRegistries.BLOCK.getKey(beforeState.getBlock()).toString();
        JsonObject beforeProps = readBlockStateProperties(beforeState);
        JsonObject beforeBe = readBlockEntitySummary(level, pos, 1600);
        String beforeNbt = (beforeBe != null && beforeBe.has("synced_nbt")) ? beforeBe.get("synced_nbt").getAsString() : "";
        String beforeNbtHash = sha256Hex(readFullBlockNbtString(level, pos));
        PlatformCapabilitiesBridge capBridge = PlatformCapabilitiesBridge.get();
        JsonObject capsBefore = capBridge != null ? capBridge.inspectBlockCapabilities(level, pos) : null;
        String beforeCapabilitiesJson = (capsBefore != null && !capsBefore.isEmpty()) ? capsBefore.toString() : "";
        long probeStartMs = System.currentTimeMillis();
        Map<String, Integer> dropsBefore = snapshotNearbyItemEntities(level, pos, 4.0);
        Map<String, Integer> invBefore = snapshotPlayerInventory(player);

        InteractionHand ih = "off".equalsIgnoreCase(hand) ? InteractionHand.OFF_HAND : InteractionHand.MAIN_HAND;
        ItemStack heldStackBefore = player.getItemInHand(ih);
        String heldBefore = itemSummary(heldStackBefore);
        String heldComponentsBefore = serializeNonEmptyComponentsJson(level, heldStackBefore, 512);
        int containerBefore = player.containerMenu != null ? player.containerMenu.containerId : -1;
        boolean sleepingBefore = player.isSleeping();

        Direction dir = Direction.byName(face == null ? "up" : face.trim().toLowerCase(Locale.ROOT));
        if (dir == null) dir = Direction.UP;
        Vec3 hitVec = Vec3.atCenterOf(pos).add(dir.getStepX() * 0.5, dir.getStepY() * 0.5, dir.getStepZ() * 0.5);
        BlockHitResult hit = new BlockHitResult(hitVec, dir, pos, false);

        return new ProbeBeforeSnapshot(
                null, pos, ih, hit, beforeBlockId, beforeProps, beforeNbt, beforeNbtHash,
                beforeCapabilitiesJson, probeStartMs, dropsBefore, invBefore, heldBefore,
                heldComponentsBefore, containerBefore, sleepingBefore
        );
    }

    public static JsonObject finishProbeAfter(
            Level level,
            Player player,
            ProbeBeforeSnapshot before,
            String interactionResultStr,
            boolean sneak,
            String screenTitle
    ) {
        return finishProbeAfter(level, player, before, interactionResultStr, sneak, screenTitle, 0);
    }

    public static JsonObject finishProbeAfter(
            Level level,
            Player player,
            ProbeBeforeSnapshot before,
            String interactionResultStr,
            boolean sneak,
            String screenTitle,
            int afterTicks
    ) {
        if (before.errorOrNull() != null) {
            return before.errorOrNull();
        }
        BlockPos pos = before.pos();
        InteractionHand ih = before.hand();
        BlockState afterState = level.getBlockState(pos);
        String afterBlockId = BuiltInRegistries.BLOCK.getKey(afterState.getBlock()).toString();
        JsonObject afterProps = readBlockStateProperties(afterState);
        JsonObject afterBe = readBlockEntitySummary(level, pos, 1600);
        String afterNbt = (afterBe != null && afterBe.has("synced_nbt")) ? afterBe.get("synced_nbt").getAsString() : "";
        String afterNbtHash = sha256Hex(readFullBlockNbtString(level, pos));

        JsonObject propsDiff = new JsonObject();
        for (String key : afterProps.keySet()) {
            String afterVal = afterProps.get(key).getAsString();
            String beforeVal = before.beforeProps().has(key) ? before.beforeProps().get(key).getAsString() : "";
            if (!afterVal.equals(beforeVal)) {
                JsonObject d = new JsonObject();
                d.addProperty("before", beforeVal);
                d.addProperty("after", afterVal);
                propsDiff.add(key, d);
            }
        }

        ItemStack heldStackAfter = player.getItemInHand(ih);
        String heldAfter = itemSummary(heldStackAfter);
        String heldComponentsAfter = serializeNonEmptyComponentsJson(level, heldStackAfter, 512);
        int containerAfter = player.containerMenu != null ? player.containerMenu.containerId : -1;
        boolean openedContainer = player.containerMenu != null
                && player.containerMenu != player.inventoryMenu
                && containerAfter != before.containerBefore();
        boolean sleepingAfter = player.isSleeping();

        JsonObject out = new JsonObject();
        out.addProperty("ok", true);
        out.addProperty("sneak", sneak);
        if (afterTicks > 0) {
            out.addProperty("after_ticks", afterTicks);
        }
        out.addProperty("interaction_result", interactionResultStr);
        out.addProperty("block_before", before.beforeBlockId());
        out.addProperty("block_after", afterBlockId);
        out.addProperty("block_changed", !before.beforeBlockId().equals(afterBlockId));
        out.add("block_state_diff", propsDiff);
        appendDropsAndInvDiff(level, player, pos, before.dropsBefore(), before.invBefore(), out);
        boolean nbtChanged = !Objects.equals(before.beforeNbtHash(), afterNbtHash)
                || !before.beforeNbt().equals(afterNbt);
        out.addProperty("block_entity_nbt_changed", nbtChanged);
        if (nbtChanged && !afterNbt.isEmpty()) {
            out.addProperty("after_nbt", afterNbt);
        }
        PlatformCapabilitiesBridge capBridge = PlatformCapabilitiesBridge.get();
        JsonObject capsAfter = capBridge != null ? capBridge.inspectBlockCapabilities(level, pos) : null;
        String afterCapsJson = (capsAfter != null && !capsAfter.isEmpty()) ? capsAfter.toString() : "";
        if (!Objects.equals(before.beforeCapabilitiesJson(), afterCapsJson)) {
            out.addProperty("capabilities_changed", true);
            if (!before.beforeCapabilitiesJson().isEmpty()) {
                out.add("capabilities_before", JsonParser.parseString(before.beforeCapabilitiesJson()));
            }
            if (capsAfter != null && !capsAfter.isEmpty()) {
                out.add("capabilities_after", capsAfter);
            }
        }
        appendProbeSounds(level, pos.getX() + 0.5, pos.getY() + 0.5, pos.getZ() + 0.5, before.probeStartMs(), out);
        out.addProperty("held_item_before", before.heldBefore());
        out.addProperty("held_item_after", heldAfter);
        String hcb = before.heldComponentsBefore() != null ? before.heldComponentsBefore() : "{}";
        boolean heldComponentsChanged = !hcb.equals(heldComponentsAfter);
        if (!"{}".equals(hcb) || heldComponentsChanged) {
            out.addProperty("held_components_before", hcb);
        }
        if (!"{}".equals(heldComponentsAfter) || heldComponentsChanged) {
            out.addProperty("held_components_after", heldComponentsAfter);
        }
        out.addProperty("opened_container", openedContainer);
        if (openedContainer) {
            out.add("container_summary", inspectOpenContainer(player, screenTitle));
        }
        out.addProperty("started_sleeping", !before.sleepingBefore() && sleepingAfter);
        return out;
    }

    public static String executeBlockProbeInteract(
            Level level,
            Player player,
            boolean serverSide,
            ProbeBeforeSnapshot before,
            boolean sneak
    ) {
        InteractionHand ih = before.hand();
        BlockHitResult hit = before.hit();
        boolean prevShift = player.isShiftKeyDown();
        try {
            player.setShiftKeyDown(sneak);
            if (serverSide && player instanceof CompanionServerPlayer sp) {
                InteractionResult res = sp.gameMode.useItemOn(sp, sp.serverLevel(), sp.getItemInHand(ih), ih, hit);
                sp.swingBroadcast(ih);
                return res.name();
            } else {
                ClientBridge cb = MineFriendRuntime.getInstance().getClientBridge();
                if (cb == null) {
                    return "CLIENT_BRIDGE_UNAVAILABLE";
                }
                boolean consumed = cb.interactBlockFace(player, ih, hit);
                return consumed ? "CONSUME" : "PASS";
            }
        } finally {
            player.setShiftKeyDown(prevShift);
        }
    }

    public static JsonObject probeBlockInteraction(
            Level level,
            Player player,
            boolean serverSide,
            BlockPos pos,
            String face,
            String hand,
            boolean sneak
    ) {
        ProbeBeforeSnapshot before = captureProbeBefore(level, player, pos, face, hand);
        if (before.errorOrNull() != null) {
            return before.errorOrNull();
        }
        String resStr = executeBlockProbeInteract(level, player, serverSide, before, sneak);
        if ("CLIENT_BRIDGE_UNAVAILABLE".equals(resStr)) {
            JsonObject fail = new JsonObject();
            fail.addProperty("ok", false);
            fail.addProperty("reason", "client_bridge_unavailable");
            return fail;
        }
        return finishProbeAfter(level, player, before, resStr, sneak, null, 0);
    }

    public static EntityProbeBeforeSnapshot captureEntityProbeBefore(
            Level level,
            Player player,
            int entityId,
            String hand
    ) {
        if (level == null || player == null) {
            throw new IllegalStateException("Bot is not in a world.");
        }
        Entity target = level.getEntity(entityId);
        if (target == null || target == player || !target.isAlive() || target.isSpectator()) {
            JsonObject fail = new JsonObject();
            fail.addProperty("ok", false);
            fail.addProperty("reason", "entity_not_found_or_invalid");
            return new EntityProbeBeforeSnapshot(fail, entityId, "", false, Vec3.ZERO, 0.0, "", -1,
                    InteractionHand.MAIN_HAND, 0L, Map.of(), Map.of(), "", "{}", -1);
        }
        double dist = player.distanceTo(target);
        if (dist > 5.0) {
            JsonObject fail = new JsonObject();
            fail.addProperty("ok", false);
            fail.addProperty("reason", "out_of_reach");
            fail.addProperty("distance", Math.round(dist * 100.0) / 100.0);
            return new EntityProbeBeforeSnapshot(fail, entityId, "", false, Vec3.ZERO, 0.0, "", -1,
                    InteractionHand.MAIN_HAND, 0L, Map.of(), Map.of(), "", "{}", -1);
        }

        InteractionHand ih = "off".equalsIgnoreCase(hand) ? InteractionHand.OFF_HAND : InteractionHand.MAIN_HAND;
        String eType = BuiltInRegistries.ENTITY_TYPE.getKey(target.getType()).toString();
        double eHealth = target instanceof LivingEntity le ? le.getHealth() : -1.0;
        String nbtHash = sha256Hex(readEntityNbtString(target));
        int vehId = player.isPassenger() && player.getVehicle() != null ? player.getVehicle().getId() : -1;
        long probeStartMs = System.currentTimeMillis();
        Map<String, Integer> dropsBefore = snapshotNearbyItemEntities(level, target.blockPosition(), 4.0);
        Map<String, Integer> invBefore = snapshotPlayerInventory(player);
        ItemStack heldStack = player.getItemInHand(ih);
        String heldBefore = itemSummary(heldStack);
        String heldCompBefore = serializeNonEmptyComponentsJson(level, heldStack, 512);
        int containerBefore = player.containerMenu != null ? player.containerMenu.containerId : -1;

        return new EntityProbeBeforeSnapshot(
                null, entityId, eType, target.isAlive(), target.position(), eHealth, nbtHash,
                vehId, ih, probeStartMs, dropsBefore, invBefore, heldBefore, heldCompBefore, containerBefore
        );
    }

    public static String executeEntityProbeInteract(
            Level level,
            Player player,
            boolean serverSide,
            EntityProbeBeforeSnapshot before,
            boolean sneak
    ) {
        Entity target = level.getEntity(before.entityId());
        if (target == null || !target.isAlive()) {
            return "MISSING";
        }
        InteractionHand ih = before.hand();
        boolean prevShift = player.isShiftKeyDown();
        try {
            player.setShiftKeyDown(sneak);
            if (serverSide && player instanceof CompanionServerPlayer sp) {
                Vec3 localHit = target.getBoundingBox().getCenter().subtract(target.position());
                InteractionResult res = target.interactAt(sp, localHit, ih);
                if (!res.consumesAction()) {
                    res = sp.interactOn(target, ih);
                }
                sp.swingBroadcast(ih);
                return res.name();
            } else {
                ClientBridge cb = MineFriendRuntime.getInstance().getClientBridge();
                if (cb == null) {
                    return "CLIENT_BRIDGE_UNAVAILABLE";
                }
                boolean consumed = cb.interactEntity(player, target, ih, sneak);
                return consumed ? "CONSUME" : "PASS";
            }
        } finally {
            player.setShiftKeyDown(prevShift);
        }
    }

    public static JsonObject finishEntityProbeAfter(
            Level level,
            Player player,
            EntityProbeBeforeSnapshot before,
            String interactionResultStr,
            boolean sneak,
            String screenTitle,
            int afterTicks
    ) {
        if (before.errorOrNull() != null) {
            return before.errorOrNull();
        }
        Entity target = level.getEntity(before.entityId());
        boolean removed = target == null || target.isRemoved();
        boolean aliveAfter = target != null && target.isAlive();
        double healthAfter = target instanceof LivingEntity le ? le.getHealth() : -1.0;
        String afterNbtHash = target != null ? sha256Hex(readEntityNbtString(target)) : "";
        Vec3 posAfter = target != null ? target.position() : before.entityPosBefore();
        BlockPos dropCenter = BlockPos.containing(posAfter);

        JsonObject out = new JsonObject();
        out.addProperty("ok", true);
        out.addProperty("entity_id", before.entityId());
        out.addProperty("entity_type", before.entityType());
        out.addProperty("sneak", sneak);
        if (afterTicks > 0) {
            out.addProperty("after_ticks", afterTicks);
        }
        out.addProperty("interaction_result", interactionResultStr);
        out.addProperty("entity_alive", aliveAfter);
        out.addProperty("entity_removed", removed);
        if (before.entityHealthBefore() >= 0.0 && healthAfter >= 0.0) {
            double hDelta = Math.round((healthAfter - before.entityHealthBefore()) * 100.0) / 100.0;
            if (Math.abs(hDelta) > 0.001) {
                out.addProperty("entity_health_delta", hDelta);
            }
        }
        double moved = Math.round(posAfter.distanceTo(before.entityPosBefore()) * 100.0) / 100.0;
        out.addProperty("entity_moved_dist", moved);
        out.addProperty("entity_nbt_changed", !Objects.equals(before.entityNbtHashBefore(), afterNbtHash));
        int vehAfter = player.isPassenger() && player.getVehicle() != null ? player.getVehicle().getId() : -1;
        out.addProperty("bot_mounted_entity", vehAfter >= 0 && vehAfter != before.botVehicleIdBefore());

        appendDropsAndInvDiff(level, player, dropCenter, before.dropsBefore(), before.invBefore(), out);
        appendProbeSounds(level, posAfter.x, posAfter.y, posAfter.z, before.probeStartMs(), out);

        ItemStack heldStackAfter = player.getItemInHand(before.hand());
        String heldAfter = itemSummary(heldStackAfter);
        String heldCompAfter = serializeNonEmptyComponentsJson(level, heldStackAfter, 512);
        out.addProperty("held_item_before", before.heldBefore());
        out.addProperty("held_item_after", heldAfter);
        String hcb = before.heldComponentsBefore() != null ? before.heldComponentsBefore() : "{}";
        boolean heldComponentsChanged = !hcb.equals(heldCompAfter);
        if (!"{}".equals(hcb) || heldComponentsChanged) {
            out.addProperty("held_components_before", hcb);
        }
        if (!"{}".equals(heldCompAfter) || heldComponentsChanged) {
            out.addProperty("held_components_after", heldCompAfter);
        }

        int containerAfter = player.containerMenu != null ? player.containerMenu.containerId : -1;
        boolean openedContainer = player.containerMenu != null
                && player.containerMenu != player.inventoryMenu
                && containerAfter != before.containerBefore();
        out.addProperty("opened_container", openedContainer);
        if (openedContainer) {
            out.add("container_summary", inspectOpenContainer(player, screenTitle));
        }
        return out;
    }

    public static JsonObject probeEntityInteraction(
            Level level,
            Player player,
            boolean serverSide,
            int entityId,
            String hand,
            boolean sneak
    ) {
        EntityProbeBeforeSnapshot before = captureEntityProbeBefore(level, player, entityId, hand);
        if (before.errorOrNull() != null) {
            return before.errorOrNull();
        }
        String resStr = executeEntityProbeInteract(level, player, serverSide, before, sneak);
        if ("CLIENT_BRIDGE_UNAVAILABLE".equals(resStr)) {
            JsonObject fail = new JsonObject();
            fail.addProperty("ok", false);
            fail.addProperty("reason", "client_bridge_unavailable");
            return fail;
        }
        return finishEntityProbeAfter(level, player, before, resStr, sneak, null, 0);
    }

    private static void appendDropsAndInvDiff(
            Level level,
            Player player,
            BlockPos centerPos,
            Map<String, Integer> dropsBefore,
            Map<String, Integer> invBefore,
            JsonObject out
    ) {
        Map<String, Integer> dropsAfter = snapshotNearbyItemEntities(level, centerPos, 4.0);
        JsonObject droppedDiff = new JsonObject();
        for (Map.Entry<String, Integer> e : dropsAfter.entrySet()) {
            int delta = e.getValue() - dropsBefore.getOrDefault(e.getKey(), 0);
            if (delta > 0) {
                droppedDiff.addProperty(e.getKey(), delta);
            }
        }
        if (!droppedDiff.isEmpty()) {
            out.add("dropped_items_diff", droppedDiff);
        }

        Map<String, Integer> invAfter = snapshotPlayerInventory(player);
        JsonObject invDiff = new JsonObject();
        LinkedHashSet<String> allInvKeys = new LinkedHashSet<>(invBefore.keySet());
        allInvKeys.addAll(invAfter.keySet());
        for (String key : allInvKeys) {
            int d = invAfter.getOrDefault(key, 0) - invBefore.getOrDefault(key, 0);
            if (d != 0) {
                invDiff.addProperty(key, d);
            }
        }
        if (!invDiff.isEmpty()) {
            out.add("inventory_diff", invDiff);
        }
    }

    private static void appendProbeSounds(Level level, double x, double y, double z, long sinceMs, JsonObject out) {
        if (level == null || sinceMs <= 0L) return;
        long nowMs = System.currentTimeMillis();
        int maxAgeMs = (int) Math.max(250L, Math.min(10_000L, nowMs - sinceMs + 150L));
        List<WorldSoundTracker.RecordedSound> list = WorldSoundTracker.query(
                level.dimension().location().toString(), x, y, z, maxAgeMs, 8.0, 12, nowMs);
        if (list.isEmpty()) return;
        JsonArray arr = new JsonArray();
        for (WorldSoundTracker.RecordedSound r : list) {
            if (r.timestampMs() < sinceMs - 50L) continue;
            JsonObject so = new JsonObject();
            so.addProperty("sound", r.soundId());
            so.addProperty("source", r.source());
            double d = Math.sqrt(Math.pow(r.x() - x, 2) + Math.pow(r.y() - y, 2) + Math.pow(r.z() - z, 2));
            so.addProperty("dist", Math.round(d * 10.0) / 10.0);
            arr.add(so);
        }
        if (!arr.isEmpty()) {
            out.add("sounds_heard", arr);
        }
    }

    private static String readFullBlockNbtString(Level level, BlockPos pos) {
        if (level == null || pos == null) return "";
        BlockEntity be = level.getBlockEntity(pos);
        if (be == null) return "";
        try {
            CompoundTag nbt = !level.isClientSide
                    ? be.saveWithoutMetadata(level.registryAccess())
                    : be.getUpdateTag(level.registryAccess());
            return nbt != null ? nbt.toString() : "";
        } catch (Exception ignored) {
            try {
                CompoundTag tag = be.getUpdateTag(level.registryAccess());
                return tag != null ? tag.toString() : "";
            } catch (Exception ignored2) {
                return "";
            }
        }
    }

    private static String readEntityNbtString(Entity target) {
        if (target == null) return "";
        try {
            CompoundTag tag = new CompoundTag();
            target.saveWithoutId(tag);
            return tag.toString();
        } catch (Exception ignored) {
            return "";
        }
    }

    private static String sha256Hex(String raw) {
        if (raw == null || raw.isEmpty()) return "";
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] dig = md.digest(raw.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(dig);
        } catch (Exception e) {
            return Integer.toHexString(raw.hashCode());
        }
    }

    private static JsonObject readBlockStateProperties(BlockState state) {
        JsonObject props = new JsonObject();
        for (Map.Entry<Property<?>, Comparable<?>> entry : state.getValues().entrySet()) {
            props.addProperty(entry.getKey().getName(), String.valueOf(entry.getValue()));
        }
        return props;
    }

    private static Map<String, Integer> snapshotPlayerInventory(Player player) {
        Map<String, Integer> counts = new LinkedHashMap<>();
        if (player == null) return counts;
        Inventory inv = player.getInventory();
        for (int i = 0; i < inv.getContainerSize(); i++) {
            ItemStack st = inv.getItem(i);
            if (st.isEmpty()) continue;
            String id = BuiltInRegistries.ITEM.getKey(st.getItem()).toString();
            counts.merge(id, st.getCount(), Integer::sum);
        }
        return counts;
    }

    private static Map<String, Integer> snapshotNearbyItemEntities(Level level, BlockPos center, double radius) {
        Map<String, Integer> counts = new LinkedHashMap<>();
        if (level == null || center == null) return counts;
        AABB box = new AABB(center).inflate(radius);
        for (ItemEntity ie : level.getEntitiesOfClass(ItemEntity.class, box)) {
            if (!ie.isAlive()) continue;
            ItemStack st = ie.getItem();
            if (st.isEmpty()) continue;
            String id = BuiltInRegistries.ITEM.getKey(st.getItem()).toString();
            counts.merge(id, Math.max(1, st.getCount()), Integer::sum);
        }
        return counts;
    }

    public static String serializeNonEmptyComponentsJson(Level level, ItemStack st, int maxChars) {
        if (st == null || st.isEmpty()) return "{}";
        DataComponentPatch patch = st.getComponentsPatch();
        if (patch == null || patch.isEmpty()) return "{}";
        int cap = Math.max(64, maxChars);
        String outStr = "";
        if (level != null) {
            try {
                var ops = level.registryAccess().createSerializationContext(JsonOps.INSTANCE);
                var res = DataComponentPatch.CODEC.encodeStart(ops, patch).result();
                if (res.isPresent()) {
                    outStr = res.get().toString();
                }
            } catch (Exception ignored) {
            }
        }
        if (outStr.isEmpty()) {
            outStr = patch.toString();
        }
        if (outStr.length() > cap) {
            return outStr.substring(0, cap) + "...(truncated)";
        }
        return outStr;
    }

    public static JsonObject readBlockEntitySummary(Level level, BlockPos pos, int maxNbtChars) {
        return readBlockEntitySummary(level, pos, maxNbtChars, false);
    }

    public static JsonObject readBlockEntitySummary(Level level, BlockPos pos, int maxNbtChars, boolean includeFullServerNbt) {
        BlockEntity be = level.getBlockEntity(pos);
        if (be == null) return null;
        JsonObject beObj = new JsonObject();
        var beKey = BuiltInRegistries.BLOCK_ENTITY_TYPE.getKey(be.getType());
        beObj.addProperty("type", beKey != null ? beKey.toString() : be.getClass().getName());
        try {
            CompoundTag nbt = includeFullServerNbt
                    ? be.saveWithoutMetadata(level.registryAccess())
                    : be.getUpdateTag(level.registryAccess());
            String nbtStr = nbt.toString();
            if (nbtStr.length() > maxNbtChars) {
                nbtStr = nbtStr.substring(0, maxNbtChars) + "...(truncated)";
            }
            beObj.addProperty("synced_nbt", nbtStr);
        } catch (Exception e) {
            beObj.addProperty("nbt_note", "Unavailable: " + e.getMessage());
        }
        return beObj;
    }

    private static List<ItemStack> collectDistinctInventorySamples(Player player, int maxSamples) {
        List<ItemStack> samples = new ArrayList<>();
        LinkedHashSet<String> seenIds = new LinkedHashSet<>();
        for (int i = 0; i < 36 && samples.size() < maxSamples; i++) {
            ItemStack st = player.getInventory().getItem(i);
            if (st.isEmpty()) continue;
            String id = BuiltInRegistries.ITEM.getKey(st.getItem()).toString();
            if (seenIds.add(id)) {
                samples.add(st);
            }
        }
        return samples;
    }

    private static JsonObject buildOccupiedSlotJson(Level level, int slotIndex, ItemStack st) {
        JsonObject s = buildSlotItemJson(level, st);
        s.addProperty("slot", slotIndex);
        return s;
    }

    private static JsonObject buildSlotItemJson(Level level, ItemStack st) {
        JsonObject s = new JsonObject();
        s.addProperty("item_id", BuiltInRegistries.ITEM.getKey(st.getItem()).toString());
        s.addProperty("count", st.getCount());
        s.addProperty("display_name", st.getHoverName().getString());
        if (st.isDamageableItem()) {
            s.addProperty("damage", st.getDamageValue());
            s.addProperty("max_damage", st.getMaxDamage());
        }
        String compJson = serializeNonEmptyComponentsJson(level, st, 512);
        if (!"{}".equals(compJson)) {
            s.addProperty("components", compJson);
        }
        return s;
    }

    public static String safeSlotClassName(Slot slot) {
        if (slot == null) return "Slot";
        String simple = slot.getClass().getSimpleName();
        if (simple != null && !simple.isEmpty()) {
            return simple;
        }
        String full = slot.getClass().getName();
        int dot = full.lastIndexOf('.');
        String tail = dot >= 0 && dot + 1 < full.length() ? full.substring(dot + 1) : full;
        return (tail == null || tail.isEmpty()) ? "Slot" : tail;
    }

    private static String itemSummary(ItemStack st) {
        if (st == null || st.isEmpty()) return "empty";
        return BuiltInRegistries.ITEM.getKey(st.getItem()) + " x" + st.getCount();
    }
}
