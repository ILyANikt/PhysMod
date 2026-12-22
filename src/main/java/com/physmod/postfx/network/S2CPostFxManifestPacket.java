package com.physmod.postfx.network;

import com.physmod.postfx.pack.PostFxAssetCatalog;
import io.netty.handler.codec.DecoderException;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.fml.DistExecutor;
import net.minecraftforge.network.NetworkEvent;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;

/**
 * S2C: manifest of all server-side custom PostFX assets under {@code frontmine/postfx/{shaders,overlays,luts}}.
 *
 * <p>Sent on player login and broadcast whenever the server catalog changes (watcher or
 * {@code /fm fx reload}). The client compares each entry against its local
 * {@code frontmine/postfx/} cache via SHA-1, loads up-to-date assets immediately, prunes removed
 * managed files, and requests missing/changed files over the MC connection via
 * {@link C2SPostFxFileRequestPacket}.
 *
 * <p>Dedicated-server safe: client code is invoked exclusively via {@link DistExecutor}.
 */
public record S2CPostFxManifestPacket(String fingerprint, List<Entry> entries) {

    public static final int MAX_ENTRIES = PostFxAssetCatalog.MAX_ASSETS;
    public static final int MAX_ID_LENGTH = PostFxAssetCatalog.MAX_ID_LENGTH;
    public static final int MAX_KEY_LENGTH = PostFxAssetCatalog.MAX_KEY_LENGTH;
    public static final int MAX_SHA1_LENGTH = 40;

    /** Immutable wire description of a single PostFX asset. */
    public record Entry(
            PostFxAssetCatalog.AssetKind kind,
            String id,
            String relativeKey,
            long sizeBytes,
            String sha1
    ) {
    }

    public S2CPostFxManifestPacket {
        fingerprint = fingerprint == null ? "" : fingerprint;
        entries = List.copyOf(entries);
    }

    public static S2CPostFxManifestPacket fromCatalog(final PostFxAssetCatalog.Catalog catalog) {
        final List<PostFxAssetCatalog.AssetEntry> src = catalog.entries();
        final List<Entry> out = new ArrayList<>(Math.min(src.size(), MAX_ENTRIES));
        for (final PostFxAssetCatalog.AssetEntry e : src) {
            if (out.size() >= MAX_ENTRIES) {
                break;
            }
            out.add(new Entry(e.kind(), e.id(), e.relativeKey(), e.sizeBytes(), e.sha1()));
        }
        return new S2CPostFxManifestPacket(catalog.fingerprint(), out);
    }

    public static void encode(final S2CPostFxManifestPacket msg, final FriendlyByteBuf buf) {
        buf.writeUtf(msg.fingerprint, MAX_SHA1_LENGTH);
        final int count = Math.min(msg.entries.size(), MAX_ENTRIES);
        buf.writeVarInt(count);
        for (int i = 0; i < count; i++) {
            final Entry e = msg.entries.get(i);
            buf.writeByte(e.kind().kindId());
            buf.writeUtf(e.id(), MAX_ID_LENGTH);
            buf.writeUtf(e.relativeKey(), MAX_KEY_LENGTH);
            buf.writeVarLong(e.sizeBytes());
            buf.writeUtf(e.sha1(), MAX_SHA1_LENGTH);
        }
    }

    public static S2CPostFxManifestPacket decode(final FriendlyByteBuf buf) {
        final String fingerprint = buf.readUtf(MAX_SHA1_LENGTH);
        if (!fingerprint.isEmpty() && !PostFxAssetCatalog.isValidSha1(fingerprint)) {
            throw new DecoderException("Invalid PostFX manifest fingerprint: " + fingerprint);
        }
        final int count = buf.readVarInt();
        if (count < 0 || count > MAX_ENTRIES) {
            throw new DecoderException("PostFX manifest entry count out of range: " + count);
        }
        final List<Entry> entries = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            final byte kindId = buf.readByte();
            final PostFxAssetCatalog.AssetKind kind = PostFxAssetCatalog.AssetKind.fromId(kindId);
            if (kind == null) {
                throw new DecoderException("Invalid PostFX asset kind id: " + kindId);
            }
            final String id = buf.readUtf(MAX_ID_LENGTH);
            final String relativeKey = buf.readUtf(MAX_KEY_LENGTH);
            final long sizeBytes = buf.readVarLong();
            final String sha1 = buf.readUtf(MAX_SHA1_LENGTH);
            if (!PostFxAssetCatalog.isValidId(id)
                    || !PostFxAssetCatalog.isValidKey(relativeKey)
                    || !relativeKey.equals(PostFxAssetCatalog.makeKey(kind, id))
                    || sizeBytes <= 0L
                    || sizeBytes > kind.maxSizeBytes()
                    || sizeBytes > PostFxAssetCatalog.MAX_ANY_ASSET_BYTES
                    || !PostFxAssetCatalog.isValidSha1(sha1)) {
                throw new DecoderException("Invalid PostFX manifest entry: key=" + relativeKey
                        + " size=" + sizeBytes + " sha1=" + sha1);
            }
            entries.add(new Entry(kind, id, relativeKey, sizeBytes, sha1));
        }
        return new S2CPostFxManifestPacket(fingerprint, entries);
    }

    public static void handle(final S2CPostFxManifestPacket msg, final Supplier<NetworkEvent.Context> ctx) {
        final NetworkEvent.Context context = ctx.get();
        if (!context.getDirection().getReceptionSide().isClient()) {
            context.setPacketHandled(true);
            return;
        }
        context.enqueueWork(() -> DistExecutor.unsafeRunWhenOn(Dist.CLIENT,
                () -> () -> com.physmod.postfx.client.ClientPostFxSync.onManifest(msg)));
        context.setPacketHandled(true);
    }
}
