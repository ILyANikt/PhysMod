package com.physmod.loot.network;

import com.physmod.config.PhysModServerConfig;
import com.physmod.loot.LootShipHelper;
import com.physmod.loot.entity.LootSpotEntity;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraftforge.network.NetworkEvent;

import java.util.function.Supplier;

/**
 * C2S request to pick up an active {@link LootSpotEntity}. Fully server-validated:
 * alive/non-spectator sender, entity alive &amp; active, world-space distance (VS2-aware) within
 * {@code pickupRange + 1.25}, look angle within 28°, line-of-sight clip (0.15 block surface
 * tolerance), and server-side focus charge time ({@code effectiveChargeTicks - 3} jitter margin).
 */
public record C2SPickupLootSpotPacket(int entityId) {

    private static final double RANGE_TOLERANCE = 1.25;
    private static final double MIN_LOOK_DOT = Math.cos(Math.toRadians(28.0));
    private static final double LOS_SURFACE_TOLERANCE_SQR = 0.15 * 0.15;
    private static final int CHARGE_JITTER_MARGIN_TICKS = 3;

    public static void encode(final C2SPickupLootSpotPacket msg, final FriendlyByteBuf buf) {
        buf.writeVarInt(msg.entityId);
    }

    public static C2SPickupLootSpotPacket decode(final FriendlyByteBuf buf) {
        return new C2SPickupLootSpotPacket(buf.readVarInt());
    }

    public static void handle(final C2SPickupLootSpotPacket msg, final Supplier<NetworkEvent.Context> ctx) {
        final NetworkEvent.Context context = ctx.get();
        context.enqueueWork(() -> {
            final ServerPlayer sender = context.getSender();
            if (sender == null || !sender.isAlive() || sender.isSpectator() || msg.entityId < 0) {
                return;
            }

            final ServerLevel level = sender.serverLevel();
            if (!(level.getEntity(msg.entityId) instanceof LootSpotEntity spot)
                    || !spot.isAlive()
                    || !spot.isSpotActive()) {
                return;
            }

            // 1) World-space distance check (VS2 shipToWorld aware)
            final Vec3 eye = sender.getEyePosition();
            final Vec3 spotWorld = LootShipHelper.getWorldCenterPos(level, spot);
            final double maxRange = PhysModServerConfig.getLootPickupRange() + RANGE_TOLERANCE;
            if (eye.distanceToSqr(spotWorld) > maxRange * maxRange) {
                return;
            }

            // 2) Look-angle check (within 28 degrees)
            final Vec3 toSpot = spotWorld.subtract(eye);
            final double dist = toSpot.length();
            if (dist > 1.0e-5) {
                final Vec3 dir = toSpot.scale(1.0 / dist);
                final Vec3 look = sender.getLookAngle().normalize();
                if (dir.dot(look) < MIN_LOOK_DOT) {
                    return;
                }
            }

            // 3) Line-of-sight check (cannot loot through solid walls; 0.15 block tolerance for surface placement)
            final BlockHitResult clip = level.clip(new ClipContext(
                    eye,
                    spotWorld,
                    ClipContext.Block.COLLIDER,
                    ClipContext.Fluid.NONE,
                    sender
            ));
            if (clip.getType() == HitResult.Type.BLOCK
                    && clip.getLocation().distanceToSqr(spotWorld) > LOS_SURFACE_TOLERANCE_SQR) {
                return;
            }

            // 4) Server-side gaze charge verification
            final int requiredCharge = spot.getEffectiveChargeTicks();
            if (requiredCharge > 0) {
                final LootNetwork.FocusState focus = LootNetwork.getFocus(sender.getUUID());
                if (focus == null || focus.entityId() != msg.entityId) {
                    return;
                }
                final long elapsed = level.getGameTime() - focus.startGameTime();
                if (elapsed < Math.max(0, requiredCharge - CHARGE_JITTER_MARGIN_TICKS)) {
                    return;
                }
            }

            // 5) Award item; always clear focus on pickup attempt so client/server focus state never
            //    diverges on failure (inventory_full) and instant-respawn spots require fresh charge (W2).
            spot.tryPickup(sender);
            LootNetwork.clearFocus(sender.getUUID());
        });
        context.setPacketHandled(true);
    }
}
