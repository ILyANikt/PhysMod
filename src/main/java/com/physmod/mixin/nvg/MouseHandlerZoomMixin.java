package com.physmod.mixin.nvg;

import com.physmod.compat.axiom.AxiomInputCompat;
import com.physmod.nvg.client.ClientBinocularsManager;
import com.physmod.nvg.client.ClientNvgManager;
import net.minecraft.client.MouseHandler;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Non-destructive, conflict-free angular mouse sensitivity scaling while zoomed in
 * {@code frontmine:binoculars} (2x..20x) or {@code frontmine:ir_optics} (1x..8x).
 *
 * <p>Uses {@code @Inject(HEAD)} on {@link MouseHandler#turnPlayer()} rather than {@code @Redirect}
 * on {@code LocalPlayer.turn(DD)V}, guaranteeing 100% coexistence with other zoom mods
 * (e.g. UltraCraft, OK Zoomer) while never mutating {@code mc.options.sensitivity()}.</p>
 *
 * <p><b>Axiom / free-cam safety:</b> the inject NEVER cancels and stands down completely while
 * an external camera owns the view ({@link AxiomInputCompat#isExternalCameraActive()} — Axiom
 * editor/free-cam or any detached camera entity). Axiom rotates its own camera through this same
 * method; scaling or consuming its deltas would fight the editor look every frame.</p>
 */
@Mixin(MouseHandler.class)
public abstract class MouseHandlerZoomMixin {

    @Shadow
    private double accumulatedDX;

    @Shadow
    private double accumulatedDY;

    @Inject(method = "turnPlayer", at = @At("HEAD"))
    private void frontmine$scaleZoomedTurn(final CallbackInfo ci) {
        if (this.accumulatedDX == 0.0d && this.accumulatedDY == 0.0d) {
            return;
        }
        // Axiom editor / free-cam (or any detached camera): never touch its mouse deltas.
        if (AxiomInputCompat.isExternalCameraActive()) {
            return;
        }
        double scale = 1.0d;
        if (ClientBinocularsManager.isActive()) {
            scale = 1.0d / Math.max(1.0d, ClientBinocularsManager.getZoom());
        } else if (ClientNvgManager.isInOptics()) {
            scale = 1.0d / Math.max(1.0d, ClientNvgManager.getOpticsZoom());
        }
        if (scale < 0.999d) {
            this.accumulatedDX *= scale;
            this.accumulatedDY *= scale;
        }
    }
}
