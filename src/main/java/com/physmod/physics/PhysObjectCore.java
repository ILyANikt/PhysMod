package com.physmod.physics;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.physmod.config.PhysModServerConfig;
import com.physmod.physics.compat.VsCompat;
import com.physmod.physics.compat.VsCompatProvider;
import org.jetbrains.annotations.Nullable;
import org.joml.Matrix3dc;
import org.joml.Matrix4d;
import org.joml.Quaterniondc;
import org.joml.Vector3d;
import org.joml.Vector3dc;
import org.valkyrienskies.core.api.ships.PhysShip;

import java.util.Iterator;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Version-neutral core of the FrontMine ship attachment: persistent damping state plus a thread-safe
 * force command queue, drained on the VS2 60 Hz physics thread.
 *
 * <p>This class deliberately references ONLY VS API that is byte-for-byte identical in Valkyrien Skies
 * 2.3.0-beta.9 and 2.4.11 (verified against published jars), plus FrontMine's own version-neutral compat SPI:
 * <ul>
 *   <li>{@link PhysShip} legacy force dictionary: {@code applyInvariantForce}, {@code applyInvariantTorque},
 *       {@code applyInvariantForceToPos}, {@code applyRotDependentForceToPos} (WARNING-deprecated in 2.4,
 *       but present in both). The {@code ...ToPos} offset is BODY-axes in BOTH versions; the remaining
 *       cross-version divergence is the scale≠1 force factor on {@code applyRotDependentForceToPos}
 *       (see the caveat below).</li>
 *   <li>{@code PhysShip.getTransform()} / {@code isStatic()} and {@code ShipTransform} getters.</li>
 *   <li>{@link VsCompat#applyWorldForceAtGrab} — force AT a point, routed through the SPI (2.4 uses the
 *       dedicated {@code applyWorldForceToModelPos}, absent on 2.3; 2.3 uses the legacy body-offset call).</li>
 * </ul>
 * It must NEVER reference 2.4-only types ({@code ShipPhysicsListener}, {@code PhysLevel},
 * {@code PhysShip.getVelocity()/getMass()/...}) because it is also loaded on VS 2.3, where those do not exist.
 *
 * <p>Force application semantics (verified against {@code PhysShipImpl} bytecode of BOTH published cores
 * AND the native {@code KrunchJni64} solver disassembly):
 * <ul>
 *   <li>{@code applyInvariantForce(f)} — world-direction force at the center of mass (identical in both).</li>
 *   <li>{@code applyInvariantForceToPos(f, pos)} — world-direction force at a COM offset with
 *       <b>{@code pos} = BODY axes on BOTH versions</b> (2.3 queues the offset raw into
 *       {@code addInvariantForceAtPosToNextPhysTick}; 2.4 delegates to {@code applyWorldForceToBodyPos},
 *       which queues it raw for the body-local solver). The native solver itself rotates the body offset
 *       by the ship quaternion and computes {@code torque = rot(pos) × force} (force stays WORLD).
 *       Passing a WORLD offset double-rotates the lever arm — effective point {@code COM + R·r_world},
 *       wrong torque on a rotated/flipped ship. The round-4 premise "pos-space changed between versions"
 *       was FALSE (the api KDoc "world coordinates" belonged to {@code applyRotDependentForceToPos}).
 *       Correct body offset = {@code modelPos − transform.getPositionInShip()}. Force-at-point from the
 *       physics tick goes through {@link VsCompat#applyWorldForceAtGrab} (2.4 has a dedicated
 *       model-pos method; 2.3 uses the legacy call with the body offset).</li>
 *   <li>{@code applyRotDependentForceToPos(f, pos)} — ship-frame force rotated to world internally,
 *       {@code pos} = BODY-axes offset from the center of mass (2.4 delegates this to {@code applyBodyForce}).</li>
 *   <li>{@code applyInvariantTorque(t)} — world-frame torque (identical in both).</li>
 * </ul>
 *
 * <p><b>Scale≠1 caveat:</b> the semantics above diverge between versions for a scaled ship on the
 * {@code applyRotDependentForceToPos} path (the {@code MODEL_FORCE} command). On 2.4 that method delegates
 * to {@code applyBodyForce}, which additionally multiplies the force by the ship scale
 * ({@code scaling.x * scaling.y * scaling.z}, i.e. scale³ for uniform scale) via {@code scaleForceToWorld}
 * before rotating it to world; 2.3 applies no such scale factor. The world-direction paths
 * ({@code applyInvariantForce} / {@code applyInvariantForceToPos}) are unscaled in both. The native solver
 * rotates the {@code pos} offset but does NOT scale it, so the torque lever arm of a force-at-point is in
 * model units (excludes the ship scale) — identical on both versions, since 2.4's
 * {@code applyWorldForceToModelPos} lands in the same body offset. Callers relying on
 * version-identical {@code MODEL_FORCE} behavior must therefore assume scale 1 (or compensate for the extra
 * scale factor on 2.4).
 *
 * <p><b>Continuous HANDLE springs (bug 7 fix):</b> {@link #putHandleSpring} registers an ephemeral
 * PD spring (player UUID -&gt; shipyard anchor + world goal) that {@link #tick} applies EVERY physics
 * tick (60 Hz) as a continuous world force at the anchor point — NOT a one-tick impulse. This is the
 * version-neutral implementation of the FIX_PLAN "Вариант A" recipe: the goal is refreshed on the
 * server thread (20 Hz, volatile publication), the physics thread computes
 * {@code F = stiffness*(goal - pointWorld) - damping*vPoint} with {@code vPoint = v + omega × r}
 * (the POINT velocity, required for angular stability), clamps to {@code handleMaxForce} and applies
 * it AT the grab point through {@link VsCompat#applyWorldForceAtGrab} (2.4
 * {@code applyWorldForceToModelPos(F, anchorLocal)}, 2.3 {@code applyInvariantForceToPos(F, bodyOffset)}
 * with {@code bodyOffset = anchorLocal − positionInShip}; pos = BODY axes on BOTH versions — the
 * round-4 world-offset call double-rotated the lever arm on 2.3, giving wrong torque on a rotated
 * ship, retro-fixed 2026-12-02). Springs are
 * transient (never serialized); they die with the ship and are removed explicitly on hold release.
 * As a backstop (W1), each spring carries a volatile {@code lastPublishNanos} clock and the physics
 * thread drops any spring whose goal has not refreshed for &gt;500 ms, so a release that failed to
 * detach (ship-lookup miss / cross-dimension move) can never leave a ghost force pulling the ship.
 *
 * <p><b>Explicit ROPE PD springs (round 6, VS 2.3):</b> {@link #putRopeSpring} registers an ephemeral
 * one-way distance-spring (strand UUID -&gt; this ship's model anchor + a far-endpoint world snapshot)
 * that {@link #tick} applies EVERY physics tick as a world force AT the anchor through
 * {@link VsCompat#applyWorldForceAtGrab} — the SAME proven path as the HANDLE spring. It exists because
 * the user's custom VS 2.3.0-beta.9 build does not enforce the native {@code VSRopeConstraint} (the rope
 * renders but never holds/pulls); {@code VsCompat.requiresExplicitRopePd()} routes 2.3 here and 2.4 keeps
 * its native {@code VSDistanceJoint}. The server publishes the far endpoint at 20 Hz (game stage); the
 * physics thread re-evaluates against its own fresh transform at 60 Hz. {@code F = k_eff*stretch +
 * c*sepVelAlongAxis}, clamped to {@code [0, rope.pdMaxForce]} (one-way: never pushes), with {@code k_eff}
 * and near-critical {@code c} adaptively bounded by the reduced mass for explicit-scheme stability
 * (see {@link #ROPE_PD_FEEDBACK_DT}). Springs are transient (never serialized), TTL-bound (500 ms), and
 * removed explicitly on sever/detach/dormancy. {@link #getRopeSpringForce} exposes the last applied
 * magnitude for the server's periodic diagnostic log.
 *
 * <p>Thread contract:
 * <ul>
 *   <li>{@link #enqueueWorldForce} / {@link #enqueueModelForce} / {@link #enqueueWorldTorque}, the damping
 *       setters and {@link #putHandleSpring} / {@link #removeHandleSpring} / {@link #putRopeSpring} /
 *       {@link #removeRopeSpring} are called on the server thread.</li>
 *   <li>{@link #tick} executes on the VS2 physics thread and MUST NOT touch Minecraft Level/Entity state.
 *       Velocity/omega/mass/inertia are supplied by the version-specific adapter: from the physics-stage
 *       {@code PhysShip} on 2.4, from the game-stage {@code Ship} snapshot on 2.3 (where {@code PhysShip}
 *       does not expose them; handle damping then uses a ≤50 ms stale snapshot, same as generic damping).</li>
 * </ul>
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public class PhysObjectCore {
    private static final int MAX_PENDING_COMMANDS = 128;
    private static final double PHYS_HZ = 60.0;
    private static final double PHYS_DT = 1.0 / PHYS_HZ;
    /**
     * W1 self-TTL: a HANDLE spring whose world goal has not been refreshed for this long is dead and
     * is dropped on the physics thread. The server publishes goals at 20 Hz (every 50 ms), so 500 ms
     * = 10 missed publications = a hold that stopped updating (cross-dimension ship move, a detach
     * that no-op'd on a ship-lookup miss, or a vanished holder). {@code System.nanoTime()} is a pure
     * clock read — allowed on the physics thread (it touches no Minecraft state).
     */
    private static final long HANDLE_SPRING_TTL_NANOS = 500_000_000L;
    /**
     * Round 6: self-TTL for an explicit ROPE PD spring whose far-endpoint snapshot stopped refreshing.
     * Same 500 ms backstop as HANDLE (server publishes at 20 Hz while the strand is alive); a sever /
     * dormancy / dimension move that failed to remove the spring explicitly can never leave a ghost
     * force pulling the ship. {@code System.nanoTime()} is a pure clock read (physics-thread safe).
     */
    private static final long ROPE_SPRING_TTL_NANOS = 500_000_000L;
    /**
     * Round 6: game-stage publication period (seconds) of the rope PD far endpoint on VS 2.3. The
     * server thread republishes the other anchor / velocity / mass once per game tick (20 Hz); the
     * physics thread (60 Hz) re-evaluates the spring against its OWN fresh transform every tick. The
     * explicit-scheme stability clamps below are derived from this feedback period:
     * <ul>
     *   <li>{@code k_eff <= m_eff / dt^2} (= 400·m_eff at 20 Hz) — keeps the relative-mode natural
     *       frequency {@code sqrt(k_eff/m_eff) <= 1/dt = 20 rad/s}, so {@code omega*dt <= 1 < 2}
     *       (explicit Euler stability bound) with a 4× margin on the squared bound;</li>
     *   <li>{@code c <= m_eff / dt} (= 20·m_eff) — keeps the damping velocity decay
     *       {@code c*dt/m_eff <= 1 < 2} (no sign reversal), i.e. at most half the explicit damping bound.</li>
     * </ul>
     * The own-anchor P-feedback is actually 60 Hz (fresh transform each physics tick, exactly like the
     * HANDLE spring); the 20 Hz bound is the conservative worst case for the coupled relative mode.
     */
    private static final double ROPE_PD_FEEDBACK_DT = 0.05;
    /** Degenerate-axis guard for the rope PD (blocks). */
    private static final double ROPE_EPS = 1.0e-6;
    /** Self-TTL for a unilateral rope axial damper (mirrors HANDLE/PD 500 ms backstop). */
    private static final long ROPE_DAMPER_TTL_NANOS = 500_000_000L;
    /** Taut activation margin (blocks): damper activates only when dist >= maxLength - 0.08. */
    private static final double ROPE_DAMPER_TAUT_MARGIN = 0.08;
    /** Minimum separating axial speed (m/s) before damping engages (zero force when slack/approaching). */
    private static final double ROPE_DAMPER_MIN_SEP_VEL = 0.05;
    /** Underdamped-near-critical damping ratio zeta for c_crit = 2 * zeta * sqrt(k * m_eff). */
    private static final double ROPE_DAMPER_ZETA = 0.65;
    /** Max fraction of relative momentum removed per feedback window (guarantees zero overshoot / zero energy injection). */
    private static final double ROPE_DAMPER_IMPULSE_FRAC = 0.5;

    private volatile double linearDamping;
    private volatile double angularDamping;

    @JsonIgnore
    private transient final ConcurrentLinkedQueue<ForceCommand> pendingCommands = new ConcurrentLinkedQueue<>();

    @JsonIgnore
    private transient final AtomicInteger pendingCount = new AtomicInteger(0);

    /**
     * Ephemeral continuous HANDLE springs (bug 7), keyed by holding player UUID. Server thread writes
     * (put/remove + volatile goal swaps); physics thread iterates. Never serialized: holds are TTL-bound
     * (20 ticks) and must not survive a world reload. Empty for ships nobody holds → the physics-tick
     * fast path is a single {@code isEmpty()} check.
     */
    @JsonIgnore
    private transient final ConcurrentHashMap<UUID, HandleSpring> handleSprings = new ConcurrentHashMap<>();

    /**
     * Round 6: ephemeral explicit ROPE PD distance-springs (VS 2.3 only), keyed by the strand's UUID.
     * Server thread writes (put/remove + volatile immutable-goal swaps); physics thread iterates and
     * applies a one-way pull toward the far endpoint every physics tick. Never serialized: ropes are
     * TTL-bound and rebuilt by {@code RopeManager} from {@code RopeSavedData} on reload. Empty on 2.4
     * (native joint) and for ships with no rope → the physics-tick fast path is a single isEmpty() check.
     */
    @JsonIgnore
    private transient final ConcurrentHashMap<UUID, RopeSpring> ropeSprings = new ConcurrentHashMap<>();

    /**
     * Unilateral axial velocity dampers for rope strands (VS 2.3 companion to native VSRopeConstraint),
     * keyed by strand UUID. Activates ONLY when taut ({@code dist >= maxLength - 0.08}) AND separating
     * ({@code relVelAlongAxis > 0.05} m/s); strictly zero force when slack or approaching. Never
     * serialized; TTL-bound (500 ms) and removed explicitly on joint destroy / same-ship / dormant /
     * level unload.
     */
    @JsonIgnore
    private transient final ConcurrentHashMap<UUID, RopeDamper> ropeDampers = new ConcurrentHashMap<>();

    public PhysObjectCore() {
        this.linearDamping = 0.0;
        this.angularDamping = 0.0;
    }

    public double getLinearDamping() {
        return linearDamping;
    }

    public void setLinearDamping(final double linearDamping) {
        this.linearDamping = sanitizeDamping(linearDamping);
    }

    public double getAngularDamping() {
        return angularDamping;
    }

    public void setAngularDamping(final double angularDamping) {
        this.angularDamping = sanitizeDamping(angularDamping);
    }

    public void enqueueWorldForce(final Vector3dc force, @Nullable final Vector3dc posInShipyard) {
        enqueue(ForceCommand.Mode.WORLD_FORCE, force, posInShipyard, PhysModServerConfig.getMaxForceNewtons());
    }

    /**
     * Explicit-cap variant (W2, rigid rope constraint): the caller supplies the safety cap instead
     * of the global {@code maxForceNewtons} clamp, so a low custom motor clamp cannot soften a
     * rigid constraint impulse. Same queue / physics-thread drain as the standard variant.
     */
    public void enqueueWorldForce(final Vector3dc force, @Nullable final Vector3dc posInShipyard, final double maxMagnitude) {
        enqueue(ForceCommand.Mode.WORLD_FORCE, force, posInShipyard, maxMagnitude);
    }

    public void enqueueModelForce(final Vector3dc force, @Nullable final Vector3dc posInShipyard) {
        enqueue(ForceCommand.Mode.MODEL_FORCE, force, posInShipyard, PhysModServerConfig.getMaxForceNewtons());
    }

    public void enqueueWorldTorque(final Vector3dc torque) {
        enqueue(ForceCommand.Mode.WORLD_TORQUE, torque, null, PhysModServerConfig.getMaxTorqueNewtonMeters());
    }

    /**
     * Registers or refreshes a continuous HANDLE PD spring for a holding player (server thread).
     * The shipyard anchor is fixed for the lifetime of the spring; the world goal is volatile-published
     * on every call (20 Hz server tick). Applied every physics tick by {@link #tick} until
     * {@link #removeHandleSpring}. Non-finite inputs are ignored.
     *
     * @param playerId    holding player UUID (spring key; one spring per player per ship)
     * @param anchorLocal grab point in shipyard (model) coordinates
     * @param goalWorld   desired grab-point position in world coordinates
     */
    public void putHandleSpring(final UUID playerId, final Vector3dc anchorLocal, final Vector3dc goalWorld) {
        if (playerId == null || !anchorLocal.isFinite() || !goalWorld.isFinite()) {
            return;
        }
        HandleSpring spring = handleSprings.get(playerId);
        if (spring == null) {
            spring = new HandleSpring(new Vector3d(anchorLocal));
            final HandleSpring existing = handleSprings.putIfAbsent(playerId, spring);
            if (existing != null) {
                spring = existing;
            }
        }
        spring.goalWorld = new Vector3d(goalWorld); // immutable swap: physics thread reads the old copy safely
        spring.lastPublishNanos = System.nanoTime(); // W1 self-TTL: refresh the staleness clock on every publication
    }

    /** Removes a player's HANDLE spring (server thread). No-op when absent. */
    public void removeHandleSpring(final UUID playerId) {
        if (playerId != null) {
            handleSprings.remove(playerId);
        }
    }

    /**
     * Round 6: registers or refreshes one end of an explicit ROPE PD distance-spring on this ship
     * (server thread, 20 Hz). The spring pulls THIS ship's anchor toward the far endpoint whenever the
     * live separation exceeds {@code maxLength} (one-way: a rope never pushes). Applied every physics
     * tick by {@link #tick} until {@link #removeRopeSpring} (or the 500 ms self-TTL). The far-endpoint
     * data is published as a single immutable snapshot (atomic volatile swap) so the physics thread
     * never sees a torn mix of anchor/velocity/length. Non-finite inputs are ignored.
     *
     * @param ropeId            strand UUID (spring key; one spring per strand per ship)
     * @param anchorLocal       this ship's rope anchor in shipyard (model) coordinates
     * @param otherAnchorWorld  far endpoint anchor in world coordinates (game-stage snapshot)
     * @param otherPointVelocity far endpoint POINT velocity in world axes (v + omega×r; zero for a
     *                          static-world end)
     * @param otherMass         far ship mass (kg); 0 for a static-world end
     * @param otherStatic       true when the far end is the static world / a static ship (no far force)
     * @param maxLength         physical rope length (slew-limited physLength); pull only beyond this
     */
    public void putRopeSpring(
            final UUID ropeId, final Vector3dc anchorLocal, final Vector3dc otherAnchorWorld,
            final Vector3dc otherPointVelocity, final double otherMass, final boolean otherStatic,
            final double maxLength
    ) {
        if (ropeId == null || !anchorLocal.isFinite() || !otherAnchorWorld.isFinite()
                || !otherPointVelocity.isFinite() || !Double.isFinite(maxLength) || maxLength <= 0.0
                || !Double.isFinite(otherMass) || otherMass < 0.0) {
            return;
        }
        // Immutable snapshot: defensive copies, never mutated after publication (physics thread reads
        // the old copy safely while the server swaps in a new one).
        final RopeGoal goal = new RopeGoal(
                new Vector3d(anchorLocal), new Vector3d(otherAnchorWorld), new Vector3d(otherPointVelocity),
                otherMass, otherStatic, maxLength);
        final RopeSpring spring = ropeSprings.computeIfAbsent(ropeId, id -> new RopeSpring(goal));
        spring.goal = goal;
        spring.lastPublishNanos = System.nanoTime(); // self-TTL: refresh the staleness clock
    }

    /** Removes a strand's ROPE PD spring from this ship (server thread). No-op when absent. */
    public void removeRopeSpring(final UUID ropeId) {
        if (ropeId != null) {
            ropeSprings.remove(ropeId);
        }
    }

    /**
     * Round 6 diagnostic: last force magnitude (N) the physics thread applied for this strand's rope
     * spring (0 when slack / absent). Volatile read — safe from the server thread for periodic logging.
     */
    public double getRopeSpringForce(final UUID ropeId) {
        if (ropeId == null) {
            return 0.0;
        }
        final RopeSpring spring = ropeSprings.get(ropeId);
        return spring != null ? spring.lastForceMag : 0.0;
    }

    /**
     * Registers or refreshes a unilateral axial velocity damper for one end of a rope strand
     * (server thread, 20 Hz). Runs at 60 Hz on the physics thread alongside the native VS 2.3
     * {@code VSRopeConstraint} (which has no damping term): damps ONLY outward separating velocity
     * when the rope is taut ({@code dist >= maxLength - 0.08} and {@code relVelAlongAxis > 0.05} m/s),
     * preventing snap-taut shock without ever dragging slack ships or injecting energy.
     */
    public void putRopeDamper(
            final UUID ropeId, final Vector3dc anchorLocal, final Vector3dc otherAnchorWorld,
            final Vector3dc otherPointVelocity, final double otherMass, final boolean otherStatic,
            final double maxLength, final double stiffness, final double maxForce
    ) {
        if (ropeId == null || anchorLocal == null || otherAnchorWorld == null || otherPointVelocity == null) {
            return;
        }
        final Vector3d anchorCopy = new Vector3d(anchorLocal);
        final Vector3d otherAnchorCopy = new Vector3d(otherAnchorWorld);
        final Vector3d otherVelCopy = new Vector3d(otherPointVelocity);
        if (!anchorCopy.isFinite() || !otherAnchorCopy.isFinite() || !otherVelCopy.isFinite()
                || !Double.isFinite(otherMass) || otherMass < 0.0
                || !Double.isFinite(maxLength) || maxLength <= 0.0
                || !Double.isFinite(stiffness) || stiffness <= 0.0
                || !Double.isFinite(maxForce) || maxForce <= 0.0) {
            return;
        }
        final RopeDamperGoal goal = new RopeDamperGoal(
                anchorCopy, otherAnchorCopy, otherVelCopy,
                otherMass, otherStatic, maxLength, stiffness, maxForce);
        final RopeDamper damper = ropeDampers.computeIfAbsent(ropeId, id -> new RopeDamper(goal));
        damper.goal = goal;
        damper.lastPublishNanos = System.nanoTime();
    }

    /** Removes a strand's unilateral axial damper from this ship (server thread). No-op when absent. */
    public void removeRopeDamper(final UUID ropeId) {
        if (ropeId != null) {
            ropeDampers.remove(ropeId);
        }
    }

    /** Diagnostic readback: last axial damping force magnitude (N) applied for this strand (0 when idle). */
    public double getRopeDamperForce(final UUID ropeId) {
        if (ropeId == null) {
            return 0.0;
        }
        final RopeDamper damper = ropeDampers.get(ropeId);
        return damper != null ? damper.lastForceMag : 0.0;
    }

    private void enqueue(
            final ForceCommand.Mode mode,
            final Vector3dc vector,
            @Nullable final Vector3dc pos,
            final double maxMagnitude
    ) {
        if (!vector.isFinite() || (pos != null && !pos.isFinite())) {
            return;
        }
        if (pendingCount.incrementAndGet() > MAX_PENDING_COMMANDS) {
            pendingCount.decrementAndGet();
            return;
        }
        Vector3d clamped = new Vector3d(vector);
        VsBridge.clampMagnitude(clamped, maxMagnitude);
        Vector3d posCopy = pos != null ? new Vector3d(pos) : null;
        pendingCommands.add(new ForceCommand(mode, clamped, posCopy));
    }

    /**
     * Physics-thread tick: drains queued force commands, applies exponential linear/angular damping,
     * then applies any active continuous HANDLE springs (bug 7).
     *
     * @param velocity        linear velocity in world coordinates (physics stage on 2.4, game-stage snapshot on 2.3)
     * @param omegaWorld      angular velocity in world coordinates
     * @param mass            ship mass (&gt; 0 to enable linear damping)
     * @param momentOfInertia body-frame inertia tensor
     */
    public void tick(
            final PhysShip physShip,
            final Vector3dc velocity,
            final Vector3dc omegaWorld,
            final double mass,
            final Matrix3dc momentOfInertia
    ) {
        ForceCommand command;
        int processed = 0;
        while (processed < MAX_PENDING_COMMANDS && (command = pendingCommands.poll()) != null) {
            pendingCount.decrementAndGet();
            applyCommand(physShip, command);
            processed++;
        }

        if (physShip.isStatic()) {
            return;
        }

        double linDamp = this.linearDamping;
        if (linDamp > 0.0 && velocity.isFinite() && Double.isFinite(mass) && mass > 0.0) {
            // Exponential decay factor guarantees velocity never overshoots or reverses sign in a 1/60s step.
            double effectiveRate = (1.0 - Math.exp(-linDamp * PHYS_DT)) * PHYS_HZ;
            Vector3d dragForce = new Vector3d(velocity).mul(-effectiveRate * mass);
            if (dragForce.isFinite()) {
                physShip.applyInvariantForce(dragForce);
            }
        }

        double angDamp = this.angularDamping;
        if (angDamp > 0.0 && omegaWorld.isFinite() && momentOfInertia != null) {
            double effectiveRate = (1.0 - Math.exp(-angDamp * PHYS_DT)) * PHYS_HZ;
            Quaterniondc shipToWorldRot = physShip.getTransform().getShipToWorldRotation();
            // Transform omega to body frame, multiply by body inertia tensor I, then rotate back to world frame.
            Vector3d omegaBody = shipToWorldRot.transformInverse(new Vector3d(omegaWorld));
            Vector3d angMomentumBody = momentOfInertia.transform(omegaBody);
            Vector3d dragTorqueWorld = shipToWorldRot.transform(angMomentumBody).mul(-effectiveRate);
            if (dragTorqueWorld.isFinite()) {
                physShip.applyInvariantTorque(dragTorqueWorld);
            }
        }

        // Continuous HANDLE PD springs (bug 7): applied EVERY physics tick while a hold is active.
        if (!handleSprings.isEmpty()) {
            applyHandleSprings(physShip, velocity, omegaWorld, momentOfInertia);
        }

        // Round 6: explicit ROPE PD distance-springs (VS 2.3): applied EVERY physics tick while a rope
        // is attached. Same proven world-force path as HANDLE (applyWorldForceAtGrab at the anchor).
        if (!ropeSprings.isEmpty()) {
            applyRopeSprings(physShip, velocity, omegaWorld, mass);
        }

        // Unilateral axial velocity dampers for rope strands (VS 2.3 companion to native VSRopeConstraint):
        // damps only taut separating velocity at 60 Hz; zero force when slack or approaching.
        if (!ropeDampers.isEmpty()) {
            applyRopeDampers(physShip, velocity, omegaWorld, mass);
        }
    }

    /**
     * Physics-thread unilateral axial velocity damper for rope strands (runs alongside native
     * {@code VSRopeConstraint} on VS 2.3, which lacks an axial damping parameter).
     * <ul>
     *   <li>Active ONLY when taut ({@code dist >= maxLength - 0.08}) AND separating
     *       ({@code relVelAlongAxis > 0.05} m/s); strictly zero force when slack or approaching.</li>
     *   <li>Applies opposing axial damping force {@code F = min(maxForce, c_crit * relVelAlongAxis)}
     *       where {@code c_crit = 2.0 * 0.65 * sqrt(k * m_eff)}.</li>
     *   <li>Impulse-clamped so {@code F * dt <= 0.5 * m_eff * relVelAlongAxis} across the 20 Hz VS 2.3
     *       velocity snapshot window (and strictly {@code F * PHYS_DT <= 0.5 * mass * relVelAlongAxis}
     *       per 60 Hz tick), guaranteeing zero overshoot, zero sign reversal, and zero energy injection.</li>
     * </ul>
     */
    private void applyRopeDampers(
            final PhysShip physShip,
            final Vector3dc velocity,
            final Vector3dc omegaWorld,
            final double mass
    ) {
        if (velocity == null || omegaWorld == null || !Double.isFinite(mass) || mass <= 0.0) {
            return;
        }
        final Vector3d vel = new Vector3d(velocity);
        final Vector3d omega = new Vector3d(omegaWorld);
        if (!vel.isFinite() || !omega.isFinite()) {
            return;
        }
        final var transform = physShip.getTransform();
        final Matrix4d shipToWorld = new Matrix4d(transform.getShipToWorld());
        final Vector3d com = new Vector3d(transform.getPositionInWorld());
        final VsCompat compat = VsCompatProvider.get();
        final long now = System.nanoTime();
        final Iterator<RopeDamper> iterator = ropeDampers.values().iterator();
        while (iterator.hasNext()) {
            final RopeDamper damper = iterator.next();
            if (now - damper.lastPublishNanos > ROPE_DAMPER_TTL_NANOS) {
                damper.lastForceMag = 0.0;
                iterator.remove();
                continue;
            }
            final RopeDamperGoal g = damper.goal;
            if (g == null) {
                continue;
            }
            final Vector3d pointWorld = shipToWorld.transformPosition(g.anchorLocal(), new Vector3d());
            if (!pointWorld.isFinite()) {
                damper.lastForceMag = 0.0;
                continue;
            }
            final Vector3d delta = new Vector3d(g.otherAnchorWorld()).sub(pointWorld);
            final double dist = delta.length();
            if (!Double.isFinite(dist) || dist < ROPE_EPS || dist < g.maxLength() - ROPE_DAMPER_TAUT_MARGIN) {
                damper.lastForceMag = 0.0;
                continue;
            }
            final Vector3d n = delta.div(dist);
            final Vector3d r = new Vector3d(pointWorld).sub(com);
            final Vector3d vPoint = new Vector3d(vel).add(new Vector3d(omega).cross(r));
            final double relVelAlongAxis = new Vector3d(g.otherPointVelocity()).sub(vPoint).dot(n);
            if (!Double.isFinite(relVelAlongAxis) || relVelAlongAxis <= ROPE_DAMPER_MIN_SEP_VEL) {
                damper.lastForceMag = 0.0;
                continue;
            }
            double mEff = mass;
            if (!g.otherStatic() && g.otherMass() > 0.0 && Double.isFinite(g.otherMass())) {
                mEff = (mass * g.otherMass()) / (mass + g.otherMass());
            }
            if (!Double.isFinite(mEff) || mEff <= 0.0) {
                mEff = mass;
            }
            final double cCrit = 2.0 * ROPE_DAMPER_ZETA * Math.sqrt(g.stiffness() * mEff);
            double forceMag = Math.min(g.maxForce(), cCrit * relVelAlongAxis);
            // Zero-overshoot impulse clamp: bounds impulse to <= 0.5 * m_eff * relVel across a full
            // 20 Hz VS 2.3 game-stage velocity refresh window (3 physics ticks), which also guarantees
            // F * PHYS_DT <= 0.5 * mass * relVel per 60 Hz step and preserves equal-and-opposite force.
            final double maxImpulseForce = Math.min(
                    (ROPE_DAMPER_IMPULSE_FRAC * mEff * relVelAlongAxis) / ROPE_PD_FEEDBACK_DT,
                    (ROPE_DAMPER_IMPULSE_FRAC * mass * relVelAlongAxis) / PHYS_DT
            );
            if (forceMag > maxImpulseForce) {
                forceMag = maxImpulseForce;
            }
            if (Double.isFinite(forceMag) && forceMag > 0.0) {
                final Vector3d force = new Vector3d(n).mul(forceMag);
                if (force.isFinite() && force.lengthSquared() > 0.0) {
                    compat.applyWorldForceAtGrab(physShip, force, g.anchorLocal());
                    damper.lastForceMag = forceMag;
                } else {
                    damper.lastForceMag = 0.0;
                }
            } else {
                damper.lastForceMag = 0.0;
            }
        }
    }

    /**
     * Round 6: physics-thread explicit one-way ROPE PD distance-spring (VS 2.3, where the native
     * VSRopeConstraint is not enforced). Per spring:
     * <pre>
     *   pointWorld = shipToWorld * anchorLocal          (THIS ship's anchor, fresh every physics tick)
     *   delta      = otherAnchorWorld - pointWorld      (far endpoint = 20 Hz game-stage snapshot)
     *   dist       = |delta|;  if dist &lt;= maxLength -&gt; slack, no force (one-way rope)
     *   n          = delta / dist
     *   stretch    = dist - maxLength
     *   vPoint     = velocity + omega × r               (THIS anchor's point velocity; r = pointWorld - COM)
     *   sepVel     = (otherPointVelocity - vPoint) · n  (relative separating speed along the axis)
     *   m_eff      = otherStatic ? mass : mass*otherMass/(mass+otherMass)
     *   k_eff      = min(rope.pdStiffness, m_eff / dt^2)         (explicit-scheme stability clamp)
     *   c          = min(2*sqrt(k_eff*m_eff), m_eff / dt)        (near-critical, clamped for 20 Hz D)
     *   F          = clamp(k_eff*stretch + c*sepVel, 0, rope.pdMaxForce)
     *   apply F*n AT anchorLocal via VsCompat.applyWorldForceAtGrab (correct point + torque)
     * </pre>
     * The far endpoint is published by {@code RopeManager} symmetrically to BOTH ships, so the two
     * pulls are equal-and-opposite up to the 20 Hz publication skew (exactly opposite for a static-world
     * end). The D-term dissipates relative approach/separation along the axis; the {@code F >= 0} clamp
     * means the rope goes slack (never pushes) when the ends approach — no energy pump (the R3 bug).
     * Self-TTL drops a spring whose snapshot stopped refreshing (ghost rope after a failed sever).
     *
     * <p>Velocity/omega/mass come from the version adapter: physics-stage on 2.4 (unused here), the
     * game-stage {@code Ship} snapshot on 2.3 (≤50 ms stale, same as HANDLE damping). All reads are
     * finite-guarded; a non-finite snapshot skips the spring rather than injecting NaN.
     */
    private void applyRopeSprings(
            final PhysShip physShip,
            final Vector3dc velocity,
            final Vector3dc omegaWorld,
            final double mass
    ) {
        final double configK = PhysModServerConfig.getRopePdStiffness();
        final double forceCap = PhysModServerConfig.getRopePdMaxForce();
        if (!Double.isFinite(configK) || configK <= 0.0 || !Double.isFinite(forceCap) || forceCap <= 0.0) {
            return;
        }
        if (!velocity.isFinite() || !omegaWorld.isFinite() || !Double.isFinite(mass) || mass <= 0.0) {
            return;
        }
        final var transform = physShip.getTransform();
        final var shipToWorld = transform.getShipToWorld();
        final Vector3d com = new Vector3d(transform.getPositionInWorld());
        // Force-at-anchor through the same SPI as HANDLE (2.3 body offset, 2.4 model pos).
        // Safe volatile read: VsCompatProvider.init() ran in FMLCommonSetupEvent before any physics tick.
        final VsCompat compat = VsCompatProvider.get();
        final long now = System.nanoTime();
        final double invDtSq = 1.0 / (ROPE_PD_FEEDBACK_DT * ROPE_PD_FEEDBACK_DT);
        final double invDt = 1.0 / ROPE_PD_FEEDBACK_DT;
        final Iterator<RopeSpring> iterator = ropeSprings.values().iterator();
        while (iterator.hasNext()) {
            final RopeSpring spring = iterator.next();
            if (now - spring.lastPublishNanos > ROPE_SPRING_TTL_NANOS) {
                spring.lastForceMag = 0.0;
                iterator.remove(); // ghost rope: snapshot stopped refreshing
                continue;
            }
            final RopeGoal g = spring.goal; // volatile read; immutable, never mutated below
            if (g == null) {
                continue;
            }
            final Vector3d pointWorld = shipToWorld.transformPosition(g.anchorLocal(), new Vector3d());
            if (!pointWorld.isFinite()) {
                continue;
            }
            final Vector3d delta = new Vector3d(g.otherAnchorWorld()).sub(pointWorld);
            final double dist = delta.length();
            if (!Double.isFinite(dist) || dist <= g.maxLength() || dist < ROPE_EPS) {
                spring.lastForceMag = 0.0; // slack (or degenerate axis): one-way rope exerts nothing
                continue;
            }
            final Vector3d n = delta.div(dist);
            final double stretch = dist - g.maxLength();
            final Vector3d r = new Vector3d(pointWorld).sub(com);
            final Vector3d vPoint = new Vector3d(velocity).add(new Vector3d(omegaWorld).cross(r));
            final double sepVel = new Vector3d(g.otherPointVelocity()).sub(vPoint).dot(n);
            // Reduced mass of the two ends (ship mass alone for a static-world end).
            double mEff = mass;
            if (!g.otherStatic() && g.otherMass() > 0.0 && Double.isFinite(g.otherMass())) {
                mEff = (mass * g.otherMass()) / (mass + g.otherMass());
            }
            if (!Double.isFinite(mEff) || mEff <= 0.0) {
                mEff = mass;
            }
            // Explicit-scheme stability clamps (see ROPE_PD_FEEDBACK_DT): bound k and c by m_eff so a
            // light ship can never be launched by a stiff spring sampled at the 20 Hz game stage.
            final double kEff = Math.min(configK, mEff * invDtSq);
            final double c = Math.min(2.0 * Math.sqrt(kEff * mEff), mEff * invDt);
            double forceMag = kEff * stretch + c * sepVel;
            if (forceMag <= 0.0) {
                spring.lastForceMag = 0.0; // approaching fast enough that the net pull vanishes -> slack
                continue;
            }
            if (forceMag > forceCap) {
                forceMag = forceCap;
            }
            final Vector3d force = new Vector3d(n).mul(forceMag);
            if (force.isFinite() && force.lengthSquared() > 0.0) {
                compat.applyWorldForceAtGrab(physShip, force, g.anchorLocal());
                spring.lastForceMag = forceMag;
            } else {
                spring.lastForceMag = 0.0;
            }
        }
    }

    /**
     * Physics-thread continuous HANDLE force (FIX_PLAN "Вариант A", original Sable PD motor semantics):
     * per spring {@code F = stiffness*(goal - pointWorld) - damping*vPoint}, clamped to
     * {@code handleMaxForce}, applied as a world force AT the grab point via
     * {@link VsCompat#applyWorldForceAtGrab} (pos = BODY axes on both versions; see class javadoc).
     * The D-term uses the POINT velocity {@code v + omega × r} (not the COM velocity) — required for
     * angular stability; {@code r} stays in world axes (correct for the velocity cross product).
     * A single angular damping torque {@code -rate * I_world * omega} (original angular motor D) is
     * applied once per ship while at least one spring is active, so multiple holders do not stack it.
     *
     * <p>W1 self-TTL: springs whose goal stopped refreshing (&gt;{@link #HANDLE_SPRING_TTL_NANOS}) are
     * removed here on the physics thread, so a ghost spring (detach that no-op'd on a ship-lookup miss,
     * or a ship that moved dimension while held) can never keep pulling toward a frozen goal. The
     * angular torque clamp uses the same {@code handleMaxForce} value interpreted as N·m (Sable parity).
     */
    private void applyHandleSprings(
            final PhysShip physShip,
            final Vector3dc velocity,
            final Vector3dc omegaWorld,
            final Matrix3dc momentOfInertia
    ) {
        final double stiffness = PhysModServerConfig.getHandleStiffness();
        final double damping = PhysModServerConfig.getHandleDamping();
        final double maxForce = PhysModServerConfig.getHandleMaxForce();
        if (!Double.isFinite(stiffness) || !Double.isFinite(damping) || !Double.isFinite(maxForce) || maxForce <= 0.0) {
            return;
        }
        if (!velocity.isFinite() || !omegaWorld.isFinite()) {
            return;
        }
        final var transform = physShip.getTransform();
        final var shipToWorld = transform.getShipToWorld(); // S2: hoisted out of the per-spring loop
        final Vector3d com = new Vector3d(transform.getPositionInWorld());
        // Force-at-grab goes through the version SPI (2.4 dedicated model-pos method; 2.3 legacy call
        // with a BODY offset — pos = BODY axes on BOTH versions). Safe on the physics thread:
        // VsCompatProvider.init() runs in FMLCommonSetupEvent#enqueueWork before any server world (and
        // thus any VS physics tick) exists, so get() here is a plain volatile read — the lazy-init path
        // is unreachable at tick time.
        final VsCompat compat = VsCompatProvider.get();
        final long now = System.nanoTime(); // W1: single clock read for the whole pass (physics thread)
        final Iterator<HandleSpring> iterator = handleSprings.values().iterator();
        while (iterator.hasNext()) {
            final HandleSpring spring = iterator.next();
            // W1 self-TTL: drop a spring that stopped refreshing (ghost hold). ConcurrentHashMap's
            // values iterator removes by key; a concurrent server re-publish just re-creates it next
            // tick (benign, self-healing — the hold controller publishes every 50 ms while alive).
            if (now - spring.lastPublishNanos > HANDLE_SPRING_TTL_NANOS) {
                iterator.remove();
                continue;
            }
            final Vector3d goal = spring.goalWorld; // volatile read; never mutated below
            if (goal == null) {
                continue;
            }
            final Vector3d pointWorld = shipToWorld.transformPosition(spring.anchorLocal, new Vector3d());
            if (!pointWorld.isFinite()) {
                continue;
            }
            // r (world axes) is still needed for the D-term point velocity v + omega × r — correct as-is.
            final Vector3d r = new Vector3d(pointWorld).sub(com);
            final Vector3d vPoint = new Vector3d(velocity).add(new Vector3d(omegaWorld).cross(r));
            final Vector3d force = new Vector3d(goal).sub(pointWorld).mul(stiffness).sub(vPoint.mul(damping));
            VsBridge.clampMagnitude(force, maxForce);
            if (force.isFinite() && force.lengthSquared() > 0.0) {
                // Apply AT the grab point through the SPI. pos = BODY axes on BOTH versions: the old
                // shared applyInvariantForceToPos(force, r_world) double-rotated the world offset
                // (effective point COM + R·r_world, wrong torque on a rotated/flipped ship — the
                // "ignores axes" bug). The SPI uses anchorLocal: 2.4 applyWorldForceToModelPos,
                // 2.3 applyInvariantForceToPos(force, anchorLocal − positionInShip).
                compat.applyWorldForceAtGrab(physShip, force, spring.anchorLocal);
            }
        }

        // Angular damping torque: once per ship, only while a live spring remains (stale springs were
        // removed above, so an all-stale ship is no longer damped). Clamp = handleMaxForce as N·m.
        if (!handleSprings.isEmpty()) {
            final double angularRate = PhysModServerConfig.getHandleAngularDamping();
            if (angularRate > 0.0 && Double.isFinite(angularRate) && momentOfInertia != null) {
                final Quaterniondc rot = transform.getShipToWorldRotation();
                final Vector3d omegaBody = rot.transformInverse(new Vector3d(omegaWorld));
                final Vector3d angMomentumBody = momentOfInertia.transform(omegaBody);
                final Vector3d torque = rot.transform(angMomentumBody).mul(-angularRate);
                VsBridge.clampMagnitude(torque, maxForce);
                if (torque.isFinite() && torque.lengthSquared() > 0.0) {
                    physShip.applyInvariantTorque(torque);
                }
            }
        }
    }

    private static void applyCommand(final PhysShip physShip, final ForceCommand command) {
        // Common force dictionary: legacy PhysShip methods present in BOTH VS 2.3 and 2.4.
        // Offsets are relative to the center of mass; positionInShip is the COM in model coordinates.
        switch (command.mode()) {
            case WORLD_FORCE -> {
                if (command.posInShipyard() != null) {
                    // applyInvariantForceToPos takes pos = COM offset in BODY axes on BOTH VS 2.3 and
                    // 2.4 (bytecode + native KrunchJni64 disasm: the solver rotates the body offset by
                    // the ship quaternion itself and computes torque = rot(pos) × force; force stays
                    // WORLD). A world offset would be double-rotated (effective point COM + R·r_world)
                    // — wrong torque on a rotated/flipped ship. Body offset = model point − COM in
                    // model coordinates (same convention as MODEL_FORCE below). This queue is fed ONLY
                    // by VsCompat23 (on 2.4 VsBridge routes forces through GTPA directly).
                    Vector3d offset = new Vector3d(command.posInShipyard())
                            .sub(physShip.getTransform().getPositionInShip());
                    physShip.applyInvariantForceToPos(command.vector(), offset);
                } else {
                    physShip.applyInvariantForce(command.vector());
                }
            }
            case MODEL_FORCE -> {
                Vector3d offset = command.posInShipyard() != null
                        ? new Vector3d(command.posInShipyard()).sub(physShip.getTransform().getPositionInShip())
                        : new Vector3d();
                physShip.applyRotDependentForceToPos(command.vector(), offset);
            }
            case WORLD_TORQUE -> physShip.applyInvariantTorque(command.vector());
        }
    }

    private static double sanitizeDamping(final double value) {
        if (!Double.isFinite(value) || value < 0.0) {
            return 0.0;
        }
        return Math.min(value, 50.0);
    }

    private record ForceCommand(Mode mode, Vector3d vector, @Nullable Vector3d posInShipyard) {
        enum Mode {
            WORLD_FORCE,
            MODEL_FORCE,
            WORLD_TORQUE
        }
    }

    /**
     * One continuous HANDLE spring. {@code anchorLocal} is fixed at creation (defensive copy, never
     * mutated); {@code goalWorld} is volatile-swapped by the server thread every goal update and only
     * ever read (copied before arithmetic) by the physics thread. {@code lastPublishNanos} (W1) is the
     * volatile staleness clock: refreshed by the server on every {@link #putHandleSpring}, read by the
     * physics thread to drop a spring that stopped updating (see {@link #HANDLE_SPRING_TTL_NANOS}).
     */
    private static final class HandleSpring {
        final Vector3d anchorLocal;
        volatile Vector3d goalWorld;
        volatile long lastPublishNanos;

        HandleSpring(final Vector3d anchorLocal) {
            this.anchorLocal = anchorLocal;
            // Seed the clock so a spring is never seen as stale in the window between putIfAbsent and
            // the first goal publication (goalWorld is still null there, so the physics thread skips it).
            this.lastPublishNanos = System.nanoTime();
        }
    }

    /**
     * Round 6: one explicit ROPE PD spring end. {@code goal} is an immutable snapshot swapped atomically
     * by the server thread every publication (20 Hz); the physics thread reads it once per tick.
     * {@code lastPublishNanos} is the volatile self-TTL clock; {@code lastForceMag} is the volatile
     * diagnostic readback (last applied force magnitude, 0 when slack) for the server's periodic log.
     */
    private static final class RopeSpring {
        volatile RopeGoal goal;
        volatile long lastPublishNanos;
        volatile double lastForceMag;

        RopeSpring(final RopeGoal goal) {
            this.goal = goal;
            this.lastPublishNanos = System.nanoTime();
        }
    }

    /**
     * Round 6: immutable far-endpoint snapshot of a rope PD spring. All vectors are defensive copies
     * made on the server thread and NEVER mutated afterwards, so the physics thread can read them
     * without locking while the server swaps in a fresh snapshot. {@code anchorLocal} is this ship's
     * own rope anchor (model coords); the rest describes the far endpoint.
     */
    private record RopeGoal(
            Vector3d anchorLocal,
            Vector3d otherAnchorWorld,
            Vector3d otherPointVelocity,
            double otherMass,
            boolean otherStatic,
            double maxLength
    ) {
    }

    /** One unilateral axial velocity damper end (volatile snapshot + self-TTL + diagnostic readback). */
    private static final class RopeDamper {
        volatile RopeDamperGoal goal;
        volatile long lastPublishNanos;
        volatile double lastForceMag;

        RopeDamper(final RopeDamperGoal goal) {
            this.goal = goal;
            this.lastPublishNanos = System.nanoTime();
        }
    }

    /** Immutable far-endpoint snapshot for a unilateral rope axial damper. */
    private record RopeDamperGoal(
            Vector3d anchorLocal,
            Vector3d otherAnchorWorld,
            Vector3d otherPointVelocity,
            double otherMass,
            boolean otherStatic,
            double maxLength,
            double stiffness,
            double maxForce
    ) {
    }
}