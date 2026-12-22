package com.physmod.lights.client;

import com.physmod.PhysMod;
import org.jetbrains.annotations.Nullable;
import org.lwjgl.opengl.GL20;
import org.lwjgl.system.MemoryStack;

import java.io.IOException;
import java.io.InputStream;
import java.nio.FloatBuffer;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Compiles raw OpenGL {@code #version 150} fullscreen lighting programs from
 * {@code /assets/frontmine/shaders/light/} with {@code #include "common.glsl"} expansion and cached
 * uniform locations. Derived from {@code cotiipriv/customlights} (CC0-1.0).
 *
 * <p>If a driver rejects the full-precision fragment (some NVIDIA builds fail on the unsigned-integer
 * fine-occupancy path in {@code common.glsl}), the fragment is retried once with
 * {@code common_compat.glsl} substituted for {@code common.glsl}: identical lighting minus the
 * 1/16-block fine shadows, which fall back to the coarse half-block octant DDA.
 */
final class LightShader {

    private static final String SHADER_BASE_PATH = "/assets/" + PhysMod.MOD_ID + "/shaders/light/";
    private static final Pattern INCLUDE_PATTERN = Pattern.compile("^\\s*#include\\s+\"([^\"]+)\"\\s*$");

    final int program;
    private final boolean compat;
    private final Map<String, Integer> locations = new HashMap<>();

    private LightShader(final int program, final boolean compat) {
        this.program = program;
        this.compat = compat;
    }

    /** True when this program was built from the compatibility common (coarse shadows, no fine occupancy). */
    boolean isCompat() {
        return this.compat;
    }

    int location(final String name) {
        return locations.computeIfAbsent(name, key -> GL20.glGetUniformLocation(program, key));
    }

    void set1i(final String name, final int value) {
        final int loc = location(name);
        if (loc >= 0) {
            GL20.glUniform1i(loc, value);
        }
    }

    void set1f(final String name, final float value) {
        final int loc = location(name);
        if (loc >= 0) {
            GL20.glUniform1f(loc, value);
        }
    }

    void set2f(final String name, final float x, final float y) {
        final int loc = location(name);
        if (loc >= 0) {
            GL20.glUniform2f(loc, x, y);
        }
    }

    void set3f(final String name, final float x, final float y, final float z) {
        final int loc = location(name);
        if (loc >= 0) {
            GL20.glUniform3f(loc, x, y, z);
        }
    }

    void set4f(final String name, final float x, final float y, final float z, final float w) {
        final int loc = location(name);
        if (loc >= 0) {
            GL20.glUniform4f(loc, x, y, z, w);
        }
    }

    void setMatrix3(final String name, final float[] values) {
        final int loc = location(name);
        if (loc < 0) {
            return;
        }
        try (MemoryStack stack = MemoryStack.stackPush()) {
            final FloatBuffer buffer = stack.mallocFloat(9);
            buffer.put(values).flip();
            GL20.glUniformMatrix3fv(loc, false, buffer);
        }
    }

    void setMatrix(final String name, final FloatBuffer buffer, final boolean mat4) {
        final int loc = location(name);
        if (loc < 0) {
            return;
        }
        if (mat4) {
            GL20.glUniformMatrix4fv(loc, false, buffer);
        } else {
            GL20.glUniformMatrix3fv(loc, false, buffer);
        }
    }

    void delete() {
        LightGl.deleteProgram(program);
        locations.clear();
    }

    /** Compiles {@code light.vsh} + {@code fragmentName}, returning {@code null} on driver error. */
    @Nullable
    static LightShader create(final String fragmentName) {
        int vertex = 0;
        int fragment = 0;
        int program = 0;
        boolean usedCompat = false;
        try {
            final String vertexSource = readRaw("light.vsh");
            vertex = compile(GL20.GL_VERTEX_SHADER, vertexSource, "light.vsh");
            final String fragmentSource = preprocessFragment(fragmentName, false);
            try {
                fragment = compile(GL20.GL_FRAGMENT_SHADER, fragmentSource, fragmentName);
            } catch (final IllegalStateException fullPrecisionFailure) {
                // Driver rejected the full-precision fragment: retry once with the GLSL-120-safe
                // compatibility common (coarse shadows). If this also fails, the outer catch disables
                // custom lighting exactly as before.
                PhysMod.LOGGER.warn("FrontMine Lights: full-precision shader rejected by driver; using compatibility lighting (coarse shadows)",
                        fullPrecisionFailure);
                final String compatSource = preprocessFragment(fragmentName, true);
                fragment = compile(GL20.GL_FRAGMENT_SHADER, compatSource, fragmentName + " [compat]");
                usedCompat = true;
            }
            program = GL20.glCreateProgram();
            GL20.glAttachShader(program, vertex);
            GL20.glAttachShader(program, fragment);
            GL20.glLinkProgram(program);
            if (GL20.glGetProgrami(program, GL20.GL_LINK_STATUS) == 0) {
                throw new IllegalStateException("link failed for " + fragmentName + ": " + GL20.glGetProgramInfoLog(program, 32768));
            }
            return new LightShader(program, usedCompat);
        } catch (final Exception exception) {
            PhysMod.LOGGER.error("FrontMine Lights: failed to build shader '{}'; custom lighting disabled", fragmentName, exception);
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

    private static String preprocessFragment(final String fragmentName, final boolean compat) throws IOException {
        final String raw = readRaw(fragmentName);
        final Set<String> included = new HashSet<>();
        included.add(fragmentName);
        final String expanded = expandIncludes(raw, included, compat);
        if (expanded.contains("#version")) {
            return expanded;
        }
        // Fallback if a fragment file omits #version / #include "common.glsl"
        final boolean commonIncluded = included.contains("common.glsl") || included.contains("common_compat.glsl");
        final String common = commonIncluded ? "" : readRaw(compat ? "common_compat.glsl" : "common.glsl") + "\n#line 1\n";
        return "#version 150\n" + common + expanded;
    }

    private static String expandIncludes(final String source, final Set<String> seen, final boolean compat) throws IOException {
        final StringBuilder out = new StringBuilder(source.length() + 4096);
        final String[] lines = source.split("\\r?\\n", -1);
        for (int i = 0; i < lines.length; i++) {
            final String line = lines[i];
            final Matcher matcher = INCLUDE_PATTERN.matcher(line);
            if (matcher.matches()) {
                final String requested = matcher.group(1);
                // Compatibility retry: resolve the shared include to the driver-safe variant
                final String target = compat && "common.glsl".equals(requested) ? "common_compat.glsl" : requested;
                if (seen.add(target)) {
                    out.append(expandIncludes(readRaw(target), seen, compat));
                    out.append("\n#line ").append(i + 2).append('\n');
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

    private static int compile(final int type, final String source, final String label) {
        final int shader = GL20.glCreateShader(type);
        GL20.glShaderSource(shader, source);
        GL20.glCompileShader(shader);
        if (GL20.glGetShaderi(shader, GL20.GL_COMPILE_STATUS) == 0) {
            final String log = GL20.glGetShaderInfoLog(shader, 32768);
            GL20.glDeleteShader(shader);
            throw new IllegalStateException("compile failed for " + label + ": " + log);
        }
        return shader;
    }

    private static String readRaw(final String name) throws IOException {
        final String path = SHADER_BASE_PATH + name;
        try (InputStream stream = LightShader.class.getResourceAsStream(path)) {
            if (stream == null) {
                throw new IOException("Missing shader resource: " + path);
            }
            return new String(stream.readAllBytes(), StandardCharsets.UTF_8);
        }
    }
}
