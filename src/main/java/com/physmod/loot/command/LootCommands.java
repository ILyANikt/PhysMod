package com.physmod.loot.command;

import com.mojang.brigadier.arguments.BoolArgumentType;
import com.mojang.brigadier.arguments.DoubleArgumentType;
import com.mojang.brigadier.arguments.FloatArgumentType;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.physmod.loot.LootShipHelper;
import com.physmod.loot.data.LootSpotMode;
import com.physmod.loot.entity.LootSpotEntity;
import com.physmod.registry.ModEntities;
import com.physmod.registry.ModItems;
import net.minecraft.ChatFormatting;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.arguments.ResourceLocationArgument;
import net.minecraft.core.Direction;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.HoverEvent;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Mth;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;

import java.util.Comparator;
import java.util.List;
import java.util.Locale;

/**
 * Admin command subtree {@code /frontmine loot ...} ({@code /fm loot ...}), OP level 2 (inherited
 * from the {@code /frontmine} root in {@link com.physmod.command.PhysModCommands}).
 *
 * <p>All spatial lookups and spawns are Valkyrien Skies 2 aware via {@link LootShipHelper}, so
 * spots can be placed, edited, listed, respawned, and removed on moving/rotated VS2 ships as well
 * as normal terrain.
 */
public final class LootCommands {

    private static final double EDIT_SEARCH_RADIUS = 8.0;
    private static final double LIST_SEARCH_RADIUS = 64.0;
    private static final double SPAWN_PICK_REACH = 8.0;
    private static final double SPAWN_SURFACE_OFFSET = 0.02;

    private LootCommands() {
    }

    public static LiteralArgumentBuilder<CommandSourceStack> build() {
        return Commands.literal("loot")
                // spawn [<minutes> [<seconds>]] | spawn showcase [<minutes> [<seconds>]]
                .then(Commands.literal("spawn")
                        .executes(ctx -> executeSpawn(ctx.getSource(), LootSpotMode.LOOT_SPOT, 5, 0))
                        .then(Commands.literal("showcase")
                                .executes(ctx -> executeSpawn(ctx.getSource(), LootSpotMode.SHOWCASE, 0, 0))
                                .then(Commands.argument("minutes", IntegerArgumentType.integer(0, 1440))
                                        .executes(ctx -> executeSpawn(ctx.getSource(), LootSpotMode.SHOWCASE,
                                                IntegerArgumentType.getInteger(ctx, "minutes"), 0))
                                        .then(Commands.argument("seconds", IntegerArgumentType.integer(0, 59))
                                                .executes(ctx -> executeSpawn(ctx.getSource(), LootSpotMode.SHOWCASE,
                                                        IntegerArgumentType.getInteger(ctx, "minutes"),
                                                        IntegerArgumentType.getInteger(ctx, "seconds"))))))
                        .then(Commands.argument("minutes", IntegerArgumentType.integer(0, 1440))
                                .executes(ctx -> executeSpawn(ctx.getSource(), LootSpotMode.LOOT_SPOT,
                                        IntegerArgumentType.getInteger(ctx, "minutes"), 0))
                                .then(Commands.argument("seconds", IntegerArgumentType.integer(0, 59))
                                        .executes(ctx -> executeSpawn(ctx.getSource(), LootSpotMode.LOOT_SPOT,
                                                IntegerArgumentType.getInteger(ctx, "minutes"),
                                                IntegerArgumentType.getInteger(ctx, "seconds"))))))

                // additem [<weight> [<id>]]
                .then(Commands.literal("additem")
                        .executes(ctx -> executeAddItem(ctx.getSource(), 1, null))
                        .then(Commands.argument("weight", IntegerArgumentType.integer(1, 100_000))
                                .executes(ctx -> executeAddItem(ctx.getSource(),
                                        IntegerArgumentType.getInteger(ctx, "weight"), null))
                                .then(Commands.argument("id", StringArgumentType.word())
                                        .executes(ctx -> executeAddItem(ctx.getSource(),
                                                IntegerArgumentType.getInteger(ctx, "weight"),
                                                StringArgumentType.getString(ctx, "id"))))))

                // table clear | table <loot_table_id>
                .then(Commands.literal("table")
                        .then(Commands.literal("clear")
                                .executes(ctx -> executeTable(ctx.getSource(), null)))
                        .then(Commands.argument("loot_table_id", ResourceLocationArgument.id())
                                .executes(ctx -> executeTable(ctx.getSource(),
                                        ResourceLocationArgument.getId(ctx, "loot_table_id")))))

                // emptyweight <weight>
                .then(Commands.literal("emptyweight")
                        .then(Commands.argument("weight", IntegerArgumentType.integer(0, 100_000))
                                .executes(ctx -> executeEmptyWeight(ctx.getSource(),
                                        IntegerArgumentType.getInteger(ctx, "weight")))))

                // move <dx> <dy> <dz>
                .then(Commands.literal("move")
                        .then(Commands.argument("dx", DoubleArgumentType.doubleArg(-32.0, 32.0))
                                .then(Commands.argument("dy", DoubleArgumentType.doubleArg(-32.0, 32.0))
                                        .then(Commands.argument("dz", DoubleArgumentType.doubleArg(-32.0, 32.0))
                                                .executes(ctx -> executeMove(ctx.getSource(),
                                                        DoubleArgumentType.getDouble(ctx, "dx"),
                                                        DoubleArgumentType.getDouble(ctx, "dy"),
                                                        DoubleArgumentType.getDouble(ctx, "dz")))))))

                // rotate <yaw> <pitch> <roll>
                .then(Commands.literal("rotate")
                        .then(Commands.argument("yaw", FloatArgumentType.floatArg(-360.0f, 360.0f))
                                .then(Commands.argument("pitch", FloatArgumentType.floatArg(-360.0f, 360.0f))
                                        .then(Commands.argument("roll", FloatArgumentType.floatArg(-360.0f, 360.0f))
                                                .executes(ctx -> executeRotate(ctx.getSource(),
                                                        FloatArgumentType.getFloat(ctx, "yaw"),
                                                        FloatArgumentType.getFloat(ctx, "pitch"),
                                                        FloatArgumentType.getFloat(ctx, "roll")))))))

                // scale <value>
                .then(Commands.literal("scale")
                        .then(Commands.argument("value", FloatArgumentType.floatArg(LootSpotEntity.MIN_SCALE, LootSpotEntity.MAX_SCALE))
                                .executes(ctx -> executeScale(ctx.getSource(),
                                        FloatArgumentType.getFloat(ctx, "value")))))

                // settime <min> <sec>
                .then(Commands.literal("settime")
                        .then(Commands.argument("minutes", IntegerArgumentType.integer(0, 1440))
                                .then(Commands.argument("seconds", IntegerArgumentType.integer(0, 59))
                                        .executes(ctx -> executeSetTime(ctx.getSource(),
                                                IntegerArgumentType.getInteger(ctx, "minutes"),
                                                IntegerArgumentType.getInteger(ctx, "seconds"))))))

                // color default | color <hex>
                .then(Commands.literal("color")
                        .then(Commands.literal("default")
                                .executes(ctx -> executeColorDefault(ctx.getSource())))
                        .then(Commands.argument("hex", StringArgumentType.word())
                                .executes(ctx -> executeColorHex(ctx.getSource(),
                                        StringArgumentType.getString(ctx, "hex")))))

                // charge default | charge <ticks>
                .then(Commands.literal("charge")
                        .then(Commands.literal("default")
                                .executes(ctx -> executeCharge(ctx.getSource(), -1)))
                        .then(Commands.argument("ticks", IntegerArgumentType.integer(0, 200))
                                .executes(ctx -> executeCharge(ctx.getSource(),
                                        IntegerArgumentType.getInteger(ctx, "ticks")))))

                // ring <true|false> [<id>]
                .then(Commands.literal("ring")
                        .then(Commands.argument("enabled", BoolArgumentType.bool())
                                .executes(ctx -> executeRing(ctx.getSource(),
                                        BoolArgumentType.getBool(ctx, "enabled"), null))
                                .then(Commands.argument("id", StringArgumentType.word())
                                        .executes(ctx -> executeRing(ctx.getSource(),
                                                BoolArgumentType.getBool(ctx, "enabled"),
                                                StringArgumentType.getString(ctx, "id"))))))

                // infinite <true|false> [<id>]
                .then(Commands.literal("infinite")
                        .then(Commands.argument("enabled", BoolArgumentType.bool())
                                .executes(ctx -> executeInfinite(ctx.getSource(),
                                        BoolArgumentType.getBool(ctx, "enabled"), null))
                                .then(Commands.argument("id", StringArgumentType.word())
                                        .executes(ctx -> executeInfinite(ctx.getSource(),
                                                BoolArgumentType.getBool(ctx, "enabled"),
                                                StringArgumentType.getString(ctx, "id"))))))

                // manual <true|false> [<id>]
                .then(Commands.literal("manual")
                        .then(Commands.argument("enabled", BoolArgumentType.bool())
                                .executes(ctx -> executeManual(ctx.getSource(),
                                        BoolArgumentType.getBool(ctx, "enabled"), null))
                                .then(Commands.argument("id", StringArgumentType.word())
                                        .executes(ctx -> executeManual(ctx.getSource(),
                                                BoolArgumentType.getBool(ctx, "enabled"),
                                                StringArgumentType.getString(ctx, "id"))))))

                // respawn [<all|id>]
                .then(Commands.literal("respawn")
                        .executes(ctx -> executeRespawn(ctx.getSource(), null))
                        .then(Commands.literal("all")
                                .executes(ctx -> executeRespawnAll(ctx.getSource())))
                        .then(Commands.argument("id", StringArgumentType.word())
                                .executes(ctx -> executeRespawn(ctx.getSource(),
                                        StringArgumentType.getString(ctx, "id")))))

                // anchor bind [<id>] [<pos>] | unbind [<id>]
                .then(Commands.literal("anchor")
                        .then(Commands.literal("bind")
                                .executes(ctx -> executeAnchorBind(ctx.getSource(), null, null))
                                .then(Commands.argument("id", StringArgumentType.word())
                                        .executes(ctx -> executeAnchorBind(ctx.getSource(), StringArgumentType.getString(ctx, "id"), null))
                                        .then(Commands.argument("pos", net.minecraft.commands.arguments.coordinates.BlockPosArgument.blockPos())
                                                .executes(ctx -> executeAnchorBind(ctx.getSource(),
                                                        StringArgumentType.getString(ctx, "id"),
                                                        net.minecraft.commands.arguments.coordinates.BlockPosArgument.getLoadedBlockPos(ctx, "pos"))))))
                        .then(Commands.literal("unbind")
                                .executes(ctx -> executeAnchorUnbind(ctx.getSource(), null))
                                .then(Commands.argument("id", StringArgumentType.word())
                                        .executes(ctx -> executeAnchorUnbind(ctx.getSource(), StringArgumentType.getString(ctx, "id"))))))

                // editor
                .then(Commands.literal("editor")
                        .executes(ctx -> executeEditor(ctx.getSource())))

                // list
                .then(Commands.literal("list")
                        .executes(ctx -> executeList(ctx.getSource())))

                // remove [<id>]
                .then(Commands.literal("remove")
                        .executes(ctx -> executeRemove(ctx.getSource(), null))
                        .then(Commands.argument("id", StringArgumentType.word())
                                .executes(ctx -> executeRemove(ctx.getSource(),
                                        StringArgumentType.getString(ctx, "id")))));
    }

    // ------------------------------------------------------------------
    // Command handlers
    // ------------------------------------------------------------------

    private static int executeSpawn(
            final CommandSourceStack source,
            final LootSpotMode mode,
            final int minutes,
            final int seconds
    ) {
        final ServerPlayer player = requirePlayer(source);
        if (player == null) {
            return 0;
        }
        final ItemStack held = player.getMainHandItem();
        if (held.isEmpty()) {
            source.sendFailure(Component.translatable("command.frontmine.loot.need_item"));
            return 0;
        }

        final ServerLevel level = player.serverLevel();
        final LootSpotEntity spot = ModEntities.LOOT_SPOT.get().create(level);
        if (spot == null) {
            return 0;
        }

        final Vec3 spawnPos = computeSpawnPosition(level, player);
        spot.setPos(spawnPos.x, spawnPos.y, spawnPos.z);
        spot.setMode(mode);

        final int respawnTicks = toTicksClamped(minutes, seconds);
        spot.setRespawnTicks(respawnTicks);

        final float initialYaw = Math.round(Mth.wrapDegrees(180.0f - player.getYRot()));
        spot.setRotation(initialYaw, 0.0f, 0.0f);

        if (mode == LootSpotMode.SHOWCASE) {
            spot.setShowcaseItem(held.copy());
        } else {
            spot.addPoolEntry(held.copy(), 1);
        }
        spot.rollAndActivate(level);

        level.addFreshEntity(spot);

        final Vec3 worldPos = LootShipHelper.getWorldPos(level, spot);
        source.sendSuccess(() -> Component.translatable(
                "command.frontmine.loot.spawned",
                spot.getSpotId(),
                mode.serializedName(),
                formatTime(respawnTicks),
                fmtCoord(worldPos.x), fmtCoord(worldPos.y), fmtCoord(worldPos.z)
        ), false);
        return 1;
    }

    private static int executeAddItem(
            final CommandSourceStack source,
            final int weight,
            @Nullable final String spotId
    ) {
        final ServerPlayer player = requirePlayer(source);
        if (player == null) {
            return 0;
        }
        final ItemStack held = player.getMainHandItem();
        if (held.isEmpty()) {
            source.sendFailure(Component.translatable("command.frontmine.loot.need_item"));
            return 0;
        }
        final ServerLevel level = player.serverLevel();
        final LootSpotEntity spot = spotId != null
                ? LootShipHelper.findSpotById(level, spotId)
                : LootShipHelper.findNearestSpot(level, player.getEyePosition(), EDIT_SEARCH_RADIUS);
        if (spot == null) {
            source.sendFailure(spotId != null
                    ? Component.translatable("command.frontmine.loot.not_found_id", spotId)
                    : Component.translatable("command.frontmine.loot.none_nearby", (int) EDIT_SEARCH_RADIUS));
            return 0;
        }
        if (!spot.addPoolEntry(held.copy(), weight)) {
            source.sendFailure(Component.translatable("command.frontmine.loot.pool_full", LootSpotEntity.MAX_POOL_ENTRIES));
            return 0;
        }
        if (spot.getMode() == LootSpotMode.LOOT_SPOT && !spot.isSpotActive()
                && !spot.isManualRespawn() && spot.getReadyAtGameTime() == 0L) {
            spot.rollAndActivate(level);
        }
        source.sendSuccess(() -> Component.translatable(
                "command.frontmine.loot.added_item",
                held.getHoverName(),
                weight,
                spot.getSpotId(),
                spot.getPool().size()
        ), false);
        return 1;
    }

    private static int executeTable(
            final CommandSourceStack source,
            @Nullable final ResourceLocation tableId
    ) {
        final LootSpotEntity spot = requireNearestSpot(source);
        if (spot == null) {
            return 0;
        }
        spot.setLootTableId(tableId);
        if (tableId == null) {
            source.sendSuccess(() -> Component.translatable("command.frontmine.loot.table.cleared", spot.getSpotId()), false);
        } else {
            source.sendSuccess(() -> Component.translatable("command.frontmine.loot.table.set", spot.getSpotId(), tableId.toString()), false);
        }
        return 1;
    }

    private static int executeEmptyWeight(final CommandSourceStack source, final int weight) {
        final LootSpotEntity spot = requireNearestSpot(source);
        if (spot == null) {
            return 0;
        }
        spot.setEmptyWeight(weight);
        source.sendSuccess(() -> Component.translatable("command.frontmine.loot.emptyweight.set", spot.getSpotId(), weight), false);
        return 1;
    }

    private static int executeMove(final CommandSourceStack source, final double dx, final double dy, final double dz) {
        final LootSpotEntity spot = requireNearestSpot(source);
        if (spot == null) {
            return 0;
        }
        final double nx = spot.getX() + dx;
        final double ny = spot.getY() + dy;
        final double nz = spot.getZ() + dz;
        spot.teleportTo(nx, ny, nz);
        final Vec3 worldPos = LootShipHelper.getWorldPos(source.getLevel(), spot);
        source.sendSuccess(() -> Component.translatable(
                "command.frontmine.loot.moved",
                spot.getSpotId(),
                fmtCoord(worldPos.x), fmtCoord(worldPos.y), fmtCoord(worldPos.z)
        ), false);
        return 1;
    }

    private static int executeRotate(final CommandSourceStack source, final float yaw, final float pitch, final float roll) {
        final LootSpotEntity spot = requireNearestSpot(source);
        if (spot == null) {
            return 0;
        }
        spot.setRotation(yaw, pitch, roll);
        source.sendSuccess(() -> Component.translatable(
                "command.frontmine.loot.rotated",
                spot.getSpotId(),
                fmtCoord(yaw), fmtCoord(pitch), fmtCoord(roll)
        ), false);
        return 1;
    }

    private static int executeScale(final CommandSourceStack source, final float scale) {
        final LootSpotEntity spot = requireNearestSpot(source);
        if (spot == null) {
            return 0;
        }
        spot.setScale(scale);
        source.sendSuccess(() -> Component.translatable(
                "command.frontmine.loot.scaled",
                spot.getSpotId(),
                fmtCoord(spot.getScale())
        ), false);
        return 1;
    }

    private static int executeSetTime(final CommandSourceStack source, final int minutes, final int seconds) {
        final LootSpotEntity spot = requireNearestSpot(source);
        if (spot == null) {
            return 0;
        }
        final int ticks = toTicksClamped(minutes, seconds);
        spot.setRespawnTicks(ticks);
        if (!spot.isSpotActive() && spot.getReadyAtGameTime() > 0L) {
            final long now = source.getLevel().getGameTime();
            spot.setReadyAtGameTime(Math.min(spot.getReadyAtGameTime(), now + ticks));
        }
        source.sendSuccess(() -> Component.translatable(
                "command.frontmine.loot.time_set",
                spot.getSpotId(),
                formatTime(ticks)
        ), false);
        return 1;
    }

    private static int executeColorDefault(final CommandSourceStack source) {
        final LootSpotEntity spot = requireNearestSpot(source);
        if (spot == null) {
            return 0;
        }
        spot.setRingColorOverride(-1);
        source.sendSuccess(() -> Component.translatable("command.frontmine.loot.color.default", spot.getSpotId()), false);
        return 1;
    }

    private static int executeColorHex(final CommandSourceStack source, final String rawHex) {
        final LootSpotEntity spot = requireNearestSpot(source);
        if (spot == null) {
            return 0;
        }
        final Integer parsed = parseHexColor(rawHex);
        if (parsed == null) {
            source.sendFailure(Component.translatable("command.frontmine.loot.color.invalid", rawHex));
            return 0;
        }
        spot.setRingColorOverride(parsed);
        final String formatted = String.format(Locale.ROOT, "#%06X", parsed);
        source.sendSuccess(() -> Component.translatable("command.frontmine.loot.color.set", spot.getSpotId(), formatted), false);
        return 1;
    }

    private static int executeCharge(final CommandSourceStack source, final int ticksOrDefault) {
        final LootSpotEntity spot = requireNearestSpot(source);
        if (spot == null) {
            return 0;
        }
        spot.setChargeTicksOverride(ticksOrDefault);
        if (ticksOrDefault < 0) {
            source.sendSuccess(() -> Component.translatable("command.frontmine.loot.charge.default", spot.getSpotId()), false);
        } else {
            source.sendSuccess(() -> Component.translatable("command.frontmine.loot.charge.set", spot.getSpotId(), ticksOrDefault), false);
        }
        return 1;
    }

    private static int executeRing(
            final CommandSourceStack source,
            final boolean enabled,
            @Nullable final String spotId
    ) {
        final LootSpotEntity spot;
        if (spotId != null && !spotId.isBlank()) {
            spot = LootShipHelper.findSpotById(source.getLevel(), spotId);
            if (spot == null) {
                source.sendFailure(Component.translatable("command.frontmine.loot.not_found_id", spotId));
                return 0;
            }
        } else {
            spot = findAimedOrNearestSpot(source);
            if (spot == null) {
                return 0;
            }
        }
        spot.setShowRing(enabled);
        source.sendSuccess(() -> Component.translatable(
                enabled ? "command.frontmine.loot.ring.on" : "command.frontmine.loot.ring.off",
                spot.getSpotId()
        ), false);
        return 1;
    }

    private static int executeInfinite(
            final CommandSourceStack source,
            final boolean enabled,
            @Nullable final String spotId
    ) {
        final LootSpotEntity spot = resolveTargetSpot(source, spotId);
        if (spot == null) {
            return 0;
        }
        spot.setInfinite(enabled);
        if (enabled && !spot.isSpotActive()) {
            spot.rollAndActivate(source.getLevel());
        }
        source.sendSuccess(() -> Component.translatable(
                "command.frontmine.loot.infinite_updated",
                spot.getSpotId(),
                enabled
        ), false);
        return 1;
    }

    private static int executeManual(
            final CommandSourceStack source,
            final boolean enabled,
            @Nullable final String spotId
    ) {
        final LootSpotEntity spot = resolveTargetSpot(source, spotId);
        if (spot == null) {
            return 0;
        }
        spot.setManualRespawn(enabled);
        // W1: leaving manual-only mode on an inactive spot resumes its timer / instant respawn
        if (!enabled && !spot.isSpotActive() && !spot.isInfinite() && spot.getReadyAtGameTime() == 0L) {
            if (spot.getRespawnTicks() == 0) {
                spot.rollAndActivate(source.getLevel());
            } else {
                spot.setReadyAtGameTime(source.getLevel().getGameTime() + spot.getRespawnTicks());
            }
        }
        source.sendSuccess(() -> Component.translatable(
                "command.frontmine.loot.manual_updated",
                spot.getSpotId(),
                enabled
        ), false);
        return 1;
    }

    private static int executeRespawn(final CommandSourceStack source, @Nullable final String spotId) {
        final LootSpotEntity spot = resolveTargetSpot(source, spotId);
        if (spot == null) {
            return 0;
        }
        final boolean spawned = spot.rollAndActivate(source.getLevel());
        source.sendSuccess(() -> Component.translatable(
                spawned ? "command.frontmine.loot.respawned" : "command.frontmine.loot.respawned_empty",
                spot.getSpotId()
        ), false);
        return 1;
    }

    @Nullable
    private static LootSpotEntity resolveTargetSpot(
            final CommandSourceStack source,
            @Nullable final String spotId
    ) {
        if (spotId != null && !spotId.isBlank()) {
            final LootSpotEntity spot = LootShipHelper.findSpotById(source.getLevel(), spotId);
            if (spot == null) {
                source.sendFailure(Component.translatable("command.frontmine.loot.not_found_id", spotId));
                return null;
            }
            return spot;
        }
        return findAimedOrNearestSpot(source);
    }

    private static int executeRespawnAll(final CommandSourceStack source) {
        final ServerLevel level = source.getLevel();
        final Vec3 origin = originPos(source);
        final List<LootSpotEntity> spots = LootShipHelper.findNearbySpots(level, origin, LIST_SEARCH_RADIUS);
        if (spots.isEmpty()) {
            source.sendFailure(Component.translatable("command.frontmine.loot.list.empty", (int) LIST_SEARCH_RADIUS));
            return 0;
        }
        int activated = 0;
        for (final LootSpotEntity spot : spots) {
            if (spot.rollAndActivate(level)) {
                activated++;
            }
        }
        final int total = spots.size();
        final int activeCount = activated;
        source.sendSuccess(() -> Component.translatable(
                "command.frontmine.loot.respawned_all", activeCount, total, (int) LIST_SEARCH_RADIUS
        ), false);
        return total;
    }

    private static int executeEditor(final CommandSourceStack source) {
        final ServerPlayer player = requirePlayer(source);
        if (player == null) {
            return 0;
        }
        final ItemStack wand = new ItemStack(ModItems.LOOT_SPOT_EDITOR.get());
        if (!player.getInventory().add(wand)) {
            player.drop(wand, false);
        }
        source.sendSuccess(() -> Component.translatable("command.frontmine.loot.editor_given"), false);
        return 1;
    }

    private static int executeList(final CommandSourceStack source) {
        final ServerLevel level = source.getLevel();
        final Vec3 origin = originPos(source);
        final List<LootSpotEntity> spots = LootShipHelper.findNearbySpots(level, origin, LIST_SEARCH_RADIUS);
        if (spots.isEmpty()) {
            source.sendSuccess(() -> Component.translatable("command.frontmine.loot.list.empty", (int) LIST_SEARCH_RADIUS), false);
            return 0;
        }
        // Sort nearest-first (Loot Spots 1.3.0 parity)
        spots.sort(Comparator.comparingDouble(s -> LootShipHelper.getWorldPos(level, s).distanceToSqr(origin)));
        final long now = level.getGameTime();
        source.sendSuccess(() -> Component.translatable("command.frontmine.loot.list.header", spots.size(), (int) LIST_SEARCH_RADIUS), false);
        for (final LootSpotEntity spot : spots) {
            final Vec3 wp = LootShipHelper.getWorldPos(level, spot);
            final String baseState;
            if (spot.isSpotActive()) {
                baseState = "ACTIVE";
            } else if (spot.isManualRespawn()) {
                baseState = "EMPTY";
            } else {
                baseState = "CD " + formatTime((int) Math.min(Integer.MAX_VALUE, spot.getRemainingRespawnTicks(now)));
            }
            final String stateStr;
            if (spot.isInfinite()) {
                stateStr = baseState + " [INF]";
            } else if (spot.isManualRespawn()) {
                stateStr = baseState + " [CMD]";
            } else {
                stateStr = baseState;
            }
            final String tpCmd = String.format(Locale.ROOT, "/tp @s %.2f %.2f %.2f", wp.x, wp.y, wp.z);
            final String delCmd = "/fm loot remove " + spot.getSpotId();
            final MutableComponent tpBtn = Component.translatable("command.frontmine.loot.list.tp")
                    .withStyle(style -> style
                            .withColor(ChatFormatting.AQUA)
                            .withClickEvent(new ClickEvent(ClickEvent.Action.RUN_COMMAND, tpCmd))
                            .withHoverEvent(new HoverEvent(HoverEvent.Action.SHOW_TEXT, Component.literal(tpCmd))));
            final MutableComponent delBtn = Component.translatable("command.frontmine.loot.list.del")
                    .withStyle(style -> style
                            .withColor(ChatFormatting.RED)
                            .withClickEvent(new ClickEvent(ClickEvent.Action.RUN_COMMAND, delCmd))
                            .withHoverEvent(new HoverEvent(HoverEvent.Action.SHOW_TEXT, Component.literal(delCmd))));
            final MutableComponent line = Component.translatable(
                    "command.frontmine.loot.list.entry",
                    spot.getSpotId(),
                    spot.getMode().serializedName(),
                    fmtCoord(wp.x), fmtCoord(wp.y), fmtCoord(wp.z),
                    stateStr
            ).append(" ").append(tpBtn).append(" ").append(delBtn);
            source.sendSuccess(() -> line, false);
        }
        return spots.size();
    }

    private static int executeAnchorBind(final CommandSourceStack source,
                                         @Nullable final String spotId,
                                         @Nullable final net.minecraft.core.BlockPos pos) {
        final LootSpotEntity spot;
        if (spotId != null && !spotId.isBlank()) {
            spot = LootShipHelper.findSpotById(source.getLevel(), spotId);
            if (spot == null) {
                source.sendFailure(Component.translatable("command.frontmine.loot.not_found_id", spotId));
                return 0;
            }
        } else {
            spot = requireNearestSpot(source);
            if (spot == null) {
                return 0;
            }
        }
        final com.physmod.structure.StructureAnchorBlockEntity.BindResult result =
                com.physmod.structure.StructureAnchorBlockEntity.bindLootSpotAt(source.getLevel(), spot, pos);
        if (!result.ok()) {
            source.sendFailure(Component.translatable(result.failureKey()));
            return 0;
        }
        final net.minecraft.core.BlockPos anchorPos = result.anchorPos();
        source.sendSuccess(() -> Component.translatable("command.frontmine.structure_anchor.loot_bound",
                spot.getSpotId(), anchorPos.getX(), anchorPos.getY(), anchorPos.getZ()), true);
        return 1;
    }

    private static int executeAnchorUnbind(final CommandSourceStack source, @Nullable final String spotId) {
        final LootSpotEntity spot;
        if (spotId != null && !spotId.isBlank()) {
            spot = LootShipHelper.findSpotById(source.getLevel(), spotId);
            if (spot == null) {
                source.sendFailure(Component.translatable("command.frontmine.loot.not_found_id", spotId));
                return 0;
            }
        } else {
            spot = requireNearestSpot(source);
            if (spot == null) {
                return 0;
            }
        }
        final int n = com.physmod.structure.StructureAnchorBlockEntity.unbindLootSpotNear(source.getLevel(), spot);
        source.sendSuccess(() -> Component.translatable("command.frontmine.structure_anchor.loot_unbound",
                spot.getSpotId(), n), true);
        return n;
    }

    private static int executeRemove(final CommandSourceStack source, @Nullable final String spotId) {
        final LootSpotEntity spot;
        if (spotId != null && !spotId.isBlank()) {
            spot = LootShipHelper.findSpotById(source.getLevel(), spotId);
            if (spot == null) {
                source.sendFailure(Component.translatable("command.frontmine.loot.not_found_id", spotId));
                return 0;
            }
        } else {
            spot = requireNearestSpot(source);
            if (spot == null) {
                return 0;
            }
        }
        final String id = spot.getSpotId();
        spot.discard();
        source.sendSuccess(() -> Component.translatable("command.frontmine.loot.removed", id), false);
        return 1;
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    @Nullable
    private static ServerPlayer requirePlayer(final CommandSourceStack source) {
        if (source.getEntity() instanceof ServerPlayer player) {
            return player;
        }
        source.sendFailure(Component.translatable("command.frontmine.loot.player_only"));
        return null;
    }

    @Nullable
    private static LootSpotEntity requireNearestSpot(final CommandSourceStack source) {
        final LootSpotEntity spot = LootShipHelper.findNearestSpot(
                source.getLevel(), originPos(source), EDIT_SEARCH_RADIUS);
        if (spot == null) {
            source.sendFailure(Component.translatable("command.frontmine.loot.none_nearby", (int) EDIT_SEARCH_RADIUS));
            return null;
        }
        return spot;
    }

    @Nullable
    private static LootSpotEntity findAimedOrNearestSpot(final CommandSourceStack source) {
        final ServerLevel level = source.getLevel();
        if (source.getEntity() instanceof ServerPlayer player) {
            final Vec3 eye = player.getEyePosition();
            final Vec3 look = player.getLookAngle().normalize();
            final List<LootSpotEntity> nearby = LootShipHelper.findNearbySpots(level, eye, EDIT_SEARCH_RADIUS);
            LootSpotEntity aimed = null;
            double bestT = Double.POSITIVE_INFINITY;
            for (final LootSpotEntity spot : nearby) {
                final Vec3 center = LootShipHelper.getWorldCenterPos(level, spot);
                final Vec3 toCenter = center.subtract(eye);
                final double t = toCenter.dot(look);
                final double hitRadius = Math.max(spot.getEffectiveRingRadius(), 0.45);
                if (t < 0.0 || t > EDIT_SEARCH_RADIUS + hitRadius || t >= bestT) {
                    continue;
                }
                final double perpDistSqr = toCenter.lengthSqr() - t * t;
                if (perpDistSqr <= hitRadius * hitRadius) {
                    bestT = t;
                    aimed = spot;
                }
            }
            if (aimed != null) {
                return aimed;
            }
        }
        return requireNearestSpot(source);
    }

    private static Vec3 originPos(final CommandSourceStack source) {
        if (source.getEntity() instanceof ServerPlayer player) {
            return player.getEyePosition();
        }
        return source.getPosition();
    }

    private static Vec3 computeSpawnPosition(final ServerLevel level, final ServerPlayer player) {
        final HitResult hit = player.pick(SPAWN_PICK_REACH, 0.0f, false);
        if (hit.getType() == HitResult.Type.BLOCK && hit instanceof BlockHitResult blockHit) {
            final Direction face = blockHit.getDirection();
            return LootShipHelper.resolveSpawnPos(
                    level,
                    blockHit.getBlockPos(),
                    blockHit.getLocation(),
                    face.getStepX(),
                    face.getStepY(),
                    face.getStepZ(),
                    SPAWN_SURFACE_OFFSET
            );
        }
        return player.getEyePosition().add(player.getLookAngle().scale(3.0));
    }

    private static int toTicksClamped(final int minutes, final int seconds) {
        final long total = ((long) Math.max(0, minutes) * 60L + Math.max(0, seconds)) * 20L;
        return (int) Math.min(LootSpotEntity.MAX_RESPAWN_TICKS, total);
    }

    private static String formatTime(final int ticks) {
        final int totalSec = Math.max(0, (ticks + 19) / 20);
        final int min = totalSec / 60;
        final int sec = totalSec % 60;
        return String.format(Locale.ROOT, "%d:%02d", min, sec);
    }

    private static String fmtCoord(final double v) {
        return String.format(Locale.ROOT, "%.2f", v);
    }

    @Nullable
    private static Integer parseHexColor(final String input) {
        if (input == null) {
            return null;
        }
        String s = input.trim();
        if (s.startsWith("#")) {
            s = s.substring(1);
        } else if (s.startsWith("0x") || s.startsWith("0X")) {
            s = s.substring(2);
        }
        if (!s.matches("[0-9a-fA-F]{6}")) {
            return null;
        }
        try {
            final int val = Integer.parseInt(s, 16);
            return (val >= 0 && val <= 0xFFFFFF) ? val : null;
        } catch (final NumberFormatException e) {
            return null;
        }
    }
}
