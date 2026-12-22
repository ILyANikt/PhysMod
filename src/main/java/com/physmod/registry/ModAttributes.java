package com.physmod.registry;

import com.physmod.PhysMod;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.ai.attributes.Attribute;
import net.minecraft.world.entity.ai.attributes.RangedAttribute;
import net.minecraftforge.event.entity.EntityAttributeModificationEvent;
import net.minecraftforge.registries.DeferredRegister;
import net.minecraftforge.registries.ForgeRegistries;
import net.minecraftforge.registries.RegistryObject;

/**
 * FrontMine entity attributes.
 *
 * <p>{@link #PUNCH_STRENGTH} is the per-player punch strength multiplier (Sable
 * {@code player.sub_level_punch_strength} equivalent): default 1.0, range [-100, 100], syncable so
 * other mods / commands can modify it and the client sees the value. Registered onto players via
 * {@link EntityAttributeModificationEvent} (MOD bus) — the standard Forge 1.20.1 path for adding
 * attributes to vanilla entity types.
 *
 * <p>Decision (Phase 1): a real attribute was chosen over a plain config value because it is
 * per-player, syncable and command/mod-adjustable at runtime. {@code PhysModServerConfig
 * .punch.baseStrength} remains as a fallback for the (practically impossible) case where the
 * attribute instance is absent on a player.
 */
public final class ModAttributes {
    public static final DeferredRegister<Attribute> ATTRIBUTES =
            DeferredRegister.create(ForgeRegistries.ATTRIBUTES, PhysMod.MOD_ID);

    public static final RegistryObject<Attribute> PUNCH_STRENGTH = ATTRIBUTES.register("punch_strength",
            () -> new RangedAttribute("attribute.frontmine.punch_strength", 1.0, -100.0, 100.0).setSyncable(true));

    private ModAttributes() {
    }

    /** MOD bus listener: attach PUNCH_STRENGTH to every player. */
    public static void onEntityAttributeModification(final EntityAttributeModificationEvent event) {
        event.add(EntityType.PLAYER, PUNCH_STRENGTH.get());
    }
}