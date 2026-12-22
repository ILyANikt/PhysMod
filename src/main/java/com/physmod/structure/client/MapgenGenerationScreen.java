package com.physmod.structure.client;

import com.physmod.mapgen.command.MapgenCommands;
import com.physmod.mapgen.model.LayoutMode;
import com.physmod.mapgen.model.TemplateRole;
import com.physmod.mapgen.network.C2SMapgenGenerationPacket;
import com.physmod.mapgen.network.MapgenNetwork;
import com.physmod.mapgen.network.S2COpenMapgenGenerationPacket;
import com.physmod.mapgen.network.S2COpenMapgenGenerationPacket.BudgetInfo;
import com.physmod.mapgen.network.S2COpenMapgenGenerationPacket.GenTemplate;
import com.physmod.mapgen.network.S2COpenMapgenGenerationPacket.LandmarkInfo;
import com.physmod.mapgen.network.S2COpenMapgenGenerationPacket.PlanInfo;
import com.physmod.mapgen.network.S2COpenMapgenGenerationPacket.ZoneInfo;
import com.physmod.network.C2SUpdateServerConfigPacket;
import com.physmod.network.C2SUpdateServerConfigPacket.ConfigEdit;
import com.physmod.network.ModNetwork;
import com.physmod.config.ServerConfigRegistry;
import com.physmod.util.EditorPermissions;
import com.mojang.blaze3d.platform.InputConstants;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.AbstractSliderButton;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.components.ObjectSelectionList;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import net.minecraft.util.Mth;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.function.Consumer;

/**
 * Detailed mapgen generation GUI (13.6 F5 + 13.8 control center, Creative-only): map selector + seed,
 * per-map budgets, layout mode + dead-end ban, pacing (the EXISTING [mapgen] blocksPerTick via the
 * validated server-config path), library weights/quotas + per-map overrides + variant groups, role/zone
 * quotas, zone summary + whitelist/weight/class editors, editable landmarks (add at the server-resolved
 * looked-at block / remove), map create/use/delete, and plan stats with decoded diagnostics.
 * Plan/Regen/Clear reuse the SAME server logic as the commands (shared entries); regen/clear are
 * hull-validated server-side. Two-click confirmation on destructive actions; in-place refresh preserves
 * drafts. Every mutation is a C2S action re-validated server-side — this screen never writes state.
 *
 * <p>Visual style follows {@link MapgenLibraryScreen}: solid dark panel (text never floats over the live
 * world), {@code isPauseScreen=false}, explicit {@code renderBackground}, section boxes, row-drawn
 * buttons with hit testing, and a centered modal value-editor overlay.
 */
public class MapgenGenerationScreen extends Screen {

    private static final int ROW_H = 28;
    private static final int BTN_H = 12;
    private static final int CELL_W = 26;
    private static final int CELL_GAP = 3;

    private static final int TAB_BUDGETS = 0;
    private static final int TAB_PACING = 1;
    private static final int TAB_TEMPLATES = 2;
    private static final int TAB_QUOTAS = 3;
    private static final int TAB_ZONES = 4;
    private static final int TAB_LANDMARKS = 5;
    private static final int TAB_PLAN = 6;
    private static final int TAB_MAPS = 7;
    private static final int TAB_COUNT = 8;

    // --- snapshot data (refreshed in place) ---
    private final List<GenTemplate> templates = new ArrayList<>();
    private final List<String> mapIds = new ArrayList<>();
    private String activeMapId = "";
    private String mapId = "";
    private BudgetInfo budgets = new BudgetInfo(64, 200000, 256, 4, false);
    private final List<ZoneInfo> zones = new ArrayList<>();
    private final List<LandmarkInfo> landmarks = new ArrayList<>();
    private final Map<String, Integer> roleQuotas = new LinkedHashMap<>();
    private final Map<String, Map<String, Integer>> zoneRoleQuotas = new LinkedHashMap<>();
    private final Map<String, Map<String, Integer>> zoneTemplateQuotas = new LinkedHashMap<>();
    @Nullable
    private PlanInfo plan;
    private int blocksPerTick = 256;
    private int pendingJobs;
    private final List<Component> variantWarnings = new ArrayList<>();
    // 13.8: layout / dead-end ban / zone rule detail (server-authoritative, refreshed in place).
    private String layoutMode = LayoutMode.DEFAULT.serialName();
    private boolean banDeadEnds;
    private final Map<String, String> zoneClasses = new LinkedHashMap<>();
    private final Map<String, Set<String>> zoneAllows = new LinkedHashMap<>();
    private final Map<String, Map<String, Double>> zoneWeights = new LinkedHashMap<>();

    // --- preserved drafts / UI state ---
    private int tab = TAB_BUDGETS;
    private String quotaZone = ""; // "" = global role quotas
    /** L-1 (13.6 audit): non-null = the zones tab shows this zone's per-template quota editor. */
    @Nullable
    private String zoneQuotaView;
    /** 13.8: non-null = the zones tab shows this zone's whitelist / weight-override editor. */
    @Nullable
    private String zoneAllowView;
    @Nullable
    private String zoneWeightView;
    @Nullable
    private String pendingConfirm; // "regen" / "clear" / "lm:<name>" / "map:<id>"
    @Nullable
    private EditTarget editTarget;
    private boolean canEdit;

    // --- geometry ---
    private int panelLeft;
    private int panelTop;
    private int panelW;
    private int panelH;
    private int contentTop;
    private int contentBottom;
    private int editX;
    private int editY;
    private int editW;
    private int editH;

    // --- widgets ---
    @Nullable
    private GenList list;
    @Nullable
    private EditBox seedBox;
    @Nullable
    private Button mapBtn;
    @Nullable
    private Button planBtn;
    @Nullable
    private Button regenBtn;
    @Nullable
    private Button clearBtn;
    @Nullable
    private PacingSlider pacingSlider;
    @Nullable
    private Button pacingApply;
    @Nullable
    private EditBox editBox;
    @Nullable
    private Button editApply;
    @Nullable
    private Button editCancel;
    private final Button[] tabButtons = new Button[TAB_COUNT];

    public MapgenGenerationScreen(final S2COpenMapgenGenerationPacket snapshot) {
        super(Component.translatable("gui.frontmine.mapgengen.title"));
        applySnapshot(snapshot);
    }

    private void applySnapshot(final S2COpenMapgenGenerationPacket s) {
        this.templates.clear();
        this.templates.addAll(s.templates());
        this.mapIds.clear();
        this.mapIds.addAll(s.mapIds());
        this.activeMapId = s.activeMapId() == null ? "" : s.activeMapId();
        this.mapId = s.mapId() == null ? "" : s.mapId();
        this.budgets = s.budgets();
        this.zones.clear();
        this.zones.addAll(s.zones());
        this.landmarks.clear();
        this.landmarks.addAll(s.landmarks());
        this.roleQuotas.clear();
        for (final var q : s.roleQuotas()) {
            this.roleQuotas.put(q.role(), q.quota());
        }
        this.zoneRoleQuotas.clear();
        for (final var q : s.zoneRoleQuotas()) {
            this.zoneRoleQuotas.computeIfAbsent(q.zone(), k -> new LinkedHashMap<>()).put(q.role(), q.quota());
        }
        this.zoneTemplateQuotas.clear();
        for (final var q : s.zoneTemplateQuotas()) {
            this.zoneTemplateQuotas.computeIfAbsent(q.zone(), k -> new LinkedHashMap<>()).put(q.templateId(), q.quota());
        }
        this.plan = s.plan();
        this.blocksPerTick = s.blocksPerTick();
        this.pendingJobs = s.pendingJobs();
        this.variantWarnings.clear();
        this.variantWarnings.addAll(s.variantWarnings());
        this.layoutMode = s.layoutMode() == null || s.layoutMode().isEmpty()
                ? LayoutMode.DEFAULT.serialName() : s.layoutMode();
        this.banDeadEnds = s.banDeadEnds();
        this.zoneClasses.clear();
        for (final var zc : s.zoneClasses()) {
            this.zoneClasses.put(zc.zone(), zc.cls());
        }
        this.zoneAllows.clear();
        for (final var za : s.zoneAllows()) {
            this.zoneAllows.computeIfAbsent(za.zone(), k -> new LinkedHashSet<>()).add(za.templateId());
        }
        this.zoneWeights.clear();
        for (final var zw : s.zoneWeights()) {
            this.zoneWeights.computeIfAbsent(zw.zone(), k -> new LinkedHashMap<>()).put(zw.templateId(), zw.weight());
        }
    }

    /** In-place refresh from the S2C opener — preserves seed text, tab, quota zone, slider draft, editor. */
    public void updateSnapshot(final S2COpenMapgenGenerationPacket s) {
        final String seedDraft = this.seedBox == null ? "" : this.seedBox.getValue();
        final double sliderDraft = this.pacingSlider == null ? Double.NaN : this.pacingSlider.rawValue();
        applySnapshot(s);
        if (this.seedBox != null) {
            this.seedBox.setValue(seedDraft);
        }
        if (this.pacingSlider != null && !Double.isNaN(sliderDraft)) {
            this.pacingSlider.setRaw(sliderDraft);
        }
        if (!this.quotaZone.isEmpty() && !zoneNames().contains(this.quotaZone)) {
            this.quotaZone = "";
        }
        if (this.zoneQuotaView != null && !zoneNames().contains(this.zoneQuotaView)) {
            this.zoneQuotaView = null; // zone removed server-side -> back to the zone list
        }
        if (this.zoneAllowView != null && !zoneNames().contains(this.zoneAllowView)) {
            this.zoneAllowView = null;
        }
        if (this.zoneWeightView != null && !zoneNames().contains(this.zoneWeightView)) {
            this.zoneWeightView = null;
        }
        rebuildList();
        refreshWidgetLabels();
    }

    @Override
    protected void init() {
        super.init();
        this.canEdit = EditorPermissions.canUseEditor(this.minecraft != null ? this.minecraft.player : null);
        this.panelW = Math.min(620, this.width - 20);
        this.panelH = Math.min(460, this.height - 20);
        this.panelLeft = (this.width - this.panelW) / 2;
        this.panelTop = (this.height - this.panelH) / 2;
        final int left = this.panelLeft;
        final int top = this.panelTop;

        // Header row 2: seed + randomize + map selector.
        final int hy = top + 18;
        this.seedBox = new EditBox(this.font, left + 44, hy, 96, 16, Component.translatable("gui.frontmine.mapgengen.seed"));
        this.seedBox.setMaxLength(20);
        this.seedBox.setHint(Component.translatable("gui.frontmine.mapgengen.seed.hint"));
        this.addRenderableWidget(this.seedBox);
        final Button randomBtn = Button.builder(Component.literal("\u2684"), b -> randomizeSeed())
                .bounds(left + 144, hy, 20, 16).build();
        randomBtn.setTooltip(Tooltip.create(Component.translatable("gui.frontmine.mapgengen.seed.random")));
        randomBtn.active = this.canEdit;
        this.addRenderableWidget(randomBtn);
        this.mapBtn = Button.builder(mapLabel(), b -> cycleMap())
                .bounds(left + this.panelW - 92, hy, 84, 16).build();
        this.mapBtn.active = this.canEdit && this.mapIds.size() > 1;
        this.mapBtn.setTooltip(Tooltip.create(Component.translatable("gui.frontmine.mapgengen.map.tooltip")));
        this.addRenderableWidget(this.mapBtn);

        // Tab row.
        final int ty = top + 38;
        final int tabW = (this.panelW - 16) / TAB_COUNT;
        for (int i = 0; i < TAB_COUNT; i++) {
            final int idx = i;
            this.tabButtons[i] = Button.builder(tabLabel(i), b -> switchTab(idx))
                    .bounds(left + 8 + i * tabW, ty, tabW - 2, 16).build();
            this.addRenderableWidget(this.tabButtons[i]);
        }

        this.contentTop = top + 58;
        this.contentBottom = top + this.panelH - 34;

        // Content list (templates / quotas / zones / landmarks).
        this.list = new GenList(this.minecraft, this.panelW - 16, this.contentBottom - this.contentTop,
                this.contentTop, this.contentBottom, ROW_H);
        this.list.setLeftPos(left + 8);
        this.addRenderableWidget(this.list);

        // Pacing widgets (visible only on the pacing tab).
        this.pacingSlider = new PacingSlider(left + 16, this.contentTop + 24, this.panelW - 32, 20, this.blocksPerTick);
        this.addRenderableWidget(this.pacingSlider);
        this.pacingApply = Button.builder(Component.translatable("gui.frontmine.mapgengen.pacing.apply"), b -> applyPacing())
                .bounds(left + 16, this.contentTop + 52, 90, 18).build();
        this.pacingApply.active = this.canEdit;
        this.addRenderableWidget(this.pacingApply);

        // Footer.
        final int fy = top + this.panelH - 26;
        this.planBtn = Button.builder(Component.translatable("gui.frontmine.mapgengen.plan"), b -> doPlan())
                .bounds(left + 8, fy, 64, 20).build();
        this.planBtn.active = this.canEdit;
        this.addRenderableWidget(this.planBtn);
        this.regenBtn = Button.builder(regenLabel(), b -> doRegen())
                .bounds(left + 76, fy, 70, 20).build();
        this.regenBtn.active = this.canEdit;
        this.addRenderableWidget(this.regenBtn);
        this.clearBtn = Button.builder(clearLabel(), b -> doClear())
                .bounds(left + 150, fy, 64, 20).build();
        this.clearBtn.active = this.canEdit;
        this.addRenderableWidget(this.clearBtn);
        final Button refreshBtn = Button.builder(Component.translatable("gui.frontmine.mapgengen.refresh"), b -> requestRefresh())
                .bounds(left + this.panelW - 156, fy, 70, 20).build();
        refreshBtn.active = this.canEdit;
        this.addRenderableWidget(refreshBtn);
        final Button doneBtn = Button.builder(Component.translatable("gui.frontmine.mapgengen.done"), b -> onClose())
                .bounds(left + this.panelW - 78, fy, 70, 20).build();
        this.addRenderableWidget(doneBtn);

        // Value-editor overlay geometry.
        this.editW = Math.min(300, this.panelW - 40);
        this.editH = 78;
        this.editX = left + (this.panelW - this.editW) / 2;
        this.editY = top + (this.panelH - this.editH) / 2;

        switchTab(this.tab);
        rebuildList();
    }

    private void refreshWidgetLabels() {
        if (this.mapBtn != null) {
            this.mapBtn.setMessage(mapLabel());
            this.mapBtn.active = this.canEdit && this.mapIds.size() > 1;
        }
        if (this.regenBtn != null) {
            this.regenBtn.setMessage(regenLabel());
        }
        if (this.clearBtn != null) {
            this.clearBtn.setMessage(clearLabel());
        }
        for (int i = 0; i < TAB_COUNT; i++) {
            if (this.tabButtons[i] != null) {
                this.tabButtons[i].setMessage(tabLabel(i));
            }
        }
    }

    // ------------------------------------------------------------------
    // Tabs / content switching
    // ------------------------------------------------------------------

    private void switchTab(final int idx) {
        this.tab = Mth.clamp(idx, 0, TAB_COUNT - 1);
        this.pendingConfirm = null;
        this.zoneQuotaView = null;
        this.zoneAllowView = null;
        this.zoneWeightView = null;
        updateContentVisibility();
        rebuildList();
        refreshWidgetLabels();
    }

    private void updateContentVisibility() {
        final boolean listTab = this.tab == TAB_TEMPLATES || this.tab == TAB_QUOTAS
                || this.tab == TAB_ZONES || this.tab == TAB_LANDMARKS || this.tab == TAB_MAPS;
        final boolean showList = listTab && !editorOpen();
        if (this.list != null) {
            // AbstractSelectionList has no `visible` flag — add/remove it as a renderable widget instead.
            this.removeWidget(this.list);
            if (showList) {
                this.addRenderableWidget(this.list);
            }
        }
        final boolean pacing = this.tab == TAB_PACING && !editorOpen();
        if (this.pacingSlider != null) {
            this.pacingSlider.visible = pacing;
        }
        if (this.pacingApply != null) {
            this.pacingApply.visible = pacing;
        }
    }

    private void rebuildList() {
        if (this.list != null) {
            this.list.rebuild();
        }
    }

    private Component tabLabel(final int idx) {
        final String key = switch (idx) {
            case TAB_BUDGETS -> "gui.frontmine.mapgengen.tab.budgets";
            case TAB_PACING -> "gui.frontmine.mapgengen.tab.pacing";
            case TAB_TEMPLATES -> "gui.frontmine.mapgengen.tab.templates";
            case TAB_QUOTAS -> "gui.frontmine.mapgengen.tab.quotas";
            case TAB_ZONES -> "gui.frontmine.mapgengen.tab.zones";
            case TAB_LANDMARKS -> "gui.frontmine.mapgengen.tab.landmarks";
            case TAB_PLAN -> "gui.frontmine.mapgengen.tab.plan";
            default -> "gui.frontmine.mapgengen.tab.maps";
        };
        final Component c = Component.translatable(key);
        return Component.literal(this.font == null ? c.getString()
                : this.font.plainSubstrByWidth(c.getString(), (this.panelW - 16) / TAB_COUNT - 8));
    }

    // ------------------------------------------------------------------
    // Actions (all re-validated server-side)
    // ------------------------------------------------------------------

    private void randomizeSeed() {
        if (this.seedBox != null) {
            this.seedBox.setValue(Long.toString(new Random().nextLong()));
        }
    }

    private long parseSeed() {
        if (this.seedBox == null) {
            return C2SMapgenGenerationPacket.SEED_FALLBACK;
        }
        final String text = this.seedBox.getValue().trim();
        if (text.isEmpty()) {
            return C2SMapgenGenerationPacket.SEED_FALLBACK;
        }
        try {
            return Long.parseLong(text);
        } catch (final NumberFormatException e) {
            return C2SMapgenGenerationPacket.SEED_FALLBACK;
        }
    }

    private void cycleMap() {
        if (!this.canEdit || this.mapIds.size() < 2) {
            return;
        }
        final int idx = this.mapIds.indexOf(this.activeMapId);
        final String next = this.mapIds.get((idx + 1) % this.mapIds.size());
        send(C2SMapgenGenerationPacket.ACTION_USE_MAP, next, "", "", "", "", 0, 0, 0, 0, 0,
                C2SMapgenGenerationPacket.SEED_FALLBACK);
    }

    private void doPlan() {
        if (!this.canEdit) {
            return;
        }
        this.pendingConfirm = null;
        send(C2SMapgenGenerationPacket.ACTION_PLAN, this.mapId, "", "", "", "", 0, 0, 0, 0, 0, parseSeed());
    }

    private void doRegen() {
        if (!this.canEdit) {
            return;
        }
        if ("regen".equals(this.pendingConfirm)) {
            this.pendingConfirm = null;
            send(C2SMapgenGenerationPacket.ACTION_REGEN, this.mapId, "", "", "", "", 0, 0, 0, 0, 0, parseSeed());
        } else {
            this.pendingConfirm = "regen";
        }
        refreshWidgetLabels();
    }

    private void doClear() {
        if (!this.canEdit) {
            return;
        }
        if ("clear".equals(this.pendingConfirm)) {
            this.pendingConfirm = null;
            send(C2SMapgenGenerationPacket.ACTION_CLEAR, this.mapId, "", "", "", "", 0, 0, 0, 0, 0,
                    C2SMapgenGenerationPacket.SEED_FALLBACK);
        } else {
            this.pendingConfirm = "clear";
        }
        refreshWidgetLabels();
    }

    private void requestRefresh() {
        if (!this.canEdit) {
            return;
        }
        this.pendingConfirm = null;
        send(C2SMapgenGenerationPacket.ACTION_REFRESH, this.mapId, "", "", "", "", 0, 0, 0, 0, 0,
                C2SMapgenGenerationPacket.SEED_FALLBACK);
    }

    /** Pacing edits the EXISTING [mapgen] blocksPerTick through the validated server-config path. */
    private void applyPacing() {
        if (!this.canEdit || this.pacingSlider == null) {
            return;
        }
        final ServerConfigRegistry.ConfigEntry entry = ServerConfigRegistry.get("mapgen.blocksPerTick");
        if (entry == null) {
            return;
        }
        final int value = this.pacingSlider.intValue();
        ModNetwork.sendToServer(new C2SUpdateServerConfigPacket(List.of(
                new ConfigEdit(entry.path(), entry.type().id(), value))));
        // The server re-syncs config; refresh the snapshot to show the authoritative value + pending jobs.
        requestRefresh();
    }

    private void send(final int action, final String mapId, final String id, final String zone, final String role,
                      final String group, final double weight, final int n1, final int n2, final int n3, final int n4,
                      final long seed) {
        MapgenNetwork.sendToServer(new C2SMapgenGenerationPacket(action, mapId, id, zone, role, group,
                weight, n1, n2, n3, n4, seed));
    }

    // --- value editor overlay ---

    private void openEditor(final String title, final String current, final boolean numeric, final Consumer<String> onApply) {
        this.editTarget = new EditTarget(title, numeric, onApply);
        if (this.editBox == null) {
            this.editBox = new EditBox(this.font, this.editX + 10, this.editY + 26, this.editW - 20, 16,
                    Component.translatable("gui.frontmine.mapgengen.edit.value"));
            this.editBox.setMaxLength(64);
            this.addRenderableWidget(this.editBox);
            this.editApply = Button.builder(Component.translatable("gui.frontmine.mapgengen.edit.apply"), b -> commitEdit())
                    .bounds(this.editX + 10, this.editY + 50, 80, 18).build();
            this.addRenderableWidget(this.editApply);
            this.editCancel = Button.builder(Component.translatable("gui.frontmine.mapgengen.edit.cancel"), b -> closeEditor())
                    .bounds(this.editX + this.editW - 90, this.editY + 50, 80, 18).build();
            this.addRenderableWidget(this.editCancel);
        }
        this.editBox.setValue(current);
        this.editBox.visible = true;
        this.editApply.visible = true;
        this.editCancel.visible = true;
        this.editBox.setFocused(true);
        this.setFocused(this.editBox);
        updateContentVisibility();
    }

    private void commitEdit() {
        if (this.editTarget == null || this.editBox == null) {
            closeEditor();
            return;
        }
        final String value = this.editBox.getValue().trim();
        final EditTarget target = this.editTarget;
        closeEditor();
        target.onApply.accept(value);
    }

    private void closeEditor() {
        this.editTarget = null;
        if (this.editBox != null) {
            this.editBox.visible = false;
            this.editBox.setFocused(false);
        }
        if (this.editApply != null) {
            this.editApply.visible = false;
        }
        if (this.editCancel != null) {
            this.editCancel.visible = false;
        }
        this.setFocused(null);
        updateContentVisibility();
    }

    private boolean editorOpen() {
        return this.editTarget != null;
    }

    // ------------------------------------------------------------------
    // Input
    // ------------------------------------------------------------------

    @Override
    public boolean mouseClicked(final double mouseX, final double mouseY, final int button) {
        if (editorOpen()) {
            if (mouseX >= this.editX && mouseX <= this.editX + this.editW
                    && mouseY >= this.editY && mouseY <= this.editY + this.editH) {
                return super.mouseClicked(mouseX, mouseY, button);
            }
            closeEditor();
            return true;
        }
        // Budgets tab: static "Edit" buttons (right column), rows 0-3 budgets + 4 layout + 5 dead-end ban.
        if (this.tab == TAB_BUDGETS && button == 0 && this.canEdit
                && mouseX >= this.panelLeft + this.panelW - 70 && mouseX <= this.panelLeft + this.panelW - 16) {
            final int row = (int) ((mouseY - this.contentTop) / 24);
            if (row >= 0 && row < 6 && mouseY >= this.contentTop && mouseY < this.contentTop + 144) {
                editBudget(row);
                return true;
            }
        }
        return super.mouseClicked(mouseX, mouseY, button);
    }

    @Override
    public boolean keyPressed(final int keyCode, final int scanCode, final int modifiers) {
        if (keyCode == InputConstants.KEY_ESCAPE && editorOpen()) {
            closeEditor();
            return true;
        }
        if (keyCode == InputConstants.KEY_RETURN && editorOpen()) {
            commitEdit();
            return true;
        }
        return super.keyPressed(keyCode, scanCode, modifiers);
    }

    @Override
    public boolean isPauseScreen() {
        return false;
    }

    /**
     * Drag fix (same proven pattern as {@code ServerConfigScreen}): delegate button-0 drags to the
     * focused widget (pacing slider handle / list scrollbar) before the default handling, so dragging
     * works in 1.20.1.
     */
    @Override
    public boolean mouseDragged(final double mouseX, final double mouseY, final int button,
                                final double dragX, final double dragY) {
        if (button == 0 && this.isDragging() && this.getFocused() != null
                && this.getFocused().mouseDragged(mouseX, mouseY, button, dragX, dragY)) {
            return true;
        }
        return super.mouseDragged(mouseX, mouseY, button, dragX, dragY);
    }

    // ------------------------------------------------------------------
    // Editing helpers
    // ------------------------------------------------------------------

    private void editBudget(final int row) {
        if (row == 4) {
            cycleLayout();
            return;
        }
        if (row == 5) {
            toggleDeadEndBan();
            return;
        }
        final int current = switch (row) {
            case 0 -> this.budgets.maxRooms();
            case 1 -> this.budgets.maxBlocks();
            case 2 -> this.budgets.maxRadius();
            default -> this.budgets.loopEdges();
        };
        final String title = Component.translatable(switch (row) {
            case 0 -> "gui.frontmine.mapgengen.budget.rooms";
            case 1 -> "gui.frontmine.mapgengen.budget.blocks";
            case 2 -> "gui.frontmine.mapgengen.budget.radius";
            default -> "gui.frontmine.mapgengen.budget.loops";
        }).getString();
        openEditor(title, Integer.toString(current), true, value -> {
            final int[] caps = {this.budgets.maxRooms(), this.budgets.maxBlocks(), this.budgets.maxRadius(), this.budgets.loopEdges()};
            final Integer parsed = parseInt(value);
            if (parsed == null) {
                return;
            }
            caps[row] = parsed;
            send(C2SMapgenGenerationPacket.ACTION_SET_BUDGETS, this.mapId, "", "", "", "", 0,
                    caps[0], caps[1], caps[2], caps[3], C2SMapgenGenerationPacket.SEED_FALLBACK);
        });
    }

    /** 13.8: cycles the per-map growth layout (DEFAULT → RADIAL → AXIAL); persisted server-side. */
    private void cycleLayout() {
        if (!this.canEdit) {
            return;
        }
        final LayoutMode current = LayoutMode.byName(this.layoutMode);
        final LayoutMode[] values = LayoutMode.values();
        final LayoutMode next = values[(current.ordinal() + 1) % values.length];
        send(C2SMapgenGenerationPacket.ACTION_SET_LAYOUT, this.mapId, next.serialName(), "", "", "",
                0, 0, 0, 0, 0, C2SMapgenGenerationPacket.SEED_FALLBACK);
    }

    /** 13.8: toggles the per-map dead-end ban (landmarks exempt); persisted server-side. */
    private void toggleDeadEndBan() {
        if (!this.canEdit) {
            return;
        }
        send(C2SMapgenGenerationPacket.ACTION_SET_DEADEND_BAN, this.mapId, "", "", "", "",
                0, this.banDeadEnds ? 0 : 1, 0, 0, 0, C2SMapgenGenerationPacket.SEED_FALLBACK);
    }

    private void cycleQuotaZone() {
        final List<String> names = zoneNames();
        if (names.isEmpty()) {
            this.quotaZone = "";
        } else if (this.quotaZone.isEmpty()) {
            this.quotaZone = names.get(0);
        } else {
            final int idx = names.indexOf(this.quotaZone);
            this.quotaZone = idx + 1 < names.size() ? names.get(idx + 1) : "";
        }
        rebuildList();
    }

    private List<String> zoneNames() {
        final List<String> names = new ArrayList<>();
        for (final ZoneInfo z : this.zones) {
            names.add(z.zone());
        }
        return names;
    }

    @Nullable
    private static Integer parseInt(final String s) {
        try {
            return Integer.parseInt(s.trim());
        } catch (final NumberFormatException e) {
            return null;
        }
    }

    @Nullable
    private static Double parseDouble(final String s) {
        try {
            final double d = Double.parseDouble(s.trim());
            return Double.isFinite(d) ? d : null;
        } catch (final NumberFormatException e) {
            return null;
        }
    }

    // ------------------------------------------------------------------
    // Rendering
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
        graphics.fill(l + 2, t, r - 2, t + 36, 0xFF1B2430);
        graphics.fill(l + 2, t + 36, r - 2, t + 37, 0xFF3A4A5A);
        drawSectionBox(graphics, l + 4, this.contentTop - 4, r - 4, this.contentBottom + 4);
        graphics.fill(l - 1, t - 1, r + 1, t, 0xFF3A4A5A);
        graphics.fill(l - 1, b, r + 1, b + 1, 0xFF3A4A5A);
        graphics.fill(l - 1, t, l, b, 0xFF3A4A5A);
        graphics.fill(r, t, r + 1, b, 0xFF3A4A5A);
        // Modal editor panel — drawn here (before widgets) so the EditBox/buttons render on top.
        if (editorOpen()) {
            final int x = this.editX;
            final int y = this.editY;
            final int w = this.editW;
            final int h = this.editH;
            graphics.fill(x, y, x + w, y + h, 0xF8101418);
            graphics.fill(x, y, x + w, y + 1, 0xFF3A4A5A);
            graphics.fill(x, y + h - 1, x + w, y + h, 0xFF3A4A5A);
            graphics.fill(x, y, x + 1, y + h, 0xFF3A4A5A);
            graphics.fill(x + w - 1, y, x + w, y + h, 0xFF3A4A5A);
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
        this.renderBackground(graphics);
        super.render(graphics, mouseX, mouseY, partialTick);
        final int left = this.panelLeft;
        final int top = this.panelTop;
        graphics.drawString(this.font, this.getTitle(), left + 8, top + 6, 0xFFFFFF, false);
        graphics.drawString(this.font, Component.translatable("gui.frontmine.mapgengen.seed"), left + 8, top + 22, 0xA0A0A0, false);
        final Component mapInfo = Component.translatable("gui.frontmine.mapgengen.map",
                this.activeMapId.isEmpty() ? "default" : this.activeMapId);
        graphics.drawString(this.font, mapInfo, left + this.panelW - 8 - this.font.width(mapInfo), top + 6, 0x90B0FF, false);

        if (editorOpen()) {
            // Modal: only the editor title is drawn over the panel (widgets already rendered by super).
            drawTrimmed(graphics, Component.literal(this.editTarget.title), this.editX + 10, this.editY + 8,
                    this.editW - 20, 0xFFD080);
            return;
        }
        switch (this.tab) {
            case TAB_BUDGETS -> renderBudgets(graphics);
            case TAB_PACING -> renderPacing(graphics);
            case TAB_PLAN -> renderPlan(graphics);
            default -> {
            }
        }
    }

    private void renderBudgets(final GuiGraphics graphics) {
        final int left = this.panelLeft;
        final String[] keys = {"gui.frontmine.mapgengen.budget.rooms", "gui.frontmine.mapgengen.budget.blocks",
                "gui.frontmine.mapgengen.budget.radius", "gui.frontmine.mapgengen.budget.loops"};
        final int[] vals = {this.budgets.maxRooms(), this.budgets.maxBlocks(), this.budgets.maxRadius(), this.budgets.loopEdges()};
        for (int i = 0; i < 4; i++) {
            final int y = this.contentTop + i * 24;
            graphics.drawString(this.font, Component.translatable(keys[i]), left + 16, y + 3, 0xFFE0E0E0, false);
            graphics.drawString(this.font, Integer.toString(vals[i]), left + 200, y + 3, 0x90B0FF, false);
            drawRowBtn(graphics, left + this.panelW - 70, y, 54,
                    Component.translatable("gui.frontmine.mapgengen.edit").getString(), 0xFF55AAFF);
        }
        // 13.8: layout mode (cycle) + dead-end ban (toggle), persisted per map.
        final int ly = this.contentTop + 4 * 24;
        graphics.drawString(this.font, Component.translatable("gui.frontmine.mapgengen.budget.layout"),
                left + 16, ly + 3, 0xFFE0E0E0, false);
        graphics.drawString(this.font, Component.translatable(LayoutMode.byName(this.layoutMode).translationKey()),
                left + 200, ly + 3, 0x90B0FF, false);
        drawRowBtn(graphics, left + this.panelW - 70, ly, 54,
                Component.translatable("gui.frontmine.mapgengen.edit").getString(), 0xFF55AAFF);
        final int dy = this.contentTop + 5 * 24;
        graphics.drawString(this.font, Component.translatable("gui.frontmine.mapgengen.budget.deadend"),
                left + 16, dy + 3, 0xFFE0E0E0, false);
        graphics.drawString(this.font, Component.translatable(this.banDeadEnds
                ? "gui.frontmine.mapgengen.ban.on" : "gui.frontmine.mapgengen.ban.off"),
                left + 200, dy + 3, this.banDeadEnds ? 0xFF8080 : 0x90B0FF, false);
        drawRowBtn(graphics, left + this.panelW - 70, dy, 54,
                Component.translatable("gui.frontmine.mapgengen.edit").getString(), 0xFF55AAFF);
        final Component note = Component.translatable(this.budgets.explicit()
                ? "gui.frontmine.mapgengen.budget.note_explicit" : "gui.frontmine.mapgengen.budget.note_config");
        drawTrimmed(graphics, note, left + 16, this.contentTop + 148, this.panelW - 32, 0x808080);
        drawTrimmed(graphics, Component.translatable("gui.frontmine.mapgengen.layout.note"),
                left + 16, this.contentTop + 162, this.panelW - 32, 0x808080);
    }

    private void renderPacing(final GuiGraphics graphics) {
        final int left = this.panelLeft;
        graphics.drawString(this.font, Component.translatable("gui.frontmine.mapgengen.pacing.title"),
                left + 16, this.contentTop + 4, 0xFFE0E0E0, false);
        graphics.drawString(this.font, Component.translatable("gui.frontmine.mapgengen.pacing.pending", this.pendingJobs),
                left + 16, this.contentTop + 80, 0x90B0FF, false);
        drawTrimmed(graphics, Component.translatable("gui.frontmine.mapgengen.pacing.note"),
                left + 16, this.contentTop + 96, this.panelW - 32, 0x808080);
        drawTrimmed(graphics, Component.translatable("gui.frontmine.mapgengen.pacing.perm"),
                left + 16, this.contentTop + 110, this.panelW - 32, 0x808080);
    }

    private void renderPlan(final GuiGraphics graphics) {
        final int left = this.panelLeft;
        int y = this.contentTop + 2;
        if (this.plan == null) {
            graphics.drawString(this.font, Component.translatable("gui.frontmine.mapgengen.plan.none"),
                    left + 16, y, 0x808080, false);
            return;
        }
        final PlanInfo p = this.plan;
        drawTrimmed(graphics, Component.translatable("gui.frontmine.mapgengen.plan.summary",
                p.seed(), p.nodes(), p.landmarks(), p.edges(), p.caps(), p.totalBlocks(),
                p.connected() ? "ok" : "FAIL"), left + 16, y, this.panelW - 32, 0xFFE0E0E0);
        y += 14;
        if (p.hasBbox() && y < this.contentBottom - 10) {
            drawTrimmed(graphics, Component.translatable("gui.frontmine.mapgengen.plan.bbox",
                    fmt(p.minX()), fmt(p.minY()), fmt(p.minZ()), fmt(p.maxX()), fmt(p.maxY()), fmt(p.maxZ())),
                    left + 16, y, this.panelW - 32, 0x90A0B0);
            y += 14;
        }
        // Decoded diagnostics — reuse the SAME renderer as /fm mapgen info/preview.
        for (final Component line : MapgenCommands.validationDiagnosticComponents(p.validationMessage(), null, p.edgesEmpty())) {
            if (y >= this.contentBottom - 10) {
                break;
            }
            drawTrimmed(graphics, line, left + 16, y, this.panelW - 32, 0xFFD080);
            y += 12;
        }
        if (!this.variantWarnings.isEmpty() && y < this.contentBottom - 20) {
            y += 4;
            drawTrimmed(graphics, Component.translatable("gui.frontmine.mapgengen.variant.header",
                    this.variantWarnings.size()), left + 16, y, this.panelW - 32, 0xFFAA00);
            y += 12;
            int shown = 0;
            for (final Component w : this.variantWarnings) {
                if (shown++ >= 4 || y > this.contentBottom - 12) {
                    break;
                }
                drawTrimmed(graphics, w, left + 16, y, this.panelW - 32, 0xC0A060);
                y += 11;
            }
        }
    }

    private void drawTrimmed(final GuiGraphics graphics, final Component text, final int x, final int y,
                             final int maxW, final int color) {
        graphics.drawString(this.font, this.font.plainSubstrByWidth(text.getString(), maxW), x, y, color, false);
    }

    private void drawRowBtn(final GuiGraphics g, final int x, final int y, final int w, final String text, final int color) {
        g.fill(x, y, x + w, y + BTN_H, 0x66202428);
        g.drawCenteredString(this.font, this.font.plainSubstrByWidth(text, w - 4), x + w / 2, y + 2, color);
    }

    private Component mapLabel() {
        final String id = this.activeMapId.isEmpty() ? "default" : this.activeMapId;
        final String text = Component.translatable("gui.frontmine.mapgengen.map", id).getString();
        return Component.literal(this.font == null ? text : this.font.plainSubstrByWidth(text, 76));
    }

    private Component regenLabel() {
        return Component.translatable("regen".equals(this.pendingConfirm)
                ? "gui.frontmine.mapgengen.regen.confirm" : "gui.frontmine.mapgengen.regen");
    }

    private Component clearLabel() {
        return Component.translatable("clear".equals(this.pendingConfirm)
                ? "gui.frontmine.mapgengen.clear.confirm" : "gui.frontmine.mapgengen.clear");
    }

    private static String fmt(final double v) {
        return String.format(Locale.ROOT, "%.1f", v);
    }

    private static String fmtW(final double v) {
        return String.format(Locale.ROOT, "%.2f", v);
    }

    // ------------------------------------------------------------------
    // Value-editor target
    // ------------------------------------------------------------------

    private static final class EditTarget {
        final String title;
        final boolean numeric;
        final Consumer<String> onApply;

        EditTarget(final String title, final boolean numeric, final Consumer<String> onApply) {
            this.title = title;
            this.numeric = numeric;
            this.onApply = onApply;
        }
    }

    // ------------------------------------------------------------------
    // Pacing slider (16..4096, integer steps)
    // ------------------------------------------------------------------

    private final class PacingSlider extends AbstractSliderButton {
        private static final double MIN = 16.0;
        private static final double MAX = 4096.0;

        PacingSlider(final int x, final int y, final int w, final int h, final int value) {
            super(x, y, w, h, Component.empty(), (Mth.clamp(value, MIN, MAX) - MIN) / (MAX - MIN));
            updateMessage();
        }

        int intValue() {
            return (int) Math.round(MIN + this.value * (MAX - MIN));
        }

        double rawValue() {
            return MIN + this.value * (MAX - MIN);
        }

        void setRaw(final double raw) {
            this.value = (Mth.clamp(raw, MIN, MAX) - MIN) / (MAX - MIN);
            updateMessage();
        }

        @Override
        protected void updateMessage() {
            setMessage(Component.translatable("gui.frontmine.mapgengen.pacing.slider", intValue()));
        }

        @Override
        protected void applyValue() {
            // Live preview only; the authoritative write happens on Apply (validated server-config path).
        }
    }

    // ------------------------------------------------------------------
    // Content list
    // ------------------------------------------------------------------

    private final class GenList extends ObjectSelectionList<GenRow> {
        GenList(final Minecraft mc, final int w, final int h, final int top, final int bottom, final int itemH) {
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

        void rebuild() {
            clearEntries();
            switch (MapgenGenerationScreen.this.tab) {
                case TAB_TEMPLATES -> {
                    for (final GenTemplate t : MapgenGenerationScreen.this.templates) {
                        addEntry(new GenRow(RowKind.TEMPLATE, t.id(), t));
                    }
                }
                case TAB_QUOTAS -> {
                    addEntry(new GenRow(RowKind.QUOTA_HEADER, "zone", null));
                    for (final TemplateRole role : TemplateRole.CYCLE) {
                        addEntry(new GenRow(RowKind.ROLE_QUOTA, role.serialName(), role));
                    }
                    addEntry(new GenRow(RowKind.ROLE_QUOTA, "unknown", TemplateRole.UNKNOWN));
                }
                case TAB_ZONES -> {
                    final String zq = MapgenGenerationScreen.this.zoneQuotaView;
                    if (zq == null) {
                        for (final ZoneInfo z : MapgenGenerationScreen.this.zones) {
                            addEntry(new GenRow(RowKind.ZONE, z.zone(), z));
                        }
                    } else {
                        // L-1: per-zone template-quota editor — header (click = back) + one row per
                        // library template, then any persisted quota whose template left the library.
                        addEntry(new GenRow(RowKind.ZONE_QUOTA_HEADER, zq, null));
                        final Map<String, Integer> quotas =
                                MapgenGenerationScreen.this.zoneTemplateQuotas.getOrDefault(zq, Map.of());
                        final java.util.LinkedHashSet<String> seen = new java.util.LinkedHashSet<>();
                        for (final GenTemplate t : MapgenGenerationScreen.this.templates) {
                            if (seen.add(t.id())) {
                                addEntry(new GenRow(RowKind.ZONE_TPL_QUOTA, t.id(), null));
                            }
                        }
                        for (final String id : quotas.keySet()) {
                            if (seen.add(id)) {
                                addEntry(new GenRow(RowKind.ZONE_TPL_QUOTA, id, null));
                            }
                        }
                    }
                }
                case TAB_LANDMARKS -> {
                    for (final LandmarkInfo l : MapgenGenerationScreen.this.landmarks) {
                        addEntry(new GenRow(RowKind.LANDMARK, l.name(), l));
                    }
                }
                default -> {
                }
            }
        }
    }

    private enum RowKind { TEMPLATE, ROLE_QUOTA, ZONE, LANDMARK, QUOTA_HEADER, ZONE_TPL_QUOTA, ZONE_QUOTA_HEADER }

    private final class GenRow extends ObjectSelectionList.Entry<GenRow> {
        private final RowKind kind;
        private final String key;
        @Nullable
        private final GenTemplate tpl;
        @Nullable
        private final ZoneInfo zone;
        @Nullable
        private final LandmarkInfo landmark;
        private int rowLeft;
        private int rowTop;
        private int rowWidth;

        GenRow(final RowKind kind, final String key, @Nullable final Object data) {
            this.kind = kind;
            this.key = key;
            this.tpl = data instanceof GenTemplate t ? t : null;
            this.zone = data instanceof ZoneInfo z ? z : null;
            this.landmark = data instanceof LandmarkInfo l ? l : null;
        }

        @Override
        public void render(final GuiGraphics graphics, final int index, final int top, final int left,
                           final int width, final int height, final int mouseX, final int mouseY,
                           final boolean hovered, final float partialTick) {
            this.rowLeft = left;
            this.rowTop = top;
            this.rowWidth = width;
            if (hovered && this.kind != RowKind.QUOTA_HEADER) {
                graphics.fill(left, top, left + width, top + height, 0x22FFFFFF);
            }
            switch (this.kind) {
                case TEMPLATE -> renderTemplate(graphics, left, top, width - 150);
                case ROLE_QUOTA -> renderRoleQuota(graphics, left, top);
                case ZONE -> renderZone(graphics, left, top, width - 160);
                case LANDMARK -> renderLandmark(graphics, left, top, width);
                case QUOTA_HEADER -> renderQuotaHeader(graphics, left, top, width);
                case ZONE_TPL_QUOTA -> renderZoneTplQuota(graphics, left, top);
                case ZONE_QUOTA_HEADER -> renderZoneQuotaHeader(graphics, left, top, width);
                default -> {
                }
            }
        }

        private void renderTemplate(final GuiGraphics g, final int left, final int top, final int textW) {
            final GenTemplate t = this.tpl;
            final String line1 = t.id() + " [" + t.role().toUpperCase(Locale.ROOT) + "] "
                    + (t.zone().isEmpty() ? "" : "zone='" + t.zone() + "'");
            g.drawString(MapgenGenerationScreen.this.font,
                    MapgenGenerationScreen.this.font.plainSubstrByWidth(line1, textW), left + 3, top + 3, 0xFFE0E0E0, false);
            final String ov = Double.isNaN(t.mapOverride()) ? "-" : fmtW(t.mapOverride());
            final String grp = t.variantGroup().isEmpty() ? "-" : t.variantGroup();
            final Component line2 = Component.translatable("gui.frontmine.mapgengen.row.template",
                    fmtW(t.weight()), t.quota(), ov, grp);
            g.drawString(MapgenGenerationScreen.this.font,
                    MapgenGenerationScreen.this.font.plainSubstrByWidth(line2.getString(), textW), left + 3, top + 15, 0x90A0B0, false);
            if (MapgenGenerationScreen.this.canEdit) {
                final int by = top + 8;
                int x = left + this.rowWidth - 4 * (CELL_W + CELL_GAP);
                drawRowBtn(g, x, by, CELL_W, "W", 0xFF55FF55);
                x += CELL_W + CELL_GAP;
                drawRowBtn(g, x, by, CELL_W, "Q", 0xFF55AAFF);
                x += CELL_W + CELL_GAP;
                drawRowBtn(g, x, by, CELL_W, "O", 0xFFDDAA55);
                x += CELL_W + CELL_GAP;
                drawRowBtn(g, x, by, CELL_W, "V", 0xFFAA55FF);
            }
        }

        private void renderRoleQuota(final GuiGraphics g, final int left, final int top) {
            final String zone = MapgenGenerationScreen.this.quotaZone;
            final int quota = zone.isEmpty()
                    ? MapgenGenerationScreen.this.roleQuotas.getOrDefault(this.key, 0)
                    : MapgenGenerationScreen.this.zoneRoleQuotas.getOrDefault(zone, Map.of()).getOrDefault(this.key, 0);
            g.drawString(MapgenGenerationScreen.this.font,
                    Component.translatable("gui.frontmine.mapgengen.row.role", this.key, quota).getString(),
                    left + 3, top + 9, 0xFFE0E0E0, false);
            if (MapgenGenerationScreen.this.canEdit) {
                drawRowBtn(g, left + this.rowWidth - CELL_W - 4, top + 8, CELL_W,
                        Component.translatable("gui.frontmine.mapgengen.edit").getString(), 0xFF55AAFF);
            }
        }

        private void renderZone(final GuiGraphics g, final int left, final int top, final int textW) {
            final ZoneInfo z = this.zone;
            g.drawString(MapgenGenerationScreen.this.font,
                    MapgenGenerationScreen.this.font.plainSubstrByWidth(z.zone(), textW), left + 3, top + 3, 0xFFE0E0E0, false);
            final Component line2 = Component.translatable("gui.frontmine.mapgengen.row.zone",
                    z.boxCount(), z.whitelistCount(), z.weightCount(), z.rooms(), z.blocks(), z.placedNodes(), z.placedBlocks());
            g.drawString(MapgenGenerationScreen.this.font,
                    MapgenGenerationScreen.this.font.plainSubstrByWidth(line2.getString(), textW), left + 3, top + 15, 0x90A0B0, false);
            if (MapgenGenerationScreen.this.canEdit) {
                final int by = top + 8;
                int x = left + this.rowWidth - 3 * (CELL_W + CELL_GAP) - 4;
                drawRowBtn(g, x, by, CELL_W, "R", 0xFF55FF55);
                x += CELL_W + CELL_GAP;
                drawRowBtn(g, x, by, CELL_W, "B", 0xFF55AAFF);
                x += CELL_W + CELL_GAP;
                drawRowBtn(g, x, by, CELL_W, "T", 0xFFAA55FF); // L-1: per-zone template quotas
            }
        }

        /** L-1 (13.6 audit): one template-quota row inside a zone's quota editor. */
        private void renderZoneTplQuota(final GuiGraphics g, final int left, final int top) {
            final String zone = MapgenGenerationScreen.this.zoneQuotaView;
            final int quota = zone == null ? 0
                    : MapgenGenerationScreen.this.zoneTemplateQuotas.getOrDefault(zone, Map.of()).getOrDefault(this.key, 0);
            g.drawString(MapgenGenerationScreen.this.font,
                    Component.translatable("gui.frontmine.mapgengen.row.zone_quota", this.key, quota).getString(),
                    left + 3, top + 9, 0xFFE0E0E0, false);
            if (MapgenGenerationScreen.this.canEdit) {
                drawRowBtn(g, left + this.rowWidth - CELL_W - 4, top + 8, CELL_W,
                        Component.translatable("gui.frontmine.mapgengen.edit").getString(), 0xFF55AAFF);
            }
        }

        /** L-1: header of the per-zone template-quota editor (click returns to the zone list). */
        private void renderZoneQuotaHeader(final GuiGraphics g, final int left, final int top, final int width) {
            final Component label = Component.translatable("gui.frontmine.mapgengen.zones.tpl_header", this.key);
            g.fill(left, top + 4, left + width - 4, top + 4 + BTN_H, 0x66202428);
            g.drawString(MapgenGenerationScreen.this.font,
                    MapgenGenerationScreen.this.font.plainSubstrByWidth(label.getString(), width - 12),
                    left + 6, top + 6, 0xFFDDAA55, false);
        }

        private void renderLandmark(final GuiGraphics g, final int left, final int top, final int width) {
            final LandmarkInfo l = this.landmark;
            final Component line = Component.translatable("gui.frontmine.mapgengen.row.landmark",
                    l.name(), l.templateId(), l.x(), l.y(), l.z(), l.rotDeg(), l.mirror());
            g.drawString(MapgenGenerationScreen.this.font,
                    MapgenGenerationScreen.this.font.plainSubstrByWidth(line.getString(), width - 8),
                    left + 3, top + 9, 0xC0C0C0, false);
        }

        private void renderQuotaHeader(final GuiGraphics g, final int left, final int top, final int width) {
            final String zone = MapgenGenerationScreen.this.quotaZone.isEmpty()
                    ? Component.translatable("gui.frontmine.mapgengen.quotas.global").getString()
                    : MapgenGenerationScreen.this.quotaZone;
            final Component label = Component.translatable("gui.frontmine.mapgengen.quotas.zone", zone);
            g.fill(left, top + 4, left + width - 4, top + 4 + BTN_H, 0x66202428);
            g.drawString(MapgenGenerationScreen.this.font,
                    MapgenGenerationScreen.this.font.plainSubstrByWidth(label.getString(), width - 12),
                    left + 6, top + 6, 0xFFDDAA55, false);
        }

        @Override
        public boolean mouseClicked(final double mouseX, final double mouseY, final int button) {
            if (button != 0 || !MapgenGenerationScreen.this.canEdit) {
                return false;
            }
            if (this.kind == RowKind.QUOTA_HEADER) {
                MapgenGenerationScreen.this.cycleQuotaZone();
                return true;
            }
            if (this.kind == RowKind.ZONE_QUOTA_HEADER) {
                MapgenGenerationScreen.this.closeZoneQuotas();
                return true;
            }
            if (this.kind == RowKind.LANDMARK) {
                return false;
            }
            final int by = this.rowTop + 8;
            if (mouseY < by || mouseY > by + BTN_H) {
                return true;
            }
            switch (this.kind) {
                case TEMPLATE -> {
                    final int base = this.rowLeft + this.rowWidth - 4 * (CELL_W + CELL_GAP);
                    if (mouseX < base) {
                        return true;
                    }
                    final int cell = (int) ((mouseX - base) / (CELL_W + CELL_GAP));
                    if (cell >= 0 && cell <= 3 && mouseX <= base + cell * (CELL_W + CELL_GAP) + CELL_W) {
                        editTemplateCell(this.tpl, cell);
                    }
                }
                case ROLE_QUOTA -> {
                    if (mouseX >= this.rowLeft + this.rowWidth - CELL_W - 4) {
                        editRoleQuota(this.key);
                    }
                }
                case ZONE -> {
                    final int base = this.rowLeft + this.rowWidth - 3 * (CELL_W + CELL_GAP) - 4;
                    if (mouseX >= base && mouseX < base + CELL_W) {
                        editZoneBudget(this.zone, true);
                    } else if (mouseX >= base + CELL_W + CELL_GAP && mouseX < base + 2 * CELL_W + CELL_GAP) {
                        editZoneBudget(this.zone, false);
                    } else if (mouseX >= base + 2 * (CELL_W + CELL_GAP)
                            && mouseX < base + 3 * CELL_W + 2 * CELL_GAP) {
                        MapgenGenerationScreen.this.openZoneQuotas(this.zone.zone());
                    }
                }
                case ZONE_TPL_QUOTA -> {
                    if (mouseX >= this.rowLeft + this.rowWidth - CELL_W - 4) {
                        MapgenGenerationScreen.this.editZoneTemplateQuota(this.key);
                    }
                }
                default -> {
                }
            }
            return true;
        }

        @Override
        public Component getNarration() {
            return Component.literal(this.key);
        }
    }

    // ------------------------------------------------------------------
    // Row edit dispatch
    // ------------------------------------------------------------------

    private void editTemplateCell(final GenTemplate t, final int cell) {
        switch (cell) {
            case 0 -> openEditor(Component.translatable("gui.frontmine.mapgengen.edit.lib_weight", t.id()).getString(),
                    fmtW(t.weight()), true, value -> {
                        final Double w = parseDouble(value);
                        if (w != null) {
                            send(C2SMapgenGenerationPacket.ACTION_SET_WEIGHT, this.mapId, t.id(), "", "", "",
                                    w, 0, 0, 0, 0, C2SMapgenGenerationPacket.SEED_FALLBACK);
                        }
                    });
            case 1 -> openEditor(Component.translatable("gui.frontmine.mapgengen.edit.lib_quota", t.id()).getString(),
                    Integer.toString(t.quota()), true, value -> {
                        final Integer q = parseInt(value);
                        if (q != null) {
                            send(C2SMapgenGenerationPacket.ACTION_SET_QUOTA, this.mapId, t.id(), "", "", "",
                                    0, q, 0, 0, 0, C2SMapgenGenerationPacket.SEED_FALLBACK);
                        }
                    });
            case 2 -> openEditor(Component.translatable("gui.frontmine.mapgengen.edit.override", t.id()).getString(),
                    Double.isNaN(t.mapOverride()) ? "" : fmtW(t.mapOverride()), true, value -> {
                        final Double w = parseDouble(value.isEmpty() ? "-1" : value);
                        if (w != null) {
                            send(C2SMapgenGenerationPacket.ACTION_SET_WEIGHT, this.mapId, t.id(), "", "", "",
                                    w, 0, 0, 0, 1, C2SMapgenGenerationPacket.SEED_FALLBACK);
                        }
                    });
            case 3 -> openEditor(Component.translatable("gui.frontmine.mapgengen.edit.variant", t.id()).getString(),
                    t.variantGroup(), false, value -> {
                        final String group = value.isEmpty() ? "-" : value;
                        send(C2SMapgenGenerationPacket.ACTION_SET_VARIANT_GROUP, this.mapId, t.id(), "", "", group,
                                0, 0, 0, 0, 0, C2SMapgenGenerationPacket.SEED_FALLBACK);
                    });
            default -> {
            }
        }
    }

    private void editRoleQuota(final String role) {
        final String zone = this.quotaZone;
        final int current = zone.isEmpty() ? this.roleQuotas.getOrDefault(role, 0)
                : this.zoneRoleQuotas.getOrDefault(zone, Map.of()).getOrDefault(role, 0);
        openEditor(Component.translatable("gui.frontmine.mapgengen.edit.role_quota", role,
                zone.isEmpty() ? Component.translatable("gui.frontmine.mapgengen.quotas.global").getString() : zone).getString(),
                Integer.toString(current), true, value -> {
                    final Integer q = parseInt(value);
                    if (q != null) {
                        send(C2SMapgenGenerationPacket.ACTION_SET_ROLE_QUOTA, this.mapId, "", zone, role, "",
                                0, q, 0, 0, 0, C2SMapgenGenerationPacket.SEED_FALLBACK);
                    }
                });
    }

    private void editZoneBudget(final ZoneInfo z, final boolean rooms) {
        final int current = rooms ? z.rooms() : z.blocks();
        openEditor(Component.translatable(rooms ? "gui.frontmine.mapgengen.edit.zone_rooms"
                : "gui.frontmine.mapgengen.edit.zone_blocks", z.zone()).getString(),
                Integer.toString(current), true, value -> {
                    final Integer n = parseInt(value);
                    if (n != null) {
                        final int r = rooms ? n : z.rooms();
                        final int b = rooms ? z.blocks() : n;
                        send(C2SMapgenGenerationPacket.ACTION_SET_ZONE_BUDGET, this.mapId, "", z.zone(), "", "",
                                0, r, b, 0, 0, C2SMapgenGenerationPacket.SEED_FALLBACK);
                    }
                });
    }

    // ------------------------------------------------------------------
    // L-1 (13.6 audit): per-zone template-quota editor (zones tab "T" button)
    // ------------------------------------------------------------------

    private void openZoneQuotas(final String zone) {
        this.zoneQuotaView = zone;
        rebuildList();
    }

    private void closeZoneQuotas() {
        this.zoneQuotaView = null;
        rebuildList();
    }

    /** Edits one zone->template quota through the EXISTING fully-gated ACTION_SET_ZONE_QUOTA path. */
    private void editZoneTemplateQuota(final String templateId) {
        final String zone = this.zoneQuotaView;
        if (zone == null) {
            return;
        }
        final int current = this.zoneTemplateQuotas.getOrDefault(zone, Map.of()).getOrDefault(templateId, 0);
        openEditor(Component.translatable("gui.frontmine.mapgengen.edit.zone_quota", templateId, zone).getString(),
                Integer.toString(current), true, value -> {
                    final Integer q = parseInt(value);
                    if (q != null) {
                        send(C2SMapgenGenerationPacket.ACTION_SET_ZONE_QUOTA, this.mapId, templateId, zone, "", "",
                                0, q, 0, 0, 0, C2SMapgenGenerationPacket.SEED_FALLBACK);
                    }
                });
    }
}
