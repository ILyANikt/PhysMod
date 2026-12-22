package com.physmod.mapgen.model;

import java.util.Locale;

/**
 * Functional role of a captured {@link MapTemplate} in the procedural map generator (mapgen 13.2/13.3).
 *
 * <p>Distinct from {@link com.physmod.structure.AnchorRole} (ROOT/LANDMARK on the in-world anchor):
 * the anchor role marks the generation start point, while the template role drives graph growth,
 * connector compatibility and budget accounting.
 *
 * <ul>
 *   <li>{@link #ROOM} — habitable node, the primary growth unit.</li>
 *   <li>{@link #CORRIDOR} — straight connector segment used for routing / loop edges.</li>
 *   <li>{@link #STAIR} — vertical stairwell node (UP/DOWN connectors only).</li>
 *   <li>{@link #SHAFT} — vertical elevator shaft node ({@code create_elevator_shaft}, never stairwell).</li>
 *   <li>{@link #LANDMARK} — fixed central structure placed first at exact coordinates.</li>
 *   <li>{@link #GATE} — plug / cap template used to seal dead-end open connectors.</li>
 *   <li>{@link #DEAD_END} — terminal room/corridor ("тупик"): docks to a parent but is a graph LEAF —
 *       it never grows children and its open connectors are intentionally closed (no seal plug).</li>
 *   <li>{@link #UNKNOWN} — legacy / unspecified; treated as a room for growth.</li>
 * </ul>
 */
public enum TemplateRole {
    ROOM("room"),
    CORRIDOR("corridor"),
    STAIR("stair"),
    SHAFT("shaft"),
    LANDMARK("landmark"),
    GATE("gate"),
    DEAD_END("dead_end"),
    UNKNOWN("unknown");

    private final String serialName;

    /**
     * User-facing cycle order (sneak+RMB / GUI selectors):
     * room → corridor → stairwell → elevator shaft → gate → dead-end → landmark → room.
     */
    public static final TemplateRole[] CYCLE = {ROOM, CORRIDOR, STAIR, SHAFT, GATE, DEAD_END, LANDMARK};

    TemplateRole(final String serialName) {
        this.serialName = serialName;
    }

    public String serialName() {
        return this.serialName;
    }

    /** Next role in {@link #CYCLE} (UNKNOWN starts at ROOM). */
    public TemplateRole nextInCycle() {
        for (int i = 0; i < CYCLE.length; i++) {
            if (CYCLE[i] == this) {
                return CYCLE[(i + 1) % CYCLE.length];
            }
        }
        return ROOM;
    }

    /**
     * Case-insensitive lookup; anything unrecognized falls back to {@link #UNKNOWN}.
     * Accepts the connector-type aliases {@code stairwell} (STAIR) and
     * {@code create_elevator_shaft}/{@code elevator_shaft} (SHAFT) for mapmaker convenience.
     */
    public static TemplateRole byName(final String name) {
        if (name != null) {
            final String lower = name.toLowerCase(Locale.ROOT);
            for (final TemplateRole role : values()) {
                if (role.serialName.equals(lower)) {
                    return role;
                }
            }
            switch (lower) {
                case "stairwell" -> {
                    return STAIR;
                }
                case "create_elevator_shaft", "elevator_shaft" -> {
                    return SHAFT;
                }
                case "deadend", "terminal", "тупик" -> {
                    return DEAD_END;
                }
                default -> {
                }
            }
        }
        return UNKNOWN;
    }

    /** True for roles that participate in normal graph growth (rooms / corridors / stairs / shafts / dead-ends). */
    public boolean isGrowable() {
        return this == ROOM || this == CORRIDOR || this == STAIR || this == SHAFT || this == DEAD_END || this == UNKNOWN;
    }

    /**
     * True for terminal roles that dock to a parent but are graph LEAVES: they never grow children and
     * their remaining open connectors are intentionally closed (the planner adds no seal plug). S4.
     */
    public boolean isTerminal() {
        return this == DEAD_END;
    }

    /** True for vertical-only roles (stairs and elevator shafts). */
    public boolean isVertical() {
        return this == STAIR || this == SHAFT;
    }

    public String translationKey() {
        return "mapgen.frontmine.role." + this.serialName;
    }
}
