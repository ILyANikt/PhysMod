package com.physmod.structure.client;

import com.physmod.mapgen.network.S2COpenMapgenLibraryPacket;
import com.physmod.util.EditorPermissions;
import net.minecraft.client.Minecraft;

import java.util.List;

/**
 * Client-only entry point invoked from
 * {@link com.physmod.mapgen.network.S2COpenMapgenLibraryPacket} (via {@code DistExecutor}).
 * Strictly enforces Creative-mode access ({@link EditorPermissions#canUseEditor}); the screen is
 * opened on the main thread from the packet's {@code enqueueWork} (deferred setScreen pattern).
 * A refresh while the library GUI is already open updates its rows in place, preserving the
 * player's rotation/mirror selection.
 */
public final class ClientMapgenLibraryOpener {

    private ClientMapgenLibraryOpener() {
    }

    public static void open(final List<S2COpenMapgenLibraryPacket.LibraryEntry> entries,
                            final String activeMapId, final List<String> mapIds) {
        final Minecraft mc = Minecraft.getInstance();
        if (mc.player == null || mc.level == null) {
            return;
        }
        if (!EditorPermissions.canUseEditor(mc.player)) {
            return;
        }
        if (mc.screen instanceof MapgenLibraryScreen library) {
            library.updateEntries(entries);
            library.updateMaps(activeMapId, mapIds);
            return;
        }
        mc.setScreen(new MapgenLibraryScreen(entries, activeMapId, mapIds));
    }
}