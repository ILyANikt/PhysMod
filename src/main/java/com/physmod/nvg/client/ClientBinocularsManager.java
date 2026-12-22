package com.physmod.nvg.client;

import com.physmod.PhysMod;
import com.physmod.nvg.BinocularsItem;
import com.physmod.nvg.network.C2SBinocularsLaserPacket;
import com.physmod.nvg.network.C2SBinocularsViewPacket;
import com.physmod.nvg.network.NvgNetwork;
import com.physmod.registry.ModSounds;
import net.minecraft.client.CameraType;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.PauseScreen;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.util.Mth;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.client.event.ClientPlayerNetworkEvent;
import net.minecraftforge.client.event.InputEvent;
import net.minecraftforge.client.event.ScreenEvent;
import net.minecraftforge.event.GameShuttingDownEvent;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.event.level.LevelEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;
import org.jetbrains.annotations.Nullable;
import org.lwjgl.glfw.GLFW;

import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Central client-side state manager for Modern Digital Military Tactical Binoculars
 * ({@link BinocularsItem}):
 * <ul>
 *   <li>2x–20x smooth scroll-stepped optical magnification ({@code 2x, 4x, 8x, 12x, 16x, 20x}).</li>
 *   <li>3 optical channels cycled with {@code V}: Day ({@link #MODE_DAY}), Digital NVG P45
 *       ({@link #MODE_NVG_P45}), and FLIR Thermal ({@link #MODE_THERMAL}).</li>
 *   <li>512-block combined Block + LivingEntity IR Laser Rangefinder controlled by holding LMB or
 *       toggling {@code L}, replicated to the server via {@link C2SBinocularsLaserPacket} so
 *       teammates &amp; observers wearing NVG/IR optics see the beam and target dot.</li>
 *   <li>Zoom-proportional mouse sensitivity scaling with guaranteed restoration on exit, screen
 *       open, logout, dimension change, or shutdown.</li>
 * </ul>
 */
@Mod.EventBusSubscriber(modid = PhysMod.MOD_ID, value = Dist.CLIENT, bus = Mod.EventBusSubscriber.Bus.FORGE)
public final class ClientBinocularsManager {

    public static final int MODE_DAY = 0;
    public static final int MODE_NVG_P45 = 1;
    public static final int MODE_THERMAL = 2;

    public static final double LASER_MAX_RANGE = 512.0d;

    private static final float[] ZOOM_STEPS = {2.0f, 4.0f, 8.0f, 12.0f, 16.0f, 20.0f};
    private static final int LASER_SYNC_INTERVAL_TICKS = 3;
    private static final long REMOTE_LASER_EXPIRE_TICKS = 40L;
    private static final long TOGGLE_DEBOUNCE_TICKS = 5L;

    /** Tracked active remote player laser state received via {@code S2CBinocularsLaserPacket}. */
    public static final class RemoteLaserState {
        public final int playerEntityId;
        public double hitX;
        public double hitY;
        public double hitZ;
        public boolean hasHit;
        public long lastUpdateTick;

        RemoteLaserState(
                final int playerEntityId,
                final double hitX,
                final double hitY,
                final double hitZ,
                final boolean hasHit,
                final long lastUpdateTick
        ) {
            this.playerEntityId = playerEntityId;
            this.hitX = hitX;
            this.hitY = hitY;
            this.hitZ = hitZ;
            this.hasHit = hasHit;
            this.lastUpdateTick = lastUpdateTick;
        }
    }

    private static final Map<Integer, RemoteLaserState> REMOTE_LASERS = new HashMap<>();

    /**
     * Remote players currently glassing, received via {@code S2CBinocularsViewPacket}. Drives the
     * remote two-handed pose independently of {@code isUsingItem()} (which may linger server-side
     * after a non-RMB exit while RMB is still held). Cleared on logout / level unload.
     */
    private static final Set<Integer> REMOTE_VIEW = new HashSet<>();

    private static boolean active = false;
    private static int mode = MODE_DAY;
    private static int zoomIndex = 0;
    private static float zoom = ZOOM_STEPS[0];
    private static float prevZoom = ZOOM_STEPS[0];
    private static float targetZoom = ZOOM_STEPS[0];

    @Nullable
    private static InteractionHand activeHand = null;
    @Nullable
    private static ResourceLocation activeDimension = null;
    @Nullable
    private static CameraType savedCameraType = null;
    @Nullable
    private static Double savedSensitivity = null;
    private static long lastToggleTick = -100L;
    /** Game time of the current hold-to-use entry; guards the tick-based Use-release exit check. */
    private static long entryTick = -100L;

    // Local IR Laser Rangefinder state
    private static boolean laserLatched = false;
    private static boolean laserHeld = false;
    /**
     * M-1 (v0.1.43 audit): after a non-RMB exit (ESC / screen / optics) while RMB is still physically
     * held, vanilla held-repeat must NOT instantly re-enter the view. Suppress re-entry until the Use
     * key is physically released and pressed again. The using-item itself stays synced with the
     * server; the remote pose clears via the {@code C2SBinocularsViewPacket(false)} broadcast.
     */
    private static boolean suppressReentry = false;
    private static boolean lastSyncedLaserActive = false;
    private static int laserSyncTickCounter = 0;

    private static double lastDistanceMeters = 0.0d;
    private static double lastDeltaY = 0.0d;
    @Nullable
    private static Vec3 lastHitPos = null;
    private static boolean lastHitWasEntity = false;
    private static boolean lastHasHit = false;
    /** True once any local LRF raycast completed; survives exit, cleared only on logout/level unload. */
    private static boolean hasEverMeasured = false;

    private ClientBinocularsManager() {
    }

    // ------------------------------------------------------------------
    // Public State API (queried by ClientNvgManager, Overlay, Renderer & Mixin)
    // ------------------------------------------------------------------

    /** Returns {@code true} iff the local player is actively looking through tactical binoculars. */
    public static boolean isActive() {
        if (!active) {
            return false;
        }
        final Minecraft mc = Minecraft.getInstance();
        final LocalPlayer player = mc.player;
        final ClientLevel level = mc.level;
        if (player == null || level == null || !player.isAlive() || player.isSpectator()) {
            return false;
        }
        // Axiom editor / free-cam owns the view: stand down instantly (overlay, FOV zoom, mouse
        // scaling, 1st-person lock) even before the tick handler formally exits the session.
        if (com.physmod.compat.axiom.AxiomInputCompat.isExternalCameraActive()) {
            return false;
        }
        if (activeDimension == null || !activeDimension.equals(level.dimension().location())) {
            return false;
        }
        if (activeHand != null) {
            return player.getItemInHand(activeHand).getItem() instanceof BinocularsItem;
        }
        return BinocularsItem.isHoldingBinoculars(player);
    }

    public static int getMode() {
        return mode;
    }

    /** Returns {@code true} iff binoculars are active in Digital NVG P45 mode. */
    public static boolean isNvgMode() {
        return isActive() && mode == MODE_NVG_P45;
    }

    /** Returns {@code true} iff binoculars are active in an IR-capable channel (NVG P45 or FLIR). */
    public static boolean isIrVisionActive() {
        return isActive() && (mode == MODE_NVG_P45 || mode == MODE_THERMAL);
    }

    /** Returns {@code true} iff binoculars are active in FLIR Thermal mode. */
    public static boolean isThermalMode() {
        return isActive() && mode == MODE_THERMAL;
    }

    /**
     * Returns {@code true} when {@code entity} should display the two-handed binocular glassing
     * pose (local player while active, or any remote player with a synced glassing-view flag or an
     * active IR laser).
     */
    public static boolean isPlayerUsingBinoculars(@Nullable final LivingEntity entity) {
        if (entity == null) {
            return false;
        }
        final Minecraft mc = Minecraft.getInstance();
        if (entity == mc.player) {
            return isActive();
        }
        // Remote players: the synced glassing-view flag drives the pose, NOT isUsingItem()/getUseItem()
        // (the sustained using-item may linger after a non-RMB exit while RMB is still held).
        // Remote-laser presence also implies glassing.
        return REMOTE_VIEW.contains(entity.getId()) || REMOTE_LASERS.containsKey(entity.getId());
    }

    public static float getZoom() {
        return zoom;
    }

    public static float getTargetZoom() {
        return targetZoom;
    }

    public static float getSmoothedZoom(final float partialTick) {
        return Mth.lerp(Mth.clamp(partialTick, 0.0f, 1.0f), prevZoom, zoom);
    }

    public static int getZoomStepIndex() {
        return zoomIndex;
    }

    public static int getZoomStepCount() {
        return ZOOM_STEPS.length;
    }

    public static boolean isLaserActive() {
        return isActive() && (laserLatched || laserHeld);
    }

    public static boolean isLaserLatched() {
        return laserLatched;
    }

    public static boolean hasLaserHit() {
        return lastHasHit && lastHitPos != null;
    }

    /**
     * Returns {@code true} iff at least one local LRF raycast has completed since login/level load.
     * The stored measurement persists across binocular exit (dimmed {@code LRF: LAST} HUD readout)
     * until the next active raycast overwrites it.
     */
    public static boolean hasStoredMeasurement() {
        return hasEverMeasured;
    }

    public static boolean wasLastHitEntity() {
        return lastHitWasEntity;
    }

    public static double getLastDistanceMeters() {
        return lastDistanceMeters;
    }

    public static double getLastDeltaY() {
        return lastDeltaY;
    }

    @Nullable
    public static Vec3 getLastHitPos() {
        return lastHitPos;
    }

    /**
     * Returns all currently active remote laser states after expiring stale entries older than
     * {@value #REMOTE_LASER_EXPIRE_TICKS} ticks.
     */
    public static Collection<RemoteLaserState> activeRemoteLasers() {
        final ClientLevel level = Minecraft.getInstance().level;
        if (level == null) {
            REMOTE_LASERS.clear();
        } else {
            pruneExpiredRemoteLasers(level.getGameTime());
        }
        return REMOTE_LASERS.values();
    }

    // ------------------------------------------------------------------
    // Lifecycle & Remote Laser Sync
    // ------------------------------------------------------------------

    /**
     * Enters binocular view from {@link BinocularsItem#use} on the client (hold-to-use: entry only,
     * never toggles off). Releasing the Use key exits via the {@link #onClientTick} keyUse gate or
     * the immediate {@link #onMouseButtonPost} RMB-release handler.
     */
    public static void enterFromUse(final InteractionHand hand) {
        final Minecraft mc = Minecraft.getInstance();
        final ClientLevel level = mc.level;
        final LocalPlayer player = mc.player;
        if (level == null || player == null || !player.isAlive() || player.isSpectator() || mc.screen != null) {
            return;
        }
        if (active) {
            return; // already glassing: a repeated use() while held must not toggle the view off
        }
        if (suppressReentry) {
            return; // M-1: wait for a fresh RMB press after a non-RMB exit while held
        }
        final long nowTick = level.getGameTime();
        if (lastToggleTick >= 0L && nowTick >= lastToggleTick && nowTick - lastToggleTick < TOGGLE_DEBOUNCE_TICKS) {
            return;
        }
        lastToggleTick = nowTick;
        entryTick = nowTick;

        if (ClientNvgManager.isInOptics()) {
            ClientNvgManager.exitOptics();
        }

        if (savedCameraType == null) {
            savedCameraType = mc.options.getCameraType();
            mc.options.setCameraType(CameraType.FIRST_PERSON);
        }

        active = true;
        activeHand = hand;
        activeDimension = level.dimension().location();
        zoomIndex = 0;
        zoom = ZOOM_STEPS[0];
        prevZoom = ZOOM_STEPS[0];
        targetZoom = ZOOM_STEPS[0];
        laserLatched = false;
        laserHeld = false;
        laserSyncTickCounter = 0;
        // LRF measurement data intentionally persists across entry (dimmed "LRF: LAST" HUD readout).

        captureAndScaleSensitivity(mc, zoom);
        player.playSound(SoundEvents.SPYGLASS_USE, 0.70f, 1.15f);

        // M-1: tell the server (and thus observers) that the glassing pose is now active.
        if (mc.getConnection() != null) {
            NvgNetwork.sendToServer(new C2SBinocularsViewPacket(true));
        }
    }

    /** Exits binocular view cleanly, restoring sensitivity &amp; camera and turning off the laser. */
    public static void exit() {
        exitInternal(true, true);
    }

    private static void exitInternal(final boolean playSound, final boolean notifyServer) {
        final Minecraft mc = Minecraft.getInstance();
        final boolean wasActive = active;

        if (notifyServer && lastSyncedLaserActive && mc.player != null && mc.getConnection() != null) {
            NvgNetwork.sendToServer(new C2SBinocularsLaserPacket(false, 0.0d, 0.0d, 0.0d, false));
        }

        active = false;
        activeHand = null;
        activeDimension = null;
        zoomIndex = 0;
        zoom = ZOOM_STEPS[0];
        prevZoom = ZOOM_STEPS[0];
        targetZoom = ZOOM_STEPS[0];
        laserLatched = false;
        laserHeld = false;
        lastSyncedLaserActive = false;
        laserSyncTickCounter = 0;
        // Stored LRF measurement intentionally kept until the next active raycast overwrites it.

        restoreSensitivity(mc);
        if (savedCameraType != null && mc.options != null) {
            mc.options.setCameraType(savedCameraType);
        }
        savedCameraType = null;
        // M-1 (v0.1.43 audit): the remote glassing pose is driven by the synced view flag, NOT by
        // usingItem. Notify the server so observers drop the pose immediately even while RMB is still
        // held. The sustained using-item itself stays synced (vanilla releases it through the normal
        // gameMode path on physical RMB release) — do NOT call releaseUsingItem() here (LocalPlayer's
        // implementation sends no packet and would desync client/server using state).
        if (notifyServer && mc.getConnection() != null) {
            NvgNetwork.sendToServer(new C2SBinocularsViewPacket(false));
        }
        suppressReentry = true;
        // Allow an immediate re-press after a quick release (hold-to-use responsiveness).
        lastToggleTick = -100L;

        if (wasActive && playSound && mc.player != null) {
            mc.player.playSound(SoundEvents.SPYGLASS_STOP_USING, 0.65f, 1.15f);
        }
    }

    /** Clears the persisted LRF readout (world-specific data) on logout / client level unload. */
    private static void clearStoredMeasurement() {
        hasEverMeasured = false;
        lastHasHit = false;
        lastHitWasEntity = false;
        lastHitPos = null;
        lastDistanceMeters = 0.0d;
        lastDeltaY = 0.0d;
    }

    /** Receives a remote player's laser update from {@code S2CBinocularsLaserPacket}. */
    public static void onRemoteLaserUpdate(
            final int playerEntityId,
            final boolean isLaserOn,
            final double hitX,
            final double hitY,
            final double hitZ,
            final boolean hasHit
    ) {
        final Minecraft mc = Minecraft.getInstance();
        final ClientLevel level = mc.level;
        if (level == null || !isLaserOn) {
            REMOTE_LASERS.remove(playerEntityId);
            return;
        }
        if (mc.player != null && mc.player.getId() == playerEntityId) {
            return;
        }
        if (!Double.isFinite(hitX) || !Double.isFinite(hitY) || !Double.isFinite(hitZ)) {
            return;
        }
        final long nowTick = level.getGameTime();
        final RemoteLaserState existing = REMOTE_LASERS.get(playerEntityId);
        if (existing != null) {
            existing.hitX = hitX;
            existing.hitY = hitY;
            existing.hitZ = hitZ;
            existing.hasHit = hasHit;
            existing.lastUpdateTick = nowTick;
        } else {
            REMOTE_LASERS.put(playerEntityId,
                    new RemoteLaserState(playerEntityId, hitX, hitY, hitZ, hasHit, nowTick));
        }
    }

    /** Receives a remote player's glassing-view flag from {@code S2CBinocularsViewPacket}. */
    public static void onRemoteViewUpdate(final int playerEntityId, final boolean active) {
        final Minecraft mc = Minecraft.getInstance();
        if (mc.level == null || !active) {
            REMOTE_VIEW.remove(playerEntityId);
            return;
        }
        if (mc.player != null && mc.player.getId() == playerEntityId) {
            return; // ignore self-echoes; the local pose is driven by isActive()
        }
        REMOTE_VIEW.add(playerEntityId);
    }

    private static void pruneExpiredRemoteLasers(final long nowTick) {
        if (REMOTE_LASERS.isEmpty()) {
            return;
        }
        final Iterator<Map.Entry<Integer, RemoteLaserState>> it = REMOTE_LASERS.entrySet().iterator();
        while (it.hasNext()) {
            final RemoteLaserState state = it.next().getValue();
            if (nowTick - state.lastUpdateTick > REMOTE_LASER_EXPIRE_TICKS || nowTick < state.lastUpdateTick) {
                it.remove();
            }
        }
    }

    // ------------------------------------------------------------------
    // Zoom-Proportional Mouse Sensitivity Scaling (Zero Permanent Mutation)
    // ------------------------------------------------------------------

    private static void captureAndScaleSensitivity(final Minecraft mc, final float currentZoom) {
        // Non-destructively handled by MouseHandlerZoomMixin (never mutates mc.options.sensitivity()).
    }

    private static void applyScaledSensitivity(
            final Minecraft mc,
            final double baseSensitivity,
            final float currentZoom
    ) {
        // Handled non-destructively by MouseHandlerZoomMixin.
    }

    private static void restoreSensitivity(@Nullable final Minecraft mc) {
        savedSensitivity = null;
    }

    // ------------------------------------------------------------------
    // 512-Block Combined Block + LivingEntity IR Laser Raycast
    // ------------------------------------------------------------------

    private static void updateLocalLaserRaycast(final ClientLevel level, final LocalPlayer player) {
        final Vec3 eye = player.getEyePosition(1.0f);
        final Vec3 look = player.getViewVector(1.0f);
        final Vec3 maxEnd = eye.add(look.scale(LASER_MAX_RANGE));

        final BlockHitResult blockHit = level.clip(new ClipContext(
                eye,
                maxEnd,
                ClipContext.Block.COLLIDER,
                ClipContext.Fluid.NONE,
                player
        ));

        final boolean hitBlock = blockHit.getType() != HitResult.Type.MISS;
        final Vec3 searchEnd = hitBlock ? blockHit.getLocation() : maxEnd;
        double bestDistSq = searchEnd.distanceToSqr(eye);
        double bestDist = Math.sqrt(bestDistSq);

        LivingEntity closestEntity = null;
        Vec3 closestEntityHit = null;
        final Entity vehicle = player.getVehicle();

        for (final Entity entity : level.entitiesForRendering()) {
            if (entity == player || entity == vehicle
                    || !(entity instanceof LivingEntity living)
                    || !living.isAlive() || living.isSpectator()) {
                continue;
            }
            // Fast coarse ray proximity filter before inflating AABB / computing clip
            final double dx = living.getX() - eye.x;
            final double dy = (living.getY() + living.getBbHeight() * 0.5d) - eye.y;
            final double dz = living.getZ() - eye.z;
            final double proj = dx * look.x + dy * look.y + dz * look.z;
            if (proj < -1.0d || proj > bestDist + 2.0d) {
                continue;
            }
            final double clampedProj = Math.max(0.0d, proj);
            final double perpSq = (dx * dx + dy * dy + dz * dz) - clampedProj * clampedProj;
            final double maxRadius = Math.max(living.getBbWidth(), living.getBbHeight()) + 1.0d;
            if (perpSq > maxRadius * maxRadius) {
                continue;
            }

            final AABB box = living.getBoundingBox().inflate(0.15d);
            final Optional<Vec3> hitOpt = box.clip(eye, searchEnd);
            if (hitOpt.isPresent()) {
                final Vec3 hitPos = hitOpt.get();
                final double dSq = hitPos.distanceToSqr(eye);
                if (dSq < bestDistSq) {
                    bestDistSq = dSq;
                    bestDist = Math.sqrt(dSq);
                    closestEntity = living;
                    closestEntityHit = hitPos;
                }
            }
        }

        if (closestEntity != null && closestEntityHit != null) {
            lastHasHit = true;
            lastHitWasEntity = true;
            lastHitPos = closestEntityHit;
            lastDistanceMeters = bestDist;
            lastDeltaY = closestEntityHit.y - eye.y;
        } else if (hitBlock) {
            final Vec3 hitPos = blockHit.getLocation();
            lastHasHit = true;
            lastHitWasEntity = false;
            lastHitPos = hitPos;
            lastDistanceMeters = hitPos.distanceTo(eye);
            lastDeltaY = hitPos.y - eye.y;
        } else {
            // Live miss while the laser is active: HUD shows NO RETURN; overwrites stored data.
            lastHasHit = false;
            lastHitWasEntity = false;
            lastHitPos = maxEnd;
            lastDistanceMeters = 0.0d;
            lastDeltaY = 0.0d;
        }
        hasEverMeasured = true;
    }

    /**
     * Immediately refreshes the local LRF raycast at the moment the laser switches on, so the very
     * first rendered frame uses the current aim instead of the previous activation's cached hit
     * (which is normally only refreshed in {@link #onClientTick} END).
     */
    private static void refreshLocalLaserNow() {
        final Minecraft mc = Minecraft.getInstance();
        final ClientLevel level = mc.level;
        final LocalPlayer player = mc.player;
        if (level != null && player != null && player.isAlive()) {
            updateLocalLaserRaycast(level, player);
        }
    }

    // ------------------------------------------------------------------
    // Forge Client Event Handlers
    // ------------------------------------------------------------------

    @SubscribeEvent
    public static void onClientTick(final TickEvent.ClientTickEvent event) {
        if (event.phase != TickEvent.Phase.END) {
            return;
        }
        final Minecraft mc = Minecraft.getInstance();
        final ClientLevel level = mc.level;
        final LocalPlayer player = mc.player;

        // M-1: re-entry suppression lifts only once the Use key is physically released.
        // L8 (v0.1.44 audit): opening any screen makes vanilla call KeyMapping.releaseAll()
        // (Minecraft.setScreen), so keyUse.isDown() reads false even while RMB is still physically
        // held. This tick-clear then lifts the suppression — but the cleared key state cannot
        // re-fire use(), so re-entering the binoculars after a screen requires a FRESH physical
        // press. That is the intended screen-open semantics; do not "fix" it by tracking raw GLFW
        // state here (the physical-release path in onMouseButtonPost already handles the no-screen
        // case, and onLevelUnload/onClientLogout reset the flag outright).
        if (suppressReentry && !mc.options.keyUse.isDown()) {
            suppressReentry = false;
        }

        if (level != null) {
            pruneExpiredRemoteLasers(level.getGameTime());
        } else {
            REMOTE_LASERS.clear();
            REMOTE_VIEW.clear();
        }

        if (!active) {
            if (savedSensitivity != null) {
                restoreSensitivity(mc);
            }
            return;
        }

        if (level == null || player == null || !player.isAlive() || player.isSpectator()
                || mc.screen != null
                // Axiom editor is NOT a vanilla Screen: exit the glassing session explicitly so the
                // saved camera perspective is restored and nothing fights Axiom's free-cam.
                || com.physmod.compat.axiom.AxiomInputCompat.isExternalCameraActive()
                || activeDimension == null || !activeDimension.equals(level.dimension().location())
                || ClientNvgManager.isInOptics()
                || (activeHand != null
                        ? !(player.getItemInHand(activeHand).getItem() instanceof BinocularsItem)
                        : !BinocularsItem.isHoldingBinoculars(player))) {
            exitInternal(false, level != null && player != null);
            return;
        }

        // Hold-to-use: exit when the Use key (RMB or any key rebound to Use) is released.
        // The 2-tick entry guard prevents the press that triggered use() (processed mid-tick)
        // from exiting before a frame rendered; the immediate RMB-release path is onMouseButtonPost.
        if (!mc.options.keyUse.isDown() && level.getGameTime() - entryTick >= 2L) {
            exitInternal(true, true);
            return;
        }

        // Keep 1st-person locked while glassing
        if (mc.options.getCameraType() != CameraType.FIRST_PERSON) {
            mc.options.setCameraType(CameraType.FIRST_PERSON);
        }

        // Smooth optical zoom interpolation
        prevZoom = zoom;
        zoom += (targetZoom - zoom) * 0.35f;
        if (Math.abs(targetZoom - zoom) < 0.01f) {
            zoom = targetZoom;
        }

        // Update zoom-scaled mouse sensitivity
        captureAndScaleSensitivity(mc, zoom);

        // Guard against missed mouse release if window lost focus
        if (laserHeld && !mc.mouseHandler.isLeftPressed()) {
            laserHeld = false;
        }

        final boolean laserNow = laserLatched || laserHeld;
        if (laserNow) {
            updateLocalLaserRaycast(level, player);
            final Vec3 target = lastHitPos != null ? lastHitPos : player.getEyePosition(1.0f);
            if (!lastSyncedLaserActive) {
                NvgNetwork.sendToServer(new C2SBinocularsLaserPacket(
                        true, target.x, target.y, target.z, lastHasHit));
                lastSyncedLaserActive = true;
                laserSyncTickCounter = 0;
            } else if (++laserSyncTickCounter >= LASER_SYNC_INTERVAL_TICKS) {
                laserSyncTickCounter = 0;
                NvgNetwork.sendToServer(new C2SBinocularsLaserPacket(
                        true, target.x, target.y, target.z, lastHasHit));
            }
        } else if (lastSyncedLaserActive) {
            NvgNetwork.sendToServer(new C2SBinocularsLaserPacket(false, 0.0d, 0.0d, 0.0d, false));
            lastSyncedLaserActive = false;
            laserSyncTickCounter = 0;
        }
    }

    @SubscribeEvent
    public static void onMouseScroll(final InputEvent.MouseScrollingEvent event) {
        if (!isActive()) {
            return;
        }
        final Minecraft mc = Minecraft.getInstance();
        if (mc.screen != null) {
            return;
        }
        final double delta = event.getScrollDelta();
        if (delta != 0.0d) {
            final int prevIdx = zoomIndex;
            if (delta > 0.0d) {
                zoomIndex = Math.min(ZOOM_STEPS.length - 1, zoomIndex + 1);
            } else {
                zoomIndex = Math.max(0, zoomIndex - 1);
            }
            targetZoom = ZOOM_STEPS[zoomIndex];
            if (zoomIndex != prevIdx && mc.player != null) {
                mc.player.playSound(SoundEvents.UI_BUTTON_CLICK.value(), 0.22f, 0.95f + 0.12f * zoomIndex);
            }
        }
        event.setCanceled(true);
    }

    @SubscribeEvent
    public static void onKeyInput(final InputEvent.Key event) {
        if (!isActive()) {
            return;
        }
        final Minecraft mc = Minecraft.getInstance();
        if (mc.screen != null || event.getAction() != GLFW.GLFW_PRESS) {
            return;
        }
        if (event.getKey() == GLFW.GLFW_KEY_V) {
            mode = (mode + 1) % 3;
            if (mc.player != null) {
                if (mode == MODE_NVG_P45) {
                    mc.player.playSound(ModSounds.NVG_ON.get(), 0.42f, 1.10f);
                } else if (mode == MODE_DAY) {
                    mc.player.playSound(ModSounds.NVG_OFF.get(), 0.42f, 1.05f);
                } else {
                    mc.player.playSound(SoundEvents.UI_BUTTON_CLICK.value(), 0.42f, 1.25f);
                }
            }
        } else if (event.getKey() == GLFW.GLFW_KEY_L) {
            laserLatched = !laserLatched;
            if (laserLatched) {
                refreshLocalLaserNow();
            }
            if (mc.player != null) {
                mc.player.playSound(SoundEvents.LEVER_CLICK, 0.30f, laserLatched ? 1.65f : 1.10f);
            }
        }
    }

    @SubscribeEvent
    public static void onMouseButton(final InputEvent.MouseButton.Pre event) {
        if (!isActive()) {
            return;
        }
        final Minecraft mc = Minecraft.getInstance();
        if (mc.screen != null) {
            return;
        }
        if (event.getButton() == GLFW.GLFW_MOUSE_BUTTON_LEFT) {
            if (event.getAction() == GLFW.GLFW_PRESS) {
                final boolean wasOff = !laserHeld && !laserLatched;
                laserHeld = true;
                if (wasOff) {
                    refreshLocalLaserNow();
                }
                if (wasOff && mc.player != null) {
                    mc.player.playSound(SoundEvents.LEVER_CLICK, 0.24f, 1.60f);
                }
            } else if (event.getAction() == GLFW.GLFW_RELEASE) {
                laserHeld = false;
            }
        }
    }

    /**
     * Hold-to-use: physical RMB release exits immediately (same-tick feel). Fires after vanilla
     * processing, so {@code keyUse} is already cleared. No entry-tick guard needed: a release
     * always happens after the press that entered the view.
     */
    @SubscribeEvent
    public static void onMouseButtonPost(final InputEvent.MouseButton.Post event) {
        if (!isActive()) {
            return;
        }
        if (event.getButton() != GLFW.GLFW_MOUSE_BUTTON_RIGHT || event.getAction() != GLFW.GLFW_RELEASE) {
            return;
        }
        final Minecraft mc = Minecraft.getInstance();
        if (mc.screen != null) {
            return;
        }
        exitInternal(true, true);
        suppressReentry = false; // physical release: a fresh press may re-enter immediately
    }

    @SubscribeEvent
    public static void onInteractionKey(final InputEvent.InteractionKeyMappingTriggered event) {
        if (!isActive()) {
            return;
        }
        if (event.isAttack()) {
            event.setSwingHand(false);
            event.setCanceled(true);
        }
    }

    @SubscribeEvent
    public static void onScreenOpening(final ScreenEvent.Opening event) {
        if (event.getScreen() == null) {
            return;
        }
        if (active) {
            if (event.getScreen() instanceof PauseScreen) {
                exitInternal(true, true);
                event.setCanceled(true);
            } else {
                // Restores original sensitivity unconditionally before Options / Inventory / Chat opens
                exitInternal(false, true);
            }
        } else if (savedSensitivity != null) {
            restoreSensitivity(Minecraft.getInstance());
        }
    }

    @SubscribeEvent
    public static void onLevelUnload(final LevelEvent.Unload event) {
        if (event.getLevel().isClientSide()) {
            exitInternal(false, false);
            REMOTE_LASERS.clear();
            REMOTE_VIEW.clear();
            suppressReentry = false;
            clearStoredMeasurement();
        }
    }

    @SubscribeEvent
    public static void onClientLogout(final ClientPlayerNetworkEvent.LoggingOut event) {
        exitInternal(false, false);
        REMOTE_LASERS.clear();
        REMOTE_VIEW.clear();
        suppressReentry = false;
        clearStoredMeasurement();
        mode = MODE_DAY;
        lastToggleTick = Long.MIN_VALUE;
    }

    @SubscribeEvent
    public static void onGameShuttingDown(final GameShuttingDownEvent event) {
        restoreSensitivity(Minecraft.getInstance());
        exitInternal(false, false);
        REMOTE_LASERS.clear();
        REMOTE_VIEW.clear();
    }
}
