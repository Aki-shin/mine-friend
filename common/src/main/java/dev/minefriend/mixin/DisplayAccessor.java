package dev.minefriend.mixin;

import com.mojang.math.Transformation;
import net.minecraft.world.entity.Display;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

@Mixin(Display.class)
public interface DisplayAccessor {
    @Invoker("setTransformation")
    void minefriend$setTransformation(Transformation transformation);

    @Invoker("setBillboardConstraints")
    void minefriend$setBillboardConstraints(Display.BillboardConstraints constraints);

    @Invoker("setViewRange")
    void minefriend$setViewRange(float viewRange);

    @Invoker("setPosRotInterpolationDuration")
    void minefriend$setPosRotInterpolationDuration(int ticks);
}
