package com.physmod.lights.network;

import com.physmod.PhysMod;
import com.physmod.lights.data.LightSavedData;
import com.physmod.lights.model.LightAnchorType;
import com.physmod.lights.model.LightData;
import com.physmod.lights.model.LightKeyframe;
import com.physmod.physics.compat.VsCompatProvider;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.Level;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.event.entity.player.PlayerEvent;
import net.minecraftforge.event.server.ServerAboutToStartEvent;
import net.minecraftforge.event.server.ServerStoppedEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.network.NetworkDirection;
import net.minecraftforge.network.NetworkRegistry;
import net.minecraftforge.network.PacketDistributor;
import net.minecraftforge.network.simple.SimpleChannel;
import org.jetbrains.annotations.Nullable;
import org.joml.Matrix4d;
import org.joml.Matrix4dc;
import org.joml.Quaterniond;
import org.joml.Quaterniondc;
import org.joml.Vector3d;
import org.valkyrienskies.core.api.ships.LoadedServerShip;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Dedicated {@link SimpleChannel} for Custom Lights ({@code frontmine:lights}, protocol {@code "8"}).
 * Handles chunked full dimension sync on login / dimension change, live upsert/remove/move broadcasts,
 * per-player Creative edit rate limiting, TP requests, non-Creative survival flashlight toggles,
 * held-flashlight NBT edits, editor-open notifications, and the 20-tick server ticker that resolves
 * scoreboard {@code tag:<tag>} follow targets for clients.
 */
public final class LightNetwork {

    public static final String PROTOCOL_VERSION = "8";
    private static final long EDIT_COOLDOWN_TICKS = 1L;
    private static final int TAG_RESOLVE_PERIOD_TICKS = 20;

    public static final SimpleChannel CHANNEL = NetworkRegistry.newSimpleChannel(
            PhysMod.id("lights"),
            () -> PROTOCOL_VERSION,
            PROTOCOL_VERSION::equals,
            PROTOCOL_VERSION::equals
    );

    /** Cached last world-space pose and ship transform of a {@code VS_SHIP} light for clean detachment. */
    public record ShipLightSnapshot(
            double x,
            double y,
            double z,
            float yaw,
            float pitch,
            Matrix4d shipToWorld,
            Quaterniond shipToWorldRot
    ) {
    }

    private static final Map<UUID, Long> LAST_EDIT = new HashMap<>();
    private static final Map<ResourceKey<Level>, Map<String, List<UUID>>> LAST_TAG_TARGETS = new HashMap<>();
    /** Last known world-space pose & ship transform of each VS_SHIP light (keyed by dim + "|" + lowercase id). */
    private static final Map<String, ShipLightSnapshot> LAST_SHIP_LIGHT_POSE = new HashMap<>();
    private static int nextPacketId = 0;
    private static int tagTickCounter = 0;

    private LightNetwork() {
    }

    public static void register() {
        CHANNEL.registerMessage(nextId(), S2CLightFullSyncPacket.class,
                S2CLightFullSyncPacket::encode, S2CLightFullSyncPacket::decode, S2CLightFullSyncPacket::handle);
        CHANNEL.registerMessage(nextId(), S2CLightUpsertPacket.class,
                S2CLightUpsertPacket::encode, S2CLightUpsertPacket::decode, S2CLightUpsertPacket::handle);
        CHANNEL.registerMessage(nextId(), S2CLightRemovePacket.class,
                S2CLightRemovePacket::encode, S2CLightRemovePacket::decode, S2CLightRemovePacket::handle);
        CHANNEL.registerMessage(nextId(), S2CLightTagTargetsPacket.class,
                S2CLightTagTargetsPacket::encode, S2CLightTagTargetsPacket::decode, S2CLightTagTargetsPacket::handle);
        CHANNEL.registerMessage(nextId(), C2SLightEditPacket.class,
                C2SLightEditPacket::encode, C2SLightEditPacket::decode, C2SLightEditPacket::handle);
        CHANNEL.registerMessage(nextId(), S2COpenLightEditorPacket.class,
                S2COpenLightEditorPacket::encode, S2COpenLightEditorPacket::decode, S2COpenLightEditorPacket::handle);
        CHANNEL.registerMessage(nextId(), C2STeleportToLightPacket.class,
                C2STeleportToLightPacket::encode, C2STeleportToLightPacket::decode, C2STeleportToLightPacket::handle);
        CHANNEL.registerMessage(nextId(), S2CLightMovePacket.class,
                S2CLightMovePacket::encode, S2CLightMovePacket::decode, S2CLightMovePacket::handle);
        CHANNEL.registerMessage(nextId(), C2SToggleOwnFlashlightPacket.class,
                C2SToggleOwnFlashlightPacket::encode, C2SToggleOwnFlashlightPacket::decode,
                C2SToggleOwnFlashlightPacket::handle, Optional.of(NetworkDirection.PLAY_TO_SERVER));
        CHANNEL.registerMessage(nextId(), C2SUpdateFlashlightNbtPacket.class,
                C2SUpdateFlashlightNbtPacket::encode, C2SUpdateFlashlightNbtPacket::decode,
                C2SUpdateFlashlightNbtPacket::handle, Optional.of(NetworkDirection.PLAY_TO_SERVER));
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

    public static <MSG> void sendToDimension(final ServerLevel level, final MSG message) {
        CHANNEL.send(PacketDistributor.DIMENSION.with(level::dimension), message);
    }

    public static boolean tryEdit(final ServerPlayer player) {
        // W3: allow up to 2 edits in the same tick (e.g. periodic live gizmo drag + final mouseReleased flush)
        // while still capping sustained spam for OP level 2 editors.
        final long now = player.serverLevel().getGameTime();
        final UUID id = player.getUUID();
        final Long last = LAST_EDIT.get(id);
        if (last != null) {
            final long lastTick = last < 0L ? (-last - 1L) : last;
            if (now - lastTick < EDIT_COOLDOWN_TICKS) {
                if (last < 0L) {
                    return false;
                }
                LAST_EDIT.put(id, -lastTick - 1L);
                return true;
            }
        }
        LAST_EDIT.put(id, now);
        return true;
    }

    public static void syncPlayer(final ServerPlayer player) {
        final ServerLevel level = player.serverLevel();
        final LightSavedData data = LightSavedData.get(level);
        final List<LightData> all = new ArrayList<>(data.all());
        final int chunkSize = S2CLightFullSyncPacket.MAX_CHUNK_SIZE;
        if (all.isEmpty()) {
            sendToPlayer(player, new S2CLightFullSyncPacket(level.dimension().location(), true, List.of()));
        } else {
            for (int off = 0; off < all.size(); off += chunkSize) {
                final int end = Math.min(all.size(), off + chunkSize);
                sendToPlayer(player, new S2CLightFullSyncPacket(
                        level.dimension().location(),
                        off == 0,
                        new ArrayList<>(all.subList(off, end))
                ));
            }
        }
        final Map<String, List<UUID>> tags = resolveTagTargets(level, data);
        // W2: send unconditionally so dimension switches into a tag-free dimension clear stale client tags.
        sendToPlayer(player, new S2CLightTagTargetsPacket(tags));
    }

    // ------------------------------------------------------------------
    // Server lifecycle & tag:<tag> follow ticker
    // ------------------------------------------------------------------

    @SubscribeEvent
    public static void onPlayerLoggedIn(final PlayerEvent.PlayerLoggedInEvent event) {
        if (event.getEntity() instanceof ServerPlayer player) {
            syncPlayer(player);
        }
    }

    @SubscribeEvent
    public static void onPlayerChangedDimension(final PlayerEvent.PlayerChangedDimensionEvent event) {
        if (event.getEntity() instanceof ServerPlayer player) {
            syncPlayer(player);
        }
    }

    @SubscribeEvent
    public static void onPlayerLoggedOut(final PlayerEvent.PlayerLoggedOutEvent event) {
        final UUID id = event.getEntity().getUUID();
        LAST_EDIT.remove(id);
        C2SToggleOwnFlashlightPacket.clearPlayer(id);
    }

    /** Returns the cached last world pose {@code {x, y, z, yaw, pitch}} for a {@code VS_SHIP} light, or {@code null}. */
    @Nullable
    public static double[] getLastShipLightPose(final String dim, final String id) {
        final ShipLightSnapshot snap = getLastShipLightSnapshot(dim, id);
        if (snap == null) {
            return null;
        }
        return new double[]{snap.x(), snap.y(), snap.z(), snap.yaw(), snap.pitch()};
    }

    /** Returns the cached last world pose and ship transform snapshot for a {@code VS_SHIP} light, or {@code null}. */
    @Nullable
    public static ShipLightSnapshot getLastShipLightSnapshot(final String dim, final String id) {
        if (dim == null || id == null || id.isEmpty()) {
            return null;
        }
        return LAST_SHIP_LIGHT_POSE.get(dim + "|" + id.toLowerCase(Locale.ROOT));
    }

    /** Rotates a light's local {@code (yaw, pitch)} pointing axis by a ship's world rotation quaternion. */
    public static float[] rotateLightYawPitch(
            final float localYaw,
            final float localPitch,
            final Quaterniondc shipRot
    ) {
        final double yawRad = Math.toRadians(localYaw);
        final double pitchRad = Math.toRadians(localPitch);
        final double tilt = pitchRad + Math.PI * 0.5d;
        final Vector3d dir = new Vector3d(
                -Math.sin(tilt) * Math.sin(yawRad),
                Math.cos(tilt),
                Math.sin(tilt) * Math.cos(yawRad));
        shipRot.transform(dir);
        if (dir.isFinite() && dir.lengthSquared() > 1.0e-8d) {
            dir.normalize();
            final float wyaw = (float) Math.toDegrees(Math.atan2(-dir.x, dir.z));
            final float wpitch = (float) Math.toDegrees(Math.asin(Mth.clamp(-dir.y, -1.0d, 1.0d)));
            return new float[]{wyaw, wpitch};
        }
        return new float[]{localYaw, localPitch};
    }

    /** Transforms shipyard-local {@link LightKeyframe}s into world-space positions and orientations. */
    public static List<LightKeyframe> transformKeyframesToWorld(
            final List<LightKeyframe> keyframes,
            final Matrix4dc shipToWorld,
            final Quaterniondc shipRot
    ) {
        if (keyframes.isEmpty()) {
            return List.of();
        }
        final List<LightKeyframe> out = new ArrayList<>(keyframes.size());
        final Vector3d tmp = new Vector3d();
        for (final LightKeyframe k : keyframes) {
            shipToWorld.transformPosition(k.x(), k.y(), k.z(), tmp);
            final double kx = tmp.isFinite() ? tmp.x : k.x();
            final double ky = tmp.isFinite() ? tmp.y : k.y();
            final double kz = tmp.isFinite() ? tmp.z : k.z();
            final float[] yp = rotateLightYawPitch(k.yaw(), k.pitch(), shipRot);
            out.add(new LightKeyframe(
                    k.durationTicks(), k.easing(),
                    kx, ky, kz,
                    yp[0], yp[1], k.roll(),
                    k.color(), k.radius(), k.distance(), k.intensity(),
                    k.atmosphere(), k.luminosity(),
                    k.stretchX(), k.stretchY(), k.stretchZ(), k.angle()
            ).sanitized());
        }
        return out;
    }

    private static boolean hasShipLights(final LightSavedData data) {
        for (final LightData light : data.all()) {
            if (light.anchorType() == LightAnchorType.VS_SHIP && light.shipId() >= 0L) {
                return true;
            }
        }
        return false;
    }

    @SubscribeEvent
    public static void onServerTick(final TickEvent.ServerTickEvent event) {
        if (event.phase != TickEvent.Phase.END) {
            return;
        }
        if (++tagTickCounter < TAG_RESOLVE_PERIOD_TICKS) {
            return;
        }
        tagTickCounter = 0;
        final MinecraftServer server = event.getServer();
        if (server == null) {
            return;
        }
        for (final ServerLevel level : server.getAllLevels()) {
            final LightSavedData data = LightSavedData.get(level);
            final boolean hasPlayers = !level.players().isEmpty();
            // S7: reconcile VS_SHIP lights even when a dimension temporarily has 0 players (e.g. forceloaded chunks)
            if (hasPlayers || hasShipLights(data) || !LAST_SHIP_LIGHT_POSE.isEmpty()) {
                reconcileShipLights(level, data);
            }
            if (!hasPlayers) {
                continue;
            }
            final Map<String, List<UUID>> resolved = resolveTagTargets(level, data);
            final Map<String, List<UUID>> prev = LAST_TAG_TARGETS.get(level.dimension());
            // W2: avoid broadcasting empty packets every 20 ticks in dimensions without tag: lights.
            final boolean changed = prev == null ? !resolved.isEmpty() : !resolved.equals(prev);
            if (changed) {
                if (resolved.isEmpty()) {
                    LAST_TAG_TARGETS.remove(level.dimension());
                } else {
                    LAST_TAG_TARGETS.put(level.dimension(), resolved);
                }
                sendToDimension(level, new S2CLightTagTargetsPacket(resolved));
            }
        }
    }

    /**
     * Tracks the last known world-space position, direction, and ship transform of every
     * {@code VS_SHIP} light while its ship is loaded, and automatically detaches it to
     * {@code STATIC} (with world-transformed keyframes) if the ship is permanently deleted (never
     * on normal chunk unload, since unloaded ships remain in {@code allShips}).
     */
    private static void reconcileShipLights(final ServerLevel level, final LightSavedData data) {
        final String dim = level.dimension().location().toString();
        final String dimPrefix = dim + "|";
        final Set<String> activeKeys = new HashSet<>();
        final List<LightData> snapshot = new ArrayList<>(data.all());
        for (final LightData light : snapshot) {
            if (light.anchorType() != LightAnchorType.VS_SHIP || light.shipId() < 0L) {
                continue;
            }
            final String cacheKey = dimPrefix + light.id().toLowerCase(Locale.ROOT);
            final LoadedServerShip loadedShip = VsCompatProvider.get()
                    .lookupLoadedShipById(level, light.shipId());
            if (loadedShip != null) {
                activeKeys.add(cacheKey);
                final Matrix4dc s2w = loadedShip.getTransform().getShipToWorld();
                final Quaterniondc rot = loadedShip.getTransform().getShipToWorldRotation();
                final Vector3d wp = s2w.transformPosition(light.x(), light.y(), light.z(), new Vector3d());
                if (wp.isFinite()) {
                    final float[] yp = rotateLightYawPitch(light.yaw(), light.pitch(), rot);
                    LAST_SHIP_LIGHT_POSE.put(cacheKey, new ShipLightSnapshot(
                            wp.x, wp.y, wp.z, yp[0], yp[1],
                            new Matrix4d(s2w), new Quaterniond(rot)));
                }
                continue;
            }
            // B2: Ship not loaded — check by shipId in allShips (chunk unloaded) vs permanently deleted.
            if (VsCompatProvider.get().shipExistsById(level, light.shipId())) {
                activeKeys.add(cacheKey);
                continue; // still exists, just unloaded
            }
            final ShipLightSnapshot last = LAST_SHIP_LIGHT_POSE.remove(cacheKey);
            if (last != null) {
                // W6: transform ship-local keyframes into world coordinates alongside the base pose
                final List<LightKeyframe> worldKfs = transformKeyframesToWorld(
                        light.keyframes(), last.shipToWorld(), last.shipToWorldRot());
                final LightData detached = light.toBuilder()
                        .anchorType(LightAnchorType.STATIC)
                        .shipId(-1L)
                        .pos(last.x(), last.y(), last.z())
                        .yaw(last.yaw())
                        .pitch(last.pitch())
                        .keyframes(worldKfs)
                        .build();
                if (data.upsert(detached)) {
                    sendToDimension(level, new S2CLightUpsertPacket(detached));
                }
            }
        }
        // B3: Evict cache entries for lights removed, renamed, or converted away from VS_SHIP.
        LAST_SHIP_LIGHT_POSE.keySet().removeIf(k -> k.startsWith(dimPrefix) && !activeKeys.contains(k));
    }

    private static Map<String, List<UUID>> resolveTagTargets(final ServerLevel level, final LightSavedData data) {
        final Set<String> wantedTags = new LinkedHashSet<>();
        for (final LightData light : data.all()) {
            if ((light.anchorType() == LightAnchorType.FOLLOW || light.anchorType() == LightAnchorType.FLASHLIGHT)
                    && light.target().startsWith("tag:") && light.target().length() > 4) {
                wantedTags.add(light.target().substring(4));
            }
        }
        if (wantedTags.isEmpty()) {
            return Map.of();
        }
        final Map<String, List<UUID>> out = new LinkedHashMap<>();
        for (final String t : wantedTags) {
            out.put(t, new ArrayList<>());
        }
        for (final Entity entity : level.getAllEntities()) {
            if (!entity.isAlive()) {
                continue;
            }
            final Set<String> entityTags = entity.getTags();
            if (entityTags.isEmpty()) {
                continue;
            }
            for (final String wanted : wantedTags) {
                if (entityTags.contains(wanted)) {
                    out.get(wanted).add(entity.getUUID());
                }
            }
        }
        return out;
    }

    @SubscribeEvent
    public static void onServerAboutToStart(final ServerAboutToStartEvent event) {
        LAST_EDIT.clear();
        LAST_TAG_TARGETS.clear();
        LAST_SHIP_LIGHT_POSE.clear();
        C2SToggleOwnFlashlightPacket.clearAll();
        tagTickCounter = 0;
    }

    @SubscribeEvent
    public static void onServerStopped(final ServerStoppedEvent event) {
        LAST_EDIT.clear();
        LAST_TAG_TARGETS.clear();
        LAST_SHIP_LIGHT_POSE.clear();
        C2SToggleOwnFlashlightPacket.clearAll();
        tagTickCounter = 0;
    }
}
