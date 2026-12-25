package com.physmod.mapgen.gen;

import com.physmod.mapgen.model.SocketRule;
import com.physmod.mapgen.model.SocketRuleSet;
import com.physmod.mapgen.model.TemplateConnector;
import net.minecraft.core.Direction;
import org.jetbrains.annotations.Nullable;

import java.util.Locale;

/**
 * Pure static, headless socket compatibility engine (mapgen 13.9).
 *
 * <p>Evaluation order (SOCKETS_TZ §6.1):
 * <ol>
 *   <li>{@code banSameTemplate && templateIdA.equals(templateIdB)} → {@code false} (not overridable by ALLOW).</li>
 *   <li>Geometry (in {@code canDock}): opposite world directions, Y-axis for vertical types (not overridable by ALLOW).</li>
 *   <li>When {@code rules == null || rules.isEmpty()} → legacy {@link ConnectorMatcher} (zero allocations).</li>
 *   <li>First matching rule in {@code rules} (LOCAL/GATE tier first, then MAP tier): DENY → {@code false},
 *       ALLOW → {@code true} (overrides type/zone matrix within the rule's scope).</li>
 *   <li>No matching rule → legacy {@link ConnectorMatcher}.</li>
 * </ol>
 */
public final class SocketRuleEngine {

    public enum Reason {
        DUPLICATE,
        GEOMETRY,
        RULE_ALLOW,
        RULE_DENY,
        MATRIX
    }

    public record Verdict(boolean compatible, Reason reason, @Nullable String ruleId) {
    }

    private SocketRuleEngine() {
    }

    /** Type/zone/rule compatibility without world directions. */
    public static boolean compatible(@Nullable final SocketRuleSet rules, final boolean banSameTemplate,
                                     @Nullable final String templateIdA, @Nullable final String templateIdB,
                                     final TemplateConnector a, final TemplateConnector b,
                                     @Nullable final String zoneA, @Nullable final String zoneB) {
        return compatible(rules, banSameTemplate, templateIdA, templateIdB, a, b, zoneA, zoneB, 0, 0);
    }

    /**
     * Index-aware overload: {@code connIndexA}/{@code connIndexB} are the connectors' own indices
     * in their templates and make the canonical end order deterministic for directed non-GATE
     * rules even when both templates share the same id.
     */
    public static boolean compatible(@Nullable final SocketRuleSet rules, final boolean banSameTemplate,
                                     @Nullable final String templateIdA, @Nullable final String templateIdB,
                                     final TemplateConnector a, final TemplateConnector b,
                                     @Nullable final String zoneA, @Nullable final String zoneB,
                                     final int connIndexA, final int connIndexB) {
        if (banSameTemplate && isSameTemplate(templateIdA, templateIdB)) {
            return false;
        }
        if (rules == null || rules.isEmpty()) {
            return ConnectorMatcher.compatible(a, b);
        }
        final SocketRule r = rules.firstMatch(a.tag(), b.tag(), zoneA, zoneB,
                isOrderFlipped(templateIdA, templateIdB, connIndexA, connIndexB, a, b));
        if (r != null) {
            return !r.deny();
        }
        return ConnectorMatcher.compatible(a, b);
    }

    /** Full dock check: duplicate ban + geometry + rules (with fallback to legacy matrix). */
    public static boolean canDock(@Nullable final SocketRuleSet rules, final boolean banSameTemplate,
                                  @Nullable final String templateIdA, @Nullable final String templateIdB,
                                  @Nullable final Direction worldDirA, @Nullable final Direction worldDirB,
                                  final TemplateConnector a, final TemplateConnector b,
                                  @Nullable final String zoneA, @Nullable final String zoneB) {
        return canDock(rules, banSameTemplate, templateIdA, templateIdB, worldDirA, worldDirB,
                a, b, zoneA, zoneB, 0, 0);
    }

    /** Index-aware {@link #canDock} overload for deterministic directed end ordering. */
    public static boolean canDock(@Nullable final SocketRuleSet rules, final boolean banSameTemplate,
                                  @Nullable final String templateIdA, @Nullable final String templateIdB,
                                  @Nullable final Direction worldDirA, @Nullable final Direction worldDirB,
                                  final TemplateConnector a, final TemplateConnector b,
                                  @Nullable final String zoneA, @Nullable final String zoneB,
                                  final int connIndexA, final int connIndexB) {
        if (banSameTemplate && isSameTemplate(templateIdA, templateIdB)) {
            return false;
        }
        if (worldDirA == null || worldDirB == null || worldDirA != worldDirB.getOpposite()) {
            return false;
        }
        if (ConnectorMatcher.isVerticalType(norm(a.type())) || ConnectorMatcher.isVerticalType(norm(b.type()))) {
            if (worldDirA.getAxis() != Direction.Axis.Y) {
                return false;
            }
        }
        if (rules == null || rules.isEmpty()) {
            return ConnectorMatcher.canDock(worldDirA, worldDirB, a, b);
        }
        final SocketRule r = rules.firstMatch(a.tag(), b.tag(), zoneA, zoneB,
                isOrderFlipped(templateIdA, templateIdB, connIndexA, connIndexB, a, b));
        if (r != null) {
            return !r.deny();
        }
        return ConnectorMatcher.compatible(a, b);
    }

    /** Diagnostic verdict for {@code rule test} and tooling. */
    public static Verdict verdict(@Nullable final SocketRuleSet rules, final boolean banSameTemplate,
                                  @Nullable final String templateIdA, @Nullable final String templateIdB,
                                  @Nullable final Direction worldDirA, @Nullable final Direction worldDirB,
                                  final TemplateConnector a, final TemplateConnector b,
                                  @Nullable final String zoneA, @Nullable final String zoneB) {
        return verdict(rules, banSameTemplate, templateIdA, templateIdB, worldDirA, worldDirB,
                a, b, zoneA, zoneB, 0, 0);
    }

    /** Index-aware {@link #verdict} overload for deterministic directed end ordering. */
    public static Verdict verdict(@Nullable final SocketRuleSet rules, final boolean banSameTemplate,
                                  @Nullable final String templateIdA, @Nullable final String templateIdB,
                                  @Nullable final Direction worldDirA, @Nullable final Direction worldDirB,
                                  final TemplateConnector a, final TemplateConnector b,
                                  @Nullable final String zoneA, @Nullable final String zoneB,
                                  final int connIndexA, final int connIndexB) {
        if (banSameTemplate && isSameTemplate(templateIdA, templateIdB)) {
            return new Verdict(false, Reason.DUPLICATE, null);
        }
        if (worldDirA != null && worldDirB != null) {
            if (worldDirA != worldDirB.getOpposite()) {
                return new Verdict(false, Reason.GEOMETRY, null);
            }
            if ((ConnectorMatcher.isVerticalType(norm(a.type())) || ConnectorMatcher.isVerticalType(norm(b.type())))
                    && worldDirA.getAxis() != Direction.Axis.Y) {
                return new Verdict(false, Reason.GEOMETRY, null);
            }
        }
        if (rules != null && !rules.isEmpty()) {
            final SocketRule r = rules.firstMatch(a.tag(), b.tag(), zoneA, zoneB,
                    isOrderFlipped(templateIdA, templateIdB, connIndexA, connIndexB, a, b));
            if (r != null) {
                return r.deny()
                        ? new Verdict(false, Reason.RULE_DENY, r.id())
                        : new Verdict(true, Reason.RULE_ALLOW, r.id());
            }
        }
        final boolean legacy = ConnectorMatcher.compatible(a, b);
        return new Verdict(legacy, Reason.MATRIX, null);
    }

    /** Conservative prefilter for candidate selection when trial position/zone is not yet final. */
    public static boolean compatibleConservative(@Nullable final SocketRuleSet rules, final boolean banSameTemplate,
                                                 @Nullable final String templateIdA, @Nullable final String templateIdB,
                                                 final TemplateConnector a, final TemplateConnector b,
                                                 @Nullable final String zoneA, @Nullable final String zoneB) {
        return compatibleConservative(rules, banSameTemplate, templateIdA, templateIdB, a, b, zoneA, zoneB, 0, 0);
    }

    /** Index-aware conservative prefilter (checks both orientations; order is irrelevant here). */
    public static boolean compatibleConservative(@Nullable final SocketRuleSet rules, final boolean banSameTemplate,
                                                 @Nullable final String templateIdA, @Nullable final String templateIdB,
                                                 final TemplateConnector a, final TemplateConnector b,
                                                 @Nullable final String zoneA, @Nullable final String zoneB,
                                                 final int connIndexA, final int connIndexB) {
        if (banSameTemplate && isSameTemplate(templateIdA, templateIdB)) {
            return false;
        }
        if (rules == null || rules.isEmpty()) {
            return ConnectorMatcher.compatible(a, b);
        }
        final SocketRule r = rules.firstMatchConservative(a.tag(), b.tag(), zoneA, zoneB);
        if (r != null) {
            return !r.deny();
        }
        return ConnectorMatcher.compatible(a, b);
    }

    /**
     * Canonical end ordering for non-GATE {@code directed} rules:
     * compare template id, then connector index, then the connector's local geometry/fields
     * ({@code relX,relY,relZ}, tag, type, zone, direction). Returns {@code true} if end B &lt; end A.
     * The tie-break chain is a strict total order (every distinguishing field is compared), so
     * swapping the call arguments flips the verdict symmetrically and the result is independent
     * of argument order even when both templates share the same id and connector index.
     */
    public static boolean isOrderFlipped(@Nullable final String templateIdA, @Nullable final String templateIdB,
                                         final int idxA, final int idxB) {
        final String idA = templateIdA == null ? "" : templateIdA;
        final String idB = templateIdB == null ? "" : templateIdB;
        final int cmp = idA.compareTo(idB);
        if (cmp != 0) {
            return cmp > 0;
        }
        return idxA > idxB;
    }

    /**
     * Connector-aware canonical ordering: after template id and connector index, ties are broken
     * by the connectors' own local fields so the key is a strict total order.
     */
    public static boolean isOrderFlipped(@Nullable final String templateIdA, @Nullable final String templateIdB,
                                         final int idxA, final int idxB,
                                         @Nullable final TemplateConnector a, @Nullable final TemplateConnector b) {
        if (isOrderFlipped(templateIdA, templateIdB, idxA, idxB)) {
            return true;
        }
        final String idA = templateIdA == null ? "" : templateIdA;
        final String idB = templateIdB == null ? "" : templateIdB;
        if (!idA.equals(idB) || idxA != idxB) {
            return false;
        }
        if (a == null || b == null) {
            return false;
        }
        int cmp = Double.compare(a.relX(), b.relX());
        if (cmp != 0) {
            return cmp > 0;
        }
        cmp = Double.compare(a.relY(), b.relY());
        if (cmp != 0) {
            return cmp > 0;
        }
        cmp = Double.compare(a.relZ(), b.relZ());
        if (cmp != 0) {
            return cmp > 0;
        }
        cmp = a.tag().compareTo(b.tag());
        if (cmp != 0) {
            return cmp > 0;
        }
        cmp = a.type().compareTo(b.type());
        if (cmp != 0) {
            return cmp > 0;
        }
        cmp = a.zone().compareTo(b.zone());
        if (cmp != 0) {
            return cmp > 0;
        }
        return a.direction().ordinal() > b.direction().ordinal();
    }

    public static boolean isSameTemplate(@Nullable final String idA, @Nullable final String idB) {
        return idA != null && !idA.isEmpty() && idA.equals(idB);
    }

    private static String norm(@Nullable final String s) {
        return s == null ? "" : s.trim().toLowerCase(Locale.ROOT);
    }
}
