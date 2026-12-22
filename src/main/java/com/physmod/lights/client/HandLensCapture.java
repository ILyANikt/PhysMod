package com.physmod.lights.client;

import net.minecraft.world.phys.Vec3;

import java.util.HashMap;
import java.util.Map;

/**
 * Client-only per-frame registry of the REAL rendered flashlight front-lens world position and
 * barrel forward direction, captured from the live item-render {@code PoseStack} (arm pose +
 * vanilla hand offset + the item's JSON display transform) by
 * {@code com.physmod.mixin.lights.ItemInHandRendererLensCaptureMixin}.
 *
 * <p>Entries are keyed by {@code (entityId, offhand)} and stamped with the render frame so stale
 * positions from a previous frame can never be reused. {@link #beginFrame()} is invoked at the
 * start of each level render (before entities draw); the beacon renderer reads entries later in
 * the same frame (AFTER_PARTICLES).
 *
 * <p>All access happens on the render thread; no synchronization is required.
 */
public final class HandLensCapture {

    /** World-space lens center + normalized world-space barrel forward (model -Z). */
    public record Lens(Vec3 worldPos, Vec3 worldForward, long frame) {
    }

    private static final Map<Long, Lens> LENSES = new HashMap<>();
    private static long currentFrame = 0L;

    private HandLensCapture() {
    }

    /** Called once per level render, before entity drawing, to expire previous-frame captures. */
    public static void beginFrame() {
        currentFrame++;
        LENSES.clear();
    }

    public static void put(final int entityId, final boolean offhand, final Vec3 worldPos, final Vec3 worldForward) {
        LENSES.put(key(entityId, offhand), new Lens(worldPos, worldForward, currentFrame));
    }

    /** Returns the current-frame capture, or {@code null} if the lens was not rendered this frame. */
    public static Lens get(final int entityId, final boolean offhand) {
        final Lens lens = LENSES.get(key(entityId, offhand));
        return lens != null && lens.frame() == currentFrame ? lens : null;
    }

    public static void clear() {
        LENSES.clear();
    }

    private static long key(final int entityId, final boolean offhand) {
        return (((long) entityId) << 1) | (offhand ? 1L : 0L);
    }
}