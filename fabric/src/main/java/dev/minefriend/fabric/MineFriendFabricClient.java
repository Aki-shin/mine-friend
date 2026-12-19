package dev.minefriend.fabric;

import dev.minefriend.Constants;
import dev.minefriend.client.ClientBridgeImpl;
import net.fabricmc.api.ClientModInitializer;

public final class MineFriendFabricClient implements ClientModInitializer {
    @Override
    public void onInitializeClient() {
        ClientBridgeImpl.ensureRegistered();
        Constants.LOG.info("MineFriend (Fabric 1.21.1) client entrypoint loaded.");
    }
}
