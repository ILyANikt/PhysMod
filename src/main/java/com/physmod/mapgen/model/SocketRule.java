package com.physmod.mapgen.model;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.Tag;
import org.jetbrains.annotations.Nullable;

import java.util.Locale;

/**
 * A single per-map socket docking rule (mapgen 13.9).
 *
 * <p>Omit-when-default NBT: {@code Action} is written only for {@code deny};
 * {@code Directed} only when {@code true}; {@code Scope} only when non-{@code MAP}.
 */
public record SocketRule(
        String id,
        SocketTagSelector source,
        SocketTagSelector target,
        boolean deny,
        boolean directed,
        SocketScope scope
) {
    public static final int MAX_ID_LEN = 32;

    public SocketRule {
        id = cleanId(id);
        source = source == null ? SocketTagSelector.any() : source;
        target = target == null ? SocketTagSelector.any() : target;
        scope = scope == null ? SocketScope.map() : scope;
    }

    public boolean isValid() {
        return !this.id.isEmpty()
                && this.id.length() <= MAX_ID_LEN
                && this.source != null && this.source.isValid()
                && this.target != null && this.target.isValid()
                && this.scope != null && this.scope.isValid();
    }

    /** Returns a copy with the specified id (used for auto-id generation in {@link SocketRuleSet}). */
    public SocketRule withId(final String newId) {
        return new SocketRule(newId, this.source, this.target, this.deny, this.directed, this.scope);
    }

    public CompoundTag toTag() {
        final CompoundTag t = new CompoundTag();
        t.putString("Id", this.id);
        t.put("Source", this.source.toTag());
        t.put("Target", this.target.toTag());
        if (this.deny) {
            t.putString("Action", "deny");
        }
        if (this.directed) {
            t.putBoolean("Directed", true);
        }
        if (this.scope.isLocalOrGate()) {
            final CompoundTag s = new CompoundTag();
            s.putString("Kind", this.scope.kind().name().toLowerCase(Locale.ROOT));
            s.putString("From", this.scope.fromZone());
            if (this.scope.kind() == SocketScope.Kind.GATE) {
                s.putString("To", this.scope.toZone());
            }
            t.put("Scope", s);
        }
        return t;
    }

    /**
     * Deserializes a rule from NBT. Absent-safe defaults: no {@code Action} → ALLOW,
     * no {@code Directed} → false, no {@code Scope} → MAP. Malformed selector/scope → {@code null}.
     */
    @Nullable
    public static SocketRule fromTag(@Nullable final CompoundTag t) {
        if (t == null) {
            return null;
        }
        final String id = cleanId(t.getString("Id"));
        if (id.isEmpty()) {
            return null;
        }
        final SocketTagSelector src = t.contains("Source", Tag.TAG_COMPOUND)
                ? SocketTagSelector.fromTag(t.getCompound("Source")) : null;
        final SocketTagSelector dst = t.contains("Target", Tag.TAG_COMPOUND)
                ? SocketTagSelector.fromTag(t.getCompound("Target")) : null;
        if (src == null || dst == null) {
            return null;
        }
        final boolean deny;
        if (t.contains("Action", Tag.TAG_STRING)) {
            final String act = t.getString("Action").trim().toLowerCase(Locale.ROOT);
            if ("deny".equals(act)) {
                deny = true;
            } else if ("allow".equals(act)) {
                deny = false;
            } else {
                return null;
            }
        } else if (t.contains("Action")) {
            // 13.9f: present but non-string Action is malformed — never silently default to ALLOW.
            return null;
        } else {
            deny = false;
        }
        final boolean directed = t.getBoolean("Directed");
        final SocketScope scope = t.contains("Scope", Tag.TAG_COMPOUND)
                ? SocketScope.fromTag(t.getCompound("Scope")) : SocketScope.map();
        if (scope == null) {
            return null;
        }
        final SocketRule rule = new SocketRule(id, src, dst, deny, directed, scope);
        return rule.isValid() ? rule : null;
    }

    /** Normalizes a rule id: trim, lowercase, keep {@code [a-z0-9_.-]}, truncate to {@link #MAX_ID_LEN}. */
    public static String cleanId(@Nullable final String s) {
        if (s == null) {
            return "";
        }
        final String lower = s.trim().toLowerCase(Locale.ROOT);
        if (lower.isEmpty()) {
            return "";
        }
        final StringBuilder sb = new StringBuilder(Math.min(lower.length(), MAX_ID_LEN));
        for (int i = 0; i < lower.length() && sb.length() < MAX_ID_LEN; i++) {
            final char ch = lower.charAt(i);
            if ((ch >= 'a' && ch <= 'z') || (ch >= '0' && ch <= '9')
                    || ch == '_' || ch == '.' || ch == '-') {
                sb.append(ch);
            }
        }
        return sb.toString();
    }
}
