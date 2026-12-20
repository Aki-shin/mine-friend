package dev.minefriend.mixin;

import com.mojang.brigadier.CommandDispatcher;
import dev.minefriend.server.MineFriendCommands;
import net.minecraft.commands.CommandBuildContext;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Registers the shared Brigadier {@code /minefriend} command tree in common code
 * without requiring Fabric API on Fabric loaders.
 */
@Mixin(Commands.class)
public abstract class CommandsMixin {

    @Shadow
    @Final
    private CommandDispatcher<CommandSourceStack> dispatcher;

    @Inject(method = "<init>", at = @At("TAIL"))
    private void minefriend$registerCommands(Commands.CommandSelection selection, CommandBuildContext context, CallbackInfo ci) {
        MineFriendCommands.register(this.dispatcher);
    }
}
