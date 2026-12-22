package com.physmod.postfx.client;

import com.physmod.PhysMod;
import com.physmod.postfx.model.PlayerEffectLayer;
import com.physmod.postfx.model.PostFxBlendMode;
import com.physmod.postfx.model.PostFxPreset;
import com.physmod.postfx.model.PostFxRenderLayer;
import com.physmod.postfx.model.WorldAtmosphereConfig;
import com.physmod.postfx.network.S2CPlayerPostFxStatePacket;
import com.physmod.postfx.network.S2CPlayerPostFxStatePacket.ActiveZoneSnapshot;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.client.event.ClientPlayerNetworkEvent;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Client-only PostFX state cache, preset library mirror, interrupt-safe temporal zone weight
 * smoother, and live-preview hook (ready for Phase 8.2 GLSL renderer &amp; GUI editors).
 */
@Mod.EventBusSubscriber(modid = PhysMod.MOD_ID, value = Dist.CLIENT, bus = Mod.EventBusSubscriber.Bus.FORGE)
public final class ClientPostFxManager {

    private static final float WEIGHT_EPSILON = 0.0005f;
    /** Grace window (150 ms) during which client-tick stepping yields to per-frame {@link #updateWeights(float)}. */
    private static final long FRAME_DRIVEN_GRACE_NANOS = 150_000_000L;
    public record ZoneLayerKey(BlockPos pos, int layerIndex) {
    }

    /** Active world atmosphere paired with its smooth interrupt-safe blend weight in {@code [0..1]}. */
    public record BlendedAtmosphere(WorldAtmosphereConfig config, float weight) {
    }

    private static final Comparator<ZoneRuntimeState> ZONE_ORDER =
            Comparator.comparingInt((ZoneRuntimeState z) -> z.snapshot.priority())
                    .thenComparingLong(z -> z.anchorPos.asLong())
                    .thenComparingInt(z -> z.layerIndex);

    public static final class ZoneRuntimeState {
        private final BlockPos anchorPos;
        private final int layerIndex;
        private final ZoneLayerKey key;
        private ActiveZoneSnapshot snapshot;
        private boolean presentOnServer;
        private float currentWeight;
        private float targetWeight;

        ZoneRuntimeState(final ActiveZoneSnapshot snapshot) {
            this.anchorPos = snapshot.anchorPos().immutable();
            this.layerIndex = snapshot.layerIndex();
            this.key = new ZoneLayerKey(this.anchorPos, this.layerIndex);
            this.snapshot = snapshot;
            this.presentOnServer = true;
            this.targetWeight = clamp01(snapshot.strength() * snapshot.edgeWeight());
            this.currentWeight = snapshot.fadeInTicks() <= 0 ? this.targetWeight : 0.0f;
        }

        public BlockPos anchorPos() { return this.anchorPos; }
        public int layerIndex() { return this.layerIndex; }
        public ZoneLayerKey key() { return this.key; }
        public ActiveZoneSnapshot snapshot() { return this.snapshot; }
        public boolean presentOnServer() { return this.presentOnServer; }
        public float currentWeight() { return this.currentWeight; }
        public float targetWeight() { return this.targetWeight; }

        public PostFxBlendMode effectiveBlendMode() {
            return this.snapshot.overrideBlend() != null
                    ? this.snapshot.overrideBlend()
                    : this.snapshot.resolvedPreset().blendMode();
        }

        public PostFxRenderLayer effectiveRenderLayer() {
            return this.snapshot.overrideLayer() != null
                    ? this.snapshot.overrideLayer()
                    : this.snapshot.resolvedPreset().renderLayer();
        }
    }

    private static final Map<String, PostFxPreset> PRESET_LIBRARY = new LinkedHashMap<>();
    private static final Map<ZoneLayerKey, ZoneRuntimeState> ACTIVE_ZONES = new LinkedHashMap<>();
    private static final List<PlayerEffectLayer> ACTIVE_PLAYER_LAYERS = new ArrayList<>();

    private static long lastServerGameTime = 0L;
    private static long lastServerSyncNanos = 0L;
    private static long pausedAccumulatedNanos = 0L;
    private static long pauseStartNanos = 0L;
    private static boolean clockPaused = false;
    private static long lastFrameUpdateNanos = 0L;

    /** Phase 8.2 live preview hook for {@code PostFxEditorScreen}. */
    @Nullable
    private static PostFxPreset previewOverride = null;
    private static boolean previewEnabled = false;
    /** Local Creative builder toggle ({@code /fmfx preview off}). */
    private static boolean localCreativeMuted = false;

    /** Phase 9 smooth world atmosphere blending state (interrupt-safe). */
    @Nullable
    private static WorldAtmosphereConfig activeAtmosphere = null;

    /**
     * Default-on global astronomical sky: when NO targeted override / Visual Field zone / server
     * global atmosphere is active, the client falls back to this built-in atmosphere (astro sky
     * enabled, everything else off) at weight 1 so the procedural white/red sun, synodic phased
     * daytime moon, stars, Milky Way & DSOs render everywhere without manual zone setup.
     * Server-synced atmospheres (including the server GlobalAtmosphereSavedData global, which the
     * server merges into the per-player state) always take priority; an explicitly synced
     * astro-disabled atmosphere suppresses this default. Disable locally via
     * {@code /fmfx astro default off} (see {@link #setDefaultAstroEnabled(boolean)}).
     */
    private static final WorldAtmosphereConfig DEFAULT_GLOBAL_ASTRO =
            WorldAtmosphereConfig.builder().astroEnabled(true).build();
    private static final BlendedAtmosphere DEFAULT_GLOBAL_ASTRO_BLENDED =
            new BlendedAtmosphere(DEFAULT_GLOBAL_ASTRO, 1.0f);
    private static boolean defaultAstroEnabled = true;
    @Nullable
    private static WorldAtmosphereConfig pendingAtmosphere = null;
    private static float atmosphereWeight = 0.0f;
    private static float atmosphereTargetWeight = 0.0f;
    private static int atmosphereFadeInTicks = 20;
    private static int atmosphereFadeOutTicks = 20;
    private static int pendingAtmosphereFadeInTicks = 20;
    private static int pendingAtmosphereFadeOutTicks = 20;

    private ClientPostFxManager() {
    }

    // ------------------------------------------------------------------
    // Packet Handlers (Main Client Thread)
    // ------------------------------------------------------------------

    public static void onPresetLibrarySync(final boolean clearFirst, final List<PostFxPreset> chunk) {
        if (clearFirst) {
            PRESET_LIBRARY.clear();
        }
        for (final PostFxPreset p : chunk) {
            if (p != null && !p.id().isEmpty()) {
                PRESET_LIBRARY.put(p.id(), p);
            }
        }
    }

    public static void onPresetUpsert(final PostFxPreset preset) {
        if (preset != null && !preset.id().isEmpty()) {
            PRESET_LIBRARY.put(preset.id(), preset);
        }
    }

    public static void onPresetRemove(final String presetId) {
        final String clean = PostFxPreset.sanitizeId(presetId);
        if (!clean.isEmpty()) {
            PRESET_LIBRARY.remove(clean);
        }
    }

    public static void onPlayerState(final S2CPlayerPostFxStatePacket msg) {
        final long now = System.nanoTime();
        lastServerGameTime = msg.serverGameTime();
        lastServerSyncNanos = now;
        pausedAccumulatedNanos = 0L;
        clockPaused = Minecraft.getInstance().isPaused();
        pauseStartNanos = clockPaused ? now : 0L;

        final Set<ZoneLayerKey> seen = new HashSet<>(msg.zones().size() * 2);
        for (final ActiveZoneSnapshot snap : msg.zones()) {
            final ZoneLayerKey key = new ZoneLayerKey(snap.anchorPos().immutable(), snap.layerIndex());
            seen.add(key);
            final ZoneRuntimeState existing = ACTIVE_ZONES.get(key);
            if (existing == null) {
                ACTIVE_ZONES.put(key, new ZoneRuntimeState(snap));
            } else {
                existing.snapshot = snap;
                existing.presentOnServer = true;
                existing.targetWeight = clamp01(snap.strength() * snap.edgeWeight());
                if (snap.fadeInTicks() <= 0 && existing.currentWeight < existing.targetWeight) {
                    existing.currentWeight = existing.targetWeight;
                }
            }
        }

        // Interrupt-safe fade-out: zones/layers we just exited smoothly ramp down to 0 instead of popping
        for (final ZoneRuntimeState state : ACTIVE_ZONES.values()) {
            if (!seen.contains(state.key)) {
                state.presentOnServer = false;
                state.targetWeight = 0.0f;
            }
        }

        ACTIVE_PLAYER_LAYERS.clear();
        ACTIVE_PLAYER_LAYERS.addAll(msg.playerLayers());

        applyServerAtmosphere(msg.activeAtmosphere(), msg.atmoFadeInTicks(), msg.atmoFadeOutTicks());
    }

    private static void applyServerAtmosphere(@Nullable final WorldAtmosphereConfig rawNext,
                                              final int fadeInTicks,
                                              final int fadeOutTicks) {
        // A non-null config is an explicit server atmosphere even when inactive (astro-disabled
        // override / global): it suppresses the client default-on astro sky instead of clearing.
        final WorldAtmosphereConfig next = rawNext;
        final int cleanIn = Math.max(0, fadeInTicks);
        final int cleanOut = Math.max(0, fadeOutTicks);

        if (next == null) {
            pendingAtmosphere = null;
            atmosphereTargetWeight = 0.0f;
            atmosphereFadeOutTicks = cleanOut;
            if (cleanOut <= 0 || atmosphereWeight <= 0.002f) {
                atmosphereWeight = 0.0f;
                activeAtmosphere = null;
            }
            return;
        }

        if (activeAtmosphere == null) {
            activeAtmosphere = next;
            pendingAtmosphere = null;
            atmosphereFadeInTicks = cleanIn;
            atmosphereFadeOutTicks = cleanOut;
            atmosphereTargetWeight = 1.0f;
            atmosphereWeight = cleanIn <= 0 ? 1.0f : 0.0f;
            return;
        }

        if (activeAtmosphere.equals(next)) {
            pendingAtmosphere = null;
            atmosphereFadeInTicks = cleanIn;
            atmosphereFadeOutTicks = cleanOut;
            atmosphereTargetWeight = 1.0f;
            if (cleanIn <= 0) {
                atmosphereWeight = 1.0f;
            }
            return;
        }

        // W5: When composing /fm env subcommands (same skyboxId), update in-place without dipping
        // the skybox to 0; reserve fade-through-zero for distinct skybox transitions.
        if (cleanIn <= 0 || atmosphereWeight <= 0.002f || activeAtmosphere.skyboxId().equals(next.skyboxId())) {
            activeAtmosphere = next;
            pendingAtmosphere = null;
            atmosphereFadeInTicks = cleanIn;
            atmosphereFadeOutTicks = cleanOut;
            atmosphereTargetWeight = 1.0f;
            if (cleanIn <= 0) {
                atmosphereWeight = 1.0f;
            }
        } else {
            pendingAtmosphere = next;
            pendingAtmosphereFadeInTicks = cleanIn;
            pendingAtmosphereFadeOutTicks = cleanOut;
            atmosphereTargetWeight = 0.0f;
        }
    }

    // ------------------------------------------------------------------
    // Temporal Weight Smoothing
    // ------------------------------------------------------------------

    @SubscribeEvent
    public static void onClientTick(final TickEvent.ClientTickEvent event) {
        if (event.phase != TickEvent.Phase.END) {
            return;
        }
        final Minecraft mc = Minecraft.getInstance();
        if (mc.level == null) {
            return;
        }
        if (mc.isPaused()) {
            updatePauseClock(true);
            return;
        }
        updatePauseClock(false);
        tickIfNotFrameDriven();
    }

    @SubscribeEvent
    public static void onLoggingOut(final ClientPlayerNetworkEvent.LoggingOut event) {
        clear();
    }

    /** Advances temporal fade smoothing by 1 Minecraft tick (50 ms) unless paused. */
    public static void tick() {
        if (Minecraft.getInstance().isPaused()) {
            return;
        }
        stepWeights(0.05f);
    }

    /**
     * Advances temporal fade smoothing by 1 tick ONLY when no per-frame caller (Phase 8.2 renderer)
     * has driven {@link #updateWeights(float)} within the last {@value #FRAME_DRIVEN_GRACE_NANOS} ns.
     */
    public static void tickIfNotFrameDriven() {
        if (Minecraft.getInstance().isPaused()) {
            return;
        }
        if (lastFrameUpdateNanos != 0L && (System.nanoTime() - lastFrameUpdateNanos) < FRAME_DRIVEN_GRACE_NANOS) {
            return;
        }
        stepWeights(0.05f);
    }

    /**
     * Interrupt-safe temporal weight smoothing driven per-frame by {@code dtSec} (Phase 8.2 renderer).
     * Automatically suppresses duplicate client-tick stepping and freezes while Singleplayer is paused.
     */
    public static void updateWeights(final float dtSec) {
        final boolean paused = Minecraft.getInstance().isPaused();
        updatePauseClock(paused);
        if (paused) {
            return;
        }
        lastFrameUpdateNanos = System.nanoTime();
        stepWeights(dtSec);
    }

    private static void stepWeights(final float dtSec) {
        if (!Float.isFinite(dtSec) || dtSec <= 0.0f) {
            return;
        }
        final float safeDt = Math.min(0.25f, dtSec);
        if (!ACTIVE_ZONES.isEmpty()) {
            final Iterator<Map.Entry<ZoneLayerKey, ZoneRuntimeState>> it = ACTIVE_ZONES.entrySet().iterator();
            while (it.hasNext()) {
                final ZoneRuntimeState st = it.next().getValue();
                final float target = st.targetWeight;
                if (st.currentWeight < target) {
                    final int fadeInTicks = st.snapshot.fadeInTicks();
                    if (fadeInTicks <= 0) {
                        st.currentWeight = target;
                    } else {
                        final float fadeSec = fadeInTicks / 20.0f;
                        final float step = safeDt / fadeSec;
                        st.currentWeight = Math.min(target, st.currentWeight + step);
                    }
                } else if (st.currentWeight > target) {
                    final int fadeOutTicks = st.snapshot.fadeOutTicks();
                    if (fadeOutTicks <= 0) {
                        st.currentWeight = target;
                    } else {
                        final float fadeSec = fadeOutTicks / 20.0f;
                        final float step = safeDt / fadeSec;
                        st.currentWeight = Math.max(target, st.currentWeight - step);
                    }
                }
                if (!st.presentOnServer && st.currentWeight <= WEIGHT_EPSILON) {
                    it.remove();
                }
            }
        }
        stepAtmosphereWeight(safeDt);
    }

    private static void stepAtmosphereWeight(final float safeDt) {
        if (activeAtmosphere == null) {
            if (pendingAtmosphere != null) {
                activeAtmosphere = pendingAtmosphere;
                pendingAtmosphere = null;
                atmosphereFadeInTicks = pendingAtmosphereFadeInTicks;
                atmosphereFadeOutTicks = pendingAtmosphereFadeOutTicks;
                atmosphereTargetWeight = 1.0f;
                atmosphereWeight = atmosphereFadeInTicks <= 0 ? 1.0f : 0.0f;
            } else {
                atmosphereWeight = 0.0f;
                return;
            }
        }

        if (atmosphereWeight < atmosphereTargetWeight) {
            if (atmosphereFadeInTicks <= 0) {
                atmosphereWeight = atmosphereTargetWeight;
            } else {
                final float fadeSec = atmosphereFadeInTicks / 20.0f;
                atmosphereWeight = Math.min(atmosphereTargetWeight, atmosphereWeight + safeDt / fadeSec);
            }
        } else if (atmosphereWeight > atmosphereTargetWeight) {
            final int effFadeOut = pendingAtmosphere != null
                    ? Math.min(Math.max(1, atmosphereFadeOutTicks), 10)
                    : atmosphereFadeOutTicks;
            if (effFadeOut <= 0) {
                atmosphereWeight = atmosphereTargetWeight;
            } else {
                final float fadeSec = effFadeOut / 20.0f;
                atmosphereWeight = Math.max(atmosphereTargetWeight, atmosphereWeight - safeDt / fadeSec);
            }
        }

        if (atmosphereTargetWeight <= 0.0f && atmosphereWeight <= 0.002f) {
            if (pendingAtmosphere != null) {
                activeAtmosphere = pendingAtmosphere;
                pendingAtmosphere = null;
                atmosphereFadeInTicks = pendingAtmosphereFadeInTicks;
                atmosphereFadeOutTicks = pendingAtmosphereFadeOutTicks;
                atmosphereTargetWeight = 1.0f;
                atmosphereWeight = atmosphereFadeInTicks <= 0 ? 1.0f : 0.0f;
            } else {
                atmosphereWeight = 0.0f;
                activeAtmosphere = null;
            }
        }
    }

    private static void updatePauseClock(final boolean paused) {
        if (paused) {
            if (!clockPaused) {
                clockPaused = true;
                pauseStartNanos = System.nanoTime();
            }
        } else if (clockPaused) {
            pausedAccumulatedNanos += Math.max(0L, System.nanoTime() - pauseStartNanos);
            clockPaused = false;
            pauseStartNanos = 0L;
        }
    }

    // ------------------------------------------------------------------
    // Read Accessors & Preview Hook (Phase 8.2 Ready)
    // ------------------------------------------------------------------

    @Nullable
    public static PostFxPreset getPreset(final String id) {
        return PRESET_LIBRARY.get(PostFxPreset.sanitizeId(id));
    }

    public static Collection<PostFxPreset> allPresets() {
        return Collections.unmodifiableCollection(PRESET_LIBRARY.values());
    }

    public static List<ZoneRuntimeState> activeZonesSorted() {
        if (ACTIVE_ZONES.isEmpty()) {
            return List.of();
        }
        final List<ZoneRuntimeState> out = new ArrayList<>(ACTIVE_ZONES.values());
        out.sort(ZONE_ORDER);
        return out;
    }

    public static List<PlayerEffectLayer> activePlayerLayers() {
        return Collections.unmodifiableList(ACTIVE_PLAYER_LAYERS);
    }

    /** Estimated current server game time in fractional ticks for smooth player-layer envelopes (freezes when paused). */
    public static double estimatedServerGameTimeTicks() {
        if (lastServerSyncNanos == 0L) {
            return (double) lastServerGameTime;
        }
        final boolean paused = Minecraft.getInstance().isPaused();
        updatePauseClock(paused);
        final long now = System.nanoTime();
        final long activePause = clockPaused ? Math.max(0L, now - pauseStartNanos) : 0L;
        final long unpausedNanos = Math.max(0L, (now - lastServerSyncNanos) - pausedAccumulatedNanos - activePause);
        return (double) lastServerGameTime + (unpausedNanos * 1.0e-9) * 20.0;
    }

    public static void setPreviewOverride(@Nullable final PostFxPreset preset, final boolean enabled) {
        previewOverride = preset;
        previewEnabled = enabled && preset != null;
    }

    public static void clearPreviewOverride() {
        previewOverride = null;
        previewEnabled = false;
    }

    @Nullable
    public static PostFxPreset getPreviewOverride() {
        return previewEnabled ? previewOverride : null;
    }

    public static boolean isLocalCreativeMuted() {
        return localCreativeMuted;
    }

    public static void setLocalCreativeMuted(final boolean muted) {
        localCreativeMuted = muted;
    }

    /**
     * Returns the highest-priority active world atmosphere (targeted command override &gt;
     * highest-priority active Visual Field zone with {@code atmosphere.isActive()} &gt; server
     * global atmosphere) paired with its smooth interrupt-safe blend weight in {@code [0..1]}.
     * An explicitly synced inactive atmosphere suppresses everything (returns {@code null}).
     * When nothing is synced, falls back to the default-on global astro sky (weight 1) unless
     * disabled via {@code /fmfx astro default off} or an editor bypass is active.
     */
    @Nullable
    private static BlendedAtmosphere cachedBlendedAtmosphere = null;
    private static float cachedBlendedWeight = -1.0f;

    @Nullable
    public static BlendedAtmosphere getBlendedAtmosphere() {
        final WorldAtmosphereConfig cfg = activeAtmosphere;
        final float w = atmosphereWeight;
        // M-1 (v0.1.45 audit): an explicit-inactive config must suppress the default sky REGARDLESS of
        // weight, else the default-on astro flashes during the fade-in ramp after a disable/login.
        if (cfg != null && !cfg.isActive()) {
            cachedBlendedAtmosphere = null;
            cachedBlendedWeight = -1.0f;
            return null;
        }
        if (cfg == null || w <= 0.002f) {
            cachedBlendedAtmosphere = null;
            cachedBlendedWeight = -1.0f;
            // Default-on global astro sky (no zone / command / server global active).
            if (defaultAstroEnabled && !PostFxEditorBypass.shouldBypassPostFx(Minecraft.getInstance())) {
                return DEFAULT_GLOBAL_ASTRO_BLENDED;
            }
            return null;
        }
        final float clamped = clamp01(w);
        final BlendedAtmosphere cur = cachedBlendedAtmosphere;
        if (cur != null && cur.config() == cfg && cachedBlendedWeight == clamped) {
            return cur;
        }
        final BlendedAtmosphere fresh = new BlendedAtmosphere(cfg, clamped);
        cachedBlendedAtmosphere = fresh;
        cachedBlendedWeight = clamped;
        return fresh;
    }

    /** Whether the default-on global astro sky fallback is enabled (client-local, default true). */
    public static boolean isDefaultAstroEnabled() {
        return defaultAstroEnabled;
    }

    /** Toggles the default-on global astro sky fallback ({@code /fmfx astro default on|off}). */
    public static void setDefaultAstroEnabled(final boolean enabled) {
        defaultAstroEnabled = enabled;
        cachedBlendedAtmosphere = null;
        cachedBlendedWeight = -1.0f;
    }

    public static boolean hasAnyActiveEffect() {
        return (previewEnabled && previewOverride != null)
                || !ACTIVE_ZONES.isEmpty()
                || !ACTIVE_PLAYER_LAYERS.isEmpty()
                || com.physmod.nvg.client.ClientNvgManager.hasActivePostFxPreset();
    }

    /**
     * Fast {@code O(N)} check ({@code N <= 32}) returning {@code true} when any currently visible
     * PostFX preview, active zone layer, targeted player layer, or active NVG/IR optics has Night Vision enabled.
     * Used by True Darkness / lightmap compat so NVG can lift pitch-black scenes cleanly.
     */
    public static boolean hasActiveNightVision() {
        if (PostFxEditorBypass.shouldBypassPostFx(Minecraft.getInstance())) {
            return false;
        }
        final PostFxPreset preview = getPreviewOverride();
        if (preview != null) {
            return preview.nightVisionStrength() > 0.01f;
        }
        if (com.physmod.nvg.client.ClientNvgManager.isNvgActive()) {
            return true;
        }
        if (!ACTIVE_ZONES.isEmpty()) {
            for (final ZoneRuntimeState state : ACTIVE_ZONES.values()) {
                if (state.currentWeight > 0.005f
                        && state.snapshot.resolvedPreset().nightVisionStrength() > 0.01f) {
                    return true;
                }
            }
        }
        if (!ACTIVE_PLAYER_LAYERS.isEmpty()) {
            final double nowTicks = estimatedServerGameTimeTicks();
            for (int i = 0; i < ACTIVE_PLAYER_LAYERS.size(); i++) {
                final PlayerEffectLayer layer = ACTIVE_PLAYER_LAYERS.get(i);
                if (layer.preset().nightVisionStrength() > 0.01f
                        && layer.evaluateEnvelope(nowTicks) > 0.005f) {
                    return true;
                }
            }
        }
        return false;
    }

    public static void clear() {
        PRESET_LIBRARY.clear();
        ACTIVE_ZONES.clear();
        ACTIVE_PLAYER_LAYERS.clear();
        lastServerGameTime = 0L;
        lastServerSyncNanos = 0L;
        pausedAccumulatedNanos = 0L;
        pauseStartNanos = 0L;
        clockPaused = false;
        lastFrameUpdateNanos = 0L;
        previewOverride = null;
        previewEnabled = false;
        localCreativeMuted = false;
        activeAtmosphere = null;
        pendingAtmosphere = null;
        atmosphereWeight = 0.0f;
        atmosphereTargetWeight = 0.0f;
        atmosphereFadeInTicks = 20;
        atmosphereFadeOutTicks = 20;
        pendingAtmosphereFadeInTicks = 20;
        pendingAtmosphereFadeOutTicks = 20;
    }

    private static float clamp01(final float v) {
        return Float.isFinite(v) ? Math.max(0.0f, Math.min(1.0f, v)) : 0.0f;
    }
}
