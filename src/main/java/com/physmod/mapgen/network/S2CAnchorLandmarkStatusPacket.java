package com.physmod.mapgen.network;

import com.physmod.structure.StructureAnchorBlockEntity;
import net.minecraft.core.BlockPos;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.fml.DistExecutor;
import net.minecraftforge.network.NetworkEvent;

import java.util.function.Supplier;

/**
 * S2C: landmark-registration status of one anchor (sent after a GUI Register attempt, success or
 * failure). Updates an already-open {@code AnchorEditorScreen} for the SAME anchor in place —
 * never opens a screen. Dedicated-server safe via {@link DistExecutor}.
 */
public record S2CAnchorLandmarkStatusPacket(BlockPos pos, boolean registered, String landmarkName) {

    public static void encode(final S2CAnchorLandmarkStatusPacket msg, final FriendlyByteBuf buf) {
        buf.writeBlockPos(msg.pos);
        buf.writeBoolean(msg.registered);
        buf.writeUtf(msg.landmarkName == null ? "" : msg.landmarkName, StructureAnchorBlockEntity.MAX_NAME_LEN);
    }

    public static S2CAnchorLandmarkStatusPacket decode(final FriendlyByteBuf buf) {
        final BlockPos pos = buf.readBlockPos();
        final boolean registered = buf.readBoolean();
        final String name = buf.readUtf(StructureAnchorBlockEntity.MAX_NAME_LEN);
        return new S2CAnchorLandmarkStatusPacket(pos, registered, name);
    }

    public static void handle(final S2CAnchorLandmarkStatusPacket msg, final Supplier<NetworkEvent.Context> ctx) {
        final NetworkEvent.Context context = ctx.get();
        context.enqueueWork(() -> DistExecutor.unsafeRunWhenOn(Dist.CLIENT,
                () -> () -> com.physmod.structure.client.ClientAnchorOpener.updateLandmarkStatus(
                        msg.pos, msg.registered, msg.landmarkName)));
        context.setPacketHandled(true);
    }
}