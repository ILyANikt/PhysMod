package com.physmod.mapgen.model;

import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.Tag;
import net.minecraft.world.level.block.Mirror;
import net.minecraft.world.level.block.Rotation;
import org.jetbrains.annotations.Nullable;

/**
 * A registered fixed landmark (mapgen 13.3): a template placed first at exact world coordinates,
 * never moved or cleared by regeneration. Landmarks come from explicit registration
 * ({@code /fm mapgen landmark add} / {@code addanchor}) and/or in-world {@code LANDMARK}-role
 * anchors whose {@code landmarkName} matches a library template id.
 *
 * <p>{@code pos} is the ROOT (anchor) position; the planner derives the placement origin from it
 * via the template's {@code rootOffset}. {@code sourceAnchor} (legacy-safe, nullable) records the
 * in-world anchor the registration came from, for {@code landmark list} feedback.
 */
public record LandmarkRecord(String name, String templateId, BlockPos pos, Rotation rotation, Mirror mirror,
                             String zone, @Nullable BlockPos sourceAnchor) {

    public LandmarkRecord {
        name = name == null ? "" : name;
        templateId = templateId == null ? "" : templateId;
        pos = pos == null ? BlockPos.ZERO : pos.immutable();
        rotation = rotation == null ? Rotation.NONE : rotation;
        mirror = mirror == null ? Mirror.NONE : mirror;
        zone = zone == null ? "" : zone;
        sourceAnchor = sourceAnchor == null ? null : sourceAnchor.immutable();
    }

    /** Legacy convenience constructor (no source anchor). */
    public LandmarkRecord(final String name, final String templateId, final BlockPos pos,
                          final Rotation rotation, final Mirror mirror, final String zone) {
        this(name, templateId, pos, rotation, mirror, zone, null);
    }

    public CompoundTag toTag() {
        final CompoundTag t = new CompoundTag();
        t.putString("Name", this.name);
        t.putString("Template", this.templateId);
        t.putInt("PosX", this.pos.getX());
        t.putInt("PosY", this.pos.getY());
        t.putInt("PosZ", this.pos.getZ());
        t.putInt("Rotation", this.rotation.ordinal());
        t.putString("Mirror", this.mirror.getSerializedName());
        t.putString("Zone", this.zone);
        if (this.sourceAnchor != null) {
            t.putInt("AnchorX", this.sourceAnchor.getX());
            t.putInt("AnchorY", this.sourceAnchor.getY());
            t.putInt("AnchorZ", this.sourceAnchor.getZ());
        }
        return t;
    }

    public static LandmarkRecord fromTag(final CompoundTag t) {
        final BlockPos anchor = t.contains("AnchorX", Tag.TAG_INT) && t.contains("AnchorY", Tag.TAG_INT)
                && t.contains("AnchorZ", Tag.TAG_INT)
                ? new BlockPos(t.getInt("AnchorX"), t.getInt("AnchorY"), t.getInt("AnchorZ")) : null;
        return new LandmarkRecord(
                t.getString("Name"),
                t.getString("Template"),
                new BlockPos(t.getInt("PosX"), t.getInt("PosY"), t.getInt("PosZ")),
                Rotation.values()[Math.floorMod(t.getInt("Rotation"), 4)],
                PlacedNode.mirrorByName(t.getString("Mirror")),
                t.getString("Zone"),
                anchor);
    }
}