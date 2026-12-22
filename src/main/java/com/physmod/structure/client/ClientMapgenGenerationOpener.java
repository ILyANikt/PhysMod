package com.physmod.structure.client;

import com.physmod.mapgen.network.S2COpenMapgenGenerationPacket;
import com.physmod.util.EditorPermissions;
import net.minecraft.client.Minecraft;

/**
 * Client-only entry point invoked from {@link S2COpenMapgenGenerationPacket} (via {@code DistExecutor}).
 * Strictly re-enforces Creative-mode access ({@link EditorPermissions#canUseEditor}); the screen opens
 * on the main thread from the packet's {@code enqueueWork}. A refresh while the generation GUI is already
 * open updates its snapshot in place, preserving the player's drafts (seed text, selected tab/zone,
 * pacing slider position, open value editor).
 */
public final class ClientMapgenGenerationOpener {

    private ClientMapgenGenerationOpener() {
    }

    public static void open(final S2COpenMapgenGenerationPacket snapshot) {
        final Minecraft mc = Minecraft.getInstance();
        if (mc.player == null || mc.level == null) {
            return;
        }
        if (!EditorPermissions.canUseEditor(mc.player)) {
            return;
        }
        if (mc.screen instanceof MapgenGenerationScreen generation) {
            generation.updateSnapshot(snapshot);
            return;
        }
        mc.setScreen(new MapgenGenerationScreen(snapshot));
    }
}
