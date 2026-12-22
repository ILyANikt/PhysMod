package com.physmod.client.rope;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.math.Axis;
import com.physmod.PhysMod;
import com.physmod.config.PhysModServerConfig;
import com.physmod.content.rope.RopeHolderBlock;
import com.physmod.content.rope.RopeWinchDrive;
import com.physmod.physics.VsBridge;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.blockentity.BlockEntityRenderer;
import net.minecraft.client.renderer.blockentity.BlockEntityRendererProvider;
import net.minecraft.client.renderer.texture.MissingTextureAtlasSprite;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.resources.model.BakedModel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.util.Mth;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;
import org.joml.Matrix4dc;
import org.joml.Quaternionf;
import org.joml.Vector3d;
import org.valkyrienskies.core.api.ships.ClientShip;
import org.valkyrienskies.core.api.ships.Ship;

import java.util.function.Function;

/**
 * Rope strand renderer (Phase 3), registered for both holder block entity types. Renders:
 * <ul>
 *   <li>the rope body as a textured quad strip along a Catmull-Rom spline through the temporally
 *       interpolated snapshot nodes (R4 bug 1: 6 subdivisions per segment, continuous
 *       parallel-transported side vector — no per-segment camera cross, no sawtooth/twist;
 *       partial model {@code rope.json} supplies the texture layout; width 3/16 block);</li>
 *   <li>knots (partial model {@code knot.json}) at INTERNAL nodes only ({@code i > 1}, R4 bug 3 —
 *       the original masks segment joints this way); NO endpoint knots at the anchors;</li>
 *   <li>the wound coil (partial model {@code rope_coil.json}) on the DRIVING winch — owner or END
 *       holder (W6) — scrolling with the paid-out length (bug 3).</li>
 * </ul>
 *
 * <p><b>Ship awareness (bug 5):</b> endpoint anchors are re-resolved EVERY FRAME through
 * {@link ClientShip#getRenderTransform()} (interpolated render pose; the lookup itself uses only
 * API identical in VS 2.3 and 2.4), so the rope ends follow moving ships smoothly between server
 * snapshots while interior nodes interpolate in world space. When the OWNER holder sits on a ship,
 * VS2 renders its BER inside the ship render pass with the ship-to-world transform already applied
 * to the pose stack; all world-space geometry is therefore transformed back into ship-local space
 * through {@code getRenderTransform().getWorldToShip()} (the original Sable
 * {@code containingPose.transformPositionInverse} + conjugate orientation), and knots are rotated
 * by the conjugate ship rotation. This makes phys-to-phys ropes render exactly like static ones —
 * the client strand registry is keyed by holder position and never depends on resolving the owner
 * BE in the main world.
 *
 * <p><b>Atlas discipline (bug 3):</b> baked partial models (coil, knot) carry BLOCK-ATLAS UVs, so
 * they are rendered with {@link RenderType#solid()} (block atlas bound) — never with a standalone
 * texture RenderType, which would sample the wrong atlas region (the brown-rectangle bug). The
 * coil scroll remaps UVs from the {@code winch_coil} sprite to the {@code winch_coil_scroll} sprite
 * (stitched via the stitch-only partial model {@code winch_coil_scroll.json} registered in
 * {@link ClientRopeSetup}) with the original {@code AbstractPulleyRenderer.scrollCoil} math. Only
 * the manual quad strip uses a standalone texture ({@code rope_particle.png}) with its own
 * texture-space UVs — a consistent UV space.
 *
 * <p>The render bounding box is inflated to the maximum rope range and off-screen rendering is
 * enabled, because a strand can extend far beyond its owner block's chunk.
 */
public class RopeBlockEntityRenderer implements BlockEntityRenderer<BlockEntity> {
    private static final ResourceLocation ROPE_TEXTURE = PhysMod.id("textures/block/rope_particle.png");
    /** Block-atlas sprite names (no textures/ prefix, no .png) of the coil SpriteShift pair. */
    private static final ResourceLocation COIL_SPRITE = PhysMod.id("block/rope_winch/winch_coil");
    private static final ResourceLocation COIL_SCROLL_SPRITE = PhysMod.id("block/rope_winch/winch_coil_scroll");
    /** Partial models baked via ModelEvent.RegisterAdditional (no blockstate of their own). */
    public static final ResourceLocation KNOT_MODEL = PhysMod.id("block/rope/knot");
    public static final ResourceLocation COIL_MODEL = PhysMod.id("block/rope_winch/rope_coil");
    /** Kinetic drive axle (bug 4): oak_log-textured shaft stub spun about the drum axis when Create
     *  supplies rotation. Baked via RegisterAdditional like the other partials. */
    public static final ResourceLocation SHAFT_MODEL = PhysMod.id("block/rope_winch/axis");

    /** Half of the 3/16-block rope segment width (matches rope.json). */
    private static final float HALF_WIDTH = 0.09375f;
    /** Rope texture U range of the segment sides (rope.json: x 6..9 of 16). */
    private static final float U0 = 6.0f / 16.0f;
    private static final float U1 = 9.0f / 16.0f;
    /** Per-frame smoothing factor for the winch COIL SCROLL only. R4 (bug 1): rope nodes no longer
     *  use a frame-rate-dependent chase — they are temporally interpolated between snapshots. */
    private static final float SMOOTHING = 0.5f;
    /** R4 (bug 1b): Catmull-Rom subdivisions per rope segment (4-8 range; 6 balances smoothness
     *  against vertex count — at most rope.maxLength segments * 6 + 1 samples per strand; round 4
     *  raised maxLength 40→128, i.e. ≤769 samples at the default, scratch arrays grow on demand). */
    private static final int SPLINE_SUBDIV = 6;
    /** R4: degenerate-tangent guard. */
    private static final double SPLINE_EPS = 1.0e-8;

    /** Render-thread scratch vectors (BER instances are singletons per type, render thread only).
     *  S1: hoisted per-frame allocations (anchor transform, knot conjugate) into fields. */
    private final Vector3d scratchNode = new Vector3d();
    private final Vector3d scratchCamera = new Vector3d();
    private final Vector3d scratchAnchor = new Vector3d();
    private final Quaternionf scratchKnotRotation = new Quaternionf();
    /** R4: spline sample scratch (grown on demand, never per-frame): world-space positions (for
     *  light sampling, W4), draw-space positions (origin-relative, ship-local when ship-mounted),
     *  and the parallel-transported unit side vector per sample. */
    private float[] splineWorld = new float[0];
    private float[] splineDraw = new float[0];
    private float[] splineSide = new float[0];

    public RopeBlockEntityRenderer(final BlockEntityRendererProvider.Context context) {
    }

    @Override
    public void render(
            final BlockEntity be, final float partialTick, final PoseStack pose,
            final MultiBufferSource buffer, final int light, final int overlay
    ) {
        if (!(be.getLevel() instanceof ClientLevel level)) {
            return;
        }
        final ClientRopeManager.ClientStrand strand = ClientRopeManager.getByOwner(be.getBlockPos());

        // Wound coil on the DRIVING winch (visual only), scrolling with the paid-out length.
        // W6: resolve through the holder index, not ownership — an END-holder winch drives the
        // strand too and must show its coil (getByOwner only matches the START holder). The rope
        // body below stays owner-only so both holders never double-draw the same strand.
        if (be instanceof RopeWinchDrive winch) {
            final ClientRopeManager.ClientStrand coilStrand = ClientRopeManager.getByHolder(be.getBlockPos());
            if (coilStrand != null) {
                coilStrand.scrollRender += (float) (coilStrand.scrollTarget - coilStrand.scrollRender) * SMOOTHING;
                if (Math.abs(coilStrand.scrollTarget - coilStrand.scrollRender) < 1.0e-4) {
                    coilStrand.scrollRender = (float) coilStrand.scrollTarget;
                }
                renderCoil(be, coilStrand, pose, buffer, light, overlay);
            }
            // Bug 4: kinetic drive axle — spins with the Create rotation (angle from speed, like
            // Create's getAngleForTe). The coil scroll above already follows the kinetic length
            // deltas, so both visuals stay in sync with the driven winch.
            if (winch.isKinetic()) {
                renderShaft(be, winch.getRotationSpeed(), partialTick, pose, buffer, light, overlay);
            }
        }
        if (strand == null || strand.nodeCount() < 2) {
            return;
        }

        // Bug 5: when the owner holder is on a ship, VS2 renders this BER with the ship-to-world
        // render transform already on the pose stack → all geometry must be ship-local.
        final Ship ownerShipRaw = VsBridge.getShipAt(level, be.getBlockPos()).orElse(null);
        final ClientShip ownerShip = ownerShipRaw instanceof ClientShip clientShip ? clientShip : null;

        // Live anchors from the interpolated ship render transforms (or identity in the world).
        // A null result means the endpoint's ship is not resolvable client-side this frame; in that
        // case we keep the last successful render anchor instead of misreading shipyard coords as
        // world space (which would draw a giant quad across the map).
        final Vec3 anchorA = resolveAnchor(level, strand.owner, strand.shipIdA, strand.anchorA);
        final Vec3 anchorB = resolveAnchor(level, strand.end, strand.shipIdB, strand.anchorB);

        // R4 (bug 1a): TEMPORAL interpolation between time-stamped snapshots at gameTime+partialTick-1
        // (frame-rate independent, original ClientRopeStrand.tickInterpolation semantics) — replaces
        // the old per-frame SMOOTHING chase that zigzagged at low/uneven frame rates. Then re-pin the
        // ends to the live anchors every frame (ships move between snapshots; an unresolved ship keeps
        // its last render end instead of misreading shipyard coords as world space).
        final float[] render = strand.render;
        final int n = strand.nodeCount();
        strand.interpolate(level.getGameTime() + partialTick - 1.0, render);
        if (anchorA != null) {
            render[0] = (float) anchorA.x; render[1] = (float) anchorA.y; render[2] = (float) anchorA.z;
        }
        if (anchorB != null) {
            render[(n - 1) * 3] = (float) anchorB.x;
            render[(n - 1) * 3 + 1] = (float) anchorB.y;
            render[(n - 1) * 3 + 2] = (float) anchorB.z;
        }

        // Camera and knot orientation; transformed into the owner ship's local space when the owner
        // is ship-mounted (inverse render pose, original semantics). The rope BODY and the KNOTS are
        // both drawn from the spline samples (splineDraw) that renderRopeBody transforms into this
        // same draw-space, so no separate per-node ship-local array is needed anymore.
        Vec3 cameraPos = Minecraft.getInstance().gameRenderer.getMainCamera().getPosition();
        Quaternionf knotRotation = null;
        Matrix4dc worldToShip = null;
        if (ownerShipRaw != null) {
            // S4: prefer the interpolated ClientShip render transform; a non-ClientShip lookup
            // result still means the holder is ship-mounted (the pose stack carries the ship pose),
            // so fall back to the inverse GAME transform instead of treating the geometry as
            // world-local under it (which drew a garbage frame).
            worldToShip = ownerShip != null
                    ? ownerShip.getRenderTransform().getWorldToShip()
                    : ownerShipRaw.getWorldToShip();
            scratchCamera.set(cameraPos.x, cameraPos.y, cameraPos.z);
            worldToShip.transformPosition(scratchCamera, scratchCamera);
            cameraPos = new Vec3(scratchCamera.x, scratchCamera.y, scratchCamera.z);
            // Original: orientation.premul(conjugate(containingPose.orientation)) — keep the knot
            // cube world-axis-aligned while its position lives in ship space. S4 fallback: the
            // rotation of the inverse (worldToShip) matrix IS the conjugate ship-to-world rotation.
            knotRotation = ownerShip != null
                    ? scratchKnotRotation.set(ownerShip.getRenderTransform().getShipToWorldRotation()).conjugate()
                    : worldToShip.getUnnormalizedRotation(scratchKnotRotation);
        }

        final Vec3 origin = Vec3.atLowerCornerOf(be.getBlockPos());
        final Vec3 camera = cameraPos.subtract(origin);
        final VertexConsumer consumer = buffer.getBuffer(RenderType.entityCutoutNoCull(ROPE_TEXTURE));
        final PoseStack.Pose last = pose.last();

        // R4 (bug 1b): Catmull-Rom spline through the interpolated nodes with a continuous,
        // parallel-transported side vector (no per-segment camera cross → no sawtooth/twist).
        renderRopeBody(level, render, n, worldToShip, origin, camera, consumer, last, light, overlay);

        // R4 (bug 3): knots at INTERNAL nodes only (i > 1), masking segment joints like the original.
        // Endpoint knots are GONE — no more cubes hanging over the anchors (the old holderPresent
        // gate could keep one alive forever in an unloaded chunk). Knot lifetime now follows the
        // strand itself: removal packet + ClientRopeManager.removeByHolder / pruneMissingHolders.
        // Round 4 (bug 1): knotSpacing=1 (default) draws every internal node = original parity;
        // raising it thins the knots (deliberate deviation, config-driven, synced to all clients).
        // Knot-on-ribbon fix: the rope BODY is a Catmull-Rom spline (splineDraw), not the raw nodes.
        // Position each knot at the spline SAMPLE corresponding to its node (sample index
        // i*SPLINE_SUBDIV — the t=1 end of segment i-1, which the interpolating spline evaluates to
        // that node) so the cube lies exactly ON the rendered ribbon under any bend/slack/pay-out,
        // instead of drifting off it when the spline and the raw node positions diverge. splineDraw
        // is already origin-relative draw-space (ship-local when ship-mounted), same space as the body.
        final int knotSpacing = Math.max(1, PhysModServerConfig.getRopeKnotSpacing());
        for (int i = 2; i < n - 1; i++) {
            if ((i - 2) % knotSpacing != 0) {
                continue;
            }
            final int so = i * SPLINE_SUBDIV * 3;
            renderKnot(splineDraw[so], splineDraw[so + 1], splineDraw[so + 2],
                    pose, buffer, be.getBlockState(), light, overlay, knotRotation);
        }
    }

    /**
     * R4 (bug 1b): rope body as a quad strip along a Catmull-Rom spline through the interpolated
     * render nodes ({@link #SPLINE_SUBDIV} samples per segment, clamped control points at the ends).
     * The ribbon side vector is PARALLEL-TRANSPORTED along the tangent — each sample's side is the
     * previous side rotated by the minimal rotation taking the previous tangent onto the current one
     * (Rodrigues), then re-orthogonalized and renormalized. The old per-segment camera cross flipped
     * whenever the camera direction crossed a segment's tangent plane, producing the sawtooth/twist;
     * transport keeps the frame continuous along the whole rope. The initial side is camera-facing;
     * all lighting normals are UNIT vectors (W1), HALF_WIDTH scales only the vertex offsets.
     *
     * <p>Light is sampled in WORLD space (W4); geometry is emitted in draw space (ship-local when the
     * owner is ship-mounted). Catmull-Rom is an affine combination of its control points, so splining
     * in world space and transforming the samples through the rigid ship pose is exact.
     */
    private void renderRopeBody(
            final ClientLevel level, final float[] render, final int n,
            @Nullable final Matrix4dc worldToShip,
            final Vec3 origin, final Vec3 camera,
            final VertexConsumer consumer, final PoseStack.Pose last,
            final int light, final int overlay
    ) {
        final int samples = (n - 1) * SPLINE_SUBDIV + 1;
        final int comps = samples * 3;
        if (splineWorld.length < comps) {
            splineWorld = new float[comps];
            splineDraw = new float[comps];
            splineSide = new float[comps];
        }

        // 1) Catmull-Rom samples in world space: P(t) = 0.5*(2p1 + (p2-p0)t +
        //    (2p0-5p1+4p2-p3)t^2 + (3p1-p0-3p2+p3)t^3). j=0 is skipped for s>0 (it duplicates the
        //    previous segment's t=1 sample).
        int idx = 0;
        for (int s = 0; s < n - 1; s++) {
            final int i0 = Math.max(s - 1, 0) * 3;
            final int i1 = s * 3;
            final int i2 = (s + 1) * 3;
            final int i3 = Math.min(s + 2, n - 1) * 3;
            final double p0x = render[i0], p0y = render[i0 + 1], p0z = render[i0 + 2];
            final double p1x = render[i1], p1y = render[i1 + 1], p1z = render[i1 + 2];
            final double p2x = render[i2], p2y = render[i2 + 1], p2z = render[i2 + 2];
            final double p3x = render[i3], p3y = render[i3 + 1], p3z = render[i3 + 2];
            for (int j = (s == 0 ? 0 : 1); j <= SPLINE_SUBDIV; j++) {
                final double t = (double) j / SPLINE_SUBDIV;
                final double t2 = t * t;
                final double t3 = t2 * t;
                final int o = idx * 3;
                splineWorld[o] = (float) (0.5 * (2.0 * p1x + (-p0x + p2x) * t
                        + (2.0 * p0x - 5.0 * p1x + 4.0 * p2x - p3x) * t2
                        + (-p0x + 3.0 * p1x - 3.0 * p2x + p3x) * t3));
                splineWorld[o + 1] = (float) (0.5 * (2.0 * p1y + (-p0y + p2y) * t
                        + (2.0 * p0y - 5.0 * p1y + 4.0 * p2y - p3y) * t2
                        + (-p0y + 3.0 * p1y - 3.0 * p2y + p3y) * t3));
                splineWorld[o + 2] = (float) (0.5 * (2.0 * p1z + (-p0z + p2z) * t
                        + (2.0 * p0z - 5.0 * p1z + 4.0 * p2z - p3z) * t2
                        + (-p0z + 3.0 * p1z - 3.0 * p2z + p3z) * t3));
                idx++;
            }
        }

        // 2) Draw-space samples, origin-relative (ship-local when the owner is ship-mounted).
        if (worldToShip != null) {
            for (int i = 0; i < samples; i++) {
                final int o = i * 3;
                scratchNode.set(splineWorld[o], splineWorld[o + 1], splineWorld[o + 2]);
                worldToShip.transformPosition(scratchNode, scratchNode);
                splineDraw[o] = (float) (scratchNode.x - origin.x);
                splineDraw[o + 1] = (float) (scratchNode.y - origin.y);
                splineDraw[o + 2] = (float) (scratchNode.z - origin.z);
            }
        } else {
            for (int i = 0; i < comps; i += 3) {
                splineDraw[i] = (float) (splineWorld[i] - origin.x);
                splineDraw[i + 1] = (float) (splineWorld[i + 1] - origin.y);
                splineDraw[i + 2] = (float) (splineWorld[i + 2] - origin.z);
            }
        }

        // 3) Parallel-transported unit side vector per sample.
        double tpx = 0.0, tpy = 0.0, tpz = 0.0; // previous tangent
        double sx = 0.0, sy = 0.0, sz = 0.0;    // current side (unit)
        for (int i = 0; i < samples - 1; i++) {
            final int o = i * 3;
            final int o1 = o + 3;
            double tx = splineDraw[o1] - splineDraw[o];
            double ty = splineDraw[o1 + 1] - splineDraw[o + 1];
            double tz = splineDraw[o1 + 2] - splineDraw[o + 2];
            final double tl = Math.sqrt(tx * tx + ty * ty + tz * tz);
            if (tl < SPLINE_EPS) {
                if (i == 0) {
                    tx = 1.0; ty = 0.0; tz = 0.0;
                } else {
                    tx = tpx; ty = tpy; tz = tpz; // degenerate sample: carry the previous tangent
                }
            } else {
                tx /= tl; ty /= tl; tz /= tl;
            }
            if (i == 0) {
                // Initial side: camera-facing cross(tangent, toCamera); fallback any perpendicular.
                final double cx = camera.x - splineDraw[0];
                final double cy = camera.y - splineDraw[1];
                final double cz = camera.z - splineDraw[2];
                sx = ty * cz - tz * cy;
                sy = tz * cx - tx * cz;
                sz = tx * cy - ty * cx;
                final double sl = Math.sqrt(sx * sx + sy * sy + sz * sz);
                if (sl < SPLINE_EPS) {
                    anyPerp(tx, ty, tz);
                    sx = scratchPerp[0]; sy = scratchPerp[1]; sz = scratchPerp[2];
                } else {
                    sx /= sl; sy /= sl; sz /= sl;
                }
            } else {
                // Minimal rotation taking the previous tangent onto this one (parallel transport).
                final double ax = tpy * tz - tpz * ty;
                final double ay = tpz * tx - tpx * tz;
                final double az = tpx * ty - tpy * tx;
                final double al = Math.sqrt(ax * ax + ay * ay + az * az);
                final double dot = tpx * tx + tpy * ty + tpz * tz;
                if (al >= SPLINE_EPS) {
                    final double ux = ax / al, uy = ay / al, uz = az / al;
                    final double theta = Math.atan2(al, dot);
                    final double cos = Math.cos(theta);
                    final double sin = Math.sin(theta);
                    final double kdotv = ux * sx + uy * sy + uz * sz;
                    final double kxvx = uy * sz - uz * sy;
                    final double kxvy = uz * sx - ux * sz;
                    final double kxvz = ux * sy - uy * sx;
                    final double oneMinusCos = 1.0 - cos;
                    final double nx = sx * cos + kxvx * sin + ux * kdotv * oneMinusCos;
                    final double ny = sy * cos + kxvy * sin + uy * kdotv * oneMinusCos;
                    final double nz = sz * cos + kxvz * sin + uz * kdotv * oneMinusCos;
                    sx = nx; sy = ny; sz = nz;
                } else if (dot < 0.0) {
                    // 180-degree tangent reversal (rare): reseed with any perpendicular.
                    anyPerp(tx, ty, tz);
                    sx = scratchPerp[0]; sy = scratchPerp[1]; sz = scratchPerp[2];
                }
                // Re-orthogonalize against the current tangent and renormalize (unit normals, W1).
                final double d = sx * tx + sy * ty + sz * tz;
                sx -= tx * d; sy -= ty * d; sz -= tz * d;
                final double sl = Math.sqrt(sx * sx + sy * sy + sz * sz);
                if (sl < SPLINE_EPS) {
                    anyPerp(tx, ty, tz);
                    sx = scratchPerp[0]; sy = scratchPerp[1]; sz = scratchPerp[2];
                } else {
                    sx /= sl; sy /= sl; sz /= sl;
                }
            }
            splineSide[o] = (float) sx;
            splineSide[o + 1] = (float) sy;
            splineSide[o + 2] = (float) sz;
            tpx = tx; tpy = ty; tpz = tz;
        }
        // Last sample carries the last segment's side.
        final int lastO = (samples - 1) * 3;
        final int prevO = (samples - 2) * 3;
        splineSide[lastO] = splineSide[prevO];
        splineSide[lastO + 1] = splineSide[prevO + 1];
        splineSide[lastO + 2] = splineSide[prevO + 2];

        // 4) Emit the quad strip; V accumulates arc length so texture density stays uniform.
        float v0 = 0.0f;
        for (int i = 0; i < samples - 1; i++) {
            final int o = i * 3;
            final int o1 = o + 3;
            final double x0 = splineDraw[o], y0 = splineDraw[o + 1], z0 = splineDraw[o + 2];
            final double x1 = splineDraw[o1], y1 = splineDraw[o1 + 1], z1 = splineDraw[o1 + 2];
            final double dx = x1 - x0, dy = y1 - y0, dz = z1 - z0;
            final double len = Math.sqrt(dx * dx + dy * dy + dz * dz);
            if (len < 1.0e-6) {
                continue;
            }
            final float nx0 = splineSide[o], ny0 = splineSide[o + 1], nz0 = splineSide[o + 2];
            final float nx1 = splineSide[o1], ny1 = splineSide[o1 + 1], nz1 = splineSide[o1 + 2];
            final double ox0 = nx0 * HALF_WIDTH, oy0 = ny0 * HALF_WIDTH, oz0 = nz0 * HALF_WIDTH;
            final double ox1 = nx1 * HALF_WIDTH, oy1 = ny1 * HALF_WIDTH, oz1 = nz1 * HALF_WIDTH;
            // W4: light sampled in WORLD space (shipyard coords can sit in unloaded chunks).
            final int light0 = sampleRopeLight(level, splineWorld[o], splineWorld[o + 1], splineWorld[o + 2], light);
            final int light1 = sampleRopeLight(level, splineWorld[o1], splineWorld[o1 + 1], splineWorld[o1 + 2], light);
            final float v1 = v0 + (float) len;
            quad(consumer, last, x0 - ox0, y0 - oy0, z0 - oz0, U0, v0, light0, overlay, nx0, ny0, nz0);
            quad(consumer, last, x0 + ox0, y0 + oy0, z0 + oz0, U1, v0, light0, overlay, nx0, ny0, nz0);
            quad(consumer, last, x1 + ox1, y1 + oy1, z1 + oz1, U1, v1, light1, overlay, nx1, ny1, nz1);
            quad(consumer, last, x1 - ox1, y1 - oy1, z1 - oz1, U0, v1, light1, overlay, nx1, ny1, nz1);
            v0 = v1;
        }
    }

    /** R4: any unit vector perpendicular to the unit tangent (least-aligned cardinal axis cross).
     *  Result in {@link #scratchPerp} — render thread only, no allocation. */
    private final double[] scratchPerp = new double[3];

    private void anyPerp(final double tx, final double ty, final double tz) {
        final double ax = Math.abs(tx) < 0.9 ? 1.0 : 0.0;
        final double ay = Math.abs(tx) < 0.9 ? 0.0 : 1.0;
        final double px = ty * 0.0 - tz * ay;
        final double py = tz * ax - tx * 0.0;
        final double pz = tx * ay - ty * ax;
        final double pl = Math.sqrt(px * px + py * py + pz * pz);
        scratchPerp[0] = px / pl;
        scratchPerp[1] = py / pl;
        scratchPerp[2] = pz / pl;
    }

    private static void quad(
            final VertexConsumer consumer, final PoseStack.Pose pose,
            final double x, final double y, final double z,
            final float u, final float v, final int light, final int overlay,
            final float nx, final float ny, final float nz
    ) {
        consumer.vertex(pose.pose(), (float) x, (float) y, (float) z)
                .color(255, 255, 255, 255)
                .uv(u, v)
                .overlayCoords(overlay)
                .uv2(light)
                .normal(pose.normal(), nx, ny, nz)
                .endVertex();
    }

    /**
     * W4: rope light sampled at a WORLD-space node position (never shipyard coords, which can sit
     * in unloaded chunks → brightness 0 → black segments). When the world chunk itself is unloaded
     * the BE's own light parameter is used as a sane fallback instead of black.
     */
    /** S1: reusable light-sample cursor — render thread only, no per-sample BlockPos allocation
     *  (sampleRopeLight runs twice per spline segment per frame). */
    private static final BlockPos.MutableBlockPos LIGHT_POS = new BlockPos.MutableBlockPos();

    private static int sampleRopeLight(final ClientLevel level, final float x, final float y, final float z, final int fallback) {
        LIGHT_POS.set(Mth.floor(x), Mth.floor(y), Mth.floor(z));
        if (!level.hasChunkAt(LIGHT_POS)) {
            return fallback;
        }
        return LevelRenderer.getLightColor(level, LIGHT_POS);
    }

    /**
     * Resolves a local anchor to world space using the interpolated client ship render transform.
     * Returns {@code null} when the endpoint claims a ship ({@code shipId >= 0}) but no client ship
     * can be resolved this frame: the caller must then retain its last render anchor rather than
     * interpreting shipyard-local coordinates as world space (S8).
     */
    @Nullable
    private Vec3 resolveAnchor(final ClientLevel level, final BlockPos pos, final long shipId, final Vec3 local) {
        if (shipId >= 0) {
            // getShipManagingPos(Level, BlockPos) has an identical descriptor in VS 2.3 and 2.4.
            final Ship ship = VsBridge.getShipAt(level, pos).orElse(null);
            if (ship instanceof ClientShip clientShip) {
                scratchAnchor.set(local.x, local.y, local.z);
                clientShip.getRenderTransform().getShipToWorld().transformPosition(scratchAnchor, scratchAnchor);
                return new Vec3(scratchAnchor.x, scratchAnchor.y, scratchAnchor.z);
            }
            if (ship != null) {
                scratchAnchor.set(local.x, local.y, local.z);
                ship.getShipToWorld().transformPosition(scratchAnchor, scratchAnchor);
                return new Vec3(scratchAnchor.x, scratchAnchor.y, scratchAnchor.z);
            }
            return null; // ship not present client-side: skip re-pinning this end for this frame
        }
        return VsBridge.toWorldPosition(level, local);
    }

    private static void renderKnot(
            final double x, final double y, final double z,
            final PoseStack pose, final MultiBufferSource buffer,
            final BlockState state, final int light, final int overlay,
            @Nullable final Quaternionf shipConjugate
    ) {
        final BakedModel model = Minecraft.getInstance().getModelManager().getModel(KNOT_MODEL);
        pose.pushPose();
        // Translate to the spline sample first, rotate around the knot's own center, THEN offset
        // by (-0.5,-0.5,-0.5) because knot.json is centered on (8,8,8). Translating (x-0.5,...)
        // BEFORE mulPose rotated the block center around its (0,0,0) corner, shifting every knot
        // up to ~1.4 blocks off the rope whenever the owner ship was rotated (ship-to-ship).
        pose.translate(x, y, z);
        if (shipConjugate != null) {
            pose.mulPose(shipConjugate);
        }
        pose.translate(-0.5, -0.5, -0.5);
        // Baked block-model quads carry block-atlas UVs → bind the block atlas (RenderType.solid),
        // never a standalone texture (bug 3: mixed UV spaces sampled the wrong atlas region).
        Minecraft.getInstance().getBlockRenderer().getModelRenderer().renderModel(
                pose.last(), buffer.getBuffer(RenderType.solid()),
                state, model, 1.0f, 1.0f, 1.0f, light, overlay);
        pose.popPose();
    }

    private static void renderCoil(
            final BlockEntity be, final ClientRopeManager.ClientStrand strand,
            final PoseStack pose, final MultiBufferSource buffer,
            final int light, final int overlay
    ) {
        final BlockState state = be.getBlockState();
        if (!(state.getBlock() instanceof RopeHolderBlock)) {
            return;
        }
        final Direction facing = state.getValue(RopeHolderBlock.FACING);
        final boolean alongFirst = state.getValue(RopeHolderBlock.AXIS_ALONG_FIRST_COORDINATE);
        final Direction.Axis barAxis;
        if (facing.getAxis() == Direction.Axis.Y) {
            barAxis = alongFirst ? Direction.Axis.X : Direction.Axis.Z;
        } else if (facing.getAxis() == Direction.Axis.X) {
            barAxis = alongFirst ? Direction.Axis.Y : Direction.Axis.Z;
        } else {
            barAxis = alongFirst ? Direction.Axis.X : Direction.Axis.Y;
        }
        final boolean verticalBar = barAxis == Direction.Axis.Y;
        // Same rotation table as the 12-variant blockstate (vanilla applies Y then X).
        final int xRot = facing == Direction.DOWN ? 270 : facing == Direction.UP ? 90 : 0;
        final int yRot = facing.getAxis().isVertical() ? (alongFirst ? 0 : 90) : (int) facing.toYRot();

        final BakedModel model = Minecraft.getInstance().getModelManager().getModel(COIL_MODEL);
        pose.pushPose();
        pose.translate(0.5, 0.5, 0.5);
        pose.mulPose(Axis.YP.rotationDegrees(yRot));
        pose.mulPose(Axis.XP.rotationDegrees(xRot));
        if (verticalBar) {
            // rope_coil.json wraps the horizontal (X-axis) drum; rotate onto the vertical drum.
            pose.mulPose(Axis.ZP.rotationDegrees(90));
        }
        pose.translate(-0.5, -0.5, -0.5);

        // Bug 3: the baked coil quads carry block-atlas UVs of the winch_coil sprite → render with
        // the block atlas bound (RenderType.solid, exactly like the original RopeWinchRenderer).
        VertexConsumer consumer = buffer.getBuffer(RenderType.solid());
        final Function<ResourceLocation, TextureAtlasSprite> atlas =
                Minecraft.getInstance().getTextureAtlas(TextureAtlas.LOCATION_BLOCKS);
        final TextureAtlasSprite coilSprite = atlas.apply(COIL_SPRITE);
        final TextureAtlasSprite scrollSprite = atlas.apply(COIL_SCROLL_SPRITE);
        final boolean scrollAvailable = !scrollSprite.contents().name().equals(MissingTextureAtlasSprite.getLocation())
                && !coilSprite.contents().name().equals(MissingTextureAtlasSprite.getLocation());
        if (scrollAvailable && strand.scrollRender != 0.0f) {
            // Orientation-dependent scroll direction (original RopeWinchRenderer speed factor).
            final float speed = facing == Direction.DOWN ? 1.0f
                    : ((facing.getAxisDirection() == Direction.AxisDirection.NEGATIVE) == alongFirst ? 1.0f : -1.0f);
            // AbstractPulleyRenderer.scrollCoil math: wrap the offset into [0, 0.5) of the scroll
            // sprite height (16x32 = two coil periods → seamless wrap after one full coil height).
            final float spriteSize = scrollSprite.getV1() - scrollSprite.getV0();
            final float offset = strand.scrollRender * speed / 2.0f;
            final float u = offset + 3.0f / 16.0f;
            final float coilScroll = -u - (float) Math.floor(u * -2.0f) / 2.0f;
            final float shiftV = coilScroll * spriteSize;
            consumer = new CoilScrollConsumer(consumer,
                    scrollSprite.getU0() - coilSprite.getU0(),
                    scrollSprite.getV0() - coilSprite.getV0() + shiftV);
        }
        Minecraft.getInstance().getBlockRenderer().getModelRenderer().renderModel(
                pose.last(), consumer, state, model, 1.0f, 1.0f, 1.0f, light, overlay);
        pose.popPose();
    }

    /**
     * Bug 4: the kinetic drive axle. Renders the oak_log-textured shaft stub ({@code axis.json},
     * aligned with the drum like the coil) spun about the rotation axis. The angle is derived from
     * the Create speed exactly like {@code KineticBlockEntityRenderer.getAngleForTe}:
     * {@code (renderTime * speed * 3/10 + positionOffset) % 360}, {@code renderTime = gameTime +
     * partialTick} — frame-rate independent, no per-frame accumulation. Block-atlas UVs →
     * {@link RenderType#solid()} (bug-3 atlas discipline). Speed 0 (no rotation / overstressed) leaves
     * the axle static; it is only drawn for the kinetic winch variant. W2 (bug-4 audit): the angle
     * carries an orientation sign — in the 4 orientations where the table maps model +X onto the
     * NEGATIVE bar axis the spin is flipped, matching Create's +angle-about-positive-axis convention.
     */
    private static void renderShaft(
            final BlockEntity be, final float rpm, final float partialTick,
            final PoseStack pose, final MultiBufferSource buffer, final int light, final int overlay
    ) {
        final BlockState state = be.getBlockState();
        if (!(state.getBlock() instanceof RopeHolderBlock)) {
            return;
        }
        final Direction facing = state.getValue(RopeHolderBlock.FACING);
        final boolean alongFirst = state.getValue(RopeHolderBlock.AXIS_ALONG_FIRST_COORDINATE);
        final Direction.Axis barAxis;
        if (facing.getAxis() == Direction.Axis.Y) {
            barAxis = alongFirst ? Direction.Axis.X : Direction.Axis.Z;
        } else if (facing.getAxis() == Direction.Axis.X) {
            barAxis = alongFirst ? Direction.Axis.Y : Direction.Axis.Z;
        } else {
            barAxis = alongFirst ? Direction.Axis.X : Direction.Axis.Y;
        }
        final boolean verticalBar = barAxis == Direction.Axis.Y;
        final int xRot = facing == Direction.DOWN ? 270 : facing == Direction.UP ? 90 : 0;
        final int yRot = facing.getAxis().isVertical() ? (alongFirst ? 0 : 90) : (int) facing.toYRot();

        final BlockPos pos = be.getBlockPos();
        final long gameTime = be.getLevel() != null ? be.getLevel().getGameTime() : 0L;
        final float time = gameTime + partialTick;
        final double parity = (((barAxis == Direction.Axis.X) ? 0 : pos.getX())
                + ((barAxis == Direction.Axis.Y) ? 0 : pos.getY())
                + ((barAxis == Direction.Axis.Z) ? 0 : pos.getZ())) % 2;
        final float offset = parity == 0 ? 22.5f : 0.0f;
        // W2 (bug-4 audit): Create spins +angle about the POSITIVE direction of the rotation axis,
        // but the orientation table above maps model +X onto -barAxis in 4 of 12 orientations
        // (NORTH+alongFirst, WEST+!alongFirst, UP+!alongFirst, DOWN+!alongFirst). Flip the spin in
        // those cases so the shaft turns the same way as Create's own kinetic blocks instead of
        // running backwards.
        final boolean inverted = switch (facing) {
            case NORTH -> alongFirst;
            case WEST, UP, DOWN -> !alongFirst;
            default -> false;
        };
        final float angle = ((time * rpm * 3.0f / 10.0f + offset) % 360.0f) * (inverted ? -1.0f : 1.0f);

        final BakedModel model = Minecraft.getInstance().getModelManager().getModel(SHAFT_MODEL);
        pose.pushPose();
        // Same orientation table as the coil: model +X becomes the physical drum (rotation) axis.
        pose.translate(0.5, 0.5, 0.5);
        pose.mulPose(Axis.YP.rotationDegrees(yRot));
        pose.mulPose(Axis.XP.rotationDegrees(xRot));
        if (verticalBar) {
            pose.mulPose(Axis.ZP.rotationDegrees(90));
        }
        pose.translate(-0.5, -0.5, -0.5);
        // Spin about the drum axis (model +X in the oriented frame).
        pose.translate(0.5, 0.5, 0.5);
        pose.mulPose(Axis.XP.rotationDegrees(angle));
        pose.translate(-0.5, -0.5, -0.5);
        Minecraft.getInstance().getBlockRenderer().getModelRenderer().renderModel(
                pose.last(), buffer.getBuffer(RenderType.solid()), state, model, 1.0f, 1.0f, 1.0f, light, overlay);
        pose.popPose();
    }

    /**
     * UV-scrolling vertex consumer wrapper (the FrontMine analog of Catnip's
     * {@code SuperByteBuffer.shiftUVScrolling}): every UV written while rendering the coil is
     * remapped from the {@code winch_coil} sprite region to the {@code winch_coil_scroll} sprite
     * region plus the scroll offset. All builder paths (including Forge {@code putBulkData}) go
     * through {@link #uv(float, float)}, so the shift applies to every coil vertex.
     */
    private static final class CoilScrollConsumer implements VertexConsumer {
        private final VertexConsumer delegate;
        private final float uShift;
        private final float vShift;

        CoilScrollConsumer(final VertexConsumer delegate, final float uShift, final float vShift) {
            this.delegate = delegate;
            this.uShift = uShift;
            this.vShift = vShift;
        }

        @Override
        public VertexConsumer vertex(final double x, final double y, final double z) {
            delegate.vertex(x, y, z);
            return this;
        }

        @Override
        public VertexConsumer color(final int r, final int g, final int b, final int a) {
            delegate.color(r, g, b, a);
            return this;
        }

        @Override
        public VertexConsumer uv(final float u, final float v) {
            delegate.uv(u + uShift, v + vShift);
            return this;
        }

        @Override
        public VertexConsumer overlayCoords(final int u, final int v) {
            delegate.overlayCoords(u, v);
            return this;
        }

        @Override
        public VertexConsumer uv2(final int u, final int v) {
            delegate.uv2(u, v);
            return this;
        }

        @Override
        public VertexConsumer normal(final float x, final float y, final float z) {
            delegate.normal(x, y, z);
            return this;
        }

        @Override
        public void endVertex() {
            delegate.endVertex();
        }

        @Override
        public void defaultColor(final int r, final int g, final int b, final int a) {
            delegate.defaultColor(r, g, b, a);
        }

        @Override
        public void unsetDefaultColor() {
            delegate.unsetDefaultColor();
        }
    }

    @Override
    public boolean shouldRenderOffScreen(final BlockEntity be) {
        return true;
    }

    /** Original: view distance = maxRopeLength; pad so a long rope is never distance-culled.
     *  W3: maxLength counts SEGMENTS — convert to blocks via the configured segmentLength. */
    @Override
    public int getViewDistance() {
        return (int) Math.ceil(PhysModServerConfig.getRopeMaxLength() * PhysModServerConfig.getRopeSegmentLength()) + 16;
    }
}
