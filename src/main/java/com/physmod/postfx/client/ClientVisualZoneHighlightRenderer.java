package com.physmod.postfx.client;

import com.mojang.blaze3d.vertex.PoseStack;
import com.physmod.PhysMod;
import com.physmod.ambient.client.ClientZoneHighlightRenderer;
import com.physmod.ambient.zone.AmbientZone;
import com.physmod.postfx.content.VisualConfiguratorItem;
import com.physmod.postfx.content.VisualFieldBlockEntity;
import com.physmod.util.EditorPermissions;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.client.event.RenderLevelStageEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;

/**
 * Client-only cyan-magenta 3D x-ray zone wireframe visualizer for {@link VisualConfiguratorItem}.
 *
 * <p>Reuses {@link ClientZoneHighlightRenderer#drawZoneColored} verbatim and is strictly gated to
 * Creative-mode players ({@link EditorPermissions#canUseEditor}).
 */
@Mod.EventBusSubscriber(modid = PhysMod.MOD_ID, value = Dist.CLIENT, bus = Mod.EventBusSubscriber.Bus.FORGE)
public final class ClientVisualZoneHighlightRenderer {

    private static final float OUTLINE_R = 0.20F, OUTLINE_G = 0.90F, OUTLINE_B = 1.00F;
    private static final float HATCH_R = 0.75F, HATCH_G = 0.35F, HATCH_B = 0.95F, HATCH_A = 0.45F;
    private static final int MAX_RENDER_ZONES = 16;

    private ClientVisualZoneHighlightRenderer() {
    }

    @SubscribeEvent
    public static void onRenderLevelStage(final RenderLevelStageEvent event) {
        if (event.getStage() != RenderLevelStageEvent.Stage.AFTER_TRANSLUCENT_BLOCKS) {
            return;
        }
        final Minecraft mc = Minecraft.getInstance();
        if (mc.player == null || mc.level == null || !EditorPermissions.canUseEditor(mc.player)) {
            return;
        }
        final ItemStack main = mc.player.getMainHandItem();
        final ItemStack off = mc.player.getOffhandItem();
        final ItemStack wand = main.getItem() instanceof VisualConfiguratorItem ? main
                : (off.getItem() instanceof VisualConfiguratorItem ? off : ItemStack.EMPTY);
        if (wand.isEmpty()) {
            return;
        }
        final CompoundTag tag = wand.getTag();
        final Vec3 cam = event.getCamera().getPosition();
        final PoseStack poseStack = event.getPoseStack();
        boolean drew = false;

        if (tag != null && tag.contains("LinkedPos")
                && (!tag.contains("LinkedDim")
                        || tag.getString("LinkedDim").equals(mc.level.dimension().location().toString()))) {
            final BlockPos linked = BlockPos.of(tag.getLong("LinkedPos"));
            if (mc.level.getBlockEntity(linked) instanceof VisualFieldBlockEntity be) {
                drew = drawZones(poseStack, be, cam);
            }
        }

        if (!drew && mc.hitResult instanceof BlockHitResult blockHit
                && blockHit.getType() == HitResult.Type.BLOCK
                && mc.level.getBlockEntity(blockHit.getBlockPos()) instanceof VisualFieldBlockEntity be) {
            drawZones(poseStack, be, cam);
        }

        if (tag != null && tag.contains("Pos1") && mc.hitResult instanceof BlockHitResult blockHit
                && blockHit.getType() != HitResult.Type.MISS) {
            final BlockPos p1 = BlockPos.of(tag.getLong("Pos1"));
            final BlockPos p2 = blockHit.getBlockPos();
            final AABB preview = new AABB(
                    Math.min(p1.getX(), p2.getX()), Math.min(p1.getY(), p2.getY()), Math.min(p1.getZ(), p2.getZ()),
                    Math.max(p1.getX(), p2.getX()) + 1.0, Math.max(p1.getY(), p2.getY()) + 1.0,
                    Math.max(p1.getZ(), p2.getZ()) + 1.0);
            ClientZoneHighlightRenderer.drawZoneColored(
                    poseStack, preview, cam, true,
                    OUTLINE_R, OUTLINE_G, OUTLINE_B, HATCH_R, HATCH_G, HATCH_B, HATCH_A);
        }
    }

    private static boolean drawZones(final PoseStack poseStack, final VisualFieldBlockEntity be, final Vec3 cam) {
        boolean drew = false;
        int rendered = 0;
        for (final AmbientZone zone : be.getZoneSet().zones()) {
            if (rendered >= MAX_RENDER_ZONES) {
                break;
            }
            ClientZoneHighlightRenderer.drawZoneColored(
                    poseStack, zone.box(), cam, false,
                    OUTLINE_R, OUTLINE_G, OUTLINE_B, HATCH_R, HATCH_G, HATCH_B, HATCH_A);
            rendered++;
            drew = true;
        }
        return drew;
    }
}
