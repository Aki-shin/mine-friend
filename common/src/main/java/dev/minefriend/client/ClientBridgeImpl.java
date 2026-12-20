package dev.minefriend.client;

import com.google.gson.JsonObject;
import dev.minefriend.MineFriendRuntime;
import dev.minefriend.brain.BotHardwareBridge;
import dev.minefriend.brain.JsBrainEngine;
import dev.minefriend.config.MineFriendConfig;
import dev.minefriend.driver.GestureController;
import dev.minefriend.driver.VirtualInputState;
import dev.minefriend.modded.ModdedInspectorService;
import dev.minefriend.world.WorldSnapshotService;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.ConnectScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.multiplayer.resolver.ServerAddress;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.protocol.game.ServerboundPlayerCommandPacket;
import net.minecraft.network.protocol.game.ServerboundRenameItemPacket;
import net.minecraft.network.protocol.game.ServerboundSelectTradePacket;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.AnvilMenu;
import net.minecraft.world.inventory.ClickType;
import net.minecraft.world.inventory.MerchantMenu;
import net.minecraft.world.inventory.RecipeBookMenu;
import net.minecraft.world.item.crafting.CraftingRecipe;
import net.minecraft.world.item.crafting.RecipeHolder;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.EntityHitResult;
import net.minecraft.world.phys.Vec3;

import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Predicate;

/**
 * Client-side implementation of {@link ClientBridge}. Loaded ONLY on Minecraft clients
 * via client mixins / client mod initializers.
 */
public final class ClientBridgeImpl implements ClientBridge {
    private static final ClientBridgeImpl INSTANCE = new ClientBridgeImpl();
    private static final VirtualInputState VIRTUAL_INPUT = new VirtualInputState();
    private static final GestureController GESTURE_CONTROLLER = new GestureController();

    private static volatile BotHardwareBridge clientHardwareBridge;
    private static volatile boolean clientInWorld = false;
    private static boolean wasInStandaloneWorld = false;
    private static float lastClientHealth = -1.0f;

    private ClientBridgeImpl() {}

    public static void ensureRegistered() {
        MineFriendRuntime.getInstance().registerClientBridge(INSTANCE);
    }

    public static VirtualInputState getVirtualInput() {
        return VIRTUAL_INPUT;
    }

    public static void onClientTick(Minecraft mc) {
        clientInWorld = mc != null && mc.player != null && mc.level != null;
        ensureRegistered();
        MineFriendRuntime runtime = MineFriendRuntime.getInstance();
        if (runtime.getConfig() == null) {
            runtime.initializeClientPassive(mc.gameDirectory.toPath());
        }
        MineFriendConfig cfg = runtime.getConfig();

        // Singleplayer / integrated server mode: NEVER hijack the human player's own controls!
        if (mc.hasSingleplayerServer() || runtime.getActiveServer() != null) {
            if (mc.options != null && cfg != null && cfg.isDisablePauseOnLostFocus() && mc.options.pauseOnLostFocus) {
                mc.options.pauseOnLostFocus = false;
            }
            VIRTUAL_INPUT.clearAll();
            wasInStandaloneWorld = false;
            return;
        }

        // Normal human client on multiplayer / Dedicated Server or main menu:
        // NEVER hijack camera/movement/JS brain unless standaloneClientBot is explicitly enabled!
        if (cfg == null || !cfg.isStandaloneClientBot()) {
            VIRTUAL_INPUT.clearAll();
            wasInStandaloneWorld = false;
            return;
        }

        if (cfg.isDisablePauseOnLostFocus() && mc.options != null && mc.options.pauseOnLostFocus) {
            mc.options.pauseOnLostFocus = false;
        }
        if (clientHardwareBridge == null) {
            clientHardwareBridge = new BotHardwareBridge(runtime, null);
        }

        LocalPlayer player = mc.player;
        boolean inWorldNow = (player != null && mc.level != null);
        if (inWorldNow && !wasInStandaloneWorld) {
            wasInStandaloneWorld = true;
            lastClientHealth = player.getHealth();
            clientHardwareBridge.resetAll();
            BotHardwareBridge.invalidateDatapackCaches();
            JsonObject d = new JsonObject();
            d.addProperty("bot_username", mc.getUser().getName());
            d.addProperty("mode", "standalone_client");
            d.addProperty("dimension", mc.level.dimension().location().toString());
            runtime.getEventBus().publish("world_joined", "Joined multiplayer server as " + mc.getUser().getName(), d);
        } else if (!inWorldNow && wasInStandaloneWorld) {
            wasInStandaloneWorld = false;
            lastClientHealth = -1.0f;
            clientHardwareBridge.resetAll();
            BotHardwareBridge.invalidateDatapackCaches();
            runtime.getFriendActionTracker().reset();
            runtime.getEventBus().publish("world_left", "Disconnected from multiplayer server", new JsonObject());
        }

        if (inWorldNow) {
            float hp = player.getHealth();
            if (lastClientHealth > 0.0f && hp < lastClientHealth - 0.5f) {
                float lost = Math.round((lastClientHealth - hp) * 10.0f) / 10.0f;
                JsonObject d = new JsonObject();
                d.addProperty("damage", lost);
                d.addProperty("health_remaining", Math.round(hp * 10.0f) / 10.0f);
                if (hp <= 8.0f || lost >= 4.0f) {
                    runtime.getEventBus().publish("damage_taken", "Took " + lost + " damage (HP: " + hp + ")", d);
                } else {
                    runtime.getEventBus().logActivity("Took " + lost + " damage (HP now " + Math.round(hp * 10.0f) / 10.0f + ")");
                }
            }
            lastClientHealth = hp;

            Player friend = WorldSnapshotService.findFriendPlayer(mc.level, player, cfg);
            runtime.getFriendActionTrackerFor(friend).tick(mc.level, friend);
            JsBrainEngine jb = runtime.getJsBrain();
            if (jb != null) {
                clientHardwareBridge.beginClientTick(player, mc.level, friend);
                jb.tick(clientHardwareBridge);
                clientHardwareBridge.endTick();
            }

            GESTURE_CONTROLLER.tick(player, friend, VIRTUAL_INPUT);
            VIRTUAL_INPUT.tickPlayerRotationAndSprint(player);
        }
    }

    @Override
    public Path getClientGameDir() {
        return Minecraft.getInstance().gameDirectory.toPath();
    }

    @Override
    public void clearVirtualMovement() {
        VIRTUAL_INPUT.releaseMovement();
    }

    @Override
    public void clearAllVirtualInput() {
        VIRTUAL_INPUT.clearAll();
    }

    @Override
    public void setVirtualControls(float forward, float left, boolean jump, boolean sneak, boolean sprint) {
        VIRTUAL_INPUT.setMovement(forward, left, jump, sneak, sprint);
    }

    @Override
    public void setVirtualRotation(float yaw, float pitch, float maxDegPerTick) {
        VIRTUAL_INPUT.setLookAngles(yaw, pitch, maxDegPerTick);
    }

    @Override
    public void lookAtVirtual(Player player, double x, double y, double z, float maxDegPerTick) {
        if (player instanceof LocalPlayer lp) {
            VIRTUAL_INPUT.lookAtPoint(lp, new Vec3(x, y, z), maxDegPerTick);
        }
    }

    @Override
    public void stopDestroyBlock() {
        Minecraft mc = Minecraft.getInstance();
        if (mc.gameMode != null) {
            mc.gameMode.stopDestroyBlock();
        }
    }

    @Override
    public void releaseUse(Player player) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.options != null) {
            mc.options.keyUse.setDown(false);
        }
        if (mc.gameMode != null && player != null && player.isUsingItem()) {
            mc.gameMode.releaseUsingItem(player);
        }
    }

    @Override
    public void startUse(Player player, InteractionHand hand, boolean alreadyHolding) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.options != null) {
            mc.options.keyUse.setDown(true);
        }
        if (!alreadyHolding && mc.gameMode != null && player != null && !player.isUsingItem()) {
            mc.gameMode.useItem(player, hand);
        }
    }

    @Override
    public boolean attackEntity(Player player, Entity target) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.gameMode == null || player == null) return false;
        mc.gameMode.attack(player, target);
        player.swing(InteractionHand.MAIN_HAND);
        return true;
    }

    @Override
    public boolean interactEntity(Player player, Entity target, InteractionHand hand) {
        return interactEntity(player, target, hand, false);
    }

    @Override
    public boolean interactEntity(Player player, Entity target, InteractionHand hand, boolean sneak) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.gameMode == null || player == null || target == null) return false;
        boolean prevShift = player.isShiftKeyDown();
        boolean shiftToggled = prevShift != sneak;
        try {
            if (shiftToggled && player instanceof LocalPlayer lp) {
                lp.setShiftKeyDown(sneak);
                lp.connection.send(new ServerboundPlayerCommandPacket(
                        lp,
                        sneak ? ServerboundPlayerCommandPacket.Action.PRESS_SHIFT_KEY
                              : ServerboundPlayerCommandPacket.Action.RELEASE_SHIFT_KEY));
            }
            Vec3 hitPos = target.getBoundingBox().getCenter();
            var res = mc.gameMode.interactAt(player, target, new EntityHitResult(target, hitPos), hand);
            if (!res.consumesAction()) {
                res = mc.gameMode.interact(player, target, hand);
            }
            player.swing(hand);
            return res.consumesAction();
        } finally {
            if (shiftToggled && player instanceof LocalPlayer lp) {
                lp.setShiftKeyDown(prevShift);
                lp.connection.send(new ServerboundPlayerCommandPacket(
                        lp,
                        prevShift ? ServerboundPlayerCommandPacket.Action.PRESS_SHIFT_KEY
                                  : ServerboundPlayerCommandPacket.Action.RELEASE_SHIFT_KEY));
            }
        }
    }

    @Override
    public boolean mineBlockFace(Player player, Level level, BlockPos bp, Direction dir, boolean newTarget) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.gameMode == null || player == null || level == null) return false;
        if (newTarget) {
            mc.gameMode.startDestroyBlock(bp, dir);
        } else {
            mc.gameMode.continueDestroyBlock(bp, dir);
        }
        player.swing(InteractionHand.MAIN_HAND);
        var after = level.getBlockState(bp);
        return after.isAir() || after.liquid();
    }

    @Override
    public boolean interactBlockFace(Player player, InteractionHand hand, BlockHitResult hit) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.gameMode == null || !(player instanceof LocalPlayer lp)) return false;
        if (lp.isShiftKeyDown()) {
            lp.connection.send(new ServerboundPlayerCommandPacket(lp, ServerboundPlayerCommandPacket.Action.PRESS_SHIFT_KEY));
        }
        try {
            var res = mc.gameMode.useItemOn(lp, hand, hit);
            lp.swing(hand);
            return res.consumesAction();
        } finally {
            if (lp.isShiftKeyDown()) {
                lp.connection.send(new ServerboundPlayerCommandPacket(lp, ServerboundPlayerCommandPacket.Action.RELEASE_SHIFT_KEY));
            }
        }
    }

    @Override
    public boolean dropSelected(Player player, boolean fullStack) {
        if (player instanceof LocalPlayer lp) {
            lp.connection.send(new net.minecraft.network.protocol.game.ServerboundSetCarriedItemPacket(lp.getInventory().selected));
            return lp.drop(fullStack);
        }
        return false;
    }

    @Override
    public boolean swapInventorySlot(Player player, int fromInventorySlot, int toHotbarOrOffhand) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.gameMode == null || player == null || player.containerMenu != player.inventoryMenu) {
            return false;
        }
        int containerSlot;
        if (fromInventorySlot >= 0 && fromInventorySlot < 9) {
            containerSlot = fromInventorySlot + 36;
        } else if (fromInventorySlot >= 9 && fromInventorySlot < 36) {
            containerSlot = fromInventorySlot;
        } else if (fromInventorySlot >= 36 && fromInventorySlot <= 39) {
            containerSlot = 8 - (fromInventorySlot - 36);
        } else if (fromInventorySlot == 40) {
            containerSlot = 45;
        } else {
            return false;
        }
        mc.gameMode.handleInventoryMouseClick(player.inventoryMenu.containerId, containerSlot, toHotbarOrOffhand, ClickType.SWAP, player);
        return true;
    }

    @Override
    public void clickContainerSlot(Player player, int slotIndex, int mouseButton, ClickType clickType) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.gameMode != null && player != null && player.containerMenu != null) {
            mc.gameMode.handleInventoryMouseClick(player.containerMenu.containerId, slotIndex, mouseButton, clickType, player);
        }
    }

    @Override
    public boolean clickMenuButton(Player player, int buttonId) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.gameMode == null || player == null || player.containerMenu == null) return false;
        mc.gameMode.handleInventoryButtonClick(player.containerMenu.containerId, buttonId);
        return true;
    }

    @Override
    public boolean selectMerchantTrade(Player player, int tradeIndex) {
        if (!(player instanceof LocalPlayer lp) || !(lp.containerMenu instanceof MerchantMenu mm)) return false;
        if (tradeIndex < 0 || tradeIndex >= mm.getOffers().size()) return false;
        mm.setSelectionHint(tradeIndex);
        mm.tryMoveItems(tradeIndex);
        lp.connection.send(new ServerboundSelectTradePacket(tradeIndex));
        return true;
    }

    @Override
    public boolean setAnvilItemName(Player player, String name) {
        if (!(player instanceof LocalPlayer lp) || !(lp.containerMenu instanceof AnvilMenu am)) return false;
        String safe = name != null ? name : "";
        boolean ok = am.setItemName(safe);
        lp.connection.send(new ServerboundRenameItemPacket(safe));
        return ok;
    }

    @Override
    public void closeContainer(Player player) {
        if (player instanceof LocalPlayer lp) {
            lp.closeContainer();
        }
    }

    @Override
    public int craftSimpleClient(Player player, List<RecipeHolder<?>> candidates, int repeat, Predicate<CraftingRecipe> canConsume) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.gameMode == null || player == null || player.containerMenu == null) return 0;
        for (RecipeHolder<?> holder : candidates) {
            CraftingRecipe cr = (CraftingRecipe) holder.value();
            boolean fits2x2 = cr.canCraftInDimensions(2, 2);
            if (!fits2x2 && !BotHardwareBridge.isCrafting3x3Menu(player.containerMenu)) continue;
            if (!canConsume.test(cr)) continue;
            mc.gameMode.handlePlaceRecipe(player.containerMenu.containerId, holder, repeat > 1);
            int resultSlot = (player.containerMenu instanceof RecipeBookMenu<?, ?> rbm) ? rbm.getResultSlotIndex() : 0;
            mc.gameMode.handleInventoryMouseClick(player.containerMenu.containerId, resultSlot, 0, ClickType.QUICK_MOVE, player);
            return 1;
        }
        return 0;
    }

    @Override
    public void startClientGesture(String name, Player bot, Player friendOrNull) {
        if (bot instanceof LocalPlayer lp) {
            GESTURE_CONTROLLER.startGesture(name, lp, friendOrNull, VIRTUAL_INPUT);
        }
    }

    @Override
    public <T> T callOnMainThread(Callable<T> task, long timeoutMs) throws Exception {
        Minecraft mc = Minecraft.getInstance();
        if (mc.isSameThread()) {
            return task.call();
        }
        CompletableFuture<T> future = new CompletableFuture<>();
        mc.execute(() -> {
            if (future.isCancelled()) {
                return;
            }
            try {
                future.complete(task.call());
            } catch (Throwable t) {
                future.completeExceptionally(t);
            }
        });
        try {
            return future.get(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (TimeoutException te) {
            future.cancel(false);
            throw te;
        } catch (InterruptedException ie) {
            future.cancel(false);
            Thread.currentThread().interrupt();
            throw ie;
        }
    }

    @Override
    public JsonObject buildStandaloneSnapshot(MineFriendRuntime runtime, int entityRadius, int blockRadius) throws Exception {
        return callOnMainThread(() -> {
            Minecraft mc = Minecraft.getInstance();
            JsonObject root = new JsonObject();
            root.addProperty("mode", "standalone_client");
            root.addProperty("bot_username", mc.getUser().getName());
            root.addProperty("window_focused", mc.isWindowActive());
            root.addProperty("fps", mc.getFps());
            root.addProperty("current_screen", mc.screen == null ? "none" : mc.screen.getClass().getSimpleName());

            LocalPlayer player = mc.player;
            ClientLevel level = mc.level;
            if (player == null || level == null) {
                root.addProperty("in_world", false);
                return root;
            }
            root.addProperty("in_world", true);
            ServerData srv = mc.getCurrentServer();
            root.addProperty("server", srv != null ? srv.ip : (mc.hasSingleplayerServer() ? "singleplayer_local" : "connected"));
            Player friend = WorldSnapshotService.findFriendPlayer(level, player, runtime.getConfig());
            WorldSnapshotService.populateCommonWorldSnapshot(root, player, friend, level, entityRadius, blockRadius);
            return root;
        }, 5000L);
    }

    @Override
    public JsonObject executeStandaloneQuery(
            MineFriendRuntime runtime,
            JsBrainEngine jb,
            String modOrCode,
            boolean isInline,
            JsonObject queryParams,
            int timeoutMs
    ) throws Exception {
        return callOnMainThread(() -> {
            Minecraft mc = Minecraft.getInstance();
            if (mc.player == null || mc.level == null) {
                throw new IllegalStateException("Bot is not currently inside a world.");
            }
            Player friend = WorldSnapshotService.findFriendPlayer(mc.level, mc.player, runtime.getConfig());
            BotHardwareBridge qView = new BotHardwareBridge(
                    runtime, null, runtime.getAgentState(), runtime.getEventBus(), jb, runtime.getWorldMap(), null
            );
            qView.bindReadOnlyTarget(mc.player, mc.level, friend, false);
            if (clientHardwareBridge != null) {
                qView.nav.setExtraHazards(clientHardwareBridge.nav.getExtraHazards());
            }
            return jb.executeReadOnlyQuery(qView, modOrCode, isInline, queryParams, timeoutMs);
        }, 3000L);
    }

    @Override
    public JsonObject inspectStandaloneModdedContent(
            MineFriendRuntime runtime,
            String action,
            int x, int y, int z,
            String face, String hand, boolean sneak,
            int entityId, int afterTicks,
            int slot, int mouseButton, String clickMode,
            String query, String mode, String recipeType, int maxResults,
            String modIdFilter, String tagFilter,
            boolean includeFluids
    ) throws Exception {
        if ("probe_block_interaction".equals(action)) {
            return runStandaloneTwoPhaseProbe(new BlockPos(x, y, z), face, hand, sneak, afterTicks);
        }
        if ("probe_entity_interaction".equals(action)) {
            return runStandaloneTwoPhaseEntityProbe(entityId, hand, sneak, afterTicks);
        }
        return callOnMainThread(() -> {
            Minecraft mc = Minecraft.getInstance();
            Player friend = mc.level != null && mc.player != null
                    ? WorldSnapshotService.findFriendPlayer(mc.level, mc.player, runtime.getConfig())
                    : null;
            return switch (action) {
                case "inspect_friend_look_block" -> ModdedInspectorService.inspectBlock(mc.level, mc.player, friend, "friend_look", null, includeFluids);
                case "inspect_bot_look_block" -> ModdedInspectorService.inspectBlock(mc.level, mc.player, friend, "bot_look", null, includeFluids);
                case "inspect_coords" -> ModdedInspectorService.inspectBlock(mc.level, mc.player, friend, "coords", new BlockPos(x, y, z), includeFluids);
                case "inspect_open_container" -> ModdedInspectorService.inspectOpenContainer(mc.player, mc.screen != null ? mc.screen.getTitle().getString() : null);
                case "click_container_slot" -> ModdedInspectorService.clickContainerSlot(mc.player, false, slot, mouseButton, clickMode);
                case "search_recipes" -> {
                    if (mc.level == null) {
                        throw new IllegalStateException("Bot is not currently inside a world.");
                    }
                    yield ModdedInspectorService.searchRecipes(mc.level, mc.level.getRecipeManager(), query, mode, recipeType, maxResults);
                }
                case "list_recipe_types" -> {
                    if (mc.level == null) {
                        throw new IllegalStateException("Bot is not currently inside a world.");
                    }
                    yield ModdedInspectorService.listRecipeTypes(mc.level.getRecipeManager());
                }
                case "search_items" -> {
                    if (mc.level == null) {
                        throw new IllegalStateException("Bot is not currently inside a world.");
                    }
                    yield ModdedInspectorService.searchItems(mc.level, query, modIdFilter, tagFilter, maxResults);
                }
                default -> throw new IllegalArgumentException("Unsupported inspect_modded_content action: " + action);
            };
        }, 5000L);
    }

    private JsonObject runStandaloneTwoPhaseProbe(BlockPos pos, String face, String hand, boolean sneak, int afterTicks) throws Exception {
        int clampedTicks = Math.max(0, Math.min(40, afterTicks));
        record Hop1Result(ModdedInspectorService.ProbeBeforeSnapshot before, String interactionResult) {}
        Hop1Result hop1 = callOnMainThread(() -> {
            Minecraft mc = Minecraft.getInstance();
            LocalPlayer lp = mc.player;
            if (lp == null || mc.level == null || mc.gameMode == null) {
                throw new IllegalStateException("Bot is not currently inside a world.");
            }
            ModdedInspectorService.ProbeBeforeSnapshot before = ModdedInspectorService.captureProbeBefore(
                    mc.level, lp, pos, face, hand);
            if (before.errorOrNull() != null) {
                return new Hop1Result(before, "");
            }
            boolean prevShift = lp.isShiftKeyDown();
            boolean shiftToggled = prevShift != sneak;
            String resStr;
            try {
                if (shiftToggled) {
                    lp.setShiftKeyDown(sneak);
                    lp.connection.send(new ServerboundPlayerCommandPacket(
                            lp,
                            sneak ? ServerboundPlayerCommandPacket.Action.PRESS_SHIFT_KEY
                                  : ServerboundPlayerCommandPacket.Action.RELEASE_SHIFT_KEY));
                }
                var res = mc.gameMode.useItemOn(lp, before.hand(), before.hit());
                lp.swing(before.hand());
                resStr = res.name();
            } finally {
                if (shiftToggled) {
                    lp.setShiftKeyDown(prevShift);
                    lp.connection.send(new ServerboundPlayerCommandPacket(
                            lp,
                            prevShift ? ServerboundPlayerCommandPacket.Action.PRESS_SHIFT_KEY
                                      : ServerboundPlayerCommandPacket.Action.RELEASE_SHIFT_KEY));
                }
            }
            return new Hop1Result(before, resStr);
        }, 5000L);

        if (hop1.before().errorOrNull() != null) {
            return hop1.before().errorOrNull();
        }

        // Yield off the client thread so server replies (open screen, container slots, block/entity updates) arrive.
        for (int waitIdx = 0; waitIdx < 5; waitIdx++) {
            Thread.sleep(45L);
            boolean openedNow = callOnMainThread(() -> {
                Minecraft mc = Minecraft.getInstance();
                return mc.player != null && mc.player.containerMenu != null
                        && mc.player.containerMenu.containerId != hop1.before().containerBefore();
            }, 2000L);
            if (openedNow) {
                Thread.sleep(45L);
                break;
            }
        }
        if (clampedTicks > 0) {
            Thread.sleep(clampedTicks * 50L);
        }

        return callOnMainThread(() -> {
            Minecraft mc = Minecraft.getInstance();
            String screenTitle = mc.screen != null ? mc.screen.getTitle().getString() : null;
            return ModdedInspectorService.finishProbeAfter(
                    mc.level, mc.player, hop1.before(), hop1.interactionResult(), sneak, screenTitle, clampedTicks);
        }, 5000L);
    }

    private JsonObject runStandaloneTwoPhaseEntityProbe(int entityId, String hand, boolean sneak, int afterTicks) throws Exception {
        int clampedTicks = Math.max(0, Math.min(40, afterTicks));
        record EntHop1Result(ModdedInspectorService.EntityProbeBeforeSnapshot before, String interactionResult) {}
        EntHop1Result hop1 = callOnMainThread(() -> {
            Minecraft mc = Minecraft.getInstance();
            LocalPlayer lp = mc.player;
            if (lp == null || mc.level == null || mc.gameMode == null) {
                throw new IllegalStateException("Bot is not currently inside a world.");
            }
            ModdedInspectorService.EntityProbeBeforeSnapshot before = ModdedInspectorService.captureEntityProbeBefore(
                    mc.level, lp, entityId, hand);
            if (before.errorOrNull() != null) {
                return new EntHop1Result(before, "");
            }
            Entity target = mc.level.getEntity(entityId);
            if (target == null) {
                return new EntHop1Result(before, "MISSING");
            }
            boolean prevShift = lp.isShiftKeyDown();
            boolean shiftToggled = prevShift != sneak;
            String resStr;
            try {
                if (shiftToggled) {
                    lp.setShiftKeyDown(sneak);
                    lp.connection.send(new ServerboundPlayerCommandPacket(
                            lp,
                            sneak ? ServerboundPlayerCommandPacket.Action.PRESS_SHIFT_KEY
                                  : ServerboundPlayerCommandPacket.Action.RELEASE_SHIFT_KEY));
                }
                Vec3 hitPos = target.getBoundingBox().getCenter();
                InteractionResult res = mc.gameMode.interactAt(lp, target, new EntityHitResult(target, hitPos), before.hand());
                if (!res.consumesAction()) {
                    res = mc.gameMode.interact(lp, target, before.hand());
                }
                lp.swing(before.hand());
                resStr = res.name();
            } finally {
                if (shiftToggled) {
                    lp.setShiftKeyDown(prevShift);
                    lp.connection.send(new ServerboundPlayerCommandPacket(
                            lp,
                            prevShift ? ServerboundPlayerCommandPacket.Action.PRESS_SHIFT_KEY
                                      : ServerboundPlayerCommandPacket.Action.RELEASE_SHIFT_KEY));
                }
            }
            return new EntHop1Result(before, resStr);
        }, 5000L);

        if (hop1.before().errorOrNull() != null) {
            return hop1.before().errorOrNull();
        }

        for (int waitIdx = 0; waitIdx < 5; waitIdx++) {
            Thread.sleep(45L);
            boolean openedNow = callOnMainThread(() -> {
                Minecraft mc = Minecraft.getInstance();
                return mc.player != null && mc.player.containerMenu != null
                        && mc.player.containerMenu.containerId != hop1.before().containerBefore();
            }, 2000L);
            if (openedNow) {
                Thread.sleep(45L);
                break;
            }
        }
        if (clampedTicks > 0) {
            Thread.sleep(clampedTicks * 50L);
        }

        return callOnMainThread(() -> {
            Minecraft mc = Minecraft.getInstance();
            String screenTitle = mc.screen != null ? mc.screen.getTitle().getString() : null;
            return ModdedInspectorService.finishEntityProbeAfter(
                    mc.level, mc.player, hop1.before(), hop1.interactionResult(), sneak, screenTitle, clampedTicks);
        }, 5000L);
    }

    @Override
    public double[] getClientPlayerCoordsOrNull() {
        try {
            return callOnMainThread(() -> {
                Minecraft mc = Minecraft.getInstance();
                if (mc == null || mc.player == null) return null;
                return new double[]{mc.player.getX(), mc.player.getY(), mc.player.getZ()};
            }, 3000L);
        } catch (Throwable ignored) {
            return null;
        }
    }

    @Override
    public boolean isClientInWorld() {
        return clientInWorld;
    }

    @Override
    public String getClientDimensionOrDefault(String fallback) {
        try {
            String dim = callOnMainThread(() -> {
                Minecraft mc = Minecraft.getInstance();
                return mc != null && mc.level != null ? mc.level.dimension().location().toString() : fallback;
            }, 3000L);
            return (dim != null && !dim.isBlank()) ? dim : fallback;
        } catch (Throwable ignored) {
            return fallback;
        }
    }

    @Override
    public void populateClientStatus(JsonObject statusObj) {
        try {
            callOnMainThread(() -> {
                Minecraft mc = Minecraft.getInstance();
                statusObj.addProperty("client_username", mc.getUser().getName());
                statusObj.addProperty("in_world", mc.player != null && mc.level != null);
                statusObj.addProperty("screen", mc.screen == null ? "none" : mc.screen.getClass().getSimpleName());
                statusObj.addProperty("fps", mc.getFps());
                return null;
            }, 3000L);
        } catch (Throwable ignored) {
        }
    }

    @Override
    public JsonObject sendStandaloneChatAndGesture(
            MineFriendRuntime runtime,
            String chatText,
            String voiceText,
            String gesture,
            String heardSummary
    ) throws Exception {
        return callOnMainThread(() -> {
            Minecraft mc = Minecraft.getInstance();
            LocalPlayer player = mc.player;
            if (player == null || mc.level == null) {
                throw new IllegalStateException("Bot is not currently inside a world.");
            }
            boolean recordedVoiceStm = false;
            if (heardSummary != null && !heardSummary.isBlank() && runtime.getAgentState() != null) {
                runtime.getAgentState().pushStm("voice_in", heardSummary.trim(), player.getX(), player.getY(), player.getZ());
                recordedVoiceStm = true;
            }
            MineFriendConfig cfg = runtime.getConfig();
            boolean commandBlocked = false;
            String trimmedChat = chatText != null ? chatText.trim() : "";
            if (!trimmedChat.isEmpty()) {
                if (trimmedChat.startsWith("/")) {
                    boolean allowedCmd = cfg != null && cfg.isAllowSlashCommands();
                    if (!allowedCmd) {
                        commandBlocked = true;
                    } else {
                        runtime.markSelfChatSent(trimmedChat);
                        player.connection.sendCommand(trimmedChat.substring(1));
                        runtime.getEventBus().logActivity("Executed command: " + trimmedChat);
                    }
                } else {
                    runtime.markSelfChatSent(trimmedChat);
                    player.connection.sendChat(trimmedChat);
                    runtime.getEventBus().logActivity("Said in chat: " + trimmedChat);
                    if (runtime.getAgentState() != null) {
                        runtime.getAgentState().pushStm("chat_out", player.getGameProfile().getName() + ": " + trimmedChat,
                                player.getX(), player.getY(), player.getZ());
                    }
                }
            }
            if (gesture != null && !gesture.isBlank() && !"none".equalsIgnoreCase(gesture)) {
                Player friend = WorldSnapshotService.findFriendPlayer(mc.level, player, runtime.getConfig());
                GESTURE_CONTROLLER.startGesture(gesture, player, friend, VIRTUAL_INPUT);
                runtime.getEventBus().logActivity("Performed gesture: " + gesture);
            }
            JsonObject res = new JsonObject();
            res.addProperty("ok", true);
            res.addProperty("mode", "standalone_client");
            if (commandBlocked) {
                res.addProperty("command_blocked", true);
                res.addProperty("sent_text", "");
            } else {
                res.addProperty("sent_text", trimmedChat);
            }
            res.addProperty("voice_spoken", false);
            if (voiceText != null && !voiceText.isBlank()) {
                res.addProperty("voice_note", "3D voice output requires server-side Simple Voice Chat + minefriend-tts addon.");
            }
            res.addProperty("started_gesture", gesture == null ? "none" : gesture);
            if (recordedVoiceStm) {
                res.addProperty("recorded_voice_stm", true);
            }
            return res;
        }, 5000L);
    }

    @Override
    public JsonObject connectToServer(String host, int port, boolean isLan) throws Exception {
        return callOnMainThread(() -> {
            Minecraft mc = Minecraft.getInstance();
            if (mc.level != null) {
                mc.disconnect();
            }
            String hostPort = host.contains(":") ? host : (host + ":" + port);
            ServerAddress addr = ServerAddress.parseString(hostPort);
            ServerData serverData = new ServerData(
                    "MineFriend Target",
                    hostPort,
                    isLan ? ServerData.Type.LAN : ServerData.Type.OTHER
            );
            Screen parent = mc.screen != null ? mc.screen : new TitleScreen();
            ConnectScreen.startConnecting(parent, mc, addr, serverData, false, null);

            JsonObject res = new JsonObject();
            res.addProperty("ok", true);
            res.addProperty("connecting_to", hostPort);
            res.addProperty("bot_username", mc.getUser().getName());
            return res;
        }, 5000L);
    }

    @Override
    public JsonObject disconnectStandalone() throws Exception {
        return callOnMainThread(() -> {
            Minecraft mc = Minecraft.getInstance();
            if (mc.level != null) {
                mc.disconnect(new TitleScreen(), false);
            }
            JsonObject res = new JsonObject();
            res.addProperty("ok", true);
            res.addProperty("status", "disconnected_to_title");
            return res;
        }, 5000L);
    }
}
