package com.physmod.network;

import com.physmod.physics.rope.RopeManager;
import net.minecraft.core.BlockPos;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.server.level.ServerPlayer;
import net.minecraftforge.network.NetworkEvent;

import java.util.function.Supplier;

/**
 * C2S: attach a rope between two holders (client two-step selection: use rope_coupling on holder A,
 * then holder B). The server re-validates everything in {@link RopeManager#attach}: sender state,
 * coupling in the main hand, chunks, holder blocks + BEs, ships, distance limit, existing ropes and
 * player reach. Feedback is sent as a server-side actionbar message; the rope itself only appears
 * through the authoritative S2C snapshot.
 */
public record C2SRopeAttachPacket(BlockPos start, BlockPos end) {
    public static void encode(final C2SRopeAttachPacket packet, final FriendlyByteBuf buf) {
        buf.writeBlockPos(packet.start);
        buf.writeBlockPos(packet.end);
    }

    public static C2SRopeAttachPacket decode(final FriendlyByteBuf buf) {
        return new C2SRopeAttachPacket(buf.readBlockPos(), buf.readBlockPos());
    }

    public static void handle(final C2SRopeAttachPacket packet, final Supplier<NetworkEvent.Context> contextSupplier) {
        final NetworkEvent.Context context = contextSupplier.get();
        context.enqueueWork(() -> {
            final ServerPlayer sender = context.getSender();
            if (sender == null) {
                return;
            }
            RopeManager.attach(sender, packet.start, packet.end);
        });
        context.setPacketHandled(true);
    }
}