package com.physmod.compat;

import net.minecraftforge.fml.ModList;
import org.jetbrains.annotations.Nullable;

import java.lang.reflect.Method;
import java.util.List;

/**
 * Zero-dependency client-side compatibility bridge for Vic's Point Blank ({@code pointblank}).
 *
 * <p>Point Blank's {@code DefaultRenderTypeProvider.createMuzzleFlashRenderType} and
 * {@code createReticleRenderType} leave {@code writeMaskState} at {@code COLOR_DEPTH_WRITE} on
 * translucent quads with no alpha discard, which writes solid flat rectangles into {@code HandDepth}.
 * Detecting active muzzle flash effects / firing / ADS lets {@link com.physmod.lights.client.LightRenderer}
 * skip {@code HandDepth} on those frames so deferred lights never illuminate the transparent square
 * around a Point Blank muzzle flash or optic reticle.</p>
 */
public final class PointBlankCompat {

    private static final boolean LOADED = ModList.get().isLoaded("pointblank");
    private static boolean resolved;
    @Nullable
    private static Method mGetMainHeldState;
    @Nullable
    private static Method mGetMuzzleFlashEffects;
    @Nullable
    private static Method mIsFiring;
    @Nullable
    private static Method mIsAiming;

    private PointBlankCompat() {
    }

    /**
     * Returns {@code true} when the local player is holding a Point Blank gun that currently has an
     * active muzzle flash effect or is actively firing (prevents the translucent muzzle flash quad's
     * depth write from being lit by deferred lights or treated as solid hand geometry).
     * Does NOT trigger during passive ADS so held guns stay properly masked in front of fog.
     */
    public static boolean shouldSkipHandDepth() {
        if (!LOADED) {
            return false;
        }
        if (!resolved) {
            resolved = true;
            try {
                final Class<?> stateCls = Class.forName("com.vicmatskiv.pointblank.client.GunClientState");
                mGetMainHeldState = stateCls.getMethod("getMainHeldState");
                mGetMuzzleFlashEffects = stateCls.getMethod("getMuzzleFlashEffects");
                mIsFiring = stateCls.getMethod("isFiring");
                mIsAiming = stateCls.getMethod("isAiming");
            } catch (final Throwable ignored) {
                mGetMainHeldState = null;
            }
        }
        final Method getState = mGetMainHeldState;
        if (getState == null) {
            return false;
        }
        try {
            final Object state = getState.invoke(null);
            if (state == null) {
                return false;
            }
            if (mIsFiring != null && Boolean.TRUE.equals(mIsFiring.invoke(state))) {
                return true;
            }
            if (mGetMuzzleFlashEffects != null) {
                final Object listObj = mGetMuzzleFlashEffects.invoke(state);
                if (listObj instanceof List<?> list && !list.isEmpty()) {
                    return true;
                }
            }
        } catch (final Throwable ignored) {
        }
        return false;
    }
}
