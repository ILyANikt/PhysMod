package com.physmod.loot.client;

import com.physmod.loot.network.S2COpenLootSpotEditorPacket;
import com.physmod.util.EditorPermissions;
import net.minecraft.client.Minecraft;

/**
 * Client-only entry point invoked from {@link S2COpenLootSpotEditorPacket} to isolate
 * {@link Minecraft} and {@link net.minecraft.client.gui.screens.Screen} references from common/server
 * packet classes.
 */
public final class ClientLootEditorOpener {

    private ClientLootEditorOpener() {
    }

    public static void open(final S2COpenLootSpotEditorPacket pkt) {
        final Minecraft mc = Minecraft.getInstance();
        if (!EditorPermissions.canUseEditor(mc.player) || mc.level == null || pkt == null) {
            return;
        }
        if (pkt.openGizmo()) {
            mc.setScreen(new LootGizmoScreen(pkt));
        } else {
            mc.setScreen(new LootSpotEditorScreen(pkt));
        }
    }
}
