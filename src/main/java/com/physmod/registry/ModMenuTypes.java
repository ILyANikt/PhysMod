package com.physmod.registry;

import com.physmod.PhysMod;
import com.physmod.ambient.menu.SoundPlayerMenu;
import net.minecraft.world.inventory.MenuType;
import net.minecraftforge.common.extensions.IForgeMenuType;
import net.minecraftforge.registries.DeferredRegister;
import net.minecraftforge.registries.ForgeRegistries;
import net.minecraftforge.registries.RegistryObject;

public final class ModMenuTypes {
    public static final DeferredRegister<MenuType<?>> MENU_TYPES =
            DeferredRegister.create(ForgeRegistries.MENU_TYPES, PhysMod.MOD_ID);

    /** Sound Player config GUI; the client menu is reconstructed from the openScreen snapshot. */
    public static final RegistryObject<MenuType<SoundPlayerMenu>> SOUND_PLAYER =
            MENU_TYPES.register("sound_player", () -> IForgeMenuType.create(
                    (id, inventory, buf) -> new SoundPlayerMenu(id, inventory, buf)));

    private ModMenuTypes() {
    }
}