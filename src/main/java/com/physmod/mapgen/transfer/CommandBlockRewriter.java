package com.physmod.mapgen.transfer;

import com.mojang.brigadier.StringReader;
import com.physmod.config.PhysModServerConfig.CommandBlockPolicy;
import com.physmod.mapgen.MapgenTransform;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Mirror;
import net.minecraft.world.level.block.Rotation;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Brigadier-aware command-string rewriter for mapgen command-block transfer (13.5 PART L1).
 *
 * <p>Vanilla {@code StructureTemplate.placeInWorld} places the command-block {@code Command} string
 * <b>verbatim</b> — absolute coordinates and volume selectors keep pointing at the CAPTURE site after
 * a rotated/mirrored/shifted paste. This rewriter applies the SAME placement transform
 * ({@link MapgenTransform}: mirror first, then CW 90° steps, then origin shift) to:
 * <ul>
 *   <li><b>absolute coordinate triples</b> ({@code /setblock 10 64 -200 ...}, {@code /fill},
 *       {@code /clone}, {@code /execute positioned}, {@code /tp}, ...). A triple is rewritten only
 *       when ALL three components are absolute numbers — mixed/relative triples ({@code ~},
 *       {@code ~5}, {@code ^1}) are left untouched so relative commands keep working as-is.</li>
 *   <li><b>volume selector arguments</b> {@code @e[x=..,y=..,z=..,dx=..,dy=..,dz=..]}: the box
 *       corners are transformed and the min-corner + extents re-derived (exact for 90° steps).
 *       Only fully-absolute six-argument volumes are rewritten; partial/relative volumes and all
 *       other selector arguments (distance, type, nbt, limit, ...) stay byte-identical.</li>
 * </ul>
 *
 * <p><b>Never touched:</b> quoted strings, NBT compounds/lists, {@code ~}/{@code ^} components,
 * zone names and every other word argument (they are not coordinates), free-text command messages
 * ({@code say/me/tell/msg/w/tm/teammsg}), and numeric runs of commands whose numbers are not XYZ
 * triples ({@code particle} colors, {@code playsound} volume/pitch, {@code spreadplayers} 2D center,
 * {@code forceload} chunk coords).
 *
 * <p>Tokenization uses Brigadier's {@link StringReader} rules (quotes/escapes/unquoted charset), so
 * the scanner agrees with the game's own lexer. Pure functions — no server/level access, headless
 * testable. Deterministic: same input → same output.
 */
public final class CommandBlockRewriter {

    /** Commands whose trailing argument is a free-text message (greedy) — never rewritten. */
    private static final Set<String> TEXT_COMMANDS = Set.of("say", "me", "tell", "msg", "w", "tm", "teammsg");
    /**
     * Commands whose numeric arguments are NOT XYZ coordinate triples — conservatively skipped.
     * M-6 (v0.1.55): {@code playsound} joins the set — its trailing {@code volume pitch minVolume}
     * triple used to be rewritten as coordinates (and its optional position is skipped too, the
     * conservative trade-off: a stale sound position is harmless, a corrupted volume is not).
     */
    private static final Set<String> NON_COORD_COMMANDS = Set.of("particle", "spreadplayers", "forceload", "playsound");

    private CommandBlockRewriter() {
    }

    /**
     * Rewrites {@code command} under the placement transform {@code fromOrigin → toOrigin} with
     * {@code rotation}/{@code mirror}, honoring the configured {@code policy}:
     * {@link CommandBlockPolicy#SKIP} → empty string (caller clears the command block),
     * {@link CommandBlockPolicy#VERBATIM} → unchanged, {@link CommandBlockPolicy#REWRITE} → transform.
     */
    public static String rewrite(@Nullable final String command, final BlockPos fromOrigin, final BlockPos toOrigin,
                                 final Rotation rotation, final Mirror mirror, final CommandBlockPolicy policy) {
        if (command == null || command.isEmpty()) {
            return command == null ? "" : command;
        }
        if (policy == CommandBlockPolicy.SKIP) {
            return "";
        }
        if (policy == CommandBlockPolicy.VERBATIM || (rotation == Rotation.NONE && mirror == Mirror.NONE
                && fromOrigin.equals(toOrigin))) {
            return command;
        }
        return rewriteInternal(command, fromOrigin, toOrigin, rotation, mirror == null ? Mirror.NONE : mirror);
    }

    // ------------------------------------------------------------------
    // Token model
    // ------------------------------------------------------------------

    private static final int KIND_WORD = 0;
    private static final int KIND_QUOTED = 1;
    private static final int KIND_BRACKET = 2;
    private static final int KIND_NBT = 3;

    private static final class Token {
        final int kind;
        final int start;
        int end;
        String text;
        boolean protectedText;

        Token(final int kind, final int start, final int end, final String text) {
            this.kind = kind;
            this.start = start;
            this.end = end;
            this.text = text;
        }
    }

    private static String rewriteInternal(final String command, final BlockPos from, final BlockPos to,
                                          final Rotation rot, final Mirror mirror) {
        final List<Token> tokens = tokenize(command);
        if (tokens.isEmpty()) {
            return command;
        }
        markProtected(tokens, command);
        rewriteSelectors(tokens, from, to, rot, mirror);
        rewriteCoordinateTriples(tokens, from, to, rot, mirror);
        // Rebuild: copy inter-token gaps (whitespace) verbatim, emit (possibly rewritten) token text.
        final StringBuilder out = new StringBuilder(command.length() + 16);
        int cursor = 0;
        for (final Token t : tokens) {
            out.append(command, cursor, t.start);
            out.append(t.text);
            cursor = t.end;
        }
        out.append(command, cursor, command.length());
        return out.toString();
    }

    /** Brigadier-lexer tokenization: quoted strings, NBT compounds/lists, selector brackets, words. */
    private static List<Token> tokenize(final String s) {
        final List<Token> tokens = new ArrayList<>();
        final StringReader reader = new StringReader(s);
        int i = 0;
        final int len = s.length();
        while (i < len) {
            final char c = s.charAt(i);
            if (c == ' ' || c == '\t' || c == '\r' || c == '\n') {
                i++;
                continue;
            }
            if (c == '"') {
                reader.setCursor(i);
                try {
                    reader.readQuotedString();
                    tokens.add(new Token(KIND_QUOTED, i, reader.getCursor(), s.substring(i, reader.getCursor())));
                    i = reader.getCursor();
                } catch (final Exception e) {
                    // Unterminated quote: treat the remainder as opaque text (never rewrite inside).
                    tokens.add(new Token(KIND_QUOTED, i, len, s.substring(i)));
                    i = len;
                }
                continue;
            }
            if (c == '{') {
                final int end = scanBalanced(s, i, '{', '}');
                tokens.add(new Token(KIND_NBT, i, end, s.substring(i, end)));
                i = end;
                continue;
            }
            if (c == '[') {
                final int end = scanBalanced(s, i, '[', ']');
                tokens.add(new Token(KIND_BRACKET, i, end, s.substring(i, end)));
                i = end;
                continue;
            }
            if (c == '@') {
                // Selector prefix: '@' is outside Brigadier's unquoted charset but starts a selector
                // word (@e/@a/@p/@s/@r/@n) — keep it attached to the following word chars.
                final int start = i;
                i++;
                while (i < len && StringReader.isAllowedInUnquotedString(s.charAt(i))) {
                    i++;
                }
                tokens.add(new Token(KIND_WORD, start, i, s.substring(start, i)));
                continue;
            }
            // Unquoted word (Brigadier charset).
            final int start = i;
            while (i < len && StringReader.isAllowedInUnquotedString(s.charAt(i))) {
                i++;
            }
            if (i == start) {
                // Unknown punctuation — opaque single char.
                tokens.add(new Token(KIND_NBT, i, i + 1, s.substring(i, i + 1)));
                i++;
                continue;
            }
            tokens.add(new Token(KIND_WORD, start, i, s.substring(start, i)));
        }
        return tokens;
    }

    /** Balanced-brace scan that skips quoted strings (with escapes); returns the index AFTER the close. */
    private static int scanBalanced(final String s, final int start, final char open, final char close) {
        int depth = 0;
        int i = start;
        final int len = s.length();
        while (i < len) {
            final char c = s.charAt(i);
            if (c == '"') {
                i++;
                while (i < len) {
                    final char q = s.charAt(i);
                    if (q == '\\') {
                        i += 2;
                        continue;
                    }
                    i++;
                    if (q == '"') {
                        break;
                    }
                }
                continue;
            }
            if (c == open) {
                depth++;
            } else if (c == close) {
                depth--;
                if (depth == 0) {
                    return i + 1;
                }
            }
            i++;
        }
        return len; // unbalanced: opaque to end
    }

    /**
     * Marks free-text regions protected: after a text command (say/me/tell/...) at any command-start
     * position (string start or after {@code run}), and after a {@code #} comment marker. Also flags
     * non-coordinate numeric commands (particle/playsound/spreadplayers/forceload) so their numbers survive.
     */
    private static void markProtected(final List<Token> tokens, final String command) {
        boolean commandStart = true;
        boolean skipNumericCommand = false;
        for (int i = 0; i < tokens.size(); i++) {
            final Token t = tokens.get(i);
            if (t.kind != KIND_WORD) {
                continue;
            }
            String word = t.text;
            if (word.startsWith("/")) {
                word = word.substring(1);
            }
            final String lower = word.toLowerCase(Locale.ROOT);
            if (commandStart) {
                commandStart = false;
                if (TEXT_COMMANDS.contains(lower)) {
                    for (int j = i + 1; j < tokens.size(); j++) {
                        tokens.get(j).protectedText = true;
                    }
                    return;
                }
                skipNumericCommand = NON_COORD_COMMANDS.contains(lower);
                continue;
            }
            if (lower.equals("run")) {
                commandStart = true;
                skipNumericCommand = false;
                continue;
            }
            if (word.startsWith("#")) {
                for (int j = i; j < tokens.size(); j++) {
                    tokens.get(j).protectedText = true;
                }
                return;
            }
            if (skipNumericCommand) {
                t.protectedText = true;
            }
        }
    }

    // ------------------------------------------------------------------
    // Volume selectors
    // ------------------------------------------------------------------

    private static void rewriteSelectors(final List<Token> tokens, final BlockPos from, final BlockPos to,
                                         final Rotation rot, final Mirror mirror) {
        for (int i = 0; i + 1 < tokens.size(); i++) {
            final Token sel = tokens.get(i);
            final Token args = tokens.get(i + 1);
            if (sel.kind != KIND_WORD || !sel.text.startsWith("@") || sel.protectedText
                    || args.kind != KIND_BRACKET || args.protectedText) {
                continue;
            }
            final String rewritten = rewriteSelectorArgs(args.text, from, to, rot, mirror);
            if (rewritten != null) {
                args.text = rewritten;
            }
        }
    }

    /**
     * Rewrites {@code [x=..,y=..,z=..,dx=..,dy=..,dz=..]} when ALL six are present and absolute.
     * Returns null when the volume must stay untouched (partial/relative/non-numeric).
     */
    @Nullable
    private static String rewriteSelectorArgs(final String bracket, final BlockPos from, final BlockPos to,
                                              final Rotation rot, final Mirror mirror) {
        final String inner = bracket.substring(1, bracket.length() - 1);
        final List<String> parts = splitSelectorArgs(inner);
        final String[] keys = {"x", "y", "z", "dx", "dy", "dz"};
        final int[] idx = new int[6];
        final double[] val = new double[6];
        final boolean[] integral = new boolean[6];
        for (int k = 0; k < 6; k++) {
            idx[k] = -1;
            for (int p = 0; p < parts.size(); p++) {
                final String part = parts.get(p).trim();
                final int eq = part.indexOf('=');
                if (eq > 0 && part.substring(0, eq).trim().equalsIgnoreCase(keys[k])) {
                    idx[k] = p;
                    final String v = part.substring(eq + 1).trim();
                    if (!isAbsoluteNumber(v)) {
                        return null; // relative / non-numeric volume: untouched
                    }
                    val[k] = Double.parseDouble(v);
                    integral[k] = v.indexOf('.') < 0;
                }
            }
            if (idx[k] < 0) {
                return null; // incomplete volume: untouched
            }
        }
        // Box corners: min (x,y,z), max (x+dx, y+dy, z+dz). Vanilla volume semantics are inclusive.
        final double[] c1 = transformPoint(val[0], val[1], val[2], from, to, rot, mirror);
        final double[] c2 = transformPoint(val[0] + val[3], val[1] + val[4], val[2] + val[5], from, to, rot, mirror);
        final double minX = Math.min(c1[0], c2[0]), minY = Math.min(c1[1], c2[1]), minZ = Math.min(c1[2], c2[2]);
        final double maxX = Math.max(c1[0], c2[0]), maxY = Math.max(c1[1], c2[1]), maxZ = Math.max(c1[2], c2[2]);
        final double[] out = {minX, minY, minZ, maxX - minX, maxY - minY, maxZ - minZ};
        final boolean allIntegral = integral[0] && integral[1] && integral[2] && integral[3] && integral[4] && integral[5];
        for (int k = 0; k < 6; k++) {
            final String part = parts.get(idx[k]);
            final int eq = part.indexOf('=');
            final String prefix = part.substring(0, eq + 1);
            // Preserve the original leading whitespace of the part.
            final int lead = part.indexOf(part.trim());
            parts.set(idx[k], part.substring(0, lead) + prefix + fmt(out[k], allIntegral));
        }
        return "[" + String.join(",", parts) + "]";
    }

    /** Splits selector arguments on top-level commas (NBT/quoted values may contain commas). */
    private static List<String> splitSelectorArgs(final String inner) {
        final List<String> parts = new ArrayList<>();
        int depth = 0;
        int start = 0;
        int i = 0;
        final int len = inner.length();
        while (i < len) {
            final char c = inner.charAt(i);
            if (c == '"') {
                i++;
                while (i < len) {
                    final char q = inner.charAt(i);
                    if (q == '\\') {
                        i += 2;
                        continue;
                    }
                    i++;
                    if (q == '"') {
                        break;
                    }
                }
                continue;
            }
            if (c == '{' || c == '[') {
                depth++;
            } else if (c == '}' || c == ']') {
                depth--;
            } else if (c == ',' && depth == 0) {
                parts.add(inner.substring(start, i));
                start = i + 1;
            }
            i++;
        }
        parts.add(inner.substring(start));
        return parts;
    }

    // ------------------------------------------------------------------
    // Coordinate triples
    // ------------------------------------------------------------------

    private static void rewriteCoordinateTriples(final List<Token> tokens, final BlockPos from, final BlockPos to,
                                                 final Rotation rot, final Mirror mirror) {
        int i = 0;
        while (i < tokens.size()) {
            final Token t = tokens.get(i);
            if (t.kind != KIND_WORD || t.protectedText || !isCoordComponent(t.text)) {
                i++;
                continue;
            }
            // Maximal run of consecutive coordinate-component words.
            int j = i;
            while (j < tokens.size() && tokens.get(j).kind == KIND_WORD
                    && !tokens.get(j).protectedText && isCoordComponent(tokens.get(j).text)) {
                j++;
            }
            final int runLen = j - i;
            // Process groups of three; a trailing 1-2 token remainder is never a full coordinate.
            for (int g = i; g + 2 < j; g += 3) {
                final Token tx = tokens.get(g), ty = tokens.get(g + 1), tz = tokens.get(g + 2);
                if (isAbsoluteNumber(tx.text) && isAbsoluteNumber(ty.text) && isAbsoluteNumber(tz.text)) {
                    final double[] p = transformPoint(Double.parseDouble(tx.text), Double.parseDouble(ty.text),
                            Double.parseDouble(tz.text), from, to, rot, mirror);
                    final boolean integral = tx.text.indexOf('.') < 0 && ty.text.indexOf('.') < 0 && tz.text.indexOf('.') < 0;
                    tx.text = fmt(p[0], integral);
                    ty.text = fmt(p[1], integral);
                    tz.text = fmt(p[2], integral);
                }
                // Mixed (~ / ^) triples stay untouched — relative commands keep working as-is.
            }
            i = j;
        }
    }

    /** True for an absolute numeric coordinate ({@code 10}, {@code -3.5}, {@code .5}). */
    public static boolean isAbsoluteNumber(final String s) {
        if (s == null || s.isEmpty()) {
            return false;
        }
        int i = 0;
        if (s.charAt(0) == '+' || s.charAt(0) == '-') {
            i = 1;
        }
        boolean digits = false;
        boolean dot = false;
        for (; i < s.length(); i++) {
            final char c = s.charAt(i);
            if (c >= '0' && c <= '9') {
                digits = true;
            } else if (c == '.' && !dot) {
                dot = true;
            } else {
                return false;
            }
        }
        return digits;
    }

    /** True for any coordinate component: absolute number, {@code ~}/{@code ~n}, or {@code ^n}. */
    public static boolean isCoordComponent(final String s) {
        if (s == null || s.isEmpty()) {
            return false;
        }
        final char c = s.charAt(0);
        if (c == '~') {
            return s.length() == 1 || isAbsoluteNumber(s.substring(1));
        }
        if (c == '^') {
            return s.length() == 1 || isAbsoluteNumber(s.substring(1));
        }
        return isAbsoluteNumber(s);
    }

    /** Absolute world point → template-local (minus fromOrigin) → mirror/rotate → + toOrigin. */
    private static double[] transformPoint(final double x, final double y, final double z,
                                           final BlockPos from, final BlockPos to,
                                           final Rotation rot, final Mirror mirror) {
        final double[] t = MapgenTransform.transformOffset(x - from.getX(), y - from.getY(), z - from.getZ(), rot, mirror);
        return new double[]{to.getX() + t[0], to.getY() + t[1], to.getZ() + t[2]};
    }

    /** Formats a transformed coordinate: integral when requested, else ≤6 decimals trimmed. */
    private static String fmt(final double v, final boolean integral) {
        if (integral || v == Math.rint(v)) {
            if (v >= Long.MIN_VALUE && v <= Long.MAX_VALUE) {
                return Long.toString((long) v);
            }
        }
        String s = String.format(Locale.ROOT, "%.6f", v);
        if (s.indexOf('.') >= 0) {
            s = s.replaceAll("0+$", "").replaceAll("\\.$", "");
        }
        return s;
    }
}
