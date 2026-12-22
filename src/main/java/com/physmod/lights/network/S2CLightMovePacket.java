package com.physmod.lights.network;

import com.physmod.lights.client.ClientLightManager;
import com.physmod.lights.model.LightData;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.fml.DistExecutor;
import net.minecraftforge.network.NetworkEvent;

import java.util.function.Supplier;

/**
 * S2C: Instructs clients to smoothly interpolate a light from its current position to
 * {@code (targetX, targetY, targetZ)} over {@code durationTicks} using easing
 * ({@code smooth}, {@code linear}, {@code step}, or {@code bounce}), matching CustomLights
 * {@code /light move <id> <x> <y> <z> <easing> <time>}.
 */
public record S2CLightMovePacket(
        String id,
        double fromX, double fromY, double fromZ,
        double toX, double toY, double toZ,
        String easing,
        int durationTicks
) {

    public static void encode(final S2CLightMovePacket msg, final FriendlyByteBuf buf) {
        buf.writeUtf(msg.id == null ? "" : msg.id, LightData.MAX_ID_LEN);
        buf.writeDouble(msg.fromX);
        buf.writeDouble(msg.fromY);
        buf.writeDouble(msg.fromZ);
        buf.writeDouble(msg.toX);
        buf.writeDouble(msg.toY);
        buf.writeDouble(msg.toZ);
        buf.writeUtf(msg.easing == null ? "smooth" : msg.easing, 16);
        buf.writeVarInt(Math.max(1, msg.durationTicks));
    }

    public static S2CLightMovePacket decode(final FriendlyByteBuf buf) {
        return new S2CLightMovePacket(
                buf.readUtf(LightData.MAX_ID_LEN),
                buf.readDouble(), buf.readDouble(), buf.readDouble(),
                buf.readDouble(), buf.readDouble(), buf.readDouble(),
                buf.readUtf(16),
                buf.readVarInt()
        );
    }

    public static void handle(final S2CLightMovePacket msg, final Supplier<NetworkEvent.Context> ctx) {
        final NetworkEvent.Context context = ctx.get();
        context.enqueueWork(() -> DistExecutor.unsafeRunWhenOn(Dist.CLIENT, () -> () ->
                ClientLightManager.onMoveSlide(
                        msg.id,
                        msg.fromX, msg.fromY, msg.fromZ,
                        msg.toX, msg.toY, msg.toZ,
                        msg.easing,
                        msg.durationTicks)));
        context.setPacketHandled(true);
    }
}
