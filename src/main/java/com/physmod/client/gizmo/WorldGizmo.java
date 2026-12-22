package com.physmod.client.gizmo;

import com.mojang.blaze3d.vertex.VertexConsumer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.util.Mth;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;
import org.joml.Matrix4f;
import org.joml.Vector3f;

import java.util.Locale;

/**
 * Interpolated 3D transform gizmo rendered over the live world (shared between Loot Spots and
 * Custom Lights), engineered per {@code GIZMO_SYSTEM_REFERENCE.md} and the official CustomLights
 * editor specification:
 * <ul>
 *   <li><b>Smooth interpolation:</b> frame-time exponential smoothing of displayed world position
 *       and orientation (1:1 immediate lock while dragging; zero jitter on VS2 ships/entities).</li>
 *   <li><b>Analytical 3D ray picking &amp; dragging:</b> unprojected cursor rays intersect the
 *       exact 3D axis line (X/Y/Z), camera-facing free-move plane (white square), 3D rotation ring
 *       planes (Yaw green, Pitch red, Roll blue), direct 3D aim sphere (orange knob), radius/scale
 *       diamond (yellow), per-axis stretch squares (cyan), and pivot diamond (purple).</li>
 *   <li><b>Modifiers &amp; camera freeze:</b> {@code Ctrl} snaps ({@code 0.5} blocks / {@code 15°} /
 *       {@code 0.1} scale), {@code Shift} engages fine precision ({@code 0.25x}); dragging arms
 *       {@link GizmoMovementFreeze} and commits release-only via {@link Target#onDragCommit()}.</li>
 * </ul>
 */
public class WorldGizmo {

    public enum Mode {
        ALL,
        MOVE,
        ROTATE,
        SCALE
    }

    public enum Handle {
        NONE,
        AXIS_X,
        AXIS_Y,
        AXIS_Z,
        FREE_MOVE,
        ROTATE_YAW,
        ROTATE_PITCH,
        ROTATE_ROLL,
        AIM_KNOB,
        SCALE_CENTER,
        STRETCH_X,
        STRETCH_Y,
        STRETCH_Z,
        PIVOT_HANDLE
    }

    public interface Target {
        Vec3 getWorldPos();

        float getYaw();

        float getPitch();

        float getRoll();

        float getScale();

        void applyMoveDelta(Vec3 worldDelta);

        void applyRotateDelta(float dYaw, float dPitch, float dRoll);

        void applyScaleDelta(float dScale);

        void onDragCommit();

        /** Optional: live direction (+Y local axis) for directional lights (orange Aim knob). */
        @Nullable
        default Vec3 getAimDirection() {
            return null;
        }

        /** Optional: called when dragging the orange Aim knob toward a target world direction. */
        default void applyAimDirection(final Vec3 worldDir) {
        }

        /** Optional: show cyan stretch squares &amp; purple pivot diamond (when Stretch is ON). */
        default boolean showStretchHandles() {
            return false;
        }

        default Vec3 getStretch() {
            return new Vec3(1.0, 1.0, 1.0);
        }

        default Vec3 getPivotOffset() {
            return Vec3.ZERO;
        }

        default void applyStretchDelta(final int axis, final float delta) {
        }

        default void applyPivotDelta(final Vec3 worldDelta) {
        }

        /** Optional label for the yellow radius/scale diamond (e.g. {@code "R 1.50"} vs {@code "1.00x"}). */
        default String getScaleLabel() {
            return String.format(Locale.ROOT, "%.2fx", getScale());
        }

        /** Optional: show roll ring (false for standard lights unless in ROTATE mode). */
        default boolean showRollRing() {
            return true;
        }
    }

    public static final int COLOR_X = 0xFFFF4444;
    public static final int COLOR_X_HOVER = 0xFFFFBBBB;
    public static final int COLOR_Y = 0xFF44FF44;
    public static final int COLOR_Y_HOVER = 0xFFBBFFBB;
    public static final int COLOR_Z = 0xFF4488FF;
    public static final int COLOR_Z_HOVER = 0xFFBBDDFF;
    public static final int COLOR_FREE = 0xFFFFFFFF;
    public static final int COLOR_FREE_HOVER = 0xFFFFEE88;
    public static final int COLOR_AIM = 0xFFFF9922;
    public static final int COLOR_AIM_HOVER = 0xFFFFDD88;
    public static final int COLOR_SCALE = 0xFFFFDD33;
    public static final int COLOR_SCALE_HOVER = 0xFFFFFFBB;
    public static final int COLOR_STRETCH = 0xFF22E5FF;
    public static final int COLOR_STRETCH_HOVER = 0xFFBBFFFF;
    public static final int COLOR_PIVOT = 0xFFCC55FF;
    public static final int COLOR_PIVOT_HOVER = 0xFFEEBBFF;
    public static final int COLOR_HALO = 0xCCFFD855;

    private static final float MOVE_SNAP = 0.5f;
    private static final float ROTATE_SNAP = 15.0f;
    private static final float SCALE_SNAP = 0.1f;

    private static final float HIT_LINE = 10.0f;
    private static final float HIT_POINT = 11.0f;
    private static final float HIT_RING = 9.0f;
    private static final int RING_SEGMENTS = 36;

    private static final Vec3 WORLD_X = new Vec3(1.0, 0.0, 0.0);
    private static final Vec3 WORLD_Y = new Vec3(0.0, 1.0, 0.0);
    private static final Vec3 WORLD_Z = new Vec3(0.0, 0.0, 1.0);

    private final Target target;
    private Mode mode = Mode.MOVE;
    private Handle hoveredHandle = Handle.NONE;
    private Handle activeHandle = Handle.NONE;

    // Smooth visual interpolation state
    @Nullable
    private Vec3 interpPos = null;
    private long lastRenderNanos = 0L;

    // 3D analytical drag anchor state (captured on mouseClicked, never mutated by camera drift)
    private Vec3 dragOrigin = Vec3.ZERO;
    private Vec3 dragPlaneNormal = WORLD_Y;
    private Vec3 dragAxis = WORLD_X;
    private double dragStartParam = 0.0;
    private Vec3 dragStartHit = Vec3.ZERO;
    private double dragStartAngle = 0.0;
    private double dragAppliedScalar = 0.0;
    private Vec3 dragAppliedVec = Vec3.ZERO;
    private double dragLastMouseX = 0.0;
    private double dragLastMouseY = 0.0;
    private double dragScalarAccum = 0.0;

    private int lastScreenW = 1;
    private int lastScreenH = 1;
    private String activeReadout = "";
    /** S3: per-frame projected ring points shared by draw + hit-test (halves projections/allocs). */
    private final Vector3f[][] ringPts = new Vector3f[3][RING_SEGMENTS + 1];

    public WorldGizmo(final Target target) {
        this.target = target;
    }

    public Mode getMode() {
        return this.mode;
    }

    public void setMode(final Mode mode) {
        if (mode != null && this.mode != mode) {
            if (this.activeHandle != Handle.NONE) {
                cancelOrCommitDrag();
            }
            this.mode = mode;
            this.hoveredHandle = Handle.NONE;
        }
    }

    /** Resets interpolation when switching to a completely different selected object. */
    public void resetInterpolation() {
        this.interpPos = null;
        this.lastRenderNanos = 0L;
        if (this.activeHandle != Handle.NONE) {
            this.activeHandle = Handle.NONE;
            GizmoMovementFreeze.release();
        }
        this.hoveredHandle = Handle.NONE;
        this.activeReadout = "";
    }

    public boolean isDragging() {
        return this.activeHandle != Handle.NONE;
    }

    public boolean isOverHandle() {
        return this.hoveredHandle != Handle.NONE || this.activeHandle != Handle.NONE;
    }

    public Handle getHoveredHandle() {
        return this.hoveredHandle;
    }

    public Handle getActiveHandle() {
        return this.activeHandle;
    }

    private void cancelOrCommitDrag() {
        this.activeHandle = Handle.NONE;
        this.activeReadout = "";
        GizmoMovementFreeze.release();
        this.target.onDragCommit();
    }

    private Vec3 updateInterpolatedPos() {
        final Vec3 raw = this.target.getWorldPos();
        final long now = System.nanoTime();
        if (this.interpPos == null || this.activeHandle != Handle.NONE || this.lastRenderNanos == 0L) {
            this.interpPos = raw;
            this.lastRenderNanos = now;
            return raw;
        }
        final double dtSec = Math.min(0.1d, Math.max(0.0d, (now - this.lastRenderNanos) / 1.0e9d));
        this.lastRenderNanos = now;
        final double distSq = this.interpPos.distanceToSqr(raw);
        if (distSq > 64.0d || distSq < 1.0e-8d) {
            this.interpPos = raw;
            return raw;
        }
        // Critically smooth exponential blend (tau ~ 35ms) — silky on VS2 ships & network updates
        final double alpha = 1.0d - Math.exp(-dtSec * 28.0d);
        this.interpPos = this.interpPos.lerp(raw, alpha);
        return this.interpPos;
    }

    private double computeAxisLength(final Vec3 origin) {
        final double dist = Math.max(0.6d, origin.distanceTo(ClientGizmoHook.getCameraPos()));
        return Mth.clamp(dist * 0.18d, 0.45d, 3.2d);
    }

    // ------------------------------------------------------------------
    // Rendering
    // ------------------------------------------------------------------

    public void render(final GuiGraphics graphics, final int screenW, final int screenH,
                       final int mouseX, final int mouseY) {
        this.lastScreenW = Math.max(1, screenW);
        this.lastScreenH = Math.max(1, screenH);

        final Vec3 origin = updateInterpolatedPos();
        final Vector3f o = ClientGizmoHook.project(origin, screenW, screenH);
        if (o == null) {
            if (this.activeHandle == Handle.NONE) {
                this.hoveredHandle = Handle.NONE;
            }
            return;
        }

        final double axisLen = computeAxisLength(origin);
        final boolean rotVisible = this.mode == Mode.ALL || this.mode == Mode.ROTATE;
        if (rotVisible) {
            cacheRings(origin, axisLen * (this.mode == Mode.ALL ? 0.72d : 0.85d), screenW, screenH);
        }
        if (this.activeHandle == Handle.NONE) {
            this.hoveredHandle = hitTest(origin, o, axisLen, screenW, screenH, mouseX, mouseY);
        }

        final Font font = Minecraft.getInstance().font;
        final Matrix4f mat = graphics.pose().last().pose();
        final VertexConsumer vc = graphics.bufferSource().getBuffer(RenderType.gui());

        final boolean showMove = this.mode == Mode.ALL || this.mode == Mode.MOVE;
        final boolean showRot = this.mode == Mode.ALL || this.mode == Mode.ROTATE;
        final boolean showScale = this.mode == Mode.ALL || this.mode == Mode.SCALE;
        final boolean showStretch = (this.mode == Mode.ALL || this.mode == Mode.SCALE) && this.target.showStretchHandles();

        // 1) Rotation rings (drawn behind arrows so arrows stay crisp on top)
        Vector3f aimPt = null;
        if (showRot) {
            drawRingCached(vc, mat, 0, isHighlighted(Handle.ROTATE_YAW) ? COLOR_Y_HOVER : 0xCC44EE66,
                    isHighlighted(Handle.ROTATE_YAW) ? 2.5f : 1.4f);
            drawRingCached(vc, mat, 1, isHighlighted(Handle.ROTATE_PITCH) ? COLOR_X_HOVER : 0xCCEE4444,
                    isHighlighted(Handle.ROTATE_PITCH) ? 2.5f : 1.4f);
            if (this.target.showRollRing() && this.mode != Mode.ALL) {
                drawRingCached(vc, mat, 2, isHighlighted(Handle.ROTATE_ROLL) ? COLOR_Z_HOVER : 0xCC4488FF,
                        isHighlighted(Handle.ROTATE_ROLL) ? 2.5f : 1.4f);
            }
            final Vec3 aimDir = this.target.getAimDirection();
            if (aimDir != null) {
                final Vec3 aimWorld = origin.add(aimDir.scale(axisLen * 1.25d));
                aimPt = ClientGizmoHook.project(aimWorld, screenW, screenH);
                if (aimPt != null) {
                    final boolean hi = isHighlighted(Handle.AIM_KNOB);
                    drawThickLine(vc, mat, o.x, o.y, aimPt.x, aimPt.y, hi ? 2.2f : 1.4f, hi ? COLOR_AIM_HOVER : COLOR_AIM);
                    drawDiamond(vc, mat, aimPt.x, aimPt.y, hi ? 6.5f : 5.0f, 0xCC181818);
                    drawDiamond(vc, mat, aimPt.x, aimPt.y, hi ? 5.2f : 3.8f, hi ? COLOR_AIM_HOVER : COLOR_AIM);
                }
            }
        }

        // 2) Move XYZ arrows + center white free-move square
        Vector3f px = null, py = null, pz = null;
        if (showMove) {
            px = ClientGizmoHook.project(origin.add(axisLen, 0.0, 0.0), screenW, screenH);
            py = ClientGizmoHook.project(origin.add(0.0, axisLen, 0.0), screenW, screenH);
            pz = ClientGizmoHook.project(origin.add(0.0, 0.0, axisLen), screenW, screenH);

            drawAxisArrow(vc, mat, o, px, isHighlighted(Handle.AXIS_X) ? COLOR_X_HOVER : COLOR_X,
                    isHighlighted(Handle.AXIS_X) ? 2.8f : 1.9f);
            drawAxisArrow(vc, mat, o, py, isHighlighted(Handle.AXIS_Y) ? COLOR_Y_HOVER : COLOR_Y,
                    isHighlighted(Handle.AXIS_Y) ? 2.8f : 1.9f);
            drawAxisArrow(vc, mat, o, pz, isHighlighted(Handle.AXIS_Z) ? COLOR_Z_HOVER : COLOR_Z,
                    isHighlighted(Handle.AXIS_Z) ? 2.8f : 1.9f);
        }

        // 3) Radius / Scale yellow diamond (offset diagonally in ALL mode, center in SCALE mode)
        Vector3f scalePt = null;
        if (showScale) {
            if (this.mode == Mode.SCALE) {
                scalePt = o;
                final boolean hi = isHighlighted(Handle.SCALE_CENTER);
                final float r = hi ? 11.5f : 9.5f;
                drawDiamond(vc, mat, o.x, o.y, r + 1.5f, 0xCC181818);
                drawDiamond(vc, mat, o.x, o.y, r, hi ? COLOR_SCALE_HOVER : COLOR_SCALE);
            } else {
                final Vec3 scaleWorld = origin.add(axisLen * 0.72d, axisLen * 0.72d, 0.0d);
                scalePt = ClientGizmoHook.project(scaleWorld, screenW, screenH);
                if (scalePt != null) {
                    final boolean hi = isHighlighted(Handle.SCALE_CENTER);
                    drawThickLine(vc, mat, o.x, o.y, scalePt.x, scalePt.y, 1.1f, 0x88FFDD33);
                    drawDiamond(vc, mat, scalePt.x, scalePt.y, hi ? 7.0f : 5.5f, 0xCC181818);
                    drawDiamond(vc, mat, scalePt.x, scalePt.y, hi ? 5.5f : 4.2f, hi ? COLOR_SCALE_HOVER : COLOR_SCALE);
                }
            }
        }

        // 4) Stretch cyan squares & Pivot purple diamond (only when Stretch enabled)
        if (showStretch) {
            final double sOff = axisLen * 1.18d;
            drawStretchSquare(vc, mat, origin.add(sOff, 0.0, 0.0), screenW, screenH, Handle.STRETCH_X);
            drawStretchSquare(vc, mat, origin.add(0.0, sOff, 0.0), screenW, screenH, Handle.STRETCH_Y);
            drawStretchSquare(vc, mat, origin.add(0.0, 0.0, sOff), screenW, screenH, Handle.STRETCH_Z);

            final Vec3 pivotWorld = origin.add(this.target.getPivotOffset());
            final Vector3f pv = ClientGizmoHook.project(pivotWorld, screenW, screenH);
            if (pv != null) {
                final boolean hi = isHighlighted(Handle.PIVOT_HANDLE);
                drawThickLine(vc, mat, o.x, o.y, pv.x, pv.y, 1.0f, 0x88CC55FF);
                drawDiamond(vc, mat, pv.x, pv.y, hi ? 6.5f : 5.0f, 0xCC181818);
                drawDiamond(vc, mat, pv.x, pv.y, hi ? 5.0f : 3.8f, hi ? COLOR_PIVOT_HOVER : COLOR_PIVOT);
            }
        }

        // 5) White free-move square at center (drawn last so it is easy to grab in MOVE / ALL modes)
        if (showMove) {
            final boolean hi = isHighlighted(Handle.FREE_MOVE);
            final float half = hi ? 5.5f : 4.2f;
            drawSquare(vc, mat, o.x, o.y, half + 1.2f, 0xDD111111);
            drawSquare(vc, mat, o.x, o.y, half, hi ? COLOR_FREE_HOVER : COLOR_FREE);
        }

        // 6) Active drag gold halo feedback around cursor (per GIZMO_SYSTEM_REFERENCE.md GizmoFeedbackOverlay)
        if (this.activeHandle != Handle.NONE) {
            drawHaloRing(vc, mat, (float) mouseX, (float) mouseY, 9.0f, COLOR_HALO);
        }

        graphics.flush();

        // Axis & handle labels
        if (showMove) {
            drawAxisLabel(graphics, font, o, px, "X", isHighlighted(Handle.AXIS_X) ? COLOR_X_HOVER : COLOR_X);
            drawAxisLabel(graphics, font, o, py, "Y", isHighlighted(Handle.AXIS_Y) ? COLOR_Y_HOVER : COLOR_Y);
            drawAxisLabel(graphics, font, o, pz, "Z", isHighlighted(Handle.AXIS_Z) ? COLOR_Z_HOVER : COLOR_Z);
        }
        if (scalePt != null && (this.mode == Mode.SCALE || isHighlighted(Handle.SCALE_CENTER))) {
            graphics.drawCenteredString(font, this.target.getScaleLabel(),
                    Math.round(scalePt.x), Math.round(scalePt.y) + 9, COLOR_SCALE);
        }
        if (aimPt != null && isHighlighted(Handle.AIM_KNOB)) {
            graphics.drawString(font, "Aim", Math.round(aimPt.x) + 7, Math.round(aimPt.y) - 4, COLOR_AIM_HOVER, true);
        }
        if (this.activeHandle != Handle.NONE && !this.activeReadout.isEmpty()) {
            final int rx = mouseX + 14;
            final int ry = mouseY - 12;
            final int rw = font.width(this.activeReadout) + 8;
            graphics.fill(rx - 2, ry - 2, rx + rw, ry + 11, 0xCC10141C);
            graphics.drawString(font, this.activeReadout, rx + 2, ry, 0xFFFFEE88, true);
        }
    }

    private void drawStretchSquare(
            final VertexConsumer vc, final Matrix4f mat,
            final Vec3 worldPt, final int screenW, final int screenH, final Handle handle
    ) {
        final Vector3f pt = ClientGizmoHook.project(worldPt, screenW, screenH);
        if (pt == null) {
            return;
        }
        final boolean hi = isHighlighted(handle);
        final float half = hi ? 4.8f : 3.6f;
        drawSquare(vc, mat, pt.x, pt.y, half + 1.0f, 0xCC111111);
        drawSquare(vc, mat, pt.x, pt.y, half, hi ? COLOR_STRETCH_HOVER : COLOR_STRETCH);
    }

    private boolean isHighlighted(final Handle h) {
        return this.activeHandle == h || (this.activeHandle == Handle.NONE && this.hoveredHandle == h);
    }

    // ------------------------------------------------------------------
    // Mouse Input (analytical 3D ray intersection)
    // ------------------------------------------------------------------

    public boolean mouseClicked(final double mouseX, final double mouseY, final int button) {
        if (button != 0) {
            return false;
        }
        final Vec3 origin = this.interpPos != null ? this.interpPos : this.target.getWorldPos();
        final Vector3f o = ClientGizmoHook.project(origin, this.lastScreenW, this.lastScreenH);
        if (o == null) {
            return false;
        }
        final double axisLen = computeAxisLength(origin);
        final Handle hit = hitTest(origin, o, axisLen, this.lastScreenW, this.lastScreenH, mouseX, mouseY);
        if (hit == Handle.NONE) {
            return false;
        }

        this.activeHandle = hit;
        this.hoveredHandle = hit;
        this.dragOrigin = origin;
        this.dragAppliedScalar = 0.0;
        this.dragAppliedVec = Vec3.ZERO;
        this.dragScalarAccum = 0.0;
        this.dragLastMouseX = mouseX;
        this.dragLastMouseY = mouseY;
        this.activeReadout = "";

        final Vec3 camPos = ClientGizmoHook.getCameraPos();
        final Vec3 ray = ClientGizmoHook.unprojectCursorRay(mouseX, mouseY, this.lastScreenW, this.lastScreenH);
        this.dragPlaneNormal = ClientGizmoHook.getCameraForward();

        switch (hit) {
            case AXIS_X, AXIS_Y, AXIS_Z, STRETCH_X, STRETCH_Y, STRETCH_Z -> {
                this.dragAxis = axisVecForHandle(hit);
                this.dragStartParam = ray != null
                        ? closestParamOnAxis(this.dragOrigin, this.dragAxis, camPos, ray)
                        : 0.0;
            }
            case FREE_MOVE, PIVOT_HANDLE -> {
                final Vec3 planePoint = hit == Handle.PIVOT_HANDLE
                        ? this.dragOrigin.add(this.target.getPivotOffset())
                        : this.dragOrigin;
                final Vec3 hitPt = ray != null ? intersectPlane(camPos, ray, planePoint, this.dragPlaneNormal) : null;
                this.dragStartHit = hitPt != null ? hitPt : planePoint;
            }
            case ROTATE_YAW, ROTATE_PITCH, ROTATE_ROLL -> {
                this.dragAxis = ringNormalForHandle(hit);
                final Vec3 hitPt = ray != null ? intersectPlane(camPos, ray, this.dragOrigin, this.dragAxis) : null;
                this.dragStartAngle = hitPt != null
                        ? angleInRingPlane(hitPt.subtract(this.dragOrigin), this.dragAxis)
                        : Math.atan2(mouseY - o.y, mouseX - o.x);
            }
            default -> {
                // AIM_KNOB, SCALE_CENTER handled directly in mouseDragged
            }
        }

        GizmoMovementFreeze.arm();
        return true;
    }

    public boolean mouseDragged(final double mouseX, final double mouseY, final int button,
                                final double dragX, final double dragY) {
        if (button != 0 || this.activeHandle == Handle.NONE) {
            return false;
        }
        final boolean snap = Screen.hasControlDown();
        final double fine = Screen.hasShiftDown() ? 0.25d : 1.0d;
        final Vec3 camPos = ClientGizmoHook.getCameraPos();
        final Vec3 ray = ClientGizmoHook.unprojectCursorRay(mouseX, mouseY, this.lastScreenW, this.lastScreenH);

        switch (this.activeHandle) {
            case AXIS_X, AXIS_Y, AXIS_Z -> {
                if (ray == null) {
                    return true;
                }
                final double curParam = closestParamOnAxis(this.dragOrigin, this.dragAxis, camPos, ray);
                double total = (curParam - this.dragStartParam) * fine;
                total = Mth.clamp(total, -64.0d, 64.0d);
                if (snap) {
                    total = Math.round(total / MOVE_SNAP) * MOVE_SNAP;
                }
                final double step = total - this.dragAppliedScalar;
                if (Math.abs(step) > 1.0e-6) {
                    this.dragAppliedScalar = total;
                    this.target.applyMoveDelta(this.dragAxis.scale(step));
                    this.interpPos = this.target.getWorldPos();
                }
                this.activeReadout = String.format(Locale.ROOT, "%s %+.2f", axisName(this.activeHandle), this.dragAppliedScalar);
                return true;
            }
            case FREE_MOVE -> {
                if (ray == null) {
                    return true;
                }
                final Vec3 hitPt = intersectPlane(camPos, ray, this.dragOrigin, this.dragPlaneNormal);
                if (hitPt == null) {
                    return true;
                }
                Vec3 total = hitPt.subtract(this.dragStartHit).scale(fine);
                if (total.length() > 48.0d) {
                    total = total.normalize().scale(48.0d);
                }
                if (snap) {
                    total = new Vec3(
                            Math.round(total.x / MOVE_SNAP) * MOVE_SNAP,
                            Math.round(total.y / MOVE_SNAP) * MOVE_SNAP,
                            Math.round(total.z / MOVE_SNAP) * MOVE_SNAP
                    );
                }
                final Vec3 step = total.subtract(this.dragAppliedVec);
                if (step.lengthSqr() > 1.0e-10) {
                    this.dragAppliedVec = total;
                    this.target.applyMoveDelta(step);
                    this.interpPos = this.target.getWorldPos();
                }
                this.activeReadout = String.format(Locale.ROOT, "Move %+.2f, %+.2f, %+.2f", total.x, total.y, total.z);
                return true;
            }
            case ROTATE_YAW, ROTATE_PITCH, ROTATE_ROLL -> {
                double deltaDeg;
                final Vec3 hitPt = ray != null ? intersectPlane(camPos, ray, this.dragOrigin, this.dragAxis) : null;
                if (hitPt != null && hitPt.distanceToSqr(this.dragOrigin) > 1.0e-4) {
                    final double curAngle = angleInRingPlane(hitPt.subtract(this.dragOrigin), this.dragAxis);
                    double diff = curAngle - this.dragStartAngle;
                    while (diff > Math.PI) diff -= Math.PI * 2.0;
                    while (diff < -Math.PI) diff += Math.PI * 2.0;
                    deltaDeg = Math.toDegrees(diff) * fine;
                    this.dragStartAngle = curAngle;
                    this.dragScalarAccum += deltaDeg;
                } else {
                    final double px = (mouseX - this.dragLastMouseX) * 0.65d * fine;
                    this.dragScalarAccum += px;
                }
                this.dragLastMouseX = mouseX;
                this.dragLastMouseY = mouseY;

                double targetDeg = this.dragScalarAccum;
                if (snap) {
                    targetDeg = Math.round(targetDeg / ROTATE_SNAP) * ROTATE_SNAP;
                }
                final double step = targetDeg - this.dragAppliedScalar;
                if (Math.abs(step) > 1.0e-4) {
                    this.dragAppliedScalar = targetDeg;
                    final float deg = (float) step;
                    switch (this.activeHandle) {
                        case ROTATE_YAW -> this.target.applyRotateDelta(deg, 0.0f, 0.0f);
                        case ROTATE_PITCH -> this.target.applyRotateDelta(0.0f, deg, 0.0f);
                        case ROTATE_ROLL -> this.target.applyRotateDelta(0.0f, 0.0f, deg);
                        default -> {
                        }
                    }
                }
                final String lbl = this.activeHandle == Handle.ROTATE_YAW ? "Yaw"
                        : (this.activeHandle == Handle.ROTATE_PITCH ? "Pitch" : "Roll");
                this.activeReadout = String.format(Locale.ROOT, "%s %+.1f°", lbl, this.dragAppliedScalar);
                return true;
            }
            case AIM_KNOB -> {
                if (ray == null) {
                    return true;
                }
                final double aimDist = Math.max(2.0d, this.dragOrigin.distanceTo(camPos));
                final Vec3 planePt = this.dragOrigin.add(this.dragPlaneNormal.scale(Math.min(4.0d, aimDist * 0.5d)));
                final Vec3 hitPt = intersectPlane(camPos, ray, planePt, this.dragPlaneNormal);
                if (hitPt != null) {
                    final Vec3 dir = hitPt.subtract(this.dragOrigin);
                    if (dir.lengthSqr() > 1.0e-5) {
                        this.target.applyAimDirection(dir.normalize());
                        this.activeReadout = String.format(Locale.ROOT, "Aim Y:%.0f° P:%.0f°",
                                this.target.getYaw(), this.target.getPitch());
                    }
                }
                return true;
            }
            case SCALE_CENTER -> {
                final double rawStep = ((mouseX - this.dragLastMouseX) - (mouseY - this.dragLastMouseY)) * 0.015d * fine;
                this.dragLastMouseX = mouseX;
                this.dragLastMouseY = mouseY;
                this.dragScalarAccum += rawStep;
                double total = this.dragScalarAccum;
                if (snap) {
                    total = Math.round(total / SCALE_SNAP) * SCALE_SNAP;
                }
                final double step = total - this.dragAppliedScalar;
                if (Math.abs(step) > 1.0e-5) {
                    this.dragAppliedScalar = total;
                    this.target.applyScaleDelta((float) step);
                }
                this.activeReadout = this.target.getScaleLabel();
                return true;
            }
            case STRETCH_X, STRETCH_Y, STRETCH_Z -> {
                if (ray == null) {
                    return true;
                }
                final double curParam = closestParamOnAxis(this.dragOrigin, this.dragAxis, camPos, ray);
                double total = (curParam - this.dragStartParam) * 0.5d * fine;
                if (snap) {
                    total = Math.round(total / SCALE_SNAP) * SCALE_SNAP;
                }
                final double step = total - this.dragAppliedScalar;
                if (Math.abs(step) > 1.0e-5) {
                    this.dragAppliedScalar = total;
                    final int axisIdx = this.activeHandle == Handle.STRETCH_X ? 0
                            : (this.activeHandle == Handle.STRETCH_Y ? 1 : 2);
                    this.target.applyStretchDelta(axisIdx, (float) step);
                }
                final Vec3 st = this.target.getStretch();
                this.activeReadout = String.format(Locale.ROOT, "Stretch %.2f, %.2f, %.2f", st.x, st.y, st.z);
                return true;
            }
            case PIVOT_HANDLE -> {
                if (ray == null) {
                    return true;
                }
                final Vec3 hitPt = intersectPlane(camPos, ray, this.dragStartHit, this.dragPlaneNormal);
                if (hitPt == null) {
                    return true;
                }
                Vec3 total = hitPt.subtract(this.dragStartHit).scale(fine);
                if (snap) {
                    total = new Vec3(
                            Math.round(total.x / MOVE_SNAP) * MOVE_SNAP,
                            Math.round(total.y / MOVE_SNAP) * MOVE_SNAP,
                            Math.round(total.z / MOVE_SNAP) * MOVE_SNAP
                    );
                }
                final Vec3 step = total.subtract(this.dragAppliedVec);
                if (step.lengthSqr() > 1.0e-8) {
                    this.dragAppliedVec = total;
                    this.target.applyPivotDelta(step);
                }
                this.activeReadout = String.format(Locale.ROOT, "Pivot %+.2f, %+.2f, %+.2f", total.x, total.y, total.z);
                return true;
            }
            default -> {
                return false;
            }
        }
    }

    public boolean mouseReleased(final double mouseX, final double mouseY, final int button) {
        if (button != 0 || this.activeHandle == Handle.NONE) {
            return false;
        }
        cancelOrCommitDrag();
        return true;
    }

    // ------------------------------------------------------------------
    // 3D analytical intersection math
    // ------------------------------------------------------------------

    /** Closest parameter {@code t} along line {@code origin + t * axis} to camera ray {@code cam + s * rayDir}. */
    private static double closestParamOnAxis(final Vec3 origin, final Vec3 axis, final Vec3 cam, final Vec3 rayDir) {
        final Vec3 w0 = origin.subtract(cam);
        final double b = axis.dot(rayDir);
        final double d = axis.dot(w0);
        final double e = rayDir.dot(w0);
        final double denom = 1.0d - b * b;
        if (denom < 1.0e-4d) {
            return 0.0d;
        }
        return (b * e - d) / denom;
    }

    @Nullable
    private static Vec3 intersectPlane(final Vec3 rayOrigin, final Vec3 rayDir, final Vec3 planePt, final Vec3 planeNormal) {
        final double denom = rayDir.dot(planeNormal);
        if (Math.abs(denom) < 1.0e-5d) {
            return null;
        }
        final double t = planePt.subtract(rayOrigin).dot(planeNormal) / denom;
        if (!Double.isFinite(t) || t < 0.05d || t > 256.0d) {
            return null;
        }
        return rayOrigin.add(rayDir.scale(t));
    }

    private static double angleInRingPlane(final Vec3 radial, final Vec3 normal) {
        final Vec3 u = Math.abs(normal.y) > 0.9d ? WORLD_X : WORLD_Y;
        final Vec3 b1 = normal.cross(u).normalize();
        final Vec3 b2 = normal.cross(b1).normalize();
        return Math.atan2(radial.dot(b2), radial.dot(b1));
    }

    // ------------------------------------------------------------------
    // Hit Testing (priority: center/knobs -> arrows -> stretch -> rings)
    // ------------------------------------------------------------------

    private Handle hitTest(final Vec3 origin, final Vector3f o, final double axisLen,
                           final int screenW, final int screenH, final double mx, final double my) {
        final boolean showMove = this.mode == Mode.ALL || this.mode == Mode.MOVE;
        final boolean showRot = this.mode == Mode.ALL || this.mode == Mode.ROTATE;
        final boolean showScale = this.mode == Mode.ALL || this.mode == Mode.SCALE;
        final boolean showStretch = (this.mode == Mode.ALL || this.mode == Mode.SCALE) && this.target.showStretchHandles();

        if (this.mode == Mode.SCALE) {
            return Math.hypot(mx - o.x, my - o.y) <= 16.0 ? Handle.SCALE_CENTER : Handle.NONE;
        }

        // Priority 1: Center white square (FREE_MOVE)
        if (showMove && Math.hypot(mx - o.x, my - o.y) <= 9.0) {
            return Handle.FREE_MOVE;
        }

        // Priority 2: Point knobs (AIM, SCALE diamond, PIVOT, STRETCH squares)
        Handle bestPoint = Handle.NONE;
        double bestPointDist = HIT_POINT;

        if (showRot) {
            final Vec3 aimDir = this.target.getAimDirection();
            if (aimDir != null) {
                final Vector3f aimPt = ClientGizmoHook.project(origin.add(aimDir.scale(axisLen * 1.25d)), screenW, screenH);
                if (aimPt != null) {
                    final double d = Math.hypot(mx - aimPt.x, my - aimPt.y);
                    if (d < bestPointDist) {
                        bestPointDist = d;
                        bestPoint = Handle.AIM_KNOB;
                    }
                }
            }
        }
        if (showScale) {
            final Vector3f sp = ClientGizmoHook.project(origin.add(axisLen * 0.72d, axisLen * 0.72d, 0.0d), screenW, screenH);
            if (sp != null) {
                final double d = Math.hypot(mx - sp.x, my - sp.y);
                if (d < bestPointDist) {
                    bestPointDist = d;
                    bestPoint = Handle.SCALE_CENTER;
                }
            }
        }
        if (showStretch) {
            final double sOff = axisLen * 1.18d;
            final Handle[] sh = {Handle.STRETCH_X, Handle.STRETCH_Y, Handle.STRETCH_Z};
            final Vec3[] spPts = {origin.add(sOff, 0.0, 0.0), origin.add(0.0, sOff, 0.0), origin.add(0.0, 0.0, sOff)};
            for (int i = 0; i < 3; i++) {
                final Vector3f p = ClientGizmoHook.project(spPts[i], screenW, screenH);
                if (p != null) {
                    final double d = Math.hypot(mx - p.x, my - p.y);
                    if (d < bestPointDist) {
                        bestPointDist = d;
                        bestPoint = sh[i];
                    }
                }
            }
            final Vector3f pv = ClientGizmoHook.project(origin.add(this.target.getPivotOffset()), screenW, screenH);
            if (pv != null && Math.hypot(pv.x - o.x, pv.y - o.y) > 8.0) {
                final double d = Math.hypot(mx - pv.x, my - pv.y);
                if (d < bestPointDist) {
                    bestPointDist = d;
                    bestPoint = Handle.PIVOT_HANDLE;
                }
            }
        }
        if (bestPoint != Handle.NONE) {
            return bestPoint;
        }

        // Priority 3: XYZ translation arrows
        if (showMove) {
            Handle best = Handle.NONE;
            double bestDist = HIT_LINE;
            final Vector3f px = ClientGizmoHook.project(origin.add(axisLen, 0.0, 0.0), screenW, screenH);
            final Vector3f py = ClientGizmoHook.project(origin.add(0.0, axisLen, 0.0), screenW, screenH);
            final Vector3f pz = ClientGizmoHook.project(origin.add(0.0, 0.0, axisLen), screenW, screenH);
            if (px != null) {
                final double d = distToSegment(mx, my, o.x, o.y, px.x, px.y);
                if (d < bestDist) { bestDist = d; best = Handle.AXIS_X; }
            }
            if (py != null) {
                final double d = distToSegment(mx, my, o.x, o.y, py.x, py.y);
                if (d < bestDist) { bestDist = d; best = Handle.AXIS_Y; }
            }
            if (pz != null) {
                final double d = distToSegment(mx, my, o.x, o.y, pz.x, pz.y);
                if (d < bestDist) { bestDist = d; best = Handle.AXIS_Z; }
            }
            if (best != Handle.NONE) {
                return best;
            }
        }

        // Priority 4: Rotation rings
        if (showRot) {
            Handle best = Handle.NONE;
            double bestDist = HIT_RING;
            final double dy = minDistCached(0, mx, my);
            if (dy < bestDist) { bestDist = dy; best = Handle.ROTATE_YAW; }
            final double dp = minDistCached(1, mx, my);
            if (dp < bestDist) { bestDist = dp; best = Handle.ROTATE_PITCH; }
            if (this.target.showRollRing() && this.mode != Mode.ALL) {
                final double dr = minDistCached(2, mx, my);
                if (dr < bestDist) { best = Handle.ROTATE_ROLL; }
            }
            return best;
        }
        return Handle.NONE;
    }

    private static Vec3 axisVecForHandle(final Handle handle) {
        return switch (handle) {
            case AXIS_X, STRETCH_X -> WORLD_X;
            case AXIS_Y, STRETCH_Y -> WORLD_Y;
            case AXIS_Z, STRETCH_Z -> WORLD_Z;
            default -> WORLD_X;
        };
    }

    private static Vec3 ringNormalForHandle(final Handle handle) {
        return switch (handle) {
            case ROTATE_YAW -> WORLD_Y;
            case ROTATE_PITCH -> WORLD_X;
            case ROTATE_ROLL -> WORLD_Z;
            default -> WORLD_Y;
        };
    }

    private static String axisName(final Handle handle) {
        return switch (handle) {
            case AXIS_X -> "X";
            case AXIS_Y -> "Y";
            case AXIS_Z -> "Z";
            default -> "";
        };
    }

    // ------------------------------------------------------------------
    // 2D Vector Drawing Primitives (GuiGraphics / RenderType.gui())
    // ------------------------------------------------------------------

    private static void drawAxisArrow(final VertexConsumer vc, final Matrix4f mat,
                                      final Vector3f o, @Nullable final Vector3f tip,
                                      final int argb, final float thickness) {
        if (tip == null) {
            return;
        }
        final float dx = tip.x - o.x;
        final float dy = tip.y - o.y;
        final float len = Mth.sqrt(dx * dx + dy * dy);
        if (len < 3.0f) {
            return;
        }
        final float ux = dx / len;
        final float uy = dy / len;
        final float px = -uy;
        final float py = ux;
        final float headLen = Math.min(10.5f, len * 0.35f);
        final float headHalf = headLen * 0.48f;
        final float bx = tip.x - ux * headLen;
        final float by = tip.y - uy * headLen;
        final float lx = bx + px * headHalf;
        final float ly = by + py * headHalf;
        final float rx = bx - px * headHalf;
        final float ry = by - py * headHalf;
        // Subtle dark outline so gizmo arrows stay crisp against bright white lights
        drawThickLine(vc, mat, o.x, o.y, tip.x, tip.y, thickness + 2.0f, 0x88000000);
        drawThickLine(vc, mat, o.x, o.y, tip.x, tip.y, thickness, argb);
        emitQuad(vc, mat, tip.x, tip.y, rx, ry, lx, ly, tip.x, tip.y, argb);
    }

    private static void drawAxisLabel(final GuiGraphics graphics, final Font font,
                                      final Vector3f o, @Nullable final Vector3f tip,
                                      final String label, final int argb) {
        if (tip == null) {
            return;
        }
        final float dx = tip.x - o.x;
        final float dy = tip.y - o.y;
        final float len = Mth.sqrt(dx * dx + dy * dy);
        if (len < 6.0f) {
            return;
        }
        final float lx = tip.x + (dx / len) * 9.0f - font.width(label) * 0.5f;
        final float ly = tip.y + (dy / len) * 9.0f - 4.0f;
        graphics.drawString(font, label, Math.round(lx), Math.round(ly), argb, true);
    }

    private void cacheRings(final Vec3 origin, final double radius, final int screenW, final int screenH) {
        final Vec3[][] bases = {{WORLD_X, WORLD_Z}, {WORLD_Y, WORLD_Z}, {WORLD_X, WORLD_Y}};
        for (int r = 0; r < 3; r++) {
            final Vec3 u = bases[r][0];
            final Vec3 v = bases[r][1];
            for (int i = 0; i <= RING_SEGMENTS; i++) {
                final double a = (Math.PI * 2.0 * i) / RING_SEGMENTS;
                final Vec3 wp = origin.add(u.scale(Math.cos(a) * radius)).add(v.scale(Math.sin(a) * radius));
                this.ringPts[r][i] = ClientGizmoHook.project(wp, screenW, screenH);
            }
        }
    }

    private void drawRingCached(final VertexConsumer vc, final Matrix4f mat, final int ring,
                                final int argb, final float thickness) {
        final Vector3f[] pts = this.ringPts[ring];
        for (int i = 1; i <= RING_SEGMENTS; i++) {
            final Vector3f prev = pts[i - 1];
            final Vector3f cur = pts[i];
            if (prev != null && cur != null) {
                drawThickLine(vc, mat, prev.x, prev.y, cur.x, cur.y, thickness, argb);
            }
        }
    }

    private double minDistCached(final int ring, final double mx, final double my) {
        final Vector3f[] pts = this.ringPts[ring];
        double best = Double.MAX_VALUE;
        for (int i = 1; i <= RING_SEGMENTS; i++) {
            final Vector3f prev = pts[i - 1];
            final Vector3f cur = pts[i];
            if (prev != null && cur != null) {
                final double d = distToSegment(mx, my, prev.x, prev.y, cur.x, cur.y);
                if (d < best) {
                    best = d;
                }
            }
        }
        return best;
    }

    private static void drawHaloRing(final VertexConsumer vc, final Matrix4f mat,
                                     final float cx, final float cy, final float radius, final int argb) {
        final int segs = 16;
        float px = cx + radius;
        float py = cy;
        for (int i = 1; i <= segs; i++) {
            final float a = (float) (Math.PI * 2.0 * i / segs);
            final float nx = cx + Mth.cos(a) * radius;
            final float ny = cy + Mth.sin(a) * radius;
            drawThickLine(vc, mat, px, py, nx, ny, 1.4f, argb);
            px = nx;
            py = ny;
        }
    }

    private static void drawDiamond(final VertexConsumer vc, final Matrix4f mat,
                                    final float cx, final float cy, final float r, final int argb) {
        emitQuad(vc, mat, cx, cy - r, cx - r, cy, cx, cy + r, cx + r, cy, argb);
    }

    private static void drawSquare(final VertexConsumer vc, final Matrix4f mat,
                                   final float cx, final float cy, final float h, final int argb) {
        emitQuad(vc, mat, cx - h, cy - h, cx - h, cy + h, cx + h, cy + h, cx + h, cy - h, argb);
    }

    private static void drawThickLine(final VertexConsumer vc, final Matrix4f mat,
                                      final float x0, final float y0, final float x1, final float y1,
                                      final float thickness, final int argb) {
        final float dx = x1 - x0;
        final float dy = y1 - y0;
        final float len = Mth.sqrt(dx * dx + dy * dy);
        if (len < 0.25f) {
            return;
        }
        final float nx = (-dy / len) * (thickness * 0.5f);
        final float ny = (dx / len) * (thickness * 0.5f);
        // Front-face CCW in NDC (negative signed area in Y-down screen space)
        emitQuad(vc, mat,
                x0 - nx, y0 - ny,
                x0 + nx, y0 + ny,
                x1 + nx, y1 + ny,
                x1 - nx, y1 - ny,
                argb);
    }

    private static void emitQuad(final VertexConsumer vc, final Matrix4f mat,
                                 final float x0, final float y0,
                                 final float x1, final float y1,
                                 final float x2, final float y2,
                                 final float x3, final float y3,
                                 final int argb) {
        final int a = (argb >>> 24) & 0xFF;
        final int r = (argb >>> 16) & 0xFF;
        final int g = (argb >>> 8) & 0xFF;
        final int b = argb & 0xFF;
        // Guarantee front-face CCW winding in NDC (cross <= 0 in Y-down GUI coordinates) so
        // RenderType.gui() backface culling can never hide any line, arrowhead, ring, or knob.
        final float cross = (x1 - x0) * (y2 - y1) - (y1 - y0) * (x2 - x1);
        if (cross > 0.0f) {
            vc.vertex(mat, x0, y0, 0.0f).color(r, g, b, a).endVertex();
            vc.vertex(mat, x3, y3, 0.0f).color(r, g, b, a).endVertex();
            vc.vertex(mat, x2, y2, 0.0f).color(r, g, b, a).endVertex();
            vc.vertex(mat, x1, y1, 0.0f).color(r, g, b, a).endVertex();
        } else {
            vc.vertex(mat, x0, y0, 0.0f).color(r, g, b, a).endVertex();
            vc.vertex(mat, x1, y1, 0.0f).color(r, g, b, a).endVertex();
            vc.vertex(mat, x2, y2, 0.0f).color(r, g, b, a).endVertex();
            vc.vertex(mat, x3, y3, 0.0f).color(r, g, b, a).endVertex();
        }
    }

    private static double distToSegment(final double px, final double py,
                                        final double x0, final double y0,
                                        final double x1, final double y1) {
        final double dx = x1 - x0;
        final double dy = y1 - y0;
        final double lenSq = dx * dx + dy * dy;
        if (lenSq < 1.0e-6) {
            return Math.hypot(px - x0, py - y0);
        }
        final double t = Mth.clamp(((px - x0) * dx + (py - y0) * dy) / lenSq, 0.0, 1.0);
        return Math.hypot(px - (x0 + t * dx), py - (y0 + t * dy));
    }
}
