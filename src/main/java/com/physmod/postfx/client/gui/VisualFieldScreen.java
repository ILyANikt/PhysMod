package com.physmod.postfx.client.gui;

import com.mojang.blaze3d.platform.InputConstants;
import com.physmod.lights.client.gui.ColorWheelWidget;
import com.physmod.postfx.client.ClientPostFxManager;
import com.physmod.postfx.client.ClientPostFxOpener;
import com.physmod.postfx.client.ClientPostFxSync;
import com.physmod.postfx.model.BuiltInAtmospheres;
import com.physmod.postfx.model.BuiltInPresets;
import com.physmod.postfx.model.PostFxBlendMode;
import com.physmod.postfx.model.PostFxClipboard;
import com.physmod.postfx.model.PostFxPreset;
import com.physmod.postfx.model.PostFxRenderLayer;
import com.physmod.postfx.model.VisualFieldConfig;
import com.physmod.postfx.model.WorldAtmosphereConfig;
import com.physmod.postfx.model.ZoneEffectLayer;
import com.physmod.postfx.model.ZoneFilter;
import com.physmod.postfx.network.C2SVisualFieldEditPacket;
import com.physmod.postfx.network.PostFxNetwork;
import com.physmod.util.EditorPermissions;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.AbstractSliderButton;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.components.ObjectSelectionList;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.narration.NarrationElementOutput;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.resources.sounds.SimpleSoundInstance;
import net.minecraft.core.BlockPos;
import net.minecraft.core.particles.ParticleType;
import net.minecraft.core.particles.SimpleParticleType;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceKey;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.util.Mth;
import net.minecraftforge.registries.ForgeRegistries;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.DoubleConsumer;
import java.util.function.DoubleFunction;
import java.util.function.IntSupplier;

/**
 * Creative-only GUI editor for a {@code frontmine:visual_field} zone anchor block.
 *
 * <p>Left pane: Zone-wide Name &amp; Enabled toggle, Multi-Layer stack selector (up to
 * {@value ZoneEffectLayer#MAX_LAYERS} stacked presets with {@code + Layer} / {@code - Del}),
 * per-layer Preset selector + {@code Edit...} launcher for {@link PostFxEditorScreen}, Priority
 * ({@code -1000..1000}), Blend Mode override, Render Layer override, Strength, and zone-wide
 * Fade In/Out ticks and Edge Feather blocks.
 * Right pane: Exclusion/Whitelist {@link ZoneFilter} mode toggle, quick {@code + Add} / {@code + Me}
 * / {@code Clear} controls, and scrollable entry list with per-row removal.
 */
public class VisualFieldScreen extends Screen {

    private static final int DROPDOWN_ROW_H = 14;
    private static final int DROPDOWN_MAX_ROWS = 10;

    private enum LeftTab {
        VFX_LAYERS,
        ATMOSPHERE
    }

    private enum DropdownKind {
        NONE,
        PRESET,
        BLEND,
        SKYBOX,
        ATMO_PRESET,
        PARTICLE
    }

    private enum ColorTarget {
        NONE,
        FOG,
        SKY_ZENITH,
        SKY_HORIZON,
        SKYBOX_TINT,
        VOLUMETRIC
    }

    private final BlockPos pos;
    private final int zoneCount;

    // Draft config state
    private LeftTab leftTab = LeftTab.VFX_LAYERS;
    private String name;
    private boolean enabled;
    private boolean vfxEnabled;
    private boolean atmosphereEnabled;
    private boolean useInlinePreset;
    @Nullable
    private final PostFxPreset inlinePreset;
    private final List<ZoneEffectLayer> layers = new ArrayList<>();
    private int selectedLayerIdx = 0;
    private int fadeInTicks;
    private int fadeOutTicks;
    private float edgeFeatherBlocks;
    private ZoneFilter filter;
    private WorldAtmosphereConfig atmosphere;
    private String anchorTarget;
    private float anchorRadius;
    private boolean affectAnchorSelf;
    private int selectedAtmoPresetIdx = 0;
    private String selectedAtmoPresetId = "";

    // Layout
    private int panelL;
    private int panelT;
    private int panelW;
    private int panelH;
    private int contentT;
    private int contentB;
    private int leftX;
    private int leftW;
    private int rightX;
    private int rightW;
    private int layerHeaderY;
    private int layerBoxTop;
    private int layerBoxBottom;
    private int filterListTop;
    private int filterListBottom;
    private int anchorSectionTop;
    private int atmoViewportTop;
    private int atmoViewportBottom;
    private int volSectionBaseY;
    private int astroSectionBaseY;
    private int atmoScroll;
    private int atmoMaxScroll;
    private boolean draggingAtmoScrollbar;

    // Active widgets
    private final List<EditBox> activeEditBoxes = new ArrayList<>();
    private final List<AbstractWidget> atmoScrollWidgets = new ArrayList<>();
    private final List<Integer> atmoScrollBaseYs = new ArrayList<>();
    @Nullable
    private FieldSlider draggingSlider;
    @Nullable
    private EditBox nameBox;
    @Nullable
    private EditBox priorityBox;
    @Nullable
    private FieldSlider prioritySlider;
    @Nullable
    private Button skyTintToggleBtn;
    @Nullable
    private EditBox fogColorBox;
    @Nullable
    private EditBox skyZenithBox;
    @Nullable
    private EditBox skyHorizonBox;
    @Nullable
    private EditBox skyboxTintBox;
    @Nullable
    private EditBox volColorBox;
    @Nullable
    private EditBox particleIdBox;
    @Nullable
    private EditBox filterInputBox;
    @Nullable
    private FilterList filterList;
    @Nullable
    private EditBox anchorTargetBox;
    private boolean suppressPrioritySync;
    private boolean suppressColorBoxSync;
    private boolean particleFilterActive;
    @Nullable
    private List<String> cachedParticleIds;

    // Dropdown overlay
    private DropdownKind openDropdown = DropdownKind.NONE;
    private int dropdownX;
    private int dropdownY;
    private int dropdownW;
    private int dropdownScroll;

    // HSV ColorWheel popup overlay (docked over right pane)
    private ColorTarget activeColorTarget = ColorTarget.NONE;
    @Nullable
    private ColorWheelWidget colorWheel;
    private int colorPopX;
    private int colorPopY;
    private int colorPopW;
    private int colorPopH;
    private int colorCloseX;
    private int colorCloseY;
    private int colorCloseW;
    private int colorCloseH;
    private int colorTopCloseX;
    private int colorTopCloseY;

    // Transient status feedback
    @Nullable
    private Component statusMsg;
    private int statusColor = 0xFF55FF55;
    private int statusTicks;

    public VisualFieldScreen(final BlockPos pos, final VisualFieldConfig config, final int zoneCount) {
        super(Component.translatable("gui.frontmine.postfx.field.title"));
        final VisualFieldConfig clean = config != null ? config.sanitized() : VisualFieldConfig.DEFAULT;
        this.pos = pos.immutable();
        this.zoneCount = Math.max(0, zoneCount);
        this.name = clean.name();
        this.enabled = clean.enabled();
        this.vfxEnabled = clean.vfxEnabled();
        this.atmosphereEnabled = clean.atmosphereEnabled();
        this.useInlinePreset = clean.useInlinePreset();
        this.inlinePreset = clean.inlinePreset();
        this.layers.addAll(clean.layers());
        if (this.layers.isEmpty()) {
            this.layers.add(ZoneEffectLayer.DEFAULT);
        }
        this.selectedLayerIdx = 0;
        this.fadeInTicks = clean.fadeInTicks();
        this.fadeOutTicks = clean.fadeOutTicks();
        this.edgeFeatherBlocks = clean.edgeFeatherBlocks();
        this.filter = clean.filter();
        this.atmosphere = clean.atmosphere();
        this.anchorTarget = clean.anchorTarget();
        this.anchorRadius = clean.anchorRadius();
        this.affectAnchorSelf = clean.affectAnchorSelf();
        final List<String> atmoIds = BuiltInAtmospheres.allIds();
        for (int i = 0; i < atmoIds.size(); i++) {
            final String id = atmoIds.get(i);
            final WorldAtmosphereConfig preset = BuiltInAtmospheres.get(id);
            if (preset != null && preset.equals(this.atmosphere)) {
                this.selectedAtmoPresetIdx = i;
                this.selectedAtmoPresetId = id;
                break;
            }
        }
    }

    @Override
    public boolean isPauseScreen() {
        return false;
    }

    private ZoneEffectLayer currentLayer() {
        if (this.layers.isEmpty()) {
            this.layers.add(ZoneEffectLayer.DEFAULT);
        }
        this.selectedLayerIdx = Mth.clamp(this.selectedLayerIdx, 0, this.layers.size() - 1);
        return this.layers.get(this.selectedLayerIdx);
    }

    private void updateCurrentLayer(final ZoneEffectLayer updated) {
        if (this.layers.isEmpty()) {
            this.layers.add(updated.sanitized());
            this.selectedLayerIdx = 0;
            return;
        }
        this.selectedLayerIdx = Mth.clamp(this.selectedLayerIdx, 0, this.layers.size() - 1);
        this.layers.set(this.selectedLayerIdx, updated.sanitized());
    }

    // ------------------------------------------------------------------
    // Layout & Init
    // ------------------------------------------------------------------

    @Override
    protected void init() {
        super.init();
        if (!ensureCreativeOrClose()) {
            return;
        }
        this.activeEditBoxes.clear();
        this.atmoScrollWidgets.clear();
        this.atmoScrollBaseYs.clear();
        this.draggingSlider = null;
        this.draggingAtmoScrollbar = false;
        this.openDropdown = DropdownKind.NONE;
        this.nameBox = null;
        this.priorityBox = null;
        this.prioritySlider = null;
        this.skyTintToggleBtn = null;
        this.fogColorBox = null;
        this.skyZenithBox = null;
        this.skyHorizonBox = null;
        this.skyboxTintBox = null;
        this.volColorBox = null;
        this.particleIdBox = null;
        this.filterInputBox = null;
        this.filterList = null;
        this.anchorTargetBox = null;
        this.anchorSectionTop = 0;
        this.layerBoxTop = 0;
        this.layerBoxBottom = 0;
        this.volSectionBaseY = 0;
        this.astroSectionBaseY = 0;
        this.atmoMaxScroll = 0;

        this.panelW = Math.min(432, Math.max(336, this.width - 10));
        this.panelH = Math.min(304, Math.max(236, this.height - 8));
        this.panelL = (this.width - this.panelW) / 2;
        this.panelT = (this.height - this.panelH) / 2;
        this.contentT = this.panelT + 22;
        this.contentB = this.panelT + this.panelH - 26;

        final int innerW = this.panelW - 16;
        this.leftX = this.panelL + 8;
        this.leftW = (innerW - 6) * 60 / 100;
        this.rightX = this.leftX + this.leftW + 6;
        this.rightW = (this.panelL + this.panelW - 8) - this.rightX;

        initLeftTabBar();
        if (this.leftTab == LeftTab.VFX_LAYERS) {
            this.activeColorTarget = ColorTarget.NONE;
            this.colorWheel = null;
            initGeneralColumn();
        } else {
            initAtmosphereColumn();
            if (this.activeColorTarget != ColorTarget.NONE) {
                rebuildColorWheelOverlay();
            }
        }
        initFilterColumn();
        initFooter();
    }

    private void initLeftTabBar() {
        final int x = this.leftX + 4;
        final int w = this.leftW - 8;
        final int y = this.contentT + 3;
        final int h = 14;
        final int halfW = (w - 2) / 2;
        final int rightTabW = w - halfW - 2;

        final Component vfxBase = Component.translatable("gui.frontmine.postfx.field.tab.vfx")
                .withStyle(this.leftTab == LeftTab.VFX_LAYERS ? ChatFormatting.YELLOW : ChatFormatting.GRAY);
        final Component vfxLabel = this.vfxEnabled
                ? Component.empty().append(vfxBase).append(Component.literal(" ●").withStyle(ChatFormatting.GREEN))
                : vfxBase;
        this.addRenderableWidget(Button.builder(vfxLabel, b -> switchLeftTab(LeftTab.VFX_LAYERS))
                .bounds(x, y, halfW, h).build());

        final Component atmoBase = Component.translatable("gui.frontmine.postfx.field.tab.atmosphere")
                .withStyle(this.leftTab == LeftTab.ATMOSPHERE ? ChatFormatting.AQUA : ChatFormatting.GRAY);
        final Component atmoLabel = (this.atmosphereEnabled && this.atmosphere.isActive())
                ? Component.empty().append(atmoBase).append(Component.literal(" ●").withStyle(ChatFormatting.GREEN))
                : atmoBase;
        this.addRenderableWidget(Button.builder(atmoLabel, b -> switchLeftTab(LeftTab.ATMOSPHERE))
                .bounds(x + halfW + 2, y, rightTabW, h).build());
    }

    private void switchLeftTab(final LeftTab target) {
        if (this.leftTab == target) {
            return;
        }
        commitTextEdits();
        this.openDropdown = DropdownKind.NONE;
        closeColorPicker();
        this.leftTab = target;
        rebuildWidgets();
    }

    private int[] computeLeftRowMetrics() {
        final int availableH = (this.contentB - 2) - (this.contentT + 19);
        if (availableH >= 220) {
            return new int[]{20, 17};
        }
        if (availableH >= 209) {
            return new int[]{19, 16};
        }
        if (availableH >= 198) {
            return new int[]{18, 15};
        }
        if (availableH >= 187) {
            return new int[]{17, 15};
        }
        if (availableH >= 176) {
            return new int[]{16, 14};
        }
        return new int[]{15, 14};
    }

    private void initGeneralColumn() {
        final int[] metrics = computeLeftRowMetrics();
        final int rowStep = metrics[0];
        final int ctrlH = metrics[1];

        final int x = this.leftX + 4;
        final int w = this.leftW - 8;
        int y = this.contentT + 19;

        // Row 0: Zone-wide Name EditBox + Master Enabled toggle + Independent VFX ON/OFF toggle
        final int enW = Math.min(60, Math.max(48, w * 27 / 100));
        final int vfxW = Math.min(54, Math.max(44, w * 24 / 100));
        final int nameW = Math.max(48, w - enW - vfxW - 4);
        this.nameBox = new EditBox(this.font, x, y, nameW, ctrlH,
                Component.translatable("gui.frontmine.postfx.field.name"));
        this.nameBox.setMaxLength(VisualFieldConfig.MAX_NAME_LEN);
        this.nameBox.setHint(Component.translatable("gui.frontmine.postfx.field.name.hint"));
        this.nameBox.setValue(this.name);
        this.nameBox.setResponder(s -> this.name = s == null ? "" : s);
        this.addRenderableWidget(this.nameBox);
        this.activeEditBoxes.add(this.nameBox);

        final Component enLbl = Component.translatable(
                this.enabled ? "gui.frontmine.postfx.field.enabled.on" : "gui.frontmine.postfx.field.enabled.off")
                .withStyle(this.enabled ? ChatFormatting.GREEN : ChatFormatting.RED);
        this.addRenderableWidget(Button.builder(enLbl, b -> {
            commitTextEdits();
            this.enabled = !this.enabled;
            rebuildWidgets();
        }).bounds(x + nameW + 2, y, enW, ctrlH).build());

        final Component vfxEnLbl = Component.translatable(
                this.vfxEnabled ? "gui.frontmine.postfx.field.vfx_enabled.on" : "gui.frontmine.postfx.field.vfx_enabled.off")
                .withStyle(this.vfxEnabled ? ChatFormatting.GREEN : ChatFormatting.RED);
        final Button vfxEnBtn = Button.builder(vfxEnLbl, b -> {
            commitTextEdits();
            this.vfxEnabled = !this.vfxEnabled;
            rebuildWidgets();
        }).bounds(x + nameW + 2 + enW + 2, y, w - nameW - enW - 4, ctrlH).build();
        vfxEnBtn.setTooltip(Tooltip.create(Component.translatable("gui.frontmine.postfx.field.vfx_enabled.tooltip")));
        this.addRenderableWidget(vfxEnBtn);
        y += rowStep;

        // Row 1: Layers Stack header bar (+ Layer / - Del)
        this.layerBoxTop = y - 2;
        this.layerHeaderY = y;
        final int delW = 38;
        final int addW = 46;
        final int btnH = Math.max(13, ctrlH - 1);
        final Button addLayerBtn = Button.builder(
                        Component.translatable("gui.frontmine.postfx.field.layers.add"),
                        b -> addLayer())
                .bounds(x + w - addW - delW - 2, y, addW, btnH).build();
        addLayerBtn.active = this.layers.size() < ZoneEffectLayer.MAX_LAYERS;
        this.addRenderableWidget(addLayerBtn);

        final Button delLayerBtn = Button.builder(
                        Component.translatable("gui.frontmine.postfx.field.layers.del"),
                        b -> removeSelectedLayer())
                .bounds(x + w - delW, y, delW, btnH).build();
        delLayerBtn.active = this.layers.size() > 1;
        this.addRenderableWidget(delLayerBtn);
        y += rowStep - 1;

        // Row 2: Layer Tabs strip (L1: tunnel_dark [p=0], L2: cyber_glitch [p=10], ...)
        final int layerCount = this.layers.size();
        final int tabGap = 2;
        final int totalGap = tabGap * Math.max(0, layerCount - 1);
        final int tabW = Math.max(18, (w - totalGap) / Math.max(1, layerCount));
        int tx = x;
        for (int i = 0; i < layerCount; i++) {
            final int idx = i;
            final ZoneEffectLayer lyr = this.layers.get(i);
            final int curW = (i == layerCount - 1) ? (x + w - tx) : tabW;
            final String fullLabel = "L" + (i + 1) + ": " + lyr.presetId() + " [p=" + lyr.priority() + "]";
            final String btnText;
            if (curW >= 46) {
                btnText = trimText(fullLabel, curW - 6);
            } else {
                btnText = "L" + (i + 1);
            }
            final boolean sel = idx == this.selectedLayerIdx;
            final Component label = Component.literal(btnText)
                    .withStyle(sel ? ChatFormatting.YELLOW : ChatFormatting.GRAY);
            final Button tabBtn = Button.builder(label, b -> selectLayer(idx))
                    .bounds(tx, y, curW, btnH).build();
            tabBtn.setTooltip(Tooltip.create(Component.literal(
                    fullLabel + " (" + Math.round(lyr.strength() * 100.0f) + "%)")));
            this.addRenderableWidget(tabBtn);
            tx += curW + tabGap;
        }
        y += rowStep;

        final ZoneEffectLayer active = currentLayer();

        // Row 3: Selected Layer Preset selector (< dropdown >) + Edit...
        final int presetRowY = y;
        final int arrowW = 14;
        final int editW = 38;
        final int pickW = Math.max(54, w - arrowW * 2 - editW - 6);
        this.addRenderableWidget(Button.builder(Component.literal("<"), b -> cyclePreset(-1))
                .bounds(x, y, arrowW, ctrlH).build());
        final String presetLabel = trimText("▼ " + displayPresetName(active.presetId()), pickW - 8);
        this.addRenderableWidget(Button.builder(Component.literal(presetLabel),
                        b -> toggleDropdown(DropdownKind.PRESET, x, presetRowY + ctrlH + 1, w - editW - 2))
                .bounds(x + arrowW + 2, y, pickW, ctrlH).build());
        this.addRenderableWidget(Button.builder(Component.literal(">"), b -> cyclePreset(1))
                .bounds(x + arrowW + 2 + pickW + 2, y, arrowW, ctrlH).build());
        this.addRenderableWidget(Button.builder(Component.translatable("gui.frontmine.postfx.field.edit_preset"),
                        b -> openPresetEditor())
                .bounds(x + w - editW, y, editW, ctrlH).build());
        y += rowStep;

        // Row 4: Selected Layer Priority slider + numeric EditBox (-1000..1000)
        final int prioBoxW = 40;
        final int prioSliderW = w - prioBoxW - 3;
        this.priorityBox = new EditBox(this.font, x + prioSliderW + 3, y, prioBoxW, ctrlH, Component.empty());
        this.priorityBox.setMaxLength(5);
        this.priorityBox.setFilter(s -> s.matches("-?[0-9]*"));
        this.priorityBox.setValue(Integer.toString(active.priority()));
        this.prioritySlider = new FieldSlider(x, y, prioSliderW, ctrlH,
                VisualFieldConfig.MIN_PRIORITY, VisualFieldConfig.MAX_PRIORITY, active.priority(),
                v -> Component.translatable("gui.frontmine.postfx.field.priority", (int) Math.round(v)),
                v -> {
                    final int clamped = Mth.clamp((int) Math.round(v), VisualFieldConfig.MIN_PRIORITY, VisualFieldConfig.MAX_PRIORITY);
                    updateCurrentLayer(currentLayer().withPriority(clamped));
                    if (this.priorityBox != null && !this.priorityBox.isFocused()) {
                        this.suppressPrioritySync = true;
                        this.priorityBox.setValue(Integer.toString(clamped));
                        this.suppressPrioritySync = false;
                    }
                });
        this.priorityBox.setResponder(s -> {
            if (this.suppressPrioritySync) {
                return;
            }
            final Integer parsed = tryParseInt(s);
            if (parsed != null) {
                final int clamped = Mth.clamp(parsed, VisualFieldConfig.MIN_PRIORITY, VisualFieldConfig.MAX_PRIORITY);
                updateCurrentLayer(currentLayer().withPriority(clamped));
                if (this.prioritySlider != null && this.draggingSlider != this.prioritySlider) {
                    this.prioritySlider.setDisplayValue(clamped);
                }
            }
        });
        this.addRenderableWidget(this.prioritySlider);
        this.addRenderableWidget(this.priorityBox);
        this.activeEditBoxes.add(this.priorityBox);
        y += rowStep;

        // Row 5: Selected Layer Blend Mode override dropdown
        final int blendRowY = y;
        final Component blendVal = active.blendOverride() == null
                ? Component.translatable("gui.frontmine.postfx.field.blend.default")
                : Component.translatable(active.blendOverride().langKey());
        this.addRenderableWidget(Button.builder(
                        Component.translatable("gui.frontmine.postfx.field.blend", blendVal),
                        b -> toggleDropdown(DropdownKind.BLEND, x, blendRowY + ctrlH + 1, w))
                .bounds(x, y, w, ctrlH).build());
        y += rowStep;

        // Row 6: Selected Layer Render Layer override cycle
        final Component layerVal = active.layerOverride() == null
                ? Component.translatable("gui.frontmine.postfx.field.layer.default")
                : Component.translatable(active.layerOverride().langKey());
        this.addRenderableWidget(Button.builder(
                        Component.translatable("gui.frontmine.postfx.field.layer", layerVal),
                        b -> cycleLayerOverride())
                .bounds(x, y, w, ctrlH).build());
        y += rowStep;

        // Row 7: Selected Layer Strength (0..1)
        this.addRenderableWidget(new FieldSlider(x, y, w, ctrlH, 0.0, 1.0, active.strength(),
                v -> Component.translatable("gui.frontmine.postfx.field.strength", (int) Math.round(v * 100.0)),
                v -> updateCurrentLayer(currentLayer().withStrength((float) Mth.clamp(v, 0.0, 1.0)))));
        this.layerBoxBottom = y + ctrlH + 2;
        y += rowStep + 1;

        // Row 8: Zone-wide Fade In (0..400 ticks)
        this.addRenderableWidget(new FieldSlider(x, y, w, ctrlH, 0.0, VisualFieldConfig.MAX_FADE_TICKS, this.fadeInTicks,
                v -> {
                    final int t = (int) Math.round(v);
                    return Component.translatable("gui.frontmine.postfx.field.fade_in", t,
                            String.format(Locale.ROOT, "%.1f", t / 20.0));
                },
                v -> this.fadeInTicks = Mth.clamp((int) Math.round(v), 0, VisualFieldConfig.MAX_FADE_TICKS)));
        y += rowStep;

        // Row 9: Zone-wide Fade Out (0..400 ticks)
        this.addRenderableWidget(new FieldSlider(x, y, w, ctrlH, 0.0, VisualFieldConfig.MAX_FADE_TICKS, this.fadeOutTicks,
                v -> {
                    final int t = (int) Math.round(v);
                    return Component.translatable("gui.frontmine.postfx.field.fade_out", t,
                            String.format(Locale.ROOT, "%.1f", t / 20.0));
                },
                v -> this.fadeOutTicks = Mth.clamp((int) Math.round(v), 0, VisualFieldConfig.MAX_FADE_TICKS)));
        y += rowStep;

        // Row 10: Zone-wide Edge Feather (0..32 blocks)
        this.addRenderableWidget(new FieldSlider(x, y, w, ctrlH, 0.0, VisualFieldConfig.MAX_FEATHER_BLOCKS, this.edgeFeatherBlocks,
                v -> {
                    final double snapped = Math.round(v * 2.0) * 0.5;
                    return Component.translatable("gui.frontmine.postfx.field.feather",
                            String.format(Locale.ROOT, "%.1f", snapped));
                },
                v -> this.edgeFeatherBlocks = (float) Mth.clamp(Math.round(v * 2.0) * 0.5, 0.0, VisualFieldConfig.MAX_FEATHER_BLOCKS)));
    }

    private void initAtmosphereColumn() {
        final int[] metrics = computeLeftRowMetrics();
        final int rowStep = metrics[0];
        final int ctrlH = metrics[1];

        this.atmoViewportTop = this.contentT + 18;
        this.atmoViewportBottom = this.contentB - 2;
        this.atmoScrollWidgets.clear();
        this.atmoScrollBaseYs.clear();

        final int x = this.leftX + 4;
        final int w = this.leftW - 11; // Leave 3px clean channel on right for slim scrollbar
        int y = this.contentT + 19;

        final WorldAtmosphereConfig a = this.atmosphere;
        final List<String> atmoIds = BuiltInAtmospheres.allIds();
        if (!atmoIds.isEmpty()) {
            this.selectedAtmoPresetIdx = Mth.clamp(this.selectedAtmoPresetIdx, 0, atmoIds.size() - 1);
        }

        // Row 0: Independent Atmosphere ON/OFF toggle + Built-in Atmosphere Preset dropdown (< | ▼ Presets | > | ×)
        final int atmoEnW = Math.min(76, Math.max(58, w * 33 / 100));
        final int arrowW = 14;
        final int resetW = 16;
        final int presetNameW = Math.max(44, w - atmoEnW - arrowW * 2 - resetW - 8);

        final Component atmoEnLbl = Component.translatable(this.atmosphereEnabled
                        ? "gui.frontmine.postfx.atmo.enabled.on" : "gui.frontmine.postfx.atmo.enabled.off")
                .withStyle(this.atmosphereEnabled ? ChatFormatting.GREEN : ChatFormatting.RED);
        final Button atmoEnBtn = Button.builder(atmoEnLbl, b -> {
            commitTextEdits();
            this.atmosphereEnabled = !this.atmosphereEnabled;
            rebuildWidgets();
        }).bounds(x, y, atmoEnW, ctrlH).build();
        atmoEnBtn.setTooltip(Tooltip.create(Component.translatable("gui.frontmine.postfx.atmo.enabled.tooltip")));
        addAtmoWidget(atmoEnBtn);

        final int presetStartX = x + atmoEnW + 2;
        addAtmoWidget(Button.builder(Component.literal("<"), b -> cycleAndApplyAtmoPreset(-1))
                .bounds(presetStartX, y, arrowW, ctrlH).build());
        final String presetCaption = !this.selectedAtmoPresetId.isEmpty()
                ? BuiltInAtmospheres.displayName(this.selectedAtmoPresetId)
                : Component.translatable("gui.frontmine.postfx.atmo.presets").getString();
        final Button atmoDropBtn = Button.builder(
                        Component.literal(trimText("▼ " + presetCaption, presetNameW - 6)).withStyle(ChatFormatting.AQUA),
                        b -> toggleDropdown(DropdownKind.ATMO_PRESET, x, b.getY() + b.getHeight() + 1, Math.max(200, w)))
                .bounds(presetStartX + arrowW + 2, y, presetNameW, ctrlH).build();
        atmoDropBtn.setTooltip(Tooltip.create(Component.translatable("gui.frontmine.postfx.atmo.preset_dropdown.tooltip")));
        addAtmoWidget(atmoDropBtn);
        addAtmoWidget(Button.builder(Component.literal(">"), b -> cycleAndApplyAtmoPreset(1))
                .bounds(presetStartX + arrowW + 2 + presetNameW + 2, y, arrowW, ctrlH).build());
        final Button clearAtmoBtn = Button.builder(
                        Component.literal("×").withStyle(ChatFormatting.RED),
                        b -> clearAtmosphereDraft())
                .bounds(x + w - resetW, y, resetW, ctrlH).build();
        clearAtmoBtn.setTooltip(Tooltip.create(Component.translatable("gui.frontmine.postfx.atmo.clear.tooltip")));
        addAtmoWidget(clearAtmoBtn);
        y += rowStep;

        // Row 1: Fog toggle + Fog Color Swatch (HSV Wheel) + Hex + Fog Shape (Sphere/Cylinder)
        final int fogBtnW = 52;
        final int swW = 14;
        final int hexW = 52;
        final int shapeX = x + fogBtnW + 2 + swW + 2 + hexW + 2;
        final int shapeW = Math.max(44, (x + w) - shapeX);

        final Component fogLbl = Component.translatable(a.fogEnabled()
                        ? "gui.frontmine.postfx.atmo.fog.on" : "gui.frontmine.postfx.atmo.fog.off")
                .withStyle(a.fogEnabled() ? ChatFormatting.GREEN : ChatFormatting.GRAY);
        addAtmoWidget(Button.builder(fogLbl, b -> {
            commitTextEdits();
            this.atmosphere = this.atmosphere.toBuilder().fogEnabled(!this.atmosphere.fogEnabled()).build();
            rebuildWidgets();
        }).bounds(x, y, fogBtnW, ctrlH).build());

        addColorSwatchButton(x + fogBtnW + 2, y, swW, ctrlH, ColorTarget.FOG, () -> this.atmosphere.fogColor());
        this.fogColorBox = createHexBox(x + fogBtnW + 2 + swW + 2, y, hexW, ctrlH, a.fogColor(),
                ColorTarget.FOG,
                rgb -> this.atmosphere = this.atmosphere.toBuilder().fogColor(rgb).build());
        this.fogColorBox.setTooltip(Tooltip.create(Component.translatable("gui.frontmine.postfx.atmo.fog_color.tooltip")));

        final boolean isCyl = a.fogShape() == WorldAtmosphereConfig.FOG_SHAPE_CYLINDER;
        final Component shapeLbl = Component.translatable(isCyl
                ? "gui.frontmine.postfx.atmo.fog_shape.cylinder"
                : "gui.frontmine.postfx.atmo.fog_shape.sphere");
        addAtmoWidget(Button.builder(shapeLbl, b -> {
            commitTextEdits();
            final int nextShape = this.atmosphere.fogShape() == WorldAtmosphereConfig.FOG_SHAPE_CYLINDER
                    ? WorldAtmosphereConfig.FOG_SHAPE_SPHERE
                    : WorldAtmosphereConfig.FOG_SHAPE_CYLINDER;
            this.atmosphere = this.atmosphere.toBuilder().fogShape(nextShape).build();
            rebuildWidgets();
        }).bounds(shapeX, y, shapeW, ctrlH).build());
        y += rowStep;

        // Row 2: Fog Near (0..512) | Fog Far (2..1024)
        final int halfW = (w - 2) / 2;
        final int rightHalfW = w - halfW - 2;
        addAtmoWidget(new FieldSlider(x, y, halfW, ctrlH,
                WorldAtmosphereConfig.MIN_FOG_NEAR, WorldAtmosphereConfig.MAX_FOG_NEAR, a.fogNear(),
                v -> Component.translatable("gui.frontmine.postfx.atmo.fog_near", (int) Math.round(v)),
                v -> {
                    final float near = (float) Math.round(v);
                    final float far = Math.max(near + 1.0f, this.atmosphere.fogFar());
                    this.atmosphere = this.atmosphere.toBuilder().fogNear(near).fogFar(far).build();
                }));
        addAtmoWidget(new FieldSlider(x + halfW + 2, y, rightHalfW, ctrlH,
                WorldAtmosphereConfig.MIN_FOG_FAR, WorldAtmosphereConfig.MAX_FOG_FAR, a.fogFar(),
                v -> Component.translatable("gui.frontmine.postfx.atmo.fog_far", (int) Math.round(v)),
                v -> {
                    final float far = (float) Math.round(v);
                    final float near = Math.min(this.atmosphere.fogNear(), Math.max(0.0f, far - 1.0f));
                    this.atmosphere = this.atmosphere.toBuilder().fogNear(near).fogFar(far).build();
                }));
        y += rowStep;

        // Row 3: Fog Density (0..100%)
        addAtmoWidget(new FieldSlider(x, y, w, ctrlH, 0.0, 1.0, a.fogDensity(),
                v -> Component.translatable("gui.frontmine.postfx.atmo.fog_density", (int) Math.round(v * 100.0)),
                v -> this.atmosphere = this.atmosphere.toBuilder().fogDensity((float) Mth.clamp(v, 0.0, 1.0)).build()));
        y += rowStep;

        // Row 4: Sky Tint toggle + Zenith Swatch/Hex + Horizon Swatch/Hex
        final int skyBtnW = 54;
        final int skySwW = 13;
        final int remSkyW = w - skyBtnW - 2;
        final int skyHalf = (remSkyW - 2) / 2;
        final int skyHexW1 = Math.max(36, skyHalf - skySwW - 2);
        final int skyHexW2 = Math.max(36, (remSkyW - skyHalf - 2) - skySwW - 2);

        final Component skyLbl = Component.translatable(a.skyTintEnabled()
                        ? "gui.frontmine.postfx.atmo.sky_tint.on" : "gui.frontmine.postfx.atmo.sky_tint.off")
                .withStyle(a.skyTintEnabled() ? ChatFormatting.GREEN : ChatFormatting.GRAY);
        this.skyTintToggleBtn = addAtmoWidget(Button.builder(skyLbl, b -> {
            commitTextEdits();
            this.atmosphere = this.atmosphere.toBuilder().skyTintEnabled(!this.atmosphere.skyTintEnabled()).build();
            rebuildWidgets();
        }).bounds(x, y, skyBtnW, ctrlH).build());

        final int zenithSwX = x + skyBtnW + 2;
        addColorSwatchButton(zenithSwX, y, skySwW, ctrlH, ColorTarget.SKY_ZENITH, () -> this.atmosphere.skyZenithColor());
        this.skyZenithBox = createHexBox(zenithSwX + skySwW + 2, y, skyHexW1, ctrlH, a.skyZenithColor(),
                ColorTarget.SKY_ZENITH,
                rgb -> {
                    final boolean changed = rgb != this.atmosphere.skyZenithColor();
                    this.atmosphere = this.atmosphere.toBuilder()
                            .skyZenithColor(rgb)
                            .skyTintEnabled(this.atmosphere.skyTintEnabled() || changed)
                            .build();
                    if (changed) {
                        refreshSkyTintButtonLabel();
                    }
                });
        this.skyZenithBox.setTooltip(Tooltip.create(Component.translatable("gui.frontmine.postfx.atmo.sky_zenith.tooltip")));

        final int horizonSwX = zenithSwX + skyHalf + 2;
        addColorSwatchButton(horizonSwX, y, skySwW, ctrlH, ColorTarget.SKY_HORIZON, () -> this.atmosphere.skyHorizonColor());
        this.skyHorizonBox = createHexBox(horizonSwX + skySwW + 2, y, skyHexW2, ctrlH, a.skyHorizonColor(),
                ColorTarget.SKY_HORIZON,
                rgb -> {
                    final boolean changed = rgb != this.atmosphere.skyHorizonColor();
                    this.atmosphere = this.atmosphere.toBuilder()
                            .skyHorizonColor(rgb)
                            .skyTintEnabled(this.atmosphere.skyTintEnabled() || changed)
                            .build();
                    if (changed) {
                        refreshSkyTintButtonLabel();
                    }
                });
        this.skyHorizonBox.setTooltip(Tooltip.create(Component.translatable("gui.frontmine.postfx.atmo.sky_horizon.tooltip")));
        y += rowStep;

        // Row 5: Skybox selector (< | ▼ Skybox: ... | >)
        final int skyPickW = Math.max(60, w - arrowW * 2 - 4);
        addAtmoWidget(Button.builder(Component.literal("<"), b -> cycleSkybox(-1))
                .bounds(x, y, arrowW, ctrlH).build());
        final String skyDisplay = displaySkyboxName(a.skyboxId());
        final String skyBtnText = trimText("▼ " + Component.translatable("gui.frontmine.postfx.atmo.skybox", skyDisplay).getString(),
                skyPickW - 6);
        addAtmoWidget(Button.builder(Component.literal(skyBtnText),
                        b -> toggleDropdown(DropdownKind.SKYBOX, x, b.getY() + b.getHeight() + 1, w))
                .bounds(x + arrowW + 2, y, skyPickW, ctrlH).build());
        addAtmoWidget(Button.builder(Component.literal(">"), b -> cycleSkybox(1))
                .bounds(x + arrowW + 2 + skyPickW + 2, y, arrowW, ctrlH).build());
        y += rowStep;

        // Row 6: Skybox Opacity (0..100%) | Rotation Speed (-2.0..2.0)
        addAtmoWidget(new FieldSlider(x, y, halfW, ctrlH, 0.0, 1.0, a.skyboxOpacity(),
                v -> Component.translatable("gui.frontmine.postfx.atmo.skybox_opacity", (int) Math.round(v * 100.0)),
                v -> this.atmosphere = this.atmosphere.toBuilder().skyboxOpacity((float) Mth.clamp(v, 0.0, 1.0)).build()));
        addAtmoWidget(new FieldSlider(x + halfW + 2, y, rightHalfW, ctrlH, -2.0, 2.0,
                Mth.clamp(a.skyboxRotationSpeed(), -2.0f, 2.0f),
                v -> Component.translatable("gui.frontmine.postfx.atmo.skybox_rot",
                        String.format(Locale.ROOT, "%.2f", Math.round(v * 100.0) / 100.0)),
                v -> {
                    final float snapped = (float) (Math.round(v * 100.0) / 100.0);
                    this.atmosphere = this.atmosphere.toBuilder().skyboxRotationSpeed(snapped).build();
                }));
        y += rowStep;

        // Row 7: 3D Ambient Particles toggle + Particle ID EditBox + ▼ Registered Particles Dropdown
        final int partBtnW = 68;
        final int partDropW = 16;
        final int partBoxW = Math.max(48, w - partBtnW - partDropW - 4);
        final Component partLbl = Component.translatable(a.particlesEnabled()
                        ? "gui.frontmine.postfx.atmo.particles.on" : "gui.frontmine.postfx.atmo.particles.off")
                .withStyle(a.particlesEnabled() ? ChatFormatting.GREEN : ChatFormatting.GRAY);
        addAtmoWidget(Button.builder(partLbl, b -> {
            commitTextEdits();
            this.atmosphere = this.atmosphere.toBuilder().particlesEnabled(!this.atmosphere.particlesEnabled()).build();
            rebuildWidgets();
        }).bounds(x, y, partBtnW, ctrlH).build());

        this.particleFilterActive = false;
        this.particleIdBox = new EditBox(this.font, x + partBtnW + 2, y, partBoxW, ctrlH,
                Component.translatable("gui.frontmine.postfx.atmo.particle_id"));
        this.particleIdBox.setMaxLength(WorldAtmosphereConfig.MAX_ID_LEN);
        this.particleIdBox.setHint(Component.literal("minecraft:ash"));
        this.particleIdBox.setValue(a.particleId());
        this.particleIdBox.setTooltip(Tooltip.create(Component.translatable("gui.frontmine.postfx.atmo.particle_id.tooltip")));
        this.particleIdBox.setResponder(s -> {
            this.particleFilterActive = true;
            if (this.openDropdown == DropdownKind.PARTICLE) {
                this.dropdownScroll = 0;
            }
            if (s != null && !s.isBlank()) {
                this.atmosphere = this.atmosphere.toBuilder().particleId(s).build();
            }
        });
        addAtmoWidget(this.particleIdBox);
        this.activeEditBoxes.add(this.particleIdBox);

        final Button partDropBtn = Button.builder(Component.literal("▼"),
                        b -> toggleDropdown(DropdownKind.PARTICLE, x, b.getY() + b.getHeight() + 1, Math.max(196, w)))
                .bounds(x + partBtnW + 2 + partBoxW + 2, y, partDropW, ctrlH).build();
        partDropBtn.setTooltip(Tooltip.create(Component.translatable("gui.frontmine.postfx.atmo.particle_dropdown.tooltip")));
        addAtmoWidget(partDropBtn);
        y += rowStep;

        // Row 8: Particle Count (0..80) | Particle Radius (1..64)
        addAtmoWidget(new FieldSlider(x, y, halfW, ctrlH,
                WorldAtmosphereConfig.MIN_PARTICLE_COUNT, WorldAtmosphereConfig.MAX_PARTICLE_COUNT, a.particleCount(),
                v -> Component.translatable("gui.frontmine.postfx.atmo.particle_count", (int) Math.round(v)),
                v -> this.atmosphere = this.atmosphere.toBuilder().particleCount((int) Math.round(v)).build()));
        addAtmoWidget(new FieldSlider(x + halfW + 2, y, rightHalfW, ctrlH,
                WorldAtmosphereConfig.MIN_PARTICLE_RADIUS, WorldAtmosphereConfig.MAX_PARTICLE_RADIUS, a.particleRadius(),
                v -> Component.translatable("gui.frontmine.postfx.atmo.particle_radius", (int) Math.round(v)),
                v -> this.atmosphere = this.atmosphere.toBuilder().particleRadius((float) Math.round(v)).build()));
        y += rowStep;

        // Row 9: Particle Velocity Vx / Vy / Vz (-2.0..2.0)
        final int thirdW = (w - 4) / 3;
        final int lastThirdW = w - thirdW * 2 - 4;
        addAtmoWidget(new FieldSlider(x, y, thirdW, ctrlH, -2.0, 2.0, a.particleVx(),
                v -> Component.translatable("gui.frontmine.postfx.atmo.particle_vx",
                        String.format(Locale.ROOT, "%.2f", Math.round(v * 50.0) / 50.0)),
                v -> this.atmosphere = this.atmosphere.toBuilder().particleVx((float) (Math.round(v * 50.0) / 50.0)).build()));
        addAtmoWidget(new FieldSlider(x + thirdW + 2, y, thirdW, ctrlH, -2.0, 2.0, a.particleVy(),
                v -> Component.translatable("gui.frontmine.postfx.atmo.particle_vy",
                        String.format(Locale.ROOT, "%.2f", Math.round(v * 50.0) / 50.0)),
                v -> this.atmosphere = this.atmosphere.toBuilder().particleVy((float) (Math.round(v * 50.0) / 50.0)).build()));
        addAtmoWidget(new FieldSlider(x + thirdW * 2 + 4, y, lastThirdW, ctrlH, -2.0, 2.0, a.particleVz(),
                v -> Component.translatable("gui.frontmine.postfx.atmo.particle_vz",
                        String.format(Locale.ROOT, "%.2f", Math.round(v * 50.0) / 50.0)),
                v -> this.atmosphere = this.atmosphere.toBuilder().particleVz((float) (Math.round(v * 50.0) / 50.0)).build()));
        y += rowStep;

        // Row 10: Particle Spread (0..1.0) | Skybox Tint Swatch (HSV Wheel) + Hex
        final int spreadW = (w - 4) * 56 / 100;
        final int tintBoxW = Math.max(46, w - spreadW - 4 - swW - 2);
        addAtmoWidget(new FieldSlider(x, y, spreadW, ctrlH, 0.0, WorldAtmosphereConfig.MAX_PARTICLE_SPREAD,
                a.particleSpread(),
                v -> Component.translatable("gui.frontmine.postfx.atmo.particle_spread",
                        String.format(Locale.ROOT, "%.2f", Math.round(v * 100.0) / 100.0)),
                v -> this.atmosphere = this.atmosphere.toBuilder()
                        .particleSpread((float) (Math.round(v * 100.0) / 100.0)).build()));

        final int skyTintSwX = x + spreadW + 4;
        addColorSwatchButton(skyTintSwX, y, swW, ctrlH, ColorTarget.SKYBOX_TINT, () -> this.atmosphere.skyboxTint());
        this.skyboxTintBox = createHexBox(skyTintSwX + swW + 2, y, tintBoxW, ctrlH, a.skyboxTint(),
                ColorTarget.SKYBOX_TINT,
                rgb -> this.atmosphere = this.atmosphere.toBuilder().skyboxTint(rgb).build());
        this.skyboxTintBox.setTooltip(Tooltip.create(Component.translatable("gui.frontmine.postfx.atmo.skybox_tint.tooltip")));
        y += rowStep + 3;

        // Compact Volumetric / Dust section (Phase 10)
        this.volSectionBaseY = y;
        y += 12;

        // Row 11: Volumetric: ON/OFF toggle + Volumetric Tint Swatch (HSV Wheel) + Hex
        final int volBtnW = Math.min(92, Math.max(76, w * 40 / 100));
        final int volHexW = Math.max(52, w - volBtnW - 2 - swW - 2);
        final Component volLbl = Component.translatable(a.volEnabled()
                        ? "gui.frontmine.postfx.atmo.vol.on" : "gui.frontmine.postfx.atmo.vol.off")
                .withStyle(a.volEnabled() ? ChatFormatting.GREEN : ChatFormatting.GRAY);
        final Button volToggleBtn = Button.builder(volLbl, b -> {
            commitTextEdits();
            this.atmosphere = this.atmosphere.toBuilder().volEnabled(!this.atmosphere.volEnabled()).build();
            rebuildWidgets();
        }).bounds(x, y, volBtnW, ctrlH).build();
        addAtmoWidget(volToggleBtn);

        final int volSwX = x + volBtnW + 2;
        addColorSwatchButton(volSwX, y, swW, ctrlH, ColorTarget.VOLUMETRIC, () -> this.atmosphere.volColor());
        this.volColorBox = createHexBox(volSwX + swW + 2, y, volHexW, ctrlH, a.volColor(),
                ColorTarget.VOLUMETRIC,
                rgb -> this.atmosphere = this.atmosphere.toBuilder().volColor(rgb).build());
        this.volColorBox.setTooltip(Tooltip.create(Component.translatable("gui.frontmine.postfx.atmo.vol.color.tooltip")));
        y += rowStep;

        // Row 12: Vol Density (0..100%) | Light Shafts (0..100%)
        addAtmoWidget(new FieldSlider(x, y, halfW, ctrlH, 0.0, 1.0, a.volDensity(),
                v -> Component.translatable("gui.frontmine.postfx.atmo.vol.density", (int) Math.round(v * 100.0)),
                v -> this.atmosphere = this.atmosphere.toBuilder().volDensity((float) Mth.clamp(v, 0.0, 1.0)).build()));
        addAtmoWidget(new FieldSlider(x + halfW + 2, y, rightHalfW, ctrlH, 0.0, 1.0, a.volShaftStrength(),
                v -> Component.translatable("gui.frontmine.postfx.atmo.vol.shafts", (int) Math.round(v * 100.0)),
                v -> this.atmosphere = this.atmosphere.toBuilder().volShaftStrength((float) Mth.clamp(v, 0.0, 1.0)).build()));
        y += rowStep;

        // Row 13: Dust Motes (0..100%) | Light Scatter (0..100%)
        addAtmoWidget(new FieldSlider(x, y, halfW, ctrlH, 0.0, 1.0, a.volDustStrength(),
                v -> Component.translatable("gui.frontmine.postfx.atmo.vol.dust", (int) Math.round(v * 100.0)),
                v -> this.atmosphere = this.atmosphere.toBuilder().volDustStrength((float) Mth.clamp(v, 0.0, 1.0)).build()));
        addAtmoWidget(new FieldSlider(x + halfW + 2, y, rightHalfW, ctrlH, 0.0, 1.0, a.volLightScatter(),
                v -> Component.translatable("gui.frontmine.postfx.atmo.vol.scatter", (int) Math.round(v * 100.0)),
                v -> this.atmosphere = this.atmosphere.toBuilder().volLightScatter((float) Mth.clamp(v, 0.0, 1.0)).build()));
        y += rowStep;

        // Row 14: Ground Height Falloff (0..100%)
        addAtmoWidget(new FieldSlider(x, y, w, ctrlH, 0.0, 1.0, a.volHeightFalloff(),
                v -> Component.translatable("gui.frontmine.postfx.atmo.vol.height", (int) Math.round(v * 100.0)),
                v -> this.atmosphere = this.atmosphere.toBuilder().volHeightFalloff((float) Mth.clamp(v, 0.0, 1.0)).build()));
        y += rowStep + 3;

        // Compact Astronomical Sky section (v0.1.27)
        this.astroSectionBaseY = y;
        y += 12;

        // Row 15: Astro Sky: ON / OFF toggle
        final Component astroLbl = Component.translatable(a.astroEnabled()
                        ? "gui.frontmine.postfx.atmo.astro.on" : "gui.frontmine.postfx.atmo.astro.off")
                .withStyle(a.astroEnabled() ? ChatFormatting.GREEN : ChatFormatting.GRAY);
        final Button astroToggleBtn = Button.builder(astroLbl, b -> {
            commitTextEdits();
            this.atmosphere = this.atmosphere.toBuilder().astroEnabled(!this.atmosphere.astroEnabled()).build();
            rebuildWidgets();
        }).bounds(x, y, w, ctrlH).build();
        astroToggleBtn.setTooltip(Tooltip.create(Component.translatable("gui.frontmine.postfx.atmo.astro.tooltip")));
        addAtmoWidget(astroToggleBtn);
        y += rowStep;

        // Row 16: Latitude (-90..90 deg N) | Bortle (1.0..9.0)
        addAtmoWidget(new FieldSlider(x, y, halfW, ctrlH,
                WorldAtmosphereConfig.MIN_ASTRO_LATITUDE, WorldAtmosphereConfig.MAX_ASTRO_LATITUDE, a.astroLatitude(),
                v -> Component.translatable("gui.frontmine.postfx.atmo.astro.latitude", (int) Math.round(v)),
                v -> this.atmosphere = this.atmosphere.toBuilder()
                        .astroLatitude((float) Mth.clamp(Math.round(v), -90, 90)).build()));
        addAtmoWidget(new FieldSlider(x + halfW + 2, y, rightHalfW, ctrlH,
                WorldAtmosphereConfig.MIN_ASTRO_BORTLE, WorldAtmosphereConfig.MAX_ASTRO_BORTLE, a.astroBortle(),
                v -> Component.translatable("gui.frontmine.postfx.atmo.astro.bortle",
                        String.format(Locale.ROOT, "%.1f", Math.round(v * 10.0) / 10.0)),
                v -> this.atmosphere = this.atmosphere.toBuilder()
                        .astroBortle((float) (Math.round(v * 10.0) / 10.0)).build()));
        y += rowStep;

        // Row 17: Stars (0..250%) | Milky Way (0..150%)
        addAtmoWidget(new FieldSlider(x, y, halfW, ctrlH,
                WorldAtmosphereConfig.MIN_ASTRO_STAR_BRIGHTNESS, WorldAtmosphereConfig.MAX_ASTRO_STAR_BRIGHTNESS, a.astroStarBrightness(),
                v -> Component.translatable("gui.frontmine.postfx.atmo.astro.stars", (int) Math.round(v * 100.0)),
                v -> this.atmosphere = this.atmosphere.toBuilder()
                        .astroStarBrightness((float) (Math.round(v * 100.0) / 100.0)).build()));
        addAtmoWidget(new FieldSlider(x + halfW + 2, y, rightHalfW, ctrlH,
                WorldAtmosphereConfig.MIN_ASTRO_MILKY_WAY, WorldAtmosphereConfig.MAX_ASTRO_MILKY_WAY, a.astroMilkyWay(),
                v -> Component.translatable("gui.frontmine.postfx.atmo.astro.milky_way", (int) Math.round(v * 100.0)),
                v -> this.atmosphere = this.atmosphere.toBuilder()
                        .astroMilkyWay((float) (Math.round(v * 100.0) / 100.0)).build()));
        y += rowStep;

        // Row 18: Nebulae / DSO (0..200%) | Twinkle (0..100%)
        addAtmoWidget(new FieldSlider(x, y, halfW, ctrlH,
                WorldAtmosphereConfig.MIN_ASTRO_DSO_BRIGHTNESS, WorldAtmosphereConfig.MAX_ASTRO_DSO_BRIGHTNESS, a.astroDsoBrightness(),
                v -> Component.translatable("gui.frontmine.postfx.atmo.astro.dso", (int) Math.round(v * 100.0)),
                v -> this.atmosphere = this.atmosphere.toBuilder()
                        .astroDsoBrightness((float) (Math.round(v * 100.0) / 100.0)).build()));
        addAtmoWidget(new FieldSlider(x + halfW + 2, y, rightHalfW, ctrlH,
                WorldAtmosphereConfig.MIN_ASTRO_TWINKLE, WorldAtmosphereConfig.MAX_ASTRO_TWINKLE, a.astroTwinkle(),
                v -> Component.translatable("gui.frontmine.postfx.atmo.astro.twinkle", (int) Math.round(v * 100.0)),
                v -> this.atmosphere = this.atmosphere.toBuilder()
                        .astroTwinkle((float) (Math.round(v * 100.0) / 100.0)).build()));
        y += rowStep;

        // Row 19: Moon Size (1..15x, default 3.9x ≈ 2.0°) | Sun Size (1..15x, default 3.8x ≈ 2.0°)
        // — matched apparent sizes keep the real Sun:Moon ratio ≈1:1.
        addAtmoWidget(new FieldSlider(x, y, halfW, ctrlH,
                WorldAtmosphereConfig.MIN_ASTRO_MOON_SCALE, WorldAtmosphereConfig.MAX_ASTRO_MOON_SCALE, a.astroMoonScale(),
                v -> Component.translatable("gui.frontmine.postfx.atmo.astro.moon_scale",
                        String.format(Locale.ROOT, "%.2f", Math.round(v * 20.0) / 20.0)),
                v -> this.atmosphere = this.atmosphere.toBuilder()
                        .astroMoonScale((float) (Math.round(v * 20.0) / 20.0)).build()));
        addAtmoWidget(new FieldSlider(x + halfW + 2, y, rightHalfW, ctrlH,
                WorldAtmosphereConfig.MIN_ASTRO_SUN_SCALE, WorldAtmosphereConfig.MAX_ASTRO_SUN_SCALE, a.astroSunScale(),
                v -> Component.translatable("gui.frontmine.postfx.atmo.astro.sun_scale",
                        String.format(Locale.ROOT, "%.2f", Math.round(v * 20.0) / 20.0)),
                v -> this.atmosphere = this.atmosphere.toBuilder()
                        .astroSunScale((float) (Math.round(v * 20.0) / 20.0)).build()));
        y += rowStep;

        // Row 20: Season / Sidereal Offset (0..360 deg)
        addAtmoWidget(new FieldSlider(x, y, w, ctrlH,
                WorldAtmosphereConfig.MIN_ASTRO_SEASON_DEG, WorldAtmosphereConfig.MAX_ASTRO_SEASON_DEG, a.astroSeasonDeg(),
                v -> Component.translatable("gui.frontmine.postfx.atmo.astro.season", (int) Math.round(v)),
                v -> this.atmosphere = this.atmosphere.toBuilder()
                        .astroSeasonDeg((float) Mth.clamp(Math.round(v), 0, 360)).build()));
        y += rowStep;

        // Row 21: Daytime Moon Visibility (0..100%) | Solar Glare Fade (0..60 deg elongation)
        addAtmoWidget(new FieldSlider(x, y, halfW, ctrlH,
                WorldAtmosphereConfig.MIN_ASTRO_MOON_DAY_VISIBILITY, WorldAtmosphereConfig.MAX_ASTRO_MOON_DAY_VISIBILITY,
                a.astroMoonDayVisibility(),
                v -> Component.translatable("gui.frontmine.postfx.atmo.astro.moon_day_vis", (int) Math.round(v * 100.0)),
                v -> this.atmosphere = this.atmosphere.toBuilder()
                        .astroMoonDayVisibility((float) (Math.round(v * 100.0) / 100.0)).build()));
        addAtmoWidget(new FieldSlider(x + halfW + 2, y, rightHalfW, ctrlH,
                WorldAtmosphereConfig.MIN_ASTRO_MOON_GLARE_FADE_DEG, WorldAtmosphereConfig.MAX_ASTRO_MOON_GLARE_FADE_DEG,
                a.astroMoonGlareFadeDeg(),
                v -> Component.translatable("gui.frontmine.postfx.atmo.astro.moon_glare", (int) Math.round(v)),
                v -> this.atmosphere = this.atmosphere.toBuilder()
                        .astroMoonGlareFadeDeg((float) Mth.clamp(Math.round(v), 0, 60)).build()));
        y += rowStep;

        // Row 22: 22° Halo toggle | Libration + perigee toggle
        final int astroToggleHalfW = (w - 2) / 2;
        final Component haloLbl = Component.translatable(a.astroHaloEnabled()
                        ? "gui.frontmine.postfx.atmo.astro.halo.on" : "gui.frontmine.postfx.atmo.astro.halo.off")
                .withStyle(a.astroHaloEnabled() ? ChatFormatting.GREEN : ChatFormatting.GRAY);
        final Button haloToggleBtn = Button.builder(haloLbl, b -> {
            commitTextEdits();
            this.atmosphere = this.atmosphere.toBuilder().astroHaloEnabled(!this.atmosphere.astroHaloEnabled()).build();
            rebuildWidgets();
        }).bounds(x, y, astroToggleHalfW, ctrlH).build();
        haloToggleBtn.setTooltip(Tooltip.create(Component.translatable("gui.frontmine.postfx.atmo.astro.halo.tooltip")));
        addAtmoWidget(haloToggleBtn);

        final Component libLbl = Component.translatable(a.astroLibration()
                        ? "gui.frontmine.postfx.atmo.astro.libration.on" : "gui.frontmine.postfx.atmo.astro.libration.off")
                .withStyle(a.astroLibration() ? ChatFormatting.GREEN : ChatFormatting.GRAY);
        final Button libToggleBtn = Button.builder(libLbl, b -> {
            commitTextEdits();
            this.atmosphere = this.atmosphere.toBuilder().astroLibration(!this.atmosphere.astroLibration()).build();
            rebuildWidgets();
        }).bounds(x + astroToggleHalfW + 2, y, w - astroToggleHalfW - 2, ctrlH).build();
        libToggleBtn.setTooltip(Tooltip.create(Component.translatable("gui.frontmine.postfx.atmo.astro.libration.tooltip")));
        addAtmoWidget(libToggleBtn);
        y += rowStep;

        // Row 23: Lunar cycle — vanilla 8-day (default, matches True Darkness) vs 29.53-day synodic
        final Component synodicLbl = Component.translatable(a.astroMoonSynodic()
                        ? "gui.frontmine.postfx.atmo.astro.synodic.on" : "gui.frontmine.postfx.atmo.astro.synodic.off")
                .withStyle(a.astroMoonSynodic() ? ChatFormatting.GREEN : ChatFormatting.GRAY);
        final Button synodicToggleBtn = Button.builder(synodicLbl, b -> {
            commitTextEdits();
            this.atmosphere = this.atmosphere.toBuilder().astroMoonSynodic(!this.atmosphere.astroMoonSynodic()).build();
            rebuildWidgets();
        }).bounds(x, y, w, ctrlH).build();
        synodicToggleBtn.setTooltip(Tooltip.create(Component.translatable("gui.frontmine.postfx.atmo.astro.synodic.tooltip")));
        addAtmoWidget(synodicToggleBtn);
        y += rowStep;

        // Row 24: Reset astro parameters to built-in defaults | Reset dimension-global atmosphere (OP2 command)
        final Button astroResetBtn = Button.builder(
                Component.translatable("gui.frontmine.postfx.atmo.astro.reset_defaults"),
                b -> resetAstroDraft())
                .bounds(x, y, astroToggleHalfW, ctrlH).build();
        astroResetBtn.setTooltip(Tooltip.create(Component.translatable("gui.frontmine.postfx.atmo.astro.reset_defaults.tooltip")));
        addAtmoWidget(astroResetBtn);

        final Button globalResetBtn = Button.builder(
                Component.translatable("gui.frontmine.postfx.atmo.astro.reset_global"),
                b -> sendGlobalAstroReset())
                .bounds(x + astroToggleHalfW + 2, y, w - astroToggleHalfW - 2, ctrlH).build();
        globalResetBtn.setTooltip(Tooltip.create(Component.translatable("gui.frontmine.postfx.atmo.astro.reset_global.tooltip")));
        globalResetBtn.active = this.minecraft != null && this.minecraft.player != null
                && this.minecraft.player.hasPermissions(2);
        addAtmoWidget(globalResetBtn);

        final int contentBottom = y + ctrlH + 3;
        this.atmoMaxScroll = Math.max(0, contentBottom - this.atmoViewportBottom);
        this.atmoScroll = Mth.clamp(this.atmoScroll, 0, this.atmoMaxScroll);
        applyAtmoScroll();
    }

    private <T extends AbstractWidget> T addAtmoWidget(final T widget) {
        this.addWidget(widget);
        this.atmoScrollWidgets.add(widget);
        this.atmoScrollBaseYs.add(widget.getY());
        return widget;
    }

    private void applyAtmoScroll() {
        this.atmoScroll = Mth.clamp(this.atmoScroll, 0, this.atmoMaxScroll);
        for (int i = 0, n = this.atmoScrollWidgets.size(); i < n; i++) {
            final AbstractWidget widget = this.atmoScrollWidgets.get(i);
            final int wy = this.atmoScrollBaseYs.get(i) - this.atmoScroll;
            widget.setY(wy);
            widget.visible = (wy + widget.getHeight() > this.atmoViewportTop) && (wy < this.atmoViewportBottom);
        }
    }

    private void refreshSkyTintButtonLabel() {
        if (this.skyTintToggleBtn != null) {
            final boolean on = this.atmosphere.skyTintEnabled();
            this.skyTintToggleBtn.setMessage(Component.translatable(
                            on ? "gui.frontmine.postfx.atmo.sky_tint.on" : "gui.frontmine.postfx.atmo.sky_tint.off")
                    .withStyle(on ? ChatFormatting.GREEN : ChatFormatting.GRAY));
        }
    }

    private void addColorSwatchButton(final int x, final int y, final int w, final int h,
                                      final ColorTarget target, final IntSupplier colorSupplier) {
        final ColorSwatchButton btn = new ColorSwatchButton(x, y, w, h, target, colorSupplier);
        btn.setTooltip(Tooltip.create(Component.translatable("gui.frontmine.postfx.atmo.color_picker.open_tooltip")));
        addAtmoWidget(btn);
    }

    private EditBox createHexBox(final int x, final int y, final int w, final int h,
                                 final int initialRgb, final ColorTarget target,
                                 final java.util.function.IntConsumer onColor) {
        final EditBox box = new EditBox(this.font, x, y, w, h, Component.empty());
        box.setMaxLength(7);
        box.setHint(Component.literal("#RRGGBB"));
        box.setValue(String.format(Locale.ROOT, "#%06X", initialRgb & 0xFFFFFF));
        box.setResponder(s -> {
            if (this.suppressColorBoxSync) {
                return;
            }
            final int parsed = PostFxClipboard.parseHex(s, -1);
            if (parsed >= 0) {
                onColor.accept(parsed);
                if (this.activeColorTarget == target && this.colorWheel != null) {
                    this.colorWheel.setFromRgb(parsed);
                }
            }
        });
        addAtmoWidget(box);
        this.activeEditBoxes.add(box);
        return box;
    }

    private List<String> allSimpleParticleIds() {
        if (this.cachedParticleIds == null) {
            final List<String> ids = new ArrayList<>();
            for (final Map.Entry<ResourceKey<ParticleType<?>>, ParticleType<?>> e : ForgeRegistries.PARTICLE_TYPES.getEntries()) {
                if (e.getValue() instanceof SimpleParticleType) {
                    ids.add(e.getKey().location().toString());
                }
            }
            Collections.sort(ids);
            this.cachedParticleIds = List.copyOf(ids);
        }
        return this.cachedParticleIds;
    }

    private List<String> filteredParticleIds() {
        final List<String> all = allSimpleParticleIds();
        if (!this.particleFilterActive || this.particleIdBox == null) {
            return all;
        }
        final String query = this.particleIdBox.getValue().trim().toLowerCase(Locale.ROOT);
        if (query.isEmpty()) {
            return all;
        }
        final List<String> matches = new ArrayList<>();
        for (final String id : all) {
            if (id.toLowerCase(Locale.ROOT).contains(query)) {
                matches.add(id);
            }
        }
        return matches;
    }

    private List<String> availableSkyboxes() {
        final List<String> list = new ArrayList<>();
        list.add(""); // None
        list.addAll(WorldAtmosphereConfig.BUILTIN_SKYBOX_IDS);
        for (final String custom : ClientPostFxSync.installedSkyboxIds()) {
            if (!list.contains(custom)) {
                list.add(custom);
            }
        }
        final String current = this.atmosphere.skyboxId();
        if (!current.isEmpty() && !list.contains(current)) {
            list.add(current);
        }
        return list;
    }

    private String displaySkyboxName(final String skyboxId) {
        if (skyboxId == null || skyboxId.isEmpty()) {
            return Component.translatable("gui.frontmine.postfx.atmo.skybox.none").getString();
        }
        return skyboxId;
    }

    private void cycleAndApplyAtmoPreset(final int dir) {
        commitTextEdits();
        final List<String> ids = BuiltInAtmospheres.allIds();
        if (ids.isEmpty()) {
            return;
        }
        this.selectedAtmoPresetIdx = (this.selectedAtmoPresetIdx + dir + ids.size()) % ids.size();
        applyAtmoPresetById(ids.get(this.selectedAtmoPresetIdx));
    }

    private void applyAtmoPresetById(final String id) {
        final WorldAtmosphereConfig preset = BuiltInAtmospheres.get(id);
        if (preset == null) {
            return;
        }
        this.atmosphere = preset;
        this.selectedAtmoPresetId = id;
        final int idx = BuiltInAtmospheres.allIds().indexOf(id);
        if (idx >= 0) {
            this.selectedAtmoPresetIdx = idx;
        }
        showStatus(Component.translatable("gui.frontmine.postfx.atmo.status.applied",
                BuiltInAtmospheres.displayName(id)), 0xFF55FFAA);
        rebuildWidgets();
    }

    private void clearAtmosphereDraft() {
        commitTextEdits();
        this.atmosphere = WorldAtmosphereConfig.NONE;
        this.selectedAtmoPresetId = "";
        closeColorPicker();
        showStatus(Component.translatable("gui.frontmine.postfx.atmo.status.cleared"), 0xFFFFCC66);
        rebuildWidgets();
    }

    /**
     * Resets ALL astro sky parameters of the edited zone draft to the built-in defaults
     * (sun scale 3.8×, vanilla 8-day moon, default latitude/Bortle/stars/etc.). Keeps the astro
     * ON/OFF state and every non-astro feature (fog, sky tint, skybox, particles, volumetric).
     * Draft-only: the zone is updated on Save & Apply like any other edit.
     */
    private void resetAstroDraft() {
        commitTextEdits();
        this.atmosphere = this.atmosphere.withAstroDefaults();
        this.selectedAtmoPresetId = "";
        closeColorPicker();
        showStatus(Component.translatable("gui.frontmine.postfx.atmo.astro.status.reset_defaults"), 0xFF55FFAA);
        rebuildWidgets();
    }

    /**
     * Global reset via the existing OP2-gated server command {@code /fm env astro reset global}
     * (no new packet needed): clears the dimension's persisted global atmosphere + explicit flag
     * so the built-in default-on astro sky applies to everyone. The server re-checks permission
     * and re-syncs all dimension players; the button is disabled for non-OP clients.
     */
    private void sendGlobalAstroReset() {
        if (this.minecraft == null || this.minecraft.player == null || this.minecraft.player.connection == null) {
            return;
        }
        if (!this.minecraft.player.hasPermissions(2)) {
            showStatus(Component.translatable("gui.frontmine.postfx.atmo.astro.status.reset_global_denied"), 0xFFFF6666);
            return;
        }
        this.minecraft.player.connection.sendCommand("fm env astro reset global");
        showStatus(Component.translatable("gui.frontmine.postfx.atmo.astro.status.reset_global_sent"), 0xFF55FFAA);
    }

    private void cycleSkybox(final int dir) {
        commitTextEdits();
        final List<String> skyboxes = availableSkyboxes();
        if (skyboxes.isEmpty()) {
            return;
        }
        final String cur = this.atmosphere.skyboxId();
        int idx = skyboxes.indexOf(cur);
        if (idx < 0) {
            idx = 0;
        }
        final int next = (idx + dir + skyboxes.size()) % skyboxes.size();
        this.atmosphere = this.atmosphere.toBuilder().skyboxId(skyboxes.get(next)).build();
        rebuildWidgets();
    }

    private void initFilterColumn() {
        final int x = this.rightX + 4;
        final int w = this.rightW - 8;
        int y = this.contentT + 14;

        // Filter Mode toggle
        final boolean isWhitelist = this.filter.mode() == ZoneFilter.FilterMode.WHITELIST;
        final Component modeLabel = Component.translatable(isWhitelist
                        ? "gui.frontmine.postfx.field.filter.whitelist"
                        : "gui.frontmine.postfx.field.filter.blacklist")
                .withStyle(isWhitelist ? ChatFormatting.AQUA : ChatFormatting.GOLD);
        final Button modeBtn = Button.builder(modeLabel, b -> {
            commitTextEdits();
            final ZoneFilter.FilterMode next = isWhitelist
                    ? ZoneFilter.FilterMode.BLACKLIST
                    : ZoneFilter.FilterMode.WHITELIST;
            this.filter = this.filter.withMode(next);
            rebuildWidgets();
        }).bounds(x, y, w, 16).build();
        modeBtn.setTooltip(Tooltip.create(Component.translatable("gui.frontmine.postfx.field.filter.tooltip")));
        this.addRenderableWidget(modeBtn);
        y += 19;

        // Input EditBox
        this.filterInputBox = new EditBox(this.font, x, y, w, 15, Component.empty());
        this.filterInputBox.setMaxLength(ZoneFilter.MAX_ENTRY_LEN);
        this.filterInputBox.setHint(Component.translatable("gui.frontmine.postfx.field.filter.hint"));
        this.addRenderableWidget(this.filterInputBox);
        this.activeEditBoxes.add(this.filterInputBox);
        y += 18;

        // + Add | + Me | Clear
        final int addW = (w - 4) * 40 / 100;
        final int meW = (w - 4) * 32 / 100;
        final int clrW = w - addW - meW - 4;
        final boolean atCap = this.filter.entries().size() >= ZoneFilter.MAX_ENTRIES;

        final Button addBtn = Button.builder(Component.translatable("gui.frontmine.postfx.field.filter.add"),
                        b -> addFilterFromBox())
                .bounds(x, y, addW, 15).build();
        addBtn.active = !atCap;
        final Button meBtn = Button.builder(Component.translatable("gui.frontmine.postfx.field.filter.add_me"),
                        b -> addSelfToFilter())
                .bounds(x + addW + 2, y, meW, 15).build();
        meBtn.active = !atCap;
        final Button clrBtn = Button.builder(Component.translatable("gui.frontmine.postfx.field.filter.clear"),
                        b -> {
                            commitTextEdits();
                            this.filter = this.filter.cleared();
                            rebuildWidgets();
                        })
                .bounds(x + addW + meW + 4, y, clrW, 15).build();
        clrBtn.active = !this.filter.isEmpty();

        this.addRenderableWidget(addBtn);
        this.addRenderableWidget(meBtn);
        this.addRenderableWidget(clrBtn);
        y += 18;

        // Scrollable filter entries list (leaves compact bottom block for Entity Anchor)
        final int anchorBlockH = 48;
        this.filterListTop = y;
        this.anchorSectionTop = Math.max(this.filterListTop + 36, this.contentB - anchorBlockH - 2);
        this.filterListBottom = Math.max(this.filterListTop + 32, this.anchorSectionTop - 4);
        this.filterList = new FilterList(this.minecraft, w, this.filterListBottom - this.filterListTop,
                this.filterListTop, this.filterListBottom, 16);
        this.filterList.setLeftPos(x);
        this.addRenderableWidget(this.filterList);
        rebuildFilterRows();

        // Compact Entity Anchor section (proximity VFX & Atmosphere bound to live entity/player)
        final int ay = this.anchorSectionTop + 12;
        this.anchorTargetBox = new EditBox(this.font, x, ay, w, 15,
                Component.translatable("gui.frontmine.postfx.field.sec.anchor"));
        this.anchorTargetBox.setMaxLength(VisualFieldConfig.MAX_ANCHOR_TARGET_LEN);
        this.anchorTargetBox.setHint(Component.translatable("gui.frontmine.postfx.field.anchor.hint"));
        this.anchorTargetBox.setTooltip(Tooltip.create(Component.translatable("gui.frontmine.postfx.field.anchor.tooltip")));
        this.anchorTargetBox.setValue(this.anchorTarget);
        this.anchorTargetBox.setResponder(s -> this.anchorTarget = s == null ? "" : s);
        this.addRenderableWidget(this.anchorTargetBox);
        this.activeEditBoxes.add(this.anchorTargetBox);

        final int row2Y = ay + 18;
        final int selfW = Math.min(54, Math.max(44, w * 36 / 100));
        final int radW = Math.max(50, w - selfW - 2);
        this.addRenderableWidget(new FieldSlider(x, row2Y, radW, 15,
                VisualFieldConfig.MIN_ANCHOR_RADIUS, VisualFieldConfig.MAX_ANCHOR_RADIUS, this.anchorRadius,
                v -> Component.translatable("gui.frontmine.postfx.field.anchor.radius", (int) Math.round(v)),
                v -> this.anchorRadius = (float) Mth.clamp(Math.round(v),
                        (int) VisualFieldConfig.MIN_ANCHOR_RADIUS,
                        (int) VisualFieldConfig.MAX_ANCHOR_RADIUS)));

        final Component selfLbl = Component.translatable(
                        this.affectAnchorSelf
                                ? "gui.frontmine.postfx.field.anchor.self.on"
                                : "gui.frontmine.postfx.field.anchor.self.off")
                .withStyle(this.affectAnchorSelf ? ChatFormatting.GREEN : ChatFormatting.GOLD);
        final Button selfBtn = Button.builder(selfLbl, b -> {
            commitTextEdits();
            this.affectAnchorSelf = !this.affectAnchorSelf;
            rebuildWidgets();
        }).bounds(x + radW + 2, row2Y, w - radW - 2, 15).build();
        selfBtn.setTooltip(Tooltip.create(Component.translatable("gui.frontmine.postfx.field.anchor.self.tooltip")));
        this.addRenderableWidget(selfBtn);
    }

    private void initFooter() {
        final int by = this.panelT + this.panelH - 22;
        final int bh = 18;
        final int saveW = 116;
        final int doneW = 76;
        final int gap = 6;
        final int startX = this.panelL + (this.panelW - saveW - doneW - gap) / 2;

        this.addRenderableWidget(Button.builder(Component.translatable("gui.frontmine.postfx.field.save"),
                        b -> doSave())
                .bounds(startX, by, saveW, bh).build());
        this.addRenderableWidget(Button.builder(Component.translatable("gui.frontmine.postfx.field.done"),
                        b -> onClose())
                .bounds(startX + saveW + gap, by, doneW, bh).build());
    }

    // ------------------------------------------------------------------
    // Layer Actions
    // ------------------------------------------------------------------

    private void selectLayer(final int idx) {
        commitTextEdits();
        this.openDropdown = DropdownKind.NONE;
        this.selectedLayerIdx = Mth.clamp(idx, 0, Math.max(0, this.layers.size() - 1));
        rebuildWidgets();
    }

    private void addLayer() {
        commitTextEdits();
        if (this.layers.size() >= ZoneEffectLayer.MAX_LAYERS) {
            showStatus(Component.translatable("gui.frontmine.postfx.field.layers.cap", ZoneEffectLayer.MAX_LAYERS), 0xFFFF6666);
            return;
        }
        final ZoneEffectLayer base = currentLayer();
        final int nextPrio = Mth.clamp(base.priority() + 10, VisualFieldConfig.MIN_PRIORITY, VisualFieldConfig.MAX_PRIORITY);
        final String nextPreset = pickDefaultNewLayerPreset(base.presetId());
        this.layers.add(new ZoneEffectLayer(nextPreset, nextPrio, null, null, 1.0f).sanitized());
        this.selectedLayerIdx = this.layers.size() - 1;
        this.openDropdown = DropdownKind.NONE;
        rebuildWidgets();
    }

    private String pickDefaultNewLayerPreset(final String currentId) {
        final List<PostFxPreset> presets = availablePresets();
        for (final PostFxPreset p : presets) {
            if (!p.id().equals(currentId)) {
                return p.id();
            }
        }
        return currentId;
    }

    private void removeSelectedLayer() {
        commitTextEdits();
        if (this.layers.size() <= 1) {
            return;
        }
        final int removed = Mth.clamp(this.selectedLayerIdx, 0, this.layers.size() - 1);
        this.layers.remove(removed);
        if (removed == 0) {
            this.useInlinePreset = false;
        }
        this.selectedLayerIdx = Math.min(removed, this.layers.size() - 1);
        this.openDropdown = DropdownKind.NONE;
        rebuildWidgets();
    }

    // ------------------------------------------------------------------
    // General & Filter Actions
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

    private List<PostFxPreset> availablePresets() {
        final Collection<PostFxPreset> synced = ClientPostFxManager.allPresets();
        if (!synced.isEmpty()) {
            return new ArrayList<>(synced);
        }
        return new ArrayList<>(BuiltInPresets.all());
    }

    private String displayPresetName(final String id) {
        final PostFxPreset p = ClientPostFxManager.getPreset(id);
        if (p != null) {
            return p.id();
        }
        final PostFxPreset built = BuiltInPresets.get(id);
        return built != null ? built.id() : id;
    }

    private void cyclePreset(final int dir) {
        commitTextEdits();
        final List<PostFxPreset> presets = availablePresets();
        if (presets.isEmpty()) {
            return;
        }
        final String curId = currentLayer().presetId();
        int idx = 0;
        for (int i = 0; i < presets.size(); i++) {
            if (presets.get(i).id().equals(curId)) {
                idx = i;
                break;
            }
        }
        final int next = (idx + dir + presets.size()) % presets.size();
        updateCurrentLayer(currentLayer().withPresetId(presets.get(next).id()));
        if (this.selectedLayerIdx == 0) {
            this.useInlinePreset = false;
        }
        rebuildWidgets();
    }

    private void openPresetEditor() {
        if (!ensureCreativeOrClose()) {
            return;
        }
        commitTextEdits();
        ClientPostFxOpener.openPresetEditorNow(currentLayer().presetId(), this);
    }

    /** Called by {@link PostFxEditorScreen} if user saved a preset while returning to this zone screen. */
    public void onPresetEditorClosed(@Nullable final String activePresetId) {
        if (activePresetId != null && !activePresetId.isEmpty()
                && (ClientPostFxManager.getPreset(activePresetId) != null || BuiltInPresets.contains(activePresetId))) {
            final ZoneEffectLayer active = currentLayer();
            // Keep existing presetId unless it was deleted; if deleted, adopt editor's active preset
            if (ClientPostFxManager.getPreset(active.presetId()) == null && !BuiltInPresets.contains(active.presetId())) {
                updateCurrentLayer(active.withPresetId(activePresetId));
                if (this.selectedLayerIdx == 0) {
                    this.useInlinePreset = false;
                }
            }
        }
    }

    private void cycleLayerOverride() {
        commitTextEdits();
        final PostFxRenderLayer cur = currentLayer().layerOverride();
        final PostFxRenderLayer next;
        if (cur == null) {
            next = PostFxRenderLayer.BELOW_UI;
        } else if (cur == PostFxRenderLayer.BELOW_UI) {
            next = PostFxRenderLayer.ABOVE_HUD;
        } else {
            next = null;
        }
        updateCurrentLayer(currentLayer().withLayerOverride(next));
        rebuildWidgets();
    }

    private void addFilterFromBox() {
        if (this.filterInputBox == null) {
            return;
        }
        commitTextEdits();
        final String raw = this.filterInputBox.getValue();
        final String norm = ZoneFilter.normalizeEntry(raw);
        if (norm.isEmpty()) {
            return;
        }
        if (this.filter.entries().size() >= ZoneFilter.MAX_ENTRIES) {
            showStatus(Component.translatable("gui.frontmine.postfx.field.status.cap", ZoneFilter.MAX_ENTRIES), 0xFFFF6666);
            return;
        }
        this.filter = this.filter.withAdded(norm);
        this.filterInputBox.setValue("");
        showStatus(Component.translatable("gui.frontmine.postfx.field.status.added", norm), 0xFF88DDFF);
        rebuildWidgets();
    }

    private void addSelfToFilter() {
        if (this.minecraft == null || this.minecraft.player == null) {
            return;
        }
        commitTextEdits();
        if (this.filter.entries().size() >= ZoneFilter.MAX_ENTRIES) {
            showStatus(Component.translatable("gui.frontmine.postfx.field.status.cap", ZoneFilter.MAX_ENTRIES), 0xFFFF6666);
            return;
        }
        final String myName = this.minecraft.player.getGameProfile().getName();
        if (myName != null && !myName.isBlank()) {
            this.filter = this.filter.withAdded(myName);
            showStatus(Component.translatable("gui.frontmine.postfx.field.status.added", myName), 0xFF88DDFF);
            rebuildWidgets();
        }
    }

    private void removeFilterEntry(final String entry) {
        commitTextEdits();
        this.filter = this.filter.withRemoved(entry);
        rebuildWidgets();
    }

    private void rebuildFilterRows() {
        if (this.filterList == null) {
            return;
        }
        this.filterList.clearRows();
        for (final String entry : this.filter.entries()) {
            this.filterList.addRow(new FilterRow(entry));
        }
    }

    private void commitTextEdits() {
        if (this.nameBox != null) {
            this.name = this.nameBox.getValue();
        }
        if (this.anchorTargetBox != null) {
            this.anchorTarget = this.anchorTargetBox.getValue();
        }
        if (this.priorityBox != null) {
            final Integer parsed = tryParseInt(this.priorityBox.getValue());
            if (parsed != null) {
                final int clamped = Mth.clamp(parsed, VisualFieldConfig.MIN_PRIORITY, VisualFieldConfig.MAX_PRIORITY);
                updateCurrentLayer(currentLayer().withPriority(clamped));
            }
        }
        if (this.fogColorBox != null || this.skyZenithBox != null || this.skyHorizonBox != null
                || this.skyboxTintBox != null || this.volColorBox != null || this.particleIdBox != null) {
            final WorldAtmosphereConfig.Builder b = this.atmosphere.toBuilder();
            if (this.fogColorBox != null) {
                final int rgb = PostFxClipboard.parseHex(this.fogColorBox.getValue(), -1);
                if (rgb >= 0) {
                    b.fogColor(rgb);
                }
            }
            if (this.skyZenithBox != null) {
                final int rgb = PostFxClipboard.parseHex(this.skyZenithBox.getValue(), -1);
                if (rgb >= 0) {
                    if (rgb != this.atmosphere.skyZenithColor()) {
                        b.skyTintEnabled(true);
                    }
                    b.skyZenithColor(rgb);
                }
            }
            if (this.skyHorizonBox != null) {
                final int rgb = PostFxClipboard.parseHex(this.skyHorizonBox.getValue(), -1);
                if (rgb >= 0) {
                    if (rgb != this.atmosphere.skyHorizonColor()) {
                        b.skyTintEnabled(true);
                    }
                    b.skyHorizonColor(rgb);
                }
            }
            if (this.skyboxTintBox != null) {
                final int rgb = PostFxClipboard.parseHex(this.skyboxTintBox.getValue(), -1);
                if (rgb >= 0) {
                    b.skyboxTint(rgb);
                }
            }
            if (this.volColorBox != null) {
                final int rgb = PostFxClipboard.parseHex(this.volColorBox.getValue(), -1);
                if (rgb >= 0) {
                    b.volColor(rgb);
                }
            }
            if (this.particleIdBox != null && !this.particleIdBox.getValue().isBlank()) {
                b.particleId(this.particleIdBox.getValue());
            }
            this.atmosphere = b.build();
        }
    }

    private VisualFieldConfig buildDraftConfig() {
        commitTextEdits();
        final List<ZoneEffectLayer> cleanLayers = this.layers.isEmpty()
                ? List.of(ZoneEffectLayer.DEFAULT)
                : List.copyOf(this.layers);
        final ZoneEffectLayer primary = cleanLayers.get(0);
        return new VisualFieldConfig(
                this.name,
                this.enabled,
                primary.priority(),
                primary.presetId(),
                this.useInlinePreset,
                this.inlinePreset,
                primary.blendOverride(),
                primary.layerOverride(),
                primary.strength(),
                this.fadeInTicks,
                this.fadeOutTicks,
                this.edgeFeatherBlocks,
                this.filter,
                cleanLayers,
                this.atmosphere,
                this.vfxEnabled,
                this.atmosphereEnabled,
                this.anchorTarget,
                this.anchorRadius,
                this.affectAnchorSelf
        ).sanitized();
    }

    private void doSave() {
        if (!ensureCreativeOrClose()) {
            return;
        }
        final VisualFieldConfig draft = buildDraftConfig();
        PostFxNetwork.CHANNEL.sendToServer(new C2SVisualFieldEditPacket(this.pos, draft));
        showStatus(Component.translatable("gui.frontmine.postfx.field.status.saved"), 0xFF55FF55);
    }

    private void showStatus(final Component msg, final int color) {
        this.statusMsg = msg;
        this.statusColor = color;
        this.statusTicks = 60;
    }

    // ------------------------------------------------------------------
    // Dropdown overlay (Preset, Blend Mode, Skybox, Atmosphere Preset, Particle)
    // ------------------------------------------------------------------

    private int dropdownItemCount() {
        return switch (this.openDropdown) {
            case PRESET -> availablePresets().size();
            case BLEND -> PostFxBlendMode.values().length + 1; // +1 for Default
            case SKYBOX -> availableSkyboxes().size();
            case ATMO_PRESET -> BuiltInAtmospheres.allIds().size();
            case PARTICLE -> filteredParticleIds().size();
            case NONE -> 0;
        };
    }

    private int dropdownVisibleRows(final int count) {
        if (count <= 0 && this.openDropdown == DropdownKind.PARTICLE) {
            return 1; // "No matching particles" row
        }
        final int fit = Math.max(3, (this.height - 24) / DROPDOWN_ROW_H);
        return Math.min(count, Math.min(DROPDOWN_MAX_ROWS, fit));
    }

    private void toggleDropdown(final DropdownKind kind, final int x, final int y, final int w) {
        if (this.openDropdown == kind) {
            this.openDropdown = DropdownKind.NONE;
            return;
        }
        closeColorPicker();
        this.openDropdown = kind;
        this.dropdownW = Math.max(126, w);
        this.dropdownX = Mth.clamp(x, 4, Math.max(4, this.width - this.dropdownW - 4));
        final int count = dropdownItemCount();
        final int vis = dropdownVisibleRows(count);
        final int boxH = vis * DROPDOWN_ROW_H + 4;
        int dy = y;
        if (dy + boxH > this.height - 6) {
            dy = Math.max(6, this.height - 6 - boxH);
        }
        this.dropdownY = dy;
        final int curIdx = currentDropdownIndex();
        final int maxScroll = Math.max(0, count - vis);
        this.dropdownScroll = Mth.clamp(curIdx - vis / 2, 0, maxScroll);
    }

    private int currentDropdownIndex() {
        final ZoneEffectLayer active = currentLayer();
        return switch (this.openDropdown) {
            case PRESET -> {
                final List<PostFxPreset> list = availablePresets();
                for (int i = 0; i < list.size(); i++) {
                    if (list.get(i).id().equals(active.presetId())) {
                        yield i;
                    }
                }
                yield 0;
            }
            case BLEND -> active.blendOverride() == null ? 0 : (active.blendOverride().ordinal() + 1);
            case SKYBOX -> Math.max(0, availableSkyboxes().indexOf(this.atmosphere.skyboxId()));
            case ATMO_PRESET -> {
                final List<String> ids = BuiltInAtmospheres.allIds();
                if (!this.selectedAtmoPresetId.isEmpty()) {
                    final int idx = ids.indexOf(this.selectedAtmoPresetId);
                    if (idx >= 0) {
                        yield idx;
                    }
                }
                yield -1;
            }
            case PARTICLE -> filteredParticleIds().indexOf(this.atmosphere.particleId());
            case NONE -> 0;
        };
    }

    private int dropdownTopY(final int boxH) {
        return Math.min(this.dropdownY, Math.max(6, this.height - 6 - boxH));
    }

    private boolean isMouseOverDropdown(final double mouseX, final double mouseY) {
        if (this.openDropdown == DropdownKind.NONE) {
            return false;
        }
        final int count = dropdownItemCount();
        final int vis = dropdownVisibleRows(count);
        if (vis <= 0) {
            return false;
        }
        final int boxH = vis * DROPDOWN_ROW_H + 4;
        final int y0 = dropdownTopY(boxH);
        return mouseX >= this.dropdownX && mouseX <= this.dropdownX + this.dropdownW
                && mouseY >= y0 && mouseY <= y0 + boxH;
    }

    private boolean handleDropdownClick(final double mouseX, final double mouseY, final int button) {
        final int count = dropdownItemCount();
        final int vis = dropdownVisibleRows(count);
        final int boxH = vis * DROPDOWN_ROW_H + 4;
        final int y0 = dropdownTopY(boxH);
        final boolean inside = mouseX >= this.dropdownX && mouseX <= this.dropdownX + this.dropdownW
                && mouseY >= y0 && mouseY <= y0 + boxH;
        if (!inside) {
            if (this.openDropdown == DropdownKind.PARTICLE
                    && this.particleIdBox != null && this.particleIdBox.isMouseOver(mouseX, mouseY)) {
                return false; // Let user click/type in particleIdBox while keeping live-filtered dropdown open
            }
            this.openDropdown = DropdownKind.NONE;
            return true;
        }
        if (button == 0 && count > 0 && mouseY >= y0 + 2) {
            final int row = (int) ((mouseY - (y0 + 2)) / DROPDOWN_ROW_H);
            final int idx = this.dropdownScroll + row;
            if (row >= 0 && row < vis && idx >= 0 && idx < count) {
                commitTextEdits();
                final DropdownKind kind = this.openDropdown;
                this.openDropdown = DropdownKind.NONE;
                if (kind == DropdownKind.PRESET) {
                    final List<PostFxPreset> list = availablePresets();
                    if (idx < list.size()) {
                        updateCurrentLayer(currentLayer().withPresetId(list.get(idx).id()));
                        if (this.selectedLayerIdx == 0) {
                            this.useInlinePreset = false;
                        }
                    }
                    rebuildWidgets();
                } else if (kind == DropdownKind.BLEND) {
                    final PostFxBlendMode picked = idx == 0 ? null : PostFxBlendMode.values()[idx - 1];
                    updateCurrentLayer(currentLayer().withBlendOverride(picked));
                    rebuildWidgets();
                } else if (kind == DropdownKind.SKYBOX) {
                    final List<String> skyboxes = availableSkyboxes();
                    if (idx < skyboxes.size()) {
                        this.atmosphere = this.atmosphere.toBuilder().skyboxId(skyboxes.get(idx)).build();
                    }
                    rebuildWidgets();
                } else if (kind == DropdownKind.ATMO_PRESET) {
                    final List<String> atmoIds = BuiltInAtmospheres.allIds();
                    if (idx < atmoIds.size()) {
                        applyAtmoPresetById(atmoIds.get(idx));
                    }
                } else if (kind == DropdownKind.PARTICLE) {
                    final List<String> particles = filteredParticleIds();
                    if (idx < particles.size()) {
                        this.atmosphere = this.atmosphere.toBuilder().particleId(particles.get(idx)).build();
                        this.particleFilterActive = false;
                    }
                    rebuildWidgets();
                }
            }
        }
        return true;
    }

    private void renderDropdown(final GuiGraphics g, final int mouseX, final int mouseY) {
        if (this.openDropdown == DropdownKind.NONE) {
            return;
        }
        final List<PostFxPreset> presets = this.openDropdown == DropdownKind.PRESET ? availablePresets() : List.of();
        final List<String> skyboxes = this.openDropdown == DropdownKind.SKYBOX ? availableSkyboxes() : List.of();
        final List<String> atmoIds = this.openDropdown == DropdownKind.ATMO_PRESET ? BuiltInAtmospheres.allIds() : List.of();
        final List<String> particles = this.openDropdown == DropdownKind.PARTICLE ? filteredParticleIds() : List.of();
        final PostFxBlendMode[] blends = this.openDropdown == DropdownKind.BLEND ? PostFxBlendMode.values() : null;
        final int count = switch (this.openDropdown) {
            case PRESET -> presets.size();
            case SKYBOX -> skyboxes.size();
            case ATMO_PRESET -> atmoIds.size();
            case PARTICLE -> particles.size();
            case BLEND -> blends.length + 1;
            case NONE -> 0;
        };
        final int vis = dropdownVisibleRows(count);
        if (vis <= 0) {
            return;
        }
        final int boxH = vis * DROPDOWN_ROW_H + 4;
        final int x0 = this.dropdownX;
        final int y0 = dropdownTopY(boxH);
        final int x1 = x0 + this.dropdownW;
        final int y1 = y0 + boxH;
        final int curIdx = currentDropdownIndex();
        final int maxScroll = Math.max(0, count - vis);
        this.dropdownScroll = Mth.clamp(this.dropdownScroll, 0, maxScroll);

        g.pose().pushPose();
        g.pose().translate(0.0f, 0.0f, 300.0f);
        g.fill(x0 - 1, y0 - 1, x1 + 1, y1 + 1, 0xFF6A6A6A);
        g.fill(x0, y0, x1, y1, 0xF514181E);

        if (count == 0 && this.openDropdown == DropdownKind.PARTICLE) {
            final String empty = Component.translatable("gui.frontmine.postfx.atmo.particle.no_matches").getString();
            g.drawString(this.font, trimText(empty, this.dropdownW - 10), x0 + 5, y0 + 5, 0xFF8894A0, false);
            g.pose().popPose();
            return;
        }

        for (int i = 0; i < vis; i++) {
            final int idx = this.dropdownScroll + i;
            if (idx >= count) {
                break;
            }
            final int ry = y0 + 2 + i * DROPDOWN_ROW_H;
            final boolean hovered = mouseX >= x0 + 1 && mouseX < x1 - 5 && mouseY >= ry && mouseY < ry + DROPDOWN_ROW_H;
            final boolean selected = idx == curIdx;
            if (selected) {
                g.fill(x0 + 1, ry, x1 - 5, ry + DROPDOWN_ROW_H, 0xCC2A4D70);
            } else if (hovered) {
                g.fill(x0 + 1, ry, x1 - 5, ry + DROPDOWN_ROW_H, 0x8836404C);
            }
            final String text = switch (this.openDropdown) {
                case PRESET -> {
                    final PostFxPreset p = presets.get(idx);
                    yield p.id() + (p.builtIn() ? "" : " *");
                }
                case SKYBOX -> displaySkyboxName(skyboxes.get(idx));
                case ATMO_PRESET -> {
                    final String id = atmoIds.get(idx);
                    yield BuiltInAtmospheres.displayName(id) + " (" + id + ")";
                }
                case PARTICLE -> particles.get(idx);
                case BLEND -> idx == 0
                        ? Component.translatable("gui.frontmine.postfx.field.blend.default").getString()
                        : Component.translatable(blends[idx - 1].langKey()).getString();
                case NONE -> "";
            };
            final String trimmed = trimText(text, this.dropdownW - 12);
            final int color = selected ? 0xFFFFFF55 : 0xFFE2E8F0;
            g.drawString(this.font, trimmed, x0 + 5, ry + 3, color, false);
        }

        if (maxScroll > 0) {
            final int trackH = vis * DROPDOWN_ROW_H;
            final int thumbH = Math.max(12, trackH * vis / count);
            final int thumbY = y0 + 2 + (trackH - thumbH) * this.dropdownScroll / maxScroll;
            g.fill(x1 - 4, y0 + 2, x1 - 1, y0 + 2 + trackH, 0xFF1D222A);
            g.fill(x1 - 4, thumbY, x1 - 1, thumbY + thumbH, 0xFF6B7B8C);
        }
        g.pose().popPose();
    }

    // ------------------------------------------------------------------
    // HSV ColorWheel popup overlay (Fog, Sky Zenith, Sky Horizon, Skybox Tint)
    // ------------------------------------------------------------------

    private void toggleColorPicker(final ColorTarget target) {
        if (this.activeColorTarget == target) {
            closeColorPicker();
            return;
        }
        this.openDropdown = DropdownKind.NONE;
        this.activeColorTarget = target;
        rebuildColorWheelOverlay();
    }

    private void closeColorPicker() {
        this.activeColorTarget = ColorTarget.NONE;
        this.colorWheel = null;
        this.setDragging(false);
    }

    private void rebuildColorWheelOverlay() {
        if (this.activeColorTarget == ColorTarget.NONE || this.leftTab != LeftTab.ATMOSPHERE) {
            this.colorWheel = null;
            return;
        }
        this.colorPopW = Math.max(122, this.rightW - 4);
        this.colorPopX = this.rightX + (this.rightW - this.colorPopW) / 2;
        this.colorPopH = Math.min(this.contentB - this.contentT - 4, 178);
        this.colorPopY = this.contentT + (this.contentB - this.contentT - this.colorPopH) / 2;
        this.colorTopCloseX = this.colorPopX + this.colorPopW - 16;
        this.colorTopCloseY = this.colorPopY + 3;
        this.colorCloseW = this.colorPopW - 12;
        this.colorCloseH = 16;
        this.colorCloseX = this.colorPopX + 6;
        this.colorCloseY = this.colorPopY + this.colorPopH - this.colorCloseH - 4;

        final int wheelX = this.colorPopX + 6;
        final int wheelY = this.colorPopY + 18;
        final int wheelW = this.colorPopW - 12;
        final int wheelH = Math.max(68, this.colorCloseY - 22 - wheelY);
        final int initialRgb = getColorForTarget(this.activeColorTarget);
        this.colorWheel = new ColorWheelWidget(wheelX, wheelY, wheelW, wheelH, initialRgb, this::onColorWheelChanged);
    }

    private int getColorForTarget(final ColorTarget target) {
        return switch (target) {
            case FOG -> this.atmosphere.fogColor();
            case SKY_ZENITH -> this.atmosphere.skyZenithColor();
            case SKY_HORIZON -> this.atmosphere.skyHorizonColor();
            case SKYBOX_TINT -> this.atmosphere.skyboxTint();
            case VOLUMETRIC -> this.atmosphere.volColor();
            case NONE -> 0xFFFFFF;
        };
    }

    private Component getColorTargetTitle(final ColorTarget target) {
        return switch (target) {
            case FOG -> Component.translatable("gui.frontmine.postfx.atmo.color_picker.fog");
            case SKY_ZENITH -> Component.translatable("gui.frontmine.postfx.atmo.color_picker.sky_zenith");
            case SKY_HORIZON -> Component.translatable("gui.frontmine.postfx.atmo.color_picker.sky_horizon");
            case SKYBOX_TINT -> Component.translatable("gui.frontmine.postfx.atmo.color_picker.skybox_tint");
            case VOLUMETRIC -> Component.translatable("gui.frontmine.postfx.atmo.color_picker.volumetric");
            case NONE -> Component.empty();
        };
    }

    private void onColorWheelChanged(final String hex) {
        final int rgb = PostFxClipboard.parseHex(hex, -1);
        if (rgb < 0 || this.activeColorTarget == ColorTarget.NONE) {
            return;
        }
        final String formatted = String.format(Locale.ROOT, "#%06X", rgb & 0xFFFFFF);
        this.suppressColorBoxSync = true;
        try {
            switch (this.activeColorTarget) {
                case FOG -> {
                    this.atmosphere = this.atmosphere.toBuilder().fogColor(rgb).build();
                    if (this.fogColorBox != null) {
                        this.fogColorBox.setValue(formatted);
                    }
                }
                case SKY_ZENITH -> {
                    this.atmosphere = this.atmosphere.toBuilder()
                            .skyZenithColor(rgb)
                            .skyTintEnabled(true)
                            .build();
                    if (this.skyZenithBox != null) {
                        this.skyZenithBox.setValue(formatted);
                    }
                    refreshSkyTintButtonLabel();
                }
                case SKY_HORIZON -> {
                    this.atmosphere = this.atmosphere.toBuilder()
                            .skyHorizonColor(rgb)
                            .skyTintEnabled(true)
                            .build();
                    if (this.skyHorizonBox != null) {
                        this.skyHorizonBox.setValue(formatted);
                    }
                    refreshSkyTintButtonLabel();
                }
                case SKYBOX_TINT -> {
                    this.atmosphere = this.atmosphere.toBuilder().skyboxTint(rgb).build();
                    if (this.skyboxTintBox != null) {
                        this.skyboxTintBox.setValue(formatted);
                    }
                }
                case VOLUMETRIC -> {
                    this.atmosphere = this.atmosphere.toBuilder().volColor(rgb).build();
                    if (this.volColorBox != null) {
                        this.volColorBox.setValue(formatted);
                    }
                }
                case NONE -> {
                }
            }
        } finally {
            this.suppressColorBoxSync = false;
        }
    }

    private boolean isColorPickerOpen() {
        return this.leftTab == LeftTab.ATMOSPHERE
                && this.activeColorTarget != ColorTarget.NONE
                && this.colorWheel != null;
    }

    private boolean isMouseOverColorPicker(final double mouseX, final double mouseY) {
        if (!isColorPickerOpen()) {
            return false;
        }
        return mouseX >= this.colorPopX && mouseX <= this.colorPopX + this.colorPopW
                && mouseY >= this.colorPopY && mouseY <= this.colorPopY + this.colorPopH;
    }

    private boolean handleColorPickerClick(final double mouseX, final double mouseY, final int button) {
        if (!isColorPickerOpen() || !isMouseOverColorPicker(mouseX, mouseY)) {
            return false;
        }
        this.setFocused(null);
        if (button == 0) {
            final boolean hitTopClose = mouseX >= this.colorTopCloseX && mouseX <= this.colorTopCloseX + 13
                    && mouseY >= this.colorTopCloseY && mouseY <= this.colorTopCloseY + 12;
            final boolean hitCloseBtn = mouseX >= this.colorCloseX && mouseX <= this.colorCloseX + this.colorCloseW
                    && mouseY >= this.colorCloseY && mouseY <= this.colorCloseY + this.colorCloseH;
            if (hitTopClose || hitCloseBtn) {
                playUiClick();
                closeColorPicker();
                return true;
            }
            if (this.colorWheel != null && this.colorWheel.mouseClicked(mouseX, mouseY, button)) {
                this.setDragging(true);
                return true;
            }
        }
        return true; // Swallow clicks inside popup so underlying right-pane widgets don't trigger
    }

    private void renderColorPickerPopup(final GuiGraphics g, final int mouseX, final int mouseY, final float partialTick) {
        if (!isColorPickerOpen() || this.colorWheel == null) {
            return;
        }
        final int x0 = this.colorPopX;
        final int y0 = this.colorPopY;
        final int x1 = x0 + this.colorPopW;
        final int y1 = y0 + this.colorPopH;

        g.pose().pushPose();
        g.pose().translate(0.0f, 0.0f, 250.0f);

        // Outer border + opaque backdrop
        g.fill(x0 - 1, y0 - 1, x1 + 1, y1 + 1, 0xFF7B8FA6);
        g.fill(x0, y0, x1, y1, 0xFA141820);

        // Title bar
        g.fill(x0, y0, x1, y0 + 16, 0xFF202836);
        g.fill(x0, y0 + 15, x1, y0 + 16, 0xFF3A495E);
        final String titleStr = trimText(getColorTargetTitle(this.activeColorTarget).getString(), this.colorPopW - 24);
        g.drawString(this.font, titleStr, x0 + 6, y0 + 4, 0xFF88DDFF, false);

        // Top-right × close button
        final boolean overTopX = mouseX >= this.colorTopCloseX && mouseX <= this.colorTopCloseX + 13
                && mouseY >= this.colorTopCloseY && mouseY <= this.colorTopCloseY + 12;
        g.fill(this.colorTopCloseX, this.colorTopCloseY, this.colorTopCloseX + 13, this.colorTopCloseY + 12,
                overTopX ? 0xCC992222 : 0x883A2024);
        g.drawCenteredString(this.font, "×", this.colorTopCloseX + 7, this.colorTopCloseY + 2, 0xFFFF8888);

        // Interactive HSV ColorWheelWidget (inherits pose z=250.0f)
        this.colorWheel.render(g, mouseX, mouseY, partialTick);

        // Live RGB preview bar + hex string
        final int curRgb = getColorForTarget(this.activeColorTarget);
        final int prevY = this.colorCloseY - 18;
        final int prevH = 14;
        final int hexTextW = 48;
        final int swW = Math.max(24, this.colorPopW - 12 - hexTextW - 4);
        g.fill(x0 + 6, prevY, x0 + 6 + swW, prevY + prevH, 0xFF8899AA);
        g.fill(x0 + 7, prevY + 1, x0 + 6 + swW - 1, prevY + prevH - 1, 0xFF000000 | (curRgb & 0xFFFFFF));
        final String hexStr = String.format(Locale.ROOT, "#%06X", curRgb & 0xFFFFFF);
        g.drawString(this.font, hexStr, x0 + 6 + swW + 4, prevY + 3, 0xFFE6ECF2, false);

        // Bottom Close button
        final boolean overClose = mouseX >= this.colorCloseX && mouseX <= this.colorCloseX + this.colorCloseW
                && mouseY >= this.colorCloseY && mouseY <= this.colorCloseY + this.colorCloseH;
        g.fill(this.colorCloseX, this.colorCloseY, this.colorCloseX + this.colorCloseW, this.colorCloseY + this.colorCloseH,
                overClose ? 0xFF38485E : 0xFF26303E);
        g.fill(this.colorCloseX, this.colorCloseY, this.colorCloseX + this.colorCloseW, this.colorCloseY + 1, 0xFF60748C);
        g.fill(this.colorCloseX, this.colorCloseY + this.colorCloseH - 1,
                this.colorCloseX + this.colorCloseW, this.colorCloseY + this.colorCloseH, 0xFF60748C);
        g.drawCenteredString(this.font, Component.translatable("gui.frontmine.postfx.atmo.color_picker.close"),
                this.colorCloseX + this.colorCloseW / 2, this.colorCloseY + 4,
                overClose ? 0xFFFFFFFF : 0xFFD0DCE8);

        g.pose().popPose();
    }

    private void playUiClick() {
        if (this.minecraft != null) {
            this.minecraft.getSoundManager().play(SimpleSoundInstance.forUI(SoundEvents.UI_BUTTON_CLICK, 1.0F));
        }
    }

    // ------------------------------------------------------------------
    // Tick & Input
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
    }

    private void updateAtmoScrollFromMouse(final double mouseY) {
        final int trackH = Math.max(1, this.atmoViewportBottom - this.atmoViewportTop);
        final double frac = Mth.clamp((mouseY - this.atmoViewportTop) / (double) trackH, 0.0d, 1.0d);
        this.atmoScroll = Mth.clamp((int) Math.round(frac * this.atmoMaxScroll), 0, this.atmoMaxScroll);
        applyAtmoScroll();
    }

    @Override
    public boolean mouseClicked(final double mouseX, final double mouseY, final int button) {
        if (this.openDropdown != DropdownKind.NONE && handleDropdownClick(mouseX, mouseY, button)) {
            return true;
        }
        if (handleColorPickerClick(mouseX, mouseY, button)) {
            return true;
        }
        if (button == 0 && this.leftTab == LeftTab.ATMOSPHERE && this.atmoMaxScroll > 0) {
            final int barX0 = this.leftX + this.leftW - 6;
            final int barX1 = this.leftX + this.leftW - 1;
            if (mouseX >= barX0 && mouseX <= barX1
                    && mouseY >= this.atmoViewportTop && mouseY <= this.atmoViewportBottom) {
                this.draggingAtmoScrollbar = true;
                updateAtmoScrollFromMouse(mouseY);
                return true;
            }
        }
        // Prevent partially clipped scrollable Atmosphere widgets from intercepting clicks outside the viewport
        if (this.leftTab == LeftTab.ATMOSPHERE && !this.atmoScrollWidgets.isEmpty()
                && (mouseY < this.atmoViewportTop || mouseY > this.atmoViewportBottom)) {
            final AbstractWidget[] snapshot = this.atmoScrollWidgets.toArray(new AbstractWidget[0]);
            final boolean[] savedVis = new boolean[snapshot.length];
            for (int i = 0; i < snapshot.length; i++) {
                savedVis[i] = snapshot[i].visible;
                snapshot[i].visible = false;
            }
            try {
                return super.mouseClicked(mouseX, mouseY, button);
            } finally {
                // Only restore if clicking did not switch tabs / rebuild widgets
                if (this.leftTab == LeftTab.ATMOSPHERE) {
                    for (int i = 0; i < snapshot.length; i++) {
                        snapshot[i].visible = savedVis[i];
                    }
                }
            }
        }
        return super.mouseClicked(mouseX, mouseY, button);
    }

    @Override
    public boolean mouseDragged(final double mouseX, final double mouseY, final int button,
                                final double dragX, final double dragY) {
        if (button == 0 && this.draggingAtmoScrollbar) {
            updateAtmoScrollFromMouse(mouseY);
            return true;
        }
        if (button == 0 && isColorPickerOpen() && this.colorWheel != null && this.colorWheel.isDraggingColor()) {
            return this.colorWheel.mouseDragged(mouseX, mouseY, button, dragX, dragY);
        }
        if (button == 0 && this.draggingSlider != null) {
            this.draggingSlider.mouseDragged(mouseX, mouseY, button, dragX, dragY);
            return true;
        }
        if (button == 0 && this.isDragging() && this.getFocused() != null
                && this.getFocused().mouseDragged(mouseX, mouseY, button, dragX, dragY)) {
            return true;
        }
        return super.mouseDragged(mouseX, mouseY, button, dragX, dragY);
    }

    @Override
    public boolean mouseReleased(final double mouseX, final double mouseY, final int button) {
        if (button == 0 && this.draggingAtmoScrollbar) {
            this.draggingAtmoScrollbar = false;
            return true;
        }
        if (button == 0 && isColorPickerOpen() && this.colorWheel != null && this.colorWheel.isDraggingColor()) {
            this.colorWheel.mouseReleased(mouseX, mouseY, button);
            this.setDragging(false);
            return true;
        }
        if (button == 0 && this.draggingSlider != null) {
            final FieldSlider s = this.draggingSlider;
            this.draggingSlider = null;
            s.onRelease(mouseX, mouseY);
            this.setDragging(false);
            return true;
        }
        if (button == 0 && this.getFocused() != null && this.getFocused().mouseReleased(mouseX, mouseY, button)) {
            this.setDragging(false);
            return true;
        }
        return super.mouseReleased(mouseX, mouseY, button);
    }

    @Override
    public boolean mouseScrolled(final double mouseX, final double mouseY, final double delta) {
        if (this.openDropdown != DropdownKind.NONE) {
            if (isMouseOverDropdown(mouseX, mouseY)) {
                final int count = dropdownItemCount();
                final int vis = dropdownVisibleRows(count);
                final int maxScroll = Math.max(0, count - vis);
                this.dropdownScroll = Mth.clamp(this.dropdownScroll - (int) Math.signum(delta) * 2, 0, maxScroll);
                return true;
            }
            this.openDropdown = DropdownKind.NONE;
        }
        if (isMouseOverColorPicker(mouseX, mouseY)) {
            return true;
        }
        if (this.leftTab == LeftTab.ATMOSPHERE && this.atmoMaxScroll > 0
                && mouseX >= this.leftX && mouseX <= this.leftX + this.leftW
                && mouseY >= this.atmoViewportTop && mouseY <= this.atmoViewportBottom) {
            this.atmoScroll = Mth.clamp(this.atmoScroll - (int) Math.round(delta * 18.0d), 0, this.atmoMaxScroll);
            applyAtmoScroll();
            return true;
        }
        return super.mouseScrolled(mouseX, mouseY, delta);
    }

    @Override
    public boolean keyPressed(final int keyCode, final int scanCode, final int modifiers) {
        if (keyCode == InputConstants.KEY_ESCAPE) {
            if (this.openDropdown != DropdownKind.NONE) {
                this.openDropdown = DropdownKind.NONE;
                return true;
            }
            if (isColorPickerOpen()) {
                closeColorPicker();
                return true;
            }
        }
        if ((keyCode == InputConstants.KEY_RETURN || keyCode == InputConstants.KEY_NUMPADENTER)
                && this.filterInputBox != null && this.filterInputBox.isFocused()) {
            addFilterFromBox();
            return true;
        }
        return super.keyPressed(keyCode, scanCode, modifiers);
    }

    // ------------------------------------------------------------------
    // Rendering
    // ------------------------------------------------------------------

    @Override
    public void render(final GuiGraphics g, final int mouseX, final int mouseY, final float partialTick) {
        this.renderBackground(g);

        final int l = this.panelL;
        final int t = this.panelT;
        final int r = l + this.panelW;
        final int b = t + this.panelH;

        // Main dark FrontMine panel + crisp 1px border
        g.fill(l, t, r, b, 0xF0202020);
        g.fill(l, t, r, t + 1, 0xFF6A6A6A);
        g.fill(l, b - 1, r, b, 0xFF6A6A6A);
        g.fill(l, t, l + 1, b, 0xFF6A6A6A);
        g.fill(r - 1, t, r, b, 0xFF6A6A6A);

        // Two inner content panes
        drawPaneBox(g, this.leftX, this.contentT, this.leftX + this.leftW, this.contentB);
        drawPaneBox(g, this.rightX, this.contentT, this.rightX + this.rightW, this.contentB);

        // Subtle inset highlight around per-layer stack section (VFX Layers tab only)
        if (this.leftTab == LeftTab.VFX_LAYERS && this.layerBoxBottom > this.layerBoxTop) {
            final int lx0 = this.leftX + 2;
            final int lx1 = this.leftX + this.leftW - 2;
            g.fill(lx0, this.layerBoxTop, lx1, this.layerBoxBottom, 0x6610151E);
            g.fill(lx0, this.layerBoxTop, lx1, this.layerBoxTop + 1, 0xFF334455);
            g.fill(lx0, this.layerBoxBottom - 1, lx1, this.layerBoxBottom, 0xFF334455);
        }

        // Filter list inset backdrop
        g.fill(this.rightX + 4, this.filterListTop, this.rightX + this.rightW - 4, this.filterListBottom, 0xFF121216);

        // Header: Title + coordinates + Zones badge + status
        final String coordStr = " (" + this.pos.getX() + ", " + this.pos.getY() + ", " + this.pos.getZ() + ")";
        g.drawString(this.font, this.title, l + 9, t + 7, 0xFFFFFFFF, false);
        final int titleW = this.font.width(this.title);
        g.drawString(this.font, coordStr, l + 9 + titleW, t + 7, 0xFF9EA6B0, false);

        final Component zonesBadge = Component.translatable("gui.frontmine.postfx.field.zones_badge", this.zoneCount);
        final int badgeW = this.font.width(zonesBadge) + 8;
        final int badgeX = r - 8 - badgeW;
        g.fill(badgeX, t + 5, badgeX + badgeW, t + 17, 0xFF2B2240);
        g.fill(badgeX, t + 5, badgeX + badgeW, t + 6, 0xFF8866CC);
        g.fill(badgeX, t + 16, badgeX + badgeW, t + 17, 0xFF8866CC);
        g.drawString(this.font, zonesBadge, badgeX + 4, t + 7, 0xFFD8BBFF, false);

        if (this.statusMsg != null) {
            final int sw = this.font.width(this.statusMsg);
            g.drawString(this.font, this.statusMsg, badgeX - 6 - sw, t + 7, this.statusColor, false);
        }

        // Section headers (Right pane filter header & entity anchor header; left pane uses top tab switcher)
        g.drawString(this.font, Component.translatable("gui.frontmine.postfx.field.sec.filter"),
                this.rightX + 5, this.contentT + 3, 0xFF9BB4CC, false);
        final String countStr = Component.translatable("gui.frontmine.postfx.field.filter.count",
                this.filter.entries().size(), ZoneFilter.MAX_ENTRIES).getString();
        g.drawString(this.font, countStr,
                this.rightX + this.rightW - 5 - this.font.width(countStr), this.contentT + 3, 0xFF9098A4, false);

        if (this.anchorSectionTop > 0) {
            g.fill(this.rightX + 3, this.anchorSectionTop, this.rightX + this.rightW - 3, this.anchorSectionTop + 1, 0xFF3A4450);
            g.drawString(this.font, Component.translatable("gui.frontmine.postfx.field.sec.anchor"),
                    this.rightX + 5, this.anchorSectionTop + 3, 0xFF9BB4CC, false);
            if (!this.anchorTarget.isBlank()) {
                final Component dot = Component.literal("●").withStyle(ChatFormatting.AQUA);
                g.drawString(this.font, dot,
                        this.rightX + this.rightW - 5 - this.font.width(dot), this.anchorSectionTop + 3, 0xFF55FFFF, false);
            }
        }

        // Selected layer indicator on Layers Stack bar (VFX Layers tab only)
        if (this.leftTab == LeftTab.VFX_LAYERS) {
            final ZoneEffectLayer active = currentLayer();
            final String layerHeader = Component.translatable("gui.frontmine.postfx.field.layers.label",
                    this.selectedLayerIdx + 1, this.layers.size()).getString()
                    + " · " + active.presetId() + " [p=" + active.priority() + "]";
            final int maxLayerLblW = Math.max(40, (this.leftW - 8) - 46 - 38 - 6);
            g.drawString(this.font, trimText(layerHeader, maxLayerLblW),
                    this.leftX + 5, this.layerHeaderY + 3, 0xFFDDCC77, false);
        }

        final boolean overOverlay = (this.openDropdown != DropdownKind.NONE && isMouseOverDropdown(mouseX, mouseY))
                || isMouseOverColorPicker(mouseX, mouseY);
        super.render(g, overOverlay ? -1 : mouseX, overOverlay ? -1 : mouseY, partialTick);

        if (this.leftTab == LeftTab.ATMOSPHERE) {
            final int clipX0 = this.leftX + 2;
            final int clipX1 = this.leftX + this.leftW - 5;
            final boolean insideAtmo = !overOverlay
                    && mouseX >= clipX0 && mouseX <= clipX1
                    && mouseY >= this.atmoViewportTop && mouseY <= this.atmoViewportBottom;
            final int amx = insideAtmo ? mouseX : -1;
            final int amy = insideAtmo ? mouseY : -1;

            g.enableScissor(clipX0, this.atmoViewportTop, clipX1, this.atmoViewportBottom);
            if (this.volSectionBaseY > 0) {
                final int secY = this.volSectionBaseY - this.atmoScroll;
                g.fill(this.leftX + 4, secY, this.leftX + this.leftW - 7, secY + 1, 0xFF3A4958);
                g.drawString(this.font, Component.translatable("gui.frontmine.postfx.atmo.sec.volumetric"),
                        this.leftX + 5, secY + 3, 0xFF88D4E8, false);
            }
            if (this.astroSectionBaseY > 0) {
                final int secY = this.astroSectionBaseY - this.atmoScroll;
                g.fill(this.leftX + 4, secY, this.leftX + this.leftW - 7, secY + 1, 0xFF3A4958);
                g.drawString(this.font, Component.translatable("gui.frontmine.postfx.atmo.sec.astro"),
                        this.leftX + 5, secY + 3, 0xFFAAD4FF, false);
            }
            for (int i = 0, n = this.atmoScrollWidgets.size(); i < n; i++) {
                final AbstractWidget w = this.atmoScrollWidgets.get(i);
                if (w.visible) {
                    w.render(g, amx, amy, partialTick);
                }
            }
            g.disableScissor();

            if (this.atmoMaxScroll > 0) {
                final int trackX0 = this.leftX + this.leftW - 4;
                final int trackX1 = this.leftX + this.leftW - 2;
                final int trackY0 = this.atmoViewportTop + 1;
                final int trackY1 = this.atmoViewportBottom - 1;
                final int trackH = Math.max(8, trackY1 - trackY0);
                final int totalH = trackH + this.atmoMaxScroll;
                final int thumbH = Math.max(16, trackH * trackH / Math.max(1, totalH));
                final int thumbY = trackY0 + (trackH - thumbH) * this.atmoScroll / this.atmoMaxScroll;
                g.fill(trackX0, trackY0, trackX1, trackY1, 0xFF1D222A);
                g.fill(trackX0, thumbY, trackX1, thumbY + thumbH,
                        this.draggingAtmoScrollbar ? 0xFFAAD4F5 : 0xFF6B7B8C);
            }
        }

        if (this.filter.isEmpty()) {
            g.drawCenteredString(this.font,
                    Component.translatable("gui.frontmine.postfx.field.filter.empty"),
                    this.rightX + this.rightW / 2,
                    (this.filterListTop + this.filterListBottom) / 2 - 4,
                    0xFF707880);
        }

        renderColorPickerPopup(g, mouseX, mouseY, partialTick);
        renderDropdown(g, mouseX, mouseY);
    }

    private static void drawPaneBox(final GuiGraphics g, final int x0, final int y0, final int x1, final int y1) {
        g.fill(x0, y0, x1, y1, 0xAA161616);
        g.fill(x0, y0, x1, y0 + 1, 0xFF454545);
        g.fill(x0, y1 - 1, x1, y1, 0xFF454545);
        g.fill(x0, y0, x0 + 1, y1, 0xFF454545);
        g.fill(x1 - 1, y0, x1, y1, 0xFF454545);
    }

    private String trimText(final String s, final int maxW) {
        if (this.font.width(s) <= maxW) {
            return s;
        }
        return this.font.plainSubstrByWidth(s, Math.max(8, maxW - 6)) + "…";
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
    // Inner widgets: ColorSwatchButton, FieldSlider & FilterList
    // ------------------------------------------------------------------

    private final class ColorSwatchButton extends AbstractWidget {
        private final ColorTarget target;
        private final IntSupplier colorSupplier;

        ColorSwatchButton(final int x, final int y, final int w, final int h,
                          final ColorTarget target, final IntSupplier colorSupplier) {
            super(x, y, w, h, Component.empty());
            this.target = target;
            this.colorSupplier = colorSupplier;
        }

        @Override
        protected void renderWidget(final GuiGraphics g, final int mouseX, final int mouseY, final float partialTick) {
            final int x0 = this.getX();
            final int y0 = this.getY();
            final int x1 = x0 + this.width;
            final int y1 = y0 + this.height;
            final boolean selected = VisualFieldScreen.this.activeColorTarget == this.target;
            final int border = selected ? 0xFFFFFF55 : (this.isHovered ? 0xFFFFFFFF : 0xFF8899AA);
            g.fill(x0, y0, x1, y1, border);
            g.fill(x0 + 1, y0 + 1, x1 - 1, y1 - 1, 0xFF000000 | (this.colorSupplier.getAsInt() & 0xFFFFFF));
            // Subtle bottom-right HSV wheel accent dot so swatch is visibly clickable
            if (this.width >= 10 && this.height >= 10) {
                g.fill(x1 - 4, y1 - 4, x1 - 1, y1 - 1, 0xCC10141A);
                g.fill(x1 - 3, y1 - 3, x1 - 2, y1 - 2, selected ? 0xFFFFFF55 : 0xFF66EEFF);
            }
        }

        @Override
        public void onClick(final double mouseX, final double mouseY) {
            VisualFieldScreen.this.toggleColorPicker(this.target);
        }

        @Override
        protected void updateWidgetNarration(final NarrationElementOutput narration) {
        }
    }

    private final class FieldSlider extends AbstractSliderButton {
        private final double min;
        private final double max;
        private final DoubleFunction<Component> formatter;
        private final DoubleConsumer onValue;

        FieldSlider(final int x, final int y, final int w, final int h,
                    final double min, final double max, final double initial,
                    final DoubleFunction<Component> formatter, final DoubleConsumer onValue) {
            super(x, y, w, h, Component.empty(), toNorm(initial, min, max));
            this.min = min;
            this.max = max;
            this.formatter = formatter;
            this.onValue = onValue;
            updateMessage();
        }

        private static double toNorm(final double v, final double min, final double max) {
            return max <= min ? 0.0 : Mth.clamp((v - min) / (max - min), 0.0, 1.0);
        }

        private double currentValue() {
            return this.min + Mth.clamp(this.value, 0.0, 1.0) * (this.max - this.min);
        }

        void setDisplayValue(final double v) {
            this.value = toNorm(v, this.min, this.max);
            updateMessage();
        }

        @Override
        public void onClick(final double mouseX, final double mouseY) {
            VisualFieldScreen.this.draggingSlider = this;
            super.onClick(mouseX, mouseY);
        }

        @Override
        protected void updateMessage() {
            setMessage(this.formatter.apply(currentValue()));
        }

        @Override
        protected void applyValue() {
            this.onValue.accept(currentValue());
        }
    }

    private final class FilterList extends ObjectSelectionList<FilterRow> {
        FilterList(final Minecraft mc, final int w, final int h, final int top, final int bottom, final int itemH) {
            super(mc, w, h, top, bottom, itemH);
            setRenderBackground(false);
            setRenderTopAndBottom(false);
        }

        void clearRows() {
            clearEntries();
        }

        void addRow(final FilterRow row) {
            addEntry(row);
        }

        @Override
        public int getRowWidth() {
            return this.width - 6;
        }

        @Override
        protected int getScrollbarPosition() {
            return this.x1 - 5;
        }
    }

    private final class FilterRow extends ObjectSelectionList.Entry<FilterRow> {
        private final String entry;
        private int rowLeft;
        private int rowTop;
        private int rowWidth;

        FilterRow(final String entry) {
            this.entry = entry;
        }

        @Override
        public void render(final GuiGraphics g, final int index, final int top, final int left,
                           final int width, final int height, final int mouseX, final int mouseY,
                           final boolean hovered, final float partialTick) {
            this.rowLeft = left;
            this.rowTop = top;
            this.rowWidth = width;
            final int bg = hovered ? 0x33FFFFFF : (index % 2 == 0 ? 0x20000000 : 0x10000000);
            g.fill(left, top, left + width - 2, top + height - 1, bg);

            final int btnW = 14;
            final int btnX = left + width - btnW - 4;
            final int textColor;
            if (this.entry.startsWith("tag:")) {
                textColor = 0xFF88DDFF;
            } else if (this.entry.startsWith("team:")) {
                textColor = 0xFFFFCC66;
            } else if (this.entry.startsWith("uuid:")) {
                textColor = 0xFFCC99FF;
            } else {
                textColor = 0xFFE6ECF2;
            }
            final String trimmed = VisualFieldScreen.this.trimText(this.entry, Math.max(20, width - btnW - 10));
            g.drawString(VisualFieldScreen.this.font, trimmed, left + 3, top + 3, textColor, false);

            final boolean overDel = mouseX >= btnX && mouseX <= btnX + btnW && mouseY >= top + 1 && mouseY <= top + height - 2;
            g.fill(btnX, top + 1, btnX + btnW, top + height - 2, overDel ? 0xAA882222 : 0x66381A1A);
            g.drawCenteredString(VisualFieldScreen.this.font, "×", btnX + btnW / 2, top + 3, 0xFFFF6666);
        }

        @Override
        public boolean mouseClicked(final double mouseX, final double mouseY, final int button) {
            if (button != 0) {
                return false;
            }
            final int btnW = 14;
            final int btnX = this.rowLeft + this.rowWidth - btnW - 4;
            if (mouseX >= btnX && mouseX <= btnX + btnW) {
                removeFilterEntry(this.entry);
                return true;
            }
            return false;
        }

        @Override
        public Component getNarration() {
            return Component.literal(this.entry);
        }
    }
}
