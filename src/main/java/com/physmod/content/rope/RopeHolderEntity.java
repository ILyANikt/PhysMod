package com.physmod.content.rope;

import net.minecraft.world.phys.Vec3;

/**
 * Marker + anchor accessor for a rope holder BLOCK ENTITY, implemented by the autonomous
 * {@link RopeHolderBlockEntity} base AND the optional Create kinetic winch BE (which cannot extend
 * that base because it must extend Create's {@code KineticBlockEntity}). Carries no Create imports.
 *
 * <p>{@code RopeEndpoint.resolve} uses this to validate that a holder block still has its proper
 * block entity every tick (issue #1168 discipline) without depending on the concrete BE class, so
 * both the plain and the kinetic winch pass endpoint validation identically.
 */
public interface RopeHolderEntity {
    /** Anchor point of this holder in world coordinates (ship-aware, works on both sides). */
    Vec3 getAnchorWorld();
}