package com.physmod.mixin.lights;

import com.mojang.blaze3d.platform.NativeImage;
import com.physmod.lights.client.LightRenderer;
import net.minecraft.client.renderer.texture.DynamicTexture;
import org.jetbrains.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Runs at priority {@code 1500} (strictly AFTER True Darkness / Hardcore Darkness's default-priority
 * {@code 1000} upload hook, and strictly BEFORE {@code pixels.upload()} pushes to the GPU).
 *
 * <p>When a darkness mod zeros out the vanilla lightmap ({@code RGB = 0}), deferred screen-space
 * lighting would otherwise multiply {@code SceneColor(0,0,0) * light = 0}. FrontMine temporarily
 * lifts the lightmap floor via an invertible affine map {@code F + c * (1 - F)} ONLY while custom
 * lights are active, then {@code composite.fsh} restores 100% pitch-black True Darkness on unlit
 * pixels while recovering full block/entity/VS2-ship albedo inside every custom light &amp; flashlight.
 */
@Mixin(value = DynamicTexture.class, priority = 1500)
public abstract class DynamicTextureMixin {

    @Shadow
    @Nullable
    private NativeImage pixels;

    @Inject(method = "upload", at = @At("HEAD"))
    private void frontmine$afterDarknessBeforeUpload(final CallbackInfo ci) {
        if (this.pixels != null) {
            LightRenderer.onDynamicTextureUpload((DynamicTexture) (Object) this, this.pixels);
        }
    }
}
