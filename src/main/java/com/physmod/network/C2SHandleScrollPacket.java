package com.physmod.network;

import com.physmod.physics.handle.HandleHoldController;
import net.minecraft.core.BlockPos;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.server.level.ServerPlayer;
import net.minecraftforge.network.NetworkEvent;

import java.util.function.Supplier;

/**
 * C2S: scroll / W-S range update, doubles as the hold keepalive (refreshes the server TTL).
 * The server clamps {@code desiredRange} to the mode-specific bounds and ignores packets whose
 * position does not match the sender's current hold.
 */
public record C2SHandleScrollPacket(BlockPos pos, double desiredRange) {
    public static void encode(final C2SHandleScrollPacket packet, final FriendlyByteBuf buf) {
        buf.writeBlockPos(packet.pos);
        buf.writeDouble(packet.desiredRange);
    }

    public static C2SHandleScrollPacket decode(final FriendlyByteBuf buf) {
        return new C2SHandleScrollPacket(buf.readBlockPos(), buf.readDouble());
    }

    public static void handle(final C2SHandleScrollPacket packet, final Supplier<NetworkEvent.Context> contextSupplier) {
        final NetworkEvent.Context context = contextSupplier.get();
        context.enqueueWork(() -> {
            final ServerPlayer sender = context.getSender();
            if (sender == null || !Double.isFinite(packet.desiredRange)) {
                return;
            }
            HandleHoldController.updateRange(sender, packet.pos, packet.desiredRange);
        });
        context.setPacketHandled(true);
    }
}