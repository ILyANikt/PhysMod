package com.physmod.lights.client;

import com.physmod.PhysMod;
import com.physmod.lights.client.gui.ClientLightEditorOpener;
import com.physmod.lights.client.gui.LightClipboard;
import com.physmod.lights.client.gui.LightHistoryManager;
import com.physmod.lights.model.LightAnchorType;
import com.physmod.lights.model.LightData;
import com.physmod.lights.model.LightShape;
import com.physmod.lights.network.C2SLightEditPacket;
import com.physmod.lights.network.C2SToggleOwnFlashlightPacket;
import com.physmod.lights.network.LightNetwork;
import com.physmod.physics.VsBridge;
import com.physmod.registry.ModItems;
import com.physmod.util.EditorPermissions;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.commands.Commands;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.server.packs.resources.ResourceManager;
import net.minecraft.server.packs.resources.ResourceManagerReloadListener;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.client.event.ClientPlayerNetworkEvent;
import net.minecraftforge.client.event.InputEvent;
import net.minecraftforge.client.event.RegisterClientCommandsEvent;
import net.minecraftforge.client.event.RegisterClientReloadListenersEvent;
import net.minecraftforge.client.event.RenderLevelStageEvent;
import net.minecraftforge.event.GameShuttingDownEvent;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.event.level.ChunkEvent;
import net.minecraftforge.eventbus.api.EventPriority;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.ModList;
import org.jetbrains.annotations.Nullable;
import org.joml.Vector3d;
import org.lwjgl.opengl.GL11;
import org.valkyrienskies.core.api.ships.ClientShip;
import org.valkyrienskies.core.api.ships.Ship;

/**
 * Client-only Forge &amp; Mod bus hooks for the custom deferred lighting pipeline:
 * <ul>
 *   <li>{@link TickEvent.ClientTickEvent} (END) → shader warmup, light fade tick, rebindable
 *       {@link ClientLightSetup#KEY_LIGHT_EDITOR} keybind &amp; deferred {@code /fmlight} open
 *       (strictly Creative-mode only).</li>
 *   <li>{@link InputEvent.InteractionKeyMappingTriggered} → Creative-only {@link ModItems#LIGHT_EDITOR}
 *       wand right-click (open on aimed light) &amp; Shift+right-click on block (spawn + open).</li>
 *   <li>{@link ChunkEvent.Load} → invalidates overlapping 3D occlusion grids.</li>
 *   <li>{@link ClientPlayerNetworkEvent.LoggingOut} &amp; {@link GameShuttingDownEvent} → releases state,
 *       clipboard, undo stack, and GL resources.</li>
 *   <li>{@link RegisterClientReloadListenersEvent} → schedules shader reload/warmup on F3+T.</li>
 * </ul>
 */
@Mod.EventBusSubscriber(modid = PhysMod.MOD_ID, bus = Mod.EventBusSubscriber.Bus.FORGE, value = Dist.CLIENT)
public final class ClientLightEvents {

    /** Deferred open flag for {@code /fmlight} (avoids ChatScreen closing the screen synchronously). */
    private static boolean pendingEditorOpen = false;
    private static String pendingFocusId = "";

    private ClientLightEvents() {
    }

    @SubscribeEvent
    public static void onRegisterClientCommands(final RegisterClientCommandsEvent event) {
        event.getDispatcher().register(Commands.literal("fmlight")
                .executes(ctx -> {
                    final Minecraft mc = Minecraft.getInstance();
                    if (EditorPermissions.canUseEditor(mc.player)) {
                        pendingFocusId = "";
                        pendingEditorOpen = true;
                        return 1;
                    }
                    return 0;
                })
                .then(Commands.literal("status").executes(ctx -> {
                    // Client-side diagnostic: explains WHY deferred shader light may be inactive on
                    // this client (config toggle / quality / GLSL compile failure / Oculus pack / GL caps).
                    final var src = ctx.getSource();
                    src.sendSystemMessage(Component.literal("[FrontMine Light Diagnostics]"));
                    src.sendSystemMessage(Component.literal("lightsEnabled(config)=" + com.physmod.config.PhysModClientConfig.isLightsEnabled()
                            + " quality=" + LightRenderer.quality()
                            + " shaderFailed=" + LightRenderer.shaderFailed()));
                    src.sendSystemMessage(Component.literal("oculusPackInUse=" + LightShaderCompat.isShaderPackInUse()
                            + " shadowPass=" + LightShaderCompat.isRenderingShadowPass()
                            + " fabulous=" + Minecraft.useShaderTransparency()));
                    src.sendSystemMessage(Component.literal("GL_RENDERER=" + GL11.glGetString(GL11.GL_RENDERER)
                            + " GL_VERSION=" + GL11.glGetString(GL11.GL_VERSION)));
                    src.sendSystemMessage(Component.literal("mods: oculus=" + ModList.get().isLoaded("oculus")
                            + " iris=" + ModList.get().isLoaded("iris")
                            + " embeddium=" + ModList.get().isLoaded("embeddium")
                            + " sodium=" + ModList.get().isLoaded("sodium")
                            + " DH=" + ModList.get().isLoaded("distanthorizons")));
                    src.sendSystemMessage(Component.literal("darknessFloor=" + LightRenderer.getActiveDarknessFloor()
                            + " lastCollected=" + LightRenderer.lastCollected
                            + " lastDrawn=" + LightRenderer.lastDrawn
                            + " lastHazy=" + LightRenderer.lastHazy));
                    src.sendSystemMessage(Component.literal("postFxShaderFailed=" + com.physmod.postfx.client.PostFxRenderer.shaderFailed()));
                    return 1;
                })));
    }

    @SubscribeEvent
    public static void onInteraction(final InputEvent.InteractionKeyMappingTriggered event) {
        if (!event.isUseItem() || event.getHand() != InteractionHand.MAIN_HAND) {
            return;
        }
        final Minecraft mc = Minecraft.getInstance();
        final LocalPlayer player = mc.player;
        final ClientLevel level = mc.level;
        if (player == null || level == null || mc.screen != null) {
            return;
        }
        if (!player.getMainHandItem().is(ModItems.LIGHT_EDITOR.get())) {
            return;
        }
        // Strictly Creative-only: ignore in Survival/Adventure/Spectator
        if (!EditorPermissions.canUseEditor(player)) {
            return;
        }

        event.setCanceled(true);
        event.setSwingHand(true);

        if (player.isShiftKeyDown()) {
            // Shift + RMB: create a new light at the aimed block (or 3 blocks ahead) & open editor
            final String newId = createLightFromWand(level, player, mc.hitResult);
            ClientLightEditorOpener.open(newId);
            return;
        }

        // Plain RMB: open editor focused on the light closest to crosshair ray (if any)
        final String aimed = findAimedLightId(level, player);
        ClientLightEditorOpener.open(aimed != null ? aimed : "");
    }

    private static String createLightFromWand(
            final ClientLevel level,
            final LocalPlayer player,
            @Nullable final HitResult hit
    ) {
        Vec3 pos;
        BlockPos blockPos = null;
        if (hit instanceof BlockHitResult bhr && hit.getType() == HitResult.Type.BLOCK) {
            blockPos = bhr.getBlockPos();
            pos = bhr.getLocation().add(
                    bhr.getDirection().getStepX() * 0.25d,
                    bhr.getDirection().getStepY() * 0.25d,
                    bhr.getDirection().getStepZ() * 0.25d
            );
        } else {
            pos = player.getEyePosition(1.0f).add(player.getViewVector(1.0f).scale(3.0d));
        }

        final String dim = level.dimension().location().toString();
        String id = null;
        for (int n = 1; n <= 9999; n++) {
            final String cand = "light_" + n;
            if (ClientLightManager.getLight(cand) == null) {
                id = cand;
                break;
            }
        }
        if (id == null) {
            return ""; // S14: id space exhausted — do not overwrite
        }

        final LightData.Builder b = LightData.builder(id, dim)
                .applyShapePreset(LightShape.SPHERE)
                .pos(pos.x, pos.y, pos.z)
                .yaw(player.getYRot())
                .pitch(player.getXRot());

        // Auto-attach to VS2 ship if placed on a ship block
        if (blockPos != null) {
            final Ship ship = VsBridge.getShipAt(level, blockPos).orElse(null);
            if (ship instanceof ClientShip cs) {
                final Vector3d local = new Vector3d();
                cs.getRenderTransform().getWorldToShip().transformPosition(pos.x, pos.y, pos.z, local);
                if (local.isFinite()) {
                    b.anchorType(LightAnchorType.VS_SHIP)
                            .shipId(cs.getId())
                            .pos(local.x, local.y, local.z);
                }
            }
        }

        final LightData created = b.build();
        LightNetwork.sendToServer(new C2SLightEditPacket(C2SLightEditPacket.ACTION_UPSERT, created, created.id()));
        ClientLightManager.onUpsert(created);
        LightHistoryManager.record(LightHistoryManager.ActionType.CREATE, created.id(), null, created);
        return created.id();
    }

    @Nullable
    private static String findAimedLightId(final ClientLevel level, final LocalPlayer player) {
        final Vec3 eye = player.getEyePosition(1.0f);
        final Vec3 look = player.getViewVector(1.0f).normalize();
        String bestId = null;
        double bestScore = Double.MAX_VALUE;
        for (final LightData l : ClientLightManager.allLights()) {
            final Vec3 pos = ClientLightManager.resolveWorldPos(level, l, 1.0f);
            final Vec3 to = pos.subtract(eye);
            final double along = to.dot(look);
            if (along < 0.2d || along > 48.0d) {
                continue;
            }
            final double perpSq = to.lengthSqr() - along * along;
            final double hitRadius = Math.max(0.45d, along * 0.045d);
            if (perpSq <= hitRadius * hitRadius && along < bestScore) {
                bestScore = along;
                bestId = l.id();
            }
        }
        return bestId;
    }

    @SubscribeEvent
    public static void onClientTick(final TickEvent.ClientTickEvent event) {
        if (event.phase != TickEvent.Phase.END) {
            return;
        }
        LightRenderer.warmupIfNeeded();
        ClientLightManager.tick();

        final Minecraft mc = Minecraft.getInstance();
        if (pendingEditorOpen) {
            pendingEditorOpen = false;
            final String focus = pendingFocusId;
            pendingFocusId = "";
            if (EditorPermissions.canUseEditor(mc.player) && mc.level != null) {
                ClientLightEditorOpener.open(focus);
            }
            return;
        }
        while (ClientLightSetup.KEY_LIGHT_EDITOR.consumeClick()) {
            if (mc.screen == null && EditorPermissions.canUseEditor(mc.player) && mc.level != null) {
                ClientLightEditorOpener.open("");
            }
        }
        while (ClientLightSetup.TOGGLE_FLASHLIGHT.consumeClick()) {
            if (mc.screen == null && mc.player != null && mc.level != null) {
                LightNetwork.sendToServer(new C2SToggleOwnFlashlightPacket());
            }
        }
    }

    @SubscribeEvent(priority = EventPriority.LOWEST)
    public static void onRenderLevelStage(final RenderLevelStageEvent event) {
        if (event.getStage() != RenderLevelStageEvent.Stage.AFTER_WEATHER) {
            return;
        }
        if (Minecraft.useShaderTransparency() && !LightShaderCompat.isRenderingShadowPass()) {
            LightRenderer.captureFabulousWorldDepth();
        }
    }

    @SubscribeEvent
    public static void onChunkLoad(final ChunkEvent.Load event) {
        if (event.getLevel() instanceof ClientLevel) {
            OcclusionGrids.chunkLoaded(event.getChunk().getPos().x, event.getChunk().getPos().z);
        }
    }

    @SubscribeEvent
    public static void onClientLogout(final ClientPlayerNetworkEvent.LoggingOut event) {
        pendingEditorOpen = false;
        pendingFocusId = "";
        LightClipboard.clear();
        LightHistoryManager.clearSessionStacks();
        com.physmod.lights.client.gui.LightEditorScreen.clearLastSelected();
        ClientLightManager.clear();
        OcclusionGrids.clear();
        LightRenderer.resetFrameState();
    }

    @SubscribeEvent
    public static void onGameShuttingDown(final GameShuttingDownEvent event) {
        ClientLightManager.clear();
        LightRenderer.shutdown();
    }

    @Mod.EventBusSubscriber(modid = PhysMod.MOD_ID, bus = Mod.EventBusSubscriber.Bus.MOD, value = Dist.CLIENT)
    public static final class ModBusEvents {

        private ModBusEvents() {
        }

        @SubscribeEvent
        public static void onRegisterReloadListeners(final RegisterClientReloadListenersEvent event) {
            event.registerReloadListener((ResourceManagerReloadListener) (final ResourceManager manager) ->
                    LightRenderer.requestShaderReload());
        }
    }
}
