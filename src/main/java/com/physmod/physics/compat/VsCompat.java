package com.physmod.physics.compat;

import com.physmod.physics.PhysObjectCore;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import org.jetbrains.annotations.Nullable;
import org.joml.Quaterniondc;
import org.joml.Vector3dc;
import org.valkyrienskies.core.api.ships.LoadedServerShip;
import org.valkyrienskies.core.api.ships.PhysShip;
import org.valkyrienskies.core.api.ships.ServerShip;
import org.valkyrienskies.core.api.ships.Ship;

import java.util.Set;
import java.util.function.Consumer;

/**
 * Service provider interface isolating every Valkyrien Skies operation whose API differs between
 * VS 2.3.0-beta.9 and VS 2.4.11. One jar ships both implementations:
 * <ul>
 *   <li>{@link VsCompat24} — direct calls against the 2.4.11 compile classpath.</li>
 *   <li>{@link VsCompat23} — reflection only (2.3 classes are absent from the compile classpath).</li>
 * </ul>
 * {@link VsCompatProvider} selects the implementation at runtime during {@code FMLCommonSetupEvent}.
 *
 * <p>Everything NOT in this interface (ship lookup by position, transforms, the legacy {@code PhysShip}
 * force methods with identical JVM descriptors, {@code VSGameUtilsKt} helpers) stays a direct call in
 * common code — no reflection in the hot physics tick. EXCEPTION: applying a force AT A POINT from the
 * physics tick goes through {@link #applyWorldForceAtGrab}: 2.4 has the dedicated
 * {@code applyWorldForceToModelPos} (absent on 2.3), while 2.3 uses the legacy
 * {@code applyInvariantForceToPos} with a BODY-axes COM offset (pos = BODY axes on BOTH versions;
 * bytecode + native KrunchJni64 disasm verified — the round-4 "2.3 = world axes" premise was a KDoc
 * misattribution).
 *
 * <p>Threading: all methods are called from the Minecraft server thread unless noted. Constraint/joint
 * creation callbacks are always marshaled back onto the server thread. Returned constraint ids are
 * opaque, version-specific, and only valid for removal through the same {@code ServerLevel} (dimension).
 */
public interface VsCompat {
    /** Human-readable VS API generation this implementation targets ("2.4" or "2.3"). */
    String version();

    // ---------------------------------------------------------------------------------------------
    // Lookup
    // ---------------------------------------------------------------------------------------------

    /** Loaded server ship managing the given shipyard position, or {@code null}. */
    @Nullable LoadedServerShip lookupLoadedShip(ServerLevel level, BlockPos pos);

    /** Loaded server ship by id in the given dimension, or {@code null}. */
    @Nullable LoadedServerShip lookupLoadedShipById(ServerLevel level, long shipId);

    /**
     * True if a ship with {@code shipId} still exists in the dimension (loaded OR unloaded).
     * Used to distinguish a temporarily unloaded ship from a permanently deleted ship.
     * Conservative default {@code true}: a provider that cannot probe unloaded ships must NOT cause
     * unloaded ids to be dropped (only a confirmed deletion should drop). Both shipped providers
     * override this with a loaded‖unloaded probe.
     */
    default boolean shipExistsById(final ServerLevel level, final long shipId) {
        return true;
    }

    /** All loaded ships in the dimension (never {@code null}; empty on failure). */
    Iterable<? extends Ship> getLoadedShips(ServerLevel level);

    /** All ships (loaded or not) in the dimension (never {@code null}; empty on failure). */
    Iterable<? extends Ship> getAllShips(ServerLevel level);

    /** Total ship count across all dimensions (0 on failure). */
    int getTotalShipCount(ServerLevel level);

    // ---------------------------------------------------------------------------------------------
    // Assembly
    // ---------------------------------------------------------------------------------------------

    /**
     * Assembles pre-validated world blocks into a new ship.
     *
     * @param worldBlocks non-empty, already filtered of shipyard positions, immutable copies
     * @param scale       uniform scale; on 2.3 applied via {@code VSCoreCommands.scaleShip} after assembly
     * @return the new ship, or {@code null} on failure
     */
    @Nullable ServerShip assemble(ServerLevel level, Set<BlockPos> worldBlocks, double scale);

    // ---------------------------------------------------------------------------------------------
    // Force-callback attachment
    // ---------------------------------------------------------------------------------------------

    /**
     * Registers FrontMine attachment classes / listeners. Called exactly once from
     * {@code FMLCommonSetupEvent#enqueueWork}. 2.4: {@code VsApi.registerAttachment} + blockstate info
     * provider. 2.3: installs the periodic {@code ShipForcesInducer} re-attach hook.
     */
    void registerAttachments();

    /**
     * Returns the persistent FrontMine controller for the ship, creating it (with config defaults) and
     * hooking it into the physics tick if absent. Never {@code null} on a healthy runtime; on total
     * reflection failure (2.3) returns a detached core whose forces will not tick (logged).
     */
    PhysObjectCore getOrCreatePhysObject(LoadedServerShip ship);

    // ---------------------------------------------------------------------------------------------
    // One-tick forces from the server thread (force already converted/clamped by the caller)
    // ---------------------------------------------------------------------------------------------

    /** World-direction force at a shipyard (model) position, or at the COM when {@code posInShipyard} is null. */
    void applyWorldForceToModelPos(ServerLevel level, long shipId, Vector3dc force, @Nullable Vector3dc posInShipyard);

    /**
     * World-direction force at a shipyard (model) position with a CALLER-SPECIFIED safety cap
     * instead of the global {@code maxForceNewtons} clamp (W2: rigid rope constraint path). The
     * force is already converted and capped by the caller; implementations must NOT re-apply the
     * global motor clamp, so a low custom {@code maxForceNewtons} cannot soften a rigid limit.
     */
    void applyWorldForceToModelPosCapped(
            ServerLevel level, long shipId, Vector3dc force, @Nullable Vector3dc posInShipyard, double maxMagnitude);

    /**
     * World-direction force at an offset from the COM, or at the COM when null.
     *
     * <p><b>Offset-space caveat (M1, round-6 audit; currently 0 gameplay callers):</b> the parameter is
     * DOCUMENTED as world axes, but the versions consume it differently — <b>2.4</b> passes it verbatim to
     * {@code gtpa.applyWorldForceToBodyPos}, which expects a <b>BODY-axes</b> offset (effective lever
     * {@code R·offset} on a rotated ship); <b>2.3</b> converts world→model→body (identity at scale 1, lever
     * divided by scale otherwise). Do NOT "simplify" the 2.3 conversion. If this path ever gains callers,
     * align 2.4 with a world→body conversion first.
     */
    void applyWorldForceToBodyPos(ServerLevel level, long shipId, Vector3dc force, @Nullable Vector3dc offsetFromCom);

    /**
     * <b>PHYSICS THREAD</b> (called from {@code PhysObjectCore.tick}, not the server thread): applies a
     * world-direction force AT the grab point, version-aware. The force is already clamped/finite-checked
     * by the caller; implementations must not re-clamp.
     *
     * <p>The legacy {@code PhysShip.applyInvariantForceToPos(f, pos)} takes {@code pos} = COM offset in
     * <b>BODY axes on BOTH versions</b> (bytecode of both published core impl jars + native KrunchJni64
     * disasm: the solver rotates the body offset by the ship quaternion itself and computes
     * {@code torque = rot(pos) × force}, force in WORLD axes). The round-4 premise "2.3 = world axes"
     * was a KDoc misattribution (the "world coordinates" doc belonged to
     * {@code applyRotDependentForceToPos}); feeding a world offset double-rotates the lever arm —
     * effective point {@code COM + R·r_world}, wrong torque on a rotated/flipped ship.
     * <ul>
     *   <li><b>2.3:</b> {@code applyInvariantForceToPos(f, anchorLocal − positionInShip)} — body offset,
     *       common API only (no reflection in the hot tick).</li>
     *   <li><b>2.4:</b> the 2.4-only {@code PhysShip.applyWorldForceToModelPos(f, anchorLocal)}, which
     *       subtracts {@code positionInModel} internally and hands the body offset to the same solver
     *       path — unambiguously the grab point.</li>
     * </ul>
     *
     * @param physShip    the physics-stage ship being ticked (already resolved by the caller; never null)
     * @param forceWorld  force direction/magnitude in world coordinates (finite, pre-clamped)
     * @param anchorLocal grab point in shipyard (model) coordinates (finite)
     */
    void applyWorldForceAtGrab(PhysShip physShip, Vector3dc forceWorld, Vector3dc anchorLocal);

    /**
     * Round 6/8: true when this VS version's native rope/distance constraint must be bypassed in favor
     * of the EXPLICIT one-way PD distance-spring force path ({@code PhysObjectCore} rope springs via
     * {@link #applyWorldForceAtGrab}).
     * <ul>
     *   <li><b>2.3 (Round 8):</b> {@code false} — native implicit {@code VSRopeConstraint} works when
     *       given mass-scaled near-rigid compliance ({@code <= 1e-5 / mass}, VS Tournament / VMod
     *       parity) and NO companion {@code VSPosDampingConstraint}. The round-6 "not enforced"
     *       symptom was caused by multi-ton ship masses (10–100+ t) sagging through soft compliance
     *       {@code 1e-5} plus the spurious companion damper.</li>
     *   <li><b>2.4:</b> {@code false} — native {@code VSDistanceJoint} with the same mass-scaled
     *       near-rigid compliance.</li>
     * </ul>
     * Retained as a reserve SPI flag (no reflection, no state); safe on any thread.
     */
    boolean requiresExplicitRopePd();

    // ---------------------------------------------------------------------------------------------
    // Constraints (2.3 VSConstraint) / joints (2.4 VSJoint)
    // ---------------------------------------------------------------------------------------------

    /**
     * Distance constraint between two local (model-space) points. A null ship id anchors that side to
     * the static world. On 2.3 mapped to {@code VSRopeConstraint} (slack below max, {@code min != max})
     * or {@code VSAttachmentConstraint} (fixed distance, {@code min == max}); a positive {@code damping}
     * adds a companion {@code VSPosDampingConstraint} ONLY for fixed-distance attachments (Round 8:
     * NEVER for {@code VSRopeConstraint}, matching VMod and VS Tournament). On 2.4 a
     * {@code VSDistanceJoint}. A finite positive {@code stiffness} maps to compliance
     * {@code max(1e-12, 1/stiffness)} on BOTH versions (Round 8: mass-scaled near-rigid compliance for
     * ropes); null stiffness keeps the near-rigid default compliance.
     *
     * @param onCreated invoked on the server thread with the constraint id (synchronously on 2.3,
     *                  marshaled from the physics thread on 2.4); may be null
     * @return true if creation was accepted
     */
    boolean createDistanceConstraint(
            ServerLevel level,
            @Nullable Long shipId0, Vector3dc localPos0,
            @Nullable Long shipId1, Vector3dc localPos1,
            float minDistance, float maxDistance,
            @Nullable Float stiffness, @Nullable Float damping,
            boolean serialized,
            @Nullable Consumer<Integer> onCreated
    );

    /**
     * Overload of {@link #createDistanceConstraint} accepting an optional per-constraint
     * {@code maxForce} cap (Newtons; {@code null} keeps the backend default). Used by ropes to
     * bound snap-taut impulses by reduced ship mass instead of the 1e10 N rigid ceiling.
     */
    default boolean createDistanceConstraint(
            final ServerLevel level,
            @Nullable final Long shipId0, final Vector3dc localPos0,
            @Nullable final Long shipId1, final Vector3dc localPos1,
            final float minDistance, final float maxDistance,
            @Nullable final Float stiffness, @Nullable final Float damping,
            @Nullable final Double maxForce,
            final boolean serialized,
            @Nullable final Consumer<Integer> onCreated
    ) {
        return createDistanceConstraint(level, shipId0, localPos0, shipId1, localPos1,
                minDistance, maxDistance, stiffness, damping, serialized, onCreated);
    }

    /**
     * Updates an existing distance constraint/joint in place (R3: rope length changes driven by the
     * winch). The anchors, limits and softness are replaced with the given values; the constraint
     * keeps its identity where the backend supports it.
     * <ul>
     *   <li>2.4: {@code GTPA.updateJoint(VSJointAndId)} — the joint id is unchanged.</li>
     *   <li>2.3: constraints are immutable data, so this removes the old constraint (and its tracked
     *       companion) and creates a fresh one synchronously; the NEW id is returned.</li>
     * </ul>
     *
     * @return the constraint id to use going forward (same id on 2.4, possibly new on 2.3),
     *         or {@code -1} when the update failed (caller should drop and recreate)
     */
    int updateDistanceConstraint(
            ServerLevel level, int constraintId,
            @Nullable Long shipId0, Vector3dc localPos0,
            @Nullable Long shipId1, Vector3dc localPos1,
            float minDistance, float maxDistance,
            @Nullable Float stiffness, @Nullable Float damping
    );

    /**
     * Overload of {@link #updateDistanceConstraint} accepting an optional per-constraint
     * {@code maxForce} cap (Newtons; {@code null} keeps the backend default).
     */
    default int updateDistanceConstraint(
            final ServerLevel level, final int constraintId,
            @Nullable final Long shipId0, final Vector3dc localPos0,
            @Nullable final Long shipId1, final Vector3dc localPos1,
            final float minDistance, final float maxDistance,
            @Nullable final Float stiffness, @Nullable final Float damping,
            @Nullable final Double maxForce
    ) {
        return updateDistanceConstraint(level, constraintId, shipId0, localPos0, shipId1, localPos1,
                minDistance, maxDistance, stiffness, damping);
    }

    /**
     * Hinge (revolute) constraint: coincident points + aligned hinge axes (local X of each orientation).
     * On 2.3 composed from {@code VSAttachmentConstraint} (fixedDistance 0) +
     * {@code VSHingeOrientationConstraint}; on 2.4 a {@code VSRevoluteJoint}.
     */
    boolean createHingeConstraint(
            ServerLevel level,
            @Nullable Long shipId0, Vector3dc localPos0, Quaterniondc localRot0,
            @Nullable Long shipId1, Vector3dc localPos1, Quaterniondc localRot1,
            boolean serialized,
            @Nullable Consumer<Integer> onCreated
    );

    /**
     * Rigid orientation + position lock. On 2.3 composed from {@code VSAttachmentConstraint} +
     * {@code VSFixedOrientationConstraint}; on 2.4 a {@code VSFixedJoint}.
     */
    boolean createFixedOrientationConstraint(
            ServerLevel level,
            @Nullable Long shipId0, Vector3dc localPos0, Quaterniondc localRot0,
            @Nullable Long shipId1, Vector3dc localPos1, Quaterniondc localRot1,
            boolean serialized,
            @Nullable Consumer<Integer> onCreated
    );

    /**
     * Damps relative velocity of two local points. On 2.3 a {@code VSPosDampingConstraint}; on 2.4
     * approximated with a zero-length {@code VSDistanceJoint} carrying the damping coefficient.
     */
    boolean createPosDampingConstraint(
            ServerLevel level,
            @Nullable Long shipId0, Vector3dc localPos0,
            @Nullable Long shipId1, Vector3dc localPos1,
            double posDamping,
            @Nullable Consumer<Integer> onCreated
    );

    /** Removes a constraint/joint (and any companion constraints tracked for it) by id. */
    void removeConstraint(ServerLevel level, int constraintId);

    /**
     * W1 (defensive dedup): removes ORPHANED distance-type constraints/joints between the given ship
     * pair whose local anchors match the given points, BEFORE a rope joint is (re)created. A rope
     * strand rebuilt from {@code RopeSavedData} starts with {@code jointId=null} and knows nothing
     * about a constraint a previous session / dimension unload may have left between the same ships;
     * without this sweep the recreation would leave TWO constraints, the stale one never updated or
     * removed (residual tension after sever, doubled limit force).
     * <ul>
     *   <li>2.3: the game-stage constraint store is server-global and outlives a dimension unload;
     *       constraints are matched by ship pair (either order) + type (ROPE/ATTACHMENT only) +
     *       local-anchor equality, so another strand's live joint between the same ships (different
     *       holders) is never touched. Whether 2.3 also PERSISTS constraints across a full world
     *       reload is version-dependent (2.3.0-beta.9 pipeline serialization carries ships only —
     *       javap-verified); the sweep is safe either way. Requires runtime confirmation, see
     *       docs/mechanics/ROPE.md.</li>
     *   <li>2.4: no-op — rope joints are created with {@code serialized=false} (never persisted) and
     *       the per-dimension physics pipeline tears down with the level.</li>
     * </ul>
     * Server thread only; a missing reflection handle degrades to a logged no-op (returns 0).
     *
     * @return the number of orphaned constraints removed (0 when none / unsupported)
     */
    int removeOrphanedDistanceConstraints(
            ServerLevel level,
            @Nullable Long shipId0, Vector3dc localPos0,
            @Nullable Long shipId1, Vector3dc localPos1
    );

    // ---------------------------------------------------------------------------------------------
    // Teleport
    // ---------------------------------------------------------------------------------------------

    /** Teleports a ship; inputs pre-validated by the caller. Returns false if unsupported/failed. */
    boolean teleportShip(
            ServerLevel level,
            ServerShip ship,
            Vector3dc newWorldPos,
            Quaterniondc newRotation,
            Vector3dc newVelocity,
            Vector3dc newOmega,
            @Nullable Double newScale
    );
}