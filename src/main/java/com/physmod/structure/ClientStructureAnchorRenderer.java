package com.physmod.structure;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.Tesselator;
import com.mojang.blaze3d.vertex.VertexFormat;
import com.physmod.PhysMod;
import com.physmod.registry.ModItems;
import com.physmod.structure.client.AnchorConnectorGizmoScreen;
import com.physmod.structure.client.AnchorEditorScreen;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.Item;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.client.event.RenderLevelStageEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;
import org.joml.Matrix4f;

/**
 * Client-only 3D x-ray wireframe visualizer for invisible {@link StructureAnchorBlock} blocks.
 *
 * <p>Whenever the local player holds {@link ModItems#STRUCTURE_ANCHOR} or {@link ModItems#STRUCTURE_WAND}
 * in main hand or offhand (in either Creative or Survival so builders and testers can immediately
 * locate placed anchors), OR while the anchor editor / connector gizmo screen is open, scans
 * loaded chunks within a 3-chunk (48-block) radius and draws a role-colored outer frame
 * (ROOT magenta / LANDMARK gold), inner core cube, horizontal
 * {@link StructureAnchorBlock#FACING} directional arrow, every composite bounds box outline, and
 * a direction arrow per connector (lime = ROLLABLE joint, orange = ALIGNED joint). The connector
 * selected in the editor / dragged in the gizmo gets a gold highlight cube + anchor link line,
 * and its arrow follows the live (unsaved) gizmo offset.
 */
@Mod.EventBusSubscriber(modid = PhysMod.MOD_ID, value = Dist.CLIENT, bus = Mod.EventBusSubscriber.Bus.FORGE)
public final class ClientStructureAnchorRenderer {

    private static final int CHUNK_SCAN_RADIUS = 3;
    private static final double MAX_RENDER_DIST_SQ = 48.0d * 48.0d;

    // Outer frame: vibrant magenta (ROOT role)
    private static final float OUTER_R = 0.95F;
    private static final float OUTER_G = 0.25F;
    private static final float OUTER_B = 0.95F;
    private static final float OUTER_A = 0.95F;

    // Outer frame: bright gold (LANDMARK role)
    private static final float LANDMARK_R = 1.00F;
    private static final float LANDMARK_G = 0.82F;
    private static final float LANDMARK_B = 0.18F;

    // Composite bounds boxes: cyan
    private static final float BOUNDS_R = 0.35F;
    private static final float BOUNDS_G = 0.90F;
    private static final float BOUNDS_B = 1.00F;
    private static final float BOUNDS_A = 0.85F;

    // Connector arrows: lime (ROLLABLE) / orange (ALIGNED)
    private static final float CONN_ROLL_R = 0.40F;
    private static final float CONN_ROLL_G = 1.00F;
    private static final float CONN_ROLL_B = 0.40F;
    private static final float CONN_ALIGN_R = 1.00F;
    private static final float CONN_ALIGN_G = 0.60F;
    private static final float CONN_ALIGN_B = 0.20F;

    // Inner core: bright gold
    private static final float CORE_R = 1.00F;
    private static final float CORE_G = 0.82F;
    private static final float CORE_B = 0.18F;
    private static final float CORE_A = 1.00F;

    // Facing arrow: luminous white-gold
    private static final float ARROW_R = 1.00F;
    private static final float ARROW_G = 0.96F;
    private static final float ARROW_B = 0.55F;
    private static final float ARROW_A = 1.00F;

    private ClientStructureAnchorRenderer() {
    }

    @SubscribeEvent
    public static void onRenderLevelStage(final RenderLevelStageEvent event) {
        if (event.getStage() != RenderLevelStageEvent.Stage.AFTER_TRANSLUCENT_BLOCKS) {
            return;
        }
        final Minecraft mc = Minecraft.getInstance();
        final Player player = mc.player;
        final ClientLevel level = mc.level;
        if (player == null || level == null) {
            return;
        }
        final Item anchorItem = ModItems.STRUCTURE_ANCHOR.get();
        final Item wandItem = ModItems.STRUCTURE_WAND.get();
        // Playtest: keep anchors visible while the editor / connector gizmo is open even if the
        // player is not holding the anchor item or wand.
        final boolean editorOpen = mc.screen instanceof AnchorEditorScreen
                || mc.screen instanceof AnchorConnectorGizmoScreen;
        if (!editorOpen
                && !player.getMainHandItem().is(anchorItem) && !player.getOffhandItem().is(anchorItem)
                && !player.getMainHandItem().is(wandItem) && !player.getOffhandItem().is(wandItem)) {
            return;
        }

        // Focused connector (editor selection / gizmo drag) for the gold highlight + live offset.
        BlockPos focusPos = null;
        int focusIndex = -1;
        Vec3 focusLive = null;
        if (mc.screen instanceof AnchorConnectorGizmoScreen gizmoScreen) {
            focusPos = gizmoScreen.anchorPos();
            focusIndex = gizmoScreen.connectorIndex();
            focusLive = gizmoScreen.liveConnectorWorldPos();
        } else if (mc.screen instanceof AnchorEditorScreen editorScreen) {
            focusPos = editorScreen.anchorPos();
            focusIndex = editorScreen.selectedConnectorIndex();
        }

        // L2 (v0.1.44 audit): no per-frame ChunkPos allocation — derive chunk coords directly.
        final int centerCx = player.getBlockX() >> 4;
        final int centerCz = player.getBlockZ() >> 4;
        final double px = player.getX();
        final double py = player.getY();
        final double pz = player.getZ();

        final Vec3 cam = event.getCamera().getPosition();
        final PoseStack poseStack = event.getPoseStack();
        final Matrix4f matrix = poseStack.last().pose();

        boolean started = false;
        Tesselator tesselator = null;
        BufferBuilder builder = null;

        try {
            for (int cx = centerCx - CHUNK_SCAN_RADIUS; cx <= centerCx + CHUNK_SCAN_RADIUS; cx++) {
                for (int cz = centerCz - CHUNK_SCAN_RADIUS; cz <= centerCz + CHUNK_SCAN_RADIUS; cz++) {
                    final LevelChunk chunk = level.getChunkSource().getChunkNow(cx, cz);
                    if (chunk == null || chunk.getBlockEntities().isEmpty()) {
                        continue;
                    }
                    for (final BlockEntity be : chunk.getBlockEntities().values()) {
                        if (!(be instanceof StructureAnchorBlockEntity anchor)) {
                            continue;
                        }
                        final BlockPos pos = be.getBlockPos();
                        final double dx = (pos.getX() + 0.5d) - px;
                        final double dy = (pos.getY() + 0.5d) - py;
                        final double dz = (pos.getZ() + 0.5d) - pz;
                        if (dx * dx + dy * dy + dz * dz > MAX_RENDER_DIST_SQ) {
                            continue;
                        }

                        if (!started) {
                            RenderSystem.enableBlend();
                            RenderSystem.defaultBlendFunc();
                            RenderSystem.disableDepthTest();
                            RenderSystem.disableCull();
                            RenderSystem.setShaderColor(1.0F, 1.0F, 1.0F, 1.0F);
                            RenderSystem.setShader(GameRenderer::getPositionColorShader);
                            RenderSystem.lineWidth(2.4F);
                            tesselator = Tesselator.getInstance();
                            builder = tesselator.getBuilder();
                            builder.begin(VertexFormat.Mode.DEBUG_LINES, DefaultVertexFormat.POSITION_COLOR);
                            started = true;
                        }

                        final float bx = (float) (pos.getX() - cam.x);
                        final float by = (float) (pos.getY() - cam.y);
                        final float bz = (float) (pos.getZ() - cam.z);

                        // Outer frame (0.02..0.98), role-colored: ROOT magenta / LANDMARK gold
                        final boolean landmark = anchor.getRole() == AnchorRole.LANDMARK;
                        drawBox(builder, matrix,
                                bx + 0.02F, by + 0.02F, bz + 0.02F,
                                bx + 0.98F, by + 0.98F, bz + 0.98F,
                                landmark ? LANDMARK_R : OUTER_R,
                                landmark ? LANDMARK_G : OUTER_G,
                                landmark ? LANDMARK_B : OUTER_B,
                                OUTER_A);

                        // Inner core (0.25..0.75)
                        drawBox(builder, matrix,
                                bx + 0.25F, by + 0.25F, bz + 0.25F,
                                bx + 0.75F, by + 0.75F, bz + 0.75F,
                                CORE_R, CORE_G, CORE_B, CORE_A);

                        // Directional facing arrow indicating StructureAnchorBlock.FACING
                        final BlockState state = be.getBlockState();
                        final Direction facing = state.hasProperty(StructureAnchorBlock.FACING)
                                ? state.getValue(StructureAnchorBlock.FACING)
                                : Direction.NORTH;
                        drawDirectionArrow(builder, matrix, bx + 0.5F, by + 0.5F, bz + 0.5F, facing,
                                ARROW_R, ARROW_G, ARROW_B, ARROW_A);

                        // Composite multi-box bounds outlines (world-space AABBs, mapgen 13.1)
                        for (final AABB box : anchor.getBoundsBoxes()) {
                            drawBox(builder, matrix,
                                    (float) (box.minX - cam.x), (float) (box.minY - cam.y), (float) (box.minZ - cam.z),
                                    (float) (box.maxX - cam.x), (float) (box.maxY - cam.y), (float) (box.maxZ - cam.z),
                                    BOUNDS_R, BOUNDS_G, BOUNDS_B, BOUNDS_A);
                        }

                        // Connector direction arrows at anchor center + relative offset
                        int connIdx = 0;
                        for (final StructureAnchorBlockEntity.Connector c : anchor.getConnectors()) {
                            final Direction dir = Direction.from3DDataValue(Mth.clamp(c.direction, 0, 5));
                            final boolean aligned = c.joint == StructureAnchorBlockEntity.JOINT_ALIGNED;
                            final boolean focused = focusPos != null && pos.equals(focusPos) && connIdx == focusIndex;
                            double ox = bx + 0.5d + c.relOffsetX;
                            double oy = by + 0.5d + c.relOffsetY;
                            double oz = bz + 0.5d + c.relOffsetZ;
                            if (focused && focusLive != null) {
                                // Live gizmo drag preview: arrow follows the unsaved offset.
                                ox = focusLive.x - cam.x;
                                oy = focusLive.y - cam.y;
                                oz = focusLive.z - cam.z;
                            }
                            if (focused) {
                                // Gold link line anchor center -> connector + highlight cube.
                                line(builder, matrix, bx + 0.5F, by + 0.5F, bz + 0.5F,
                                        (float) ox, (float) oy, (float) oz, 1.0F, 0.85F, 0.30F, 0.9F);
                                drawBox(builder, matrix,
                                        (float) (ox - 0.14d), (float) (oy - 0.14d), (float) (oz - 0.14d),
                                        (float) (ox + 0.14d), (float) (oy + 0.14d), (float) (oz + 0.14d),
                                        1.0F, 0.90F, 0.35F, 1.0F);
                            }
                            drawDirectionArrow(builder, matrix,
                                    (float) ox, (float) oy, (float) oz,
                                    dir,
                                    aligned ? CONN_ALIGN_R : CONN_ROLL_R,
                                    aligned ? CONN_ALIGN_G : CONN_ROLL_G,
                                    aligned ? CONN_ALIGN_B : CONN_ROLL_B,
                                    1.0F);
                            connIdx++;
                        }
                    }
                }
            }
        } finally {
            if (started) {
                try {
                    tesselator.end();
                } catch (final RuntimeException ignored) {
                    // A broken builder must not skip the GL state restore below.
                }
                RenderSystem.lineWidth(1.0F);
                // L2 (v0.1.44 audit): restore shader color + shader so a mid-draw exception can
                // never leak our white/positionColor state into subsequent vanilla rendering.
                RenderSystem.setShaderColor(1.0F, 1.0F, 1.0F, 1.0F);
                RenderSystem.setShader(GameRenderer::getPositionShader);
                RenderSystem.enableCull();
                RenderSystem.enableDepthTest();
                RenderSystem.disableBlend();
            }
        }
    }

    private static void drawBox(
            final BufferBuilder b, final Matrix4f m,
            final float minX, final float minY, final float minZ,
            final float maxX, final float maxY, final float maxZ,
            final float r, final float g, final float bl, final float a
    ) {
        // Bottom face
        line(b, m, minX, minY, minZ, maxX, minY, minZ, r, g, bl, a);
        line(b, m, maxX, minY, minZ, maxX, minY, maxZ, r, g, bl, a);
        line(b, m, maxX, minY, maxZ, minX, minY, maxZ, r, g, bl, a);
        line(b, m, minX, minY, maxZ, minX, minY, minZ, r, g, bl, a);
        // Top face
        line(b, m, minX, maxY, minZ, maxX, maxY, minZ, r, g, bl, a);
        line(b, m, maxX, maxY, minZ, maxX, maxY, maxZ, r, g, bl, a);
        line(b, m, maxX, maxY, maxZ, minX, maxY, maxZ, r, g, bl, a);
        line(b, m, minX, maxY, maxZ, minX, maxY, minZ, r, g, bl, a);
        // Vertical pillars
        line(b, m, minX, minY, minZ, minX, maxY, minZ, r, g, bl, a);
        line(b, m, maxX, minY, minZ, maxX, maxY, minZ, r, g, bl, a);
        line(b, m, maxX, minY, maxZ, maxX, maxY, maxZ, r, g, bl, a);
        line(b, m, minX, minY, maxZ, minX, maxY, maxZ, r, g, bl, a);
    }

    /** 3D direction arrow (shaft + two wings); vertical directions use the X axis for the wings. */
    private static void drawDirectionArrow(
            final BufferBuilder b, final Matrix4f m,
            final float cx, final float cy, final float cz,
            final Direction dir,
            final float r, final float g, final float bl, final float a
    ) {
        final float fx = dir.getStepX();
        final float fy = dir.getStepY();
        final float fz = dir.getStepZ();
        // Perpendicular vector for arrowhead wings
        final float px;
        final float py;
        final float pz;
        if (dir.getAxis() == Direction.Axis.Y) {
            px = 1.0F;
            py = 0.0F;
            pz = 0.0F;
        } else {
            px = -fz;
            py = 0.0F;
            pz = fx;
        }

        final float tipX = cx + fx * 0.46F;
        final float tipY = cy + fy * 0.46F;
        final float tipZ = cz + fz * 0.46F;
        final float wingBaseX = cx + fx * 0.28F;
        final float wingBaseY = cy + fy * 0.28F;
        final float wingBaseZ = cz + fz * 0.28F;

        // Shaft from center to tip
        line(b, m, cx, cy, cz, tipX, tipY, tipZ, r, g, bl, a);
        // Left & right arrowhead wings
        line(b, m, tipX, tipY, tipZ, wingBaseX + px * 0.14F, wingBaseY + py * 0.14F, wingBaseZ + pz * 0.14F,
                r, g, bl, a);
        line(b, m, tipX, tipY, tipZ, wingBaseX - px * 0.14F, wingBaseY - py * 0.14F, wingBaseZ - pz * 0.14F,
                r, g, bl, a);
    }

    private static void line(
            final BufferBuilder b, final Matrix4f m,
            final float x1, final float y1, final float z1,
            final float x2, final float y2, final float z2,
            final float r, final float g, final float bl, final float a
    ) {
        b.vertex(m, x1, y1, z1).color(r, g, bl, a).endVertex();
        b.vertex(m, x2, y2, z2).color(r, g, bl, a).endVertex();
    }
}
