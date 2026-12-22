package com.physmod.nvg.client;

import com.mojang.blaze3d.platform.InputConstants;
import com.physmod.PhysMod;
import com.physmod.nvg.NvgItem;
import com.physmod.registry.ModBlockEntities;
import com.physmod.registry.ModItems;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.model.HumanoidModel;
import net.minecraft.client.model.geom.ModelLayerLocation;
import net.minecraft.client.model.geom.ModelPart;
import net.minecraft.client.model.geom.PartPose;
import net.minecraft.client.model.geom.builders.CubeDeformation;
import net.minecraft.client.model.geom.builders.CubeListBuilder;
import net.minecraft.client.model.geom.builders.LayerDefinition;
import net.minecraft.client.model.geom.builders.MeshDefinition;
import net.minecraft.client.model.geom.builders.PartDefinition;
import net.minecraft.client.renderer.item.ItemProperties;
import net.minecraft.server.packs.resources.ResourceManager;
import net.minecraft.server.packs.resources.ResourceManagerReloadListener;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.client.event.EntityRenderersEvent;
import net.minecraftforge.client.event.RegisterClientReloadListenersEvent;
import net.minecraftforge.client.event.RegisterKeyMappingsEvent;
import net.minecraftforge.client.extensions.common.IClientItemExtensions;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.event.lifecycle.FMLClientSetupEvent;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.lwjgl.glfw.GLFW;

import java.util.function.Consumer;

/**
 * Client-only Mod-bus setup for Night Vision Goggles ({@code frontmine:gpnvg}):
 * <ul>
 *   <li>Registers the {@code N} keybind ({@code key.frontmine.toggle_nvg}; {@code Shift+N} cycles
 *       P43/P45 phosphor tube).</li>
 *   <li>Registers the {@code frontmine:active} item model property predicate on
 *       {@link ModItems#GPNVG}.</li>
 *   <li>Registers and provides the articulated 3D GPNVG-18 panoramic quad-tube armor model
 *       ({@link #GPNVG_LAYER}, textured with {@code textures/nvg/gpnvg_model.png}, 64×32 UV) that
 *       flips down over the wearer's eyes when active and stows up on the forehead when off.</li>
 * </ul>
 */
@Mod.EventBusSubscriber(modid = PhysMod.MOD_ID, bus = Mod.EventBusSubscriber.Bus.MOD, value = Dist.CLIENT)
public final class ClientNvgSetup {

    public static final KeyMapping KEY_TOGGLE_NVG = new KeyMapping(
            "key.frontmine.toggle_nvg",
            InputConstants.Type.KEYSYM,
            GLFW.GLFW_KEY_N,
            "key.categories.frontmine"
    );

    public static final ModelLayerLocation GPNVG_LAYER =
            new ModelLayerLocation(PhysMod.id("gpnvg"), "main");

    @Nullable
    private static GpnvgArmorModel cachedPnvArmorModel;
    @Nullable
    private static TakkitNvgModels.HeadNvgArmorModel cachedPvs14UpArmor;
    @Nullable
    private static TakkitNvgModels.HeadNvgArmorModel cachedPvs14DownArmor;
    @Nullable
    private static TakkitNvgModels.HeadNvgArmorModel cachedPvs23UpArmor;
    @Nullable
    private static TakkitNvgModels.HeadNvgArmorModel cachedPvs23DownArmor;
    @Nullable
    private static TakkitNvgModels.HeadNvgArmorModel cachedGpnvgUpArmor;
    @Nullable
    private static TakkitNvgModels.HeadNvgArmorModel cachedGpnvgDownArmor;

    private ClientNvgSetup() {
    }

    @SubscribeEvent
    public static void onRegisterKeyMappings(final RegisterKeyMappingsEvent event) {
        event.register(KEY_TOGGLE_NVG);
    }

    @SubscribeEvent
    public static void onRegisterRenderers(final EntityRenderersEvent.RegisterRenderers event) {
        event.registerBlockEntityRenderer(ModBlockEntities.IR_OPTICS.get(), IrOpticsBlockEntityRenderer::new);
    }

    @SubscribeEvent
    public static void onRegisterLayerDefinitions(final EntityRenderersEvent.RegisterLayerDefinitions event) {
        event.registerLayerDefinition(GPNVG_LAYER, GpnvgArmorModel::createBodyLayer);
        event.registerLayerDefinition(TakkitNvgModels.PVS14_UP, TakkitNvgModels::createPvs14UpLayer);
        event.registerLayerDefinition(TakkitNvgModels.PVS14_DOWN, TakkitNvgModels::createPvs14DownLayer);
        event.registerLayerDefinition(TakkitNvgModels.PVS23_UP, TakkitNvgModels::createPvs23UpLayer);
        event.registerLayerDefinition(TakkitNvgModels.PVS23_DOWN, TakkitNvgModels::createPvs23DownLayer);
        event.registerLayerDefinition(TakkitNvgModels.GPNVG18_UP, TakkitNvgModels::createGpnvg18UpLayer);
        event.registerLayerDefinition(TakkitNvgModels.GPNVG18_DOWN, TakkitNvgModels::createGpnvg18DownLayer);
    }

    @SubscribeEvent
    public static void onClientSetup(final FMLClientSetupEvent event) {
        event.enqueueWork(() -> {
            final net.minecraft.client.renderer.item.ClampedItemPropertyFunction pred =
                    (stack, level, entity, seed) -> NvgItem.isEffectivelyActive(entity, stack) ? 1.0F : 0.0F;
            ItemProperties.register(ModItems.PNV10T.get(), PhysMod.id("active"), pred);
            ItemProperties.register(ModItems.PVS14.get(), PhysMod.id("active"), pred);
            ItemProperties.register(ModItems.PVS23.get(), PhysMod.id("active"), pred);
            ItemProperties.register(ModItems.GPNVG.get(), PhysMod.id("active"), pred);
            ItemProperties.register(ModItems.GPNVG_TAN.get(), PhysMod.id("active"), pred);
            ClientCuriosNvgCompat.registerRenderers();
        });
    }

    @SubscribeEvent
    public static void onRegisterReloadListeners(final RegisterClientReloadListenersEvent event) {
        event.registerReloadListener((ResourceManagerReloadListener) (final ResourceManager manager) -> {
            cachedPnvArmorModel = null;
            cachedPvs14UpArmor = null;
            cachedPvs14DownArmor = null;
            cachedPvs23UpArmor = null;
            cachedPvs23DownArmor = null;
            cachedGpnvgUpArmor = null;
            cachedGpnvgDownArmor = null;
            ClientCuriosNvgCompat.invalidateModels();
            ClientNvgOverlay.invalidateMaskCache();
        });
    }

    /**
     * Hook invoked from {@link NvgItem#initializeClient} (via {@code DistExecutor}) to bind our
     * articulated 3D NVG models (TakKit PVS-14 / PVS-23 / GPNVG-18 &amp; PNV-10T) to Forge's
     * humanoid armor layer when worn in the vanilla helmet slot.
     */
    public static void initClientExtensions(final Consumer<IClientItemExtensions> consumer) {
        consumer.accept(new IClientItemExtensions() {
            @Override
            public @NotNull HumanoidModel<?> getHumanoidArmorModel(
                    final LivingEntity livingEntity,
                    final ItemStack itemStack,
                    final EquipmentSlot equipmentSlot,
                    final HumanoidModel<?> original
            ) {
                if (equipmentSlot != EquipmentSlot.HEAD) {
                    return original;
                }
                final NvgItem.NvgTier tier = NvgItem.getTier(itemStack);
                final boolean active = NvgItem.isEffectivelyActive(livingEntity, itemStack);
                final HumanoidModel<?> model = getOrBakeArmorModel(tier, active);
                return model != null ? model : original;
            }
        });
    }

    @Nullable
    private static HumanoidModel<?> getOrBakeArmorModel(final NvgItem.NvgTier tier, final boolean active) {
        final Minecraft mc = Minecraft.getInstance();
        if (mc == null || mc.getEntityModels() == null) {
            return null;
        }
        try {
            switch (tier) {
                case GEN1_PNV10T -> {
                    if (cachedPnvArmorModel == null) {
                        cachedPnvArmorModel = new GpnvgArmorModel(mc.getEntityModels().bakeLayer(GPNVG_LAYER));
                    }
                    cachedPnvArmorModel.setActivePose(active, tier);
                    return cachedPnvArmorModel;
                }
                case GEN2_PVS14 -> {
                    if (active) {
                        if (cachedPvs14DownArmor == null) {
                            cachedPvs14DownArmor = new TakkitNvgModels.HeadNvgArmorModel(
                                    mc.getEntityModels().bakeLayer(TakkitNvgModels.PVS14_DOWN),
                                    TakkitNvgModels.CHILD_PVS14_DOWN);
                        }
                        return cachedPvs14DownArmor;
                    }
                    if (cachedPvs14UpArmor == null) {
                        cachedPvs14UpArmor = new TakkitNvgModels.HeadNvgArmorModel(
                                mc.getEntityModels().bakeLayer(TakkitNvgModels.PVS14_UP),
                                TakkitNvgModels.CHILD_PVS14_UP);
                    }
                    return cachedPvs14UpArmor;
                }
                case GEN2_PVS23 -> {
                    if (active) {
                        if (cachedPvs23DownArmor == null) {
                            cachedPvs23DownArmor = new TakkitNvgModels.HeadNvgArmorModel(
                                    mc.getEntityModels().bakeLayer(TakkitNvgModels.PVS23_DOWN),
                                    TakkitNvgModels.CHILD_PVS23_DOWN);
                        }
                        return cachedPvs23DownArmor;
                    }
                    if (cachedPvs23UpArmor == null) {
                        cachedPvs23UpArmor = new TakkitNvgModels.HeadNvgArmorModel(
                                mc.getEntityModels().bakeLayer(TakkitNvgModels.PVS23_UP),
                                TakkitNvgModels.CHILD_PVS23_UP);
                    }
                    return cachedPvs23UpArmor;
                }
                case GEN3_GPNVG18, GEN3_GPNVG18_TAN -> {
                    if (active) {
                        if (cachedGpnvgDownArmor == null) {
                            cachedGpnvgDownArmor = new TakkitNvgModels.HeadNvgArmorModel(
                                    mc.getEntityModels().bakeLayer(TakkitNvgModels.GPNVG18_DOWN),
                                    TakkitNvgModels.CHILD_GPNVG18_DOWN);
                        }
                        return cachedGpnvgDownArmor;
                    }
                    if (cachedGpnvgUpArmor == null) {
                        cachedGpnvgUpArmor = new TakkitNvgModels.HeadNvgArmorModel(
                                mc.getEntityModels().bakeLayer(TakkitNvgModels.GPNVG18_UP),
                                TakkitNvgModels.CHILD_GPNVG18_UP);
                    }
                    return cachedGpnvgUpArmor;
                }
            }
        } catch (final Throwable t) {
            PhysMod.LOGGER.warn("FrontMine NVG: failed to bake 3D NVG armor model for {}", tier.id(), t);
        }
        return null;
    }

    /**
     * Articulated 3D GPNVG-18 tactical helmet + panoramic quad-tube mount (64×32 UV layout matching
     * {@code assets/frontmine/textures/nvg/gpnvg_model.png}).
     */
    public static final class GpnvgArmorModel extends HumanoidModel<LivingEntity> {

        private static final float STOWED_PITCH_RAD = -1.15f;
        private static final float DEPLOYED_PITCH_RAD = 0.0f;

        private final ModelPart nvgPivot;
        private final ModelPart tubeLeftInner;
        private final ModelPart tubeRightInner;
        private final ModelPart tubeLeftOuter;
        private final ModelPart tubeRightOuter;

        public GpnvgArmorModel(final ModelPart root) {
            super(root);
            this.nvgPivot = this.head.getChild("nvg_pivot");
            this.tubeLeftInner = this.nvgPivot.getChild("tube_left_inner");
            this.tubeRightInner = this.nvgPivot.getChild("tube_right_inner");
            this.tubeLeftOuter = this.nvgPivot.getChild("tube_left_outer");
            this.tubeRightOuter = this.nvgPivot.getChild("tube_right_outer");
        }

        public void setActivePose(final boolean active, final NvgItem.NvgTier tier) {
            this.nvgPivot.xRot = active ? DEPLOYED_PITCH_RAD : STOWED_PITCH_RAD;
            final boolean isQuad = tier == NvgItem.NvgTier.GEN3_GPNVG18 || tier == NvgItem.NvgTier.GEN3_GPNVG18_TAN;
            final boolean isDual = tier == NvgItem.NvgTier.GEN1_PNV10T || tier == NvgItem.NvgTier.GEN2_PVS23 || isQuad;
            // PVS-14: single right-eye monocular tube; PNV-10T/PVS-23: dual inner tubes; GPNVG-18: all 4 panoramic tubes
            this.tubeRightInner.visible = true;
            this.tubeLeftInner.visible = isDual;
            this.tubeLeftOuter.visible = isQuad;
            this.tubeRightOuter.visible = isQuad;
        }

        public static LayerDefinition createBodyLayer() {
            final MeshDefinition mesh = HumanoidModel.createMesh(CubeDeformation.NONE, 0.0f);
            final PartDefinition root = mesh.getRoot();

            // Clear non-head humanoid cubes so only the 3D NVG tactical helmet assembly renders
            root.addOrReplaceChild("hat", CubeListBuilder.create(), PartPose.ZERO);
            root.addOrReplaceChild("body", CubeListBuilder.create(), PartPose.ZERO);
            root.addOrReplaceChild("right_arm", CubeListBuilder.create(), PartPose.ZERO);
            root.addOrReplaceChild("left_arm", CubeListBuilder.create(), PartPose.ZERO);
            root.addOrReplaceChild("right_leg", CubeListBuilder.create(), PartPose.ZERO);
            root.addOrReplaceChild("left_leg", CubeListBuilder.create(), PartPose.ZERO);

            final PartDefinition head = root.addOrReplaceChild(
                    "head",
                    CubeListBuilder.create()
                            // Tactical high-cut bump helmet shell (UV 0..36, 0..14)
                            .texOffs(0, 0).addBox(-4.5f, -8.5f, -4.5f, 9.0f, 5.0f, 9.0f, new CubeDeformation(0.15f))
                            // Rear battery pack counterweight box (UV 36..48, 0..5)
                            .texOffs(36, 0).addBox(-2.0f, -6.5f, 4.3f, 4.0f, 3.0f, 2.0f)
                            // Front Wilcox NVG mount shroud (UV 48..56, 0..3)
                            .texOffs(48, 0).addBox(-1.5f, -7.2f, -5.2f, 3.0f, 2.0f, 1.0f),
                    PartPose.ZERO
            );

            // Articulated NVG pivot mounted at the front shroud
            final PartDefinition nvgPivot = head.addOrReplaceChild(
                    "nvg_pivot",
                    CubeListBuilder.create()
                            // Swing arm + horizontal bridge bar (UV 36..54, 6..9)
                            .texOffs(36, 6).addBox(-3.5f, 0.2f, -2.0f, 7.0f, 1.0f, 2.0f)
                            // Center vertical mount arm connecting shroud -> bridge
                            .texOffs(54, 6).addBox(-0.6f, -0.4f, -1.6f, 1.2f, 1.6f, 1.6f),
                    PartPose.offset(0.0f, -6.2f, -4.6f)
            );

            nvgPivot.addOrReplaceChild(
                    "tube_left_inner",
                    CubeListBuilder.create()
                            .texOffs(0, 16).addBox(-2.4f, 0.7f, -4.4f, 2.0f, 2.0f, 3.0f)
                            .texOffs(24, 16).addBox(-2.2f, 0.9f, -4.7f, 1.6f, 1.6f, 0.5f),
                    PartPose.ZERO
            );
            nvgPivot.addOrReplaceChild(
                    "tube_right_inner",
                    CubeListBuilder.create()
                            .texOffs(0, 16).addBox(0.4f, 0.7f, -4.4f, 2.0f, 2.0f, 3.0f)
                            .texOffs(24, 16).addBox(0.6f, 0.9f, -4.7f, 1.6f, 1.6f, 0.5f),
                    PartPose.ZERO
            );

            // Outer panoramic tubes canted +/- 16 degrees for authentic 97° GPNVG-18 silhouette
            nvgPivot.addOrReplaceChild(
                    "tube_left_outer",
                    CubeListBuilder.create()
                            .texOffs(12, 16).addBox(-1.0f, -1.0f, -2.6f, 2.0f, 2.0f, 3.0f)
                            .texOffs(24, 16).addBox(-0.8f, -0.8f, -2.9f, 1.6f, 1.6f, 0.5f),
                    PartPose.offsetAndRotation(-3.5f, 1.7f, -1.7f, 0.0f, 0.28f, 0.0f)
            );
            nvgPivot.addOrReplaceChild(
                    "tube_right_outer",
                    CubeListBuilder.create()
                            .texOffs(12, 16).addBox(-1.0f, -1.0f, -2.6f, 2.0f, 2.0f, 3.0f)
                            .texOffs(24, 16).addBox(-0.8f, -0.8f, -2.9f, 1.6f, 1.6f, 0.5f),
                    PartPose.offsetAndRotation(3.5f, 1.7f, -1.7f, 0.0f, -0.28f, 0.0f)
            );

            return LayerDefinition.create(mesh, 64, 32);
        }
    }
}
