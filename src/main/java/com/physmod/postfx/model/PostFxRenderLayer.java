package com.physmod.postfx.model;

import java.util.Locale;

/**
 * Render injection layer for a PostFX preset, zone, or targeted player layer:
 * <ul>
 *   <li>{@link #BELOW_UI}: after the 3D world, hand, and Custom Lights, before HUD/hotbar/menus.</li>
 *   <li>{@link #ABOVE_HUD}: after the in-game HUD/hotbar/crosshair, strictly before screens/menus/ImGui.</li>
 * </ul>
 */
public enum PostFxRenderLayer {
    BELOW_UI(0, "below_ui"),
    ABOVE_HUD(1, "above_hud");

    private static final PostFxRenderLayer[] BY_ID = values();

    private final int id;
    private final String serializedName;
    private final String langKey;

    PostFxRenderLayer(final int id, final String serializedName) {
        this.id = id;
        this.serializedName = serializedName;
        this.langKey = "postfx.frontmine.layer." + serializedName;
    }

    public int id() {
        return this.id;
    }

    public String serializedName() {
        return this.serializedName;
    }

    public String langKey() {
        return this.langKey;
    }

    public static PostFxRenderLayer fromId(final int id) {
        if (id >= 0 && id < BY_ID.length) {
            return BY_ID[id];
        }
        return BELOW_UI;
    }

    public static PostFxRenderLayer byName(final String name) {
        final PostFxRenderLayer parsed = byNameOrNull(name);
        return parsed != null ? parsed : BELOW_UI;
    }

    public static PostFxRenderLayer byNameOrNull(final String name) {
        if (name == null || name.isBlank()) {
            return null;
        }
        final String norm = name.trim().toLowerCase(Locale.ROOT);
        for (final PostFxRenderLayer layer : BY_ID) {
            if (layer.serializedName.equals(norm)) {
                return layer;
            }
        }
        return null;
    }
}
