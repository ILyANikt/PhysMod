package com.physmod.registry;

import com.physmod.PhysMod;
import com.physmod.lights.recipe.FlashlightRechargeRecipe;
import net.minecraft.world.item.crafting.RecipeSerializer;
import net.minecraft.world.item.crafting.SimpleCraftingRecipeSerializer;
import net.minecraftforge.registries.DeferredRegister;
import net.minecraftforge.registries.ForgeRegistries;
import net.minecraftforge.registries.RegistryObject;

/**
 * Custom recipe serializers registered under the {@code frontmine} namespace.
 */
public final class ModRecipes {
    public static final DeferredRegister<RecipeSerializer<?>> RECIPE_SERIALIZERS =
            DeferredRegister.create(ForgeRegistries.RECIPE_SERIALIZERS, PhysMod.MOD_ID);

    public static final RegistryObject<RecipeSerializer<FlashlightRechargeRecipe>> FLASHLIGHT_RECHARGE =
            RECIPE_SERIALIZERS.register("flashlight_recharge",
                    () -> new SimpleCraftingRecipeSerializer<>(FlashlightRechargeRecipe::new));

    private ModRecipes() {
    }
}
