package com.physmod.loot.client;

import com.mojang.blaze3d.platform.InputConstants;
import com.physmod.client.gizmo.GizmoMovementFreeze;
import com.physmod.client.gizmo.WorldGizmo;
import com.physmod.loot.entity.LootSpotEntity;
import com.physmod.loot.network.C2SEditLootSpotPacket;
import com.physmod.loot.network.LootNetwork;
import com.physmod.loot.network.S2COpenLootSpotEditorPacket;
import com.physmod.util.EditorPermissions;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import net.minecraft.util.Mth;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;

import java.util.Locale;

/**
 * Transparent 3D overlay screen wrapping {@link WorldGizmo} for live spatial manipulation of a
 * {@link LootSpotEntity} directly in the 3D world (Move / Rotate / Scale).
 *
 * <p>Does NOT render a dark backdrop so the live world remains visible underneath. On Valkyrien
 * Skies 2 ships, world-space drag deltas are converted via
 * {@link ClientLootShipHelper#worldDeltaToEntityDelta} so the spot moves smoothly in shipyard space.
 * Live updates are throttled to at most once every 3 ticks while dragging, with guaranteed flushes
 * on {@link #mouseReleased} and {@link #onClose}.
 */
public class LootGizmoScreen extends Screen implements WorldGizmo.Target {

    private final LootEditorDraft draft;
    private final WorldGizmo gizmo;

    private Button moveBtn;
    private Button rotateBtn;
    private Button scaleBtn;

    private boolean dirty = false;
    private boolean rmbLookActive = false;
    private double lastRmbX = 0.0;
    private double lastRmbY = 0.0;

    public LootGizmoScreen(final S2COpenLootSpotEditorPacket pkt) {
        this(new LootEditorDraft(pkt));
    }

    LootGizmoScreen(final LootEditorDraft draft) {
        super(Component.translatable("gui.frontmine.loot.gizmo.title"));
        this.draft = draft;
        this.gizmo = new WorldGizmo(this);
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
        final int wMove = 54;
        final int wRot = 58;
        final int wScale = 54;
        final int wFull = 78;
        final int wDone = 48;
        final int totalW = wMove + wRot + wScale + wFull + wDone + 4 * gap;
        int x = (this.width - totalW) / 2;
        final int y = 8;

        this.moveBtn = Button.builder(Component.translatable("gui.frontmine.loot.gizmo.move"),
                b -> setMode(WorldGizmo.Mode.MOVE)).bounds(x, y, wMove, btnH).build();
        x += wMove + gap;
        this.rotateBtn = Button.builder(Component.translatable("gui.frontmine.loot.gizmo.rotate"),
                b -> setMode(WorldGizmo.Mode.ROTATE)).bounds(x, y, wRot, btnH).build();
        x += wRot + gap;
        this.scaleBtn = Button.builder(Component.translatable("gui.frontmine.loot.gizmo.scale"),
                b -> setMode(WorldGizmo.Mode.SCALE)).bounds(x, y, wScale, btnH).build();
        x += wScale + gap;
        final Button fullBtn = Button.builder(Component.translatable("gui.frontmine.loot.gizmo.full_editor"),
                b -> openFullEditor()).bounds(x, y, wFull, btnH).build();
        x += wFull + gap;
        final Button doneBtn = Button.builder(Component.translatable("gui.frontmine.loot.done"),
                b -> onClose()).bounds(x, y, wDone, btnH).build();

        this.addRenderableWidget(this.moveBtn);
        this.addRenderableWidget(this.rotateBtn);
        this.addRenderableWidget(this.scaleBtn);
        this.addRenderableWidget(fullBtn);
        this.addRenderableWidget(doneBtn);
        updateModeButtons();
    }

    private void setMode(final WorldGizmo.Mode mode) {
        this.gizmo.setMode(mode);
        this.setFocused(null);
        updateModeButtons();
    }

    private void updateModeButtons() {
        final WorldGizmo.Mode m = this.gizmo.getMode();
        this.moveBtn.setMessage(styledModeLabel("gui.frontmine.loot.gizmo.move", m == WorldGizmo.Mode.MOVE));
        this.rotateBtn.setMessage(styledModeLabel("gui.frontmine.loot.gizmo.rotate", m == WorldGizmo.Mode.ROTATE));
        this.scaleBtn.setMessage(styledModeLabel("gui.frontmine.loot.gizmo.scale", m == WorldGizmo.Mode.SCALE));
    }

    private static Component styledModeLabel(final String key, final boolean selected) {
        final Component base = Component.translatable(key);
        return selected ? base.copy().withStyle(ChatFormatting.YELLOW, ChatFormatting.UNDERLINE) : base;
    }

    private void openFullEditor() {
        if (this.minecraft == null || !EditorPermissions.canUseEditor(this.minecraft.player)) {
            this.dirty = false;
            if (this.minecraft != null) {
                this.minecraft.setScreen(null);
            }
            return;
        }
        flushIfDirty();
        this.minecraft.setScreen(new LootSpotEditorScreen(this.draft));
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

    /** Release-only network sync (per GIZMO_SYSTEM_REFERENCE.md §6.4: zero mid-drag S2C echo snap-back). */
    private void flushIfDirty() {
        if (!this.dirty) {
            return;
        }
        this.dirty = false;
        if (this.minecraft == null || !EditorPermissions.canUseEditor(this.minecraft.player)) {
            return;
        }
        LootNetwork.sendToServer(this.draft.toPacket(C2SEditLootSpotPacket.ACTION_UPDATE));
    }

    private void applyLocalPreview() {
        final LootSpotEntity spot = findEntity();
        if (spot != null) {
            spot.setPos(this.draft.x, this.draft.y, this.draft.z);
            spot.setRotation(this.draft.yaw, this.draft.pitch, this.draft.roll);
            spot.setScale(this.draft.scale);
        }
    }

    // ------------------------------------------------------------------
    // Rendering (transparent over 3D world — NO renderBackground!)
    // ------------------------------------------------------------------

    @Override
    public void render(final GuiGraphics graphics, final int mouseX, final int mouseY, final float partialTick) {
        // 1) Draw 3D-projected gizmo directly over the live world
        this.gizmo.render(graphics, this.width, this.height, mouseX, mouseY);

        // 2) Compact translucent top HUD bar behind mode buttons
        final int barW = Math.min(this.width - 12, 326);
        final int barL = (this.width - barW) / 2;
        graphics.fill(barL, 4, barL + barW, 44, 0xB8181818);
        graphics.fill(barL, 4, barL + barW, 5, 0xFF6A6A6A);
        graphics.fill(barL, 43, barL + barW, 44, 0xFF6A6A6A);

        super.render(graphics, mouseX, mouseY, partialTick);

        // Hint line: Ctrl = Snap + live telemetry
        final Component hint = Component.translatable("gui.frontmine.loot.gizmo.snap_hint");
        graphics.drawCenteredString(this.font, hint, this.width / 2, 31, 0xFFCCCCCC);

        final String telemetry = String.format(Locale.ROOT,
                "%s | XYZ (%.2f, %.2f, %.2f) | YPR (%.0f°, %.0f°, %.0f°) | %.2fx",
                this.draft.spotId,
                this.draft.x, this.draft.y, this.draft.z,
                this.draft.yaw, this.draft.pitch, this.draft.roll,
                this.draft.scale);
        final int tw = this.font.width(telemetry) + 12;
        final int tl = (this.width - tw) / 2;
        final int ty = this.height - 20;
        graphics.fill(tl, ty - 3, tl + tw, ty + 11, 0xA8181818);
        graphics.drawCenteredString(this.font, telemetry, this.width / 2, ty, 0xFFE0E0E0);
    }

    // ------------------------------------------------------------------
    // Input forwarding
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
        if (keyCode == InputConstants.KEY_1) {
            setMode(WorldGizmo.Mode.MOVE);
            return true;
        }
        if (keyCode == InputConstants.KEY_2) {
            setMode(WorldGizmo.Mode.ROTATE);
            return true;
        }
        if (keyCode == InputConstants.KEY_3) {
            setMode(WorldGizmo.Mode.SCALE);
            return true;
        }
        if (keyCode == InputConstants.KEY_SPACE) {
            // W5: prevent Space (fly up) from re-triggering a focused mode/Done button
            this.setFocused(null);
            return true;
        }
        return super.keyPressed(keyCode, scanCode, modifiers);
    }

    // ------------------------------------------------------------------
    // WorldGizmo.Target implementation (VS2 ship-aware)
    // ------------------------------------------------------------------

    @Nullable
    private LootSpotEntity findEntity() {
        final Minecraft mc = Minecraft.getInstance();
        if (mc.level != null && mc.level.getEntity(this.draft.entityId) instanceof LootSpotEntity spot) {
            return spot;
        }
        return null;
    }

    @Override
    public Vec3 getWorldPos() {
        final Minecraft mc = Minecraft.getInstance();
        final LootSpotEntity spot = findEntity();
        if (mc.level != null && spot != null) {
            return ClientLootShipHelper.entityPosToRenderWorldCenter(
                    mc.level, spot, this.draft.x, this.draft.y, this.draft.z);
        }
        return new Vec3(this.draft.x, this.draft.y + LootSpotEntity.CENTER_Y_OFFSET, this.draft.z);
    }

    @Override
    public float getYaw() {
        return this.draft.yaw;
    }

    @Override
    public float getPitch() {
        return this.draft.pitch;
    }

    @Override
    public float getRoll() {
        return this.draft.roll;
    }

    @Override
    public float getScale() {
        return this.draft.scale;
    }

    @Override
    public void applyMoveDelta(final Vec3 worldDelta) {
        if (worldDelta == null) {
            return;
        }
        final Minecraft mc = Minecraft.getInstance();
        final LootSpotEntity spot = findEntity();
        final Vec3 entityDelta = (mc.level != null && spot != null)
                ? ClientLootShipHelper.worldDeltaToEntityDelta(mc.level, spot, worldDelta)
                : worldDelta;
        if (Double.isFinite(entityDelta.x) && Double.isFinite(entityDelta.y) && Double.isFinite(entityDelta.z)) {
            this.draft.x += entityDelta.x;
            this.draft.y += entityDelta.y;
            this.draft.z += entityDelta.z;
            this.dirty = true;
            applyLocalPreview();
        }
    }

    @Override
    public void applyRotateDelta(final float dYaw, final float dPitch, final float dRoll) {
        this.draft.yaw = LootEditorDraft.normalizeAngle(this.draft.yaw + dYaw);
        this.draft.pitch = LootEditorDraft.normalizeAngle(this.draft.pitch + dPitch);
        this.draft.roll = LootEditorDraft.normalizeAngle(this.draft.roll + dRoll);
        this.dirty = true;
        applyLocalPreview();
    }

    @Override
    public void applyScaleDelta(final float dScale) {
        if (Float.isFinite(dScale)) {
            this.draft.scale = Mth.clamp(this.draft.scale + dScale,
                    LootSpotEntity.MIN_SCALE, LootSpotEntity.MAX_SCALE);
            this.dirty = true;
            applyLocalPreview();
        }
    }

    @Override
    public void onDragCommit() {
        flushIfDirty();
    }
}
