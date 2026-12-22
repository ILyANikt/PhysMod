package com.physmod.network;

import com.physmod.physics.handle.HandleHoldController;
import net.minecraft.core.BlockPos;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.server.level.ServerPlayer;
import net.minecraftforge.network.NetworkEvent;

import java.util.function.Supplier;

/**
 * C2S: start holding a handle. Mode is chosen at grab time (shift = mode 2; a handle on STATIC world
 * blocks is normalized to mode 1 — it pulls the player, there is no structure to move). The server
 * re-validates every gate (empty hand, chunk, handle block, ship for ship handles, distance,
 * cooldown — NO stance gate: grabbing mid-air is allowed) in {@link HandleHoldController#startHold};
 * on rejection an inactive
 * {@link S2CHandleHoldersPacket} entry is sent back so the optimistic client state clears.
 */
public record C2SHandleStartPacket(BlockPos pos, boolean mode2, double desiredRange) {
    public static void encode(final C2SHandleStartPacket packet, final FriendlyByteBuf buf) {
        buf.writeBlockPos(packet.pos);
        buf.writeBoolean(packet.mode2);
        buf.writeDouble(packet.desiredRange);
    }

    public static C2SHandleStartPacket decode(final FriendlyByteBuf buf) {
        return new C2SHandleStartPacket(buf.readBlockPos(), buf.readBoolean(), buf.readDouble());
    }

    public static void handle(final C2SHandleStartPacket packet, final Supplier<NetworkEvent.Context> contextSupplier) {
        final NetworkEvent.Context context = contextSupplier.get();
        context.enqueueWork(() -> {
            final ServerPlayer sender = context.getSender();
            if (sender == null || !Double.isFinite(packet.desiredRange)) {
                return;
            }
            final boolean accepted = HandleHoldController.startHold(sender, packet.pos, packet.mode2, packet.desiredRange);
            if (!accepted) {
                // Rejection ack: clears the client's optimistic local hold.
                ModNetwork.sendToPlayer(sender, S2CHandleHoldersPacket.single(
                        sender.getId(), packet.pos, packet.mode2, packet.desiredRange, false));
            }
        });
        context.setPacketHandled(true);
    }
}