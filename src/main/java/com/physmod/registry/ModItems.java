package com.physmod.registry;

import com.physmod.PhysMod;
import com.physmod.content.handle.HandleBlock;
import com.physmod.content.rope.RopeItem;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.DyeColor;
import net.minecraft.world.item.Item;
import net.minecraftforge.registries.DeferredRegister;
import net.minecraftforge.registries.ForgeRegistries;
import net.minecraftforge.registries.RegistryObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;

public final class ModItems {
    public static final DeferredRegister<Item> ITEMS =
            DeferredRegister.create(ForgeRegistries.ITEMS, PhysMod.MOD_ID);

    // ---------------------------------------------------------------------------------------------
    // HANDLE block items — 18 variants, names mirror ModBlocks
    // ---------------------------------------------------------------------------------------------

    public static final RegistryObject<Item> IRON_HANDLE =
            ITEMS.register("iron_handle", () -> new BlockItem(ModBlocks.IRON_HANDLE.get(), new Item.Properties()));
    public static final RegistryObject<Item> COPPER_HANDLE =
            ITEMS.register("copper_handle", () -> new BlockItem(ModBlocks.COPPER_HANDLE.get(), new Item.Properties()));

    public static final Map<DyeColor, RegistryObject<Item>> DYED_HANDLES;

    /** All 18 handle block items (iron, copper, 16 dye). Shown in the FrontMine creative tab. */
    public static final List<RegistryObject<Item>> HANDLES;

    static {
        final Map<DyeColor, RegistryObject<Item>> dyed = new EnumMap<>(DyeColor.class);
        for (final DyeColor dye : DyeColor.values()) {
            dyed.put(dye, ITEMS.register(dye.getName() + "_handle",
                    () -> new BlockItem(ModBlocks.DYED_HANDLES.get(dye).get(), new Item.Properties())));
        }
        DYED_HANDLES = Collections.unmodifiableMap(dyed);

        final List<RegistryObject<Item>> all = new ArrayList<>(18);
        all.add(IRON_HANDLE);
        all.add(COPPER_HANDLE);
        all.addAll(dyed.values());
        HANDLES = Collections.unmodifiableList(all);
    }

    // ---------------------------------------------------------------------------------------------
    // ROPE — holder block items + rope coupling (consumed on attach, dropped on sever)
    // ---------------------------------------------------------------------------------------------

    public static final RegistryObject<Item> ROPE_WINCH =
            ITEMS.register("rope_winch", () -> new BlockItem(ModBlocks.ROPE_WINCH.get(), new Item.Properties()));
    public static final RegistryObject<Item> ROPE_CONNECTOR =
            ITEMS.register("rope_connector", () -> new BlockItem(ModBlocks.ROPE_CONNECTOR.get(), new Item.Properties()));
    public static final RegistryObject<Item> ROPE_COUPLING =
            ITEMS.register("rope_coupling", RopeItem::new);

    // ---------------------------------------------------------------------------------------------
    // CUSTOM AMBIENT — Sound Player block item + Sound Configurator wand
    // ---------------------------------------------------------------------------------------------

    public static final RegistryObject<Item> SOUND_PLAYER =
            ITEMS.register("sound_player", () -> new BlockItem(ModBlocks.SOUND_PLAYER.get(), new Item.Properties()));
    public static final RegistryObject<Item> SOUND_CONFIGURATOR =
            ITEMS.register("sound_configurator", com.physmod.ambient.content.SoundConfiguratorItem::new);

    // ---------------------------------------------------------------------------------------------
    // LOOT SPOTS & CUSTOM LIGHTS — Creative editor wand tools
    // ---------------------------------------------------------------------------------------------

    public static final RegistryObject<Item> LOOT_SPOT_EDITOR =
            ITEMS.register("loot_spot_editor", com.physmod.loot.item.LootSpotEditorItem::new);

    public static final RegistryObject<Item> LIGHT_EDITOR =
            ITEMS.register("light_editor", com.physmod.lights.item.LightEditorItem::new);

    public static final RegistryObject<Item> FLASHLIGHT =
            ITEMS.register("flashlight", () -> new com.physmod.lights.item.FlashlightItem(false));
    public static final RegistryObject<Item> IR_FLASHLIGHT =
            ITEMS.register("ir_flashlight", () -> new com.physmod.lights.item.FlashlightItem(true));

    public static final RegistryObject<Item> STRUCTURE_ANCHOR =
            ITEMS.register("structure_anchor", () -> new com.physmod.structure.StructureAnchorItem(
                    ModBlocks.STRUCTURE_ANCHOR.get(), new Item.Properties()));

    /** Mapgen 13.1: Structure Wand — multi-box bounds editor for Structure Anchors (add/cut CSG). */
    public static final RegistryObject<Item> STRUCTURE_WAND =
            ITEMS.register("structure_wand", com.physmod.structure.StructureConfiguratorItem::new);

    // ---------------------------------------------------------------------------------------------
    // POSTFX — Visual Field block item + Creative CSG Visual Configurator wand
    // ---------------------------------------------------------------------------------------------

    public static final RegistryObject<Item> VISUAL_FIELD =
            ITEMS.register("visual_field", () -> new BlockItem(ModBlocks.VISUAL_FIELD.get(), new Item.Properties()));
    public static final RegistryObject<Item> VISUAL_CONFIGURATOR =
            ITEMS.register("visual_configurator", com.physmod.postfx.content.VisualConfiguratorItem::new);
    public static final RegistryObject<Item> FOG_EMITTER =
            ITEMS.register("fog_emitter", () -> new BlockItem(ModBlocks.FOG_EMITTER.get(), new Item.Properties()));
    public static final RegistryObject<Item> BATTERY =
            ITEMS.register("battery", com.physmod.lights.item.BatteryItem::new);

    // ---------------------------------------------------------------------------------------------
    // IR & NVG — Wearable GPNVG-18 Night Vision + Armored IR Spotlight & IR Optics Blocks
    // ---------------------------------------------------------------------------------------------

    public static final RegistryObject<Item> PNV10T =
            ITEMS.register("pnv10t", () -> new com.physmod.nvg.NvgItem(com.physmod.nvg.NvgItem.NvgTier.GEN1_PNV10T));
    public static final RegistryObject<Item> PVS14 =
            ITEMS.register("pvs14", () -> new com.physmod.nvg.NvgItem(com.physmod.nvg.NvgItem.NvgTier.GEN2_PVS14));
    public static final RegistryObject<Item> PVS23 =
            ITEMS.register("pvs23", () -> new com.physmod.nvg.NvgItem(com.physmod.nvg.NvgItem.NvgTier.GEN2_PVS23));
    public static final RegistryObject<Item> GPNVG =
            ITEMS.register("gpnvg", () -> new com.physmod.nvg.NvgItem(com.physmod.nvg.NvgItem.NvgTier.GEN3_GPNVG18));
    public static final RegistryObject<Item> GPNVG_TAN =
            ITEMS.register("gpnvg_tan", () -> new com.physmod.nvg.NvgItem(com.physmod.nvg.NvgItem.NvgTier.GEN3_GPNVG18_TAN));
    public static final RegistryObject<Item> IR_SPOTLIGHT =
            ITEMS.register("ir_spotlight", () -> new BlockItem(ModBlocks.IR_SPOTLIGHT.get(), new Item.Properties()));
    public static final RegistryObject<Item> SPOTLIGHT =
            ITEMS.register("spotlight", () -> new BlockItem(ModBlocks.SPOTLIGHT.get(), new Item.Properties()));
    public static final RegistryObject<Item> IR_OPTICS =
            ITEMS.register("ir_optics", () -> new BlockItem(ModBlocks.IR_OPTICS.get(), new Item.Properties()));
    public static final RegistryObject<Item> BINOCULARS =
            ITEMS.register("binoculars", com.physmod.nvg.BinocularsItem::new);

    // ---------------------------------------------------------------------------------------------
    // FLARE GUN & SIGNAL SHELLS — Native break-action flare pistol + 6 FlareColor shell variants
    // ---------------------------------------------------------------------------------------------

    public static final RegistryObject<Item> FLARE_GUN =
            ITEMS.register("flare_gun", com.physmod.flare.FlareGunItem::new);

    public static final Map<com.physmod.flare.FlareColor, RegistryObject<Item>> FLARE_SHELLS_BY_COLOR;
    public static final List<RegistryObject<Item>> FLARE_SHELLS;

    static {
        final Map<com.physmod.flare.FlareColor, RegistryObject<Item>> byColor =
                new EnumMap<>(com.physmod.flare.FlareColor.class);
        final List<RegistryObject<Item>> allShells = new ArrayList<>(com.physmod.flare.FlareColor.values().length);
        for (final com.physmod.flare.FlareColor color : com.physmod.flare.FlareColor.values()) {
            final RegistryObject<Item> reg = ITEMS.register(
                    color.itemId(),
                    () -> new com.physmod.flare.FlareShellItem(color));
            byColor.put(color, reg);
            allShells.add(reg);
        }
        FLARE_SHELLS_BY_COLOR = Collections.unmodifiableMap(byColor);
        FLARE_SHELLS = Collections.unmodifiableList(allShells);
    }

    // ---------------------------------------------------------------------------------------------
    // THROWABLE CHEMLIGHTS — 16 DyeColor variants (hand-held + thrown glowing sticks)
    // ---------------------------------------------------------------------------------------------

    public static final Map<DyeColor, RegistryObject<Item>> DYED_CHEMLIGHTS;
    public static final RegistryObject<Item> IR_CHEMLIGHT;
    public static final List<RegistryObject<Item>> CHEMLIGHTS;

    static {
        final Map<DyeColor, RegistryObject<Item>> dyedChem = new EnumMap<>(DyeColor.class);
        final List<RegistryObject<Item>> allChem = new ArrayList<>(17);
        for (final DyeColor dye : DyeColor.values()) {
            final RegistryObject<Item> reg = ITEMS.register(
                    dye.getName() + "_chemlight",
                    () -> new com.physmod.chemlight.ChemlightItem(dye));
            dyedChem.put(dye, reg);
            allChem.add(reg);
        }
        IR_CHEMLIGHT = ITEMS.register("ir_chemlight", () -> new com.physmod.chemlight.ChemlightItem(DyeColor.BLACK, true));
        allChem.add(IR_CHEMLIGHT);
        DYED_CHEMLIGHTS = Collections.unmodifiableMap(dyedChem);
        CHEMLIGHTS = Collections.unmodifiableList(allChem);
    }

    // ---------------------------------------------------------------------------------------------
    // LOGO — hidden icon-only item for the FrontMine creative tab (excluded from displayItems)
    // ---------------------------------------------------------------------------------------------

    public static final RegistryObject<Item> LOGO =
            ITEMS.register("logo", () -> new Item(new Item.Properties()));

    private ModItems() {
    }
}