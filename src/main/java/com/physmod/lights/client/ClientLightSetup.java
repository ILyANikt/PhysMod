package com.physmod.lights.client;

import com.mojang.blaze3d.platform.InputConstants;
import com.physmod.PhysMod;
import com.physmod.registry.ModItems;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.renderer.item.ClampedItemPropertyFunction;
import net.minecraft.client.renderer.item.ItemProperties;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.client.event.RegisterKeyMappingsEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.event.lifecycle.FMLClientSetupEvent;
import org.lwjgl.glfw.GLFW;

/**
 * Client-only Mod-bus setup for Custom Lights: registers the {@code J} keybind
 * ({@code key.frontmine.light_editor}) that opens {@link com.physmod.lights.client.gui.LightEditorScreen},
 * the {@code K} keybind ({@code key.frontmine.toggle_flashlight}) for Survival/Creative
 * player-toggleable flashlights, and the {@code frontmine:lit} item model property predicate for
 * {@link ModItems#FLASHLIGHT}.
 */
@Mod.EventBusSubscriber(modid = PhysMod.MOD_ID, bus = Mod.EventBusSubscriber.Bus.MOD, value = Dist.CLIENT)
public final class ClientLightSetup {

    public static final KeyMapping KEY_LIGHT_EDITOR = new KeyMapping(
            "key.frontmine.light_editor",
            InputConstants.Type.KEYSYM,
            GLFW.GLFW_KEY_J,
            "key.categories.frontmine"
    );

    public static final KeyMapping TOGGLE_FLASHLIGHT = new KeyMapping(
            "key.frontmine.toggle_flashlight",
            InputConstants.Type.KEYSYM,
            GLFW.GLFW_KEY_K,
            "key.categories.frontmine"
    );

    private ClientLightSetup() {
    }

    @SubscribeEvent
    public static void onRegisterKeyMappings(final RegisterKeyMappingsEvent event) {
        event.register(KEY_LIGHT_EDITOR);
        event.register(TOGGLE_FLASHLIGHT);
    }

    @SubscribeEvent
    public static void onClientSetup(final FMLClientSetupEvent event) {
        event.enqueueWork(() -> {
            final ClampedItemPropertyFunction litPredicate = (stack, level, entity, seed) ->
                    (ClientFlashlightLights.isPreviewing(entity, stack)
                            || ClientFlashlightLights.isEffectivelyLit(entity, stack))
                            ? 1.0F : 0.0F;
            ItemProperties.register(ModItems.FLASHLIGHT.get(), PhysMod.id("lit"), litPredicate);
            ItemProperties.register(ModItems.IR_FLASHLIGHT.get(), PhysMod.id("lit"), litPredicate);
        });
    }
}
