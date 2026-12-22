package com.physmod.lights.network;

import com.physmod.lights.model.LightData;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.fml.DistExecutor;
import net.minecraftforge.network.NetworkEvent;

import java.util.function.Supplier;

/** S2C: removes a light by id (or clears all lights in the current dimension when {@code id} is empty). */
public record S2CLightRemovePacket(String id) {

    public static void encode(final S2CLightRemovePacket msg, final FriendlyByteBuf buf) {
        buf.writeUtf(msg.id == null ? "" : msg.id, LightData.MAX_ID_LEN);
    }

    public static S2CLightRemovePacket decode(final FriendlyByteBuf buf) {
        return new S2CLightRemovePacket(buf.readUtf(LightData.MAX_ID_LEN));
    }

    public static void handle(final S2CLightRemovePacket msg, final Supplier<NetworkEvent.Context> ctx) {
        final NetworkEvent.Context context = ctx.get();
        context.enqueueWork(() -> DistExecutor.unsafeRunWhenOn(Dist.CLIENT,
                () -> () -> com.physmod.lights.client.ClientLightManager.onRemove(msg.id)));
        context.setPacketHandled(true);
    }
}
