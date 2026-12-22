package com.physmod.postfx.network;

import com.physmod.postfx.model.PostFxPreset;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.fml.DistExecutor;
import net.minecraftforge.network.NetworkEvent;

import java.util.function.Supplier;

/** S2C: removes a custom preset ID from the client's cached library. */
public record S2CPresetRemovePacket(String presetId) {

    public static void encode(final S2CPresetRemovePacket msg, final FriendlyByteBuf buf) {
        buf.writeUtf(msg.presetId == null ? "" : msg.presetId, PostFxPreset.MAX_ID_LEN);
    }

    public static S2CPresetRemovePacket decode(final FriendlyByteBuf buf) {
        return new S2CPresetRemovePacket(buf.readUtf(PostFxPreset.MAX_ID_LEN));
    }

    public static void handle(final S2CPresetRemovePacket msg, final Supplier<NetworkEvent.Context> ctx) {
        final NetworkEvent.Context context = ctx.get();
        if (!context.getDirection().getReceptionSide().isClient()) {
            context.setPacketHandled(true);
            return;
        }
        context.enqueueWork(() -> DistExecutor.unsafeRunWhenOn(Dist.CLIENT,
                () -> () -> com.physmod.postfx.client.ClientPostFxManager.onPresetRemove(msg.presetId)));
        context.setPacketHandled(true);
    }
}
