package dev.minefriend.mixin;

import net.minecraft.network.chat.Component;
import net.minecraft.world.entity.Display;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

@Mixin(Display.TextDisplay.class)
public interface TextDisplayAccessor {
    @Invoker("setText")
    void minefriend$setText(Component text);

    @Invoker("setLineWidth")
    void minefriend$setLineWidth(int lineWidth);

    @Invoker("setBackgroundColor")
    void minefriend$setBackgroundColor(int color);

    @Invoker("setFlags")
    void minefriend$setFlags(byte flags);
}
