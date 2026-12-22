package com.physmod.mapgen.transfer.hooks;

import com.physmod.mapgen.MapgenTransform;
import com.physmod.mapgen.data.MapgenSavedData;
import com.physmod.mapgen.place.TemplatePlacer;
import com.physmod.mapgen.transfer.SubsystemTransferHook;
import com.physmod.mapgen.transfer.TransferBinding;
import com.physmod.postfx.content.FogEmitterBlockEntity;
import com.physmod.postfx.model.FogEmitterConfig;
import com.physmod.postfx.play.FogEmitterSavedData;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.Mth;
import net.minecraft.world.level.block.Mirror;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.phys.AABB;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Fog-emitter subsystem transfer hook (13.5 PART L1). Captures every {@link FogEmitterConfig} whose
 * emitter block lies inside the capture bounds and re-materializes it at bind-time orientation
 * after the static paste via {@link FogEmitterSavedData#upsert} (or the placed BE's
 * {@code applyConfig}, which also fixes the BE NBT so chunk reloads never revert the transform).
 *
 * <p><b>Transform convention:</b> the volume offset {@code offsetX/Y/Z} follows the vanilla
 * structure transform (mirror first, then CW rotation; Y passes through). The fog yaw convention
 * is the shader's {@code Ry(yaw)·Rx(pitch)} local→world frame, whose +yaw is CCW in Minecraft XZ —
 * so a CW structure rotation <b>subtracts</b> {@code rotDeg} (like loot, opposite of lights). The
 * mirror branch is the geometric reflection of the yaw frame and matches
 * {@link MapgenTransform#transformYaw} exactly (v0.1.55 H-4): LEFT_RIGHT (Z-flip) → {@code 180−yaw},
 * FRONT_BACK (X-flip) → {@code −yaw}. Pitch is unchanged under Y-rotation; the four volume shapes are
 * mirror-symmetric, so the mirror needs no size/axis swap (the yaw absorbs the rotation).
 */
public final class FogHook implements SubsystemTransferHook {

    public static final String ID = TransferBinding.KIND_FOG;
    public static final String KEY_EMITTERS = "Emitters";
    public static final String KEY_REL_X = "RelX";
    public static final String KEY_REL_Y = "RelY";
    public static final String KEY_REL_Z = "RelZ";
    public static final String KEY_CONFIG = "Config";

    @Override
    public String id() {
        return ID;
    }

    // ------------------------------------------------------------------
    // Pure transform helpers (headless-testable)
    // ------------------------------------------------------------------

    /**
     * Fog yaw under the structure transform: mirror first with the SAME branch as
     * {@link MapgenTransform#transformYaw} (H-4, v0.1.55: LEFT_RIGHT/Z-flip → {@code 180−yaw},
     * FRONT_BACK/X-flip → {@code −yaw} — a plain sign flip was wrong for LEFT_RIGHT), then CW
     * rotation subtracts {@code 90°×steps} (the shader's Ry frame is CCW-positive in Minecraft XZ).
     * Wrapped to {@code [-180, 180)} — the {@link FogEmitterConfig} sanitization range.
     */
    public static float transformFogYaw(final float yawDeg, final Rotation rotation, final Mirror mirror) {
        float y = yawDeg;
        if (mirror == Mirror.LEFT_RIGHT) {
            y = 180.0f - y;
        } else if (mirror == Mirror.FRONT_BACK) {
            y = -y;
        }
        y -= (rotation.ordinal() & 3) * 90.0f;
        return Mth.wrapDegrees(y);
    }

    /** Rotates/mirrors the volume offset + yaw; every other channel passes through unchanged. */
    public static FogEmitterConfig transformConfig(final FogEmitterConfig cfg, final Rotation rotation, final Mirror mirror) {
        final double[] off = MapgenTransform.transformOffset(cfg.offsetX(), cfg.offsetY(), cfg.offsetZ(), rotation, mirror);
        return cfg.toBuilder()
                .offsetX((float) off[0]).offsetY((float) off[1]).offsetZ((float) off[2])
                .yawDeg(transformFogYaw(cfg.yawDeg(), rotation, mirror))
                .build();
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
        final ListTag emitters = new ListTag();
        for (final Map.Entry<BlockPos, FogEmitterConfig> entry : FogEmitterSavedData.get(level).snapshot().entrySet()) {
            if (emitters.size() >= TransferBounds.MAX_TRANSFER_ENTRIES) {
                break;
            }
            final BlockPos pos = entry.getKey();
            if (!TransferBounds.inBounds(bounds, pos)) {
                continue;
            }
            final CompoundTag e = new CompoundTag();
            e.putInt(KEY_REL_X, pos.getX() - origin.getX());
            e.putInt(KEY_REL_Y, pos.getY() - origin.getY());
            e.putInt(KEY_REL_Z, pos.getZ() - origin.getZ());
            e.put(KEY_CONFIG, entry.getValue().toTag());
            emitters.add(e);
        }
        if (!emitters.isEmpty()) {
            outSnapshot.put(KEY_EMITTERS, emitters);
        }
    }

    // ------------------------------------------------------------------
    // Place
    // ------------------------------------------------------------------

    @Override
    public void onPlace(final ServerLevel level, final BlockPos origin, final Rotation rotation, final Mirror mirror,
                        final CompoundTag snapshot, final String mapId) {
        if (level == null || origin == null || snapshot == null
                || !snapshot.contains(KEY_EMITTERS, Tag.TAG_LIST)
                || !TransferBinding.subTagEnabled(snapshot)) {
            return;
        }
        final ListTag entries = snapshot.getList(KEY_EMITTERS, Tag.TAG_COMPOUND);
        final List<AABB> landmarkHulls = MapgenSavedData.get(level).allLandmarkHulls();
        final List<FogItem> items = new ArrayList<>();
        final int count = Math.min(entries.size(), TransferBounds.MAX_TRANSFER_ENTRIES);
        for (int i = 0; i < count; i++) {
            final CompoundTag entry = entries.getCompound(i);
            final BlockPos rel = new BlockPos(entry.getInt(KEY_REL_X), entry.getInt(KEY_REL_Y), entry.getInt(KEY_REL_Z));
            final BlockPos world = origin.offset(MapgenTransform.transformBlockPos(rel, rotation, mirror));
            if (TemplatePlacer.insideLandmarkHull(world, landmarkHulls)) {
                continue;
            }
            items.add(new FogItem(world, transformConfig(FogEmitterConfig.fromTag(entry.getCompound(KEY_CONFIG)), rotation, mirror)));
        }
        if (!items.isEmpty()) {
            TemplatePlacer.enqueueTransferJob(new FogPlaceJob(level, List.of(hullOfItems(items)), items));
        }
    }

    private static AABB hullOfItems(final List<FogItem> items) {
        double minX = Double.POSITIVE_INFINITY, minY = Double.POSITIVE_INFINITY, minZ = Double.POSITIVE_INFINITY;
        double maxX = Double.NEGATIVE_INFINITY, maxY = Double.NEGATIVE_INFINITY, maxZ = Double.NEGATIVE_INFINITY;
        for (final FogItem item : items) {
            minX = Math.min(minX, item.pos.getX());
            minY = Math.min(minY, item.pos.getY());
            minZ = Math.min(minZ, item.pos.getZ());
            maxX = Math.max(maxX, item.pos.getX() + 1.0d);
            maxY = Math.max(maxY, item.pos.getY() + 1.0d);
            maxZ = Math.max(maxZ, item.pos.getZ() + 1.0d);
        }
        return new AABB(minX, minY, minZ, maxX, maxY, maxZ);
    }

    private static final class FogItem {
        final BlockPos pos;
        final FogEmitterConfig config;

        FogItem(final BlockPos pos, final FogEmitterConfig config) {
            this.pos = pos;
            this.config = config;
        }
    }

    /**
     * Tick-spread fog re-materialization. Prefers the placed BE's {@code applyConfig} (updates BE
     * NBT + SavedData + client sync in one call); falls back to a direct SavedData upsert when the
     * emitter block was masked away (the volume registry is the render source of truth).
     */
    private static final class FogPlaceJob extends HookJob {
        private final List<FogItem> items;

        FogPlaceJob(final ServerLevel level, final List<AABB> hulls, final List<FogItem> items) {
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
            final FogItem item = this.items.get(i);
            if (this.level.getBlockEntity(item.pos) instanceof FogEmitterBlockEntity be) {
                be.applyConfig(item.config);
            } else {
                FogEmitterSavedData.upsert(this.level, item.pos, item.config);
            }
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
        for (final BlockPos pos : FogEmitterSavedData.get(level).snapshot().keySet()) {
            if (TransferBounds.inBounds(clearedHulls, pos)
                    && !TemplatePlacer.insideLandmarkHull(pos, landmarkHulls)) {
                targets.add(pos);
            }
        }
        if (!targets.isEmpty()) {
            TemplatePlacer.enqueueTransferJob(new FogClearJob(level, clearedHulls, targets));
        }
    }

    /** Tick-spread fog-emitter removal in cleared hulls (the block break path is idempotent). */
    private static final class FogClearJob extends HookJob {
        private final List<BlockPos> targets;

        FogClearJob(final ServerLevel level, final List<AABB> hulls, final List<BlockPos> targets) {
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
            FogEmitterSavedData.remove(this.level, this.targets.get(i));
        }
    }
}
