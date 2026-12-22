package com.physmod.physics.compat;

import com.physmod.PhysMod;
import com.physmod.config.PhysModServerConfig;
import com.physmod.physics.PhysObjectCore;
import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.event.server.ServerAboutToStartEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.server.ServerLifecycleHooks;
import org.jetbrains.annotations.Nullable;
import org.joml.Quaterniond;
import org.joml.Quaterniondc;
import org.joml.Vector3d;
import org.joml.Vector3dc;
import org.valkyrienskies.core.api.ships.LoadedServerShip;
import org.valkyrienskies.core.api.ships.PhysShip;
import org.valkyrienskies.core.api.ships.QueryableShipData;
import org.valkyrienskies.core.api.ships.ServerShip;
import org.valkyrienskies.core.api.ships.Ship;
import org.valkyrienskies.core.api.ships.properties.ShipInertiaData;
import org.valkyrienskies.core.util.datastructures.DenseBlockPosSet;
import org.valkyrienskies.mod.common.VSGameUtilsKt;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * Reflection-only {@link VsCompat} implementation for VS 2.3.0-beta.9 (core 1.1.0+cf6990a85d).
 *
 * <p>No 2.3 class is on the compile classpath; every 2.3-specific access goes through the cached,
 * guarded handles in {@link Vs23Handles}. A missing handle degrades to a logged no-op, never a crash.
 * Direct calls are used ONLY where the JVM descriptor is identical in 2.3 and 2.4 (verified):
 * {@code VSGameUtilsKt.getShipObjectManagingPos/getDimensionId}, {@code Ship} getters,
 * {@code QueryableShipData}, {@code DenseBlockPosSet}.
 *
 * <p>Version-specific mechanics:
 * <ul>
 *   <li><b>Force callback:</b> the persistent {@link PhysObjectCore} is stored via
 *       {@code ServerShip.saveAttachment}; a non-persistent {@code java.lang.reflect.Proxy} implementing
 *       2.3 {@code ShipForcesInducer} is attached via {@code LoadedServerShip.setAttachment}, which
 *       registers it in the ship's live force-inducer list (same mechanism VS itself uses for
 *       {@code GameTickForceApplier}). VS 2.3 has no ship-load event, so a 1 Hz server-tick scan
 *       re-attaches the proxy to loaded ships whose persisted core lost its proxy (world reload).</li>
 *   <li><b>Damping data:</b> 2.3 {@code PhysShip} exposes no velocity/mass/inertia; the proxy reads the
 *       game-stage {@code Ship} snapshot (velocity/omega updated once per game tick, inertia stable
 *       after assembly). Reads are finite-guarded; worst case damping uses a ≤50 ms stale snapshot.</li>
 *   <li><b>Constraints:</b> {@code VSAttachmentConstraint}/{@code VSRopeConstraint}/
 *       {@code VSPosDampingConstraint}/{@code VSHingeOrientationConstraint}/
 *       {@code VSFixedOrientationConstraint} via {@code ServerShipWorldCore.createNewConstraint}.
 *       Hinge/fixed locks are composites (position attachment + orientation constraint); the companion
 *       id is tracked per dimension and removed together with the primary id. Null ship ids anchor to
 *       the dimension ground body ({@code dimensionToGroundBodyIdImmutable}) — 2.3 constraint ship ids
 *       are non-null. 2.3 constraints persist with the world data, so {@code serialized} is a no-op.</li>
 *   <li><b>Impulses:</b> routed through the ship's {@link PhysObjectCore} force queue (applied on the
 *       next 60 Hz physics tick), since 2.3 has no GameToPhysicsAdapter.</li>
 * </ul>
 */
public final class VsCompat23 implements VsCompat {
    private static final double DEFAULT_COMPLIANCE = 1.0e-8;
    private static final double MIN_COMPLIANCE = 1.0e-12;
    private static final double MAX_FORCE = 1.0e10;
    private static final double MAX_TORQUE = 1.0e10;
    /** W1: local-anchor equality tolerance (blocks) for orphan matching — anchors are holder-derived
     *  model coordinates, stable across reloads; the epsilon only absorbs float round-trip noise. */
    private static final double ANCHOR_EPS = 1.0e-6;
    private static final int MAX_TRACKED_COMPOSITES = 4096;
    private static final int REATTACH_PERIOD_TICKS = 20;

    /** Companion constraint ids for composite constraints, keyed by (dimension, primary id). */
    private final ConcurrentHashMap<ConstraintKey, Integer> companions = new ConcurrentHashMap<>();

    /** Stable proxy class for the ShipForcesInducer interface (same classloader + interface set). */
    private static volatile Class<?> inducerProxyClass;

    /** First-failure logging for reflective invocations (resolution failures are logged by Vs23Handles). */
    private static final Set<String> INVOCATION_FAILURES = ConcurrentHashMap.newKeySet();

    private record ConstraintKey(String dimensionId, int constraintId) {
    }

    @Override
    public String version() {
        return "2.3";
    }

    /**
     * Round 8: native implicit {@code VSRopeConstraint} IS enforced on VS 2.3.0-beta.9 once given
     * mass-scaled near-rigid compliance ({@code <= 1e-5 / mass}, VS Tournament / VMod parity) and NO
     * companion {@code VSPosDampingConstraint}. Returns {@code false} so BOTH 2.3 and 2.4 share the
     * native implicit joint path; the explicit PD path stays in reserve only.
     */
    @Override
    public boolean requiresExplicitRopePd() {
        return false;
    }

    // ---------------------------------------------------------------------------------------------
    // Lookup
    // ---------------------------------------------------------------------------------------------

    @Override
    public @Nullable LoadedServerShip lookupLoadedShip(final ServerLevel level, final BlockPos pos) {
        // Identical JVM descriptor in 2.3 and 2.4 — direct common lookup.
        return VSGameUtilsKt.getShipObjectManagingPos(level, pos);
    }

    @Override
    public @Nullable LoadedServerShip lookupLoadedShipById(final ServerLevel level, final long shipId) {
        QueryableShipData<?> loaded = shipsData(level, true);
        if (loaded == null) {
            return null;
        }
        Object ship = loaded.getById(shipId);
        return ship instanceof LoadedServerShip loadedServerShip ? loadedServerShip : null;
    }

    @Override
    public boolean shipExistsById(final ServerLevel level, final long shipId) {
        if (lookupLoadedShipById(level, shipId) != null) {
            return true;
        }
        final QueryableShipData<?> all = shipsData(level, false);
        if (all == null) {
            // Reflection unavailable: never falsely report a ship as deleted on handle failure.
            return true;
        }
        return all.getById(shipId) != null;
    }

    @Override
    public Iterable<? extends Ship> getLoadedShips(final ServerLevel level) {
        QueryableShipData<?> data = shipsData(level, true);
        return data != null ? data : Collections.emptyList();
    }

    @Override
    public Iterable<? extends Ship> getAllShips(final ServerLevel level) {
        QueryableShipData<?> data = shipsData(level, false);
        return data != null ? data : Collections.emptyList();
    }

    @Override
    public int getTotalShipCount(final ServerLevel level) {
        QueryableShipData<?> data = shipsData(level, false);
        return data != null ? data.size() : 0;
    }

    // ---------------------------------------------------------------------------------------------
    // Assembly
    // ---------------------------------------------------------------------------------------------

    @Override
    public @Nullable ServerShip assemble(final ServerLevel level, final Set<BlockPos> worldBlocks, final double scale) {
        Method assemble = Vs23Handles.createNewShipWithBlocks();
        if (assemble == null) {
            return null;
        }
        // DenseBlockPosSet lives in core:util with an identical API in both epochs — direct use.
        DenseBlockPosSet denseSet = new DenseBlockPosSet();
        double cx = 0.0;
        double cy = 0.0;
        double cz = 0.0;
        for (BlockPos pos : worldBlocks) {
            denseSet.add(pos.getX(), pos.getY(), pos.getZ());
            cx += pos.getX();
            cy += pos.getY();
            cz += pos.getZ();
        }
        int n = worldBlocks.size();
        BlockPos center = new BlockPos((int) Math.floor(cx / n), (int) Math.floor(cy / n), (int) Math.floor(cz / n));
        Object result = invokeQuiet(assemble, null, center, denseSet, level);
        if (!(result instanceof ServerShip ship)) {
            return null;
        }
        if (scale != 1.0) {
            scaleShip(level, ship, scale);
        }
        return ship;
    }

    /** 2.3 createNewShipWithBlocks has no scale parameter; apply VSCoreCommands.scaleShip afterwards. */
    private void scaleShip(final ServerLevel level, final ServerShip ship, final double scale) {
        try {
            Field vsCoreField = Vs23Handles.vsCoreField();
            Method scaleMethod = Vs23Handles.scaleShip();
            Object world = world(level);
            if (vsCoreField == null || scaleMethod == null || world == null) {
                PhysMod.LOGGER.warn("[VS2.3 compat] scaleShip unavailable; ship {} stays at scale 1.0", ship.getId());
                return;
            }
            Object vsCore = vsCoreField.get(null);
            if (vsCore == null) {
                PhysMod.LOGGER.warn("[VS2.3 compat] vsCore not initialized; ship {} stays at scale 1.0", ship.getId());
                return;
            }
            scaleMethod.invoke(vsCore, world, ship, scale);
        } catch (ReflectiveOperationException | RuntimeException e) {
            PhysMod.LOGGER.warn("[VS2.3 compat] scaleShip failed for ship {}: {}", ship.getId(), e.toString());
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Attachment / force callback
    // ---------------------------------------------------------------------------------------------

    @Override
    public void registerAttachments() {
        // 2.3 has no attachment registry and no ship-load event: install the periodic re-attach hook.
        // The programmatic BlockStateInfoProvider is 2.4-shaped (VsiBlockType) and intentionally not
        // registered on 2.3; static masses still work through data/<modid>/vs_mass/*.json.
        MinecraftForge.EVENT_BUS.register(new ReattachTicker());
        // This instance is a JVM singleton, so the companion-id map must be reset per world (see
        // WorldChangeListener); otherwise stale ids leak across singleplayer/LAN world switches.
        MinecraftForge.EVENT_BUS.register(new WorldChangeListener());
        PhysMod.LOGGER.info("[VS2.3 compat] ShipForcesInducer re-attach hook registered ({} tick period).",
                REATTACH_PERIOD_TICKS);
    }

    @Override
    public PhysObjectCore getOrCreatePhysObject(final LoadedServerShip ship) {
        Method getAttachment = Vs23Handles.getAttachment();
        Method saveAttachment = Vs23Handles.saveAttachment();

        PhysObjectCore core = null;
        if (getAttachment != null) {
            Object existing = invokeQuiet(getAttachment, ship, PhysObjectCore.class);
            if (existing instanceof PhysObjectCore persisted) {
                core = persisted;
            }
        }
        if (core == null) {
            core = new PhysObjectCore();
            core.setLinearDamping(PhysModServerConfig.getDefaultLinearDamping());
            core.setAngularDamping(PhysModServerConfig.getDefaultAngularDamping());
            if (saveAttachment != null) {
                invokeQuiet(saveAttachment, ship, PhysObjectCore.class, core);
            }
        }
        attachInducer(ship, core);
        return core;
    }

    /**
     * Attaches a non-persistent {@code ShipForcesInducer} proxy delegating to the core, unless one is
     * already attached. {@code setAttachment} registers the proxy in the ship's live force-inducer
     * list (verified against ShipObjectServer.applyAttachmentInterfaces bytecode).
     */
    private void attachInducer(final LoadedServerShip ship, final PhysObjectCore core) {
        Class<?> inducerInterface = Vs23Handles.shipForcesInducer();
        Method getAttachment = Vs23Handles.getAttachment();
        Method setAttachment = Vs23Handles.setAttachment();
        if (inducerInterface == null || getAttachment == null || setAttachment == null) {
            return;
        }
        Class<?> proxyClass = inducerProxyClass(inducerInterface);
        if (proxyClass == null) {
            return;
        }
        Object existing = invokeQuiet(getAttachment, ship, proxyClass);
        if (existing != null) {
            return;
        }
        try {
            Object proxy = Proxy.newProxyInstance(
                    inducerInterface.getClassLoader(),
                    new Class<?>[]{inducerInterface},
                    new InducerHandler(core, ship)
            );
            invokeQuiet(setAttachment, ship, proxyClass, proxy);
        } catch (RuntimeException e) {
            if (INVOCATION_FAILURES.add("Proxy.newProxyInstance")) {
                PhysMod.LOGGER.warn("[VS2.3 compat] failed to create ShipForcesInducer proxy: {}", e.toString());
            }
        }
    }

    private static @Nullable Class<?> inducerProxyClass(final Class<?> inducerInterface) {
        Class<?> cached = inducerProxyClass;
        if (cached != null) {
            return cached;
        }
        try {
            Class<?> generated = Proxy.getProxyClass(inducerInterface.getClassLoader(), inducerInterface);
            inducerProxyClass = generated;
            return generated;
        } catch (RuntimeException e) {
            if (INVOCATION_FAILURES.add("Proxy.getProxyClass")) {
                PhysMod.LOGGER.warn("[VS2.3 compat] ShipForcesInducer proxy class unavailable: {}", e.toString());
            }
            return null;
        }
    }

    /**
     * Physics-thread bridge: 2.3 {@code ShipForcesInducer.applyForces(PhysShip)} → {@link PhysObjectCore#tick}.
     * Velocity/omega/mass/inertia come from the game-stage ship snapshot (2.3 PhysShip lacks them).
     */
    private static final class InducerHandler implements InvocationHandler {
        private final PhysObjectCore core;
        private final ServerShip ship;
        private final AtomicBoolean failureLogged = new AtomicBoolean(false);

        InducerHandler(final PhysObjectCore core, final ServerShip ship) {
            this.core = core;
            this.ship = ship;
        }

        @Override
        public Object invoke(final Object proxy, final Method method, final Object[] args) {
            switch (method.getName()) {
                case "applyForces", "applyForcesAndLookupPhysShips" -> {
                    if (args != null && args.length >= 1 && args[0] instanceof PhysShip physShip) {
                        try {
                            ShipInertiaData inertia = ship.getInertiaData();
                            core.tick(
                                    physShip,
                                    ship.getVelocity(),
                                    ship.getOmega(),
                                    inertia.getMass(),
                                    inertia.getMomentOfInertiaTensor()
                            );
                        } catch (RuntimeException e) {
                            if (failureLogged.compareAndSet(false, true)) {
                                PhysMod.LOGGER.error("[VS2.3 compat] physics tick failed for ship {}: {}",
                                        ship.getId(), e.toString());
                            }
                        }
                    }
                    return null;
                }
                case "toString" -> {
                    return "FrontMineShipForcesInducer23(ship=" + ship.getId() + ")";
                }
                case "hashCode" -> {
                    return System.identityHashCode(proxy);
                }
                case "equals" -> {
                    return proxy == (args != null && args.length > 0 ? args[0] : null);
                }
                default -> {
                    return null;
                }
            }
        }
    }

    /**
     * VS 2.3 has no ship-load event: once per second, re-attach inducer proxies to loaded ships that
     * carry a persisted FrontMine core (e.g. after a world reload). Server thread only; idempotent;
     * bounded work (one map lookup per loaded ship). Never throws into the server tick.
     */
    private final class ReattachTicker {
        private int counter;

        @SubscribeEvent
        public void onServerTick(final TickEvent.ServerTickEvent event) {
            if (event.phase != TickEvent.Phase.END || ++counter % REATTACH_PERIOD_TICKS != 0) {
                return;
            }
            MinecraftServer server = ServerLifecycleHooks.getCurrentServer();
            if (server == null) {
                return;
            }
            try {
                for (ServerLevel level : server.getAllLevels()) {
                    reattachInLevel(level);
                }
            } catch (RuntimeException e) {
                if (INVOCATION_FAILURES.add("ReattachTicker")) {
                    PhysMod.LOGGER.warn("[VS2.3 compat] re-attach scan failed: {}", e.toString());
                }
            }
        }

        private void reattachInLevel(final ServerLevel level) {
            QueryableShipData<?> loaded = shipsData(level, true);
            if (loaded == null) {
                return;
            }
            Method getAttachment = Vs23Handles.getAttachment();
            if (getAttachment == null) {
                return;
            }
            for (Ship ship : loaded) {
                if (!(ship instanceof LoadedServerShip loadedServerShip)) {
                    continue;
                }
                Object core = invokeQuiet(getAttachment, loadedServerShip, PhysObjectCore.class);
                if (core instanceof PhysObjectCore physObjectCore) {
                    attachInducer(loadedServerShip, physObjectCore);
                }
            }
        }
    }

    /**
     * Resets the per-dimension companion-id tracks before each server starts. The selected compat
     * instance is a JVM singleton ({@link VsCompatProvider}), so the {@code companions} map outlives any
     * one world: on a singleplayer/LAN world switch the previous world's constraint ids would otherwise
     * collide with the new world's ids, letting {@code removeConstraint} delete an unrelated companion
     * and leaking orientation locks up to {@code MAX_TRACKED_COMPOSITES}.
     *
     * <p>{@code ServerAboutToStartEvent} fires before the new world loads (and on every fresh start),
     * so it covers both world switches and clean starts. Server thread only; clearing an empty map on
     * a dedicated server's single start is a harmless no-op.
     */
    private final class WorldChangeListener {
        @SubscribeEvent
        public void onServerAboutToStart(final ServerAboutToStartEvent event) {
            // Same null-guard as ReattachTicker; Forge sets the current server before posting this event.
            if (ServerLifecycleHooks.getCurrentServer() == null) {
                return;
            }
            companions.clear();
        }
    }

    // ---------------------------------------------------------------------------------------------
    // One-tick forces (through the attachment force queue; 2.3 has no GameToPhysicsAdapter)
    // ---------------------------------------------------------------------------------------------

    @Override
    public void applyWorldForceToModelPos(
            final ServerLevel level, final long shipId, final Vector3dc force, @Nullable final Vector3dc posInShipyard
    ) {
        LoadedServerShip ship = lookupLoadedShipById(level, shipId);
        if (ship == null) {
            return;
        }
        getOrCreatePhysObject(ship).enqueueWorldForce(force, posInShipyard);
    }

    @Override
    public void applyWorldForceToModelPosCapped(
            final ServerLevel level, final long shipId, final Vector3dc force,
            @Nullable final Vector3dc posInShipyard, final double maxMagnitude
    ) {
        LoadedServerShip ship = lookupLoadedShipById(level, shipId);
        if (ship == null) {
            return;
        }
        // W2: explicit-cap enqueue — the 2.3 force queue would otherwise re-clamp to the global
        // maxForceNewtons and soften the rigid rope constraint under a low custom motor clamp.
        getOrCreatePhysObject(ship).enqueueWorldForce(force, posInShipyard, maxMagnitude);
    }

    @Override
    public void applyWorldForceToBodyPos(
            final ServerLevel level, final long shipId, final Vector3dc force, @Nullable final Vector3dc offsetFromCom
    ) {
        LoadedServerShip ship = lookupLoadedShipById(level, shipId);
        if (ship == null) {
            return;
        }
        if (offsetFromCom == null) {
            getOrCreatePhysObject(ship).enqueueWorldForce(force, null);
            return;
        }
        // Convert the world-axes COM offset to a model position on the server thread (game transform).
        // Consistent with the queue drain: PhysObjectCore.applyCommand subtracts positionInShip, so the
        // native solver gets R·(worldToShip·offset) = the original world offset at scale 1 (BODY-axes
        // pos convention, identical on 2.3/2.4). Do NOT "simplify" this to enqueue the offset directly.
        Vector3d worldPos = new Vector3d(ship.getTransform().getPositionInWorld()).add(offsetFromCom);
        Vector3d modelPos = ship.getWorldToShip().transformPosition(worldPos, new Vector3d());
        getOrCreatePhysObject(ship).enqueueWorldForce(force, modelPos);
    }

    /**
     * PHYSICS THREAD: world force AT the grab point on 2.3. The legacy
     * {@code applyInvariantForceToPos(f, pos)} takes {@code pos} = COM offset in BODY axes on BOTH
     * 2.3 and 2.4 (bytecode + native KrunchJni64 disasm: the offset is queued raw into
     * {@code addInvariantForceAtPosToNextPhysTick}, and the native solver rotates the body offset by
     * the ship quaternion itself, computing torque = rot(pos) × force with force in WORLD axes).
     * The api KDoc "world coordinates" belonged to {@code applyRotDependentForceToPos} — the round-4
     * misattribution that fed a world offset here double-rotated the lever arm (effective point
     * COM + R·r_world, wrong torque on a rotated/flipped ship). Body offset = anchorLocal −
     * positionInShip. Common API only (PhysShip/ShipTransform getters have identical descriptors in
     * both versions) — no reflection in the hot tick. Force is pre-clamped by the caller; no re-clamp.
     * (2.4 routes through the dedicated {@code applyWorldForceToModelPos} instead — see
     * {@link VsCompat24#applyWorldForceAtGrab}.)
     */
    @Override
    public void applyWorldForceAtGrab(final PhysShip physShip, final Vector3dc forceWorld, final Vector3dc anchorLocal) {
        final Vector3d bodyOffset = new Vector3d(anchorLocal)
                .sub(physShip.getTransform().getPositionInShip());
        physShip.applyInvariantForceToPos(forceWorld, bodyOffset);
    }

    // ---------------------------------------------------------------------------------------------
    // Constraints
    // ---------------------------------------------------------------------------------------------

    @Override
    public boolean createDistanceConstraint(
            final ServerLevel level,
            @Nullable final Long shipId0, final Vector3dc localPos0,
            @Nullable final Long shipId1, final Vector3dc localPos1,
            final float minDistance, final float maxDistance,
            @Nullable final Float stiffness, @Nullable final Float damping,
            final boolean serialized,
            @Nullable final Consumer<Integer> onCreated
    ) {
        return createDistanceConstraint(level, shipId0, localPos0, shipId1, localPos1,
                minDistance, maxDistance, stiffness, damping, null, serialized, onCreated);
    }

    @Override
    public boolean createDistanceConstraint(
            final ServerLevel level,
            @Nullable final Long shipId0, final Vector3dc localPos0,
            @Nullable final Long shipId1, final Vector3dc localPos1,
            final float minDistance, final float maxDistance,
            @Nullable final Float stiffness, @Nullable final Float damping,
            @Nullable final Double maxForce,
            final boolean serialized,
            @Nullable final Consumer<Integer> onCreated
    ) {
        if (shipId0 == null && shipId1 == null) {
            return false;
        }
        Long id0 = resolveShipId(level, shipId0);
        Long id1 = resolveShipId(level, shipId1);
        if (id0 == null || id1 == null) {
            return false;
        }
        double compliance = complianceFromStiffness(stiffness);
        double resolvedMaxForce = resolveMaxForce(maxForce);
        final boolean isRope = minDistance != maxDistance;
        Object constraint;
        if (!isRope) {
            constraint = newAttachmentConstraint(id0, id1, compliance, localPos0, localPos1, resolvedMaxForce, maxDistance);
        } else {
            // Slack-below-max semantics: VSRopeConstraint is the closest 2.3 primitive. A nonzero
            // minDistance cannot be expressed exactly on 2.3 (documented approximation).
            constraint = newRopeConstraint(id0, id1, compliance, localPos0, localPos1, resolvedMaxForce, maxDistance);
            if (constraint == null) {
                constraint = newAttachmentConstraint(id0, id1, compliance, localPos0, localPos1, resolvedMaxForce, maxDistance);
            }
        }
        if (constraint == null) {
            return false;
        }
        Integer primaryId = createRawConstraint(level, constraint);
        if (primaryId == null) {
            return false;
        }
        // Round 8 (VMod / VS Tournament parity): NEVER attach a companion VSPosDampingConstraint to
        // VSRopeConstraint (minDistance != maxDistance). VSPosDampingConstraint acts unconditionally
        // even while slack and degrades rope constraint behavior; neither VMod nor VS Tournament adds
        // a companion damper to VSRopeConstraint. Fixed-distance attachments keep optional damping.
        if (!isRope && damping != null && damping > 0.0f && Float.isFinite(damping)) {
            Object damper = newPosDampingConstraint(id0, id1, compliance, localPos0, localPos1, damping);
            if (damper != null) {
                Integer companionId = createRawConstraint(level, damper);
                if (companionId != null) {
                    trackCompanion(level, primaryId, companionId);
                }
            }
        }
        if (onCreated != null) {
            onCreated.accept(primaryId); // already on the server thread
        }
        return true;
    }

    /**
     * R3: 2.3 constraints are immutable data objects (no in-place update API), so a length change is
     * realized as remove-old + create-new. Both run synchronously on the server thread, and the new
     * primary id is returned for the caller to track. The companion damping constraint (if any) is
     * removed together with the old primary by {@link #removeConstraint}.
     */
    @Override
    public int updateDistanceConstraint(
            final ServerLevel level, final int constraintId,
            @Nullable final Long shipId0, final Vector3dc localPos0,
            @Nullable final Long shipId1, final Vector3dc localPos1,
            final float minDistance, final float maxDistance,
            @Nullable final Float stiffness, @Nullable final Float damping
    ) {
        return updateDistanceConstraint(level, constraintId, shipId0, localPos0, shipId1, localPos1,
                minDistance, maxDistance, stiffness, damping, null);
    }

    @Override
    public int updateDistanceConstraint(
            final ServerLevel level, final int constraintId,
            @Nullable final Long shipId0, final Vector3dc localPos0,
            @Nullable final Long shipId1, final Vector3dc localPos1,
            final float minDistance, final float maxDistance,
            @Nullable final Float stiffness, @Nullable final Float damping,
            @Nullable final Double maxForce
    ) {
        removeConstraint(level, constraintId);
        final int[] newId = {-1};
        boolean created = createDistanceConstraint(level, shipId0, localPos0, shipId1, localPos1,
                minDistance, maxDistance, stiffness, damping, maxForce, false, id -> newId[0] = id);
        return created ? newId[0] : -1;
    }

    @Override
    public boolean createHingeConstraint(
            final ServerLevel level,
            @Nullable final Long shipId0, final Vector3dc localPos0, final Quaterniondc localRot0,
            @Nullable final Long shipId1, final Vector3dc localPos1, final Quaterniondc localRot1,
            final boolean serialized,
            @Nullable final Consumer<Integer> onCreated
    ) {
        return createOrientationComposite(level, shipId0, localPos0, localRot0, shipId1, localPos1, localRot1,
                Vs23Handles.hingeOrientationConstraint(), onCreated);
    }

    @Override
    public boolean createFixedOrientationConstraint(
            final ServerLevel level,
            @Nullable final Long shipId0, final Vector3dc localPos0, final Quaterniondc localRot0,
            @Nullable final Long shipId1, final Vector3dc localPos1, final Quaterniondc localRot1,
            final boolean serialized,
            @Nullable final Consumer<Integer> onCreated
    ) {
        return createOrientationComposite(level, shipId0, localPos0, localRot0, shipId1, localPos1, localRot1,
                Vs23Handles.fixedOrientationConstraint(), onCreated);
    }

    /**
     * 2.3 orientation constraints do not lock positions: compose a zero-distance attachment constraint
     * (primary, returned id) with the orientation constraint (companion, tracked for removal).
     */
    private boolean createOrientationComposite(
            final ServerLevel level,
            @Nullable final Long shipId0, final Vector3dc localPos0, final Quaterniondc localRot0,
            @Nullable final Long shipId1, final Vector3dc localPos1, final Quaterniondc localRot1,
            @Nullable final Constructor<?> orientationCtor,
            @Nullable final Consumer<Integer> onCreated
    ) {
        if (shipId0 == null && shipId1 == null) {
            return false;
        }
        Long id0 = resolveShipId(level, shipId0);
        Long id1 = resolveShipId(level, shipId1);
        if (id0 == null || id1 == null || orientationCtor == null) {
            return false;
        }
        Object attachment = newAttachmentConstraint(id0, id1, DEFAULT_COMPLIANCE, localPos0, localPos1, 0.0);
        if (attachment == null) {
            return false;
        }
        Integer primaryId = createRawConstraint(level, attachment);
        if (primaryId == null) {
            return false;
        }
        Object orientation;
        try {
            orientation = orientationCtor.newInstance(id0, id1, DEFAULT_COMPLIANCE,
                    new Quaterniond(localRot0), new Quaterniond(localRot1), MAX_TORQUE);
        } catch (ReflectiveOperationException | RuntimeException e) {
            logInvocationFailure("orientationConstraint.<init>", e);
            orientation = null;
        }
        Integer companionId = orientation != null ? createRawConstraint(level, orientation) : null;
        if (companionId == null) {
            removeRawConstraint(level, primaryId);
            return false;
        }
        trackCompanion(level, primaryId, companionId);
        if (onCreated != null) {
            onCreated.accept(primaryId);
        }
        return true;
    }

    @Override
    public boolean createPosDampingConstraint(
            final ServerLevel level,
            @Nullable final Long shipId0, final Vector3dc localPos0,
            @Nullable final Long shipId1, final Vector3dc localPos1,
            final double posDamping,
            @Nullable final Consumer<Integer> onCreated
    ) {
        if ((shipId0 == null && shipId1 == null) || !Double.isFinite(posDamping) || posDamping < 0.0) {
            return false;
        }
        Long id0 = resolveShipId(level, shipId0);
        Long id1 = resolveShipId(level, shipId1);
        if (id0 == null || id1 == null) {
            return false;
        }
        Object constraint = newPosDampingConstraint(id0, id1, DEFAULT_COMPLIANCE, localPos0, localPos1, posDamping);
        if (constraint == null) {
            return false;
        }
        Integer id = createRawConstraint(level, constraint);
        if (id == null) {
            return false;
        }
        if (onCreated != null) {
            onCreated.accept(id);
        }
        return true;
    }

    @Override
    public void removeConstraint(final ServerLevel level, final int constraintId) {
        Integer companion = companions.remove(new ConstraintKey(VSGameUtilsKt.getDimensionId(level), constraintId));
        if (companion != null) {
            removeRawConstraint(level, companion);
        }
        removeRawConstraint(level, constraintId);
    }

    /**
     * W1 (defensive dedup): sweeps the game-stage constraint store for ORPHANED rope constraints
     * between the same ship pair with the same local anchors, and removes them before the caller
     * recreates its joint. The 2.3 constraint store ({@code ShipObjectServerWorld.constraints}) is
     * server-global and outlives a Minecraft dimension unload, while {@code RopeManager} rebuilds
     * strands from {@code RopeSavedData} with {@code jointId=null} — without this sweep a surviving
     * constraint would duplicate on recreation (stale twin never updated / removed).
     *
     * <p>Matching is deliberately narrow: ship pair (either order) AND type ROPE/ATTACHMENT (the two
     * primitives {@link #createDistanceConstraint} uses) AND local-anchor equality within
     * {@link #ANCHOR_EPS}. Another strand's live joint between the same ships but different holders
     * has different anchors and is never touched; orientation/damping constraints of other mechanics
     * are excluded by type. Whether 2.3.0-beta.9 additionally PERSISTS constraints across a full
     * world reload is unconfirmed at runtime (its pipeline serialization DTO carries ships only —
     * javap-verified); the sweep is a safe no-op when nothing survived.
     *
     * <p>Server thread only (game-stage map). The store has no public enumeration API, so it is read
     * through the guarded {@link Vs23Handles#worldConstraintsField()} handle; any missing handle or
     * unexpected receiver degrades to a logged no-op. Ids are collected BEFORE removal because
     * {@link #removeConstraint} mutates the store (no concurrent-modification during iteration).
     */
    @Override
    public int removeOrphanedDistanceConstraints(
            final ServerLevel level,
            @Nullable final Long shipId0, final Vector3dc localPos0,
            @Nullable final Long shipId1, final Vector3dc localPos1
    ) {
        if (shipId0 == null && shipId1 == null) {
            return 0;
        }
        final Long id0 = resolveShipId(level, shipId0);
        final Long id1 = resolveShipId(level, shipId1);
        if (id0 == null || id1 == null) {
            return 0;
        }
        final Object world = world(level);
        final Field constraintsField = Vs23Handles.worldConstraintsField();
        if (world == null || constraintsField == null) {
            return 0;
        }
        if (!constraintsField.getDeclaringClass().isInstance(world)) {
            if (INVOCATION_FAILURES.add("constraintsField.receiver")) {
                PhysMod.LOGGER.warn("[VS2.3 compat] constraint store field not applicable to {}; orphan dedup skipped",
                        world.getClass().getName());
            }
            return 0;
        }
        final Object store;
        try {
            store = constraintsField.get(world);
        } catch (ReflectiveOperationException | RuntimeException e) {
            logInvocationFailure("ShipObjectServerWorld.constraints.get", e);
            return 0;
        }
        if (!(store instanceof Map<?, ?> constraints) || constraints.isEmpty()) {
            return 0;
        }
        final Method shipId0Getter = Vs23Handles.constraintShipId0();
        final Method shipId1Getter = Vs23Handles.constraintShipId1();
        final Method typeGetter = Vs23Handles.constraintType();
        final Class<?> forceConstraint = Vs23Handles.vsForceConstraint();
        final Method localPos0Getter = Vs23Handles.forceConstraintLocalPos0();
        final Method localPos1Getter = Vs23Handles.forceConstraintLocalPos1();
        if (shipId0Getter == null || shipId1Getter == null || typeGetter == null
                || forceConstraint == null || localPos0Getter == null || localPos1Getter == null) {
            return 0;
        }
        final List<Integer> orphans = new ArrayList<>();
        for (final Map.Entry<?, ?> entry : constraints.entrySet()) {
            if (!(entry.getKey() instanceof Integer id)) {
                continue;
            }
            final Object constraint = entry.getValue();
            if (!forceConstraint.isInstance(constraint)) {
                continue; // only force constraints carry local anchors
            }
            final Object type = invokeQuiet(typeGetter, constraint);
            if (!(type instanceof Enum<?> enumType)
                    || !(enumType.name().equals("ROPE") || enumType.name().equals("ATTACHMENT"))) {
                continue; // never touch orientation / damping / hinge constraints of other mechanics
            }
            final Object rawId0 = invokeQuiet(shipId0Getter, constraint);
            final Object rawId1 = invokeQuiet(shipId1Getter, constraint);
            if (!(rawId0 instanceof Long cid0) || !(rawId1 instanceof Long cid1)) {
                continue;
            }
            final boolean sameOrder = cid0.longValue() == id0.longValue() && cid1.longValue() == id1.longValue();
            final boolean swapped = cid0.longValue() == id1.longValue() && cid1.longValue() == id0.longValue();
            if (!sameOrder && !swapped) {
                continue;
            }
            final Object rawPos0 = invokeQuiet(localPos0Getter, constraint);
            final Object rawPos1 = invokeQuiet(localPos1Getter, constraint);
            if (!(rawPos0 instanceof Vector3dc anchor0) || !(rawPos1 instanceof Vector3dc anchor1)) {
                continue;
            }
            final Vector3dc want0 = sameOrder ? localPos0 : localPos1;
            final Vector3dc want1 = sameOrder ? localPos1 : localPos0;
            if (anchorsMatch(anchor0, want0) && anchorsMatch(anchor1, want1)) {
                orphans.add(id);
            }
        }
        for (final int id : orphans) {
            removeConstraint(level, id);
        }
        if (!orphans.isEmpty()) {
            PhysMod.LOGGER.info("[VS2.3 compat] W1 dedup: removed {} orphaned rope constraint(s) between ships {}/{} "
                    + "before joint recreation", orphans.size(), id0, id1);
        }
        return orphans.size();
    }

    /** W1: component-wise local-anchor equality within {@link #ANCHOR_EPS} (finite inputs assumed). */
    private static boolean anchorsMatch(final Vector3dc a, final Vector3dc b) {
        return Math.abs(a.x() - b.x()) <= ANCHOR_EPS
                && Math.abs(a.y() - b.y()) <= ANCHOR_EPS
                && Math.abs(a.z() - b.z()) <= ANCHOR_EPS;
    }

    // ---------------------------------------------------------------------------------------------
    // Teleport
    // ---------------------------------------------------------------------------------------------

    @Override
    public boolean teleportShip(
            final ServerLevel level,
            final ServerShip ship,
            final Vector3dc newWorldPos,
            final Quaterniondc newRotation,
            final Vector3dc newVelocity,
            final Vector3dc newOmega,
            @Nullable final Double newScale
    ) {
        Constructor<?> ctor = Vs23Handles.shipTeleportDataImpl();
        Method teleport = Vs23Handles.worldTeleportShip();
        Object world = world(level);
        if (ctor == null || teleport == null || world == null) {
            return false;
        }
        try {
            Object teleportData = ctor.newInstance(
                    new Vector3d(newWorldPos),
                    new Quaterniond(newRotation),
                    new Vector3d(newVelocity),
                    new Vector3d(newOmega),
                    VSGameUtilsKt.getDimensionId(level),
                    newScale
            );
            teleport.invoke(world, ship, teleportData);
            return true;
        } catch (ReflectiveOperationException | RuntimeException e) {
            logInvocationFailure("teleportShip", e);
            return false;
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Reflection plumbing
    // ---------------------------------------------------------------------------------------------

    private static @Nullable Object world(final ServerLevel level) {
        Method method = Vs23Handles.getShipObjectWorld();
        if (method == null) {
            return null;
        }
        // Receiver is the MinecraftServer (implements IShipObjectWorldServerProvider via VS mixin):
        // the handle is the no-arg interface method, which avoids resolving VSGameUtilsKt's
        // client-only overloads on a dedicated server (docs/VS23_SMOKE_TEST.md §3.4).
        return invokeQuiet(method, level.getServer());
    }

    private static @Nullable QueryableShipData<?> shipsData(final ServerLevel level, final boolean loaded) {
        Object world = world(level);
        Method method = loaded ? Vs23Handles.worldGetLoadedShips() : Vs23Handles.worldGetAllShips();
        if (world == null || method == null) {
            return null;
        }
        Object data = invokeQuiet(method, world);
        return data instanceof QueryableShipData<?> queryable ? queryable : null;
    }

    /** 2.3 constraint ship ids are non-null: a null side anchors to the dimension's ground body. */
    private static @Nullable Long resolveShipId(final ServerLevel level, final @Nullable Long shipId) {
        if (shipId != null) {
            return shipId;
        }
        Object world = world(level);
        Method method = Vs23Handles.worldGroundBodyIds();
        if (world == null || method == null) {
            return null;
        }
        Object map = invokeQuiet(method, world);
        if (map instanceof Map<?, ?> groundBodyIds) {
            Object groundId = groundBodyIds.get(VSGameUtilsKt.getDimensionId(level));
            if (groundId instanceof Long id) {
                return id;
            }
        }
        if (INVOCATION_FAILURES.add("groundBodyId")) {
            PhysMod.LOGGER.warn("[VS2.3 compat] no ground body id for dimension {}; cannot anchor constraint to world",
                    VSGameUtilsKt.getDimensionId(level));
        }
        return null;
    }

    private static double complianceFromStiffness(final @Nullable Float stiffness) {
        if (stiffness != null && Float.isFinite(stiffness) && stiffness > 0.0f) {
            return Math.max(MIN_COMPLIANCE, 1.0 / stiffness);
        }
        return DEFAULT_COMPLIANCE;
    }

    private static double resolveMaxForce(final @Nullable Double maxForce) {
        if (maxForce != null && Double.isFinite(maxForce) && maxForce > 0.0) {
            return Math.min(maxForce, MAX_FORCE);
        }
        return MAX_FORCE;
    }

    private static @Nullable Object newAttachmentConstraint(
            final long id0, final long id1, final double compliance,
            final Vector3dc pos0, final Vector3dc pos1, final double fixedDistance
    ) {
        return newAttachmentConstraint(id0, id1, compliance, pos0, pos1, MAX_FORCE, fixedDistance);
    }

    private static @Nullable Object newAttachmentConstraint(
            final long id0, final long id1, final double compliance,
            final Vector3dc pos0, final Vector3dc pos1, final double maxForce, final double fixedDistance
    ) {
        return newForceConstraint(Vs23Handles.attachmentConstraint(), id0, id1, compliance, pos0, pos1, maxForce, fixedDistance);
    }

    private static @Nullable Object newRopeConstraint(
            final long id0, final long id1, final double compliance,
            final Vector3dc pos0, final Vector3dc pos1, final double maxForce, final double ropeLength
    ) {
        return newForceConstraint(Vs23Handles.ropeConstraint(), id0, id1, compliance, pos0, pos1, maxForce, ropeLength);
    }

    private static @Nullable Object newPosDampingConstraint(
            final long id0, final long id1, final double compliance,
            final Vector3dc pos0, final Vector3dc pos1, final double posDamping
    ) {
        return newForceConstraint(Vs23Handles.posDampingConstraint(), id0, id1, compliance, pos0, pos1, MAX_FORCE, posDamping);
    }

    private static @Nullable Object newForceConstraint(
            final @Nullable Constructor<?> ctor,
            final long id0, final long id1, final double compliance,
            final Vector3dc pos0, final Vector3dc pos1, final double maxForce, final double value
    ) {
        if (ctor == null) {
            return null;
        }
        try {
            return ctor.newInstance(id0, id1, compliance, new Vector3d(pos0), new Vector3d(pos1), maxForce, value);
        } catch (ReflectiveOperationException | RuntimeException e) {
            logInvocationFailure(ctor.getDeclaringClass().getSimpleName() + ".<init>", e);
            return null;
        }
    }

    private static @Nullable Integer createRawConstraint(final ServerLevel level, final Object constraint) {
        Object world = world(level);
        Method method = Vs23Handles.worldCreateConstraint();
        if (world == null || method == null) {
            return null;
        }
        Object id = invokeQuiet(method, world, constraint);
        return id instanceof Integer integer ? integer : null;
    }

    private static void removeRawConstraint(final ServerLevel level, final int constraintId) {
        Object world = world(level);
        Method method = Vs23Handles.worldRemoveConstraint();
        if (world == null || method == null) {
            return;
        }
        invokeQuiet(method, world, constraintId);
    }

    private void trackCompanion(final ServerLevel level, final int primaryId, final int companionId) {
        if (companions.size() >= MAX_TRACKED_COMPOSITES) {
            if (INVOCATION_FAILURES.add("companionCap")) {
                PhysMod.LOGGER.warn("[VS2.3 compat] companion constraint map full ({}); composite removal may leak",
                        MAX_TRACKED_COMPOSITES);
            }
            return;
        }
        companions.put(new ConstraintKey(VSGameUtilsKt.getDimensionId(level), primaryId), companionId);
    }

    private static @Nullable Object invokeQuiet(final Method method, final @Nullable Object target, final Object... args) {
        try {
            return method.invoke(target, args);
        } catch (ReflectiveOperationException | RuntimeException e) {
            logInvocationFailure(method.getName(), e);
            return null;
        }
    }

    private static void logInvocationFailure(final String name, final Throwable e) {
        if (INVOCATION_FAILURES.add(name)) {
            PhysMod.LOGGER.warn("[VS2.3 compat] invocation failed: {} ({})", name, e.toString());
        }
    }
}