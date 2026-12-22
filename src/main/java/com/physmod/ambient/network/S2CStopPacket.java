package com.physmod.ambient.network;

import net.minecraft.core.BlockPos;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.fml.DistExecutor;
import net.minecraftforge.network.NetworkEvent;

import java.util.function.Supplier;

/**
 * S2C: notification that the server stopped a player's ambient for a Sound Player position.
 *
 * <p>The <b>audible</b> stop is the {@code S2CClientSoundStopPacket} emitted by
 * {@code PlaybackEngine} to the client javax.sound engine; this custom packet is a client-side state
 * hook (records the stopped position in {@code ClientAmbientCache}) used by the GUI. Handler
 * references client code only through {@link DistExecutor}.
 */
public record S2CStopPacket(BlockPos pos) {

    public static void encode(final S2CStopPacket packet, final FriendlyByteBuf buf) {
        buf.writeBlockPos(packet.pos);
    }

    public static S2CStopPacket decode(final FriendlyByteBuf buf) {
        return new S2CStopPacket(buf.readBlockPos());
    }

    public static void handle(final S2CStopPacket packet, final Supplier<NetworkEvent.Context> contextSupplier) {
        final NetworkEvent.Context context = contextSupplier.get();
        context.enqueueWork(() -> DistExecutor.unsafeRunWhenOn(Dist.CLIENT,
                () -> () -> com.physmod.ambient.client.ClientAmbientCache.noteStopped(packet.pos)));
        context.setPacketHandled(true);
    }
}