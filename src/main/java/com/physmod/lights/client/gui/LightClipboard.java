package com.physmod.lights.client.gui;

import com.physmod.lights.model.LightData;
import com.physmod.lights.model.LightShape;
import org.jetbrains.annotations.Nullable;

/**
 * Client-only session clipboard for copying decorative light appearance &amp; animation parameters
 * between lights (preserves target position, anchor, shipId, group, and id on paste). Cleared on
 * client logout in {@link com.physmod.lights.client.ClientLightEvents}.
 */
public final class LightClipboard {

    public record Entry(
            LightShape shape,
            String color,
            String color2,
            float radius,
            float distance,
            float intensity,
            float atmosphere,
            float luminosity,
            float angle,
            float stretchX,
            float stretchY,
            float stretchZ,
            boolean seeThrough,
            boolean vanillaGrid,
            boolean unloadWithChunk,
            boolean ignoreFog,
            boolean playerToggleable,
            String animPreset,
            float animSpeed,
            float animAmount
    ) {
        public static Entry from(final LightData data) {
            return new Entry(
                    data.shape(),
                    data.color(),
                    data.color2(),
                    data.radius(),
                    data.distance(),
                    data.intensity(),
                    data.atmosphere(),
                    data.luminosity(),
                    data.angle(),
                    data.stretchX(),
                    data.stretchY(),
                    data.stretchZ(),
                    data.seeThrough(),
                    data.vanillaGrid(),
                    data.unloadWithChunk(),
                    data.ignoreFog(),
                    data.playerToggleable(),
                    data.animPreset(),
                    data.animSpeed(),
                    data.animAmount()
            );
        }

        public LightData.Builder applyTo(final LightData.Builder builder) {
            return builder
                    .shape(this.shape)
                    .color(this.color)
                    .color2(this.color2)
                    .radius(this.radius)
                    .distance(this.distance)
                    .intensity(this.intensity)
                    .atmosphere(this.atmosphere)
                    .luminosity(this.luminosity)
                    .angle(this.angle)
                    .stretch(this.stretchX, this.stretchY, this.stretchZ)
                    .seeThrough(this.seeThrough)
                    .vanillaGrid(this.vanillaGrid)
                    .unloadWithChunk(this.unloadWithChunk)
                    .ignoreFog(this.ignoreFog)
                    .playerToggleable(this.playerToggleable)
                    .animPreset(this.animPreset)
                    .animSpeed(this.animSpeed)
                    .animAmount(this.animAmount);
        }
    }

    @Nullable
    private static Entry stored;

    private LightClipboard() {
    }

    public static void copy(final LightData data) {
        if (data != null) {
            stored = Entry.from(data);
        }
    }

    @Nullable
    public static Entry get() {
        return stored;
    }

    public static boolean hasData() {
        return stored != null;
    }

    public static void clear() {
        stored = null;
    }
}
