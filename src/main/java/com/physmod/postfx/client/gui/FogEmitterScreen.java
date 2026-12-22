package com.physmod.postfx.client.gui;

import com.physmod.lights.client.gui.ColorWheelWidget;
import com.physmod.postfx.client.ClientFogEmitterManager;
import com.physmod.postfx.model.FogEmitterConfig;
import com.physmod.postfx.network.C2SFogEmitterEditPacket;
import com.physmod.postfx.network.PostFxNetwork;
import com.physmod.util.EditorPermissions;
import net.minecraft.ChatFormatting;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.AbstractSliderButton;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.util.Mth;
import org.jetbrains.annotations.Nullable;

import java.util.Locale;
import java.util.function.DoubleConsumer;
import java.util.function.DoubleFunction;

/**
 * Simple, intuitive Creative-only configuration screen for {@code frontmine:fog_emitter}.
 *
 * <p>Features 5 one-click presets, live in-world preview while dragging sliders or spinning the
 * {@link ColorWheelWidget}, full 3D volume geometry &amp; tilt controls, and smooth dust fade-in /
 * fade-out controls.</p>
 */
public class FogEmitterScreen extends Screen {

    private final BlockPos pos;
    private final FogEmitterConfig originalConfig;

    // Draft fields
    private boolean enabled;
    private int shape;
    private float sizeX;
    private float sizeY;
    private float sizeZ;
    private float offsetX;
    private float offsetY;
    private float offsetZ;
    private float yawDeg;
    private float pitchDeg;
    private int color;
    private float density;
    private float edgeSoftness;
    private float groundHug;
    private float lightScatter;
    private float noiseSpeed;
    private boolean dustEnabled;
    private float dustDensity;
    private int dustFadeInTicks;
    private int dustFadeOutTicks;
    private float dustSpeed;

    // Layout geometry
    private int panelL;
    private int panelT;
    private int panelW;
    private int panelH;
    private int leftX;
    private int rightX;
    private int colW;
    private int secHeaderY;
    private int bodyY;

    // Color swatch + hex + wheel popup state
    private int swatchX;
    private int swatchY;
    private int swatchSize;
    @Nullable
    private EditBox colorHexBox;
    private boolean suppressHexSync;
    private boolean colorWheelOpen;
    @Nullable
    private ColorWheelWidget colorWheel;
    private int wheelPopX;
    private int wheelPopY;
    private int wheelPopW;
    private int wheelPopH;
    private int wheelOkX;
    private int wheelOkY;
    private int wheelOkW;
    private int wheelOkH;

    @Nullable
    private EmitterSlider draggingSlider;
    private boolean switchingToGizmo;

    public FogEmitterScreen(final BlockPos pos, @Nullable final FogEmitterConfig initial) {
        super(Component.translatable("gui.frontmine.fog_emitter.title"));
        this.pos = pos.immutable();
        this.originalConfig = initial != null ? initial.sanitized() : FogEmitterConfig.DEFAULT;
        loadDraft(this.originalConfig);
    }

    public BlockPos getPos() {
        return this.pos;
    }

    private void loadDraft(final FogEmitterConfig cfg) {
        final FogEmitterConfig c = cfg.sanitized();
        this.enabled = c.enabled();
        this.shape = c.shape();
        this.sizeX = c.sizeX();
        this.sizeY = c.sizeY();
        this.sizeZ = c.sizeZ();
        this.offsetX = c.offsetX();
        this.offsetY = c.offsetY();
        this.offsetZ = c.offsetZ();
        this.yawDeg = c.yawDeg();
        this.pitchDeg = c.pitchDeg();
        this.color = c.color();
        this.density = c.density();
        this.edgeSoftness = c.edgeSoftness();
        this.groundHug = c.groundHug();
        this.lightScatter = c.lightScatter();
        this.noiseSpeed = c.noiseSpeed();
        this.dustEnabled = c.dustEnabled();
        this.dustDensity = c.dustDensity();
        this.dustFadeInTicks = c.dustFadeInTicks();
        this.dustFadeOutTicks = c.dustFadeOutTicks();
        this.dustSpeed = c.dustSpeed();
    }

    private FogEmitterConfig buildConfig() {
        return new FogEmitterConfig(
                this.enabled,
                this.shape,
                this.sizeX, this.sizeY, this.sizeZ,
                this.offsetX, this.offsetY, this.offsetZ,
                this.yawDeg, this.pitchDeg,
                this.color,
                this.density,
                this.edgeSoftness,
                this.groundHug,
                this.lightScatter,
                this.noiseSpeed,
                this.dustEnabled,
                this.dustDensity,
                this.dustFadeInTicks,
                this.dustFadeOutTicks,
                this.dustSpeed
        ).sanitized();
    }

    private void pushLivePreview() {
        ClientFogEmitterManager.setPreviewOverride(this.pos, buildConfig());
    }

    @Override
    protected void init() {
        super.init();
        this.draggingSlider = null;

        this.panelW = Math.min(436, Math.max(320, this.width - 16));
        this.panelH = Math.min(298, Math.max(248, this.height - 14));
        this.panelL = (this.width - this.panelW) / 2;
        this.panelT = (this.height - this.panelH) / 2;

        final boolean compact = this.panelH < 276;
        final int pad = 10;
        final int colGap = 12;
        this.colW = (this.panelW - pad * 2 - colGap) / 2;
        this.leftX = this.panelL + pad;
        this.rightX = this.leftX + this.colW + colGap;

        final int rowH = compact ? 15 : 17;
        final int rowPitch = compact ? 17 : 19;

        // Top right: Enabled toggle
        final int enabledW = 76;
        addRenderableWidget(Button.builder(
                        Component.translatable(this.enabled
                                ? "gui.frontmine.fog_emitter.enabled.on"
                                : "gui.frontmine.fog_emitter.enabled.off")
                                .withStyle(this.enabled ? ChatFormatting.GREEN : ChatFormatting.RED),
                        btn -> {
                            this.enabled = !this.enabled;
                            pushLivePreview();
                            rebuildWidgets();
                        })
                .bounds(this.panelL + this.panelW - pad - enabledW, this.panelT + 5, enabledW, 16)
                .build());

        // Row 0: 5 One-Click Presets
        final int presetY = this.panelT + 25;
        final int presetH = 16;
        final int presetGap = 4;
        final int presetTotalW = this.panelW - pad * 2;
        final int presetW = (presetTotalW - presetGap * 4) / 5;
        final String[] presetKeys = {
                "gui.frontmine.fog_emitter.preset.floor_mist",
                "gui.frontmine.fog_emitter.preset.room_haze",
                "gui.frontmine.fog_emitter.preset.light_shaft",
                "gui.frontmine.fog_emitter.preset.dusty_vent",
                "gui.frontmine.fog_emitter.preset.toxic_cloud"
        };
        final FogEmitterConfig[] presets = {
                FogEmitterConfig.PRESET_FLOOR_MIST,
                FogEmitterConfig.PRESET_ROOM_HAZE,
                FogEmitterConfig.PRESET_LIGHT_SHAFT,
                FogEmitterConfig.PRESET_DUSTY_VENT,
                FogEmitterConfig.PRESET_TOXIC_CLOUD
        };
        for (int i = 0; i < presets.length; i++) {
            final FogEmitterConfig preset = presets[i];
            final int bx = this.leftX + i * (presetW + presetGap);
            final int bw = (i == presets.length - 1) ? (this.leftX + presetTotalW - bx) : presetW;
            addRenderableWidget(Button.builder(Component.translatable(presetKeys[i]), btn -> {
                        loadDraft(preset);
                        this.colorWheelOpen = false;
                        pushLivePreview();
                        rebuildWidgets();
                    })
                    .bounds(bx, presetY, bw, presetH)
                    .build());
        }

        this.secHeaderY = presetY + presetH + 5;
        this.bodyY = this.secHeaderY + 11;

        // ------------------------------------------------------------------
        // Left Column: Shape, Size X/Y/Z, Offset X/Y/Z, Yaw, Pitch
        // ------------------------------------------------------------------
        int ly = this.bodyY;

        addRenderableWidget(Button.builder(
                        Component.translatable("gui.frontmine.fog_emitter.shape",
                                Component.translatable(FogEmitterConfig.shapeLangKey(this.shape))),
                        btn -> {
                            this.shape = (this.shape + 1) % FogEmitterConfig.SHAPE_COUNT;
                            pushLivePreview();
                            rebuildWidgets();
                        })
                .bounds(this.leftX, ly, this.colW, rowH)
                .build());
        ly += rowPitch;

        addSlider(this.leftX, ly, this.colW, rowH,
                FogEmitterConfig.MIN_SIZE, FogEmitterConfig.MAX_SIZE, this.sizeX, 0.5,
                v -> Component.translatable("gui.frontmine.fog_emitter.size_x", fmt1(v)),
                v -> { this.sizeX = (float) v; pushLivePreview(); });
        ly += rowPitch;

        addSlider(this.leftX, ly, this.colW, rowH,
                FogEmitterConfig.MIN_SIZE, FogEmitterConfig.MAX_SIZE, this.sizeY, 0.5,
                v -> Component.translatable("gui.frontmine.fog_emitter.size_y", fmt1(v)),
                v -> { this.sizeY = (float) v; pushLivePreview(); });
        ly += rowPitch;

        addSlider(this.leftX, ly, this.colW, rowH,
                FogEmitterConfig.MIN_SIZE, FogEmitterConfig.MAX_SIZE, this.sizeZ, 0.5,
                v -> Component.translatable("gui.frontmine.fog_emitter.size_z", fmt1(v)),
                v -> { this.sizeZ = (float) v; pushLivePreview(); });
        ly += rowPitch;

        addSlider(this.leftX, ly, this.colW, rowH,
                FogEmitterConfig.MIN_OFFSET, FogEmitterConfig.MAX_OFFSET, this.offsetX, 0.5,
                v -> Component.translatable("gui.frontmine.fog_emitter.offset_x", fmtSigned1(v)),
                v -> { this.offsetX = (float) v; pushLivePreview(); });
        ly += rowPitch;

        addSlider(this.leftX, ly, this.colW, rowH,
                FogEmitterConfig.MIN_OFFSET, FogEmitterConfig.MAX_OFFSET, this.offsetY, 0.25,
                v -> Component.translatable("gui.frontmine.fog_emitter.offset_y", fmtSigned1(v)),
                v -> { this.offsetY = (float) v; pushLivePreview(); });
        ly += rowPitch;

        addSlider(this.leftX, ly, this.colW, rowH,
                FogEmitterConfig.MIN_OFFSET, FogEmitterConfig.MAX_OFFSET, this.offsetZ, 0.5,
                v -> Component.translatable("gui.frontmine.fog_emitter.offset_z", fmtSigned1(v)),
                v -> { this.offsetZ = (float) v; pushLivePreview(); });
        ly += rowPitch;

        addSlider(this.leftX, ly, this.colW, rowH,
                FogEmitterConfig.MIN_YAW, FogEmitterConfig.MAX_YAW, this.yawDeg, 1.0,
                v -> Component.translatable("gui.frontmine.fog_emitter.yaw", Integer.toString((int) Math.round(v))),
                v -> { this.yawDeg = (float) v; pushLivePreview(); });
        ly += rowPitch;

        addSlider(this.leftX, ly, this.colW, rowH,
                FogEmitterConfig.MIN_PITCH, FogEmitterConfig.MAX_PITCH, this.pitchDeg, 1.0,
                v -> Component.translatable("gui.frontmine.fog_emitter.pitch", Integer.toString((int) Math.round(v))),
                v -> { this.pitchDeg = (float) v; pushLivePreview(); });

        // ------------------------------------------------------------------
        // Right Column: Density, Edge Softness, Ground Hug, Light Scatter,
        //               Swirl Speed, Color (Swatch + Hex + Wheel), Dust controls
        // ------------------------------------------------------------------
        int ry = this.bodyY;

        addSlider(this.rightX, ry, this.colW, rowH,
                0.0, 1.0, this.density, 0.01,
                v -> Component.translatable("gui.frontmine.fog_emitter.density", pct(v)),
                v -> { this.density = (float) v; pushLivePreview(); });
        ry += rowPitch;

        addSlider(this.rightX, ry, this.colW, rowH,
                FogEmitterConfig.MIN_EDGE_SOFTNESS, 1.0, this.edgeSoftness, 0.01,
                v -> Component.translatable("gui.frontmine.fog_emitter.edge_softness", pct(v)),
                v -> { this.edgeSoftness = (float) v; pushLivePreview(); });
        ry += rowPitch;

        addSlider(this.rightX, ry, this.colW, rowH,
                0.0, 1.0, this.groundHug, 0.01,
                v -> Component.translatable("gui.frontmine.fog_emitter.ground_hug", pct(v)),
                v -> { this.groundHug = (float) v; pushLivePreview(); });
        ry += rowPitch;

        addSlider(this.rightX, ry, this.colW, rowH,
                0.0, 1.0, this.lightScatter, 0.01,
                v -> Component.translatable("gui.frontmine.fog_emitter.light_scatter", pct(v)),
                v -> { this.lightScatter = (float) v; pushLivePreview(); });
        ry += rowPitch;

        addSlider(this.rightX, ry, this.colW, rowH,
                0.0, FogEmitterConfig.MAX_NOISE_SPEED, this.noiseSpeed, 0.05,
                v -> Component.translatable("gui.frontmine.fog_emitter.noise_speed", String.format(Locale.ROOT, "%.2f", v)),
                v -> { this.noiseSpeed = (float) v; pushLivePreview(); });
        ry += rowPitch;

        // Color row: swatch + hex EditBox + Wheel button
        this.swatchSize = rowH;
        this.swatchX = this.rightX;
        this.swatchY = ry;
        final int wheelBtnW = 54;
        final int hexX = this.rightX + this.swatchSize + 4;
        final int hexW = Math.max(54, this.colW - this.swatchSize - wheelBtnW - 8);
        this.colorHexBox = new EditBox(this.font, hexX, ry, hexW, rowH,
                Component.translatable("gui.frontmine.fog_emitter.color"));
        this.colorHexBox.setMaxLength(7);
        this.colorHexBox.setValue(formatHex(this.color));
        this.colorHexBox.setResponder(this::onHexEdited);
        addRenderableWidget(this.colorHexBox);

        addRenderableWidget(Button.builder(
                        Component.translatable("gui.frontmine.fog_emitter.color_wheel"),
                        btn -> toggleColorWheel())
                .bounds(hexX + hexW + 4, ry, wheelBtnW, rowH)
                .build());
        ry += rowPitch;

        // Dust toggle + Dust Drift Speed side by side
        final int dustBtnW = 74;
        addRenderableWidget(Button.builder(
                        Component.translatable(this.dustEnabled
                                ? "gui.frontmine.fog_emitter.dust.on"
                                : "gui.frontmine.fog_emitter.dust.off")
                                .withStyle(this.dustEnabled ? ChatFormatting.AQUA : ChatFormatting.GRAY),
                        btn -> {
                            this.dustEnabled = !this.dustEnabled;
                            pushLivePreview();
                            rebuildWidgets();
                        })
                .bounds(this.rightX, ry, dustBtnW, rowH)
                .build());

        addSlider(this.rightX + dustBtnW + 4, ry, this.colW - dustBtnW - 4, rowH,
                0.0, 1.0, this.dustSpeed, 0.01,
                v -> Component.translatable("gui.frontmine.fog_emitter.dust_speed", pct(v)),
                v -> { this.dustSpeed = (float) v; pushLivePreview(); });
        ry += rowPitch;

        addSlider(this.rightX, ry, this.colW, rowH,
                0.0, 1.0, this.dustDensity, 0.01,
                v -> Component.translatable("gui.frontmine.fog_emitter.dust_density", pct(v)),
                v -> { this.dustDensity = (float) v; pushLivePreview(); });
        ry += rowPitch;

        addSlider(this.rightX, ry, this.colW, rowH,
                FogEmitterConfig.MIN_DUST_FADE_TICKS, FogEmitterConfig.MAX_DUST_FADE_TICKS, this.dustFadeInTicks, 1.0,
                v -> Component.translatable("gui.frontmine.fog_emitter.dust_fade_in", Integer.toString((int) Math.round(v))),
                v -> { this.dustFadeInTicks = (int) Math.round(v); pushLivePreview(); });
        ry += rowPitch;

        addSlider(this.rightX, ry, this.colW, rowH,
                FogEmitterConfig.MIN_DUST_FADE_TICKS, FogEmitterConfig.MAX_DUST_FADE_TICKS, this.dustFadeOutTicks, 1.0,
                v -> Component.translatable("gui.frontmine.fog_emitter.dust_fade_out", Integer.toString((int) Math.round(v))),
                v -> { this.dustFadeOutTicks = (int) Math.round(v); pushLivePreview(); });

        // ------------------------------------------------------------------
        // Footer Buttons: Save & Apply | 3D Gizmo | Reset | Cancel
        // ------------------------------------------------------------------
        final int footerY = this.panelT + this.panelH - 24;
        final int footerH = 18;
        final int gap = 5;
        final int availW = this.panelW - pad * 2;
        final int saveW = Math.min(112, (int) (availW * 0.34f));
        final int gizmoW = Math.min(82, (int) (availW * 0.25f));
        final int resetW = Math.min(60, (int) (availW * 0.19f));
        final int cancelW = Math.min(64, Math.max(46, availW - saveW - gizmoW - resetW - gap * 3));
        final int totalBtnW = saveW + gizmoW + resetW + cancelW + gap * 3;
        final int startX = this.panelL + (this.panelW - totalBtnW) / 2;

        addRenderableWidget(Button.builder(
                        Component.translatable("gui.frontmine.fog_emitter.save").withStyle(ChatFormatting.GREEN),
                        btn -> saveAndClose())
                .bounds(startX, footerY, saveW, footerH)
                .build());

        addRenderableWidget(Button.builder(
                        Component.translatable("gui.frontmine.fog_emitter.btn.gizmo").withStyle(ChatFormatting.AQUA),
                        btn -> openGizmo())
                .bounds(startX + saveW + gap, footerY, gizmoW, footerH)
                .build());

        addRenderableWidget(Button.builder(
                        Component.translatable("gui.frontmine.fog_emitter.reset"),
                        btn -> {
                            loadDraft(FogEmitterConfig.DEFAULT);
                            this.colorWheelOpen = false;
                            pushLivePreview();
                            rebuildWidgets();
                        })
                .bounds(startX + saveW + gizmoW + gap * 2, footerY, resetW, footerH)
                .build());

        addRenderableWidget(Button.builder(
                        Component.translatable("gui.frontmine.fog_emitter.cancel"),
                        btn -> cancelAndClose())
                .bounds(startX + saveW + gizmoW + resetW + gap * 3, footerY, cancelW, footerH)
                .build());

        // ColorWheel popup layout (docked cleanly over left column when open)
        this.wheelPopW = Math.min(this.colW, 176);
        this.wheelPopH = 152;
        this.wheelPopX = this.leftX + (this.colW - this.wheelPopW) / 2;
        this.wheelPopY = this.bodyY + 8;
        this.wheelOkW = 56;
        this.wheelOkH = 16;
        this.wheelOkX = this.wheelPopX + (this.wheelPopW - this.wheelOkW) / 2;
        this.wheelOkY = this.wheelPopY + this.wheelPopH - this.wheelOkH - 6;

        this.colorWheel = new ColorWheelWidget(
                this.wheelPopX + 8,
                this.wheelPopY + 18,
                this.wheelPopW - 16,
                this.wheelPopH - 44,
                this.color,
                this::onWheelHexChanged
        );

        pushLivePreview();
    }

    private void addSlider(
            final int x, final int y, final int w, final int h,
            final double min, final double max, final double current, final double step,
            final DoubleFunction<Component> labelFn,
            final DoubleConsumer onChange
    ) {
        addRenderableWidget(new EmitterSlider(x, y, w, h, min, max, current, step, labelFn, onChange));
    }

    private void toggleColorWheel() {
        this.colorWheelOpen = !this.colorWheelOpen;
        if (this.colorWheelOpen && this.colorWheel != null) {
            this.colorWheel.setFromRgb(this.color);
        }
    }

    private void onWheelHexChanged(final String hex) {
        final Integer parsed = parseHexRgb(hex);
        if (parsed == null) {
            return;
        }
        this.color = parsed;
        if (this.colorHexBox != null) {
            this.suppressHexSync = true;
            this.colorHexBox.setValue(formatHex(this.color));
            this.suppressHexSync = false;
        }
        pushLivePreview();
    }

    private void onHexEdited(final String raw) {
        if (this.suppressHexSync) {
            return;
        }
        final Integer parsed = parseHexRgb(raw);
        if (parsed != null) {
            this.color = parsed;
            if (this.colorWheel != null) {
                this.colorWheel.setFromRgb(this.color);
            }
            pushLivePreview();
        }
    }

    private void openGizmo() {
        if (this.minecraft == null || !EditorPermissions.canUseEditor(this.minecraft.player)) {
            return;
        }
        final FogEmitterConfig current = buildConfig();
        this.switchingToGizmo = true;
        ClientFogEmitterManager.setPreviewOverride(this.pos, current);
        this.minecraft.setScreen(new FogEmitterGizmoScreen(this.pos, current));
    }

    private void saveAndClose() {
        final FogEmitterConfig cfg = buildConfig();
        PostFxNetwork.sendToServer(new C2SFogEmitterEditPacket(this.pos, cfg));
        ClientFogEmitterManager.applyLocalOptimistic(this.pos, cfg);
        ClientFogEmitterManager.clearPreviewOverride();
        super.onClose();
    }

    private void cancelAndClose() {
        ClientFogEmitterManager.clearPreviewOverride();
        super.onClose();
    }

    @Override
    public void onClose() {
        ClientFogEmitterManager.clearPreviewOverride();
        super.onClose();
    }

    @Override
    public void removed() {
        if (!this.switchingToGizmo) {
            ClientFogEmitterManager.clearPreviewOverride();
        }
        super.removed();
    }

    @Override
    public boolean isPauseScreen() {
        return false;
    }

    // ------------------------------------------------------------------
    // Rendering
    // ------------------------------------------------------------------

    @Override
    public void render(final GuiGraphics graphics, final int mouseX, final int mouseY, final float partialTick) {
        // Light translucent backdrop so live 3D mist/light-shaft preview stays clearly visible around the panel
        graphics.fill(0, 0, this.width, this.height, 0x38080A10);

        // Main panel card
        graphics.fill(this.panelL, this.panelT, this.panelL + this.panelW, this.panelT + this.panelH, 0xDC111520);
        drawOutline(graphics, this.panelL, this.panelT, this.panelW, this.panelH, 0xFF3A4964);

        // Header bar & coordinates
        graphics.fill(this.panelL + 1, this.panelT + 1, this.panelL + this.panelW - 1, this.panelT + 22, 0xCC182030);
        graphics.drawString(this.font, this.title, this.leftX, this.panelT + 8, 0xFFEAF2FF, true);
        final String coordStr = String.format(Locale.ROOT, "(%d, %d, %d)",
                this.pos.getX(), this.pos.getY(), this.pos.getZ());
        graphics.drawString(this.font, coordStr,
                this.leftX + this.font.width(this.title) + 8, this.panelT + 8, 0xFF8EA4C4, false);

        // Column section headers + vertical divider
        graphics.drawString(this.font, Component.translatable("gui.frontmine.fog_emitter.sec.geometry"),
                this.leftX, this.secHeaderY, 0xFF9AC8FF, false);
        graphics.drawString(this.font, Component.translatable("gui.frontmine.fog_emitter.sec.visuals"),
                this.rightX, this.secHeaderY, 0xFF9AC8FF, false);
        final int divX = this.leftX + this.colW + 5;
        graphics.fill(divX, this.secHeaderY, divX + 1, this.panelT + this.panelH - 29, 0x60465874);

        // Standard widgets
        super.render(graphics, mouseX, mouseY, partialTick);

        // Color swatch preview next to hex box
        graphics.fill(this.swatchX, this.swatchY,
                this.swatchX + this.swatchSize, this.swatchY + this.swatchSize,
                0xFF000000 | (this.color & 0xFFFFFF));
        drawOutline(graphics, this.swatchX, this.swatchY, this.swatchSize, this.swatchSize, 0xFFD0DCF0);

        // Docked HSV ColorWheel popup (rendered strictly on top)
        if (this.colorWheelOpen && this.colorWheel != null) {
            graphics.pose().pushPose();
            graphics.pose().translate(0.0f, 0.0f, 200.0f);
            graphics.fill(this.wheelPopX, this.wheelPopY,
                    this.wheelPopX + this.wheelPopW, this.wheelPopY + this.wheelPopH,
                    0xF4121724);
            drawOutline(graphics, this.wheelPopX, this.wheelPopY, this.wheelPopW, this.wheelPopH, 0xFF6FA8FF);
            graphics.drawString(this.font,
                    Component.translatable("gui.frontmine.fog_emitter.color").append(" " + formatHex(this.color)),
                    this.wheelPopX + 8, this.wheelPopY + 6, 0xFFEAF2FF, false);

            this.colorWheel.render(graphics, mouseX, mouseY, partialTick);

            final boolean okHover = mouseX >= this.wheelOkX && mouseX <= this.wheelOkX + this.wheelOkW
                    && mouseY >= this.wheelOkY && mouseY <= this.wheelOkY + this.wheelOkH;
            graphics.fill(this.wheelOkX, this.wheelOkY,
                    this.wheelOkX + this.wheelOkW, this.wheelOkY + this.wheelOkH,
                    okHover ? 0xFF2B6040 : 0xFF1E4430);
            drawOutline(graphics, this.wheelOkX, this.wheelOkY, this.wheelOkW, this.wheelOkH, 0xFF66D090);
            final Component okLabel = Component.translatable("gui.frontmine.fog_emitter.color_done");
            graphics.drawString(this.font, okLabel,
                    this.wheelOkX + (this.wheelOkW - this.font.width(okLabel)) / 2,
                    this.wheelOkY + 4, 0xFFFFFFFF, false);
            graphics.pose().popPose();
        }
    }

    // ------------------------------------------------------------------
    // Mouse Input (ColorWheel + Reliable Slider Dragging)
    // ------------------------------------------------------------------

    @Override
    public boolean mouseClicked(final double mouseX, final double mouseY, final int button) {
        if (this.colorWheelOpen && this.colorWheel != null) {
            if (button == 0
                    && mouseX >= this.wheelOkX && mouseX <= this.wheelOkX + this.wheelOkW
                    && mouseY >= this.wheelOkY && mouseY <= this.wheelOkY + this.wheelOkH) {
                this.colorWheelOpen = false;
                this.setDragging(false);
                return true;
            }
            if (mouseX >= this.wheelPopX && mouseX <= this.wheelPopX + this.wheelPopW
                    && mouseY >= this.wheelPopY && mouseY <= this.wheelPopY + this.wheelPopH) {
                this.colorWheel.mouseClicked(mouseX, mouseY, button);
                return true;
            }
            // Clicking outside popup dismisses it cleanly
            this.colorWheelOpen = false;
            this.setDragging(false);
            return true;
        }

        if (button == 0
                && mouseX >= this.swatchX && mouseX <= this.swatchX + this.swatchSize
                && mouseY >= this.swatchY && mouseY <= this.swatchY + this.swatchSize) {
            toggleColorWheel();
            return true;
        }

        final boolean handled = super.mouseClicked(mouseX, mouseY, button);
        if (handled && getFocused() instanceof EmitterSlider slider) {
            this.draggingSlider = slider;
        }
        return handled;
    }

    @Override
    public boolean mouseDragged(final double mouseX, final double mouseY, final int button,
                                final double dragX, final double dragY) {
        if (this.colorWheelOpen && this.colorWheel != null && this.colorWheel.isDraggingColor()) {
            return this.colorWheel.mouseDragged(mouseX, mouseY, button, dragX, dragY);
        }
        if (this.draggingSlider != null && button == 0) {
            return this.draggingSlider.mouseDragged(mouseX, mouseY, button, dragX, dragY);
        }
        return super.mouseDragged(mouseX, mouseY, button, dragX, dragY);
    }

    @Override
    public boolean mouseReleased(final double mouseX, final double mouseY, final int button) {
        if (this.colorWheelOpen && this.colorWheel != null && this.colorWheel.mouseReleased(mouseX, mouseY, button)) {
            return true;
        }
        if (this.draggingSlider != null && button == 0) {
            final EmitterSlider s = this.draggingSlider;
            this.draggingSlider = null;
            return s.mouseReleased(mouseX, mouseY, button);
        }
        return super.mouseReleased(mouseX, mouseY, button);
    }

    // ------------------------------------------------------------------
    // Formatting Helpers & Slider Widget
    // ------------------------------------------------------------------

    private static String formatHex(final int rgb) {
        return String.format(Locale.ROOT, "#%06X", rgb & 0xFFFFFF);
    }

    @Nullable
    private static Integer parseHexRgb(@Nullable final String raw) {
        if (raw == null) {
            return null;
        }
        final String s = raw.trim().startsWith("#") ? raw.trim().substring(1) : raw.trim();
        if (s.length() != 6) {
            return null;
        }
        try {
            return Integer.parseInt(s, 16) & 0xFFFFFF;
        } catch (final NumberFormatException ignored) {
            return null;
        }
    }

    private static String fmt1(final double v) {
        return String.format(Locale.ROOT, "%.1f", v);
    }

    private static String fmtSigned1(final double v) {
        final double rounded = Math.abs(v) < 0.01 ? 0.0 : v;
        return String.format(Locale.ROOT, "%+.1f", rounded);
    }

    private static String pct(final double v) {
        return Integer.toString((int) Math.round(Mth.clamp(v, 0.0, 1.0) * 100.0));
    }

    private static void drawOutline(final GuiGraphics graphics, final int x, final int y,
                                    final int w, final int h, final int argb) {
        graphics.fill(x, y, x + w, y + 1, argb);
        graphics.fill(x, y + h - 1, x + w, y + h, argb);
        graphics.fill(x, y + 1, x + 1, y + h - 1, argb);
        graphics.fill(x + w - 1, y + 1, x + w, y + h - 1, argb);
    }

    private final class EmitterSlider extends AbstractSliderButton {

        private final double min;
        private final double max;
        private final double step;
        private final DoubleFunction<Component> labelFn;
        private final DoubleConsumer onChange;
        private double current;

        EmitterSlider(
                final int x, final int y, final int w, final int h,
                final double min, final double max, final double initial, final double step,
                final DoubleFunction<Component> labelFn,
                final DoubleConsumer onChange
        ) {
            super(x, y, w, h, Component.empty(),
                    max > min ? Mth.clamp((initial - min) / (max - min), 0.0, 1.0) : 0.0);
            this.min = min;
            this.max = max;
            this.step = Math.max(1.0e-5, step);
            this.labelFn = labelFn;
            this.onChange = onChange;
            this.current = snap(Mth.clamp(initial, min, max));
            updateMessage();
        }

        @Override
        public void onClick(final double mouseX, final double mouseY) {
            FogEmitterScreen.this.draggingSlider = this;
            super.onClick(mouseX, mouseY);
        }

        private double snap(final double raw) {
            final double snapped = Math.round(raw / this.step) * this.step;
            return Mth.clamp(snapped, this.min, this.max);
        }

        @Override
        protected void updateMessage() {
            setMessage(this.labelFn.apply(this.current));
        }

        @Override
        protected void applyValue() {
            final double next = snap(this.min + this.value * (this.max - this.min));
            if (Math.abs(next - this.current) > 1.0e-6) {
                this.current = next;
                this.onChange.accept(this.current);
            }
            updateMessage();
        }
    }
}
