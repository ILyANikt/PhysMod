package com.physmod.structure.client;

import com.physmod.mapgen.model.MapTemplate;
import com.physmod.mapgen.model.TemplateRole;
import com.physmod.mapgen.network.C2SMapgenBindingPacket;
import com.physmod.mapgen.network.C2SMapgenLibraryPacket;
import com.physmod.mapgen.network.MapgenNetwork;
import com.physmod.mapgen.network.S2COpenMapgenLibraryPacket.LibraryEntry;
import com.physmod.util.EditorPermissions;
import com.mojang.blaze3d.platform.InputConstants;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.components.ObjectSelectionList;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import net.minecraft.util.Mth;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Template library GUI ("заготовки", Creative-only): lists every library template (id, zone, role,
 * size, weight) with per-row <b>Place</b> / <b>Info</b> / <b>Edit</b> / <b>Remove</b> actions, a
 * rotation/mirror selector applied to placements, and Refresh/Done footer buttons. Opened via the
 * anchor editor's Library button or {@code /fm mapgen library} (S2C opener pattern, same as the
 * anchor editor).
 *
 * <p>Place enqueues the existing tick-spread {@code TemplatePlacer} at the block the player looks at
 * (server-side pick; fallback: feet position). Remove deletes the library index entry + payload file
 * after a two-click confirmation; <b>already placed blocks stay in the world</b> and the placed-node
 * registry is untouched — note that {@code /fm mapgen clear} skips nodes whose template file is gone
 * (it cannot reconstruct their footprint), so remove templates only when their builds are disposable.
 * All actions are re-validated server-side.
 *
 * <p><b>Edit</b> (post-capture metadata fix, no re-capture): a modal overlay with a role-cycle button
 * ({@code ACTION_SET_ROLE}) and a zone EditBox + Apply ({@code ACTION_SET_ZONE}). The server sanitizes,
 * re-validates (Creative + cooldown + landmark demotion guard) and answers with a full library refresh,
 * which updates the overlay in place. Demoting a LANDMARK template that a registered landmark record
 * references is refused server-side — remove the landmark first ({@code /fm mapgen landmark remove}).
 *
 * <p>Visual style follows {@link AnchorEditorScreen}: solid dark panel (text never floats over the
 * live world), {@code isPauseScreen=false}, section boxes, row-drawn buttons with hit testing.
 */
public class MapgenLibraryScreen extends Screen {

    private static final int ROW_H = 28;
    private static final int PLACE_W = 46;
    private static final int INFO_W = 30;
    private static final int BIND_W = 30;
    private static final int EDIT_W = 30;
    private static final int REMOVE_W = 16;
    private static final int REMOVE_CONFIRM_W = 34;
    private static final int BTN_H = 12;
    private static final int BTN_GAP = 4;

    private final List<LibraryEntry> entries = new ArrayList<>();
    private final List<String> mapIds = new ArrayList<>();
    private String activeMapId;
    private boolean canEdit;
    private int rotSteps;
    private int mirrorIdx;
    @Nullable
    private String pendingRemoveId;
    @Nullable
    private LibraryEntry infoEntry;
    @Nullable
    private LibraryEntry editEntry;
    private String draftRole = "";

    private int panelLeft;
    private int panelTop;
    private int panelW;
    private int panelH;
    private int listTop;
    private int listBottom;
    // Info overlay geometry (recomputed in init; used for render + click swallowing).
    private int infoX;
    private int infoY;
    private int infoW;
    private int infoH;
    // Edit overlay geometry (recomputed in init; role cycle + zone edit, post-capture metadata fix).
    private int editX;
    private int editY;
    private int editW;
    private int editH;
    private boolean listAttached;

    @Nullable
    private TemplateList list;
    @Nullable
    private Button rotBtn;
    @Nullable
    private Button mirrorBtn;
    @Nullable
    private Button refreshBtn;
    @Nullable
    private Button mapBtn;
    @Nullable
    private Button editRoleBtn;
    @Nullable
    private EditBox editZoneBox;
    @Nullable
    private Button editApplyBtn;
    @Nullable
    private Button editCloseBtn;

    public MapgenLibraryScreen(final List<LibraryEntry> entries, final String activeMapId, final List<String> mapIds) {
        super(Component.translatable("gui.frontmine.mapgenlib.title"));
        this.entries.addAll(entries);
        this.activeMapId = activeMapId == null ? "" : activeMapId;
        this.mapIds.addAll(mapIds);
    }

    @Override
    protected void init() {
        super.init();
        this.canEdit = EditorPermissions.canUseEditor(this.minecraft != null ? this.minecraft.player : null);
        this.panelW = Math.min(480, this.width - 20);
        this.panelH = Math.min(340, this.height - 20);
        this.panelLeft = (this.width - this.panelW) / 2;
        this.panelTop = (this.height - this.panelH) / 2;
        final int left = this.panelLeft;
        final int top = this.panelTop;

        this.listTop = top + 34;
        this.listBottom = top + this.panelH - 36;
        this.list = new TemplateList(this.minecraft, this.panelW - 16, this.listBottom - this.listTop,
                this.listTop, this.listBottom, ROW_H);
        this.list.setLeftPos(left + 8);
        this.addRenderableWidget(this.list);
        this.listAttached = true;
        rebuildList();

        final int fy = top + this.panelH - 28;
        this.rotBtn = Button.builder(rotLabel(), b -> cycleRotation())
                .bounds(left + 8, fy, 70, 20).build();
        this.rotBtn.active = this.canEdit;
        this.addRenderableWidget(this.rotBtn);
        // L-3: on narrow panels the mirror button used to run into Refresh — clamp it to the free gap
        // between the rotation button and the map/Refresh buttons (mirror starts at +84, map at
        // panelW-240, Refresh at panelW-156, 4px gaps), and hide it when even the minimum readable
        // width would overlap.
        final int mirrorW = Math.min(Math.min(Mth.clamp(this.panelW - 320, 60, 110), this.panelW - 244), this.panelW - 328);
        if (mirrorW >= 60) {
            this.mirrorBtn = Button.builder(mirrorLabel(), b -> cycleMirror())
                    .bounds(left + 84, fy, mirrorW, 20).build();
            this.mirrorBtn.active = this.canEdit;
            this.mirrorBtn.setTooltip(Tooltip.create(Component.translatable("gui.frontmine.mapgenlib.place.tooltip")));
            this.addRenderableWidget(this.mirrorBtn);
        }
        // Active-map selector (cycle): server-confirmed via ACTION_USE_MAP + library refresh.
        final int mapX = this.panelW - 240;
        if (mapX >= (mirrorW >= 60 ? 88 + mirrorW : 82)) {
            this.mapBtn = Button.builder(mapLabel(), b -> cycleMap())
                    .bounds(left + mapX, fy, 76, 20).build();
            this.mapBtn.active = this.canEdit && this.mapIds.size() > 1;
            this.mapBtn.setTooltip(Tooltip.create(Component.translatable("gui.frontmine.mapgenlib.map.tooltip")));
            this.addRenderableWidget(this.mapBtn);
        }
        this.refreshBtn = Button.builder(Component.translatable("gui.frontmine.mapgenlib.refresh"), b -> requestRefresh())
                .bounds(left + this.panelW - 156, fy, 70, 20).build();
        this.refreshBtn.active = this.canEdit;
        this.addRenderableWidget(this.refreshBtn);
        final Button doneBtn = Button.builder(Component.translatable("gui.frontmine.mapgenlib.done"), b -> onClose())
                .bounds(left + this.panelW - 78, fy, 70, 20).build();
        this.addRenderableWidget(doneBtn);

        this.infoW = Math.min(380, this.panelW - 24);
        this.infoH = 80;
        this.infoX = left + (this.panelW - this.infoW) / 2;
        this.infoY = top + (this.panelH - this.infoH) / 2;

        // Edit overlay (role cycle + zone edit): widgets are created once and toggled by
        // syncEditWidgets() so a resize (re-init) keeps an open overlay consistent.
        this.editW = Math.min(340, this.panelW - 24);
        this.editH = 96;
        this.editX = left + (this.panelW - this.editW) / 2;
        this.editY = top + (this.panelH - this.editH) / 2;
        this.editRoleBtn = Button.builder(editRoleLabel(), b -> cycleEditRole())
                .bounds(this.editX + 8, this.editY + 30, this.editW - 16, 18).build();
        this.editRoleBtn.active = this.canEdit;
        this.addRenderableWidget(this.editRoleBtn);
        this.editZoneBox = new EditBox(this.font, this.editX + 52, this.editY + 54, this.editW - 52 - 92, 16,
                Component.translatable("gui.frontmine.mapgenlib.edit.zone"));
        this.editZoneBox.setMaxLength(MapTemplate.MAX_ID_LEN);
        this.editZoneBox.setHint(Component.translatable("gui.frontmine.mapgenlib.edit.zone_hint"));
        if (this.editEntry != null) {
            this.editZoneBox.setValue(this.editEntry.zone());
        }
        this.addRenderableWidget(this.editZoneBox);
        this.editApplyBtn = Button.builder(Component.translatable("gui.frontmine.mapgenlib.edit.apply"),
                b -> applyEditZone()).bounds(this.editX + this.editW - 88, this.editY + 52, 80, 18).build();
        this.editApplyBtn.active = this.canEdit;
        this.addRenderableWidget(this.editApplyBtn);
        this.editCloseBtn = Button.builder(Component.translatable("gui.frontmine.mapgenlib.edit.close"),
                b -> closeEdit()).bounds(this.editX + this.editW - 88, this.editY + 74, 80, 18).build();
        this.addRenderableWidget(this.editCloseBtn);
        refreshEditLabels();
        syncEditWidgets();
    }

    /** Shows/hides the edit-overlay widgets and hides the template list while editing (modal). */
    private void syncEditWidgets() {
        final boolean show = this.editEntry != null;
        if (this.editRoleBtn != null) {
            this.editRoleBtn.visible = show;
        }
        if (this.editZoneBox != null) {
            this.editZoneBox.visible = show;
        }
        if (this.editApplyBtn != null) {
            this.editApplyBtn.visible = show;
        }
        if (this.editCloseBtn != null) {
            this.editCloseBtn.visible = show;
        }
        if (this.list != null) {
            if (show && this.listAttached) {
                this.removeWidget(this.list);
                this.listAttached = false;
            } else if (!show && !this.listAttached) {
                this.addRenderableWidget(this.list);
                this.listAttached = true;
            }
        }
    }

    private void refreshEditLabels() {
        if (this.editRoleBtn != null) {
            this.editRoleBtn.setMessage(editRoleLabel());
        }
    }

    private Component editRoleLabel() {
        return Component.translatable("gui.frontmine.mapgenlib.edit.role_btn",
                Component.translatable(TemplateRole.byName(this.draftRole).translationKey()));
    }

    private void openEdit(final LibraryEntry entry) {
        this.editEntry = entry;
        this.pendingRemoveId = null;
        this.infoEntry = null;
        this.draftRole = entry.role();
        if (this.editZoneBox != null) {
            this.editZoneBox.setValue(entry.zone());
        }
        this.setFocused(null);
        refreshEditLabels();
        syncEditWidgets();
        rebuildList();
    }

    private void closeEdit() {
        this.editEntry = null;
        this.draftRole = "";
        this.setFocused(null);
        syncEditWidgets();
        rebuildList();
    }

    /**
     * Optimistic role cycle: the server applies + re-validates and answers with a full refresh.
     * L-3 (13.8 audit): the refresh is authoritative — {@link #updateEntries} re-seeds
     * {@link #draftRole} from the server value, so a rejected change (cooldown / landmark guard)
     * snaps back to the real role as soon as the echo arrives.
     */
    private void cycleEditRole() {
        if (this.editEntry == null || !this.canEdit) {
            return;
        }
        final TemplateRole cur = TemplateRole.byName(this.draftRole);
        final TemplateRole next = cur.nextInCycle();
        this.draftRole = next.serialName();
        MapgenNetwork.sendToServer(new C2SMapgenLibraryPacket(
                C2SMapgenLibraryPacket.ACTION_SET_ROLE, this.editEntry.id(), 0, 0, this.draftRole));
        refreshEditLabels();
    }

    private void applyEditZone() {
        if (this.editEntry == null || this.editZoneBox == null || !this.canEdit) {
            return;
        }
        final String value = this.editZoneBox.getValue().trim();
        MapgenNetwork.sendToServer(new C2SMapgenLibraryPacket(
                C2SMapgenLibraryPacket.ACTION_SET_ZONE, this.editEntry.id(), 0, 0, value));
    }

    /** In-place refresh from the S2C opener (preserves rot/mirror selection). */
    public void updateEntries(final List<LibraryEntry> newEntries) {
        this.entries.clear();
        this.entries.addAll(newEntries);
        if (this.pendingRemoveId != null && findEntry(this.pendingRemoveId) == null) {
            this.pendingRemoveId = null;
        }
        if (this.infoEntry != null) {
            this.infoEntry = findEntry(this.infoEntry.id());
        }
        if (this.editEntry != null) {
            this.editEntry = findEntry(this.editEntry.id());
            if (this.editEntry == null) {
                closeEdit();
            } else {
                // M-2 (13.8 audit): a background refresh must not clobber an in-progress zone edit
                // (focused box whose text differs from the server value). Otherwise re-seed it.
                this.draftRole = this.editEntry.role();
                refreshEditLabels();
                if (this.editZoneBox != null
                        && !(this.editZoneBox.isFocused()
                        && !this.editZoneBox.getValue().trim().equals(this.editEntry.zone()))) {
                    this.editZoneBox.setValue(this.editEntry.zone());
                }
            }
        }
        rebuildList();
    }

    /** In-place map-context refresh from the S2C opener (active map + known ids). */
    public void updateMaps(final String newActiveMapId, final List<String> newMapIds) {
        this.activeMapId = newActiveMapId == null ? "" : newActiveMapId;
        this.mapIds.clear();
        this.mapIds.addAll(newMapIds);
        if (this.mapBtn != null) {
            this.mapBtn.setMessage(mapLabel());
            this.mapBtn.active = this.canEdit && this.mapIds.size() > 1;
        }
    }

    @Nullable
    private LibraryEntry findEntry(final String id) {
        for (final LibraryEntry e : this.entries) {
            if (e.id().equals(id)) {
                return e;
            }
        }
        return null;
    }

    private void rebuildList() {
        if (this.list != null) {
            this.list.rebuild(this.entries);
        }
    }

    // ------------------------------------------------------------------
    // Actions (all re-validated server-side)
    // ------------------------------------------------------------------

    private void cycleRotation() {
        this.rotSteps = (this.rotSteps + 1) & 3;
        if (this.rotBtn != null) {
            this.rotBtn.setMessage(rotLabel());
        }
    }

    private void cycleMirror() {
        this.mirrorIdx = (this.mirrorIdx + 1) % 3;
        if (this.mirrorBtn != null) {
            this.mirrorBtn.setMessage(mirrorLabel());
        }
    }

    /** Cycles the ACTIVE map (server-confirmed: ACTION_USE_MAP answers with a full library refresh). */
    private void cycleMap() {
        if (!this.canEdit || this.mapIds.size() < 2) {
            return;
        }
        final int idx = this.mapIds.indexOf(this.activeMapId);
        final String next = this.mapIds.get((idx + 1) % this.mapIds.size());
        MapgenNetwork.sendToServer(new C2SMapgenLibraryPacket(C2SMapgenLibraryPacket.ACTION_USE_MAP, next, 0, 0));
    }

    private Component mapLabel() {
        final String id = this.activeMapId.isEmpty() ? "default" : this.activeMapId;
        final String text = Component.translatable("gui.frontmine.mapgenlib.map", id).getString();
        return Component.literal(this.font == null ? text : this.font.plainSubstrByWidth(text, 68));
    }

    private Component rotLabel() {
        return Component.translatable("gui.frontmine.mapgenlib.rot", this.rotSteps * 90);
    }

    private Component mirrorLabel() {
        final String key = switch (this.mirrorIdx) {
            case 1 -> "gui.frontmine.mapgenlib.mirror.left_right";
            case 2 -> "gui.frontmine.mapgenlib.mirror.front_back";
            default -> "gui.frontmine.mapgenlib.mirror.none";
        };
        return Component.translatable("gui.frontmine.mapgenlib.mirror", Component.translatable(key));
    }

    private void requestRefresh() {
        if (!this.canEdit) {
            return;
        }
        this.pendingRemoveId = null;
        MapgenNetwork.sendToServer(new C2SMapgenLibraryPacket(C2SMapgenLibraryPacket.ACTION_REFRESH, "", 0, 0));
    }

    private void placeTemplate(final LibraryEntry entry) {
        if (!this.canEdit) {
            return;
        }
        this.pendingRemoveId = null;
        MapgenNetwork.sendToServer(new C2SMapgenLibraryPacket(
                C2SMapgenLibraryPacket.ACTION_PLACE, entry.id(), this.rotSteps, this.mirrorIdx));
    }

    private void requestRemove(final LibraryEntry entry) {
        if (!this.canEdit) {
            return;
        }
        if (entry.id().equals(this.pendingRemoveId)) {
            this.pendingRemoveId = null;
            MapgenNetwork.sendToServer(new C2SMapgenLibraryPacket(
                    C2SMapgenLibraryPacket.ACTION_REMOVE, entry.id(), 0, 0));
        } else {
            // Two-click confirmation: first click arms the row ("OK?"), second click sends REMOVE.
            this.pendingRemoveId = entry.id();
        }
    }

    // ------------------------------------------------------------------
    // Input
    // ------------------------------------------------------------------

    @Override
    public boolean mouseClicked(final double mouseX, final double mouseY, final int button) {
        if (this.editEntry != null) {
            // Modal: clicks inside the edit overlay reach its widgets; anything outside closes it.
            if (mouseX >= this.editX && mouseX <= this.editX + this.editW
                    && mouseY >= this.editY && mouseY <= this.editY + this.editH) {
                return super.mouseClicked(mouseX, mouseY, button);
            }
            closeEdit();
            return true;
        }
        // The info overlay swallows clicks inside it (click anywhere on it to close).
        if (this.infoEntry != null && mouseX >= this.infoX && mouseX <= this.infoX + this.infoW
                && mouseY >= this.infoY && mouseY <= this.infoY + this.infoH) {
            this.infoEntry = null;
            return true;
        }
        return super.mouseClicked(mouseX, mouseY, button);
    }

    @Override
    public boolean keyPressed(final int keyCode, final int scanCode, final int modifiers) {
        if (this.editEntry != null) {
            if (keyCode == InputConstants.KEY_ESCAPE) {
                closeEdit();
                return true;
            }
            if (keyCode == InputConstants.KEY_RETURN && this.editZoneBox != null && this.editZoneBox.isFocused()) {
                applyEditZone();
                return true;
            }
        }
        if (keyCode == InputConstants.KEY_ESCAPE && this.infoEntry != null) {
            this.infoEntry = null;
            return true;
        }
        return super.keyPressed(keyCode, scanCode, modifiers);
    }

    @Override
    public boolean isPauseScreen() {
        return false;
    }

    // ------------------------------------------------------------------
    // Rendering (solid panel — same conventions as AnchorEditorScreen)
    // ------------------------------------------------------------------

    @Override
    public void renderBackground(final GuiGraphics graphics) {
        super.renderBackground(graphics);
        final int l = this.panelLeft;
        final int t = this.panelTop;
        final int r = l + this.panelW;
        final int b = t + this.panelH;
        // SOLID panel behind all controls — text must never float over the live world.
        graphics.fill(l + 2, t, r - 2, b, 0xF0101418);
        graphics.fill(l, t + 2, r, b - 2, 0xF0101418);
        graphics.fill(l + 1, t + 1, l + 2, t + 2, 0xF0101418);
        graphics.fill(r - 2, t + 1, r - 1, t + 2, 0xF0101418);
        graphics.fill(l + 1, b - 2, l + 2, b - 1, 0xF0101418);
        graphics.fill(r - 2, b - 2, r - 1, b - 1, 0xF0101418);
        // Header strip + solid section box behind the list.
        graphics.fill(l + 2, t, r - 2, t + 28, 0xFF1B2430);
        graphics.fill(l + 2, t + 28, r - 2, t + 29, 0xFF3A4A5A);
        drawSectionBox(graphics, l + 4, this.listTop - 4, r - 4, this.listBottom + 4);
        // Outer border
        graphics.fill(l - 1, t - 1, r + 1, t, 0xFF3A4A5A);
        graphics.fill(l - 1, b, r + 1, b + 1, 0xFF3A4A5A);
        graphics.fill(l - 1, t, l, b, 0xFF3A4A5A);
        graphics.fill(r, t, r + 1, b, 0xFF3A4A5A);
        // Edit overlay modal panel (drawn before super.render so its widgets render on top).
        if (this.editEntry != null) {
            final int ex = this.editX;
            final int ey = this.editY;
            final int ew = this.editW;
            final int eh = this.editH;
            graphics.fill(ex, ey, ex + ew, ey + eh, 0xF8101418);
            graphics.fill(ex, ey, ex + ew, ey + 1, 0xFF3A4A5A);
            graphics.fill(ex, ey + eh - 1, ex + ew, ey + eh, 0xFF3A4A5A);
            graphics.fill(ex, ey, ex + 1, ey + eh, 0xFF3A4A5A);
            graphics.fill(ex + ew - 1, ey, ex + ew, ey + eh, 0xFF3A4A5A);
        }
    }

    private static void drawSectionBox(final GuiGraphics g, final int x0, final int y0, final int x1, final int y1) {
        if (y1 <= y0 || x1 <= x0) {
            return;
        }
        g.fill(x0, y0, x1, y1, 0xFF151B23);
        g.fill(x0, y0, x1, y0 + 1, 0xFF2A3644);
        g.fill(x0, y1 - 1, x1, y1, 0xFF2A3644);
        g.fill(x0, y0, x0 + 1, y1, 0xFF2A3644);
        g.fill(x1 - 1, y0, x1, y1, 0xFF2A3644);
    }

    @Override
    public void render(final GuiGraphics graphics, final int mouseX, final int mouseY, final float partialTick) {
        // 1.20.1 Screen.render does NOT call renderBackground automatically — invoke it explicitly.
        this.renderBackground(graphics);
        super.render(graphics, mouseX, mouseY, partialTick);
        final int left = this.panelLeft;
        final int top = this.panelTop;
        graphics.drawString(this.font, this.getTitle(), left + 8, top + 8, 0xFFFFFF, false);
        final Component mapInfo = Component.translatable("gui.frontmine.mapgenlib.map",
                this.activeMapId.isEmpty() ? "default" : this.activeMapId);
        graphics.drawString(this.font, mapInfo,
                left + this.panelW - 8 - this.font.width(mapInfo), top + 8, 0x90B0FF, false);
        graphics.drawString(this.font, Component.translatable("gui.frontmine.mapgenlib.count", this.entries.size()),
                left + 8, top + 19, 0xA0A0A0, false);
        if (this.entries.isEmpty() && this.editEntry == null) {
            final Component empty = Component.translatable("gui.frontmine.mapgenlib.empty");
            final String trimmed = this.font.plainSubstrByWidth(empty.getString(), this.panelW - 24);
            graphics.drawCenteredString(this.font, trimmed, left + this.panelW / 2,
                    (this.listTop + this.listBottom) / 2 - 4, 0x808080);
        }
        if (this.editEntry != null) {
            drawTrimmed(graphics, Component.translatable("gui.frontmine.mapgenlib.edit.title", this.editEntry.id()),
                    this.editX + 8, this.editY + 6, this.editW - 16, 0xFFD080);
            graphics.drawString(this.font, Component.translatable("gui.frontmine.mapgenlib.edit.zone"),
                    this.editX + 8, this.editY + 58, 0xFFE0E0E0, false);
        }
        if (this.infoEntry != null) {
            renderInfoOverlay(graphics);
        } else if (this.editEntry == null && this.canEdit && this.list != null) {
            // Row-button hover tooltips, drawn last so nothing overpaints them.
            for (final TemplateRow row : this.list.children()) {
                row.renderHoverTooltip(graphics, mouseX, mouseY);
            }
        }
    }

    private void renderInfoOverlay(final GuiGraphics graphics) {
        final LibraryEntry e = this.infoEntry;
        final int x = this.infoX;
        final int y = this.infoY;
        final int w = this.infoW;
        final int h = this.infoH;
        graphics.fill(x, y, x + w, y + h, 0xF8101418);
        graphics.fill(x, y, x + w, y + 1, 0xFF3A4A5A);
        graphics.fill(x, y + h - 1, x + w, y + h, 0xFF3A4A5A);
        graphics.fill(x, y, x + 1, y + h, 0xFF3A4A5A);
        graphics.fill(x + w - 1, y, x + w, y + h, 0xFF3A4A5A);
        final int textW = w - 16;
        graphics.drawString(this.font, Component.translatable("gui.frontmine.mapgenlib.info.title"),
                x + 8, y + 6, 0xFFD080, false);
        drawTrimmed(graphics, Component.translatable("gui.frontmine.mapgenlib.info.line1",
                e.id(), e.role().toUpperCase(Locale.ROOT), e.zone().isEmpty() ? "-" : e.zone()),
                x + 8, y + 18, textW, 0xFFE0E0E0);
        drawTrimmed(graphics, Component.translatable("gui.frontmine.mapgenlib.info.line2",
                e.sizeX(), e.sizeY(), e.sizeZ(), e.blockCount(), fmtWeight(e.weight()), e.quota()),
                x + 8, y + 30, textW, 0xFFE0E0E0);
        drawTrimmed(graphics, Component.translatable("gui.frontmine.mapgenlib.info.line3",
                e.boundsCount(), e.connectorCount(), e.entityCount(), e.subsystemCount()),
                x + 8, y + 42, textW, 0xFFE0E0E0);
        drawTrimmed(graphics, Component.translatable("gui.frontmine.mapgenlib.info.line4",
                e.landmarkName().isEmpty() ? "-" : e.landmarkName()),
                x + 8, y + 54, textW, 0xFFE0E0E0);
        drawTrimmed(graphics, Component.translatable("gui.frontmine.mapgenlib.info.close"),
                x + 8, y + 66, textW, 0x808080);
    }

    private void drawTrimmed(final GuiGraphics graphics, final Component text, final int x, final int y,
                             final int maxW, final int color) {
        graphics.drawString(this.font, this.font.plainSubstrByWidth(text.getString(), maxW), x, y, color, false);
    }

    private static String fmtWeight(final double weight) {
        return String.format(Locale.ROOT, "%.1f", weight);
    }

    private void drawRowBtn(final GuiGraphics g, final int x, final int y, final int w, final String text, final int color) {
        g.fill(x, y, x + w, y + BTN_H, 0x66202428);
        g.drawCenteredString(this.font, text, x + w / 2, y + 2, color);
    }

    // ------------------------------------------------------------------
    // Template list
    // ------------------------------------------------------------------

    private final class TemplateList extends ObjectSelectionList<TemplateRow> {
        TemplateList(final Minecraft mc, final int w, final int h, final int top, final int bottom, final int itemH) {
            super(mc, w, h, top, bottom, itemH);
            setRenderBackground(false);
            setRenderTopAndBottom(false);
        }

        @Override
        public int getRowWidth() {
            return this.width - 8;
        }

        @Override
        protected int getScrollbarPosition() {
            return this.x1 - 5;
        }

        // clearEntries/addEntry are protected in AbstractSelectionList; expose a rebuild inside the subclass.
        void rebuild(final List<LibraryEntry> newEntries) {
            clearEntries();
            for (final LibraryEntry e : newEntries) {
                addEntry(new TemplateRow(e));
            }
        }
    }

    private final class TemplateRow extends ObjectSelectionList.Entry<TemplateRow> {
        private final LibraryEntry entry;
        private int rowLeft;
        private int rowTop;
        private int rowWidth;

        TemplateRow(final LibraryEntry entry) {
            this.entry = entry;
        }

        private boolean armed() {
            return this.entry.id().equals(MapgenLibraryScreen.this.pendingRemoveId);
        }

        private int removeWidth() {
            return armed() ? REMOVE_CONFIRM_W : REMOVE_W;
        }

        private int removeX() {
            return this.rowLeft + this.rowWidth - BTN_GAP - removeWidth();
        }

        private int infoX() {
            return removeX() - BTN_GAP - INFO_W;
        }

        private int placeX() {
            return infoX() - BTN_GAP - PLACE_W;
        }

        private int bindX() {
            return placeX() - BTN_GAP - BIND_W;
        }

        private int editX() {
            return bindX() - BTN_GAP - EDIT_W;
        }

        @Override
        public void render(final GuiGraphics graphics, final int index, final int top, final int left,
                           final int width, final int height, final int mouseX, final int mouseY,
                           final boolean hovered, final float partialTick) {
            this.rowLeft = left;
            this.rowTop = top;
            this.rowWidth = width;
            if (armed()) {
                graphics.fill(left, top, left + width, top + height, 0x33FF5555);
            } else if (hovered) {
                graphics.fill(left, top, left + width, top + height, 0x22FFFFFF);
            }
            final int textW = width - 204;
            final String tagsPart = this.entry.socketTags() == null || this.entry.socketTags().isEmpty()
                    ? ""
                    : " " + Component.translatable("gui.frontmine.mapgenlib.tags",
                            String.join(",", this.entry.socketTags())).getString();
            final String line1 = this.entry.id() + " [" + this.entry.role().toUpperCase(Locale.ROOT) + "] "
                    + (this.entry.zone().isEmpty() ? "" : "zone='" + this.entry.zone() + "'") + tagsPart;
            graphics.drawString(MapgenLibraryScreen.this.font,
                    MapgenLibraryScreen.this.font.plainSubstrByWidth(line1, textW), left + 3, top + 3, 0xFFE0E0E0, false);
            final Component line2 = Component.translatable("gui.frontmine.mapgenlib.row.stats",
                    this.entry.sizeX(), this.entry.sizeY(), this.entry.sizeZ(),
                    this.entry.blockCount(), fmtWeight(this.entry.weight()));
            graphics.drawString(MapgenLibraryScreen.this.font,
                    MapgenLibraryScreen.this.font.plainSubstrByWidth(line2.getString(), textW),
                    left + 3, top + 15, 0x90A0B0, false);
            if (MapgenLibraryScreen.this.canEdit) {
                final int by = top + 8;
                drawRowBtn(graphics, placeX(), by, PLACE_W,
                        Component.translatable("gui.frontmine.mapgenlib.place").getString(), 0xFF55FF55);
                drawRowBtn(graphics, infoX(), by, INFO_W,
                        Component.translatable("gui.frontmine.mapgenlib.info").getString(), 0xFF55AAFF);
                // L1 (13.5): module-binding surface — per-kind transfer toggles for this template.
                drawRowBtn(graphics, bindX(), by, BIND_W,
                        Component.translatable("gui.frontmine.mapgenlib.bind").getString(), 0xFFDDAA55);
                drawRowBtn(graphics, editX(), by, EDIT_W,
                        Component.translatable("gui.frontmine.mapgenlib.edit").getString(), 0xFFAAFF);
                if (armed()) {
                    drawRowBtn(graphics, removeX(), by, REMOVE_CONFIRM_W,
                            Component.translatable("gui.frontmine.mapgenlib.remove.confirm").getString(), 0xFFFFAA00);
                } else {
                    drawRowBtn(graphics, removeX(), by, REMOVE_W, "X", 0xFFFF5555);
                }
            }
        }

        @Override
        public boolean mouseClicked(final double mouseX, final double mouseY, final int button) {
            if (button != 0 || !MapgenLibraryScreen.this.canEdit) {
                return false;
            }
            final int by = this.rowTop + 8;
            if (mouseY < by || mouseY > by + BTN_H) {
                return true;
            }
            final int rx = removeX();
            if (mouseX >= rx && mouseX <= rx + removeWidth()) {
                requestRemove(this.entry);
                return true;
            }
            final int ex = editX();
            if (mouseX >= ex && mouseX <= ex + EDIT_W) {
                MapgenLibraryScreen.this.pendingRemoveId = null;
                MapgenLibraryScreen.this.infoEntry = null;
                openEdit(this.entry);
                return true;
            }
            final int ix = infoX();
            if (mouseX >= ix && mouseX <= ix + INFO_W) {
                MapgenLibraryScreen.this.pendingRemoveId = null;
                final LibraryEntry open = MapgenLibraryScreen.this.infoEntry;
                MapgenLibraryScreen.this.infoEntry = open != null && open.id().equals(this.entry.id()) ? null : this.entry;
                return true;
            }
            final int px = placeX();
            if (mouseX >= px && mouseX <= px + PLACE_W) {
                placeTemplate(this.entry);
                return true;
            }
            final int bx = bindX();
            if (mouseX >= bx && mouseX <= bx + BIND_W) {
                MapgenLibraryScreen.this.pendingRemoveId = null;
                MapgenNetwork.sendToServer(new C2SMapgenBindingPacket(
                        C2SMapgenBindingPacket.ACTION_OPEN, this.entry.id(), "", false));
                return true;
            }
            return true;
        }

        @Override
        public Component getNarration() {
            return Component.literal(this.entry.id() + " [" + this.entry.role() + "]");
        }

        void renderHoverTooltip(final GuiGraphics graphics, final int mouseX, final int mouseY) {
            // Skip rows scrolled out of view (their cached geometry is stale).
            if (this.rowTop + ROW_H <= MapgenLibraryScreen.this.listTop
                    || this.rowTop >= MapgenLibraryScreen.this.listBottom) {
                return;
            }
            final int by = this.rowTop + 8;
            if (mouseY < by || mouseY > by + BTN_H) {
                return;
            }
            final int rx = removeX();
            if (mouseX >= rx && mouseX <= rx + removeWidth()) {
                graphics.renderTooltip(MapgenLibraryScreen.this.font,
                        Component.translatable("gui.frontmine.mapgenlib.remove.tooltip"), mouseX, mouseY);
                return;
            }
            final int px = placeX();
            if (mouseX >= px && mouseX <= px + PLACE_W) {
                graphics.renderTooltip(MapgenLibraryScreen.this.font,
                        Component.translatable("gui.frontmine.mapgenlib.place.tooltip"), mouseX, mouseY);
                return;
            }
            final int bx = bindX();
            if (mouseX >= bx && mouseX <= bx + BIND_W) {
                graphics.renderTooltip(MapgenLibraryScreen.this.font,
                        Component.translatable("gui.frontmine.mapgenlib.bind.tooltip"), mouseX, mouseY);
                return;
            }
            final int ex = editX();
            if (mouseX >= ex && mouseX <= ex + EDIT_W) {
                graphics.renderTooltip(MapgenLibraryScreen.this.font,
                        Component.translatable("gui.frontmine.mapgenlib.edit.tooltip"), mouseX, mouseY);
            }
        }
    }
}