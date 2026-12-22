package com.physmod.ambient.network;

import com.physmod.ambient.pack.SoundLibrary;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.fml.DistExecutor;
import net.minecraftforge.network.NetworkEvent;

import java.util.function.Supplier;
import java.util.regex.Pattern;

/**
 * S2C: one chunk of an ambient audio ORIGINAL streamed over the EXISTING MC connection (round 6
 * primary delivery channel — works through NAT/Docker/any forwarded MC port). Sent by
 * {@code AudioFileTransferManager} in response to {@link C2SFileRequestPacket}, throttled to
 * 8 chunks/tick/player on the server tick.
 *
 * <p>Every chunk carries the WHOLE-file identity ({@code id}, {@code sizeBytes}, {@code sha1}) plus
 * its position ({@code seq} of {@code totalChunks}), so the client can assemble and verify without
 * any extra round-trip: bytes are appended to a unique per-transfer temp
 * {@code frontmine/audio/<id>.<ext>.mctmp<N>} in order, and after the last chunk the file is
 * size+SHA-1-verified and atomically moved into place. Chunks
 * arrive in order (TCP); a gap/mismatch or a stalled stream triggers a client re-request
 * ({@link C2SFileRequestPacket} restarts the transfer from chunk 0).
 *
 * <p>Wire bounds: payload ≤ {@value #CHUNK_BYTES} bytes (16 KiB — far below the 1 MiB play-phase
 * custom-payload limit), {@code totalChunks} ≤ {@value #MAX_CHUNKS} (1 GiB / 16 KiB),
 * {@code totalChunks} must equal {@code ceil(sizeBytes / CHUNK_BYTES)}, and {@code sha1} must be
 * EMPTY or exactly 40 lowercase hex chars (S3 audit fix — the manifest allows an empty sha1 for
 * size-only freshness, so empty stays legal here too) — an out-of-range or inconsistent packet
 * fails the decode (disconnect), never a silent partial assembly.
 *
 * <p>Handler touches client code only through {@link DistExecutor}, so this class is
 * dedicated-server safe.
 */
public record S2CFileChunkPacket(String id, int seq, int totalChunks, long sizeBytes, String sha1, byte[] data) {

    /** Maximum payload bytes per chunk (16 KiB). */
    public static final int CHUNK_BYTES = 16 * 1024;
    /** Maximum chunk count: the 1 GiB per-file cap ({@link SoundLibrary#MAX_FILE_BYTES}) / 16 KiB. */
    public static final int MAX_CHUNKS = (int) (SoundLibrary.MAX_FILE_BYTES / CHUNK_BYTES);
    /** Wire bound for the track id (same cap as the manifest). */
    public static final int MAX_ID_LENGTH = 64;
    /** S3 (audit): the whole-file SHA-1 must be 40 lowercase hex chars (or empty, as in the manifest). */
    private static final Pattern SHA1_HEX = Pattern.compile("[0-9a-f]{40}");

    public static void encode(final S2CFileChunkPacket p, final FriendlyByteBuf buf) {
        buf.writeUtf(p.id, MAX_ID_LENGTH);
        buf.writeVarInt(p.seq);
        buf.writeVarInt(p.totalChunks);
        buf.writeVarLong(p.sizeBytes);
        buf.writeUtf(p.sha1, 40);
        buf.writeByteArray(p.data);
    }

    public static S2CFileChunkPacket decode(final FriendlyByteBuf buf) {
        final String id = buf.readUtf(MAX_ID_LENGTH);
        final int seq = buf.readVarInt();
        final int totalChunks = buf.readVarInt();
        final long sizeBytes = buf.readVarLong();
        final String sha1 = buf.readUtf(40);
        // readByteArray(max) already rejects a length prefix above CHUNK_BYTES (DecoderException).
        final byte[] data = buf.readByteArray(CHUNK_BYTES);
        if (id.isEmpty() || seq < 0 || totalChunks < 1 || totalChunks > MAX_CHUNKS || seq >= totalChunks
                || sizeBytes <= 0 || sizeBytes > SoundLibrary.MAX_FILE_BYTES
                || (sizeBytes + CHUNK_BYTES - 1) / CHUNK_BYTES != totalChunks
                || data.length == 0 || data.length > CHUNK_BYTES
                || (!sha1.isEmpty() && !SHA1_HEX.matcher(sha1).matches())) {
            throw new io.netty.handler.codec.DecoderException("FileChunk out of bounds: id=" + id
                    + " seq=" + seq + "/" + totalChunks + " size=" + sizeBytes + " bytes=" + data.length
                    + " sha1=" + sha1);
        }
        return new S2CFileChunkPacket(id, seq, totalChunks, sizeBytes, sha1, data);
    }

    public static void handle(final S2CFileChunkPacket packet, final Supplier<NetworkEvent.Context> ctx) {
        final NetworkEvent.Context context = ctx.get();
        context.enqueueWork(() -> DistExecutor.unsafeRunWhenOn(Dist.CLIENT,
                () -> () -> com.physmod.ambient.client.ClientFileReceiver.onChunk(packet)));
        context.setPacketHandled(true);
    }
}