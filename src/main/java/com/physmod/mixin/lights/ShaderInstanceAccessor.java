package com.physmod.mixin.lights;

import net.minecraft.client.renderer.ShaderInstance;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * Lets the custom light pass invalidate Minecraft's cached bound shader after running raw GLSL programs.
 */
@Mixin(ShaderInstance.class)
public interface ShaderInstanceAccessor {

    @Accessor("lastProgramId")
    static void frontmine$setLastProgramId(final int id) {
        throw new AssertionError();
    }

    @Accessor("lastAppliedShader")
    static void frontmine$setLastAppliedShader(final ShaderInstance shader) {
        throw new AssertionError();
    }
}
