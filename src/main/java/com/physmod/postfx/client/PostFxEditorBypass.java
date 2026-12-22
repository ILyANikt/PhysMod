package com.physmod.postfx.client;

import com.physmod.util.EditorPermissions;
import net.minecraft.client.Minecraft;
import org.jetbrains.annotations.Nullable;

import java.util.Set;

/**
 * Unified client-side gate pausing all PostFX rendering whenever accurate un-tinted color
 * transmission is required:
 * <ul>
 *   <li>No active world / player (title screen, loading overlay)</li>
 *   <li>Axiom EditorUI or ContextMenu ({@link AxiomBridge})</li>
 *   <li>DecorMod EditorSession ({@link DecorModBridge})</li>
 *   <li>Any FrontMine editor screen (Lights, Loot, Sound Player, Server Config, Visual Field)</li>
 *   <li>{@code PostFxEditorScreen} when its live-preview toggle is OFF</li>
 *   <li>Local Creative builder mute toggle ({@code /fmfx preview off})</li>
 * </ul>
 */
public final class PostFxEditorBypass {

    private static final String POSTFX_EDITOR_SCREEN = "com.physmod.postfx.client.gui.PostFxEditorScreen";

    private static final Set<String> FRONTMINE_EDITOR_SCREENS = Set.of(
            "com.physmod.lights.client.gui.LightEditorScreen",
            "com.physmod.lights.client.gui.LightGizmoScreen",
            "com.physmod.loot.client.LootSpotEditorScreen",
            "com.physmod.loot.client.LootGizmoScreen",
            "com.physmod.loot.client.LootSpotPickerScreen",
            "com.physmod.ambient.menu.SoundPlayerScreen",
            "com.physmod.client.gui.ServerConfigScreen",
            "com.physmod.postfx.client.gui.VisualFieldScreen"
    );

    private PostFxEditorBypass() {
    }

    /** Returns {@code true} if PostFX passes must be skipped this frame to preserve clean colors. */
    public static boolean shouldBypassPostFx(@Nullable final Minecraft mc) {
        if (mc == null || mc.level == null || mc.player == null || mc.getOverlay() != null) {
            return true;
        }
        if (AxiomBridge.isAxiomUiOpen()) {
            return true;
        }
        if (DecorModBridge.isDecorEditorOpen()) {
            return true;
        }
        if (mc.screen != null) {
            final String screenClass = mc.screen.getClass().getName();
            if (POSTFX_EDITOR_SCREEN.equals(screenClass)) {
                // Inside PostFxEditorScreen, live preview runs iff preview override is active.
                return ClientPostFxManager.getPreviewOverride() == null;
            }
            if (FRONTMINE_EDITOR_SCREENS.contains(screenClass)) {
                return true;
            }
        }
        return ClientPostFxManager.isLocalCreativeMuted() && EditorPermissions.canUseEditor(mc.player);
    }
}
