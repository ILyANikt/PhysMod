package com.physmod.nvg.client;

import com.mojang.blaze3d.platform.GlStateManager;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.BufferUploader;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.Tesselator;
import com.mojang.blaze3d.vertex.VertexFormat;
import com.physmod.PhysMod;
import com.physmod.lights.client.LightFrame;
import com.physmod.lights.client.LightGl;
import com.physmod.lights.client.LightShaderCompat;
import com.physmod.lights.client.RenderLight;
import com.physmod.lights.model.LightShape;
import com.physmod.nvg.IrSpotlightBlock;
import com.physmod.nvg.IrSpotlightBlockEntity;
import com.physmod.physics.VsBridge;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.util.Mth;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.client.event.ClientPlayerNetworkEvent;
import net.minecraftforge.client.event.RenderLevelStageEvent;
import net.minecraftforge.event.GameShuttingDownEvent;
import net.minecraftforge.eventbus.api.EventPriority;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.ModList;
import net.minecraftforge.fml.common.Mod;
import org.jetbrains.annotations.Nullable;
import org.joml.Matrix4d;
import org.joml.Matrix4dc;
import org.joml.Matrix4f;
import org.joml.Quaterniond;
import org.joml.Quaterniondc;
import org.joml.Vector3d;
import org.joml.Vector3dc;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL12;
import org.lwjgl.opengl.GL13;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL21;
import org.lwjgl.system.MemoryUtil;
import org.valkyrienskies.core.api.ships.ClientShip;
import org.valkyrienskies.core.api.ships.Ship;
import org.valkyrienskies.core.api.ships.properties.ShipTransform;

import java.nio.ByteBuffer;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.Set;

/**
 * Client-only dynamic spotlight beam emitter and 128-block lens-glare renderer for loaded
 * {@link IrSpotlightBlockEntity} instances (both visible {@code frontmine:spotlight} and infrared
 * {@code frontmine:ir_spotlight}).
 *
 * <ul>
 *   <li><strong>Visible Tactical Spotlight:</strong> always emits a warm-white 36-block shadowed
 *       {@link LightShape#FLASHLIGHT} beam and 128-block halogen lens glare regardless of NVG state.</li>
 *   <li><strong>IR Spotlight:</strong> emits its 32-block shadowed infrared beam and 128-block IR
 *       glare when {@link ClientNvgManager#isIrVisionActive()}, and shows a subtle 850nm dim
 *       cherry-red emitter diode glow (up to 28 blocks, strictly directional) to the naked eye.</li>
 *   <li><strong>VS2 Ship-Transform Aware:</strong> cleanly resolves {@link ClientShip#getRenderTransform()}
 *       (guarded so it never crashes without Valkyrien Skies 2), rotating &amp; translating both
 *       the shadowed spotlight beam (via {@link RenderLight#setShipAnchor}) and lens glare on
 *       moving/pitching vehicles.</li>
 * </ul>
 */
@Mod.EventBusSubscriber(modid = PhysMod.MOD_ID, value = Dist.CLIENT, bus = Mod.EventBusSubscriber.Bus.FORGE)
public final class ClientIrSpotlightLights {

    public static final double MAX_LIGHT_RANGE = 96.0d;
    private static final double MAX_LIGHT_RANGE_SQ = MAX_LIGHT_RANGE * MAX_LIGHT_RANGE;
    private static final double MAX_BEACON_RANGE = 128.0d;
    private static final double MAX_BEACON_RANGE_SQ = MAX_BEACON_RANGE * MAX_BEACON_RANGE;
    private static final double MAX_NAKED_IR_RANGE = 28.0d;
    private static final double MAX_NAKED_IR_RANGE_SQ = MAX_NAKED_IR_RANGE * MAX_NAKED_IR_RANGE;
    private static final double MIN_BEACON_DIST_SQ = 0.12d * 0.12d;
    private static final int FLARE_TEX_SIZE = 64;

    private static final Set<IrSpotlightBlockEntity> LOADED =
            Collections.newSetFromMap(new IdentityHashMap<>());

    private static final Vector3d SCRATCH_POS = new Vector3d();
    private static final Vector3d SCRATCH_DIR = new Vector3d();
    private static final Quaterniond SCRATCH_ROT = new Quaterniond();
    private static final Matrix4d SCRATCH_W2S = new Matrix4d();
    private static final boolean VS_LOADED = ModList.get().isLoaded("valkyrienskies");

    private static int flareTexId = 0;

    private ClientIrSpotlightLights() {
    }

    /** Registers a client-loaded {@link IrSpotlightBlockEntity} for O(N) IR light &amp; glare collection. */
    public static void register(final IrSpotlightBlockEntity be) {
        if (be != null) {
            LOADED.add(be);
        }
    }

    /** Unregisters a removed or chunk-unloaded {@link IrSpotlightBlockEntity}. */
    public static void unregister(final IrSpotlightBlockEntity be) {
        if (be != null) {
            LOADED.remove(be);
        }
    }

    /** Clears all tracked spotlight block entities (called on logout / clear). */
    public static void clear() {
        LOADED.clear();
    }

    /**
     * Returns {@code true} if any loaded lit visible spotlight exists in the current
     * {@link ClientLevel}, OR if IR vision is active and any loaded lit IR spotlight exists.
     */
    public static boolean hasActiveSpotlight() {
        if (LOADED.isEmpty()) {
            return false;
        }
        final ClientLevel level = Minecraft.getInstance().level;
        if (level == null) {
            return false;
        }
        final boolean irActive = ClientNvgManager.isIrVisionActive();
        final Iterator<IrSpotlightBlockEntity> it = LOADED.iterator();
        while (it.hasNext()) {
            final IrSpotlightBlockEntity be = it.next();
            if (be.isRemoved() || be.getLevel() != level) {
                it.remove();
                continue;
            }
            final BlockState state = be.getBlockState();
            if (state.getBlock() instanceof IrSpotlightBlock block && state.getValue(IrSpotlightBlock.LIT)) {
                if (!block.isInfrared() || irActive) {
                    return true;
                }
            }
        }
        return false;
    }

    /** Backwards-compatible alias for {@link #hasActiveSpotlight()}. */
    public static boolean hasActiveIrSpotlight() {
        return hasActiveSpotlight();
    }

    /**
     * Emits dynamic shadowed {@link RenderLight} beams ({@link LightShape#FLASHLIGHT}) into
     * {@code frame} for all lit spotlights within {@value #MAX_LIGHT_RANGE} blocks. Visible
     * spotlights always emit; IR spotlights emit only when {@link ClientNvgManager#isIrVisionActive()}.
     */
    public static void collect(final LightFrame frame, final Camera camera, final float partialTick) {
        if (LOADED.isEmpty()) {
            return;
        }
        final ClientLevel level = Minecraft.getInstance().level;
        if (level == null || camera == null) {
            return;
        }
        final boolean irActive = ClientNvgManager.isIrVisionActive();
        final Vec3 camPos = camera.getPosition();
        final Iterator<IrSpotlightBlockEntity> it = LOADED.iterator();
        while (it.hasNext()) {
            final IrSpotlightBlockEntity be = it.next();
            if (be.isRemoved() || be.getLevel() != level) {
                it.remove();
                continue;
            }
            final BlockState state = be.getBlockState();
            if (!(state.getBlock() instanceof IrSpotlightBlock) || !state.getValue(IrSpotlightBlock.LIT)) {
                continue;
            }
            final boolean infrared = be.isInfrared();
            if (infrared && !irActive) {
                continue;
            }

            final BlockPos pos = be.getBlockPos();
            final Direction facing = state.getValue(IrSpotlightBlock.FACING);
            final double localX = pos.getX() + 0.5d + facing.getStepX() * 0.56d;
            final double localY = pos.getY() + 0.5d + facing.getStepY() * 0.56d;
            final double localZ = pos.getZ() + 0.5d + facing.getStepZ() * 0.56d;

            final ShipPose shipPose = VS_LOADED
                    ? VsClientSpotlightHelper.resolveShip(level, pos, localX, localY, localZ, SCRATCH_POS, SCRATCH_ROT, SCRATCH_W2S)
                    : null;
            final double worldX;
            final double worldY;
            final double worldZ;
            final float shipScale;
            if (shipPose != null) {
                worldX = SCRATCH_POS.x;
                worldY = SCRATCH_POS.y;
                worldZ = SCRATCH_POS.z;
                shipScale = shipPose.scale;
            } else {
                worldX = localX;
                worldY = localY;
                worldZ = localZ;
                shipScale = 1.0f;
            }

            final double relX = worldX - camPos.x;
            final double relY = worldY - camPos.y;
            final double relZ = worldZ - camPos.z;
            if (relX * relX + relY * relY + relZ * relZ > MAX_LIGHT_RANGE_SQ) {
                continue;
            }

            final RenderLight out = frame.add();
            if (out == null) {
                continue;
            }
            out.x = (float) relX;
            out.y = (float) relY;
            out.z = (float) relZ;

            if (shipPose != null) {
                final float yawDeg = directionYawDeg(facing);
                final float pitchDeg = directionPitchDeg(facing);
                out.setShipAnchor(
                        shipPose.shipId,
                        localX, localY, localZ,
                        yawDeg, pitchDeg, 0.0f,
                        SCRATCH_ROT,
                        SCRATCH_W2S
                );
            } else {
                out.setDirectionVector(facing.getStepX(), facing.getStepY(), facing.getStepZ());
            }

            out.setShape(LightShape.FLASHLIGHT);
            // In FLASHLIGHT shader, beam reach = radius * 12.0 (36 / 12 = 3.0 visible; 32 / 12 = 2.667 IR)
            out.radius = Math.max(0.35f, (be.getRange() / 12.0f) * shipScale);
            if (!infrared) {
                // Visible tactical halogen spotlight: warm-white beam with crisp volumetric haze
                out.setColorRgb(1.0f, 0.96f, 0.88f, be.getEffectiveIntensity());
                out.distance = 0.95f * shipScale;
                out.atmosphere = 0.11f;
                out.luminosity = 0.08f;
            } else {
                // Neutral high-luminance IR energy so Green P43, White P45, and Thermal all amplify crisply
                out.setColorRgb(0.95f, 1.0f, 0.96f, be.getEffectiveIntensity());
                out.distance = 0.90f * shipScale;
                out.atmosphere = 0.06f;
                out.luminosity = 0.06f;
            }
            out.angle = be.getAngle();
            out.setStretch(1.0f, 1.0f, 1.0f);
            out.setPivot(0.0f, 0.0f, 0.0f);
            out.setSeed(pos.hashCode());
            out.seeThrough = false; // Real 1/16 voxel shadows!
            out.vanillaGrid = false;
            out.unloadWithChunk = true;
            out.ignoreFog = false;
        }
    }

    // ------------------------------------------------------------------
    // 128-Block Spotlight & IR Emitter Lens Glare (incl. 850nm Near-IR)
    // ------------------------------------------------------------------

    @SubscribeEvent(priority = EventPriority.NORMAL)
    public static void onRenderLevelStage(final RenderLevelStageEvent event) {
        if (event.getStage() != RenderLevelStageEvent.Stage.AFTER_PARTICLES) {
            return;
        }
        if (LightShaderCompat.isRenderingShadowPass()) {
            return;
        }
        if (LOADED.isEmpty()) {
            return;
        }
        final Minecraft mc = Minecraft.getInstance();
        final ClientLevel level = mc.level;
        final Camera camera = event.getCamera();
        if (level == null || camera == null) {
            return;
        }

        final boolean irActive = ClientNvgManager.isIrVisionActive();
        final Vec3 camPos = camera.getPosition();
        final double camX = camPos.x;
        final double camY = camPos.y;
        final double camZ = camPos.z;

        // Concrete Matrix4f only (zero *fc interface dispatch)
        final Matrix4f mat = event.getPoseStack().last().pose();
        float camRightX = mat.m00();
        float camRightY = mat.m10();
        float camRightZ = mat.m20();
        final float rightLen = Mth.sqrt(camRightX * camRightX + camRightY * camRightY + camRightZ * camRightZ);
        if (rightLen > 1.0e-5f) {
            camRightX /= rightLen;
            camRightY /= rightLen;
            camRightZ /= rightLen;
        } else {
            camRightX = 1.0f;
            camRightY = 0.0f;
            camRightZ = 0.0f;
        }

        float camUpX = mat.m01();
        float camUpY = mat.m11();
        float camUpZ = mat.m21();
        final float upLen = Mth.sqrt(camUpX * camUpX + camUpY * camUpY + camUpZ * camUpZ);
        if (upLen > 1.0e-5f) {
            camUpX /= upLen;
            camUpY /= upLen;
            camUpZ /= upLen;
        } else {
            camUpX = 0.0f;
            camUpY = 1.0f;
            camUpZ = 0.0f;
        }

        BufferBuilder buf = null;
        boolean started = false;
        int prevShaderTex0 = 0;

        try {
            final Iterator<IrSpotlightBlockEntity> it = LOADED.iterator();
            while (it.hasNext()) {
                final IrSpotlightBlockEntity be = it.next();
                if (be.isRemoved() || be.getLevel() != level) {
                    it.remove();
                    continue;
                }
                final BlockState state = be.getBlockState();
                if (!(state.getBlock() instanceof IrSpotlightBlock) || !state.getValue(IrSpotlightBlock.LIT)) {
                    continue;
                }

                final boolean infrared = be.isInfrared();
                final boolean nakedEyeIr = infrared && !irActive;

                final BlockPos pos = be.getBlockPos();
                final Direction facing = state.getValue(IrSpotlightBlock.FACING);
                // Front bezel sits at +0.225 from block center; +0.27 along facing + 0.07 toward camera
                // guarantees 100% of the circular glare clears the front glass at every angle while
                // remaining honestly depth-tested against walls in front of it.
                final double localX = pos.getX() + 0.5d + facing.getStepX() * 0.27d;
                final double localY = pos.getY() + 0.5d + facing.getStepY() * 0.27d;
                final double localZ = pos.getZ() + 0.5d + facing.getStepZ() * 0.27d;

                SCRATCH_DIR.set(facing.getStepX(), facing.getStepY(), facing.getStepZ());
                final ShipPose shipPose = VS_LOADED
                    ? VsClientSpotlightHelper.resolveShip(level, pos, localX, localY, localZ, SCRATCH_POS, SCRATCH_ROT, SCRATCH_W2S)
                    : null;
                final double lensX;
                final double lensY;
                final double lensZ;
                if (shipPose != null) {
                    lensX = SCRATCH_POS.x;
                    lensY = SCRATCH_POS.y;
                    lensZ = SCRATCH_POS.z;
                    SCRATCH_ROT.transform(SCRATCH_DIR);
                    if (SCRATCH_DIR.isFinite() && SCRATCH_DIR.lengthSquared() > 1.0e-6d) {
                        SCRATCH_DIR.normalize();
                    }
                } else {
                    lensX = localX;
                    lensY = localY;
                    lensZ = localZ;
                }

                final double relX = lensX - camX;
                final double relY = lensY - camY;
                final double relZ = lensZ - camZ;
                final double distSq = relX * relX + relY * relY + relZ * relZ;
                final double maxRangeSq = nakedEyeIr ? MAX_NAKED_IR_RANGE_SQ : MAX_BEACON_RANGE_SQ;
                if (distSq > maxRangeSq || distSq < MIN_BEACON_DIST_SQ) {
                    continue;
                }

                final float dist = (float) Math.sqrt(distSq);
                final float invDist = 1.0f / dist;
                final float toCamX = (float) (-relX) * invDist;
                final float toCamY = (float) (-relY) * invDist;
                final float toCamZ = (float) (-relZ) * invDist;

                // Strict directional cull: never render lens flare when camera is behind or beside the housing
                final float facingDot = (float) (SCRATCH_DIR.x * toCamX + SCRATCH_DIR.y * toCamY + SCRATCH_DIR.z * toCamZ);
                if (nakedEyeIr ? (facingDot <= 0.12f) : (facingDot < 0.08f)) {
                    continue;
                }

                final float angleVis;
                final float directGlare = smooth01((facingDot - 0.35f) / 0.65f);
                final float farFade;
                final float baseSize;
                final float haloRadius;
                final float coreRadius;
                if (nakedEyeIr) {
                    angleVis = smooth01((facingDot - 0.12f) / 0.45f);
                    farFade = 1.0f - smooth01((dist - 16.0f) / 12.0f);
                    baseSize = 0.14f;
                    haloRadius = Mth.lerp(directGlare, baseSize * 0.85f, baseSize * 1.15f) + dist * 0.0025f;
                    coreRadius = Mth.lerp(directGlare, baseSize * 0.48f, baseSize * 0.68f) + dist * 0.0012f;
                } else if (!infrared) {
                    angleVis = smooth01((facingDot - 0.08f) / 0.42f);
                    farFade = 1.0f - smooth01((dist - 108.0f) / 20.0f);
                    baseSize = 0.28f;
                    haloRadius = Mth.lerp(directGlare, baseSize * 0.90f, baseSize * 1.32f) + dist * 0.014f;
                    coreRadius = Mth.lerp(directGlare, baseSize * 0.50f, baseSize * 0.74f) + dist * 0.0065f;
                } else {
                    angleVis = smooth01((facingDot - 0.08f) / 0.42f);
                    farFade = 1.0f - smooth01((dist - 108.0f) / 20.0f);
                    baseSize = 0.24f;
                    haloRadius = Mth.lerp(directGlare, baseSize * 0.90f, baseSize * 1.30f) + dist * 0.013f;
                    coreRadius = Mth.lerp(directGlare, baseSize * 0.50f, baseSize * 0.72f) + dist * 0.006f;
                }

                final float vis = angleVis * farFade;
                if (vis <= 0.005f) {
                    continue;
                }

                // Skip billboards strictly behind camera near plane
                final float viewZ = mat.m02() * (float) relX
                        + mat.m12() * (float) relY
                        + mat.m22() * (float) relZ
                        + mat.m32();
                if (viewZ > haloRadius + 0.5f) {
                    continue;
                }

                final float nudge = 0.07f;
                final float cx = (float) relX + toCamX * nudge;
                final float cy = (float) relY + toCamY * nudge;
                final float cz = (float) relZ + toCamZ * nudge;

                if (!started) {
                    final int texId = ensureFlareTexture();
                    if (texId == 0) {
                        return;
                    }
                    prevShaderTex0 = RenderSystem.getShaderTexture(0);
                    RenderSystem.enableBlend();
                    RenderSystem.blendFuncSeparate(
                            GlStateManager.SourceFactor.SRC_ALPHA,
                            GlStateManager.DestFactor.ONE,
                            GlStateManager.SourceFactor.ZERO,
                            GlStateManager.DestFactor.ONE
                    );
                    RenderSystem.enableDepthTest();
                    RenderSystem.depthMask(false);
                    RenderSystem.disableCull();
                    RenderSystem.setShader(GameRenderer::getPositionTexColorShader);
                    RenderSystem.setShaderTexture(0, texId);
                    RenderSystem.setShaderColor(1.0f, 1.0f, 1.0f, 1.0f);
                    buf = Tesselator.getInstance().getBuilder();
                    buf.begin(VertexFormat.Mode.QUADS, DefaultVertexFormat.POSITION_TEX_COLOR);
                    started = true;
                }

                if (nakedEyeIr) {
                    // Naked-eye Near-IR 850nm: subtle, unmistakable dim cherry-red diode glow (alpha <= 0.38)
                    final float haloAlpha = Mth.clamp(Mth.lerp(directGlare, 0.14f, 0.24f) * vis, 0.0f, 0.24f);
                    if (haloAlpha > 0.005f) {
                        emitQuad(buf, mat, cx, cy, cz,
                                camRightX, camRightY, camRightZ,
                                camUpX, camUpY, camUpZ,
                                haloRadius, haloRadius,
                                0.88f, 0.07f, 0.11f, haloAlpha);
                    }
                    final float coreAlpha = Mth.clamp(Mth.lerp(directGlare, 0.24f, 0.38f) * vis, 0.0f, 0.38f);
                    if (coreAlpha > 0.005f) {
                        emitQuad(buf, mat, cx, cy, cz,
                                camRightX, camRightY, camRightZ,
                                camUpX, camUpY, camUpZ,
                                coreRadius, coreRadius,
                                0.88f, 0.07f, 0.11f, coreAlpha);
                    }
                } else if (!infrared) {
                    // Visible tactical spotlight: crisp warm-white circular halogen glare
                    final float haloAlpha = Mth.clamp(Mth.lerp(directGlare, 0.40f, 0.78f) * vis, 0.0f, 1.0f);
                    if (haloAlpha > 0.005f) {
                        emitQuad(buf, mat, cx, cy, cz,
                                camRightX, camRightY, camRightZ,
                                camUpX, camUpY, camUpZ,
                                haloRadius, haloRadius,
                                1.0f, 0.96f, 0.86f, haloAlpha);
                    }
                    final float coreAlpha = Mth.clamp(Mth.lerp(directGlare, 0.78f, 0.98f) * vis, 0.0f, 1.0f);
                    emitQuad(buf, mat, cx, cy, cz,
                            camRightX, camRightY, camRightZ,
                            camUpX, camUpY, camUpZ,
                            coreRadius, coreRadius,
                            1.0f, 0.98f, 0.92f, coreAlpha);
                    if (directGlare > 0.20f) {
                        final float hotRadius = coreRadius * 0.54f;
                        final float hotAlpha = Mth.clamp(0.80f * directGlare * farFade, 0.0f, 1.0f);
                        if (hotAlpha > 0.005f) {
                            emitQuad(buf, mat, cx, cy, cz,
                                    camRightX, camRightY, camRightZ,
                                    camUpX, camUpY, camUpZ,
                                    hotRadius, hotRadius,
                                    1.0f, 1.0f, 0.98f, hotAlpha);
                        }
                    }
                } else {
                    // IR spotlight through NVG / IR Optics: bright crisp circular IR glare
                    final float haloAlpha = Mth.clamp(Mth.lerp(directGlare, 0.36f, 0.74f) * vis, 0.0f, 1.0f);
                    if (haloAlpha > 0.005f) {
                        emitQuad(buf, mat, cx, cy, cz,
                                camRightX, camRightY, camRightZ,
                                camUpX, camUpY, camUpZ,
                                haloRadius, haloRadius,
                                0.88f, 1.0f, 0.92f, haloAlpha);
                    }
                    final float coreAlpha = Mth.clamp(Mth.lerp(directGlare, 0.74f, 0.96f) * vis, 0.0f, 1.0f);
                    emitQuad(buf, mat, cx, cy, cz,
                            camRightX, camRightY, camRightZ,
                            camUpX, camUpY, camUpZ,
                            coreRadius, coreRadius,
                            0.94f, 1.0f, 0.96f, coreAlpha);
                    if (directGlare > 0.20f) {
                        final float hotRadius = coreRadius * 0.52f;
                        final float hotAlpha = Mth.clamp(0.75f * directGlare * farFade, 0.0f, 1.0f);
                        if (hotAlpha > 0.005f) {
                            emitQuad(buf, mat, cx, cy, cz,
                                    camRightX, camRightY, camRightZ,
                                    camUpX, camUpY, camUpZ,
                                    hotRadius, hotRadius,
                                    1.0f, 1.0f, 1.0f, hotAlpha);
                        }
                    }
                }
            }

            if (started && buf != null && buf.building()) {
                BufferUploader.drawWithShader(buf.end());
            }
        } finally {
            if (buf != null && buf.building()) {
                buf.discard();
            }
            if (started) {
                RenderSystem.setShaderTexture(0, prevShaderTex0);
                RenderSystem.defaultBlendFunc();
                RenderSystem.disableBlend();
                RenderSystem.depthMask(true);
                RenderSystem.enableDepthTest();
                RenderSystem.enableCull();
                RenderSystem.setShaderColor(1.0f, 1.0f, 1.0f, 1.0f);
            }
        }
    }

    private static void emitQuad(
            final BufferBuilder buf,
            final Matrix4f mat,
            final float cx, final float cy, final float cz,
            final float rightX, final float rightY, final float rightZ,
            final float upX, final float upY, final float upZ,
            final float halfW, final float halfH,
            final float r, final float g, final float b, final float a
    ) {
        final float rdx = rightX * halfW;
        final float rdy = rightY * halfW;
        final float rdz = rightZ * halfW;
        final float udx = upX * halfH;
        final float udy = upY * halfH;
        final float udz = upZ * halfH;

        buf.vertex(mat, cx - rdx - udx, cy - rdy - udy, cz - rdz - udz).uv(0.0f, 1.0f).color(r, g, b, a).endVertex();
        buf.vertex(mat, cx - rdx + udx, cy - rdy + udy, cz - rdz + udz).uv(0.0f, 0.0f).color(r, g, b, a).endVertex();
        buf.vertex(mat, cx + rdx + udx, cy + rdy + udy, cz + rdz + udz).uv(1.0f, 0.0f).color(r, g, b, a).endVertex();
        buf.vertex(mat, cx + rdx - udx, cy + rdy - udy, cz + rdz - udz).uv(1.0f, 1.0f).color(r, g, b, a).endVertex();
    }

    private static float directionYawDeg(final Direction dir) {
        return switch (dir) {
            case SOUTH -> 0.0f;
            case WEST -> 90.0f;
            case NORTH -> 180.0f;
            case EAST -> -90.0f;
            case UP, DOWN -> 0.0f;
        };
    }

    private static float directionPitchDeg(final Direction dir) {
        return switch (dir) {
            case DOWN -> 90.0f;
            case UP -> -90.0f;
            default -> 0.0f;
        };
    }

    private static float smooth01(final float t) {
        final float c = Mth.clamp(t, 0.0f, 1.0f);
        return c * c * (3.0f - 2.0f * c);
    }

    private static int ensureFlareTexture() {
        if (flareTexId != 0) {
            return flareTexId;
        }
        final ByteBuffer rgba = MemoryUtil.memAlloc(FLARE_TEX_SIZE * FLARE_TEX_SIZE * 4);
        try {
            final float half = (FLARE_TEX_SIZE - 1) * 0.5f;
            for (int y = 0; y < FLARE_TEX_SIZE; y++) {
                final float dy = (y - half) / half;
                final float dy2 = dy * dy;
                for (int x = 0; x < FLARE_TEX_SIZE; x++) {
                    final int a;
                    if (x == 0 || y == 0 || x == FLARE_TEX_SIZE - 1 || y == FLARE_TEX_SIZE - 1) {
                        a = 0;
                    } else {
                        final float dx = (x - half) / half;
                        final float r2 = dx * dx + dy2;
                        if (r2 >= 1.0f) {
                            a = 0;
                        } else {
                            // Pure radially symmetric smooth circular optical disc (zero horizontal oval/eye)
                            final float radialMask = (1.0f - r2) * (1.0f - r2);
                            final float core = (float) Math.exp(-r2 * 18.0d) * radialMask;
                            final float halo = 0.56f * (float) Math.exp(-r2 * 4.5d) * radialMask;
                            a = Mth.clamp(Math.round(Mth.clamp(core + halo, 0.0f, 1.0f) * 255.0f), 0, 255);
                        }
                    }
                    rgba.put((byte) 255);
                    rgba.put((byte) 255);
                    rgba.put((byte) 255);
                    rgba.put((byte) a);
                }
            }
            rgba.flip();

            final int prevActive = GL11.glGetInteger(GL13.GL_ACTIVE_TEXTURE);
            final int prevPbo = GL11.glGetInteger(GL21.GL_PIXEL_UNPACK_BUFFER_BINDING);
            final int prevRowLen = GL11.glGetInteger(GL11.GL_UNPACK_ROW_LENGTH);
            final int prevSkipPx = GL11.glGetInteger(GL11.GL_UNPACK_SKIP_PIXELS);
            final int prevSkipRows = GL11.glGetInteger(GL11.GL_UNPACK_SKIP_ROWS);
            final int prevAlign = GL11.glGetInteger(GL11.GL_UNPACK_ALIGNMENT);
            LightGl.activeTexture(0);
            final int prevTex0 = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
            final int tex = LightGl.genTexture();
            try {
                if (prevPbo != 0) {
                    GL15.glBindBuffer(GL21.GL_PIXEL_UNPACK_BUFFER, 0);
                }
                LightGl.bindTexture(0, tex);
                LightGl.texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_LINEAR);
                LightGl.texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_LINEAR);
                LightGl.texParameter(GL11.GL_TEXTURE_2D, GL12.GL_TEXTURE_BASE_LEVEL, 0);
                LightGl.texParameter(GL11.GL_TEXTURE_2D, GL12.GL_TEXTURE_MAX_LEVEL, 0);
                LightGl.texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL12.GL_CLAMP_TO_EDGE);
                LightGl.texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE);
                GL11.glPixelStorei(GL11.GL_UNPACK_ROW_LENGTH, 0);
                GL11.glPixelStorei(GL11.GL_UNPACK_SKIP_PIXELS, 0);
                GL11.glPixelStorei(GL11.GL_UNPACK_SKIP_ROWS, 0);
                GL11.glPixelStorei(GL11.GL_UNPACK_ALIGNMENT, 1);
                GL11.glTexImage2D(GL11.GL_TEXTURE_2D, 0, GL11.GL_RGBA8, FLARE_TEX_SIZE, FLARE_TEX_SIZE, 0,
                        GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, rgba);
            } finally {
                GL11.glPixelStorei(GL11.GL_UNPACK_ROW_LENGTH, prevRowLen);
                GL11.glPixelStorei(GL11.GL_UNPACK_SKIP_PIXELS, prevSkipPx);
                GL11.glPixelStorei(GL11.GL_UNPACK_SKIP_ROWS, prevSkipRows);
                GL11.glPixelStorei(GL11.GL_UNPACK_ALIGNMENT, prevAlign);
                if (prevPbo != 0) {
                    GL15.glBindBuffer(GL21.GL_PIXEL_UNPACK_BUFFER, prevPbo);
                }
                LightGl.bindTexture(0, prevTex0);
                if (prevActive >= GL13.GL_TEXTURE0) {
                    LightGl.activeTexture(prevActive - GL13.GL_TEXTURE0);
                } else {
                    LightGl.activeTexture(0);
                }
            }
            flareTexId = tex;
            return tex;
        } finally {
            MemoryUtil.memFree(rgba);
        }
    }

    private static void freeResources() {
        LOADED.clear();
        final int texToDelete = flareTexId;
        flareTexId = 0;
        if (texToDelete != 0) {
            if (RenderSystem.isOnRenderThread()) {
                LightGl.deleteTexture(texToDelete);
            } else {
                RenderSystem.recordRenderCall(() -> LightGl.deleteTexture(texToDelete));
            }
        }
    }

    @SubscribeEvent
    public static void onLevelUnload(final net.minecraftforge.event.level.LevelEvent.Unload event) {
        if (event.getLevel().isClientSide()) {
            LOADED.removeIf(be -> be == null || be.isRemoved() || be.getLevel() == event.getLevel());
        }
    }

    @SubscribeEvent
    public static void onClientLogout(final ClientPlayerNetworkEvent.LoggingOut event) {
        freeResources();
    }

    @SubscribeEvent
    public static void onGameShutdown(final GameShuttingDownEvent event) {
        freeResources();
    }

    // ------------------------------------------------------------------
    // Guarded VS2 ClientShip Transform Helper (safe without VS2)
    // ------------------------------------------------------------------

    private static final class ShipPose {
        long shipId;
        float scale;
    }

    private static final ShipPose SCRATCH_SHIP_POSE = new ShipPose();

    private static final class VsClientSpotlightHelper {
        private static final boolean VS_LOADED = ModList.get().isLoaded("valkyrienskies");

        @Nullable
        static ShipPose resolveShip(
                final ClientLevel level,
                final BlockPos pos,
                final double lx,
                final double ly,
                final double lz,
                final Vector3d outWorldPos,
                final Quaterniond outRot,
                final Matrix4d outWorldToShip
        ) {
            if (!VS_LOADED) {
                return null;
            }
            try {
                final Ship ship = VsBridge.getShipAt(level, pos).orElse(null);
                if (!(ship instanceof ClientShip clientShip)) {
                    return null;
                }
                final ShipTransform rt = clientShip.getRenderTransform();
                final Matrix4dc s2w = rt.getShipToWorld();
                s2w.transformPosition(lx, ly, lz, outWorldPos);
                if (!outWorldPos.isFinite()) {
                    return null;
                }
                final Quaterniondc rot = rt.getShipToWorldRotation();
                outRot.set(rot.x(), rot.y(), rot.z(), rot.w());
                if (!outRot.isFinite() || outRot.lengthSquared() < 1.0e-8d) {
                    outRot.identity();
                } else {
                    outRot.normalize();
                }
                outWorldToShip.set(rt.getWorldToShip());
                final Vector3dc scaleVec = rt.getShipToWorldScaling();
                float s = (float) ((Math.abs(scaleVec.x()) + Math.abs(scaleVec.y()) + Math.abs(scaleVec.z())) / 3.0d);
                if (!Float.isFinite(s) || s < 0.05f || s > 16.0f) {
                    s = 1.0f;
                }
                SCRATCH_SHIP_POSE.shipId = clientShip.getId();
                SCRATCH_SHIP_POSE.scale = s;
                return SCRATCH_SHIP_POSE;
            } catch (final Throwable ignored) {
                return null;
            }
        }
    }
}
