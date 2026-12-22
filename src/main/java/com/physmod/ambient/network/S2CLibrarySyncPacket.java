package com.physmod.ambient.network;

import net.minecraft.network.FriendlyByteBuf;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.fml.DistExecutor;
import net.minecraftforge.network.NetworkEvent;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;

/**
 * S2C: the ambient library catalog for the Sound Player GUI track list. Sent when the menu opens
 * (and may be re-sent on library changes). The handler only touches client code through
 * {@link DistExecutor}, so this class is safe on a dedicated server.
 */
public record S2CLibrarySyncPacket(List<TrackInfo> tracks) {

    /** One library track as shown in the GUI / used by the client playback engine (5.3b). */
    public record TrackInfo(String id, String category, boolean stereo, double durationSeconds,
                            String format, int channels, int sampleRate) {
    }

    public static void encode(final S2CLibrarySyncPacket packet, final FriendlyByteBuf buf) {
        buf.writeVarInt(packet.tracks.size());
        for (final TrackInfo track : packet.tracks) {
            buf.writeUtf(track.id(), 64);
            buf.writeUtf(track.category(), 64);
            buf.writeBoolean(track.stereo());
            buf.writeDouble(track.durationSeconds());
            buf.writeUtf(track.format(), 8);
            buf.writeVarInt(track.channels());
            buf.writeVarInt(track.sampleRate());
        }
    }

    public static S2CLibrarySyncPacket decode(final FriendlyByteBuf buf) {
        final int size = buf.readVarInt();
        // Strict reject (parity with S2CManifestSyncPacket W-1): a corrupt count must fail the
        // decode instead of silently yielding an empty catalog.
        if (size < 0 || size > 8192) {
            throw new io.netty.handler.codec.DecoderException("Library track count out of range: " + size);
        }
        final List<TrackInfo> tracks = new ArrayList<>();
        for (int i = 0; i < size; i++) {
            final String id = buf.readUtf(64);
            final String category = buf.readUtf(64);
            final boolean stereo = buf.readBoolean();
            final double duration = buf.readDouble();
            final String format = buf.readUtf(8);
            final int channels = buf.readVarInt();
            final int sampleRate = buf.readVarInt();
            tracks.add(new TrackInfo(id, category, stereo, duration, format, channels, sampleRate));
        }
        return new S2CLibrarySyncPacket(tracks);
    }

    public static void handle(final S2CLibrarySyncPacket packet, final Supplier<NetworkEvent.Context> contextSupplier) {
        final NetworkEvent.Context context = contextSupplier.get();
        context.enqueueWork(() -> DistExecutor.unsafeRunWhenOn(Dist.CLIENT,
                () -> () -> com.physmod.ambient.client.ClientAmbientCache.setLibrary(packet.tracks)));
        context.setPacketHandled(true);
    }
}