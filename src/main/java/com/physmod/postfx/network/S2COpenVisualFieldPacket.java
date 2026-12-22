package com.physmod.postfx.network;

import com.physmod.ambient.zone.ZoneSet;
import com.physmod.postfx.model.VisualFieldConfig;
import net.minecraft.core.BlockPos;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.fml.DistExecutor;
import net.minecraftforge.network.NetworkEvent;

import java.util.function.Supplier;

/**
 * S2C: opens the client-side Visual Field UI/summary for the block at {@code pos}.
 * Dedicated-server safe via {@link DistExecutor}.
 */
public record S2COpenVisualFieldPacket(BlockPos pos, VisualFieldConfig config, int zoneCount) {

    public static void encode(final S2COpenVisualFieldPacket msg, final FriendlyByteBuf buf) {
        buf.writeBlockPos(msg.pos);
        msg.config.toBuf(buf);
        buf.writeVarInt(Math.max(0, Math.min(ZoneSet.MAX_ZONES, msg.zoneCount)));
    }

    public static S2COpenVisualFieldPacket decode(final FriendlyByteBuf buf) {
        final BlockPos pos = buf.readBlockPos().immutable();
        final VisualFieldConfig config = VisualFieldConfig.fromBuf(buf);
        final int count = Math.max(0, Math.min(ZoneSet.MAX_ZONES, buf.readVarInt()));
        return new S2COpenVisualFieldPacket(pos, config, count);
    }

    public static void handle(final S2COpenVisualFieldPacket msg, final Supplier<NetworkEvent.Context> ctx) {
        final NetworkEvent.Context context = ctx.get();
        if (!context.getDirection().getReceptionSide().isClient()) {
            context.setPacketHandled(true);
            return;
        }
        context.enqueueWork(() -> DistExecutor.unsafeRunWhenOn(Dist.CLIENT,
                () -> () -> com.physmod.postfx.client.ClientPostFxOpener.openVisualField(
                        msg.pos, msg.config, msg.zoneCount)));
        context.setPacketHandled(true);
    }
}
