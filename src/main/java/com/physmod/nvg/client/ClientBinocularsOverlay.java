package com.physmod.nvg.client;

import com.mojang.blaze3d.systems.RenderSystem;
import com.physmod.PhysMod;
import com.physmod.postfx.client.PostFxEditorBypass;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.util.Mth;
import net.minecraft.world.phys.Vec3;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.client.event.RenderGuiEvent;
import net.minecraftforge.client.event.RenderGuiOverlayEvent;
import net.minecraftforge.client.event.RenderHandEvent;
import net.minecraftforge.client.event.ViewportEvent;
import net.minecraftforge.client.gui.overlay.VanillaGuiOverlay;
import net.minecraftforge.eventbus.api.EventPriority;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;

import java.util.Locale;

/**
 * Client-only optical mask, FOV magnification, vanilla HUD suppression, and digital military
 * telemetry HUD (mil-dot stadiametric crosshair, azimuth/elevation readout, zoom/mode indicator,
 * and 512m IR Laser Rangefinder panel) for {@link com.physmod.nvg.BinocularsItem}.
 */
@Mod.EventBusSubscriber(modid = PhysMod.MOD_ID, value = Dist.CLIENT, bus = Mod.EventBusSubscriber.Bus.FORGE)
public final class ClientBinocularsOverlay {

    private static final ResourceLocation BINOCULARS_MASK_TEX = PhysMod.id("textures/nvg/binoculars_mask.png");
    private static final String[] CARDINALS = {"S", "SW", "W", "NW", "N", "NE", "E", "SE"};
    /** Alpha multiplier for the dimmed stored ("LRF: LAST") rangefinder readout. */
    private static final float STORED_ALPHA_FACTOR = 0.55f;

    private ClientBinocularsOverlay() {
    }

    // ------------------------------------------------------------------
    // Vanilla HUD Suppression, 1st-Person Hand Hiding & Optical FOV Zoom
    // ------------------------------------------------------------------

    @SubscribeEvent(priority = EventPriority.HIGHEST)
    public static void onRenderGuiOverlayPre(final RenderGuiOverlayEvent.Pre event) {
        if (!ClientBinocularsManager.isActive()) {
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

    @SubscribeEvent
    public static void onRenderHand(final RenderHandEvent event) {
        if (ClientBinocularsManager.isActive()) {
            event.setCanceled(true);
        }
    }

    @SubscribeEvent
    public static void onComputeFov(final ViewportEvent.ComputeFov event) {
        if (!ClientBinocularsManager.isActive()) {
            return;
        }
        final float zoom = ClientBinocularsManager.getSmoothedZoom((float) event.getPartialTick());
        if (zoom > 1.001f) {
            event.setFOV(Math.max(1.5d, event.getFOV() / (double) zoom));
        }
    }

    // ------------------------------------------------------------------
    // Binocular Optical Mask (Pre) & Digital Military HUD (Post)
    // ------------------------------------------------------------------

    @SubscribeEvent(priority = EventPriority.HIGHEST)
    public static void onRenderGuiPre(final RenderGuiEvent.Pre event) {
        if (!ClientBinocularsManager.isActive()) {
            return;
        }
        final Minecraft mc = Minecraft.getInstance();
        if (mc.screen != null || mc.options.hideGui || mc.player == null || mc.level == null) {
            return;
        }
        if (PostFxEditorBypass.shouldBypassPostFx(mc)) {
            return;
        }

        final GuiGraphics g = event.getGuiGraphics();
        final int sw = event.getWindow().getGuiScaledWidth();
        final int sh = event.getWindow().getGuiScaledHeight();

        RenderSystem.disableDepthTest();
        RenderSystem.depthMask(false);
        RenderSystem.enableBlend();
        RenderSystem.defaultBlendFunc();
        RenderSystem.setShaderColor(1.0f, 1.0f, 1.0f, 1.0f);
        try {
            g.blit(BINOCULARS_MASK_TEX, 0, 0, 0.0f, 0.0f, sw, sh, sw, sh);
        } finally {
            RenderSystem.setShaderColor(1.0f, 1.0f, 1.0f, 1.0f);
            RenderSystem.disableBlend();
            RenderSystem.depthMask(true);
            RenderSystem.enableDepthTest();
        }
    }

    @SubscribeEvent(priority = EventPriority.NORMAL)
    public static void onRenderGuiPost(final RenderGuiEvent.Post event) {
        if (!ClientBinocularsManager.isActive()) {
            return;
        }
        final Minecraft mc = Minecraft.getInstance();
        if (mc.screen != null || mc.options.hideGui || mc.player == null || mc.level == null) {
            return;
        }
        if (PostFxEditorBypass.shouldBypassPostFx(mc)) {
            return;
        }

        final GuiGraphics g = event.getGuiGraphics();
        final int sw = event.getWindow().getGuiScaledWidth();
        final int sh = event.getWindow().getGuiScaledHeight();
        final float partialTick = event.getPartialTick();
        final Font font = mc.font;
        final LocalPlayer player = mc.player;

        final int mode = ClientBinocularsManager.getMode();
        final int accent;
        final int subtle;
        final int solidAccent;
        final String modeLabel;
        switch (mode) {
            case ClientBinocularsManager.MODE_NVG_P45 -> {
                accent = 0xCCCBEFFF;
                subtle = 0x66CBEFFF;
                solidAccent = 0xFFCBEFFF;
                modeLabel = "NVG P45";
            }
            case ClientBinocularsManager.MODE_THERMAL -> {
                accent = 0xDDFFCC55;
                subtle = 0x66FFCC55;
                solidAccent = 0xFFFFCC55;
                modeLabel = "FLIR";
            }
            default -> {
                accent = 0xCC33EEAA;
                subtle = 0x6633EEAA;
                solidAccent = 0xFF33EEAA;
                modeLabel = "DAY";
            }
        }

        final int cx = sw / 2;
        final int cy = sh / 2;
        final boolean laserActive = ClientBinocularsManager.isLaserActive();
        final boolean laserPulse = ((mc.level.getGameTime() / 4L) & 1L) == 0L;

        // 1. Precision Mil-Dot Stadiametric Crosshair + Corner Targeting Brackets
        renderCrosshair(g, sw, sh, cx, cy, accent, subtle, laserActive, laserPulse);

        // 2. Top Center: Digital Azimuth Compass + Elevation Pitch
        final float rawYaw = Mth.wrapDegrees(player.getViewYRot(partialTick));
        final float compassDeg = ((rawYaw + 180.0f) % 360.0f + 360.0f) % 360.0f;
        final int cardinalIdx = Math.round(((rawYaw % 360.0f + 360.0f) % 360.0f) / 45.0f) & 7;
        final int elvDeg = Math.round(-player.getViewXRot(partialTick));
        final String hdgText = String.format(
                Locale.ROOT,
                "HDG %03d\u00B0 %s  |  ELV %+d\u00B0",
                Math.round(compassDeg) % 360,
                CARDINALS[cardinalIdx],
                elvDeg
        );
        final int hdgW = font.width(hdgText);
        final int topY = Math.max(16, sh / 10);
        g.fill(cx - hdgW / 2 - 7, topY - 3, cx + hdgW / 2 + 7, topY + 11, 0x88040A08);
        g.fill(cx - hdgW / 2 - 7, topY - 3, cx + hdgW / 2 + 7, topY - 2, subtle);
        g.fill(cx - hdgW / 2 - 7, topY + 10, cx + hdgW / 2 + 7, topY + 11, subtle);
        g.drawString(font, hdgText, cx - hdgW / 2, topY, solidAccent, true);

        // 3. Left Lens Telemetry: Magnification + Optical Channel
        final float smoothedZoom = ClientBinocularsManager.getSmoothedZoom(partialTick);
        final String zoomLine = String.format(Locale.ROOT, "ZOOM %.1fx", smoothedZoom);
        final String modeLine = "MODE: " + modeLabel;
        final int leftW = Math.max(font.width(zoomLine), font.width(modeLine)) + 10;
        final int leftX = Math.max(16, (int) (sw * 0.13f));
        final int leftY = cy - 20;
        final int leftH = 34;

        g.fill(leftX - 5, leftY - 4, leftX - 5 + leftW, leftY - 4 + leftH, 0x88040A08);
        g.fill(leftX - 5, leftY - 4, leftX - 4, leftY - 4 + leftH, accent);
        g.drawString(font, zoomLine, leftX, leftY, solidAccent, true);
        g.drawString(font, modeLine, leftX, leftY + 11, solidAccent, true);

        // Compact 6-step zoom indicator bar
        final int steps = ClientBinocularsManager.getZoomStepCount();
        final int activeStep = ClientBinocularsManager.getZoomStepIndex();
        final int barY = leftY + 23;
        for (int i = 0; i < steps; i++) {
            final int bx = leftX + i * 9;
            final int col = i <= activeStep ? solidAccent : (subtle & 0x55FFFFFF);
            g.fill(bx, barY, bx + 7, barY + 3, col);
        }

        // 4. Right Lens Telemetry: 512m IR Laser Rangefinder Readout
        renderRangefinderPanel(g, font, sw, cy, accent, subtle, solidAccent, laserActive, laserPulse);
    }

    private static void renderCrosshair(
            final GuiGraphics g,
            final int sw,
            final int sh,
            final int cx,
            final int cy,
            final int accent,
            final int subtle,
            final boolean laserActive,
            final boolean laserPulse
    ) {
        final int minDim = Math.min(sw, sh);
        final int gap = 8;
        final int armH = Math.max(36, minDim / 4);
        final int armV = Math.max(28, minDim / 5);

        // Main horizontal & vertical crosshair arms with open center gap
        g.fill(cx - armH, cy, cx - gap, cy + 1, accent);
        g.fill(cx + gap + 1, cy, cx + armH + 1, cy + 1, accent);
        g.fill(cx, cy - armV, cx + 1, cy - gap, accent);
        g.fill(cx, cy + gap + 1, cx + 1, cy + armV + 1, accent);

        // Center aiming pip (pulses crisp crimson/emerald while IR laser is firing)
        final int centerDotCol = laserActive
                ? (laserPulse ? 0xFFFF4455 : 0xFF44FF88)
                : accent;
        g.fill(cx, cy, cx + 1, cy + 1, centerDotCol);

        // Fine mil-hash ticks along horizontal arms (4 per side)
        for (int i = 1; i <= 4; i++) {
            final int off = gap + i * (armH - gap) / 4;
            final int tickH = (i % 2 == 0) ? 4 : 2;
            g.fill(cx - off, cy - tickH, cx - off + 1, cy + tickH + 1, subtle);
            g.fill(cx + off, cy - tickH, cx + off + 1, cy + tickH + 1, subtle);
        }

        // Upper mil-hash ticks + lower stadiametric rangefinder drop bars
        for (int i = 1; i <= 3; i++) {
            final int off = gap + i * (armV - gap) / 3;
            final int topW = (i == 2) ? 3 : 2;
            g.fill(cx - topW, cy - off, cx + topW + 1, cy - off + 1, subtle);

            final int dropW = Math.max(2, 7 - i * 2);
            g.fill(cx - dropW, cy + off, cx + dropW + 1, cy + off + 1, subtle);
        }

        // Corner targeting brackets around central optics box
        final int boxR = Math.max(24, minDim / 9);
        final int bLen = 9;
        final int bracketCol = laserActive
                ? (laserPulse ? 0xDDFF4455 : 0xDD44FF88)
                : subtle;
        drawCornerBracket(g, cx - boxR, cy - boxR, bLen, 1, 1, bracketCol);
        drawCornerBracket(g, cx + boxR, cy - boxR, bLen, -1, 1, bracketCol);
        drawCornerBracket(g, cx - boxR, cy + boxR, bLen, 1, -1, bracketCol);
        drawCornerBracket(g, cx + boxR, cy + boxR, bLen, -1, -1, bracketCol);
    }

    private static void renderRangefinderPanel(
            final GuiGraphics g,
            final Font font,
            final int sw,
            final int cy,
            final int accent,
            final int subtle,
            final int solidAccent,
            final boolean laserActive,
            final boolean laserPulse
    ) {
        final int rightAnchor = sw - Math.max(16, (int) (sw * 0.13f));
        final int panelY = cy - 26;

        // Laser off: dimmed stored readout ("LRF: LAST") if any raycast ever completed, else STBY.
        final boolean stored = !laserActive && ClientBinocularsManager.hasStoredMeasurement();
        if (!laserActive && !stored) {
            final String standby = "LRF: STBY";
            final int w = font.width(standby) + 10;
            final int x = rightAnchor - w;
            g.fill(x, panelY, rightAnchor, panelY + 16, 0x88040A08);
            g.fill(rightAnchor - 1, panelY, rightAnchor, panelY + 16, subtle);
            g.drawString(font, standby, x + 5, panelY + 4, (solidAccent & 0x00FFFFFF) | 0xAA000000, true);
            return;
        }

        final float dim = laserActive ? 1.0f : STORED_ALPHA_FACTOR;
        final int statusCol = laserActive
                ? (laserPulse ? 0xFFFF4455 : 0xFF44FF88)
                : dimAlpha(solidAccent, dim);
        final String header = laserActive ? "[IR LRF ACTIVE]" : "LRF: LAST";

        if (!ClientBinocularsManager.hasLaserHit()) {
            final String noReturn = Component.translatable("hud.frontmine.binoculars.no_target").getString();
            final int contentW = Math.max(font.width(header), font.width(noReturn));
            final int boxW = contentW + 10;
            final int x = rightAnchor - boxW;
            g.fill(x, panelY, rightAnchor, panelY + 27, 0x88040A08);
            g.fill(rightAnchor - 1, panelY, rightAnchor, panelY + 27, statusCol);
            g.drawString(font, header, x + 5, panelY + 4, statusCol, true);
            g.drawString(font, noReturn, x + 5, panelY + 15, dimAlpha(0xFFCCCCCC, dim), true);
            return;
        }

        final Vec3 hit = ClientBinocularsManager.getLastHitPos();
        final double dist = ClientBinocularsManager.getLastDistanceMeters();
        final double deltaY = ClientBinocularsManager.getLastDeltaY();
        final boolean isEntity = ClientBinocularsManager.wasLastHitEntity();

        final String distLine = String.format(Locale.ROOT, "DIST %.1f m", dist);
        final String dyLine = String.format(Locale.ROOT, "\u0394Y %+.1f m", deltaY);
        final String coordLine = hit != null
                ? String.format(Locale.ROOT, "X %d  Y %d  Z %d",
                        Mth.floor(hit.x), Mth.floor(hit.y), Mth.floor(hit.z))
                : "X 0  Y 0  Z 0";
        final String targetTag = Component.translatable(isEntity
                ? "hud.frontmine.binoculars.target_entity"
                : "hud.frontmine.binoculars.target_terrain").getString();
        final String targetLine = "TARGET: " + targetTag;

        int contentW = font.width(header);
        contentW = Math.max(contentW, font.width(distLine));
        contentW = Math.max(contentW, font.width(dyLine));
        contentW = Math.max(contentW, font.width(coordLine));
        contentW = Math.max(contentW, font.width(targetLine));

        final int boxW = contentW + 10;
        final int boxH = 60;
        final int x = rightAnchor - boxW;
        g.fill(x, panelY, rightAnchor, panelY + boxH, 0x88040A08);
        g.fill(rightAnchor - 1, panelY, rightAnchor, panelY + boxH, statusCol);
        g.fill(x, panelY, rightAnchor, panelY + 1, dimAlpha(accent, dim));

        g.drawString(font, header, x + 5, panelY + 4, statusCol, true);
        g.drawString(font, distLine, x + 5, panelY + 15, dimAlpha(solidAccent, dim), true);
        g.drawString(font, dyLine, x + 5, panelY + 26, dimAlpha(solidAccent, dim), true);
        g.drawString(font, coordLine, x + 5, panelY + 37, dimAlpha(0xFFD8E8E2, dim), true);
        g.drawString(font, targetLine, x + 5, panelY + 48, dimAlpha(isEntity ? 0xFFFF6655 : solidAccent, dim), true);
    }

    /** Multiplies the alpha channel of an ARGB color by {@code factor} (dims the stored LRF readout). */
    private static int dimAlpha(final int argb, final float factor) {
        final int alpha = Mth.clamp(Math.round(((argb >>> 24) & 0xFF) * factor), 0, 255);
        return (argb & 0x00FFFFFF) | (alpha << 24);
    }

    private static void drawCornerBracket(
            final GuiGraphics g,
            final int x,
            final int y,
            final int len,
            final int dx,
            final int dy,
            final int color
    ) {
        final int x1 = dx > 0 ? x : x - len;
        final int x2 = dx > 0 ? x + len : x + 1;
        g.fill(x1, y, x2, y + 1, color);
        final int y1 = dy > 0 ? y : y - len;
        final int y2 = dy > 0 ? y + len : y + 1;
        g.fill(x, y1, x + 1, y2, color);
    }
}
