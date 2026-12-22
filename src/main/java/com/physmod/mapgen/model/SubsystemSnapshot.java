package com.physmod.mapgen.model;

import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.Tag;
import org.jetbrains.annotations.Nullable;

/**
 * Metadata snapshot of a FrontMine mod subsystem captured inside a template region (mapgen 13.2).
 *
 * <p>These are <b>legacy metadata snapshots</b> (mapgen 13.2): the base pipeline captures and
 * persists them for diagnostics/GUI counts. Since 13.5 PART L1 the actual re-materialization of
 * Loot/Lights/Fog/VisualField/SoundPlayer on paste runs through the {@code TransferHooks} SPI
 * (per-hook snapshots in {@code MapTemplate.transferTag()}); loot spots and lights bound to an
 * in-region anchor are additionally re-materialized by the anchor's own {@code materializeCopy}.
 *
 * <p>{@code relPos} is the subsystem anchor block position relative to the capture min corner.
 * {@code config} holds the subsystem-specific NBT (LightData/FogEmitterConfig/VisualFieldConfig tags,
 * SoundPlayer config fields, or LootSpot entity NBT). {@code zones} holds the CSG {@code ZoneSet.save()}
 * list for VisualField / SoundPlayer (null for the others).
 */
public record SubsystemSnapshot(Kind kind, BlockPos relPos, CompoundTag config, @Nullable CompoundTag zones) {

    public enum Kind {
        LOOT_SPOT("loot_spot"),
        LIGHT("light"),
        FOG_EMITTER("fog_emitter"),
        VISUAL_FIELD("visual_field"),
        SOUND_PLAYER("sound_player");

        private final String serialName;

        Kind(final String serialName) {
            this.serialName = serialName;
        }

        public String serialName() {
            return this.serialName;
        }

        public static Kind byName(final String name) {
            for (final Kind k : values()) {
                if (k.serialName.equals(name)) {
                    return k;
                }
            }
            return LOOT_SPOT;
        }
    }

    public SubsystemSnapshot {
        kind = kind == null ? Kind.LOOT_SPOT : kind;
        relPos = relPos == null ? BlockPos.ZERO : relPos.immutable();
        config = config == null ? new CompoundTag() : config.copy();
        zones = zones == null ? null : zones.copy();
    }

    public CompoundTag toTag() {
        final CompoundTag t = new CompoundTag();
        t.putString("Kind", this.kind.serialName());
        t.putInt("RelX", this.relPos.getX());
        t.putInt("RelY", this.relPos.getY());
        t.putInt("RelZ", this.relPos.getZ());
        t.put("Config", this.config.copy());
        if (this.zones != null) {
            t.put("Zones", this.zones.copy());
        }
        return t;
    }

    public static SubsystemSnapshot fromTag(final CompoundTag t) {
        final BlockPos rel = new BlockPos(t.getInt("RelX"), t.getInt("RelY"), t.getInt("RelZ"));
        final CompoundTag config = t.contains("Config", Tag.TAG_COMPOUND) ? t.getCompound("Config").copy() : new CompoundTag();
        final CompoundTag zones = t.contains("Zones", Tag.TAG_COMPOUND) ? t.getCompound("Zones").copy() : null;
        return new SubsystemSnapshot(Kind.byName(t.getString("Kind")), rel, config, zones);
    }
}
