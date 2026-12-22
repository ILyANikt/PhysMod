package com.physmod.postfx.client;

import com.mojang.blaze3d.platform.GlStateManager;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.BufferUploader;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.Tesselator;
import com.mojang.blaze3d.vertex.VertexBuffer;
import com.mojang.blaze3d.vertex.VertexFormat;
import com.mojang.math.Axis;
import com.physmod.PhysMod;
import com.physmod.lights.client.LightShaderCompat;
import com.physmod.postfx.model.AstroEphemeris;
import com.physmod.postfx.model.WorldAtmosphereConfig;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.DimensionSpecialEffects;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.client.renderer.ShaderInstance;
import net.minecraft.client.renderer.texture.AbstractTexture;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.packs.resources.Resource;
import net.minecraft.server.packs.resources.ResourceManager;
import net.minecraft.server.packs.resources.ResourceManagerReloadListener;
import net.minecraft.util.Mth;
import net.minecraft.world.level.material.FogType;
import net.minecraft.world.phys.Vec3;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.client.event.ClientPlayerNetworkEvent;
import net.minecraftforge.client.event.RegisterClientReloadListenersEvent;
import net.minecraftforge.client.event.RegisterShadersEvent;
import net.minecraftforge.event.GameShuttingDownEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;
import org.jetbrains.annotations.Nullable;
import org.joml.Matrix4f;
import org.joml.Vector3f;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL12;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Realistic Northern-Hemisphere Astronomical Sky renderer invoked from {@code LevelRendererSkyMixin}
 * at the tail of {@code LevelRenderer.renderSky}.
 *
 * <p>Preserves native Minecraft dynamic daytime sky, sunrise/sunset glow, clouds, rain, and
 * thunder while replacing vanilla's blocky sun, moon, and star dots with five mathematically
 * aligned astronomical layers:</p>
 * <ol>
 *   <li><b>Starless Diffuse Milky Way</b> ({@code milkyway_diffuse.png}, Celestial J2000 static VBO).</li>
 *   <li><b>Deep-Sky Objects (DSOs)</b> — M31, M42, M45, M33, M8, NGC 7000 oriented at exact J2000 RA/Dec.</li>
 *   <li><b>Real Catalog Stars</b> ({@code stars_catalog.bin}) — Ballesteros blackbody RGB + scotopic
 *       desaturation packed into 3 static GPU magnitude-bucket {@link VertexBuffer}s (3 draw calls
 *       total, zero per-star CPU work per frame, twilight &amp; Bortle-aware, subtle organic twinkle).</li>
 *   <li><b>Procedural soft-edged white-hot solar disc</b> ({@code frontmine:astro_sun} core shader, true
 *       ~0.533° base diameter at 1×, default 3.8× visual scale ≈ 2.0°, pure max white at zenith, floored
 *       at the post-glow sky so it never darkens the visible backdrop, wide smooth limb merge — no dark ring) + continuous analytic Mie sky-glow
 *       ({@code frontmine:astro_sunglow}) synced to Minecraft's solar path — no textured sprite,
 *       no finite halo ring.</li>
 *   <li><b>Real-Time 3D Sphere-Shaded NASA LRO/LOLA Moon</b> ({@code frontmine:astro_moon} core
 *       shader) with tangent-space crater shadows along the terminator, cool Earthshine, and opaque
 *       disc alpha so stars &amp; Milky Way never shine through the dark lunar limb (plus graceful
 *       Oculus/fallback rendering).</li>
 * </ol>
 *
 * <p>Strictly OpenGL 3.2 Core / concrete JOML only; zero VRAM leaks (all {@link VertexBuffer}s
 * closed cleanly on reload and shutdown).</p>
 */
public final class AstroSkyRenderer {

    private static final int CATALOG_MAGIC = ('F' << 24) | ('S' << 16) | ('T' << 8) | 'R';
    private static final int CATALOG_VERSION = 1;
    private static final int MAX_CATALOG_STARS = 65536;

    private static final float MILKY_WAY_RADIUS = 98.0f;
    private static final float DSO_RADIUS = 97.0f;
    private static final float STAR_RADIUS = 96.0f;
    private static final float HORIZON_MASK_RADIUS = 95.0f;
    private static final float SUN_DIST = 94.0f;
    private static final float MOON_DIST = 93.0f;
    /**
     * True solar angular radius 0.2665° (~0.533° full diameter at 1×): quad half-size = 94 * tan(0.2665°) ≈ 0.437.
     * Multiplied by {@code astroSunScale} (default 3.8 → ~2.0° full diameter, max 15.0 → ~8.0°).
     * The physical 0.53° disc is a micro-dot at MC FOV without zoom, hence the artistic enlargement.
     */
    private static final float SUN_DISC_HALF_SIZE = (float) (SUN_DIST * Math.tan(Math.toRadians(0.2665)));

    private static final int MW_SEGS_LON = 72;
    private static final int MW_SEGS_LAT = 36;
    private static final int HORIZON_SEGS = 48;
    private static final int FALLBACK_MOON_SEGS = 28;

    // Inward sun sky-glow cube (world space, radius 90): 8 unit corners + 6 faces x 2 triangles.
    // Cull is disabled during sky draws, so winding is irrelevant.
    private static final float SUN_GLOW_RADIUS = 90.0f;
    private static final float[] GLOW_CUBE_CORNERS = {
            -1.0f, -1.0f, -1.0f,   1.0f, -1.0f, -1.0f,   1.0f,  1.0f, -1.0f,  -1.0f,  1.0f, -1.0f,
            -1.0f, -1.0f,  1.0f,   1.0f, -1.0f,  1.0f,   1.0f,  1.0f,  1.0f,  -1.0f,  1.0f,  1.0f
    };
    private static final int[] GLOW_CUBE_TRIS = {
            0, 1, 2,  0, 2, 3,   // -Z face
            5, 4, 7,  5, 7, 6,   // +Z face
            4, 0, 3,  4, 3, 7,   // -X face
            1, 5, 6,  1, 6, 2,   // +X face
            3, 2, 6,  3, 6, 7,   // +Y face
            4, 5, 1,  4, 1, 0    // -Y face
    };
    /** Reused scratch vectors for bringing SunDir / WorldUp into the baked sky space (zero per-frame allocs). */
    private static final Vector3f GLOW_SCRATCH_SUN = new Vector3f();
    private static final Vector3f GLOW_SCRATCH_UP = new Vector3f();
    /**
     * CPU mirror of the {@code astro_sunglow} scatter state for the CURRENT frame, filled by
     * {@link #drawSunSkyGlow} (single source of truth for the glare params — never re-derived) and
     * read by the solar disc's post-glow sky-floor (M-1, v0.1.50 audit). {@code active} is false when
     * the glow layer was skipped (shaderpack / registration failure / negligible intensity), in which
     * case the visible backdrop IS the vanilla sky. Render-thread only; reused, zero per-frame allocs.
     */
    private static final class SunGlareState {
        boolean active;
        float intensity;
        float spread;
        float glowR;
        float glowG;
        float glowB;
    }
    private static final SunGlareState SUN_GLARE = new SunGlareState();
    /** Registration-time supplier so the glow draw never allocates a capturing lambda per frame. */
    private static volatile java.util.function.Supplier<ShaderInstance> GLOW_SHADER_SUPPLIER = () -> null;
    /** Registration-time supplier for the procedural solar disc shader (zero per-frame allocs). */
    private static volatile java.util.function.Supplier<ShaderInstance> SUN_SHADER_SUPPLIER = () -> null;
    /** Registration-time supplier for the 22° ice-crystal halo shader (zero per-frame allocs). */
    private static volatile java.util.function.Supplier<ShaderInstance> HALO_SHADER_SUPPLIER = () -> null;
    /** tan(24°): half-angle of the 22° halo billboard (22° ring + outer fade margin). */
    private static final float HALO_TAN_HALF = (float) Math.tan(Math.toRadians(24.0));
    /** Rotation-only moon matrix (excludes the camera base) for the true-sun terminator transform. */
    private static final Matrix4f MOON_ROT_SCRATCH = new Matrix4f();
    /** Reused scratch vectors for sun/moon world dirs and the moon-local light dir (zero per-frame allocs). */
    private static final Vector3f MOON_LIGHT_SCRATCH = new Vector3f();
    private static final Vector3f MOON_SUN_DIR_SCRATCH = new Vector3f();
    private static final Vector3f MOON_DIR_SCRATCH = new Vector3f();

    private static final long START_NANOS = System.nanoTime();

    private static final ResourceLocation CATALOG_LOC = PhysMod.id("astro/stars_catalog.bin");
    // sun_real.png is no longer referenced: the solar disc is fully procedural (frontmine:astro_sun).
    // sun_halo.png remains in use ONLY for the soft moonlight glow halo (drawRealisticMoon).
    private static final ResourceLocation SUN_HALO_TEX = PhysMod.id("textures/postfx/astro/sun_halo.png");
    private static final ResourceLocation SUN_CORONA_TEX = PhysMod.id("textures/postfx/astro/sun_corona.png");
    private static final ResourceLocation MOON_ALBEDO_TEX = PhysMod.id("textures/postfx/astro/moon_albedo.png");
    private static final ResourceLocation MOON_NORMAL_TEX = PhysMod.id("textures/postfx/astro/moon_normal.png");
    private static final ResourceLocation MILKY_WAY_TEX = PhysMod.id("textures/postfx/astro/milkyway_diffuse.png");
    private static final ResourceLocation STAR_PSF_TEX = PhysMod.id("textures/postfx/astro/star_psf.png");

    private static final class DsoSpec {
        final ResourceLocation texture;
        final float boost;
        final float[] cx = new float[4];
        final float[] cy = new float[4];
        final float[] cz = new float[4];

        DsoSpec(final String texName,
                final double raDeg,
                final double decDeg,
                final double widthDeg,
                final double heightDeg,
                final double paDeg,
                final float boost) {
            this.texture = PhysMod.id("textures/postfx/astro/" + texName);
            this.boost = boost;

            final double ra = Math.toRadians(raDeg);
            final double dec = Math.toRadians(decDeg);
            final double cosDec = Math.cos(dec);
            final double dx = cosDec * Math.sin(ra);
            final double dy = Math.sin(dec);
            final double dz = cosDec * Math.cos(ra);

            // Local East = normalize(cross((0,1,0), dir)) = normalize((dz, 0, -dx))
            double ex = dz;
            double ey = 0.0;
            double ez = -dx;
            final double eLen = Math.sqrt(ex * ex + ez * ez);
            if (eLen > 1.0e-6) {
                ex /= eLen;
                ez /= eLen;
            } else {
                ex = 1.0;
                ez = 0.0;
            }
            // Local North = normalize(cross(dir, east))
            double nx = dy * ez - dz * ey;
            double ny = dz * ex - dx * ez;
            double nz = dx * ey - dy * ex;
            final double nLen = Math.sqrt(nx * nx + ny * ny + nz * nz);
            if (nLen > 1.0e-6) {
                nx /= nLen;
                ny /= nLen;
                nz /= nLen;
            }

            // Position angle (North through East)
            final double pa = Math.toRadians(paDeg);
            final double cosPa = Math.cos(pa);
            final double sinPa = Math.sin(pa);
            final double ux = nx * cosPa + ex * sinPa;
            final double uy = ny * cosPa + ey * sinPa;
            final double uz = nz * cosPa + ez * sinPa;
            final double vx = -nx * sinPa + ex * cosPa;
            final double vy = -ny * sinPa + ey * cosPa;
            final double vz = -nz * sinPa + ez * cosPa;

            // Gentle visual scaling so real angular diameters remain recognizable at Minecraft FOV
            final double halfW = DSO_RADIUS * Math.tan(Math.toRadians(widthDeg * 0.5)) * 1.45;
            final double halfH = DSO_RADIUS * Math.tan(Math.toRadians(heightDeg * 0.5)) * 1.45;

            final double bx = dx * DSO_RADIUS;
            final double by = dy * DSO_RADIUS;
            final double bz = dz * DSO_RADIUS;

            // 4 corners: (-u,-v), (+u,-v), (+u,+v), (-u,+v)
            setCorner(0, bx - ux * halfW - vx * halfH, by - uy * halfW - vy * halfH, bz - uz * halfW - vz * halfH);
            setCorner(1, bx + ux * halfW - vx * halfH, by + uy * halfW - vy * halfH, bz + uz * halfW - vz * halfH);
            setCorner(2, bx + ux * halfW + vx * halfH, by + uy * halfW + vy * halfH, bz + uz * halfW + vz * halfH);
            setCorner(3, bx - ux * halfW + vx * halfH, by - uy * halfW + vy * halfH, bz - uz * halfW + vz * halfH);
        }

        private void setCorner(final int idx, final double x, final double y, final double z) {
            this.cx[idx] = (float) x;
            this.cy[idx] = (float) y;
            this.cz[idx] = (float) z;
        }
    }

    private static final DsoSpec[] DSOS = new DsoSpec[] {
            new DsoSpec("dso_m31.png",     10.685,  41.269, 3.2, 1.1, 35.0, 1.15f),
            new DsoSpec("dso_m42.png",     83.820,  -5.388, 1.2, 1.2,  0.0, 1.25f),
            new DsoSpec("dso_m45.png",     56.658,  24.178, 2.1, 2.1,  0.0, 1.10f),
            new DsoSpec("dso_m33.png",     23.458,  30.660, 1.2, 0.8, 23.0, 0.85f),
            new DsoSpec("dso_m8.png",     270.904, -24.387, 1.5, 0.8, 12.0, 1.05f),
            new DsoSpec("dso_ngc7000.png",314.821,  44.529, 2.2, 1.8,  0.0, 0.90f),
            // Southern Hemisphere Magellanic Clouds (visible from equatorial & southern latitudes)
            new DsoSpec("dso_lmc.png",     80.894, -69.756, 7.5, 6.2, 18.0, 1.18f),
            new DsoSpec("dso_smc.png",     13.158, -72.800, 3.8, 2.4, 45.0, 1.00f)
    };

    private record PlanetSpec(
            String name,
            double epochLonDeg,
            double degPerMcDay,
            double eclipticLatDeg,
            float halfSize,
            float r,
            float g,
            float b,
            float brightness,
            boolean visibleInBrightTwilight
    ) {
    }

    /**
     * 5 naked-eye Solar System planets drifting along the 23.44° ecliptic plane with MC world day.
     * Unlike catalog stars, planets render as steady non-twinkling crisp luminous discs.
     */
    private static final PlanetSpec[] PLANETS = new PlanetSpec[] {
            new PlanetSpec("Mercury", 312.0, 4.092,  2.1, 0.88f, 0.88f, 0.90f, 0.96f, 0.82f, true),
            new PlanetSpec("Venus",   252.0, 1.602,  1.8, 1.75f, 1.00f, 0.96f, 0.84f, 1.28f, true),
            new PlanetSpec("Mars",    118.0, 0.524, -1.4, 1.30f, 1.00f, 0.56f, 0.34f, 1.05f, false),
            new PlanetSpec("Jupiter",  72.0, 0.083, -0.8, 1.58f, 1.00f, 0.93f, 0.78f, 1.18f, true),
            new PlanetSpec("Saturn",  344.0, 0.033, -1.9, 1.18f, 0.98f, 0.85f, 0.58f, 0.96f, false)
    };
    private static final double OBLIQUITY_RAD = Math.toRadians(23.4393);
    private static final double COS_OBLIQ = Math.cos(OBLIQUITY_RAD);
    private static final double SIN_OBLIQ = Math.sin(OBLIQUITY_RAD);

    private record StarRecord(float raRad, float decRad, float vmag, float bvIndex) {
    }

    // Precomputed trig tables for horizon skirt & fallback Moon disc (zero per-frame trig)
    private static final float[] HORIZON_COS = new float[HORIZON_SEGS + 1];
    private static final float[] HORIZON_SIN = new float[HORIZON_SEGS + 1];
    private static final float[] MOON_DISC_COS = new float[FALLBACK_MOON_SEGS + 1];
    private static final float[] MOON_DISC_SIN = new float[FALLBACK_MOON_SEGS + 1];

    static {
        for (int i = 0; i <= HORIZON_SEGS; i++) {
            final double a = (double) i / (double) HORIZON_SEGS * (Math.PI * 2.0);
            HORIZON_COS[i] = (float) Math.cos(a);
            HORIZON_SIN[i] = (float) Math.sin(a);
        }
        for (int i = 0; i <= FALLBACK_MOON_SEGS; i++) {
            final double a = (double) i / (double) FALLBACK_MOON_SEGS * (Math.PI * 2.0);
            MOON_DISC_COS[i] = (float) Math.cos(a);
            MOON_DISC_SIN[i] = (float) Math.sin(a);
        }
    }

    @Mod.EventBusSubscriber(modid = PhysMod.MOD_ID, value = Dist.CLIENT, bus = Mod.EventBusSubscriber.Bus.MOD)
    public static final class ModEvents {
        private ModEvents() {
        }

        @SubscribeEvent
        public static void onRegisterShaders(final RegisterShadersEvent event) {
            try {
                event.registerShader(
                        new ShaderInstance(event.getResourceProvider(), PhysMod.id("astro_moon"), DefaultVertexFormat.POSITION_TEX_COLOR),
                        shader -> {
                            astroMoonShader = shader;
                            PhysMod.LOGGER.info("[AstroSky] Core shader frontmine:astro_moon registered cleanly (program={})",
                                    shader != null ? shader.getId() : 0);
                        }
                );
            } catch (final IOException ex) {
                astroMoonShader = null;
                PhysMod.LOGGER.error("[AstroSky] Failed to register core shader frontmine:astro_moon; falling back to albedo disc: {}",
                        ex.getMessage(), ex);
            }
            try {
                event.registerShader(
                        new ShaderInstance(event.getResourceProvider(), PhysMod.id("astro_stars"), DefaultVertexFormat.POSITION_TEX_COLOR),
                        shader -> {
                            astroStarsShader = shader;
                            PhysMod.LOGGER.info("[AstroSky] Core shader frontmine:astro_stars registered cleanly (program={})",
                                    shader != null ? shader.getId() : 0);
                        }
                );
            } catch (final IOException ex) {
                astroStarsShader = null;
                PhysMod.LOGGER.error("[AstroSky] Failed to register core shader frontmine:astro_stars; falling back to vanilla shader: {}",
                        ex.getMessage(), ex);
            }
            try {
                event.registerShader(
                        new ShaderInstance(event.getResourceProvider(), PhysMod.id("astro_sunglow"), DefaultVertexFormat.POSITION),
                        shader -> {
                            astroSunGlowShader = shader;
                            GLOW_SHADER_SUPPLIER = () -> shader;
                            PhysMod.LOGGER.info("[AstroSky] Core shader frontmine:astro_sunglow registered cleanly (program={})",
                                    shader != null ? shader.getId() : 0);
                        }
                );
            } catch (final IOException ex) {
                astroSunGlowShader = null;
                GLOW_SHADER_SUPPLIER = () -> null;
                PhysMod.LOGGER.error("[AstroSky] Failed to register core shader frontmine:astro_sunglow; disabling procedural sun sky-glow: {}",
                        ex.getMessage(), ex);
            }
            try {
                event.registerShader(
                        new ShaderInstance(event.getResourceProvider(), PhysMod.id("astro_sun"), DefaultVertexFormat.POSITION_TEX_COLOR),
                        shader -> {
                            astroSunShader = shader;
                            SUN_SHADER_SUPPLIER = () -> shader;
                            PhysMod.LOGGER.info("[AstroSky] Core shader frontmine:astro_sun registered cleanly (program={})",
                                    shader != null ? shader.getId() : 0);
                        }
                );
            } catch (final IOException ex) {
                astroSunShader = null;
                SUN_SHADER_SUPPLIER = () -> null;
                PhysMod.LOGGER.error("[AstroSky] Failed to register core shader frontmine:astro_sun; falling back to flat white disc: {}",
                        ex.getMessage(), ex);
            }
            try {
                event.registerShader(
                        new ShaderInstance(event.getResourceProvider(), PhysMod.id("astro_halo22"), DefaultVertexFormat.POSITION_TEX_COLOR),
                        shader -> {
                            astroHaloShader = shader;
                            HALO_SHADER_SUPPLIER = () -> shader;
                            PhysMod.LOGGER.info("[AstroSky] Core shader frontmine:astro_halo22 registered cleanly (program={})",
                                    shader != null ? shader.getId() : 0);
                        }
                );
            } catch (final IOException ex) {
                astroHaloShader = null;
                HALO_SHADER_SUPPLIER = () -> null;
                PhysMod.LOGGER.error("[AstroSky] Failed to register core shader frontmine:astro_halo22; disabling 22° halos: {}",
                        ex.getMessage(), ex);
            }
            try {
                event.registerShader(
                        new ShaderInstance(event.getResourceProvider(), PhysMod.id("astro_milkyway"), DefaultVertexFormat.POSITION_TEX_COLOR),
                        shader -> {
                            astroMilkyWayShader = shader;
                            PhysMod.LOGGER.info("[AstroSky] Core shader frontmine:astro_milkyway registered cleanly (program={})",
                                    shader != null ? shader.getId() : 0);
                        }
                );
            } catch (final IOException ex) {
                astroMilkyWayShader = null;
                PhysMod.LOGGER.error("[AstroSky] Failed to register core shader frontmine:astro_milkyway; falling back to vanilla shader: {}",
                        ex.getMessage(), ex);
            }
        }

        @SubscribeEvent
        public static void onRegisterReloadListeners(final RegisterClientReloadListenersEvent event) {
            event.registerReloadListener((ResourceManagerReloadListener) rm -> requestReload());
        }
    }

    @Mod.EventBusSubscriber(modid = PhysMod.MOD_ID, value = Dist.CLIENT, bus = Mod.EventBusSubscriber.Bus.FORGE)
    public static final class ForgeEvents {
        private ForgeEvents() {
        }

        @SubscribeEvent
        public static void onClientLogout(final ClientPlayerNetworkEvent.LoggingOut event) {
            onLogout();
        }

        @SubscribeEvent
        public static void onGameShutdown(final GameShuttingDownEvent event) {
            shutdown();
        }
    }

    @Nullable
    private static volatile ShaderInstance astroMoonShader = null;
    @Nullable
    private static volatile ShaderInstance astroStarsShader = null;
    @Nullable
    private static volatile ShaderInstance astroSunGlowShader = null;
    @Nullable
    private static volatile ShaderInstance astroSunShader = null;
    @Nullable
    private static volatile ShaderInstance astroHaloShader = null;
    @Nullable
    private static volatile ShaderInstance astroMilkyWayShader = null;
    private static volatile boolean reloadRequested = false;

    // Static GPU VertexBuffers (closed on reload & shutdown — zero VRAM leaks)
    @Nullable
    private static VertexBuffer milkyWayVbo = null;
    private static final VertexBuffer[] STAR_BUCKET_VBOS = new VertexBuffer[3];
    private static boolean catalogAttempted = false;
    private static boolean milkyWayBuilt = false;

    // Texture presence & bilinear filter configuration caches (cleared on reload)
    private static final Map<ResourceLocation, Boolean> TEX_AVAILABLE = new HashMap<>();
    private static final Set<ResourceLocation> TEX_CONFIGURED = new HashSet<>();

    private AstroSkyRenderer() {
    }

    // ------------------------------------------------------------------
    // Public Entry Points (called from LevelRendererSkyMixin)
    // ------------------------------------------------------------------

    /** Fast zero-allocation check used by {@code LevelRendererSkyMixin} to suppress vanilla sun/moon/dots. */
    public static boolean isActive(@Nullable final Camera camera) {
        if (LightShaderCompat.isRenderingShadowPass()) {
            return false;
        }
        final Minecraft mc = Minecraft.getInstance();
        if (mc == null || mc.level == null || PostFxEditorBypass.shouldBypassPostFx(mc)) {
            return false;
        }
        if (mc.level.effects().skyType() != DimensionSpecialEffects.SkyType.NORMAL) {
            return false;
        }
        if (isSkyBlockedByFluidOrEffect(camera)) {
            return false;
        }
        final ClientPostFxManager.BlendedAtmosphere atmo = ClientPostFxManager.getBlendedAtmosphere();
        return atmo != null && atmo.weight() > 0.002f && atmo.config().astroEnabled();
    }

    public static boolean isActive() {
        final Minecraft mc = Minecraft.getInstance();
        final Camera cam = (mc != null && mc.gameRenderer != null) ? mc.gameRenderer.getMainCamera() : null;
        return isActive(cam);
    }

    /** Matches vanilla {@code LevelRenderer.renderSky} blocking rules (lava, powder snow, Blindness, Darkness; allows underwater). */
    private static boolean isSkyBlockedByFluidOrEffect(@Nullable final Camera camera) {
        if (camera == null) {
            return false;
        }
        final FogType fluid = camera.getFluidInCamera();
        if (fluid == FogType.POWDER_SNOW || fluid == FogType.LAVA) {
            return true;
        }
        if (camera.getEntity() instanceof net.minecraft.world.entity.LivingEntity living) {
            return living.hasEffect(net.minecraft.world.effect.MobEffects.BLINDNESS)
                    || living.hasEffect(net.minecraft.world.effect.MobEffects.DARKNESS);
        }
        return false;
    }

    public static void render(
            final PoseStack poseStack,
            @Nullable final Matrix4f projectionMatrix,
            final float partialTick,
            @Nullable final Camera camera
    ) {
        if (LightShaderCompat.isRenderingShadowPass()) {
            return;
        }
        final Minecraft mc = Minecraft.getInstance();
        if (mc == null || mc.level == null || PostFxEditorBypass.shouldBypassPostFx(mc)) {
            return;
        }
        if (mc.level.effects().skyType() != DimensionSpecialEffects.SkyType.NORMAL) {
            return;
        }
        if (isSkyBlockedByFluidOrEffect(camera)) {
            return;
        }
        if (reloadRequested) {
            handlePendingReload();
        }
        final ClientPostFxManager.BlendedAtmosphere atmo = ClientPostFxManager.getBlendedAtmosphere();
        if (atmo == null || atmo.weight() <= 0.002f || !atmo.config().astroEnabled()) {
            return;
        }

        final WorldAtmosphereConfig cfg = atmo.config();
        final float weight = Mth.clamp(atmo.weight(), 0.0f, 1.0f);
        final Matrix4f projMat = projectionMatrix != null ? projectionMatrix : RenderSystem.getProjectionMatrix();

        // Ensure static GPU VBOs are lazily built once on render thread
        if (!milkyWayBuilt) {
            buildMilkyWayVbo();
        }
        if (!catalogAttempted) {
            loadAndBuildStarBuckets(mc);
        }

        // Time, solar altitude, weather, Bortle factors, and twilight progression
        final float timeOfDay = mc.level.getTimeOfDay(partialTick);
        // timeOfDay: 0.0 = noon (+1), 0.25 = sunset (0), 0.5 = midnight (-1), 0.75 = sunrise (0)
        final float sunSinAlt = Mth.cos(timeOfDay * Mth.TWO_PI);
        final float rain = mc.level.getRainLevel(partialTick);
        final float thunder = mc.level.getThunderLevel(partialTick);
        final float weatherClear = Mth.clamp(1.0f - rain * 0.92f - thunder * 0.08f, 0.0f, 1.0f);

        // Twilight curves (strictly ascending smoothstep edges!)
        final float twilightBright = 1.0f - smoothstep(-0.14f, 0.05f, sunSinAlt); // civil twilight
        final float twilightMed    = 1.0f - smoothstep(-0.22f, -0.04f, sunSinAlt); // nautical twilight
        final float nightDeep      = 1.0f - smoothstep(-0.32f, -0.14f, sunSinAlt); // astronomical night

        // Bortle Class 1..9 response
        final float bortle = cfg.astroBortle();
        final float bortleNorm = Mth.clamp((bortle - 1.0f) / 8.0f, 0.0f, 1.0f);
        final float bortleStar0 = Mth.lerp(bortleNorm, 1.0f, 0.42f);
        final float bortleStar1 = 1.0f - smoothstep(3.5f, 8.8f, bortle) * 0.88f;
        final float bortleStar2 = 1.0f - smoothstep(1.8f, 4.8f, bortle);
        final float bortleMw    = 1.0f - smoothstep(1.5f, 5.5f, bortle);
        final float bortleDso   = 1.0f - smoothstep(1.5f, 6.5f, bortle);

        // Local Sidereal Time (deg): season=0 -> winter Orion/Pleiades at midnight; season=180 -> summer Cygnus/Sagittarius Milky Way core
        float lstDeg = ((timeOfDay - 0.5f) * 360.0f + 90.0f + cfg.astroSeasonDeg()) % 360.0f;
        if (lstDeg < 0.0f) {
            lstDeg += 360.0f;
        }
        final float latTiltDeg = cfg.astroLatitude() - 90.0f;
        final float elapsedSec = (float) ((System.nanoTime() - START_NANOS) * 1.0e-9d);

        // Save GL / RenderSystem state unconditionally and restore in finally
        final float prevFogStart = RenderSystem.getShaderFogStart();
        final float prevFogEnd = RenderSystem.getShaderFogEnd();
        final float[] prevFogColor = RenderSystem.getShaderFogColor();
        final float fogR = prevFogColor[0];
        final float fogG = prevFogColor[1];
        final float fogB = prevFogColor[2];
        final float[] prevShaderCol = RenderSystem.getShaderColor();
        final float prevR = prevShaderCol[0];
        final float prevG = prevShaderCol[1];
        final float prevB = prevShaderCol[2];
        final float prevA = prevShaderCol[3];
        final int prevShaderTex0 = RenderSystem.getShaderTexture(0);
        final int prevShaderTex1 = RenderSystem.getShaderTexture(1);
        final ShaderInstance prevShader = RenderSystem.getShader();
        final boolean prevDepthTest = GL11.glIsEnabled(GL11.GL_DEPTH_TEST);
        final boolean prevDepthMask = GL11.glGetBoolean(GL11.GL_DEPTH_WRITEMASK);
        final boolean prevCull = GL11.glIsEnabled(GL11.GL_CULL_FACE);
        final boolean prevBlend = GL11.glIsEnabled(GL11.GL_BLEND);

        try {
            // Keep sky draws unfogged (strictly ordered finite fog bounds for Oculus/Iris safety)
            RenderSystem.setShaderFogStart(1_000_000.0f);
            RenderSystem.setShaderFogEnd(2_000_000.0f);
            RenderSystem.depthMask(false);
            RenderSystem.disableDepthTest();
            RenderSystem.disableCull();
            RenderSystem.enableBlend();
            RenderSystem.setShaderColor(1.0f, 1.0f, 1.0f, 1.0f);

            // Layer 0: Procedural atmospheric sun sky-glow (alpha-blend convex mix toward GlowColor,
            // drawn first so every celestial layer composites on top; depth test/write & cull
            // are already disabled above for the whole sky pass).
            drawSunSkyGlow(poseStack, timeOfDay, sunSinAlt, weight, weatherClear);

            boolean drewNightCelestials = false;
            final float mwAlpha = weight * nightDeep * weatherClear * bortleMw * cfg.astroMilkyWay();
            final float dsoAlpha = weight * nightDeep * weatherClear * bortleDso * cfg.astroDsoBrightness();
            final float starBase = weight * weatherClear * cfg.astroStarBrightness();
            final float b0Alpha = starBase * twilightBright * bortleStar0;
            final float b1Alpha = starBase * twilightMed * bortleStar1;
            final float b2Alpha = starBase * nightDeep * bortleStar2;

            if (mwAlpha > 0.002f || dsoAlpha > 0.002f || b0Alpha > 0.002f || b1Alpha > 0.002f || b2Alpha > 0.002f) {
                poseStack.pushPose();
                try {
                    // Celestial rotation: Rx(lat - 90 deg) * Ry(-LST) — Polaris due North at altitude = latitude
                    poseStack.mulPose(Axis.XP.rotationDegrees(latTiltDeg));
                    poseStack.mulPose(Axis.YP.rotationDegrees(-lstDeg));
                    final Matrix4f celestialMat = poseStack.last().pose();

                    RenderSystem.blendFuncSeparate(
                            GlStateManager.SourceFactor.SRC_ALPHA,
                            GlStateManager.DestFactor.ONE,
                            GlStateManager.SourceFactor.ONE,
                            GlStateManager.DestFactor.ZERO
                    );

                    // Layer 1: Starless Diffuse Milky Way (J2000 static VBO) + procedural fbm dust detail
                    if (mwAlpha > 0.002f && milkyWayVbo != null && isTextureAvailable(mc, MILKY_WAY_TEX)) {
                        bindLinearTexture(mc, 0, MILKY_WAY_TEX, true);
                        final ShaderInstance mwDetailShader = !LightShaderCompat.isShaderPackInUse() ? astroMilkyWayShader : null;
                        final ShaderInstance posTexCol = mwDetailShader != null
                                ? mwDetailShader
                                : GameRenderer.getPositionTexColorShader();
                        if (posTexCol != null) {
                            RenderSystem.setShaderColor(mwAlpha, mwAlpha, mwAlpha, 1.0f);
                            milkyWayVbo.bind();
                            milkyWayVbo.drawWithShader(celestialMat, projMat, posTexCol);
                            VertexBuffer.unbind();
                            drewNightCelestials = true;
                        }
                    }

                    // Layer 2: Real Deep-Sky Objects (6 oriented J2000 sprites)
                    if (dsoAlpha > 0.002f) {
                        if (drawDsos(mc, celestialMat, dsoAlpha)) {
                            drewNightCelestials = true;
                        }
                    }

                    // Layer 3: Real Catalog Stars (3 magnitude-bucket GPU VBOs — 3 draw calls total)
                    // Per-star independent scintillation via frontmine:astro_stars (with Oculus fallback).
                    if ((b0Alpha > 0.002f || b1Alpha > 0.002f || b2Alpha > 0.002f) && isTextureAvailable(mc, STAR_PSF_TEX)) {
                        bindLinearTexture(mc, 0, STAR_PSF_TEX, true);
                        final ShaderInstance starsShader = !LightShaderCompat.isShaderPackInUse() ? astroStarsShader : null;
                        final ShaderInstance activeStarShader = starsShader != null
                                ? starsShader
                                : GameRenderer.getPositionTexColorShader();
                        if (activeStarShader != null) {
                            final float tw = cfg.astroTwinkle();
                            if (starsShader != null) {
                                final double latRad = Math.toRadians(cfg.astroLatitude());
                                final double lstRad = Math.toRadians(lstDeg);
                                final float cosLat = (float) Math.cos(latRad);
                                final float upX = cosLat * (float) Math.sin(lstRad);
                                final float upY = (float) Math.sin(latRad);
                                final float upZ = cosLat * (float) Math.cos(lstRad);
                                starsShader.safeGetUniform("Time").set(elapsedSec);
                                starsShader.safeGetUniform("TwinkleStrength").set(tw);
                                starsShader.safeGetUniform("CelestialUp").set(upX, upY, upZ);
                                if (drawStarBucket(0, celestialMat, projMat, starsShader, b0Alpha)) {
                                    drewNightCelestials = true;
                                }
                                if (drawStarBucket(1, celestialMat, projMat, starsShader, b1Alpha)) {
                                    drewNightCelestials = true;
                                }
                                if (drawStarBucket(2, celestialMat, projMat, starsShader, b2Alpha)) {
                                    drewNightCelestials = true;
                                }
                            } else {
                                final float tw0 = 1.0f + tw * (0.055f * Mth.sin(elapsedSec * 3.7f) + 0.035f * Mth.sin(elapsedSec * 7.3f + 1.1f));
                                final float tw1 = 1.0f + tw * (0.075f * Mth.sin(elapsedSec * 4.9f + 2.3f) + 0.045f * Mth.sin(elapsedSec * 9.1f + 0.4f));
                                final float tw2 = 1.0f + tw * (0.095f * Mth.sin(elapsedSec * 6.1f + 4.1f) + 0.055f * Mth.sin(elapsedSec * 11.3f + 1.7f));
                                if (drawStarBucket(0, celestialMat, projMat, activeStarShader, b0Alpha * tw0)) {
                                    drewNightCelestials = true;
                                }
                                if (drawStarBucket(1, celestialMat, projMat, activeStarShader, b1Alpha * tw1)) {
                                    drewNightCelestials = true;
                                }
                                if (drawStarBucket(2, celestialMat, projMat, activeStarShader, b2Alpha * tw2)) {
                                    drewNightCelestials = true;
                                }
                            }
                        }
                    }

                    // Layer 3.5: 5 Naked-Eye Solar System Planets along the 23.44° Ecliptic (steady, FOV-compensated)
                    final float planetVis = weight * weatherClear * Math.max(twilightBright, 0.25f * (1.0f - smoothstep(-0.02f, 0.14f, sunSinAlt)));
                    if (planetVis > 0.004f && isTextureAvailable(mc, STAR_PSF_TEX)) {
                        final float fovScale = Mth.clamp((1.0f / Math.max(projMat.m11(), 0.12f)) / 0.7002f, 0.045f, 1.15f);
                        if (drawPlanets(mc, celestialMat, mc.level.getDayTime(), planetVis, twilightBright, cfg.astroStarBrightness(), fovScale)) {
                            drewNightCelestials = true;
                        }
                    }
                } finally {
                    poseStack.popPose();
                }
            }

            // Horizon atmospheric extinction & below-horizon occlusion skirt (prevents stars/MW showing below horizon)
            if (drewNightCelestials) {
                final float[] sunrise = mc.level.effects().getSunriseColor(timeOfDay, partialTick);
                final float sunriseA = sunrise != null ? Mth.clamp(sunrise[3], 0.0f, 1.0f) : 0.0f;
                drawHorizonExtinctionSkirt(poseStack, fogR, fogG, fogB, nightDeep * (1.0f - sunriseA * 0.85f));
            }

            // Lunar ephemeris. MC time: 24000 ticks = 1 MC day (93000 = day 3.875, night of day 3).
            // DEFAULT = vanilla 8-MC-day lunar month (getMoonPhase() = day % 8, 0 = Full) so the
            // visual phase matches True Darkness night lighting: E = (phase*45 + 180) mod 360
            // (phase 0 -> 180 Full opposite Sun, 2 -> 270 Last Quarter morning, 4 -> 0 New near
            // Sun, 6 -> 90 First Quarter afternoon). Day 0 = Full, 3 days later = Waning Crescent.
            // OPTIONAL astroMoonSynodic = realistic 29.53-day cycle (day 0 = New) — desyncs from
            // True Darkness. Elongation E is degrees EAST of the Sun; the Moon transits E/15 h
            // after the Sun, so waxing phases are up in the afternoon/evening and waning in the
            // morning (daytime quarter moons fully supported, no sun-altitude draw gate).
            final double dayCount = AstroEphemeris.dayCount(mc.level.getDayTime(), partialTick);
            final float elongDeg = cfg.astroMoonSynodic()
                    ? AstroEphemeris.elongationDeg(dayCount)
                    : AstroEphemeris.vanillaPhaseElongation(mc.level.getMoonPhase());
            final float moonRotDeg = AstroEphemeris.moonRotationDeg(timeOfDay, elongDeg);
            final float moonSinAlt = AstroEphemeris.moonSinAlt(moonRotDeg);
            final float illumFrac = AstroEphemeris.illuminatedFraction(elongDeg);

            // Cirrostratus proxy for the 22° ice-crystal halo: slow deterministic pseudo-cloud
            // oscillation gated by rain clearing. Evaluated only when the halo feature is enabled.
            final float cirrusProxy = cfg.astroHaloEnabled()
                    ? weatherClear * (0.35f + 0.65f * (0.5f + 0.5f * Mth.sin(elapsedSec * 0.013f + (float) dayCount * 0.7f))
                            * (0.6f + 0.4f * Mth.sin(elapsedSec * 0.0071f + 2.1f)))
                    : 0.0f;

            // Layer 4: Procedural soft-edged white-hot solar disc (exact MC solar path, ~2.0° at default 3.8× scale)
            poseStack.pushPose();
            try {
                poseStack.mulPose(Axis.YP.rotationDegrees(-90.0f));
                poseStack.mulPose(Axis.XP.rotationDegrees(timeOfDay * 360.0f));
                final Matrix4f solarMat = poseStack.last().pose();
                // Vanilla sky color behind the Sun: interior tint of the 22° halo ring.
                final Vec3 sunSky = mc.level.getSkyColor(camera != null ? camera.getPosition() : Vec3.ZERO, partialTick);
                final float skyR = Mth.clamp((float) sunSky.x, 0.0f, 1.0f);
                final float skyG = Mth.clamp((float) sunSky.y, 0.0f, 1.0f);
                final float skyB = Mth.clamp((float) sunSky.z, 0.0f, 1.0f);
                // 22° halo around the Sun (thin refractive ring, distinct from the Mie glare).
                if (cirrusProxy > 0.002f) {
                    final float sunHaloStr = 0.16f * cirrusProxy * weight * smoothstep(0.0f, 0.10f, sunSinAlt);
                    drawHalo22(solarMat, SUN_DIST, sunHaloStr, skyR, skyG, skyB);
                }
                // M-1 (v0.1.50 audit): the disc composites OVER the POST-glow sky (astro_sunglow drew
                // first, alpha ~0.988 near the disc at zenith), so its sky-floor must be the post-glow
                // composite mix(sky, GlowColor, g) — flooring at the PRE-glow vanilla sky left a ~7.5%
                // luminance dip annulus at mid-fade. g is an upper bound of the glare alpha across the
                // disc footprint (same math as astro_sunglow.fsh), so out >= visible sky everywhere:
                // center stays pure white, the fade merges smoothly into the glare, no plateau. When
                // the glow layer is skipped (shaderpack / registration failure), the backdrop IS the
                // vanilla sky and SUN_GLARE.active is false.
                float discSkyR = skyR;
                float discSkyG = skyG;
                float discSkyB = skyB;
                if (SUN_GLARE.active) {
                    final float discHalf = SUN_DISC_HALF_SIZE * Math.max(cfg.astroSunScale(), 0.05f);
                    final float sinRadius = (float) (discHalf / Math.sqrt(SUN_DIST * SUN_DIST + discHalf * discHalf));
                    final float glareA = sunGlareAlphaUpperBound(sunSinAlt, sinRadius);
                    discSkyR = Mth.lerp(glareA, skyR, SUN_GLARE.glowR);
                    discSkyG = Mth.lerp(glareA, skyG, SUN_GLARE.glowG);
                    discSkyB = Mth.lerp(glareA, skyB, SUN_GLARE.glowB);
                }
                drawRealisticSun(solarMat, sunSinAlt, weight, weatherClear, cfg.astroSunScale(), discSkyR, discSkyG, discSkyB);
            } finally {
                poseStack.popPose();
            }

            // Layer 5: Real-Time 3D Sphere-Shaded NASA LRO/LOLA Moon (vanilla 8-day phase by default,
            // optional 29.53-day synodic), lit by the TRUE sun direction (bright limb always faces
            // the Sun), with ±7° libration nod/roll and ±7% perigee/apogee size breathing.
            // Daytime quarter moons are fully supported.
            final float libNodDeg = cfg.astroLibration() ? AstroEphemeris.librationNodDeg(dayCount) : 0.0f;
            final float libRollDeg = cfg.astroLibration() ? AstroEphemeris.librationRollDeg(dayCount) : 0.0f;
            final float perigeeFactor = AstroEphemeris.perigeeSizeFactor(dayCount);
            poseStack.pushPose();
            try {
                poseStack.mulPose(Axis.YP.rotationDegrees(-90.0f));
                poseStack.mulPose(Axis.XP.rotationDegrees(moonRotDeg));
                if (libRollDeg != 0.0f) {
                    poseStack.mulPose(Axis.YP.rotationDegrees(libRollDeg));
                }
                if (libNodDeg != 0.0f) {
                    poseStack.mulPose(Axis.XP.rotationDegrees(libNodDeg));
                }
                final Matrix4f moonMat = poseStack.last().pose();
                // Rotation-only copy (same sequence, WITHOUT the camera base) so the true sun
                // direction can be transformed into the moon-local billboard frame.
                MOON_ROT_SCRATCH.rotationY(-90.0f * Mth.DEG_TO_RAD)
                        .rotateX(moonRotDeg * Mth.DEG_TO_RAD)
                        .rotateY(libRollDeg * Mth.DEG_TO_RAD)
                        .rotateX(libNodDeg * Mth.DEG_TO_RAD);
                drawRealisticMoon(mc, moonMat, camera, partialTick, timeOfDay, moonRotDeg, moonSinAlt,
                        nightDeep, weight, weatherClear, cfg, illumFrac, perigeeFactor, cirrusProxy);
            } finally {
                poseStack.popPose();
            }
        } finally {
            VertexBuffer.unbind();
            if (prevShader != null) {
                RenderSystem.setShader(() -> prevShader);
            }
            RenderSystem.setShaderTexture(1, prevShaderTex1);
            RenderSystem.setShaderTexture(0, prevShaderTex0);
            RenderSystem.setShaderFogStart(prevFogStart);
            RenderSystem.setShaderFogEnd(prevFogEnd);
            RenderSystem.setShaderColor(prevR, prevG, prevB, prevA);
            RenderSystem.defaultBlendFunc();
            if (prevBlend) {
                RenderSystem.enableBlend();
            } else {
                RenderSystem.disableBlend();
            }
            if (prevCull) {
                RenderSystem.enableCull();
            } else {
                RenderSystem.disableCull();
            }
            if (prevDepthTest) {
                RenderSystem.enableDepthTest();
            } else {
                RenderSystem.disableDepthTest();
            }
            RenderSystem.depthMask(prevDepthMask);
        }
    }

    // ------------------------------------------------------------------
    // Layer 2: Deep-Sky Objects (DSOs)
    // ------------------------------------------------------------------

    private static boolean drawDsos(final Minecraft mc, final Matrix4f celestialMat, final float dsoAlpha) {
        RenderSystem.setShader(GameRenderer::getPositionTexColorShader);
        RenderSystem.setShaderColor(1.0f, 1.0f, 1.0f, 1.0f);
        final BufferBuilder buf = Tesselator.getInstance().getBuilder();
        boolean any = false;
        for (final DsoSpec dso : DSOS) {
            if (!isTextureAvailable(mc, dso.texture)) {
                continue;
            }
            final float a = Mth.clamp(dsoAlpha * dso.boost, 0.0f, 1.5f);
            if (a <= 0.002f) {
                continue;
            }
            bindLinearTexture(mc, 0, dso.texture, false);
            final float c = Math.min(1.0f, a);
            buf.begin(VertexFormat.Mode.QUADS, DefaultVertexFormat.POSITION_TEX_COLOR);
            buf.vertex(celestialMat, dso.cx[0], dso.cy[0], dso.cz[0]).uv(0.0f, 0.0f).color(c, c, c, c).endVertex();
            buf.vertex(celestialMat, dso.cx[1], dso.cy[1], dso.cz[1]).uv(1.0f, 0.0f).color(c, c, c, c).endVertex();
            buf.vertex(celestialMat, dso.cx[2], dso.cy[2], dso.cz[2]).uv(1.0f, 1.0f).color(c, c, c, c).endVertex();
            buf.vertex(celestialMat, dso.cx[3], dso.cy[3], dso.cz[3]).uv(0.0f, 1.0f).color(c, c, c, c).endVertex();
            BufferUploader.drawWithShader(buf.end());
            any = true;
        }
        return any;
    }

    // ------------------------------------------------------------------
    // Layer 3: Star Bucket Draw
    // ------------------------------------------------------------------

    private static boolean drawStarBucket(
            final int bucketIdx,
            final Matrix4f celestialMat,
            final Matrix4f projMat,
            final ShaderInstance shader,
            final float brightness
    ) {
        final VertexBuffer vbo = STAR_BUCKET_VBOS[bucketIdx];
        if (vbo == null || brightness <= 0.002f) {
            return false;
        }
        final float b = Mth.clamp(brightness, 0.0f, 2.5f);
        RenderSystem.setShaderColor(b, b, b, 1.0f);
        vbo.bind();
        vbo.drawWithShader(celestialMat, projMat, shader);
        VertexBuffer.unbind();
        return true;
    }

    // ------------------------------------------------------------------
    // Horizon Extinction & Below-Horizon Occlusion Skirt
    // ------------------------------------------------------------------

    private static void drawHorizonExtinctionSkirt(
            final PoseStack poseStack,
            final float fogR,
            final float fogG,
            final float fogB,
            final float horizonStrength
    ) {
        RenderSystem.blendFuncSeparate(
                GlStateManager.SourceFactor.SRC_ALPHA,
                GlStateManager.DestFactor.ONE_MINUS_SRC_ALPHA,
                GlStateManager.SourceFactor.ONE,
                GlStateManager.DestFactor.ZERO
        );
        RenderSystem.setShader(GameRenderer::getPositionColorShader);
        RenderSystem.setShaderColor(1.0f, 1.0f, 1.0f, 1.0f);

        final Matrix4f mat = poseStack.last().pose();
        final BufferBuilder buf = Tesselator.getInstance().getBuilder();
        final float r = HORIZON_MASK_RADIUS;

        // 4 latitude rings: +7 deg (alpha=0), +1.2 deg (horizon extinction), -0.6 deg (opaque), nadir (-90 deg, opaque)
        final float yTop = 0.12f;
        final float yMid = 0.02f;
        final float yLow = -0.01f;
        final float rTop = r * (float) Math.sqrt(1.0f - yTop * yTop);
        final float rMid = r * (float) Math.sqrt(1.0f - yMid * yMid);
        final float rLow = r * (float) Math.sqrt(1.0f - yLow * yLow);
        final float aMid = Mth.clamp(0.58f * horizonStrength, 0.0f, 0.85f);

        buf.begin(VertexFormat.Mode.QUADS, DefaultVertexFormat.POSITION_COLOR);
        for (int i = 0; i < HORIZON_SEGS; i++) {
            final float c0 = HORIZON_COS[i];
            final float s0 = HORIZON_SIN[i];
            final float c1 = HORIZON_COS[i + 1];
            final float s1 = HORIZON_SIN[i + 1];

            // Band 1: +7 deg -> +1.2 deg (soft atmospheric extinction)
            if (aMid > 0.005f) {
                buf.vertex(mat, rTop * c0, r * yTop, rTop * s0).color(fogR, fogG, fogB, 0.0f).endVertex();
                buf.vertex(mat, rMid * c0, r * yMid, rMid * s0).color(fogR, fogG, fogB, aMid).endVertex();
                buf.vertex(mat, rMid * c1, r * yMid, rMid * s1).color(fogR, fogG, fogB, aMid).endVertex();
                buf.vertex(mat, rTop * c1, r * yTop, rTop * s1).color(fogR, fogG, fogB, 0.0f).endVertex();
            }

            // Band 2: +1.2 deg -> -0.6 deg (smooth transition to opaque below horizon)
            buf.vertex(mat, rMid * c0, r * yMid, rMid * s0).color(fogR, fogG, fogB, aMid).endVertex();
            buf.vertex(mat, rLow * c0, r * yLow, rLow * s0).color(fogR, fogG, fogB, 1.0f).endVertex();
            buf.vertex(mat, rLow * c1, r * yLow, rLow * s1).color(fogR, fogG, fogB, 1.0f).endVertex();
            buf.vertex(mat, rMid * c1, r * yMid, rMid * s1).color(fogR, fogG, fogB, aMid).endVertex();

            // Band 3: -0.6 deg -> nadir (complete below-horizon occlusion matching vanilla fog color)
            buf.vertex(mat, rLow * c0, r * yLow, rLow * s0).color(fogR, fogG, fogB, 1.0f).endVertex();
            buf.vertex(mat, 0.0f, -r, 0.0f).color(fogR, fogG, fogB, 1.0f).endVertex();
            buf.vertex(mat, 0.0f, -r, 0.0f).color(fogR, fogG, fogB, 1.0f).endVertex();
            buf.vertex(mat, rLow * c1, r * yLow, rLow * s1).color(fogR, fogG, fogB, 1.0f).endVertex();
        }
        BufferUploader.drawWithShader(buf.end());
    }

    // ------------------------------------------------------------------
    // Layer 3.5: 5 Solar System Planets along the 23.44° Ecliptic
    // ------------------------------------------------------------------

    private static boolean drawPlanets(
            final Minecraft mc,
            final Matrix4f celestialMat,
            final long dayTime,
            final float planetVis,
            final float twilightBright,
            final float starBrightness,
            final float fovScale
    ) {
        final double mcDays = (double) dayTime / 24000.0d;
        bindLinearTexture(mc, 0, STAR_PSF_TEX, true);
        RenderSystem.setShader(GameRenderer::getPositionTexColorShader);
        RenderSystem.setShaderColor(1.0f, 1.0f, 1.0f, 1.0f);
        final BufferBuilder buf = Tesselator.getInstance().getBuilder();
        buf.begin(VertexFormat.Mode.QUADS, DefaultVertexFormat.POSITION_TEX_COLOR);
        boolean any = false;
        // Shrink planet angular quad cleanly under binocular/telescope zoom so planets stay crisp pinpoint discs!
        final float zoomMul = Mth.clamp(fovScale * 0.62f, 0.075f, 0.58f);

        for (final PlanetSpec p : PLANETS) {
            final float vis = p.visibleInBrightTwilight ? planetVis : (planetVis * twilightBright);
            final float alpha = Mth.clamp(vis * p.brightness * Math.max(0.75f, starBrightness), 0.0f, 1.0f);
            if (alpha <= 0.004f) {
                continue;
            }
            // Ecliptic longitude/latitude -> Equatorial J2000 (RA/Dec)
            final double lonRad = Math.toRadians((p.epochLonDeg + mcDays * p.degPerMcDay) % 360.0d);
            final double latRad = Math.toRadians(p.eclipticLatDeg);
            final double cosLat = Math.cos(latRad);
            final double sinLat = Math.sin(latRad);
            final double cosLon = Math.cos(lonRad);
            final double sinLon = Math.sin(lonRad);

            final double xEq = cosLat * cosLon;
            final double yEq = cosLat * sinLon * COS_OBLIQ - sinLat * SIN_OBLIQ;
            final double zEq = cosLat * sinLon * SIN_OBLIQ + sinLat * COS_OBLIQ;
            final double raRad = Math.atan2(yEq, xEq);
            final double decRad = Math.asin(Math.max(-1.0d, Math.min(1.0d, zEq)));

            final double cosDec = Math.cos(decRad);
            final float dx = (float) (cosDec * Math.sin(raRad));
            final float dy = (float) Math.sin(decRad);
            final float dz = (float) (cosDec * Math.cos(raRad));

            float rx = dz;
            float ry = 0.0f;
            float rz = -dx;
            final float rLen = (float) Math.sqrt(rx * rx + rz * rz);
            if (rLen > 1.0e-5f) {
                rx /= rLen;
                rz /= rLen;
            } else {
                rx = 1.0f;
                rz = 0.0f;
            }
            final float ux = dy * rz - dz * ry;
            final float uy = dz * rx - dx * rz;
            final float uz = dx * ry - dy * rx;

            final float r = STAR_RADIUS - 0.5f;
            final float cx = dx * r;
            final float cy = dy * r;
            final float cz = dz * r;
            final float hs = p.halfSize * zoomMul;
            final float rxs = rx * hs;
            final float rys = ry * hs;
            final float rzs = rz * hs;
            final float uxs = ux * hs;
            final float uys = uy * hs;
            final float uzs = uz * hs;

            final float cr = Mth.clamp(p.r * alpha, 0.0f, 1.0f);
            final float cg = Mth.clamp(p.g * alpha, 0.0f, 1.0f);
            final float cb = Mth.clamp(p.b * alpha, 0.0f, 1.0f);

            buf.vertex(celestialMat, cx - rxs - uxs, cy - rys - uys, cz - rzs - uzs).uv(0.0f, 0.0f).color(cr, cg, cb, 1.0f).endVertex();
            buf.vertex(celestialMat, cx + rxs - uxs, cy + rys - uys, cz + rzs - uzs).uv(1.0f, 0.0f).color(cr, cg, cb, 1.0f).endVertex();
            buf.vertex(celestialMat, cx + rxs + uxs, cy + rys + uys, cz + rzs + uzs).uv(1.0f, 1.0f).color(cr, cg, cb, 1.0f).endVertex();
            buf.vertex(celestialMat, cx - rxs + uxs, cy - rys + uys, cz - rzs + uzs).uv(0.0f, 1.0f).color(cr, cg, cb, 1.0f).endVertex();
            any = true;
        }
        if (any) {
            BufferUploader.drawWithShader(buf.end());
        } else {
            buf.discard();
        }
        return any;
    }

    // ------------------------------------------------------------------
    // Layer 0: Procedural Atmospheric Sun Sky-Glow (Mie core + horizon band + twilight residual)
    // ------------------------------------------------------------------

    /**
     * Alpha-blend (convex mix toward GlowColor) world-space inward cube (radius 90) shaded by
     * {@code frontmine:astro_sunglow}: brightens the daytime sky around the Sun, spreads a glowing
     * band along the horizon at sunrise/sunset, and keeps a rose residual twilight until the Sun is
     * ~17° below the horizon. Skipped under Oculus shaderpacks or when the shader failed to register.
     */
    private static void drawSunSkyGlow(
            final PoseStack poseStack,
            final float timeOfDay,
            final float sunAlt,
            final float weight,
            final float weatherClear
    ) {
        SUN_GLARE.active = false;
        final ShaderInstance shader = astroSunGlowShader;
        if (shader == null || LightShaderCompat.isShaderPackInUse()) {
            return;
        }
        final float dayGlow = smoothstep(-0.30f, -0.06f, sunAlt);
        final float lowSun = 1.0f - smoothstep(0.0f, 0.38f, Math.max(0.0f, sunAlt));
        // Zenith intensity 0.62 so the circumsolar glare reads clearly around the enlarged disc;
        // low-sun term +0.02 -> intensity 0.64 at sunrise/sunset. Zenith g_max =
        // (core 1 + wide 0.45 + bloom 0.25) * 0.62 = 1.054. At the low Sun the horizon band adds
        // 0.8, so raw g peaks (1.70 + 0.8) * 0.64 = 1.60. astro_sunglow.fsh soft-knee saturates
        // these (C1 Reinhard shoulder, asymptote 1: zenith 1.054 -> 0.988, low-sun 1.60 -> 0.9977)
        // instead of a hard clamp(g,0,1), so there is no flat ~20-25 deg plateau / C0 knee around
        // the low Sun. The inner bloom was strengthened (0.10 -> 0.25) so the white-hot disc reads
        // blinding-bright; intensity is unchanged — saturation lives entirely in the fragment shader.
        final float intensity = weight * weatherClear * dayGlow * (0.62f + 0.02f * lowSun);

        // Belt of Venus + Earth shadow: pinkish antitwilight arch ~10-20° above the horizon
        // OPPOSITE the Sun with a dark blue-gray shadow band below it. Peaks just after sunset /
        // before sunrise, gone by astronomical twilight and absent in full day.
        final float beltStrength = weight * weatherClear
                * smoothstep(-0.22f, -0.05f, sunAlt)
                * (1.0f - smoothstep(-0.02f, 0.08f, sunAlt));
        if (intensity <= 0.004f && beltStrength <= 0.004f) {
            return;
        }

        // World-space sun direction under Ry(-90) * Rx(timeOfDay * 360): (-sin a, cos a, 0)
        final float sunA = timeOfDay * Mth.TWO_PI;
        final float sunDirX = -Mth.sin(sunA);
        final float sunDirY = Mth.cos(sunA);

        // Noon warm white -> sunset DEEP red-orange -> post-set residual deep rose.
        // Horizon tint strengthened (G 0.62->0.45, B 0.30->0.25; rose G 0.45->0.38, B 0.32->0.26)
        // for redder sunrise/sunset; zenith stays near-white. All lerps -> smooth convex blend.
        final float dayT = 1.0f - lowSun;
        final float baseG = Mth.lerp(dayT, 0.45f, 0.97f);
        final float baseB = Mth.lerp(dayT, 0.25f, 0.88f);
        final float roseT = smoothstep(-0.18f, -0.02f, sunAlt);
        final float glowR = Mth.lerp(roseT, 0.98f, 1.00f);
        final float glowG = Mth.lerp(roseT, 0.38f, baseG);
        final float glowB = Mth.lerp(roseT, 0.26f, baseB);

        // M-1 (v0.1.50 audit): publish the exact scatter state the shader will use this frame so the
        // solar disc can floor itself at the POST-glow composite instead of the pre-glow vanilla sky.
        SUN_GLARE.intensity = intensity;
        SUN_GLARE.spread = lowSun;
        SUN_GLARE.glowR = glowR;
        SUN_GLARE.glowG = glowG;
        SUN_GLARE.glowB = glowB;
        SUN_GLARE.active = true;

        // The cube corners are baked through the base pose matrix below, so Position (and thus
        // vDir) lives in that baked sky space. Bring SunDir and WorldUp into the SAME space.
        final Matrix4f mat = poseStack.last().pose();
        GLOW_SCRATCH_SUN.set(sunDirX, sunDirY, 0.0f);
        mat.transformDirection(GLOW_SCRATCH_SUN);
        GLOW_SCRATCH_UP.set(0.0f, 1.0f, 0.0f);
        mat.transformDirection(GLOW_SCRATCH_UP);
        shader.safeGetUniform("SunDir").set(GLOW_SCRATCH_SUN.x, GLOW_SCRATCH_SUN.y, GLOW_SCRATCH_SUN.z);
        shader.safeGetUniform("WorldUp").set(GLOW_SCRATCH_UP.x, GLOW_SCRATCH_UP.y, GLOW_SCRATCH_UP.z);
        shader.safeGetUniform("GlowColor").set(glowR, glowG, glowB);
        shader.safeGetUniform("Intensity").set(intensity);
        shader.safeGetUniform("HorizonSpread").set(lowSun);
        shader.safeGetUniform("CoreSharpness").set(Mth.lerp(lowSun, 22.0f, 9.0f));
        shader.safeGetUniform("BeltStrength").set(beltStrength);

        // Alpha-blend (convex mix toward GlowColor) instead of additive: additive over an already
        // bright sky clamps channels and creates a hard white plateau / circular knee. A smooth mix
        // toward the scatter color asymptotes without any clamp boundary -> realistic seamless glow.
        RenderSystem.blendFuncSeparate(
                GlStateManager.SourceFactor.SRC_ALPHA,
                GlStateManager.DestFactor.ONE_MINUS_SRC_ALPHA,
                GlStateManager.SourceFactor.ONE,
                GlStateManager.DestFactor.ZERO
        );
        RenderSystem.setShaderColor(1.0f, 1.0f, 1.0f, 1.0f);
        RenderSystem.setShader(GLOW_SHADER_SUPPLIER);

        final BufferBuilder buf = Tesselator.getInstance().getBuilder();
        buf.begin(VertexFormat.Mode.TRIANGLES, DefaultVertexFormat.POSITION);
        final float r = SUN_GLOW_RADIUS;
        for (final int idx : GLOW_CUBE_TRIS) {
            final int c = idx * 3;
            buf.vertex(mat, GLOW_CUBE_CORNERS[c] * r, GLOW_CUBE_CORNERS[c + 1] * r, GLOW_CUBE_CORNERS[c + 2] * r).endVertex();
        }
        BufferUploader.drawWithShader(buf.end());
    }

    /**
     * M-1 (v0.1.50 audit): CPU mirror of {@code astro_sunglow.fsh} returning an UPPER BOUND of the
     * post-glow scatter alpha over the solar disc's angular footprint, so the disc's sky-floor can be
     * the post-glow composite {@code mix(sky, GlowColor, g)} — never darker than the visible backdrop.
     *
     * <p>Bound derivation (all terms non-negative, so bounding each factor independently is sound):
     * the Mie core+wide+bloom peak at the disc centre ({@code cosA = 1} → {@code 1 + 0.45 + 0.25});
     * the horizon band's {@code az ≤ 1} and {@code h = exp(-|alt|·m)} peaks at the footprint altitude
     * closest to the world horizon ({@code alt = 0}); the below-horizon gate is ascending in
     * {@code alt}, so its footprint maximum sits at {@code altHi}. The exact altitude range of a
     * spherical cap of angular radius {@code θ} around the Sun is
     * {@code sunAlt·cosθ ± sinθ·√(1−sunAlt²)}. The same C1 soft-knee (k = 0.96) as the shader keeps
     * the result strictly below 1 — no plateau. Keep the constants in sync with astro_sunglow.fsh.</p>
     *
     * @param sunAlt        sine of the solar altitude (= dot(sunDir, worldUp), rotation-invariant)
     * @param discSinRadius sine of the disc's angular radius (quad half-size / hypotenuse at SUN_DIST)
     */
    private static float sunGlareAlphaUpperBound(final float sunAlt, final float discSinRadius) {
        final float cosT = (float) Math.sqrt(Math.max(0.0, 1.0 - discSinRadius * discSinRadius));
        final float lateral = discSinRadius * (float) Math.sqrt(Math.max(0.0, 1.0 - sunAlt * sunAlt));
        final float altLo = sunAlt * cosT - lateral;
        final float altHi = sunAlt * cosT + lateral;
        final float altStar = Mth.clamp(0.0f, altLo, altHi);
        final float m = Mth.lerp(SUN_GLARE.spread, 9.0f, 2.2f);
        final float horizon = (float) Math.exp(-Math.abs(altStar) * m) * SUN_GLARE.spread * 0.8f;
        final float gate = smoothstep(-0.16f, 0.02f, altHi + 0.10f);
        final float g = (1.70f + horizon) * SUN_GLARE.intensity * gate;
        final float knee = 0.96f;
        return g <= knee ? g : (g - knee * knee) / (g + 1.0f - 2.0f * knee);
    }

    // ------------------------------------------------------------------
    // Layer 4: Procedural Soft-Edged White-Hot Solar Disc (~2.0° full diameter at default 3.8× scale)
    // ------------------------------------------------------------------

    /**
     * No textured sun sprite and no finite halo sprite: the disc is a procedural soft-edged
     * white-hot quad ({@code frontmine:astro_sun}) at the true solar angular radius (0.2665°,
     * ~0.533° full diameter at 1×) times {@code astroSunScale} (default 3.8 → ~2.0° full,
     * clearly visible without zoom; max 15.0 → ~8.0°), and ALL circumsolar glare comes
     * from the continuous analytic Mie layer {@link #drawSunSkyGlow} (no finite knee, no hard
     * circular boundary).
     *
     * <p><b>Brightness &amp; no-boundary contract:</b> the core is PURE MAX WHITE (1,1,1) at zenith
     * with alpha 1 at the center (fully replaces the sky — blinding white, never grey). The shader
     * floors the disc color per channel at {@code SkyBackdrop} — the POST-glow sky composite
     * (vanilla sky mixed toward the Mie glare color, M-1 v0.1.50 audit) — so NO pixel is ever
     * darker than the VISIBLE backdrop (no dark limb ring, no mid-fade dip annulus), and fades
     * BOTH color and alpha smoothly to the sky across the outer ~38% of the radius so the disc
     * merges continuously into the Mie glare with no crisp rim. There is NO luminance limb
     * darkening — only a subtle warm hue shift ({@code LimbU} ≤ 0.15). Warm red-orange tint ONLY
     * near the horizon via {@code lowSun}; disc SIZE is independent of {@code lowSun} (horizon
     * reddens, never shrinks). Convex alpha blend (SRC_ALPHA, ONE_MINUS_SRC_ALPHA) — never
     * additive over the bright sky.</p>
     */
    private static void drawRealisticSun(
            final Matrix4f solarMat,
            final float sunSinAlt,
            final float weight,
            final float weatherClear,
            final float sunScale,
            final float backdropR,
            final float backdropG,
            final float backdropB
    ) {
        final float sunHorizon = smoothstep(-0.14f, -0.02f, sunSinAlt);
        final float sunAlpha = Mth.clamp(weight * weatherClear * sunHorizon, 0.0f, 1.0f);
        if (sunAlpha <= 0.002f) {
            return;
        }

        final float lowSun = 1.0f - smoothstep(0.0f, 0.35f, Math.max(0.0f, sunSinAlt));
        // True angular radius 0.2665° at SUN_DIST (half-size ≈ 0.437 at scale 1), user-scalable
        // (default 3.8 → half ≈ 1.66 → ~2.0° full diameter; max 15.0 → ~8.0° full).
        // Disc size depends ONLY on cfg.astroSunScale() — lowSun affects the tint below, never
        // the disc size, so the horizon Sun keeps its full diameter (no micro-dot at sunset).
        final float discHalf = SUN_DISC_HALF_SIZE * Math.max(sunScale, 0.05f);

        // Pure MAX WHITE (1,1,1) at zenith; warm red-orange ONLY near sunrise/sunset (horizon
        // transmittance). Smooth lerp, no knee. The shader floors this at the post-glow sky backdrop
        // so the disc never darkens the visible sky, and keeps the center fully white at zenith.
        final float dr = 1.00f;
        final float dg = Mth.lerp(lowSun, 1.00f, 0.45f);
        final float db = Mth.lerp(lowSun, 1.00f, 0.25f);

        RenderSystem.blendFuncSeparate(
                GlStateManager.SourceFactor.SRC_ALPHA,
                GlStateManager.DestFactor.ONE_MINUS_SRC_ALPHA,
                GlStateManager.SourceFactor.ONE,
                GlStateManager.DestFactor.ZERO
        );
        RenderSystem.setShaderColor(1.0f, 1.0f, 1.0f, 1.0f);
        final BufferBuilder buf = Tesselator.getInstance().getBuilder();

        final ShaderInstance sunShader = !LightShaderCompat.isShaderPackInUse() ? astroSunShader : null;
        if (sunShader != null) {
            // Procedural photosphere: white-hot core floored at the post-glow sky (no dark ring, no
            // dip annulus), wide smooth color+alpha merge into the glare at the limb, subtle warm hue
            // shift only (LimbU ≤ 0.15, NOT luminance limb darkening). fwidth widens the fade for AA
            // — never a crisp rim.
            sunShader.safeGetUniform("LimbU").set(0.12f);
            sunShader.safeGetUniform("SkyBackdrop").set(backdropR, backdropG, backdropB);
            RenderSystem.setShader(SUN_SHADER_SUPPLIER);
            buf.begin(VertexFormat.Mode.QUADS, DefaultVertexFormat.POSITION_TEX_COLOR);
            buf.vertex(solarMat, -discHalf, SUN_DIST, -discHalf).uv(0.0f, 0.0f).color(dr, dg, db, sunAlpha).endVertex();
            buf.vertex(solarMat,  discHalf, SUN_DIST, -discHalf).uv(1.0f, 0.0f).color(dr, dg, db, sunAlpha).endVertex();
            buf.vertex(solarMat,  discHalf, SUN_DIST,  discHalf).uv(1.0f, 1.0f).color(dr, dg, db, sunAlpha).endVertex();
            buf.vertex(solarMat, -discHalf, SUN_DIST,  discHalf).uv(0.0f, 1.0f).color(dr, dg, db, sunAlpha).endVertex();
            BufferUploader.drawWithShader(buf.end());
        } else {
            // Oculus shaderpack / registration-failure fallback: soft radial fan (no hard square
            // rim). Center = backdrop-floored white-hot at full alpha; rim = backdrop at alpha 0, so
            // vertex interpolation fades continuously into the sky/glare. Still no texture, convex
            // blend. (Under shaderpacks the glow layer is skipped, so backdrop = vanilla sky here.)
            RenderSystem.setShader(GameRenderer::getPositionColorShader);
            final float cr = Math.max(dr, backdropR);
            final float cg = Math.max(dg, backdropG);
            final float cb = Math.max(db, backdropB);
            buf.begin(VertexFormat.Mode.TRIANGLE_FAN, DefaultVertexFormat.POSITION_COLOR);
            buf.vertex(solarMat, 0.0f, SUN_DIST, 0.0f).color(cr, cg, cb, sunAlpha).endVertex();
            for (int i = 0; i <= FALLBACK_MOON_SEGS; i++) {
                final float px = MOON_DISC_COS[i] * discHalf;
                final float pz = MOON_DISC_SIN[i] * discHalf;
                buf.vertex(solarMat, px, SUN_DIST, pz).color(backdropR, backdropG, backdropB, 0.0f).endVertex();
            }
            BufferUploader.drawWithShader(buf.end());
        }
    }

    // ------------------------------------------------------------------
    // Layer 5: Real-Time 3D Sphere-Shaded NASA LRO/LOLA Moon + Daytime Visibility
    // ------------------------------------------------------------------

    private static void drawRealisticMoon(
            final Minecraft mc,
            final Matrix4f moonMat,
            @Nullable final Camera camera,
            final float partialTick,
            final float timeOfDay,
            final float moonRotDeg,
            final float moonSinAlt,
            final float nightDeep,
            final float weight,
            final float weatherClear,
            final WorldAtmosphereConfig cfg,
            final float illuminatedFrac,
            final float perigeeFactor,
            final float cirrusProxy
    ) {
        if (mc.level == null) {
            return;
        }

        // True sun & moon world directions (sky space, before the camera base rotation):
        // sun = (-sin a, cos a, 0), moon = (sin m, -cos m, 0) on the shared diurnal circle.
        final float sunA = timeOfDay * Mth.TWO_PI;
        MOON_SUN_DIR_SCRATCH.set(-Mth.sin(sunA), Mth.cos(sunA), 0.0f);
        final float moonA = moonRotDeg * Mth.DEG_TO_RAD;
        MOON_DIR_SCRATCH.set(Mth.sin(moonA), -Mth.cos(moonA), 0.0f);
        final float cosElong = Mth.clamp(MOON_SUN_DIR_SCRATCH.dot(MOON_DIR_SCRATCH), -1.0f, 1.0f);
        final float elongActualDeg = (float) Math.toDegrees(Math.acos(cosElong));

        // Glare fade: a thin crescent close to the Sun is drowned by circumsolar glare; the new
        // moon (E ~ 0) is invisible. Smooth fade from ~35% of the configured angle up to the angle.
        final float glareDeg = cfg.astroMoonGlareFadeDeg();
        final float glareFade = glareDeg < 0.5f ? 1.0f : smoothstep(glareDeg * 0.35f, glareDeg, elongActualDeg);

        final float moonHorizon = smoothstep(-0.14f, -0.01f, moonSinAlt);
        final float moonAlpha = Mth.clamp(weight * weatherClear * moonHorizon * glareFade, 0.0f, 1.0f);
        if (moonAlpha <= 0.002f) {
            return;
        }

        // TRUE-SUN TERMINATOR: bring the ACTUAL sun direction into the moon-local frame with the
        // rotation-only matrix (libration included) so the bright limb always faces the real Sun
        // on screen — correct terminator tilt at every hour/latitude instead of a phase-derived fake.
        // JOML Matrix4f exposes no inverse/transpose-direction helper here; for a rotation-only
        // matrix inverse == transpose, so apply M^T manually (concrete fields, zero allocs).
        final float sx = MOON_SUN_DIR_SCRATCH.x;
        final float sy = MOON_SUN_DIR_SCRATCH.y;
        final float sz = MOON_SUN_DIR_SCRATCH.z;
        // M^T v = dot each COLUMN of M with v (JOML m<column><row>): row i of M^T = column i of M.
        MOON_LIGHT_SCRATCH.set(
                MOON_ROT_SCRATCH.m00() * sx + MOON_ROT_SCRATCH.m01() * sy + MOON_ROT_SCRATCH.m02() * sz,
                MOON_ROT_SCRATCH.m10() * sx + MOON_ROT_SCRATCH.m11() * sy + MOON_ROT_SCRATCH.m12() * sz,
                MOON_ROT_SCRATCH.m20() * sx + MOON_ROT_SCRATCH.m21() * sy + MOON_ROT_SCRATCH.m22() * sz);
        // Moon-local axes: the disc lies in local XZ at -Y, the viewer is along +Y. The shader's
        // billboard frame maps (shaderX = localX, shaderY = localZ, shaderZ = localY toward viewer).
        final float localLx = MOON_LIGHT_SCRATCH.x;
        final float localLy = MOON_LIGHT_SCRATCH.y;
        final float localLz = MOON_LIGHT_SCRATCH.z;
        final float lx = localLx;
        final float ly = localLz;
        final float lz = localLy;

        // Phase luminance (regolith backscatter / opposition effect): quarter ~= 1/10 full.
        // Applied to DAYTIME contrast/visibility only — at night even a quarter moon reads clearly
        // against the dark sky. Extra near-horizon haze veiling during the day.
        final float phaseLum = AstroEphemeris.phaseLuminance(illuminatedFrac);
        final float horizonHaze = Mth.lerp(0.6f, 1.0f, smoothstep(0.0f, 0.25f, moonSinAlt));
        final float dayVis = cfg.astroMoonDayVisibility() * phaseLum * horizonHaze;
        final float visibility = Mth.lerp(nightDeep, dayVis, 1.0f);
        final float daylightFactor = Mth.clamp(1.0f - nightDeep, 0.0f, 1.0f);
        // Earthshine strongest on thin crescents (the dark limb lit by the nearly-full Earth).
        final float earthshine = 0.04f * nightDeep * (1.0f - 0.7f * illuminatedFrac);

        // TRUE angular diameter: lunar radius 0.259° × scale (× perigee breathing), converted to a
        // quad half-extent at MOON_DIST. At the default 3.9× this is ~2.02° full — matching the Sun's
        // ~2.03° so Sun:Moon ≈1:1 like a real Earth observer. (Old base 2.1 was ~5× true at 1×.)
        final float moonSize = MOON_DIST
                * (float) Math.tan(Math.toRadians(0.259f * cfg.astroMoonScale() * perigeeFactor));
        final BufferBuilder buf = Tesselator.getInstance().getBuilder();

        // Current vanilla sky color for seamless dark-limb star occlusion, daytime veiling & halo interior.
        final Vec3 camPos = camera != null ? camera.getPosition() : Vec3.ZERO;
        final Vec3 skyCol = mc.level.getSkyColor(camPos, partialTick);
        final float skyR = Mth.clamp((float) skyCol.x, 0.0f, 1.0f);
        final float skyG = Mth.clamp((float) skyCol.y, 0.0f, 1.0f);
        final float skyB = Mth.clamp((float) skyCol.z, 0.0f, 1.0f);

        // 22° ice-crystal halo around the Moon: distinct thin ring, separate from the soft glow below.
        if (cirrusProxy > 0.002f) {
            final float moonHaloStr = 0.13f * cirrusProxy * weight * moonAlpha
                    * smoothstep(0.0f, 0.10f, moonSinAlt) * illuminatedFrac * (0.4f + 0.6f * nightDeep);
            drawHalo22(moonMat, -MOON_DIST, moonHaloStr, skyR, skyG, skyB);
        }

        // 1. Whisper-soft silvery moonlight atmospheric glow halo (ring-free smooth sun_halo.png)
        final float haloAlpha = Mth.clamp(0.14f * illuminatedFrac * nightDeep * moonAlpha, 0.0f, 0.20f);
        final ResourceLocation moonHaloTex = isTextureAvailable(mc, SUN_HALO_TEX) ? SUN_HALO_TEX : STAR_PSF_TEX;
        if (haloAlpha > 0.003f && isTextureAvailable(mc, moonHaloTex)) {
            final float haloSize = moonSize * 2.4f;
            // Vanilla position_tex_color JSON applies alpha blend at draw time; match it here (convex mix).
            RenderSystem.blendFuncSeparate(
                    GlStateManager.SourceFactor.SRC_ALPHA,
                    GlStateManager.DestFactor.ONE_MINUS_SRC_ALPHA,
                    GlStateManager.SourceFactor.ONE,
                    GlStateManager.DestFactor.ZERO
            );
            RenderSystem.setShader(GameRenderer::getPositionTexColorShader);
            RenderSystem.setShaderColor(1.0f, 1.0f, 1.0f, 1.0f);
            bindLinearTexture(mc, 0, moonHaloTex, false);
            buf.begin(VertexFormat.Mode.QUADS, DefaultVertexFormat.POSITION_TEX_COLOR);
            buf.vertex(moonMat, -haloSize, -MOON_DIST,  haloSize).uv(0.0f, 0.0f).color(0.78f, 0.86f, 1.00f, haloAlpha).endVertex();
            buf.vertex(moonMat, -haloSize, -MOON_DIST, -haloSize).uv(1.0f, 0.0f).color(0.78f, 0.86f, 1.00f, haloAlpha).endVertex();
            buf.vertex(moonMat,  haloSize, -MOON_DIST, -haloSize).uv(1.0f, 1.0f).color(0.78f, 0.86f, 1.00f, haloAlpha).endVertex();
            buf.vertex(moonMat,  haloSize, -MOON_DIST,  haloSize).uv(0.0f, 1.0f).color(0.78f, 0.86f, 1.00f, haloAlpha).endVertex();
            BufferUploader.drawWithShader(buf.end());
        }

        final boolean hasAlbedo = isTextureAvailable(mc, MOON_ALBEDO_TEX);
        final boolean hasNormal = isTextureAvailable(mc, MOON_NORMAL_TEX);
        if (!hasAlbedo) {
            return;
        }

        // Standard alpha blend (SRC_ALPHA, ONE_MINUS_SRC_ALPHA) so the Moon disc occludes stars at night
        // and fades its unlit dark limb cleanly into the blue daytime sky via DaylightFactor.
        RenderSystem.blendFuncSeparate(
                GlStateManager.SourceFactor.SRC_ALPHA,
                GlStateManager.DestFactor.ONE_MINUS_SRC_ALPHA,
                GlStateManager.SourceFactor.ONE,
                GlStateManager.DestFactor.ZERO
        );
        RenderSystem.setShaderColor(1.0f, 1.0f, 1.0f, 1.0f);

        final ShaderInstance moonShader = astroMoonShader;
        if (moonShader != null && hasNormal && !LightShaderCompat.isShaderPackInUse()) {
            bindLinearTexture(mc, 0, MOON_ALBEDO_TEX, true);
            bindLinearTexture(mc, 1, MOON_NORMAL_TEX, true);

            moonShader.safeGetUniform("PhaseLightDir").set(lx, ly, lz);
            moonShader.safeGetUniform("Earthshine").set(earthshine);
            moonShader.safeGetUniform("SkyBackdrop").set(skyR, skyG, skyB);
            moonShader.safeGetUniform("MoonVisibility").set(visibility);
            moonShader.safeGetUniform("DaylightFactor").set(daylightFactor);

            RenderSystem.setShader(() -> moonShader);
            buf.begin(VertexFormat.Mode.QUADS, DefaultVertexFormat.POSITION_TEX_COLOR);
            buf.vertex(moonMat, -moonSize, -MOON_DIST,  moonSize).uv(0.0f, 0.0f).color(1.0f, 1.0f, 1.0f, moonAlpha).endVertex();
            buf.vertex(moonMat, -moonSize, -MOON_DIST, -moonSize).uv(1.0f, 0.0f).color(1.0f, 1.0f, 1.0f, moonAlpha).endVertex();
            buf.vertex(moonMat,  moonSize, -MOON_DIST, -moonSize).uv(1.0f, 1.0f).color(1.0f, 1.0f, 1.0f, moonAlpha).endVertex();
            buf.vertex(moonMat,  moonSize, -MOON_DIST,  moonSize).uv(0.0f, 1.0f).color(1.0f, 1.0f, 1.0f, moonAlpha).endVertex();
            BufferUploader.drawWithShader(buf.end());
        } else {
            // Oculus / fallback path: circular textured Moon disc with vertex-shaded TRUE-SUN phase
            // lighting (moon-local light components) & daytime alpha.
            bindLinearTexture(mc, 0, MOON_ALBEDO_TEX, true);
            RenderSystem.setShader(GameRenderer::getPositionTexColorShader);
            final float vis = visibility;
            final float centerLit = Mth.clamp(Math.max(0.0f, localLy) * 1.15f + earthshine, earthshine, 1.0f);
            final float cR = Mth.clamp(skyR + centerLit * vis, 0.0f, 1.0f);
            final float cG = Mth.clamp(skyG + centerLit * vis, 0.0f, 1.0f);
            final float cB = Mth.clamp(skyB + centerLit * vis, 0.0f, 1.0f);
            final float cA = Mth.lerp(daylightFactor, moonAlpha, moonAlpha * Mth.clamp(centerLit * 1.4f, 0.0f, 1.0f));

            buf.begin(VertexFormat.Mode.TRIANGLE_FAN, DefaultVertexFormat.POSITION_TEX_COLOR);
            buf.vertex(moonMat, 0.0f, -MOON_DIST, 0.0f).uv(0.5f, 0.5f).color(cR, cG, cB, cA).endVertex();
            for (int i = 0; i <= FALLBACK_MOON_SEGS; i++) {
                final float px = MOON_DISC_COS[i];
                final float py = MOON_DISC_SIN[i];
                // Disc point local coords: X = py, Z = -px; rim normal ~ (py, 0.25, -px).
                final float ndl = py * localLx - px * localLz + 0.25f * localLy;
                final float lit = Mth.clamp(Math.max(0.0f, ndl) * 1.15f + earthshine, earthshine, 1.0f);
                final float vr = Mth.clamp(skyR + lit * vis, 0.0f, 1.0f);
                final float vg = Mth.clamp(skyG + lit * vis, 0.0f, 1.0f);
                final float vb = Mth.clamp(skyB + lit * vis, 0.0f, 1.0f);
                final float va = Mth.lerp(daylightFactor, moonAlpha, moonAlpha * Mth.clamp(lit * 1.4f, 0.0f, 1.0f));
                final float vx = py * moonSize;
                final float vz = -px * moonSize;
                final float u = 0.5f + px * 0.24f;
                final float v = 0.5f + py * 0.48f;
                buf.vertex(moonMat, vx, -MOON_DIST, vz).uv(u, v).color(vr, vg, vb, va).endVertex();
            }
            BufferUploader.drawWithShader(buf.end());
        }
    }

    // ------------------------------------------------------------------
    // 22° Ice-Crystal Halo (Sun & Moon) — thin refractive ring, NOT a glow
    // ------------------------------------------------------------------

    /**
     * Distinct thin 22° halo ring ({@code frontmine:astro_halo22}) on a billboard centered on the
     * Sun ({@code planeY = +SUN_DIST}) or Moon ({@code planeY = -MOON_DIST}): red inner edge at 22°,
     * cool outer fade to ~24°, slightly darker sky inside the ring. Convex alpha blend, kept fully
     * separate from the Mie glare / bloom. Skipped under Oculus shaderpacks or registration failure.
     */
    private static void drawHalo22(
            final Matrix4f mat,
            final float planeY,
            final float strength,
            final float skyR,
            final float skyG,
            final float skyB
    ) {
        final ShaderInstance shader = astroHaloShader;
        if (shader == null || strength <= 0.003f || LightShaderCompat.isShaderPackInUse()) {
            return;
        }
        shader.safeGetUniform("SkyTint").set(skyR, skyG, skyB);
        shader.safeGetUniform("TanHalf").set(HALO_TAN_HALF);
        RenderSystem.blendFuncSeparate(
                GlStateManager.SourceFactor.SRC_ALPHA,
                GlStateManager.DestFactor.ONE_MINUS_SRC_ALPHA,
                GlStateManager.SourceFactor.ONE,
                GlStateManager.DestFactor.ZERO
        );
        RenderSystem.setShaderColor(1.0f, 1.0f, 1.0f, 1.0f);
        RenderSystem.setShader(HALO_SHADER_SUPPLIER);

        final float half = Math.abs(planeY) * HALO_TAN_HALF;
        final BufferBuilder buf = Tesselator.getInstance().getBuilder();
        buf.begin(VertexFormat.Mode.QUADS, DefaultVertexFormat.POSITION_TEX_COLOR);
        buf.vertex(mat, -half, planeY, -half).uv(0.0f, 0.0f).color(1.0f, 1.0f, 1.0f, strength).endVertex();
        buf.vertex(mat,  half, planeY, -half).uv(1.0f, 0.0f).color(1.0f, 1.0f, 1.0f, strength).endVertex();
        buf.vertex(mat,  half, planeY,  half).uv(1.0f, 1.0f).color(1.0f, 1.0f, 1.0f, strength).endVertex();
        buf.vertex(mat, -half, planeY,  half).uv(0.0f, 1.0f).color(1.0f, 1.0f, 1.0f, strength).endVertex();
        BufferUploader.drawWithShader(buf.end());
    }

    // ------------------------------------------------------------------
    // Static GPU VBO Builders (Milky Way Sphere + 3 Star Magnitude Buckets)
    // ------------------------------------------------------------------

    private static void buildMilkyWayVbo() {
        milkyWayBuilt = true;
        closeVbo(milkyWayVbo);
        milkyWayVbo = null;

        final BufferBuilder buf = Tesselator.getInstance().getBuilder();
        buf.begin(VertexFormat.Mode.QUADS, DefaultVertexFormat.POSITION_TEX_COLOR);

        final float[] uArr = new float[MW_SEGS_LON + 1];
        final float[] sinRa = new float[MW_SEGS_LON + 1];
        final float[] cosRa = new float[MW_SEGS_LON + 1];
        for (int i = 0; i <= MW_SEGS_LON; i++) {
            final float u = (float) i / (float) MW_SEGS_LON;
            final double ra = u * (Math.PI * 2.0);
            uArr[i] = u;
            sinRa[i] = (float) Math.sin(ra);
            cosRa[i] = (float) Math.cos(ra);
        }

        final float[] vArr = new float[MW_SEGS_LAT + 1];
        final float[] sinDec = new float[MW_SEGS_LAT + 1];
        final float[] cosDec = new float[MW_SEGS_LAT + 1];
        for (int j = 0; j <= MW_SEGS_LAT; j++) {
            final double frac = (double) j / (double) MW_SEGS_LAT;
            final double dec = (0.5 - frac) * Math.PI;
            vArr[j] = Mth.clamp((float) frac, 0.001f, 0.999f);
            sinDec[j] = (float) Math.sin(dec);
            cosDec[j] = (float) Math.cos(dec);
        }

        final float r = MILKY_WAY_RADIUS;
        for (int j = 0; j < MW_SEGS_LAT; j++) {
            final float y0 = r * sinDec[j];
            final float y1 = r * sinDec[j + 1];
            final float c0 = r * cosDec[j];
            final float c1 = r * cosDec[j + 1];
            final float v0 = vArr[j];
            final float v1 = vArr[j + 1];
            for (int i = 0; i < MW_SEGS_LON; i++) {
                final int i1 = i + 1;
                final float u0 = uArr[i];
                final float u1 = uArr[i1];
                buf.vertex(c0 * sinRa[i],  y0, c0 * cosRa[i]).uv(u0, v0).color(1.0f, 1.0f, 1.0f, 1.0f).endVertex();
                buf.vertex(c1 * sinRa[i],  y1, c1 * cosRa[i]).uv(u0, v1).color(1.0f, 1.0f, 1.0f, 1.0f).endVertex();
                buf.vertex(c1 * sinRa[i1], y1, c1 * cosRa[i1]).uv(u1, v1).color(1.0f, 1.0f, 1.0f, 1.0f).endVertex();
                buf.vertex(c0 * sinRa[i1], y0, c0 * cosRa[i1]).uv(u1, v0).color(1.0f, 1.0f, 1.0f, 1.0f).endVertex();
            }
        }

        final VertexBuffer vbo = new VertexBuffer(VertexBuffer.Usage.STATIC);
        vbo.bind();
        vbo.upload(buf.end());
        VertexBuffer.unbind();
        milkyWayVbo = vbo;
    }

    private static void loadAndBuildStarBuckets(final Minecraft mc) {
        catalogAttempted = true;
        closeStarBucketVbos();

        final ResourceManager rm = mc.getResourceManager();
        if (rm == null) {
            return;
        }
        final Optional<Resource> resOpt = rm.getResource(CATALOG_LOC);
        if (resOpt.isEmpty()) {
            PhysMod.LOGGER.warn("[AstroSky] Star catalog {} not found; rendering sky without catalog stars.", CATALOG_LOC);
            return;
        }

        final List<StarRecord> bucket0 = new ArrayList<>(96);
        final List<StarRecord> bucket1 = new ArrayList<>(768);
        final List<StarRecord> bucket2 = new ArrayList<>(8192);

        try (InputStream raw = resOpt.get().open();
             DataInputStream in = new DataInputStream(new BufferedInputStream(raw, 16384))) {
            final int magic = in.readInt();
            if (magic != CATALOG_MAGIC) {
                PhysMod.LOGGER.warn("[AstroSky] Invalid star catalog magic 0x{} in {}; skipping.",
                        Integer.toHexString(magic), CATALOG_LOC);
                return;
            }
            final int version = in.readInt();
            if (version != CATALOG_VERSION) {
                PhysMod.LOGGER.warn("[AstroSky] Unsupported star catalog version {} in {}; skipping.",
                        version, CATALOG_LOC);
                return;
            }
            final int count = in.readInt();
            if (count <= 0 || count > MAX_CATALOG_STARS) {
                PhysMod.LOGGER.warn("[AstroSky] Invalid star count {} in {}; skipping.", count, CATALOG_LOC);
                return;
            }

            for (int i = 0; i < count; i++) {
                final float raRad = in.readFloat();
                final float decRad = in.readFloat();
                final float vmag = in.readFloat();
                final float bvIndex = in.readFloat();
                if (!Float.isFinite(raRad) || !Float.isFinite(decRad)
                        || !Float.isFinite(vmag) || !Float.isFinite(bvIndex)) {
                    continue;
                }
                final StarRecord rec = new StarRecord(raRad, decRad, vmag, bvIndex);
                if (vmag <= 2.2f) {
                    bucket0.add(rec);
                } else if (vmag <= 4.3f) {
                    bucket1.add(rec);
                } else if (vmag <= 6.5f) {
                    bucket2.add(rec);
                }
            }
        } catch (final IOException ex) {
            PhysMod.LOGGER.warn("[AstroSky] Failed to read star catalog {}: {}", CATALOG_LOC, ex.getMessage());
            return;
        }

        STAR_BUCKET_VBOS[0] = uploadStarBucket(bucket0, 0);
        STAR_BUCKET_VBOS[1] = uploadStarBucket(bucket1, 1);
        STAR_BUCKET_VBOS[2] = uploadStarBucket(bucket2, 2);

        PhysMod.LOGGER.info("[AstroSky] Loaded star catalog: {} bright, {} medium, {} faint stars ({} total) in 3 static GPU VBOs.",
                bucket0.size(), bucket1.size(), bucket2.size(),
                bucket0.size() + bucket1.size() + bucket2.size());
    }

    @Nullable
    private static VertexBuffer uploadStarBucket(final List<StarRecord> stars, final int bucketIdx) {
        if (stars.isEmpty()) {
            return null;
        }
        final BufferBuilder buf = Tesselator.getInstance().getBuilder();
        buf.begin(VertexFormat.Mode.QUADS, DefaultVertexFormat.POSITION_TEX_COLOR);
        final float[] rgb = new float[3];

        for (int i = 0, n = stars.size(); i < n; i++) {
            final StarRecord s = stars.get(i);
            final double cosDec = Math.cos(s.decRad);
            final float dx = (float) (cosDec * Math.sin(s.raRad));
            final float dy = (float) Math.sin(s.decRad);
            final float dz = (float) (cosDec * Math.cos(s.raRad));

            // Tangent billboard basis on celestial sphere
            float rx;
            float ry;
            float rz;
            if (Math.abs(dy) < 0.99f) {
                // cross((0,1,0), dir) = (dz, 0, -dx)
                rx = dz;
                ry = 0.0f;
                rz = -dx;
            } else {
                // cross((1,0,0), dir) = (0, -dz, dy)
                rx = 0.0f;
                ry = -dz;
                rz = dy;
            }
            final float rLen = (float) Math.sqrt(rx * rx + ry * ry + rz * rz);
            if (rLen > 1.0e-6f) {
                rx /= rLen;
                ry /= rLen;
                rz /= rLen;
            }
            // up = cross(dir, right)
            final float ux = dy * rz - dz * ry;
            final float uy = dz * rx - dx * rz;
            final float uz = dx * ry - dy * rx;

            final float halfSize;
            final float intensity;
            if (bucketIdx == 0) {
                halfSize = Mth.clamp(0.55f + (2.2f - s.vmag) * 0.22f, 0.55f, 1.45f);
                intensity = Mth.clamp(0.68f + (2.2f - s.vmag) * 0.14f, 0.65f, 1.0f);
            } else if (bucketIdx == 1) {
                halfSize = Mth.clamp(0.32f + (4.3f - s.vmag) * 0.10f, 0.30f, 0.54f);
                intensity = Mth.clamp(0.34f + (4.3f - s.vmag) * 0.16f, 0.32f, 0.72f);
            } else {
                halfSize = Mth.clamp(0.18f + (6.5f - s.vmag) * 0.055f, 0.18f, 0.31f);
                intensity = Mth.clamp(0.10f + (6.5f - s.vmag) * 0.11f, 0.10f, 0.38f);
            }

            bvToBlackbodyRgb(s.bvIndex, s.vmag, rgb);
            final float cr = Mth.clamp(rgb[0] * intensity, 0.0f, 1.0f);
            final float cg = Mth.clamp(rgb[1] * intensity, 0.0f, 1.0f);
            final float cb = Mth.clamp(rgb[2] * intensity, 0.0f, 1.0f);

            final float cx = dx * STAR_RADIUS;
            final float cy = dy * STAR_RADIUS;
            final float cz = dz * STAR_RADIUS;
            final float rxs = rx * halfSize;
            final float rys = ry * halfSize;
            final float rzs = rz * halfSize;
            final float uxs = ux * halfSize;
            final float uys = uy * halfSize;
            final float uzs = uz * halfSize;

            // Encode per-star integer cell ID in UV0 floor() for independent GPU scintillation in astro_stars.vsh
            final int starId = bucketIdx * 4096 + i;
            final float cellX = (float) (starId & 63);
            final float cellY = (float) ((starId >> 6) & 63);
            final float u0 = cellX + 0.02f;
            final float u1 = cellX + 0.98f;
            final float v0 = cellY + 0.02f;
            final float v1 = cellY + 0.98f;

            buf.vertex(cx - rxs - uxs, cy - rys - uys, cz - rzs - uzs).uv(u0, v0).color(cr, cg, cb, 1.0f).endVertex();
            buf.vertex(cx + rxs - uxs, cy + rys - uys, cz + rzs - uzs).uv(u1, v0).color(cr, cg, cb, 1.0f).endVertex();
            buf.vertex(cx + rxs + uxs, cy + rys + uys, cz + rzs + uzs).uv(u1, v1).color(cr, cg, cb, 1.0f).endVertex();
            buf.vertex(cx - rxs + uxs, cy - rys + uys, cz - rzs + uzs).uv(u0, v1).color(cr, cg, cb, 1.0f).endVertex();
        }

        final VertexBuffer vbo = new VertexBuffer(VertexBuffer.Usage.STATIC);
        vbo.bind();
        vbo.upload(buf.end());
        VertexBuffer.unbind();
        return vbo;
    }

    /**
     * Converts a star's {@code B-V} color index to physically grounded blackbody sRGB via the
     * Ballesteros (2012) temperature relation, gently desaturated for realistic scotopic human
     * night vision (bright stars keep subtle pastel hues; faint stars shift silvery-white).
     */
    private static void bvToBlackbodyRgb(final float rawBv, final float vmag, final float[] outRgb) {
        final double bv = Mth.clamp(rawBv, -0.4f, 2.0f);
        final double tempK = 4600.0 * (1.0 / (0.92 * bv + 1.7) + 1.0 / (0.92 * bv + 0.62));
        final double t = Math.max(10.0, Math.min(400.0, tempK / 100.0));

        double r;
        double g;
        double b;
        if (t <= 66.0) {
            r = 1.0;
            g = Mth.clamp((float) (0.3900815787690196 * Math.log(t) - 0.6318414437886275), 0.0f, 1.0f);
            if (t <= 19.0) {
                b = 0.0;
            } else {
                b = Mth.clamp((float) (0.5432067891101961 * Math.log(t - 10.0) - 1.1962540891400000), 0.0f, 1.0f);
            }
        } else {
            r = Mth.clamp((float) (1.2929361860627451 * Math.pow(t - 60.0, -0.1332047592)), 0.0f, 1.0f);
            g = Mth.clamp((float) (1.1298908608952941 * Math.pow(t - 60.0, -0.0755148492)), 0.0f, 1.0f);
            b = 1.0;
        }

        // Vivid astronomical spectral colors (hot blue O/B, crisp white A, golden G, amber K, ruby M)
        final float sat = Mth.clamp(1.24f - 0.06f * Math.max(0.0f, vmag), 0.72f, 1.32f);
        final float luma = (float) (0.299 * r + 0.587 * g + 0.114 * b);
        float fr = Mth.clamp(Mth.lerp(sat, luma, (float) r), 0.0f, 1.0f);
        float fg = Mth.clamp(Mth.lerp(sat, luma, (float) g), 0.0f, 1.0f);
        float fb = Mth.clamp(Mth.lerp(sat, luma, (float) b), 0.0f, 1.0f);

        final float peak = Math.max(fr, Math.max(fg, fb));
        if (peak > 1.0e-4f) {
            fr /= peak;
            fg /= peak;
            fb /= peak;
        }
        outRgb[0] = fr;
        outRgb[1] = fg;
        outRgb[2] = fb;
    }

    // ------------------------------------------------------------------
    // Texture Helpers & Math
    // ------------------------------------------------------------------

    private static boolean isTextureAvailable(final Minecraft mc, final ResourceLocation loc) {
        final Boolean cached = TEX_AVAILABLE.get(loc);
        if (cached != null) {
            return cached;
        }
        final boolean present = mc.getResourceManager() != null && mc.getResourceManager().getResource(loc).isPresent();
        TEX_AVAILABLE.put(loc, present);
        return present;
    }

    private static void bindLinearTexture(final Minecraft mc, final int unit, final ResourceLocation loc, final boolean wrapHorizontal) {
        RenderSystem.setShaderTexture(unit, loc);
        if (TEX_CONFIGURED.add(loc)) {
            final AbstractTexture tex = mc.getTextureManager().getTexture(loc);
            if (tex != null) {
                tex.setFilter(true, false);
                tex.bind();
                GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S,
                        wrapHorizontal ? GL11.GL_REPEAT : GL12.GL_CLAMP_TO_EDGE);
                GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T,
                        loc.equals(STAR_PSF_TEX) ? GL11.GL_REPEAT : GL12.GL_CLAMP_TO_EDGE);
            }
        }
    }

    private static float smoothstep(final float edge0, final float edge1, final float x) {
        final float t = Mth.clamp((x - edge0) / (edge1 - edge0), 0.0f, 1.0f);
        return t * t * (3.0f - 2.0f * t);
    }

    // ------------------------------------------------------------------
    // Lifecycle (Reload, Logout, Shutdown — Zero VRAM Leaks)
    // ------------------------------------------------------------------

    public static void requestReload() {
        reloadRequested = true;
    }

    private static void handlePendingReload() {
        reloadRequested = false;
        closeVbo(milkyWayVbo);
        milkyWayVbo = null;
        milkyWayBuilt = false;
        closeStarBucketVbos();
        catalogAttempted = false;
        TEX_AVAILABLE.clear();
        TEX_CONFIGURED.clear();
    }

    public static void onLogout() {
        // Static catalog & Milky Way VBOs remain valid across server/world switches;
        // textures & VBOs are released cleanly on resource reload (F3+T) and game shutdown.
    }

    public static void shutdown() {
        reloadRequested = false;
        astroMoonShader = null;
        astroStarsShader = null;
        astroSunGlowShader = null;
        astroSunShader = null;
        astroHaloShader = null;
        astroMilkyWayShader = null;
        GLOW_SHADER_SUPPLIER = () -> null;
        SUN_SHADER_SUPPLIER = () -> null;
        HALO_SHADER_SUPPLIER = () -> null;
        closeVbo(milkyWayVbo);
        milkyWayVbo = null;
        milkyWayBuilt = false;
        closeStarBucketVbos();
        catalogAttempted = false;
        TEX_AVAILABLE.clear();
        TEX_CONFIGURED.clear();
    }

    private static void closeStarBucketVbos() {
        for (int i = 0; i < STAR_BUCKET_VBOS.length; i++) {
            closeVbo(STAR_BUCKET_VBOS[i]);
            STAR_BUCKET_VBOS[i] = null;
        }
    }

    private static void closeVbo(@Nullable final VertexBuffer vbo) {
        if (vbo != null) {
            try {
                vbo.close();
            } catch (final Exception ignored) {
            }
        }
    }
}
