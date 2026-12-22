package com.physmod.lights.client;

import com.mojang.blaze3d.platform.GlStateManager;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.BufferUploader;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.Tesselator;
import com.mojang.blaze3d.vertex.VertexFormat;
import com.physmod.PhysMod;
import com.physmod.lights.item.FlashlightItem;
import com.physmod.lights.model.LightAnimation;
import com.physmod.lights.model.LightColors;
import com.physmod.lights.model.LightData;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.Tag;
import net.minecraft.util.Mth;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.phys.Vec3;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.client.event.ClientPlayerNetworkEvent;
import net.minecraftforge.client.event.RenderLevelStageEvent;
import net.minecraftforge.event.GameShuttingDownEvent;
import net.minecraftforge.eventbus.api.EventPriority;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;
import org.joml.Matrix4f;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL12;
import org.lwjgl.opengl.GL13;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL21;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Client-only emissive lens-beacon &amp; directional glare renderer for held {@link FlashlightItem}s.
 *
 * <p>Whenever any alive, non-spectator player within {@value #MAX_RANGE} blocks holds a lit
 * flashlight (in main hand and/or offhand), other players — as well as the local player in
 * third-person camera modes — see a vivid circular glowing emissive lens glare right on the
 * flashlight's front lens bezel, clearly visible even across pitch-black True Darkness up to
 * {@value #MAX_RANGE} blocks away.
 *
 * <ul>
 *   <li><strong>Side / oblique view ({@code facing <= 0.1}):</strong> crisp warm-white glowing
 *       lens bead ({@code 0.11 + dist * 0.006}) that remains a clear pinpoint star at 80–128
 *       blocks.</li>
 *   <li><strong>Direct aim ({@code facing > 0.3 -> 1.0}):</strong> blooms smoothly into a
 *       blinding white-hot circular core ({@code 0.18 + dist * 0.014}) surrounded by a
 *       flashlight-tinted symmetric optical halo + subtle 4-point starburst ({@code 0.45 + dist * 0.032}).</li>
 *   <li><strong>True depth occlusion:</strong> depth-tested with depth writes disabled and
 *       additive blending ({@code SRC_ALPHA, ONE}), so walls and blocks naturally occlude the
 *       flashlight glare while it blazes vividly over True Darkness.</li>
 * </ul>
 */
@Mod.EventBusSubscriber(modid = PhysMod.MOD_ID, value = Dist.CLIENT, bus = Mod.EventBusSubscriber.Bus.FORGE)
public final class ClientFlashlightBeaconRenderer {

    private static final double MAX_RANGE = 128.0d;
    private static final double MAX_RANGE_SQ = MAX_RANGE * MAX_RANGE;
    private static final double MAX_NAKED_IR_RANGE = 24.0d;
    private static final double MAX_NAKED_IR_RANGE_SQ = MAX_NAKED_IR_RANGE * MAX_NAKED_IR_RANGE;
    private static final double MIN_DIST_SQ = 0.15d * 0.15d;
    private static final int FLARE_TEX_SIZE = 64;

    private static final InteractionHand[] HANDS = {InteractionHand.MAIN_HAND, InteractionHand.OFF_HAND};
    private static final LightAnimation.EvalOut ANIM_OUT = new LightAnimation.EvalOut();

    private record CachedLight(CompoundTag tagRef, LightData data) {
    }

    private static final Map<Long, CachedLight> TAG_CACHE = new HashMap<>();

    private static int flareTexId = 0;

    private ClientFlashlightBeaconRenderer() {
    }

    /**
     * Expires previous-frame lens captures at the start of each level render, before entities draw.
     * The capture mixin repopulates the registry during entity rendering; this renderer consumes it
     * later in the same frame at {@link RenderLevelStageEvent.Stage#AFTER_PARTICLES}.
     */
    @SubscribeEvent(priority = EventPriority.NORMAL)
    public static void onRenderLevelStageFrameStart(final RenderLevelStageEvent event) {
        if (event.getStage() == RenderLevelStageEvent.Stage.AFTER_SKY) {
            HandLensCapture.beginFrame();
        }
    }

    @SubscribeEvent(priority = EventPriority.NORMAL)
    public static void onRenderLevelStage(final RenderLevelStageEvent event) {
        if (event.getStage() != RenderLevelStageEvent.Stage.AFTER_PARTICLES) {
            return;
        }
        if (LightShaderCompat.isRenderingShadowPass()) {
            return;
        }
        final Minecraft mc = Minecraft.getInstance();
        final ClientLevel level = mc.level;
        final Camera camera = event.getCamera();
        if (level == null || camera == null) {
            return;
        }
        final List<? extends Player> players = level.players();
        if (players.isEmpty()) {
            return;
        }

        final float partialTick = event.getPartialTick();
        final Vec3 camPos = camera.getPosition();
        final double camX = camPos.x;
        final double camY = camPos.y;
        final double camZ = camPos.z;
        final boolean firstPerson = mc.options.getCameraType().isFirstPerson();

        final Matrix4f mat = event.getPoseStack().last().pose();
        // World-to-view rows 0 and 1 (JOML m<col><row>) = camera screen Right & Up axes in world space.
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

        final double animTimeSec = (level.getGameTime() + (double) partialTick) / 20.0d;
        final boolean irActive = com.physmod.nvg.client.ClientNvgManager.isIrVisionActive();

        BufferBuilder buf = null;
        boolean started = false;
        int prevShaderTex0 = 0;

        try {
            for (final Player player : players) {
                if (player == null || !player.isAlive() || player.isSpectator()) {
                    continue;
                }
                if (player == mc.player && firstPerson) {
                    continue;
                }

                // Quick hand pre-check before computing interpolated transforms
                final ItemStack mainStack = player.getMainHandItem();
                final ItemStack offStack = player.getOffhandItem();
                final boolean mainLit = !mainStack.isEmpty()
                        && mainStack.getItem() instanceof FlashlightItem
                        && ClientFlashlightLights.isEffectivelyLit(player, mainStack);
                final boolean offLit = !offStack.isEmpty()
                        && offStack.getItem() instanceof FlashlightItem
                        && ClientFlashlightLights.isEffectivelyLit(player, offStack);
                if (!mainLit && !offLit) {
                    continue;
                }

                final double px = Mth.lerp(partialTick, player.xo, player.getX());
                final double py = Mth.lerp(partialTick, player.yo, player.getY());
                final double pz = Mth.lerp(partialTick, player.zo, player.getZ());
                final double eyeY = py + player.getEyeHeight();

                // Coarse distance check (128 + small arm-reach margin)
                final double coarseDx = px - camX;
                final double coarseDy = eyeY - camY;
                final double coarseDz = pz - camZ;
                if (coarseDx * coarseDx + coarseDy * coarseDy + coarseDz * coarseDz > (MAX_RANGE + 2.0d) * (MAX_RANGE + 2.0d)) {
                    continue;
                }

                for (final InteractionHand hand : HANDS) {
                    final boolean isMain = hand == InteractionHand.MAIN_HAND;
                    if (isMain ? !mainLit : !offLit) {
                        continue;
                    }
                    final ItemStack stack = isMain ? mainStack : offStack;
                    final LightData data = readCachedLightData(player, hand, stack);
                    if (data == null || !data.enabled()) {
                        continue;
                    }
                    final boolean nakedEyeIr = data.infrared() && !irActive;

                    final int seed = player.getUUID().hashCode() ^ (isMain ? 0x1a2b3c4d : 0x517cc1b7);
                    LightAnimation.evaluate(data, animTimeSec, ANIM_OUT, seed);

                    final LightAnimation presetEnum = LightAnimation.byName(data.animPreset());
                    final boolean presetDrivesColor = presetEnum == LightAnimation.RAINBOW || presetEnum.usesSecondaryColor();
                    if (!presetDrivesColor && LightColors.isDark(data.color())) {
                        continue;
                    }

                    float effIntensity = Math.abs(data.intensity() * ANIM_OUT.intensityMul);
                    // Sync low-battery electrical stutter in the final 5% of charge
                    if (!player.getAbilities().instabuild && !FlashlightItem.isInfiniteCharge(stack)) {
                        final int charge = FlashlightItem.getCharge(stack);
                        final int maxCharge = FlashlightItem.getMaxCharge(stack);
                        final int lowThreshold = Math.max(1, (int) Math.ceil(maxCharge * 0.05d));
                        if (charge > 0 && charge <= lowThreshold) {
                            effIntensity *= computeLowBatteryFlicker(charge, lowThreshold, animTimeSec, seed);
                        }
                    }
                    if (effIntensity <= 0.01f) {
                        continue;
                    }

                    // Anchor strictly on the REAL rendered front lens of the held 3D flashlight,
                    // captured from the live item-render PoseStack (arm pose + hand offset + JSON
                    // display transform). Falls back to skipping when the lens was not drawn this
                    // frame, so the sprite can never float in front of / sink inside the model.
                    final HandLensCapture.Lens lens = HandLensCapture.get(player.getId(), !isMain);
                    if (lens == null) {
                        continue;
                    }
                    final double lensX = lens.worldPos().x;
                    final double lensY = lens.worldPos().y;
                    final double lensZ = lens.worldPos().z;
                    // True barrel forward (model -Z) for the directional glare / facing cull.
                    final double fx = lens.worldForward().x;
                    final double fy = lens.worldForward().y;
                    final double fz = lens.worldForward().z;

                    final double relX = lensX - camX;
                    final double relY = lensY - camY;
                    final double relZ = lensZ - camZ;
                    final double distSq = relX * relX + relY * relY + relZ * relZ;
                    final double maxRangeSq = nakedEyeIr ? MAX_NAKED_IR_RANGE_SQ : MAX_RANGE_SQ;
                    if (distSq > maxRangeSq || distSq < MIN_DIST_SQ) {
                        continue;
                    }

                    final float dist = (float) Math.sqrt(distSq);
                    final float invDist = 1.0f / dist;
                    final float toCamX = (float) (-relX) * invDist;
                    final float toCamY = (float) (-relY) * invDist;
                    final float toCamZ = (float) (-relZ) * invDist;

                    // Directional glare factor: dot(beamDir, toCam)
                    final float facing = (float) (fx * toCamX + fy * toCamY + fz * toCamZ);

                    if (nakedEyeIr) {
                        // Naked-eye Near-IR 850nm: strictly directional dim cherry-red diode glow on the front lens
                        if (facing <= 0.15f) {
                            continue;
                        }
                        final float angleVis = smooth01((facing - 0.15f) / 0.45f);
                        final float directGlare = smooth01((facing - 0.35f) / 0.65f);
                        final float farFade = 1.0f - smooth01((dist - 14.0f) / 10.0f);
                        final float rawIntensity = Mth.clamp(effIntensity / 1.15f, 0.0f, 1.0f);
                        final float intensityScale = Mth.sqrt(rawIntensity);
                        final float vis = angleVis * farFade * intensityScale;
                        if (vis <= 0.005f) {
                            continue;
                        }

                        final float baseSize = 0.11f;
                        final float haloRadius = Mth.lerp(directGlare, baseSize * 0.90f, baseSize * 1.18f) + dist * 0.002f;
                        final float coreRadius = Mth.lerp(directGlare, baseSize * 0.52f, baseSize * 0.72f) + dist * 0.001f;

                        final float viewZ = mat.m02() * (float) relX
                                + mat.m12() * (float) relY
                                + mat.m22() * (float) relZ
                                + mat.m32();
                        if (viewZ > haloRadius + 0.5f) {
                            continue;
                        }

                        final float nudge = 0.055f;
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

                        final float haloAlpha = Mth.clamp(Mth.lerp(directGlare, 0.12f, 0.22f) * vis, 0.0f, 0.22f);
                        if (haloAlpha > 0.005f) {
                            emitQuad(buf, mat, cx, cy, cz,
                                    camRightX, camRightY, camRightZ,
                                    camUpX, camUpY, camUpZ,
                                    haloRadius, haloRadius,
                                    0.88f, 0.07f, 0.11f, haloAlpha);
                        }
                        final float coreAlpha = Mth.clamp(Mth.lerp(directGlare, 0.20f, 0.34f) * vis, 0.0f, 0.34f);
                        if (coreAlpha > 0.005f) {
                            emitQuad(buf, mat, cx, cy, cz,
                                    camRightX, camRightY, camRightZ,
                                    camUpX, camUpY, camUpZ,
                                    coreRadius, coreRadius,
                                    0.88f, 0.07f, 0.11f, coreAlpha);
                        }
                        continue;
                    }

                    final float preGlare = smooth01((facing - 0.10f) / 0.25f);
                    final float directGlare = smooth01((facing - 0.30f) / 0.70f);
                    final float bloom = 0.15f * preGlare + 0.85f * directGlare;

                    // Subtle softening when viewed from strictly behind the holder; full crisp bead from the side/front
                    final float backFade = 0.45f + 0.55f * smooth01((facing + 0.75f) / 0.65f);
                    final float farFade = 1.0f - smooth01((dist - 110.0f) / 18.0f);
                    final float rawIntensity = Mth.clamp(effIntensity / 1.15f, 0.0f, 1.35f);
                    final float intensityScale = rawIntensity < 1.0f ? Mth.sqrt(rawIntensity) : rawIntensity;
                    final float vis = farFade * backFade * intensityScale;
                    if (vis <= 0.005f) {
                        continue;
                    }

                    // Side view (facing <= 0.1): crisp bead 0.11 + dist * 0.006
                    // Direct aim (facing -> 1.0): core 0.18 + dist * 0.014, outer tinted halo 0.45 + dist * 0.032
                    final float coreRadius = Mth.lerp(bloom, 0.11f + dist * 0.006f, 0.18f + dist * 0.014f);
                    final float haloRadius = Mth.lerp(bloom, 0.20f + dist * 0.011f, 0.45f + dist * 0.032f);

                    // Skip flares strictly behind the camera near plane
                    final float viewZ = mat.m02() * (float) relX
                            + mat.m12() * (float) relY
                            + mat.m22() * (float) relZ
                            + mat.m32();
                    if (viewZ > haloRadius + 0.5f) {
                        continue;
                    }

                    // Tiny camera-ward nudge (< 1 block pixel) clears the 3D flashlight bezel without ever poking through walls
                    final float nudge = facing >= -0.15f ? 0.055f : 0.025f;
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

                    final float tintR = Mth.clamp(ANIM_OUT.r, 0.0f, 1.0f);
                    final float tintG = Mth.clamp(ANIM_OUT.g, 0.0f, 1.0f);
                    final float tintB = Mth.clamp(ANIM_OUT.b, 0.0f, 1.0f);

                    // 1. Radially symmetric outer tinted optical halo (strictly square billboard)
                    final float haloAlpha = Mth.clamp(Mth.lerp(bloom, 0.34f, 0.90f) * vis, 0.0f, 1.0f);
                    if (haloAlpha > 0.005f) {
                        emitQuad(buf, mat, cx, cy, cz,
                                camRightX, camRightY, camRightZ,
                                camUpX, camUpY, camUpZ,
                                haloRadius, haloRadius,
                                tintR, tintG, tintB, haloAlpha);
                    }

                    // 2. Incandescent hot-white core subtly kissed by the flashlight color
                    final float coreR = Mth.lerp(0.76f, tintR, 1.0f);
                    final float coreG = Mth.lerp(0.76f, tintG, 1.0f);
                    final float coreB = Mth.lerp(0.76f, tintB, 1.0f);
                    final float coreAlpha = Mth.clamp(Mth.lerp(bloom, 0.88f, 1.0f) * vis, 0.0f, 1.0f);
                    emitQuad(buf, mat, cx, cy, cz,
                            camRightX, camRightY, camRightZ,
                            camUpX, camUpY, camUpZ,
                            coreRadius, coreRadius,
                            coreR, coreG, coreB, coreAlpha);

                    // 3. Blinding pure-white central pinpoint boost when aimed directly toward viewer
                    if (directGlare > 0.15f) {
                        final float hotRadius = coreRadius * 0.56f;
                        final float hotAlpha = Mth.clamp(0.72f * directGlare * farFade * intensityScale, 0.0f, 1.0f);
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

    private static float smooth01(final float t) {
        final float c = Mth.clamp(t, 0.0f, 1.0f);
        return c * c * (3.0f - 2.0f * c);
    }

    private static float computeLowBatteryFlicker(
            final int charge,
            final int lowThreshold,
            final double animTimeSec,
            final int seed
    ) {
        final float urgency = Mth.clamp(1.0f - (float) charge / (float) lowThreshold, 0.0f, 1.0f);
        final double t = animTimeSec + ((seed & 0xFFFF) * 0.013d);
        final double pulse = Math.sin(t * 7.1d) * Math.sin(t * 17.9d);
        final double jitter = Math.sin(t * 23.0d) * Math.sin(t * 53.7d) * Math.cos(t * 11.3d);
        if (pulse > (0.62d - 0.18d * urgency)) {
            return Mth.lerp(urgency, 0.55f, 0.18f);
        }
        if (jitter > 0.35d) {
            return Mth.lerp(urgency, 0.85f, 0.65f);
        }
        return 1.0f;
    }

    private static LightData readCachedLightData(
            final Player player,
            final InteractionHand hand,
            final ItemStack stack
    ) {
        final CompoundTag root = stack.getTag();
        if (root == null || !root.contains(FlashlightItem.TAG_LIGHT, Tag.TAG_COMPOUND)) {
            return FlashlightItem.defaultLightData(FlashlightItem.isInfrared(stack));
        }
        final CompoundTag lightTag = root.getCompound(FlashlightItem.TAG_LIGHT);
        final long key = (((long) player.getId()) << 1) | (hand == InteractionHand.OFF_HAND ? 1L : 0L);
        final CachedLight cached = TAG_CACHE.get(key);
        if (cached != null && cached.tagRef() == lightTag) {
            return cached.data();
        }
        if (TAG_CACHE.size() > 64) {
            TAG_CACHE.clear();
        }
        final LightData parsed = FlashlightItem.readLightData(stack);
        TAG_CACHE.put(key, new CachedLight(lightTag, parsed));
        return parsed;
    }

    /**
     * Lazily generates a crisp {@value #FLARE_TEX_SIZE}x{@value #FLARE_TEX_SIZE} procedural
     * circular lens-glare RGBA texture on the render thread: radially symmetric hot-white center +
     * smooth exponential circular halo + subtle 4-point symmetric optical starburst, fading cleanly
     * to zero at {@code r = 1} so no quad seam ever appears.
     */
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
                        final float dx2 = dx * dx;
                        final float r2 = dx2 + dy2;

                        // Radially symmetric window dropping cleanly to 0 at r = 1
                        final float radialMask = r2 >= 1.0f ? 0.0f : (1.0f - r2) * (1.0f - r2);
                        // Tight circular incandescent hot center
                        final float core = (float) Math.exp(-r2 * 34.0d) * radialMask;
                        // Smooth circular exponential lens halo
                        final float halo = 0.58f * (float) Math.exp(-r2 * 5.8d) * radialMask;
                        // Subtle 4-point symmetric optical starburst cross (identical on X and Y)
                        final float starburst = 0.16f
                                * ((float) Math.exp(-dx2 * 42.0d - dy2 * 4.5d)
                                + (float) Math.exp(-dy2 * 42.0d - dx2 * 4.5d))
                                * radialMask;

                        final float combined = Mth.clamp(core + halo + starburst, 0.0f, 1.0f);
                        a = Mth.clamp(Math.round(combined * 255.0f), 0, 255);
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
        TAG_CACHE.clear();
        HandLensCapture.clear();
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
    public static void onClientLogout(final ClientPlayerNetworkEvent.LoggingOut event) {
        freeResources();
    }

    @SubscribeEvent
    public static void onGameShutdown(final GameShuttingDownEvent event) {
        freeResources();
    }
}
