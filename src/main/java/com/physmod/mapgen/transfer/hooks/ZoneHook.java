package com.physmod.mapgen.transfer.hooks;

import com.physmod.ambient.content.SoundPlayerBlockEntity;
import com.physmod.ambient.play.PlaylistMode;
import com.physmod.ambient.play.SoundPlayerSavedData;
import com.physmod.ambient.zone.ZoneSet;
import com.physmod.mapgen.MapgenTransform;
import com.physmod.mapgen.data.MapgenSavedData;
import com.physmod.mapgen.place.TemplatePlacer;
import com.physmod.mapgen.transfer.SubsystemTransferHook;
import com.physmod.mapgen.transfer.TransferBinding;
import com.physmod.mapgen.transfer.ZoneTransform;
import com.physmod.postfx.data.VisualFieldSavedData;
import com.physmod.postfx.model.VisualFieldConfig;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.StringTag;
import net.minecraft.nbt.Tag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.Mirror;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.List;

/**
 * VisualField + SoundPlayer zone transfer hook (13.5 PART L1). Captures the per-block
 * {@link VisualFieldSavedData} / {@link SoundPlayerSavedData} entries whose anchor block lies inside
 * the capture bounds, stores their CSG {@link ZoneSet}s <b>template-local</b> (rebased by the
 * capture origin), and rebuilds them at bind-time orientation via
 * {@link ZoneTransform#rotateTranslate} — rotating ALL constituent add/cut AABBs exactly.
 *
 * <p>Visual fields re-materialize through {@link VisualFieldSavedData#upsertRaw} (which reconciles
 * the placed BE via {@code applyFromSavedData}); sound players through the placed BE's zone set +
 * {@code applyConfig} (which upserts {@link SoundPlayerSavedData} via {@code markChanged}). The
 * POINT-source {@code sourcePoint} XYZ is transformed with the same convention. Playlist / volume /
 * fade / gates / shuffle / spatialFade / fadeInOnEnter / anchor-target settings pass through
 * unchanged. Whole-zoneGroup volumes not owned by a captured block are never touched — per-template
 * zones are owned by their template's anchor blocks, so partial regen only removes those.
 *
 * <p>Clear removes the per-block entries whose anchor position lies in the cleared hulls
 * (landmark-protected); the block-break path already removes them idempotently.
 */
public final class ZoneHook implements SubsystemTransferHook {

    public static final String ID = TransferBinding.KIND_ZONES;
    public static final String KEY_FIELDS = "Fields";
    public static final String KEY_PLAYERS = "Players";
    public static final String KEY_REL_X = "RelX";
    public static final String KEY_REL_Y = "RelY";
    public static final String KEY_REL_Z = "RelZ";
    public static final String KEY_ZONES = "Zones";
    public static final String KEY_CONFIG = "Config";
    public static final String KEY_HAS_POINT = "HasPoint";
    public static final String KEY_POINT_X = "PointRelX";
    public static final String KEY_POINT_Y = "PointRelY";
    public static final String KEY_POINT_Z = "PointRelZ";

    @Override
    public String id() {
        return ID;
    }

    // ------------------------------------------------------------------
    // Capture
    // ------------------------------------------------------------------

    @Override
    public void onCapture(final ServerLevel level, final List<AABB> bounds, final CompoundTag outSnapshot) {
        if (level == null || bounds == null || bounds.isEmpty()) {
            return;
        }
        final BlockPos origin = TransferBounds.captureOrigin(bounds);
        final Vec3 originVec = Vec3.atLowerCornerOf(origin);
        int total = 0;
        final ListTag fields = new ListTag();
        for (final VisualFieldSavedData.Entry entry : VisualFieldSavedData.get(level).values()) {
            if (total >= TransferBounds.MAX_TRANSFER_ENTRIES) {
                break;
            }
            if (!TransferBounds.inBounds(bounds, entry.pos())) {
                continue;
            }
            final CompoundTag e = new CompoundTag();
            putRel(e, entry.pos(), origin);
            e.put(KEY_ZONES, ZoneTransform.rebase(entry.zones(), originVec).save());
            e.put(KEY_CONFIG, entry.config().toTag());
            fields.add(e);
            total++;
        }
        final ListTag players = new ListTag();
        for (final SoundPlayerSavedData.Entry entry : SoundPlayerSavedData.get(level).values()) {
            if (total >= TransferBounds.MAX_TRANSFER_ENTRIES) {
                break;
            }
            if (!TransferBounds.inBounds(bounds, entry.pos())) {
                continue;
            }
            final CompoundTag e = new CompoundTag();
            putRel(e, entry.pos(), origin);
            e.put(KEY_ZONES, ZoneTransform.rebase(entry.zones(), originVec).save());
            e.put(KEY_CONFIG, soundConfigTag(entry));
            e.putBoolean(KEY_HAS_POINT, entry.hasPointSource());
            e.putDouble(KEY_POINT_X, entry.pointX() - origin.getX());
            e.putDouble(KEY_POINT_Y, entry.pointY() - origin.getY());
            e.putDouble(KEY_POINT_Z, entry.pointZ() - origin.getZ());
            players.add(e);
            total++;
        }
        if (!fields.isEmpty()) {
            outSnapshot.put(KEY_FIELDS, fields);
        }
        if (!players.isEmpty()) {
            outSnapshot.put(KEY_PLAYERS, players);
        }
    }

    private static void putRel(final CompoundTag e, final BlockPos pos, final BlockPos origin) {
        e.putInt(KEY_REL_X, pos.getX() - origin.getX());
        e.putInt(KEY_REL_Y, pos.getY() - origin.getY());
        e.putInt(KEY_REL_Z, pos.getZ() - origin.getZ());
    }

    /** SoundPlayer config snapshot (same schema as {@code MapgenCapture.soundConfigTag}; point stored rel). */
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
        final ListTag tracks = new ListTag();
        for (final String track : e.tracks()) {
            tracks.add(StringTag.valueOf(track));
        }
        t.put("Tracks", tracks);
        return t;
    }

    // ------------------------------------------------------------------
    // Place
    // ------------------------------------------------------------------

    @Override
    public void onPlace(final ServerLevel level, final BlockPos origin, final Rotation rotation, final Mirror mirror,
                        final CompoundTag snapshot, final String mapId) {
        if (level == null || origin == null || snapshot == null || !TransferBinding.subTagEnabled(snapshot)) {
            return;
        }
        final List<AABB> landmarkHulls = MapgenSavedData.get(level).allLandmarkHulls();
        final List<ZoneItem> items = new ArrayList<>();
        collectItems(snapshot, KEY_FIELDS, false, origin, rotation, mirror, landmarkHulls, items);
        collectItems(snapshot, KEY_PLAYERS, true, origin, rotation, mirror, landmarkHulls, items);
        if (!items.isEmpty()) {
            TemplatePlacer.enqueueTransferJob(new ZonePlaceJob(level, List.of(hullOfItems(items)), items));
        }
    }

    private static void collectItems(final CompoundTag snapshot, final String key, final boolean sound,
                                     final BlockPos origin, final Rotation rotation, final Mirror mirror,
                                     final List<AABB> landmarkHulls, final List<ZoneItem> items) {
        if (!snapshot.contains(key, Tag.TAG_LIST) || items.size() >= TransferBounds.MAX_TRANSFER_ENTRIES) {
            return;
        }
        final ListTag entries = snapshot.getList(key, Tag.TAG_COMPOUND);
        final Vec3 originVec = Vec3.atLowerCornerOf(origin);
        for (int i = 0; i < entries.size() && items.size() < TransferBounds.MAX_TRANSFER_ENTRIES; i++) {
            final CompoundTag entry = entries.getCompound(i);
            final BlockPos rel = new BlockPos(entry.getInt(KEY_REL_X), entry.getInt(KEY_REL_Y), entry.getInt(KEY_REL_Z));
            final BlockPos world = origin.offset(MapgenTransform.transformBlockPos(rel, rotation, mirror));
            if (TemplatePlacer.insideLandmarkHull(world, landmarkHulls)) {
                continue;
            }
            final ZoneSet local = new ZoneSet();
            if (entry.contains(KEY_ZONES, Tag.TAG_LIST)) {
                local.load(entry.getList(KEY_ZONES, Tag.TAG_COMPOUND));
            }
            final ZoneSet transformed = ZoneTransform.rotateTranslate(local, Vec3.ZERO, rotation, mirror, originVec);
            items.add(new ZoneItem(world, sound, transformed, entry.getCompound(KEY_CONFIG),
                    entry.getBoolean(KEY_HAS_POINT),
                    new Vec3(entry.getDouble(KEY_POINT_X), entry.getDouble(KEY_POINT_Y), entry.getDouble(KEY_POINT_Z)),
                    rotation, mirror, originVec));
        }
    }

    private static AABB hullOfItems(final List<ZoneItem> items) {
        double minX = Double.POSITIVE_INFINITY, minY = Double.POSITIVE_INFINITY, minZ = Double.POSITIVE_INFINITY;
        double maxX = Double.NEGATIVE_INFINITY, maxY = Double.NEGATIVE_INFINITY, maxZ = Double.NEGATIVE_INFINITY;
        for (final ZoneItem item : items) {
            minX = Math.min(minX, item.pos.getX());
            minY = Math.min(minY, item.pos.getY());
            minZ = Math.min(minZ, item.pos.getZ());
            maxX = Math.max(maxX, item.pos.getX() + 1.0d);
            maxY = Math.max(maxY, item.pos.getY() + 1.0d);
            maxZ = Math.max(maxZ, item.pos.getZ() + 1.0d);
            final AABB zb = item.zones.bounds();
            if (zb != null) {
                minX = Math.min(minX, zb.minX);
                minY = Math.min(minY, zb.minY);
                minZ = Math.min(minZ, zb.minZ);
                maxX = Math.max(maxX, zb.maxX);
                maxY = Math.max(maxY, zb.maxY);
                maxZ = Math.max(maxZ, zb.maxZ);
            }
        }
        return new AABB(minX, minY, minZ, maxX, maxY, maxZ);
    }

    /** One pre-transformed zone entry (zones already rotated; config/point applied on the tick). */
    private static final class ZoneItem {
        final BlockPos pos;
        final boolean sound;
        final ZoneSet zones;
        final CompoundTag config;
        final boolean hasPoint;
        final Vec3 pointRel;
        final Rotation rotation;
        final Mirror mirror;
        final Vec3 origin;

        ZoneItem(final BlockPos pos, final boolean sound, final ZoneSet zones, final CompoundTag config,
                 final boolean hasPoint, final Vec3 pointRel, final Rotation rotation, final Mirror mirror, final Vec3 origin) {
            this.pos = pos;
            this.sound = sound;
            this.zones = zones;
            this.config = config;
            this.hasPoint = hasPoint;
            this.pointRel = pointRel;
            this.rotation = rotation;
            this.mirror = mirror;
            this.origin = origin;
        }
    }

    /** Tick-spread zone re-materialization through the module SavedData public APIs. */
    private static final class ZonePlaceJob extends HookJob {
        private final List<ZoneItem> items;

        ZonePlaceJob(final ServerLevel level, final List<AABB> hulls, final List<ZoneItem> items) {
            super(level, hulls);
            this.items = items;
        }

        @Override
        protected int size() {
            return this.items.size();
        }

        @Override
        protected BlockPos itemPos(final int i) {
            return this.items.get(i).pos;
        }

        @Override
        protected void processItem(final int i) {
            final ZoneItem item = this.items.get(i);
            if (!item.sound) {
                // upsertRaw reconciles the placed BE (applyFromSavedData) and persists the snapshot.
                VisualFieldSavedData.upsertRaw(this.level, item.pos, item.zones,
                        VisualFieldConfig.fromTag(item.config));
                return;
            }
            if (!(this.level.getBlockEntity(item.pos) instanceof SoundPlayerBlockEntity be)) {
                return; // anchor block masked away — no player to bind
            }
            be.getZoneSet().clear();
            be.getZoneSet().load(item.zones.save());
            final Vec3 point = ZoneTransform.transformPoint(item.pointRel, Vec3.ZERO, item.rotation, item.mirror, item.origin);
            final CompoundTag c = item.config;
            final ListTag trackList = c.getList("Tracks", Tag.TAG_STRING);
            final List<String> tracks = new ArrayList<>(trackList.size());
            for (int t = 0; t < trackList.size(); t++) {
                tracks.add(trackList.getString(t));
            }
            be.applyConfig(PlaylistMode.byId(c.getInt("Mode")), c.getInt("Volume"), c.getInt("FadeMode"),
                    c.getInt("TimeGate"), c.getInt("WeatherGate"), c.getBoolean("MuteVanillaMusic"),
                    c.getBoolean("ServerSync"), c.getBoolean("FadeIn"), c.getBoolean("SpatialFade"),
                    c.getInt("FadeDistance"), c.getString("AnchorTarget"), c.getBoolean("AffectAnchorSelf"),
                    c.getInt("DelayMin"), c.getInt("DelayMax"), c.getBoolean("DelayRandom"),
                    item.hasPoint, point.x, point.y, point.z, tracks);
        }
    }

    // ------------------------------------------------------------------
    // Clear
    // ------------------------------------------------------------------

    @Override
    public void onClear(final ServerLevel level, final List<AABB> clearedHulls, final String mapId) {
        if (level == null || clearedHulls == null || clearedHulls.isEmpty()) {
            return;
        }
        final List<AABB> landmarkHulls = MapgenSavedData.get(level).allLandmarkHulls();
        final List<BlockPos> targets = new ArrayList<>();
        for (final VisualFieldSavedData.Entry entry : VisualFieldSavedData.get(level).values()) {
            if (TransferBounds.inBounds(clearedHulls, entry.pos())
                    && !TemplatePlacer.insideLandmarkHull(entry.pos(), landmarkHulls)) {
                targets.add(entry.pos());
            }
        }
        for (final SoundPlayerSavedData.Entry entry : SoundPlayerSavedData.get(level).values()) {
            if (TransferBounds.inBounds(clearedHulls, entry.pos())
                    && !TemplatePlacer.insideLandmarkHull(entry.pos(), landmarkHulls)) {
                targets.add(entry.pos());
            }
        }
        if (!targets.isEmpty()) {
            TemplatePlacer.enqueueTransferJob(new ZoneClearJob(level, clearedHulls, targets));
        }
    }

    /** Tick-spread per-block zone removal (both registries; idempotent with the block-break path). */
    private static final class ZoneClearJob extends HookJob {
        private final List<BlockPos> targets;

        ZoneClearJob(final ServerLevel level, final List<AABB> hulls, final List<BlockPos> targets) {
            super(level, hulls);
            this.targets = targets;
        }

        @Override
        protected int size() {
            return this.targets.size();
        }

        @Override
        protected BlockPos itemPos(final int i) {
            return this.targets.get(i);
        }

        @Override
        protected void processItem(final int i) {
            final BlockPos pos = this.targets.get(i);
            VisualFieldSavedData.remove(this.level, pos);
            SoundPlayerSavedData.remove(this.level, pos);
        }
    }
}
