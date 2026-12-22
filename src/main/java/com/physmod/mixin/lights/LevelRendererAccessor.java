package com.physmod.mixin.lights;

import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import net.minecraft.client.renderer.LevelRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * Exposes vanilla's visible render chunks list for section-based light culling when Embeddium/Sodium is absent.
 */
@Mixin(LevelRenderer.class)
public interface LevelRendererAccessor {

    @Accessor("renderChunksInFrustum")
    ObjectArrayList<?> frontmine$getRenderChunksInFrustum();
}
