package com.physmod.lights.client;

import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.platform.GlStateManager;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.VertexBuffer;
import net.minecraft.client.Minecraft;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL13;
import org.lwjgl.opengl.GL20;
import org.lwjgl.opengl.GL30;

/**
 * Thin wrapper around Blaze3D {@link RenderSystem}/{@link GlStateManager} so every GL state change
 * made by the deferred lighting pass stays synchronized with Minecraft's cached state tracker.
 * Derived from {@code cotiipriv/customlights} (CC0-1.0).
 */
public final class LightGl {

    private LightGl() {
    }

    // ── Fixed-function state ───────────────────────────────────────────

    public static void blend(final boolean on) {
        if (on) {
            RenderSystem.enableBlend();
        } else {
            RenderSystem.disableBlend();
        }
    }

    /** Additive RGB + multiplicative-complement alpha darkening (order-independent). */
    public static void blendAddDarken() {
        RenderSystem.blendFuncSeparate(
                GlStateManager.SourceFactor.ONE,
                GlStateManager.DestFactor.ONE,
                GlStateManager.SourceFactor.ONE,
                GlStateManager.DestFactor.ONE_MINUS_SRC_ALPHA
        );
    }

    public static void blendOver() {
        RenderSystem.blendFunc(GlStateManager.SourceFactor.ONE, GlStateManager.DestFactor.ONE_MINUS_SRC_ALPHA);
    }

    public static void defaultBlend() {
        RenderSystem.defaultBlendFunc();
    }

    public static void depthTest(final boolean on) {
        if (on) {
            RenderSystem.enableDepthTest();
        } else {
            RenderSystem.disableDepthTest();
        }
    }

    public static void depthMask(final boolean on) {
        RenderSystem.depthMask(on);
    }

    public static void cull(final boolean on) {
        if (on) {
            RenderSystem.enableCull();
        } else {
            RenderSystem.disableCull();
        }
    }

    public static void colorMask(final boolean red, final boolean green, final boolean blue, final boolean alpha) {
        RenderSystem.colorMask(red, green, blue, alpha);
    }

    public static void scissor(final int x, final int y, final int width, final int height) {
        RenderSystem.enableScissor(x, y, width, height);
    }

    public static void noScissor() {
        RenderSystem.disableScissor();
    }

    public static void viewport(final int x, final int y, final int width, final int height) {
        GlStateManager._viewport(x, y, width, height);
    }

    public static void clearColor(final float red, final float green, final float blue, final float alpha) {
        GlStateManager._clearColor(red, green, blue, alpha);
    }

    // ── Textures, programs, VAOs ───────────────────────────────────────

    /** Binds a 2D texture to {@code unit} and restores active texture unit 0. */
    public static void bindTexture(final int unit, final int texture) {
        GlStateManager._activeTexture(GL13.GL_TEXTURE0 + unit);
        GlStateManager._bindTexture(texture);
        if (unit != 0) {
            GlStateManager._activeTexture(GL13.GL_TEXTURE0);
        }
    }

    public static void activeTexture(final int unit) {
        GlStateManager._activeTexture(GL13.GL_TEXTURE0 + unit);
    }

    public static int genTexture() {
        return GlStateManager._genTexture();
    }

    public static void deleteTexture(final int texture) {
        if (texture != 0) {
            GlStateManager._deleteTexture(texture);
        }
    }

    public static void texParameter(final int target, final int name, final int value) {
        GlStateManager._texParameter(target, name, value);
    }

    public static void useProgram(final int program) {
        GlStateManager._glUseProgram(program);
    }

    public static void deleteProgram(final int program) {
        if (program != 0) {
            GL20.glDeleteProgram(program);
        }
    }

    public static int genVertexArray() {
        return GlStateManager._glGenVertexArrays();
    }

    public static void bindVertexArray(final int array) {
        GlStateManager._glBindVertexArray(array);
    }

    public static void deleteVertexArray(final int array) {
        if (array != 0) {
            GL30.glDeleteVertexArrays(array);
        }
    }

    /** Unbinds the VAO cleanly via Blaze3D's {@link VertexBuffer#unbind()}. */
    public static void unbindVertexArray() {
        VertexBuffer.unbind();
    }

    // ── Framebuffers ───────────────────────────────────────────────────

    public static int genFramebuffer() {
        return GlStateManager.glGenFramebuffers();
    }

    public static void deleteFramebuffer(final int framebuffer) {
        if (framebuffer != 0) {
            GlStateManager._glDeleteFramebuffers(framebuffer);
        }
    }

    public static void bindFramebuffer(final int target, final int framebuffer) {
        GlStateManager._glBindFramebuffer(target, framebuffer);
    }

    public static void attachTexture(final int target, final int attachment, final int texture) {
        GlStateManager._glFramebufferTexture2D(target, attachment, GL11.GL_TEXTURE_2D, texture, 0);
    }

    public static void blit(final int width, final int height, final int mask) {
        GlStateManager._glBlitFrameBuffer(0, 0, width, height, 0, 0, width, height, mask, GL11.GL_NEAREST);
    }

    // ── Main render target ─────────────────────────────────────────────

    private static RenderTarget main() {
        return Minecraft.getInstance().getMainRenderTarget();
    }

    public static int mainWidth() {
        return main().width;
    }

    public static int mainHeight() {
        return main().height;
    }

    public static int mainFramebuffer() {
        return main().frameBufferId;
    }

    public static int mainDepthTexture() {
        return main().getDepthTextureId();
    }

    public static void bindMainWrite(final boolean setViewport) {
        main().bindWrite(setViewport);
    }
}
