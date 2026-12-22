package com.physmod.postfx.client;

import com.physmod.PhysMod;
import com.physmod.postfx.client.gui.FogEmitterScreen;
import com.physmod.postfx.content.FogEmitterBlockEntity;
import com.physmod.postfx.model.FogEmitterConfig;
import com.physmod.postfx.model.WorldAtmosphereConfig;
import com.physmod.util.EditorPermissions;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.util.Mth;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.material.FogType;
import net.minecraft.world.phys.Vec3;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.client.event.ClientPlayerNetworkEvent;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;
import org.jetbrains.annotations.Nullable;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Client-only cache of 3D world-space Fog/Dust/Light-Shaft emitters, nearest-{@value #MAX_VOLUMES}
 * uniform packer for {@code volumetric.fsh}, live GUI preview override, and zero-GC
 * {@value #MAX_DUST}-slot floating dust particle pool with smooth configurable fade-in and fade-out.
 */
@Mod.EventBusSubscriber(modid = PhysMod.MOD_ID, value = Dist.CLIENT, bus = Mod.EventBusSubscriber.Bus.FORGE)
public final class ClientFogEmitterManager {

    public static final int MAX_VOLUMES = 8;
    public static final float MAX_VIEW_DIST = 96.0f;
    private static final float DUST_MAX_SPAWN_DIST = 40.0f;
    public static final int MAX_DUST = 256;

    // Synced server emitters for current dimension
    private static final Map<BlockPos, FogEmitterConfig> SERVER_EMITTERS = new LinkedHashMap<>();

    // Live GUI preview override (while FogEmitterScreen is open)
    @Nullable
    private static BlockPos previewPos = null;
    @Nullable
    private static FogEmitterConfig previewConfig = null;

    // Pre-allocated flat uniform buffers for volumetric.fsh (MAX_VOLUMES vec4s each)
    private static final float[] VOL_CENTER_SHAPE = new float[MAX_VOLUMES * 4];
    private static final float[] VOL_HALF_SIZE_DENS = new float[MAX_VOLUMES * 4];
    private static final float[] VOL_COLOR_SCATTER = new float[MAX_VOLUMES * 4];
    private static final float[] VOL_PARAMS = new float[MAX_VOLUMES * 4];
    private static final float[] VOL_NOISE_DUST = new float[MAX_VOLUMES * 4];
    private static final float[] VOL_SORT_DIST = new float[MAX_VOLUMES];
    private static int activeVolumeCount = 0;
    private static boolean activeVolumesScatterLight = false;

    // Zero-GC Structure-of-Arrays dust mote pool (read directly by ClientFogEmitterRenderer)
    static final float[] DUST_X = new float[MAX_DUST];
    static final float[] DUST_Y = new float[MAX_DUST];
    static final float[] DUST_Z = new float[MAX_DUST];
    static final float[] DUST_PX = new float[MAX_DUST];
    static final float[] DUST_PY = new float[MAX_DUST];
    static final float[] DUST_PZ = new float[MAX_DUST];
    private static final float[] DUST_VX = new float[MAX_DUST];
    private static final float[] DUST_VY = new float[MAX_DUST];
    private static final float[] DUST_VZ = new float[MAX_DUST];
    static final float[] DUST_R = new float[MAX_DUST];
    static final float[] DUST_G = new float[MAX_DUST];
    static final float[] DUST_B = new float[MAX_DUST];
    static final float[] DUST_SIZE = new float[MAX_DUST];
    static final float[] DUST_ALPHA = new float[MAX_DUST];
    static final float[] DUST_PHASE = new float[MAX_DUST];
    static final int[] DUST_AGE = new int[MAX_DUST];
    static final int[] DUST_MAX_AGE = new int[MAX_DUST];
    static final int[] DUST_FADE_IN = new int[MAX_DUST];
    static final int[] DUST_FADE_OUT = new int[MAX_DUST];
    static int activeDustCount = 0;

    private static final float[] SCRATCH_VEC3 = new float[3];
    private static final float[] SCRATCH_VEL3 = new float[3];

    private ClientFogEmitterManager() {
    }

    // ------------------------------------------------------------------
    // Sync, Preview & GUI Opening
    // ------------------------------------------------------------------

    public static void applyServerSync(final Map<BlockPos, FogEmitterConfig> emitters) {
        SERVER_EMITTERS.clear();
        activeDustCount = 0;
        if (emitters != null) {
            for (final Map.Entry<BlockPos, FogEmitterConfig> e : emitters.entrySet()) {
                SERVER_EMITTERS.put(e.getKey().immutable(), e.getValue().sanitized());
            }
        }
    }

    /** Optimistically updates local server cache on Save &amp; Apply to avoid any 1-tick snap. */
    public static void applyLocalOptimistic(final BlockPos pos, final FogEmitterConfig cfg) {
        if (pos != null && cfg != null) {
            SERVER_EMITTERS.put(pos.immutable(), cfg.sanitized());
        }
    }

    public static void setPreviewOverride(@Nullable final BlockPos pos, @Nullable final FogEmitterConfig cfg) {
        if (pos == null || cfg == null) {
            previewPos = null;
            previewConfig = null;
        } else {
            previewPos = pos.immutable();
            previewConfig = cfg.sanitized();
        }
    }

    public static void clearPreviewOverride() {
        previewPos = null;
        previewConfig = null;
    }

    @Nullable
    public static BlockPos getPreviewPos() {
        return previewPos;
    }

    public static FogEmitterConfig getEffectiveConfig(final BlockPos pos) {
        if (previewPos != null && previewConfig != null && previewPos.equals(pos)) {
            return previewConfig;
        }
        final FogEmitterConfig synced = SERVER_EMITTERS.get(pos);
        if (synced != null) {
            return synced;
        }
        final Minecraft mc = Minecraft.getInstance();
        if (mc != null && mc.level != null && mc.level.getBlockEntity(pos) instanceof FogEmitterBlockEntity be) {
            return be.getConfig();
        }
        return FogEmitterConfig.DEFAULT;
    }

    public static Map<BlockPos, FogEmitterConfig> serverEmittersView() {
        return Collections.unmodifiableMap(SERVER_EMITTERS);
    }

    public static boolean hasAnyEmitter() {
        return !SERVER_EMITTERS.isEmpty() || previewConfig != null;
    }

    public static int activeDustCount() {
        return activeDustCount;
    }

    /** Opens {@link FogEmitterScreen} directly on the client for Creative players. */
    public static void openEditorScreen(final BlockPos pos) {
        final Minecraft mc = Minecraft.getInstance();
        if (mc == null || mc.player == null || mc.level == null || !EditorPermissions.canUseEditor(mc.player)) {
            return;
        }
        final BlockPos immutablePos = pos.immutable();
        final FogEmitterConfig initial = getEffectiveConfig(immutablePos);
        mc.setScreen(new FogEmitterScreen(immutablePos, initial));
    }

    // ------------------------------------------------------------------
    // Nearest-8 Visible 3D Volumes Uniform Packing (volumetric.fsh)
    // ------------------------------------------------------------------

    /** Fast check used by {@link PostFxRenderer} to decide if depth capture &amp; volumetric pass are needed. */
    public static boolean needsVolumetricPass(@Nullable final Camera camera) {
        if (!hasAnyEmitter() || camera == null || camera.getFluidInCamera() != FogType.NONE) {
            return false;
        }
        final Vec3 camPos = camera.getPosition();
        if (previewPos != null && previewConfig != null && isWithinViewDist(previewPos, previewConfig, camPos)) {
            return true;
        }
        for (final Map.Entry<BlockPos, FogEmitterConfig> e : SERVER_EMITTERS.entrySet()) {
            final BlockPos p = e.getKey();
            if (previewPos != null && previewPos.equals(p)) {
                continue;
            }
            if (isWithinViewDist(p, e.getValue(), camPos)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isWithinViewDist(final BlockPos pos, final FogEmitterConfig cfg, final Vec3 camPos) {
        if (!cfg.hasVisibleVolume()) {
            return false;
        }
        final double cx = pos.getX() + 0.5d + cfg.offsetX();
        final double cy = pos.getY() + 0.5d + cfg.offsetY();
        final double cz = pos.getZ() + 0.5d + cfg.offsetZ();
        final double dx = cx - camPos.x;
        final double dy = cy - camPos.y;
        final double dz = cz - camPos.z;
        final double maxDist = MAX_VIEW_DIST + cfg.boundingRadius();
        return (dx * dx + dy * dy + dz * dz) <= maxDist * maxDist;
    }

    public static void clearActiveVolumes() {
        activeVolumeCount = 0;
        activeVolumesScatterLight = false;
    }

    /** Collects and sorts the closest {@value #MAX_VOLUMES} visible 3D fog/shaft volumes in camera-relative space. */
    public static void collectVisibleVolumes(@Nullable final Camera camera) {
        activeVolumeCount = 0;
        activeVolumesScatterLight = false;
        if (!hasAnyEmitter() || camera == null || camera.getFluidInCamera() != FogType.NONE) {
            return;
        }
        final Vec3 camPos = camera.getPosition();
        if (previewPos != null && previewConfig != null) {
            considerVolume(previewPos, previewConfig, camPos);
        }
        for (final Map.Entry<BlockPos, FogEmitterConfig> e : SERVER_EMITTERS.entrySet()) {
            final BlockPos pos = e.getKey();
            if (previewPos != null && previewPos.equals(pos)) {
                continue;
            }
            considerVolume(pos, e.getValue(), camPos);
        }
    }

    private static void considerVolume(final BlockPos pos, final FogEmitterConfig cfg, final Vec3 camPos) {
        if (!cfg.hasVisibleVolume()) {
            return;
        }
        final float rx = (float) (pos.getX() + 0.5d + cfg.offsetX() - camPos.x);
        final float ry = (float) (pos.getY() + 0.5d + cfg.offsetY() - camPos.y);
        final float rz = (float) (pos.getZ() + 0.5d + cfg.offsetZ() - camPos.z);
        final float boundRad = cfg.boundingRadius();
        final float distCenter = (float) Math.sqrt(rx * rx + ry * ry + rz * rz);
        final float distSurf = Math.max(0.0f, distCenter - boundRad);
        if (distSurf >= MAX_VIEW_DIST) {
            return;
        }
        if (activeVolumeCount == MAX_VOLUMES && distSurf >= VOL_SORT_DIST[MAX_VOLUMES - 1]) {
            return;
        }

        final float fadeStart = MAX_VIEW_DIST * 0.72f;
        final float fadeT = Mth.clamp((distSurf - fadeStart) / Math.max(1.0f, MAX_VIEW_DIST - fadeStart), 0.0f, 1.0f);
        final float fadeFactor = 1.0f - (fadeT * fadeT * (3.0f - 2.0f * fadeT));
        if (fadeFactor <= 0.002f) {
            return;
        }

        int idx = activeVolumeCount < MAX_VOLUMES ? activeVolumeCount++ : MAX_VOLUMES - 1;
        while (idx > 0 && distSurf < VOL_SORT_DIST[idx - 1]) {
            copyVolumeSlot(idx - 1, idx);
            idx--;
        }

        VOL_SORT_DIST[idx] = distSurf;
        final int o = idx * 4;
        VOL_CENTER_SHAPE[o] = rx;
        VOL_CENTER_SHAPE[o + 1] = ry;
        VOL_CENTER_SHAPE[o + 2] = rz;
        VOL_CENTER_SHAPE[o + 3] = (float) cfg.shape();

        VOL_HALF_SIZE_DENS[o] = cfg.sizeX() * 0.5f;
        VOL_HALF_SIZE_DENS[o + 1] = cfg.sizeY() * 0.5f;
        VOL_HALF_SIZE_DENS[o + 2] = cfg.sizeZ() * 0.5f;
        VOL_HALF_SIZE_DENS[o + 3] = cfg.density();

        final int rgb = cfg.color();
        VOL_COLOR_SCATTER[o] = ((rgb >> 16) & 0xFF) / 255.0f;
        VOL_COLOR_SCATTER[o + 1] = ((rgb >> 8) & 0xFF) / 255.0f;
        VOL_COLOR_SCATTER[o + 2] = (rgb & 0xFF) / 255.0f;
        VOL_COLOR_SCATTER[o + 3] = cfg.lightScatter();

        VOL_PARAMS[o] = cfg.edgeSoftness();
        VOL_PARAMS[o + 1] = cfg.groundHug();
        VOL_PARAMS[o + 2] = cfg.yawDeg() * Mth.DEG_TO_RAD;
        VOL_PARAMS[o + 3] = cfg.pitchDeg() * Mth.DEG_TO_RAD;

        VOL_NOISE_DUST[o] = cfg.noiseSpeed();
        VOL_NOISE_DUST[o + 1] = cfg.dustEnabled() ? cfg.dustDensity() : 0.0f;
        VOL_NOISE_DUST[o + 2] = fadeFactor;
        VOL_NOISE_DUST[o + 3] = 0.0f;

        if (cfg.lightScatter() > 0.005f) {
            activeVolumesScatterLight = true;
        }
    }

    private static void copyVolumeSlot(final int srcIdx, final int dstIdx) {
        VOL_SORT_DIST[dstIdx] = VOL_SORT_DIST[srcIdx];
        final int s = srcIdx * 4;
        final int d = dstIdx * 4;
        for (int k = 0; k < 4; k++) {
            VOL_CENTER_SHAPE[d + k] = VOL_CENTER_SHAPE[s + k];
            VOL_HALF_SIZE_DENS[d + k] = VOL_HALF_SIZE_DENS[s + k];
            VOL_COLOR_SCATTER[d + k] = VOL_COLOR_SCATTER[s + k];
            VOL_PARAMS[d + k] = VOL_PARAMS[s + k];
            VOL_NOISE_DUST[d + k] = VOL_NOISE_DUST[s + k];
        }
    }

    public static int activeVolumeCount() {
        return activeVolumeCount;
    }

    public static boolean anyActiveVolumeScattersLight() {
        return activeVolumesScatterLight;
    }

    public static float[] volCenterShape() { return VOL_CENTER_SHAPE; }
    public static float[] volHalfSizeDens() { return VOL_HALF_SIZE_DENS; }
    public static float[] volColorScatter() { return VOL_COLOR_SCATTER; }
    public static float[] volParams() { return VOL_PARAMS; }
    public static float[] volNoiseDust() { return VOL_NOISE_DUST; }

    // ------------------------------------------------------------------
    // Shared Local <-> World Rotation (Exact Match with volumetric.fsh)
    // ------------------------------------------------------------------

    /**
     * Transforms a volume-local offset {@code (lx, ly, lz)} into world-space offset using
     * {@code Ry(yawRad) * Rx(pitchRad)} — exact inverse of {@code volumetric.fsh}'s {@code worldToLocal}.
     */
    public static void localToWorld(
            final float lx, final float ly, final float lz,
            final float yawRad, final float pitchRad,
            final float[] out3
    ) {
        final float cp = Mth.cos(pitchRad);
        final float sp = Mth.sin(pitchRad);
        final float cy = Mth.cos(yawRad);
        final float sy = Mth.sin(yawRad);
        final float y1 = ly * cp - lz * sp;
        final float z1 = ly * sp + lz * cp;
        out3[0] = lx * cy + z1 * sy;
        out3[1] = y1;
        out3[2] = -lx * sy + z1 * cy;
    }

    // ------------------------------------------------------------------
    // Smooth Fade-In / Fade-Out 3D Floating Dust Pool (ClientTickEvent.END)
    // ------------------------------------------------------------------

    @SubscribeEvent
    public static void onClientTick(final TickEvent.ClientTickEvent event) {
        if (event.phase != TickEvent.Phase.END) {
            return;
        }
        final Minecraft mc = Minecraft.getInstance();
        if (mc == null || mc.level == null || mc.player == null || mc.isPaused()) {
            return;
        }

        // 1. Advance existing dust motes (O(N), zero allocations, O(1) swap-remove on expiry)
        final float tickTime = (mc.level.getGameTime() & 0xFFFFL) * 0.05f;
        int i = 0;
        while (i < activeDustCount) {
            final int nextAge = DUST_AGE[i] + 1;
            if (nextAge >= DUST_MAX_AGE[i]) {
                removeDustSlot(i);
                continue;
            }
            DUST_AGE[i] = nextAge;
            DUST_PX[i] = DUST_X[i];
            DUST_PY[i] = DUST_Y[i];
            DUST_PZ[i] = DUST_Z[i];

            final float ph = DUST_PHASE[i];
            final float swirlX = Mth.sin(tickTime * 1.4f + ph) * 0.0032f;
            final float swirlY = Mth.cos(tickTime * 1.1f + ph * 1.7f) * 0.0020f;
            final float swirlZ = Mth.cos(tickTime * 1.3f + ph * 0.8f) * 0.0032f;

            DUST_X[i] += DUST_VX[i] + swirlX;
            DUST_Y[i] += DUST_VY[i] + swirlY;
            DUST_Z[i] += DUST_VZ[i] + swirlZ;
            i++;
        }

        if (PostFxEditorBypass.shouldBypassPostFx(mc)) {
            return;
        }

        final RandomSource rng = mc.level.getRandom();
        final double px = mc.player.getX();
        final double py = mc.player.getY() + 1.2d;
        final double pz = mc.player.getZ();

        // 2. Spawn dust inside nearby FogEmitter volumes
        if (previewPos != null && previewConfig != null) {
            spawnEmitterDust(previewPos, previewConfig, px, py, pz, rng);
        }
        if (!SERVER_EMITTERS.isEmpty()) {
            for (final Map.Entry<BlockPos, FogEmitterConfig> entry : SERVER_EMITTERS.entrySet()) {
                if (activeDustCount >= MAX_DUST) {
                    break;
                }
                final BlockPos pos = entry.getKey();
                if (previewPos != null && previewPos.equals(pos)) {
                    continue;
                }
                spawnEmitterDust(pos, entry.getValue(), px, py, pz, rng);
            }
        }

        // 3. Also spawn smooth fade-in/fade-out dust for active zone volumetric dust
        if (activeDustCount < MAX_DUST && ClientAtmosphereRenderer.needsVolumetric()) {
            final ClientPostFxManager.BlendedAtmosphere atmo = ClientPostFxManager.getBlendedAtmosphere();
            if (atmo != null && atmo.weight() > 0.02f) {
                final WorldAtmosphereConfig cfg = atmo.config();
                final float strength = cfg.volDustStrength() * atmo.weight();
                if (strength > 0.01f) {
                    spawnZoneVolumetricDust(px, py, pz, cfg.volColor(), strength, rng);
                }
            }
        }
    }

    private static void spawnEmitterDust(
            final BlockPos pos,
            final FogEmitterConfig cfg,
            final double playerX, final double playerY, final double playerZ,
            final RandomSource rng
    ) {
        if (activeDustCount >= MAX_DUST || !cfg.hasVisibleDust()) {
            return;
        }
        final float cx = pos.getX() + 0.5f + cfg.offsetX();
        final float cy = pos.getY() + 0.5f + cfg.offsetY();
        final float cz = pos.getZ() + 0.5f + cfg.offsetZ();
        final double dx = cx - playerX;
        final double dy = cy - playerY;
        final double dz = cz - playerZ;
        final float boundRad = cfg.boundingRadius();
        final double maxDist = DUST_MAX_SPAWN_DIST + boundRad;
        if ((dx * dx + dy * dy + dz * dz) > maxDist * maxDist) {
            return;
        }

        final float volScale = Mth.clamp((float) Math.pow(cfg.sizeX() * cfg.sizeY() * cfg.sizeZ(), 0.28d) * 0.26f, 0.55f, 2.3f);
        final float expected = cfg.dustDensity() * volScale * 0.52f;
        int toSpawn = (int) expected;
        if (rng.nextFloat() < (expected - toSpawn)) {
            toSpawn++;
        }
        if (toSpawn <= 0) {
            return;
        }

        final float hx = cfg.sizeX() * 0.5f;
        final float hy = cfg.sizeY() * 0.5f;
        final float hz = cfg.sizeZ() * 0.5f;
        final float yawRad = cfg.yawDeg() * Mth.DEG_TO_RAD;
        final float pitchRad = cfg.pitchDeg() * Mth.DEG_TO_RAD;
        final int shape = cfg.shape();

        final int rgb = cfg.color();
        final float lift = shape == FogEmitterConfig.SHAPE_LIGHT_SHAFT ? 0.52f : 0.30f;
        final float r = Mth.lerp(lift, ((rgb >> 16) & 0xFF) / 255.0f, 1.0f);
        final float g = Mth.lerp(lift, ((rgb >> 8) & 0xFF) / 255.0f, 1.0f);
        final float b = Mth.lerp(lift, (rgb & 0xFF) / 255.0f, 1.0f);

        final float baseSpeed = 0.0035f + cfg.dustSpeed() * 0.025f;
        final int fadeIn = cfg.dustFadeInTicks();
        final int fadeOut = cfg.dustFadeOutTicks();

        for (int s = 0; s < toSpawn && activeDustCount < MAX_DUST; s++) {
            float lx;
            float ly;
            float lz;
            if (shape == FogEmitterConfig.SHAPE_ELLIPSOID) {
                float sx = 0.0f, sy = 0.0f, sz = 0.0f;
                for (int tries = 0; tries < 4; tries++) {
                    sx = rng.nextFloat() * 2.0f - 1.0f;
                    sy = rng.nextFloat() * 2.0f - 1.0f;
                    sz = rng.nextFloat() * 2.0f - 1.0f;
                    if (sx * sx + sy * sy + sz * sz <= 0.90f) {
                        break;
                    }
                }
                lx = sx * hx * 0.92f;
                ly = sy * hy * 0.92f;
                lz = sz * hz * 0.92f;
            } else if (shape == FogEmitterConfig.SHAPE_CYLINDER) {
                final float ang = rng.nextFloat() * Mth.TWO_PI;
                final float rad = Mth.sqrt(rng.nextFloat()) * 0.90f;
                lx = Mth.cos(ang) * rad * hx;
                lz = Mth.sin(ang) * rad * hz;
                ly = (rng.nextFloat() * 2.0f - 1.0f) * hy * 0.92f;
            } else if (shape == FogEmitterConfig.SHAPE_LIGHT_SHAFT) {
                final float hNorm = 0.08f + rng.nextFloat() * 0.84f;
                final float beamScale = Mth.lerp(hNorm, 0.92f, 0.64f);
                final float ang = rng.nextFloat() * Mth.TWO_PI;
                final float rad = Mth.sqrt(rng.nextFloat()) * beamScale;
                lx = Mth.cos(ang) * rad * hx;
                lz = Mth.sin(ang) * rad * hz;
                ly = (hNorm * 2.0f - 1.0f) * hy;
            } else {
                lx = (rng.nextFloat() * 2.0f - 1.0f) * hx * 0.94f;
                lz = (rng.nextFloat() * 2.0f - 1.0f) * hz * 0.94f;
                final float hRand = cfg.groundHug() > 0.15f
                        ? (float) Math.pow(rng.nextFloat(), 1.0f + cfg.groundHug() * 1.1f)
                        : rng.nextFloat();
                ly = (hRand * 2.0f - 1.0f) * hy * 0.92f;
            }

            localToWorld(lx, ly, lz, yawRad, pitchRad, SCRATCH_VEC3);
            final float wx = cx + SCRATCH_VEC3[0];
            final float wy = cy + SCRATCH_VEC3[1];
            final float wz = cz + SCRATCH_VEC3[2];

            // Gently tumble motes downward along light shaft axis or swirl inside fog volume
            final float lvx = (rng.nextFloat() - 0.5f) * baseSpeed * 1.4f;
            final float lvy = shape == FogEmitterConfig.SHAPE_LIGHT_SHAFT
                    ? -baseSpeed * (0.45f + rng.nextFloat() * 0.55f)
                    : (rng.nextFloat() - 0.45f) * baseSpeed * 0.85f;
            final float lvz = (rng.nextFloat() - 0.5f) * baseSpeed * 1.4f;
            localToWorld(lvx, lvy, lvz, yawRad, pitchRad, SCRATCH_VEL3);

            final int holdTicks = 18 + rng.nextInt(44);
            final float size = (shape == FogEmitterConfig.SHAPE_LIGHT_SHAFT ? 0.032f : 0.028f)
                    + rng.nextFloat() * 0.034f;
            final float alpha = (shape == FogEmitterConfig.SHAPE_LIGHT_SHAFT ? 0.52f : 0.36f)
                    + rng.nextFloat() * 0.28f;

            addDustSlot(
                    wx, wy, wz,
                    SCRATCH_VEL3[0], SCRATCH_VEL3[1], SCRATCH_VEL3[2],
                    r, g, b,
                    size, alpha,
                    rng.nextFloat() * Mth.TWO_PI,
                    fadeIn + fadeOut + holdTicks,
                    fadeIn, fadeOut
            );
        }
    }

    private static void spawnZoneVolumetricDust(
            final double playerX, final double playerY, final double playerZ,
            final int volColor, final float strength,
            final RandomSource rng
    ) {
        final float expected = strength * 1.15f;
        int toSpawn = (int) expected;
        if (rng.nextFloat() < (expected - toSpawn)) {
            toSpawn++;
        }
        final float r = Mth.lerp(0.38f, ((volColor >> 16) & 0xFF) / 255.0f, 1.0f);
        final float g = Mth.lerp(0.38f, ((volColor >> 8) & 0xFF) / 255.0f, 1.0f);
        final float b = Mth.lerp(0.38f, (volColor & 0xFF) / 255.0f, 1.0f);

        for (int s = 0; s < toSpawn && activeDustCount < MAX_DUST; s++) {
            final float wx = (float) (playerX + (rng.nextFloat() * 2.0f - 1.0f) * 16.0f);
            final float wy = (float) (playerY + (rng.nextFloat() * 2.0f - 0.7f) * 7.0f);
            final float wz = (float) (playerZ + (rng.nextFloat() * 2.0f - 1.0f) * 16.0f);
            final float vx = (rng.nextFloat() - 0.5f) * 0.010f;
            final float vy = -0.002f + (rng.nextFloat() - 0.5f) * 0.008f;
            final float vz = (rng.nextFloat() - 0.5f) * 0.010f;
            final int fadeIn = 20;
            final int fadeOut = 25;
            final int maxAge = fadeIn + fadeOut + 25 + rng.nextInt(45);
            addDustSlot(
                    wx, wy, wz, vx, vy, vz,
                    r, g, b,
                    0.026f + rng.nextFloat() * 0.030f,
                    (0.30f + rng.nextFloat() * 0.28f) * Mth.clamp(strength * 1.25f, 0.2f, 1.0f),
                    rng.nextFloat() * Mth.TWO_PI,
                    maxAge, fadeIn, fadeOut
            );
        }
    }

    private static void addDustSlot(
            final float x, final float y, final float z,
            final float vx, final float vy, final float vz,
            final float r, final float g, final float b,
            final float size, final float alpha, final float phase,
            final int maxAge, final int fadeIn, final int fadeOut
    ) {
        if (activeDustCount >= MAX_DUST) {
            return;
        }
        final int idx = activeDustCount++;
        DUST_X[idx] = x;
        DUST_Y[idx] = y;
        DUST_Z[idx] = z;
        DUST_PX[idx] = x;
        DUST_PY[idx] = y;
        DUST_PZ[idx] = z;
        DUST_VX[idx] = vx;
        DUST_VY[idx] = vy;
        DUST_VZ[idx] = vz;
        DUST_R[idx] = r;
        DUST_G[idx] = g;
        DUST_B[idx] = b;
        DUST_SIZE[idx] = size;
        DUST_ALPHA[idx] = alpha;
        DUST_PHASE[idx] = phase;
        DUST_AGE[idx] = 0;
        DUST_MAX_AGE[idx] = Math.max(4, maxAge);
        DUST_FADE_IN[idx] = Math.max(1, fadeIn);
        DUST_FADE_OUT[idx] = Math.max(1, fadeOut);
    }

    private static void removeDustSlot(final int idx) {
        final int last = --activeDustCount;
        if (idx != last) {
            DUST_X[idx] = DUST_X[last];
            DUST_Y[idx] = DUST_Y[last];
            DUST_Z[idx] = DUST_Z[last];
            DUST_PX[idx] = DUST_PX[last];
            DUST_PY[idx] = DUST_PY[last];
            DUST_PZ[idx] = DUST_PZ[last];
            DUST_VX[idx] = DUST_VX[last];
            DUST_VY[idx] = DUST_VY[last];
            DUST_VZ[idx] = DUST_VZ[last];
            DUST_R[idx] = DUST_R[last];
            DUST_G[idx] = DUST_G[last];
            DUST_B[idx] = DUST_B[last];
            DUST_SIZE[idx] = DUST_SIZE[last];
            DUST_ALPHA[idx] = DUST_ALPHA[last];
            DUST_PHASE[idx] = DUST_PHASE[last];
            DUST_AGE[idx] = DUST_AGE[last];
            DUST_MAX_AGE[idx] = DUST_MAX_AGE[last];
            DUST_FADE_IN[idx] = DUST_FADE_IN[last];
            DUST_FADE_OUT[idx] = DUST_FADE_OUT[last];
        }
    }

    @SubscribeEvent
    public static void onClientLogout(final ClientPlayerNetworkEvent.LoggingOut event) {
        SERVER_EMITTERS.clear();
        clearPreviewOverride();
        clearActiveVolumes();
        activeDustCount = 0;
    }
}
