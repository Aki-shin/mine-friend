package dev.minefriend.client;

import com.google.gson.JsonObject;
import dev.minefriend.MineFriendRuntime;
import dev.minefriend.brain.JsBrainEngine;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.ClickType;
import net.minecraft.world.item.crafting.CraftingRecipe;
import net.minecraft.world.item.crafting.RecipeHolder;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.BlockHitResult;

import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.function.Predicate;

/**
 * Isolation boundary keeping all `net.minecraft.client.*` and `com.mojang.blaze3d.*`
 * types out of common server/runtime code so Dedicated Servers link cleanly.
 */
public interface ClientBridge {

    Path getClientGameDir();

    void clearVirtualMovement();

    void clearAllVirtualInput();

    void setVirtualControls(float forward, float left, boolean jump, boolean sneak, boolean sprint);

    void setVirtualRotation(float yaw, float pitch, float maxDegPerTick);

    void lookAtVirtual(Player player, double x, double y, double z, float maxDegPerTick);

    void stopDestroyBlock();

    void releaseUse(Player player);

    void startUse(Player player, InteractionHand hand, boolean alreadyHolding);

    boolean attackEntity(Player player, Entity target);

    boolean interactEntity(Player player, Entity target, InteractionHand hand);

    boolean interactEntity(Player player, Entity target, InteractionHand hand, boolean sneak);

    boolean mineBlockFace(Player player, Level level, BlockPos bp, Direction dir, boolean newTarget);

    boolean interactBlockFace(Player player, InteractionHand hand, BlockHitResult hit);

    boolean dropSelected(Player player, boolean fullStack);

    boolean swapInventorySlot(Player player, int fromInventorySlot, int toHotbarOrOffhand);

    void clickContainerSlot(Player player, int slotIndex, int mouseButton, ClickType clickType);

    boolean clickMenuButton(Player player, int buttonId);

    boolean selectMerchantTrade(Player player, int tradeIndex);

    boolean setAnvilItemName(Player player, String name);

    void closeContainer(Player player);

    int craftSimpleClient(Player player, List<RecipeHolder<?>> candidates, int repeat, Predicate<CraftingRecipe> canConsume);

    void startClientGesture(String name, Player bot, Player friendOrNull);

    <T> T callOnMainThread(Callable<T> task, long timeoutMs) throws Exception;

    JsonObject buildStandaloneSnapshot(MineFriendRuntime runtime, int entityRadius, int blockRadius) throws Exception;

    JsonObject executeStandaloneQuery(
            MineFriendRuntime runtime,
            JsBrainEngine jb,
            String modOrCode,
            boolean isInline,
            JsonObject queryParams,
            int timeoutMs
    ) throws Exception;

    JsonObject inspectStandaloneModdedContent(
            MineFriendRuntime runtime,
            String action,
            int x, int y, int z,
            String face, String hand, boolean sneak,
            int entityId, int afterTicks,
            int slot, int mouseButton, String clickMode,
            String query, String mode, String recipeType, int maxResults,
            String modIdFilter, String tagFilter,
            boolean includeFluids
    ) throws Exception;

    double[] getClientPlayerCoordsOrNull();

    boolean isClientInWorld();

    String getClientDimensionOrDefault(String fallback);

    void populateClientStatus(JsonObject statusObj);

    JsonObject sendStandaloneChatAndGesture(
            MineFriendRuntime runtime,
            String chatText,
            String voiceText,
            String gesture,
            String heardSummary
    ) throws Exception;

    JsonObject connectToServer(String host, int port, boolean isLan) throws Exception;

    JsonObject disconnectStandalone() throws Exception;
}
