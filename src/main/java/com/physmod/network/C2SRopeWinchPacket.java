package com.physmod.network;

import com.physmod.physics.rope.RopeManager;
import net.minecraft.core.BlockPos;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.server.level.ServerPlayer;
import net.minecraftforge.network.NetworkEvent;

import java.util.function.Supplier;

/**
 * C2S: manual winch step — empty-hand use on a winch extends the rope by one segment, shift-use
 * retracts by one. Server validates reach, winch block, rope presence, length bounds and the
 * stretch gate ({@code rope.stretchPercent}) in {@link RopeManager#winch}. Redstone auto drive is
 * fully server-side and needs no packet.
 */
public record C2SRopeWinchPacket(BlockPos pos, boolean extend) {
    public static void encode(final C2SRopeWinchPacket packet, final FriendlyByteBuf buf) {
        buf.writeBlockPos(packet.pos);
        buf.writeBoolean(packet.extend);
    }

    public static C2SRopeWinchPacket decode(final FriendlyByteBuf buf) {
        return new C2SRopeWinchPacket(buf.readBlockPos(), buf.readBoolean());
    }

    public static void handle(final C2SRopeWinchPacket packet, final Supplier<NetworkEvent.Context> contextSupplier) {
        final NetworkEvent.Context context = contextSupplier.get();
        context.enqueueWork(() -> {
            final ServerPlayer sender = context.getSender();
            if (sender == null) {
                return;
            }
            RopeManager.winch(sender, packet.pos, packet.extend);
        });
        context.setPacketHandled(true);
    }
}