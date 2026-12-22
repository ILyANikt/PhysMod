package com.physmod.lights.client.gui;

import com.mojang.blaze3d.platform.InputConstants;
import com.physmod.client.gizmo.GizmoMovementFreeze;
import com.physmod.client.gizmo.WorldGizmo;
import com.physmod.lights.client.ClientLightManager;
import com.physmod.lights.client.ClientLightSetup;
import com.physmod.lights.model.LightAnchorType;
import com.physmod.lights.model.LightData;
import com.physmod.lights.network.C2SLightEditPacket;
import com.physmod.lights.network.LightNetwork;
import com.physmod.util.EditorPermissions;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.network.chat.Component;
import net.minecraft.util.Mth;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;
import org.joml.Matrix4dc;
import org.joml.Vector3d;
import org.valkyrienskies.core.api.ships.ClientShip;

import java.util.Locale;

/**
 * Full-viewport transparent 3D Gizmo-only overlay for a single decorative {@link LightData}.
 * Uses release-only network sync (per {@code GIZMO_SYSTEM_REFERENCE.md} §6.4), RMB free-look,
 * VS2 ship-local delta conversion, History undo recording, and strict Creative-only gating.
 */
public class LightGizmoScreen extends Screen implements WorldGizmo.Target {

    private LightData draft;
    private LightData beforeDrag;
    private final WorldGizmo gizmo;

    private Button allBtn;
    private Button moveBtn;
    private Button rotateBtn;
    private Button scaleBtn;

    private boolean dirty = false;
    private boolean rmbLookActive = false;
    private double lastRmbX = 0.0;
    private double lastRmbY = 0.0;

    public LightGizmoScreen(final LightData initial) {
        super(Component.translatable("gui.frontmine.light.gizmo.title"));
        this.draft = initial;
        this.beforeDrag = initial;
        this.gizmo = new WorldGizmo(this);
        this.gizmo.setMode(WorldGizmo.Mode.ALL);
    }

    @Override
    public boolean isPauseScreen() {
        return false;
    }

    @Override
    protected void init() {
        if (this.minecraft != null && !EditorPermissions.canUseEditor(this.minecraft.player)) {
            this.dirty = false;
            this.minecraft.setScreen(null);
            return;
        }
        final int btnH = 18;
        final int gap = 4;
        final int wAll = 36;
        final int wMove = 50;
        final int wRot = 54;
        final int wScale = 52;
        final int wFull = 78;
        final int wDone = 48;
        final int totalW = wAll + wMove + wRot + wScale + wFull + wDone + 5 * gap;
        int x = (this.width - totalW) / 2;
        final int y = 8;

        this.allBtn = Button.builder(Component.literal("All"),
                b -> setMode(WorldGizmo.Mode.ALL)).bounds(x, y, wAll, btnH).build();
        x += wAll + gap;
        this.moveBtn = Button.builder(Component.translatable("gui.frontmine.loot.gizmo.move"),
                b -> setMode(WorldGizmo.Mode.MOVE)).bounds(x, y, wMove, btnH).build();
        x += wMove + gap;
        this.rotateBtn = Button.builder(Component.translatable("gui.frontmine.loot.gizmo.rotate"),
                b -> setMode(WorldGizmo.Mode.ROTATE)).bounds(x, y, wRot, btnH).build();
        x += wRot + gap;
        this.scaleBtn = Button.builder(Component.translatable("gui.frontmine.light.gizmo.radius"),
                b -> setMode(WorldGizmo.Mode.SCALE)).bounds(x, y, wScale, btnH).build();
        x += wScale + gap;
        final Button fullBtn = Button.builder(Component.translatable("gui.frontmine.loot.gizmo.full_editor"),
                b -> openFullEditor()).bounds(x, y, wFull, btnH).build();
        x += wFull + gap;
        final Button doneBtn = Button.builder(Component.translatable("gui.frontmine.loot.done"),
                b -> onClose()).bounds(x, y, wDone, btnH).build();

        this.addRenderableWidget(this.allBtn);
        this.addRenderableWidget(this.moveBtn);
        this.addRenderableWidget(this.rotateBtn);
        this.addRenderableWidget(this.scaleBtn);
        this.addRenderableWidget(fullBtn);
        this.addRenderableWidget(doneBtn);
        updateModeButtons();
    }

    private void setMode(final WorldGizmo.Mode mode) {
        this.gizmo.setMode(mode);
        updateModeButtons();
    }

    private void updateModeButtons() {
        final WorldGizmo.Mode m = this.gizmo.getMode();
        this.allBtn.setMessage(m == WorldGizmo.Mode.ALL
                ? Component.literal("All").withStyle(ChatFormatting.YELLOW, ChatFormatting.UNDERLINE)
                : Component.literal("All"));
        this.moveBtn.setMessage(styledModeLabel("gui.frontmine.loot.gizmo.move", m == WorldGizmo.Mode.MOVE));
        this.rotateBtn.setMessage(styledModeLabel("gui.frontmine.loot.gizmo.rotate", m == WorldGizmo.Mode.ROTATE));
        this.scaleBtn.setMessage(styledModeLabel("gui.frontmine.light.gizmo.radius", m == WorldGizmo.Mode.SCALE));
    }

    private static Component styledModeLabel(final String key, final boolean selected) {
        final Component base = Component.translatable(key);
        return selected ? base.copy().withStyle(ChatFormatting.YELLOW, ChatFormatting.UNDERLINE) : base;
    }

    private void openFullEditor() {
        flushIfDirty();
        if (this.minecraft != null && EditorPermissions.canUseEditor(this.minecraft.player)) {
            this.minecraft.setScreen(new LightEditorScreen(this.draft.id()));
        }
    }

    @Override
    public void tick() {
        super.tick();
        if (this.minecraft != null && !EditorPermissions.canUseEditor(this.minecraft.player)) {
            this.dirty = false;
            GizmoMovementFreeze.release();
            this.minecraft.setScreen(null);
        }
    }

    @Override
    public void onClose() {
        flushIfDirty();
        GizmoMovementFreeze.release();
        super.onClose();
    }

    @Override
    public void removed() {
        flushIfDirty();
        GizmoMovementFreeze.release();
        super.removed();
    }

    private void flushIfDirty() {
        if (!this.dirty) {
            return;
        }
        this.dirty = false;
        if (this.minecraft == null || !EditorPermissions.canUseEditor(this.minecraft.player)) {
            return;
        }
        final LightData committed = this.draft.sanitized();
        this.draft = committed;
        ClientLightManager.onUpsert(committed);
        LightNetwork.sendToServer(new C2SLightEditPacket(C2SLightEditPacket.ACTION_UPSERT, committed, committed.id()));
        LightHistoryManager.record(LightHistoryManager.ActionType.GIZMO, committed.id(), this.beforeDrag, committed);
        this.beforeDrag = committed;
    }

    @Override
    public void render(final GuiGraphics graphics, final int mouseX, final int mouseY, final float partialTick) {
        this.gizmo.render(graphics, this.width, this.height, mouseX, mouseY);

        final int barW = Math.min(this.width - 12, 360);
        final int barL = (this.width - barW) / 2;
        graphics.fill(barL, 4, barL + barW, 44, 0xB8181818);
        graphics.fill(barL, 4, barL + barW, 5, 0xFF6A6A6A);
        graphics.fill(barL, 43, barL + barW, 44, 0xFF6A6A6A);

        super.render(graphics, mouseX, mouseY, partialTick);

        final Component hint = Component.translatable("gui.frontmine.light.gizmo.snap_hint");
        graphics.drawCenteredString(this.font, hint, this.width / 2, 31, 0xFFCCCCCC);

        final String anchor = this.draft.anchorType().serializedName().toUpperCase(Locale.ROOT);
        final String telemetry = String.format(Locale.ROOT,
                "%s [%s] | XYZ (%.2f, %.2f, %.2f) | YPR (%.0f°, %.0f°, %.0f°) | R %.2f",
                this.draft.id(), anchor,
                this.draft.x(), this.draft.y(), this.draft.z(),
                this.draft.yaw(), this.draft.pitch(), this.draft.roll(),
                this.draft.radius());
        final int tw = this.font.width(telemetry) + 12;
        final int tl = (this.width - tw) / 2;
        final int ty = this.height - 20;
        graphics.fill(tl, ty - 3, tl + tw, ty + 11, 0xA8181818);
        graphics.drawCenteredString(this.font, telemetry, this.width / 2, ty, 0xFFE0E0E0);
    }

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
            this.beforeDrag = this.draft;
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
        if (ClientLightSetup.KEY_LIGHT_EDITOR.matches(keyCode, scanCode)) {
            onClose();
            return true;
        }
        if (keyCode == InputConstants.KEY_1) { setMode(WorldGizmo.Mode.ALL); return true; }
        if (keyCode == InputConstants.KEY_2) { setMode(WorldGizmo.Mode.MOVE); return true; }
        if (keyCode == InputConstants.KEY_3) { setMode(WorldGizmo.Mode.ROTATE); return true; }
        if (keyCode == InputConstants.KEY_4) { setMode(WorldGizmo.Mode.SCALE); return true; }
        if (keyCode == InputConstants.KEY_SPACE) {
            // W5: prevent Space (fly up) from re-triggering a focused mode button
            this.setFocused(null);
            return true;
        }
        return super.keyPressed(keyCode, scanCode, modifiers);
    }

    @Override
    public Vec3 getWorldPos() {
        final ClientLevel level = Minecraft.getInstance().level;
        if (level != null) {
            return ClientLightManager.resolveWorldPos(level, this.draft, Minecraft.getInstance().getFrameTime());
        }
        return new Vec3(this.draft.x(), this.draft.y(), this.draft.z());
    }

    @Override
    public float getYaw() { return this.draft.yaw(); }

    @Override
    public float getPitch() { return this.draft.pitch(); }

    @Override
    public float getRoll() { return this.draft.roll(); }

    @Override
    public float getScale() { return this.draft.radius(); }

    @Override
    public String getScaleLabel() {
        return String.format(Locale.ROOT, "R %.2f", this.draft.radius());
    }

    @Override
    @Nullable
    public Vec3 getAimDirection() {
        if (!this.draft.shape().usesDirection()) {
            return null;
        }
        final ClientLevel level = Minecraft.getInstance().level;
        return level != null ? ClientLightManager.resolveWorldDirection(level, this.draft, Minecraft.getInstance().getFrameTime()) : null;
    }

    @Override
    public void applyAimDirection(final Vec3 worldDir) {
        if (worldDir == null || worldDir.lengthSqr() < 1.0e-6) {
            return;
        }
        final Vec3 d = worldDir.normalize();
        final float newPitch = (float) Math.toDegrees(Math.asin(Mth.clamp(-d.y, -1.0d, 1.0d)));
        final float newYaw = (float) Math.toDegrees(Math.atan2(-d.x, d.z));
        this.draft = this.draft.toBuilder().yaw(newYaw).pitch(newPitch).build();
        this.dirty = true;
        ClientLightManager.onUpsert(this.draft);
    }

    @Override
    public void applyMoveDelta(final Vec3 worldDelta) {
        if (worldDelta == null) {
            return;
        }
        if (this.draft.anchorType() == LightAnchorType.FOLLOW || this.draft.anchorType() == LightAnchorType.FLASHLIGHT) {
            this.draft = this.draft.toBuilder()
                    .offset(this.draft.offsetX() + worldDelta.x,
                            this.draft.offsetY() + worldDelta.y,
                            this.draft.offsetZ() + worldDelta.z)
                    .build();
            this.dirty = true;
            ClientLightManager.onUpsert(this.draft);
            return;
        }
        Vec3 delta = worldDelta;
        if (this.draft.anchorType() == LightAnchorType.VS_SHIP && this.draft.shipId() >= 0L) {
            final ClientLevel level = Minecraft.getInstance().level;
            if (level == null) {
                return;
            }
            final ClientShip ship = ClientLightManager.findClientShip(
                    level, this.draft.shipId(), this.draft.x(), this.draft.y(), this.draft.z());
            if (ship == null) {
                return;
            }
            final Matrix4dc worldToShip = ship.getRenderTransform().getWorldToShip();
            final Vector3d local = new Vector3d();
            worldToShip.transformDirection(worldDelta.x, worldDelta.y, worldDelta.z, local);
            if (!local.isFinite()) {
                return;
            }
            delta = new Vec3(local.x, local.y, local.z);
        }
        if (!Double.isFinite(delta.x) || !Double.isFinite(delta.y) || !Double.isFinite(delta.z)) {
            return;
        }
        final LightData.Builder b = this.draft.toBuilder()
                .pos(this.draft.x() + delta.x, this.draft.y() + delta.y, this.draft.z() + delta.z);
        // W4: keep keyframe paths aligned when moving a keyframed light in the standalone 3D gizmo
        if (!this.draft.keyframes().isEmpty()) {
            final java.util.List<com.physmod.lights.model.LightKeyframe> shifted =
                    new java.util.ArrayList<>(this.draft.keyframes().size());
            for (final com.physmod.lights.model.LightKeyframe k : this.draft.keyframes()) {
                shifted.add(new com.physmod.lights.model.LightKeyframe(
                        k.durationTicks(), k.easing(),
                        k.x() + delta.x, k.y() + delta.y, k.z() + delta.z,
                        k.yaw(), k.pitch(), k.roll(), k.color(),
                        k.radius(), k.distance(), k.intensity(), k.atmosphere(), k.luminosity(),
                        k.stretchX(), k.stretchY(), k.stretchZ(), k.angle()
                ).sanitized());
            }
            b.keyframes(shifted);
        }
        this.draft = b.build();
        this.dirty = true;
        ClientLightManager.onUpsert(this.draft);
    }

    @Override
    public void applyRotateDelta(final float dYaw, final float dPitch, final float dRoll) {
        final float nextYaw = Mth.wrapDegrees(this.draft.yaw() + dYaw);
        final float nextPitch = Mth.clamp(this.draft.pitch() + dPitch, -180.0f, 180.0f);
        final float nextRoll = Mth.wrapDegrees(this.draft.roll() + dRoll);
        this.draft = this.draft.toBuilder().rotation(nextYaw, nextPitch, nextRoll).build();
        this.dirty = true;
        ClientLightManager.onUpsert(this.draft);
    }

    @Override
    public void applyScaleDelta(final float dScale) {
        if (!Float.isFinite(dScale)) {
            return;
        }
        final float scaleSpeed = Math.max(1.0f, this.draft.radius() * 0.35f);
        final float nextRadius = Mth.clamp(this.draft.radius() + dScale * scaleSpeed, 0.05f, 128.0f);
        this.draft = this.draft.toBuilder().radius(nextRadius).build();
        this.dirty = true;
        ClientLightManager.onUpsert(this.draft);
    }

    @Override
    public void onDragCommit() {
        flushIfDirty();
    }
}
