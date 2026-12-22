package com.physmod.ambient.network;

import com.physmod.PhysMod;
import com.physmod.ambient.content.SoundPlayerBlockEntity;
import com.physmod.ambient.pack.AudioDeliveryManager;
import com.physmod.ambient.pack.AudioFileTransferManager;
import com.physmod.ambient.pack.SoundLibrary;
import com.physmod.ambient.pack.SoundTrack;
import com.physmod.util.EditorPermissions;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.phys.Vec3;
import net.minecraftforge.event.entity.player.PlayerEvent;
import net.minecraftforge.event.server.ServerAboutToStartEvent;
import net.minecraftforge.event.server.ServerStoppedEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.network.NetworkRegistry;
import net.minecraftforge.network.PacketDistributor;
import net.minecraftforge.network.simple.SimpleChannel;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Dedicated {@link SimpleChannel} for Custom Ambient (protocol "9"), separate from the physics
 * {@code ModNetwork} channel. Registered from {@code PhysMod.onCommonSetup}; the class is also
 * registered on the Forge event bus for per-player edit-cooldown cleanup.
 *
 * <p>C2S: {@code UpdateConfig}, {@code WandArea}, {@code SkipTrack}, {@code WandMode},
 * {@code ClientEngineStatus}, {@code FileRequest} (audio original over the MC connection).
 * S2C: {@code ManifestSync} (audio library manifest — the resource-pack-free delivery channel),
 * {@code FileChunk} (chunked audio file transfer over the MC connection — the PRIMARY delivery
 * path, works through NAT/Docker), {@code LibrarySync} (GUI track catalog),
 * {@code ClientSoundPlay}/{@code ClientSoundStop} (javax.sound playback), {@code Stop}
 * (companion/GUI hook).
 *
 * <p><b>Every C2S handler validates the sender</b> (the original CustomAmbient had none): alive /
 * non-spectator, loaded chunk, real Sound Player BE, interaction distance, build permission for
 * mutations, value bounds, zone span/count caps, and a per-player edit cooldown (anti-spam).
 */
public final class AmbientNetwork {

    // "4": round 10 — muteVanillaMusic + serverSync (C2SUpdateConfigPacket) and muteVanillaMusic +
    // seekSeconds (S2CClientSoundPlayPacket); volume expanded to 0..300%.
    // "5": optional fadeInOnEnter (C2SUpdateConfigPacket) and fadeIn (S2CClientSoundPlayPacket).
    // "6": optional spatialFade + fadeDistance (C2SUpdateConfigPacket and S2CClientSoundPlayPacket).
    // "7": entity/player-bound proximity anchorTarget + affectAnchorSelf (C2SUpdateConfigPacket).
    // "8": per-block queue delay (delayMinTicks/delayMaxTicks/delayRandom) in C2SUpdateConfigPacket
    //      and the SoundPlayerMenu openScreen snapshot.
    // "9": explicit 3D point source (hasPointSource + pointX/pointY/pointZ doubles) in
    //      C2SUpdateConfigPacket; overrides entity/block/player sound origins for ALL tracks.
    private static final String PROTOCOL_VERSION = "9";

    public static final SimpleChannel CHANNEL = NetworkRegistry.newSimpleChannel(
            PhysMod.id("ambient"),
            () -> PROTOCOL_VERSION,
            PROTOCOL_VERSION::equals,
            PROTOCOL_VERSION::equals
    );

    /** Max player↔block distance (blocks) for GUI config / skip / wand-area operations. */
    public static final double GUI_MAX_DIST = 8.0;
    /** Minimum server ticks between two accepted edits per player (anti-spam; lowered to 2 in round 10). */
    private static final long EDIT_COOLDOWN_TICKS = 2L;

    private static final Map<UUID, Long> LAST_EDIT = new HashMap<>();
    /**
     * Per-player client javax.sound engine preference (5.3c), reported by {@link C2SClientEngineStatusPacket}
     * on login. Absent = assume enabled (the channel is present). Server-thread only; cleaned on logout/stop.
     */
    private static final Map<UUID, Boolean> CLIENT_ENGINE = new HashMap<>();
    /**
     * Round 4 fix F (RC4): the S2 fail-closed login gate must not defer FOREVER when the status packet
     * never arrives (lost packet, older client build, proxy quirk). Per-player deadline (game time ticks)
     * recorded at login; after it passes, the engine defaults to ENABLED and the route is logged.
     */
    private static final long ENGINE_STATUS_TIMEOUT_TICKS = 100L; // 5 seconds
    private static final Map<UUID, Long> STATUS_DEADLINE = new HashMap<>();
    private static final java.util.Set<UUID> TIMEOUT_LOGGED = new java.util.HashSet<>();
    private static int nextPacketId = 0;

    private AmbientNetwork() {
    }

    public static void register() {
        CHANNEL.registerMessage(nextId(), C2SUpdateConfigPacket.class,
                C2SUpdateConfigPacket::encode, C2SUpdateConfigPacket::decode, C2SUpdateConfigPacket::handle);
        CHANNEL.registerMessage(nextId(), C2SWandAreaPacket.class,
                C2SWandAreaPacket::encode, C2SWandAreaPacket::decode, C2SWandAreaPacket::handle);
        CHANNEL.registerMessage(nextId(), C2SSkipTrackPacket.class,
                C2SSkipTrackPacket::encode, C2SSkipTrackPacket::decode, C2SSkipTrackPacket::handle);
        CHANNEL.registerMessage(nextId(), C2SWandModePacket.class,
                C2SWandModePacket::encode, C2SWandModePacket::decode, C2SWandModePacket::handle);
        CHANNEL.registerMessage(nextId(), S2CLibrarySyncPacket.class,
                S2CLibrarySyncPacket::encode, S2CLibrarySyncPacket::decode, S2CLibrarySyncPacket::handle);
        CHANNEL.registerMessage(nextId(), S2CStopPacket.class,
                S2CStopPacket::encode, S2CStopPacket::decode, S2CStopPacket::handle);
        // 5.3c hybrid client-engine path
        CHANNEL.registerMessage(nextId(), C2SClientEngineStatusPacket.class,
                C2SClientEngineStatusPacket::encode, C2SClientEngineStatusPacket::decode, C2SClientEngineStatusPacket::handle);
        CHANNEL.registerMessage(nextId(), S2CClientSoundPlayPacket.class,
                S2CClientSoundPlayPacket::encode, S2CClientSoundPlayPacket::decode, S2CClientSoundPlayPacket::handle);
        CHANNEL.registerMessage(nextId(), S2CClientSoundStopPacket.class,
                S2CClientSoundStopPacket::encode, S2CClientSoundStopPacket::decode, S2CClientSoundStopPacket::handle);
        // Manifest-sync delivery (replaces the removed resource pack)
        CHANNEL.registerMessage(nextId(), S2CManifestSyncPacket.class,
                S2CManifestSyncPacket::encode, S2CManifestSyncPacket::decode, S2CManifestSyncPacket::handle);
        // Round 6: audio file transfer OVER the MC connection (primary channel; HTTP/AutoModpack fallback)
        CHANNEL.registerMessage(nextId(), C2SFileRequestPacket.class,
                C2SFileRequestPacket::encode, C2SFileRequestPacket::decode, C2SFileRequestPacket::handle);
        CHANNEL.registerMessage(nextId(), S2CFileChunkPacket.class,
                S2CFileChunkPacket::encode, S2CFileChunkPacket::decode, S2CFileChunkPacket::handle);
    }

    private static int nextId() {
        return nextPacketId++;
    }

    public static <MSG> void sendToServer(final MSG message) {
        CHANNEL.sendToServer(message);
    }

    public static <MSG> void sendToPlayer(final ServerPlayer player, final MSG message) {
        CHANNEL.send(PacketDistributor.PLAYER.with(() -> player), message);
    }

    /** Pushes the current library catalog to a player (called when the GUI opens). */
    public static void sendLibrary(final ServerPlayer player) {
        final SoundLibrary.Catalog catalog = AudioDeliveryManager.getCatalog();
        final List<S2CLibrarySyncPacket.TrackInfo> tracks = new ArrayList<>();
        if (catalog != null) {
            for (final SoundTrack track : catalog.tracks()) {
                tracks.add(new S2CLibrarySyncPacket.TrackInfo(
                        track.id(), track.category(), track.stereo(), track.durationSeconds(),
                        track.format().extension(), track.channels(), track.sampleRate()));
            }
        }
        sendToPlayer(player, new S2CLibrarySyncPacket(tracks));
    }

    /**
     * Pushes the audio MANIFEST to a player (login / library-change broadcast / admin reload).
     * The client compares it against its local {@code frontmine/audio/} and requests missing/stale
     * originals OVER THE MC CONNECTION ({@link C2SFileRequestPacket} → {@link S2CFileChunkPacket}
     * stream — the primary channel, works through NAT/Docker). The URL base is EMPTY unless an
     * explicit {@code [ambient] publicHost}/{@code publicUrl} is configured — the client then never
     * attempts HTTP (no timeout spam); HTTP and the AutoModpack mirror are fallbacks only.
     */
    public static void sendManifest(final ServerPlayer player) {
        final SoundLibrary.Catalog catalog = AudioDeliveryManager.getCatalog();
        final List<S2CManifestSyncPacket.Entry> entries = new ArrayList<>();
        if (catalog != null) {
            for (final SoundTrack track : catalog.tracks()) {
                entries.add(new S2CManifestSyncPacket.Entry(
                        track.id(), track.fileExtension(), track.sizeBytes(), track.sha1()));
            }
        }
        final String urlBase = AudioDeliveryManager.getFilesBaseUrl();
        sendToPlayer(player, new S2CManifestSyncPacket(urlBase == null ? "" : urlBase, entries));
    }

    // ------------------------------------------------------------------
    // Client-engine detection (5.3c)
    // ------------------------------------------------------------------

    /**
     * Whether this player's client runs the FrontMine javax.sound engine and should receive tracks
     * via {@link S2CClientSoundPlayPacket}. Since all clients are modded and {@link #CHANNEL}
     * enforces {@link #PROTOCOL_VERSION} strictly on both sides (handshake rejects clients without
     * FrontMine), every connected player is guaranteed to have {@code frontmine:ambient}. Only the
     * client's own {@code [client] clientSoundEnabled} / {@code codecsMissing} status packet can
     * disable playback (defaults to enabled until the status packet arrives; bounded by
     * {@link #engineStatusGraceExpired}).
     *
     * <p><b>Round 9 fix (Sinytra Connector / Fabric Networking bug):</b> previously this method
     * checked {@code NetworkHooks.getChannelList(conn).getRemoteLocations().contains("frontmine:ambient")}.
     * In Forge 1.20.1, {@code MCRegisterPacketHandler.ChannelList.updateFrom()} OVERWRITES
     * {@code remoteLocations} whenever any subsequent {@code minecraft:register} packet arrives
     * (e.g., Fabric Networking API via Sinytra Connector registering Fabric channels after login),
     * erasing {@code frontmine:ambient} and silently muting ALL ambient playback while file delivery
     * continued working!
     */
    public static boolean usesClientSoundEngine(final ServerPlayer player) {
        return hasAmbientChannel(player) && CLIENT_ENGINE.getOrDefault(player.getUUID(), Boolean.TRUE);
    }

    /**
     * Whether the client's {@link C2SClientEngineStatusPacket} has arrived yet (audit S2). The ambient
     * channel registers during login BEFORE the status packet lands; in that window the engine preference
     * is unknown and starts must wait instead of guessing. Server-thread only.
     */
    public static boolean hasClientEngineStatus(final ServerPlayer player) {
        return CLIENT_ENGINE.containsKey(player.getUUID());
    }

    /**
     * Round 4 fix F: whether the S2 grace window for the engine-status packet has EXPIRED (or was never
     * armed). Once true, {@code PlaybackEngine} stops deferring and routes with the default (enabled)
     * preference — a missing status packet can no longer silence a player forever. Logs once per player.
     * Server-thread only.
     */
    public static boolean engineStatusGraceExpired(final ServerPlayer player) {
        final UUID uuid = player.getUUID();
        final Long deadline = STATUS_DEADLINE.get(uuid);
        if (deadline == null) {
            return true; // no login deadline recorded — never block indefinitely
        }
        if (player.serverLevel().getGameTime() < deadline) {
            return false;
        }
        if (TIMEOUT_LOGGED.add(uuid)) {
            PhysMod.LOGGER.warn("[Ambient] Player {} sent no C2SClientEngineStatus within {} ticks — "
                    + "assuming client engine ENABLED (default route).", player.getGameProfile().getName(),
                    ENGINE_STATUS_TIMEOUT_TICKS);
        }
        return true;
    }

    /**
     * Every connected player passed the strict {@link #PROTOCOL_VERSION} handshake on
     * {@code frontmine:ambient}, so the channel is always present. Do NOT check
     * {@code NetworkHooks.getChannelList(conn).getRemoteLocations()}: Forge 1.20.1 overwrites that
     * set on every incoming {@code minecraft:register} packet (e.g. Fabric Networking / Sinytra
     * Connector), which falsely reported the channel absent and muted playback.
     */
    public static boolean hasAmbientChannel(final ServerPlayer player) {
        return player != null && player.connection != null
                && !(player instanceof net.minecraftforge.common.util.FakePlayer);
    }

    /** Records the client's engine preference (from {@link C2SClientEngineStatusPacket}; server thread). */
    public static void setClientEngineStatus(final ServerPlayer player, final boolean enabled) {
        CLIENT_ENGINE.put(player.getUUID(), enabled);
    }

    // ------------------------------------------------------------------
    // Shared server-side validation
    // ------------------------------------------------------------------

    /**
     * Validates an editable target: sender alive/non-spectator, chunk loaded, real Sound Player BE,
     * within {@link #GUI_MAX_DIST}, and allowed to build. Returns null on any failure (fail-closed).
     */
    @Nullable
    public static SoundPlayerBlockEntity validateEditable(final ServerPlayer sender, final BlockPos pos) {
        if (!EditorPermissions.canUseEditor(sender) || !sender.isAlive() || sender.isSpectator()) {
            return null;
        }
        final ServerLevel level = sender.serverLevel();
        if (!level.hasChunkAt(pos)) {
            return null;
        }
        if (!(level.getBlockEntity(pos) instanceof SoundPlayerBlockEntity be)) {
            return null;
        }
        if (sender.distanceToSqr(Vec3.atCenterOf(pos)) > GUI_MAX_DIST * GUI_MAX_DIST) {
            return null;
        }
        if (!sender.mayBuild()) {
            return null;
        }
        return be;
    }

    /** Per-player edit cooldown; returns true (and records the tick) when an edit may proceed. */
    public static boolean tryEdit(final ServerPlayer sender) {
        final long now = sender.serverLevel().getGameTime();
        final Long last = LAST_EDIT.get(sender.getUUID());
        if (last != null && now - last < EDIT_COOLDOWN_TICKS) {
            return false;
        }
        LAST_EDIT.put(sender.getUUID(), now);
        return true;
    }

    // ------------------------------------------------------------------
    // Cooldown lifecycle cleanup
    // ------------------------------------------------------------------

    /** Arms the round-4 S2 grace deadline for the joining player's engine-status packet. */
    @SubscribeEvent
    public static void onPlayerLoggedIn(final PlayerEvent.PlayerLoggedInEvent event) {
        if (event.getEntity() instanceof ServerPlayer player) {
            STATUS_DEADLINE.put(player.getUUID(),
                    player.serverLevel().getGameTime() + ENGINE_STATUS_TIMEOUT_TICKS);
        }
    }

    @SubscribeEvent
    public static void onPlayerLoggedOut(final PlayerEvent.PlayerLoggedOutEvent event) {
        final UUID uuid = event.getEntity().getUUID();
        LAST_EDIT.remove(uuid);
        CLIENT_ENGINE.remove(uuid);
        STATUS_DEADLINE.remove(uuid);
        TIMEOUT_LOGGED.remove(uuid);
        AudioFileTransferManager.onLogout(uuid);
    }

    @SubscribeEvent
    public static void onServerAboutToStart(final ServerAboutToStartEvent event) {
        LAST_EDIT.clear();
        CLIENT_ENGINE.clear();
        STATUS_DEADLINE.clear();
        TIMEOUT_LOGGED.clear();
        AudioFileTransferManager.clearAll();
    }

    @SubscribeEvent
    public static void onServerStopped(final ServerStoppedEvent event) {
        // S8: do not carry per-player cooldown timestamps across server lifecycles.
        LAST_EDIT.clear();
        CLIENT_ENGINE.clear();
        STATUS_DEADLINE.clear();
        TIMEOUT_LOGGED.clear();
        AudioFileTransferManager.clearAll();
    }
}