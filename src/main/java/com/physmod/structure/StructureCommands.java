package com.physmod.structure;

import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
import com.physmod.util.EditorPermissions;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.arguments.coordinates.BlockPosArgument;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.phys.AABB;
import org.jetbrains.annotations.Nullable;

import java.util.Locale;

/**
 * Mapgen 13.1 anchor metadata commands (OP level 2), attached to the {@code /frontmine} ({@code /fm})
 * root:
 * <pre>
 *   /fm anchor &lt;pos&gt; role &lt;root|landmark&gt;
 *   /fm anchor &lt;pos&gt; tplrole &lt;room|corridor|stair|shaft|gate|dead_end|landmark&gt;
 *   /fm anchor &lt;pos&gt; connector add &lt;dir&gt; &lt;type&gt; &lt;zone&gt; [joint] [target]
 *   /fm anchor &lt;pos&gt; connector remove &lt;idx&gt;
 *   /fm anchor &lt;pos&gt; landmark &lt;name&gt;
 *   /fm anchor &lt;pos&gt; zone &lt;zone&gt;
 *   /fm anchor &lt;pos&gt; bounds clear
 *   /fm anchor &lt;pos&gt; list|info
 * </pre>
 * {@code dir} accepts down/up/north/south/west/east (case-insensitive) or the ordinal 0-5;
 * {@code joint} is 0 (ROLLABLE) or 1 (ALIGNED); connector offsets default to (0,0,0) and are
 * edited in the GUI. All mutations are server-side with caps + validation inside the BE.
 */
public final class StructureCommands {

    private StructureCommands() {
    }

    public static LiteralArgumentBuilder<CommandSourceStack> build() {
        return Commands.literal("anchor")
                .requires(EditorPermissions::canRunEditorCommand)
                .then(Commands.argument("pos", BlockPosArgument.blockPos())
                        // role root|landmark
                        .then(Commands.literal("role")
                                .then(Commands.literal("root")
                                        .executes(ctx -> executeRole(ctx, AnchorRole.ROOT)))
                                .then(Commands.literal("landmark")
                                        .executes(ctx -> executeRole(ctx, AnchorRole.LANDMARK))))
                        // tplrole <room|corridor|stair|shaft|gate|dead_end|landmark> (aliases stairwell/create_elevator_shaft/deadend/terminal)
                        .then(Commands.literal("tplrole")
                                .then(Commands.argument("role", com.mojang.brigadier.arguments.StringArgumentType.word())
                                        .suggests((ctx, builder) -> {
                                            final String prefix = builder.getRemaining().toLowerCase(Locale.ROOT);
                                            for (final com.physmod.mapgen.model.TemplateRole r : com.physmod.mapgen.model.TemplateRole.CYCLE) {
                                                if (r.serialName().startsWith(prefix)) {
                                                    builder.suggest(r.serialName());
                                                }
                                            }
                                            return builder.buildFuture();
                                        })
                                        .executes(ctx -> executeTplRole(ctx,
                                                com.mojang.brigadier.arguments.StringArgumentType.getString(ctx, "role")))))
                        // connector add <dir> <type> <zone> [joint] [target] | remove <idx>
                        .then(Commands.literal("connector")
                                .then(Commands.literal("add")
                                        .then(Commands.argument("dir", com.mojang.brigadier.arguments.StringArgumentType.word())
                                                .then(Commands.argument("type", com.mojang.brigadier.arguments.StringArgumentType.word())
                                                        .then(Commands.argument("zone", com.mojang.brigadier.arguments.StringArgumentType.word())
                                                                .executes(ctx -> executeConnectorAdd(ctx, 0, null))
                                                                .then(Commands.argument("joint", com.mojang.brigadier.arguments.IntegerArgumentType.integer(0, 1))
                                                                        .executes(ctx -> executeConnectorAdd(ctx,
                                                                                com.mojang.brigadier.arguments.IntegerArgumentType.getInteger(ctx, "joint"), null))
                                                                        .then(Commands.argument("target", com.mojang.brigadier.arguments.StringArgumentType.word())
                                                                                .executes(ctx -> executeConnectorAdd(ctx,
                                                                                        com.mojang.brigadier.arguments.IntegerArgumentType.getInteger(ctx, "joint"),
                                                                                        com.mojang.brigadier.arguments.StringArgumentType.getString(ctx, "target")))))))))
                                .then(Commands.literal("remove")
                                        .then(Commands.argument("idx", com.mojang.brigadier.arguments.IntegerArgumentType.integer(0))
                                                .executes(ctx -> executeConnectorRemove(ctx,
                                                        com.mojang.brigadier.arguments.IntegerArgumentType.getInteger(ctx, "idx")))))
                                .then(Commands.literal("tag")
                                        .then(Commands.argument("idx", com.mojang.brigadier.arguments.IntegerArgumentType.integer(0))
                                                .then(Commands.argument("tag", com.mojang.brigadier.arguments.StringArgumentType.word())
                                                        .executes(ctx -> executeConnectorTag(ctx,
                                                                com.mojang.brigadier.arguments.IntegerArgumentType.getInteger(ctx, "idx"),
                                                                com.mojang.brigadier.arguments.StringArgumentType.getString(ctx, "tag")))))))
                        // landmark <name>
                        .then(Commands.literal("landmark")
                                .then(Commands.argument("name", com.mojang.brigadier.arguments.StringArgumentType.word())
                                        .executes(ctx -> executeLandmark(ctx,
                                                com.mojang.brigadier.arguments.StringArgumentType.getString(ctx, "name")))))
                        // zone <zone> (anchor-level capture zone group; clear via the editor GUI)
                        .then(Commands.literal("zone")
                                .then(Commands.argument("zone", com.mojang.brigadier.arguments.StringArgumentType.word())
                                        .executes(ctx -> executeZone(ctx,
                                                com.mojang.brigadier.arguments.StringArgumentType.getString(ctx, "zone")))))
                        // bounds clear
                        .then(Commands.literal("bounds")
                                .then(Commands.literal("clear")
                                        .executes(StructureCommands::executeBoundsClear)))
                        // list | info
                        .then(Commands.literal("list")
                                .executes(StructureCommands::executeInfo))
                        .then(Commands.literal("info")
                                .executes(StructureCommands::executeInfo)));
    }

    // ------------------------------------------------------------------
    // Handlers
    // ------------------------------------------------------------------

    private static int executeRole(final CommandContext<CommandSourceStack> ctx, final AnchorRole role) {
        final CommandSourceStack source = ctx.getSource();
        final StructureAnchorBlockEntity be = requireAnchor(ctx);
        if (be == null) {
            return 0;
        }
        be.setRole(role);
        source.sendSuccess(() -> Component.translatable("command.frontmine.anchor.role_set",
                Component.translatable(role.translationKey())), true);
        return 1;
    }

    /**
     * Sets the generation template type (growable kind). Accepts serial names plus the
     * stairwell / create_elevator_shaft aliases; the BE keeps the anchor role in sync
     * (LANDMARK template ⇔ LANDMARK anchor role).
     */
    private static int executeTplRole(final CommandContext<CommandSourceStack> ctx, final String roleArg) {
        final CommandSourceStack source = ctx.getSource();
        final StructureAnchorBlockEntity be = requireAnchor(ctx);
        if (be == null) {
            return 0;
        }
        final com.physmod.mapgen.model.TemplateRole role = com.physmod.mapgen.model.TemplateRole.byName(roleArg);
        if (role == com.physmod.mapgen.model.TemplateRole.UNKNOWN) {
            source.sendFailure(Component.translatable("command.frontmine.anchor.bad_tplrole", roleArg));
            return 0;
        }
        be.setTemplateRole(role);
        source.sendSuccess(() -> Component.translatable("command.frontmine.anchor.tplrole_set",
                Component.translatable(role.translationKey())), true);
        return 1;
    }

    private static int executeConnectorAdd(final CommandContext<CommandSourceStack> ctx,
                                           final int joint, @Nullable final String target) {
        final CommandSourceStack source = ctx.getSource();
        final StructureAnchorBlockEntity be = requireAnchor(ctx);
        if (be == null) {
            return 0;
        }
        final String dirArg = com.mojang.brigadier.arguments.StringArgumentType.getString(ctx, "dir");
        final int dir = parseDirection(dirArg);
        if (dir < 0) {
            source.sendFailure(Component.translatable("command.frontmine.anchor.bad_direction", dirArg));
            return 0;
        }
        final String type = com.mojang.brigadier.arguments.StringArgumentType.getString(ctx, "type");
        final String zone = com.mojang.brigadier.arguments.StringArgumentType.getString(ctx, "zone");
        final StructureAnchorBlockEntity.Connector c = new StructureAnchorBlockEntity.Connector();
        c.direction = dir;
        c.connectorType = type;
        c.zoneGroup = zone;
        c.joint = joint;
        c.targetRef = target;
        if (!be.addConnector(c)) {
            source.sendFailure(Component.translatable("command.frontmine.anchor.connector_cap",
                    StructureAnchorBlockEntity.MAX_CONNECTORS));
            return 0;
        }
        final int index = be.getConnectors().size() - 1;
        final String dirName = Direction.from3DDataValue(dir).getName();
        source.sendSuccess(() -> Component.translatable("command.frontmine.anchor.connector_added",
                index, dirName, type, zone), true);
        return 1;
    }

    private static int executeConnectorRemove(final CommandContext<CommandSourceStack> ctx, final int idx) {
        final CommandSourceStack source = ctx.getSource();
        final StructureAnchorBlockEntity be = requireAnchor(ctx);
        if (be == null) {
            return 0;
        }
        if (!be.removeConnector(idx)) {
            source.sendFailure(Component.translatable("command.frontmine.anchor.connector_bad_index", idx));
            return 0;
        }
        source.sendSuccess(() -> Component.translatable("command.frontmine.anchor.connector_removed", idx), true);
        return 1;
    }

    private static int executeConnectorTag(final CommandContext<CommandSourceStack> ctx,
                                           final int idx, final String rawTag) {
        final CommandSourceStack source = ctx.getSource();
        final StructureAnchorBlockEntity be = requireAnchor(ctx);
        if (be == null) {
            return 0;
        }
        final java.util.List<StructureAnchorBlockEntity.Connector> list = be.getConnectors();
        if (idx < 0 || idx >= list.size()) {
            source.sendFailure(Component.translatable("command.frontmine.anchor.connector_bad_index", idx));
            return 0;
        }
        final String cleaned;
        if ("-".equals(rawTag)) {
            cleaned = "";
        } else {
            cleaned = com.physmod.mapgen.model.TemplateConnector.cleanTag(rawTag);
            if (cleaned.isEmpty()) {
                source.sendFailure(Component.translatable("command.frontmine.anchor.bad_tag", rawTag));
                return 0;
            }
        }
        final StructureAnchorBlockEntity.Connector c = list.get(idx).copy();
        c.tag = cleaned;
        be.updateConnector(idx, c);
        source.sendSuccess(() -> Component.translatable("command.frontmine.anchor.connector_tag_set",
                idx, cleaned.isEmpty() ? "-" : cleaned), true);
        return 1;
    }

    private static int executeLandmark(final CommandContext<CommandSourceStack> ctx, final String name) {
        final CommandSourceStack source = ctx.getSource();
        final StructureAnchorBlockEntity be = requireAnchor(ctx);
        if (be == null) {
            return 0;
        }
        be.setLandmarkName(name);
        source.sendSuccess(() -> Component.translatable("command.frontmine.anchor.landmark_set", name), true);
        return 1;
    }

    /**
     * Sets the anchor-level capture zone group. Server-side validation: the shared OP2 gate
     * ({@code requires}), loaded-chunk + anchor-existence check ({@link #requireAnchor}), and
     * trim/length sanitization inside {@link StructureAnchorBlockEntity#setZoneGroup}.
     */
    private static int executeZone(final CommandContext<CommandSourceStack> ctx, final String zone) {
        final CommandSourceStack source = ctx.getSource();
        final StructureAnchorBlockEntity be = requireAnchor(ctx);
        if (be == null) {
            return 0;
        }
        if (zone.isBlank() || zone.trim().length() > StructureAnchorBlockEntity.MAX_NAME_LEN) {
            source.sendFailure(Component.translatable("command.frontmine.anchor.bad_zone", zone));
            return 0;
        }
        be.setZoneGroup(zone);
        source.sendSuccess(() -> Component.translatable("command.frontmine.anchor.zone_set", be.getZoneGroup()), true);
        return 1;
    }

    private static int executeBoundsClear(final CommandContext<CommandSourceStack> ctx) {
        final CommandSourceStack source = ctx.getSource();
        final StructureAnchorBlockEntity be = requireAnchor(ctx);
        if (be == null) {
            return 0;
        }
        final int count = be.getBoundsBoxes().size();
        be.clearBoundsBoxes();
        source.sendSuccess(() -> Component.translatable("command.frontmine.anchor.bounds_cleared", count), true);
        return 1;
    }

    private static int executeInfo(final CommandContext<CommandSourceStack> ctx) {
        final CommandSourceStack source = ctx.getSource();
        final StructureAnchorBlockEntity be = requireAnchor(ctx);
        if (be == null) {
            return 0;
        }
        final BlockPos pos = be.getBlockPos();
        final Direction facing = be.getBlockState().hasProperty(StructureAnchorBlock.FACING)
                ? be.getBlockState().getValue(StructureAnchorBlock.FACING) : Direction.NORTH;
        source.sendSuccess(() -> Component.translatable("command.frontmine.anchor.info.header",
                pos.getX(), pos.getY(), pos.getZ(),
                Component.translatable(be.getRole().translationKey()),
                Component.translatable(be.getTemplateRole().translationKey()),
                be.getZoneGroup().isEmpty() ? "-" : be.getZoneGroup(),
                be.getLandmarkName().isEmpty() ? "-" : be.getLandmarkName(),
                facing.getName(), be.getLootBindingCount(), be.getLightBindingCount()), false);
        source.sendSuccess(() -> Component.translatable("command.frontmine.anchor.info.bounds",
                be.getBoundsBoxes().size()), false);
        int i = 0;
        for (final AABB box : be.getBoundsBoxes()) {
            final int idx = i++;
            source.sendSuccess(() -> Component.translatable("command.frontmine.anchor.info.box",
                    idx, fmt(box.minX), fmt(box.minY), fmt(box.minZ), fmt(box.maxX), fmt(box.maxY), fmt(box.maxZ)), false);
        }
        source.sendSuccess(() -> Component.translatable("command.frontmine.anchor.info.connectors",
                be.getConnectors().size()), false);
        i = 0;
        for (final StructureAnchorBlockEntity.Connector c : be.getConnectors()) {
            final int idx = i++;
            final String dirName = Direction.from3DDataValue(c.direction).getName();
            final String joint = c.joint == StructureAnchorBlockEntity.JOINT_ALIGNED ? "aligned" : "rollable";
            final String target = c.targetRef == null ? "-" : c.targetRef;
            final String tag = c.tag == null || c.tag.isEmpty() ? "-" : c.tag;
            source.sendSuccess(() -> Component.translatable("command.frontmine.anchor.info.connector",
                    idx, fmt(c.relOffsetX), fmt(c.relOffsetY), fmt(c.relOffsetZ), dirName,
                    c.connectorType.isEmpty() ? "-" : c.connectorType,
                    c.zoneGroup.isEmpty() ? "-" : c.zoneGroup, joint, target, tag), false);
        }
        return 1;
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    @Nullable
    private static StructureAnchorBlockEntity requireAnchor(final CommandContext<CommandSourceStack> ctx) {
        final CommandSourceStack source = ctx.getSource();
        final BlockPos pos;
        try {
            pos = BlockPosArgument.getLoadedBlockPos(ctx, "pos");
        } catch (final com.mojang.brigadier.exceptions.CommandSyntaxException e) {
            source.sendFailure(Component.literal(e.getMessage()));
            return null;
        }
        final ServerLevel level = source.getLevel();
        if (level.getBlockEntity(pos) instanceof StructureAnchorBlockEntity be) {
            return be;
        }
        source.sendFailure(Component.translatable("command.frontmine.anchor.not_found", pos.getX(), pos.getY(), pos.getZ()));
        return null;
    }

    /** Parses down/up/north/south/west/east (case-insensitive) or ordinal 0-5; returns -1 when unknown. */
    private static int parseDirection(final String arg) {
        final String lower = arg.toLowerCase(Locale.ROOT);
        for (final Direction dir : Direction.values()) {
            if (dir.getName().equals(lower)) {
                return dir.ordinal();
            }
        }
        try {
            final int n = Integer.parseInt(lower);
            return n >= 0 && n <= 5 ? n : -1;
        } catch (final NumberFormatException e) {
            return -1;
        }
    }

    private static String fmt(final double v) {
        return String.format(Locale.ROOT, "%.1f", v);
    }
}
