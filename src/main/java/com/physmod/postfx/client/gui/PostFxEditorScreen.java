package com.physmod.postfx.client.gui;

import com.physmod.postfx.client.ClientPostFxManager;
import com.physmod.postfx.model.BuiltInPresets;
import com.physmod.postfx.model.PlayerEffectLayer;
import com.physmod.postfx.model.PostFxBlendMode;
import com.physmod.postfx.model.PostFxClipboard;
import com.physmod.postfx.model.PostFxModulator;
import com.physmod.postfx.model.PostFxOverlayLayer;
import com.physmod.postfx.model.PostFxPreset;
import com.physmod.postfx.model.PostFxRenderLayer;
import com.physmod.postfx.network.C2SApplyTargetPostFxPacket;
import com.physmod.postfx.network.C2SManageAuraPacket;
import com.physmod.postfx.network.C2SPresetEditPacket;
import com.physmod.postfx.network.PostFxNetwork;
import com.physmod.util.EditorPermissions;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.AbstractSliderButton;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.components.events.GuiEventListener;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import net.minecraft.util.Mth;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.function.DoubleConsumer;
import java.util.function.DoubleFunction;

/**
 * Creative-only docked live PostFX Preset Constructor &amp; Server Library Manager.
 *
 * <p>Renders as a scrollable left-hand panel ({@code isPauseScreen = false}, no darkened full-screen
 * background) over the live 3D world with real-time preview via {@link ClientPostFxManager#setPreviewOverride}.
 * Four tabs organize all parameters: Basic (Tint &amp; Vignette), Color (Grading &amp; 3D LUT),
 * FX (Camera/Retro/Spatial/Depth), and Layers (Overlays, Math Modulators, Custom GLSL).</p>
 */
public class PostFxEditorScreen extends Screen {

    // v0.1.41: widened functional-block editor panel (was 248) for readable sliders/labels.
    private static final int PANEL_W = 320;
    private static final int MARGIN = 6;
    private static final int HEADER_H = 74;
    private static final int FOOTER_H = 26;
    private static final int TAB_BASIC = 0;
    private static final int TAB_COLOR = 1;
    private static final int TAB_FX = 2;
    private static final int TAB_LAYERS = 3;
    private static final int TAB_APPLY = 4;

    private static final int[] QUICK_SWATCHES = {
            0xCC1111, 0xFF5522, 0xFFCC33, 0x33CC55, 0x22CCFF, 0x3366FF, 0xAA44FF, 0xFFFFFF
    };

    @Nullable
    private final Screen returnScreen;
    private String selectedId;
    private PostFxPreset draft;
    private boolean previewEnabled = true;
    private int activeTab = TAB_BASIC;
    private int scrollOffset = 0;
    private int contentHeight = 0;
    private boolean closedIntentionally = false;

    // Standalone Apply-tab state
    private boolean applyAuraMode = false;
    private String applyTarget = "@s";
    private String applyLayerId = "gui_vfx";
    private boolean applyInfinite = true;
    private int applyDurationTicks = 200;
    private int applyFadeInTicks = 15;
    private int applyFadeOutTicks = 20;
    private float applyStrength = 1.0f;

    // Proximity Aura mode state (Apply tab)
    private String auraId = "aura_1";
    private String auraAnchor = "tag:boss";
    private float auraRadius = 24.0f;
    private float auraFeather = 6.0f;
    private int auraFadeInTicks = 15;
    private int auraFadeOutTicks = 20;
    private float auraStrength = 1.0f;
    private boolean auraAffectSelf = true;

    private final List<EditBox> trackedBoxes = new ArrayList<>();
    private final List<SectionLabel> sectionLabels = new ArrayList<>();

    private String statusText = "";
    private int statusColor = 0xFF88DDFF;
    private long statusUntilMs = 0L;

    public PostFxEditorScreen(@Nullable final String initialPresetId) {
        this(initialPresetId, null);
    }

    public PostFxEditorScreen(@Nullable final String initialPresetId, @Nullable final Screen returnScreen) {
        super(Component.translatable("gui.frontmine.postfx.editor.title"));
        this.returnScreen = returnScreen;
        final PostFxPreset initial = resolveInitialPreset(initialPresetId);
        this.selectedId = initial.id();
        this.draft = initial;
    }

    private static PostFxPreset resolveInitialPreset(@Nullable final String id) {
        if (id != null && !id.isBlank()) {
            final PostFxPreset found = ClientPostFxManager.getPreset(id);
            if (found != null) {
                return found;
            }
            final PostFxPreset builtIn = BuiltInPresets.get(id);
            if (builtIn != null) {
                return builtIn;
            }
        }
        final List<PostFxPreset> all = sortedPresets();
        if (!all.isEmpty()) {
            return all.get(0);
        }
        return BuiltInPresets.all().iterator().next();
    }

    private static List<PostFxPreset> sortedPresets() {
        final List<PostFxPreset> list = new ArrayList<>(ClientPostFxManager.allPresets());
        if (list.isEmpty()) {
            list.addAll(BuiltInPresets.all());
        }
        list.sort(Comparator.comparing(PostFxPreset::id));
        return list;
    }

    private int panelX() {
        return MARGIN;
    }

    /** v0.1.42 (audit M2): clamp panel width so it never clips off-screen on small/high-scale windows. */
    private int panelW() {
        return Math.min(PANEL_W, Math.max(120, this.width - MARGIN * 2));
    }

    private int panelY() {
        return MARGIN;
    }

    private int panelH() {
        return Math.max(180, this.height - MARGIN * 2);
    }

    private int viewTop() {
        return panelY() + HEADER_H;
    }

    private int viewBottom() {
        return panelY() + panelH() - FOOTER_H;
    }

    private int viewHeight() {
        return Math.max(40, viewBottom() - viewTop());
    }

    private void syncPreview() {
        ClientPostFxManager.setPreviewOverride(this.draft, this.previewEnabled);
    }

    private void setDraft(final PostFxPreset updated) {
        this.draft = updated.sanitized();
        syncPreview();
    }

    private void showStatus(final Component text, final int color) {
        this.statusText = text.getString();
        this.statusColor = color;
        this.statusUntilMs = System.currentTimeMillis() + 3500L;
    }

    @Override
    protected void init() {
        super.init();
        final Minecraft mc = Minecraft.getInstance();
        if (mc.player == null || !EditorPermissions.canUseEditor(mc.player)) {
            this.onClose();
            return;
        }
        this.trackedBoxes.clear();
        this.sectionLabels.clear();

        final int px = panelX();
        final int py = panelY();
        final int ph = panelH();
        final int innerX = px + 6;
        final int innerW = panelW() - 12;

        // ── Row 1: Preset selector (< | preset | > | Preview ON/OFF) ──
        final int r1y = py + 16;
        final int previewW = 66;
        final int arrowW = 16;
        final int midW = innerW - previewW - arrowW * 2 - 6;

        this.addRenderableWidget(Button.builder(Component.literal("<"), b -> cyclePreset(-1))
                .bounds(innerX, r1y, arrowW, 15).build());
        final String label = this.draft.id() + (!this.draft.builtIn() ? " *" : "");
        this.addRenderableWidget(Button.builder(Component.literal(trimLabel(label, 28)), b -> cyclePreset(1))
                .bounds(innerX + arrowW + 2, r1y, midW, 15).build());
        this.addRenderableWidget(Button.builder(Component.literal(">"), b -> cyclePreset(1))
                .bounds(innerX + arrowW + midW + 4, r1y, arrowW, 15).build());
        this.addRenderableWidget(Button.builder(
                        Component.translatable(this.previewEnabled
                                ? "gui.frontmine.postfx.editor.preview.on"
                                : "gui.frontmine.postfx.editor.preview.off"),
                        b -> {
                            this.previewEnabled = !this.previewEnabled;
                            syncPreview();
                            this.rebuildWidgets();
                        })
                .bounds(innerX + innerW - previewW, r1y, previewW, 15).build());

        // ── Row 2: Library actions (+New, Clone, Del, Copy, Paste) ──
        final int r2y = r1y + 17;
        final int actW = (innerW - 8) / 5;
        this.addRenderableWidget(Button.builder(Component.translatable("gui.frontmine.postfx.editor.btn.new"),
                b -> actionNewPreset()).bounds(innerX, r2y, actW, 15).build());
        this.addRenderableWidget(Button.builder(Component.translatable("gui.frontmine.postfx.editor.btn.clone"),
                b -> actionClonePreset()).bounds(innerX + (actW + 2), r2y, actW, 15).build());
        this.addRenderableWidget(Button.builder(Component.translatable("gui.frontmine.postfx.editor.btn.delete"),
                b -> actionDeletePreset()).bounds(innerX + (actW + 2) * 2, r2y, actW, 15).build());
        this.addRenderableWidget(Button.builder(Component.translatable("gui.frontmine.postfx.editor.btn.copy"),
                b -> actionCopy()).bounds(innerX + (actW + 2) * 3, r2y, actW, 15).build());
        this.addRenderableWidget(Button.builder(Component.translatable("gui.frontmine.postfx.editor.btn.paste"),
                b -> actionPaste()).bounds(innerX + (actW + 2) * 4, r2y, innerW - (actW + 2) * 4, 15).build());

        // ── Row 3: 5 Tabs (Basic | Color | FX | Layers | Apply) ──
        final int r3y = r2y + 18;
        final int tabW = (innerW - 8) / 5;
        final String[] tabKeys = {
                "gui.frontmine.postfx.editor.tab.basic",
                "gui.frontmine.postfx.editor.tab.color",
                "gui.frontmine.postfx.editor.tab.fx",
                "gui.frontmine.postfx.editor.tab.layers",
                "gui.frontmine.postfx.editor.tab.apply"
        };
        for (int i = 0; i < 5; i++) {
            final int tabIdx = i;
            final int wTab = (i == 4) ? (innerW - 4 * (tabW + 2)) : tabW;
            final Button tb = Button.builder(Component.translatable(tabKeys[i]), b -> {
                this.activeTab = tabIdx;
                this.scrollOffset = 0;
                this.rebuildWidgets();
            }).bounds(innerX + i * (tabW + 2), r3y, wTab, 16).build();
            tb.active = (this.activeTab != i);
            this.addRenderableWidget(tb);
        }

        // ── Scrollable Tab Content ──
        int cy = viewTop() + 4 - this.scrollOffset;
        final int startCy = cy;
        cy = switch (this.activeTab) {
            case TAB_BASIC -> buildBasicTab(innerX, cy, innerW - 6);
            case TAB_COLOR -> buildColorTab(innerX, cy, innerW - 6);
            case TAB_FX -> buildFxTab(innerX, cy, innerW - 6);
            case TAB_LAYERS -> buildLayersTab(innerX, cy, innerW - 6);
            case TAB_APPLY -> buildApplyTab(innerX, cy, innerW - 6);
            default -> cy;
        };
        this.contentHeight = Math.max(0, cy - startCy + 8);
        final int maxScroll = Math.max(0, this.contentHeight - viewHeight());
        if (this.scrollOffset > maxScroll) {
            this.scrollOffset = maxScroll;
            this.rebuildWidgets();
            return;
        }

        // ── Footer (fixed) ──
        final int fy = py + ph - FOOTER_H + 4;
        final int saveW = 100;
        final int resetW = 62;
        final int doneW = innerW - saveW - resetW - 8;
        this.addRenderableWidget(Button.builder(Component.translatable("gui.frontmine.postfx.editor.btn.save"),
                b -> actionSave()).bounds(innerX, fy, saveW, 18).build());
        this.addRenderableWidget(Button.builder(Component.translatable("gui.frontmine.postfx.editor.btn.reset"),
                b -> actionReset()).bounds(innerX + saveW + 4, fy, resetW, 18).build());
        this.addRenderableWidget(Button.builder(Component.translatable("gui.frontmine.postfx.editor.btn.done"),
                b -> this.onClose()).bounds(innerX + saveW + resetW + 8, fy, doneW, 18).build());

        syncPreview();
    }

    // ------------------------------------------------------------------
    // Tab 0: Basic (Meta, Tint Fill, Vignette)
    // ------------------------------------------------------------------

    private int buildBasicTab(final int x, int cy, final int w) {
        final PostFxPreset d = this.draft;
        cy = addSection(x, cy, "gui.frontmine.postfx.editor.sec.meta");

        final EditBox nameBox = addEditBox(x, cy, w, 16, d.displayName(), 64, s -> {
            if (!s.equals(this.draft.displayName())) {
                setDraft(this.draft.toBuilder().displayName(s).build());
            }
        });
        nameBox.setHint(Component.translatable("gui.frontmine.postfx.editor.display_name.hint"));
        cy += 20;

        final int half = (w - 4) / 2;
        addScrollWidget(Button.builder(
                        Component.translatable("gui.frontmine.postfx.editor.layer",
                                Component.translatable(d.renderLayer().langKey())),
                        b -> {
                            final PostFxRenderLayer next = d.renderLayer() == PostFxRenderLayer.BELOW_UI
                                    ? PostFxRenderLayer.ABOVE_HUD : PostFxRenderLayer.BELOW_UI;
                            setDraft(this.draft.toBuilder().renderLayer(next).build());
                            this.rebuildWidgets();
                        })
                .bounds(x, cy, half, 16).build());
        addScrollWidget(Button.builder(
                        Component.translatable("gui.frontmine.postfx.editor.blend",
                                Component.translatable(d.blendMode().langKey())),
                        b -> {
                            final PostFxBlendMode next = nextBlendMode(d.blendMode());
                            setDraft(this.draft.toBuilder().blendMode(next).build());
                            this.rebuildWidgets();
                        })
                .bounds(x + half + 4, cy, w - half - 4, 16).build());
        cy += 20;

        cy = addSlider(x, cy, w, 0.0, 1.0, d.masterStrength(),
                v -> Component.translatable("gui.frontmine.postfx.editor.strength", Math.round(v * 100.0)),
                v -> setDraft(this.draft.toBuilder().masterStrength((float) v).build()));

        // ── Tint Fill ──
        cy = addSection(x, cy, "gui.frontmine.postfx.editor.sec.tint");
        addScrollWidget(Button.builder(
                        Component.translatable(d.tintEnabled()
                                ? "gui.frontmine.postfx.editor.tint.on"
                                : "gui.frontmine.postfx.editor.tint.off"),
                        b -> {
                            setDraft(this.draft.toBuilder().tintEnabled(!d.tintEnabled()).build());
                            this.rebuildWidgets();
                        })
                .bounds(x, cy, half, 16).build());
        addScrollWidget(Button.builder(
                        Component.translatable("gui.frontmine.postfx.editor.blend",
                                Component.translatable(d.tintBlendMode().langKey())),
                        b -> {
                            setDraft(this.draft.toBuilder().tintBlendMode(nextBlendMode(d.tintBlendMode())).build());
                            this.rebuildWidgets();
                        })
                .bounds(x + half + 4, cy, w - half - 4, 16).build());
        cy += 20;

        cy = addColorRow(x, cy, w, d.tintColor(), rgb -> {
            setDraft(this.draft.toBuilder().tintColor(rgb).build());
            this.rebuildWidgets();
        }, rgb -> setDraft(this.draft.toBuilder().tintColor(rgb).build()));

        cy = addSlider(x, cy, w, 0.0, 1.0, d.tintOpacity(),
                v -> Component.translatable("gui.frontmine.postfx.editor.opacity", Math.round(v * 100.0)),
                v -> setDraft(this.draft.toBuilder().tintOpacity((float) v).build()));

        // ── Vignette ──
        cy = addSection(x, cy, "gui.frontmine.postfx.editor.sec.vignette");
        addScrollWidget(Button.builder(
                        Component.translatable(d.vignetteEnabled()
                                ? "gui.frontmine.postfx.editor.vignette.on"
                                : "gui.frontmine.postfx.editor.vignette.off"),
                        b -> {
                            setDraft(this.draft.toBuilder().vignetteEnabled(!d.vignetteEnabled()).build());
                            this.rebuildWidgets();
                        })
                .bounds(x, cy, half, 16).build());
        addScrollWidget(Button.builder(
                        Component.translatable("gui.frontmine.postfx.editor.blend",
                                Component.translatable(d.vignetteBlendMode().langKey())),
                        b -> {
                            setDraft(this.draft.toBuilder().vignetteBlendMode(nextBlendMode(d.vignetteBlendMode())).build());
                            this.rebuildWidgets();
                        })
                .bounds(x + half + 4, cy, w - half - 4, 16).build());
        cy += 20;

        cy = addColorRow(x, cy, w, d.vignetteColor(), rgb -> {
            setDraft(this.draft.toBuilder().vignetteColor(rgb).build());
            this.rebuildWidgets();
        }, rgb -> setDraft(this.draft.toBuilder().vignetteColor(rgb).build()));

        cy = addSlider(x, cy, w, 0.0, 1.5, d.vignetteRadius(),
                v -> Component.translatable("gui.frontmine.postfx.editor.vig_radius", fmt2(v)),
                v -> setDraft(this.draft.toBuilder().vignetteRadius((float) v).build()));
        cy = addSlider(x, cy, w, 0.01, 1.5, d.vignetteSoftness(),
                v -> Component.translatable("gui.frontmine.postfx.editor.vig_softness", fmt2(v)),
                v -> setDraft(this.draft.toBuilder().vignetteSoftness((float) v).build()));
        cy = addSlider(x, cy, w, 0.0, 1.0, d.vignetteIntensity(),
                v -> Component.translatable("gui.frontmine.postfx.editor.vig_intensity", Math.round(v * 100.0)),
                v -> setDraft(this.draft.toBuilder().vignetteIntensity((float) v).build()));

        return cy;
    }

    // ------------------------------------------------------------------
    // Tab 1: Color Grading & 3D LUT
    // ------------------------------------------------------------------

    private int buildColorTab(final int x, int cy, final int w) {
        final PostFxPreset d = this.draft;
        cy = addSection(x, cy, "gui.frontmine.postfx.editor.sec.grading");

        cy = addSlider(x, cy, w, -4.0, 4.0, d.exposure(),
                v -> Component.translatable("gui.frontmine.postfx.editor.exposure", fmt2(v)),
                v -> setDraft(this.draft.toBuilder().exposure((float) v).build()));
        cy = addSlider(x, cy, w, 0.0, 3.0, d.contrast(),
                v -> Component.translatable("gui.frontmine.postfx.editor.contrast", fmt2(v)),
                v -> setDraft(this.draft.toBuilder().contrast((float) v).build()));
        cy = addSlider(x, cy, w, 0.0, 3.0, d.saturation(),
                v -> Component.translatable("gui.frontmine.postfx.editor.saturation", fmt2(v)),
                v -> setDraft(this.draft.toBuilder().saturation((float) v).build()));
        cy = addSlider(x, cy, w, -1.0, 1.0, d.temperature(),
                v -> Component.translatable("gui.frontmine.postfx.editor.temperature", fmt2(v)),
                v -> setDraft(this.draft.toBuilder().temperature((float) v).build()));
        cy = addSlider(x, cy, w, -1.0, 1.0, d.tintShift(),
                v -> Component.translatable("gui.frontmine.postfx.editor.tint_shift", fmt2(v)),
                v -> setDraft(this.draft.toBuilder().tintShift((float) v).build()));
        cy = addSlider(x, cy, w, 0.0, 1.0, d.invertAmount(),
                v -> Component.translatable("gui.frontmine.postfx.editor.invert", Math.round(v * 100.0)),
                v -> setDraft(this.draft.toBuilder().invertAmount((float) v).build()));
        cy = addSlider(x, cy, w, 0.0, 1.0, d.sepiaAmount(),
                v -> Component.translatable("gui.frontmine.postfx.editor.sepia", Math.round(v * 100.0)),
                v -> setDraft(this.draft.toBuilder().sepiaAmount((float) v).build()));

        cy = addSection(x, cy, "gui.frontmine.postfx.editor.sec.lgg");
        final int third = (w - 4) / 3;
        cy = addRgbTriplet(x, cy, third, w, "L", -1.0, 1.0, d.liftR(), d.liftG(), d.liftB(),
                v -> setDraft(this.draft.toBuilder().lift((float) v, this.draft.liftG(), this.draft.liftB()).build()),
                v -> setDraft(this.draft.toBuilder().lift(this.draft.liftR(), (float) v, this.draft.liftB()).build()),
                v -> setDraft(this.draft.toBuilder().lift(this.draft.liftR(), this.draft.liftG(), (float) v).build()));
        cy = addRgbTriplet(x, cy, third, w, "G", 0.1, 4.0, d.gammaR(), d.gammaG(), d.gammaB(),
                v -> setDraft(this.draft.toBuilder().gamma((float) v, this.draft.gammaG(), this.draft.gammaB()).build()),
                v -> setDraft(this.draft.toBuilder().gamma(this.draft.gammaR(), (float) v, this.draft.gammaB()).build()),
                v -> setDraft(this.draft.toBuilder().gamma(this.draft.gammaR(), this.draft.gammaG(), (float) v).build()));
        cy = addRgbTriplet(x, cy, third, w, "W", 0.0, 4.0, d.gainR(), d.gainG(), d.gainB(),
                v -> setDraft(this.draft.toBuilder().gain((float) v, this.draft.gainG(), this.draft.gainB()).build()),
                v -> setDraft(this.draft.toBuilder().gain(this.draft.gainR(), (float) v, this.draft.gainB()).build()),
                v -> setDraft(this.draft.toBuilder().gain(this.draft.gainR(), this.draft.gainG(), (float) v).build()));

        addScrollWidget(Button.builder(Component.translatable("gui.frontmine.postfx.editor.reset_grade"), b -> {
            setDraft(this.draft.toBuilder()
                    .exposure(0.0f).contrast(1.0f).saturation(1.0f).temperature(0.0f).tintShift(0.0f)
                    .invertAmount(0.0f).sepiaAmount(0.0f)
                    .lift(0.0f, 0.0f, 0.0f).gamma(1.0f, 1.0f, 1.0f).gain(1.0f, 1.0f, 1.0f)
                    .build());
            this.rebuildWidgets();
        }).bounds(x, cy, w, 16).build());
        cy += 20;

        cy = addSection(x, cy, "gui.frontmine.postfx.editor.sec.lut");
        final EditBox lutBox = addEditBox(x, cy, w, 16, d.lutId(), PostFxPreset.MAX_ID_LEN, s -> {
            if (!s.equals(this.draft.lutId())) {
                setDraft(this.draft.toBuilder().lutId(s).build());
            }
        });
        lutBox.setHint(Component.translatable("gui.frontmine.postfx.editor.lut.hint"));
        cy += 20;
        cy = addSlider(x, cy, w, 0.0, 1.0, d.lutStrength(),
                v -> Component.translatable("gui.frontmine.postfx.editor.lut_strength", Math.round(v * 100.0)),
                v -> setDraft(this.draft.toBuilder().lutStrength((float) v).build()));
        return cy;
    }

    // ------------------------------------------------------------------
    // Tab 2: Camera, Retro, Spatial & Depth FX
    // ------------------------------------------------------------------

    private int buildFxTab(final int x, int cy, final int w) {
        final PostFxPreset d = this.draft;
        cy = addSection(x, cy, "gui.frontmine.postfx.editor.sec.vhs");

        cy = addSlider(x, cy, w, 0.0, 1.0, d.scanlineStrength(),
                v -> Component.translatable("gui.frontmine.postfx.editor.scanlines", Math.round(v * 100.0)),
                v -> setDraft(this.draft.toBuilder().scanlineStrength((float) v).build()));
        cy = addSlider(x, cy, w, 50.0, 1080.0, d.scanlineDensity(),
                v -> Component.translatable("gui.frontmine.postfx.editor.scanline_density", Math.round(v)),
                v -> setDraft(this.draft.toBuilder().scanlineDensity((float) v).build()));
        cy = addSlider(x, cy, w, 0.0, 1.0, d.grainStrength(),
                v -> Component.translatable("gui.frontmine.postfx.editor.grain", Math.round(v * 100.0)),
                v -> setDraft(this.draft.toBuilder().grainStrength((float) v).build()));
        cy = addSlider(x, cy, w, -0.5, 0.5, d.barrelDistortion(),
                v -> Component.translatable("gui.frontmine.postfx.editor.barrel", fmt2(v)),
                v -> setDraft(this.draft.toBuilder().barrelDistortion((float) v).build()));
        cy = addSlider(x, cy, w, 0.0, 0.05, d.chromaticAberration(),
                v -> Component.translatable("gui.frontmine.postfx.editor.chromatic", fmt3(v)),
                v -> setDraft(this.draft.toBuilder().chromaticAberration((float) v).build()));
        cy = addSlider(x, cy, w, 0.0, 1.0, d.glitchStrength(),
                v -> Component.translatable("gui.frontmine.postfx.editor.glitch", Math.round(v * 100.0)),
                v -> setDraft(this.draft.toBuilder().glitchStrength((float) v).build()));
        cy = addSlider(x, cy, w, 0.1, 20.0, d.glitchSpeed(),
                v -> Component.translatable("gui.frontmine.postfx.editor.glitch_speed", fmt1(v)),
                v -> setDraft(this.draft.toBuilder().glitchSpeed((float) v).build()));

        cy = addSection(x, cy, "gui.frontmine.postfx.editor.sec.spatial");
        cy = addSlider(x, cy, w, 0.0, 1.0, d.blurStrength(),
                v -> Component.translatable("gui.frontmine.postfx.editor.blur", Math.round(v * 100.0)),
                v -> setDraft(this.draft.toBuilder().blurStrength((float) v).build()));
        addScrollWidget(Button.builder(
                        Component.translatable(d.dofEnabled()
                                ? "gui.frontmine.postfx.editor.dof.on"
                                : "gui.frontmine.postfx.editor.dof.off"),
                        b -> {
                            setDraft(this.draft.toBuilder().dofEnabled(!d.dofEnabled()).build());
                            this.rebuildWidgets();
                        })
                .bounds(x, cy, w, 16).build());
        cy += 20;
        if (d.dofEnabled()) {
            cy = addSlider(x, cy, w, 0.5, 256.0, d.dofFocusDist(),
                    v -> Component.translatable("gui.frontmine.postfx.editor.dof_dist", fmt1(v)),
                    v -> setDraft(this.draft.toBuilder().dofFocusDist((float) v).build()));
            cy = addSlider(x, cy, w, 0.5, 128.0, d.dofFocusRange(),
                    v -> Component.translatable("gui.frontmine.postfx.editor.dof_range", fmt1(v)),
                    v -> setDraft(this.draft.toBuilder().dofFocusRange((float) v).build()));
        }
        cy = addSlider(x, cy, w, 1.0, 32.0, d.pixelSize(),
                v -> Component.translatable("gui.frontmine.postfx.editor.pixel_size", fmt1(v)),
                v -> setDraft(this.draft.toBuilder().pixelSize((float) v).build()));
        cy = addSlider(x, cy, w, 0.0, 1.0, d.waveDistortionStrength(),
                v -> Component.translatable("gui.frontmine.postfx.editor.wave", Math.round(v * 100.0)),
                v -> setDraft(this.draft.toBuilder().waveDistortionStrength((float) v).build()));
        cy = addSlider(x, cy, w, 0.1, 20.0, d.waveDistortionSpeed(),
                v -> Component.translatable("gui.frontmine.postfx.editor.wave_speed", fmt1(v)),
                v -> setDraft(this.draft.toBuilder().waveDistortionSpeed((float) v).build()));

        cy = addSection(x, cy, "gui.frontmine.postfx.editor.sec.depth");
        addScrollWidget(Button.builder(
                        Component.translatable(d.depthFogEnabled()
                                ? "gui.frontmine.postfx.editor.depth_fog.on"
                                : "gui.frontmine.postfx.editor.depth_fog.off"),
                        b -> {
                            setDraft(this.draft.toBuilder().depthFogEnabled(!d.depthFogEnabled()).build());
                            this.rebuildWidgets();
                        })
                .bounds(x, cy, w, 16).build());
        cy += 20;
        if (d.depthFogEnabled()) {
            cy = addColorRow(x, cy, w, d.depthFogColor(), rgb -> {
                setDraft(this.draft.toBuilder().depthFogColor(rgb).build());
                this.rebuildWidgets();
            }, rgb -> setDraft(this.draft.toBuilder().depthFogColor(rgb).build()));
            cy = addSlider(x, cy, w, 0.0, 256.0, d.depthFogStart(),
                    v -> Component.translatable("gui.frontmine.postfx.editor.depth_fog_start", fmt1(v)),
                    v -> setDraft(this.draft.toBuilder().depthFogStart((float) v).build()));
            cy = addSlider(x, cy, w, 0.0, 1.0, d.depthFogDensity(),
                    v -> Component.translatable("gui.frontmine.postfx.editor.depth_fog_density", Math.round(v * 100.0)),
                    v -> setDraft(this.draft.toBuilder().depthFogDensity((float) v).build()));
        }

        cy = addSlider(x, cy, w, 0.0, 1.0, d.nightVisionStrength(),
                v -> Component.translatable("gui.frontmine.postfx.editor.nvg", Math.round(v * 100.0)),
                v -> setDraft(this.draft.toBuilder().nightVisionStrength((float) v).build()));
        cy = addSlider(x, cy, w, 0.0, 1.0, d.thermalStrength(),
                v -> Component.translatable("gui.frontmine.postfx.editor.thermal", Math.round(v * 100.0)),
                v -> setDraft(this.draft.toBuilder().thermalStrength((float) v).build()));
        cy = addSlider(x, cy, w, 4.0, 256.0, d.thermalRange(),
                v -> Component.translatable("gui.frontmine.postfx.editor.thermal_range", fmt1(v)),
                v -> setDraft(this.draft.toBuilder().thermalRange((float) v).build()));

        addScrollWidget(Button.builder(
                        Component.translatable(d.sonarEnabled()
                                ? "gui.frontmine.postfx.editor.sonar.on"
                                : "gui.frontmine.postfx.editor.sonar.off"),
                        b -> {
                            setDraft(this.draft.toBuilder().sonarEnabled(!d.sonarEnabled()).build());
                            this.rebuildWidgets();
                        })
                .bounds(x, cy, w, 16).build());
        cy += 20;
        if (d.sonarEnabled()) {
            cy = addSlider(x, cy, w, 1.0, 128.0, d.sonarSpeed(),
                    v -> Component.translatable("gui.frontmine.postfx.editor.sonar_speed", fmt1(v)),
                    v -> setDraft(this.draft.toBuilder().sonarSpeed((float) v).build()));
            cy = addSlider(x, cy, w, 4.0, 256.0, d.sonarRange(),
                    v -> Component.translatable("gui.frontmine.postfx.editor.sonar_range", fmt1(v)),
                    v -> setDraft(this.draft.toBuilder().sonarRange((float) v).build()));
            cy = addSlider(x, cy, w, 0.5, 32.0, d.sonarWidth(),
                    v -> Component.translatable("gui.frontmine.postfx.editor.sonar_width", fmt1(v)),
                    v -> setDraft(this.draft.toBuilder().sonarWidth((float) v).build()));
        }

        cy = addSlider(x, cy, w, 0.0, 1.0, d.edgeOutlineStrength(),
                v -> Component.translatable("gui.frontmine.postfx.editor.edge", Math.round(v * 100.0)),
                v -> setDraft(this.draft.toBuilder().edgeOutlineStrength((float) v).build()));
        cy = addSlider(x, cy, w, 0.01, 1.0, d.edgeThreshold(),
                v -> Component.translatable("gui.frontmine.postfx.editor.edge_thresh", fmt2(v)),
                v -> setDraft(this.draft.toBuilder().edgeThreshold((float) v).build()));
        return cy;
    }

    // ------------------------------------------------------------------
    // Tab 3: Overlays (0..2), Math Modulators (0..4) & Custom GLSL Shader
    // ------------------------------------------------------------------

    private int buildLayersTab(final int x, int cy, final int w) {
        final PostFxPreset d = this.draft;

        // ── Overlays ──
        cy = addSection(x, cy, "gui.frontmine.postfx.editor.sec.overlays");
        final List<PostFxOverlayLayer> overlays = d.overlays();
        for (int i = 0; i < overlays.size(); i++) {
            final int idx = i;
            final PostFxOverlayLayer ov = overlays.get(i);
            final int rmW = 20;
            final int pickW = 58;
            final int idW = w - rmW - pickW - 4;
            final EditBox ovBox = addEditBox(x, cy, idW, 15, ov.overlayId(), PostFxOverlayLayer.MAX_ID_LEN, s -> {
                updateOverlay(idx, cur -> new PostFxOverlayLayer(s, cur.opacity(), cur.blendMode(),
                        cur.scale(), cur.scrollX(), cur.scrollY(), cur.pulseScale(), cur.repeatTile(), cur.tintRgb()));
            });
            ovBox.setHint(Component.literal("builtin:monster_blood"));
            addScrollWidget(Button.builder(Component.translatable("gui.frontmine.postfx.editor.btn.builtin"), b -> {
                final String nextId = nextBuiltInOverlay(ov.overlayId());
                updateOverlay(idx, cur -> new PostFxOverlayLayer(nextId, cur.opacity(), cur.blendMode(),
                        cur.scale(), cur.scrollX(), cur.scrollY(), cur.pulseScale(), cur.repeatTile(), cur.tintRgb()));
                this.rebuildWidgets();
            }).bounds(x + idW + 2, cy, pickW, 15).build());
            addScrollWidget(Button.builder(Component.literal("x"), b -> {
                removeOverlay(idx);
                this.rebuildWidgets();
            }).bounds(x + w - rmW, cy, rmW, 15).build());
            cy += 18;

            final int half = (w - 4) / 2;
            addScrollWidget(Button.builder(
                            Component.translatable("gui.frontmine.postfx.editor.blend",
                                    Component.translatable(ov.blendMode().langKey())),
                            b -> {
                                updateOverlay(idx, cur -> new PostFxOverlayLayer(cur.overlayId(), cur.opacity(),
                                        nextBlendMode(cur.blendMode()), cur.scale(), cur.scrollX(), cur.scrollY(),
                                        cur.pulseScale(), cur.repeatTile(), cur.tintRgb()));
                                this.rebuildWidgets();
                            })
                    .bounds(x, cy, half, 15).build());
            addScrollWidget(Button.builder(
                            Component.translatable(ov.repeatTile()
                                    ? "gui.frontmine.postfx.editor.tile.repeat"
                                    : "gui.frontmine.postfx.editor.tile.clamp"),
                            b -> {
                                updateOverlay(idx, cur -> new PostFxOverlayLayer(cur.overlayId(), cur.opacity(),
                                        cur.blendMode(), cur.scale(), cur.scrollX(), cur.scrollY(),
                                        cur.pulseScale(), !cur.repeatTile(), cur.tintRgb()));
                                this.rebuildWidgets();
                            })
                    .bounds(x + half + 4, cy, w - half - 4, 15).build());
            cy += 18;

            cy = addSlider(x, cy, w, 0.0, 1.0, ov.opacity(),
                    v -> Component.translatable("gui.frontmine.postfx.editor.opacity", Math.round(v * 100.0)),
                    v -> updateOverlay(idx, cur -> new PostFxOverlayLayer(cur.overlayId(), (float) v, cur.blendMode(),
                            cur.scale(), cur.scrollX(), cur.scrollY(), cur.pulseScale(), cur.repeatTile(), cur.tintRgb())));
            cy = addSlider(x, cy, w, 0.25, 4.0, ov.scale(),
                    v -> Component.translatable("gui.frontmine.postfx.editor.scale", fmt2(v)),
                    v -> updateOverlay(idx, cur -> new PostFxOverlayLayer(cur.overlayId(), cur.opacity(), cur.blendMode(),
                            (float) v, cur.scrollX(), cur.scrollY(), cur.pulseScale(), cur.repeatTile(), cur.tintRgb())));
            cy = addSlider(x, cy, w, -3.0, 3.0, ov.scrollX(),
                    v -> Component.translatable("gui.frontmine.postfx.editor.scroll_x", fmt2(v)),
                    v -> updateOverlay(idx, cur -> new PostFxOverlayLayer(cur.overlayId(), cur.opacity(), cur.blendMode(),
                            cur.scale(), (float) v, cur.scrollY(), cur.pulseScale(), cur.repeatTile(), cur.tintRgb())));
            cy = addSlider(x, cy, w, -3.0, 3.0, ov.scrollY(),
                    v -> Component.translatable("gui.frontmine.postfx.editor.scroll_y", fmt2(v)),
                    v -> updateOverlay(idx, cur -> new PostFxOverlayLayer(cur.overlayId(), cur.opacity(), cur.blendMode(),
                            cur.scale(), cur.scrollX(), (float) v, cur.pulseScale(), cur.repeatTile(), cur.tintRgb())));
            cy = addSlider(x, cy, w, 0.0, 0.5, ov.pulseScale(),
                    v -> Component.translatable("gui.frontmine.postfx.editor.pulse", fmt2(v)),
                    v -> updateOverlay(idx, cur -> new PostFxOverlayLayer(cur.overlayId(), cur.opacity(), cur.blendMode(),
                            cur.scale(), cur.scrollX(), cur.scrollY(), (float) v, cur.repeatTile(), cur.tintRgb())));
            cy += 2;
        }
        if (overlays.size() < PostFxOverlayLayer.MAX_OVERLAYS) {
            addScrollWidget(Button.builder(Component.translatable("gui.frontmine.postfx.editor.btn.add_overlay"), b -> {
                final List<PostFxOverlayLayer> next = new ArrayList<>(this.draft.overlays());
                next.add(new PostFxOverlayLayer(PostFxOverlayLayer.BUILTIN_MONSTER_BLOOD, 0.8f,
                        PostFxBlendMode.NORMAL, 1.0f, 0.0f, 0.0f, 0.0f, false, 0xFFFFFF));
                setDraft(withOverlays(this.draft, next));
                this.rebuildWidgets();
            }).bounds(x, cy, w, 16).build());
            cy += 20;
        }

        // ── Math Modulators ──
        cy = addSection(x, cy, "gui.frontmine.postfx.editor.sec.modulators");
        final List<PostFxModulator> mods = d.modulators();
        for (int i = 0; i < mods.size(); i++) {
            final int idx = i;
            final PostFxModulator m = mods.get(i);
            final int rmW = 20;
            final int half = (w - rmW - 4) / 2;
            addScrollWidget(Button.builder(Component.literal(m.target().serializedName()), b -> {
                final PostFxModulator.Target[] ts = PostFxModulator.Target.values();
                final PostFxModulator.Target nextT = ts[(m.target().ordinal() + 1) % ts.length];
                updateModulator(idx, cur -> new PostFxModulator(nextT, cur.waveform(),
                        cur.speedHz(), cur.minVal(), cur.maxVal(), cur.phase(), cur.duty()));
                this.rebuildWidgets();
            }).bounds(x, cy, half, 15).build());
            addScrollWidget(Button.builder(Component.literal(m.waveform().serializedName()), b -> {
                final PostFxModulator.Waveform[] ws = PostFxModulator.Waveform.values();
                final PostFxModulator.Waveform nextW = ws[(m.waveform().ordinal() + 1) % ws.length];
                updateModulator(idx, cur -> new PostFxModulator(cur.target(), nextW,
                        cur.speedHz(), cur.minVal(), cur.maxVal(), cur.phase(), cur.duty()));
                this.rebuildWidgets();
            }).bounds(x + half + 2, cy, w - rmW - half - 4, 15).build());
            addScrollWidget(Button.builder(Component.literal("x"), b -> {
                removeModulator(idx);
                this.rebuildWidgets();
            }).bounds(x + w - rmW, cy, rmW, 15).build());
            cy += 18;

            cy = addSlider(x, cy, w, 0.05, 10.0, m.speedHz(),
                    v -> Component.translatable("gui.frontmine.postfx.editor.mod_speed", fmt2(v)),
                    v -> updateModulator(idx, cur -> new PostFxModulator(cur.target(), cur.waveform(),
                            (float) v, cur.minVal(), cur.maxVal(), cur.phase(), cur.duty())));
            cy = addSlider(x, cy, w, -2.0, 2.0, m.minVal(),
                    v -> Component.translatable("gui.frontmine.postfx.editor.mod_min", fmt2(v)),
                    v -> updateModulator(idx, cur -> new PostFxModulator(cur.target(), cur.waveform(),
                            cur.speedHz(), (float) v, cur.maxVal(), cur.phase(), cur.duty())));
            cy = addSlider(x, cy, w, -2.0, 2.0, m.maxVal(),
                    v -> Component.translatable("gui.frontmine.postfx.editor.mod_max", fmt2(v)),
                    v -> updateModulator(idx, cur -> new PostFxModulator(cur.target(), cur.waveform(),
                            cur.speedHz(), cur.minVal(), (float) v, cur.phase(), cur.duty())));
            cy += 2;
        }
        if (mods.size() < PostFxModulator.MAX_MODULATORS) {
            addScrollWidget(Button.builder(Component.translatable("gui.frontmine.postfx.editor.btn.add_mod"), b -> {
                final List<PostFxModulator> next = new ArrayList<>(this.draft.modulators());
                next.add(new PostFxModulator(PostFxModulator.Target.VIGNETTE_INTENSITY,
                        PostFxModulator.Waveform.SINE, 1.0f, 0.25f, 0.85f, 0.0f, 0.5f));
                setDraft(withModulators(this.draft, next));
                this.rebuildWidgets();
            }).bounds(x, cy, w, 16).build());
            cy += 20;
        }

        // ── Custom GLSL Shader ──
        cy = addSection(x, cy, "gui.frontmine.postfx.editor.sec.custom_shader");
        final EditBox shaderBox = addEditBox(x, cy, w, 16, d.customShaderId(), PostFxPreset.MAX_ID_LEN, s -> {
            if (!s.equals(this.draft.customShaderId())) {
                setDraft(this.draft.toBuilder().customShaderId(s).build());
            }
        });
        shaderBox.setHint(Component.translatable("gui.frontmine.postfx.editor.custom_shader.hint"));
        cy += 20;

        cy = addSlider(x, cy, w, -10.0, 10.0, d.customParam1(),
                v -> Component.translatable("gui.frontmine.postfx.editor.custom_param", 1, fmt2(v)),
                v -> setDraft(this.draft.toBuilder().customParam1((float) v).build()));
        cy = addSlider(x, cy, w, -10.0, 10.0, d.customParam2(),
                v -> Component.translatable("gui.frontmine.postfx.editor.custom_param", 2, fmt2(v)),
                v -> setDraft(this.draft.toBuilder().customParam2((float) v).build()));
        cy = addSlider(x, cy, w, -10.0, 10.0, d.customParam3(),
                v -> Component.translatable("gui.frontmine.postfx.editor.custom_param", 3, fmt2(v)),
                v -> setDraft(this.draft.toBuilder().customParam3((float) v).build()));
        cy = addSlider(x, cy, w, -10.0, 10.0, d.customParam4(),
                v -> Component.translatable("gui.frontmine.postfx.editor.custom_param", 4, fmt2(v)),
                v -> setDraft(this.draft.toBuilder().customParam4((float) v).build()));
        cy = addColorRow(x, cy, w, d.customColor(), rgb -> {
            setDraft(this.draft.toBuilder().customColor(rgb).build());
            this.rebuildWidgets();
        }, rgb -> setDraft(this.draft.toBuilder().customColor(rgb).build()));

        return cy;
    }

    // ------------------------------------------------------------------
    // Tab 4: Standalone Targeted VFX Apply (no Visual Field block or commands)
    // ------------------------------------------------------------------

    private int buildApplyTab(final int x, int cy, final int w) {
        // Mode toggle: Direct Player Apply vs Entity/Player/Tag/Team Proximity Aura
        addScrollWidget(Button.builder(
                        Component.translatable(this.applyAuraMode
                                        ? "gui.frontmine.postfx.editor.apply.mode.aura"
                                        : "gui.frontmine.postfx.editor.apply.mode.direct")
                                .withStyle(this.applyAuraMode ? ChatFormatting.AQUA : ChatFormatting.GOLD),
                        b -> {
                            this.applyAuraMode = !this.applyAuraMode;
                            this.scrollOffset = 0;
                            this.rebuildWidgets();
                        })
                .bounds(x, cy, w, 16).build());
        cy += 19;

        if (this.applyAuraMode) {
            return buildApplyAuraTab(x, cy, w);
        }

        cy = addSection(x, cy, "gui.frontmine.postfx.editor.sec.apply");

        // Currently selected Preset ID display
        this.sectionLabels.add(new SectionLabel(x, cy + 2,
                Component.translatable("gui.frontmine.postfx.editor.apply.preset",
                        Component.literal(this.draft.id()).withStyle(ChatFormatting.YELLOW))));
        cy += 14;

        // Target EditBox + quick target buttons (@s | @a | tag:)
        final EditBox targetBox = addEditBox(x, cy, w, 16, this.applyTarget,
                C2SApplyTargetPostFxPacket.MAX_TARGET_LEN,
                s -> this.applyTarget = s == null ? "" : s);
        targetBox.setHint(Component.translatable("gui.frontmine.postfx.editor.apply.target.hint"));
        cy += 19;

        final int qW = (w - 4) / 3;
        final int qLastW = w - (qW + 2) * 2;
        addScrollWidget(Button.builder(Component.literal("@s"), b -> {
            this.applyTarget = "@s";
            this.rebuildWidgets();
        }).bounds(x, cy, qW, 15).build());
        addScrollWidget(Button.builder(Component.literal("@a"), b -> {
            this.applyTarget = "@a";
            this.rebuildWidgets();
        }).bounds(x + qW + 2, cy, qW, 15).build());
        addScrollWidget(Button.builder(Component.literal("tag:"), b -> {
            if (!this.applyTarget.startsWith("tag:")) {
                this.applyTarget = "tag:";
            }
            this.rebuildWidgets();
        }).bounds(x + (qW + 2) * 2, cy, qLastW, 15).build());
        cy += 19;

        // Layer ID EditBox
        cy = addSection(x, cy, "gui.frontmine.postfx.editor.apply.layer_sec");
        final EditBox layerBox = addEditBox(x, cy, w, 16, this.applyLayerId,
                PlayerEffectLayer.MAX_LAYER_ID_LEN,
                s -> this.applyLayerId = s == null ? "" : s);
        layerBox.setHint(Component.translatable("gui.frontmine.postfx.editor.apply.layer.hint"));
        cy += 20;

        // Infinite toggle + conditional Duration slider (20..12000 ticks = 1s..10m)
        addScrollWidget(Button.builder(
                        Component.translatable(this.applyInfinite
                                        ? "gui.frontmine.postfx.editor.apply.infinite.on"
                                        : "gui.frontmine.postfx.editor.apply.infinite.off")
                                .withStyle(this.applyInfinite ? ChatFormatting.AQUA : ChatFormatting.YELLOW),
                        b -> {
                            this.applyInfinite = !this.applyInfinite;
                            this.rebuildWidgets();
                        })
                .bounds(x, cy, w, 16).build());
        cy += 19;

        if (!this.applyInfinite) {
            cy = addSlider(x, cy, w, 20.0, 12000.0, this.applyDurationTicks,
                    v -> {
                        final int ticks = Mth.clamp((int) Math.round(v / 20.0) * 20, 20, 12000);
                        return Component.translatable("gui.frontmine.postfx.editor.apply.duration",
                                ticks, formatDuration(ticks));
                    },
                    v -> this.applyDurationTicks = Mth.clamp((int) Math.round(v / 20.0) * 20, 20, 12000));
        }

        // Fade In (0..200 ticks), Fade Out (0..200 ticks), Strength (0..100%)
        cy = addSlider(x, cy, w, 0.0, 200.0, this.applyFadeInTicks,
                v -> {
                    final int t = Mth.clamp((int) Math.round(v), 0, 200);
                    return Component.translatable("gui.frontmine.postfx.editor.apply.fade_in", t, fmt1(t / 20.0));
                },
                v -> this.applyFadeInTicks = Mth.clamp((int) Math.round(v), 0, 200));
        cy = addSlider(x, cy, w, 0.0, 200.0, this.applyFadeOutTicks,
                v -> {
                    final int t = Mth.clamp((int) Math.round(v), 0, 200);
                    return Component.translatable("gui.frontmine.postfx.editor.apply.fade_out", t, fmt1(t / 20.0));
                },
                v -> this.applyFadeOutTicks = Mth.clamp((int) Math.round(v), 0, 200));
        cy = addSlider(x, cy, w, 0.0, 1.0, this.applyStrength,
                v -> Component.translatable("gui.frontmine.postfx.editor.apply.strength", Math.round(v * 100.0)),
                v -> this.applyStrength = (float) Mth.clamp(v, 0.0, 1.0));

        // Action buttons: Apply to Targets, Clear Layer, Clear All VFX
        cy += 3;
        addScrollWidget(Button.builder(
                        Component.translatable("gui.frontmine.postfx.editor.apply.btn.apply")
                                .withStyle(ChatFormatting.GREEN),
                        b -> actionApplyToTargets())
                .bounds(x, cy, w, 18).build());
        cy += 21;

        final int half = (w - 4) / 2;
        addScrollWidget(Button.builder(
                        Component.translatable("gui.frontmine.postfx.editor.apply.btn.clear_layer")
                                .withStyle(ChatFormatting.YELLOW),
                        b -> actionClearTargetLayer())
                .bounds(x, cy, half, 16).build());
        addScrollWidget(Button.builder(
                        Component.translatable("gui.frontmine.postfx.editor.apply.btn.clear_all")
                                .withStyle(ChatFormatting.RED),
                        b -> actionClearAllTargetVfx())
                .bounds(x + half + 4, cy, w - half - 4, 16).build());
        cy += 20;

        return cy;
    }

    private int buildApplyAuraTab(final int x, int cy, final int w) {
        cy = addSection(x, cy, "gui.frontmine.postfx.editor.aura.sec");

        // Currently selected Preset ID display
        this.sectionLabels.add(new SectionLabel(x, cy + 2,
                Component.translatable("gui.frontmine.postfx.editor.apply.preset",
                        Component.literal(this.draft.id()).withStyle(ChatFormatting.YELLOW))));
        cy += 14;

        // Aura ID EditBox
        cy = addSection(x, cy, "gui.frontmine.postfx.editor.aura.id_sec");
        final EditBox auraIdBox = addEditBox(x, cy, w, 16, this.auraId,
                C2SManageAuraPacket.MAX_AURA_ID_LEN,
                s -> this.auraId = s == null ? "" : s);
        auraIdBox.setHint(Component.translatable("gui.frontmine.postfx.editor.aura.id.hint"));
        cy += 19;

        // Anchor EditBox + quick prefix buttons (@s -> local player name, tag:, team:)
        cy = addSection(x, cy, "gui.frontmine.postfx.editor.aura.anchor_sec");
        final EditBox anchorBox = addEditBox(x, cy, w, 16, this.auraAnchor,
                C2SManageAuraPacket.MAX_TARGET_LEN,
                s -> this.auraAnchor = s == null ? "" : s);
        anchorBox.setHint(Component.translatable("gui.frontmine.postfx.editor.aura.anchor.hint"));
        cy += 19;

        final int qW = (w - 4) / 3;
        final int qLastW = w - (qW + 2) * 2;
        addScrollWidget(Button.builder(Component.literal("@s"), b -> {
            final Minecraft mc = Minecraft.getInstance();
            if (mc.player != null) {
                final String selfName = mc.player.getGameProfile().getName();
                if (selfName != null && !selfName.isBlank()) {
                    this.auraAnchor = selfName;
                }
            }
            this.rebuildWidgets();
        }).bounds(x, cy, qW, 15).build());
        addScrollWidget(Button.builder(Component.literal("tag:"), b -> {
            if (!this.auraAnchor.regionMatches(true, 0, "tag:", 0, 4)) {
                this.auraAnchor = "tag:";
            }
            this.rebuildWidgets();
        }).bounds(x + qW + 2, cy, qW, 15).build());
        addScrollWidget(Button.builder(Component.literal("team:"), b -> {
            if (!this.auraAnchor.regionMatches(true, 0, "team:", 0, 5)) {
                this.auraAnchor = "team:";
            }
            this.rebuildWidgets();
        }).bounds(x + (qW + 2) * 2, cy, qLastW, 15).build());
        cy += 19;

        // Radius (1..256 bl), Feather (0..64 bl), Fade In (0..200t), Fade Out (0..200t), Strength (0..100%)
        cy = addSlider(x, cy, w, 1.0, 256.0, this.auraRadius,
                v -> Component.translatable("gui.frontmine.postfx.editor.aura.radius", (int) Math.round(v)),
                v -> this.auraRadius = (float) Mth.clamp(Math.round(v), 1, 256));
        cy = addSlider(x, cy, w, 0.0, 64.0, this.auraFeather,
                v -> Component.translatable("gui.frontmine.postfx.editor.aura.feather", (int) Math.round(v)),
                v -> this.auraFeather = (float) Mth.clamp(Math.round(v), 0, 64));
        cy = addSlider(x, cy, w, 0.0, 200.0, this.auraFadeInTicks,
                v -> {
                    final int t = Mth.clamp((int) Math.round(v), 0, 200);
                    return Component.translatable("gui.frontmine.postfx.editor.apply.fade_in", t, fmt1(t / 20.0));
                },
                v -> this.auraFadeInTicks = Mth.clamp((int) Math.round(v), 0, 200));
        cy = addSlider(x, cy, w, 0.0, 200.0, this.auraFadeOutTicks,
                v -> {
                    final int t = Mth.clamp((int) Math.round(v), 0, 200);
                    return Component.translatable("gui.frontmine.postfx.editor.apply.fade_out", t, fmt1(t / 20.0));
                },
                v -> this.auraFadeOutTicks = Mth.clamp((int) Math.round(v), 0, 200));
        cy = addSlider(x, cy, w, 0.0, 1.0, this.auraStrength,
                v -> Component.translatable("gui.frontmine.postfx.editor.apply.strength", Math.round(v * 100.0)),
                v -> this.auraStrength = (float) Mth.clamp(v, 0.0, 1.0));

        // Affect Self toggle
        addScrollWidget(Button.builder(
                        Component.translatable(this.auraAffectSelf
                                        ? "gui.frontmine.postfx.editor.aura.affect_self.on"
                                        : "gui.frontmine.postfx.editor.aura.affect_self.off")
                                .withStyle(this.auraAffectSelf ? ChatFormatting.GREEN : ChatFormatting.GOLD),
                        b -> {
                            this.auraAffectSelf = !this.auraAffectSelf;
                            this.rebuildWidgets();
                        })
                .bounds(x, cy, w, 16).build());
        cy += 20;

        // Action buttons: Save Proximity Aura & Remove Aura
        cy += 2;
        addScrollWidget(Button.builder(
                        Component.translatable("gui.frontmine.postfx.editor.aura.btn.save")
                                .withStyle(ChatFormatting.GREEN),
                        b -> actionSaveAura())
                .bounds(x, cy, w, 18).build());
        cy += 21;

        addScrollWidget(Button.builder(
                        Component.translatable("gui.frontmine.postfx.editor.aura.btn.remove")
                                .withStyle(ChatFormatting.RED),
                        b -> actionRemoveAura())
                .bounds(x, cy, w, 16).build());
        cy += 20;

        return cy;
    }

    // ------------------------------------------------------------------
    // Actions
    // ------------------------------------------------------------------

    private void cyclePreset(final int dir) {
        final List<PostFxPreset> all = sortedPresets();
        if (all.isEmpty()) {
            return;
        }
        int cur = 0;
        for (int i = 0; i < all.size(); i++) {
            if (all.get(i).id().equals(this.selectedId)) {
                cur = i;
                break;
            }
        }
        final int next = (cur + dir + all.size()) % all.size();
        final PostFxPreset chosen = all.get(next);
        this.selectedId = chosen.id();
        this.draft = chosen;
        this.scrollOffset = 0;
        syncPreview();
        this.rebuildWidgets();
    }

    private boolean canMutate() {
        final Minecraft mc = Minecraft.getInstance();
        return mc.player != null && EditorPermissions.canUseEditor(mc.player);
    }

    private void actionNewPreset() {
        if (!canMutate()) {
            this.onClose();
            return;
        }
        final String id = uniqueId("custom");
        final PostFxPreset fresh = PostFxPreset.builder(id)
                .displayName("Custom " + id.substring(Math.max(0, id.lastIndexOf('_') + 1)))
                .builtIn(false)
                .build();
        this.selectedId = fresh.id();
        this.draft = fresh;
        ClientPostFxManager.onPresetUpsert(fresh);
        PostFxNetwork.CHANNEL.sendToServer(C2SPresetEditPacket.upsert(fresh));
        showStatus(Component.translatable("gui.frontmine.postfx.editor.status.created", fresh.id()), 0xFF55FF55);
        this.scrollOffset = 0;
        syncPreview();
        this.rebuildWidgets();
    }

    private void actionClonePreset() {
        if (!canMutate()) {
            this.onClose();
            return;
        }
        final String dstId = uniqueId(this.draft.id() + "_copy");
        final PostFxPreset cloned = this.draft.toBuilder()
                .id(dstId)
                .displayName(this.draft.displayName() + " Copy")
                .builtIn(false)
                .build();
        this.selectedId = cloned.id();
        this.draft = cloned;
        ClientPostFxManager.onPresetUpsert(cloned);
        PostFxNetwork.CHANNEL.sendToServer(C2SPresetEditPacket.upsert(cloned));
        showStatus(Component.translatable("gui.frontmine.postfx.editor.status.cloned", dstId), 0xFF88DDFF);
        syncPreview();
        this.rebuildWidgets();
    }

    private void actionDeletePreset() {
        if (!canMutate()) {
            this.onClose();
            return;
        }
        final String id = this.draft.id();
        PostFxNetwork.CHANNEL.sendToServer(C2SPresetEditPacket.delete(id));
        final PostFxPreset builtIn = BuiltInPresets.get(id);
        if (builtIn != null) {
            this.draft = builtIn;
            ClientPostFxManager.onPresetUpsert(builtIn);
            showStatus(Component.translatable("gui.frontmine.postfx.editor.status.reverted", id), 0xFFFFDD66);
        } else {
            ClientPostFxManager.onPresetRemove(id);
            final PostFxPreset next = resolveInitialPreset(null);
            this.selectedId = next.id();
            this.draft = next;
            showStatus(Component.translatable("gui.frontmine.postfx.editor.status.deleted", id), 0xFFFF8866);
        }
        syncPreview();
        this.rebuildWidgets();
    }

    private void actionCopy() {
        final String encoded = PostFxClipboard.serialize(this.draft);
        Minecraft.getInstance().keyboardHandler.setClipboard(encoded);
        showStatus(Component.translatable("gui.frontmine.postfx.editor.status.copied"), 0xFF88DDFF);
    }

    private void actionPaste() {
        final String raw = Minecraft.getInstance().keyboardHandler.getClipboard();
        final PostFxPreset parsed = PostFxClipboard.parse(this.draft.id(), raw);
        if (parsed == null) {
            showStatus(Component.translatable("gui.frontmine.postfx.editor.status.paste_invalid"), 0xFFFF6666);
            return;
        }
        final PostFxPreset applied = parsed.toBuilder()
                .id(this.draft.id())
                .builtIn(BuiltInPresets.get(this.draft.id()) != null)
                .build();
        setDraft(applied);
        showStatus(Component.translatable("gui.frontmine.postfx.editor.status.pasted"), 0xFF55FF55);
        this.rebuildWidgets();
    }

    private void actionSave() {
        if (!canMutate()) {
            this.onClose();
            return;
        }
        final PostFxPreset clean = this.draft.sanitized();
        this.draft = clean;
        ClientPostFxManager.onPresetUpsert(clean);
        PostFxNetwork.CHANNEL.sendToServer(C2SPresetEditPacket.upsert(clean));
        showStatus(Component.translatable("gui.frontmine.postfx.editor.status.saved", clean.id()), 0xFF55FF55);
    }

    private void actionReset() {
        final PostFxPreset serverCopy = ClientPostFxManager.getPreset(this.selectedId);
        if (serverCopy != null) {
            this.draft = serverCopy;
            syncPreview();
            showStatus(Component.translatable("gui.frontmine.postfx.editor.status.reset"), 0xFFFFDD66);
            this.rebuildWidgets();
        }
    }

    private void actionApplyToTargets() {
        if (!canMutate()) {
            this.onClose();
            return;
        }
        final String target = this.applyTarget == null ? "" : this.applyTarget.trim();
        if (target.isEmpty()) {
            showStatus(Component.translatable("gui.frontmine.postfx.editor.apply.status.no_target"), 0xFFFF6666);
            return;
        }
        final String layer = (this.applyLayerId == null || this.applyLayerId.isBlank())
                ? "gui_vfx"
                : this.applyLayerId.trim();
        final int duration = this.applyInfinite
                ? -1
                : Mth.clamp(this.applyDurationTicks, 20, 12000);
        PostFxNetwork.CHANNEL.sendToServer(C2SApplyTargetPostFxPacket.applyPreset(
                target,
                layer,
                this.draft.id(),
                duration,
                Mth.clamp(this.applyFadeInTicks, 0, 200),
                Mth.clamp(this.applyFadeOutTicks, 0, 200),
                Mth.clamp(this.applyStrength, 0.0f, 1.0f)
        ));
        showStatus(Component.translatable("gui.frontmine.postfx.editor.apply.status.applied",
                this.draft.id(), target), 0xFF55FF55);
    }

    private void actionClearTargetLayer() {
        if (!canMutate()) {
            this.onClose();
            return;
        }
        final String target = this.applyTarget == null ? "" : this.applyTarget.trim();
        if (target.isEmpty()) {
            showStatus(Component.translatable("gui.frontmine.postfx.editor.apply.status.no_target"), 0xFFFF6666);
            return;
        }
        final String layer = (this.applyLayerId == null || this.applyLayerId.isBlank())
                ? "gui_vfx"
                : this.applyLayerId.trim();
        PostFxNetwork.CHANNEL.sendToServer(C2SApplyTargetPostFxPacket.clearLayer(
                target, layer, Mth.clamp(this.applyFadeOutTicks, 0, 200)));
        showStatus(Component.translatable("gui.frontmine.postfx.editor.apply.status.cleared_layer",
                layer, target), 0xFFFFDD66);
    }

    private void actionClearAllTargetVfx() {
        if (!canMutate()) {
            this.onClose();
            return;
        }
        final String target = this.applyTarget == null ? "" : this.applyTarget.trim();
        if (target.isEmpty()) {
            showStatus(Component.translatable("gui.frontmine.postfx.editor.apply.status.no_target"), 0xFFFF6666);
            return;
        }
        PostFxNetwork.CHANNEL.sendToServer(C2SApplyTargetPostFxPacket.clearAll(
                target, Mth.clamp(this.applyFadeOutTicks, 0, 200)));
        showStatus(Component.translatable("gui.frontmine.postfx.editor.apply.status.cleared_all",
                target), 0xFFFF8866);
    }

    private void actionSaveAura() {
        if (!canMutate()) {
            this.onClose();
            return;
        }
        final String id = this.auraId == null ? "" : this.auraId.trim();
        if (id.isEmpty()) {
            showStatus(Component.translatable("gui.frontmine.postfx.editor.aura.status.no_id"), 0xFFFF6666);
            return;
        }
        final String anchor = this.auraAnchor == null ? "" : this.auraAnchor.trim();
        if (anchor.isEmpty()) {
            showStatus(Component.translatable("gui.frontmine.postfx.editor.aura.status.no_anchor"), 0xFFFF6666);
            return;
        }
        PostFxNetwork.CHANNEL.sendToServer(C2SManageAuraPacket.upsert(
                id,
                anchor,
                this.draft.id(),
                Mth.clamp(this.auraRadius, 1.0f, 256.0f),
                Mth.clamp(this.auraFeather, 0.0f, 64.0f),
                Mth.clamp(this.auraFadeInTicks, 0, 200),
                Mth.clamp(this.auraFadeOutTicks, 0, 200),
                Mth.clamp(this.auraStrength, 0.0f, 1.0f),
                this.auraAffectSelf
        ));
        showStatus(Component.translatable("gui.frontmine.postfx.editor.aura.status.saved",
                id, anchor), 0xFF55FF55);
    }

    private void actionRemoveAura() {
        if (!canMutate()) {
            this.onClose();
            return;
        }
        final String id = this.auraId == null ? "" : this.auraId.trim();
        if (id.isEmpty()) {
            showStatus(Component.translatable("gui.frontmine.postfx.editor.aura.status.no_id"), 0xFFFF6666);
            return;
        }
        PostFxNetwork.CHANNEL.sendToServer(C2SManageAuraPacket.remove(id));
        showStatus(Component.translatable("gui.frontmine.postfx.editor.aura.status.removed",
                id), 0xFFFF8866);
    }

    private static String formatDuration(final int ticks) {
        final int totalSec = Math.max(1, ticks / 20);
        final int mins = totalSec / 60;
        final int secs = totalSec % 60;
        if (mins <= 0) {
            return secs + "s";
        }
        return secs == 0 ? (mins + "m") : (mins + "m " + secs + "s");
    }

    private static String uniqueId(final String base) {
        final String cleanBase = PostFxPreset.sanitizeId(base);
        final String stem = cleanBase.isEmpty() ? "custom" : cleanBase;
        for (int n = 1; n <= 999; n++) {
            final String candidate = stem + "_" + n;
            if (ClientPostFxManager.getPreset(candidate) == null && BuiltInPresets.get(candidate) == null) {
                return candidate;
            }
        }
        return stem + "_" + (System.currentTimeMillis() % 10000L);
    }

    private static PostFxPreset withOverlays(final PostFxPreset base, final List<PostFxOverlayLayer> list) {
        final PostFxPreset.Builder b = base.toBuilder().clearOverlays();
        for (final PostFxOverlayLayer layer : list) {
            b.addOverlay(layer);
        }
        return b.build();
    }

    private static PostFxPreset withModulators(final PostFxPreset base, final List<PostFxModulator> list) {
        final PostFxPreset.Builder b = base.toBuilder().clearModulators();
        for (final PostFxModulator mod : list) {
            b.addModulator(mod);
        }
        return b.build();
    }

    private void updateOverlay(final int idx, final java.util.function.UnaryOperator<PostFxOverlayLayer> fn) {
        final List<PostFxOverlayLayer> next = new ArrayList<>(this.draft.overlays());
        if (idx >= 0 && idx < next.size()) {
            next.set(idx, fn.apply(next.get(idx)).sanitized());
            setDraft(withOverlays(this.draft, next));
        }
    }

    private void removeOverlay(final int idx) {
        final List<PostFxOverlayLayer> next = new ArrayList<>(this.draft.overlays());
        if (idx >= 0 && idx < next.size()) {
            next.remove(idx);
            setDraft(withOverlays(this.draft, next));
        }
    }

    private void updateModulator(final int idx, final java.util.function.UnaryOperator<PostFxModulator> fn) {
        final List<PostFxModulator> next = new ArrayList<>(this.draft.modulators());
        if (idx >= 0 && idx < next.size()) {
            next.set(idx, fn.apply(next.get(idx)).sanitized());
            setDraft(withModulators(this.draft, next));
        }
    }

    private void removeModulator(final int idx) {
        final List<PostFxModulator> next = new ArrayList<>(this.draft.modulators());
        if (idx >= 0 && idx < next.size()) {
            next.remove(idx);
            setDraft(withModulators(this.draft, next));
        }
    }

    private static PostFxBlendMode nextBlendMode(final PostFxBlendMode cur) {
        final PostFxBlendMode[] all = PostFxBlendMode.values();
        return all[(cur.ordinal() + 1) % all.length];
    }

    private static String nextBuiltInOverlay(final String current) {
        final List<String> ids = PostFxOverlayLayer.BUILTIN_OVERLAY_IDS;
        final int idx = ids.indexOf(current);
        return ids.get((idx + 1) % ids.size());
    }

    // ------------------------------------------------------------------
    // Widget Builders & Viewport Visibility
    // ------------------------------------------------------------------

    private int addSection(final int x, final int cy, final String langKey) {
        this.sectionLabels.add(new SectionLabel(x, cy + 3, Component.translatable(langKey)));
        return cy + 15;
    }

    private <T extends AbstractWidget> T addScrollWidget(final T widget) {
        final boolean visible = widget.getY() >= viewTop() && (widget.getY() + widget.getHeight()) <= viewBottom();
        widget.visible = visible;
        return this.addRenderableWidget(widget);
    }

    private EditBox addEditBox(final int x, final int y, final int w, final int h,
                               final String initial, final int maxLen,
                               final java.util.function.Consumer<String> onChange) {
        final EditBox box = new EditBox(this.font, x, y, w, h, Component.empty());
        box.setMaxLength(maxLen);
        box.setValue(initial == null ? "" : initial);
        box.setResponder(onChange);
        this.trackedBoxes.add(box);
        return addScrollWidget(box);
    }

    private int addSlider(final int x, final int y, final int w, final double min, final double max,
                          final double current, final DoubleFunction<Component> labelFn,
                          final DoubleConsumer onChange) {
        addScrollWidget(new ValueSlider(x, y, w, 16, min, max, current, labelFn, onChange));
        return y + 19;
    }

    private int addRgbTriplet(final int x, final int y, final int third, final int w, final String tag,
                              final double min, final double max, final float r, final float g, final float b,
                              final DoubleConsumer onR, final DoubleConsumer onG, final DoubleConsumer onB) {
        addScrollWidget(new ValueSlider(x, y, third, 15, min, max, r,
                v -> Component.literal(tag + "R " + fmt2(v)), onR));
        addScrollWidget(new ValueSlider(x + third + 2, y, third, 15, min, max, g,
                v -> Component.literal(tag + "G " + fmt2(v)), onG));
        addScrollWidget(new ValueSlider(x + (third + 2) * 2, y, w - (third + 2) * 2, 15, min, max, b,
                v -> Component.literal(tag + "B " + fmt2(v)), onB));
        return y + 18;
    }

    private int addColorRow(final int x, final int y, final int w, final int currentRgb,
                            final java.util.function.IntConsumer onSwatchClick,
                            final java.util.function.IntConsumer onHexType) {
        final int hexW = 66;
        final EditBox hexBox = addEditBox(x, y, hexW, 15, String.format(Locale.ROOT, "#%06X", currentRgb & 0xFFFFFF), 7,
                s -> {
                    final String clean = s.startsWith("#") ? s.substring(1) : s;
                    if (clean.length() == 6) {
                        final int parsed = PostFxClipboard.parseHex(clean, -1);
                        if (parsed >= 0) {
                            onHexType.accept(parsed);
                        }
                    }
                });
        hexBox.setHint(Component.literal("#RRGGBB"));
        final int swStart = x + hexW + 4;
        final int avail = w - hexW - 4;
        final int swW = Math.max(12, (avail - (QUICK_SWATCHES.length - 1) * 2) / QUICK_SWATCHES.length);
        for (int i = 0; i < QUICK_SWATCHES.length; i++) {
            final int col = QUICK_SWATCHES[i];
            addScrollWidget(new SwatchButton(swStart + i * (swW + 2), y, swW, 15, col,
                    (currentRgb & 0xFFFFFF) == col, () -> onSwatchClick.accept(col)));
        }
        return y + 19;
    }

    // ------------------------------------------------------------------
    // Lifecycle, Input & Rendering
    // ------------------------------------------------------------------

    @Override
    public void tick() {
        super.tick();
        final Minecraft mc = Minecraft.getInstance();
        if (mc.player == null || !EditorPermissions.canUseEditor(mc.player)) {
            this.onClose();
            return;
        }
        for (final EditBox box : this.trackedBoxes) {
            box.tick();
        }
    }

    @Override
    public boolean mouseScrolled(final double mouseX, final double mouseY, final double delta) {
        final int px = panelX();
        if (mouseX >= px && mouseX <= px + panelW() && mouseY >= viewTop() && mouseY <= viewBottom()) {
            final int maxScroll = Math.max(0, this.contentHeight - viewHeight());
            if (maxScroll > 0) {
                final int next = Mth.clamp(this.scrollOffset - (int) Math.round(delta * 22.0), 0, maxScroll);
                if (next != this.scrollOffset) {
                    this.scrollOffset = next;
                    this.rebuildWidgets();
                    return true;
                }
            }
        }
        return super.mouseScrolled(mouseX, mouseY, delta);
    }

    @Override
    public boolean mouseDragged(final double mouseX, final double mouseY, final int button,
                                final double dragX, final double dragY) {
        final GuiEventListener focused = this.getFocused();
        if (focused != null && this.isDragging() && focused.mouseDragged(mouseX, mouseY, button, dragX, dragY)) {
            return true;
        }
        return super.mouseDragged(mouseX, mouseY, button, dragX, dragY);
    }

    @Override
    public boolean mouseReleased(final double mouseX, final double mouseY, final int button) {
        this.setDragging(false);
        final GuiEventListener focused = this.getFocused();
        if (focused != null && focused.mouseReleased(mouseX, mouseY, button)) {
            return true;
        }
        return super.mouseReleased(mouseX, mouseY, button);
    }

    @Override
    public void render(final GuiGraphics g, final int mouseX, final int mouseY, final float partialTick) {
        final int px = panelX();
        final int py = panelY();
        final int ph = panelH();

        // Docked translucent dark panel over live 3D world (NO full-screen renderBackground!)
        g.fill(px, py, px + panelW(), py + ph, 0xE61C1C22);
        g.fill(px, py, px + panelW(), py + 1, 0xFF7A55CC);
        g.fill(px, py + ph - 1, px + panelW(), py + ph, 0xFF555566);
        g.fill(px, py, px + 1, py + ph, 0xFF555566);
        g.fill(px + panelW() - 1, py, px + panelW(), py + ph, 0xFF555566);

        // Header divider & footer divider
        g.fill(px + 2, viewTop() - 2, px + panelW() - 2, viewTop() - 1, 0xFF444455);
        g.fill(px + 2, viewBottom() + 1, px + panelW() - 2, viewBottom() + 2, 0xFF444455);

        g.drawString(this.font, this.title, px + 6, py + 5, 0xFFDDAAFF);

        // Section labels inside viewport
        for (final SectionLabel lbl : this.sectionLabels) {
            if (lbl.y >= viewTop() && lbl.y + 10 <= viewBottom()) {
                g.drawString(this.font, lbl.text, lbl.x, lbl.y, 0xFF88DDFF);
            }
        }

        // Scrollbar
        final int maxScroll = Math.max(0, this.contentHeight - viewHeight());
        if (maxScroll > 0) {
            final int barX = px + panelW() - 5;
            final int barTop = viewTop() + 2;
            final int barH = Math.max(16, viewHeight() - 4);
            g.fill(barX, barTop, barX + 3, barTop + barH, 0x66333344);
            final int thumbH = Math.max(14, (int) ((double) barH * viewHeight() / Math.max(1, this.contentHeight)));
            final int thumbY = barTop + (int) ((double) (barH - thumbH) * this.scrollOffset / maxScroll);
            g.fill(barX, thumbY, barX + 3, thumbY + thumbH, 0xCC9977EE);
        }

        super.render(g, mouseX, mouseY, partialTick);

        // Status toast at top-right of panel
        if (!this.statusText.isEmpty() && System.currentTimeMillis() < this.statusUntilMs) {
            final int tw = this.font.width(this.statusText) + 10;
            // L-4 (v0.1.42 audit): on narrow windows the beside-panel toast would be off-screen;
            // clamp it to stay visible (dock inside the right edge when space runs out).
            final int tx = Math.max(px, Math.min(px + panelW() + 6, this.width - tw - 2));
            final int ty = py + 4;
            g.fill(tx, ty, tx + tw, ty + 16, 0xDD181820);
            g.fill(tx, ty, tx + tw, ty + 1, this.statusColor);
            g.drawString(this.font, this.statusText, tx + 5, ty + 4, this.statusColor);
        }
    }

    @Override
    public boolean isPauseScreen() {
        return false;
    }

    @Override
    public void onClose() {
        this.closedIntentionally = true;
        ClientPostFxManager.clearPreviewOverride();
        if (this.returnScreen != null) {
            if (this.returnScreen instanceof VisualFieldScreen vf) {
                vf.onPresetEditorClosed(this.selectedId);
            }
            Minecraft.getInstance().setScreen(this.returnScreen);
        } else {
            super.onClose();
        }
    }

    @Override
    public void removed() {
        super.removed();
        if (!this.closedIntentionally) {
            ClientPostFxManager.clearPreviewOverride();
        }
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    private static String trimLabel(final String s, final int maxChars) {
        return s.length() <= maxChars ? s : s.substring(0, maxChars - 1) + "…";
    }

    private static String fmt1(final double v) {
        return String.format(Locale.ROOT, "%.1f", v);
    }

    private static String fmt2(final double v) {
        return String.format(Locale.ROOT, "%.2f", v);
    }

    private static String fmt3(final double v) {
        return String.format(Locale.ROOT, "%.3f", v);
    }

    private record SectionLabel(int x, int y, Component text) {
    }

    private static final class ValueSlider extends AbstractSliderButton {
        private final double min;
        private final double max;
        private final DoubleFunction<Component> labelFn;
        private final DoubleConsumer onChange;

        ValueSlider(final int x, final int y, final int w, final int h,
                    final double min, final double max, final double initial,
                    final DoubleFunction<Component> labelFn, final DoubleConsumer onChange) {
            super(x, y, w, h, Component.empty(), Mth.clamp((initial - min) / Math.max(1.0e-6, max - min), 0.0, 1.0));
            this.min = min;
            this.max = max;
            this.labelFn = labelFn;
            this.onChange = onChange;
            updateMessage();
        }

        private double currentValue() {
            return this.min + this.value * (this.max - this.min);
        }

        @Override
        protected void updateMessage() {
            this.setMessage(this.labelFn.apply(currentValue()));
        }

        @Override
        protected void applyValue() {
            this.onChange.accept(currentValue());
        }
    }

    private static final class SwatchButton extends AbstractWidget {
        private final int rgb;
        private final boolean selected;
        private final Runnable onPress;

        SwatchButton(final int x, final int y, final int w, final int h,
                     final int rgb, final boolean selected, final Runnable onPress) {
            super(x, y, w, h, Component.empty());
            this.rgb = rgb & 0xFFFFFF;
            this.selected = selected;
            this.onPress = onPress;
        }

        @Override
        protected void renderWidget(final GuiGraphics g, final int mouseX, final int mouseY, final float partialTick) {
            final int border = this.selected ? 0xFFFFFFFF : (this.isHovered ? 0xFFBBBBCC : 0xFF444455);
            g.fill(this.getX(), this.getY(), this.getX() + this.width, this.getY() + this.height, border);
            g.fill(this.getX() + 1, this.getY() + 1, this.getX() + this.width - 1, this.getY() + this.height - 1,
                    0xFF000000 | this.rgb);
        }

        @Override
        public void onClick(final double mouseX, final double mouseY) {
            this.onPress.run();
        }

        @Override
        protected void updateWidgetNarration(final net.minecraft.client.gui.narration.NarrationElementOutput out) {
            this.defaultButtonNarrationText(out);
        }
    }
}
