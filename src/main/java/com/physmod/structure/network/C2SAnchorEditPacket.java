package com.physmod.structure.network;

import com.physmod.structure.AnchorRole;
import com.physmod.structure.StructureAnchorBlockEntity;
import com.physmod.util.EditorPermissions;
import io.netty.handler.codec.DecoderException;
import net.minecraft.core.BlockPos;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.phys.AABB;
import net.minecraftforge.network.NetworkEvent;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;

/**
 * C2S: full anchor metadata save from the detailed editor GUI (role, multi-box bounds, connectors,
 * landmark name, zone group). Validated server-side: Creative mode, edit cooldown, editor range,
 * loaded chunk, spawn protection / block-interaction protection ({@code Level.mayInteract}), anchor
 * existence, list caps and per-entry sanitization inside
 * {@link StructureAnchorBlockEntity#applyEditorSnapshot}.
 */
public record C2SAnchorEditPacket(
        BlockPos pos,
        int roleId,
        List<AABB> boundsBoxes,
        List<StructureAnchorBlockEntity.Connector> connectors,
        String landmarkName,
        String zoneGroup,
        String templateRole
) {

    public static void encode(final C2SAnchorEditPacket msg, final FriendlyByteBuf buf) {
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
    }

    public static C2SAnchorEditPacket decode(final FriendlyByteBuf buf) {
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
        return new C2SAnchorEditPacket(pos, roleId, boxes, connectors, name, zone, tplRole);
    }

    public static void handle(final C2SAnchorEditPacket msg, final Supplier<NetworkEvent.Context> ctx) {
        final NetworkEvent.Context context = ctx.get();
        context.enqueueWork(() -> {
            final ServerPlayer sender = context.getSender();
            if (!EditorPermissions.canUseEditor(sender) || !StructureNetwork.tryEdit(sender)) {
                return;
            }
            final ServerLevel level = sender.serverLevel();
            final BlockPos pos = msg.pos;
            // Editor range: the GUI is opened by RMB on the anchor, so saves must stay nearby.
            final double dx = (pos.getX() + 0.5d) - sender.getX();
            final double dy = (pos.getY() + 0.5d) - sender.getY();
            final double dz = (pos.getZ() + 0.5d) - sender.getZ();
            final double maxDist = StructureAnchorBlockEntity.MAX_BIND_RADIUS;
            if (dx * dx + dy * dy + dz * dz > maxDist * maxDist) {
                return;
            }
            // Never force-load distant chunks from a client packet.
            if (!level.isLoaded(pos)) {
                return;
            }
            // M2 (v0.1.44 audit): respect spawn protection / block-interaction protection (OP
            // bypass included) — Creative + range alone must not allow saving protected anchors.
            if (!level.mayInteract(sender, pos)) {
                return;
            }
            if (!(level.getBlockEntity(pos) instanceof StructureAnchorBlockEntity be)) {
                return;
            }
            be.applyEditorSnapshot(AnchorRole.byId(msg.roleId), msg.boundsBoxes, msg.connectors,
                    msg.landmarkName, msg.zoneGroup, com.physmod.mapgen.model.TemplateRole.byName(msg.templateRole));
        });
        context.setPacketHandled(true);
    }
}
