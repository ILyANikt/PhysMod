package com.physmod.mapgen.transfer;

/**
 * A budgeted, tick-spread work unit a {@link SubsystemTransferHook} may enqueue into the shared
 * {@code TemplatePlacer} queue (via {@code TemplatePlacer.enqueueTransferJob}) so heavy transfer work
 * (contraption re-assembly, fixture placement, zone re-materialization) respects the global
 * {@code [mapgen] blocksPerTick} budget instead of spiking the server thread.
 *
 * <p>Contract mirrors the placer's internal jobs: {@link #process(int)} consumes up to {@code budget}
 * block operations and returns the remaining budget (returning the budget unchanged means "paused",
 * e.g. on unloaded chunks — the pump resumes next tick). {@link #finish()} runs once when
 * {@link #isDone()} turns true and MUST release any force-load tickets acquired in
 * {@link #acquireTickets()}. All methods run on the server thread.
 *
 * <p><b>Fail-once isolation (v0.1.55 C-1):</b> the placer wraps every callback in a catch-all
 * ({@code Throwable}, incl. {@link LinkageError}). A job that throws is logged once, its tickets are
 * released and it is dropped from the queue — a broken hook job can never crash the server tick or
 * stall the shared queue. {@link #onDiscard()} runs when the queue is reset while the job is still
 * queued/in flight ({@link #finish()} will NOT run in that case).
 */
public interface TransferJob {

    /** Consumes up to {@code budget} block operations; returns the remaining budget. */
    int process(int budget);

    boolean isDone();

    /** Terminal callback — release force-load tickets and finalize bookkeeping here. */
    void finish();

    /** Acquire force-load tickets for the job footprint (called once at enqueue). */
    default void acquireTickets() {
    }

    /** Release force-load tickets (called by {@link #finish()} and on queue reset). */
    default void releaseTickets() {
    }

    /**
     * Called when the placer queue is reset (world switch / shutdown) while this job is still queued
     * or in flight. {@link #finish()} will NOT run — release coalescing keys and session bookkeeping
     * here so a discarded job never leaves a permanently-occupied pending slot. Default: no-op.
     */
    default void onDiscard() {
    }
}
