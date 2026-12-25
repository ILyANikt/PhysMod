package com.physmod.mapgen.model;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.StringTag;
import net.minecraft.nbt.Tag;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Socket tag selector (mapgen 13.9): exactly three forms — {@code any}, {@code tag:<t>},
 * or {@code except:<a,b>}. No OR-groups or type/zone/role selectors.
 */
public record SocketTagSelector(Kind kind, String tag, @Nullable List<String> except) {

    public enum Kind {
        ANY,
        TAG,
        EXCEPT
    }

    /** Canonical string length cap for wire/command validation. */
    public static final int MAX_TEXT_LEN = 256;
    /** Maximum number of excluded tags in an {@code except:...} selector. */
    public static final int MAX_TAG_EXCEPT = 16;

    private static final SocketTagSelector ANY_INSTANCE = new SocketTagSelector(Kind.ANY, "", null);

    public SocketTagSelector {
        if (kind == null) {
            kind = Kind.ANY;
        }
        switch (kind) {
            case ANY -> {
                tag = "";
                except = null;
            }
            case TAG -> {
                tag = TemplateConnector.cleanTag(tag);
                except = null;
            }
            case EXCEPT -> {
                tag = "";
                if (except == null) {
                    except = List.of();
                } else {
                    final List<String> sorted = new ArrayList<>(except.size());
                    for (final String s : except) {
                        sorted.add(TemplateConnector.cleanTag(s));
                    }
                    Collections.sort(sorted);
                    except = List.copyOf(sorted);
                }
            }
        }
    }

    public static SocketTagSelector any() {
        return ANY_INSTANCE;
    }

    public static SocketTagSelector tagOf(final String rawTag) {
        return new SocketTagSelector(Kind.TAG, rawTag, null);
    }

    public static SocketTagSelector exceptOf(final Collection<String> tags) {
        final List<String> cleaned = new ArrayList<>(tags == null ? 0 : tags.size());
        if (tags != null) {
            for (final String s : tags) {
                cleaned.add(TemplateConnector.cleanTag(s));
            }
        }
        return new SocketTagSelector(Kind.EXCEPT, "", cleaned);
    }

    /**
     * Parses {@code any}, {@code tag:<t>}, or {@code except:<a,b>}.
     * Returns {@code null} on any syntax/normalization/cap/duplicate error.
     */
    @Nullable
    public static SocketTagSelector parse(@Nullable final String raw) {
        if (raw == null) {
            return null;
        }
        final String s = raw.trim().toLowerCase(Locale.ROOT);
        if (s.isEmpty() || s.length() > MAX_TEXT_LEN) {
            return null;
        }
        if ("any".equals(s)) {
            return ANY_INSTANCE;
        }
        if (s.startsWith("tag:")) {
            final String body = s.substring(4);
            if (body.isEmpty() || body.indexOf(',') >= 0 || body.indexOf(' ') >= 0) {
                return null;
            }
            final String cleaned = TemplateConnector.cleanTag(body);
            if (cleaned.isEmpty() || !cleaned.equals(body)) {
                return null;
            }
            return new SocketTagSelector(Kind.TAG, cleaned, null);
        }
        if (s.startsWith("except:")) {
            final String body = s.substring(7);
            if (body.isEmpty() || body.indexOf(' ') >= 0) {
                return null;
            }
            final String[] parts = body.split(",", -1);
            if (parts.length == 0 || parts.length > MAX_TAG_EXCEPT) {
                return null;
            }
            final Set<String> seen = new HashSet<>(parts.length);
            final List<String> list = new ArrayList<>(parts.length);
            for (final String part : parts) {
                if (part.isEmpty()) {
                    return null;
                }
                final String cleaned = TemplateConnector.cleanTag(part);
                if (cleaned.isEmpty() || !cleaned.equals(part) || !seen.add(cleaned)) {
                    return null;
                }
                list.add(cleaned);
            }
            return new SocketTagSelector(Kind.EXCEPT, "", list);
        }
        return null;
    }

    /** Canonical string representation: {@code any}, {@code tag:<a>}, or {@code except:<a,b>}. */
    public String format() {
        return switch (this.kind) {
            case ANY -> "any";
            case TAG -> "tag:" + this.tag;
            case EXCEPT -> "except:" + (this.except == null ? "" : String.join(",", this.except));
        };
    }

    /**
     * Tests whether {@code socketTag} matches this selector.
     * {@code ANY} matches every tag including empty; {@code TAG(a)} never matches empty;
     * {@code EXCEPT(S)} matches empty unless empty is explicitly in {@code S}.
     */
    public boolean matches(@Nullable final String socketTag) {
        return switch (this.kind) {
            case ANY -> true;
            case TAG -> !this.tag.isEmpty() && this.tag.equals(TemplateConnector.cleanTag(socketTag));
            case EXCEPT -> this.except != null && !this.except.contains(TemplateConnector.cleanTag(socketTag));
        };
    }

    public boolean isValid() {
        // 13.9f audit MEDIUM: the wire bound is MAX_TEXT_LEN (256) and writeUtf throws above it, so
        // the canonical formatted string must never exceed it. With the per-tag cap of 32 and at most
        // MAX_TAG_EXCEPT (16) excluded tags this holds mathematically; the guard below keeps the
        // invariant local in case the caps ever change.
        if (this.format().length() > MAX_TEXT_LEN) {
            return false;
        }
        return switch (this.kind) {
            case ANY -> true;
            case TAG -> !this.tag.isEmpty() && this.tag.length() <= TemplateConnector.MAX_SOCKET_TAG_LEN;
            case EXCEPT -> {
                if (this.except == null || this.except.isEmpty() || this.except.size() > MAX_TAG_EXCEPT) {
                    yield false;
                }
                final Set<String> seen = new HashSet<>(this.except.size());
                for (final String e : this.except) {
                    if (e == null || e.isEmpty() || e.length() > TemplateConnector.MAX_SOCKET_TAG_LEN
                            || !seen.add(e)) {
                        yield false;
                    }
                }
                yield true;
            }
        };
    }

    public CompoundTag toTag() {
        final CompoundTag t = new CompoundTag();
        t.putString("Kind", this.kind.name().toLowerCase(Locale.ROOT));
        if (this.kind == Kind.TAG) {
            t.putString("Tag", this.tag);
        } else if (this.kind == Kind.EXCEPT && this.except != null) {
            final ListTag list = new ListTag();
            for (final String s : this.except) {
                list.add(StringTag.valueOf(s));
            }
            t.put("Except", list);
        }
        return t;
    }

    /** Deserializes a selector from NBT; returns {@code null} if malformed or invalid. */
    @Nullable
    public static SocketTagSelector fromTag(@Nullable final CompoundTag t) {
        if (t == null || !t.contains("Kind", Tag.TAG_STRING)) {
            return null;
        }
        final String k = t.getString("Kind").trim().toLowerCase(Locale.ROOT);
        final SocketTagSelector sel = switch (k) {
            case "any" -> ANY_INSTANCE;
            case "tag" -> {
                if (!t.contains("Tag", Tag.TAG_STRING)) {
                    yield null;
                }
                final String raw = t.getString("Tag");
                final String cleaned = TemplateConnector.cleanTag(raw);
                yield (cleaned.isEmpty() || !cleaned.equals(raw.trim().toLowerCase(Locale.ROOT)))
                        ? null : new SocketTagSelector(Kind.TAG, cleaned, null);
            }
            case "except" -> {
                if (!t.contains("Except", Tag.TAG_LIST)) {
                    yield null;
                }
                final ListTag list = t.getList("Except", Tag.TAG_STRING);
                if (list.isEmpty() || list.size() > MAX_TAG_EXCEPT) {
                    yield null;
                }
                final Set<String> seen = new HashSet<>(list.size());
                final List<String> out = new ArrayList<>(list.size());
                for (int i = 0; i < list.size(); i++) {
                    final String raw = list.getString(i);
                    final String cleaned = TemplateConnector.cleanTag(raw);
                    if (cleaned.isEmpty() || !cleaned.equals(raw.trim().toLowerCase(Locale.ROOT))
                            || !seen.add(cleaned)) {
                        yield null;
                    }
                    out.add(cleaned);
                }
                yield new SocketTagSelector(Kind.EXCEPT, "", out);
            }
            default -> null;
        };
        // 13.9f audit MEDIUM: reject anything whose wire form would overflow the 256-char writeUtf bound
        // (isValid() already checks format() length; this keeps the guard explicit on the NBT path too).
        return sel != null && sel.isValid() && sel.format().length() <= MAX_TEXT_LEN ? sel : null;
    }
}
