package com.physmod.content.handle;

/**
 * Material family of a handle block. {@link #IRON} is the base variant; {@link #COPPER} is crafted
 * from an iron handle + copper nugget; {@link #DYED} covers the 16 dye colors (the concrete
 * {@link net.minecraft.world.item.DyeColor} is stored on the block itself).
 */
public enum HandleVariant {
    IRON,
    COPPER,
    DYED
}