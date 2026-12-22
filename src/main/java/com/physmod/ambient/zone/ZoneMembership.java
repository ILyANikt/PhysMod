package com.physmod.ambient.zone;

import net.minecraft.world.entity.player.Player;
import net.minecraft.world.phys.Vec3;

/**
 * Zone membership rule (matches the original CustomAmbient): a player belongs to a zone when their
 * <b>feet position</b> is contained in the zone's cuboid ({@link net.minecraft.world.phys.AABB#contains}).
 *
 * <p>{@link Player#position()} is the feet position in vanilla, so no offset is applied. Using feet
 * (rather than eyes or the AABB center) keeps membership stable while looking around and matches the
 * "stand inside the region" intuition for mapmakers.
 */
public final class ZoneMembership {

    private ZoneMembership() {
    }

    /** Feet position of the player (the membership sample point). */
    public static Vec3 feet(final Player player) {
        return player.position();
    }

    public static boolean contains(final ZoneSet zones, final Player player) {
        return zones != null && zones.contains(feet(player));
    }
}