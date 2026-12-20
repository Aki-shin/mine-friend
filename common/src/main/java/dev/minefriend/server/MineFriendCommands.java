package dev.minefriend.server;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.suggestion.Suggestions;
import com.mojang.brigadier.suggestion.SuggestionsBuilder;
import dev.minefriend.MineFriendRuntime;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.GameType;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;

/**
 * Loader-agnostic Brigadier {@code /minefriend} command registered via {@code CommandsMixin}.
 * Works identically on NeoForge and zero-Fabric-API Fabric. Never exposes auth/admin tokens.
 */
public final class MineFriendCommands {
    private MineFriendCommands() {}

    public static void register(CommandDispatcher<CommandSourceStack> dispatcher) {
        dispatcher.register(Commands.literal("minefriend")
                .requires(src -> !(src.getEntity() instanceof CompanionServerPlayer))
                .then(Commands.literal("list")
                        .executes(ctx -> executeList(ctx.getSource())))
                .then(Commands.literal("status")
                        .executes(ctx -> executeStatus(ctx.getSource(), null))
                        .then(Commands.argument("companion", StringArgumentType.word())
                                .suggests(MineFriendCommands::suggestCompanions)
                                .executes(ctx -> executeStatus(ctx.getSource(), StringArgumentType.getString(ctx, "companion")))))
                .then(Commands.literal("pause")
                        .executes(ctx -> executeSetPaused(ctx.getSource(), "all", true))
                        .then(Commands.argument("companion", StringArgumentType.word())
                                .suggests(MineFriendCommands::suggestCompanionsAndAll)
                                .executes(ctx -> executeSetPaused(ctx.getSource(), StringArgumentType.getString(ctx, "companion"), true))))
                .then(Commands.literal("resume")
                        .executes(ctx -> executeSetPaused(ctx.getSource(), "all", false))
                        .then(Commands.argument("companion", StringArgumentType.word())
                                .suggests(MineFriendCommands::suggestCompanionsAndAll)
                                .executes(ctx -> executeSetPaused(ctx.getSource(), StringArgumentType.getString(ctx, "companion"), false))))
                .then(Commands.literal("gamemode")
                        .requires(MineFriendCommands::canChangeGameMode)
                        .then(Commands.argument("companion", StringArgumentType.word())
                                .suggests(MineFriendCommands::suggestCompanionsAndAllForOp)
                                .then(Commands.argument("mode", StringArgumentType.word())
                                        .suggests(MineFriendCommands::suggestAllowedGameModes)
                                        .executes(ctx -> executeGameMode(
                                                ctx.getSource(),
                                                StringArgumentType.getString(ctx, "companion"),
                                                StringArgumentType.getString(ctx, "mode"))))))
        );
    }

    private static boolean canControl(CommandSourceStack src, CompanionInstance targetOrNull) {
        if (src.getEntity() instanceof CompanionServerPlayer) {
            return false;
        }
        if (src.hasPermission(2)) {
            return true;
        }
        if (src.getEntity() instanceof ServerPlayer sp) {
            MinecraftServer srv = src.getServer();
            if (srv != null && srv.isSingleplayerOwner(sp.getGameProfile())) {
                return true;
            }
            if (targetOrNull != null && targetOrNull.getConfig() != null) {
                String friend = targetOrNull.getConfig().getFriendUsername();
                return friend != null && !friend.isBlank()
                        && friend.equalsIgnoreCase(sp.getGameProfile().getName());
            }
        }
        return false;
    }

    private static boolean canChangeGameMode(CommandSourceStack src) {
        return !(src.getEntity() instanceof CompanionServerPlayer) && src.hasPermission(2);
    }

    private static CompletableFuture<Suggestions> suggestCompanionsForOp(com.mojang.brigadier.context.CommandContext<CommandSourceStack> ctx, SuggestionsBuilder builder) {
        if (!canChangeGameMode(ctx.getSource())) {
            return builder.buildFuture();
        }
        ServerCompanionManager mgr = getManager();
        if (mgr != null) {
            for (CompanionInstance inst : mgr.getLoadedCompanions()) {
                builder.suggest(inst.getCurrentIdentityName());
            }
        }
        return builder.buildFuture();
    }

    private static CompletableFuture<Suggestions> suggestCompanionsAndAllForOp(com.mojang.brigadier.context.CommandContext<CommandSourceStack> ctx, SuggestionsBuilder builder) {
        if (!canChangeGameMode(ctx.getSource())) {
            return builder.buildFuture();
        }
        builder.suggest("all");
        return suggestCompanionsForOp(ctx, builder);
    }

    private static CompletableFuture<Suggestions> suggestAllowedGameModes(com.mojang.brigadier.context.CommandContext<CommandSourceStack> ctx, SuggestionsBuilder builder) {
        builder.suggest("survival");
        builder.suggest("creative");
        builder.suggest("adventure");
        return builder.buildFuture();
    }

    private static CompletableFuture<Suggestions> suggestCompanions(com.mojang.brigadier.context.CommandContext<CommandSourceStack> ctx, SuggestionsBuilder builder) {
        ServerCompanionManager mgr = getManager();
        if (mgr != null) {
            for (CompanionInstance inst : mgr.getLoadedCompanions()) {
                if (!canControl(ctx.getSource(), inst)) continue;
                builder.suggest(inst.getCurrentIdentityName());
            }
        }
        return builder.buildFuture();
    }

    private static CompletableFuture<Suggestions> suggestCompanionsAndAll(com.mojang.brigadier.context.CommandContext<CommandSourceStack> ctx, SuggestionsBuilder builder) {
        builder.suggest("all");
        return suggestCompanions(ctx, builder);
    }

    private static ServerCompanionManager getManager() {
        MineFriendRuntime rt = MineFriendRuntime.getInstance();
        return rt != null ? rt.getServerCompanionManager() : null;
    }

    private static int executeList(CommandSourceStack src) {
        ServerCompanionManager mgr = getManager();
        if (mgr == null) {
            src.sendFailure(Component.literal("MineFriend runtime is not initialized."));
            return 0;
        }
        List<String> lines = new ArrayList<>();
        for (CompanionInstance inst : mgr.getLoadedCompanions()) {
            if (!canControl(src, inst)) continue;
            String state = inst.isJoinedInSession()
                    ? (inst.getJsBrain().isBrainEnabled() ? "ACTIVE" : "PAUSED")
                    : "OFFLINE";
            lines.add(inst.getCurrentIdentityName() + " [" + state + ", branch=" + inst.getJsBrain().getActiveBranchName() + "]");
        }
        if (lines.isEmpty()) {
            src.sendSuccess(() -> Component.literal("MineFriend: no accessible companions loaded."), false);
        } else {
            src.sendSuccess(() -> Component.literal("MineFriend companions: " + String.join(" | ", lines)), false);
        }
        return 1;
    }

    private static int executeStatus(CommandSourceStack src, String nameOrNull) {
        ServerCompanionManager mgr = getManager();
        if (mgr == null) {
            src.sendFailure(Component.literal("MineFriend runtime is not initialized."));
            return 0;
        }
        List<CompanionInstance> matches = findMatching(mgr, nameOrNull == null ? "all" : nameOrNull);
        int shown = 0;
        for (CompanionInstance inst : matches) {
            if (!canControl(src, inst)) continue;
            CompanionServerPlayer bot = inst.getCompanion();
            String pos = bot != null
                    ? String.format("(%.1f, %.1f, %.1f)", bot.getX(), bot.getY(), bot.getZ())
                    : "offline";
            String mode = bot != null
                    ? bot.gameMode.getGameModeForPlayer().getName()
                    : inst.getConfig().getDefaultGameMode();
            String flyingPart = (bot != null && bot.getAbilities().flying) ? " | flying=true" : "";
            String msg = inst.getCurrentIdentityName()
                    + " | joined=" + inst.isJoinedInSession()
                    + " | mode=" + mode
                    + flyingPart
                    + " | brain=" + (inst.getJsBrain().isBrainEnabled() ? "running" : "paused")
                    + " | branch=" + inst.getJsBrain().getActiveBranchName()
                    + " | queue=" + inst.getJsBrain().getTaskQueueSize()
                    + " | pos=" + pos;
            src.sendSuccess(() -> Component.literal(msg), false);
            shown++;
        }
        if (shown == 0) {
            src.sendFailure(Component.literal("No matching accessible companion found."));
            return 0;
        }
        return shown;
    }

    private static int executeSetPaused(CommandSourceStack src, String targetArg, boolean paused) {
        ServerCompanionManager mgr = getManager();
        if (mgr == null) {
            src.sendFailure(Component.literal("MineFriend runtime is not initialized."));
            return 0;
        }
        String actor = src.getEntity() instanceof ServerPlayer sp ? sp.getGameProfile().getName() : "console";
        int changed = 0;
        boolean allTarget = "all".equalsIgnoreCase(targetArg == null ? "all" : targetArg.trim());
        for (CompanionInstance inst : findMatching(mgr, targetArg)) {
            if (!canControl(src, inst)) continue;
            if (allTarget && !inst.isJoinedInSession()) continue;
            inst.setBrainPaused(paused, "slash_command", actor);
            String verb = paused ? "paused" : "resumed";
            src.sendSuccess(() -> Component.literal("MineFriend: " + inst.getCurrentIdentityName() + " " + verb + "."), false);
            changed++;
        }
        if (changed == 0) {
            src.sendFailure(Component.literal("No matching accessible companion to " + (paused ? "pause" : "resume") + "."));
            return 0;
        }
        return changed;
    }

    private static int executeGameMode(CommandSourceStack src, String targetArg, String modeArg) {
        if (!canChangeGameMode(src)) {
            src.sendFailure(Component.literal("Operator permission level 2 is required to change companion game mode."));
            return 0;
        }
        ServerCompanionManager mgr = getManager();
        if (mgr == null) {
            src.sendFailure(Component.literal("MineFriend runtime is not initialized."));
            return 0;
        }
        String cleanMode = modeArg == null ? "" : modeArg.trim().toLowerCase(java.util.Locale.ROOT);
        GameType targetMode = switch (cleanMode) {
            case "survival" -> GameType.SURVIVAL;
            case "creative" -> GameType.CREATIVE;
            case "adventure" -> GameType.ADVENTURE;
            default -> null;
        };
        if (targetMode == null) {
            src.sendFailure(Component.literal("Invalid game mode '" + modeArg + "'. Allowed: survival, creative, adventure."));
            return 0;
        }
        String actor = src.getEntity() instanceof ServerPlayer sp ? sp.getGameProfile().getName() : "console";
        int changed = 0;
        for (CompanionInstance inst : findMatching(mgr, targetArg)) {
            inst.applyOperatorGameMode(targetMode, actor);
            String state = inst.hasLivingCompanion() ? "updated live + saved" : "saved for next spawn/respawn";
            src.sendSuccess(() -> Component.literal(
                    "MineFriend: " + inst.getCurrentIdentityName() + " mode -> " + targetMode.getName() + " (" + state + ")."), false);
            changed++;
        }
        if (changed == 0) {
            src.sendFailure(Component.literal("No matching companion found for '" + targetArg + "'."));
            return 0;
        }
        return changed;
    }

    private static List<CompanionInstance> findMatching(ServerCompanionManager mgr, String targetArg) {
        List<CompanionInstance> out = new ArrayList<>();
        String clean = targetArg == null ? "all" : targetArg.trim();
        for (CompanionInstance inst : mgr.getLoadedCompanions()) {
            if ("all".equalsIgnoreCase(clean)
                    || inst.getKey().equalsIgnoreCase(clean)
                    || inst.getCurrentIdentityName().equalsIgnoreCase(clean)) {
                out.add(inst);
            }
        }
        return out;
    }
}
