package com.physmod.mapgen.network;

import com.physmod.config.PhysModServerConfig;
import com.physmod.mapgen.data.MapProject;
import com.physmod.mapgen.data.MapgenSavedData;
import com.physmod.mapgen.model.MapTemplate;
import com.physmod.util.EditorPermissions;
import io.netty.handler.codec.DecoderException;
import net.minecraft.core.BlockPos;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.phys.AABB;
import net.minecraftforge.network.NetworkEvent;

import java.util.List;
import java.util.function.Supplier;

/**
 * C2S: coordinate-zone authoring from the anchor editor's zone row (A2, batch-2). Actions:
 * {@link #ACTION_ADD_BOX} registers a world-space box (the anchor's bounds hull) into a zone's region
 * volume of the target map; {@link #ACTION_REMOVE_LAST_BOX} drops the zone's last box;
 * {@link #ACTION_ALLOW} whitelists a template ({@code *} clears the whitelist); {@link #ACTION_BUDGET}
 * sets per-zone room/block caps ({@code -1} = unlimited).
 *
 * <p>Unlike library PLACE (where the server picks the target), zone authoring is mapmaker METADATA and
 * the client supplies the box coordinates — so the server validates everything: Creative gate,
 * per-action cooldown, mapgen-enabled, map existence, zone-id charset, box span cap, loaded chunks,
 * world border and {@code Level.mayInteract} over all 8 corners. Mutations route through the same
 * {@link MapgenSavedData} delegates as {@code /fm mapgen zone ...} (caps + dirty flag included).
 */
public record C2SMapgenZonePacket(int action, String mapId, String zone,
                                  int minX, int minY, int minZ, int maxX, int maxY, int maxZ,
                                  String templateId, int index, int rooms, int blocks) {

    public static final int ACTION_ADD_BOX = 0;
    public static final int ACTION_REMOVE_LAST_BOX = 1;
    public static final int ACTION_ALLOW = 2;
    public static final int ACTION_BUDGET = 3;

    private static final int MAX_COORD = 30_000_000;
    private static final long ACTION_COOLDOWN_TICKS = 10L;

    public static void encode(final C2SMapgenZonePacket msg, final FriendlyByteBuf buf) {
        buf.writeByte(msg.action);
        buf.writeUtf(msg.mapId == null ? "" : msg.mapId, MapTemplate.MAX_ID_LEN);
        buf.writeUtf(msg.zone == null ? "" : msg.zone, MapTemplate.MAX_ID_LEN);
        buf.writeInt(msg.minX);
        buf.writeInt(msg.minY);
        buf.writeInt(msg.minZ);
        buf.writeInt(msg.maxX);
        buf.writeInt(msg.maxY);
        buf.writeInt(msg.maxZ);
        buf.writeUtf(msg.templateId == null ? "" : msg.templateId, MapTemplate.MAX_ID_LEN);
        buf.writeInt(msg.index);
        buf.writeInt(msg.rooms);
        buf.writeInt(msg.blocks);
    }

    public static C2SMapgenZonePacket decode(final FriendlyByteBuf buf) {
        final int action = buf.readByte();
        if (action < ACTION_ADD_BOX || action > ACTION_BUDGET) {
            throw new DecoderException("Mapgen zone action out of range: " + action);
        }
        final String mapId = buf.readUtf(MapTemplate.MAX_ID_LEN);
        final String zone = buf.readUtf(MapTemplate.MAX_ID_LEN);
        final int minX = readCoord(buf);
        final int minY = readCoord(buf);
        final int minZ = readCoord(buf);
        final int maxX = readCoord(buf);
        final int maxY = readCoord(buf);
        final int maxZ = readCoord(buf);
        final String templateId = buf.readUtf(MapTemplate.MAX_ID_LEN);
        final int index = buf.readInt();
        if (index < -1) {
            throw new DecoderException("Mapgen zone index out of range: " + index);
        }
        final int rooms = buf.readInt();
        final int blocks = buf.readInt();
        if (rooms < -1 || blocks < -1) {
            throw new DecoderException("Mapgen zone budget out of range: " + rooms + "/" + blocks);
        }
        return new C2SMapgenZonePacket(action, mapId, zone, minX, minY, minZ, maxX, maxY, maxZ,
                templateId, index, rooms, blocks);
    }

    private static int readCoord(final FriendlyByteBuf buf) {
        final int v = buf.readInt();
        if (v < -MAX_COORD || v > MAX_COORD) {
            throw new DecoderException("Mapgen zone coordinate out of range: " + v);
        }
        return v;
    }

    public static void handle(final C2SMapgenZonePacket msg, final Supplier<NetworkEvent.Context> ctx) {
        final NetworkEvent.Context context = ctx.get();
        context.enqueueWork(() -> {
            final ServerPlayer sender = context.getSender();
            if (!EditorPermissions.canUseEditor(sender)) {
                return;
            }
            if (!MapgenNetwork.tryUse(sender, "zone" + msg.action, ACTION_COOLDOWN_TICKS)) {
                sender.displayClientMessage(Component.translatable("command.frontmine.mapgen.library.cooldown"), true);
                return;
            }
            if (!PhysModServerConfig.isMapgenEnabled()) {
                sender.displayClientMessage(Component.translatable("command.frontmine.mapgen.disabled"), false);
                return;
            }
            final ServerLevel level = sender.serverLevel();
            final MapgenSavedData data = MapgenSavedData.get(level);
            // Explicit map must exist; empty id falls back to the active map.
            String mapId = data.activeMapId();
            if (msg.mapId != null && !msg.mapId.isBlank()) {
                final String id = MapgenSavedData.sanitizeMapId(msg.mapId);
                if (!data.hasMap(id)) {
                    sender.displayClientMessage(Component.translatable("command.frontmine.mapgen.map.not_found",
                            msg.mapId, msg.mapId), false);
                    return;
                }
                mapId = id;
            }
            final String zone = MapTemplate.sanitizeId(msg.zone);
            if (zone.isEmpty()) {
                sender.displayClientMessage(Component.translatable("command.frontmine.mapgen.zone.bad_zone", msg.zone), false);
                return;
            }
            switch (msg.action) {
                case ACTION_ADD_BOX -> handleAddBox(sender, level, data, mapId, zone, msg);
                case ACTION_REMOVE_LAST_BOX -> handleRemoveLastBox(sender, data, mapId, zone);
                case ACTION_ALLOW -> handleAllow(sender, data, mapId, zone, msg);
                case ACTION_BUDGET -> handleBudget(sender, data, mapId, zone, msg);
                default -> {
                }
            }
        });
        context.setPacketHandled(true);
    }

    private static void handleAddBox(final ServerPlayer sender, final ServerLevel level, final MapgenSavedData data,
                                     final String mapId, final String zone, final C2SMapgenZonePacket msg) {
        final int minX = Math.min(msg.minX, msg.maxX);
        final int minY = Math.min(msg.minY, msg.maxY);
        final int minZ = Math.min(msg.minZ, msg.maxZ);
        final int maxX = Math.max(msg.minX, msg.maxX);
        final int maxY = Math.max(msg.minY, msg.maxY);
        final int maxZ = Math.max(msg.minZ, msg.maxZ);
        if (maxX - minX + 1 > MapProject.MAX_ZONE_AXIS || maxY - minY + 1 > MapProject.MAX_ZONE_AXIS
                || maxZ - minZ + 1 > MapProject.MAX_ZONE_AXIS) {
            sender.displayClientMessage(Component.translatable("command.frontmine.mapgen.zone.bad_box",
                    MapProject.MAX_ZONE_AXIS), false);
            return;
        }
        // Loaded chunks + world border + interaction protection over all 8 corners (spawn protection
        // is a column a large box can straddle — the nearest-to-spawn point is tested as well).
        for (int i = 0; i < 8; i++) {
            final BlockPos corner = new BlockPos(
                    (i & 1) == 0 ? minX : maxX, (i & 2) == 0 ? minY : maxY, (i & 4) == 0 ? minZ : maxZ);
            if (!level.isLoaded(corner) || !level.getWorldBorder().isWithinBounds(corner)
                    || !level.mayInteract(sender, corner)) {
                sender.displayClientMessage(Component.translatable("command.frontmine.mapgen.library.place_protected"), false);
                return;
            }
        }
        final BlockPos spawn = level.getSharedSpawnPos();
        final BlockPos nearest = new BlockPos(
                net.minecraft.util.Mth.clamp(spawn.getX(), minX, maxX), spawn.getY(),
                net.minecraft.util.Mth.clamp(spawn.getZ(), minZ, maxZ));
        if (!level.mayInteract(sender, nearest)) {
            sender.displayClientMessage(Component.translatable("command.frontmine.mapgen.library.place_protected"), false);
            return;
        }
        final AABB box = new AABB(minX, minY, minZ, maxX + 1, maxY + 1, maxZ + 1);
        if (!data.addZoneBox(mapId, zone, box)) {
            final MapProject project = data.project(mapId);
            final boolean zoneCap = project != null && project.zoneVolumes().size() >= MapProject.MAX_ZONES
                    && project.zoneBoxes(zone).isEmpty();
            sender.displayClientMessage(Component.translatable(zoneCap
                    ? "command.frontmine.mapgen.zone.cap" : "command.frontmine.mapgen.zone.box_cap",
                    zoneCap ? MapProject.MAX_ZONES : MapProject.MAX_ZONE_BOXES), false);
            return;
        }
        final int boxes = data.project(mapId).zoneBoxes(zone).size();
        sender.displayClientMessage(Component.translatable("command.frontmine.mapgen.zone.added",
                zone, minX, minY, minZ, maxX + 1, maxY + 1, maxZ + 1, boxes, mapId), false);
    }

    private static void handleRemoveLastBox(final ServerPlayer sender, final MapgenSavedData data,
                                            final String mapId, final String zone) {
        final MapProject project = data.project(mapId);
        final List<AABB> boxes = project == null ? List.of() : project.zoneBoxes(zone);
        if (boxes.isEmpty()) {
            sender.displayClientMessage(Component.translatable("command.frontmine.mapgen.zone.not_found", zone, mapId), false);
            return;
        }
        final int index = boxes.size() - 1;
        if (data.removeZone(mapId, zone, index)) {
            final int left = data.project(mapId).zoneBoxes(zone).size();
            sender.displayClientMessage(Component.translatable("command.frontmine.mapgen.zone.removed_box",
                    zone, index, left, mapId), false);
        }
    }

    private static void handleAllow(final ServerPlayer sender, final MapgenSavedData data,
                                    final String mapId, final String zone, final C2SMapgenZonePacket msg) {
        if (!data.allowZoneTemplate(mapId, zone, msg.templateId)) {
            sender.displayClientMessage(Component.translatable("command.frontmine.mapgen.zone.bad_zone", msg.templateId), false);
            return;
        }
        if ("*".equals(msg.templateId)) {
            sender.displayClientMessage(Component.translatable("command.frontmine.mapgen.zone.allow_all", zone), false);
        } else {
            final String tpl = MapTemplate.sanitizeId(msg.templateId);
            final int count = data.project(mapId).allowedTemplates(zone).size();
            sender.displayClientMessage(Component.translatable("command.frontmine.mapgen.zone.allow_set", zone, tpl, count), false);
        }
    }

    private static void handleBudget(final ServerPlayer sender, final MapgenSavedData data,
                                     final String mapId, final String zone, final C2SMapgenZonePacket msg) {
        if (!data.setZoneBudget(mapId, zone, msg.rooms, msg.blocks)) {
            sender.displayClientMessage(Component.translatable("command.frontmine.mapgen.zone.bad_zone", zone), false);
            return;
        }
        sender.displayClientMessage(Component.translatable("command.frontmine.mapgen.zone.budget_set",
                zone, msg.rooms, msg.blocks), false);
    }
}