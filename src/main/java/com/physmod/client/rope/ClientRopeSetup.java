package com.physmod.client.rope;

import com.physmod.PhysMod;
import com.physmod.registry.ModBlockEntities;
import net.minecraft.resources.ResourceLocation;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.client.event.EntityRenderersEvent;
import net.minecraftforge.client.event.ModelEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;

/**
 * Client-only model / renderer registration for ROPE (Phase 3). The partial models
 * {@code rope.json}, {@code knot.json} and {@code rope_coil.json} have no blockstate of their own;
 * they are baked through {@link ModelEvent.RegisterAdditional} and retrieved by
 * {@link RopeBlockEntityRenderer} via {@code ModelManager.getModel(ResourceLocation)}.
 */
@Mod.EventBusSubscriber(modid = PhysMod.MOD_ID, value = Dist.CLIENT, bus = Mod.EventBusSubscriber.Bus.MOD)
public final class ClientRopeSetup {
    /** Rope segment partial (texture layout reference for the quad-strip renderer). */
    public static final ResourceLocation ROPE_MODEL = PhysMod.id("block/rope/rope");
    /** Stitch-only partial: pulls winch_coil_scroll into the block atlas for the coil UV scroll
     *  (bug 3). Forge 1.20.1 has no TextureStitchEvent.Pre / mod-namespace atlas sources, so a
     *  registered additional model referencing the texture is the stitching mechanism. */
    public static final ResourceLocation COIL_SCROLL_MODEL = PhysMod.id("block/rope_winch/winch_coil_scroll");

    private ClientRopeSetup() {
    }

    @SubscribeEvent
    public static void onRegisterRenderers(final EntityRenderersEvent.RegisterRenderers event) {
        event.registerBlockEntityRenderer(ModBlockEntities.ROPE_WINCH.get(), RopeBlockEntityRenderer::new);
        event.registerBlockEntityRenderer(ModBlockEntities.ROPE_CONNECTOR.get(), RopeBlockEntityRenderer::new);
    }

    @SubscribeEvent
    public static void onRegisterAdditionalModels(final ModelEvent.RegisterAdditional event) {
        event.register(ROPE_MODEL);
        event.register(RopeBlockEntityRenderer.KNOT_MODEL);
        event.register(RopeBlockEntityRenderer.COIL_MODEL);
        event.register(RopeBlockEntityRenderer.SHAFT_MODEL);
        event.register(COIL_SCROLL_MODEL);
    }
}