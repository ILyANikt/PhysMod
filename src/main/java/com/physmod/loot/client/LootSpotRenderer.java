package com.physmod.loot.client;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.math.Axis;
import com.physmod.PhysMod;
import com.physmod.config.PhysModServerConfig;
import com.physmod.loot.entity.LootSpotEntity;
import com.physmod.registry.ModItems;
import com.physmod.util.EditorPermissions;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.LightTexture;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.entity.EntityRenderer;
import net.minecraft.client.renderer.entity.EntityRendererProvider;
import net.minecraft.client.renderer.entity.ItemRenderer;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.util.Mth;
import net.minecraft.world.item.ItemDisplayContext;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix3f;
import org.joml.Matrix4f;
import org.joml.Quaternionf;
import org.joml.Vector3f;

/**
 * Client renderer for {@link LootSpotEntity}, built for Embeddium + Oculus + Valkyrien Skies 2.
 *
 * <ul>
 *   <li>3D item rendered with {@link ItemDisplayContext#FIXED}, full 3-axis {@code yaw/pitch/roll}
 *       rotation and scale, and shelf-safe lighting (max with {@code blockPosition().above()} when
 *       inside a solid block or at zero light).</li>
 *   <li>Pulsing glowing ring + 32-quad radial charge arc rendered via
 *       {@link RenderType#beaconBeam(ResourceLocation, boolean)} (translucent, fullbright under
 *       Oculus/BSL/Complementary), skipped during Oculus shadow passes via
 *       {@link OculusCompat#isRenderingShadowPass()}, and billboarded with VS2 ship-rotation
 *       inversion via {@link ClientLootShipHelper}.</li>
 * </ul>
 */
public class LootSpotRenderer extends EntityRenderer<LootSpotEntity> {

    private static final ResourceLocation RING_TEX = PhysMod.id("textures/misc/loot_ring.png");
    private static final ResourceLocation WHITE_TEX = PhysMod.id("textures/misc/white_1x1.png");
    private static final int ARC_SEGMENTS = 32;
    private static final float RING_CAMERA_Z_SHIFT = 0.02f;
    private static final float ARC_CAMERA_Z_SHIFT = 0.024f;

    private final ItemRenderer itemRenderer;
    /** Render-thread scratch quaternion (EntityRenderer is a singleton per type). */
    private final Quaternionf scratchInvShipRot = new Quaternionf();

    public LootSpotRenderer(final EntityRendererProvider.Context context) {
        super(context);
        this.itemRenderer = context.getItemRenderer();
    }

    @Override
    public ResourceLocation getTextureLocation(final LootSpotEntity entity) {
        return RING_TEX;
    }

    /**
     * Phase 6.2: show dimmed markers for inactive / cooling-down (or ringless) spots while a
     * Creative-mode local player holds the {@link ModItems#LOOT_SPOT_EDITOR} wand in either hand.
     */
    protected boolean shouldRenderInactiveMarker(final LootSpotEntity entity) {
        final LocalPlayer player = Minecraft.getInstance().player;
        if (!EditorPermissions.canUseEditor(player)) {
            return false;
        }
        return player.getMainHandItem().is(ModItems.LOOT_SPOT_EDITOR.get())
                || player.getOffhandItem().is(ModItems.LOOT_SPOT_EDITOR.get());
    }

    @Override
    public void render(
            final LootSpotEntity entity,
            final float entityYaw,
            final float partialTick,
            final PoseStack poseStack,
            final MultiBufferSource buffer,
            final int packedLight
    ) {
        final boolean active = entity.isSpotActive();
        final boolean editorMarker = shouldRenderInactiveMarker(entity);
        final boolean inactiveMarker = !active && editorMarker;
        if (!active && !inactiveMarker) {
            return;
        }

        // 1) 3D item display
        if (active) {
            final ItemStack stack = entity.getDisplayItem();
            if (!stack.isEmpty()) {
                final int safeLight = computeSafeLight(entity);
                poseStack.pushPose();
                poseStack.translate(0.0, LootSpotEntity.CENTER_Y_OFFSET, 0.0);
                final Vector3f rot = entity.getRotation();
                if (rot.x != 0.0f) {
                    poseStack.mulPose(Axis.YP.rotationDegrees(rot.x));
                }
                if (rot.y != 0.0f) {
                    poseStack.mulPose(Axis.XP.rotationDegrees(rot.y));
                }
                if (rot.z != 0.0f) {
                    poseStack.mulPose(Axis.ZP.rotationDegrees(rot.z));
                }
                final float scale = entity.getScale();
                poseStack.scale(scale, scale, scale);
                this.itemRenderer.renderStatic(
                        stack,
                        ItemDisplayContext.FIXED,
                        safeLight,
                        OverlayTexture.NO_OVERLAY,
                        poseStack,
                        buffer,
                        entity.level(),
                        entity.getId()
                );
                poseStack.popPose();
            }
        }

        // 2) Pulsing glowing ring + radial charge progress arc (NEVER during Oculus shadow pass)
        if (OculusCompat.isRenderingShadowPass()) {
            return;
        }
        if (active && (!PhysModServerConfig.isLootRingEnabled() || !entity.isShowRing()) && !editorMarker) {
            return;
        }

        final Vec3 camPos = this.entityRenderDispatcher.camera.getPosition();
        final Vec3 spotWorld = ClientLootShipHelper.getRenderWorldCenterPos(entity.level(), entity, partialTick);
        final double visibleRange = editorMarker
                ? Math.max(16.0, PhysModServerConfig.getLootRingVisibleRange())
                : PhysModServerConfig.getLootRingVisibleRange();
        if (camPos.distanceToSqr(spotWorld) > visibleRange * visibleRange) {
            return;
        }

        renderRingAndChargeArc(entity, partialTick, poseStack, buffer, active, editorMarker);
    }

    private void renderRingAndChargeArc(
            final LootSpotEntity entity,
            final float partialTick,
            final PoseStack poseStack,
            final MultiBufferSource buffer,
            final boolean active,
            final boolean editorMarker
    ) {
        // S2 (audit 6.1): wrap gameTime modulo 24000 so float precision never degrades on old worlds.
        final float time = (float) (entity.level().getGameTime() % 24000L) + partialTick;
        final float pulseSpeed = (float) PhysModServerConfig.getLootPulseSpeed();
        final float pulse = pulseSpeed > 0.0f
                ? 0.5f + 0.5f * Mth.sin(time * 0.12f * pulseSpeed)
                : 0.5f;

        final boolean focused = active && LootClientHandler.getFocusedEntityId() == entity.getId();
        final boolean editorHovered = LootClientHandler.getEditorHoveredEntityId() == entity.getId();
        final float baseRadius = entity.getEffectiveRingRadius();
        final float ringRadius = baseRadius * (0.94f + 0.12f * pulse);
        final float ringAlpha;
        if (editorMarker && (!entity.isShowRing() || !PhysModServerConfig.isLootRingEnabled())) {
            // Subtle dimmed editor ring so Creative mapmakers can still locate and edit ringless spots
            ringAlpha = editorHovered ? 0.55f : 0.28f;
        } else if (!active) {
            // Dimmed editor marker (~0.45 alpha) so cooling-down spots stay clearly visible
            ringAlpha = editorHovered ? 0.68f : (0.40f + 0.10f * pulse);
        } else if (focused || editorHovered) {
            ringAlpha = 0.95f;
        } else {
            ringAlpha = 0.55f + 0.35f * pulse;
        }

        final int rgb = entity.getEffectiveRingColor();
        final float r = ((rgb >> 16) & 0xFF) / 255.0f;
        final float g = ((rgb >> 8) & 0xFF) / 255.0f;
        final float b = (rgb & 0xFF) / 255.0f;

        poseStack.pushPose();
        poseStack.translate(0.0, LootSpotEntity.CENTER_Y_OFFSET, 0.0);

        // Cancel VS2 ship rotation before applying camera billboard orientation.
        if (ClientLootShipHelper.getInverseShipRotation(entity.level(), entity, this.scratchInvShipRot)) {
            poseStack.mulPose(this.scratchInvShipRot);
        }
        poseStack.mulPose(this.entityRenderDispatcher.cameraOrientation());
        // Rotate 180 deg around Y so local +Z points directly TOWARDS the camera (+X right, +Y up).
        poseStack.mulPose(Axis.YP.rotationDegrees(180.0f));

        final PoseStack.Pose pose = poseStack.last();
        final Matrix4f mat = pose.pose();
        final Matrix3f normalMat = pose.normal();

        // Draw pulsing glowing ring quad shifted +0.02 toward camera (no z-fighting).
        final VertexConsumer ringConsumer = buffer.getBuffer(RenderType.beaconBeam(RING_TEX, true));
        emitQuadVertex(ringConsumer, mat, normalMat, -ringRadius, -ringRadius, RING_CAMERA_Z_SHIFT, r, g, b, ringAlpha, 0.0f, 1.0f);
        emitQuadVertex(ringConsumer, mat, normalMat,  ringRadius, -ringRadius, RING_CAMERA_Z_SHIFT, r, g, b, ringAlpha, 1.0f, 1.0f);
        emitQuadVertex(ringConsumer, mat, normalMat,  ringRadius,  ringRadius, RING_CAMERA_Z_SHIFT, r, g, b, ringAlpha, 1.0f, 0.0f);
        emitQuadVertex(ringConsumer, mat, normalMat, -ringRadius,  ringRadius, RING_CAMERA_Z_SHIFT, r, g, b, ringAlpha, 0.0f, 0.0f);

        // Draw radial charge fill arc (0..360 deg, 32 quads) shifted +0.024 toward camera when focused.
        if (focused) {
            final float progress = LootClientHandler.getChargeProgress(
                    entity.getId(), entity.getEffectiveChargeTicks(), partialTick);
            if (progress > 0.001f) {
                final int segs = Math.max(1, Mth.ceil(ARC_SEGMENTS * progress));
                final float totalAngle = Mth.TWO_PI * progress;
                final float innerR = ringRadius * 0.62f;
                final float outerR = ringRadius * 0.84f;
                // Slightly brightened tint towards white for high readability over the base ring
                final float ar = Mth.lerp(0.45f, r, 1.0f);
                final float ag = Mth.lerp(0.45f, g, 1.0f);
                final float ab = Mth.lerp(0.45f, b, 1.0f);
                final float aa = 0.92f;

                final VertexConsumer arcConsumer = buffer.getBuffer(RenderType.beaconBeam(WHITE_TEX, true));
                for (int i = 0; i < segs; i++) {
                    final float a0 = totalAngle * (i / (float) segs);
                    final float a1 = totalAngle * ((i + 1) / (float) segs);
                    // Clockwise from 12 o'clock (0, +1): x = sin(a), y = cos(a)
                    final float sx0 = Mth.sin(a0);
                    final float cy0 = Mth.cos(a0);
                    final float sx1 = Mth.sin(a1);
                    final float cy1 = Mth.cos(a1);

                    // Front-facing CCW winding (normal = +Z towards camera)
                    emitQuadVertex(arcConsumer, mat, normalMat, innerR * sx0, innerR * cy0, ARC_CAMERA_Z_SHIFT, ar, ag, ab, aa, 0.0f, 0.0f);
                    emitQuadVertex(arcConsumer, mat, normalMat, innerR * sx1, innerR * cy1, ARC_CAMERA_Z_SHIFT, ar, ag, ab, aa, 1.0f, 0.0f);
                    emitQuadVertex(arcConsumer, mat, normalMat, outerR * sx1, outerR * cy1, ARC_CAMERA_Z_SHIFT, ar, ag, ab, aa, 1.0f, 1.0f);
                    emitQuadVertex(arcConsumer, mat, normalMat, outerR * sx0, outerR * cy0, ARC_CAMERA_Z_SHIFT, ar, ag, ab, aa, 0.0f, 1.0f);
                }
            }
        }

        poseStack.popPose();
    }

    private static void emitQuadVertex(
            final VertexConsumer consumer,
            final Matrix4f mat,
            final Matrix3f normalMat,
            final float x, final float y, final float z,
            final float r, final float g, final float b, final float a,
            final float u, final float v
    ) {
        consumer.vertex(mat, x, y, z)
                .color(r, g, b, a)
                .uv(u, v)
                .overlayCoords(OverlayTexture.NO_OVERLAY)
                .uv2(LightTexture.FULL_BRIGHT)
                .normal(normalMat, 0.0f, 0.0f, 1.0f)
                .endVertex();
    }

    /**
     * Samples block/sky light at {@code entity.blockPosition()}; if that block is solid or light is
     * zero (e.g. item resting on a shelf or clipped into a slab), takes the component-wise maximum
     * with {@code blockPosition().above()} so items never render pitch-black.
     */
    private static int computeSafeLight(final LootSpotEntity entity) {
        final Level level = entity.level();
        final BlockPos pos = entity.blockPosition();
        int light = LevelRenderer.getLightColor(level, pos);
        final BlockState state = level.getBlockState(pos);
        if (state.isSolidRender(level, pos) || light == 0) {
            final int above = LevelRenderer.getLightColor(level, pos.above());
            final int blockLight = Math.max(LightTexture.block(light), LightTexture.block(above));
            final int skyLight = Math.max(LightTexture.sky(light), LightTexture.sky(above));
            light = LightTexture.pack(blockLight, skyLight);
        }
        return light;
    }
}
