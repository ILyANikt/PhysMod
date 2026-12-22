package com.physmod.mapgen.transfer.hooks;

import com.physmod.compat.decormod.DecorPropBridge;
import com.physmod.mapgen.data.MapgenSavedData;
import com.physmod.mapgen.place.TemplatePlacer;
import com.physmod.mapgen.transfer.SubsystemTransferHook;
import com.physmod.mapgen.transfer.TransferBinding;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Mirror;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.phys.AABB;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * DecorMod 3D-prop subsystem transfer hook (13.5 PART L1). Fully guarded by
 * {@link DecorPropBridge#available()} (ModList gate + fail-once reflection firewall) — a graceful
 * no-op without DecorMod, on a dedicated server, or headless. Captures FULL prop NBT (including
 * triggers) via the server prop index, places transformed copies through DecorMod's validated
 * server action path, and deletes props in cleared hulls through the phantom-cell-stripping delete
 * path. All heavy phases are tick-spread via {@link HookJob}s; destination chunks must be loaded.
 */
public final class DecorModHook implements SubsystemTransferHook {

    public static final String ID = TransferBinding.KIND_DECORMOD;
    public static final String KEY_PROPS = "Props";
    public static final String KEY_NBT = "Nbt";
    public static final String KEY_CHUNK = "Chunk";
    public static final String KEY_ORIGIN_X = "OriginX";
    public static final String KEY_ORIGIN_Y = "OriginY";
    public static final String KEY_ORIGIN_Z = "OriginZ";

    @Override
    public String id() {
        return ID;
    }

    // ------------------------------------------------------------------
    // Capture
    // ------------------------------------------------------------------

    @Override
    public void onCapture(final ServerLevel level, final List<AABB> bounds, final CompoundTag outSnapshot) {
        if (!DecorPropBridge.available() || level == null || bounds == null || bounds.isEmpty()) {
            return;
        }
        final BlockPos origin = TransferBounds.captureOrigin(bounds);
        final List<DecorPropBridge.PropEntry> props = DecorPropBridge.collect(level, bounds);
        final ListTag entries = new ListTag();
        for (final DecorPropBridge.PropEntry prop : props) {
            if (entries.size() >= TransferBounds.MAX_TRANSFER_ENTRIES) {
                break;
            }
            final CompoundTag e = new CompoundTag();
            e.put(KEY_NBT, prop.nbt);
            e.putLong(KEY_CHUNK, prop.chunk.toLong());
            entries.add(e);
        }
        if (!entries.isEmpty()) {
            outSnapshot.putInt(KEY_ORIGIN_X, origin.getX());
            outSnapshot.putInt(KEY_ORIGIN_Y, origin.getY());
            outSnapshot.putInt(KEY_ORIGIN_Z, origin.getZ());
            outSnapshot.put(KEY_PROPS, entries);
        }
    }

    // ------------------------------------------------------------------
    // Place
    // ------------------------------------------------------------------

    @Override
    public void onPlace(final ServerLevel level, final BlockPos origin, final Rotation rotation, final Mirror mirror,
                        final CompoundTag snapshot, final String mapId) {
        if (!DecorPropBridge.available() || level == null || origin == null || snapshot == null
                || !snapshot.contains(KEY_PROPS, Tag.TAG_LIST)
                || !TransferBinding.subTagEnabled(snapshot)) {
            return;
        }
        final BlockPos fromOrigin = snapshot.contains(KEY_ORIGIN_X, Tag.TAG_INT)
                ? new BlockPos(snapshot.getInt(KEY_ORIGIN_X), snapshot.getInt(KEY_ORIGIN_Y), snapshot.getInt(KEY_ORIGIN_Z))
                : origin;
        final List<AABB> landmarkHulls = MapgenSavedData.get(level).allLandmarkHulls();
        final ListTag entries = snapshot.getList(KEY_PROPS, Tag.TAG_COMPOUND);
        final List<PropItem> items = new ArrayList<>();
        final int count = Math.min(entries.size(), TransferBounds.MAX_TRANSFER_ENTRIES);
        for (int i = 0; i < count; i++) {
            final CompoundTag entry = entries.getCompound(i);
            final CompoundTag transformed = DecorPropBridge.transformPropNbt(
                    entry.getCompound(KEY_NBT), fromOrigin, origin, rotation, mirror);
            final BlockPos dest = BlockPos.containing(transformed.getDouble("px"),
                    transformed.getDouble("py"), transformed.getDouble("pz"));
            if (TemplatePlacer.insideLandmarkHull(dest, landmarkHulls)) {
                continue;
            }
            items.add(new PropItem(dest, transformed));
        }
        if (!items.isEmpty()) {
            TemplatePlacer.enqueueTransferJob(new PropPlaceJob(level, List.of(hullOfItems(items)), items, origin));
        }
    }

    private static AABB hullOfItems(final List<PropItem> items) {
        double minX = Double.POSITIVE_INFINITY, minY = Double.POSITIVE_INFINITY, minZ = Double.POSITIVE_INFINITY;
        double maxX = Double.NEGATIVE_INFINITY, maxY = Double.NEGATIVE_INFINITY, maxZ = Double.NEGATIVE_INFINITY;
        for (final PropItem item : items) {
            minX = Math.min(minX, item.pos.getX());
            minY = Math.min(minY, item.pos.getY());
            minZ = Math.min(minZ, item.pos.getZ());
            maxX = Math.max(maxX, item.pos.getX() + 1.0d);
            maxY = Math.max(maxY, item.pos.getY() + 1.0d);
            maxZ = Math.max(maxZ, item.pos.getZ() + 1.0d);
        }
        return new AABB(minX, minY, minZ, maxX, maxY, maxZ);
    }

    private static final class PropItem {
        final BlockPos pos;
        final CompoundTag nbt;

        PropItem(final BlockPos pos, final CompoundTag nbt) {
            this.pos = pos;
            this.nbt = nbt;
        }
    }

    /** Tick-spread prop placement through DecorMod's validated server action path. */
    private static final class PropPlaceJob extends HookJob {
        private final List<PropItem> items;
        private final BlockPos anchor;

        PropPlaceJob(final ServerLevel level, final List<AABB> hulls, final List<PropItem> items, final BlockPos anchor) {
            super(level, hulls);
            this.items = items;
            this.anchor = anchor;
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
            final PropItem item = this.items.get(i);
            DecorPropBridge.placeOne(this.level, item.nbt, this.anchor);
        }
    }

    // ------------------------------------------------------------------
    // Clear
    // ------------------------------------------------------------------

    @Override
    public void onClear(final ServerLevel level, final List<AABB> clearedHulls, final String mapId) {
        if (!DecorPropBridge.available() || level == null || clearedHulls == null || clearedHulls.isEmpty()) {
            return;
        }
        final List<AABB> landmarkHulls = MapgenSavedData.get(level).allLandmarkHulls();
        final List<DecorPropBridge.PropEntry> props = DecorPropBridge.collect(level, clearedHulls);
        final List<DeleteItem> items = new ArrayList<>();
        for (final DecorPropBridge.PropEntry prop : props) {
            final BlockPos pos = BlockPos.containing(prop.nbt.getDouble("px"),
                    prop.nbt.getDouble("py"), prop.nbt.getDouble("pz"));
            if (!TemplatePlacer.insideLandmarkHull(pos, landmarkHulls)) {
                items.add(new DeleteItem(pos, prop.id, prop.chunk));
            }
        }
        if (!items.isEmpty()) {
            TemplatePlacer.enqueueTransferJob(new PropClearJob(level, clearedHulls, items));
        }
    }

    private static final class DeleteItem {
        final BlockPos pos;
        final UUID id;
        final ChunkPos chunk;

        DeleteItem(final BlockPos pos, final UUID id, final ChunkPos chunk) {
            this.pos = pos;
            this.id = id;
            this.chunk = chunk;
        }
    }

    /** Tick-spread prop deletion (phantom cells stripped + clients synced by DecorMod's delete path). */
    private static final class PropClearJob extends HookJob {
        private final List<DeleteItem> items;

        PropClearJob(final ServerLevel level, final List<AABB> hulls, final List<DeleteItem> items) {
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
            final DeleteItem item = this.items.get(i);
            DecorPropBridge.deleteOne(this.level, item.id, item.chunk, item.pos);
        }
    }
}
