package com.physmod.ambient.network;

import com.physmod.ambient.content.SoundPlayerBlockEntity;
import com.physmod.ambient.zone.AmbientZone;
import com.physmod.config.PhysModServerConfig;
import net.minecraft.core.BlockPos;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.phys.AABB;
import net.minecraftforge.network.NetworkEvent;

import java.util.function.Supplier;

/**
 * C2S: add or cut a cuboid on a Sound Player's zone set (validated server-side). Used by the GUI
 * "clear zones" action; the wand itself mutates the BE directly in {@code useOn} (no C2S round-trip).
 *
 * <p>{@code remove=true} cuts the box; a <b>degenerate</b> box (zero extent on every axis, e.g.
 * {@code new AABB(0,0,0,0,0,0)}) is the sentinel for "clear all zones".
 */
public record C2SWandAreaPacket(BlockPos pos, AABB area, boolean remove) {

    public static void encode(final C2SWandAreaPacket packet, final FriendlyByteBuf buf) {
        buf.writeBlockPos(packet.pos);
        writeAabb(buf, packet.area);
        buf.writeBoolean(packet.remove);
    }

    public static C2SWandAreaPacket decode(final FriendlyByteBuf buf) {
        final BlockPos pos = buf.readBlockPos();
        final AABB area = readAabb(buf);
        final boolean remove = buf.readBoolean();
        return new C2SWandAreaPacket(pos, area, remove);
    }

    public static void handle(final C2SWandAreaPacket packet, final Supplier<NetworkEvent.Context> contextSupplier) {
        final NetworkEvent.Context context = contextSupplier.get();
        context.enqueueWork(() -> {
            final ServerPlayer sender = context.getSender();
            if (sender == null) {
                return;
            }
            final SoundPlayerBlockEntity be = AmbientNetwork.validateEditable(sender, packet.pos);
            if (be == null || !AmbientNetwork.tryEdit(sender)) {
                return;
            }
            final AABB area = packet.area;
            if (!isFinite(area)) {
                return;
            }
            final boolean clearAll = packet.remove
                    && area.getXsize() == 0.0 && area.getYsize() == 0.0 && area.getZsize() == 0.0;
            if (clearAll) {
                be.getZoneSet().clear();
                be.markChanged();
                return;
            }
            final int maxSpan = PhysModServerConfig.getAmbientPlayMaxZoneSpan();
            if (area.getXsize() > maxSpan || area.getYsize() > maxSpan || area.getZsize() > maxSpan) {
                return;
            }
            final AmbientZone zone = new AmbientZone(area);
            final boolean ok = packet.remove ? be.getZoneSet().cut(zone) : be.getZoneSet().add(zone);
            if (ok) {
                be.markChanged();
            }
        });
        context.setPacketHandled(true);
    }

    private static boolean isFinite(final AABB a) {
        return Double.isFinite(a.minX) && Double.isFinite(a.minY) && Double.isFinite(a.minZ)
                && Double.isFinite(a.maxX) && Double.isFinite(a.maxY) && Double.isFinite(a.maxZ);
    }

    static void writeAabb(final FriendlyByteBuf buf, final AABB a) {
        buf.writeDouble(a.minX);
        buf.writeDouble(a.minY);
        buf.writeDouble(a.minZ);
        buf.writeDouble(a.maxX);
        buf.writeDouble(a.maxY);
        buf.writeDouble(a.maxZ);
    }

    static AABB readAabb(final FriendlyByteBuf buf) {
        final double minX = buf.readDouble();
        final double minY = buf.readDouble();
        final double minZ = buf.readDouble();
        final double maxX = buf.readDouble();
        final double maxY = buf.readDouble();
        final double maxZ = buf.readDouble();
        return new AABB(minX, minY, minZ, maxX, maxY, maxZ);
    }
}