package com.physmod.ambient;

import com.mojang.brigadier.arguments.BoolArgumentType;
import com.mojang.brigadier.arguments.DoubleArgumentType;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.suggestion.SuggestionProvider;
import com.physmod.ambient.content.SoundPlayerBlockEntity;
import com.physmod.ambient.pack.AudioDeliveryManager;
import com.physmod.ambient.pack.AutoModpackBridge;
import com.physmod.ambient.pack.SoundLibrary;
import com.physmod.ambient.pack.SoundTrack;
import com.physmod.ambient.play.AmbientAuraSavedData;
import com.physmod.ambient.play.PlaybackEngine;
import com.physmod.ambient.play.PlaylistMode;
import com.physmod.config.PhysModCommonConfig;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.SharedSuggestionProvider;
import net.minecraft.commands.arguments.coordinates.BlockPosArgument;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Admin commands for the ambient sound subsystem (permission 2, command-block safe). Registered as
 * the {@code sound} subtree under {@code /frontmine} ({@code /fm}):
 * <pre>
 *   /fm sound scan    — rescan frontmine/audio/, broadcast the manifest when content changed
 *   /fm sound reload  — rescan + FORCE the manifest broadcast to all online players (runtime re-sync)
 *   /fm sound list    — print the scanned manifest (id, ext, size, sha1, metadata)
 *   /fm sound status  — delivery channel, HTTP state, watcher, AutoModpack mirror, manifest stats
 *   /fm sound aura set|remove|clear|list — entity/player/tag/team proximity ambient sound auras
 *   /fm sound anchor &lt;pos&gt; &lt;targetExpr|none&gt; [radius] [affectSelf] — bind a Sound Player block
 *   /fm sound player &lt;pos&gt; mode|delay|delayRandom|delayRange|sourcePoint — per-block playlist mode,
 *       queue delay and explicit 3D point sound source
 * </pre>
 */
public final class AmbientCommands {

    private static final SuggestionProvider<CommandSourceStack> TRACK_SUGGESTIONS = (ctx, builder) -> {
        final SoundLibrary.Catalog catalog = AudioDeliveryManager.getCatalog();
        if (catalog == null || catalog.isEmpty()) {
            return builder.buildFuture();
        }
        final List<String> ids = new ArrayList<>(catalog.tracks().size());
        for (final SoundTrack track : catalog.tracks()) {
            ids.add(quoteBrigadierStringIfNeeded(track.id()));
        }
        return SharedSuggestionProvider.suggest(ids, builder);
    };

    private static final SuggestionProvider<CommandSourceStack> AURA_ID_SUGGESTIONS = (ctx, builder) -> {
        final ServerLevel level = ctx.getSource().getLevel();
        final List<String> ids = new ArrayList<>();
        for (final String id : AmbientAuraSavedData.get(level).allIds()) {
            ids.add(quoteBrigadierStringIfNeeded(id));
        }
        return SharedSuggestionProvider.suggest(ids, builder);
    };

    private static final SuggestionProvider<CommandSourceStack> TARGET_EXPR_SUGGESTIONS = (ctx, builder) ->
            SharedSuggestionProvider.suggest(collectTargetSuggestions(ctx.getSource(), false), builder);

    private static final SuggestionProvider<CommandSourceStack> ANCHOR_TARGET_SUGGESTIONS = (ctx, builder) ->
            SharedSuggestionProvider.suggest(collectTargetSuggestions(ctx.getSource(), true), builder);

    private AmbientCommands() {
    }

    public static LiteralArgumentBuilder<CommandSourceStack> build() {
        return Commands.literal("sound")
                .requires(source -> source.hasPermission(2))
                .then(Commands.literal("scan")
                        .executes(ctx -> executeRebuild(ctx, false)))
                .then(Commands.literal("reload")
                        .executes(ctx -> executeRebuild(ctx, true)))
                .then(Commands.literal("list")
                        .executes(AmbientCommands::executeList))
                .then(Commands.literal("status")
                        .executes(AmbientCommands::executeStatus))
                .then(buildAura())
                .then(buildAnchor())
                .then(buildPlayerConfig());
    }

    // ------------------------------------------------------------------
    // /fm sound aura set|remove|clear|list
    // ------------------------------------------------------------------

    private static LiteralArgumentBuilder<CommandSourceStack> buildAura() {
        return Commands.literal("aura")
                .then(Commands.literal("set")
                        .then(Commands.argument("id", StringArgumentType.string())
                                .then(Commands.argument("targetExpr", StringArgumentType.string())
                                        .suggests(TARGET_EXPR_SUGGESTIONS)
                                        .then(Commands.argument("trackId", StringArgumentType.string())
                                                .suggests(TRACK_SUGGESTIONS)
                                                .then(Commands.argument("radius", IntegerArgumentType.integer(
                                                                AmbientAuraSavedData.MIN_RADIUS, AmbientAuraSavedData.MAX_RADIUS))
                                                        .executes(ctx -> executeAuraSet(ctx.getSource(),
                                                                StringArgumentType.getString(ctx, "id"),
                                                                StringArgumentType.getString(ctx, "targetExpr"),
                                                                StringArgumentType.getString(ctx, "trackId"),
                                                                IntegerArgumentType.getInteger(ctx, "radius"),
                                                                AmbientAuraSavedData.DEFAULT_VOLUME_PERCENT,
                                                                true, true, false))
                                                        .then(Commands.argument("volume", IntegerArgumentType.integer(
                                                                        AmbientAuraSavedData.MIN_VOLUME_PERCENT, AmbientAuraSavedData.MAX_VOLUME_PERCENT))
                                                                .executes(ctx -> executeAuraSet(ctx.getSource(),
                                                                        StringArgumentType.getString(ctx, "id"),
                                                                        StringArgumentType.getString(ctx, "targetExpr"),
                                                                        StringArgumentType.getString(ctx, "trackId"),
                                                                        IntegerArgumentType.getInteger(ctx, "radius"),
                                                                        IntegerArgumentType.getInteger(ctx, "volume"),
                                                                        true, true, false))
                                                                .then(Commands.argument("spatialFade", BoolArgumentType.bool())
                                                                        .executes(ctx -> executeAuraSet(ctx.getSource(),
                                                                                StringArgumentType.getString(ctx, "id"),
                                                                                StringArgumentType.getString(ctx, "targetExpr"),
                                                                                StringArgumentType.getString(ctx, "trackId"),
                                                                                IntegerArgumentType.getInteger(ctx, "radius"),
                                                                                IntegerArgumentType.getInteger(ctx, "volume"),
                                                                                BoolArgumentType.getBool(ctx, "spatialFade"),
                                                                                true, false))
                                                                        .then(Commands.argument("fadeIn", BoolArgumentType.bool())
                                                                                .executes(ctx -> executeAuraSet(ctx.getSource(),
                                                                                        StringArgumentType.getString(ctx, "id"),
                                                                                        StringArgumentType.getString(ctx, "targetExpr"),
                                                                                        StringArgumentType.getString(ctx, "trackId"),
                                                                                        IntegerArgumentType.getInteger(ctx, "radius"),
                                                                                        IntegerArgumentType.getInteger(ctx, "volume"),
                                                                                        BoolArgumentType.getBool(ctx, "spatialFade"),
                                                                                        BoolArgumentType.getBool(ctx, "fadeIn"),
                                                                                        false))
                                                                                .then(Commands.argument("affectSelf", BoolArgumentType.bool())
                                                                                        .executes(ctx -> executeAuraSet(ctx.getSource(),
                                                                                                StringArgumentType.getString(ctx, "id"),
                                                                                                StringArgumentType.getString(ctx, "targetExpr"),
                                                                                                StringArgumentType.getString(ctx, "trackId"),
                                                                                                IntegerArgumentType.getInteger(ctx, "radius"),
                                                                                                IntegerArgumentType.getInteger(ctx, "volume"),
                                                                                                BoolArgumentType.getBool(ctx, "spatialFade"),
                                                                                                BoolArgumentType.getBool(ctx, "fadeIn"),
                                                                                                BoolArgumentType.getBool(ctx, "affectSelf"))))))))))))
                .then(Commands.literal("remove")
                        .then(Commands.argument("id", StringArgumentType.string())
                                .suggests(AURA_ID_SUGGESTIONS)
                                .executes(ctx -> executeAuraRemove(ctx.getSource(),
                                        StringArgumentType.getString(ctx, "id")))))
                .then(Commands.literal("clear")
                        .executes(ctx -> executeAuraClear(ctx.getSource())))
                .then(Commands.literal("list")
                        .executes(ctx -> executeAuraList(ctx.getSource())));
    }

    private static int executeAuraSet(final CommandSourceStack source,
                                      final String rawId,
                                      final String rawTargetExpr,
                                      final String rawTrackId,
                                      final int radius,
                                      final int volumePercent,
                                      final boolean spatialFade,
                                      final boolean fadeInOnEnter,
                                      final boolean affectSelf) {
        final String cleanId = AmbientAuraSavedData.sanitizeId(rawId);
        if (cleanId.isEmpty()) {
            source.sendFailure(Component.translatable("command.frontmine.sound.aura.invalid_id", rawId));
            return 0;
        }
        final String cleanTarget = AmbientAuraSavedData.sanitizeTargetExpr(rawTargetExpr);
        if (cleanTarget.isEmpty()) {
            source.sendFailure(Component.translatable("command.frontmine.sound.aura.invalid_target", rawTargetExpr));
            return 0;
        }
        final String cleanTrack = AmbientAuraSavedData.sanitizeTrackId(rawTrackId);
        if (cleanTrack.isEmpty()) {
            source.sendFailure(Component.translatable("command.frontmine.sound.aura.invalid_track", rawTrackId));
            return 0;
        }
        final SoundLibrary.Catalog catalog = AudioDeliveryManager.getCatalog();
        if (catalog != null && !catalog.isEmpty() && !catalog.byId().containsKey(cleanTrack)) {
            source.sendFailure(Component.translatable("command.frontmine.sound.aura.track_not_found", cleanTrack));
            return 0;
        }

        final ServerLevel level = source.getLevel();
        final AmbientAuraSavedData.AuraEntry existing = AmbientAuraSavedData.get(level, cleanId);
        final boolean muteVanilla = existing != null && existing.muteVanillaMusic();
        final AmbientAuraSavedData.AuraEntry entry = new AmbientAuraSavedData.AuraEntry(
                cleanId, cleanTarget, cleanTrack, radius, volumePercent,
                spatialFade, fadeInOnEnter, affectSelf, muteVanilla, true);
        if (!AmbientAuraSavedData.upsert(level, entry)) {
            source.sendFailure(Component.translatable("command.frontmine.sound.aura.cap",
                    AmbientAuraSavedData.MAX_AURAS));
            return 0;
        }
        source.sendSuccess(() -> Component.translatable("command.frontmine.sound.aura.set",
                entry.id(), entry.targetExpr(), entry.trackId(), entry.radius(),
                entry.volumePercent(), entry.spatialFade(), entry.fadeInOnEnter(), entry.affectSelf()), true);
        return 1;
    }

    private static int executeAuraRemove(final CommandSourceStack source, final String rawId) {
        final String cleanId = AmbientAuraSavedData.sanitizeId(rawId);
        final ServerLevel level = source.getLevel();
        if (cleanId.isEmpty() || !AmbientAuraSavedData.remove(level, cleanId)) {
            source.sendFailure(Component.translatable("command.frontmine.sound.aura.not_found", rawId));
            return 0;
        }
        PlaybackEngine.onAuraRemoved(level, cleanId);
        source.sendSuccess(() -> Component.translatable("command.frontmine.sound.aura.removed", cleanId), true);
        return 1;
    }

    private static int executeAuraClear(final CommandSourceStack source) {
        final ServerLevel level = source.getLevel();
        final List<String> ids = AmbientAuraSavedData.get(level).allIds();
        final int count = AmbientAuraSavedData.clear(level);
        if (count == 0) {
            source.sendSuccess(() -> Component.translatable("command.frontmine.sound.aura.empty"), false);
            return 0;
        }
        PlaybackEngine.onAurasCleared(level, ids);
        source.sendSuccess(() -> Component.translatable("command.frontmine.sound.aura.cleared", count), true);
        return count;
    }

    private static int executeAuraList(final CommandSourceStack source) {
        final ServerLevel level = source.getLevel();
        final Collection<AmbientAuraSavedData.AuraEntry> all = AmbientAuraSavedData.all(level);
        if (all.isEmpty()) {
            source.sendSuccess(() -> Component.translatable("command.frontmine.sound.aura.empty"), false);
            return 0;
        }
        source.sendSuccess(() -> Component.translatable("command.frontmine.sound.aura.list_header",
                all.size(), level.dimension().location().toString()), false);
        for (final AmbientAuraSavedData.AuraEntry a : all) {
            source.sendSuccess(() -> Component.translatable("command.frontmine.sound.aura.list_entry",
                    a.id(),
                    a.enabled() ? "ON" : "OFF",
                    a.targetExpr(),
                    a.trackId(),
                    a.radius(),
                    a.volumePercent(),
                    a.spatialFade(),
                    a.fadeInOnEnter(),
                    a.affectSelf()), false);
        }
        return all.size();
    }

    // ------------------------------------------------------------------
    // /fm sound anchor <pos> <targetExpr|none> [radius] [affectSelf]
    // ------------------------------------------------------------------

    private static LiteralArgumentBuilder<CommandSourceStack> buildAnchor() {
        return Commands.literal("anchor")
                .then(Commands.argument("pos", BlockPosArgument.blockPos())
                        .then(Commands.argument("targetExpr", StringArgumentType.string())
                                .suggests(ANCHOR_TARGET_SUGGESTIONS)
                                .executes(ctx -> executeAnchor(ctx.getSource(),
                                        BlockPosArgument.getLoadedBlockPos(ctx, "pos"),
                                        StringArgumentType.getString(ctx, "targetExpr"),
                                        null, null))
                                .then(Commands.argument("radius", IntegerArgumentType.integer(
                                                SoundPlayerBlockEntity.MIN_FADE_DISTANCE, SoundPlayerBlockEntity.MAX_FADE_DISTANCE))
                                        .executes(ctx -> executeAnchor(ctx.getSource(),
                                                BlockPosArgument.getLoadedBlockPos(ctx, "pos"),
                                                StringArgumentType.getString(ctx, "targetExpr"),
                                                IntegerArgumentType.getInteger(ctx, "radius"),
                                                null))
                                        .then(Commands.argument("affectSelf", BoolArgumentType.bool())
                                                .executes(ctx -> executeAnchor(ctx.getSource(),
                                                        BlockPosArgument.getLoadedBlockPos(ctx, "pos"),
                                                        StringArgumentType.getString(ctx, "targetExpr"),
                                                        IntegerArgumentType.getInteger(ctx, "radius"),
                                                        BoolArgumentType.getBool(ctx, "affectSelf")))))));
    }

    private static int executeAnchor(final CommandSourceStack source,
                                     final BlockPos pos,
                                     final String rawTargetExpr,
                                     @Nullable final Integer radiusOverride,
                                     @Nullable final Boolean affectSelfOverride) {
        final ServerLevel level = source.getLevel();
        if (!(level.getBlockEntity(pos) instanceof SoundPlayerBlockEntity be)) {
            source.sendFailure(Component.translatable("command.frontmine.sound.anchor.not_found",
                    pos.getX(), pos.getY(), pos.getZ()));
            return 0;
        }
        final int nextRadius = radiusOverride != null ? radiusOverride : be.getFadeDistance();
        final boolean nextAffectSelf = affectSelfOverride != null ? affectSelfOverride : be.isAffectAnchorSelf();
        final String trimmed = rawTargetExpr == null ? "" : rawTargetExpr.trim();
        if (trimmed.isEmpty() || "none".equalsIgnoreCase(trimmed) || "clear".equalsIgnoreCase(trimmed)) {
            be.applyConfig(be.getMode(), be.getVolumePercent(), be.getFadeMode(),
                    be.getTimeGate(), be.getWeatherGate(), be.isMuteVanillaMusic(),
                    be.isServerSync(), be.isFadeInOnEnter(), be.isSpatialFade(),
                    nextRadius, "", nextAffectSelf,
                    be.getDelayMinTicks(), be.getDelayMaxTicks(), be.isDelayRandom(),
                    be.hasPointSource(), be.getPointX(), be.getPointY(), be.getPointZ(), be.getTracks());
            source.sendSuccess(() -> Component.translatable("command.frontmine.sound.anchor.cleared",
                    pos.getX(), pos.getY(), pos.getZ()), true);
            return 1;
        }
        final String cleanTarget = AmbientAuraSavedData.sanitizeTargetExpr(trimmed);
        if (cleanTarget.isEmpty()) {
            source.sendFailure(Component.translatable("command.frontmine.sound.aura.invalid_target", rawTargetExpr));
            return 0;
        }
        be.applyConfig(be.getMode(), be.getVolumePercent(), be.getFadeMode(),
                be.getTimeGate(), be.getWeatherGate(), be.isMuteVanillaMusic(),
                be.isServerSync(), be.isFadeInOnEnter(), be.isSpatialFade(),
                nextRadius, cleanTarget, nextAffectSelf,
                be.getDelayMinTicks(), be.getDelayMaxTicks(), be.isDelayRandom(),
                be.hasPointSource(), be.getPointX(), be.getPointY(), be.getPointZ(), be.getTracks());
        source.sendSuccess(() -> Component.translatable("command.frontmine.sound.anchor.set",
                pos.getX(), pos.getY(), pos.getZ(), cleanTarget, nextRadius, nextAffectSelf), true);
        return 1;
    }

    // ------------------------------------------------------------------
    // /fm sound player <pos> mode|delay|delayRandom|delayRange|sourcePoint
    // ------------------------------------------------------------------

    private static LiteralArgumentBuilder<CommandSourceStack> buildPlayerConfig() {
        return Commands.literal("player")
                .then(Commands.argument("pos", BlockPosArgument.blockPos())
                        .then(Commands.literal("mode")
                                .then(Commands.argument("mode", StringArgumentType.word())
                                        .suggests((ctx, builder) -> SharedSuggestionProvider.suggest(
                                                new String[]{"loop", "shuffle", "once"}, builder))
                                        .executes(ctx -> executePlayerMode(ctx.getSource(),
                                                BlockPosArgument.getLoadedBlockPos(ctx, "pos"),
                                                StringArgumentType.getString(ctx, "mode")))))
                        .then(Commands.literal("delay")
                                .then(Commands.argument("seconds", IntegerArgumentType.integer(0, 600))
                                        .executes(ctx -> executePlayerDelay(ctx.getSource(),
                                                BlockPosArgument.getLoadedBlockPos(ctx, "pos"),
                                                IntegerArgumentType.getInteger(ctx, "seconds")))))
                        .then(Commands.literal("delayRandom")
                                .then(Commands.argument("on", BoolArgumentType.bool())
                                        .executes(ctx -> executePlayerDelayRandom(ctx.getSource(),
                                                BlockPosArgument.getLoadedBlockPos(ctx, "pos"),
                                                BoolArgumentType.getBool(ctx, "on")))))
                        .then(Commands.literal("delayRange")
                                .then(Commands.argument("minSec", IntegerArgumentType.integer(0, 600))
                                        .then(Commands.argument("maxSec", IntegerArgumentType.integer(0, 600))
                                                .executes(ctx -> executePlayerDelayRange(ctx.getSource(),
                                                        BlockPosArgument.getLoadedBlockPos(ctx, "pos"),
                                                        IntegerArgumentType.getInteger(ctx, "minSec"),
                                                        IntegerArgumentType.getInteger(ctx, "maxSec"))))))
                        .then(Commands.literal("sourcePoint")
                                .then(Commands.literal("clear")
                                        .executes(ctx -> executePlayerSourcePointClear(ctx.getSource(),
                                                BlockPosArgument.getLoadedBlockPos(ctx, "pos"))))
                                .then(Commands.argument("x", DoubleArgumentType.doubleArg())
                                        .then(Commands.argument("y", DoubleArgumentType.doubleArg())
                                                .then(Commands.argument("z", DoubleArgumentType.doubleArg())
                                                        .executes(ctx -> executePlayerSourcePoint(ctx.getSource(),
                                                                BlockPosArgument.getLoadedBlockPos(ctx, "pos"),
                                                                DoubleArgumentType.getDouble(ctx, "x"),
                                                                DoubleArgumentType.getDouble(ctx, "y"),
                                                                DoubleArgumentType.getDouble(ctx, "z"))))))));
    }

    /** Resolves the Sound Player BE at {@code pos} or sends the shared not-found failure (mirrors executeAnchor). */
    @Nullable
    private static SoundPlayerBlockEntity resolvePlayer(final CommandSourceStack source, final BlockPos pos) {
        final ServerLevel level = source.getLevel();
        if (!(level.getBlockEntity(pos) instanceof SoundPlayerBlockEntity be)) {
            source.sendFailure(Component.translatable("command.frontmine.sound.player.not_found",
                    pos.getX(), pos.getY(), pos.getZ()));
            return null;
        }
        return be;
    }

    /** Pass-through applyConfig: only mode + queue delay change; every other field keeps its current value. */
    private static void applyPlayerQueue(final SoundPlayerBlockEntity be, final PlaylistMode mode,
                                         final int delayMinTicks, final int delayMaxTicks, final boolean delayRandom) {
        be.applyConfig(mode, be.getVolumePercent(), be.getFadeMode(),
                be.getTimeGate(), be.getWeatherGate(), be.isMuteVanillaMusic(),
                be.isServerSync(), be.isFadeInOnEnter(), be.isSpatialFade(),
                be.getFadeDistance(), be.getAnchorTarget(), be.isAffectAnchorSelf(),
                delayMinTicks, delayMaxTicks, delayRandom,
                be.hasPointSource(), be.getPointX(), be.getPointY(), be.getPointZ(), be.getTracks());
    }

    private static int executePlayerMode(final CommandSourceStack source, final BlockPos pos, final String rawMode) {
        final SoundPlayerBlockEntity be = resolvePlayer(source, pos);
        if (be == null) {
            return 0;
        }
        final PlaylistMode mode = switch (rawMode.toLowerCase(Locale.ROOT)) {
            case "loop" -> PlaylistMode.LOOP;
            case "shuffle" -> PlaylistMode.SHUFFLE;
            case "once" -> PlaylistMode.PLAY_ONCE;
            default -> null;
        };
        if (mode == null) {
            source.sendFailure(Component.translatable("command.frontmine.sound.player.mode.invalid", rawMode));
            return 0;
        }
        applyPlayerQueue(be, mode, be.getDelayMinTicks(), be.getDelayMaxTicks(), be.isDelayRandom());
        source.sendSuccess(() -> Component.translatable("command.frontmine.sound.player.mode.set",
                pos.getX(), pos.getY(), pos.getZ(), mode.name().toLowerCase(Locale.ROOT)), true);
        return 1;
    }

    private static int executePlayerDelay(final CommandSourceStack source, final BlockPos pos, final int seconds) {
        final SoundPlayerBlockEntity be = resolvePlayer(source, pos);
        if (be == null) {
            return 0;
        }
        final int min = seconds * 20;
        final int max = Math.max(min, be.getDelayMaxTicks());
        applyPlayerQueue(be, be.getMode(), min, max, be.isDelayRandom());
        source.sendSuccess(() -> Component.translatable("command.frontmine.sound.player.delay.set",
                pos.getX(), pos.getY(), pos.getZ(), seconds), true);
        return 1;
    }

    private static int executePlayerDelayRandom(final CommandSourceStack source, final BlockPos pos, final boolean on) {
        final SoundPlayerBlockEntity be = resolvePlayer(source, pos);
        if (be == null) {
            return 0;
        }
        applyPlayerQueue(be, be.getMode(), be.getDelayMinTicks(), be.getDelayMaxTicks(), on);
        source.sendSuccess(() -> Component.translatable("command.frontmine.sound.player.delay_random.set",
                pos.getX(), pos.getY(), pos.getZ(), on ? "on" : "off"), true);
        return 1;
    }

    private static int executePlayerDelayRange(final CommandSourceStack source, final BlockPos pos,
                                               final int minSec, final int maxSec) {
        final SoundPlayerBlockEntity be = resolvePlayer(source, pos);
        if (be == null) {
            return 0;
        }
        if (maxSec < minSec) {
            source.sendFailure(Component.translatable("command.frontmine.sound.player.delay_range.invalid",
                    maxSec, minSec));
            return 0;
        }
        applyPlayerQueue(be, be.getMode(), minSec * 20, maxSec * 20, be.isDelayRandom());
        source.sendSuccess(() -> Component.translatable("command.frontmine.sound.player.delay_range.set",
                pos.getX(), pos.getY(), pos.getZ(), minSec, maxSec), true);
        return 1;
    }

    private static int executePlayerSourcePoint(final CommandSourceStack source, final BlockPos pos,
                                                final double x, final double y, final double z) {
        final SoundPlayerBlockEntity be = resolvePlayer(source, pos);
        if (be == null) {
            return 0;
        }
        // Brigadier's double parser accepts NaN/Infinity literals — reject them (server authority).
        if (!Double.isFinite(x) || !Double.isFinite(y) || !Double.isFinite(z)) {
            source.sendFailure(Component.translatable("command.frontmine.sound.player.source_point.invalid"));
            return 0;
        }
        be.setPointSource(true, x, y, z);
        source.sendSuccess(() -> Component.translatable("command.frontmine.sound.player.source_point.set",
                pos.getX(), pos.getY(), pos.getZ(),
                String.format(Locale.ROOT, "%.2f", x),
                String.format(Locale.ROOT, "%.2f", y),
                String.format(Locale.ROOT, "%.2f", z)), true);
        return 1;
    }

    private static int executePlayerSourcePointClear(final CommandSourceStack source, final BlockPos pos) {
        final SoundPlayerBlockEntity be = resolvePlayer(source, pos);
        if (be == null) {
            return 0;
        }
        be.setPointSource(false, 0.0, 0.0, 0.0);
        source.sendSuccess(() -> Component.translatable("command.frontmine.sound.player.source_point.cleared",
                pos.getX(), pos.getY(), pos.getZ()), true);
        return 1;
    }

    // ------------------------------------------------------------------
    // Existing /fm sound scan|reload|list|status
    // ------------------------------------------------------------------

    private static int executeRebuild(final CommandContext<CommandSourceStack> ctx, final boolean force) {
        final CommandSourceStack source = ctx.getSource();
        if (!PhysModCommonConfig.isAmbientEnabled()) {
            source.sendFailure(Component.translatable("command.frontmine.ambient.disabled"));
            return 0;
        }
        source.sendSuccess(() -> Component.translatable(force
                ? "command.frontmine.sound.reload.started"
                : "command.frontmine.sound.scan.started"), false);
        // reload (force) broadcasts the manifest to everyone even when the library is unchanged.
        AudioDeliveryManager.rebuildNow(force, source);
        return 1;
    }

    private static int executeList(final CommandContext<CommandSourceStack> ctx) {
        final CommandSourceStack source = ctx.getSource();
        final SoundLibrary.Catalog catalog = AudioDeliveryManager.getCatalog();
        if (catalog == null) {
            source.sendFailure(Component.translatable("command.frontmine.sound.list.none"));
            return 0;
        }
        if (catalog.isEmpty()) {
            source.sendSuccess(() -> Component.translatable("command.frontmine.ambient.empty",
                    catalog.directory().toString()), false);
            return 0;
        }
        source.sendSuccess(() -> Component.translatable("command.frontmine.sound.list.header",
                catalog.tracks().size()), false);
        for (final SoundTrack track : catalog.tracks()) {
            source.sendSuccess(() -> Component.translatable("command.frontmine.sound.list.entry",
                    track.id(),
                    track.category(),
                    track.format().extension(),
                    track.stereo() ? "stereo" : "mono",
                    track.stream() ? "stream" : "preload",
                    String.format(Locale.ROOT, "%.1fs", track.durationSeconds()),
                    track.sizeBytes() / 1024,
                    track.sha1().isEmpty() ? "-" : track.sha1().substring(0, 8)), false);
        }
        return catalog.tracks().size();
    }

    private static int executeStatus(final CommandContext<CommandSourceStack> ctx) {
        final CommandSourceStack source = ctx.getSource();
        final SoundLibrary.Catalog catalog = AudioDeliveryManager.getCatalog();
        final String urlBase = AudioDeliveryManager.getFilesBaseUrl();

        source.sendSuccess(() -> Component.translatable("command.frontmine.sound.status.channel",
                urlBase == null ? "-" : urlBase), false);
        source.sendSuccess(() -> Component.translatable("command.frontmine.sound.status.http",
                AudioDeliveryManager.isHttpRunning(),
                AudioDeliveryManager.getHttpPort(),
                urlBase == null ? "-" : urlBase), false);
        source.sendSuccess(() -> Component.translatable("command.frontmine.sound.status.watcher",
                AudioDeliveryManager.isWatcherRunning()), false);
        source.sendSuccess(() -> Component.translatable("command.frontmine.sound.status.automodpack",
                AutoModpackBridge.isActive()), false);
        if (catalog == null) {
            source.sendSuccess(() -> Component.translatable("command.frontmine.sound.status.manifest.none"), false);
        } else {
            source.sendSuccess(() -> Component.translatable("command.frontmine.sound.status.manifest",
                    catalog.tracks().size(),
                    String.format(Locale.ROOT, "%.2f", catalog.totalBytes() / (1024.0 * 1024.0)),
                    catalog.fingerprint()), false);
        }
        source.sendSuccess(() -> Component.translatable("command.frontmine.sound.status.delivery",
                PhysModCommonConfig.isAmbientEnabled(),
                source.getServer().getPlayerList().getPlayerCount(),
                catalog == null ? 0 : catalog.tracks().size()), false);
        return 1;
    }

    // ------------------------------------------------------------------
    // Suggestion helpers
    // ------------------------------------------------------------------

    private static Set<String> collectTargetSuggestions(final CommandSourceStack source, final boolean includeNone) {
        final Set<String> out = new LinkedHashSet<>();
        if (includeNone) {
            out.add("none");
        }
        out.add(quoteBrigadierStringIfNeeded("tag:boss"));
        out.add(quoteBrigadierStringIfNeeded("team:hunters"));
        for (final String teamName : source.getAllTeams()) {
            out.add(quoteBrigadierStringIfNeeded("team:" + teamName));
        }
        for (final String playerName : source.getOnlinePlayerNames()) {
            out.add(quoteBrigadierStringIfNeeded(playerName));
        }
        return out;
    }

    private static String quoteBrigadierStringIfNeeded(final String value) {
        if (value == null || value.isEmpty()) {
            return "\"\"";
        }
        boolean needsQuotes = false;
        for (int i = 0; i < value.length(); i++) {
            final char c = value.charAt(i);
            final boolean allowedUnquoted = (c >= '0' && c <= '9')
                    || (c >= 'A' && c <= 'Z')
                    || (c >= 'a' && c <= 'z')
                    || c == '_' || c == '-' || c == '.' || c == '+';
            if (!allowedUnquoted) {
                needsQuotes = true;
                break;
            }
        }
        if (!needsQuotes) {
            return value;
        }
        return "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }
}
