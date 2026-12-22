package com.physmod.mapgen.transfer.hooks;

import com.physmod.config.PhysModServerConfig;
import com.physmod.config.PhysModServerConfig.CommandBlockPolicy;
import com.physmod.mapgen.MapgenTransform;
import com.physmod.mapgen.data.MapgenSavedData;
import com.physmod.mapgen.place.TemplatePlacer;
import com.physmod.mapgen.transfer.CommandBlockRewriter;
import com.physmod.mapgen.transfer.SubsystemTransferHook;
import com.physmod.mapgen.transfer.TransferBinding;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.Mirror;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.CommandBlockEntity;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.phys.AABB;

import java.util.ArrayList;
import java.util.List;

/**
 * Command-block subsystem transfer hook (13.5 PART L1). Captures the full BE NBT (Command string,
 * auto/Conditional/powered flags, TrackOutput, LastOutput, CustomName) of every command block inside
 * the capture bounds — the Impulse/Repeating/Chain mode itself lives in the block state and is
 * captured by the vanilla structure pipeline.
 *
 * <p><b>Anti-trigger:</b> command blocks are disarmed <b>at placement</b> (v0.1.55 H-1): the placer's
 * {@code CommandDisarmProcessor} strips {@code auto}/{@code powered} from the command-BE NBT inside
 * every batch's {@code placeInWorld}, so even a multi-tick template never leaves a repeating/always-active
 * command block LIVE between its batch tick and this hook's rewrite pass (it used to fire with stale
 * capture-site coordinates). The place hook additionally disarms inline before queuing the rewrite
 * (belt-and-braces, same server tick), then a tick-spread {@link HookJob} rewrites the Command strings
 * under the configured {@link CommandBlockPolicy} and {@code finish()} restores the captured
 * auto/powered flags.
 *
 * <p><b>Policies:</b> REWRITE (default) rewrites absolute coords + volume selectors via
 * {@link CommandBlockRewriter} ({@code ~} relative untouched, zone names kept); VERBATIM keeps the
 * Command string unchanged (anti-trigger still applies); SKIP empties the Command and leaves the
 * block permanently inert (the block itself is part of the static paste and cannot be un-placed).
 *
 * <p>Clear is a no-op: command blocks are ordinary blocks, already removed by the clear job.
 */
public final class CommandBlockHook implements SubsystemTransferHook {

    public static final String ID = TransferBinding.KIND_CMDBLOCK;
    public static final String KEY_COMMANDS = "Commands";
    public static final String KEY_REL_X = "RelX";
    public static final String KEY_REL_Y = "RelY";
    public static final String KEY_REL_Z = "RelZ";
    public static final String KEY_NBT = "Nbt";
    public static final String KEY_ORIGIN_X = "OriginX";
    public static final String KEY_ORIGIN_Y = "OriginY";
    public static final String KEY_ORIGIN_Z = "OriginZ";

    @Override
    public String id() {
        return ID;
    }

    // ------------------------------------------------------------------
    // Capture
    // ------------------------------------------------------------------

    @Override
    public void onCapture(final ServerLevel level, final List<AABB> bounds, final CompoundTag outSnapshot) {
        if (level == null || bounds == null || bounds.isEmpty()) {
            return;
        }
        final BlockPos origin = TransferBounds.captureOrigin(bounds);
        final ListTag commands = new ListTag();
        for (final LevelChunk chunk : TransferBounds.chunksIn(level, bounds)) {
            for (final BlockEntity be : chunk.getBlockEntities().values()) {
                if (commands.size() >= TransferBounds.MAX_TRANSFER_ENTRIES) {
                    break;
                }
                if (!(be instanceof CommandBlockEntity) || !TransferBounds.inBounds(bounds, be.getBlockPos())) {
                    continue;
                }
                final CompoundTag entry = new CompoundTag();
                final BlockPos rel = be.getBlockPos().subtract(origin);
                entry.putInt(KEY_REL_X, rel.getX());
                entry.putInt(KEY_REL_Y, rel.getY());
                entry.putInt(KEY_REL_Z, rel.getZ());
                entry.put(KEY_NBT, be.saveWithoutMetadata());
                commands.add(entry);
            }
        }
        if (!commands.isEmpty()) {
            outSnapshot.putInt(KEY_ORIGIN_X, origin.getX());
            outSnapshot.putInt(KEY_ORIGIN_Y, origin.getY());
            outSnapshot.putInt(KEY_ORIGIN_Z, origin.getZ());
            outSnapshot.put(KEY_COMMANDS, commands);
        }
    }

    // ------------------------------------------------------------------
    // Place
    // ------------------------------------------------------------------

    @Override
    public void onPlace(final ServerLevel level, final BlockPos origin, final Rotation rotation, final Mirror mirror,
                        final CompoundTag snapshot, final String mapId) {
        if (level == null || origin == null || snapshot == null
                || !snapshot.contains(KEY_COMMANDS, Tag.TAG_LIST)
                || !TransferBinding.subTagEnabled(snapshot)) {
            return;
        }
        final CommandBlockPolicy policy = PhysModServerConfig.getMapgenCommandBlockPolicy();
        final BlockPos fromOrigin = snapshot.contains(KEY_ORIGIN_X, Tag.TAG_INT)
                ? new BlockPos(snapshot.getInt(KEY_ORIGIN_X), snapshot.getInt(KEY_ORIGIN_Y), snapshot.getInt(KEY_ORIGIN_Z))
                : origin;
        final List<AABB> landmarkHulls = MapgenSavedData.get(level).allLandmarkHulls();
        final ListTag entries = snapshot.getList(KEY_COMMANDS, Tag.TAG_COMPOUND);
        final List<CommandItem> items = new ArrayList<>();
        final int count = Math.min(entries.size(), TransferBounds.MAX_TRANSFER_ENTRIES);
        for (int i = 0; i < count; i++) {
            final CompoundTag entry = entries.getCompound(i);
            final BlockPos rel = new BlockPos(entry.getInt(KEY_REL_X), entry.getInt(KEY_REL_Y), entry.getInt(KEY_REL_Z));
            final BlockPos world = origin.offset(MapgenTransform.transformBlockPos(rel, rotation, mirror));
            if (TemplatePlacer.insideLandmarkHull(world, landmarkHulls) || !level.isLoaded(world)) {
                continue;
            }
            if (!(level.getBlockEntity(world) instanceof CommandBlockEntity cb)) {
                continue;
            }
            // Anti-trigger pass (inline, same tick): disarm BEFORE any rewrite work is queued.
            cb.setAutomatic(false);
            cb.setPowered(false);
            cb.setChanged();
            items.add(new CommandItem(cb, world, entry.getCompound(KEY_NBT)));
        }
        if (!items.isEmpty()) {
            TemplatePlacer.enqueueTransferJob(new CommandRewriteJob(level,
                    List.of(hullOfItems(items)), items, fromOrigin, origin, rotation, mirror, policy));
        }
    }

    private static AABB hullOfItems(final List<CommandItem> items) {
        double minX = Double.POSITIVE_INFINITY, minY = Double.POSITIVE_INFINITY, minZ = Double.POSITIVE_INFINITY;
        double maxX = Double.NEGATIVE_INFINITY, maxY = Double.NEGATIVE_INFINITY, maxZ = Double.NEGATIVE_INFINITY;
        for (final CommandItem item : items) {
            minX = Math.min(minX, item.pos.getX());
            minY = Math.min(minY, item.pos.getY());
            minZ = Math.min(minZ, item.pos.getZ());
            maxX = Math.max(maxX, item.pos.getX() + 1.0d);
            maxY = Math.max(maxY, item.pos.getY() + 1.0d);
            maxZ = Math.max(maxZ, item.pos.getZ() + 1.0d);
        }
        return new AABB(minX, minY, minZ, maxX, maxY, maxZ);
    }

    /** One disarmed command block awaiting rewrite + flag restore. */
    private static final class CommandItem {
        final CommandBlockEntity be;
        final BlockPos pos;
        final CompoundTag capturedNbt;

        CommandItem(final CommandBlockEntity be, final BlockPos pos, final CompoundTag capturedNbt) {
            this.be = be;
            this.pos = pos;
            this.capturedNbt = capturedNbt;
        }
    }

    /**
     * Tick-spread Command rewrite; {@code finish()} restores the captured auto/powered flags
     * (except under SKIP, where the block stays permanently inert).
     */
    private static final class CommandRewriteJob extends HookJob {
        private final List<CommandItem> items;
        private final BlockPos fromOrigin;
        private final BlockPos toOrigin;
        private final Rotation rotation;
        private final Mirror mirror;
        private final CommandBlockPolicy policy;

        CommandRewriteJob(final ServerLevel level, final List<AABB> hulls, final List<CommandItem> items,
                          final BlockPos fromOrigin, final BlockPos toOrigin,
                          final Rotation rotation, final Mirror mirror, final CommandBlockPolicy policy) {
            super(level, hulls);
            this.items = items;
            this.fromOrigin = fromOrigin;
            this.toOrigin = toOrigin;
            this.rotation = rotation;
            this.mirror = mirror;
            this.policy = policy;
        }

        @Override
        protected int size() {
            return this.items.size();
        }

        @Override
        protected BlockPos itemPos(final int i) {
            return this.items.get(i).pos;
        }

        @Override
        protected void processItem(final int i) {
            final CommandItem item = this.items.get(i);
            if (item.be.isRemoved()) {
                return;
            }
            final String command = item.be.getCommandBlock().getCommand();
            final String rewritten = CommandBlockRewriter.rewrite(
                    command, this.fromOrigin, this.toOrigin, this.rotation, this.mirror, this.policy);
            item.be.getCommandBlock().setCommand(rewritten);
            item.be.setChanged();
        }

        @Override
        protected void onFinish() {
            if (this.policy == CommandBlockPolicy.SKIP) {
                return; // permanently inert
            }
            for (final CommandItem item : this.items) {
                if (item.be.isRemoved()) {
                    continue;
                }
                item.be.setAutomatic(item.capturedNbt.getBoolean("auto"));
                item.be.setPowered(item.capturedNbt.getBoolean("powered"));
                item.be.setChanged();
            }
        }
    }

    // ------------------------------------------------------------------
    // Clear — command blocks are ordinary blocks, already removed by the clear job.
    // ------------------------------------------------------------------

    @Override
    public void onClear(final ServerLevel level, final List<AABB> clearedHulls, final String mapId) {
        // no-op (block removal covers command blocks)
    }
}
