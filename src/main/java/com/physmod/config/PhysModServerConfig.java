package com.physmod.config;

import com.physmod.PhysMod;
import com.physmod.network.ModNetwork;
import com.physmod.network.S2CServerConfigSyncPacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraftforge.common.ForgeConfigSpec;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.config.ModConfig;
import net.minecraftforge.fml.event.config.ModConfigEvent;
import net.minecraftforge.server.ServerLifecycleHooks;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * SERVER-type config: ALL gameplay tuning (W1, round-2 audit + runtime-edit requirement).
 *
 * <p>Forge config semantics (1.20.1, verified against fmlcore 47.4.x bytecode):
 * <ul>
 *   <li>{@link ModConfig.Type#COMMON} is loaded on both sides but <b>NOT synced</b> — each side
 *       reads its own global {@code config/frontmine-common.toml}. It now holds only infrastructure
 *       settings (ambient delivery: port, paths, library limits), see {@link PhysModCommonConfig}.</li>
 *   <li>{@link ModConfig.Type#SERVER} lives per-world ({@code <world>/serverconfig/frontmine-server.toml})
 *       and IS synced server&rarr;client during the login handshake ({@code ConfigSync}).</li>
 *   <li>Forge watches every loaded config file (NightConfig {@code FileWatcher} registered in
 *       {@code ConfigFileTypeHandler.reader}); editing the file at runtime fires
 *       {@link ModConfigEvent.Reloading} — {@link #bake()} then applies the new values WITHOUT a
 *       restart. Forge itself only syncs at login, so {@link #pushToClients} additionally re-syncs
 *       the changed file to connected players (S2C packet) to keep client-side gates identical.</li>
 * </ul>
 *
 * <p>Values read on BOTH sides (handle distance gates, rope render bounds) therefore always match
 * the server. Server-authoritative forces (handle PD, punch impulse, rope tension) live here too
 * so they are runtime-tunable per world.
 *
 * <p>Before the spec is loaded (title screen / pre-sync) the volatile caches hold the same
 * defaults as the spec, so reads are always safe.
 */
@Mod.EventBusSubscriber(modid = PhysMod.MOD_ID, bus = Mod.EventBusSubscriber.Bus.MOD)
public final class PhysModServerConfig {
    public static final ForgeConfigSpec SPEC;

    public static final ForgeConfigSpec.IntValue MAX_ASSEMBLE_BLOCKS;
    public static final ForgeConfigSpec.DoubleValue MAX_FORCE_NEWTONS;
    public static final ForgeConfigSpec.DoubleValue MAX_TORQUE_NEWTON_METERS;
    public static final ForgeConfigSpec.DoubleValue DEFAULT_LINEAR_DAMPING;
    public static final ForgeConfigSpec.DoubleValue DEFAULT_ANGULAR_DAMPING;

    public static final ForgeConfigSpec.IntValue PUNCH_COOLDOWN_TICKS;
    public static final ForgeConfigSpec.DoubleValue PUNCH_STRENGTH_MULTIPLIER;
    public static final ForgeConfigSpec.DoubleValue PUNCH_DOWNWARD_MULTIPLIER;
    public static final ForgeConfigSpec.DoubleValue PUNCH_BASE_STRENGTH;
    public static final ForgeConfigSpec.DoubleValue PUNCH_THIRD_LAW_FACTOR;

    public static final ForgeConfigSpec.DoubleValue HANDLE_MAX_FORCE;
    public static final ForgeConfigSpec.DoubleValue HANDLE_STIFFNESS;
    public static final ForgeConfigSpec.DoubleValue HANDLE_DAMPING;
    public static final ForgeConfigSpec.DoubleValue HANDLE_ANGULAR_DAMPING;
    public static final ForgeConfigSpec.DoubleValue HANDLE_MAX_RANGE;
    public static final ForgeConfigSpec.DoubleValue HANDLE_MODE1_LINK_DISTANCE;
    public static final ForgeConfigSpec.DoubleValue HANDLE_HOLD_FLOOR;
    public static final ForgeConfigSpec.DoubleValue HANDLE_HOLD_MAX;
    public static final ForgeConfigSpec.DoubleValue HANDLE_DROP_DISTANCE_SLACK;

    public static final ForgeConfigSpec.IntValue ROPE_MAX_LENGTH;
    public static final ForgeConfigSpec.DoubleValue ROPE_SEGMENT_LENGTH;
    public static final ForgeConfigSpec.DoubleValue ROPE_POINT_MASS;
    public static final ForgeConfigSpec.DoubleValue ROPE_STIFFNESS;
    public static final ForgeConfigSpec.DoubleValue ROPE_JOINT_STIFFNESS;
    public static final ForgeConfigSpec.DoubleValue ROPE_DAMPING;
    public static final ForgeConfigSpec.DoubleValue ROPE_VELOCITY_DAMPING;
    public static final ForgeConfigSpec.DoubleValue ROPE_STRETCH_PERCENT;
    public static final ForgeConfigSpec.DoubleValue ROPE_DRAG;
    public static final ForgeConfigSpec.DoubleValue ROPE_GRAVITY_Y;
    public static final ForgeConfigSpec.IntValue ROPE_WINCH_STEP_TICKS;
    public static final ForgeConfigSpec.DoubleValue ROPE_WINCH_STRESS_IMPACT;
    public static final ForgeConfigSpec.IntValue ROPE_KNOT_SPACING;
    public static final ForgeConfigSpec.DoubleValue ROPE_PD_STIFFNESS;
    public static final ForgeConfigSpec.DoubleValue ROPE_PD_MAX_FORCE;
    public static final ForgeConfigSpec.BooleanValue ROPE_DEBUG_LOG;

    public static final ForgeConfigSpec.BooleanValue PUSH_ENABLED;
    public static final ForgeConfigSpec.DoubleValue PUSH_PLAYER_MASS;
    public static final ForgeConfigSpec.DoubleValue PUSH_COEFFICIENT;
    public static final ForgeConfigSpec.DoubleValue PUSH_FRICTION;
    public static final ForgeConfigSpec.DoubleValue PUSH_MAX_IMPULSE;
    public static final ForgeConfigSpec.DoubleValue PUSH_MASS_THRESHOLD;
    public static final ForgeConfigSpec.IntValue PUSH_COOLDOWN_TICKS;

    public static final ForgeConfigSpec.IntValue AMBIENT_PLAY_MAX_SOUND_DISTANCE;
    public static final ForgeConfigSpec.DoubleValue AMBIENT_PLAY_FADE_OUT_SPEED;
    public static final ForgeConfigSpec.BooleanValue AMBIENT_PLAY_OCCLUSION_ENABLED;
    public static final ForgeConfigSpec.DoubleValue AMBIENT_PLAY_OCCLUSION_FACTOR;
    public static final ForgeConfigSpec.IntValue AMBIENT_PLAY_DEFAULT_MODE;
    public static final ForgeConfigSpec.IntValue AMBIENT_PLAY_MAX_ZONE_SPAN;
    public static final ForgeConfigSpec.IntValue AMBIENT_PLAY_MAX_PLAYLIST_TRACKS;

    public static final ForgeConfigSpec.BooleanValue LOOT_RING_ENABLED;
    public static final ForgeConfigSpec.IntValue LOOT_RING_COLOR;
    public static final ForgeConfigSpec.DoubleValue LOOT_RING_VISIBLE_RANGE;
    public static final ForgeConfigSpec.DoubleValue LOOT_PICKUP_RANGE;
    public static final ForgeConfigSpec.DoubleValue LOOT_RING_HIT_RADIUS;
    public static final ForgeConfigSpec.IntValue LOOT_CHARGE_TICKS;
    public static final ForgeConfigSpec.DoubleValue LOOT_PULSE_SPEED;
    public static final ForgeConfigSpec.DoubleValue LOOT_MIN_PLAYER_RESPAWN_RADIUS;

    public static final ForgeConfigSpec.BooleanValue LIGHTS_RETAIN_DISTANT_LIGHTS;
    public static final ForgeConfigSpec.IntValue LIGHTS_MAX_DISTANT_LIGHT_DISTANCE;
    public static final ForgeConfigSpec.BooleanValue LIGHTS_EXTEND_FOG_FOR_DISTANT_LIGHTS;

    public static final ForgeConfigSpec.IntValue CHEMLIGHT_BURN_DURATION_TICKS;
    public static final ForgeConfigSpec.DoubleValue CHEMLIGHT_LIGHT_RADIUS;
    public static final ForgeConfigSpec.DoubleValue CHEMLIGHT_LIGHT_INTENSITY;

    public static final ForgeConfigSpec.BooleanValue MAPGEN_ENABLED;
    public static final ForgeConfigSpec.IntValue MAPGEN_BLOCKS_PER_TICK;
    public static final ForgeConfigSpec.IntValue MAPGEN_MAX_ROOMS;
    public static final ForgeConfigSpec.IntValue MAPGEN_MAX_BLOCKS;
    public static final ForgeConfigSpec.IntValue MAPGEN_MAX_RADIUS;
    public static final ForgeConfigSpec.IntValue MAPGEN_LOOP_EDGES;
    public static final ForgeConfigSpec.IntValue MAPGEN_MAX_CAPTURE_AXIS;
    public static final ForgeConfigSpec.ConfigValue<String> MAPGEN_DEFAULT_ZONE;
    public static final ForgeConfigSpec.BooleanValue MAPGEN_NATIVE_ELEVATORS;
    public static final ForgeConfigSpec.BooleanValue MAPGEN_CREATE_ELEVATORS;
    public static final ForgeConfigSpec.BooleanValue MAPGEN_VS2_SHIPS;
    public static final ForgeConfigSpec.EnumValue<CommandBlockPolicy> MAPGEN_COMMAND_BLOCK_POLICY;

    /**
     * 13.5 PART L2-3: how mapgen paste treats command blocks inside a captured template. Placeholder
     * consumed by the L1 command-rewriter lane:
     * <ul>
     *   <li>{@code REWRITE} (default) — rewrite absolute coordinates / volume selectors under the
     *       placement rotation/mirror/shift so commands keep working at the new site;</li>
     *   <li>{@code VERBATIM} — paste the Command string unchanged (relative ~ ~ ~ commands only);</li>
     *   <li>{@code SKIP} — do not paste command-block content at all (safest for untrusted templates).</li>
     * </ul>
     */
    public enum CommandBlockPolicy {
        REWRITE,
        VERBATIM,
        SKIP
    }

    private static volatile int maxAssembleBlocks = 2048;
    private static volatile double maxForceNewtons = 1.0e8;
    private static volatile double maxTorqueNewtonMeters = 1.0e8;
    private static volatile double defaultLinearDamping = 0.0;
    private static volatile double defaultAngularDamping = 0.0;

    private static volatile int punchCooldownTicks = 3;
    private static volatile double punchStrengthMultiplier = 20.0;
    private static volatile double punchDownwardMultiplier = 0.175;
    private static volatile double punchBaseStrength = 1.0;
    private static volatile double punchThirdLawFactor = 0.0;

    private static volatile double handleMaxForce = 7000.0;
    private static volatile double handleStiffness = 1000.0;
    private static volatile double handleDamping = 50.0;
    private static volatile double handleAngularDamping = 4.5;
    private static volatile double handleMaxRange = 5.0;
    private static volatile double handleMode1LinkDistance = 2.2;
    private static volatile double handleHoldFloor = 2.0;
    private static volatile double handleHoldMax = 2.5;
    private static volatile double handleDropDistanceSlack = 4.0;

    private static volatile int ropeMaxLength = 128;
    private static volatile double ropeSegmentLength = 1.0;
    private static volatile double ropePointMass = 0.35;
    private static volatile double ropeStiffness = 150.0;
    private static volatile double ropeJointStiffness = 100000.0;
    private static volatile double ropeDamping = 10.0;
    private static volatile double ropeVelocityDamping = 18.0;
    private static volatile double ropeStretchPercent = 25.0;
    private static volatile double ropeDrag = 0.09;
    private static volatile double ropeGravityY = -11.0;
    private static volatile int ropeWinchStepTicks = 10;
    private static volatile double ropeWinchStressImpact = 4.0;
    private static volatile int ropeKnotSpacing = 1;
    private static volatile double ropePdStiffness = 5000.0;
    private static volatile double ropePdMaxForce = 1.0e6;
    private static volatile boolean ropeDebugLog = false;

    private static volatile boolean pushEnabled = true;
    private static volatile double pushPlayerMass = 75.0;
    private static volatile double pushCoefficient = 1.0;
    private static volatile double pushFriction = 0.5;
    private static volatile double pushMaxImpulse = 120.0;
    private static volatile double pushMassThreshold = 500.0;
    private static volatile int pushCooldownTicks = 2;

    private static volatile int ambientPlayMaxSoundDistance = 64;
    private static volatile double ambientPlayFadeOutSpeed = 0.02;
    private static volatile boolean ambientPlayOcclusionEnabled = true;
    private static volatile double ambientPlayOcclusionFactor = 0.4;
    private static volatile int ambientPlayDefaultMode = 0;
    private static volatile int ambientPlayMaxZoneSpan = 4096;
    private static volatile int ambientPlayMaxPlaylistTracks = 64;

    private static volatile boolean lootRingEnabled = true;
    private static volatile int lootRingColor = 0x55FFFF;
    private static volatile double lootRingVisibleRange = 16.0;
    private static volatile double lootPickupRange = 4.0;
    private static volatile double lootRingHitRadius = 0.25;
    private static volatile int lootChargeTicks = 12;
    private static volatile double lootPulseSpeed = 1.0;
    private static volatile double lootMinPlayerRespawnRadius = 0.0;

    private static volatile boolean lightsRetainDistantLights = true;
    private static volatile int lightsMaxDistantLightDistance = 512;
    private static volatile boolean lightsExtendFogForDistantLights = true;

    private static volatile int chemlightBurnDurationTicks = 2400;
    private static volatile double chemlightLightRadius = 3.4;
    private static volatile double chemlightLightIntensity = 0.38;

    private static volatile boolean mapgenEnabled = true;
    private static volatile int mapgenBlocksPerTick = 256;
    private static volatile int mapgenMaxRooms = 64;
    private static volatile int mapgenMaxBlocks = 200_000;
    private static volatile int mapgenMaxRadius = 256;
    private static volatile int mapgenLoopEdges = 4;
    private static volatile int mapgenMaxCaptureAxis = 128;
    private static volatile String mapgenDefaultZone = "core";
    private static volatile boolean mapgenNativeElevators = true;
    private static volatile boolean mapgenCreateElevators = true;
    private static volatile boolean mapgenVs2Ships = true;
    private static volatile CommandBlockPolicy mapgenCommandBlockPolicy = CommandBlockPolicy.REWRITE;

    /**
     * Re-entrancy guard for the runtime re-sync: applying a received S2C config sync fires
     * {@link ModConfigEvent.Reloading} on the SAME thread; without this guard the reload handler
     * would push the file back to clients (loop on a singleplayer/LAN host, where
     * {@code ServerLifecycleHooks.getCurrentServer()} is non-null in the client process).
     */
    private static final ThreadLocal<Boolean> REMOTE_APPLY = ThreadLocal.withInitial(() -> Boolean.FALSE);

    static {
        final ForgeConfigSpec.Builder builder = new ForgeConfigSpec.Builder();

        builder.push("physics");
        MAX_ASSEMBLE_BLOCKS = builder
                .comment("Maximum number of blocks allowed when assembling a single physical object via FrontMine tools.")
                .defineInRange("maxAssembleBlocks", 2048, 1, 65536);

        MAX_FORCE_NEWTONS = builder
                .comment("Safety cap for a single applied force vector magnitude (Newtons) to avoid physics instability.")
                .defineInRange("maxForceNewtons", 1.0e8, 100.0, 1.0e12);

        MAX_TORQUE_NEWTON_METERS = builder
                .comment("Safety cap for a single applied torque vector magnitude (N*m) to avoid rotational instability.")
                .defineInRange("maxTorqueNewtonMeters", 1.0e8, 100.0, 1.0e12);

        DEFAULT_LINEAR_DAMPING = builder
                .comment("Default linear velocity damping rate (1/s) for FrontMine-managed physical objects (0 = disabled).")
                .defineInRange("defaultLinearDamping", 0.0, 0.0, 50.0);

        DEFAULT_ANGULAR_DAMPING = builder
                .comment("Default angular velocity damping rate (1/s) for FrontMine-managed physical objects (0 = disabled).")
                .defineInRange("defaultAngularDamping", 0.0, 0.0, 50.0);
        builder.pop();

        builder.push("punch");
        PUNCH_COOLDOWN_TICKS = builder
                .comment("Minimum ticks between two empty-hand punches per player (Sable default 3). 0 disables the cooldown.")
                .defineInRange("cooldownTicks", 3, 0, 100);

        PUNCH_STRENGTH_MULTIPLIER = builder
                .comment("Global punch impulse multiplier applied after the Eriksonn curve. FrontMine default 20 (P5: 6.3 was still too weak to shove light constructions; ~20 blocks/s delta-v on a 1 kg block, curve caps ultra-light targets at 1.75x this). Sable original 2.1.")
                .defineInRange("strengthMultiplier", 20.0, 0.0, 100.0);

        PUNCH_DOWNWARD_MULTIPLIER = builder
                .comment("Multiplier applied ONLY to the Y component of the punch direction when punching downward (Sable default 0.175).")
                .defineInRange("downwardMultiplier", 0.175, 0.0, 1.0);

        PUNCH_BASE_STRENGTH = builder
                .comment("Fallback punch strength used only if the player's frontmine:punch_strength attribute instance is absent. Normally the attribute (default 1.0) is used.")
                .defineInRange("baseStrength", 1.0, 0.0, 100.0);

        // P4: the old punch.recoilEnabled key was REMOVED (player micro-recoil deleted from the code).
        // Forge does NOT silently ignore unknown keys: on the next load/reload its correct() takes the
        // REMOVE branch for recoilEnabled, logs "Configuration file ... is not correct. Correcting" and
        // REWRITES the file without it. Either way punching never modifies the player's velocity.

        PUNCH_THIRD_LAW_FACTOR = builder
                .comment("Scale of the Newton's-3rd-law reaction impulse applied to the ship the player stands on (0 = no reaction, 1 = full original reaction). Default 0 per user bug report: punching must not shove the ship under the player.")
                .defineInRange("thirdLawFactor", 0.0, 0.0, 1.0);
        builder.pop();

        builder.push("handle");
        HANDLE_MAX_FORCE = builder
                .comment("Force limit (Newtons) of the continuous mode 2 handle PD spring. FrontMine default 7000 (round 3: 20000 N lifted objects too aggressively; 7000 N ~= 714 kg against gravity, a calmer lift). History: 120 (original) -> 2500 (bug 7) -> 20000 (H7) -> 7000 (round 3). NOTE: the practical lift ceiling is min(this clamp, the drop gate (reach+dropDistanceSlack)*stiffness/g); at the defaults the force clamp binds first (~714 kg vs ~866 kg drop gate). Also clamps the angular damping torque (same value interpreted as N*m, Sable parity).")
                .defineInRange("maxForce", 7000.0, 1.0, 1.0e6);

        HANDLE_STIFFNESS = builder
                .comment("PD spring stiffness (N/m) of the continuous mode 2 hold force, applied every physics tick. FrontMine default 1000 (H7: Sable 240 sagged m*g/k ~4 blocks per 100 kg and felt mushy; 1000 gives ~1 block sag per 100 kg and a snappy pull). Keep damping ~2*sqrt(stiffness*1kg) for a near-critical feel on light objects; explicit 60 Hz integration stays stable while damping*dt/m_eff < 2 (m_eff >= ~0.42 kg at damping 50).")
                .defineInRange("stiffness", 1000.0, 0.0, 1.0e6);

        HANDLE_DAMPING = builder
                .comment("PD damping coefficient (N*s/m) of the continuous mode 2 hold force; acts on the grab POINT velocity v + omega x r. FrontMine default 50 (H7: raised with stiffness 240->1000 to stay near-critical for ~1 kg objects, c_crit=2*sqrt(k*m)~63). Do not raise far above 2*m_eff*60 for the lightest structures you hold or the explicit 60 Hz D-term oscillates.")
                .defineInRange("damping", 50.0, 0.0, 1.0e6);

        HANDLE_ANGULAR_DAMPING = builder
                .comment("Angular damping rate (1/s) applied to a held ship in mode 2 to stop it spinning (Sable angular motor damping default 4.5). 0 disables.")
                .defineInRange("angularDamping", 4.5, 0.0, 50.0);

        HANDLE_MAX_RANGE = builder
                .comment("Maximum grab distance (blocks) at which a handle can be grabbed (Sable MAX_HANDLE_RANGE default 5.0). Read by BOTH the server start gate and the client grab clamp — SERVER config is synced so they match.")
                .defineInRange("maxRange", 5.0, 1.0, 16.0);

        HANDLE_MODE1_LINK_DISTANCE = builder
                .comment("Fallback mode 1 desiredRange (blocks) used only for non-finite network input. Normally mode 1 starts at the actual grab distance (original), clamped to [1, min(maxRange, reach)]; scroll/W-S adjusts it. Effective steering offset = desiredRange * 0.4.")
                .defineInRange("mode1LinkDistance", 2.2, 1.0, 8.0);

        HANDLE_HOLD_FLOOR = builder
                .comment("Minimum mode 2 hold distance (blocks) in front of the camera (Sable goal floor default 2.0). Read by BOTH the server goal and the client drop-gate reference.")
                .defineInRange("holdFloor", 2.0, 0.5, 8.0);

        HANDLE_HOLD_MAX = builder
                .comment("Maximum mode 2 hold distance (blocks); scroll clamp on both sides (Sable default 2.5). Values below holdFloor are raised to holdFloor at runtime.")
                .defineInRange("holdMax", 2.5, 1.0, 16.0);

        HANDLE_DROP_DISTANCE_SLACK = builder
                .comment("Extra slack (blocks) over the player's block reach in the hold drop gate: the hold releases when dist(goal, grab) > (reach + slack)^2. Sable hardcoded 2.0; FrontMine default 4.0 so heavy multi-block structures are not dropped before the PD spring reaches equilibrium (a heavy ship sags sag = mass*g/stiffness, and the original 2.0 slack capped the practical lift at ~159 kg). Raise this AND/OR handle.stiffness to hold heavier structures; see docs/mechanics/HANDLE.md (S1 tuning). SERVER config: synced server->client (also re-synced on runtime file edits) so the client drop gate never releases earlier than the server's.")
                .defineInRange("dropDistanceSlack", 4.0, 0.0, 16.0);
        builder.pop();

        builder.push("rope");
        ROPE_MAX_LENGTH = builder
                .comment("Maximum rope length in SEGMENTS (round 4: default 40 -> 128; Sable maxRopeRange was 40). A rope is created with floor(distance/segmentLength) segments, the first one shortened to the fractional remainder. The attach gate, winch bounds and render view distance all read this value. Upper bound 160 keeps every legitimate strand (<=161 nodes = 483 floats) inside the S2CRopeSnapshotPacket hostile-payload guard (512 components = 169 segments); do not raise it above 169 without raising that cap too.")
                .defineInRange("maxLength", 128, 1, 160);

        ROPE_SEGMENT_LENGTH = builder
                .comment("Rest length of a full rope segment (Sable SEGMENT_LENGTH default 1.0). The first segment may be shorter.")
                .defineInRange("segmentLength", 1.0, 0.25, 4.0);

        ROPE_POINT_MASS = builder
                .comment("Mass (kg) of one Verlet rope node (Sable point mass default 0.35).")
                .defineInRange("pointMass", 0.35, 0.05, 10.0);

        ROPE_STIFFNESS = builder
                .comment("Stretch constraint stiffness (N/m) of the VISUAL Verlet rope segments ONLY (XPBD compliance = 1/stiffness; Sable MIN_BOUND_STIFFNESS default 150). Since the sag fix this key NO LONGER parameterizes the physical endpoint distance joint: that joint carries the FULL weight of the endpoint ships and uses rope.jointStiffness (default 100000) — at the old shared 150 N/m the static sag m*g/k was ~6.5 blocks per 100 kg. Visual nodes only weigh rope.pointMass (0.35 kg), so 150 stays correct for the visual chain.")
                .defineInRange("stiffness", 150.0, 1.0, 1.0e6);

        ROPE_JOINT_STIFFNESS = builder
                .comment("Base / floor stiffness (N/m) for the mass-scaled near-rigid compliance of the PHYSICAL endpoint rope joint on BOTH VS 2.3 (VSRopeConstraint) and VS 2.4 (VSDistanceJoint) (Round 8, VMod / VS Tournament parity). Effective stiffness is effK = min(1e12, max(this, refMass * 1e5)) where refMass = max(1, massA, massB) across physical ends -> compliance = max(1e-12, 1/effK) <= 1e-5 / mass (100 kg -> 1e-7, 10 t -> 1e-9, 100 t -> 1e-10; static sag < 0.001 blocks at ANY ship mass). Default 100000 serves as the floor for light ships. Slingshot protection during retraction is the RETRACT_SLEW rate limit (<=0.49 blocks/tick), NOT softness. The VISUAL Verlet chain keeps rope.stiffness=150 (node load ~0.35 kg). SERVER config: runtime-editable (FileWatcher reload + re-sync to clients).")
                .defineInRange("jointStiffness", 100000.0, 1000.0, 1.0e6);

        ROPE_DAMPING = builder
                .comment("Axial damping coefficient (N*s/m) of a taut VISUAL rope segment (Sable MIN_BOUND_DAMPING default 10). On VS 2.4 this value ALSO damps the physical VSDistanceJoint; on VS 2.3 VSRopeConstraint uses NO companion VSPosDampingConstraint (Round 8, VMod / VS Tournament parity).")
                .defineInRange("damping", 10.0, 0.0, 1.0e6);

        ROPE_VELOCITY_DAMPING = builder
                .comment("Inter-node relative velocity damping on all 3 axes (Sable velocity motor damping default 18). Keeps the chain from oscillating.")
                .defineInRange("velocityDamping", 18.0, 0.0, 100.0);

        ROPE_STRETCH_PERCENT = builder
                .comment("Maximum allowed endpoint stretch in percent of the rope length (Sable maxRopeStretchAllowed default 25). The winch refuses to PAY OUT while the anchor separation exceeds length*(1+this/100) (original stretched gate); reeling in stays allowed. This is a winch pay-out gate only — the physical length limit is the implicit VS2 distance joint (R3), which does not break.")
                .defineInRange("stretchPercent", 25.0, 0.0, 100.0);

        ROPE_DRAG = builder
                .comment("Universal linear drag coefficient (1/s) applied to rope node velocities (Sable universal_drag default 0.09).")
                .defineInRange("drag", 0.09, 0.0, 1.0);

        ROPE_GRAVITY_Y = builder
                .comment("Vertical gravity (blocks/s^2) applied to rope nodes. Default -11 matches the original Sable scene gravity; set -9.81 for vanilla parity. Chosen: -11 (original).")
                .defineInRange("gravityY", -11.0, -50.0, 0.0);

        // S2 (R1/R2/R3 audit): the old rope.maxForce key was REMOVED. The physical length limit is a
        // real VSDistanceJoint (2.4) / VSRopeConstraint (2.3) solved implicitly by VS2. Since the sag
        // fix the joint carries rope.jointStiffness (default 1e5 — near-rigid: it supports the ships'
        // full weight, sag = m*g/k) + rope.damping=10, instead of the R3 near-rigid 1e-8 clamp or the
        // R4 soft compliance 1/150 spring — the force bound comes from that finite compliance, and
        // the old explicit per-tick restoring tension force this key capped no longer exists. A stale
        // config file still carrying [rope] maxForce is NOT silently ignored: Forge correct() REMOVEs
        // the unknown key (logging "Correcting") and rewrites the file (same precedent as
        // punch.recoilEnabled).

        ROPE_WINCH_STEP_TICKS = builder
                .comment("Ticks per automatic winch step (1 segment) while redstone-powered (extend) or after power loss (retract to the baseline recorded on the rising edge).")
                .defineInRange("winchStepTicks", 10, 1, 200);

        ROPE_WINCH_STRESS_IMPACT = builder
                .comment("Create kinetic stress impact (SU per RPM) of the rope winch when Create is present (bug 4). Default 4.0 matches Create's rope pulley. The network overstresses (winch idles) when total impact exceeds capacity; manual + redstone drive still work. Ignored without Create.")
                .defineInRange("winchStressImpact", 4.0, 0.0, 1024.0);

        ROPE_KNOT_SPACING = builder
                .comment("Round 4 (bug 1): draw a knot cube every N-th INTERNAL rope node (1 = every internal node, exact original Sable parity — the default; the 'many cubes' look IS the original). Raise to 2+ to thin the knots and reduce visual noise on long ropes; this is a deliberate deviation from the original. Endpoint anchors never get knots regardless. SERVER config: synced so every client renders the same spacing.")
                .defineInRange("knotSpacing", 1, 1, 16);

        ROPE_PD_STIFFNESS = builder
                .comment("Reserve / fallback stiffness (N/m) for the explicit one-way PD rope spring path (PhysObjectCore). Inactive since Round 8: BOTH VS 2.3 (VSRopeConstraint) and VS 2.4 (VSDistanceJoint) now use the native implicit joint with mass-scaled compliance (floor: rope.jointStiffness, VsCompat.requiresExplicitRopePd()=false). Retained for config-schema compatibility and fallback only. SERVER config: runtime-editable.")
                .defineInRange("pdStiffness", 5000.0, 100.0, 100000.0);

        ROPE_PD_MAX_FORCE = builder
                .comment("Reserve / fallback force clamp (N) for the explicit rope PD spring path (PhysObjectCore). Inactive since Round 8 (both VS 2.3 and 2.4 use native implicit rope joints with MAX_FORCE=1e10). Retained for config-schema compatibility and fallback only. SERVER config: runtime-editable.")
                .defineInRange("pdMaxForce", 1.0e6, 1000.0, 1.0e9);

        ROPE_DEBUG_LOG = builder
                .comment("Emit rope constraint lifecycle logs (create/destroy) for diagnostics. Periodic tick logs are DEBUG-only. Default false.")
                .define("debugLog", false);
        builder.pop();

        builder.push("push");
        PUSH_ENABLED = builder
                .comment("Enable the PUSHING mechanic: players pressing against a physical object transfer momentum into it (players only; the player is NOT slowed).")
                .define("enabled", true);

        PUSH_PLAYER_MASS = builder
                .comment("Assumed player mass (kg) used to compute the push momentum J = mass * intoSpeed.")
                .defineInRange("playerMass", 75.0, 1.0, 1000.0);

        PUSH_COEFFICIENT = builder
                .comment("Global impulse transfer multiplier applied to the player's momentum.")
                .defineInRange("coefficient", 1.0, 0.0, 10.0);

        PUSH_FRICTION = builder
                .comment("Uniform grip / transfer efficiency in [0,1] approximating contact-block friction. Per-block vs_mass friction is not exposed by a stable cross-version VS API, so a single coefficient is used (deferred tuning item).")
                .defineInRange("friction", 0.5, 0.0, 1.0);

        PUSH_MAX_IMPULSE = builder
                .comment("Safety clamp (N*s) on a single push impulse to avoid physics instability.")
                .defineInRange("maxImpulse", 120.0, 1.0, 1.0e6);

        PUSH_MASS_THRESHOLD = builder
                .comment("Effective-mass threshold (kg) at the contact point. Above it the push impulse falls off linearly (threshold/mass), so heavy objects barely move. 0 disables the falloff.")
                .defineInRange("massThreshold", 500.0, 0.0, 1.0e9);

        PUSH_COOLDOWN_TICKS = builder
                .comment("Minimum ticks between two pushes per player (anti-spam). 0 disables the cooldown.")
                .defineInRange("cooldownTicks", 2, 0, 100);
        builder.pop();

        builder.push("ambientPlay");
        AMBIENT_PLAY_MAX_SOUND_DISTANCE = builder
                .comment("Maximum sound distance (blocks) for the CLIENT-side linear distance envelope (1 - dist/maxDistance) applied to POSITIONAL MONO tracks in ByDistance fade mode (plus height fade). Stereo tracks play UNIFORM across the whole zone regardless of this value — use stereo for location-wide ambience (zones can span thousands of blocks; membership is the feet point inside the zone AABB, NOT distance to the Sound Player block). Mono is for small-zone positional effects.")
                .defineInRange("maxSoundDistance", 64, 1, 256);

        AMBIENT_PLAY_FADE_OUT_SPEED = builder
                .comment("Fade-out speed after a player leaves a zone (or its gates close): the client engine runs a smooth normalized 1->0 curve at fadeOutSpeed*2 per tick (0.02 ~= 2.5s from full volume) and remembers the position for resume on re-entry. The server mirrors the countdown to know when the session is idle.")
                .defineInRange("fadeOutSpeed", 0.02, 0.001, 1.0);

        AMBIENT_PLAY_OCCLUSION_ENABLED = builder
                .comment("Enable client-side wall occlusion for POSITIONAL MONO tracks: a raycast from the player's eyes to the sound anchor scales the volume by occlusionFactor when blocked (every 10 client ticks). Stereo zone-wide music is never occluded.")
                .define("occlusionEnabled", true);

        AMBIENT_PLAY_OCCLUSION_FACTOR = builder
                .comment("Volume multiplier applied when the occlusion raycast is blocked by a solid block.")
                .defineInRange("occlusionFactor", 0.4, 0.0, 1.0);

        AMBIENT_PLAY_DEFAULT_MODE = builder
                .comment("Default playlist mode for newly placed Sound Players: 0 = LOOP, 1 = SHUFFLE, 2 = PLAY_ONCE.")
                .defineInRange("defaultMode", 0, 0, 2);

        AMBIENT_PLAY_MAX_ZONE_SPAN = builder
                .comment("Maximum per-axis span (blocks) of a single zone box created by the wand or WandArea packet. Zones are meant to cover WHOLE LOCATIONS: membership is the player's feet point inside the zone AABB (no distance limit to the Sound Player block), and stereo tracks play uniform across the entire zone. Default 4096 allows multi-thousand-block regions; raise up to 65536 for mega-zones. Larger selections are rejected (anti-abuse). NOTE: the Sound Player block's chunk must stay loaded for its zones to be active (keep it in a loaded/force-loaded area for remote mega-zones).")
                .defineInRange("maxZoneSpan", 4096, 1, 65536);

        AMBIENT_PLAY_MAX_PLAYLIST_TRACKS = builder
                .comment("Maximum number of tracks in a Sound Player playlist (network/GUI validation cap).")
                .defineInRange("maxPlaylistTracks", 64, 1, 256);
        builder.pop();

        builder.push("loot");
        LOOT_RING_ENABLED = builder
                .comment("Enable the pulsing glowing pickup ring marker over active Loot Spots (client rendering; SERVER config synced to all clients).")
                .define("ringEnabled", true);

        LOOT_RING_COLOR = builder
                .comment("Default RGB hex color (0x000000..0xFFFFFF, decimal 0..16777215) of the Loot Spot pickup ring when a spot does not override it. Default 5636095 (0x55FFFF cyan).")
                .defineInRange("ringColor", 0x55FFFF, 0x000000, 0xFFFFFF);

        LOOT_RING_VISIBLE_RANGE = builder
                .comment("Maximum distance (blocks, world-space) at which the Loot Spot pickup ring is rendered.")
                .defineInRange("ringVisibleRange", 16.0, 2.0, 64.0);

        LOOT_PICKUP_RANGE = builder
                .comment("Maximum interaction distance (blocks, world-space) at which players can focus and pick up a Loot Spot.")
                .defineInRange("pickupRange", 4.0, 1.5, 8.0);

        LOOT_RING_HIT_RADIUS = builder
                .comment("Default targeting sphere radius (blocks) of the Loot Spot pickup ring when aiming to charge and pick up.")
                .defineInRange("ringHitRadius", 0.25, 0.1, 0.8);

        LOOT_CHARGE_TICKS = builder
                .comment("Default gaze charge time (ticks) required while aiming at a Loot Spot ring before right-click pickup succeeds (12 = 0.6s; 0 = instant pickup).")
                .defineInRange("chargeTicks", 12, 0, 200);

        LOOT_PULSE_SPEED = builder
                .comment("Pulse animation speed multiplier for the Loot Spot ring glow (0 = static, 1.0 = default).")
                .defineInRange("pulseSpeed", 1.0, 0.0, 5.0);

        LOOT_MIN_PLAYER_RESPAWN_RADIUS = builder
                .comment("Minimum distance (blocks, world-space) from any living non-spectator player required for a Loot Spot to respawn; if a player is closer, respawn is deferred by 20 ticks. 0 disables proximity deferral.")
                .defineInRange("minPlayerRespawnRadius", 0.0, 0.0, 64.0);
        builder.pop();

        builder.push("lights");
        LIGHTS_RETAIN_DISTANT_LIGHTS = builder
                .comment("Master server switch allowing custom lights with unloadWithChunk=false (distant beacons, searchlights, landmarks) to stay rendered across unloaded chunks on all clients. SERVER config: synced to all clients.")
                .define("retainDistantLights", true);

        LIGHTS_MAX_DISTANT_LIGHT_DISTANCE = builder
                .comment("Maximum visibility distance (blocks) for distant lights (unloadWithChunk=false). When Distant Horizons is loaded with a larger LOD radius on a client, that client can render distant lights up to min(4096, max(this, dhLodRadius)).")
                .defineInRange("maxDistantLightDistance", 512, 64, 4096);

        LIGHTS_EXTEND_FOG_FOR_DISTANT_LIGHTS = builder
                .comment("When true, distant lights with ignoreFog=false fade smoothly across Distant Horizons' far-fog window (or [0.70 * maxDist, maxDist] without DH) instead of clipping at the vanilla render distance.")
                .define("extendFogForDistantLights", true);
        builder.pop();

        builder.push("chemlight");
        CHEMLIGHT_BURN_DURATION_TICKS = builder
                .comment("Thrown chemlight burn lifetime in ticks (20 ticks = 1 second; default 2400 = 2 minutes). Fades smoothly over the final 100 ticks.")
                .defineInRange("burnDurationTicks", 2400, 100, 24000);

        CHEMLIGHT_LIGHT_RADIUS = builder
                .comment("Effective illumination radius (blocks) of thrown and held chemlights.")
                .defineInRange("lightRadius", 3.4, 1.0, 12.0);

        CHEMLIGHT_LIGHT_INTENSITY = builder
                .comment("Light intensity multiplier of thrown and held chemlights.")
                .defineInRange("lightIntensity", 0.38, 0.05, 4.0);
        builder.pop();

        builder.push("mapgen");
        MAPGEN_ENABLED = builder
                .comment("Master switch for the procedural map generator (/fm mapgen ...). When false, plan/regen/place commands refuse to run.")
                .define("enabled", true);

        MAPGEN_BLOCKS_PER_TICK = builder
                .comment("Tick-spread placement budget: maximum blocks placed (and finalized) per server tick by the TemplatePlacer queue. Lower = smoother TPS, slower paste. Default 256.")
                .defineInRange("blocksPerTick", 256, 16, 4096);

        MAPGEN_MAX_ROOMS = builder
                .comment("Global budget: maximum number of growable nodes (rooms/corridors/stairs/shafts) a single plan may place. Landmarks do not count.")
                .defineInRange("maxRooms", 64, 1, 4096);

        MAPGEN_MAX_BLOCKS = builder
                .comment("Global budget: maximum total blocks a single plan may place across all nodes.")
                .defineInRange("maxBlocks", 200_000, 1000, 4_000_000);

        MAPGEN_MAX_RADIUS = builder
                .comment("Global budget: maximum horizontal distance (blocks) of any node center from the NEAREST landmark (batch-2: multi-landmark maps grow around every landmark).")
                .defineInRange("maxRadius", 256, 16, 4096);

        MAPGEN_LOOP_EDGES = builder
                .comment("Number of extra compatible loop edges (cycles) added beyond the spanning tree for redundancy. 0 = pure tree.")
                .defineInRange("loopEdges", 4, 0, 64);

        MAPGEN_MAX_CAPTURE_AXIS = builder
                .comment("Maximum capture size per axis (blocks) for a single location template. Vanilla structure-block GUI caps at 48; FrontMine capture supports larger frames. Default 128, hard cap 256.")
                .defineInRange("maxCaptureAxis", 128, 16, 256);

        MAPGEN_DEFAULT_ZONE = builder
                .comment("Default zoneGroup assigned to captured templates when none is specified.")
                .define("defaultZone", "core");

        MAPGEN_NATIVE_ELEVATORS = builder
                .comment("B3 (batch-2): native FrontMine elevators. When true, placed elevator_shaft chains auto-bind a controller + cabin (usable from every floor) and /fm mapgen elevator bind works. No Create dependency.")
                .define("nativeElevators", true);

        MAPGEN_CREATE_ELEVATORS = builder
                .comment("13.5 PART L2: Create-based elevator variant for create_elevator_shaft chains. When true AND Create 0.5.1 is present, the guarded Create assembler builds a real elevator pulley + cabin + floor contacts; without Create (or when false) the chain falls back to the native FrontMine elevator / static shaft. No Create code path loads without Create.")
                .define("createElevators", true);

        MAPGEN_VS2_SHIPS = builder
                .comment("13.5 PART L3: Valkyrien Skies 2 ship transfer. When true AND VS2 is loaded, mapgen capture/place/clear transfers ships (snapshot -> static re-place -> re-assemble) and re-binds ship-bound lights/loot; mirror-unsafe placements are skipped. Effective only when VS2 is present; a graceful no-op otherwise. No VS2 transfer code path loads without VS2.")
                .define("vs2Ships", true);

        MAPGEN_COMMAND_BLOCK_POLICY = builder
                .comment("13.5 PART L2-3: how mapgen paste treats command blocks in a captured template. REWRITE = rewrite absolute coords/volume selectors under the placement transform (default); VERBATIM = paste the Command string unchanged; SKIP = do not paste command-block content. Consumed by the L1 command-rewriter.")
                .defineEnum("commandBlockPolicy", CommandBlockPolicy.REWRITE);
        builder.pop();

        SPEC = builder.build();
    }

    private PhysModServerConfig() {
    }

    public static int getMaxAssembleBlocks() {
        return maxAssembleBlocks;
    }

    public static double getMaxForceNewtons() {
        return maxForceNewtons;
    }

    public static double getMaxTorqueNewtonMeters() {
        return maxTorqueNewtonMeters;
    }

    public static double getDefaultLinearDamping() {
        return defaultLinearDamping;
    }

    public static double getDefaultAngularDamping() {
        return defaultAngularDamping;
    }

    public static int getPunchCooldownTicks() {
        return punchCooldownTicks;
    }

    public static double getPunchStrengthMultiplier() {
        return punchStrengthMultiplier;
    }

    public static double getPunchDownwardMultiplier() {
        return punchDownwardMultiplier;
    }

    public static double getPunchBaseStrength() {
        return punchBaseStrength;
    }

    public static double getPunchThirdLawFactor() {
        return punchThirdLawFactor;
    }

    public static double getHandleMaxForce() {
        return handleMaxForce;
    }

    public static double getHandleStiffness() {
        return handleStiffness;
    }

    public static double getHandleDamping() {
        return handleDamping;
    }

    public static double getHandleAngularDamping() {
        return handleAngularDamping;
    }

    public static double getHandleMaxRange() {
        return handleMaxRange;
    }

    public static double getHandleMode1LinkDistance() {
        return handleMode1LinkDistance;
    }

    public static double getHandleHoldFloor() {
        return handleHoldFloor;
    }

    public static double getHandleHoldMax() {
        return Math.max(handleHoldFloor, handleHoldMax);
    }

    public static double getHandleDropDistanceSlack() {
        return handleDropDistanceSlack;
    }

    public static int getRopeMaxLength() {
        return ropeMaxLength;
    }

    public static double getRopeSegmentLength() {
        return ropeSegmentLength;
    }

    public static double getRopePointMass() {
        return ropePointMass;
    }

    public static double getRopeStiffness() {
        return ropeStiffness;
    }

    public static double getRopeJointStiffness() {
        return ropeJointStiffness;
    }

    public static double getRopeDamping() {
        return ropeDamping;
    }

    public static double getRopeVelocityDamping() {
        return ropeVelocityDamping;
    }

    public static double getRopeStretchPercent() {
        return ropeStretchPercent;
    }

    public static double getRopeDrag() {
        return ropeDrag;
    }

    public static double getRopeGravityY() {
        return ropeGravityY;
    }

    public static int getRopeWinchStepTicks() {
        return ropeWinchStepTicks;
    }

    public static double getRopeWinchStressImpact() {
        return ropeWinchStressImpact;
    }

    public static int getRopeKnotSpacing() {
        return ropeKnotSpacing;
    }

    public static double getRopePdStiffness() {
        return ropePdStiffness;
    }

    public static double getRopePdMaxForce() {
        return ropePdMaxForce;
    }

    public static boolean isRopeDebugLog() {
        return ropeDebugLog;
    }

    public static boolean isPushEnabled() {
        return pushEnabled;
    }

    public static double getPushPlayerMass() {
        return pushPlayerMass;
    }

    public static double getPushCoefficient() {
        return pushCoefficient;
    }

    public static double getPushFriction() {
        return pushFriction;
    }

    public static double getPushMaxImpulse() {
        return pushMaxImpulse;
    }

    public static double getPushMassThreshold() {
        return pushMassThreshold;
    }

    public static int getPushCooldownTicks() {
        return pushCooldownTicks;
    }

    public static int getAmbientPlayMaxSoundDistance() {
        return ambientPlayMaxSoundDistance;
    }

    public static double getAmbientPlayFadeOutSpeed() {
        return ambientPlayFadeOutSpeed;
    }

    public static boolean isAmbientPlayOcclusionEnabled() {
        return ambientPlayOcclusionEnabled;
    }

    public static double getAmbientPlayOcclusionFactor() {
        return ambientPlayOcclusionFactor;
    }

    public static int getAmbientPlayDefaultMode() {
        return ambientPlayDefaultMode;
    }

    public static int getAmbientPlayMaxZoneSpan() {
        return ambientPlayMaxZoneSpan;
    }

    public static int getAmbientPlayMaxPlaylistTracks() {
        return ambientPlayMaxPlaylistTracks;
    }

    public static boolean isLootRingEnabled() {
        return lootRingEnabled;
    }

    public static int getLootRingColor() {
        return lootRingColor;
    }

    public static double getLootRingVisibleRange() {
        return lootRingVisibleRange;
    }

    public static double getLootPickupRange() {
        return lootPickupRange;
    }

    public static double getLootRingHitRadius() {
        return lootRingHitRadius;
    }

    public static int getLootChargeTicks() {
        return lootChargeTicks;
    }

    public static double getLootPulseSpeed() {
        return lootPulseSpeed;
    }

    public static double getLootMinPlayerRespawnRadius() {
        return lootMinPlayerRespawnRadius;
    }

    public static boolean isLightsRetainDistantLights() {
        return lightsRetainDistantLights;
    }

    public static int getLightsMaxDistantLightDistance() {
        return lightsMaxDistantLightDistance;
    }

    public static boolean isLightsExtendFogForDistantLights() {
        return lightsExtendFogForDistantLights;
    }

    public static int getChemlightBurnDurationTicks() {
        return chemlightBurnDurationTicks;
    }

    public static double getChemlightLightRadius() {
        return chemlightLightRadius;
    }

    public static double getChemlightLightIntensity() {
        return chemlightLightIntensity;
    }

    public static boolean isMapgenEnabled() {
        return mapgenEnabled;
    }

    public static int getMapgenBlocksPerTick() {
        return mapgenBlocksPerTick;
    }

    public static int getMapgenMaxRooms() {
        return mapgenMaxRooms;
    }

    public static int getMapgenMaxBlocks() {
        return mapgenMaxBlocks;
    }

    public static int getMapgenMaxRadius() {
        return mapgenMaxRadius;
    }

    public static int getMapgenLoopEdges() {
        return mapgenLoopEdges;
    }

    public static int getMapgenMaxCaptureAxis() {
        return mapgenMaxCaptureAxis;
    }

    public static String getMapgenDefaultZone() {
        return mapgenDefaultZone;
    }

    /** B3 (batch-2): native FrontMine elevator auto-bind + manual bind master switch. */
    public static boolean isMapgenNativeElevators() {
        return mapgenNativeElevators;
    }

    /**
     * 13.5 PART L2: Create elevator variant toggle. Effective only when Create 0.5.1 is actually present
     * ({@code CreateCompat.isLoaded()}); callers must combine the two. Defaults true.
     */
    public static boolean isMapgenCreateElevators() {
        return mapgenCreateElevators;
    }

    /**
     * 13.5 PART L3: VS2 ship-transfer toggle. Effective only when VS2 is actually loaded
     * ({@code VsTransferReflect.available()}); callers must combine the two. Defaults true.
     */
    public static boolean isMapgenVs2Ships() {
        return mapgenVs2Ships;
    }

    /** 13.5 PART L2-3: command-block paste policy (consumed by the L1 command-rewriter). */
    public static CommandBlockPolicy getMapgenCommandBlockPolicy() {
        return mapgenCommandBlockPolicy;
    }

    @SubscribeEvent
    public static void onConfigLoad(final ModConfigEvent.Loading event) {
        if (event.getConfig().getSpec() == SPEC) {
            bake();
            // Observability (round-6 config diagnosis): capture the authoritative file identity NOW
            // (ConfigTracker sets the file-backed configData BEFORE firing Loading) and log the values
            // actually applied, so the server log proves WHICH file was read and WHAT took effect.
            final String path = authoritativePath(event.getConfig());
            PhysMod.LOGGER.info("FrontMine: SERVER config LOADED [{}] | applied: rope.jointStiffness={} rope.pdStiffness={} handle.stiffness={} punch.strengthMultiplier={} rope.maxLength={}",
                    path, getRopeJointStiffness(), getRopePdStiffness(), getHandleStiffness(), getPunchStrengthMultiplier(), getRopeMaxLength());
        }
    }

    @SubscribeEvent
    public static void onConfigReload(final ModConfigEvent.Reloading event) {
        if (event.getConfig().getSpec() == SPEC) {
            bake();
            // Observability (round-6 config diagnosis): on the SERVER this fires from the NightConfig
            // FileWatcher after a runtime file edit — the logged path is the authoritative file inside
            // the world/serverconfig folder (e.g. INSIDE the Docker container). If no RELOADED line
            // appears after an edit, the watcher event was not delivered (Docker bind-mount inotify).
            final String path = authoritativePath(event.getConfig());
            PhysMod.LOGGER.info("FrontMine: SERVER config RELOADED [{}] | applied: rope.jointStiffness={} rope.pdStiffness={} handle.stiffness={} punch.strengthMultiplier={} rope.maxLength={}",
                    path, getRopeJointStiffness(), getRopePdStiffness(), getHandleStiffness(), getPunchStrengthMultiplier(), getRopeMaxLength());
            // Runtime file edit (Forge FileWatcher) on the server: push the new file to connected
            // clients — Forge itself only syncs SERVER configs during the login handshake. Skipped
            // while applying a received sync (re-entrancy guard, see REMOTE_APPLY).
            if (!REMOTE_APPLY.get()) {
                pushToClients(event.getConfig());
            }
        }
    }

    /**
     * Captures the authoritative config file path IMMEDIATELY (call right after {@link #bake()}, on
     * the event thread). On the server the configData is the file-backed {@code CommentedFileConfig},
     * so {@link ModConfig#getFullPath()} returns the real {@code <world>/serverconfig/frontmine-server.toml}.
     *
     * <p>On a CLIENT applying a login/runtime sync, {@code acceptSyncedConfig} swaps configData for a
     * parsed NON-file-backed config before firing Reloading; {@code getFullPath()} then throws
     * {@link ClassCastException} (it {@code checkcast}s to {@code CommentedFileConfig}, W-A config audit).
     * Fall back to the file name there — the authoritative path only exists on the server.
     */
    private static String authoritativePath(final ModConfig config) {
        try {
            return String.valueOf(config.getFullPath());
        } catch (final ClassCastException e) {
            return config.getFileName() + " (synced copy, not file-backed)";
        }
    }

    /**
     * Runs a received-sync application with the re-entrancy guard set, so the
     * {@link ModConfigEvent.Reloading} it fires does not push the config back to clients.
     * Called from the client packet handler on the client main thread.
     */
    public static void withRemoteApplyGuard(final Runnable apply) {
        REMOTE_APPLY.set(Boolean.TRUE);
        try {
            apply.run();
        } finally {
            REMOTE_APPLY.set(Boolean.FALSE);
        }
    }

    /**
     * Re-syncs the (just reloaded) server config file to every connected player. Hops onto the
     * server thread: the reload event fires on the NightConfig FileWatcher thread. No-op on a
     * pure client (no running server). Integrated-server hosts (singleplayer AND published LAN)
     * share the server's config instance; their local client handler skips the redundant apply
     * ({@code ClientConfigSync} guards on {@code hasSingleplayerServer()}), remote LAN players
     * still receive the update.
     */
    public static void pushToClients(final ModConfig config) {
        final MinecraftServer server = ServerLifecycleHooks.getCurrentServer();
        if (server == null) {
            return;
        }
        // Capture the file identity NOW, on the watcher thread right after load(): the config is
        // guaranteed file-backed here. Calling getFullPath() inside the deferred task could race
        // a non-file-backed configData swap and throw ClassCastException (W-A, config audit).
        final Path fullPath = config.getFullPath();
        final String fileName = config.getFileName();
        server.execute(() -> {
            if (!server.isRunning()) {
                return;
            }
            final byte[] bytes;
            try {
                bytes = Files.readAllBytes(fullPath);
            } catch (final IOException e) {
                PhysMod.LOGGER.warn("FrontMine: failed to read {} for runtime config re-sync", fileName, e);
                return;
            }
            if (bytes.length > S2CServerConfigSyncPacket.MAX_TOML_BYTES) {
                // Oversized file: every client would reject the packet at decode and disconnect.
                // The server already applied the edit locally; clients keep their previous values
                // until the next login re-sync — safer than a mass kick (W-C, config audit).
                PhysMod.LOGGER.warn("FrontMine: {} is {} bytes (> {}), skipping runtime config re-sync to avoid mass client disconnects",
                        fileName, bytes.length, S2CServerConfigSyncPacket.MAX_TOML_BYTES);
                return;
            }
            final S2CServerConfigSyncPacket packet = new S2CServerConfigSyncPacket(fileName, bytes);
            for (final ServerPlayer player : server.getPlayerList().getPlayers()) {
                ModNetwork.sendToPlayer(player, packet);
            }
        });
    }

    public static void bake() {
        if (!SPEC.isLoaded()) {
            return;
        }
        SPEC.afterReload();
        maxAssembleBlocks = MAX_ASSEMBLE_BLOCKS.get();
        maxForceNewtons = MAX_FORCE_NEWTONS.get();
        maxTorqueNewtonMeters = MAX_TORQUE_NEWTON_METERS.get();
        defaultLinearDamping = DEFAULT_LINEAR_DAMPING.get();
        defaultAngularDamping = DEFAULT_ANGULAR_DAMPING.get();
        punchCooldownTicks = PUNCH_COOLDOWN_TICKS.get();
        punchStrengthMultiplier = PUNCH_STRENGTH_MULTIPLIER.get();
        punchDownwardMultiplier = PUNCH_DOWNWARD_MULTIPLIER.get();
        punchBaseStrength = PUNCH_BASE_STRENGTH.get();
        punchThirdLawFactor = PUNCH_THIRD_LAW_FACTOR.get();
        handleMaxForce = HANDLE_MAX_FORCE.get();
        handleStiffness = HANDLE_STIFFNESS.get();
        handleDamping = HANDLE_DAMPING.get();
        handleAngularDamping = HANDLE_ANGULAR_DAMPING.get();
        handleMaxRange = HANDLE_MAX_RANGE.get();
        handleMode1LinkDistance = HANDLE_MODE1_LINK_DISTANCE.get();
        handleHoldFloor = HANDLE_HOLD_FLOOR.get();
        handleHoldMax = HANDLE_HOLD_MAX.get();
        handleDropDistanceSlack = HANDLE_DROP_DISTANCE_SLACK.get();
        ropeMaxLength = ROPE_MAX_LENGTH.get();
        ropeSegmentLength = ROPE_SEGMENT_LENGTH.get();
        ropePointMass = ROPE_POINT_MASS.get();
        ropeStiffness = ROPE_STIFFNESS.get();
        ropeJointStiffness = ROPE_JOINT_STIFFNESS.get();
        ropeDamping = ROPE_DAMPING.get();
        ropeVelocityDamping = ROPE_VELOCITY_DAMPING.get();
        ropeStretchPercent = ROPE_STRETCH_PERCENT.get();
        ropeDrag = ROPE_DRAG.get();
        ropeGravityY = ROPE_GRAVITY_Y.get();
        ropeWinchStepTicks = ROPE_WINCH_STEP_TICKS.get();
        ropeWinchStressImpact = ROPE_WINCH_STRESS_IMPACT.get();
        ropeKnotSpacing = ROPE_KNOT_SPACING.get();
        ropePdStiffness = ROPE_PD_STIFFNESS.get();
        ropePdMaxForce = ROPE_PD_MAX_FORCE.get();
        ropeDebugLog = ROPE_DEBUG_LOG.get();
        pushEnabled = PUSH_ENABLED.get();
        pushPlayerMass = PUSH_PLAYER_MASS.get();
        pushCoefficient = PUSH_COEFFICIENT.get();
        pushFriction = PUSH_FRICTION.get();
        pushMaxImpulse = PUSH_MAX_IMPULSE.get();
        pushMassThreshold = PUSH_MASS_THRESHOLD.get();
        pushCooldownTicks = PUSH_COOLDOWN_TICKS.get();
        ambientPlayMaxSoundDistance = AMBIENT_PLAY_MAX_SOUND_DISTANCE.get();
        ambientPlayFadeOutSpeed = AMBIENT_PLAY_FADE_OUT_SPEED.get();
        ambientPlayOcclusionEnabled = AMBIENT_PLAY_OCCLUSION_ENABLED.get();
        ambientPlayOcclusionFactor = AMBIENT_PLAY_OCCLUSION_FACTOR.get();
        ambientPlayDefaultMode = AMBIENT_PLAY_DEFAULT_MODE.get();
        ambientPlayMaxZoneSpan = AMBIENT_PLAY_MAX_ZONE_SPAN.get();
        ambientPlayMaxPlaylistTracks = AMBIENT_PLAY_MAX_PLAYLIST_TRACKS.get();
        lootRingEnabled = LOOT_RING_ENABLED.get();
        lootRingColor = LOOT_RING_COLOR.get();
        lootRingVisibleRange = LOOT_RING_VISIBLE_RANGE.get();
        lootPickupRange = LOOT_PICKUP_RANGE.get();
        lootRingHitRadius = LOOT_RING_HIT_RADIUS.get();
        lootChargeTicks = LOOT_CHARGE_TICKS.get();
        lootPulseSpeed = LOOT_PULSE_SPEED.get();
        lootMinPlayerRespawnRadius = LOOT_MIN_PLAYER_RESPAWN_RADIUS.get();
        lightsRetainDistantLights = LIGHTS_RETAIN_DISTANT_LIGHTS.get();
        lightsMaxDistantLightDistance = LIGHTS_MAX_DISTANT_LIGHT_DISTANCE.get();
        lightsExtendFogForDistantLights = LIGHTS_EXTEND_FOG_FOR_DISTANT_LIGHTS.get();
        chemlightBurnDurationTicks = CHEMLIGHT_BURN_DURATION_TICKS.get();
        chemlightLightRadius = CHEMLIGHT_LIGHT_RADIUS.get();
        chemlightLightIntensity = CHEMLIGHT_LIGHT_INTENSITY.get();
        mapgenEnabled = MAPGEN_ENABLED.get();
        mapgenBlocksPerTick = MAPGEN_BLOCKS_PER_TICK.get();
        mapgenMaxRooms = MAPGEN_MAX_ROOMS.get();
        mapgenMaxBlocks = MAPGEN_MAX_BLOCKS.get();
        mapgenMaxRadius = MAPGEN_MAX_RADIUS.get();
        mapgenLoopEdges = MAPGEN_LOOP_EDGES.get();
        mapgenMaxCaptureAxis = MAPGEN_MAX_CAPTURE_AXIS.get();
        mapgenDefaultZone = MAPGEN_DEFAULT_ZONE.get();
        mapgenNativeElevators = MAPGEN_NATIVE_ELEVATORS.get();
        mapgenCreateElevators = MAPGEN_CREATE_ELEVATORS.get();
        mapgenVs2Ships = MAPGEN_VS2_SHIPS.get();
        mapgenCommandBlockPolicy = MAPGEN_COMMAND_BLOCK_POLICY.get();
    }
}