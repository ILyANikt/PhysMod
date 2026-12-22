package com.physmod.postfx.client;

import com.physmod.chemlight.ChemlightEntity;
import com.physmod.chemlight.ChemlightVariant;
import com.physmod.config.PhysModServerConfig;
import com.physmod.lights.client.ClientLightManager;
import com.physmod.lights.model.LightAnchorType;
import com.physmod.lights.model.LightColors;
import com.physmod.lights.model.LightData;
import net.minecraft.client.Camera;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;

import java.util.List;

/**
 * Client-only collector that gathers up to {@value #MAX_LIGHTS} highest-impact light sources for
 * {@code volumetric.fsh} real volumetric light scattering:
 * <ol>
 *   <li>Vanilla &amp; modded Minecraft emissive blocks (torches, lanterns, soul lanterns, lava,
 *       glowstone, sea lanterns, campfires, beacons, redstone lamps, end rods, shroomlights,
 *       froglights, crying obsidian, etc.) via an amortized 18&times;10&times;18 scan refreshed
 *       every 4 client ticks or 1.5 blocks of camera movement.</li>
 *   <li>FrontMine Custom Lights ({@link ClientLightManager}) across STATIC, FOLLOW, FLASHLIGHT,
 *       and Valkyrien Skies ship anchors within 48 blocks.</li>
 *   <li>Nearby thrown {@link ChemlightEntity} glowsticks within 24 blocks.</li>
 * </ol>
 *
 * <p>Uses pre-allocated flat {@code float[]} uniform buffers for zero per-frame array allocation.</p>
 */
public final class ClientVolumetricLightCollector {

    public static final int MAX_LIGHTS = 16;
    private static final int MAX_VANILLA = 12;

    // 18 x 10 x 18 centered scan box (dx in -9..+8, dy in -5..+4, dz in -9..+8)
    private static final int SCAN_MIN_XZ = -9;
    private static final int SCAN_MAX_XZ = 8;
    private static final int SCAN_MIN_Y = -5;
    private static final int SCAN_MAX_Y = 4;
    private static final int MIN_BLOCK_EMISSION = 8;
    private static final long SCAN_INTERVAL_TICKS = 4L;
    private static final double SCAN_MOVE_SQ = 1.5d * 1.5d;

    private static final double CUSTOM_LIGHT_MAX_DIST_SQ = 48.0d * 48.0d;
    private static final double CHEMLIGHT_MAX_DIST_SQ = 24.0d * 24.0d;

    // Pre-allocated uniform upload buffers (MAX_LIGHTS vec4s each)
    private static final float[] POS_RAD = new float[MAX_LIGHTS * 4];
    private static final float[] COL_INT = new float[MAX_LIGHTS * 4];
    private static final float[] OUT_SCORES = new float[MAX_LIGHTS];
    private static int activeCount = 0;

    // Pre-allocated amortized vanilla block-emitter cache (world coordinates)
    private static final double[] VAN_X = new double[MAX_VANILLA];
    private static final double[] VAN_Y = new double[MAX_VANILLA];
    private static final double[] VAN_Z = new double[MAX_VANILLA];
    private static final float[] VAN_RAD = new float[MAX_VANILLA];
    private static final float[] VAN_R = new float[MAX_VANILLA];
    private static final float[] VAN_G = new float[MAX_VANILLA];
    private static final float[] VAN_B = new float[MAX_VANILLA];
    private static final float[] VAN_INT = new float[MAX_VANILLA];
    private static final float[] VAN_SCORE = new float[MAX_VANILLA];
    private static int vanillaCount = 0;

    private static final BlockPos.MutableBlockPos SCRATCH_POS = new BlockPos.MutableBlockPos();

    private static java.lang.ref.WeakReference<ClientLevel> lastScanLevelRef = new java.lang.ref.WeakReference<>(null);
    private static long lastScanGameTime = Long.MIN_VALUE;
    private static double lastScanX = Double.NaN;
    private static double lastScanY = Double.NaN;
    private static double lastScanZ = Double.NaN;

    private ClientVolumetricLightCollector() {
    }

    public static int count() {
        return activeCount;
    }

    public static float[] posRad() {
        return POS_RAD;
    }

    public static float[] colInt() {
        return COL_INT;
    }

    /** Clears active per-frame output count without discarding the amortized vanilla block cache. */
    public static void clearActive() {
        activeCount = 0;
    }

    /** Resets all cached light state on world unload / client logout. */
    public static void clear() {
        activeCount = 0;
        vanillaCount = 0;
        lastScanLevelRef = new java.lang.ref.WeakReference<>(null);
        lastScanGameTime = Long.MIN_VALUE;
        lastScanX = Double.NaN;
        lastScanY = Double.NaN;
        lastScanZ = Double.NaN;
    }

    /**
     * Collects, merges, and ranks up to {@value #MAX_LIGHTS} vanilla block lights, FrontMine
     * Custom Lights, and thrown {@link ChemlightEntity} glowsticks in camera-relative coordinates.
     */
    public static void collect(
            final ClientLevel level,
            final Camera camera,
            final float partialTick,
            final double timeSec
    ) {
        activeCount = 0;
        if (level == null || camera == null) {
            return;
        }
        final Vec3 camPos = camera.getPosition();
        final double camX = camPos.x;
        final double camY = camPos.y;
        final double camZ = camPos.z;

        // 1. Refresh amortized vanilla block-light cache every 4 ticks or >= 1.5 blocks movement
        maybeRefreshVanillaLights(level, camX, camY, camZ);
        for (int i = 0; i < vanillaCount; i++) {
            final float dx = (float) (VAN_X[i] - camX);
            final float dy = (float) (VAN_Y[i] - camY);
            final float dz = (float) (VAN_Z[i] - camZ);
            final float distSq = dx * dx + dy * dy + dz * dz;
            insertRanked(dx, dy, dz, VAN_RAD[i], VAN_R[i], VAN_G[i], VAN_B[i], VAN_INT[i], distSq);
        }

        final boolean irActive = com.physmod.nvg.client.ClientNvgManager.isIrVisionActive();

        // 2. FrontMine Custom Lights (STATIC, FOLLOW, FLASHLIGHT, VS_SHIP) within 48 blocks
        if (ClientLightManager.activeCount() > 0) {
            final List<LightData> customLights = ClientLightManager.allLights();
            for (int i = 0, n = customLights.size(); i < n; i++) {
                final LightData data = customLights.get(i);
                if (!data.enabled() || data.intensity() <= 0.01f || LightColors.isDark(data.color())) {
                    continue;
                }
                if (data.infrared() && !irActive) {
                    continue;
                }
                Vec3 worldPos = ClientLightManager.resolveWorldPos(level, data, partialTick);
                if (data.anchorType() == LightAnchorType.FLASHLIGHT) {
                    // Offset flashlight scattering origin slightly forward along beam so mist in front glows naturally
                    final Vec3 dir = ClientLightManager.resolveWorldDirection(level, data, partialTick);
                    worldPos = worldPos.add(dir.x * 1.8d, dir.y * 1.8d, dir.z * 1.8d);
                }
                final double ddx = worldPos.x - camX;
                final double ddy = worldPos.y - camY;
                final double ddz = worldPos.z - camZ;
                final double distSq = ddx * ddx + ddy * ddy + ddz * ddz;
                if (distSq > CUSTOM_LIGHT_MAX_DIST_SQ) {
                    continue;
                }
                final float[] rgb = LightColors.parseRgb(data.color(), timeSec);
                final float radius = Mth.clamp((data.radius() + data.distance()) * 1.85f + 2.5f, 4.5f, 38.0f);
                final float intensity = Mth.clamp(data.intensity() * 0.60f, 0.10f, 3.0f);
                insertRanked((float) ddx, (float) ddy, (float) ddz, radius,
                        rgb[0], rgb[1], rgb[2], intensity, (float) distSq);
            }
        }

        // 3. Thrown ChemlightEntities within 24 blocks
        final float chemBaseRad = Math.max(4.0f, (float) PhysModServerConfig.getChemlightLightRadius());
        final float chemBaseInt = (float) PhysModServerConfig.getChemlightLightIntensity();
        if (chemBaseInt > 0.01f) {
            for (final Entity entity : level.entitiesForRendering()) {
                if (!(entity instanceof ChemlightEntity cl) || !cl.isAlive()) {
                    continue;
                }
                if (cl.isInfrared() && !irActive) {
                    continue;
                }
                final float fade = cl.getFadeFactor(partialTick);
                if (fade <= 0.01f) {
                    continue;
                }
                final double ex = Mth.lerp(partialTick, cl.xo, cl.getX());
                final double ey = Mth.lerp(partialTick, cl.yo, cl.getY()) + 0.14d;
                final double ez = Mth.lerp(partialTick, cl.zo, cl.getZ());
                final double ddx = ex - camX;
                final double ddy = ey - camY;
                final double ddz = ez - camZ;
                final double distSq = ddx * ddx + ddy * ddy + ddz * ddz;
                if (distSq > CHEMLIGHT_MAX_DIST_SQ) {
                    continue;
                }
                final float radius = chemBaseRad * (0.65f + 0.35f * fade);
                final float intensity = Mth.clamp(chemBaseInt * 0.85f * fade, 0.05f, 2.2f);
                if (cl.isInfrared()) {
                    insertRanked((float) ddx, (float) ddy, (float) ddz, radius,
                            0.91f, 1.0f, 0.94f, intensity, (float) distSq);
                } else {
                    final ChemlightVariant variant = cl.getVariant();
                    insertRanked((float) ddx, (float) ddy, (float) ddz, radius,
                            variant.red(), variant.green(), variant.blue(), intensity, (float) distSq);
                }
            }
        }
    }

    private static void maybeRefreshVanillaLights(
            final ClientLevel level,
            final double camX,
            final double camY,
            final double camZ
    ) {
        final long gameTime = level.getGameTime();
        final boolean levelChanged = level != lastScanLevelRef.get();
        final boolean tickElapsed = lastScanGameTime == Long.MIN_VALUE
                || gameTime < lastScanGameTime
                || (gameTime - lastScanGameTime) >= SCAN_INTERVAL_TICKS;
        final double mdx = camX - lastScanX;
        final double mdy = camY - lastScanY;
        final double mdz = camZ - lastScanZ;
        final boolean movedEnough = !Double.isFinite(lastScanX)
                || (mdx * mdx + mdy * mdy + mdz * mdz) >= SCAN_MOVE_SQ;

        if (!levelChanged && !tickElapsed && !movedEnough) {
            return;
        }

        lastScanLevelRef = new java.lang.ref.WeakReference<>(level);
        lastScanGameTime = gameTime;
        lastScanX = camX;
        lastScanY = camY;
        lastScanZ = camZ;
        vanillaCount = 0;

        final int baseX = Mth.floor(camX);
        final int baseY = Mth.floor(camY);
        final int baseZ = Mth.floor(camZ);
        final int minBuildY = level.getMinBuildHeight();
        final int maxBuildY = level.getMaxBuildHeight();
        final int yStart = Math.max(minBuildY, baseY + SCAN_MIN_Y);
        final int yEnd = Math.min(maxBuildY - 1, baseY + SCAN_MAX_Y);
        if (yStart > yEnd) {
            return;
        }

        for (int ox = SCAN_MIN_XZ; ox <= SCAN_MAX_XZ; ox++) {
            final int bx = baseX + ox;
            final int cx = bx >> 4;
            for (int oz = SCAN_MIN_XZ; oz <= SCAN_MAX_XZ; oz++) {
                final int bz = baseZ + oz;
                final int cz = bz >> 4;
                if (!level.hasChunk(cx, cz)) {
                    continue;
                }
                final double wx = bx + 0.5d;
                final double wz = bz + 0.5d;
                final double dx = wx - camX;
                final double dz = wz - camZ;
                final double horizSq = dx * dx + dz * dz;

                for (int by = yStart; by <= yEnd; by++) {
                    SCRATCH_POS.set(bx, by, bz);
                    final BlockState state = level.getBlockState(SCRATCH_POS);
                    final int emission = state.getLightEmission(level, SCRATCH_POS);
                    if (emission < MIN_BLOCK_EMISSION) {
                        continue;
                    }
                    final double wy = by + 0.5d;
                    final double dy = wy - camY;
                    final float distSq = (float) (horizSq + dy * dy);
                    final float intensity = emission / 15.0f;
                    final float radius = 4.0f + emission * 0.65f;
                    final int rgb = classifyBlockLightColor(state.getBlock());
                    final float r = ((rgb >> 16) & 0xFF) / 255.0f;
                    final float g = ((rgb >> 8) & 0xFF) / 255.0f;
                    final float b = (rgb & 0xFF) / 255.0f;
                    insertVanilla(wx, wy, wz, radius, r, g, b, intensity, distSq);
                }
            }
        }
    }

    private static int classifyBlockLightColor(final Block block) {
        if (block == Blocks.SOUL_TORCH || block == Blocks.SOUL_WALL_TORCH
                || block == Blocks.SOUL_LANTERN || block == Blocks.SOUL_CAMPFIRE
                || block == Blocks.SOUL_FIRE) {
            return 0x4CE8FF; // Electric cyan
        }
        if (block == Blocks.SEA_LANTERN || block == Blocks.CONDUIT) {
            return 0xA6F2FF; // Cool aqua
        }
        if (block == Blocks.LAVA || block == Blocks.LAVA_CAULDRON
                || block == Blocks.MAGMA_BLOCK || block == Blocks.JACK_O_LANTERN
                || block == Blocks.FIRE) {
            return 0xFF6B1A; // Deep molten orange
        }
        if (block == Blocks.REDSTONE_TORCH || block == Blocks.REDSTONE_WALL_TORCH
                || block == Blocks.REDSTONE_ORE || block == Blocks.DEEPSLATE_REDSTONE_ORE) {
            return 0xFF4228; // Crimson-red glow
        }
        if (block == Blocks.REDSTONE_LAMP) {
            return 0xFF9C42; // Warm amber
        }
        if (block == Blocks.END_ROD || block == Blocks.BEACON || block == Blocks.PEARLESCENT_FROGLIGHT) {
            return 0xFFFDF5; // Crisp white
        }
        if (block == Blocks.VERDANT_FROGLIGHT) {
            return 0x8CFFBE; // Soft mint
        }
        if (block == Blocks.OCHRE_FROGLIGHT) {
            return 0xFFE494; // Warm ochre
        }
        if (block == Blocks.CRYING_OBSIDIAN || block == Blocks.RESPAWN_ANCHOR
                || block == Blocks.AMETHYST_CLUSTER) {
            return 0xB45CFF; // Mystic violet
        }
        // Torch, Lantern, Glowstone, Campfire, Shroomlight, modded warm lights
        return 0xFFAE52;
    }

    private static void insertVanilla(
            final double wx, final double wy, final double wz,
            final float radius,
            final float r, final float g, final float b,
            final float intensity,
            final float distSq
    ) {
        final float score = intensity / Math.max(2.0f, distSq);
        if (vanillaCount == MAX_VANILLA && score <= VAN_SCORE[MAX_VANILLA - 1]) {
            return;
        }
        int pos = vanillaCount < MAX_VANILLA ? vanillaCount++ : MAX_VANILLA - 1;
        while (pos > 0 && score > VAN_SCORE[pos - 1]) {
            VAN_X[pos] = VAN_X[pos - 1];
            VAN_Y[pos] = VAN_Y[pos - 1];
            VAN_Z[pos] = VAN_Z[pos - 1];
            VAN_RAD[pos] = VAN_RAD[pos - 1];
            VAN_R[pos] = VAN_R[pos - 1];
            VAN_G[pos] = VAN_G[pos - 1];
            VAN_B[pos] = VAN_B[pos - 1];
            VAN_INT[pos] = VAN_INT[pos - 1];
            VAN_SCORE[pos] = VAN_SCORE[pos - 1];
            pos--;
        }
        VAN_X[pos] = wx;
        VAN_Y[pos] = wy;
        VAN_Z[pos] = wz;
        VAN_RAD[pos] = radius;
        VAN_R[pos] = r;
        VAN_G[pos] = g;
        VAN_B[pos] = b;
        VAN_INT[pos] = intensity;
        VAN_SCORE[pos] = score;
    }

    private static void insertRanked(
            final float dx, final float dy, final float dz,
            final float radius,
            final float r, final float g, final float b,
            final float intensity,
            final float distSq
    ) {
        final float score = intensity / Math.max(2.0f, distSq);
        if (activeCount == MAX_LIGHTS && score <= OUT_SCORES[MAX_LIGHTS - 1]) {
            return;
        }
        int pos = activeCount < MAX_LIGHTS ? activeCount++ : MAX_LIGHTS - 1;
        while (pos > 0 && score > OUT_SCORES[pos - 1]) {
            final int dst4 = pos * 4;
            final int src4 = (pos - 1) * 4;
            POS_RAD[dst4] = POS_RAD[src4];
            POS_RAD[dst4 + 1] = POS_RAD[src4 + 1];
            POS_RAD[dst4 + 2] = POS_RAD[src4 + 2];
            POS_RAD[dst4 + 3] = POS_RAD[src4 + 3];
            COL_INT[dst4] = COL_INT[src4];
            COL_INT[dst4 + 1] = COL_INT[src4 + 1];
            COL_INT[dst4 + 2] = COL_INT[src4 + 2];
            COL_INT[dst4 + 3] = COL_INT[src4 + 3];
            OUT_SCORES[pos] = OUT_SCORES[pos - 1];
            pos--;
        }
        final int idx4 = pos * 4;
        POS_RAD[idx4] = dx;
        POS_RAD[idx4 + 1] = dy;
        POS_RAD[idx4 + 2] = dz;
        POS_RAD[idx4 + 3] = radius;
        COL_INT[idx4] = r;
        COL_INT[idx4 + 1] = g;
        COL_INT[idx4 + 2] = b;
        COL_INT[idx4 + 3] = intensity;
        OUT_SCORES[pos] = score;
    }
}
