package com.physmod.postfx.client.gui;

import com.mojang.blaze3d.platform.InputConstants;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.physmod.PhysMod;
import com.physmod.client.gizmo.ClientGizmoHook;
import com.physmod.client.gizmo.GizmoMovementFreeze;
import com.physmod.client.gizmo.WorldGizmo;
import com.physmod.lights.client.LightShaderCompat;
import com.physmod.postfx.client.ClientFogEmitterManager;
import com.physmod.postfx.model.FogEmitterConfig;
import com.physmod.postfx.network.C2SFogEmitterEditPacket;
import com.physmod.postfx.network.PostFxNetwork;
import com.physmod.util.EditorPermissions;
import net.minecraft.ChatFormatting;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.util.Mth;
import net.minecraft.world.phys.Vec3;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.client.event.MovementInputUpdateEvent;
import net.minecraftforge.client.event.RenderLevelStageEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;
import org.jetbrains.annotations.Nullable;
import org.joml.Matrix3f;
import org.joml.Matrix4f;
import org.joml.Vector3f;
import org.lwjgl.glfw.GLFW;

import java.util.Locale;

/**
 * Full-viewport transparent 3D {@link WorldGizmo} overlay for {@code frontmine:fog_emitter}.
 *
 * <p>Provides native WASD + Space + Shift + RMB camera flight, real-time volumetric fog / light-shaft
 * and 3D wireframe preview via {@link ClientFogEmitterManager#setPreviewOverride}, and 3 modes:</p>
 * <ul>
 *   <li><b>MOVE</b> ({@code 1} / {@code G}): drags {@code offsetX, offsetY, offsetZ} ({@code Ctrl} snaps to {@code 0.25} bl).</li>
 *   <li><b>ROTATE</b> ({@code 2} / {@code R}): drags {@code yawDeg, pitchDeg} ({@code Ctrl} snaps to {@code 15°}), plus direct Aim knob for Light Shafts.</li>
 *   <li><b>SCALE</b> ({@code 3} / {@code S}): drags per-axis {@code sizeX, sizeY, sizeZ} via local X/Y/Z cube handles and uniform scale via the center yellow diamond ({@code Ctrl} snaps to {@code 0.5} bl).</li>
 * </ul>
 */
@Mod.EventBusSubscriber(modid = PhysMod.MOD_ID, value = Dist.CLIENT, bus = Mod.EventBusSubscriber.Bus.FORGE)
public class FogEmitterGizmoScreen extends Screen implements WorldGizmo.Target {

    private static final float MOVE_SNAP_STEP = 0.25f;
    private static final float ROTATE_SNAP_STEP = 15.0f;
    private static final float SCALE_SNAP_STEP = 0.5f;

    private static final double SCALE_CENTER_HIT_RADIUS = 13.0d;
    private static final double SCALE_CUBE_HIT_RADIUS = 11.0d;
    private static final double SCALE_BAR_HIT_DIST = 9.0d;

    private static final int WIRE_RING_SEGMENTS = 24;
    private static final float[] WIRE_P0 = new float[3];
    private static final float[] WIRE_P1 = new float[3];
    private static final float[] WIRE_CX = new float[8];
    private static final float[] WIRE_CY = new float[8];
    private static final float[] WIRE_CZ = new float[8];

    private final BlockPos pos;
    private final FogEmitterConfig initialConfig;
    private FogEmitterConfig draft;
    private final WorldGizmo gizmo;

    private Button moveBtn;
    private Button rotateBtn;
    private Button scaleBtn;

    private boolean switchingToEditor = false;
    private boolean rmbLookActive = false;
    private double lastRmbX = 0.0;
    private double lastRmbY = 0.0;

    // WorldGizmo drag baselines (zero floating-point or snap drift during continuous drag)
    private float dragStartOffsetX;
    private float dragStartOffsetY;
    private float dragStartOffsetZ;
    private float dragStartYaw;
    private float dragStartPitch;
    private float dragStartSizeX;
    private float dragStartSizeY;
    private float dragStartSizeZ;
    private double rawMoveX;
    private double rawMoveY;
    private double rawMoveZ;
    private float rawYawDelta;
    private float rawPitchDelta;
    private float rawScaleAccum;

    // Per-axis 3D scale handle drag state (SCALE mode: 0 = X, 1 = Y, 2 = Z, -1 = none)
    private int hoveredScaleAxis = -1;
    private int activeScaleAxis = -1;
    private Vec3 scaleDragOrigin = Vec3.ZERO;
    private Vec3 scaleDragAxis = new Vec3(1.0, 0.0, 0.0);
    private double scaleDragStartParam = 0.0;
    private float scaleDragStartSize = 1.0f;
    private String scaleReadout = "";
    private final float[] axisScratch = new float[3];

    private int topBarLeft = 0;
    private int topBarWidth = 0;

    public FogEmitterGizmoScreen(final BlockPos pos, @Nullable final FogEmitterConfig initial) {
        super(Component.translatable("gui.frontmine.fog_emitter.gizmo.title"));
        this.pos = pos.immutable();
        this.initialConfig = initial != null ? initial.sanitized() : FogEmitterConfig.DEFAULT;
        this.draft = this.initialConfig;
        this.gizmo = new WorldGizmo(this);
        this.gizmo.setMode(WorldGizmo.Mode.MOVE);
    }

    public BlockPos getPos() {
        return this.pos;
    }

    public FogEmitterConfig getDraft() {
        return this.draft;
    }

    @Override
    public boolean isPauseScreen() {
        return false;
    }

    private void pushLivePreview() {
        ClientFogEmitterManager.setPreviewOverride(this.pos, this.draft);
    }

    @Override
    protected void init() {
        super.init();
        if (this.minecraft != null && !EditorPermissions.canUseEditor(this.minecraft.player)) {
            ClientFogEmitterManager.clearPreviewOverride();
            GizmoMovementFreeze.release();
            this.minecraft.setScreen(null);
            return;
        }

        final int btnH = 18;
        final int gap = 4;
        final int groupGap = 8;
        final int maxBarW = Math.max(260, this.width - 16);
        final float s = maxBarW < 414 ? (maxBarW / 414.0f) : 1.0f;

        final int wMove = Math.max(36, Math.round(44 * s));
        final int wRot = Math.max(40, Math.round(48 * s));
        final int wScale = Math.max(36, Math.round(44 * s));
        final int wEditor = Math.max(54, Math.round(68 * s));
        final int wSave = Math.max(62, Math.round(78 * s));
        final int wReset = Math.max(36, Math.round(44 * s));
        final int wClose = Math.max(36, Math.round(44 * s));

        final int totalW = wMove + wRot + wScale + wEditor + wSave + wReset + wClose
                + 5 * gap + groupGap;
        int x = (this.width - totalW) / 2;
        final int y = 8;

        this.topBarWidth = Math.min(this.width - 8, totalW + 14);
        this.topBarLeft = (this.width - this.topBarWidth) / 2;

        this.moveBtn = Button.builder(Component.translatable("gui.frontmine.loot.gizmo.move"),
                b -> setMode(WorldGizmo.Mode.MOVE)).bounds(x, y, wMove, btnH).build();
        x += wMove + gap;

        this.rotateBtn = Button.builder(Component.translatable("gui.frontmine.loot.gizmo.rotate"),
                b -> setMode(WorldGizmo.Mode.ROTATE)).bounds(x, y, wRot, btnH).build();
        x += wRot + gap;

        this.scaleBtn = Button.builder(Component.translatable("gui.frontmine.loot.gizmo.scale"),
                b -> setMode(WorldGizmo.Mode.SCALE)).bounds(x, y, wScale, btnH).build();
        x += wScale + groupGap;

        final Button editorBtn = Button.builder(Component.translatable("gui.frontmine.fog_emitter.gizmo.editor"),
                b -> openEditorGui()).bounds(x, y, wEditor, btnH).build();
        x += wEditor + gap;

        final Button saveBtn = Button.builder(
                        Component.translatable("gui.frontmine.fog_emitter.save").withStyle(ChatFormatting.GREEN),
                        b -> saveAndClose())
                .bounds(x, y, wSave, btnH).build();
        x += wSave + gap;

        final Button resetBtn = Button.builder(Component.translatable("gui.frontmine.fog_emitter.reset"),
                b -> resetDraft()).bounds(x, y, wReset, btnH).build();
        x += wReset + gap;

        final Button closeBtn = Button.builder(Component.translatable("gui.frontmine.fog_emitter.gizmo.close"),
                b -> onClose()).bounds(x, y, wClose, btnH).build();

        this.addRenderableWidget(this.moveBtn);
        this.addRenderableWidget(this.rotateBtn);
        this.addRenderableWidget(this.scaleBtn);
        this.addRenderableWidget(editorBtn);
        this.addRenderableWidget(saveBtn);
        this.addRenderableWidget(resetBtn);
        this.addRenderableWidget(closeBtn);

        updateModeButtons();
        pushLivePreview();
    }

    private void setMode(final WorldGizmo.Mode mode) {
        if (this.activeScaleAxis >= 0) {
            endScaleAxisDrag();
        }
        this.hoveredScaleAxis = -1;
        this.gizmo.setMode(mode);
        this.setFocused(null);
        updateModeButtons();
    }

    private void updateModeButtons() {
        if (this.moveBtn == null || this.rotateBtn == null || this.scaleBtn == null) {
            return;
        }
        final WorldGizmo.Mode m = this.gizmo.getMode();
        this.moveBtn.setMessage(styledModeLabel("gui.frontmine.loot.gizmo.move", m == WorldGizmo.Mode.MOVE));
        this.rotateBtn.setMessage(styledModeLabel("gui.frontmine.loot.gizmo.rotate", m == WorldGizmo.Mode.ROTATE));
        this.scaleBtn.setMessage(styledModeLabel("gui.frontmine.loot.gizmo.scale", m == WorldGizmo.Mode.SCALE));
    }

    private static Component styledModeLabel(final String key, final boolean selected) {
        final Component base = Component.translatable(key);
        return selected ? base.copy().withStyle(ChatFormatting.YELLOW, ChatFormatting.UNDERLINE) : base;
    }

    private void openEditorGui() {
        if (this.activeScaleAxis >= 0) {
            endScaleAxisDrag();
        }
        if (this.minecraft == null || !EditorPermissions.canUseEditor(this.minecraft.player)) {
            onClose();
            return;
        }
        this.switchingToEditor = true;
        GizmoMovementFreeze.release();
        final FogEmitterConfig current = this.draft.sanitized();
        ClientFogEmitterManager.setPreviewOverride(this.pos, current);
        this.minecraft.setScreen(new FogEmitterScreen(this.pos, current));
    }

    private void saveAndClose() {
        if (this.activeScaleAxis >= 0) {
            endScaleAxisDrag();
        }
        if (this.minecraft != null && EditorPermissions.canUseEditor(this.minecraft.player)) {
            final FogEmitterConfig committed = this.draft.sanitized();
            this.draft = committed;
            PostFxNetwork.sendToServer(new C2SFogEmitterEditPacket(this.pos, committed));
            ClientFogEmitterManager.applyLocalOptimistic(this.pos, committed);
        }
        ClientFogEmitterManager.clearPreviewOverride();
        GizmoMovementFreeze.release();
        super.onClose();
    }

    private void resetDraft() {
        if (this.activeScaleAxis >= 0) {
            endScaleAxisDrag();
        }
        this.draft = this.initialConfig;
        this.gizmo.resetInterpolation();
        pushLivePreview();
        this.setFocused(null);
    }

    @Override
    public void tick() {
        super.tick();
        if (this.minecraft != null && !EditorPermissions.canUseEditor(this.minecraft.player)) {
            ClientFogEmitterManager.clearPreviewOverride();
            GizmoMovementFreeze.release();
            this.minecraft.setScreen(null);
        }
    }

    @Override
    public void onClose() {
        if (this.activeScaleAxis >= 0) {
            endScaleAxisDrag();
        }
        ClientFogEmitterManager.clearPreviewOverride();
        GizmoMovementFreeze.release();
        super.onClose();
    }

    @Override
    public void removed() {
        if (this.activeScaleAxis >= 0) {
            this.activeScaleAxis = -1;
            this.scaleReadout = "";
        }
        if (!this.switchingToEditor) {
            ClientFogEmitterManager.clearPreviewOverride();
        }
        GizmoMovementFreeze.release();
        super.removed();
    }

    // ------------------------------------------------------------------
    // Rendering (transparent over live 3D world — NO renderBackground!)
    // ------------------------------------------------------------------

    @Override
    public void render(final GuiGraphics graphics, final int mouseX, final int mouseY, final float partialTick) {
        final boolean scaleMode = this.gizmo.getMode() == WorldGizmo.Mode.SCALE;

        // 1) Per-axis X/Y/Z scale bars behind WorldGizmo's center yellow diamond in SCALE mode
        if (scaleMode) {
            renderScaleAxisBars(graphics, mouseX, mouseY);
        } else {
            this.hoveredScaleAxis = -1;
        }

        // 2) Standard FrontMine 3D WorldGizmo (MOVE / ROTATE / uniform SCALE center diamond)
        this.gizmo.render(graphics, this.width, this.height, mouseX, mouseY);

        // 3) Scale axis labels + active per-axis scale cursor halo & readout on top of WorldGizmo
        if (scaleMode) {
            renderScaleAxisOverlay(graphics, mouseX, mouseY);
        }

        // 4) Compact translucent top HUD bar behind buttons
        graphics.fill(this.topBarLeft, 4, this.topBarLeft + this.topBarWidth, 44, 0xB8141822);
        graphics.fill(this.topBarLeft, 4, this.topBarLeft + this.topBarWidth, 5, 0xFF4A6080);
        graphics.fill(this.topBarLeft, 43, this.topBarLeft + this.topBarWidth, 44, 0xFF4A6080);

        super.render(graphics, mouseX, mouseY, partialTick);

        // Hint line
        final Component hint = Component.translatable("gui.frontmine.fog_emitter.gizmo.hint");
        graphics.drawCenteredString(this.font, hint, this.width / 2, 31, 0xFFCCD6E8);

        // Live bottom telemetry bar
        final String shapeName = Component.translatable(FogEmitterConfig.shapeLangKey(this.draft.shape())).getString();
        final String telemetry = String.format(Locale.ROOT,
                "%s (%d, %d, %d) | Off (%+.2f, %+.2f, %+.2f) | Y:%.0f° P:%.0f° | Size %.1fx%.1fx%.1f",
                shapeName,
                this.pos.getX(), this.pos.getY(), this.pos.getZ(),
                this.draft.offsetX(), this.draft.offsetY(), this.draft.offsetZ(),
                this.draft.yawDeg(), this.draft.pitchDeg(),
                this.draft.sizeX(), this.draft.sizeY(), this.draft.sizeZ());
        final int tw = this.font.width(telemetry) + 12;
        final int tl = (this.width - tw) / 2;
        final int ty = this.height - 20;
        graphics.fill(tl, ty - 3, tl + tw, ty + 11, 0xA8141822);
        graphics.drawCenteredString(this.font, telemetry, this.width / 2, ty, 0xFFE6EEF8);
    }

    // ------------------------------------------------------------------
    // Per-Axis 3D Scale Handles (SCALE mode: local X/Y/Z cube handles)
    // ------------------------------------------------------------------

    private Vec3 getLocalAxisVec(final int axis) {
        final float yawRad = this.draft.yawDeg() * Mth.DEG_TO_RAD;
        final float pitchRad = this.draft.pitchDeg() * Mth.DEG_TO_RAD;
        final float lx = axis == 0 ? 1.0f : 0.0f;
        final float ly = axis == 1 ? 1.0f : 0.0f;
        final float lz = axis == 2 ? 1.0f : 0.0f;
        ClientFogEmitterManager.localToWorld(lx, ly, lz, yawRad, pitchRad, this.axisScratch);
        return new Vec3(this.axisScratch[0], this.axisScratch[1], this.axisScratch[2]);
    }

    private double computeScaleAxisLength(final Vec3 origin) {
        final double dist = Math.max(0.6d, origin.distanceTo(ClientGizmoHook.getCameraPos()));
        return Mth.clamp(dist * 0.18d, 0.45d, 3.2d);
    }

    private int hitTestScaleAxis(final double mx, final double my) {
        final Vec3 origin = getWorldPos();
        final Vector3f o = ClientGizmoHook.project(origin, this.width, this.height);
        if (o == null) {
            return -1;
        }
        // Preserve center yellow diamond priority for uniform scaling
        if (Math.hypot(mx - o.x, my - o.y) <= SCALE_CENTER_HIT_RADIUS) {
            return -1;
        }
        final double axisLen = computeScaleAxisLength(origin);

        // Priority 1: End cubes
        int bestCube = -1;
        double bestCubeDist = SCALE_CUBE_HIT_RADIUS;
        final Vector3f[] tips = new Vector3f[3];
        for (int i = 0; i < 3; i++) {
            final Vec3 axisVec = getLocalAxisVec(i);
            final Vector3f tip = ClientGizmoHook.project(origin.add(axisVec.scale(axisLen)), this.width, this.height);
            tips[i] = tip;
            if (tip != null) {
                final double d = Math.hypot(mx - tip.x, my - tip.y);
                if (d < bestCubeDist) {
                    bestCubeDist = d;
                    bestCube = i;
                }
            }
        }
        if (bestCube >= 0) {
            return bestCube;
        }

        // Priority 2: Axis shaft segments
        int bestBar = -1;
        double bestBarDist = SCALE_BAR_HIT_DIST;
        for (int i = 0; i < 3; i++) {
            final Vector3f tip = tips[i];
            if (tip != null) {
                final double d = distToSegment(mx, my, o.x, o.y, tip.x, tip.y);
                if (d < bestBarDist) {
                    bestBarDist = d;
                    bestBar = i;
                }
            }
        }
        return bestBar;
    }

    private void renderScaleAxisBars(final GuiGraphics graphics, final int mouseX, final int mouseY) {
        final Vec3 origin = getWorldPos();
        final Vector3f o = ClientGizmoHook.project(origin, this.width, this.height);
        if (o == null) {
            if (this.activeScaleAxis < 0) {
                this.hoveredScaleAxis = -1;
            }
            return;
        }
        if (this.activeScaleAxis < 0 && !this.gizmo.isDragging()) {
            this.hoveredScaleAxis = hitTestScaleAxis(mouseX, mouseY);
        }

        final double axisLen = computeScaleAxisLength(origin);
        final Matrix4f mat = graphics.pose().last().pose();
        final VertexConsumer vc = graphics.bufferSource().getBuffer(RenderType.gui());

        for (int i = 0; i < 3; i++) {
            final Vec3 axisVec = getLocalAxisVec(i);
            final Vector3f tip = ClientGizmoHook.project(origin.add(axisVec.scale(axisLen)), this.width, this.height);
            if (tip == null) {
                continue;
            }
            final boolean hi = this.activeScaleAxis == i
                    || (this.activeScaleAxis < 0 && !this.gizmo.isDragging() && this.hoveredScaleAxis == i);
            final int color = scaleAxisColor(i, hi);
            final float thickness = hi ? 2.8f : 1.9f;
            drawThickLine(vc, mat, o.x, o.y, tip.x, tip.y, thickness + 2.0f, 0x88000000);
            drawThickLine(vc, mat, o.x, o.y, tip.x, tip.y, thickness, color);
            final float cubeHalf = hi ? 5.2f : 4.0f;
            drawSquare(vc, mat, tip.x, tip.y, cubeHalf + 1.2f, 0xCC111111);
            drawSquare(vc, mat, tip.x, tip.y, cubeHalf, color);
        }
        graphics.flush();
    }

    private void renderScaleAxisOverlay(final GuiGraphics graphics, final int mouseX, final int mouseY) {
        final Vec3 origin = getWorldPos();
        final Vector3f o = ClientGizmoHook.project(origin, this.width, this.height);
        if (o != null) {
            final double axisLen = computeScaleAxisLength(origin);
            final String[] names = {"X", "Y", "Z"};
            for (int i = 0; i < 3; i++) {
                final Vec3 axisVec = getLocalAxisVec(i);
                final Vector3f tip = ClientGizmoHook.project(origin.add(axisVec.scale(axisLen)), this.width, this.height);
                if (tip == null) {
                    continue;
                }
                final float dx = tip.x - o.x;
                final float dy = tip.y - o.y;
                final float len = Mth.sqrt(dx * dx + dy * dy);
                if (len < 6.0f) {
                    continue;
                }
                final boolean hi = this.activeScaleAxis == i
                        || (this.activeScaleAxis < 0 && !this.gizmo.isDragging() && this.hoveredScaleAxis == i);
                final float lx = tip.x + (dx / len) * 10.0f - this.font.width(names[i]) * 0.5f;
                final float ly = tip.y + (dy / len) * 10.0f - 4.0f;
                graphics.drawString(this.font, names[i], Math.round(lx), Math.round(ly), scaleAxisColor(i, hi), true);
            }
        }

        if (this.activeScaleAxis >= 0) {
            final Matrix4f mat = graphics.pose().last().pose();
            final VertexConsumer vc = graphics.bufferSource().getBuffer(RenderType.gui());
            drawHaloRing(vc, mat, (float) mouseX, (float) mouseY, 9.0f, WorldGizmo.COLOR_HALO);
            graphics.flush();

            if (!this.scaleReadout.isEmpty()) {
                final int rx = mouseX + 14;
                final int ry = mouseY - 12;
                final int rw = this.font.width(this.scaleReadout) + 8;
                graphics.fill(rx - 2, ry - 2, rx + rw, ry + 11, 0xCC10141C);
                graphics.drawString(this.font, this.scaleReadout, rx + 2, ry, 0xFFFFEE88, true);
            }
        }
    }

    private void beginScaleAxisDrag(final int axis, final double mouseX, final double mouseY) {
        final Vec3 origin = getWorldPos();
        final Vec3 axisVec = getLocalAxisVec(axis);
        final Vec3 camPos = ClientGizmoHook.getCameraPos();
        final Vec3 ray = ClientGizmoHook.unprojectCursorRay(mouseX, mouseY, this.width, this.height);

        this.activeScaleAxis = axis;
        this.hoveredScaleAxis = axis;
        this.scaleDragOrigin = origin;
        this.scaleDragAxis = axisVec;
        this.scaleDragStartParam = ray != null ? closestParamOnAxis(origin, axisVec, camPos, ray) : 0.0d;
        this.scaleDragStartSize = axis == 0 ? this.draft.sizeX()
                : (axis == 1 ? this.draft.sizeY() : this.draft.sizeZ());
        this.scaleReadout = formatScaleAxisReadout(axis, this.scaleDragStartSize);
        GizmoMovementFreeze.arm();
        this.setDragging(true);
    }

    private void updateScaleAxisDrag(final double mouseX, final double mouseY) {
        final Vec3 camPos = ClientGizmoHook.getCameraPos();
        final Vec3 ray = ClientGizmoHook.unprojectCursorRay(mouseX, mouseY, this.width, this.height);
        if (ray == null) {
            return;
        }
        final double fine = Screen.hasShiftDown() ? 0.25d : 1.0d;
        final double curParam = closestParamOnAxis(this.scaleDragOrigin, this.scaleDragAxis, camPos, ray);
        // Full volume dimension spans [-size/2, +size/2], so +1 bl handle pull expands total size by +2 bl
        double rawNext = this.scaleDragStartSize + (curParam - this.scaleDragStartParam) * 2.0d * fine;
        if (!Double.isFinite(rawNext)) {
            return;
        }
        if (Screen.hasControlDown()) {
            rawNext = Math.round(rawNext / SCALE_SNAP_STEP) * SCALE_SNAP_STEP;
        }
        final float nextSize = Mth.clamp((float) rawNext, FogEmitterConfig.MIN_SIZE, FogEmitterConfig.MAX_SIZE);
        final FogEmitterConfig.Builder b = this.draft.toBuilder();
        if (this.activeScaleAxis == 0) {
            b.sizeX(nextSize);
        } else if (this.activeScaleAxis == 1) {
            b.sizeY(nextSize);
        } else {
            b.sizeZ(nextSize);
        }
        this.draft = b.build();
        this.scaleReadout = formatScaleAxisReadout(this.activeScaleAxis, nextSize);
        pushLivePreview();
    }

    private void endScaleAxisDrag() {
        this.activeScaleAxis = -1;
        this.scaleReadout = "";
        GizmoMovementFreeze.release();
        this.setDragging(false);
    }

    private static String formatScaleAxisReadout(final int axis, final float value) {
        final String label = axis == 0 ? "Size X" : (axis == 1 ? "Size Y" : "Size Z");
        return String.format(Locale.ROOT, "%s: %.1f bl", label, value);
    }

    private static int scaleAxisColor(final int axis, final boolean hi) {
        return switch (axis) {
            case 0 -> hi ? WorldGizmo.COLOR_X_HOVER : WorldGizmo.COLOR_X;
            case 1 -> hi ? WorldGizmo.COLOR_Y_HOVER : WorldGizmo.COLOR_Y;
            default -> hi ? WorldGizmo.COLOR_Z_HOVER : WorldGizmo.COLOR_Z;
        };
    }

    // ------------------------------------------------------------------
    // Mouse & Keyboard Input
    // ------------------------------------------------------------------

    @Override
    public boolean mouseClicked(final double mouseX, final double mouseY, final int button) {
        if (super.mouseClicked(mouseX, mouseY, button)) {
            return true;
        }
        if (button == 1) {
            this.rmbLookActive = true;
            this.lastRmbX = mouseX;
            this.lastRmbY = mouseY;
            return true;
        }
        if (button == 0 && this.gizmo.getMode() == WorldGizmo.Mode.SCALE) {
            final int hitAxis = hitTestScaleAxis(mouseX, mouseY);
            if (hitAxis >= 0) {
                beginScaleAxisDrag(hitAxis, mouseX, mouseY);
                return true;
            }
        }
        if (this.gizmo.mouseClicked(mouseX, mouseY, button)) {
            captureDragBaseline();
            this.setDragging(true);
            return true;
        }
        return false;
    }

    private void captureDragBaseline() {
        this.dragStartOffsetX = this.draft.offsetX();
        this.dragStartOffsetY = this.draft.offsetY();
        this.dragStartOffsetZ = this.draft.offsetZ();
        this.dragStartYaw = this.draft.yawDeg();
        this.dragStartPitch = this.draft.pitchDeg();
        this.dragStartSizeX = this.draft.sizeX();
        this.dragStartSizeY = this.draft.sizeY();
        this.dragStartSizeZ = this.draft.sizeZ();
        this.rawMoveX = 0.0;
        this.rawMoveY = 0.0;
        this.rawMoveZ = 0.0;
        this.rawYawDelta = 0.0f;
        this.rawPitchDelta = 0.0f;
        this.rawScaleAccum = 0.0f;
    }

    @Override
    public boolean mouseDragged(final double mouseX, final double mouseY, final int button,
                                final double dragX, final double dragY) {
        if (button == 1 && this.rmbLookActive && this.minecraft != null && this.minecraft.player != null) {
            final double dx = mouseX - this.lastRmbX;
            final double dy = mouseY - this.lastRmbY;
            this.lastRmbX = mouseX;
            this.lastRmbY = mouseY;
            this.minecraft.player.turn(dx * 2.5d, dy * 2.5d);
            return true;
        }
        if (button == 0 && this.activeScaleAxis >= 0) {
            updateScaleAxisDrag(mouseX, mouseY);
            return true;
        }
        if (this.gizmo.isDragging() && this.gizmo.mouseDragged(mouseX, mouseY, button, dragX, dragY)) {
            return true;
        }
        return super.mouseDragged(mouseX, mouseY, button, dragX, dragY);
    }

    @Override
    public boolean mouseReleased(final double mouseX, final double mouseY, final int button) {
        if (button == 1 && this.rmbLookActive) {
            this.rmbLookActive = false;
            return true;
        }
        if (button == 0 && this.activeScaleAxis >= 0) {
            endScaleAxisDrag();
            return true;
        }
        if (this.gizmo.mouseReleased(mouseX, mouseY, button)) {
            this.setDragging(false);
            return true;
        }
        return super.mouseReleased(mouseX, mouseY, button);
    }

    @Override
    public boolean keyPressed(final int keyCode, final int scanCode, final int modifiers) {
        if (keyCode == InputConstants.KEY_1 || keyCode == InputConstants.KEY_G) {
            setMode(WorldGizmo.Mode.MOVE);
            return true;
        }
        if (keyCode == InputConstants.KEY_2 || keyCode == InputConstants.KEY_R) {
            setMode(WorldGizmo.Mode.ROTATE);
            return true;
        }
        if (keyCode == InputConstants.KEY_3) {
            setMode(WorldGizmo.Mode.SCALE);
            return true;
        }
        if (keyCode == InputConstants.KEY_S && !this.rmbLookActive && !hasControlDown()) {
            setMode(WorldGizmo.Mode.SCALE);
            return true;
        }
        if (keyCode == InputConstants.KEY_SPACE) {
            // Prevent Space (fly up) from re-triggering a focused button
            this.setFocused(null);
            return true;
        }
        return super.keyPressed(keyCode, scanCode, modifiers);
    }

    // ------------------------------------------------------------------
    // WorldGizmo.Target Implementation
    // ------------------------------------------------------------------

    @Override
    public Vec3 getWorldPos() {
        return new Vec3(
                this.pos.getX() + 0.5d + this.draft.offsetX(),
                this.pos.getY() + 0.5d + this.draft.offsetY(),
                this.pos.getZ() + 0.5d + this.draft.offsetZ()
        );
    }

    @Override
    public float getYaw() {
        return this.draft.yawDeg();
    }

    @Override
    public float getPitch() {
        return this.draft.pitchDeg();
    }

    @Override
    public float getRoll() {
        return 0.0f;
    }

    @Override
    public boolean showRollRing() {
        return false;
    }

    @Override
    public float getScale() {
        return (this.draft.sizeX() + this.draft.sizeY() + this.draft.sizeZ()) / 3.0f;
    }

    @Override
    public String getScaleLabel() {
        return String.format(Locale.ROOT, "%.1fx%.1fx%.1f",
                this.draft.sizeX(), this.draft.sizeY(), this.draft.sizeZ());
    }

    @Override
    @Nullable
    public Vec3 getAimDirection() {
        if (this.draft.shape() != FogEmitterConfig.SHAPE_LIGHT_SHAFT) {
            return null;
        }
        final float yawRad = this.draft.yawDeg() * Mth.DEG_TO_RAD;
        final float pitchRad = this.draft.pitchDeg() * Mth.DEG_TO_RAD;
        // Light shaft beam shines along local -Y (from +hy down to -hy)
        ClientFogEmitterManager.localToWorld(0.0f, -1.0f, 0.0f, yawRad, pitchRad, this.axisScratch);
        return new Vec3(this.axisScratch[0], this.axisScratch[1], this.axisScratch[2]);
    }

    @Override
    public void applyAimDirection(final Vec3 worldDir) {
        if (worldDir == null || worldDir.lengthSqr() < 1.0e-6) {
            return;
        }
        final Vec3 d = worldDir.normalize();
        // Exact inverse of localToWorld(0, -1, 0, yawRad, pitchRad) = (-sin(p)*sin(y), -cos(p), -sin(p)*cos(y))
        final float negY = (float) Mth.clamp(-d.y, 0.0d, 1.0d);
        float nextPitch = (float) Math.toDegrees(Math.acos(negY));
        float nextYaw = (d.x * d.x + d.z * d.z) > 1.0e-6
                ? (float) Math.toDegrees(Math.atan2(-d.x, -d.z))
                : this.draft.yawDeg();
        if (Screen.hasControlDown()) {
            nextYaw = Mth.wrapDegrees(snap(nextYaw, ROTATE_SNAP_STEP));
            nextPitch = Mth.clamp(snap(nextPitch, ROTATE_SNAP_STEP),
                    FogEmitterConfig.MIN_PITCH, FogEmitterConfig.MAX_PITCH);
        } else {
            nextYaw = Mth.wrapDegrees(nextYaw);
            nextPitch = Mth.clamp(nextPitch, FogEmitterConfig.MIN_PITCH, FogEmitterConfig.MAX_PITCH);
        }
        this.draft = this.draft.toBuilder()
                .yawDeg(nextYaw)
                .pitchDeg(nextPitch)
                .build();
        pushLivePreview();
    }

    @Override
    public void applyMoveDelta(final Vec3 worldDelta) {
        if (worldDelta == null
                || !Double.isFinite(worldDelta.x)
                || !Double.isFinite(worldDelta.y)
                || !Double.isFinite(worldDelta.z)) {
            return;
        }
        this.rawMoveX += worldDelta.x;
        this.rawMoveY += worldDelta.y;
        this.rawMoveZ += worldDelta.z;
        float nextX = (float) (this.dragStartOffsetX + this.rawMoveX);
        float nextY = (float) (this.dragStartOffsetY + this.rawMoveY);
        float nextZ = (float) (this.dragStartOffsetZ + this.rawMoveZ);
        if (Screen.hasControlDown()) {
            nextX = snap(nextX, MOVE_SNAP_STEP);
            nextY = snap(nextY, MOVE_SNAP_STEP);
            nextZ = snap(nextZ, MOVE_SNAP_STEP);
        }
        this.draft = this.draft.toBuilder()
                .offsetX(Mth.clamp(nextX, FogEmitterConfig.MIN_OFFSET, FogEmitterConfig.MAX_OFFSET))
                .offsetY(Mth.clamp(nextY, FogEmitterConfig.MIN_OFFSET, FogEmitterConfig.MAX_OFFSET))
                .offsetZ(Mth.clamp(nextZ, FogEmitterConfig.MIN_OFFSET, FogEmitterConfig.MAX_OFFSET))
                .build();
        pushLivePreview();
    }

    @Override
    public void applyRotateDelta(final float dYaw, final float dPitch, final float dRoll) {
        if (!Float.isFinite(dYaw) || !Float.isFinite(dPitch)) {
            return;
        }
        this.rawYawDelta += dYaw;
        this.rawPitchDelta += dPitch;
        float nextYaw = Mth.wrapDegrees(this.dragStartYaw + this.rawYawDelta);
        float nextPitch = Mth.clamp(this.dragStartPitch + this.rawPitchDelta,
                FogEmitterConfig.MIN_PITCH, FogEmitterConfig.MAX_PITCH);
        if (Screen.hasControlDown()) {
            nextYaw = Mth.wrapDegrees(snap(nextYaw, ROTATE_SNAP_STEP));
            nextPitch = Mth.clamp(snap(nextPitch, ROTATE_SNAP_STEP),
                    FogEmitterConfig.MIN_PITCH, FogEmitterConfig.MAX_PITCH);
        }
        this.draft = this.draft.toBuilder()
                .yawDeg(nextYaw)
                .pitchDeg(nextPitch)
                .build();
        pushLivePreview();
    }

    @Override
    public void applyScaleDelta(final float dScale) {
        if (!Float.isFinite(dScale)) {
            return;
        }
        this.rawScaleAccum += dScale;
        final float factor = Math.max(0.05f, 1.0f + this.rawScaleAccum * 0.5f);
        float nx = this.dragStartSizeX * factor;
        float ny = this.dragStartSizeY * factor;
        float nz = this.dragStartSizeZ * factor;
        if (Screen.hasControlDown()) {
            nx = snap(nx, SCALE_SNAP_STEP);
            ny = snap(ny, SCALE_SNAP_STEP);
            nz = snap(nz, SCALE_SNAP_STEP);
        }
        this.draft = this.draft.toBuilder()
                .sizeX(Mth.clamp(nx, FogEmitterConfig.MIN_SIZE, FogEmitterConfig.MAX_SIZE))
                .sizeY(Mth.clamp(ny, FogEmitterConfig.MIN_SIZE, FogEmitterConfig.MAX_SIZE))
                .sizeZ(Mth.clamp(nz, FogEmitterConfig.MIN_SIZE, FogEmitterConfig.MAX_SIZE))
                .build();
        pushLivePreview();
    }

    @Override
    public void onDragCommit() {
        // Live preview stays active until the user clicks Save & Apply (or cancels with Close/ESC).
        pushLivePreview();
    }

    // ------------------------------------------------------------------
    // Native WASD + Space + Shift Flight & Active 3D Wireframe Events
    // ------------------------------------------------------------------

    @SubscribeEvent
    public static void onMovementInput(final MovementInputUpdateEvent event) {
        if (GizmoMovementFreeze.isFrozen()) {
            return;
        }
        final Minecraft mc = Minecraft.getInstance();
        if (!(mc.screen instanceof FogEmitterGizmoScreen)
                || !mc.isWindowActive()
                || Screen.hasControlDown()) {
            return;
        }
        final long win = mc.getWindow().getWindow();
        final boolean up = isMappingDown(win, mc.options.keyUp);
        final boolean down = isMappingDown(win, mc.options.keyDown);
        final boolean left = isMappingDown(win, mc.options.keyLeft);
        final boolean right = isMappingDown(win, mc.options.keyRight);
        final boolean jump = isMappingDown(win, mc.options.keyJump);
        final boolean shift = isMappingDown(win, mc.options.keyShift);
        event.getInput().up = up;
        event.getInput().down = down;
        event.getInput().left = left;
        event.getInput().right = right;
        event.getInput().jumping = jump;
        event.getInput().shiftKeyDown = shift;
        event.getInput().forwardImpulse = (up ? 1.0f : 0.0f) - (down ? 1.0f : 0.0f);
        event.getInput().leftImpulse = (left ? 1.0f : 0.0f) - (right ? 1.0f : 0.0f);
        if (shift && mc.player != null && !mc.player.getAbilities().flying) {
            event.getInput().forwardImpulse *= 0.3f;
            event.getInput().leftImpulse *= 0.3f;
        }
    }

    private static boolean isMappingDown(final long window, final KeyMapping mapping) {
        final InputConstants.Key key = mapping.getKey();
        final int code = key.getValue();
        if (code < 0) {
            return false;
        }
        if (key.getType() == InputConstants.Type.KEYSYM) {
            return InputConstants.isKeyDown(window, code);
        }
        if (key.getType() == InputConstants.Type.MOUSE) {
            return GLFW.glfwGetMouseButton(window, code) == GLFW.GLFW_PRESS;
        }
        return false;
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
        if (mc == null || mc.level == null || !(mc.screen instanceof FogEmitterGizmoScreen screen)) {
            return;
        }
        if (!EditorPermissions.canUseEditor(mc.player)) {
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

        drawActiveWireframe(vc, mat, nMat, screen.pos, screen.draft, camPos);

        poseStack.popPose();
        buffers.endBatch(RenderType.lines());
    }

    private static void drawActiveWireframe(
            final VertexConsumer vc, final Matrix4f mat, final Matrix3f nMat,
            final BlockPos pos, final FogEmitterConfig cfg, final Vec3 camPos
    ) {
        final float ax = (float) (pos.getX() + 0.5d - camPos.x);
        final float ay = (float) (pos.getY() + 0.5d - camPos.y);
        final float az = (float) (pos.getZ() + 0.5d - camPos.z);
        final float cx = ax + cfg.offsetX();
        final float cy = ay + cfg.offsetY();
        final float cz = az + cfg.offsetZ();

        final float r = cfg.enabled() ? 1.00f : 0.90f;
        final float g = cfg.enabled() ? 0.88f : 0.28f;
        final float b = cfg.enabled() ? 0.30f : 0.28f;
        final float a = 0.98f;

        // Anchor block mini-cube + offset connector line
        drawAxisBox(vc, mat, nMat, ax, ay, az, 0.25f, 1.0f, 0.92f, 0.35f, 0.95f);
        final float offSq = cfg.offsetX() * cfg.offsetX() + cfg.offsetY() * cfg.offsetY() + cfg.offsetZ() * cfg.offsetZ();
        if (offSq > 0.04f) {
            wireLine(vc, mat, nMat, ax, ay, az, cx, cy, cz, 0.85f, 0.85f, 0.95f, 0.55f);
        }

        final float hx = cfg.sizeX() * 0.5f;
        final float hy = cfg.sizeY() * 0.5f;
        final float hz = cfg.sizeZ() * 0.5f;
        final float yawRad = cfg.yawDeg() * Mth.DEG_TO_RAD;
        final float pitchRad = cfg.pitchDeg() * Mth.DEG_TO_RAD;

        switch (cfg.shape()) {
            case FogEmitterConfig.SHAPE_ELLIPSOID -> drawEllipsoidWire(vc, mat, nMat, cx, cy, cz, hx, hy, hz, yawRad, pitchRad, r, g, b, a);
            case FogEmitterConfig.SHAPE_CYLINDER -> drawCylinderWire(vc, mat, nMat, cx, cy, cz, hx, hy, hz, yawRad, pitchRad, 1.0f, 1.0f, 8, r, g, b, a);
            case FogEmitterConfig.SHAPE_LIGHT_SHAFT -> {
                drawCylinderWire(vc, mat, nMat, cx, cy, cz, hx, hy, hz, yawRad, pitchRad, 0.72f, 1.0f, 6, r, g, b, a);
                drawBeamArrow(vc, mat, nMat, cx, cy, cz, Math.min(hx, hz), hy, yawRad, pitchRad, 1.0f, 0.94f, 0.55f, 0.95f);
            }
            default -> drawOrientedBoxWire(vc, mat, nMat, cx, cy, cz, hx, hy, hz, yawRad, pitchRad, r, g, b, a);
        }

        if (cfg.shape() != FogEmitterConfig.SHAPE_LIGHT_SHAFT) {
            final float arrowLen = Mth.clamp(Math.min(hx, hz) * 0.75f, 0.65f, 3.0f);
            ClientFogEmitterManager.localToWorld(0.0f, 0.0f, arrowLen, yawRad, pitchRad, WIRE_P0);
            final float tx = cx + WIRE_P0[0];
            final float ty = cy + WIRE_P0[1];
            final float tz = cz + WIRE_P0[2];
            wireLine(vc, mat, nMat, cx, cy, cz, tx, ty, tz, 0.35f, 0.95f, 1.0f, 0.90f);
            ClientFogEmitterManager.localToWorld(arrowLen * 0.22f, 0.0f, arrowLen * 0.72f, yawRad, pitchRad, WIRE_P1);
            wireLine(vc, mat, nMat, tx, ty, tz, cx + WIRE_P1[0], cy + WIRE_P1[1], cz + WIRE_P1[2], 0.35f, 0.95f, 1.0f, 0.90f);
            ClientFogEmitterManager.localToWorld(-arrowLen * 0.22f, 0.0f, arrowLen * 0.72f, yawRad, pitchRad, WIRE_P1);
            wireLine(vc, mat, nMat, tx, ty, tz, cx + WIRE_P1[0], cy + WIRE_P1[1], cz + WIRE_P1[2], 0.35f, 0.95f, 1.0f, 0.90f);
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
                    ClientFogEmitterManager.localToWorld(sx * hx, sy * hy, sz * hz, yawRad, pitchRad, WIRE_P0);
                    WIRE_CX[idx] = cx + WIRE_P0[0];
                    WIRE_CY[idx] = cy + WIRE_P0[1];
                    WIRE_CZ[idx] = cz + WIRE_P0[2];
                    idx++;
                }
            }
        }
        wireEdge(vc, mat, nMat, 0, 1, r, g, b, a);
        wireEdge(vc, mat, nMat, 1, 3, r, g, b, a);
        wireEdge(vc, mat, nMat, 3, 2, r, g, b, a);
        wireEdge(vc, mat, nMat, 2, 0, r, g, b, a);
        wireEdge(vc, mat, nMat, 4, 5, r, g, b, a);
        wireEdge(vc, mat, nMat, 5, 7, r, g, b, a);
        wireEdge(vc, mat, nMat, 7, 6, r, g, b, a);
        wireEdge(vc, mat, nMat, 6, 4, r, g, b, a);
        wireEdge(vc, mat, nMat, 0, 4, r, g, b, a);
        wireEdge(vc, mat, nMat, 1, 5, r, g, b, a);
        wireEdge(vc, mat, nMat, 2, 6, r, g, b, a);
        wireEdge(vc, mat, nMat, 3, 7, r, g, b, a);
    }

    private static void wireEdge(
            final VertexConsumer vc, final Matrix4f mat, final Matrix3f nMat,
            final int i0, final int i1,
            final float r, final float g, final float b, final float a
    ) {
        wireLine(vc, mat, nMat,
                WIRE_CX[i0], WIRE_CY[i0], WIRE_CZ[i0],
                WIRE_CX[i1], WIRE_CY[i1], WIRE_CZ[i1],
                r, g, b, a);
    }

    private static void drawEllipsoidWire(
            final VertexConsumer vc, final Matrix4f mat, final Matrix3f nMat,
            final float cx, final float cy, final float cz,
            final float hx, final float hy, final float hz,
            final float yawRad, final float pitchRad,
            final float r, final float g, final float b, final float a
    ) {
        for (int i = 0; i < WIRE_RING_SEGMENTS; i++) {
            final float a0 = (Mth.TWO_PI * i) / WIRE_RING_SEGMENTS;
            final float a1 = (Mth.TWO_PI * (i + 1)) / WIRE_RING_SEGMENTS;
            final float c0 = Mth.cos(a0), s0 = Mth.sin(a0);
            final float c1 = Mth.cos(a1), s1 = Mth.sin(a1);
            drawLocalSegment(vc, mat, nMat, cx, cy, cz, c0 * hx, 0.0f, s0 * hz, c1 * hx, 0.0f, s1 * hz, yawRad, pitchRad, r, g, b, a);
            drawLocalSegment(vc, mat, nMat, cx, cy, cz, c0 * hx, s0 * hy, 0.0f, c1 * hx, s1 * hy, 0.0f, yawRad, pitchRad, r, g, b, a);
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
        for (int i = 0; i < WIRE_RING_SEGMENTS; i++) {
            final float a0 = (Mth.TWO_PI * i) / WIRE_RING_SEGMENTS;
            final float a1 = (Mth.TWO_PI * (i + 1)) / WIRE_RING_SEGMENTS;
            final float c0 = Mth.cos(a0), s0 = Mth.sin(a0);
            final float c1 = Mth.cos(a1), s1 = Mth.sin(a1);
            drawLocalSegment(vc, mat, nMat, cx, cy, cz,
                    c0 * hx * topScale, hy, s0 * hz * topScale,
                    c1 * hx * topScale, hy, s1 * hz * topScale,
                    yawRad, pitchRad, r, g, b, a);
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
        ClientFogEmitterManager.localToWorld(x0, y0, z0, yawRad, pitchRad, WIRE_P0);
        ClientFogEmitterManager.localToWorld(x1, y1, z1, yawRad, pitchRad, WIRE_P1);
        wireLine(vc, mat, nMat,
                cx + WIRE_P0[0], cy + WIRE_P0[1], cz + WIRE_P0[2],
                cx + WIRE_P1[0], cy + WIRE_P1[1], cz + WIRE_P1[2],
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
        wireLine(vc, mat, nMat, x0, y0, z0, x1, y0, z0, r, g, b, a);
        wireLine(vc, mat, nMat, x1, y0, z0, x1, y0, z1, r, g, b, a);
        wireLine(vc, mat, nMat, x1, y0, z1, x0, y0, z1, r, g, b, a);
        wireLine(vc, mat, nMat, x0, y0, z1, x0, y0, z0, r, g, b, a);
        wireLine(vc, mat, nMat, x0, y1, z0, x1, y1, z0, r, g, b, a);
        wireLine(vc, mat, nMat, x1, y1, z0, x1, y1, z1, r, g, b, a);
        wireLine(vc, mat, nMat, x1, y1, z1, x0, y1, z1, r, g, b, a);
        wireLine(vc, mat, nMat, x0, y1, z1, x0, y1, z0, r, g, b, a);
        wireLine(vc, mat, nMat, x0, y0, z0, x0, y1, z0, r, g, b, a);
        wireLine(vc, mat, nMat, x1, y0, z0, x1, y1, z0, r, g, b, a);
        wireLine(vc, mat, nMat, x1, y0, z1, x1, y1, z1, r, g, b, a);
        wireLine(vc, mat, nMat, x0, y0, z1, x0, y1, z1, r, g, b, a);
    }

    private static void wireLine(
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
    // Math & 2D Vector Drawing Helpers (Concrete JOML Only)
    // ------------------------------------------------------------------

    private static float snap(final float value, final float step) {
        return Math.round(value / step) * step;
    }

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
}
