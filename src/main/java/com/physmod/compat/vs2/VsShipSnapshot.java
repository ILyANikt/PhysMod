package com.physmod.compat.vs2;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;

/**
 * Pure NBT data model of ONE captured Valkyrien Skies 2 ship for the subsystem-transfer snapshot
 * (13.5 PART L3). Imports <b>no VS2 / JOML / registry types</b> — block states and block-entity / light /
 * loot payloads are carried as <b>opaque</b> {@link CompoundTag}s, so the model round-trips headless
 * without a registry bootstrap. {@link VsShipOps} produces the state tags via {@code NbtUtils} at capture
 * and interprets them at place.
 *
 * <p><b>Frames:</b>
 * <ul>
 *   <li>{@code worldMinRel*} — the ship's world-space AABB min corner relative to the capture origin
 *       (double). Placement transforms this offset to find the new world anchor.</li>
 *   <li>{@code yardMin*} — the ship's shipyard-space AABB min corner (absolute integer shipyard coords).
 *       Block / light / loot offsets are stored relative to it so they stay small and exact.</li>
 *   <li>Blocks carry integer offsets from {@code yardMin}; lights/loot carry double offsets (their
 *       positions are fractional shipyard coordinates).</li>
 * </ul>
 *
 * <p>The snapshot records ship <b>scale + identity (slug) + bind-time content</b> — NOT the opaque
 * {@code vs_core.serializePipeline} bytes. Restore is always snapshot → static re-place → re-assemble
 * (never raw NBT resurrection of live physics).
 */
public final class VsShipSnapshot {

    // Per-ship keys (inside the "vs2" hook sub-tag's "Ships" list).
    public static final String KEY_OLD_ID = "OldId";
    public static final String KEY_SLUG = "Slug";
    public static final String KEY_SCALE = "Scale";
    public static final String KEY_WORLD_MIN_X = "WorldMinX";
    public static final String KEY_WORLD_MIN_Y = "WorldMinY";
    public static final String KEY_WORLD_MIN_Z = "WorldMinZ";
    public static final String KEY_YARD_MIN_X = "YardMinX";
    public static final String KEY_YARD_MIN_Y = "YardMinY";
    public static final String KEY_YARD_MIN_Z = "YardMinZ";
    public static final String KEY_BLOCKS = "Blocks";
    public static final String KEY_LIGHTS = "Lights";
    public static final String KEY_LOOT = "Loot";

    // Block entry keys.
    public static final String KEY_BX = "X";
    public static final String KEY_BY = "Y";
    public static final String KEY_BZ = "Z";
    public static final String KEY_STATE = "State";
    public static final String KEY_BE = "Be";

    // Light / loot entry keys (offsets relative to yardMin).
    public static final String KEY_LX = "X";
    public static final String KEY_LY = "Y";
    public static final String KEY_LZ = "Z";
    public static final String KEY_LIGHT = "Light";
    public static final String KEY_YAW = "Yaw";
    public static final String KEY_PITCH = "Pitch";
    public static final String KEY_ROLL = "Roll";
    public static final String KEY_NBT = "Nbt";

    public long oldShipId = -1L;
    public String slug = "";
    public double scale = 1.0d;
    public double worldMinRelX;
    public double worldMinRelY;
    public double worldMinRelZ;
    public int yardMinX;
    public int yardMinY;
    public int yardMinZ;
    public final List<BlockEntry> blocks = new ArrayList<>();
    public final List<LightEntry> lights = new ArrayList<>();
    public final List<LootEntry> loot = new ArrayList<>();

    /** One captured ship block: integer offset from {@code yardMin} + opaque state/BE tags. */
    public static final class BlockEntry {
        public final int x;
        public final int y;
        public final int z;
        public final CompoundTag state;
        @Nullable
        public final CompoundTag be;

        public BlockEntry(final int x, final int y, final int z, final CompoundTag state, @Nullable final CompoundTag be) {
            this.x = x;
            this.y = y;
            this.z = z;
            this.state = state;
            this.be = be;
        }
    }

    /** One ship-bound VS_SHIP light: double offset from {@code yardMin} + opaque LightData tag. */
    public static final class LightEntry {
        public final double x;
        public final double y;
        public final double z;
        public final CompoundTag light;

        public LightEntry(final double x, final double y, final double z, final CompoundTag light) {
            this.x = x;
            this.y = y;
            this.z = z;
            this.light = light;
        }
    }

    /** One ship-bound loot spot: double offset from {@code yardMin} + pose + opaque entity NBT. */
    public static final class LootEntry {
        public final double x;
        public final double y;
        public final double z;
        public final float yaw;
        public final float pitch;
        public final float roll;
        public final CompoundTag nbt;

        public LootEntry(final double x, final double y, final double z,
                         final float yaw, final float pitch, final float roll, final CompoundTag nbt) {
            this.x = x;
            this.y = y;
            this.z = z;
            this.yaw = yaw;
            this.pitch = pitch;
            this.roll = roll;
            this.nbt = nbt;
        }
    }

    // ------------------------------------------------------------------
    // NBT round-trip (legacy-absent-safe: every read guards its key)
    // ------------------------------------------------------------------

    public CompoundTag toTag() {
        final CompoundTag t = new CompoundTag();
        t.putLong(KEY_OLD_ID, this.oldShipId);
        t.putString(KEY_SLUG, this.slug == null ? "" : this.slug);
        t.putDouble(KEY_SCALE, this.scale);
        t.putDouble(KEY_WORLD_MIN_X, this.worldMinRelX);
        t.putDouble(KEY_WORLD_MIN_Y, this.worldMinRelY);
        t.putDouble(KEY_WORLD_MIN_Z, this.worldMinRelZ);
        t.putInt(KEY_YARD_MIN_X, this.yardMinX);
        t.putInt(KEY_YARD_MIN_Y, this.yardMinY);
        t.putInt(KEY_YARD_MIN_Z, this.yardMinZ);

        final ListTag blockList = new ListTag();
        for (final BlockEntry b : this.blocks) {
            final CompoundTag bt = new CompoundTag();
            bt.putInt(KEY_BX, b.x);
            bt.putInt(KEY_BY, b.y);
            bt.putInt(KEY_BZ, b.z);
            bt.put(KEY_STATE, b.state);
            if (b.be != null && !b.be.isEmpty()) {
                bt.put(KEY_BE, b.be);
            }
            blockList.add(bt);
        }
        t.put(KEY_BLOCKS, blockList);

        final ListTag lightList = new ListTag();
        for (final LightEntry l : this.lights) {
            final CompoundTag lt = new CompoundTag();
            lt.putDouble(KEY_LX, l.x);
            lt.putDouble(KEY_LY, l.y);
            lt.putDouble(KEY_LZ, l.z);
            lt.put(KEY_LIGHT, l.light);
            lightList.add(lt);
        }
        t.put(KEY_LIGHTS, lightList);

        final ListTag lootList = new ListTag();
        for (final LootEntry e : this.loot) {
            final CompoundTag et = new CompoundTag();
            et.putDouble(KEY_LX, e.x);
            et.putDouble(KEY_LY, e.y);
            et.putDouble(KEY_LZ, e.z);
            et.putFloat(KEY_YAW, e.yaw);
            et.putFloat(KEY_PITCH, e.pitch);
            et.putFloat(KEY_ROLL, e.roll);
            et.put(KEY_NBT, e.nbt);
            lootList.add(et);
        }
        t.put(KEY_LOOT, lootList);
        return t;
    }

    public static VsShipSnapshot fromTag(final CompoundTag t) {
        final VsShipSnapshot s = new VsShipSnapshot();
        if (t == null) {
            return s;
        }
        s.oldShipId = t.contains(KEY_OLD_ID, Tag.TAG_LONG) ? t.getLong(KEY_OLD_ID) : -1L;
        s.slug = t.getString(KEY_SLUG);
        s.scale = t.contains(KEY_SCALE, Tag.TAG_DOUBLE) ? t.getDouble(KEY_SCALE) : 1.0d;
        s.worldMinRelX = t.getDouble(KEY_WORLD_MIN_X);
        s.worldMinRelY = t.getDouble(KEY_WORLD_MIN_Y);
        s.worldMinRelZ = t.getDouble(KEY_WORLD_MIN_Z);
        s.yardMinX = t.getInt(KEY_YARD_MIN_X);
        s.yardMinY = t.getInt(KEY_YARD_MIN_Y);
        s.yardMinZ = t.getInt(KEY_YARD_MIN_Z);

        if (t.contains(KEY_BLOCKS, Tag.TAG_LIST)) {
            final ListTag list = t.getList(KEY_BLOCKS, Tag.TAG_COMPOUND);
            for (int i = 0; i < list.size(); i++) {
                final CompoundTag bt = list.getCompound(i);
                final CompoundTag state = bt.getCompound(KEY_STATE);
                final CompoundTag be = bt.contains(KEY_BE, Tag.TAG_COMPOUND) ? bt.getCompound(KEY_BE) : null;
                s.blocks.add(new BlockEntry(bt.getInt(KEY_BX), bt.getInt(KEY_BY), bt.getInt(KEY_BZ), state, be));
            }
        }
        if (t.contains(KEY_LIGHTS, Tag.TAG_LIST)) {
            final ListTag list = t.getList(KEY_LIGHTS, Tag.TAG_COMPOUND);
            for (int i = 0; i < list.size(); i++) {
                final CompoundTag lt = list.getCompound(i);
                s.lights.add(new LightEntry(lt.getDouble(KEY_LX), lt.getDouble(KEY_LY), lt.getDouble(KEY_LZ),
                        lt.getCompound(KEY_LIGHT)));
            }
        }
        if (t.contains(KEY_LOOT, Tag.TAG_LIST)) {
            final ListTag list = t.getList(KEY_LOOT, Tag.TAG_COMPOUND);
            for (int i = 0; i < list.size(); i++) {
                final CompoundTag et = list.getCompound(i);
                s.loot.add(new LootEntry(et.getDouble(KEY_LX), et.getDouble(KEY_LY), et.getDouble(KEY_LZ),
                        et.getFloat(KEY_YAW), et.getFloat(KEY_PITCH), et.getFloat(KEY_ROLL), et.getCompound(KEY_NBT)));
            }
        }
        return s;
    }
}
