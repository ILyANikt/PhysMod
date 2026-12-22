package com.physmod.postfx.command;

import com.mojang.brigadier.arguments.BoolArgumentType;
import com.mojang.brigadier.arguments.FloatArgumentType;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.ArgumentBuilder;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.suggestion.SuggestionProvider;
import com.physmod.postfx.model.AstroEphemeris;
import com.physmod.postfx.model.BuiltInAtmospheres;
import com.physmod.postfx.model.PlayerEffectLayer;
import com.physmod.postfx.model.PostFxClipboard;
import com.physmod.postfx.model.VisualFieldConfig;
import com.physmod.postfx.model.WorldAtmosphereConfig;
import com.physmod.postfx.pack.PostFxAssetCatalog;
import com.physmod.postfx.pack.PostFxDeliveryManager;
import com.physmod.postfx.play.GlobalAtmosphereSavedData;
import com.physmod.postfx.play.PostFxServerEngine;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.SharedSuggestionProvider;
import net.minecraft.commands.arguments.EntityArgument;
import net.minecraft.commands.arguments.ResourceLocationArgument;
import net.minecraft.core.particles.ParticleType;
import net.minecraft.core.particles.SimpleParticleType;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Mth;
import net.minecraftforge.registries.ForgeRegistries;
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
 * OP level 2 command subtree {@code /frontmine env} ({@code /fm env}) for targeted per-player
 * World Atmosphere, FogTools-style fog, 3D ambient particles, and Custom/Procedural Skyboxes.
 * Fully compatible with command blocks and server console (zero client imports).
 */
public final class EnvCommands {

    private static final int DEFAULT_DURATION = -1;
    private static final int DEFAULT_FADE_IN = 20;
    private static final int DEFAULT_FADE_OUT = 20;

    private static final SuggestionProvider<CommandSourceStack> PRESET_SUGGESTIONS =
            (ctx, builder) -> SharedSuggestionProvider.suggest(BuiltInAtmospheres.allIds(), builder);

    private static String quoteIfNeeded(final String s) {
        if (s == null || s.isEmpty()) {
            return "\"\"";
        }
        for (int i = 0; i < s.length(); i++) {
            final char c = s.charAt(i);
            final boolean ok = (c >= '0' && c <= '9') || (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z')
                    || c == '_' || c == '-' || c == '.' || c == '+';
            if (!ok) {
                return "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
            }
        }
        return s;
    }

    private static final Map<String, String> BUILTIN_SKYBOX_ALIASES;

    static {
        final Map<String, String> map = new LinkedHashMap<>();
        for (final String fullId : WorldAtmosphereConfig.BUILTIN_SKYBOX_IDS) {
            final int colon = fullId.indexOf(':');
            if (colon >= 0 && colon + 1 < fullId.length()) {
                map.put(fullId.substring(colon + 1), fullId);
            }
        }
        BUILTIN_SKYBOX_ALIASES = Collections.unmodifiableMap(map);
    }

    private static final SuggestionProvider<CommandSourceStack> SKYBOX_SUGGESTIONS = (ctx, builder) -> {
        final Set<String> ids = new LinkedHashSet<>();
        ids.addAll(BUILTIN_SKYBOX_ALIASES.keySet());
        for (final String id : WorldAtmosphereConfig.BUILTIN_SKYBOX_IDS) {
            ids.add(quoteIfNeeded(id));
        }
        for (final PostFxAssetCatalog.AssetEntry e : PostFxDeliveryManager.getCatalog().entries()) {
            if (e.kind() == PostFxAssetCatalog.AssetKind.SKYBOX) {
                ids.add(quoteIfNeeded(e.id()));
            }
        }
        return SharedSuggestionProvider.suggest(ids, builder);
    };

    private static String resolveSkyboxId(final String cleanId) {
        if (cleanId.indexOf(':') >= 0) {
            return cleanId;
        }
        for (final PostFxAssetCatalog.AssetEntry e : PostFxDeliveryManager.getCatalog().entries()) {
            if (e.kind() == PostFxAssetCatalog.AssetKind.SKYBOX && e.id().equals(cleanId)) {
                return cleanId;
            }
        }
        final String builtIn = BUILTIN_SKYBOX_ALIASES.get(cleanId);
        return builtIn != null ? builtIn : cleanId;
    }

    private static final SuggestionProvider<CommandSourceStack> SHAPE_SUGGESTIONS =
            (ctx, builder) -> SharedSuggestionProvider.suggest(List.of("sphere", "cylinder"), builder);

    /** Tunable realistic-sky keys ({@code /fm env astro tune} / {@code /fm env global astro tune}). */
    private static final List<String> ASTRO_TUNE_KEYS =
            List.of("moon_day_visibility", "moon_glare_fade", "halo", "libration", "moon_synodic");
    private static final SuggestionProvider<CommandSourceStack> ASTRO_TUNE_SUGGESTIONS =
            (ctx, builder) -> SharedSuggestionProvider.suggest(ASTRO_TUNE_KEYS, builder);

    private static final SuggestionProvider<CommandSourceStack> PARTICLE_SUGGESTIONS =
            (ctx, builder) -> {
                final List<ResourceLocation> ids = new ArrayList<>();
                for (final Map.Entry<net.minecraft.resources.ResourceKey<ParticleType<?>>, ParticleType<?>> e
                        : ForgeRegistries.PARTICLE_TYPES.getEntries()) {
                    if (e.getValue() instanceof SimpleParticleType) {
                        ids.add(e.getKey().location());
                    }
                }
                return SharedSuggestionProvider.suggestResource(ids, builder);
            };

    private EnvCommands() {
    }

    public static LiteralArgumentBuilder<CommandSourceStack> build() {
        return Commands.literal("env")
                .requires(source -> source.hasPermission(2))
                .then(buildApply())
                .then(buildSkybox())
                .then(buildFog())
                .then(buildVolume())
                .then(buildParticles())
                .then(buildAstro())
                .then(buildGlobal())
                .then(buildClear())
                .then(Commands.literal("list").executes(ctx -> executeList(ctx.getSource())));
    }

    private static <T extends ArgumentBuilder<CommandSourceStack, T>> T attachApplyTail(
            final T branch,
            final ToIntFunction<CommandContext<CommandSourceStack>> durationGetter) {
        return branch
                .executes(ctx -> executeApply(ctx.getSource(),
                        EntityArgument.getPlayers(ctx, "targets"),
                        StringArgumentType.getString(ctx, "presetId"),
                        durationGetter.applyAsInt(ctx),
                        DEFAULT_FADE_IN, DEFAULT_FADE_OUT))
                .then(Commands.argument("fadeIn", IntegerArgumentType.integer(0, VisualFieldConfig.MAX_FADE_TICKS))
                        .executes(ctx -> executeApply(ctx.getSource(),
                                EntityArgument.getPlayers(ctx, "targets"),
                                StringArgumentType.getString(ctx, "presetId"),
                                durationGetter.applyAsInt(ctx),
                                IntegerArgumentType.getInteger(ctx, "fadeIn"),
                                DEFAULT_FADE_OUT))
                        .then(Commands.argument("fadeOut", IntegerArgumentType.integer(0, VisualFieldConfig.MAX_FADE_TICKS))
                                .executes(ctx -> executeApply(ctx.getSource(),
                                        EntityArgument.getPlayers(ctx, "targets"),
                                        StringArgumentType.getString(ctx, "presetId"),
                                        durationGetter.applyAsInt(ctx),
                                        IntegerArgumentType.getInteger(ctx, "fadeIn"),
                                        IntegerArgumentType.getInteger(ctx, "fadeOut")))));
    }

    private static LiteralArgumentBuilder<CommandSourceStack> buildApply() {
        return Commands.literal("apply")
                .then(Commands.argument("targets", EntityArgument.players())
                        .then(Commands.argument("presetId", StringArgumentType.string())
                                .suggests(PRESET_SUGGESTIONS)
                                .executes(ctx -> executeApply(ctx.getSource(),
                                        EntityArgument.getPlayers(ctx, "targets"),
                                        StringArgumentType.getString(ctx, "presetId"),
                                        DEFAULT_DURATION, DEFAULT_FADE_IN, DEFAULT_FADE_OUT))
                                .then(attachApplyTail(Commands.literal("infinite"), ctx -> -1))
                                .then(attachApplyTail(
                                        Commands.argument("durationTicks", IntegerArgumentType.integer(-1, PlayerEffectLayer.MAX_DURATION_TICKS)),
                                        ctx -> IntegerArgumentType.getInteger(ctx, "durationTicks")))));
    }

    private static <T extends ArgumentBuilder<CommandSourceStack, T>> T attachSkyboxTail(
            final T branch,
            final ToIntFunction<CommandContext<CommandSourceStack>> durationGetter) {
        return branch
                .executes(ctx -> executeSkybox(ctx.getSource(),
                        EntityArgument.getPlayers(ctx, "targets"),
                        StringArgumentType.getString(ctx, "skyboxId"),
                        FloatArgumentType.getFloat(ctx, "opacity"),
                        FloatArgumentType.getFloat(ctx, "rotSpeed"),
                        durationGetter.applyAsInt(ctx),
                        DEFAULT_FADE_IN))
                .then(Commands.argument("fadeIn", IntegerArgumentType.integer(0, VisualFieldConfig.MAX_FADE_TICKS))
                        .executes(ctx -> executeSkybox(ctx.getSource(),
                                EntityArgument.getPlayers(ctx, "targets"),
                                StringArgumentType.getString(ctx, "skyboxId"),
                                FloatArgumentType.getFloat(ctx, "opacity"),
                                FloatArgumentType.getFloat(ctx, "rotSpeed"),
                                durationGetter.applyAsInt(ctx),
                                IntegerArgumentType.getInteger(ctx, "fadeIn"))));
    }

    private static LiteralArgumentBuilder<CommandSourceStack> buildSkybox() {
        return Commands.literal("skybox")
                .then(Commands.argument("targets", EntityArgument.players())
                        .then(Commands.argument("skyboxId", StringArgumentType.string())
                                .suggests(SKYBOX_SUGGESTIONS)
                                .executes(ctx -> executeSkybox(ctx.getSource(),
                                        EntityArgument.getPlayers(ctx, "targets"),
                                        StringArgumentType.getString(ctx, "skyboxId"),
                                        1.0f, 0.0f, DEFAULT_DURATION, DEFAULT_FADE_IN))
                                .then(Commands.argument("opacity", FloatArgumentType.floatArg(0.0f, 1.0f))
                                        .executes(ctx -> executeSkybox(ctx.getSource(),
                                                EntityArgument.getPlayers(ctx, "targets"),
                                                StringArgumentType.getString(ctx, "skyboxId"),
                                                FloatArgumentType.getFloat(ctx, "opacity"),
                                                0.0f, DEFAULT_DURATION, DEFAULT_FADE_IN))
                                        .then(Commands.argument("rotSpeed", FloatArgumentType.floatArg(-10.0f, 10.0f))
                                                .executes(ctx -> executeSkybox(ctx.getSource(),
                                                        EntityArgument.getPlayers(ctx, "targets"),
                                                        StringArgumentType.getString(ctx, "skyboxId"),
                                                        FloatArgumentType.getFloat(ctx, "opacity"),
                                                        FloatArgumentType.getFloat(ctx, "rotSpeed"),
                                                        DEFAULT_DURATION, DEFAULT_FADE_IN))
                                                .then(attachSkyboxTail(Commands.literal("infinite"), ctx -> -1))
                                                .then(attachSkyboxTail(
                                                        Commands.argument("durationTicks", IntegerArgumentType.integer(-1, PlayerEffectLayer.MAX_DURATION_TICKS)),
                                                        ctx -> IntegerArgumentType.getInteger(ctx, "durationTicks")))))));
    }

    private static <T extends ArgumentBuilder<CommandSourceStack, T>> T attachFogTail(
            final T branch,
            final ToIntFunction<CommandContext<CommandSourceStack>> durationGetter) {
        return branch
                .executes(ctx -> executeFog(ctx.getSource(),
                        EntityArgument.getPlayers(ctx, "targets"),
                        StringArgumentType.getString(ctx, "hexColor"),
                        FloatArgumentType.getFloat(ctx, "near"),
                        FloatArgumentType.getFloat(ctx, "far"),
                        FloatArgumentType.getFloat(ctx, "density"),
                        StringArgumentType.getString(ctx, "shape"),
                        durationGetter.applyAsInt(ctx),
                        DEFAULT_FADE_IN))
                .then(Commands.argument("fadeIn", IntegerArgumentType.integer(0, VisualFieldConfig.MAX_FADE_TICKS))
                        .executes(ctx -> executeFog(ctx.getSource(),
                                EntityArgument.getPlayers(ctx, "targets"),
                                StringArgumentType.getString(ctx, "hexColor"),
                                FloatArgumentType.getFloat(ctx, "near"),
                                FloatArgumentType.getFloat(ctx, "far"),
                                FloatArgumentType.getFloat(ctx, "density"),
                                StringArgumentType.getString(ctx, "shape"),
                                durationGetter.applyAsInt(ctx),
                                IntegerArgumentType.getInteger(ctx, "fadeIn"))));
    }

    private static LiteralArgumentBuilder<CommandSourceStack> buildFog() {
        return Commands.literal("fog")
                .then(Commands.argument("targets", EntityArgument.players())
                        .then(Commands.argument("hexColor", StringArgumentType.string())
                                .then(Commands.argument("near", FloatArgumentType.floatArg(0.0f, WorldAtmosphereConfig.MAX_FOG_NEAR))
                                        .then(Commands.argument("far", FloatArgumentType.floatArg(2.0f, WorldAtmosphereConfig.MAX_FOG_FAR))
                                                .executes(ctx -> executeFog(ctx.getSource(),
                                                        EntityArgument.getPlayers(ctx, "targets"),
                                                        StringArgumentType.getString(ctx, "hexColor"),
                                                        FloatArgumentType.getFloat(ctx, "near"),
                                                        FloatArgumentType.getFloat(ctx, "far"),
                                                        0.85f, "sphere", DEFAULT_DURATION, DEFAULT_FADE_IN))
                                                .then(Commands.argument("density", FloatArgumentType.floatArg(0.0f, 1.0f))
                                                        .executes(ctx -> executeFog(ctx.getSource(),
                                                                EntityArgument.getPlayers(ctx, "targets"),
                                                                StringArgumentType.getString(ctx, "hexColor"),
                                                                FloatArgumentType.getFloat(ctx, "near"),
                                                                FloatArgumentType.getFloat(ctx, "far"),
                                                                FloatArgumentType.getFloat(ctx, "density"),
                                                                "sphere", DEFAULT_DURATION, DEFAULT_FADE_IN))
                                                        .then(Commands.argument("shape", StringArgumentType.word())
                                                                .suggests(SHAPE_SUGGESTIONS)
                                                                .executes(ctx -> executeFog(ctx.getSource(),
                                                                        EntityArgument.getPlayers(ctx, "targets"),
                                                                        StringArgumentType.getString(ctx, "hexColor"),
                                                                        FloatArgumentType.getFloat(ctx, "near"),
                                                                        FloatArgumentType.getFloat(ctx, "far"),
                                                                        FloatArgumentType.getFloat(ctx, "density"),
                                                                        StringArgumentType.getString(ctx, "shape"),
                                                                        DEFAULT_DURATION, DEFAULT_FADE_IN))
                                                                .then(attachFogTail(Commands.literal("infinite"), ctx -> -1))
                                                                .then(attachFogTail(
                                                                        Commands.argument("durationTicks", IntegerArgumentType.integer(-1, PlayerEffectLayer.MAX_DURATION_TICKS)),
                                                                        ctx -> IntegerArgumentType.getInteger(ctx, "durationTicks")))))))));
    }

    private static <T extends ArgumentBuilder<CommandSourceStack, T>> T attachVolumeTail(
            final T branch,
            final ToIntFunction<CommandContext<CommandSourceStack>> durationGetter) {
        return branch
                .executes(ctx -> executeVolume(ctx.getSource(),
                        EntityArgument.getPlayers(ctx, "targets"),
                        FloatArgumentType.getFloat(ctx, "density"),
                        FloatArgumentType.getFloat(ctx, "shafts"),
                        FloatArgumentType.getFloat(ctx, "dust"),
                        FloatArgumentType.getFloat(ctx, "scatter"),
                        StringArgumentType.getString(ctx, "hexColor"),
                        FloatArgumentType.getFloat(ctx, "heightFalloff"),
                        durationGetter.applyAsInt(ctx),
                        DEFAULT_FADE_IN))
                .then(Commands.argument("fadeIn", IntegerArgumentType.integer(0, VisualFieldConfig.MAX_FADE_TICKS))
                        .executes(ctx -> executeVolume(ctx.getSource(),
                                EntityArgument.getPlayers(ctx, "targets"),
                                FloatArgumentType.getFloat(ctx, "density"),
                                FloatArgumentType.getFloat(ctx, "shafts"),
                                FloatArgumentType.getFloat(ctx, "dust"),
                                FloatArgumentType.getFloat(ctx, "scatter"),
                                StringArgumentType.getString(ctx, "hexColor"),
                                FloatArgumentType.getFloat(ctx, "heightFalloff"),
                                durationGetter.applyAsInt(ctx),
                                IntegerArgumentType.getInteger(ctx, "fadeIn"))));
    }

    private static LiteralArgumentBuilder<CommandSourceStack> buildVolume() {
        final String defaultHex = String.format("#%06X", WorldAtmosphereConfig.DEFAULT_VOL_COLOR);
        return Commands.literal("volume")
                .then(Commands.argument("targets", EntityArgument.players())
                        .then(Commands.argument("density", FloatArgumentType.floatArg(0.0f, 1.0f))
                                .then(Commands.argument("shafts", FloatArgumentType.floatArg(0.0f, 1.0f))
                                        .then(Commands.argument("dust", FloatArgumentType.floatArg(0.0f, 1.0f))
                                                .then(Commands.argument("scatter", FloatArgumentType.floatArg(0.0f, 1.0f))
                                                        .executes(ctx -> executeVolume(ctx.getSource(),
                                                                EntityArgument.getPlayers(ctx, "targets"),
                                                                FloatArgumentType.getFloat(ctx, "density"),
                                                                FloatArgumentType.getFloat(ctx, "shafts"),
                                                                FloatArgumentType.getFloat(ctx, "dust"),
                                                                FloatArgumentType.getFloat(ctx, "scatter"),
                                                                defaultHex,
                                                                WorldAtmosphereConfig.DEFAULT_VOL_HEIGHT_FALLOFF,
                                                                DEFAULT_DURATION, DEFAULT_FADE_IN))
                                                        .then(Commands.argument("hexColor", StringArgumentType.string())
                                                                .executes(ctx -> executeVolume(ctx.getSource(),
                                                                        EntityArgument.getPlayers(ctx, "targets"),
                                                                        FloatArgumentType.getFloat(ctx, "density"),
                                                                        FloatArgumentType.getFloat(ctx, "shafts"),
                                                                        FloatArgumentType.getFloat(ctx, "dust"),
                                                                        FloatArgumentType.getFloat(ctx, "scatter"),
                                                                        StringArgumentType.getString(ctx, "hexColor"),
                                                                        WorldAtmosphereConfig.DEFAULT_VOL_HEIGHT_FALLOFF,
                                                                        DEFAULT_DURATION, DEFAULT_FADE_IN))
                                                                .then(Commands.argument("heightFalloff", FloatArgumentType.floatArg(0.0f, 1.0f))
                                                                        .executes(ctx -> executeVolume(ctx.getSource(),
                                                                                EntityArgument.getPlayers(ctx, "targets"),
                                                                                FloatArgumentType.getFloat(ctx, "density"),
                                                                                FloatArgumentType.getFloat(ctx, "shafts"),
                                                                                FloatArgumentType.getFloat(ctx, "dust"),
                                                                                FloatArgumentType.getFloat(ctx, "scatter"),
                                                                                StringArgumentType.getString(ctx, "hexColor"),
                                                                                FloatArgumentType.getFloat(ctx, "heightFalloff"),
                                                                                DEFAULT_DURATION, DEFAULT_FADE_IN))
                                                                        .then(attachVolumeTail(Commands.literal("infinite"), ctx -> -1))
                                                                        .then(attachVolumeTail(
                                                                                Commands.argument("durationTicks", IntegerArgumentType.integer(-1, PlayerEffectLayer.MAX_DURATION_TICKS)),
                                                                                ctx -> IntegerArgumentType.getInteger(ctx, "durationTicks"))))))))));
    }

    private static LiteralArgumentBuilder<CommandSourceStack> buildParticles() {
        return Commands.literal("particles")
                .then(Commands.argument("targets", EntityArgument.players())
                        .then(Commands.argument("particleId", ResourceLocationArgument.id())
                                .suggests(PARTICLE_SUGGESTIONS)
                                .then(Commands.argument("count", IntegerArgumentType.integer(1, 40))
                                        .then(Commands.argument("radius", FloatArgumentType.floatArg(2.0f, 48.0f))
                                                .executes(ctx -> executeParticles(ctx.getSource(),
                                                        EntityArgument.getPlayers(ctx, "targets"),
                                                        ResourceLocationArgument.getId(ctx, "particleId"),
                                                        IntegerArgumentType.getInteger(ctx, "count"),
                                                        FloatArgumentType.getFloat(ctx, "radius"),
                                                        0.0f, -0.02f, 0.0f, DEFAULT_DURATION))
                                                .then(Commands.argument("vx", FloatArgumentType.floatArg(-2.0f, 2.0f))
                                                        .then(Commands.argument("vy", FloatArgumentType.floatArg(-2.0f, 2.0f))
                                                                .then(Commands.argument("vz", FloatArgumentType.floatArg(-2.0f, 2.0f))
                                                                        .executes(ctx -> executeParticles(ctx.getSource(),
                                                                                EntityArgument.getPlayers(ctx, "targets"),
                                                                                ResourceLocationArgument.getId(ctx, "particleId"),
                                                                                IntegerArgumentType.getInteger(ctx, "count"),
                                                                                FloatArgumentType.getFloat(ctx, "radius"),
                                                                                FloatArgumentType.getFloat(ctx, "vx"),
                                                                                FloatArgumentType.getFloat(ctx, "vy"),
                                                                                FloatArgumentType.getFloat(ctx, "vz"),
                                                                                DEFAULT_DURATION))
                                                                        .then(Commands.literal("infinite")
                                                                                .executes(ctx -> executeParticles(ctx.getSource(),
                                                                                        EntityArgument.getPlayers(ctx, "targets"),
                                                                                        ResourceLocationArgument.getId(ctx, "particleId"),
                                                                                        IntegerArgumentType.getInteger(ctx, "count"),
                                                                                        FloatArgumentType.getFloat(ctx, "radius"),
                                                                                        FloatArgumentType.getFloat(ctx, "vx"),
                                                                                        FloatArgumentType.getFloat(ctx, "vy"),
                                                                                        FloatArgumentType.getFloat(ctx, "vz"),
                                                                                        -1)))
                                                                        .then(Commands.argument("durationTicks", IntegerArgumentType.integer(-1, PlayerEffectLayer.MAX_DURATION_TICKS))
                                                                                .executes(ctx -> executeParticles(ctx.getSource(),
                                                                                        EntityArgument.getPlayers(ctx, "targets"),
                                                                                        ResourceLocationArgument.getId(ctx, "particleId"),
                                                                                        IntegerArgumentType.getInteger(ctx, "count"),
                                                                                        FloatArgumentType.getFloat(ctx, "radius"),
                                                                                        FloatArgumentType.getFloat(ctx, "vx"),
                                                                                        FloatArgumentType.getFloat(ctx, "vy"),
                                                                                        FloatArgumentType.getFloat(ctx, "vz"),
                                                                                        IntegerArgumentType.getInteger(ctx, "durationTicks")))))))))));
    }

    private static LiteralArgumentBuilder<CommandSourceStack> buildAstro() {
        return Commands.literal("astro")
                .then(Commands.literal("info")
                        .executes(ctx -> executeAstroInfo(ctx.getSource())))
                .then(Commands.literal("reset")
                        .then(Commands.literal("global")
                                .executes(ctx -> executeAstroResetGlobal(ctx.getSource())))
                        .then(Commands.literal("all")
                                .executes(ctx -> executeAstroResetAll(ctx.getSource())))
                        .then(Commands.argument("targets", EntityArgument.players())
                                .executes(ctx -> executeAstroResetTargets(ctx.getSource(),
                                        EntityArgument.getPlayers(ctx, "targets")))))
                .then(Commands.literal("tune")
                        .then(Commands.argument("targets", EntityArgument.players())
                                .then(Commands.argument("key", StringArgumentType.string())
                                        .suggests(ASTRO_TUNE_SUGGESTIONS)
                                        .then(Commands.argument("value", FloatArgumentType.floatArg())
                                                .executes(ctx -> executeAstroTune(ctx.getSource(),
                                                        EntityArgument.getPlayers(ctx, "targets"),
                                                        StringArgumentType.getString(ctx, "key"),
                                                        FloatArgumentType.getFloat(ctx, "value")))))))
                .then(Commands.argument("targets", EntityArgument.players())
                        .then(Commands.argument("enabled", BoolArgumentType.bool())
                                .executes(ctx -> executeAstro(ctx.getSource(),
                                        EntityArgument.getPlayers(ctx, "targets"),
                                        BoolArgumentType.getBool(ctx, "enabled"),
                                        WorldAtmosphereConfig.DEFAULT_ASTRO_LATITUDE,
                                        WorldAtmosphereConfig.DEFAULT_ASTRO_BORTLE,
                                        WorldAtmosphereConfig.DEFAULT_ASTRO_STAR_BRIGHTNESS,
                                        WorldAtmosphereConfig.DEFAULT_ASTRO_MILKY_WAY,
                                        WorldAtmosphereConfig.DEFAULT_ASTRO_DSO_BRIGHTNESS,
                                        WorldAtmosphereConfig.DEFAULT_ASTRO_SEASON_DEG,
                                        DEFAULT_DURATION))
                                .then(Commands.argument("latitude", FloatArgumentType.floatArg(
                                                WorldAtmosphereConfig.MIN_ASTRO_LATITUDE, WorldAtmosphereConfig.MAX_ASTRO_LATITUDE))
                                        .executes(ctx -> executeAstro(ctx.getSource(),
                                                EntityArgument.getPlayers(ctx, "targets"),
                                                BoolArgumentType.getBool(ctx, "enabled"),
                                                FloatArgumentType.getFloat(ctx, "latitude"),
                                                WorldAtmosphereConfig.DEFAULT_ASTRO_BORTLE,
                                                WorldAtmosphereConfig.DEFAULT_ASTRO_STAR_BRIGHTNESS,
                                                WorldAtmosphereConfig.DEFAULT_ASTRO_MILKY_WAY,
                                                WorldAtmosphereConfig.DEFAULT_ASTRO_DSO_BRIGHTNESS,
                                                WorldAtmosphereConfig.DEFAULT_ASTRO_SEASON_DEG,
                                                DEFAULT_DURATION))
                                        .then(Commands.argument("bortle", FloatArgumentType.floatArg(
                                                        WorldAtmosphereConfig.MIN_ASTRO_BORTLE, WorldAtmosphereConfig.MAX_ASTRO_BORTLE))
                                                .executes(ctx -> executeAstro(ctx.getSource(),
                                                        EntityArgument.getPlayers(ctx, "targets"),
                                                        BoolArgumentType.getBool(ctx, "enabled"),
                                                        FloatArgumentType.getFloat(ctx, "latitude"),
                                                        FloatArgumentType.getFloat(ctx, "bortle"),
                                                        WorldAtmosphereConfig.DEFAULT_ASTRO_STAR_BRIGHTNESS,
                                                        WorldAtmosphereConfig.DEFAULT_ASTRO_MILKY_WAY,
                                                        WorldAtmosphereConfig.DEFAULT_ASTRO_DSO_BRIGHTNESS,
                                                        WorldAtmosphereConfig.DEFAULT_ASTRO_SEASON_DEG,
                                                        DEFAULT_DURATION))
                                                .then(Commands.argument("starBrightness", FloatArgumentType.floatArg(
                                                                WorldAtmosphereConfig.MIN_ASTRO_STAR_BRIGHTNESS, WorldAtmosphereConfig.MAX_ASTRO_STAR_BRIGHTNESS))
                                                        .executes(ctx -> executeAstro(ctx.getSource(),
                                                                EntityArgument.getPlayers(ctx, "targets"),
                                                                BoolArgumentType.getBool(ctx, "enabled"),
                                                                FloatArgumentType.getFloat(ctx, "latitude"),
                                                                FloatArgumentType.getFloat(ctx, "bortle"),
                                                                FloatArgumentType.getFloat(ctx, "starBrightness"),
                                                                WorldAtmosphereConfig.DEFAULT_ASTRO_MILKY_WAY,
                                                                WorldAtmosphereConfig.DEFAULT_ASTRO_DSO_BRIGHTNESS,
                                                                WorldAtmosphereConfig.DEFAULT_ASTRO_SEASON_DEG,
                                                                DEFAULT_DURATION))
                                                        .then(Commands.argument("milkyWay", FloatArgumentType.floatArg(
                                                                        WorldAtmosphereConfig.MIN_ASTRO_MILKY_WAY, WorldAtmosphereConfig.MAX_ASTRO_MILKY_WAY))
                                                                .executes(ctx -> executeAstro(ctx.getSource(),
                                                                        EntityArgument.getPlayers(ctx, "targets"),
                                                                        BoolArgumentType.getBool(ctx, "enabled"),
                                                                        FloatArgumentType.getFloat(ctx, "latitude"),
                                                                        FloatArgumentType.getFloat(ctx, "bortle"),
                                                                        FloatArgumentType.getFloat(ctx, "starBrightness"),
                                                                        FloatArgumentType.getFloat(ctx, "milkyWay"),
                                                                        WorldAtmosphereConfig.DEFAULT_ASTRO_DSO_BRIGHTNESS,
                                                                        WorldAtmosphereConfig.DEFAULT_ASTRO_SEASON_DEG,
                                                                        DEFAULT_DURATION))
                                                                .then(Commands.argument("dsoBrightness", FloatArgumentType.floatArg(
                                                                                WorldAtmosphereConfig.MIN_ASTRO_DSO_BRIGHTNESS, WorldAtmosphereConfig.MAX_ASTRO_DSO_BRIGHTNESS))
                                                                        .executes(ctx -> executeAstro(ctx.getSource(),
                                                                                EntityArgument.getPlayers(ctx, "targets"),
                                                                                BoolArgumentType.getBool(ctx, "enabled"),
                                                                                FloatArgumentType.getFloat(ctx, "latitude"),
                                                                                FloatArgumentType.getFloat(ctx, "bortle"),
                                                                                FloatArgumentType.getFloat(ctx, "starBrightness"),
                                                                                FloatArgumentType.getFloat(ctx, "milkyWay"),
                                                                                FloatArgumentType.getFloat(ctx, "dsoBrightness"),
                                                                                WorldAtmosphereConfig.DEFAULT_ASTRO_SEASON_DEG,
                                                                                DEFAULT_DURATION))
                                                                        .then(Commands.argument("seasonDeg", FloatArgumentType.floatArg(
                                                                                        WorldAtmosphereConfig.MIN_ASTRO_SEASON_DEG, WorldAtmosphereConfig.MAX_ASTRO_SEASON_DEG))
                                                                                .executes(ctx -> executeAstro(ctx.getSource(),
                                                                                        EntityArgument.getPlayers(ctx, "targets"),
                                                                                        BoolArgumentType.getBool(ctx, "enabled"),
                                                                                        FloatArgumentType.getFloat(ctx, "latitude"),
                                                                                        FloatArgumentType.getFloat(ctx, "bortle"),
                                                                                        FloatArgumentType.getFloat(ctx, "starBrightness"),
                                                                                        FloatArgumentType.getFloat(ctx, "milkyWay"),
                                                                                        FloatArgumentType.getFloat(ctx, "dsoBrightness"),
                                                                                        FloatArgumentType.getFloat(ctx, "seasonDeg"),
                                                                                        DEFAULT_DURATION))
                                                                                .then(Commands.literal("infinite")
                                                                                        .executes(ctx -> executeAstro(ctx.getSource(),
                                                                                                EntityArgument.getPlayers(ctx, "targets"),
                                                                                                BoolArgumentType.getBool(ctx, "enabled"),
                                                                                                FloatArgumentType.getFloat(ctx, "latitude"),
                                                                                                FloatArgumentType.getFloat(ctx, "bortle"),
                                                                                                FloatArgumentType.getFloat(ctx, "starBrightness"),
                                                                                                FloatArgumentType.getFloat(ctx, "milkyWay"),
                                                                                                FloatArgumentType.getFloat(ctx, "dsoBrightness"),
                                                                                                FloatArgumentType.getFloat(ctx, "seasonDeg"),
                                                                                                -1)))
                                                                                .then(Commands.argument("durationTicks", IntegerArgumentType.integer(-1, PlayerEffectLayer.MAX_DURATION_TICKS))
                                                                                        .executes(ctx -> executeAstro(ctx.getSource(),
                                                                                                EntityArgument.getPlayers(ctx, "targets"),
                                                                                                BoolArgumentType.getBool(ctx, "enabled"),
                                                                                                FloatArgumentType.getFloat(ctx, "latitude"),
                                                                                                FloatArgumentType.getFloat(ctx, "bortle"),
                                                                                                FloatArgumentType.getFloat(ctx, "starBrightness"),
                                                                                                FloatArgumentType.getFloat(ctx, "milkyWay"),
                                                                                                FloatArgumentType.getFloat(ctx, "dsoBrightness"),
                                                                                                FloatArgumentType.getFloat(ctx, "seasonDeg"),
                                                                                                IntegerArgumentType.getInteger(ctx, "durationTicks"))))))))))));
    }

    private static LiteralArgumentBuilder<CommandSourceStack> buildGlobal() {
        return Commands.literal("global")
                .then(Commands.literal("preset")
                        .then(Commands.argument("presetId", StringArgumentType.string())
                                .suggests(PRESET_SUGGESTIONS)
                                .executes(ctx -> executeGlobalPreset(ctx.getSource(),
                                        StringArgumentType.getString(ctx, "presetId")))))
                .then(Commands.literal("astro")
                        .then(Commands.literal("tune")
                                .then(Commands.argument("key", StringArgumentType.string())
                                        .suggests(ASTRO_TUNE_SUGGESTIONS)
                                        .then(Commands.argument("value", FloatArgumentType.floatArg())
                                                .executes(ctx -> executeGlobalAstroTune(ctx.getSource(),
                                                        StringArgumentType.getString(ctx, "key"),
                                                        FloatArgumentType.getFloat(ctx, "value"))))))
                        .then(Commands.literal("reset")
                                .executes(ctx -> executeAstroResetGlobal(ctx.getSource())))
                        .then(Commands.argument("enabled", BoolArgumentType.bool())
                                .executes(ctx -> executeGlobalAstro(ctx.getSource(),
                                        BoolArgumentType.getBool(ctx, "enabled"),
                                        WorldAtmosphereConfig.DEFAULT_ASTRO_LATITUDE,
                                        WorldAtmosphereConfig.DEFAULT_ASTRO_BORTLE,
                                        WorldAtmosphereConfig.DEFAULT_ASTRO_STAR_BRIGHTNESS,
                                        WorldAtmosphereConfig.DEFAULT_ASTRO_MILKY_WAY,
                                        WorldAtmosphereConfig.DEFAULT_ASTRO_DSO_BRIGHTNESS,
                                        WorldAtmosphereConfig.DEFAULT_ASTRO_SEASON_DEG))
                                .then(Commands.argument("latitude", FloatArgumentType.floatArg(
                                                WorldAtmosphereConfig.MIN_ASTRO_LATITUDE, WorldAtmosphereConfig.MAX_ASTRO_LATITUDE))
                                        .executes(ctx -> executeGlobalAstro(ctx.getSource(),
                                                BoolArgumentType.getBool(ctx, "enabled"),
                                                FloatArgumentType.getFloat(ctx, "latitude"),
                                                WorldAtmosphereConfig.DEFAULT_ASTRO_BORTLE,
                                                WorldAtmosphereConfig.DEFAULT_ASTRO_STAR_BRIGHTNESS,
                                                WorldAtmosphereConfig.DEFAULT_ASTRO_MILKY_WAY,
                                                WorldAtmosphereConfig.DEFAULT_ASTRO_DSO_BRIGHTNESS,
                                                WorldAtmosphereConfig.DEFAULT_ASTRO_SEASON_DEG))
                                        .then(Commands.argument("bortle", FloatArgumentType.floatArg(
                                                        WorldAtmosphereConfig.MIN_ASTRO_BORTLE, WorldAtmosphereConfig.MAX_ASTRO_BORTLE))
                                                .executes(ctx -> executeGlobalAstro(ctx.getSource(),
                                                        BoolArgumentType.getBool(ctx, "enabled"),
                                                        FloatArgumentType.getFloat(ctx, "latitude"),
                                                        FloatArgumentType.getFloat(ctx, "bortle"),
                                                        WorldAtmosphereConfig.DEFAULT_ASTRO_STAR_BRIGHTNESS,
                                                        WorldAtmosphereConfig.DEFAULT_ASTRO_MILKY_WAY,
                                                        WorldAtmosphereConfig.DEFAULT_ASTRO_DSO_BRIGHTNESS,
                                                        WorldAtmosphereConfig.DEFAULT_ASTRO_SEASON_DEG))
                                                .then(Commands.argument("starBrightness", FloatArgumentType.floatArg(
                                                                WorldAtmosphereConfig.MIN_ASTRO_STAR_BRIGHTNESS, WorldAtmosphereConfig.MAX_ASTRO_STAR_BRIGHTNESS))
                                                        .executes(ctx -> executeGlobalAstro(ctx.getSource(),
                                                                BoolArgumentType.getBool(ctx, "enabled"),
                                                                FloatArgumentType.getFloat(ctx, "latitude"),
                                                                FloatArgumentType.getFloat(ctx, "bortle"),
                                                                FloatArgumentType.getFloat(ctx, "starBrightness"),
                                                                WorldAtmosphereConfig.DEFAULT_ASTRO_MILKY_WAY,
                                                                WorldAtmosphereConfig.DEFAULT_ASTRO_DSO_BRIGHTNESS,
                                                                WorldAtmosphereConfig.DEFAULT_ASTRO_SEASON_DEG))
                                                        .then(Commands.argument("milkyWay", FloatArgumentType.floatArg(
                                                                        WorldAtmosphereConfig.MIN_ASTRO_MILKY_WAY, WorldAtmosphereConfig.MAX_ASTRO_MILKY_WAY))
                                                                .executes(ctx -> executeGlobalAstro(ctx.getSource(),
                                                                        BoolArgumentType.getBool(ctx, "enabled"),
                                                                        FloatArgumentType.getFloat(ctx, "latitude"),
                                                                        FloatArgumentType.getFloat(ctx, "bortle"),
                                                                        FloatArgumentType.getFloat(ctx, "starBrightness"),
                                                                        FloatArgumentType.getFloat(ctx, "milkyWay"),
                                                                        WorldAtmosphereConfig.DEFAULT_ASTRO_DSO_BRIGHTNESS,
                                                                        WorldAtmosphereConfig.DEFAULT_ASTRO_SEASON_DEG))
                                                                .then(Commands.argument("dsoBrightness", FloatArgumentType.floatArg(
                                                                                WorldAtmosphereConfig.MIN_ASTRO_DSO_BRIGHTNESS, WorldAtmosphereConfig.MAX_ASTRO_DSO_BRIGHTNESS))
                                                                        .executes(ctx -> executeGlobalAstro(ctx.getSource(),
                                                                                BoolArgumentType.getBool(ctx, "enabled"),
                                                                                FloatArgumentType.getFloat(ctx, "latitude"),
                                                                                FloatArgumentType.getFloat(ctx, "bortle"),
                                                                                FloatArgumentType.getFloat(ctx, "starBrightness"),
                                                                                FloatArgumentType.getFloat(ctx, "milkyWay"),
                                                                                FloatArgumentType.getFloat(ctx, "dsoBrightness"),
                                                                                WorldAtmosphereConfig.DEFAULT_ASTRO_SEASON_DEG))
                                                                        .then(Commands.argument("seasonDeg", FloatArgumentType.floatArg(
                                                                                        WorldAtmosphereConfig.MIN_ASTRO_SEASON_DEG, WorldAtmosphereConfig.MAX_ASTRO_SEASON_DEG))
                                                                                .executes(ctx -> executeGlobalAstro(ctx.getSource(),
                                                                                        BoolArgumentType.getBool(ctx, "enabled"),
                                                                                        FloatArgumentType.getFloat(ctx, "latitude"),
                                                                                        FloatArgumentType.getFloat(ctx, "bortle"),
                                                                                        FloatArgumentType.getFloat(ctx, "starBrightness"),
                                                                                        FloatArgumentType.getFloat(ctx, "milkyWay"),
                                                                                        FloatArgumentType.getFloat(ctx, "dsoBrightness"),
                                                                                        FloatArgumentType.getFloat(ctx, "seasonDeg")))))))))))
                .then(Commands.literal("clear")
                        .executes(ctx -> executeGlobalClear(ctx.getSource())))
                .then(Commands.literal("info")
                        .executes(ctx -> executeGlobalInfo(ctx.getSource())));
    }

    private static LiteralArgumentBuilder<CommandSourceStack> buildClear() {
        return Commands.literal("clear")
                .then(Commands.argument("targets", EntityArgument.players())
                        .executes(ctx -> executeClear(ctx.getSource(),
                                EntityArgument.getPlayers(ctx, "targets"), DEFAULT_FADE_OUT))
                        .then(Commands.argument("fadeOutTicks", IntegerArgumentType.integer(0, VisualFieldConfig.MAX_FADE_TICKS))
                                .executes(ctx -> executeClear(ctx.getSource(),
                                        EntityArgument.getPlayers(ctx, "targets"),
                                        IntegerArgumentType.getInteger(ctx, "fadeOutTicks")))));
    }

    // ------------------------------------------------------------------
    // Execution
    // ------------------------------------------------------------------

    private static int executeApply(final CommandSourceStack source,
                                    final Collection<ServerPlayer> targets,
                                    final String presetId,
                                    final int durationTicks,
                                    final int fadeIn,
                                    final int fadeOut) {
        final WorldAtmosphereConfig preset = BuiltInAtmospheres.get(presetId);
        if (preset == null) {
            source.sendFailure(Component.translatable("command.frontmine.env.preset_not_found", presetId));
            return 0;
        }
        int count = 0;
        for (final ServerPlayer p : targets) {
            PostFxServerEngine.applyAtmosphere(p, preset, durationTicks, fadeIn, fadeOut);
            count++;
        }
        final int finalCount = count;
        source.sendSuccess(() -> Component.translatable("command.frontmine.env.applied", presetId, finalCount), true);
        return count;
    }

    private static int executeSkybox(final CommandSourceStack source,
                                     final Collection<ServerPlayer> targets,
                                     final String skyboxId,
                                     final float opacity,
                                     final float rotSpeed,
                                     final int durationTicks,
                                     final int fadeIn) {
        final String sanitized = WorldAtmosphereConfig.sanitizeAssetRef(skyboxId);
        if (sanitized.isEmpty()) {
            source.sendFailure(Component.translatable("command.frontmine.postfx.invalid_id", skyboxId));
            return 0;
        }
        final String cleanId = resolveSkyboxId(sanitized);
        int count = 0;
        for (final ServerPlayer p : targets) {
            final WorldAtmosphereConfig prev = PostFxServerEngine.getPlayerAtmosphere(p.getUUID());
            final WorldAtmosphereConfig base = prev != null ? prev : WorldAtmosphereConfig.NONE;
            final WorldAtmosphereConfig next = base.toBuilder()
                    .skyboxId(cleanId)
                    .skyboxOpacity(opacity)
                    .skyboxRotationSpeed(rotSpeed)
                    .build();
            PostFxServerEngine.applyAtmosphere(p, next, durationTicks, fadeIn, DEFAULT_FADE_OUT);
            count++;
        }
        final int finalCount = count;
        source.sendSuccess(() -> Component.translatable("command.frontmine.env.skybox_set", cleanId, finalCount), true);
        return count;
    }

    private static int executeFog(final CommandSourceStack source,
                                  final Collection<ServerPlayer> targets,
                                  final String hexColor,
                                  final float near,
                                  final float far,
                                  final float density,
                                  final String shapeName,
                                  final int durationTicks,
                                  final int fadeIn) {
        final String cleanHex = hexColor.startsWith("#") ? hexColor.substring(1) : hexColor;
        final int rgb = PostFxClipboard.parseHex(cleanHex, -1);
        if (rgb < 0) {
            source.sendFailure(Component.translatable("command.frontmine.postfx.invalid_color", hexColor));
            return 0;
        }
        final int shape;
        if ("sphere".equalsIgnoreCase(shapeName)) {
            shape = WorldAtmosphereConfig.FOG_SHAPE_SPHERE;
        } else if ("cylinder".equalsIgnoreCase(shapeName)) {
            shape = WorldAtmosphereConfig.FOG_SHAPE_CYLINDER;
        } else {
            source.sendFailure(Component.translatable("command.frontmine.env.invalid_shape", shapeName));
            return 0;
        }
        int count = 0;
        for (final ServerPlayer p : targets) {
            final WorldAtmosphereConfig prev = PostFxServerEngine.getPlayerAtmosphere(p.getUUID());
            final WorldAtmosphereConfig base = prev != null ? prev : WorldAtmosphereConfig.NONE;
            final WorldAtmosphereConfig next = base.toBuilder()
                    .fogEnabled(true)
                    .fogColor(rgb)
                    .fogNear(near)
                    .fogFar(far)
                    .fogDensity(density)
                    .fogShape(shape)
                    .build();
            PostFxServerEngine.applyAtmosphere(p, next, durationTicks, fadeIn, DEFAULT_FADE_OUT);
            count++;
        }
        final int finalCount = count;
        source.sendSuccess(() -> Component.translatable("command.frontmine.env.fog_set", finalCount), true);
        return count;
    }

    private static int executeVolume(final CommandSourceStack source,
                                     final Collection<ServerPlayer> targets,
                                     final float density,
                                     final float shafts,
                                     final float dust,
                                     final float scatter,
                                     final String hexColor,
                                     final float heightFalloff,
                                     final int durationTicks,
                                     final int fadeIn) {
        final String cleanHex = hexColor.startsWith("#") ? hexColor.substring(1) : hexColor;
        final int rgb = PostFxClipboard.parseHex(cleanHex, -1);
        if (rgb < 0) {
            source.sendFailure(Component.translatable("command.frontmine.postfx.invalid_color", hexColor));
            return 0;
        }
        final boolean volOn = density > 0.002f || shafts > 0.002f || dust > 0.002f || scatter > 0.002f;
        int count = 0;
        for (final ServerPlayer p : targets) {
            final WorldAtmosphereConfig prev = PostFxServerEngine.getPlayerAtmosphere(p.getUUID());
            final WorldAtmosphereConfig base = prev != null ? prev : WorldAtmosphereConfig.NONE;
            final WorldAtmosphereConfig next = base.toBuilder()
                    .volEnabled(volOn)
                    .volColor(rgb)
                    .volDensity(density)
                    .volHeightFalloff(heightFalloff)
                    .volShaftStrength(shafts)
                    .volDustStrength(dust)
                    .volLightScatter(scatter)
                    .build();
            PostFxServerEngine.applyAtmosphere(p, next, durationTicks, fadeIn, DEFAULT_FADE_OUT);
            count++;
        }
        final int finalCount = count;
        source.sendSuccess(() -> Component.translatable("command.frontmine.env.volume_set", finalCount), true);
        return count;
    }

    private static int executeParticles(final CommandSourceStack source,
                                        final Collection<ServerPlayer> targets,
                                        final ResourceLocation particleLoc,
                                        final int pCount,
                                        final float radius,
                                        final float vx,
                                        final float vy,
                                        final float vz,
                                        final int durationTicks) {
        final ParticleType<?> type = ForgeRegistries.PARTICLE_TYPES.getValue(particleLoc);
        if (!(type instanceof SimpleParticleType)) {
            source.sendFailure(Component.translatable("command.frontmine.env.invalid_particle", particleLoc.toString()));
            return 0;
        }
        final String particleId = particleLoc.toString();
        int count = 0;
        for (final ServerPlayer p : targets) {
            final WorldAtmosphereConfig prev = PostFxServerEngine.getPlayerAtmosphere(p.getUUID());
            final WorldAtmosphereConfig base = prev != null ? prev : WorldAtmosphereConfig.NONE;
            final WorldAtmosphereConfig next = base.toBuilder()
                    .particlesEnabled(true)
                    .particleId(particleId)
                    .particleCount(pCount)
                    .particleRadius(radius)
                    .particleVelocity(vx, vy, vz)
                    .build();
            PostFxServerEngine.applyAtmosphere(p, next, durationTicks, DEFAULT_FADE_IN, DEFAULT_FADE_OUT);
            count++;
        }
        final int finalCount = count;
        source.sendSuccess(() -> Component.translatable("command.frontmine.env.particles_set", particleId, finalCount), true);
        return count;
    }

    private static int executeAstro(final CommandSourceStack source,
                                    final Collection<ServerPlayer> targets,
                                    final boolean enabled,
                                    final float latitude,
                                    final float bortle,
                                    final float starBrightness,
                                    final float milkyWay,
                                    final float dsoBrightness,
                                    final float seasonDeg,
                                    final int durationTicks) {
        int count = 0;
        for (final ServerPlayer p : targets) {
            final WorldAtmosphereConfig prev = PostFxServerEngine.getPlayerAtmosphere(p.getUUID());
            final WorldAtmosphereConfig base = prev != null ? prev : WorldAtmosphereConfig.NONE;
            final WorldAtmosphereConfig next = base.toBuilder()
                    .astroEnabled(enabled)
                    .astroLatitude(latitude)
                    .astroBortle(bortle)
                    .astroStarBrightness(starBrightness)
                    .astroMilkyWay(milkyWay)
                    .astroDsoBrightness(dsoBrightness)
                    .astroSeasonDeg(seasonDeg)
                    .build();
            PostFxServerEngine.applyAtmosphere(p, next, durationTicks, DEFAULT_FADE_IN, DEFAULT_FADE_OUT);
            count++;
        }
        final int finalCount = count;
        final String state = enabled ? "ON" : "OFF";
        source.sendSuccess(() -> Component.translatable("command.frontmine.env.astro_set", state, finalCount), true);
        return count;
    }

    /**
     * OP2 ephemeris diagnostic. MC time mapping: 24000 ticks = 1 MC day (93000 = day 3.875, night
     * of day 3). Prints dayTime / day index / time-of-day, the VANILLA 8-day phase + elongation
     * (True Darkness night brightness follows this phase), the optional 29.53-day synodic age,
     * the active cycle (global config), moon & sun altitudes and illuminated fraction — lets
     * players verify daytime quarter moons and True Darkness consistency.
     */
    private static int executeAstroInfo(final CommandSourceStack source) {
        final ServerLevel level = source.getLevel();
        final long dayTime = level.getDayTime();
        // H-2 (v0.1.45 audit): use the SAME offset convention as the renderer (getTimeOfDay: 0=noon),
        // not raw dayTime%24000 (0=06:00), so altitude readouts agree with the sky.
        final float timeOfDay = level.getTimeOfDay(0.0f);
        final double dayCount = AstroEphemeris.dayCount(dayTime, 0.0f);
        final int vanillaPhase = level.getMoonPhase() & 7;
        final float vanillaElong = AstroEphemeris.vanillaPhaseElongation(vanillaPhase);
        final double synodicAgeDays = AstroEphemeris.synodicAge(dayCount) * AstroEphemeris.SYNODIC_MONTH_DAYS;
        final float synodicElong = AstroEphemeris.elongationDeg(dayCount);
        final boolean synodicMode = GlobalAtmosphereSavedData.getConfig(level).astroMoonSynodic();
        final float activeElong = synodicMode ? synodicElong : vanillaElong;
        final float moonRot = AstroEphemeris.moonRotationDeg(timeOfDay, activeElong);
        final float moonAlt = (float) Math.toDegrees(Math.asin(Mth.clamp(AstroEphemeris.moonSinAlt(moonRot), -1.0f, 1.0f)));
        final float sunAlt = (float) Math.toDegrees(Math.asin(Mth.clamp(AstroEphemeris.sunSinAlt(timeOfDay), -1.0f, 1.0f)));
        final float litPct = AstroEphemeris.illuminatedFraction(activeElong) * 100.0f;
        source.sendSuccess(() -> Component.translatable("command.frontmine.env.astro.info",
                Long.toString(dayTime),
                String.format(Locale.ROOT, "%.3f", dayCount),
                String.format(Locale.ROOT, "%.3f", timeOfDay),
                Component.translatable(AstroEphemeris.phaseNameKey(vanillaElong)),
                String.format(Locale.ROOT, "%.0f", vanillaElong),
                String.format(Locale.ROOT, "%.2f", synodicAgeDays),
                String.format(Locale.ROOT, "%.0f", synodicElong),
                synodicMode ? "synodic" : "vanilla",
                String.format(Locale.ROOT, "%.1f", moonAlt),
                String.format(Locale.ROOT, "%.1f", sunAlt),
                String.format(Locale.ROOT, "%.0f", litPct)), false);
        return 1;
    }

    @Nullable
    private static WorldAtmosphereConfig.Builder applyAstroTune(
            final WorldAtmosphereConfig.Builder builder, final String key, final float value) {
        return switch (key) {
            case "moon_day_visibility" -> builder.astroMoonDayVisibility(value);
            case "moon_glare_fade" -> builder.astroMoonGlareFadeDeg(value);
            case "halo" -> builder.astroHaloEnabled(value >= 0.5f);
            case "libration" -> builder.astroLibration(value >= 0.5f);
            case "moon_synodic" -> builder.astroMoonSynodic(value >= 0.5f);
            default -> null;
        };
    }

    private static int executeAstroTune(final CommandSourceStack source,
                                        final Collection<ServerPlayer> targets,
                                        final String key,
                                        final float value) {
        if (!ASTRO_TUNE_KEYS.contains(key)) {
            source.sendFailure(Component.translatable("command.frontmine.env.astro.tune_unknown", key));
            return 0;
        }
        int count = 0;
        for (final ServerPlayer p : targets) {
            final WorldAtmosphereConfig prev = PostFxServerEngine.getPlayerAtmosphere(p.getUUID());
            final WorldAtmosphereConfig base = prev != null ? prev : WorldAtmosphereConfig.NONE;
            final WorldAtmosphereConfig.Builder tuned = applyAstroTune(base.toBuilder(), key, value);
            if (tuned == null) {
                continue;
            }
            PostFxServerEngine.applyAtmosphere(p, tuned.build(), DEFAULT_DURATION, DEFAULT_FADE_IN, DEFAULT_FADE_OUT);
            count++;
        }
        final int finalCount = count;
        final String valueStr = String.format(Locale.ROOT, "%.2f", value);
        source.sendSuccess(() -> Component.translatable("command.frontmine.env.astro.tuned", key, valueStr, finalCount), true);
        return count;
    }

    /**
     * {@code /fm env astro reset global} (alias {@code /fm env global astro reset}) — removes the
     * persisted dimension-global atmosphere entirely, INCLUDING the explicit suppression flag and
     * any legacy persisted values (e.g. the old micro-dot astroSunScale). With nothing persisted,
     * the built-in defaults apply again: the client default-on astro sky
     * ({@code WorldAtmosphereConfig.builder().astroEnabled(true)} — sun scale 3.8× (~2.0°), vanilla 8-day
     * moon, etc.). No sun-scale migration is needed after a reset because no old value survives.
     * OP2 is enforced by the {@code env} root; all dimension players are re-synced.
     */
    private static int executeAstroResetGlobal(final CommandSourceStack source) {
        final ServerLevel level = source.getLevel();
        final String dimId = level.dimension().location().toString();
        final boolean cleared = GlobalAtmosphereSavedData.clear(level);
        syncDimensionPlayers(level);
        if (cleared) {
            source.sendSuccess(() -> Component.translatable("command.frontmine.env.astro.reset.global", dimId), true);
            return 1;
        }
        source.sendSuccess(() -> Component.translatable("command.frontmine.env.astro.reset.global_already", dimId), false);
        return 0;
    }

    /**
     * {@code /fm env astro reset <targets>} — removes the targeted per-player atmosphere overrides
     * (session-scoped, never persisted) so the normal priority chain applies again: Visual Field
     * zone &gt; dimension global &gt; client default-on astro sky at built-in defaults. Players
     * without an override already see defaults and are left untouched.
     */
    private static int executeAstroResetTargets(final CommandSourceStack source,
                                                final Collection<ServerPlayer> targets) {
        int count = 0;
        for (final ServerPlayer p : targets) {
            if (PostFxServerEngine.clearAtmosphere(p, DEFAULT_FADE_OUT)) {
                count++;
            }
        }
        final int finalCount = count;
        if (count > 0) {
            source.sendSuccess(() -> Component.translatable("command.frontmine.env.astro.reset.targets", finalCount), true);
        } else {
            source.sendSuccess(() -> Component.translatable("command.frontmine.env.astro.reset.targets_none"), false);
        }
        return count;
    }

    /**
     * {@code /fm env astro reset all} — both of the above for the source dimension: clears the
     * persisted global atmosphere (explicit flag included) AND removes every online player's
     * targeted atmosphere override, then re-syncs the whole dimension.
     */
    private static int executeAstroResetAll(final CommandSourceStack source) {
        final ServerLevel level = source.getLevel();
        final String dimId = level.dimension().location().toString();
        final boolean globalCleared = GlobalAtmosphereSavedData.clear(level);
        int count = 0;
        for (final ServerPlayer p : level.players()) {
            if (PostFxServerEngine.clearAtmosphere(p, DEFAULT_FADE_OUT)) {
                count++;
            }
        }
        syncDimensionPlayers(level);
        final int finalCount = count;
        final String globalState = globalCleared ? "cleared" : "unchanged";
        source.sendSuccess(() -> Component.translatable("command.frontmine.env.astro.reset.all",
                dimId, globalState, finalCount), true);
        return finalCount + (globalCleared ? 1 : 0);
    }

    private static int executeGlobalAstroTune(final CommandSourceStack source, final String key, final float value) {
        if (!ASTRO_TUNE_KEYS.contains(key)) {
            source.sendFailure(Component.translatable("command.frontmine.env.astro.tune_unknown", key));
            return 0;
        }
        final ServerLevel level = source.getLevel();
        final WorldAtmosphereConfig base = GlobalAtmosphereSavedData.getConfig(level);
        final WorldAtmosphereConfig.Builder tuned = applyAstroTune(base.toBuilder(), key, value);
        if (tuned == null) {
            return 0;
        }
        GlobalAtmosphereSavedData.setConfig(level, tuned.build(), "");
        syncDimensionPlayers(level);
        final String dimId = level.dimension().location().toString();
        final String valueStr = String.format(Locale.ROOT, "%.2f", value);
        source.sendSuccess(() -> Component.translatable("command.frontmine.env.global.astro.tuned", key, valueStr, dimId), true);
        return 1;
    }

    private static int executeGlobalPreset(final CommandSourceStack source, final String presetId) {
        final WorldAtmosphereConfig preset = BuiltInAtmospheres.get(presetId);
        if (preset == null) {
            source.sendFailure(Component.translatable("command.frontmine.env.preset_not_found", presetId));
            return 0;
        }
        final ServerLevel level = source.getLevel();
        GlobalAtmosphereSavedData.setConfig(level, preset, presetId);
        syncDimensionPlayers(level);
        final String dimId = level.dimension().location().toString();
        source.sendSuccess(() -> Component.translatable("command.frontmine.env.global.preset_set", presetId, dimId), true);
        return 1;
    }

    private static int executeGlobalAstro(final CommandSourceStack source,
                                          final boolean enabled,
                                          final float latitude,
                                          final float bortle,
                                          final float starBrightness,
                                          final float milkyWay,
                                          final float dsoBrightness,
                                          final float seasonDeg) {
        final ServerLevel level = source.getLevel();
        final WorldAtmosphereConfig base = GlobalAtmosphereSavedData.getConfig(level);
        final WorldAtmosphereConfig next = base.toBuilder()
                .astroEnabled(enabled)
                .astroLatitude(latitude)
                .astroBortle(bortle)
                .astroStarBrightness(starBrightness)
                .astroMilkyWay(milkyWay)
                .astroDsoBrightness(dsoBrightness)
                .astroSeasonDeg(seasonDeg)
                .build();
        GlobalAtmosphereSavedData.setConfig(level, next, "");
        syncDimensionPlayers(level);
        final String state = enabled ? "ON" : "OFF";
        final String dimId = level.dimension().location().toString();
        source.sendSuccess(() -> Component.translatable("command.frontmine.env.global.astro_set", state, dimId), true);
        return 1;
    }

    private static int executeGlobalClear(final CommandSourceStack source) {
        final ServerLevel level = source.getLevel();
        final String dimId = level.dimension().location().toString();
        final boolean cleared = GlobalAtmosphereSavedData.clear(level);
        syncDimensionPlayers(level);
        if (cleared) {
            source.sendSuccess(() -> Component.translatable("command.frontmine.env.global.cleared", dimId), true);
            return 1;
        }
        source.sendSuccess(() -> Component.translatable("command.frontmine.env.global.already_clear", dimId), false);
        return 0;
    }

    private static int executeGlobalInfo(final CommandSourceStack source) {
        final ServerLevel level = source.getLevel();
        final String dimId = level.dimension().location().toString();
        final GlobalAtmosphereSavedData data = GlobalAtmosphereSavedData.get(level);
        if (!data.isActive()) {
            if (data.isExplicit()) {
                source.sendSuccess(() -> Component.translatable("command.frontmine.env.global.info_disabled", dimId), false);
                return 1;
            }
            source.sendSuccess(() -> Component.translatable("command.frontmine.env.global.info_none", dimId), false);
            return 0;
        }
        final WorldAtmosphereConfig cfg = data.config();
        final List<String> parts = new ArrayList<>();
        if (!data.presetId().isEmpty()) {
            parts.add("preset=" + data.presetId());
        }
        if (cfg.astroEnabled()) {
            parts.add(String.format(Locale.ROOT,
                    "astro(lat=%.1f°, bortle=%.1f, stars=%.2f, mw=%.2f, dso=%.2f, season=%.0f°, dayMoon=%.2f, glare=%.0f°, halo=%s, lib=%s, synodic=%s)",
                    cfg.astroLatitude(), cfg.astroBortle(), cfg.astroStarBrightness(),
                    cfg.astroMilkyWay(), cfg.astroDsoBrightness(), cfg.astroSeasonDeg(),
                    cfg.astroMoonDayVisibility(), cfg.astroMoonGlareFadeDeg(),
                    cfg.astroHaloEnabled() ? "on" : "off", cfg.astroLibration() ? "on" : "off",
                    cfg.astroMoonSynodic() ? "on" : "off"));
        }
        if (cfg.fogEnabled()) {
            parts.add(String.format(Locale.ROOT, "fog(#%06X, %.0f..%.0f)", cfg.fogColor(), cfg.fogNear(), cfg.fogFar()));
        }
        if (!cfg.skyboxId().isEmpty()) {
            parts.add("skybox=" + cfg.skyboxId());
        }
        if (cfg.skyTintEnabled()) {
            parts.add(String.format(Locale.ROOT, "skyTint(#%06X/#%06X)", cfg.skyZenithColor(), cfg.skyHorizonColor()));
        }
        if (cfg.isVolumetricActive()) {
            parts.add(String.format(Locale.ROOT, "vol(dens=%.2f, shafts=%.2f)", cfg.volDensity(), cfg.volShaftStrength()));
        }
        if (cfg.particlesEnabled()) {
            parts.add("particles=" + cfg.particleId());
        }
        final String summary = String.join(", ", parts);
        source.sendSuccess(() -> Component.translatable("command.frontmine.env.global.info", dimId, summary), false);
        return 1;
    }

    private static void syncDimensionPlayers(final ServerLevel level) {
        for (final ServerPlayer sp : level.players()) {
            PostFxServerEngine.syncPlayerNow(sp);
        }
    }

    private static int executeClear(final CommandSourceStack source,
                                    final Collection<ServerPlayer> targets,
                                    final int fadeOut) {
        int cleared = 0;
        for (final ServerPlayer p : targets) {
            if (PostFxServerEngine.clearAtmosphere(p, fadeOut)) {
                cleared++;
            }
        }
        final int finalCleared = cleared;
        source.sendSuccess(() -> Component.translatable("command.frontmine.env.cleared", finalCleared), true);
        return cleared;
    }

    private static int executeList(final CommandSourceStack source) {
        final List<String> customSkyboxes = new ArrayList<>();
        for (final PostFxAssetCatalog.AssetEntry e : PostFxDeliveryManager.getCatalog().entries()) {
            if (e.kind() == PostFxAssetCatalog.AssetKind.SKYBOX) {
                customSkyboxes.add(e.id());
            }
        }
        source.sendSuccess(() -> Component.translatable("command.frontmine.env.list",
                String.join(", ", BuiltInAtmospheres.allIds()),
                String.join(", ", WorldAtmosphereConfig.BUILTIN_SKYBOX_IDS),
                customSkyboxes.isEmpty() ? "(none)" : String.join(", ", customSkyboxes)), false);
        return 1;
    }
}
