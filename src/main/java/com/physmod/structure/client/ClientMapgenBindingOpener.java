package com.physmod.structure.client;

import com.physmod.mapgen.network.S2COpenMapgenBindingPacket.KindEntry;
import com.physmod.util.EditorPermissions;
import net.minecraft.client.Minecraft;

import java.util.List;

/**
 * Client-only entry point invoked from
 * {@link com.physmod.mapgen.network.S2COpenMapgenBindingPacket} (via {@code DistExecutor}).
 * Strictly enforces Creative-mode access ({@link EditorPermissions#canUseEditor}); the screen is
 * opened on the main thread from the packet's {@code enqueueWork} (deferred setScreen pattern).
 * A snapshot for the already-open template updates the binding screen in place.
 */
public final class ClientMapgenBindingOpener {

    private ClientMapgenBindingOpener() {
    }

    public static void open(final String templateId, final List<KindEntry> kinds) {
        final Minecraft mc = Minecraft.getInstance();
        if (mc.player == null || mc.level == null) {
            return;
        }
        if (!EditorPermissions.canUseEditor(mc.player)) {
            return;
        }
        if (mc.screen instanceof MapgenBindingScreen binding && binding.templateId().equals(templateId)) {
            binding.updateKinds(kinds);
            return;
        }
        mc.setScreen(new MapgenBindingScreen(templateId, kinds));
    }
}
