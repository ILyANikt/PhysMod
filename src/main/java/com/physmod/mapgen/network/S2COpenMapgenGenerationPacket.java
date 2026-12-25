package com.physmod.mapgen.network;

import com.physmod.config.PhysModServerConfig;
import com.physmod.mapgen.data.MapProject;
import com.physmod.mapgen.data.MapgenSavedData;
import com.physmod.mapgen.data.TemplateLibrary;
import com.physmod.mapgen.gen.MapPlanner;
import com.physmod.mapgen.model.LandmarkRecord;
import com.physmod.mapgen.model.MapPlan;
import com.physmod.mapgen.model.MapTemplate;
import com.physmod.mapgen.model.MapgenBudgets;
import com.physmod.mapgen.model.PlacedNode;
import com.physmod.mapgen.model.SocketRule;
import com.physmod.mapgen.model.SocketRuleSet;
import com.physmod.mapgen.model.SocketScope;
import com.physmod.mapgen.model.SocketTagSelector;
import com.physmod.mapgen.model.TemplateRole;
import com.physmod.mapgen.place.TemplatePlacer;
import io.netty.handler.codec.DecoderException;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.phys.AABB;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.fml.DistExecutor;
import net.minecraftforge.network.NetworkEvent;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * S2C: opens (or refreshes in place) the detailed mapgen generation GUI (13.6 F5) with a full
 * server-authoritative snapshot: library templates (weight/quota/variant group + per-map override),
 * map context, effective budgets, coordinate-zone summary, registered landmarks (read-only),
 * role/zone quotas, the last plan's stats + encoded diagnostics, the live pacing config value and the
 * shared placer's pending-job count. Dedicated-server safe via {@link DistExecutor}; the client opener
 * re-checks Creative and updates an already-open {@code MapgenGenerationScreen} in place (preserving
 * drafts). All counts are wire-bounded; the client never supplies placement coordinates.
 *
 * <p>13.8 extends the snapshot for the no-commands control center: the per-map layout mode + dead-end
 * ban, zone class labels, and the full zone whitelist / weight-override detail (so the GUI can edit
 * them), alongside the existing map ids list used by the map create/use/delete UI.
 */
public record S2COpenMapgenGenerationPacket(
        List<GenTemplate> templates,
        List<String> mapIds,
        String activeMapId,
        String mapId,
        BudgetInfo budgets,
        List<ZoneInfo> zones,
        List<LandmarkInfo> landmarks,
        List<RoleQuota> roleQuotas,
        List<ZoneRoleQuota> zoneRoleQuotas,
        List<ZoneTemplateQuota> zoneTemplateQuotas,
        @Nullable PlanInfo plan,
        int blocksPerTick,
        int pendingJobs,
        List<Component> variantWarnings,
        String layoutMode,
        boolean banDeadEnds,
        List<ZoneClass> zoneClasses,
        List<ZoneAllow> zoneAllows,
        List<ZoneWeight> zoneWeights,
        List<SocketRuleInfo> socketRules,
        boolean banSameTemplate) {

    /** 13.9 compatible 19-arg constructor (defaults to empty socket rules and {@code banSameTemplate=false}). */
    public S2COpenMapgenGenerationPacket(
            List<GenTemplate> templates, List<String> mapIds, String activeMapId, String mapId,
            BudgetInfo budgets, List<ZoneInfo> zones, List<LandmarkInfo> landmarks,
            List<RoleQuota> roleQuotas, List<ZoneRoleQuota> zoneRoleQuotas,
            List<ZoneTemplateQuota> zoneTemplateQuotas, @Nullable PlanInfo plan,
            int blocksPerTick, int pendingJobs, List<Component> variantWarnings,
            String layoutMode, boolean banDeadEnds, List<ZoneClass> zoneClasses,
            List<ZoneAllow> zoneAllows, List<ZoneWeight> zoneWeights) {
        this(templates, mapIds, activeMapId, mapId, budgets, zones, landmarks,
                roleQuotas, zoneRoleQuotas, zoneTemplateQuotas, plan,
                blocksPerTick, pendingJobs, variantWarnings,
                layoutMode, banDeadEnds, zoneClasses, zoneAllows, zoneWeights,
                List.of(), false);
    }

    /** Library row + per-map global weight override ({@code mapOverride} NaN = no override). */
    public record GenTemplate(String id, String zone, String role, double weight, int quota,
                              String variantGroup, double mapOverride,
                              int sizeX, int sizeY, int sizeZ, int blockCount, String landmarkName) {
    }

    /** Effective global budgets (config base unless explicitly overridden) + the explicit flag. */
    public record BudgetInfo(int maxRooms, int maxBlocks, int maxRadius, int loopEdges, boolean explicit) {
    }

    /** Zone summary: volumes/whitelist/weights counts, room/block caps (-1 unlimited), placed counts. */
    public record ZoneInfo(String zone, int boxCount, int whitelistCount, int weightCount,
                           int rooms, int blocks, int placedNodes, int placedBlocks) {
    }

    /** Read-only registered landmark row. */
    public record LandmarkInfo(String name, String templateId, int x, int y, int z, int rotDeg, String mirror) {
    }

    public record RoleQuota(String role, int quota) {
    }

    public record ZoneRoleQuota(String zone, String role, int quota) {
    }

    public record ZoneTemplateQuota(String zone, String templateId, int quota) {
    }

    /** 13.8: per-zone class label (authoring metadata; does not affect planning). */
    public record ZoneClass(String zone, String cls) {
    }

    /** 13.8: one zone whitelist entry (no entries for a zone = all templates allowed). */
    public record ZoneAllow(String zone, String templateId) {
    }

    /** 13.8: one per-zone template weight override. */
    public record ZoneWeight(String zone, String templateId, double weight) {
    }

    /** 13.9: one per-map socket docking rule snapshot. */
    public record SocketRuleInfo(String id, String source, String target,
                                 boolean deny, boolean directed,
                                 String scope, String fromZone, String toZone) {
    }

    /** Last-plan stats + raw encoded validationMessage (decoded client-side via the shared command renderer). */
    public record PlanInfo(long seed, int nodes, int landmarks, int edges, int caps, int totalBlocks,
                           boolean connected, boolean hasBbox,
                           double minX, double minY, double minZ, double maxX, double maxY, double maxZ,
                           String validationMessage, boolean edgesEmpty) {
    }

    private static final int MAX_ROLE_QUOTAS = TemplateRole.values().length;
    private static final int MAX_ZONE_ROLE_QUOTAS = MapProject.MAX_ZONES * MAX_ROLE_QUOTAS;
    private static final int MAX_WARNINGS = 64;
    /** 13.8: whitelist entries across all zones (per-zone cap {@link MapProject#MAX_ZONE_ALLOWED}). */
    private static final int MAX_ZONE_ALLOWS = MapProject.MAX_ZONES * MapProject.MAX_ZONE_ALLOWED;
    /** 13.8: weight overrides across all zones (at most one per zone per library template). */
    private static final int MAX_ZONE_WEIGHTS = MapProject.MAX_ZONES * TemplateLibrary.MAX_TEMPLATES;
    /** 13.9: per-map socket rules cap. */
    public static final int MAX_SOCKET_RULES = SocketRuleSet.MAX_RULES;

    /** Builds the full snapshot from live server state (server thread). */
    public static S2COpenMapgenGenerationPacket fromServer(final ServerPlayer player) {
        final ServerLevel level = player.serverLevel();
        final MinecraftServer server = level.getServer();
        final TemplateLibrary lib = TemplateLibrary.get(server);
        final MapgenSavedData data = MapgenSavedData.get(level);
        final String mapId = data.activeMapId();
        final MapProject project = data.project(mapId);

        final List<GenTemplate> templates = new ArrayList<>();
        for (final TemplateLibrary.IndexEntry e : lib.entries()) {
            final Double ov = project == null ? null : project.globalWeight(e.id);
            templates.add(new GenTemplate(e.id, e.zone, e.role.serialName(), e.weight, e.quota, e.variantGroup,
                    ov == null ? Double.NaN : ov, e.sizeX, e.sizeY, e.sizeZ, e.blockCount, e.landmarkName));
        }

        final MapgenBudgets b = data.budgets(mapId);
        final boolean explicit = data.hasExplicitBudgets(mapId);
        final BudgetInfo budgets = new BudgetInfo(
                explicit ? b.maxRooms : PhysModServerConfig.getMapgenMaxRooms(),
                explicit ? b.maxBlocks : PhysModServerConfig.getMapgenMaxBlocks(),
                explicit ? b.maxRadius : PhysModServerConfig.getMapgenMaxRadius(),
                explicit ? b.loopEdges : PhysModServerConfig.getMapgenLoopEdges(),
                explicit);

        // Placed-node counts per zone (registry order; deterministic).
        final Map<String, int[]> placed = new LinkedHashMap<>();
        for (final PlacedNode n : data.placedNodes(mapId)) {
            final int[] c = placed.computeIfAbsent(n.zone, k -> new int[2]);
            c[0]++;
            c[1] += n.blockCount;
        }
        final List<ZoneInfo> zones = new ArrayList<>();
        final List<ZoneClass> zoneClasses = new ArrayList<>();
        final List<ZoneAllow> zoneAllows = new ArrayList<>();
        final List<ZoneWeight> zoneWeights = new ArrayList<>();
        if (project != null) {
            for (final String zone : project.zones()) {
                final MapgenBudgets.ZoneBudget zb = b.perZoneBudgets.get(zone);
                final int[] pc = placed.getOrDefault(zone, new int[2]);
                zones.add(new ZoneInfo(zone, project.zoneBoxes(zone).size(), project.allowedTemplates(zone).size(),
                        project.zoneWeights(zone).size(), zb == null ? -1 : zb.maxRooms, zb == null ? -1 : zb.maxBlocks,
                        pc[0], pc[1]));
                final String cls = project.zoneClass(zone);
                if (!cls.isEmpty()) {
                    zoneClasses.add(new ZoneClass(zone, cls));
                }
                for (final String tpl : project.allowedTemplates(zone)) {
                    zoneAllows.add(new ZoneAllow(zone, tpl));
                }
                for (final Map.Entry<String, Double> w : project.zoneWeights(zone).entrySet()) {
                    zoneWeights.add(new ZoneWeight(zone, w.getKey(), w.getValue()));
                }
            }
        }

        final List<LandmarkInfo> landmarks = new ArrayList<>();
        for (final LandmarkRecord rec : data.landmarks(mapId)) {
            landmarks.add(new LandmarkInfo(rec.name(), rec.templateId(),
                    rec.pos().getX(), rec.pos().getY(), rec.pos().getZ(),
                    rec.rotation().ordinal() * 90, rec.mirror().getSerializedName()));
        }

        final List<RoleQuota> roleQuotas = new ArrayList<>();
        final List<ZoneRoleQuota> zoneRoleQuotas = new ArrayList<>();
        final List<ZoneTemplateQuota> zoneTemplateQuotas = new ArrayList<>();
        if (project != null) {
            for (final Map.Entry<TemplateRole, Integer> e : project.roleQuotas().entrySet()) {
                roleQuotas.add(new RoleQuota(e.getKey().serialName(), e.getValue()));
            }
            for (final Map.Entry<String, Map<TemplateRole, Integer>> z : project.zoneRoleQuotas().entrySet()) {
                for (final Map.Entry<TemplateRole, Integer> e : z.getValue().entrySet()) {
                    zoneRoleQuotas.add(new ZoneRoleQuota(z.getKey(), e.getKey().serialName(), e.getValue()));
                }
            }
            for (final Map.Entry<String, Map<String, Integer>> z : project.zoneTemplateQuotas().entrySet()) {
                for (final Map.Entry<String, Integer> e : z.getValue().entrySet()) {
                    zoneTemplateQuotas.add(new ZoneTemplateQuota(z.getKey(), e.getKey(), e.getValue()));
                }
            }
        }

        final MapPlan plan = data.lastPlan(mapId);
        PlanInfo planInfo = null;
        if (plan != null) {
            final AABB bb = plan.boundingBox;
            planInfo = new PlanInfo(plan.seed, plan.nodes.size(), plan.landmarkCount(), plan.edges.size(),
                    plan.caps.size(), plan.totalBlocks, plan.connected, bb != null,
                    bb == null ? 0 : bb.minX, bb == null ? 0 : bb.minY, bb == null ? 0 : bb.minZ,
                    bb == null ? 0 : bb.maxX, bb == null ? 0 : bb.maxY, bb == null ? 0 : bb.maxZ,
                    plan.validationMessage == null ? "" : plan.validationMessage, plan.edges.isEmpty());
        }

        final List<Component> warnings = new ArrayList<>();
        for (final MapPlanner.VariantDivergence d : MapPlanner.variantGroupDivergences(lib)) {
            warnings.add(Component.translatable("command.frontmine.mapgen.variant.divergence",
                    d.memberId(), d.baseId(), d.memberSignature(), d.baseSignature()));
            if (warnings.size() >= MAX_WARNINGS) {
                break;
            }
        }

        final List<SocketRuleInfo> socketRules = new ArrayList<>();
        if (project != null && !project.socketRules().isEmpty()) {
            for (final SocketRule r : project.socketRules().rules()) {
                final String scopeKind = r.scope().kind().name().toLowerCase(java.util.Locale.ROOT);
                socketRules.add(new SocketRuleInfo(r.id(), r.source().format(), r.target().format(),
                        r.deny(), r.directed(), scopeKind, r.scope().fromZone(), r.scope().toZone()));
            }
        }
        final boolean banSameTemplate = project != null && project.banSameTemplate();

        // M-1 (13.6 audit): defensive wire bounds — even a corrupt/legacy in-memory state must never
        // emit more entries than decode() accepts (an over-cap zone list used to kick the client with
        // a DecoderException). MapProject now caps rule-only zone creation too; this is belt-and-braces.
        return new S2COpenMapgenGenerationPacket(
                wireBound(templates, TemplateLibrary.MAX_TEMPLATES),
                wireBound(new ArrayList<>(data.mapIds()), MapgenSavedData.MAX_MAPS),
                mapId, mapId, budgets,
                wireBound(zones, MapProject.MAX_ZONES),
                wireBound(landmarks, MapProject.MAX_LANDMARKS),
                wireBound(roleQuotas, MAX_ROLE_QUOTAS),
                wireBound(zoneRoleQuotas, MAX_ZONE_ROLE_QUOTAS),
                wireBound(zoneTemplateQuotas, MapProject.MAX_QUOTA_ENTRIES),
                planInfo, PhysModServerConfig.getMapgenBlocksPerTick(), TemplatePlacer.pendingJobs(),
                wireBound(warnings, MAX_WARNINGS),
                project == null ? com.physmod.mapgen.model.LayoutMode.DEFAULT.serialName() : project.layoutMode().serialName(),
                project != null && project.banDeadEnds(),
                wireBound(zoneClasses, MapProject.MAX_ZONES),
                wireBound(zoneAllows, MAX_ZONE_ALLOWS),
                wireBound(zoneWeights, MAX_ZONE_WEIGHTS),
                wireBound(socketRules, MAX_SOCKET_RULES),
                banSameTemplate);
    }

    /**
     * M-1 (13.6 audit): defensive wire bound — truncates a snapshot list to what {@link #decode}
     * accepts, so the server can never emit a count that disconnects the client. Pure (no Minecraft
     * state), headless-testable; returns the same list when already within bounds.
     */
    public static <T> List<T> wireBound(final List<T> list, final int max) {
        return list.size() <= max ? list : new ArrayList<>(list.subList(0, max));
    }

    public static void encode(final S2COpenMapgenGenerationPacket msg, final FriendlyByteBuf buf) {
        buf.writeVarInt(msg.templates.size());
        for (final GenTemplate t : msg.templates) {
            buf.writeUtf(t.id, MapTemplate.MAX_ID_LEN);
            buf.writeUtf(t.zone, MapTemplate.MAX_ID_LEN);
            buf.writeUtf(t.role, 16);
            buf.writeDouble(t.weight);
            buf.writeVarInt(t.quota);
            buf.writeUtf(t.variantGroup == null ? "" : t.variantGroup, MapTemplate.MAX_ID_LEN);
            buf.writeDouble(t.mapOverride);
            buf.writeVarInt(t.sizeX);
            buf.writeVarInt(t.sizeY);
            buf.writeVarInt(t.sizeZ);
            buf.writeVarInt(t.blockCount);
            buf.writeUtf(t.landmarkName == null ? "" : t.landmarkName, MapTemplate.MAX_ID_LEN);
        }
        buf.writeVarInt(msg.mapIds.size());
        for (final String id : msg.mapIds) {
            buf.writeUtf(id, MapTemplate.MAX_ID_LEN);
        }
        buf.writeUtf(msg.activeMapId == null ? "" : msg.activeMapId, MapTemplate.MAX_ID_LEN);
        buf.writeUtf(msg.mapId == null ? "" : msg.mapId, MapTemplate.MAX_ID_LEN);
        buf.writeVarInt(msg.budgets.maxRooms);
        buf.writeVarInt(msg.budgets.maxBlocks);
        buf.writeVarInt(msg.budgets.maxRadius);
        buf.writeVarInt(msg.budgets.loopEdges);
        buf.writeBoolean(msg.budgets.explicit);
        buf.writeVarInt(msg.zones.size());
        for (final ZoneInfo z : msg.zones) {
            buf.writeUtf(z.zone, MapTemplate.MAX_ID_LEN);
            buf.writeVarInt(z.boxCount);
            buf.writeVarInt(z.whitelistCount);
            buf.writeVarInt(z.weightCount);
            buf.writeInt(z.rooms);
            buf.writeInt(z.blocks);
            buf.writeVarInt(z.placedNodes);
            buf.writeVarInt(z.placedBlocks);
        }
        buf.writeVarInt(msg.landmarks.size());
        for (final LandmarkInfo l : msg.landmarks) {
            buf.writeUtf(l.name, MapTemplate.MAX_ID_LEN);
            buf.writeUtf(l.templateId, MapTemplate.MAX_ID_LEN);
            buf.writeInt(l.x);
            buf.writeInt(l.y);
            buf.writeInt(l.z);
            buf.writeVarInt(l.rotDeg);
            buf.writeUtf(l.mirror, 16);
        }
        buf.writeVarInt(msg.roleQuotas.size());
        for (final RoleQuota q : msg.roleQuotas) {
            buf.writeUtf(q.role, 16);
            buf.writeVarInt(q.quota);
        }
        buf.writeVarInt(msg.zoneRoleQuotas.size());
        for (final ZoneRoleQuota q : msg.zoneRoleQuotas) {
            buf.writeUtf(q.zone, MapTemplate.MAX_ID_LEN);
            buf.writeUtf(q.role, 16);
            buf.writeVarInt(q.quota);
        }
        buf.writeVarInt(msg.zoneTemplateQuotas.size());
        for (final ZoneTemplateQuota q : msg.zoneTemplateQuotas) {
            buf.writeUtf(q.zone, MapTemplate.MAX_ID_LEN);
            buf.writeUtf(q.templateId, MapTemplate.MAX_ID_LEN);
            buf.writeVarInt(q.quota);
        }
        buf.writeBoolean(msg.plan != null);
        if (msg.plan != null) {
            final PlanInfo p = msg.plan;
            buf.writeLong(p.seed);
            buf.writeVarInt(p.nodes);
            buf.writeVarInt(p.landmarks);
            buf.writeVarInt(p.edges);
            buf.writeVarInt(p.caps);
            buf.writeVarInt(p.totalBlocks);
            buf.writeBoolean(p.connected);
            buf.writeBoolean(p.hasBbox);
            buf.writeDouble(p.minX);
            buf.writeDouble(p.minY);
            buf.writeDouble(p.minZ);
            buf.writeDouble(p.maxX);
            buf.writeDouble(p.maxY);
            buf.writeDouble(p.maxZ);
            buf.writeUtf(p.validationMessage == null ? "" : p.validationMessage, 512);
            buf.writeBoolean(p.edgesEmpty);
        }
        buf.writeVarInt(msg.blocksPerTick);
        buf.writeVarInt(msg.pendingJobs);
        buf.writeVarInt(msg.variantWarnings.size());
        for (final Component c : msg.variantWarnings) {
            buf.writeComponent(c);
        }
        // 13.8: layout / dead-end ban / zone class+whitelist+weight detail (editable control center).
        buf.writeUtf(msg.layoutMode == null ? "default" : msg.layoutMode, 16);
        buf.writeBoolean(msg.banDeadEnds);
        buf.writeVarInt(msg.zoneClasses.size());
        for (final ZoneClass zc : msg.zoneClasses) {
            buf.writeUtf(zc.zone, MapTemplate.MAX_ID_LEN);
            buf.writeUtf(zc.cls, MapTemplate.MAX_ID_LEN);
        }
        buf.writeVarInt(msg.zoneAllows.size());
        for (final ZoneAllow za : msg.zoneAllows) {
            buf.writeUtf(za.zone, MapTemplate.MAX_ID_LEN);
            buf.writeUtf(za.templateId, MapTemplate.MAX_ID_LEN);
        }
        buf.writeVarInt(msg.zoneWeights.size());
        for (final ZoneWeight zw : msg.zoneWeights) {
            buf.writeUtf(zw.zone, MapTemplate.MAX_ID_LEN);
            buf.writeUtf(zw.templateId, MapTemplate.MAX_ID_LEN);
            buf.writeDouble(zw.weight);
        }
        // 13.9: socket rules + banSameTemplate (wireBound to MAX_SOCKET_RULES).
        final List<SocketRuleInfo> boundedRules = wireBound(
                msg.socketRules == null ? List.of() : msg.socketRules, MAX_SOCKET_RULES);
        buf.writeVarInt(boundedRules.size());
        for (final SocketRuleInfo r : boundedRules) {
            buf.writeUtf(r.id == null ? "" : r.id, SocketRule.MAX_ID_LEN);
            buf.writeUtf(r.source == null ? "any" : r.source, SocketTagSelector.MAX_TEXT_LEN);
            buf.writeUtf(r.target == null ? "any" : r.target, SocketTagSelector.MAX_TEXT_LEN);
            buf.writeBoolean(r.deny);
            buf.writeBoolean(r.directed);
            final String sc = r.scope == null ? "map" : r.scope;
            buf.writeUtf(sc, 8);
            if ("local".equals(sc) || "gate".equals(sc)) {
                buf.writeUtf(r.fromZone == null ? "" : r.fromZone, MapTemplate.MAX_ID_LEN);
            }
            if ("gate".equals(sc)) {
                buf.writeUtf(r.toZone == null ? "" : r.toZone, MapTemplate.MAX_ID_LEN);
            }
        }
        buf.writeBoolean(msg.banSameTemplate);
    }

    public static S2COpenMapgenGenerationPacket decode(final FriendlyByteBuf buf) {
        final int tplCount = buf.readVarInt();
        if (tplCount < 0 || tplCount > TemplateLibrary.MAX_TEMPLATES) {
            throw new DecoderException("Mapgen generation template count out of range: " + tplCount);
        }
        final List<GenTemplate> templates = new ArrayList<>(tplCount);
        for (int i = 0; i < tplCount; i++) {
            final String id = buf.readUtf(MapTemplate.MAX_ID_LEN);
            final String zone = buf.readUtf(MapTemplate.MAX_ID_LEN);
            final String role = buf.readUtf(16);
            final double weight = buf.readDouble();
            final int quota = buf.readVarInt();
            final String variantGroup = buf.readUtf(MapTemplate.MAX_ID_LEN);
            final double mapOverride = buf.readDouble();
            final int sizeX = buf.readVarInt();
            final int sizeY = buf.readVarInt();
            final int sizeZ = buf.readVarInt();
            final int blockCount = buf.readVarInt();
            final String landmarkName = buf.readUtf(MapTemplate.MAX_ID_LEN);
            templates.add(new GenTemplate(id, zone, role, weight, quota, variantGroup, mapOverride,
                    sizeX, sizeY, sizeZ, blockCount, landmarkName));
        }
        final int mapCount = buf.readVarInt();
        if (mapCount < 0 || mapCount > MapgenSavedData.MAX_MAPS) {
            throw new DecoderException("Mapgen generation map count out of range: " + mapCount);
        }
        final List<String> mapIds = new ArrayList<>(mapCount);
        for (int i = 0; i < mapCount; i++) {
            mapIds.add(buf.readUtf(MapTemplate.MAX_ID_LEN));
        }
        final String activeMapId = buf.readUtf(MapTemplate.MAX_ID_LEN);
        final String mapId = buf.readUtf(MapTemplate.MAX_ID_LEN);
        final BudgetInfo budgets = new BudgetInfo(buf.readVarInt(), buf.readVarInt(), buf.readVarInt(),
                buf.readVarInt(), buf.readBoolean());
        final int zoneCount = buf.readVarInt();
        if (zoneCount < 0 || zoneCount > MapProject.MAX_ZONES) {
            throw new DecoderException("Mapgen generation zone count out of range: " + zoneCount);
        }
        final List<ZoneInfo> zones = new ArrayList<>(zoneCount);
        for (int i = 0; i < zoneCount; i++) {
            final String zone = buf.readUtf(MapTemplate.MAX_ID_LEN);
            final int boxCount = buf.readVarInt();
            final int whitelistCount = buf.readVarInt();
            final int weightCount = buf.readVarInt();
            final int rooms = buf.readInt();
            final int blocks = buf.readInt();
            final int placedNodes = buf.readVarInt();
            final int placedBlocks = buf.readVarInt();
            zones.add(new ZoneInfo(zone, boxCount, whitelistCount, weightCount, rooms, blocks, placedNodes, placedBlocks));
        }
        final int lmCount = buf.readVarInt();
        if (lmCount < 0 || lmCount > MapProject.MAX_LANDMARKS) {
            throw new DecoderException("Mapgen generation landmark count out of range: " + lmCount);
        }
        final List<LandmarkInfo> landmarks = new ArrayList<>(lmCount);
        for (int i = 0; i < lmCount; i++) {
            final String name = buf.readUtf(MapTemplate.MAX_ID_LEN);
            final String templateId = buf.readUtf(MapTemplate.MAX_ID_LEN);
            final int x = buf.readInt();
            final int y = buf.readInt();
            final int z = buf.readInt();
            final int rotDeg = buf.readVarInt();
            final String mirror = buf.readUtf(16);
            landmarks.add(new LandmarkInfo(name, templateId, x, y, z, rotDeg, mirror));
        }
        final int rqCount = buf.readVarInt();
        if (rqCount < 0 || rqCount > MAX_ROLE_QUOTAS) {
            throw new DecoderException("Mapgen generation role-quota count out of range: " + rqCount);
        }
        final List<RoleQuota> roleQuotas = new ArrayList<>(rqCount);
        for (int i = 0; i < rqCount; i++) {
            roleQuotas.add(new RoleQuota(buf.readUtf(16), buf.readVarInt()));
        }
        final int zrqCount = buf.readVarInt();
        if (zrqCount < 0 || zrqCount > MAX_ZONE_ROLE_QUOTAS) {
            throw new DecoderException("Mapgen generation zone-role-quota count out of range: " + zrqCount);
        }
        final List<ZoneRoleQuota> zoneRoleQuotas = new ArrayList<>(zrqCount);
        for (int i = 0; i < zrqCount; i++) {
            zoneRoleQuotas.add(new ZoneRoleQuota(buf.readUtf(MapTemplate.MAX_ID_LEN), buf.readUtf(16), buf.readVarInt()));
        }
        final int ztqCount = buf.readVarInt();
        if (ztqCount < 0 || ztqCount > MapProject.MAX_QUOTA_ENTRIES) {
            throw new DecoderException("Mapgen generation zone-template-quota count out of range: " + ztqCount);
        }
        final List<ZoneTemplateQuota> zoneTemplateQuotas = new ArrayList<>(ztqCount);
        for (int i = 0; i < ztqCount; i++) {
            zoneTemplateQuotas.add(new ZoneTemplateQuota(buf.readUtf(MapTemplate.MAX_ID_LEN),
                    buf.readUtf(MapTemplate.MAX_ID_LEN), buf.readVarInt()));
        }
        PlanInfo plan = null;
        if (buf.readBoolean()) {
            final long seed = buf.readLong();
            final int nodes = buf.readVarInt();
            final int landmarksN = buf.readVarInt();
            final int edges = buf.readVarInt();
            final int caps = buf.readVarInt();
            final int totalBlocks = buf.readVarInt();
            final boolean connected = buf.readBoolean();
            final boolean hasBbox = buf.readBoolean();
            final double minX = buf.readDouble();
            final double minY = buf.readDouble();
            final double minZ = buf.readDouble();
            final double maxX = buf.readDouble();
            final double maxY = buf.readDouble();
            final double maxZ = buf.readDouble();
            final String validationMessage = buf.readUtf(512);
            final boolean edgesEmpty = buf.readBoolean();
            plan = new PlanInfo(seed, nodes, landmarksN, edges, caps, totalBlocks, connected, hasBbox,
                    minX, minY, minZ, maxX, maxY, maxZ, validationMessage, edgesEmpty);
        }
        final int blocksPerTick = buf.readVarInt();
        final int pendingJobs = buf.readVarInt();
        final int warnCount = buf.readVarInt();
        if (warnCount < 0 || warnCount > MAX_WARNINGS) {
            throw new DecoderException("Mapgen generation warning count out of range: " + warnCount);
        }
        final List<Component> warnings = new ArrayList<>(warnCount);
        for (int i = 0; i < warnCount; i++) {
            warnings.add(buf.readComponent());
        }
        // 13.8 fields (appended after the 13.6 payload; bounds mirror fromServer's wireBound caps).
        final String layoutMode = buf.readUtf(16);
        final boolean banDeadEnds = buf.readBoolean();
        final int zcCount = buf.readVarInt();
        if (zcCount < 0 || zcCount > MapProject.MAX_ZONES) {
            throw new DecoderException("Mapgen generation zone-class count out of range: " + zcCount);
        }
        final List<ZoneClass> zoneClasses = new ArrayList<>(zcCount);
        for (int i = 0; i < zcCount; i++) {
            zoneClasses.add(new ZoneClass(buf.readUtf(MapTemplate.MAX_ID_LEN), buf.readUtf(MapTemplate.MAX_ID_LEN)));
        }
        final int zaCount = buf.readVarInt();
        if (zaCount < 0 || zaCount > MAX_ZONE_ALLOWS) {
            throw new DecoderException("Mapgen generation zone-allow count out of range: " + zaCount);
        }
        final List<ZoneAllow> zoneAllows = new ArrayList<>(zaCount);
        for (int i = 0; i < zaCount; i++) {
            zoneAllows.add(new ZoneAllow(buf.readUtf(MapTemplate.MAX_ID_LEN), buf.readUtf(MapTemplate.MAX_ID_LEN)));
        }
        final int zwCount = buf.readVarInt();
        if (zwCount < 0 || zwCount > MAX_ZONE_WEIGHTS) {
            throw new DecoderException("Mapgen generation zone-weight count out of range: " + zwCount);
        }
        final List<ZoneWeight> zoneWeights = new ArrayList<>(zwCount);
        for (int i = 0; i < zwCount; i++) {
            final String zone = buf.readUtf(MapTemplate.MAX_ID_LEN);
            final String tpl = buf.readUtf(MapTemplate.MAX_ID_LEN);
            final double w = buf.readDouble();
            if (!Double.isFinite(w)) {
                throw new DecoderException("Mapgen generation zone weight non-finite: " + w);
            }
            zoneWeights.add(new ZoneWeight(zone, tpl, w));
        }
        // 13.9: socket rules + banSameTemplate (strict decode).
        final int srCount = buf.readVarInt();
        if (srCount < 0 || srCount > MAX_SOCKET_RULES) {
            throw new DecoderException("Mapgen generation socket-rule count out of range: " + srCount);
        }
        final List<SocketRuleInfo> socketRules = new ArrayList<>(srCount);
        for (int i = 0; i < srCount; i++) {
            final String id = buf.readUtf(SocketRule.MAX_ID_LEN);
            final String rawSource = buf.readUtf(SocketTagSelector.MAX_TEXT_LEN);
            final String rawTarget = buf.readUtf(SocketTagSelector.MAX_TEXT_LEN);
            if (SocketTagSelector.parse(rawSource) == null) {
                throw new DecoderException("Invalid socket rule source selector: " + rawSource);
            }
            if (SocketTagSelector.parse(rawTarget) == null) {
                throw new DecoderException("Invalid socket rule target selector: " + rawTarget);
            }
            final boolean deny = buf.readBoolean();
            final boolean directed = buf.readBoolean();
            final String scope = buf.readUtf(8);
            final String fromZone;
            final String toZone;
            if ("map".equals(scope)) {
                fromZone = "";
                toZone = "";
            } else if ("local".equals(scope)) {
                fromZone = buf.readUtf(MapTemplate.MAX_ID_LEN);
                toZone = "";
                if (fromZone.isEmpty() || !SocketScope.local(fromZone).isValid()) {
                    throw new DecoderException("Invalid local socket rule scope zone: " + fromZone);
                }
            } else if ("gate".equals(scope)) {
                fromZone = buf.readUtf(MapTemplate.MAX_ID_LEN);
                toZone = buf.readUtf(MapTemplate.MAX_ID_LEN);
                if (fromZone.isEmpty() || toZone.isEmpty() || fromZone.equals(toZone)
                        || !SocketScope.gate(fromZone, toZone).isValid()) {
                    throw new DecoderException("Invalid gate socket rule scope: " + fromZone + " -> " + toZone);
                }
            } else {
                throw new DecoderException("Invalid socket rule scope: " + scope);
            }
            socketRules.add(new SocketRuleInfo(id, rawSource, rawTarget, deny, directed, scope, fromZone, toZone));
        }
        final boolean banSameTemplate = buf.readBoolean();
        return new S2COpenMapgenGenerationPacket(templates, mapIds, activeMapId, mapId, budgets, zones, landmarks,
                roleQuotas, zoneRoleQuotas, zoneTemplateQuotas, plan, blocksPerTick, pendingJobs, warnings,
                layoutMode, banDeadEnds, zoneClasses, zoneAllows, zoneWeights, socketRules, banSameTemplate);
    }

    public static void handle(final S2COpenMapgenGenerationPacket msg, final Supplier<NetworkEvent.Context> ctx) {
        final NetworkEvent.Context context = ctx.get();
        context.enqueueWork(() -> DistExecutor.unsafeRunWhenOn(Dist.CLIENT,
                () -> () -> com.physmod.structure.client.ClientMapgenGenerationOpener.open(msg)));
        context.setPacketHandled(true);
    }
}
