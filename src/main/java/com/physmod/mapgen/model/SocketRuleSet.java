package com.physmod.mapgen.model;

import com.mojang.logging.LogUtils;
import com.physmod.mapgen.data.MapProject;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Per-map ordered list of {@link SocketRule} entries (mapgen 13.9, cap {@value #MAX_RULES}).
 *
 * <p>Evaluation order: applicable {@code LOCAL}/{@code GATE} rules in insertion order,
 * then applicable {@code MAP} rules in insertion order. First match wins.
 * {@link #EMPTY} is an immutable singleton enabling a zero-allocation legacy fast path.
 */
public final class SocketRuleSet {

    private static final Logger LOGGER = LogUtils.getLogger();
    public static final int MAX_RULES = 128;

    /** Immutable empty singleton (zero-allocation legacy path). */
    public static final SocketRuleSet EMPTY = new SocketRuleSet(List.of(), true);

    private final List<SocketRule> rules;
    private final List<SocketRule> view;
    private final boolean immutable;

    public SocketRuleSet() {
        this.rules = new ArrayList<>();
        this.view = Collections.unmodifiableList(this.rules);
        this.immutable = false;
    }

    private SocketRuleSet(final List<SocketRule> initial, final boolean immutable) {
        this.rules = immutable ? List.copyOf(initial) : new ArrayList<>(initial);
        this.view = immutable ? this.rules : Collections.unmodifiableList(this.rules);
        this.immutable = immutable;
    }

    public boolean isEmpty() {
        return this.rules.isEmpty();
    }

    public int size() {
        return this.rules.size();
    }

    /** Unmodifiable view in insertion order. */
    public List<SocketRule> rules() {
        return this.view;
    }

    /**
     * Adds a rule. Empty id is auto-assigned {@code r<N>}. Returns {@code false} if immutable,
     * at cap, invalid, or duplicate id.
     */
    public boolean add(@Nullable final SocketRule raw) {
        if (this.immutable || raw == null || this.rules.size() >= MAX_RULES) {
            return false;
        }
        final SocketRule rule;
        if (raw.id().isEmpty()) {
            final String autoId = nextAutoId();
            if (autoId == null) {
                return false;
            }
            rule = raw.withId(autoId);
        } else {
            rule = raw;
        }
        if (!rule.isValid()) {
            return false;
        }
        for (final SocketRule existing : this.rules) {
            if (existing.id().equals(rule.id())) {
                return false;
            }
        }
        this.rules.add(rule);
        return true;
    }

    public boolean remove(@Nullable final String id) {
        if (this.immutable || id == null || id.isEmpty()) {
            return false;
        }
        final String clean = SocketRule.cleanId(id);
        return this.rules.removeIf(r -> r.id().equals(clean));
    }

    public int clear() {
        if (this.immutable || this.rules.isEmpty()) {
            return 0;
        }
        final int n = this.rules.size();
        this.rules.clear();
        return n;
    }

    /** Removes all {@code LOCAL(zone)} and {@code GATE} rules referencing {@code zone}. */
    public int onZoneRemoved(@Nullable final String zone) {
        if (this.immutable || zone == null || zone.isEmpty() || this.rules.isEmpty()) {
            return 0;
        }
        final int before = this.rules.size();
        this.rules.removeIf(r -> r.scope().referencesZone(zone));
        return before - this.rules.size();
    }

    /** Validates all rules against the given project's zones; returns human-readable errors. */
    public List<String> validate(@Nullable final MapProject project) {
        if (this.rules.isEmpty()) {
            return List.of();
        }
        final List<String> errors = new ArrayList<>();
        if (this.rules.size() > MAX_RULES) {
            errors.add("too_many_rules:" + this.rules.size());
        }
        final Set<String> zones = project == null ? Set.of() : project.zones();
        final Set<String> seenIds = new HashSet<>(this.rules.size());
        for (final SocketRule r : this.rules) {
            if (!r.isValid()) {
                errors.add("invalid_rule:" + r.id());
                continue;
            }
            if (!seenIds.add(r.id())) {
                errors.add("duplicate_id:" + r.id());
            }
            final SocketScope s = r.scope();
            if (s.kind() == SocketScope.Kind.LOCAL && !zones.contains(s.fromZone())) {
                errors.add("unknown_zone:" + r.id() + ":" + s.fromZone());
            } else if (s.kind() == SocketScope.Kind.GATE) {
                if (!zones.contains(s.fromZone())) {
                    errors.add("unknown_zone:" + r.id() + ":" + s.fromZone());
                }
                if (!zones.contains(s.toZone())) {
                    errors.add("unknown_zone:" + r.id() + ":" + s.toZone());
                }
            }
        }
        return errors;
    }

    /**
     * Returns the first matching rule: {@code LOCAL}/{@code GATE} tier first (insertion order),
     * then {@code MAP} tier (insertion order). Returns {@code null} when no rule matches.
     *
     * @param tagA         socket tag of end A (will be normalized)
     * @param tagB         socket tag of end B (will be normalized)
     * @param zoneA        actual placement zone of end A
     * @param zoneB        actual placement zone of end B
     * @param orderFlipped if {@code true}, end B is canonically smaller than end A for non-GATE
     *                     {@code directed} rules (so B is tested against {@code source} and A against {@code target})
     */
    @Nullable
    public SocketRule firstMatch(@Nullable final String tagA, @Nullable final String tagB,
                                 @Nullable final String zoneA, @Nullable final String zoneB,
                                 final boolean orderFlipped) {
        if (this.rules.isEmpty()) {
            return null;
        }
        final String za = SocketScope.normZone(zoneA);
        final String zb = SocketScope.normZone(zoneB);
        final boolean sameZone = za.equals(zb);

        // Pass 1: local tier (LOCAL / GATE) in insertion order.
        for (int i = 0; i < this.rules.size(); i++) {
            final SocketRule r = this.rules.get(i);
            final SocketScope s = r.scope();
            if (s.kind() == SocketScope.Kind.LOCAL) {
                if (sameZone && za.equals(s.fromZone()) && matchesSelectors(r, tagA, tagB, orderFlipped)) {
                    return r;
                }
            } else if (s.kind() == SocketScope.Kind.GATE) {
                if (matchesGate(r, s, tagA, tagB, za, zb)) {
                    return r;
                }
            }
        }

        // Pass 2: map tier (only within the same actual zone) in insertion order.
        if (sameZone) {
            for (int i = 0; i < this.rules.size(); i++) {
                final SocketRule r = this.rules.get(i);
                if (r.scope().kind() == SocketScope.Kind.MAP
                        && matchesSelectors(r, tagA, tagB, orderFlipped)) {
                    return r;
                }
            }
        }
        return null;
    }

    /**
     * Conservative prefilter match (when trial position/zone is not yet final):
     * checks both orientations for directed rules.
     */
    @Nullable
    public SocketRule firstMatchConservative(@Nullable final String tagA, @Nullable final String tagB,
                                             @Nullable final String zoneA, @Nullable final String zoneB) {
        final SocketRule direct = firstMatch(tagA, tagB, zoneA, zoneB, false);
        if (direct != null) {
            return direct;
        }
        return firstMatch(tagA, tagB, zoneA, zoneB, true);
    }

    private static boolean matchesSelectors(final SocketRule r,
                                            @Nullable final String tagA, @Nullable final String tagB,
                                            final boolean orderFlipped) {
        if (!r.directed()) {
            return (r.source().matches(tagA) && r.target().matches(tagB))
                    || (r.source().matches(tagB) && r.target().matches(tagA));
        }
        if (orderFlipped) {
            return r.source().matches(tagB) && r.target().matches(tagA);
        }
        return r.source().matches(tagA) && r.target().matches(tagB);
    }

    private static boolean matchesGate(final SocketRule r, final SocketScope s,
                                       @Nullable final String tagA, @Nullable final String tagB,
                                       final String za, final String zb) {
        final boolean forward = za.equals(s.fromZone()) && zb.equals(s.toZone());
        final boolean reverse = za.equals(s.toZone()) && zb.equals(s.fromZone());
        if (r.directed()) {
            // For directed GATE, source MUST be in fromZone and target in toZone.
            if (forward) {
                return r.source().matches(tagA) && r.target().matches(tagB);
            }
            if (reverse) {
                return r.source().matches(tagB) && r.target().matches(tagA);
            }
            return false;
        }
        // Symmetric GATE: either zone orientation and either selector orientation.
        if (!forward && !reverse) {
            return false;
        }
        return (r.source().matches(tagA) && r.target().matches(tagB))
                || (r.source().matches(tagB) && r.target().matches(tagA));
    }

    private String nextAutoId() {
        for (int n = 1; n <= MAX_RULES; n++) {
            final String candidate = "r" + n;
            boolean used = false;
            for (final SocketRule r : this.rules) {
                if (r.id().equals(candidate)) {
                    used = true;
                    break;
                }
            }
            if (!used) {
                return candidate;
            }
        }
        return null;
    }

    public ListTag toTag() {
        final ListTag list = new ListTag();
        for (final SocketRule r : this.rules) {
            list.add(r.toTag());
        }
        return list;
    }

    /**
     * Absent-safe loader. Malformed rules or rules referencing zones absent from {@code project}
     * are skipped with a warning log.
     */
    public static SocketRuleSet fromTag(final CompoundTag mapTag, final String key,
                                        @Nullable final MapProject project) {
        final SocketRuleSet set = new SocketRuleSet();
        if (mapTag == null || !mapTag.contains(key, Tag.TAG_LIST)) {
            return set;
        }
        final ListTag list = mapTag.getList(key, Tag.TAG_COMPOUND);
        final Set<String> zones = project == null ? null : project.zones();
        final int limit = Math.min(list.size(), MAX_RULES);
        if (list.size() > MAX_RULES) {
            LOGGER.warn("[FrontMine] SocketRules list exceeded cap {} (got {}); truncating", MAX_RULES, list.size());
        }
        for (int i = 0; i < limit; i++) {
            final SocketRule r = SocketRule.fromTag(list.getCompound(i));
            if (r == null) {
                LOGGER.warn("[FrontMine] Skipping malformed socket rule at index {}", i);
                continue;
            }
            if (zones != null) {
                final SocketScope s = r.scope();
                if (s.kind() == SocketScope.Kind.LOCAL && !zones.contains(s.fromZone())) {
                    LOGGER.warn("[FrontMine] Skipping socket rule '{}' referencing missing local zone '{}'",
                            r.id(), s.fromZone());
                    continue;
                }
                if (s.kind() == SocketScope.Kind.GATE
                        && (!zones.contains(s.fromZone()) || !zones.contains(s.toZone()))) {
                    LOGGER.warn("[FrontMine] Skipping socket rule '{}' referencing missing gate zone(s) '{}' -> '{}'",
                            r.id(), s.fromZone(), s.toZone());
                    continue;
                }
            }
            if (!set.add(r)) {
                LOGGER.warn("[FrontMine] Skipping duplicate/invalid socket rule '{}'", r.id());
            }
        }
        return set;
    }
}
