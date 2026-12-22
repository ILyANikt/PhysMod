package com.physmod.structure;

import java.util.Locale;

/**
 * Role of a {@link StructureAnchorBlockEntity} in the procedural map generator (mapgen stage 13.1).
 *
 * <ul>
 *   <li>{@link #ROOT} — default root/transfer anchor: the structure copy carrier.</li>
 *   <li>{@link #LANDMARK} — fixed starting point of generation; never moved by the graph solver.</li>
 * </ul>
 *
 * <p>Legacy anchors without a {@code Role} NBT key load as {@link #ROOT}.
 */
public enum AnchorRole {
    ROOT(0),
    LANDMARK(1);

    private final int id;

    AnchorRole(final int id) {
        this.id = id;
    }

    public int id() {
        return this.id;
    }

    /** Numeric id lookup; unknown/legacy ids fall back to {@link #ROOT}. */
    public static AnchorRole byId(final int id) {
        return id == LANDMARK.id ? LANDMARK : ROOT;
    }

    /** Case-insensitive name lookup ({@code "landmark"}); anything else falls back to {@link #ROOT}. */
    public static AnchorRole byName(final String name) {
        return name != null && "landmark".equals(name.toLowerCase(Locale.ROOT)) ? LANDMARK : ROOT;
    }

    /** Lang key of the human-readable role name (shared by GUI, wand feedback and commands). */
    public String translationKey() {
        return this == LANDMARK ? "gui.frontmine.anchor.role.landmark" : "gui.frontmine.anchor.role.root";
    }
}
