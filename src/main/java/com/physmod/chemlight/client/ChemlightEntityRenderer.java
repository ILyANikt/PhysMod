package com.physmod.chemlight.client;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.math.Axis;
import com.physmod.PhysMod;
import com.physmod.chemlight.ChemlightEntity;
import com.physmod.chemlight.ChemlightItem;
import com.physmod.chemlight.ChemlightVariant;
import com.physmod.nvg.client.ClientNvgManager;
import com.physmod.registry.ModItems;
import net.minecraft.client.renderer.LightTexture;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.entity.EntityRenderer;
import net.minecraft.client.renderer.entity.EntityRendererProvider;
import net.minecraft.client.renderer.entity.ItemRenderer;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.util.Mth;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemDisplayContext;
import net.minecraft.world.item.ItemStack;
import net.minecraftforge.registries.RegistryObject;
import org.joml.Matrix3f;
import org.joml.Matrix4f;

/**
 * 3D entity renderer for {@link ChemlightEntity}.
 *
 * <p>Renders the matching tinted {@code ChemlightItem} via {@link ItemRenderer} using
 * {@link ItemDisplayContext#FIXED} at fullbright {@link LightTexture#FULL_BRIGHT} (dimming smoothly
 * toward ambient light during the final burn-out window), tumbling while airborne and lying flat on
 * the ground once at rest. Infrared ({@code frontmine:ir_chemlight}) sticks stay dark and ambient-lit
 * to the naked eye, and render fullbright glowing white-green {@code (0.85, 1.0, 0.90)} when
 * {@link ClientNvgManager#isIrVisionActive()} is {@code true}.
 */
public class ChemlightEntityRenderer extends EntityRenderer<ChemlightEntity> {

    private static final float RENDER_SCALE = 0.65f;
    private static final ResourceLocation WHITE_TEX = PhysMod.id("textures/misc/white_1x1.png");

    private static final float IR_GLOW_R = 0.85f;
    private static final float IR_GLOW_G = 1.00f;
    private static final float IR_GLOW_B = 0.90f;

    private final ItemRenderer itemRenderer;
    /** Cached lit & spent item stacks indexed by {@link ChemlightVariant#index()} (zero per-frame allocations). */
    private final ItemStack[] litStackCache = new ItemStack[16];
    private final ItemStack[] spentStackCache = new ItemStack[16];
    private ItemStack irLitStack;
    private ItemStack irSpentStack;

    public ChemlightEntityRenderer(final EntityRendererProvider.Context context) {
        super(context);
        this.itemRenderer = context.getItemRenderer();
        this.shadowRadius = 0.0f;
        this.shadowStrength = 0.0f;
    }

    @Override
    public ResourceLocation getTextureLocation(final ChemlightEntity entity) {
        return TextureAtlas.LOCATION_BLOCKS;
    }

    @Override
    public void render(
            final ChemlightEntity entity,
            final float entityYaw,
            final float partialTick,
            final PoseStack poseStack,
            final MultiBufferSource buffer,
            final int packedLight
    ) {
        final boolean infrared = entity.isInfrared();
        final boolean spent = entity.isSpent();
        final ItemStack stack = infrared
                ? getCachedIrStack(spent)
                : getCachedStack(entity.getVariant(), spent);
        if (stack.isEmpty()) {
            return;
        }

        final boolean irGlowVisible = infrared && !spent && ClientNvgManager.isIrVisionActive();
        final float fade = entity.getFadeFactor(partialTick);
        // IR sticks stay ambient-lit & stealthy to the naked eye, fullbright only under NVG / IR optics
        final int renderLight = (infrared && !irGlowVisible)
                ? packedLight
                : computeEmissiveLight(packedLight, fade);

        poseStack.pushPose();
        if (entity.isResting()) {
            // Lie flat on the floor with realistic resting yaw & subtle roll
            poseStack.translate(0.0d, 0.035d, 0.0d);
            poseStack.mulPose(Axis.YP.rotationDegrees(entity.getRestYaw()));
            poseStack.mulPose(Axis.XP.rotationDegrees(90.0f));
            poseStack.mulPose(Axis.ZP.rotationDegrees(entity.getRestRoll()));
        } else {
            // Tumble briskly through the air while thrown or bouncing
            poseStack.translate(0.0d, 0.08d, 0.0d);
            final float spin = Mth.lerp(partialTick, entity.prevSpinAngle, entity.spinAngle);
            final float tumble = Mth.lerp(partialTick, entity.prevTumblePitch, entity.tumblePitch);
            poseStack.mulPose(Axis.YP.rotationDegrees(spin));
            poseStack.mulPose(Axis.XP.rotationDegrees(tumble));
            poseStack.mulPose(Axis.ZP.rotationDegrees(spin * 0.35f));
        }

        poseStack.scale(RENDER_SCALE, RENDER_SCALE, RENDER_SCALE);

        this.itemRenderer.renderStatic(
                stack,
                ItemDisplayContext.FIXED,
                renderLight,
                OverlayTexture.NO_OVERLAY,
                poseStack,
                buffer,
                entity.level(),
                entity.getId()
        );

        // Crisp fullbright white-green (0.85, 1.0, 0.90) glowing IR core under NVG / IR optics
        if (irGlowVisible && fade > 0.01f) {
            renderIrEmissiveCore(poseStack, buffer, fade);
        }

        poseStack.popPose();
        super.render(entity, entityYaw, partialTick, poseStack, buffer, packedLight);
    }

    private ItemStack getCachedIrStack(final boolean spent) {
        if (spent) {
            if (this.irSpentStack == null) {
                final ItemStack s = new ItemStack(ModItems.IR_CHEMLIGHT.get());
                ChemlightItem.markSpent(s);
                this.irSpentStack = s;
            }
            return this.irSpentStack;
        }
        if (this.irLitStack == null) {
            final ItemStack s = new ItemStack(ModItems.IR_CHEMLIGHT.get());
            ChemlightItem.activateStack(s, 2400, 2400);
            this.irLitStack = s;
        }
        return this.irLitStack;
    }

    private ItemStack getCachedStack(final ChemlightVariant variant, final boolean spent) {
        final int idx = variant.index();
        final ItemStack[] cache = spent ? this.spentStackCache : this.litStackCache;
        ItemStack cached = cache[idx];
        if (cached == null) {
            final RegistryObject<Item> regObj = ModItems.DYED_CHEMLIGHTS.get(variant.dyeColor());
            if (regObj != null) {
                cached = new ItemStack(regObj.get());
                if (spent) {
                    ChemlightItem.markSpent(cached);
                } else {
                    ChemlightItem.activateStack(cached, 2400, 2400);
                }
            } else {
                cached = ItemStack.EMPTY;
            }
            cache[idx] = cached;
        }
        return cached;
    }

    /**
     * Renders a fullbright white-green {@code (0.85, 1.0, 0.90)} emissive sheath matching the
     * {@code FIXED} display chemical tube of {@code chemlight_base.json} when NVG / IR optics are active.
     */
    private static void renderIrEmissiveCore(
            final PoseStack poseStack,
            final MultiBufferSource buffer,
            final float fade
    ) {
        poseStack.pushPose();
        // Match ItemDisplayContext.FIXED transform from chemlight_base.json (translation, rotation, scale)
        poseStack.translate(0.0d, -0.25d / 16.0d, 0.0d);
        poseStack.mulPose(Axis.ZP.rotationDegrees(-35.0f));
        poseStack.scale(1.2f, 1.2f, 1.2f);

        final VertexConsumer vc = buffer.getBuffer(RenderType.entityTranslucentEmissive(WHITE_TEX));
        final Matrix4f pose = poseStack.last().pose();
        final Matrix3f normal = poseStack.last().normal();

        // Slightly outside chemical_tube [7..9, 4..11.2, 7..9] centered at [8,8,8] to avoid Z-fighting
        final float x0 = -0.070f;
        final float x1 = 0.070f;
        final float y0 = -0.252f;
        final float y1 = 0.202f;
        final float z0 = -0.070f;
        final float z1 = 0.070f;
        final float alpha = Mth.clamp(0.72f * fade, 0.0f, 1.0f);
        final int light = LightTexture.FULL_BRIGHT;

        // +Y top
        emitQuad(vc, pose, normal, x0, y1, z1, x1, y1, z1, x1, y1, z0, x0, y1, z0, alpha, light, 0.0f, 1.0f, 0.0f);
        // -Y bottom
        emitQuad(vc, pose, normal, x0, y0, z0, x1, y0, z0, x1, y0, z1, x0, y0, z1, alpha, light, 0.0f, -1.0f, 0.0f);
        // +Z front
        emitQuad(vc, pose, normal, x0, y0, z1, x1, y0, z1, x1, y1, z1, x0, y1, z1, alpha, light, 0.0f, 0.0f, 1.0f);
        // -Z back
        emitQuad(vc, pose, normal, x1, y0, z0, x0, y0, z0, x0, y1, z0, x1, y1, z0, alpha, light, 0.0f, 0.0f, -1.0f);
        // +X right
        emitQuad(vc, pose, normal, x1, y0, z1, x1, y0, z0, x1, y1, z0, x1, y1, z1, alpha, light, 1.0f, 0.0f, 0.0f);
        // -X left
        emitQuad(vc, pose, normal, x0, y0, z0, x0, y0, z1, x0, y1, z1, x0, y1, z0, alpha, light, -1.0f, 0.0f, 0.0f);

        poseStack.popPose();
    }

    private static void emitQuad(
            final VertexConsumer vc,
            final Matrix4f pose,
            final Matrix3f normal,
            final float x0, final float y0, final float z0,
            final float x1, final float y1, final float z1,
            final float x2, final float y2, final float z2,
            final float x3, final float y3, final float z3,
            final float alpha,
            final int light,
            final float nx, final float ny, final float nz
    ) {
        vc.vertex(pose, x0, y0, z0).color(IR_GLOW_R, IR_GLOW_G, IR_GLOW_B, alpha)
                .uv(0.0f, 0.0f).overlayCoords(OverlayTexture.NO_OVERLAY).uv2(light).normal(normal, nx, ny, nz).endVertex();
        vc.vertex(pose, x1, y1, z1).color(IR_GLOW_R, IR_GLOW_G, IR_GLOW_B, alpha)
                .uv(1.0f, 0.0f).overlayCoords(OverlayTexture.NO_OVERLAY).uv2(light).normal(normal, nx, ny, nz).endVertex();
        vc.vertex(pose, x2, y2, z2).color(IR_GLOW_R, IR_GLOW_G, IR_GLOW_B, alpha)
                .uv(1.0f, 1.0f).overlayCoords(OverlayTexture.NO_OVERLAY).uv2(light).normal(normal, nx, ny, nz).endVertex();
        vc.vertex(pose, x3, y3, z3).color(IR_GLOW_R, IR_GLOW_G, IR_GLOW_B, alpha)
                .uv(0.0f, 1.0f).overlayCoords(OverlayTexture.NO_OVERLAY).uv2(light).normal(normal, nx, ny, nz).endVertex();
    }

    /**
     * Returns {@link LightTexture#FULL_BRIGHT} while burning normally so the glowstick stays
     * brightly visible in pitch-black True Darkness, then smoothly dims toward ambient light
     * during the final burn-out fade window.
     */
    private static int computeEmissiveLight(final int ambientPackedLight, final float fade) {
        if (fade >= 0.99f) {
            return LightTexture.FULL_BRIGHT;
        }
        final int ambientBlock = LightTexture.block(ambientPackedLight);
        final int ambientSky = LightTexture.sky(ambientPackedLight);
        final int block = Math.max(ambientBlock, Math.round(Mth.lerp(fade, ambientBlock, 15.0f)));
        final int sky = Math.max(ambientSky, Math.round(Mth.lerp(fade, ambientSky, 15.0f)));
        return LightTexture.pack(Mth.clamp(block, 0, 15), Mth.clamp(sky, 0, 15));
    }
}
