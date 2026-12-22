package com.physmod.nvg.client;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.physmod.PhysMod;
import com.physmod.nvg.NvgItem;
import com.physmod.registry.ModItems;
import net.minecraft.client.Minecraft;
import net.minecraft.client.model.EntityModel;
import net.minecraft.client.model.geom.EntityModelSet;
import net.minecraft.client.model.geom.ModelLayerLocation;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.entity.RenderLayerParent;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraftforge.fml.ModList;
import org.jetbrains.annotations.Nullable;
import top.theillusivec4.curios.api.SlotContext;
import top.theillusivec4.curios.api.client.CuriosRendererRegistry;
import top.theillusivec4.curios.api.client.ICurioRenderer;

/**
 * Client-only soft-compatibility Curios {@link ICurioRenderer} registration for all 5 wearable
 * FrontMine NVG units (PNV-10T, AN/PVS-14, AN/PVS-23, GPNVG-18 Black, GPNVG-18 Tan).
 *
 * <p>Strictly guarded behind {@code ModList.get().isLoaded("curios")}: all Curios client API types
 * live inside {@link Impl} so zero {@link NoClassDefFoundError} occurs when Curios is absent.</p>
 */
public final class ClientCuriosNvgCompat {

    private static final boolean CURIOS_LOADED = ModList.get().isLoaded("curios");

    private ClientCuriosNvgCompat() {
    }

    /** Registers Curios 3D head renderers for all 5 NVG items during {@code FMLClientSetupEvent}. */
    public static void registerRenderers() {
        if (!CURIOS_LOADED) {
            return;
        }
        try {
            Impl.registerRenderers();
        } catch (final Throwable t) {
            PhysMod.LOGGER.warn("FrontMine NVG: failed to register Curios client renderers", t);
        }
    }

    /** Invalidates cached baked Curio models on resource reload (F3+T). */
    public static void invalidateModels() {
        if (!CURIOS_LOADED) {
            return;
        }
        Impl.invalidateModels();
    }

    private static final class Impl {

        private static volatile int modelGeneration = 0;

        static void registerRenderers() {
            CuriosRendererRegistry.register(ModItems.PNV10T.get(),
                    () -> new NvgCurioRenderer(NvgItem.NvgTier.GEN1_PNV10T));
            CuriosRendererRegistry.register(ModItems.PVS14.get(),
                    () -> new NvgCurioRenderer(NvgItem.NvgTier.GEN2_PVS14));
            CuriosRendererRegistry.register(ModItems.PVS23.get(),
                    () -> new NvgCurioRenderer(NvgItem.NvgTier.GEN2_PVS23));
            CuriosRendererRegistry.register(ModItems.GPNVG.get(),
                    () -> new NvgCurioRenderer(NvgItem.NvgTier.GEN3_GPNVG18));
            CuriosRendererRegistry.register(ModItems.GPNVG_TAN.get(),
                    () -> new NvgCurioRenderer(NvgItem.NvgTier.GEN3_GPNVG18_TAN));
        }

        static void invalidateModels() {
            modelGeneration++;
        }

        private static final class NvgCurioRenderer implements ICurioRenderer {

            private final NvgItem.NvgTier tier;
            private final ResourceLocation texture;

            private int bakedGen = -1;
            @Nullable
            private TakkitNvgModels.HeadNvgModel upModel;
            @Nullable
            private TakkitNvgModels.HeadNvgModel downModel;
            @Nullable
            private ClientNvgSetup.GpnvgArmorModel pnvModel;

            NvgCurioRenderer(final NvgItem.NvgTier tier) {
                this.tier = tier;
                this.texture = PhysMod.id(tier.modelTexturePath());
            }

            private void ensureBaked() {
                final int gen = modelGeneration;
                if (this.bakedGen == gen && (this.pnvModel != null || (this.upModel != null && this.downModel != null))) {
                    return;
                }
                final Minecraft mc = Minecraft.getInstance();
                if (mc == null || mc.getEntityModels() == null) {
                    return;
                }
                final EntityModelSet models = mc.getEntityModels();
                try {
                    if (this.tier == NvgItem.NvgTier.GEN1_PNV10T) {
                        this.pnvModel = new ClientNvgSetup.GpnvgArmorModel(models.bakeLayer(ClientNvgSetup.GPNVG_LAYER));
                        this.upModel = null;
                        this.downModel = null;
                    } else {
                        final ModelLayerLocation upLayer;
                        final ModelLayerLocation downLayer;
                        final String upChild;
                        final String downChild;
                        switch (this.tier) {
                            case GEN2_PVS14 -> {
                                upLayer = TakkitNvgModels.PVS14_UP;
                                downLayer = TakkitNvgModels.PVS14_DOWN;
                                upChild = TakkitNvgModels.CHILD_PVS14_UP;
                                downChild = TakkitNvgModels.CHILD_PVS14_DOWN;
                            }
                            case GEN2_PVS23 -> {
                                upLayer = TakkitNvgModels.PVS23_UP;
                                downLayer = TakkitNvgModels.PVS23_DOWN;
                                upChild = TakkitNvgModels.CHILD_PVS23_UP;
                                downChild = TakkitNvgModels.CHILD_PVS23_DOWN;
                            }
                            default -> {
                                upLayer = TakkitNvgModels.GPNVG18_UP;
                                downLayer = TakkitNvgModels.GPNVG18_DOWN;
                                upChild = TakkitNvgModels.CHILD_GPNVG18_UP;
                                downChild = TakkitNvgModels.CHILD_GPNVG18_DOWN;
                            }
                        }
                        this.upModel = new TakkitNvgModels.HeadNvgModel(models.bakeLayer(upLayer), upChild);
                        this.downModel = new TakkitNvgModels.HeadNvgModel(models.bakeLayer(downLayer), downChild);
                        this.pnvModel = null;
                    }
                    this.bakedGen = gen;
                } catch (final Throwable t) {
                    PhysMod.LOGGER.warn("FrontMine NVG: failed to bake Curios 3D model for {}", this.tier.id(), t);
                }
            }

            @Override
            public <T extends LivingEntity, M extends EntityModel<T>> void render(
                    final ItemStack stack,
                    final SlotContext slotContext,
                    final PoseStack poseStack,
                    final RenderLayerParent<T, M> renderLayerParent,
                    final MultiBufferSource renderTypeBuffer,
                    final int light,
                    final float limbSwing,
                    final float limbSwingAmount,
                    final float partialTicks,
                    final float ageInTicks,
                    final float netHeadYaw,
                    final float headPitch
            ) {
                final LivingEntity entity = slotContext.entity();
                if (entity == null || stack.isEmpty()) {
                    return;
                }
                ensureBaked();

                final boolean active = NvgItem.isEffectivelyActive(entity, stack);

                if (this.tier == NvgItem.NvgTier.GEN1_PNV10T) {
                    final ClientNvgSetup.GpnvgArmorModel model = this.pnvModel;
                    if (model == null) {
                        return;
                    }
                    final VertexConsumer vc = renderTypeBuffer.getBuffer(RenderType.entityCutoutNoCull(this.texture));
                    model.setActivePose(active, this.tier);
                    ICurioRenderer.followHeadRotations(entity, model.head);
                    model.head.render(poseStack, vc, light, OverlayTexture.NO_OVERLAY, 1.0f, 1.0f, 1.0f, 1.0f);
                    return;
                }

                final TakkitNvgModels.HeadNvgModel model = active ? this.downModel : this.upModel;
                if (model == null) {
                    return;
                }
                final VertexConsumer vc = renderTypeBuffer.getBuffer(RenderType.entityCutoutNoCull(this.texture));
                ICurioRenderer.followHeadRotations(entity, model.bone);
                model.renderToBuffer(poseStack, vc, light, OverlayTexture.NO_OVERLAY, 1.0f, 1.0f, 1.0f, 1.0f);
            }
        }
    }
}
