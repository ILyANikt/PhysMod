package com.physmod.mapgen.transfer.hooks;

import com.physmod.PhysMod;
import com.physmod.loot.entity.LootSpotEntity;
import com.physmod.mapgen.MapgenTransform;
import com.physmod.mapgen.data.MapgenSavedData;
import com.physmod.mapgen.place.TemplatePlacer;
import com.physmod.mapgen.transfer.SubsystemTransferHook;
import com.physmod.mapgen.transfer.TransferBinding;
import com.physmod.registry.ModEntities;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.Mth;
import net.minecraft.world.level.block.Mirror;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * Loot-spot subsystem transfer hook (13.5 PART L1). Captures every {@link LootSpotEntity} inside the
 * capture bounds that is NOT bound to an in-bounds Structure Anchor (anchor-bound spots are
 * re-materialized by the anchor's own {@code materializeCopy} on paste — transferring them here too
 * would duplicate them), and re-spawns fresh independent spots at bind-time orientation after the
 * static paste.
 *
 * <p><b>Conventions reuse the anchor semantics exactly</b> ({@code StructureAnchorBlockEntity}):
 * relative position to the hull min corner; loot yaw <b>subtracts</b> the CW rotation
 * ({@code LootSpotRenderer} rotates CCW — the 0.1.17 B1 convention); mirror flips the yaw sign
 * first (LEFT_RIGHT → {@code 180−yaw}, FRONT_BACK → {@code −yaw}); full pool NBT / datapack
 * {@code LootTable} / {@code emptyWeight} / respawn mode (Timer/Manual/Infinite, absolute
 * {@code ReadyAtGameTime}) survive via the complete entity NBT; fresh UUID + fresh {@code SpotId};
 * VS2 ship-pose tags stripped; non-manual inactive spots roll immediately like the anchor copy.
 *
 * <p>Clear removes spots inside the cleared hulls except landmark-protected positions and spots
 * bound to anchors that SURVIVE the clear (their anchor still owns them). Server-thread only;
 * heavy phases are tick-spread via {@link HookJob}s on the shared placer queue.
 */
public final class LootHook implements SubsystemTransferHook {

    public static final String ID = TransferBinding.KIND_LOOT;
    public static final String KEY_SPOTS = "Spots";
    public static final String KEY_REL_X = "RelX";
    public static final String KEY_REL_Y = "RelY";
    public static final String KEY_REL_Z = "RelZ";
    public static final String KEY_YAW = "Yaw";
    public static final String KEY_PITCH = "Pitch";
    public static final String KEY_ROLL = "Roll";
    public static final String KEY_NBT = "Nbt";

    @Override
    public String id() {
        return ID;
    }

    // ------------------------------------------------------------------
    // Pure yaw convention (headless-testable)
    // ------------------------------------------------------------------

    /**
     * Loot display yaw under the vanilla structure transform: mirror first (LEFT_RIGHT/Z-flip →
     * {@code 180−yaw}, FRONT_BACK/X-flip → {@code −yaw}), then <b>subtract</b> {@code 90°×steps}
     * (opposite of lights — the loot renderer interprets yaw CCW).
     */
    public static float transformLootYaw(final float yaw, final Rotation rotation, final Mirror mirror) {
        float y = yaw;
        if (mirror == Mirror.LEFT_RIGHT) {
            y = 180.0f - y;
        } else if (mirror == Mirror.FRONT_BACK) {
            y = -y;
        }
        y -= (rotation.ordinal() & 3) * 90.0f;
        return Mth.wrapDegrees(y);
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
        final Set<UUID> anchorBound = TransferBounds.anchorBoundLoot(level, bounds);
        final AABB hull = TransferBounds.hullOf(bounds);
        final ListTag spots = new ListTag();
        for (final LootSpotEntity spot : level.getEntitiesOfClass(LootSpotEntity.class, hull)) {
            if (spots.size() >= TransferBounds.MAX_TRANSFER_ENTRIES) {
                break;
            }
            if (!TransferBounds.inBounds(bounds, spot.getX(), spot.getY(), spot.getZ())
                    || anchorBound.contains(spot.getUUID())) {
                continue;
            }
            final CompoundTag entry = new CompoundTag();
            entry.putDouble(KEY_REL_X, spot.getX() - origin.getX());
            entry.putDouble(KEY_REL_Y, spot.getY() - origin.getY());
            entry.putDouble(KEY_REL_Z, spot.getZ() - origin.getZ());
            final org.joml.Vector3f rot = spot.getRotation();
            entry.putFloat(KEY_YAW, rot.x());
            entry.putFloat(KEY_PITCH, rot.y());
            entry.putFloat(KEY_ROLL, rot.z());
            final CompoundTag nbt = new CompoundTag();
            spot.save(nbt);
            entry.put(KEY_NBT, nbt);
            spots.add(entry);
        }
        if (!spots.isEmpty()) {
            outSnapshot.put(KEY_SPOTS, spots);
        }
    }

    // ------------------------------------------------------------------
    // Place
    // ------------------------------------------------------------------

    @Override
    public void onPlace(final ServerLevel level, final BlockPos origin, final Rotation rotation, final Mirror mirror,
                        final CompoundTag snapshot, final String mapId) {
        if (level == null || origin == null || snapshot == null
                || !snapshot.contains(KEY_SPOTS, Tag.TAG_LIST)
                || !TransferBinding.subTagEnabled(snapshot)) {
            return;
        }
        final ListTag entries = snapshot.getList(KEY_SPOTS, Tag.TAG_COMPOUND);
        final List<AABB> landmarkHulls = MapgenSavedData.get(level).allLandmarkHulls();
        final List<SpotItem> items = new ArrayList<>();
        final int count = Math.min(entries.size(), TransferBounds.MAX_TRANSFER_ENTRIES);
        for (int i = 0; i < count; i++) {
            final CompoundTag entry = entries.getCompound(i);
            final double[] t = MapgenTransform.transformOffset(
                    entry.getDouble(KEY_REL_X), entry.getDouble(KEY_REL_Y), entry.getDouble(KEY_REL_Z),
                    rotation, mirror);
            final Vec3 world = new Vec3(origin.getX() + t[0], origin.getY() + t[1], origin.getZ() + t[2]);
            if (TemplatePlacer.insideLandmarkHull(BlockPos.containing(world), landmarkHulls)) {
                continue;
            }
            items.add(new SpotItem(world,
                    transformLootYaw(entry.getFloat(KEY_YAW), rotation, mirror),
                    entry.getFloat(KEY_PITCH), entry.getFloat(KEY_ROLL),
                    entry.getCompound(KEY_NBT)));
        }
        if (!items.isEmpty()) {
            TemplatePlacer.enqueueTransferJob(new LootPlaceJob(level, itemHull(items), items));
        }
    }

    /** Ticket footprint: union of the pre-transformed spot positions (1-block margin). */
    private static List<AABB> itemHull(final List<SpotItem> items) {
        double minX = Double.POSITIVE_INFINITY, minY = Double.POSITIVE_INFINITY, minZ = Double.POSITIVE_INFINITY;
        double maxX = Double.NEGATIVE_INFINITY, maxY = Double.NEGATIVE_INFINITY, maxZ = Double.NEGATIVE_INFINITY;
        for (final SpotItem item : items) {
            minX = Math.min(minX, item.world.x);
            minY = Math.min(minY, item.world.y);
            minZ = Math.min(minZ, item.world.z);
            maxX = Math.max(maxX, item.world.x);
            maxY = Math.max(maxY, item.world.y);
            maxZ = Math.max(maxZ, item.world.z);
        }
        return List.of(new AABB(minX - 1, minY - 1, minZ - 1, maxX + 1, maxY + 1, maxZ + 1));
    }

    /** One pre-transformed spot to spawn (position/yaw computed at enqueue; NBT applied on the tick). */
    private static final class SpotItem {
        final Vec3 world;
        final float yaw;
        final float pitch;
        final float roll;
        final CompoundTag nbt;

        SpotItem(final Vec3 world, final float yaw, final float pitch, final float roll, final CompoundTag nbt) {
            this.world = world;
            this.yaw = yaw;
            this.pitch = pitch;
            this.roll = roll;
            this.nbt = nbt;
        }
    }

    /** Tick-spread loot spawning — mirrors the anchor's materializeCopy spawn path exactly. */
    private static final class LootPlaceJob extends HookJob {
        private final List<SpotItem> items;

        LootPlaceJob(final ServerLevel level, final List<AABB> hulls, final List<SpotItem> items) {
            super(level, hulls);
            this.items = items;
        }

        @Override
        protected int size() {
            return this.items.size();
        }

        @Override
        protected BlockPos itemPos(final int i) {
            return BlockPos.containing(this.items.get(i).world);
        }

        @Override
        protected void processItem(final int i) {
            final SpotItem item = this.items.get(i);
            try {
                final LootSpotEntity created = ModEntities.LOOT_SPOT.get().create(this.level);
                if (created == null) {
                    return;
                }
                final CompoundTag copy = item.nbt.copy();
                copy.remove("UUID");
                copy.remove("Pos");
                copy.remove("SpotId"); // fresh unique id
                stripShipPoseTags(copy);
                created.load(copy);
                created.setPos(item.world.x, item.world.y, item.world.z);
                created.setRotation(item.yaw, item.pitch, item.roll);
                this.level.addFreshEntity(created);
                if (!created.isSpotActive() && !created.isManualRespawn()) {
                    created.rollAndActivate(this.level);
                }
            } catch (final Exception e) {
                PhysMod.LOGGER.warn("[Mapgen] Loot transfer spawn failed at {}: {}",
                        BlockPos.containing(item.world).toShortString(), e.toString());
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
        final TransferBounds.AnchorBindings surviving = TransferBounds.survivingAnchorBindings(
                level, clearedHulls, com.physmod.structure.StructureAnchorBlockEntity.MAX_BIND_RADIUS);
        final List<AABB> landmarkHulls = MapgenSavedData.get(level).allLandmarkHulls();
        final List<LootSpotEntity> targets = new ArrayList<>();
        for (final LootSpotEntity spot : level.getEntitiesOfClass(LootSpotEntity.class, TransferBounds.hullOf(clearedHulls))) {
            if (!TransferBounds.inBounds(clearedHulls, spot.getX(), spot.getY(), spot.getZ())
                    || surviving.loot.contains(spot.getUUID())
                    || TemplatePlacer.insideLandmarkHull(spot.blockPosition(), landmarkHulls)) {
                continue;
            }
            targets.add(spot);
        }
        if (!targets.isEmpty()) {
            TemplatePlacer.enqueueTransferJob(new LootClearJob(level, clearedHulls, targets));
        }
    }

    /** Tick-spread discard of cleared-hull loot spots (landmark/anchor protection applied at enqueue). */
    private static final class LootClearJob extends HookJob {
        private final List<LootSpotEntity> targets;

        LootClearJob(final ServerLevel level, final List<AABB> hulls, final List<LootSpotEntity> targets) {
            super(level, hulls);
            this.targets = targets;
        }

        @Override
        protected int size() {
            return this.targets.size();
        }

        @Override
        protected BlockPos itemPos(final int i) {
            return this.targets.get(i).blockPosition();
        }

        @Override
        protected void processItem(final int i) {
            final LootSpotEntity spot = this.targets.get(i);
            if (spot.isAlive()) {
                spot.discard();
            }
        }
    }

    /** Removes the VS2 last-world-pose tags (a transferred spot is a fresh world entity). */
    static void stripShipPoseTags(final CompoundTag tag) {
        tag.remove("LastShipWorldX");
        tag.remove("LastShipWorldY");
        tag.remove("LastShipWorldZ");
        tag.remove("LastShipWorldYaw");
        tag.remove("LastShipId");
    }
}
