package com.physmod.mapgen.gen;

import com.physmod.mapgen.data.MapProject;
import com.physmod.mapgen.model.MapTemplate;
import com.physmod.mapgen.model.SocketRule;
import com.physmod.mapgen.model.SocketRuleSet;
import com.physmod.mapgen.model.SocketScope;
import com.physmod.mapgen.model.SocketTagSelector;
import com.physmod.mapgen.model.TemplateConnector;
import com.physmod.structure.StructureAnchorBlockEntity;
import net.minecraft.core.Direction;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.Tag;
import net.minecraft.world.phys.AABB;

import java.util.List;

/**
 * Headless test suite for mapgen 13.9f socket tags, rules, scopes, engine, and persistence.
 * Run via {@code ./gradlew mapgenSocketTest}.
 */
public final class MapgenSocketTest {

    private static int passed;
    private static int failed;

    private MapgenSocketTest() {
    }

    public static void main(final String[] args) {
        testTagNormalizationAndRoundTrip();
        testSelectorParseAndMatch();
        testScopeParseAndRoundTrip();
        testRuleAndRuleSetRoundTrip();
        testEngineCorridorsAAndVentsB();
        testEngineGateAndLocalPriority();
        testEngineGeometryAndDuplicateBan();
        testEngineDirectedCanonicalOrderEqualTemplates();
        testScopeAndActionValidationHardening();
        testProjectZoneRemovalCascadeAndOmitDefaults();
        testWireRoundTripsAndRejects();
        testSelectorWireLengthBound();

        System.out.println("MapgenSocketTest: " + passed + " passed, " + failed + " failed");
        if (failed > 0) {
            throw new AssertionError("MapgenSocketTest failed with " + failed + " error(s)");
        }
    }

    private static void check(final boolean cond, final String msg) {
        if (cond) {
            passed++;
        } else {
            failed++;
            System.err.println("FAIL: " + msg);
        }
    }

    private static void checkEq(final Object expected, final Object actual, final String msg) {
        check(java.util.Objects.equals(expected, actual), msg + " (expected=" + expected + ", actual=" + actual + ")");
    }

    private static TemplateConnector conn(final String type, final String zone, final Direction dir, final String tag) {
        return new TemplateConnector(0, 0, 0, dir, type, zone, TemplateConnector.JOINT_ROLLABLE, null, tag);
    }

    private static void testTagNormalizationAndRoundTrip() {
        checkEq("a", TemplateConnector.cleanTag("  A  "), "cleanTag trim+lowercase");
        checkEq("vent_1.a-2", TemplateConnector.cleanTag("Vent_1.A-2!@#"), "cleanTag strips invalid chars");
        checkEq("", TemplateConnector.cleanTag(null), "cleanTag null -> empty");
        checkEq("", TemplateConnector.cleanTag("   "), "cleanTag blank -> empty");
        final String tooLong = "abcdefghijklmnopqrstuvwxyz0123456789";
        checkEq(TemplateConnector.MAX_SOCKET_TAG_LEN, TemplateConnector.cleanTag(tooLong).length(), "cleanTag truncates to 32");

        // Omit-when-empty NBT for TemplateConnector
        final TemplateConnector legacy = new TemplateConnector(1, 2, 3, Direction.NORTH, "room_door", "core", 0, null);
        checkEq("", legacy.tag(), "8-arg ctor defaults tag to empty");
        final CompoundTag legacyTag = legacy.toTag();
        check(!legacyTag.contains("Tag"), "empty TemplateConnector tag omitted in NBT");
        checkEq("", TemplateConnector.fromTag(legacyTag).tag(), "absent Tag reads as empty");

        // Non-empty NBT round-trip
        final TemplateConnector tagged = conn("room_door", "core", Direction.EAST, "Corridor_A");
        final CompoundTag taggedNbt = tagged.toTag();
        check(taggedNbt.contains("Tag", Tag.TAG_STRING), "non-empty TemplateConnector tag written");
        checkEq("corridor_a", TemplateConnector.fromTag(taggedNbt).tag(), "TemplateConnector tag round-trip");

        // Anchor Connector copy / sanitized / toTag / fromTag / fromAnchor
        final StructureAnchorBlockEntity.Connector ac = new StructureAnchorBlockEntity.Connector();
        ac.tag = "  Vent-B!  ";
        checkEq("  Vent-B!  ", ac.copy().tag, "anchor copy preserves tag");
        checkEq("vent-b", ac.sanitized().tag, "anchor sanitized cleans tag");
        final StructureAnchorBlockEntity.Connector acRound = StructureAnchorBlockEntity.Connector.fromTag(ac.toTag());
        checkEq("vent-b", acRound.tag, "anchor NBT round-trip");
        final StructureAnchorBlockEntity.Connector acEmpty = new StructureAnchorBlockEntity.Connector();
        check(!acEmpty.toTag().contains("Tag"), "empty anchor tag omitted in NBT");
        final TemplateConnector fromAnchor = TemplateConnector.fromAnchor(ac, 0, 0, 0);
        checkEq("vent-b", fromAnchor.tag(), "fromAnchor copies normalized tag");
    }

    private static void testSelectorParseAndMatch() {
        final SocketTagSelector any = SocketTagSelector.parse("ANY");
        check(any != null && any.kind() == SocketTagSelector.Kind.ANY, "parse any");
        checkEq("any", any.format(), "format any");
        check(any.matches("") && any.matches("a"), "any matches empty and tagged");

        final SocketTagSelector tagA = SocketTagSelector.parse("  tag:A  ");
        check(tagA != null && tagA.kind() == SocketTagSelector.Kind.TAG, "parse tag:A");
        checkEq("tag:a", tagA.format(), "format tag:a");
        check(tagA.matches("a") && tagA.matches(" A ") && !tagA.matches("b") && !tagA.matches(""), "tag:a match");

        final SocketTagSelector exc = SocketTagSelector.parse("except:b,a");
        check(exc != null && exc.kind() == SocketTagSelector.Kind.EXCEPT, "parse except:b,a");
        checkEq("except:a,b", exc.format(), "except sorted on format");
        check(!exc.matches("a") && !exc.matches("b") && exc.matches("c") && exc.matches(""), "except match");

        // Invalid forms rejected
        check(SocketTagSelector.parse(null) == null, "null selector rejected");
        check(SocketTagSelector.parse("") == null, "empty selector rejected");
        check(SocketTagSelector.parse("tag:") == null, "empty tag rejected");
        check(SocketTagSelector.parse("tag:a,b") == null, "multi tag rejected");
        check(SocketTagSelector.parse("except:") == null, "empty except rejected");
        check(SocketTagSelector.parse("except:a,a") == null, "duplicate except rejected");
        check(SocketTagSelector.parse("unknown:x") == null, "unknown selector kind rejected");

        // NBT round-trip
        checkEq(tagA.format(), SocketTagSelector.fromTag(tagA.toTag()).format(), "tag selector NBT round-trip");
        checkEq(exc.format(), SocketTagSelector.fromTag(exc.toTag()).format(), "except selector NBT round-trip");
        checkEq(any.format(), SocketTagSelector.fromTag(any.toTag()).format(), "any selector NBT round-trip");
    }

    private static void testScopeParseAndRoundTrip() {
        final SocketScope map = SocketScope.parse("map");
        check(map != null && map.kind() == SocketScope.Kind.MAP, "parse map scope");
        checkEq("map", map.format(), "format map scope");

        final SocketScope loc = SocketScope.parse("local:Core");
        check(loc != null && loc.kind() == SocketScope.Kind.LOCAL && "core".equals(loc.fromZone()), "parse local scope");
        checkEq("local:core", loc.format(), "format local scope");

        final SocketScope gate = SocketScope.parse("gate:zone_a->zone_b");
        check(gate != null && gate.kind() == SocketScope.Kind.GATE, "parse gate scope");
        checkEq("gate:zone_a->zone_b", gate.format(), "format gate scope");

        check(SocketScope.parse("gate:same->same") == null, "gate same->same rejected");
        check(SocketScope.parse("local:") == null, "local empty rejected");
        check(SocketScope.parse("bogus") == null, "bogus scope rejected");

        checkEq(loc.format(), SocketScope.fromTag(loc.toTag()).format(), "local scope NBT round-trip");
        checkEq(gate.format(), SocketScope.fromTag(gate.toTag()).format(), "gate scope NBT round-trip");
    }

    private static void testRuleAndRuleSetRoundTrip() {
        final SocketRule r1 = new SocketRule("", SocketTagSelector.tagOf("a"), SocketTagSelector.tagOf("a"),
                false, false, SocketScope.map());
        final SocketRule r2 = new SocketRule("deny_all", SocketTagSelector.any(), SocketTagSelector.any(),
                true, false, SocketScope.map());
        final SocketRuleSet set = new SocketRuleSet();
        check(set.add(r1), "add r1 auto-id");
        checkEq("r1", set.rules().get(0).id(), "auto-id is r1");
        check(set.add(r2), "add r2");
        check(!set.add(r2), "duplicate id rejected");
        check(!SocketRuleSet.EMPTY.add(r2), "EMPTY singleton is immutable");

        // Omit-default NBT
        final CompoundTag r1Tag = set.rules().get(0).toTag();
        check(!r1Tag.contains("Action"), "ALLOW Action omitted in NBT");
        check(!r1Tag.contains("Directed"), "false Directed omitted in NBT");
        check(!r1Tag.contains("Scope"), "MAP Scope omitted in NBT");

        final CompoundTag r2Tag = set.rules().get(1).toTag();
        checkEq("deny", r2Tag.getString("Action"), "DENY Action written");

        // Cap 128
        final SocketRuleSet full = new SocketRuleSet();
        for (int i = 0; i < SocketRuleSet.MAX_RULES; i++) {
            check(full.add(new SocketRule("k" + i, SocketTagSelector.any(), SocketTagSelector.any(),
                    false, false, SocketScope.map())), "add within cap " + i);
        }
        check(!full.add(new SocketRule("overflow", SocketTagSelector.any(), SocketTagSelector.any(),
                false, false, SocketScope.map())), "cap 128 enforced");
    }

    private static void testEngineCorridorsAAndVentsB() {
        final SocketRuleSet rules = new SocketRuleSet();
        rules.add(new SocketRule("aa", SocketTagSelector.tagOf("a"), SocketTagSelector.tagOf("a"),
                false, false, SocketScope.map()));
        rules.add(new SocketRule("bb", SocketTagSelector.tagOf("b"), SocketTagSelector.tagOf("b"),
                false, false, SocketScope.map()));
        rules.add(new SocketRule("deny_rest", SocketTagSelector.any(), SocketTagSelector.any(),
                true, false, SocketScope.map()));

        final TemplateConnector ca = conn("room_door", "core", Direction.NORTH, "a");
        final TemplateConnector ca2 = conn("corridor_small", "core", Direction.SOUTH, "a");
        final TemplateConnector cb = conn("elevator_shaft", "core", Direction.UP, "b");
        final TemplateConnector cb2 = conn("room_door", "core", Direction.DOWN, "b");
        final TemplateConnector cNone = conn("room_door", "core", Direction.SOUTH, "");

        check(SocketRuleEngine.canDock(rules, false, "t1", "t2", Direction.NORTH, Direction.SOUTH, ca, ca2, "core", "core"),
                "A<->A allowed");
        check(!SocketRuleEngine.canDock(rules, false, "t1", "t2", Direction.NORTH, Direction.SOUTH, ca, cb2, "core", "core"),
                "A<->B denied by final DENY");
        check(!SocketRuleEngine.canDock(rules, false, "t1", "t2", Direction.NORTH, Direction.SOUTH, ca, cNone, "core", "core"),
                "A<->untagged denied by final DENY");
        // ALLOW overrides matrix for B<->B vertically when Y axis holds
        check(SocketRuleEngine.canDock(rules, false, "t1", "t2", Direction.UP, Direction.DOWN, cb, cb2, "core", "core"),
                "B<->B vertical Y-axis allowed");
        // ALLOW does NOT bypass vertical Y-axis geometry
        check(!SocketRuleEngine.canDock(rules, false, "t1", "t2", Direction.NORTH, Direction.SOUTH, cb, cb2, "core", "core"),
                "B<->B vertical on horizontal axis rejected by geometry");

        // Legacy EMPTY matches ConnectorMatcher directly
        checkEq(ConnectorMatcher.canDock(Direction.NORTH, Direction.SOUTH, ca, ca2),
                SocketRuleEngine.canDock(SocketRuleSet.EMPTY, false, "t1", "t2", Direction.NORTH, Direction.SOUTH, ca, ca2, "core", "core"),
                "EMPTY matches legacy canDock");
    }

    private static void testEngineGateAndLocalPriority() {
        final SocketRuleSet rules = new SocketRuleSet();
        // MAP denies everything
        rules.add(new SocketRule("map_deny", SocketTagSelector.any(), SocketTagSelector.any(),
                true, false, SocketScope.map()));
        // LOCAL(core) allows A<->A — must beat MAP deny
        rules.add(new SocketRule("local_allow", SocketTagSelector.tagOf("a"), SocketTagSelector.tagOf("a"),
                false, false, SocketScope.local("core")));
        // GATE(zone_a->zone_b) directed ALLOW air<->air
        rules.add(new SocketRule("gate_ab", SocketTagSelector.tagOf("air"), SocketTagSelector.tagOf("air"),
                false, true, SocketScope.gate("zone_a", "zone_b")));

        final TemplateConnector a1 = conn("room_door", "core", Direction.NORTH, "a");
        final TemplateConnector a2 = conn("room_door", "core", Direction.SOUTH, "a");
        check(SocketRuleEngine.compatible(rules, false, "t1", "t2", a1, a2, "core", "core"),
                "LOCAL(core) overrides MAP deny");
        check(!SocketRuleEngine.compatible(rules, false, "t1", "t2", a1, a2, "other", "other"),
                "LOCAL(core) does not leak to other zone");

        final TemplateConnector air = conn("room_door", "zone_a", Direction.NORTH, "air");
        final TemplateConnector air2 = conn("room_door", "zone_b", Direction.SOUTH, "air");
        check(SocketRuleEngine.compatible(rules, false, "t1", "t2", air, air2, "zone_a", "zone_b"),
                "GATE(zone_a->zone_b) allows cross-zone air");
        // Directed GATE with swapped tag mismatch check:
        final SocketRuleSet dirGate = new SocketRuleSet();
        dirGate.add(new SocketRule("gdir", SocketTagSelector.tagOf("out"), SocketTagSelector.tagOf("in"),
                false, true, SocketScope.gate("zone_a", "zone_b")));
        final TemplateConnector out = conn("room_door", "zone_a", Direction.NORTH, "out");
        final TemplateConnector in = conn("room_door", "zone_b", Direction.SOUTH, "in");
        check(SocketRuleEngine.compatible(dirGate, false, "t1", "t2", out, in, "zone_a", "zone_b"),
                "directed GATE forward matches out->in");
        check(!SocketRuleEngine.compatible(dirGate, false, "t1", "t2", in, out, "zone_a", "zone_b"),
                "directed GATE rejects reversed tags in->out");
    }

    private static void testEngineGeometryAndDuplicateBan() {
        final SocketRuleSet allowAll = new SocketRuleSet();
        allowAll.add(new SocketRule("all", SocketTagSelector.any(), SocketTagSelector.any(),
                false, false, SocketScope.map()));
        final TemplateConnector c1 = conn("room_door", "core", Direction.NORTH, "a");
        final TemplateConnector c2 = conn("room_door", "core", Direction.SOUTH, "a");

        check(!SocketRuleEngine.canDock(allowAll, true, "same_tpl", "same_tpl",
                        Direction.NORTH, Direction.SOUTH, c1, c2, "core", "core"),
                "banSameTemplate beats ALLOW");
        check(SocketRuleEngine.canDock(allowAll, true, "tpl_a", "tpl_b",
                        Direction.NORTH, Direction.SOUTH, c1, c2, "core", "core"),
                "banSameTemplate permits different templates");
        check(!SocketRuleEngine.canDock(allowAll, false, "tpl_a", "tpl_b",
                        Direction.NORTH, Direction.EAST, c1, c2, "core", "core"),
                "non-opposite directions rejected despite ALLOW");
        checkEq(SocketRuleEngine.Reason.DUPLICATE,
                SocketRuleEngine.verdict(allowAll, true, "x", "x", Direction.NORTH, Direction.SOUTH,
                        c1, c2, "core", "core").reason(),
                "verdict reports DUPLICATE");
    }

    private static void testEngineDirectedCanonicalOrderEqualTemplates() {
        // Directed non-GATE rule: source = tag "out", target = tag "in".
        final SocketRuleSet dirMap = new SocketRuleSet();
        dirMap.add(new SocketRule("out_to_in", SocketTagSelector.tagOf("out"), SocketTagSelector.tagOf("in"),
                false, true, SocketScope.map()));
        // Final catch-all DENY makes an unmatched pair observable (otherwise legacy matrix allows doors).
        dirMap.add(new SocketRule("deny_rest", SocketTagSelector.any(), SocketTagSelector.any(),
                true, false, SocketScope.map()));
        final TemplateConnector out = conn("room_door", "core", Direction.NORTH, "out");
        final TemplateConnector in = conn("room_door", "core", Direction.SOUTH, "in");

        // Equal template ids, equal connector indices -> tie-break by connector local fields must make
        // the verdict independent of argument order.
        final boolean ab = SocketRuleEngine.canDock(dirMap, false, "same_tpl", "same_tpl",
                Direction.NORTH, Direction.SOUTH, out, in, "core", "core", 0, 0);
        final boolean ba = SocketRuleEngine.canDock(dirMap, false, "same_tpl", "same_tpl",
                Direction.NORTH, Direction.SOUTH, in, out, "core", "core", 0, 0);
        check(ab == ba, "directed non-GATE equal template id + equal conn index is order-independent");
        check(!ab, "directed rule rejects reversed canonical order (in,out swapped)");

        // Different connector indices (same template id): canonical order is deterministic.
        final boolean idxLowFirst = SocketRuleEngine.canDock(dirMap, false, "same_tpl", "same_tpl",
                Direction.NORTH, Direction.SOUTH, out, in, "core", "core", 0, 1);
        final boolean idxHighFirst = SocketRuleEngine.canDock(dirMap, false, "same_tpl", "same_tpl",
                Direction.NORTH, Direction.SOUTH, out, in, "core", "core", 1, 0);
        check(idxLowFirst != idxHighFirst, "directed non-GATE conn index flips canonical end order");

        // Connector-aware antisymmetry: swapping the arguments flips the canonical order.
        final TemplateConnector outShifted = new TemplateConnector(1, 0, 0, Direction.NORTH, "room_door", "core",
                TemplateConnector.JOINT_ROLLABLE, null, "out");
        final TemplateConnector inShifted = new TemplateConnector(-1, 0, 0, Direction.SOUTH, "room_door", "core",
                TemplateConnector.JOINT_ROLLABLE, null, "in");
        check(SocketRuleEngine.isOrderFlipped("same_tpl", "same_tpl", 0, 0, outShifted, inShifted)
                        != SocketRuleEngine.isOrderFlipped("same_tpl", "same_tpl", 0, 0, inShifted, outShifted),
                "connector-aware canonical order is antisymmetric for equal ids/indices");

        // Distinct template ids keep the legacy template-id ordering (tpl_a < tpl_b, so A is source).
        check(SocketRuleEngine.canDock(dirMap, false, "tpl_a", "tpl_b",
                Direction.NORTH, Direction.SOUTH, out, in, "core", "core"),
                "directed non-GATE distinct ids: out->in in canonical order allowed");
        check(!SocketRuleEngine.canDock(dirMap, false, "tpl_b", "tpl_a",
                Direction.NORTH, Direction.SOUTH, out, in, "core", "core"),
                "directed non-GATE distinct ids: reversed template order denied");
        // Symmetric (non-directed) rule stays order-independent regardless.
        final SocketRuleSet symMap = new SocketRuleSet();
        symMap.add(new SocketRule("sym", SocketTagSelector.tagOf("out"), SocketTagSelector.tagOf("in"),
                false, false, SocketScope.map()));
        symMap.add(new SocketRule("deny_rest", SocketTagSelector.any(), SocketTagSelector.any(),
                true, false, SocketScope.map()));
        check(SocketRuleEngine.compatible(symMap, false, "same_tpl", "same_tpl", out, in, "core", "core", 0, 0)
                        == SocketRuleEngine.compatible(symMap, false, "same_tpl", "same_tpl", in, out, "core", "core", 0, 0),
                "symmetric rule is order-independent");
        // Verdict and compatible agree on the directed orientation.
        checkEq(SocketRuleEngine.Reason.RULE_ALLOW,
                SocketRuleEngine.verdict(dirMap, false, "tpl_a", "tpl_b", Direction.NORTH, Direction.SOUTH,
                        out, in, "core", "core", 0, 1).reason(), "verdict honours index-aware ordering");
    }

    private static void testScopeAndActionValidationHardening() {
        // Scope zone sanitation mirrors MapTemplate.sanitizeId: arrows/invalid chars are rejected, not stripped.
        check(SocketScope.parse("gate:a->b->c") == null, "gate with chained arrows rejected");
        check(SocketScope.parse("gate:a->b]") == null, "gate with invalid char rejected");
        check(SocketScope.parse("gate:a->") == null, "gate empty target rejected");
        check(SocketScope.parse("gate:->b") == null, "gate empty source rejected");
        check(SocketScope.parse("local:bad zone") == null, "local zone with invalid char rejected");
        check(SocketScope.parse("local:bad_zone!") == null, "local zone with punctuation rejected");
        checkEq("badzone", MapTemplate.sanitizeId("badzone"), "sanitizeId baseline");
        checkEq(SocketScope.parse("local:zone_a").format(), "local:zone_a", "local sane zone still parses");

        final CompoundTag badAction = new CompoundTag();
        badAction.putString("Id", "x");
        badAction.put("Source", SocketTagSelector.any().toTag());
        badAction.put("Target", SocketTagSelector.any().toTag());
        badAction.putString("Action", "maybe");
        check(SocketRule.fromTag(badAction) == null, "unknown Action string rejected");
        badAction.putString("Action", "allow");
        check(SocketRule.fromTag(badAction) != null, "explicit allow Action accepted");
        badAction.putInt("Action", 1);
        check(SocketRule.fromTag(badAction) == null, "non-string Action rejected");

        // Malformed scope NBT (chained arrows) is rejected by fromTag.
        final CompoundTag badScope = new CompoundTag();
        badScope.putString("Kind", "gate");
        badScope.putString("From", "a->b");
        badScope.putString("To", "c");
        check(SocketScope.fromTag(badScope) == null, "scope fromTag rejects arrow inside zone");

        // SocketRuleSet auto-id is bounded and deterministic; cap is enforced.
        final SocketRuleSet set = new SocketRuleSet();
        for (int i = 0; i < SocketRuleSet.MAX_RULES; i++) {
            check(set.add(new SocketRule("", SocketTagSelector.any(), SocketTagSelector.any(),
                    false, false, SocketScope.map())), "auto-id add " + i);
        }
        check(!set.add(new SocketRule("", SocketTagSelector.any(), SocketTagSelector.any(),
                false, false, SocketScope.map())), "auto-id at cap rejected (no nanoTime fallback)");
    }

    private static void testProjectZoneRemovalCascadeAndOmitDefaults() {
        final MapProject empty = new MapProject();
        final CompoundTag emptyTag = empty.toTag();
        check(!emptyTag.contains("SocketRules"), "empty SocketRules omitted in MapProject NBT");
        check(!emptyTag.contains("BanSameTemplate"), "false BanSameTemplate omitted in MapProject NBT");

        final MapProject p = new MapProject();
        p.addZoneBox("zone_a", new AABB(0, 0, 0, 10, 10, 10));
        p.addZoneBox("zone_b", new AABB(10, 0, 0, 20, 10, 10));
        check(p.setBanSameTemplate(true), "setBanSameTemplate true");
        check(p.addSocketRule(new SocketRule("loc_a", SocketTagSelector.tagOf("a"), SocketTagSelector.tagOf("a"),
                false, false, SocketScope.local("zone_a"))), "add local rule for existing zone");
        check(p.addSocketRule(new SocketRule("gate_ab", SocketTagSelector.any(), SocketTagSelector.any(),
                false, false, SocketScope.gate("zone_a", "zone_b"))), "add gate rule for existing zones");
        check(!p.addSocketRule(new SocketRule("bad_loc", SocketTagSelector.any(), SocketTagSelector.any(),
                false, false, SocketScope.local("missing_zone"))), "local rule for missing zone rejected");
        checkEq(2, p.zones().size(), "socket rules never create phantom zones");

        // Round-trip
        final MapProject loaded = MapProject.fromTag(p.toTag());
        check(loaded.banSameTemplate(), "banSameTemplate round-trip");
        checkEq(2, loaded.socketRules().size(), "socketRules round-trip");

        // Zone removal cascades LOCAL & GATE rules
        check(loaded.removeZone("zone_a", -1), "removeZone zone_a");
        checkEq(0, loaded.socketRules().size(), "LOCAL(zone_a) and GATE(zone_a->zone_b) removed on zone removal");
    }

    private static void testWireRoundTripsAndRejects() {
        // 1. Connector.toBuf/fromBuf round-trip with tag (and empty tag)
        final StructureAnchorBlockEntity.Connector c = new StructureAnchorBlockEntity.Connector();
        c.relOffsetX = 1.5;
        c.relOffsetY = 2.0;
        c.relOffsetZ = -3.25;
        c.direction = Direction.SOUTH.ordinal();
        c.connectorType = "room_door";
        c.zoneGroup = "core";
        c.joint = StructureAnchorBlockEntity.JOINT_ALIGNED;
        c.targetRef = "boss";
        c.tag = "vent_a";
        final net.minecraft.network.FriendlyByteBuf buf =
                new net.minecraft.network.FriendlyByteBuf(io.netty.buffer.Unpooled.buffer());
        c.toBuf(buf);
        final StructureAnchorBlockEntity.Connector cOut = StructureAnchorBlockEntity.Connector.fromBuf(buf);
        checkEq("vent_a", cOut.tag, "Connector wire tag round-trip");
        checkEq("boss", cOut.targetRef, "Connector wire targetRef preserved");

        final StructureAnchorBlockEntity.Connector cEmpty = new StructureAnchorBlockEntity.Connector();
        cEmpty.tag = "";
        buf.clear();
        cEmpty.toBuf(buf);
        final StructureAnchorBlockEntity.Connector cEmptyOut = StructureAnchorBlockEntity.Connector.fromBuf(buf);
        checkEq("", cEmptyOut.tag, "Connector wire empty tag round-trip");

        // 2. S2COpenMapgenLibraryPacket socketTags round-trip
        final var libEntry = new com.physmod.mapgen.network.S2COpenMapgenLibraryPacket.LibraryEntry(
                "tpl_a", "core", "room", 5, 4, 5, 20, 2, 1, 0, 0, 1.0, 0, "", "", List.of("a", "b"));
        final var libPkt = new com.physmod.mapgen.network.S2COpenMapgenLibraryPacket(
                List.of(libEntry), "default", List.of("default"));
        buf.clear();
        com.physmod.mapgen.network.S2COpenMapgenLibraryPacket.encode(libPkt, buf);
        final var libOut = com.physmod.mapgen.network.S2COpenMapgenLibraryPacket.decode(buf);
        checkEq(List.of("a", "b"), libOut.entries().get(0).socketTags(), "LibraryEntry socketTags round-trip");

        // 3. C2SMapgenSocketRulePacket round-trip & reject bad action/scope
        final var c2s = new com.physmod.mapgen.network.C2SMapgenSocketRulePacket(
                com.physmod.mapgen.network.C2SMapgenSocketRulePacket.ACTION_UPSERT,
                "default", "r1", "tag:a", "except:b,c", true, true, "gate", "zone_a", "zone_b", true);
        buf.clear();
        com.physmod.mapgen.network.C2SMapgenSocketRulePacket.encode(c2s, buf);
        final var c2sOut = com.physmod.mapgen.network.C2SMapgenSocketRulePacket.decode(buf);
        checkEq(c2s, c2sOut, "C2SMapgenSocketRulePacket round-trip");

        boolean badActionRejected = false;
        buf.clear();
        buf.writeByte(99);
        try {
            com.physmod.mapgen.network.C2SMapgenSocketRulePacket.decode(buf);
        } catch (final io.netty.handler.codec.DecoderException e) {
            badActionRejected = true;
        }
        check(badActionRejected, "C2SMapgenSocketRulePacket rejects invalid action");

        // 4. S2COpenMapgenGenerationPacket socketRules + banSameTemplate round-trip & wireBound
        // (continued below in testSelectorWireLengthBound)
        final List<com.physmod.mapgen.network.S2COpenMapgenGenerationPacket.SocketRuleInfo> manyRules =
                new java.util.ArrayList<>();
        for (int i = 0; i < com.physmod.mapgen.network.S2COpenMapgenGenerationPacket.MAX_SOCKET_RULES + 5; i++) {
            manyRules.add(new com.physmod.mapgen.network.S2COpenMapgenGenerationPacket.SocketRuleInfo(
                    "r" + i, "any", "any", false, false, "map", "", ""));
        }
        final var genPkt = new com.physmod.mapgen.network.S2COpenMapgenGenerationPacket(
                List.of(), List.of("default"), "default", "default",
                new com.physmod.mapgen.network.S2COpenMapgenGenerationPacket.BudgetInfo(64, 200000, 256, 4, false),
                List.of(), List.of(), List.of(), List.of(), List.of(), null, 256, 0, List.of(),
                "default", false, List.of(), List.of(), List.of(), manyRules, true);
        buf.clear();
        com.physmod.mapgen.network.S2COpenMapgenGenerationPacket.encode(genPkt, buf);
        final var genOut = com.physmod.mapgen.network.S2COpenMapgenGenerationPacket.decode(buf);
        checkEq(com.physmod.mapgen.network.S2COpenMapgenGenerationPacket.MAX_SOCKET_RULES,
                genOut.socketRules().size(), "S2COpenMapgenGenerationPacket wireBound caps socketRules at 128");
        check(genOut.banSameTemplate(), "S2COpenMapgenGenerationPacket banSameTemplate round-trip");
    }

    /**
     * 13.9f audit MEDIUM: {@code SocketTagSelector.isValid()} (and therefore {@code fromTag}) must reject
     * any selector whose canonical {@code format()} exceeds {@code MAX_TEXT_LEN}, because the packet
     * encoders call {@code writeUtf(..., MAX_TEXT_LEN)} which throws above the bound.
     */
    private static void testSelectorWireLengthBound() {
        // 16 distinct 32-char tags -> format is ~534 chars, well past MAX_TEXT_LEN (256).
        final List<String> longTags = new java.util.ArrayList<>();
        for (int i = 0; i < SocketTagSelector.MAX_TAG_EXCEPT; i++) {
            longTags.add("t" + i + "_" + "x".repeat(30));
        }
        final SocketTagSelector overflow = new SocketTagSelector(SocketTagSelector.Kind.EXCEPT, "", longTags);
        check(overflow.format().length() > SocketTagSelector.MAX_TEXT_LEN,
                "precondition: 16 long excluded tags format past MAX_TEXT_LEN");
        check(overflow.except() != null && overflow.except().size() == SocketTagSelector.MAX_TAG_EXCEPT,
                "precondition: all 16 distinct tags survive normalization");
        check(!overflow.isValid(), "selector with format() longer than MAX_TEXT_LEN is invalid");
        check(SocketTagSelector.fromTag(overflow.toTag()) == null, "fromTag rejects an over-long selector");

        // Largest VALID selector (16 short tags) stays inside the writeUtf bound and round-trips on the wire.
        final List<String> shortTags = new java.util.ArrayList<>();
        for (int i = 0; i < SocketTagSelector.MAX_TAG_EXCEPT; i++) {
            shortTags.add("t" + i);
        }
        final SocketTagSelector ok = new SocketTagSelector(SocketTagSelector.Kind.EXCEPT, "", shortTags);
        check(ok.isValid(), "16 short excluded tags stay valid");
        check(ok.format().length() <= SocketTagSelector.MAX_TEXT_LEN, "valid except format fits writeUtf bound");
        checkEq(ok.format(), SocketTagSelector.fromTag(ok.toTag()).format(), "valid except NBT round-trip");

        // Actual wire write must not throw for the largest valid selector.
        boolean wireOk = true;
        try {
            final net.minecraft.network.FriendlyByteBuf b = new net.minecraft.network.FriendlyByteBuf(
                    io.netty.buffer.Unpooled.buffer());
            b.writeUtf(ok.format(), SocketTagSelector.MAX_TEXT_LEN);
            checkEq(ok.format(), b.readUtf(SocketTagSelector.MAX_TEXT_LEN), "largest valid selector wire round-trip");
        } catch (final RuntimeException e) {
            wireOk = false;
        }
        check(wireOk, "writeUtf(MAX_TEXT_LEN) accepts the largest valid selector");

        // Max single tag form.
        final String maxTag = "t".repeat(TemplateConnector.MAX_SOCKET_TAG_LEN);
        final SocketTagSelector tagMax = SocketTagSelector.tagOf(maxTag);
        check(tagMax.isValid(), "max-length single tag valid");
        check(tagMax.format().length() <= SocketTagSelector.MAX_TEXT_LEN, "max tag format fits bound");

        // An over-long raw tag is cleaned/truncated by the canonical ctor -> stays valid and bounded.
        final SocketTagSelector rawLong = SocketTagSelector.tagOf("a".repeat(SocketTagSelector.MAX_TEXT_LEN + 64));
        checkEq(TemplateConnector.MAX_SOCKET_TAG_LEN, rawLong.tag().length(),
                "raw over-long tag truncated at construction");
        check(rawLong.isValid() && rawLong.format().length() <= SocketTagSelector.MAX_TEXT_LEN,
                "truncated tag selector stays valid and bounded");
    }
}
