package com.physmod.network;

import net.minecraft.network.FriendlyByteBuf;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.fml.DistExecutor;
import net.minecraftforge.network.NetworkEvent;

import java.util.function.Supplier;

/**
 * S2C: runtime re-sync of the SERVER config file ({@code frontmine-server.toml}).
 *
 * <p>Forge syncs SERVER configs to clients only during the login handshake; a runtime edit of
 * {@code <world>/serverconfig/frontmine-server.toml} fires {@code ModConfigEvent.Reloading} on the
 * server (NightConfig FileWatcher) but would leave connected clients at their login-time values.
 * {@code PhysModServerConfig.pushToClients} therefore broadcasts the changed file bytes to every
 * player; the client applies them through the same {@code ModConfig.acceptSyncedConfig} path Forge
 * uses at login (W1, round-2 audit: client gates must always match the server).
 *
 * <p>The handler only references client code through {@link DistExecutor}, so this class stays
 * safe on a dedicated server.
 */
public record S2CServerConfigSyncPacket(String fileName, byte[] toml) {
    /**
     * Upper bound for the TOML payload (the generated file with comments is ~10 KiB). Shared by
     * decode and the server-side push check ({@code PhysModServerConfig.pushToClients}) so an
     * oversized file can never produce a packet that every client rejects at decode (W-C).
     */
    public static final int MAX_TOML_BYTES = 65536;

    public static void encode(final S2CServerConfigSyncPacket packet, final FriendlyByteBuf buf) {
        buf.writeUtf(packet.fileName);
        buf.writeByteArray(packet.toml);
    }

    public static S2CServerConfigSyncPacket decode(final FriendlyByteBuf buf) {
        final String fileName = buf.readUtf(64);
        final byte[] toml = buf.readByteArray(MAX_TOML_BYTES);
        return new S2CServerConfigSyncPacket(fileName, toml);
    }

    public static void handle(final S2CServerConfigSyncPacket packet, final Supplier<NetworkEvent.Context> contextSupplier) {
        final NetworkEvent.Context context = contextSupplier.get();
        context.enqueueWork(() -> DistExecutor.unsafeRunWhenOn(Dist.CLIENT,
                () -> () -> com.physmod.client.ClientConfigSync.applyServerConfig(packet.fileName(), packet.toml())));
        context.setPacketHandled(true);
    }
}