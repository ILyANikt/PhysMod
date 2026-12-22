package com.physmod.postfx.network;

import com.physmod.postfx.pack.PostFxAssetCatalog;
import com.physmod.postfx.pack.PostFxFileTransferManager;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.server.level.ServerPlayer;
import net.minecraftforge.network.NetworkEvent;

import java.util.function.Supplier;

/**
 * C2S: requests a single server-cataloged PostFX asset (identified strictly by its canonical
 * relative key, e.g. {@code shaders/rain.fsh}, {@code overlays/visor.png}, {@code luts/noir.png})
 * to be streamed over the MC connection via {@link S2CPostFxFileChunkPacket}.
 *
 * <p>Server-side handler validates sender identity/liveness and resolves strictly through
 * {@link PostFxFileTransferManager#requestFile(ServerPlayer, String)}.
 */
public record C2SPostFxFileRequestPacket(String relativeKey) {

    public static final int MAX_KEY_LENGTH = PostFxAssetCatalog.MAX_KEY_LENGTH;

    public C2SPostFxFileRequestPacket {
        relativeKey = relativeKey == null ? "" : relativeKey;
    }

    public static void encode(final C2SPostFxFileRequestPacket msg, final FriendlyByteBuf buf) {
        buf.writeUtf(msg.relativeKey, MAX_KEY_LENGTH);
    }

    public static C2SPostFxFileRequestPacket decode(final FriendlyByteBuf buf) {
        return new C2SPostFxFileRequestPacket(buf.readUtf(MAX_KEY_LENGTH));
    }

    public static void handle(final C2SPostFxFileRequestPacket msg, final Supplier<NetworkEvent.Context> ctx) {
        final NetworkEvent.Context context = ctx.get();
        if (!context.getDirection().getReceptionSide().isServer()) {
            context.setPacketHandled(true);
            return;
        }
        context.enqueueWork(() -> {
            final ServerPlayer sender = context.getSender();
            if (sender == null || sender.hasDisconnected()) {
                return;
            }
            PostFxFileTransferManager.requestFile(sender, msg.relativeKey());
        });
        context.setPacketHandled(true);
    }
}
