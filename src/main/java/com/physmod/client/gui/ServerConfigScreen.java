package com.physmod.client.gui;

import com.physmod.config.ServerConfigRegistry;
import com.physmod.config.ServerConfigRegistry.ConfigEntry;
import com.physmod.network.C2SUpdateServerConfigPacket;
import com.physmod.network.C2SUpdateServerConfigPacket.ConfigEdit;
import com.physmod.network.ModNetwork;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.AbstractSliderButton;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.CycleButton;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.components.ObjectSelectionList;
import net.minecraft.client.gui.components.events.ContainerEventHandler;
import net.minecraft.client.gui.components.events.GuiEventListener;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import net.minecraft.util.FormattedCharSequence;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Round 7: in-game runtime editor for the FrontMine SERVER config ({@code frontmine-server.toml}).
 * Works on a dedicated multiplayer server (OP level 2), and on singleplayer / published-LAN hosts
 * (no OP needed). Dark theme after {@code SoundPlayerScreen}: {@code 0xF0202020} panel,
 * {@code 0xFF6A6A6A} border, standard {@code this.font}, {@code Component.translatable} everywhere.
 *
 * <p>Layout: title + connection/permission banner, a search {@link EditBox}, section tabs
 * (All / Physics / Punch / Handle / Rope / Push / Ambient Play), a scrolling
 * {@link ObjectSelectionList} of {@link ConfigRow}s, and a footer (Save &amp; Apply / Discard / Done)
 * with a live status line. Each row shows the localized key name + range subline, a value widget
 * (Boolean → {@link CycleButton}; Int/Double → {@link AbstractSliderButton} + exact {@link EditBox}),
 * a Reset-to-default button, a dirty indicator, and a full spec-comment tooltip on hover.
 *
 * <p>Edits are optimistic locally; <b>Save &amp; Apply</b> sends every dirty key in ONE
 * {@link C2SUpdateServerConfigPacket}. The server atomically writes the file, the existing
 * FileWatcher → {@code bake()} → {@code pushToClients()} pipeline re-syncs all players, and this GUI
 * reconciles non-dirty rows against the live values every tick (dirty rows clear once the server
 * confirms them). Read-only when not connected or without permission.
 *
 * <p><b>1.20.1 drag fix:</b> {@link #mouseDragged} delegates button-0 drags to the focused widget
 * first (the {@code SoundPlayerScreen:117-125} pattern) so slider handles and the list scrollbar drag
 * correctly.
 */
public class ServerConfigScreen extends Screen {

    private static final int ROW_HEIGHT = 38;
    private static final int LIST_TOP = 72;
    private static final int FOOTER_HEIGHT = 40;
    private static final double EPS = 1.0e-9;

    @Nullable
    private final Screen parent;
    private final Map<String, RowState> states = new LinkedHashMap<>();

    private ConfigList configList;
    private EditBox searchBox;
    private Button saveButton;
    private Button discardButton;
    private Button doneButton;
    private final List<Button> tabButtons = new ArrayList<>();
    private final List<String> tabSections = new ArrayList<>();

    private String activeSection = "all";
    private String searchText = "";
    private int listTop = LIST_TOP;
    private boolean suppressSearch;
    private boolean canEdit;
    private boolean savePending;
    private int savePendingTicks;
    private int appliedTicks;

    public ServerConfigScreen(@Nullable final Screen parent) {
        super(Component.translatable("gui.frontmine.server_config.title"));
        this.parent = parent;
        for (final ConfigEntry entry : ServerConfigRegistry.entries()) {
            this.states.put(entry.path(), new RowState(entry.live()));
        }
    }

    // ------------------------------------------------------------------
    // Lifecycle
    // ------------------------------------------------------------------

    @Override
    protected void init() {
        this.canEdit = computeCanEdit();

        // Search box (header).
        final int sw = Math.min(200, this.width - 40);
        this.searchBox = new EditBox(this.font, (this.width - sw) / 2, 32, sw, 16,
                Component.translatable("gui.frontmine.server_config.search"));
        this.searchBox.setHint(Component.translatable("gui.frontmine.server_config.search"));
        this.searchBox.setMaxLength(64);
        this.searchBox.setResponder(text -> {
            if (this.suppressSearch) {
                return;
            }
            this.searchText = text == null ? "" : text;
            if (!this.searchText.isBlank()) {
                this.activeSection = "all";
            }
            rebuildList();
            updateTabMessages();
        });
        // Suppress the search responder while restoring searchText in init(): setValue() fires the
        // responder synchronously, and configList is not constructed until below (NPE on /fmconfig).
        this.suppressSearch = true;
        this.searchBox.setValue(this.searchText);
        this.suppressSearch = false;
        this.addRenderableWidget(this.searchBox);

        // Section tabs: All + all registered spec sections (adaptive widths + 2-row fallback on narrow screens).
        this.tabButtons.clear();
        this.tabSections.clear();
        this.tabSections.add("all");
        this.tabSections.addAll(ServerConfigRegistry.SECTIONS);
        final int tabCount = this.tabSections.size();
        final int tabGap = 2;
        final int availW = Math.max(160, this.width - 20);
        final int[] naturalW = new int[tabCount];
        int sumNatural = 0;
        for (int i = 0; i < tabCount; i++) {
            final Component lbl = sectionLabel(this.tabSections.get(i));
            naturalW[i] = Math.max(28, this.font.width(lbl) + 10);
            sumNatural += naturalW[i];
        }
        final int singleRowTotal = sumNatural + (tabCount - 1) * tabGap;
        if (singleRowTotal <= availW) {
            this.listTop = LIST_TOP;
            final int extraPerTab = Math.min(12, (availW - singleRowTotal) / tabCount);
            int totalW = 0;
            for (int i = 0; i < tabCount; i++) {
                naturalW[i] += extraPerTab;
                totalW += naturalW[i];
            }
            totalW += (tabCount - 1) * tabGap;
            int x = (this.width - totalW) / 2;
            for (int i = 0; i < tabCount; i++) {
                final String section = this.tabSections.get(i);
                final Button tab = Button.builder(sectionLabel(section), b -> selectTab(section))
                        .bounds(x, 52, naturalW[i], 16).build();
                this.tabButtons.add(tab);
                this.addRenderableWidget(tab);
                x += naturalW[i] + tabGap;
            }
        } else {
            // Narrow window: split cleanly into 2 centered rows so tabs never overflow screen bounds.
            this.listTop = LIST_TOP + 18;
            final int firstRowCount = (tabCount + 1) / 2;
            layoutTabRow(0, firstRowCount, 52, availW, tabGap);
            layoutTabRow(firstRowCount, tabCount, 70, availW, tabGap);
        }
        updateTabMessages();

        // Scrolling key list.
        final int listWidth = this.width - 20;
        final int listBottom = this.height - FOOTER_HEIGHT;
        this.configList = new ConfigList(this.minecraft, listWidth, listBottom - this.listTop,
                this.listTop, listBottom, ROW_HEIGHT);
        this.configList.setLeftPos(10);
        this.addRenderableWidget(this.configList);
        rebuildList();

        // Footer buttons.
        final int bwSave = 110;
        final int bwDiscard = 80;
        final int bwDone = 60;
        final int gap = 8;
        final int total = bwSave + bwDiscard + bwDone + 2 * gap;
        final int sx = (this.width - total) / 2;
        final int by = this.height - 30;
        this.saveButton = Button.builder(Component.translatable("gui.frontmine.server_config.save"), b -> save())
                .bounds(sx, by, bwSave, 20).build();
        this.discardButton = Button.builder(Component.translatable("gui.frontmine.server_config.discard"), b -> discard())
                .bounds(sx + bwSave + gap, by, bwDiscard, 20).build();
        this.doneButton = Button.builder(Component.translatable("gui.frontmine.server_config.done"), b -> onClose())
                .bounds(sx + bwSave + gap + bwDiscard + gap, by, bwDone, 20).build();
        this.saveButton.active = this.canEdit && dirtyCount() > 0;
        this.discardButton.active = dirtyCount() > 0;
        this.addRenderableWidget(this.saveButton);
        this.addRenderableWidget(this.discardButton);
        this.addRenderableWidget(this.doneButton);
    }

    private void layoutTabRow(final int fromIndex, final int toIndex, final int y,
                              final int availW, final int gap) {
        final int count = toIndex - fromIndex;
        if (count <= 0) {
            return;
        }
        final int tw = Math.max(24, (availW - (count - 1) * gap) / count);
        final int totalW = count * tw + (count - 1) * gap;
        int x = (this.width - totalW) / 2;
        for (int i = fromIndex; i < toIndex; i++) {
            final String section = this.tabSections.get(i);
            final Button tab = Button.builder(sectionLabel(section), b -> selectTab(section))
                    .bounds(x, y, tw, 16).build();
            this.tabButtons.add(tab);
            this.addRenderableWidget(tab);
            x += tw + gap;
        }
    }

    @Override
    public void tick() {
        super.tick();
        this.searchBox.tick();
        // S1 (round-7 audit): row EditBoxes live inside ConfigRow (not screen children), so tick them
        // here to animate the caret blink.
        for (final ConfigRow row : this.configList.children()) {
            if (row.editBox != null) {
                row.editBox.tick();
            }
        }
        this.canEdit = computeCanEdit();

        // Reconcile against the live authoritative values: non-dirty rows track the server; dirty rows
        // clear once the server confirms them (after Save & Apply → file write → S2C re-sync → bake).
        for (final ConfigEntry entry : ServerConfigRegistry.entries()) {
            final RowState st = this.states.get(entry.path());
            final double live = entry.live();
            if (!st.dirty) {
                st.pending = live;
            } else if (Math.abs(st.pending - live) <= EPS * Math.max(1.0, Math.abs(live))) {
                st.dirty = false;
            }
        }
        if (this.savePending) {
            this.savePendingTicks++;
            if (dirtyCount() == 0) {
                this.savePending = false;
                this.appliedTicks = 60;
            } else if (this.savePendingTicks > 100) {
                // No sync confirmation within 5s (rejected edit / cooldown / lost packet): stop showing
                // "Applying…" — the server's chat feedback explains the rejection; rows stay dirty.
                this.savePending = false;
            }
        }
        if (this.appliedTicks > 0) {
            this.appliedTicks--;
        }
        syncAllRows();
        this.saveButton.active = this.canEdit && dirtyCount() > 0;
        this.discardButton.active = dirtyCount() > 0;
    }

    @Override
    public void onClose() {
        this.minecraft.setScreen(this.parent);
    }

    /**
     * B6-style drag fix (see {@code SoundPlayerScreen}): delegate button-0 drags to the focused widget
     * (slider handle / list scrollbar) before the default handling, so dragging works in 1.20.1.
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
    // Rendering
    // ------------------------------------------------------------------

    @Override
    public void render(final GuiGraphics graphics, final int mouseX, final int mouseY, final float partialTick) {
        this.renderBackground(graphics);

        // Dark list panel + gray border (SoundPlayerScreen aesthetic).
        final int lx = 10;
        final int lt = this.listTop;
        final int lr = this.width - 10;
        final int lb = this.height - FOOTER_HEIGHT;
        graphics.fill(lx, lt, lr, lb, 0xF0202020);
        graphics.fill(lx, lt, lr, lt + 1, 0xFF6A6A6A);
        graphics.fill(lx, lb - 1, lr, lb, 0xFF6A6A6A);
        graphics.fill(lx, lt, lx + 1, lb, 0xFF6A6A6A);
        graphics.fill(lr - 1, lt, lr, lb, 0xFF6A6A6A);

        super.render(graphics, mouseX, mouseY, partialTick);

        // Header text.
        graphics.drawCenteredString(this.font, this.title, this.width / 2, 8, 0xFFFFFF);
        graphics.drawCenteredString(this.font, bannerText(), this.width / 2, 20, bannerColor());

        // Empty-search placeholder.
        if (this.configList.children().isEmpty()) {
            graphics.drawCenteredString(this.font,
                    Component.translatable("gui.frontmine.server_config.no_results"),
                    this.width / 2, (this.listTop + lb) / 2 - 4, 0x808080);
        }

        // Footer status.
        graphics.drawCenteredString(this.font, statusText(), this.width / 2, this.height - 46, 0xA0A0A0);

        // Full spec-comment tooltip for the hovered row (suppressed while dragging).
        if (!this.isDragging()) {
            final ConfigRow row = this.configList.rowAt(mouseX, mouseY);
            if (row != null) {
                graphics.renderTooltip(this.font, row.tooltip, mouseX, mouseY);
            }
        }
    }

    private Component bannerText() {
        final Minecraft mc = Minecraft.getInstance();
        if (mc.level == null) {
            return Component.translatable("gui.frontmine.server_config.banner.disconnected");
        }
        if (!this.canEdit) {
            return Component.translatable("gui.frontmine.server_config.banner.readonly");
        }
        return Component.translatable("gui.frontmine.server_config.banner.editable");
    }

    private int bannerColor() {
        final Minecraft mc = Minecraft.getInstance();
        if (mc.level == null) {
            return 0xFFA0A0A0;
        }
        return this.canEdit ? 0xFF55FF55 : 0xFFFFAA00;
    }

    private Component statusText() {
        if (!this.canEdit) {
            return Component.translatable("gui.frontmine.server_config.status.readonly");
        }
        if (this.savePending) {
            return Component.translatable("gui.frontmine.server_config.status.applying");
        }
        if (this.appliedTicks > 0) {
            return Component.translatable("gui.frontmine.server_config.status.applied");
        }
        final int dirty = dirtyCount();
        if (dirty > 0) {
            return Component.translatable("gui.frontmine.server_config.status.unsaved", dirty);
        }
        return Component.translatable("gui.frontmine.server_config.status.uptodate");
    }

    // ------------------------------------------------------------------
    // Actions
    // ------------------------------------------------------------------

    private void selectTab(final String section) {
        this.activeSection = section;
        this.searchText = "";
        this.suppressSearch = true;
        this.searchBox.setValue("");
        this.suppressSearch = false;
        rebuildList();
        updateTabMessages();
    }

    private void updateTabMessages() {
        for (int i = 0; i < this.tabButtons.size(); i++) {
            final String section = this.tabSections.get(i);
            final Component label = sectionLabel(section);
            this.tabButtons.get(i).setMessage(section.equals(this.activeSection)
                    ? label.copy().withStyle(net.minecraft.ChatFormatting.UNDERLINE) : label);
        }
    }

    private void save() {
        if (!this.canEdit) {
            return;
        }
        final List<ConfigEdit> edits = new ArrayList<>();
        for (final ConfigEntry entry : ServerConfigRegistry.entries()) {
            final RowState st = this.states.get(entry.path());
            if (st.dirty) {
                edits.add(new ConfigEdit(entry.path(), entry.type().id(), st.pending));
            }
        }
        if (edits.isEmpty()) {
            return;
        }
        ModNetwork.sendToServer(new C2SUpdateServerConfigPacket(edits));
        this.savePending = true;
        this.savePendingTicks = 0;
    }

    private void discard() {
        for (final ConfigEntry entry : ServerConfigRegistry.entries()) {
            final RowState st = this.states.get(entry.path());
            st.pending = entry.live();
            st.dirty = false;
        }
        syncAllRows();
    }

    private int dirtyCount() {
        int n = 0;
        for (final RowState st : this.states.values()) {
            if (st.dirty) {
                n++;
            }
        }
        return n;
    }

    private boolean computeCanEdit() {
        final Minecraft mc = Minecraft.getInstance();
        return mc.level != null && mc.player != null
                && (mc.hasSingleplayerServer() || mc.player.hasPermissions(2));
    }

    // ------------------------------------------------------------------
    // List building / reconciliation
    // ------------------------------------------------------------------

    private void rebuildList() {
        if (this.configList == null) {
            return;
        }
        this.configList.clearRows();
        final String q = this.searchText.toLowerCase(Locale.ROOT);
        final boolean searching = !q.isBlank();
        final String section = searching ? "all" : this.activeSection;
        for (final ConfigEntry entry : ServerConfigRegistry.entries()) {
            if (!section.equals("all") && !entry.section().equals(section)) {
                continue;
            }
            if (searching) {
                final String name = Component.translatable(keyLang(entry.path())).getString().toLowerCase(Locale.ROOT);
                if (!entry.path().toLowerCase(Locale.ROOT).contains(q) && !name.contains(q)) {
                    continue;
                }
            }
            this.configList.addRow(new ConfigRow(entry));
        }
    }

    private void syncAllRows() {
        for (final ConfigRow row : this.configList.children()) {
            row.syncFromState();
        }
    }

    private static String keyLang(final String path) {
        return "gui.frontmine.server_config.key." + path;
    }

    private static Component sectionLabel(final String section) {
        return Component.translatable("gui.frontmine.server_config.section." + section);
    }

    private static double clamp(final double v, final double min, final double max) {
        return Math.max(min, Math.min(max, v));
    }

    /** Plain, non-scientific number formatting for labels / edit boxes. */
    static String fmt(final double v) {
        if (v == Math.rint(v) && Math.abs(v) < 1.0e15) {
            return Long.toString((long) v);
        }
        return java.math.BigDecimal.valueOf(v).stripTrailingZeros().toPlainString();
    }

    @Nullable
    private static Double tryParse(final String s) {
        if (s == null || s.isBlank()) {
            return null;
        }
        try {
            final double d = Double.parseDouble(s.trim());
            return Double.isFinite(d) ? d : null;
        } catch (final NumberFormatException e) {
            return null;
        }
    }

    /** Per-key optimistic GUI state, persisted across list rebuilds (tab / search changes). */
    private static final class RowState {
        double pending;
        boolean dirty;

        RowState(final double pending) {
            this.pending = pending;
        }
    }

    // ------------------------------------------------------------------
    // List
    // ------------------------------------------------------------------

    private final class ConfigList extends ObjectSelectionList<ConfigRow> {
        ConfigList(final Minecraft minecraft, final int width, final int height, final int top, final int bottom, final int itemHeight) {
            super(minecraft, width, height, top, bottom, itemHeight);
            setRenderBackground(false);
            setRenderTopAndBottom(false);
        }

        void addRow(final ConfigRow row) {
            addEntry(row);
        }

        void clearRows() {
            clearEntries();
        }

        @Nullable
        ConfigRow rowAt(final double x, final double y) {
            return getEntryAtPosition(x, y);
        }

        @Override
        public int getRowWidth() {
            return this.width - 16;
        }

        @Override
        protected int getScrollbarPosition() {
            return this.x1 - 6;
        }
    }

    // ------------------------------------------------------------------
    // Row
    // ------------------------------------------------------------------

    /**
     * One key row. Implements {@link ContainerEventHandler} so the embedded widgets (slider / edit box
     * / cycle / reset) receive mouse + keyboard events through the list's focus delegation — the
     * vanilla pattern for interactive {@code ObjectSelectionList} rows.
     */
    private final class ConfigRow extends ObjectSelectionList.Entry<ConfigRow> implements ContainerEventHandler {
        final ConfigEntry entry;
        final RowState state;
        final List<GuiEventListener> children = new ArrayList<>();
        final List<FormattedCharSequence> tooltip;
        GuiEventListener focused;
        boolean dragging;
        boolean suppressEdit;
        double lastSynced = Double.NaN;
        boolean lastRo;

        @Nullable
        ValueSlider slider;
        @Nullable
        EditBox editBox;
        @Nullable
        CycleButton<Boolean> cycle;
        final Button resetBtn;

        ConfigRow(final ConfigEntry entry) {
            this.entry = entry;
            this.state = ServerConfigScreen.this.states.get(entry.path());
            this.tooltip = ServerConfigScreen.this.font.split(Component.literal(entry.comment()), 220);
            this.lastRo = !ServerConfigScreen.this.canEdit;

            this.resetBtn = Button.builder(Component.translatable("gui.frontmine.server_config.reset"), b -> resetValue())
                    .bounds(0, 0, 34, 18).build();
            this.children.add(this.resetBtn);

            if (entry.isBoolean()) {
                this.cycle = CycleButton.booleanBuilder(
                                Component.translatable("gui.frontmine.server_config.on"),
                                Component.translatable("gui.frontmine.server_config.off"))
                        .withInitialValue(this.state.pending >= 0.5)
                        .displayOnlyValue()
                        .create(0, 0, 64, 18, Component.empty(), (btn, val) -> {
                            this.state.pending = val ? 1.0 : 0.0;
                            this.state.dirty = true;
                        });
                this.children.add(this.cycle);
            } else {
                this.editBox = new EditBox(ServerConfigScreen.this.font, 0, 0, 46, 16, Component.empty());
                this.editBox.setMaxLength(24);
                this.editBox.setFilter(s -> s.matches("[0-9eE+\\-.]*"));
                this.editBox.setResponder(this::onEditTyped);
                this.children.add(this.editBox);
                this.slider = new ValueSlider(0, 0, 84, 18);
                this.children.add(this.slider);
            }
            syncFromState();
        }

        private void resetValue() {
            this.state.pending = this.entry.defaultValue();
            this.state.dirty = Math.abs(this.state.pending - this.entry.live())
                    > EPS * Math.max(1.0, Math.abs(this.entry.live()));
            this.lastSynced = Double.NaN;
            syncFromState();
        }

        private void onEditTyped(final String text) {
            if (this.suppressEdit) {
                return;
            }
            final Double parsed = tryParse(text);
            if (parsed == null) {
                return;
            }
            final double clamped = clamp(parsed, this.entry.min(), this.entry.max());
            final double v = this.entry.type() == ServerConfigRegistry.ValueType.INT
                    ? (double) Math.round(clamped) : clamped;
            this.state.pending = v;
            this.state.dirty = true;
            if (this.slider != null) {
                this.slider.setFromState(v);
            }
        }

        double toSlider(final double v) {
            final double r = this.entry.max() - this.entry.min();
            return r <= 0 ? 0 : clamp((v - this.entry.min()) / r, 0, 1);
        }

        double fromSlider(final double s) {
            return this.entry.min() + s * (this.entry.max() - this.entry.min());
        }

        double snap(final double raw) {
            if (this.entry.type() == ServerConfigRegistry.ValueType.INT) {
                return clamp((double) Math.round(raw), this.entry.min(), this.entry.max());
            }
            final double step = this.entry.step();
            if (step <= 0) {
                return clamp(raw, this.entry.min(), this.entry.max());
            }
            final double snapped = this.entry.min() + Math.round((raw - this.entry.min()) / step) * step;
            return clamp(snapped, this.entry.min(), this.entry.max());
        }

        /** Pushes the shared state into the widgets, skipping any widget the user is actively editing. */
        void syncFromState() {
            final boolean ro = !ServerConfigScreen.this.canEdit;
            if (this.state.pending == this.lastSynced && ro == this.lastRo) {
                return;
            }
            this.lastSynced = this.state.pending;
            this.lastRo = ro;
            this.resetBtn.active = !ro;
            if (this.entry.isBoolean()) {
                if (this.cycle != null) {
                    this.cycle.active = !ro;
                    this.cycle.setValue(this.state.pending >= 0.5);
                }
            } else {
                if (this.slider != null) {
                    this.slider.active = !ro;
                    if (!this.slider.editing) {
                        this.slider.setFromState(this.state.pending);
                    }
                }
                if (this.editBox != null) {
                    this.editBox.setEditable(!ro);
                    if (!this.editBox.isFocused()) {
                        final String text = fmt(this.state.pending);
                        if (!this.editBox.getValue().equals(text)) {
                            this.suppressEdit = true;
                            this.editBox.setValue(text);
                            this.suppressEdit = false;
                        }
                    }
                }
            }
        }

        @Override
        public void render(final GuiGraphics graphics, final int index, final int top, final int left,
                           final int width, final int height, final int mouseX, final int mouseY,
                           final boolean hovered, final float partialTick) {
            final int rowRight = left + width - 2;
            final int bg = this.state.dirty ? 0x33FFAA00 : (hovered ? 0x22FFFFFF : 0x18000000);
            graphics.fill(left, top, rowRight, top + height - 2, bg);

            final int rx = rowRight - 4;
            this.resetBtn.setX(rx - 34);
            this.resetBtn.setY(top + 10);
            int nameRight;
            if (this.entry.isBoolean()) {
                if (this.cycle != null) {
                    this.cycle.setX(rx - 34 - 4 - 64);
                    this.cycle.setY(top + 10);
                    this.cycle.render(graphics, mouseX, mouseY, partialTick);
                    nameRight = this.cycle.getX() - 6;
                } else {
                    nameRight = rx - 40;
                }
            } else {
                if (this.editBox != null) {
                    this.editBox.setX(rx - 34 - 4 - 46);
                    this.editBox.setY(top + 11);
                    this.editBox.render(graphics, mouseX, mouseY, partialTick);
                }
                if (this.slider != null) {
                    this.slider.setX((this.editBox != null ? this.editBox.getX() : rx - 84) - 4 - 84);
                    this.slider.setY(top + 10);
                    this.slider.render(graphics, mouseX, mouseY, partialTick);
                    nameRight = this.slider.getX() - 6;
                } else {
                    nameRight = rx - 90;
                }
            }
            this.resetBtn.render(graphics, mouseX, mouseY, partialTick);

            final int nameW = Math.max(20, nameRight - (left + 4));
            String name = Component.translatable(keyLang(this.entry.path())).getString();
            if (this.state.dirty) {
                name = name + " *";
            }
            name = ServerConfigScreen.this.font.plainSubstrByWidth(name, nameW);
            graphics.drawString(ServerConfigScreen.this.font, name, left + 4, top + 5,
                    this.state.dirty ? 0xFFFFAA00 : 0xFFFFFFFF, false);
            final String sub = this.entry.isBoolean()
                    ? Component.translatable("gui.frontmine.server_config.bool_range").getString()
                    : Component.translatable("gui.frontmine.server_config.range",
                            fmt(this.entry.min()), fmt(this.entry.max())).getString();
            graphics.drawString(ServerConfigScreen.this.font,
                    ServerConfigScreen.this.font.plainSubstrByWidth(sub, nameW), left + 4, top + 19, 0xFF909090, false);
        }

        // --- ContainerEventHandler: delegate input to the embedded widgets ---

        @Override
        public List<? extends GuiEventListener> children() {
            return this.children;
        }

        @Override
        public GuiEventListener getFocused() {
            return this.focused;
        }

        @Override
        public void setFocused(final GuiEventListener listener) {
            this.focused = listener;
        }

        @Override
        public boolean isDragging() {
            return this.dragging;
        }

        @Override
        public void setDragging(final boolean dragging) {
            this.dragging = dragging;
        }

        @Override
        public boolean mouseClicked(final double mouseX, final double mouseY, final int button) {
            return ContainerEventHandler.super.mouseClicked(mouseX, mouseY, button);
        }

        @Override
        public boolean mouseReleased(final double mouseX, final double mouseY, final int button) {
            return ContainerEventHandler.super.mouseReleased(mouseX, mouseY, button);
        }

        @Override
        public boolean mouseDragged(final double mouseX, final double mouseY, final int button, final double dragX, final double dragY) {
            return ContainerEventHandler.super.mouseDragged(mouseX, mouseY, button, dragX, dragY);
        }

        @Override
        public boolean charTyped(final char codePoint, final int modifiers) {
            return ContainerEventHandler.super.charTyped(codePoint, modifiers);
        }

        @Override
        public boolean keyPressed(final int keyCode, final int scanCode, final int modifiers) {
            return ContainerEventHandler.super.keyPressed(keyCode, scanCode, modifiers);
        }

        @Override
        public Component getNarration() {
            return Component.translatable(keyLang(this.entry.path()));
        }

        /** Numeric slider with step snapping; writes the shared row state on every value change. */
        private final class ValueSlider extends AbstractSliderButton {
            boolean editing;

            ValueSlider(final int x, final int y, final int w, final int h) {
                super(x, y, w, h, Component.empty(), toSlider(ConfigRow.this.state.pending));
                updateMessage();
            }

            void setFromState(final double v) {
                this.value = toSlider(v);
                updateMessage();
            }

            @Override
            public void onClick(final double mouseX, final double mouseY) {
                this.editing = true;
                super.onClick(mouseX, mouseY);
            }

            @Override
            public void onRelease(final double mouseX, final double mouseY) {
                this.editing = false;
                super.onRelease(mouseX, mouseY);
            }

            @Override
            protected void updateMessage() {
                setMessage(Component.literal(fmt(snap(fromSlider(this.value)))));
            }

            @Override
            protected void applyValue() {
                final double v = snap(fromSlider(this.value));
                ConfigRow.this.state.pending = v;
                ConfigRow.this.state.dirty = true;
                if (ConfigRow.this.editBox != null && !ConfigRow.this.editBox.isFocused()) {
                    ConfigRow.this.suppressEdit = true;
                    ConfigRow.this.editBox.setValue(fmt(v));
                    ConfigRow.this.suppressEdit = false;
                }
            }
        }
    }
}
