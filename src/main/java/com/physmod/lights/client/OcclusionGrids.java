package com.physmod.lights.client;

import com.physmod.PhysMod;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.tags.TagKey;
import net.minecraft.util.Mth;
import net.minecraft.world.level.block.AbstractGlassBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.RenderShape;
import net.minecraft.world.level.block.StainedGlassPaneBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.shapes.VoxelShape;
import net.minecraftforge.common.Tags;
import org.jetbrains.annotations.Nullable;
import org.lwjgl.BufferUtils;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL12;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL21;
import org.lwjgl.opengl.GL30;

import java.nio.ByteBuffer;
import java.nio.IntBuffer;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

/**
 * Hierarchical 3D adaptive-scale occlusion grids (up to {@code 56×56×56} texels) for shadowed custom
 * lights:
 * <ul>
 *   <li>Coarse {@code GL_R8} 2-level mipmapped texture: mip 0 = per-block status/octant bitmask
 *       ({@code 0} = empty block, {@code 255} = exact 100% solid cube, {@code 128} = partial block
 *       for {@code blockStep = 1}; 8-bit sub-cluster mask for {@code blockStep = 2 / 4}), mip 1 =
 *       {@code 2×2×2}-texel coarse OR mask for empty-space skipping in GLSL DDA.</li>
 *   <li>Fine {@code GL_RG32UI} 64-bit Dual-AABB texture ({@code uvec2(lo32, hi32)} storing up to two
 *       exact {@code 1/16}-block Minecraft-pixel AABBs per partial block) built alongside
 *       {@code GL_R8} for {@code blockStep = 1} ({@code ±26} bl) so fences, walls, doors, trapdoors,
 *       slabs, stairs, iron bars, and chests cast exact {@code 1/16}-pixel-accurate shadows.</li>
 * </ul>
 *
 * <p>Adapts {@code blockStep} to light reach so large lights keep full 3D off-screen shadows:
 * {@code blockStep = 1} (exact {@code 1/16}-block Dual-AABB, ±26 bl), {@code blockStep = 2}
 * (1.0-block cells, ±52 bl), {@code blockStep = 4} (2.0-block cells, ±104 bl). Supports both
 * world-space lights ({@code shipId = -1L}) and Valkyrien Skies 2 ship-anchored lights (cached in
 * shipyard coordinates).
 *
 * <p>Respects block tags {@code #frontmine:blocks_light} and {@code #frontmine:passes_light}.
 * Derived from {@code cotiipriv/customlights} (CC0-1.0) with FrontMine hierarchical mipmap,
 * {@code 1/16}-block Dual-AABB analytical raycast encoding, seamless moving-light fallback,
 * adaptive large-light scale, &amp; VS2 shipyard extensions.
 */
public final class OcclusionGrids {

    private static final int MAX_HALF = 26;
    private static final int SNAP = 4;
    private static final int BUILDS_PER_FRAME = 2;
    private static final int UNUSED_FRAMES = 600;
    private static final int UNBUILT_EVICT_FRAMES = 30;
    private static final int FALLBACK_MARGIN = 8;
    private static final long WORLD_SHIP_ID = -1L;

    /** Bit 24 of {@code lo32}: primary 24-bit {@code 1/16}-block AABB is present in {@code lo32} bits 0..23. */
    private static final int FLAG_HAS_BOX0 = 0x01000000;
    /** Bit 25 of {@code lo32}: secondary 24-bit {@code 1/16}-block AABB is present in {@code hi32} bits 0..23. */
    private static final int FLAG_HAS_BOX1 = 0x02000000;
    private static final int MAX_SHAPE_BOXES = 32;

    /** Reusable scratch quantized {@code [0..16]} AABB arrays for render-thread builds (zero per-block allocation). */
    private static final int[] BX0 = new int[MAX_SHAPE_BOXES];
    private static final int[] BY0 = new int[MAX_SHAPE_BOXES];
    private static final int[] BZ0 = new int[MAX_SHAPE_BOXES];
    private static final int[] BX1 = new int[MAX_SHAPE_BOXES];
    private static final int[] BY1 = new int[MAX_SHAPE_BOXES];
    private static final int[] BZ1 = new int[MAX_SHAPE_BOXES];

    private static final TagKey<Block> BLOCKS_LIGHT = TagKey.create(
            Registries.BLOCK, new ResourceLocation(PhysMod.MOD_ID, "blocks_light"));
    private static final TagKey<Block> PASSES_LIGHT = TagKey.create(
            Registries.BLOCK, new ResourceLocation(PhysMod.MOD_ID, "passes_light"));

    private record GridKey(long shipId, int minX, int minY, int minZ, int size, int blockStep) {
    }

    static final class Grid {
        final long shipId;
        final int minX;
        final int minY;
        final int minZ;
        final int size;
        /** World blocks per 3D texel: 1 (exact 1/16-block Dual-AABB), 2 (1-block cells), or 4 (2-block cells). */
        public final int blockStep;
        /** World-space span per axis covered by this grid ({@code size * blockStep}). */
        final int worldSpan;
        int texture;
        /** Fine 64-bit Dual-AABB occupancy texture ({@code GL_RG32UI}), built only for {@code blockStep == 1}. */
        int fineTexture;
        long lastUsed;
        boolean dirty = true;
        boolean built;
        /** W4: amortized build cursor (z slices completed) + per-grid staging buffers. */
        int nextZ;
        @Nullable
        ByteBuffer staging;
        @Nullable
        IntBuffer fineStaging;

        Grid(final long shipId, final int minX, final int minY, final int minZ, final int size, final int blockStep) {
            this.shipId = shipId;
            this.minX = minX;
            this.minY = minY;
            this.minZ = minZ;
            this.size = size;
            this.blockStep = blockStep;
            this.worldSpan = size * blockStep;
        }

        boolean contains(final int x, final int y, final int z) {
            return x >= minX && y >= minY && z >= minZ
                    && x < minX + worldSpan && y < minY + worldSpan && z < minZ + worldSpan;
        }

        boolean containsWithMargin(final int x, final int y, final int z, final int margin) {
            return x >= minX - margin && y >= minY - margin && z >= minZ - margin
                    && x < minX + worldSpan + margin
                    && y < minY + worldSpan + margin
                    && z < minZ + worldSpan + margin;
        }
    }

    private static final Map<GridKey, Grid> GRIDS = new HashMap<>();
    private static final BlockPos.MutableBlockPos POS = new BlockPos.MutableBlockPos();
    /** S1: reusable off-heap scratch buffer for mip level 1 upload (avoids per-upload direct-memory churn). */
    @Nullable
    private static ByteBuffer mipScratch;
    private static long frame;
    private static int buildsThisFrame;
    @Nullable
    private static ClientLevel trackedLevel;
    private static int emptyTexture;
    private static int emptyFineTexture;

    private OcclusionGrids() {
    }

    static void beginFrame() {
        frame++;
        buildsThisFrame = 0;
        final ClientLevel current = Minecraft.getInstance().level;
        if (current != trackedLevel) {
            clear();
            trackedLevel = current;
        }
        if (frame % 60L == 0L && !GRIDS.isEmpty()) {
            final Iterator<Grid> iterator = GRIDS.values().iterator();
            while (iterator.hasNext()) {
                final Grid grid = iterator.next();
                final long age = frame - grid.lastUsed;
                if (age > UNUSED_FRAMES || (!grid.built && age > UNBUILT_EVICT_FRAMES)) {
                    LightGl.deleteTexture(grid.texture);
                    LightGl.deleteTexture(grid.fineTexture);
                    grid.staging = null;
                    grid.fineStaging = null;
                    iterator.remove();
                }
            }
        }
    }

    /** A 1×1×1 empty 3D texture bound when a light is unoccluded or its grid is still building. */
    static int emptyTexture() {
        if (emptyTexture == 0) {
            emptyTexture = LightGl.genTexture();
            final ByteBuffer zero = BufferUtils.createByteBuffer(1);
            zero.put((byte) 0).flip();
            upload(emptyTexture, 1, zero);
        }
        return emptyTexture;
    }

    /** A 1×1×1 zero {@code GL_RG32UI} 3D texture bound to unit 8 when fine occupancy is unavailable. */
    static int emptyFineTexture() {
        if (emptyFineTexture == 0) {
            emptyFineTexture = LightGl.genTexture();
            final IntBuffer zero = BufferUtils.createIntBuffer(2);
            zero.put(0).put(0).flip();
            uploadFine(emptyFineTexture, 1, zero);
        }
        return emptyFineTexture;
    }

    /** World-space occlusion grid centered around {@code (x, y, z)}. */
    @Nullable
    static Grid gridForWorld(final double x, final double y, final double z, final float reach) {
        return gridFor(WORLD_SHIP_ID, x, y, z, reach);
    }

    /**
     * Shipyard-space occlusion grid centered around a VS2 ship light's fixed shipyard coordinates
     * {@code (shipX, shipY, shipZ)}. Because shipyard coordinates never change as the ship moves or
     * rotates, the cached 3D texture is reused every frame with zero rebuilds.
     */
    @Nullable
    static Grid gridForShip(final long shipId, final double shipX, final double shipY, final double shipZ, final float reach) {
        return gridFor(shipId, shipX, shipY, shipZ, reach);
    }

    @Nullable
    private static Grid gridFor(final long shipId, final double x, final double y, final double z, final float reach) {
        if (trackedLevel == null) {
            return null;
        }
        final int blockStep;
        if (reach <= MAX_HALF) {
            blockStep = 1;
        } else if (reach <= MAX_HALF * 2) {
            blockStep = 2;
        } else {
            blockStep = 4;
        }
        final int half = Math.min(Math.max(1, Mth.ceil(reach / (float) blockStep) + 1), MAX_HALF);
        final int snapWorld = SNAP * blockStep;
        final int minX = Math.floorDiv(Mth.floor(x) - half * blockStep, snapWorld) * snapWorld;
        final int minY = Math.floorDiv(Mth.floor(y) - half * blockStep, snapWorld) * snapWorld;
        final int minZ = Math.floorDiv(Mth.floor(z) - half * blockStep, snapWorld) * snapWorld;
        final int size = 2 * half + SNAP;
        final GridKey key = new GridKey(shipId, minX, minY, minZ, size, blockStep);
        Grid grid = GRIDS.get(key);
        if (grid == null) {
            grid = new Grid(shipId, minX, minY, minZ, size, blockStep);
            GRIDS.put(key, grid);
        }
        grid.lastUsed = frame;
        if (grid.dirty && buildsThisFrame < BUILDS_PER_FRAME) {
            buildsThisFrame++;
            build(grid);
        }
        if (grid.built) {
            return grid;
        }
        return findBuiltFallback(shipId, blockStep, x, y, z);
    }

    /**
     * Seamless zero-blink fallback: while a newly snapped grid is amortizing its build over 2–4
     * frames (e.g. walking with a flashlight or moving light), returns the closest already-built
     * grid with matching {@code shipId} and {@code blockStep} whose bounds cover {@code (x, y, z)}
     * (preferring strict containment, then within an 8-block margin).
     */
    @Nullable
    private static Grid findBuiltFallback(
            final long shipId,
            final int blockStep,
            final double x,
            final double y,
            final double z
    ) {
        final int ix = Mth.floor(x);
        final int iy = Mth.floor(y);
        final int iz = Mth.floor(z);
        final int marginWorld = FALLBACK_MARGIN * blockStep;
        Grid bestStrict = null;
        double bestStrictDistSq = Double.POSITIVE_INFINITY;
        Grid bestMargin = null;
        double bestMarginDistSq = Double.POSITIVE_INFINITY;
        for (final Grid candidate : GRIDS.values()) {
            if (!candidate.built || candidate.shipId != shipId || candidate.blockStep != blockStep) {
                continue;
            }
            if (!candidate.containsWithMargin(ix, iy, iz, marginWorld)) {
                continue;
            }
            final double cx = candidate.minX + candidate.worldSpan * 0.5d;
            final double cy = candidate.minY + candidate.worldSpan * 0.5d;
            final double cz = candidate.minZ + candidate.worldSpan * 0.5d;
            final double dx = x - cx;
            final double dy = y - cy;
            final double dz = z - cz;
            final double distSq = dx * dx + dy * dy + dz * dz;
            if (candidate.contains(ix, iy, iz)) {
                if (distSq < bestStrictDistSq) {
                    bestStrictDistSq = distSq;
                    bestStrict = candidate;
                }
            } else if (distSq < bestMarginDistSq) {
                bestMarginDistSq = distSq;
                bestMargin = candidate;
            }
        }
        final Grid chosen = bestStrict != null ? bestStrict : bestMargin;
        if (chosen != null) {
            chosen.lastUsed = frame;
        }
        return chosen;
    }

    private static void build(final Grid grid) {
        if (trackedLevel == null) {
            return;
        }
        final int size = grid.size;
        final int count = size * size * size;
        if (grid.staging == null || grid.staging.capacity() < count) {
            grid.staging = BufferUtils.createByteBuffer(count);
        }
        // W4: amortize the (up to 56^3) occupancy scan across frames — Dual-AABB packs in one pass
        // without 64-octant inner loops so blockStep == 1 builds 14 slices/frame (~2-4 frames total).
        final int step = grid.blockStep;
        if (step == 1 && (grid.fineStaging == null || grid.fineStaging.capacity() < (count << 1))) {
            grid.fineStaging = BufferUtils.createIntBuffer(count << 1);
        }
        final int slices = step == 1 ? 14 : (step == 2 ? 2 : 1);
        int z = grid.nextZ;
        final int zEnd = Math.min(size, z + slices);
        if (step == 1) {
            for (; z < zEnd; z++) {
                final int wz = grid.minZ + z;
                for (int y = 0; y < size; y++) {
                    final int wy = grid.minY + y;
                    final int rowBase = (z * size + y) * size;
                    for (int x = 0; x < size; x++) {
                        POS.set(grid.minX + x, wy, wz);
                        final long finePacked = occupancyFine(trackedLevel, trackedLevel.getBlockState(POS), POS);
                        final int idx = rowBase + x;
                        final byte coarse;
                        final int lo;
                        final int hi;
                        if (finePacked == 0L) {
                            coarse = 0;
                            lo = 0;
                            hi = 0;
                        } else if (finePacked == -1L) {
                            coarse = (byte) 255;
                            lo = 0;
                            hi = 0;
                        } else {
                            coarse = (byte) 128;
                            lo = (int) finePacked;
                            hi = (int) (finePacked >>> 32);
                        }
                        grid.staging.put(idx, coarse);
                        final int fineIdx = idx << 1;
                        grid.fineStaging.put(fineIdx, lo);
                        grid.fineStaging.put(fineIdx + 1, hi);
                    }
                }
            }
        } else if (step == 2) {
            for (; z < zEnd; z++) {
                final int wz0 = grid.minZ + (z << 1);
                for (int y = 0; y < size; y++) {
                    final int wy0 = grid.minY + (y << 1);
                    final int rowBase = (z * size + y) * size;
                    for (int x = 0; x < size; x++) {
                        final int wx0 = grid.minX + (x << 1);
                        grid.staging.put(rowBase + x, occupancyCoarse2(trackedLevel, wx0, wy0, wz0));
                    }
                }
            }
        } else {
            for (; z < zEnd; z++) {
                final int wz0 = grid.minZ + (z * step);
                for (int y = 0; y < size; y++) {
                    final int wy0 = grid.minY + (y * step);
                    final int rowBase = (z * size + y) * size;
                    for (int x = 0; x < size; x++) {
                        final int wx0 = grid.minX + (x * step);
                        grid.staging.put(rowBase + x, occupancyCoarse4(trackedLevel, wx0, wy0, wz0));
                    }
                }
            }
        }
        grid.nextZ = z;
        if (grid.nextZ < size) {
            return; // partially built; keep dirty so next frame continues
        }
        grid.nextZ = 0;
        grid.staging.position(0).limit(count);
        if (grid.texture == 0) {
            grid.texture = LightGl.genTexture();
        }
        upload(grid.texture, size, grid.staging);
        grid.staging = null; // S2: release off-heap staging buffer once uploaded to GPU
        if (step == 1 && grid.fineStaging != null) {
            grid.fineStaging.position(0).limit(count << 1);
            if (grid.fineTexture == 0) {
                grid.fineTexture = LightGl.genTexture();
            }
            uploadFine(grid.fineTexture, size, grid.fineStaging);
            grid.fineStaging = null;
        }
        grid.dirty = false;
        grid.built = true;
    }

    private static boolean isClearGlass(final BlockState state) {
        final Block block = state.getBlock();
        return block instanceof AbstractGlassBlock
                || block instanceof StainedGlassPaneBlock
                || block == Blocks.GLASS_PANE
                || state.is(Tags.Blocks.GLASS)
                || state.is(Tags.Blocks.GLASS_PANES);
    }

    /** Block-level occlusion predicate for coarse ({@code blockStep = 2 / 4}) grids. */
    private static boolean isBlockOccluding(final ClientLevel level, final BlockState state, final BlockPos pos) {
        if (state.isAir() || state.is(PASSES_LIGHT)
                || (!state.getFluidState().isEmpty() && !state.blocksMotion())) {
            return false;
        }
        if (state.is(BLOCKS_LIGHT)) {
            return true;
        }
        if (state.getRenderShape() == RenderShape.INVISIBLE) {
            return false;
        }
        if (state.isSolidRender(level, pos)) {
            return true;
        }
        if (!state.blocksMotion() && !state.canOcclude()) {
            return false;
        }
        if (state.getLightBlock(level, pos) == 0 && isClearGlass(state)) {
            return false;
        }
        return occupancyFineFromShape(level, state, pos) != 0L;
    }

    /** 2×2×2-block cluster occupancy: each bit {@code bx + 2*by + 4*bz} represents one 1×1×1 world block. */
    private static byte occupancyCoarse2(final ClientLevel level, final int wx0, final int wy0, final int wz0) {
        int mask = 0;
        for (int bz = 0; bz < 2; bz++) {
            final int wz = wz0 + bz;
            for (int by = 0; by < 2; by++) {
                final int wy = wy0 + by;
                for (int bx = 0; bx < 2; bx++) {
                    POS.set(wx0 + bx, wy, wz);
                    if (isBlockOccluding(level, level.getBlockState(POS), POS)) {
                        mask |= 1 << (bx | (by << 1) | (bz << 2));
                    }
                }
            }
        }
        return (byte) mask;
    }

    /**
     * 4×4×4-block cluster occupancy: each bit {@code bx + 2*by + 4*bz} represents a 2×2×2 sub-cluster.
     * Samples the 4 even-parity corners of each 2×2×2 cell (intersects every 1-block axis-aligned
     * wall, floor, ceiling, pillar, and beam) with immediate early-out on first solid hit.
     */
    private static byte occupancyCoarse4(final ClientLevel level, final int wx0, final int wy0, final int wz0) {
        int mask = 0;
        for (int bz = 0; bz < 2; bz++) {
            final int cz = wz0 + (bz << 1);
            for (int by = 0; by < 2; by++) {
                final int cy = wy0 + (by << 1);
                for (int bx = 0; bx < 2; bx++) {
                    final int cx = wx0 + (bx << 1);
                    if (subCell2x2x2Occludes(level, cx, cy, cz)) {
                        mask |= 1 << (bx | (by << 1) | (bz << 2));
                    }
                }
            }
        }
        return (byte) mask;
    }

    private static boolean subCell2x2x2Occludes(final ClientLevel level, final int cx, final int cy, final int cz) {
        POS.set(cx, cy, cz);
        if (isBlockOccluding(level, level.getBlockState(POS), POS)) {
            return true;
        }
        POS.set(cx + 1, cy + 1, cz);
        if (isBlockOccluding(level, level.getBlockState(POS), POS)) {
            return true;
        }
        POS.set(cx + 1, cy, cz + 1);
        if (isBlockOccluding(level, level.getBlockState(POS), POS)) {
            return true;
        }
        POS.set(cx, cy + 1, cz + 1);
        return isBlockOccluding(level, level.getBlockState(POS), POS);
    }

    /**
     * Computes the 64-bit Dual-AABB occupancy word for a single block:
     * <ul>
     *   <li>{@code 0L}: empty / light-passing block</li>
     *   <li>{@code -1L}: exact full {@code 1×1×1} solid cube</li>
     *   <li>otherwise: packed {@code uvec2(lo, hi)} where {@code lo} bits 0..23 hold primary
     *       {@code 1/16}-block AABB #0, bit 24 ({@code 0x01000000}) = {@code hasBox0}, bit 25
     *       ({@code 0x02000000}) = {@code hasBox1}, and {@code hi} bits 0..23 hold secondary
     *       {@code 1/16}-block AABB #1.</li>
     * </ul>
     */
    private static long occupancyFine(final ClientLevel level, final BlockState state, final BlockPos pos) {
        if (state.isAir() || state.is(PASSES_LIGHT)
                || (!state.getFluidState().isEmpty() && !state.blocksMotion())) {
            return 0L;
        }
        if (state.is(BLOCKS_LIGHT)) {
            return -1L;
        }
        if (state.getRenderShape() == RenderShape.INVISIBLE) {
            return 0L;
        }
        if (state.isSolidRender(level, pos)) {
            return -1L;
        }
        if (!state.blocksMotion() && !state.canOcclude()) {
            return 0L;
        }
        if (state.getLightBlock(level, pos) == 0 && isClearGlass(state)) {
            return 0L;
        }
        return occupancyFineFromShape(level, state, pos);
    }

    /** Packs a quantized {@code [0..16]} AABB into 24 bits: 6 × 4-bit nibbles (max stored as {@code max - 1}). */
    private static int packBox(final int x0, final int y0, final int z0, final int x1, final int y1, final int z1) {
        final int minX = Mth.clamp(x0, 0, 15);
        final int minY = Mth.clamp(y0, 0, 15);
        final int minZ = Mth.clamp(z0, 0, 15);
        final int maxX = Mth.clamp(x1 - 1, minX, 15);
        final int maxY = Mth.clamp(y1 - 1, minY, 15);
        final int maxZ = Mth.clamp(z1 - 1, minZ, 15);
        return minX | (minY << 4) | (minZ << 8) | (maxX << 12) | (maxY << 16) | (maxZ << 20);
    }

    private static void copyBox(final int src, final int dst) {
        BX0[dst] = BX0[src];
        BY0[dst] = BY0[src];
        BZ0[dst] = BZ0[src];
        BX1[dst] = BX1[src];
        BY1[dst] = BY1[src];
        BZ1[dst] = BZ1[src];
    }

    private static void removeBox(final int idx, final int newCount) {
        if (idx != newCount) {
            copyBox(newCount, idx);
        }
    }

    /**
     * Exact {@code 1/16}-block Dual-AABB extractor for non-full blocks (fences, walls, stairs,
     * slabs, doors, trapdoors, iron bars, chests, modded shapes). Falls back from occlusion shape
     * to collision shape so {@code noOcclusion()} solid blocks still cast exact pixel-accurate
     * shadows. Performs lossless collinear merging first, then minimum-bloat reduction to at most
     * two exact {@code 1/16}-block AABBs.
     */
    private static long occupancyFineFromShape(final ClientLevel level, final BlockState state, final BlockPos pos) {
        VoxelShape shape = null;
        try {
            shape = state.getOcclusionShape(level, pos);
        } catch (final RuntimeException ignored) {
            // Fall through to collision shape
        }
        if (shape == null || shape.isEmpty()) {
            try {
                shape = state.getCollisionShape(level, pos);
            } catch (final RuntimeException ignored) {
                return 0L;
            }
        }
        if (shape == null || shape.isEmpty()) {
            return 0L;
        }
        final List<AABB> boxes = shape.toAabbs();
        final int rawCount = boxes.size();
        if (rawCount == 0) {
            return 0L;
        }
        int count = 0;
        for (int i = 0; i < rawCount; i++) {
            final AABB box = boxes.get(i);
            final double minX = Math.max(0.0d, Math.min(1.0d, box.minX));
            final double minY = Math.max(0.0d, Math.min(1.0d, box.minY));
            final double minZ = Math.max(0.0d, Math.min(1.0d, box.minZ));
            final double maxX = Math.max(0.0d, Math.min(1.0d, box.maxX));
            final double maxY = Math.max(0.0d, Math.min(1.0d, box.maxY));
            final double maxZ = Math.max(0.0d, Math.min(1.0d, box.maxZ));
            if (maxX - minX <= 1.0e-5d || maxY - minY <= 1.0e-5d || maxZ - minZ <= 1.0e-5d) {
                continue;
            }
            int x0 = Mth.clamp((int) Math.round(minX * 16.0d), 0, 15);
            int y0 = Mth.clamp((int) Math.round(minY * 16.0d), 0, 15);
            int z0 = Mth.clamp((int) Math.round(minZ * 16.0d), 0, 15);
            int x1 = Mth.clamp((int) Math.round(maxX * 16.0d), 1, 16);
            int y1 = Mth.clamp((int) Math.round(maxY * 16.0d), 1, 16);
            int z1 = Mth.clamp((int) Math.round(maxZ * 16.0d), 1, 16);
            if (x1 <= x0) {
                if (x0 < 16) {
                    x1 = x0 + 1;
                } else {
                    x0 = 15;
                    x1 = 16;
                }
            }
            if (y1 <= y0) {
                if (y0 < 16) {
                    y1 = y0 + 1;
                } else {
                    y0 = 15;
                    y1 = 16;
                }
            }
            if (z1 <= z0) {
                if (z0 < 16) {
                    z1 = z0 + 1;
                } else {
                    z0 = 15;
                    z1 = 16;
                }
            }
            if (x0 == 0 && y0 == 0 && z0 == 0 && x1 == 16 && y1 == 16 && z1 == 16) {
                return -1L;
            }
            if (count < MAX_SHAPE_BOXES) {
                BX0[count] = x0;
                BY0[count] = y0;
                BZ0[count] = z0;
                BX1[count] = x1;
                BY1[count] = y1;
                BZ1[count] = z1;
                count++;
            } else {
                final int last = MAX_SHAPE_BOXES - 1;
                if (x0 < BX0[last]) BX0[last] = x0;
                if (y0 < BY0[last]) BY0[last] = y0;
                if (z0 < BZ0[last]) BZ0[last] = z0;
                if (x1 > BX1[last]) BX1[last] = x1;
                if (y1 > BY1[last]) BY1[last] = y1;
                if (z1 > BZ1[last]) BZ1[last] = z1;
            }
        }
        if (count == 0) {
            return 0L;
        }
        // Pass 1: exact lossless elimination (containment + touching collinear boxes sharing 2 axes)
        if (count > 1) {
            boolean merged = true;
            while (merged && count > 1) {
                merged = false;
                for (int i = 0; i < count && !merged; i++) {
                    for (int j = i + 1; j < count; j++) {
                        if (BX0[j] >= BX0[i] && BX1[j] <= BX1[i]
                                && BY0[j] >= BY0[i] && BY1[j] <= BY1[i]
                                && BZ0[j] >= BZ0[i] && BZ1[j] <= BZ1[i]) {
                            removeBox(j, --count);
                            merged = true;
                            break;
                        }
                        if (BX0[i] >= BX0[j] && BX1[i] <= BX1[j]
                                && BY0[i] >= BY0[j] && BY1[i] <= BY1[j]
                                && BZ0[i] >= BZ0[j] && BZ1[i] <= BZ1[j]) {
                            copyBox(j, i);
                            removeBox(j, --count);
                            merged = true;
                            break;
                        }
                        final boolean sameYZ = BY0[i] == BY0[j] && BY1[i] == BY1[j]
                                && BZ0[i] == BZ0[j] && BZ1[i] == BZ1[j]
                                && BX0[i] <= BX1[j] && BX0[j] <= BX1[i];
                        final boolean sameXZ = BX0[i] == BX0[j] && BX1[i] == BX1[j]
                                && BZ0[i] == BZ0[j] && BZ1[i] == BZ1[j]
                                && BY0[i] <= BY1[j] && BY0[j] <= BY1[i];
                        final boolean sameXY = BX0[i] == BX0[j] && BX1[i] == BX1[j]
                                && BY0[i] == BY0[j] && BY1[i] == BY1[j]
                                && BZ0[i] <= BZ1[j] && BZ0[j] <= BZ1[i];
                        if (sameYZ || sameXZ || sameXY) {
                            BX0[i] = Math.min(BX0[i], BX0[j]);
                            BY0[i] = Math.min(BY0[i], BY0[j]);
                            BZ0[i] = Math.min(BZ0[i], BZ0[j]);
                            BX1[i] = Math.max(BX1[i], BX1[j]);
                            BY1[i] = Math.max(BY1[i], BY1[j]);
                            BZ1[i] = Math.max(BZ1[i], BZ1[j]);
                            removeBox(j, --count);
                            merged = true;
                            break;
                        }
                    }
                }
            }
        }
        // Double slabs / split full cubes collapse losslessly into [0..16]^3
        if (count == 1 && BX0[0] == 0 && BY0[0] == 0 && BZ0[0] == 0
                && BX1[0] == 16 && BY1[0] == 16 && BZ1[0] == 16) {
            return -1L;
        }
        // Pass 2: for multi-part shapes (3+ boxes like connected fences/walls), greedily merge the
        // pair that adds the least empty bloat volume until at most 2 exact 1/16 AABBs remain.
        while (count > 2) {
            int bestI = 0;
            int bestJ = 1;
            int bestBloat = Integer.MAX_VALUE;
            int bestUnionVol = Integer.MAX_VALUE;
            for (int i = 0; i < count; i++) {
                final int volI = (BX1[i] - BX0[i]) * (BY1[i] - BY0[i]) * (BZ1[i] - BZ0[i]);
                for (int j = i + 1; j < count; j++) {
                    final int volJ = (BX1[j] - BX0[j]) * (BY1[j] - BY0[j]) * (BZ1[j] - BZ0[j]);
                    final int ux0 = Math.min(BX0[i], BX0[j]);
                    final int uy0 = Math.min(BY0[i], BY0[j]);
                    final int uz0 = Math.min(BZ0[i], BZ0[j]);
                    final int ux1 = Math.max(BX1[i], BX1[j]);
                    final int uy1 = Math.max(BY1[i], BY1[j]);
                    final int uz1 = Math.max(BZ1[i], BZ1[j]);
                    final int unionVol = (ux1 - ux0) * (uy1 - uy0) * (uz1 - uz0);
                    final int ix = Math.max(0, Math.min(BX1[i], BX1[j]) - Math.max(BX0[i], BX0[j]));
                    final int iy = Math.max(0, Math.min(BY1[i], BY1[j]) - Math.max(BY0[i], BY0[j]));
                    final int iz = Math.max(0, Math.min(BZ1[i], BZ1[j]) - Math.max(BZ0[i], BZ0[j]));
                    final int bloat = unionVol - (volI + volJ - ix * iy * iz);
                    if (bloat < bestBloat || (bloat == bestBloat && unionVol < bestUnionVol)) {
                        bestBloat = bloat;
                        bestUnionVol = unionVol;
                        bestI = i;
                        bestJ = j;
                    }
                }
            }
            BX0[bestI] = Math.min(BX0[bestI], BX0[bestJ]);
            BY0[bestI] = Math.min(BY0[bestI], BY0[bestJ]);
            BZ0[bestI] = Math.min(BZ0[bestI], BZ0[bestJ]);
            BX1[bestI] = Math.max(BX1[bestI], BX1[bestJ]);
            BY1[bestI] = Math.max(BY1[bestI], BY1[bestJ]);
            BZ1[bestI] = Math.max(BZ1[bestI], BZ1[bestJ]);
            removeBox(bestJ, --count);
        }
        // Put the larger box in AABB #0 for faster GLSL early-out
        if (count == 2) {
            final int vol0 = (BX1[0] - BX0[0]) * (BY1[0] - BY0[0]) * (BZ1[0] - BZ0[0]);
            final int vol1 = (BX1[1] - BX0[1]) * (BY1[1] - BY0[1]) * (BZ1[1] - BZ0[1]);
            if (vol1 > vol0) {
                final int tx0 = BX0[0];
                final int ty0 = BY0[0];
                final int tz0 = BZ0[0];
                final int tx1 = BX1[0];
                final int ty1 = BY1[0];
                final int tz1 = BZ1[0];
                copyBox(1, 0);
                BX0[1] = tx0;
                BY0[1] = ty0;
                BZ0[1] = tz0;
                BX1[1] = tx1;
                BY1[1] = ty1;
                BZ1[1] = tz1;
            }
        }
        final int lo = packBox(BX0[0], BY0[0], BZ0[0], BX1[0], BY1[0], BZ1[0])
                | FLAG_HAS_BOX0
                | (count > 1 ? FLAG_HAS_BOX1 : 0);
        final int hi = count > 1 ? packBox(BX0[1], BY0[1], BZ0[1], BX1[1], BY1[1], BZ1[1]) : 0;
        return (lo & 0xFFFFFFFFL) | ((long) hi << 32);
    }

    private static void upload(final int texture, final int size, final ByteBuffer data) {
        GL11.glBindTexture(GL12.GL_TEXTURE_3D, texture);
        final int half = size >> 1;
        final boolean hasMip = half >= 1;
        GL11.glTexParameteri(GL12.GL_TEXTURE_3D, GL11.GL_TEXTURE_MIN_FILTER,
                hasMip ? GL11.GL_NEAREST_MIPMAP_NEAREST : GL11.GL_NEAREST);
        GL11.glTexParameteri(GL12.GL_TEXTURE_3D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_NEAREST);
        GL11.glTexParameteri(GL12.GL_TEXTURE_3D, GL12.GL_TEXTURE_BASE_LEVEL, 0);
        GL11.glTexParameteri(GL12.GL_TEXTURE_3D, GL12.GL_TEXTURE_MAX_LEVEL, hasMip ? 1 : 0);
        GL11.glTexParameteri(GL12.GL_TEXTURE_3D, GL11.GL_TEXTURE_WRAP_S, GL12.GL_CLAMP_TO_EDGE);
        GL11.glTexParameteri(GL12.GL_TEXTURE_3D, GL11.GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE);
        GL11.glTexParameteri(GL12.GL_TEXTURE_3D, GL12.GL_TEXTURE_WRAP_R, GL12.GL_CLAMP_TO_EDGE);

        final int[] names = {
                GL11.GL_UNPACK_ALIGNMENT, GL11.GL_UNPACK_ROW_LENGTH, GL11.GL_UNPACK_SKIP_ROWS,
                GL11.GL_UNPACK_SKIP_PIXELS, GL12.GL_UNPACK_IMAGE_HEIGHT, GL12.GL_UNPACK_SKIP_IMAGES
        };
        final int[] saved = new int[names.length];
        for (int i = 0; i < names.length; i++) {
            saved[i] = GL11.glGetInteger(names[i]);
            GL11.glPixelStorei(names[i], i == 0 ? 1 : 0);
        }
        final int unpackBuffer = GL11.glGetInteger(GL21.GL_PIXEL_UNPACK_BUFFER_BINDING);
        GL15.glBindBuffer(GL21.GL_PIXEL_UNPACK_BUFFER, 0);
        GL12.glTexImage3D(GL12.GL_TEXTURE_3D, 0, GL30.GL_R8, size, size, size, 0, GL11.GL_RED, GL11.GL_UNSIGNED_BYTE, data);
        if (hasMip) {
            final int mipCount = half * half * half;
            if (mipScratch == null || mipScratch.capacity() < mipCount) {
                mipScratch = BufferUtils.createByteBuffer(mipCount);
            }
            final ByteBuffer mip = mipScratch;
            mip.clear();
            for (int mz = 0; mz < half; mz++) {
                final int z0 = mz << 1;
                final int z1 = Math.min(size - 1, z0 + 1);
                for (int my = 0; my < half; my++) {
                    final int y0 = my << 1;
                    final int y1 = Math.min(size - 1, y0 + 1);
                    for (int mx = 0; mx < half; mx++) {
                        final int x0 = mx << 1;
                        final int x1 = Math.min(size - 1, x0 + 1);
                        final int any = (data.get((z0 * size + y0) * size + x0) & 0xFF)
                                | (data.get((z0 * size + y0) * size + x1) & 0xFF)
                                | (data.get((z0 * size + y1) * size + x0) & 0xFF)
                                | (data.get((z0 * size + y1) * size + x1) & 0xFF)
                                | (data.get((z1 * size + y0) * size + x0) & 0xFF)
                                | (data.get((z1 * size + y0) * size + x1) & 0xFF)
                                | (data.get((z1 * size + y1) * size + x0) & 0xFF)
                                | (data.get((z1 * size + y1) * size + x1) & 0xFF);
                        mip.put((mz * half + my) * half + mx, any != 0 ? (byte) 255 : (byte) 0);
                    }
                }
            }
            mip.position(0).limit(mipCount);
            GL12.glTexImage3D(GL12.GL_TEXTURE_3D, 1, GL30.GL_R8, half, half, half, 0, GL11.GL_RED, GL11.GL_UNSIGNED_BYTE, mip);
        }
        GL15.glBindBuffer(GL21.GL_PIXEL_UNPACK_BUFFER, unpackBuffer);
        for (int i = 0; i < names.length; i++) {
            GL11.glPixelStorei(names[i], saved[i]);
        }
        GL11.glBindTexture(GL12.GL_TEXTURE_3D, 0);
    }

    /** Uploads a 64-bit {@code GL_RG32UI} Dual-AABB 3D texture ({@code uvec2(lo32, hi32)} per block). */
    private static void uploadFine(final int texture, final int size, final IntBuffer data) {
        GL11.glBindTexture(GL12.GL_TEXTURE_3D, texture);
        GL11.glTexParameteri(GL12.GL_TEXTURE_3D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_NEAREST);
        GL11.glTexParameteri(GL12.GL_TEXTURE_3D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_NEAREST);
        GL11.glTexParameteri(GL12.GL_TEXTURE_3D, GL12.GL_TEXTURE_BASE_LEVEL, 0);
        GL11.glTexParameteri(GL12.GL_TEXTURE_3D, GL12.GL_TEXTURE_MAX_LEVEL, 0);
        GL11.glTexParameteri(GL12.GL_TEXTURE_3D, GL11.GL_TEXTURE_WRAP_S, GL12.GL_CLAMP_TO_EDGE);
        GL11.glTexParameteri(GL12.GL_TEXTURE_3D, GL11.GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE);
        GL11.glTexParameteri(GL12.GL_TEXTURE_3D, GL12.GL_TEXTURE_WRAP_R, GL12.GL_CLAMP_TO_EDGE);

        final int[] names = {
                GL11.GL_UNPACK_ALIGNMENT, GL11.GL_UNPACK_ROW_LENGTH, GL11.GL_UNPACK_SKIP_ROWS,
                GL11.GL_UNPACK_SKIP_PIXELS, GL12.GL_UNPACK_IMAGE_HEIGHT, GL12.GL_UNPACK_SKIP_IMAGES
        };
        final int[] saved = new int[names.length];
        for (int i = 0; i < names.length; i++) {
            saved[i] = GL11.glGetInteger(names[i]);
            GL11.glPixelStorei(names[i], i == 0 ? 4 : 0);
        }
        final int unpackBuffer = GL11.glGetInteger(GL21.GL_PIXEL_UNPACK_BUFFER_BINDING);
        GL15.glBindBuffer(GL21.GL_PIXEL_UNPACK_BUFFER, 0);
        GL12.glTexImage3D(
                GL12.GL_TEXTURE_3D, 0, GL30.GL_RG32UI, size, size, size, 0,
                GL30.GL_RG_INTEGER, GL11.GL_UNSIGNED_INT, data
        );
        GL15.glBindBuffer(GL21.GL_PIXEL_UNPACK_BUFFER, unpackBuffer);
        for (int i = 0; i < names.length; i++) {
            GL11.glPixelStorei(names[i], saved[i]);
        }
        GL11.glBindTexture(GL12.GL_TEXTURE_3D, 0);
    }

    /** Called by {@code ClientLevelMixin} on block updates (covers both world and VS2 shipyard positions). */
    public static void blockChanged(final BlockPos pos) {
        if (pos == null || GRIDS.isEmpty()) {
            return;
        }
        final int x = pos.getX();
        final int y = pos.getY();
        final int z = pos.getZ();
        for (final Grid grid : GRIDS.values()) {
            if (grid.contains(x, y, z)) {
                grid.dirty = true;
                grid.nextZ = 0; // W3: restart amortized scan from slice 0 so earlier slices pick up updates
            }
        }
    }

    /** Called on {@code ChunkEvent.Load} to rebuild any grids overlapping the newly loaded chunk. */
    public static void chunkLoaded(final int chunkX, final int chunkZ) {
        if (GRIDS.isEmpty()) {
            return;
        }
        final int minX = chunkX << 4;
        final int minZ = chunkZ << 4;
        for (final Grid grid : GRIDS.values()) {
            if (grid.minX < minX + 16 && grid.minX + grid.worldSpan > minX
                    && grid.minZ < minZ + 16 && grid.minZ + grid.worldSpan > minZ) {
                grid.dirty = true;
                grid.nextZ = 0; // W3: restart amortized scan from slice 0
            }
        }
    }

    /** Deletes all cached occlusion textures (e.g. on dimension change or logout). */
    public static void clear() {
        for (final Grid grid : GRIDS.values()) {
            LightGl.deleteTexture(grid.texture);
            LightGl.deleteTexture(grid.fineTexture);
            grid.staging = null;
            grid.fineStaging = null;
        }
        GRIDS.clear();
        trackedLevel = null;
    }

    /** Full shutdown cleanup including the fallback empty 3D textures. */
    static void shutdown() {
        clear();
        LightGl.deleteTexture(emptyTexture);
        emptyTexture = 0;
        LightGl.deleteTexture(emptyFineTexture);
        emptyFineTexture = 0;
        mipScratch = null;
    }
}
