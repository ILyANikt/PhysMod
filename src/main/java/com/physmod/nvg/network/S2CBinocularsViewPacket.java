package com.physmod.nvg.network;

import net.minecraft.network.FriendlyByteBuf;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.fml.DistExecutor;
import net.minecraftforge.network.NetworkEvent;

import java.util.function.Supplier;

/**
 * S2C: Replicates another player's binoculars glassing-view flag to observing clients so the
 * two-handed glassing pose is shown/cleared independently of the (vanilla-synced) using-item state.
 * Dedicated-server safe (zero direct client imports).
 */
public record S2CBinocularsViewPacket(int playerEntityId, boolean active) {

    public static void encode(final S2CBinocularsViewPacket msg, final FriendlyByteBuf buf) {
        buf.writeVarInt(msg.playerEntityId);
        buf.writeBoolean(msg.active);
    }

    public static S2CBinocularsViewPacket decode(final FriendlyByteBuf buf) {
        final int playerEntityId = buf.readVarInt();
        final boolean active = buf.readBoolean();
        return new S2CBinocularsViewPacket(playerEntityId, active);
    }

    public static void handle(final S2CBinocularsViewPacket msg, final Supplier<NetworkEvent.Context> ctx) {
        final NetworkEvent.Context context = ctx.get();
        context.enqueueWork(() -> DistExecutor.unsafeRunWhenOn(Dist.CLIENT,
                () -> () -> com.physmod.nvg.client.ClientBinocularsManager.onRemoteViewUpdate(
                        msg.playerEntityId,
                        msg.active
                )));
        context.setPacketHandled(true);
    }
}
