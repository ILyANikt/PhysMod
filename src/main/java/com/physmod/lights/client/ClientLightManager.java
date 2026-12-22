package com.physmod.lights.client;

import com.physmod.PhysMod;
import com.physmod.lights.model.LightAnchorType;
import com.physmod.lights.model.LightAnimation;
import com.physmod.lights.model.LightColors;
import com.physmod.lights.model.LightData;
import com.physmod.lights.model.LightKeyframes;
import com.physmod.nvg.client.ClientIrSpotlightLights;
import com.physmod.nvg.client.ClientNvgManager;
import com.physmod.physics.VsBridge;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;
import org.joml.Matrix4dc;
import org.joml.Quaterniondc;
import org.joml.Vector3d;
import org.joml.Vector3dc;
import org.valkyrienskies.core.api.ships.ClientShip;
import org.valkyrienskies.core.api.ships.Ship;
import org.valkyrienskies.core.api.ships.properties.ShipTransform;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * Client-side registry of server-synced custom lights, fade-in/fade-out state, target resolution
 * ({@code @self}, {@code tag:*}, UUID, player name), flashlight smoothing, and VS2 {@link ClientShip}
 * render-transform anchoring.
 */
public final class ClientLightManager {

    private static final String SELF_TARGET = "@self";

    private static final class ActiveLight {
        LightData data;
        final int seed;
        float ageTicks;
        boolean removing;
        float removeAgeTicks;
        float removeDurationTicks;

        ActiveLight(final LightData data, final boolean skipFadeIn) {
            this.data = data;
            this.seed = data.id().toLowerCase(Locale.ROOT).hashCode();
            this.ageTicks = skipFadeIn ? Math.max(0.0f, (float) data.fadeIn()) : 0.0f;
        }

        void update(final LightData next) {
            this.data = next;
            if (this.removing) {
                this.removing = false;
                this.removeAgeTicks = 0.0f;
            }
            // Edits / re-syncs keep existing lights visible without replaying fade-in
            this.ageTicks = Math.max(this.ageTicks, Math.max(0.0f, (float) next.fadeIn()));
        }

        void startRemove() {
            if (this.removing) {
                return;
            }
            this.removing = true;
            this.removeAgeTicks = 0.0f;
            this.removeDurationTicks = Math.max(0.0f, (float) data.fadeOut());
        }

        void tick() {
            this.ageTicks += 1.0f;
            if (this.removing) {
                this.removeAgeTicks += 1.0f;
            }
        }

        boolean finishedRemoving() {
            return this.removing && (this.removeDurationTicks <= 0.0f || this.removeAgeTicks >= this.removeDurationTicks);
        }

        float alpha(final float partialTick) {
            final float fadeIn = Math.max(0.0f, (float) data.fadeIn());
            float inFactor = 1.0f;
            if (fadeIn > 0.0f) {
                final float t = Math.max(0.0f, Math.min(1.0f, (ageTicks + partialTick) / fadeIn));
                inFactor = t * t * (3.0f - 2.0f * t);
            }
            if (!removing) {
                return inFactor;
            }
            if (removeDurationTicks <= 0.0f) {
                return 0.0f;
            }
            final float t = Math.max(0.0f, Math.min(1.0f, 1.0f - (removeAgeTicks + partialTick) / removeDurationTicks));
            return inFactor * (t * t * (3.0f - 2.0f * t));
        }
    }

    private record SmoothedLook(Vec3 look, long nanos) {
    }

    private static final class MoveSlide {
        final double fromX, fromY, fromZ;
        final double toX, toY, toZ;
        final String easing;
        final int durationTicks;
        float elapsedTicks;

        MoveSlide(final double fx, final double fy, final double fz,
                  final double tx, final double ty, final double tz,
                  final String easing, final int durationTicks) {
            this.fromX = fx;
            this.fromY = fy;
            this.fromZ = fz;
            this.toX = tx;
            this.toY = ty;
            this.toZ = tz;
            this.easing = easing == null ? "smooth" : easing.toLowerCase(Locale.ROOT);
            this.durationTicks = Math.max(1, durationTicks);
            this.elapsedTicks = 0.0f;
        }

        double progress(final float partialTick) {
            final double raw = Math.max(0.0d, Math.min(1.0d, (this.elapsedTicks + partialTick) / this.durationTicks));
            return switch (this.easing) {
                case "linear" -> raw;
                case "step" -> Math.floor(raw * 8.0d) / 8.0d;
                case "bounce" -> {
                    if (raw < 1.0d / 2.75d) {
                        yield 7.5625d * raw * raw;
                    } else if (raw < 2.0d / 2.75d) {
                        final double t = raw - 1.5d / 2.75d;
                        yield 7.5625d * t * t + 0.75d;
                    } else if (raw < 2.5d / 2.75d) {
                        final double t = raw - 2.25d / 2.75d;
                        yield 7.5625d * t * t + 0.9375d;
                    } else {
                        final double t = raw - 2.625d / 2.75d;
                        yield 7.5625d * t * t + 0.984375d;
                    }
                }
                default -> raw * raw * (3.0d - 2.0d * raw); // smooth
            };
        }
    }

    private static final Map<String, ActiveLight> LIGHTS = new LinkedHashMap<>();
    private static final Map<String, List<UUID>> TAG_TARGETS = new HashMap<>();
    private static final Map<String, SmoothedLook> SMOOTHED_LOOKS = new HashMap<>();
    private static final Map<String, MoveSlide> MOVE_SLIDES = new HashMap<>();
    private static final Vector3d SCRATCH_WORLD = new Vector3d();
    private static final LightAnimation.EvalOut ANIM_OUT = new LightAnimation.EvalOut();
    private static final LightKeyframes.EvalOut KF_OUT = new LightKeyframes.EvalOut();
    /** Lowercase light id whose keyframe playback is paused while editing a specific keyframe in GUI. */
    private static String pausedKeyframeId = "";

    private static long ticks;
    private static Map<UUID, Entity> entitiesByUuid = Map.of();
    private static long entitiesByUuidTick = -1L;

    // Reflective fallback cache for ClientLevel.getShipObjectWorld().getLoadedShips().getById(long)
    // (ABI-safe across both VS 2.3 ClientShipWorldCore and VS 2.4 VsiClientShipWorld).
    private static volatile boolean vsReflectInit;
    @Nullable
    private static volatile Method mGetShipObjectWorld;
    @Nullable
    private static volatile Method mGetLoadedShips;
    @Nullable
    private static volatile Method mGetById;

    private ClientLightManager() {
    }

    private static String key(final String id) {
        return id.toLowerCase(Locale.ROOT);
    }

    // ── Track A S2C entry points ───────────────────────────────────────

    /** Replaces (when {@code clearFirst} is true) or appends a chunk of lights for {@code dimension}. */
    public static void onFullSync(final ResourceLocation dimension, final boolean clearFirst, final List<LightData> lights) {
        final String dimStr = dimension == null ? null : dimension.toString();
        if (clearFirst) {
            final Map<String, ActiveLight> next = new LinkedHashMap<>();
            // Keep lights from other dimensions intact if synced per-dimension
            for (final Map.Entry<String, ActiveLight> entry : LIGHTS.entrySet()) {
                final String existingDim = dimString(entry.getValue().data);
                if (dimStr != null && existingDim != null && !existingDim.equals(dimStr)) {
                    next.put(entry.getKey(), entry.getValue());
                }
            }
            if (lights != null) {
                for (final LightData data : lights) {
                    if (data == null || data.id() == null) {
                        continue;
                    }
                    final String k = key(data.id());
                    final ActiveLight prev = LIGHTS.get(k);
                    if (prev != null && !prev.removing) {
                        prev.update(data);
                        next.put(k, prev);
                    } else {
                        next.put(k, new ActiveLight(data, true));
                    }
                }
            }
            LIGHTS.clear();
            LIGHTS.putAll(next);
            return;
        }
        if (lights != null) {
            for (final LightData data : lights) {
                if (data == null || data.id() == null) {
                    continue;
                }
                final String k = key(data.id());
                final ActiveLight prev = LIGHTS.get(k);
                if (prev != null && !prev.removing) {
                    prev.update(data);
                } else {
                    LIGHTS.put(k, new ActiveLight(data, true));
                }
            }
        }
    }

    /** Inserts or updates a single light from the server. */
    public static void onUpsert(final LightData light) {
        if (light == null || light.id() == null) {
            return;
        }
        final String k = key(light.id());
        final ActiveLight existing = LIGHTS.get(k);
        if (existing != null) {
            existing.update(light);
        } else {
            LIGHTS.put(k, new ActiveLight(light, false));
        }
    }

    /** Removes a light by id (with fade-out), or all lights if {@code id} is empty. */
    public static void onRemove(final String id) {
        if (id == null || id.isEmpty()) {
            pausedKeyframeId = "";
            for (final ActiveLight active : LIGHTS.values()) {
                active.startRemove();
            }
            return;
        }
        final String k = key(id);
        if (k.equals(pausedKeyframeId)) {
            pausedKeyframeId = "";
        }
        final ActiveLight active = LIGHTS.get(k);
        if (active != null) {
            active.startRemove();
        }
    }

    /** Updates server-resolved entity UUIDs for {@code tag:<name>} follow/flashlight targets. */
    public static void onTagTargets(final Map<String, List<UUID>> targets) {
        TAG_TARGETS.clear();
        if (targets == null) {
            return;
        }
        for (final Map.Entry<String, List<UUID>> entry : targets.entrySet()) {
            if (entry.getKey() != null && entry.getValue() != null) {
                TAG_TARGETS.put(entry.getKey().toLowerCase(Locale.ROOT), List.copyOf(entry.getValue()));
            }
        }
    }

    /** Starts a smooth interpolated slide for a light (triggered by {@code /fm light move ... <easing> <ticks>}). */
    public static void onMoveSlide(
            final String id,
            final double fromX, final double fromY, final double fromZ,
            final double toX, final double toY, final double toZ,
            final String easing,
            final int durationTicks
    ) {
        if (id == null || id.isBlank()) {
            return;
        }
        MOVE_SLIDES.put(key(id), new MoveSlide(fromX, fromY, fromZ, toX, toY, toZ, easing, durationTicks));
    }

    // ── Lifecycle ──────────────────────────────────────────────────────

    public static void tick() {
        ticks++;
        if (!MOVE_SLIDES.isEmpty()) {
            final Iterator<Map.Entry<String, MoveSlide>> slideIt = MOVE_SLIDES.entrySet().iterator();
            while (slideIt.hasNext()) {
                final MoveSlide slide = slideIt.next().getValue();
                slide.elapsedTicks += 1.0f;
                if (slide.elapsedTicks >= slide.durationTicks) {
                    slideIt.remove();
                }
            }
        }
        if (LIGHTS.isEmpty()) {
            return;
        }
        final Iterator<ActiveLight> it = LIGHTS.values().iterator();
        while (it.hasNext()) {
            final ActiveLight active = it.next();
            active.tick();
            if (active.finishedRemoving()) {
                it.remove();
            }
        }
    }

    public static void clear() {
        LIGHTS.clear();
        TAG_TARGETS.clear();
        SMOOTHED_LOOKS.clear();
        MOVE_SLIDES.clear();
        pausedKeyframeId = "";
        entitiesByUuid = Map.of();
        entitiesByUuidTick = -1L;
        ClientFlashlightLights.clear();
        ClientIrSpotlightLights.clear();
    }

    /** Pauses keyframe timeline playback for one light while the editor is editing a specific keyframe. */
    public static void setPausedKeyframeLight(@Nullable final String id) {
        pausedKeyframeId = (id == null || id.isBlank()) ? "" : key(id);
    }

    private static boolean shouldEvalKeyframes(final LightData data) {
        return data.keyframes() != null && !data.keyframes().isEmpty()
                && (pausedKeyframeId.isEmpty() || !data.id().equalsIgnoreCase(pausedKeyframeId));
    }

    public static boolean hasEnabledLightInCurrentDim() {
        if (com.physmod.chemlight.client.ClientChemlightLights.hasActiveChemlight()
                || ClientFlashlightLights.hasActiveFlashlight()
                || ClientIrSpotlightLights.hasActiveIrSpotlight()
                || com.physmod.flare.client.ClientFlareLights.hasActiveFlare()) {
            return true;
        }
        if (LIGHTS.isEmpty()) {
            return false;
        }
        final boolean irActive = ClientNvgManager.isIrVisionActive();
        final ClientLevel level = Minecraft.getInstance().level;
        final String currentDim = level == null ? null : level.dimension().location().toString();
        for (final ActiveLight active : LIGHTS.values()) {
            if (!active.data.enabled() || active.finishedRemoving()) {
                continue;
            }
            if (active.data.infrared() && !irActive) {
                continue;
            }
            final String dim = dimString(active.data);
            if (currentDim == null || dim == null || dim.equals(currentDim)) {
                return true;
            }
        }
        return false;
    }

    public static int activeCount() {
        return LIGHTS.size();
    }

    public static Collection<LightData> activeLights() {
        final List<LightData> list = new ArrayList<>(LIGHTS.size());
        for (final ActiveLight active : LIGHTS.values()) {
            if (!active.removing) {
                list.add(active.data);
            }
        }
        return list;
    }

    /** Returns all active (non-removing) lights belonging to the current client dimension. */
    public static List<LightData> allLights() {
        final ClientLevel level = Minecraft.getInstance().level;
        final String currentDim = level == null ? null : level.dimension().location().toString();
        final List<LightData> list = new ArrayList<>(LIGHTS.size());
        for (final ActiveLight active : LIGHTS.values()) {
            if (active.removing) {
                continue;
            }
            final String dim = dimString(active.data);
            if (currentDim == null || dim == null || dim.equals(currentDim)) {
                list.add(active.data);
            }
        }
        return list;
    }

    @Nullable
    public static LightData getLight(@Nullable final String id) {
        if (id == null || id.isBlank()) {
            return null;
        }
        final ActiveLight active = LIGHTS.get(key(id));
        return (active == null || active.removing) ? null : active.data;
    }

    /** Public ABI-safe lookup of a VS2 {@link ClientShip} for GUI / 3D Gizmo helpers. */
    @Nullable
    public static ClientShip findClientShip(
            final ClientLevel level,
            final long shipId,
            final double localX,
            final double localY,
            final double localZ
    ) {
        return resolveClientShip(level, shipId, localX, localY, localZ);
    }

    /** Resolves the current render world position of a light (STATIC, VS_SHIP, FOLLOW, FLASHLIGHT). */
    public static Vec3 resolveWorldPos(final ClientLevel level, final LightData data) {
        return resolveWorldPos(level, data, Minecraft.getInstance().getFrameTime());
    }

    /** Resolves the smoothly interpolated render world position of a light at {@code partialTick}. */
    public static Vec3 resolveWorldPos(final ClientLevel level, final LightData data, final float partialTick) {
        final MoveSlide slide = MOVE_SLIDES.get(key(data.id()));
        final double lx;
        final double ly;
        final double lz;
        if (slide != null) {
            final double p = slide.progress(partialTick);
            lx = slide.fromX + (slide.toX - slide.fromX) * p;
            ly = slide.fromY + (slide.toY - slide.fromY) * p;
            lz = slide.fromZ + (slide.toZ - slide.fromZ) * p;
        } else if (shouldEvalKeyframes(data)) {
            final double worldTicks = level.getGameTime() + (double) partialTick;
            LightKeyframes.evaluate(data, worldTicks, worldTicks / 20.0d, KF_OUT);
            lx = KF_OUT.x;
            ly = KF_OUT.y;
            lz = KF_OUT.z;
        } else {
            lx = data.x();
            ly = data.y();
            lz = data.z();
        }
        if (data.anchorType() == LightAnchorType.VS_SHIP && data.shipId() >= 0L) {
            final ClientShip ship = resolveClientShip(level, data.shipId(), lx, ly, lz);
            if (ship != null) {
                final Vector3d out = new Vector3d();
                ship.getRenderTransform().getShipToWorld().transformPosition(lx, ly, lz, out);
                if (out.isFinite()) {
                    return new Vec3(out.x, out.y, out.z);
                }
            }
            return new Vec3(lx, ly, lz);
        }
        if (data.anchorType() == LightAnchorType.FOLLOW || data.anchorType() == LightAnchorType.FLASHLIGHT) {
            final Minecraft mc = Minecraft.getInstance();
            final List<Entity> targets = resolveTargets(mc, level, data.target(), data.anchorType() == LightAnchorType.FLASHLIGHT);
            if (!targets.isEmpty()) {
                final Entity e = targets.get(0);
                final Vec3 base = data.anchorType() == LightAnchorType.FLASHLIGHT
                        ? e.getEyePosition(partialTick)
                        : e.getPosition(partialTick);
                return base.add(data.offsetX(), data.offsetY(), data.offsetZ());
            }
        }
        return new Vec3(lx, ly, lz);
    }

    // ── Frame collection ───────────────────────────────────────────────

    static void collect(final LightFrame frame, final Camera camera, final float partialTick, final double timeSec) {
        final Minecraft mc = Minecraft.getInstance();
        final ClientLevel level = mc.level;
        if (level == null) {
            return;
        }
        final String currentDim = level.dimension().location().toString();
        final Vec3 camPos = camera.getPosition();
        // Synchronized world clock so all players observe the exact same animation & keyframe phase.
        final double worldTicks = level.getGameTime() + (double) partialTick;
        final double animTimeSec = worldTicks / 20.0d;
        final boolean irActive = ClientNvgManager.isIrVisionActive();

        for (final ActiveLight active : LIGHTS.values()) {
            final LightData data = active.data;
            if (!data.enabled()) {
                continue;
            }
            if (data.infrared() && !irActive) {
                continue;
            }
            final String lightDim = dimString(data);
            if (lightDim != null && !lightDim.equals(currentDim)) {
                continue;
            }
            final float alpha = active.alpha(partialTick);
            if (alpha <= 0.001f) {
                continue;
            }

            // Evaluate keyframe timeline first (if active & not paused for editing), then layer preset animation
            final LightKeyframes.EvalOut kf;
            if (shouldEvalKeyframes(data)) {
                LightKeyframes.evaluate(data, worldTicks, animTimeSec, KF_OUT);
                kf = KF_OUT.active ? KF_OUT : null;
            } else {
                kf = null;
            }

            LightAnimation.evaluate(data, animTimeSec, ANIM_OUT, active.seed);
            final LightAnimation presetEnum = LightAnimation.byName(data.animPreset());
            final boolean presetDrivesColor = presetEnum == LightAnimation.RAINBOW || presetEnum.usesSecondaryColor();
            final float red = (kf != null && !presetDrivesColor) ? kf.r : ANIM_OUT.r;
            final float green = (kf != null && !presetDrivesColor) ? kf.g : ANIM_OUT.g;
            final float blue = (kf != null && !presetDrivesColor) ? kf.b : ANIM_OUT.b;
            final boolean isDark = (kf != null && !presetDrivesColor) ? kf.darkColor : LightColors.isDark(data.color());
            final float baseIntensity = kf != null ? kf.intensity : data.intensity();
            float effIntensity = baseIntensity * alpha * ANIM_OUT.intensityMul;
            if (isDark && Math.max(red, Math.max(green, blue)) <= 0.001f && effIntensity > 0.0f) {
                effIntensity = -effIntensity;
            }
            if (Math.abs(effIntensity) <= 0.001f) {
                continue;
            }
            final float radiusMul = Math.max(0.05f, ANIM_OUT.radiusMul);

            final LightAnchorType anchor = data.anchorType();
            if (anchor == null || anchor == LightAnchorType.STATIC) {
                emitStatic(frame, active, data, kf, partialTick, camPos, red, green, blue, effIntensity, alpha, radiusMul, ANIM_OUT);
            } else if (anchor == LightAnchorType.VS_SHIP) {
                emitVsShip(frame, level, active, data, kf, partialTick, camPos, red, green, blue, effIntensity, alpha, radiusMul, ANIM_OUT);
            } else if (anchor == LightAnchorType.FLASHLIGHT) {
                emitFlashlight(frame, mc, level, camera, partialTick, active, data, kf, camPos, red, green, blue, effIntensity, alpha, radiusMul, ANIM_OUT);
            } else if (anchor == LightAnchorType.FOLLOW) {
                emitFollow(frame, mc, level, partialTick, active, data, kf, camPos, red, green, blue, effIntensity, alpha, radiusMul, ANIM_OUT);
            }
        }
        com.physmod.chemlight.client.ClientChemlightLights.collect(frame, camera, partialTick);
        ClientFlashlightLights.collect(frame, camera, partialTick, animTimeSec);
        com.physmod.flare.client.ClientFlareLights.collect(frame, camera, partialTick);
        ClientIrSpotlightLights.collect(frame, camera, partialTick);
    }

    private static void emitStatic(
            final LightFrame frame,
            final ActiveLight active,
            final LightData data,
            @Nullable final LightKeyframes.EvalOut kf,
            final float partialTick,
            final Vec3 camPos,
            final float r, final float g, final float b,
            final float effIntensity, final float alpha,
            final float radiusMul,
            final LightAnimation.EvalOut anim
    ) {
        final MoveSlide slide = MOVE_SLIDES.get(key(data.id()));
        final double sx;
        final double sy;
        final double sz;
        if (slide != null) {
            final double p = slide.progress(partialTick);
            sx = slide.fromX + (slide.toX - slide.fromX) * p;
            sy = slide.fromY + (slide.toY - slide.fromY) * p;
            sz = slide.fromZ + (slide.toZ - slide.fromZ) * p;
        } else if (kf != null) {
            sx = kf.x;
            sy = kf.y;
            sz = kf.z;
        } else {
            sx = data.x();
            sy = data.y();
            sz = data.z();
        }
        final float baseYaw = kf != null ? kf.yaw : data.yaw();
        final float basePitch = kf != null ? kf.pitch : data.pitch();
        final float baseRoll = kf != null ? kf.roll : data.roll();
        final RenderLight out = frame.add();
        out.x = (float) (sx + anim.dx - camPos.x);
        out.y = (float) (sy + anim.dy - camPos.y);
        out.z = (float) (sz + anim.dz - camPos.z);
        out.setDirectionDegrees(baseYaw + anim.dYaw, basePitch + anim.dPitch, baseRoll + anim.dRoll);
        applyCommon(out, active, data, kf, r, g, b, effIntensity, alpha, 1.0f, radiusMul);
    }

    private static void emitFollow(
            final LightFrame frame,
            final Minecraft mc,
            final ClientLevel level,
            final float partialTick,
            final ActiveLight active,
            final LightData data,
            @Nullable final LightKeyframes.EvalOut kf,
            final Vec3 camPos,
            final float r, final float g, final float b,
            final float effIntensity, final float alpha,
            final float radiusMul,
            final LightAnimation.EvalOut anim
    ) {
        final List<Entity> entities = resolveTargets(mc, level, data.target(), false);
        final boolean firstPerson = mc.options.getCameraType().isFirstPerson();
        final Entity camEntity = mc.getCameraEntity();
        final float baseYaw = kf != null ? kf.yaw : data.yaw();
        final float basePitch = kf != null ? kf.pitch : data.pitch();
        final float baseRoll = kf != null ? kf.roll : data.roll();
        for (final Entity entity : entities) {
            if (!data.visibleFirstPerson() && firstPerson && entity == camEntity) {
                continue;
            }
            final Vec3 pos = entity.getPosition(partialTick);
            final RenderLight out = frame.add();
            out.x = (float) (pos.x + data.offsetX() + anim.dx - camPos.x);
            out.y = (float) (pos.y + data.offsetY() + anim.dy - camPos.y);
            out.z = (float) (pos.z + data.offsetZ() + anim.dz - camPos.z);
            out.setDirectionDegrees(baseYaw + anim.dYaw, basePitch + anim.dPitch, baseRoll + anim.dRoll);
            applyCommon(out, active, data, kf, r, g, b, effIntensity, alpha, 1.0f, radiusMul);
        }
    }

    private static void emitFlashlight(
            final LightFrame frame,
            final Minecraft mc,
            final ClientLevel level,
            final Camera camera,
            final float partialTick,
            final ActiveLight active,
            final LightData data,
            @Nullable final LightKeyframes.EvalOut kf,
            final Vec3 camPos,
            final float r, final float g, final float b,
            final float effIntensity, final float alpha,
            final float radiusMul,
            final LightAnimation.EvalOut anim
    ) {
        final List<Entity> entities = resolveTargets(mc, level, data.target(), true);
        final boolean firstPerson = mc.options.getCameraType().isFirstPerson();
        final Entity camEntity = mc.getCameraEntity();
        final float delay = data.cameraDelay();
        final float baseYaw = kf != null ? kf.yaw : data.yaw();
        final float basePitch = kf != null ? kf.pitch : data.pitch();
        final float baseRoll = kf != null ? kf.roll : data.roll();
        for (final Entity entity : entities) {
            final boolean ownView = entity == camEntity;
            if (!data.visibleFirstPerson() && firstPerson && ownView) {
                continue;
            }
            final Vec3 eye = (firstPerson && entity == camera.getEntity())
                    ? camPos
                    : entity.getEyePosition(partialTick);
            final Vec3 rawLook = entity.getViewVector(partialTick);
            // Smooth interpolated look-delay for ALL players & entities (eliminates jerky remote 20Hz head updates too!)
            final float effectiveDelay = ownView ? delay : Math.max(delay, 0.45f);
            final Vec3 look = delayedLook(data.id() + '|' + entity.getId(), rawLook, effectiveDelay);
            final Vec3 upRef = Math.abs(look.y) > 0.96d ? new Vec3(0.0d, 0.0d, 1.0d) : new Vec3(0.0d, 1.0d, 0.0d);
            Vec3 right = look.cross(upRef);
            right = right.lengthSqr() < 1.0e-6d ? new Vec3(1.0d, 0.0d, 0.0d) : right.normalize();
            final Vec3 up = right.cross(look).normalize();
            final Vec3 origin = eye
                    .add(right.scale(data.offsetX()))
                    .add(up.scale(data.offsetY()))
                    .add(look.scale(0.10d + data.offsetZ()))
                    .add(anim.dx, anim.dy, anim.dz);

            final RenderLight out = frame.add();
            out.x = (float) (origin.x - camPos.x);
            out.y = (float) (origin.y - camPos.y);
            out.z = (float) (origin.z - camPos.z);
            out.setDirectionVector((float) look.x, (float) look.y, (float) look.z);
            out.yaw += (float) Math.toRadians(baseYaw + anim.dYaw);
            out.pitch += (float) Math.toRadians(basePitch + anim.dPitch);
            out.roll = (float) Math.toRadians(baseRoll + anim.dRoll);
            applyCommon(out, active, data, kf, r, g, b, effIntensity, alpha, 1.0f, radiusMul);
        }
    }

    private static void emitVsShip(
            final LightFrame frame,
            final ClientLevel level,
            final ActiveLight active,
            final LightData data,
            @Nullable final LightKeyframes.EvalOut kf,
            final float partialTick,
            final Vec3 camPos,
            final float r, final float g, final float b,
            final float effIntensity, final float alpha,
            final float radiusMul,
            final LightAnimation.EvalOut anim
    ) {
        final MoveSlide slide = MOVE_SLIDES.get(key(data.id()));
        final double baseX;
        final double baseY;
        final double baseZ;
        if (slide != null) {
            final double p = slide.progress(partialTick);
            baseX = slide.fromX + (slide.toX - slide.fromX) * p;
            baseY = slide.fromY + (slide.toY - slide.fromY) * p;
            baseZ = slide.fromZ + (slide.toZ - slide.fromZ) * p;
        } else if (kf != null) {
            baseX = kf.x;
            baseY = kf.y;
            baseZ = kf.z;
        } else {
            baseX = data.x();
            baseY = data.y();
            baseZ = data.z();
        }
        final long shipId = data.shipId();
        final ClientShip clientShip = resolveClientShip(level, shipId, baseX, baseY, baseZ);
        if (clientShip == null) {
            return;
        }
        final ShipTransform renderTransform = clientShip.getRenderTransform();
        final Matrix4dc shipToWorld = renderTransform.getShipToWorld();
        final Matrix4dc worldToShip = renderTransform.getWorldToShip();
        final Quaterniondc shipRot = renderTransform.getShipToWorldRotation();
        final Vector3dc scaleVec = renderTransform.getShipToWorldScaling();

        // Apply animation offset & rotation in ship-local space BEFORE shipToWorld so the animation
        // rotates and translates seamlessly with the moving ship!
        final double localX = baseX + anim.dx;
        final double localY = baseY + anim.dy;
        final double localZ = baseZ + anim.dz;

        shipToWorld.transformPosition(localX, localY, localZ, SCRATCH_WORLD);
        if (!SCRATCH_WORLD.isFinite()) {
            return;
        }
        float shipScale = (float) ((Math.abs(scaleVec.x()) + Math.abs(scaleVec.y()) + Math.abs(scaleVec.z())) / 3.0d);
        if (!Float.isFinite(shipScale) || shipScale < 0.05f || shipScale > 16.0f) {
            shipScale = 1.0f;
        }

        final float baseYaw = kf != null ? kf.yaw : data.yaw();
        final float basePitch = kf != null ? kf.pitch : data.pitch();
        final float baseRoll = kf != null ? kf.roll : data.roll();
        final RenderLight out = frame.add();
        out.x = (float) (SCRATCH_WORLD.x - camPos.x);
        out.y = (float) (SCRATCH_WORLD.y - camPos.y);
        out.z = (float) (SCRATCH_WORLD.z - camPos.z);
        out.setShipAnchor(
                shipId,
                localX, localY, localZ,
                baseYaw + anim.dYaw, basePitch + anim.dPitch, baseRoll + anim.dRoll,
                shipRot,
                worldToShip
        );
        applyCommon(out, active, data, kf, r, g, b, effIntensity, alpha, shipScale, radiusMul);
    }

    private static void applyCommon(
            final RenderLight out,
            final ActiveLight active,
            final LightData data,
            @Nullable final LightKeyframes.EvalOut kf,
            final float r, final float g, final float b,
            final float effIntensity,
            final float alpha,
            final float scaleMultiplier,
            final float radiusMul
    ) {
        out.setShape(data.shape());
        out.setColorRgb(r, g, b, effIntensity);
        final float baseRad = kf != null ? kf.radius : data.radius();
        final float baseDist = kf != null ? kf.distance : data.distance();
        final float baseAtmo = kf != null ? kf.atmosphere : data.atmosphere();
        final float baseLum = kf != null ? kf.luminosity : data.luminosity();
        out.radius = Math.max(0.05f, baseRad * radiusMul) * scaleMultiplier;
        out.distance = Math.max(0.0f, baseDist) * scaleMultiplier;
        // Keep full volumetric atmosphere & hot luminosity core even when vanillaGrid is ON;
        // vanillaGrid now quantizes surface light evaluation onto the MC voxel grid in surface.fsh.
        out.atmosphere = Math.max(0.0f, baseAtmo) * alpha;
        out.luminosity = Math.max(0.0f, baseLum) * alpha;
        out.angle = kf != null ? kf.angle : data.angle();
        if (kf != null) {
            out.setStretch(kf.stretchX, kf.stretchY, kf.stretchZ);
        } else {
            out.setStretch(data.stretchX(), data.stretchY(), data.stretchZ());
        }
        out.setPivot(data.pivotX(), data.pivotY(), data.pivotZ());
        out.setSeed(active.seed);
        out.seeThrough = data.seeThrough();
        out.vanillaGrid = data.vanillaGrid();
        out.unloadWithChunk = data.unloadWithChunk();
        out.ignoreFog = data.ignoreFog();
    }

    /** Returns a human-readable status string for a {@code FOLLOW}/{@code FLASHLIGHT} target (editor helper). */
    public static String describeTargetStatus(final ClientLevel level, final String rawTarget, final boolean defaultToSelf) {
        final Minecraft mc = Minecraft.getInstance();
        final List<Entity> found = resolveTargets(mc, level, rawTarget, defaultToSelf);
        if (found.isEmpty()) {
            return "Not found nearby";
        }
        final Entity first = found.get(0);
        if (first == mc.player) {
            return found.size() > 1 ? ("On you (+" + (found.size() - 1) + ")") : "On you";
        }
        if (first instanceof Player p) {
            return "On player " + p.getGameProfile().getName();
        }
        if (found.size() > 1) {
            return "On " + found.size() + " entities";
        }
        return "On " + first.getName().getString();
    }

    /** Resolves the live world-space pointing direction (+Y local axis) of a light for 3D markers & gizmos. */
    public static Vec3 resolveWorldDirection(final ClientLevel level, final LightData data, final float partialTick) {
        if (data.anchorType() == LightAnchorType.FLASHLIGHT) {
            final Minecraft mc = Minecraft.getInstance();
            final List<Entity> targets = resolveTargets(mc, level, data.target(), true);
            if (!targets.isEmpty()) {
                return targets.get(0).getViewVector(partialTick).normalize();
            }
        }
        final float effYaw;
        final float effPitch;
        final double effX;
        final double effY;
        final double effZ;
        if (shouldEvalKeyframes(data)) {
            final double worldTicks = level.getGameTime() + (double) partialTick;
            LightKeyframes.evaluate(data, worldTicks, worldTicks / 20.0d, KF_OUT);
            effYaw = KF_OUT.yaw;
            effPitch = KF_OUT.pitch;
            effX = KF_OUT.x;
            effY = KF_OUT.y;
            effZ = KF_OUT.z;
        } else {
            effYaw = data.yaw();
            effPitch = data.pitch();
            effX = data.x();
            effY = data.y();
            effZ = data.z();
        }
        final double yawRad = Math.toRadians(effYaw);
        final double pitchRad = Math.toRadians(effPitch);
        final double tilt = pitchRad + Math.PI * 0.5d;
        final double ct = Math.cos(tilt);
        final double st = Math.sin(tilt);
        final double cy = Math.cos(yawRad);
        final double sy = Math.sin(yawRad);
        double dx = -st * sy;
        double dy = ct;
        double dz = st * cy;
        if (data.anchorType() == LightAnchorType.VS_SHIP && data.shipId() >= 0L) {
            final ClientShip ship = resolveClientShip(level, data.shipId(), effX, effY, effZ);
            if (ship != null) {
                final Quaterniondc q = ship.getRenderTransform().getShipToWorldRotation();
                final Vector3d v = new Vector3d(dx, dy, dz);
                q.transform(v);
                if (v.isFinite() && v.lengthSquared() > 1.0e-8d) {
                    v.normalize();
                    return new Vec3(v.x, v.y, v.z);
                }
            }
        }
        final double len = Math.sqrt(dx * dx + dy * dy + dz * dz);
        return len > 1.0e-6d ? new Vec3(dx / len, dy / len, dz / len) : new Vec3(0.0, -1.0, 0.0);
    }

    // ── Target resolution ──────────────────────────────────────────────

    private static List<Entity> resolveTargets(
            final Minecraft mc,
            final ClientLevel level,
            @Nullable final String rawTarget,
            final boolean defaultToSelf
    ) {
        final String target = rawTarget == null ? "" : rawTarget.trim();
        if (target.isEmpty()) {
            if (!defaultToSelf) {
                return List.of();
            }
            final Entity self = mc.getCameraEntity() != null ? mc.getCameraEntity() : mc.player;
            return self == null ? List.of() : List.of(self);
        }
        if (target.equalsIgnoreCase(SELF_TARGET) || target.equalsIgnoreCase("@s")) {
            final Entity self = mc.getCameraEntity() != null ? mc.getCameraEntity() : mc.player;
            return self == null ? List.of() : List.of(self);
        }
        if (target.regionMatches(true, 0, "tag:", 0, 4)) {
            final String tagName = target.substring(4).toLowerCase(Locale.ROOT);
            final List<UUID> uuids = TAG_TARGETS.get(tagName);
            if (uuids == null || uuids.isEmpty()) {
                return List.of();
            }
            final List<Entity> result = new ArrayList<>(uuids.size());
            for (final UUID uuid : uuids) {
                final Entity entity = entityByUuid(level, uuid);
                if (entity != null) {
                    result.add(entity);
                }
            }
            return result;
        }
        try {
            final Entity byUuid = entityByUuid(level, UUID.fromString(target));
            return byUuid == null ? List.of() : List.of(byUuid);
        } catch (final IllegalArgumentException ignored) {
            for (final Player player : level.players()) {
                if (player.getGameProfile().getName().equalsIgnoreCase(target)) {
                    return List.of(player);
                }
            }
            return List.of();
        }
    }

    @Nullable
    private static Entity entityByUuid(final ClientLevel level, final UUID uuid) {
        if (entitiesByUuidTick != ticks) {
            entitiesByUuidTick = ticks;
            final Map<UUID, Entity> map = new HashMap<>();
            for (final Entity entity : level.entitiesForRendering()) {
                map.put(entity.getUUID(), entity);
            }
            entitiesByUuid = map;
        }
        return entitiesByUuid.get(uuid);
    }

    private static Vec3 delayedLook(final String key, final Vec3 look, final float delayTicks) {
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

    // ── VS2 ClientShip lookup (ABI-safe on VS 2.3 and 2.4) ─────────────

    @Nullable
    private static ClientShip resolveClientShip(
            final ClientLevel level,
            final long shipId,
            final double localX,
            final double localY,
            final double localZ
    ) {
        if (shipId < 0L) {
            return null;
        }
        // Fast path: getShipManagingPos has an identical JVM descriptor in VS 2.3 and 2.4.
        final Ship atPos = VsBridge.getShipAt(level, BlockPos.containing(localX, localY, localZ)).orElse(null);
        if (atPos instanceof ClientShip clientShip && clientShip.getId() == shipId) {
            return clientShip;
        }
        // Fallback for lights offset slightly outside the ship's chunk claim:
        // Reflective lookup on ClientLevel.getShipObjectWorld().getLoadedShips().getById(long).
        return lookupClientShipById(level, shipId);
    }

    @Nullable
    private static ClientShip lookupClientShipById(final ClientLevel level, final long shipId) {
        try {
            if (mGetShipObjectWorld == null && !vsReflectInit) {
                synchronized (ClientLightManager.class) {
                    if (mGetShipObjectWorld == null && !vsReflectInit) {
                        final var m = level.getClass().getMethod("getShipObjectWorld");
                        m.setAccessible(true);
                        mGetShipObjectWorld = m;
                    }
                }
            }
            if (mGetShipObjectWorld == null) {
                return null;
            }
            final Object shipWorld = mGetShipObjectWorld.invoke(level);
            if (shipWorld == null) {
                return null; // W5: do NOT latch vsReflectInit=true while world is momentarily null
            }
            if (mGetLoadedShips == null) {
                synchronized (ClientLightManager.class) {
                    if (mGetLoadedShips == null) {
                        final var m = shipWorld.getClass().getMethod("getLoadedShips");
                        m.setAccessible(true);
                        mGetLoadedShips = m;
                    }
                }
            }
            final Object loadedShips = mGetLoadedShips.invoke(shipWorld);
            if (loadedShips instanceof org.valkyrienskies.core.api.ships.QueryableShipData<?> queryable) {
                final Object ship = queryable.getById(shipId);
                return ship instanceof ClientShip cs ? cs : null;
            }
            if (loadedShips == null) {
                return null;
            }
            if (mGetById == null) {
                synchronized (ClientLightManager.class) {
                    if (mGetById == null) {
                        final var m = loadedShips.getClass().getMethod("getById", long.class);
                        m.setAccessible(true);
                        mGetById = m;
                    }
                }
            }
            final Object ship = mGetById.invoke(loadedShips, shipId);
            return ship instanceof ClientShip cs ? cs : null;
        } catch (final Throwable t) {
            if (!vsReflectInit) {
                vsReflectInit = true;
                PhysMod.LOGGER.warn("FrontMine Lights: VS2 reflective ClientShip lookup unavailable", t);
            }
            return null;
        }
    }

    @Nullable
    private static String dimString(final LightData data) {
        final Object dim = data.dimension();
        return dim == null ? null : dim.toString();
    }
}
