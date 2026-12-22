package com.physmod.physics.rope;

import com.physmod.content.rope.RopeHolder;
import com.physmod.content.rope.RopeHolderEntity;
import com.physmod.physics.VsBridge;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;
import org.joml.Vector3d;
import org.valkyrienskies.core.api.ships.LoadedServerShip;

/**
 * One end of a rope strand, bound to a holder block ({@code START} = strand owner, {@code END} = the
 * other holder). The binding is purely positional: ship membership, ship id and the anchor point are
 * re-resolved from the live world every tick, so a holder that gets assembled into a ship (or whose
 * ship moves) keeps working without stale cached transforms.
 *
 * <p><b>Endpoint validation runs EVERY tick</b> (lesson from Aeronautics issue #1168): chunk loaded,
 * holder block present, block entity present, and — for shipyard positions — the ship still loaded.
 * Unloaded chunks yield {@link Status#UNLOADED} (the strand goes dormant, it is NOT destroyed);
 * a missing block/BE/ship yields {@link Status#BROKEN} (the strand is severed and the coupling drops).
 */
public final class RopeEndpoint {
    public enum Type { START, END }

    public enum Status { OK, UNLOADED, BROKEN }

    /** Resolution result of one endpoint for the current tick. */
    public record Resolved(
            Status status,
            @Nullable LoadedServerShip ship,   // null = static world anchor
            Vec3 anchorLocal,                  // shipyard (model) coords, or world coords when ship == null
            Vec3 anchorWorld
    ) {
        static final Resolved UNLOADED = new Resolved(Status.UNLOADED, null, Vec3.ZERO, Vec3.ZERO);
        static final Resolved BROKEN = new Resolved(Status.BROKEN, null, Vec3.ZERO, Vec3.ZERO);

        public boolean isOk() {
            return status == Status.OK;
        }

        /** True when this end can receive physics impulses (loaded, non-static ship). */
        public boolean isPhysical() {
            return ship != null && !ship.isStatic();
        }
    }

    private final Type type;
    private final BlockPos pos;

    public RopeEndpoint(final Type type, final BlockPos pos) {
        this.type = type;
        this.pos = pos.immutable();
    }

    public Type getType() {
        return type;
    }

    public BlockPos getPos() {
        return pos;
    }

    /**
     * Validates and resolves this endpoint against the live level. Never throws on missing chunks,
     * blocks, block entities or ships; every failure maps to a status (null-guard discipline #1168).
     */
    public Resolved resolve(final ServerLevel level) {
        if (!level.hasChunkAt(pos)) {
            return Resolved.UNLOADED;
        }
        final BlockState state = level.getBlockState(pos);
        if (!(state.getBlock() instanceof RopeHolder holder)) {
            return Resolved.BROKEN;
        }
        if (!(level.getBlockEntity(pos) instanceof RopeHolderEntity)) {
            return Resolved.BROKEN;
        }
        final Vec3 anchorLocal = holder.getAnchorLocal(pos, state);
        final LoadedServerShip ship = VsBridge.getLoadedServerShipAt(level, pos).orElse(null);
        if (ship == null && VsBridge.isInShipyard(level, pos)) {
            return Resolved.BROKEN; // shipyard position whose ship vanished (deleted / disassembled)
        }
        final Vec3 anchorWorld;
        if (ship != null) {
            final Vector3d world = VsBridge.toWorldPosition(ship, new Vector3d(anchorLocal.x, anchorLocal.y, anchorLocal.z));
            anchorWorld = new Vec3(world.x, world.y, world.z);
        } else {
            anchorWorld = anchorLocal;
        }
        if (!Double.isFinite(anchorWorld.x) || !Double.isFinite(anchorWorld.y) || !Double.isFinite(anchorWorld.z)) {
            return Resolved.BROKEN;
        }
        return new Resolved(Status.OK, ship, anchorLocal, anchorWorld);
    }
}