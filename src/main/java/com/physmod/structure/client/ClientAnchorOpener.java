package com.physmod.structure.client;

import com.physmod.structure.AnchorRole;
import com.physmod.structure.StructureAnchorBlockEntity;
import com.physmod.util.EditorPermissions;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.world.phys.AABB;

import java.util.List;

/**
 * Client-only entry point invoked from
 * {@link com.physmod.structure.network.S2COpenAnchorEditorPacket} (via {@code DistExecutor}).
 * Strictly enforces Creative-mode access ({@link EditorPermissions#canUseEditor}); the screen is
 * opened on the main thread from the packet's {@code enqueueWork} (deferred setScreen pattern).
 */
public final class ClientAnchorOpener {

    private ClientAnchorOpener() {
    }

    public static void open(final BlockPos pos, final int roleId, final List<AABB> boundsBoxes,
                            final List<StructureAnchorBlockEntity.Connector> connectors,
                            final String landmarkName, final String zoneGroup, final String templateRole,
                            final boolean landmarkRegistered, final String registeredLandmarkName,
                            final String activeMapId, final int savedFacing) {
        final Minecraft mc = Minecraft.getInstance();
        if (mc.player == null || mc.level == null) {
            return;
        }
        if (!EditorPermissions.canUseEditor(mc.player)) {
            return;
        }
        mc.setScreen(new AnchorEditorScreen(pos, AnchorRole.byId(roleId), boundsBoxes, connectors,
                landmarkName, zoneGroup, com.physmod.mapgen.model.TemplateRole.byName(templateRole),
                landmarkRegistered, registeredLandmarkName, activeMapId, savedFacing));
    }

    /**
     * Live landmark-registration status update (after a Register attempt). Only touches an OPEN
     * editor for the SAME anchor — never opens or replaces a screen.
     */
    public static void updateLandmarkStatus(final BlockPos pos, final boolean registered, final String landmarkName) {
        final Minecraft mc = Minecraft.getInstance();
        if (mc.screen instanceof AnchorEditorScreen editor && editor.anchorPos().equals(pos)) {
            editor.setLandmarkStatus(registered, landmarkName);
        }
    }
}