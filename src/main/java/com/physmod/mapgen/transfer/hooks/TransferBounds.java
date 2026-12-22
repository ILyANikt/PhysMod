package com.physmod.mapgen.transfer.hooks;

import com.physmod.structure.StructureAnchorBlockEntity;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.phys.AABB;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Shared pure/server-safe helpers for the FrontMine module transfer hooks (13.5 PART L1).
 *
 * <p>Capture-origin / containment / loaded-chunk semantics mirror the L2 Create hook exactly
 * (hull min corner = capture origin; block-center containment; {@code getChunkNow}-only scans).
 * The anchor-binding lookups let the loot/light hooks SKIP objects already bound to an in-bounds
 * Structure Anchor — those are re-materialized by the anchor's own {@code materializeCopy} on
 * paste, and transferring them here too would duplicate them.
 */
public final class TransferBounds {

    /** Template transfer cap per kind (bounds-limited; the anchor keeps its own 16/kind radius-64 cap). */
    public static final int MAX_TRANSFER_ENTRIES = 256;

    private TransferBounds() {
    }

    /** Hull min corner of the capture bounds == the capture origin (relative snapshot anchor). */
    public static BlockPos captureOrigin(final List<AABB> bounds) {
        double minX = Double.POSITIVE_INFINITY, minY = Double.POSITIVE_INFINITY, minZ = Double.POSITIVE_INFINITY;
        for (final AABB b : bounds) {
            minX = Math.min(minX, b.minX);
            minY = Math.min(minY, b.minY);
            minZ = Math.min(minZ, b.minZ);
        }
        if (!Double.isFinite(minX)) {
            return BlockPos.ZERO;
        }
        return BlockPos.containing(minX, minY, minZ);
    }

    /** Single AABB enclosing every bounds box (entity-query / clear-scan footprint). */
    public static AABB hullOf(final List<AABB> bounds) {
        double minX = Double.POSITIVE_INFINITY, minY = Double.POSITIVE_INFINITY, minZ = Double.POSITIVE_INFINITY;
        double maxX = Double.NEGATIVE_INFINITY, maxY = Double.NEGATIVE_INFINITY, maxZ = Double.NEGATIVE_INFINITY;
        for (final AABB b : bounds) {
            minX = Math.min(minX, b.minX);
            minY = Math.min(minY, b.minY);
            minZ = Math.min(minZ, b.minZ);
            maxX = Math.max(maxX, b.maxX);
            maxY = Math.max(maxY, b.maxY);
            maxZ = Math.max(maxZ, b.maxZ);
        }
        if (!Double.isFinite(minX)) {
            return new AABB(BlockPos.ZERO);
        }
        return new AABB(minX, minY, minZ, maxX, maxY, maxZ);
    }

    /** True when the block center lies inside any bounds box (anchor/placer containment semantics). */
    public static boolean inBounds(final List<AABB> bounds, final BlockPos pos) {
        return inBounds(bounds, pos.getX() + 0.5d, pos.getY() + 0.5d, pos.getZ() + 0.5d);
    }

    /** True when the exact point lies inside any bounds box (min-inclusive / max-exclusive). */
    public static boolean inBounds(final List<AABB> bounds, final double x, final double y, final double z) {
        for (final AABB b : bounds) {
            if (b.contains(x, y, z)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Loaded chunks whose XZ footprint intersects any bounds box ({@code getChunkNow} only — never
     * force-loads). Deterministic dedup by chunk long-key.
     */
    public static List<LevelChunk> chunksIn(final ServerLevel level, final List<AABB> bounds) {
        final Map<Long, LevelChunk> seen = new HashMap<>();
        for (final AABB b : bounds) {
            final int minCx = ((int) Math.floor(b.minX)) >> 4, maxCx = ((int) Math.floor(b.maxX)) >> 4;
            final int minCz = ((int) Math.floor(b.minZ)) >> 4, maxCz = ((int) Math.floor(b.maxZ)) >> 4;
            for (int cx = minCx; cx <= maxCx; cx++) {
                for (int cz = minCz; cz <= maxCz; cz++) {
                    final LevelChunk chunk = level.getChunkSource().getChunkNow(cx, cz);
                    if (chunk != null) {
                        seen.put(chunk.getPos().toLong(), chunk);
                    }
                }
            }
        }
        return new ArrayList<>(seen.values());
    }

    /**
     * UUIDs of loot spots bound to Structure Anchors whose block lies INSIDE the bounds. Those
     * anchors are pasted with the template and re-materialize their bindings themselves
     * ({@code materializeCopy}) — the loot hook must not transfer them a second time.
     */
    public static Set<UUID> anchorBoundLoot(final ServerLevel level, final List<AABB> bounds) {
        final Set<UUID> out = new HashSet<>();
        for (final LevelChunk chunk : chunksIn(level, bounds)) {
            for (final BlockEntity be : chunk.getBlockEntities().values()) {
                if (!(be instanceof StructureAnchorBlockEntity) || !inBounds(bounds, be.getBlockPos())) {
                    continue;
                }
                final CompoundTag tag = be.saveWithoutMetadata();
                if (!tag.contains("LootBindings", Tag.TAG_LIST)) {
                    continue;
                }
                final ListTag list = tag.getList("LootBindings", Tag.TAG_COMPOUND);
                for (int i = 0; i < list.size(); i++) {
                    final CompoundTag b = list.getCompound(i);
                    if (b.hasUUID("BoundUuid")) {
                        out.add(b.getUUID("BoundUuid"));
                    }
                }
            }
        }
        return out;
    }

    /** Light ids bound to in-bounds Structure Anchors (same duplicate-prevention as loot). */
    public static Set<String> anchorBoundLights(final ServerLevel level, final List<AABB> bounds) {
        final Set<String> out = new HashSet<>();
        for (final LevelChunk chunk : chunksIn(level, bounds)) {
            for (final BlockEntity be : chunk.getBlockEntities().values()) {
                if (!(be instanceof StructureAnchorBlockEntity) || !inBounds(bounds, be.getBlockPos())) {
                    continue;
                }
                final CompoundTag tag = be.saveWithoutMetadata();
                if (!tag.contains("LightBindings", Tag.TAG_LIST)) {
                    continue;
                }
                final ListTag list = tag.getList("LightBindings", Tag.TAG_COMPOUND);
                for (int i = 0; i < list.size(); i++) {
                    final String id = list.getCompound(i).getString("BoundLightId");
                    if (!id.isEmpty()) {
                        out.add(id.toLowerCase(java.util.Locale.ROOT));
                    }
                }
            }
        }
        return out;
    }

    /**
     * Loot UUIDs / light ids bound to anchors that SURVIVE a clear (anchor block outside every
     * cleared hull). Scans the hull footprint inflated by the anchor bind radius (64) so an anchor
     * just outside the cleared region still protects its bound objects inside it. Objects bound to
     * anchors INSIDE the hulls are removed by the anchor's own {@code onAnchorRemoved} when the
     * anchor block is cleared — they are not protected here.
     */
    public static AnchorBindings survivingAnchorBindings(final ServerLevel level, final List<AABB> clearedHulls,
                                                         final double bindRadius) {
        final AnchorBindings out = new AnchorBindings();
        final List<AABB> inflated = new ArrayList<>(clearedHulls.size());
        for (final AABB h : clearedHulls) {
            inflated.add(h.inflate(bindRadius));
        }
        for (final LevelChunk chunk : chunksIn(level, inflated)) {
            for (final BlockEntity be : chunk.getBlockEntities().values()) {
                if (!(be instanceof StructureAnchorBlockEntity) || inBounds(clearedHulls, be.getBlockPos())) {
                    continue; // anchor itself is being cleared — its bindings go with it
                }
                final CompoundTag tag = be.saveWithoutMetadata();
                if (tag.contains("LootBindings", Tag.TAG_LIST)) {
                    final ListTag list = tag.getList("LootBindings", Tag.TAG_COMPOUND);
                    for (int i = 0; i < list.size(); i++) {
                        final CompoundTag b = list.getCompound(i);
                        if (b.hasUUID("BoundUuid")) {
                            out.loot.add(b.getUUID("BoundUuid"));
                        }
                    }
                }
                if (tag.contains("LightBindings", Tag.TAG_LIST)) {
                    final ListTag list = tag.getList("LightBindings", Tag.TAG_COMPOUND);
                    for (int i = 0; i < list.size(); i++) {
                        final String id = list.getCompound(i).getString("BoundLightId");
                        if (!id.isEmpty()) {
                            out.lights.add(id.toLowerCase(java.util.Locale.ROOT));
                        }
                    }
                }
            }
        }
        return out;
    }

    /** Protected binding ids of surviving anchors (loot UUIDs + lowercased light ids). */
    public static final class AnchorBindings {
        public final Set<UUID> loot = new HashSet<>();
        public final Set<String> lights = new HashSet<>();
    }
}
