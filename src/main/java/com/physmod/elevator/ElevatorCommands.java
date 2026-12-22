package com.physmod.elevator;

import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
import com.physmod.config.PhysModServerConfig;
import com.physmod.mapgen.data.MapgenSavedData;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.arguments.coordinates.BlockPosArgument;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import org.jetbrains.annotations.Nullable;

import java.util.List;
import java.util.function.BiFunction;

/**
 * {@code /fm mapgen elevator list|bind <pos>|unbind <pos> [map <mapId>]} (B4, batch-2). Attached to
 * the mapgen command tree (inherits its OP level 2 gate). {@code bind} works for GENERATED shafts
 * (floor list from the placed-node graph) AND user-built shafts (deterministic world scan of the 1×1
 * column around the position); {@code unbind} removes the controller, call points, cabin and registry
 * record. Feedback uses the same translatable-message conventions as the rest of the mapgen tree.
 */
public final class ElevatorCommands {

    private ElevatorCommands() {
    }

    /** The {@code elevator} subtree (the parent {@code mapgen} literal already gates OP2). */
    public static LiteralArgumentBuilder<CommandSourceStack> build() {
        return Commands.literal("elevator")
                .then(Commands.literal("list")
                        .executes(ctx -> executeList(ctx, null))
                        .then(mapOverride((ctx, map) -> executeList(ctx, map))))
                .then(Commands.literal("bind")
                        .then(Commands.argument("pos", BlockPosArgument.blockPos())
                                .executes(ctx -> executeBind(ctx, null))
                                .then(mapOverride((ctx, map) -> executeBind(ctx, map)))))
                .then(Commands.literal("unbind")
                        .then(Commands.argument("pos", BlockPosArgument.blockPos())
                                .executes(ctx -> executeUnbind(ctx, null))
                                .then(mapOverride((ctx, map) -> executeUnbind(ctx, map)))));
    }

    /** Trailing {@code map <mapId>} override branch (active map when absent). */
    private static LiteralArgumentBuilder<CommandSourceStack> mapOverride(
            final BiFunction<CommandContext<CommandSourceStack>, String, Integer> exec) {
        return Commands.literal("map")
                .then(Commands.argument("mapId", com.mojang.brigadier.arguments.StringArgumentType.word())
                        .executes(ctx -> exec.apply(ctx,
                                com.mojang.brigadier.arguments.StringArgumentType.getString(ctx, "mapId"))));
    }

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

    @Nullable
    private static BlockPos loadedPos(final CommandContext<CommandSourceStack> ctx, final String name) {
        try {
            return BlockPosArgument.getLoadedBlockPos(ctx, name);
        } catch (final com.mojang.brigadier.exceptions.CommandSyntaxException e) {
            ctx.getSource().sendFailure(Component.literal(e.getMessage()));
            return null;
        }
    }

    // ------------------------------------------------------------------
    // list
    // ------------------------------------------------------------------

    private static int executeList(final CommandContext<CommandSourceStack> ctx, @Nullable final String mapIdArg) {
        final CommandSourceStack source = ctx.getSource();
        final MapgenSavedData data = MapgenSavedData.get(source.getLevel());
        final String mapId = resolveMapId(source, data, mapIdArg);
        if (mapId == null) {
            return 0;
        }
        final List<ElevatorBind> binds = data.elevatorBinds(mapId);
        source.sendSuccess(() -> Component.translatable("command.frontmine.mapgen.elevator.list_header",
                mapId, binds.size()), false);
        if (binds.isEmpty()) {
            source.sendSuccess(() -> Component.translatable("command.frontmine.mapgen.elevator.empty", mapId), false);
            return 1;
        }
        final Component subtype = Component.translatable("mapgen.frontmine.connector.elevator_shaft");
        for (final ElevatorBind bind : binds) {
            final BlockPos p = bind.controllerPos();
            final List<Integer> floors = bind.floors();
            final int minY = floors.isEmpty() ? 0 : floors.get(0);
            final int maxY = floors.isEmpty() ? 0 : floors.get(floors.size() - 1);
            source.sendSuccess(() -> Component.translatable("command.frontmine.mapgen.elevator.list_entry",
                    p.getX(), p.getY(), p.getZ(), floors.size(), minY, maxY,
                    bind.column().sizeX(), bind.column().sizeZ(), subtype), false);
        }
        return 1;
    }

    // ------------------------------------------------------------------
    // bind
    // ------------------------------------------------------------------

    private static int executeBind(final CommandContext<CommandSourceStack> ctx, @Nullable final String mapIdArg) {
        final CommandSourceStack source = ctx.getSource();
        if (!PhysModServerConfig.isMapgenEnabled()) {
            source.sendFailure(Component.translatable("command.frontmine.mapgen.disabled"));
            return 0;
        }
        final ServerLevel level = source.getLevel();
        final MapgenSavedData data = MapgenSavedData.get(level);
        final String mapId = resolveMapId(source, data, mapIdArg);
        if (mapId == null) {
            return 0;
        }
        final BlockPos pos = loadedPos(ctx, "pos");
        if (pos == null) {
            return 0;
        }
        final ElevatorBinder.BindOutcome outcome = ElevatorBinder.bindManual(level, mapId, pos);
        switch (outcome.status()) {
            case BOUND -> {
                final BlockPos c = outcome.controllerPos();
                final List<Integer> floors = outcome.floors();
                source.sendSuccess(() -> Component.translatable("command.frontmine.mapgen.elevator.bound",
                        floors.size(), floors.get(0), floors.get(floors.size() - 1),
                        c.getX(), c.getY(), c.getZ(), mapId), true);
                return 1;
            }
            case DISABLED -> source.sendFailure(Component.translatable("command.frontmine.mapgen.elevator.disabled"));
            case NO_FLOORS -> source.sendFailure(Component.translatable("command.frontmine.mapgen.elevator.no_floors",
                    pos.getX(), pos.getY(), pos.getZ()));
            case PROTECTED -> source.sendFailure(Component.translatable("command.frontmine.mapgen.elevator.protected"));
            case UNLOADED -> source.sendFailure(Component.translatable("command.frontmine.mapgen.elevator.unloaded"));
            case CAP -> source.sendFailure(Component.translatable("command.frontmine.mapgen.elevator.cap",
                    com.physmod.mapgen.data.MapProject.MAX_ELEVATORS));
        }
        return 0;
    }

    // ------------------------------------------------------------------
    // unbind
    // ------------------------------------------------------------------

    private static int executeUnbind(final CommandContext<CommandSourceStack> ctx, @Nullable final String mapIdArg) {
        final CommandSourceStack source = ctx.getSource();
        if (!PhysModServerConfig.isMapgenEnabled()) {
            source.sendFailure(Component.translatable("command.frontmine.mapgen.disabled"));
            return 0;
        }
        final ServerLevel level = source.getLevel();
        final MapgenSavedData data = MapgenSavedData.get(level);
        final String mapId = resolveMapId(source, data, mapIdArg);
        if (mapId == null) {
            return 0;
        }
        final BlockPos pos = loadedPos(ctx, "pos");
        if (pos == null) {
            return 0;
        }
        final int result = ElevatorBinder.unbindManual(level, mapId, pos);
        if (result == 1) {
            source.sendSuccess(() -> Component.translatable("command.frontmine.mapgen.elevator.unbound",
                    pos.getX(), pos.getY(), pos.getZ(), mapId), true);
            return 1;
        }
        if (result == -1) {
            source.sendFailure(Component.translatable("command.frontmine.mapgen.elevator.unloaded"));
        } else {
            source.sendFailure(Component.translatable("command.frontmine.mapgen.elevator.not_found",
                    pos.getX(), pos.getY(), pos.getZ(), mapId));
        }
        return 0;
    }
}