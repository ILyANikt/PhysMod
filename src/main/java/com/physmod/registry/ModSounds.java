package com.physmod.registry;

import com.physmod.PhysMod;
import net.minecraft.sounds.SoundEvent;
import net.minecraftforge.registries.DeferredRegister;
import net.minecraftforge.registries.ForgeRegistries;
import net.minecraftforge.registries.RegistryObject;

public final class ModSounds {
    public static final DeferredRegister<SoundEvent> SOUND_EVENTS =
            DeferredRegister.create(ForgeRegistries.SOUND_EVENTS, PhysMod.MOD_ID);

    public static final RegistryObject<SoundEvent> NVG_ON = SOUND_EVENTS.register(
            "nvg_on", () -> SoundEvent.createVariableRangeEvent(PhysMod.id("nvg_on")));

    public static final RegistryObject<SoundEvent> NVG_OFF = SOUND_EVENTS.register(
            "nvg_off", () -> SoundEvent.createVariableRangeEvent(PhysMod.id("nvg_off")));

    public static final RegistryObject<SoundEvent> NVG_HUM = SOUND_EVENTS.register(
            "nvg_hum", () -> SoundEvent.createVariableRangeEvent(PhysMod.id("nvg_hum")));

    private ModSounds() {
    }
}
