package com.physmod.postfx.model;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.network.FriendlyByteBuf;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * Immutable PostFX preset covering all 7 parameter blocks defined in {@code docs/postfx/DESIGN.md §4.1}:
 * <ol>
 *   <li>Meta ({@code id}, {@code displayName}, {@code builtIn}, {@code renderLayer}, {@code blendMode}, {@code masterStrength})</li>
 *   <li>Screen tint / fill</li>
 *   <li>Color grading &amp; 3D LUT</li>
 *   <li>Vignette</li>
 *   <li>Texture overlays (up to {@value PostFxOverlayLayer#MAX_OVERLAYS})</li>
 *   <li>Camera / retro / spatial / depth-aware effects</li>
 *   <li>Mathematical modulators (up to {@value PostFxModulator#MAX_MODULATORS}) &amp; custom GLSL shader</li>
 * </ol>
 */
public final class PostFxPreset {

    public static final int MAX_ID_LEN = 64;
    public static final int MAX_DISPLAY_NAME_LEN = 96;
    public static final int MAX_ASSET_ID_LEN = 96;

    // --- Meta ---
    private final String id;
    private final String displayName;
    private final boolean builtIn;
    private final PostFxRenderLayer renderLayer;
    private final PostFxBlendMode blendMode;
    private final float masterStrength;

    // --- Block 1: Tint ---
    private final boolean tintEnabled;
    private final int tintColor;
    private final float tintOpacity;
    private final PostFxBlendMode tintBlendMode;

    // --- Block 2: Color Grading & LUT ---
    private final float exposure;
    private final float contrast;
    private final float saturation;
    private final float temperature;
    private final float tintShift;
    private final float liftR, liftG, liftB;
    private final float gammaR, gammaG, gammaB;
    private final float gainR, gainG, gainB;
    private final float invertAmount;
    private final String lutId;
    private final float lutStrength;

    // --- Block 3: Vignette ---
    private final boolean vignetteEnabled;
    private final int vignetteColor;
    private final float vignetteRadius;
    private final float vignetteSoftness;
    private final float vignetteIntensity;
    private final PostFxBlendMode vignetteBlendMode;

    // --- Block 4: Texture Overlays ---
    private final List<PostFxOverlayLayer> overlays;

    // --- Block 5: Camera / Retro / Spatial / Depth ---
    private final float scanlineStrength;
    private final float scanlineDensity;
    private final float grainStrength;
    private final float barrelDistortion;
    private final float chromaticAberration;
    private final float glitchStrength;
    private final float glitchSpeed;
    private final float sepiaAmount;
    private final float blurStrength;
    private final boolean dofEnabled;
    private final float dofFocusDist;
    private final float dofFocusRange;
    private final float pixelSize;
    private final float waveDistortionStrength;
    private final float waveDistortionSpeed;
    private final boolean depthFogEnabled;
    private final int depthFogColor;
    private final float depthFogStart;
    private final float depthFogDensity;
    private final float nightVisionStrength;
    private final int nightVisionColor;
    private final float thermalStrength;
    private final float thermalRange;
    private final boolean sonarEnabled;
    private final int sonarColor;
    private final float sonarSpeed;
    private final float sonarRange;
    private final float sonarWidth;
    private final float edgeOutlineStrength;
    private final int edgeColor;
    private final float edgeThreshold;

    // --- Block 6: Modulators ---
    private final List<PostFxModulator> modulators;

    // --- Block 7: Custom GLSL Shader ---
    private final String customShaderId;
    private final float customParam1;
    private final float customParam2;
    private final float customParam3;
    private final float customParam4;
    private final int customColor;

    private PostFxPreset(final Builder b) {
        this.id = sanitizeId(b.id);
        this.displayName = sanitizeDisplayName(b.displayName, this.id);
        this.builtIn = b.builtIn;
        this.renderLayer = b.renderLayer != null ? b.renderLayer : PostFxRenderLayer.BELOW_UI;
        this.blendMode = b.blendMode != null ? b.blendMode : PostFxBlendMode.OVERRIDE;
        this.masterStrength = clamp(b.masterStrength, 0.0f, 1.0f);

        this.tintEnabled = b.tintEnabled;
        this.tintColor = b.tintColor & 0xFFFFFF;
        this.tintOpacity = clamp(b.tintOpacity, 0.0f, 1.0f);
        this.tintBlendMode = b.tintBlendMode != null ? b.tintBlendMode : PostFxBlendMode.NORMAL;

        this.exposure = clamp(b.exposure, -4.0f, 4.0f);
        this.contrast = clamp(b.contrast, 0.0f, 3.0f);
        this.saturation = clamp(b.saturation, 0.0f, 3.0f);
        this.temperature = clamp(b.temperature, -1.0f, 1.0f);
        this.tintShift = clamp(b.tintShift, -1.0f, 1.0f);
        this.liftR = clamp(b.liftR, -1.0f, 1.0f);
        this.liftG = clamp(b.liftG, -1.0f, 1.0f);
        this.liftB = clamp(b.liftB, -1.0f, 1.0f);
        this.gammaR = clamp(b.gammaR, 0.1f, 4.0f);
        this.gammaG = clamp(b.gammaG, 0.1f, 4.0f);
        this.gammaB = clamp(b.gammaB, 0.1f, 4.0f);
        this.gainR = clamp(b.gainR, 0.0f, 4.0f);
        this.gainG = clamp(b.gainG, 0.0f, 4.0f);
        this.gainB = clamp(b.gainB, 0.0f, 4.0f);
        this.invertAmount = clamp(b.invertAmount, 0.0f, 1.0f);
        this.lutId = sanitizeAssetId(b.lutId);
        this.lutStrength = clamp(b.lutStrength, 0.0f, 1.0f);

        this.vignetteEnabled = b.vignetteEnabled;
        this.vignetteColor = b.vignetteColor & 0xFFFFFF;
        this.vignetteRadius = clamp(b.vignetteRadius, 0.0f, 1.5f);
        this.vignetteSoftness = clamp(b.vignetteSoftness, 0.01f, 1.5f);
        this.vignetteIntensity = clamp(b.vignetteIntensity, 0.0f, 1.0f);
        this.vignetteBlendMode = b.vignetteBlendMode != null ? b.vignetteBlendMode : PostFxBlendMode.MULTIPLY;

        final List<PostFxOverlayLayer> ov = new ArrayList<>(Math.min(b.overlays.size(), PostFxOverlayLayer.MAX_OVERLAYS));
        for (int i = 0; i < b.overlays.size() && ov.size() < PostFxOverlayLayer.MAX_OVERLAYS; i++) {
            final PostFxOverlayLayer item = b.overlays.get(i);
            if (item != null) {
                ov.add(item.sanitized());
            }
        }
        this.overlays = Collections.unmodifiableList(ov);

        this.scanlineStrength = clamp(b.scanlineStrength, 0.0f, 1.0f);
        this.scanlineDensity = clamp(b.scanlineDensity, 50.0f, 1080.0f);
        this.grainStrength = clamp(b.grainStrength, 0.0f, 1.0f);
        this.barrelDistortion = clamp(b.barrelDistortion, -0.5f, 0.5f);
        this.chromaticAberration = clamp(b.chromaticAberration, 0.0f, 0.05f);
        this.glitchStrength = clamp(b.glitchStrength, 0.0f, 1.0f);
        this.glitchSpeed = clamp(b.glitchSpeed, 0.1f, 20.0f);
        this.sepiaAmount = clamp(b.sepiaAmount, 0.0f, 1.0f);
        this.blurStrength = clamp(b.blurStrength, 0.0f, 1.0f);
        this.dofEnabled = b.dofEnabled;
        this.dofFocusDist = clamp(b.dofFocusDist, 0.5f, 256.0f);
        this.dofFocusRange = clamp(b.dofFocusRange, 0.5f, 128.0f);
        this.pixelSize = clamp(b.pixelSize, 1.0f, 32.0f);
        this.waveDistortionStrength = clamp(b.waveDistortionStrength, 0.0f, 1.0f);
        this.waveDistortionSpeed = clamp(b.waveDistortionSpeed, 0.1f, 20.0f);
        this.depthFogEnabled = b.depthFogEnabled;
        this.depthFogColor = b.depthFogColor & 0xFFFFFF;
        this.depthFogStart = clamp(b.depthFogStart, 0.0f, 256.0f);
        this.depthFogDensity = clamp(b.depthFogDensity, 0.0f, 1.0f);
        this.nightVisionStrength = clamp(b.nightVisionStrength, 0.0f, 1.0f);
        this.nightVisionColor = b.nightVisionColor & 0xFFFFFF;
        this.thermalStrength = clamp(b.thermalStrength, 0.0f, 1.0f);
        this.thermalRange = clamp(b.thermalRange, 4.0f, 256.0f);
        this.sonarEnabled = b.sonarEnabled;
        this.sonarColor = b.sonarColor & 0xFFFFFF;
        this.sonarSpeed = clamp(b.sonarSpeed, 1.0f, 128.0f);
        this.sonarRange = clamp(b.sonarRange, 4.0f, 256.0f);
        this.sonarWidth = clamp(b.sonarWidth, 0.5f, 32.0f);
        this.edgeOutlineStrength = clamp(b.edgeOutlineStrength, 0.0f, 1.0f);
        this.edgeColor = b.edgeColor & 0xFFFFFF;
        this.edgeThreshold = clamp(b.edgeThreshold, 0.01f, 1.0f);

        final List<PostFxModulator> mods = new ArrayList<>(Math.min(b.modulators.size(), PostFxModulator.MAX_MODULATORS));
        for (int i = 0; i < b.modulators.size() && mods.size() < PostFxModulator.MAX_MODULATORS; i++) {
            final PostFxModulator m = b.modulators.get(i);
            if (m != null) {
                mods.add(m.sanitized());
            }
        }
        this.modulators = Collections.unmodifiableList(mods);

        this.customShaderId = sanitizeAssetId(b.customShaderId);
        this.customParam1 = finiteOr(b.customParam1, 0.0f);
        this.customParam2 = finiteOr(b.customParam2, 0.0f);
        this.customParam3 = finiteOr(b.customParam3, 0.0f);
        this.customParam4 = finiteOr(b.customParam4, 0.0f);
        this.customColor = b.customColor & 0xFFFFFF;
    }

    public static Builder builder(final String id) {
        return new Builder(id);
    }

    public Builder toBuilder() {
        final Builder b = new Builder(this.id);
        b.displayName = this.displayName;
        b.builtIn = this.builtIn;
        b.renderLayer = this.renderLayer;
        b.blendMode = this.blendMode;
        b.masterStrength = this.masterStrength;

        b.tintEnabled = this.tintEnabled;
        b.tintColor = this.tintColor;
        b.tintOpacity = this.tintOpacity;
        b.tintBlendMode = this.tintBlendMode;

        b.exposure = this.exposure;
        b.contrast = this.contrast;
        b.saturation = this.saturation;
        b.temperature = this.temperature;
        b.tintShift = this.tintShift;
        b.liftR = this.liftR;
        b.liftG = this.liftG;
        b.liftB = this.liftB;
        b.gammaR = this.gammaR;
        b.gammaG = this.gammaG;
        b.gammaB = this.gammaB;
        b.gainR = this.gainR;
        b.gainG = this.gainG;
        b.gainB = this.gainB;
        b.invertAmount = this.invertAmount;
        b.lutId = this.lutId;
        b.lutStrength = this.lutStrength;

        b.vignetteEnabled = this.vignetteEnabled;
        b.vignetteColor = this.vignetteColor;
        b.vignetteRadius = this.vignetteRadius;
        b.vignetteSoftness = this.vignetteSoftness;
        b.vignetteIntensity = this.vignetteIntensity;
        b.vignetteBlendMode = this.vignetteBlendMode;

        b.overlays.addAll(this.overlays);

        b.scanlineStrength = this.scanlineStrength;
        b.scanlineDensity = this.scanlineDensity;
        b.grainStrength = this.grainStrength;
        b.barrelDistortion = this.barrelDistortion;
        b.chromaticAberration = this.chromaticAberration;
        b.glitchStrength = this.glitchStrength;
        b.glitchSpeed = this.glitchSpeed;
        b.sepiaAmount = this.sepiaAmount;
        b.blurStrength = this.blurStrength;
        b.dofEnabled = this.dofEnabled;
        b.dofFocusDist = this.dofFocusDist;
        b.dofFocusRange = this.dofFocusRange;
        b.pixelSize = this.pixelSize;
        b.waveDistortionStrength = this.waveDistortionStrength;
        b.waveDistortionSpeed = this.waveDistortionSpeed;
        b.depthFogEnabled = this.depthFogEnabled;
        b.depthFogColor = this.depthFogColor;
        b.depthFogStart = this.depthFogStart;
        b.depthFogDensity = this.depthFogDensity;
        b.nightVisionStrength = this.nightVisionStrength;
        b.nightVisionColor = this.nightVisionColor;
        b.thermalStrength = this.thermalStrength;
        b.thermalRange = this.thermalRange;
        b.sonarEnabled = this.sonarEnabled;
        b.sonarColor = this.sonarColor;
        b.sonarSpeed = this.sonarSpeed;
        b.sonarRange = this.sonarRange;
        b.sonarWidth = this.sonarWidth;
        b.edgeOutlineStrength = this.edgeOutlineStrength;
        b.edgeColor = this.edgeColor;
        b.edgeThreshold = this.edgeThreshold;

        b.modulators.addAll(this.modulators);

        b.customShaderId = this.customShaderId;
        b.customParam1 = this.customParam1;
        b.customParam2 = this.customParam2;
        b.customParam3 = this.customParam3;
        b.customParam4 = this.customParam4;
        b.customColor = this.customColor;
        return b;
    }

    /** Already sanitized in constructor; returns {@code this}. */
    public PostFxPreset sanitized() {
        return this;
    }

    /** Strict preset ID sanitizer: lowercase {@code [a-z0-9_/-]}, max {@value #MAX_ID_LEN} chars, no {@code ..}. */
    public static String sanitizeId(final String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        final String lower = raw.trim().toLowerCase(Locale.ROOT);
        final StringBuilder sb = new StringBuilder(Math.min(lower.length(), MAX_ID_LEN));
        for (int i = 0; i < lower.length() && sb.length() < MAX_ID_LEN; i++) {
            final char c = lower.charAt(i);
            if ((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')
                    || c == '_' || c == '-' || c == '/') {
                sb.append(c);
            }
        }
        String out = sb.toString();
        while (out.startsWith("/")) {
            out = out.substring(1);
        }
        while (out.endsWith("/")) {
            out = out.substring(0, out.length() - 1);
        }
        if (out.contains("..") || out.contains("//")) {
            return "";
        }
        return out;
    }

    public static String sanitizeAssetId(final String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        final String lower = raw.trim().toLowerCase(Locale.ROOT);
        final StringBuilder sb = new StringBuilder(Math.min(lower.length(), MAX_ASSET_ID_LEN));
        for (int i = 0; i < lower.length() && sb.length() < MAX_ASSET_ID_LEN; i++) {
            final char c = lower.charAt(i);
            if ((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')
                    || c == '_' || c == '-' || c == '/' || c == ':' || c == '.') {
                sb.append(c);
            }
        }
        final String out = sb.toString();
        if (out.contains("..")) {
            return "";
        }
        return out;
    }

    private static String sanitizeDisplayName(final String raw, final String fallbackId) {
        if (raw == null || raw.isBlank()) {
            return fallbackId;
        }
        final StringBuilder sb = new StringBuilder(Math.min(raw.length(), MAX_DISPLAY_NAME_LEN));
        for (int i = 0; i < raw.length(); i++) {
            final char ch = raw.charAt(i);
            if (ch < 0x20 || ch == 0x7F) {
                continue;
            }
            sb.append(ch);
        }
        final String trimmed = sb.toString().trim();
        if (trimmed.isEmpty()) {
            return fallbackId;
        }
        return trimmed.length() > MAX_DISPLAY_NAME_LEN ? trimmed.substring(0, MAX_DISPLAY_NAME_LEN) : trimmed;
    }

    // ------------------------------------------------------------------
    // Getters
    // ------------------------------------------------------------------

    public String id() { return this.id; }
    public String displayName() { return this.displayName; }
    public boolean builtIn() { return this.builtIn; }
    public PostFxRenderLayer renderLayer() { return this.renderLayer; }
    public PostFxBlendMode blendMode() { return this.blendMode; }
    public float masterStrength() { return this.masterStrength; }

    public boolean tintEnabled() { return this.tintEnabled; }
    public int tintColor() { return this.tintColor; }
    public float tintOpacity() { return this.tintOpacity; }
    public PostFxBlendMode tintBlendMode() { return this.tintBlendMode; }

    public float exposure() { return this.exposure; }
    public float contrast() { return this.contrast; }
    public float saturation() { return this.saturation; }
    public float temperature() { return this.temperature; }
    public float tintShift() { return this.tintShift; }
    public float liftR() { return this.liftR; }
    public float liftG() { return this.liftG; }
    public float liftB() { return this.liftB; }
    public float gammaR() { return this.gammaR; }
    public float gammaG() { return this.gammaG; }
    public float gammaB() { return this.gammaB; }
    public float gainR() { return this.gainR; }
    public float gainG() { return this.gainG; }
    public float gainB() { return this.gainB; }
    public float invertAmount() { return this.invertAmount; }
    public String lutId() { return this.lutId; }
    public float lutStrength() { return this.lutStrength; }

    public boolean vignetteEnabled() { return this.vignetteEnabled; }
    public int vignetteColor() { return this.vignetteColor; }
    public float vignetteRadius() { return this.vignetteRadius; }
    public float vignetteSoftness() { return this.vignetteSoftness; }
    public float vignetteIntensity() { return this.vignetteIntensity; }
    public PostFxBlendMode vignetteBlendMode() { return this.vignetteBlendMode; }

    public List<PostFxOverlayLayer> overlays() { return this.overlays; }

    public float scanlineStrength() { return this.scanlineStrength; }
    public float scanlineDensity() { return this.scanlineDensity; }
    public float grainStrength() { return this.grainStrength; }
    public float barrelDistortion() { return this.barrelDistortion; }
    public float chromaticAberration() { return this.chromaticAberration; }
    public float glitchStrength() { return this.glitchStrength; }
    public float glitchSpeed() { return this.glitchSpeed; }
    public float sepiaAmount() { return this.sepiaAmount; }
    public float blurStrength() { return this.blurStrength; }
    public boolean dofEnabled() { return this.dofEnabled; }
    public float dofFocusDist() { return this.dofFocusDist; }
    public float dofFocusRange() { return this.dofFocusRange; }
    public float pixelSize() { return this.pixelSize; }
    public float waveDistortionStrength() { return this.waveDistortionStrength; }
    public float waveDistortionSpeed() { return this.waveDistortionSpeed; }
    public boolean depthFogEnabled() { return this.depthFogEnabled; }
    public int depthFogColor() { return this.depthFogColor; }
    public float depthFogStart() { return this.depthFogStart; }
    public float depthFogDensity() { return this.depthFogDensity; }
    public float nightVisionStrength() { return this.nightVisionStrength; }
    public int nightVisionColor() { return this.nightVisionColor; }
    public float thermalStrength() { return this.thermalStrength; }
    public float thermalRange() { return this.thermalRange; }
    public boolean sonarEnabled() { return this.sonarEnabled; }
    public int sonarColor() { return this.sonarColor; }
    public float sonarSpeed() { return this.sonarSpeed; }
    public float sonarRange() { return this.sonarRange; }
    public float sonarWidth() { return this.sonarWidth; }
    public float edgeOutlineStrength() { return this.edgeOutlineStrength; }
    public int edgeColor() { return this.edgeColor; }
    public float edgeThreshold() { return this.edgeThreshold; }

    public List<PostFxModulator> modulators() { return this.modulators; }

    public String customShaderId() { return this.customShaderId; }
    public float customParam1() { return this.customParam1; }
    public float customParam2() { return this.customParam2; }
    public float customParam3() { return this.customParam3; }
    public float customParam4() { return this.customParam4; }
    public int customColor() { return this.customColor; }

    /** Convenience check: true when spatial/ping-pong FBO pass is needed in Phase 8.2 renderer. */
    public boolean needsSpatialPass() {
        return this.blurStrength > 0.001f
                || this.dofEnabled
                || Math.abs(this.barrelDistortion) > 0.001f
                || this.pixelSize > 1.01f
                || this.waveDistortionStrength > 0.001f
                || this.edgeOutlineStrength > 0.001f
                || !this.customShaderId.isEmpty();
    }

    // ------------------------------------------------------------------
    // NBT Serialization
    // ------------------------------------------------------------------

    public CompoundTag toTag() {
        final CompoundTag t = new CompoundTag();
        t.putString("Id", this.id);
        t.putString("DisplayName", this.displayName);
        t.putBoolean("BuiltIn", this.builtIn);
        t.putString("RenderLayer", this.renderLayer.serializedName());
        t.putString("BlendMode", this.blendMode.serializedName());
        t.putFloat("MasterStrength", this.masterStrength);

        t.putBoolean("TintEnabled", this.tintEnabled);
        t.putInt("TintColor", this.tintColor);
        t.putFloat("TintOpacity", this.tintOpacity);
        t.putString("TintBlendMode", this.tintBlendMode.serializedName());

        t.putFloat("Exposure", this.exposure);
        t.putFloat("Contrast", this.contrast);
        t.putFloat("Saturation", this.saturation);
        t.putFloat("Temperature", this.temperature);
        t.putFloat("TintShift", this.tintShift);
        t.putFloat("LiftR", this.liftR);
        t.putFloat("LiftG", this.liftG);
        t.putFloat("LiftB", this.liftB);
        t.putFloat("GammaR", this.gammaR);
        t.putFloat("GammaG", this.gammaG);
        t.putFloat("GammaB", this.gammaB);
        t.putFloat("GainR", this.gainR);
        t.putFloat("GainG", this.gainG);
        t.putFloat("GainB", this.gainB);
        t.putFloat("InvertAmount", this.invertAmount);
        t.putString("LutId", this.lutId);
        t.putFloat("LutStrength", this.lutStrength);

        t.putBoolean("VignetteEnabled", this.vignetteEnabled);
        t.putInt("VignetteColor", this.vignetteColor);
        t.putFloat("VignetteRadius", this.vignetteRadius);
        t.putFloat("VignetteSoftness", this.vignetteSoftness);
        t.putFloat("VignetteIntensity", this.vignetteIntensity);
        t.putString("VignetteBlendMode", this.vignetteBlendMode.serializedName());

        if (!this.overlays.isEmpty()) {
            final ListTag ovList = new ListTag();
            for (final PostFxOverlayLayer ov : this.overlays) {
                ovList.add(ov.toTag());
            }
            t.put("Overlays", ovList);
        }

        t.putFloat("ScanlineStrength", this.scanlineStrength);
        t.putFloat("ScanlineDensity", this.scanlineDensity);
        t.putFloat("GrainStrength", this.grainStrength);
        t.putFloat("BarrelDistortion", this.barrelDistortion);
        t.putFloat("ChromaticAberration", this.chromaticAberration);
        t.putFloat("GlitchStrength", this.glitchStrength);
        t.putFloat("GlitchSpeed", this.glitchSpeed);
        t.putFloat("SepiaAmount", this.sepiaAmount);
        t.putFloat("BlurStrength", this.blurStrength);
        t.putBoolean("DofEnabled", this.dofEnabled);
        t.putFloat("DofFocusDist", this.dofFocusDist);
        t.putFloat("DofFocusRange", this.dofFocusRange);
        t.putFloat("PixelSize", this.pixelSize);
        t.putFloat("WaveDistortionStrength", this.waveDistortionStrength);
        t.putFloat("WaveDistortionSpeed", this.waveDistortionSpeed);
        t.putBoolean("DepthFogEnabled", this.depthFogEnabled);
        t.putInt("DepthFogColor", this.depthFogColor);
        t.putFloat("DepthFogStart", this.depthFogStart);
        t.putFloat("DepthFogDensity", this.depthFogDensity);
        t.putFloat("NightVisionStrength", this.nightVisionStrength);
        t.putInt("NightVisionColor", this.nightVisionColor);
        t.putFloat("ThermalStrength", this.thermalStrength);
        t.putFloat("ThermalRange", this.thermalRange);
        t.putBoolean("SonarEnabled", this.sonarEnabled);
        t.putInt("SonarColor", this.sonarColor);
        t.putFloat("SonarSpeed", this.sonarSpeed);
        t.putFloat("SonarRange", this.sonarRange);
        t.putFloat("SonarWidth", this.sonarWidth);
        t.putFloat("EdgeOutlineStrength", this.edgeOutlineStrength);
        t.putInt("EdgeColor", this.edgeColor);
        t.putFloat("EdgeThreshold", this.edgeThreshold);

        if (!this.modulators.isEmpty()) {
            final ListTag modList = new ListTag();
            for (final PostFxModulator m : this.modulators) {
                modList.add(m.toTag());
            }
            t.put("Modulators", modList);
        }

        t.putString("CustomShaderId", this.customShaderId);
        t.putFloat("CustomParam1", this.customParam1);
        t.putFloat("CustomParam2", this.customParam2);
        t.putFloat("CustomParam3", this.customParam3);
        t.putFloat("CustomParam4", this.customParam4);
        t.putInt("CustomColor", this.customColor);
        return t;
    }

    public static PostFxPreset fromTag(final CompoundTag t) {
        if (t == null) {
            return builder("unnamed").build();
        }
        final Builder b = builder(t.getString("Id"));
        b.displayName(t.getString("DisplayName"));
        b.builtIn(t.getBoolean("BuiltIn"));
        if (t.contains("RenderLayer")) b.renderLayer(PostFxRenderLayer.byName(t.getString("RenderLayer")));
        if (t.contains("BlendMode")) b.blendMode(PostFxBlendMode.byName(t.getString("BlendMode")));
        if (t.contains("MasterStrength")) b.masterStrength(t.getFloat("MasterStrength"));

        b.tintEnabled(t.getBoolean("TintEnabled"));
        if (t.contains("TintColor")) b.tintColor(t.getInt("TintColor"));
        if (t.contains("TintOpacity")) b.tintOpacity(t.getFloat("TintOpacity"));
        if (t.contains("TintBlendMode")) b.tintBlendMode(PostFxBlendMode.byName(t.getString("TintBlendMode")));

        if (t.contains("Exposure")) b.exposure(t.getFloat("Exposure"));
        if (t.contains("Contrast")) b.contrast(t.getFloat("Contrast"));
        if (t.contains("Saturation")) b.saturation(t.getFloat("Saturation"));
        if (t.contains("Temperature")) b.temperature(t.getFloat("Temperature"));
        if (t.contains("TintShift")) b.tintShift(t.getFloat("TintShift"));
        if (t.contains("LiftR") || t.contains("LiftG") || t.contains("LiftB")) {
            b.lift(t.getFloat("LiftR"), t.getFloat("LiftG"), t.getFloat("LiftB"));
        }
        if (t.contains("GammaR") || t.contains("GammaG") || t.contains("GammaB")) {
            b.gamma(
                    t.contains("GammaR") ? t.getFloat("GammaR") : 1.0f,
                    t.contains("GammaG") ? t.getFloat("GammaG") : 1.0f,
                    t.contains("GammaB") ? t.getFloat("GammaB") : 1.0f
            );
        }
        if (t.contains("GainR") || t.contains("GainG") || t.contains("GainB")) {
            b.gain(
                    t.contains("GainR") ? t.getFloat("GainR") : 1.0f,
                    t.contains("GainG") ? t.getFloat("GainG") : 1.0f,
                    t.contains("GainB") ? t.getFloat("GainB") : 1.0f
            );
        }
        if (t.contains("InvertAmount")) b.invertAmount(t.getFloat("InvertAmount"));
        if (t.contains("LutId")) b.lutId(t.getString("LutId"));
        if (t.contains("LutStrength")) b.lutStrength(t.getFloat("LutStrength"));

        b.vignetteEnabled(t.getBoolean("VignetteEnabled"));
        if (t.contains("VignetteColor")) b.vignetteColor(t.getInt("VignetteColor"));
        if (t.contains("VignetteRadius")) b.vignetteRadius(t.getFloat("VignetteRadius"));
        if (t.contains("VignetteSoftness")) b.vignetteSoftness(t.getFloat("VignetteSoftness"));
        if (t.contains("VignetteIntensity")) b.vignetteIntensity(t.getFloat("VignetteIntensity"));
        if (t.contains("VignetteBlendMode")) b.vignetteBlendMode(PostFxBlendMode.byName(t.getString("VignetteBlendMode")));

        if (t.contains("Overlays", Tag.TAG_LIST)) {
            final ListTag ovList = t.getList("Overlays", Tag.TAG_COMPOUND);
            for (int i = 0; i < ovList.size() && i < PostFxOverlayLayer.MAX_OVERLAYS; i++) {
                b.addOverlay(PostFxOverlayLayer.fromTag(ovList.getCompound(i)));
            }
        }

        if (t.contains("ScanlineStrength")) b.scanlineStrength(t.getFloat("ScanlineStrength"));
        if (t.contains("ScanlineDensity")) b.scanlineDensity(t.getFloat("ScanlineDensity"));
        if (t.contains("GrainStrength")) b.grainStrength(t.getFloat("GrainStrength"));
        if (t.contains("BarrelDistortion")) b.barrelDistortion(t.getFloat("BarrelDistortion"));
        if (t.contains("ChromaticAberration")) b.chromaticAberration(t.getFloat("ChromaticAberration"));
        if (t.contains("GlitchStrength")) b.glitchStrength(t.getFloat("GlitchStrength"));
        if (t.contains("GlitchSpeed")) b.glitchSpeed(t.getFloat("GlitchSpeed"));
        if (t.contains("SepiaAmount")) b.sepiaAmount(t.getFloat("SepiaAmount"));
        if (t.contains("BlurStrength")) b.blurStrength(t.getFloat("BlurStrength"));
        b.dofEnabled(t.getBoolean("DofEnabled"));
        if (t.contains("DofFocusDist")) b.dofFocusDist(t.getFloat("DofFocusDist"));
        if (t.contains("DofFocusRange")) b.dofFocusRange(t.getFloat("DofFocusRange"));
        if (t.contains("PixelSize")) b.pixelSize(t.getFloat("PixelSize"));
        if (t.contains("WaveDistortionStrength")) b.waveDistortionStrength(t.getFloat("WaveDistortionStrength"));
        if (t.contains("WaveDistortionSpeed")) b.waveDistortionSpeed(t.getFloat("WaveDistortionSpeed"));
        b.depthFogEnabled(t.getBoolean("DepthFogEnabled"));
        if (t.contains("DepthFogColor")) b.depthFogColor(t.getInt("DepthFogColor"));
        if (t.contains("DepthFogStart")) b.depthFogStart(t.getFloat("DepthFogStart"));
        if (t.contains("DepthFogDensity")) b.depthFogDensity(t.getFloat("DepthFogDensity"));
        if (t.contains("NightVisionStrength")) b.nightVisionStrength(t.getFloat("NightVisionStrength"));
        if (t.contains("NightVisionColor")) b.nightVisionColor(t.getInt("NightVisionColor"));
        if (t.contains("ThermalStrength")) b.thermalStrength(t.getFloat("ThermalStrength"));
        if (t.contains("ThermalRange")) b.thermalRange(t.getFloat("ThermalRange"));
        b.sonarEnabled(t.getBoolean("SonarEnabled"));
        if (t.contains("SonarColor")) b.sonarColor(t.getInt("SonarColor"));
        if (t.contains("SonarSpeed")) b.sonarSpeed(t.getFloat("SonarSpeed"));
        if (t.contains("SonarRange")) b.sonarRange(t.getFloat("SonarRange"));
        if (t.contains("SonarWidth")) b.sonarWidth(t.getFloat("SonarWidth"));
        if (t.contains("EdgeOutlineStrength")) b.edgeOutlineStrength(t.getFloat("EdgeOutlineStrength"));
        if (t.contains("EdgeColor")) b.edgeColor(t.getInt("EdgeColor"));
        if (t.contains("EdgeThreshold")) b.edgeThreshold(t.getFloat("EdgeThreshold"));

        if (t.contains("Modulators", Tag.TAG_LIST)) {
            final ListTag modList = t.getList("Modulators", Tag.TAG_COMPOUND);
            for (int i = 0; i < modList.size() && i < PostFxModulator.MAX_MODULATORS; i++) {
                b.addModulator(PostFxModulator.fromTag(modList.getCompound(i)));
            }
        }

        if (t.contains("CustomShaderId")) b.customShaderId(t.getString("CustomShaderId"));
        if (t.contains("CustomParam1")) b.customParam1(t.getFloat("CustomParam1"));
        if (t.contains("CustomParam2")) b.customParam2(t.getFloat("CustomParam2"));
        if (t.contains("CustomParam3")) b.customParam3(t.getFloat("CustomParam3"));
        if (t.contains("CustomParam4")) b.customParam4(t.getFloat("CustomParam4"));
        if (t.contains("CustomColor")) b.customColor(t.getInt("CustomColor"));
        return b.build();
    }

    // ------------------------------------------------------------------
    // Network Serialization (strict decode bounds BEFORE allocation)
    // ------------------------------------------------------------------

    public void toBuf(final FriendlyByteBuf buf) {
        buf.writeUtf(this.id, MAX_ID_LEN);
        buf.writeUtf(this.displayName, MAX_DISPLAY_NAME_LEN);
        buf.writeBoolean(this.builtIn);
        buf.writeVarInt(this.renderLayer.id());
        buf.writeVarInt(this.blendMode.id());
        buf.writeFloat(this.masterStrength);

        buf.writeBoolean(this.tintEnabled);
        buf.writeInt(this.tintColor);
        buf.writeFloat(this.tintOpacity);
        buf.writeVarInt(this.tintBlendMode.id());

        buf.writeFloat(this.exposure);
        buf.writeFloat(this.contrast);
        buf.writeFloat(this.saturation);
        buf.writeFloat(this.temperature);
        buf.writeFloat(this.tintShift);
        buf.writeFloat(this.liftR);
        buf.writeFloat(this.liftG);
        buf.writeFloat(this.liftB);
        buf.writeFloat(this.gammaR);
        buf.writeFloat(this.gammaG);
        buf.writeFloat(this.gammaB);
        buf.writeFloat(this.gainR);
        buf.writeFloat(this.gainG);
        buf.writeFloat(this.gainB);
        buf.writeFloat(this.invertAmount);
        buf.writeUtf(this.lutId, MAX_ASSET_ID_LEN);
        buf.writeFloat(this.lutStrength);

        buf.writeBoolean(this.vignetteEnabled);
        buf.writeInt(this.vignetteColor);
        buf.writeFloat(this.vignetteRadius);
        buf.writeFloat(this.vignetteSoftness);
        buf.writeFloat(this.vignetteIntensity);
        buf.writeVarInt(this.vignetteBlendMode.id());

        buf.writeVarInt(this.overlays.size());
        for (final PostFxOverlayLayer ov : this.overlays) {
            ov.toBuf(buf);
        }

        buf.writeFloat(this.scanlineStrength);
        buf.writeFloat(this.scanlineDensity);
        buf.writeFloat(this.grainStrength);
        buf.writeFloat(this.barrelDistortion);
        buf.writeFloat(this.chromaticAberration);
        buf.writeFloat(this.glitchStrength);
        buf.writeFloat(this.glitchSpeed);
        buf.writeFloat(this.sepiaAmount);
        buf.writeFloat(this.blurStrength);
        buf.writeBoolean(this.dofEnabled);
        buf.writeFloat(this.dofFocusDist);
        buf.writeFloat(this.dofFocusRange);
        buf.writeFloat(this.pixelSize);
        buf.writeFloat(this.waveDistortionStrength);
        buf.writeFloat(this.waveDistortionSpeed);
        buf.writeBoolean(this.depthFogEnabled);
        buf.writeInt(this.depthFogColor);
        buf.writeFloat(this.depthFogStart);
        buf.writeFloat(this.depthFogDensity);
        buf.writeFloat(this.nightVisionStrength);
        buf.writeInt(this.nightVisionColor);
        buf.writeFloat(this.thermalStrength);
        buf.writeFloat(this.thermalRange);
        buf.writeBoolean(this.sonarEnabled);
        buf.writeInt(this.sonarColor);
        buf.writeFloat(this.sonarSpeed);
        buf.writeFloat(this.sonarRange);
        buf.writeFloat(this.sonarWidth);
        buf.writeFloat(this.edgeOutlineStrength);
        buf.writeInt(this.edgeColor);
        buf.writeFloat(this.edgeThreshold);

        buf.writeVarInt(this.modulators.size());
        for (final PostFxModulator m : this.modulators) {
            m.toBuf(buf);
        }

        buf.writeUtf(this.customShaderId, MAX_ASSET_ID_LEN);
        buf.writeFloat(this.customParam1);
        buf.writeFloat(this.customParam2);
        buf.writeFloat(this.customParam3);
        buf.writeFloat(this.customParam4);
        buf.writeInt(this.customColor);
    }

    public static PostFxPreset fromBuf(final FriendlyByteBuf buf) {
        final String id = buf.readUtf(MAX_ID_LEN);
        final Builder b = builder(id);
        b.displayName(buf.readUtf(MAX_DISPLAY_NAME_LEN));
        b.builtIn(buf.readBoolean());
        b.renderLayer(PostFxRenderLayer.fromId(buf.readVarInt()));
        b.blendMode(PostFxBlendMode.fromId(buf.readVarInt()));
        b.masterStrength(buf.readFloat());

        b.tintEnabled(buf.readBoolean());
        b.tintColor(buf.readInt());
        b.tintOpacity(buf.readFloat());
        b.tintBlendMode(PostFxBlendMode.fromId(buf.readVarInt()));

        b.exposure(buf.readFloat());
        b.contrast(buf.readFloat());
        b.saturation(buf.readFloat());
        b.temperature(buf.readFloat());
        b.tintShift(buf.readFloat());
        b.lift(buf.readFloat(), buf.readFloat(), buf.readFloat());
        b.gamma(buf.readFloat(), buf.readFloat(), buf.readFloat());
        b.gain(buf.readFloat(), buf.readFloat(), buf.readFloat());
        b.invertAmount(buf.readFloat());
        b.lutId(buf.readUtf(MAX_ASSET_ID_LEN));
        b.lutStrength(buf.readFloat());

        b.vignetteEnabled(buf.readBoolean());
        b.vignetteColor(buf.readInt());
        b.vignetteRadius(buf.readFloat());
        b.vignetteSoftness(buf.readFloat());
        b.vignetteIntensity(buf.readFloat());
        b.vignetteBlendMode(PostFxBlendMode.fromId(buf.readVarInt()));

        final int ovCount = buf.readVarInt();
        if (ovCount < 0 || ovCount > PostFxOverlayLayer.MAX_OVERLAYS) {
            throw new IllegalArgumentException("Invalid overlay count: " + ovCount);
        }
        for (int i = 0; i < ovCount; i++) {
            b.addOverlay(PostFxOverlayLayer.fromBuf(buf));
        }

        b.scanlineStrength(buf.readFloat());
        b.scanlineDensity(buf.readFloat());
        b.grainStrength(buf.readFloat());
        b.barrelDistortion(buf.readFloat());
        b.chromaticAberration(buf.readFloat());
        b.glitchStrength(buf.readFloat());
        b.glitchSpeed(buf.readFloat());
        b.sepiaAmount(buf.readFloat());
        b.blurStrength(buf.readFloat());
        b.dofEnabled(buf.readBoolean());
        b.dofFocusDist(buf.readFloat());
        b.dofFocusRange(buf.readFloat());
        b.pixelSize(buf.readFloat());
        b.waveDistortionStrength(buf.readFloat());
        b.waveDistortionSpeed(buf.readFloat());
        b.depthFogEnabled(buf.readBoolean());
        b.depthFogColor(buf.readInt());
        b.depthFogStart(buf.readFloat());
        b.depthFogDensity(buf.readFloat());
        b.nightVisionStrength(buf.readFloat());
        b.nightVisionColor(buf.readInt());
        b.thermalStrength(buf.readFloat());
        b.thermalRange(buf.readFloat());
        b.sonarEnabled(buf.readBoolean());
        b.sonarColor(buf.readInt());
        b.sonarSpeed(buf.readFloat());
        b.sonarRange(buf.readFloat());
        b.sonarWidth(buf.readFloat());
        b.edgeOutlineStrength(buf.readFloat());
        b.edgeColor(buf.readInt());
        b.edgeThreshold(buf.readFloat());

        final int modCount = buf.readVarInt();
        if (modCount < 0 || modCount > PostFxModulator.MAX_MODULATORS) {
            throw new IllegalArgumentException("Invalid modulator count: " + modCount);
        }
        for (int i = 0; i < modCount; i++) {
            b.addModulator(PostFxModulator.fromBuf(buf));
        }

        b.customShaderId(buf.readUtf(MAX_ASSET_ID_LEN));
        b.customParam1(buf.readFloat());
        b.customParam2(buf.readFloat());
        b.customParam3(buf.readFloat());
        b.customParam4(buf.readFloat());
        b.customColor(buf.readInt());
        return b.build();
    }

    // ------------------------------------------------------------------
    // Equality & HashCode
    // ------------------------------------------------------------------

    @Override
    public boolean equals(final Object o) {
        if (this == o) return true;
        if (!(o instanceof PostFxPreset that)) return false;
        return this.builtIn == that.builtIn
                && Float.compare(that.masterStrength, this.masterStrength) == 0
                && this.tintEnabled == that.tintEnabled
                && this.tintColor == that.tintColor
                && Float.compare(that.tintOpacity, this.tintOpacity) == 0
                && Float.compare(that.exposure, this.exposure) == 0
                && Float.compare(that.contrast, this.contrast) == 0
                && Float.compare(that.saturation, this.saturation) == 0
                && Float.compare(that.temperature, this.temperature) == 0
                && Float.compare(that.tintShift, this.tintShift) == 0
                && Float.compare(that.liftR, this.liftR) == 0
                && Float.compare(that.liftG, this.liftG) == 0
                && Float.compare(that.liftB, this.liftB) == 0
                && Float.compare(that.gammaR, this.gammaR) == 0
                && Float.compare(that.gammaG, this.gammaG) == 0
                && Float.compare(that.gammaB, this.gammaB) == 0
                && Float.compare(that.gainR, this.gainR) == 0
                && Float.compare(that.gainG, this.gainG) == 0
                && Float.compare(that.gainB, this.gainB) == 0
                && Float.compare(that.invertAmount, this.invertAmount) == 0
                && Float.compare(that.lutStrength, this.lutStrength) == 0
                && this.vignetteEnabled == that.vignetteEnabled
                && this.vignetteColor == that.vignetteColor
                && Float.compare(that.vignetteRadius, this.vignetteRadius) == 0
                && Float.compare(that.vignetteSoftness, this.vignetteSoftness) == 0
                && Float.compare(that.vignetteIntensity, this.vignetteIntensity) == 0
                && Float.compare(that.scanlineStrength, this.scanlineStrength) == 0
                && Float.compare(that.scanlineDensity, this.scanlineDensity) == 0
                && Float.compare(that.grainStrength, this.grainStrength) == 0
                && Float.compare(that.barrelDistortion, this.barrelDistortion) == 0
                && Float.compare(that.chromaticAberration, this.chromaticAberration) == 0
                && Float.compare(that.glitchStrength, this.glitchStrength) == 0
                && Float.compare(that.glitchSpeed, this.glitchSpeed) == 0
                && Float.compare(that.sepiaAmount, this.sepiaAmount) == 0
                && Float.compare(that.blurStrength, this.blurStrength) == 0
                && this.dofEnabled == that.dofEnabled
                && Float.compare(that.dofFocusDist, this.dofFocusDist) == 0
                && Float.compare(that.dofFocusRange, this.dofFocusRange) == 0
                && Float.compare(that.pixelSize, this.pixelSize) == 0
                && Float.compare(that.waveDistortionStrength, this.waveDistortionStrength) == 0
                && Float.compare(that.waveDistortionSpeed, this.waveDistortionSpeed) == 0
                && this.depthFogEnabled == that.depthFogEnabled
                && this.depthFogColor == that.depthFogColor
                && Float.compare(that.depthFogStart, this.depthFogStart) == 0
                && Float.compare(that.depthFogDensity, this.depthFogDensity) == 0
                && Float.compare(that.nightVisionStrength, this.nightVisionStrength) == 0
                && this.nightVisionColor == that.nightVisionColor
                && Float.compare(that.thermalStrength, this.thermalStrength) == 0
                && Float.compare(that.thermalRange, this.thermalRange) == 0
                && this.sonarEnabled == that.sonarEnabled
                && this.sonarColor == that.sonarColor
                && Float.compare(that.sonarSpeed, this.sonarSpeed) == 0
                && Float.compare(that.sonarRange, this.sonarRange) == 0
                && Float.compare(that.sonarWidth, this.sonarWidth) == 0
                && Float.compare(that.edgeOutlineStrength, this.edgeOutlineStrength) == 0
                && this.edgeColor == that.edgeColor
                && Float.compare(that.edgeThreshold, this.edgeThreshold) == 0
                && Float.compare(that.customParam1, this.customParam1) == 0
                && Float.compare(that.customParam2, this.customParam2) == 0
                && Float.compare(that.customParam3, this.customParam3) == 0
                && Float.compare(that.customParam4, this.customParam4) == 0
                && this.customColor == that.customColor
                && this.id.equals(that.id)
                && this.displayName.equals(that.displayName)
                && this.renderLayer == that.renderLayer
                && this.blendMode == that.blendMode
                && this.tintBlendMode == that.tintBlendMode
                && this.lutId.equals(that.lutId)
                && this.vignetteBlendMode == that.vignetteBlendMode
                && this.overlays.equals(that.overlays)
                && this.modulators.equals(that.modulators)
                && this.customShaderId.equals(that.customShaderId);
    }

    @Override
    public int hashCode() {
        int h = 1;
        // Meta
        h = 31 * h + this.id.hashCode();
        h = 31 * h + this.displayName.hashCode();
        h = 31 * h + Boolean.hashCode(this.builtIn);
        h = 31 * h + this.renderLayer.hashCode();
        h = 31 * h + this.blendMode.hashCode();
        h = 31 * h + Float.hashCode(this.masterStrength);
        // Block 1: Tint
        h = 31 * h + Boolean.hashCode(this.tintEnabled);
        h = 31 * h + this.tintColor;
        h = 31 * h + Float.hashCode(this.tintOpacity);
        h = 31 * h + this.tintBlendMode.hashCode();
        // Block 2: Color Grading & LUT
        h = 31 * h + Float.hashCode(this.exposure);
        h = 31 * h + Float.hashCode(this.contrast);
        h = 31 * h + Float.hashCode(this.saturation);
        h = 31 * h + Float.hashCode(this.temperature);
        h = 31 * h + Float.hashCode(this.tintShift);
        h = 31 * h + Float.hashCode(this.liftR);
        h = 31 * h + Float.hashCode(this.liftG);
        h = 31 * h + Float.hashCode(this.liftB);
        h = 31 * h + Float.hashCode(this.gammaR);
        h = 31 * h + Float.hashCode(this.gammaG);
        h = 31 * h + Float.hashCode(this.gammaB);
        h = 31 * h + Float.hashCode(this.gainR);
        h = 31 * h + Float.hashCode(this.gainG);
        h = 31 * h + Float.hashCode(this.gainB);
        h = 31 * h + Float.hashCode(this.invertAmount);
        h = 31 * h + this.lutId.hashCode();
        h = 31 * h + Float.hashCode(this.lutStrength);
        // Block 3: Vignette
        h = 31 * h + Boolean.hashCode(this.vignetteEnabled);
        h = 31 * h + this.vignetteColor;
        h = 31 * h + Float.hashCode(this.vignetteRadius);
        h = 31 * h + Float.hashCode(this.vignetteSoftness);
        h = 31 * h + Float.hashCode(this.vignetteIntensity);
        h = 31 * h + this.vignetteBlendMode.hashCode();
        // Block 4: Overlays
        h = 31 * h + this.overlays.hashCode();
        // Block 5: Camera / Retro / Spatial / Depth
        h = 31 * h + Float.hashCode(this.scanlineStrength);
        h = 31 * h + Float.hashCode(this.scanlineDensity);
        h = 31 * h + Float.hashCode(this.grainStrength);
        h = 31 * h + Float.hashCode(this.barrelDistortion);
        h = 31 * h + Float.hashCode(this.chromaticAberration);
        h = 31 * h + Float.hashCode(this.glitchStrength);
        h = 31 * h + Float.hashCode(this.glitchSpeed);
        h = 31 * h + Float.hashCode(this.sepiaAmount);
        h = 31 * h + Float.hashCode(this.blurStrength);
        h = 31 * h + Boolean.hashCode(this.dofEnabled);
        h = 31 * h + Float.hashCode(this.dofFocusDist);
        h = 31 * h + Float.hashCode(this.dofFocusRange);
        h = 31 * h + Float.hashCode(this.pixelSize);
        h = 31 * h + Float.hashCode(this.waveDistortionStrength);
        h = 31 * h + Float.hashCode(this.waveDistortionSpeed);
        h = 31 * h + Boolean.hashCode(this.depthFogEnabled);
        h = 31 * h + this.depthFogColor;
        h = 31 * h + Float.hashCode(this.depthFogStart);
        h = 31 * h + Float.hashCode(this.depthFogDensity);
        h = 31 * h + Float.hashCode(this.nightVisionStrength);
        h = 31 * h + this.nightVisionColor;
        h = 31 * h + Float.hashCode(this.thermalStrength);
        h = 31 * h + Float.hashCode(this.thermalRange);
        h = 31 * h + Boolean.hashCode(this.sonarEnabled);
        h = 31 * h + this.sonarColor;
        h = 31 * h + Float.hashCode(this.sonarSpeed);
        h = 31 * h + Float.hashCode(this.sonarRange);
        h = 31 * h + Float.hashCode(this.sonarWidth);
        h = 31 * h + Float.hashCode(this.edgeOutlineStrength);
        h = 31 * h + this.edgeColor;
        h = 31 * h + Float.hashCode(this.edgeThreshold);
        // Block 6: Modulators
        h = 31 * h + this.modulators.hashCode();
        // Block 7: Custom GLSL Shader
        h = 31 * h + this.customShaderId.hashCode();
        h = 31 * h + Float.hashCode(this.customParam1);
        h = 31 * h + Float.hashCode(this.customParam2);
        h = 31 * h + Float.hashCode(this.customParam3);
        h = 31 * h + Float.hashCode(this.customParam4);
        h = 31 * h + this.customColor;
        return h;
    }

    // ------------------------------------------------------------------
    // Builder
    // ------------------------------------------------------------------

    public static final class Builder {
        private String id;
        private String displayName = "";
        private boolean builtIn = false;
        private PostFxRenderLayer renderLayer = PostFxRenderLayer.BELOW_UI;
        private PostFxBlendMode blendMode = PostFxBlendMode.OVERRIDE;
        private float masterStrength = 1.0f;

        private boolean tintEnabled = false;
        private int tintColor = 0xFFFFFF;
        private float tintOpacity = 0.0f;
        private PostFxBlendMode tintBlendMode = PostFxBlendMode.NORMAL;

        private float exposure = 0.0f;
        private float contrast = 1.0f;
        private float saturation = 1.0f;
        private float temperature = 0.0f;
        private float tintShift = 0.0f;
        private float liftR = 0.0f, liftG = 0.0f, liftB = 0.0f;
        private float gammaR = 1.0f, gammaG = 1.0f, gammaB = 1.0f;
        private float gainR = 1.0f, gainG = 1.0f, gainB = 1.0f;
        private float invertAmount = 0.0f;
        private String lutId = "";
        private float lutStrength = 1.0f;

        private boolean vignetteEnabled = false;
        private int vignetteColor = 0x000000;
        private float vignetteRadius = 0.75f;
        private float vignetteSoftness = 0.45f;
        private float vignetteIntensity = 0.0f;
        private PostFxBlendMode vignetteBlendMode = PostFxBlendMode.MULTIPLY;

        private final List<PostFxOverlayLayer> overlays = new ArrayList<>();

        private float scanlineStrength = 0.0f;
        private float scanlineDensity = 360.0f;
        private float grainStrength = 0.0f;
        private float barrelDistortion = 0.0f;
        private float chromaticAberration = 0.0f;
        private float glitchStrength = 0.0f;
        private float glitchSpeed = 2.0f;
        private float sepiaAmount = 0.0f;
        private float blurStrength = 0.0f;
        private boolean dofEnabled = false;
        private float dofFocusDist = 12.0f;
        private float dofFocusRange = 10.0f;
        private float pixelSize = 1.0f;
        private float waveDistortionStrength = 0.0f;
        private float waveDistortionSpeed = 2.0f;
        private boolean depthFogEnabled = false;
        private int depthFogColor = 0x101820;
        private float depthFogStart = 12.0f;
        private float depthFogDensity = 0.0f;
        private float nightVisionStrength = 0.0f;
        private int nightVisionColor = 0x39FF5A;
        private float thermalStrength = 0.0f;
        private float thermalRange = 64.0f;
        private boolean sonarEnabled = false;
        private int sonarColor = 0x33E6FF;
        private float sonarSpeed = 24.0f;
        private float sonarRange = 64.0f;
        private float sonarWidth = 4.0f;
        private float edgeOutlineStrength = 0.0f;
        private int edgeColor = 0xFFFFFF;
        private float edgeThreshold = 0.15f;

        private final List<PostFxModulator> modulators = new ArrayList<>();

        private String customShaderId = "";
        private float customParam1 = 0.0f;
        private float customParam2 = 0.0f;
        private float customParam3 = 0.0f;
        private float customParam4 = 0.0f;
        private int customColor = 0xFFFFFF;

        public Builder(final String id) {
            this.id = id;
        }

        public Builder id(final String v) { this.id = v; return this; }
        public Builder displayName(final String v) { this.displayName = v; return this; }
        public Builder builtIn(final boolean v) { this.builtIn = v; return this; }
        public Builder renderLayer(final PostFxRenderLayer v) { this.renderLayer = v; return this; }
        public Builder blendMode(final PostFxBlendMode v) { this.blendMode = v; return this; }
        public Builder masterStrength(final float v) { this.masterStrength = v; return this; }

        public Builder tintEnabled(final boolean v) { this.tintEnabled = v; return this; }
        public Builder tintColor(final int rgb) { this.tintColor = rgb; return this; }
        public Builder tintOpacity(final float v) { this.tintOpacity = v; return this; }
        public Builder tintBlendMode(final PostFxBlendMode v) { this.tintBlendMode = v; return this; }

        public Builder exposure(final float v) { this.exposure = v; return this; }
        public Builder contrast(final float v) { this.contrast = v; return this; }
        public Builder saturation(final float v) { this.saturation = v; return this; }
        public Builder temperature(final float v) { this.temperature = v; return this; }
        public Builder tintShift(final float v) { this.tintShift = v; return this; }
        public Builder lift(final float r, final float g, final float b) {
            this.liftR = r; this.liftG = g; this.liftB = b; return this;
        }
        public Builder gamma(final float r, final float g, final float b) {
            this.gammaR = r; this.gammaG = g; this.gammaB = b; return this;
        }
        public Builder gain(final float r, final float g, final float b) {
            this.gainR = r; this.gainG = g; this.gainB = b; return this;
        }
        public Builder invertAmount(final float v) { this.invertAmount = v; return this; }
        public Builder lutId(final String v) { this.lutId = v; return this; }
        public Builder lutStrength(final float v) { this.lutStrength = v; return this; }

        public Builder vignetteEnabled(final boolean v) { this.vignetteEnabled = v; return this; }
        public Builder vignetteColor(final int rgb) { this.vignetteColor = rgb; return this; }
        public Builder vignetteRadius(final float v) { this.vignetteRadius = v; return this; }
        public Builder vignetteSoftness(final float v) { this.vignetteSoftness = v; return this; }
        public Builder vignetteIntensity(final float v) { this.vignetteIntensity = v; return this; }
        public Builder vignetteBlendMode(final PostFxBlendMode v) { this.vignetteBlendMode = v; return this; }

        public Builder clearOverlays() { this.overlays.clear(); return this; }
        public Builder addOverlay(final PostFxOverlayLayer layer) {
            if (layer != null && this.overlays.size() < PostFxOverlayLayer.MAX_OVERLAYS) {
                this.overlays.add(layer);
            }
            return this;
        }

        public Builder scanlineStrength(final float v) { this.scanlineStrength = v; return this; }
        public Builder scanlineDensity(final float v) { this.scanlineDensity = v; return this; }
        public Builder grainStrength(final float v) { this.grainStrength = v; return this; }
        public Builder barrelDistortion(final float v) { this.barrelDistortion = v; return this; }
        public Builder chromaticAberration(final float v) { this.chromaticAberration = v; return this; }
        public Builder glitchStrength(final float v) { this.glitchStrength = v; return this; }
        public Builder glitchSpeed(final float v) { this.glitchSpeed = v; return this; }
        public Builder sepiaAmount(final float v) { this.sepiaAmount = v; return this; }
        public Builder blurStrength(final float v) { this.blurStrength = v; return this; }
        public Builder dofEnabled(final boolean v) { this.dofEnabled = v; return this; }
        public Builder dofFocusDist(final float v) { this.dofFocusDist = v; return this; }
        public Builder dofFocusRange(final float v) { this.dofFocusRange = v; return this; }
        public Builder pixelSize(final float v) { this.pixelSize = v; return this; }
        public Builder waveDistortionStrength(final float v) { this.waveDistortionStrength = v; return this; }
        public Builder waveDistortionSpeed(final float v) { this.waveDistortionSpeed = v; return this; }
        public Builder depthFogEnabled(final boolean v) { this.depthFogEnabled = v; return this; }
        public Builder depthFogColor(final int rgb) { this.depthFogColor = rgb; return this; }
        public Builder depthFogStart(final float v) { this.depthFogStart = v; return this; }
        public Builder depthFogDensity(final float v) { this.depthFogDensity = v; return this; }
        public Builder nightVisionStrength(final float v) { this.nightVisionStrength = v; return this; }
        public Builder nightVisionColor(final int rgb) { this.nightVisionColor = rgb; return this; }
        public Builder thermalStrength(final float v) { this.thermalStrength = v; return this; }
        public Builder thermalRange(final float v) { this.thermalRange = v; return this; }
        public Builder sonarEnabled(final boolean v) { this.sonarEnabled = v; return this; }
        public Builder sonarColor(final int rgb) { this.sonarColor = rgb; return this; }
        public Builder sonarSpeed(final float v) { this.sonarSpeed = v; return this; }
        public Builder sonarRange(final float v) { this.sonarRange = v; return this; }
        public Builder sonarWidth(final float v) { this.sonarWidth = v; return this; }
        public Builder edgeOutlineStrength(final float v) { this.edgeOutlineStrength = v; return this; }
        public Builder edgeColor(final int rgb) { this.edgeColor = rgb; return this; }
        public Builder edgeThreshold(final float v) { this.edgeThreshold = v; return this; }

        public Builder clearModulators() { this.modulators.clear(); return this; }
        public Builder addModulator(final PostFxModulator mod) {
            if (mod != null && this.modulators.size() < PostFxModulator.MAX_MODULATORS) {
                this.modulators.add(mod);
            }
            return this;
        }

        public Builder customShaderId(final String v) { this.customShaderId = v; return this; }
        public Builder customParam1(final float v) { this.customParam1 = v; return this; }
        public Builder customParam2(final float v) { this.customParam2 = v; return this; }
        public Builder customParam3(final float v) { this.customParam3 = v; return this; }
        public Builder customParam4(final float v) { this.customParam4 = v; return this; }
        public Builder customParams(final float p1, final float p2, final float p3, final float p4) {
            this.customParam1 = p1; this.customParam2 = p2; this.customParam3 = p3; this.customParam4 = p4;
            return this;
        }
        public Builder customColor(final int rgb) { this.customColor = rgb; return this; }

        public PostFxPreset build() {
            return new PostFxPreset(this);
        }
    }

    private static float clamp(final float v, final float lo, final float hi) {
        if (!Float.isFinite(v)) {
            return lo;
        }
        return Math.max(lo, Math.min(hi, v));
    }

    private static float finiteOr(final float v, final float fallback) {
        return Float.isFinite(v) ? v : fallback;
    }
}
