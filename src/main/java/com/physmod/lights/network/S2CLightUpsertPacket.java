package com.physmod.lights.network;

import com.physmod.lights.model.LightData;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.fml.DistExecutor;
import net.minecraftforge.network.NetworkEvent;

import java.util.function.Supplier;

/** S2C: live create/update of one decorative light source. */
public record S2CLightUpsertPacket(LightData light) {

    public static void encode(final S2CLightUpsertPacket msg, final FriendlyByteBuf buf) {
        msg.light.toBuf(buf);
    }

    public static S2CLightUpsertPacket decode(final FriendlyByteBuf buf) {
        return new S2CLightUpsertPacket(LightData.fromBuf(buf));
    }

    public static void handle(final S2CLightUpsertPacket msg, final Supplier<NetworkEvent.Context> ctx) {
        final NetworkEvent.Context context = ctx.get();
        context.enqueueWork(() -> DistExecutor.unsafeRunWhenOn(Dist.CLIENT,
                () -> () -> com.physmod.lights.client.ClientLightManager.onUpsert(msg.light)));
        context.setPacketHandled(true);
    }
}
