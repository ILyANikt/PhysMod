package com.physmod.mapgen.model;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.Tag;
import net.minecraft.world.phys.Vec3;

/**
 * Full-fidelity entity snapshot captured on top of vanilla {@code StructureTemplate} (mapgen 13.2).
 *
 * <p>Vanilla {@code fillFromWorld(includeEntities=true)} loses passengers (MC-103452) and swallows
 * mod-entity exceptions. We additionally store {@code entity.save(...)} NBT (which <b>does</b> include
 * the {@code Passengers} list, mod fields, {@code PersistenceRequired}, etc.) plus the entity position
 * relative to the capture origin. At placement the {@link com.physmod.mapgen.place.TemplatePlacer}
 * spawns from these snapshots with a fresh UUID, rewritten Pos and rotated/mirrored yaw — passengers
 * round-trip through {@code EntityType.create}.
 *
 * @param relPos entity feet position relative to the capture min corner (template-local, blocks)
 * @param nbt    full {@code entity.save} compound (includes id/Pos/UUID; UUID/Pos are rewritten on paste)
 */
public record EntitySnapshot(Vec3 relPos, CompoundTag nbt) {

    public EntitySnapshot {
        relPos = relPos == null ? Vec3.ZERO : relPos;
        nbt = nbt == null ? new CompoundTag() : nbt.copy();
    }

    public CompoundTag toTag() {
        final CompoundTag t = new CompoundTag();
        t.putDouble("RelX", this.relPos.x);
        t.putDouble("RelY", this.relPos.y);
        t.putDouble("RelZ", this.relPos.z);
        t.put("Nbt", this.nbt.copy());
        return t;
    }

    public static EntitySnapshot fromTag(final CompoundTag t) {
        final Vec3 rel = new Vec3(t.getDouble("RelX"), t.getDouble("RelY"), t.getDouble("RelZ"));
        final CompoundTag nbt = t.contains("Nbt", Tag.TAG_COMPOUND) ? t.getCompound("Nbt").copy() : new CompoundTag();
        return new EntitySnapshot(rel, nbt);
    }
}
