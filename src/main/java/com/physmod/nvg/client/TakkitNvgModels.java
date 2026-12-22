package com.physmod.nvg.client;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.physmod.PhysMod;
import net.minecraft.client.model.EntityModel;
import net.minecraft.client.model.HumanoidModel;
import net.minecraft.client.model.geom.ModelLayerLocation;
import net.minecraft.client.model.geom.ModelPart;
import net.minecraft.client.model.geom.PartPose;
import net.minecraft.client.model.geom.builders.CubeDeformation;
import net.minecraft.client.model.geom.builders.CubeListBuilder;
import net.minecraft.client.model.geom.builders.LayerDefinition;
import net.minecraft.client.model.geom.builders.MeshDefinition;
import net.minecraft.client.model.geom.builders.PartDefinition;
import net.minecraft.world.entity.LivingEntity;

import java.util.List;
import java.util.Map;

/**
 * 3D NVG models adapted from TakKit (author: qarsan) for FrontMine's native NVG &amp; Curios head-slot system.
 * Provides exact stowed (up) and deployed (down) silhouettes for AN/PVS-14, AN/PVS-23, and GPNVG-18.
 */
public final class TakkitNvgModels {

    public static final ModelLayerLocation PVS14_UP = new ModelLayerLocation(PhysMod.id("nvg_pvs14_up"), "main");
    public static final ModelLayerLocation PVS14_DOWN = new ModelLayerLocation(PhysMod.id("nvg_pvs14_down"), "main");
    public static final ModelLayerLocation PVS23_UP = new ModelLayerLocation(PhysMod.id("nvg_pvs23_up"), "main");
    public static final ModelLayerLocation PVS23_DOWN = new ModelLayerLocation(PhysMod.id("nvg_pvs23_down"), "main");
    public static final ModelLayerLocation GPNVG18_UP = new ModelLayerLocation(PhysMod.id("nvg_gpnvg18_up"), "main");
    public static final ModelLayerLocation GPNVG18_DOWN = new ModelLayerLocation(PhysMod.id("nvg_gpnvg18_down"), "main");

    private TakkitNvgModels() {
    }

    /** Standalone head-following Curio model wrapper exposing the single primary NVG bone. */
    public static final class HeadNvgModel extends EntityModel<LivingEntity> {
        public final ModelPart bone;

        public HeadNvgModel(final ModelPart root, final String childName) {
            this.bone = root.getChild(childName);
        }

        @Override
        public void setupAnim(final LivingEntity entity, final float limbSwing, final float limbSwingAmount,
                              final float ageInTicks, final float netHeadYaw, final float headPitch) {
        }

        @Override
        public void renderToBuffer(final PoseStack poseStack, final VertexConsumer buffer, final int packedLight,
                                   final int packedOverlay, final float r, final float g, final float b, final float a) {
            this.bone.render(poseStack, buffer, packedLight, packedOverlay, r, g, b, a);
        }
    }

    /** HumanoidModel armor wrapper so the exact same TakKit NVG geometry works in the vanilla Helmet slot too. */
    public static final class HeadNvgArmorModel extends HumanoidModel<LivingEntity> {
        public HeadNvgArmorModel(final ModelPart root, final String childName) {
            super(wrapBoneAsHumanoidRoot(root.getChild(childName)));
        }

        private static ModelPart wrapBoneAsHumanoidRoot(final ModelPart bakedBone) {
            final ModelPart empty = new ModelPart(List.of(), Map.of());
            final ModelPart headPart = new ModelPart(List.of(), Map.of("nvg", bakedBone));
            return new ModelPart(List.of(), Map.of(
                    "head", headPart,
                    "hat", empty,
                    "body", empty,
                    "right_arm", empty,
                    "left_arm", empty,
                    "right_leg", empty,
                    "left_leg", empty
            ));
        }
    }

    public static final String CHILD_PVS14_UP = "bone3";
    public static LayerDefinition createPvs14UpLayer() {
        final MeshDefinition mesh = new MeshDefinition();
        final PartDefinition root = mesh.getRoot();
        final PartDefinition p1 = root.addOrReplaceChild("bone3", CubeListBuilder.create().texOffs(12, 6).addBox(-0.5F, -6.75F, -5.5F, 1.0F, 1.0F, 1.0F, new CubeDeformation(0.0F)), PartPose.offset(0.0F, 0.0F, 0.0F));
        final PartDefinition p2 = p1.addOrReplaceChild("cube_r1", CubeListBuilder.create().texOffs(6, 12).addBox(-0.5F, -1.0F, -0.5F, 1.0F, 2.0F, 1.0F, new CubeDeformation(-0.001F)), PartPose.offsetAndRotation(0.0F, -5.75F, -6.0F, -0.1745F, 0.0F, 0.0F));
        final PartDefinition p3 = p1.addOrReplaceChild("cube_r2", CubeListBuilder.create().texOffs(14, 6).addBox(-0.5F, -2.5F, -1.0F, 1.0F, 3.0F, 2.0F, new CubeDeformation(-0.1F)), PartPose.offsetAndRotation(2.0F, -5.5F, -8.25F, -1.5708F, -0.6109F, 0.0F));
        final PartDefinition p4 = p1.addOrReplaceChild("cube_r3", CubeListBuilder.create().texOffs(0, 0).addBox(-1.0F, -1.0F, -2.0F, 2.0F, 2.0F, 4.0F, new CubeDeformation(-0.25F)).texOffs(12, 8).addBox(-0.5F, -0.5F, -1.65F, 1.0F, 1.0F, 0.0F, new CubeDeformation(0.101F)), PartPose.offsetAndRotation(2.0F, -5.5F, -8.25F, -1.5708F, -0.3491F, 0.0F));
        return LayerDefinition.create(mesh, 32, 32);
    }

    public static final String CHILD_PVS14_DOWN = "bone3";
    public static LayerDefinition createPvs14DownLayer() {
        final MeshDefinition mesh = new MeshDefinition();
        final PartDefinition root = mesh.getRoot();
        final PartDefinition p1 = root.addOrReplaceChild("bone3", CubeListBuilder.create().texOffs(12, 6).addBox(-0.5F, -6.75F, -5.5F, 1.0F, 1.0F, 1.0F, new CubeDeformation(0.0F)), PartPose.offset(0.0F, 0.0F, 0.0F));
        final PartDefinition p2 = p1.addOrReplaceChild("cube_r1", CubeListBuilder.create().texOffs(6, 12).addBox(-0.5F, -1.0F, -0.5F, 1.0F, 2.0F, 1.0F, new CubeDeformation(-0.001F)), PartPose.offsetAndRotation(0.0F, -5.75F, -6.0F, -0.1745F, 0.0F, 0.0F));
        final PartDefinition p3 = p1.addOrReplaceChild("cube_r2", CubeListBuilder.create().texOffs(14, 6).addBox(-0.5F, -2.5F, -1.0F, 1.0F, 3.0F, 2.0F, new CubeDeformation(-0.1F)), PartPose.offsetAndRotation(2.0F, -3.25F, -6.0F, 0.0F, 0.0F, -0.6109F));
        final PartDefinition p4 = p1.addOrReplaceChild("cube_r3", CubeListBuilder.create().texOffs(0, 0).addBox(-1.0F, -1.0F, -2.0F, 2.0F, 2.0F, 4.0F, new CubeDeformation(-0.25F)).texOffs(12, 8).addBox(-0.5F, -0.5F, -1.65F, 1.0F, 1.0F, 0.0F, new CubeDeformation(0.101F)), PartPose.offsetAndRotation(2.0F, -3.25F, -6.0F, 0.0F, 0.0F, -0.3491F));
        return LayerDefinition.create(mesh, 32, 32);
    }

    public static final String CHILD_PVS23_UP = "bone";
    public static LayerDefinition createPvs23UpLayer() {
        final MeshDefinition mesh = new MeshDefinition();
        final PartDefinition root = mesh.getRoot();
        final PartDefinition p1 = root.addOrReplaceChild("bone", CubeListBuilder.create().texOffs(12, 6).addBox(-0.5F, -6.75F, -5.5F, 1.0F, 1.0F, 1.0F, new CubeDeformation(0.0F)), PartPose.offset(0.0F, 0.0F, 0.0F));
        final PartDefinition p2 = p1.addOrReplaceChild("cube_r1", CubeListBuilder.create().texOffs(6, 12).addBox(-0.5F, -1.0F, -0.5F, 1.0F, 2.0F, 1.0F, new CubeDeformation(-0.001F)), PartPose.offsetAndRotation(0.0F, -5.75F, -6.0F, -0.1745F, 0.0F, 0.0F));
        final PartDefinition p3 = p1.addOrReplaceChild("cube_r2", CubeListBuilder.create().texOffs(12, 4).addBox(-2.5F, 0.0F, -2.0F, 3.0F, 1.0F, 1.0F, new CubeDeformation(0.0F)), PartPose.offsetAndRotation(1.0F, -4.5F, -6.25F, -1.5708F, 0.0F, 0.0F));
        final PartDefinition p4 = p1.addOrReplaceChild("cube_r3", CubeListBuilder.create().texOffs(12, 0).addBox(-0.5F, -1.5F, -1.0F, 1.0F, 2.0F, 2.0F, new CubeDeformation(-0.1F)), PartPose.offsetAndRotation(-2.0F, -5.5F, -8.25F, -1.5708F, 0.6109F, 0.0F));
        final PartDefinition p5 = p1.addOrReplaceChild("cube_r4", CubeListBuilder.create().texOffs(0, 6).addBox(-1.0F, -1.0F, -2.0F, 2.0F, 2.0F, 4.0F, new CubeDeformation(-0.25F)).texOffs(12, 9).addBox(-0.5F, -0.5F, -1.65F, 1.0F, 1.0F, 0.0F, new CubeDeformation(0.101F)), PartPose.offsetAndRotation(-2.0F, -5.5F, -8.25F, -1.5708F, -0.3491F, 0.0F));
        final PartDefinition p6 = p1.addOrReplaceChild("cube_r5", CubeListBuilder.create().texOffs(0, 0).addBox(-1.0F, -1.0F, -2.0F, 2.0F, 2.0F, 4.0F, new CubeDeformation(-0.25F)).texOffs(12, 8).addBox(-0.5F, -0.5F, -1.65F, 1.0F, 1.0F, 0.0F, new CubeDeformation(0.101F)), PartPose.offsetAndRotation(2.0F, -5.5F, -8.25F, -1.5708F, -0.3491F, 0.0F));
        final PartDefinition p7 = p1.addOrReplaceChild("cube_r6", CubeListBuilder.create().texOffs(0, 12).addBox(-0.5F, -1.5F, -1.0F, 1.0F, 2.0F, 2.0F, new CubeDeformation(-0.1F)), PartPose.offsetAndRotation(2.0F, -5.5F, -8.25F, -1.5708F, -0.6109F, 0.0F));
        return LayerDefinition.create(mesh, 32, 32);
    }

    public static final String CHILD_PVS23_DOWN = "bone";
    public static LayerDefinition createPvs23DownLayer() {
        final MeshDefinition mesh = new MeshDefinition();
        final PartDefinition root = mesh.getRoot();
        final PartDefinition p1 = root.addOrReplaceChild("bone", CubeListBuilder.create().texOffs(12, 4).addBox(-1.5F, -5.25F, -7.0F, 3.0F, 1.0F, 1.0F, new CubeDeformation(0.0F)).texOffs(12, 6).addBox(-0.5F, -6.75F, -5.5F, 1.0F, 1.0F, 1.0F, new CubeDeformation(0.0F)), PartPose.offset(0.0F, 0.0F, 0.0F));
        final PartDefinition p2 = p1.addOrReplaceChild("cube_r1", CubeListBuilder.create().texOffs(6, 12).addBox(-0.5F, -1.0F, -0.5F, 1.0F, 2.0F, 1.0F, new CubeDeformation(-0.001F)), PartPose.offsetAndRotation(0.0F, -5.75F, -6.0F, -0.1745F, 0.0F, 0.0F));
        final PartDefinition p3 = p1.addOrReplaceChild("cube_r2", CubeListBuilder.create().texOffs(12, 0).addBox(-0.5F, -1.5F, -1.0F, 1.0F, 2.0F, 2.0F, new CubeDeformation(-0.1F)), PartPose.offsetAndRotation(-2.0F, -3.25F, -6.0F, 0.0F, 0.0F, 0.6109F));
        final PartDefinition p4 = p1.addOrReplaceChild("cube_r3", CubeListBuilder.create().texOffs(0, 6).addBox(-1.0F, -1.0F, -2.0F, 2.0F, 2.0F, 4.0F, new CubeDeformation(-0.25F)).texOffs(12, 9).addBox(-0.5F, -0.5F, -1.65F, 1.0F, 1.0F, 0.0F, new CubeDeformation(0.101F)), PartPose.offsetAndRotation(-2.0F, -3.25F, -6.0F, 0.0F, 0.0F, -0.3491F));
        final PartDefinition p5 = p1.addOrReplaceChild("cube_r4", CubeListBuilder.create().texOffs(0, 0).addBox(-1.0F, -1.0F, -2.0F, 2.0F, 2.0F, 4.0F, new CubeDeformation(-0.25F)).texOffs(12, 8).addBox(-0.5F, -0.5F, -1.65F, 1.0F, 1.0F, 0.0F, new CubeDeformation(0.101F)), PartPose.offsetAndRotation(2.0F, -3.25F, -6.0F, 0.0F, 0.0F, -0.3491F));
        final PartDefinition p6 = p1.addOrReplaceChild("cube_r5", CubeListBuilder.create().texOffs(0, 12).addBox(-0.5F, -1.5F, -1.0F, 1.0F, 2.0F, 2.0F, new CubeDeformation(-0.1F)), PartPose.offsetAndRotation(2.0F, -3.25F, -6.0F, 0.0F, 0.0F, -0.6109F));
        return LayerDefinition.create(mesh, 32, 32);
    }

    public static final String CHILD_GPNVG18_UP = "bone";
    public static LayerDefinition createGpnvg18UpLayer() {
        final MeshDefinition mesh = new MeshDefinition();
        final PartDefinition root = mesh.getRoot();
        final PartDefinition p1 = root.addOrReplaceChild("bone", CubeListBuilder.create().texOffs(18, 6).addBox(-0.5F, -6.75F, -5.5F, 1.0F, 1.0F, 1.0F, new CubeDeformation(0.0F)), PartPose.offset(0.0F, 0.0F, 0.0F));
        final PartDefinition p2 = p1.addOrReplaceChild("cube_r1", CubeListBuilder.create().texOffs(18, 8).addBox(-0.5F, -1.0F, -0.5F, 1.0F, 1.0F, 1.0F, new CubeDeformation(-0.001F)), PartPose.offsetAndRotation(0.0F, -5.75F, -6.0F, -0.1745F, 0.0F, 0.0F));
        final PartDefinition p3 = p1.addOrReplaceChild("cube_r2", CubeListBuilder.create().texOffs(12, 14).addBox(-2.5F, 0.0F, -2.0F, 3.0F, 1.0F, 1.0F, new CubeDeformation(0.0F)), PartPose.offsetAndRotation(1.0F, -5.0231F, -6.2795F, -1.3963F, 0.0F, 0.0F));
        final PartDefinition p4 = p1.addOrReplaceChild("cube_r3", CubeListBuilder.create().texOffs(12, 10).addBox(-0.5F, -1.5F, -1.0F, 1.0F, 2.0F, 2.0F, new CubeDeformation(-0.1F)), PartPose.offsetAndRotation(-2.0F, -6.153F, -8.5096F, -1.3588F, 0.6003F, 0.121F));
        final PartDefinition p5 = p1.addOrReplaceChild("cube_r4", CubeListBuilder.create().texOffs(0, 6).addBox(-1.0F, -1.0F, -2.0F, 2.0F, 2.0F, 4.0F, new CubeDeformation(-0.25F)).texOffs(18, 10).addBox(-0.5F, -0.5F, -1.65F, 1.0F, 1.0F, 0.0F, new CubeDeformation(0.101F)), PartPose.offsetAndRotation(-1.75F, -6.3992F, -8.553F, -1.3853F, -0.3435F, -0.0631F));
        final PartDefinition p6 = p1.addOrReplaceChild("cube_r5", CubeListBuilder.create().texOffs(0, 0).addBox(-1.0F, -1.0F, -2.0F, 2.0F, 2.0F, 4.0F, new CubeDeformation(-0.25F)).texOffs(10, 18).addBox(-0.5F, -0.5F, -1.65F, 1.0F, 1.0F, 0.0F, new CubeDeformation(0.101F)), PartPose.offsetAndRotation(1.75F, -6.3992F, -8.553F, -1.3853F, -0.3435F, -0.0631F));
        final PartDefinition p7 = p1.addOrReplaceChild("cube_r6", CubeListBuilder.create().texOffs(18, 11).addBox(-0.5F, -0.5F, -1.65F, 1.0F, 1.0F, 0.0F, new CubeDeformation(0.101F)).texOffs(0, 12).addBox(-1.0F, -1.0F, -2.0F, 2.0F, 2.0F, 4.0F, new CubeDeformation(-0.25F)), PartPose.offsetAndRotation(3.25F, -5.9068F, -8.4662F, -1.4045F, -0.4317F, 0.4601F));
        final PartDefinition p8 = p1.addOrReplaceChild("cube_r7", CubeListBuilder.create().texOffs(0, 18).addBox(-0.5F, 0.0F, -2.0F, 2.0F, 1.0F, 1.0F, new CubeDeformation(0.25F)).texOffs(12, 16).addBox(4.0F, 0.0F, -2.0F, 2.0F, 1.0F, 1.0F, new CubeDeformation(0.25F)), PartPose.offsetAndRotation(-2.75F, -3.0392F, -7.4529F, -1.3963F, 0.0F, 0.0F));
        final PartDefinition p9 = p1.addOrReplaceChild("cube_r8", CubeListBuilder.create().texOffs(12, 0).addBox(-1.0F, -1.0F, -2.0F, 2.0F, 2.0F, 4.0F, new CubeDeformation(-0.25F)).texOffs(12, 18).addBox(-0.5F, -0.5F, -1.65F, 1.0F, 1.0F, 0.0F, new CubeDeformation(0.101F)), PartPose.offsetAndRotation(-3.25F, -5.9068F, -8.4662F, -1.4146F, -0.2581F, -0.5704F));
        final PartDefinition p10 = p1.addOrReplaceChild("cube_r9", CubeListBuilder.create().texOffs(12, 6).addBox(-0.5F, -1.5F, -1.0F, 1.0F, 2.0F, 2.0F, new CubeDeformation(-0.1F)), PartPose.offsetAndRotation(2.0F, -6.153F, -8.5096F, -1.3588F, -0.6003F, -0.121F));
        final PartDefinition p11 = p1.addOrReplaceChild("cube_r10", CubeListBuilder.create().texOffs(6, 18).addBox(-0.5F, 0.0F, -0.5F, 1.0F, 1.0F, 1.0F, new CubeDeformation(-0.001F)), PartPose.offsetAndRotation(0.0F, -5.8485F, -5.9174F, -1.5708F, 0.0F, 0.0F));
        return LayerDefinition.create(mesh, 32, 32);
    }

    public static final String CHILD_GPNVG18_DOWN = "bone";
    public static LayerDefinition createGpnvg18DownLayer() {
        final MeshDefinition mesh = new MeshDefinition();
        final PartDefinition root = mesh.getRoot();
        final PartDefinition p1 = root.addOrReplaceChild("bone", CubeListBuilder.create().texOffs(12, 16).addBox(1.25F, -3.75F, -5.5F, 2.0F, 1.0F, 1.0F, new CubeDeformation(0.25F)).texOffs(0, 18).addBox(-3.25F, -3.75F, -5.5F, 2.0F, 1.0F, 1.0F, new CubeDeformation(0.25F)).texOffs(12, 14).addBox(-1.5F, -5.25F, -7.25F, 3.0F, 1.0F, 1.0F, new CubeDeformation(0.0F)).texOffs(18, 6).addBox(-0.5F, -6.75F, -5.5F, 1.0F, 1.0F, 1.0F, new CubeDeformation(0.0F)), PartPose.offset(0.0F, 0.0F, 0.0F));
        final PartDefinition p2 = p1.addOrReplaceChild("cube_r1", CubeListBuilder.create().texOffs(18, 8).addBox(-0.5F, -1.0F, -0.5F, 1.0F, 1.0F, 1.0F, new CubeDeformation(-0.001F)).texOffs(6, 18).addBox(-0.5F, 0.0F, -0.5F, 1.0F, 1.0F, 1.0F, new CubeDeformation(-0.001F)), PartPose.offsetAndRotation(0.0F, -5.75F, -6.0F, -0.1745F, 0.0F, 0.0F));
        final PartDefinition p3 = p1.addOrReplaceChild("cube_r2", CubeListBuilder.create().texOffs(12, 10).addBox(-0.5F, -1.5F, -1.0F, 1.0F, 2.0F, 2.0F, new CubeDeformation(-0.1F)), PartPose.offsetAndRotation(-2.0F, -3.25F, -6.75F, 0.0F, 0.0F, 0.6109F));
        final PartDefinition p4 = p1.addOrReplaceChild("cube_r3", CubeListBuilder.create().texOffs(0, 6).addBox(-1.0F, -1.0F, -2.0F, 2.0F, 2.0F, 4.0F, new CubeDeformation(-0.25F)).texOffs(18, 10).addBox(-0.5F, -0.5F, -1.65F, 1.0F, 1.0F, 0.0F, new CubeDeformation(0.101F)), PartPose.offsetAndRotation(-1.75F, -3.25F, -7.0F, 0.0F, 0.0F, -0.3491F));
        final PartDefinition p5 = p1.addOrReplaceChild("cube_r4", CubeListBuilder.create().texOffs(0, 0).addBox(-1.0F, -1.0F, -2.0F, 2.0F, 2.0F, 4.0F, new CubeDeformation(-0.25F)).texOffs(10, 18).addBox(-0.5F, -0.5F, -1.65F, 1.0F, 1.0F, 0.0F, new CubeDeformation(0.101F)), PartPose.offsetAndRotation(1.75F, -3.25F, -7.0F, 0.0F, 0.0F, -0.3491F));
        final PartDefinition p6 = p1.addOrReplaceChild("cube_r5", CubeListBuilder.create().texOffs(18, 11).addBox(-0.5F, -0.5F, -1.65F, 1.0F, 1.0F, 0.0F, new CubeDeformation(0.101F)).texOffs(0, 12).addBox(-1.0F, -1.0F, -2.0F, 2.0F, 2.0F, 4.0F, new CubeDeformation(-0.25F)), PartPose.offsetAndRotation(3.25F, -3.25F, -6.5F, 0.195F, -0.4891F, -0.3979F));
        final PartDefinition p7 = p1.addOrReplaceChild("cube_r6", CubeListBuilder.create().texOffs(12, 0).addBox(-1.0F, -1.0F, -2.0F, 2.0F, 2.0F, 4.0F, new CubeDeformation(-0.25F)).texOffs(12, 18).addBox(-0.5F, -0.5F, -1.65F, 1.0F, 1.0F, 0.0F, new CubeDeformation(0.101F)), PartPose.offsetAndRotation(-3.25F, -3.25F, -6.5F, -0.195F, 0.4891F, -0.3979F));
        final PartDefinition p8 = p1.addOrReplaceChild("cube_r7", CubeListBuilder.create().texOffs(12, 6).addBox(-0.5F, -1.5F, -1.0F, 1.0F, 2.0F, 2.0F, new CubeDeformation(-0.1F)), PartPose.offsetAndRotation(2.0F, -3.25F, -6.75F, 0.0F, 0.0F, -0.6109F));
        return LayerDefinition.create(mesh, 32, 32);
    }

}
