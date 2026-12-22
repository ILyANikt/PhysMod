package com.physmod.ambient.network;

import net.minecraft.network.FriendlyByteBuf;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.fml.DistExecutor;
import net.minecraftforge.network.NetworkEvent;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;

/**
 * S2C: the ambient audio MANIFEST — the delivery replacement for the removed resource pack.
 * Sent on player login and broadcast to every online player whenever the server library
 * ({@code frontmine/audio/}) changes (watcher / {@code /fm sound reload}).
 *
 * <p>Each entry is {@code (id, ext, sizeBytes, sha1)} of an ORIGINAL file. The client compares the
 * manifest against its local {@code frontmine/audio/} folder and requests missing/stale files OVER
 * THE MC CONNECTION ({@link C2SFileRequestPacket} → {@link S2CFileChunkPacket} stream — the round-6
 * PRIMARY channel, works through NAT/Docker). {@code urlBase} is EMPTY unless an explicit
 * {@code [ambient] publicHost}/{@code publicUrl} is configured; only then is HTTP
 * ({@code urlBase + id + "." + ext}, the {@code /files/<token>/} endpoint) available as a per-file
 * FALLBACK after MC-transfer retries are exhausted. With an empty urlBase the client never attempts
 * HTTP; AutoModpack-delivered local files are simply up to date at comparison time.
 *
 * <p>Handler touches client code only through {@link DistExecutor}, so this class is
 * dedicated-server safe.
 */
public record S2CManifestSyncPacket(String urlBase, List<Entry> entries) {

    /** One manifest entry: identity + freshness fingerprint of a library original. */
    public record Entry(String id, String ext, long sizeBytes, String sha1) {
    }

    /** Wire bound for the /files base URL (scheme + host + port + token). */
    public static final int MAX_URL_LENGTH = 512;
    /** Hard cap on manifest entries (the scan itself is bounded by maxRawSizeMiB). */
    public static final int MAX_ENTRIES = 8192;

    public static void encode(final S2CManifestSyncPacket p, final FriendlyByteBuf buf) {
        buf.writeUtf(p.urlBase, MAX_URL_LENGTH);
        buf.writeVarInt(p.entries.size());
        for (final Entry e : p.entries) {
            buf.writeUtf(e.id(), 64);
            buf.writeUtf(e.ext(), 8);
            buf.writeVarLong(e.sizeBytes());
            buf.writeUtf(e.sha1(), 40);
        }
    }

    public static S2CManifestSyncPacket decode(final FriendlyByteBuf buf) {
        final String urlBase = buf.readUtf(MAX_URL_LENGTH);
        final int size = buf.readVarInt();
        // W-1 (audio audit): an out-of-range count MUST fail the decode, never yield an EMPTY
        // manifest — ClientAudioSync's prune would then delete the whole local frontmine/audio/
        // library (including AutoModpack-delivered copies). Corrupt/hostile packet → disconnect,
        // not data loss.
        if (size < 0 || size > MAX_ENTRIES) {
            throw new io.netty.handler.codec.DecoderException("Manifest entry count out of range: " + size);
        }
        final List<Entry> entries = new ArrayList<>();
        for (int i = 0; i < size; i++) {
            final String id = buf.readUtf(64);
            final String ext = buf.readUtf(8);
            final long bytes = buf.readVarLong();
            final String sha1 = buf.readUtf(40);
            entries.add(new Entry(id, ext, bytes, sha1));
        }
        return new S2CManifestSyncPacket(urlBase, entries);
    }

    public static void handle(final S2CManifestSyncPacket packet, final Supplier<NetworkEvent.Context> ctx) {
        final NetworkEvent.Context context = ctx.get();
        context.enqueueWork(() -> DistExecutor.unsafeRunWhenOn(Dist.CLIENT,
                () -> () -> com.physmod.ambient.client.ClientAudioSync.onManifest(packet)));
        context.setPacketHandled(true);
    }
}
