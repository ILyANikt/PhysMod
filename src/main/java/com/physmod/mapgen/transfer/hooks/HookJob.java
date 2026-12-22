package com.physmod.mapgen.transfer.hooks;

import com.physmod.mapgen.transfer.TransferJob;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.phys.AABB;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Base class for hook-owned budgeted transfer jobs (13.5 PART L1): tick-spread item processing on
 * the shared {@code TemplatePlacer} queue with the same force-load / pause-on-unloaded contract as
 * the L2 Create clear job.
 *
 * <p>Each job force-load tickets its footprint with a <b>unique per-job key</b> (vanilla
 * {@code DistanceManager} merges equal-comparing keys; a shared key would let one job's release
 * drop another job's ticket — see the placer's MAPGEN_TICKET note). {@link Long#compare} is a
 * consistent total order. Beyond {@value #MAX_FORCE_CHUNKS} chunks the job relies on
 * pause-on-unloaded instead of holding thousands of FULL chunks.
 *
 * <p>Subclasses provide the item count, the item position (loaded-check + pause anchor) and the
 * per-item work. Landmark protection is applied by the hook when it builds the item list. All
 * methods run on the server thread.
 */
abstract class HookJob implements TransferJob {

    private static final TicketType<Long> TRANSFER_TICKET =
            TicketType.create("frontmine_module_transfer", Long::compare, 0);
    private static final AtomicLong NEXT_KEY = new AtomicLong();
    private static final int MAX_FORCE_CHUNKS = 1024;

    protected final ServerLevel level;
    private final List<AABB> hulls;
    private final Set<ChunkPos> ticketed = new HashSet<>();
    private final long ticketKey = NEXT_KEY.getAndIncrement();
    private int index;
    private boolean done;

    protected HookJob(final ServerLevel level, final List<AABB> hulls) {
        this.level = level;
        this.hulls = hulls;
    }

    /** Number of work items. */
    protected abstract int size();

    /** World position of item {@code i} — the job pauses while its chunk is unloaded. */
    protected abstract BlockPos itemPos(int i);

    /** Processes item {@code i} (one budget unit). */
    protected abstract void processItem(int i);

    /** Terminal hook after tickets are released (restore state, coalescing cleanup, ...). */
    protected void onFinish() {
    }

    @Override
    public void acquireTickets() {
        final Set<ChunkPos> chunks = new HashSet<>();
        for (final AABB hull : this.hulls) {
            final int minCx = ((int) Math.floor(hull.minX)) >> 4, maxCx = ((int) Math.floor(hull.maxX)) >> 4;
            final int minCz = ((int) Math.floor(hull.minZ)) >> 4, maxCz = ((int) Math.floor(hull.maxZ)) >> 4;
            for (int cx = minCx; cx <= maxCx; cx++) {
                for (int cz = minCz; cz <= maxCz; cz++) {
                    chunks.add(new ChunkPos(cx, cz));
                }
            }
        }
        if (chunks.size() > MAX_FORCE_CHUNKS) {
            return; // too large to force-load; rely on pause-on-unloaded
        }
        for (final ChunkPos cp : chunks) {
            this.level.getChunkSource().addRegionTicket(TRANSFER_TICKET, cp, 0, this.ticketKey);
            this.ticketed.add(cp);
        }
    }

    @Override
    public void releaseTickets() {
        for (final ChunkPos cp : this.ticketed) {
            this.level.getChunkSource().removeRegionTicket(TRANSFER_TICKET, cp, 0, this.ticketKey);
        }
        this.ticketed.clear();
    }

    @Override
    public int process(final int budget) {
        int remaining = budget;
        final int count = size();
        while (remaining > 0 && this.index < count) {
            final BlockPos p = itemPos(this.index);
            if (!this.level.isLoaded(p)) {
                return remaining; // paused until loaded — never silently skip
            }
            processItem(this.index);
            this.index++;
            remaining--;
        }
        if (this.index >= count) {
            this.done = true;
        }
        return remaining;
    }

    @Override
    public boolean isDone() {
        return this.done;
    }

    @Override
    public void finish() {
        releaseTickets();
        onFinish();
    }
}
