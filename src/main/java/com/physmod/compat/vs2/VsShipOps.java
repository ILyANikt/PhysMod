package com.physmod.compat.vs2;

import com.physmod.PhysMod;
import com.physmod.config.PhysModServerConfig;
import com.physmod.lights.data.LightSavedData;
import com.physmod.lights.model.LightAnchorType;
import com.physmod.lights.model.LightData;
import com.physmod.lights.network.LightNetwork;
import com.physmod.lights.network.S2CLightRemovePacket;
import com.physmod.lights.network.S2CLightUpsertPacket;
import com.physmod.loot.entity.LootSpotEntity;
import com.physmod.lights.model.LightKeyframe;
import com.physmod.mapgen.data.MapgenSavedData;
import com.physmod.mapgen.place.TemplatePlacer;
import com.physmod.mapgen.transfer.hooks.LightHook;
import com.physmod.mapgen.transfer.hooks.TransferBounds;
import com.physmod.mapgen.transfer.TransferJob;
import com.physmod.physics.VsBridge;
import com.physmod.physics.compat.VsCompatProvider;
import com.physmod.registry.ModEntities;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtUtils;
import net.minecraft.nbt.Tag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Mirror;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;
import org.joml.primitives.AABBdc;
import org.joml.primitives.AABBic;
import org.valkyrienskies.core.api.ships.LoadedServerShip;
import org.valkyrienskies.core.api.ships.ServerShip;
import org.valkyrienskies.core.api.ships.Ship;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

/**
 * VS2 ship copy/paste pipeline for the subsystem-transfer SPI (13.5 PART L3). <b>VS2-importing</b> —
 * class-loaded ONLY when {@link VsTransferReflect#available()} is true (the {@link VsTransferHook} shell
 * guards every call), so it never loads without VS2. Uses ONLY stable cross-version VS2 API
 * ({@code Ship}/{@code ServerShip}/{@code LoadedServerShip} getters, {@code AABBic}/{@code AABBdc}) and
 * delegates every version-divergent operation to the existing {@code VsCompat} SPI via
 * {@link VsCompatProvider} / {@link VsBridge} (assemble, lookup, shipExists) — no direct 2.4-only imports.
 * Transfer-specific ops the SPI lacks (deleteShip, ICopyableBlock remap) go through {@link VsTransferReflect}.
 *
 * <p><b>Mandated restore algorithm:</b> snapshot → static re-place → re-assemble. Capture reads the ship's
 * blocks at SHIPYARD coordinates (double-precision offsets); place re-places them as static world blocks at
 * the transformed location (tick-spread), then re-assembles into a NEW ship via the SPI, remaps
 * {@code oldShipId → newShipId} for {@code ICopyableBlock} BEs and re-binds VS_SHIP lights + loot to the new
 * ship. Live physics/velocity is NEVER round-tripped (no public API; bind-time logic + coordinates only).
 *
 * <p>All work runs on the server thread; heavy block placement is tick-spread via {@link TransferJob}s on
 * the shared placer queue ({@code [mapgen] blocksPerTick} budget, pause-on-unloaded, unique force-load
 * tickets). Landmark protection + place-mask apply. Mirror-unsafe placements are skipped (L3-3).
 */
public final class VsShipOps {

    /** Deterministic cap on ships transferred per capture/place (ships are atomic, potentially large). */
    public static final int MAX_SHIPS = 8;
    /** Snapshot list key inside the "vs2" hook sub-tag. */
    public static final String KEY_SHIPS = "Ships";

    // C-2 (v0.1.55): the session ship registry lives in the VS2-FREE VsShipRegistry holder so common
    // lifecycle events (MapgenEvents) can reset it on ServerAboutToStart/ServerStopped without
    // class-loading any VS2 type — no cross-world ship-id aliasing (a stale id could otherwise match
    // and delete a PLAYER's ship in the next world).

    /** One-time mirror-skip warning latch (fail-once style; never spams). */
    private static boolean mirrorWarned;

    /** One-time "delete unavailable (VS 2.3)" warning latch (v0.1.55 LOW; never spams). */
    private static boolean deleteWarned;

    private static final TicketType<Long> VS_TICKET = TicketType.create("frontmine_vs_transfer", Long::compare, 0);
    private static final AtomicLong NEXT_KEY = new AtomicLong();
    private static final int MAX_FORCE_CHUNKS = 1024;

    private VsShipOps() {
    }

    // ==================================================================
    // CAPTURE
    // ==================================================================

    /**
     * Captures every loaded ship whose world AABB intersects the capture bounds hull. Each ship is
     * snapshotted atomically (all its shipyard blocks + bound lights/loot + scale/identity). Ships are
     * processed in ascending id order for determinism; block entries are sorted by position.
     */
    public static void capture(final ServerLevel level, final List<AABB> bounds, final CompoundTag out) {
        if (level == null || bounds == null || bounds.isEmpty()) {
            return;
        }
        final BlockPos origin = TransferBounds.captureOrigin(bounds);
        final AABB hull = TransferBounds.hullOf(bounds);
        final List<Ship> ships = new ArrayList<>();
        for (final Ship ship : VsCompatProvider.get().getLoadedShips(level)) {
            if (intersects(ship.getWorldAABB(), hull)) {
                ships.add(ship);
            }
        }
        ships.sort(Comparator.comparingLong(Ship::getId));

        final ListTag entries = new ListTag();
        final int maxBlocks = Math.max(1, PhysModServerConfig.getMaxAssembleBlocks());
        for (final Ship ship : ships) {
            if (entries.size() >= MAX_SHIPS) {
                break;
            }
            final VsShipSnapshot snap = captureShip(level, ship, origin, maxBlocks);
            if (snap != null && !snap.blocks.isEmpty()) {
                entries.add(snap.toTag());
            }
        }
        if (!entries.isEmpty()) {
            out.put(KEY_SHIPS, entries);
        }
    }

    @Nullable
    private static VsShipSnapshot captureShip(final ServerLevel level, final Ship ship,
                                              final BlockPos origin, final int maxBlocks) {
        final AABBic yard = ship.getShipAABB();
        final AABBdc world = ship.getWorldAABB();
        if (yard == null || world == null || !yard.isValid()) {
            return null;
        }
        final VsShipSnapshot snap = new VsShipSnapshot();
        snap.oldShipId = ship.getId();
        snap.slug = ship.getSlug() == null ? "" : ship.getSlug();
        snap.scale = scaleOf(ship);
        snap.worldMinRelX = world.minX() - origin.getX();
        snap.worldMinRelY = world.minY() - origin.getY();
        snap.worldMinRelZ = world.minZ() - origin.getZ();
        snap.yardMinX = yard.minX();
        snap.yardMinY = yard.minY();
        snap.yardMinZ = yard.minZ();

        // Blocks at shipyard coords, offset from yardMin. Iterate the ship's active (force-loaded) chunks.
        final List<VsShipSnapshot.BlockEntry> blocks = new ArrayList<>();
        final Set<Long> seenChunks = new HashSet<>();
        ship.getActiveChunksSet().forEach((cx, cz) -> {
            final long key = ChunkPos.asLong(cx, cz);
            if (!seenChunks.add(key)) {
                return;
            }
            final LevelChunk chunk = level.getChunkSource().getChunkNow(cx, cz);
            if (chunk == null) {
                return;
            }
            final int x0 = Math.max(yard.minX(), cx << 4), x1 = Math.min(yard.maxX(), (cx << 4) + 15);
            final int z0 = Math.max(yard.minZ(), cz << 4), z1 = Math.min(yard.maxZ(), (cz << 4) + 15);
            for (int x = x0; x <= x1; x++) {
                for (int z = z0; z <= z1; z++) {
                    for (int y = yard.minY(); y <= yard.maxY(); y++) {
                        if (blocks.size() >= maxBlocks) {
                            return;
                        }
                        final BlockPos pos = new BlockPos(x, y, z);
                        final BlockState state = chunk.getBlockState(pos);
                        if (state.isAir()) {
                            continue;
                        }
                        if (!manages(level, pos, ship.getId())) {
                            continue;
                        }
                        final CompoundTag stateTag = NbtUtils.writeBlockState(state);
                        CompoundTag beTag = null;
                        if (state.hasBlockEntity()) {
                            final BlockEntity be = chunk.getBlockEntity(pos);
                            if (be != null) {
                                beTag = be.saveWithoutMetadata();
                            }
                        }
                        blocks.add(new VsShipSnapshot.BlockEntry(
                                x - yard.minX(), y - yard.minY(), z - yard.minZ(), stateTag, beTag));
                    }
                }
            }
        });
        blocks.sort(Comparator.comparingInt((VsShipSnapshot.BlockEntry b) -> b.x)
                .thenComparingInt(b -> b.y).thenComparingInt(b -> b.z));
        snap.blocks.addAll(blocks);

        // Ship-bound VS_SHIP lights (offset from yardMin) + loot spots living in the shipyard.
        captureLights(level, ship, snap);
        captureLoot(level, ship, yard, snap);
        return snap;
    }

    private static void captureLights(final ServerLevel level, final Ship ship, final VsShipSnapshot snap) {
        final String dim = level.dimension().location().toString();
        final List<LightData> bound = new ArrayList<>();
        for (final LightData light : LightSavedData.get(level).all()) {
            if (light.anchorType() == LightAnchorType.VS_SHIP && light.shipId() == ship.getId()
                    && dim.equals(light.dimension())) {
                bound.add(light);
            }
        }
        bound.sort(Comparator.comparing(LightData::id));
        for (final LightData light : bound) {
            if (snap.lights.size() >= TransferBounds.MAX_TRANSFER_ENTRIES) {
                break;
            }
            snap.lights.add(new VsShipSnapshot.LightEntry(
                    light.x() - snap.yardMinX, light.y() - snap.yardMinY, light.z() - snap.yardMinZ,
                    light.toTag()));
        }
    }

    private static void captureLoot(final ServerLevel level, final Ship ship, final AABBic yard, final VsShipSnapshot snap) {
        final AABB yardBox = new AABB(yard.minX(), yard.minY(), yard.minZ(),
                yard.maxX() + 1.0d, yard.maxY() + 1.0d, yard.maxZ() + 1.0d);
        final List<LootSpotEntity> spots = new ArrayList<>(
                level.getEntitiesOfClass(LootSpotEntity.class, yardBox));
        spots.sort(Comparator.comparing(LootSpotEntity::getSpotId, Comparator.nullsLast(Comparator.naturalOrder())));
        for (final LootSpotEntity spot : spots) {
            if (snap.loot.size() >= TransferBounds.MAX_TRANSFER_ENTRIES) {
                break;
            }
            if (!spot.isAlive() || !onShip(level, spot, ship.getId())) {
                continue;
            }
            final CompoundTag nbt = new CompoundTag();
            spot.save(nbt);
            final Vec3 p = spot.position();
            final org.joml.Vector3f rot = spot.getRotation();
            snap.loot.add(new VsShipSnapshot.LootEntry(
                    p.x - snap.yardMinX, p.y - snap.yardMinY, p.z - snap.yardMinZ,
                    rot.x(), rot.y(), rot.z(), nbt));
        }
    }

    // ==================================================================
    // PLACE
    // ==================================================================

    /**
     * Re-materializes each captured ship at the transformed location: static re-place (tick-spread) then
     * re-assemble via the SPI. Mirror-unsafe placements are skipped with a one-time warning. Ships whose
     * transformed footprint touches a landmark hull are skipped (landmark protection + place-mask).
     */
    public static void place(final ServerLevel level, final BlockPos origin, final Rotation rotation,
                             final Mirror mirror, final CompoundTag snapshot, final String mapId) {
        if (level == null || origin == null || snapshot == null || !snapshot.contains(KEY_SHIPS, Tag.TAG_LIST)) {
            return;
        }
        if (VsShipMath.isMirrorUnsafe(mirror)) {
            if (!mirrorWarned) {
                mirrorWarned = true;
                PhysMod.LOGGER.warn("[VS2 transfer] {}",
                        net.minecraft.network.chat.Component.translatable(
                                "command.frontmine.mapgen.vs2.skipped_mirror", String.valueOf(mirror)).getString());
            }
            return;
        }
        final ListTag entries = snapshot.getList(KEY_SHIPS, Tag.TAG_COMPOUND);
        final List<AABB> landmarkHulls = MapgenSavedData.get(level).allLandmarkHulls();
        final int count = Math.min(entries.size(), MAX_SHIPS);
        for (int i = 0; i < count; i++) {
            final VsShipSnapshot snap = VsShipSnapshot.fromTag(entries.getCompound(i));
            if (snap.blocks.isEmpty()) {
                continue;
            }
            final double[] anchor = VsShipMath.transformOffset(
                    snap.worldMinRelX, snap.worldMinRelY, snap.worldMinRelZ, rotation, mirror);
            final BlockPos worldAnchor = BlockPos.containing(
                    origin.getX() + anchor[0], origin.getY() + anchor[1], origin.getZ() + anchor[2]);

            // Pre-compute transformed world block positions; skip the whole ship if any touches a landmark.
            final List<BlockPos> worldPositions = new ArrayList<>(snap.blocks.size());
            boolean landmarkBlocked = false;
            for (final VsShipSnapshot.BlockEntry b : snap.blocks) {
                final double[] t = VsShipMath.transformOffset(b.x, b.y, b.z, rotation, mirror);
                final BlockPos wp = worldAnchor.offset((int) Math.round(t[0]), (int) Math.round(t[1]), (int) Math.round(t[2]));
                if (TemplatePlacer.insideLandmarkHull(wp, landmarkHulls)) {
                    landmarkBlocked = true;
                    break;
                }
                worldPositions.add(wp);
            }
            if (landmarkBlocked || worldPositions.isEmpty()) {
                continue;
            }
            TemplatePlacer.enqueueTransferJob(new VsPlaceJob(level, worldPositions, snap, rotation, mirror, mapId));
        }
    }

    /**
     * Tick-spread static re-place of the captured ship blocks, then (on finish) re-assemble into a NEW
     * ship via the SPI, remap ICopyableBlock BEs and re-bind lights/loot. The block placement respects the
     * global budget and pauses on unloaded chunks; assembly + rebind run once in {@link #finish()}.
     */
    private static final class VsPlaceJob extends VsJob {
        private final List<BlockPos> worldPositions;
        private final VsShipSnapshot snap;
        private final Rotation rotation;
        private final Mirror mirror;
        private final String mapId;
        private final Set<BlockPos> placed = new LinkedHashSet<>();

        VsPlaceJob(final ServerLevel level, final List<BlockPos> worldPositions, final VsShipSnapshot snap,
                   final Rotation rotation, final Mirror mirror, final String mapId) {
            super(level, hullOfPositions(worldPositions));
            this.worldPositions = worldPositions;
            this.snap = snap;
            this.rotation = rotation;
            this.mirror = mirror;
            this.mapId = mapId;
        }

        @Override
        protected int size() {
            return this.worldPositions.size();
        }

        @Override
        protected BlockPos itemPos(final int i) {
            return this.worldPositions.get(i);
        }

        @Override
        protected void processItem(final int i) {
            final BlockPos wp = this.worldPositions.get(i);
            final VsShipSnapshot.BlockEntry b = this.snap.blocks.get(i);
            try {
                final BlockState state = NbtUtils.readBlockState(
                        this.level.registryAccess().lookupOrThrow(net.minecraft.core.registries.Registries.BLOCK), b.state);
                TemplatePlacer.clearContainerNoDrops(this.level, wp);
                this.level.setBlock(wp, state, net.minecraft.world.level.block.Block.UPDATE_CLIENTS);
                if (b.be != null && state.hasBlockEntity()) {
                    final BlockEntity be = this.level.getBlockEntity(wp);
                    if (be != null) {
                        be.load(b.be);
                    }
                }
                this.placed.add(wp);
            } catch (final Exception e) {
                PhysMod.LOGGER.warn("[VS2 transfer] static re-place failed at {}: {}", wp.toShortString(), e.toString());
            }
        }

        @Override
        protected void onFinish() {
            if (this.placed.isEmpty()) {
                return;
            }
            // Re-assemble the static blocks into a NEW ship via the SPI (version-aware; scale preserved).
            final java.util.Optional<ServerShip> assembled =
                    VsBridge.assemblePhysicalObject(this.level, this.placed, this.snap.scale);
            if (assembled.isEmpty()) {
                PhysMod.LOGGER.warn("[VS2 transfer] re-assemble produced no ship for '{}' ({} blocks); left static.",
                        this.snap.slug, this.placed.size());
                // v0.1.55 LOW: track the left-static blocks so a later clear/regen removes them
                // (they are not template positions — without tracking they would orphan forever).
                VsShipRegistry.registerStatic(key(this.level, this.mapId), this.placed);
                return;
            }
            final ServerShip newShip = assembled.get();
            final long newId = newShip.getId();
            final Map<Long, Long> remap = VsShipMath.remap(this.snap.oldShipId, newId);
            remapShipCopyables(this.level, newShip, remap);
            rebindLights(this.level, this.snap, newShip, this.rotation, this.mirror);
            rebindLoot(this.level, this.snap, newShip, this.rotation, this.mirror);
            registerPlaced(this.level, this.mapId, newId);
            PhysMod.LOGGER.debug("[VS2 transfer] {}",
                    net.minecraft.network.chat.Component.translatable("command.frontmine.mapgen.vs2.restored",
                            this.snap.slug, String.valueOf(newId), String.valueOf(this.placed.size()),
                            String.valueOf(this.snap.scale)).getString());
        }
    }

    // ==================================================================
    // CLEAR
    // ==================================================================

    /**
     * Removes FrontMine-placed ships whose world footprint was wholly cleared (landmark-protected ships
     * are spared), deleting the ship + reconciling its bound lights/loot. Only ships tracked in the
     * session registry are touched, so a player's own ship in the region is never deleted.
     *
     * <p>v0.1.55 M-5: an UNLOADED ship is not a deleted ship — its id is retained unless the
     * exists-by-id probe confirms deletion. v0.1.55 LOW: "wholly cleared" tests ALL EIGHT corners of
     * the ship's world hull (two diagonal corners miss multi-box clear unions), and blocks left static
     * by a failed re-assemble are removed here too (tracked in {@link VsShipRegistry}).
     */
    public static void clear(final ServerLevel level, final List<AABB> clearedHulls, final String mapId) {
        if (level == null || clearedHulls == null || clearedHulls.isEmpty()) {
            return;
        }
        final String key = key(level, mapId);
        final Set<Long> ids = VsShipRegistry.ships(key);
        final Set<BlockPos> statics = VsShipRegistry.staticBlocks(key);
        final boolean noShips = ids == null || ids.isEmpty();
        final boolean noStatics = statics == null || statics.isEmpty();
        if (noShips && noStatics) {
            return;
        }
        final List<AABB> landmarkHulls = MapgenSavedData.get(level).allLandmarkHulls();
        final List<Long> targets = new ArrayList<>();
        if (!noShips) {
            for (final Long id : new ArrayList<>(ids)) {
                final LoadedServerShip ship = VsCompatProvider.get().lookupLoadedShipById(level, id);
                if (ship == null) {
                    // M-5: drop ONLY on confirmed deletion (loaded OR unloaded probe); retain
                    // unloaded-but-existing ids so a ship that loads again is still tracked.
                    if (VsShipRegistry.dropOnAbsent(false, VsCompatProvider.get().shipExistsById(level, id))) {
                        ids.remove(id); // confirmed gone — drop the stale record
                    }
                    continue;
                }
                final AABBdc w = ship.getWorldAABB();
                if (w == null || !w.isValid()) {
                    continue;
                }
                if (!whollyCleared(w, clearedHulls)
                        || TemplatePlacer.insideLandmarkHull(BlockPos.containing(w.minX(), w.minY(), w.minZ()), landmarkHulls)) {
                    continue;
                }
                targets.add(id);
            }
        }
        // Left-static blocks (failed re-assemble) inside the cleared footprint, landmark-masked.
        final List<BlockPos> staticTargets = new ArrayList<>();
        if (!noStatics) {
            for (final BlockPos p : new ArrayList<>(statics)) {
                if (TransferBounds.inBounds(clearedHulls, p) && !TemplatePlacer.insideLandmarkHull(p, landmarkHulls)) {
                    staticTargets.add(p);
                }
            }
        }
        if (!targets.isEmpty() || !staticTargets.isEmpty()) {
            TemplatePlacer.enqueueTransferJob(new VsClearJob(level, clearedHulls, targets, staticTargets, mapId));
        }
    }

    /**
     * v0.1.55 LOW: full-hull containment — ALL EIGHT corners of the ship's world AABB (discretized to
     * block centers, max-exclusive boundary respected) must lie inside the cleared hulls. Two diagonal
     * corners alone pass for ships that straddle a gap between separate cleared boxes.
     */
    private static boolean whollyCleared(final AABBdc w, final List<AABB> hulls) {
        final BlockPos min = BlockPos.containing(w.minX(), w.minY(), w.minZ());
        final BlockPos max = BlockPos.containing(w.maxX() - 1.0e-7, w.maxY() - 1.0e-7, w.maxZ() - 1.0e-7);
        for (int i = 0; i < 8; i++) {
            final BlockPos corner = new BlockPos(
                    (i & 1) == 0 ? min.getX() : max.getX(),
                    (i & 2) == 0 ? min.getY() : max.getY(),
                    (i & 4) == 0 ? min.getZ() : max.getZ());
            if (!TransferBounds.inBounds(hulls, corner)) {
                return false;
            }
        }
        return true;
    }

    /**
     * Tick-spread ship deletion + bound-content reconcile (one ship per budget unit), then removal of
     * tracked left-static blocks. v0.1.55 LOW: content removal (lights/loot) is GATED on the delete
     * capability — on VS 2.3 (no {@code ShipAssembler.deleteShip}) the ship would survive, so stripping
     * its bound content would destroy lights/loot without removing anything.
     */
    private static final class VsClearJob extends VsJob {
        private final List<Long> targets;
        private final List<BlockPos> staticTargets;
        private final String mapId;
        /** Fixed pause-anchor inside the ticketed cleared footprint (always loaded; never pauses on a null ship). */
        private final BlockPos anchor;

        VsClearJob(final ServerLevel level, final List<AABB> hulls, final List<Long> targets,
                   final List<BlockPos> staticTargets, final String mapId) {
            super(level, hulls);
            this.targets = targets;
            this.staticTargets = staticTargets;
            this.mapId = mapId;
            final AABB first = hulls.get(0);
            this.anchor = BlockPos.containing(first.minX, first.minY, first.minZ);
        }

        @Override
        protected int size() {
            return this.targets.size() + this.staticTargets.size();
        }

        @Override
        protected BlockPos itemPos(final int i) {
            if (i < this.targets.size()) {
                // The whole cleared footprint is force-load ticketed, so this anchor is loaded; ship
                // lookup (null for an unloaded/gone ship) happens in processItem, never gates the pause.
                return this.anchor;
            }
            return this.staticTargets.get(i - this.targets.size());
        }

        @Override
        protected void processItem(final int i) {
            if (i >= this.targets.size()) {
                final BlockPos p = this.staticTargets.get(i - this.targets.size());
                if (!this.level.getBlockState(p).isAir()) {
                    // Drop-free: a re-placed ship's left-static blocks may include containers (chests etc.).
                    TemplatePlacer.clearBlockNoDrops(this.level, p);
                }
                final Set<BlockPos> statics = VsShipRegistry.staticBlocks(key(this.level, this.mapId));
                if (statics != null) {
                    statics.remove(p);
                }
                return;
            }
            final long id = this.targets.get(i);
            final LoadedServerShip ship = VsCompatProvider.get().lookupLoadedShipById(this.level, id);
            final Set<Long> ids = VsShipRegistry.ships(key(this.level, this.mapId));
            if (ship == null) {
                // M-5: retain unloaded-but-existing ids; drop only on confirmed deletion.
                if (ids != null && VsShipRegistry.dropOnAbsent(false,
                        VsCompatProvider.get().shipExistsById(this.level, id))) {
                    ids.remove(id);
                }
                return;
            }
            // LOW: gate content removal on the delete capability (VS 2.3 has no deleteShip — the ship
            // would survive while its lights/loot were destroyed). Keep the id for a later retry.
            if (!VsTransferReflect.deleteAvailable()) {
                if (!deleteWarned) {
                    deleteWarned = true;
                    PhysMod.LOGGER.warn("[VS2 transfer] ship deletion unavailable (VS 2.3 / broken install) — "
                            + "cleared ships keep their bound content; ids retained.");
                }
                return;
            }
            // Remove bound content BEFORE deleting the ship (so we can still enumerate its shipyard).
            removeShipLights(this.level, id);
            discardShipLoot(this.level, ship);
            if (VsTransferReflect.deleteShip(this.level, ship)) {
                if (ids != null) {
                    ids.remove(id);
                }
                PhysMod.LOGGER.debug("[VS2 transfer] deleted cleared ship {}.", id);
            }
        }
    }

    // ==================================================================
    // Rebind / reconcile helpers (reuse lights/loot public APIs)
    // ==================================================================

    /** Post-assembly: remap ship-id references in ICopyableBlock BEs now living in the new shipyard. */
    private static void remapShipCopyables(final ServerLevel level, final ServerShip ship, final Map<Long, Long> remap) {
        if (remap.isEmpty()) {
            return;
        }
        final AABBic yard = ship.getShipAABB();
        if (yard == null || !yard.isValid()) {
            return;
        }
        ship.getActiveChunksSet().forEach((cx, cz) -> {
            final LevelChunk chunk = level.getChunkSource().getChunkNow(cx, cz);
            if (chunk == null) {
                return;
            }
            for (final BlockEntity be : chunk.getBlockEntities().values()) {
                final BlockPos pos = be.getBlockPos();
                if (!yard.containsPoint(pos.getX(), pos.getY(), pos.getZ())) {
                    continue;
                }
                if (VsTransferReflect.isCopyable(be)) {
                    VsTransferReflect.remapCopyable(level, pos, be.getBlockState(), be, remap, be.saveWithoutMetadata());
                }
            }
        });
    }

    /** Re-binds captured VS_SHIP lights to the new ship id at transformed shipyard-local coordinates. */
    private static void rebindLights(final ServerLevel level, final VsShipSnapshot snap, final ServerShip newShip,
                                     final Rotation rotation, final Mirror mirror) {
        if (snap.lights.isEmpty()) {
            return;
        }
        final AABBic yard = newShip.getShipAABB();
        if (yard == null || !yard.isValid()) {
            return;
        }
        final LightSavedData data = LightSavedData.get(level);
        final String dim = level.dimension().location().toString();
        for (final VsShipSnapshot.LightEntry entry : snap.lights) {
            try {
                final LightData template = LightData.fromTag(entry.light);
                final String newId = allocateUniqueLightId(data, template.id());
                if (newId == null) {
                    continue;
                }
                final double[] t = VsShipMath.transformOffset(entry.x, entry.y, entry.z, rotation, mirror);
                // M-4 (v0.1.55): keyframes are ABSOLUTE old-shipyard coordinates — rotate them around
                // the light's capture center into the new yard (LightHook.rotateKeyframes semantics:
                // position transform + CW yaw add, cap 32, sanitized). Passing them through unchanged
                // left every animated light pointing at the OLD shipyard with unrotated yaw.
                final Vec3 oldCenter = new Vec3(
                        snap.yardMinX + entry.x, snap.yardMinY + entry.y, snap.yardMinZ + entry.z);
                final Vec3 newCenter = new Vec3(yard.minX() + t[0], yard.minY() + t[1], yard.minZ() + t[2]);
                final List<LightKeyframe> keyframes = LightHook.rotateKeyframes(
                        template.keyframes(), oldCenter, newCenter, rotation, mirror);
                final LightData rebound = template.toBuilder()
                        .id(newId)
                        .dimension(dim)
                        .anchorType(LightAnchorType.VS_SHIP)
                        .shipId(newShip.getId())
                        .pos(yard.minX() + t[0], yard.minY() + t[1], yard.minZ() + t[2])
                        .rotation(VsShipMath.transformYaw(template.yaw(), rotation, mirror),
                                template.pitch(), template.roll())
                        .keyframes(keyframes)
                        .build();
                if (data.upsert(rebound)) {
                    LightNetwork.sendToDimension(level, new S2CLightUpsertPacket(rebound));
                }
            } catch (final Exception e) {
                PhysMod.LOGGER.warn("[VS2 transfer] light rebind failed: {}", e.toString());
            }
        }
    }

    /** Re-spawns captured loot spots into the new ship's shipyard at transformed local coordinates. */
    private static void rebindLoot(final ServerLevel level, final VsShipSnapshot snap, final ServerShip newShip,
                                   final Rotation rotation, final Mirror mirror) {
        if (snap.loot.isEmpty()) {
            return;
        }
        final AABBic yard = newShip.getShipAABB();
        if (yard == null || !yard.isValid()) {
            return;
        }
        for (final VsShipSnapshot.LootEntry entry : snap.loot) {
            try {
                final LootSpotEntity created = ModEntities.LOOT_SPOT.get().create(level);
                if (created == null) {
                    continue;
                }
                final CompoundTag copy = entry.nbt.copy();
                copy.remove("UUID");
                copy.remove("Pos");
                copy.remove("SpotId");
                stripShipPoseTags(copy);
                created.load(copy);
                final double[] t = VsShipMath.transformOffset(entry.x, entry.y, entry.z, rotation, mirror);
                created.setPos(yard.minX() + t[0], yard.minY() + t[1], yard.minZ() + t[2]);
                created.setRotation(VsShipMath.transformLootYaw(entry.yaw, rotation, mirror), entry.pitch, entry.roll);
                level.addFreshEntity(created);
                if (!created.isSpotActive() && !created.isManualRespawn()) {
                    created.rollAndActivate(level);
                }
            } catch (final Exception e) {
                PhysMod.LOGGER.warn("[VS2 transfer] loot rebind failed: {}", e.toString());
            }
        }
    }

    /** Removes VS_SHIP lights bound to a deleted ship (clear lane). */
    private static void removeShipLights(final ServerLevel level, final long shipId) {
        final LightSavedData data = LightSavedData.get(level);
        final List<String> ids = new ArrayList<>();
        for (final LightData light : data.all()) {
            if (light.anchorType() == LightAnchorType.VS_SHIP && light.shipId() == shipId) {
                ids.add(light.id());
            }
        }
        for (final String id : ids) {
            final LightData removed = data.remove(id);
            if (removed != null) {
                LightNetwork.sendToDimension(level, new S2CLightRemovePacket(removed.id()));
            }
        }
    }

    /** Discards loot spots living in a deleted ship's shipyard (clear lane). */
    private static void discardShipLoot(final ServerLevel level, final Ship ship) {
        final AABBic yard = ship.getShipAABB();
        if (yard == null || !yard.isValid()) {
            return;
        }
        final AABB yardBox = new AABB(yard.minX(), yard.minY(), yard.minZ(),
                yard.maxX() + 1.0d, yard.maxY() + 1.0d, yard.maxZ() + 1.0d);
        for (final LootSpotEntity spot : level.getEntitiesOfClass(LootSpotEntity.class, yardBox)) {
            if (spot.isAlive() && onShip(level, spot, ship.getId())) {
                spot.discard();
            }
        }
    }

    // ==================================================================
    // Shared helpers
    // ==================================================================

    /** Anchor {@code allocateUniqueLightId} semantics: base id, then {@code _1.._9999} suffixes. */
    @Nullable
    private static String allocateUniqueLightId(final LightSavedData data, final String baseId) {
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

    /** Removes the VS2 last-world-pose tags (a re-bound spot is a fresh shipyard entity). */
    private static void stripShipPoseTags(final CompoundTag tag) {
        tag.remove("LastShipWorldX");
        tag.remove("LastShipWorldY");
        tag.remove("LastShipWorldZ");
        tag.remove("LastShipWorldYaw");
        tag.remove("LastShipId");
    }

    private static boolean manages(final ServerLevel level, final BlockPos pos, final long shipId) {
        final LoadedServerShip manager = VsCompatProvider.get().lookupLoadedShip(level, pos);
        return manager != null && manager.getId() == shipId;
    }

    private static boolean onShip(final ServerLevel level, final LootSpotEntity spot, final long shipId) {
        return VsBridge.getShipAt(level, spot.blockPosition())
                .map(s -> s.getId() == shipId).orElse(false);
    }

    /** Ship scale from its transform (double); defaults to 1.0 when unavailable/non-finite. */
    private static double scaleOf(final Ship ship) {
        try {
            final org.joml.Vector3dc s = ship.getTransform().getShipToWorldScaling();
            if (s != null && Double.isFinite(s.x()) && s.x() > 0.0d) {
                return s.x();
            }
        } catch (final RuntimeException | LinkageError ignored) {
            // fall through to default
        }
        return 1.0d;
    }

    private static boolean intersects(final AABBdc a, final AABB b) {
        return a != null && a.isValid()
                && a.minX() < b.maxX && a.maxX() > b.minX
                && a.minY() < b.maxY && a.maxY() > b.minY
                && a.minZ() < b.maxZ && a.maxZ() > b.minZ;
    }

    private static List<AABB> hullOfPositions(final List<BlockPos> positions) {
        double minX = Double.POSITIVE_INFINITY, minY = Double.POSITIVE_INFINITY, minZ = Double.POSITIVE_INFINITY;
        double maxX = Double.NEGATIVE_INFINITY, maxY = Double.NEGATIVE_INFINITY, maxZ = Double.NEGATIVE_INFINITY;
        for (final BlockPos p : positions) {
            minX = Math.min(minX, p.getX());
            minY = Math.min(minY, p.getY());
            minZ = Math.min(minZ, p.getZ());
            maxX = Math.max(maxX, p.getX() + 1.0d);
            maxY = Math.max(maxY, p.getY() + 1.0d);
            maxZ = Math.max(maxZ, p.getZ() + 1.0d);
        }
        if (!Double.isFinite(minX)) {
            return List.of(new AABB(BlockPos.ZERO));
        }
        return List.of(new AABB(minX - 1, minY - 1, minZ - 1, maxX + 1, maxY + 1, maxZ + 1));
    }

    private static String key(final ServerLevel level, final String mapId) {
        return level.dimension().location() + "|" + mapId;
    }

    private static void registerPlaced(final ServerLevel level, final String mapId, final long shipId) {
        VsShipRegistry.registerShip(key(level, mapId), shipId);
    }

    /** Drops the session ship registry + warning latches (headless tests / world reset). The registry
     *  itself lives in the VS2-free {@link VsShipRegistry} holder (C-2) so common lifecycle events can
     *  reset it without VS2; this delegate additionally clears the VS2-lane warning latches. */
    public static void reset() {
        VsShipRegistry.reset();
        mirrorWarned = false;
        deleteWarned = false;
    }

    // ==================================================================
    // Budgeted job base (mirrors the L1 HookJob contract; unique per-job force-load tickets)
    // ==================================================================

    /**
     * Base for VS2 transfer jobs: tick-spread item processing with the same force-load / pause-on-unloaded
     * contract as the placer's jobs. Each job uses a UNIQUE per-job ticket key ({@link Long#compare} total
     * order) so one job's release never drops another's ticket. Beyond {@value #MAX_FORCE_CHUNKS} chunks it
     * relies on pause-on-unloaded instead of holding thousands of FULL chunks.
     */
    private abstract static class VsJob implements TransferJob {
        protected final ServerLevel level;
        private final List<AABB> hulls;
        private final Set<ChunkPos> ticketed = new HashSet<>();
        private final long ticketKey = NEXT_KEY.getAndIncrement();
        private int index;
        private boolean done;

        VsJob(final ServerLevel level, final List<AABB> hulls) {
            this.level = level;
            this.hulls = hulls;
        }

        protected abstract int size();

        protected abstract BlockPos itemPos(int i);

        protected abstract void processItem(int i);

        protected void onFinish() {
        }

        @Override
        public void acquireTickets() {
            final Set<ChunkPos> chunks = new HashSet<>();
            for (final AABB hull : this.hulls) {
                final int minCx = ((int) Math.floor(hull.minX)) >> 4, maxCx = ((int) Math.floor(hull.maxX)) >> 4;
                final int minCz = ((int) Math.floor(hull.minZ)) >> 4, maxCz = ((int) Math.floor(hull.maxZ)) >> 4;
                for (int cx = minCx; cx <= maxCx; cx++) {
                    for (int cz = minCz; cz <= maxCz; cz++) {
                        chunks.add(new ChunkPos(cx, cz));
                    }
                }
            }
            if (chunks.size() > MAX_FORCE_CHUNKS) {
                return;
            }
            for (final ChunkPos cp : chunks) {
                this.level.getChunkSource().addRegionTicket(VS_TICKET, cp, 0, this.ticketKey);
                this.ticketed.add(cp);
            }
        }

        @Override
        public void releaseTickets() {
            for (final ChunkPos cp : this.ticketed) {
                this.level.getChunkSource().removeRegionTicket(VS_TICKET, cp, 0, this.ticketKey);
            }
            this.ticketed.clear();
        }

        @Override
        public int process(final int budget) {
            int remaining = budget;
            final int count = size();
            while (remaining > 0 && this.index < count) {
                final BlockPos p = itemPos(this.index);
                if (!this.level.isLoaded(p)) {
                    return remaining; // paused until loaded — never silently skip
                }
                processItem(this.index);
                this.index++;
                remaining--;
            }
            if (this.index >= count) {
                this.done = true;
            }
            return remaining;
        }

        @Override
        public boolean isDone() {
            return this.done;
        }

        @Override
        public void finish() {
            releaseTickets();
            onFinish();
        }
    }
}
