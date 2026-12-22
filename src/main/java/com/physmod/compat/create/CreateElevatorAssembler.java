package com.physmod.compat.create;

import com.physmod.PhysMod;
import com.physmod.elevator.ElevatorLogic;
import com.physmod.mapgen.data.MapgenSavedData;
import com.physmod.mapgen.data.TemplateLibrary;
import com.physmod.mapgen.gen.ConnectorMatcher;
import com.physmod.mapgen.gen.MapPlanner;
import com.physmod.mapgen.model.MapTemplate;
import com.physmod.mapgen.model.PlacedNode;
import com.physmod.mapgen.model.TemplateConnector;
import com.physmod.mapgen.place.TemplatePlacer;
import com.physmod.mapgen.transfer.TransferJob;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.TicketType;
import net.minecraft.util.Mth;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LevelAccessor;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.phys.AABB;
import org.jetbrains.annotations.Nullable;

import java.lang.invoke.MethodHandle;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Guarded Create 0.5.1 elevator assembler for {@code create_elevator_shaft} template chains
 * (13.5 PART L2-2). Active only when {@link CreateReflect#available()} AND
 * {@code [mapgen] createElevators} is true; otherwise the chain stays a <b>static shaft</b> — the
 * native FrontMine auto-bind only targets {@code elevator_shaft}, never {@code create_elevator_shaft}
 * (graceful skip, no native fallback). Imports <b>no Create types</b> — every Create interaction is
 * fail-once reflection via {@link CreateReflect}.
 *
 * <p>Assembly (bind-time orientation, axis-aligned shafts): place an {@code elevator_pulley} at the shaft
 * top with a horizontal FACING + a non-zero rotation speed, build an axis-aligned cabin at the anchor
 * below the pulley carrying <b>exactly one</b> horizontal {@code redstone_contact} facing the column
 * (the ElevatorContraption requirement), assemble the pulley, place an {@code elevator_contact} at each
 * derived floor, then register the {@code ElevatorColumn} (gatherAll / setActive / target / markDirty).
 * Floors reuse {@link ElevatorLogic#deriveFloors} semantics. Mirror is never applied to Create mechanisms
 * ({@link CreateTransferHook#isMirrorUnsafe}). Regen restore = disassemble → static re-place → re-assemble.
 *
 * <p>v0.1.55 C-1: {@code create:elevator_contact} and {@code create:redstone_contact} extend vanilla
 * {@code DirectionalBlock} (6-dir {@code BlockStateProperties.FACING}), NOT {@code HorizontalDirectionalBlock}
 * — {@link #withContactFacing} selects the property the state actually carries (the pulley keeps
 * HORIZONTAL_FACING). v0.1.55 H-3: unloaded chunks PAUSE the job; landmark-protected positions SKIP
 * (plan advances) — the shared queue never stalls head-of-line. v0.1.55 M-2: cabin/contact steps are
 * skipped while the column is already active/assembled (idempotent re-bind, no orphan platform).
 *
 * <p>The pure helpers ({@link #groupCreateStacks}, {@link #isCreateShaftTemplate}, floor derivation,
 * {@link #withContactFacing}) are headless-testable; the reflection assembly steps are validated against
 * the 0.5.1 API surface and guarded so a missing/changed member skips gracefully rather than crashing a
 * dedicated server.
 */
public final class CreateElevatorAssembler {

    /** Create elevator BE / column classes (verified packages; reached only via reflection). */
    static final String C_ELEVATOR_COLUMN = "com.simibubi.create.content.contraptions.elevator.ElevatorColumn";
    static final String C_COLUMN_COORDS = "com.simibubi.create.content.contraptions.elevator.ElevatorColumn$ColumnCoords";

    /** Unique per-job force-load ticket key (total-order comparator; never merges with place/clear tickets). */
    private static final TicketType<Long> CREATE_TICKET = TicketType.create("frontmine_create_elevator", Long::compare, 0);
    private static final AtomicLong NEXT_TICKET_KEY = new AtomicLong();
    private static final int MAX_FORCE_CHUNKS = 1024;

    private CreateElevatorAssembler() {
    }

    // ------------------------------------------------------------------
    // Pure helpers (headless-testable; no Create / Level access)
    // ------------------------------------------------------------------

    /** True when the template carries a {@code create_elevator_shaft} connector (shaft, not native subtype). */
    public static boolean isCreateShaftTemplate(@Nullable final MapTemplate tpl) {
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

    /**
     * Groups placed {@code create_elevator_shaft} nodes into vertical column stacks (deterministic:
     * registry order preserved, columns in first-seen order). Mirrors {@link ElevatorLogic#groupShaftStacks}
     * but filters the Create subtype. Nodes whose template is missing or non-Create-shaft are ignored.
     */
    public static Map<ElevatorLogic.Column, List<PlacedNode>> groupCreateStacks(final List<PlacedNode> nodes,
                                                                                final Map<String, MapTemplate> templates) {
        final Map<ElevatorLogic.Column, List<PlacedNode>> stacks = new LinkedHashMap<>();
        if (nodes == null) {
            return stacks;
        }
        for (final PlacedNode node : nodes) {
            final MapTemplate tpl = templates.get(node.templateId);
            if (!isCreateShaftTemplate(tpl)) {
                continue;
            }
            final ElevatorLogic.Column column = ElevatorLogic.Column.ofHull(node.hull());
            stacks.computeIfAbsent(column, k -> new ArrayList<>()).add(node);
        }
        return stacks;
    }

    /** Floor derivation for a Create shaft stack — reuses the canonical native semantics verbatim. */
    public static List<Integer> deriveFloors(final List<PlacedNode> stack, final Map<String, MapTemplate> templates) {
        return ElevatorLogic.deriveFloors(stack, templates);
    }

    /**
     * C-1 (v0.1.55 audit): sets the contact facing using the property the state ACTUALLY carries.
     * {@code create:elevator_contact} / {@code create:redstone_contact} extend vanilla
     * {@code DirectionalBlock} → 6-dir {@link BlockStateProperties#FACING}; a
     * {@code setValue(HORIZONTAL_FACING, ...)} on them throws {@link IllegalArgumentException} and used
     * to crash the server tick (the placer pump had no job-level catch). The pulley keeps
     * HORIZONTAL_FACING. Horizontal values only (axis != Y); a state with neither property — or a
     * vertical/null side — is returned unchanged. Pure + headless-testable (vanilla piston/furnace
     * states stand in for the Create contacts).
     */
    public static BlockState withContactFacing(final BlockState state, final Direction side) {
        if (state == null || side == null || side.getAxis() == Direction.Axis.Y) {
            return state;
        }
        if (state.hasProperty(BlockStateProperties.FACING)) {
            return state.setValue(BlockStateProperties.FACING, side);
        }
        if (state.hasProperty(BlockStateProperties.HORIZONTAL_FACING)) {
            return state.setValue(BlockStateProperties.HORIZONTAL_FACING, side);
        }
        return state;
    }

    // ------------------------------------------------------------------
    // Bind-placed fixture registry (v0.1.55 M-3)
    // ------------------------------------------------------------------

    /**
     * M-3: positions of bind-placed fixtures that are NOT template positions (the SMOOTH_STONE cabin
     * platform cells + the cabin redstone_contact), keyed by dimension|map. Clear/regen removals union
     * these so a moved/removed column never orphans its platform. Session-scoped (reset on server
     * start/stop via {@link CreateTransferHook#resetPending()}); the cabin redstone_contact is ALSO
     * matched by its block entity in the BE scan, so it survives a restart even without the registry.
     */
    private static final Map<String, Set<BlockPos>> BIND_FIXTURES = new HashMap<>();

    private static String fixtureKey(final ServerLevel level, final String mapId) {
        return level.dimension().location() + "|" + mapId;
    }

    /** Tracks bind-placed fixture positions (platform cells + cabin contact) for later clear/regen. */
    static void trackFixtures(final ServerLevel level, final String mapId, final java.util.Collection<BlockPos> positions) {
        if (positions.isEmpty()) {
            return;
        }
        BIND_FIXTURES.computeIfAbsent(fixtureKey(level, mapId), k -> new HashSet<>()).addAll(positions);
    }

    /** Tracked fixture positions inside any of the hulls (block-center containment; deterministic order). */
    static List<BlockPos> fixturesIn(final ServerLevel level, final String mapId, final List<AABB> hulls) {
        final Set<BlockPos> tracked = BIND_FIXTURES.get(fixtureKey(level, mapId));
        if (tracked == null || tracked.isEmpty()) {
            return new ArrayList<>();
        }
        final List<BlockPos> out = new ArrayList<>();
        for (final BlockPos p : tracked) {
            if (CreateTransferHook.inBounds(hulls, p)) {
                out.add(p);
            }
        }
        out.sort(java.util.Comparator.comparingLong(BlockPos::asLong));
        return out;
    }

    /** Drops one tracked fixture position (called when the position was actually cleared). */
    static void dropFixture(final ServerLevel level, final String mapId, final BlockPos pos) {
        final Set<BlockPos> tracked = BIND_FIXTURES.get(fixtureKey(level, mapId));
        if (tracked != null) {
            tracked.remove(pos);
        }
    }

    /** Clears the session fixture registry (server start/stop — world switch). */
    public static void resetBindFixtures() {
        BIND_FIXTURES.clear();
    }

    // ------------------------------------------------------------------
    // Tick-spread (re)bind job
    // ------------------------------------------------------------------

    /** One derived Create elevator binding ready to apply (budgeted sub-steps). */
    static final class CreateStackPlan {
        final ElevatorLogic.Column column;
        final List<Integer> floors;
        final Direction side;
        final BlockPos pulleyPos;
        final BlockPos cabinAnchor;
        final List<BlockPos> floorContacts;
        int step;
        boolean skipped;

        CreateStackPlan(final ElevatorLogic.Column column, final List<Integer> floors, final Direction side,
                        final BlockPos pulleyPos, final BlockPos cabinAnchor, final List<BlockPos> floorContacts) {
            this.column = column;
            this.floors = floors;
            this.side = side;
            this.pulleyPos = pulleyPos;
            this.cabinAnchor = cabinAnchor;
            this.floorContacts = floorContacts;
        }

        int totalSteps() {
            return 3 + this.floorContacts.size() + 1; // pulley, cabin, assemble, contacts..., column
        }
    }

    /**
     * Budgeted Create elevator (re)bind work unit on the shared placer queue. Derives plans lazily from the
     * LIVE registry on the first process tick (so a coalesced job sees the latest placements), removes
     * fixtures of cleared shafts first (regen), then applies each plan step-by-step. Own unique force-load
     * ticket key. H-3 (v0.1.55): unloaded chunks PAUSE; landmark-protected positions SKIP (the plan
     * advances — the shared queue never stalls). Server-thread only.
     */
    public static final class CreateElevatorJob implements TransferJob {
        private final ServerLevel level;
        private final String mapId;
        private final String pendingKey;
        private final List<AABB> clearedHulls;
        private final List<AABB> ticketHulls;
        private final Map<String, MapTemplate> tplCache = new HashMap<>();
        private final Set<ChunkPos> ticketed = new HashSet<>();
        private final long ticketKey = NEXT_TICKET_KEY.getAndIncrement();
        @Nullable
        private List<CreateStackPlan> plans;
        @Nullable
        private List<BlockPos> removals;
        private int removeIndex;
        private int planIndex;
        private boolean started;
        private boolean done;

        private CreateElevatorJob(final ServerLevel level, final String mapId, final String pendingKey,
                                  final List<AABB> clearedHulls, final List<AABB> ticketHulls) {
            this.level = level;
            this.mapId = mapId;
            this.pendingKey = pendingKey;
            this.clearedHulls = clearedHulls;
            this.ticketHulls = ticketHulls;
        }

        /** Snapshot at enqueue; null when there is nothing to do (no create shaft nodes, no cleared hulls). */
        @Nullable
        public static CreateElevatorJob prepare(final ServerLevel level, final String mapId,
                                                final List<AABB> clearedShaftHulls, final String pendingKey) {
            final MapgenSavedData data = MapgenSavedData.get(level);
            boolean hasShaftNodes = false;
            final List<AABB> hulls = new ArrayList<>(clearedShaftHulls);
            for (final PlacedNode node : data.placedNodes(mapId)) {
                if (node.createElevatorShaft) {
                    hasShaftNodes = true;
                    hulls.add(node.hull());
                }
            }
            if (!hasShaftNodes && clearedShaftHulls.isEmpty()) {
                return null;
            }
            return new CreateElevatorJob(level, mapId, pendingKey, new ArrayList<>(clearedShaftHulls), hulls);
        }

        /** Coalesced enqueue: union additional cleared hulls so successive regens never orphan fixtures. */
        public void mergeCleared(final List<AABB> moreHulls) {
            if (moreHulls == null || moreHulls.isEmpty()) {
                return;
            }
            this.clearedHulls.addAll(moreHulls);
            this.ticketHulls.addAll(moreHulls);
        }

        @Override
        public void acquireTickets() {
            final Set<ChunkPos> chunks = new HashSet<>();
            for (final AABB hull : this.ticketHulls) {
                chunks.addAll(chunksOf(hull));
            }
            if (chunks.size() > MAX_FORCE_CHUNKS) {
                return;
            }
            for (final ChunkPos cp : chunks) {
                this.level.getChunkSource().addRegionTicket(CREATE_TICKET, cp, 0, this.ticketKey);
                this.ticketed.add(cp);
            }
        }

        @Override
        public void releaseTickets() {
            for (final ChunkPos cp : this.ticketed) {
                this.level.getChunkSource().removeRegionTicket(CREATE_TICKET, cp, 0, this.ticketKey);
            }
            this.ticketed.clear();
        }

        @Override
        public int process(final int budget) {
            if (!this.started) {
                this.started = true;
                // C-3/M-2 (v0.1.55): ownership-flagged release — never evict a successor's key.
                CreateTransferHook.releasePending(this.pendingKey, this);
                this.plans = derivePlans();
                this.removals = deriveRemovals();
                ticketPlanFootprint();
            }
            int remaining = budget;
            final List<AABB> landmarkHulls = MapgenSavedData.get(this.level).allLandmarkHulls();
            // Phase 1: remove fixtures of cleared shafts (regen) — budgeted, pause-on-unloaded.
            while (remaining > 0 && this.removeIndex < this.removals.size()) {
                final BlockPos p = this.removals.get(this.removeIndex);
                if (!this.level.isLoaded(p)) {
                    return remaining;
                }
                if (!TemplatePlacer.insideLandmarkHull(p, landmarkHulls)) {
                    final BlockEntity be = this.level.getBlockEntity(p);
                    if (be != null && CreateTransferHook.controllerType(be) != null) {
                        CreateTransferHook.disassemble(be);
                    }
                    if (!this.level.getBlockState(p).isAir()) {
                        this.level.setBlock(p, Blocks.AIR.defaultBlockState(), Block.UPDATE_ALL);
                        remaining--;
                    }
                    // M-3: the bind-placed fixture at this position is gone — stop tracking it.
                    dropFixture(this.level, this.mapId, p);
                }
                this.removeIndex++;
            }
            if (this.removeIndex < this.removals.size()) {
                return remaining;
            }
            // Phase 2: apply plans step-by-step.
            while (remaining > 0 && this.planIndex < this.plans.size()) {
                final CreateStackPlan plan = this.plans.get(this.planIndex);
                if (plan.skipped) {
                    this.planIndex++;
                    continue;
                }
                final int before = remaining;
                remaining = processPlan(plan, remaining, landmarkHulls);
                if (plan.skipped || plan.step >= plan.totalSteps()) {
                    this.planIndex++;
                } else if (remaining == before) {
                    return remaining; // paused on an unloaded chunk
                }
            }
            if (this.planIndex >= this.plans.size()) {
                this.done = true;
            }
            return remaining;
        }

        /**
         * Advances one plan by budgeted steps; idempotent per step. Returns remaining budget.
         *
         * <p>H-3 (v0.1.55): unloaded chunk → PAUSE (return budget unchanged, step stays); landmark
         * protection → SKIP (pulley/cabin: {@code plan.skipped=true}; a single floor contact: advance
         * past it) — mirrors the native {@code ElevatorWork.processPlan} semantics so a protected
         * column never stalls the shared queue head-of-line.
         *
         * <p>M-2 (v0.1.55): while the column is already active/assembled, the cabin + floor-contact
         * steps are skipped (re-placing the platform into the assembled cabin's air orphans it, and
         * overwriting the base elevator_contact with the cabin redstone_contact creates a
         * column_conflict). The pulley placement and assembly trigger are idempotent too.
         */
        private int processPlan(final CreateStackPlan plan, int budget, final List<AABB> landmarkHulls) {
            while (budget > 0 && plan.step < plan.totalSteps()) {
                final int step = plan.step;
                if (step == 0) {
                    if (!this.level.isLoaded(plan.pulleyPos)) {
                        return budget; // paused until loaded
                    }
                    if (TemplatePlacer.insideLandmarkHull(plan.pulleyPos, landmarkHulls)) {
                        plan.skipped = true; // landmark: advance, never pause
                        return budget;
                    }
                    final BlockState pulley = CreateReflect.createBlockState("elevator_pulley");
                    if (pulley == null) {
                        plan.skipped = true; // Create blocks absent — graceful skip
                        return budget;
                    }
                    // Idempotent: keep an existing pulley (and its live BE speed/assembly state).
                    if (!this.level.getBlockState(plan.pulleyPos).is(pulley.getBlock())) {
                        // The pulley is a HorizontalKineticBlock — HORIZONTAL_FACING is correct here.
                        final BlockState placed = pulley.hasProperty(BlockStateProperties.HORIZONTAL_FACING)
                                ? pulley.setValue(BlockStateProperties.HORIZONTAL_FACING, plan.side) : pulley;
                        this.level.setBlock(plan.pulleyPos, placed, Block.UPDATE_ALL);
                        final BlockEntity be = this.level.getBlockEntity(plan.pulleyPos);
                        if (be != null) {
                            CreateTransferHook.restoreSpeed(be, CreateTransferHook.DEFAULT_PULLEY_SPEED);
                        }
                        budget--;
                    }
                } else if (step == 1) {
                    if (!this.level.isLoaded(plan.cabinAnchor)) {
                        return budget; // paused until loaded
                    }
                    if (TemplatePlacer.insideLandmarkHull(plan.cabinAnchor, landmarkHulls)) {
                        plan.skipped = true; // landmark: advance, never pause
                        return budget;
                    }
                    if (!columnActive(plan)) {
                        buildCabin(plan, landmarkHulls);
                        budget--;
                    }
                } else if (step == 2) {
                    final BlockEntity be = this.level.getBlockEntity(plan.pulleyPos);
                    // Idempotent: never re-trigger assembly on an already-assembled pulley.
                    if (be != null && !CreateTransferHook.wasAssembled(be, "elevator_pulley")) {
                        CreateTransferHook.triggerAssembly(be, "elevator_pulley");
                    }
                } else if (step < 3 + plan.floorContacts.size()) {
                    final BlockPos contact = plan.floorContacts.get(step - 3);
                    if (!this.level.isLoaded(contact)) {
                        return budget; // paused until loaded
                    }
                    // Landmark-protected (or already-active column): skip THIS contact, keep the plan.
                    if (!TemplatePlacer.insideLandmarkHull(contact, landmarkHulls) && !columnActive(plan)) {
                        final BlockState cs = CreateReflect.createBlockState("elevator_contact");
                        // Idempotent: an existing elevator_contact keeps its state.
                        if (cs != null && !this.level.getBlockState(contact).is(cs.getBlock())) {
                            // C-1: elevator_contact is a 6-dir DirectionalBlock — FACING, not HORIZONTAL_FACING.
                            this.level.setBlock(contact, withContactFacing(cs, plan.side), Block.UPDATE_ALL);
                            budget--;
                        }
                    }
                } else {
                    registerColumn(plan);
                }
                plan.step++;
            }
            return budget;
        }

        /**
         * M-2 (v0.1.55): true when the column is already assembled/active — the pulley holds its
         * contraption entity, or the registered {@code ElevatorColumn} reports active. Fail-soft:
         * any missing reflection handle reads as "not active" (the idempotent placement guards still
         * prevent duplicate blocks).
         */
        private boolean columnActive(final CreateStackPlan plan) {
            final BlockEntity be = this.level.getBlockEntity(plan.pulleyPos);
            if (be != null && CreateTransferHook.wasAssembled(be, "elevator_pulley")) {
                return true;
            }
            final Class<?> colClass = CreateReflect.classFor(C_ELEVATOR_COLUMN);
            final Class<?> coordsClass = CreateReflect.classFor(C_COLUMN_COORDS);
            final MethodHandle ctor = CreateReflect.ctor(coordsClass, int.class, int.class, Direction.class);
            final MethodHandle get = CreateReflect.staticMethod(colClass, "get", colClass,
                    LevelAccessor.class, coordsClass);
            if (ctor == null || get == null) {
                return false;
            }
            try {
                final Object coords = ctor.invoke(Mth.floor(plan.column.centerX()), Mth.floor(plan.column.centerZ()), plan.side);
                final Object column = get.invoke(this.level, coords);
                if (column == null) {
                    return false;
                }
                final MethodHandle isActive = CreateReflect.method(colClass, "isActive", boolean.class);
                return isActive != null && (boolean) isActive.invoke(column);
            } catch (final Throwable t) {
                return false;
            }
        }

        /**
         * Axis-aligned cabin at the anchor: a solid platform spanning the column interior one block below
         * the base floor feet level, plus EXACTLY ONE horizontal redstone_contact on the column side facing
         * the column (the ElevatorContraption capture requirement).
         *
         * <p>H-3: every platform cell + the cabin contact is landmark-masked. M-2: platform cells are
         * placed only into air (an existing smooth-stone platform of the same column is reused), and the
         * cabin contact NEVER overwrites an existing elevator_contact (the base floor contact lives at
         * the same position — overwriting it orphaned the platform via column_conflict). M-3: the
         * platform cells + cabin contact are tracked in the bind-fixture registry for clear/regen.
         */
        private void buildCabin(final CreateStackPlan plan, final List<AABB> landmarkHulls) {
            final int y = plan.cabinAnchor.getY();
            final List<BlockPos> platform = new ArrayList<>();
            for (int x = plan.column.minX(); x < plan.column.minX() + plan.column.sizeX(); x++) {
                for (int z = plan.column.minZ(); z < plan.column.minZ() + plan.column.sizeZ(); z++) {
                    final BlockPos p = new BlockPos(x, y, z);
                    if (TemplatePlacer.insideLandmarkHull(p, landmarkHulls) || !this.level.isLoaded(p)) {
                        continue; // landmark place-mask / unloaded cell
                    }
                    final BlockState cur = this.level.getBlockState(p);
                    if (cur.isAir()) {
                        this.level.setBlock(p, Blocks.SMOOTH_STONE.defaultBlockState(), Block.UPDATE_ALL);
                        platform.add(p);
                    } else if (cur.is(Blocks.SMOOTH_STONE)) {
                        platform.add(p); // previous bind's platform — reuse, still tracked
                    }
                    // occupied by other content: leave untouched, not tracked
                }
            }
            // One horizontal redstone_contact at the cabin edge facing the column side.
            final BlockPos contactPos = cabinContactPos(plan);
            if (!TemplatePlacer.insideLandmarkHull(contactPos, landmarkHulls) && this.level.isLoaded(contactPos)) {
                final BlockState contact = CreateReflect.createBlockState("redstone_contact");
                final BlockState cur = this.level.getBlockState(contactPos);
                if (contact != null && (cur.isAir() || cur.is(contact.getBlock()))) {
                    // C-1: redstone_contact is a 6-dir DirectionalBlock — FACING, not HORIZONTAL_FACING.
                    this.level.setBlock(contactPos, withContactFacing(contact, plan.side), Block.UPDATE_ALL);
                    platform.add(contactPos);
                }
            }
            trackFixtures(this.level, this.mapId, platform);
        }

        private BlockPos cabinContactPos(final CreateStackPlan plan) {
            final int cx = Mth.floor(plan.column.centerX());
            final int cz = Mth.floor(plan.column.centerZ());
            final int y = plan.cabinAnchor.getY() + 1;
            return new BlockPos(cx, y, cz).relative(plan.side);
        }

        /** Register the ElevatorColumn: getOrCreate(coords) → gatherAll → setActive(true) → target(base) → markDirty. */
        private void registerColumn(final CreateStackPlan plan) {
            final Class<?> colClass = CreateReflect.classFor(C_ELEVATOR_COLUMN);
            final Class<?> coordsClass = CreateReflect.classFor(C_COLUMN_COORDS);
            final MethodHandle ctor = CreateReflect.ctor(coordsClass, int.class, int.class, Direction.class);
            final MethodHandle getOrCreate = CreateReflect.staticMethod(colClass, "getOrCreate", colClass,
                    LevelAccessor.class, coordsClass);
            if (ctor == null || getOrCreate == null) {
                return; // fail-once: Create column API unavailable — skip gracefully
            }
            try {
                final int cx = Mth.floor(plan.column.centerX());
                final int cz = Mth.floor(plan.column.centerZ());
                final Object coords = ctor.invoke(cx, cz, plan.side);
                final Object column = getOrCreate.invoke(this.level, coords);
                invokeCol(colClass, column, "gatherAll");
                final MethodHandle setActive = CreateReflect.method(colClass, "setActive", void.class, boolean.class);
                if (setActive != null) {
                    setActive.invoke(column, true);
                }
                final MethodHandle target = CreateReflect.method(colClass, "target", void.class, int.class);
                if (target != null) {
                    target.invoke(column, plan.floors.get(0));
                }
                invokeCol(colClass, column, "markDirty");
            } catch (final Throwable t) {
                PhysMod.LOGGER.debug("[Create] elevator column registration skipped: {}", t.toString());
            }
        }

        private static void invokeCol(final Class<?> colClass, final Object column, final String method) throws Throwable {
            final MethodHandle mh = CreateReflect.method(colClass, method, void.class);
            if (mh != null) {
                mh.invoke(column);
            }
        }

        // ------------------------------------------------------------------
        // Plan / removal derivation (deterministic, live registry)
        // ------------------------------------------------------------------

        private List<CreateStackPlan> derivePlans() {
            final MapgenSavedData data = MapgenSavedData.get(this.level);
            final List<PlacedNode> nodes = data.placedNodes(this.mapId);
            final Map<String, MapTemplate> templates = loadTemplates(nodes);
            final Map<ElevatorLogic.Column, List<PlacedNode>> stacks = groupCreateStacks(nodes, templates);
            final List<AABB> landmarkHulls = data.allLandmarkHulls();
            final List<CreateStackPlan> out = new ArrayList<>();
            for (final Map.Entry<ElevatorLogic.Column, List<PlacedNode>> e : stacks.entrySet()) {
                final ElevatorLogic.Column column = e.getKey();
                final List<Integer> floors = deriveFloors(e.getValue(), templates);
                if (floors.size() < 2) {
                    continue; // not a usable elevator
                }
                final Direction side = deriveSide(e.getValue(), templates);
                double maxY = Double.NEGATIVE_INFINITY;
                for (final PlacedNode n : e.getValue()) {
                    maxY = Math.max(maxY, n.hull().maxY);
                }
                final int cx = Mth.floor(column.centerX());
                final int cz = Mth.floor(column.centerZ());
                final BlockPos pulleyPos = new BlockPos(cx, Mth.floor(maxY), cz);
                if (TemplatePlacer.insideLandmarkHull(pulleyPos, landmarkHulls)) {
                    continue; // landmark protection
                }
                final BlockPos cabinAnchor = new BlockPos(cx, floors.get(0) - 1, cz);
                // H-3 (v0.1.55): pre-filter the cabin anchor — a protected cabin skips the whole plan
                // up front (the per-step landmark check still advances instead of pausing).
                if (TemplatePlacer.insideLandmarkHull(cabinAnchor, landmarkHulls)) {
                    continue;
                }
                final List<BlockPos> contacts = new ArrayList<>();
                for (final int floorY : floors) {
                    final BlockPos contact = new BlockPos(cx, floorY, cz).relative(side);
                    // H-3: landmark-protected floor contacts are pre-filtered (never placed).
                    if (!TemplatePlacer.insideLandmarkHull(contact, landmarkHulls)) {
                        contacts.add(contact);
                    }
                }
                out.add(new CreateStackPlan(column, floors, side, pulleyPos, cabinAnchor, contacts));
            }
            return out;
        }

        /** Column contact side: first docked horizontal exit world direction; deterministic fallback NORTH. */
        private Direction deriveSide(final List<PlacedNode> stack, final Map<String, MapTemplate> templates) {
            for (final PlacedNode node : stack) {
                final MapTemplate tpl = templates.get(node.templateId);
                if (tpl == null) {
                    continue;
                }
                final List<TemplateConnector> conns = tpl.connectors();
                for (int i = 0; i < conns.size(); i++) {
                    final TemplateConnector c = conns.get(i);
                    if (ConnectorMatcher.isVerticalType(c.type())) {
                        continue;
                    }
                    final Direction dir = MapPlanner.connectorWorldDir(node, c);
                    if (dir.getAxis() != Direction.Axis.Y) {
                        return dir;
                    }
                }
            }
            return Direction.NORTH;
        }

        /** Create fixture positions inside the cleared hulls (controllers + elevator blocks + the
         *  bind-placed platform/cabin-contact registry), deduped. Scans chunk block entities (every
         *  Create fixture has a BE) — no full volume scan. M-3 (v0.1.55): the cabin redstone_contact
         *  is matched by its block, and the SMOOTH_STONE platform cells (no BE) come from the
         *  bind-fixture registry so regen never orphans them. */
        private List<BlockPos> deriveRemovals() {
            final Map<Long, BlockPos> seen = new LinkedHashMap<>();
            if (this.clearedHulls.isEmpty()) {
                return new ArrayList<>();
            }
            final Block contact = CreateReflect.createBlock("elevator_contact");
            final Block controls = CreateReflect.createBlock("contraption_controls");
            final Block redstoneContact = CreateReflect.createBlock("redstone_contact");
            for (final net.minecraft.world.level.chunk.LevelChunk chunk
                    : CreateTransferHook.chunksIn(this.level, this.clearedHulls)) {
                for (final BlockEntity be : chunk.getBlockEntities().values()) {
                    final BlockPos p = be.getBlockPos();
                    if (!CreateTransferHook.inBounds(this.clearedHulls, p)) {
                        continue;
                    }
                    final boolean fixture = CreateTransferHook.controllerType(be) != null
                            || (contact != null && be.getBlockState().is(contact))
                            || (controls != null && be.getBlockState().is(controls))
                            || (redstoneContact != null && be.getBlockState().is(redstoneContact));
                    if (fixture) {
                        seen.put(p.asLong(), p);
                    }
                }
            }
            // M-3: bind-placed platform cells (no BE — invisible to the scan above).
            for (final BlockPos p : fixturesIn(this.level, this.mapId, this.clearedHulls)) {
                seen.put(p.asLong(), p);
            }
            return new ArrayList<>(seen.values());
        }

        private Map<String, MapTemplate> loadTemplates(final List<PlacedNode> nodes) {
            final TemplateLibrary lib = TemplateLibrary.get(this.level.getServer());
            for (final PlacedNode node : nodes) {
                if (node.createElevatorShaft && !this.tplCache.containsKey(node.templateId)) {
                    this.tplCache.put(node.templateId, lib.loadTemplate(node.templateId));
                }
            }
            return this.tplCache;
        }

        private void ticketPlanFootprint() {
            if (this.plans == null) {
                return;
            }
            for (final CreateStackPlan plan : this.plans) {
                final AABB volume = plan.column.volume(plan.floors.get(0) - 2.0d,
                        plan.floors.get(plan.floors.size() - 1) + 2.0d);
                if (!ticketChunks(volume)) {
                    return;
                }
                // H-3 residual (v0.1.55 re-audit): mirror native ElevatorWork.planFootprint — ticket every
                // fixture position too. A 1x1 column's floor/cabin contact sits at center.relative(side)
                // and can land in the PREVIOUS chunk (NORTH/WEST at a chunk boundary), which the column
                // volume alone never covers -> processPlan would pause forever head-of-line.
                if (!ticketChunks(new AABB(plan.pulleyPos))
                        || !ticketChunks(new AABB(plan.cabinAnchor))
                        || !ticketChunks(new AABB(cabinContactPos(plan)))) {
                    return;
                }
                for (final BlockPos contact : plan.floorContacts) {
                    if (!ticketChunks(new AABB(contact))) {
                        return;
                    }
                }
            }
            if (this.removals != null) {
                for (final BlockPos p : this.removals) {
                    if (!ticketChunks(new AABB(p))) {
                        return;
                    }
                }
            }
        }

        /** Tickets the chunks of {@code box} under the running MAX_FORCE_CHUNKS bound; false when full. */
        private boolean ticketChunks(final AABB box) {
            for (final ChunkPos cp : chunksOf(box)) {
                if (this.ticketed.size() >= MAX_FORCE_CHUNKS) {
                    return false;
                }
                if (this.ticketed.add(cp)) {
                    this.level.getChunkSource().addRegionTicket(CREATE_TICKET, cp, 0, this.ticketKey);
                }
            }
            return true;
        }

        @Override
        public boolean isDone() {
            return this.done;
        }

        @Override
        public void finish() {
            releaseTickets();
            // C-3/M-2 (v0.1.55): ownership-flagged — a predecessor's finish must never evict the
            // coalescing key of a successor job already queued under the same dimension+map.
            CreateTransferHook.releasePending(this.pendingKey, this);
            PhysMod.LOGGER.debug(net.minecraft.network.chat.Component
                    .translatable("command.frontmine.mapgen.create_elevator.bound", this.mapId).getString());
        }

        @Override
        public void onDiscard() {
            // C-3 (v0.1.55): queue reset — finish() will not run; release the key if still owned so
            // the dimension+map never keeps a permanently-dead Create elevator bind slot.
            CreateTransferHook.releasePending(this.pendingKey, this);
        }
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
}
