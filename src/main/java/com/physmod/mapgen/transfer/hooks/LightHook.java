package com.physmod.mapgen.transfer.hooks;

import com.physmod.PhysMod;
import com.physmod.lights.data.LightSavedData;
import com.physmod.lights.model.LightAnchorType;
import com.physmod.lights.model.LightData;
import com.physmod.lights.model.LightKeyframe;
import com.physmod.lights.network.C2STeleportToLightPacket;
import com.physmod.lights.network.LightNetwork;
import com.physmod.lights.network.S2CLightRemovePacket;
import com.physmod.lights.network.S2CLightUpsertPacket;
import com.physmod.mapgen.MapgenTransform;
import com.physmod.mapgen.data.MapgenSavedData;
import com.physmod.mapgen.place.TemplatePlacer;
import com.physmod.mapgen.transfer.SubsystemTransferHook;
import com.physmod.mapgen.transfer.TransferBinding;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.block.Mirror;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

/**
 * Custom-light subsystem transfer hook (13.5 PART L1). Captures STATIC lights inside the capture
 * bounds (except lights bound to in-bounds Structure Anchors — the anchor's {@code materializeCopy}
 * re-materializes those), converts dynamic FOLLOW/FLASHLIGHT lights inside the volume to STATIC at
 * their last resolved world position (the 0.1.17 {@code /fm light anchor static} mechanism), and
 * skips VS_SHIP lights entirely (VS2 lane).
 *
 * <p><b>Conventions reuse the anchor semantics exactly:</b> relative position to the hull min
 * corner; light yaw <b>adds</b> the CW rotation (opposite of loot — Minecraft CW yaw convention);
 * mirror first (LEFT_RIGHT → {@code 180−yaw}, FRONT_BACK → {@code −yaw}); keyframes (≤ 32) rotate
 * with the structure around the light's capture position; NBT flags {@code unloadWithChunk} /
 * {@code ignoreFog} and every visual property survive via {@link LightData#toTag()}. Place
 * allocates a fresh unique id (anchor {@code allocateUniqueLightId} semantics) and syncs via
 * {@code S2CLightUpsertPacket}. Clear removes static lights in the cleared hulls (landmark- and
 * surviving-anchor-protected) with {@code S2CLightRemovePacket}.
 */
public final class LightHook implements SubsystemTransferHook {

    public static final String ID = TransferBinding.KIND_LIGHTS;
    public static final String KEY_LIGHTS = "Lights";
    public static final String KEY_REL_X = "RelX";
    public static final String KEY_REL_Y = "RelY";
    public static final String KEY_REL_Z = "RelZ";
    public static final String KEY_LIGHT = "Light";

    @Override
    public String id() {
        return ID;
    }

    // ------------------------------------------------------------------
    // Pure keyframe transform (headless-testable; anchor rotateKeyframes semantics)
    // ------------------------------------------------------------------

    /**
     * Rotates/mirrors keyframe positions around {@code oldCenter} into {@code newCenter} and adds
     * the CW rotation to keyframe yaw (light convention). Caps at {@link LightKeyframe#MAX_KEYFRAMES}.
     * Pitch/roll and every visual channel pass through unchanged.
     */
    public static List<LightKeyframe> rotateKeyframes(final List<LightKeyframe> keyframes, final Vec3 oldCenter,
                                                      final Vec3 newCenter, final Rotation rotation, final Mirror mirror) {
        if (keyframes == null || keyframes.isEmpty()) {
            return List.of();
        }
        final int cap = Math.min(keyframes.size(), LightKeyframe.MAX_KEYFRAMES);
        final List<LightKeyframe> out = new ArrayList<>(cap);
        for (int i = 0; i < cap; i++) {
            final LightKeyframe k = keyframes.get(i);
            final double[] t = MapgenTransform.transformOffset(
                    k.x() - oldCenter.x, k.y() - oldCenter.y, k.z() - oldCenter.z, rotation, mirror);
            out.add(new LightKeyframe(
                    k.durationTicks(), k.easing(),
                    newCenter.x + t[0], newCenter.y + t[1], newCenter.z + t[2],
                    MapgenTransform.transformYaw(k.yaw(), rotation, mirror), k.pitch(), k.roll(),
                    k.color(), k.radius(), k.distance(), k.intensity(),
                    k.atmosphere(), k.luminosity(),
                    k.stretchX(), k.stretchY(), k.stretchZ(), k.angle()
            ).sanitized());
        }
        return out;
    }

    // ------------------------------------------------------------------
    // Capture
    // ------------------------------------------------------------------

    /**
     * Encodes one captured light exactly as stored in the snapshot: offsets relative to the capture
     * origin plus the full unmutated {@link LightData#toTag()} payload (whose {@code X/Y/Z} are the
     * absolute capture-time center used to rebase keyframes on placement).
     */
    public static CompoundTag captureEntry(final LightData materialized, final BlockPos captureOrigin) {
        final CompoundTag entry = new CompoundTag();
        entry.putDouble(KEY_REL_X, materialized.x() - captureOrigin.getX());
        entry.putDouble(KEY_REL_Y, materialized.y() - captureOrigin.getY());
        entry.putDouble(KEY_REL_Z, materialized.z() - captureOrigin.getZ());
        entry.put(KEY_LIGHT, materialized.toTag());
        return entry;
    }

    @Override
    public void onCapture(final ServerLevel level, final List<AABB> bounds, final CompoundTag outSnapshot) {
        if (level == null || bounds == null || bounds.isEmpty()) {
            return;
        }
        final BlockPos origin = TransferBounds.captureOrigin(bounds);
        final String dim = level.dimension().location().toString();
        final Set<String> anchorBound = TransferBounds.anchorBoundLights(level, bounds);
        final ListTag lights = new ListTag();
        for (final LightData light : LightSavedData.get(level).all()) {
            if (lights.size() >= TransferBounds.MAX_TRANSFER_ENTRIES) {
                break;
            }
            if (!dim.equals(light.dimension())
                    || !TransferBounds.inBounds(bounds, light.x(), light.y(), light.z())
                    || anchorBound.contains(light.id().toLowerCase(Locale.ROOT))) {
                continue;
            }
            final LightData materialized = toStatic(level, light);
            if (materialized == null) {
                continue; // VS_SHIP (VS2 lane) or unresolved dynamic target
            }
            final CompoundTag entry = captureEntry(materialized, origin);
            lights.add(entry);
        }
        if (!lights.isEmpty()) {
            outSnapshot.put(KEY_LIGHTS, lights);
        }
    }

    /**
     * 0.1.17 dynamic→STATIC conversion: FOLLOW resolves its target's world position; FLASHLIGHT
     * additionally freezes the target's eye position + look aim. VS_SHIP returns null (VS2 lane).
     * An unresolved dynamic target returns null (nothing deterministic to capture).
     */
    @Nullable
    private static LightData toStatic(final ServerLevel level, final LightData light) {
        if (light.anchorType() == LightAnchorType.STATIC) {
            return light;
        }
        if (light.anchorType() != LightAnchorType.FOLLOW && light.anchorType() != LightAnchorType.FLASHLIGHT) {
            return null;
        }
        final Vec3 world = C2STeleportToLightPacket.resolveServerWorldPos(level, light, null);
        if (world == null || !Double.isFinite(world.x) || !Double.isFinite(world.y) || !Double.isFinite(world.z)) {
            return null;
        }
        final LightData.Builder b = light.toBuilder()
                .anchorType(LightAnchorType.STATIC)
                .shipId(-1L)
                .target("")
                .pos(world.x, world.y, world.z)
                .offset(0.0d, 0.0d, 0.0d);
        if (light.anchorType() == LightAnchorType.FLASHLIGHT) {
            final Entity target = resolveTargetEntity(level, light);
            if (target != null) {
                final Vec3 eye = target.getEyePosition().add(light.offsetX(), light.offsetY(), light.offsetZ());
                b.pos(eye.x, eye.y, eye.z);
                final Vec3 look = target.getLookAngle();
                if (look.lengthSqr() > 1.0e-6) {
                    final Vec3 dn = look.normalize();
                    b.yaw((float) Math.toDegrees(Math.atan2(-dn.x, dn.z)))
                            .pitch((float) Math.toDegrees(Math.asin(Mth.clamp(-dn.y, -1.0, 1.0))));
                }
            }
        }
        return b.build();
    }

    /** Target resolution mirroring {@code LightCommands.resolveTargetEntity} (no command-source fallback). */
    @Nullable
    private static Entity resolveTargetEntity(final ServerLevel level, final LightData light) {
        final String target = light.target() == null ? "" : light.target().trim();
        if (target.isEmpty() || "@self".equalsIgnoreCase(target) || "@s".equalsIgnoreCase(target)) {
            return null;
        }
        if (target.regionMatches(true, 0, "tag:", 0, 4)) {
            final String tag = target.substring(4);
            for (final Entity e : level.getAllEntities()) {
                if (e.isAlive() && e.getTags().contains(tag)) {
                    return e;
                }
            }
            return null;
        }
        try {
            return level.getEntity(UUID.fromString(target));
        } catch (final IllegalArgumentException ignored) {
            for (final var p : level.players()) {
                if (p.getGameProfile().getName().equalsIgnoreCase(target)) {
                    return p;
                }
            }
            return null;
        }
    }

    // ------------------------------------------------------------------
    // Place
    // ------------------------------------------------------------------

    /** New world center of a snapshot entry under the placement transform ({@code origin + T(rel)}). */
    public static Vec3 placementCenter(final CompoundTag entry, final BlockPos origin,
                                       final Rotation rotation, final Mirror mirror) {
        final double[] t = MapgenTransform.transformOffset(
                entry.getDouble(KEY_REL_X), entry.getDouble(KEY_REL_Y), entry.getDouble(KEY_REL_Z),
                rotation, mirror);
        return new Vec3(origin.getX() + t[0], origin.getY() + t[1], origin.getZ() + t[2]);
    }

    /**
     * Absolute capture-time light center stored in the unmutated {@code Light} tag ({@code X/Y/Z});
     * keyframes are absolute world positions relative to this center, not to the placement origin.
     * Legacy snapshots without a usable {@code X/Y/Z} fall back to {@code fallbackCenter}.
     */
    public static Vec3 capturedCenter(final CompoundTag lightNbt, final Vec3 fallbackCenter) {
        if (lightNbt != null && lightNbt.contains("X") && lightNbt.contains("Y") && lightNbt.contains("Z")) {
            final double x = lightNbt.getDouble("X");
            final double y = lightNbt.getDouble("Y");
            final double z = lightNbt.getDouble("Z");
            if (Double.isFinite(x) && Double.isFinite(y) && Double.isFinite(z)) {
                return new Vec3(x, y, z);
            }
        }
        return fallbackCenter;
    }

    /**
     * Pure real place path for one snapshot entry: derives the old center from the captured tag,
     * transforms keyframes into the placed center, allocates the given id/dimension and forces STATIC.
     */
    public static LightData materializeEntry(final CompoundTag entry, final BlockPos origin,
                                             final Rotation rotation, final Mirror mirror,
                                             final String targetId, final String dimension) {
        final CompoundTag lightNbt = entry.getCompound(KEY_LIGHT);
        final LightData template = LightData.fromTag(lightNbt);
        final Vec3 rel = new Vec3(entry.getDouble(KEY_REL_X), entry.getDouble(KEY_REL_Y), entry.getDouble(KEY_REL_Z));
        final Vec3 oldCenter = capturedCenter(lightNbt,
                new Vec3(origin.getX() + rel.x, origin.getY() + rel.y, origin.getZ() + rel.z));
        final Vec3 newCenter = placementCenter(entry, origin, rotation, mirror);
        final List<LightKeyframe> keyframes = rotateKeyframes(
                template.keyframes(), oldCenter, newCenter, rotation, mirror);
        return template.toBuilder()
                .id(targetId)
                .dimension(dimension)
                .anchorType(LightAnchorType.STATIC)
                .shipId(-1L)
                .pos(newCenter.x, newCenter.y, newCenter.z)
                .rotation(MapgenTransform.transformYaw(template.yaw(), rotation, mirror),
                        template.pitch(), template.roll())
                .keyframes(keyframes)
                .build();
    }

    @Override
    public void onPlace(final ServerLevel level, final BlockPos origin, final Rotation rotation, final Mirror mirror,
                        final CompoundTag snapshot, final String mapId) {
        if (level == null || origin == null || snapshot == null
                || !snapshot.contains(KEY_LIGHTS, Tag.TAG_LIST)
                || !TransferBinding.subTagEnabled(snapshot)) {
            return;
        }
        final ListTag entries = snapshot.getList(KEY_LIGHTS, Tag.TAG_COMPOUND);
        final List<AABB> landmarkHulls = MapgenSavedData.get(level).allLandmarkHulls();
        final List<LightItem> items = new ArrayList<>();
        final int count = Math.min(entries.size(), TransferBounds.MAX_TRANSFER_ENTRIES);
        for (int i = 0; i < count; i++) {
            final CompoundTag entry = entries.getCompound(i);
            final Vec3 world = placementCenter(entry, origin, rotation, mirror);
            if (TemplatePlacer.insideLandmarkHull(BlockPos.containing(world), landmarkHulls)) {
                continue;
            }
            items.add(new LightItem(entry, origin, world, rotation, mirror));
        }
        if (!items.isEmpty()) {
            TemplatePlacer.enqueueTransferJob(new LightPlaceJob(level, itemHull(items), items));
        }
    }

    /** One pre-transformed light: snapshot entry + capture/place centers (id allocation happens on the tick). */
    private static final class LightItem {
        final CompoundTag snapshotEntry;
        final BlockPos origin;
        final Vec3 newCenter;
        final Rotation rotation;
        final Mirror mirror;

        LightItem(final CompoundTag snapshotEntry, final BlockPos origin, final Vec3 newCenter,
                  final Rotation rotation, final Mirror mirror) {
            this.snapshotEntry = snapshotEntry;
            this.origin = origin;
            this.newCenter = newCenter;
            this.rotation = rotation;
            this.mirror = mirror;
        }
    }

    private static List<AABB> itemHull(final List<LightItem> items) {
        double minX = Double.POSITIVE_INFINITY, minY = Double.POSITIVE_INFINITY, minZ = Double.POSITIVE_INFINITY;
        double maxX = Double.NEGATIVE_INFINITY, maxY = Double.NEGATIVE_INFINITY, maxZ = Double.NEGATIVE_INFINITY;
        for (final LightItem item : items) {
            minX = Math.min(minX, item.newCenter.x);
            minY = Math.min(minY, item.newCenter.y);
            minZ = Math.min(minZ, item.newCenter.z);
            maxX = Math.max(maxX, item.newCenter.x);
            maxY = Math.max(maxY, item.newCenter.y);
            maxZ = Math.max(maxZ, item.newCenter.z);
        }
        return List.of(new AABB(minX - 1, minY - 1, minZ - 1, maxX + 1, maxY + 1, maxZ + 1));
    }

    /** Tick-spread light materialization (unique id + rotated keyframes + upsert + dimension sync). */
    private static final class LightPlaceJob extends HookJob {
        private final List<LightItem> items;

        LightPlaceJob(final ServerLevel level, final List<AABB> hulls, final List<LightItem> items) {
            super(level, hulls);
            this.items = items;
        }

        @Override
        protected int size() {
            return this.items.size();
        }

        @Override
        protected BlockPos itemPos(final int i) {
            return BlockPos.containing(this.items.get(i).newCenter);
        }

        @Override
        protected void processItem(final int i) {
            final LightItem item = this.items.get(i);
            try {
                final LightData template = LightData.fromTag(item.snapshotEntry.getCompound(KEY_LIGHT));
                final LightSavedData data = LightSavedData.get(this.level);
                final String targetId = allocateUniqueLightId(data, template.id());
                if (targetId == null) {
                    return;
                }
                final LightData materialized = materializeEntry(item.snapshotEntry, item.origin,
                        item.rotation, item.mirror, targetId,
                        this.level.dimension().location().toString());
                if (data.upsert(materialized)) {
                    LightNetwork.sendToDimension(this.level, new S2CLightUpsertPacket(materialized));
                }
            } catch (final Exception e) {
                PhysMod.LOGGER.warn("[Mapgen] Light transfer failed at {}: {}",
                        BlockPos.containing(item.newCenter).toShortString(), e.toString());
            }
        }
    }

    /** Anchor {@code allocateUniqueLightId} semantics: base id, then {@code _1.._9999} suffixes. */
    @Nullable
    static String allocateUniqueLightId(final LightSavedData data, final String baseId) {
        final String cleanBase = LightData.sanitizeId(baseId);
        if (data.get(cleanBase) == null) {
            return cleanBase;
        }
        for (int n = 1; n <= 9999; n++) {
            final String cand = LightData.sanitizeId(cleanBase + "_" + n);
            if (data.get(cand) == null) {
                return cand;
            }
        }
        return null;
    }

    // ------------------------------------------------------------------
    // Clear
    // ------------------------------------------------------------------

    @Override
    public void onClear(final ServerLevel level, final List<AABB> clearedHulls, final String mapId) {
        if (level == null || clearedHulls == null || clearedHulls.isEmpty()) {
            return;
        }
        final TransferBounds.AnchorBindings surviving = TransferBounds.survivingAnchorBindings(
                level, clearedHulls, com.physmod.structure.StructureAnchorBlockEntity.MAX_BIND_RADIUS);
        final List<AABB> landmarkHulls = MapgenSavedData.get(level).allLandmarkHulls();
        final String dim = level.dimension().location().toString();
        final List<LightData> targets = new ArrayList<>();
        for (final LightData light : LightSavedData.get(level).all()) {
            if (light.anchorType() != LightAnchorType.STATIC || !dim.equals(light.dimension())
                    || !TransferBounds.inBounds(clearedHulls, light.x(), light.y(), light.z())
                    || surviving.lights.contains(light.id().toLowerCase(Locale.ROOT))
                    || TemplatePlacer.insideLandmarkHull(BlockPos.containing(light.x(), light.y(), light.z()), landmarkHulls)) {
                continue;
            }
            targets.add(light);
        }
        if (!targets.isEmpty()) {
            TemplatePlacer.enqueueTransferJob(new LightClearJob(level, clearedHulls, targets));
        }
    }

    /** Tick-spread static-light removal in cleared hulls (protection applied at enqueue). */
    private static final class LightClearJob extends HookJob {
        private final List<LightData> targets;

        LightClearJob(final ServerLevel level, final List<AABB> hulls, final List<LightData> targets) {
            super(level, hulls);
            this.targets = targets;
        }

        @Override
        protected int size() {
            return this.targets.size();
        }

        @Override
        protected BlockPos itemPos(final int i) {
            final LightData l = this.targets.get(i);
            return BlockPos.containing(l.x(), l.y(), l.z());
        }

        @Override
        protected void processItem(final int i) {
            final LightData removed = LightSavedData.get(this.level).remove(this.targets.get(i).id());
            if (removed != null) {
                LightNetwork.sendToDimension(this.level, new S2CLightRemovePacket(removed.id()));
            }
        }
    }
}
