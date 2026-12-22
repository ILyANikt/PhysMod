package com.physmod.postfx.network;

import com.physmod.postfx.pack.PostFxAssetCatalog;
import io.netty.handler.codec.DecoderException;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.fml.DistExecutor;
import net.minecraftforge.network.NetworkEvent;

import java.util.function.Supplier;

/**
 * S2C: one 16 KiB chunk of a server-side custom PostFX asset streamed over the MC connection.
 *
 * <p>Enforces strict pre-allocation wire bounds ({@code data.length <= 16384},
 * {@code totalChunks <= 2048}, {@code totalSize <= 16 MiB}, {@code key <= 96}, {@code sha1 <= 40})
 * and exact chunk-count / chunk-size consistency on decode.
 *
 * <p>Dedicated-server safe: client code is invoked exclusively via {@link DistExecutor}.
 */
public record S2CPostFxFileChunkPacket(
        String relativeKey,
        int seq,
        int totalChunks,
        long totalSize,
        String sha1,
        byte[] data
) {

    public static final int CHUNK_BYTES = 16 * 1024;
    public static final int MAX_TOTAL_CHUNKS = 2048;
    public static final long MAX_TOTAL_SIZE = PostFxAssetCatalog.MAX_ANY_ASSET_BYTES;
    public static final int MAX_KEY_LENGTH = PostFxAssetCatalog.MAX_KEY_LENGTH;
    public static final int MAX_SHA1_LENGTH = 40;

    public static void encode(final S2CPostFxFileChunkPacket msg, final FriendlyByteBuf buf) {
        buf.writeUtf(msg.relativeKey, MAX_KEY_LENGTH);
        buf.writeVarInt(msg.seq);
        buf.writeVarInt(msg.totalChunks);
        buf.writeVarLong(msg.totalSize);
        buf.writeUtf(msg.sha1, MAX_SHA1_LENGTH);
        buf.writeByteArray(msg.data);
    }

    public static S2CPostFxFileChunkPacket decode(final FriendlyByteBuf buf) {
        final String relativeKey = buf.readUtf(MAX_KEY_LENGTH);
        final int seq = buf.readVarInt();
        final int totalChunks = buf.readVarInt();
        final long totalSize = buf.readVarLong();
        final String sha1 = buf.readUtf(MAX_SHA1_LENGTH);
        // readByteArray(CHUNK_BYTES) rejects oversized length prefixes BEFORE allocating.
        final byte[] data = buf.readByteArray(CHUNK_BYTES);

        if (!PostFxAssetCatalog.isValidKey(relativeKey)
                || seq < 0
                || totalChunks < 1
                || totalChunks > MAX_TOTAL_CHUNKS
                || seq >= totalChunks
                || totalSize <= 0L
                || totalSize > MAX_TOTAL_SIZE
                || (totalSize + CHUNK_BYTES - 1L) / CHUNK_BYTES != totalChunks
                || data.length == 0
                || data.length > CHUNK_BYTES
                || !PostFxAssetCatalog.isValidSha1(sha1)) {
            throw new DecoderException("PostFX FileChunk out of bounds: key=" + relativeKey
                    + " seq=" + seq + "/" + totalChunks
                    + " totalSize=" + totalSize + " bytes=" + data.length);
        }
        final int expectedLen = (int) Math.min(CHUNK_BYTES, totalSize - (long) seq * CHUNK_BYTES);
        if (data.length != expectedLen) {
            throw new DecoderException("PostFX FileChunk length mismatch: key=" + relativeKey
                    + " seq=" + seq + "/" + totalChunks
                    + " expected=" + expectedLen + " actual=" + data.length);
        }
        return new S2CPostFxFileChunkPacket(relativeKey, seq, totalChunks, totalSize, sha1, data);
    }

    public static void handle(final S2CPostFxFileChunkPacket msg, final Supplier<NetworkEvent.Context> ctx) {
        final NetworkEvent.Context context = ctx.get();
        if (!context.getDirection().getReceptionSide().isClient()) {
            context.setPacketHandled(true);
            return;
        }
        context.enqueueWork(() -> DistExecutor.unsafeRunWhenOn(Dist.CLIENT,
                () -> () -> com.physmod.postfx.client.ClientPostFxReceiver.onChunk(msg)));
        context.setPacketHandled(true);
    }
}
