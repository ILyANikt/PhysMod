package com.physmod.client.gizmo;

import com.physmod.PhysMod;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.world.phys.Vec3;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.client.event.ClientPlayerNetworkEvent;
import net.minecraftforge.client.event.MovementInputUpdateEvent;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;
import org.jetbrains.annotations.Nullable;

/**
 * Pins the local player / camera in place while actively dragging a 3D gizmo handle so the
 * press-frame drag plane and axis projection never drift (per {@code GIZMO_SYSTEM_REFERENCE.md} §6.3).
 * Releases automatically as soon as dragging finishes or the editor screen closes.
 */
@Mod.EventBusSubscriber(modid = PhysMod.MOD_ID, bus = Mod.EventBusSubscriber.Bus.FORGE, value = Dist.CLIENT)
public final class GizmoMovementFreeze {

    private static boolean frozen = false;
    @Nullable
    private static Vec3 frozenPos = null;

    private GizmoMovementFreeze() {
    }

    public static void arm() {
        final LocalPlayer player = Minecraft.getInstance().player;
        if (player == null) {
            return;
        }
        if (!frozen) {
            frozenPos = player.position();
            frozen = true;
        }
    }

    public static void release() {
        frozen = false;
        frozenPos = null;
    }

    public static boolean isFrozen() {
        return frozen;
    }

    @SubscribeEvent
    public static void onMovementInput(final MovementInputUpdateEvent event) {
        if (frozen) {
            event.getInput().forwardImpulse = 0.0f;
            event.getInput().leftImpulse = 0.0f;
            event.getInput().jumping = false;
            event.getInput().shiftKeyDown = false;
            event.getInput().up = false;
            event.getInput().down = false;
            event.getInput().left = false;
            event.getInput().right = false;
            return;
        }
        // Smooth native interpolated movement while docked LightEditorScreen is open (replaces jerky
        // direct player.move() in Screen.tick()): feeds the player's actual movement keybinds straight
        // into vanilla LocalPlayer.aiStep()/travel() so xo/yo/zo -> x/y/z interpolation is 100% native.
        // W4: require focused window and no Ctrl modifier (so Ctrl+S/Ctrl+Z never walk the player).
        // Enabled for ALL 3D gizmo/editor screens (LightEditorScreen, LightGizmoScreen, LootGizmoScreen,
        // AnchorConnectorGizmoScreen); active handle drags are already blocked above via `if (frozen)`.
        // The connector gizmo keeps the strict Creative gate explicitly (the screen also self-closes
        // on permission loss in tick(), but movement must never feed for non-Creative players).
        final Minecraft mc = Minecraft.getInstance();
        final boolean allowMove = (mc.screen instanceof com.physmod.lights.client.gui.LightEditorScreen editor && editor.allowsPlayerMovement())
                || mc.screen instanceof com.physmod.lights.client.gui.LightGizmoScreen
                || mc.screen instanceof com.physmod.loot.client.LootGizmoScreen
                || (mc.screen instanceof com.physmod.structure.client.AnchorConnectorGizmoScreen
                        && com.physmod.util.EditorPermissions.canUseEditor(mc.player));
        if (mc.isWindowActive()
                && !net.minecraft.client.gui.screens.Screen.hasControlDown()
                // Axiom editor / free-cam owns the view: never walk the real player behind its back.
                && !com.physmod.compat.axiom.AxiomInputCompat.isExternalCameraActive()
                && allowMove) {
            final long win = mc.getWindow().getWindow();
            final boolean up = isMappingDown(win, mc.options.keyUp);
            final boolean down = isMappingDown(win, mc.options.keyDown);
            final boolean left = isMappingDown(win, mc.options.keyLeft);
            final boolean right = isMappingDown(win, mc.options.keyRight);
            final boolean jump = isMappingDown(win, mc.options.keyJump);
            final boolean shift = isMappingDown(win, mc.options.keyShift);
            event.getInput().up = up;
            event.getInput().down = down;
            event.getInput().left = left;
            event.getInput().right = right;
            event.getInput().jumping = jump;
            event.getInput().shiftKeyDown = shift;
            event.getInput().forwardImpulse = (up ? 1.0f : 0.0f) - (down ? 1.0f : 0.0f);
            event.getInput().leftImpulse = (left ? 1.0f : 0.0f) - (right ? 1.0f : 0.0f);
            if (shift && mc.player != null && !mc.player.getAbilities().flying) {
                event.getInput().forwardImpulse *= 0.3f;
                event.getInput().leftImpulse *= 0.3f;
            }
        }
    }

    private static boolean isMappingDown(final long window, final net.minecraft.client.KeyMapping mapping) {
        final com.mojang.blaze3d.platform.InputConstants.Key key = mapping.getKey();
        final int code = key.getValue();
        if (code < 0) {
            return false;
        }
        if (key.getType() == com.mojang.blaze3d.platform.InputConstants.Type.KEYSYM) {
            return com.mojang.blaze3d.platform.InputConstants.isKeyDown(window, code);
        }
        if (key.getType() == com.mojang.blaze3d.platform.InputConstants.Type.MOUSE) {
            return org.lwjgl.glfw.GLFW.glfwGetMouseButton(window, code) == org.lwjgl.glfw.GLFW.GLFW_PRESS;
        }
        return false;
    }

    @SubscribeEvent
    public static void onClientTick(final TickEvent.ClientTickEvent event) {
        if (event.phase != TickEvent.Phase.END || !frozen) {
            return;
        }
        final Minecraft mc = Minecraft.getInstance();
        final LocalPlayer player = mc.player;
        if (player == null || mc.screen == null) {
            release();
            return;
        }
        // Axiom editor / free-cam opened mid-drag: never pin the player while an external camera
        // owns the view (Axiom drives its own camera; our position pin would fight it every tick).
        if (com.physmod.compat.axiom.AxiomInputCompat.isExternalCameraActive()) {
            release();
            return;
        }
        if (frozenPos != null) {
            player.setDeltaMovement(Vec3.ZERO);
            player.setPos(frozenPos.x, frozenPos.y, frozenPos.z);
            player.xo = frozenPos.x;
            player.yo = frozenPos.y;
            player.zo = frozenPos.z;
        }
    }

    @SubscribeEvent
    public static void onLogout(final ClientPlayerNetworkEvent.LoggingOut event) {
        release();
    }
}
