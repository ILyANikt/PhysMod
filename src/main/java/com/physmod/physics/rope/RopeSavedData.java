package com.physmod.physics.rope;

import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.saveddata.SavedData;

import java.util.ArrayList;
import java.util.List;

/**
 * Per-level persistent rope registry (Phase 3). Strand records survive world reloads; the live Verlet
 * simulation is rebuilt lazily by {@code RopeManager} once BOTH endpoint chunks are loaded and valid
 * (lesson #1168: never touch missing attachments during chunk load, never NPE in a packet builder).
 *
 * <p>Only the strand geometry/ownership is persisted here — holder block entities stay stateless
 * (Phase 2 pattern), so {@code BlockEntity.load()} on a chunk-worker thread never races the manager.
 */
public final class RopeSavedData extends SavedData {
    private static final String DATA_NAME = "frontmine_ropes";
    /** Pre-rebrand SavedData name (round 4 final rebrand): migrated ONCE into {@link #DATA_NAME}. */
    private static final String LEGACY_DATA_NAME = "physmod_ropes";

    /** One persisted strand: owner (START) holder, END holder, total length, winch retract baseline, redstone flag. */
    public record Record(BlockPos owner, BlockPos end, double length, double baseline, boolean redstoneExtended) {
        public Record(final BlockPos owner, final BlockPos end, final double length, final double baseline) {
            this(owner, end, length, baseline, false);
        }
    }

    private final List<Record> records = new ArrayList<>();
    /** Guards the one-time legacy migration per instance (main thread only). */
    private boolean legacyChecked;

    public static RopeSavedData get(final ServerLevel level) {
        final RopeSavedData data = level.getDataStorage().computeIfAbsent(RopeSavedData::load, RopeSavedData::new, DATA_NAME);
        data.migrateLegacy(level);
        return data;
    }

    /**
     * Round 4 rebrand migration: worlds saved before the modid change store ropes in
     * {@code physmod_ropes.dat}. When the NEW data is still empty, load the legacy file through the
     * same storage API and copy its records over (marks dirty → saved under the new name on the next
     * world save). The legacy instance is never mutated, so the old file is left untouched as a
     * backup. Runs once per instance; a no-op for new worlds.
     */
    private void migrateLegacy(final ServerLevel level) {
        if (legacyChecked) {
            return;
        }
        legacyChecked = true;
        if (!records.isEmpty()) {
            return; // new-format data already present — it wins
        }
        final RopeSavedData legacy = level.getDataStorage().computeIfAbsent(
                RopeSavedData::load, RopeSavedData::new, LEGACY_DATA_NAME);
        if (!legacy.records.isEmpty()) {
            replaceRecords(legacy.records);
        }
    }

    public static RopeSavedData load(final CompoundTag tag) {
        final RopeSavedData data = new RopeSavedData();
        final ListTag list = tag.getList("Ropes", Tag.TAG_COMPOUND);
        for (int i = 0; i < list.size(); i++) {
            final CompoundTag entry = list.getCompound(i);
            final BlockPos owner = BlockPos.of(entry.getLong("Owner"));
            final BlockPos end = BlockPos.of(entry.getLong("End"));
            final double length = entry.getDouble("Length");
            final double baseline = entry.getDouble("Baseline");
            final boolean redstoneExt = entry.getBoolean("RedstoneExtended");
            if (Double.isFinite(length) && Double.isFinite(baseline) && length > 0.0) {
                data.records.add(new Record(owner, end, length, baseline, redstoneExt));
            }
        }
        return data;
    }

    @Override
    public CompoundTag save(final CompoundTag tag) {
        final ListTag list = new ListTag();
        for (final Record record : records) {
            final CompoundTag entry = new CompoundTag();
            entry.putLong("Owner", record.owner().asLong());
            entry.putLong("End", record.end().asLong());
            entry.putDouble("Length", record.length());
            entry.putDouble("Baseline", record.baseline());
            if (record.redstoneExtended()) {
                entry.putBoolean("RedstoneExtended", true);
            }
            list.add(entry);
        }
        tag.put("Ropes", list);
        return tag;
    }

    public List<Record> getRecords() {
        return records;
    }

    /** Replaces all records (called by the manager after any mutation) and marks the data dirty. */
    public void replaceRecords(final List<Record> updated) {
        records.clear();
        records.addAll(updated);
        setDirty();
    }
}