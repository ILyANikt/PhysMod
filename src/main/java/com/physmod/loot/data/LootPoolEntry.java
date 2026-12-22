package com.physmod.loot.data;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.item.ItemStack;
import org.jetbrains.annotations.Nullable;

/**
 * One weighted entry in a {@link com.physmod.loot.entity.LootSpotEntity}'s server-side loot pool.
 * Preserves the full {@link ItemStack} NBT (enchantments, durability, ammo/attachments, modded tags).
 */
public record LootPoolEntry(ItemStack stack, int weight) {
    public LootPoolEntry {
        stack = stack == null ? ItemStack.EMPTY : stack.copy();
        weight = Math.max(1, weight);
    }

    public CompoundTag toTag() {
        final CompoundTag tag = new CompoundTag();
        tag.put("Item", this.stack.save(new CompoundTag()));
        tag.putInt("Weight", this.weight);
        return tag;
    }

    @Nullable
    public static LootPoolEntry fromTag(final CompoundTag tag) {
        if (tag == null || !tag.contains("Item", CompoundTag.TAG_COMPOUND)) {
            return null;
        }
        final ItemStack loaded = ItemStack.of(tag.getCompound("Item"));
        if (loaded.isEmpty()) {
            return null;
        }
        final int w = Math.max(1, tag.getInt("Weight"));
        return new LootPoolEntry(loaded, w);
    }
}
