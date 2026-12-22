package com.physmod.ambient.network;

import com.physmod.ambient.pack.AudioFileTransferManager;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.server.level.ServerPlayer;
import net.minecraftforge.network.NetworkEvent;

import java.util.function.Supplier;

/**
 * C2S: request one ambient audio ORIGINAL ({@code <id>.<ext>} of the server {@code frontmine/audio/}
 * library) to be streamed over the EXISTING MC connection — the primary delivery channel (round 6).
 * Works through NAT/Docker/any forwarded MC port: no separate HTTP port is involved.
 *
 * <p>Sent by the client after {@link S2CManifestSyncPacket} for every missing/stale local file
 * (and again on transfer timeout — a re-request RESTARTS the transfer from chunk 0). The server
 * answers with a throttled stream of {@link S2CFileChunkPacket}s (8 chunks/tick/player, background
 * queue on the server tick).
 *
 * <p>Validated server-side ({@link AudioFileTransferManager#requestFile}): alive/non-spectator
 * sender, subsystem enabled, id regex + Windows-reserved-name rejection, the id must resolve to a
 * REAL catalog track (never a filesystem path), per-file 1 GiB cap, and the per-player queue cap
 * (the blanket request cooldown was removed in B1; only a full-queue probe log is throttled).
 * Invalid/duplicate/spam requests are silently dropped (the client retries on timeout).
 */
public record C2SFileRequestPacket(String id) {

    /** Wire bound for the track id — same cap as the manifest/GUI ({@code SoundTrack.MAX_ID_LENGTH}). */
    public static final int MAX_ID_LENGTH = 64;

    public static void encode(final C2SFileRequestPacket p, final FriendlyByteBuf buf) {
        buf.writeUtf(p.id, MAX_ID_LENGTH);
    }

    public static C2SFileRequestPacket decode(final FriendlyByteBuf buf) {
        return new C2SFileRequestPacket(buf.readUtf(MAX_ID_LENGTH));
    }

    public static void handle(final C2SFileRequestPacket packet, final Supplier<NetworkEvent.Context> ctx) {
        final NetworkEvent.Context context = ctx.get();
        context.enqueueWork(() -> {
            final ServerPlayer sender = context.getSender();
            if (sender == null || !sender.isAlive() || sender.isSpectator()) {
                return;
            }
            AudioFileTransferManager.requestFile(sender, packet.id());
        });
        context.setPacketHandled(true);
    }
}