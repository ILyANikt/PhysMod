package com.physmod.lights.client;

import com.physmod.lights.client.gui.LightEditorScreen;
import com.physmod.lights.item.FlashlightItem;
import com.physmod.lights.model.LightAnimation;
import com.physmod.lights.model.LightColors;
import com.physmod.lights.model.LightData;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.Tag;
import net.minecraft.util.Mth;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.HumanoidArm;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;
import org.joml.Vector3f;

import java.util.HashMap;
import java.util.Map;

/**
 * Client-only dynamic light emitter for held {@link FlashlightItem}s ({@code frontmine:flashlight}).
 *
 * <p>Scans nearby players within {@value #MAX_RANGE} blocks and emits full {@link RenderLight}
 * beams directly into {@link LightFrame} from each lit flashlight's hand muzzle (main hand and/or
 * offhand, 1st- and 3rd-person, wall-clip protected, True Darkness &amp; 3D block shadows compatible),
 * with live real-time preview while editing in {@link LightEditorScreen} and low-battery flicker in
 * the final 5% of charge. Zero {@code LightSavedData} clutter and zero extra per-tick sync packets.
 */
public final class ClientFlashlightLights {

    public static final double MAX_RANGE = 96.0d;
    private static final double MAX_RANGE_SQ = MAX_RANGE * MAX_RANGE;
    private static final InteractionHand[] HANDS = {InteractionHand.MAIN_HAND, InteractionHand.OFF_HAND};

    private static final LightAnimation.EvalOut ANIM_OUT = new LightAnimation.EvalOut();
    private static final BlockPos.MutableBlockPos SCRATCH_POS = new BlockPos.MutableBlockPos();

    private record SmoothedLook(Vec3 look, long nanos) {
    }

    private record CachedLight(CompoundTag tagRef, LightData data) {
    }

    private static final Map<Long, SmoothedLook> SMOOTHED_LOOKS = new HashMap<>();
    private static final Map<Long, CachedLight> TAG_CACHE = new HashMap<>();

    @Nullable
    private static InteractionHand previewHand;
    @Nullable
    private static LightData previewData;

    private ClientFlashlightLights() {
    }

    /** Updates the live real-time beam preview while {@link LightEditorScreen} edits a held flashlight. */
    public static void setEditorPreview(@Nullable final InteractionHand hand, @Nullable final LightData data) {
        if (hand == null || data == null) {
            clearEditorPreview();
            return;
        }
        previewHand = hand;
        previewData = data;
    }

    /** Clears any active held-flashlight live preview. */
    public static void clearEditorPreview() {
        previewHand = null;
        previewData = null;
    }

    /** Releases cached per-player smoothed looks, NBT parse cache, and preview state on disconnect. */
    public static void clear() {
        clearEditorPreview();
        SMOOTHED_LOOKS.clear();
        TAG_CACHE.clear();
    }

    /**
     * Returns {@code true} if {@code stack} is currently being live-previewed in the local player's
     * held-flashlight editor (used by the {@code frontmine:lit} item model property predicate).
     */
    public static boolean isPreviewing(@Nullable final LivingEntity entity, final ItemStack stack) {
        if (previewHand == null || previewData == null || !previewData.enabled() || stack.isEmpty()) {
            return false;
        }
        final Minecraft mc = Minecraft.getInstance();
        if (entity == null || entity != mc.player || !(mc.screen instanceof LightEditorScreen)) {
            return false;
        }
        return mc.player.getItemInHand(previewHand) == stack;
    }

    /** Returns {@code true} if {@code stack} is switched ON and has usable charge (or holder is Creative). */
    public static boolean isEffectivelyLit(@Nullable final LivingEntity entity, final ItemStack stack) {
        if (!FlashlightItem.isLit(stack)) {
            return false;
        }
        if (FlashlightItem.hasUsableCharge(stack)) {
            return true;
        }
        return entity instanceof Player player && player.getAbilities().instabuild;
    }

    /** Returns {@code true} if any alive non-spectator player holds a lit flashlight (or live preview is active). */
    public static boolean hasActiveFlashlight() {
        final Minecraft mc = Minecraft.getInstance();
        final ClientLevel level = mc.level;
        if (level == null) {
            return false;
        }
        if (previewHand != null && previewData != null) {
            if (mc.screen instanceof LightEditorScreen
                    && mc.player != null && mc.player.isAlive() && !mc.player.isSpectator()
                    && mc.player.getItemInHand(previewHand).getItem() instanceof FlashlightItem) {
                return true;
            }
            clearEditorPreview();
        }
        final boolean irActive = com.physmod.nvg.client.ClientNvgManager.isIrVisionActive();
        for (final Player player : level.players()) {
            if (!player.isAlive() || player.isSpectator()) {
                continue;
            }
            if (isVisiblyLitForCurrentVision(player, InteractionHand.MAIN_HAND, player.getMainHandItem(), irActive)
                    || isVisiblyLitForCurrentVision(player, InteractionHand.OFF_HAND, player.getOffhandItem(), irActive)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isVisiblyLitForCurrentVision(
            final Player player,
            final InteractionHand hand,
            final ItemStack stack,
            final boolean irActive
    ) {
        if (!isEffectivelyLit(player, stack)) {
            return false;
        }
        if (irActive) {
            return true;
        }
        // Skip infrared flashlights when IR vision is OFF so LightRenderer & DarknessFloor stay idle (0% shift/overhead)
        final LightData data = readCachedLightData(player, hand, stack);
        return data != null && data.enabled() && !data.infrared();
    }

    /** Emits dynamic {@link RenderLight} beams for all held lit flashlights (and live editor preview). */
    public static void collect(
            final LightFrame frame,
            final Camera camera,
            final float partialTick,
            final double animTimeSec
    ) {
        final Minecraft mc = Minecraft.getInstance();
        final ClientLevel level = mc.level;
        if (level == null || camera == null) {
            return;
        }
        if (previewHand != null && !(mc.screen instanceof LightEditorScreen)) {
            clearEditorPreview();
        }

        final Vec3 camPos = camera.getPosition();
        final Entity camEntity = mc.getCameraEntity();
        final boolean firstPerson = mc.options.getCameraType().isFirstPerson();

        for (final Player player : level.players()) {
            if (!player.isAlive() || player.isSpectator()) {
                continue;
            }
            final double px = Mth.lerp(partialTick, player.xo, player.getX());
            final double py = Mth.lerp(partialTick, player.yo, player.getY());
            final double pz = Mth.lerp(partialTick, player.zo, player.getZ());
            final double eyeY = py + player.getEyeHeight();
            final double dxCam = px - camPos.x;
            final double dyCam = eyeY - camPos.y;
            final double dzCam = pz - camPos.z;
            if (dxCam * dxCam + dyCam * dyCam + dzCam * dzCam > MAX_RANGE_SQ) {
                continue;
            }

            final boolean isOwnEntity = (player == camEntity) || (camEntity == null && player == mc.player);
            final boolean isFirstPersonLocal = firstPerson && isOwnEntity;
            final Vec3 eye = (isFirstPersonLocal && player == camera.getEntity())
                    ? camPos
                    : new Vec3(px, eyeY, pz);

            final float yawDeg = Mth.rotLerp(partialTick, player.yHeadRotO, player.yHeadRot);
            final float pitchDeg = Mth.lerp(partialTick, player.xRotO, player.getXRot());
            final Vec3 rawForward;
            if (isFirstPersonLocal && player == camera.getEntity()) {
                final Vector3f camLook = camera.getLookVector();
                final Vec3 lookVec = new Vec3(camLook.x, camLook.y, camLook.z);
                rawForward = lookVec.lengthSqr() > 1.0e-6d ? lookVec.normalize() : computeLookVec(yawDeg, pitchDeg);
            } else {
                rawForward = computeLookVec(yawDeg, pitchDeg);
            }

            for (final InteractionHand hand : HANDS) {
                final ItemStack stack = player.getItemInHand(hand);
                if (stack.isEmpty() || !(stack.getItem() instanceof FlashlightItem)) {
                    continue;
                }
                final boolean isPreview = (player == mc.player) && (previewHand == hand) && (previewData != null);
                if (!isPreview && !isEffectivelyLit(player, stack)) {
                    continue;
                }
                final LightData data = isPreview ? previewData : readCachedLightData(player, hand, stack);
                if (data == null || !data.enabled()) {
                    continue;
                }
                if (data.infrared() && !com.physmod.nvg.client.ClientNvgManager.isIrVisionActive()) {
                    continue;
                }
                if (isFirstPersonLocal && !data.visibleFirstPerson()) {
                    continue;
                }

                emitHeldFlashlight(
                        frame, level, player, hand, stack, data,
                        eye, camPos, rawForward,
                        isOwnEntity, isFirstPersonLocal, isPreview, animTimeSec
                );
            }
        }
    }

    private static void emitHeldFlashlight(
            final LightFrame frame,
            final ClientLevel level,
            final Player player,
            final InteractionHand hand,
            final ItemStack stack,
            final LightData data,
            final Vec3 eye,
            final Vec3 camPos,
            final Vec3 rawForward,
            final boolean isOwnEntity,
            final boolean isFirstPersonLocal,
            final boolean isPreview,
            final double animTimeSec
    ) {
        final long key = (((long) player.getId()) << 1) | (hand == InteractionHand.OFF_HAND ? 1L : 0L);
        final float effectiveDelay = isOwnEntity ? data.cameraDelay() : Math.max(data.cameraDelay(), 0.25f);
        final Vec3 beamForward = delayedLook(key, rawForward, effectiveDelay);

        // Muzzle position ALWAYS uses instantaneous rawForward (never lagged behind camera rotation),
        // so rapid 180-degree flick turns never pull the beam behind the player's own 3D flashlight model.
        final Vec3 upRef = Math.abs(rawForward.y) > 0.96d
                ? new Vec3(0.0d, 0.0d, 1.0d)
                : new Vec3(0.0d, 1.0d, 0.0d);
        Vec3 right = rawForward.cross(upRef);
        right = right.lengthSqr() < 1.0e-6d ? new Vec3(1.0d, 0.0d, 0.0d) : right.normalize();
        final Vec3 up = right.cross(rawForward).normalize();

        final int armSign = (player.getMainArm() == HumanoidArm.RIGHT ? 1 : -1)
                * (hand == InteractionHand.MAIN_HAND ? 1 : -1);

        final Vec3 anchor;
        final Vec3 muzzle;
        if (isFirstPersonLocal) {
            anchor = eye;
            muzzle = eye
                    .add(rawForward.scale(0.62d + data.offsetZ()))
                    .add(right.scale(0.22d * armSign + data.offsetX()))
                    .add(up.scale(-0.14d + data.offsetY()));
        } else {
            // Align muzzle directly with the aimed outstretched arm in 3rd-person / remote players.
            anchor = new Vec3(eye.x, eye.y - 0.22d, eye.z);
            muzzle = anchor
                    .add(rawForward.scale(0.82d + data.offsetZ()))
                    .add(right.scale(0.28d * armSign + data.offsetX()))
                    .add(up.scale(-0.08d + data.offsetY()));
        }

        // Wall-clip pull-back from anchor -> muzzle so pressing against a wall never buries the beam
        Vec3 origin = muzzle;
        final BlockHitResult hit = level.clip(new ClipContext(
                anchor,
                muzzle,
                ClipContext.Block.COLLIDER,
                ClipContext.Fluid.NONE,
                player
        ));
        if (hit.getType() != HitResult.Type.MISS) {
            final Vec3 hitLoc = hit.getLocation();
            final double hitDistSq = anchor.distanceToSqr(hitLoc);
            if (hitDistSq > 0.0025d) {
                if (isFirstPersonLocal) {
                    // Keep at least 0.20 blocks in front of the eye when not pressed flat against a wall
                    final double hitDist = Math.sqrt(hitDistSq);
                    final double safeDist = hitDist > 0.24d
                            ? Math.max(0.20d, hitDist - 0.06d)
                            : hitDist * 0.75d;
                    final double t = Mth.clamp(safeDist / hitDist, 0.0d, 0.95d);
                    origin = new Vec3(
                            Mth.lerp(t, anchor.x, hitLoc.x),
                            Mth.lerp(t, anchor.y, hitLoc.y),
                            Mth.lerp(t, anchor.z, hitLoc.z)
                    );
                } else {
                    origin = new Vec3(
                            Mth.lerp(0.75d, anchor.x, hitLoc.x),
                            Mth.lerp(0.75d, anchor.y, hitLoc.y),
                            Mth.lerp(0.75d, anchor.z, hitLoc.z)
                    );
                }
            } else {
                origin = anchor;
            }
        }
        SCRATCH_POS.set(Mth.floor(origin.x), Mth.floor(origin.y), Mth.floor(origin.z));
        if (level.getBlockState(SCRATCH_POS).isSolidRender(level, SCRATCH_POS)) {
            origin = anchor;
        }

        final int seed = player.getUUID().hashCode() ^ (hand == InteractionHand.OFF_HAND ? 0x517cc1b7 : 0x1a2b3c4d);
        LightAnimation.evaluate(data, animTimeSec, ANIM_OUT, seed);

        final LightAnimation presetEnum = LightAnimation.byName(data.animPreset());
        final boolean presetDrivesColor = presetEnum == LightAnimation.RAINBOW || presetEnum.usesSecondaryColor();
        final boolean isDark = !presetDrivesColor && LightColors.isDark(data.color());
        float effIntensity = data.intensity() * ANIM_OUT.intensityMul;

        // Low-battery electrical stutter during the final 5% of charge
        if (!isPreview && !player.getAbilities().instabuild && !FlashlightItem.isInfiniteCharge(stack)) {
            final int charge = FlashlightItem.getCharge(stack);
            final int maxCharge = FlashlightItem.getMaxCharge(stack);
            final int lowThreshold = Math.max(1, (int) Math.ceil(maxCharge * 0.05d));
            if (charge > 0 && charge <= lowThreshold) {
                effIntensity *= computeLowBatteryFlicker(charge, lowThreshold, animTimeSec, seed);
            }
        }

        if (isDark && Math.max(ANIM_OUT.r, Math.max(ANIM_OUT.g, ANIM_OUT.b)) <= 0.001f && effIntensity > 0.0f) {
            effIntensity = -effIntensity;
        }
        if (Math.abs(effIntensity) <= 0.001f) {
            return;
        }

        final RenderLight out = frame.add();
        if (out == null) {
            return;
        }
        out.x = (float) (origin.x + ANIM_OUT.dx - camPos.x);
        out.y = (float) (origin.y + ANIM_OUT.dy - camPos.y);
        out.z = (float) (origin.z + ANIM_OUT.dz - camPos.z);
        out.setDirectionVector((float) beamForward.x, (float) beamForward.y, (float) beamForward.z);
        out.yaw += (float) Math.toRadians(data.yaw() + ANIM_OUT.dYaw);
        out.pitch += (float) Math.toRadians(data.pitch() + ANIM_OUT.dPitch);
        out.roll = (float) Math.toRadians(data.roll() + ANIM_OUT.dRoll);

        out.setShape(data.shape());
        out.setColorRgb(ANIM_OUT.r, ANIM_OUT.g, ANIM_OUT.b, effIntensity);
        final float radiusMul = Math.max(0.05f, ANIM_OUT.radiusMul);
        out.radius = Math.max(0.05f, data.radius() * radiusMul);
        out.distance = Math.max(0.0f, data.distance());
        out.atmosphere = Math.max(0.0f, data.atmosphere());
        out.luminosity = Math.max(0.0f, data.luminosity());
        out.angle = data.angle();
        out.setStretch(data.stretchX(), data.stretchY(), data.stretchZ());
        out.setPivot(data.pivotX(), data.pivotY(), data.pivotZ());
        out.setSeed(seed);
        out.seeThrough = data.seeThrough();
        out.vanillaGrid = data.vanillaGrid();
        out.unloadWithChunk = data.unloadWithChunk();
        out.ignoreFog = data.ignoreFog();
    }

    private static Vec3 computeLookVec(final float yawDeg, final float pitchDeg) {
        final double yawRad = Math.toRadians(yawDeg);
        final double pitchRad = Math.toRadians(pitchDeg);
        final double cosPitch = Math.cos(pitchRad);
        return new Vec3(
                -Math.sin(yawRad) * cosPitch,
                -Math.sin(pitchRad),
                Math.cos(yawRad) * cosPitch
        );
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
        final LightData parsed = LightData.fromTag(lightTag);
        TAG_CACHE.put(key, new CachedLight(lightTag, parsed));
        return parsed;
    }

    private static Vec3 delayedLook(final long key, final Vec3 look, final float delayTicks) {
        final long now = System.nanoTime();
        final SmoothedLook prev = SMOOTHED_LOOKS.get(key);
        if (delayTicks <= 0.0f || prev == null) {
            SMOOTHED_LOOKS.put(key, new SmoothedLook(look, now));
            if (SMOOTHED_LOOKS.size() > 64) {
                SMOOTHED_LOOKS.entrySet().removeIf(e -> now - e.getValue().nanos() > 2_000_000_000L);
            }
            return look;
        }
        final double elapsedTicks = Math.min(20.0d, (now - prev.nanos()) / 50_000_000.0d);
        final double follow = 1.0d - Math.exp(-elapsedTicks / delayTicks);
        Vec3 next = prev.look().add(look.subtract(prev.look()).scale(follow));
        next = next.lengthSqr() < 1.0e-6d ? look : next.normalize();
        SMOOTHED_LOOKS.put(key, new SmoothedLook(next, now));
        return next;
    }
}
