package com.physmod.loot.data;

import java.util.Locale;

/**
 * Operating mode of a {@link com.physmod.loot.entity.LootSpotEntity}.
 *
 * <ul>
 *   <li>{@link #LOOT_SPOT}: rolls from a weighted item pool and/or optional datapack {@code LootTable}.
 *       When {@code respawnTicks == 0} ({@code 0:00}), picking up immediately rolls the next item.</li>
 *   <li>{@link #SHOWCASE}: displays one fixed item template (preserving full NBT).
 *       When {@code respawnTicks == 0} ({@code 0:00}), picking up discards the entity permanently;
 *       when {@code respawnTicks > 0}, it respawns after the timer elapses.</li>
 * </ul>
 */
public enum LootSpotMode {
    LOOT_SPOT("loot_spot"),
    SHOWCASE("showcase");

    private final String serializedName;

    LootSpotMode(final String serializedName) {
        this.serializedName = serializedName;
    }

    public String serializedName() {
        return this.serializedName;
    }

    public static LootSpotMode byOrdinal(final int ordinal) {
        final LootSpotMode[] values = values();
        if (ordinal < 0 || ordinal >= values.length) {
            return LOOT_SPOT;
        }
        return values[ordinal];
    }

    public static LootSpotMode fromName(final String name) {
        if (name == null) {
            return LOOT_SPOT;
        }
        final String lower = name.toLowerCase(Locale.ROOT);
        for (final LootSpotMode mode : values()) {
            if (mode.serializedName.equals(lower)) {
                return mode;
            }
        }
        return LOOT_SPOT;
    }
}
