package com.physmod.mapgen.network;

import com.physmod.config.PhysModServerConfig;
import com.physmod.mapgen.MapgenTransform;
import com.physmod.mapgen.data.TemplateLibrary;
import com.physmod.mapgen.model.LandmarkRecord;
import com.physmod.mapgen.model.MapTemplate;
import com.physmod.mapgen.model.TemplateRole;
import com.physmod.mapgen.place.TemplatePlacer;
import com.physmod.util.EditorPermissions;
import io.netty.handler.codec.DecoderException;
import net.minecraft.core.BlockPos;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Mth;
import net.minecraft.world.level.block.Mirror;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraftforge.network.NetworkEvent;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;

/**
 * C2S: template-library GUI action. {@link #ACTION_REFRESH} re-sends the index snapshot (also used
 * by the anchor editor's Library button to open the GUI); {@link #ACTION_PLACE} enqueues a
 * tick-spread placement at the block the player looks at (server-side pick, fallback: feet position)
 * with the GUI-selected rotation/mirror into the ACTIVE map; {@link #ACTION_REMOVE} deletes the
 * library entry + payload file (placed blocks stay in the world until {@code /fm mapgen clear}) and
 * refreshes the GUI; {@link #ACTION_USE_MAP} switches the dimension's active map ({@code id} carries
 * the map id) and refreshes the GUI.
 *
 * <p>Post-capture metadata editing (no re-capture needed): {@link #ACTION_SET_ROLE} changes the
 * template's {@link TemplateRole} ({@code value} carries the serial name; {@code byName} fallback to
 * UNKNOWN) and {@link #ACTION_SET_ZONE} changes its zone group ({@code value} carries the raw zone,
 * sanitized with {@link MapTemplate#sanitizeId}). Both apply through the SAME sanctioned mutation
 * path as {@code setWeightQuota}: mutate the shared LRU instance, then {@link TemplateLibrary#saveTemplate}
 * re-persists the payload, refreshes the index + LRU entry and marks the SavedData dirty; the sender's
 * GUI is refreshed in place afterwards.
 *
 * <p><b>Landmark guard (documented decision)</b>: demoting a LANDMARK-role template to any other role
 * is REFUSED while any registered {@link LandmarkRecord} (any map, any dimension) references its id —
 * the admin must {@code /fm mapgen landmark remove} first. Registered records are the persistent
 * template references; in-world LANDMARK-anchor discovery is anchor-role driven (the anchor BE keeps
 * its own LANDMARK ⇔ LANDMARK invariant), so it stays consistent regardless of the library role.
 * Promotion TO LANDMARK and zone edits are always allowed (a landmark record's own zone override wins
 * over the template zone in the planner; the template zone is only the fallback).
 *
 * <p>Validated server-side: Creative mode, per-action cooldown buckets (L-2: Place does not swallow a
 * follow-up Refresh/Remove; same-action spam shows a short actionbar hint), mapgen-enabled gate for
 * placement, template existence, loaded target chunk and {@code Level.mayInteract} over the WHOLE
 * transformed placement footprint (M-1: spawn protection / world border), not just the picked target.
 * The client never sends coordinates — the target is derived from the sender on the server.
 */
public record C2SMapgenLibraryPacket(int action, String id, int rotSteps, int mirror, String value) {

    public static final int ACTION_REFRESH = 0;
    public static final int ACTION_PLACE = 1;
    public static final int ACTION_REMOVE = 2;
    /** Switch the active map; {@code id} carries the map id (rot/mirror unused). */
    public static final int ACTION_USE_MAP = 3;
    /** Edit the template role; {@code value} carries the {@link TemplateRole} serial name (rot/mirror unused). */
    public static final int ACTION_SET_ROLE = 4;
    /** Edit the template zone group; {@code value} carries the raw zone id (rot/mirror unused). */
    public static final int ACTION_SET_ZONE = 5;

    /** Legacy 4-arg form (refresh/place/remove/use-map): {@code value} defaults to empty. */
    public C2SMapgenLibraryPacket(final int action, final String id, final int rotSteps, final int mirror) {
        this(action, id, rotSteps, mirror, "");
    }

    /** Server-side look pick range for GUI placement (mapmaker tool, beyond survival reach). */
    private static final double PLACE_PICK_RANGE = 96.0d;
    private static final long REFRESH_COOLDOWN_TICKS = 5L;
    private static final long ACTION_COOLDOWN_TICKS = 10L;

    public static void encode(final C2SMapgenLibraryPacket msg, final FriendlyByteBuf buf) {
        buf.writeByte(msg.action);
        buf.writeUtf(msg.id == null ? "" : msg.id, MapTemplate.MAX_ID_LEN);
        buf.writeByte(msg.rotSteps);
        buf.writeByte(msg.mirror);
        buf.writeUtf(msg.value == null ? "" : msg.value, MapTemplate.MAX_ID_LEN);
    }

    public static C2SMapgenLibraryPacket decode(final FriendlyByteBuf buf) {
        final int action = buf.readByte();
        if (action < ACTION_REFRESH || action > ACTION_SET_ZONE) {
            throw new DecoderException("Mapgen library action out of range: " + action);
        }
        final String id = buf.readUtf(MapTemplate.MAX_ID_LEN);
        final int rotSteps = buf.readByte();
        if (rotSteps < 0 || rotSteps > 3) {
            throw new DecoderException("Mapgen library rotation out of range: " + rotSteps);
        }
        final int mirror = buf.readByte();
        if (mirror < 0 || mirror > 2) {
            throw new DecoderException("Mapgen library mirror out of range: " + mirror);
        }
        final String value = buf.readUtf(MapTemplate.MAX_ID_LEN);
        return new C2SMapgenLibraryPacket(action, id, rotSteps, mirror, value);
    }

    public static void handle(final C2SMapgenLibraryPacket msg, final Supplier<NetworkEvent.Context> ctx) {
        final NetworkEvent.Context context = ctx.get();
        context.enqueueWork(() -> {
            final ServerPlayer sender = context.getSender();
            if (!EditorPermissions.canUseEditor(sender)) {
                return;
            }
            final ServerLevel level = sender.serverLevel();
            switch (msg.action) {
                case ACTION_REFRESH -> {
                    // L-2: own bucket — a Place/Remove must not silently swallow a GUI refresh.
                    if (MapgenNetwork.tryUse(sender, "refresh", REFRESH_COOLDOWN_TICKS)) {
                        MapgenNetwork.sendLibrary(sender);
                    }
                }
                case ACTION_PLACE -> handlePlace(sender, level, msg);
                case ACTION_REMOVE -> handleRemove(sender, level, msg);
                case ACTION_USE_MAP -> handleUseMap(sender, level, msg);
                case ACTION_SET_ROLE -> handleEdit(sender, level, msg, true);
                case ACTION_SET_ZONE -> handleEdit(sender, level, msg, false);
                default -> {
                }
            }
        });
        context.setPacketHandled(true);
    }

    private static void handlePlace(final ServerPlayer sender, final ServerLevel level, final C2SMapgenLibraryPacket msg) {
        // L-2: own bucket; same-action spam gets a short actionbar hint instead of silent rejection.
        if (!MapgenNetwork.tryUse(sender, "place", ACTION_COOLDOWN_TICKS)) {
            sender.displayClientMessage(Component.translatable("command.frontmine.mapgen.library.cooldown"), true);
            return;
        }
        if (!PhysModServerConfig.isMapgenEnabled()) {
            sender.displayClientMessage(Component.translatable("command.frontmine.mapgen.disabled"), false);
            return;
        }
        final String id = MapTemplate.sanitizeId(msg.id);
        final TemplateLibrary lib = TemplateLibrary.get(level.getServer());
        // M-3: served from the library's bounded LRU when warm — no per-click disk read/NBT parse.
        final MapTemplate tpl = lib.loadTemplate(id);
        if (tpl == null) {
            sender.displayClientMessage(Component.translatable("command.frontmine.mapgen.template.not_found", id), false);
            return;
        }
        // Target: the block the player looks at (server-side pick); fallback to the feet position.
        final HitResult hit = sender.pick(PLACE_PICK_RANGE, 0.0f, false);
        final BlockPos target = hit.getType() == HitResult.Type.BLOCK
                ? ((BlockHitResult) hit).getBlockPos() : sender.blockPosition();
        if (!level.isLoaded(target)) {
            sender.displayClientMessage(Component.translatable("command.frontmine.mapgen.library.place_unloaded"), false);
            return;
        }
        // Respect spawn protection / block-interaction protection (OP bypass included).
        if (!level.mayInteract(sender, target)) {
            sender.displayClientMessage(Component.translatable("command.frontmine.mapgen.library.place_protected"), false);
            return;
        }
        final Rotation rotation = Rotation.values()[msg.rotSteps & 3];
        final Mirror mirror = Mirror.values()[Math.max(0, Math.min(2, msg.mirror))];
        // M-1: the footprint (up to maxCaptureAxis per axis) can reach far beyond the picked target —
        // validate protection over the whole transformed hull, not just the target block.
        final AABB hull = MapgenTransform.aabb(tpl.footprintBox(), rotation, mirror).move(target);
        if (!hullInteractable(level, sender, hull)) {
            sender.displayClientMessage(Component.translatable("command.frontmine.mapgen.library.place_protected"), false);
            return;
        }
        final boolean landmark = tpl.role() == TemplateRole.LANDMARK;
        final String mapId = com.physmod.mapgen.data.MapgenSavedData.get(level).activeMapId();
        TemplatePlacer.enqueuePlace(level, mapId, tpl, target, rotation, mirror, true, landmark, tpl.zoneGroup());
        sender.displayClientMessage(Component.translatable("command.frontmine.mapgen.place_queued",
                id, target.getX(), target.getY(), target.getZ(), (msg.rotSteps & 3) * 90, mirror.getSerializedName()), false);
    }

    /**
     * M-1: {@code Level.mayInteract} over the whole placement hull. The 8 corners are exact for the
     * world border (a convex box: all corners inside ⇔ hull inside); spawn protection is a square
     * column that a large hull can <b>straddle with every corner outside it</b>, so the hull point
     * nearest to the world spawn (per-axis clamp) is tested as well — for two axis-aligned boxes that
     * closest-point test is an exact intersection check. OP bypass stays with {@code mayInteract},
     * keeping non-OP Creative usable outside protection. 9 cheap checks, no per-tick cost.
     *
     * <p>13.6 F6: public so the generation GUI's regen/clear hull validation reuses the EXACT same
     * spawn-protection + world-border logic (via {@code MapgenCommands}).
     */
    public static boolean hullInteractable(final ServerLevel level, final ServerPlayer sender, final AABB hull) {
        final int minX = (int) Math.floor(hull.minX), maxX = (int) Math.ceil(hull.maxX) - 1;
        final int minY = (int) Math.floor(hull.minY), maxY = (int) Math.ceil(hull.maxY) - 1;
        final int minZ = (int) Math.floor(hull.minZ), maxZ = (int) Math.ceil(hull.maxZ) - 1;
        for (int i = 0; i < 8; i++) {
            final int x = (i & 1) == 0 ? minX : maxX;
            final int y = (i & 2) == 0 ? minY : maxY;
            final int z = (i & 4) == 0 ? minZ : maxZ;
            if (!level.mayInteract(sender, new BlockPos(x, y, z))) {
                return false;
            }
        }
        final BlockPos spawn = level.getSharedSpawnPos();
        final int nx = Mth.clamp(spawn.getX(), minX, maxX);
        final int nz = Mth.clamp(spawn.getZ(), minZ, maxZ);
        return level.mayInteract(sender, new BlockPos(nx, spawn.getY(), nz));
    }

    /** Switches the active map (must exist) and refreshes the sender's GUI with the new map context. */
    private static void handleUseMap(final ServerPlayer sender, final ServerLevel level, final C2SMapgenLibraryPacket msg) {
        if (!MapgenNetwork.tryUse(sender, "usemap", ACTION_COOLDOWN_TICKS)) {
            sender.displayClientMessage(Component.translatable("command.frontmine.mapgen.library.cooldown"), true);
            return;
        }
        final com.physmod.mapgen.data.MapgenSavedData data = com.physmod.mapgen.data.MapgenSavedData.get(level);
        final String id = com.physmod.mapgen.data.MapgenSavedData.sanitizeMapId(msg.id);
        if (id.isEmpty() || !data.hasMap(id)) {
            sender.displayClientMessage(Component.translatable("command.frontmine.mapgen.map.not_found", msg.id, msg.id), false);
            return;
        }
        data.setActiveMap(id);
        sender.displayClientMessage(Component.translatable("command.frontmine.mapgen.map.used", id), false);
        MapgenNetwork.sendLibrary(sender);
    }

    /**
     * Post-capture role/zone edit. Same sanctioned mutation path as {@code TemplateLibrary.setWeightQuota}:
     * mutate the shared LRU instance via its fluent setters, then {@code saveTemplate} re-persists the
     * payload + index entry and marks the SavedData dirty. The sender's GUI refreshes in place afterwards.
     *
     * <p>Role: {@link TemplateRole#byName} with UNKNOWN fallback (aliases accepted). Demoting a LANDMARK
     * template while a registered landmark record references it is refused — see the class javadoc.
     * Zone: raw value sanitized with {@link MapTemplate#sanitizeId} (empty = unset; the planner then
     * falls back to the zone's own rules). No mapgen-enabled gate — metadata editing, like Remove/UseMap,
     * stays available while generation is disabled.
     */
    private static void handleEdit(final ServerPlayer sender, final ServerLevel level,
                                   final C2SMapgenLibraryPacket msg, final boolean roleEdit) {
        // L-2: own bucket per edit kind — a Place must not silently swallow a follow-up edit.
        if (!MapgenNetwork.tryUse(sender, roleEdit ? "setrole" : "setzone", ACTION_COOLDOWN_TICKS)) {
            sender.displayClientMessage(Component.translatable("command.frontmine.mapgen.library.cooldown"), true);
            return;
        }
        final String id = MapTemplate.sanitizeId(msg.id);
        final TemplateLibrary lib = TemplateLibrary.get(level.getServer());
        final MapTemplate tpl = lib.loadTemplate(id);
        if (tpl == null) {
            sender.displayClientMessage(Component.translatable("command.frontmine.mapgen.template.not_found", id), false);
            return;
        }
        if (roleEdit) {
            final TemplateRole newRole = TemplateRole.byName(msg.value);
            if (tpl.role() == TemplateRole.LANDMARK && newRole != TemplateRole.LANDMARK
                    && landmarkReferenced(level.getServer(), id)) {
                sender.displayClientMessage(Component.translatable("command.frontmine.mapgen.library.landmark_locked", id), false);
                return;
            }
            tpl.role(newRole);
            sender.displayClientMessage(Component.translatable("command.frontmine.mapgen.library.role_set",
                    id, Component.translatable(newRole.translationKey())), false);
        } else {
            final String zone = MapTemplate.sanitizeId(msg.value);
            tpl.zoneGroup(zone);
            sender.displayClientMessage(Component.translatable("command.frontmine.mapgen.library.zone_set", id, zone), false);
        }
        lib.saveTemplate(tpl);
        MapgenNetwork.sendLibrary(sender);
    }

    /**
     * Landmark demotion guard: true when ANY registered {@link LandmarkRecord} in ANY map of ANY
     * dimension references the template id. Bounded scan: at most {@code MAX_MAPS} maps per level and
     * the per-map landmark cap — runs only on a demotion attempt, never per tick.
     */
    private static boolean landmarkReferenced(final MinecraftServer server, final String id) {
        for (final ServerLevel lvl : server.getAllLevels()) {
            final com.physmod.mapgen.data.MapgenSavedData data = com.physmod.mapgen.data.MapgenSavedData.get(lvl);
            for (final String mapId : data.mapIds()) {
                for (final LandmarkRecord rec : data.landmarks(mapId)) {
                    if (id.equals(rec.templateId())) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private static void handleRemove(final ServerPlayer sender, final ServerLevel level, final C2SMapgenLibraryPacket msg) {
        // L-2: own bucket — a preceding Place must not silently swallow the remove confirmation.
        if (!MapgenNetwork.tryUse(sender, "remove", ACTION_COOLDOWN_TICKS)) {
            sender.displayClientMessage(Component.translatable("command.frontmine.mapgen.library.cooldown"), true);
            return;
        }
        final String id = MapTemplate.sanitizeId(msg.id);
        final TemplateLibrary lib = TemplateLibrary.get(level.getServer());
        if (!lib.removeTemplate(id)) {
            sender.displayClientMessage(Component.translatable("command.frontmine.mapgen.template.not_found", id), false);
            return;
        }
        sender.displayClientMessage(Component.translatable("command.frontmine.mapgen.template.removed", id), false);
        // Refresh the sender's GUI list. Placed-node registry is intentionally untouched: already
        // placed blocks remain until /fm mapgen clear (which then skips the missing template).
        MapgenNetwork.sendLibrary(sender);
    }
}