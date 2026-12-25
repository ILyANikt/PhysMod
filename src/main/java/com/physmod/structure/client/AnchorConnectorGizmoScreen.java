package com.physmod.structure.client;

import com.mojang.blaze3d.platform.InputConstants;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.physmod.client.gizmo.ClientGizmoHook;
import com.physmod.client.gizmo.GizmoMovementFreeze;
import com.physmod.client.gizmo.WorldGizmo;
import com.physmod.structure.AnchorRole;
import com.physmod.structure.StructureAnchorBlockEntity;
import com.physmod.structure.StructureAnchorBlockEntity.Connector;
import com.physmod.structure.network.C2SAnchorEditPacket;
import com.physmod.structure.network.StructureNetwork;
import com.physmod.util.EditorPermissions;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.chat.Component;
import net.minecraft.util.Mth;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;
import org.joml.Vector3f;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Full-viewport transparent 3D Move-gizmo overlay for a single anchor {@link Connector}
 * (mapgen 13.1 playtest). Reuses the shared {@link WorldGizmo} exactly like
 * {@code LightGizmoScreen}: XYZ axis arrows + camera-facing free-move plane square, analytical
 * 3D ray dragging, {@code Ctrl} snap (0.5 blocks), {@code Shift} fine precision (0.25x),
 * RMB free-look and {@link GizmoMovementFreeze} while a handle is held.
 *
 * <p>The gizmo origin is the connector's live world position (anchor block center + relOffset).
 * Drag deltas mutate the anchor-relative offset directly — the anchor cannot rotate while the
 * editor is open, so world-space delta == relative delta. The overlay additionally draws the
 * connector's direction arrow (lime ROLLABLE / orange ALIGNED) and a type/zone label.
 *
 * <p><b>Persistence:</b> drag release is preview-only (no per-release packet spam). Save sends
 * the FULL editor draft snapshot through the existing validated {@link C2SAnchorEditPacket}
 * (server re-checks Creative / range / caps / mayInteract and sanitizes every connector) and
 * returns to the editor; Cancel / Esc / G discards the offset change and returns with the
 * original connector. Strict Creative-only gating mirrors the other gizmo screens.
 */
public class AnchorConnectorGizmoScreen extends Screen implements WorldGizmo.Target {

    private final BlockPos pos;
    private final int index;
    private final AnchorRole role;
    private final com.physmod.mapgen.model.TemplateRole templateRole;
    private final List<AABB> boxes;
    /** Working copies of the editor draft connectors; the entry at {@link #index} is the live draft. */
    private final List<Connector> connectors;
    private final String name;
    private final String zone;
    /** L-6 (v0.1.49 audit): capture-id draft carried through the round-trip so a typed id survives. */
    private final String draftCaptureId;
    private final boolean zoneTouched;
    private final boolean landmarkRegistered;
    private final String registeredLandmarkName;
    private final String activeMapId;
    private final int savedFacing;
    private final Connector draft;
    private final Connector original;
    private final WorldGizmo gizmo;

    private boolean dirty = false;
    private boolean navigating = false;
    private boolean rmbLookActive = false;
    private double lastRmbX = 0.0;
    private double lastRmbY = 0.0;

    public AnchorConnectorGizmoScreen(final AnchorEditorScreen parent, final int index) {
        super(Component.translatable("gui.frontmine.anchor.gizmo.title"));
        this.pos = parent.anchorPos();
        this.index = index;
        this.role = parent.draftRole();
        this.templateRole = parent.draftTemplateRole();
        this.boxes = new ArrayList<>(parent.draftBoxes());
        this.connectors = new ArrayList<>();
        for (final Connector c : parent.draftConnectors()) {
            this.connectors.add(c.copy());
        }
        this.name = parent.draftName();
        this.zone = parent.draftZone();
        this.draftCaptureId = parent.draftCaptureId();
        this.zoneTouched = parent.zoneTouched();
        this.landmarkRegistered = parent.landmarkRegistered();
        this.registeredLandmarkName = parent.registeredLandmarkName();
        this.activeMapId = parent.activeMapId();
        this.savedFacing = parent.savedFacing();
        this.draft = this.connectors.get(index);
        this.original = this.draft.copy();
        this.gizmo = new WorldGizmo(this);
        this.gizmo.setMode(WorldGizmo.Mode.MOVE);
    }

    @Override
    public boolean isPauseScreen() {
        return false;
    }

    @Override
    protected void init() {
        if (this.minecraft == null) {
            return;
        }
        if (!EditorPermissions.canUseEditor(this.minecraft.player)
                || this.index < 0 || this.index >= this.connectors.size()) {
            this.minecraft.setScreen(null);
            return;
        }
        final int btnH = 18;
        final int wSave = 110;
        final int wCancel = 60;
        final int gap = 6;
        final int totalW = wSave + wCancel + gap;
        int x = (this.width - totalW) / 2;
        final int y = 8;
        final Button saveBtn = Button.builder(Component.translatable("gui.frontmine.anchor.gizmo.save"),
                b -> saveAndReturn()).bounds(x, y, wSave, btnH).build();
        x += wSave + gap;
        final Button cancelBtn = Button.builder(Component.translatable("gui.frontmine.anchor.gizmo.cancel"),
                b -> returnToEditor(false)).bounds(x, y, wCancel, btnH).build();
        this.addRenderableWidget(saveBtn);
        this.addRenderableWidget(cancelBtn);
    }

    @Override
    public void tick() {
        super.tick();
        if (this.minecraft != null && !EditorPermissions.canUseEditor(this.minecraft.player)) {
            this.navigating = true;
            GizmoMovementFreeze.release();
            this.minecraft.setScreen(null);
        }
    }

    /** Esc = Cancel: discard the offset change and return to the editor. */
    @Override
    public void onClose() {
        this.returnToEditor(false);
    }

    @Override
    public void removed() {
        GizmoMovementFreeze.release();
        super.removed();
    }

    private void saveAndReturn() {
        if (this.dirty && this.minecraft != null && EditorPermissions.canUseEditor(this.minecraft.player)) {
            // Full draft snapshot via the existing validated packet — index-consistent with the
            // editor list, server-side Creative/range/caps/mayInteract + per-connector sanitize.
            StructureNetwork.sendToServer(new C2SAnchorEditPacket(
                    this.pos, this.role.id(), this.boxes, this.connectors, this.name, this.zone,
                    this.templateRole.serialName()));
        }
        this.returnToEditor(true);
    }

    /** Rebuilds the editor from the carried-over draft; {@code applyEdit=false} restores the pre-gizmo offset. */
    private void returnToEditor(final boolean applyEdit) {
        if (this.navigating || this.minecraft == null) {
            return;
        }
        this.navigating = true;
        GizmoMovementFreeze.release();
        final List<Connector> list = new ArrayList<>(this.connectors.size());
        for (final Connector c : this.connectors) {
            list.add(c.copy());
        }
        if (!applyEdit && this.index >= 0 && this.index < list.size()) {
            list.set(this.index, this.original.copy());
        }
        final AnchorEditorScreen editor = new AnchorEditorScreen(
                this.pos, this.role, this.boxes, list, this.name, this.zone, this.templateRole,
                this.landmarkRegistered, this.registeredLandmarkName, this.activeMapId, this.savedFacing);
        editor.carryZoneDraft(this.zone, this.zoneTouched);
        editor.carryCaptureDraft(this.draftCaptureId);
        editor.selectConnector(this.index);
        this.minecraft.setScreen(editor);
    }

    // ------------------------------------------------------------------
    // Rendering (transparent over the live world — NO renderBackground)
    // ------------------------------------------------------------------

    @Override
    public void render(final GuiGraphics graphics, final int mouseX, final int mouseY, final float partialTick) {
        this.gizmo.render(graphics, this.width, this.height, mouseX, mouseY);
        this.renderConnectorOverlay(graphics);

        final Component hint = Component.translatable("gui.frontmine.anchor.gizmo.hint");
        final int barW = Math.min(this.width - 12, Math.max(300, this.font.width(hint) + 16));
        final int barL = (this.width - barW) / 2;
        graphics.fill(barL, 4, barL + barW, 44, 0xB8181818);
        graphics.fill(barL, 4, barL + barW, 5, 0xFF6A6A6A);
        graphics.fill(barL, 43, barL + barW, 44, 0xFF6A6A6A);

        super.render(graphics, mouseX, mouseY, partialTick);

        graphics.drawCenteredString(this.font, hint, this.width / 2, 31, 0xFFCCCCCC);

        // Bottom telemetry: connector identity + live relative offset.
        final Connector c = this.draft;
        final Direction dir = Direction.from3DDataValue(Mth.clamp(c.direction, 0, 5));
        final String joint = c.joint == StructureAnchorBlockEntity.JOINT_ALIGNED ? "ALIGNED" : "ROLLABLE";
        final String tagPart = c.tag == null || c.tag.isEmpty() ? "" : " | tag=" + c.tag;
        final String telemetry = String.format(Locale.ROOT, "#%d %s [%s] %s -> %s%s | XYZ (%.2f, %.2f, %.2f) | %s | tpl=%s",
                this.index,
                c.connectorType.isEmpty() ? Connector.DEFAULT_TYPE : c.connectorType,
                c.zoneGroup.isEmpty() ? "-" : c.zoneGroup,
                joint,
                c.targetRef == null || c.targetRef.isEmpty() ? "-" : c.targetRef,
                tagPart,
                c.relOffsetX, c.relOffsetY, c.relOffsetZ,
                dir.getName().toUpperCase(Locale.ROOT),
                this.templateRole.serialName());
        final int tw = this.font.width(telemetry) + 12;
        final int tl = (this.width - tw) / 2;
        final int ty = this.height - 20;
        graphics.fill(tl, ty - 3, tl + tw, ty + 11, 0xA8181818);
        graphics.drawCenteredString(this.font, telemetry, this.width / 2, ty, 0xFFE0E0E0);
    }

    /** Connector direction arrow (joint-colored) + type/zone label anchored at the live gizmo origin. */
    private void renderConnectorOverlay(final GuiGraphics graphics) {
        final Vec3 origin = this.getWorldPos();
        final Vector3f o = ClientGizmoHook.project(origin, this.width, this.height);
        if (o == null) {
            return;
        }
        final Connector c = this.draft;
        final Direction dir = Direction.from3DDataValue(Mth.clamp(c.direction, 0, 5));
        final Vec3 normal = new Vec3(dir.getStepX(), dir.getStepY(), dir.getStepZ());
        final Vector3f tip = ClientGizmoHook.project(origin.add(normal.scale(0.9d)), this.width, this.height);
        final boolean aligned = c.joint == StructureAnchorBlockEntity.JOINT_ALIGNED;
        final int color = aligned ? 0xFFFF9933 : 0xFF66FF66;

        final Matrix4f mat = graphics.pose().last().pose();
        final VertexConsumer vc = graphics.bufferSource().getBuffer(RenderType.gui());
        if (tip != null) {
            drawGuiLine(vc, mat, o.x, o.y, tip.x, tip.y, 2.0f, color);
            final float dx = tip.x - o.x;
            final float dy = tip.y - o.y;
            final float len = Mth.sqrt(dx * dx + dy * dy);
            if (len > 4.0f) {
                final float ux = dx / len;
                final float uy = dy / len;
                final float bx = tip.x - ux * 7.0f;
                final float by = tip.y - uy * 7.0f;
                drawGuiLine(vc, mat, tip.x, tip.y, bx - uy * 3.5f, by + ux * 3.5f, 1.6f, color);
                drawGuiLine(vc, mat, tip.x, tip.y, bx + uy * 3.5f, by - ux * 3.5f, 1.6f, color);
            }
        }
        graphics.flush();

        if (tip != null) {
            graphics.drawString(this.font, dir.getName().toUpperCase(Locale.ROOT),
                    Math.round(tip.x) + 6, Math.round(tip.y) - 4, color, true);
        }
        final String label = "#" + this.index + " type=" + (c.connectorType.isEmpty() ? Connector.DEFAULT_TYPE : c.connectorType)
                + " [" + (c.zoneGroup.isEmpty() ? "-" : c.zoneGroup) + "]";
        final int lw = this.font.width(label) + 8;
        final int lx = Math.round(o.x) - lw / 2;
        final int ly = Math.round(o.y) - 26;
        graphics.fill(lx, ly, lx + lw, ly + 13, 0xCC10141C);
        graphics.drawString(this.font, label, lx + 4, ly + 3, 0xFFFFEE88, true);
    }

    // ------------------------------------------------------------------
    // Mouse input (LightGizmoScreen pattern: buttons first, RMB look, gizmo drag)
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
        if (this.gizmo.mouseClicked(mouseX, mouseY, button)) {
            this.setDragging(true);
            return true;
        }
        return false;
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
        if (this.gizmo.mouseReleased(mouseX, mouseY, button)) {
            this.setDragging(false);
            return true;
        }
        return super.mouseReleased(mouseX, mouseY, button);
    }

    @Override
    public boolean keyPressed(final int keyCode, final int scanCode, final int modifiers) {
        if (keyCode == InputConstants.KEY_G) {
            this.returnToEditor(false); // G toggles back to the editor (cancel semantics)
            return true;
        }
        if ((keyCode == org.lwjgl.glfw.GLFW.GLFW_KEY_ENTER || keyCode == org.lwjgl.glfw.GLFW.GLFW_KEY_KP_ENTER)
                && !(this.getFocused() instanceof Button)) {
            this.saveAndReturn();
            return true;
        }
        return super.keyPressed(keyCode, scanCode, modifiers);
    }

    // ------------------------------------------------------------------
    // WorldGizmo.Target — Move-only connector offset editing
    // ------------------------------------------------------------------

    @Override
    public Vec3 getWorldPos() {
        return Vec3.atCenterOf(this.pos).add(this.draft.relOffsetX, this.draft.relOffsetY, this.draft.relOffsetZ);
    }

    @Override
    public float getYaw() {
        return 0.0f;
    }

    @Override
    public float getPitch() {
        return 0.0f;
    }

    @Override
    public float getRoll() {
        return 0.0f;
    }

    @Override
    public float getScale() {
        return 1.0f;
    }

    @Override
    public void applyMoveDelta(final Vec3 worldDelta) {
        if (worldDelta == null || !Double.isFinite(worldDelta.x)
                || !Double.isFinite(worldDelta.y) || !Double.isFinite(worldDelta.z)) {
            return;
        }
        // Anchor-relative offset: the anchor cannot rotate while editing, so world delta == rel delta.
        final double max = StructureAnchorBlockEntity.MAX_CONNECTOR_OFFSET;
        this.draft.relOffsetX = Mth.clamp(this.draft.relOffsetX + worldDelta.x, -max, max);
        this.draft.relOffsetY = Mth.clamp(this.draft.relOffsetY + worldDelta.y, -max, max);
        this.draft.relOffsetZ = Mth.clamp(this.draft.relOffsetZ + worldDelta.z, -max, max);
        this.dirty = true;
    }

    @Override
    public void applyRotateDelta(final float dYaw, final float dPitch, final float dRoll) {
        // Move-only gizmo: rotation is handled by the editor's direction cycle / paste transform.
    }

    @Override
    public void applyScaleDelta(final float dScale) {
        // Move-only gizmo: connectors have no scale.
    }

    @Override
    public void onDragCommit() {
        // Preview-only on release; the explicit Save button persists via C2SAnchorEditPacket.
    }

    // ------------------------------------------------------------------
    // Public accessors for the in-world x-ray renderer (focus highlight)
    // ------------------------------------------------------------------

    public BlockPos anchorPos() {
        return this.pos;
    }

    public int connectorIndex() {
        return this.index;
    }

    /** Live (possibly unsaved) connector world position so the x-ray arrow follows the drag. */
    public Vec3 liveConnectorWorldPos() {
        return this.getWorldPos();
    }

    // ------------------------------------------------------------------
    // Winding-safe GUI line primitives (same NDC rule as WorldGizmo.emitQuad)
    // ------------------------------------------------------------------

    private static void drawGuiLine(final VertexConsumer vc, final Matrix4f mat,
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
        emitGuiQuad(vc, mat,
                x0 - nx, y0 - ny,
                x0 + nx, y0 + ny,
                x1 + nx, y1 + ny,
                x1 - nx, y1 - ny,
                argb);
    }

    private static void emitGuiQuad(final VertexConsumer vc, final Matrix4f mat,
                                    final float x0, final float y0,
                                    final float x1, final float y1,
                                    final float x2, final float y2,
                                    final float x3, final float y3,
                                    final int argb) {
        final int a = (argb >>> 24) & 0xFF;
        final int r = (argb >>> 16) & 0xFF;
        final int g = (argb >>> 8) & 0xFF;
        final int b = argb & 0xFF;
        // Front-face CCW in NDC (cross <= 0 in Y-down GUI space) so RenderType.gui() culling
        // can never hide the arrow (MC 1.20.1 gui() winding rule).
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
