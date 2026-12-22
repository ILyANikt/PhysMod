package com.physmod.elevator;

import com.physmod.PhysMod;
import com.physmod.elevator.menu.ElevatorControllerMenu;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.MobCategory;
import net.minecraft.world.inventory.MenuType;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.minecraftforge.common.extensions.IForgeMenuType;
import net.minecraftforge.eventbus.api.IEventBus;
import net.minecraftforge.registries.DeferredRegister;
import net.minecraftforge.registries.ForgeRegistries;
import net.minecraftforge.registries.RegistryObject;

/**
 * Native elevator content registration (B2, batch-2). Self-contained {@link DeferredRegister}s owned
 * by the elevator package; hooked into the mod bus from {@link PhysMod}'s constructor (the shared
 * {@code com.physmod.registry} classes stay untouched). No Create/Axiom dependency — the cabin is a
 * plain FrontMine entity driven server-authoritatively by the controller block entity.
 */
public final class ElevatorRegistry {

    public static final DeferredRegister<Block> BLOCKS =
            DeferredRegister.create(ForgeRegistries.BLOCKS, PhysMod.MOD_ID);
    public static final DeferredRegister<BlockEntityType<?>> BLOCK_ENTITIES =
            DeferredRegister.create(ForgeRegistries.BLOCK_ENTITY_TYPES, PhysMod.MOD_ID);
    public static final DeferredRegister<EntityType<?>> ENTITIES =
            DeferredRegister.create(ForgeRegistries.ENTITY_TYPES, PhysMod.MOD_ID);
    public static final DeferredRegister<MenuType<?>> MENUS =
            DeferredRegister.create(ForgeRegistries.MENU_TYPES, PhysMod.MOD_ID);
    public static final DeferredRegister<Item> ITEMS =
            DeferredRegister.create(ForgeRegistries.ITEMS, PhysMod.MOD_ID);

    public static final RegistryObject<ElevatorControllerBlock> CONTROLLER_BLOCK =
            BLOCKS.register("elevator_controller", ElevatorControllerBlock::new);
    public static final RegistryObject<ElevatorCallBlock> CALL_BLOCK =
            BLOCKS.register("elevator_call", ElevatorCallBlock::new);

    public static final RegistryObject<BlockEntityType<ElevatorControllerBlockEntity>> CONTROLLER_BE =
            BLOCK_ENTITIES.register("elevator_controller", () -> BlockEntityType.Builder
                    .of(ElevatorControllerBlockEntity::new, CONTROLLER_BLOCK.get()).build(null));
    public static final RegistryObject<BlockEntityType<ElevatorCallBlockEntity>> CALL_BE =
            BLOCK_ENTITIES.register("elevator_call", () -> BlockEntityType.Builder
                    .of(ElevatorCallBlockEntity::new, CALL_BLOCK.get()).build(null));

    /**
     * Cabin platform entity: update interval 1 for smooth vertical motion (0.25 blocks/tick steps),
     * fire-immune, no gravity — all movement is server-driven by the controller BE.
     */
    public static final RegistryObject<EntityType<ElevatorCabinEntity>> CABIN_ENTITY = ENTITIES.register(
            "elevator_cabin",
            () -> EntityType.Builder.<ElevatorCabinEntity>of(ElevatorCabinEntity::new, MobCategory.MISC)
                    .sized(1.0f, (float) ElevatorLogic.CABIN_HEIGHT)
                    .clientTrackingRange(10)
                    .updateInterval(1)
                    .fireImmune()
                    .build(PhysMod.id("elevator_cabin").toString()));

    public static final RegistryObject<MenuType<ElevatorControllerMenu>> CONTROLLER_MENU =
            MENUS.register("elevator_controller", () -> IForgeMenuType.create(ElevatorControllerMenu::new));

    public static final RegistryObject<Item> CONTROLLER_ITEM =
            ITEMS.register("elevator_controller", () -> new BlockItem(CONTROLLER_BLOCK.get(), new Item.Properties()));
    public static final RegistryObject<Item> CALL_ITEM =
            ITEMS.register("elevator_call", () -> new BlockItem(CALL_BLOCK.get(), new Item.Properties()));

    private ElevatorRegistry() {
    }

    /** Registers every elevator deferred register on the mod event bus (called from {@link PhysMod}). */
    public static void register(final IEventBus modEventBus) {
        BLOCKS.register(modEventBus);
        BLOCK_ENTITIES.register(modEventBus);
        ENTITIES.register(modEventBus);
        MENUS.register(modEventBus);
        ITEMS.register(modEventBus);
    }
}