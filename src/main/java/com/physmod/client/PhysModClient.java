package com.physmod.client;

import com.physmod.PhysMod;
import com.physmod.client.gui.ServerConfigScreen;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.client.ConfigScreenHandler;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.ModLoadingContext;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.event.lifecycle.FMLClientSetupEvent;

/**
 * Physical client entrypoint. All client-only rendering, HUD overlays, keybindings,
 * and model layer registrations must live under {@code com.physmod.client}.
 */
@Mod.EventBusSubscriber(modid = PhysMod.MOD_ID, bus = Mod.EventBusSubscriber.Bus.MOD, value = Dist.CLIENT)
public final class PhysModClient {
    private PhysModClient() {
    }

    @SubscribeEvent
    public static void onClientSetup(final FMLClientSetupEvent event) {
        event.enqueueWork(() -> {
            // Round 7: Mods → FrontMine → Config opens the in-game SERVER-config editor. The factory
            // receives the parent screen so Done returns to the Mods list. (The /fmconfig client
            // command uses a deferred tick opener instead — see ClientConfigScreenOpener.)
            ModLoadingContext.get().registerExtensionPoint(ConfigScreenHandler.ConfigScreenFactory.class,
                    () -> new ConfigScreenHandler.ConfigScreenFactory((mc, parent) -> new ServerConfigScreen(parent)));
            // B2/B4 (batch-2): native elevator — controller call GUI + cabin platform renderer.
            net.minecraft.client.gui.screens.MenuScreens.register(
                    com.physmod.elevator.ElevatorRegistry.CONTROLLER_MENU.get(),
                    com.physmod.elevator.client.ElevatorControllerScreen::new);
            net.minecraft.client.renderer.entity.EntityRenderers.register(
                    com.physmod.elevator.ElevatorRegistry.CABIN_ENTITY.get(),
                    com.physmod.elevator.client.ElevatorCabinRenderer::new);
            PhysMod.LOGGER.info("FrontMine client setup complete.");
        });
    }
}
