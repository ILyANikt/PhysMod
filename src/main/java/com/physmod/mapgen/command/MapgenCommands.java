package com.physmod.mapgen.command;

import com.mojang.brigadier.arguments.DoubleArgumentType;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.LongArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.suggestion.SuggestionProvider;
import com.physmod.config.PhysModServerConfig;
import com.physmod.mapgen.AnchorLandmarks;
import com.physmod.mapgen.MapgenCapture;
import com.physmod.mapgen.data.MapProject;
import com.physmod.mapgen.data.MapgenSavedData;
import com.physmod.mapgen.data.TemplateLibrary;
import com.physmod.mapgen.gen.MapPlanner;
import com.physmod.mapgen.model.LandmarkRecord;
import com.physmod.mapgen.model.LayoutMode;
import com.physmod.mapgen.model.MapPlan;
import com.physmod.mapgen.model.MapTemplate;
import com.physmod.mapgen.model.MapgenBudgets;
import com.physmod.mapgen.model.PlacedNode;
import com.physmod.mapgen.model.TemplateConnector;
import com.physmod.mapgen.model.TemplateRole;
import com.physmod.mapgen.network.MapgenNetwork;
import com.physmod.mapgen.place.TemplatePlacer;
import com.physmod.structure.StructureAnchorBlockEntity;
import com.physmod.util.EditorPermissions;
import net.minecraft.ChatFormatting;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.arguments.coordinates.BlockPosArgument;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.block.Mirror;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.phys.AABB;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.BiFunction;

/**
 * Mapgen command tree (mapgen 13.2/13.3 + multi-map projects), attached to {@code /frontmine}
 * ({@code /fm}), OP level 2:
 * <pre>
 *   /fm mapgen capture &lt;id&gt; &lt;pos1&gt; &lt;pos2&gt; [zone] [role]
 *   /fm mapgen capture &lt;id&gt; anchor &lt;anchorPos&gt; [zone] [role]   (multi-box, delegates to captureanchor)
 *   /fm mapgen captureanchor &lt;anchorPos&gt; &lt;id&gt; [zone] [role]
 *   /fm mapgen library
 *   /fm mapgen template list|info &lt;id&gt;|remove &lt;id&gt;
 *   /fm mapgen place &lt;id&gt; &lt;pos&gt; [rot] [mirror]
 *   /fm mapgen create &lt;mapId&gt; | use &lt;mapId&gt; | maps | delete &lt;mapId&gt;
 *   /fm mapgen plan &lt;seed&gt; [rooms=&lt;n&gt; blocks=&lt;n&gt; radius=&lt;n&gt; loops=&lt;n&gt; map=&lt;id&gt; layout=&lt;mode&gt; deadend=&lt;ban|allow&gt;]
 *   /fm mapgen regen [seed] [same named opts]
 *   /fm mapgen clear [map &lt;mapId&gt;]
 *   /fm mapgen list | info | preview   (each accepts [map &lt;mapId&gt;])
 *   /fm mapgen landmark add &lt;name&gt; &lt;templateId&gt; &lt;pos&gt; [rot] [mirror]
 *   /fm mapgen landmark addanchor &lt;anchorPos&gt; [name]
 *   /fm mapgen landmark remove &lt;name&gt; [map &lt;mapId&gt;] | list [map &lt;mapId&gt;]
 *   /fm mapgen zone add &lt;zone&gt; &lt;pos1&gt; &lt;pos2&gt; [map=&lt;id&gt;]
 *   /fm mapgen zone remove &lt;zone&gt; [index] [map=&lt;id&gt;]   (no index = whole zone)
 *   /fm mapgen zone list [map=&lt;id&gt;]
 *   /fm mapgen zone allow &lt;zone&gt; &lt;templateId|*&gt; [weight=&lt;w&gt;] [map=&lt;id&gt;]
 *   /fm mapgen zone budget &lt;zone&gt; rooms=&lt;n&gt; blocks=&lt;n&gt; [map=&lt;id&gt;]   (-1 = unlimited)
 *   /fm mapgen elevator list | bind &lt;pos&gt; | unbind &lt;pos&gt;   (each accepts [map &lt;mapId&gt;], B4 batch-2)
 *   /fm mapgen bind list [map &lt;mapId&gt;] | open &lt;templateId&gt;   (13.5 PART L1 module binding)
 * </pre>
 * {@code landmark remove} tab-completes EXISTING landmark names of the ACTIVE map only (the trailing
 * {@code map <mapId>} override parses after the name, so it cannot scope suggestions — L-3) with
 * template/position tooltips.
 * All handlers are server-side; capture/placement gate on {@code [mapgen] enabled}.
 * {@code captureanchor} (and {@code capture <id> anchor <anchorPos>}, which delegates to the same
 * handler) captures from the anchor's OWN multi-box bounds (hull + void mask, see
 * {@link MapgenCapture#captureAnchor}); {@code library} opens the Creative-gated GUI via S2C opener.
 *
 * <p><b>Multi-map:</b> plan/regen/clear/list/info/preview and landmark registration operate on the
 * ACTIVE map ({@code /fm mapgen use}); a trailing {@code map <mapId>} overrides it per invocation.
 * The template library stays GLOBAL (captures are not map-scoped). Each map's placed-node registry
 * is independent — regen/clear of map A only removes map A's GENERATED nodes. M-5 (v0.1.49 audit):
 * landmark protection is the UNION across all maps (a clear never erases any map's landmark hull),
 * and the planner rejects new placements intersecting another map's placed-node hulls — maps must be
 * spatially disjoint (overlapping growth is refused rather than silently interleaved).
 */
public final class MapgenCommands {

    /**
     * Tab-complete dropdown of EXISTING landmark names for {@code landmark remove <name>}.
     *
     * <p>L-3 (v0.1.49 audit): suggestions are ACTIVE-MAP ONLY. The optional {@code map <mapId>}
     * override is parsed AFTER {@code name} in the tree, so it is never present in the suggestion
     * context — Brigadier computes name suggestions before the trailing map argument exists. The
     * override lookup below is kept as a defensive no-op (it always falls back to the active map);
     * to remove a landmark of another map, type its name explicitly together with {@code map <mapId>}.
     * Prefix-filtered (case-insensitive); each suggestion carries a template-id + position tooltip.
     * Runs under the same OP2 {@code requires} gate as the rest of the tree; never throws on a
     * partial/invalid parse.
     */
    private static final SuggestionProvider<CommandSourceStack> LANDMARK_NAME_SUGGESTIONS = (ctx, builder) -> {
        final MapgenSavedData data = MapgenSavedData.get(ctx.getSource().getLevel());
        String mapId = data.activeMapId();
        try {
            final String override = MapgenSavedData.sanitizeMapId(ctx.getArgument("mapId", String.class));
            if (data.hasMap(override)) {
                mapId = override;
            }
        } catch (final IllegalArgumentException ignored) {
            // optional mapId argument not present in this parse context
        }
        final String prefix = builder.getRemaining().toLowerCase(Locale.ROOT);
        for (final LandmarkRecord rec : data.landmarks(mapId)) {
            if (rec.name().toLowerCase(Locale.ROOT).startsWith(prefix)) {
                final BlockPos p = rec.pos();
                builder.suggest(rec.name(), Component.literal(
                        rec.templateId() + " @ (" + p.getX() + ", " + p.getY() + ", " + p.getZ() + ")"));
            }
        }
        return builder.buildFuture();
    };

    private MapgenCommands() {
    }

    // ------------------------------------------------------------------
    // Suggestions + map-flag parsing (13.6 F7)
    // ------------------------------------------------------------------

    /** Tab-complete library template ids (prefix-filtered). */
    private static final SuggestionProvider<CommandSourceStack> TEMPLATE_ID_SUGGEST = (ctx, builder) -> {
        final TemplateLibrary lib = TemplateLibrary.get(ctx.getSource().getServer());
        final String prefix = builder.getRemaining().toLowerCase(Locale.ROOT);
        for (final String id : lib.ids()) {
            if (id.toLowerCase(Locale.ROOT).startsWith(prefix)) {
                builder.suggest(id);
            }
        }
        return builder.buildFuture();
    };

    /** Tab-complete template role serial names (cycle order + unknown). */
    private static final SuggestionProvider<CommandSourceStack> ROLE_SUGGEST = (ctx, builder) -> {
        final String prefix = builder.getRemaining().toLowerCase(Locale.ROOT);
        for (final TemplateRole role : TemplateRole.CYCLE) {
            if (role.serialName().startsWith(prefix)) {
                builder.suggest(role.serialName());
            }
        }
        if ("unknown".startsWith(prefix)) {
            builder.suggest("unknown");
        }
        return builder.buildFuture();
    };

    /** Tab-complete coordinate zone ids of the ACTIVE map (prefix-filtered). */
    private static final SuggestionProvider<CommandSourceStack> ZONE_NAME_SUGGEST = (ctx, builder) -> {
        final MapgenSavedData data = MapgenSavedData.get(ctx.getSource().getLevel());
        final String prefix = builder.getRemaining().toLowerCase(Locale.ROOT);
        for (final String zone : data.activeProject().zones()) {
            if (zone.toLowerCase(Locale.ROOT).startsWith(prefix)) {
                builder.suggest(zone);
            }
        }
        return builder.buildFuture();
    };

    /** Suggests the trailing {@code map=} flag against the last token. */
    private static final SuggestionProvider<CommandSourceStack> MAP_FLAG_SUGGEST = (ctx, builder) -> {
        final String rem = builder.getRemaining();
        final int sp = Math.max(rem.lastIndexOf(' '), rem.lastIndexOf('\t'));
        final String last = (sp >= 0 ? rem.substring(sp + 1) : rem).toLowerCase(Locale.ROOT);
        if ("map=".startsWith(last)) {
            builder.suggest("map=");
        }
        return builder.buildFuture();
    };

    /**
     * Parses an optional trailing {@code map=<id>} flag. Returns {@code ""} when absent (active map),
     * the id when present, or {@code null} on malformed input (usage message already sent).
     */
    @Nullable
    private static String parseMapFlag(final CommandSourceStack source, @Nullable final String greedy) {
        if (greedy == null || greedy.isBlank()) {
            return "";
        }
        for (final String tok : greedy.trim().split("\\s+")) {
            if (tok.isEmpty()) {
                continue;
            }
            final int eq = tok.indexOf('=');
            if (eq <= 0 || eq == tok.length() - 1 || !"map".equals(tok.substring(0, eq).toLowerCase(Locale.ROOT))) {
                source.sendFailure(Component.translatable("command.frontmine.mapgen.mapflag_usage"));
                return null;
            }
            return tok.substring(eq + 1);
        }
        return "";
    }

    public static LiteralArgumentBuilder<CommandSourceStack> build() {
        return Commands.literal("mapgen")
                .requires(EditorPermissions::canRunEditorCommand)
                .then(Commands.literal("capture")
                        .then(Commands.argument("id", StringArgumentType.word())
                                .then(Commands.argument("pos1", BlockPosArgument.blockPos())
                                        .then(Commands.argument("pos2", BlockPosArgument.blockPos())
                                                .executes(ctx -> executeCapture(ctx, null, null))
                                                .then(Commands.argument("zone", StringArgumentType.word())
                                                        .executes(ctx -> executeCapture(ctx,
                                                                StringArgumentType.getString(ctx, "zone"), null))
                                                        .then(Commands.argument("role", StringArgumentType.word())
                                                                .executes(ctx -> executeCapture(ctx,
                                                                        StringArgumentType.getString(ctx, "zone"),
                                                                        StringArgumentType.getString(ctx, "role")))))))
                                // Anchor mode: multi-box capture from the anchor's own bounds —
                                // same handler/pipeline as /fm mapgen captureanchor.
                                .then(Commands.literal("anchor")
                                        .then(Commands.argument("anchorPos", BlockPosArgument.blockPos())
                                                .executes(ctx -> executeCaptureAnchor(ctx, null, null))
                                                .then(Commands.argument("zone", StringArgumentType.word())
                                                        .executes(ctx -> executeCaptureAnchor(ctx,
                                                                StringArgumentType.getString(ctx, "zone"), null))
                                                        .then(Commands.argument("role", StringArgumentType.word())
                                                                .executes(ctx -> executeCaptureAnchor(ctx,
                                                                        StringArgumentType.getString(ctx, "zone"),
                                                                        StringArgumentType.getString(ctx, "role")))))))))
                .then(Commands.literal("captureanchor")
                        .then(Commands.argument("anchorPos", BlockPosArgument.blockPos())
                                .then(Commands.argument("id", StringArgumentType.word())
                                        .executes(ctx -> executeCaptureAnchor(ctx, null, null))
                                        .then(Commands.argument("zone", StringArgumentType.word())
                                                .executes(ctx -> executeCaptureAnchor(ctx,
                                                        StringArgumentType.getString(ctx, "zone"), null))
                                                .then(Commands.argument("role", StringArgumentType.word())
                                                        .executes(ctx -> executeCaptureAnchor(ctx,
                                                                StringArgumentType.getString(ctx, "zone"),
                                                                StringArgumentType.getString(ctx, "role"))))))))
                .then(Commands.literal("library").executes(MapgenCommands::executeLibrary))
                .then(Commands.literal("template")
                        .then(Commands.literal("list").executes(MapgenCommands::executeTemplateList))
                        .then(Commands.literal("info")
                                .then(Commands.argument("id", StringArgumentType.word())
                                        .executes(ctx -> executeTemplateInfo(ctx, StringArgumentType.getString(ctx, "id")))))
                        .then(Commands.literal("remove")
                                .then(Commands.argument("id", StringArgumentType.word())
                                        .executes(ctx -> executeTemplateRemove(ctx, StringArgumentType.getString(ctx, "id")))))
                        // 13.6 F2: library global weight/quota (wires the existing setWeightQuota).
                        .then(Commands.literal("weight")
                                .then(Commands.argument("id", StringArgumentType.word())
                                        .suggests(TEMPLATE_ID_SUGGEST)
                                        .then(Commands.argument("w", DoubleArgumentType.doubleArg(0))
                                                .executes(ctx -> executeTemplateWeight(ctx,
                                                        DoubleArgumentType.getDouble(ctx, "w"))))))
                        .then(Commands.literal("quota")
                                .then(Commands.argument("id", StringArgumentType.word())
                                        .suggests(TEMPLATE_ID_SUGGEST)
                                        .then(Commands.argument("n", IntegerArgumentType.integer(0))
                                                .executes(ctx -> executeTemplateQuota(ctx,
                                                        IntegerArgumentType.getInteger(ctx, "n")))))))
                .then(Commands.literal("place")
                        .then(Commands.argument("id", StringArgumentType.word())
                                .then(Commands.argument("pos", BlockPosArgument.blockPos())
                                        .executes(ctx -> executePlace(ctx, 0, "none"))
                                        .then(Commands.argument("rot", IntegerArgumentType.integer(0, 270))
                                                .executes(ctx -> executePlace(ctx, IntegerArgumentType.getInteger(ctx, "rot"), "none"))
                                                .then(Commands.argument("mirror", StringArgumentType.word())
                                                        .executes(ctx -> executePlace(ctx,
                                                                IntegerArgumentType.getInteger(ctx, "rot"),
                                                                StringArgumentType.getString(ctx, "mirror"))))))))
                // Multi-map ("location") management.
                .then(Commands.literal("create")
                        .then(Commands.argument("mapId", StringArgumentType.word())
                                .executes(ctx -> executeMapCreate(ctx, StringArgumentType.getString(ctx, "mapId")))))
                .then(Commands.literal("use")
                        .then(Commands.argument("mapId", StringArgumentType.word())
                                .executes(ctx -> executeMapUse(ctx, StringArgumentType.getString(ctx, "mapId")))))
                .then(Commands.literal("maps").executes(MapgenCommands::executeMaps))
                .then(Commands.literal("delete")
                        .then(Commands.argument("mapId", StringArgumentType.word())
                                .executes(ctx -> executeMapDelete(ctx, StringArgumentType.getString(ctx, "mapId")))))
                .then(Commands.literal("plan")
                        .then(Commands.argument("seed", LongArgumentType.longArg())
                                .executes(ctx -> executePlan(ctx, LongArgumentType.getLong(ctx, "seed"), -1, -1, -1, -1, null))
                                .then(Commands.argument("opts", StringArgumentType.greedyString())
                                        .suggests(FLAG_SUGGEST)
                                        .executes(ctx -> executePlanOpts(ctx, LongArgumentType.getLong(ctx, "seed"),
                                                StringArgumentType.getString(ctx, "opts"))))))
                .then(Commands.literal("regen")
                        .executes(ctx -> executeRegen(ctx, null, null))
                        // Seed branch MUST precede the greedy opts branch: brigadier ties resolve in
                        // insertion order and a greedy string always consumes the remainder, so a
                        // numeric seed would otherwise be swallowed by opts (H-1).
                        .then(Commands.argument("seed", LongArgumentType.longArg())
                                .executes(ctx -> executeRegen(ctx, LongArgumentType.getLong(ctx, "seed"), null))
                                .then(Commands.argument("opts", StringArgumentType.greedyString())
                                        .suggests(FLAG_SUGGEST)
                                        .executes(ctx -> executeRegenOpts(ctx, LongArgumentType.getLong(ctx, "seed"),
                                                StringArgumentType.getString(ctx, "opts")))))
                        .then(Commands.argument("opts", StringArgumentType.greedyString())
                                .suggests(FLAG_SUGGEST)
                                .executes(ctx -> executeRegenOpts(ctx, null, StringArgumentType.getString(ctx, "opts")))))
                .then(Commands.literal("clear")
                        .executes(ctx -> executeClear(ctx, null))
                        .then(mapOverride((ctx, map) -> executeClear(ctx, map))))
                .then(Commands.literal("list")
                        .executes(ctx -> executeList(ctx, null))
                        .then(mapOverride((ctx, map) -> executeList(ctx, map))))
                .then(Commands.literal("info")
                        .executes(ctx -> executeInfo(ctx, null))
                        .then(mapOverride((ctx, map) -> executeInfo(ctx, map))))
                .then(Commands.literal("preview")
                        .executes(ctx -> executePreview(ctx, null))
                        .then(mapOverride((ctx, map) -> executePreview(ctx, map))))
                .then(Commands.literal("landmark")
                        .then(Commands.literal("add")
                                .then(Commands.argument("name", StringArgumentType.word())
                                        .then(Commands.argument("template", StringArgumentType.word())
                                                .then(Commands.argument("pos", BlockPosArgument.blockPos())
                                                        .executes(ctx -> executeLandmarkAdd(ctx, 0, "none"))
                                                        .then(Commands.argument("rot", IntegerArgumentType.integer(0, 270))
                                                                .executes(ctx -> executeLandmarkAdd(ctx,
                                                                        IntegerArgumentType.getInteger(ctx, "rot"), "none"))
                                                                .then(Commands.argument("mirror", StringArgumentType.word())
                                                                        .executes(ctx -> executeLandmarkAdd(ctx,
                                                                                IntegerArgumentType.getInteger(ctx, "rot"),
                                                                                StringArgumentType.getString(ctx, "mirror")))))))))
                        // Register an EXISTING captured in-world structure as an active landmark.
                        .then(Commands.literal("addanchor")
                                .then(Commands.argument("anchorPos", BlockPosArgument.blockPos())
                                        .executes(ctx -> executeLandmarkAddAnchor(ctx, null))
                                        .then(Commands.argument("name", StringArgumentType.word())
                                                .executes(ctx -> executeLandmarkAddAnchor(ctx,
                                                        StringArgumentType.getString(ctx, "name"))))))
                        .then(Commands.literal("remove")
                                .then(Commands.argument("name", StringArgumentType.word())
                                        .suggests(LANDMARK_NAME_SUGGESTIONS)
                                        .executes(ctx -> executeLandmarkRemove(ctx, StringArgumentType.getString(ctx, "name"), null))
                                        .then(mapOverride((ctx, map) -> executeLandmarkRemove(ctx,
                                                StringArgumentType.getString(ctx, "name"), map)))))
                        .then(Commands.literal("list")
                                .executes(ctx -> executeLandmarkList(ctx, null))
                                .then(mapOverride((ctx, map) -> executeLandmarkList(ctx, map)))))
                // A2 (batch-2): coordinate zone authoring (region volumes + whitelist/weights + budgets).
                .then(Commands.literal("zone")
                        .then(Commands.literal("add")
                                .then(Commands.argument("zone", StringArgumentType.word())
                                        .then(Commands.argument("pos1", BlockPosArgument.blockPos())
                                                .then(Commands.argument("pos2", BlockPosArgument.blockPos())
                                                        .executes(ctx -> executeZoneAdd(ctx, null))
                                                        .then(Commands.argument("opts", StringArgumentType.greedyString())
                                                                .suggests(ZONE_FLAG_SUGGEST)
                                                                .executes(ctx -> executeZoneAdd(ctx,
                                                                        StringArgumentType.getString(ctx, "opts"))))))))
                        .then(Commands.literal("remove")
                                .then(Commands.argument("zone", StringArgumentType.word())
                                        .executes(ctx -> executeZoneRemove(ctx, -1, null))
                                        .then(Commands.argument("index", IntegerArgumentType.integer(0))
                                                .executes(ctx -> executeZoneRemove(ctx,
                                                        IntegerArgumentType.getInteger(ctx, "index"), null))
                                                .then(Commands.argument("opts", StringArgumentType.greedyString())
                                                        .suggests(ZONE_FLAG_SUGGEST)
                                                        .executes(ctx -> executeZoneRemove(ctx,
                                                                IntegerArgumentType.getInteger(ctx, "index"),
                                                                StringArgumentType.getString(ctx, "opts")))))
                                        .then(Commands.argument("opts", StringArgumentType.greedyString())
                                                .suggests(ZONE_FLAG_SUGGEST)
                                                .executes(ctx -> executeZoneRemove(ctx, -1,
                                                        StringArgumentType.getString(ctx, "opts"))))))
                        .then(Commands.literal("list")
                                .executes(ctx -> executeZoneList(ctx, null))
                                .then(Commands.argument("opts", StringArgumentType.greedyString())
                                        .suggests(ZONE_FLAG_SUGGEST)
                                        .executes(ctx -> executeZoneList(ctx, StringArgumentType.getString(ctx, "opts")))))
                        .then(Commands.literal("allow")
                                .then(Commands.argument("zone", StringArgumentType.word())
                                        .then(Commands.argument("template", StringArgumentType.word())
                                                .executes(ctx -> executeZoneAllow(ctx, null, null))
                                                .then(Commands.argument("opts", StringArgumentType.greedyString())
                                                        .suggests(ZONE_FLAG_SUGGEST)
                                                        .executes(ctx -> executeZoneAllow(ctx, null,
                                                                StringArgumentType.getString(ctx, "opts")))))
                                        // '*' is outside brigadier's unquoted word charset — literal branch.
                                        .then(Commands.literal("*")
                                                .executes(ctx -> executeZoneAllow(ctx, "*", null))
                                                .then(Commands.argument("opts", StringArgumentType.greedyString())
                                                        .suggests(ZONE_FLAG_SUGGEST)
                                                        .executes(ctx -> executeZoneAllow(ctx, "*",
                                                                StringArgumentType.getString(ctx, "opts")))))))
                        .then(Commands.literal("budget")
                                .then(Commands.argument("zone", StringArgumentType.word())
                                        .then(Commands.argument("opts", StringArgumentType.greedyString())
                                                .suggests(ZONE_FLAG_SUGGEST)
                                                .executes(ctx -> executeZoneBudget(ctx,
                                                        StringArgumentType.getString(ctx, "opts")))))))
                // L1 (13.5): module binding — bound kinds/counts list + Creative binding GUI opener.
                .then(Commands.literal("bind")
                        .then(Commands.literal("list")
                                .executes(ctx -> executeBindList(ctx, null))
                                .then(mapOverride((ctx, map) -> executeBindList(ctx, map))))
                        .then(Commands.literal("open")
                                .then(Commands.argument("id", StringArgumentType.word())
                                        .executes(ctx -> executeBindOpen(ctx, StringArgumentType.getString(ctx, "id"))))))
                // 13.6 F5: detailed generation GUI opener (Creative-gated, S2C snapshot).
                .then(Commands.literal("gui").executes(MapgenCommands::executeGui))
                // 13.6 F2: per-map GLOBAL weight override (negative removes; 0.0 excludes).
                .then(Commands.literal("weight")
                        .then(Commands.argument("id", StringArgumentType.word())
                                .suggests(TEMPLATE_ID_SUGGEST)
                                .then(Commands.argument("w", DoubleArgumentType.doubleArg())
                                        .executes(ctx -> executeWeight(ctx, null))
                                        .then(Commands.argument("opts", StringArgumentType.greedyString())
                                                .suggests(MAP_FLAG_SUGGEST)
                                                .executes(ctx -> executeWeight(ctx,
                                                        StringArgumentType.getString(ctx, "opts")))))))
                // 13.6 F3: role / zone-template / zone-role quotas (0 removes = unlimited).
                .then(Commands.literal("quota")
                        .then(Commands.literal("role")
                                .then(Commands.argument("role", StringArgumentType.word())
                                        .suggests(ROLE_SUGGEST)
                                        .then(Commands.argument("n", IntegerArgumentType.integer(0))
                                                .executes(ctx -> executeQuotaRole(ctx, null))
                                                .then(Commands.argument("opts", StringArgumentType.greedyString())
                                                        .suggests(MAP_FLAG_SUGGEST)
                                                        .executes(ctx -> executeQuotaRole(ctx,
                                                                StringArgumentType.getString(ctx, "opts")))))))
                        .then(Commands.literal("zone")
                                .then(Commands.argument("zone", StringArgumentType.word())
                                        .suggests(ZONE_NAME_SUGGEST)
                                        .then(Commands.literal("template")
                                                .then(Commands.argument("id", StringArgumentType.word())
                                                        .suggests(TEMPLATE_ID_SUGGEST)
                                                        .then(Commands.argument("n", IntegerArgumentType.integer(0))
                                                                .executes(ctx -> executeQuotaZoneTemplate(ctx, null))
                                                                .then(Commands.argument("opts", StringArgumentType.greedyString())
                                                                        .suggests(MAP_FLAG_SUGGEST)
                                                                        .executes(ctx -> executeQuotaZoneTemplate(ctx,
                                                                                StringArgumentType.getString(ctx, "opts")))))))
                                        .then(Commands.literal("role")
                                                .then(Commands.argument("role", StringArgumentType.word())
                                                        .suggests(ROLE_SUGGEST)
                                                        .then(Commands.argument("n", IntegerArgumentType.integer(0))
                                                                .executes(ctx -> executeQuotaZoneRole(ctx, null))
                                                                .then(Commands.argument("opts", StringArgumentType.greedyString())
                                                                        .suggests(MAP_FLAG_SUGGEST)
                                                                        .executes(ctx -> executeQuotaZoneRole(ctx,
                                                                                StringArgumentType.getString(ctx, "opts"))))))))))
                // 13.6 F1: variant group ('-' clears). Library-global; map= accepted for context.
                .then(Commands.literal("variant")
                        .then(Commands.argument("id", StringArgumentType.word())
                                .suggests(TEMPLATE_ID_SUGGEST)
                                .then(Commands.argument("group", StringArgumentType.word())
                                        .executes(ctx -> executeVariant(ctx, null))
                                        .then(Commands.argument("opts", StringArgumentType.greedyString())
                                                .suggests(MAP_FLAG_SUGGEST)
                                                .executes(ctx -> executeVariant(ctx,
                                                        StringArgumentType.getString(ctx, "opts")))))))
                // 13.9: socket rules & banSameTemplate (/fm mapgen rule list|add|remove|clear|test|bansame).
                .then(Commands.literal("rule")
                        .then(Commands.literal("list")
                                .executes(ctx -> executeRuleList(ctx, null))
                                .then(Commands.argument("opts", StringArgumentType.greedyString())
                                        .executes(ctx -> executeRuleList(ctx, StringArgumentType.getString(ctx, "opts")))))
                        .then(Commands.literal("add")
                                .then(Commands.argument("source", StringArgumentType.string())
                                        .then(Commands.argument("target", StringArgumentType.string())
                                                .executes(ctx -> executeRuleAdd(ctx, null))
                                                .then(Commands.argument("opts", StringArgumentType.greedyString())
                                                        .executes(ctx -> executeRuleAdd(ctx, StringArgumentType.getString(ctx, "opts")))))))
                        .then(Commands.literal("remove")
                                .then(Commands.argument("id", StringArgumentType.word())
                                        .executes(ctx -> executeRuleRemove(ctx, StringArgumentType.getString(ctx, "id"), null))
                                        .then(Commands.argument("opts", StringArgumentType.greedyString())
                                                .executes(ctx -> executeRuleRemove(ctx, StringArgumentType.getString(ctx, "id"),
                                                        StringArgumentType.getString(ctx, "opts"))))))
                        .then(Commands.literal("clear")
                                .executes(ctx -> executeRuleClear(ctx, null))
                                .then(Commands.argument("opts", StringArgumentType.greedyString())
                                        .executes(ctx -> executeRuleClear(ctx, StringArgumentType.getString(ctx, "opts")))))
                        .then(Commands.literal("test")
                                .then(Commands.argument("source", StringArgumentType.string())
                                        .then(Commands.argument("target", StringArgumentType.string())
                                                .executes(ctx -> executeRuleTest(ctx, null))
                                                .then(Commands.argument("opts", StringArgumentType.greedyString())
                                                        .executes(ctx -> executeRuleTest(ctx, StringArgumentType.getString(ctx, "opts")))))))
                        .then(Commands.literal("bansame")
                                .then(Commands.argument("state", StringArgumentType.word())
                                        .executes(ctx -> executeRuleBanSame(ctx, StringArgumentType.getString(ctx, "state"), null))
                                        .then(Commands.argument("opts", StringArgumentType.greedyString())
                                                .executes(ctx -> executeRuleBanSame(ctx, StringArgumentType.getString(ctx, "state"),
                                                        StringArgumentType.getString(ctx, "opts"))))))
                        .then(Commands.literal("duplicate")
                                .then(Commands.argument("state", StringArgumentType.word())
                                        .executes(ctx -> executeRuleBanSame(ctx, StringArgumentType.getString(ctx, "state"), null))
                                        .then(Commands.argument("opts", StringArgumentType.greedyString())
                                                .executes(ctx -> executeRuleBanSame(ctx, StringArgumentType.getString(ctx, "state"),
                                                        StringArgumentType.getString(ctx, "opts")))))))
                // B4 (batch-2): native elevator list/bind/unbind (OP2 inherited from this tree).
                .then(com.physmod.elevator.ElevatorCommands.build());
    }

    /** Trailing {@code map <mapId>} override branch (active map when absent). */
    private static LiteralArgumentBuilder<CommandSourceStack> mapOverride(
            final BiFunction<CommandContext<CommandSourceStack>, String, Integer> exec) {
        return Commands.literal("map")
                .then(Commands.argument("mapId", StringArgumentType.word())
                        .executes(ctx -> exec.apply(ctx, StringArgumentType.getString(ctx, "mapId"))));
    }

    /**
     * Named, any-order, skippable option flags for plan/regen: {@code rooms=<n> blocks=<n>
     * radius=<n> loops=<n> map=<id> layout=<default|radial|axial> deadend=<ban|allow>}. Replaces the
     * old positional optional chain (which could not skip intermediate values, so e.g. room count
     * alone was awkward/impossible to set). Parsed from a single greedy string; unknown keys fail
     * with a usage message. 13.7: layout/deadend are PER-RUN overrides (never persisted).
     */
    private static final class PlanOpts {
        int maxRooms = -1, maxBlocks = -1, maxRadius = -1, loopEdges = -1;
        @Nullable String mapId;
        /** 13.7: null = no override (use the persisted project value). */
        @Nullable LayoutMode layout;
        /** 13.7: null = no override; TRUE = ban terminal dead-ends, FALSE = allow (legacy). */
        @Nullable Boolean banDeadEnds;
    }

    private static final com.mojang.brigadier.suggestion.SuggestionProvider<CommandSourceStack> FLAG_SUGGEST =
            (ctx, builder) -> {
                // Suggest against the LAST token so flags still complete after earlier ones
                // (e.g. "rooms=5 " -> offers blocks=/radius=/loops=/map=/layout=/deadend=).
                final String rem = builder.getRemaining();
                final int sp = Math.max(rem.lastIndexOf(' '), rem.lastIndexOf('\t'));
                final String last = (sp >= 0 ? rem.substring(sp + 1) : rem).toLowerCase(java.util.Locale.ROOT);
                for (final String f : new String[]{"rooms=", "blocks=", "radius=", "loops=", "map=", "layout=", "deadend="}) {
                    if (f.startsWith(last)) {
                        builder.suggest(f);
                    }
                }
                return builder.buildFuture();
            };

    /** 13.7: {@code deadend=} value parser — ban/true/on/yes/1 = ban; allow/false/off/no/0 = allow. */
    @Nullable
    private static Boolean parseDeadEndFlag(final String val) {
        return switch (val.toLowerCase(Locale.ROOT)) {
            case "ban", "true", "on", "yes", "1" -> Boolean.TRUE;
            case "allow", "false", "off", "no", "0" -> Boolean.FALSE;
            default -> null;
        };
    }

    @Nullable
    private static PlanOpts parseOpts(final CommandSourceStack source, final String greedy) {
        final PlanOpts o = new PlanOpts();
        for (final String tok : greedy.trim().split("\\s+")) {
            if (tok.isEmpty()) {
                continue;
            }
            final int eq = tok.indexOf('=');
            if (eq <= 0 || eq == tok.length() - 1) {
                source.sendFailure(Component.translatable("command.frontmine.mapgen.opts_usage"));
                return null;
            }
            final String key = tok.substring(0, eq).toLowerCase(java.util.Locale.ROOT);
            final String val = tok.substring(eq + 1);
            try {
                switch (key) {
                    case "rooms" -> o.maxRooms = Integer.parseInt(val);
                    case "blocks" -> o.maxBlocks = Integer.parseInt(val);
                    case "radius" -> o.maxRadius = Integer.parseInt(val);
                    case "loops" -> o.loopEdges = Integer.parseInt(val);
                    case "map" -> o.mapId = val;
                    case "layout" -> {
                        // 13.7: strict lookup — an invalid mode fails with the usage message.
                        o.layout = LayoutMode.parseOrNull(val);
                        if (o.layout == null) {
                            source.sendFailure(Component.translatable("command.frontmine.mapgen.opts_usage"));
                            return null;
                        }
                    }
                    case "deadend" -> {
                        o.banDeadEnds = parseDeadEndFlag(val);
                        if (o.banDeadEnds == null) {
                            source.sendFailure(Component.translatable("command.frontmine.mapgen.opts_usage"));
                            return null;
                        }
                    }
                    default -> {
                        source.sendFailure(Component.translatable("command.frontmine.mapgen.opts_usage"));
                        return null;
                    }
                }
            } catch (final NumberFormatException e) {
                source.sendFailure(Component.translatable("command.frontmine.mapgen.opts_usage"));
                return null;
            }
        }
        return o;
    }

    private static int executePlanOpts(final CommandContext<CommandSourceStack> ctx, final long seed,
                                       final String greedy) {
        final PlanOpts o = parseOpts(ctx.getSource(), greedy);
        if (o == null) {
            return 0;
        }
        return executePlan(ctx, seed, o.maxRooms, o.maxBlocks, o.maxRadius, o.loopEdges, o.mapId,
                o.layout, o.banDeadEnds);
    }

    private static int executeRegenOpts(final CommandContext<CommandSourceStack> ctx,
                                        @Nullable final Long seed, final String greedy) {
        final PlanOpts o = parseOpts(ctx.getSource(), greedy);
        if (o == null) {
            return 0;
        }
        return executeRegen(ctx, seed, o.mapId, o.layout, o.banDeadEnds);
    }

    // ------------------------------------------------------------------
    // Coordinate zones (A2, batch-2)
    // ------------------------------------------------------------------

    /** Named-flag suggestions for zone commands (map= everywhere; weight= for allow; rooms=/blocks= for budget). */
    private static final SuggestionProvider<CommandSourceStack> ZONE_FLAG_SUGGEST = (ctx, builder) -> {
        final String rem = builder.getRemaining();
        final int sp = Math.max(rem.lastIndexOf(' '), rem.lastIndexOf('\t'));
        final String last = (sp >= 0 ? rem.substring(sp + 1) : rem).toLowerCase(Locale.ROOT);
        for (final String f : new String[]{"map=", "rooms=", "blocks=", "weight="}) {
            if (f.startsWith(last)) {
                builder.suggest(f);
            }
        }
        return builder.buildFuture();
    };

    /** Named, any-order zone options: {@code map=<id> weight=<w> rooms=<n> blocks=<n>}. */
    private static final class ZoneOpts {
        @Nullable String mapId;
        double weight = Double.NaN;
        int rooms = Integer.MIN_VALUE;
        int blocks = Integer.MIN_VALUE;
    }

    @Nullable
    private static ZoneOpts parseZoneOpts(final CommandSourceStack source, final String greedy) {
        final ZoneOpts o = new ZoneOpts();
        for (final String tok : greedy.trim().split("\\s+")) {
            if (tok.isEmpty()) {
                continue;
            }
            final int eq = tok.indexOf('=');
            if (eq <= 0 || eq == tok.length() - 1) {
                source.sendFailure(Component.translatable("command.frontmine.mapgen.zone.usage"));
                return null;
            }
            final String key = tok.substring(0, eq).toLowerCase(Locale.ROOT);
            final String val = tok.substring(eq + 1);
            try {
                switch (key) {
                    case "map" -> o.mapId = val;
                    case "weight" -> o.weight = Double.parseDouble(val);
                    case "rooms" -> o.rooms = Integer.parseInt(val);
                    case "blocks" -> o.blocks = Integer.parseInt(val);
                    default -> {
                        source.sendFailure(Component.translatable("command.frontmine.mapgen.zone.usage"));
                        return null;
                    }
                }
            } catch (final NumberFormatException e) {
                source.sendFailure(Component.translatable("command.frontmine.mapgen.zone.usage"));
                return null;
            }
        }
        return o;
    }

    /** {@code zone add <zone> <pos1> <pos2> [map=<id>]} — inclusive block corners → world-space box. */
    private static int executeZoneAdd(final CommandContext<CommandSourceStack> ctx, @Nullable final String opts) {
        final CommandSourceStack source = ctx.getSource();
        if (!requireEnabled(source)) {
            return 0;
        }
        final ZoneOpts o = opts == null ? new ZoneOpts() : parseZoneOpts(source, opts);
        if (o == null) {
            return 0;
        }
        final MapgenSavedData data = MapgenSavedData.get(source.getLevel());
        final String mapId = resolveMapId(source, data, o.mapId);
        if (mapId == null) {
            return 0;
        }
        final String rawZone = StringArgumentType.getString(ctx, "zone");
        final String zone = MapTemplate.sanitizeId(rawZone);
        if (zone.isEmpty()) {
            source.sendFailure(Component.translatable("command.frontmine.mapgen.zone.bad_zone", rawZone));
            return 0;
        }
        final BlockPos p1 = loadedPos(ctx, "pos1");
        final BlockPos p2 = loadedPos(ctx, "pos2");
        if (p1 == null || p2 == null) {
            return 0;
        }
        final AABB box = new AABB(
                Math.min(p1.getX(), p2.getX()), Math.min(p1.getY(), p2.getY()), Math.min(p1.getZ(), p2.getZ()),
                Math.max(p1.getX(), p2.getX()) + 1, Math.max(p1.getY(), p2.getY()) + 1, Math.max(p1.getZ(), p2.getZ()) + 1);
        if (!data.addZoneBox(mapId, zone, box)) {
            final MapProject project = data.project(mapId);
            final boolean zoneCap = project != null && project.zoneVolumes().size() >= MapProject.MAX_ZONES
                    && project.zoneBoxes(zone).isEmpty();
            final boolean boxCap = project != null && project.zoneBoxes(zone).size() >= MapProject.MAX_ZONE_BOXES;
            source.sendFailure(Component.translatable(zoneCap ? "command.frontmine.mapgen.zone.cap"
                    : boxCap ? "command.frontmine.mapgen.zone.box_cap" : "command.frontmine.mapgen.zone.bad_box",
                    zoneCap ? MapProject.MAX_ZONES : boxCap ? MapProject.MAX_ZONE_BOXES : MapProject.MAX_ZONE_AXIS));
            return 0;
        }
        final int boxes = data.project(mapId).zoneBoxes(zone).size();
        source.sendSuccess(() -> Component.translatable("command.frontmine.mapgen.zone.added",
                zone, fmt(box.minX), fmt(box.minY), fmt(box.minZ), fmt(box.maxX), fmt(box.maxY), fmt(box.maxZ),
                boxes, mapId), true);
        return 1;
    }

    /** {@code zone remove <zone> [index] [map=<id>]} — no index removes the whole zone (volumes + rules). */
    private static int executeZoneRemove(final CommandContext<CommandSourceStack> ctx, final int index,
                                         @Nullable final String opts) {
        final CommandSourceStack source = ctx.getSource();
        if (!requireEnabled(source)) {
            return 0;
        }
        final ZoneOpts o = opts == null ? new ZoneOpts() : parseZoneOpts(source, opts);
        if (o == null) {
            return 0;
        }
        final MapgenSavedData data = MapgenSavedData.get(source.getLevel());
        final String mapId = resolveMapId(source, data, o.mapId);
        if (mapId == null) {
            return 0;
        }
        final String rawZone = StringArgumentType.getString(ctx, "zone");
        final String zone = MapTemplate.sanitizeId(rawZone);
        if (zone.isEmpty() || !data.removeZone(mapId, zone, index)) {
            source.sendFailure(Component.translatable("command.frontmine.mapgen.zone.not_found", rawZone, mapId));
            return 0;
        }
        if (index < 0) {
            source.sendSuccess(() -> Component.translatable("command.frontmine.mapgen.zone.removed", zone, mapId), true);
        } else {
            final int left = data.project(mapId).zoneBoxes(zone).size();
            source.sendSuccess(() -> Component.translatable("command.frontmine.mapgen.zone.removed_box",
                    zone, index, left, mapId), true);
        }
        return 1;
    }

    /** {@code zone list [map=<id>]} — volumes, whitelist, weights and budgets per zone. */
    private static int executeZoneList(final CommandContext<CommandSourceStack> ctx, @Nullable final String opts) {
        final CommandSourceStack source = ctx.getSource();
        final ZoneOpts o = opts == null ? new ZoneOpts() : parseZoneOpts(source, opts);
        if (o == null) {
            return 0;
        }
        final MapgenSavedData data = MapgenSavedData.get(source.getLevel());
        final String mapId = resolveMapId(source, data, o.mapId);
        if (mapId == null) {
            return 0;
        }
        final MapProject project = data.project(mapId);
        if (project == null || project.zones().isEmpty()) {
            source.sendSuccess(() -> Component.translatable("command.frontmine.mapgen.zone.no_zones", mapId), false);
            return 1;
        }
        source.sendSuccess(() -> Component.translatable("command.frontmine.mapgen.zone.list_header",
                mapId, project.zones().size()), false);
        for (final String zone : project.zones()) {
            final List<AABB> boxes = project.zoneBoxes(zone);
            double volume = 0.0;
            for (final AABB b : boxes) {
                volume += (b.maxX - b.minX) * (b.maxY - b.minY) * (b.maxZ - b.minZ);
            }
            final java.util.Set<String> allowed = project.allowedTemplates(zone);
            final String allowDesc = allowed.isEmpty() ? "*" : String.join(",", allowed);
            final MapgenBudgets.ZoneBudget zb = project.budgets().perZoneBudgets.get(zone);
            final double vol = volume;
            source.sendSuccess(() -> Component.translatable("command.frontmine.mapgen.zone.list_entry",
                    zone, boxes.size(), fmt(vol), allowDesc,
                    zb == null ? "-1" : Integer.toString(zb.maxRooms),
                    zb == null ? "-1" : Integer.toString(zb.maxBlocks)), false);
        }
        return 1;
    }

    /** {@code zone allow <zone> <templateId|*> [weight=<w>] [map=<id>]} — whitelist + optional weight override. */
    private static int executeZoneAllow(final CommandContext<CommandSourceStack> ctx,
                                        @Nullable final String templateOverride, @Nullable final String opts) {
        final CommandSourceStack source = ctx.getSource();
        if (!requireEnabled(source)) {
            return 0;
        }
        final ZoneOpts o = opts == null ? new ZoneOpts() : parseZoneOpts(source, opts);
        if (o == null) {
            return 0;
        }
        final MapgenSavedData data = MapgenSavedData.get(source.getLevel());
        final String mapId = resolveMapId(source, data, o.mapId);
        if (mapId == null) {
            return 0;
        }
        final String rawZone = StringArgumentType.getString(ctx, "zone");
        final String zone = MapTemplate.sanitizeId(rawZone);
        final String rawTpl = templateOverride != null ? templateOverride : StringArgumentType.getString(ctx, "template");
        if (zone.isEmpty()) {
            source.sendFailure(Component.translatable("command.frontmine.mapgen.zone.bad_zone", rawZone));
            return 0;
        }
        if (!data.allowZoneTemplate(mapId, zone, rawTpl)) {
            source.sendFailure(Component.translatable("command.frontmine.mapgen.zone.bad_zone", rawTpl));
            return 0;
        }
        if ("*".equals(rawTpl)) {
            source.sendSuccess(() -> Component.translatable("command.frontmine.mapgen.zone.allow_all", zone), true);
        } else {
            final String tpl = MapTemplate.sanitizeId(rawTpl);
            final int count = data.project(mapId).allowedTemplates(zone).size();
            source.sendSuccess(() -> Component.translatable("command.frontmine.mapgen.zone.allow_set",
                    zone, tpl, count), true);
            if (!Double.isNaN(o.weight)) {
                if (data.setZoneWeight(mapId, zone, tpl, o.weight)) {
                    source.sendSuccess(() -> Component.translatable("command.frontmine.mapgen.zone.weight_set",
                            zone, tpl, fmt(o.weight)), true);
                }
            }
        }
        return 1;
    }

    /** {@code zone budget <zone> rooms=<n> blocks=<n> [map=<id>]} — -1 = unlimited; at least one flag. */
    private static int executeZoneBudget(final CommandContext<CommandSourceStack> ctx, final String opts) {
        final CommandSourceStack source = ctx.getSource();
        if (!requireEnabled(source)) {
            return 0;
        }
        final ZoneOpts o = parseZoneOpts(source, opts);
        if (o == null) {
            return 0;
        }
        if (o.rooms == Integer.MIN_VALUE && o.blocks == Integer.MIN_VALUE) {
            source.sendFailure(Component.translatable("command.frontmine.mapgen.zone.usage"));
            return 0;
        }
        if (o.rooms < -1 || o.blocks < -1) {
            source.sendFailure(Component.translatable("command.frontmine.mapgen.zone.usage"));
            return 0;
        }
        final MapgenSavedData data = MapgenSavedData.get(source.getLevel());
        final String mapId = resolveMapId(source, data, o.mapId);
        if (mapId == null) {
            return 0;
        }
        final String rawZone = StringArgumentType.getString(ctx, "zone");
        final String zone = MapTemplate.sanitizeId(rawZone);
        if (zone.isEmpty()) {
            source.sendFailure(Component.translatable("command.frontmine.mapgen.zone.bad_zone", rawZone));
            return 0;
        }
        // Unspecified dimension keeps its current value (default -1 = unlimited).
        final MapgenBudgets.ZoneBudget current = data.budgets(mapId).perZoneBudgets.get(zone);
        final int rooms = o.rooms != Integer.MIN_VALUE ? o.rooms : current != null ? current.maxRooms : -1;
        final int blocks = o.blocks != Integer.MIN_VALUE ? o.blocks : current != null ? current.maxBlocks : -1;
        if (!data.setZoneBudget(mapId, zone, rooms, blocks)) {
            source.sendFailure(Component.translatable("command.frontmine.mapgen.zone.bad_zone", rawZone));
            return 0;
        }
        source.sendSuccess(() -> Component.translatable("command.frontmine.mapgen.zone.budget_set",
                zone, rooms, blocks), true);
        return 1;
    }

    // ------------------------------------------------------------------
    // Capture (13.2)
    // ------------------------------------------------------------------

    private static int executeCapture(final CommandContext<CommandSourceStack> ctx,
                                      @Nullable final String zoneArg, @Nullable final String roleArg) {
        final CommandSourceStack source = ctx.getSource();
        if (!requireEnabled(source)) {
            return 0;
        }
        final ServerLevel level = source.getLevel();
        final String id = MapTemplate.sanitizeId(StringArgumentType.getString(ctx, "id"));
        if (id.isEmpty()) {
            source.sendFailure(Component.translatable("command.frontmine.mapgen.bad_id"));
            return 0;
        }
        final BlockPos p1 = loadedPos(ctx, "pos1");
        final BlockPos p2 = loadedPos(ctx, "pos2");
        if (p1 == null || p2 == null) {
            return 0;
        }
        final BlockPos min = new BlockPos(Math.min(p1.getX(), p2.getX()), Math.min(p1.getY(), p2.getY()), Math.min(p1.getZ(), p2.getZ()));
        final BlockPos max = new BlockPos(Math.max(p1.getX(), p2.getX()), Math.max(p1.getY(), p2.getY()), Math.max(p1.getZ(), p2.getZ()));
        final BlockPos size = max.subtract(min).offset(1, 1, 1);

        final String zone = zoneArg != null && !zoneArg.isBlank() ? zoneArg.trim() : PhysModServerConfig.getMapgenDefaultZone();
        // L-2 (v0.1.49 audit): an explicit [role] override must be a known type — reject UNKNOWN
        // (bad_tplrole) instead of silently capturing an "unknown"-role template.
        final TemplateRole role;
        if (roleArg != null && !roleArg.isBlank()) {
            role = TemplateRole.byName(roleArg);
            if (role == TemplateRole.UNKNOWN) {
                source.sendFailure(Component.translatable("command.frontmine.anchor.bad_tplrole", roleArg));
                return 0;
            }
        } else {
            role = TemplateRole.ROOM;
        }

        final MapgenCapture.Result result = MapgenCapture.captureRegion(level, id, min, size, zone, role);
        if (!result.ok()) {
            source.sendFailure(result.error());
            return 0;
        }
        final MapTemplate tpl = result.template();
        source.sendSuccess(() -> Component.translatable("command.frontmine.mapgen.captured",
                id, tpl.blockCount(), tpl.connectors().size(), tpl.boundsBoxes().size(),
                tpl.entities().size(), tpl.subsystems().size()), true);
        return 1;
    }

    /**
     * Multi-box anchor capture (playtest automation): region = hull of the anchor's OWN boundsBoxes
     * union; cells outside the union become {@code structure_void} in the template so paste only
     * places the union boxes. Connectors/rootOffset/zone/landmarkName come from the anchor; the
     * template role is the explicit {@code [role]} arg, else the anchor's template type (LANDMARK
     * anchor role forces LANDMARK). A successful capture links the template id on the anchor
     * (landmark addanchor / editor Register). Connector validation hints follow the success line.
     */
    private static int executeCaptureAnchor(final CommandContext<CommandSourceStack> ctx,
                                            @Nullable final String zoneArg, @Nullable final String roleArg) {
        final CommandSourceStack source = ctx.getSource();
        if (!requireEnabled(source)) {
            return 0;
        }
        final ServerLevel level = source.getLevel();
        final BlockPos pos = loadedPos(ctx, "anchorPos");
        if (pos == null) {
            return 0;
        }
        if (!(level.getBlockEntity(pos) instanceof StructureAnchorBlockEntity anchor)) {
            source.sendFailure(Component.translatable("command.frontmine.mapgen.captureanchor.no_anchor",
                    pos.getX(), pos.getY(), pos.getZ()));
            return 0;
        }
        final String id = MapTemplate.sanitizeId(StringArgumentType.getString(ctx, "id"));
        if (id.isEmpty()) {
            source.sendFailure(Component.translatable("command.frontmine.mapgen.bad_id"));
            return 0;
        }
        // L-2 (v0.1.49 audit): reject an unknown explicit [role] override (bad_tplrole) rather than
        // capturing an "unknown"-role template; null/blank still derives the role from the anchor.
        final TemplateRole roleOverride;
        if (roleArg != null && !roleArg.isBlank()) {
            roleOverride = TemplateRole.byName(roleArg);
            if (roleOverride == TemplateRole.UNKNOWN) {
                source.sendFailure(Component.translatable("command.frontmine.anchor.bad_tplrole", roleArg));
                return 0;
            }
        } else {
            roleOverride = null;
        }
        final MapgenCapture.Result result = MapgenCapture.captureAnchor(level, anchor, id, zoneArg, roleOverride);
        if (!result.ok()) {
            source.sendFailure(result.error());
            return 0;
        }
        final MapTemplate tpl = result.template();
        source.sendSuccess(() -> Component.translatable("command.frontmine.mapgen.captureanchor.captured",
                id, tpl.blockCount(), result.voidMasked(), tpl.connectors().size(), tpl.boundsBoxes().size(),
                tpl.entities().size(), tpl.subsystems().size()), true);
        for (final Component warning : MapgenCapture.connectorWarnings(anchor)) {
            source.sendSuccess(() -> warning, false);
        }
        return 1;
    }

    /** Opens the template library GUI for a Creative player (S2C opener pattern; console refused). */
    private static int executeLibrary(final CommandContext<CommandSourceStack> ctx) {
        final CommandSourceStack source = ctx.getSource();
        if (!(source.getEntity() instanceof ServerPlayer player)) {
            source.sendFailure(Component.translatable("command.frontmine.mapgen.library.player_only"));
            return 0;
        }
        if (!EditorPermissions.canUseEditor(player)) {
            source.sendFailure(Component.translatable("command.frontmine.mapgen.library.creative_only"));
            return 0;
        }
        MapgenNetwork.sendLibrary(player);
        return 1;
    }

    // ------------------------------------------------------------------
    // Template management (library is GLOBAL — not map-scoped)
    // ------------------------------------------------------------------

    private static int executeTemplateList(final CommandContext<CommandSourceStack> ctx) {
        final CommandSourceStack source = ctx.getSource();
        final TemplateLibrary lib = TemplateLibrary.get(source.getServer());
        source.sendSuccess(() -> Component.translatable("command.frontmine.mapgen.template.list_header", lib.size()), false);
        for (final TemplateLibrary.IndexEntry e : lib.entries()) {
            source.sendSuccess(() -> Component.translatable("command.frontmine.mapgen.template.list_entry",
                    e.id, e.role.serialName(), e.zone, e.sizeX, e.sizeY, e.sizeZ,
                    e.blockCount, e.connectorCount, e.weight, e.quota), false);
        }
        return 1;
    }

    private static int executeTemplateInfo(final CommandContext<CommandSourceStack> ctx, final String id) {
        final CommandSourceStack source = ctx.getSource();
        final TemplateLibrary lib = TemplateLibrary.get(source.getServer());
        final MapTemplate tpl = lib.loadTemplate(id);
        if (tpl == null) {
            source.sendFailure(Component.translatable("command.frontmine.mapgen.template.not_found", id));
            return 0;
        }
        source.sendSuccess(() -> Component.translatable("command.frontmine.mapgen.template.info_header",
                tpl.id(), tpl.role().serialName(), tpl.zoneGroup(), tpl.size().getX(), tpl.size().getY(), tpl.size().getZ(),
                tpl.blockCount(), tpl.weight(), tpl.quota(),
                tpl.landmarkName().isEmpty() ? "-" : tpl.landmarkName()), false);
        source.sendSuccess(() -> Component.translatable("command.frontmine.mapgen.template.info_counts",
                tpl.boundsBoxes().size(), tpl.connectors().size(), tpl.entities().size(), tpl.subsystems().size()), false);
        int i = 0;
        for (final TemplateConnector c : tpl.connectors()) {
            final int idx = i++;
            // A4 (batch-2): vertical types are implicitly aligned + rotation-locked (NONE/NONE).
            final String joint = com.physmod.mapgen.gen.ConnectorMatcher.isVerticalType(c.type())
                    ? "vertical-locked" : c.isAligned() ? "aligned" : "rollable";
            final String tag = c.tag() == null || c.tag().isEmpty() ? "-" : c.tag();
            source.sendSuccess(() -> Component.translatable("command.frontmine.mapgen.template.info_connector",
                    idx, fmt(c.relX()), fmt(c.relY()), fmt(c.relZ()), c.direction().getName(),
                    c.type().isEmpty() ? "-" : c.type(), c.zone().isEmpty() ? "-" : c.zone(),
                    joint, tag), false);
        }
        return 1;
    }

    private static int executeTemplateRemove(final CommandContext<CommandSourceStack> ctx, final String id) {
        final CommandSourceStack source = ctx.getSource();
        final TemplateLibrary lib = TemplateLibrary.get(source.getServer());
        if (!lib.removeTemplate(id)) {
            source.sendFailure(Component.translatable("command.frontmine.mapgen.template.not_found", id));
            return 0;
        }
        source.sendSuccess(() -> Component.translatable("command.frontmine.mapgen.template.removed", id), true);
        return 1;
    }

    // ------------------------------------------------------------------
    // Generation GUI + weights / quotas / variant groups (13.6 F7)
    // ------------------------------------------------------------------

    /** {@code /fm mapgen gui}: Creative-gated generation GUI opener (S2C snapshot; console refused). */
    private static int executeGui(final CommandContext<CommandSourceStack> ctx) {
        final CommandSourceStack source = ctx.getSource();
        if (!EditorPermissions.canOpenEditorFromCommand(source)) {
            source.sendFailure(Component.translatable("command.frontmine.mapgen.library.creative_only"));
            return 0;
        }
        MapgenNetwork.sendGeneration((ServerPlayer) source.getEntity());
        return 1;
    }

    /** {@code template weight <id> <w>}: library GLOBAL weight (wires setWeightQuota, keeps quota). */
    private static int executeTemplateWeight(final CommandContext<CommandSourceStack> ctx, final double w) {
        final CommandSourceStack source = ctx.getSource();
        final String id = MapTemplate.sanitizeId(StringArgumentType.getString(ctx, "id"));
        final TemplateLibrary lib = TemplateLibrary.get(source.getServer());
        final MapTemplate tpl = lib.loadTemplate(id);
        if (tpl == null) {
            source.sendFailure(Component.translatable("command.frontmine.mapgen.template.not_found", id));
            return 0;
        }
        if (!lib.setWeightQuota(id, w, tpl.quota())) {
            source.sendFailure(Component.translatable("command.frontmine.mapgen.capture_failed", id));
            return 0;
        }
        source.sendSuccess(() -> Component.translatable("command.frontmine.mapgen.template.weight_set", id, fmt(w)), true);
        return 1;
    }

    /** {@code template quota <id> <n>}: library GLOBAL quota (wires setWeightQuota, keeps weight). */
    private static int executeTemplateQuota(final CommandContext<CommandSourceStack> ctx, final int n) {
        final CommandSourceStack source = ctx.getSource();
        final String id = MapTemplate.sanitizeId(StringArgumentType.getString(ctx, "id"));
        final TemplateLibrary lib = TemplateLibrary.get(source.getServer());
        final MapTemplate tpl = lib.loadTemplate(id);
        if (tpl == null) {
            source.sendFailure(Component.translatable("command.frontmine.mapgen.template.not_found", id));
            return 0;
        }
        if (!lib.setWeightQuota(id, tpl.weight(), n)) {
            source.sendFailure(Component.translatable("command.frontmine.mapgen.capture_failed", id));
            return 0;
        }
        source.sendSuccess(() -> Component.translatable("command.frontmine.mapgen.template.quota_set", id, n), true);
        return 1;
    }

    /** {@code weight <id> <w> [map=<id>]}: per-map GLOBAL weight override (negative removes, 0 excludes). */
    private static int executeWeight(final CommandContext<CommandSourceStack> ctx, @Nullable final String opts) {
        final CommandSourceStack source = ctx.getSource();
        final String mapFlag = parseMapFlag(source, opts);
        if (mapFlag == null) {
            return 0;
        }
        final MapgenSavedData data = MapgenSavedData.get(source.getLevel());
        final String mapId = resolveMapId(source, data, mapFlag.isEmpty() ? null : mapFlag);
        if (mapId == null) {
            return 0;
        }
        final String id = MapTemplate.sanitizeId(StringArgumentType.getString(ctx, "id"));
        final double w = DoubleArgumentType.getDouble(ctx, "w");
        if (id.isEmpty() || !data.setGlobalWeight(mapId, id, w)) {
            source.sendFailure(Component.translatable("command.frontmine.mapgen.bad_id"));
            return 0;
        }
        if (w < 0.0) {
            source.sendSuccess(() -> Component.translatable("command.frontmine.mapgen.weight_removed", id, mapId), true);
        } else {
            source.sendSuccess(() -> Component.translatable("command.frontmine.mapgen.weight_set", id, mapId, fmt(w)), true);
        }
        return 1;
    }

    /** {@code quota role <role> <n> [map=<id>]}: global per-role quota (0 removes = unlimited). */
    private static int executeQuotaRole(final CommandContext<CommandSourceStack> ctx, @Nullable final String opts) {
        final CommandSourceStack source = ctx.getSource();
        final String mapFlag = parseMapFlag(source, opts);
        if (mapFlag == null) {
            return 0;
        }
        final MapgenSavedData data = MapgenSavedData.get(source.getLevel());
        final String mapId = resolveMapId(source, data, mapFlag.isEmpty() ? null : mapFlag);
        if (mapId == null) {
            return 0;
        }
        final TemplateRole role = parseRole(source, StringArgumentType.getString(ctx, "role"));
        if (role == null) {
            return 0;
        }
        final int n = IntegerArgumentType.getInteger(ctx, "n");
        data.setRoleQuota(mapId, role, n);
        source.sendSuccess(() -> Component.translatable("command.frontmine.mapgen.quota_set",
                role.serialName(), mapId, n), true);
        return 1;
    }

    /** {@code quota zone <zone> template <id> <n> [map=<id>]}: per-zone per-template quota. */
    private static int executeQuotaZoneTemplate(final CommandContext<CommandSourceStack> ctx, @Nullable final String opts) {
        final CommandSourceStack source = ctx.getSource();
        final String mapFlag = parseMapFlag(source, opts);
        if (mapFlag == null) {
            return 0;
        }
        final MapgenSavedData data = MapgenSavedData.get(source.getLevel());
        final String mapId = resolveMapId(source, data, mapFlag.isEmpty() ? null : mapFlag);
        if (mapId == null) {
            return 0;
        }
        final String zone = MapTemplate.sanitizeId(StringArgumentType.getString(ctx, "zone"));
        final String id = MapTemplate.sanitizeId(StringArgumentType.getString(ctx, "id"));
        final int n = IntegerArgumentType.getInteger(ctx, "n");
        if (zone.isEmpty() || id.isEmpty() || !data.setZoneTemplateQuota(mapId, zone, id, n)) {
            source.sendFailure(Component.translatable("command.frontmine.mapgen.zone.bad_zone", zone.isEmpty() ? id : zone));
            return 0;
        }
        source.sendSuccess(() -> Component.translatable("command.frontmine.mapgen.zone_quota_set",
                zone, id, mapId, n), true);
        return 1;
    }

    /** {@code quota zone <zone> role <role> <n> [map=<id>]}: per-zone per-role quota. */
    private static int executeQuotaZoneRole(final CommandContext<CommandSourceStack> ctx, @Nullable final String opts) {
        final CommandSourceStack source = ctx.getSource();
        final String mapFlag = parseMapFlag(source, opts);
        if (mapFlag == null) {
            return 0;
        }
        final MapgenSavedData data = MapgenSavedData.get(source.getLevel());
        final String mapId = resolveMapId(source, data, mapFlag.isEmpty() ? null : mapFlag);
        if (mapId == null) {
            return 0;
        }
        final String zone = MapTemplate.sanitizeId(StringArgumentType.getString(ctx, "zone"));
        final TemplateRole role = parseRole(source, StringArgumentType.getString(ctx, "role"));
        if (role == null) {
            return 0;
        }
        final int n = IntegerArgumentType.getInteger(ctx, "n");
        if (zone.isEmpty() || !data.setZoneRoleQuota(mapId, zone, role, n)) {
            source.sendFailure(Component.translatable("command.frontmine.mapgen.zone.bad_zone", zone));
            return 0;
        }
        source.sendSuccess(() -> Component.translatable("command.frontmine.mapgen.zone_role_quota_set",
                zone, role.serialName(), mapId, n), true);
        return 1;
    }

    /**
     * {@code variant <id> <group|-> [map=<id>]}: sets the template's variant group via the library save
     * path (library-GLOBAL — the map flag is accepted for context only). '-' clears the group. Emits
     * divergence warnings for the affected group (diagnostic only).
     */
    private static int executeVariant(final CommandContext<CommandSourceStack> ctx, @Nullable final String opts) {
        final CommandSourceStack source = ctx.getSource();
        final String mapFlag = parseMapFlag(source, opts);
        if (mapFlag == null) {
            return 0;
        }
        final MapgenSavedData data = MapgenSavedData.get(source.getLevel());
        final String mapId = resolveMapId(source, data, mapFlag.isEmpty() ? null : mapFlag);
        if (mapId == null) {
            return 0;
        }
        final String id = MapTemplate.sanitizeId(StringArgumentType.getString(ctx, "id"));
        final String rawGroup = StringArgumentType.getString(ctx, "group");
        final String group = "-".equals(rawGroup) ? "" : MapTemplate.sanitizeId(rawGroup);
        final TemplateLibrary lib = TemplateLibrary.get(source.getServer());
        final MapTemplate tpl = lib.loadTemplate(id);
        if (tpl == null) {
            source.sendFailure(Component.translatable("command.frontmine.mapgen.template.not_found", id));
            return 0;
        }
        tpl.variantGroup(group);
        if (!lib.saveTemplate(tpl)) {
            source.sendFailure(Component.translatable("command.frontmine.mapgen.capture_failed", id));
            return 0;
        }
        if (group.isEmpty()) {
            source.sendSuccess(() -> Component.translatable("command.frontmine.mapgen.variant_cleared", id), true);
        } else {
            source.sendSuccess(() -> Component.translatable("command.frontmine.mapgen.variant_set", id, group, mapId), true);
        }
        for (final MapPlanner.VariantDivergence d : MapPlanner.variantGroupDivergences(lib)) {
            if (d.memberId().equals(id) || d.baseId().equals(id)) {
                source.sendSuccess(() -> Component.translatable("command.frontmine.mapgen.variant.divergence",
                        d.memberId(), d.baseId(), d.memberSignature(), d.baseSignature()), false);
            }
        }
        return 1;
    }

    /** Parses a role name; rejects unrecognized strings (UNKNOWN only when explicitly requested). */
    @Nullable
    private static TemplateRole parseRole(final CommandSourceStack source, final String raw) {
        final TemplateRole role = TemplateRole.byName(raw);
        if (role == TemplateRole.UNKNOWN && !"unknown".equalsIgnoreCase(raw)) {
            source.sendFailure(Component.translatable("command.frontmine.mapgen.bad_role", raw));
            return null;
        }
        return role;
    }

    // ------------------------------------------------------------------
    // Module binding (13.5 PART L1)
    // ------------------------------------------------------------------

    /**
     * {@code /fm mapgen bind list [map <mapId>]}: per-template bound subsystem kinds + captured
     * counts (+ disabled markers) for every template placed in the map (landmarks included).
     */
    private static int executeBindList(final CommandContext<CommandSourceStack> ctx, @Nullable final String mapOverride) {
        final CommandSourceStack source = ctx.getSource();
        final ServerLevel level = source.getLevel();
        final MapgenSavedData data = MapgenSavedData.get(level);
        String mapId = data.activeMapId();
        if (mapOverride != null) {
            final String clean = MapgenSavedData.sanitizeMapId(mapOverride);
            if (!data.hasMap(clean)) {
                source.sendFailure(Component.translatable("command.frontmine.mapgen.map.not_found", mapOverride, mapOverride));
                return 0;
            }
            mapId = clean;
        }
        final java.util.LinkedHashSet<String> ids = new java.util.LinkedHashSet<>();
        for (final PlacedNode node : data.placedNodes(mapId)) {
            ids.add(node.templateId);
        }
        if (ids.isEmpty()) {
            final String mid = mapId;
            source.sendSuccess(() -> Component.translatable("command.frontmine.mapgen.bind.list_empty", mid), false);
            return 1;
        }
        final String mid = mapId;
        final int templateCount = ids.size();
        source.sendSuccess(() -> Component.translatable("command.frontmine.mapgen.bind.list_header", mid, templateCount), false);
        final TemplateLibrary lib = TemplateLibrary.get(level.getServer());
        for (final String id : ids) {
            final MapTemplate tpl = lib.loadTemplate(id);
            if (tpl == null) {
                source.sendSuccess(() -> Component.translatable("command.frontmine.mapgen.bind.list_missing", id), false);
                continue;
            }
            final MutableComponent kinds = Component.empty();
            boolean first = true;
            for (final String kind : com.physmod.mapgen.transfer.TransferBinding.kinds()) {
                final int count = com.physmod.mapgen.transfer.TransferBinding.count(tpl.transferTag(), kind);
                if (count <= 0) {
                    continue;
                }
                if (!first) {
                    kinds.append(", ");
                }
                first = false;
                kinds.append(Component.translatable("gui.frontmine.mapgenbind.kind." + kind));
                kinds.append("=" + count);
                if (!com.physmod.mapgen.transfer.TransferBinding.isEnabled(tpl.transferTag(), kind)) {
                    kinds.append(Component.translatable("command.frontmine.mapgen.bind.off_marker"));
                }
            }
            if (first) {
                source.sendSuccess(() -> Component.translatable("command.frontmine.mapgen.bind.list_none", id), false);
            } else {
                source.sendSuccess(() -> Component.translatable("command.frontmine.mapgen.bind.list_entry", id, kinds), false);
            }
        }
        return 1;
    }

    /** {@code /fm mapgen bind open <id>}: Creative-only binding GUI (same gate as the library GUI). */
    private static int executeBindOpen(final CommandContext<CommandSourceStack> ctx, final String id) {
        final CommandSourceStack source = ctx.getSource();
        if (!(source.getEntity() instanceof ServerPlayer player)) {
            source.sendFailure(Component.translatable("command.frontmine.mapgen.library.player_only"));
            return 0;
        }
        if (!EditorPermissions.canUseEditor(player)) {
            source.sendFailure(Component.translatable("command.frontmine.mapgen.library.creative_only"));
            return 0;
        }
        final MapTemplate tpl = TemplateLibrary.get(source.getServer()).loadTemplate(id);
        if (tpl == null) {
            source.sendFailure(Component.translatable("command.frontmine.mapgen.template.not_found", id));
            return 0;
        }
        MapgenNetwork.sendToPlayer(player,
                com.physmod.mapgen.network.S2COpenMapgenBindingPacket.fromTemplate(tpl));
        return 1;
    }

    // ------------------------------------------------------------------
    // Place (records into the ACTIVE map)
    // ------------------------------------------------------------------

    private static int executePlace(final CommandContext<CommandSourceStack> ctx, final int rotDeg, final String mirrorArg) {
        final CommandSourceStack source = ctx.getSource();
        if (!requireEnabled(source)) {
            return 0;
        }
        final ServerLevel level = source.getLevel();
        final String id = StringArgumentType.getString(ctx, "id");
        final TemplateLibrary lib = TemplateLibrary.get(level.getServer());
        final MapTemplate tpl = lib.loadTemplate(id);
        if (tpl == null) {
            source.sendFailure(Component.translatable("command.frontmine.mapgen.template.not_found", id));
            return 0;
        }
        final BlockPos pos = loadedPos(ctx, "pos");
        if (pos == null) {
            return 0;
        }
        final Rotation rotation = rotationFromDegrees(rotDeg);
        final Mirror mirror = parseMirror(mirrorArg);
        if (mirror == null) {
            source.sendFailure(Component.translatable("command.frontmine.mapgen.bad_mirror", mirrorArg));
            return 0;
        }
        final boolean landmark = tpl.role() == TemplateRole.LANDMARK;
        final String mapId = MapgenSavedData.get(level).activeMapId();
        TemplatePlacer.enqueuePlace(level, mapId, tpl, pos, rotation, mirror, true, landmark, tpl.zoneGroup());
        source.sendSuccess(() -> Component.translatable("command.frontmine.mapgen.place_queued",
                id, pos.getX(), pos.getY(), pos.getZ(), rotDeg, mirror.getSerializedName()), true);
        return 1;
    }

    // ------------------------------------------------------------------
    // Multi-map ("location") management
    // ------------------------------------------------------------------

    private static int executeMapCreate(final CommandContext<CommandSourceStack> ctx, final String rawId) {
        return mapCreateCore(ctx.getSource(), rawId);
    }

    /** Shared map-create logic (command + 13.8 generation GUI wrapper). */
    private static int mapCreateCore(final CommandSourceStack source, final String rawId) {
        final String id = MapgenSavedData.sanitizeMapId(rawId);
        if (id.isEmpty()) {
            source.sendFailure(Component.translatable("command.frontmine.mapgen.map.bad_id"));
            return 0;
        }
        final MapgenSavedData data = MapgenSavedData.get(source.getLevel());
        if (data.hasMap(id)) {
            source.sendFailure(Component.translatable("command.frontmine.mapgen.map.exists", id));
            return 0;
        }
        if (!data.createMap(id)) {
            source.sendFailure(Component.translatable("command.frontmine.mapgen.map.cap", MapgenSavedData.MAX_MAPS));
            return 0;
        }
        // L-1 (v0.1.49 audit): lang has two %s ("Map '%s' created ... /fm mapgen use %s") — pass id twice.
        source.sendSuccess(() -> Component.translatable("command.frontmine.mapgen.map.created", id, id), true);
        return 1;
    }

    private static int executeMapUse(final CommandContext<CommandSourceStack> ctx, final String rawId) {
        return mapUseCore(ctx.getSource(), rawId);
    }

    /** Shared map-use logic (command + 13.8 generation GUI wrapper). */
    private static int mapUseCore(final CommandSourceStack source, final String rawId) {
        final String id = MapgenSavedData.sanitizeMapId(rawId);
        final MapgenSavedData data = MapgenSavedData.get(source.getLevel());
        if (id.isEmpty() || !data.hasMap(id)) {
            source.sendFailure(Component.translatable("command.frontmine.mapgen.map.not_found", rawId, rawId));
            return 0;
        }
        data.setActiveMap(id);
        source.sendSuccess(() -> Component.translatable("command.frontmine.mapgen.map.used", id), true);
        return 1;
    }

    private static int executeMaps(final CommandContext<CommandSourceStack> ctx) {
        final CommandSourceStack source = ctx.getSource();
        final MapgenSavedData data = MapgenSavedData.get(source.getLevel());
        source.sendSuccess(() -> Component.translatable("command.frontmine.mapgen.map.list_header",
                data.mapCount(), data.activeMapId()), false);
        for (final MapgenSavedData.MapSummary s : data.mapSummaries()) {
            source.sendSuccess(() -> Component.translatable("command.frontmine.mapgen.map.list_entry",
                    s.id(), s.nodes(), s.landmarks(), s.active() ? " *" : ""), false);
        }
        return 1;
    }

    /**
     * Deletes a map: clears its placed nodes tick-spread (landmark blocks of that map stay, per the
     * global landmark-protection rule), then drops the record (landmarks/plan/budgets/registry).
     * Other maps are untouched; late-finishing jobs of the deleted map no-op on the missing project.
     *
     * <p>L-3 (v0.1.50 audit): {@code deleteMap} moves the deleted map's landmark hulls into the
     * dimension-level graveyard BEFORE dropping the record, so the still-standing landmark blocks
     * remain protected from every map's future clear/regen/growth permanently — protection does not
     * end at deletion.</p>
     */
    private static int executeMapDelete(final CommandContext<CommandSourceStack> ctx, final String rawId) {
        return mapDeleteCore(ctx.getSource(), rawId);
    }

    /** Shared map-delete logic (command + 13.8 generation GUI wrapper): graveyard + tick-spread clear. */
    private static int mapDeleteCore(final CommandSourceStack source, final String rawId) {
        final String id = MapgenSavedData.sanitizeMapId(rawId);
        final ServerLevel level = source.getLevel();
        final MapgenSavedData data = MapgenSavedData.get(level);
        if (id.isEmpty() || !data.hasMap(id)) {
            source.sendFailure(Component.translatable("command.frontmine.mapgen.map.not_found", rawId, rawId));
            return 0;
        }
        if (id.equals(data.activeMapId())) {
            source.sendFailure(Component.translatable("command.frontmine.mapgen.map.delete_active", id));
            return 0;
        }
        final MapProject project = data.deleteMap(id);
        if (project == null) {
            source.sendFailure(Component.translatable("command.frontmine.mapgen.map.not_found", rawId, rawId));
            return 0;
        }
        final List<PlacedNode> nodes = project.placedNodes();
        final List<BlockPos> seals = project.seals();
        int queued = 0;
        if (!nodes.isEmpty() || !seals.isEmpty()) {
            // M-5 (v0.1.49 audit): protect landmarks of ALL maps. L-3 (v0.1.50 audit): deleteMap already
            // moved THIS map's landmark hulls into the dimension-level graveyard (their blocks stay in
            // the world), so allLandmarkHulls() covers remaining maps AND the deleted map's landmarks —
            // no re-add needed, and the protection persists for future clear/regen/growth of any map.
            final List<AABB> landmarkHulls = data.allLandmarkHulls();
            final List<PlacedNode> toClear = new ArrayList<>();
            for (final PlacedNode node : nodes) {
                if (!node.landmark) {
                    toClear.add(node);
                }
            }
            if (!toClear.isEmpty() || !seals.isEmpty()) {
                TemplatePlacer.enqueueClear(level, id, toClear, landmarkHulls, seals);
                queued = toClear.size();
            }
        }
        final int q = queued;
        source.sendSuccess(() -> Component.translatable("command.frontmine.mapgen.map.deleted", id, q), true);
        return 1;
    }

    // ------------------------------------------------------------------
    // Plan / regen / clear (scoped to the active or overridden map)
    // ------------------------------------------------------------------

    private static int executePlan(final CommandContext<CommandSourceStack> ctx, final long seed,
                                   final int maxRooms, final int maxBlocks, final int maxRadius,
                                   final int loopEdges, @Nullable final String mapIdArg) {
        return executePlan(ctx, seed, maxRooms, maxBlocks, maxRadius, loopEdges, mapIdArg, null, null);
    }

    /** 13.7: plan with per-run layout / dead-end-ban overrides (null = persisted project values). */
    private static int executePlan(final CommandContext<CommandSourceStack> ctx, final long seed,
                                   final int maxRooms, final int maxBlocks, final int maxRadius,
                                   final int loopEdges, @Nullable final String mapIdArg,
                                   @Nullable final LayoutMode layoutOverride, @Nullable final Boolean banOverride) {
        return runPlan(ctx.getSource(), seed, maxRooms, maxBlocks, maxRadius, loopEdges, mapIdArg,
                layoutOverride, banOverride);
    }

    /**
     * 13.6 F6: shared plan entry — the SAME server logic the {@code plan} command and the generation
     * GUI invoke. Pure computation (no world mutation), so no hull validation is needed. Public so
     * {@code C2SMapgenGenerationPacket} can reuse it without duplicating the budget/seed/diagnostic path.
     */
    public static int runPlan(final CommandSourceStack source, final long seed,
                              final int maxRooms, final int maxBlocks, final int maxRadius,
                              final int loopEdges, @Nullable final String mapIdArg) {
        return runPlan(source, seed, maxRooms, maxBlocks, maxRadius, loopEdges, mapIdArg, null, null);
    }

    /**
     * 13.7 overload: PER-RUN layout / dead-end-ban overrides (null = persisted project values).
     * Overrides affect ONLY this plan — they are never written back to the project, so the GUI
     * lane (which calls the 7-arg overload) is unaffected.
     */
    public static int runPlan(final CommandSourceStack source, final long seed,
                              final int maxRooms, final int maxBlocks, final int maxRadius,
                              final int loopEdges, @Nullable final String mapIdArg,
                              @Nullable final LayoutMode layoutOverride, @Nullable final Boolean banOverride) {
        if (!requireEnabled(source)) {
            return 0;
        }
        final ServerLevel level = source.getLevel();
        final MapgenSavedData data = MapgenSavedData.get(level);
        final String mapId = resolveMapId(source, data, mapIdArg);
        if (mapId == null) {
            return 0;
        }
        final TemplateLibrary lib = TemplateLibrary.get(level.getServer());
        final MapgenBudgets budgets = buildBudgets(data, mapId, maxRooms, maxBlocks, maxRadius, loopEdges);
        final MapPlanner.DockStats stats = new MapPlanner.DockStats();
        final MapPlan plan = MapPlanner.plan(level, lib, data, mapId, budgets, seed, stats, layoutOverride, banOverride);
        if (plan.connected) {
            data.setLastPlan(mapId, plan);
        }
        sendPlanSummary(source, plan, lib, stats, false);
        return 1;
    }

    private static int executeRegen(final CommandContext<CommandSourceStack> ctx, @Nullable final Long seedArg,
                                    @Nullable final String mapIdArg) {
        return executeRegen(ctx, seedArg, mapIdArg, null, null);
    }

    /** 13.7: regen with per-run layout / dead-end-ban overrides (null = persisted project values). */
    private static int executeRegen(final CommandContext<CommandSourceStack> ctx, @Nullable final Long seedArg,
                                    @Nullable final String mapIdArg,
                                    @Nullable final LayoutMode layoutOverride, @Nullable final Boolean banOverride) {
        return runRegen(ctx.getSource(), seedArg, mapIdArg, layoutOverride, banOverride);
    }

    /**
     * 13.6 F6: shared regen entry — the SAME server logic the {@code regen} command and the generation
     * GUI invoke (clear union-protected landmark hulls, seed fallback, place + cap enqueue). The
     * transfer/elevator finish-pass behavior is untouched (it lives in the enqueued jobs). Public so
     * {@code C2SMapgenGenerationPacket} reuses it; the GUI wrapper validates the plan hull first.
     */
    public static int runRegen(final CommandSourceStack source, @Nullable final Long seedArg,
                               @Nullable final String mapIdArg) {
        return runRegen(source, seedArg, mapIdArg, null, null);
    }

    /**
     * 13.7 overload: PER-RUN layout / dead-end-ban overrides (null = persisted project values).
     * Overrides affect ONLY this regen's plan — never written back to the project; the GUI lane
     * (3-arg overload) is unaffected. Clear/place/cap/transfer behavior is unchanged.
     */
    public static int runRegen(final CommandSourceStack source, @Nullable final Long seedArg,
                               @Nullable final String mapIdArg,
                               @Nullable final LayoutMode layoutOverride, @Nullable final Boolean banOverride) {
        if (!requireEnabled(source)) {
            return 0;
        }
        final ServerLevel level = source.getLevel();
        final MapgenSavedData data = MapgenSavedData.get(level);
        final String mapId = resolveMapId(source, data, mapIdArg);
        if (mapId == null) {
            return 0;
        }
        final TemplateLibrary lib = TemplateLibrary.get(level.getServer());

        // 1) Compute the plan FIRST (seed override, else last plan seed of THIS map, else fresh).
        //    Refuse disconnected/invalid plans BEFORE enqueueClear so the world is never wiped on failure.
        final MapPlan lastPlan = data.lastPlan(mapId);
        final long seed = seedArg != null ? seedArg
                : lastPlan != null ? lastPlan.seed
                : level.getRandom().nextLong();
        final MapgenBudgets budgets = buildBudgets(data, mapId, -1, -1, -1, -1);
        final MapPlanner.DockStats stats = new MapPlanner.DockStats();
        final MapPlan plan = MapPlanner.plan(level, lib, data, mapId, budgets, seed, stats, layoutOverride, banOverride);
        if (!plan.connected) {
            source.sendFailure(Component.literal(plan.validationMessage == null ? "disconnected" : plan.validationMessage));
            return 0;
        }
        data.setLastPlan(mapId, plan);

        // 2) Clear previously-generated placed nodes of THIS map (NOT landmarks, NOT other maps'
        //    generated nodes). M-5 (v0.1.49 audit): landmark protection is the union across ALL maps
        //    so this regen never erases a neighbouring map's landmark hull.
        final List<AABB> landmarkHulls = data.allLandmarkHulls();
        final List<PlacedNode> toClear = new ArrayList<>();
        for (final PlacedNode node : data.placedNodes(mapId)) {
            if (!node.landmark) {
                toClear.add(node);
            }
        }
        final List<BlockPos> seals = data.seals(mapId);
        if (!toClear.isEmpty() || !seals.isEmpty()) {
            TemplatePlacer.enqueueClear(level, mapId, toClear, landmarkHulls, seals);
        }

        // 3) Place plan nodes (skip landmarks already present in the world/registry).
        int queued = 0;
        for (final PlacedNode node : plan.nodes) {
            final MapTemplate tpl = lib.loadTemplate(node.templateId);
            if (tpl == null) {
                continue;
            }
            if (node.landmark && landmarkAlreadyPlaced(data, mapId, node)) {
                continue;
            }
            TemplatePlacer.enqueuePlace(level, mapId, tpl, node.pos, node.rotation, node.mirror,
                    true, node.landmark, node.zone);
            queued++;
        }
        // 4) Seal dead-end connectors.
        if (!plan.caps.isEmpty()) {
            TemplatePlacer.enqueueCaps(level, mapId, plan.caps);
        }
        final int q = queued;
        // M-1 (v0.1.49 audit): lang order is "clearing %3, placing %4, sealing %5" — pass the clear
        // count, then the placed count, then the cap count (previously placing/sealing were swapped).
        source.sendSuccess(() -> Component.translatable("command.frontmine.mapgen.regen_started",
                mapId, seed, toClear.size(), q, plan.caps.size()), true);
        sendPlanSummary(source, plan, lib, stats, false);
        return 1;
    }

    private static boolean landmarkAlreadyPlaced(final MapgenSavedData data, final String mapId, final PlacedNode node) {
        for (final PlacedNode placed : data.placedNodes(mapId)) {
            if (placed.landmark && placed.templateId.equals(node.templateId) && placed.pos.equals(node.pos)) {
                return true;
            }
        }
        return false;
    }

    private static int executeClear(final CommandContext<CommandSourceStack> ctx, @Nullable final String mapIdArg) {
        return runClear(ctx.getSource(), mapIdArg);
    }

    /**
     * 13.6 F6: shared clear entry — the SAME server logic the {@code clear} command and the generation
     * GUI invoke (union landmark protection across all maps + graveyard). Public for GUI reuse; the
     * GUI wrapper validates the to-clear hull against spawn protection / world border first.
     */
    public static int runClear(final CommandSourceStack source, @Nullable final String mapIdArg) {
        if (!requireEnabled(source)) {
            return 0;
        }
        final ServerLevel level = source.getLevel();
        final MapgenSavedData data = MapgenSavedData.get(level);
        final String mapId = resolveMapId(source, data, mapIdArg);
        if (mapId == null) {
            return 0;
        }
        // M-5 (v0.1.49 audit): protect landmark hulls across ALL maps, not just this one.
        final List<AABB> landmarkHulls = data.allLandmarkHulls();
        final List<PlacedNode> toClear = new ArrayList<>();
        for (final PlacedNode node : data.placedNodes(mapId)) {
            if (!node.landmark) {
                toClear.add(node);
            }
        }
        final List<BlockPos> seals = data.seals(mapId);
        if (toClear.isEmpty() && seals.isEmpty()) {
            source.sendSuccess(() -> Component.translatable("command.frontmine.mapgen.clear_empty"), false);
            return 1;
        }
        TemplatePlacer.enqueueClear(level, mapId, toClear, landmarkHulls, seals);
        source.sendSuccess(() -> Component.translatable("command.frontmine.mapgen.clear_started",
                toClear.size(), mapId), true);
        return 1;
    }

    // ------------------------------------------------------------------
    // Generation GUI shared entries (13.6 F6) — Creative-gated, hull-validated
    // ------------------------------------------------------------------

    /**
     * GUI PLAN: pure computation via the shared {@link #runPlan} entry (no world mutation, no hull
     * check needed). The sender's own command source carries feedback to the player's chat.
     */
    public static int runPlanForGui(final ServerPlayer sender, final long seed, final String mapId) {
        return runPlan(sender.createCommandSourceStack(), seed, -1, -1, -1, -1, mapId);
    }

    /**
     * GUI REGEN: validates the plan hull against spawn protection + world border BEFORE reusing the
     * shared {@link #runRegen} entry, so a Creative GUI user cannot grief protected areas. The seed is
     * resolved with the SAME fallback as {@code runRegen} (explicit → last plan → fresh) and passed
     * explicitly, so the validation preview and the actual regen compute the identical deterministic
     * plan. Landmark protection union + transfer/elevator finish passes are untouched (shared entry).
     */
    public static int runRegenForGui(final ServerPlayer sender, @Nullable final Long seedArg, final String mapId) {
        final ServerLevel level = sender.serverLevel();
        if (!PhysModServerConfig.isMapgenEnabled()) {
            sender.displayClientMessage(Component.translatable("command.frontmine.mapgen.disabled"), false);
            return 0;
        }
        final MapgenSavedData data = MapgenSavedData.get(level);
        if (!data.hasMap(mapId)) {
            sender.displayClientMessage(Component.translatable("command.frontmine.mapgen.map.not_found", mapId, mapId), false);
            return 0;
        }
        final TemplateLibrary lib = TemplateLibrary.get(level.getServer());
        final MapPlan lastPlan = data.lastPlan(mapId);
        final long seed = seedArg != null ? seedArg
                : lastPlan != null ? lastPlan.seed
                : level.getRandom().nextLong();
        final MapgenBudgets budgets = buildBudgets(data, mapId, -1, -1, -1, -1);
        final MapPlan preview = MapPlanner.plan(level, lib, data, mapId, budgets, seed, null);
        if (!preview.connected) {
            sender.displayClientMessage(Component.literal(preview.validationMessage == null ? "disconnected" : preview.validationMessage), false);
            return 0;
        }
        if (!planHullInteractable(level, sender, preview)) {
            sender.displayClientMessage(Component.translatable("command.frontmine.mapgen.library.place_protected"), false);
            return 0;
        }
        return runRegen(sender.createCommandSourceStack(), seed, mapId);
    }

    /**
     * GUI CLEAR: validates the to-clear hull (generated nodes + seals) against spawn protection +
     * world border BEFORE reusing the shared {@link #runClear} entry. Landmarks are never cleared
     * (union protection in the shared entry); this only guards the generated content's footprint.
     */
    public static int runClearForGui(final ServerPlayer sender, final String mapId) {
        final ServerLevel level = sender.serverLevel();
        if (!PhysModServerConfig.isMapgenEnabled()) {
            sender.displayClientMessage(Component.translatable("command.frontmine.mapgen.disabled"), false);
            return 0;
        }
        final MapgenSavedData data = MapgenSavedData.get(level);
        if (!data.hasMap(mapId)) {
            sender.displayClientMessage(Component.translatable("command.frontmine.mapgen.map.not_found", mapId, mapId), false);
            return 0;
        }
        AABB hull = null;
        for (final PlacedNode node : data.placedNodes(mapId)) {
            if (!node.landmark) {
                final AABB h = node.hull();
                hull = hull == null ? h : hull.minmax(h);
            }
        }
        for (final BlockPos p : data.seals(mapId)) {
            final AABB h = new AABB(p);
            hull = hull == null ? h : hull.minmax(h);
        }
        if (hull != null && !com.physmod.mapgen.network.C2SMapgenLibraryPacket.hullInteractable(level, sender, hull)) {
            sender.displayClientMessage(Component.translatable("command.frontmine.mapgen.library.place_protected"), false);
            return 0;
        }
        return runClear(sender.createCommandSourceStack(), mapId);
    }

    // ------------------------------------------------------------------
    // 13.9: Socket rules (/fm mapgen rule ...) & GUI wrapper
    // ------------------------------------------------------------------

    @Nullable
    private static String parseRuleMapOpt(final CommandSourceStack source, @Nullable final String opts) {
        final MapgenSavedData data = MapgenSavedData.get(source.getLevel());
        String mapId = data.activeMapId();
        if (opts != null && !opts.isBlank()) {
            for (final String tok : opts.trim().split("\\s+")) {
                if (tok.startsWith("map=")) {
                    mapId = MapTemplate.sanitizeId(tok.substring(4));
                } else {
                    source.sendFailure(Component.translatable("command.frontmine.mapgen.rule.bad_opt", tok));
                    return null;
                }
            }
        }
        if (!data.hasMap(mapId)) {
            source.sendFailure(Component.translatable("command.frontmine.mapgen.rule.map_not_found", mapId));
            return null;
        }
        return mapId;
    }

    private static int executeRuleList(final CommandContext<CommandSourceStack> ctx, @Nullable final String opts) {
        final CommandSourceStack source = ctx.getSource();
        final String mapId = parseRuleMapOpt(source, opts);
        if (mapId == null) {
            return 0;
        }
        final MapgenSavedData data = MapgenSavedData.get(source.getLevel());
        final MapProject project = data.project(mapId);
        final java.util.List<com.physmod.mapgen.model.SocketRule> rules =
                project == null ? java.util.List.of() : project.socketRules().rules();
        final boolean banSame = project != null && project.banSameTemplate();
        source.sendSuccess(() -> Component.translatable("command.frontmine.mapgen.rule.list_header",
                mapId, rules.size(), banSame ? "on" : "off"), false);
        if (rules.isEmpty()) {
            source.sendSuccess(() -> Component.translatable("command.frontmine.mapgen.rule.list_empty"), false);
            return 1;
        }
        for (final com.physmod.mapgen.model.SocketRule r : rules) {
            final String action = r.deny() ? "DENY" : "ALLOW";
            final String dir = r.directed() ? "directed" : "sym";
            source.sendSuccess(() -> Component.translatable("command.frontmine.mapgen.rule.list_line",
                    r.id(), r.source().format(), r.target().format(), action, dir, r.scope().format()), false);
        }
        return 1;
    }

    private static int executeRuleAdd(final CommandContext<CommandSourceStack> ctx, @Nullable final String opts) {
        final CommandSourceStack source = ctx.getSource();
        if (!requireEnabled(source)) {
            return 0;
        }
        final String rawSrc = StringArgumentType.getString(ctx, "source");
        final String rawTgt = StringArgumentType.getString(ctx, "target");
        final com.physmod.mapgen.model.SocketTagSelector src = com.physmod.mapgen.model.SocketTagSelector.parse(rawSrc);
        if (src == null) {
            source.sendFailure(Component.translatable("command.frontmine.mapgen.rule.bad_selector", rawSrc));
            return 0;
        }
        final com.physmod.mapgen.model.SocketTagSelector tgt = com.physmod.mapgen.model.SocketTagSelector.parse(rawTgt);
        if (tgt == null) {
            source.sendFailure(Component.translatable("command.frontmine.mapgen.rule.bad_selector", rawTgt));
            return 0;
        }
        final MapgenSavedData data = MapgenSavedData.get(source.getLevel());
        String mapId = data.activeMapId();
        boolean deny = false;
        boolean directed = false;
        String localZone = null;
        String fromZone = null;
        String toZone = null;
        String ruleId = "";
        if (opts != null && !opts.isBlank()) {
            for (final String tok : opts.trim().split("\\s+")) {
                if ("allow".equalsIgnoreCase(tok)) {
                    deny = false;
                } else if ("deny".equalsIgnoreCase(tok)) {
                    deny = true;
                } else if ("directed".equalsIgnoreCase(tok)) {
                    directed = true;
                } else if (tok.startsWith("local=")) {
                    localZone = tok.substring(6);
                } else if (tok.startsWith("from=")) {
                    fromZone = tok.substring(5);
                } else if (tok.startsWith("to=")) {
                    toZone = tok.substring(3);
                } else if (tok.startsWith("map=")) {
                    mapId = MapTemplate.sanitizeId(tok.substring(4));
                } else if (tok.startsWith("id=")) {
                    ruleId = tok.substring(3);
                } else {
                    source.sendFailure(Component.translatable("command.frontmine.mapgen.rule.bad_opt", tok));
                    return 0;
                }
            }
        }
        if (!data.hasMap(mapId)) {
            source.sendFailure(Component.translatable("command.frontmine.mapgen.rule.map_not_found", mapId));
            return 0;
        }
        final com.physmod.mapgen.model.SocketScope scope;
        if (localZone != null && (fromZone != null || toZone != null)) {
            source.sendFailure(Component.translatable("command.frontmine.mapgen.rule.bad_scope", "local+gate"));
            return 0;
        } else if (localZone != null) {
            scope = com.physmod.mapgen.model.SocketScope.local(localZone);
        } else if (fromZone != null || toZone != null) {
            if (fromZone == null || toZone == null) {
                source.sendFailure(Component.translatable("command.frontmine.mapgen.rule.bad_scope", "gate needs from= and to="));
                return 0;
            }
            scope = com.physmod.mapgen.model.SocketScope.gate(fromZone, toZone);
        } else {
            scope = com.physmod.mapgen.model.SocketScope.map();
        }
        return runRuleAddInternal(source, data, mapId, ruleId, src, tgt, deny, directed, scope);
    }

    private static int runRuleAddInternal(final CommandSourceStack source, final MapgenSavedData data,
                                          final String mapId, final String ruleId,
                                          final com.physmod.mapgen.model.SocketTagSelector src,
                                          final com.physmod.mapgen.model.SocketTagSelector tgt,
                                          final boolean deny, final boolean directed,
                                          final com.physmod.mapgen.model.SocketScope scope) {
        if (!scope.isValid()) {
            source.sendFailure(Component.translatable("command.frontmine.mapgen.rule.bad_scope", scope.format()));
            return 0;
        }
        final MapProject project = data.project(mapId);
        if (project == null) {
            source.sendFailure(Component.translatable("command.frontmine.mapgen.rule.map_not_found", mapId));
            return 0;
        }
        if (scope.isLocalOrGate()) {
            final java.util.Set<String> zones = project.zones();
            if (!zones.contains(scope.fromZone())) {
                source.sendFailure(Component.translatable("command.frontmine.mapgen.rule.bad_zone", scope.fromZone(), mapId));
                return 0;
            }
            if (scope.kind() == com.physmod.mapgen.model.SocketScope.Kind.GATE && !zones.contains(scope.toZone())) {
                source.sendFailure(Component.translatable("command.frontmine.mapgen.rule.bad_zone", scope.toZone(), mapId));
                return 0;
            }
        }
        if (project.socketRules().rules().size() >= com.physmod.mapgen.model.SocketRuleSet.MAX_RULES) {
            source.sendFailure(Component.translatable("command.frontmine.mapgen.rule.cap",
                    com.physmod.mapgen.model.SocketRuleSet.MAX_RULES));
            return 0;
        }
        final com.physmod.mapgen.model.SocketRule rule =
                new com.physmod.mapgen.model.SocketRule(ruleId, src, tgt, deny, directed, scope);
        if (!data.addSocketRule(mapId, rule)) {
            source.sendFailure(Component.translatable("command.frontmine.mapgen.rule.exists",
                    ruleId == null || ruleId.isEmpty() ? "<auto>" : ruleId));
            return 0;
        }
        final java.util.List<com.physmod.mapgen.model.SocketRule> all = project.socketRules().rules();
        final String addedId = all.isEmpty() ? rule.id() : all.get(all.size() - 1).id();
        source.sendSuccess(() -> Component.translatable("command.frontmine.mapgen.rule.added",
                addedId, src.format(), tgt.format(), deny ? "DENY" : "ALLOW", scope.format()), true);
        return 1;
    }

    private static int executeRuleRemove(final CommandContext<CommandSourceStack> ctx,
                                         final String ruleId, @Nullable final String opts) {
        final CommandSourceStack source = ctx.getSource();
        if (!requireEnabled(source)) {
            return 0;
        }
        final String mapId = parseRuleMapOpt(source, opts);
        if (mapId == null) {
            return 0;
        }
        final MapgenSavedData data = MapgenSavedData.get(source.getLevel());
        if (!data.removeSocketRule(mapId, ruleId)) {
            source.sendFailure(Component.translatable("command.frontmine.mapgen.rule.not_found", ruleId, mapId));
            return 0;
        }
        source.sendSuccess(() -> Component.translatable("command.frontmine.mapgen.rule.removed", ruleId, mapId), true);
        return 1;
    }

    private static int executeRuleClear(final CommandContext<CommandSourceStack> ctx, @Nullable final String opts) {
        final CommandSourceStack source = ctx.getSource();
        if (!requireEnabled(source)) {
            return 0;
        }
        final String mapId = parseRuleMapOpt(source, opts);
        if (mapId == null) {
            return 0;
        }
        final MapgenSavedData data = MapgenSavedData.get(source.getLevel());
        final int removed = data.clearSocketRules(mapId);
        source.sendSuccess(() -> Component.translatable("command.frontmine.mapgen.rule.cleared", removed, mapId), true);
        return 1;
    }

    private static int executeRuleBanSame(final CommandContext<CommandSourceStack> ctx,
                                          final String state, @Nullable final String opts) {
        final CommandSourceStack source = ctx.getSource();
        if (!requireEnabled(source)) {
            return 0;
        }
        final boolean ban;
        if ("on".equalsIgnoreCase(state) || "true".equalsIgnoreCase(state)) {
            ban = true;
        } else if ("off".equalsIgnoreCase(state) || "false".equalsIgnoreCase(state)) {
            ban = false;
        } else {
            source.sendFailure(Component.translatable("command.frontmine.mapgen.rule.bad_opt", state));
            return 0;
        }
        final String mapId = parseRuleMapOpt(source, opts);
        if (mapId == null) {
            return 0;
        }
        final MapgenSavedData data = MapgenSavedData.get(source.getLevel());
        data.setBanSameTemplate(mapId, ban);
        source.sendSuccess(() -> Component.translatable("command.frontmine.mapgen.rule.duplicate_set",
                mapId, ban ? "on" : "off"), true);
        return 1;
    }

    private static int executeRuleTest(final CommandContext<CommandSourceStack> ctx, @Nullable final String opts) {
        final CommandSourceStack source = ctx.getSource();
        if (!requireEnabled(source)) {
            return 0;
        }
        final String rawSrc = StringArgumentType.getString(ctx, "source");
        final String rawTgt = StringArgumentType.getString(ctx, "target");
        final com.physmod.mapgen.model.SocketTagSelector srcSel = com.physmod.mapgen.model.SocketTagSelector.parse(rawSrc);
        final com.physmod.mapgen.model.SocketTagSelector tgtSel = com.physmod.mapgen.model.SocketTagSelector.parse(rawTgt);
        if (srcSel == null || tgtSel == null) {
            source.sendFailure(Component.translatable("command.frontmine.mapgen.rule.bad_selector",
                    srcSel == null ? rawSrc : rawTgt));
            return 0;
        }
        final MapgenSavedData data = MapgenSavedData.get(source.getLevel());
        String mapId = data.activeMapId();
        String tagA = "";
        String tagB = "";
        String typeA = "room_door";
        String typeB = "room_door";
        String zoneA = "core";
        String zoneB = "core";
        if (opts != null && !opts.isBlank()) {
            for (final String tok : opts.trim().split("\\s+")) {
                if (tok.startsWith("tagA=")) tagA = tok.substring(5);
                else if (tok.startsWith("tagB=")) tagB = tok.substring(5);
                else if (tok.startsWith("typeA=")) typeA = tok.substring(6);
                else if (tok.startsWith("typeB=")) typeB = tok.substring(6);
                else if (tok.startsWith("zoneA=")) zoneA = tok.substring(6);
                else if (tok.startsWith("zoneB=")) zoneB = tok.substring(6);
                else if (tok.startsWith("map=")) mapId = MapTemplate.sanitizeId(tok.substring(4));
                else {
                    source.sendFailure(Component.translatable("command.frontmine.mapgen.rule.bad_opt", tok));
                    return 0;
                }
            }
        }
        if (!data.hasMap(mapId)) {
            source.sendFailure(Component.translatable("command.frontmine.mapgen.rule.map_not_found", mapId));
            return 0;
        }
        final MapProject project = data.project(mapId);
        final TemplateConnector a = new TemplateConnector(0, 0, 0, net.minecraft.core.Direction.NORTH, typeA, zoneA, 0, null, tagA);
        final TemplateConnector b = new TemplateConnector(0, 0, 0, net.minecraft.core.Direction.SOUTH, typeB, zoneB, 0, null, tagB);
        final boolean legacy = com.physmod.mapgen.gen.ConnectorMatcher.compatible(a, b);
        final com.physmod.mapgen.gen.SocketRuleEngine.Verdict v =
                com.physmod.mapgen.gen.SocketRuleEngine.verdict(
                        project == null ? null : project.socketRules(),
                        project != null && project.banSameTemplate(),
                        "tpl_a", "tpl_b",
                        net.minecraft.core.Direction.NORTH, net.minecraft.core.Direction.SOUTH,
                        a, b, zoneA, zoneB);
        final String ruleInfo = v.ruleId() == null ? v.reason().name() : (v.reason().name() + ":" + v.ruleId());
        final String fZoneA = zoneA;
        final String fZoneB = zoneB;
        source.sendSuccess(() -> Component.translatable("command.frontmine.mapgen.rule.test_result",
                ruleInfo, String.valueOf(v.compatible()), String.valueOf(legacy), fZoneA, fZoneB), false);
        return 1;
    }

    /** GUI wrapper invoked by {@code C2SMapgenSocketRulePacket} (Creative/cooldown already verified). */
    public static int runSocketRuleForGui(final ServerPlayer sender, final int action,
                                          final String mapId, final String ruleId,
                                          final String source, final String target,
                                          final boolean deny, final boolean directed,
                                          final String scopeKind, final String fromZone,
                                          final String toZone, final boolean banSameTemplate) {
        final CommandSourceStack stack = sender.createCommandSourceStack();
        final MapgenSavedData data = MapgenSavedData.get(sender.serverLevel());
        if (!data.hasMap(mapId)) {
            stack.sendFailure(Component.translatable("command.frontmine.mapgen.rule.map_not_found", mapId));
            return 0;
        }
        return switch (action) {
            case com.physmod.mapgen.network.C2SMapgenSocketRulePacket.ACTION_UPSERT -> {
                final com.physmod.mapgen.model.SocketTagSelector src =
                        com.physmod.mapgen.model.SocketTagSelector.parse(source);
                if (src == null) {
                    stack.sendFailure(Component.translatable("command.frontmine.mapgen.rule.bad_selector", source));
                    yield 0;
                }
                final com.physmod.mapgen.model.SocketTagSelector tgt =
                        com.physmod.mapgen.model.SocketTagSelector.parse(target);
                if (tgt == null) {
                    stack.sendFailure(Component.translatable("command.frontmine.mapgen.rule.bad_selector", target));
                    yield 0;
                }
                final com.physmod.mapgen.model.SocketScope scope = switch (scopeKind) {
                    case "local" -> com.physmod.mapgen.model.SocketScope.local(fromZone);
                    case "gate" -> com.physmod.mapgen.model.SocketScope.gate(fromZone, toZone);
                    default -> com.physmod.mapgen.model.SocketScope.map();
                };
                yield runRuleAddInternal(stack, data, mapId, ruleId == null ? "" : ruleId,
                        src, tgt, deny, directed, scope);
            }
            case com.physmod.mapgen.network.C2SMapgenSocketRulePacket.ACTION_REMOVE -> {
                if (!data.removeSocketRule(mapId, ruleId)) {
                    stack.sendFailure(Component.translatable("command.frontmine.mapgen.rule.not_found", ruleId, mapId));
                    yield 0;
                }
                stack.sendSuccess(() -> Component.translatable("command.frontmine.mapgen.rule.removed", ruleId, mapId), true);
                yield 1;
            }
            case com.physmod.mapgen.network.C2SMapgenSocketRulePacket.ACTION_CLEAR -> {
                final int removed = data.clearSocketRules(mapId);
                stack.sendSuccess(() -> Component.translatable("command.frontmine.mapgen.rule.cleared", removed, mapId), true);
                yield 1;
            }
            case com.physmod.mapgen.network.C2SMapgenSocketRulePacket.ACTION_SET_BAN_SAME -> {
                data.setBanSameTemplate(mapId, banSameTemplate);
                stack.sendSuccess(() -> Component.translatable("command.frontmine.mapgen.rule.duplicate_set",
                        mapId, banSameTemplate ? "on" : "off"), true);
                yield 1;
            }
            default -> 0;
        };
    }

    /**
     * Union hull of every plan node + cap plug, validated with the SAME 8-corner + nearest-to-spawn
     * {@code mayInteract} logic as library GUI placement (covers spawn protection + world border).
     */
    private static boolean planHullInteractable(final ServerLevel level, final ServerPlayer sender, final MapPlan plan) {
        AABB hull = null;
        for (final PlacedNode node : plan.nodes) {
            final AABB h = node.hull();
            hull = hull == null ? h : hull.minmax(h);
        }
        for (final MapPlan.Cap cap : plan.caps) {
            final AABB h = new AABB(cap.pos());
            hull = hull == null ? h : hull.minmax(h);
        }
        return hull == null || com.physmod.mapgen.network.C2SMapgenLibraryPacket.hullInteractable(level, sender, hull);
    }

    // ------------------------------------------------------------------
    // 13.8: generation GUI control-center wrappers (map CRUD / landmarks / zone rules)
    // ------------------------------------------------------------------

    /** GUI MAP CREATE: the SAME logic as {@code /fm mapgen create} (sanitize / exists / cap feedback). */
    public static int runMapCreateForGui(final ServerPlayer sender, final String rawId) {
        return mapCreateCore(sender.createCommandSourceStack(), rawId);
    }

    /** GUI MAP USE: the SAME logic as {@code /fm mapgen use} (never auto-creates). */
    public static int runMapUseForGui(final ServerPlayer sender, final String rawId) {
        return mapUseCore(sender.createCommandSourceStack(), rawId);
    }

    /**
     * GUI MAP DELETE: the SAME logic as {@code /fm mapgen delete} — refuses the ACTIVE map, moves the
     * deleted map's landmark hulls into the dimension graveyard (permanent protection) and enqueues
     * the tick-spread clear of non-landmark nodes + seals.
     */
    public static int runMapDeleteForGui(final ServerPlayer sender, final String rawId) {
        return mapDeleteCore(sender.createCommandSourceStack(), rawId);
    }

    /**
     * GUI LANDMARK ADD (13.8): registers a LANDMARK-role library template at a SERVER-resolved position
     * (the block the player looks at, fallback feet — the client never supplies coordinates). Validates
     * template existence + LANDMARK role + loaded chunk + {@code mayInteract} + the transformed footprint
     * hull (spawn protection / world border) BEFORE reusing the command path's record construction
     * ({@link LandmarkRecord} + {@link MapgenSavedData#addLandmark(String, LandmarkRecord)}). The landmark
     * is placed first by regen and never cleared; rotation/mirror come sanitized from the packet handler.
     */
    public static int runLandmarkAddForGui(final ServerPlayer sender, final String mapId, final String templateId,
                                           @Nullable final String nameArg, final int rotDeg, final String mirrorArg) {
        // M-1 (13.8 audit): landmarks are part of mapgen state — gate like regen/clear.
        if (!PhysModServerConfig.isMapgenEnabled()) {
            sender.displayClientMessage(Component.translatable("command.frontmine.mapgen.disabled"), false);
            return 0;
        }
        final ServerLevel level = sender.serverLevel();
        // L-1 (13.8 audit): explicit map existence guard (never rely on addLandmark's no-op).
        if (!MapgenSavedData.get(level).hasMap(mapId)) {
            sender.displayClientMessage(Component.translatable("command.frontmine.mapgen.map.not_found", mapId, mapId), false);
            return 0;
        }
        final String id = MapTemplate.sanitizeId(templateId);
        final TemplateLibrary lib = TemplateLibrary.get(level.getServer());
        final MapTemplate tpl = lib.loadTemplate(id);
        if (tpl == null) {
            sender.displayClientMessage(Component.translatable("command.frontmine.mapgen.template.not_found", id), false);
            return 0;
        }
        if (tpl.role() != TemplateRole.LANDMARK) {
            sender.displayClientMessage(Component.translatable("command.frontmine.mapgen.gen.landmark_role", id), false);
            return 0;
        }
        final Mirror mirror = parseMirror(mirrorArg);
        if (mirror == null) {
            sender.displayClientMessage(Component.translatable("command.frontmine.mapgen.bad_mirror", mirrorArg), false);
            return 0;
        }
        final Rotation rotation = rotationFromDegrees(rotDeg);
        // Server-side pick (same convention as library GUI placement); the client sends NO coordinates.
        final net.minecraft.world.phys.HitResult hit = sender.pick(96.0d, 0.0f, false);
        final BlockPos pos = hit.getType() == net.minecraft.world.phys.HitResult.Type.BLOCK
                ? ((net.minecraft.world.phys.BlockHitResult) hit).getBlockPos() : sender.blockPosition();
        if (!level.isLoaded(pos)) {
            sender.displayClientMessage(Component.translatable("command.frontmine.mapgen.library.place_unloaded"), false);
            return 0;
        }
        if (!level.mayInteract(sender, pos)) {
            sender.displayClientMessage(Component.translatable("command.frontmine.mapgen.library.place_protected"), false);
            return 0;
        }
        // pos is the ROOT (anchor) position; the placement origin derives from the template rootOffset.
        final BlockPos origin = pos.subtract(
                com.physmod.mapgen.MapgenTransform.transformBlockPos(tpl.rootOffset(), rotation, mirror));
        final AABB hull = com.physmod.mapgen.MapgenTransform.aabb(tpl.footprintBox(), rotation, mirror).move(origin);
        if (!com.physmod.mapgen.network.C2SMapgenLibraryPacket.hullInteractable(level, sender, hull)) {
            sender.displayClientMessage(Component.translatable("command.frontmine.mapgen.library.place_protected"), false);
            return 0;
        }
        String name = nameArg == null ? "" : nameArg.trim();
        if (name.isEmpty()) {
            name = id;
        }
        if (name.length() > StructureAnchorBlockEntity.MAX_NAME_LEN) {
            sender.displayClientMessage(Component.translatable("command.frontmine.mapgen.landmark.bad_name", name), false);
            return 0;
        }
        final MapgenSavedData data = MapgenSavedData.get(level);
        final LandmarkRecord rec = new LandmarkRecord(name, id, pos, rotation, mirror, tpl.zoneGroup());
        if (!data.addLandmark(mapId, rec)) {
            sender.displayClientMessage(Component.translatable("command.frontmine.mapgen.landmark_cap"), false);
            return 0;
        }
        sender.displayClientMessage(Component.translatable("command.frontmine.mapgen.landmark_added",
                name, id, pos.getX(), pos.getY(), pos.getZ()), false);
        return 1;
    }

    /** GUI LANDMARK REMOVE: the SAME registry mutator as {@code /fm mapgen landmark remove} (exact name). */
    public static int runLandmarkRemoveForGui(final ServerPlayer sender, final String mapId, final String name) {
        // M-1 (13.8 audit): same mapgen-enabled gate as landmark add/regen/clear.
        if (!PhysModServerConfig.isMapgenEnabled()) {
            sender.displayClientMessage(Component.translatable("command.frontmine.mapgen.disabled"), false);
            return 0;
        }
        final String clean = name == null ? "" : name.trim();
        final MapgenSavedData data = MapgenSavedData.get(sender.serverLevel());
        if (clean.isEmpty() || clean.length() > StructureAnchorBlockEntity.MAX_NAME_LEN
                || data.removeLandmark(mapId, clean) == null) {
            sender.displayClientMessage(Component.translatable("command.frontmine.mapgen.landmark_not_found", name), false);
            return 0;
        }
        sender.displayClientMessage(Component.translatable("command.frontmine.mapgen.landmark_removed", clean), false);
        return 1;
    }

    /**
     * GUI ZONE ALLOW (13.8): add ({@code remove=false}) or remove-one ({@code remove=true}) a whitelist
     * entry through the sanctioned {@link MapProject#allowTemplate} mutator. {@code MapProject} has no
     * remove-single API, so removal rebuilds the whitelist in ONE server-thread transaction: snapshot →
     * clear ({@code *}) → re-add the rest; any failure restores the original set. {@code templateId "*"}
     * (clear-all) is handled by the caller via the plain add path.
     */
    public static boolean runZoneAllowRemoveForGui(final ServerPlayer sender, final String mapId, final String zone,
                                                   final String templateId) {
        final MapgenSavedData data = MapgenSavedData.get(sender.serverLevel());
        final MapProject p = data.project(mapId);
        final String tpl = MapTemplate.sanitizeId(templateId);
        if (p == null || tpl.isEmpty() || !p.allowedTemplates(zone).contains(tpl)) {
            return false;
        }
        final List<String> original = new ArrayList<>(p.allowedTemplates(zone));
        if (!data.allowZoneTemplate(mapId, zone, "*")) {
            return false;
        }
        boolean ok = true;
        for (final String t : original) {
            if (!t.equals(tpl) && !data.allowZoneTemplate(mapId, zone, t)) {
                ok = false;
                break;
            }
        }
        if (!ok) {
            // Restore the snapshot (best-effort; the zone already exists so re-adds cannot hit the zone cap).
            data.allowZoneTemplate(mapId, zone, "*");
            for (final String t : original) {
                data.allowZoneTemplate(mapId, zone, t);
            }
            return false;
        }
        return true;
    }

    // ------------------------------------------------------------------
    // List / info / preview (scoped)
    // ------------------------------------------------------------------

    private static int executeList(final CommandContext<CommandSourceStack> ctx, @Nullable final String mapIdArg) {
        final CommandSourceStack source = ctx.getSource();
        final MapgenSavedData data = MapgenSavedData.get(source.getLevel());
        final String mapId = resolveMapId(source, data, mapIdArg);
        if (mapId == null) {
            return 0;
        }
        source.sendSuccess(() -> Component.translatable("command.frontmine.mapgen.list_header",
                mapId, data.placedNodes(mapId).size(), data.landmarks(mapId).size()), false);
        for (final PlacedNode node : data.placedNodes(mapId)) {
            source.sendSuccess(() -> Component.translatable("command.frontmine.mapgen.list_node",
                    node.templateId, node.pos.getX(), node.pos.getY(), node.pos.getZ(),
                    node.role.serialName(), node.zone, node.landmark ? "landmark" : "generated"), false);
        }
        return 1;
    }

    private static int executeInfo(final CommandContext<CommandSourceStack> ctx, @Nullable final String mapIdArg) {
        final CommandSourceStack source = ctx.getSource();
        final MapgenSavedData data = MapgenSavedData.get(source.getLevel());
        final String mapId = resolveMapId(source, data, mapIdArg);
        if (mapId == null) {
            return 0;
        }
        final MapPlan plan = data.lastPlan(mapId);
        if (plan == null) {
            source.sendFailure(Component.translatable("command.frontmine.mapgen.no_plan"));
            return 0;
        }
        sendPlanSummary(source, plan, TemplateLibrary.get(source.getServer()), null, true);
        return 1;
    }

    private static int executePreview(final CommandContext<CommandSourceStack> ctx, @Nullable final String mapIdArg) {
        final CommandSourceStack source = ctx.getSource();
        final MapgenSavedData data = MapgenSavedData.get(source.getLevel());
        final String mapId = resolveMapId(source, data, mapIdArg);
        if (mapId == null) {
            return 0;
        }
        final MapPlan plan = data.lastPlan(mapId);
        if (plan == null) {
            source.sendFailure(Component.translatable("command.frontmine.mapgen.no_plan"));
            return 0;
        }
        // Simple, dedicated-server-safe preview: chat summary + actionbar headline (no client renderer).
        sendPlanSummary(source, plan, TemplateLibrary.get(source.getServer()), null, true);
        if (source.getEntity() instanceof ServerPlayer player) {
            player.displayClientMessage(Component.translatable("command.frontmine.mapgen.preview_actionbar",
                    plan.nodes.size(), plan.edges.size(), plan.connected ? "ok" : "FAIL"), true);
        }
        return 1;
    }

    /**
     * Plan headline + bbox, then dock diagnostics when growth stalled (0 edges) or on the full
     * info/preview report: the encoded {@code validationMessage} hint + counters, live
     * {@link MapPlanner.DockStats} when available, and the deterministic library report.
     */
    private static void sendPlanSummary(final CommandSourceStack source, final MapPlan plan,
                                        final TemplateLibrary lib, @Nullable final MapPlanner.DockStats stats,
                                        final boolean fullDiagnostics) {
        final AABB bb = plan.boundingBox;
        source.sendSuccess(() -> Component.translatable("command.frontmine.mapgen.plan_summary",
                plan.seed, plan.nodes.size(), plan.landmarkCount(), plan.edges.size(), plan.caps.size(),
                plan.totalBlocks, plan.connected ? "ok" : "FAIL"), false);
        if (bb != null) {
            source.sendSuccess(() -> Component.translatable("command.frontmine.mapgen.plan_bbox",
                    fmt(bb.minX), fmt(bb.minY), fmt(bb.minZ), fmt(bb.maxX), fmt(bb.maxY), fmt(bb.maxZ)), false);
        }
        if (!plan.connected || plan.edges.isEmpty()) {
            sendValidationDiagnostics(source, plan, stats);
        }
        if (fullDiagnostics || plan.edges.isEmpty()) {
            sendLibraryDiagnostics(source, lib);
        }
    }

    /**
     * Decodes the planner's {@code validationMessage}: either an encoded diagnosis
     * ({@code <langKey>|pairs=N|attempts=N|...} — translate the key, format the counters via
     * {@code diag.stats}) or a plain status ({@code no_landmarks}/{@code empty}/disconnected).
     * Live {@link MapPlanner.DockStats} supplement a stalled plan without an encoded message.
     */
    private static void sendValidationDiagnostics(final CommandSourceStack source, final MapPlan plan,
                                                  @Nullable final MapPlanner.DockStats stats) {
        for (final Component line : validationDiagnosticComponents(plan.validationMessage, stats, plan.edges.isEmpty())) {
            source.sendSuccess(() -> line, false);
        }
    }

    /**
     * 13.6 F5: shared, pure decoder of the planner's {@code validationMessage} into renderable lines —
     * reused by the command ({@link #sendValidationDiagnostics}) AND the generation GUI (via the S2C
     * snapshot's raw message). Either an encoded diagnosis ({@code <langKey>|pairs=N|attempts=N|...} —
     * translate the key, format the counters via {@code diag.stats}) or a plain status
     * ({@code no_landmarks}/{@code empty}/disconnected). Live {@link MapPlanner.DockStats} supplement a
     * stalled plan without an encoded message. No side effects, no RNG.
     */
    public static List<Component> validationDiagnosticComponents(@Nullable final String message,
                                                                 @Nullable final MapPlanner.DockStats stats,
                                                                 final boolean edgesEmpty) {
        final List<Component> out = new ArrayList<>();
        final String msg = message == null ? "" : message;
        boolean statsShown = false;
        if (msg.startsWith("command.frontmine.")) {
            final String[] parts = msg.split("\\|");
            out.add(Component.translatable(parts[0]).withStyle(ChatFormatting.YELLOW));
            int attempts = 0, docked = 0, canDock = 0, collision = 0, budget = 0, zone = 0, noCand = 0, rooms = 0, quota = 0;
            for (int i = 1; i < parts.length; i++) {
                final int eq = parts[i].indexOf('=');
                if (eq <= 0) {
                    continue;
                }
                final int v;
                try {
                    v = Integer.parseInt(parts[i].substring(eq + 1));
                } catch (final NumberFormatException e) {
                    continue;
                }
                switch (parts[i].substring(0, eq)) {
                    case "attempts" -> attempts = v;
                    case "docked" -> docked = v;
                    case "canDock" -> canDock = v;
                    case "collision" -> collision = v;
                    case "budget" -> budget = v;
                    case "zone" -> zone = v;
                    case "noCand" -> noCand = v;
                    case "rooms" -> rooms = v;
                    case "quota" -> quota = v;
                    default -> {
                    }
                }
            }
            out.add(Component.translatable("command.frontmine.mapgen.diag.stats",
                    attempts, docked, canDock, collision, budget, zone, noCand, rooms, quota));
            statsShown = true;
        } else if (!msg.isEmpty() && !"ok".equals(msg)) {
            out.add(Component.literal(msg));
        }
        if (!statsShown && stats != null && edgesEmpty) {
            out.add(Component.translatable("command.frontmine.mapgen.diag.stats",
                    stats.attempts, stats.docked, stats.canDock, stats.collision, stats.budget,
                    stats.zone, stats.noCand, stats.rooms, stats.quota));
        }
        return out;
    }

    /** Deterministic per-template connector report ({@code diagnoseLibrary}) — why growth can/cannot dock. */
    private static void sendLibraryDiagnostics(final CommandSourceStack source, final TemplateLibrary lib) {
        final MapPlanner.LibraryReport report = MapPlanner.diagnoseLibrary(lib);
        source.sendSuccess(() -> Component.translatable("command.frontmine.mapgen.diag.header"), false);
        source.sendSuccess(() -> Component.translatable("command.frontmine.mapgen.diag.pairs",
                report.compatiblePairs()), false);
        for (final MapPlanner.TemplateReport t : report.templates()) {
            source.sendSuccess(() -> Component.translatable("command.frontmine.mapgen.diag.template",
                    t.id(), t.role(), t.zone().isEmpty() ? "-" : t.zone(), t.compatibleCandidates()), false);
            for (final MapPlanner.ConnectorInfo c : t.connectors()) {
                source.sendSuccess(() -> Component.translatable("command.frontmine.mapgen.diag.connector",
                        c.index(), c.type().isEmpty() ? "-" : c.type(), c.zone().isEmpty() ? "-" : c.zone(),
                        c.direction(), c.verticalLocked() ? "vertical-locked" : c.aligned() ? "aligned" : "rollable"), false);
            }
        }
    }

    // ------------------------------------------------------------------
    // Landmarks (register into the ACTIVE map; list/remove accept a map override)
    // ------------------------------------------------------------------

    private static int executeLandmarkAdd(final CommandContext<CommandSourceStack> ctx, final int rotDeg, final String mirrorArg) {
        final CommandSourceStack source = ctx.getSource();
        final ServerLevel level = source.getLevel();
        final String name = StringArgumentType.getString(ctx, "name");
        final String templateId = StringArgumentType.getString(ctx, "template");
        final TemplateLibrary lib = TemplateLibrary.get(level.getServer());
        if (!lib.exists(templateId)) {
            source.sendFailure(Component.translatable("command.frontmine.mapgen.template.not_found", templateId));
            return 0;
        }
        final BlockPos pos = loadedPos(ctx, "pos");
        if (pos == null) {
            return 0;
        }
        final Mirror mirror = parseMirror(mirrorArg);
        if (mirror == null) {
            source.sendFailure(Component.translatable("command.frontmine.mapgen.bad_mirror", mirrorArg));
            return 0;
        }
        final MapTemplate tpl = lib.loadTemplate(templateId);
        final String zone = tpl != null ? tpl.zoneGroup() : "";
        final LandmarkRecord rec = new LandmarkRecord(name, MapTemplate.sanitizeId(templateId), pos,
                rotationFromDegrees(rotDeg), mirror, zone);
        if (!MapgenSavedData.get(level).addLandmark(rec)) {
            source.sendFailure(Component.translatable("command.frontmine.mapgen.landmark_cap"));
            return 0;
        }
        source.sendSuccess(() -> Component.translatable("command.frontmine.mapgen.landmark_added",
                name, templateId, pos.getX(), pos.getY(), pos.getZ()), true);
        return 1;
    }

    /**
     * Registers an EXISTING in-world captured structure as an active landmark of the ACTIVE map:
     * the anchor must exist, have role LANDMARK and a captured template link. Rotation is derived
     * from the FACING delta since capture; the build is protected from regen/clear afterwards.
     */
    private static int executeLandmarkAddAnchor(final CommandContext<CommandSourceStack> ctx,
                                                @Nullable final String nameArg) {
        final CommandSourceStack source = ctx.getSource();
        final ServerLevel level = source.getLevel();
        final BlockPos pos = loadedPos(ctx, "anchorPos");
        if (pos == null) {
            return 0;
        }
        if (!(level.getBlockEntity(pos) instanceof StructureAnchorBlockEntity anchor)) {
            source.sendFailure(Component.translatable("command.frontmine.mapgen.captureanchor.no_anchor",
                    pos.getX(), pos.getY(), pos.getZ()));
            return 0;
        }
        final AnchorLandmarks.Result result = AnchorLandmarks.register(level, anchor, nameArg);
        if (!result.ok()) {
            source.sendFailure(result.message());
            return 0;
        }
        source.sendSuccess(() -> result.message(), true);
        return 1;
    }

    private static int executeLandmarkRemove(final CommandContext<CommandSourceStack> ctx, final String name,
                                             @Nullable final String mapIdArg) {
        final CommandSourceStack source = ctx.getSource();
        final MapgenSavedData data = MapgenSavedData.get(source.getLevel());
        final String mapId = resolveMapId(source, data, mapIdArg);
        if (mapId == null) {
            return 0;
        }
        if (data.removeLandmark(mapId, name) == null) {
            source.sendFailure(Component.translatable("command.frontmine.mapgen.landmark_not_found", name));
            return 0;
        }
        source.sendSuccess(() -> Component.translatable("command.frontmine.mapgen.landmark_removed", name), true);
        return 1;
    }

    private static int executeLandmarkList(final CommandContext<CommandSourceStack> ctx, @Nullable final String mapIdArg) {
        final CommandSourceStack source = ctx.getSource();
        final MapgenSavedData data = MapgenSavedData.get(source.getLevel());
        final String mapId = resolveMapId(source, data, mapIdArg);
        if (mapId == null) {
            return 0;
        }
        source.sendSuccess(() -> Component.translatable("command.frontmine.mapgen.landmark.list_header",
                mapId, data.landmarks(mapId).size()), false);
        for (final LandmarkRecord rec : data.landmarks(mapId)) {
            final BlockPos src = rec.sourceAnchor();
            final String anchorStr = src == null ? "-" : "(" + src.getX() + ", " + src.getY() + ", " + src.getZ() + ")";
            source.sendSuccess(() -> Component.translatable("command.frontmine.mapgen.landmark.list_entry",
                    rec.name(), rec.templateId(), rec.pos().getX(), rec.pos().getY(), rec.pos().getZ(),
                    rec.rotation().ordinal() * 90, rec.mirror().getSerializedName(), anchorStr), false);
        }
        return 1;
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    /** Resolves the per-invocation map: explicit override (must exist) or the active map. */
    @Nullable
    private static String resolveMapId(final CommandSourceStack source, final MapgenSavedData data,
                                       @Nullable final String mapIdArg) {
        if (mapIdArg == null || mapIdArg.isBlank()) {
            return data.activeMapId();
        }
        final String id = MapgenSavedData.sanitizeMapId(mapIdArg);
        if (id.isEmpty() || !data.hasMap(id)) {
            source.sendFailure(Component.translatable("command.frontmine.mapgen.map.not_found", mapIdArg, mapIdArg));
            return null;
        }
        return id;
    }

    private static MapgenBudgets buildBudgets(final MapgenSavedData data, final String mapId, final int maxRooms,
                                              final int maxBlocks, final int maxRadius, final int loopEdges) {
        // M-3: the live SERVER config is the base. Persisted budgets of THIS map override it only when
        // explicitly set (setBudgets); otherwise the default-constructed persisted copy would shadow the
        // config and make maxRooms/maxBlocks/maxRadius/loopEdges unreachable. Per-run command args win over both.
        final MapgenBudgets b = new MapgenBudgets();
        b.maxRooms = PhysModServerConfig.getMapgenMaxRooms();
        b.maxBlocks = PhysModServerConfig.getMapgenMaxBlocks();
        b.maxRadius = PhysModServerConfig.getMapgenMaxRadius();
        b.loopEdges = PhysModServerConfig.getMapgenLoopEdges();
        final MapgenBudgets persisted = data.budgets(mapId);
        if (data.hasExplicitBudgets(mapId)) {
            b.maxRooms = persisted.maxRooms;
            b.maxBlocks = persisted.maxBlocks;
            b.maxRadius = persisted.maxRadius;
            b.loopEdges = persisted.loopEdges;
        }
        // Hard bounding box / per-zone bounds are carried over whenever present (independent of the caps).
        b.boundingBox = persisted.boundingBox;
        b.perZoneBounds.putAll(persisted.perZoneBounds);
        // A2 (batch-2): per-zone room/block caps carry over too (deep copy — planner reads only).
        for (final Map.Entry<String, MapgenBudgets.ZoneBudget> e : persisted.perZoneBudgets.entrySet()) {
            b.perZoneBudgets.put(e.getKey(), e.getValue().copy());
        }
        b.maxRooms = maxRooms > 0 ? maxRooms : b.maxRooms;
        b.maxBlocks = maxBlocks > 0 ? maxBlocks : b.maxBlocks;
        b.maxRadius = maxRadius > 0 ? maxRadius : b.maxRadius;
        b.loopEdges = loopEdges >= 0 ? loopEdges : b.loopEdges;
        return b;
    }

    private static boolean requireEnabled(final CommandSourceStack source) {
        if (!PhysModServerConfig.isMapgenEnabled()) {
            source.sendFailure(Component.translatable("command.frontmine.mapgen.disabled"));
            return false;
        }
        return true;
    }

    @Nullable
    private static BlockPos loadedPos(final CommandContext<CommandSourceStack> ctx, final String name) {
        try {
            return BlockPosArgument.getLoadedBlockPos(ctx, name);
        } catch (final com.mojang.brigadier.exceptions.CommandSyntaxException e) {
            ctx.getSource().sendFailure(Component.literal(e.getMessage()));
            return null;
        }
    }

    private static Rotation rotationFromDegrees(final int deg) {
        final int steps = Math.floorMod(deg / 90, 4);
        return Rotation.values()[steps];
    }

    @Nullable
    private static Mirror parseMirror(final String arg) {
        if (arg == null) {
            return Mirror.NONE;
        }
        return switch (arg.toLowerCase(Locale.ROOT)) {
            case "none" -> Mirror.NONE;
            case "left_right", "lr" -> Mirror.LEFT_RIGHT;
            case "front_back", "fb" -> Mirror.FRONT_BACK;
            default -> null;
        };
    }

    private static String fmt(final double v) {
        return String.format(Locale.ROOT, "%.1f", v);
    }
}