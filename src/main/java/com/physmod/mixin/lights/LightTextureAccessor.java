package com.physmod.mixin.lights;

import com.mojang.blaze3d.platform.NativeImage;
import net.minecraft.client.renderer.LightTexture;
import net.minecraft.client.renderer.texture.DynamicTexture;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * Exposes the in-memory vanilla lightmap pixels and backing {@link DynamicTexture} so surface light
 * gain adapts to ambient brightness and True Darkness compatibility can preserve dark-surface albedo.
 */
@Mixin(LightTexture.class)
public interface LightTextureAccessor {

    @Accessor("lightPixels")
    NativeImage frontmine$getLightPixels();

    @Accessor("lightTexture")
    DynamicTexture frontmine$getLightTexture();
}
