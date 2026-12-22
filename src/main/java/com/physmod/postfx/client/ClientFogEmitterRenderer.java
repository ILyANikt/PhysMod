package com.physmod.postfx.client;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.BufferUploader;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.Tesselator;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.blaze3d.vertex.VertexFormat;
import com.physmod.PhysMod;
import com.physmod.lights.client.LightGl;
import com.physmod.lights.client.LightShaderCompat;
import com.physmod.postfx.client.gui.FogEmitterScreen;
import com.physmod.postfx.model.FogEmitterConfig;
import com.physmod.registry.ModItems;
import com.physmod.util.EditorPermissions;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.core.BlockPos;
import net.minecraft.util.Mth;
import net.minecraft.world.phys.Vec3;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.client.event.ClientPlayerNetworkEvent;
import net.minecraftforge.client.event.RenderLevelStageEvent;
import net.minecraftforge.event.GameShuttingDownEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;
import org.joml.Matrix3f;
import org.joml.Matrix4f;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL12;
import org.lwjgl.opengl.GL13;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;
import java.util.Map;

/**
 * Client-only 3D renderer for {@code frontmine:fog_emitter}:
 * <ol>
 *   <li><strong>Creative 3D Volume Wireframe &amp; Orientation Arrow</strong>
 *       ({@link RenderLevelStageEvent.Stage#AFTER_TRANSLUCENT_BLOCKS}): visible strictly to
 *       Creative players holding {@code frontmine:fog_emitter} or
 *       {@code frontmine:visual_configurator}, or while {@link FogEmitterScreen} is open.</li>
 *   <li><strong>Batched Distance-Faded Dust Motes</strong>
 *       ({@link RenderLevelStageEvent.Stage#AFTER_PARTICLES}): renders all active motes from
 *       {@link ClientFogEmitterManager} in ONE {@link Tesselator} {@code QUADS} draw call with
 *       true per-mote smooth fade-in, smooth fade-out, distance fade, and nearby light boost.</li>
 * </ol>
 */
@Mod.EventBusSubscriber(modid = PhysMod.MOD_ID, value = Dist.CLIENT, bus = Mod.EventBusSubscriber.Bus.FORGE)
public final class ClientFogEmitterRenderer {

    private static final double MAX_WIREFRAME_DIST_SQ = 96.0d * 96.0d;
    private static final int RING_SEGMENTS = 24;
    private static final int DUST_TEX_SIZE = 16;

    // Scratch arrays (zero per-frame heap allocation)
    private static final float[] P0 = new float[3];
    private static final float[] P1 = new float[3];
    private static final float[] CORNERS_X = new float[8];
    private static final float[] CORNERS_Y = new float[8];
    private static final float[] CORNERS_Z = new float[8];

    private static int dustSpriteTex = 0;

    private ClientFogEmitterRenderer() {
    }

    @SubscribeEvent
    public static void onRenderLevelStage(final RenderLevelStageEvent event) {
        if (LightShaderCompat.isRenderingShadowPass()) {
            return;
        }
        final RenderLevelStageEvent.Stage stage = event.getStage();
        if (stage == RenderLevelStageEvent.Stage.AFTER_TRANSLUCENT_BLOCKS) {
            renderCreativeWireframes(event);
        } else if (stage == RenderLevelStageEvent.Stage.AFTER_PARTICLES) {
            renderDustSprites(event);
        }
    }

    // ------------------------------------------------------------------
    // 1. Creative 3D Volume Wireframes & Orientation Arrows
    // ------------------------------------------------------------------

    private static boolean shouldShowWireframes(final Minecraft mc) {
        final LocalPlayer player = mc.player;
        if (!EditorPermissions.canUseEditor(player) || mc.level == null) {
            return false;
        }
        if (mc.screen instanceof FogEmitterScreen) {
            return true;
        }
        return player.getMainHandItem().is(ModItems.FOG_EMITTER.get())
                || player.getOffhandItem().is(ModItems.FOG_EMITTER.get())
                || player.getMainHandItem().is(ModItems.VISUAL_CONFIGURATOR.get())
                || player.getOffhandItem().is(ModItems.VISUAL_CONFIGURATOR.get());
    }

    private static void renderCreativeWireframes(final RenderLevelStageEvent event) {
        final Minecraft mc = Minecraft.getInstance();
        if (mc == null || !shouldShowWireframes(mc) || !ClientFogEmitterManager.hasAnyEmitter()) {
            return;
        }

        final Vec3 camPos = event.getCamera().getPosition();
        final PoseStack poseStack = event.getPoseStack();
        final MultiBufferSource.BufferSource buffers = mc.renderBuffers().bufferSource();
        final VertexConsumer vc = buffers.getBuffer(RenderType.lines());

        poseStack.pushPose();
        final PoseStack.Pose pose = poseStack.last();
        final Matrix4f mat = pose.pose();
        final Matrix3f nMat = pose.normal();

        final BlockPos editingPos = (mc.screen instanceof FogEmitterScreen screen) ? screen.getPos() : null;
        final BlockPos previewPos = ClientFogEmitterManager.getPreviewPos();
        if (previewPos != null) {
            drawEmitterWireframe(vc, mat, nMat, previewPos,
                    ClientFogEmitterManager.getEffectiveConfig(previewPos),
                    camPos, previewPos.equals(editingPos));
        }
        for (final Map.Entry<BlockPos, FogEmitterConfig> e : ClientFogEmitterManager.serverEmittersView().entrySet()) {
            final BlockPos pos = e.getKey();
            if (previewPos != null && previewPos.equals(pos)) {
                continue;
            }
            drawEmitterWireframe(vc, mat, nMat, pos, e.getValue(), camPos, pos.equals(editingPos));
        }

        poseStack.popPose();
        buffers.endBatch(RenderType.lines());
    }

    private static void drawEmitterWireframe(
            final VertexConsumer vc, final Matrix4f mat, final Matrix3f nMat,
            final BlockPos pos, final FogEmitterConfig cfg,
            final Vec3 camPos, final boolean selected
    ) {
        final double ax = pos.getX() + 0.5d - camPos.x;
        final double ay = pos.getY() + 0.5d - camPos.y;
        final double az = pos.getZ() + 0.5d - camPos.z;
        final double cx = ax + cfg.offsetX();
        final double cy = ay + cfg.offsetY();
        final double cz = az + cfg.offsetZ();

        final double distSq = cx * cx + cy * cy + cz * cz;
        final double maxR = Math.sqrt(MAX_WIREFRAME_DIST_SQ) + cfg.boundingRadius();
        if (distSq > maxR * maxR) {
            return;
        }

        final float r;
        final float g;
        final float b;
        final float a;
        if (!cfg.enabled()) {
            r = 0.85f; g = 0.25f; b = 0.25f; a = selected ? 0.95f : 0.55f;
        } else if (selected) {
            r = 1.00f; g = 0.88f; b = 0.30f; a = 0.98f;
        } else {
            final int rgb = cfg.color();
            r = Math.max(0.35f, ((rgb >> 16) & 0xFF) / 255.0f);
            g = Math.max(0.35f, ((rgb >> 8) & 0xFF) / 255.0f);
            b = Math.max(0.35f, (rgb & 0xFF) / 255.0f);
            a = 0.80f;
        }

        final float fax = (float) ax;
        final float fay = (float) ay;
        final float faz = (float) az;
        final float fcx = (float) cx;
        final float fcy = (float) cy;
        final float fcz = (float) cz;

        // 1. Anchor block mini-cube (4..12 clickable cube outline)
        drawAxisBox(vc, mat, nMat, fax, fay, faz, 0.25f,
                selected ? 1.0f : 0.45f, selected ? 0.92f : 0.95f, selected ? 0.35f : 1.0f, 0.95f);

        // Connector from anchor to offset volume center
        final float offLenSq = cfg.offsetX() * cfg.offsetX() + cfg.offsetY() * cfg.offsetY() + cfg.offsetZ() * cfg.offsetZ();
        if (offLenSq > 0.04f) {
            line(vc, mat, nMat, fax, fay, faz, fcx, fcy, fcz, 0.85f, 0.85f, 0.95f, 0.50f);
        }

        // 2. Oriented volume wireframe
        final float hx = cfg.sizeX() * 0.5f;
        final float hy = cfg.sizeY() * 0.5f;
        final float hz = cfg.sizeZ() * 0.5f;
        final float yawRad = cfg.yawDeg() * Mth.DEG_TO_RAD;
        final float pitchRad = cfg.pitchDeg() * Mth.DEG_TO_RAD;

        switch (cfg.shape()) {
            case FogEmitterConfig.SHAPE_ELLIPSOID -> drawEllipsoidWire(vc, mat, nMat, fcx, fcy, fcz, hx, hy, hz, yawRad, pitchRad, r, g, b, a);
            case FogEmitterConfig.SHAPE_CYLINDER -> drawCylinderWire(vc, mat, nMat, fcx, fcy, fcz, hx, hy, hz, yawRad, pitchRad, 1.0f, 1.0f, 8, r, g, b, a);
            case FogEmitterConfig.SHAPE_LIGHT_SHAFT -> {
                drawCylinderWire(vc, mat, nMat, fcx, fcy, fcz, hx, hy, hz, yawRad, pitchRad, 0.72f, 1.0f, 6, r, g, b, a);
                drawBeamArrow(vc, mat, nMat, fcx, fcy, fcz, Math.min(hx, hz), hy, yawRad, pitchRad, 1.0f, 0.94f, 0.55f, 0.95f);
            }
            default -> drawOrientedBoxWire(vc, mat, nMat, fcx, fcy, fcz, hx, hy, hz, yawRad, pitchRad, r, g, b, a);
        }

        // 3. Orientation arrow for non-shaft shapes when rotated or actively edited
        if (cfg.shape() != FogEmitterConfig.SHAPE_LIGHT_SHAFT
                && (selected || Math.abs(cfg.yawDeg()) > 0.5f || Math.abs(cfg.pitchDeg()) > 0.5f)) {
            final float arrowLen = Mth.clamp(Math.min(hx, hz) * 0.75f, 0.65f, 3.0f);
            ClientFogEmitterManager.localToWorld(0.0f, 0.0f, arrowLen, yawRad, pitchRad, P0);
            final float tx = fcx + P0[0];
            final float ty = fcy + P0[1];
            final float tz = fcz + P0[2];
            line(vc, mat, nMat, fcx, fcy, fcz, tx, ty, tz, 0.35f, 0.95f, 1.0f, 0.90f);
            ClientFogEmitterManager.localToWorld(arrowLen * 0.22f, 0.0f, arrowLen * 0.72f, yawRad, pitchRad, P1);
            line(vc, mat, nMat, tx, ty, tz, fcx + P1[0], fcy + P1[1], fcz + P1[2], 0.35f, 0.95f, 1.0f, 0.90f);
            ClientFogEmitterManager.localToWorld(-arrowLen * 0.22f, 0.0f, arrowLen * 0.72f, yawRad, pitchRad, P1);
            line(vc, mat, nMat, tx, ty, tz, fcx + P1[0], fcy + P1[1], fcz + P1[2], 0.35f, 0.95f, 1.0f, 0.90f);
        }
    }

    private static void drawOrientedBoxWire(
            final VertexConsumer vc, final Matrix4f mat, final Matrix3f nMat,
            final float cx, final float cy, final float cz,
            final float hx, final float hy, final float hz,
            final float yawRad, final float pitchRad,
            final float r, final float g, final float b, final float a
    ) {
        int idx = 0;
        for (int sy = -1; sy <= 1; sy += 2) {
            for (int sz = -1; sz <= 1; sz += 2) {
                for (int sx = -1; sx <= 1; sx += 2) {
                    ClientFogEmitterManager.localToWorld(sx * hx, sy * hy, sz * hz, yawRad, pitchRad, P0);
                    CORNERS_X[idx] = cx + P0[0];
                    CORNERS_Y[idx] = cy + P0[1];
                    CORNERS_Z[idx] = cz + P0[2];
                    idx++;
                }
            }
        }
        // Bottom face (0-1-3-2)
        edge(vc, mat, nMat, 0, 1, r, g, b, a);
        edge(vc, mat, nMat, 1, 3, r, g, b, a);
        edge(vc, mat, nMat, 3, 2, r, g, b, a);
        edge(vc, mat, nMat, 2, 0, r, g, b, a);
        // Top face (4-5-7-6)
        edge(vc, mat, nMat, 4, 5, r, g, b, a);
        edge(vc, mat, nMat, 5, 7, r, g, b, a);
        edge(vc, mat, nMat, 7, 6, r, g, b, a);
        edge(vc, mat, nMat, 6, 4, r, g, b, a);
        // Vertical edges
        edge(vc, mat, nMat, 0, 4, r, g, b, a);
        edge(vc, mat, nMat, 1, 5, r, g, b, a);
        edge(vc, mat, nMat, 2, 6, r, g, b, a);
        edge(vc, mat, nMat, 3, 7, r, g, b, a);
    }

    private static void edge(
            final VertexConsumer vc, final Matrix4f mat, final Matrix3f nMat,
            final int i0, final int i1,
            final float r, final float g, final float b, final float a
    ) {
        line(vc, mat, nMat,
                CORNERS_X[i0], CORNERS_Y[i0], CORNERS_Z[i0],
                CORNERS_X[i1], CORNERS_Y[i1], CORNERS_Z[i1],
                r, g, b, a);
    }

    private static void drawEllipsoidWire(
            final VertexConsumer vc, final Matrix4f mat, final Matrix3f nMat,
            final float cx, final float cy, final float cz,
            final float hx, final float hy, final float hz,
            final float yawRad, final float pitchRad,
            final float r, final float g, final float b, final float a
    ) {
        for (int i = 0; i < RING_SEGMENTS; i++) {
            final float a0 = (Mth.TWO_PI * i) / RING_SEGMENTS;
            final float a1 = (Mth.TWO_PI * (i + 1)) / RING_SEGMENTS;
            final float c0 = Mth.cos(a0), s0 = Mth.sin(a0);
            final float c1 = Mth.cos(a1), s1 = Mth.sin(a1);

            // XZ equator
            drawLocalSegment(vc, mat, nMat, cx, cy, cz, c0 * hx, 0.0f, s0 * hz, c1 * hx, 0.0f, s1 * hz, yawRad, pitchRad, r, g, b, a);
            // XY meridian
            drawLocalSegment(vc, mat, nMat, cx, cy, cz, c0 * hx, s0 * hy, 0.0f, c1 * hx, s1 * hy, 0.0f, yawRad, pitchRad, r, g, b, a);
            // YZ meridian
            drawLocalSegment(vc, mat, nMat, cx, cy, cz, 0.0f, s0 * hy, c0 * hz, 0.0f, s1 * hy, c1 * hz, yawRad, pitchRad, r, g, b, a);
        }
    }

    private static void drawCylinderWire(
            final VertexConsumer vc, final Matrix4f mat, final Matrix3f nMat,
            final float cx, final float cy, final float cz,
            final float hx, final float hy, final float hz,
            final float yawRad, final float pitchRad,
            final float topScale, final float botScale, final int ribs,
            final float r, final float g, final float b, final float a
    ) {
        for (int i = 0; i < RING_SEGMENTS; i++) {
            final float a0 = (Mth.TWO_PI * i) / RING_SEGMENTS;
            final float a1 = (Mth.TWO_PI * (i + 1)) / RING_SEGMENTS;
            final float c0 = Mth.cos(a0), s0 = Mth.sin(a0);
            final float c1 = Mth.cos(a1), s1 = Mth.sin(a1);
            // Top ring (+hy)
            drawLocalSegment(vc, mat, nMat, cx, cy, cz,
                    c0 * hx * topScale, hy, s0 * hz * topScale,
                    c1 * hx * topScale, hy, s1 * hz * topScale,
                    yawRad, pitchRad, r, g, b, a);
            // Bottom ring (-hy)
            drawLocalSegment(vc, mat, nMat, cx, cy, cz,
                    c0 * hx * botScale, -hy, s0 * hz * botScale,
                    c1 * hx * botScale, -hy, s1 * hz * botScale,
                    yawRad, pitchRad, r, g, b, a);
        }
        for (int i = 0; i < ribs; i++) {
            final float ang = (Mth.TWO_PI * i) / ribs;
            final float c = Mth.cos(ang);
            final float s = Mth.sin(ang);
            drawLocalSegment(vc, mat, nMat, cx, cy, cz,
                    c * hx * topScale, hy, s * hz * topScale,
                    c * hx * botScale, -hy, s * hz * botScale,
                    yawRad, pitchRad, r, g, b, a * 0.85f);
        }
    }

    private static void drawBeamArrow(
            final VertexConsumer vc, final Matrix4f mat, final Matrix3f nMat,
            final float cx, final float cy, final float cz,
            final float minHoriz, final float hy,
            final float yawRad, final float pitchRad,
            final float r, final float g, final float b, final float a
    ) {
        final float topY = hy * 0.85f;
        final float botY = -hy * 0.85f;
        drawLocalSegment(vc, mat, nMat, cx, cy, cz, 0.0f, topY, 0.0f, 0.0f, botY, 0.0f, yawRad, pitchRad, r, g, b, a);
        final float head = Mth.clamp(Math.min(minHoriz * 0.45f, hy * 0.25f), 0.25f, 1.1f);
        drawLocalSegment(vc, mat, nMat, cx, cy, cz, 0.0f, botY, 0.0f, head, botY + head, 0.0f, yawRad, pitchRad, r, g, b, a);
        drawLocalSegment(vc, mat, nMat, cx, cy, cz, 0.0f, botY, 0.0f, -head, botY + head, 0.0f, yawRad, pitchRad, r, g, b, a);
        drawLocalSegment(vc, mat, nMat, cx, cy, cz, 0.0f, botY, 0.0f, 0.0f, botY + head, head, yawRad, pitchRad, r, g, b, a);
        drawLocalSegment(vc, mat, nMat, cx, cy, cz, 0.0f, botY, 0.0f, 0.0f, botY + head, -head, yawRad, pitchRad, r, g, b, a);
    }

    private static void drawLocalSegment(
            final VertexConsumer vc, final Matrix4f mat, final Matrix3f nMat,
            final float cx, final float cy, final float cz,
            final float x0, final float y0, final float z0,
            final float x1, final float y1, final float z1,
            final float yawRad, final float pitchRad,
            final float r, final float g, final float b, final float a
    ) {
        ClientFogEmitterManager.localToWorld(x0, y0, z0, yawRad, pitchRad, P0);
        ClientFogEmitterManager.localToWorld(x1, y1, z1, yawRad, pitchRad, P1);
        line(vc, mat, nMat,
                cx + P0[0], cy + P0[1], cz + P0[2],
                cx + P1[0], cy + P1[1], cz + P1[2],
                r, g, b, a);
    }

    private static void drawAxisBox(
            final VertexConsumer vc, final Matrix4f mat, final Matrix3f nMat,
            final float cx, final float cy, final float cz, final float h,
            final float r, final float g, final float b, final float a
    ) {
        final float x0 = cx - h, x1 = cx + h;
        final float y0 = cy - h, y1 = cy + h;
        final float z0 = cz - h, z1 = cz + h;
        line(vc, mat, nMat, x0, y0, z0, x1, y0, z0, r, g, b, a);
        line(vc, mat, nMat, x1, y0, z0, x1, y0, z1, r, g, b, a);
        line(vc, mat, nMat, x1, y0, z1, x0, y0, z1, r, g, b, a);
        line(vc, mat, nMat, x0, y0, z1, x0, y0, z0, r, g, b, a);
        line(vc, mat, nMat, x0, y1, z0, x1, y1, z0, r, g, b, a);
        line(vc, mat, nMat, x1, y1, z0, x1, y1, z1, r, g, b, a);
        line(vc, mat, nMat, x1, y1, z1, x0, y1, z1, r, g, b, a);
        line(vc, mat, nMat, x0, y1, z1, x0, y1, z0, r, g, b, a);
        line(vc, mat, nMat, x0, y0, z0, x0, y1, z0, r, g, b, a);
        line(vc, mat, nMat, x1, y0, z0, x1, y1, z0, r, g, b, a);
        line(vc, mat, nMat, x1, y0, z1, x1, y1, z1, r, g, b, a);
        line(vc, mat, nMat, x0, y0, z1, x0, y1, z1, r, g, b, a);
    }

    private static void line(
            final VertexConsumer vc, final Matrix4f mat, final Matrix3f nMat,
            final float x0, final float y0, final float z0,
            final float x1, final float y1, final float z1,
            final float r, final float g, final float b, final float a
    ) {
        float nx = x1 - x0;
        float ny = y1 - y0;
        float nz = z1 - z0;
        final float len = Mth.sqrt(nx * nx + ny * ny + nz * nz);
        if (len > 1.0e-5f) {
            nx /= len;
            ny /= len;
            nz /= len;
        } else {
            nx = 0.0f;
            ny = 1.0f;
            nz = 0.0f;
        }
        vc.vertex(mat, x0, y0, z0).color(r, g, b, a).normal(nMat, nx, ny, nz).endVertex();
        vc.vertex(mat, x1, y1, z1).color(r, g, b, a).normal(nMat, nx, ny, nz).endVertex();
    }

    // ------------------------------------------------------------------
    // 2. Single-Batch Smooth Fade-In / Fade-Out 3D Floating Dust Sprites
    // ------------------------------------------------------------------

    private static void renderDustSprites(final RenderLevelStageEvent event) {
        final int count = ClientFogEmitterManager.activeDustCount;
        if (count <= 0) {
            return;
        }
        final Minecraft mc = Minecraft.getInstance();
        if (mc == null || mc.level == null || PostFxEditorBypass.shouldBypassPostFx(mc)) {
            return;
        }
        final int texId = ensureDustSpriteTexture();
        if (texId == 0) {
            return;
        }

        final float partialTick = event.getPartialTick();
        final Vec3 camPos = event.getCamera().getPosition();
        final double camX = camPos.x;
        final double camY = camPos.y;
        final double camZ = camPos.z;

        final Matrix4f mat = event.getPoseStack().last().pose();
        // World-to-view rows 0 and 1 (JOML m<col><row>) = orthonormal camera Right & Up axes in world space
        final float rightX = mat.m00();
        final float rightY = mat.m10();
        final float rightZ = mat.m20();
        final float upX = mat.m01();
        final float upY = mat.m11();
        final float upZ = mat.m21();

        final float animTime = ((mc.level.getGameTime() & 0xFFFFL) + partialTick) * 0.05f;
        final int lightCount = ClientVolumetricLightCollector.count();
        final float[] lightPosRad = ClientVolumetricLightCollector.posRad();
        final float[] lightColInt = ClientVolumetricLightCollector.colInt();

        BufferBuilder buf = null;
        boolean started = false;

        try {
            for (int i = 0; i < count; i++) {
                final float age = ClientFogEmitterManager.DUST_AGE[i] + partialTick;
                final float maxAge = ClientFogEmitterManager.DUST_MAX_AGE[i];
                if (age <= 0.0f || age >= maxAge) {
                    continue;
                }

                final float fadeIn = smooth01(age / Math.max(1.0f, ClientFogEmitterManager.DUST_FADE_IN[i]));
                final float fadeOut = smooth01((maxAge - age) / Math.max(1.0f, ClientFogEmitterManager.DUST_FADE_OUT[i]));
                final float lifeAlpha = fadeIn * fadeOut;
                if (lifeAlpha <= 0.004f) {
                    continue;
                }

                final float wx = Mth.lerp(partialTick, ClientFogEmitterManager.DUST_PX[i], ClientFogEmitterManager.DUST_X[i]);
                final float wy = Mth.lerp(partialTick, ClientFogEmitterManager.DUST_PY[i], ClientFogEmitterManager.DUST_Y[i]);
                final float wz = Mth.lerp(partialTick, ClientFogEmitterManager.DUST_PZ[i], ClientFogEmitterManager.DUST_Z[i]);

                final float rx = (float) (wx - camX);
                final float ry = (float) (wy - camY);
                final float rz = (float) (wz - camZ);
                final float distSq = rx * rx + ry * ry + rz * rz;
                if (distSq > 44.0f * 44.0f || distSq < 0.12f) {
                    continue;
                }
                final float dist = Mth.sqrt(distSq);
                final float nearFade = smooth01((dist - 0.35f) / 1.15f);
                final float farFade = 1.0f - smooth01((dist - 24.0f) / 18.0f);
                final float twinkle = 0.78f + 0.22f * Mth.sin(animTime * 2.6f + ClientFogEmitterManager.DUST_PHASE[i]);
                final float alpha = Mth.clamp(ClientFogEmitterManager.DUST_ALPHA[i] * lifeAlpha * nearFade * farFade * twinkle, 0.0f, 0.92f);
                if (alpha <= 0.005f) {
                    continue;
                }

                if (!started) {
                    RenderSystem.enableBlend();
                    RenderSystem.defaultBlendFunc();
                    RenderSystem.enableDepthTest();
                    RenderSystem.depthMask(false);
                    RenderSystem.disableCull();
                    RenderSystem.setShader(GameRenderer::getPositionTexColorShader);
                    RenderSystem.setShaderTexture(0, texId);
                    RenderSystem.setShaderColor(1.0f, 1.0f, 1.0f, 1.0f);
                    buf = Tesselator.getInstance().getBuilder();
                    buf.begin(VertexFormat.Mode.QUADS, DefaultVertexFormat.POSITION_TEX_COLOR);
                    started = true;
                }

                float cr = ClientFogEmitterManager.DUST_R[i];
                float cg = ClientFogEmitterManager.DUST_G[i];
                float cb = ClientFogEmitterManager.DUST_B[i];

                // Subtle real-time light illumination from nearby Vanilla + FrontMine Custom Lights
                if (lightCount > 0) {
                    float addR = 0.0f;
                    float addG = 0.0f;
                    float addB = 0.0f;
                    for (int li = 0; li < lightCount; li++) {
                        final int o = li * 4;
                        final float ldx = lightPosRad[o] - rx;
                        final float ldy = lightPosRad[o + 1] - ry;
                        final float ldz = lightPosRad[o + 2] - rz;
                        final float lRad = lightPosRad[o + 3];
                        final float ldSq = ldx * ldx + ldy * ldy + ldz * ldz;
                        if (ldSq < lRad * lRad) {
                            final float norm = 1.0f - (ldSq / Math.max(0.25f, lRad * lRad));
                            final float atten = norm * norm * lightColInt[o + 3] * 0.65f;
                            addR += lightColInt[o] * atten;
                            addG += lightColInt[o + 1] * atten;
                            addB += lightColInt[o + 2] * atten;
                        }
                    }
                    cr = Mth.clamp(cr + addR, 0.0f, 1.0f);
                    cg = Mth.clamp(cg + addG, 0.0f, 1.0f);
                    cb = Mth.clamp(cb + addB, 0.0f, 1.0f);
                }

                final float sz = ClientFogEmitterManager.DUST_SIZE[i];
                final float rdx = rightX * sz;
                final float rdy = rightY * sz;
                final float rdz = rightZ * sz;
                final float udx = upX * sz;
                final float udy = upY * sz;
                final float udz = upZ * sz;

                buf.vertex(mat, rx - rdx - udx, ry - rdy - udy, rz - rdz - udz).uv(0.0f, 1.0f).color(cr, cg, cb, alpha).endVertex();
                buf.vertex(mat, rx - rdx + udx, ry - rdy + udy, rz - rdz + udz).uv(0.0f, 0.0f).color(cr, cg, cb, alpha).endVertex();
                buf.vertex(mat, rx + rdx + udx, ry + rdy + udy, rz + rdz + udz).uv(1.0f, 0.0f).color(cr, cg, cb, alpha).endVertex();
                buf.vertex(mat, rx + rdx - udx, ry + rdy - udy, rz + rdz - udz).uv(1.0f, 1.0f).color(cr, cg, cb, alpha).endVertex();
            }
        } finally {
            if (started) {
                BufferUploader.drawWithShader(buf.end());
                RenderSystem.depthMask(true);
                RenderSystem.enableCull();
                RenderSystem.disableBlend();
                RenderSystem.setShaderColor(1.0f, 1.0f, 1.0f, 1.0f);
            }
        }
    }

    private static float smooth01(final float t) {
        final float c = Mth.clamp(t, 0.0f, 1.0f);
        return c * c * (3.0f - 2.0f * c);
    }

    /** Lazily generates a crisp 16x16 soft radial glow sprite texture (freed on logout/shutdown). */
    private static int ensureDustSpriteTexture() {
        if (dustSpriteTex != 0) {
            return dustSpriteTex;
        }
        final ByteBuffer rgba = MemoryUtil.memAlloc(DUST_TEX_SIZE * DUST_TEX_SIZE * 4);
        try {
            final float half = (DUST_TEX_SIZE - 1) * 0.5f;
            for (int y = 0; y < DUST_TEX_SIZE; y++) {
                final float dy = (y - half) / half;
                for (int x = 0; x < DUST_TEX_SIZE; x++) {
                    final float dx = (x - half) / half;
                    final float r2 = dx * dx + dy * dy;
                    final float edge = r2 >= 1.0f ? 0.0f : (float) Math.exp(-r2 * 4.2d) * (1.0f - r2);
                    final int a = Mth.clamp(Math.round(edge * 255.0f), 0, 255);
                    rgba.put((byte) 255);
                    rgba.put((byte) 255);
                    rgba.put((byte) 255);
                    rgba.put((byte) a);
                }
            }
            rgba.flip();

            final int prevActive = GL11.glGetInteger(GL13.GL_ACTIVE_TEXTURE);
            LightGl.activeTexture(0);
            final int prevTex0 = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
            final int tex = LightGl.genTexture();
            try {
                LightGl.bindTexture(0, tex);
                LightGl.texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_LINEAR);
                LightGl.texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_LINEAR);
                LightGl.texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL12.GL_CLAMP_TO_EDGE);
                LightGl.texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE);
                GL11.glPixelStorei(GL11.GL_UNPACK_ROW_LENGTH, 0);
                GL11.glPixelStorei(GL11.GL_UNPACK_SKIP_PIXELS, 0);
                GL11.glPixelStorei(GL11.GL_UNPACK_SKIP_ROWS, 0);
                GL11.glPixelStorei(GL11.GL_UNPACK_ALIGNMENT, 1);
                GL11.glTexImage2D(GL11.GL_TEXTURE_2D, 0, GL11.GL_RGBA8, DUST_TEX_SIZE, DUST_TEX_SIZE, 0,
                        GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, rgba);
                GL11.glPixelStorei(GL11.GL_UNPACK_ALIGNMENT, 4);
            } finally {
                LightGl.bindTexture(0, prevTex0);
                if (prevActive >= GL13.GL_TEXTURE0) {
                    LightGl.activeTexture(prevActive - GL13.GL_TEXTURE0);
                } else {
                    LightGl.activeTexture(0);
                }
            }
            dustSpriteTex = tex;
            return tex;
        } finally {
            MemoryUtil.memFree(rgba);
        }
    }

    private static void freeTexture() {
        if (dustSpriteTex != 0) {
            LightGl.deleteTexture(dustSpriteTex);
            dustSpriteTex = 0;
        }
    }

    @SubscribeEvent
    public static void onClientLogout(final ClientPlayerNetworkEvent.LoggingOut event) {
        freeTexture();
    }

    @SubscribeEvent
    public static void onGameShutdown(final GameShuttingDownEvent event) {
        freeTexture();
    }
}
