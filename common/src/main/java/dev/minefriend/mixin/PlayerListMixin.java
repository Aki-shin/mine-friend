package dev.minefriend.mixin;

import dev.minefriend.MineFriendRuntime;
import net.minecraft.network.chat.ChatType;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.PlayerChatMessage;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.players.PlayerList;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Intercepts server-side human player chat and system messages so companions hear chat,
 * server announcements, and `!mf` commands reliably on Singleplayer and headless Dedicated Server.
 */
@Mixin(PlayerList.class)
public abstract class PlayerListMixin {

    @Shadow
    public abstract MinecraftServer getServer();

    @Inject(
            method = "broadcastChatMessage(Lnet/minecraft/network/chat/PlayerChatMessage;Lnet/minecraft/server/level/ServerPlayer;Lnet/minecraft/network/chat/ChatType$Bound;)V",
            at = @At("HEAD")
    )
    private void minefriend$onServerPlayerChat(
            PlayerChatMessage message,
            ServerPlayer sender,
            ChatType.Bound boundChatType,
            CallbackInfo ci
    ) {
        if (sender != null && message != null) {
            MineFriendRuntime.getInstance().onServerPlayerChat(sender, message.decoratedContent().getString());
        }
    }

    @Inject(
            method = "broadcastSystemMessage(Lnet/minecraft/network/chat/Component;Z)V",
            at = @At("HEAD")
    )
    private void minefriend$onServerSystemMessage(Component message, boolean bypassHiddenChat, CallbackInfo ci) {
        if (message != null) {
            MineFriendRuntime.getInstance().onServerSystemMessage(getServer(), message, bypassHiddenChat);
        }
    }

    @Inject(
            method = "remove(Lnet/minecraft/server/level/ServerPlayer;)V",
            at = @At("HEAD")
    )
    private void minefriend$onServerPlayerRemove(ServerPlayer player, CallbackInfo ci) {
        if (player != null) {
            MineFriendRuntime.getInstance().onServerPlayerLoggedOut(player.getUUID());
        }
    }
}
