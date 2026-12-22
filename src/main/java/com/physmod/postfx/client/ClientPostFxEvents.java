package com.physmod.postfx.client;

import com.physmod.PhysMod;
import com.physmod.lights.client.LightShaderCompat;
import com.physmod.util.EditorPermissions;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.minecraft.server.packs.resources.ResourceManager;
import net.minecraft.server.packs.resources.ResourceManagerReloadListener;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.client.event.ClientPlayerNetworkEvent;
import net.minecraftforge.client.event.RegisterClientCommandsEvent;
import net.minecraftforge.client.event.RegisterClientReloadListenersEvent;
import net.minecraftforge.client.event.RenderGuiEvent;
import net.minecraftforge.client.event.RenderLevelStageEvent;
import net.minecraftforge.event.GameShuttingDownEvent;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.eventbus.api.EventPriority;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;

/**
 * Client-only Forge &amp; Mod bus hooks for the PostFX rendering pipeline:
 * <ul>
 *   <li>{@link RenderLevelStageEvent} ({@code EventPriority.LOWEST}) → captures driver-safe
 *       {@code GL_R32F} world depth &amp; camera matrices before first-person hand clears depth
 *       (and before Fabulous transparencyChain overwrites depth).</li>
 *   <li>{@link RenderGuiEvent.Post} ({@code EventPriority.LOWEST}) → executes
 *       {@link PostFxRenderer#renderAboveHud()} strictly after vanilla HUD/hotbar and strictly
 *       before {@code Screen} rendering and ImGui overlays.</li>
 *   <li>{@link RegisterClientCommandsEvent} → registers Creative-only {@code /fmfx},
 *       {@code /fmfx preview on|off}, and {@code /fmfx toggle}.</li>
 *   <li>{@link ClientPlayerNetworkEvent.LoggingOut}, {@link GameShuttingDownEvent}, and
 *       {@link RegisterClientReloadListenersEvent} → clean resource &amp; shader lifecycle.</li>
 * </ul>
 */
@Mod.EventBusSubscriber(modid = PhysMod.MOD_ID, bus = Mod.EventBusSubscriber.Bus.FORGE, value = Dist.CLIENT)
public final class ClientPostFxEvents {

    private ClientPostFxEvents() {
    }

    @SubscribeEvent(priority = EventPriority.LOWEST)
    public static void onRenderLevelStage(final RenderLevelStageEvent event) {
        final RenderLevelStageEvent.Stage expected =
                (Minecraft.useShaderTransparency() && !LightShaderCompat.isShaderPackInUse())
                        ? RenderLevelStageEvent.Stage.AFTER_WEATHER
                        : RenderLevelStageEvent.Stage.AFTER_LEVEL;
        if (event.getStage() != expected) {
            return;
        }
        PostFxRenderer.captureWorldDepth(event.getCamera(), event.getProjectionMatrix());
    }

    @SubscribeEvent(priority = EventPriority.LOWEST)
    public static void onRenderGuiPost(final RenderGuiEvent.Post event) {
        PostFxRenderer.renderAboveHud();
    }

    @SubscribeEvent
    public static void onRegisterClientCommands(final RegisterClientCommandsEvent event) {
        event.getDispatcher().register(Commands.literal("fmfx")
                .executes(ctx -> {
                    final Minecraft mc = Minecraft.getInstance();
                    if (!EditorPermissions.canUseEditor(mc.player)) {
                        return 0;
                    }
                    ClientPostFxOpener.openPresetEditor(null);
                    return 1;
                })
                .then(Commands.literal("preview")
                        .then(Commands.literal("on").executes(ctx -> setCreativeMute(false)))
                        .then(Commands.literal("off").executes(ctx -> setCreativeMute(true))))
                .then(Commands.literal("astro")
                        .then(Commands.literal("default")
                                .then(Commands.literal("on").executes(ctx -> setDefaultAstro(true)))
                                .then(Commands.literal("off").executes(ctx -> setDefaultAstro(false)))))
                .then(Commands.literal("toggle").executes(ctx ->
                        setCreativeMute(!ClientPostFxManager.isLocalCreativeMuted()))));
    }

    private static int setDefaultAstro(final boolean enabled) {
        ClientPostFxManager.setDefaultAstroEnabled(enabled);
        final Minecraft mc = Minecraft.getInstance();
        if (mc.player != null) {
            mc.player.displayClientMessage(
                    Component.translatable(enabled
                            ? "command.frontmine.fmfx.astro_default.on"
                            : "command.frontmine.fmfx.astro_default.off"),
                    false
            );
        }
        return 1;
    }

    private static int setCreativeMute(final boolean muted) {
        final Minecraft mc = Minecraft.getInstance();
        if (!EditorPermissions.canUseEditor(mc.player)) {
            return 0;
        }
        ClientPostFxManager.setLocalCreativeMuted(muted);
        if (mc.player != null) {
            mc.player.displayClientMessage(
                    Component.literal("[FrontMine PostFX] ")
                            .withStyle(ChatFormatting.LIGHT_PURPLE)
                            .append(Component.literal(muted ? "Preview muted (clean editor colors)" : "Preview active")
                                    .withStyle(muted ? ChatFormatting.YELLOW : ChatFormatting.GREEN)),
                    false
            );
        }
        return 1;
    }

    @SubscribeEvent
    public static void onClientLogout(final ClientPlayerNetworkEvent.LoggingOut event) {
        PostFxRenderer.onLogout();
    }

    @SubscribeEvent
    public static void onGameShuttingDown(final GameShuttingDownEvent event) {
        PostFxRenderer.shutdown();
    }

    @Mod.EventBusSubscriber(modid = PhysMod.MOD_ID, bus = Mod.EventBusSubscriber.Bus.MOD, value = Dist.CLIENT)
    public static final class ModBusEvents {

        private ModBusEvents() {
        }

        @SubscribeEvent
        public static void onRegisterReloadListeners(final RegisterClientReloadListenersEvent event) {
            event.registerReloadListener((ResourceManagerReloadListener) (final ResourceManager manager) ->
                    PostFxRenderer.requestReload());
        }
    }
}
