package com.physmod.registry;

import com.physmod.PhysMod;
import com.physmod.chemlight.ChemlightEntity;
import com.physmod.loot.entity.LootSpotEntity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.MobCategory;
import net.minecraftforge.registries.DeferredRegister;
import net.minecraftforge.registries.ForgeRegistries;
import net.minecraftforge.registries.RegistryObject;

public final class ModEntities {
    public static final DeferredRegister<EntityType<?>> ENTITIES =
            DeferredRegister.create(ForgeRegistries.ENTITY_TYPES, PhysMod.MOD_ID);

    public static final RegistryObject<EntityType<LootSpotEntity>> LOOT_SPOT = ENTITIES.register(
            "loot_spot",
            () -> EntityType.Builder.<LootSpotEntity>of(LootSpotEntity::new, MobCategory.MISC)
                    .sized(0.4f, 0.4f)
                    .clientTrackingRange(10)
                    .updateInterval(20)
                    .fireImmune()
                    .build(PhysMod.id("loot_spot").toString())
    );

    public static final RegistryObject<EntityType<ChemlightEntity>> CHEMLIGHT = ENTITIES.register(
            "chemlight",
            () -> EntityType.Builder.<ChemlightEntity>of(ChemlightEntity::new, MobCategory.MISC)
                    .sized(0.25f, 0.25f)
                    .clientTrackingRange(6)
                    .updateInterval(2)
                    .build(PhysMod.id("chemlight").toString())
    );

    public static final RegistryObject<EntityType<com.physmod.flare.FlareProjectileEntity>> FLARE_PROJECTILE = ENTITIES.register(
            "flare_projectile",
            () -> EntityType.Builder.<com.physmod.flare.FlareProjectileEntity>of(
                            com.physmod.flare.FlareProjectileEntity::new, MobCategory.MISC)
                    .sized(0.25f, 0.25f)
                    .clientTrackingRange(24)
                    .updateInterval(2)
                    .fireImmune()
                    .build(PhysMod.id("flare_projectile").toString())
    );

    private ModEntities() {
    }
}
