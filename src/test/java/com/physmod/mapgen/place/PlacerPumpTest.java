package com.physmod.mapgen.place;

import com.physmod.mapgen.transfer.TransferJob;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructurePlaceSettings;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplate;

/**
 * Standalone HEADLESS regression for the v0.1.55 stage-13.5 audit hardening of the placer pump:
 *
 * <ul>
 *   <li>P: fail-once job catch (C-1) — a {@link TransferJob} that throws in process/isDone/finish
 *       never crashes the pump, is dropped + logged once, never retried, and the queue keeps running;
 *       acquireTickets failures drop the job at enqueue; pause-on-unloaded semantics survive;
 *       queue reset invokes onDiscard (C-3).</li>
 *   <li>D: command disarm-at-placement processor (H-1) — strips auto/powered from command-BE NBT
 *       per batch, copies (never mutates the template tag), passes non-command / inert blocks through.</li>
 * </ul>
 *
 * <p>Run: {@code java -cp <test runtime classpath> com.physmod.mapgen.place.PlacerPumpTest}
 * (no Minecraft launch / ServerLevel; mirrors the MapgenFidelityTest harness). Lives in the placer
 * package for package-private access to {@code TemplatePlacer.pump} / {@code CommandDisarmProcessor}.
 * Exits non-zero on any failed assertion.
 */
public final class PlacerPumpTest {

    private static int failures = 0;
    private static int checks = 0;

    public static void main(final String[] args) {
        partP();
        partD();
        System.out.println();
        System.out.println("PlacerPumpTest: " + checks + " checks, " + failures + " failures");
        if (failures > 0) {
            System.out.println("RESULT: FAIL");
            System.exit(1);
        }
        System.out.println("RESULT: PASS");
    }

    // ------------------------------------------------------------------
    // Part P — fail-once pump (C-1) + reset discard (C-3)
    // ------------------------------------------------------------------

    /** Counting fake job: completes after {@code items} process calls (one budget unit each). */
    private static class GoodJob implements TransferJob {
        final int items;
        int processCalls;
        int finishCalls;
        int discardCalls;
        int done;

        GoodJob(final int items) {
            this.items = items;
        }

        @Override
        public int process(final int budget) {
            this.processCalls++;
            int remaining = budget;
            while (remaining > 0 && this.done < this.items) {
                this.done++;
                remaining--;
            }
            return remaining;
        }

        @Override
        public boolean isDone() {
            return this.done >= this.items;
        }

        @Override
        public void finish() {
            this.finishCalls++;
        }

        @Override
        public void onDiscard() {
            this.discardCalls++;
        }
    }

    /** Fake job that throws in the configured phase (fail-once must drop it, never crash the pump). */
    private static final class BadJob implements TransferJob {
        final String phase;
        int processCalls;
        int finishCalls;

        BadJob(final String phase) {
            this.phase = phase;
        }

        @Override
        public int process(final int budget) {
            this.processCalls++;
            if ("process".equals(this.phase)) {
                throw new IllegalStateException("boom-process");
            }
            return budget - 1;
        }

        @Override
        public boolean isDone() {
            if ("isDone".equals(this.phase)) {
                throw new IllegalStateException("boom-isDone");
            }
            return true; // finish-phase job reports done immediately
        }

        @Override
        public void finish() {
            this.finishCalls++;
            if ("finish".equals(this.phase)) {
                throw new IllegalStateException("boom-finish");
            }
        }
    }

    private static void partP() {
        TemplatePlacer.reset();

        // A throwing process() is caught fail-once: no crash, dropped, called exactly once.
        final BadJob badProcess = new BadJob("process");
        TemplatePlacer.enqueueTransferJob(badProcess);
        check("P bad process enqueued", TemplatePlacer.pendingJobs() == 1);
        TemplatePlacer.pump(64); // must NOT throw
        check("P pump survived throwing process", true);
        check("P bad process called once", badProcess.processCalls == 1);
        check("P bad process dropped", TemplatePlacer.pendingJobs() == 0);
        TemplatePlacer.pump(64);
        check("P bad process never retried", badProcess.processCalls == 1);

        // A throwing isDone() is caught fail-once too.
        final BadJob badIsDone = new BadJob("isDone");
        TemplatePlacer.enqueueTransferJob(badIsDone);
        TemplatePlacer.pump(64);
        check("P pump survived throwing isDone", true);
        check("P bad isDone dropped", TemplatePlacer.pendingJobs() == 0);

        // A throwing finish() never crashes the pump; the job is still dropped.
        final BadJob badFinish = new BadJob("finish");
        TemplatePlacer.enqueueTransferJob(badFinish);
        TemplatePlacer.pump(64);
        check("P pump survived throwing finish", true);
        check("P bad finish called once", badFinish.finishCalls == 1);
        check("P bad finish dropped", TemplatePlacer.pendingJobs() == 0);

        // The queue keeps running after a bad job: a following good job completes normally.
        final BadJob bad2 = new BadJob("process");
        final GoodJob good = new GoodJob(3);
        TemplatePlacer.enqueueTransferJob(bad2);
        TemplatePlacer.enqueueTransferJob(good);
        TemplatePlacer.pump(64);
        check("P good job ran after bad", good.processCalls >= 1 && good.finishCalls == 1);
        check("P queue drained after bad+good", TemplatePlacer.pendingJobs() == 0);
        check("P bad2 called once", bad2.processCalls == 1);

        // acquireTickets failure drops the job at enqueue (never crashes the caller).
        final TransferJob badAcquire = new GoodJob(1) {
            @Override
            public void acquireTickets() {
                throw new IllegalStateException("boom-acquire");
            }
        };
        TemplatePlacer.enqueueTransferJob(badAcquire);
        check("P bad acquire dropped at enqueue", TemplatePlacer.pendingJobs() == 0);

        // Pause semantics preserved: a job returning the budget unchanged (not done) pauses the pump
        // and resumes next tick — it is NOT dropped by the fail-once guard.
        final int[] pausedCalls = {0};
        final boolean[] loaded = {false};
        final TransferJob paused = new TransferJob() {
            @Override
            public int process(final int budget) {
                pausedCalls[0]++;
                return loaded[0] ? budget - 1 : budget;
            }

            @Override
            public boolean isDone() {
                return loaded[0];
            }

            @Override
            public void finish() {
            }
        };
        TemplatePlacer.enqueueTransferJob(paused);
        TemplatePlacer.pump(64);
        check("P paused job kept", TemplatePlacer.pendingJobs() == 1 && pausedCalls[0] == 1);
        TemplatePlacer.pump(64);
        check("P paused job retried next tick", pausedCalls[0] == 2);
        loaded[0] = true;
        TemplatePlacer.pump(64);
        check("P paused job resumed + finished", TemplatePlacer.pendingJobs() == 0);

        // C-3: queue reset invokes onDiscard for queued AND in-flight jobs (finish() will not run).
        final GoodJob queued = new GoodJob(100);
        TemplatePlacer.enqueueTransferJob(queued);
        TemplatePlacer.pump(1); // becomes current, not done
        final GoodJob queued2 = new GoodJob(100);
        TemplatePlacer.enqueueTransferJob(queued2);
        TemplatePlacer.reset();
        check("P reset discarded in-flight job", queued.discardCalls == 1 && queued.finishCalls == 0);
        check("P reset discarded queued job", queued2.discardCalls == 1 && queued2.finishCalls == 0);
        check("P reset drained queue", TemplatePlacer.pendingJobs() == 0);

        // Normal completion still works exactly once.
        final GoodJob plain = new GoodJob(2);
        TemplatePlacer.enqueueTransferJob(plain);
        TemplatePlacer.pump(64);
        check("P plain job finished once", plain.finishCalls == 1 && plain.processCalls == 1);
        TemplatePlacer.reset();
    }

    // ------------------------------------------------------------------
    // Part D — command disarm-at-placement processor (H-1)
    // ------------------------------------------------------------------

    private static void partD() {
        // Vanilla registry bootstrap (same probe as ElevatorTest): late init steps (sounds etc.) can
        // fail headless with NoSuchMethodError AFTER the block registry is usable — ignore those.
        try {
            net.minecraft.SharedConstants.tryDetectVersion();
            try {
                net.minecraft.server.Bootstrap.bootStrap();
            } catch (final Throwable late) {
                System.out.println("D: late bootstrap init ignored (" + late.getClass().getSimpleName() + ")");
            }
            check("D command block state usable", Blocks.COMMAND_BLOCK.defaultBlockState() != null);
        } catch (final Throwable t) {
            check("D registry bootstrap available", false);
            return;
        }
        final TemplatePlacer.CommandDisarmProcessor proc = new TemplatePlacer.CommandDisarmProcessor();
        final StructurePlaceSettings settings = new StructurePlaceSettings();
        final BlockPos pos = new BlockPos(1, 2, 3);

        // Armed repeating command block: auto + powered stripped, everything else preserved.
        final CompoundTag nbt = new CompoundTag();
        nbt.putBoolean("auto", true);
        nbt.putBoolean("powered", true);
        nbt.putString("Command", "say hi");
        nbt.putBoolean("TrackOutput", true);
        nbt.putInt("SuccessCount", 7);
        final StructureTemplate.StructureBlockInfo armed = new StructureTemplate.StructureBlockInfo(
                pos, Blocks.REPEATING_COMMAND_BLOCK.defaultBlockState(), nbt);
        final StructureTemplate.StructureBlockInfo out = proc.processBlock(null, pos, BlockPos.ZERO, armed, armed, settings);
        check("D auto stripped", !out.nbt().getBoolean("auto"));
        check("D powered stripped", !out.nbt().getBoolean("powered"));
        check("D Command preserved", out.nbt().getString("Command").equals("say hi"));
        check("D TrackOutput preserved", out.nbt().getBoolean("TrackOutput"));
        check("D SuccessCount preserved", out.nbt().getInt("SuccessCount") == 7);
        check("D state preserved", out.state() == armed.state());
        check("D pos preserved", out.pos().equals(pos));
        // The template tag is COPIED, never mutated (re-pastes keep the captured flags).
        check("D original nbt untouched", nbt.getBoolean("auto") && nbt.getBoolean("powered"));

        // Impulse command block with only auto set.
        final CompoundTag autoOnly = new CompoundTag();
        autoOnly.putBoolean("auto", true);
        autoOnly.putString("Command", "setblock 1 2 3 stone");
        final StructureTemplate.StructureBlockInfo impulse = new StructureTemplate.StructureBlockInfo(
                pos, Blocks.COMMAND_BLOCK.defaultBlockState(), autoOnly);
        final StructureTemplate.StructureBlockInfo outImpulse = proc.processBlock(null, pos, BlockPos.ZERO, impulse, impulse, settings);
        check("D impulse auto stripped", !outImpulse.nbt().getBoolean("auto"));
        check("D impulse command preserved", outImpulse.nbt().getString("Command").equals("setblock 1 2 3 stone"));

        // Already-inert command block: pass-through (same instance, no copy).
        final CompoundTag inert = new CompoundTag();
        inert.putString("Command", "say hi");
        final StructureTemplate.StructureBlockInfo inertInfo = new StructureTemplate.StructureBlockInfo(
                pos, Blocks.COMMAND_BLOCK.defaultBlockState(), inert);
        check("D inert pass-through", proc.processBlock(null, pos, BlockPos.ZERO, inertInfo, inertInfo, settings) == inertInfo);

        // Command block without any BE NBT: pass-through.
        final StructureTemplate.StructureBlockInfo noNbt = new StructureTemplate.StructureBlockInfo(
                pos, Blocks.CHAIN_COMMAND_BLOCK.defaultBlockState(), null);
        check("D null nbt pass-through", proc.processBlock(null, pos, BlockPos.ZERO, noNbt, noNbt, settings) == noNbt);

        // Non-command block with NBT: pass-through (containers etc. are never touched).
        final CompoundTag chestNbt = new CompoundTag();
        chestNbt.putBoolean("auto", true); // even a misleading key on a non-command block is untouched
        final StructureTemplate.StructureBlockInfo chest = new StructureTemplate.StructureBlockInfo(
                pos, Blocks.CHEST.defaultBlockState(), chestNbt);
        check("D non-command pass-through", proc.processBlock(null, pos, BlockPos.ZERO, chest, chest, settings) == chest);

        // Determinism: same input twice -> identical stripped output.
        final StructureTemplate.StructureBlockInfo again = proc.processBlock(null, pos, BlockPos.ZERO, armed, armed, settings);
        check("D deterministic output", again.nbt().equals(out.nbt()));
    }

    // ------------------------------------------------------------------

    private static void check(final String name, final boolean ok) {
        checks++;
        if (!ok) {
            failures++;
            System.out.println("FAIL: " + name);
        }
    }

    private PlacerPumpTest() {
    }
}