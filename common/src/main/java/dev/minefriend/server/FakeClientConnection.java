package dev.minefriend.server;

import dev.minefriend.mixin.ConnectionAccessor;
import io.netty.channel.embedded.EmbeddedChannel;
import net.minecraft.network.Connection;
import net.minecraft.network.DisconnectionDetails;
import net.minecraft.network.PacketListener;
import net.minecraft.network.PacketSendListener;
import net.minecraft.network.ProtocolInfo;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.PacketFlow;
import net.minecraft.network.protocol.game.ClientboundSetEntityMotionPacket;

/**
 * In-memory virtual network connection allowing a CompanionServerPlayer to exist
 * inside Singleplayer (IntegratedServer) or DedicatedServer as a visible, real player entity.
 */
public final class FakeClientConnection extends Connection {
    private final EmbeddedChannel embeddedChannel;
    private volatile boolean open = true;
    private volatile boolean closedIntentionally = false;
    private volatile CompanionServerPlayer owner;
    private volatile String externalDisconnectReason = "";

    public FakeClientConnection() {
        super(PacketFlow.SERVERBOUND);
        // EmbeddedChannel triggers channelActive(), cleanly initializing channel & address fields
        this.embeddedChannel = new EmbeddedChannel(this);
    }

    public void setOwner(CompanionServerPlayer owner) {
        this.owner = owner;
    }

    @Override
    public <T extends PacketListener> void setupInboundProtocol(ProtocolInfo<T> protocolInfo, T packetInfo) {
        ((ConnectionAccessor) (Object) this).minefriend$setPacketListener(packetInfo);
    }

    @Override
    public void setupOutboundProtocol(ProtocolInfo<?> protocolInfo) {
        // No-op for virtual companion connection
    }

    private void interceptOutboundPacket(Packet<?> packet) {
        if (packet instanceof ClientboundSetEntityMotionPacket motion) {
            CompanionServerPlayer sp = this.owner;
            if (sp != null && motion.getId() == sp.getId()) {
                sp.setDeltaMovement(motion.getXa(), motion.getYa(), motion.getZa());
            }
        }
    }

    @Override
    public void send(Packet<?> packet) {
        interceptOutboundPacket(packet);
    }

    @Override
    public void send(Packet<?> packet, PacketSendListener sendListener) {
        interceptOutboundPacket(packet);
        if (sendListener != null) {
            sendListener.onSuccess();
        }
    }

    @Override
    public void send(Packet<?> packet, PacketSendListener listener, boolean flush) {
        interceptOutboundPacket(packet);
        if (listener != null) {
            listener.onSuccess();
        }
    }

    @Override
    public void flushChannel() {
        // No-op
    }

    @Override
    public boolean isConnected() {
        return open && embeddedChannel != null && embeddedChannel.isOpen();
    }

    public boolean isClosedExternally() {
        return !closedIntentionally && (!isConnected() || !externalDisconnectReason.isEmpty());
    }

    public String getExternalDisconnectReason() {
        return externalDisconnectReason;
    }

    @Override
    public void disconnect(Component reason) {
        disconnect(new DisconnectionDetails(reason != null ? reason : Component.literal("Disconnected")));
    }

    @Override
    public void disconnect(DisconnectionDetails details) {
        if (details != null && details.reason() != null) {
            this.externalDisconnectReason = details.reason().getString();
        }
        try {
            super.disconnect(details);
        } catch (Throwable ignored) {
        }
        closeChannelInternal();
    }

    public void markClosed() {
        this.closedIntentionally = true;
        closeChannelInternal();
    }

    private void closeChannelInternal() {
        this.open = false;
        try {
            if (embeddedChannel != null && embeddedChannel.isOpen()) {
                embeddedChannel.close();
            }
        } catch (Throwable ignored) {
        }
    }

    @Override
    public void handleDisconnection() {
        markClosed();
    }
}
