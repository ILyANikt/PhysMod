package com.physmod.mapgen.model;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.Tag;
import org.jetbrains.annotations.Nullable;

import java.util.Locale;

/**
 * Scope of a {@link SocketRule} within a single {@code MapProject} (mapgen 13.9).
 * <ul>
 *   <li>{@link Kind#MAP}: applies to pairs in the same actual placement zone.</li>
 *   <li>{@link Kind#LOCAL}: applies only when both ends are in {@code fromZone}.</li>
 *   <li>{@link Kind#GATE}: explicit cross-zone bridge between {@code fromZone} and {@code toZone}
 *       ({@code fromZone != toZone}).</li>
 * </ul>
 */
public record SocketScope(Kind kind, String fromZone, String toZone) {

    public enum Kind {
        MAP,
        LOCAL,
        GATE
    }

    private static final SocketScope MAP_INSTANCE = new SocketScope(Kind.MAP, "", "");

    public SocketScope {
        if (kind == null) {
            kind = Kind.MAP;
        }
        fromZone = normZone(fromZone);
        toZone = normZone(toZone);
        if (kind == Kind.MAP) {
            fromZone = "";
            toZone = "";
        } else if (kind == Kind.LOCAL) {
            toZone = "";
        }
    }

    public static SocketScope map() {
        return MAP_INSTANCE;
    }

    public static SocketScope local(final String zone) {
        return new SocketScope(Kind.LOCAL, zone, "");
    }

    public static SocketScope gate(final String from, final String to) {
        return new SocketScope(Kind.GATE, from, to);
    }

    public boolean isLocalOrGate() {
        return this.kind != Kind.MAP;
    }

    public boolean isValid() {
        return switch (this.kind) {
            case MAP -> true;
            case LOCAL -> !this.fromZone.isEmpty();
            case GATE -> !this.fromZone.isEmpty() && !this.toZone.isEmpty()
                    && !this.fromZone.equals(this.toZone);
        };
    }

    /** True if this scope references the given zone id (used on zone removal cascade). */
    public boolean referencesZone(final String zone) {
        final String z = normZone(zone);
        if (z.isEmpty()) {
            return false;
        }
        return switch (this.kind) {
            case MAP -> false;
            case LOCAL -> this.fromZone.equals(z);
            case GATE -> this.fromZone.equals(z) || this.toZone.equals(z);
        };
    }

    /** Canonical string: {@code map}, {@code local:<z>}, or {@code gate:<from>-><to>}. */
    public String format() {
        return switch (this.kind) {
            case MAP -> "map";
            case LOCAL -> "local:" + this.fromZone;
            case GATE -> "gate:" + this.fromZone + "->" + this.toZone;
        };
    }

    /**
     * Parses {@code map}, {@code local:<z>}, or {@code gate:<from>-><to>}.
     * Returns {@code null} on invalid input.
     */
    @Nullable
    public static SocketScope parse(@Nullable final String raw) {
        if (raw == null) {
            return null;
        }
        final String s = raw.trim().toLowerCase(Locale.ROOT);
        if (s.isEmpty() || "map".equals(s)) {
            return s.isEmpty() ? null : MAP_INSTANCE;
        }
        if (s.startsWith("local:")) {
            final String body = s.substring(6);
            final String z = normZone(body);
            if (z.isEmpty() || !z.equals(body)) {
                return null;
            }
            return local(z);
        }
        if (s.startsWith("gate:")) {
            final String body = s.substring(5);
            final int arrow = body.indexOf("->");
            if (arrow <= 0 || arrow + 2 >= body.length() || body.indexOf("->", arrow + 2) >= 0) {
                return null;
            }
            final String fromRaw = body.substring(0, arrow);
            final String toRaw = body.substring(arrow + 2);
            final String from = normZone(fromRaw);
            final String to = normZone(toRaw);
            if (from.isEmpty() || to.isEmpty() || from.equals(to)
                    || !from.equals(fromRaw) || !to.equals(toRaw)) {
                return null;
            }
            return gate(from, to);
        }
        return null;
    }

    public CompoundTag toTag() {
        final CompoundTag t = new CompoundTag();
        t.putString("Kind", this.kind.name().toLowerCase(Locale.ROOT));
        if (this.kind == Kind.LOCAL) {
            t.putString("From", this.fromZone);
        } else if (this.kind == Kind.GATE) {
            t.putString("From", this.fromZone);
            t.putString("To", this.toZone);
        }
        return t;
    }

    /** Absent-safe NBT reader; malformed LOCAL/GATE returns {@code null}. */
    @Nullable
    public static SocketScope fromTag(@Nullable final CompoundTag t) {
        if (t == null || !t.contains("Kind", Tag.TAG_STRING)) {
            return MAP_INSTANCE;
        }
        final String k = t.getString("Kind").trim().toLowerCase(Locale.ROOT);
        final SocketScope scope = switch (k) {
            case "map" -> MAP_INSTANCE;
            case "local" -> {
                final String raw = t.getString("From");
                final String z = normZone(raw);
                yield z.isEmpty() || !z.equals(raw.trim().toLowerCase(Locale.ROOT)) ? null : local(z);
            }
            case "gate" -> {
                final String rawFrom = t.getString("From");
                final String rawTo = t.getString("To");
                final String from = normZone(rawFrom);
                final String to = normZone(rawTo);
                yield from.isEmpty() || to.isEmpty() || from.equals(to)
                        || !from.equals(rawFrom.trim().toLowerCase(Locale.ROOT))
                        || !to.equals(rawTo.trim().toLowerCase(Locale.ROOT)) ? null : gate(from, to);
            }
            default -> null;
        };
        return scope != null && scope.isValid() ? scope : null;
    }

    public static String normZone(@Nullable final String s) {
        return MapTemplate.sanitizeId(s);
    }
}
