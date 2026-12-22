package com.physmod.elevator;

import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * One persisted native-elevator binding in a map's registry (B3, batch-2): the controller block at the
 * shaft base, the shaft column footprint (XZ rectangle), the ordered ascending floor Y list (player
 * feet levels) and the per-floor call-button positions.
 *
 * <p>Pure data + NBT — no {@code Level} access, headless-testable. The runtime source of truth is the
 * {@link ElevatorControllerBlockEntity}'s own NBT (it survives chunk unload/reload independently); this
 * record lets mapgen regen/clear find and remove the fixtures (controller + calls + cabin) of a
 * regenerated shaft, and lets {@code /fm mapgen elevator list/bind/unbind} address user-built shafts.
 *
 * <p>Legacy-absent-safe: {@link #fromTag} tolerates missing/empty keys (pre-batch-2 saves).
 */
public final class ElevatorBind {

    /** Cap of floor stops per elevator (bounds NBT + GUI). */
    public static final int MAX_FLOORS = 64;
    /** Cap of recorded call-button positions per elevator. */
    public static final int MAX_CALLS = 128;

    private BlockPos controllerPos;
    private int minX;
    private int minZ;
    private int sizeX;
    private int sizeZ;
    private final List<Integer> floors = new ArrayList<>();
    private final List<BlockPos> calls = new ArrayList<>();

    public ElevatorBind() {
        this.controllerPos = BlockPos.ZERO;
        this.sizeX = 1;
        this.sizeZ = 1;
    }

    public ElevatorBind(final BlockPos controllerPos, final ElevatorLogic.Column column,
                        final List<Integer> floors, final List<BlockPos> calls) {
        this.controllerPos = controllerPos.immutable();
        this.minX = column.minX();
        this.minZ = column.minZ();
        this.sizeX = column.sizeX();
        this.sizeZ = column.sizeZ();
        for (final int y : floors) {
            if (this.floors.size() >= MAX_FLOORS) {
                break;
            }
            this.floors.add(y);
        }
        for (final BlockPos p : calls) {
            if (this.calls.size() >= MAX_CALLS) {
                break;
            }
            this.calls.add(p.immutable());
        }
    }

    public BlockPos controllerPos() {
        return this.controllerPos;
    }

    public ElevatorLogic.Column column() {
        return new ElevatorLogic.Column(this.minX, this.minZ, this.sizeX, this.sizeZ);
    }

    /** Ascending, deduplicated floor Y list (player feet levels). */
    public List<Integer> floors() {
        return Collections.unmodifiableList(this.floors);
    }

    public List<BlockPos> calls() {
        return Collections.unmodifiableList(this.calls);
    }

    /** Value equality of the persisted state (used to skip no-op registry rewrites on re-bind). */
    public boolean sameState(final ElevatorBind other) {
        return other != null
                && this.controllerPos.equals(other.controllerPos)
                && this.minX == other.minX && this.minZ == other.minZ
                && this.sizeX == other.sizeX && this.sizeZ == other.sizeZ
                && this.floors.equals(other.floors)
                && this.calls.equals(other.calls);
    }

    public CompoundTag toTag() {
        final CompoundTag t = new CompoundTag();
        t.putInt("CtrlX", this.controllerPos.getX());
        t.putInt("CtrlY", this.controllerPos.getY());
        t.putInt("CtrlZ", this.controllerPos.getZ());
        t.putInt("MinX", this.minX);
        t.putInt("MinZ", this.minZ);
        t.putInt("SizeX", this.sizeX);
        t.putInt("SizeZ", this.sizeZ);
        final ListTag fl = new ListTag();
        for (final int y : this.floors) {
            fl.add(net.minecraft.nbt.IntTag.valueOf(y));
        }
        t.put("Floors", fl);
        final ListTag cl = new ListTag();
        for (final BlockPos p : this.calls) {
            final CompoundTag ct = new CompoundTag();
            ct.putInt("X", p.getX());
            ct.putInt("Y", p.getY());
            ct.putInt("Z", p.getZ());
            cl.add(ct);
        }
        t.put("Calls", cl);
        return t;
    }

    public static ElevatorBind fromTag(final CompoundTag t) {
        final ElevatorBind b = new ElevatorBind();
        b.controllerPos = new BlockPos(t.getInt("CtrlX"), t.getInt("CtrlY"), t.getInt("CtrlZ"));
        b.minX = t.getInt("MinX");
        b.minZ = t.getInt("MinZ");
        b.sizeX = Math.max(1, t.getInt("SizeX"));
        b.sizeZ = Math.max(1, t.getInt("SizeZ"));
        if (t.contains("Floors", Tag.TAG_LIST)) {
            final ListTag fl = t.getList("Floors", Tag.TAG_INT);
            for (int i = 0; i < fl.size() && i < MAX_FLOORS; i++) {
                b.floors.add(fl.getInt(i));
            }
        }
        if (t.contains("Calls", Tag.TAG_LIST)) {
            final ListTag cl = t.getList("Calls", Tag.TAG_COMPOUND);
            for (int i = 0; i < cl.size() && i < MAX_CALLS; i++) {
                final CompoundTag ct = cl.getCompound(i);
                b.calls.add(new BlockPos(ct.getInt("X"), ct.getInt("Y"), ct.getInt("Z")));
            }
        }
        return b;
    }
}