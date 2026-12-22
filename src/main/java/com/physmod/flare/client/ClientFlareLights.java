package com.physmod.flare.client;

import com.physmod.flare.FlareColor;
import com.physmod.flare.FlareProjectileEntity;
import com.physmod.lights.client.LightFrame;
import com.physmod.lights.client.RenderLight;
import com.physmod.lights.model.LightShape;
import com.physmod.nvg.client.ClientNvgManager;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.phys.Vec3;

/**
 * Client-only dynamic light emitter for active {@link FlareProjectileEntity} signal flares.
 *
 * <p>Called from {@code ClientLightManager.collect(...)}. Emits smooth, balanced spherical
 * {@link RenderLight} entries with organic chemical burning flicker ({@code ±12%}), shadow-free
 * diffused sky light ({@code seeThrough = true} — zero per-tick occlusion grid rebuilds or harsh
 * flickering shadow stripes), distant retention ({@code retainDistant = true}), half-res fast
 * shading ({@code preferHalfRes = true, skipContactShadow = true}), and full True Darkness + NVG
 * Infrared ({@link FlareColor#IR}) compatibility.</p>
 */
public final class ClientFlareLights {

    private static final double MAX_LIGHT_DIST = FlareProjectileEntity.MAX_LIGHT_RANGE;
    private static final double MAX_LIGHT_DIST_SQ = MAX_LIGHT_DIST * MAX_LIGHT_DIST;

    // Airborne visible signal flare — peaks ~40 blocks high so a 54-block sphere always reaches
    // the ground directly underneath with a gentle, localized pool of colored light (never blinding!)
    private static final float AIRBORNE_VISIBLE_INTENSITY = 0.38f;
    private static final float AIRBORNE_VISIBLE_RANGE = 54.0f;
    private static final float AIRBORNE_VISIBLE_RADIUS = 8.5f;
    private static final float AIRBORNE_VISIBLE_ATMOSPHERE = 0.035f;
    private static final float AIRBORNE_VISIBLE_LUMINOSITY = 0.09f;

    // Airborne IR signal flare — visible only when ClientNvgManager.isIrVisionActive()
    private static final float AIRBORNE_IR_INTENSITY = 0.35f;
    private static final float AIRBORNE_IR_RANGE = 58.0f;
    private static final float AIRBORNE_IR_RADIUS = 9.0f;
    private static final float AIRBORNE_IR_ATMOSPHERE = 0.03f;
    private static final float AIRBORNE_IR_LUMINOSITY = 0.08f;

    // Grounded dying ember flare (<= 60 ticks after gentle parachute touchdown)
    private static final float GROUNDED_INTENSITY = 0.24f;
    private static final float GROUNDED_RANGE = 12.0f;
    private static final float GROUNDED_RADIUS = 2.4f;
    private static final float GROUNDED_ATMOSPHERE = 0.025f;
    private static final float GROUNDED_LUMINOSITY = 0.06f;

    private static final BlockPos.MutableBlockPos SCRATCH_POS = new BlockPos.MutableBlockPos();

    private ClientFlareLights() {
    }

    /**
     * Returns {@code true} if at least one currently visible burning flare exists in the active
     * client level, enabling True Darkness compatibility automatically whenever a flare is burning.
     */
    public static boolean hasActiveFlare() {
        final ClientLevel level = Minecraft.getInstance().level;
        if (level == null) {
            return false;
        }
        final boolean irActive = ClientNvgManager.isIrVisionActive();
        for (final Entity entity : level.entitiesForRendering()) {
            if (!(entity instanceof FlareProjectileEntity flare) || !flare.isAlive()) {
                continue;
            }
            if (flare.getRemainingTicks() <= 0) {
                continue;
            }
            if (flare.getFlareColor().isInfrared() && !irActive) {
                continue;
            }
            return true;
        }
        return false;
    }

    /** Emits dynamic sphere {@link RenderLight}s for all loaded burning flares within {@value #MAX_LIGHT_DIST} blocks. */
    public static void collect(final LightFrame frame, final Camera camera, final float partialTick) {
        final ClientLevel level = Minecraft.getInstance().level;
        if (level == null || camera == null) {
            return;
        }
        final Vec3 camPos = camera.getPosition();
        final boolean irActive = ClientNvgManager.isIrVisionActive();

        for (final Entity entity : level.entitiesForRendering()) {
            if (!(entity instanceof FlareProjectileEntity flare) || !flare.isAlive()) {
                continue;
            }
            final FlareColor color = flare.getFlareColor();
            // IR flares are invisible to the naked eye and illuminate the battlefield only through NVG/IR optics
            if (color.isInfrared() && !irActive) {
                continue;
            }
            final float fade = flare.getFadeFactor(partialTick);
            if (fade <= 0.005f) {
                continue;
            }

            double ex = Mth.lerp(partialTick, flare.xo, flare.getX());
            double ey = Mth.lerp(partialTick, flare.yo, flare.getY()) + (flare.isGrounded() ? 0.16d : 0.10d);
            double ez = Mth.lerp(partialTick, flare.zo, flare.getZ());

            final double dx = ex - camPos.x;
            final double dy = ey - camPos.y;
            final double dz = ez - camPos.z;
            final double distSq = dx * dx + dy * dy + dz * dz;
            if (distSq > MAX_LIGHT_DIST_SQ) {
                continue;
            }

            // Nudge slightly up if resting right inside a partial/solid block edge so occlusion raymarching never self-blocks
            SCRATCH_POS.set(Mth.floor(ex), Mth.floor(ey), Mth.floor(ez));
            if (level.getBlockState(SCRATCH_POS).isSolidRender(level, SCRATCH_POS)) {
                ey += 0.25d;
                SCRATCH_POS.set(Mth.floor(ex), Mth.floor(ey), Mth.floor(ez));
                if (level.getBlockState(SCRATCH_POS).isSolidRender(level, SCRATCH_POS)) {
                    continue;
                }
            }

            final boolean grounded = flare.isGrounded();
            final float baseIntensity;
            final float baseRange;
            final float baseRadius;
            final float baseAtmosphere;
            final float baseLuminosity;
            if (grounded) {
                baseIntensity = GROUNDED_INTENSITY;
                baseRange = GROUNDED_RANGE;
                baseRadius = GROUNDED_RADIUS;
                baseAtmosphere = GROUNDED_ATMOSPHERE;
                baseLuminosity = GROUNDED_LUMINOSITY;
            } else if (color.isInfrared()) {
                baseIntensity = AIRBORNE_IR_INTENSITY;
                baseRange = AIRBORNE_IR_RANGE;
                baseRadius = AIRBORNE_IR_RADIUS;
                baseAtmosphere = AIRBORNE_IR_ATMOSPHERE;
                baseLuminosity = AIRBORNE_IR_LUMINOSITY;
            } else {
                baseIntensity = AIRBORNE_VISIBLE_INTENSITY;
                baseRange = AIRBORNE_VISIBLE_RANGE;
                baseRadius = AIRBORNE_VISIBLE_RADIUS;
                baseAtmosphere = AIRBORNE_VISIBLE_ATMOSPHERE;
                baseLuminosity = AIRBORNE_VISIBLE_LUMINOSITY;
            }

            final float flicker = flare.getChemicalFlicker(partialTick);
            // Attenuate visible flare light in bright outdoor daylight so it never overpowers sunlight
            // (colored smoke & glowing flame remain the daytime cues; full glow kicks in at dusk/night/indoors).
            float daylightScale = 1.0f;
            if (!color.isInfrared() && level.dimensionType().hasSkyLight()) {
                final float sunAlt = Mth.cos(level.getTimeOfDay(partialTick) * Mth.TWO_PI);
                final float rain = level.getRainLevel(partialTick);
                final float clearDay = Mth.clamp((sunAlt + 0.08f) / 0.36f, 0.0f, 1.0f) * (1.0f - 0.55f * rain);
                final float skyExp = level.getBrightness(net.minecraft.world.level.LightLayer.SKY, SCRATCH_POS) / 15.0f;
                daylightScale = Mth.lerp(clearDay * skyExp, 1.0f, 0.12f);
            }
            final float intensity = baseIntensity * fade * flicker * daylightScale;
            if (intensity <= 0.005f) {
                continue;
            }

            final RenderLight out = frame.add();
            if (out == null) {
                break;
            }
            out.x = (float) (ex - camPos.x);
            out.y = (float) (ey - camPos.y);
            out.z = (float) (ez - camPos.z);
            out.shaderId = LightShape.SPHERE.shaderId();
            out.red = color.red();
            out.green = color.green();
            out.blue = color.blue();
            out.radius = baseRadius * (0.45f + 0.55f * fade);
            out.distance = baseRange * (0.50f + 0.50f * fade);
            out.intensity = intensity;
            out.atmosphere = baseAtmosphere * fade;
            out.luminosity = baseLuminosity * fade;
            // Shadow-free diffused sky light: avoids rebuilding 1/16-block occlusion grids every tick
            out.seeThrough = true;
            out.retainDistant = true;
            out.unloadWithChunk = false;
            out.preferHalfRes = true;
            out.skipContactShadow = true;
            out.vanillaGrid = false;
            out.ignoreFog = false;
        }
    }
}
