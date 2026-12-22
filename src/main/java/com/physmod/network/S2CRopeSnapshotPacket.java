package com.physmod.network;

import net.minecraft.core.BlockPos;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.world.phys.Vec3;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.fml.DistExecutor;
import net.minecraftforge.network.NetworkEvent;

import java.util.function.Supplier;

/**
 * S2C: rope strand snapshot for client rendering. Carries world-space node positions (floats) plus
 * endpoint holder positions, ship ids ({@code -1} = static world) and LOCAL anchors, so the client
 * can re-pin the rope ends to the live (interpolated) ship render transforms every frame while
 * interpolating the interior nodes between snapshots. {@code removed} severs the client strand.
 *
 * <p>R4 (bug 1): {@code interpolationTick} is the server game time at which the snapshot was taken.
 * The client keeps a short ring of time-stamped snapshots and lerps between the bracketing pair at
 * {@code gameTime + partialTick - 1} (frame-rate independent, original {@code ClientRopeStrand.
 * tickInterpolation} semantics) instead of the old per-frame exponential chase.
 *
 * <p>Sent to players near the rope (PacketDistributor.NEAR) on movement beyond the original
 * threshold, on endpoint-ship motion (round 4 bug 2), on a 20-tick keepalive, and immediately on
 * attach / length change / removal.
 *
 * <p>The handler only references client code through {@link DistExecutor} (dedicated-server safe).
 */
public record S2CRopeSnapshotPacket(
        BlockPos owner, BlockPos end,
        long shipIdA, long shipIdB,
        Vec3 anchorA, Vec3 anchorB,
        double length, long interpolationTick, float[] nodes, boolean removed
) {
    /** Hostile-payload guard (round 4, bug 4): 512 components = 170 nodes = 169 segments. Covers the
     *  raised {@code rope.maxLength} (default 128, config bound 160 → ≤161 nodes = 483 floats) with
     *  headroom. The old 65*3 cap silently turned every strand longer than 64 segments into a
     *  {@code removed} packet on decode, so long ropes vanished client-side. Static (not config-derived)
     *  so a runtime maxLength increase can never race ahead of the client config sync and drop strands. */
    private static final int MAX_NODE_COMPONENTS = 512;

    public static void encode(final S2CRopeSnapshotPacket packet, final FriendlyByteBuf buf) {
        buf.writeBlockPos(packet.owner);
        buf.writeBlockPos(packet.end);
        buf.writeLong(packet.shipIdA);
        buf.writeLong(packet.shipIdB);
        buf.writeDouble(packet.anchorA.x);
        buf.writeDouble(packet.anchorA.y);
        buf.writeDouble(packet.anchorA.z);
        buf.writeDouble(packet.anchorB.x);
        buf.writeDouble(packet.anchorB.y);
        buf.writeDouble(packet.anchorB.z);
        buf.writeDouble(packet.length);
        buf.writeLong(packet.interpolationTick);
        buf.writeBoolean(packet.removed);
        buf.writeVarInt(packet.nodes.length);
        for (final float node : packet.nodes) {
            buf.writeFloat(node);
        }
    }

    public static S2CRopeSnapshotPacket decode(final FriendlyByteBuf buf) {
        final BlockPos owner = buf.readBlockPos();
        final BlockPos end = buf.readBlockPos();
        final long shipIdA = buf.readLong();
        final long shipIdB = buf.readLong();
        final Vec3 anchorA = new Vec3(buf.readDouble(), buf.readDouble(), buf.readDouble());
        final Vec3 anchorB = new Vec3(buf.readDouble(), buf.readDouble(), buf.readDouble());
        final double length = buf.readDouble();
        final long interpolationTick = buf.readLong();
        final boolean removed = buf.readBoolean();
        final int size = buf.readVarInt();
        if (size < 0 || size > MAX_NODE_COMPONENTS || size % 3 != 0) {
            return new S2CRopeSnapshotPacket(owner, end, shipIdA, shipIdB, anchorA, anchorB, length, interpolationTick, new float[0], true);
        }
        final float[] nodes = new float[size];
        for (int i = 0; i < size; i++) {
            nodes[i] = buf.readFloat();
        }
        return new S2CRopeSnapshotPacket(owner, end, shipIdA, shipIdB, anchorA, anchorB, length, interpolationTick, nodes, removed);
    }

    public static void handle(final S2CRopeSnapshotPacket packet, final Supplier<NetworkEvent.Context> contextSupplier) {
        final NetworkEvent.Context context = contextSupplier.get();
        context.enqueueWork(() -> DistExecutor.unsafeRunWhenOn(Dist.CLIENT,
                () -> () -> com.physmod.client.rope.ClientRopeManager.onSnapshot(packet)));
        context.setPacketHandled(true);
    }
}