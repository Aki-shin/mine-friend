package dev.minefriend.modded;

import com.google.gson.JsonObject;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;

/**
 * Multi-loader Service Provider Interface exposing block-level capabilities
 * (NeoForge Capabilities, Fabric Transfer API, TechReborn Energy) to {@code :common}
 * strictly as topology/metadata without dumping hidden container item contents.
 */
public interface PlatformCapabilitiesBridge {

    /**
     * Inspects exposed block capabilities on unsided ({@code null}) and all 6 {@link net.minecraft.core.Direction} faces.
     * Returns {@code null} or an empty {@link JsonObject} if none are exposed.
     */
    JsonObject inspectBlockCapabilities(Level level, BlockPos pos);

    final class Holder {
        private static volatile PlatformCapabilitiesBridge instance;

        private Holder() {}
    }

    static void register(PlatformCapabilitiesBridge bridge) {
        if (bridge != null) {
            Holder.instance = bridge;
        }
    }

    static PlatformCapabilitiesBridge get() {
        return Holder.instance;
    }
}
