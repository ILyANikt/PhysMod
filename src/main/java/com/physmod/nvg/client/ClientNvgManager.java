package com.physmod.nvg.client;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.blaze3d.vertex.VertexFormatElement;
import com.physmod.PhysMod;
import com.physmod.nvg.IrOpticsBlock;
import com.physmod.nvg.IrOpticsBlockEntity;
import com.physmod.nvg.NvgItem;
import com.physmod.nvg.network.C2SToggleNvgPacket;
import com.physmod.nvg.network.NvgNetwork;
import com.physmod.physics.VsBridge;
import com.physmod.postfx.client.ClientPostFxManager;
import com.physmod.postfx.client.PostFxEditorBypass;
import com.physmod.postfx.model.PlayerEffectLayer;
import com.physmod.postfx.model.PostFxBlendMode;
import com.physmod.postfx.model.PostFxPreset;
import com.physmod.postfx.model.PostFxRenderLayer;
import com.physmod.registry.ModSounds;
import net.minecraft.client.CameraType;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.PauseScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.client.renderer.LightTexture;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.block.model.BakedQuad;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.MobType;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.client.event.ClientPlayerNetworkEvent;
import net.minecraftforge.client.event.InputEvent;
import net.minecraftforge.client.event.ScreenEvent;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.ModList;
import net.minecraftforge.fml.common.Mod;
import org.jetbrains.annotations.Nullable;
import org.joml.Matrix4dc;
import org.joml.Quaterniond;
import org.joml.Quaterniondc;
import org.joml.Vector3d;
import org.lwjgl.glfw.GLFW;
import org.valkyrienskies.core.api.ships.ClientShip;
import org.valkyrienskies.core.api.ships.Ship;

import java.util.List;

/**
 * Central client-side state manager for wearable GPNVG-18 Night Vision Goggles ({@link NvgItem}),
 * placeable armored observation optics ({@link IrOpticsBlock}), and the Infrared (IR) light channel.
 *
 * <p>Feeds FrontMine's GPU Night Vision AGC ({@code uber.fsh} + True Darkness {@code DarknessFloor}
 * lift) directly via {@link #isNvgActive()} and {@link #getNvgPreset()} — zero vanilla
 * {@code MobEffects.NIGHT_VISION} needed and zero conflicts with Custom Lights or True Darkness.</p>
 */
@Mod.EventBusSubscriber(modid = PhysMod.MOD_ID, value = Dist.CLIENT, bus = Mod.EventBusSubscriber.Bus.FORGE)
public final class ClientNvgManager {

    public static final int OPTICS_MODE_DAY = IrOpticsBlockEntity.MODE_DAY;
    public static final int OPTICS_MODE_GREEN_NVG = IrOpticsBlockEntity.MODE_GREEN_NVG;
    public static final int OPTICS_MODE_WHITE_NVG = IrOpticsBlockEntity.MODE_WHITE_NVG;
    public static final int OPTICS_MODE_THERMAL = IrOpticsBlockEntity.MODE_THERMAL;

    public static final float OPTICS_MIN_ZOOM = 1.0f;
    public static final float OPTICS_MAX_ZOOM = 8.0f;
    private static final double OPTICS_MAX_DIST_SQ = 9.0d * 9.0d;

    /** Vintage Gen 1 Soviet PNV-10T: heavier noise, dimmer shadow lift, stronger tube vignette, deep P1 green. */
    private static final PostFxPreset PRESET_PNV10T_GEN1 = PostFxPreset.builder("pnv10t_gen1")
            .displayName("PNV-10T Gen 1")
            .builtIn(true)
            .renderLayer(PostFxRenderLayer.BELOW_UI)
            .blendMode(PostFxBlendMode.OVERRIDE)
            .masterStrength(1.0f)
            .exposure(-0.22f)
            .contrast(1.22f)
            .saturation(0.08f)
            .nightVisionStrength(0.46f)
            .nightVisionColor(0x2AE046)
            .grainStrength(0.38f)
            .scanlineStrength(0.18f)
            .scanlineDensity(420.0f)
            .vignetteEnabled(true)
            .vignetteColor(0x010501)
            .vignetteRadius(0.62f)
            .vignetteSoftness(0.38f)
            .vignetteIntensity(0.68f)
            .build();

    /** Tactical Gen 2+ AN/PVS-14: crisp green P43 phosphor, balanced gain & medium grain. */
    private static final PostFxPreset PRESET_PVS14_GEN2 = PostFxPreset.builder("pvs14_gen2")
            .displayName("AN/PVS-14 Gen 2+")
            .builtIn(true)
            .renderLayer(PostFxRenderLayer.BELOW_UI)
            .blendMode(PostFxBlendMode.OVERRIDE)
            .masterStrength(1.0f)
            .exposure(-0.04f)
            .contrast(1.16f)
            .saturation(0.10f)
            .nightVisionStrength(0.62f)
            .nightVisionColor(0x36F560)
            .grainStrength(0.24f)
            .scanlineStrength(0.09f)
            .scanlineDensity(560.0f)
            .vignetteEnabled(true)
            .vignetteColor(0x010702)
            .vignetteRadius(0.70f)
            .vignetteSoftness(0.36f)
            .vignetteIntensity(0.48f)
            .build();

    /** Aviation Gen 2+/3 AN/PVS-23 binocular green P43: crisp gain & clean dual-tube clarity. */
    private static final PostFxPreset PRESET_PVS23_GEN2P = PostFxPreset.builder("pvs23_gen2p")
            .displayName("AN/PVS-23 Gen 2+/3")
            .builtIn(true)
            .renderLayer(PostFxRenderLayer.BELOW_UI)
            .blendMode(PostFxBlendMode.OVERRIDE)
            .masterStrength(1.0f)
            .exposure(0.04f)
            .contrast(1.14f)
            .saturation(0.11f)
            .nightVisionStrength(0.70f)
            .nightVisionColor(0x39FA64)
            .grainStrength(0.18f)
            .scanlineStrength(0.06f)
            .scanlineDensity(620.0f)
            .vignetteEnabled(true)
            .vignetteColor(0x010702)
            .vignetteRadius(0.74f)
            .vignetteSoftness(0.36f)
            .vignetteIntensity(0.40f)
            .build();

    /** Crisp Gen 3+ P43 Green Phosphor GPU AGC preset for wearable GPNVG-18. */
    private static final PostFxPreset PRESET_GPNVG_GREEN_P43 = PostFxPreset.builder("gpnvg_p43")
            .displayName("GPNVG-18 Green P43")
            .builtIn(true)
            .renderLayer(PostFxRenderLayer.BELOW_UI)
            .blendMode(PostFxBlendMode.OVERRIDE)
            .masterStrength(1.0f)
            .exposure(0.12f)
            .contrast(1.12f)
            .saturation(0.12f)
            .nightVisionStrength(0.78f)
            .nightVisionColor(0x3CFF68)
            .grainStrength(0.13f)
            .scanlineStrength(0.05f)
            .scanlineDensity(680.0f)
            .vignetteEnabled(true)
            .vignetteColor(0x010802)
            .vignetteRadius(0.78f)
            .vignetteSoftness(0.36f)
            .vignetteIntensity(0.34f)
            .build();

    /** Crisp Gen 3+ P45 Unfilmed White Phosphor GPU AGC preset for wearable GPNVG-18. */
    private static final PostFxPreset PRESET_GPNVG_WHITE_P45 = PostFxPreset.builder("gpnvg_p45")
            .displayName("GPNVG-18 White P45")
            .builtIn(true)
            .renderLayer(PostFxRenderLayer.BELOW_UI)
            .blendMode(PostFxBlendMode.OVERRIDE)
            .masterStrength(1.0f)
            .exposure(0.16f)
            .contrast(1.12f)
            .saturation(0.10f)
            .nightVisionStrength(0.80f)
            .nightVisionColor(0xCBEFFF)
            .grainStrength(0.11f)
            .scanlineStrength(0.04f)
            .scanlineDensity(720.0f)
            .vignetteEnabled(true)
            .vignetteColor(0x02060B)
            .vignetteRadius(0.80f)
            .vignetteSoftness(0.36f)
            .vignetteIntensity(0.30f)
            .build();

    /** Clean digital White P45 Night Vision preset for handheld {@code frontmine:binoculars} (uses its own mask). */
    private static final PostFxPreset PRESET_BINOC_NVG_P45 = PostFxPreset.builder("binoc_p45")
            .displayName("Binoculars White P45")
            .builtIn(true)
            .renderLayer(PostFxRenderLayer.BELOW_UI)
            .blendMode(PostFxBlendMode.OVERRIDE)
            .masterStrength(1.0f)
            .exposure(0.14f)
            .contrast(1.14f)
            .saturation(0.10f)
            .nightVisionStrength(0.78f)
            .nightVisionColor(0xCBEFFF)
            .grainStrength(0.10f)
            .scanlineStrength(0.05f)
            .scanlineDensity(680.0f)
            .vignetteEnabled(false)
            .build();

    /** Clean FLIR Thermal preset for handheld {@code frontmine:binoculars} (uses its own mask). */
    private static final PostFxPreset PRESET_BINOC_THERMAL = PostFxPreset.builder("binoc_thermal")
            .displayName("Binoculars Thermal FLIR")
            .builtIn(true)
            .renderLayer(PostFxRenderLayer.BELOW_UI)
            .blendMode(PostFxBlendMode.OVERRIDE)
            .masterStrength(1.0f)
            .exposure(-0.10f)
            .thermalStrength(1.0f)
            .thermalRange(96.0f)
            .contrast(1.18f)
            .grainStrength(0.10f)
            .scanlineStrength(0.14f)
            .scanlineDensity(480.0f)
            .vignetteEnabled(false)
            .build();

    /** Armored periscope Green P43 NVG optics channel. */
    private static final PostFxPreset PRESET_OPTICS_GREEN_NVG = PostFxPreset.builder("optics_p43")
            .displayName("Optics Green NVG")
            .builtIn(true)
            .renderLayer(PostFxRenderLayer.BELOW_UI)
            .blendMode(PostFxBlendMode.OVERRIDE)
            .masterStrength(1.0f)
            .exposure(0.52f)
            .contrast(1.18f)
            .saturation(0.12f)
            .nightVisionStrength(0.96f)
            .nightVisionColor(0x3CFF68)
            .grainStrength(0.15f)
            .scanlineStrength(0.14f)
            .scanlineDensity(520.0f)
            .vignetteEnabled(true)
            .vignetteColor(0x010802)
            .vignetteRadius(0.78f)
            .vignetteSoftness(0.34f)
            .vignetteIntensity(0.50f)
            .build();

    /** Armored periscope White P45 NVG optics channel. */
    private static final PostFxPreset PRESET_OPTICS_WHITE_NVG = PostFxPreset.builder("optics_p45")
            .displayName("Optics White NVG")
            .builtIn(true)
            .renderLayer(PostFxRenderLayer.BELOW_UI)
            .blendMode(PostFxBlendMode.OVERRIDE)
            .masterStrength(1.0f)
            .exposure(0.55f)
            .contrast(1.20f)
            .saturation(0.10f)
            .nightVisionStrength(0.96f)
            .nightVisionColor(0xCBEFFF)
            .grainStrength(0.12f)
            .scanlineStrength(0.12f)
            .scanlineDensity(560.0f)
            .vignetteEnabled(true)
            .vignetteColor(0x02060B)
            .vignetteRadius(0.78f)
            .vignetteSoftness(0.34f)
            .vignetteIntensity(0.48f)
            .build();

    /** Armored periscope FLIR Thermal optics channel. */
    private static final PostFxPreset PRESET_OPTICS_THERMAL = PostFxPreset.builder("optics_thermal")
            .displayName("Optics Thermal FLIR")
            .builtIn(true)
            .renderLayer(PostFxRenderLayer.BELOW_UI)
            .blendMode(PostFxBlendMode.OVERRIDE)
            .masterStrength(1.0f)
            .exposure(-0.10f)
            .thermalStrength(1.0f)
            .thermalRange(96.0f)
            .contrast(1.18f)
            .grainStrength(0.10f)
            .scanlineStrength(0.14f)
            .scanlineDensity(480.0f)
            .vignetteEnabled(true)
            .vignetteColor(0x040212)
            .vignetteRadius(0.80f)
            .vignetteSoftness(0.38f)
            .vignetteIntensity(0.48f)
            .build();

    @Nullable
    private static BlockPos opticsBlockPos;
    @Nullable
    private static ResourceLocation opticsDimension;
    @Nullable
    private static CameraType savedCameraType;
    private static int opticsMode = OPTICS_MODE_DAY;
    private static float opticsZoom = OPTICS_MIN_ZOOM;
    private static float prevOpticsZoom = OPTICS_MIN_ZOOM;
    private static float opticsTargetZoom = OPTICS_MIN_ZOOM;

    private static final Vector3d SCRATCH_POS = new Vector3d();
    private static final boolean VS_LOADED = ModList.get().isLoaded("valkyrienskies");
    private static long lastPostFxThermalCheckTick = Long.MIN_VALUE;
    private static boolean cachedPostFxThermal = false;

    private ClientNvgManager() {
    }

    // ------------------------------------------------------------------
    // Public State & PostFX Integration API
    // ------------------------------------------------------------------

    /** Returns {@code true} iff the local player is wearing an active, powered GPNVG-18 helmet. */
    public static boolean isWornNvgActive() {
        final Minecraft mc = Minecraft.getInstance();
        final LocalPlayer player = mc.player;
        if (player == null || mc.level == null || !player.isAlive() || player.isSpectator()) {
            return false;
        }
        final ItemStack head = NvgItem.getWornNvg(player);
        return !head.isEmpty() && NvgItem.isEffectivelyActive(player, head);
    }

    /** Returns {@code true} iff the local player is currently looking through an {@link IrOpticsBlock}. */
    public static boolean isInOptics() {
        if (opticsBlockPos == null || opticsDimension == null) {
            return false;
        }
        final Minecraft mc = Minecraft.getInstance();
        if (mc.player == null || mc.level == null
                || !mc.player.isAlive() || mc.player.isSpectator()
                || !opticsDimension.equals(mc.level.dimension().location())) {
            return false;
        }
        // Axiom editor / free-cam owns the view: the optics camera pin, pitch clamp, FOV zoom and
        // mouse scaling must all stand down instantly (tick handler formally exits the session).
        return !com.physmod.compat.axiom.AxiomInputCompat.isExternalCameraActive();
    }

    /** Returns {@code true} iff the local player is currently viewing through the optics block at {@code pos}. */
    public static boolean isViewingOpticsAt(@Nullable final BlockPos pos) {
        return pos != null && isInOptics() && opticsBlockPos != null && opticsBlockPos.equals(pos);
    }

    @Nullable
    public static BlockPos getOpticsBlockPos() {
        return isInOptics() ? opticsBlockPos : null;
    }

    public static int getOpticsMode() {
        return opticsMode;
    }

    public static float getOpticsZoom() {
        return opticsZoom;
    }

    public static float getSmoothedOpticsZoom(final float partialTick) {
        return Mth.lerp(Mth.clamp(partialTick, 0.0f, 1.0f), prevOpticsZoom, opticsZoom);
    }

    /**
     * Returns {@code true} when GPU Night Vision AGC &amp; True Darkness {@code DarknessFloor} lift
     * must be active (handheld binoculars in NVG mode, {@link IrOpticsBlock} in Green/White NVG
     * mode, or worn active GPNVG-18 outside Day optics/binoculars).
     */
    public static boolean isNvgActive() {
        if (ClientBinocularsManager.isActive()) {
            return ClientBinocularsManager.isNvgMode();
        }
        if (isInOptics()) {
            return opticsMode == OPTICS_MODE_GREEN_NVG || opticsMode == OPTICS_MODE_WHITE_NVG;
        }
        return isWornNvgActive();
    }

    /**
     * Returns {@code true} when the Infrared (IR) light channel ({@code LightData.infrared} +
     * {@link com.physmod.nvg.IrSpotlightBlock} beams &amp; lens glare) should be rendered.
     * Returns {@code false} in normal vision (0% FPS overhead) and in Day optics/binoculars channel.
     */
    public static boolean isIrVisionActive() {
        if (ClientBinocularsManager.isActive()) {
            return ClientBinocularsManager.isIrVisionActive();
        }
        if (isInOptics()) {
            return opticsMode != OPTICS_MODE_DAY;
        }
        return isWornNvgActive();
    }

    /**
     * Returns the active phosphor tube mode ({@link NvgItem#MODE_GREEN_P43} or
     * {@link NvgItem#MODE_WHITE_P45}).
     */
    public static int getActivePhosphorMode() {
        if (ClientBinocularsManager.isActive()) {
            return NvgItem.MODE_WHITE_P45;
        }
        if (isInOptics()) {
            return opticsMode == OPTICS_MODE_WHITE_NVG ? NvgItem.MODE_WHITE_P45 : NvgItem.MODE_GREEN_P43;
        }
        final Minecraft mc = Minecraft.getInstance();
        if (mc.player != null) {
            final ItemStack head = NvgItem.getWornNvg(mc.player);
            if (!head.isEmpty()) {
                return NvgItem.getMode(head);
            }
        }
        return NvgItem.MODE_GREEN_P43;
    }

    /**
     * Returns the active GPU PostFX preset for handheld binoculars, {@link IrOpticsBlock}, or worn
     * GPNVG-18, or {@code null} when none is active (or bypassed in editors / Day optics / Day
     * binoculars).
     */
    @Nullable
    public static PostFxPreset getNvgPreset() {
        final Minecraft mc = Minecraft.getInstance();
        if (PostFxEditorBypass.shouldBypassPostFx(mc)) {
            return null;
        }
        if (ClientBinocularsManager.isActive()) {
            return ClientBinocularsManager.isNvgMode()
                    ? PRESET_BINOC_NVG_P45
                    : (ClientBinocularsManager.isThermalMode() ? PRESET_BINOC_THERMAL : null);
        }
        if (isInOptics()) {
            return switch (opticsMode) {
                case OPTICS_MODE_GREEN_NVG -> PRESET_OPTICS_GREEN_NVG;
                case OPTICS_MODE_WHITE_NVG -> PRESET_OPTICS_WHITE_NVG;
                case OPTICS_MODE_THERMAL -> PRESET_OPTICS_THERMAL;
                default -> null;
            };
        }
        if (isWornNvgActive() && mc.player != null) {
            final ItemStack head = NvgItem.getWornNvg(mc.player);
            return switch (NvgItem.getTier(head)) {
                case GEN1_PNV10T -> PRESET_PNV10T_GEN1;
                case GEN2_PVS14 -> PRESET_PVS14_GEN2;
                case GEN2_PVS23 -> PRESET_PVS23_GEN2P;
                case GEN3_GPNVG18, GEN3_GPNVG18_TAN -> getActivePhosphorMode() == NvgItem.MODE_WHITE_P45
                        ? PRESET_GPNVG_WHITE_P45
                        : PRESET_GPNVG_GREEN_P43;
            };
        }
        return null;
    }

    /** Fast check for {@code ClientPostFxManager.hasAnyActiveEffect()} wiring. */
    public static boolean hasActivePostFxPreset() {
        return getNvgPreset() != null;
    }

    /**
     * Returns {@code true} whenever FLIR Thermal Vision is active — either via handheld binoculars
     * in thermal mode, {@link IrOpticsBlock} in {@link #OPTICS_MODE_THERMAL}, OR any active
     * {@link ClientPostFxManager} preview, Visual Field zone, or targeted player layer with
     * {@code thermalStrength() > 0.05f}.
     *
     * <p>Zero per-entity allocations; safe to query directly from {@code LivingEntityRenderer}.</p>
     */
    public static boolean isThermalActive() {
        final Minecraft mc = Minecraft.getInstance();
        if (mc == null || mc.level == null || mc.player == null || mc.screen != null) {
            return false;
        }
        if (com.physmod.lights.client.LightShaderCompat.isRenderingShadowPass()) {
            return false;
        }
        if (PostFxEditorBypass.shouldBypassPostFx(mc)) {
            return false;
        }
        if (ClientBinocularsManager.isActive()) {
            return ClientBinocularsManager.isThermalMode();
        }
        if (isInOptics() && opticsMode == OPTICS_MODE_THERMAL) {
            return true;
        }
        if (!ClientPostFxManager.hasAnyActiveEffect()) {
            return false;
        }
        final PostFxPreset preview = ClientPostFxManager.getPreviewOverride();
        if (preview != null) {
            return preview.thermalStrength() > 0.05f;
        }
        final long gameTime = mc.level.getGameTime();
        if (gameTime != lastPostFxThermalCheckTick) {
            lastPostFxThermalCheckTick = gameTime;
            cachedPostFxThermal = computePostFxThermalActive();
        }
        return cachedPostFxThermal;
    }

    private static boolean computePostFxThermalActive() {
        final List<ClientPostFxManager.ZoneRuntimeState> zones = ClientPostFxManager.activeZonesSorted();
        for (int i = 0; i < zones.size(); i++) {
            final ClientPostFxManager.ZoneRuntimeState state = zones.get(i);
            if (state.currentWeight() > 0.005f
                    && state.snapshot().resolvedPreset().thermalStrength() > 0.05f) {
                return true;
            }
        }
        final List<PlayerEffectLayer> layers = ClientPostFxManager.activePlayerLayers();
        if (!layers.isEmpty()) {
            final double nowTicks = ClientPostFxManager.estimatedServerGameTimeTicks();
            for (int i = 0; i < layers.size(); i++) {
                final PlayerEffectLayer layer = layers.get(i);
                if (layer.preset().thermalStrength() > 0.05f
                        && layer.evaluateEnvelope(nowTicks) > 0.005f) {
                    return true;
                }
            }
        }
        return false;
    }

    // ------------------------------------------------------------------
    // Armored Observation Optics (IrOpticsBlock) Controls
    // ------------------------------------------------------------------

    /** Enters 1st-person armored observation optics view locked to {@code pos}. */
    public static void enterOptics(final BlockPos pos) {
        final Minecraft mc = Minecraft.getInstance();
        final ClientLevel level = mc.level;
        final LocalPlayer player = mc.player;
        if (level == null || player == null || !player.isAlive() || player.isSpectator()) {
            return;
        }
        final BlockState state = level.getBlockState(pos);
        if (!(state.getBlock() instanceof IrOpticsBlock)) {
            return;
        }
        if (opticsBlockPos != null && opticsBlockPos.equals(pos)) {
            exitOptics();
            return;
        }

        if (opticsBlockPos == null) {
            ClientBinocularsManager.exit();
            savedCameraType = mc.options.getCameraType();
            mc.options.setCameraType(CameraType.FIRST_PERSON);
        }
        opticsBlockPos = pos.immutable();
        opticsDimension = level.dimension().location();
        opticsZoom = OPTICS_MIN_ZOOM;
        prevOpticsZoom = OPTICS_MIN_ZOOM;
        opticsTargetZoom = OPTICS_MIN_ZOOM;

        final BlockEntity be = level.getBlockEntity(pos);
        if (be instanceof IrOpticsBlockEntity opticsBe) {
            opticsMode = opticsBe.getLastVisionMode();
        } else {
            opticsMode = OPTICS_MODE_DAY;
        }

        // Align initial view direction with the periscope's facing (ship-rotated if on a VS2 vehicle)
        final Direction facing = state.getValue(IrOpticsBlock.FACING);
        final Vector3d dir = new Vector3d(facing.getStepX(), facing.getStepY(), facing.getStepZ());
        final Quaterniond shipRot = new Quaterniond();
        if (resolveOpticsWorldPose(level, pos, SCRATCH_POS, shipRot)) {
            shipRot.transform(dir);
        }
        if (dir.isFinite() && dir.lengthSquared() > 1.0e-6d) {
            dir.normalize();
            final float yaw = (float) Math.toDegrees(Math.atan2(-dir.x, dir.z));
            final float pitch = Mth.clamp((float) Math.toDegrees(Math.asin(Mth.clamp(-dir.y, -1.0d, 1.0d))), -60.0f, 60.0f);
            player.setYRot(yaw);
            player.yRotO = yaw;
            player.setXRot(pitch);
            player.xRotO = pitch;
        }

        player.playSound(SoundEvents.LEVER_CLICK, 0.45f, 1.25f);
    }

    /** Exits armored observation optics view cleanly and restores previous camera perspective. */
    public static void exitOptics() {
        exitOpticsInternal(true);
    }

    private static void exitOpticsInternal(final boolean playSound) {
        final boolean wasActive = opticsBlockPos != null;
        opticsBlockPos = null;
        opticsDimension = null;
        opticsZoom = OPTICS_MIN_ZOOM;
        prevOpticsZoom = OPTICS_MIN_ZOOM;
        opticsTargetZoom = OPTICS_MIN_ZOOM;

        final Minecraft mc = Minecraft.getInstance();
        if (savedCameraType != null && mc.options != null) {
            mc.options.setCameraType(savedCameraType);
        }
        savedCameraType = null;

        if (wasActive && playSound && mc.player != null) {
            mc.player.playSound(SoundEvents.LEVER_CLICK, 0.45f, 0.85f);
        }
    }

    /** Cycles optics vision channel: Day -> Green NVG -> White NVG -> Thermal -> Day. */
    public static void cycleOpticsMode() {
        if (!isInOptics()) {
            return;
        }
        final int prev = opticsMode;
        opticsMode = (opticsMode + 1) % 4;
        final Minecraft mc = Minecraft.getInstance();
        if (mc.level != null && opticsBlockPos != null) {
            final BlockEntity be = mc.level.getBlockEntity(opticsBlockPos);
            if (be instanceof IrOpticsBlockEntity opticsBe) {
                opticsBe.setLastVisionMode(opticsMode);
            }
        }
        if (mc.player != null) {
            if (prev == OPTICS_MODE_DAY && (opticsMode == OPTICS_MODE_GREEN_NVG || opticsMode == OPTICS_MODE_WHITE_NVG)) {
                mc.player.playSound(ModSounds.NVG_ON.get(), 0.45f, 1.0f);
            } else if (opticsMode == OPTICS_MODE_DAY) {
                mc.player.playSound(ModSounds.NVG_OFF.get(), 0.45f, 1.0f);
            } else {
                mc.player.playSound(SoundEvents.UI_BUTTON_CLICK.value(), 0.45f, 1.15f);
            }
        }
    }

    /** Adjusts optics optical magnification smoothly between {@code 1.0x} and {@code 8.0x}. */
    public static void adjustOpticsZoom(final double scrollDelta) {
        if (!isInOptics() || scrollDelta == 0.0d) {
            return;
        }
        final float factor = scrollDelta > 0.0d ? 1.25f : 0.80f;
        float next = Mth.clamp(opticsTargetZoom * factor, OPTICS_MIN_ZOOM, OPTICS_MAX_ZOOM);
        if (next < 1.06f) {
            next = OPTICS_MIN_ZOOM;
        } else if (next > 7.75f) {
            next = OPTICS_MAX_ZOOM;
        }
        opticsTargetZoom = next;
    }

    /**
     * Resolves the live world-space lens origin (and optional VS2 ship rotation) for an
     * {@link IrOpticsBlock} at {@code pos}. Returns {@code true} if transformed via a VS2
     * {@link ClientShip}, {@code false} for ordinary world blocks.
     */
    public static boolean resolveOpticsWorldPose(
            final ClientLevel level,
            final BlockPos pos,
            final Vector3d outWorldPos,
            @Nullable final Quaterniond outShipRot
    ) {
        final double lx = pos.getX() + 0.5d;
        final double ly = pos.getY() + 0.72d;
        final double lz = pos.getZ() + 0.5d;
        if (VS_LOADED && VsClientHelper.transformToWorld(level, pos, lx, ly, lz, outWorldPos, outShipRot)) {
            return true;
        }
        outWorldPos.set(lx, ly, lz);
        if (outShipRot != null) {
            outShipRot.identity();
        }
        return false;
    }

    // ------------------------------------------------------------------
    // Client Forge Events
    // ------------------------------------------------------------------

    @SubscribeEvent
    public static void onClientTick(final TickEvent.ClientTickEvent event) {
        if (event.phase != TickEvent.Phase.END) {
            return;
        }
        final Minecraft mc = Minecraft.getInstance();
        final ClientLevel level = mc.level;
        final LocalPlayer player = mc.player;

        // Smooth optics zoom interpolation
        prevOpticsZoom = opticsZoom;
        opticsZoom += (opticsTargetZoom - opticsZoom) * 0.35f;
        if (Math.abs(opticsTargetZoom - opticsZoom) < 0.005f) {
            opticsZoom = opticsTargetZoom;
        }

        // Validate active optics session
        if (opticsBlockPos != null) {
            if (level == null || player == null || !player.isAlive() || player.isSpectator()
                    || opticsDimension == null || !opticsDimension.equals(level.dimension().location())
                    // Axiom editor is NOT a vanilla Screen: exit optics explicitly so the per-frame
                    // camera pin / pitch clamp / 1st-person lock never fight Axiom's free-cam.
                    || com.physmod.compat.axiom.AxiomInputCompat.isExternalCameraActive()
                    || !(level.getBlockState(opticsBlockPos).getBlock() instanceof IrOpticsBlock)) {
                exitOpticsInternal(false);
            } else if (mc.options.keyShift.isDown()) {
                exitOptics();
            } else {
                // Keep 1st-person locked while inside optics
                if (mc.options.getCameraType() != CameraType.FIRST_PERSON) {
                    mc.options.setCameraType(CameraType.FIRST_PERSON);
                }
                resolveOpticsWorldPose(level, opticsBlockPos, SCRATCH_POS, null);
                final double dx = player.getX() - SCRATCH_POS.x;
                final double dy = (player.getY() + player.getEyeHeight()) - SCRATCH_POS.y;
                final double dz = player.getZ() - SCRATCH_POS.z;
                if (dx * dx + dy * dy + dz * dz > OPTICS_MAX_DIST_SQ) {
                    exitOptics();
                }
            }
        }

        // Handle N (toggle NVG) / Shift+N (cycle P43/P45 phosphor mode)
        while (ClientNvgSetup.KEY_TOGGLE_NVG.consumeClick()) {
            if (mc.screen == null && player != null && level != null && !isInOptics()) {
                final boolean shiftHeld = Screen.hasShiftDown() || player.isShiftKeyDown();
                NvgNetwork.sendToServer(new C2SToggleNvgPacket(
                        shiftHeld ? C2SToggleNvgPacket.ACTION_CYCLE_MODE : C2SToggleNvgPacket.ACTION_TOGGLE
                ));
            }
        }
    }

    @SubscribeEvent
    public static void onKeyInput(final InputEvent.Key event) {
        if (!isInOptics()) {
            return;
        }
        final Minecraft mc = Minecraft.getInstance();
        if (mc.screen != null || event.getAction() != GLFW.GLFW_PRESS) {
            return;
        }
        if (event.getKey() == GLFW.GLFW_KEY_V) {
            cycleOpticsMode();
        }
    }

    @SubscribeEvent
    public static void onMouseScroll(final InputEvent.MouseScrollingEvent event) {
        if (!isInOptics()) {
            return;
        }
        final Minecraft mc = Minecraft.getInstance();
        if (mc.screen != null) {
            return;
        }
        adjustOpticsZoom(event.getScrollDelta());
        event.setCanceled(true);
    }

    @SubscribeEvent
    public static void onScreenOpening(final ScreenEvent.Opening event) {
        if (!isInOptics()) {
            return;
        }
        if (event.getScreen() instanceof PauseScreen) {
            exitOptics();
            event.setCanceled(true);
        }
    }

    @SubscribeEvent
    public static void onClientLogout(final ClientPlayerNetworkEvent.LoggingOut event) {
        exitOpticsInternal(false);
        lastPostFxThermalCheckTick = Long.MIN_VALUE;
        cachedPostFxThermal = false;
    }

    // ------------------------------------------------------------------
    // FLIR Thermal Entity Buffer Wrapper (invoked from ThermalEntityRenderMixin)
    // ------------------------------------------------------------------

    private static final int[] FULL_BRIGHT_QUAD_LIGHTS = {
            LightTexture.FULL_BRIGHT,
            LightTexture.FULL_BRIGHT,
            LightTexture.FULL_BRIGHT,
            LightTexture.FULL_BRIGHT
    };

    /**
     * Wraps {@code buffer} in a depth-tested thermal {@link MultiBufferSource} when FLIR thermal
     * vision is active so living players/mobs blaze incandescent white-hot (and undead glow cooler
     * lukewarm orange) inside {@code uber.fsh}'s thermal palette. Returns {@code buffer} untouched
     * with zero allocation when thermal vision is inactive.
     */
    public static MultiBufferSource wrapThermalBuffer(
            final MultiBufferSource buffer,
            @Nullable final LivingEntity entity
    ) {
        if (buffer == null || buffer instanceof ThermalBufferSource
                || entity == null || entity.isSpectator()
                || !isThermalActive()) {
            return buffer;
        }
        return new ThermalBufferSource(buffer, entity.getMobType() == MobType.UNDEAD);
    }

    private static final class ThermalBufferSource implements MultiBufferSource {
        private final MultiBufferSource delegate;
        private final boolean undead;

        ThermalBufferSource(final MultiBufferSource delegate, final boolean undead) {
            this.delegate = delegate;
            this.undead = undead;
        }

        @Override
        public VertexConsumer getBuffer(final RenderType renderType) {
            final VertexConsumer vc = this.delegate.getBuffer(renderType);
            if (vc == null) {
                return null;
            }
            if (renderType == RenderType.textBackground()
                    || renderType == RenderType.textBackgroundSeeThrough()
                    || renderType.toString().contains("text")) {
                return vc;
            }
            return new ThermalVertexConsumer(vc, this.undead);
        }
    }

    private static final class ThermalVertexConsumer implements VertexConsumer {
        private final VertexConsumer delegate;
        private final float targetR;
        private final float targetG;
        private final float targetB;
        private final float blend;
        private final int overlayU;
        private final int packedOverlay;

        ThermalVertexConsumer(final VertexConsumer delegate, final boolean undead) {
            this.delegate = delegate;
            if (undead) {
                this.targetR = 0.68f;
                this.targetG = 0.65f;
                this.targetB = 0.60f;
                this.blend = 0.55f;
                this.overlayU = 6;
            } else {
                this.targetR = 0.98f;
                this.targetG = 0.95f;
                this.targetB = 0.88f;
                this.blend = 0.85f;
                this.overlayU = 15;
            }
            this.packedOverlay = OverlayTexture.pack(this.overlayU, OverlayTexture.WHITE_OVERLAY_V);
        }

        private int boostByte(final int channel, final float target) {
            final float src = (channel & 0xFF) / 255.0f;
            final float out = src + (target - src) * this.blend;
            final int iv = Math.round(out * 255.0f);
            return iv < 0 ? 0 : Math.min(iv, 255);
        }

        private float boostFloat(final float channel, final float target) {
            final float out = channel + (target - channel) * this.blend;
            return out < 0.0f ? 0.0f : Math.min(out, 1.0f);
        }

        @Override
        public VertexConsumer vertex(final double x, final double y, final double z) {
            this.delegate.vertex(x, y, z);
            return this;
        }

        @Override
        public VertexConsumer color(final int r, final int g, final int b, final int a) {
            this.delegate.color(
                    boostByte(r, this.targetR),
                    boostByte(g, this.targetG),
                    boostByte(b, this.targetB),
                    a
            );
            return this;
        }

        @Override
        public VertexConsumer uv(final float u, final float v) {
            this.delegate.uv(u, v);
            return this;
        }

        @Override
        public VertexConsumer overlayCoords(final int u, final int v) {
            this.delegate.overlayCoords(this.overlayU, OverlayTexture.WHITE_OVERLAY_V);
            return this;
        }

        @Override
        public VertexConsumer overlayCoords(final int packed) {
            this.delegate.overlayCoords(this.packedOverlay);
            return this;
        }

        @Override
        public VertexConsumer uv2(final int u, final int v) {
            this.delegate.uv2(240, 240);
            return this;
        }

        @Override
        public VertexConsumer uv2(final int packed) {
            this.delegate.uv2(LightTexture.FULL_BRIGHT);
            return this;
        }

        @Override
        public VertexConsumer normal(final float x, final float y, final float z) {
            this.delegate.normal(x, y, z);
            return this;
        }

        @Override
        public void endVertex() {
            this.delegate.endVertex();
        }

        @Override
        public void defaultColor(final int r, final int g, final int b, final int a) {
            this.delegate.defaultColor(
                    boostByte(r, this.targetR),
                    boostByte(g, this.targetG),
                    boostByte(b, this.targetB),
                    a
            );
        }

        @Override
        public void unsetDefaultColor() {
            this.delegate.unsetDefaultColor();
        }

        @Override
        public void vertex(
                final float x, final float y, final float z,
                final float r, final float g, final float b, final float a,
                final float u, final float v,
                final int overlay, final int light,
                final float nx, final float ny, final float nz
        ) {
            this.delegate.vertex(
                    x, y, z,
                    boostFloat(r, this.targetR),
                    boostFloat(g, this.targetG),
                    boostFloat(b, this.targetB),
                    a,
                    u, v,
                    this.packedOverlay,
                    LightTexture.FULL_BRIGHT,
                    nx, ny, nz
            );
        }

        @Override
        public void putBulkData(
                final PoseStack.Pose pose,
                final BakedQuad quad,
                final float r, final float g, final float b,
                final int light,
                final int overlay
        ) {
            this.delegate.putBulkData(
                    pose,
                    quad,
                    boostFloat(r, this.targetR),
                    boostFloat(g, this.targetG),
                    boostFloat(b, this.targetB),
                    LightTexture.FULL_BRIGHT,
                    this.packedOverlay
            );
        }

        @Override
        public void putBulkData(
                final PoseStack.Pose pose,
                final BakedQuad quad,
                final float[] brightness,
                final float r, final float g, final float b,
                final int[] lights,
                final int overlay,
                final boolean readExistingColor
        ) {
            this.delegate.putBulkData(
                    pose,
                    quad,
                    brightness,
                    boostFloat(r, this.targetR),
                    boostFloat(g, this.targetG),
                    boostFloat(b, this.targetB),
                    FULL_BRIGHT_QUAD_LIGHTS,
                    this.packedOverlay,
                    readExistingColor
            );
        }

        @Override
        public void putBulkData(
                final PoseStack.Pose pose,
                final BakedQuad quad,
                final float[] brightness,
                final float r, final float g, final float b, final float a,
                final int[] lights,
                final int overlay,
                final boolean readExistingColor
        ) {
            this.delegate.putBulkData(
                    pose,
                    quad,
                    brightness,
                    boostFloat(r, this.targetR),
                    boostFloat(g, this.targetG),
                    boostFloat(b, this.targetB),
                    a,
                    FULL_BRIGHT_QUAD_LIGHTS,
                    this.packedOverlay,
                    readExistingColor
            );
        }

        @Override
        public void putBulkData(
                final PoseStack.Pose pose,
                final BakedQuad quad,
                final float r, final float g, final float b, final float a,
                final int light,
                final int overlay,
                final boolean readExistingColor
        ) {
            this.delegate.putBulkData(
                    pose,
                    quad,
                    boostFloat(r, this.targetR),
                    boostFloat(g, this.targetG),
                    boostFloat(b, this.targetB),
                    a,
                    LightTexture.FULL_BRIGHT,
                    this.packedOverlay,
                    readExistingColor
            );
        }

        @Override
        public VertexConsumer misc(final VertexFormatElement element, final int... values) {
            this.delegate.misc(element, values);
            return this;
        }
    }

    // ------------------------------------------------------------------
    // Guarded VS2 ClientShip Helper (zero crash when VS2 is absent)
    // ------------------------------------------------------------------

    private static final class VsClientHelper {
        private static final boolean VS_LOADED = ModList.get().isLoaded("valkyrienskies");

        static boolean transformToWorld(
                final ClientLevel level,
                final BlockPos pos,
                final double lx,
                final double ly,
                final double lz,
                final Vector3d outWorldPos,
                @Nullable final Quaterniond outShipRot
        ) {
            if (!VS_LOADED) {
                return false;
            }
            try {
                final Ship ship = VsBridge.getShipAt(level, pos).orElse(null);
                if (ship instanceof ClientShip cs) {
                    final Matrix4dc s2w = cs.getRenderTransform().getShipToWorld();
                    s2w.transformPosition(lx, ly, lz, outWorldPos);
                    if (!outWorldPos.isFinite()) {
                        return false;
                    }
                    if (outShipRot != null) {
                        final Quaterniondc r = cs.getRenderTransform().getShipToWorldRotation();
                        outShipRot.set(r.x(), r.y(), r.z(), r.w());
                        if (!outShipRot.isFinite() || outShipRot.lengthSquared() < 1.0e-8d) {
                            outShipRot.identity();
                        } else {
                            outShipRot.normalize();
                        }
                    }
                    return true;
                }
            } catch (final Throwable ignored) {
                // Degrade cleanly if VS2 runtime is absent or differs
            }
            return false;
        }
    }
}
