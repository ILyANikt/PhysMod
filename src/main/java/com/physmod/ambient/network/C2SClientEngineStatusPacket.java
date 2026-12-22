package com.physmod.ambient.network;

import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.server.level.ServerPlayer;
import net.minecraftforge.network.NetworkEvent;

import java.util.function.Supplier;

/**
 * C2S: the client reports whether its javax.sound engine is enabled ({@code [client]
 * clientSoundEnabled}). Sent once on login. The server combines this with the channel-presence check
 * ({@link AmbientNetwork#usesClientSoundEngine}) to decide whether to route tracks to the client
 * engine — the ONLY playback path (the resource pack and the vanilla sound route were removed;
 * all clients are modded). A client that disables the engine still has the mod/channel, so this
 * explicit flag is what lets the server skip playback for it instead of sending packets into silence.
 *
 * <p>Validated server-side: only a real, non-spectator {@link ServerPlayer} sender is accepted; the payload
 * is a single boolean (no bounds to abuse). The per-player flag is cleaned up on logout / server stop.
 */
public record C2SClientEngineStatusPacket(boolean enabled) {

    public static void encode(final C2SClientEngineStatusPacket p, final FriendlyByteBuf buf) {
        buf.writeBoolean(p.enabled);
    }

    public static C2SClientEngineStatusPacket decode(final FriendlyByteBuf buf) {
        return new C2SClientEngineStatusPacket(buf.readBoolean());
    }

    public static void handle(final C2SClientEngineStatusPacket packet, final Supplier<NetworkEvent.Context> ctx) {
        final NetworkEvent.Context context = ctx.get();
        context.enqueueWork(() -> {
            final ServerPlayer sender = context.getSender();
            if (sender == null || !sender.isAlive() || sender.isSpectator()) {
                return;
            }
            AmbientNetwork.setClientEngineStatus(sender, packet.enabled());
        });
        context.setPacketHandled(true);
    }
}