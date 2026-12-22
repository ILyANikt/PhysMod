package com.physmod.chemlight.client;

import com.physmod.PhysMod;
import com.physmod.chemlight.ChemlightItem;
import com.physmod.nvg.client.ClientNvgManager;
import com.physmod.registry.ModEntities;
import com.physmod.registry.ModItems;
import net.minecraft.client.renderer.item.ItemProperties;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.util.Mth;
import net.minecraft.world.item.Item;
import net.minecraft.world.level.ItemLike;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.client.event.EntityRenderersEvent;
import net.minecraftforge.client.event.RegisterColorHandlersEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.event.lifecycle.FMLClientSetupEvent;
import net.minecraftforge.registries.RegistryObject;

/**
 * Client-only Mod-bus setup for Throwable Chemlights:
 * <ul>
 *   <li>Registers {@link ChemlightEntityRenderer} for {@link ModEntities#CHEMLIGHT}.</li>
 *   <li>Registers the {@code frontmine:state} item model predicate ({@code 0.0}=unlit, {@code 0.5}=activated,
 *       {@code 1.0}=spent) for all 16 {@link ModItems#CHEMLIGHTS}.</li>
 *   <li>Registers the {@link RegisterColorHandlersEvent.Item} tint handler ({@code tintIndex == 0})
 *       with full neon tint when activated ({@code 1.0x}), dimmed when unlit ({@code 0.72x}), and
 *       dead/dark when spent ({@code 0.38x}).</li>
 * </ul>
 */
@Mod.EventBusSubscriber(modid = PhysMod.MOD_ID, value = Dist.CLIENT, bus = Mod.EventBusSubscriber.Bus.MOD)
public final class ClientChemlightSetup {

    private static final float UNLIT_TINT_SCALE = 0.72f;
    private static final float SPENT_TINT_SCALE = 0.38f;

    /** Tactical charcoal tints for {@code frontmine:ir_chemlight} (stealthy to naked eye, glowing under NVG/IR). */
    private static final int IR_UNLIT_TINT = 0x222026;
    private static final int IR_LIT_NAKED_TINT = 0x2E141C;
    private static final int IR_LIT_NVG_TINT = 0xD9FFE6; // (0.85, 1.0, 0.90)
    private static final int IR_SPENT_TINT = 0x18161A;

    private ClientChemlightSetup() {
    }

    @SubscribeEvent
    public static void onClientSetup(final FMLClientSetupEvent event) {
        event.enqueueWork(() -> {
            final ResourceLocation stateProp = PhysMod.id("state");
            for (final RegistryObject<Item> regObj : ModItems.CHEMLIGHTS) {
                ItemProperties.register(
                        regObj.get(),
                        stateProp,
                        (stack, level, entity, seed) -> {
                            if (ChemlightItem.isSpent(stack)) {
                                return 1.0f;
                            }
                            if (ChemlightItem.isActivated(stack)) {
                                return 0.5f;
                            }
                            return 0.0f;
                        }
                );
            }
            // Dedicated frontmine:lit predicate for frontmine:ir_chemlight (ir_chemlight.json override)
            ItemProperties.register(
                    ModItems.IR_CHEMLIGHT.get(),
                    PhysMod.id("lit"),
                    (stack, level, entity, seed) -> ChemlightItem.isActivated(stack) ? 1.0f : 0.0f
            );
        });
    }

    @SubscribeEvent
    public static void onRegisterRenderers(final EntityRenderersEvent.RegisterRenderers event) {
        event.registerEntityRenderer(ModEntities.CHEMLIGHT.get(), ChemlightEntityRenderer::new);
    }

    @SubscribeEvent
    public static void onRegisterItemColors(final RegisterColorHandlersEvent.Item event) {
        final int count = ModItems.CHEMLIGHTS.size();
        final ItemLike[] items = new ItemLike[count];
        for (int i = 0; i < count; i++) {
            items[i] = ModItems.CHEMLIGHTS.get(i).get();
        }
        event.register((stack, tintIndex) -> {
            if (tintIndex == 0 && stack.getItem() instanceof ChemlightItem chemlight) {
                if (chemlight.isInfrared()) {
                    if (ChemlightItem.isActivated(stack)) {
                        return ClientNvgManager.isIrVisionActive() ? IR_LIT_NVG_TINT : IR_LIT_NAKED_TINT;
                    }
                    if (ChemlightItem.isSpent(stack)) {
                        return IR_SPENT_TINT;
                    }
                    return IR_UNLIT_TINT;
                }
                final int baseRgb = chemlight.getVariant().rgb();
                if (ChemlightItem.isActivated(stack)) {
                    return baseRgb;
                }
                if (ChemlightItem.isSpent(stack)) {
                    return scaleRgb(baseRgb, SPENT_TINT_SCALE);
                }
                return scaleRgb(baseRgb, UNLIT_TINT_SCALE);
            }
            return 0xFFFFFF;
        }, items);
    }

    private static int scaleRgb(final int rgb, final float scale) {
        final int r = Mth.clamp(Math.round(((rgb >> 16) & 0xFF) * scale), 0, 255);
        final int g = Mth.clamp(Math.round(((rgb >> 8) & 0xFF) * scale), 0, 255);
        final int b = Mth.clamp(Math.round((rgb & 0xFF) * scale), 0, 255);
        return (r << 16) | (g << 8) | b;
    }
}
