package com.physmod.chemlight.client;

import com.physmod.chemlight.ChemlightEntity;
import com.physmod.chemlight.ChemlightItem;
import com.physmod.chemlight.ChemlightVariant;
import com.physmod.config.PhysModServerConfig;
import com.physmod.lights.client.LightFrame;
import com.physmod.lights.client.RenderLight;
import com.physmod.lights.model.LightShape;
import com.physmod.nvg.client.ClientNvgManager;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * Client-only dynamic light emitter for held {@link ChemlightItem}s and thrown {@link ChemlightEntity}s.
 *
 * <p>Emits lightweight spherical {@link RenderLight} entries directly into {@link LightFrame}
 * (zero {@code LightSavedData} persistence clutter, zero extra network packets, full True Darkness
 * compatibility, daylight attenuation, 3D block occlusion for the nearest active chemlights, and
 * smooth final-100-tick burn-out fade). Called from {@code ClientLightManager}.</p>
 */
public final class ClientChemlightLights {

    private static final double MAX_RANGE_SQ = ChemlightEntity.MAX_LIGHT_RANGE * ChemlightEntity.MAX_LIGHT_RANGE;
    private static final double SHADOW_RANGE = 18.0d;
    private static final double SHADOW_RANGE_SQ = SHADOW_RANGE * SHADOW_RANGE;
    private static final int MAX_SHADOWED_LIGHTS = 4;

    private static final float HELD_RADIUS_SCALE = 0.85f;
    private static final float HELD_INTENSITY_SCALE = 0.82f;

    private static final float DAYLIGHT_MIN_FACTOR = 0.22f;
    private static final float AMBIENT_LOW = 3.0f;
    private static final float AMBIENT_HIGH = 10.0f;
    private static final float BLOCK_LIGHT_WEIGHT = 0.55f;

    // Infrared (IR) chemlight emission profile (active ONLY when ClientNvgManager.isIrVisionActive())
    private static final int IR_RGB = 0xE8FFF0;
    private static final float IR_RED = ((IR_RGB >> 16) & 0xFF) / 255.0f;
    private static final float IR_GREEN = ((IR_RGB >> 8) & 0xFF) / 255.0f;
    private static final float IR_BLUE = (IR_RGB & 0xFF) / 255.0f;
    private static final float IR_INTENSITY = 0.95f;
    private static final float IR_RANGE = 8.5f;

    private static final List<LightCandidate> CANDIDATES = new ArrayList<>(32);
    private static final BlockPos.MutableBlockPos SCRATCH_POS = new BlockPos.MutableBlockPos();
    private static final Comparator<LightCandidate> BY_DIST_SQ = (a, b) -> Double.compare(a.distSq, b.distSq);

    private ClientChemlightLights() {
    }

    /** Returns {@code true} if any nearby player holds a visible active chemlight or any visible active ChemlightEntity exists. */
    public static boolean hasActiveChemlight() {
        final ClientLevel level = Minecraft.getInstance().level;
        if (level == null) {
            return false;
        }
        final boolean irActive = ClientNvgManager.isIrVisionActive();
        for (final Player p : level.players()) {
            if (!p.isSpectator()
                    && (isActivatedVisibleChemlight(p.getMainHandItem(), irActive)
                    || isActivatedVisibleChemlight(p.getOffhandItem(), irActive))) {
                return true;
            }
        }
        for (final Entity e : level.entitiesForRendering()) {
            if (e instanceof ChemlightEntity cl && cl.isAlive() && cl.getRemainingTicks() > 0) {
                if (cl.isInfrared() && !irActive) {
                    continue;
                }
                return true;
            }
        }
        return false;
    }

    /** Emits dynamic lights for all active thrown chemlights and held chemlights into {@code frame}. */
    public static void collect(final LightFrame frame, final Camera camera, final float partialTick) {
        final ClientLevel level = Minecraft.getInstance().level;
        if (level == null || camera == null) {
            return;
        }
        final Vec3 camPos = camera.getPosition();
        final boolean irActive = ClientNvgManager.isIrVisionActive();
        final float baseRadius = (float) PhysModServerConfig.getChemlightLightRadius();
        final float baseIntensity = (float) PhysModServerConfig.getChemlightLightIntensity();
        final boolean visibleEnabled = baseRadius > 0.1f && baseIntensity > 0.01f;
        if (!visibleEnabled && !irActive) {
            return;
        }

        int count = 0;

        // 1. Thrown ChemlightEntities in world
        for (final Entity entity : level.entitiesForRendering()) {
            if (!(entity instanceof ChemlightEntity cl) || !cl.isAlive()) {
                continue;
            }
            final boolean infrared = cl.isInfrared();
            if (infrared && !irActive) {
                continue;
            }
            if (!infrared && !visibleEnabled) {
                continue;
            }
            final float fade = cl.getFadeFactor(partialTick);
            if (fade <= 0.005f) {
                continue;
            }
            final double yOffset = cl.isResting() ? 0.14d : 0.12d;
            final double ex = Mth.lerp(partialTick, cl.xo, cl.getX());
            final double ey = Mth.lerp(partialTick, cl.yo, cl.getY()) + yOffset;
            final double ez = Mth.lerp(partialTick, cl.zo, cl.getZ());
            final double dx = ex - camPos.x;
            final double dy = ey - camPos.y;
            final double dz = ez - camPos.z;
            final double distSq = dx * dx + dy * dy + dz * dz;
            if (distSq > MAX_RANGE_SQ) {
                continue;
            }

            SCRATCH_POS.set(Mth.floor(ex), Mth.floor(ey), Mth.floor(ez));
            if (level.getBlockState(SCRATCH_POS).isSolidRender(level, SCRATCH_POS)) {
                continue;
            }

            final float r;
            final float g;
            final float b;
            final float radius;
            final float intensity;
            if (infrared) {
                r = IR_RED;
                g = IR_GREEN;
                b = IR_BLUE;
                intensity = IR_INTENSITY * fade;
                radius = IR_RANGE * (0.65f + 0.35f * fade);
            } else {
                final ChemlightVariant variant = cl.getVariant();
                r = variant.red();
                g = variant.green();
                b = variant.blue();
                final float ambientScale = computeAmbientAttenuation(level, SCRATCH_POS);
                intensity = baseIntensity * fade * ambientScale;
                radius = baseRadius * (0.65f + 0.35f * fade);
            }
            if (intensity <= 0.002f) {
                continue;
            }
            final LightCandidate slot = acquireCandidate(count++);
            slot.set(dx, dy, dz, distSq, r, g, b, radius, intensity);
        }

        // 2. Held ChemlightItems (main hand or offhand of any nearby player)
        for (final Player player : level.players()) {
            if (player.isSpectator() || !player.isAlive()) {
                continue;
            }
            final ChemlightItem heldItem = heldChemlightItem(player, irActive);
            if (heldItem == null) {
                continue;
            }
            final boolean infrared = heldItem.isInfrared();
            if (!infrared && !visibleEnabled) {
                continue;
            }
            final double baseY = Mth.lerp(partialTick, player.yo, player.getY());
            final double eyeX = Mth.lerp(partialTick, player.xo, player.getX());
            final double eyeY = baseY + player.getEyeHeight();
            final double eyeZ = Mth.lerp(partialTick, player.zo, player.getZ());

            final Vec3 eyePos = new Vec3(eyeX, eyeY, eyeZ);
            final Vec3 look = player.getViewVector(partialTick);
            final double targetX = eyeX + look.x * 0.35d;
            final double targetY = Math.max(baseY + 0.15d, eyeY - 0.18d + look.y * 0.35d);
            final double targetZ = eyeZ + look.z * 0.35d;
            final Vec3 targetPos = new Vec3(targetX, targetY, targetZ);

            final BlockHitResult hit = level.clip(new ClipContext(
                    eyePos,
                    targetPos,
                    ClipContext.Block.COLLIDER,
                    ClipContext.Fluid.NONE,
                    player
            ));

            double lx;
            double ly;
            double lz;
            if (hit.getType() != HitResult.Type.MISS) {
                final Vec3 hitLoc = hit.getLocation();
                if (eyePos.distanceToSqr(hitLoc) > 0.01d) {
                    lx = Mth.lerp(0.65d, eyeX, hitLoc.x);
                    ly = Mth.lerp(0.65d, eyeY, hitLoc.y);
                    lz = Mth.lerp(0.65d, eyeZ, hitLoc.z);
                } else {
                    lx = eyeX;
                    ly = eyeY - 0.25d;
                    lz = eyeZ;
                }
            } else {
                lx = targetX;
                ly = targetY;
                lz = targetZ;
            }

            SCRATCH_POS.set(Mth.floor(lx), Mth.floor(ly), Mth.floor(lz));
            if (level.getBlockState(SCRATCH_POS).isSolidRender(level, SCRATCH_POS)) {
                lx = eyeX;
                ly = eyeY;
                lz = eyeZ;
                SCRATCH_POS.set(Mth.floor(lx), Mth.floor(ly), Mth.floor(lz));
                if (level.getBlockState(SCRATCH_POS).isSolidRender(level, SCRATCH_POS)) {
                    continue;
                }
            }

            final double dx = lx - camPos.x;
            final double dy = ly - camPos.y;
            final double dz = lz - camPos.z;
            final double distSq = dx * dx + dy * dy + dz * dz;
            if (distSq > MAX_RANGE_SQ) {
                continue;
            }

            final float r;
            final float g;
            final float b;
            final float radius;
            final float intensity;
            if (infrared) {
                r = IR_RED;
                g = IR_GREEN;
                b = IR_BLUE;
                radius = IR_RANGE;
                intensity = IR_INTENSITY;
            } else {
                final ChemlightVariant held = heldItem.getVariant();
                r = held.red();
                g = held.green();
                b = held.blue();
                final float ambientScale = computeAmbientAttenuation(level, SCRATCH_POS);
                radius = baseRadius * HELD_RADIUS_SCALE;
                intensity = baseIntensity * HELD_INTENSITY_SCALE * ambientScale;
            }
            if (intensity <= 0.002f) {
                continue;
            }
            final LightCandidate slot = acquireCandidate(count++);
            slot.set(dx, dy, dz, distSq, r, g, b, radius, intensity);
        }

        if (count == 0) {
            return;
        }

        if (count > MAX_SHADOWED_LIGHTS) {
            CANDIDATES.subList(0, count).sort(BY_DIST_SQ);
        }

        int shadowedCount = 0;
        for (int i = 0; i < count; i++) {
            final LightCandidate c = CANDIDATES.get(i);
            final boolean castShadows = shadowedCount < MAX_SHADOWED_LIGHTS && c.distSq <= SHADOW_RANGE_SQ;
            if (castShadows) {
                shadowedCount++;
            }
            emitSphere(frame, c.dx, c.dy, c.dz, c.red, c.green, c.blue, c.radius, c.intensity, !castShadows);
        }
    }

    private static LightCandidate acquireCandidate(final int index) {
        if (index < CANDIDATES.size()) {
            return CANDIDATES.get(index);
        }
        final LightCandidate created = new LightCandidate();
        CANDIDATES.add(created);
        return created;
    }

    /**
     * Smoothly damps chemlight intensity in bright sunlight (down to {@value #DAYLIGHT_MIN_FACTOR}x
     * when effective sky light &ge; 10) while keeping full {@code 1.0x} dim tactical glow in night,
     * caves, and True Darkness (effective sky light &le; 3).
     */
    private static float computeAmbientAttenuation(final ClientLevel level, final BlockPos pos) {
        final int skyLight = level.getBrightness(LightLayer.SKY, pos);
        final int blockLight = level.getBrightness(LightLayer.BLOCK, pos);
        final int skyDarken = Mth.clamp(level.getSkyDarken(), 0, 11);
        final float skyWeight = 1.0f - (float) skyDarken / 11.0f;
        final float effectiveSky = (float) skyLight * skyWeight;
        final float effectiveAmbient = Math.max(effectiveSky, (float) blockLight * BLOCK_LIGHT_WEIGHT);
        if (effectiveAmbient <= AMBIENT_LOW) {
            return 1.0f;
        }
        if (effectiveAmbient >= AMBIENT_HIGH) {
            return DAYLIGHT_MIN_FACTOR;
        }
        final float t = (effectiveAmbient - AMBIENT_LOW) / (AMBIENT_HIGH - AMBIENT_LOW);
        final float smooth = t * t * (3.0f - 2.0f * t);
        return Mth.lerp(smooth, 1.0f, DAYLIGHT_MIN_FACTOR);
    }

    private static void emitSphere(
            final LightFrame frame,
            final double dx, final double dy, final double dz,
            final float red, final float green, final float blue,
            final float radius,
            final float intensity,
            final boolean seeThrough
    ) {
        final RenderLight out = frame.add();
        if (out == null) {
            return;
        }
        out.x = (float) dx;
        out.y = (float) dy;
        out.z = (float) dz;
        out.shaderId = LightShape.SPHERE.shaderId();
        out.red = red;
        out.green = green;
        out.blue = blue;
        out.radius = Math.max(0.25f, radius * 0.28f);
        out.distance = Math.max(0.5f, radius);
        out.intensity = intensity;
        out.atmosphere = 0.035f;
        out.luminosity = 0.14f;
        out.seeThrough = seeThrough;
        out.preferHalfRes = true;
        out.skipContactShadow = true;
        out.vanillaGrid = false;
        out.unloadWithChunk = true;
        out.ignoreFog = false;
    }

    private static boolean isActivatedVisibleChemlight(final ItemStack stack, final boolean irActive) {
        if (stack.isEmpty() || !(stack.getItem() instanceof ChemlightItem cl) || !stack.hasTag()) {
            return false;
        }
        if (cl.isInfrared() && !irActive) {
            return false;
        }
        final CompoundTag tag = stack.getTag();
        return tag != null && tag.getBoolean("Activated") && tag.getInt("RemainingTicks") > 0;
    }

    private static ChemlightItem heldChemlightItem(final Player player, final boolean irActive) {
        final ItemStack main = player.getMainHandItem();
        if (isActivatedVisibleChemlight(main, irActive)) {
            return (ChemlightItem) main.getItem();
        }
        final ItemStack off = player.getOffhandItem();
        if (isActivatedVisibleChemlight(off, irActive)) {
            return (ChemlightItem) off.getItem();
        }
        return null;
    }

    private static final class LightCandidate {
        double dx;
        double dy;
        double dz;
        double distSq;
        float red;
        float green;
        float blue;
        float radius;
        float intensity;

        void set(final double dx, final double dy, final double dz, final double distSq,
                 final float red, final float green, final float blue,
                 final float radius, final float intensity) {
            this.dx = dx;
            this.dy = dy;
            this.dz = dz;
            this.distSq = distSq;
            this.red = red;
            this.green = green;
            this.blue = blue;
            this.radius = radius;
            this.intensity = intensity;
        }
    }
}
