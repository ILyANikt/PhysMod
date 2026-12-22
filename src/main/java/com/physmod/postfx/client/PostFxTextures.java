package com.physmod.postfx.client;

import com.mojang.blaze3d.platform.NativeImage;
import com.physmod.PhysMod;
import com.physmod.lights.client.LightGl;
import com.physmod.postfx.model.PostFxOverlayLayer;
import net.minecraft.client.Minecraft;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.packs.resources.Resource;
import org.jetbrains.annotations.Nullable;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL12;
import org.lwjgl.opengl.GL30;
import org.lwjgl.system.MemoryUtil;

import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.FloatBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Render-thread texture &amp; 3D LUT manager for PostFX:
 * <ul>
 *   <li>Lazy loading of built-in {@code builtin:*} overlay PNGs from {@code assets/frontmine/textures/postfx/}.</li>
 *   <li>Disk overlay loading ({@link #loadOverlayFromFile(String, Path)}) for Phase 8.3 server-delivered PNGs.</li>
 *   <li>2D-strip PNG → {@code GL_TEXTURE_3D} LUT uploading ({@link #loadLut3DFromFile(String, Path)}).</li>
 *   <li>Safe fallback textures (1×1 transparent 2D, 1×1 depth=1.0 R32F, 1×1×1 dummy 3D) so Core Profile
 *       drivers never encounter unbound or mismatched samplers.</li>
 * </ul>
 */
public final class PostFxTextures {

    private static final String BUILTIN_PREFIX = "builtin:";
    private static final int MAX_OVERLAY_DIM = 4096;
    private static final int MIN_LUT_SIZE = 4;
    private static final int MAX_LUT_SIZE = 64;

    public static final class LutEntry {
        private final int textureId;
        private final int size;

        LutEntry(final int textureId, final int size) {
            this.textureId = textureId;
            this.size = size;
        }

        public int textureId() {
            return this.textureId;
        }

        public int size() {
            return this.size;
        }
    }

    private static final Map<String, Integer> OVERLAY_TEXTURES = new HashMap<>();
    private static final Set<String> FAILED_OVERLAYS = new HashSet<>();
    private static final Map<String, LutEntry> LUT_TEXTURES = new HashMap<>();

    private static int transparentFallback2D = 0;
    private static int whiteDepthFallback2D = 0;
    private static int dummyLutFallback3D = 0;

    private PostFxTextures() {
    }

    // ------------------------------------------------------------------
    // Fallback Textures (lazy, render thread only)
    // ------------------------------------------------------------------

    private static void resetUnpack2D() {
        GL11.glPixelStorei(GL11.GL_UNPACK_ROW_LENGTH, 0);
        GL11.glPixelStorei(GL11.GL_UNPACK_SKIP_PIXELS, 0);
        GL11.glPixelStorei(GL11.GL_UNPACK_SKIP_ROWS, 0);
        GL11.glPixelStorei(GL11.GL_UNPACK_ALIGNMENT, 1);
    }

    private static void resetUnpack3D() {
        resetUnpack2D();
        GL11.glPixelStorei(GL12.GL_UNPACK_IMAGE_HEIGHT, 0);
        GL11.glPixelStorei(GL12.GL_UNPACK_SKIP_IMAGES, 0);
    }

    public static int getTransparentFallback() {
        if (transparentFallback2D != 0) {
            return transparentFallback2D;
        }
        final int tex = LightGl.genTexture();
        LightGl.bindTexture(0, tex);
        LightGl.texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_LINEAR);
        LightGl.texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_LINEAR);
        LightGl.texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL12.GL_CLAMP_TO_EDGE);
        LightGl.texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE);
        final ByteBuffer buf = MemoryUtil.memAlloc(4);
        try {
            buf.put((byte) 0).put((byte) 0).put((byte) 0).put((byte) 0).flip();
            resetUnpack2D();
            GL11.glTexImage2D(GL11.GL_TEXTURE_2D, 0, GL11.GL_RGBA8, 1, 1, 0,
                    GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, buf);
            GL11.glPixelStorei(GL11.GL_UNPACK_ALIGNMENT, 4);
        } finally {
            MemoryUtil.memFree(buf);
        }
        LightGl.bindTexture(0, 0);
        transparentFallback2D = tex;
        return tex;
    }

    public static int getWhiteDepthFallback() {
        if (whiteDepthFallback2D != 0) {
            return whiteDepthFallback2D;
        }
        final int tex = LightGl.genTexture();
        LightGl.bindTexture(0, tex);
        LightGl.texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_NEAREST);
        LightGl.texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_NEAREST);
        LightGl.texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL12.GL_CLAMP_TO_EDGE);
        LightGl.texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE);
        final FloatBuffer buf = MemoryUtil.memAllocFloat(1);
        try {
            buf.put(1.0f).flip();
            resetUnpack2D();
            GL11.glTexImage2D(GL11.GL_TEXTURE_2D, 0, GL30.GL_R32F, 1, 1, 0,
                    GL11.GL_RED, GL11.GL_FLOAT, buf);
            GL11.glPixelStorei(GL11.GL_UNPACK_ALIGNMENT, 4);
        } finally {
            MemoryUtil.memFree(buf);
        }
        LightGl.bindTexture(0, 0);
        whiteDepthFallback2D = tex;
        return tex;
    }

    public static int getDummyLut3D() {
        if (dummyLutFallback3D != 0) {
            return dummyLutFallback3D;
        }
        final int tex = LightGl.genTexture();
        LightGl.activeTexture(2);
        GL11.glBindTexture(GL12.GL_TEXTURE_3D, tex);
        GL11.glTexParameteri(GL12.GL_TEXTURE_3D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_LINEAR);
        GL11.glTexParameteri(GL12.GL_TEXTURE_3D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_LINEAR);
        GL11.glTexParameteri(GL12.GL_TEXTURE_3D, GL11.GL_TEXTURE_WRAP_S, GL12.GL_CLAMP_TO_EDGE);
        GL11.glTexParameteri(GL12.GL_TEXTURE_3D, GL11.GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE);
        GL11.glTexParameteri(GL12.GL_TEXTURE_3D, GL12.GL_TEXTURE_WRAP_R, GL12.GL_CLAMP_TO_EDGE);
        final ByteBuffer buf = MemoryUtil.memAlloc(4);
        try {
            buf.put((byte) 255).put((byte) 255).put((byte) 255).put((byte) 255).flip();
            resetUnpack3D();
            GL12.glTexImage3D(GL12.GL_TEXTURE_3D, 0, GL11.GL_RGBA8, 1, 1, 1, 0,
                    GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, buf);
            GL11.glPixelStorei(GL11.GL_UNPACK_ALIGNMENT, 4);
        } finally {
            MemoryUtil.memFree(buf);
        }
        GL11.glBindTexture(GL12.GL_TEXTURE_3D, 0);
        LightGl.activeTexture(0);
        dummyLutFallback3D = tex;
        return tex;
    }

    // ------------------------------------------------------------------
    // Overlays (Built-in + Disk Hook)
    // ------------------------------------------------------------------

    /**
     * Resolves an overlay texture handle for {@code rawId}, lazily loading {@code builtin:*} PNGs
     * from resource packs. Returns the 1×1 transparent fallback if absent or invalid.
     */
    public static int getOverlayTexture(@Nullable final String rawId) {
        final String id = PostFxOverlayLayer.sanitizeOverlayId(rawId);
        if (id.isEmpty()) {
            return getTransparentFallback();
        }
        final Integer cached = OVERLAY_TEXTURES.get(id);
        if (cached != null) {
            return cached;
        }
        if (FAILED_OVERLAYS.contains(id)) {
            return getTransparentFallback();
        }
        if (id.startsWith(BUILTIN_PREFIX)) {
            final int loaded = loadBuiltInOverlay(id);
            if (loaded != 0) {
                OVERLAY_TEXTURES.put(id, loaded);
                return loaded;
            }
            FAILED_OVERLAYS.add(id);
        }
        return getTransparentFallback();
    }

    public static boolean hasOverlayTexture(@Nullable final String rawId) {
        final String id = PostFxOverlayLayer.sanitizeOverlayId(rawId);
        if (id.isEmpty()) {
            return false;
        }
        return OVERLAY_TEXTURES.containsKey(id)
                || (id.startsWith(BUILTIN_PREFIX) && !FAILED_OVERLAYS.contains(id));
    }

    /** Phase 8.3 hook: loads or replaces an overlay PNG from disk on the render thread. */
    public static boolean loadOverlayFromFile(final String rawId, final Path pngPath) {
        final String id = PostFxOverlayLayer.sanitizeOverlayId(rawId);
        if (id.isEmpty() || pngPath == null || !Files.isRegularFile(pngPath)) {
            return false;
        }
        try (InputStream in = Files.newInputStream(pngPath);
             NativeImage img = NativeImage.read(in)) {
            final int tex = uploadOverlayImage(img);
            if (tex == 0) {
                return false;
            }
            final Integer prev = OVERLAY_TEXTURES.put(id, tex);
            if (prev != null && prev != 0) {
                LightGl.deleteTexture(prev);
            }
            FAILED_OVERLAYS.remove(id);
            return true;
        } catch (final Exception ex) {
            PhysMod.LOGGER.warn("FrontMine PostFX: failed to load overlay '{}' from {}", id, pngPath, ex);
            return false;
        }
    }

    public static void unloadOverlay(final String rawId) {
        final String id = PostFxOverlayLayer.sanitizeOverlayId(rawId);
        if (id.isEmpty()) {
            return;
        }
        final Integer prev = OVERLAY_TEXTURES.remove(id);
        if (prev != null && prev != 0) {
            LightGl.deleteTexture(prev);
        }
        FAILED_OVERLAYS.remove(id);
    }

    private static int loadBuiltInOverlay(final String id) {
        final String name = id.substring(BUILTIN_PREFIX.length());
        if (name.isEmpty() || name.contains("/") || name.contains(":") || name.contains("..")) {
            return 0;
        }
        final Minecraft mc = Minecraft.getInstance();
        if (mc == null || mc.getResourceManager() == null) {
            return 0;
        }
        final ResourceLocation loc = new ResourceLocation(PhysMod.MOD_ID, "textures/postfx/" + name + ".png");
        final Optional<Resource> opt = mc.getResourceManager().getResource(loc);
        if (opt.isEmpty()) {
            PhysMod.LOGGER.warn("FrontMine PostFX: missing built-in overlay resource {}", loc);
            return 0;
        }
        try (InputStream in = opt.get().open();
             NativeImage img = NativeImage.read(in)) {
            return uploadOverlayImage(img);
        } catch (final Exception ex) {
            PhysMod.LOGGER.warn("FrontMine PostFX: failed to load built-in overlay {}", loc, ex);
            return 0;
        }
    }

    /**
     * Uploads a {@link NativeImage} as an RGBA8 OpenGL texture with rows flipped vertically so
     * standard OpenGL bottom-up {@code vUv} samples the PNG right-side-up in both {@code uber.fsh}
     * and custom user {@code .fsh} shaders.
     */
    private static int uploadOverlayImage(final NativeImage img) {
        final int w = img.getWidth();
        final int h = img.getHeight();
        if (w <= 0 || h <= 0 || w > MAX_OVERLAY_DIM || h > MAX_OVERLAY_DIM) {
            PhysMod.LOGGER.warn("FrontMine PostFX: invalid overlay dimensions {}x{}", w, h);
            return 0;
        }
        final ByteBuffer rgba = MemoryUtil.memAlloc(w * h * 4);
        try {
            for (int dstY = 0; dstY < h; dstY++) {
                final int srcY = h - 1 - dstY;
                for (int x = 0; x < w; x++) {
                    final int abgr = img.getPixelRGBA(x, srcY);
                    rgba.put((byte) (abgr & 0xFF));
                    rgba.put((byte) ((abgr >> 8) & 0xFF));
                    rgba.put((byte) ((abgr >> 16) & 0xFF));
                    rgba.put((byte) ((abgr >> 24) & 0xFF));
                }
            }
            rgba.flip();

            final int tex = LightGl.genTexture();
            LightGl.bindTexture(0, tex);
            LightGl.texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_LINEAR);
            LightGl.texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_LINEAR);
            LightGl.texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL12.GL_CLAMP_TO_EDGE);
            LightGl.texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE);
            resetUnpack2D();
            GL11.glTexImage2D(GL11.GL_TEXTURE_2D, 0, GL11.GL_RGBA8, w, h, 0,
                    GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, rgba);
            GL11.glPixelStorei(GL11.GL_UNPACK_ALIGNMENT, 4);
            LightGl.bindTexture(0, 0);
            return tex;
        } finally {
            MemoryUtil.memFree(rgba);
        }
    }

    // ------------------------------------------------------------------
    // 2D-Strip -> GL_TEXTURE_3D LUTs (Phase 8.3 Hook)
    // ------------------------------------------------------------------

    @Nullable
    public static LutEntry getLut(@Nullable final String rawId) {
        final String id = PostFxOverlayLayer.sanitizeOverlayId(rawId);
        if (id.isEmpty()) {
            return null;
        }
        return LUT_TEXTURES.get(id);
    }

    /**
     * Phase 8.3 hook: loads a standard horizontal 2D-strip LUT PNG ({@code (N*N) x N}, e.g.
     * {@code 256x16} or {@code 1024x32}) and uploads it as an {@code N x N x N} {@code GL_TEXTURE_3D}
     * with trilinear-ready {@code GL_LINEAR} + {@code GL_CLAMP_TO_EDGE}.
     */
    public static boolean loadLut3DFromFile(final String rawId, final Path pngPath) {
        final String id = PostFxOverlayLayer.sanitizeOverlayId(rawId);
        if (id.isEmpty() || pngPath == null || !Files.isRegularFile(pngPath)) {
            return false;
        }
        try (InputStream in = Files.newInputStream(pngPath);
             NativeImage img = NativeImage.read(in)) {
            final int n = img.getHeight();
            final int w = img.getWidth();
            if (n < MIN_LUT_SIZE || n > MAX_LUT_SIZE || w != n * n) {
                PhysMod.LOGGER.warn("FrontMine PostFX: LUT '{}' has unsupported dimensions {}x{} (expected N*N x N, 4<=N<=64)",
                        id, w, n);
                return false;
            }
            final ByteBuffer data = MemoryUtil.memAlloc(n * n * n * 4);
            try {
                // Standard 2D strip layout: slice = blue [0..N-1], x = blue*N + red, y = green [0..N-1]
                for (int b = 0; b < n; b++) {
                    final int xOffset = b * n;
                    for (int g = 0; g < n; g++) {
                        for (int r = 0; r < n; r++) {
                            final int abgr = img.getPixelRGBA(xOffset + r, g);
                            data.put((byte) (abgr & 0xFF));
                            data.put((byte) ((abgr >> 8) & 0xFF));
                            data.put((byte) ((abgr >> 16) & 0xFF));
                            data.put((byte) 255);
                        }
                    }
                }
                data.flip();

                final int tex = LightGl.genTexture();
                LightGl.activeTexture(2);
                GL11.glBindTexture(GL12.GL_TEXTURE_3D, tex);
                GL11.glTexParameteri(GL12.GL_TEXTURE_3D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_LINEAR);
                GL11.glTexParameteri(GL12.GL_TEXTURE_3D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_LINEAR);
                GL11.glTexParameteri(GL12.GL_TEXTURE_3D, GL11.GL_TEXTURE_WRAP_S, GL12.GL_CLAMP_TO_EDGE);
                GL11.glTexParameteri(GL12.GL_TEXTURE_3D, GL11.GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE);
                GL11.glTexParameteri(GL12.GL_TEXTURE_3D, GL12.GL_TEXTURE_WRAP_R, GL12.GL_CLAMP_TO_EDGE);
                resetUnpack3D();
                GL12.glTexImage3D(GL12.GL_TEXTURE_3D, 0, GL11.GL_RGBA8, n, n, n, 0,
                        GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, data);
                GL11.glPixelStorei(GL11.GL_UNPACK_ALIGNMENT, 4);
                GL11.glBindTexture(GL12.GL_TEXTURE_3D, 0);
                LightGl.activeTexture(0);

                final LutEntry prev = LUT_TEXTURES.put(id, new LutEntry(tex, n));
                if (prev != null && prev.textureId != 0) {
                    LightGl.deleteTexture(prev.textureId);
                }
                return true;
            } finally {
                MemoryUtil.memFree(data);
            }
        } catch (final Exception ex) {
            PhysMod.LOGGER.warn("FrontMine PostFX: failed to load 3D LUT '{}' from {}", id, pngPath, ex);
            return false;
        }
    }

    public static void unloadLut(final String rawId) {
        final String id = PostFxOverlayLayer.sanitizeOverlayId(rawId);
        if (id.isEmpty()) {
            return;
        }
        final LutEntry prev = LUT_TEXTURES.remove(id);
        if (prev != null && prev.textureId != 0) {
            LightGl.deleteTexture(prev.textureId);
        }
    }

    // ------------------------------------------------------------------
    // Cleanup (F3+T reload / Shutdown)
    // ------------------------------------------------------------------

    /**
     * Frees ONLY built-in ({@code builtin:*}) overlays and fallback textures on F3+T resource
     * reload, preserving server-delivered custom overlays and 3D LUTs loaded from disk.
     */
    public static void freeBuiltInOnly() {
        final java.util.Iterator<Map.Entry<String, Integer>> it = OVERLAY_TEXTURES.entrySet().iterator();
        while (it.hasNext()) {
            final Map.Entry<String, Integer> e = it.next();
            if (e.getKey().startsWith(BUILTIN_PREFIX)) {
                final Integer tex = e.getValue();
                if (tex != null && tex != 0) {
                    LightGl.deleteTexture(tex);
                }
                it.remove();
            }
        }
        FAILED_OVERLAYS.removeIf(k -> k.startsWith(BUILTIN_PREFIX));
    }

    public static void freeAll() {
        for (final Integer tex : OVERLAY_TEXTURES.values()) {
            if (tex != null && tex != 0) {
                LightGl.deleteTexture(tex);
            }
        }
        OVERLAY_TEXTURES.clear();
        FAILED_OVERLAYS.clear();

        for (final LutEntry lut : LUT_TEXTURES.values()) {
            if (lut != null && lut.textureId != 0) {
                LightGl.deleteTexture(lut.textureId);
            }
        }
        LUT_TEXTURES.clear();

        LightGl.deleteTexture(transparentFallback2D);
        LightGl.deleteTexture(whiteDepthFallback2D);
        LightGl.deleteTexture(dummyLutFallback3D);
        transparentFallback2D = 0;
        whiteDepthFallback2D = 0;
        dummyLutFallback3D = 0;
    }
}
