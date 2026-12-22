package com.physmod.postfx.client;

import com.physmod.PhysMod;
import com.physmod.lights.client.LightGl;
import org.jetbrains.annotations.Nullable;
import org.joml.Matrix4f;
import org.lwjgl.opengl.GL20;
import org.lwjgl.system.MemoryStack;

import java.io.IOException;
import java.io.InputStream;
import java.nio.FloatBuffer;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Raw OpenGL 3.2 Core ({@code #version 150}) fullscreen PostFX shader wrapper.
 *
 * <p>Supports compiling built-in shaders from {@code /assets/frontmine/shaders/postfx/} as well as
 * runtime custom {@code .fsh} fragment sources (Phase 8.3) with {@code #include "blend.glsl"}
 * expansion, {@code #line} directives, uniform location caching, concrete JOML {@link Matrix4f}
 * uploads, and non-fatal error reporting.
 */
public final class PostFxShader {

    private static final String SHADER_BASE_PATH = "/assets/" + PhysMod.MOD_ID + "/shaders/postfx/";
    private static final Pattern INCLUDE_PATTERN = Pattern.compile("^\\s*#include\\s+\"([^\"]+)\"\\s*$");

    private static volatile String lastCompileError = "";

    private final int program;
    private final String label;
    private final Map<String, Integer> locations = new HashMap<>();

    private PostFxShader(final int program, final String label) {
        this.program = program;
        this.label = label;
    }

    public int program() {
        return this.program;
    }

    public String label() {
        return this.label;
    }

    public void use() {
        LightGl.useProgram(this.program);
    }

    public int location(final String name) {
        // Manual get/put (no capturing lambda) to keep uniform lookup allocation-free per call.
        Integer loc = this.locations.get(name);
        if (loc == null) {
            loc = GL20.glGetUniformLocation(this.program, name);
            this.locations.put(name, loc);
        }
        return loc;
    }

    public void set1i(final String name, final int value) {
        final int loc = location(name);
        if (loc >= 0) {
            GL20.glUniform1i(loc, value);
        }
    }

    public void set1f(final String name, final float value) {
        final int loc = location(name);
        if (loc >= 0) {
            GL20.glUniform1f(loc, value);
        }
    }

    public void set2f(final String name, final float x, final float y) {
        final int loc = location(name);
        if (loc >= 0) {
            GL20.glUniform2f(loc, x, y);
        }
    }

    public void set3f(final String name, final float x, final float y, final float z) {
        final int loc = location(name);
        if (loc >= 0) {
            GL20.glUniform3f(loc, x, y, z);
        }
    }

    public void set3fRgb(final String name, final int rgb) {
        set3f(name,
                ((rgb >> 16) & 0xFF) / 255.0f,
                ((rgb >> 8) & 0xFF) / 255.0f,
                (rgb & 0xFF) / 255.0f);
    }

    public void set4f(final String name, final float x, final float y, final float z, final float w) {
        final int loc = location(name);
        if (loc >= 0) {
            GL20.glUniform4f(loc, x, y, z, w);
        }
    }

    /** Uploads a concrete JOML {@link Matrix4f} (never {@code Matrix4fc}) to a {@code mat4} uniform. */
    public void setMatrix4f(final String name, final Matrix4f matrix) {
        final int loc = location(name);
        if (loc < 0 || matrix == null) {
            return;
        }
        try (MemoryStack stack = MemoryStack.stackPush()) {
            final FloatBuffer buf = stack.mallocFloat(16);
            matrix.get(buf);
            GL20.glUniformMatrix4fv(loc, false, buf);
        }
    }

    public void delete() {
        LightGl.deleteProgram(this.program);
        this.locations.clear();
    }

    public static String getLastCompileError() {
        return lastCompileError;
    }

    public static void clearLastCompileError() {
        lastCompileError = "";
    }

    /** Compiles built-in {@code postfx.vsh} + {@code fragmentName} from classpath assets. */
    @Nullable
    public static PostFxShader create(final String fragmentName) {
        try {
            final String rawFragment = readRaw(fragmentName);
            return compileInternal(fragmentName, rawFragment, true);
        } catch (final Exception ex) {
            lastCompileError = fragmentName + ": " + ex.getMessage();
            PhysMod.LOGGER.error("FrontMine PostFX: failed to load built-in shader '{}'", fragmentName, ex);
            return null;
        }
    }

    /**
     * Compiles a built-in optical preset shader from
     * {@code /assets/frontmine/shaders/postfx/builtin/<name>.fsh}.
     *
     * <p>Strictly validates {@code name} to {@code [a-z0-9_-]} (zero path traversal). Returns
     * {@code null} and populates {@link #getLastCompileError()} on missing resource or GLSL error.
     */
    @Nullable
    public static PostFxShader loadBuiltInPresetShader(final String name) {
        if (name == null || name.isBlank()) {
            lastCompileError = "Empty built-in shader name";
            return null;
        }
        final String trimmed = name.trim().toLowerCase(Locale.ROOT);
        for (int i = 0; i < trimmed.length(); i++) {
            final char c = trimmed.charAt(i);
            final boolean allowed = (c >= 'a' && c <= 'z')
                    || (c >= '0' && c <= '9')
                    || c == '_'
                    || c == '-';
            if (!allowed) {
                lastCompileError = "Invalid built-in shader name '" + name + "'";
                PhysMod.LOGGER.warn("FrontMine PostFX: rejected invalid built-in shader name '{}'", name);
                return null;
            }
        }
        final String resourcePath = "builtin/" + trimmed + ".fsh";
        try {
            final String rawFragment = readRaw(resourcePath);
            return compileInternal("builtin:" + trimmed, rawFragment, true);
        } catch (final Exception ex) {
            lastCompileError = "builtin:" + trimmed + ": " + ex.getMessage();
            PhysMod.LOGGER.warn("FrontMine PostFX: failed to load built-in preset shader 'builtin:{}': {}",
                    trimmed, ex.getMessage());
            return null;
        }
    }

    /**
     * Compiles a custom GLSL {@code #version 150} fragment shader source paired with built-in
     * {@code postfx.vsh}. Never throws on invalid GLSL; stores diagnostics in {@link #getLastCompileError()}.
     */
    @Nullable
    public static PostFxShader compileCustom(final String id, final String fragmentSource) {
        if (id == null || id.isBlank() || fragmentSource == null || fragmentSource.isBlank()) {
            lastCompileError = "Empty custom shader source for '" + id + "'";
            return null;
        }
        return compileInternal("custom:" + id, fragmentSource, false);
    }

    @Nullable
    private static PostFxShader compileInternal(final String label, final String rawFragment, final boolean builtIn) {
        int vertex = 0;
        int fragment = 0;
        int program = 0;
        try {
            final String vertexSource = readRaw("postfx.vsh");
            final String fragmentSource = preprocessFragment(label, rawFragment);
            vertex = compileStage(GL20.GL_VERTEX_SHADER, vertexSource, "postfx.vsh");
            fragment = compileStage(GL20.GL_FRAGMENT_SHADER, fragmentSource, label);

            program = GL20.glCreateProgram();
            GL20.glAttachShader(program, vertex);
            GL20.glAttachShader(program, fragment);
            GL20.glLinkProgram(program);
            if (GL20.glGetProgrami(program, GL20.GL_LINK_STATUS) == 0) {
                final String log = GL20.glGetProgramInfoLog(program, 32768);
                throw new IllegalStateException("Link failed for " + label + ": " + log);
            }
            lastCompileError = "";
            return new PostFxShader(program, label);
        } catch (final Exception ex) {
            final String msg = ex.getMessage() != null ? ex.getMessage() : ex.toString();
            lastCompileError = msg;
            if (builtIn) {
                PhysMod.LOGGER.error("FrontMine PostFX: failed to compile built-in shader '{}': {}", label, msg);
            } else {
                PhysMod.LOGGER.warn("FrontMine PostFX: failed to compile custom shader '{}': {}", label, msg);
            }
            if (program != 0) {
                GL20.glDeleteProgram(program);
            }
            return null;
        } finally {
            if (vertex != 0) {
                GL20.glDeleteShader(vertex);
            }
            if (fragment != 0) {
                GL20.glDeleteShader(fragment);
            }
        }
    }

    private static final Pattern VERSION_PATTERN = Pattern.compile("(?m)^\\s*#version\\b");

    private static String preprocessFragment(final String label, final String raw) throws IOException {
        final String stripped = (!raw.isEmpty() && raw.charAt(0) == '\uFEFF') ? raw.substring(1) : raw;
        final Set<String> seen = new HashSet<>();
        seen.add(label);
        final String expanded = expandIncludes(stripped, seen);
        if (VERSION_PATTERN.matcher(expanded).find()) {
            return expanded;
        }
        return "#version 150\n#line 1\n" + expanded;
    }

    private static String expandIncludes(final String source, final Set<String> seen) throws IOException {
        final StringBuilder out = new StringBuilder(source.length() + 4096);
        final String[] lines = source.split("\\r?\\n", -1);
        for (int i = 0; i < lines.length; i++) {
            final String line = lines[i];
            final Matcher matcher = INCLUDE_PATTERN.matcher(line);
            if (matcher.matches()) {
                final String target = matcher.group(1).trim();
                if (target.isEmpty() || !target.endsWith(".glsl")
                        || target.contains("..") || target.contains("/") || target.contains("\\")) {
                    throw new IOException("Disallowed #include target: '" + target + "'");
                }
                if (seen.add(target)) {
                    out.append("// begin include ").append(target).append('\n');
                    out.append(expandIncludes(readRaw(target), seen));
                    out.append("\n// end include ").append(target).append('\n');
                    out.append("#line ").append(i + 2).append('\n');
                }
            } else {
                out.append(line);
                if (i + 1 < lines.length) {
                    out.append('\n');
                }
            }
        }
        return out.toString();
    }

    private static int compileStage(final int type, final String source, final String stageLabel) {
        final int shader = GL20.glCreateShader(type);
        GL20.glShaderSource(shader, source);
        GL20.glCompileShader(shader);
        if (GL20.glGetShaderi(shader, GL20.GL_COMPILE_STATUS) == 0) {
            final String log = GL20.glGetShaderInfoLog(shader, 32768);
            GL20.glDeleteShader(shader);
            throw new IllegalStateException("Compile failed for " + stageLabel + ": " + log);
        }
        return shader;
    }

    private static String readRaw(final String name) throws IOException {
        final String path = SHADER_BASE_PATH + name;
        try (InputStream stream = PostFxShader.class.getResourceAsStream(path)) {
            if (stream == null) {
                throw new IOException("Missing shader resource: " + path);
            }
            return new String(stream.readAllBytes(), StandardCharsets.UTF_8);
        }
    }
}
