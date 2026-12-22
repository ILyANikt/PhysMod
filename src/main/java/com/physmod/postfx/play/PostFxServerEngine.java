package com.physmod.postfx.play;

import com.physmod.ambient.zone.AmbientZone;
import com.physmod.ambient.zone.ZoneMembership;
import com.physmod.ambient.zone.ZoneSet;
import com.physmod.postfx.data.PostFxPresetSavedData;
import com.physmod.postfx.data.VisualFieldSavedData;
import com.physmod.postfx.model.BuiltInAtmospheres;
import com.physmod.postfx.model.PlayerEffectLayer;
import com.physmod.postfx.model.PostFxPreset;
import com.physmod.postfx.model.VisualFieldConfig;
import com.physmod.postfx.model.WorldAtmosphereConfig;
import com.physmod.postfx.model.ZoneEffectLayer;
import com.physmod.postfx.network.PostFxNetwork;
import com.physmod.postfx.network.S2CPlayerPostFxStatePacket;
import com.physmod.postfx.network.S2CPlayerPostFxStatePacket.ActiveZoneSnapshot;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.scores.Team;
import net.minecraftforge.common.util.FakePlayer;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Server-authoritative PostFX zone &amp; targeted-player layer engine.
 *
 * <p>On {@link TickEvent.PlayerTickEvent} ({@link TickEvent.Phase#END}, server side only), evaluates:
 * <ol>
 *   <li>All {@link VisualFieldSavedData} zones in the player's current dimension where
 *       {@code enabled}, {@link ZoneMembership#contains}, and {@code filter.allows(player)} hold.</li>
 *   <li>All targeted {@link PlayerEffectLayer}s assigned specifically to this player (expiring
 *       completed finite-duration layers).</li>
 * </ol>
 * Sends {@link S2CPlayerPostFxStatePacket} strictly to the affected {@link ServerPlayer}, and ONLY
 * when the structural digest, preset revision, or an active zone's {@code edgeWeight} changed by
 * more than {@value #EDGE_WEIGHT_EPSILON}.
 */
public final class PostFxServerEngine {

    private static final float EDGE_WEIGHT_EPSILON = 0.03f;

    private static final Comparator<ActiveZoneSnapshot> ZONE_ORDER =
            Comparator.comparingInt(ActiveZoneSnapshot::priority)
                    .thenComparingLong(z -> z.anchorPos().asLong())
                    .thenComparingInt(ActiveZoneSnapshot::layerIndex);

    private static final Comparator<PlayerEffectLayer> LAYER_ORDER =
            Comparator.comparingInt(PlayerEffectLayer::priority)
                    .thenComparing(PlayerEffectLayer::layerId);

    /** Per-player targeted command layers keyed by sanitized {@code layerId}. */
    private static final Map<UUID, Map<String, PlayerEffectLayer>> PLAYER_LAYERS = new HashMap<>();
    /** Per-player targeted atmosphere override applied via {@code /fm env ...} (takes precedence over zones). */
    private static final Map<UUID, PlayerAtmosphereOverride> PLAYER_ATMOSPHERES = new HashMap<>();
    /** One-shot fade-out duration propagated to the client on explicit clear or finite expiry. */
    private static final Map<UUID, Integer> PENDING_ATMO_FADEOUT = new HashMap<>();
    /** Last sent state digest per player (to suppress duplicate packets). */
    private static final Map<UUID, SentState> LAST_SENT = new HashMap<>();
    /** Players forced to resync on next evaluation. */
    private static final Set<UUID> DIRTY_PLAYERS = new HashSet<>();
    /** Global invalidation stamp (bumped on zone/preset mutations so every player re-evaluates). */
    private static long globalEpoch = 1L;

    private record PlayerAtmosphereOverride(
            WorldAtmosphereConfig config,
            long appliedGameTime,
            int durationTicks,
            int fadeInTicks,
            int fadeOutTicks
    ) {
        boolean isExpiredAt(final long now) {
            return this.durationTicks >= 0 && now >= this.appliedGameTime + (long) this.durationTicks;
        }
    }

    private static final class SentState {
        final ResourceKey<Level> dimension;
        final long structuralDigest;
        final int presetRevision;
        final long epoch;
        final boolean empty;
        final int activeZoneCount;
        final int lastAtmoFadeOut;
        final Map<BlockPos, Float> edgeWeights;

        SentState(final ResourceKey<Level> dimension, final long structuralDigest,
                  final int presetRevision, final long epoch, final boolean empty,
                  final int activeZoneCount, final int lastAtmoFadeOut,
                  final Map<BlockPos, Float> edgeWeights) {
            this.dimension = dimension;
            this.structuralDigest = structuralDigest;
            this.presetRevision = presetRevision;
            this.epoch = epoch;
            this.empty = empty;
            this.activeZoneCount = activeZoneCount;
            this.lastAtmoFadeOut = lastAtmoFadeOut;
            this.edgeWeights = edgeWeights;
        }
    }

    private PostFxServerEngine() {
    }

    // ------------------------------------------------------------------
    // Tick Evaluation
    // ------------------------------------------------------------------

    @SubscribeEvent
    public static void onPlayerTick(final TickEvent.PlayerTickEvent event) {
        if (event.phase != TickEvent.Phase.END) {
            return;
        }
        if (!(event.player instanceof ServerPlayer player) || player instanceof FakePlayer) {
            return;
        }
        evaluateAndSync(player, false);
    }

    /** Immediately evaluates and pushes PostFX state for {@code player} if changed (or forced). */
    public static void syncPlayerNow(final ServerPlayer player) {
        if (player == null || player instanceof FakePlayer) {
            return;
        }
        evaluateAndSync(player, true);
    }

    private static void evaluateAndSync(final ServerPlayer player, final boolean forceSend) {
        final ServerLevel level = player.serverLevel();
        final MinecraftServer server = level.getServer();
        final long gameTime = level.getGameTime();
        final UUID uuid = player.getUUID();

        final PostFxPresetSavedData presetData = PostFxPresetSavedData.get(server);
        final int presetRev = presetData.revision();
        final VisualFieldSavedData fieldData = VisualFieldSavedData.get(level);
        final PostFxAuraSavedData auraData = PostFxAuraSavedData.get(level);
        final GlobalAtmosphereSavedData globalData = GlobalAtmosphereSavedData.get(level);
        final WorldAtmosphereConfig globalAtmo = globalData.config();

        // Fast-path (S1): 0 allocations when dimension has no Visual Fields, Proximity Auras, or
        // global dimension atmosphere, player has no active targeted layers or atmosphere override,
        // and the player's last sent state is already clean & empty.
        final SentState prev = LAST_SENT.get(uuid);
        if (!forceSend
                && fieldData.size() == 0
                && auraData.size() == 0
                && !globalData.isExplicit()
                && !PLAYER_LAYERS.containsKey(uuid)
                && !PLAYER_ATMOSPHERES.containsKey(uuid)
                && !PENDING_ATMO_FADEOUT.containsKey(uuid)
                && !DIRTY_PLAYERS.contains(uuid)
                && prev != null
                && prev.empty
                && prev.dimension == level.dimension()
                && prev.presetRevision == presetRev
                && prev.epoch == globalEpoch) {
            return;
        }

        // 1. Evaluate Visual Field zones in current dimension
        final List<ActiveZoneSnapshot> activeZones = new ArrayList<>();
        final Vec3 feet = ZoneMembership.feet(player);
        long digest = 1469598103934665603L;

        WorldAtmosphereConfig bestZoneAtmo = null;
        int bestZoneAtmoPrio = Integer.MIN_VALUE;
        long bestZoneAtmoPos = Long.MIN_VALUE;
        int bestZoneAtmoFadeIn = 20;
        int bestZoneAtmoFadeOut = 20;

        for (final VisualFieldSavedData.Entry entry : fieldData.values()) {
            final VisualFieldConfig cfg = entry.config();
            if (!cfg.enabled()) {
                continue;
            }
            final boolean isEntityAnchored = !cfg.anchorTarget().isEmpty();
            final double anchorDistSq;
            if (!isEntityAnchored) {
                if (entry.zones().isEmpty() || !ZoneMembership.contains(entry.zones(), player)) {
                    continue;
                }
                if (!cfg.filter().allows(player)) {
                    continue;
                }
                anchorDistSq = Double.POSITIVE_INFINITY;
            } else {
                if (!cfg.filter().allows(player)) {
                    continue;
                }
                anchorDistSq = findNearestAnchorDistSq(level, player, feet, cfg);
                if (!Double.isFinite(anchorDistSq)) {
                    continue;
                }
            }
            if (cfg.atmosphereEnabled() && cfg.atmosphere().isActive()) {
                final int zPrio = cfg.priority();
                final long zPos = entry.pos().asLong();
                if (bestZoneAtmo == null
                        || zPrio > bestZoneAtmoPrio
                        || (zPrio == bestZoneAtmoPrio && zPos > bestZoneAtmoPos)) {
                    bestZoneAtmo = cfg.atmosphere();
                    bestZoneAtmoPrio = zPrio;
                    bestZoneAtmoPos = zPos;
                    bestZoneAtmoFadeIn = cfg.fadeInTicks();
                    bestZoneAtmoFadeOut = cfg.fadeOutTicks();
                }
            }
            if (cfg.vfxEnabled()) {
                final float edgeWeight = isEntityAnchored
                        ? computeProximityEdgeWeight(anchorDistSq, cfg.anchorRadius(), cfg.edgeFeatherBlocks())
                        : computeEdgeWeight(entry.zones(), feet, cfg.edgeFeatherBlocks());
                final List<ZoneEffectLayer> cfgLayers = cfg.layers();
                for (int li = 0; li < cfgLayers.size(); li++) {
                    final ZoneEffectLayer layer = cfgLayers.get(li);
                    final PostFxPreset resolved = resolveLayerPreset(cfg, layer, li, presetData);
                    if (resolved == null) {
                        continue;
                    }
                    activeZones.add(new ActiveZoneSnapshot(
                            entry.pos(),
                            li,
                            layer.priority(),
                            layer.strength(),
                            edgeWeight,
                            cfg.fadeInTicks(),
                            cfg.fadeOutTicks(),
                            layer.blendOverride(),
                            layer.layerOverride(),
                            resolved
                    ));
                }
            }
        }

        // 1b. Evaluate entity/player/tag/team proximity PostFX & Atmosphere auras in current dimension
        Map<BlockPos, Integer> auraRevisions = null;
        if (auraData.size() > 0) {
            for (final PostFxAuraSavedData.AuraEntry aura : auraData.values()) {
                if (!aura.enabled()) {
                    continue;
                }
                final double radius = aura.radius();
                final double distSq = resolveAnchorDistSq(
                        level, player, feet, aura.targetExpr(), radius, aura.affectSelf());
                if (!Double.isFinite(distSq) || distSq > radius * radius) {
                    continue;
                }
                final BlockPos auraPos = PostFxAuraSavedData.auraPos(aura.id());
                if (!aura.atmospherePresetId().isEmpty()) {
                    final WorldAtmosphereConfig auraAtmo = BuiltInAtmospheres.get(aura.atmospherePresetId());
                    if (auraAtmo != null && auraAtmo.isActive()) {
                        final int aPrio = aura.priority();
                        final long aPosLong = auraPos.asLong();
                        if (bestZoneAtmo == null
                                || aPrio > bestZoneAtmoPrio
                                || (aPrio == bestZoneAtmoPrio && aPosLong > bestZoneAtmoPos)) {
                            bestZoneAtmo = auraAtmo;
                            bestZoneAtmoPrio = aPrio;
                            bestZoneAtmoPos = aPosLong;
                            bestZoneAtmoFadeIn = aura.fadeInTicks();
                            bestZoneAtmoFadeOut = aura.fadeOutTicks();
                        }
                    }
                }
                if (!aura.presetId().isEmpty()) {
                    final PostFxPreset resolved = presetData.getPreset(aura.presetId());
                    if (resolved != null) {
                        final float edgeWeight = computeProximityEdgeWeight(
                                distSq, aura.radius(), aura.edgeFeather());
                        activeZones.add(new ActiveZoneSnapshot(
                                auraPos,
                                0,
                                aura.priority(),
                                aura.strength(),
                                edgeWeight,
                                aura.fadeInTicks(),
                                aura.fadeOutTicks(),
                                null,
                                null,
                                resolved
                        ));
                        if (auraRevisions == null) {
                            auraRevisions = new HashMap<>();
                        }
                        auraRevisions.put(auraPos, auraData.revision(aura.id()));
                    }
                }
            }
        }

        if (activeZones.size() > 1) {
            activeZones.sort(ZONE_ORDER);
        }
        if (activeZones.size() > S2CPlayerPostFxStatePacket.MAX_ACTIVE_ZONES) {
            // ZONE_ORDER is ascending by priority: drop lowest-priority entries from the front.
            activeZones.subList(0, activeZones.size() - S2CPlayerPostFxStatePacket.MAX_ACTIVE_ZONES).clear();
        }
        for (final ActiveZoneSnapshot z : activeZones) {
            final VisualFieldSavedData.Entry entry = fieldData.getByPos(z.anchorPos());
            final int rev;
            if (entry != null) {
                rev = entry.revision();
            } else if (auraRevisions != null) {
                rev = auraRevisions.getOrDefault(z.anchorPos(), 0);
            } else {
                rev = 0;
            }
            digest = mixHash(digest, z.anchorPos().asLong());
            digest = mixHash(digest, z.layerIndex());
            digest = mixHash(digest, rev);
        }

        // 2. Evaluate and expire targeted player layers
        final List<PlayerEffectLayer> activeLayers = new ArrayList<>();
        final Map<String, PlayerEffectLayer> layerMap = PLAYER_LAYERS.get(uuid);
        if (layerMap != null && !layerMap.isEmpty()) {
            final Iterator<Map.Entry<String, PlayerEffectLayer>> it = layerMap.entrySet().iterator();
            while (it.hasNext()) {
                final PlayerEffectLayer layer = it.next().getValue();
                if (layer.isExpiredAt(gameTime)) {
                    it.remove();
                    continue;
                }
                activeLayers.add(layer);
            }
            if (layerMap.isEmpty()) {
                PLAYER_LAYERS.remove(uuid);
            }
        }
        if (activeLayers.size() > 1) {
            activeLayers.sort(LAYER_ORDER);
        }
        for (final PlayerEffectLayer layer : activeLayers) {
            digest = mixHash(digest, layer.layerId().hashCode());
            digest = mixHash(digest, layer.appliedGameTime());
            digest = mixHash(digest, layer.durationTicks());
            digest = mixHash(digest, layer.fadeInTicks());
            digest = mixHash(digest, layer.fadeOutTicks());
            digest = mixHash(digest, layer.priority());
            digest = mixHash(digest, Float.floatToIntBits(layer.strength()));
            digest = mixHash(digest, layer.preset().hashCode());
        }

        // 2b. Evaluate atmosphere priority:
        //     1) Targeted per-player override (/fm env ...)
        //     2) Highest-priority active Visual Field / PostFxAura zone atmosphere
        //     3) Dimension-wide global atmosphere (GlobalAtmosphereSavedData)
        PlayerAtmosphereOverride atmoOv = PLAYER_ATMOSPHERES.get(uuid);
        if (atmoOv != null && atmoOv.isExpiredAt(gameTime)) {
            PLAYER_ATMOSPHERES.remove(uuid);
            PENDING_ATMO_FADEOUT.putIfAbsent(uuid, atmoOv.fadeOutTicks());
            atmoOv = null;
        }
        final Integer pendingFadeOut = PENDING_ATMO_FADEOUT.remove(uuid);
        @Nullable final WorldAtmosphereConfig activeAtmo;
        final int atmoFadeIn;
        final int atmoFadeOut;
        if (atmoOv != null) {
            // Explicit targeted override — even an inactive (astro-disabled) config is sent so the
            // client suppresses its default-on astro sky instead of falling back to it.
            activeAtmo = atmoOv.config();
            atmoFadeIn = atmoOv.fadeInTicks();
            atmoFadeOut = atmoOv.fadeOutTicks();
        } else if (bestZoneAtmo != null) {
            activeAtmo = bestZoneAtmo;
            atmoFadeIn = bestZoneAtmoFadeIn;
            atmoFadeOut = bestZoneAtmoFadeOut;
        } else if (globalAtmo.isActive() || globalData.isExplicit()) {
            activeAtmo = globalAtmo;
            atmoFadeIn = 20;
            atmoFadeOut = 20;
        } else {
            activeAtmo = null;
            atmoFadeIn = 0;
            atmoFadeOut = pendingFadeOut != null
                    ? pendingFadeOut
                    : (prev != null ? prev.lastAtmoFadeOut : 20);
        }
        digest = mixHash(digest, activeAtmo != null ? activeAtmo.hashCode() : 0L);
        digest = mixHash(digest, activeAtmo != null ? 1L : 0L);
        digest = mixHash(digest, atmoFadeIn);
        digest = mixHash(digest, atmoFadeOut);

        // 3. Decide whether state differs from last sent snapshot
        final boolean forced = forceSend || DIRTY_PLAYERS.remove(uuid);
        boolean changed = forced || prev == null
                || prev.dimension != level.dimension()
                || prev.structuralDigest != digest
                || prev.presetRevision != presetRev
                || prev.epoch != globalEpoch
                || prev.activeZoneCount != activeZones.size();

        if (!changed) {
            for (final ActiveZoneSnapshot z : activeZones) {
                final Float prevW = prev.edgeWeights.get(z.anchorPos());
                if (prevW == null || Math.abs(prevW - z.edgeWeight()) > EDGE_WEIGHT_EPSILON) {
                    changed = true;
                    break;
                }
            }
        }

        if (!changed) {
            return;
        }

        final Map<BlockPos, Float> edgeMap = activeZones.isEmpty()
                ? Map.of()
                : new HashMap<>(activeZones.size() * 2);
        for (final ActiveZoneSnapshot z : activeZones) {
            edgeMap.put(z.anchorPos(), z.edgeWeight());
        }
        final boolean isEmpty = activeZones.isEmpty() && activeLayers.isEmpty() && activeAtmo == null;
        LAST_SENT.put(uuid, new SentState(level.dimension(), digest, presetRev, globalEpoch,
                isEmpty, activeZones.size(), atmoFadeOut, edgeMap));
        PostFxNetwork.sendToPlayer(player, new S2CPlayerPostFxStatePacket(
                gameTime, activeZones, activeLayers, activeAtmo, atmoFadeIn, atmoFadeOut));
    }

    @Nullable
    private static PostFxPreset resolveLayerPreset(final VisualFieldConfig cfg,
                                                   final ZoneEffectLayer layer,
                                                   final int layerIndex,
                                                   final PostFxPresetSavedData presetData) {
        if (layerIndex == 0 && cfg.useInlinePreset() && cfg.inlinePreset() != null) {
            return cfg.inlinePreset();
        }
        return presetData.getPreset(layer.presetId());
    }

    /**
     * Resolves the nearest live matching anchor entity in {@code level} within {@code cfg.anchorRadius()}
     * blocks of {@code feet}. Supports {@code tag:<scoreboardTag>}, {@code team:<teamName>},
     * UUID ({@code uuid:<id>} or raw 36-char UUID), and case-insensitive online player username.
     *
     * @return squared distance to the nearest matching anchor entity, or {@link Double#POSITIVE_INFINITY}
     *         if no live matching entity is within {@code anchorRadius}.
     */
    private static double findNearestAnchorDistSq(final ServerLevel level,
                                                  final ServerPlayer player,
                                                  final Vec3 feet,
                                                  final VisualFieldConfig cfg) {
        return resolveAnchorDistSq(
                level, player, feet, cfg.anchorTarget(), cfg.anchorRadius(), cfg.affectAnchorSelf());
    }

    /**
     * Resolves the nearest live matching anchor entity in {@code level} within {@code radius} blocks
     * of {@code feet}. Supports:
     * <ul>
     *   <li>{@code tag:<scoreboardTag>} — players plus spatially bounded non-player entities</li>
     *   <li>{@code team:<teamName>} — players plus spatially bounded non-player entities on team</li>
     *   <li>{@code uuid:<id>} or raw 36-char UUID</li>
     *   <li>Case-insensitive online player username</li>
     * </ul>
     */
    private static double resolveAnchorDistSq(final ServerLevel level,
                                              final ServerPlayer player,
                                              final Vec3 feet,
                                              final String rawTarget,
                                              final double radius,
                                              final boolean affectSelf) {
        if (rawTarget == null || rawTarget.isEmpty() || !Double.isFinite(radius) || radius <= 0.0) {
            return Double.POSITIVE_INFINITY;
        }
        final String target = rawTarget.trim();
        if (target.isEmpty()) {
            return Double.POSITIVE_INFINITY;
        }
        final double radiusSq = radius * radius;
        double bestDistSq = Double.POSITIVE_INFINITY;

        if (target.regionMatches(true, 0, "tag:", 0, 4)) {
            final String tag = target.substring(4).trim();
            if (tag.isEmpty()) {
                return Double.POSITIVE_INFINITY;
            }
            for (final ServerPlayer sp : level.players()) {
                if (!isValidAnchorEntity(sp, player, affectSelf)) {
                    continue;
                }
                if (sp.getTags().contains(tag)) {
                    final double dSq = sp.position().distanceToSqr(feet);
                    if (dSq <= radiusSq && dSq < bestDistSq) {
                        bestDistSq = dSq;
                    }
                }
            }
            final AABB searchBox = new AABB(
                    feet.x - radius, feet.y - radius, feet.z - radius,
                    feet.x + radius, feet.y + radius, feet.z + radius);
            for (final Entity e : level.getEntities((Entity) null, searchBox,
                    ent -> !(ent instanceof ServerPlayer) && ent.getTags().contains(tag))) {
                if (!isValidAnchorEntity(e, player, affectSelf)) {
                    continue;
                }
                final double dSq = e.position().distanceToSqr(feet);
                if (dSq <= radiusSq && dSq < bestDistSq) {
                    bestDistSq = dSq;
                }
            }
            return bestDistSq;
        }

        if (target.regionMatches(true, 0, "team:", 0, 5)) {
            final String teamName = target.substring(5).trim();
            if (teamName.isEmpty()) {
                return Double.POSITIVE_INFINITY;
            }
            for (final ServerPlayer sp : level.players()) {
                if (!isValidAnchorEntity(sp, player, affectSelf)) {
                    continue;
                }
                final Team team = sp.getTeam();
                if (team != null && team.getName().equalsIgnoreCase(teamName)) {
                    final double dSq = sp.position().distanceToSqr(feet);
                    if (dSq <= radiusSq && dSq < bestDistSq) {
                        bestDistSq = dSq;
                    }
                }
            }
            final AABB searchBox = new AABB(
                    feet.x - radius, feet.y - radius, feet.z - radius,
                    feet.x + radius, feet.y + radius, feet.z + radius);
            for (final Entity e : level.getEntities((Entity) null, searchBox,
                    ent -> {
                        if (ent instanceof ServerPlayer) {
                            return false;
                        }
                        final Team t = ent.getTeam();
                        return t != null && t.getName().equalsIgnoreCase(teamName);
                    })) {
                if (!isValidAnchorEntity(e, player, affectSelf)) {
                    continue;
                }
                final double dSq = e.position().distanceToSqr(feet);
                if (dSq <= radiusSq && dSq < bestDistSq) {
                    bestDistSq = dSq;
                }
            }
            return bestDistSq;
        }

        final boolean explicitUuid = target.regionMatches(true, 0, "uuid:", 0, 5);
        final String uuidCandidate = explicitUuid ? target.substring(5).trim() : target;
        final UUID parsedUuid = tryParseUuid(uuidCandidate);
        if (parsedUuid != null) {
            final Entity byId = level.getEntity(parsedUuid);
            if (isValidAnchorEntity(byId, player, affectSelf)) {
                final double dSq = byId.position().distanceToSqr(feet);
                if (dSq <= radiusSq) {
                    return dSq;
                }
            }
            for (final ServerPlayer sp : level.players()) {
                if (sp.getUUID().equals(parsedUuid) && isValidAnchorEntity(sp, player, affectSelf)) {
                    final double dSq = sp.position().distanceToSqr(feet);
                    if (dSq <= radiusSq && dSq < bestDistSq) {
                        bestDistSq = dSq;
                    }
                }
            }
            if (explicitUuid || Double.isFinite(bestDistSq)) {
                return bestDistSq;
            }
        } else if (explicitUuid) {
            return Double.POSITIVE_INFINITY;
        }

        for (final ServerPlayer sp : level.players()) {
            if (!isValidAnchorEntity(sp, player, affectSelf)) {
                continue;
            }
            final String pName = sp.getGameProfile().getName();
            if (pName != null && pName.equalsIgnoreCase(target)) {
                final double dSq = sp.position().distanceToSqr(feet);
                if (dSq <= radiusSq && dSq < bestDistSq) {
                    bestDistSq = dSq;
                }
            }
        }
        return bestDistSq;
    }

    private static boolean isValidAnchorEntity(@Nullable final Entity entity,
                                               final ServerPlayer observer,
                                               final boolean affectAnchorSelf) {
        if (entity == null || !entity.isAlive() || entity.isRemoved()) {
            return false;
        }
        if (entity == observer && !affectAnchorSelf) {
            return false;
        }
        if (entity instanceof ServerPlayer sp && sp.isSpectator()) {
            return false;
        }
        return true;
    }

    @Nullable
    private static UUID tryParseUuid(final String raw) {
        if (raw == null || raw.length() != 36) {
            return null;
        }
        try {
            return UUID.fromString(raw);
        } catch (final IllegalArgumentException ignored) {
            return null;
        }
    }

    /**
     * Smoothly ramps proximity weight in {@code [0.05..1.0]} over the outer {@code featherBlocks}
     * shell of the anchor sphere {@code radius}.
     */
    private static float computeProximityEdgeWeight(final double distSq,
                                                    final float radius,
                                                    final float featherBlocks) {
        if (featherBlocks <= 0.001f) {
            return 1.0f;
        }
        final double effectiveFeather = Math.min((double) radius, (double) featherBlocks);
        if (effectiveFeather <= 0.001) {
            return 1.0f;
        }
        final double dist = Math.sqrt(Math.max(0.0, distSq));
        final double distFromEdge = Math.max(0.0, (double) radius - dist);
        if (distFromEdge >= effectiveFeather) {
            return 1.0f;
        }
        final float ratio = (float) (distFromEdge / effectiveFeather);
        return Math.max(0.05f, Math.min(1.0f, ratio));
    }

    /**
     * Computes horizontal spatial edge feather weight in {@code [0.05..1.0]} against the outer
     * horizontal boundary ({@code -X/+X/-Z/+Z}) of {@code zones}. Internal shared CSG faces where
     * another cuboid in {@code zones} lies {@code 0.05} blocks across the face are ignored so
     * standing on the floor or crossing internal CSG seams never dips {@code edgeWeight}.
     */
    private static float computeEdgeWeight(final ZoneSet zones, final Vec3 feet, final float featherBlocks) {
        if (featherBlocks <= 0.001f) {
            return 1.0f;
        }
        final double probe = 0.05;
        double bestDist = 0.0;
        for (final AmbientZone z : zones.zones()) {
            if (!z.contains(feet)) {
                continue;
            }
            final AABB b = z.box();
            final double dNegX = containsPoint(zones, b.minX - probe, feet.y, feet.z)
                    ? Double.POSITIVE_INFINITY : (feet.x - b.minX);
            final double dPosX = containsPoint(zones, b.maxX + probe, feet.y, feet.z)
                    ? Double.POSITIVE_INFINITY : (b.maxX - feet.x);
            final double dNegZ = containsPoint(zones, feet.x, feet.y, b.minZ - probe)
                    ? Double.POSITIVE_INFINITY : (feet.z - b.minZ);
            final double dPosZ = containsPoint(zones, feet.x, feet.y, b.maxZ + probe)
                    ? Double.POSITIVE_INFINITY : (b.maxZ - feet.z);
            final double minFace = Math.min(Math.min(dNegX, dPosX), Math.min(dNegZ, dPosZ));
            if (minFace > bestDist) {
                bestDist = minFace;
            }
        }
        if (bestDist >= (double) featherBlocks) {
            return 1.0f;
        }
        final float ratio = (float) (bestDist / (double) featherBlocks);
        return Math.max(0.05f, Math.min(1.0f, ratio));
    }

    private static boolean containsPoint(final ZoneSet zones, final double x, final double y, final double z) {
        for (final AmbientZone zone : zones.zones()) {
            if (zone.box().contains(x, y, z)) {
                return true;
            }
        }
        return false;
    }

    private static long mixHash(final long h, final long v) {
        return (h ^ v) * 1099511628211L;
    }

    // ------------------------------------------------------------------
    // Public Server API (Commands & Lifecycle)
    // ------------------------------------------------------------------

    /**
     * Applies or replaces a targeted {@link PlayerEffectLayer} on {@code player}.
     *
     * @return {@code true} if stored; {@code false} if the player already has
     *         {@value PlayerEffectLayer#MAX_LAYERS_PER_PLAYER} distinct layers and this ID is new.
     */
    public static boolean applyLayer(final ServerPlayer player, final PlayerEffectLayer layer) {
        if (player == null || player instanceof FakePlayer || layer == null) {
            return false;
        }
        final PlayerEffectLayer clean = layer.sanitized();
        final UUID uuid = player.getUUID();
        final Map<String, PlayerEffectLayer> map = PLAYER_LAYERS.computeIfAbsent(uuid, k -> new LinkedHashMap<>());
        if (!map.containsKey(clean.layerId()) && map.size() >= PlayerEffectLayer.MAX_LAYERS_PER_PLAYER) {
            return false;
        }
        map.put(clean.layerId(), clean);
        DIRTY_PLAYERS.add(uuid);
        syncPlayerNow(player);
        return true;
    }

    /**
     * Clears one named layer (or all layers when {@code layerId == null}) on {@code player}.
     * When {@code fadeOutTicks > 0}, layers transition smoothly into fade-out starting at the
     * current server tick rather than vanishing abruptly.
     *
     * @return number of layers affected.
     */
    public static int clearLayer(final ServerPlayer player, @Nullable final String layerId, final int fadeOutTicks) {
        if (player == null || player instanceof FakePlayer) {
            return 0;
        }
        final UUID uuid = player.getUUID();
        final Map<String, PlayerEffectLayer> map = PLAYER_LAYERS.get(uuid);
        if (map == null || map.isEmpty()) {
            return 0;
        }
        final int clampedFade = Math.max(0, Math.min(PlayerEffectLayer.MAX_FADE_TICKS, fadeOutTicks));
        final long now = player.serverLevel().getGameTime();
        int affected = 0;

        if (layerId == null || layerId.isEmpty() || "all".equalsIgnoreCase(layerId)) {
            if (clampedFade <= 0) {
                affected = map.size();
                PLAYER_LAYERS.remove(uuid);
            } else {
                final Iterator<Map.Entry<String, PlayerEffectLayer>> it = map.entrySet().iterator();
                while (it.hasNext()) {
                    final Map.Entry<String, PlayerEffectLayer> e = it.next();
                    final PlayerEffectLayer fading = beginFadeOut(e.getValue(), now, clampedFade);
                    if (fading == null) {
                        it.remove();
                    } else {
                        e.setValue(fading);
                    }
                    affected++;
                }
                if (map.isEmpty()) {
                    PLAYER_LAYERS.remove(uuid);
                }
            }
        } else {
            final String cleanId = PostFxPreset.sanitizeId(layerId);
            final PlayerEffectLayer existing = map.get(cleanId);
            if (existing != null) {
                if (clampedFade <= 0) {
                    map.remove(cleanId);
                    if (map.isEmpty()) {
                        PLAYER_LAYERS.remove(uuid);
                    }
                } else {
                    final PlayerEffectLayer fading = beginFadeOut(existing, now, clampedFade);
                    if (fading == null) {
                        map.remove(cleanId);
                        if (map.isEmpty()) {
                            PLAYER_LAYERS.remove(uuid);
                        }
                    } else {
                        map.put(cleanId, fading);
                    }
                }
                affected = 1;
            }
        }

        if (affected > 0) {
            DIRTY_PLAYERS.add(uuid);
            syncPlayerNow(player);
        }
        return affected;
    }

    @Nullable
    private static PlayerEffectLayer beginFadeOut(final PlayerEffectLayer layer, final long now, final int fadeOutTicks) {
        final float curStrength = layer.evaluateEnvelope(now);
        if (curStrength <= 0.0001f) {
            return null;
        }
        return new PlayerEffectLayer(
                layer.layerId(),
                layer.preset(),
                layer.priority(),
                curStrength,
                0,
                0,
                fadeOutTicks,
                now
        ).sanitized();
    }

    /**
     * Applies or replaces a targeted per-player {@link WorldAtmosphereConfig} override (highest
     * priority over any Visual Field zone atmosphere). Passing {@code null} delegates to
     * {@link #clearAtmosphere(ServerPlayer, int)}. A non-null INACTIVE config (e.g. astro sky
     * explicitly disabled via {@code /fm env astro <targets> false}) is kept as an explicit
     * suppression override so the client does not fall back to its default-on astro sky.
     */
    public static void applyAtmosphere(final ServerPlayer player,
                                       @Nullable final WorldAtmosphereConfig config,
                                       final int durationTicks,
                                       final int fadeIn,
                                       final int fadeOut) {
        if (player == null || player instanceof FakePlayer) {
            return;
        }
        if (config == null) {
            clearAtmosphere(player, fadeOut);
            return;
        }
        final WorldAtmosphereConfig clean = config.sanitized();
        final int cleanDur = durationTicks < 0
                ? -1
                : Math.max(1, Math.min(PlayerEffectLayer.MAX_DURATION_TICKS, durationTicks));
        final int cleanIn = Math.max(0, Math.min(VisualFieldConfig.MAX_FADE_TICKS, fadeIn));
        final int cleanOut = Math.max(0, Math.min(VisualFieldConfig.MAX_FADE_TICKS, fadeOut));
        final UUID uuid = player.getUUID();
        final long now = player.serverLevel().getGameTime();
        PLAYER_ATMOSPHERES.put(uuid, new PlayerAtmosphereOverride(clean, now, cleanDur, cleanIn, cleanOut));
        PENDING_ATMO_FADEOUT.remove(uuid);
        DIRTY_PLAYERS.add(uuid);
        syncPlayerNow(player);
    }

    /**
     * Clears any targeted per-player atmosphere override on {@code player}, fading out over
     * {@code fadeOut} ticks (or falling back to any active Visual Field zone atmosphere).
     *
     * @return {@code true} if a targeted atmosphere override was active and removed.
     */
    public static boolean clearAtmosphere(final ServerPlayer player, final int fadeOut) {
        if (player == null || player instanceof FakePlayer) {
            return false;
        }
        final UUID uuid = player.getUUID();
        final PlayerAtmosphereOverride removed = PLAYER_ATMOSPHERES.remove(uuid);
        if (removed == null) {
            return false; // W4: avoid per-tick packet spam when no override exists
        }
        final int cleanOut = Math.max(0, Math.min(VisualFieldConfig.MAX_FADE_TICKS, fadeOut));
        PENDING_ATMO_FADEOUT.put(uuid, cleanOut);
        DIRTY_PLAYERS.add(uuid);
        syncPlayerNow(player);
        return true;
    }

    /** Returns the player's currently active targeted atmosphere override, or {@code null} if none. */
    @Nullable
    public static WorldAtmosphereConfig getPlayerAtmosphere(final UUID playerId) {
        final PlayerAtmosphereOverride ov = PLAYER_ATMOSPHERES.get(playerId);
        return ov != null ? ov.config() : null;
    }

    public static int totalActivePlayerAtmospheres() {
        return PLAYER_ATMOSPHERES.size();
    }

    public static void invalidatePlayer(final UUID playerId) {
        if (playerId != null) {
            DIRTY_PLAYERS.add(playerId);
        }
    }

    public static void invalidateAll() {
        globalEpoch++;
    }

    public static int getActiveLayerCount(final UUID playerId) {
        final Map<String, PlayerEffectLayer> map = PLAYER_LAYERS.get(playerId);
        return map == null ? 0 : map.size();
    }

    public static int totalActivePlayerLayers() {
        int sum = 0;
        for (final Map<String, PlayerEffectLayer> map : PLAYER_LAYERS.values()) {
            sum += map.size();
        }
        return sum;
    }

    public static void onPlayerLogout(final UUID playerId) {
        PLAYER_LAYERS.remove(playerId);
        PLAYER_ATMOSPHERES.remove(playerId);
        PENDING_ATMO_FADEOUT.remove(playerId);
        LAST_SENT.remove(playerId);
        DIRTY_PLAYERS.remove(playerId);
    }

    public static void clearAll() {
        PLAYER_LAYERS.clear();
        PLAYER_ATMOSPHERES.clear();
        PENDING_ATMO_FADEOUT.clear();
        LAST_SENT.clear();
        DIRTY_PLAYERS.clear();
        globalEpoch++;
    }
}
