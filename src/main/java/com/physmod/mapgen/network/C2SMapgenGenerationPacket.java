package com.physmod.mapgen.network;

import com.physmod.config.PhysModServerConfig;
import com.physmod.mapgen.command.MapgenCommands;
import com.physmod.mapgen.data.MapgenSavedData;
import com.physmod.mapgen.data.TemplateLibrary;
import com.physmod.mapgen.model.LayoutMode;
import com.physmod.mapgen.model.MapPlan;
import com.physmod.mapgen.model.MapTemplate;
import com.physmod.mapgen.model.MapgenBudgets;
import com.physmod.mapgen.model.TemplateRole;
import com.physmod.util.EditorPermissions;
import io.netty.handler.codec.DecoderException;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraftforge.network.NetworkEvent;

import java.util.function.Supplier;

/**
 * C2S: detailed generation GUI actions (13.6 F6). EVERY action is re-validated server-side: Creative
 * gate ({@link EditorPermissions#canUseEditor}), per-action cooldown bucket, mapgen-enabled gate, map
 * existence, id/zone charset sanitization and numeric ranges mirroring the SERVER config spec. Budget
 * edits write PER-MAP persisted budgets (not global config); library weight/quota route through the
 * sanctioned {@link TemplateLibrary#setWeightQuota} mutator; variant groups through {@code saveTemplate}.
 *
 * <p>PLAN/REGEN/CLEAR invoke the SAME server logic as the commands via the shared
 * {@link MapgenCommands#runPlanForGui}/{@link MapgenCommands#runRegenForGui}/{@link MapgenCommands#runClearForGui}
 * entries (transfer/elevator finish passes untouched). GUI regen/clear validate the plan/to-clear hull
 * against spawn protection + world border first — a Creative GUI user cannot grief protected areas.
 * The client never supplies placement coordinates. Pacing (blocksPerTick) is NOT handled here: it goes
 * through the existing validated {@code C2SUpdateServerConfigPacket} → {@code ServerConfigEditor} path.
 *
 * <p>13.8 adds the no-commands control center: per-map layout mode / dead-end ban (persisted project
 * setters), landmark add/remove (server-resolved position, LANDMARK-role + hull validated via the shared
 * {@link MapgenCommands} GUI wrappers), map create/use/delete (same cores as the commands, incl. the
 * graveyard + tick-spread clear on delete) and zone whitelist/weight/class editors. Landmark placement
 * coordinates are NEVER supplied by the client.
 */
public record C2SMapgenGenerationPacket(int action, String mapId, String id, String zone, String role,
                                       String group, double weight, int n1, int n2, int n3, int n4, long seed) {

    public static final int ACTION_SET_BUDGETS = 0;
    public static final int ACTION_SET_ZONE_BUDGET = 1;
    /** {@code n4} = scope: 0 = library global, 1 = per-map global override, 2 = per-zone override. */
    public static final int ACTION_SET_WEIGHT = 2;
    public static final int ACTION_SET_QUOTA = 3;
    /** {@code zone} empty = global role quota; non-empty = per-zone role quota. {@code n1} = quota. */
    public static final int ACTION_SET_ROLE_QUOTA = 4;
    public static final int ACTION_SET_ZONE_QUOTA = 5;
    public static final int ACTION_SET_VARIANT_GROUP = 6;
    public static final int ACTION_PLAN = 7;
    public static final int ACTION_REGEN = 8;
    public static final int ACTION_CLEAR = 9;
    public static final int ACTION_USE_MAP = 10;
    public static final int ACTION_REFRESH = 11;
    // 13.8: no-commands control center (layout / dead-end ban / landmarks / map CRUD / zone rules).
    /** {@code id} = layout serial name (strict parse; unknown rejected). */
    public static final int ACTION_SET_LAYOUT = 12;
    /** {@code n1} = 0 (allow) / 1 (ban). */
    public static final int ACTION_SET_DEADEND_BAN = 13;
    /** {@code id} = template, {@code group} = landmark name (empty = template id), {@code role} = mirror, {@code n1} = rot degrees. */
    public static final int ACTION_LANDMARK_ADD = 14;
    /** {@code id} = landmark name (exact). */
    public static final int ACTION_LANDMARK_REMOVE = 15;
    /** {@code id} = new map id. */
    public static final int ACTION_MAP_CREATE = 16;
    /** {@code id} = existing map id to activate. */
    public static final int ACTION_MAP_USE = 17;
    /** {@code id} = map id to delete (never the active map; graveyard + tick-spread clear). */
    public static final int ACTION_MAP_DELETE = 18;
    /** {@code zone} + {@code id} (template or {@code *} = clear); {@code n1} = 1 removes a single entry. */
    public static final int ACTION_ZONE_ALLOW = 19;
    /** {@code zone} + {@code id} + {@code weight} (negative removes, 0 excludes). */
    public static final int ACTION_ZONE_WEIGHT = 20;
    /** {@code zone} + {@code id} = class label (empty removes). */
    public static final int ACTION_ZONE_CLASS = 21;

    /** Sentinel seed: resolve server-side (last plan seed, else fresh) exactly like the regen command. */
    public static final long SEED_FALLBACK = Long.MIN_VALUE;

    private static final long REFRESH_COOLDOWN_TICKS = 5L;
    private static final long ACTION_COOLDOWN_TICKS = 10L;
    private static final long HEAVY_COOLDOWN_TICKS = 20L;
    private static final int MAX_QUOTA = 1_000_000;
    private static final double MAX_WEIGHT = 1_000_000.0d;

    public static void encode(final C2SMapgenGenerationPacket msg, final FriendlyByteBuf buf) {
        buf.writeByte(msg.action);
        buf.writeUtf(msg.mapId == null ? "" : msg.mapId, MapTemplate.MAX_ID_LEN);
        buf.writeUtf(msg.id == null ? "" : msg.id, MapTemplate.MAX_ID_LEN);
        buf.writeUtf(msg.zone == null ? "" : msg.zone, MapTemplate.MAX_ID_LEN);
        buf.writeUtf(msg.role == null ? "" : msg.role, 16);
        buf.writeUtf(msg.group == null ? "" : msg.group, MapTemplate.MAX_ID_LEN);
        buf.writeDouble(msg.weight);
        buf.writeInt(msg.n1);
        buf.writeInt(msg.n2);
        buf.writeInt(msg.n3);
        buf.writeInt(msg.n4);
        buf.writeLong(msg.seed);
    }

    public static C2SMapgenGenerationPacket decode(final FriendlyByteBuf buf) {
        final int action = buf.readByte();
        if (action < ACTION_SET_BUDGETS || action > ACTION_ZONE_CLASS) {
            throw new DecoderException("Mapgen generation action out of range: " + action);
        }
        final String mapId = buf.readUtf(MapTemplate.MAX_ID_LEN);
        final String id = buf.readUtf(MapTemplate.MAX_ID_LEN);
        final String zone = buf.readUtf(MapTemplate.MAX_ID_LEN);
        final String role = buf.readUtf(16);
        final String group = buf.readUtf(MapTemplate.MAX_ID_LEN);
        final double weight = buf.readDouble();
        if (!Double.isFinite(weight)) {
            throw new DecoderException("Mapgen generation weight non-finite: " + weight);
        }
        final int n1 = readBoundedInt(buf);
        final int n2 = readBoundedInt(buf);
        final int n3 = readBoundedInt(buf);
        final int n4 = readBoundedInt(buf);
        final long seed = buf.readLong();
        return new C2SMapgenGenerationPacket(action, mapId, id, zone, role, group, weight, n1, n2, n3, n4, seed);
    }

    /** Coarse decode bound (per-action ranges are enforced in the handler); -1 allowed for unlimited. */
    private static int readBoundedInt(final FriendlyByteBuf buf) {
        final int v = buf.readInt();
        if (v < -1 || v > 4_000_000) {
            throw new DecoderException("Mapgen generation int out of range: " + v);
        }
        return v;
    }

    public static void handle(final C2SMapgenGenerationPacket msg, final Supplier<NetworkEvent.Context> ctx) {
        final NetworkEvent.Context context = ctx.get();
        context.enqueueWork(() -> {
            final ServerPlayer sender = context.getSender();
            if (!EditorPermissions.canUseEditor(sender)) {
                return;
            }
            final long cooldown = msg.action == ACTION_REFRESH ? REFRESH_COOLDOWN_TICKS
                    : (msg.action == ACTION_PLAN || msg.action == ACTION_REGEN || msg.action == ACTION_CLEAR
                    || msg.action == ACTION_MAP_DELETE)
                    ? HEAVY_COOLDOWN_TICKS : ACTION_COOLDOWN_TICKS;
            if (!MapgenNetwork.tryUse(sender, "gen" + msg.action, cooldown)) {
                sender.displayClientMessage(Component.translatable("command.frontmine.mapgen.library.cooldown"), true);
                return;
            }
            if (!PhysModServerConfig.isMapgenEnabled()) {
                sender.displayClientMessage(Component.translatable("command.frontmine.mapgen.disabled"), false);
                return;
            }
            final ServerLevel level = sender.serverLevel();
            final MapgenSavedData data = MapgenSavedData.get(level);
            String mapId = data.activeMapId();
            if (msg.mapId != null && !msg.mapId.isBlank()) {
                final String clean = MapgenSavedData.sanitizeMapId(msg.mapId);
                if (!data.hasMap(clean)) {
                    sender.displayClientMessage(Component.translatable("command.frontmine.mapgen.map.not_found",
                            msg.mapId, msg.mapId), false);
                    return;
                }
                mapId = clean;
            }
            switch (msg.action) {
                case ACTION_SET_BUDGETS -> handleSetBudgets(sender, data, mapId, msg);
                case ACTION_SET_ZONE_BUDGET -> handleSetZoneBudget(sender, data, mapId, msg);
                case ACTION_SET_WEIGHT -> handleSetWeight(sender, level, data, mapId, msg);
                case ACTION_SET_QUOTA -> handleSetQuota(sender, level, msg);
                case ACTION_SET_ROLE_QUOTA -> handleSetRoleQuota(sender, data, mapId, msg);
                case ACTION_SET_ZONE_QUOTA -> handleSetZoneQuota(sender, data, mapId, msg);
                case ACTION_SET_VARIANT_GROUP -> handleSetVariantGroup(sender, level, msg);
                case ACTION_PLAN -> {
                    MapgenCommands.runPlanForGui(sender, resolveSeed(level, data, mapId, msg.seed), mapId);
                    MapgenNetwork.sendGeneration(sender);
                }
                case ACTION_REGEN -> {
                    final long s = resolveSeed(level, data, mapId, msg.seed);
                    MapgenCommands.runRegenForGui(sender, s == SEED_FALLBACK ? null : s, mapId);
                    MapgenNetwork.sendGeneration(sender);
                }
                case ACTION_CLEAR -> {
                    MapgenCommands.runClearForGui(sender, mapId);
                    MapgenNetwork.sendGeneration(sender);
                }
                case ACTION_USE_MAP -> {
                    data.setActiveMap(mapId);
                    sender.displayClientMessage(Component.translatable("command.frontmine.mapgen.map.used", mapId), false);
                    MapgenNetwork.sendGeneration(sender);
                }
                case ACTION_REFRESH -> MapgenNetwork.sendGeneration(sender);
                case ACTION_SET_LAYOUT -> handleSetLayout(sender, data, mapId, msg);
                case ACTION_SET_DEADEND_BAN -> handleSetDeadEndBan(sender, data, mapId, msg);
                case ACTION_LANDMARK_ADD -> {
                    MapgenCommands.runLandmarkAddForGui(sender, mapId, msg.id, msg.group, msg.n1, msg.role);
                    MapgenNetwork.sendGeneration(sender);
                }
                case ACTION_LANDMARK_REMOVE -> {
                    MapgenCommands.runLandmarkRemoveForGui(sender, mapId, msg.id);
                    MapgenNetwork.sendGeneration(sender);
                }
                case ACTION_MAP_CREATE -> {
                    MapgenCommands.runMapCreateForGui(sender, msg.id);
                    MapgenNetwork.sendGeneration(sender);
                }
                case ACTION_MAP_USE -> {
                    MapgenCommands.runMapUseForGui(sender, msg.id);
                    MapgenNetwork.sendGeneration(sender);
                }
                case ACTION_MAP_DELETE -> {
                    MapgenCommands.runMapDeleteForGui(sender, msg.id);
                    MapgenNetwork.sendGeneration(sender);
                }
                case ACTION_ZONE_ALLOW -> handleZoneAllow(sender, data, mapId, msg);
                case ACTION_ZONE_WEIGHT -> handleZoneWeight(sender, data, mapId, msg);
                case ACTION_ZONE_CLASS -> handleZoneClass(sender, data, mapId, msg);
                default -> {
                }
            }
        });
        context.setPacketHandled(true);
    }

    /** Resolves the GUI seed with the SAME fallback as the regen command (explicit → last plan → fresh). */
    private static long resolveSeed(final ServerLevel level, final MapgenSavedData data, final String mapId, final long seed) {
        if (seed != SEED_FALLBACK) {
            return seed;
        }
        final MapPlan last = data.lastPlan(mapId);
        return last != null ? last.seed : level.getRandom().nextLong();
    }

    private static void handleSetBudgets(final ServerPlayer sender, final MapgenSavedData data, final String mapId,
                                         final C2SMapgenGenerationPacket msg) {
        // Ranges mirror the SERVER config spec ([mapgen] maxRooms/maxBlocks/maxRadius/loopEdges).
        if (msg.n1 < 1 || msg.n1 > 4096 || msg.n2 < 1000 || msg.n2 > 4_000_000
                || msg.n3 < 16 || msg.n3 > 4096 || msg.n4 < 0 || msg.n4 > 64) {
            sender.displayClientMessage(Component.translatable("command.frontmine.mapgen.gen.bad_budget"), false);
            return;
        }
        final MapgenBudgets b = data.budgets(mapId).copy();
        b.maxRooms = msg.n1;
        b.maxBlocks = msg.n2;
        b.maxRadius = msg.n3;
        b.loopEdges = msg.n4;
        data.setBudgets(mapId, b);
        sender.displayClientMessage(Component.translatable("command.frontmine.mapgen.gen.budgets_set",
                msg.n1, msg.n2, msg.n3, msg.n4), false);
        MapgenNetwork.sendGeneration(sender);
    }

    private static void handleSetZoneBudget(final ServerPlayer sender, final MapgenSavedData data, final String mapId,
                                            final C2SMapgenGenerationPacket msg) {
        final String zone = MapTemplate.sanitizeId(msg.zone);
        if (zone.isEmpty() || msg.n1 < -1 || msg.n1 > 4096 || msg.n2 < -1 || msg.n2 > 4_000_000) {
            sender.displayClientMessage(Component.translatable("command.frontmine.mapgen.zone.bad_zone", msg.zone), false);
            return;
        }
        if (!data.setZoneBudget(mapId, zone, msg.n1, msg.n2)) {
            sender.displayClientMessage(Component.translatable("command.frontmine.mapgen.zone.bad_zone", msg.zone), false);
            return;
        }
        sender.displayClientMessage(Component.translatable("command.frontmine.mapgen.zone.budget_set",
                zone, msg.n1, msg.n2), false);
        MapgenNetwork.sendGeneration(sender);
    }

    private static void handleSetWeight(final ServerPlayer sender, final ServerLevel level, final MapgenSavedData data,
                                        final String mapId, final C2SMapgenGenerationPacket msg) {
        final String id = MapTemplate.sanitizeId(msg.id);
        if (id.isEmpty() || msg.weight > MAX_WEIGHT) {
            sender.displayClientMessage(Component.translatable("command.frontmine.mapgen.bad_id"), false);
            return;
        }
        final int scope = msg.n4;
        if (scope == 0) {
            // Library global weight (keep quota) via the sanctioned mutator.
            final TemplateLibrary lib = TemplateLibrary.get(level.getServer());
            final MapTemplate tpl = lib.loadTemplate(id);
            if (tpl == null) {
                sender.displayClientMessage(Component.translatable("command.frontmine.mapgen.template.not_found", id), false);
                return;
            }
            final double w = Math.max(0.0, Math.min(MAX_WEIGHT, msg.weight));
            if (!lib.setWeightQuota(id, w, tpl.quota())) {
                sender.displayClientMessage(Component.translatable("command.frontmine.mapgen.capture_failed", id), false);
                return;
            }
            sender.displayClientMessage(Component.translatable("command.frontmine.mapgen.template.weight_set", id, w), false);
        } else if (scope == 1) {
            if (!data.setGlobalWeight(mapId, id, msg.weight)) {
                sender.displayClientMessage(Component.translatable("command.frontmine.mapgen.bad_id"), false);
                return;
            }
            sender.displayClientMessage(Component.translatable("command.frontmine.mapgen.weight_set", id, mapId, msg.weight), false);
        } else if (scope == 2) {
            final String zone = MapTemplate.sanitizeId(msg.zone);
            if (zone.isEmpty() || !data.setZoneWeight(mapId, zone, id, msg.weight)) {
                sender.displayClientMessage(Component.translatable("command.frontmine.mapgen.zone.bad_zone", msg.zone), false);
                return;
            }
            sender.displayClientMessage(Component.translatable("command.frontmine.mapgen.zone.weight_set", zone, id, msg.weight), false);
        } else {
            return;
        }
        MapgenNetwork.sendGeneration(sender);
    }

    private static void handleSetQuota(final ServerPlayer sender, final ServerLevel level, final C2SMapgenGenerationPacket msg) {
        final String id = MapTemplate.sanitizeId(msg.id);
        if (id.isEmpty() || msg.n1 < 0 || msg.n1 > MAX_QUOTA) {
            sender.displayClientMessage(Component.translatable("command.frontmine.mapgen.bad_id"), false);
            return;
        }
        final TemplateLibrary lib = TemplateLibrary.get(level.getServer());
        final MapTemplate tpl = lib.loadTemplate(id);
        if (tpl == null) {
            sender.displayClientMessage(Component.translatable("command.frontmine.mapgen.template.not_found", id), false);
            return;
        }
        if (!lib.setWeightQuota(id, tpl.weight(), msg.n1)) {
            sender.displayClientMessage(Component.translatable("command.frontmine.mapgen.capture_failed", id), false);
            return;
        }
        sender.displayClientMessage(Component.translatable("command.frontmine.mapgen.template.quota_set", id, msg.n1), false);
        MapgenNetwork.sendGeneration(sender);
    }

    private static void handleSetRoleQuota(final ServerPlayer sender, final MapgenSavedData data, final String mapId,
                                           final C2SMapgenGenerationPacket msg) {
        final TemplateRole role = parseRole(msg.role);
        if (role == null || msg.n1 < 0 || msg.n1 > MAX_QUOTA) {
            sender.displayClientMessage(Component.translatable("command.frontmine.mapgen.bad_role", msg.role), false);
            return;
        }
        final String zone = MapTemplate.sanitizeId(msg.zone);
        if (zone.isEmpty()) {
            data.setRoleQuota(mapId, role, msg.n1);
            sender.displayClientMessage(Component.translatable("command.frontmine.mapgen.quota_set",
                    role.serialName(), mapId, msg.n1), false);
        } else {
            if (!data.setZoneRoleQuota(mapId, zone, role, msg.n1)) {
                sender.displayClientMessage(Component.translatable("command.frontmine.mapgen.zone.bad_zone", msg.zone), false);
                return;
            }
            sender.displayClientMessage(Component.translatable("command.frontmine.mapgen.zone_role_quota_set",
                    zone, role.serialName(), mapId, msg.n1), false);
        }
        MapgenNetwork.sendGeneration(sender);
    }

    private static void handleSetZoneQuota(final ServerPlayer sender, final MapgenSavedData data, final String mapId,
                                           final C2SMapgenGenerationPacket msg) {
        final String zone = MapTemplate.sanitizeId(msg.zone);
        final String id = MapTemplate.sanitizeId(msg.id);
        if (zone.isEmpty() || id.isEmpty() || msg.n1 < 0 || msg.n1 > MAX_QUOTA
                || !data.setZoneTemplateQuota(mapId, zone, id, msg.n1)) {
            sender.displayClientMessage(Component.translatable("command.frontmine.mapgen.zone.bad_zone",
                    zone.isEmpty() ? msg.zone : zone), false);
            return;
        }
        sender.displayClientMessage(Component.translatable("command.frontmine.mapgen.zone_quota_set",
                zone, id, mapId, msg.n1), false);
        MapgenNetwork.sendGeneration(sender);
    }

    private static void handleSetVariantGroup(final ServerPlayer sender, final ServerLevel level, final C2SMapgenGenerationPacket msg) {
        final String id = MapTemplate.sanitizeId(msg.id);
        final String group = "-".equals(msg.group) ? "" : MapTemplate.sanitizeId(msg.group);
        final TemplateLibrary lib = TemplateLibrary.get(level.getServer());
        final MapTemplate tpl = lib.loadTemplate(id);
        if (tpl == null) {
            sender.displayClientMessage(Component.translatable("command.frontmine.mapgen.template.not_found", id), false);
            return;
        }
        tpl.variantGroup(group);
        if (!lib.saveTemplate(tpl)) {
            sender.displayClientMessage(Component.translatable("command.frontmine.mapgen.capture_failed", id), false);
            return;
        }
        if (group.isEmpty()) {
            sender.displayClientMessage(Component.translatable("command.frontmine.mapgen.variant_cleared", id), false);
        } else {
            sender.displayClientMessage(Component.translatable("command.frontmine.mapgen.variant_set",
                    id, group, MapgenSavedData.get(level).activeMapId()), false);
        }
        MapgenNetwork.sendGeneration(sender);
    }

    // ------------------------------------------------------------------
    // 13.8: layout / dead-end ban / zone rules (per-map persisted, server-authoritative)
    // ------------------------------------------------------------------

    private static void handleSetLayout(final ServerPlayer sender, final MapgenSavedData data, final String mapId,
                                        final C2SMapgenGenerationPacket msg) {
        final LayoutMode mode = LayoutMode.parseOrNull(msg.id);
        final com.physmod.mapgen.data.MapProject p = data.project(mapId);
        if (mode == null || p == null) {
            sender.displayClientMessage(Component.translatable("command.frontmine.mapgen.gen.bad_layout", msg.id), false);
            return;
        }
        p.setLayoutMode(mode);
        data.setDirty();
        sender.displayClientMessage(Component.translatable("command.frontmine.mapgen.gen.layout_set",
                mapId, mode.serialName()), false);
        MapgenNetwork.sendGeneration(sender);
    }

    private static void handleSetDeadEndBan(final ServerPlayer sender, final MapgenSavedData data, final String mapId,
                                            final C2SMapgenGenerationPacket msg) {
        final com.physmod.mapgen.data.MapProject p = data.project(mapId);
        if (p == null || (msg.n1 != 0 && msg.n1 != 1)) {
            sender.displayClientMessage(Component.translatable("command.frontmine.mapgen.gen.bad_deadend"), false);
            return;
        }
        p.setBanDeadEnds(msg.n1 == 1);
        data.setDirty();
        sender.displayClientMessage(Component.translatable(msg.n1 == 1
                ? "command.frontmine.mapgen.gen.deadend_banned" : "command.frontmine.mapgen.gen.deadend_allowed", mapId), false);
        MapgenNetwork.sendGeneration(sender);
    }

    private static void handleZoneAllow(final ServerPlayer sender, final MapgenSavedData data, final String mapId,
                                        final C2SMapgenGenerationPacket msg) {
        final String zone = MapTemplate.sanitizeId(msg.zone);
        if (zone.isEmpty()) {
            sender.displayClientMessage(Component.translatable("command.frontmine.mapgen.zone.bad_zone", msg.zone), false);
            return;
        }
        if ("*".equals(msg.id)) {
            if (!data.allowZoneTemplate(mapId, zone, "*")) {
                sender.displayClientMessage(Component.translatable("command.frontmine.mapgen.zone.bad_zone", msg.zone), false);
                return;
            }
            sender.displayClientMessage(Component.translatable("command.frontmine.mapgen.zone.allow_cleared", zone), false);
        } else {
            final String id = MapTemplate.sanitizeId(msg.id);
            if (id.isEmpty()) {
                sender.displayClientMessage(Component.translatable("command.frontmine.mapgen.bad_id"), false);
                return;
            }
            if (msg.n1 == 1) {
                if (!MapgenCommands.runZoneAllowRemoveForGui(sender, mapId, zone, id)) {
                    sender.displayClientMessage(Component.translatable("command.frontmine.mapgen.zone.bad_zone", zone), false);
                    return;
                }
                sender.displayClientMessage(Component.translatable("command.frontmine.mapgen.zone.allow_removed", id, zone), false);
            } else {
                if (!data.allowZoneTemplate(mapId, zone, id)) {
                    sender.displayClientMessage(Component.translatable("command.frontmine.mapgen.zone.bad_zone", zone), false);
                    return;
                }
                sender.displayClientMessage(Component.translatable("command.frontmine.mapgen.zone.allow_set", id, zone), false);
            }
        }
        MapgenNetwork.sendGeneration(sender);
    }

    private static void handleZoneWeight(final ServerPlayer sender, final MapgenSavedData data, final String mapId,
                                         final C2SMapgenGenerationPacket msg) {
        final String zone = MapTemplate.sanitizeId(msg.zone);
        final String id = MapTemplate.sanitizeId(msg.id);
        if (zone.isEmpty() || id.isEmpty() || msg.weight > MAX_WEIGHT) {
            sender.displayClientMessage(Component.translatable("command.frontmine.mapgen.zone.bad_zone",
                    zone.isEmpty() ? msg.zone : zone), false);
            return;
        }
        if (!data.setZoneWeight(mapId, zone, id, msg.weight)) {
            sender.displayClientMessage(Component.translatable("command.frontmine.mapgen.zone.bad_zone", zone), false);
            return;
        }
        sender.displayClientMessage(Component.translatable("command.frontmine.mapgen.zone.weight_set", zone, id, msg.weight), false);
        MapgenNetwork.sendGeneration(sender);
    }

    private static void handleZoneClass(final ServerPlayer sender, final MapgenSavedData data, final String mapId,
                                        final C2SMapgenGenerationPacket msg) {
        final String zone = MapTemplate.sanitizeId(msg.zone);
        final String cls = MapTemplate.sanitizeId(msg.id);
        final com.physmod.mapgen.data.MapProject p = data.project(mapId);
        if (zone.isEmpty() || p == null || !p.setZoneClass(zone, cls)) {
            sender.displayClientMessage(Component.translatable("command.frontmine.mapgen.zone.bad_zone",
                    zone.isEmpty() ? msg.zone : zone), false);
            return;
        }
        data.setDirty();
        sender.displayClientMessage(Component.translatable(cls.isEmpty()
                ? "command.frontmine.mapgen.zone.class_cleared" : "command.frontmine.mapgen.zone.class_set",
                zone, cls), false);
        MapgenNetwork.sendGeneration(sender);
    }

    @org.jetbrains.annotations.Nullable
    private static TemplateRole parseRole(final String raw) {
        final TemplateRole role = TemplateRole.byName(raw);
        if (role == TemplateRole.UNKNOWN && !"unknown".equalsIgnoreCase(raw)) {
            return null;
        }
        return role;
    }
}
