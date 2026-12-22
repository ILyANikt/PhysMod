package com.physmod.client.gizmo;

import com.mojang.blaze3d.vertex.PoseStack;
import com.physmod.PhysMod;
import com.physmod.lights.client.LightShaderCompat;
import net.minecraft.world.phys.Vec3;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.client.event.ClientPlayerNetworkEvent;
import net.minecraftforge.client.event.RenderLevelStageEvent;
import net.minecraftforge.eventbus.api.EventPriority;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;
import org.jetbrains.annotations.Nullable;
import org.joml.Matrix4f;
import org.joml.Vector3f;

/**
 * Reusable client-only camera/view-projection capture hook for 3D screen-space gizmos and
 * world-space picking (shared by Loot Spots and Custom Lights).
 *
 * <p>Follows {@code GIZMO_SYSTEM_REFERENCE.md} §3–§4:
 * <ul>
 *   <li>Captures interpolated {@code viewRotation}, {@code projection}, {@code cameraPos}, and
 *       {@code partialTick} at {@link RenderLevelStageEvent.Stage#AFTER_TRANSLUCENT_BLOCKS}
 *       (LOWEST priority), strictly skipping Oculus/Iris shadow passes.</li>
 *   <li>Uses exclusively concrete JOML operations ({@link GizmoMatrices}) — zero
 *       {@code invokeinterface org/joml/*} calls for Sinytra Connector safety.</li>
 *   <li>Computes camera-relative deltas in {@code double} precision before casting to {@code float}
 *       so gizmos never jitter even at huge world coordinates.</li>
 * </ul>
 */
@Mod.EventBusSubscriber(modid = PhysMod.MOD_ID, bus = Mod.EventBusSubscriber.Bus.FORGE, value = Dist.CLIENT)
public final class ClientGizmoHook {

    private static final float MIN_CLIP_W = 0.05f;

    private static final Matrix4f LAST_VIEW = new Matrix4f();
    private static final Matrix4f LAST_PROJ = new Matrix4f();
    private static final Matrix4f LAST_VIEW_PROJ = new Matrix4f();
    private static final Matrix4f LAST_INV_VIEW_PROJ = new Matrix4f();
    private static final float[] SCRATCH_16 = new float[16];
    private static final float[] SCRATCH_4 = new float[4];

    private static Vec3 lastCameraPos = Vec3.ZERO;
    private static Vec3 lastCameraForward = new Vec3(0.0, 0.0, 1.0);
    private static float lastPartialTick = 1.0f;
    private static boolean hasCapture = false;

    private ClientGizmoHook() {
    }

    @SubscribeEvent(priority = EventPriority.LOWEST)
    public static void onRenderLevelStage(final RenderLevelStageEvent event) {
        if (event.getStage() != RenderLevelStageEvent.Stage.AFTER_TRANSLUCENT_BLOCKS) {
            return;
        }
        if (LightShaderCompat.isRenderingShadowPass()) {
            return;
        }
        captureInternal(
                event.getPoseStack().last().pose(),
                event.getProjectionMatrix(),
                event.getCamera().getPosition(),
                event.getPartialTick()
        );
    }

    /** Fallback capture called by {@code GameRendererMixin} immediately after {@code LevelRenderer.renderLevel}. */
    public static void capture(final PoseStack viewPoseStack, final Matrix4f projection, final Vec3 cameraPos) {
        if (viewPoseStack == null || projection == null || cameraPos == null) {
            return;
        }
        if (LightShaderCompat.isRenderingShadowPass()) {
            return;
        }
        captureInternal(viewPoseStack.last().pose(), projection, cameraPos, lastPartialTick);
    }

    private static void captureInternal(
            final Matrix4f viewRotation,
            final Matrix4f projection,
            final Vec3 cameraPos,
            final float partialTick
    ) {
        GizmoMatrices.copy(viewRotation, LAST_VIEW, SCRATCH_16);
        GizmoMatrices.copy(projection, LAST_PROJ, SCRATCH_16);
        GizmoMatrices.mul(LAST_PROJ, LAST_VIEW, LAST_VIEW_PROJ);
        GizmoMatrices.copy(LAST_VIEW_PROJ, LAST_INV_VIEW_PROJ, SCRATCH_16);
        if (Math.abs(LAST_INV_VIEW_PROJ.determinant()) > 1.0e-12f) {
            LAST_INV_VIEW_PROJ.invert();
        } else {
            // S9: singular view-projection — refuse capture instead of leaving a non-inverted matrix.
            hasCapture = false;
            return;
        }
        lastCameraPos = cameraPos;
        // Forward direction in world space = -row2 of pure rotation matrix V
        final double fx = -LAST_VIEW.m02();
        final double fy = -LAST_VIEW.m12();
        final double fz = -LAST_VIEW.m22();
        final double fLen = Math.sqrt(fx * fx + fy * fy + fz * fz);
        if (Double.isFinite(fLen) && fLen > 1.0e-5) {
            lastCameraForward = new Vec3(fx / fLen, fy / fLen, fz / fLen);
        }
        lastPartialTick = partialTick;
        hasCapture = true;
    }

    @SubscribeEvent
    public static void onClientLogout(final ClientPlayerNetworkEvent.LoggingOut event) {
        hasCapture = false;
        lastCameraPos = Vec3.ZERO;
        lastCameraForward = new Vec3(0.0, 0.0, 1.0);
        lastPartialTick = 1.0f;
        LAST_VIEW.identity();
        LAST_PROJ.identity();
        LAST_VIEW_PROJ.identity();
        LAST_INV_VIEW_PROJ.identity();
    }

    public static boolean hasCapture() {
        return hasCapture;
    }

    public static Vec3 getCameraPos() {
        return lastCameraPos;
    }

    public static Vec3 getCameraForward() {
        return lastCameraForward;
    }

    public static float getLastPartialTick() {
        return lastPartialTick;
    }

    /**
     * Projects a world-space point into GUI screen coordinates {@code (sx, sy, ndcZ)} using
     * double-precision camera subtraction and concrete JOML math.
     */
    @Nullable
    public static Vector3f project(final Vec3 worldPos, final int screenW, final int screenH) {
        if (!hasCapture || worldPos == null || screenW <= 0 || screenH <= 0) {
            return null;
        }
        final float dx = (float) (worldPos.x - lastCameraPos.x);
        final float dy = (float) (worldPos.y - lastCameraPos.y);
        final float dz = (float) (worldPos.z - lastCameraPos.z);

        GizmoMatrices.transform4(LAST_VIEW_PROJ, dx, dy, dz, 1.0f, SCRATCH_4);
        final float w = SCRATCH_4[3];
        if (!Float.isFinite(w) || w <= MIN_CLIP_W) {
            return null;
        }
        final float invW = 1.0f / w;
        final float ndcX = SCRATCH_4[0] * invW;
        final float ndcY = SCRATCH_4[1] * invW;
        final float ndcZ = SCRATCH_4[2] * invW;

        final float sx = (ndcX * 0.5f + 0.5f) * screenW;
        final float sy = (0.5f - ndcY * 0.5f) * screenH;
        if (!Float.isFinite(sx) || !Float.isFinite(sy) || !Float.isFinite(ndcZ)) {
            return null;
        }
        return new Vector3f(sx, sy, ndcZ);
    }

    /**
     * Unprojects a GUI cursor coordinate into a normalized world-space ray direction starting at
     * {@link #getCameraPos()}.
     */
    @Nullable
    public static Vec3 unprojectCursorRay(
            final double mouseX, final double mouseY,
            final int screenW, final int screenH
    ) {
        if (!hasCapture || screenW <= 0 || screenH <= 0) {
            return null;
        }
        return GizmoMatrices.unprojectRay(mouseX, mouseY, screenW, screenH, LAST_INV_VIEW_PROJ, SCRATCH_4);
    }
}
