package com.physmod.lights.client;

import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL12;
import org.lwjgl.opengl.GL13;
import org.lwjgl.opengl.GL14;
import org.lwjgl.opengl.GL30;

import java.nio.ByteBuffer;

/**
 * Color + depth framebuffer copy matching the main render target's dimensions and internal depth
 * format (auto-detected via {@code GL_TEXTURE_INTERNAL_FORMAT}) so {@code glBlitFramebuffer} works
 * reliably across vanilla Forge, Embeddium, and Oculus shader packs (including depth-stencil formats).
 * Derived from {@code cotiipriv/customlights} (CC0-1.0).
 */
final class CopyTarget {

    int framebuffer;
    int color;
    int depth;
    int width;
    int height;
    private int depthInternalFormat;
    private int lastMainDepthTextureId;

    void ensure(final int newWidth, final int newHeight) {
        if (newWidth <= 0 || newHeight <= 0) {
            return;
        }
        final int mainDepth = LightGl.mainDepthTexture();
        if (framebuffer != 0
                && this.width == newWidth
                && this.height == newHeight
                && this.lastMainDepthTextureId == mainDepth
                && this.depthInternalFormat != 0) {
            return;
        }
        final int detectedDepthFormat = detectMainDepthFormat(mainDepth);
        this.lastMainDepthTextureId = mainDepth;
        if (framebuffer != 0
                && this.width == newWidth
                && this.height == newHeight
                && this.depthInternalFormat == detectedDepthFormat) {
            return;
        }
        if (framebuffer != 0 && this.depthInternalFormat != detectedDepthFormat) {
            // Attachment type may change between DEPTH_ATTACHMENT and DEPTH_STENCIL_ATTACHMENT
            free();
        }

        this.width = newWidth;
        this.height = newHeight;
        this.depthInternalFormat = detectedDepthFormat;

        if (framebuffer == 0) {
            framebuffer = LightGl.genFramebuffer();
            color = LightGl.genTexture();
            depth = LightGl.genTexture();
        }

        LightGl.bindTexture(0, color);
        setupTexture();
        GL11.glTexImage2D(GL11.GL_TEXTURE_2D, 0, GL11.GL_RGBA8, width, height, 0,
                GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, (ByteBuffer) null);

        LightGl.bindTexture(0, depth);
        setupTexture();
        final int attachment;
        if (detectedDepthFormat == GL30.GL_DEPTH32F_STENCIL8) {
            GL11.glTexImage2D(GL11.GL_TEXTURE_2D, 0, detectedDepthFormat, width, height, 0,
                    GL30.GL_DEPTH_STENCIL, GL30.GL_FLOAT_32_UNSIGNED_INT_24_8_REV, (ByteBuffer) null);
            attachment = GL30.GL_DEPTH_STENCIL_ATTACHMENT;
        } else if (isDepthStencil(detectedDepthFormat)) {
            GL11.glTexImage2D(GL11.GL_TEXTURE_2D, 0, detectedDepthFormat, width, height, 0,
                    GL30.GL_DEPTH_STENCIL, GL30.GL_UNSIGNED_INT_24_8, (ByteBuffer) null);
            attachment = GL30.GL_DEPTH_STENCIL_ATTACHMENT;
        } else {
            GL11.glTexImage2D(GL11.GL_TEXTURE_2D, 0, detectedDepthFormat, width, height, 0,
                    GL11.GL_DEPTH_COMPONENT, GL11.GL_FLOAT, (ByteBuffer) null);
            attachment = GL30.GL_DEPTH_ATTACHMENT;
        }

        LightGl.bindTexture(0, 0);
        LightGl.bindFramebuffer(GL30.GL_FRAMEBUFFER, framebuffer);
        LightGl.attachTexture(GL30.GL_FRAMEBUFFER, GL30.GL_COLOR_ATTACHMENT0, color);
        LightGl.attachTexture(GL30.GL_FRAMEBUFFER, attachment, depth);
    }

    private static int detectMainDepthFormat(final int mainDepth) {
        if (mainDepth <= 0) {
            return GL14.GL_DEPTH_COMPONENT24;
        }
        final int prevActive = GL11.glGetInteger(GL13.GL_ACTIVE_TEXTURE);
        LightGl.bindTexture(0, mainDepth);
        final int fmt = GL11.glGetTexLevelParameteri(GL11.GL_TEXTURE_2D, 0, GL11.GL_TEXTURE_INTERNAL_FORMAT);
        LightGl.bindTexture(0, 0);
        if (prevActive >= GL13.GL_TEXTURE0 && prevActive != GL13.GL_TEXTURE0) {
            LightGl.activeTexture(prevActive - GL13.GL_TEXTURE0);
        }
        return fmt != 0 ? fmt : GL14.GL_DEPTH_COMPONENT24;
    }

    private static boolean isDepthStencil(final int internalFormat) {
        return internalFormat == GL30.GL_DEPTH24_STENCIL8
                || internalFormat == GL30.GL_DEPTH32F_STENCIL8
                || internalFormat == GL30.GL_DEPTH_STENCIL;
    }

    private static void setupTexture() {
        LightGl.texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_NEAREST);
        LightGl.texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_NEAREST);
        LightGl.texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL12.GL_CLAMP_TO_EDGE);
        LightGl.texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE);
    }

    void copyFromMain(final int mask) {
        if (framebuffer == 0 || width <= 0 || height <= 0) {
            return;
        }
        LightGl.bindFramebuffer(GL30.GL_READ_FRAMEBUFFER, LightGl.mainFramebuffer());
        LightGl.bindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, framebuffer);
        LightGl.blit(width, height, mask);
    }

    void free() {
        LightGl.deleteFramebuffer(framebuffer);
        LightGl.deleteTexture(color);
        LightGl.deleteTexture(depth);
        framebuffer = 0;
        color = 0;
        depth = 0;
        width = 0;
        height = 0;
        depthInternalFormat = 0;
        lastMainDepthTextureId = 0;
    }
}
