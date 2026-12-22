package com.physmod.lights.command;

import com.mojang.brigadier.arguments.BoolArgumentType;
import com.mojang.brigadier.arguments.FloatArgumentType;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.suggestion.SuggestionProvider;
import com.physmod.lights.data.LightSavedData;
import com.physmod.lights.model.LightAnchorType;
import com.physmod.lights.model.LightAnimation;
import com.physmod.lights.model.LightColors;
import com.physmod.lights.model.LightData;
import com.physmod.lights.model.LightKeyframe;
import com.physmod.lights.model.LightPasteParser;
import com.physmod.lights.model.LightShape;
import com.physmod.lights.network.C2STeleportToLightPacket;
import com.physmod.lights.network.C2SToggleOwnFlashlightPacket;
import com.physmod.lights.network.LightNetwork;
import com.physmod.lights.network.S2CLightMovePacket;
import com.physmod.lights.network.S2CLightRemovePacket;
import com.physmod.lights.network.S2CLightUpsertPacket;
import com.physmod.lights.network.S2COpenLightEditorPacket;
import com.physmod.physics.VsBridge;
import com.physmod.registry.ModItems;
import com.physmod.util.EditorPermissions;
import net.minecraft.ChatFormatting;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.SharedSuggestionProvider;
import net.minecraft.commands.arguments.EntityArgument;
import net.minecraft.commands.arguments.coordinates.Vec3Argument;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.HoverEvent;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;
import org.joml.Matrix4dc;
import org.joml.Quaterniondc;
import org.joml.Vector3d;
import org.valkyrienskies.core.api.ships.LoadedServerShip;
import org.valkyrienskies.core.api.ships.LoadedShip;
import org.valkyrienskies.core.api.ships.Ship;
import org.valkyrienskies.mod.common.VSGameUtilsKt;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Full command-block &amp; server automation subtree {@code /frontmine light ...} ({@code /fm light ...}).
 *
 * <p>Permitted for OP level 2 (console, command blocks, admins). Opening the interactive client
 * editor via {@code /fm light editor} additionally requires Creative mode
 * ({@link EditorPermissions#canOpenEditorFromCommand}).
 */
public final class LightCommands {

    private static final double PLACE_REACH = 16.0;
    private static final double SURFACE_OFFSET = 0.15;

    private static final SuggestionProvider<CommandSourceStack> SHAPE_SUGGESTIONS = (ctx, builder) -> {
        final List<String> names = new ArrayList<>();
        for (final LightShape s : LightShape.values()) {
            names.add(s.serializedName());
        }
        return SharedSuggestionProvider.suggest(names, builder);
    };

    private static final SuggestionProvider<CommandSourceStack> COLOR_SUGGESTIONS = (ctx, builder) -> {
        final List<String> names = new ArrayList<>(LightColors.namedColors());
        names.add("party");
        return SharedSuggestionProvider.suggest(names, builder);
    };

    private static final SuggestionProvider<CommandSourceStack> COLOR2_SUGGESTIONS = (ctx, builder) -> {
        final List<String> names = new ArrayList<>(LightColors.namedColors());
        names.add("party");
        names.add("none");
        return SharedSuggestionProvider.suggest(names, builder);
    };

    private static final SuggestionProvider<CommandSourceStack> ANIM_SUGGESTIONS = (ctx, builder) ->
            SharedSuggestionProvider.suggest(LightAnimation.allNames(), builder);

    private static final SuggestionProvider<CommandSourceStack> ANCHOR_SUGGESTIONS = (ctx, builder) ->
            SharedSuggestionProvider.suggest(List.of("static", "vs_ship", "follow", "flashlight"), builder);

    private static final SuggestionProvider<CommandSourceStack> EASING_SUGGESTIONS = (ctx, builder) ->
            SharedSuggestionProvider.suggest(List.of("smooth", "linear", "ease_in", "ease_out", "bounce", "step"), builder);

    private static final SuggestionProvider<CommandSourceStack> ID_SUGGESTIONS = (ctx, builder) -> {
        final LightSavedData data = LightSavedData.get(ctx.getSource().getLevel());
        final List<String> ids = new ArrayList<>();
        for (final LightData l : data.all()) {
            ids.add(l.id());
        }
        return SharedSuggestionProvider.suggest(ids, builder);
    };

    private static final SuggestionProvider<CommandSourceStack> PROP_SUGGESTIONS = (ctx, builder) ->
            SharedSuggestionProvider.suggest(List.of(
                    "radius", "distance", "blur", "intensity", "atmosphere", "luminosity",
                    "angle", "yaw", "pitch", "roll", "color", "color2", "shape",
                    "seethrough", "group", "vanillagrid", "unloadwithchunk", "distant", "ignorefog",
                    "cameradelay", "visiblefp", "playertoggleable",
                    "fadein", "fadeout", "target", "offsetx", "offsety", "offsetz",
                    "pivotx", "pivoty", "pivotz", "enabled",
                    "anim", "animspeed", "animamount"
            ), builder);

    private LightCommands() {
    }

    public static LiteralArgumentBuilder<CommandSourceStack> build() {
        return Commands.literal("light")
                .then(Commands.literal("set")
                        .then(Commands.argument("id", StringArgumentType.word())
                                .then(Commands.argument("pos", Vec3Argument.vec3())
                                        .then(Commands.argument("shape", StringArgumentType.word()).suggests(SHAPE_SUGGESTIONS)
                                                .then(setPosChain())))
                                .then(Commands.argument("shape", StringArgumentType.word()).suggests(SHAPE_SUGGESTIONS)
                                        .then(setAimedChain()))))
                .then(Commands.literal("follow")
                        .then(Commands.argument("id", StringArgumentType.word())
                                .then(Commands.argument("target", StringArgumentType.string())
                                        .then(Commands.argument("shape", StringArgumentType.word()).suggests(SHAPE_SUGGESTIONS)
                                                .then(followChain())))))
                .then(Commands.literal("flashlight")
                        .then(Commands.literal("give")
                                .then(flashlightGiveChain()))
                        .then(Commands.literal("remove")
                                .then(Commands.argument("targets", EntityArgument.players())
                                        .executes(ctx -> executeFlashlightRemove(ctx.getSource(),
                                                EntityArgument.getPlayers(ctx, "targets")))))
                        .then(Commands.literal("on")
                                .then(Commands.argument("targets", EntityArgument.players())
                                        .executes(ctx -> executeFlashlightSetState(ctx.getSource(),
                                                EntityArgument.getPlayers(ctx, "targets"), Boolean.TRUE))))
                        .then(Commands.literal("off")
                                .executes(ctx -> executeFlashlightOff(ctx.getSource()))
                                .then(Commands.argument("targets", EntityArgument.players())
                                        .executes(ctx -> executeFlashlightSetState(ctx.getSource(),
                                                EntityArgument.getPlayers(ctx, "targets"), Boolean.FALSE))))
                        .then(Commands.literal("toggle")
                                .then(Commands.argument("targets", EntityArgument.players())
                                        .executes(ctx -> executeFlashlightSetState(ctx.getSource(),
                                                EntityArgument.getPlayers(ctx, "targets"), null))))
                        .then(Commands.argument("id", StringArgumentType.word())
                                .then(flashlightChain())))
                .then(Commands.literal("enable")
                        .then(Commands.argument("id", StringArgumentType.word()).suggests(ID_SUGGESTIONS)
                                .executes(ctx -> executeSetEnabled(ctx.getSource(), StringArgumentType.getString(ctx, "id"), true))))
                .then(Commands.literal("disable")
                        .then(Commands.argument("id", StringArgumentType.word()).suggests(ID_SUGGESTIONS)
                                .executes(ctx -> executeSetEnabled(ctx.getSource(), StringArgumentType.getString(ctx, "id"), false))))
                .then(Commands.literal("toggle")
                        .then(Commands.argument("id", StringArgumentType.word()).suggests(ID_SUGGESTIONS)
                                .executes(ctx -> executeToggleEnabled(ctx.getSource(), StringArgumentType.getString(ctx, "id")))))
                .then(Commands.literal("tp")
                        .then(Commands.argument("id", StringArgumentType.word()).suggests(ID_SUGGESTIONS)
                                .executes(ctx -> executeTeleport(ctx.getSource(), StringArgumentType.getString(ctx, "id")))))
                .then(Commands.literal("move")
                        .then(Commands.argument("id", StringArgumentType.word()).suggests(ID_SUGGESTIONS)
                                .then(Commands.argument("pos", Vec3Argument.vec3())
                                        .executes(ctx -> executeMove(ctx.getSource(),
                                                StringArgumentType.getString(ctx, "id"),
                                                Vec3Argument.getVec3(ctx, "pos"), null, 0))
                                        .then(Commands.argument("easing", StringArgumentType.word()).suggests(EASING_SUGGESTIONS)
                                                .then(Commands.argument("ticks", IntegerArgumentType.integer(1, 2400))
                                                        .executes(ctx -> executeMove(ctx.getSource(),
                                                                StringArgumentType.getString(ctx, "id"),
                                                                Vec3Argument.getVec3(ctx, "pos"),
                                                                StringArgumentType.getString(ctx, "easing"),
                                                                IntegerArgumentType.getInteger(ctx, "ticks"))))))))
                .then(Commands.literal("rotate")
                        .then(Commands.argument("id", StringArgumentType.word()).suggests(ID_SUGGESTIONS)
                                .then(Commands.argument("yaw", FloatArgumentType.floatArg(-360.0f, 360.0f))
                                        .then(Commands.argument("pitch", FloatArgumentType.floatArg(-180.0f, 180.0f))
                                                .executes(ctx -> executeRotate(ctx.getSource(),
                                                        StringArgumentType.getString(ctx, "id"),
                                                        FloatArgumentType.getFloat(ctx, "yaw"),
                                                        FloatArgumentType.getFloat(ctx, "pitch"), null))
                                                .then(Commands.argument("roll", FloatArgumentType.floatArg(-360.0f, 360.0f))
                                                        .executes(ctx -> executeRotate(ctx.getSource(),
                                                                StringArgumentType.getString(ctx, "id"),
                                                                FloatArgumentType.getFloat(ctx, "yaw"),
                                                                FloatArgumentType.getFloat(ctx, "pitch"),
                                                                FloatArgumentType.getFloat(ctx, "roll"))))))))
                .then(Commands.literal("rename")
                        .then(Commands.argument("id", StringArgumentType.word()).suggests(ID_SUGGESTIONS)
                                .then(Commands.argument("newId", StringArgumentType.word())
                                        .executes(ctx -> executeRename(ctx.getSource(),
                                                StringArgumentType.getString(ctx, "id"),
                                                StringArgumentType.getString(ctx, "newId"))))))
                .then(Commands.literal("anchor")
                        .then(Commands.argument("id", StringArgumentType.word()).suggests(ID_SUGGESTIONS)
                                .then(Commands.argument("type", StringArgumentType.word()).suggests(ANCHOR_SUGGESTIONS)
                                        .executes(ctx -> executeAnchor(ctx.getSource(),
                                                StringArgumentType.getString(ctx, "id"),
                                                StringArgumentType.getString(ctx, "type"), null))
                                        .then(Commands.argument("target", StringArgumentType.string())
                                                .executes(ctx -> executeAnchor(ctx.getSource(),
                                                        StringArgumentType.getString(ctx, "id"),
                                                        StringArgumentType.getString(ctx, "type"),
                                                        StringArgumentType.getString(ctx, "target")))))))
                .then(Commands.literal("prop")
                        .then(Commands.argument("id", StringArgumentType.word()).suggests(ID_SUGGESTIONS)
                                .then(Commands.argument("property", StringArgumentType.word()).suggests(PROP_SUGGESTIONS)
                                        .then(Commands.argument("value", StringArgumentType.string())
                                                .executes(ctx -> executeProp(ctx.getSource(),
                                                        StringArgumentType.getString(ctx, "id"),
                                                        StringArgumentType.getString(ctx, "property"),
                                                        StringArgumentType.getString(ctx, "value")))))))
                .then(Commands.literal("stretch")
                        .then(Commands.argument("id", StringArgumentType.word()).suggests(ID_SUGGESTIONS)
                                .then(Commands.argument("sx", FloatArgumentType.floatArg(-64.0f, 64.0f))
                                        .then(Commands.argument("sy", FloatArgumentType.floatArg(-64.0f, 64.0f))
                                                .then(Commands.argument("sz", FloatArgumentType.floatArg(-64.0f, 64.0f))
                                                        .executes(ctx -> executeStretch(ctx.getSource(),
                                                                StringArgumentType.getString(ctx, "id"),
                                                                FloatArgumentType.getFloat(ctx, "sx"),
                                                                FloatArgumentType.getFloat(ctx, "sy"),
                                                                FloatArgumentType.getFloat(ctx, "sz"))))))))
                .then(Commands.literal("pivot")
                        .then(Commands.argument("id", StringArgumentType.word()).suggests(ID_SUGGESTIONS)
                                .then(Commands.argument("px", FloatArgumentType.floatArg(-64.0f, 64.0f))
                                        .then(Commands.argument("py", FloatArgumentType.floatArg(-64.0f, 64.0f))
                                                .then(Commands.argument("pz", FloatArgumentType.floatArg(-64.0f, 64.0f))
                                                        .executes(ctx -> executePivot(ctx.getSource(),
                                                                StringArgumentType.getString(ctx, "id"),
                                                                FloatArgumentType.getFloat(ctx, "px"),
                                                                FloatArgumentType.getFloat(ctx, "py"),
                                                                FloatArgumentType.getFloat(ctx, "pz"))))))))
                .then(Commands.literal("angle")
                        .then(Commands.argument("id", StringArgumentType.word()).suggests(ID_SUGGESTIONS)
                                .then(Commands.argument("degrees", FloatArgumentType.floatArg(0.0f, 179.0f))
                                        .executes(ctx -> executeProp(ctx.getSource(),
                                                StringArgumentType.getString(ctx, "id"), "angle",
                                                Float.toString(FloatArgumentType.getFloat(ctx, "degrees")))))))
                .then(Commands.literal("luminosity")
                        .then(Commands.argument("id", StringArgumentType.word()).suggests(ID_SUGGESTIONS)
                                .then(Commands.argument("amount", FloatArgumentType.floatArg(0.0f, 10.0f))
                                        .executes(ctx -> executeProp(ctx.getSource(),
                                                StringArgumentType.getString(ctx, "id"), "luminosity",
                                                Float.toString(FloatArgumentType.getFloat(ctx, "amount")))))))
                .then(Commands.literal("seethrough")
                        .then(Commands.argument("id", StringArgumentType.word()).suggests(ID_SUGGESTIONS)
                                .then(Commands.argument("value", BoolArgumentType.bool())
                                        .executes(ctx -> executeProp(ctx.getSource(),
                                                StringArgumentType.getString(ctx, "id"), "seethrough",
                                                Boolean.toString(BoolArgumentType.getBool(ctx, "value")))))))
                .then(Commands.literal("vanillagrid")
                        .then(Commands.argument("id", StringArgumentType.word()).suggests(ID_SUGGESTIONS)
                                .then(Commands.argument("value", BoolArgumentType.bool())
                                        .executes(ctx -> executeProp(ctx.getSource(),
                                                StringArgumentType.getString(ctx, "id"), "vanillagrid",
                                                Boolean.toString(BoolArgumentType.getBool(ctx, "value")))))))
                .then(Commands.literal("unloadwithchunk")
                        .then(Commands.argument("id", StringArgumentType.word()).suggests(ID_SUGGESTIONS)
                                .then(Commands.argument("value", BoolArgumentType.bool())
                                        .executes(ctx -> executeProp(ctx.getSource(),
                                                StringArgumentType.getString(ctx, "id"), "unloadwithchunk",
                                                Boolean.toString(BoolArgumentType.getBool(ctx, "value")))))))
                .then(Commands.literal("ignorefog")
                        .then(Commands.argument("id", StringArgumentType.word()).suggests(ID_SUGGESTIONS)
                                .then(Commands.argument("value", BoolArgumentType.bool())
                                        .executes(ctx -> executeProp(ctx.getSource(),
                                                StringArgumentType.getString(ctx, "id"), "ignorefog",
                                                Boolean.toString(BoolArgumentType.getBool(ctx, "value")))))))
                .then(Commands.literal("paste")
                        .then(Commands.argument("data", StringArgumentType.greedyString())
                                .executes(ctx -> executePaste(ctx.getSource(), StringArgumentType.getString(ctx, "data")))))
                .then(Commands.literal("group")
                        .then(Commands.argument("group", StringArgumentType.word())
                                .then(Commands.literal("enable")
                                        .executes(ctx -> executeGroupEnabled(ctx.getSource(), StringArgumentType.getString(ctx, "group"), true)))
                                .then(Commands.literal("disable")
                                        .executes(ctx -> executeGroupEnabled(ctx.getSource(), StringArgumentType.getString(ctx, "group"), false)))
                                .then(Commands.literal("remove")
                                        .executes(ctx -> executeRemoveGroup(ctx.getSource(), StringArgumentType.getString(ctx, "group"))))
                                .then(Commands.literal("list")
                                        .executes(ctx -> executeList(ctx.getSource(), StringArgumentType.getString(ctx, "group"))))))
                .then(Commands.literal("attachship")
                        .then(Commands.argument("id", StringArgumentType.word()).suggests(ID_SUGGESTIONS)
                                .executes(ctx -> executeAttachShip(ctx.getSource(), StringArgumentType.getString(ctx, "id")))))
                .then(Commands.literal("detachship")
                        .then(Commands.argument("id", StringArgumentType.word()).suggests(ID_SUGGESTIONS)
                                .executes(ctx -> executeDetachShip(ctx.getSource(), StringArgumentType.getString(ctx, "id")))))
                .then(Commands.literal("remove")
                        .then(Commands.literal("all")
                                .executes(ctx -> executeClear(ctx.getSource())))
                        .then(Commands.argument("id", StringArgumentType.word()).suggests(ID_SUGGESTIONS)
                                .executes(ctx -> executeRemove(ctx.getSource(), StringArgumentType.getString(ctx, "id")))))
                .then(Commands.literal("removegroup")
                        .then(Commands.argument("group", StringArgumentType.word())
                                .executes(ctx -> executeRemoveGroup(ctx.getSource(), StringArgumentType.getString(ctx, "group")))))
                .then(Commands.literal("clear")
                        .executes(ctx -> executeClear(ctx.getSource())))
                .then(Commands.literal("animate")
                        .then(Commands.argument("id", StringArgumentType.word()).suggests(ID_SUGGESTIONS)
                                .then(Commands.literal("color_transition")
                                        .then(Commands.argument("color1", StringArgumentType.string()).suggests(COLOR_SUGGESTIONS)
                                                .then(Commands.argument("ticks1", IntegerArgumentType.integer(1, 2400))
                                                        .then(Commands.argument("color2", StringArgumentType.string()).suggests(COLOR_SUGGESTIONS)
                                                                .then(Commands.argument("ticks2", IntegerArgumentType.integer(1, 2400))
                                                                        .executes(ctx -> executeColorTransition(ctx.getSource(),
                                                                                StringArgumentType.getString(ctx, "id"),
                                                                                StringArgumentType.getString(ctx, "color1"),
                                                                                IntegerArgumentType.getInteger(ctx, "ticks1"),
                                                                                StringArgumentType.getString(ctx, "color2"),
                                                                                IntegerArgumentType.getInteger(ctx, "ticks2"))))))))
                                .then(Commands.literal("size")
                                        .then(Commands.argument("radius", FloatArgumentType.floatArg(0.05f, 128.0f))
                                                .then(Commands.argument("distance", FloatArgumentType.floatArg(0.0f, 64.0f))
                                                        .then(Commands.argument("ticks", IntegerArgumentType.integer(1, 2400))
                                                                .executes(ctx -> executeSizeTransition(ctx.getSource(),
                                                                        StringArgumentType.getString(ctx, "id"),
                                                                        FloatArgumentType.getFloat(ctx, "radius"),
                                                                        FloatArgumentType.getFloat(ctx, "distance"),
                                                                        IntegerArgumentType.getInteger(ctx, "ticks")))))))
                                .then(Commands.argument("preset", StringArgumentType.word()).suggests(ANIM_SUGGESTIONS)
                                        .then(animateChain()))))
                .then(Commands.literal("keyframe")
                        .then(Commands.argument("id", StringArgumentType.word()).suggests(ID_SUGGESTIONS)
                                .then(Commands.literal("add")
                                        .executes(ctx -> executeKeyframeAdd(ctx.getSource(), StringArgumentType.getString(ctx, "id"), LightKeyframe.DEFAULT_DURATION_TICKS, "smooth"))
                                        .then(Commands.argument("ticks", IntegerArgumentType.integer(1, 2400))
                                                .executes(ctx -> executeKeyframeAdd(ctx.getSource(), StringArgumentType.getString(ctx, "id"), IntegerArgumentType.getInteger(ctx, "ticks"), "smooth"))
                                                .then(Commands.argument("easing", StringArgumentType.word()).suggests(EASING_SUGGESTIONS)
                                                        .executes(ctx -> executeKeyframeAdd(ctx.getSource(), StringArgumentType.getString(ctx, "id"), IntegerArgumentType.getInteger(ctx, "ticks"), StringArgumentType.getString(ctx, "easing"))))))
                                .then(Commands.literal("set")
                                        .then(Commands.argument("index", IntegerArgumentType.integer(1, LightKeyframe.MAX_KEYFRAMES))
                                                .executes(ctx -> executeKeyframeSet(ctx.getSource(), StringArgumentType.getString(ctx, "id"), IntegerArgumentType.getInteger(ctx, "index"), null, null))
                                                .then(Commands.argument("ticks", IntegerArgumentType.integer(1, 2400))
                                                        .executes(ctx -> executeKeyframeSet(ctx.getSource(), StringArgumentType.getString(ctx, "id"), IntegerArgumentType.getInteger(ctx, "index"), IntegerArgumentType.getInteger(ctx, "ticks"), null))
                                                        .then(Commands.argument("easing", StringArgumentType.word()).suggests(EASING_SUGGESTIONS)
                                                                .executes(ctx -> executeKeyframeSet(ctx.getSource(), StringArgumentType.getString(ctx, "id"), IntegerArgumentType.getInteger(ctx, "index"), IntegerArgumentType.getInteger(ctx, "ticks"), StringArgumentType.getString(ctx, "easing")))))))
                                .then(Commands.literal("remove")
                                        .then(Commands.argument("index", IntegerArgumentType.integer(1, LightKeyframe.MAX_KEYFRAMES))
                                                .executes(ctx -> executeKeyframeRemove(ctx.getSource(), StringArgumentType.getString(ctx, "id"), IntegerArgumentType.getInteger(ctx, "index")))))
                                .then(Commands.literal("clear")
                                        .executes(ctx -> executeKeyframeClear(ctx.getSource(), StringArgumentType.getString(ctx, "id"))))
                                .then(Commands.literal("mode")
                                        .then(Commands.literal("loop")
                                                .executes(ctx -> executeKeyframeMode(ctx.getSource(), StringArgumentType.getString(ctx, "id"), true)))
                                        .then(Commands.literal("pingpong")
                                                .executes(ctx -> executeKeyframeMode(ctx.getSource(), StringArgumentType.getString(ctx, "id"), false))))
                                .then(Commands.literal("list")
                                        .executes(ctx -> executeKeyframeList(ctx.getSource(), StringArgumentType.getString(ctx, "id"))))))
                .then(Commands.literal("structure_anchor")
                        .then(Commands.literal("bind")
                                .then(Commands.argument("id", StringArgumentType.word()).suggests(ID_SUGGESTIONS)
                                        .executes(ctx -> executeStructureAnchorBind(ctx.getSource(), StringArgumentType.getString(ctx, "id"), null))
                                        .then(Commands.argument("pos", net.minecraft.commands.arguments.coordinates.BlockPosArgument.blockPos())
                                                .executes(ctx -> executeStructureAnchorBind(ctx.getSource(),
                                                        StringArgumentType.getString(ctx, "id"),
                                                        net.minecraft.commands.arguments.coordinates.BlockPosArgument.getLoadedBlockPos(ctx, "pos"))))))
                        .then(Commands.literal("unbind")
                                .then(Commands.argument("id", StringArgumentType.word()).suggests(ID_SUGGESTIONS)
                                        .executes(ctx -> executeStructureAnchorUnbind(ctx.getSource(), StringArgumentType.getString(ctx, "id"))))))
                .then(Commands.literal("editor")
                        .executes(ctx -> executeEditor(ctx.getSource(), ""))
                        .then(Commands.argument("id", StringArgumentType.word()).suggests(ID_SUGGESTIONS)
                                .executes(ctx -> executeEditor(ctx.getSource(), StringArgumentType.getString(ctx, "id")))))
                .then(Commands.literal("editoritem")
                        .executes(ctx -> executeGiveEditorItem(ctx.getSource())))
                .then(Commands.literal("list")
                        .executes(ctx -> executeList(ctx.getSource(), null))
                        .then(Commands.argument("group", StringArgumentType.word())
                                .executes(ctx -> executeList(ctx.getSource(), StringArgumentType.getString(ctx, "group")))));
    }

    // ------------------------------------------------------------------
    // Optional-argument chains (built inside-out; every level shares one
    // command lambda that reads absent arguments as null via opt* helpers)
    // ------------------------------------------------------------------

    @Nullable
    private static Float optF(final com.mojang.brigadier.context.CommandContext<CommandSourceStack> ctx, final String name) {
        try {
            return FloatArgumentType.getFloat(ctx, name);
        } catch (final IllegalArgumentException absent) {
            return null;
        }
    }

    @Nullable
    private static Integer optI(final com.mojang.brigadier.context.CommandContext<CommandSourceStack> ctx, final String name) {
        try {
            return IntegerArgumentType.getInteger(ctx, name);
        } catch (final IllegalArgumentException absent) {
            return null;
        }
    }

    private static String optS(final com.mojang.brigadier.context.CommandContext<CommandSourceStack> ctx, final String name, final String def) {
        try {
            return StringArgumentType.getString(ctx, name);
        } catch (final IllegalArgumentException absent) {
            return def;
        }
    }

    private static com.mojang.brigadier.builder.ArgumentBuilder<CommandSourceStack, ?> setPosChain() {
        final com.mojang.brigadier.Command<CommandSourceStack> cmd = ctx -> executeSetAt(ctx.getSource(),
                StringArgumentType.getString(ctx, "id"),
                Vec3Argument.getVec3(ctx, "pos"),
                StringArgumentType.getString(ctx, "shape"),
                StringArgumentType.getString(ctx, "color"),
                optF(ctx, "radius"), optF(ctx, "distance"), optF(ctx, "intensity"), optF(ctx, "atmosphere"),
                optI(ctx, "fadeIn"), optI(ctx, "fadeOut"), optF(ctx, "yaw"), optF(ctx, "pitch"));
        com.mojang.brigadier.builder.ArgumentBuilder<CommandSourceStack, ?> chain =
                Commands.argument("pitch", FloatArgumentType.floatArg(-180.0f, 180.0f)).executes(cmd);
        chain = Commands.argument("yaw", FloatArgumentType.floatArg(-360.0f, 360.0f)).executes(cmd).then(chain);
        chain = Commands.argument("fadeOut", IntegerArgumentType.integer(0, 200)).executes(cmd).then(chain);
        chain = Commands.argument("fadeIn", IntegerArgumentType.integer(0, 200)).executes(cmd).then(chain);
        chain = Commands.argument("atmosphere", FloatArgumentType.floatArg(0.0f, 10.0f)).executes(cmd).then(chain);
        chain = Commands.argument("intensity", FloatArgumentType.floatArg(-10.0f, 20.0f)).executes(cmd).then(chain);
        chain = Commands.argument("distance", FloatArgumentType.floatArg(0.0f, 64.0f)).executes(cmd).then(chain);
        chain = Commands.argument("radius", FloatArgumentType.floatArg(0.05f, 128.0f)).executes(cmd).then(chain);
        chain = Commands.argument("color", StringArgumentType.string()).suggests(COLOR_SUGGESTIONS).executes(cmd).then(chain);
        return chain;
    }

    private static com.mojang.brigadier.builder.ArgumentBuilder<CommandSourceStack, ?> setAimedChain() {
        final com.mojang.brigadier.Command<CommandSourceStack> cmd = ctx -> executeSetAimed(ctx.getSource(),
                StringArgumentType.getString(ctx, "id"),
                StringArgumentType.getString(ctx, "shape"),
                StringArgumentType.getString(ctx, "color"),
                optF(ctx, "radius"), optF(ctx, "intensity"));
        com.mojang.brigadier.builder.ArgumentBuilder<CommandSourceStack, ?> chain =
                Commands.argument("intensity", FloatArgumentType.floatArg(-10.0f, 20.0f)).executes(cmd);
        chain = Commands.argument("radius", FloatArgumentType.floatArg(0.05f, 128.0f)).executes(cmd).then(chain);
        chain = Commands.argument("color", StringArgumentType.string()).suggests(COLOR_SUGGESTIONS).executes(cmd).then(chain);
        return chain;
    }

    private static com.mojang.brigadier.builder.ArgumentBuilder<CommandSourceStack, ?> followChain() {
        final com.mojang.brigadier.Command<CommandSourceStack> cmd = ctx -> executeFollow(ctx.getSource(),
                StringArgumentType.getString(ctx, "id"),
                StringArgumentType.getString(ctx, "target"),
                StringArgumentType.getString(ctx, "shape"),
                StringArgumentType.getString(ctx, "color"),
                optF(ctx, "radius"), optF(ctx, "intensity"));
        com.mojang.brigadier.builder.ArgumentBuilder<CommandSourceStack, ?> chain =
                Commands.argument("intensity", FloatArgumentType.floatArg(-10.0f, 20.0f)).executes(cmd);
        chain = Commands.argument("radius", FloatArgumentType.floatArg(0.05f, 128.0f)).executes(cmd).then(chain);
        chain = Commands.argument("color", StringArgumentType.string()).suggests(COLOR_SUGGESTIONS).executes(cmd).then(chain);
        return chain;
    }

    private static com.mojang.brigadier.builder.ArgumentBuilder<CommandSourceStack, ?> flashlightGiveChain() {
        final com.mojang.brigadier.Command<CommandSourceStack> cmd = ctx -> executeFlashlightGive(
                ctx.getSource(),
                EntityArgument.getPlayers(ctx, "targets"),
                optF(ctx, "radius") != null ? optF(ctx, "radius") : 3.5f,
                optF(ctx, "distance") != null ? optF(ctx, "distance") : 18.0f,
                optF(ctx, "intensity") != null ? optF(ctx, "intensity") : 1.35f,
                optS(ctx, "color", "#fff4d6"),
                optF(ctx, "angle") != null ? optF(ctx, "angle") : 38.0f);
        com.mojang.brigadier.builder.ArgumentBuilder<CommandSourceStack, ?> chain =
                Commands.argument("angle", FloatArgumentType.floatArg(1.0f, 179.0f)).executes(cmd);
        chain = Commands.argument("color", StringArgumentType.string()).suggests(COLOR_SUGGESTIONS).executes(cmd).then(chain);
        chain = Commands.argument("intensity", FloatArgumentType.floatArg(-10.0f, 20.0f)).executes(cmd).then(chain);
        chain = Commands.argument("distance", FloatArgumentType.floatArg(0.0f, 64.0f)).executes(cmd).then(chain);
        chain = Commands.argument("radius", FloatArgumentType.floatArg(0.05f, 128.0f)).executes(cmd).then(chain);
        return Commands.argument("targets", EntityArgument.players()).executes(cmd).then(chain);
    }

    private static com.mojang.brigadier.builder.ArgumentBuilder<CommandSourceStack, ?> flashlightChain() {
        final com.mojang.brigadier.Command<CommandSourceStack> cmd = ctx -> executeFlashlight(ctx.getSource(),
                StringArgumentType.getString(ctx, "id"),
                optS(ctx, "target", "@self"),
                optS(ctx, "color", "warm"),
                optF(ctx, "radius") != null ? optF(ctx, "radius") : 2.0f,
                optF(ctx, "intensity") != null ? optF(ctx, "intensity") : 2.8f,
                optF(ctx, "atmosphere") != null ? optF(ctx, "atmosphere") : 1.2f,
                optF(ctx, "cameraDelay") != null ? optF(ctx, "cameraDelay") : 2.0f,
                optF(ctx, "angle") != null ? optF(ctx, "angle") : 40.0f);
        com.mojang.brigadier.builder.ArgumentBuilder<CommandSourceStack, ?> chain =
                Commands.argument("angle", FloatArgumentType.floatArg(1.0f, 170.0f)).executes(cmd);
        chain = Commands.argument("cameraDelay", FloatArgumentType.floatArg(0.0f, 20.0f)).executes(cmd).then(chain);
        chain = Commands.argument("atmosphere", FloatArgumentType.floatArg(0.0f, 10.0f)).executes(cmd).then(chain);
        chain = Commands.argument("intensity", FloatArgumentType.floatArg(-10.0f, 20.0f)).executes(cmd).then(chain);
        chain = Commands.argument("radius", FloatArgumentType.floatArg(0.1f, 32.0f)).executes(cmd).then(chain);
        chain = Commands.argument("color", StringArgumentType.string()).suggests(COLOR_SUGGESTIONS).executes(cmd).then(chain);
        chain = Commands.argument("target", StringArgumentType.string()).executes(cmd).then(chain);
        return chain;
    }

    private static com.mojang.brigadier.builder.ArgumentBuilder<CommandSourceStack, ?> animateChain() {
        final com.mojang.brigadier.Command<CommandSourceStack> cmd = ctx -> executeAnimate(ctx.getSource(),
                StringArgumentType.getString(ctx, "id"),
                StringArgumentType.getString(ctx, "preset"),
                optF(ctx, "speed"), optF(ctx, "amount"), optS(ctx, "color2", null));
        com.mojang.brigadier.builder.ArgumentBuilder<CommandSourceStack, ?> chain =
                Commands.argument("color2", StringArgumentType.string()).suggests(COLOR2_SUGGESTIONS).executes(cmd);
        chain = Commands.argument("amount", FloatArgumentType.floatArg(0.0f, 2.0f)).executes(cmd).then(chain);
        chain = Commands.argument("speed", FloatArgumentType.floatArg(0.05f, 10.0f)).executes(cmd).then(chain);
        return chain;
    }
    // ------------------------------------------------------------------
    // Command handlers
    // ------------------------------------------------------------------

    private static int executeSetAt(
            final CommandSourceStack source,
            final String rawId,
            final Vec3 worldPos,
            final String shapeName,
            final String colorName,
            @Nullable final Float radius,
            @Nullable final Float distance,
            @Nullable final Float intensity,
            @Nullable final Float atmosphere,
            @Nullable final Integer fadeIn,
            @Nullable final Integer fadeOut,
            @Nullable final Float yaw,
            @Nullable final Float pitch
    ) {
        if (!LightShape.isKnownName(shapeName)) {
            source.sendFailure(Component.translatable("command.frontmine.light.invalid_shape", shapeName));
            return 0;
        }
        if (!LightColors.isValidColor(colorName)) {
            source.sendFailure(Component.translatable("command.frontmine.light.invalid_color", colorName));
            return 0;
        }
        final ServerLevel level = source.getLevel();
        final LightShape shape = LightShape.byName(shapeName);
        final LightSavedData saved = LightSavedData.get(level);
        final LightData existing = saved.get(rawId);
        final String dim = level.dimension().location().toString();

        // Preserve existing animations/stretch/group when updating an existing ID (per CustomLights spec)
        final LightData.Builder b = existing != null
                ? existing.toBuilder().dimension(dim).shape(shape).color(colorName)
                : LightData.builder(rawId, dim).applyShapePreset(shape).color(colorName);

        if (radius != null) b.radius(radius);
        if (distance != null) b.distance(distance);
        if (intensity != null) b.intensity(intensity);
        if (atmosphere != null) b.atmosphere(atmosphere);
        if (fadeIn != null) b.fadeIn(fadeIn);
        if (fadeOut != null) b.fadeOut(fadeOut);
        if (yaw != null) b.yaw(yaw);
        if (pitch != null) b.pitch(pitch);

        // Auto-detect VS2 ship at worldPos
        final LoadedServerShip ship = findShipNear(level, worldPos);
        if (ship != null) {
            final Vector3d localPos = ship.getTransform().getWorldToShip()
                    .transformPosition(worldPos.x, worldPos.y, worldPos.z, new Vector3d());
            b.anchorType(LightAnchorType.VS_SHIP)
                    .shipId(ship.getId())
                    .pos(localPos.x, localPos.y, localPos.z);
        } else {
            b.anchorType(LightAnchorType.STATIC)
                    .shipId(-1L)
                    .pos(worldPos.x, worldPos.y, worldPos.z);
        }

        final LightData light = b.build();
        if (!saved.upsert(light)) {
            source.sendFailure(Component.translatable("command.frontmine.light.limit_reached", LightSavedData.MAX_LIGHTS_PER_DIM));
            return 0;
        }
        LightNetwork.sendToDimension(level, new S2CLightUpsertPacket(light));
        source.sendSuccess(() -> Component.translatable(
                light.anchorType() == LightAnchorType.VS_SHIP
                        ? "command.frontmine.light.set.ship"
                        : "command.frontmine.light.set.world",
                light.id(), light.shape().serializedName(), light.color(),
                fmt(light.x()), fmt(light.y()), fmt(light.z())), true);
        return 1;
    }

    private static int executeSetAimed(
            final CommandSourceStack source,
            final String rawId,
            final String shapeName,
            final String colorName,
            @Nullable final Float radius,
            @Nullable final Float intensity
    ) {
        final ServerLevel level = source.getLevel();
        Vec3 placeWorld = source.getPosition();
        Float yaw = null;
        Float pitch = null;
        if (source.getEntity() instanceof ServerPlayer player) {
            final HitResult hit = player.pick(PLACE_REACH, 0.0f, false);
            if (hit instanceof BlockHitResult bhr && hit.getType() == HitResult.Type.BLOCK) {
                final Direction face = bhr.getDirection();
                placeWorld = bhr.getLocation().add(
                        face.getStepX() * SURFACE_OFFSET,
                        face.getStepY() * SURFACE_OFFSET,
                        face.getStepZ() * SURFACE_OFFSET);
            } else {
                placeWorld = player.getEyePosition().add(player.getLookAngle().scale(3.0));
            }
            yaw = player.getYRot();
            pitch = player.getXRot();
        }
        return executeSetAt(source, rawId, placeWorld, shapeName, colorName,
                radius, null, intensity, null, null, null, yaw, pitch);
    }

    private static int executeFollow(
            final CommandSourceStack source, final String rawId, final String target,
            final String shapeName, final String colorName,
            @Nullable final Float radius, @Nullable final Float intensity
    ) {
        if (!LightShape.isKnownName(shapeName)) {
            source.sendFailure(Component.translatable("command.frontmine.light.invalid_shape", shapeName));
            return 0;
        }
        if (!LightColors.isValidColor(colorName)) {
            source.sendFailure(Component.translatable("command.frontmine.light.invalid_color", colorName));
            return 0;
        }
        final ServerLevel level = source.getLevel();
        final LightShape shape = LightShape.byName(shapeName);
        final LightData.Builder b = LightData.builder(rawId, level.dimension().location().toString())
                .applyShapePreset(shape)
                .anchorType(LightAnchorType.FOLLOW)
                .target(target)
                .offset(0.0, 1.0, 0.0)
                .color(colorName);
        if (radius != null) b.radius(radius);
        if (intensity != null) b.intensity(intensity);
        final LightData light = b.build();
        if (!LightSavedData.get(level).upsert(light)) {
            source.sendFailure(Component.translatable("command.frontmine.light.limit_reached", LightSavedData.MAX_LIGHTS_PER_DIM));
            return 0;
        }
        LightNetwork.sendToDimension(level, new S2CLightUpsertPacket(light));
        source.sendSuccess(() -> Component.translatable("command.frontmine.light.follow",
                light.id(), light.target(), light.shape().serializedName()), true);
        return 1;
    }

    private static int executeFlashlight(
            final CommandSourceStack source, final String rawId, final String target,
            final String colorName, final float radius, final float intensity,
            final float atmosphere, final float cameraDelay, final float angle
    ) {
        if (!LightColors.isValidColor(colorName)) {
            source.sendFailure(Component.translatable("command.frontmine.light.invalid_color", colorName));
            return 0;
        }
        final ServerLevel level = source.getLevel();
        final LightData light = LightData.builder(rawId, level.dimension().location().toString())
                .applyShapePreset(LightShape.FLASHLIGHT)
                .anchorType(LightAnchorType.FLASHLIGHT)
                .target(target)
                .color(colorName)
                .radius(radius)
                .intensity(intensity)
                .atmosphere(atmosphere)
                .cameraDelay(cameraDelay)
                .angle(angle)
                .build();
        if (!LightSavedData.get(level).upsert(light)) {
            source.sendFailure(Component.translatable("command.frontmine.light.limit_reached", LightSavedData.MAX_LIGHTS_PER_DIM));
            return 0;
        }
        LightNetwork.sendToDimension(level, new S2CLightUpsertPacket(light));
        source.sendSuccess(() -> Component.translatable("command.frontmine.light.flashlight",
                light.id(), light.target(), light.color()), true);
        return 1;
    }

    private static int executeFlashlightOff(final CommandSourceStack source) {
        final ServerLevel level = source.getLevel();
        final LightSavedData saved = LightSavedData.get(level);
        final List<String> toRemove = new ArrayList<>();
        for (final LightData l : saved.all()) {
            if (l.anchorType() == LightAnchorType.FLASHLIGHT) {
                toRemove.add(l.id());
            }
        }
        for (final String id : toRemove) {
            saved.remove(id);
            LightNetwork.sendToDimension(level, new S2CLightRemovePacket(id));
        }
        source.sendSuccess(() -> Component.translatable("command.frontmine.light.cleared", toRemove.size()), true);
        return toRemove.size();
    }

    private static int executeFlashlightGive(
            final CommandSourceStack source,
            final Collection<ServerPlayer> targets,
            final float radius,
            final float distance,
            final float intensity,
            final String colorName,
            final float angle
    ) {
        if (!LightColors.isValidColor(colorName)) {
            source.sendFailure(Component.translatable("command.frontmine.light.invalid_color", colorName));
            return 0;
        }
        int given = 0;
        for (final ServerPlayer player : targets) {
            final ServerLevel level = player.serverLevel();
            final String id = "fl_" + player.getUUID().toString().substring(0, 8);
            final LightData light = LightData.builder(id, level.dimension().location().toString())
                    .applyShapePreset(LightShape.FLASHLIGHT)
                    .anchorType(LightAnchorType.FLASHLIGHT)
                    .target(player.getUUID().toString())
                    .shape(LightShape.FLASHLIGHT)
                    .color(colorName)
                    .radius(radius)
                    .distance(distance)
                    .intensity(intensity)
                    .atmosphere(0.12f)
                    .angle(angle)
                    .playerToggleable(true)
                    .enabled(true)
                    .build();
            if (!LightSavedData.get(level).upsert(light)) {
                source.sendFailure(Component.translatable("command.frontmine.light.limit_reached",
                        LightSavedData.MAX_LIGHTS_PER_DIM));
                continue;
            }
            LightNetwork.sendToDimension(level, new S2CLightUpsertPacket(light));
            given++;
        }
        final int finalGiven = given;
        source.sendSuccess(() -> Component.translatable("command.frontmine.light.flashlight.given", finalGiven), true);
        return finalGiven;
    }

    private static int executeFlashlightRemove(
            final CommandSourceStack source,
            final Collection<ServerPlayer> targets
    ) {
        int removedCount = 0;
        for (final ServerPlayer player : targets) {
            final ServerLevel level = player.serverLevel();
            final LightSavedData saved = LightSavedData.get(level);
            final String deterministicId = "fl_" + player.getUUID().toString().substring(0, 8);
            final Set<String> toRemove = new LinkedHashSet<>();
            if (saved.get(deterministicId) != null) {
                toRemove.add(deterministicId);
            }
            for (final LightData d : saved.all()) {
                if (d.anchorType() == LightAnchorType.FLASHLIGHT
                        && d.playerToggleable()
                        && C2SToggleOwnFlashlightPacket.matchesPlayerTarget(d.target(), player)) {
                    toRemove.add(d.id());
                }
            }
            for (final String id : toRemove) {
                if (saved.remove(id) != null) {
                    LightNetwork.sendToDimension(level, new S2CLightRemovePacket(id));
                    removedCount++;
                }
            }
        }
        final int finalRemoved = removedCount;
        source.sendSuccess(() -> Component.translatable("command.frontmine.light.flashlight.removed", finalRemoved), true);
        return finalRemoved;
    }

    private static int executeFlashlightSetState(
            final CommandSourceStack source,
            final Collection<ServerPlayer> targets,
            @Nullable final Boolean forcedState
    ) {
        int affected = 0;
        for (final ServerPlayer player : targets) {
            final ServerLevel level = player.serverLevel();
            final LightSavedData saved = LightSavedData.get(level);
            final List<LightData> matching = new ArrayList<>();
            boolean anyEnabled = false;
            for (final LightData d : saved.all()) {
                if (d.anchorType() == LightAnchorType.FLASHLIGHT
                        && C2SToggleOwnFlashlightPacket.matchesPlayerTarget(d.target(), player)) {
                    matching.add(d);
                    if (d.enabled()) {
                        anyEnabled = true;
                    }
                }
            }
            if (matching.isEmpty()) {
                continue;
            }
            final boolean nextState = forcedState != null ? forcedState : !anyEnabled;
            for (final LightData d : matching) {
                final LightData updated = saved.setEnabled(d.id(), nextState);
                if (updated != null) {
                    LightNetwork.sendToDimension(level, new S2CLightUpsertPacket(updated));
                    affected++;
                }
            }
        }
        final int finalAffected = affected;
        source.sendSuccess(() -> Component.translatable("command.frontmine.light.flashlight.toggled", finalAffected), true);
        return finalAffected;
    }

    private static int executeSetEnabled(final CommandSourceStack source, final String id, final boolean enabled) {
        final ServerLevel level = source.getLevel();
        final LightData updated = LightSavedData.get(level).setEnabled(id, enabled);
        if (updated == null) {
            source.sendFailure(Component.translatable("command.frontmine.light.not_found", id));
            return 0;
        }
        LightNetwork.sendToDimension(level, new S2CLightUpsertPacket(updated));
        source.sendSuccess(() -> Component.translatable(
                enabled ? "command.frontmine.light.enabled" : "command.frontmine.light.disabled",
                updated.id()), true);
        return 1;
    }

    private static int executeToggleEnabled(final CommandSourceStack source, final String id) {
        final ServerLevel level = source.getLevel();
        final LightData existing = LightSavedData.get(level).get(id);
        if (existing == null) {
            source.sendFailure(Component.translatable("command.frontmine.light.not_found", id));
            return 0;
        }
        return executeSetEnabled(source, id, !existing.enabled());
    }

    private static int executeGroupEnabled(final CommandSourceStack source, final String group, final boolean enabled) {
        final ServerLevel level = source.getLevel();
        final List<LightData> updated = LightSavedData.get(level).setGroupEnabled(group, enabled);
        for (final LightData l : updated) {
            LightNetwork.sendToDimension(level, new S2CLightUpsertPacket(l));
        }
        source.sendSuccess(() -> Component.translatable(
                enabled ? "command.frontmine.light.group_enabled" : "command.frontmine.light.group_disabled",
                group, updated.size()), true);
        return updated.size();
    }

    private static int executeTeleport(final CommandSourceStack source, final String id) {
        if (!(source.getEntity() instanceof ServerPlayer player)) {
            source.sendFailure(Component.literal("Only players can teleport to a light."));
            return 0;
        }
        final ServerLevel level = source.getLevel();
        final LightData light = LightSavedData.get(level).get(id);
        if (light == null) {
            source.sendFailure(Component.translatable("command.frontmine.light.not_found", id));
            return 0;
        }
        final Vec3 dest = C2STeleportToLightPacket.resolveServerWorldPos(level, light, player);
        if (dest == null) {
            source.sendFailure(Component.translatable("command.frontmine.light.tp_unresolved", light.id()));
            return 0;
        }
        player.teleportTo(level, dest.x, dest.y, dest.z, player.getYRot(), player.getXRot());
        source.sendSuccess(() -> Component.translatable("command.frontmine.light.tp",
                light.id(), fmt(dest.x), fmt(dest.y), fmt(dest.z)), false);
        return 1;
    }

    private static int executeMove(
            final CommandSourceStack source, final String id, final Vec3 targetWorld,
            @Nullable final String easing, final int ticks
    ) {
        final ServerLevel level = source.getLevel();
        final LightSavedData saved = LightSavedData.get(level);
        final LightData cur = saved.get(id);
        if (cur == null) {
            source.sendFailure(Component.translatable("command.frontmine.light.not_found", id));
            return 0;
        }
        double nx = targetWorld.x;
        double ny = targetWorld.y;
        double nz = targetWorld.z;
        if (cur.anchorType() == LightAnchorType.VS_SHIP && cur.shipId() >= 0L) {
            final LoadedServerShip ship = com.physmod.physics.compat.VsCompatProvider.get().lookupLoadedShipById(level, cur.shipId());
            if (ship != null) {
                final Vector3d local = ship.getTransform().getWorldToShip()
                        .transformPosition(targetWorld.x, targetWorld.y, targetWorld.z, new Vector3d());
                if (local.isFinite()) {
                    nx = local.x;
                    ny = local.y;
                    nz = local.z;
                }
            }
        }
        final double oldX = cur.x(), oldY = cur.y(), oldZ = cur.z();
        final LightData updated;
        if (cur.anchorType() == LightAnchorType.FOLLOW || cur.anchorType() == LightAnchorType.FLASHLIGHT) {
            // For entity-anchored lights, /fm light move sets the offset relative to the target.
            updated = cur.toBuilder().offset(nx, ny, nz).build();
        } else {
            updated = cur.toBuilder().pos(nx, ny, nz).build();
        }
        saved.upsert(updated);
        LightNetwork.sendToDimension(level, new S2CLightUpsertPacket(updated));
        if (easing != null && ticks > 0
                && cur.anchorType() != LightAnchorType.FOLLOW && cur.anchorType() != LightAnchorType.FLASHLIGHT) {
            LightNetwork.sendToDimension(level, new S2CLightMovePacket(
                    updated.id(), oldX, oldY, oldZ, nx, ny, nz, easing, ticks));
        }
        source.sendSuccess(() -> Component.translatable("command.frontmine.light.moved",
                updated.id(), fmt(targetWorld.x), fmt(targetWorld.y), fmt(targetWorld.z)), true);
        return 1;
    }

    private static int executeRotate(
            final CommandSourceStack source, final String id,
            final float yaw, final float pitch, @Nullable final Float roll
    ) {
        final ServerLevel level = source.getLevel();
        final LightSavedData saved = LightSavedData.get(level);
        final LightData cur = saved.get(id);
        if (cur == null) {
            source.sendFailure(Component.translatable("command.frontmine.light.not_found", id));
            return 0;
        }
        final LightData.Builder b = cur.toBuilder().yaw(yaw).pitch(pitch);
        if (roll != null) {
            b.roll(roll);
        }
        final LightData updated = b.build();
        saved.upsert(updated);
        LightNetwork.sendToDimension(level, new S2CLightUpsertPacket(updated));
        source.sendSuccess(() -> Component.translatable("command.frontmine.light.rotated",
                updated.id(), fmt(updated.yaw()), fmt(updated.pitch()), fmt(updated.roll())), true);
        return 1;
    }

    private static int executeRename(final CommandSourceStack source, final String oldId, final String newId) {
        final ServerLevel level = source.getLevel();
        final LightSavedData saved = LightSavedData.get(level);
        final String cleanOld = LightData.sanitizeId(oldId);
        final String cleanNew = LightData.sanitizeId(newId);
        if (saved.get(cleanOld) == null) {
            source.sendFailure(Component.translatable("command.frontmine.light.not_found", oldId));
            return 0;
        }
        if (!cleanOld.equals(cleanNew) && saved.get(cleanNew) != null) {
            source.sendFailure(Component.translatable("command.frontmine.light.rename_exists", cleanNew));
            return 0;
        }
        final LightData renamed = saved.rename(cleanOld, cleanNew);
        if (renamed == null) {
            source.sendFailure(Component.translatable("command.frontmine.light.not_found", oldId));
            return 0;
        }
        if (!cleanOld.equals(renamed.id())) {
            LightNetwork.sendToDimension(level, new S2CLightRemovePacket(cleanOld));
            LightNetwork.sendToDimension(level, new S2CLightUpsertPacket(renamed));
        }
        source.sendSuccess(() -> Component.translatable("command.frontmine.light.renamed", cleanOld, renamed.id()), true);
        return 1;
    }

    private static int executeAnchor(
            final CommandSourceStack source, final String id, final String typeStr, @Nullable final String target
    ) {
        final ServerLevel level = source.getLevel();
        final LightSavedData saved = LightSavedData.get(level);
        final LightData cur = saved.get(id);
        if (cur == null) {
            source.sendFailure(Component.translatable("command.frontmine.light.not_found", id));
            return 0;
        }
        final LightAnchorType next = LightAnchorType.byName(typeStr);
        if (next == LightAnchorType.VS_SHIP) {
            return executeAttachShip(source, id);
        }
        if (next == LightAnchorType.STATIC && cur.anchorType() == LightAnchorType.VS_SHIP) {
            return executeDetachShip(source, id);
        }
        final LightData.Builder b = cur.toBuilder().anchorType(next).shipId(-1L);
        if (next == LightAnchorType.STATIC) {
            if (cur.anchorType() == LightAnchorType.FLASHLIGHT) {
                final Entity targetEntity = resolveTargetEntity(level, cur, source.getEntity());
                if (targetEntity != null) {
                    final Vec3 eyePos = targetEntity.getEyePosition().add(cur.offsetX(), cur.offsetY(), cur.offsetZ());
                    b.pos(eyePos.x, eyePos.y, eyePos.z).offset(0.0, 0.0, 0.0);
                    final Vec3 look = targetEntity.getLookAngle();
                    if (look.lengthSqr() > 1.0e-6) {
                        final Vec3 dn = look.normalize();
                        b.yaw((float) Math.toDegrees(Math.atan2(-dn.x, dn.z)))
                                .pitch((float) Math.toDegrees(Math.asin(Mth.clamp(-dn.y, -1.0, 1.0))));
                    }
                }
            } else if (cur.anchorType() == LightAnchorType.FOLLOW) {
                final Vec3 world = C2STeleportToLightPacket.resolveServerWorldPos(level, cur, source.getEntity());
                if (world != null) {
                    b.pos(world.x, world.y, world.z).offset(0.0, 0.0, 0.0);
                }
            }
        } else if (next == LightAnchorType.FOLLOW || next == LightAnchorType.FLASHLIGHT) {
            if (target != null && !target.isBlank()) {
                b.target(target);
            } else if (cur.target().isEmpty()) {
                b.target(source.getEntity() instanceof ServerPlayer sp ? sp.getGameProfile().getName() : "@self");
            }
            if (next == LightAnchorType.FLASHLIGHT) {
                b.rotation(0.0f, 0.0f, 0.0f).offset(0.0, 0.0, 0.0);
                if (cur.shape() != LightShape.FLASHLIGHT) {
                    b.shape(LightShape.FLASHLIGHT);
                }
            }
        }
        final LightData updated = b.build();
        saved.upsert(updated);
        LightNetwork.sendToDimension(level, new S2CLightUpsertPacket(updated));
        source.sendSuccess(() -> Component.translatable("command.frontmine.light.prop_updated",
                updated.id(), "anchor", updated.anchorType().serializedName()), true);
        return 1;
    }

    private static int executePaste(final CommandSourceStack source, final String rawData) {
        final ServerLevel level = source.getLevel();
        final String dim = level.dimension().location().toString();
        final List<LightData> parsed = LightPasteParser.parse(rawData, dim);
        if (parsed.isEmpty()) {
            source.sendFailure(Component.translatable("command.frontmine.light.paste_invalid"));
            return 0;
        }
        final LightSavedData saved = LightSavedData.get(level);
        int count = 0;
        for (final LightData light : parsed) {
            if (saved.upsert(light)) {
                LightNetwork.sendToDimension(level, new S2CLightUpsertPacket(light));
                count++;
            }
        }
        final int finalCount = count;
        source.sendSuccess(() -> Component.translatable("command.frontmine.light.pasted", finalCount), true);
        return count;
    }

    private static int executeProp(
            final CommandSourceStack source, final String id, final String property, final String value
    ) {
        final ServerLevel level = source.getLevel();
        final LightSavedData saved = LightSavedData.get(level);
        final LightData cur = saved.get(id);
        if (cur == null) {
            source.sendFailure(Component.translatable("command.frontmine.light.not_found", id));
            return 0;
        }
        final LightData.Builder b = cur.toBuilder();
        try {
            switch (property.toLowerCase(Locale.ROOT)) {
                case "radius" -> b.radius(Float.parseFloat(value));
                case "distance", "blur" -> b.distance(Float.parseFloat(value));
                case "intensity" -> b.intensity(Float.parseFloat(value));
                case "atmosphere" -> b.atmosphere(Float.parseFloat(value));
                case "luminosity" -> b.luminosity(Float.parseFloat(value));
                case "angle" -> b.angle(Float.parseFloat(value));
                case "yaw" -> b.yaw(Float.parseFloat(value));
                case "pitch" -> b.pitch(Float.parseFloat(value));
                case "roll" -> b.roll(Float.parseFloat(value));
                case "fadein" -> b.fadeIn(Integer.parseInt(value));
                case "fadeout" -> b.fadeOut(Integer.parseInt(value));
                case "target" -> b.target(value);
                case "offsetx" -> b.offset(Double.parseDouble(value), cur.offsetY(), cur.offsetZ());
                case "offsety" -> b.offset(cur.offsetX(), Double.parseDouble(value), cur.offsetZ());
                case "offsetz" -> b.offset(cur.offsetX(), cur.offsetY(), Double.parseDouble(value));
                case "pivotx" -> b.pivot(Float.parseFloat(value), cur.pivotY(), cur.pivotZ());
                case "pivoty" -> b.pivot(cur.pivotX(), Float.parseFloat(value), cur.pivotZ());
                case "pivotz" -> b.pivot(cur.pivotX(), cur.pivotY(), Float.parseFloat(value));
                case "color" -> {
                    if (!LightColors.isValidColor(value)) {
                        source.sendFailure(Component.translatable("command.frontmine.light.invalid_color", value));
                        return 0;
                    }
                    b.color(value);
                }
                case "color2" -> {
                    if ("none".equalsIgnoreCase(value) || value.isBlank()) {
                        b.color2("");
                    } else if (!LightColors.isValidColor(value)) {
                        source.sendFailure(Component.translatable("command.frontmine.light.invalid_color", value));
                        return 0;
                    } else {
                        b.color2(value);
                    }
                }
                case "shape" -> {
                    if (!LightShape.isKnownName(value)) {
                        source.sendFailure(Component.translatable("command.frontmine.light.invalid_shape", value));
                        return 0;
                    }
                    b.shape(LightShape.byName(value));
                }
                case "seethrough" -> b.seeThrough(Boolean.parseBoolean(value));
                case "group" -> b.group("none".equalsIgnoreCase(value) ? "" : value);
                case "vanillagrid" -> b.vanillaGrid(Boolean.parseBoolean(value));
                case "unloadwithchunk" -> b.unloadWithChunk(Boolean.parseBoolean(value));
                case "distant" -> b.unloadWithChunk(!Boolean.parseBoolean(value));
                case "ignorefog" -> b.ignoreFog(Boolean.parseBoolean(value));
                case "cameradelay" -> b.cameraDelay(Float.parseFloat(value));
                case "visiblefp" -> b.visibleFirstPerson(Boolean.parseBoolean(value));
                case "playertoggleable" -> b.playerToggleable(Boolean.parseBoolean(value));
                case "enabled" -> b.enabled(Boolean.parseBoolean(value));
                case "anim" -> {
                    if (!LightAnimation.isKnownName(value)) {
                        source.sendFailure(Component.translatable("command.frontmine.light.invalid_anim", value));
                        return 0;
                    }
                    final LightAnimation parsed = LightAnimation.byName(value);
                    b.animPreset(parsed == LightAnimation.NONE ? "" : parsed.serializedName());
                }
                case "animspeed" -> b.animSpeed(Float.parseFloat(value));
                case "animamount" -> b.animAmount(Float.parseFloat(value));
                default -> {
                    source.sendFailure(Component.translatable("command.frontmine.light.invalid_prop", property));
                    return 0;
                }
            }
        } catch (final NumberFormatException e) {
            source.sendFailure(Component.translatable("command.frontmine.light.invalid_value", property, value));
            return 0;
        }
        final LightData updated = b.build();
        saved.upsert(updated);
        LightNetwork.sendToDimension(level, new S2CLightUpsertPacket(updated));
        source.sendSuccess(() -> Component.translatable("command.frontmine.light.prop_updated",
                updated.id(), property, value), true);
        return 1;
    }

    private static int executeStretch(
            final CommandSourceStack source, final String id, final float sx, final float sy, final float sz
    ) {
        final ServerLevel level = source.getLevel();
        final LightSavedData saved = LightSavedData.get(level);
        final LightData cur = saved.get(id);
        if (cur == null) {
            source.sendFailure(Component.translatable("command.frontmine.light.not_found", id));
            return 0;
        }
        final LightData updated = cur.toBuilder().stretch(sx, sy, sz).build();
        saved.upsert(updated);
        LightNetwork.sendToDimension(level, new S2CLightUpsertPacket(updated));
        source.sendSuccess(() -> Component.translatable("command.frontmine.light.prop_updated",
                updated.id(), "stretch", fmt(sx) + " " + fmt(sy) + " " + fmt(sz)), true);
        return 1;
    }

    private static int executePivot(
            final CommandSourceStack source, final String id, final float px, final float py, final float pz
    ) {
        final ServerLevel level = source.getLevel();
        final LightSavedData saved = LightSavedData.get(level);
        final LightData cur = saved.get(id);
        if (cur == null) {
            source.sendFailure(Component.translatable("command.frontmine.light.not_found", id));
            return 0;
        }
        final LightData updated = cur.toBuilder().pivot(px, py, pz).build();
        saved.upsert(updated);
        LightNetwork.sendToDimension(level, new S2CLightUpsertPacket(updated));
        source.sendSuccess(() -> Component.translatable("command.frontmine.light.prop_updated",
                updated.id(), "pivot", fmt(px) + " " + fmt(py) + " " + fmt(pz)), true);
        return 1;
    }

    private static int executeAttachShip(final CommandSourceStack source, final String id) {
        final ServerLevel level = source.getLevel();
        final LightSavedData saved = LightSavedData.get(level);
        final LightData cur = saved.get(id);
        if (cur == null) {
            source.sendFailure(Component.translatable("command.frontmine.light.not_found", id));
            return 0;
        }
        if (cur.anchorType() == LightAnchorType.VS_SHIP) {
            source.sendSuccess(() -> Component.translatable("command.frontmine.light.attached_ship",
                    cur.id(), cur.shipId()), false);
            return 1;
        }
        final Vec3 worldPos = new Vec3(cur.x(), cur.y(), cur.z());
        final LoadedServerShip ship = findShipNear(level, worldPos);
        if (ship == null) {
            source.sendFailure(Component.translatable("command.frontmine.light.no_ship", cur.id()));
            return 0;
        }
        final Vector3d localPos = ship.getTransform().getWorldToShip()
                .transformPosition(worldPos.x, worldPos.y, worldPos.z, new Vector3d());
        final LightData updated = cur.toBuilder()
                .anchorType(LightAnchorType.VS_SHIP)
                .shipId(ship.getId())
                .pos(localPos.x, localPos.y, localPos.z)
                .build();
        saved.upsert(updated);
        LightNetwork.sendToDimension(level, new S2CLightUpsertPacket(updated));
        source.sendSuccess(() -> Component.translatable("command.frontmine.light.attached_ship",
                updated.id(), ship.getId()), true);
        return 1;
    }

    private static int executeDetachShip(final CommandSourceStack source, final String id) {
        final ServerLevel level = source.getLevel();
        final LightSavedData saved = LightSavedData.get(level);
        final LightData cur = saved.get(id);
        if (cur == null) {
            source.sendFailure(Component.translatable("command.frontmine.light.not_found", id));
            return 0;
        }
        double wx = cur.x();
        double wy = cur.y();
        double wz = cur.z();
        float wyaw = cur.yaw();
        float wpitch = cur.pitch();
        List<LightKeyframe> worldKfs = cur.keyframes();

        if (cur.anchorType() == LightAnchorType.VS_SHIP) {
            final LoadedServerShip ship = cur.shipId() >= 0L
                    ? com.physmod.physics.compat.VsCompatProvider.get().lookupLoadedShipById(level, cur.shipId())
                    : null;
            if (ship != null) {
                final Matrix4dc s2w = ship.getTransform().getShipToWorld();
                final Quaterniondc rot = ship.getTransform().getShipToWorldRotation();
                final Vector3d w = s2w.transformPosition(cur.x(), cur.y(), cur.z(), new Vector3d());
                if (!w.isFinite()) {
                    source.sendFailure(Component.translatable("command.frontmine.light.tp_unresolved", cur.id()));
                    return 0;
                }
                wx = w.x;
                wy = w.y;
                wz = w.z;
                final float[] yp = LightNetwork.rotateLightYawPitch(cur.yaw(), cur.pitch(), rot);
                wyaw = yp[0];
                wpitch = yp[1];
                worldKfs = LightNetwork.transformKeyframesToWorld(cur.keyframes(), s2w, rot);
            } else {
                final String dim = level.dimension().location().toString();
                final double[] lastPose = LightNetwork.getLastShipLightPose(dim, cur.id());
                if (lastPose == null || lastPose.length < 5
                        || !Double.isFinite(lastPose[0]) || !Double.isFinite(lastPose[1]) || !Double.isFinite(lastPose[2])) {
                    source.sendFailure(Component.translatable("command.frontmine.light.tp_unresolved", cur.id()));
                    return 0;
                }
                wx = lastPose[0];
                wy = lastPose[1];
                wz = lastPose[2];
                wyaw = (float) lastPose[3];
                wpitch = (float) lastPose[4];
                final LightNetwork.ShipLightSnapshot snap = LightNetwork.getLastShipLightSnapshot(dim, cur.id());
                worldKfs = snap != null
                        ? LightNetwork.transformKeyframesToWorld(cur.keyframes(), snap.shipToWorld(), snap.shipToWorldRot())
                        : List.of();
            }
        }
        final LightData updated = cur.toBuilder()
                .anchorType(LightAnchorType.STATIC)
                .shipId(-1L)
                .pos(wx, wy, wz)
                .yaw(wyaw)
                .pitch(wpitch)
                .keyframes(worldKfs)
                .build();
        saved.upsert(updated);
        LightNetwork.sendToDimension(level, new S2CLightUpsertPacket(updated));
        final double fx = wx, fy = wy, fz = wz;
        source.sendSuccess(() -> Component.translatable("command.frontmine.light.detached_ship",
                updated.id(), fmt(fx), fmt(fy), fmt(fz)), true);
        return 1;
    }

    @Nullable
    private static Entity resolveTargetEntity(
            final ServerLevel level,
            final LightData light,
            @Nullable final Entity fallbackSelf
    ) {
        final String target = light.target() == null ? "" : light.target().trim();
        if (target.isEmpty() || "@self".equalsIgnoreCase(target) || "@s".equalsIgnoreCase(target)) {
            return fallbackSelf;
        }
        if (target.regionMatches(true, 0, "tag:", 0, 4)) {
            final String tag = target.substring(4);
            for (final Entity e : level.getAllEntities()) {
                if (e.isAlive() && e.getTags().contains(tag)) {
                    return e;
                }
            }
            return null;
        }
        try {
            final Entity e = level.getEntity(UUID.fromString(target));
            if (e != null && e.isAlive()) {
                return e;
            }
        } catch (final IllegalArgumentException ignored) {
            for (final ServerPlayer p : level.players()) {
                if (p.getGameProfile().getName().equalsIgnoreCase(target)) {
                    return p;
                }
            }
        }
        return null;
    }

    private static int executeAnimate(
            final CommandSourceStack source, final String id, final String presetName,
            @Nullable final Float speed, @Nullable final Float amount, @Nullable final String color2
    ) {
        final ServerLevel level = source.getLevel();
        final LightSavedData saved = LightSavedData.get(level);
        final LightData cur = saved.get(id);
        if (cur == null) {
            source.sendFailure(Component.translatable("command.frontmine.light.not_found", id));
            return 0;
        }
        if (!LightAnimation.isKnownName(presetName)) {
            source.sendFailure(Component.translatable("command.frontmine.light.invalid_anim", presetName));
            return 0;
        }
        if (color2 != null && !color2.isBlank() && !"none".equalsIgnoreCase(color2) && !LightColors.isValidColor(color2)) {
            source.sendFailure(Component.translatable("command.frontmine.light.invalid_color", color2));
            return 0;
        }
        final LightAnimation preset = LightAnimation.byName(presetName);
        final LightData.Builder b = cur.toBuilder()
                .animPreset(preset == LightAnimation.NONE ? "" : preset.serializedName());
        if (speed != null) b.animSpeed(speed);
        if (amount != null) b.animAmount(amount);
        if (color2 != null) b.color2("none".equalsIgnoreCase(color2) ? "" : color2);
        final LightData updated = b.build();
        saved.upsert(updated);
        LightNetwork.sendToDimension(level, new S2CLightUpsertPacket(updated));
        source.sendSuccess(() -> Component.translatable("command.frontmine.light.animated",
                updated.id(), preset.serializedName(), fmt(updated.animSpeed()), fmt(updated.animAmount())), true);
        return 1;
    }

    private static int executeStructureAnchorBind(final CommandSourceStack source, final String id,
                                                  @Nullable final BlockPos pos) {
        final ServerLevel level = source.getLevel();
        final LightData light = LightSavedData.get(level).get(id);
        if (light == null) {
            source.sendFailure(Component.translatable("command.frontmine.light.not_found", id));
            return 0;
        }
        final com.physmod.structure.StructureAnchorBlockEntity.BindResult result =
                com.physmod.structure.StructureAnchorBlockEntity.bindLightAt(level, light, pos);
        if (!result.ok()) {
            source.sendFailure(Component.translatable(result.failureKey()));
            return 0;
        }
        final BlockPos anchorPos = result.anchorPos();
        source.sendSuccess(() -> Component.translatable("command.frontmine.structure_anchor.light_bound",
                light.id(), anchorPos.getX(), anchorPos.getY(), anchorPos.getZ()), true);
        return 1;
    }

    private static int executeStructureAnchorUnbind(final CommandSourceStack source, final String id) {
        final ServerLevel level = source.getLevel();
        final LightData light = LightSavedData.get(level).get(id);
        if (light == null) {
            source.sendFailure(Component.translatable("command.frontmine.light.not_found", id));
            return 0;
        }
        final int n = com.physmod.structure.StructureAnchorBlockEntity.unbindLightNear(level, light);
        source.sendSuccess(() -> Component.translatable("command.frontmine.structure_anchor.light_unbound",
                light.id(), n), true);
        return n;
    }

    private static int executeEditor(final CommandSourceStack source, final String focusId) {
        if (!EditorPermissions.canOpenEditorFromCommand(source)) {
            source.sendFailure(Component.translatable("command.frontmine.light.creative_only"));
            return 0;
        }
        final ServerPlayer player = (ServerPlayer) source.getEntity();
        LightNetwork.sendToPlayer(player, new S2COpenLightEditorPacket(focusId));
        return 1;
    }

    private static int executeGiveEditorItem(final CommandSourceStack source) {
        if (!(source.getEntity() instanceof ServerPlayer player)) {
            source.sendFailure(Component.literal("Only players can receive the Light Editor item."));
            return 0;
        }
        final ItemStack wand = new ItemStack(ModItems.LIGHT_EDITOR.get());
        if (!player.getInventory().add(wand)) {
            player.drop(wand, false);
        }
        source.sendSuccess(() -> Component.translatable("command.frontmine.light.editor_given"), false);
        return 1;
    }

    private static int executeRemove(final CommandSourceStack source, final String id) {
        final ServerLevel level = source.getLevel();
        final LightData removed = LightSavedData.get(level).remove(id);
        if (removed == null) {
            source.sendFailure(Component.translatable("command.frontmine.light.not_found", id));
            return 0;
        }
        LightNetwork.sendToDimension(level, new S2CLightRemovePacket(removed.id()));
        source.sendSuccess(() -> Component.translatable("command.frontmine.light.removed", removed.id()), true);
        return 1;
    }

    private static int executeRemoveGroup(final CommandSourceStack source, final String group) {
        final ServerLevel level = source.getLevel();
        final List<String> removed = LightSavedData.get(level).removeGroup(group);
        for (final String id : removed) {
            LightNetwork.sendToDimension(level, new S2CLightRemovePacket(id));
        }
        source.sendSuccess(() -> Component.translatable("command.frontmine.light.removed_group", group, removed.size()), true);
        return removed.size();
    }

    private static int executeClear(final CommandSourceStack source) {
        final ServerLevel level = source.getLevel();
        final int n = LightSavedData.get(level).clear();
        LightNetwork.sendToDimension(level, new S2CLightRemovePacket(""));
        source.sendSuccess(() -> Component.translatable("command.frontmine.light.cleared", n), true);
        return n;
    }

    private static int executeList(final CommandSourceStack source, @Nullable final String groupFilter) {
        final ServerLevel level = source.getLevel();
        final List<LightData> list = new ArrayList<>();
        for (final LightData l : LightSavedData.get(level).all()) {
            if (groupFilter == null || groupFilter.equalsIgnoreCase(l.group())) {
                list.add(l);
            }
        }
        list.sort(Comparator.comparing(LightData::id));
        if (list.isEmpty()) {
            source.sendSuccess(() -> Component.translatable("command.frontmine.light.list.empty"), false);
            return 0;
        }
        source.sendSuccess(() -> Component.translatable("command.frontmine.light.list.header", list.size())
                .withStyle(ChatFormatting.GOLD), false);
        for (final LightData l : list) {
            final Vec3 worldPos = C2STeleportToLightPacket.resolveServerWorldPos(level, l, source.getEntity());
            final String coords = worldPos != null
                    ? fmt(worldPos.x) + "," + fmt(worldPos.y) + "," + fmt(worldPos.z)
                    : fmt(l.x()) + "," + fmt(l.y()) + "," + fmt(l.z());
            final MutableComponent line = Component.literal("• " + l.id() + " ")
                    .withStyle(l.enabled() ? ChatFormatting.YELLOW : ChatFormatting.DARK_GRAY)
                    .append(Component.literal("[" + l.shape().serializedName() + " " + l.color()
                            + " " + l.anchorType().serializedName()
                            + (l.enabled() ? "" : " OFF")
                            + " @ " + coords + "] ")
                            .withStyle(ChatFormatting.GRAY));

            line.append(Component.literal("[TP]")
                    .withStyle(s -> s.withColor(ChatFormatting.AQUA)
                            .withClickEvent(new ClickEvent(ClickEvent.Action.RUN_COMMAND, "/fm light tp " + l.id()))
                            .withHoverEvent(new HoverEvent(HoverEvent.Action.SHOW_TEXT, Component.literal("Teleport to " + l.id())))));
            line.append(Component.literal(" "));
            line.append(Component.literal(l.enabled() ? "[OFF]" : "[ON]")
                    .withStyle(s -> s.withColor(l.enabled() ? ChatFormatting.GOLD : ChatFormatting.GREEN)
                            .withClickEvent(new ClickEvent(ClickEvent.Action.RUN_COMMAND, "/fm light toggle " + l.id()))
                            .withHoverEvent(new HoverEvent(HoverEvent.Action.SHOW_TEXT, Component.literal("Toggle " + l.id())))));
            line.append(Component.literal(" "));
            line.append(Component.literal("[EDIT]")
                    .withStyle(s -> s.withColor(ChatFormatting.LIGHT_PURPLE)
                            .withClickEvent(new ClickEvent(ClickEvent.Action.RUN_COMMAND, "/fm light editor " + l.id()))
                            .withHoverEvent(new HoverEvent(HoverEvent.Action.SHOW_TEXT, Component.literal("Edit " + l.id())))));
            line.append(Component.literal(" "));
            line.append(Component.literal("[DEL]")
                    .withStyle(s -> s.withColor(ChatFormatting.RED)
                            .withClickEvent(new ClickEvent(ClickEvent.Action.SUGGEST_COMMAND, "/fm light remove " + l.id()))
                            .withHoverEvent(new HoverEvent(HoverEvent.Action.SHOW_TEXT, Component.literal("Remove " + l.id())))));
            source.sendSuccess(() -> line, false);
        }
        return list.size();
    }

    private static int executeColorTransition(
            final CommandSourceStack source,
            final String id,
            final String color1,
            final int ticks1,
            final String color2,
            final int ticks2
    ) {
        if (!LightColors.isValidColor(color1)) {
            source.sendFailure(Component.translatable("command.frontmine.light.invalid_color", color1));
            return 0;
        }
        if (!LightColors.isValidColor(color2)) {
            source.sendFailure(Component.translatable("command.frontmine.light.invalid_color", color2));
            return 0;
        }
        final ServerLevel level = source.getLevel();
        final LightSavedData saved = LightSavedData.get(level);
        final LightData existing = saved.get(id);
        if (existing == null) {
            source.sendFailure(Component.translatable("command.frontmine.light.not_found", id));
            return 0;
        }
        final LightKeyframe k1 = LightKeyframe.fromLight(existing.toBuilder().color(color1).build(), ticks1, "smooth");
        final LightKeyframe k2 = LightKeyframe.fromLight(existing.toBuilder().color(color2).build(), ticks2, "smooth");
        final LightData updated = existing.toBuilder().keyframes(List.of(k1, k2)).keyframeLoop(true).build();
        saved.upsert(updated);
        LightNetwork.sendToDimension(level, new S2CLightUpsertPacket(updated));
        source.sendSuccess(() -> Component.translatable("command.frontmine.light.kf.added", updated.id(), 2), true);
        return 1;
    }

    private static int executeSizeTransition(
            final CommandSourceStack source,
            final String id,
            final float targetRadius,
            final float targetDistance,
            final int ticks
    ) {
        final ServerLevel level = source.getLevel();
        final LightSavedData saved = LightSavedData.get(level);
        final LightData existing = saved.get(id);
        if (existing == null) {
            source.sendFailure(Component.translatable("command.frontmine.light.not_found", id));
            return 0;
        }
        final LightKeyframe k1 = LightKeyframe.fromLight(existing, ticks, "smooth");
        final LightKeyframe k2 = LightKeyframe.fromLight(
                existing.toBuilder().radius(targetRadius).distance(targetDistance).build(), ticks, "smooth");
        final LightData updated = existing.toBuilder().keyframes(List.of(k1, k2)).keyframeLoop(false).build();
        saved.upsert(updated);
        LightNetwork.sendToDimension(level, new S2CLightUpsertPacket(updated));
        source.sendSuccess(() -> Component.translatable("command.frontmine.light.kf.added", updated.id(), 2), true);
        return 1;
    }

    private static int executeKeyframeAdd(final CommandSourceStack source, final String id, final int ticks, final String easing) {
        final ServerLevel level = source.getLevel();
        final LightSavedData saved = LightSavedData.get(level);
        final LightData existing = saved.get(id);
        if (existing == null) {
            source.sendFailure(Component.translatable("command.frontmine.light.not_found", id));
            return 0;
        }
        final List<LightKeyframe> next = new ArrayList<>(existing.keyframes());
        if (next.size() >= LightKeyframe.MAX_KEYFRAMES) {
            source.sendFailure(Component.translatable("command.frontmine.light.kf.limit", LightKeyframe.MAX_KEYFRAMES));
            return 0;
        }
        next.add(LightKeyframe.fromLight(existing, ticks, easing));
        final LightData updated = existing.toBuilder().keyframes(next).build();
        saved.upsert(updated);
        LightNetwork.sendToDimension(level, new S2CLightUpsertPacket(updated));
        source.sendSuccess(() -> Component.translatable("command.frontmine.light.kf.added", updated.id(), next.size()), true);
        return 1;
    }

    private static int executeKeyframeSet(final CommandSourceStack source, final String id, final int index1,
                                          @Nullable final Integer ticks, @Nullable final String easing) {
        final ServerLevel level = source.getLevel();
        final LightSavedData saved = LightSavedData.get(level);
        final LightData existing = saved.get(id);
        if (existing == null) {
            source.sendFailure(Component.translatable("command.frontmine.light.not_found", id));
            return 0;
        }
        final List<LightKeyframe> next = new ArrayList<>(existing.keyframes());
        final int idx = index1 - 1;
        if (idx < 0 || idx >= next.size()) {
            source.sendFailure(Component.translatable("command.frontmine.light.kf.not_found", index1, existing.id()));
            return 0;
        }
        final LightKeyframe prev = next.get(idx);
        next.set(idx, LightKeyframe.fromLight(existing,
                ticks != null ? ticks : prev.durationTicks(),
                easing != null ? easing : prev.easing()));
        final LightData updated = existing.toBuilder().keyframes(next).build();
        saved.upsert(updated);
        LightNetwork.sendToDimension(level, new S2CLightUpsertPacket(updated));
        source.sendSuccess(() -> Component.translatable("command.frontmine.light.kf.updated", index1, updated.id()), true);
        return 1;
    }

    private static int executeKeyframeRemove(final CommandSourceStack source, final String id, final int index1) {
        final ServerLevel level = source.getLevel();
        final LightSavedData saved = LightSavedData.get(level);
        final LightData existing = saved.get(id);
        if (existing == null) {
            source.sendFailure(Component.translatable("command.frontmine.light.not_found", id));
            return 0;
        }
        final List<LightKeyframe> next = new ArrayList<>(existing.keyframes());
        final int idx = index1 - 1;
        if (idx < 0 || idx >= next.size()) {
            source.sendFailure(Component.translatable("command.frontmine.light.kf.not_found", index1, existing.id()));
            return 0;
        }
        next.remove(idx);
        final LightData updated = existing.toBuilder().keyframes(next).build();
        saved.upsert(updated);
        LightNetwork.sendToDimension(level, new S2CLightUpsertPacket(updated));
        source.sendSuccess(() -> Component.translatable("command.frontmine.light.kf.removed", index1, updated.id()), true);
        return 1;
    }

    private static int executeKeyframeClear(final CommandSourceStack source, final String id) {
        final ServerLevel level = source.getLevel();
        final LightSavedData saved = LightSavedData.get(level);
        final LightData existing = saved.get(id);
        if (existing == null) {
            source.sendFailure(Component.translatable("command.frontmine.light.not_found", id));
            return 0;
        }
        final LightData updated = existing.toBuilder().keyframes(List.of()).build();
        saved.upsert(updated);
        LightNetwork.sendToDimension(level, new S2CLightUpsertPacket(updated));
        source.sendSuccess(() -> Component.translatable("command.frontmine.light.kf.cleared", updated.id()), true);
        return 1;
    }

    private static int executeKeyframeMode(final CommandSourceStack source, final String id, final boolean loop) {
        final ServerLevel level = source.getLevel();
        final LightSavedData saved = LightSavedData.get(level);
        final LightData existing = saved.get(id);
        if (existing == null) {
            source.sendFailure(Component.translatable("command.frontmine.light.not_found", id));
            return 0;
        }
        final LightData updated = existing.toBuilder().keyframeLoop(loop).build();
        saved.upsert(updated);
        LightNetwork.sendToDimension(level, new S2CLightUpsertPacket(updated));
        source.sendSuccess(() -> Component.translatable("command.frontmine.light.kf.mode",
                updated.id(), loop ? "loop" : "pingpong"), true);
        return 1;
    }

    private static int executeKeyframeList(final CommandSourceStack source, final String id) {
        final ServerLevel level = source.getLevel();
        final LightData existing = LightSavedData.get(level).get(id);
        if (existing == null) {
            source.sendFailure(Component.translatable("command.frontmine.light.not_found", id));
            return 0;
        }
        final List<LightKeyframe> kfs = existing.keyframes();
        if (kfs.isEmpty()) {
            source.sendSuccess(() -> Component.translatable("command.frontmine.light.kf.empty", existing.id()), false);
            return 0;
        }
        source.sendSuccess(() -> Component.translatable("command.frontmine.light.kf.header",
                existing.id(), kfs.size(), existing.keyframeLoop() ? "loop" : "pingpong"), false);
        for (int i = 0; i < kfs.size(); i++) {
            final int n = i + 1;
            final LightKeyframe k = kfs.get(i);
            source.sendSuccess(() -> Component.literal(String.format(Locale.ROOT,
                    "  #%d [%dt %s] pos=(%s,%s,%s) rot=(%s,%s,%s) col=%s r=%s int=%s",
                    n, k.durationTicks(), k.easing(),
                    fmt(k.x()), fmt(k.y()), fmt(k.z()),
                    fmt(k.yaw()), fmt(k.pitch()), fmt(k.roll()),
                    k.color(), fmt(k.radius()), fmt(k.intensity()))), false);
        }
        return kfs.size();
    }

    @Nullable
    private static LoadedServerShip findShipNear(final ServerLevel level, final Vec3 worldPos) {
        final Optional<Ship> direct = VsBridge.getShipAt(level, BlockPos.containing(worldPos));
        if (direct.isPresent() && direct.get() instanceof LoadedServerShip loaded) {
            return loaded;
        }
        try {
            final AABB box = new AABB(worldPos.x - 1.5, worldPos.y - 1.5, worldPos.z - 1.5,
                    worldPos.x + 1.5, worldPos.y + 1.5, worldPos.z + 1.5);
            for (final Ship s : VSGameUtilsKt.getShipsIntersecting(level, box)) {
                if (s instanceof LoadedServerShip loaded) {
                    return loaded;
                }
            }
        } catch (final Throwable ignored) {
            // VS2 absent or unloaded
        }
        return null;
    }

    private static String fmt(final double v) {
        return String.format(Locale.ROOT, "%.2f", v);
    }
}
