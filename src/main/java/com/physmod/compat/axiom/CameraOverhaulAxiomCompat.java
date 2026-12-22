package com.physmod.compat.axiom;

import com.physmod.PhysMod;
import com.physmod.postfx.client.AxiomBridge;
import net.minecraft.client.Minecraft;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.client.event.ClientPlayerNetworkEvent;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.event.level.LevelEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.ModList;
import net.minecraftforge.fml.common.Mod;
import org.jetbrains.annotations.Nullable;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;

/**
 * SOFT, optional coexistence compat: Axiom editor + CameraOverhaul.
 *
 * <p><b>Root cause (javap-verified, see
 * {@code G:\MinecraftDecorMod\docs\research\AXIOM_CAMERA_SNAPBACK_HANDOFF.md}):</b> CameraOverhaul
 * ({@code mirsario.cameraoverhaul.mixins.modern.CameraMixin.OnCameraUpdate}, injected after
 * {@code Camera.setup}) re-writes {@code Camera.setRotation(yaw, pitch)} EVERY frame with
 * velocity-damped pitch/roll offsets ({@code CameraSystem}). In the Axiom editor the player entity
 * it reads is NOT the editor camera, so Axiom's look "tries to rotate but immediately snaps back".
 * FrontMine/DecorMod contribute nothing to this (zero per-tick rotation writes in either mod).</p>
 *
 * <p><b>This compat:</b> while the Axiom editor is active ({@link AxiomBridge#isAxiomUiOpen()},
 * reflective {@code EditorUI.isActive()} / {@code ContextMenuManager.isActive()}) AND CameraOverhaul
 * is installed, temporarily sets its live in-memory {@code CameraOverhaul.instance.config.enabled}
 * to {@code false} (javap-verified: {@code CameraSystem.OnCameraUpdate} then zeroes its offset
 * transform and early-returns, so its per-frame {@code setRotation} write-back becomes an identity
 * no-op). Restores {@code true} as soon as the editor closes, on logout or level unload — but ONLY
 * if this compat was the one that disabled it (a user-config {@code enabled:false} is never
 * re-enabled). The suppression is re-asserted every tick while the editor is open, so even a
 * config hot-reload cannot resurrect the snap-back mid-session. Nothing is ever written to disk.</p>
 *
 * <p><b>Hard soft-dependency contract:</b></p>
 * <ul>
 *   <li>ZERO compile-time references to {@code com.moulberry.axiom.*} or
 *       {@code mirsario.cameraoverhaul.*} — pure {@link MethodHandles#publicLookup()} reflection
 *       (all three members are public: static {@code instance}, {@code config}, {@code enabled}).</li>
 *   <li>Guarded by {@code ModList.isLoaded("axiom")} AND {@code ModList.isLoaded("cameraoverhaul")};
 *       if either is absent this class is fully inert and FrontMine behaves normally.</li>
 *   <li>FAIL-ONCE: any reflection/linkage error permanently disables the compat (single WARN, no
 *       spam, never crashes). An active suppression WE applied is best-effort restored before the
 *       latch (L-4), so a failure never leaves CameraOverhaul disabled without an owner. A null
 *       {@code instance} (client setup not run yet) is NOT a failure — it is retried next tick.</li>
 *   <li>No mixins on mod classes, no mixins.json changes, no mods.toml dependency entries.</li>
 * </ul>
 *
 * <p>Manual fallback (if this compat is ever disabled by a fail-once): set
 * {@code config/cameraoverhaul.json} → {@code "enabled": false}, or zero its factor fields.</p>
 */
@Mod.EventBusSubscriber(modid = PhysMod.MOD_ID, bus = Mod.EventBusSubscriber.Bus.FORGE, value = Dist.CLIENT)
public final class CameraOverhaulAxiomCompat {

    private static final String AXIOM_MOD_ID = "axiom";
    private static final String CAMERA_OVERHAUL_MOD_ID = "cameraoverhaul";
    private static final String CO_CLASS = "mirsario.cameraoverhaul.common.CameraOverhaul";
    private static final String CO_CONFIG_CLASS = "mirsario.cameraoverhaul.common.configuration.ConfigData";

    private static volatile boolean initialized = false;
    /** Both mods present AND reflection bound successfully. */
    private static volatile boolean available = false;
    /** Fail-once latch: any reflection/linkage error permanently disables the compat. */
    private static volatile boolean failed = false;

    @Nullable
    private static volatile MethodHandle instanceGetter = null;
    @Nullable
    private static volatile MethodHandle configGetter = null;
    @Nullable
    private static volatile MethodHandle enabledGetter = null;
    @Nullable
    private static volatile MethodHandle enabledSetter = null;

    /** True only while THIS compat disabled a previously-enabled CameraOverhaul (restore ownership). */
    private static boolean suppressedByUs = false;
    private static boolean loggedBinding = false;

    private CameraOverhaulAxiomCompat() {
    }

    @SubscribeEvent
    public static void onClientTick(final TickEvent.ClientTickEvent event) {
        if (event.phase != TickEvent.Phase.END || failed) {
            return;
        }
        final Minecraft mc = Minecraft.getInstance();
        if (mc.level == null || mc.player == null) {
            restoreIfOurs();
            return;
        }
        ensureInitialized();
        if (!available) {
            return;
        }
        final boolean axiomEditorActive = AxiomBridge.isAxiomUiOpen();
        try {
            final Object instance = invokeInstance();
            if (instance == null) {
                // CameraOverhaul client setup not finished yet — retry next tick (not a failure).
                restoreIfOurs();
                return;
            }
            final Object config = invokeConfig(instance);
            if (config == null) {
                restoreIfOurs();
                return;
            }
            final boolean enabled = invokeEnabledGet(config);
            if (axiomEditorActive) {
                if (enabled) {
                    invokeEnabledSet(config, false);
                    suppressedByUs = true;
                    PhysMod.LOGGER.debug("FrontMine compat: paused CameraOverhaul camera while Axiom editor is active");
                }
            } else if (suppressedByUs) {
                // Restore only if nobody else re-enabled it in the meantime.
                if (!enabled) {
                    invokeEnabledSet(config, true);
                }
                suppressedByUs = false;
                PhysMod.LOGGER.debug("FrontMine compat: restored CameraOverhaul after Axiom editor closed");
            }
        } catch (final Throwable t) {
            failOnce("runtime toggle error", t);
        }
    }

    @SubscribeEvent
    public static void onLogout(final ClientPlayerNetworkEvent.LoggingOut event) {
        restoreIfOurs();
    }

    @SubscribeEvent
    public static void onLevelUnload(final LevelEvent.Unload event) {
        if (event.getLevel().isClientSide()) {
            restoreIfOurs();
        }
    }

    /** Best-effort restore of a suppression WE applied; never throws, never re-enables a user config. */
    private static void restoreIfOurs() {
        if (!suppressedByUs) {
            return;
        }
        suppressedByUs = false;
        if (failed || !available) {
            return;
        }
        try {
            final Object instance = invokeInstance();
            if (instance == null) {
                return;
            }
            final Object config = invokeConfig(instance);
            if (config == null) {
                return;
            }
            if (!invokeEnabledGet(config)) {
                invokeEnabledSet(config, true);
                PhysMod.LOGGER.debug("FrontMine compat: restored CameraOverhaul (logout/unload)");
            }
        } catch (final Throwable t) {
            failOnce("restore error", t);
        }
    }

    private static void ensureInitialized() {
        if (initialized) {
            return;
        }
        synchronized (CameraOverhaulAxiomCompat.class) {
            if (initialized) {
                return;
            }
            try {
                if (!ModList.get().isLoaded(AXIOM_MOD_ID) || !ModList.get().isLoaded(CAMERA_OVERHAUL_MOD_ID)) {
                    // Either mod absent: compat stays permanently inert (zero overhead afterwards).
                    initialized = true;
                    return;
                }
                final MethodHandles.Lookup lookup = MethodHandles.publicLookup();
                final Class<?> coClass = Class.forName(CO_CLASS);
                final Class<?> cfgClass = Class.forName(CO_CONFIG_CLASS);
                instanceGetter = lookup.findStaticGetter(coClass, "instance", coClass)
                        .asType(MethodType.methodType(Object.class));
                configGetter = lookup.findGetter(coClass, "config", cfgClass)
                        .asType(MethodType.methodType(Object.class, Object.class));
                enabledGetter = lookup.findGetter(cfgClass, "enabled", boolean.class)
                        .asType(MethodType.methodType(boolean.class, Object.class));
                enabledSetter = lookup.findSetter(cfgClass, "enabled", boolean.class)
                        .asType(MethodType.methodType(void.class, Object.class, boolean.class));
                available = true;
                if (!loggedBinding) {
                    loggedBinding = true;
                    PhysMod.LOGGER.info("FrontMine compat: Axiom + CameraOverhaul detected — editor camera coexistence enabled (soft, reflection-only)");
                }
            } catch (final Throwable t) {
                failOnce("binding error", t);
            }
            initialized = true;
        }
    }

    private static void failOnce(final String stage, final Throwable t) {
        if (failed) {
            return;
        }
        // L-4: best-effort restore of a suppression WE applied BEFORE latching off — otherwise a
        // mid-session reflection failure would leave CameraOverhaul permanently disabled with no
        // owner left to restore it. Inline (never calls failOnce again, so no recursion); the very
        // handles that broke may fail here too — that is acceptable best-effort. Only re-enables a
        // currently-disabled config, so a user config change is still respected.
        if (suppressedByUs) {
            suppressedByUs = false;
            try {
                final Object instance = invokeInstance();
                final Object config = instance == null ? null : invokeConfig(instance);
                if (config != null && !invokeEnabledGet(config)) {
                    invokeEnabledSet(config, true);
                    PhysMod.LOGGER.debug("FrontMine compat: restored CameraOverhaul before fail-once latch");
                }
            } catch (final Throwable ignored) {
                // Best effort only — the compat is about to be permanently disabled anyway.
            }
        }
        failed = true;
        available = false;
        PhysMod.LOGGER.warn("FrontMine compat: Axiom/CameraOverhaul coexistence disabled permanently ({}): {}",
                stage, t.toString());
    }

    // Exact-invocation helpers (asType'd signatures: Object/boolean only — no mod types leak).

    @Nullable
    private static Object invokeInstance() throws Throwable {
        final MethodHandle h = instanceGetter;
        return h == null ? null : (Object) h.invokeExact();
    }

    @Nullable
    private static Object invokeConfig(final Object instance) throws Throwable {
        final MethodHandle h = configGetter;
        return h == null ? null : (Object) h.invokeExact(instance);
    }

    private static boolean invokeEnabledGet(final Object config) throws Throwable {
        final MethodHandle h = enabledGetter;
        return h != null && (boolean) h.invokeExact(config);
    }

    private static void invokeEnabledSet(final Object config, final boolean value) throws Throwable {
        final MethodHandle h = enabledSetter;
        if (h != null) {
            h.invokeExact(config, value);
        }
    }
}