package com.physmod.config;

import net.minecraftforge.common.ForgeConfigSpec;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Round 7: static registry of every GUI-editable {@link PhysModServerConfig} SERVER key
 * (Boolean/Integer/Double) for the in-game runtime config GUI ({@code com.physmod.client.gui.ServerConfigScreen})
 * and the atomic C2S save ({@code C2SUpdateServerConfigPacket} / {@link ServerConfigEditor}). 13.6 F4 adds the
 * {@code mapgen} section (pacing + budgets + toggles).
 *
 * <p>Each entry carries the live {@link ForgeConfigSpec.ConfigValue} plus the metadata the GUI needs
 * (section, value type, range, slider step, default, full spec comment). The metadata is read back
 * from the built spec — {@code SPEC.getSpec().get(path)} returns the {@link ForgeConfigSpec.ValueSpec}
 * whose {@code getRange()} ({@code getMin()/getMax()/getClazz()}, public in Forge 47.4.2),
 * {@code getComment()} (Forge already appends "Range: …") and {@code getClazz()} describe the key.
 * No reflection, no duplicated range/comment text.
 *
 * <p>The registry covers only the Boolean / Integer / Double keys of the SERVER spec — the three-value
 * {@link ValueType} is all the GUI can edit. The spec ALSO contains non-registerable String/Enum keys
 * ({@code [mapgen] defaultZone}, {@code [mapgen] commandBlockPolicy}); they are not editable here, but
 * {@link ServerConfigEditor#copyConfigTree} preserves them (and any other unregistered key) on every
 * atomic batch rewrite. The registry is built once after
 * {@link PhysModServerConfig#SPEC} is constructed (referencing it forces that class to initialise
 * first) and is immutable afterwards — safe to read from both the client GUI and the server editor.
 */
public final class ServerConfigRegistry {

    /** Wire/GUI value type. The byte id is what {@code C2SUpdateServerConfigPacket.ConfigEdit} carries. */
    public enum ValueType {
        BOOLEAN((byte) 0),
        INT((byte) 1),
        DOUBLE((byte) 2);

        private final byte id;

        ValueType(final byte id) {
            this.id = id;
        }

        public byte id() {
            return this.id;
        }

        public static ValueType byId(final byte id) {
            for (final ValueType t : values()) {
                if (t.id == id) {
                    return t;
                }
            }
            return null;
        }
    }

    /** Section order matches the spec (physics, punch, handle, rope, push, ambientPlay, loot, lights, chemlight, mapgen). */
    public static final List<String> SECTIONS =
            List.of("physics", "punch", "handle", "rope", "push", "ambientPlay", "loot", "lights", "chemlight", "mapgen");

    /**
     * One registered key. {@code value} is the live spec value; {@code min/max/step/defaultValue} are
     * doubles for uniform GUI math (boolean uses 0/1). {@code comment} is the FULL spec comment
     * (including Forge's "Range: …" suffix) used verbatim for the row tooltip.
     */
    public record ConfigEntry(String path, String section, ValueType type,
                              ForgeConfigSpec.ConfigValue<?> value,
                              double min, double max, double step, double defaultValue,
                              String comment) {

        public List<String> pathList() {
            return this.value.getPath();
        }

        public boolean isBoolean() {
            return this.type == ValueType.BOOLEAN;
        }

        /**
         * Current authoritative value as a double (boolean → 1/0). Safe before the spec is loaded
         * (title screen / pre-sync): falls back to the spec default instead of calling
         * {@code ConfigValue.get()}, which throws {@code IllegalStateException} in dev when unloaded.
         */
        public double live() {
            if (!PhysModServerConfig.SPEC.isLoaded()) {
                return this.defaultValue;
            }
            return toDouble(this.value.get());
        }

        /**
         * Validates + coerces a raw wire value to the typed, range-clamped object NightConfig writes.
         * Returns {@code null} for non-finite input. INT rounds to the nearest integer; DOUBLE keeps
         * the exact (clamped) value; BOOLEAN thresholds at 0.5. The GUI clamps identically, so an
         * accepted edit reconciles to the same value the server writes.
         */
        public Object coerce(final double raw) {
            if (!Double.isFinite(raw)) {
                return null;
            }
            return switch (this.type) {
                case BOOLEAN -> raw >= 0.5;
                case INT -> (int) Math.round(clamp(raw, this.min, this.max));
                case DOUBLE -> clamp(raw, this.min, this.max);
            };
        }
    }

    private static final Map<String, ConfigEntry> ENTRIES = new LinkedHashMap<>();
    private static final List<ConfigEntry> ORDERED;

    static {
        // physics (5)
        register(PhysModServerConfig.MAX_ASSEMBLE_BLOCKS, 1);
        register(PhysModServerConfig.MAX_FORCE_NEWTONS, 1.0e6);
        register(PhysModServerConfig.MAX_TORQUE_NEWTON_METERS, 1.0e6);
        register(PhysModServerConfig.DEFAULT_LINEAR_DAMPING, 0.5);
        register(PhysModServerConfig.DEFAULT_ANGULAR_DAMPING, 0.5);
        // punch (5)
        register(PhysModServerConfig.PUNCH_COOLDOWN_TICKS, 1);
        register(PhysModServerConfig.PUNCH_STRENGTH_MULTIPLIER, 0.5);
        register(PhysModServerConfig.PUNCH_DOWNWARD_MULTIPLIER, 0.005);
        register(PhysModServerConfig.PUNCH_BASE_STRENGTH, 0.5);
        register(PhysModServerConfig.PUNCH_THIRD_LAW_FACTOR, 0.01);
        // handle (9)
        register(PhysModServerConfig.HANDLE_MAX_FORCE, 100);
        register(PhysModServerConfig.HANDLE_STIFFNESS, 50);
        register(PhysModServerConfig.HANDLE_DAMPING, 5);
        register(PhysModServerConfig.HANDLE_ANGULAR_DAMPING, 0.5);
        register(PhysModServerConfig.HANDLE_MAX_RANGE, 0.25);
        register(PhysModServerConfig.HANDLE_MODE1_LINK_DISTANCE, 0.1);
        register(PhysModServerConfig.HANDLE_HOLD_FLOOR, 0.1);
        register(PhysModServerConfig.HANDLE_HOLD_MAX, 0.1);
        register(PhysModServerConfig.HANDLE_DROP_DISTANCE_SLACK, 0.25);
        // rope (16)
        register(PhysModServerConfig.ROPE_MAX_LENGTH, 1);
        register(PhysModServerConfig.ROPE_SEGMENT_LENGTH, 0.05);
        register(PhysModServerConfig.ROPE_POINT_MASS, 0.05);
        register(PhysModServerConfig.ROPE_STIFFNESS, 50);
        register(PhysModServerConfig.ROPE_JOINT_STIFFNESS, 1000);
        register(PhysModServerConfig.ROPE_DAMPING, 5);
        register(PhysModServerConfig.ROPE_VELOCITY_DAMPING, 1);
        register(PhysModServerConfig.ROPE_STRETCH_PERCENT, 1);
        register(PhysModServerConfig.ROPE_DRAG, 0.01);
        register(PhysModServerConfig.ROPE_GRAVITY_Y, 0.5);
        register(PhysModServerConfig.ROPE_WINCH_STEP_TICKS, 1);
        register(PhysModServerConfig.ROPE_WINCH_STRESS_IMPACT, 1);
        register(PhysModServerConfig.ROPE_KNOT_SPACING, 1);
        register(PhysModServerConfig.ROPE_PD_STIFFNESS, 100);
        register(PhysModServerConfig.ROPE_PD_MAX_FORCE, 1.0e5);
        register(PhysModServerConfig.ROPE_DEBUG_LOG, 0);
        // push (7)
        register(PhysModServerConfig.PUSH_ENABLED, 0);
        register(PhysModServerConfig.PUSH_PLAYER_MASS, 5);
        register(PhysModServerConfig.PUSH_COEFFICIENT, 0.1);
        register(PhysModServerConfig.PUSH_FRICTION, 0.05);
        register(PhysModServerConfig.PUSH_MAX_IMPULSE, 10);
        register(PhysModServerConfig.PUSH_MASS_THRESHOLD, 1000);
        register(PhysModServerConfig.PUSH_COOLDOWN_TICKS, 1);
        // ambientPlay (7)
        register(PhysModServerConfig.AMBIENT_PLAY_MAX_SOUND_DISTANCE, 1);
        register(PhysModServerConfig.AMBIENT_PLAY_FADE_OUT_SPEED, 0.005);
        register(PhysModServerConfig.AMBIENT_PLAY_OCCLUSION_ENABLED, 0);
        register(PhysModServerConfig.AMBIENT_PLAY_OCCLUSION_FACTOR, 0.05);
        register(PhysModServerConfig.AMBIENT_PLAY_DEFAULT_MODE, 1);
        register(PhysModServerConfig.AMBIENT_PLAY_MAX_ZONE_SPAN, 1);
        register(PhysModServerConfig.AMBIENT_PLAY_MAX_PLAYLIST_TRACKS, 1);
        // loot (8)
        register(PhysModServerConfig.LOOT_RING_ENABLED, 0);
        register(PhysModServerConfig.LOOT_RING_COLOR, 1);
        register(PhysModServerConfig.LOOT_RING_VISIBLE_RANGE, 1.0);
        register(PhysModServerConfig.LOOT_PICKUP_RANGE, 0.25);
        register(PhysModServerConfig.LOOT_RING_HIT_RADIUS, 0.05);
        register(PhysModServerConfig.LOOT_CHARGE_TICKS, 1);
        register(PhysModServerConfig.LOOT_PULSE_SPEED, 0.1);
        register(PhysModServerConfig.LOOT_MIN_PLAYER_RESPAWN_RADIUS, 1.0);
        // lights (3)
        register(PhysModServerConfig.LIGHTS_RETAIN_DISTANT_LIGHTS, 0);
        register(PhysModServerConfig.LIGHTS_MAX_DISTANT_LIGHT_DISTANCE, 32);
        register(PhysModServerConfig.LIGHTS_EXTEND_FOG_FOR_DISTANT_LIGHTS, 0);
        // chemlight (3)
        register(PhysModServerConfig.CHEMLIGHT_BURN_DURATION_TICKS, 100);
        register(PhysModServerConfig.CHEMLIGHT_LIGHT_RADIUS, 0.5);
        register(PhysModServerConfig.CHEMLIGHT_LIGHT_INTENSITY, 0.05);
        // mapgen (10) — 13.6 F4: pacing (blocksPerTick) + global budgets + toggles editable through the
        // validated C2SUpdateServerConfigPacket → ServerConfigEditor.applyBatch path (range-coerce +
        // atomic write + bake + client sync). The generation GUI's pacing slider reuses this path; NO
        // second pump and NO TemplatePlacer internals change. String/Enum keys (defaultZone,
        // commandBlockPolicy) are not registerable here (ValueType covers Boolean/Integer/Double only).
        register(PhysModServerConfig.MAPGEN_BLOCKS_PER_TICK, 16);
        register(PhysModServerConfig.MAPGEN_MAX_ROOMS, 1);
        register(PhysModServerConfig.MAPGEN_MAX_BLOCKS, 1000);
        register(PhysModServerConfig.MAPGEN_MAX_RADIUS, 1);
        register(PhysModServerConfig.MAPGEN_LOOP_EDGES, 1);
        register(PhysModServerConfig.MAPGEN_MAX_CAPTURE_AXIS, 1);
        register(PhysModServerConfig.MAPGEN_ENABLED, 0);
        register(PhysModServerConfig.MAPGEN_NATIVE_ELEVATORS, 0);
        register(PhysModServerConfig.MAPGEN_CREATE_ELEVATORS, 0);
        register(PhysModServerConfig.MAPGEN_VS2_SHIPS, 0);

        ORDERED = Collections.unmodifiableList(new ArrayList<>(ENTRIES.values()));
    }

    private ServerConfigRegistry() {
    }

    /** Reads the type/range/default/comment back from the built spec and stores the entry. */
    private static void register(final ForgeConfigSpec.ConfigValue<?> value, final double step) {
        final List<String> pathList = value.getPath();
        final String path = String.join(".", pathList);
        final String section = pathList.get(0);
        final ForgeConfigSpec.ValueSpec vs =
                (ForgeConfigSpec.ValueSpec) PhysModServerConfig.SPEC.getSpec().get(pathList);
        final Class<?> clazz = vs.getClazz();
        final ValueType type = clazz == Boolean.class ? ValueType.BOOLEAN
                : clazz == Integer.class ? ValueType.INT : ValueType.DOUBLE;
        double min = 0.0;
        double max = 1.0;
        final ForgeConfigSpec.Range<?> range = vs.getRange();
        if (range != null) {
            min = ((Number) range.getMin()).doubleValue();
            max = ((Number) range.getMax()).doubleValue();
        }
        final Object def = value.getDefault();
        final double defaultValue = toDouble(def);
        final String comment = vs.getComment() == null ? "" : vs.getComment();
        ENTRIES.put(path, new ConfigEntry(path, section, type, value, min, max, step, defaultValue, comment));
    }

    private static double toDouble(final Object o) {
        if (o instanceof Boolean b) {
            return b ? 1.0 : 0.0;
        }
        if (o instanceof Number n) {
            return n.doubleValue();
        }
        return 0.0;
    }

    public static double clamp(final double v, final double min, final double max) {
        return Math.max(min, Math.min(max, v));
    }

    /** Lookup by dotted path (e.g. {@code "rope.jointStiffness"}); null if unknown. */
    public static ConfigEntry get(final String path) {
        return ENTRIES.get(path);
    }

    /** All entries in spec order. */
    public static List<ConfigEntry> entries() {
        return ORDERED;
    }

    public static int size() {
        return ENTRIES.size();
    }
}
