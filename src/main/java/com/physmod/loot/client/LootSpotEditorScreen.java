package com.physmod.loot.client;

import com.physmod.config.PhysModServerConfig;
import com.physmod.loot.data.LootPoolEntry;
import com.physmod.loot.data.LootSpotMode;
import com.physmod.loot.entity.LootSpotEntity;
import com.physmod.loot.network.C2SEditLootSpotPacket;
import com.physmod.loot.network.LootNetwork;
import com.physmod.loot.network.S2COpenLootSpotEditorPacket;
import com.physmod.util.EditorPermissions;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.AbstractSliderButton;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.components.ObjectSelectionList;
import net.minecraft.client.gui.components.events.ContainerEventHandler;
import net.minecraft.client.gui.components.events.GuiEventListener;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import net.minecraft.util.Mth;
import net.minecraft.world.item.ItemStack;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;

/**
 * Full dark-themed ({@code 0xF0202020} / {@code 0xFF6A6A6A}) editor GUI for {@link LootSpotEntity}.
 *
 * <p>Three tabs:
 * <ol>
 *   <li><b>Transform</b>: sliders + exact {@link EditBox}es for Yaw/Pitch/Roll/Scale, X/Y/Z nudge
 *       buttons ({@code ±0.25 / ±0.05}), 3D Gizmo switch, and Reset.</li>
 *   <li><b>Loot &amp; Timer</b>: Mode toggle ({@code Loot Spot / Showcase}), {@code Min:Sec}
 *       respawn timer, {@code Empty Weight}, {@code LootTable}, scrollable weighted pool list
 *       ({@link ObjectSelectionList} with item icons, weight {@code -/+}, delete {@code ×}), and
 *       {@code + Add from Inventory} (or Showcase item picker).</li>
 *   <li><b>Marker</b>: HEX {@code Ring Color} box + 6 colored swatches + {@code Default (-1)},
 *       {@code Charge Ticks} ({@code -1} = Default), {@code Ring Radius} ({@code 0} = Default),
 *       and per-spot {@code Glowing Ring} ON/OFF toggle.</li>
 * </ol>
 * Footer: {@code Copy}, {@code Paste}, {@code Respawn}, {@code Delete}, {@code Save & Apply},
 * {@code Done}.
 */
public class LootSpotEditorScreen extends Screen {

    private static final int TAB_TRANSFORM = 0;
    private static final int TAB_LOOT = 1;
    private static final int TAB_MARKER = 2;

    private static final int[] COLOR_SWATCHES = {
            0x55FFFF, // Cyan
            0xFFCC33, // Gold
            0x44FF66, // Emerald
            0xFF4455, // Crimson
            0xCC66FF, // Violet
            0xFFFFFF  // White
    };

    private final LootEditorDraft draft;
    private int activeTab = TAB_TRANSFORM;

    private int panelL;
    private int panelT;
    private int panelW;
    private int panelH;
    private int contentT;
    private int contentB;

    private final List<EditBox> activeEditBoxes = new ArrayList<>();
    private final List<FloatSlider> activeSliders = new ArrayList<>();

    // Tab buttons
    private Button tabTransformBtn;
    private Button tabLootBtn;
    private Button tabMarkerBtn;

    // Footer buttons
    private Button pasteBtn;
    private Button deleteBtn;
    private int deleteConfirmTicks = 0;

    // Status feedback
    @Nullable
    private Component statusMsg;
    private int statusColor = 0xFF88FF88;
    private int statusTicks = 0;

    // Tab 0 (Transform)
    private boolean suppressFieldSync = false;
    @Nullable private FloatSlider yawSlider;
    @Nullable private FloatSlider pitchSlider;
    @Nullable private FloatSlider rollSlider;
    @Nullable private FloatSlider scaleSlider;
    @Nullable private EditBox yawBox;
    @Nullable private EditBox pitchBox;
    @Nullable private EditBox rollBox;
    @Nullable private EditBox scaleBox;

    // Tab 1 (Loot & Timer)
    @Nullable private Button modeBtn;
    @Nullable private Button respawnModeBtn;
    @Nullable private EditBox minBox;
    @Nullable private EditBox secBox;
    @Nullable private EditBox emptyWeightBox;
    @Nullable private EditBox lootTableBox;
    @Nullable private PoolList poolList;
    private int lootTableRowY;
    private int poolListTop;
    private int poolListBottom;
    private int showcaseSlotX;
    private int showcaseSlotY;

    // Tab 2 (Marker)
    @Nullable private EditBox colorBox;
    @Nullable private EditBox chargeBox;
    @Nullable private EditBox radiusBox;
    @Nullable private Button ringToggleBtn;
    private int colorPreviewX;
    private int colorPreviewY;

    public LootSpotEditorScreen(final S2COpenLootSpotEditorPacket pkt) {
        this(new LootEditorDraft(pkt));
    }

    LootSpotEditorScreen(final LootEditorDraft draft) {
        super(Component.translatable("gui.frontmine.loot.editor.title"));
        this.draft = draft;
    }

    @Override
    public boolean isPauseScreen() {
        return false;
    }

    // ------------------------------------------------------------------
    // Layout / Init
    // ------------------------------------------------------------------

    @Override
    protected void init() {
        if (this.minecraft != null && !EditorPermissions.canUseEditor(this.minecraft.player)) {
            this.minecraft.setScreen(null);
            return;
        }
        this.activeEditBoxes.clear();
        this.activeSliders.clear();
        this.yawSlider = null;
        this.pitchSlider = null;
        this.rollSlider = null;
        this.scaleSlider = null;
        this.yawBox = null;
        this.pitchBox = null;
        this.rollBox = null;
        this.scaleBox = null;
        this.modeBtn = null;
        this.respawnModeBtn = null;
        this.minBox = null;
        this.secBox = null;
        this.emptyWeightBox = null;
        this.lootTableBox = null;
        this.poolList = null;
        this.colorBox = null;
        this.chargeBox = null;
        this.radiusBox = null;
        this.ringToggleBtn = null;

        this.panelW = Math.min(356, Math.max(300, this.width - 16));
        this.panelH = Math.min(264, Math.max(222, this.height - 12));
        this.panelL = (this.width - this.panelW) / 2;
        this.panelT = (this.height - this.panelH) / 2;
        this.contentT = this.panelT + 42;
        this.contentB = this.panelT + this.panelH - 32;

        // Top 3 tabs
        final int tabGap = 4;
        final int innerW = this.panelW - 16;
        final int tabW = (innerW - 2 * tabGap) / 3;
        final int tabY = this.panelT + 20;
        this.tabTransformBtn = Button.builder(tabLabel("gui.frontmine.loot.tab.transform", this.activeTab == TAB_TRANSFORM),
                b -> switchTab(TAB_TRANSFORM)).bounds(this.panelL + 8, tabY, tabW, 18).build();
        this.tabLootBtn = Button.builder(tabLabel("gui.frontmine.loot.tab.loot", this.activeTab == TAB_LOOT),
                b -> switchTab(TAB_LOOT)).bounds(this.panelL + 8 + tabW + tabGap, tabY, tabW, 18).build();
        this.tabMarkerBtn = Button.builder(tabLabel("gui.frontmine.loot.tab.marker", this.activeTab == TAB_MARKER),
                b -> switchTab(TAB_MARKER)).bounds(this.panelL + 8 + 2 * (tabW + tabGap), tabY, tabW, 18).build();
        this.addRenderableWidget(this.tabTransformBtn);
        this.addRenderableWidget(this.tabLootBtn);
        this.addRenderableWidget(this.tabMarkerBtn);

        switch (this.activeTab) {
            case TAB_TRANSFORM -> initTransformTab();
            case TAB_LOOT -> initLootTab();
            case TAB_MARKER -> initMarkerTab();
            default -> initTransformTab();
        }

        initFooter();
    }

    private static Component tabLabel(final String key, final boolean selected) {
        final Component base = Component.translatable(key);
        return selected ? base.copy().withStyle(ChatFormatting.YELLOW, ChatFormatting.UNDERLINE) : base;
    }

    private void switchTab(final int newTab) {
        if (this.activeTab == newTab) {
            return;
        }
        commitVisibleEdits();
        this.activeTab = newTab;
        this.rebuildWidgets();
    }

    private void initTransformTab() {
        final int left = this.panelL + 10;
        final int right = this.panelL + this.panelW - 10;
        final int labelW = 42;
        final int boxW = 48;
        final int gap = 4;
        final int sliderX = left + labelW;
        final int sliderW = Math.max(80, right - sliderX - boxW - gap);
        final int boxX = sliderX + sliderW + gap;

        int y = this.contentT + 2;

        // Yaw (-180..180)
        this.yawBox = createNumberBox(boxX, y + 1, boxW, fmt1(this.draft.yaw), text -> {
            final Float val = tryParseFloat(text);
            if (val != null) {
                this.draft.yaw = LootEditorDraft.normalizeAngle(val);
                if (this.yawSlider != null && !this.yawSlider.dragging) {
                    this.yawSlider.setValueDirect(this.draft.yaw);
                }
            }
        });
        this.yawSlider = addSlider(sliderX, y, sliderW, -180.0f, 180.0f, 1.0f, this.draft.yaw, "°", v -> {
            this.draft.yaw = LootEditorDraft.normalizeAngle(v);
            syncBox(this.yawBox, fmt1(this.draft.yaw));
        });
        y += 22;

        // Pitch (-180..180)
        this.pitchBox = createNumberBox(boxX, y + 1, boxW, fmt1(this.draft.pitch), text -> {
            final Float val = tryParseFloat(text);
            if (val != null) {
                this.draft.pitch = LootEditorDraft.normalizeAngle(val);
                if (this.pitchSlider != null && !this.pitchSlider.dragging) {
                    this.pitchSlider.setValueDirect(this.draft.pitch);
                }
            }
        });
        this.pitchSlider = addSlider(sliderX, y, sliderW, -180.0f, 180.0f, 1.0f, this.draft.pitch, "°", v -> {
            this.draft.pitch = LootEditorDraft.normalizeAngle(v);
            syncBox(this.pitchBox, fmt1(this.draft.pitch));
        });
        y += 22;

        // Roll (-180..180)
        this.rollBox = createNumberBox(boxX, y + 1, boxW, fmt1(this.draft.roll), text -> {
            final Float val = tryParseFloat(text);
            if (val != null) {
                this.draft.roll = LootEditorDraft.normalizeAngle(val);
                if (this.rollSlider != null && !this.rollSlider.dragging) {
                    this.rollSlider.setValueDirect(this.draft.roll);
                }
            }
        });
        this.rollSlider = addSlider(sliderX, y, sliderW, -180.0f, 180.0f, 1.0f, this.draft.roll, "°", v -> {
            this.draft.roll = LootEditorDraft.normalizeAngle(v);
            syncBox(this.rollBox, fmt1(this.draft.roll));
        });
        y += 22;

        // Scale (0.1..5.0)
        this.scaleBox = createNumberBox(boxX, y + 1, boxW, fmt2(this.draft.scale), text -> {
            final Float val = tryParseFloat(text);
            if (val != null) {
                this.draft.scale = Mth.clamp(val, LootSpotEntity.MIN_SCALE, LootSpotEntity.MAX_SCALE);
                if (this.scaleSlider != null && !this.scaleSlider.dragging) {
                    this.scaleSlider.setValueDirect(this.draft.scale);
                }
            }
        });
        this.scaleSlider = addSlider(sliderX, y, sliderW,
                LootSpotEntity.MIN_SCALE, LootSpotEntity.MAX_SCALE, 0.05f, this.draft.scale, "x", v -> {
                    this.draft.scale = Mth.clamp(v, LootSpotEntity.MIN_SCALE, LootSpotEntity.MAX_SCALE);
                    syncBox(this.scaleBox, fmt2(this.draft.scale));
                });
        y += 24;

        // X / Y / Z position nudge rows (left) + 3D Gizmo & Reset buttons (right)
        final int btnW = 34;
        final int btnGap = 2;
        final int nudgeStartX = left + 56;
        addNudgeRow(nudgeStartX, y, btnW, btnGap, d -> this.draft.x += d);
        addNudgeRow(nudgeStartX, y + 18, btnW, btnGap, d -> this.draft.y += d);
        addNudgeRow(nudgeStartX, y + 36, btnW, btnGap, d -> this.draft.z += d);

        final int actionX = nudgeStartX + 4 * btnW + 3 * btnGap + 6;
        final int actionW = Math.max(66, right - actionX);
        this.addRenderableWidget(Button.builder(Component.translatable("gui.frontmine.loot.open_gizmo"),
                        b -> openGizmo())
                .bounds(actionX, y + 4, actionW, 20).build());
        this.addRenderableWidget(Button.builder(Component.translatable("gui.frontmine.loot.reset_transform"),
                        b -> resetTransform())
                .bounds(actionX, y + 28, actionW, 20).build());
    }

    private void addNudgeRow(final int startX, final int y, final int btnW, final int gap,
                             final Consumer<Double> nudge) {
        final double[] steps = {-0.25, -0.05, 0.05, 0.25};
        final String[] labels = {"-.25", "-.05", "+.05", "+.25"};
        int x = startX;
        for (int i = 0; i < steps.length; i++) {
            final double delta = steps[i];
            this.addRenderableWidget(Button.builder(Component.literal(labels[i]), b -> nudge.accept(delta))
                    .bounds(x, y, btnW, 16).build());
            x += btnW + gap;
        }
    }

    private void initLootTab() {
        final int left = this.panelL + 10;
        final int right = this.panelL + this.panelW - 10;
        int y = this.contentT + 2;

        // Row 1: Mode button + Min/Sec + Empty Weight
        final LootSpotMode mode = LootSpotMode.byOrdinal(this.draft.mode);
        this.modeBtn = Button.builder(modeLabel(mode), b -> toggleMode())
                .bounds(left, y, 96, 18).build();
        this.addRenderableWidget(this.modeBtn);

        final int totalSecs = this.draft.respawnTicks / 20;
        final int mins = totalSecs / 60;
        final int secs = totalSecs % 60;

        this.minBox = createIntBox(left + 112, y + 1, 34, 4, Integer.toString(mins), v -> syncTimerFromBoxes());
        this.secBox = createIntBox(left + 154, y + 1, 24, 2, Integer.toString(secs), v -> syncTimerFromBoxes());
        this.emptyWeightBox = createIntBox(right - 38, y + 1, 38, 6, Integer.toString(this.draft.emptyWeight),
                v -> this.draft.emptyWeight = Math.max(0, v));

        y += 22;

        // Row 2: 3-state Respawn Mode cycle button (Timer -> Command-only -> Infinite)
        this.respawnModeBtn = Button.builder(respawnModeLabel(this.draft.infinite, this.draft.manualRespawn),
                        b -> cycleRespawnMode())
                .bounds(left, y, Math.min(220, right - left), 18).build();
        this.addRenderableWidget(this.respawnModeBtn);

        y += 21;

        // Row 3: LootTable EditBox
        this.lootTableRowY = y;
        final int tableX = left + 58;
        final int tableW = Math.max(80, right - tableX);
        this.lootTableBox = new EditBox(this.font, tableX, y, tableW, 16,
                Component.translatable("gui.frontmine.loot.loot_table"));
        this.lootTableBox.setMaxLength(128);
        this.lootTableBox.setHint(Component.literal("minecraft:chests/..."));
        this.lootTableBox.setValue(this.draft.lootTableId);
        this.lootTableBox.setResponder(s -> this.draft.lootTableId = s == null ? "" : s.trim());
        this.addRenderableWidget(this.lootTableBox);
        this.activeEditBoxes.add(this.lootTableBox);

        y += 20;

        if (mode == LootSpotMode.SHOWCASE) {
            this.showcaseSlotX = left + 8;
            this.showcaseSlotY = y + 14;
            this.addRenderableWidget(Button.builder(Component.translatable("gui.frontmine.loot.pick_showcase"),
                            b -> openShowcasePicker())
                    .bounds(left + 34, y + 13, 130, 20).build());
            this.addRenderableWidget(Button.builder(Component.translatable("gui.frontmine.loot.clear"),
                            b -> this.draft.showcaseItem = ItemStack.EMPTY)
                    .bounds(left + 168, y + 13, 54, 20).build());
        } else {
            final int addBtnH = 18;
            final int listTop = y + 2;
            final int listBottom = Math.max(listTop + 36, this.contentB - addBtnH - 4);
            this.poolListTop = listTop;
            this.poolListBottom = listBottom;
            this.poolList = new PoolList(this.minecraft, right - left, listBottom - listTop, listTop, listBottom, 22);
            this.poolList.setLeftPos(left);
            this.addRenderableWidget(this.poolList);
            rebuildPoolRows();

            final Button addBtn = Button.builder(Component.translatable("gui.frontmine.loot.add_from_inventory"),
                            b -> openPoolPicker())
                    .bounds(left, listBottom + 3, 152, addBtnH).build();
            addBtn.active = this.draft.pool.size() < LootSpotEntity.MAX_POOL_ENTRIES;
            this.addRenderableWidget(addBtn);
        }

        updateRespawnModeState();
    }

    private void initMarkerTab() {
        final int left = this.panelL + 10;
        int y = this.contentT + 6;

        // Row 1: Ring Color HEX + live preview + Default(-1)
        final String hexVal = this.draft.ringColor < 0 ? ""
                : String.format(Locale.ROOT, "%06X", this.draft.ringColor & 0xFFFFFF);
        this.colorBox = new EditBox(this.font, left + 106, y + 1, 66, 16,
                Component.translatable("gui.frontmine.loot.ring_color"));
        this.colorBox.setMaxLength(7);
        this.colorBox.setHint(Component.literal("Default"));
        this.colorBox.setFilter(s -> s.matches("[#0-9a-fA-F\\-]*"));
        this.colorBox.setValue(hexVal);
        this.colorBox.setResponder(this::onColorTyped);
        this.addRenderableWidget(this.colorBox);
        this.activeEditBoxes.add(this.colorBox);

        this.colorPreviewX = left + 178;
        this.colorPreviewY = y + 1;

        this.addRenderableWidget(Button.builder(Component.translatable("gui.frontmine.loot.default_neg1"),
                        b -> setRingColor(-1))
                .bounds(left + 204, y, 76, 18).build());

        y += 26;

        // Row 2: 6 colored swatches
        int sx = left + 106;
        for (final int swatchRgb : COLOR_SWATCHES) {
            this.addRenderableWidget(new ColorSwatchButton(sx, y, 24, 18, swatchRgb, () -> setRingColor(swatchRgb)));
            sx += 28;
        }

        y += 28;

        // Row 3: Charge Ticks (-1 = Default, 0..200)
        this.chargeBox = new EditBox(this.font, left + 132, y + 1, 56, 16,
                Component.translatable("gui.frontmine.loot.charge_ticks"));
        this.chargeBox.setMaxLength(4);
        this.chargeBox.setFilter(s -> s.matches("-?[0-9]*"));
        this.chargeBox.setValue(Integer.toString(this.draft.chargeTicks));
        this.chargeBox.setResponder(s -> {
            final Integer val = tryParseInt(s);
            if (val != null) {
                this.draft.chargeTicks = val < 0 ? -1 : Mth.clamp(val, 0, 200);
            }
        });
        this.addRenderableWidget(this.chargeBox);
        this.activeEditBoxes.add(this.chargeBox);

        this.addRenderableWidget(Button.builder(Component.translatable("gui.frontmine.loot.default"),
                        b -> {
                            this.draft.chargeTicks = -1;
                            syncBox(this.chargeBox, "-1");
                        })
                .bounds(left + 194, y, 56, 18).build());

        y += 26;

        // Row 4: Ring Radius (0 = Default, 0.1..0.8)
        final String radStr = this.draft.ringRadius <= 0.0f ? "0" : fmt2(this.draft.ringRadius);
        this.radiusBox = new EditBox(this.font, left + 132, y + 1, 56, 16,
                Component.translatable("gui.frontmine.loot.ring_radius"));
        this.radiusBox.setMaxLength(6);
        this.radiusBox.setFilter(s -> s.matches("-?[0-9.]*"));
        this.radiusBox.setValue(radStr);
        this.radiusBox.setResponder(s -> {
            final Float val = tryParseFloat(s);
            if (val != null) {
                this.draft.ringRadius = val <= 0.0f ? -1.0f : Mth.clamp(val, 0.1f, 0.8f);
            }
        });
        this.addRenderableWidget(this.radiusBox);
        this.activeEditBoxes.add(this.radiusBox);

        this.addRenderableWidget(Button.builder(Component.translatable("gui.frontmine.loot.default"),
                        b -> {
                            this.draft.ringRadius = -1.0f;
                            syncBox(this.radiusBox, "0");
                        })
                .bounds(left + 194, y, 56, 18).build());

        y += 26;

        // Row 5: Per-spot Glowing Ring toggle (ON / OFF) + Structure Anchor bind (WorldEdit / clone)
        this.ringToggleBtn = Button.builder(ringToggleLabel(this.draft.showRing), b -> toggleShowRing())
                .bounds(left, y, 136, 18).build();
        this.addRenderableWidget(this.ringToggleBtn);
        final Button bindAnchorBtn = Button.builder(
                        Component.translatable("gui.frontmine.loot.bind_anchor"),
                        b -> {
                            if (ensureCreativeOrClose()) {
                                LootNetwork.sendToServer(this.draft.toPacket(C2SEditLootSpotPacket.ACTION_BIND_ANCHOR));
                            }
                        })
                .bounds(left + 142, y, 136, 18).build();
        this.addRenderableWidget(bindAnchorBtn);
    }

    private void initFooter() {
        final int gap = 3;
        final int availW = this.panelW - 14;
        // Proportional button widths that fit cleanly inside 300..356px
        final double[] weights = {1.05, 1.1, 1.4, 1.2, 1.9, 1.05};
        double sum = 0.0;
        for (final double w : weights) sum += w;
        final int usable = availW - (weights.length - 1) * gap;
        final int[] ws = new int[weights.length];
        int used = 0;
        for (int i = 0; i < weights.length; i++) {
            ws[i] = (i == weights.length - 1) ? (usable - used) : (int) Math.floor(usable * (weights[i] / sum));
            used += ws[i];
        }

        int x = this.panelL + 7;
        final int by = this.panelT + this.panelH - 25;
        final int bh = 18;

        this.addRenderableWidget(Button.builder(Component.translatable("gui.frontmine.loot.copy"),
                b -> doCopy()).bounds(x, by, ws[0], bh).build());
        x += ws[0] + gap;

        this.pasteBtn = Button.builder(Component.translatable("gui.frontmine.loot.paste"),
                b -> doPaste()).bounds(x, by, ws[1], bh).build();
        this.pasteBtn.active = LootClipboard.hasData();
        this.addRenderableWidget(this.pasteBtn);
        x += ws[1] + gap;

        this.addRenderableWidget(Button.builder(Component.translatable("gui.frontmine.loot.respawn"),
                b -> doRespawn()).bounds(x, by, ws[2], bh).build());
        x += ws[2] + gap;

        final Component delText = this.deleteConfirmTicks > 0
                ? Component.translatable("gui.frontmine.loot.confirm_delete").withStyle(ChatFormatting.RED)
                : Component.translatable("gui.frontmine.loot.delete");
        this.deleteBtn = Button.builder(delText, b -> doDelete()).bounds(x, by, ws[3], bh).build();
        this.addRenderableWidget(this.deleteBtn);
        x += ws[3] + gap;

        this.addRenderableWidget(Button.builder(Component.translatable("gui.frontmine.loot.save_apply"),
                b -> doSave()).bounds(x, by, ws[4], bh).build());
        x += ws[4] + gap;

        this.addRenderableWidget(Button.builder(Component.translatable("gui.frontmine.loot.done"),
                b -> onClose()).bounds(x, by, ws[5], bh).build());
    }

    // ------------------------------------------------------------------
    // Actions
    // ------------------------------------------------------------------

    private boolean ensureCreativeOrClose() {
        if (this.minecraft == null || !EditorPermissions.canUseEditor(this.minecraft.player)) {
            if (this.minecraft != null) {
                this.minecraft.setScreen(null);
            }
            return false;
        }
        return true;
    }

    private void openGizmo() {
        if (!ensureCreativeOrClose()) {
            return;
        }
        commitVisibleEdits();
        LootNetwork.sendToServer(this.draft.toPacket(C2SEditLootSpotPacket.ACTION_UPDATE));
        this.minecraft.setScreen(new LootGizmoScreen(this.draft));
    }

    private void resetTransform() {
        this.draft.yaw = 0.0f;
        this.draft.pitch = 0.0f;
        this.draft.roll = 0.0f;
        this.draft.scale = 1.0f;
        if (this.yawSlider != null) this.yawSlider.setValueDirect(0.0f);
        if (this.pitchSlider != null) this.pitchSlider.setValueDirect(0.0f);
        if (this.rollSlider != null) this.rollSlider.setValueDirect(0.0f);
        if (this.scaleSlider != null) this.scaleSlider.setValueDirect(1.0f);
        syncBox(this.yawBox, fmt1(0.0f));
        syncBox(this.pitchBox, fmt1(0.0f));
        syncBox(this.rollBox, fmt1(0.0f));
        syncBox(this.scaleBox, fmt2(1.0f));
        showStatus(Component.translatable("gui.frontmine.loot.status.reset"), 0xFFFFDD66);
    }

    private void toggleMode() {
        commitVisibleEdits();
        final LootSpotMode cur = LootSpotMode.byOrdinal(this.draft.mode);
        final LootSpotMode next = (cur == LootSpotMode.LOOT_SPOT) ? LootSpotMode.SHOWCASE : LootSpotMode.LOOT_SPOT;
        this.draft.mode = next.ordinal();
        if (next == LootSpotMode.SHOWCASE && this.draft.showcaseItem.isEmpty() && !this.draft.pool.isEmpty()) {
            this.draft.showcaseItem = this.draft.pool.get(0).stack().copy();
        }
        this.rebuildWidgets();
    }

    private void cycleRespawnMode() {
        if (!ensureCreativeOrClose()) {
            return;
        }
        // Cycle: Timer -> Command-only (manual) -> Infinite -> Timer
        if (!this.draft.infinite && !this.draft.manualRespawn) {
            this.draft.manualRespawn = true;
            this.draft.infinite = false;
        } else if (this.draft.manualRespawn) {
            this.draft.manualRespawn = false;
            this.draft.infinite = true;
        } else {
            this.draft.infinite = false;
            this.draft.manualRespawn = false;
        }
        updateRespawnModeState();
    }

    private void updateRespawnModeState() {
        if (this.respawnModeBtn != null) {
            this.respawnModeBtn.setMessage(respawnModeLabel(this.draft.infinite, this.draft.manualRespawn));
        }
        final boolean timerEditable = !this.draft.infinite && !this.draft.manualRespawn;
        if (this.minBox != null) {
            this.minBox.setEditable(timerEditable);
            this.minBox.active = timerEditable;
            if (!timerEditable) {
                this.minBox.setFocused(false);
            }
        }
        if (this.secBox != null) {
            this.secBox.setEditable(timerEditable);
            this.secBox.active = timerEditable;
            if (!timerEditable) {
                this.secBox.setFocused(false);
            }
        }
    }

    private void openPoolPicker() {
        if (!ensureCreativeOrClose()) {
            return;
        }
        commitVisibleEdits();
        this.minecraft.setScreen(new LootSpotPickerScreen(
                this,
                Component.translatable("gui.frontmine.loot.picker.title_add"),
                picked -> {
                    if (picked != null && !picked.isEmpty()
                            && this.draft.pool.size() < LootSpotEntity.MAX_POOL_ENTRIES) {
                        this.draft.pool.add(new LootPoolEntry(picked.copy(), 10));
                    }
                }
        ));
    }

    private void openShowcasePicker() {
        if (!ensureCreativeOrClose()) {
            return;
        }
        commitVisibleEdits();
        this.minecraft.setScreen(new LootSpotPickerScreen(
                this,
                Component.translatable("gui.frontmine.loot.picker.title_showcase"),
                picked -> {
                    if (picked != null && !picked.isEmpty()) {
                        this.draft.showcaseItem = picked.copy();
                    }
                }
        ));
    }

    private void toggleShowRing() {
        if (!ensureCreativeOrClose()) {
            return;
        }
        this.draft.showRing = !this.draft.showRing;
        if (this.ringToggleBtn != null) {
            this.ringToggleBtn.setMessage(ringToggleLabel(this.draft.showRing));
        }
    }

    private void setRingColor(final int rgbOrNegOne) {
        this.draft.ringColor = rgbOrNegOne < 0 ? -1 : (rgbOrNegOne & 0xFFFFFF);
        final String text = this.draft.ringColor < 0 ? ""
                : String.format(Locale.ROOT, "%06X", this.draft.ringColor);
        syncBox(this.colorBox, text);
    }

    private void onColorTyped(final String raw) {
        if (this.suppressFieldSync) {
            return;
        }
        if (raw == null || raw.isBlank() || "-1".equals(raw.trim())) {
            this.draft.ringColor = -1;
            return;
        }
        String clean = raw.trim();
        if (clean.startsWith("#")) {
            clean = clean.substring(1);
        }
        if (clean.length() == 6) {
            try {
                this.draft.ringColor = Integer.parseInt(clean, 16) & 0xFFFFFF;
            } catch (final NumberFormatException ignored) {
            }
        }
    }

    private void doCopy() {
        commitVisibleEdits();
        LootClipboard.copy(this.draft.toClipboard());
        if (this.pasteBtn != null) {
            this.pasteBtn.active = true;
        }
        showStatus(Component.translatable("message.frontmine.loot.copy"), 0xFF88FFAA);
    }

    private void doPaste() {
        final LootClipboard.ClipboardData data = LootClipboard.get();
        if (data == null) {
            return;
        }
        this.draft.applyClipboard(data);
        showStatus(Component.translatable("message.frontmine.loot.paste"), 0xFF88DDFF);
        this.rebuildWidgets();
    }

    private void doRespawn() {
        if (!ensureCreativeOrClose()) {
            return;
        }
        commitVisibleEdits();
        LootNetwork.sendToServer(this.draft.toPacket(C2SEditLootSpotPacket.ACTION_UPDATE));
        LootNetwork.sendToServer(this.draft.toPacket(C2SEditLootSpotPacket.ACTION_RESPAWN));
        showStatus(Component.translatable("gui.frontmine.loot.status.respawned"), 0xFF88FF88);
    }

    private void doDelete() {
        if (!ensureCreativeOrClose()) {
            return;
        }
        if (this.deleteConfirmTicks <= 0) {
            this.deleteConfirmTicks = 60; // 3-second double-click confirmation
            if (this.deleteBtn != null) {
                this.deleteBtn.setMessage(Component.translatable("gui.frontmine.loot.confirm_delete")
                        .withStyle(ChatFormatting.RED));
            }
            return;
        }
        LootNetwork.sendToServer(this.draft.toPacket(C2SEditLootSpotPacket.ACTION_DELETE));
        this.minecraft.setScreen(null);
    }

    private void doSave() {
        if (!ensureCreativeOrClose()) {
            return;
        }
        commitVisibleEdits();
        LootNetwork.sendToServer(this.draft.toPacket(C2SEditLootSpotPacket.ACTION_UPDATE));
        showStatus(Component.translatable("gui.frontmine.loot.status.saved"), 0xFF55FF55);
    }

    private void showStatus(final Component msg, final int color) {
        this.statusMsg = msg;
        this.statusColor = color;
        this.statusTicks = 60;
    }

    private void commitVisibleEdits() {
        if (this.yawBox != null) {
            final Float v = tryParseFloat(this.yawBox.getValue());
            if (v != null) this.draft.yaw = LootEditorDraft.normalizeAngle(v);
        }
        if (this.pitchBox != null) {
            final Float v = tryParseFloat(this.pitchBox.getValue());
            if (v != null) this.draft.pitch = LootEditorDraft.normalizeAngle(v);
        }
        if (this.rollBox != null) {
            final Float v = tryParseFloat(this.rollBox.getValue());
            if (v != null) this.draft.roll = LootEditorDraft.normalizeAngle(v);
        }
        if (this.scaleBox != null) {
            final Float v = tryParseFloat(this.scaleBox.getValue());
            if (v != null) this.draft.scale = Mth.clamp(v, LootSpotEntity.MIN_SCALE, LootSpotEntity.MAX_SCALE);
        }
        syncTimerFromBoxes();
        if (this.emptyWeightBox != null) {
            final Integer v = tryParseInt(this.emptyWeightBox.getValue());
            if (v != null) this.draft.emptyWeight = Math.max(0, v);
        }
        if (this.lootTableBox != null) {
            this.draft.lootTableId = this.lootTableBox.getValue().trim();
        }
        if (this.colorBox != null) {
            onColorTyped(this.colorBox.getValue());
        }
        if (this.chargeBox != null) {
            final Integer v = tryParseInt(this.chargeBox.getValue());
            if (v != null) this.draft.chargeTicks = v < 0 ? -1 : Mth.clamp(v, 0, 200);
        }
        if (this.radiusBox != null) {
            final Float v = tryParseFloat(this.radiusBox.getValue());
            if (v != null) this.draft.ringRadius = v <= 0.0f ? -1.0f : Mth.clamp(v, 0.1f, 0.8f);
        }
    }

    private void syncTimerFromBoxes() {
        if (this.minBox == null || this.secBox == null) {
            return;
        }
        final Integer m = tryParseInt(this.minBox.getValue());
        final Integer s = tryParseInt(this.secBox.getValue());
        final int min = Mth.clamp(m == null ? 0 : m, 0, 1440);
        final int sec = Mth.clamp(s == null ? 0 : s, 0, 59);
        this.draft.respawnTicks = Mth.clamp((min * 60 + sec) * 20, 0, LootSpotEntity.MAX_RESPAWN_TICKS);
    }

    private void rebuildPoolRows() {
        if (this.poolList == null) {
            return;
        }
        this.poolList.clearRows();
        for (int i = 0; i < this.draft.pool.size(); i++) {
            this.poolList.addRow(new PoolRow(i));
        }
    }

    // ------------------------------------------------------------------
    // Tick & Mouse/Key Input (1.20.1 Slider Drag/Release Fixes)
    // ------------------------------------------------------------------

    @Override
    public void tick() {
        super.tick();
        if (!ensureCreativeOrClose()) {
            return;
        }
        for (final EditBox box : this.activeEditBoxes) {
            box.tick();
        }
        if (this.statusTicks > 0) {
            this.statusTicks--;
            if (this.statusTicks == 0) {
                this.statusMsg = null;
            }
        }
        if (this.deleteConfirmTicks > 0) {
            this.deleteConfirmTicks--;
            if (this.deleteConfirmTicks == 0 && this.deleteBtn != null) {
                this.deleteBtn.setMessage(Component.translatable("gui.frontmine.loot.delete"));
            }
        }
        if (this.pasteBtn != null) {
            this.pasteBtn.active = LootClipboard.hasData();
        }
    }

    @Override
    public boolean mouseDragged(final double mouseX, final double mouseY, final int button,
                                final double dragX, final double dragY) {
        if (button == 0 && this.isDragging() && this.getFocused() != null
                && this.getFocused().mouseDragged(mouseX, mouseY, button, dragX, dragY)) {
            return true;
        }
        return super.mouseDragged(mouseX, mouseY, button, dragX, dragY);
    }

    @Override
    public boolean mouseReleased(final double mouseX, final double mouseY, final int button) {
        boolean handled = false;
        if (button == 0) {
            if (this.getFocused() != null && this.getFocused().mouseReleased(mouseX, mouseY, button)) {
                handled = true;
            }
            for (final FloatSlider slider : this.activeSliders) {
                if (slider.dragging) {
                    slider.dragging = false;
                    handled = true;
                }
            }
            this.setDragging(false);
        }
        return super.mouseReleased(mouseX, mouseY, button) || handled;
    }

    // ------------------------------------------------------------------
    // Rendering
    // ------------------------------------------------------------------

    @Override
    public void render(final GuiGraphics graphics, final int mouseX, final int mouseY, final float partialTick) {
        this.renderBackground(graphics);

        final int l = this.panelL;
        final int t = this.panelT;
        final int r = l + this.panelW;
        final int b = t + this.panelH;

        // Main dark panel + gray border
        graphics.fill(l, t, r, b, 0xF0202020);
        graphics.fill(l, t, r, t + 1, 0xFF6A6A6A);
        graphics.fill(l, b - 1, r, b, 0xFF6A6A6A);
        graphics.fill(l, t, l + 1, b, 0xFF6A6A6A);
        graphics.fill(r - 1, t, r, b, 0xFF6A6A6A);

        // Inner content box subtle border
        graphics.fill(l + 8, this.contentT, r - 8, this.contentB, 0xAA161616);
        graphics.fill(l + 8, this.contentT, r - 8, this.contentT + 1, 0xFF454545);
        graphics.fill(l + 8, this.contentB - 1, r - 8, this.contentB, 0xFF454545);

        super.render(graphics, mouseX, mouseY, partialTick);

        // Header: title + spotId + transient status
        final String header = this.title.getString() + " — " + this.draft.spotId;
        graphics.drawString(this.font, header, l + 10, t + 7, 0xFFFFFFFF, false);
        if (this.statusMsg != null) {
            final int sw = this.font.width(this.statusMsg);
            graphics.drawString(this.font, this.statusMsg, r - 10 - sw, t + 7, this.statusColor, false);
        }

        // Per-tab labels & previews
        if (this.activeTab == TAB_TRANSFORM) {
            renderTransformLabels(graphics);
        } else if (this.activeTab == TAB_LOOT) {
            renderLootLabels(graphics, mouseX, mouseY);
        } else if (this.activeTab == TAB_MARKER) {
            renderMarkerLabels(graphics);
        }
    }

    private void renderTransformLabels(final GuiGraphics graphics) {
        final int left = this.panelL + 12;
        int y = this.contentT + 7;
        graphics.drawString(this.font, Component.translatable("gui.frontmine.loot.yaw"), left, y, 0xFFCCCCCC, false);
        y += 22;
        graphics.drawString(this.font, Component.translatable("gui.frontmine.loot.pitch"), left, y, 0xFFCCCCCC, false);
        y += 22;
        graphics.drawString(this.font, Component.translatable("gui.frontmine.loot.roll"), left, y, 0xFFCCCCCC, false);
        y += 22;
        graphics.drawString(this.font, Component.translatable("gui.frontmine.loot.scale"), left, y, 0xFFCCCCCC, false);
        y += 23;

        graphics.drawString(this.font, String.format(Locale.ROOT, "X %.2f", this.draft.x), left, y, 0xFFFF6666, false);
        graphics.drawString(this.font, String.format(Locale.ROOT, "Y %.2f", this.draft.y), left, y + 18, 0xFF66FF66, false);
        graphics.drawString(this.font, String.format(Locale.ROOT, "Z %.2f", this.draft.z), left, y + 36, 0xFF66AAFF, false);
    }

    private void renderLootLabels(final GuiGraphics graphics, final int mouseX, final int mouseY) {
        final int left = this.panelL + 10;
        final int right = this.panelL + this.panelW - 10;
        final int y = this.contentT + 2;

        final int timerLblColor = (this.draft.infinite || this.draft.manualRespawn) ? 0xFF606060 : 0xFFB0B0B0;
        graphics.drawString(this.font, "m", left + 102, y + 5, timerLblColor, false);
        graphics.drawString(this.font, ":", left + 148, y + 5, timerLblColor, false);
        graphics.drawString(this.font, "s", left + 180, y + 5, timerLblColor, false);
        final Component emptyLbl = Component.translatable("gui.frontmine.loot.empty_weight_short");
        graphics.drawString(this.font, emptyLbl, right - 42 - this.font.width(emptyLbl), y + 5, 0xFFB0B0B0, false);

        graphics.drawString(this.font, Component.translatable("gui.frontmine.loot.loot_table"),
                left + 2, this.lootTableRowY + 4, 0xFFCCCCCC, false);

        final LootSpotMode mode = LootSpotMode.byOrdinal(this.draft.mode);
        if (mode == LootSpotMode.SHOWCASE) {
            final int sx = this.showcaseSlotX;
            final int sy = this.showcaseSlotY;
            graphics.fill(sx - 2, sy - 2, sx + 18, sy + 18, 0xFF343434);
            graphics.fill(sx - 2, sy - 2, sx + 18, sy - 1, 0xFF6A6A6A);
            graphics.fill(sx - 2, sy + 17, sx + 18, sy + 18, 0xFF6A6A6A);
            graphics.fill(sx - 2, sy - 2, sx - 1, sy + 18, 0xFF6A6A6A);
            graphics.fill(sx + 17, sy - 2, sx + 18, sy + 18, 0xFF6A6A6A);

            if (!this.draft.showcaseItem.isEmpty()) {
                graphics.renderItem(this.draft.showcaseItem, sx, sy);
                graphics.renderItemDecorations(this.font, this.draft.showcaseItem, sx, sy);
                graphics.drawString(this.font, this.draft.showcaseItem.getHoverName(),
                        sx, sy + 24, 0xFFFFFFFF, false);
                if (mouseX >= sx && mouseX < sx + 16 && mouseY >= sy && mouseY < sy + 16) {
                    graphics.renderTooltip(this.font, this.draft.showcaseItem, mouseX, mouseY);
                }
            } else {
                graphics.drawString(this.font, Component.translatable("gui.frontmine.loot.showcase_empty"),
                        sx, sy + 24, 0xFF909090, false);
            }
        } else {
            // Pool count summary next to "+ Add from Inventory"
            final String countText = Component.translatable("gui.frontmine.loot.pool_count",
                    this.draft.pool.size(), LootSpotEntity.MAX_POOL_ENTRIES).getString();
            graphics.drawString(this.font, countText, left + 158, this.contentB - 14, 0xFFA0A0A0, false);

            // Empty pool hint
            if (this.draft.pool.isEmpty() && this.poolList != null) {
                graphics.drawCenteredString(this.font,
                        Component.translatable("gui.frontmine.loot.pool_empty"),
                        this.panelL + this.panelW / 2,
                        (this.poolListTop + this.poolListBottom) / 2 - 4, 0xFF808080);
            }

            // Item tooltip on hovered pool row icon
            if (this.poolList != null && !this.isDragging()) {
                final PoolRow hovered = this.poolList.rowAt(mouseX, mouseY);
                if (hovered != null && hovered.isMouseOverIcon(mouseX, mouseY)) {
                    final ItemStack stack = hovered.currentStack();
                    if (!stack.isEmpty()) {
                        graphics.renderTooltip(this.font, stack, mouseX, mouseY);
                    }
                }
            }
        }
    }

    private void renderMarkerLabels(final GuiGraphics graphics) {
        final int left = this.panelL + 12;
        int y = this.contentT + 10;

        graphics.drawString(this.font, Component.translatable("gui.frontmine.loot.ring_color"), left, y, 0xFFCCCCCC, false);

        // Live color preview square
        final int previewRgb = this.draft.ringColor >= 0
                ? (this.draft.ringColor & 0xFFFFFF)
                : (PhysModServerConfig.getLootRingColor() & 0xFFFFFF);
        final int px = this.colorPreviewX;
        final int py = this.colorPreviewY;
        graphics.fill(px - 1, py - 1, px + 19, py + 17, 0xFF808080);
        graphics.fill(px, py, px + 18, py + 16, 0xFF000000 | previewRgb);

        y += 26;
        graphics.drawString(this.font, Component.translatable("gui.frontmine.loot.swatches"), left, y, 0xFFCCCCCC, false);

        y += 28;
        graphics.drawString(this.font, Component.translatable("gui.frontmine.loot.charge_ticks"), left, y, 0xFFCCCCCC, false);

        y += 26;
        graphics.drawString(this.font, Component.translatable("gui.frontmine.loot.ring_radius"), left, y, 0xFFCCCCCC, false);
    }

    // ------------------------------------------------------------------
    // Widget Helpers
    // ------------------------------------------------------------------

    private FloatSlider addSlider(final int x, final int y, final int w,
                                  final float min, final float max, final float step,
                                  final float initial, final String suffix,
                                  final Consumer<Float> onChange) {
        final FloatSlider slider = new FloatSlider(x, y, w, 18, min, max, step, initial, suffix, onChange);
        this.addRenderableWidget(slider);
        this.activeSliders.add(slider);
        return slider;
    }

    private EditBox createNumberBox(final int x, final int y, final int w, final String initial,
                                    final Consumer<String> onTyped) {
        final EditBox box = new EditBox(this.font, x, y, w, 16, Component.empty());
        box.setMaxLength(10);
        box.setFilter(s -> s.matches("-?[0-9.]*"));
        box.setValue(initial);
        box.setResponder(s -> {
            if (!this.suppressFieldSync) {
                onTyped.accept(s);
            }
        });
        this.addRenderableWidget(box);
        this.activeEditBoxes.add(box);
        return box;
    }

    private EditBox createIntBox(final int x, final int y, final int w, final int maxLen,
                                 final String initial, final Consumer<Integer> onTyped) {
        final EditBox box = new EditBox(this.font, x, y, w, 16, Component.empty());
        box.setMaxLength(maxLen);
        box.setFilter(s -> s.matches("[0-9]*"));
        box.setValue(initial);
        box.setResponder(s -> {
            if (!this.suppressFieldSync) {
                final Integer v = tryParseInt(s);
                onTyped.accept(v == null ? 0 : v);
            }
        });
        this.addRenderableWidget(box);
        this.activeEditBoxes.add(box);
        return box;
    }

    private void syncBox(@Nullable final EditBox box, final String value) {
        if (box == null || box.isFocused()) {
            return;
        }
        this.suppressFieldSync = true;
        box.setValue(value);
        this.suppressFieldSync = false;
    }

    private static Component modeLabel(final LootSpotMode mode) {
        return mode == LootSpotMode.SHOWCASE
                ? Component.translatable("gui.frontmine.loot.mode.showcase")
                : Component.translatable("gui.frontmine.loot.mode.loot_spot");
    }

    private static Component ringToggleLabel(final boolean showRing) {
        return showRing
                ? Component.translatable("gui.frontmine.loot.ring.on").withStyle(ChatFormatting.GREEN)
                : Component.translatable("gui.frontmine.loot.ring.off").withStyle(ChatFormatting.RED);
    }

    private static Component respawnModeLabel(final boolean infinite, final boolean manualRespawn) {
        if (infinite) {
            return Component.translatable("gui.frontmine.loot.respawn_mode.infinite").withStyle(ChatFormatting.GREEN);
        }
        if (manualRespawn) {
            return Component.translatable("gui.frontmine.loot.respawn_mode.manual").withStyle(ChatFormatting.AQUA);
        }
        return Component.translatable("gui.frontmine.loot.respawn_mode.timer");
    }

    private static String fmt1(final float v) {
        return String.format(Locale.ROOT, "%.1f", v);
    }

    private static String fmt2(final float v) {
        return String.format(Locale.ROOT, "%.2f", v);
    }

    @Nullable
    private static Float tryParseFloat(final String s) {
        if (s == null || s.isBlank() || "-".equals(s.trim()) || ".".equals(s.trim())) {
            return null;
        }
        try {
            final float f = Float.parseFloat(s.trim());
            return Float.isFinite(f) ? f : null;
        } catch (final NumberFormatException e) {
            return null;
        }
    }

    @Nullable
    private static Integer tryParseInt(final String s) {
        if (s == null || s.isBlank() || "-".equals(s.trim())) {
            return null;
        }
        try {
            return Integer.parseInt(s.trim());
        } catch (final NumberFormatException e) {
            return null;
        }
    }

    // ------------------------------------------------------------------
    // Custom Widgets: FloatSlider, ColorSwatchButton, PoolList & PoolRow
    // ------------------------------------------------------------------

    private static final class FloatSlider extends AbstractSliderButton {
        private final float min;
        private final float max;
        private final float step;
        private final String suffix;
        private final Consumer<Float> onChange;
        boolean dragging;

        FloatSlider(final int x, final int y, final int w, final int h,
                    final float min, final float max, final float step, final float initial,
                    final String suffix, final Consumer<Float> onChange) {
            super(x, y, w, h, Component.empty(), toNorm(initial, min, max));
            this.min = min;
            this.max = max;
            this.step = step;
            this.suffix = suffix;
            this.onChange = onChange;
            updateMessage();
        }

        private static double toNorm(final float v, final float min, final float max) {
            return max <= min ? 0.0 : Mth.clamp((v - min) / (max - min), 0.0, 1.0);
        }

        private float currentValue() {
            final float raw = (float) (this.min + this.value * (this.max - this.min));
            if (this.step <= 0.0f) {
                return Mth.clamp(raw, this.min, this.max);
            }
            final float snapped = this.min + Math.round((raw - this.min) / this.step) * this.step;
            return Mth.clamp(snapped, this.min, this.max);
        }

        void setValueDirect(final float v) {
            this.value = toNorm(v, this.min, this.max);
            updateMessage();
        }

        @Override
        public void onClick(final double mouseX, final double mouseY) {
            this.dragging = true;
            super.onClick(mouseX, mouseY);
        }

        @Override
        public void onRelease(final double mouseX, final double mouseY) {
            this.dragging = false;
            super.onRelease(mouseX, mouseY);
        }

        @Override
        protected void updateMessage() {
            final float v = currentValue();
            final String text = (this.step >= 1.0f)
                    ? String.format(Locale.ROOT, "%.0f%s", v, this.suffix)
                    : String.format(Locale.ROOT, "%.2f%s", v, this.suffix);
            setMessage(Component.literal(text));
        }

        @Override
        protected void applyValue() {
            this.onChange.accept(currentValue());
        }
    }

    private final class ColorSwatchButton extends Button {
        private final int rgb;

        ColorSwatchButton(final int x, final int y, final int w, final int h,
                          final int rgb, final Runnable onPress) {
            super(x, y, w, h, Component.empty(), b -> onPress.run(), DEFAULT_NARRATION);
            this.rgb = rgb & 0xFFFFFF;
        }

        @Override
        public void renderWidget(final GuiGraphics graphics, final int mouseX, final int mouseY, final float partialTick) {
            final boolean selected = LootSpotEditorScreen.this.draft.ringColor == this.rgb;
            final int border = selected ? 0xFFFFFFFF : (this.isHovered() ? 0xFFCCCCCC : 0xFF555555);
            final int x0 = this.getX();
            final int y0 = this.getY();
            final int x1 = x0 + this.getWidth();
            final int y1 = y0 + this.getHeight();
            graphics.fill(x0, y0, x1, y1, border);
            graphics.fill(x0 + 2, y0 + 2, x1 - 2, y1 - 2, 0xFF000000 | this.rgb);
        }
    }

    private final class PoolList extends ObjectSelectionList<PoolRow> {
        PoolList(final Minecraft mc, final int width, final int height, final int top, final int bottom, final int itemHeight) {
            super(mc, width, height, top, bottom, itemHeight);
            setRenderBackground(false);
            setRenderTopAndBottom(false);
        }

        void addRow(final PoolRow row) {
            addEntry(row);
        }

        void clearRows() {
            clearEntries();
        }

        @Nullable
        PoolRow rowAt(final double x, final double y) {
            return getEntryAtPosition(x, y);
        }

        @Override
        public int getRowWidth() {
            return this.width - 14;
        }

        @Override
        protected int getScrollbarPosition() {
            return this.x1 - 6;
        }
    }

    private final class PoolRow extends ObjectSelectionList.Entry<PoolRow> implements ContainerEventHandler {
        private final int index;
        private final Button minusBtn;
        private final Button plusBtn;
        private final Button removeBtn;
        private final List<GuiEventListener> children;
        @Nullable private GuiEventListener focused;
        private boolean dragging;
        private int iconX;
        private int iconY;

        PoolRow(final int index) {
            this.index = index;
            this.minusBtn = Button.builder(Component.literal("-"), b -> adjustWeight(-1))
                    .bounds(0, 0, 16, 16).build();
            this.plusBtn = Button.builder(Component.literal("+"), b -> adjustWeight(1))
                    .bounds(0, 0, 16, 16).build();
            this.removeBtn = Button.builder(Component.literal("×").withStyle(ChatFormatting.RED), b -> removeRow())
                    .bounds(0, 0, 16, 16).build();
            this.children = List.of(this.minusBtn, this.plusBtn, this.removeBtn);
        }

        private void adjustWeight(final int sign) {
            if (this.index < 0 || this.index >= LootSpotEditorScreen.this.draft.pool.size()) {
                return;
            }
            final int step = Screen.hasShiftDown() ? 10 : 1;
            final LootPoolEntry old = LootSpotEditorScreen.this.draft.pool.get(this.index);
            final int nextWeight = Mth.clamp(old.weight() + sign * step, 1, 100_000);
            LootSpotEditorScreen.this.draft.pool.set(this.index, new LootPoolEntry(old.stack(), nextWeight));
        }

        private void removeRow() {
            if (this.index < 0 || this.index >= LootSpotEditorScreen.this.draft.pool.size()) {
                return;
            }
            LootSpotEditorScreen.this.draft.pool.remove(this.index);
            LootSpotEditorScreen.this.rebuildWidgets();
        }

        ItemStack currentStack() {
            if (this.index < 0 || this.index >= LootSpotEditorScreen.this.draft.pool.size()) {
                return ItemStack.EMPTY;
            }
            return LootSpotEditorScreen.this.draft.pool.get(this.index).stack();
        }

        boolean isMouseOverIcon(final int mouseX, final int mouseY) {
            return mouseX >= this.iconX && mouseX < this.iconX + 16
                    && mouseY >= this.iconY && mouseY < this.iconY + 16;
        }

        @Override
        public void render(final GuiGraphics graphics, final int idx, final int top, final int left,
                           final int width, final int height, final int mouseX, final int mouseY,
                           final boolean hovered, final float partialTick) {
            if (this.index < 0 || this.index >= LootSpotEditorScreen.this.draft.pool.size()) {
                return;
            }
            final LootPoolEntry entry = LootSpotEditorScreen.this.draft.pool.get(this.index);
            final int rowRight = left + width - 2;
            graphics.fill(left, top, rowRight, top + height - 2, hovered ? 0x30FFFFFF : 0x1A000000);

            this.iconX = left + 2;
            this.iconY = top + 2;
            graphics.renderItem(entry.stack(), this.iconX, this.iconY);
            graphics.renderItemDecorations(LootSpotEditorScreen.this.font, entry.stack(), this.iconX, this.iconY);

            final int by = top + 2;
            this.removeBtn.setX(rowRight - 18);
            this.removeBtn.setY(by);
            this.plusBtn.setX(this.removeBtn.getX() - 20);
            this.plusBtn.setY(by);

            final String wStr = Integer.toString(entry.weight());
            final int wBoxW = Math.max(24, LootSpotEditorScreen.this.font.width(wStr) + 6);
            this.minusBtn.setX(this.plusBtn.getX() - wBoxW - 18);
            this.minusBtn.setY(by);

            this.minusBtn.render(graphics, mouseX, mouseY, partialTick);
            graphics.drawCenteredString(LootSpotEditorScreen.this.font, wStr,
                    this.minusBtn.getX() + 16 + wBoxW / 2, top + 6, 0xFFFFDD66);
            this.plusBtn.render(graphics, mouseX, mouseY, partialTick);
            this.removeBtn.render(graphics, mouseX, mouseY, partialTick);

            final int nameX = left + 22;
            final int maxNameW = Math.max(24, this.minusBtn.getX() - nameX - 4);
            final String name = LootSpotEditorScreen.this.font.plainSubstrByWidth(
                    entry.stack().getHoverName().getString(), maxNameW);
            graphics.drawString(LootSpotEditorScreen.this.font, name, nameX, top + 6, 0xFFFFFFFF, false);
        }

        @Override
        public List<? extends GuiEventListener> children() {
            return this.children;
        }

        @Override
        @Nullable
        public GuiEventListener getFocused() {
            return this.focused;
        }

        @Override
        public void setFocused(@Nullable final GuiEventListener listener) {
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
        public boolean mouseDragged(final double mouseX, final double mouseY, final int button,
                                    final double dragX, final double dragY) {
            return ContainerEventHandler.super.mouseDragged(mouseX, mouseY, button, dragX, dragY);
        }

        @Override
        public Component getNarration() {
            return currentStack().getHoverName();
        }
    }
}
