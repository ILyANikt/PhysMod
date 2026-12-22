package com.physmod.physics.punch;

import com.physmod.config.PhysModServerConfig;
import com.physmod.physics.VsBridge;
import com.physmod.physics.handle.HandleHoldController;
import com.physmod.registry.ModAttributes;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.entity.ai.attributes.AttributeInstance;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;
import org.joml.Vector3d;
import org.valkyrienskies.core.api.ships.LoadedServerShip;
import org.valkyrienskies.core.api.ships.LoadedShip;
import org.valkyrienskies.core.api.ships.properties.ShipInertiaData;
import org.valkyrienskies.mod.common.VSGameUtilsKt;

import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.UUID;

/**
 * Server-side PUNCH mechanic: empty-hand left click shoves a Valkyrien Skies physical object.
 *
 * <p>Flow (see {@code docs/mechanics/PUNCH.md}):
 * <ol>
 *   <li>Forge {@code PlayerInteractEvent.LeftClickBlock} (action START) fires on the server when the
 *       client's {@code START_DESTROY_BLOCK} packet arrives. No custom C2S packet is needed: the
 *       event carries the clicked shipyard {@code BlockPos} + face, and the exact world hit point is
 *       recovered with a server-side raycast ({@code player.pick}). VS2 replaces {@code Level.clip}
 *       in its COMMON mixin config ({@code feature.clip_replace.MixinLevel}), so the server raycast
 *       projects into the shipyard just like the client one.</li>
 *   <li>Gates: SNEAKING only ({@code player.isShiftKeyDown()} — P6 round 3: shift+LMB shoves, a
 *       plain left click is vanilla breaking and never moves the object), empty main hand only
 *       (tools break blocks normally), no active HANDLE hold (and a short grace window after
 *       releasing one, so the release click does not punch), {@code onGround || inWater || flying ||
 *       onClimbable}, per-player tick cooldown, and never punch the ship you stand on.</li>
 *   <li>Direction = normalized look angle (world axes); if {@code dir.y < 0} only the Y component is
 *       multiplied by the downward multiplier (0.175) — the vector is deliberately NOT renormalized
 *       afterwards, matching the original (downward punches are weaker).</li>
 *   <li>Effective mass is computed in the ship body frame (hit point via {@code worldToShip},
 *       direction via inverse ship-to-world rotation without scaling, inertia tensor about the COM),
 *       then {@code strength = punchCurve(effectiveMass) * configMultiplier * PUNCH_STRENGTH attribute}.</li>
 *   <li>Impulse (N*s) = worldDir * strength, applied through the compat layer
 *       ({@link VsBridge#applyWorldImpulseToModelPos}) at the shipyard hit position — works on both
 *       VS 2.3 and 2.4. VS2 wakes the body when a force is applied through these paths.</li>
 *   <li>Newton's 3rd law: standing on a DIFFERENT ship → opposite impulse on that ship at the
 *       player's position, scalar = min(curve(target), curve(standing)) * multiplier * attribute
 *       * {@code punch.thirdLawFactor} (default 0.0 → reaction disabled per user request).
 *       There is NO velocity kick on the player itself: the old micro-recoil path (and its
 *       {@code punch.recoilEnabled} config key) was REMOVED entirely (P4) — a stale config file
 *       with the old {@code recoilEnabled = true} default must not be able to push the player
 *       back. Punching never modifies the player's velocity.</li>
 * </ol>
 *
 * <p>The Forge event is intentionally NOT cancelled: a single SNEAK click applies the punch while
 * vanilla breaking progress starts (and resets on release); holding the button keeps vanilla block
 * breaking, so constructions can still be dismantled. Without shift the handler is a no-op and the
 * click is pure vanilla breaking (P6). The 3-tick cooldown prevents impulse spam.
 *
 * <p>Threading: everything here runs on the Minecraft server thread only (Forge events + server tick).
 * The cooldown map is a plain {@link HashMap} confined to that thread; entries are removed on logout
 * and the whole map is cleared on server start, so it never grows beyond the online player count.
 */
public final class PunchHandler {
    /** Degenerate look-direction guard. */
    private static final double MIN_DIR_LENGTH_SQ = 1.0e-12;

    /** Server-thread-only per-player punch cooldowns (UUID -> remaining ticks). */
    private static final Map<UUID, Integer> COOLDOWNS = new HashMap<>();

    private PunchHandler() {
    }

    /**
     * Attempts a punch. Called from the server-side {@code LeftClickBlock} (START) handler.
     * Never throws into the event bus; every failure path is a silent no-op.
     *
     * @param player   the punching player (server side)
     * @param eventPos block position reported by the click event (may be a shipyard position)
     * @param face     clicked block face (used only for the fallback hit point)
     */
    public static void tryPunch(final ServerPlayer player, final BlockPos eventPos, final Direction face) {
        final ServerLevel level = player.serverLevel();

        // --- Gates -------------------------------------------------------------------------------
        if (player.isSpectator()) {
            return;
        }
        // P6 (round 3): the shove impulse is SNEAK-ONLY (shift + left click). A plain left click
        // keeps vanilla block breaking and must NOT move the physical object / ship — before this
        // gate every empty-hand break attempt also punched the construction.
        if (!player.isShiftKeyDown()) {
            return;
        }
        // Empty hand only: tools keep vanilla block breaking.
        if (!player.getMainHandItem().isEmpty()) {
            return;
        }
        // HANDLE interplay: an active hold — or the attack-key click that just released one — must
        // not punch (both mechanics share the empty-hand attack input). Normal punches are unaffected.
        if (HandleHoldController.hasActiveHold(player) || HandleHoldController.isReleasePunchSuppressed(player)) {
            return;
        }
        if (!(player.onGround() || player.isInWater() || player.getAbilities().flying || player.onClimbable())) {
            return;
        }
        final UUID uuid = player.getUUID();
        if (COOLDOWNS.getOrDefault(uuid, 0) > 0) {
            return;
        }

        // --- Resolve target block + world hit point ----------------------------------------------
        final double reach = player.getBlockReach();
        BlockPos targetPos = null;
        Vec3 worldHit = null;

        // Preferred: fresh server raycast (VS2's common Level.clip mixin projects it into the shipyard).
        final HitResult pick = player.pick(reach, 0.0F, false);
        if (pick instanceof BlockHitResult blockHit && VsBridge.isInShipyard(level, blockHit.getBlockPos())) {
            targetPos = blockHit.getBlockPos();
            worldHit = blockHit.getLocation();
        } else if (VsBridge.isInShipyard(level, eventPos)) {
            // Fallback: the event position itself (client raycast at click time). Approximate the hit
            // point as the clicked face center and validate the distance server-side.
            targetPos = eventPos;
            worldHit = Vec3.atCenterOf(eventPos).add(Vec3.atLowerCornerOf(face.getNormal()).scale(0.5));
            final double maxDist = reach + 1.0;
            if (player.getEyePosition().distanceToSqr(worldHit) > maxDist * maxDist) {
                return;
            }
        }
        if (targetPos == null || worldHit == null || !level.hasChunkAt(targetPos)) {
            return;
        }

        final LoadedServerShip ship = VsBridge.getLoadedServerShipAt(level, targetPos).orElse(null);
        if (ship == null || ship.isStatic()) {
            return; // not a physical object, or immovable
        }

        // Never punch the ship you are standing on (original gate).
        final LoadedShip mounted = VSGameUtilsKt.getShipMountedTo(player);
        if (mounted != null && mounted.getId() == ship.getId()) {
            return;
        }

        // --- Direction (world axes) ----------------------------------------------------------------
        final Vec3 look = player.getLookAngle();
        final Vector3d worldDir = new Vector3d(look.x, look.y, look.z);
        if (!worldDir.isFinite() || worldDir.lengthSquared() < MIN_DIR_LENGTH_SQ) {
            return;
        }
        worldDir.normalize();
        if (worldDir.y < 0.0) {
            worldDir.y *= PhysModServerConfig.getPunchDownwardMultiplier();
        }

        // --- Effective mass in the ship body frame ---------------------------------------------------
        final Vector3d localHit = VsBridge.toShipPosition(ship, new Vector3d(worldHit.x, worldHit.y, worldHit.z));
        final Vector3d posRelCom = new Vector3d(localHit).sub(ship.getTransform().getPositionInShip());
        // Pure rotation (no scaling) so the direction stays a unit-ish vector on scaled ships.
        final Vector3d localDir = ship.getTransform().getShipToWorldRotation()
                .transformInverse(worldDir, new Vector3d());

        final ShipInertiaData inertia = ship.getInertiaData();
        final double inverseNormalMass = PunchMath.getInverseNormalMass(
                posRelCom, localDir, inertia.getMass(), inertia.getMomentOfInertiaTensor());
        final double effectiveMass = Double.isFinite(inverseNormalMass) && inverseNormalMass > 0.0
                ? 1.0 / inverseNormalMass
                : 0.0;

        // --- Strength --------------------------------------------------------------------------------
        final AttributeInstance attribute = player.getAttribute(ModAttributes.PUNCH_STRENGTH.get());
        final double attributeStrength = attribute != null
                ? attribute.getValue()
                : PhysModServerConfig.getPunchBaseStrength();
        final double multiplier = PhysModServerConfig.getPunchStrengthMultiplier();
        final double strength = PunchMath.computeStrength(effectiveMass, multiplier, attributeStrength);
        if (strength == 0.0) {
            return;
        }

        // --- Apply impulse through the compat layer (works on VS 2.3 and 2.4) -------------------------
        // worldDir keeps the downward-scaled magnitude (original semantics); posInShipyard = model hit.
        final Vector3d impulse = new Vector3d(worldDir).mul(strength);
        VsBridge.applyWorldImpulseToModelPos(level, ship.getId(), impulse, localHit);

        level.playSound(null, worldHit.x, worldHit.y, worldHit.z,
                SoundEvents.PLAYER_ATTACK_STRONG, SoundSource.PLAYERS, 1.0F, 1.0F);

        // --- Newton's 3rd law: opposite impulse on the ship under the player ---------------------------
        // Scaled by punch.thirdLawFactor (default 0.0 = reaction disabled per user request); skip the
        // whole standing-ship resolution when the factor is zero.
        final double thirdLawFactor = PhysModServerConfig.getPunchThirdLawFactor();
        if (thirdLawFactor > 0.0) {
            final LoadedServerShip standingShip = resolveStandingShip(level, mounted);
            if (standingShip != null && standingShip.getId() != ship.getId() && !standingShip.isStatic()) {
                applyReaction(level, player, standingShip, worldDir, effectiveMass, multiplier, attributeStrength, thirdLawFactor);
            }
        }

        // --- P4: NO reaction on the player ---------------------------------------------------------
        // The old heavy-target micro-recoil (setDeltaMovement kick + hurtMarked) was removed
        // entirely: punching must never push the player back, and a stale config file carrying the
        // original recoilEnabled=true default must not be able to re-enable it. The only optional
        // reaction left is the ship-under-player impulse above (thirdLawFactor, default 0 = off).

        // --- Cooldown (consumed only on a successful punch) ---------------------------------------------
        final int cooldownTicks = PhysModServerConfig.getPunchCooldownTicks();
        if (cooldownTicks > 0) {
            COOLDOWNS.put(uuid, cooldownTicks);
        }
    }

    /** Decrements all per-player cooldowns by one. Call once per server tick (END phase). */
    public static void tickCooldowns() {
        if (COOLDOWNS.isEmpty()) {
            return;
        }
        final Iterator<Map.Entry<UUID, Integer>> iterator = COOLDOWNS.entrySet().iterator();
        while (iterator.hasNext()) {
            final Map.Entry<UUID, Integer> entry = iterator.next();
            final int remaining = entry.getValue() - 1;
            if (remaining <= 0) {
                iterator.remove();
            } else {
                entry.setValue(remaining);
            }
        }
    }

    /** Cleanup on player logout (prevents stale entries). */
    public static void onPlayerLogout(final UUID uuid) {
        COOLDOWNS.remove(uuid);
    }

    /** Clears all state on server start / world switch (singleplayer, LAN). */
    public static void reset() {
        COOLDOWNS.clear();
    }

    @Nullable
    private static LoadedServerShip resolveStandingShip(final ServerLevel level, @Nullable final LoadedShip mounted) {
        if (mounted == null) {
            return null;
        }
        if (mounted instanceof LoadedServerShip loadedServerShip) {
            return loadedServerShip;
        }
        return VsBridge.getLoadedServerShipById(level, mounted.getId()).orElse(null);
    }

    /**
     * Reaction impulse on the ship the player stands on: opposite direction, applied at the player's
     * feet (converted to that ship's model space), scalar = min(curve(target), curve(standing)) times
     * multiplier, attribute and {@code thirdLawFactor} — the original 3rd-law formula scaled by the
     * config factor (default 0.0 disables the reaction entirely; the caller skips this method then).
     */
    private static void applyReaction(
            final ServerLevel level,
            final ServerPlayer player,
            final LoadedServerShip standingShip,
            final Vector3d worldDir,
            final double targetEffectiveMass,
            final double multiplier,
            final double attributeStrength,
            final double thirdLawFactor
    ) {
        final Vector3d playerWorldPos = new Vector3d(player.getX(), player.getY(), player.getZ());
        final Vector3d localStandHit = VsBridge.toShipPosition(standingShip, playerWorldPos);
        final Vector3d standPosRelCom = new Vector3d(localStandHit)
                .sub(standingShip.getTransform().getPositionInShip());
        final Vector3d standLocalDir = standingShip.getTransform().getShipToWorldRotation()
                .transformInverse(new Vector3d(worldDir).negate(), new Vector3d());

        final ShipInertiaData standInertia = standingShip.getInertiaData();
        final double standInverseNormalMass = PunchMath.getInverseNormalMass(
                standPosRelCom, standLocalDir, standInertia.getMass(), standInertia.getMomentOfInertiaTensor());
        final double standEffectiveMass = Double.isFinite(standInverseNormalMass) && standInverseNormalMass > 0.0
                ? 1.0 / standInverseNormalMass
                : 0.0;

        final double reactionScalar = Math.min(
                PunchMath.punchCurve(targetEffectiveMass),
                PunchMath.punchCurve(standEffectiveMass)) * multiplier * attributeStrength * thirdLawFactor;
        if (!Double.isFinite(reactionScalar) || reactionScalar == 0.0) {
            return;
        }
        final Vector3d reactionImpulse = new Vector3d(worldDir).mul(-reactionScalar);
        VsBridge.applyWorldImpulseToModelPos(level, standingShip.getId(), reactionImpulse, localStandHit);
    }
}