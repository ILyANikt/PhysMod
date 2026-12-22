package com.physmod.postfx.model;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.StringTag;
import net.minecraft.nbt.Tag;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.scores.Team;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

/**
 * Per-zone player exclusion / inclusion filter supporting:
 * <ul>
 *   <li>{@code uuid:<uuid>} — exact player UUID match (case-insensitive)</li>
 *   <li>{@code tag:<scoreboardTag>} — player scoreboard tag match</li>
 *   <li>{@code team:<teamName>} — player scoreboard team name match (case-insensitive)</li>
 *   <li>plain name — player username (case-insensitive) or raw UUID string match</li>
 * </ul>
 */
public final class ZoneFilter {

    public static final int MAX_ENTRIES = 128;
    public static final int MAX_ENTRY_LEN = 96;

    public enum FilterMode {
        BLACKLIST(0, "blacklist"),
        WHITELIST(1, "whitelist");

        private static final FilterMode[] BY_ID = values();

        private final int id;
        private final String serializedName;

        FilterMode(final int id, final String serializedName) {
            this.id = id;
            this.serializedName = serializedName;
        }

        public int id() {
            return this.id;
        }

        public String serializedName() {
            return this.serializedName;
        }

        public static FilterMode fromId(final int id) {
            return (id >= 0 && id < BY_ID.length) ? BY_ID[id] : BLACKLIST;
        }

        public static FilterMode byName(final String name) {
            if (name != null && "whitelist".equalsIgnoreCase(name.trim())) {
                return WHITELIST;
            }
            return BLACKLIST;
        }
    }

    public static final ZoneFilter EMPTY_BLACKLIST = new ZoneFilter(FilterMode.BLACKLIST, List.of());

    private final FilterMode mode;
    private final List<String> entries;

    public ZoneFilter(final FilterMode mode, final List<String> rawEntries) {
        this.mode = mode != null ? mode : FilterMode.BLACKLIST;
        final LinkedHashSet<String> clean = new LinkedHashSet<>();
        if (rawEntries != null) {
            for (final String raw : rawEntries) {
                if (clean.size() >= MAX_ENTRIES) {
                    break;
                }
                final String norm = normalizeEntry(raw);
                if (!norm.isEmpty()) {
                    clean.add(norm);
                }
            }
        }
        this.entries = Collections.unmodifiableList(new ArrayList<>(clean));
    }

    public FilterMode mode() {
        return this.mode;
    }

    public List<String> entries() {
        return this.entries;
    }

    public boolean isEmpty() {
        return this.entries.isEmpty();
    }

    /** Returns {@code true} when {@code player} should receive the zone's PostFX effect. */
    public boolean allows(final ServerPlayer player) {
        if (player == null) {
            return false;
        }
        final boolean matched = matchesAny(player);
        return this.mode == FilterMode.BLACKLIST ? !matched : matched;
    }

    public boolean matchesAny(final ServerPlayer player) {
        if (this.entries.isEmpty() || player == null) {
            return false;
        }
        final String playerName = player.getGameProfile().getName();
        final String playerUuid = player.getStringUUID();
        final Team team = player.getTeam();
        final String teamName = team != null ? team.getName() : null;

        for (final String entry : this.entries) {
            if (entry.startsWith("uuid:")) {
                final String target = entry.substring(5);
                if (playerUuid.equalsIgnoreCase(target)) {
                    return true;
                }
            } else if (entry.startsWith("tag:")) {
                final String targetTag = entry.substring(4);
                if (player.getTags().contains(targetTag)) {
                    return true;
                }
            } else if (entry.startsWith("team:")) {
                final String targetTeam = entry.substring(5);
                if (teamName != null && teamName.equalsIgnoreCase(targetTeam)) {
                    return true;
                }
            } else {
                if (playerName != null && playerName.equalsIgnoreCase(entry)) {
                    return true;
                }
                if (playerUuid.equalsIgnoreCase(entry)) {
                    return true;
                }
            }
        }
        return false;
    }

    public ZoneFilter withMode(final FilterMode newMode) {
        return new ZoneFilter(newMode, this.entries);
    }

    public ZoneFilter withAdded(final String rawEntry) {
        final String norm = normalizeEntry(rawEntry);
        if (norm.isEmpty() || this.entries.size() >= MAX_ENTRIES) {
            return this;
        }
        final List<String> next = new ArrayList<>(this.entries.size() + 1);
        next.addAll(this.entries);
        next.add(norm);
        return new ZoneFilter(this.mode, next);
    }

    public ZoneFilter withRemoved(final String rawEntry) {
        final String norm = normalizeEntry(rawEntry);
        if (norm.isEmpty() || this.entries.isEmpty()) {
            return this;
        }
        final List<String> next = new ArrayList<>(this.entries.size());
        for (final String e : this.entries) {
            if (!e.equalsIgnoreCase(norm)) {
                next.add(e);
            }
        }
        return new ZoneFilter(this.mode, next);
    }

    public ZoneFilter cleared() {
        return new ZoneFilter(this.mode, List.of());
    }

    public static String normalizeEntry(final String raw) {
        if (raw == null) {
            return "";
        }
        String s = raw.trim();
        if (s.isEmpty()) {
            return "";
        }
        if (s.length() > MAX_ENTRY_LEN) {
            s = s.substring(0, MAX_ENTRY_LEN);
        }
        final String lower = s.toLowerCase(Locale.ROOT);
        if (lower.startsWith("uuid:")) {
            final String rest = s.substring(5).trim().toLowerCase(Locale.ROOT);
            return rest.isEmpty() ? "" : "uuid:" + rest;
        }
        if (lower.startsWith("tag:")) {
            // Preserve tag case since MC scoreboard tags are case-sensitive!
            final String rest = s.substring(4).trim();
            return rest.isEmpty() ? "" : "tag:" + rest;
        }
        if (lower.startsWith("team:")) {
            final String rest = s.substring(5).trim();
            return rest.isEmpty() ? "" : "team:" + rest;
        }
        return s;
    }

    // ------------------------------------------------------------------
    // NBT & Network
    // ------------------------------------------------------------------

    public CompoundTag toTag() {
        final CompoundTag tag = new CompoundTag();
        tag.putString("Mode", this.mode.serializedName());
        final ListTag list = new ListTag();
        for (final String e : this.entries) {
            list.add(StringTag.valueOf(e));
        }
        tag.put("Entries", list);
        return tag;
    }

    public static ZoneFilter fromTag(final CompoundTag tag) {
        if (tag == null) {
            return EMPTY_BLACKLIST;
        }
        final FilterMode mode = FilterMode.byName(tag.getString("Mode"));
        final List<String> entries = new ArrayList<>();
        if (tag.contains("Entries", Tag.TAG_LIST)) {
            final ListTag list = tag.getList("Entries", Tag.TAG_STRING);
            for (int i = 0; i < list.size() && i < MAX_ENTRIES; i++) {
                entries.add(list.getString(i));
            }
        }
        return new ZoneFilter(mode, entries);
    }

    public void toBuf(final FriendlyByteBuf buf) {
        buf.writeVarInt(this.mode.id());
        buf.writeVarInt(this.entries.size());
        for (final String e : this.entries) {
            buf.writeUtf(e, MAX_ENTRY_LEN);
        }
    }

    public static ZoneFilter fromBuf(final FriendlyByteBuf buf) {
        final FilterMode mode = FilterMode.fromId(buf.readVarInt());
        final int count = buf.readVarInt();
        if (count < 0 || count > MAX_ENTRIES) {
            throw new IllegalArgumentException("Invalid ZoneFilter entry count: " + count);
        }
        final List<String> entries = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            entries.add(buf.readUtf(MAX_ENTRY_LEN));
        }
        return new ZoneFilter(mode, entries);
    }

    @Override
    public boolean equals(final Object o) {
        if (this == o) return true;
        if (!(o instanceof ZoneFilter that)) return false;
        return this.mode == that.mode && this.entries.equals(that.entries);
    }

    @Override
    public int hashCode() {
        return Objects.hash(this.mode, this.entries);
    }
}
