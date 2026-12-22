package com.physmod.lights.network;

import com.physmod.lights.data.LightSavedData;
import com.physmod.lights.model.LightAnchorType;
import com.physmod.lights.model.LightData;
import com.physmod.physics.compat.VsCompatProvider;
import com.physmod.util.EditorPermissions;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.phys.Vec3;
import net.minecraftforge.network.NetworkEvent;
import org.jetbrains.annotations.Nullable;
import org.joml.Vector3d;
import org.valkyrienskies.core.api.ships.LoadedServerShip;

import java.util.UUID;
import java.util.function.Supplier;

/**
 * C2S: Creative-only teleport request to a light's live world position (resolving {@code STATIC},
 * {@code VS_SHIP} via {@code shipToWorld}, and {@code FOLLOW}/{@code FLASHLIGHT} target entities).
 */
public record C2STeleportToLightPacket(String lightId) {

    public static void encode(final C2STeleportToLightPacket msg, final FriendlyByteBuf buf) {
        buf.writeUtf(msg.lightId == null ? "" : msg.lightId, LightData.MAX_ID_LEN);
    }

    public static C2STeleportToLightPacket decode(final FriendlyByteBuf buf) {
        return new C2STeleportToLightPacket(buf.readUtf(LightData.MAX_ID_LEN));
    }

    public static void handle(final C2STeleportToLightPacket msg, final Supplier<NetworkEvent.Context> ctx) {
        final NetworkEvent.Context context = ctx.get();
        context.enqueueWork(() -> {
            final ServerPlayer sender = context.getSender();
            if (!EditorPermissions.canUseEditor(sender) || msg.lightId == null || msg.lightId.isBlank()) {
                return;
            }
            final ServerLevel level = sender.serverLevel();
            final LightData light = LightSavedData.get(level).get(msg.lightId);
            if (light == null) {
                return;
            }
            final Vec3 dest = resolveServerWorldPos(level, light, sender);
            if (dest != null && Double.isFinite(dest.x) && Double.isFinite(dest.y) && Double.isFinite(dest.z)) {
                sender.teleportTo(level, dest.x, dest.y, dest.z, sender.getYRot(), sender.getXRot());
            }
        });
        context.setPacketHandled(true);
    }

    /** Resolves a light's current world position on the server (used by both TP packet and {@code /fm light tp}). */
    @Nullable
    public static Vec3 resolveServerWorldPos(
            final ServerLevel level,
            final LightData light,
            @Nullable final Entity fallbackSelf
    ) {
        if (light.anchorType() == LightAnchorType.VS_SHIP && light.shipId() >= 0L) {
            final LoadedServerShip ship = VsCompatProvider.get().lookupLoadedShipById(level, light.shipId());
            if (ship == null) {
                return null; // S7: never teleport to raw shipyard coords when the ship is unloaded
            }
            final Vector3d w = ship.getTransform().getShipToWorld()
                    .transformPosition(light.x(), light.y(), light.z(), new Vector3d());
            if (w.isFinite()) {
                return new Vec3(w.x, w.y, w.z);
            }
            return null;
        }
        if (light.anchorType() == LightAnchorType.FOLLOW || light.anchorType() == LightAnchorType.FLASHLIGHT) {
            final String target = light.target() == null ? "" : light.target().trim();
            if (target.isEmpty() || "@self".equalsIgnoreCase(target) || "@s".equalsIgnoreCase(target)) {
                if (fallbackSelf != null) {
                    return fallbackSelf.position().add(light.offsetX(), light.offsetY(), light.offsetZ());
                }
            } else if (target.regionMatches(true, 0, "tag:", 0, 4)) {
                final String tag = target.substring(4);
                for (final Entity e : level.getAllEntities()) {
                    if (e.getTags().contains(tag)) {
                        return e.position().add(light.offsetX(), light.offsetY(), light.offsetZ());
                    }
                }
            } else {
                try {
                    final Entity e = level.getEntity(UUID.fromString(target));
                    if (e != null) {
                        return e.position().add(light.offsetX(), light.offsetY(), light.offsetZ());
                    }
                } catch (final IllegalArgumentException ignored) {
                    for (final ServerPlayer p : level.players()) {
                        if (p.getGameProfile().getName().equalsIgnoreCase(target)) {
                            return p.position().add(light.offsetX(), light.offsetY(), light.offsetZ());
                        }
                    }
                }
            }
            return null;
        }
        return new Vec3(light.x(), light.y(), light.z());
    }
}
