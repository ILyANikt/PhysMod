package com.physmod;

import com.mojang.logging.LogUtils;
import com.physmod.ambient.pack.AudioDeliveryManager;
import com.physmod.compat.create.CreateCompat;
import com.physmod.config.PhysModClientConfig;
import com.physmod.config.PhysModCommonConfig;
import com.physmod.config.PhysModServerConfig;
import com.physmod.datagen.ModDataGen;
import com.physmod.event.ModCommonEvents;
import com.physmod.network.ModNetwork;
import com.physmod.physics.compat.VsCompatProvider;
import com.physmod.registry.ModAttributes;
import com.physmod.registry.ModBlockEntities;
import com.physmod.registry.ModBlocks;
import com.physmod.registry.ModCreativeTabs;
import com.physmod.registry.ModEntities;
import com.physmod.registry.ModItems;
import com.physmod.registry.ModSounds;
import net.minecraft.resources.ResourceLocation;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.eventbus.api.IEventBus;
import net.minecraftforge.fml.ModLoadingContext;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.config.ModConfig;
import net.minecraftforge.fml.event.lifecycle.FMLCommonSetupEvent;
import net.minecraftforge.fml.javafmlmod.FMLJavaModLoadingContext;
import org.slf4j.Logger;

@Mod(PhysMod.MOD_ID)
public final class PhysMod {
    public static final String MOD_ID = "frontmine";
    public static final Logger LOGGER = LogUtils.getLogger();

    public PhysMod() {
        IEventBus modEventBus = FMLJavaModLoadingContext.get().getModEventBus();

        ModBlocks.BLOCKS.register(modEventBus);
        ModBlockEntities.BLOCK_ENTITIES.register(modEventBus);
        ModItems.ITEMS.register(modEventBus);
        ModEntities.ENTITIES.register(modEventBus);
        ModCreativeTabs.CREATIVE_MODE_TABS.register(modEventBus);
        ModSounds.SOUND_EVENTS.register(modEventBus);
        ModAttributes.ATTRIBUTES.register(modEventBus);
        com.physmod.registry.ModMenuTypes.MENU_TYPES.register(modEventBus);
        com.physmod.registry.ModRecipes.RECIPE_SERIALIZERS.register(modEventBus);
        // B2 (batch-2): native elevator content (blocks/BEs/entity/menu/items) — self-contained
        // deferred registers owned by com.physmod.elevator; no Create dependency.
        com.physmod.elevator.ElevatorRegistry.register(modEventBus);

        ModLoadingContext.get().registerConfig(ModConfig.Type.COMMON, PhysModCommonConfig.SPEC);
        ModLoadingContext.get().registerConfig(ModConfig.Type.CLIENT, PhysModClientConfig.SPEC);
        // W1 (round-2 audit): handle distance gates are read on BOTH sides — SERVER type is the
        // only one Forge syncs server->client (per-world serverconfig/), so client gates match.
        ModLoadingContext.get().registerConfig(ModConfig.Type.SERVER, PhysModServerConfig.SPEC);

        modEventBus.addListener(this::onCommonSetup);
        modEventBus.addListener(ModDataGen::gatherData);
        modEventBus.addListener(ModAttributes::onEntityAttributeModification);

        MinecraftForge.EVENT_BUS.register(ModCommonEvents.class);
        MinecraftForge.EVENT_BUS.register(AudioDeliveryManager.class);
        MinecraftForge.EVENT_BUS.register(com.physmod.ambient.play.PlaybackEngine.class);
        MinecraftForge.EVENT_BUS.register(com.physmod.ambient.network.AmbientNetwork.class);
        MinecraftForge.EVENT_BUS.register(com.physmod.loot.network.LootNetwork.class);
        MinecraftForge.EVENT_BUS.register(com.physmod.lights.network.LightNetwork.class);
        MinecraftForge.EVENT_BUS.register(com.physmod.postfx.network.PostFxNetwork.class);
        MinecraftForge.EVENT_BUS.register(com.physmod.nvg.network.NvgNetwork.class);
        MinecraftForge.EVENT_BUS.register(com.physmod.structure.network.StructureNetwork.class);
        MinecraftForge.EVENT_BUS.register(com.physmod.mapgen.network.MapgenNetwork.class);
        MinecraftForge.EVENT_BUS.register(com.physmod.elevator.network.ElevatorNetwork.class);
        MinecraftForge.EVENT_BUS.register(com.physmod.postfx.play.PostFxServerEngine.class);
        MinecraftForge.EVENT_BUS.register(com.physmod.postfx.pack.PostFxDeliveryManager.class);
        MinecraftForge.EVENT_BUS.register(com.physmod.postfx.pack.PostFxFileTransferManager.class);
    }

    private void onCommonSetup(final FMLCommonSetupEvent event) {
        event.enqueueWork(() -> {
            ModNetwork.register();
            com.physmod.ambient.network.AmbientNetwork.register();
            com.physmod.loot.network.LootNetwork.register();
            com.physmod.lights.network.LightNetwork.register();
            com.physmod.postfx.network.PostFxNetwork.register();
            com.physmod.nvg.network.NvgNetwork.register();
            com.physmod.structure.network.StructureNetwork.register();
            com.physmod.mapgen.network.MapgenNetwork.register();
            com.physmod.elevator.network.ElevatorNetwork.register();
            com.physmod.nvg.CuriosNvgCompat.registerCommon();
            // Detects the runtime VS generation (2.3 vs 2.4) and registers the version-appropriate
            // force-callback attachment + blockstate info provider. Must run in enqueueWork, not in
            // the parallel @Mod constructor.
            VsCompatProvider.init();
            // Optional Create kinetic integration (bug 4): register the winch stress impact against
            // Create's provider registry. Guarded so nothing Create-related loads without Create.
            if (CreateCompat.isLoaded()) {
                CreateCompat.registerStressValues();
                LOGGER.info("Create 0.5.1 detected — rope winch kinetic drive enabled.");
            }
            // 13.5 PART L2 SPI: register subsystem-transfer hooks. The Create hook self-guards on
            // CreateCompat.isLoaded() (reflection firewall), so registering it without Create is safe;
            // later FrontMine-module (L1) and VS2 (L3) hooks plug into the same registry.
            com.physmod.mapgen.transfer.TransferHooks.register(new com.physmod.compat.create.CreateTransferHook());
            // 13.5 PART L1: FrontMine module binding hooks (loot / lights / fog / zones / command
            // blocks are native; the DecorMod hook self-guards on its fail-once reflection bridge).
            // Registration order = dispatch order; all hooks no-op gracefully without their content.
            com.physmod.mapgen.transfer.TransferHooks.register(new com.physmod.mapgen.transfer.hooks.LootHook());
            com.physmod.mapgen.transfer.TransferHooks.register(new com.physmod.mapgen.transfer.hooks.LightHook());
            com.physmod.mapgen.transfer.TransferHooks.register(new com.physmod.mapgen.transfer.hooks.FogHook());
            com.physmod.mapgen.transfer.TransferHooks.register(new com.physmod.mapgen.transfer.hooks.ZoneHook());
            com.physmod.mapgen.transfer.TransferHooks.register(new com.physmod.mapgen.transfer.hooks.DecorModHook());
            com.physmod.mapgen.transfer.TransferHooks.register(new com.physmod.mapgen.transfer.hooks.CommandBlockHook());
            // 13.5 PART L3: VS2 ship-transfer hook. Self-guards on VsTransferReflect.available()
            // (valkyrienskies loaded + [mapgen] vs2Ships), so registering it without VS2 is a safe no-op;
            // the VS2-importing ops class is only class-loaded when the guard passes.
            com.physmod.mapgen.transfer.TransferHooks.register(new com.physmod.compat.vs2.VsTransferHook());
            LOGGER.info("FrontMine common setup complete (Valkyrien Skies 2 integration ready).");
        });
    }

    public static ResourceLocation id(final String path) {
        return new ResourceLocation(MOD_ID, path);
    }
}
