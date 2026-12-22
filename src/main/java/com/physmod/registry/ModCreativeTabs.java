package com.physmod.registry;

import com.physmod.PhysMod;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.chat.Component;
import net.minecraft.world.item.CreativeModeTab;
import net.minecraft.world.item.ItemStack;
import net.minecraftforge.registries.DeferredRegister;
import net.minecraftforge.registries.RegistryObject;

public final class ModCreativeTabs {
    public static final DeferredRegister<CreativeModeTab> CREATIVE_MODE_TABS =
            DeferredRegister.create(Registries.CREATIVE_MODE_TAB, PhysMod.MOD_ID);

    public static final RegistryObject<CreativeModeTab> MAIN_TAB = CREATIVE_MODE_TABS.register("main", () ->
            CreativeModeTab.builder()
                    .title(Component.translatable("creativetab.frontmine.main"))
                    .icon(() -> new ItemStack(ModItems.LOGO.get()))
                    .displayItems((parameters, output) ->
                            ModItems.ITEMS.getEntries().stream()
                                    .filter(item -> item != ModItems.LOGO)
                                    .forEach(item -> output.accept(item.get())))
                    .build()
    );

    private ModCreativeTabs() {
    }
}
