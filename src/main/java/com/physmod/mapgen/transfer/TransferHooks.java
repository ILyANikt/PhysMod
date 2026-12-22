package com.physmod.mapgen.transfer;

import com.physmod.PhysMod;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.Mirror;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.phys.AABB;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Ordered registry + dispatch for {@link SubsystemTransferHook}s (mapgen 13.5 PART L2 SPI).
 *
 * <p>Hooks register once at common setup ({@link #register}); dispatch runs them in <b>registration
 * order</b> (deterministic). Each hook is isolated behind a <b>fail-once</b> guard: the first time a
 * hook throws it is disabled for the session and logged a single time, so a broken compat can never
 * stall capture/place/clear for the other subsystems. All dispatch is server-thread and null-safe.
 *
 * <p>The per-hook capture snapshot is stored under {@code hook.id()} inside the template's
 * {@code Transfer} CompoundTag ({@code MapTemplate.transferTag()}); place dispatch hands each hook back
 * its own sub-tag. This class imports no Create / VS2 / client types — it is pure SPI plumbing.
 */
public final class TransferHooks {

    /** Registration-ordered active hooks (id-deduped). */
    private static final List<SubsystemTransferHook> HOOKS = new ArrayList<>();
    /** Ids seen (active or disabled) — keeps register idempotent and ordering stable. */
    private static final Set<String> SEEN = new LinkedHashSet<>();
    /** Fail-once: hooks that threw are disabled for the session (never retried, logged once). */
    private static final Set<String> DISABLED = new LinkedHashSet<>();

    private TransferHooks() {
    }

    /**
     * Registers a hook (idempotent per {@link SubsystemTransferHook#id()}). A null hook, a blank id, a
     * duplicate id, or an id already fail-once-disabled is rejected. Call at common setup.
     */
    public static synchronized void register(@Nullable final SubsystemTransferHook hook) {
        if (hook == null) {
            return;
        }
        final String id = hook.id();
        if (id == null || id.isBlank() || SEEN.contains(id)) {
            return;
        }
        SEEN.add(id);
        if (DISABLED.contains(id)) {
            return;
        }
        HOOKS.add(hook);
        PhysMod.LOGGER.debug("[Mapgen] Transfer hook registered: '{}'", id);
    }

    /** Registration-ordered view of the active hooks (headless-test / diagnostics). */
    public static synchronized List<SubsystemTransferHook> activeHooks() {
        return Collections.unmodifiableList(new ArrayList<>(HOOKS));
    }

    /** True when the hook id is currently active (not fail-once-disabled). */
    public static synchronized boolean isActive(final String id) {
        for (final SubsystemTransferHook h : HOOKS) {
            if (h.id().equals(id)) {
                return true;
            }
        }
        return false;
    }

    /** Drops all hooks + fail-once state (headless tests / full reset). */
    public static synchronized void reset() {
        HOOKS.clear();
        SEEN.clear();
        DISABLED.clear();
    }

    // ------------------------------------------------------------------
    // Dispatch
    // ------------------------------------------------------------------

    /**
     * Capture dispatch (BEFORE {@code fillFromWorld}). Each active hook writes into its own sub-tag; a
     * non-empty sub-tag is stored under {@code hook.id()} in {@code outTransferTag}. Fail-once per hook.
     */
    public static void capture(final ServerLevel level, final List<AABB> bounds, final CompoundTag outTransferTag) {
        if (bounds == null || outTransferTag == null) {
            return;
        }
        for (final SubsystemTransferHook hook : snapshot()) {
            final CompoundTag sub = new CompoundTag();
            try {
                hook.onCapture(level, bounds, sub);
            } catch (final Throwable t) {
                failOnce(hook, "capture", t);
                continue;
            }
            if (!sub.isEmpty()) {
                outTransferTag.put(hook.id(), sub);
            }
        }
    }

    /**
     * Capture-complete dispatch (AFTER {@code fillFromWorld}, v0.1.55 M-7): hooks restore the SOURCE
     * world they temporarily materialized in {@link #capture} (Create re-assembles its disassembled
     * source controllers). Fail-once per hook, same isolation as the other phases.
     */
    public static void captureComplete(final ServerLevel level, final List<AABB> bounds) {
        if (bounds == null) {
            return;
        }
        for (final SubsystemTransferHook hook : snapshot()) {
            try {
                hook.onCaptureComplete(level, bounds);
            } catch (final Throwable t) {
                failOnce(hook, "captureComplete", t);
            }
        }
    }

    /** Place dispatch (AFTER static paste + finalize). Each hook receives its own capture sub-tag. */
    public static void place(final ServerLevel level, final BlockPos origin, final Rotation rotation,
                             final Mirror mirror, final CompoundTag transferTag, final String mapId) {
        if (origin == null) {
            return;
        }
        final CompoundTag tag = transferTag == null ? new CompoundTag() : transferTag;
        for (final SubsystemTransferHook hook : snapshot()) {
            try {
                hook.onPlace(level, origin, rotation, mirror, tag.getCompound(hook.id()), mapId);
            } catch (final Throwable t) {
                failOnce(hook, "place", t);
            }
        }
    }

    /** Clear dispatch (AFTER nodes removed + deregistered). */
    public static void clear(final ServerLevel level, final List<AABB> clearedHulls, final String mapId) {
        if (clearedHulls == null) {
            return;
        }
        for (final SubsystemTransferHook hook : snapshot()) {
            try {
                hook.onClear(level, clearedHulls, mapId);
            } catch (final Throwable t) {
                failOnce(hook, "clear", t);
            }
        }
    }

    // ------------------------------------------------------------------
    // Internals
    // ------------------------------------------------------------------

    /** Copy of the active list so a fail-once removal mid-dispatch is safe. */
    private static synchronized List<SubsystemTransferHook> snapshot() {
        return new ArrayList<>(HOOKS);
    }

    private static synchronized void failOnce(final SubsystemTransferHook hook, final String phase, final Throwable t) {
        final String id = hook.id();
        HOOKS.remove(hook);
        if (DISABLED.add(id)) {
            PhysMod.LOGGER.warn("[Mapgen] Transfer hook '{}' disabled after {} failure (fail-once): {}",
                    id, phase, t.toString());
        }
    }
}
