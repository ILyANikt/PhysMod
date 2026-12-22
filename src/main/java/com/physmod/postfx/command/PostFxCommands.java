package com.physmod.postfx.command;

import com.mojang.brigadier.arguments.BoolArgumentType;
import com.mojang.brigadier.arguments.FloatArgumentType;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.ArgumentBuilder;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.suggestion.SuggestionProvider;
import com.physmod.postfx.data.PostFxPresetSavedData;
import com.physmod.postfx.data.VisualFieldSavedData;
import com.physmod.postfx.model.BuiltInAtmospheres;
import com.physmod.postfx.model.BuiltInPresets;
import com.physmod.postfx.model.PlayerEffectLayer;
import com.physmod.postfx.model.PostFxBlendMode;
import com.physmod.postfx.model.PostFxClipboard;
import com.physmod.postfx.model.PostFxPreset;
import com.physmod.postfx.model.PostFxRenderLayer;
import com.physmod.postfx.model.VisualFieldConfig;
import com.physmod.postfx.model.ZoneEffectLayer;
import com.physmod.postfx.model.ZoneFilter;
import com.physmod.postfx.network.PostFxNetwork;
import com.physmod.postfx.pack.PostFxAssetCatalog;
import com.physmod.postfx.pack.PostFxDeliveryManager;
import com.physmod.postfx.play.PostFxAuraSavedData;
import com.physmod.postfx.play.PostFxServerEngine;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.SharedSuggestionProvider;
import net.minecraft.commands.arguments.EntityArgument;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.ToIntFunction;

/**
 * Full {@code /frontmine fx ...} ({@code /fm fx ...}) command subtree (OP level 2; works from
 * players, server console, and command blocks).
 */
public final class PostFxCommands {

    private static final int DEFAULT_LAYER_PRIORITY = 100;
    private static final int DEFAULT_DURATION = -1;
    private static final int DEFAULT_FADE_IN = 10;
    private static final int DEFAULT_FADE_OUT = 10;

    private static final SuggestionProvider<CommandSourceStack> PRESET_SUGGESTIONS = (ctx, builder) -> {
        final MinecraftServer server = ctx.getSource().getServer();
        return SharedSuggestionProvider.suggest(PostFxPresetSavedData.get(server).allIds(), builder);
    };

    private static final SuggestionProvider<CommandSourceStack> BLEND_SUGGESTIONS = (ctx, builder) -> {
        final List<String> names = new ArrayList<>();
        for (final PostFxBlendMode m : PostFxBlendMode.values()) {
            names.add(m.serializedName());
        }
        return SharedSuggestionProvider.suggest(names, builder);
    };

    private static final SuggestionProvider<CommandSourceStack> LAYER_SUGGESTIONS = (ctx, builder) -> {
        final List<String> names = new ArrayList<>();
        for (final PostFxRenderLayer l : PostFxRenderLayer.values()) {
            names.add(l.serializedName());
        }
        return SharedSuggestionProvider.suggest(names, builder);
    };

    private static final SuggestionProvider<CommandSourceStack> BLEND_OVERRIDE_SUGGESTIONS = (ctx, builder) -> {
        final List<String> names = new ArrayList<>();
        names.add("default");
        for (final PostFxBlendMode m : PostFxBlendMode.values()) {
            names.add(m.serializedName());
        }
        return SharedSuggestionProvider.suggest(names, builder);
    };

    private static final SuggestionProvider<CommandSourceStack> LAYER_OVERRIDE_SUGGESTIONS = (ctx, builder) -> {
        final List<String> names = new ArrayList<>();
        names.add("default");
        for (final PostFxRenderLayer l : PostFxRenderLayer.values()) {
            names.add(l.serializedName());
        }
        return SharedSuggestionProvider.suggest(names, builder);
    };

    private static final SuggestionProvider<CommandSourceStack> ZONE_SUGGESTIONS = (ctx, builder) -> {
        final ServerLevel level = ctx.getSource().getLevel();
        final List<String> names = new ArrayList<>();
        for (final VisualFieldSavedData.Entry e : VisualFieldSavedData.get(level).values()) {
            if (!e.config().name().isEmpty()) {
                names.add(quoteBrigadierStringIfNeeded(e.config().name()));
            } else {
                names.add(e.pos().getX() + "_" + e.pos().getY() + "_" + e.pos().getZ());
            }
        }
        return SharedSuggestionProvider.suggest(names, builder);
    };

    /**
     * Wraps a Brigadier {@code StringArgumentType.string()} suggestion in double quotes whenever
     * it contains spaces or non-ASCII characters (such as Cyrillic) that Brigadier rejects in
     * unquoted tokens.
     */
    private static String quoteBrigadierStringIfNeeded(final String value) {
        if (value.isEmpty()) {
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
        final String escaped = value.replace("\\", "\\\\").replace("\"", "\\\"");
        return "\"" + escaped + "\"";
    }

    private static final SuggestionProvider<CommandSourceStack> FILTER_MODE_SUGGESTIONS = (ctx, builder) ->
            SharedSuggestionProvider.suggest(List.of("blacklist", "whitelist"), builder);

    private static final SuggestionProvider<CommandSourceStack> PRESET_OR_NONE_SUGGESTIONS = (ctx, builder) -> {
        final List<String> names = new ArrayList<>();
        names.add("none");
        names.addAll(PostFxPresetSavedData.get(ctx.getSource().getServer()).allIds());
        return SharedSuggestionProvider.suggest(names, builder);
    };

    private static final SuggestionProvider<CommandSourceStack> ATMO_OR_NONE_SUGGESTIONS = (ctx, builder) -> {
        final List<String> names = new ArrayList<>();
        names.add("none");
        names.addAll(BuiltInAtmospheres.allIds());
        return SharedSuggestionProvider.suggest(names, builder);
    };

    private static final SuggestionProvider<CommandSourceStack> AURA_ID_SUGGESTIONS = (ctx, builder) -> {
        final ServerLevel level = ctx.getSource().getLevel();
        final List<String> ids = new ArrayList<>();
        for (final String id : PostFxAuraSavedData.get(level).allIds()) {
            ids.add(quoteBrigadierStringIfNeeded(id));
        }
        return SharedSuggestionProvider.suggest(ids, builder);
    };

    private static final SuggestionProvider<CommandSourceStack> TARGET_EXPR_SUGGESTIONS = (ctx, builder) ->
            SharedSuggestionProvider.suggest(collectTargetSuggestions(ctx.getSource(), false), builder);

    private static final SuggestionProvider<CommandSourceStack> ANCHOR_TARGET_SUGGESTIONS = (ctx, builder) ->
            SharedSuggestionProvider.suggest(collectTargetSuggestions(ctx.getSource(), true), builder);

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

    private PostFxCommands() {
    }

    public static LiteralArgumentBuilder<CommandSourceStack> build() {
        return Commands.literal("fx")
                .requires(source -> source.hasPermission(2))
                .then(buildApply())
                .then(buildShader())
                .then(buildTint())
                .then(buildClear())
                .then(buildPreset())
                .then(buildZone())
                .then(buildAura())
                .then(Commands.literal("status")
                        .executes(ctx -> executeStatus(ctx.getSource())))
                .then(Commands.literal("reload")
                        .executes(ctx -> executeReload(ctx.getSource())));
    }

    // ------------------------------------------------------------------
    // /fm fx apply <targets> <layerId> <presetId> [infinite|durationTicks] [fadeIn] [fadeOut] [strength] [blendMode] [renderLayer] [priority]
    // ------------------------------------------------------------------

    private static <T extends ArgumentBuilder<CommandSourceStack, T>> T attachApplyTail(
            final T branch,
            final ToIntFunction<CommandContext<CommandSourceStack>> durationGetter) {
        return branch
                .executes(ctx -> executeApply(ctx.getSource(),
                        EntityArgument.getPlayers(ctx, "targets"),
                        StringArgumentType.getString(ctx, "layerId"),
                        StringArgumentType.getString(ctx, "presetId"),
                        durationGetter.applyAsInt(ctx),
                        DEFAULT_FADE_IN, DEFAULT_FADE_OUT,
                        1.0f, null, null, DEFAULT_LAYER_PRIORITY))
                .then(Commands.argument("fadeIn", IntegerArgumentType.integer(0, PlayerEffectLayer.MAX_FADE_TICKS))
                        .executes(ctx -> executeApply(ctx.getSource(),
                                EntityArgument.getPlayers(ctx, "targets"),
                                StringArgumentType.getString(ctx, "layerId"),
                                StringArgumentType.getString(ctx, "presetId"),
                                durationGetter.applyAsInt(ctx),
                                IntegerArgumentType.getInteger(ctx, "fadeIn"),
                                DEFAULT_FADE_OUT, 1.0f, null, null, DEFAULT_LAYER_PRIORITY))
                        .then(Commands.argument("fadeOut", IntegerArgumentType.integer(0, PlayerEffectLayer.MAX_FADE_TICKS))
                                .executes(ctx -> executeApply(ctx.getSource(),
                                        EntityArgument.getPlayers(ctx, "targets"),
                                        StringArgumentType.getString(ctx, "layerId"),
                                        StringArgumentType.getString(ctx, "presetId"),
                                        durationGetter.applyAsInt(ctx),
                                        IntegerArgumentType.getInteger(ctx, "fadeIn"),
                                        IntegerArgumentType.getInteger(ctx, "fadeOut"),
                                        1.0f, null, null, DEFAULT_LAYER_PRIORITY))
                                .then(Commands.argument("strength", FloatArgumentType.floatArg(0.0f, 1.0f))
                                        .executes(ctx -> executeApply(ctx.getSource(),
                                                EntityArgument.getPlayers(ctx, "targets"),
                                                StringArgumentType.getString(ctx, "layerId"),
                                                StringArgumentType.getString(ctx, "presetId"),
                                                durationGetter.applyAsInt(ctx),
                                                IntegerArgumentType.getInteger(ctx, "fadeIn"),
                                                IntegerArgumentType.getInteger(ctx, "fadeOut"),
                                                FloatArgumentType.getFloat(ctx, "strength"),
                                                null, null, DEFAULT_LAYER_PRIORITY))
                                        .then(Commands.argument("blendMode", StringArgumentType.word())
                                                .suggests(BLEND_SUGGESTIONS)
                                                .executes(ctx -> executeApply(ctx.getSource(),
                                                        EntityArgument.getPlayers(ctx, "targets"),
                                                        StringArgumentType.getString(ctx, "layerId"),
                                                        StringArgumentType.getString(ctx, "presetId"),
                                                        durationGetter.applyAsInt(ctx),
                                                        IntegerArgumentType.getInteger(ctx, "fadeIn"),
                                                        IntegerArgumentType.getInteger(ctx, "fadeOut"),
                                                        FloatArgumentType.getFloat(ctx, "strength"),
                                                        StringArgumentType.getString(ctx, "blendMode"),
                                                        null, DEFAULT_LAYER_PRIORITY))
                                                .then(Commands.argument("renderLayer", StringArgumentType.word())
                                                        .suggests(LAYER_SUGGESTIONS)
                                                        .executes(ctx -> executeApply(ctx.getSource(),
                                                                EntityArgument.getPlayers(ctx, "targets"),
                                                                StringArgumentType.getString(ctx, "layerId"),
                                                                StringArgumentType.getString(ctx, "presetId"),
                                                                durationGetter.applyAsInt(ctx),
                                                                IntegerArgumentType.getInteger(ctx, "fadeIn"),
                                                                IntegerArgumentType.getInteger(ctx, "fadeOut"),
                                                                FloatArgumentType.getFloat(ctx, "strength"),
                                                                StringArgumentType.getString(ctx, "blendMode"),
                                                                StringArgumentType.getString(ctx, "renderLayer"),
                                                                DEFAULT_LAYER_PRIORITY))
                                                        .then(Commands.argument("priority", IntegerArgumentType.integer(
                                                                        VisualFieldConfig.MIN_PRIORITY, VisualFieldConfig.MAX_PRIORITY))
                                                                .executes(ctx -> executeApply(ctx.getSource(),
                                                                        EntityArgument.getPlayers(ctx, "targets"),
                                                                        StringArgumentType.getString(ctx, "layerId"),
                                                                        StringArgumentType.getString(ctx, "presetId"),
                                                                        durationGetter.applyAsInt(ctx),
                                                                        IntegerArgumentType.getInteger(ctx, "fadeIn"),
                                                                        IntegerArgumentType.getInteger(ctx, "fadeOut"),
                                                                        FloatArgumentType.getFloat(ctx, "strength"),
                                                                        StringArgumentType.getString(ctx, "blendMode"),
                                                                        StringArgumentType.getString(ctx, "renderLayer"),
                                                                        IntegerArgumentType.getInteger(ctx, "priority")))))))));
    }

    private static LiteralArgumentBuilder<CommandSourceStack> buildApply() {
        return Commands.literal("apply")
                .then(Commands.argument("targets", EntityArgument.players())
                        .then(Commands.argument("layerId", StringArgumentType.string())
                                .then(Commands.argument("presetId", StringArgumentType.string())
                                        .suggests(PRESET_SUGGESTIONS)
                                        .executes(ctx -> executeApply(ctx.getSource(),
                                                EntityArgument.getPlayers(ctx, "targets"),
                                                StringArgumentType.getString(ctx, "layerId"),
                                                StringArgumentType.getString(ctx, "presetId"),
                                                DEFAULT_DURATION, DEFAULT_FADE_IN, DEFAULT_FADE_OUT,
                                                1.0f, null, null, DEFAULT_LAYER_PRIORITY))
                                        .then(attachApplyTail(Commands.literal("infinite"), ctx -> -1))
                                        .then(attachApplyTail(
                                                Commands.argument("durationTicks", IntegerArgumentType.integer(-1, PlayerEffectLayer.MAX_DURATION_TICKS)),
                                                ctx -> IntegerArgumentType.getInteger(ctx, "durationTicks"))))));
    }

    private static int executeApply(final CommandSourceStack source,
                                    final Collection<ServerPlayer> targets,
                                    final String rawLayerId,
                                    final String presetId,
                                    final int durationTicks,
                                    final int fadeIn,
                                    final int fadeOut,
                                    final float strength,
                                    final String blendName,
                                    final String renderLayerName,
                                    final int priority) {
        final PostFxPreset base = PostFxPresetSavedData.get(source.getServer()).getPreset(presetId);
        if (base == null) {
            source.sendFailure(Component.translatable("command.frontmine.postfx.preset.not_found", presetId));
            return 0;
        }
        PostFxPreset.Builder builder = base.toBuilder();
        if (blendName != null) {
            final PostFxBlendMode bm = PostFxBlendMode.byNameOrNull(blendName);
            if (bm == null) {
                source.sendFailure(Component.translatable("command.frontmine.postfx.invalid_blend", blendName));
                return 0;
            }
            builder.blendMode(bm);
        }
        if (renderLayerName != null) {
            final PostFxRenderLayer rl = PostFxRenderLayer.byNameOrNull(renderLayerName);
            if (rl == null) {
                source.sendFailure(Component.translatable("command.frontmine.postfx.invalid_layer", renderLayerName));
                return 0;
            }
            builder.renderLayer(rl);
        }
        final PostFxPreset resolved = builder.build();
        final String cleanLayerId = PostFxPreset.sanitizeId(rawLayerId);
        if (cleanLayerId.isEmpty()) {
            source.sendFailure(Component.translatable("command.frontmine.postfx.invalid_id", rawLayerId));
            return 0;
        }

        int applied = 0;
        for (final ServerPlayer sp : targets) {
            final long now = sp.serverLevel().getGameTime();
            final PlayerEffectLayer layer = new PlayerEffectLayer(
                    cleanLayerId, resolved, priority, strength, durationTicks, fadeIn, fadeOut, now);
            if (PostFxServerEngine.applyLayer(sp, layer)) {
                applied++;
            }
        }
        final int finalApplied = applied;
        source.sendSuccess(() -> Component.translatable("command.frontmine.postfx.applied",
                resolved.id(), cleanLayerId, finalApplied), true);
        return applied;
    }

    // ------------------------------------------------------------------
    // /fm fx shader <targets> <layerId> <shaderId> [infinite|durationTicks] [fadeIn] [fadeOut] [strength] [p1] [p2] [p3] [p4]
    // ------------------------------------------------------------------

    private static final List<String> BUILTIN_SHADER_SUGGESTIONS = List.of(
            "builtin:rain_lens", "builtin:analog_vhs", "builtin:cyber_glitch", "builtin:radial_speed",
            "builtin:drunk_double", "builtin:underwater_caustics", "builtin:frost_refract",
            "builtin:heat_shimmer", "builtin:camera_shake", "builtin:psychosis_tunnel",
            "builtin:solarize_anomaly", "builtin:shockwave_pulse",
            "builtin:radiation_particles", "builtin:glitch_borders", "builtin:cctv_cam"
    );

    private static final Map<String, String> BUILTIN_SHADER_ALIASES;

    static {
        final Map<String, String> map = new LinkedHashMap<>();
        for (final String fullId : BUILTIN_SHADER_SUGGESTIONS) {
            final int colon = fullId.indexOf(':');
            if (colon >= 0 && colon + 1 < fullId.length()) {
                map.put(fullId.substring(colon + 1), fullId);
            }
        }
        BUILTIN_SHADER_ALIASES = Collections.unmodifiableMap(map);
    }

    private static final SuggestionProvider<CommandSourceStack> SHADER_SUGGESTIONS = (ctx, builder) -> {
        final Set<String> ids = new LinkedHashSet<>();
        ids.addAll(BUILTIN_SHADER_ALIASES.keySet());
        for (final String id : BUILTIN_SHADER_SUGGESTIONS) {
            ids.add(quoteBrigadierStringIfNeeded(id));
        }
        for (final PostFxAssetCatalog.AssetEntry e : PostFxDeliveryManager.getCatalog().entries()) {
            if (e.kind() == PostFxAssetCatalog.AssetKind.SHADER) {
                ids.add(quoteBrigadierStringIfNeeded(e.id()));
            }
        }
        return SharedSuggestionProvider.suggest(ids, builder);
    };

    private static String resolveShaderId(final String cleanShaderId) {
        if (cleanShaderId.indexOf(':') >= 0) {
            return cleanShaderId;
        }
        for (final PostFxAssetCatalog.AssetEntry e : PostFxDeliveryManager.getCatalog().entries()) {
            if (e.kind() == PostFxAssetCatalog.AssetKind.SHADER && e.id().equals(cleanShaderId)) {
                return cleanShaderId;
            }
        }
        final String builtIn = BUILTIN_SHADER_ALIASES.get(cleanShaderId);
        return builtIn != null ? builtIn : cleanShaderId;
    }

    private static <T extends ArgumentBuilder<CommandSourceStack, T>> T attachShaderTail(
            final T branch,
            final ToIntFunction<CommandContext<CommandSourceStack>> durationGetter) {
        return branch
                .executes(ctx -> executeShader(ctx.getSource(),
                        EntityArgument.getPlayers(ctx, "targets"),
                        StringArgumentType.getString(ctx, "layerId"),
                        StringArgumentType.getString(ctx, "shaderId"),
                        durationGetter.applyAsInt(ctx),
                        DEFAULT_FADE_IN, DEFAULT_FADE_OUT,
                        1.0f, 0f, 0f, 0f, 0f))
                .then(Commands.argument("fadeIn", IntegerArgumentType.integer(0, PlayerEffectLayer.MAX_FADE_TICKS))
                        .executes(ctx -> executeShader(ctx.getSource(),
                                EntityArgument.getPlayers(ctx, "targets"),
                                StringArgumentType.getString(ctx, "layerId"),
                                StringArgumentType.getString(ctx, "shaderId"),
                                durationGetter.applyAsInt(ctx),
                                IntegerArgumentType.getInteger(ctx, "fadeIn"),
                                DEFAULT_FADE_OUT, 1.0f, 0f, 0f, 0f, 0f))
                        .then(Commands.argument("fadeOut", IntegerArgumentType.integer(0, PlayerEffectLayer.MAX_FADE_TICKS))
                                .executes(ctx -> executeShader(ctx.getSource(),
                                        EntityArgument.getPlayers(ctx, "targets"),
                                        StringArgumentType.getString(ctx, "layerId"),
                                        StringArgumentType.getString(ctx, "shaderId"),
                                        durationGetter.applyAsInt(ctx),
                                        IntegerArgumentType.getInteger(ctx, "fadeIn"),
                                        IntegerArgumentType.getInteger(ctx, "fadeOut"),
                                        1.0f, 0f, 0f, 0f, 0f))
                                .then(Commands.argument("strength", FloatArgumentType.floatArg(0.0f, 1.0f))
                                        .executes(ctx -> executeShader(ctx.getSource(),
                                                EntityArgument.getPlayers(ctx, "targets"),
                                                StringArgumentType.getString(ctx, "layerId"),
                                                StringArgumentType.getString(ctx, "shaderId"),
                                                durationGetter.applyAsInt(ctx),
                                                IntegerArgumentType.getInteger(ctx, "fadeIn"),
                                                IntegerArgumentType.getInteger(ctx, "fadeOut"),
                                                FloatArgumentType.getFloat(ctx, "strength"),
                                                0f, 0f, 0f, 0f))
                                        .then(Commands.argument("p1", FloatArgumentType.floatArg())
                                                .executes(ctx -> executeShader(ctx.getSource(),
                                                        EntityArgument.getPlayers(ctx, "targets"),
                                                        StringArgumentType.getString(ctx, "layerId"),
                                                        StringArgumentType.getString(ctx, "shaderId"),
                                                        durationGetter.applyAsInt(ctx),
                                                        IntegerArgumentType.getInteger(ctx, "fadeIn"),
                                                        IntegerArgumentType.getInteger(ctx, "fadeOut"),
                                                        FloatArgumentType.getFloat(ctx, "strength"),
                                                        FloatArgumentType.getFloat(ctx, "p1"),
                                                        0f, 0f, 0f))
                                                .then(Commands.argument("p2", FloatArgumentType.floatArg())
                                                        .executes(ctx -> executeShader(ctx.getSource(),
                                                                EntityArgument.getPlayers(ctx, "targets"),
                                                                StringArgumentType.getString(ctx, "layerId"),
                                                                StringArgumentType.getString(ctx, "shaderId"),
                                                                durationGetter.applyAsInt(ctx),
                                                                IntegerArgumentType.getInteger(ctx, "fadeIn"),
                                                                IntegerArgumentType.getInteger(ctx, "fadeOut"),
                                                                FloatArgumentType.getFloat(ctx, "strength"),
                                                                FloatArgumentType.getFloat(ctx, "p1"),
                                                                FloatArgumentType.getFloat(ctx, "p2"),
                                                                0f, 0f))
                                                        .then(Commands.argument("p3", FloatArgumentType.floatArg())
                                                                .executes(ctx -> executeShader(ctx.getSource(),
                                                                        EntityArgument.getPlayers(ctx, "targets"),
                                                                        StringArgumentType.getString(ctx, "layerId"),
                                                                        StringArgumentType.getString(ctx, "shaderId"),
                                                                        durationGetter.applyAsInt(ctx),
                                                                        IntegerArgumentType.getInteger(ctx, "fadeIn"),
                                                                        IntegerArgumentType.getInteger(ctx, "fadeOut"),
                                                                        FloatArgumentType.getFloat(ctx, "strength"),
                                                                        FloatArgumentType.getFloat(ctx, "p1"),
                                                                        FloatArgumentType.getFloat(ctx, "p2"),
                                                                        FloatArgumentType.getFloat(ctx, "p3"),
                                                                        0f))
                                                                .then(Commands.argument("p4", FloatArgumentType.floatArg())
                                                                        .executes(ctx -> executeShader(ctx.getSource(),
                                                                                EntityArgument.getPlayers(ctx, "targets"),
                                                                                StringArgumentType.getString(ctx, "layerId"),
                                                                                StringArgumentType.getString(ctx, "shaderId"),
                                                                                durationGetter.applyAsInt(ctx),
                                                                                IntegerArgumentType.getInteger(ctx, "fadeIn"),
                                                                                IntegerArgumentType.getInteger(ctx, "fadeOut"),
                                                                                FloatArgumentType.getFloat(ctx, "strength"),
                                                                                FloatArgumentType.getFloat(ctx, "p1"),
                                                                                FloatArgumentType.getFloat(ctx, "p2"),
                                                                                FloatArgumentType.getFloat(ctx, "p3"),
                                                                                FloatArgumentType.getFloat(ctx, "p4"))))))))));
    }

    private static LiteralArgumentBuilder<CommandSourceStack> buildShader() {
        return Commands.literal("shader")
                .then(Commands.argument("targets", EntityArgument.players())
                        .then(Commands.argument("layerId", StringArgumentType.string())
                                .then(Commands.argument("shaderId", StringArgumentType.string())
                                        .suggests(SHADER_SUGGESTIONS)
                                        .executes(ctx -> executeShader(ctx.getSource(),
                                                EntityArgument.getPlayers(ctx, "targets"),
                                                StringArgumentType.getString(ctx, "layerId"),
                                                StringArgumentType.getString(ctx, "shaderId"),
                                                DEFAULT_DURATION, DEFAULT_FADE_IN, DEFAULT_FADE_OUT,
                                                1.0f, 0f, 0f, 0f, 0f))
                                        .then(attachShaderTail(Commands.literal("infinite"), ctx -> -1))
                                        .then(attachShaderTail(
                                                Commands.argument("durationTicks", IntegerArgumentType.integer(-1, PlayerEffectLayer.MAX_DURATION_TICKS)),
                                                ctx -> IntegerArgumentType.getInteger(ctx, "durationTicks"))))));
    }

    private static int executeShader(final CommandSourceStack source,
                                     final Collection<ServerPlayer> targets,
                                     final String rawLayerId,
                                     final String rawShaderId,
                                     final int durationTicks,
                                     final int fadeIn,
                                     final int fadeOut,
                                     final float strength,
                                     final float p1, final float p2, final float p3, final float p4) {
        final String cleanLayerId = PostFxPreset.sanitizeId(rawLayerId);
        if (cleanLayerId.isEmpty()) {
            source.sendFailure(Component.translatable("command.frontmine.postfx.invalid_id", rawLayerId));
            return 0;
        }
        final String sanitizedShaderId = PostFxPreset.sanitizeAssetId(rawShaderId);
        if (sanitizedShaderId.isEmpty()) {
            source.sendFailure(Component.translatable("command.frontmine.postfx.invalid_id", rawShaderId));
            return 0;
        }
        final String cleanShaderId = resolveShaderId(sanitizedShaderId);
        final PostFxPreset preset = PostFxPreset.builder("shader_" + cleanLayerId)
                .displayName(cleanShaderId)
                .blendMode(PostFxBlendMode.NORMAL)
                .renderLayer(PostFxRenderLayer.BELOW_UI)
                .masterStrength(1.0f)
                .customShaderId(cleanShaderId)
                .customParams(p1, p2, p3, p4)
                .build();

        int applied = 0;
        for (final ServerPlayer sp : targets) {
            final long now = sp.serverLevel().getGameTime();
            final PlayerEffectLayer layer = new PlayerEffectLayer(
                    cleanLayerId, preset, DEFAULT_LAYER_PRIORITY, strength, durationTicks, fadeIn, fadeOut, now);
            if (PostFxServerEngine.applyLayer(sp, layer)) {
                applied++;
            }
        }
        final int finalApplied = applied;
        source.sendSuccess(() -> Component.translatable("command.frontmine.postfx.shader_applied",
                cleanShaderId, cleanLayerId, finalApplied), true);
        return applied;
    }

    // ------------------------------------------------------------------
    // /fm fx tint <targets> <layerId> <hexColor> <opacity> [blendMode] [infinite|durationTicks] [fadeIn] [fadeOut] [renderLayer]
    // ------------------------------------------------------------------

    private static <T extends ArgumentBuilder<CommandSourceStack, T>> T attachTintTail(
            final T branch,
            final ToIntFunction<CommandContext<CommandSourceStack>> durationGetter) {
        return branch
                .executes(ctx -> executeTint(ctx.getSource(),
                        EntityArgument.getPlayers(ctx, "targets"),
                        StringArgumentType.getString(ctx, "layerId"),
                        StringArgumentType.getString(ctx, "hexColor"),
                        FloatArgumentType.getFloat(ctx, "opacity"),
                        StringArgumentType.getString(ctx, "blendMode"),
                        durationGetter.applyAsInt(ctx),
                        DEFAULT_FADE_IN, DEFAULT_FADE_OUT, "above_hud"))
                .then(Commands.argument("fadeIn", IntegerArgumentType.integer(0, PlayerEffectLayer.MAX_FADE_TICKS))
                        .executes(ctx -> executeTint(ctx.getSource(),
                                EntityArgument.getPlayers(ctx, "targets"),
                                StringArgumentType.getString(ctx, "layerId"),
                                StringArgumentType.getString(ctx, "hexColor"),
                                FloatArgumentType.getFloat(ctx, "opacity"),
                                StringArgumentType.getString(ctx, "blendMode"),
                                durationGetter.applyAsInt(ctx),
                                IntegerArgumentType.getInteger(ctx, "fadeIn"),
                                DEFAULT_FADE_OUT, "above_hud"))
                        .then(Commands.argument("fadeOut", IntegerArgumentType.integer(0, PlayerEffectLayer.MAX_FADE_TICKS))
                                .executes(ctx -> executeTint(ctx.getSource(),
                                        EntityArgument.getPlayers(ctx, "targets"),
                                        StringArgumentType.getString(ctx, "layerId"),
                                        StringArgumentType.getString(ctx, "hexColor"),
                                        FloatArgumentType.getFloat(ctx, "opacity"),
                                        StringArgumentType.getString(ctx, "blendMode"),
                                        durationGetter.applyAsInt(ctx),
                                        IntegerArgumentType.getInteger(ctx, "fadeIn"),
                                        IntegerArgumentType.getInteger(ctx, "fadeOut"),
                                        "above_hud"))
                                .then(Commands.argument("renderLayer", StringArgumentType.word())
                                        .suggests(LAYER_SUGGESTIONS)
                                        .executes(ctx -> executeTint(ctx.getSource(),
                                                EntityArgument.getPlayers(ctx, "targets"),
                                                StringArgumentType.getString(ctx, "layerId"),
                                                StringArgumentType.getString(ctx, "hexColor"),
                                                FloatArgumentType.getFloat(ctx, "opacity"),
                                                StringArgumentType.getString(ctx, "blendMode"),
                                                durationGetter.applyAsInt(ctx),
                                                IntegerArgumentType.getInteger(ctx, "fadeIn"),
                                                IntegerArgumentType.getInteger(ctx, "fadeOut"),
                                                StringArgumentType.getString(ctx, "renderLayer"))))));
    }

    private static LiteralArgumentBuilder<CommandSourceStack> buildTint() {
        return Commands.literal("tint")
                .then(Commands.argument("targets", EntityArgument.players())
                        .then(Commands.argument("layerId", StringArgumentType.string())
                                .then(Commands.argument("hexColor", StringArgumentType.string())
                                        .then(Commands.argument("opacity", FloatArgumentType.floatArg(0.0f, 1.0f))
                                                .executes(ctx -> executeTint(ctx.getSource(),
                                                        EntityArgument.getPlayers(ctx, "targets"),
                                                        StringArgumentType.getString(ctx, "layerId"),
                                                        StringArgumentType.getString(ctx, "hexColor"),
                                                        FloatArgumentType.getFloat(ctx, "opacity"),
                                                        "normal", DEFAULT_DURATION, DEFAULT_FADE_IN, DEFAULT_FADE_OUT, "above_hud"))
                                                .then(Commands.argument("blendMode", StringArgumentType.word())
                                                        .suggests(BLEND_SUGGESTIONS)
                                                        .executes(ctx -> executeTint(ctx.getSource(),
                                                                EntityArgument.getPlayers(ctx, "targets"),
                                                                StringArgumentType.getString(ctx, "layerId"),
                                                                StringArgumentType.getString(ctx, "hexColor"),
                                                                FloatArgumentType.getFloat(ctx, "opacity"),
                                                                StringArgumentType.getString(ctx, "blendMode"),
                                                                DEFAULT_DURATION, DEFAULT_FADE_IN, DEFAULT_FADE_OUT, "above_hud"))
                                                        .then(attachTintTail(Commands.literal("infinite"), ctx -> -1))
                                                        .then(attachTintTail(
                                                                Commands.argument("durationTicks", IntegerArgumentType.integer(-1, PlayerEffectLayer.MAX_DURATION_TICKS)),
                                                                ctx -> IntegerArgumentType.getInteger(ctx, "durationTicks"))))))));
    }

    private static int executeTint(final CommandSourceStack source,
                                   final Collection<ServerPlayer> targets,
                                   final String rawLayerId,
                                   final String hexColor,
                                   final float opacity,
                                   final String blendName,
                                   final int durationTicks,
                                   final int fadeIn,
                                   final int fadeOut,
                                   final String renderLayerName) {
        final String cleanLayerId = PostFxPreset.sanitizeId(rawLayerId);
        if (cleanLayerId.isEmpty()) {
            source.sendFailure(Component.translatable("command.frontmine.postfx.invalid_id", rawLayerId));
            return 0;
        }
        final int rgb = PostFxClipboard.parseHex(hexColor, -1);
        if (rgb < 0) {
            source.sendFailure(Component.translatable("command.frontmine.postfx.invalid_color", hexColor));
            return 0;
        }
        final PostFxBlendMode blend = PostFxBlendMode.byNameOrNull(blendName);
        if (blend == null) {
            source.sendFailure(Component.translatable("command.frontmine.postfx.invalid_blend", blendName));
            return 0;
        }
        final PostFxRenderLayer rl = PostFxRenderLayer.byNameOrNull(renderLayerName);
        if (rl == null) {
            source.sendFailure(Component.translatable("command.frontmine.postfx.invalid_layer", renderLayerName));
            return 0;
        }
        final PostFxPreset preset = PostFxPreset.builder("tint_" + cleanLayerId)
                .displayName("Tint #" + String.format(Locale.ROOT, "%06X", rgb))
                .renderLayer(rl)
                .blendMode(blend)
                .masterStrength(1.0f)
                .tintEnabled(true)
                .tintColor(rgb)
                .tintOpacity(opacity)
                .tintBlendMode(blend)
                .build();

        int applied = 0;
        for (final ServerPlayer sp : targets) {
            final long now = sp.serverLevel().getGameTime();
            final PlayerEffectLayer layer = new PlayerEffectLayer(
                    cleanLayerId, preset, DEFAULT_LAYER_PRIORITY, 1.0f, durationTicks, fadeIn, fadeOut, now);
            if (PostFxServerEngine.applyLayer(sp, layer)) {
                applied++;
            }
        }
        final int finalApplied = applied;
        source.sendSuccess(() -> Component.translatable("command.frontmine.postfx.tint_applied",
                String.format(Locale.ROOT, "#%06X", rgb), cleanLayerId, finalApplied), true);
        return applied;
    }

    // ------------------------------------------------------------------
    // /fm fx clear <targets> [layerId|all] [fadeOutTicks]
    // ------------------------------------------------------------------

    private static LiteralArgumentBuilder<CommandSourceStack> buildClear() {
        return Commands.literal("clear")
                .then(Commands.argument("targets", EntityArgument.players())
                        .executes(ctx -> executeClear(ctx.getSource(),
                                EntityArgument.getPlayers(ctx, "targets"), "all", 0))
                        .then(Commands.argument("layerId", StringArgumentType.string())
                                .executes(ctx -> executeClear(ctx.getSource(),
                                        EntityArgument.getPlayers(ctx, "targets"),
                                        StringArgumentType.getString(ctx, "layerId"), 0))
                                .then(Commands.argument("fadeOutTicks", IntegerArgumentType.integer(0, PlayerEffectLayer.MAX_FADE_TICKS))
                                        .executes(ctx -> executeClear(ctx.getSource(),
                                                EntityArgument.getPlayers(ctx, "targets"),
                                                StringArgumentType.getString(ctx, "layerId"),
                                                IntegerArgumentType.getInteger(ctx, "fadeOutTicks"))))));
    }

    private static int executeClear(final CommandSourceStack source,
                                    final Collection<ServerPlayer> targets,
                                    final String layerId,
                                    final int fadeOutTicks) {
        int clearedTotal = 0;
        for (final ServerPlayer sp : targets) {
            clearedTotal += PostFxServerEngine.clearLayer(sp, layerId, fadeOutTicks);
        }
        final int finalCleared = clearedTotal;
        source.sendSuccess(() -> Component.translatable("command.frontmine.postfx.cleared",
                finalCleared, targets.size()), true);
        return clearedTotal;
    }

    // ------------------------------------------------------------------
    // /fm fx preset list | info | delete | clone | paste
    // ------------------------------------------------------------------

    private static LiteralArgumentBuilder<CommandSourceStack> buildPreset() {
        return Commands.literal("preset")
                .then(Commands.literal("list")
                        .executes(ctx -> executePresetList(ctx.getSource())))
                .then(Commands.literal("info")
                        .then(Commands.argument("presetId", StringArgumentType.string())
                                .suggests(PRESET_SUGGESTIONS)
                                .executes(ctx -> executePresetInfo(ctx.getSource(),
                                        StringArgumentType.getString(ctx, "presetId")))))
                .then(Commands.literal("delete")
                        .then(Commands.argument("presetId", StringArgumentType.string())
                                .suggests(PRESET_SUGGESTIONS)
                                .executes(ctx -> executePresetDelete(ctx.getSource(),
                                        StringArgumentType.getString(ctx, "presetId")))))
                .then(Commands.literal("clone")
                        .then(Commands.argument("sourceId", StringArgumentType.string())
                                .suggests(PRESET_SUGGESTIONS)
                                .then(Commands.argument("newId", StringArgumentType.string())
                                        .executes(ctx -> executePresetClone(ctx.getSource(),
                                                StringArgumentType.getString(ctx, "sourceId"),
                                                StringArgumentType.getString(ctx, "newId"))))))
                .then(Commands.literal("paste")
                        .then(Commands.argument("presetId", StringArgumentType.string())
                                .then(Commands.argument("presetString", StringArgumentType.greedyString())
                                        .executes(ctx -> executePresetPaste(ctx.getSource(),
                                                StringArgumentType.getString(ctx, "presetId"),
                                                StringArgumentType.getString(ctx, "presetString"))))));
    }

    private static int executePresetList(final CommandSourceStack source) {
        final PostFxPresetSavedData data = PostFxPresetSavedData.get(source.getServer());
        final List<PostFxPreset> all = data.allPresets();
        source.sendSuccess(() -> Component.translatable("command.frontmine.postfx.preset.list_header",
                all.size(), data.customCount()), false);
        final StringBuilder sb = new StringBuilder();
        for (int i = 0; i < all.size(); i++) {
            if (i > 0) sb.append(", ");
            final PostFxPreset p = all.get(i);
            sb.append(p.id()).append(p.builtIn() ? "" : "*");
        }
        final String joined = sb.toString();
        source.sendSuccess(() -> Component.literal(joined), false);
        return all.size();
    }

    private static int executePresetInfo(final CommandSourceStack source, final String presetId) {
        final PostFxPreset p = PostFxPresetSavedData.get(source.getServer()).getPreset(presetId);
        if (p == null) {
            source.sendFailure(Component.translatable("command.frontmine.postfx.preset.not_found", presetId));
            return 0;
        }
        source.sendSuccess(() -> Component.translatable("command.frontmine.postfx.preset.info",
                p.id(),
                p.displayName(),
                p.builtIn() ? "built-in" : "custom",
                p.renderLayer().serializedName(),
                p.blendMode().serializedName(),
                String.format(Locale.ROOT, "%.2f", p.masterStrength()),
                p.overlays().size(),
                p.modulators().size(),
                p.customShaderId().isEmpty() ? "-" : p.customShaderId()), false);
        return 1;
    }

    private static int executePresetDelete(final CommandSourceStack source, final String presetId) {
        final PostFxPresetSavedData data = PostFxPresetSavedData.get(source.getServer());
        final String clean = PostFxPreset.sanitizeId(presetId);
        if (!data.deletePreset(clean)) {
            source.sendFailure(Component.translatable("command.frontmine.postfx.preset.delete_failed", presetId));
            return 0;
        }
        final PostFxPreset fallback = BuiltInPresets.get(clean);
        if (fallback != null) {
            PostFxNetwork.broadcastPresetUpsert(fallback);
            source.sendSuccess(() -> Component.translatable("command.frontmine.postfx.preset.reverted", clean), true);
        } else {
            PostFxNetwork.broadcastPresetRemove(clean);
            source.sendSuccess(() -> Component.translatable("command.frontmine.postfx.preset.deleted", clean), true);
        }
        PostFxServerEngine.invalidateAll();
        return 1;
    }

    private static int executePresetClone(final CommandSourceStack source, final String srcId, final String dstId) {
        final PostFxPresetSavedData data = PostFxPresetSavedData.get(source.getServer());
        final PostFxPreset cloned = data.clonePreset(srcId, dstId);
        if (cloned == null) {
            source.sendFailure(Component.translatable("command.frontmine.postfx.preset.clone_failed", srcId, dstId));
            return 0;
        }
        PostFxNetwork.broadcastPresetUpsert(cloned);
        source.sendSuccess(() -> Component.translatable("command.frontmine.postfx.preset.cloned",
                srcId, cloned.id()), true);
        return 1;
    }

    private static int executePresetPaste(final CommandSourceStack source, final String presetId, final String raw) {
        final PostFxPreset parsed = PostFxClipboard.parse(presetId, raw);
        if (parsed == null) {
            source.sendFailure(Component.translatable("command.frontmine.postfx.preset.paste_invalid"));
            return 0;
        }
        final PostFxPresetSavedData data = PostFxPresetSavedData.get(source.getServer());
        if (!data.putPreset(parsed)) {
            source.sendFailure(Component.translatable("command.frontmine.postfx.preset.cap",
                    PostFxPresetSavedData.MAX_CUSTOM_PRESETS));
            return 0;
        }
        final PostFxPreset saved = data.getPreset(parsed.id());
        if (saved != null) {
            PostFxNetwork.broadcastPresetUpsert(saved);
        }
        PostFxServerEngine.invalidateAll();
        source.sendSuccess(() -> Component.translatable("command.frontmine.postfx.preset.pasted", parsed.id()), true);
        return 1;
    }

    // ------------------------------------------------------------------
    // /fm fx zone list | enable | disable | preset | layer | exclude | mode
    // ------------------------------------------------------------------

    private static LiteralArgumentBuilder<CommandSourceStack> buildZone() {
        return Commands.literal("zone")
                .then(Commands.literal("list")
                        .executes(ctx -> executeZoneList(ctx.getSource())))
                .then(Commands.literal("enable")
                        .then(Commands.argument("zone", StringArgumentType.string())
                                .suggests(ZONE_SUGGESTIONS)
                                .executes(ctx -> executeZoneToggle(ctx.getSource(),
                                        StringArgumentType.getString(ctx, "zone"), true))))
                .then(Commands.literal("disable")
                        .then(Commands.argument("zone", StringArgumentType.string())
                                .suggests(ZONE_SUGGESTIONS)
                                .executes(ctx -> executeZoneToggle(ctx.getSource(),
                                        StringArgumentType.getString(ctx, "zone"), false))))
                .then(Commands.literal("preset")
                        .then(Commands.argument("zone", StringArgumentType.string())
                                .suggests(ZONE_SUGGESTIONS)
                                .then(Commands.argument("presetId", StringArgumentType.string())
                                        .suggests(PRESET_SUGGESTIONS)
                                        .executes(ctx -> executeZonePreset(ctx.getSource(),
                                                StringArgumentType.getString(ctx, "zone"),
                                                StringArgumentType.getString(ctx, "presetId"))))))
                .then(Commands.literal("layer")
                        .then(Commands.literal("add")
                                .then(Commands.argument("zone", StringArgumentType.string())
                                        .suggests(ZONE_SUGGESTIONS)
                                        .then(Commands.argument("presetId", StringArgumentType.string())
                                                .suggests(PRESET_SUGGESTIONS)
                                                .executes(ctx -> executeZoneLayerAdd(ctx.getSource(),
                                                        StringArgumentType.getString(ctx, "zone"),
                                                        StringArgumentType.getString(ctx, "presetId"),
                                                        0, null, null, 1.0f))
                                                .then(Commands.argument("priority", IntegerArgumentType.integer(
                                                                VisualFieldConfig.MIN_PRIORITY, VisualFieldConfig.MAX_PRIORITY))
                                                        .executes(ctx -> executeZoneLayerAdd(ctx.getSource(),
                                                                StringArgumentType.getString(ctx, "zone"),
                                                                StringArgumentType.getString(ctx, "presetId"),
                                                                IntegerArgumentType.getInteger(ctx, "priority"),
                                                                null, null, 1.0f))
                                                        .then(Commands.argument("blendMode", StringArgumentType.word())
                                                                .suggests(BLEND_OVERRIDE_SUGGESTIONS)
                                                                .executes(ctx -> executeZoneLayerAdd(ctx.getSource(),
                                                                        StringArgumentType.getString(ctx, "zone"),
                                                                        StringArgumentType.getString(ctx, "presetId"),
                                                                        IntegerArgumentType.getInteger(ctx, "priority"),
                                                                        StringArgumentType.getString(ctx, "blendMode"),
                                                                        null, 1.0f))
                                                                .then(Commands.argument("renderLayer", StringArgumentType.word())
                                                                        .suggests(LAYER_OVERRIDE_SUGGESTIONS)
                                                                        .executes(ctx -> executeZoneLayerAdd(ctx.getSource(),
                                                                                StringArgumentType.getString(ctx, "zone"),
                                                                                StringArgumentType.getString(ctx, "presetId"),
                                                                                IntegerArgumentType.getInteger(ctx, "priority"),
                                                                                StringArgumentType.getString(ctx, "blendMode"),
                                                                                StringArgumentType.getString(ctx, "renderLayer"),
                                                                                1.0f))
                                                                        .then(Commands.argument("strength", FloatArgumentType.floatArg(0.0f, 1.0f))
                                                                                .executes(ctx -> executeZoneLayerAdd(ctx.getSource(),
                                                                                        StringArgumentType.getString(ctx, "zone"),
                                                                                        StringArgumentType.getString(ctx, "presetId"),
                                                                                        IntegerArgumentType.getInteger(ctx, "priority"),
                                                                                        StringArgumentType.getString(ctx, "blendMode"),
                                                                                        StringArgumentType.getString(ctx, "renderLayer"),
                                                                                        FloatArgumentType.getFloat(ctx, "strength"))))))))))
                        .then(Commands.literal("remove")
                                .then(Commands.argument("zone", StringArgumentType.string())
                                        .suggests(ZONE_SUGGESTIONS)
                                        .then(Commands.argument("index", IntegerArgumentType.integer(0, ZoneEffectLayer.MAX_LAYERS - 1))
                                                .executes(ctx -> executeZoneLayerRemove(ctx.getSource(),
                                                        StringArgumentType.getString(ctx, "zone"),
                                                        IntegerArgumentType.getInteger(ctx, "index")))))))
                .then(Commands.literal("mode")
                        .then(Commands.argument("zone", StringArgumentType.string())
                                .suggests(ZONE_SUGGESTIONS)
                                .then(Commands.argument("filterMode", StringArgumentType.word())
                                        .suggests(FILTER_MODE_SUGGESTIONS)
                                        .executes(ctx -> executeZoneMode(ctx.getSource(),
                                                StringArgumentType.getString(ctx, "zone"),
                                                StringArgumentType.getString(ctx, "filterMode"))))))
                .then(Commands.literal("exclude")
                        .then(Commands.literal("add")
                                .then(Commands.argument("zone", StringArgumentType.string())
                                        .suggests(ZONE_SUGGESTIONS)
                                        .then(Commands.argument("entry", StringArgumentType.greedyString())
                                                .executes(ctx -> executeZoneExcludeAdd(ctx.getSource(),
                                                        StringArgumentType.getString(ctx, "zone"),
                                                        StringArgumentType.getString(ctx, "entry"))))))
                        .then(Commands.literal("remove")
                                .then(Commands.argument("zone", StringArgumentType.string())
                                        .suggests(ZONE_SUGGESTIONS)
                                        .then(Commands.argument("entry", StringArgumentType.greedyString())
                                                .executes(ctx -> executeZoneExcludeRemove(ctx.getSource(),
                                                        StringArgumentType.getString(ctx, "zone"),
                                                        StringArgumentType.getString(ctx, "entry"))))))
                        .then(Commands.literal("clear")
                                .then(Commands.argument("zone", StringArgumentType.string())
                                        .suggests(ZONE_SUGGESTIONS)
                                        .executes(ctx -> executeZoneExcludeClear(ctx.getSource(),
                                                StringArgumentType.getString(ctx, "zone")))))
                        .then(Commands.literal("list")
                                .then(Commands.argument("zone", StringArgumentType.string())
                                        .suggests(ZONE_SUGGESTIONS)
                                        .executes(ctx -> executeZoneExcludeList(ctx.getSource(),
                                                StringArgumentType.getString(ctx, "zone"))))))
                .then(Commands.literal("anchor")
                        .then(Commands.argument("zone", StringArgumentType.string())
                                .suggests(ZONE_SUGGESTIONS)
                                .then(Commands.argument("targetExpr", StringArgumentType.string())
                                        .suggests(ANCHOR_TARGET_SUGGESTIONS)
                                        .executes(ctx -> executeZoneAnchor(ctx.getSource(),
                                                StringArgumentType.getString(ctx, "zone"),
                                                StringArgumentType.getString(ctx, "targetExpr"),
                                                null, null))
                                        .then(Commands.argument("radius", FloatArgumentType.floatArg(
                                                        VisualFieldConfig.MIN_ANCHOR_RADIUS, VisualFieldConfig.MAX_ANCHOR_RADIUS))
                                                .executes(ctx -> executeZoneAnchor(ctx.getSource(),
                                                        StringArgumentType.getString(ctx, "zone"),
                                                        StringArgumentType.getString(ctx, "targetExpr"),
                                                        FloatArgumentType.getFloat(ctx, "radius"),
                                                        null))
                                                .then(Commands.argument("affectSelf", BoolArgumentType.bool())
                                                        .executes(ctx -> executeZoneAnchor(ctx.getSource(),
                                                                StringArgumentType.getString(ctx, "zone"),
                                                                StringArgumentType.getString(ctx, "targetExpr"),
                                                                FloatArgumentType.getFloat(ctx, "radius"),
                                                                BoolArgumentType.getBool(ctx, "affectSelf"))))))));
    }

    private static int executeZoneList(final CommandSourceStack source) {
        final ServerLevel level = source.getLevel();
        final VisualFieldSavedData data = VisualFieldSavedData.get(level);
        if (data.size() == 0) {
            source.sendSuccess(() -> Component.translatable("command.frontmine.postfx.zone.empty"), false);
            return 0;
        }
        source.sendSuccess(() -> Component.translatable("command.frontmine.postfx.zone.list_header",
                data.size(), level.dimension().location().toString()), false);
        for (final VisualFieldSavedData.Entry e : data.values()) {
            final VisualFieldConfig c = e.config();
            final String basePreset = c.useInlinePreset() ? "<inline>" : c.presetId();
            final String presetSummary = c.layers().size() > 1
                    ? basePreset + " (+" + (c.layers().size() - 1) + ")"
                    : basePreset;
            source.sendSuccess(() -> Component.translatable("command.frontmine.postfx.zone.list_entry",
                    e.label(),
                    e.pos().getX(), e.pos().getY(), e.pos().getZ(),
                    c.enabled() ? "ON" : "OFF",
                    presetSummary,
                    c.priority(),
                    e.zones().size(),
                    c.filter().mode().serializedName(),
                    c.filter().entries().size()), false);
        }
        return data.size();
    }

    private static int executeZoneToggle(final CommandSourceStack source, final String query, final boolean enabled) {
        final ServerLevel level = source.getLevel();
        final VisualFieldSavedData.Entry entry = VisualFieldSavedData.get(level).findByNameOrPos(query);
        if (entry == null) {
            source.sendFailure(Component.translatable("command.frontmine.postfx.zone.not_found", query));
            return 0;
        }
        if (VisualFieldSavedData.upsertRaw(level, entry.pos(), entry.zones(), entry.config().withEnabled(enabled)) == null) {
            PostFxServerEngine.invalidateAll();
            source.sendFailure(Component.translatable("command.frontmine.postfx.zone.not_found", query));
            return 0;
        }
        PostFxServerEngine.invalidateAll();
        source.sendSuccess(() -> Component.translatable(
                enabled ? "command.frontmine.postfx.zone.enabled" : "command.frontmine.postfx.zone.disabled",
                entry.label()), true);
        return 1;
    }

    private static int executeZonePreset(final CommandSourceStack source, final String query, final String presetId) {
        final ServerLevel level = source.getLevel();
        final VisualFieldSavedData.Entry entry = VisualFieldSavedData.get(level).findByNameOrPos(query);
        if (entry == null) {
            source.sendFailure(Component.translatable("command.frontmine.postfx.zone.not_found", query));
            return 0;
        }
        final PostFxPreset preset = PostFxPresetSavedData.get(source.getServer()).getPreset(presetId);
        if (preset == null) {
            source.sendFailure(Component.translatable("command.frontmine.postfx.preset.not_found", presetId));
            return 0;
        }
        if (VisualFieldSavedData.upsertRaw(level, entry.pos(), entry.zones(), entry.config().withPresetId(preset.id())) == null) {
            PostFxServerEngine.invalidateAll();
            source.sendFailure(Component.translatable("command.frontmine.postfx.zone.not_found", query));
            return 0;
        }
        PostFxServerEngine.invalidateAll();
        source.sendSuccess(() -> Component.translatable("command.frontmine.postfx.zone.preset_set",
                entry.label(), preset.id()), true);
        return 1;
    }

    private static int executeZoneLayerAdd(final CommandSourceStack source,
                                           final String query,
                                           final String presetId,
                                           final int priority,
                                           final String blendName,
                                           final String renderLayerName,
                                           final float strength) {
        final ServerLevel level = source.getLevel();
        final VisualFieldSavedData.Entry entry = VisualFieldSavedData.get(level).findByNameOrPos(query);
        if (entry == null) {
            source.sendFailure(Component.translatable("command.frontmine.postfx.zone.not_found", query));
            return 0;
        }
        if (entry.config().layers().size() >= ZoneEffectLayer.MAX_LAYERS) {
            source.sendFailure(Component.translatable("command.frontmine.postfx.zone.layer_cap",
                    entry.label(), ZoneEffectLayer.MAX_LAYERS));
            return 0;
        }
        final PostFxPreset preset = PostFxPresetSavedData.get(source.getServer()).getPreset(presetId);
        if (preset == null) {
            source.sendFailure(Component.translatable("command.frontmine.postfx.preset.not_found", presetId));
            return 0;
        }
        PostFxBlendMode blendOverride = null;
        if (blendName != null && !"default".equalsIgnoreCase(blendName) && !"none".equalsIgnoreCase(blendName)) {
            blendOverride = PostFxBlendMode.byNameOrNull(blendName);
            if (blendOverride == null) {
                source.sendFailure(Component.translatable("command.frontmine.postfx.invalid_blend", blendName));
                return 0;
            }
        }
        PostFxRenderLayer layerOverride = null;
        if (renderLayerName != null && !"default".equalsIgnoreCase(renderLayerName) && !"none".equalsIgnoreCase(renderLayerName)) {
            layerOverride = PostFxRenderLayer.byNameOrNull(renderLayerName);
            if (layerOverride == null) {
                source.sendFailure(Component.translatable("command.frontmine.postfx.invalid_layer", renderLayerName));
                return 0;
            }
        }
        final ZoneEffectLayer newLayer = new ZoneEffectLayer(
                preset.id(), priority, blendOverride, layerOverride, strength).sanitized();
        final VisualFieldConfig next = entry.config().withAddedLayer(newLayer);
        if (VisualFieldSavedData.upsertRaw(level, entry.pos(), entry.zones(), next) == null) {
            PostFxServerEngine.invalidateAll();
            source.sendFailure(Component.translatable("command.frontmine.postfx.zone.not_found", query));
            return 0;
        }
        PostFxServerEngine.invalidateAll();
        source.sendSuccess(() -> Component.translatable("command.frontmine.postfx.zone.layer_added",
                preset.id(), entry.label(), next.layers().size()), true);
        return 1;
    }

    private static int executeZoneLayerRemove(final CommandSourceStack source,
                                              final String query,
                                              final int index) {
        final ServerLevel level = source.getLevel();
        final VisualFieldSavedData.Entry entry = VisualFieldSavedData.get(level).findByNameOrPos(query);
        if (entry == null) {
            source.sendFailure(Component.translatable("command.frontmine.postfx.zone.not_found", query));
            return 0;
        }
        final int count = entry.config().layers().size();
        if (count <= 1) {
            source.sendFailure(Component.translatable("command.frontmine.postfx.zone.layer_min", entry.label()));
            return 0;
        }
        if (index < 0 || index >= count) {
            source.sendFailure(Component.translatable("command.frontmine.postfx.zone.layer_invalid_index",
                    index, count - 1));
            return 0;
        }
        final VisualFieldConfig next = entry.config().withRemovedLayer(index);
        if (VisualFieldSavedData.upsertRaw(level, entry.pos(), entry.zones(), next) == null) {
            PostFxServerEngine.invalidateAll();
            source.sendFailure(Component.translatable("command.frontmine.postfx.zone.not_found", query));
            return 0;
        }
        PostFxServerEngine.invalidateAll();
        source.sendSuccess(() -> Component.translatable("command.frontmine.postfx.zone.layer_removed",
                index, entry.label(), next.layers().size()), true);
        return 1;
    }

    private static int executeZoneMode(final CommandSourceStack source, final String query, final String modeStr) {
        final ServerLevel level = source.getLevel();
        final VisualFieldSavedData.Entry entry = VisualFieldSavedData.get(level).findByNameOrPos(query);
        if (entry == null) {
            source.sendFailure(Component.translatable("command.frontmine.postfx.zone.not_found", query));
            return 0;
        }
        final ZoneFilter.FilterMode mode;
        if ("blacklist".equalsIgnoreCase(modeStr)) {
            mode = ZoneFilter.FilterMode.BLACKLIST;
        } else if ("whitelist".equalsIgnoreCase(modeStr)) {
            mode = ZoneFilter.FilterMode.WHITELIST;
        } else {
            source.sendFailure(Component.translatable("command.frontmine.postfx.zone.invalid_mode", modeStr));
            return 0;
        }
        final ZoneFilter next = entry.config().filter().withMode(mode);
        if (VisualFieldSavedData.upsertRaw(level, entry.pos(), entry.zones(), entry.config().withFilter(next)) == null) {
            PostFxServerEngine.invalidateAll();
            source.sendFailure(Component.translatable("command.frontmine.postfx.zone.not_found", query));
            return 0;
        }
        PostFxServerEngine.invalidateAll();
        source.sendSuccess(() -> Component.translatable("command.frontmine.postfx.zone.mode_set",
                entry.label(), mode.serializedName()), true);
        return 1;
    }

    private static int executeZoneExcludeAdd(final CommandSourceStack source, final String query, final String rawEntry) {
        final ServerLevel level = source.getLevel();
        final VisualFieldSavedData.Entry entry = VisualFieldSavedData.get(level).findByNameOrPos(query);
        if (entry == null) {
            source.sendFailure(Component.translatable("command.frontmine.postfx.zone.not_found", query));
            return 0;
        }
        final String norm = ZoneFilter.normalizeEntry(rawEntry);
        if (norm.isEmpty()) {
            source.sendFailure(Component.translatable("command.frontmine.postfx.invalid_id", rawEntry));
            return 0;
        }
        final ZoneFilter next = entry.config().filter().withAdded(norm);
        if (VisualFieldSavedData.upsertRaw(level, entry.pos(), entry.zones(), entry.config().withFilter(next)) == null) {
            PostFxServerEngine.invalidateAll();
            source.sendFailure(Component.translatable("command.frontmine.postfx.zone.not_found", query));
            return 0;
        }
        PostFxServerEngine.invalidateAll();
        source.sendSuccess(() -> Component.translatable("command.frontmine.postfx.zone.exclude_added",
                norm, entry.label(), next.entries().size()), true);
        return 1;
    }

    private static int executeZoneExcludeRemove(final CommandSourceStack source, final String query, final String rawEntry) {
        final ServerLevel level = source.getLevel();
        final VisualFieldSavedData.Entry entry = VisualFieldSavedData.get(level).findByNameOrPos(query);
        if (entry == null) {
            source.sendFailure(Component.translatable("command.frontmine.postfx.zone.not_found", query));
            return 0;
        }
        final String norm = ZoneFilter.normalizeEntry(rawEntry);
        final ZoneFilter prev = entry.config().filter();
        final ZoneFilter next = prev.withRemoved(norm);
        if (next.entries().size() == prev.entries().size()) {
            source.sendFailure(Component.translatable("command.frontmine.postfx.zone.exclude_missing", rawEntry, entry.label()));
            return 0;
        }
        if (VisualFieldSavedData.upsertRaw(level, entry.pos(), entry.zones(), entry.config().withFilter(next)) == null) {
            PostFxServerEngine.invalidateAll();
            source.sendFailure(Component.translatable("command.frontmine.postfx.zone.not_found", query));
            return 0;
        }
        PostFxServerEngine.invalidateAll();
        source.sendSuccess(() -> Component.translatable("command.frontmine.postfx.zone.exclude_removed",
                norm, entry.label(), next.entries().size()), true);
        return 1;
    }

    private static int executeZoneExcludeClear(final CommandSourceStack source, final String query) {
        final ServerLevel level = source.getLevel();
        final VisualFieldSavedData.Entry entry = VisualFieldSavedData.get(level).findByNameOrPos(query);
        if (entry == null) {
            source.sendFailure(Component.translatable("command.frontmine.postfx.zone.not_found", query));
            return 0;
        }
        final ZoneFilter next = entry.config().filter().cleared();
        if (VisualFieldSavedData.upsertRaw(level, entry.pos(), entry.zones(), entry.config().withFilter(next)) == null) {
            PostFxServerEngine.invalidateAll();
            source.sendFailure(Component.translatable("command.frontmine.postfx.zone.not_found", query));
            return 0;
        }
        PostFxServerEngine.invalidateAll();
        source.sendSuccess(() -> Component.translatable("command.frontmine.postfx.zone.exclude_cleared",
                entry.label()), true);
        return 1;
    }

    private static int executeZoneExcludeList(final CommandSourceStack source, final String query) {
        final ServerLevel level = source.getLevel();
        final VisualFieldSavedData.Entry entry = VisualFieldSavedData.get(level).findByNameOrPos(query);
        if (entry == null) {
            source.sendFailure(Component.translatable("command.frontmine.postfx.zone.not_found", query));
            return 0;
        }
        final ZoneFilter filter = entry.config().filter();
        source.sendSuccess(() -> Component.translatable("command.frontmine.postfx.zone.exclude_list",
                entry.label(),
                filter.mode().serializedName(),
                filter.entries().isEmpty() ? "(none)" : String.join(", ", filter.entries())), false);
        return filter.entries().size();
    }

    private static int executeZoneAnchor(final CommandSourceStack source,
                                         final String query,
                                         final String rawTargetExpr,
                                         @Nullable final Float radiusOverride,
                                         @Nullable final Boolean affectSelfOverride) {
        final ServerLevel level = source.getLevel();
        final VisualFieldSavedData.Entry entry = VisualFieldSavedData.get(level).findByNameOrPos(query);
        if (entry == null) {
            source.sendFailure(Component.translatable("command.frontmine.postfx.zone.not_found", query));
            return 0;
        }
        final float nextRadius = radiusOverride != null ? radiusOverride : entry.config().anchorRadius();
        final boolean nextAffectSelf = affectSelfOverride != null ? affectSelfOverride : entry.config().affectAnchorSelf();
        final String trimmed = rawTargetExpr == null ? "" : rawTargetExpr.trim();
        if (trimmed.isEmpty() || "none".equalsIgnoreCase(trimmed) || "clear".equalsIgnoreCase(trimmed)) {
            final VisualFieldConfig next = entry.config().withAnchor("", nextRadius, nextAffectSelf);
            if (VisualFieldSavedData.upsertRaw(level, entry.pos(), entry.zones(), next) == null) {
                PostFxServerEngine.invalidateAll();
                source.sendFailure(Component.translatable("command.frontmine.postfx.zone.not_found", query));
                return 0;
            }
            PostFxServerEngine.invalidateAll();
            source.sendSuccess(() -> Component.translatable("command.frontmine.postfx.zone.anchor_cleared",
                    entry.label()), true);
            return 1;
        }
        final String cleanTarget = PostFxAuraSavedData.sanitizeTargetExpr(trimmed);
        if (cleanTarget.isEmpty()) {
            source.sendFailure(Component.translatable("command.frontmine.postfx.aura.invalid_target", rawTargetExpr));
            return 0;
        }
        final VisualFieldConfig next = entry.config().withAnchor(cleanTarget, nextRadius, nextAffectSelf);
        if (VisualFieldSavedData.upsertRaw(level, entry.pos(), entry.zones(), next) == null) {
            PostFxServerEngine.invalidateAll();
            source.sendFailure(Component.translatable("command.frontmine.postfx.zone.not_found", query));
            return 0;
        }
        PostFxServerEngine.invalidateAll();
        source.sendSuccess(() -> Component.translatable("command.frontmine.postfx.zone.anchor_set",
                entry.label(),
                cleanTarget,
                String.format(Locale.ROOT, "%.1f", next.anchorRadius()),
                next.affectAnchorSelf()), true);
        return 1;
    }

    // ------------------------------------------------------------------
    // /fm fx aura set | env | remove | clear | list
    // ------------------------------------------------------------------

    private static LiteralArgumentBuilder<CommandSourceStack> buildAura() {
        return Commands.literal("aura")
                .then(Commands.literal("set")
                        .then(Commands.argument("id", StringArgumentType.string())
                                .then(Commands.argument("targetExpr", StringArgumentType.string())
                                        .suggests(TARGET_EXPR_SUGGESTIONS)
                                        .then(Commands.argument("presetId", StringArgumentType.string())
                                                .suggests(PRESET_OR_NONE_SUGGESTIONS)
                                                .then(Commands.argument("radius", FloatArgumentType.floatArg(
                                                                PostFxAuraSavedData.MIN_RADIUS, PostFxAuraSavedData.MAX_RADIUS))
                                                        .executes(ctx -> {
                                                            final float r = FloatArgumentType.getFloat(ctx, "radius");
                                                            return executeAuraSet(ctx.getSource(),
                                                                    StringArgumentType.getString(ctx, "id"),
                                                                    StringArgumentType.getString(ctx, "targetExpr"),
                                                                    StringArgumentType.getString(ctx, "presetId"),
                                                                    r,
                                                                    Math.min(r * 0.5f, 8.0f),
                                                                    PostFxAuraSavedData.DEFAULT_FADE_IN_TICKS,
                                                                    PostFxAuraSavedData.DEFAULT_FADE_OUT_TICKS,
                                                                    1.0f,
                                                                    false);
                                                        })
                                                        .then(Commands.argument("feather", FloatArgumentType.floatArg(
                                                                        PostFxAuraSavedData.MIN_FEATHER, PostFxAuraSavedData.MAX_FEATHER))
                                                                .executes(ctx -> executeAuraSet(ctx.getSource(),
                                                                        StringArgumentType.getString(ctx, "id"),
                                                                        StringArgumentType.getString(ctx, "targetExpr"),
                                                                        StringArgumentType.getString(ctx, "presetId"),
                                                                        FloatArgumentType.getFloat(ctx, "radius"),
                                                                        FloatArgumentType.getFloat(ctx, "feather"),
                                                                        PostFxAuraSavedData.DEFAULT_FADE_IN_TICKS,
                                                                        PostFxAuraSavedData.DEFAULT_FADE_OUT_TICKS,
                                                                        1.0f,
                                                                        false))
                                                                .then(Commands.argument("fadeInTicks", IntegerArgumentType.integer(
                                                                                PostFxAuraSavedData.MIN_FADE_TICKS, PostFxAuraSavedData.MAX_FADE_TICKS))
                                                                        .executes(ctx -> executeAuraSet(ctx.getSource(),
                                                                                StringArgumentType.getString(ctx, "id"),
                                                                                StringArgumentType.getString(ctx, "targetExpr"),
                                                                                StringArgumentType.getString(ctx, "presetId"),
                                                                                FloatArgumentType.getFloat(ctx, "radius"),
                                                                                FloatArgumentType.getFloat(ctx, "feather"),
                                                                                IntegerArgumentType.getInteger(ctx, "fadeInTicks"),
                                                                                PostFxAuraSavedData.DEFAULT_FADE_OUT_TICKS,
                                                                                1.0f,
                                                                                false))
                                                                        .then(Commands.argument("fadeOutTicks", IntegerArgumentType.integer(
                                                                                        PostFxAuraSavedData.MIN_FADE_TICKS, PostFxAuraSavedData.MAX_FADE_TICKS))
                                                                                .executes(ctx -> executeAuraSet(ctx.getSource(),
                                                                                        StringArgumentType.getString(ctx, "id"),
                                                                                        StringArgumentType.getString(ctx, "targetExpr"),
                                                                                        StringArgumentType.getString(ctx, "presetId"),
                                                                                        FloatArgumentType.getFloat(ctx, "radius"),
                                                                                        FloatArgumentType.getFloat(ctx, "feather"),
                                                                                        IntegerArgumentType.getInteger(ctx, "fadeInTicks"),
                                                                                        IntegerArgumentType.getInteger(ctx, "fadeOutTicks"),
                                                                                        1.0f,
                                                                                        false))
                                                                                .then(Commands.argument("strength", FloatArgumentType.floatArg(0.0f, 1.0f))
                                                                                        .executes(ctx -> executeAuraSet(ctx.getSource(),
                                                                                                StringArgumentType.getString(ctx, "id"),
                                                                                                StringArgumentType.getString(ctx, "targetExpr"),
                                                                                                StringArgumentType.getString(ctx, "presetId"),
                                                                                                FloatArgumentType.getFloat(ctx, "radius"),
                                                                                                FloatArgumentType.getFloat(ctx, "feather"),
                                                                                                IntegerArgumentType.getInteger(ctx, "fadeInTicks"),
                                                                                                IntegerArgumentType.getInteger(ctx, "fadeOutTicks"),
                                                                                                FloatArgumentType.getFloat(ctx, "strength"),
                                                                                                false))
                                                                                        .then(Commands.argument("affectSelf", BoolArgumentType.bool())
                                                                                                .executes(ctx -> executeAuraSet(ctx.getSource(),
                                                                                                        StringArgumentType.getString(ctx, "id"),
                                                                                                        StringArgumentType.getString(ctx, "targetExpr"),
                                                                                                        StringArgumentType.getString(ctx, "presetId"),
                                                                                                        FloatArgumentType.getFloat(ctx, "radius"),
                                                                                                        FloatArgumentType.getFloat(ctx, "feather"),
                                                                                                        IntegerArgumentType.getInteger(ctx, "fadeInTicks"),
                                                                                                        IntegerArgumentType.getInteger(ctx, "fadeOutTicks"),
                                                                                                        FloatArgumentType.getFloat(ctx, "strength"),
                                                                                                        BoolArgumentType.getBool(ctx, "affectSelf")))))))))))))
                .then(Commands.literal("env")
                        .then(Commands.argument("id", StringArgumentType.string())
                                .suggests(AURA_ID_SUGGESTIONS)
                                .then(Commands.argument("atmospherePresetId", StringArgumentType.string())
                                        .suggests(ATMO_OR_NONE_SUGGESTIONS)
                                        .executes(ctx -> executeAuraEnv(ctx.getSource(),
                                                StringArgumentType.getString(ctx, "id"),
                                                StringArgumentType.getString(ctx, "atmospherePresetId"))))))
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
                                      final String rawPresetId,
                                      final float radius,
                                      final float feather,
                                      final int fadeInTicks,
                                      final int fadeOutTicks,
                                      final float strength,
                                      final boolean affectSelf) {
        final String cleanId = PostFxAuraSavedData.sanitizeId(rawId);
        if (cleanId.isEmpty()) {
            source.sendFailure(Component.translatable("command.frontmine.postfx.invalid_id", rawId));
            return 0;
        }
        final String cleanTarget = PostFxAuraSavedData.sanitizeTargetExpr(rawTargetExpr);
        if (cleanTarget.isEmpty()) {
            source.sendFailure(Component.translatable("command.frontmine.postfx.aura.invalid_target", rawTargetExpr));
            return 0;
        }
        final String resolvedPresetId;
        final String trimmedPreset = rawPresetId == null ? "" : rawPresetId.trim();
        if (trimmedPreset.isEmpty() || "none".equalsIgnoreCase(trimmedPreset)) {
            resolvedPresetId = "";
        } else {
            final PostFxPreset preset = PostFxPresetSavedData.get(source.getServer()).getPreset(trimmedPreset);
            if (preset == null) {
                source.sendFailure(Component.translatable("command.frontmine.postfx.preset.not_found", trimmedPreset));
                return 0;
            }
            resolvedPresetId = preset.id();
        }

        final ServerLevel level = source.getLevel();
        final PostFxAuraSavedData.AuraEntry existing = PostFxAuraSavedData.get(level, cleanId);
        final String keepAtmo = existing != null ? existing.atmospherePresetId() : "";
        final int keepPriority = existing != null ? existing.priority() : PostFxAuraSavedData.DEFAULT_PRIORITY;

        final PostFxAuraSavedData.AuraEntry entry = new PostFxAuraSavedData.AuraEntry(
                cleanId, cleanTarget, resolvedPresetId, keepAtmo,
                radius, feather, fadeInTicks, fadeOutTicks,
                strength, keepPriority, affectSelf, true);
        if (!PostFxAuraSavedData.upsert(level, entry)) {
            source.sendFailure(Component.translatable("command.frontmine.postfx.aura.cap",
                    PostFxAuraSavedData.MAX_AURAS));
            return 0;
        }
        PostFxServerEngine.invalidateAll();
        source.sendSuccess(() -> Component.translatable("command.frontmine.postfx.aura.set",
                entry.id(),
                entry.targetExpr(),
                entry.presetId().isEmpty() ? "none" : entry.presetId(),
                String.format(Locale.ROOT, "%.1f", entry.radius()),
                String.format(Locale.ROOT, "%.1f", entry.edgeFeather()),
                entry.fadeInTicks(),
                entry.fadeOutTicks(),
                String.format(Locale.ROOT, "%.2f", entry.strength()),
                entry.affectSelf()), true);
        return 1;
    }

    private static int executeAuraEnv(final CommandSourceStack source,
                                      final String rawId,
                                      final String rawAtmoId) {
        final ServerLevel level = source.getLevel();
        final PostFxAuraSavedData.AuraEntry existing = PostFxAuraSavedData.get(level, rawId);
        if (existing == null) {
            source.sendFailure(Component.translatable("command.frontmine.postfx.aura.not_found", rawId));
            return 0;
        }
        final String trimmed = rawAtmoId == null ? "" : rawAtmoId.trim();
        if (trimmed.isEmpty() || "none".equalsIgnoreCase(trimmed) || "clear".equalsIgnoreCase(trimmed)) {
            PostFxAuraSavedData.upsert(level, existing.withAtmospherePresetId(""));
            PostFxServerEngine.invalidateAll();
            source.sendSuccess(() -> Component.translatable("command.frontmine.postfx.aura.env_cleared",
                    existing.id()), true);
            return 1;
        }
        if (!BuiltInAtmospheres.contains(trimmed)) {
            source.sendFailure(Component.translatable("command.frontmine.postfx.aura.atmo_not_found", trimmed));
            return 0;
        }
        final String cleanAtmo = PostFxPreset.sanitizeId(trimmed);
        PostFxAuraSavedData.upsert(level, existing.withAtmospherePresetId(cleanAtmo));
        PostFxServerEngine.invalidateAll();
        source.sendSuccess(() -> Component.translatable("command.frontmine.postfx.aura.env_set",
                existing.id(), cleanAtmo), true);
        return 1;
    }

    private static int executeAuraRemove(final CommandSourceStack source, final String rawId) {
        final String cleanId = PostFxAuraSavedData.sanitizeId(rawId);
        final ServerLevel level = source.getLevel();
        if (cleanId.isEmpty() || !PostFxAuraSavedData.remove(level, cleanId)) {
            source.sendFailure(Component.translatable("command.frontmine.postfx.aura.not_found", rawId));
            return 0;
        }
        PostFxServerEngine.invalidateAll();
        source.sendSuccess(() -> Component.translatable("command.frontmine.postfx.aura.removed", cleanId), true);
        return 1;
    }

    private static int executeAuraClear(final CommandSourceStack source) {
        final ServerLevel level = source.getLevel();
        final int count = PostFxAuraSavedData.clear(level);
        if (count == 0) {
            source.sendSuccess(() -> Component.translatable("command.frontmine.postfx.aura.empty"), false);
            return 0;
        }
        PostFxServerEngine.invalidateAll();
        source.sendSuccess(() -> Component.translatable("command.frontmine.postfx.aura.cleared", count), true);
        return count;
    }

    private static int executeAuraList(final CommandSourceStack source) {
        final ServerLevel level = source.getLevel();
        final Collection<PostFxAuraSavedData.AuraEntry> all = PostFxAuraSavedData.all(level);
        if (all.isEmpty()) {
            source.sendSuccess(() -> Component.translatable("command.frontmine.postfx.aura.empty"), false);
            return 0;
        }
        source.sendSuccess(() -> Component.translatable("command.frontmine.postfx.aura.list_header",
                all.size(), level.dimension().location().toString()), false);
        for (final PostFxAuraSavedData.AuraEntry a : all) {
            source.sendSuccess(() -> Component.translatable("command.frontmine.postfx.aura.list_entry",
                    a.id(),
                    a.enabled() ? "ON" : "OFF",
                    a.targetExpr(),
                    a.presetId().isEmpty() ? "none" : a.presetId(),
                    a.atmospherePresetId().isEmpty() ? "none" : a.atmospherePresetId(),
                    String.format(Locale.ROOT, "%.1f", a.radius()),
                    String.format(Locale.ROOT, "%.1f", a.edgeFeather()),
                    a.fadeInTicks(),
                    a.fadeOutTicks(),
                    String.format(Locale.ROOT, "%.2f", a.strength()),
                    a.affectSelf()), false);
        }
        return all.size();
    }

    // ------------------------------------------------------------------
    // /fm fx status | reload
    // ------------------------------------------------------------------

    private static int executeStatus(final CommandSourceStack source) {
        final MinecraftServer server = source.getServer();
        final PostFxPresetSavedData presets = PostFxPresetSavedData.get(server);
        int totalZones = 0;
        for (final ServerLevel lvl : server.getAllLevels()) {
            totalZones += VisualFieldSavedData.get(lvl).size();
        }
        final int dimZones = VisualFieldSavedData.get(source.getLevel()).size();
        final int activeLayers = PostFxServerEngine.totalActivePlayerLayers();
        final PostFxAssetCatalog.Catalog cat = PostFxDeliveryManager.getCatalog();
        final int finalTotalZones = totalZones;
        source.sendSuccess(() -> Component.translatable("command.frontmine.postfx.status",
                presets.allPresets().size(),
                BuiltInPresets.all().size(),
                presets.customCount(),
                dimZones,
                finalTotalZones,
                activeLayers,
                cat.shaderCount(),
                cat.overlayCount(),
                cat.lutCount()), false);
        return 1;
    }

    private static int executeReload(final CommandSourceStack source) {
        final MinecraftServer server = source.getServer();
        final PostFxAssetCatalog.Catalog cat = PostFxDeliveryManager.rebuildNow(true, null);
        PostFxNetwork.syncPresetLibraryToAll(server);
        PostFxServerEngine.invalidateAll();
        final int total = PostFxPresetSavedData.get(server).allPresets().size();
        source.sendSuccess(() -> Component.translatable("command.frontmine.postfx.reloaded",
                total, cat.shaderCount(), cat.overlayCount(), cat.lutCount()), true);
        return 1;
    }
}
