package com.physmod.network;

import com.physmod.physics.rope.RopeManager;
import net.minecraft.core.BlockPos;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.server.level.ServerPlayer;
import net.minecraftforge.network.NetworkEvent;

import java.util.function.Supplier;

/**
 * C2S: detach the rope attached to a holder (shift-use with rope_coupling, or shift-use empty hand).
 * Server validates sender, reach and rope presence in {@link RopeManager#detach}; the coupling is
 * returned to the player and tracking clients receive a removal snapshot.
 */
public record C2SRopeDetachPacket(BlockPos pos) {
    public static void encode(final C2SRopeDetachPacket packet, final FriendlyByteBuf buf) {
        buf.writeBlockPos(packet.pos);
    }

    public static C2SRopeDetachPacket decode(final FriendlyByteBuf buf) {
        return new C2SRopeDetachPacket(buf.readBlockPos());
    }

    public static void handle(final C2SRopeDetachPacket packet, final Supplier<NetworkEvent.Context> contextSupplier) {
        final NetworkEvent.Context context = contextSupplier.get();
        context.enqueueWork(() -> {
            final ServerPlayer sender = context.getSender();
            if (sender == null) {
                return;
            }
            RopeManager.detach(sender, packet.pos);
        });
        context.setPacketHandled(true);
    }
}