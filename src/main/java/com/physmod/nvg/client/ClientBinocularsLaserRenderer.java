package com.physmod.nvg.client;

import com.mojang.blaze3d.platform.GlStateManager;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.BufferUploader;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.Tesselator;
import com.mojang.blaze3d.vertex.VertexFormat;
import com.physmod.PhysMod;
import com.physmod.lights.client.LightGl;
import com.physmod.lights.client.LightShaderCompat;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.phys.Vec3;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.client.event.ClientPlayerNetworkEvent;
import net.minecraftforge.client.event.RenderLevelStageEvent;
import net.minecraftforge.event.GameShuttingDownEvent;
import net.minecraftforge.eventbus.api.EventPriority;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;
import org.joml.Matrix4f;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL12;
import org.lwjgl.opengl.GL13;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL21;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

/**
 * Client-only 3D renderer for Digital Tactical Binoculars 512-block IR Laser Rangefinder beams,
 * pulsing IR target dots, and naked-eye 850nm cherry-red emitter glints.
 *
 * <ul>
 *   <li><strong>NVG / IR Optics Active ({@link ClientNvgManager#isIrVisionActive()}):</strong>
 *       renders a crisp camera-aligned dual-layer volumetric IR laser ribbon (inner hot core
 *       {@code 0.014} + outer bloom sheath {@code 0.055}) in additive phosphor green/white-cyan
 *       plus a pulsing circular IR target dot (up to 384 blocks) and subtle emitter glint on
 *       remote designators.</li>
 *   <li><strong>Naked Eye ({@code !isIrVisionActive()}):</strong> beam and target dot are 100%
 *       invisible; only a subtle 850nm cherry-red emitter diode glint renders right on other
 *       players' binocular lenses within 22 blocks when aimed toward the camera.</li>
 * </ul>
 */
@Mod.EventBusSubscriber(modid = PhysMod.MOD_ID, value = Dist.CLIENT, bus = Mod.EventBusSubscriber.Bus.FORGE)
public final class ClientBinocularsLaserRenderer {

    private static final double MAX_DOT_RANGE = 384.0d;
    private static final double MAX_DOT_RANGE_SQ = MAX_DOT_RANGE * MAX_DOT_RANGE;
    private static final double MAX_NAKED_GLINT_RANGE = 22.0d;
    private static final double MAX_NAKED_GLINT_RANGE_SQ = MAX_NAKED_GLINT_RANGE * MAX_NAKED_GLINT_RANGE;
    private static final double MAX_IR_EMITTER_RANGE_SQ = 128.0d * 128.0d;
    private static final double MIN_DIST_SQ = 0.08d * 0.08d;

    private static final float CORE_HALF_WIDTH = 0.014f;
    private static final float SHEATH_HALF_WIDTH = 0.055f;
    private static final float DOT_NUDGE = 0.06f;

    private static final int DOT_TEX_SIZE = 64;

    private static final List<LaserEntry> FRAME_ENTRIES = new ArrayList<>(8);

    private static int dotTexId = 0;

    private static final class LaserEntry {
        boolean isLocal;
        boolean hasOrigin;
        double origX;
        double origY;
        double origZ;
        double lookX;
        double lookY;
        double lookZ;
        double hitX;
        double hitY;
        double hitZ;
        boolean hasHit;
    }

    private ClientBinocularsLaserRenderer() {
    }

    @SubscribeEvent(priority = EventPriority.NORMAL)
    public static void onRenderLevelStage(final RenderLevelStageEvent event) {
        if (event.getStage() != RenderLevelStageEvent.Stage.AFTER_PARTICLES) {
            return;
        }
        if (LightShaderCompat.isRenderingShadowPass()) {
            return;
        }

        final Minecraft mc = Minecraft.getInstance();
        final ClientLevel level = mc.level;
        final LocalPlayer localPlayer = mc.player;
        final Camera camera = event.getCamera();
        if (level == null || camera == null) {
            return;
        }

        final boolean localActive = ClientBinocularsManager.isLaserActive() && localPlayer != null;
        final Collection<ClientBinocularsManager.RemoteLaserState> remotes =
                ClientBinocularsManager.activeRemoteLasers();
        if (!localActive && remotes.isEmpty()) {
            return;
        }

        final boolean irActive = ClientNvgManager.isIrVisionActive();
        // When naked eye and only the local laser is active, nothing is visible
        if (!irActive && remotes.isEmpty()) {
            return;
        }

        final float partialTick = event.getPartialTick();
        FRAME_ENTRIES.clear();

        if (localActive && irActive) {
            final Vec3 hitPos = ClientBinocularsManager.getLastHitPos();
            if (hitPos != null) {
                final Vec3 eye = localPlayer.getEyePosition(partialTick);
                final Vec3 look = localPlayer.getViewVector(partialTick);
                final LaserEntry entry = new LaserEntry();
                entry.isLocal = true;
                entry.hasOrigin = true;
                entry.origX = eye.x + look.x * 0.35d;
                entry.origY = eye.y + look.y * 0.35d - 0.06d;
                entry.origZ = eye.z + look.z * 0.35d;
                entry.lookX = look.x;
                entry.lookY = look.y;
                entry.lookZ = look.z;
                entry.hitX = hitPos.x;
                entry.hitY = hitPos.y;
                entry.hitZ = hitPos.z;
                entry.hasHit = ClientBinocularsManager.hasLaserHit();
                FRAME_ENTRIES.add(entry);
            }
        }

        for (final ClientBinocularsManager.RemoteLaserState remote : remotes) {
            if (localPlayer != null && remote.playerEntityId == localPlayer.getId()) {
                continue;
            }
            final Entity entity = level.getEntity(remote.playerEntityId);
            final LivingEntity user = (entity instanceof LivingEntity living && living.isAlive()) ? living : null;
            if (!irActive && user == null) {
                continue;
            }
            if (user == null && !remote.hasHit) {
                continue;
            }
            final LaserEntry entry = new LaserEntry();
            entry.isLocal = false;
            entry.hitX = remote.hitX;
            entry.hitY = remote.hitY;
            entry.hitZ = remote.hitZ;
            entry.hasHit = remote.hasHit;
            if (user != null) {
                final Vec3 eye = user.getEyePosition(partialTick);
                final Vec3 look = user.getViewVector(partialTick);
                entry.hasOrigin = true;
                entry.origX = eye.x + look.x * 0.35d;
                entry.origY = eye.y + look.y * 0.35d - 0.06d;
                entry.origZ = eye.z + look.z * 0.35d;
                entry.lookX = look.x;
                entry.lookY = look.y;
                entry.lookZ = look.z;
            }
            FRAME_ENTRIES.add(entry);
        }

        if (FRAME_ENTRIES.isEmpty()) {
            return;
        }

        final Vec3 camPos = camera.getPosition();
        final double camX = camPos.x;
        final double camY = camPos.y;
        final double camZ = camPos.z;

        // Concrete JOML Matrix4f only (zero *fc interface dispatches)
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

        final float pulse = 0.88f + 0.12f * Mth.sin((level.getGameTime() + partialTick) * 0.55f);

        if (irActive) {
            renderIrLaserBeams(mat, camX, camY, camZ, camRightX, camRightY, camRightZ);
            renderIrDotsAndGlints(mat, camX, camY, camZ, camRightX, camRightY, camRightZ, camUpX, camUpY, camUpZ, pulse);
        } else {
            renderNakedEyeEmitterGlints(mat, camX, camY, camZ, camRightX, camRightY, camRightZ, camUpX, camUpY, camUpZ);
        }

        FRAME_ENTRIES.clear();
    }

    // ------------------------------------------------------------------
    // Pass 1: Crisp 3D Volumetric Camera-Aligned IR Laser Ribbons
    // ------------------------------------------------------------------

    private static void renderIrLaserBeams(
            final Matrix4f mat,
            final double camX, final double camY, final double camZ,
            final float camRightX, final float camRightY, final float camRightZ
    ) {
        BufferBuilder buf = null;
        boolean started = false;
        try {
            for (int i = 0; i < FRAME_ENTRIES.size(); i++) {
                final LaserEntry e = FRAME_ENTRIES.get(i);
                if (!e.hasOrigin) {
                    continue;
                }
                final float ax = (float) (e.origX - camX);
                final float ay = (float) (e.origY - camY);
                final float az = (float) (e.origZ - camZ);
                final float bx = (float) (e.hitX - camX);
                final float by = (float) (e.hitY - camY);
                final float bz = (float) (e.hitZ - camZ);

                final float dx = bx - ax;
                final float dy = by - ay;
                final float dz = bz - az;
                final float lenSq = dx * dx + dy * dy + dz * dz;
                if (lenSq < 0.02f) {
                    continue;
                }
                final float invLen = 1.0f / Mth.sqrt(lenSq);
                final float dirX = dx * invLen;
                final float dirY = dy * invLen;
                final float dirZ = dz * invLen;

                // Compute camera-aligned side vector at origin A: cross(dir, -A)
                float sAx = dirY * (-az) - dirZ * (-ay);
                float sAy = dirZ * (-ax) - dirX * (-az);
                float sAz = dirX * (-ay) - dirY * (-ax);
                final float sALen = Mth.sqrt(sAx * sAx + sAy * sAy + sAz * sAz);
                if (sALen > 1.0e-4f) {
                    sAx /= sALen;
                    sAy /= sALen;
                    sAz /= sALen;
                } else {
                    sAx = camRightX;
                    sAy = camRightY;
                    sAz = camRightZ;
                }

                // Compute camera-aligned side vector at endpoint B: cross(dir, -B)
                float sBx = dirY * (-bz) - dirZ * (-by);
                float sBy = dirZ * (-bx) - dirX * (-bz);
                float sBz = dirX * (-by) - dirY * (-bx);
                final float sBLen = Mth.sqrt(sBx * sBx + sBy * sBy + sBz * sBz);
                if (sBLen > 1.0e-4f) {
                    sBx /= sBLen;
                    sBy /= sBLen;
                    sBz /= sBLen;
                } else {
                    sBx = sAx;
                    sBy = sAy;
                    sBz = sAz;
                }

                // Keep ribbon untwisted along its entire length
                if (sAx * sBx + sAy * sBy + sAz * sBz < 0.0f) {
                    sBx = -sBx;
                    sBy = -sBy;
                    sBz = -sBz;
                }

                if (!started) {
                    RenderSystem.enableBlend();
                    RenderSystem.blendFuncSeparate(
                            GlStateManager.SourceFactor.SRC_ALPHA,
                            GlStateManager.DestFactor.ONE,
                            GlStateManager.SourceFactor.ZERO,
                            GlStateManager.DestFactor.ONE
                    );
                    RenderSystem.enableDepthTest();
                    RenderSystem.depthFunc(GL11.GL_LEQUAL);
                    RenderSystem.depthMask(false);
                    RenderSystem.disableCull();
                    RenderSystem.setShader(GameRenderer::getPositionColorShader);
                    RenderSystem.setShaderColor(1.0f, 1.0f, 1.0f, 1.0f);
                    buf = Tesselator.getInstance().getBuilder();
                    buf.begin(VertexFormat.Mode.QUADS, DefaultVertexFormat.POSITION_COLOR);
                    started = true;
                }

                final float distA = Mth.sqrt(ax * ax + ay * ay + az * az);
                final float distB = Mth.sqrt(bx * bx + by * by + bz * bz);

                // Gentle distance thickening keeps 300m beams readable without sub-pixel flicker
                final float sheathA = SHEATH_HALF_WIDTH + Math.min(distA * 0.0008f, 0.20f);
                final float sheathB = SHEATH_HALF_WIDTH + Math.min(distB * 0.0008f, 0.24f);
                final float coreA = CORE_HALF_WIDTH + Math.min(distA * 0.00025f, 0.06f);
                final float coreB = CORE_HALF_WIDTH + Math.min(distB * 0.00025f, 0.08f);

                // Outer soft bloom sheath (phosphor green/white-cyan)
                emitSoftRibbon(
                        buf, mat,
                        ax, ay, az, bx, by, bz,
                        sAx, sAy, sAz, sBx, sBy, sBz,
                        sheathA, sheathB,
                        0.75f, 1.0f, 0.88f, 0.36f
                );

                // Inner hot core
                emitSoftRibbon(
                        buf, mat,
                        ax, ay, az, bx, by, bz,
                        sAx, sAy, sAz, sBx, sBy, sBz,
                        coreA, coreB,
                        0.90f, 1.0f, 0.95f, 0.90f
                );
            }

            if (started && buf != null && buf.building()) {
                BufferUploader.drawWithShader(buf.end());
            }
        } finally {
            if (buf != null && buf.building()) {
                buf.discard();
            }
            if (started) {
                RenderSystem.depthFunc(GL11.GL_LEQUAL);
                RenderSystem.defaultBlendFunc();
                RenderSystem.disableBlend();
                RenderSystem.depthMask(true);
                RenderSystem.enableDepthTest();
                RenderSystem.enableCull();
                RenderSystem.setShaderColor(1.0f, 1.0f, 1.0f, 1.0f);
            }
        }
    }

    /**
     * Emits a 2-quad smooth gradient ribbon (edge alpha 0 -> spine peak alpha -> edge alpha 0)
     * so the beam has soft Gaussian falloff with zero harsh polygon borders.
     */
    private static void emitSoftRibbon(
            final BufferBuilder buf,
            final Matrix4f mat,
            final float ax, final float ay, final float az,
            final float bx, final float by, final float bz,
            final float sAx, final float sAy, final float sAz,
            final float sBx, final float sBy, final float sBz,
            final float halfWA, final float halfWB,
            final float r, final float g, final float b, final float peakAlpha
    ) {
        final float offAx = sAx * halfWA;
        final float offAy = sAy * halfWA;
        final float offAz = sAz * halfWA;
        final float offBx = sBx * halfWB;
        final float offBy = sBy * halfWB;
        final float offBz = sBz * halfWB;

        // Left half: edge (alpha 0) -> center spine (peakAlpha)
        buf.vertex(mat, ax - offAx, ay - offAy, az - offAz).color(r, g, b, 0.0f).endVertex();
        buf.vertex(mat, ax, ay, az).color(r, g, b, peakAlpha).endVertex();
        buf.vertex(mat, bx, by, bz).color(r, g, b, peakAlpha).endVertex();
        buf.vertex(mat, bx - offBx, by - offBy, bz - offBz).color(r, g, b, 0.0f).endVertex();

        // Right half: center spine (peakAlpha) -> edge (alpha 0)
        buf.vertex(mat, ax, ay, az).color(r, g, b, peakAlpha).endVertex();
        buf.vertex(mat, ax + offAx, ay + offAy, az + offAz).color(r, g, b, 0.0f).endVertex();
        buf.vertex(mat, bx + offBx, by + offBy, bz + offBz).color(r, g, b, 0.0f).endVertex();
        buf.vertex(mat, bx, by, bz).color(r, g, b, peakAlpha).endVertex();
    }

    // ------------------------------------------------------------------
    // Pass 2A: Pulsing IR Laser Target Dots + Remote IR Emitter Glints
    // ------------------------------------------------------------------

    private static void renderIrDotsAndGlints(
            final Matrix4f mat,
            final double camX, final double camY, final double camZ,
            final float camRightX, final float camRightY, final float camRightZ,
            final float camUpX, final float camUpY, final float camUpZ,
            final float pulse
    ) {
        BufferBuilder buf = null;
        boolean started = false;
        int prevShaderTex0 = 0;

        try {
            for (int i = 0; i < FRAME_ENTRIES.size(); i++) {
                final LaserEntry e = FRAME_ENTRIES.get(i);

                // 1. Bright pulsing circular IR target dot at hitPos (up to 384 blocks)
                if (e.hasHit) {
                    final double relX = e.hitX - camX;
                    final double relY = e.hitY - camY;
                    final double relZ = e.hitZ - camZ;
                    final double distSq = relX * relX + relY * relY + relZ * relZ;
                    if (distSq <= MAX_DOT_RANGE_SQ && distSq >= MIN_DIST_SQ) {
                        final float dist = (float) Math.sqrt(distSq);
                        final float invDist = 1.0f / dist;
                        final float toCamX = (float) (-relX) * invDist;
                        final float toCamY = (float) (-relY) * invDist;
                        final float toCamZ = (float) (-relZ) * invDist;

                        final float haloRadius = (0.14f + dist * 0.0036f) * pulse;
                        final float coreRadius = (0.048f + dist * 0.0013f) * pulse;

                        final float viewZ = mat.m02() * (float) relX
                                + mat.m12() * (float) relY
                                + mat.m22() * (float) relZ
                                + mat.m32();
                        if (viewZ <= haloRadius + 0.5f) {
                            final float farFade = 1.0f - smooth01((dist - 344.0f) / 40.0f);
                            if (farFade > 0.005f) {
                                if (!started) {
                                    final int texId = ensureDotTexture();
                                    if (texId == 0) {
                                        return;
                                    }
                                    prevShaderTex0 = beginTexturedAdditivePass(texId);
                                    buf = Tesselator.getInstance().getBuilder();
                                    started = true;
                                }
                                final float cx = (float) relX + toCamX * DOT_NUDGE;
                                final float cy = (float) relY + toCamY * DOT_NUDGE;
                                final float cz = (float) relZ + toCamZ * DOT_NUDGE;

                                emitBillboardQuad(buf, mat, cx, cy, cz,
                                        camRightX, camRightY, camRightZ,
                                        camUpX, camUpY, camUpZ,
                                        haloRadius,
                                        0.75f, 1.0f, 0.88f, 0.68f * farFade);
                                emitBillboardQuad(buf, mat, cx, cy, cz,
                                        camRightX, camRightY, camRightZ,
                                        camUpX, camUpY, camUpZ,
                                        coreRadius,
                                        0.96f, 1.0f, 0.98f, 0.96f * farFade);
                            }
                        }
                    }
                }

                // 2. Subtle IR emitter lens flare on OTHER players firing lasers (up to 128 blocks)
                if (!e.isLocal && e.hasOrigin) {
                    final double relX = e.origX - camX;
                    final double relY = e.origY - camY;
                    final double relZ = e.origZ - camZ;
                    final double distSq = relX * relX + relY * relY + relZ * relZ;
                    if (distSq <= MAX_IR_EMITTER_RANGE_SQ && distSq >= MIN_DIST_SQ) {
                        final float dist = (float) Math.sqrt(distSq);
                        final float invDist = 1.0f / dist;
                        final float toCamX = (float) (-relX) * invDist;
                        final float toCamY = (float) (-relY) * invDist;
                        final float toCamZ = (float) (-relZ) * invDist;
                        final float facingDot = (float) (e.lookX * toCamX + e.lookY * toCamY + e.lookZ * toCamZ);
                        if (facingDot > 0.08f) {
                            final float vis = smooth01((facingDot - 0.08f) / 0.45f)
                                    * (1.0f - smooth01((dist - 104.0f) / 24.0f));
                            if (vis > 0.01f) {
                                final float radius = 0.09f + dist * 0.0022f;
                                final float viewZ = mat.m02() * (float) relX
                                        + mat.m12() * (float) relY
                                        + mat.m22() * (float) relZ
                                        + mat.m32();
                                if (viewZ <= radius + 0.5f) {
                                    if (!started) {
                                        final int texId = ensureDotTexture();
                                        if (texId == 0) {
                                            return;
                                        }
                                        prevShaderTex0 = beginTexturedAdditivePass(texId);
                                        buf = Tesselator.getInstance().getBuilder();
                                        started = true;
                                    }
                                    final float cx = (float) relX + toCamX * 0.05f;
                                    final float cy = (float) relY + toCamY * 0.05f;
                                    final float cz = (float) relZ + toCamZ * 0.05f;
                                    emitBillboardQuad(buf, mat, cx, cy, cz,
                                            camRightX, camRightY, camRightZ,
                                            camUpX, camUpY, camUpZ,
                                            radius,
                                            0.80f, 1.0f, 0.90f, 0.60f * vis);
                                }
                            }
                        }
                    }
                }
            }

            if (started && buf != null && buf.building()) {
                BufferUploader.drawWithShader(buf.end());
            }
        } finally {
            if (buf != null && buf.building()) {
                buf.discard();
            }
            if (started) {
                endTexturedAdditivePass(prevShaderTex0);
            }
        }
    }

    // ------------------------------------------------------------------
    // Pass 2B: Naked-Eye 850nm Cherry-Red Emitter Glint (<= 22 blocks)
    // ------------------------------------------------------------------

    private static void renderNakedEyeEmitterGlints(
            final Matrix4f mat,
            final double camX, final double camY, final double camZ,
            final float camRightX, final float camRightY, final float camRightZ,
            final float camUpX, final float camUpY, final float camUpZ
    ) {
        BufferBuilder buf = null;
        boolean started = false;
        int prevShaderTex0 = 0;

        try {
            for (int i = 0; i < FRAME_ENTRIES.size(); i++) {
                final LaserEntry e = FRAME_ENTRIES.get(i);
                if (e.isLocal || !e.hasOrigin) {
                    continue;
                }
                final double relX = e.origX - camX;
                final double relY = e.origY - camY;
                final double relZ = e.origZ - camZ;
                final double distSq = relX * relX + relY * relY + relZ * relZ;
                if (distSq > MAX_NAKED_GLINT_RANGE_SQ || distSq < MIN_DIST_SQ) {
                    continue;
                }

                final float dist = (float) Math.sqrt(distSq);
                final float invDist = 1.0f / dist;
                final float toCamX = (float) (-relX) * invDist;
                final float toCamY = (float) (-relY) * invDist;
                final float toCamZ = (float) (-relZ) * invDist;

                // Strictly directional: only visible when firing toward the observer's camera
                final float facingDot = (float) (e.lookX * toCamX + e.lookY * toCamY + e.lookZ * toCamZ);
                if (facingDot <= 0.20f) {
                    continue;
                }

                final float angleVis = smooth01((facingDot - 0.20f) / 0.50f);
                final float farFade = 1.0f - smooth01((dist - 14.0f) / 8.0f);
                final float vis = angleVis * farFade;
                if (vis <= 0.008f) {
                    continue;
                }

                final float haloRadius = 0.085f + dist * 0.0018f;
                final float coreRadius = 0.045f + dist * 0.0008f;
                final float viewZ = mat.m02() * (float) relX
                        + mat.m12() * (float) relY
                        + mat.m22() * (float) relZ
                        + mat.m32();
                if (viewZ > haloRadius + 0.5f) {
                    continue;
                }

                if (!started) {
                    final int texId = ensureDotTexture();
                    if (texId == 0) {
                        return;
                    }
                    prevShaderTex0 = beginTexturedAdditivePass(texId);
                    buf = Tesselator.getInstance().getBuilder();
                    started = true;
                }

                final float cx = (float) relX + toCamX * 0.05f;
                final float cy = (float) relY + toCamY * 0.05f;
                final float cz = (float) relZ + toCamZ * 0.05f;

                // Subtle 850nm cherry-red emitter diode glint
                emitBillboardQuad(buf, mat, cx, cy, cz,
                        camRightX, camRightY, camRightZ,
                        camUpX, camUpY, camUpZ,
                        haloRadius,
                        0.88f, 0.06f, 0.10f, 0.18f * vis);
                emitBillboardQuad(buf, mat, cx, cy, cz,
                        camRightX, camRightY, camRightZ,
                        camUpX, camUpY, camUpZ,
                        coreRadius,
                        0.92f, 0.08f, 0.12f, 0.34f * vis);
            }

            if (started && buf != null && buf.building()) {
                BufferUploader.drawWithShader(buf.end());
            }
        } finally {
            if (buf != null && buf.building()) {
                buf.discard();
            }
            if (started) {
                endTexturedAdditivePass(prevShaderTex0);
            }
        }
    }

    private static int beginTexturedAdditivePass(final int texId) {
        final int prevShaderTex0 = RenderSystem.getShaderTexture(0);
        RenderSystem.enableBlend();
        RenderSystem.blendFuncSeparate(
                GlStateManager.SourceFactor.SRC_ALPHA,
                GlStateManager.DestFactor.ONE,
                GlStateManager.SourceFactor.ZERO,
                GlStateManager.DestFactor.ONE
        );
        RenderSystem.enableDepthTest();
        RenderSystem.depthFunc(GL11.GL_LEQUAL);
        RenderSystem.depthMask(false);
        RenderSystem.disableCull();
        RenderSystem.setShader(GameRenderer::getPositionTexColorShader);
        RenderSystem.setShaderTexture(0, texId);
        RenderSystem.setShaderColor(1.0f, 1.0f, 1.0f, 1.0f);
        final BufferBuilder buf = Tesselator.getInstance().getBuilder();
        buf.begin(VertexFormat.Mode.QUADS, DefaultVertexFormat.POSITION_TEX_COLOR);
        return prevShaderTex0;
    }

    private static void endTexturedAdditivePass(final int prevShaderTex0) {
        RenderSystem.setShaderTexture(0, prevShaderTex0);
        RenderSystem.depthFunc(GL11.GL_LEQUAL);
        RenderSystem.defaultBlendFunc();
        RenderSystem.disableBlend();
        RenderSystem.depthMask(true);
        RenderSystem.enableDepthTest();
        RenderSystem.enableCull();
        RenderSystem.setShaderColor(1.0f, 1.0f, 1.0f, 1.0f);
    }

    private static void emitBillboardQuad(
            final BufferBuilder buf,
            final Matrix4f mat,
            final float cx, final float cy, final float cz,
            final float rightX, final float rightY, final float rightZ,
            final float upX, final float upY, final float upZ,
            final float halfSize,
            final float r, final float g, final float b, final float a
    ) {
        final float rdx = rightX * halfSize;
        final float rdy = rightY * halfSize;
        final float rdz = rightZ * halfSize;
        final float udx = upX * halfSize;
        final float udy = upY * halfSize;
        final float udz = upZ * halfSize;

        buf.vertex(mat, cx - rdx - udx, cy - rdy - udy, cz - rdz - udz).uv(0.0f, 1.0f).color(r, g, b, a).endVertex();
        buf.vertex(mat, cx - rdx + udx, cy - rdy + udy, cz - rdz + udz).uv(0.0f, 0.0f).color(r, g, b, a).endVertex();
        buf.vertex(mat, cx + rdx + udx, cy + rdy + udy, cz + rdz + udz).uv(1.0f, 0.0f).color(r, g, b, a).endVertex();
        buf.vertex(mat, cx + rdx - udx, cy + rdy - udy, cz + rdz - udz).uv(1.0f, 1.0f).color(r, g, b, a).endVertex();
    }

    private static float smooth01(final float t) {
        final float c = Mth.clamp(t, 0.0f, 1.0f);
        return c * c * (3.0f - 2.0f * c);
    }

    // ------------------------------------------------------------------
    // Procedural Circular Radial Glow Texture + Lifecycle Cleanup
    // ------------------------------------------------------------------

    private static int ensureDotTexture() {
        if (dotTexId != 0) {
            return dotTexId;
        }
        final ByteBuffer rgba = MemoryUtil.memAlloc(DOT_TEX_SIZE * DOT_TEX_SIZE * 4);
        try {
            final float half = (DOT_TEX_SIZE - 1) * 0.5f;
            for (int y = 0; y < DOT_TEX_SIZE; y++) {
                final float dy = (y - half) / half;
                final float dy2 = dy * dy;
                for (int x = 0; x < DOT_TEX_SIZE; x++) {
                    final int a;
                    if (x == 0 || y == 0 || x == DOT_TEX_SIZE - 1 || y == DOT_TEX_SIZE - 1) {
                        a = 0;
                    } else {
                        final float dx = (x - half) / half;
                        final float r2 = dx * dx + dy2;
                        if (r2 >= 1.0f) {
                            a = 0;
                        } else {
                            final float radialMask = (1.0f - r2) * (1.0f - r2);
                            final float core = (float) Math.exp(-r2 * 20.0d) * radialMask;
                            final float halo = 0.52f * (float) Math.exp(-r2 * 4.8d) * radialMask;
                            a = Mth.clamp(Math.round(Mth.clamp(core + halo, 0.0f, 1.0f) * 255.0f), 0, 255);
                        }
                    }
                    rgba.put((byte) 255);
                    rgba.put((byte) 255);
                    rgba.put((byte) 255);
                    rgba.put((byte) a);
                }
            }
            rgba.flip();

            final int prevActive = GL11.glGetInteger(GL13.GL_ACTIVE_TEXTURE);
            final int prevPbo = GL11.glGetInteger(GL21.GL_PIXEL_UNPACK_BUFFER_BINDING);
            final int prevRowLen = GL11.glGetInteger(GL11.GL_UNPACK_ROW_LENGTH);
            final int prevSkipPx = GL11.glGetInteger(GL11.GL_UNPACK_SKIP_PIXELS);
            final int prevSkipRows = GL11.glGetInteger(GL11.GL_UNPACK_SKIP_ROWS);
            final int prevAlign = GL11.glGetInteger(GL11.GL_UNPACK_ALIGNMENT);
            LightGl.activeTexture(0);
            final int prevTex0 = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
            final int tex = LightGl.genTexture();
            try {
                if (prevPbo != 0) {
                    GL15.glBindBuffer(GL21.GL_PIXEL_UNPACK_BUFFER, 0);
                }
                LightGl.bindTexture(0, tex);
                LightGl.texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_LINEAR);
                LightGl.texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_LINEAR);
                LightGl.texParameter(GL11.GL_TEXTURE_2D, GL12.GL_TEXTURE_BASE_LEVEL, 0);
                LightGl.texParameter(GL11.GL_TEXTURE_2D, GL12.GL_TEXTURE_MAX_LEVEL, 0);
                LightGl.texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL12.GL_CLAMP_TO_EDGE);
                LightGl.texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE);
                GL11.glPixelStorei(GL11.GL_UNPACK_ROW_LENGTH, 0);
                GL11.glPixelStorei(GL11.GL_UNPACK_SKIP_PIXELS, 0);
                GL11.glPixelStorei(GL11.GL_UNPACK_SKIP_ROWS, 0);
                GL11.glPixelStorei(GL11.GL_UNPACK_ALIGNMENT, 1);
                GL11.glTexImage2D(GL11.GL_TEXTURE_2D, 0, GL11.GL_RGBA8, DOT_TEX_SIZE, DOT_TEX_SIZE, 0,
                        GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, rgba);
            } finally {
                GL11.glPixelStorei(GL11.GL_UNPACK_ROW_LENGTH, prevRowLen);
                GL11.glPixelStorei(GL11.GL_UNPACK_SKIP_PIXELS, prevSkipPx);
                GL11.glPixelStorei(GL11.GL_UNPACK_SKIP_ROWS, prevSkipRows);
                GL11.glPixelStorei(GL11.GL_UNPACK_ALIGNMENT, prevAlign);
                if (prevPbo != 0) {
                    GL15.glBindBuffer(GL21.GL_PIXEL_UNPACK_BUFFER, prevPbo);
                }
                LightGl.bindTexture(0, prevTex0);
                if (prevActive >= GL13.GL_TEXTURE0) {
                    LightGl.activeTexture(prevActive - GL13.GL_TEXTURE0);
                } else {
                    LightGl.activeTexture(0);
                }
            }
            dotTexId = tex;
            return tex;
        } finally {
            MemoryUtil.memFree(rgba);
        }
    }

    private static void freeResources() {
        FRAME_ENTRIES.clear();
        final int texToDelete = dotTexId;
        dotTexId = 0;
        if (texToDelete != 0) {
            if (RenderSystem.isOnRenderThread()) {
                LightGl.deleteTexture(texToDelete);
            } else {
                RenderSystem.recordRenderCall(() -> LightGl.deleteTexture(texToDelete));
            }
        }
    }

    @SubscribeEvent
    public static void onClientLogout(final ClientPlayerNetworkEvent.LoggingOut event) {
        freeResources();
    }

    @SubscribeEvent
    public static void onGameShutdown(final GameShuttingDownEvent event) {
        freeResources();
    }
}
