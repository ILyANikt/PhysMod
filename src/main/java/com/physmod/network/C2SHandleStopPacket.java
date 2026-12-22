package com.physmod.network;

import com.physmod.physics.handle.HandleHoldController;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.server.level.ServerPlayer;
import net.minecraftforge.network.NetworkEvent;

import java.util.function.Supplier;

/**
 * C2S: release the current handle hold (attack key / explicit stop). The server detaches the mode 2
 * continuous PD spring and clears the hold; mode 1 simply stops the client-side steering. No velocity
 * is transferred to the player on release — the original {@code main} has no release velocity transfer
 * (the earlier "mode 1 releases transfer velocity" behavior was removed in the bug 7 redesign).
 */
public record C2SHandleStopPacket() {
    public static void encode(final C2SHandleStopPacket packet, final FriendlyByteBuf buf) {
        // no payload
    }

    public static C2SHandleStopPacket decode(final FriendlyByteBuf buf) {
        return new C2SHandleStopPacket();
    }

    public static void handle(final C2SHandleStopPacket packet, final Supplier<NetworkEvent.Context> contextSupplier) {
        final NetworkEvent.Context context = contextSupplier.get();
        context.enqueueWork(() -> {
            final ServerPlayer sender = context.getSender();
            if (sender != null) {
                HandleHoldController.stopHold(sender);
            }
        });
        context.setPacketHandled(true);
    }
}