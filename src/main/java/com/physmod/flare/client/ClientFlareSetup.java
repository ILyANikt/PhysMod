package com.physmod.flare.client;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.math.Axis;
import com.physmod.PhysMod;
import com.physmod.flare.FlareColor;
import com.physmod.flare.FlareGunItem;
import com.physmod.flare.FlareShellItem;
import com.physmod.registry.ModEntities;
import com.physmod.registry.ModItems;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.item.ItemProperties;
import net.minecraft.util.Mth;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.HumanoidArm;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.ItemLike;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.client.event.ClientPlayerNetworkEvent;
import net.minecraftforge.client.event.EntityRenderersEvent;
import net.minecraftforge.client.event.RegisterColorHandlersEvent;
import net.minecraftforge.client.event.RenderHandEvent;
import net.minecraftforge.client.event.RenderLevelStageEvent;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.eventbus.api.EventPriority;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.event.lifecycle.FMLClientSetupEvent;

/**
 * Client-only Mod-bus &amp; Forge-bus setup for the Native FrontMine Flare Gun:
 * <ul>
 *   <li>Registers {@link ClientFlareRenderer} for {@link ModEntities#FLARE_PROJECTILE}.</li>
 *   <li>Registers {@link RegisterColorHandlersEvent.Item} hull tinting ({@code tintIndex == 0}) on all 6
 *       {@link ModItems#FLARE_SHELLS} plus chamber tint ({@code tintIndex == 1}) on {@link ModItems#FLARE_GUN}.</li>
 *   <li>Registers {@code frontmine:reloading} (and {@code frontmine:loaded}) item model predicates on
 *       {@link ModItems#FLARE_GUN} so the breech hinges open to {@code flare_gun_open.json} during reload.</li>
 *   <li>Drives smooth 1st-person break-action reload tilt &amp; firing recoil kick via {@link RenderHandEvent},
 *       plus batched smoke/fire particle ticking and sky-beacon rendering.</li>
 * </ul>
 */
@Mod.EventBusSubscriber(modid = PhysMod.MOD_ID, value = Dist.CLIENT, bus = Mod.EventBusSubscriber.Bus.MOD)
public final class ClientFlareSetup {

    private ClientFlareSetup() {
    }

    @SubscribeEvent
    public static void onClientSetup(final FMLClientSetupEvent event) {
        event.enqueueWork(() -> {
            ItemProperties.register(
                    ModItems.FLARE_GUN.get(),
                    PhysMod.id("reloading"),
                    (stack, level, entity, seed) -> FlareGunItem.isReloading(stack) ? 1.0f : 0.0f
            );
            ItemProperties.register(
                    ModItems.FLARE_GUN.get(),
                    PhysMod.id("loaded"),
                    (stack, level, entity, seed) -> FlareGunItem.isLoaded(stack) ? 1.0f : 0.0f
            );
        });
    }

    @SubscribeEvent
    public static void onRegisterRenderers(final EntityRenderersEvent.RegisterRenderers event) {
        event.registerEntityRenderer(ModEntities.FLARE_PROJECTILE.get(), ClientFlareRenderer::new);
    }

    @SubscribeEvent
    public static void onRegisterItemColors(final RegisterColorHandlersEvent.Item event) {
        final int count = ModItems.FLARE_SHELLS.size();
        final ItemLike[] shells = new ItemLike[count];
        for (int i = 0; i < count; i++) {
            shells[i] = ModItems.FLARE_SHELLS.get(i).get();
        }
        event.register((stack, tintIndex) -> {
            if (tintIndex == 0 && stack.getItem() instanceof FlareShellItem shell) {
                return shell.getFlareColor().rgb();
            }
            return 0xFFFFFF;
        }, shells);

        // Optional chambered-shell tint on tintIndex == 1 of flare_gun / flare_gun_open models
        event.register((stack, tintIndex) -> {
            if (tintIndex == 1 && stack.getItem() instanceof FlareGunItem) {
                final FlareColor color = FlareGunItem.isReloading(stack)
                        ? FlareGunItem.getPendingColor(stack)
                        : FlareGunItem.getLoadedColor(stack);
                return color != null ? color.rgb() : 0x3A3A3A;
            }
            return 0xFFFFFF;
        }, ModItems.FLARE_GUN.get());
    }

    /** Client Forge-bus handlers for 1st-person reload/recoil animation &amp; batched flare VFX. */
    @Mod.EventBusSubscriber(modid = PhysMod.MOD_ID, value = Dist.CLIENT, bus = Mod.EventBusSubscriber.Bus.FORGE)
    public static final class ForgeEvents {

        private ForgeEvents() {
        }

        @SubscribeEvent
        public static void onRenderHand(final RenderHandEvent event) {
            final ItemStack stack = event.getItemStack();
            if (!FlareGunItem.isFlareGun(stack)) {
                return;
            }
            final Minecraft mc = Minecraft.getInstance();
            if (mc.player == null) {
                return;
            }

            final int reloadTicks = FlareGunItem.getReloadTicks(stack);
            final int recoilTicks = FlareGunItem.getRecoilTicks(stack);
            if (reloadTicks <= 0 && recoilTicks <= 0) {
                return;
            }

            final float partialTick = event.getPartialTick();
            final boolean isMain = event.getHand() == InteractionHand.MAIN_HAND;
            final HumanoidArm arm = isMain ? mc.player.getMainArm() : mc.player.getMainArm().getOpposite();
            final float side = arm == HumanoidArm.RIGHT ? 1.0f : -1.0f;
            final PoseStack poseStack = event.getPoseStack();

            // 1. Smooth 28-tick break-action reload tilt: hinge down/sideways, seat shell, snap shut
            if (reloadTicks > 0) {
                final float smoothRem = Math.max(0.0f, (float) reloadTicks - partialTick);
                final float p = Mth.clamp(1.0f - smoothRem / (float) FlareGunItem.RELOAD_DURATION_TICKS, 0.0f, 1.0f);

                final float openFactor;
                if (p < 0.18f) {
                    openFactor = smooth01(p / 0.18f);
                } else if (p < 0.80f) {
                    openFactor = 1.0f;
                } else {
                    openFactor = 1.0f - smooth01((p - 0.80f) / 0.20f);
                }

                // Subtle upward seating bump halfway through reload as the new shell slides into the chamber
                float seatBump = 0.0f;
                if (p > 0.34f && p < 0.66f) {
                    seatBump = Mth.sin(((p - 0.34f) / 0.32f) * Mth.PI);
                }

                // Crisp wrist flick when snapping the breech shut (0.80..1.00)
                float closeSnap = 0.0f;
                if (p > 0.80f) {
                    closeSnap = Mth.sin(((p - 0.80f) / 0.20f) * Mth.PI);
                }

                poseStack.translate(
                        -side * (0.09f * openFactor),
                        -0.13f * openFactor + 0.028f * seatBump + 0.022f * closeSnap,
                        0.05f * openFactor - 0.025f * seatBump
                );
                poseStack.mulPose(Axis.XP.rotationDegrees(-28.0f * openFactor + 7.5f * seatBump + 9.0f * closeSnap));
                poseStack.mulPose(Axis.YP.rotationDegrees(-side * 18.0f * openFactor));
                poseStack.mulPose(Axis.ZP.rotationDegrees(side * 26.0f * openFactor));
            }

            // 2. Punchy upward recoil kick on shot (8-tick springy recovery)
            if (recoilTicks > 0) {
                final float r = Mth.clamp(((float) recoilTicks - partialTick) / (float) FlareGunItem.RECOIL_DURATION_TICKS, 0.0f, 1.0f);
                final float kick = r * r;
                poseStack.translate(0.0f, 0.055f * kick, 0.115f * kick);
                poseStack.mulPose(Axis.XP.rotationDegrees(26.0f * kick));
                poseStack.mulPose(Axis.ZP.rotationDegrees(-side * 4.5f * kick));
            }
        }

        @SubscribeEvent
        public static void onClientTick(final TickEvent.ClientTickEvent event) {
            if (event.phase != TickEvent.Phase.END) {
                return;
            }
            ClientFlareRenderer.tickParticles(Minecraft.getInstance());
        }

        @SubscribeEvent(priority = EventPriority.NORMAL)
        public static void onRenderLevelStage(final RenderLevelStageEvent event) {
            ClientFlareRenderer.renderBatchedEffects(event);
        }

        @SubscribeEvent
        public static void onLoggingOut(final ClientPlayerNetworkEvent.LoggingOut event) {
            ClientFlareRenderer.clearParticles();
        }

        private static float smooth01(final float t) {
            final float c = Mth.clamp(t, 0.0f, 1.0f);
            return c * c * (3.0f - 2.0f * c);
        }
    }
}
