package com.physmod.compat.axiom;

import com.physmod.postfx.client.AxiomBridge;
import net.minecraft.client.Minecraft;
import net.minecraft.world.entity.Entity;

/**
 * Client-only input compatibility gate for Axiom (and any other detached free-cam).
 *
 * <p>Axiom's editor drives its own camera (free-cam entity / editor look state) while
 * {@code mc.screen} stays {@code null} — vanilla screen-based guards therefore never see it.
 * FrontMine's zoom sensitivity scaling, first-person camera locks, optics camera pinning and
 * gizmo movement freeze must ALL stand down while an external camera owns the view, so our own
 * optics never fight the editor camera (latent-conflict hygiene).</p>
 *
 * <p><b>NOTE:</b> the playtest "camera snaps back to the look direction captured at editor-open"
 * bug is NOT caused by FrontMine — its verified root cause is CameraOverhaul's per-frame
 * {@code Camera.setRotation} overwrite (see {@link CameraOverhaulAxiomCompat} and
 * {@code G:\MinecraftDecorMod\docs\research\AXIOM_CAMERA_SNAPBACK_HANDOFF.md}). This gate only
 * keeps FrontMine's own camera/input effects out of Axiom's way.</p>
 *
 * <p>Detection is two-layered and zero-dependency:</p>
 * <ol>
 *   <li><b>Generic free-cam probe:</b> {@code mc.getCameraEntity() != mc.player} — true whenever
 *       ANY mod (Axiom free-cam, ReplayMod, spectator entity view, ...) detached the camera.
 *       Works even without Axiom installed and without binding any Axiom API.</li>
 *   <li><b>Axiom editor probe:</b> {@link AxiomBridge#isAxiomUiOpen()} (reflective
 *       {@code EditorUI.isActive()} / {@code ContextMenuManager.isActive()}, fail-once safe) —
 *       covers Axiom editor sessions that keep the camera entity on the player.</li>
 * </ol>
 *
 * <p>Never loaded on a dedicated server: every caller is a {@code Dist.CLIENT} event subscriber
 * or a client-array mixin ({@code MouseHandlerZoomMixin}).</p>
 */
public final class AxiomInputCompat {

    private AxiomInputCompat() {
    }

    /**
     * Returns {@code true} when an external camera (Axiom editor/free-cam or any detached camera
     * entity) currently owns the view. FrontMine input/camera handlers must not cancel, scale,
     * pin or re-apply anything while this is {@code true}.
     */
    public static boolean isExternalCameraActive() {
        final Minecraft mc = Minecraft.getInstance();
        if (mc == null || mc.level == null || mc.player == null) {
            return false;
        }
        // Generic detached-camera probe (Axiom free-cam sets a custom camera entity).
        final Entity cam = mc.getCameraEntity();
        if (cam != null && cam != mc.player) {
            return true;
        }
        // Axiom editor UI active (ImGui overlay, NOT a vanilla Screen).
        return AxiomBridge.isAxiomUiOpen();
    }
}