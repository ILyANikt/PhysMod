package com.physmod.lights.client;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.physmod.PhysMod;
import com.physmod.lights.client.gui.LightEditorScreen;
import com.physmod.lights.model.LightColors;
import com.physmod.lights.model.LightData;
import com.physmod.registry.ModItems;
import com.physmod.util.EditorPermissions;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.world.phys.Vec3;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.client.event.RenderLevelStageEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;
import org.joml.Matrix3f;
import org.joml.Matrix4f;

/**
 * In-world 3D marker &amp; origin-frame overlay for Custom Lights, rendered strictly at
 * {@link RenderLevelStageEvent.Stage#AFTER_TRANSLUCENT_BLOCKS} (skipping Oculus/Iris shadow passes
 * per {@code GIZMO_SYSTEM_REFERENCE.md} §3.1).
 *
 * <p>Visible ONLY to Creative-mode players while {@link LightEditorScreen} is open OR while holding
 * {@link ModItems#LIGHT_EDITOR}. Draws:
 * <ul>
 *   <li>3D wireframe origin box (frame) around each light's exact world position (double golden frame
 *       on the selected light, colored by the light's tint for others, dimmed gray/red when disabled).</li>
 *   <li>Center crosshair core inside the origin frame.</li>
 *   <li>3D direction ray &amp; schematic cone edges for directional shapes ({@code spotlight},
 *       {@code cone}, {@code beam}, {@code flashlight}, etc.) so builders immediately see origin and aim.</li>
 * </ul>
 */
@Mod.EventBusSubscriber(modid = PhysMod.MOD_ID, bus = Mod.EventBusSubscriber.Bus.FORGE, value = Dist.CLIENT)
public final class LightWorldOverlayRenderer {

    private static final double MAX_MARKER_DIST_SQ = 128.0 * 128.0;

    private LightWorldOverlayRenderer() {
    }

    public static boolean shouldShowMarkers(final Minecraft mc) {
        final LocalPlayer player = mc.player;
        if (!EditorPermissions.canUseEditor(player) || mc.level == null) {
            return false;
        }
        if (mc.screen instanceof LightEditorScreen) {
            return true;
        }
        return player.getMainHandItem().is(ModItems.LIGHT_EDITOR.get())
                || player.getOffhandItem().is(ModItems.LIGHT_EDITOR.get());
    }

    @SubscribeEvent
    public static void onRenderLevelStage(final RenderLevelStageEvent event) {
        if (event.getStage() != RenderLevelStageEvent.Stage.AFTER_TRANSLUCENT_BLOCKS) {
            return;
        }
        if (LightShaderCompat.isRenderingShadowPass()) {
            return;
        }
        final Minecraft mc = Minecraft.getInstance();
        if (!shouldShowMarkers(mc)) {
            return;
        }
        final ClientLevel level = mc.level;
        if (level == null) {
            return;
        }
        final var lights = ClientLightManager.allLights();
        if (lights.isEmpty()) {
            return;
        }

        final String selectedId = (mc.screen instanceof LightEditorScreen editor) ? editor.getSelectedId() : "";
        final float partialTick = event.getPartialTick();
        final Vec3 camPos = event.getCamera().getPosition();
        final PoseStack poseStack = event.getPoseStack();
        final MultiBufferSource.BufferSource buffers = mc.renderBuffers().bufferSource();
        final VertexConsumer vc = buffers.getBuffer(RenderType.lines());

        poseStack.pushPose();
        final PoseStack.Pose pose = poseStack.last();
        final Matrix4f mat = pose.pose();
        final Matrix3f nMat = pose.normal();

        final double timeSec = LightRenderer.elapsedSeconds();
        for (final LightData light : lights) {
            final Vec3 pos = ClientLightManager.resolveWorldPos(level, light, partialTick);
            if (pos.distanceToSqr(camPos) > MAX_MARKER_DIST_SQ) {
                continue;
            }
            final float cx = (float) (pos.x - camPos.x);
            final float cy = (float) (pos.y - camPos.y);
            final float cz = (float) (pos.z - camPos.z);

            final boolean selected = !selectedId.isEmpty() && selectedId.equalsIgnoreCase(light.id());
            final float r, g, b, a;
            if (!light.enabled()) {
                r = 0.7f; g = 0.25f; b = 0.25f; a = selected ? 0.95f : 0.55f;
            } else if (selected) {
                r = 1.0f; g = 0.90f; b = 0.35f; a = 1.0f;
            } else {
                final float[] rgb = LightColors.parseRgb(light.color(), timeSec);
                r = Math.max(0.25f, rgb[0]);
                g = Math.max(0.25f, rgb[1]);
                b = Math.max(0.25f, rgb[2]);
                a = 0.85f;
            }

            // Origin wireframe cube (frame)
            final float half = selected ? 0.24f : 0.18f;
            drawWireBox(vc, mat, nMat, cx, cy, cz, half, r, g, b, a);
            if (selected) {
                drawWireBox(vc, mat, nMat, cx, cy, cz, half + 0.05f, 1.0f, 1.0f, 1.0f, 0.75f);
            }

            // Inner 3D cross core
            final float c = half * 0.55f;
            line(vc, mat, nMat, cx - c, cy, cz, cx + c, cy, cz, 1.0f, 1.0f, 1.0f, a);
            line(vc, mat, nMat, cx, cy - c, cz, cx, cy + c, cz, 1.0f, 1.0f, 1.0f, a);
            line(vc, mat, nMat, cx, cy, cz - c, cx, cy, cz + c, 1.0f, 1.0f, 1.0f, a);

            // Direction indicator arrow + schematic cone rays for directional shapes
            if (light.shape().usesDirection()) {
                final Vec3 dir = ClientLightManager.resolveWorldDirection(level, light, partialTick);
                final float len = selected ? Math.min(3.5f, Math.max(1.2f, light.radius() * 0.85f)) : 0.95f;
                final float tx = cx + (float) (dir.x * len);
                final float ty = cy + (float) (dir.y * len);
                final float tz = cz + (float) (dir.z * len);
                line(vc, mat, nMat, cx, cy, cz, tx, ty, tz, 1.0f, 0.72f, 0.22f, selected ? 0.95f : 0.65f);

                if (selected && light.shape().isVolumetricBeam()) {
                    drawSchematicCone(vc, mat, nMat, cx, cy, cz, dir, light, len);
                }
            }
        }

        poseStack.popPose();
        buffers.endBatch(RenderType.lines());
    }

    private static void drawSchematicCone(
            final VertexConsumer vc, final Matrix4f mat, final Matrix3f nMat,
            final float cx, final float cy, final float cz,
            final Vec3 dir, final LightData light, final float len
    ) {
        final float angleDeg = light.angle() > 0.0f ? light.angle() : light.shape().defaultAngle();
        final double halfRad = Math.toRadians(angleDeg > 0.0f ? Math.min(angleDeg, 160.0f) * 0.5f : 18.0f);
        final double spread = Math.min(2.5d, Math.tan(halfRad) * len);
        final Vec3 ref = Math.abs(dir.y) > 0.92d ? new Vec3(1.0, 0.0, 0.0) : new Vec3(0.0, 1.0, 0.0);
        final Vec3 u = dir.cross(ref).normalize().scale(spread);
        final Vec3 v = dir.cross(u).normalize().scale(spread);

        final float bx = cx + (float) (dir.x * len);
        final float by = cy + (float) (dir.y * len);
        final float bz = cz + (float) (dir.z * len);

        final int spokes = 4;
        for (int i = 0; i < spokes; i++) {
            final double a = (Math.PI * 2.0 * i) / spokes;
            final float px = bx + (float) (u.x * Math.cos(a) + v.x * Math.sin(a));
            final float py = by + (float) (u.y * Math.cos(a) + v.y * Math.sin(a));
            final float pz = bz + (float) (u.z * Math.cos(a) + v.z * Math.sin(a));
            line(vc, mat, nMat, cx, cy, cz, px, py, pz, 1.0f, 0.85f, 0.35f, 0.55f);
        }
        final int ringSegs = 16;
        for (int i = 0; i < ringSegs; i++) {
            final double a0 = (Math.PI * 2.0 * i) / ringSegs;
            final double a1 = (Math.PI * 2.0 * (i + 1)) / ringSegs;
            final float p0x = bx + (float) (u.x * Math.cos(a0) + v.x * Math.sin(a0));
            final float p0y = by + (float) (u.y * Math.cos(a0) + v.y * Math.sin(a0));
            final float p0z = bz + (float) (u.z * Math.cos(a0) + v.z * Math.sin(a0));
            final float p1x = bx + (float) (u.x * Math.cos(a1) + v.x * Math.sin(a1));
            final float p1y = by + (float) (u.y * Math.cos(a1) + v.y * Math.sin(a1));
            final float p1z = bz + (float) (u.z * Math.cos(a1) + v.z * Math.sin(a1));
            line(vc, mat, nMat, p0x, p0y, p0z, p1x, p1y, p1z, 1.0f, 0.85f, 0.35f, 0.55f);
        }
    }

    private static void drawWireBox(
            final VertexConsumer vc, final Matrix4f mat, final Matrix3f nMat,
            final float cx, final float cy, final float cz, final float h,
            final float r, final float g, final float b, final float a
    ) {
        final float x0 = cx - h, x1 = cx + h;
        final float y0 = cy - h, y1 = cy + h;
        final float z0 = cz - h, z1 = cz + h;
        // Bottom face
        line(vc, mat, nMat, x0, y0, z0, x1, y0, z0, r, g, b, a);
        line(vc, mat, nMat, x1, y0, z0, x1, y0, z1, r, g, b, a);
        line(vc, mat, nMat, x1, y0, z1, x0, y0, z1, r, g, b, a);
        line(vc, mat, nMat, x0, y0, z1, x0, y0, z0, r, g, b, a);
        // Top face
        line(vc, mat, nMat, x0, y1, z0, x1, y1, z0, r, g, b, a);
        line(vc, mat, nMat, x1, y1, z0, x1, y1, z1, r, g, b, a);
        line(vc, mat, nMat, x1, y1, z1, x0, y1, z1, r, g, b, a);
        line(vc, mat, nMat, x0, y1, z1, x0, y1, z0, r, g, b, a);
        // Verticals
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
        final float dx = x1 - x0;
        final float dy = y1 - y0;
        final float dz = z1 - z0;
        final float len = (float) Math.sqrt(dx * dx + dy * dy + dz * dz);
        final float nx = len > 1.0e-5f ? dx / len : 0.0f;
        final float ny = len > 1.0e-5f ? dy / len : 1.0f;
        final float nz = len > 1.0e-5f ? dz / len : 0.0f;
        vc.vertex(mat, x0, y0, z0).color(r, g, b, a).normal(nMat, nx, ny, nz).endVertex();
        vc.vertex(mat, x1, y1, z1).color(r, g, b, a).normal(nMat, nx, ny, nz).endVertex();
    }
}
