package com.physmod.nvg.client;

import com.mojang.blaze3d.systems.RenderSystem;
import com.physmod.PhysMod;
import com.physmod.nvg.NvgItem;
import com.physmod.postfx.client.PostFxEditorBypass;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.util.Mth;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.phys.Vec3;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.client.event.ClientPlayerNetworkEvent;
import net.minecraftforge.client.event.RenderGuiEvent;
import net.minecraftforge.client.event.RenderGuiOverlayEvent;
import net.minecraftforge.client.event.RenderHandEvent;
import net.minecraftforge.client.event.ViewportEvent;
import net.minecraftforge.client.gui.overlay.VanillaGuiOverlay;
import net.minecraftforge.eventbus.api.EventPriority;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;
import org.jetbrains.annotations.Nullable;
import org.joml.Vector3d;

import java.lang.reflect.Method;
import java.util.Locale;

/**
 * Client-only HUD overlay and 1st-person optics camera controller for GPNVG-18 Night Vision
 * Goggles and {@link com.physmod.nvg.IrOpticsBlock}.
 *
 * <ul>
 *   <li>Renders the panoramic quad-tube {@code frontmine:textures/nvg/gpnvg_mask.png} HUD mask plus
 *       a clean tactical battery {@code %} &amp; phosphor mode readout ({@code P43} / {@code P45})
 *       on {@link RenderGuiEvent.Post}, automatically hidden in F1 ({@code hideGui}) and editor
 *       screens.</li>
 *   <li>Drives {@link com.physmod.nvg.IrOpticsBlock} 1st-person camera positioning (VS2
 *       ship-transform aware), optical FOV zoom ({@code 1.0x..8.0x}), hand suppression, and
 *       precision stadiametric optics reticle + heading/mode telemetry HUD.</li>
 * </ul>
 */
@Mod.EventBusSubscriber(modid = PhysMod.MOD_ID, value = Dist.CLIENT, bus = Mod.EventBusSubscriber.Bus.FORGE)
public final class ClientNvgOverlay {

    private static final ResourceLocation FALLBACK_MASK_TEX = PhysMod.id("textures/postfx/nvg_goggles.png");

    private static final String[] CARDINALS = {"S", "SW", "W", "NW", "N", "NE", "E", "SE"};

    private static final Vector3d SCRATCH_OPTICS_POS = new Vector3d();

    private static final java.util.EnumMap<NvgItem.NvgTier, ResourceLocation> RESOLVED_MASK_BY_TIER =
            new java.util.EnumMap<>(NvgItem.NvgTier.class);

    private static volatile boolean cameraMethodResolved;
    @Nullable
    private static volatile Method mCameraSetPositionVec3;

    private ClientNvgOverlay() {
    }

    /** Clears cached texture availability so F3+T resource reloads pick up updated masks. */
    public static void invalidateMaskCache() {
        RESOLVED_MASK_BY_TIER.clear();
    }

    // ------------------------------------------------------------------
    // HUD Rendering (NVG Eyepiece Mask, Battery Pill & Armored Optics)
    // ------------------------------------------------------------------

    @SubscribeEvent(priority = EventPriority.HIGHEST)
    public static void onRenderGuiOverlayPre(final RenderGuiOverlayEvent.Pre event) {
        if (!ClientNvgManager.isInOptics()) {
            return;
        }
        final ResourceLocation overlayId = event.getOverlay().id();
        if (VanillaGuiOverlay.CROSSHAIR.id().equals(overlayId)
                || VanillaGuiOverlay.HOTBAR.id().equals(overlayId)
                || VanillaGuiOverlay.EXPERIENCE_BAR.id().equals(overlayId)
                || VanillaGuiOverlay.PLAYER_HEALTH.id().equals(overlayId)
                || VanillaGuiOverlay.ARMOR_LEVEL.id().equals(overlayId)
                || VanillaGuiOverlay.FOOD_LEVEL.id().equals(overlayId)
                || VanillaGuiOverlay.MOUNT_HEALTH.id().equals(overlayId)
                || VanillaGuiOverlay.JUMP_BAR.id().equals(overlayId)
                || VanillaGuiOverlay.AIR_LEVEL.id().equals(overlayId)) {
            event.setCanceled(true);
        }
    }

    @SubscribeEvent(priority = EventPriority.HIGHEST)
    public static void onRenderGuiPre(final RenderGuiEvent.Pre event) {
        final Minecraft mc = Minecraft.getInstance();
        if (mc.options.hideGui || mc.player == null || mc.level == null || mc.screen != null) {
            return;
        }
        if (PostFxEditorBypass.shouldBypassPostFx(mc)) {
            return;
        }
        if (!ClientNvgManager.isInOptics() && !ClientBinocularsManager.isActive() && ClientNvgManager.isWornNvgActive()) {
            final int sw = event.getWindow().getGuiScaledWidth();
            final int sh = event.getWindow().getGuiScaledHeight();
            renderNvgMask(event.getGuiGraphics(), mc, sw, sh);
        }
    }

    @SubscribeEvent(priority = EventPriority.NORMAL)
    public static void onRenderGuiPost(final RenderGuiEvent.Post event) {
        final Minecraft mc = Minecraft.getInstance();
        if (mc.options.hideGui || mc.player == null || mc.level == null) {
            return;
        }
        if (PostFxEditorBypass.shouldBypassPostFx(mc)) {
            return;
        }

        final GuiGraphics g = event.getGuiGraphics();
        final int sw = event.getWindow().getGuiScaledWidth();
        final int sh = event.getWindow().getGuiScaledHeight();

        if (ClientBinocularsManager.isActive()) {
            return;
        }

        if (ClientNvgManager.isInOptics()) {
            renderOpticsHud(g, mc, sw, sh, event.getPartialTick());
        } else if (mc.screen == null && ClientNvgManager.isWornNvgActive()) {
            renderNvgBatteryPill(g, mc, sw, sh);
        }
    }

    private static void renderNvgMask(
            final GuiGraphics g,
            final Minecraft mc,
            final int sw,
            final int sh
    ) {
        final LocalPlayer player = mc.player;
        if (player == null) {
            return;
        }
        final ItemStack head = NvgItem.getWornNvg(player);
        if (head.isEmpty()) {
            return;
        }

        final NvgItem.NvgTier tier = NvgItem.getTier(head);
        final ResourceLocation mask = resolveMaskTexture(mc, tier);
        RenderSystem.disableDepthTest();
        RenderSystem.depthMask(false);
        RenderSystem.enableBlend();
        RenderSystem.defaultBlendFunc();
        RenderSystem.setShaderColor(1.0f, 1.0f, 1.0f, 0.96f);
        try {
            g.blit(mask, 0, 0, 0.0f, 0.0f, sw, sh, sw, sh);
        } finally {
            RenderSystem.setShaderColor(1.0f, 1.0f, 1.0f, 1.0f);
            RenderSystem.disableBlend();
            RenderSystem.depthMask(true);
            RenderSystem.enableDepthTest();
        }
    }

    private static void renderNvgBatteryPill(
            final GuiGraphics g,
            final Minecraft mc,
            final int sw,
            final int sh
    ) {
        final LocalPlayer player = mc.player;
        if (player == null) {
            return;
        }
        final ItemStack head = NvgItem.getWornNvg(player);
        if (head.isEmpty()) {
            return;
        }

        final NvgItem.NvgTier tier = NvgItem.getTier(head);
        final boolean isWhite = NvgItem.getMode(head) == NvgItem.MODE_WHITE_P45;
        final int accentRgb = isWhite ? 0xCBEFFF : (tier == NvgItem.NvgTier.GEN1_PNV10T ? 0x35D855 : 0x44FF77);
        final String modeTag = tier.supportsWhitePhosphor()
                ? (isWhite ? "P45" : "P43")
                : tier.genLabel();

        final boolean infinite = NvgItem.isInfiniteCharge(head) || player.getAbilities().instabuild;
        final int pct = infinite ? 100 : NvgItem.getChargePercent(head);
        final String battStr = infinite ? "INF" : (pct + "%");

        final int battColor;
        if (infinite) {
            battColor = 0xFF66EEFF;
        } else if (pct <= 15) {
            final boolean blink = ((mc.level.getGameTime() / 6L) & 1L) == 0L;
            battColor = blink ? 0xFFFF4444 : 0xFFAA2222;
        } else if (pct <= 35) {
            battColor = 0xFFFFCC44;
        } else {
            battColor = 0xFF000000 | accentRgb;
        }

        final Font font = mc.font;
        final String hudText = tier.shortLabel() + " " + modeTag + "  |  " + battStr;
        final int textW = font.width(hudText);
        final int boxW = textW + 24;
        final int boxH = 16;
        final int bx = sw - boxW - 10;
        final int by = sh - boxH - 10;

        // Subtle dark tactical pill background
        g.fill(bx, by, bx + boxW, by + boxH, 0x88060C08);
        g.fill(bx, by, bx + boxW, by + 1, 0x66000000 | accentRgb);
        g.fill(bx, by + boxH - 1, bx + boxW, by + boxH, 0x44000000 | accentRgb);

        // Mini battery icon on the left of the badge
        final int iconX = bx + 5;
        final int iconY = by + 4;
        g.fill(iconX, iconY, iconX + 11, iconY + 7, 0xFF000000 | accentRgb);
        g.fill(iconX + 1, iconY + 1, iconX + 10, iconY + 6, 0xFF070D09);
        g.fill(iconX + 11, iconY + 2, iconX + 12, iconY + 5, 0xFF000000 | accentRgb);
        final int fillPx = infinite ? 9 : Mth.clamp(Math.round(9.0f * (pct / 100.0f)), pct > 0 ? 1 : 0, 9);
        if (fillPx > 0) {
            g.fill(iconX + 1, iconY + 1, iconX + 1 + fillPx, iconY + 6, battColor);
        }

        g.drawString(font, hudText, bx + 19, by + 4, battColor, true);
    }

    private static void renderOpticsHud(
            final GuiGraphics g,
            final Minecraft mc,
            final int sw,
            final int sh,
            final float partialTick
    ) {
        final int mode = ClientNvgManager.getOpticsMode();
        final int reticleColor;
        final int subtleColor;
        final String modeLabel;
        switch (mode) {
            case ClientNvgManager.OPTICS_MODE_GREEN_NVG -> {
                reticleColor = 0xCC44FF77;
                subtleColor = 0x6644FF77;
                modeLabel = "NVG P43";
            }
            case ClientNvgManager.OPTICS_MODE_WHITE_NVG -> {
                reticleColor = 0xCCCBEFFF;
                subtleColor = 0x66CBEFFF;
                modeLabel = "NVG P45";
            }
            case ClientNvgManager.OPTICS_MODE_THERMAL -> {
                reticleColor = 0xDDFFE066;
                subtleColor = 0x66FFE066;
                modeLabel = "THERMAL";
            }
            default -> {
                reticleColor = 0xCC33EE66;
                subtleColor = 0x5533EE66;
                modeLabel = "DAY";
            }
        }

        // Armored periscope outer bezel
        final int borderX = Math.max(24, sw / 16);
        final int borderY = Math.max(18, sh / 14);
        final int frameCol = 0xE6050806;
        g.fill(0, 0, sw, borderY, frameCol);
        g.fill(0, sh - borderY, sw, sh, frameCol);
        g.fill(0, borderY, borderX, sh - borderY, frameCol);
        g.fill(sw - borderX, borderY, sw, sh - borderY, frameCol);

        // Inner armored viewport rim
        g.fill(borderX, borderY, sw - borderX, borderY + 1, subtleColor);
        g.fill(borderX, sh - borderY - 1, sw - borderX, sh - borderY, subtleColor);
        g.fill(borderX, borderY, borderX + 1, sh - borderY, subtleColor);
        g.fill(sw - borderX - 1, borderY, sw - borderX, sh - borderY, subtleColor);

        // Corner brackets inside viewport
        final int cx = sw / 2;
        final int cy = sh / 2;
        final int bLen = 14;
        drawCornerBracket(g, borderX + 6, borderY + 6, bLen, 1, 1, reticleColor);
        drawCornerBracket(g, sw - borderX - 7, borderY + 6, bLen, -1, 1, reticleColor);
        drawCornerBracket(g, borderX + 6, sh - borderY - 7, bLen, 1, -1, reticleColor);
        drawCornerBracket(g, sw - borderX - 7, sh - borderY - 7, bLen, -1, -1, reticleColor);

        // Precision mil-dot crosshair reticle
        final int gap = 6;
        final int arm = Math.min(sw, sh) / 5;
        g.fill(cx - arm, cy, cx - gap, cy + 1, reticleColor);
        g.fill(cx + gap + 1, cy, cx + arm + 1, cy + 1, reticleColor);
        g.fill(cx, cy - arm * 2 / 3, cx + 1, cy - gap, reticleColor);
        g.fill(cx, cy + gap + 1, cx + 1, cy + arm * 2 / 3 + 1, reticleColor);
        // Center dot
        g.fill(cx, cy, cx + 1, cy + 1, reticleColor);

        // Horizontal mil ticks
        for (int i = 1; i <= 4; i++) {
            final int off = gap + i * (arm - gap) / 4;
            final int tickH = (i % 2 == 0) ? 4 : 2;
            g.fill(cx - off, cy - tickH, cx - off + 1, cy + tickH + 1, subtleColor);
            g.fill(cx + off, cy - tickH, cx + off + 1, cy + tickH + 1, subtleColor);
        }
        // Vertical drop stadia ticks
        for (int i = 1; i <= 3; i++) {
            final int off = gap + i * (arm * 2 / 3 - gap) / 3;
            final int tickW = 5 - i;
            g.fill(cx - tickW, cy + off, cx + tickW + 1, cy + off + 1, subtleColor);
        }

        // Top-center azimuth heading indicator
        final Font font = mc.font;
        if (mc.player != null) {
            final float rawYaw = Mth.wrapDegrees(mc.player.getViewYRot(partialTick));
            // Minecraft yaw: 0 = South, 90 = West, 180/-180 = North, -90 = East -> compass heading (N=0, E=90, S=180, W=270)
            final float compassDeg = ((rawYaw + 180.0f) % 360.0f + 360.0f) % 360.0f;
            final int cardinalIdx = Math.round(((rawYaw % 360.0f + 360.0f) % 360.0f) / 45.0f) & 7;
            final String hdgText = String.format(Locale.ROOT, "HDG %03d° %s", Math.round(compassDeg) % 360, CARDINALS[cardinalIdx]);
            final int hw = font.width(hdgText);
            g.fill(cx - hw / 2 - 6, borderY + 5, cx + hw / 2 + 6, borderY + 17, 0x88040806);
            g.drawString(font, hdgText, cx - hw / 2, borderY + 7, reticleColor | 0xFF000000, true);
        }

        // Bottom-right optics magnification & mode telemetry badge
        final float zoom = ClientNvgManager.getSmoothedOpticsZoom(partialTick);
        final String status = String.format(Locale.ROOT, "OPTICS %.1fx  |  %s", zoom, modeLabel);
        final int stW = font.width(status);
        final int sx = sw - borderX - stW - 14;
        final int sy = sh - borderY - 19;
        g.fill(sx - 5, sy - 3, sx + stW + 5, sy + 11, 0x99040806);
        g.drawString(font, status, sx, sy, reticleColor | 0xFF000000, true);

        // Bottom-left subtle controls hint aligned inside frame
        final Component hint = Component.translatable("hud.frontmine.optics.hint");
        final int hintW = font.width(hint);
        final int hx = borderX + 14;
        g.fill(hx - 5, sy - 3, hx + hintW + 5, sy + 11, 0x99040806);
        g.drawString(font, hint, hx, sy, subtleColor | 0xDD000000, true);
    }

    private static void drawCornerBracket(
            final GuiGraphics g,
            final int x, final int y,
            final int len, final int dx, final int dy,
            final int color
    ) {
        final int x1 = dx > 0 ? x : x - len;
        final int x2 = dx > 0 ? x + len : x + 1;
        g.fill(x1, y, x2, y + 1, color);
        final int y1 = dy > 0 ? y : y - len;
        final int y2 = dy > 0 ? y + len : y + 1;
        g.fill(x, y1, x + 1, y2, color);
    }

    private static ResourceLocation resolveMaskTexture(final Minecraft mc, final NvgItem.NvgTier tier) {
        ResourceLocation cached = RESOLVED_MASK_BY_TIER.get(tier);
        if (cached != null) {
            return cached;
        }
        final ResourceLocation desired = PhysMod.id(tier.maskTexturePath());
        try {
            cached = mc.getResourceManager().getResource(desired).isPresent()
                    ? desired
                    : FALLBACK_MASK_TEX;
        } catch (final Throwable ignored) {
            cached = FALLBACK_MASK_TEX;
        }
        RESOLVED_MASK_BY_TIER.put(tier, cached);
        return cached;
    }

    // ------------------------------------------------------------------
    // Armored Observation Optics Camera, FOV Zoom & Hand Suppression
    // ------------------------------------------------------------------

    @SubscribeEvent
    public static void onRenderHand(final RenderHandEvent event) {
        if (ClientNvgManager.isInOptics()) {
            event.setCanceled(true);
        }
    }

    @SubscribeEvent
    public static void onComputeFov(final ViewportEvent.ComputeFov event) {
        if (!ClientNvgManager.isInOptics()) {
            return;
        }
        final float zoom = ClientNvgManager.getSmoothedOpticsZoom((float) event.getPartialTick());
        if (zoom > 1.001f) {
            event.setFOV(event.getFOV() / (double) zoom);
        }
    }

    @SubscribeEvent(priority = EventPriority.HIGH)
    public static void onComputeCameraAngles(final ViewportEvent.ComputeCameraAngles event) {
        if (!ClientNvgManager.isInOptics()) {
            return;
        }
        final Minecraft mc = Minecraft.getInstance();
        final ClientLevel level = mc.level;
        final BlockPos pos = ClientNvgManager.getOpticsBlockPos();
        if (level == null || pos == null) {
            return;
        }

        // Clamp pitch comfortably within commander cupola elevation limits
        final float clampedPitch = Mth.clamp(event.getPitch(), -75.0f, 75.0f);
        event.setPitch(clampedPitch);

        // Compute live world position of optics lens (seamlessly tracks moving/rotating VS2 ships)
        ClientNvgManager.resolveOpticsWorldPose(level, pos, SCRATCH_OPTICS_POS, null);

        // Tiny forward nudge along look direction so the periscope housing never clips the near plane
        final double yawRad = Math.toRadians(event.getYaw());
        final double pitchRad = Math.toRadians(clampedPitch);
        final double cosP = Math.cos(pitchRad);
        final double fx = -Math.sin(yawRad) * cosP;
        final double fy = -Math.sin(pitchRad);
        final double fz = Math.cos(yawRad) * cosP;

        final double camX = SCRATCH_OPTICS_POS.x + fx * 0.42d;
        final double camY = SCRATCH_OPTICS_POS.y + 0.12d + fy * 0.42d;
        final double camZ = SCRATCH_OPTICS_POS.z + fz * 0.42d;

        setCameraPosition(event.getCamera(), new Vec3(camX, camY, camZ));
    }

    @SubscribeEvent
    public static void onClientLogout(final ClientPlayerNetworkEvent.LoggingOut event) {
        invalidateMaskCache();
    }

    /**
     * Updates {@link Camera} position safely across both Mojmap and SRG/obfuscated runtimes by
     * resolving the unique {@code void setPosition(Vec3)} method on {@link Camera}.
     */
    private static void setCameraPosition(final Camera camera, final Vec3 worldPos) {
        if (!cameraMethodResolved) {
            synchronized (ClientNvgOverlay.class) {
                if (!cameraMethodResolved) {
                    Method found = null;
                    try {
                        found = Camera.class.getDeclaredMethod("setPosition", Vec3.class);
                    } catch (final NoSuchMethodException ignored) {
                        for (final Method m : Camera.class.getDeclaredMethods()) {
                            if (m.getReturnType() == void.class
                                    && m.getParameterCount() == 1
                                    && m.getParameterTypes()[0] == Vec3.class) {
                                found = m;
                                break;
                            }
                        }
                    }
                    if (found != null) {
                        found.setAccessible(true);
                    }
                    mCameraSetPositionVec3 = found;
                    cameraMethodResolved = true;
                }
            }
        }
        final Method m = mCameraSetPositionVec3;
        if (m != null) {
            try {
                m.invoke(camera, worldPos);
            } catch (final Throwable ignored) {
            }
        }
    }
}
