package com.physmod.compat.create;

import com.physmod.PhysMod;
import com.physmod.config.PhysModServerConfig;
import com.physmod.mapgen.data.MapgenSavedData;
import com.physmod.mapgen.model.PlacedNode;
import com.physmod.mapgen.place.TemplatePlacer;
import com.physmod.mapgen.transfer.SubsystemTransferHook;
import com.physmod.mapgen.transfer.TransferBinding;
import com.physmod.mapgen.transfer.TransferJob;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.Mirror;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.phys.AABB;
import org.jetbrains.annotations.Nullable;

import java.lang.invoke.MethodHandle;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Create 0.5.1 subsystem-transfer hook (13.5 PART L2-1/L2-2). Implements the {@link SubsystemTransferHook}
 * SPI so Create contraptions survive mapgen capture / place / clear. <b>Imports no Create types</b> — all
 * Create access goes through the {@link CreateReflect} reflection firewall (fail-once), and the whole hook
 * self-guards on {@link CreateReflect#available()} so it is a graceful no-op without Create.
 *
 * <p>Capture: disassembles contraptions whose controller BE lies in the capture bounds BEFORE
 * {@code fillFromWorld} (so blocks + BE NBT are captured), and snapshots kinetic state (speed/type) keyed
 * by relative position. The disassembly is <b>temporary</b>: after the vanilla capture read the world,
 * {@link #onCaptureComplete} re-assembles the SOURCE controllers (M-7, v0.1.55) so capture is
 * non-destructive. Gantry carriages are excluded from the snapshot with a one-time warning (M-1: Create
 * 0.5.1 has no gantry {@code disassemble()} — snapshotting them respawned the contraption and
 * {@code queueAssembly} duplicated it). Place: re-assembles in bind-time orientation AFTER the static
 * paste; Create mechanisms are <b>mirror-unsafe</b> (rotation bugs #8184/#10863/#5076) so a non-NONE
 * mirror skips re-assembly with a one-time warning. Clear: disassembles + removes Create fixtures in the
 * cleared hulls (including the bind-placed cabin platform / redstone_contact, M-3).
 *
 * <p>Also drives the guarded Create elevator auto-bind for {@code create_elevator_shaft} chains
 * ({@link CreateElevatorAssembler}); without Create the native FrontMine elevator / static shaft is the
 * fallback. All heavy work is tick-spread via {@link TransferJob}s on the shared placer queue.
 */
public final class CreateTransferHook implements SubsystemTransferHook {

    public static final String ID = "create";

    // Snapshot schema (per-hook "create" sub-tag of MapTemplate.transferTag()).
    public static final String KEY_CONTRAPTIONS = "Contraptions";
    public static final String KEY_REL_X = "RelX";
    public static final String KEY_REL_Y = "RelY";
    public static final String KEY_REL_Z = "RelZ";
    public static final String KEY_TYPE = "Type";
    public static final String KEY_SPEED = "Speed";
    public static final String KEY_KINETIC = "Kinetic";

    // Create 0.5.1 controller BE classes (verified against the deobf jar; reached only via reflection).
    static final String C_BEARING = "com.simibubi.create.content.contraptions.bearing.MechanicalBearingBlockEntity";
    static final String C_GANTRY = "com.simibubi.create.content.contraptions.gantry.GantryCarriageBlockEntity";
    static final String C_PULLEY = "com.simibubi.create.content.contraptions.pulley.PulleyBlockEntity";
    static final String C_ELEVATOR_PULLEY = "com.simibubi.create.content.contraptions.elevator.ElevatorPulleyBlockEntity";
    static final String C_KINETIC = "com.simibubi.create.content.kinetics.base.KineticBlockEntity";
    static final String C_LINEAR = "com.simibubi.create.content.contraptions.piston.LinearActuatorBlockEntity";

    /** Default rotation speed injected into a re-assembled pulley when the snapshot has none (blocks/tick). */
    static final float DEFAULT_PULLEY_SPEED = 16.0f;

    /** Coalescing of queued Create elevator (re)bind jobs per dimension+map (mirrors the native pattern). */
    private static final Map<String, CreateElevatorAssembler.CreateElevatorJob> PENDING_ELEVATOR = new HashMap<>();

    /** Unique per-job force-load ticket key for the Create clear job (total-order comparator). */
    private static final TicketType<Long> CLEAR_TICKET = TicketType.create("frontmine_create_clear", Long::compare, 0);
    private static final AtomicLong NEXT_CLEAR_KEY = new AtomicLong();
    private static final int MAX_FORCE_CHUNKS = 1024;

    /** One-time mirror-skip warning latch (fail-once style; never spams). */
    private static boolean mirrorWarned;

    /** One-time gantry-exclusion warning latch (M-1, v0.1.55; never spams). */
    private static boolean gantryWarned;

    /**
     * M-7 (v0.1.55): source controllers disassembled during the CURRENT capture, re-assembled in
     * {@link #onCaptureComplete} after {@code fillFromWorld} read the world. Server-thread only;
     * capture → captureComplete is synchronous, and the list is reset at every capture start.
     */
    private final List<SourceController> captureReassemble = new ArrayList<>();

    /** One disassembled source controller awaiting post-capture re-assembly. */
    private record SourceController(BlockPos pos, String type, float speed) {
    }

    @Override
    public String id() {
        return ID;
    }

    // ------------------------------------------------------------------
    // Pure decision helpers (headless-testable, no Create / Level access)
    // ------------------------------------------------------------------

    /**
     * Create mechanisms are mirror-unsafe (assembled contraptions reverse / lose data under mirror —
     * Create bugs #8184, #10863, #5076). A non-NONE mirror therefore skips Create re-assembly.
     */
    public static boolean isMirrorUnsafe(@Nullable final Mirror mirror) {
        return mirror != null && mirror != Mirror.NONE;
    }

    /** Hull min corner of the capture bounds == the capture origin (relative snapshot anchor). */
    public static BlockPos captureOrigin(final List<AABB> bounds) {
        double minX = Double.POSITIVE_INFINITY, minY = Double.POSITIVE_INFINITY, minZ = Double.POSITIVE_INFINITY;
        for (final AABB b : bounds) {
            minX = Math.min(minX, b.minX);
            minY = Math.min(minY, b.minY);
            minZ = Math.min(minZ, b.minZ);
        }
        if (!Double.isFinite(minX)) {
            return BlockPos.ZERO;
        }
        return BlockPos.containing(minX, minY, minZ);
    }

    /** True when the block center lies inside any capture bounds box. */
    public static boolean inBounds(final List<AABB> bounds, final BlockPos pos) {
        for (final AABB b : bounds) {
            if (b.contains(pos.getX() + 0.5, pos.getY() + 0.5, pos.getZ() + 0.5)) {
                return true;
            }
        }
        return false;
    }

    // ------------------------------------------------------------------
    // Capture
    // ------------------------------------------------------------------

    @Override
    public void onCapture(final ServerLevel level, final List<AABB> bounds, final CompoundTag outSnapshot) {
        this.captureReassemble.clear();
        if (!CreateReflect.available() || level == null || bounds == null || bounds.isEmpty()) {
            return;
        }
        final BlockPos origin = captureOrigin(bounds);
        // H-2 (v0.1.55): materialize the candidate list FIRST. disassemble() moves contraption blocks
        // into an entity and REMOVES their BEs from the chunk map — doing that inside the live
        // chunk.getBlockEntities() iteration threw ConcurrentModificationException, which fail-once
        // disabled the hook session-wide and lost the snapshot. Snapshot NBT is read before any
        // disassembly; the disassemble loop runs over the materialized candidates only.
        final List<BlockEntity> candidates = new ArrayList<>();
        for (final LevelChunk chunk : chunksIn(level, bounds)) {
            for (final BlockEntity be : new ArrayList<>(chunk.getBlockEntities().values())) {
                if (controllerType(be) != null && inBounds(bounds, be.getBlockPos())) {
                    candidates.add(be);
                }
            }
        }
        final ListTag entries = new ListTag();
        for (final BlockEntity be : candidates) {
            if (be.isRemoved()) {
                continue; // moved into another contraption by an earlier disassemble
            }
            final String type = controllerType(be);
            if (type == null) {
                continue;
            }
            if ("gantry".equals(type)) {
                // M-1 (v0.1.55): GantryCarriageBlockEntity has NO disassemble() in 0.5.1.f — an
                // assembled gantry would be snapshotted as a bare carriage and respawned, and the
                // place-side queueAssembly duplicated the contraption. Exclude + warn once.
                warnGantryOnce();
                continue;
            }
            final BlockPos rel = be.getBlockPos().subtract(origin);
            final float speed = speedOf(be);
            final CompoundTag entry = new CompoundTag();
            entry.putInt(KEY_REL_X, rel.getX());
            entry.putInt(KEY_REL_Y, rel.getY());
            entry.putInt(KEY_REL_Z, rel.getZ());
            entry.putString(KEY_TYPE, type);
            entry.putFloat(KEY_SPEED, speed);
            entry.put(KEY_KINETIC, be.saveWithoutMetadata());
            entries.add(entry);
            // M-7: remember assembled sources so onCaptureComplete can restore them after the capture.
            if (wasAssembled(be, type)) {
                this.captureReassemble.add(new SourceController(be.getBlockPos(), type, speed));
            }
            // Disassemble BEFORE fillFromWorld so the contraption's blocks + BE NBT become real
            // world content the vanilla capture sees (the documented Create capture safe path).
            disassemble(be);
        }
        if (!entries.isEmpty()) {
            outSnapshot.put(KEY_CONTRAPTIONS, entries);
        }
    }

    /**
     * M-7 (v0.1.55): re-assemble the SOURCE controllers disassembled for the snapshot, after
     * {@code fillFromWorld} has read the world — capture is non-destructive (the SPI's "temporarily
     * disassemble" contract). Fail-soft per controller; the captured snapshot is unaffected.
     */
    @Override
    public void onCaptureComplete(final ServerLevel level, final List<AABB> bounds) {
        if (this.captureReassemble.isEmpty()) {
            return;
        }
        final List<SourceController> pending = new ArrayList<>(this.captureReassemble);
        this.captureReassemble.clear();
        if (!CreateReflect.available() || level == null) {
            return;
        }
        for (final SourceController src : pending) {
            final BlockEntity be = level.getBlockEntity(src.pos());
            if (be == null || be.isRemoved() || controllerType(be) == null) {
                continue;
            }
            restoreSpeed(be, src.speed());
            triggerAssembly(be, src.type());
        }
    }

    // ------------------------------------------------------------------
    // Place
    // ------------------------------------------------------------------

    @Override
    public void onPlace(final ServerLevel level, final BlockPos origin, final Rotation rotation, final Mirror mirror,
                        final CompoundTag snapshot, final String mapId) {
        // 13.5 completion: honor the mapmaker's per-kind binding toggle (mirrors VsTransferHook).
        // Absent Enabled flag = enabled — legacy snapshots and fresh captures behave exactly as before.
        if (!CreateReflect.available() || level == null || origin == null
                || !TransferBinding.subTagEnabled(snapshot)) {
            return;
        }
        // 1. Re-assemble captured Create contraptions in bind-time orientation (mirror-unsafe -> skip).
        if (snapshot != null && snapshot.contains(KEY_CONTRAPTIONS, Tag.TAG_LIST)) {
            if (isMirrorUnsafe(mirror)) {
                warnMirrorOnce();
            } else {
                final List<AABB> landmarkHulls = MapgenSavedData.get(level).allLandmarkHulls();
                final ListTag entries = snapshot.getList(KEY_CONTRAPTIONS, Tag.TAG_COMPOUND);
                for (int i = 0; i < entries.size(); i++) {
                    final CompoundTag entry = entries.getCompound(i);
                    final BlockPos rel = new BlockPos(entry.getInt(KEY_REL_X), entry.getInt(KEY_REL_Y), entry.getInt(KEY_REL_Z));
                    final BlockPos world = origin.offset(com.physmod.mapgen.MapgenTransform.transformBlockPos(rel, rotation, mirror));
                    if (TemplatePlacer.insideLandmarkHull(world, landmarkHulls) || !level.isLoaded(world)) {
                        continue;
                    }
                    final BlockEntity be = level.getBlockEntity(world);
                    if (be == null || controllerType(be) == null) {
                        continue;
                    }
                    // v0.1.55 LOW: apply the captured kinetic BE NBT (speed/source/network metadata)
                    // instead of leaving it write-only; the explicit speed restore + assembly follow.
                    final CompoundTag kinetic = entry.getCompound(KEY_KINETIC);
                    if (!kinetic.isEmpty()) {
                        be.load(kinetic);
                    }
                    restoreSpeed(be, entry.getFloat(KEY_SPEED));
                    triggerAssembly(be, entry.getString(KEY_TYPE));
                }
            }
        }
        // 2. Guarded Create elevator auto-bind for create_elevator_shaft chains (coalesced, tick-spread).
        if (PhysModServerConfig.isMapgenCreateElevators() && hasCreateShaftNodes(level, mapId)) {
            enqueueElevatorBind(level, mapId, List.of());
        }
    }

    // ------------------------------------------------------------------
    // Clear
    // ------------------------------------------------------------------

    @Override
    public void onClear(final ServerLevel level, final List<AABB> clearedHulls, final String mapId) {
        if (!CreateReflect.available() || level == null || clearedHulls == null || clearedHulls.isEmpty()) {
            return;
        }
        TemplatePlacer.enqueueTransferJob(new CreateClearJob(level, new ArrayList<>(clearedHulls), mapId));
    }

    // ------------------------------------------------------------------
    // Create elevator auto-bind entry (coalesced per dimension+map)
    // ------------------------------------------------------------------

    /**
     * Queues the tick-spread Create elevator (re)bind job for {@code mapId}. {@code clearedShaftHulls}
     * are hulls of just-cleared create shaft nodes whose fixtures must be removed first (regen). Returns
     * false when there is nothing to do. Coalesces while a job is still queued (mirrors the native path).
     */
    public static boolean enqueueElevatorBind(final ServerLevel level, final String mapId, final List<AABB> clearedShaftHulls) {
        if (!CreateReflect.available() || level == null || level.isClientSide()
                || !PhysModServerConfig.isMapgenCreateElevators()) {
            return false;
        }
        final String key = level.dimension().location() + "|" + mapId;
        final CreateElevatorAssembler.CreateElevatorJob pending = PENDING_ELEVATOR.get(key);
        if (pending != null) {
            pending.mergeCleared(clearedShaftHulls);
            return true;
        }
        final CreateElevatorAssembler.CreateElevatorJob job =
                CreateElevatorAssembler.CreateElevatorJob.prepare(level, mapId, clearedShaftHulls, key);
        if (job == null) {
            return false;
        }
        PENDING_ELEVATOR.put(key, job);
        TemplatePlacer.enqueueTransferJob(job);
        return true;
    }

    /**
     * Releases the coalescing key ONLY while {@code job} still owns it (C-3/M-2, v0.1.55). An
     * unconditional remove let a predecessor's finish evict a successor's key (duplicate bind jobs)
     * and let a discarded job leak its ServerLevel reference forever (permanently dead bind slot).
     */
    static void releasePending(final String key, final CreateElevatorAssembler.CreateElevatorJob job) {
        PENDING_ELEVATOR.remove(key, job);
    }

    /**
     * C-3 (v0.1.55): drops ALL pending coalescing keys + the session bind-fixture registry. Called on
     * server start/stop ({@code MapgenEvents}) — queued jobs are discarded there without finish(), so
     * their keys must be released here or the dimension+map slot stays occupied forever. This class
     * imports no Create types, so the call is safe without Create.
     */
    public static void resetPending() {
        PENDING_ELEVATOR.clear();
        CreateElevatorAssembler.resetBindFixtures();
    }

    /** Cheap live-registry scan: does this map have any placed create_elevator_shaft node? */
    private static boolean hasCreateShaftNodes(final ServerLevel level, final String mapId) {
        for (final PlacedNode node : MapgenSavedData.get(level).placedNodes(mapId)) {
            if (node.createElevatorShaft) {
                return true;
            }
        }
        return false;
    }

    // ------------------------------------------------------------------
    // Reflection helpers (all fail-once via CreateReflect; guarded invocations)
    // ------------------------------------------------------------------

    /** Create controller type of a BE, or null when it is not a Create kinetic controller. */
    @Nullable
    static String controllerType(final BlockEntity be) {
        if (be == null) {
            return null;
        }
        final Class<?> ep = CreateReflect.classFor(C_ELEVATOR_PULLEY);
        if (ep != null && ep.isInstance(be)) {
            return "elevator_pulley";
        }
        final Class<?> p = CreateReflect.classFor(C_PULLEY);
        if (p != null && p.isInstance(be)) {
            return "pulley";
        }
        final Class<?> b = CreateReflect.classFor(C_BEARING);
        if (b != null && b.isInstance(be)) {
            return "bearing";
        }
        final Class<?> g = CreateReflect.classFor(C_GANTRY);
        if (g != null && g.isInstance(be)) {
            return "gantry";
        }
        return null;
    }

    static float speedOf(final BlockEntity be) {
        final Class<?> kinetic = CreateReflect.classFor(C_KINETIC);
        final MethodHandle get = CreateReflect.method(kinetic, "getSpeed", float.class);
        if (get == null) {
            return 0.0f;
        }
        try {
            return (float) get.invoke(be);
        } catch (final Throwable t) {
            return 0.0f;
        }
    }

    static void restoreSpeed(final BlockEntity be, final float speed) {
        final Class<?> kinetic = CreateReflect.classFor(C_KINETIC);
        final MethodHandle set = CreateReflect.method(kinetic, "setSpeed", void.class, float.class);
        if (set == null) {
            return;
        }
        try {
            set.invoke(be, speed);
        } catch (final Throwable ignored) {
            // fail-soft: a missing speed setter never aborts the transfer
        }
    }

    /** Public disassemble() on bearing/pulley/elevator_pulley; gantry has none (skipped). */
    static void disassemble(final BlockEntity be) {
        final MethodHandle dis = CreateReflect.method(be.getClass(), "disassemble", void.class);
        if (dis == null) {
            return;
        }
        try {
            dis.invoke(be);
        } catch (final Throwable t) {
            PhysMod.LOGGER.debug("[Create] disassemble skipped at {}: {}", be.getBlockPos().toShortString(), t.toString());
        }
    }

    /**
     * True when the controller currently holds an assembled contraption entity, via the public
     * getters verified against 0.5.1.f: bearing {@code getMovedContraption()}, pulley/elevator_pulley
     * {@code getAttachedContraption()}. Fail-soft false when a handle is unavailable. Used to (a) record
     * only genuinely-assembled sources for the post-capture re-assembly (M-7 — a static source bearing
     * must not be assembled by capturing it) and (b) skip duplicate assembly triggers (M-2).
     */
    static boolean wasAssembled(final BlockEntity be, final String type) {
        if (be == null) {
            return false;
        }
        final boolean bearing = "bearing".equals(type);
        final Class<?> entityClass = CreateReflect.classFor(bearing
                ? "com.simibubi.create.content.contraptions.ControlledContraptionEntity"
                : "com.simibubi.create.content.contraptions.AbstractContraptionEntity");
        if (entityClass == null) {
            return false;
        }
        final MethodHandle get = CreateReflect.method(be.getClass(),
                bearing ? "getMovedContraption" : "getAttachedContraption", entityClass);
        if (get == null) {
            return false;
        }
        try {
            return get.invoke(be) != null;
        } catch (final Throwable t) {
            return false;
        }
    }

    /** Re-assemble in bind-time orientation: bearing.assemble / gantry.queueAssembly / pulley speed+assemble. */
    static void triggerAssembly(final BlockEntity be, final String type) {
        try {
            if ("bearing".equals(type)) {
                invokeVoid(be, "assemble");
            } else if ("gantry".equals(type)) {
                invokeVoid(be, "queueAssembly");
            } else {
                // pulley / elevator_pulley: ensure non-zero speed then assemble (protected -> unreflect).
                if (speedOf(be) == 0.0f) {
                    restoreSpeed(be, DEFAULT_PULLEY_SPEED);
                }
                final Class<?> linear = CreateReflect.classFor(C_LINEAR);
                final MethodHandle flag = CreateReflect.setter(linear, "assembleNextTick", boolean.class);
                if (flag != null) {
                    flag.invoke(be, true);
                }
                invokeVoid(be, "assemble");
            }
        } catch (final Throwable t) {
            PhysMod.LOGGER.debug("[Create] re-assembly skipped at {}: {}", be.getBlockPos().toShortString(), t.toString());
        }
    }

    private static void invokeVoid(final BlockEntity be, final String method) throws Throwable {
        final MethodHandle mh = CreateReflect.method(be.getClass(), method, void.class);
        if (mh != null) {
            mh.invoke(be);
        }
    }

    private static void warnMirrorOnce() {
        if (!mirrorWarned) {
            mirrorWarned = true;
            PhysMod.LOGGER.warn(net.minecraft.network.chat.Component
                    .translatable("command.frontmine.mapgen.create_elevator.skipped_mirror").getString());
        }
    }

    /** M-1 (v0.1.55): one-time gantry-exclusion warning (never spams). */
    private static void warnGantryOnce() {
        if (!gantryWarned) {
            gantryWarned = true;
            PhysMod.LOGGER.warn(net.minecraft.network.chat.Component
                    .translatable("command.frontmine.mapgen.create_elevator.skipped_gantry").getString());
        }
    }

    /** Chunks whose XZ footprint intersects any bounds box (loaded only; capture enforces region-loaded). */
    static List<LevelChunk> chunksIn(final ServerLevel level, final List<AABB> bounds) {
        final Map<Long, LevelChunk> seen = new HashMap<>();
        for (final AABB b : bounds) {
            final int minCx = ((int) Math.floor(b.minX)) >> 4, maxCx = ((int) Math.floor(b.maxX)) >> 4;
            final int minCz = ((int) Math.floor(b.minZ)) >> 4, maxCz = ((int) Math.floor(b.maxZ)) >> 4;
            for (int cx = minCx; cx <= maxCx; cx++) {
                for (int cz = minCz; cz <= maxCz; cz++) {
                    final LevelChunk chunk = level.getChunkSource().getChunkNow(cx, cz);
                    if (chunk != null) {
                        seen.put(chunk.getPos().toLong(), chunk);
                    }
                }
            }
        }
        return new ArrayList<>(seen.values());
    }

    // ------------------------------------------------------------------
    // Clear job (tick-spread Create fixture removal in cleared hulls)
    // ------------------------------------------------------------------

    /**
     * Budgeted removal of Create fixtures inside the cleared hulls: disassemble kinetic controllers
     * (so their contraption entities are discarded) then remove the controller / elevator fixture blocks.
     * Landmark-protected positions are skipped; pauses on unloaded chunks. Server-thread only.
     */
    static final class CreateClearJob implements TransferJob {
        private final ServerLevel level;
        private final List<AABB> hulls;
        private final String mapId;
        private final List<BlockPos> targets = new ArrayList<>();
        private final Set<ChunkPos> ticketed = new HashSet<>();
        private final long ticketKey = NEXT_CLEAR_KEY.getAndIncrement();
        private int index;
        private boolean derived;
        private boolean done;

        CreateClearJob(final ServerLevel level, final List<AABB> hulls, final String mapId) {
            this.level = level;
            this.hulls = hulls;
            this.mapId = mapId;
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
                return; // too large to force-load; rely on pause-on-unloaded
            }
            for (final ChunkPos cp : chunks) {
                this.level.getChunkSource().addRegionTicket(CLEAR_TICKET, cp, 0, this.ticketKey);
                this.ticketed.add(cp);
            }
        }

        @Override
        public void releaseTickets() {
            for (final ChunkPos cp : this.ticketed) {
                this.level.getChunkSource().removeRegionTicket(CLEAR_TICKET, cp, 0, this.ticketKey);
            }
            this.ticketed.clear();
        }

        @Override
        public int process(final int budget) {
            if (!this.derived) {
                this.derived = true;
                deriveTargets();
            }
            int remaining = budget;
            final List<AABB> landmarkHulls = MapgenSavedData.get(this.level).allLandmarkHulls();
            while (remaining > 0 && this.index < this.targets.size()) {
                final BlockPos p = this.targets.get(this.index);
                if (!this.level.isLoaded(p)) {
                    return remaining; // paused until loaded
                }
                if (!TemplatePlacer.insideLandmarkHull(p, landmarkHulls)) {
                    final BlockEntity be = this.level.getBlockEntity(p);
                    if (be != null && controllerType(be) != null) {
                        disassemble(be);
                    }
                    if (!this.level.getBlockState(p).isAir()) {
                        this.level.setBlock(p, Blocks.AIR.defaultBlockState(), Block.UPDATE_ALL);
                        remaining--;
                    }
                    // M-3 (v0.1.55): stop tracking bind-placed fixtures that were actually cleared.
                    CreateElevatorAssembler.dropFixture(this.level, this.mapId, p);
                }
                this.index++;
            }
            if (this.index >= this.targets.size()) {
                this.done = true;
            }
            return remaining;
        }

        /**
         * Collect Create controller + elevator fixture positions inside the hulls by scanning chunk block
         * entities (every Create fixture has a BE), NOT a full volume scan — deterministic chunk order,
         * no per-block heap churn. elevator_pulley is already a kinetic controller; elevator_contact,
         * contraption_controls and the cabin redstone_contact (M-3, v0.1.55) are matched by their
         * registered block. The bind-placed SMOOTH_STONE platform cells (no BE) come from the
         * bind-fixture registry (M-3).
         */
        private void deriveTargets() {
            final Block contact = CreateReflect.createBlock("elevator_contact");
            final Block controls = CreateReflect.createBlock("contraption_controls");
            final Block redstoneContact = CreateReflect.createBlock("redstone_contact");
            final Map<Long, BlockPos> seen = new java.util.LinkedHashMap<>();
            for (final LevelChunk chunk : chunksIn(this.level, this.hulls)) {
                for (final BlockEntity be : chunk.getBlockEntities().values()) {
                    final BlockPos p = be.getBlockPos();
                    if (!inBounds(this.hulls, p)) {
                        continue;
                    }
                    final boolean fixture = controllerType(be) != null
                            || (contact != null && be.getBlockState().is(contact))
                            || (controls != null && be.getBlockState().is(controls))
                            || (redstoneContact != null && be.getBlockState().is(redstoneContact));
                    if (fixture) {
                        seen.put(p.asLong(), p);
                    }
                }
            }
            // M-3: bind-placed platform cells (no BE — invisible to the scan above).
            for (final BlockPos p : CreateElevatorAssembler.fixturesIn(this.level, this.mapId, this.hulls)) {
                seen.put(p.asLong(), p);
            }
            this.targets.addAll(seen.values());
        }

        @Override
        public boolean isDone() {
            return this.done;
        }

        @Override
        public void finish() {
            releaseTickets();
        }
    }
}
