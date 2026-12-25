package com.physmod.mapgen.place;

import com.physmod.PhysMod;
import com.physmod.config.PhysModServerConfig;
import com.physmod.elevator.ElevatorWork;
import com.physmod.mapgen.MapgenTransform;
import com.physmod.mapgen.data.MapgenSavedData;
import com.physmod.mapgen.data.TemplateLibrary;
import com.physmod.mapgen.gen.ConnectorMatcher;
import com.physmod.mapgen.gen.MapPlanner;
import com.physmod.mapgen.model.EntitySnapshot;
import com.physmod.mapgen.model.MapTemplate;
import com.physmod.mapgen.model.PlacedNode;
import com.physmod.mapgen.model.TemplateConnector;
import com.physmod.mapgen.transfer.TransferHooks;
import com.physmod.mapgen.transfer.TransferJob;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.DoubleTag;
import net.minecraft.nbt.IntTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.core.registries.Registries;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.TicketType;
import net.minecraft.util.RandomSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LevelReader;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.CommandBlock;
import net.minecraft.world.level.block.Mirror;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.structure.templatesystem.BlockIgnoreProcessor;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructurePlaceSettings;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureProcessor;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureProcessorType;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplate;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Tick-spread, server-thread placement queue (mapgen 13.2/13.3).
 *
 * <p>Large templates are sliced into batches of at most {@code [mapgen] blocksPerTick} blocks; each
 * batch is placed with vanilla {@link StructureTemplate#placeInWorld} using flags {@code 2|16}
 * (client sync, no neighbour/shape updates) and {@code setKnownShape(true)} so there is no per-batch
 * shape/lighting spike. After all batches, a single budgeted <b>finalize pass</b> runs
 * {@code updateFromNeighbourShapes} + {@code blockUpdated} over every placed position to settle
 * shapes, lighting and physics. Entities are spawned from our full-fidelity snapshots (fresh UUID,
 * rewritten Pos, rotated/mirrored yaw, passengers preserved) rather than the lossy vanilla entity list.
 *
 * <p>Only loaded chunks are touched: a job force-load tickets its footprint (capped); batches pause
 * until their chunks are loaded (Schematicannon-style). {@code structure_void} is ignored via
 * {@link BlockIgnoreProcessor}; {@code keepLiquids(false)} does NOT preserve existing world liquids —
 * the template places over them. A3 (batch-2): a place-time landmark-hull mask skips any block inside
 * {@code allLandmarkHulls()} (same-map + other maps + graveyard), mirroring the clear-side protection,
 * so generated rooms never bury a landmark even when declared bounds undershoot.
 *
 * <p>Driven by {@link com.physmod.mapgen.MapgenEvents} on {@code ServerTickEvent.END}.
 */
public final class TemplatePlacer {

    /** Place flags: UPDATE_CLIENTS(2) | UPDATE_KNOWN_SHAPE(16) — sync without neighbour/shape spikes. */
    private static final int PLACE_FLAGS = Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE;
    /** Finalize shape-fix flags: client sync + known shape (no cascade), then explicit blockUpdated. */
    private static final int FINALIZE_FLAGS = Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE;
    private static final int ENTITIES_PER_TICK = 16;
    private static final int MAX_FORCE_CHUNKS = 1024;
    /**
     * Force-load ticket keyed by a <b>unique per-job id</b>. Vanilla {@code DistanceManager.addTicket}
     * merges tickets whose keys compare equal under the type comparator, so a shared singleton key with
     * a constant {@code (a,b)->0} comparator would collapse two jobs' tickets on the same chunk into one;
     * the first {@code removeRegionTicket} would then drop it for BOTH jobs and stall the survivor
     * (head-of-line block on regen). A distinct {@link Long} key per job keeps tickets independent.
     * {@link Long#compare} is a consistent total order (required by the {@code SortedArraySet} the
     * DistanceManager uses); an identity {@code a==b?0:1} comparator would break its binary-search
     * removal. Distance 0 = FULL chunk level.
     */
    private static final TicketType<Long> MAPGEN_TICKET =
            TicketType.create("frontmine_mapgen", Long::compare, 0);
    /** Monotonic source of unique per-job ticket keys (never reused; survives {@link #reset()}). */
    private static final AtomicLong NEXT_TICKET_KEY = new AtomicLong();

    private static final ArrayDeque<Job> QUEUE = new ArrayDeque<>();
    @Nullable
    private static Job current;
    /**
     * B3 (batch-2): per dimension+map coalescing of queued elevator (re)bind jobs. A shaft stack
     * finishes as MANY place jobs; while one bind job is still QUEUED, further finishes coalesce into
     * it (the job derives plans from the LIVE registry on its first process tick, so it always sees
     * the latest placements). Once the job starts processing the key is released, so later finishes
     * enqueue a fresh idempotent re-bind. Cleared on {@link #reset()}.
     */
    private static final Map<String, ElevatorWork> PENDING_ELEVATOR = new HashMap<>();

    private TemplatePlacer() {
    }

    // ------------------------------------------------------------------
    // Public API
    // ------------------------------------------------------------------

    /**
     * Queues a template placement into {@code mapId}'s registry. When {@code record}, the placed node
     * is registered for that map's regen/clear (never another map's).
     *
     * <p>A3 (batch-2): the job snapshots {@code allLandmarkHulls()} (same-map + other maps + graveyard)
     * at enqueue and skips any block whose world position lies inside a landmark hull — generated
     * rooms never bury a landmark even when declared bounds undershoot. A landmark job excludes its
     * OWN hull so re-placing an already-registered landmark is not self-masked.
     */
    public static void enqueuePlace(final ServerLevel level, final String mapId, final MapTemplate tpl,
                                    final BlockPos pos, final Rotation rotation, final Mirror mirror,
                                    final boolean record, final boolean landmark, final String zoneOverride) {
        if (level == null || tpl == null || level.isClientSide()) {
            return;
        }
        final List<AABB> landmarkHulls = MapgenSavedData.get(level).allLandmarkHulls();
        final PlaceJob job = new PlaceJob(level, mapId, tpl, pos.immutable(), rotation, mirror, record, landmark,
                zoneOverride, landmarkHulls);
        if (job.prepare()) {
            job.acquireTickets();
            QUEUE.add(job);
        }
    }

    /**
     * A3 (batch-2): true when the world position's block CENTER lies inside any landmark hull — the
     * exact containment semantics of {@code ClearJob.protectedByLandmark} (shared, pure, server-safe;
     * headless-testable). Used by the place-time mask so generated blocks never bury a landmark.
     */
    public static boolean insideLandmarkHull(final BlockPos world, final List<AABB> hulls) {
        for (final AABB hull : hulls) {
            if (hull.contains(world.getX() + 0.5, world.getY() + 0.5, world.getZ() + 0.5)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Drops 0 items: clears a {@link Clearable}/{@code Container} BlockEntity (chests, barrels, shulker
     * boxes, furnaces, hoppers, dispensers/droppers, brewing stands, modded containers) and removes it
     * from the chunk BEFORE the caller replaces the block, so the old block's {@code onRemove} (which in
     * vanilla looks up the BE via {@code level.getBlockEntity(pos)} and calls
     * {@code Containers.dropContents}) finds no container and spawns no item entities.
     *
     * <p>Non-Clearable BEs are deliberately left in place: {@code StructureAnchorBlock.onRemove} needs
     * the live {@code StructureAnchorBlockEntity} to run {@code onAnchorRemoved} (unbind loot/lights),
     * and the native elevator controller's {@code onRemove} likewise reads its own BE; both then behave
     * exactly as before. Server-thread only.
     */
    public static void clearContainerNoDrops(final ServerLevel level, final BlockPos pos) {
        final net.minecraft.world.level.block.entity.BlockEntity be = level.getBlockEntity(pos);
        if (be instanceof net.minecraft.world.Clearable) {
            net.minecraft.world.Clearable.tryClear(be);
            level.removeBlockEntity(pos);
        }
    }

    /** Drop-free replacement with air (mapgen clear paths): {@link #clearContainerNoDrops} + setBlock. */
    public static void clearBlockNoDrops(final ServerLevel level, final BlockPos pos) {
        clearContainerNoDrops(level, pos);
        level.setBlock(pos, Blocks.AIR.defaultBlockState(), Block.UPDATE_ALL);
    }

    /**
     * Queues a tick-spread clear of previously-placed nodes of {@code mapId} (landmarks are protected).
     * Only the exact positions each node generated are removed — terrain preserved via
     * {@code structure_void} and player builds outside the placed footprint are left intact. The
     * footprint is force-load ticketed and the job pauses on unloaded chunks; only actually-cleared
     * nodes are deregistered (from {@code mapId}'s registry only).
     */
    public static void enqueueClear(final ServerLevel level, final String mapId,
                                    final List<PlacedNode> nodes, final List<AABB> landmarkHulls,
                                    final List<BlockPos> seals) {
        if (level == null || level.isClientSide()) {
            return;
        }
        final boolean noNodes = nodes == null || nodes.isEmpty();
        final boolean noSeals = seals == null || seals.isEmpty();
        if (noNodes && noSeals) {
            return;
        }
        final ClearJob job = new ClearJob(level, mapId,
                noNodes ? new ArrayList<>() : new ArrayList<>(nodes),
                new ArrayList<>(landmarkHulls),
                noSeals ? new ArrayList<>() : new ArrayList<>(seals));
        job.acquireTickets();
        QUEUE.add(job);
    }

    /** Queues sealing of dead-end open connectors with a wall plug (mapgen 13.3). Seals are recorded
     *  into {@code mapId}'s registry so a later clear/regen removes them too (S3). */
    public static void enqueueCaps(final ServerLevel level, final String mapId,
                                   final List<com.physmod.mapgen.model.MapPlan.Cap> caps) {
        if (level == null || level.isClientSide() || caps == null || caps.isEmpty()) {
            return;
        }
        final List<AABB> landmarkHulls = MapgenSavedData.get(level).allLandmarkHulls();
        final CapJob job = new CapJob(level, mapId, new ArrayList<>(caps), landmarkHulls);
        job.acquireTickets();
        QUEUE.add(job);
    }

    /**
     * B3 (batch-2): queues the tick-spread native-elevator (re)bind job for {@code mapId}.
     * {@code clearedShaftHulls} are the hulls of just-cleared native shaft nodes (regen/clear) whose
     * binds must be unbound (fixtures removed, cabin discarded); empty for a pure placement re-bind.
     * Coalesces per dimension+map while queued ({@link #PENDING_ELEVATOR}); the job uses its OWN
     * unique force-load ticket key (never merges with place/clear tickets) and pauses on unloaded
     * chunks. No-op when native elevators are disabled or there is nothing to do.
     */
    public static void enqueueElevatorJob(final ServerLevel level, final String mapId,
                                          final List<AABB> clearedShaftHulls) {
        if (level == null || level.isClientSide() || !PhysModServerConfig.isMapgenNativeElevators()) {
            return;
        }
        final String key = level.dimension().location() + "|" + mapId;
        final ElevatorWork pending = PENDING_ELEVATOR.get(key);
        if (pending != null) {
            // M-1 (v0.1.54 audit): merge the new cleared hulls into the pending job instead of dropping
            // them, so successive clears/regens never orphan elevator fixtures/cabin/registry entries.
            pending.mergeCleared(clearedShaftHulls);
            return;
        }
        final ElevatorWork work = ElevatorWork.prepare(level, mapId, clearedShaftHulls);
        if (work == null) {
            return;
        }
        PENDING_ELEVATOR.put(key, work);
        final ElevatorJob job = new ElevatorJob(level, mapId, work, key);
        job.acquireTickets();
        QUEUE.add(job);
    }

    public static int pendingJobs() {
        return QUEUE.size() + (current != null ? 1 : 0);
    }

    /**
     * 13.5 PART L2 SPI: enqueues a hook-owned {@link TransferJob} into the shared tick-spread queue so
     * subsystem transfer work (Create re-assembly, fixture placement, ...) respects the global
     * {@code [mapgen] blocksPerTick} budget and pause-on-unloaded semantics. Server-thread only.
     *
     * <p>v0.1.55 C-1: a job whose {@code acquireTickets()} throws is dropped + logged once here (the
     * enqueue callers are hook callbacks / finish passes that must never crash); process/finish
     * failures are caught fail-once by the {@link TransferJobAdapter} inside the pump.
     */
    public static void enqueueTransferJob(final TransferJob job) {
        if (job == null) {
            return;
        }
        try {
            job.acquireTickets();
        } catch (final Throwable t) {
            PhysMod.LOGGER.warn("[Mapgen] Transfer job '{}' acquireTickets failed — job dropped (fail-once): {}",
                    job.getClass().getSimpleName(), t.toString());
            try {
                job.releaseTickets();
            } catch (final Throwable ignored) {
                // best-effort cleanup of a partially-acquired footprint
            }
            return;
        }
        QUEUE.add(new TransferJobAdapter(job));
    }

    /** Builds an NBT int list (vanilla structure {@code pos}/{@code size} schema). */
    private static ListTag intList(final int x, final int y, final int z) {
        final ListTag list = new ListTag();
        list.add(IntTag.valueOf(x));
        list.add(IntTag.valueOf(y));
        list.add(IntTag.valueOf(z));
        return list;
    }

    /** Distinct chunk coordinates covered by a world-space hull (XZ footprint). */
    private static Set<ChunkPos> chunksOf(final AABB hull) {
        final Set<ChunkPos> chunks = new HashSet<>();
        final int minCx = ((int) Math.floor(hull.minX)) >> 4;
        final int maxCx = ((int) Math.floor(hull.maxX)) >> 4;
        final int minCz = ((int) Math.floor(hull.minZ)) >> 4;
        final int maxCz = ((int) Math.floor(hull.maxZ)) >> 4;
        for (int cx = minCx; cx <= maxCx; cx++) {
            for (int cz = minCz; cz <= maxCz; cz++) {
                chunks.add(new ChunkPos(cx, cz));
            }
        }
        return chunks;
    }

    /** Drops all queued/in-flight jobs and releases their tickets (server stop / world switch).
     *  v0.1.55 C-3: discarded jobs also get {@link Job#discard()} so coalescing keys owned by a
     *  job that never reaches {@code finish()} are released (no permanently-dead bind slots). */
    public static void reset() {
        if (current != null) {
            current.releaseTickets();
            current.discard();
            current = null;
        }
        for (final Job job : QUEUE) {
            job.releaseTickets();
            job.discard();
        }
        QUEUE.clear();
        PENDING_ELEVATOR.clear();
    }

    /** Global budgeted pump — call once per server tick (END phase). */
    public static void tick(final MinecraftServer server) {
        if (server == null || !server.isRunning()) {
            return;
        }
        pump(Math.max(1, PhysModServerConfig.getMapgenBlocksPerTick()));
    }

    /**
     * Budgeted pump core (server-thread only; package-private for the headless fail-once regression).
     * A hook job that throws is caught fail-once by its {@link TransferJobAdapter} (dropped + logged
     * once), so a broken hook JOB can never crash the server tick (v0.1.55 C-1).
     */
    static void pump(int budget) {
        while (budget > 0) {
            if (current == null) {
                current = QUEUE.poll();
                if (current == null) {
                    break;
                }
            }
            final int before = budget;
            budget = current.process(budget);
            if (current.isDone()) {
                current.finish();
                current = null;
                continue;
            }
            if (budget == before) {
                break; // blocked (unloaded chunks) — resume next tick
            }
        }
    }

    // ------------------------------------------------------------------
    // Job abstraction
    // ------------------------------------------------------------------

    private interface Job {
        /** Consumes up to {@code budget} block operations; returns the remaining budget. */
        int process(int budget);

        boolean isDone();

        void finish();

        default void acquireTickets() {
        }

        default void releaseTickets() {
        }

        /** Queue reset while queued/in flight — release coalescing keys (finish() will NOT run). */
        default void discard() {
        }
    }

    /**
     * 13.5 PART L2 SPI: adapts a hook-owned {@link TransferJob} to the placer's internal {@link Job}
     * contract. The hook job owns its tickets and releases them in {@code finish()}.
     *
     * <p><b>Fail-once (v0.1.55 C-1):</b> every delegate callback is wrapped in a catch-all
     * ({@code Throwable}, incl. {@link LinkageError}). A job that throws in {@code process}/{@code isDone}
     * is marked failed (reported done → the pump drops it), logged a single time, and its tickets are
     * released in {@code finish()} even when the delegate's own {@code finish()} also throws. A broken
     * hook job can therefore never crash the server tick nor stall the shared queue head-of-line.
     */
    private static final class TransferJobAdapter implements Job {
        private final TransferJob delegate;
        private boolean failed;

        TransferJobAdapter(final TransferJob delegate) {
            this.delegate = delegate;
        }

        @Override
        public int process(final int budget) {
            if (this.failed) {
                return budget;
            }
            try {
                return this.delegate.process(budget);
            } catch (final Throwable t) {
                this.failed = true;
                PhysMod.LOGGER.warn("[Mapgen] Transfer job '{}' disabled after process failure (fail-once): {}",
                        this.delegate.getClass().getSimpleName(), t.toString());
                return budget;
            }
        }

        @Override
        public boolean isDone() {
            if (this.failed) {
                return true;
            }
            try {
                return this.delegate.isDone();
            } catch (final Throwable t) {
                this.failed = true;
                PhysMod.LOGGER.warn("[Mapgen] Transfer job '{}' disabled after isDone failure (fail-once): {}",
                        this.delegate.getClass().getSimpleName(), t.toString());
                return true;
            }
        }

        @Override
        public void finish() {
            try {
                this.delegate.finish();
            } catch (final Throwable t) {
                PhysMod.LOGGER.warn("[Mapgen] Transfer job '{}' finish failed (ignored; tickets released): {}",
                        this.delegate.getClass().getSimpleName(), t.toString());
            } finally {
                // The contract says finish() releases tickets — guarantee it even when finish() threw
                // before doing so (releaseTickets is idempotent: the ticketed set is cleared).
                try {
                    this.delegate.releaseTickets();
                } catch (final Throwable ignored) {
                    // best-effort
                }
            }
        }

        @Override
        public void acquireTickets() {
            this.delegate.acquireTickets();
        }

        @Override
        public void releaseTickets() {
            try {
                this.delegate.releaseTickets();
            } catch (final Throwable ignored) {
                // best-effort on queue reset
            }
        }

        @Override
        public void discard() {
            try {
                this.delegate.onDiscard();
            } catch (final Throwable ignored) {
                // best-effort on queue reset
            }
        }
    }

    // ------------------------------------------------------------------
    // Command-block disarm-at-placement (v0.1.55 H-1)
    // ------------------------------------------------------------------

    /**
     * H-1 (v0.1.55 audit): strips {@code auto}/{@code powered} from command-block BE NBT <b>at
     * placement</b> (per batch, inside {@code placeInWorld}'s processor chain, alongside
     * {@link MapgenStateProcessor}). A multi-tick template used to leave repeating/always-active
     * command blocks LIVE from their batch tick until the whole job finished — they fired with stale
     * capture-site coordinates. With this processor the placed BE is inert from the very tick it
     * appears; {@code CommandBlockHook}'s rewrite job still restores the captured flags in
     * {@code finish()} after the Command strings were rewritten. The template NBT is never mutated
     * (the tag is copied), so re-pastes keep the original captured flags.
     */
    static final class CommandDisarmProcessor extends StructureProcessor {

        @Override
        public StructureTemplate.StructureBlockInfo processBlock(final LevelReader level, final BlockPos pos,
                final BlockPos pivot, final StructureTemplate.StructureBlockInfo originalInfo,
                final StructureTemplate.StructureBlockInfo processedInfo, final StructurePlaceSettings settings) {
            final CompoundTag nbt = processedInfo.nbt();
            if (nbt == null || !(processedInfo.state().getBlock() instanceof CommandBlock)) {
                return processedInfo;
            }
            if (!nbt.getBoolean("auto") && !nbt.getBoolean("powered")) {
                return processedInfo; // already inert — no copy needed
            }
            final CompoundTag disarmed = nbt.copy();
            disarmed.putBoolean("auto", false);
            disarmed.putBoolean("powered", false);
            return new StructureTemplate.StructureBlockInfo(processedInfo.pos(), processedInfo.state(), disarmed);
        }

        @Nullable
        @Override
        protected StructureProcessorType<?> getType() {
            return null; // never serialized; settings are built in-memory by the placer
        }
    }

    // ------------------------------------------------------------------
    // Placement job
    // ------------------------------------------------------------------

    private static final class Batch {
        final CompoundTag subTag;
        final BlockPos origin;
        final List<BlockPos> localPositions;
        final int blockCount;
        final AABB worldHull;

        Batch(final CompoundTag subTag, final BlockPos origin, final List<BlockPos> localPositions,
              final int blockCount, final AABB worldHull) {
            this.subTag = subTag;
            this.origin = origin;
            this.localPositions = localPositions;
            this.blockCount = blockCount;
            this.worldHull = worldHull;
        }
    }

    private static final class PlaceJob implements Job {
        final ServerLevel level;
        final String mapId;
        final MapTemplate tpl;
        final BlockPos pos;
        final Rotation rotation;
        final Mirror mirror;
        final boolean record;
        final boolean landmark;
        final String zone;
        /**
         * A3 (batch-2): landmark-hull mask snapshot (same-map + other maps + graveyard). Blocks whose
         * world position lies inside any hull are skipped at batch-build time — never placed, never
         * finalized. A landmark job excludes its own hull (re-place of a registered landmark).
         */
        final List<AABB> landmarkHulls;
        /** Quick reject: false when no landmark hull intersects the full template footprint. */
        final boolean maskActive;
        final List<Batch> batches = new ArrayList<>();
        final List<ChunkPos> ticketed = new ArrayList<>();
        final long ticketKey = NEXT_TICKET_KEY.getAndIncrement();
        final List<UUID> spawnedEntities = new ArrayList<>();
        // Lazy source (M-4): the structure NBT is sliced incrementally in process(), never upfront on
        // the command thread. Capture order is already Y-major, so no O(N log N) sort is required.
        ListTag srcPalette;
        ListTag srcBlocks;
        boolean[] paletteVoid;
        int dataVersion;
        int nextBlock;
        int batchIndex;
        int entityIndex;
        int finalizeBatch;
        int finalizePos;
        int placedBlocks;
        int maskedBlocks;
        boolean entitiesDone;
        boolean done;

        PlaceJob(final ServerLevel level, final String mapId, final MapTemplate tpl, final BlockPos pos,
                 final Rotation rotation, final Mirror mirror, final boolean record,
                 final boolean landmark, final String zoneOverride, final List<AABB> landmarkHulls) {
            this.level = level;
            this.mapId = mapId;
            this.tpl = tpl;
            this.pos = pos;
            this.rotation = rotation;
            this.mirror = mirror;
            this.record = record;
            this.landmark = landmark;
            this.zone = zoneOverride != null && !zoneOverride.isEmpty() ? zoneOverride : tpl.zoneGroup();
            // A3: a landmark job must not mask ITSELF when re-placing an already-registered landmark —
            // drop hulls equal to this job's own transformed bounds hull (same computation as the
            // registry's PlacedNode.hull(), so equality is exact).
            List<AABB> hulls = landmarkHulls;
            if (landmark && !hulls.isEmpty()) {
                final AABB own = ownHull(tpl, pos, rotation, mirror);
                hulls = new ArrayList<>(hulls.size());
                for (final AABB h : landmarkHulls) {
                    if (!h.equals(own)) {
                        hulls.add(h);
                    }
                }
            }
            this.landmarkHulls = hulls;
            // Quick reject for the common case (no landmark anywhere near the footprint): only when a
            // hull intersects the full rotated footprint do batches run the per-block containment test.
            boolean active = false;
            if (!hulls.isEmpty()) {
                final AABB localBox = new AABB(0, 0, 0, tpl.size().getX(), tpl.size().getY(), tpl.size().getZ());
                final AABB footprint = MapgenTransform.blockAlignedAabb(localBox, rotation, mirror).move(pos);
                for (final AABB h : hulls) {
                    if (footprint.intersects(h)) {
                        active = true;
                        break;
                    }
                }
            }
            this.maskActive = active;
        }

        /** Union hull of the transformed bounds at the placement origin (matches PlacedNode.hull()). */
        private static AABB ownHull(final MapTemplate tpl, final BlockPos pos, final Rotation rot, final Mirror mir) {
            final List<AABB> boxes = tpl.transformedBounds(rot, mir);
            double minX = Double.POSITIVE_INFINITY, minY = Double.POSITIVE_INFINITY, minZ = Double.POSITIVE_INFINITY;
            double maxX = Double.NEGATIVE_INFINITY, maxY = Double.NEGATIVE_INFINITY, maxZ = Double.NEGATIVE_INFINITY;
            for (final AABB b : boxes) {
                minX = Math.min(minX, b.minX + pos.getX());
                minY = Math.min(minY, b.minY + pos.getY());
                minZ = Math.min(minZ, b.minZ + pos.getZ());
                maxX = Math.max(maxX, b.maxX + pos.getX());
                maxY = Math.max(maxY, b.maxY + pos.getY());
                maxZ = Math.max(maxZ, b.maxZ + pos.getZ());
            }
            if (boxes.isEmpty()) {
                return new AABB(pos);
            }
            return new AABB(minX, minY, minZ, maxX, maxY, maxZ);
        }

        /**
         * Lightweight validation + source capture only (M-4). No sort and no deep copy happen here:
         * batches are sliced lazily, one budget-sized window at a time, inside {@link #process(int)} on
         * the server tick. Returns false when there is nothing to place.
         */
        boolean prepare() {
            final CompoundTag src = tpl.structureTag();
            if (!src.contains("blocks", Tag.TAG_LIST) || !src.contains("palette", Tag.TAG_LIST)) {
                return false;
            }
            this.srcPalette = src.getList("palette", Tag.TAG_COMPOUND);
            this.srcBlocks = src.getList("blocks", Tag.TAG_COMPOUND);
            if (this.srcBlocks.isEmpty()) {
                return false;
            }
            this.dataVersion = src.getInt("DataVersion");
            // L-5: mark structure_void palette entries so they are excluded from batches and from the
            // finalize pass (they are never placed, so finalizing them would only disturb preserved terrain).
            this.paletteVoid = new boolean[this.srcPalette.size()];
            for (int i = 0; i < this.srcPalette.size(); i++) {
                this.paletteVoid[i] = "minecraft:structure_void".equals(this.srcPalette.getCompound(i).getString("Name"));
            }
            return true;
        }

        /**
         * Builds the next budget-sized batch from the source in capture order (already Y-major), deep
         * copying only this window. {@code structure_void} entries are skipped (L-5). Returns null when
         * the source is exhausted. Called incrementally from {@link #process(int)} so the copy cost is
         * spread across ticks instead of spiking the command thread (M-4).
         */
        @Nullable
        private Batch buildNextBatch() {
            final int budget = Math.max(1, PhysModServerConfig.getMapgenBlocksPerTick());
            while (this.nextBlock < this.srcBlocks.size()) {
                final int start = this.nextBlock;
                final int end = Math.min(this.srcBlocks.size(), start + budget);
                this.nextBlock = end;
                int minX = Integer.MAX_VALUE, minY = Integer.MAX_VALUE, minZ = Integer.MAX_VALUE;
                int maxX = Integer.MIN_VALUE, maxY = Integer.MIN_VALUE, maxZ = Integer.MIN_VALUE;
                final List<CompoundTag> included = new ArrayList<>(end - start);
                for (int i = start; i < end; i++) {
                    final CompoundTag block = this.srcBlocks.getCompound(i);
                    final int state = block.getInt("state");
                    if (state >= 0 && state < this.paletteVoid.length && this.paletteVoid[state]) {
                        continue; // structure_void: never placed, never finalized
                    }
                    final ListTag p = block.getList("pos", Tag.TAG_INT);
                    final int x = p.getInt(0), y = p.getInt(1), z = p.getInt(2);
                    // A3 (batch-2): landmark anti-burial mask — skip any block whose WORLD position
                    // lies inside a landmark hull (same-map + other maps + graveyard). Skipped blocks
                    // are never placed and never finalized (they stay out of localPositions).
                    if (this.maskActive) {
                        final BlockPos world = this.pos.offset(MapgenTransform.transformBlockPos(
                                new BlockPos(x, y, z), this.rotation, this.mirror));
                        if (insideLandmarkHull(world, this.landmarkHulls)) {
                            this.maskedBlocks++;
                            continue;
                        }
                    }
                    included.add(block);
                    minX = Math.min(minX, x);
                    minY = Math.min(minY, y);
                    minZ = Math.min(minZ, z);
                    maxX = Math.max(maxX, x);
                    maxY = Math.max(maxY, y);
                    maxZ = Math.max(maxZ, z);
                }
                if (included.isEmpty()) {
                    continue; // all-void window: nothing to place
                }
                final BlockPos min = new BlockPos(minX, minY, minZ);
                final int ex = maxX - minX + 1, ey = maxY - minY + 1, ez = maxZ - minZ + 1;
                final ListTag subBlocks = new ListTag();
                final List<BlockPos> locals = new ArrayList<>(included.size());
                for (final CompoundTag srcBlock : included) {
                    final CompoundTag block = srcBlock.copy();
                    final ListTag p = block.getList("pos", Tag.TAG_INT);
                    final int lx = p.getInt(0) - minX, ly = p.getInt(1) - minY, lz = p.getInt(2) - minZ;
                    block.put("pos", intList(lx, ly, lz));
                    subBlocks.add(block);
                    locals.add(new BlockPos(lx, ly, lz));
                }
                final CompoundTag sub = new CompoundTag();
                sub.put("size", intList(ex, ey, ez));
                sub.put("palette", this.srcPalette.copy());
                sub.put("blocks", subBlocks);
                sub.put("entities", new ListTag());
                if (this.dataVersion > 0) {
                    sub.putInt("DataVersion", this.dataVersion);
                }
                final BlockPos origin = this.pos.offset(MapgenTransform.transformBlockPos(min, this.rotation, this.mirror));
                final AABB localBox = new AABB(0, 0, 0, ex, ey, ez);
                final AABB worldHull = MapgenTransform.blockAlignedAabb(localBox, this.rotation, this.mirror).move(origin);
                final Batch batch = new Batch(sub, origin, locals, included.size(), worldHull);
                this.batches.add(batch);
                return batch;
            }
            return null;
        }

        @Override
        public void acquireTickets() {
            // Batches are built lazily, so ticket the whole-template footprint (a safe superset of every
            // batch hull) derived from the template size under this rotation/mirror.
            final AABB localBox = new AABB(0, 0, 0, this.tpl.size().getX(), this.tpl.size().getY(), this.tpl.size().getZ());
            final AABB hull = MapgenTransform.blockAlignedAabb(localBox, this.rotation, this.mirror).move(this.pos);
            final Set<ChunkPos> chunks = chunksOf(hull);
            if (chunks.size() > MAX_FORCE_CHUNKS) {
                return; // too large to force-load; rely on natural loading (pause when unloaded)
            }
            for (final ChunkPos cp : chunks) {
                this.level.getChunkSource().addRegionTicket(MAPGEN_TICKET, cp, 0, this.ticketKey);
                this.ticketed.add(cp);
            }
        }

        @Override
        public void releaseTickets() {
            for (final ChunkPos cp : this.ticketed) {
                this.level.getChunkSource().removeRegionTicket(MAPGEN_TICKET, cp, 0, this.ticketKey);
            }
            this.ticketed.clear();
        }

        private boolean chunksLoaded(final Batch b) {
            final int minCx = ((int) Math.floor(b.worldHull.minX)) >> 4;
            final int maxCx = ((int) Math.floor(b.worldHull.maxX)) >> 4;
            final int minCz = ((int) Math.floor(b.worldHull.minZ)) >> 4;
            final int maxCz = ((int) Math.floor(b.worldHull.maxZ)) >> 4;
            for (int cx = minCx; cx <= maxCx; cx++) {
                for (int cz = minCz; cz <= maxCz; cz++) {
                    if (!this.level.hasChunkAt(new BlockPos(cx << 4, b.origin.getY(), cz << 4))) {
                        return false;
                    }
                }
            }
            return true;
        }

        @Override
        public int process(int budget) {
            // Phase 1: block batches, sliced lazily one window at a time (M-4). A batch may overshoot the
            // remaining budget by < one batch, guaranteeing progress even if the config budget was lowered
            // mid-job. Batches already built but not yet placed (paused) are reused, never rebuilt.
            while (budget > 0) {
                final Batch b;
                if (this.batchIndex < this.batches.size()) {
                    b = this.batches.get(this.batchIndex);
                } else {
                    b = buildNextBatch();
                    if (b == null) {
                        break; // source exhausted
                    }
                }
                if (!chunksLoaded(b)) {
                    return budget; // paused until loaded
                }
                placeBatch(b);
                budget -= b.blockCount;
                this.placedBlocks += b.blockCount;
                this.batchIndex++;
            }
            if (this.batchIndex < this.batches.size() || this.nextBlock < this.srcBlocks.size()) {
                return budget; // more to place (paused or budget spent)
            }
            // Phase 2: entities (own cap, does not consume block budget)
            if (!this.entitiesDone) {
                final List<EntitySnapshot> ents = this.tpl.entities();
                int spawned = 0;
                while (this.entityIndex < ents.size() && spawned < ENTITIES_PER_TICK) {
                    spawnEntity(ents.get(this.entityIndex));
                    this.entityIndex++;
                    spawned++;
                }
                if (this.entityIndex >= ents.size()) {
                    this.entitiesDone = true;
                }
                return budget;
            }
            // Phase 3: finalize (shape/light/physics), budgeted
            while (budget > 0 && this.finalizeBatch < this.batches.size()) {
                final Batch b = this.batches.get(this.finalizeBatch);
                if (this.finalizePos >= b.localPositions.size()) {
                    this.finalizeBatch++;
                    this.finalizePos = 0;
                    continue;
                }
                final BlockPos local = b.localPositions.get(this.finalizePos);
                final BlockPos world = b.origin.offset(MapgenTransform.transformBlockPos(local, this.rotation, this.mirror));
                if (this.level.isLoaded(world)) {
                    finalizePos(world);
                }
                this.finalizePos++;
                budget--;
            }
            if (this.finalizeBatch >= this.batches.size()) {
                this.done = true;
            }
            return budget;
        }

        private void placeBatch(final Batch b) {
            try {
                final StructureTemplate st = new StructureTemplate();
                st.load(this.level.registryAccess().lookupOrThrow(Registries.BLOCK), b.subTag);
                // BE NBT (container Items, command-block Command/mode) is placed verbatim by vanilla
                // placeInWorld (only LootTableSeed is re-rolled) — EXCEPT command-block auto/powered,
                // stripped at placement by CommandDisarmProcessor (H-1: no live command block between
                // its batch tick and the hook's rewrite/restore pass). Command-string coordinate
                // rewriting (absolute coords + volume selectors under rotation/mirror/shift) runs in
                // the CommandBlockHook rewrite job (stage 13.5); relative ~ ~ ~ commands keep working.
                final StructurePlaceSettings settings = new StructurePlaceSettings()
                        .setRotation(this.rotation)
                        .setMirror(this.mirror)
                        .setRotationPivot(BlockPos.ZERO)
                        .setIgnoreEntities(true)
                        .setKeepLiquids(false)
                        .setKnownShape(true)
                        .addProcessor(new BlockIgnoreProcessor(List.of(Blocks.STRUCTURE_VOID)))
                        // S2: restore orientation for mod blocks whose own rotate/mirror are no-ops
                        // (e.g. Create Deco catwalk stairs/railings override rotate but not mirror).
                        .addProcessor(new MapgenStateProcessor())
                        // H-1 (v0.1.55): disarm command blocks at placement (multi-tick anti-trigger).
                        .addProcessor(new CommandDisarmProcessor());
                final RandomSource random = RandomSource.create(
                        this.pos.asLong() ^ (this.rotation.ordinal() * 31L) ^ this.mirror.ordinal());
                st.placeInWorld(this.level, b.origin, BlockPos.ZERO, settings, random, PLACE_FLAGS);
            } catch (final Exception e) {
                PhysMod.LOGGER.warn("[Mapgen] Batch placement failed for '{}' at {}: {}",
                        this.tpl.id(), b.origin.toShortString(), e.toString());
            }
        }

        private void spawnEntity(final EntitySnapshot snapshot) {
            try {
                final Vec3 rel = snapshot.relPos();
                final double[] t = MapgenTransform.transformOffset(rel.x, rel.y, rel.z, this.rotation, this.mirror);
                final double wx = this.pos.getX() + t[0];
                final double wy = this.pos.getY() + t[1];
                final double wz = this.pos.getZ() + t[2];
                final CompoundTag nbt = snapshot.nbt().copy();
                nbt.remove("UUID");
                final ListTag posTag = new ListTag();
                posTag.add(DoubleTag.valueOf(wx));
                posTag.add(DoubleTag.valueOf(wy));
                posTag.add(DoubleTag.valueOf(wz));
                nbt.put("Pos", posTag);
                final Optional<Entity> created = EntityType.create(nbt, this.level);
                created.ifPresent(e -> {
                    float yaw = e.rotate(this.rotation);
                    yaw = e.mirror(this.mirror) + (yaw - e.getYRot());
                    e.moveTo(wx, wy, wz, yaw, e.getXRot());
                    this.level.addFreshEntityWithPassengers(e);
                    this.spawnedEntities.add(e.getUUID());
                });
            } catch (final Exception e) {
                PhysMod.LOGGER.warn("[Mapgen] Entity spawn failed for '{}': {}", this.tpl.id(), e.toString());
            }
        }

        private void finalizePos(final BlockPos world) {
            final BlockState cur = this.level.getBlockState(world);
            final BlockState updated = Block.updateFromNeighbourShapes(cur, this.level, world);
            if (updated != cur) {
                this.level.setBlock(world, updated, FINALIZE_FLAGS);
            }
            this.level.blockUpdated(world, updated.getBlock());
        }

        @Override
        public boolean isDone() {
            return this.done;
        }

        @Override
        public void finish() {
            releaseTickets();
            if (this.record) {
                final PlacedNode node = new PlacedNode(0, this.tpl.id(), this.pos, this.rotation, this.mirror,
                        this.zone, this.tpl.role(), this.landmark);
                node.bounds.addAll(this.tpl.transformedBounds(this.rotation, this.mirror).stream()
                        .map(b -> b.move(this.pos))
                        .toList());
                for (int i = 0; i < this.tpl.connectors().size(); i++) {
                    node.connectorUsed.add(Boolean.FALSE);
                }
                node.entityUuids.addAll(this.spawnedEntities);
                // B3 (batch-2): mark native elevator shaft nodes so the auto-bind finds them cheaply.
                node.elevatorShaft = MapPlanner.isNativeElevatorShaft(this.tpl);
                // 13.5 PART L2: mark Create-variant shaft nodes (create_elevator_shaft) for the guarded
                // Create transfer hook. Independent of the native flag — the two paths never overlap.
                node.createElevatorShaft = isCreateElevatorShaft(this.tpl);
                if (!MapgenSavedData.get(this.level).addPlacedNode(this.mapId, node)) {
                    // S3: a failed registration orphans the placed blocks (clear/regen can never find them).
                    // Surface it instead of silently leaving untracked stone at the generation site.
                    PhysMod.LOGGER.warn("[Mapgen] Placed '{}' at {} for map '{}' but registry rejected the record "
                                    + "(cap {} reached?) — its blocks will NOT be cleared by regen",
                            this.tpl.id(), this.pos.toShortString(), this.mapId, MapgenSavedData.MAX_PLACED_NODES);
                } else if (node.elevatorShaft) {
                    // B3: shaft stack materialized — schedule the tick-spread elevator (re)bind.
                    enqueueElevatorJob(this.level, this.mapId, List.of());
                }
            }
            // 13.5 PART L2 SPI: subsystem transfer AFTER the static paste + finalize pass (Create
            // contraption re-assembly; later FrontMine/VS2 modules). Runs for recorded and unrecorded
            // pastes alike; each hook no-ops when its mod is absent. Hooks may enqueue TransferJobs.
            TransferHooks.place(this.level, this.pos, this.rotation, this.mirror, this.tpl.transferTag(), this.mapId);
            PhysMod.LOGGER.debug("[Mapgen] Placed '{}' at {} ({} blocks, {} entities, {} masked by landmark hulls, rot={} mirror={})",
                    this.tpl.id(), this.pos.toShortString(), this.placedBlocks, this.spawnedEntities.size(),
                    this.maskedBlocks, this.rotation, this.mirror);
        }
    }

    /**
     * 13.5 PART L2: true when the template carries a {@code create_elevator_shaft} connector (the guarded
     * Create elevator variant) — a shaft connector that is NOT the native subtype. Pure, deterministic.
     */
    private static boolean isCreateElevatorShaft(final MapTemplate tpl) {
        if (tpl == null) {
            return false;
        }
        for (final TemplateConnector c : tpl.connectors()) {
            if (ConnectorMatcher.isShaft(c.type()) && !ConnectorMatcher.isNativeElevatorShaft(c.type())) {
                return true;
            }
        }
        return false;
    }

    // ------------------------------------------------------------------
    // Clear job
    // ------------------------------------------------------------------

    private static final class ClearJob implements Job {
        final ServerLevel level;
        final String mapId;
        final List<PlacedNode> nodes;
        final List<AABB> landmarkHulls;
        /** Explicit seal snapshot passed at enqueue (deleted-map seals live only here). */
        final List<BlockPos> explicitSeals;
        /** Set (not list): the full rotated footprint is unioned lazily per node and must dedup. */
        final Set<ChunkPos> ticketed = new HashSet<>();
        final long ticketKey = NEXT_TICKET_KEY.getAndIncrement();
        final Map<String, MapTemplate> tplCache = new HashMap<>();
        /** Nodes actually cleared this run; only these are deregistered in finish() (H-1, identity-based). */
        final List<PlacedNode> processed = new ArrayList<>();
        /** Seals actually cleared this run; removed from the registry by value in finish() (S3). */
        final List<BlockPos> clearedSeals = new ArrayList<>();
        /** Live seal list (explicit ∪ registry), built once when the node phase completes. */
        @Nullable
        List<BlockPos> sealPositions;
        int sealIndex;
        boolean registryUnioned;
        int nodeIndex;
        @Nullable
        List<BlockPos> currentPositions; // reconstructed placed positions of the current node (M-5)
        int posIndex;
        boolean done;
        int cleared;
        int skipped; // nodes whose template is missing (record kept, blocks left untouched)

        ClearJob(final ServerLevel level, final String mapId, final List<PlacedNode> nodes,
                 final List<AABB> landmarkHulls, final List<BlockPos> explicitSeals) {
            this.level = level;
            this.mapId = mapId;
            this.nodes = nodes;
            this.landmarkHulls = landmarkHulls;
            this.explicitSeals = explicitSeals;
        }

        /**
         * S3 hardening: union the enqueue-time node snapshot with the LIVE registry (identity-deduped) on
         * the first server tick. A place job queued before this clear but finishing after the command
         * snapshot registers its node late; without the union its blocks would be orphaned (stone left at
         * the old site on rapid regen). For a deleted map the registry is gone, so the union adds nothing
         * and the explicit snapshot is authoritative. Deterministic order: snapshot first, then registry.
         */
        private void unionLiveRegistry() {
            if (this.registryUnioned) {
                return;
            }
            this.registryUnioned = true;
            final Set<PlacedNode> seen = Collections.newSetFromMap(new java.util.IdentityHashMap<>());
            seen.addAll(this.nodes);
            for (final PlacedNode live : MapgenSavedData.get(this.level).placedNodes(this.mapId)) {
                if (!live.landmark && seen.add(live)) {
                    this.nodes.add(live);
                }
            }
        }

        @Override
        public void acquireTickets() {
            // Force-load the clear footprint (union of non-landmark node hulls) early so chunks start
            // loading while the job is queued (H-1). The full rotated template footprint — which can
            // exceed the anchor hull — is unioned lazily per node in process() (server tick, reusing the
            // M-5 template load). A RUNNING bound (ticketed.size() < MAX_FORCE_CHUNKS) is enforced in both
            // the acquire and lazy paths; beyond the cap we pause on unloaded chunks instead.
            final Set<ChunkPos> chunks = new HashSet<>();
            for (final PlacedNode node : this.nodes) {
                if (!node.landmark) {
                    chunks.addAll(chunksOf(node.hull()));
                }
            }
            for (final BlockPos p : this.explicitSeals) {
                chunks.add(new ChunkPos(p.getX() >> 4, p.getZ() >> 4));
            }
            if (chunks.size() > MAX_FORCE_CHUNKS) {
                return; // too large to force-load; rely on natural loading (pause when unloaded)
            }
            for (final ChunkPos cp : chunks) {
                this.level.getChunkSource().addRegionTicket(MAPGEN_TICKET, cp, 0, this.ticketKey);
                this.ticketed.add(cp);
            }
        }

        @Override
        public void releaseTickets() {
            for (final ChunkPos cp : this.ticketed) {
                this.level.getChunkSource().removeRegionTicket(MAPGEN_TICKET, cp, 0, this.ticketKey);
            }
            this.ticketed.clear();
        }

        @Override
        public int process(int budget) {
            unionLiveRegistry();
            while (budget > 0 && this.nodeIndex < this.nodes.size()) {
                final PlacedNode node = this.nodes.get(this.nodeIndex);
                if (node.landmark) {
                    this.nodeIndex++;
                    this.currentPositions = null;
                    continue;
                }
                if (this.currentPositions == null) {
                    // First visit: verify template availability BEFORE discarding tracked entities so a
                    // missing/unreadable template leaves both blocks and entities untouched (no orphaning).
                    final MapTemplate tpl = templateFor(node);
                    this.currentPositions = tpl == null ? null : placedPositions(node, tpl);
                    this.posIndex = 0;
                    if (this.currentPositions == null) {
                        // Template missing/unreadable: we cannot know what was placed. Keep the record and
                        // leave the blocks untouched rather than volume-wiping terrain (no orphaning).
                        this.skipped++;
                        PhysMod.LOGGER.warn("[Mapgen] Clear skipped node '{}' at {}: template '{}' unavailable",
                                node.templateId, node.pos.toShortString(), node.templateId);
                        this.nodeIndex++;
                        continue;
                    }
                    // Only generated blocks/entities are cleared — never terrain preserved via
                    // structure_void nor player builds outside the placed footprint.
                    discardEntities(node);
                    // The anchor hull ticketed at acquire can be smaller than the full template footprint
                    // that placedPositions() reconstructs. Union the full rotated footprint now (server
                    // tick, reusing the already-loaded template) so no reconstructed position can stall on
                    // a never-ticketed chunk.
                    ticketFullFootprint(node, tpl);
                }
                while (budget > 0 && this.posIndex < this.currentPositions.size()) {
                    final BlockPos p = this.currentPositions.get(this.posIndex);
                    if (!this.level.isLoaded(p)) {
                        return budget; // paused until loaded (H-1) — never silently skip
                    }
                    if (!protectedByLandmark(p)) {
                        final BlockState cur = this.level.getBlockState(p);
                        if (!cur.isAir()) {
                            // Drop-free removal: container/Clearable contents are wiped and the BE is
                            // pre-removed before setBlock, so the old block's onRemove finds no container
                            // (vanilla chest/barrel/furnace/hopper/dispenser onRemove calls
                            // Containers.dropContents there and would spray item entities). The anchor BE
                            // is NOT Clearable, so StructureAnchorBlock.onRemove still runs onAnchorRemoved
                            // (cleans bound loot/lights).
                            clearBlockNoDrops(this.level, p);
                            this.cleared++;
                        }
                    }
                    this.posIndex++;
                    budget--;
                }
                if (this.posIndex >= this.currentPositions.size()) {
                    this.processed.add(node);
                    this.nodeIndex++;
                    this.currentPositions = null;
                }
            }
            if (this.nodeIndex < this.nodes.size()) {
                return budget; // more nodes (paused or budget spent)
            }
            // Node phase complete: clear recorded dead-end seals (S3). Built once from the explicit
            // snapshot ∪ the live registry (a CapJob queued before this clear finishes first under FIFO,
            // so its seals are already registered and must be removed too).
            if (this.sealPositions == null) {
                this.sealPositions = collectSeals();
                this.sealIndex = 0;
                ticketSeals();
            }
            while (budget > 0 && this.sealIndex < this.sealPositions.size()) {
                final BlockPos p = this.sealPositions.get(this.sealIndex);
                if (!this.level.isLoaded(p)) {
                    return budget; // paused until loaded — never silently skip
                }
                if (!protectedByLandmark(p)) {
                    final BlockState cur = this.level.getBlockState(p);
                    if (!cur.isAir()) {
                        clearBlockNoDrops(this.level, p);
                        this.cleared++;
                    }
                    this.clearedSeals.add(p);
                }
                this.sealIndex++;
                budget--;
            }
            if (this.sealIndex >= this.sealPositions.size()) {
                this.done = true;
            }
            return budget;
        }

        /** Explicit seal snapshot ∪ live registry seals, value-deduped, deterministic order. */
        private List<BlockPos> collectSeals() {
            final Set<BlockPos> seen = new java.util.LinkedHashSet<>(this.explicitSeals);
            seen.addAll(MapgenSavedData.get(this.level).seals(this.mapId));
            return new ArrayList<>(seen);
        }

        /** Force-load seal chunks not already ticketed (running MAX_FORCE_CHUNKS bound). */
        private void ticketSeals() {
            for (final BlockPos p : this.sealPositions) {
                if (this.ticketed.size() >= MAX_FORCE_CHUNKS) {
                    break;
                }
                final ChunkPos cp = new ChunkPos(p.getX() >> 4, p.getZ() >> 4);
                if (this.ticketed.add(cp)) {
                    this.level.getChunkSource().addRegionTicket(MAPGEN_TICKET, cp, 0, this.ticketKey);
                }
            }
        }

        private void discardEntities(final PlacedNode node) {
            for (final UUID id : node.entityUuids) {
                final Entity e = this.level.getEntity(id);
                if (e != null && e.isAlive()) {
                    e.discard();
                }
            }
        }

        /** Loads (and caches) the node's template on the server tick; null when missing/unreadable. */
        @Nullable
        private MapTemplate templateFor(final PlacedNode node) {
            MapTemplate tpl = this.tplCache.get(node.templateId);
            if (tpl == null && !this.tplCache.containsKey(node.templateId)) {
                tpl = TemplateLibrary.get(this.level.getServer()).loadTemplate(node.templateId);
                this.tplCache.put(node.templateId, tpl);
            }
            return tpl;
        }

        /**
         * Tickets the full rotated template footprint of a node — a superset of every position
         * {@link #placedPositions} reconstructs — adding only chunks not already ticketed. Runs on the
         * server tick inside {@link #process(int)}; uses this job's unique ticket key.
         */
        private void ticketFullFootprint(final PlacedNode node, final MapTemplate tpl) {
            final AABB hull = MapgenTransform.blockAlignedAabb(tpl.footprintBox(), node.rotation, node.mirror).move(node.pos);
            for (final ChunkPos cp : chunksOf(hull)) {
                // Running force-load bound (audit M): never exceed MAX_FORCE_CHUNKS total for this job;
                // beyond it we rely on pause-on-unloaded instead of holding thousands of FULL chunks.
                if (this.ticketed.size() >= MAX_FORCE_CHUNKS) {
                    break;
                }
                if (this.ticketed.add(cp)) {
                    this.level.getChunkSource().addRegionTicket(MAPGEN_TICKET, cp, 0, this.ticketKey);
                }
            }
        }

        /**
         * Reconstructs the world positions this node actually placed: every structure block whose palette
         * entry is neither {@code structure_void} (never placed) nor air (nothing to clear), transformed by
         * the node's rotation/mirror/origin. Returns null when the structure payload is malformed (M-5).
         */
        @Nullable
        private List<BlockPos> placedPositions(final PlacedNode node, final MapTemplate tpl) {
            final CompoundTag src = tpl.structureTag();
            if (!src.contains("blocks", Tag.TAG_LIST) || !src.contains("palette", Tag.TAG_LIST)) {
                return null;
            }
            final ListTag palette = src.getList("palette", Tag.TAG_COMPOUND);
            final ListTag blocks = src.getList("blocks", Tag.TAG_COMPOUND);
            final boolean[] skip = new boolean[palette.size()];
            for (int i = 0; i < palette.size(); i++) {
                final String name = palette.getCompound(i).getString("Name");
                skip[i] = "minecraft:structure_void".equals(name) || "minecraft:air".equals(name)
                        || "minecraft:cave_air".equals(name) || "minecraft:void_air".equals(name);
            }
            final List<BlockPos> out = new ArrayList<>(blocks.size());
            for (int i = 0; i < blocks.size(); i++) {
                final CompoundTag block = blocks.getCompound(i);
                final int state = block.getInt("state");
                if (state >= 0 && state < skip.length && skip[state]) {
                    continue;
                }
                final ListTag p = block.getList("pos", Tag.TAG_INT);
                final BlockPos local = new BlockPos(p.getInt(0), p.getInt(1), p.getInt(2));
                out.add(node.pos.offset(MapgenTransform.transformBlockPos(local, node.rotation, node.mirror)));
            }
            return out;
        }

        private boolean protectedByLandmark(final BlockPos p) {
            // A3 (batch-2): shared containment helper — identical semantics for clear and place masks.
            return insideLandmarkHull(p, this.landmarkHulls);
        }

        @Override
        public boolean isDone() {
            return this.done;
        }

        @Override
        public void finish() {
            releaseTickets();
            // Deregister ONLY the nodes actually cleared (identity match) — never a wholesale wipe, so
            // records added concurrently by a later place/regen survive (H-1).
            final MapgenSavedData data = MapgenSavedData.get(this.level);
            final int removed = data.removePlacedNodes(this.mapId, this.processed);
            // S3: drop the seal records whose plugs were actually removed (by value).
            final int sealsRemoved = data.removeSeals(this.mapId, this.clearedSeals);
            // B3 (batch-2): cleared native shaft nodes schedule the elevator unbind (fixtures + cabin
            // removed) and re-bind — regen restores bind-time state from the freshly placed chain.
            final List<AABB> shaftHulls = new ArrayList<>();
            for (final PlacedNode node : this.processed) {
                if (node.elevatorShaft) {
                    shaftHulls.add(node.hull());
                }
            }
            if (!shaftHulls.isEmpty()) {
                enqueueElevatorJob(this.level, this.mapId, shaftHulls);
            }
            // 13.5 PART L2 SPI: subsystem clear AFTER nodes removed + deregistered. Hand the hooks the
            // hulls of the nodes ACTUALLY cleared so they disassemble/remove fixtures in exactly that
            // footprint (landmark-protected nodes were never cleared and are not in `processed`).
            final List<AABB> clearedHulls = new ArrayList<>(this.processed.size());
            for (final PlacedNode node : this.processed) {
                clearedHulls.add(node.hull());
            }
            TransferHooks.clear(this.level, clearedHulls, this.mapId);
            PhysMod.LOGGER.debug("[Mapgen] Cleared {} generated blocks across {} nodes ({} deregistered, {} skipped), {} seals removed",
                    this.cleared, this.processed.size(), removed, this.skipped, sealsRemoved);
        }
    }

    // ------------------------------------------------------------------
    // Cap-seal job (dead-end open connectors)
    // ------------------------------------------------------------------

    private static final class CapJob implements Job {
        final ServerLevel level;
        final String mapId;
        final List<com.physmod.mapgen.model.MapPlan.Cap> caps;
        final List<AABB> landmarkHulls;
        final List<ChunkPos> ticketed = new ArrayList<>();
        final long ticketKey = NEXT_TICKET_KEY.getAndIncrement();
        /** S3: positions of plugs actually written, recorded into the map registry on finish(). */
        final List<BlockPos> placedSeals = new ArrayList<>();
        int index;
        boolean done;

        CapJob(final ServerLevel level, final String mapId, final List<com.physmod.mapgen.model.MapPlan.Cap> caps,
               final List<AABB> landmarkHulls) {
            this.level = level;
            this.mapId = mapId;
            this.caps = caps;
            this.landmarkHulls = landmarkHulls;
        }

        @Override
        public void acquireTickets() {
            // Force-load the cap footprint so no dead-end is silently left unsealed (L-4).
            final Set<ChunkPos> chunks = new HashSet<>();
            for (final com.physmod.mapgen.model.MapPlan.Cap cap : this.caps) {
                final BlockPos p = cap.pos();
                chunks.add(new ChunkPos(p.getX() >> 4, p.getZ() >> 4));
            }
            if (chunks.size() > MAX_FORCE_CHUNKS) {
                return; // too large to force-load; rely on natural loading (pause when unloaded)
            }
            for (final ChunkPos cp : chunks) {
                this.level.getChunkSource().addRegionTicket(MAPGEN_TICKET, cp, 0, this.ticketKey);
                this.ticketed.add(cp);
            }
        }

        @Override
        public void releaseTickets() {
            for (final ChunkPos cp : this.ticketed) {
                this.level.getChunkSource().removeRegionTicket(MAPGEN_TICKET, cp, 0, this.ticketKey);
            }
            this.ticketed.clear();
        }

        @Override
        public int process(int budget) {
            while (budget > 0 && this.index < this.caps.size()) {
                final com.physmod.mapgen.model.MapPlan.Cap cap = this.caps.get(this.index);
                final BlockPos p = cap.pos();
                if (!this.level.isLoaded(p)) {
                    return budget; // paused until loaded (L-4) — never silently skip
                }
                if (insideLandmarkHull(p, this.landmarkHulls)) {
                    this.index++;
                    budget--;
                    continue;
                }
                final BlockState cur = this.level.getBlockState(p);
                if (cur.isAir() || cur.canBeReplaced()) {
                    TemplatePlacer.clearContainerNoDrops(this.level, p);
                    this.level.setBlock(p, Blocks.STONE_BRICKS.defaultBlockState(), Block.UPDATE_ALL);
                    this.placedSeals.add(p.immutable());
                }
                this.index++;
                budget--;
            }
            if (this.index >= this.caps.size()) {
                this.done = true;
            }
            return budget;
        }

        @Override
        public boolean isDone() {
            return this.done;
        }

        @Override
        public void finish() {
            releaseTickets();
            // S3: record the plugs actually written so a later clear/regen removes them (they are not part
            // of any template palette, so the placed-node reconstruction would never see them).
            MapgenSavedData.get(this.level).addSeals(this.mapId, this.placedSeals);
            PhysMod.LOGGER.debug("[Mapgen] Sealed {} dead-end connectors ({} plugs recorded)",
                    this.caps.size(), this.placedSeals.size());
        }
    }

    // ------------------------------------------------------------------
    // Native elevator (re)bind job (B3, batch-2)
    // ------------------------------------------------------------------

    /**
     * Tick-spread elevator fixture job: delegates the budgeted remove/bind phases to
     * {@link ElevatorWork}. Force-loads the shaft footprint with its OWN unique ticket key; plans
     * derive lazily on the first process tick (live registry), and their footprint is ticketed then
     * (a coalesced job may cover shafts placed after enqueue). Pauses on unloaded chunks.
     */
    private static final class ElevatorJob implements Job {
        final ServerLevel level;
        final String mapId;
        final ElevatorWork work;
        final String pendingKey;
        final Set<ChunkPos> ticketed = new HashSet<>();
        final long ticketKey = NEXT_TICKET_KEY.getAndIncrement();
        boolean started;
        boolean plansTicketed;

        ElevatorJob(final ServerLevel level, final String mapId, final ElevatorWork work, final String pendingKey) {
            this.level = level;
            this.mapId = mapId;
            this.work = work;
            this.pendingKey = pendingKey;
        }

        @Override
        public void acquireTickets() {
            final Set<ChunkPos> chunks = new HashSet<>();
            for (final AABB hull : this.work.ticketHulls()) {
                chunks.addAll(chunksOf(hull));
            }
            if (chunks.size() > MAX_FORCE_CHUNKS) {
                return; // too large to force-load; rely on pause-on-unloaded
            }
            for (final ChunkPos cp : chunks) {
                this.level.getChunkSource().addRegionTicket(MAPGEN_TICKET, cp, 0, this.ticketKey);
                this.ticketed.add(cp);
            }
        }

        @Override
        public void releaseTickets() {
            for (final ChunkPos cp : this.ticketed) {
                this.level.getChunkSource().removeRegionTicket(MAPGEN_TICKET, cp, 0, this.ticketKey);
            }
            this.ticketed.clear();
        }

        @Override
        public int process(final int budget) {
            if (!this.started) {
                this.started = true;
                // Release the coalescing key: later shaft finishes enqueue a fresh idempotent re-bind.
                // v0.1.55 M-2: ownership-flagged — only drop the key while THIS job still owns it.
                PENDING_ELEVATOR.remove(this.pendingKey, this.work);
            }
            final int remaining = this.work.process(budget);
            if (!this.plansTicketed) {
                this.plansTicketed = true;
                ticketPlanFootprint();
            }
            return remaining;
        }

        /** Lazy force-load of the derived plan footprint (running MAX_FORCE_CHUNKS bound). */
        private void ticketPlanFootprint() {
            for (final AABB hull : this.work.planFootprint()) {
                for (final ChunkPos cp : chunksOf(hull)) {
                    if (this.ticketed.size() >= MAX_FORCE_CHUNKS) {
                        return;
                    }
                    if (this.ticketed.add(cp)) {
                        this.level.getChunkSource().addRegionTicket(MAPGEN_TICKET, cp, 0, this.ticketKey);
                    }
                }
            }
        }

        @Override
        public boolean isDone() {
            return this.work.isDone();
        }

        @Override
        public void finish() {
            releaseTickets();
            // v0.1.55 M-2: ownership-flagged — a predecessor's finish must never evict the key of a
            // successor job already queued under the same dimension+map (duplicate bind jobs).
            PENDING_ELEVATOR.remove(this.pendingKey, this.work);
            PhysMod.LOGGER.debug("[Mapgen] Elevator (re)bind finished for map '{}'", this.mapId);
        }

        @Override
        public void discard() {
            // Queue reset: finish() will not run — release the coalescing key if still owned.
            PENDING_ELEVATOR.remove(this.pendingKey, this.work);
        }
    }
}
