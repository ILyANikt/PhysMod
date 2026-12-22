package com.physmod.lights.client.gui;

import com.physmod.util.EditorPermissions;
import net.minecraft.client.Minecraft;
import org.jetbrains.annotations.Nullable;

/**
 * Client-only entry point invoked from {@link com.physmod.lights.network.S2COpenLightEditorPacket},
 * {@code /fmlight}, the rebindable {@code J} keybind, and {@code LightEditorItem}.
 * Strictly enforces Creative-mode access ({@link EditorPermissions#canUseEditor}).
 */
public final class ClientLightEditorOpener {

    private ClientLightEditorOpener() {
    }

    public static void open(@Nullable final String focusLightId) {
        final Minecraft mc = Minecraft.getInstance();
        if (mc.player == null || mc.level == null) {
            return;
        }
        if (!EditorPermissions.canUseEditor(mc.player)) {
            return;
        }
        mc.setScreen(new LightEditorScreen(focusLightId == null ? "" : focusLightId));
    }
}
