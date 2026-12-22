package com.physmod.mapgen.model;

import org.jetbrains.annotations.Nullable;

import java.util.Locale;

/**
 * Growth layout mode of the procedural map generator (mapgen 13.7). Selects the ORDER in which the
 * growth frontier ({@code MapPlanner.Ctx.frontier}) is expanded — it never changes docking, connector
 * compatibility, budgets, quotas, weights, variant groups, vertical-lock or landmark protection.
 *
 * <ul>
 *   <li>{@link #DEFAULT} — legacy FIFO breadth-first expansion. BYTE-IDENTICAL to pre-13.7 plans:
 *       zero extra RNG draws, zero reordering. The hard default for every legacy save.</li>
 *   <li>{@link #RADIAL} — expand frontier sockets in ascending 3D distance from the layout center
 *       (the primary landmark), so growth radiates outward in all directions. Deterministic,
 *       RNG-free ordering; ties break by (node index, connector index).</li>
 *   <li>{@link #AXIAL} — prefer expansion along the 4 cardinal horizontal axes from the center
 *       (cross / arms): sockets with the smallest lateral offset from the center axes expand first,
 *       then by axial distance. Deterministic, RNG-free; ties break by (node index, connector index).</li>
 * </ul>
 *
 * <p>Persisted per-map on {@code MapProject} (omit-when-DEFAULT, absent-safe). {@link #byName} is the
 * sanitizing lookup (unknown / null → {@link #DEFAULT}); {@link #parseOrNull} is the strict command
 * lookup (unknown → null, so the command can reject bad input). Server-safe; no client imports.
 */
public enum LayoutMode {
    DEFAULT("default"),
    RADIAL("radial"),
    AXIAL("axial");

    private final String serialName;

    LayoutMode(final String serialName) {
        this.serialName = serialName;
    }

    /** Persistence / wire name (lowercase serial). */
    public String serialName() {
        return this.serialName;
    }

    /** Alias of {@link #serialName()} — the name written to NBT. */
    public String persistenceName() {
        return this.serialName;
    }

    public String translationKey() {
        return "mapgen.frontmine.layout." + this.serialName;
    }

    /**
     * Case-insensitive sanitizing lookup with mapmaker aliases; anything unrecognized (or null) falls
     * back to {@link #DEFAULT} so legacy / corrupt values never break planning.
     */
    public static LayoutMode byName(@Nullable final String name) {
        final LayoutMode mode = parseOrNull(name);
        return mode == null ? DEFAULT : mode;
    }

    /**
     * Strict case-insensitive lookup (serial names + aliases). Returns null for unrecognized / null
     * input — used by the command parser to reject an invalid {@code layout=} value with a usage message.
     */
    @Nullable
    public static LayoutMode parseOrNull(@Nullable final String name) {
        if (name == null) {
            return null;
        }
        final String lower = name.trim().toLowerCase(Locale.ROOT);
        for (final LayoutMode mode : values()) {
            if (mode.serialName.equals(lower)) {
                return mode;
            }
        }
        return switch (lower) {
            case "fifo", "legacy", "vanilla", "breadth" -> DEFAULT;
            case "rad", "outward", "radial_out", "sphere" -> RADIAL;
            case "axis", "cross", "arms", "cardinal", "axial_cross" -> AXIAL;
            default -> null;
        };
    }
}
