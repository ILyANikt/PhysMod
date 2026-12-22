package com.physmod.structure.network;

import com.physmod.structure.StructureAnchorBlockEntity;
import io.netty.handler.codec.DecoderException;
import net.minecraft.core.BlockPos;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.world.phys.AABB;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.fml.DistExecutor;
import net.minecraftforge.network.NetworkEvent;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;

/**
 * S2C: instructs the client to open the detailed Structure Anchor editor with a full metadata
 * snapshot (role, bounds boxes, connectors, landmark name, zone group, saved facing) plus the
 * server-resolved landmark registration status and the dimension's active map id.
 * Dedicated-server safe via {@link DistExecutor}; the client opener additionally enforces
 * Creative mode.
 */
public record S2COpenAnchorEditorPacket(
        BlockPos pos,
        int roleId,
        List<AABB> boundsBoxes,
        List<StructureAnchorBlockEntity.Connector> connectors,
        String landmarkName,
        String zoneGroup,
        String templateRole,
        boolean landmarkRegistered,
        String registeredLandmarkName,
        String activeMapId,
        int savedFacing
) {

    public static void encode(final S2COpenAnchorEditorPacket msg, final FriendlyByteBuf buf) {
        buf.writeBlockPos(msg.pos);
        buf.writeByte(msg.roleId);
        buf.writeVarInt(msg.boundsBoxes.size());
        for (final AABB box : msg.boundsBoxes) {
            buf.writeDouble(box.minX);
            buf.writeDouble(box.minY);
            buf.writeDouble(box.minZ);
            buf.writeDouble(box.maxX);
            buf.writeDouble(box.maxY);
            buf.writeDouble(box.maxZ);
        }
        buf.writeVarInt(msg.connectors.size());
        for (final StructureAnchorBlockEntity.Connector c : msg.connectors) {
            c.toBuf(buf);
        }
        buf.writeUtf(msg.landmarkName == null ? "" : msg.landmarkName, StructureAnchorBlockEntity.MAX_NAME_LEN);
        buf.writeUtf(msg.zoneGroup == null ? "" : msg.zoneGroup, StructureAnchorBlockEntity.MAX_NAME_LEN);
        buf.writeUtf(msg.templateRole == null ? "" : msg.templateRole, 16);
        buf.writeBoolean(msg.landmarkRegistered);
        buf.writeUtf(msg.registeredLandmarkName == null ? "" : msg.registeredLandmarkName, StructureAnchorBlockEntity.MAX_NAME_LEN);
        buf.writeUtf(msg.activeMapId == null ? "" : msg.activeMapId, com.physmod.mapgen.model.MapTemplate.MAX_ID_LEN);
        buf.writeByte(msg.savedFacing);
    }

    public static S2COpenAnchorEditorPacket decode(final FriendlyByteBuf buf) {
        final BlockPos pos = buf.readBlockPos();
        final int roleId = buf.readByte();
        final int boxCount = buf.readVarInt();
        if (boxCount < 0 || boxCount > StructureAnchorBlockEntity.MAX_BOUNDS_BOXES) {
            throw new DecoderException("Anchor bounds box count out of range: " + boxCount);
        }
        final List<AABB> boxes = new ArrayList<>(boxCount);
        for (int i = 0; i < boxCount; i++) {
            boxes.add(new AABB(buf.readDouble(), buf.readDouble(), buf.readDouble(),
                    buf.readDouble(), buf.readDouble(), buf.readDouble()));
        }
        final int connCount = buf.readVarInt();
        if (connCount < 0 || connCount > StructureAnchorBlockEntity.MAX_CONNECTORS) {
            throw new DecoderException("Anchor connector count out of range: " + connCount);
        }
        final List<StructureAnchorBlockEntity.Connector> connectors = new ArrayList<>(connCount);
        for (int i = 0; i < connCount; i++) {
            connectors.add(StructureAnchorBlockEntity.Connector.fromBuf(buf));
        }
        final String name = buf.readUtf(StructureAnchorBlockEntity.MAX_NAME_LEN);
        final String zone = buf.readUtf(StructureAnchorBlockEntity.MAX_NAME_LEN);
        final String tplRole = buf.readUtf(16);
        final boolean landmarkRegistered = buf.readBoolean();
        final String registeredLandmarkName = buf.readUtf(StructureAnchorBlockEntity.MAX_NAME_LEN);
        final String activeMapId = buf.readUtf(com.physmod.mapgen.model.MapTemplate.MAX_ID_LEN);
        final int savedFacing = buf.readByte();
        return new S2COpenAnchorEditorPacket(pos, roleId, boxes, connectors, name, zone, tplRole,
                landmarkRegistered, registeredLandmarkName, activeMapId, savedFacing);
    }

    public static void handle(final S2COpenAnchorEditorPacket msg, final Supplier<NetworkEvent.Context> ctx) {
        final NetworkEvent.Context context = ctx.get();
        context.enqueueWork(() -> DistExecutor.unsafeRunWhenOn(Dist.CLIENT,
                () -> () -> com.physmod.structure.client.ClientAnchorOpener.open(
                        msg.pos, msg.roleId, msg.boundsBoxes, msg.connectors, msg.landmarkName,
                        msg.zoneGroup, msg.templateRole, msg.landmarkRegistered, msg.registeredLandmarkName,
                        msg.activeMapId, msg.savedFacing)));
        context.setPacketHandled(true);
    }
}
