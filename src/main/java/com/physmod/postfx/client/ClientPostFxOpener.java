package com.physmod.postfx.client;

import com.physmod.PhysMod;
import com.physmod.postfx.client.gui.PostFxEditorScreen;
import com.physmod.postfx.client.gui.VisualFieldScreen;
import com.physmod.postfx.model.VisualFieldConfig;
import com.physmod.util.EditorPermissions;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.core.BlockPos;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.client.event.ClientPlayerNetworkEvent;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;
import org.jetbrains.annotations.Nullable;

/**
 * Client-only entry point for opening PostFX Creative-only editors:
 * <ul>
 *   <li>{@link #openVisualField(BlockPos, VisualFieldConfig, int)} — invoked by
 *       {@link com.physmod.postfx.network.S2COpenVisualFieldPacket} when RMB-clicking
 *       {@code frontmine:visual_field}.</li>
 *   <li>{@link #openPresetEditor(String)} — invoked by {@code /fmfx}; defers opening
 *       {@link PostFxEditorScreen} to {@link TickEvent.ClientTickEvent} ({@code Phase.END}) so
 *       closing {@code ChatScreen} does not immediately dismiss the editor.</li>
 *   <li>{@link #openPresetEditorNow(String, Screen)} — synchronous open from an already-open
 *       screen (e.g. {@link VisualFieldScreen}'s {@code Edit...} button) with optional return
 *       screen restoration.</li>
 * </ul>
 */
@Mod.EventBusSubscriber(modid = PhysMod.MOD_ID, value = Dist.CLIENT, bus = Mod.EventBusSubscriber.Bus.FORGE)
public final class ClientPostFxOpener {

    private static boolean pendingPresetEditorOpen = false;
    @Nullable
    private static String pendingPresetId = null;

    private ClientPostFxOpener() {
    }

    /** Opens {@link VisualFieldScreen} on the client render thread if the local player is in Creative mode. */
    public static void openVisualField(final BlockPos pos, final VisualFieldConfig config, final int zoneCount) {
        final Minecraft mc = Minecraft.getInstance();
        if (mc.player == null || mc.level == null || !EditorPermissions.canUseEditor(mc.player)) {
            return;
        }
        mc.setScreen(new VisualFieldScreen(pos, config, zoneCount));
    }

    /**
     * Schedules {@link PostFxEditorScreen} to open on the next {@code ClientTickEvent.END}.
     * Safe to invoke from client chat commands ({@code /fmfx}) while {@code ChatScreen} is closing.
     */
    public static void openPresetEditor(@Nullable final String initialPresetId) {
        final Minecraft mc = Minecraft.getInstance();
        if (mc.player == null || mc.level == null || !EditorPermissions.canUseEditor(mc.player)) {
            return;
        }
        pendingPresetId = initialPresetId;
        pendingPresetEditorOpen = true;
    }

    /** Opens {@link PostFxEditorScreen} immediately (for transitions from another editor screen). */
    public static void openPresetEditorNow(@Nullable final String initialPresetId, @Nullable final Screen returnScreen) {
        final Minecraft mc = Minecraft.getInstance();
        if (mc.player == null || mc.level == null || !EditorPermissions.canUseEditor(mc.player)) {
            return;
        }
        mc.setScreen(new PostFxEditorScreen(initialPresetId, returnScreen));
    }

    @SubscribeEvent
    public static void onClientTick(final TickEvent.ClientTickEvent event) {
        if (event.phase != TickEvent.Phase.END || !pendingPresetEditorOpen) {
            return;
        }
        pendingPresetEditorOpen = false;
        final String targetId = pendingPresetId;
        pendingPresetId = null;
        final Minecraft mc = Minecraft.getInstance();
        if (mc.player != null && mc.level != null && EditorPermissions.canUseEditor(mc.player)) {
            mc.setScreen(new PostFxEditorScreen(targetId, null));
        }
    }

    @SubscribeEvent
    public static void onClientLogout(final ClientPlayerNetworkEvent.LoggingOut event) {
        pendingPresetEditorOpen = false;
        pendingPresetId = null;
        ClientPostFxManager.clearPreviewOverride();
    }
}
