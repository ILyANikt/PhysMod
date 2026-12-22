package com.physmod.nvg.network;

import net.minecraft.network.FriendlyByteBuf;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.fml.DistExecutor;
import net.minecraftforge.network.NetworkEvent;

import java.util.function.Supplier;

/**
 * S2C: Replicates another player's active Digital Tactical Binoculars IR Laser Rangefinder beam
 * and target coordinates to observing clients. Dedicated-server safe (zero direct client imports).
 */
public record S2CBinocularsLaserPacket(
        int playerEntityId,
        boolean active,
        double hitX,
        double hitY,
        double hitZ,
        boolean hasHit
) {

    public static void encode(final S2CBinocularsLaserPacket msg, final FriendlyByteBuf buf) {
        buf.writeVarInt(msg.playerEntityId);
        buf.writeBoolean(msg.active);
        buf.writeDouble(msg.hitX);
        buf.writeDouble(msg.hitY);
        buf.writeDouble(msg.hitZ);
        buf.writeBoolean(msg.hasHit);
    }

    public static S2CBinocularsLaserPacket decode(final FriendlyByteBuf buf) {
        final int playerEntityId = buf.readVarInt();
        final boolean active = buf.readBoolean();
        final double hitX = buf.readDouble();
        final double hitY = buf.readDouble();
        final double hitZ = buf.readDouble();
        final boolean hasHit = buf.readBoolean();
        return new S2CBinocularsLaserPacket(playerEntityId, active, hitX, hitY, hitZ, hasHit);
    }

    public static void handle(final S2CBinocularsLaserPacket msg, final Supplier<NetworkEvent.Context> ctx) {
        final NetworkEvent.Context context = ctx.get();
        context.enqueueWork(() -> DistExecutor.unsafeRunWhenOn(Dist.CLIENT,
                () -> () -> com.physmod.nvg.client.ClientBinocularsManager.onRemoteLaserUpdate(
                        msg.playerEntityId,
                        msg.active,
                        msg.hitX,
                        msg.hitY,
                        msg.hitZ,
                        msg.hasHit
                )));
        context.setPacketHandled(true);
    }
}
