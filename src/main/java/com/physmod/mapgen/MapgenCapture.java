package com.physmod.mapgen;

import com.physmod.ambient.play.SoundPlayerSavedData;
import com.physmod.config.PhysModServerConfig;
import com.physmod.lights.data.LightSavedData;
import com.physmod.lights.model.LightData;
import com.physmod.loot.entity.LootSpotEntity;
import com.physmod.mapgen.data.TemplateLibrary;
import com.physmod.mapgen.model.EntitySnapshot;
import com.physmod.mapgen.model.MapTemplate;
import com.physmod.mapgen.model.SubsystemSnapshot;
import com.physmod.mapgen.model.TemplateConnector;
import com.physmod.mapgen.model.TemplateRole;
import com.physmod.mapgen.transfer.TransferHooks;
import com.physmod.postfx.data.VisualFieldSavedData;
import com.physmod.postfx.model.FogEmitterConfig;
import com.physmod.postfx.play.FogEmitterSavedData;
import com.physmod.structure.AnchorRole;
import com.physmod.structure.StructureAnchorBlockEntity;
import net.minecraft.ChatFormatting;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.StringTag;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplate;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * Server-side template capture pipeline (mapgen 13.2 + playtest multi-box automation). Shared by
 * {@code /fm mapgen capture} (single-AABB region), {@code /fm mapgen captureanchor} and the anchor
 * editor's Capture button ({@code C2SAnchorCapturePacket}) so all three produce identical payloads.
 *
 * <p><b>Multi-box anchor capture</b> ({@link #captureAnchor}): the region is the overall hull AABB of
 * the union of the anchor's {@code boundsBoxes} (expanded to include the anchor block itself). The
 * vanilla structure is captured over the whole hull, then {@link MapTemplate#applyVoidMask()} rewrites
 * every cell outside the union to {@code structure_void} — paste therefore only places the union boxes
 * and leaves the "dry" hull remainder untouched. The union always covers the anchor block cell: when
 * the anchor stands outside every box, its {@code 1x1x1} cell is added as an extra bounds box (so the
 * anchor BE NBT, incl. {@code LootBindings}/{@code LightBindings}, survives the mask; transfer hooks
 * do not duplicate those bindings); if the 64-box cap is then exhausted the capture fails explicitly
 * before writing anything. Connectors/root offset/landmark name come from
 * the anchor; the template role is the explicit override, else LANDMARK for LANDMARK-role anchors,
 * else the anchor's own template type (growable kind); the zone priority is: explicit command/GUI
 * override → the anchor's own {@code zoneGroup} (when set) → the first non-empty connector zone →
 * the configured default.
 * Entity/BE/subsystem snapshots use the same full-fidelity pipeline as region capture (entities and
 * subsystems outside the union are dropped by the void mask). On success the anchor records the
 * captured template id + capture-time FACING ({@code setCapturedTemplate}) so
 * {@code /fm mapgen landmark addanchor} / the editor Register button can register it as a landmark.
 *
 * <p>Server-thread only; no client classes. Callers validate permissions/range/loaded chunks for
 * packet paths; this class enforces the per-axis capture cap and region-loaded checks itself.
 */
public final class MapgenCapture {

    /** Capture outcome: the saved template on success, or a translatable failure component. */
    public record Result(@Nullable MapTemplate template, @Nullable Component error, int voidMasked) {

        public boolean ok() {
            return this.template != null;
        }

        static Result ok(final MapTemplate tpl, final int voidMasked) {
            return new Result(tpl, null, voidMasked);
        }

        static Result fail(final Component error) {
            return new Result(null, error, 0);
        }
    }

    private MapgenCapture() {
    }

    // ------------------------------------------------------------------
    // Region capture (single AABB — /fm mapgen capture, behavior unchanged)
    // ------------------------------------------------------------------

    /**
     * Captures the axis-aligned region {@code [min, min+size)} with the full-fidelity pipeline.
     * {@code id} must already be sanitized and non-empty; {@code zone}/{@code role} are resolved
     * by the caller.
     */
    public static Result captureRegion(final ServerLevel level, final String id, final BlockPos min,
                                       final BlockPos size, final String zone, final TemplateRole role) {
        final int cap = Math.min(PhysModServerConfig.getMapgenMaxCaptureAxis(), MapTemplate.MAX_SIZE_AXIS);
        if (size.getX() > cap || size.getY() > cap || size.getZ() > cap) {
            return Result.fail(Component.translatable("command.frontmine.mapgen.capture_too_large", cap));
        }
        final BlockPos max = min.offset(size.getX() - 1, size.getY() - 1, size.getZ() - 1);
        if (!regionLoaded(level, min, max)) {
            return Result.fail(Component.translatable("command.frontmine.mapgen.capture_unloaded"));
        }
        final AABB region = new AABB(min, max.offset(1, 1, 1));

        final MapTemplate tpl = new MapTemplate(id).zoneGroup(zone).role(role);
        tpl.size(size);

        // 13.5 PART L2 SPI: subsystem-transfer capture BEFORE fillFromWorld. A hook (e.g. Create) may
        // disassemble contraptions into real blocks + BE NBT here so the vanilla capture below sees them;
        // each hook's private snapshot is stored under its id in the template Transfer tag.
        final CompoundTag transferTag = new CompoundTag();
        TransferHooks.capture(level, List.of(region), transferTag);
        tpl.transferTag(transferTag);

        // Vanilla structure capture (blocks + states + BE NBT incl. container Items + command Command).
        // L-1: includeEntities=false — entity snapshots below are the full-fidelity source of truth;
        // the vanilla list is lossy (MC-103452), redundant and ignored by the placer.
        final StructureTemplate st = new StructureTemplate();
        st.fillFromWorld(level, min, size, false, Blocks.STRUCTURE_VOID);
        tpl.structureTag(st.save(new CompoundTag()));

        // 13.5 PART L2 SPI (M-7, v0.1.55): capture complete — hooks restore the SOURCE world they
        // temporarily materialized for the snapshot (Create re-assembles its disassembled controllers).
        TransferHooks.captureComplete(level, List.of(region));

        // Anchors in region → root offset, multi-box bounds, connectors, landmark name.
        final List<StructureAnchorBlockEntity> anchors = findAnchors(level, min, max);
        final StructureAnchorBlockEntity primary = pickPrimaryAnchor(anchors, region.getCenter());
        final BlockPos rootOffset = primary != null ? primary.getBlockPos().subtract(min)
                : new BlockPos(size.getX() / 2, size.getY() / 2, size.getZ() / 2);
        tpl.rootOffset(rootOffset);
        final Vec3 primaryCenter = primary != null ? Vec3.atCenterOf(primary.getBlockPos()) : region.getCenter();
        if (primary != null && primary.getRole() == AnchorRole.LANDMARK) {
            tpl.landmarkName(primary.getLandmarkName().isEmpty() ? id : primary.getLandmarkName());
            if (role == TemplateRole.ROOM || role == TemplateRole.UNKNOWN) {
                tpl.role(TemplateRole.LANDMARK);
            }
        }
        for (final StructureAnchorBlockEntity anchor : anchors) {
            for (final AABB box : anchor.getBoundsBoxes()) {
                tpl.addBoundsBox(box.move(-min.getX(), -min.getY(), -min.getZ()));
            }
            final Vec3 ac = Vec3.atCenterOf(anchor.getBlockPos());
            final double sx = ac.x - primaryCenter.x, sy = ac.y - primaryCenter.y, sz = ac.z - primaryCenter.z;
            for (final StructureAnchorBlockEntity.Connector c : anchor.getConnectors()) {
                tpl.addConnector(TemplateConnector.fromAnchor(c, sx, sy, sz));
            }
        }

        captureEntities(level, tpl, min, region);
        captureSubsystems(level, tpl, min, region);
        return save(level, tpl, id, 0);
    }

    // ------------------------------------------------------------------
    // Multi-box anchor capture (/fm mapgen captureanchor + editor Capture button)
    // ------------------------------------------------------------------

    /**
     * Captures a template from the anchor's OWN multi-box bounds: hull AABB of the union of
     * {@code boundsBoxes}, void-masked outside the union (see class javadoc). The anchor block itself
     * is always included in the hull so {@code rootOffset} stays non-negative, and its cell is always
     * covered by the mask union (own {@code 1x1x1} box when outside every box; explicit failure when
     * the bounds cap leaves no room).
     *
     * @param zoneOverride explicit zone, or null/blank to derive from the anchor's own zone group,
     *                     then the first non-empty connector zone, then the config default
     * @param roleOverride explicit template role (command {@code [role]} arg), or null to use the
     *                     anchor's template type — forced to LANDMARK when the anchor role is LANDMARK
     */
    public static Result captureAnchor(final ServerLevel level, final StructureAnchorBlockEntity anchor,
                                       final String id, @Nullable final String zoneOverride,
                                       @Nullable final TemplateRole roleOverride) {
        final List<AABB> boxes = anchor.getBoundsBoxes();
        if (boxes.isEmpty()) {
            return Result.fail(Component.translatable("command.frontmine.mapgen.captureanchor.no_bounds"));
        }
        final BlockPos anchorPos = anchor.getBlockPos();
        // 13.9d: the union always covers the anchor cell (or the capture fails safely when the
        // 64-box cap is exhausted and the cell is not already covered) - the anchor block and its
        // BE NBT (LootBindings/LightBindings) must survive applyVoidMask, which hooks do not duplicate.
        final List<AABB> effectiveBoxes = effectiveAnchorBounds(boxes, anchorPos);
        if (effectiveBoxes == null) {
            return anchorBoundsLimitFailure();
        }
        // Overall hull of the union, expanded to include the anchor block.
        double minX = Double.POSITIVE_INFINITY, minY = Double.POSITIVE_INFINITY, minZ = Double.POSITIVE_INFINITY;
        double maxX = Double.NEGATIVE_INFINITY, maxY = Double.NEGATIVE_INFINITY, maxZ = Double.NEGATIVE_INFINITY;
        for (final AABB box : effectiveBoxes) {
            minX = Math.min(minX, box.minX);
            minY = Math.min(minY, box.minY);
            minZ = Math.min(minZ, box.minZ);
            maxX = Math.max(maxX, box.maxX);
            maxY = Math.max(maxY, box.maxY);
            maxZ = Math.max(maxZ, box.maxZ);
        }
        minX = Math.min(minX, anchorPos.getX());
        minY = Math.min(minY, anchorPos.getY());
        minZ = Math.min(minZ, anchorPos.getZ());
        maxX = Math.max(maxX, anchorPos.getX() + 1.0d);
        maxY = Math.max(maxY, anchorPos.getY() + 1.0d);
        maxZ = Math.max(maxZ, anchorPos.getZ() + 1.0d);
        final BlockPos min = BlockPos.containing(minX, minY, minZ);
        final BlockPos max = new BlockPos((int) Math.ceil(maxX) - 1, (int) Math.ceil(maxY) - 1, (int) Math.ceil(maxZ) - 1);
        final BlockPos size = max.subtract(min).offset(1, 1, 1);
        final int cap = Math.min(PhysModServerConfig.getMapgenMaxCaptureAxis(), MapTemplate.MAX_SIZE_AXIS);
        if (size.getX() > cap || size.getY() > cap || size.getZ() > cap) {
            return Result.fail(Component.translatable("command.frontmine.mapgen.capture_too_large", cap));
        }
        if (!regionLoaded(level, min, max)) {
            return Result.fail(Component.translatable("command.frontmine.mapgen.capture_unloaded"));
        }
        final AABB region = new AABB(min, max.offset(1, 1, 1));
        // 13.9d pre-validation (before ANY hook dispatch / world capture): every effective box must
        // be representable in template-local space and inside the hull, so the capture can never be
        // written with a dropped/truncated bounds box (the 64th box is never lost silently).
        final List<AABB> localBounds = new ArrayList<>(effectiveBoxes.size());
        for (final AABB box : effectiveBoxes) {
            final AABB local = box.move(-min.getX(), -min.getY(), -min.getZ());
            if (local.maxX <= local.minX || local.maxY <= local.minY || local.maxZ <= local.minZ
                    || local.minX < 0.0d || local.minY < 0.0d || local.minZ < 0.0d
                    || local.maxX > size.getX() || local.maxY > size.getY() || local.maxZ > size.getZ()) {
                return anchorBoundsLimitFailure();
            }
            localBounds.add(local);
        }

        // Zone: explicit override → anchor zone group (if set) → first non-empty connector zone
        // → configured default.
        String zone = zoneOverride != null && !zoneOverride.isBlank() ? zoneOverride.trim() : "";
        if (zone.isEmpty()) {
            final String anchorZone = anchor.getZoneGroup();
            if (anchorZone != null && !anchorZone.isBlank()) {
                zone = anchorZone.trim();
            }
        }
        if (zone.isEmpty()) {
            for (final StructureAnchorBlockEntity.Connector c : anchor.getConnectors()) {
                if (c.zoneGroup != null && !c.zoneGroup.isBlank()) {
                    zone = c.zoneGroup.trim();
                    break;
                }
            }
        }
        if (zone.isEmpty()) {
            zone = PhysModServerConfig.getMapgenDefaultZone();
        }
        // Template role: explicit command override → LANDMARK anchor role forces LANDMARK →
        // the anchor's own template type (growable kind: room/corridor/stair/shaft/gate).
        final TemplateRole role = roleOverride != null ? roleOverride
                : anchor.getRole() == AnchorRole.LANDMARK ? TemplateRole.LANDMARK
                : anchor.getTemplateRole();
        final boolean landmark = role == TemplateRole.LANDMARK;
        final MapTemplate tpl = new MapTemplate(id).zoneGroup(zone).role(role);
        tpl.size(size);
        if (landmark) {
            tpl.landmarkName(anchor.getLandmarkName().isEmpty() ? id : anchor.getLandmarkName());
        }

        // 13.5 PART L2 SPI: subsystem-transfer capture BEFORE fillFromWorld (see captureRegion). The
        // bounds are the world-space union boxes PLUS the anchor block, so their hull min corner equals
        // the capture origin exactly (relative snapshot positions stay consistent with placement).
        final List<AABB> hookBounds = new ArrayList<>(boxes);
        hookBounds.add(new AABB(anchorPos));
        final CompoundTag transferTag = new CompoundTag();
        TransferHooks.capture(level, hookBounds, transferTag);
        tpl.transferTag(transferTag);

        // Capture the whole hull, then mask everything outside the union boxes to structure_void.
        // L-1: includeEntities=false — snapshots are the source of truth (see captureRegion).
        final StructureTemplate st = new StructureTemplate();
        st.fillFromWorld(level, min, size, false, Blocks.STRUCTURE_VOID);
        tpl.structureTag(st.save(new CompoundTag()));

        // 13.5 PART L2 SPI (M-7, v0.1.55): capture complete — restore the SOURCE world (see captureRegion).
        TransferHooks.captureComplete(level, hookBounds);

        tpl.rootOffset(anchorPos.subtract(min));
        for (final AABB local : localBounds) {
            if (!tpl.addBoundsBox(local)) {
                // 13.9d defensive (unreachable after pre-validation): never write a template whose
                // mask would diverge from the union.
                return anchorBoundsLimitFailure();
            }
        }
        // Connector offsets are already relative to this anchor's center — it IS the root.
        for (final StructureAnchorBlockEntity.Connector c : anchor.getConnectors()) {
            tpl.addConnector(TemplateConnector.fromAnchor(c, 0.0d, 0.0d, 0.0d));
        }

        captureEntities(level, tpl, min, region);
        captureSubsystems(level, tpl, min, region);
        final int masked = tpl.applyVoidMask();
        final Result result = save(level, tpl, id, masked);
        if (result.ok()) {
            // Anchor → template link (landmark addanchor / editor Register button): remember the id
            // and the FACING at capture time so a later registration can derive the rotation delta.
            anchor.setCapturedTemplate(id, anchor.getCurrentFacing());
        }
        return result;
    }

    // ------------------------------------------------------------------
    // Shared pipeline pieces
    // ------------------------------------------------------------------

    /**
     * 13.9d: resolves the template bounds for an anchor capture. The anchor's own cell must always be
     * part of the union so the void mask preserves the anchor block and its BE NBT
     * ({@code LootBindings}/{@code LightBindings}) even when the anchor stands outside every
     * {@code boundsBoxes} (the hull is already expanded to include it for {@code rootOffset}).
     *
     * <ul>
     *   <li>Anchor cell covered by a box (cell-center semantics, same as
     *       {@link MapTemplate#applyVoidMask()}) &#8594; the boxes are returned unchanged (normal
     *       templates keep their exact bounds, and the 64-box maximum is not consumed).</li>
     *   <li>Anchor cell outside every box &#8594; the boxes plus one {@code 1x1x1} box at the anchor
     *       cell (the dry gap between boxes stays uncovered and is masked).</li>
     *   <li>Anchor cell outside and {@link MapTemplate#MAX_BOUNDS_BOXES} boxes are already used
     *       &#8594; {@code null}: the caller must fail explicitly before writing anything (the
     *       64th box is never dropped/truncated).</li>
     * </ul>
     *
     * <p>Note: the {@code 1x1x1} anchor cell is index-aligned with this list; its center is inside
     * the box, so the union is identical whether evaluated on the wire boxes or the placement bounds.
     */
    @Nullable
    static List<AABB> effectiveAnchorBounds(final List<AABB> boxes, final BlockPos anchorPos) {
        if (boxes == null || boxes.isEmpty() || anchorPos == null) {
            return null;
        }
        if (anchorCellCovered(boxes, anchorPos)) {
            return new ArrayList<>(boxes);
        }
        if (boxes.size() >= MapTemplate.MAX_BOUNDS_BOXES) {
            return null;
        }
        final List<AABB> out = new ArrayList<>(boxes.size() + 1);
        out.addAll(boxes);
        out.add(new AABB(anchorPos));
        return out;
    }

    /** Cell-center containment (same semantics as {@link MapTemplate#applyVoidMask()}). */
    static boolean anchorCellCovered(final List<AABB> boxes, final BlockPos cell) {
        final double cx = cell.getX() + 0.5d;
        final double cy = cell.getY() + 0.5d;
        final double cz = cell.getZ() + 0.5d;
        for (final AABB box : boxes) {
            if (box.contains(cx, cy, cz)) {
                return true;
            }
        }
        return false;
    }

    /** Explicit safe failure for the bounds cap (existing error scheme; capture is not written). */
    static Result anchorBoundsLimitFailure() {
        return Result.fail(Component.translatable("message.frontmine.structure.wand.cap"));
    }

    /**
     * Post-capture validation hints (yellow, non-fatal): empty connector types (should never happen
     * after the room_door defaulting — legacy/direct-NBT edge) and all connectors pointing the SAME
     * direction (templates cannot dock face-to-face, so the plan would yield landmark+caps only).
     */
    public static List<Component> connectorWarnings(final StructureAnchorBlockEntity anchor) {
        final List<Component> out = new ArrayList<>();
        final List<StructureAnchorBlockEntity.Connector> connectors = anchor.getConnectors();
        int emptyType = 0;
        for (final StructureAnchorBlockEntity.Connector c : connectors) {
            if (c.connectorType == null || c.connectorType.isBlank()) {
                emptyType++;
            }
        }
        if (emptyType > 0) {
            out.add(Component.translatable("command.frontmine.mapgen.captureanchor.warn_empty_type", emptyType)
                    .withStyle(ChatFormatting.YELLOW));
        }
        if (connectors.size() >= 2) {
            final int dir0 = connectors.get(0).direction;
            boolean allSame = true;
            for (final StructureAnchorBlockEntity.Connector c : connectors) {
                if (c.direction != dir0) {
                    allSame = false;
                    break;
                }
            }
            if (allSame) {
                out.add(Component.translatable("command.frontmine.mapgen.captureanchor.warn_same_direction",
                        connectors.size(), Direction.from3DDataValue(Mth.clamp(dir0, 0, 5)).getName())
                        .withStyle(ChatFormatting.YELLOW));
            }
        }
        return out;
    }

    private static Result save(final ServerLevel level, final MapTemplate tpl, final String id, final int masked) {
        final TemplateLibrary lib = TemplateLibrary.get(level.getServer());
        if (!lib.saveTemplate(tpl)) {
            return Result.fail(Component.translatable("command.frontmine.mapgen.capture_failed", id));
        }
        return Result.ok(tpl, masked);
    }

    /**
     * Full-fidelity entity snapshots (exclude players, passengers, and loot spots — loot spots are
     * re-materialized by their anchor on paste and stored as subsystem metadata to avoid duplicates).
     */
    private static void captureEntities(final ServerLevel level, final MapTemplate tpl,
                                        final BlockPos min, final AABB region) {
        final List<Entity> entities = level.getEntitiesOfClass(Entity.class, region,
                e -> !(e instanceof Player) && !(e instanceof LootSpotEntity) && !e.isPassenger());
        for (final Entity e : entities) {
            final CompoundTag nbt = new CompoundTag();
            e.save(nbt);
            final Vec3 rel = e.position().subtract(min.getX(), min.getY(), min.getZ());
            tpl.addEntity(new EntitySnapshot(rel, nbt));
        }
    }

    /** Mod-subsystem snapshots (metadata for 13.5 placement). */
    private static void captureSubsystems(final ServerLevel level, final MapTemplate tpl,
                                          final BlockPos min, final AABB region) {
        final String dim = level.dimension().location().toString();
        // Loot spots (all in-region; bound ones also re-materialize via their anchor).
        for (final LootSpotEntity spot : level.getEntitiesOfClass(LootSpotEntity.class, region)) {
            final CompoundTag nbt = new CompoundTag();
            spot.save(nbt);
            tpl.addSubsystem(new SubsystemSnapshot(SubsystemSnapshot.Kind.LOOT_SPOT,
                    spot.blockPosition().subtract(min), nbt, null));
        }
        // Custom lights.
        for (final LightData light : LightSavedData.get(level).all()) {
            if (!dim.equals(light.dimension())) {
                continue;
            }
            final BlockPos lp = BlockPos.containing(light.x(), light.y(), light.z());
            if (!region.contains(lp.getX() + 0.5, lp.getY() + 0.5, lp.getZ() + 0.5)) {
                continue;
            }
            tpl.addSubsystem(new SubsystemSnapshot(SubsystemSnapshot.Kind.LIGHT, lp.subtract(min), light.toTag(), null));
        }
        // Fog emitters.
        for (final var entry : FogEmitterSavedData.get(level).snapshot().entrySet()) {
            final BlockPos fp = entry.getKey();
            if (!region.contains(fp.getX() + 0.5, fp.getY() + 0.5, fp.getZ() + 0.5)) {
                continue;
            }
            final FogEmitterConfig cfg = entry.getValue();
            tpl.addSubsystem(new SubsystemSnapshot(SubsystemSnapshot.Kind.FOG_EMITTER, fp.subtract(min), cfg.toTag(), null));
        }
        // Visual fields.
        for (final VisualFieldSavedData.Entry entry : VisualFieldSavedData.get(level).values()) {
            final BlockPos vp = entry.pos();
            if (!region.contains(vp.getX() + 0.5, vp.getY() + 0.5, vp.getZ() + 0.5)) {
                continue;
            }
            final CompoundTag zones = new CompoundTag();
            zones.put("Zones", entry.zones().save());
            tpl.addSubsystem(new SubsystemSnapshot(SubsystemSnapshot.Kind.VISUAL_FIELD,
                    vp.subtract(min), entry.config().toTag(), zones));
        }
        // Sound players.
        for (final SoundPlayerSavedData.Entry entry : SoundPlayerSavedData.get(level).values()) {
            final BlockPos sp = entry.pos();
            if (!region.contains(sp.getX() + 0.5, sp.getY() + 0.5, sp.getZ() + 0.5)) {
                continue;
            }
            final CompoundTag zones = new CompoundTag();
            zones.put("Zones", entry.zones().save());
            tpl.addSubsystem(new SubsystemSnapshot(SubsystemSnapshot.Kind.SOUND_PLAYER,
                    sp.subtract(min), soundConfigTag(entry), zones));
        }
    }

    private static CompoundTag soundConfigTag(final SoundPlayerSavedData.Entry e) {
        final CompoundTag t = new CompoundTag();
        t.putInt("Mode", e.mode().id());
        t.putInt("Volume", e.volumePercent());
        t.putInt("FadeMode", e.fadeMode());
        t.putInt("TimeGate", e.timeGate());
        t.putInt("WeatherGate", e.weatherGate());
        t.putBoolean("MuteVanillaMusic", e.muteVanillaMusic());
        t.putBoolean("ServerSync", e.serverSync());
        t.putBoolean("FadeIn", e.fadeInOnEnter());
        t.putBoolean("SpatialFade", e.spatialFade());
        t.putInt("FadeDistance", e.fadeDistance());
        t.putString("AnchorTarget", e.anchorTarget());
        t.putBoolean("AffectAnchorSelf", e.affectAnchorSelf());
        t.putInt("DelayMin", e.delayMinTicks());
        t.putInt("DelayMax", e.delayMaxTicks());
        t.putBoolean("DelayRandom", e.delayRandom());
        t.putBoolean("HasPointSource", e.hasPointSource());
        t.putDouble("PointX", e.pointX());
        t.putDouble("PointY", e.pointY());
        t.putDouble("PointZ", e.pointZ());
        final ListTag tracks = new ListTag();
        for (final String track : e.tracks()) {
            tracks.add(StringTag.valueOf(track));
        }
        t.put("Tracks", tracks);
        return t;
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    private static boolean regionLoaded(final ServerLevel level, final BlockPos min, final BlockPos max) {
        final int minCx = min.getX() >> 4, maxCx = max.getX() >> 4;
        final int minCz = min.getZ() >> 4, maxCz = max.getZ() >> 4;
        for (int cx = minCx; cx <= maxCx; cx++) {
            for (int cz = minCz; cz <= maxCz; cz++) {
                if (level.getChunkSource().getChunkNow(cx, cz) == null) {
                    return false;
                }
            }
        }
        return true;
    }

    private static List<StructureAnchorBlockEntity> findAnchors(final ServerLevel level, final BlockPos min, final BlockPos max) {
        final List<StructureAnchorBlockEntity> found = new ArrayList<>();
        final int minCx = min.getX() >> 4, maxCx = max.getX() >> 4;
        final int minCz = min.getZ() >> 4, maxCz = max.getZ() >> 4;
        for (int cx = minCx; cx <= maxCx; cx++) {
            for (int cz = minCz; cz <= maxCz; cz++) {
                final LevelChunk chunk = level.getChunkSource().getChunkNow(cx, cz);
                if (chunk == null) {
                    continue;
                }
                for (final var be : chunk.getBlockEntities().values()) {
                    if (be instanceof StructureAnchorBlockEntity anchor) {
                        final BlockPos p = anchor.getBlockPos();
                        if (p.getX() >= min.getX() && p.getX() <= max.getX()
                                && p.getY() >= min.getY() && p.getY() <= max.getY()
                                && p.getZ() >= min.getZ() && p.getZ() <= max.getZ()) {
                            found.add(anchor);
                        }
                    }
                }
            }
        }
        return found;
    }

    @Nullable
    private static StructureAnchorBlockEntity pickPrimaryAnchor(final List<StructureAnchorBlockEntity> anchors, final Vec3 center) {
        if (anchors.isEmpty()) {
            return null;
        }
        return anchors.stream().min(Comparator
                .comparingInt((StructureAnchorBlockEntity a) -> a.getRole() == AnchorRole.LANDMARK ? 0 : 1)
                .thenComparingInt(a -> -(a.getConnectors().size() + a.getBoundsBoxes().size()))
                .thenComparingDouble(a -> Vec3.atCenterOf(a.getBlockPos()).distanceTo(center)))
                .orElse(null);
    }
}