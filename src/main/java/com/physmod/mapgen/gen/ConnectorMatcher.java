package com.physmod.mapgen.gen;

import com.physmod.mapgen.model.TemplateConnector;
import net.minecraft.core.Direction;

import java.util.Locale;
import java.util.Set;

/**
 * Connector compatibility matrix (mapgen 13.3) — richer than vanilla jigsaw name/target matching.
 *
 * <p>Rules (TZ §1, ANCHORS_TZ §5, FR-3/FR-6):
 * <ul>
 *   <li>Docked connectors must face <b>opposite</b> world directions.</li>
 *   <li>Same {@code zoneGroup}: normal type matrix ({@code room_door} ↔ doors/corridors,
 *       {@code corridor_small}/{@code corridor_wide} ↔ themselves + doors).</li>
 *   <li>Cross-zone joins are allowed <b>only</b> via {@code airlock_transition} ↔ {@code airlock_transition}.</li>
 *   <li>{@code create_elevator_shaft} / {@code elevator_shaft} join only other shaft sections,
 *       <b>vertically</b> (UP/DOWN), and <b>never</b> {@code stairwell}. B1 (batch-2):
 *       {@code elevator_shaft} is the NATIVE FrontMine elevator subtype (controller + cabin placed by
 *       mapgen auto-bind); {@code create_elevator_shaft} stays reserved for the guarded Create variant.</li>
 *   <li>{@code stairwell} joins only other stairwells, vertically.</li>
 *   <li>Unknown types match only the identical type within the same zone (conservative, extensible).</li>
 * </ul>
 *
 * <p>Joint alignment (rollable vs aligned) is enforced by the planner when choosing rotations.
 */
public final class ConnectorMatcher {

    public static final String ROOM_DOOR = "room_door";
    public static final String CORRIDOR_SMALL = "corridor_small";
    public static final String CORRIDOR_WIDE = "corridor_wide";
    public static final String STAIRWELL = "stairwell";
    public static final String CREATE_ELEVATOR_SHAFT = "create_elevator_shaft";
    /** B1 (batch-2): native FrontMine elevator shaft subtype (carries a cabin; auto-bound by mapgen). */
    public static final String ELEVATOR_SHAFT = "elevator_shaft";
    public static final String AIRLOCK_TRANSITION = "airlock_transition";

    /** Known connector types for GUI cycle selectors (order = cycle order). */
    public static final java.util.List<String> KNOWN_TYPES = java.util.List.of(
            ROOM_DOOR, CORRIDOR_SMALL, CORRIDOR_WIDE, STAIRWELL, CREATE_ELEVATOR_SHAFT, ELEVATOR_SHAFT,
            AIRLOCK_TRANSITION);

    private static final Set<String> DOOR_COMPATIBLE = Set.of(ROOM_DOOR, CORRIDOR_SMALL, CORRIDOR_WIDE);

    private ConnectorMatcher() {
    }

    /**
     * Type/zone compatibility (direction opposition is checked separately via {@link #canDock}).
     *
     * <p><b>TZ note (A2, batch-2).</b> Cross-zone joins remain AIRLOCK-ONLY: any
     * {@code airlock_transition} ↔ {@code airlock_transition} pair docks regardless of zone (the
     * current any-airlock behavior is intentionally kept). Coordinate zone volumes
     * ({@code MapProject.zoneAt}/{@code zoneForHull}) override a node's zone for docking budgets and
     * per-zone template selection, but NEVER relax this connector compatibility matrix — a room_door
     * of zone A still cannot dock a room_door of zone B, even inside one coordinate zone volume.
     */
    public static boolean compatible(final TemplateConnector a, final TemplateConnector b) {
        final String ta = norm(a.type());
        final String tb = norm(b.type());
        if (ta.isEmpty() || tb.isEmpty()) {
            return false;
        }
        final boolean sameZone = norm(a.zone()).equals(norm(b.zone()));

        // Vertical specials: shaft only with shaft, stairwell only with stairwell, same zone, never mixed.
        if (isShaft(ta) || isShaft(tb)) {
            return isShaft(ta) && isShaft(tb) && sameZone;
        }
        if (isStair(ta) || isStair(tb)) {
            return isStair(ta) && isStair(tb) && sameZone;
        }
        // Airlock is the only cross-zone bridge.
        if (isAirlock(ta) && isAirlock(tb)) {
            return true;
        }
        if (!sameZone) {
            return false;
        }
        return matrixMatch(ta, tb);
    }

    /** Full dock test: opposite world directions + type/zone compatibility + vertical-axis rule. */
    public static boolean canDock(final Direction worldDirA, final Direction worldDirB,
                                  final TemplateConnector a, final TemplateConnector b) {
        if (worldDirA == null || worldDirB == null || worldDirA != worldDirB.getOpposite()) {
            return false;
        }
        if (!compatible(a, b)) {
            return false;
        }
        // Vertical-only types must dock along the Y axis.
        if (isVerticalType(norm(a.type())) || isVerticalType(norm(b.type()))) {
            return worldDirA.getAxis() == Direction.Axis.Y;
        }
        return true;
    }

    /** Rule-aware compatibility overload delegating to {@link SocketRuleEngine} (mapgen 13.9). */
    public static boolean compatible(@org.jetbrains.annotations.Nullable final com.physmod.mapgen.model.SocketRuleSet rules,
                                     final boolean banSameTemplate,
                                     @org.jetbrains.annotations.Nullable final String templateIdA,
                                     @org.jetbrains.annotations.Nullable final String templateIdB,
                                     final TemplateConnector a, final TemplateConnector b,
                                     @org.jetbrains.annotations.Nullable final String zoneA,
                                     @org.jetbrains.annotations.Nullable final String zoneB) {
        return SocketRuleEngine.compatible(rules, banSameTemplate, templateIdA, templateIdB, a, b, zoneA, zoneB);
    }

    /** Rule-aware dock overload delegating to {@link SocketRuleEngine} (mapgen 13.9). */
    public static boolean canDock(@org.jetbrains.annotations.Nullable final com.physmod.mapgen.model.SocketRuleSet rules,
                                  final boolean banSameTemplate,
                                  @org.jetbrains.annotations.Nullable final String templateIdA,
                                  @org.jetbrains.annotations.Nullable final String templateIdB,
                                  final Direction worldDirA, final Direction worldDirB,
                                  final TemplateConnector a, final TemplateConnector b,
                                  @org.jetbrains.annotations.Nullable final String zoneA,
                                  @org.jetbrains.annotations.Nullable final String zoneB) {
        return SocketRuleEngine.canDock(rules, banSameTemplate, templateIdA, templateIdB,
                worldDirA, worldDirB, a, b, zoneA, zoneB);
    }

    /**
     * True for types that may only connect vertically (stairs / elevator shafts). A4 (batch-2): the
     * planner treats these as implicitly ALIGNED, locked to {@code Rotation.NONE}/{@code Mirror.NONE}
     * (axis-aligned per TZ) regardless of the user joint flag; {@link #canDock} keeps the Y-only rule.
     */
    public static boolean isVerticalType(final String type) {
        return isShaft(type) || isStair(type);
    }

    public static boolean isShaft(final String type) {
        final String t = norm(type);
        return CREATE_ELEVATOR_SHAFT.equals(t) || ELEVATOR_SHAFT.equals(t);
    }

    /** B1 (batch-2): true only for the NATIVE elevator subtype (auto-bind target; never the Create variant). */
    public static boolean isNativeElevatorShaft(final String type) {
        return ELEVATOR_SHAFT.equals(norm(type));
    }

    public static boolean isStair(final String type) {
        return STAIRWELL.equals(norm(type));
    }

    public static boolean isAirlock(final String type) {
        return AIRLOCK_TRANSITION.equals(norm(type));
    }

    public static boolean isCorridor(final String type) {
        final String t = norm(type);
        return CORRIDOR_SMALL.equals(t) || CORRIDOR_WIDE.equals(t);
    }

    private static boolean matrixMatch(final String ta, final String tb) {
        if (ta.equals(tb)) {
            return true; // identical types always match within a zone
        }
        if (ROOM_DOOR.equals(ta)) {
            return DOOR_COMPATIBLE.contains(tb);
        }
        if (ROOM_DOOR.equals(tb)) {
            return DOOR_COMPATIBLE.contains(ta);
        }
        // corridor_small ↔ corridor_wide are NOT interchangeable (different cross-sections).
        return false;
    }

    private static String norm(final String s) {
        return s == null ? "" : s.trim().toLowerCase(Locale.ROOT);
    }
}
