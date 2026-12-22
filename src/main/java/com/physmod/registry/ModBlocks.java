package com.physmod.registry;

import com.physmod.PhysMod;
import com.physmod.compat.create.CreateCompat;
import com.physmod.content.handle.HandleBlock;
import com.physmod.content.handle.HandleVariant;
import com.physmod.content.rope.RopeConnectorBlock;
import com.physmod.content.rope.RopeWinchBlock;
import net.minecraft.world.item.DyeColor;
import net.minecraft.world.level.block.Block;
import net.minecraftforge.registries.DeferredRegister;
import net.minecraftforge.registries.ForgeRegistries;
import net.minecraftforge.registries.RegistryObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;

public final class ModBlocks {
    public static final DeferredRegister<Block> BLOCKS =
            DeferredRegister.create(ForgeRegistries.BLOCKS, PhysMod.MOD_ID);

    // ---------------------------------------------------------------------------------------------
    // HANDLE — 18 variants (iron, copper, 16 dye)
    // ---------------------------------------------------------------------------------------------

    public static final RegistryObject<HandleBlock> IRON_HANDLE =
            BLOCKS.register("iron_handle", () -> new HandleBlock(HandleVariant.IRON, null));
    public static final RegistryObject<HandleBlock> COPPER_HANDLE =
            BLOCKS.register("copper_handle", () -> new HandleBlock(HandleVariant.COPPER, null));

    /** Dyed handles keyed by dye color (registration name = {@code <color>_handle}). */
    public static final Map<DyeColor, RegistryObject<HandleBlock>> DYED_HANDLES;

    /** All 18 handle variants: iron, copper, then the 16 dye colors in {@link DyeColor} order. */
    public static final List<RegistryObject<HandleBlock>> HANDLES;

    static {
        final Map<DyeColor, RegistryObject<HandleBlock>> dyed = new EnumMap<>(DyeColor.class);
        for (final DyeColor dye : DyeColor.values()) {
            dyed.put(dye, BLOCKS.register(dye.getName() + "_handle", () -> new HandleBlock(HandleVariant.DYED, dye)));
        }
        DYED_HANDLES = Collections.unmodifiableMap(dyed);

        final List<RegistryObject<HandleBlock>> all = new ArrayList<>(18);
        all.add(IRON_HANDLE);
        all.add(COPPER_HANDLE);
        all.addAll(dyed.values());
        HANDLES = Collections.unmodifiableList(all);
    }

    // ---------------------------------------------------------------------------------------------
    // ROPE — winch (active length control) + connector (static anchor)
    // ---------------------------------------------------------------------------------------------

    public static final RegistryObject<RopeWinchBlock> ROPE_WINCH =
            BLOCKS.register("rope_winch", () -> CreateCompat.isLoaded()
                    ? CreateCompat.newWinchBlock()   // Create kinetic variant (implements IRotate)
                    : new RopeWinchBlock());         // autonomous variant (manual + redstone)
    public static final RegistryObject<RopeConnectorBlock> ROPE_CONNECTOR =
            BLOCKS.register("rope_connector", RopeConnectorBlock::new);

    // ---------------------------------------------------------------------------------------------
    // CUSTOM AMBIENT — Sound Player (zone anchor + playlist GUI)
    // ---------------------------------------------------------------------------------------------

    public static final RegistryObject<com.physmod.ambient.content.SoundPlayerBlock> SOUND_PLAYER =
            BLOCKS.register("sound_player", com.physmod.ambient.content.SoundPlayerBlock::new);

    // ---------------------------------------------------------------------------------------------
    // STRUCTURE ANCHOR — invisible NBT anchor for WorldEdit/clone/procedural mapgen loot & lights
    // ---------------------------------------------------------------------------------------------

    public static final RegistryObject<com.physmod.structure.StructureAnchorBlock> STRUCTURE_ANCHOR =
            BLOCKS.register("structure_anchor", com.physmod.structure.StructureAnchorBlock::new);

    // ---------------------------------------------------------------------------------------------
    // POSTFX — Visual Field (CSG zone anchor for visual post-processing)
    // ---------------------------------------------------------------------------------------------

    public static final RegistryObject<com.physmod.postfx.content.VisualFieldBlock> VISUAL_FIELD =
            BLOCKS.register("visual_field", com.physmod.postfx.content.VisualFieldBlock::new);

    public static final RegistryObject<com.physmod.postfx.content.FogEmitterBlock> FOG_EMITTER =
            BLOCKS.register("fog_emitter", com.physmod.postfx.content.FogEmitterBlock::new);

    // ---------------------------------------------------------------------------------------------
    // IR & NVG — Armored IR Spotlight & IR Observation Optics (buildings + VS2 vehicles)
    // ---------------------------------------------------------------------------------------------

    public static final RegistryObject<com.physmod.nvg.IrSpotlightBlock> IR_SPOTLIGHT =
            BLOCKS.register("ir_spotlight", () -> new com.physmod.nvg.IrSpotlightBlock(true));

    public static final RegistryObject<com.physmod.nvg.IrSpotlightBlock> SPOTLIGHT =
            BLOCKS.register("spotlight", () -> new com.physmod.nvg.IrSpotlightBlock(false));

    public static final RegistryObject<com.physmod.nvg.IrOpticsBlock> IR_OPTICS =
            BLOCKS.register("ir_optics", com.physmod.nvg.IrOpticsBlock::new);

    private ModBlocks() {
    }
}