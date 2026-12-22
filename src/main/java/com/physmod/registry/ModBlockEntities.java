package com.physmod.registry;

import com.physmod.PhysMod;
import com.physmod.compat.create.CreateCompat;
import com.physmod.content.handle.HandleBlock;
import com.physmod.content.handle.HandleBlockEntity;
import com.physmod.content.rope.RopeConnectorBlockEntity;
import com.physmod.content.rope.RopeWinchBlockEntity;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.minecraftforge.registries.DeferredRegister;
import net.minecraftforge.registries.ForgeRegistries;
import net.minecraftforge.registries.RegistryObject;

public final class ModBlockEntities {
    public static final DeferredRegister<BlockEntityType<?>> BLOCK_ENTITIES =
            DeferredRegister.create(ForgeRegistries.BLOCK_ENTITY_TYPES, PhysMod.MOD_ID);

    /** Single block entity type shared by all 18 handle variants. */
    public static final RegistryObject<BlockEntityType<HandleBlockEntity>> HANDLE =
            BLOCK_ENTITIES.register("handle", () -> BlockEntityType.Builder.of(
                    HandleBlockEntity::new,
                    ModBlocks.HANDLES.stream().map(RegistryObject::get).toArray(HandleBlock[]::new)
            ).build(null));

    /** Rope winch block entity. The factory yields the Create kinetic BE when Create 0.5.1 is
     *  present (bug 4), otherwise the autonomous manual+redstone BE. Typed to {@link BlockEntity}
     *  because the kinetic variant extends Create's KineticBlockEntity, not RopeWinchBlockEntity. */
    public static final RegistryObject<BlockEntityType<BlockEntity>> ROPE_WINCH =
            BLOCK_ENTITIES.register("rope_winch", () -> BlockEntityType.Builder.<BlockEntity>of(
                    (pos, state) -> CreateCompat.isLoaded()
                            ? CreateCompat.newWinchBE(pos, state)
                            : new RopeWinchBlockEntity(pos, state),
                    ModBlocks.ROPE_WINCH.get()
            ).build(null));

    /** Rope connector block entity (static anchor). */
    public static final RegistryObject<BlockEntityType<RopeConnectorBlockEntity>> ROPE_CONNECTOR =
            BLOCK_ENTITIES.register("rope_connector", () -> BlockEntityType.Builder.of(
                    RopeConnectorBlockEntity::new, ModBlocks.ROPE_CONNECTOR.get()
            ).build(null));

    /** Custom Ambient Sound Player block entity (zones + playlist config). */
    public static final RegistryObject<BlockEntityType<com.physmod.ambient.content.SoundPlayerBlockEntity>> SOUND_PLAYER =
            BLOCK_ENTITIES.register("sound_player", () -> BlockEntityType.Builder.of(
                    com.physmod.ambient.content.SoundPlayerBlockEntity::new, ModBlocks.SOUND_PLAYER.get()
            ).build(null));

    /** Invisible structure anchor carrying bound Loot Spot &amp; Custom Light templates across copies/rotations. */
    public static final RegistryObject<BlockEntityType<com.physmod.structure.StructureAnchorBlockEntity>> STRUCTURE_ANCHOR =
            BLOCK_ENTITIES.register("structure_anchor", () -> BlockEntityType.Builder.of(
                    com.physmod.structure.StructureAnchorBlockEntity::new, ModBlocks.STRUCTURE_ANCHOR.get()
            ).build(null));

    /** PostFX Visual Field block entity (CSG zones + preset/filter config). */
    public static final RegistryObject<BlockEntityType<com.physmod.postfx.content.VisualFieldBlockEntity>> VISUAL_FIELD =
            BLOCK_ENTITIES.register("visual_field", () -> BlockEntityType.Builder.of(
                    com.physmod.postfx.content.VisualFieldBlockEntity::new, ModBlocks.VISUAL_FIELD.get()
            ).build(null));

    /** Placeable 3D Fog & Dust Volume Emitter block entity. */
    public static final RegistryObject<BlockEntityType<com.physmod.postfx.content.FogEmitterBlockEntity>> FOG_EMITTER =
            BLOCK_ENTITIES.register("fog_emitter", () -> BlockEntityType.Builder.of(
                    com.physmod.postfx.content.FogEmitterBlockEntity::new, ModBlocks.FOG_EMITTER.get()
            ).build(null));

    /** Placeable 6-way Visible &amp; Infrared (IR) Spotlight block entity (works on buildings &amp; VS2 ships). */
    public static final RegistryObject<BlockEntityType<com.physmod.nvg.IrSpotlightBlockEntity>> IR_SPOTLIGHT =
            BLOCK_ENTITIES.register("ir_spotlight", () -> BlockEntityType.Builder.of(
                    com.physmod.nvg.IrSpotlightBlockEntity::new,
                    ModBlocks.IR_SPOTLIGHT.get(),
                    ModBlocks.SPOTLIGHT.get()
            ).build(null));

    /** Placeable 4-way Infrared (IR) Observation Optics / Periscope block entity. */
    public static final RegistryObject<BlockEntityType<com.physmod.nvg.IrOpticsBlockEntity>> IR_OPTICS =
            BLOCK_ENTITIES.register("ir_optics", () -> BlockEntityType.Builder.of(
                    com.physmod.nvg.IrOpticsBlockEntity::new, ModBlocks.IR_OPTICS.get()
            ).build(null));

    private ModBlockEntities() {
    }
}