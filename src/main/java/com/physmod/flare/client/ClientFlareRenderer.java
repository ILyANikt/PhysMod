package com.physmod.flare.client;

import com.mojang.blaze3d.platform.GlStateManager;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.BufferUploader;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.Tesselator;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.blaze3d.vertex.VertexFormat;
import com.mojang.math.Axis;
import com.physmod.PhysMod;
import com.physmod.flare.FlareColor;
import com.physmod.flare.FlareProjectileEntity;
import com.physmod.lights.client.LightShaderCompat;
import com.physmod.nvg.client.ClientNvgManager;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.client.renderer.LightTexture;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.entity.EntityRenderer;
import net.minecraft.client.renderer.entity.EntityRendererProvider;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.phys.Vec3;
import net.minecraftforge.client.event.RenderLevelStageEvent;
import org.joml.Matrix3f;
import org.joml.Matrix4f;

import java.util.Random;

/**
 * Client renderer &amp; batched particle/sky-beacon engine for {@link FlareProjectileEntity}.
 *
 * <ul>
 *   <li>Renders the 3D burning flare canister plus an unfolded 8-panel 3D mini-parachute canopy
 *       and 4 taut shroud lines when {@link FlareProjectileEntity#isParachuteDeployed()}.</li>
 *   <li>Maintains a zero-allocation ring pool ({@value #MAX_PARTICLES} slots) of textured
 *       non-procedural smoke clouds ({@code frontmine:textures/flare/smoke_cloud.png}) and burning
 *       fire/spark bursts ({@code frontmine:textures/flare/flare_flame.png}) submitted in batched
 *       {@link Tesselator} draws at {@link RenderLevelStageEvent.Stage#AFTER_PARTICLES}.</li>
 *   <li>Renders a vivid long-distance glowing sky beacon star on every burning flare visible up to
 *       256+ blocks away (skipped for {@link FlareColor#IR} unless
 *       {@link ClientNvgManager#isIrVisionActive()}).</li>
 * </ul>
 */
public class ClientFlareRenderer extends EntityRenderer<FlareProjectileEntity> {

    public static final int MAX_PARTICLES = 384;

    private static final ResourceLocation WHITE_TEX = PhysMod.id("textures/misc/white_1x1.png");
    private static final ResourceLocation SMOKE_TEX = PhysMod.id("textures/flare/smoke_cloud.png");
    private static final ResourceLocation FLAME_TEX = PhysMod.id("textures/flare/flare_flame.png");

    private static final double PARTICLE_EMIT_RANGE_SQ = 256.0d * 256.0d;
    private static final double BEACON_MAX_RANGE = 320.0d;
    private static final double BEACON_MAX_RANGE_SQ = BEACON_MAX_RANGE * BEACON_MAX_RANGE;

    private static final int CANOPY_SEGMENTS = 8;
    private static final float[] CANOPY_COS = new float[CANOPY_SEGMENTS + 1];
    private static final float[] CANOPY_SIN = new float[CANOPY_SEGMENTS + 1];

    static {
        for (int i = 0; i <= CANOPY_SEGMENTS; i++) {
            final double angle = (Math.PI * 2.0d * i) / (double) CANOPY_SEGMENTS;
            CANOPY_COS[i] = (float) Math.cos(angle);
            CANOPY_SIN[i] = (float) Math.sin(angle);
        }
    }

    /** Pre-allocated client particle entry (zero per-frame heap allocations). */
    private static final class FlareParticle {
        boolean active;
        boolean flame;
        boolean infrared;
        double x, y, z;
        double prevX, prevY, prevZ;
        double vx, vy, vz;
        float r, g, b;
        float startSize, endSize;
        float baseAlpha;
        float roll, prevRoll, rollSpeed;
        int age, maxAge;
    }

    private static final FlareParticle[] POOL = new FlareParticle[MAX_PARTICLES];
    private static final Random PARTICLE_RNG = new Random(0xF1A2E57L);
    private static int nextSlot = 0;
    private static ClientLevel lastLevel = null;

    static {
        for (int i = 0; i < MAX_PARTICLES; i++) {
            POOL[i] = new FlareParticle();
        }
    }

    public ClientFlareRenderer(final EntityRendererProvider.Context context) {
        super(context);
        this.shadowRadius = 0.0f;
        this.shadowStrength = 0.0f;
    }

    @Override
    public ResourceLocation getTextureLocation(final FlareProjectileEntity entity) {
        return WHITE_TEX;
    }

    // =========================================================================
    // 1. 3D Flare Canister + Unfolded Mini-Parachute Canopy & Shroud Lines
    // =========================================================================

    @Override
    public void render(
            final FlareProjectileEntity entity,
            final float entityYaw,
            final float partialTick,
            final PoseStack poseStack,
            final MultiBufferSource buffer,
            final int packedLight
    ) {
        final FlareColor color = entity.getFlareColor();
        final boolean irActive = ClientNvgManager.isIrVisionActive();
        final boolean glowVisible = !color.isInfrared() || irActive;
        final float fade = entity.getFadeFactor(partialTick);
        final int tipLight = glowVisible ? computeEmissiveLight(packedLight, fade) : packedLight;

        poseStack.pushPose();

        if (entity.isParachuteDeployed() && !entity.isGrounded()) {
            // Pendulum sway pivoting near the parachute suspension point
            final float sway = Mth.lerp(partialTick, entity.prevSwayAngle, entity.swayAngle);
            final float spin = Mth.lerp(partialTick, entity.prevSpinAngle, entity.spinAngle);
            poseStack.translate(0.0d, 1.15d, 0.0d);
            poseStack.mulPose(Axis.YP.rotationDegrees(spin));
            poseStack.mulPose(Axis.ZP.rotationDegrees(sway));
            poseStack.mulPose(Axis.XP.rotationDegrees(sway * 0.45f));
            poseStack.translate(0.0d, -1.15d, 0.0d);

            renderCanister(poseStack, buffer, packedLight, tipLight, color, glowVisible, fade, true);
            renderParachute(poseStack, buffer, packedLight, color, glowVisible, fade);
        } else if (entity.isGrounded()) {
            // Resting horizontally on the floor as a burning road-flare
            poseStack.translate(0.0d, 0.055d, 0.0d);
            poseStack.mulPose(Axis.YP.rotationDegrees(entity.getRestYaw()));
            poseStack.mulPose(Axis.XP.rotationDegrees(90.0f));
            renderCanister(poseStack, buffer, packedLight, tipLight, color, glowVisible, fade, false);
        } else {
            // Ballistic flight: brisk spin aligned with trajectory
            poseStack.translate(0.0d, 0.08d, 0.0d);
            final float spin = Mth.lerp(partialTick, entity.prevSpinAngle, entity.spinAngle);
            poseStack.mulPose(Axis.YP.rotationDegrees(spin));
            poseStack.mulPose(Axis.XP.rotationDegrees(spin * 0.85f));
            renderCanister(poseStack, buffer, packedLight, tipLight, color, glowVisible, fade, false);
        }

        poseStack.popPose();
        super.render(entity, entityYaw, partialTick, poseStack, buffer, packedLight);
    }

    /** Renders the metallic flare cartridge, colored identifier band, and incandescent burning tip. */
    private static void renderCanister(
            final PoseStack poseStack,
            final MultiBufferSource buffer,
            final int bodyLight,
            final int tipLight,
            final FlareColor color,
            final boolean glowVisible,
            final float fade,
            final boolean hangingUnderChute
    ) {
        final VertexConsumer vc = buffer.getBuffer(RenderType.entityCutoutNoCull(WHITE_TEX));
        final Matrix4f pose = poseStack.last().pose();
        final Matrix3f normal = poseStack.last().normal();

        final float halfW = 0.048f;
        final float yBottom = hangingUnderChute ? 0.0f : -0.14f;
        final float yTop = yBottom + 0.24f;
        final float yBandBot = yBottom + 0.08f;
        final float yBandTop = yBottom + 0.16f;

        // Upper metallic casing
        drawBox(vc, pose, normal, -halfW, yBandTop, -halfW, halfW, yTop, halfW,
                0.28f, 0.30f, 0.33f, 1.0f, bodyLight);

        // Colored cartridge stripe
        final float bandR = color.isInfrared() ? 0.18f : (color.red() * 0.85f + 0.15f);
        final float bandG = color.isInfrared() ? 0.26f : (color.green() * 0.85f + 0.15f);
        final float bandB = color.isInfrared() ? 0.22f : (color.blue() * 0.85f + 0.15f);
        drawBox(vc, pose, normal, -halfW - 0.002f, yBandBot, -halfW - 0.002f, halfW + 0.002f, yBandTop, halfW + 0.002f,
                bandR, bandG, bandB, 1.0f, bodyLight);

        // Incandescent burning magnesium core at lower nozzle
        final float tipHalf = halfW * 1.12f;
        if (glowVisible && fade > 0.02f) {
            final float tr = Mth.lerp(0.55f * fade, color.red(), 1.0f);
            final float tg = Mth.lerp(0.55f * fade, color.green(), 1.0f);
            final float tb = Mth.lerp(0.55f * fade, color.blue(), 1.0f);
            drawBox(vc, pose, normal, -tipHalf, yBottom - 0.02f, -tipHalf, tipHalf, yBandBot, tipHalf,
                    tr, tg, tb, 1.0f, tipLight);
        } else {
            drawBox(vc, pose, normal, -halfW, yBottom, -halfW, halfW, yBandBot, halfW,
                    0.18f, 0.19f, 0.20f, 1.0f, bodyLight);
        }
    }

    /** Renders the 8-panel 3D domed mini-parachute canopy + 4 taut shroud lines above the flare canister. */
    private static void renderParachute(
            final PoseStack poseStack,
            final MultiBufferSource buffer,
            final int ambientLight,
            final FlareColor color,
            final boolean glowVisible,
            final float fade
    ) {
        final Matrix4f pose = poseStack.last().pose();
        final Matrix3f normal = poseStack.last().normal();

        // 1. 4 taut shroud lines from canister eyelet (y = 0.24) up to canopy rim (y = 1.05)
        final VertexConsumer lineVc = buffer.getBuffer(RenderType.lines());
        final float attachY = 0.24f;
        final float rimY = 1.05f;
        final float rimR = 0.56f;
        for (int i = 0; i < 4; i++) {
            final int seg = i * 2;
            final float rx = CANOPY_COS[seg] * rimR;
            final float rz = CANOPY_SIN[seg] * rimR;
            float nx = rx;
            float ny = rimY - attachY;
            float nz = rz;
            final float len = Mth.sqrt(nx * nx + ny * ny + nz * nz);
            if (len > 1.0e-5f) {
                nx /= len;
                ny /= len;
                nz /= len;
            }
            lineVc.vertex(pose, 0.0f, attachY, 0.0f).color(0.22f, 0.22f, 0.24f, 0.92f).normal(normal, nx, ny, nz).endVertex();
            lineVc.vertex(pose, rx, rimY, rz).color(0.32f, 0.32f, 0.35f, 0.92f).normal(normal, nx, ny, nz).endVertex();
        }

        // 2. 8-sided 2-tier domed canopy (subtly up-lit from beneath by the flare's burning light!)
        final VertexConsumer quadVc = buffer.getBuffer(RenderType.entityCutoutNoCull(WHITE_TEX));
        final int canopyLight = glowVisible ? computeEmissiveLight(ambientLight, fade * 0.72f) : ambientLight;
        final float glowMix = glowVisible ? (0.36f * fade) : 0.0f;

        final float midY = 1.28f;
        final float midR = 0.38f;
        final float topY = 1.38f;
        final float topR = 0.05f;

        for (int i = 0; i < CANOPY_SEGMENTS; i++) {
            final float c0 = CANOPY_COS[i];
            final float s0 = CANOPY_SIN[i];
            final float c1 = CANOPY_COS[i + 1];
            final float s1 = CANOPY_SIN[i + 1];

            // Subtle alternating gore panel shading (off-white / warm khaki parachute silk)
            final float baseShade = (i & 1) == 0 ? 0.93f : 0.84f;
            final float pr = Mth.lerp(glowMix, baseShade, Math.min(1.0f, color.red() * 0.9f + 0.25f));
            final float pg = Mth.lerp(glowMix, baseShade * 0.97f, Math.min(1.0f, color.green() * 0.9f + 0.25f));
            final float pb = Mth.lerp(glowMix, baseShade * 0.91f, Math.min(1.0f, color.blue() * 0.9f + 0.25f));

            final float avgNx = (c0 + c1) * 0.5f;
            final float avgNz = (s0 + s1) * 0.5f;

            // Lower skirt panel (rim -> mid)
            emitSolidQuad(quadVc, pose, normal,
                    c0 * rimR, rimY, s0 * rimR,
                    c1 * rimR, rimY, s1 * rimR,
                    c1 * midR, midY, s1 * midR,
                    c0 * midR, midY, s0 * midR,
                    pr, pg, pb, 1.0f, canopyLight, avgNx * 0.7f, 0.7f, avgNz * 0.7f);

            // Upper dome panel (mid -> apex)
            emitSolidQuad(quadVc, pose, normal,
                    c0 * midR, midY, s0 * midR,
                    c1 * midR, midY, s1 * midR,
                    c1 * topR, topY, s1 * topR,
                    c0 * topR, topY, s0 * topR,
                    pr * 0.96f, pg * 0.96f, pb * 0.96f, 1.0f, canopyLight, avgNx * 0.35f, 0.94f, avgNz * 0.35f);
        }
    }

    private static void drawBox(
            final VertexConsumer vc,
            final Matrix4f pose,
            final Matrix3f normal,
            final float x0, final float y0, final float z0,
            final float x1, final float y1, final float z1,
            final float r, final float g, final float b, final float a,
            final int light
    ) {
        // +Y top
        emitSolidQuad(vc, pose, normal, x0, y1, z1, x1, y1, z1, x1, y1, z0, x0, y1, z0, r, g, b, a, light, 0.0f, 1.0f, 0.0f);
        // -Y bottom
        emitSolidQuad(vc, pose, normal, x0, y0, z0, x1, y0, z0, x1, y0, z1, x0, y0, z1, r * 0.85f, g * 0.85f, b * 0.85f, a, light, 0.0f, -1.0f, 0.0f);
        // +Z front
        emitSolidQuad(vc, pose, normal, x0, y0, z1, x1, y0, z1, x1, y1, z1, x0, y1, z1, r * 0.95f, g * 0.95f, b * 0.95f, a, light, 0.0f, 0.0f, 1.0f);
        // -Z back
        emitSolidQuad(vc, pose, normal, x1, y0, z0, x0, y0, z0, x0, y1, z0, x1, y1, z0, r * 0.90f, g * 0.90f, b * 0.90f, a, light, 0.0f, 0.0f, -1.0f);
        // +X right
        emitSolidQuad(vc, pose, normal, x1, y0, z1, x1, y0, z0, x1, y1, z0, x1, y1, z1, r * 0.92f, g * 0.92f, b * 0.92f, a, light, 1.0f, 0.0f, 0.0f);
        // -X left
        emitSolidQuad(vc, pose, normal, x0, y0, z0, x0, y0, z1, x0, y1, z1, x0, y1, z0, r * 0.88f, g * 0.88f, b * 0.88f, a, light, -1.0f, 0.0f, 0.0f);
    }

    private static void emitSolidQuad(
            final VertexConsumer vc,
            final Matrix4f pose,
            final Matrix3f normal,
            final float x0, final float y0, final float z0,
            final float x1, final float y1, final float z1,
            final float x2, final float y2, final float z2,
            final float x3, final float y3, final float z3,
            final float r, final float g, final float b, final float a,
            final int light,
            final float nx, final float ny, final float nz
    ) {
        vc.vertex(pose, x0, y0, z0).color(r, g, b, a).uv(0.0f, 0.0f).overlayCoords(OverlayTexture.NO_OVERLAY).uv2(light).normal(normal, nx, ny, nz).endVertex();
        vc.vertex(pose, x1, y1, z1).color(r, g, b, a).uv(1.0f, 0.0f).overlayCoords(OverlayTexture.NO_OVERLAY).uv2(light).normal(normal, nx, ny, nz).endVertex();
        vc.vertex(pose, x2, y2, z2).color(r, g, b, a).uv(1.0f, 1.0f).overlayCoords(OverlayTexture.NO_OVERLAY).uv2(light).normal(normal, nx, ny, nz).endVertex();
        vc.vertex(pose, x3, y3, z3).color(r, g, b, a).uv(0.0f, 1.0f).overlayCoords(OverlayTexture.NO_OVERLAY).uv2(light).normal(normal, nx, ny, nz).endVertex();
    }

    // =========================================================================
    // 2. Client Particle Pool Tick & Spawner (MAX_PARTICLES = 384)
    // =========================================================================

    /** Clears all pooled particles on disconnect / world unload. */
    public static void clearParticles() {
        for (int i = 0; i < MAX_PARTICLES; i++) {
            POOL[i].active = false;
        }
        nextSlot = 0;
        lastLevel = null;
    }

    /** Advances pooled smoke/fire particles and emits fresh plumes from active flares (called at ClientTick END). */
    public static void tickParticles(final Minecraft mc) {
        final ClientLevel level = mc.level;
        if (level == null) {
            if (lastLevel != null) {
                clearParticles();
            }
            return;
        }
        if (level != lastLevel) {
            clearParticles();
            lastLevel = level;
        }
        if (mc.isPaused()) {
            return;
        }

        // 1. Advance existing particles
        for (int i = 0; i < MAX_PARTICLES; i++) {
            final FlareParticle p = POOL[i];
            if (!p.active) {
                continue;
            }
            p.age++;
            if (p.age >= p.maxAge) {
                p.active = false;
                continue;
            }
            p.prevX = p.x;
            p.prevY = p.y;
            p.prevZ = p.z;
            p.prevRoll = p.roll;

            p.x += p.vx;
            p.y += p.vy;
            p.z += p.vz;
            p.roll += p.rollSpeed;

            if (p.flame) {
                p.vx *= 0.90d;
                p.vy = p.vy * 0.90d - 0.008d;
                p.vz *= 0.90d;
            } else {
                // Billowing warm smoke rises gently and slows horizontally
                p.vx *= 0.955d;
                p.vy = p.vy * 0.965d + 0.0018d;
                p.vz *= 0.955d;
            }
        }

        // 2. Emit new textured smoke clouds & fire/spark bursts from active flares
        final Camera camera = mc.gameRenderer.getMainCamera();
        final Vec3 camPos = camera.getPosition();

        for (final Entity entity : level.entitiesForRendering()) {
            if (!(entity instanceof FlareProjectileEntity flare) || !flare.isAlive()) {
                continue;
            }
            final float fade = flare.getFadeFactor(0.0f);
            if (fade <= 0.03f) {
                continue;
            }
            final double fx = flare.getX();
            final double fy = flare.getY() + (flare.isGrounded() ? 0.09d : 0.04d);
            final double fz = flare.getZ();
            final double dx = fx - camPos.x;
            final double dy = fy - camPos.y;
            final double dz = fz - camPos.z;
            if (dx * dx + dy * dy + dz * dz > PARTICLE_EMIT_RANGE_SQ) {
                continue;
            }

            final FlareColor color = flare.getFlareColor();
            final boolean launching = !flare.isParachuteDeployed() && !flare.isGrounded();

            // Colored billowing smoke cloud (every tick during launch trail, every 2 ticks while descending/grounded)
            if (launching || ((flare.tickCount + flare.getId()) & 1) == 0) {
                final FlareParticle smoke = allocParticle();
                smoke.active = true;
                smoke.flame = false;
                smoke.infrared = color.isInfrared();
                final double ox = (PARTICLE_RNG.nextDouble() - 0.5d) * 0.12d;
                final double oy = (PARTICLE_RNG.nextDouble() - 0.5d) * 0.08d;
                final double oz = (PARTICLE_RNG.nextDouble() - 0.5d) * 0.12d;
                smoke.x = fx + ox;
                smoke.y = fy + oy;
                smoke.z = fz + oz;
                smoke.prevX = smoke.x;
                smoke.prevY = smoke.y;
                smoke.prevZ = smoke.z;
                smoke.vx = (PARTICLE_RNG.nextDouble() - 0.5d) * 0.028d;
                smoke.vy = 0.022d + PARTICLE_RNG.nextDouble() * 0.028d;
                smoke.vz = (PARTICLE_RNG.nextDouble() - 0.5d) * 0.028d;
                smoke.r = color.smokeRed();
                smoke.g = color.smokeGreen();
                smoke.b = color.smokeBlue();
                smoke.startSize = launching ? 0.22f : 0.28f;
                smoke.endSize = (launching ? 1.25f : 1.85f) + PARTICLE_RNG.nextFloat() * 0.45f;
                smoke.baseAlpha = (launching ? 0.48f : 0.58f) * fade;
                smoke.roll = PARTICLE_RNG.nextFloat() * Mth.TWO_PI;
                smoke.prevRoll = smoke.roll;
                smoke.rollSpeed = (PARTICLE_RNG.nextFloat() - 0.5f) * 0.08f;
                smoke.age = 0;
                smoke.maxAge = 34 + PARTICLE_RNG.nextInt(22);
            }

            // Burning magnesium fire / spark burst (every tick while active)
            final int flameCount = launching ? 2 : 1;
            for (int f = 0; f < flameCount; f++) {
                final FlareParticle spark = allocParticle();
                spark.active = true;
                spark.flame = true;
                spark.infrared = color.isInfrared();
                spark.x = fx + (PARTICLE_RNG.nextDouble() - 0.5d) * 0.08d;
                spark.y = fy + (PARTICLE_RNG.nextDouble() - 0.5d) * 0.06d;
                spark.z = fz + (PARTICLE_RNG.nextDouble() - 0.5d) * 0.08d;
                spark.prevX = spark.x;
                spark.prevY = spark.y;
                spark.prevZ = spark.z;
                spark.vx = (PARTICLE_RNG.nextDouble() - 0.5d) * 0.065d;
                spark.vy = -0.025d + PARTICLE_RNG.nextDouble() * 0.045d;
                spark.vz = (PARTICLE_RNG.nextDouble() - 0.5d) * 0.065d;
                spark.r = Mth.lerp(0.58f, color.red(), 1.0f);
                spark.g = Mth.lerp(0.58f, color.green(), 1.0f);
                spark.b = Mth.lerp(0.58f, color.blue(), 1.0f);
                spark.startSize = 0.24f + PARTICLE_RNG.nextFloat() * 0.16f;
                spark.endSize = 0.05f + PARTICLE_RNG.nextFloat() * 0.06f;
                spark.baseAlpha = 0.92f * fade;
                spark.roll = PARTICLE_RNG.nextFloat() * Mth.TWO_PI;
                spark.prevRoll = spark.roll;
                spark.rollSpeed = (PARTICLE_RNG.nextFloat() - 0.5f) * 0.35f;
                spark.age = 0;
                spark.maxAge = 5 + PARTICLE_RNG.nextInt(6);
            }
        }
    }

    private static FlareParticle allocParticle() {
        final FlareParticle slot = POOL[nextSlot];
        nextSlot = (nextSlot + 1) % MAX_PARTICLES;
        return slot;
    }

    // =========================================================================
    // 3. Batched Smoke / Fire Billboards + Long-Range Sky Beacon (AFTER_PARTICLES)
    // =========================================================================

    public static void renderBatchedEffects(final RenderLevelStageEvent event) {
        if (event.getStage() != RenderLevelStageEvent.Stage.AFTER_PARTICLES) {
            return;
        }
        if (LightShaderCompat.isRenderingShadowPass()) {
            return;
        }
        final Minecraft mc = Minecraft.getInstance();
        final ClientLevel level = mc.level;
        final Camera camera = event.getCamera();
        if (level == null || camera == null) {
            return;
        }

        final float partialTick = event.getPartialTick();
        final Vec3 camPos = camera.getPosition();
        final double camX = camPos.x;
        final double camY = camPos.y;
        final double camZ = camPos.z;
        final boolean irActive = ClientNvgManager.isIrVisionActive();

        // Concrete JOML Matrix4f (zero *fc interface dispatches): rows 0 & 1 give camera screen Right & Up
        final Matrix4f mat = event.getPoseStack().last().pose();
        float camRightX = mat.m00();
        float camRightY = mat.m10();
        float camRightZ = mat.m20();
        final float rightLen = Mth.sqrt(camRightX * camRightX + camRightY * camRightY + camRightZ * camRightZ);
        if (rightLen > 1.0e-5f) {
            camRightX /= rightLen;
            camRightY /= rightLen;
            camRightZ /= rightLen;
        } else {
            camRightX = 1.0f;
            camRightY = 0.0f;
            camRightZ = 0.0f;
        }

        float camUpX = mat.m01();
        float camUpY = mat.m11();
        float camUpZ = mat.m21();
        final float upLen = Mth.sqrt(camUpX * camUpX + camUpY * camUpY + camUpZ * camUpZ);
        if (upLen > 1.0e-5f) {
            camUpX /= upLen;
            camUpY /= upLen;
            camUpZ /= upLen;
        } else {
            camUpX = 0.0f;
            camUpY = 1.0f;
            camUpZ = 0.0f;
        }

        final int prevShaderTex0 = RenderSystem.getShaderTexture(0);

        // Pass 1: Textured colored smoke clouds (standard alpha blending, ONE Tesselator batch)
        renderSmokeBatch(mat, camX, camY, camZ, camRightX, camRightY, camRightZ, camUpX, camUpY, camUpZ, partialTick, irActive, prevShaderTex0);

        // Pass 2: Textured fire/spark bursts + long-distance glowing sky beacon stars (additive, ONE Tesselator batch)
        renderFlameAndBeaconsBatch(level, mat, camX, camY, camZ, camRightX, camRightY, camRightZ, camUpX, camUpY, camUpZ, partialTick, irActive, prevShaderTex0);
    }

    private static void renderSmokeBatch(
            final Matrix4f mat,
            final double camX, final double camY, final double camZ,
            final float camRightX, final float camRightY, final float camRightZ,
            final float camUpX, final float camUpY, final float camUpZ,
            final float partialTick,
            final boolean irActive,
            final int prevShaderTex0
    ) {
        BufferBuilder buf = null;
        boolean started = false;
        try {
            for (int i = 0; i < MAX_PARTICLES; i++) {
                final FlareParticle p = POOL[i];
                if (!p.active || p.flame) {
                    continue;
                }
                if (p.infrared && !irActive) {
                    continue;
                }
                final float t = Mth.clamp(((float) p.age + partialTick) / (float) p.maxAge, 0.0f, 1.0f);
                final float fadeIn = smooth01(t / 0.16f);
                final float fadeOut = 1.0f - smooth01((t - 0.18f) / 0.82f);
                final float alpha = Mth.clamp(p.baseAlpha * fadeIn * fadeOut, 0.0f, 1.0f);
                if (alpha <= 0.004f) {
                    continue;
                }

                final float rx = (float) (Mth.lerp(partialTick, p.prevX, p.x) - camX);
                final float ry = (float) (Mth.lerp(partialTick, p.prevY, p.y) - camY);
                final float rz = (float) (Mth.lerp(partialTick, p.prevZ, p.z) - camZ);
                final float halfSize = Mth.lerp(t, p.startSize, p.endSize) * 0.5f;

                final float viewZ = mat.m02() * rx + mat.m12() * ry + mat.m22() * rz + mat.m32();
                if (viewZ > halfSize + 0.5f) {
                    continue;
                }

                if (!started) {
                    RenderSystem.enableBlend();
                    RenderSystem.defaultBlendFunc();
                    RenderSystem.enableDepthTest();
                    RenderSystem.depthMask(false);
                    RenderSystem.disableCull();
                    RenderSystem.setShader(GameRenderer::getPositionTexColorShader);
                    RenderSystem.setShaderTexture(0, SMOKE_TEX);
                    RenderSystem.setShaderColor(1.0f, 1.0f, 1.0f, 1.0f);
                    buf = Tesselator.getInstance().getBuilder();
                    buf.begin(VertexFormat.Mode.QUADS, DefaultVertexFormat.POSITION_TEX_COLOR);
                    started = true;
                }

                final float roll = Mth.lerp(partialTick, p.prevRoll, p.roll);
                emitRotatedBillboard(buf, mat, rx, ry, rz,
                        camRightX, camRightY, camRightZ,
                        camUpX, camUpY, camUpZ,
                        halfSize, roll,
                        p.r, p.g, p.b, alpha);
            }
            if (started && buf != null && buf.building()) {
                BufferUploader.drawWithShader(buf.end());
            }
        } finally {
            if (buf != null && buf.building()) {
                buf.discard();
            }
            if (started) {
                RenderSystem.setShaderTexture(0, prevShaderTex0);
                RenderSystem.defaultBlendFunc();
                RenderSystem.disableBlend();
                RenderSystem.depthMask(true);
                RenderSystem.enableDepthTest();
                RenderSystem.enableCull();
                RenderSystem.setShaderColor(1.0f, 1.0f, 1.0f, 1.0f);
            }
        }
    }

    private static void renderFlameAndBeaconsBatch(
            final ClientLevel level,
            final Matrix4f mat,
            final double camX, final double camY, final double camZ,
            final float camRightX, final float camRightY, final float camRightZ,
            final float camUpX, final float camUpY, final float camUpZ,
            final float partialTick,
            final boolean irActive,
            final int prevShaderTex0
    ) {
        final float timeSec = ((float) (level.getGameTime() & 0xFFFFL) + partialTick) / 20.0f;
        BufferBuilder buf = null;
        boolean started = false;

        try {
            // A. Burning fire/spark bursts from particle pool
            for (int i = 0; i < MAX_PARTICLES; i++) {
                final FlareParticle p = POOL[i];
                if (!p.active || !p.flame) {
                    continue;
                }
                if (p.infrared && !irActive) {
                    continue;
                }
                final float t = Mth.clamp(((float) p.age + partialTick) / (float) p.maxAge, 0.0f, 1.0f);
                final float alpha = Mth.clamp(p.baseAlpha * (1.0f - t * t), 0.0f, 1.0f);
                if (alpha <= 0.005f) {
                    continue;
                }

                final float rx = (float) (Mth.lerp(partialTick, p.prevX, p.x) - camX);
                final float ry = (float) (Mth.lerp(partialTick, p.prevY, p.y) - camY);
                final float rz = (float) (Mth.lerp(partialTick, p.prevZ, p.z) - camZ);
                final float halfSize = Mth.lerp(t, p.startSize, p.endSize) * 0.5f;

                final float viewZ = mat.m02() * rx + mat.m12() * ry + mat.m22() * rz + mat.m32();
                if (viewZ > halfSize + 0.5f) {
                    continue;
                }

                if (!started) {
                    buf = beginAdditiveFlameBatch();
                    started = true;
                }
                final float roll = Mth.lerp(partialTick, p.prevRoll, p.roll);
                emitRotatedBillboard(buf, mat, rx, ry, rz,
                        camRightX, camRightY, camRightZ,
                        camUpX, camUpY, camUpZ,
                        halfSize, roll,
                        p.r, p.g, p.b, alpha);
            }

            // B. Long-distance glowing sky beacon stars on every burning flare (visible 256+ blocks away!)
            for (final Entity entity : level.entitiesForRendering()) {
                if (!(entity instanceof FlareProjectileEntity flare) || !flare.isAlive()) {
                    continue;
                }
                final FlareColor color = flare.getFlareColor();
                if (color.isInfrared() && !irActive) {
                    continue;
                }
                final float fade = flare.getFadeFactor(partialTick);
                if (fade <= 0.005f) {
                    continue;
                }

                final double fx = Mth.lerp(partialTick, flare.xo, flare.getX());
                final double fy = Mth.lerp(partialTick, flare.yo, flare.getY()) + (flare.isGrounded() ? 0.09d : 0.04d);
                final double fz = Mth.lerp(partialTick, flare.zo, flare.getZ());

                final double relX = fx - camX;
                final double relY = fy - camY;
                final double relZ = fz - camZ;
                final double distSq = relX * relX + relY * relY + relZ * relZ;
                if (distSq > BEACON_MAX_RANGE_SQ || distSq < 0.04d) {
                    continue;
                }

                final float dist = (float) Math.sqrt(distSq);
                final float farFade = 1.0f - smooth01((dist - 275.0f) / 45.0f);
                final float flicker = flare.getChemicalFlicker(partialTick);
                final float vis = fade * farFade;
                if (vis <= 0.005f) {
                    continue;
                }

                // Distance-scaled optical star bloom so the flare blazes unmistakably at 256+ blocks
                final float sizeScale = (0.55f + 0.45f * fade) * (0.93f + 0.07f * flicker);
                final float haloRadius = (0.78f + dist * 0.032f) * sizeScale;
                final float starRadius = (0.52f + dist * 0.020f) * sizeScale;
                final float coreRadius = (0.30f + dist * 0.012f) * sizeScale;

                final float rx = (float) relX;
                final float ry = (float) relY;
                final float rz = (float) relZ;
                final float viewZ = mat.m02() * rx + mat.m12() * ry + mat.m22() * rz + mat.m32();
                if (viewZ > haloRadius + 1.0f) {
                    continue;
                }

                if (!started) {
                    buf = beginAdditiveFlameBatch();
                    started = true;
                }

                final float idPhase = (flare.getId() & 63) * 0.37f;

                // Layer 1: Wide colored pyrotechnic glow halo
                emitRotatedBillboard(buf, mat, rx, ry, rz,
                        camRightX, camRightY, camRightZ,
                        camUpX, camUpY, camUpZ,
                        haloRadius, timeSec * 0.45f + idPhase,
                        color.red(), color.green(), color.blue(), Mth.clamp(0.76f * vis, 0.0f, 1.0f));

                // Layer 2: Counter-rotating bright star burst
                final float midR = Mth.lerp(0.42f, color.red(), 1.0f);
                final float midG = Mth.lerp(0.42f, color.green(), 1.0f);
                final float midB = Mth.lerp(0.42f, color.blue(), 1.0f);
                emitRotatedBillboard(buf, mat, rx, ry, rz,
                        camRightX, camRightY, camRightZ,
                        camUpX, camUpY, camUpZ,
                        starRadius, -timeSec * 0.72f + idPhase + 0.785398f,
                        midR, midG, midB, Mth.clamp(0.88f * vis, 0.0f, 1.0f));

                // Layer 3: Blinding white-hot magnesium core
                final float hotR = Mth.lerp(0.82f, color.red(), 1.0f);
                final float hotG = Mth.lerp(0.82f, color.green(), 1.0f);
                final float hotB = Mth.lerp(0.82f, color.blue(), 1.0f);
                emitRotatedBillboard(buf, mat, rx, ry, rz,
                        camRightX, camRightY, camRightZ,
                        camUpX, camUpY, camUpZ,
                        coreRadius, 0.0f,
                        hotR, hotG, hotB, Mth.clamp(0.98f * vis, 0.0f, 1.0f));
            }

            if (started && buf != null && buf.building()) {
                BufferUploader.drawWithShader(buf.end());
            }
        } finally {
            if (buf != null && buf.building()) {
                buf.discard();
            }
            if (started) {
                RenderSystem.setShaderTexture(0, prevShaderTex0);
                RenderSystem.defaultBlendFunc();
                RenderSystem.disableBlend();
                RenderSystem.depthMask(true);
                RenderSystem.enableDepthTest();
                RenderSystem.enableCull();
                RenderSystem.setShaderColor(1.0f, 1.0f, 1.0f, 1.0f);
            }
        }
    }

    private static BufferBuilder beginAdditiveFlameBatch() {
        RenderSystem.enableBlend();
        RenderSystem.blendFuncSeparate(
                GlStateManager.SourceFactor.SRC_ALPHA,
                GlStateManager.DestFactor.ONE,
                GlStateManager.SourceFactor.ZERO,
                GlStateManager.DestFactor.ONE
        );
        RenderSystem.enableDepthTest();
        RenderSystem.depthMask(false);
        RenderSystem.disableCull();
        RenderSystem.setShader(GameRenderer::getPositionTexColorShader);
        RenderSystem.setShaderTexture(0, FLAME_TEX);
        RenderSystem.setShaderColor(1.0f, 1.0f, 1.0f, 1.0f);
        final BufferBuilder buf = Tesselator.getInstance().getBuilder();
        buf.begin(VertexFormat.Mode.QUADS, DefaultVertexFormat.POSITION_TEX_COLOR);
        return buf;
    }

    private static void emitRotatedBillboard(
            final BufferBuilder buf,
            final Matrix4f mat,
            final float cx, final float cy, final float cz,
            final float rightX, final float rightY, final float rightZ,
            final float upX, final float upY, final float upZ,
            final float halfSize,
            final float rollRad,
            final float r, final float g, final float b, final float a
    ) {
        final float cos = rollRad == 0.0f ? 1.0f : Mth.cos(rollRad);
        final float sin = rollRad == 0.0f ? 0.0f : Mth.sin(rollRad);

        final float rx = (rightX * cos - upX * sin) * halfSize;
        final float ry = (rightY * cos - upY * sin) * halfSize;
        final float rz = (rightZ * cos - upZ * sin) * halfSize;

        final float ux = (rightX * sin + upX * cos) * halfSize;
        final float uy = (rightY * sin + upY * cos) * halfSize;
        final float uz = (rightZ * sin + upZ * cos) * halfSize;

        buf.vertex(mat, cx - rx - ux, cy - ry - uy, cz - rz - uz).uv(0.0f, 1.0f).color(r, g, b, a).endVertex();
        buf.vertex(mat, cx - rx + ux, cy - ry + uy, cz - rz + uz).uv(0.0f, 0.0f).color(r, g, b, a).endVertex();
        buf.vertex(mat, cx + rx + ux, cy + ry + uy, cz + rz + uz).uv(1.0f, 0.0f).color(r, g, b, a).endVertex();
        buf.vertex(mat, cx + rx - ux, cy + ry - uy, cz + rz - uz).uv(1.0f, 1.0f).color(r, g, b, a).endVertex();
    }

    private static float smooth01(final float t) {
        final float c = Mth.clamp(t, 0.0f, 1.0f);
        return c * c * (3.0f - 2.0f * c);
    }

    private static int computeEmissiveLight(final int ambientPackedLight, final float fade) {
        if (fade >= 0.99f) {
            return LightTexture.FULL_BRIGHT;
        }
        final int ambientBlock = LightTexture.block(ambientPackedLight);
        final int ambientSky = LightTexture.sky(ambientPackedLight);
        final int block = Math.max(ambientBlock, Math.round(Mth.lerp(fade, ambientBlock, 15.0f)));
        final int sky = Math.max(ambientSky, Math.round(Mth.lerp(fade, ambientSky, 15.0f)));
        return LightTexture.pack(Mth.clamp(block, 0, 15), Mth.clamp(sky, 0, 15));
    }
}
