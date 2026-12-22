package com.physmod.lights.client.gui;

import com.mojang.blaze3d.vertex.VertexConsumer;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.narration.NarrationElementOutput;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.network.chat.Component;
import net.minecraft.util.Mth;
import org.joml.Matrix4f;

import java.util.Locale;
import java.util.function.Consumer;

/**
 * Interactive GPU-interpolated HSV/RGB Color Wheel + vertical Value (brightness) bar rendered
 * directly via {@link RenderType#gui()} quads/fans (zero texture dependency). Supports smooth
 * dragging on both the hue/saturation wheel and the value bar (including low/dark values for
 * darkening lights).
 */
public final class ColorWheelWidget extends AbstractWidget {

    private static final int SEGMENTS = 48;
    private static final int BAR_WIDTH = 14;
    private static final int GAP = 6;

    private float hue;        // 0..1
    private float saturation; // 0..1
    private float value;      // 0..1
    private final Consumer<String> onHexChanged;

    private boolean draggingWheel = false;
    private boolean draggingBar = false;

    public ColorWheelWidget(
            final int x, final int y, final int width, final int height,
            final int initialRgb,
            final Consumer<String> onHexChanged
    ) {
        super(x, y, width, height, Component.empty());
        this.onHexChanged = onHexChanged;
        setFromRgb(initialRgb);
    }

    public void setFromRgb(final int rgb) {
        final float r = ((rgb >> 16) & 0xFF) / 255.0f;
        final float g = ((rgb >> 8) & 0xFF) / 255.0f;
        final float b = (rgb & 0xFF) / 255.0f;
        final float max = Math.max(r, Math.max(g, b));
        final float min = Math.min(r, Math.min(g, b));
        final float delta = max - min;
        this.value = max;
        this.saturation = max <= 1.0e-5f ? 0.0f : (delta / max);
        if (delta <= 1.0e-5f) {
            // keep current hue when gray/white/black
        } else if (max == r) {
            this.hue = ((g - b) / delta) / 6.0f;
            if (this.hue < 0.0f) this.hue += 1.0f;
        } else if (max == g) {
            this.hue = (((b - r) / delta) + 2.0f) / 6.0f;
        } else {
            this.hue = (((r - g) / delta) + 4.0f) / 6.0f;
        }
    }

    public int getCurrentRgb() {
        return hsvToRgb(this.hue, this.saturation, this.value);
    }

    public String getCurrentHex() {
        return String.format(Locale.ROOT, "#%06X", getCurrentRgb() & 0xFFFFFF);
    }

    private float wheelRadius() {
        final int availW = this.width - BAR_WIDTH - GAP;
        return Math.max(12.0f, Math.min(availW, this.height) * 0.5f - 2.0f);
    }

    private float wheelCenterX() {
        return this.getX() + wheelRadius() + 2.0f;
    }

    private float wheelCenterY() {
        return this.getY() + this.height * 0.5f;
    }

    private int barX() {
        return this.getX() + this.width - BAR_WIDTH;
    }

    @Override
    protected void renderWidget(final GuiGraphics graphics, final int mouseX, final int mouseY, final float partialTick) {
        final float cx = wheelCenterX();
        final float cy = wheelCenterY();
        final float rad = wheelRadius();
        final int bx = barX();
        final int by = this.getY() + 2;
        final int bh = this.height - 4;

        final Matrix4f mat = graphics.pose().last().pose();
        final VertexConsumer vc = graphics.bufferSource().getBuffer(RenderType.gui());

        // 1) Outer dark border ring for wheel
        drawWheelRing(vc, mat, cx, cy, rad + 1.5f, 0.0f, 0xFF141820);

        // 2) Smooth HSV wheel (center = white*value, outer rim = saturated hue*value)
        final int centerRgb = hsvToRgb(0.0f, 0.0f, this.value);
        final int cr = (centerRgb >> 16) & 0xFF;
        final int cg = (centerRgb >> 8) & 0xFF;
        final int cb = centerRgb & 0xFF;

        for (int i = 0; i < SEGMENTS; i++) {
            final float h0 = (float) i / SEGMENTS;
            final float h1 = (float) (i + 1) / SEGMENTS;
            final float a0 = h0 * Mth.TWO_PI;
            final float a1 = h1 * Mth.TWO_PI;
            final float x0 = cx + Mth.cos(a0) * rad;
            final float y0 = cy + Mth.sin(a0) * rad;
            final float x1 = cx + Mth.cos(a1) * rad;
            final float y1 = cy + Mth.sin(a1) * rad;

            final int c0 = hsvToRgb(h0, 1.0f, this.value);
            final int c1 = hsvToRgb(h1, 1.0f, this.value);

            // Front-face CCW winding in NDC (Y-down screen space: center -> p1 -> p0 -> center)
            // so RenderType.gui() backface culling never discards the wheel.
            vc.vertex(mat, cx, cy, 0.0f).color(cr, cg, cb, 255).endVertex();
            vc.vertex(mat, x1, y1, 0.0f).color((c1 >> 16) & 0xFF, (c1 >> 8) & 0xFF, c1 & 0xFF, 255).endVertex();
            vc.vertex(mat, x0, y0, 0.0f).color((c0 >> 16) & 0xFF, (c0 >> 8) & 0xFF, c0 & 0xFF, 255).endVertex();
            vc.vertex(mat, cx, cy, 0.0f).color(cr, cg, cb, 255).endVertex();
        }

        // 3) Value (brightness) bar border + gradient quad
        emitSolidQuad(vc, mat, bx - 1, by - 1, bx + BAR_WIDTH + 1, by + bh + 1, 0xFF141820);
        final int topRgb = hsvToRgb(this.hue, this.saturation, 1.0f);
        final int tr = (topRgb >> 16) & 0xFF;
        final int tg = (topRgb >> 8) & 0xFF;
        final int tb = topRgb & 0xFF;
        vc.vertex(mat, bx, by, 0.0f).color(tr, tg, tb, 255).endVertex();
        vc.vertex(mat, bx, by + bh, 0.0f).color(0, 0, 0, 255).endVertex();
        vc.vertex(mat, bx + BAR_WIDTH, by + bh, 0.0f).color(0, 0, 0, 255).endVertex();
        vc.vertex(mat, bx + BAR_WIDTH, by, 0.0f).color(tr, tg, tb, 255).endVertex();

        // 4) Selection indicator on wheel
        final float selA = this.hue * Mth.TWO_PI;
        final float sx = cx + Mth.cos(selA) * (this.saturation * rad);
        final float sy = cy + Mth.sin(selA) * (this.saturation * rad);
        emitSolidQuad(vc, mat, sx - 3.5f, sy - 3.5f, sx + 3.5f, sy + 3.5f, 0xFF000000);
        emitSolidQuad(vc, mat, sx - 2.2f, sy - 2.2f, sx + 2.2f, sy + 2.2f, 0xFFFFFFFF);
        emitSolidQuad(vc, mat, sx - 1.2f, sy - 1.2f, sx + 1.2f, sy + 1.2f, 0xFF000000 | getCurrentRgb());

        // 5) Selection indicator on value bar
        final float vy = by + (1.0f - this.value) * bh;
        emitSolidQuad(vc, mat, bx - 2, vy - 2.0f, bx + BAR_WIDTH + 2, vy + 2.0f, 0xFF000000);
        emitSolidQuad(vc, mat, bx - 1, vy - 1.0f, bx + BAR_WIDTH + 1, vy + 1.0f, 0xFFFFFFFF);

        graphics.flush();
    }

    @Override
    public boolean mouseClicked(final double mouseX, final double mouseY, final int button) {
        if (!this.active || !this.visible || button != 0) {
            return false;
        }
        final int bx = barX();
        final int by = this.getY() + 2;
        final int bh = this.height - 4;
        if (mouseX >= bx - 2 && mouseX <= bx + BAR_WIDTH + 2 && mouseY >= by - 2 && mouseY <= by + bh + 2) {
            this.draggingBar = true;
            this.draggingWheel = false;
            updateBar(mouseY);
            return true;
        }
        final float cx = wheelCenterX();
        final float cy = wheelCenterY();
        final float rad = wheelRadius();
        if (Math.hypot(mouseX - cx, mouseY - cy) <= rad + 3.0f) {
            this.draggingWheel = true;
            this.draggingBar = false;
            updateWheel(mouseX, mouseY);
            return true;
        }
        return false;
    }

    @Override
    public boolean mouseDragged(final double mouseX, final double mouseY, final int button,
                                final double dragX, final double dragY) {
        if (button != 0) {
            return false;
        }
        if (this.draggingWheel) {
            updateWheel(mouseX, mouseY);
            return true;
        }
        if (this.draggingBar) {
            updateBar(mouseY);
            return true;
        }
        return false;
    }

    @Override
    public boolean mouseReleased(final double mouseX, final double mouseY, final int button) {
        if (button == 0 && (this.draggingWheel || this.draggingBar)) {
            this.draggingWheel = false;
            this.draggingBar = false;
            return true;
        }
        return false;
    }

    public boolean isDraggingColor() {
        return this.draggingWheel || this.draggingBar;
    }

    private void updateWheel(final double mx, final double my) {
        final float cx = wheelCenterX();
        final float cy = wheelCenterY();
        final float rad = wheelRadius();
        final double dx = mx - cx;
        final double dy = my - cy;
        double angle = Math.atan2(dy, dx);
        if (angle < 0.0) {
            angle += Math.PI * 2.0;
        }
        this.hue = (float) (angle / (Math.PI * 2.0));
        this.saturation = Mth.clamp((float) (Math.hypot(dx, dy) / rad), 0.0f, 1.0f);
        if (this.value < 0.08f) {
            this.value = 1.0f; // picking a hue from pure black automatically lifts brightness
        }
        this.onHexChanged.accept(getCurrentHex());
    }

    private void updateBar(final double my) {
        final int by = this.getY() + 2;
        final int bh = Math.max(1, this.height - 4);
        this.value = Mth.clamp(1.0f - (float) ((my - by) / bh), 0.0f, 1.0f);
        this.onHexChanged.accept(getCurrentHex());
    }

    @Override
    protected void updateWidgetNarration(final NarrationElementOutput narration) {
    }

    private static void drawWheelRing(final VertexConsumer vc, final Matrix4f mat,
                                      final float cx, final float cy, final float outerR,
                                      final float innerR, final int argb) {
        final int a = (argb >>> 24) & 0xFF;
        final int r = (argb >>> 16) & 0xFF;
        final int g = (argb >>> 8) & 0xFF;
        final int b = argb & 0xFF;
        for (int i = 0; i < SEGMENTS; i++) {
            final float a0 = (float) i / SEGMENTS * Mth.TWO_PI;
            final float a1 = (float) (i + 1) / SEGMENTS * Mth.TWO_PI;
            final float c0 = Mth.cos(a0), s0 = Mth.sin(a0);
            final float c1 = Mth.cos(a1), s1 = Mth.sin(a1);
            // Front-face CCW in NDC (negative signed area in Y-down screen space)
            vc.vertex(mat, cx + c0 * outerR, cy + s0 * outerR, 0.0f).color(r, g, b, a).endVertex();
            vc.vertex(mat, cx + c0 * innerR, cy + s0 * innerR, 0.0f).color(r, g, b, a).endVertex();
            vc.vertex(mat, cx + c1 * innerR, cy + s1 * innerR, 0.0f).color(r, g, b, a).endVertex();
            vc.vertex(mat, cx + c1 * outerR, cy + s1 * outerR, 0.0f).color(r, g, b, a).endVertex();
        }
    }

    private static void emitSolidQuad(final VertexConsumer vc, final Matrix4f mat,
                                      final float x0, final float y0, final float x1, final float y1,
                                      final int argb) {
        final int a = (argb >>> 24) & 0xFF;
        final int r = (argb >>> 16) & 0xFF;
        final int g = (argb >>> 8) & 0xFF;
        final int b = argb & 0xFF;
        vc.vertex(mat, x0, y0, 0.0f).color(r, g, b, a).endVertex();
        vc.vertex(mat, x0, y1, 0.0f).color(r, g, b, a).endVertex();
        vc.vertex(mat, x1, y1, 0.0f).color(r, g, b, a).endVertex();
        vc.vertex(mat, x1, y0, 0.0f).color(r, g, b, a).endVertex();
    }

    public static int hsvToRgb(final float h, final float s, final float v) {
        final float hue6 = (h - Mth.floor(h)) * 6.0f;
        final int sector = (int) hue6;
        final float f = hue6 - sector;
        final float p = v * (1.0f - s);
        final float q = v * (1.0f - f * s);
        final float t = v * (1.0f - (1.0f - f) * s);
        final float rf, gf, bf;
        switch (sector % 6) {
            case 0 -> { rf = v; gf = t; bf = p; }
            case 1 -> { rf = q; gf = v; bf = p; }
            case 2 -> { rf = p; gf = v; bf = t; }
            case 3 -> { rf = p; gf = q; bf = v; }
            case 4 -> { rf = t; gf = p; bf = v; }
            default -> { rf = v; gf = p; bf = q; }
        }
        final int ri = Mth.clamp(Math.round(rf * 255.0f), 0, 255);
        final int gi = Mth.clamp(Math.round(gf * 255.0f), 0, 255);
        final int bi = Mth.clamp(Math.round(bf * 255.0f), 0, 255);
        return (ri << 16) | (gi << 8) | bi;
    }
}
