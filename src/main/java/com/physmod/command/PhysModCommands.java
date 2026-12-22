package com.physmod.command;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.tree.LiteralCommandNode;
import com.physmod.ambient.AmbientCommands;
import com.physmod.config.PhysModServerConfig;
import com.physmod.lights.command.LightCommands;
import com.physmod.loot.command.LootCommands;
import com.physmod.postfx.command.EnvCommands;
import com.physmod.physics.VsBridge;
import com.physmod.physics.compat.VsCompatProvider;
import com.physmod.postfx.command.PostFxCommands;
import com.physmod.mapgen.command.MapgenCommands;
import com.physmod.structure.StructureCommands;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraftforge.fml.config.ConfigTracker;
import net.minecraftforge.fml.config.ModConfig;
import org.joml.Vector3dc;
import org.valkyrienskies.core.api.ships.LoadedServerShip;
import org.valkyrienskies.core.api.ships.LoadedShip;
import org.valkyrienskies.core.api.ships.Ship;
import org.valkyrienskies.mod.common.VSGameUtilsKt;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Optional;

/**
 * FrontMine admin command tree (permission 2). Canonical root {@code /frontmine} with short alias
 * {@code /fm}; structured subtrees:
 * <pre>
 *   /fm physics status   — VS2 dimension / ship counts
 *   /fm physics config   — live SERVER-config values + authoritative file path / mtime / correctness
 *   /fm physics inspect  — inspect the ship at crosshair / under the player
 *   /fm sound scan|reload|list|status — ambient sound delivery (see {@link AmbientCommands})
 * </pre>
 * Round 4 final rebrand: the pre-rebrand {@code /physmod} legacy root was REMOVED — FrontMine is
 * the only identity now; scripts/macros must use {@code /frontmine} or {@code /fm}.
 */
public final class PhysModCommands {
    private PhysModCommands() {
    }

    public static void register(final CommandDispatcher<CommandSourceStack> dispatcher) {
        final LiteralArgumentBuilder<CommandSourceStack> root = Commands.literal("frontmine")
                .requires(source -> source.hasPermission(2))
                .then(Commands.literal("physics")
                        .then(Commands.literal("status")
                                .executes(ctx -> executeStatus(ctx.getSource())))
                        .then(Commands.literal("config")
                                .executes(ctx -> executeConfig(ctx.getSource()))
                                .then(Commands.literal("reload")
                                        .executes(ctx -> executeConfigReload(ctx.getSource()))))
                        .then(Commands.literal("inspect")
                                .executes(ctx -> executeInspect(ctx.getSource()))))
                .then(Commands.literal("config")
                        .then(Commands.literal("reload")
                                .executes(ctx -> executeConfigReload(ctx.getSource()))))
                .then(AmbientCommands.build())
                .then(LootCommands.build())
                .then(LightCommands.build())
                .then(PostFxCommands.build())
                .then(EnvCommands.build())
                .then(StructureCommands.build())
                .then(MapgenCommands.build());

        final LiteralCommandNode<CommandSourceStack> rootNode = dispatcher.register(root);

        // Short alias: /fm ... == /frontmine ...
        dispatcher.register(Commands.literal("fm")
                .requires(source -> source.hasPermission(2))
                .redirect(rootNode));
    }

    private static int executeConfigReload(final CommandSourceStack source) {
        if (com.physmod.config.ServerConfigEditor.reloadFromDisk()) {
            source.sendSuccess(() -> Component.literal(
                    "[FrontMine] Server config reloaded from disk and synced to all clients."), true);
            return 1;
        }
        source.sendFailure(Component.literal("[FrontMine] Server config is not loaded."));
        return 0;
    }

    private static int executeStatus(final CommandSourceStack source) {
        ServerLevel level = source.getLevel();
        String dimId = VsBridge.getDimensionId(level);

        int dimLoaded = 0;
        for (Ship ship : VsCompatProvider.get().getLoadedShips(level)) {
            if (dimId.equals(ship.getChunkClaimDimension())) {
                dimLoaded++;
            }
        }
        int dimTotal = 0;
        for (Ship ship : VsCompatProvider.get().getAllShips(level)) {
            if (dimId.equals(ship.getChunkClaimDimension())) {
                dimTotal++;
            }
        }

        final int finalDimLoaded = dimLoaded;
        final int finalDimTotal = dimTotal;
        final int globalTotal = VsCompatProvider.get().getTotalShipCount(level);

        source.sendSuccess(
                () -> Component.translatable("command.frontmine.physics.status", dimId, finalDimLoaded, finalDimTotal, globalTotal),
                false
        );
        return 1;
    }

    /** Last-modified time of the authoritative config file, or a readable error marker. */
    private static String readMtime(final Path path) {
        try {
            return Files.getLastModifiedTime(path).toString();
        } catch (final IOException e) {
            return "unreadable (" + e.getClass().getSimpleName() + ")";
        }
    }

    /**
     * Observability for the round-6 SERVER-config diagnosis: shows the LIVE applied values (from the
     * volatile getters {@link PhysModServerConfig} refreshes on load/reload), the AUTHORITATIVE file path Forge
     * actually reads ({@code <world>/serverconfig/frontmine-server.toml} — INSIDE the server container,
     * not a host-side copy), its last-modified time, and whether the in-memory data still matches the
     * spec. Read-only: {@code isCorrect} is a dry-run check (no mutation), no config writes here.
     */
    private static int executeConfig(final CommandSourceStack source) {
        final ModConfig config = ConfigTracker.INSTANCE.fileMap().get("frontmine-server.toml");
        if (config == null || config.getSpec() != PhysModServerConfig.SPEC) {
            source.sendFailure(Component.translatable("command.frontmine.physics.config.missing"));
            return 0;
        }

        // L2 (config audit): capture the config data ONCE — a double read could race the watcher thread
        // swapping configData between the null-check and isCorrect().
        final var data = config.getConfigData();
        // L1 (config audit): null-guard BEFORE getFullPath() (virtualinvoke on null configData → NPE).
        if (data == null) {
            source.sendFailure(Component.translatable("command.frontmine.physics.config.missing"));
            return 0;
        }

        // Authoritative file identity. On the server this ModConfig is file-backed (ConfigTracker loads
        // it from <world>/serverconfig/), so getFullPath() is the real path the watcher reads/rewrites.
        final Path fullPath = config.getFullPath();

        // Last-modified time of the authoritative file: if a host-side edit did NOT change this, the
        // user edited the wrong copy (outside the container / wrong bind mount) — the values below then
        // legitimately stay at the old defaults.
        final String mtime = readMtime(fullPath);

        // Forge correct()s on load, so this is normally true; false means the in-memory data drifted
        // from the spec (invalid/unknown keys present). Dry-run — does not modify the config.
        final boolean correct = PhysModServerConfig.SPEC.isCorrect(data);

        source.sendSuccess(
                () -> Component.translatable("command.frontmine.physics.config.file", fullPath),
                false
        );
        source.sendSuccess(
                () -> Component.translatable("command.frontmine.physics.config.state", mtime, correct),
                false
        );
        source.sendSuccess(
                () -> Component.translatable("command.frontmine.physics.config.values",
                        String.format(Locale.ROOT, "%.1f", PhysModServerConfig.getRopeJointStiffness()),
                        String.format(Locale.ROOT, "%.1f", PhysModServerConfig.getRopePdStiffness()),
                        String.format(Locale.ROOT, "%.1f", PhysModServerConfig.getHandleStiffness()),
                        String.format(Locale.ROOT, "%.1f", PhysModServerConfig.getPunchStrengthMultiplier()),
                        PhysModServerConfig.getRopeMaxLength()),
                false
        );
        source.sendSuccess(() -> Component.translatable("command.frontmine.physics.config.hint.edit"), false);
        source.sendSuccess(() -> Component.translatable("command.frontmine.physics.config.hint.vs23"), false);
        source.sendSuccess(() -> Component.translatable("command.frontmine.physics.config.hint.reload"), false);
        return 1;
    }

    private static int executeInspect(final CommandSourceStack source) {
        ServerLevel level = source.getLevel();
        Optional<LoadedServerShip> targetShip = Optional.empty();

        if (source.getEntity() instanceof ServerPlayer player) {
            HitResult hit = player.pick(12.0, 0.0f, false);
            if (hit.getType() == HitResult.Type.BLOCK && hit instanceof BlockHitResult blockHit) {
                targetShip = VsBridge.getLoadedServerShipAt(level, blockHit.getBlockPos());
            }
            if (targetShip.isEmpty()) {
                LoadedShip mounted = VSGameUtilsKt.getShipMountedTo(player);
                if (mounted != null) {
                    targetShip = VsBridge.getLoadedServerShipById(level, mounted.getId());
                }
            }
            if (targetShip.isEmpty()) {
                AABB feetBox = player.getBoundingBox().inflate(0.25, 0.5, 0.25).move(0.0, -0.35, 0.0);
                targetShip = findFirstLoadedShipIntersecting(level, feetBox);
            }
        } else {
            Vec3 pos = source.getPosition();
            AABB probeBox = new AABB(pos.x - 0.5, pos.y - 1.0, pos.z - 0.5, pos.x + 0.5, pos.y + 0.5, pos.z + 0.5);
            targetShip = findFirstLoadedShipIntersecting(level, probeBox);
        }

        if (targetShip.isEmpty()) {
            source.sendFailure(Component.translatable("command.frontmine.physics.inspect.none"));
            return 0;
        }

        LoadedServerShip ship = targetShip.get();
        Vector3dc worldPos = ship.getTransform().getPositionInWorld();
        String slug = ship.getSlug() != null ? ship.getSlug() : "unnamed";
        String massStr = String.format(Locale.ROOT, "%.1f", ship.getInertiaData().getMass());
        String xStr = String.format(Locale.ROOT, "%.2f", worldPos.x());
        String yStr = String.format(Locale.ROOT, "%.2f", worldPos.y());
        String zStr = String.format(Locale.ROOT, "%.2f", worldPos.z());

        source.sendSuccess(
                () -> Component.translatable(
                        "command.frontmine.physics.inspect.found",
                        ship.getId(),
                        slug,
                        massStr,
                        ship.isStatic(),
                        xStr,
                        yStr,
                        zStr
                ),
                false
        );
        return 1;
    }

    private static Optional<LoadedServerShip> findFirstLoadedShipIntersecting(final ServerLevel level, final AABB worldBox) {
        for (Ship ship : VSGameUtilsKt.getShipsIntersecting(level, worldBox)) {
            Optional<LoadedServerShip> loaded = VsBridge.getLoadedServerShipById(level, ship.getId());
            if (loaded.isPresent()) {
                return loaded;
            }
        }
        return Optional.empty();
    }
}
