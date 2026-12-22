package com.physmod.postfx.network;

import com.physmod.postfx.model.PostFxPreset;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.fml.DistExecutor;
import net.minecraftforge.network.NetworkEvent;

import java.util.function.Supplier;

/** S2C: inserts or updates a single preset in the client's cached library. */
public record S2CPresetUpsertPacket(PostFxPreset preset) {

    public static void encode(final S2CPresetUpsertPacket msg, final FriendlyByteBuf buf) {
        msg.preset.toBuf(buf);
    }

    public static S2CPresetUpsertPacket decode(final FriendlyByteBuf buf) {
        return new S2CPresetUpsertPacket(PostFxPreset.fromBuf(buf));
    }

    public static void handle(final S2CPresetUpsertPacket msg, final Supplier<NetworkEvent.Context> ctx) {
        final NetworkEvent.Context context = ctx.get();
        if (!context.getDirection().getReceptionSide().isClient()) {
            context.setPacketHandled(true);
            return;
        }
        context.enqueueWork(() -> DistExecutor.unsafeRunWhenOn(Dist.CLIENT,
                () -> () -> com.physmod.postfx.client.ClientPostFxManager.onPresetUpsert(msg.preset)));
        context.setPacketHandled(true);
    }
}
