package com.physmod.structure.client;

import com.physmod.mapgen.network.C2SMapgenBindingPacket;
import com.physmod.mapgen.network.MapgenNetwork;
import com.physmod.mapgen.network.S2COpenMapgenBindingPacket.KindEntry;
import com.physmod.util.EditorPermissions;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;

/**
 * Module-binding GUI (13.5 PART L1, Creative-only): shows the captured subsystem count per kind for
 * one library template and a per-kind transfer enable toggle. Toggles are persisted server-side in
 * {@code MapTemplate.transferTag()} (the C2S packet is fully server-validated); the server answers
 * with a fresh snapshot which updates this screen in place.
 *
 * <p>Visual style follows {@link MapgenLibraryScreen}: solid dark panel (text never floats over the
 * live world), {@code isPauseScreen=false}, row-drawn buttons with hit testing. Opened from the
 * library screen's Bind button or {@code /fm mapgen bind open <id>} (S2C opener pattern).
 */
public class MapgenBindingScreen extends Screen {

    private static final int ROW_H = 24;
    private static final int TOGGLE_W = 48;
    private static final int TOGGLE_H = 16;
    private static final int HEADER_H = 34;
    private static final int FOOTER_H = 36;

    private final String templateId;
    private final List<KindEntry> kinds = new ArrayList<>();
    private boolean canEdit;

    private int panelLeft;
    private int panelTop;
    private int panelW;
    private int panelH;

    @Nullable
    private Button refreshBtn;

    public MapgenBindingScreen(final String templateId, final List<KindEntry> kinds) {
        super(Component.translatable("gui.frontmine.mapgenbind.title"));
        this.templateId = templateId == null ? "" : templateId;
        this.kinds.addAll(kinds);
    }

    public String templateId() {
        return this.templateId;
    }

    /** In-place refresh from the S2C snapshot (server truth after a toggle). */
    public void updateKinds(final List<KindEntry> newKinds) {
        this.kinds.clear();
        this.kinds.addAll(newKinds);
    }

    @Override
    protected void init() {
        super.init();
        this.canEdit = EditorPermissions.canUseEditor(this.minecraft != null ? this.minecraft.player : null);
        this.panelW = Math.min(380, this.width - 20);
        this.panelH = Math.min(HEADER_H + this.kinds.size() * ROW_H + FOOTER_H + 8, this.height - 20);
        this.panelLeft = (this.width - this.panelW) / 2;
        this.panelTop = (this.height - this.panelH) / 2;
        final int fy = this.panelTop + this.panelH - 28;
        this.refreshBtn = Button.builder(Component.translatable("gui.frontmine.mapgenbind.refresh"), b -> requestRefresh())
                .bounds(this.panelLeft + 8, fy, 70, 20).build();
        this.refreshBtn.active = this.canEdit;
        this.addRenderableWidget(this.refreshBtn);
        final Button doneBtn = Button.builder(Component.translatable("gui.frontmine.mapgenbind.done"), b -> onClose())
                .bounds(this.panelLeft + this.panelW - 78, fy, 70, 20).build();
        this.addRenderableWidget(doneBtn);
    }

    private void requestRefresh() {
        if (!this.canEdit) {
            return;
        }
        MapgenNetwork.sendToServer(new C2SMapgenBindingPacket(
                C2SMapgenBindingPacket.ACTION_OPEN, this.templateId, "", false));
    }

    private void toggle(final KindEntry entry) {
        if (!this.canEdit) {
            return;
        }
        MapgenNetwork.sendToServer(new C2SMapgenBindingPacket(
                C2SMapgenBindingPacket.ACTION_TOGGLE, this.templateId, entry.kind(), !entry.enabled()));
    }

    private int rowTop(final int index) {
        return this.panelTop + HEADER_H + index * ROW_H;
    }

    private int toggleX() {
        return this.panelLeft + this.panelW - 8 - TOGGLE_W;
    }

    // ------------------------------------------------------------------
    // Input
    // ------------------------------------------------------------------

    @Override
    public boolean mouseClicked(final double mouseX, final double mouseY, final int button) {
        if (button == 0 && this.canEdit) {
            for (int i = 0; i < this.kinds.size(); i++) {
                final int y = rowTop(i) + (ROW_H - TOGGLE_H) / 2;
                if (mouseX >= toggleX() && mouseX <= toggleX() + TOGGLE_W && mouseY >= y && mouseY <= y + TOGGLE_H) {
                    toggle(this.kinds.get(i));
                    return true;
                }
            }
        }
        return super.mouseClicked(mouseX, mouseY, button);
    }

    @Override
    public boolean isPauseScreen() {
        return false;
    }

    // ------------------------------------------------------------------
    // Rendering (solid panel — same conventions as MapgenLibraryScreen)
    // ------------------------------------------------------------------

    @Override
    public void renderBackground(final GuiGraphics graphics) {
        super.renderBackground(graphics);
        final int l = this.panelLeft;
        final int t = this.panelTop;
        final int r = l + this.panelW;
        final int b = t + this.panelH;
        graphics.fill(l + 2, t, r - 2, b, 0xF0101418);
        graphics.fill(l, t + 2, r, b - 2, 0xF0101418);
        graphics.fill(l + 1, t + 1, l + 2, t + 2, 0xF0101418);
        graphics.fill(r - 2, t + 1, r - 1, t + 2, 0xF0101418);
        graphics.fill(l + 1, b - 2, l + 2, b - 1, 0xF0101418);
        graphics.fill(r - 2, b - 2, r - 1, b - 1, 0xF0101418);
        graphics.fill(l + 2, t, r - 2, t + 28, 0xFF1B2430);
        graphics.fill(l + 2, t + 28, r - 2, t + 29, 0xFF3A4A5A);
        graphics.fill(l - 1, t - 1, r + 1, t, 0xFF3A4A5A);
        graphics.fill(l - 1, b, r + 1, b + 1, 0xFF3A4A5A);
        graphics.fill(l - 1, t, l, b, 0xFF3A4A5A);
        graphics.fill(r, t, r + 1, b, 0xFF3A4A5A);
    }

    @Override
    public void render(final GuiGraphics graphics, final int mouseX, final int mouseY, final float partialTick) {
        this.renderBackground(graphics);
        super.render(graphics, mouseX, mouseY, partialTick);
        final int left = this.panelLeft;
        final int top = this.panelTop;
        graphics.drawString(this.font, this.getTitle(), left + 8, top + 8, 0xFFFFFF, false);
        final Component idLine = Component.translatable("gui.frontmine.mapgenbind.template", this.templateId);
        graphics.drawString(this.font, this.font.plainSubstrByWidth(idLine.getString(), this.panelW - 16),
                left + 8, top + 19, 0x90B0FF, false);
        int total = 0;
        for (int i = 0; i < this.kinds.size(); i++) {
            final KindEntry entry = this.kinds.get(i);
            total += entry.count();
            final int y = rowTop(i);
            if (i % 2 == 0) {
                graphics.fill(left + 4, y, left + this.panelW - 4, y + ROW_H, 0x22FFFFFF);
            }
            final Component name = Component.translatable("gui.frontmine.mapgenbind.kind." + entry.kind());
            graphics.drawString(this.font, name, left + 10, y + 8, 0xFFE0E0E0, false);
            final Component count = Component.translatable("gui.frontmine.mapgenbind.count", entry.count());
            graphics.drawString(this.font, count, left + this.panelW - 140, y + 8,
                    entry.count() > 0 ? 0xA0C0A0 : 0x707070, false);
            final int ty = y + (ROW_H - TOGGLE_H) / 2;
            final boolean on = entry.enabled();
            final int color = !this.canEdit ? 0xFF606060 : on ? 0xFF55FF55 : 0xFFFF5555;
            graphics.fill(toggleX(), ty, toggleX() + TOGGLE_W, ty + TOGGLE_H, 0x66202428);
            final Component label = Component.translatable(on ? "gui.frontmine.mapgenbind.on" : "gui.frontmine.mapgenbind.off");
            graphics.drawCenteredString(this.font, label, toggleX() + TOGGLE_W / 2, ty + 4, color);
        }
        if (total == 0) {
            final Component empty = Component.translatable("gui.frontmine.mapgenbind.empty");
            graphics.drawCenteredString(this.font, this.font.plainSubstrByWidth(empty.getString(), this.panelW - 24),
                    left + this.panelW / 2, top + HEADER_H + this.kinds.size() * ROW_H + 2, 0x808080);
        }
        // Toggle hover tooltip (drawn last).
        if (this.canEdit) {
            for (int i = 0; i < this.kinds.size(); i++) {
                final int y = rowTop(i) + (ROW_H - TOGGLE_H) / 2;
                if (mouseX >= toggleX() && mouseX <= toggleX() + TOGGLE_W && mouseY >= y && mouseY <= y + TOGGLE_H) {
                    graphics.renderTooltip(this.font,
                            Component.translatable("gui.frontmine.mapgenbind.toggle.tooltip"), mouseX, mouseY);
                    break;
                }
            }
        }
    }
}
