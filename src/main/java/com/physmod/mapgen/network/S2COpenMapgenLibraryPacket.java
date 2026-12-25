package com.physmod.mapgen.network;

import com.physmod.mapgen.data.TemplateLibrary;
import com.physmod.mapgen.model.MapTemplate;
import io.netty.handler.codec.DecoderException;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.fml.DistExecutor;
import net.minecraftforge.network.NetworkEvent;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;

/**
 * S2C: opens (or refreshes) the mapgen template library GUI with a lightweight index snapshot —
 * the same payload the {@code template list} command prints, no block data — plus the dimension's
 * active map id and the known map ids (footer map selector). Dedicated-server safe via
 * {@link DistExecutor}; the client opener additionally enforces Creative mode and updates an
 * already-open {@code MapgenLibraryScreen} in place (preserving rot/mirror selection).
 */
public record S2COpenMapgenLibraryPacket(List<LibraryEntry> entries, String activeMapId, List<String> mapIds) {

    /** Client-side summary row (mirrors {@link TemplateLibrary.IndexEntry}; no payload). */
    public record LibraryEntry(
            String id, String zone, String role,
            int sizeX, int sizeY, int sizeZ,
            int blockCount, int connectorCount, int boundsCount, int entityCount, int subsystemCount,
            double weight, int quota, String landmarkName, String variantGroup,
            List<String> socketTags
    ) {
        public LibraryEntry(String id, String zone, String role,
                            int sizeX, int sizeY, int sizeZ,
                            int blockCount, int connectorCount, int boundsCount, int entityCount, int subsystemCount,
                            double weight, int quota, String landmarkName, String variantGroup) {
            this(id, zone, role, sizeX, sizeY, sizeZ,
                    blockCount, connectorCount, boundsCount, entityCount, subsystemCount,
                    weight, quota, landmarkName, variantGroup, List.of());
        }
    }

    /** Builds the snapshot from the live server library index + map context (server thread). */
    public static S2COpenMapgenLibraryPacket fromLibrary(final TemplateLibrary lib,
                                                         final com.physmod.mapgen.data.MapgenSavedData data) {
        final List<LibraryEntry> entries = new ArrayList<>();
        for (final TemplateLibrary.IndexEntry e : lib.entries()) {
            entries.add(new LibraryEntry(e.id, e.zone, e.role.serialName(),
                    e.sizeX, e.sizeY, e.sizeZ,
                    e.blockCount, e.connectorCount, e.boundsCount, e.entityCount, e.subsystemCount,
                    e.weight, e.quota, e.landmarkName, e.variantGroup,
                    e.socketTags == null ? List.of() : List.copyOf(e.socketTags)));
        }
        return new S2COpenMapgenLibraryPacket(entries, data.activeMapId(), new ArrayList<>(data.mapIds()));
    }

    public static void encode(final S2COpenMapgenLibraryPacket msg, final FriendlyByteBuf buf) {
        buf.writeVarInt(msg.entries.size());
        for (final LibraryEntry e : msg.entries) {
            buf.writeUtf(e.id, MapTemplate.MAX_ID_LEN);
            buf.writeUtf(e.zone, MapTemplate.MAX_ID_LEN);
            buf.writeUtf(e.role, 16);
            buf.writeVarInt(e.sizeX);
            buf.writeVarInt(e.sizeY);
            buf.writeVarInt(e.sizeZ);
            buf.writeVarInt(e.blockCount);
            buf.writeVarInt(e.connectorCount);
            buf.writeVarInt(e.boundsCount);
            buf.writeVarInt(e.entityCount);
            buf.writeVarInt(e.subsystemCount);
            buf.writeDouble(e.weight);
            buf.writeVarInt(e.quota);
            buf.writeUtf(e.landmarkName, MapTemplate.MAX_ID_LEN);
            buf.writeUtf(e.variantGroup == null ? "" : e.variantGroup, MapTemplate.MAX_ID_LEN);
            final List<String> tags = e.socketTags == null ? List.of() : e.socketTags;
            final int tagCount = Math.min(tags.size(), MapTemplate.MAX_CONNECTORS);
            buf.writeVarInt(tagCount);
            for (int t = 0; t < tagCount; t++) {
                buf.writeUtf(tags.get(t) == null ? "" : tags.get(t),
                        com.physmod.mapgen.model.TemplateConnector.MAX_SOCKET_TAG_LEN);
            }
        }
        buf.writeUtf(msg.activeMapId == null ? "" : msg.activeMapId, MapTemplate.MAX_ID_LEN);
        buf.writeVarInt(msg.mapIds.size());
        for (final String id : msg.mapIds) {
            buf.writeUtf(id, MapTemplate.MAX_ID_LEN);
        }
    }

    public static S2COpenMapgenLibraryPacket decode(final FriendlyByteBuf buf) {
        final int count = buf.readVarInt();
        if (count < 0 || count > TemplateLibrary.MAX_TEMPLATES) {
            throw new DecoderException("Mapgen library entry count out of range: " + count);
        }
        final List<LibraryEntry> entries = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            final String id = buf.readUtf(MapTemplate.MAX_ID_LEN);
            final String zone = buf.readUtf(MapTemplate.MAX_ID_LEN);
            final String role = buf.readUtf(16);
            final int sizeX = buf.readVarInt();
            final int sizeY = buf.readVarInt();
            final int sizeZ = buf.readVarInt();
            final int blockCount = buf.readVarInt();
            final int connectorCount = buf.readVarInt();
            final int boundsCount = buf.readVarInt();
            final int entityCount = buf.readVarInt();
            final int subsystemCount = buf.readVarInt();
            final double weight = buf.readDouble();
            final int quota = buf.readVarInt();
            final String landmarkName = buf.readUtf(MapTemplate.MAX_ID_LEN);
            final String variantGroup = buf.readUtf(MapTemplate.MAX_ID_LEN);
            final int tagCount = buf.readVarInt();
            if (tagCount < 0 || tagCount > MapTemplate.MAX_CONNECTORS) {
                throw new DecoderException("Mapgen library socketTag count out of range: " + tagCount);
            }
            final List<String> socketTags = new ArrayList<>(tagCount);
            for (int t = 0; t < tagCount; t++) {
                final String tag = com.physmod.mapgen.model.TemplateConnector.cleanTag(
                        buf.readUtf(com.physmod.mapgen.model.TemplateConnector.MAX_SOCKET_TAG_LEN));
                if (!tag.isEmpty()) {
                    socketTags.add(tag);
                }
            }
            entries.add(new LibraryEntry(id, zone, role, sizeX, sizeY, sizeZ,
                    blockCount, connectorCount, boundsCount, entityCount, subsystemCount,
                    weight, quota, landmarkName, variantGroup, List.copyOf(socketTags)));
        }
        final String activeMapId = buf.readUtf(MapTemplate.MAX_ID_LEN);
        final int mapCount = buf.readVarInt();
        if (mapCount < 0 || mapCount > com.physmod.mapgen.data.MapgenSavedData.MAX_MAPS) {
            throw new DecoderException("Mapgen map id count out of range: " + mapCount);
        }
        final List<String> mapIds = new ArrayList<>(mapCount);
        for (int i = 0; i < mapCount; i++) {
            mapIds.add(buf.readUtf(MapTemplate.MAX_ID_LEN));
        }
        return new S2COpenMapgenLibraryPacket(entries, activeMapId, mapIds);
    }

    public static void handle(final S2COpenMapgenLibraryPacket msg, final Supplier<NetworkEvent.Context> ctx) {
        final NetworkEvent.Context context = ctx.get();
        context.enqueueWork(() -> DistExecutor.unsafeRunWhenOn(Dist.CLIENT,
                () -> () -> com.physmod.structure.client.ClientMapgenLibraryOpener.open(
                        msg.entries, msg.activeMapId, msg.mapIds)));
        context.setPacketHandled(true);
    }
}