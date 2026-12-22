package com.physmod.ambient.client;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.Tesselator;
import com.mojang.blaze3d.vertex.VertexFormat;
import com.physmod.PhysMod;
import com.physmod.ambient.content.SoundConfiguratorItem;
import com.physmod.ambient.content.SoundPlayerBlockEntity;
import com.physmod.ambient.zone.AmbientZone;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.GameRenderer;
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
import org.joml.Matrix4f;

/**
 * Client-only precise zone outline for clients WITH the mod (round 3 B7) — a port of the original
 * CustomAmbient {@code AreaHighlightRenderer} to {@link RenderLevelStageEvent.Stage#AFTER_TRANSLUCENT_BLOCKS}.
 * DEBUG_LINES edges (lineWidth 2.8) plus a diagonal hatch on every face (like barrier blocks),
 * drawn through walls so mapmakers see the whole region. The server particle highlight
 * ({@code PlaybackEngine.maybeHighlightWand}) still runs for every wand holder; clients with the
 * mod get both (the lines dominate).
 *
 * <p>Reads only CLIENT state: the held wand's NBT ({@code LinkedPos}/{@code LinkedDim}/{@code Pos1})
 * and the client-synced {@link SoundPlayerBlockEntity} zones ({@code getUpdateTag} carries the full
 * zone NBT). No server interaction, no per-frame allocations beyond the vanilla vertex buffer.
 */
@Mod.EventBusSubscriber(modid = PhysMod.MOD_ID, value = Dist.CLIENT, bus = Mod.EventBusSubscriber.Bus.FORGE)
public final class ClientZoneHighlightRenderer {

    private static final float OUTLINE_R = 0.0F, OUTLINE_G = 1.0F, OUTLINE_B = 0.0F;
    private static final float HATCH_R = 0.35F, HATCH_G = 0.75F, HATCH_B = 0.45F, HATCH_A = 0.45F;
    /** CSG can produce up to 256 cuboids; cap rendered zones to bound the per-frame render load. */
    private static final int MAX_RENDER_ZONES = 16;
    /**
     * W1 (round 3 audit): hatch loops target ~128 diagonals per direction regardless of zone span.
     * Small zones keep the original 2-block spacing; a maxZoneSpan-sized face (4096+4096) steps by
     * 64 instead of 2, so the line count is O(1) in span (~12k DEBUG_LINES/frame worst case for all
     * 16 zones, was ~786k).
     */
    private static final int HATCH_TARGET_LINES = 128;

    private ClientZoneHighlightRenderer() {
    }

    @SubscribeEvent
    public static void onRenderLevelStage(final RenderLevelStageEvent event) {
        if (event.getStage() != RenderLevelStageEvent.Stage.AFTER_TRANSLUCENT_BLOCKS) {
            return;
        }
        final Minecraft mc = Minecraft.getInstance();
        if (mc.player == null || mc.level == null) {
            return;
        }
        final ItemStack main = mc.player.getMainHandItem();
        final ItemStack off = mc.player.getOffhandItem();
        final ItemStack wand = main.getItem() instanceof SoundConfiguratorItem ? main
                : (off.getItem() instanceof SoundConfiguratorItem ? off : ItemStack.EMPTY);
        if (wand.isEmpty()) {
            return;
        }
        final CompoundTag tag = wand.getTag();
        if (tag == null) {
            return;
        }
        final Vec3 cam = event.getCamera().getPosition();
        final PoseStack poseStack = event.getPoseStack();
        boolean drew = false;

        if (tag.contains("LinkedPos")
                && (!tag.contains("LinkedDim")
                        || tag.getString("LinkedDim").equals(mc.level.dimension().location().toString()))) {
            final BlockPos linked = BlockPos.of(tag.getLong("LinkedPos"));
            if (mc.level.getBlockEntity(linked) instanceof SoundPlayerBlockEntity be) {
                drew = drawZones(poseStack, be, cam);
            }
        }

        // Looking at a Sound Player while holding the wand shows its zones too (original behavior).
        if (!drew && mc.hitResult instanceof BlockHitResult blockHit
                && blockHit.getType() == HitResult.Type.BLOCK
                && mc.level.getBlockEntity(blockHit.getBlockPos()) instanceof SoundPlayerBlockEntity be) {
            drawZones(poseStack, be, cam);
        }

        // Wand preview: Pos1 set + looking at a block → the would-be zone (original behavior).
        if (tag.contains("Pos1") && mc.hitResult instanceof BlockHitResult blockHit
                && blockHit.getType() != HitResult.Type.MISS) {
            final BlockPos p1 = BlockPos.of(tag.getLong("Pos1"));
            final BlockPos p2 = blockHit.getBlockPos();
            final AABB preview = new AABB(
                    Math.min(p1.getX(), p2.getX()), Math.min(p1.getY(), p2.getY()), Math.min(p1.getZ(), p2.getZ()),
                    Math.max(p1.getX(), p2.getX()) + 1.0, Math.max(p1.getY(), p2.getY()) + 1.0,
                    Math.max(p1.getZ(), p2.getZ()) + 1.0);
            drawZone(poseStack, preview, cam, true);
        }
    }

    private static boolean drawZones(final PoseStack poseStack, final SoundPlayerBlockEntity be, final Vec3 cam) {
        boolean drew = false;
        int rendered = 0;
        for (final AmbientZone zone : be.getZoneSet().zones()) {
            if (rendered >= MAX_RENDER_ZONES) {
                break;
            }
            drawZone(poseStack, zone.box(), cam, false);
            rendered++;
            drew = true;
        }
        return drew;
    }

    /** Original drawZone: camera-relative DEBUG_LINES outline + diagonal face hatch, x-ray style. */
    private static void drawZone(final PoseStack poseStack, final AABB box,
                                 final Vec3 cam, final boolean preview) {
        drawZoneColored(poseStack, box, cam, preview,
                OUTLINE_R, OUTLINE_G, OUTLINE_B, HATCH_R, HATCH_G, HATCH_B, HATCH_A);
    }

    /**
     * Shared camera-relative x-ray 3D cuboid wireframe + diagonal face hatch renderer.
     * Reused by both Sound Player (green) and Visual Field (cyan-magenta) zone visualizers.
     */
    public static void drawZoneColored(final PoseStack poseStack, final AABB box, final Vec3 cam,
                                       final boolean preview,
                                       final float outR, final float outG, final float outB,
                                       final float hatchR, final float hatchG, final float hatchB,
                                       final float hatchA) {
        RenderSystem.enableBlend();
        RenderSystem.defaultBlendFunc();
        RenderSystem.disableDepthTest();
        RenderSystem.disableCull();
        RenderSystem.setShader(GameRenderer::getPositionColorShader);

        final float minX = (float) (box.minX - cam.x);
        final float minY = (float) (box.minY - cam.y);
        final float minZ = (float) (box.minZ - cam.z);
        final float maxX = (float) (box.maxX - cam.x);
        final float maxY = (float) (box.maxY - cam.y);
        final float maxZ = (float) (box.maxZ - cam.z);

        final int w = (int) (box.maxX - box.minX);
        final int h = (int) (box.maxY - box.minY);
        final int d = (int) (box.maxZ - box.minZ);

        // W1: adaptive hatch step per face pair — readable density, O(1) line count in zone span.
        final int stepWD = Math.max(2, (w + d) / HATCH_TARGET_LINES);
        final int stepWH = Math.max(2, (w + h) / HATCH_TARGET_LINES);
        final int stepDH = Math.max(2, (d + h) / HATCH_TARGET_LINES);

        final Matrix4f matrix = poseStack.last().pose();
        final Tesselator t = Tesselator.getInstance();
        final BufferBuilder b = t.getBuilder();

        // Outer outline (12 edges)
        RenderSystem.lineWidth(preview ? 2.0F : 2.8F);
        b.begin(VertexFormat.Mode.DEBUG_LINES, DefaultVertexFormat.POSITION_COLOR);
        line(b, matrix, minX, minY, minZ, maxX, minY, minZ, outR, outG, outB);
        line(b, matrix, maxX, minY, minZ, maxX, minY, maxZ, outR, outG, outB);
        line(b, matrix, maxX, minY, maxZ, minX, minY, maxZ, outR, outG, outB);
        line(b, matrix, minX, minY, maxZ, minX, minY, minZ, outR, outG, outB);
        line(b, matrix, minX, maxY, minZ, maxX, maxY, minZ, outR, outG, outB);
        line(b, matrix, maxX, maxY, minZ, maxX, maxY, maxZ, outR, outG, outB);
        line(b, matrix, maxX, maxY, maxZ, minX, maxY, maxZ, outR, outG, outB);
        line(b, matrix, minX, maxY, maxZ, minX, maxY, minZ, outR, outG, outB);
        line(b, matrix, minX, minY, minZ, minX, maxY, minZ, outR, outG, outB);
        line(b, matrix, maxX, minY, minZ, maxX, maxY, minZ, outR, outG, outB);
        line(b, matrix, maxX, minY, maxZ, maxX, maxY, maxZ, outR, outG, outB);
        line(b, matrix, minX, minY, maxZ, minX, maxY, maxZ, outR, outG, outB);
        t.end();

        // Diagonal hatch on each face (like barrier blocks)
        RenderSystem.lineWidth(1.2F);
        b.begin(VertexFormat.Mode.DEBUG_LINES, DefaultVertexFormat.POSITION_COLOR);

        // Bottom / top faces — diagonals in the XZ plane
        for (int yFace = 0; yFace < 2; yFace++) {
            final float y = yFace == 0 ? minY : maxY;
            for (int i = 0; i < w + d; i += stepWD) { // "\" direction
                float sx = minX + i;
                float sz = minZ;
                if (sx > maxX) { sz += sx - maxX; sx = maxX; }
                float ex = sx - d;
                float ez = sz + d;
                if (ez > maxZ) { ex += ez - maxZ; ez = maxZ; }
                if (ex < minX) { sz -= minX - ex; ex = minX; }
                if (sx >= minX && sz >= minZ && ex <= maxX && ez <= maxZ && sx >= ex) {
                    hatch(b, matrix, sx, y, sz, ex, y, ez, hatchR, hatchG, hatchB, hatchA);
                }
            }
            for (int i = 0; i < w + d; i += stepWD) { // "/" direction
                float sx = maxX - i;
                float sz = minZ;
                if (sx < minX) { sz += minX - sx; sx = minX; }
                float ex = sx + d;
                float ez = sz + d;
                if (ez > maxZ) { ex -= ez - maxZ; ez = maxZ; }
                if (ex > maxX) { sz -= ex - maxX; ex = maxX; }
                if (sx <= maxX && sz >= minZ && ex >= minX && ez <= maxZ && sx <= ex) {
                    hatch(b, matrix, sx, y, sz, ex, y, ez, hatchR, hatchG, hatchB, hatchA);
                }
            }
        }

        // Front / back faces — diagonals in the XY plane
        for (int zFace = 0; zFace < 2; zFace++) {
            final float z = zFace == 0 ? minZ : maxZ;
            for (int i = 0; i < w + h; i += stepWH) {
                float sx = minX + i;
                float sy = minY;
                if (sx > maxX) { sy += sx - maxX; sx = maxX; }
                float ex = sx - h;
                float ey = sy + h;
                if (ey > maxY) { ex += ey - maxY; ey = maxY; }
                if (ex < minX) { sy -= minX - ex; ex = minX; }
                if (sx >= minX && sy >= minY && ex <= maxX && ey <= maxY && sx >= ex) {
                    hatch(b, matrix, sx, sy, z, ex, ey, z, hatchR, hatchG, hatchB, hatchA);
                }
            }
            for (int i = 0; i < w + h; i += stepWH) {
                float sx = maxX - i;
                float sy = minY;
                if (sx < minX) { sy += minX - sx; sx = minX; }
                float ex = sx + h;
                float ey = sy + h;
                if (ey > maxY) { ex -= ey - maxY; ey = maxY; }
                if (ex > maxX) { sy -= ex - maxX; ex = maxX; }
                if (sx <= maxX && sy >= minY && ex >= minX && ey <= maxY && sx <= ex) {
                    hatch(b, matrix, sx, sy, z, ex, ey, z, hatchR, hatchG, hatchB, hatchA);
                }
            }
        }

        // Left / right faces — diagonals in the YZ plane
        for (int xFace = 0; xFace < 2; xFace++) {
            final float x = xFace == 0 ? minX : maxX;
            for (int i = 0; i < d + h; i += stepDH) {
                float sz = minZ + i;
                float sy = minY;
                if (sz > maxZ) { sy += sz - maxZ; sz = maxZ; }
                float ez = sz - h;
                float ey = sy + h;
                if (ey > maxY) { ez += ey - maxY; ey = maxY; }
                if (ez < minZ) { sy -= minZ - ez; ez = minZ; }
                if (sz >= minZ && sy >= minY && ez <= maxZ && ey <= maxY && sz >= ez) {
                    hatch(b, matrix, x, sy, sz, x, ey, ez, hatchR, hatchG, hatchB, hatchA);
                }
            }
            for (int i = 0; i < d + h; i += stepDH) {
                float sz = maxZ - i;
                float sy = minY;
                if (sz < minZ) { sy += minZ - sz; sz = minZ; }
                float ez = sz + h;
                float ey = sy + h;
                if (ey > maxY) { ez -= ey - maxY; ey = maxY; }
                if (ez > maxZ) { sy -= ez - maxZ; ez = maxZ; }
                if (sz <= maxZ && sy >= minY && ez >= minZ && ey <= maxY && sz <= ez) {
                    hatch(b, matrix, x, sy, sz, x, ey, ez, hatchR, hatchG, hatchB, hatchA);
                }
            }
        }
        t.end();

        RenderSystem.lineWidth(1.0F);
        RenderSystem.enableCull();
        RenderSystem.enableDepthTest();
        RenderSystem.disableBlend();
    }

    private static void line(final BufferBuilder b, final Matrix4f m,
                             final float x1, final float y1, final float z1,
                             final float x2, final float y2, final float z2,
                             final float r, final float g, final float bl) {
        b.vertex(m, x1, y1, z1).color(r, g, bl, 1.0F).endVertex();
        b.vertex(m, x2, y2, z2).color(r, g, bl, 1.0F).endVertex();
    }

    private static void hatch(final BufferBuilder b, final Matrix4f m,
                              final float x1, final float y1, final float z1,
                              final float x2, final float y2, final float z2,
                              final float r, final float g, final float bl, final float a) {
        b.vertex(m, x1, y1, z1).color(r, g, bl, a).endVertex();
        b.vertex(m, x2, y2, z2).color(r, g, bl, a).endVertex();
    }
}