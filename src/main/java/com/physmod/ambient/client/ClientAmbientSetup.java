package com.physmod.ambient.client;

import com.physmod.PhysMod;
import com.physmod.ambient.menu.SoundPlayerScreen;
import com.physmod.registry.ModMenuTypes;
import net.minecraft.client.gui.screens.MenuScreens;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.event.lifecycle.FMLClientSetupEvent;

/**
 * Client-only menu/screen registration for Custom Ambient (Forge 1.20.1: {@link MenuScreens#register}
 * inside {@link FMLClientSetupEvent}, enqueued onto the main thread).
 */
@Mod.EventBusSubscriber(modid = PhysMod.MOD_ID, bus = Mod.EventBusSubscriber.Bus.MOD, value = Dist.CLIENT)
public final class ClientAmbientSetup {

    private ClientAmbientSetup() {
    }

    @SubscribeEvent
    public static void onClientSetup(final FMLClientSetupEvent event) {
        event.enqueueWork(() -> {
            MenuScreens.register(ModMenuTypes.SOUND_PLAYER.get(), SoundPlayerScreen::new);
            // Round 4 fix D: loud-fail at startup when the jar lacks the embedded audio codecs
            // (thin-jar deploy) instead of silently failing at decode time later.
            ClientSoundEngine.checkCodecs();
        });
    }
}