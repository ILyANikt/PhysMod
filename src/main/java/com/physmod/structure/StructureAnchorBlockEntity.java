package com.physmod.structure;

import com.physmod.PhysMod;
import com.physmod.lights.data.LightSavedData;
import com.physmod.lights.model.LightAnchorType;
import com.physmod.lights.model.LightData;
import com.physmod.lights.model.LightKeyframe;
import com.physmod.lights.network.LightNetwork;
import com.physmod.lights.network.S2CLightRemovePacket;
import com.physmod.lights.network.S2CLightUpsertPacket;
import com.physmod.loot.entity.LootSpotEntity;
import com.physmod.mapgen.model.TemplateRole;
import com.physmod.registry.ModBlockEntities;
import com.physmod.registry.ModEntities;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.protocol.game.ClientboundBlockEntityDataPacket;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Mirror;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;
import org.joml.Vector3f;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.UUID;

/**
 * Persistent template anchor storing relative positions, orientations, and full NBT snapshots of
 * bound {@link LootSpotEntity} instances and {@link LightData} lights.
 *
 * <p>When a structure containing this block is copied, pasted, or rotated (WorldEdit {@code //copy},
 * {@code //paste}, {@code //rotate}, vanilla {@code /clone}, Structure Block, or the future 3D
 * procedural map generator), {@link #serverTick} detects that {@code worldPosition != originPos},
 * {@code originDim} changed (cross-dimension paste at identical XYZ), or horizontal facing rotated,
 * rotates every relative offset &amp; yaw by the horizontal {@link Direction} delta (0/90/180/270°
 * rotations around +Y; not mirror reflections), spawns fresh independent Loot Spots and Custom
 * Lights at the new coordinates, and updates {@code originPos}/{@code originDim} so chunk reloads
 * never duplicate them. Removing the anchor block cleanly removes all bound Loot Spots and Custom
 * Lights spawned for this instance.
 *
 * <p>Mapgen 13.1: the anchor additionally carries generator metadata — {@link AnchorRole},
 * composite multi-box bounds ({@link #getBoundsBoxes()}), typed {@link Connector} records, a
 * landmark name, an optional capture zone group ({@link #getZoneGroup()}, "" = unset), the
 * generation template type ({@link #getTemplateRole()}, default ROOM) and the last
 * captured template link ({@link #getCapturedTemplateId()}, set by {@code MapgenCapture.captureAnchor}). The loot/light transfer pipeline above is unchanged (regression-safe); the new
 * metadata is synced to clients as visual-only data via {@link #getUpdateTag()} and is
 * rotated/rebased together with the bindings on copy/paste/rotate (M1, v0.1.44 audit — see
 * {@link #transformMetadata}), including metadata-only anchors without any bindings.
 */
public class StructureAnchorBlockEntity extends BlockEntity {

    public static final int MAX_ENTRIES_PER_KIND = 16;
    public static final double MAX_BIND_RADIUS = 64.0d;
    private static final int SYNC_INTERVAL_TICKS = 40;

    // --- Mapgen 13.1 anchor v2 metadata caps (role / multi-box bounds / connectors / landmark) ---
    public static final int MAX_BOUNDS_BOXES = 64;
    public static final int MAX_CONNECTORS = 32;
    /** Maximum per-axis span of a single bounds box (blocks). */
    public static final double MAX_BOX_SPAN = 1024.0d;
    /** Maximum absolute connector offset from the anchor center (blocks). */
    public static final double MAX_CONNECTOR_OFFSET = 1024.0d;
    public static final int MAX_NAME_LEN = 64;
    /** Free-rolling joint: the graph solver may rotate the attached structure around the connector axis. */
    public static final int JOINT_ROLLABLE = 0;
    /** Aligned joint: attached structure must keep its orientation relative to the connector. */
    public static final int JOINT_ALIGNED = 1;

    /**
     * Connector record stored on the anchor (mapgen 13.1): a typed socket at a relative offset,
     * referencing a target structure/landmark at join time. Mutable for the editor GUI;
     * {@link #sanitized()} produces a validated defensive copy.
     */
    public static final class Connector {
        /** Sensible basic default so freshly added / legacy-empty connectors can dock (root-cause fix). */
        public static final String DEFAULT_TYPE = "room_door";
        /** Maximum length of the optional socket tag (mapgen 13.9). */
        public static final int MAX_SOCKET_TAG_LEN = 32;

        public double relOffsetX;
        public double relOffsetY;
        public double relOffsetZ;
        /** {@link Direction} ordinal (0=DOWN, 1=UP, 2=NORTH, 3=SOUTH, 4=WEST, 5=EAST). */
        public int direction = Direction.NORTH.ordinal();
        public String connectorType = DEFAULT_TYPE;
        public String zoneGroup = "";
        public int joint = JOINT_ROLLABLE;
        @Nullable
        public String targetRef;
        /** Optional socket tag ({@code ""} = unset, normalized to {@code [a-z0-9_.-]}, ≤32 chars). */
        public String tag = "";

        public Connector copy() {
            final Connector c = new Connector();
            c.relOffsetX = this.relOffsetX;
            c.relOffsetY = this.relOffsetY;
            c.relOffsetZ = this.relOffsetZ;
            c.direction = this.direction;
            c.connectorType = this.connectorType;
            c.zoneGroup = this.zoneGroup;
            c.joint = this.joint;
            c.targetRef = this.targetRef;
            c.tag = this.tag;
            return c;
        }

        /** Validated defensive copy: finite clamped offsets, direction 0-5, joint 0/1, trimmed strings. */
        public Connector sanitized() {
            final Connector c = new Connector();
            c.relOffsetX = clampConnectorOffset(this.relOffsetX);
            c.relOffsetY = clampConnectorOffset(this.relOffsetY);
            c.relOffsetZ = clampConnectorOffset(this.relOffsetZ);
            c.direction = Mth.clamp(this.direction, 0, 5);
            c.connectorType = cleanName(this.connectorType);
            if (c.connectorType.isEmpty()) {
                c.connectorType = DEFAULT_TYPE; // empty types never match in ConnectorMatcher — default instead
            }
            c.zoneGroup = cleanName(this.zoneGroup);
            c.joint = this.joint == JOINT_ALIGNED ? JOINT_ALIGNED : JOINT_ROLLABLE;
            c.targetRef = this.targetRef == null || this.targetRef.isBlank() ? null : cleanName(this.targetRef);
            c.tag = com.physmod.mapgen.model.TemplateConnector.cleanTag(this.tag);
            return c;
        }

        public CompoundTag toTag() {
            final CompoundTag t = new CompoundTag();
            t.putDouble("RelX", this.relOffsetX);
            t.putDouble("RelY", this.relOffsetY);
            t.putDouble("RelZ", this.relOffsetZ);
            t.putInt("Direction", this.direction);
            t.putString("Type", this.connectorType == null ? "" : this.connectorType);
            t.putString("Zone", this.zoneGroup == null ? "" : this.zoneGroup);
            t.putInt("Joint", this.joint);
            if (this.targetRef != null) {
                t.putString("Target", this.targetRef);
            }
            if (this.tag != null && !this.tag.isEmpty()) {
                t.putString("Tag", this.tag);
            }
            return t;
        }

        public static Connector fromTag(final CompoundTag t) {
            final Connector c = new Connector();
            c.relOffsetX = t.getDouble("RelX");
            c.relOffsetY = t.getDouble("RelY");
            c.relOffsetZ = t.getDouble("RelZ");
            c.direction = t.getInt("Direction");
            c.connectorType = t.getString("Type");
            c.zoneGroup = t.getString("Zone");
            c.joint = t.getInt("Joint");
            c.targetRef = t.contains("Target", Tag.TAG_STRING) ? t.getString("Target") : null;
            c.tag = t.contains("Tag", Tag.TAG_STRING) ? t.getString("Tag") : "";
            return c.sanitized();
        }

        public void toBuf(final FriendlyByteBuf buf) {
            buf.writeDouble(this.relOffsetX);
            buf.writeDouble(this.relOffsetY);
            buf.writeDouble(this.relOffsetZ);
            buf.writeByte(this.direction);
            buf.writeUtf(this.connectorType == null ? "" : this.connectorType, MAX_NAME_LEN);
            buf.writeUtf(this.zoneGroup == null ? "" : this.zoneGroup, MAX_NAME_LEN);
            buf.writeByte(this.joint);
            buf.writeBoolean(this.targetRef != null);
            if (this.targetRef != null) {
                buf.writeUtf(this.targetRef, MAX_NAME_LEN);
            }
        }

        public static Connector fromBuf(final FriendlyByteBuf buf) {
            final Connector c = new Connector();
            c.relOffsetX = buf.readDouble();
            c.relOffsetY = buf.readDouble();
            c.relOffsetZ = buf.readDouble();
            c.direction = buf.readByte();
            c.connectorType = buf.readUtf(MAX_NAME_LEN);
            c.zoneGroup = buf.readUtf(MAX_NAME_LEN);
            c.joint = buf.readByte();
            c.targetRef = buf.readBoolean() ? buf.readUtf(MAX_NAME_LEN) : null;
            return c;
        }
    }

    private static final class LootBinding {
        double relX;
        double relY;
        double relZ;
        float relYaw;
        float pitch;
        float roll;
        CompoundTag spotNbt = new CompoundTag();
        @Nullable
        UUID boundUuid;
    }

    private static final class LightBinding {
        double relX;
        double relY;
        double relZ;
        float relYaw;
        float pitch;
        float roll;
        CompoundTag lightNbt = new CompoundTag();
        String boundLightId = "";
    }

    @Nullable
    private BlockPos originPos;
    private String originDim = "";
    /** NBT key for one-shot mapgen rotation steps (0-3 CW) pending materialization; cleared on apply. */
    public static final String TAG_PENDING_MAPGEN_ROT = "PendingMapgenRot";
    /** NBT key for one-shot mapgen {@link Mirror} name pending materialization; cleared on apply. */
    public static final String TAG_PENDING_MAPGEN_MIRROR = "PendingMapgenMirror";

    private int savedFacing = Direction.NORTH.get2DDataValue();
    /** Pending one-shot mapgen transform stamped by {@code MapgenStateProcessor}; null/(-1) when none. */
    private int pendingMapgenRot = -1;
    @Nullable
    private Mirror pendingMapgenMirror = null;
    private final List<LootBinding> lootBindings = new ArrayList<>();
    private final List<LightBinding> lightBindings = new ArrayList<>();
    private int tickCounter;

    // --- Mapgen 13.1 anchor v2 metadata (legacy-safe: missing NBT → ROOT / empty / "") ---
    private AnchorRole role = AnchorRole.ROOT;
    private final List<AABB> boundsBoxes = new ArrayList<>();
    private final List<Connector> connectors = new ArrayList<>();
    private String landmarkName = "";
    /** Anchor-level capture zone group; "" = unset (derive from connectors / config default). */
    private String zoneGroup = "";
    /** Generation template type (growable kind), independent of the anchor role; default ROOM. */
    private TemplateRole templateRole = TemplateRole.ROOM;
    /** Library template id of the last successful {@code MapgenCapture.captureAnchor}; "" = never captured. */
    private String capturedTemplateId = "";
    /** Anchor FACING (2D data value) at capture time; -1 = unknown. Rotation since capture = current - this. */
    private int capturedFacing = -1;

    public StructureAnchorBlockEntity(final BlockPos pos, final BlockState state) {
        super(ModBlockEntities.STRUCTURE_ANCHOR.get(), pos, state);
        this.savedFacing = facingOf(state);
    }

    private static int facingOf(final BlockState state) {
        return state.hasProperty(StructureAnchorBlock.FACING)
                ? state.getValue(StructureAnchorBlock.FACING).get2DDataValue()
                : Direction.NORTH.get2DDataValue();
    }

    // ------------------------------------------------------------------
    // Bind / Unbind API (server thread)
    // ------------------------------------------------------------------

    public boolean bindLootSpot(final ServerLevel level, final LootSpotEntity spot) {
        if (spot == null || !spot.isAlive()) {
            return false;
        }
        final BlockPos anchorPos = this.worldPosition;
        final int curFacing = facingOf(getBlockState());
        this.originPos = anchorPos.immutable();
        this.originDim = level.dimension().location().toString();
        this.savedFacing = curFacing;

        LootBinding existing = null;
        for (final LootBinding b : this.lootBindings) {
            if (spot.getUUID().equals(b.boundUuid)) {
                existing = b;
                break;
            }
        }
        if (existing == null) {
            if (this.lootBindings.size() >= MAX_ENTRIES_PER_KIND) {
                return false;
            }
            existing = new LootBinding();
            this.lootBindings.add(existing);
        }
        this.pendingMapgenMirror = null;
        this.pendingMapgenRot = -1;
        captureLootInto(existing, spot, anchorPos);
        setChanged();
        return true;
    }

    public boolean unbindLootSpot(final UUID spotUuid) {
        boolean removed = false;
        final Iterator<LootBinding> it = this.lootBindings.iterator();
        while (it.hasNext()) {
            if (spotUuid.equals(it.next().boundUuid)) {
                it.remove();
                removed = true;
            }
        }
        if (removed) {
            setChanged();
        }
        return removed;
    }

    public boolean bindLight(final ServerLevel level, final LightData light) {
        if (light == null || light.anchorType() != LightAnchorType.STATIC) {
            return false;
        }
        final BlockPos anchorPos = this.worldPosition;
        final int curFacing = facingOf(getBlockState());
        this.originPos = anchorPos.immutable();
        this.originDim = level.dimension().location().toString();
        this.savedFacing = curFacing;

        LightBinding existing = null;
        for (final LightBinding b : this.lightBindings) {
            if (light.id().equalsIgnoreCase(b.boundLightId)) {
                existing = b;
                break;
            }
        }
        if (existing == null) {
            if (this.lightBindings.size() >= MAX_ENTRIES_PER_KIND) {
                return false;
            }
            existing = new LightBinding();
            this.lightBindings.add(existing);
        }
        this.pendingMapgenMirror = null;
        this.pendingMapgenRot = -1;
        captureLightInto(existing, light, anchorPos);
        setChanged();
        return true;
    }

    public boolean unbindLight(final String lightId) {
        boolean removed = false;
        final Iterator<LightBinding> it = this.lightBindings.iterator();
        while (it.hasNext()) {
            if (lightId.equalsIgnoreCase(it.next().boundLightId)) {
                it.remove();
                removed = true;
            }
        }
        if (removed) {
            setChanged();
        }
        return removed;
    }

    public boolean isEmpty() {
        return this.lootBindings.isEmpty() && this.lightBindings.isEmpty();
    }

    public int getLootBindingCount() {
        return this.lootBindings.size();
    }

    public int getLightBindingCount() {
        return this.lightBindings.size();
    }

    // ------------------------------------------------------------------
    // Server tick: clone-detection on WorldEdit //paste //rotate /clone
    // & periodic template refresh
    // ------------------------------------------------------------------

    public static void serverTick(final Level level, final BlockPos pos, final BlockState state,
                                  final StructureAnchorBlockEntity be) {
        if (!(level instanceof ServerLevel sl)) {
            return;
        }
        // M1 (v0.1.44 audit): metadata-only anchors (bounds boxes / connectors / non-ROOT role /
        // landmark name, but no loot/light bindings) must ALSO participate in clone detection —
        // otherwise copied/pasted/rotated metadata silently keeps stale world-space coordinates.
        final boolean hasMetadata = !be.boundsBoxes.isEmpty() || !be.connectors.isEmpty()
                || be.role != AnchorRole.ROOT || !be.landmarkName.isEmpty() || !be.zoneGroup.isEmpty()
                || !be.capturedTemplateId.isEmpty() || be.templateRole != TemplateRole.ROOM;
        if (be.lootBindings.isEmpty() && be.lightBindings.isEmpty() && !hasMetadata) {
            if (be.pendingMapgenMirror != null || be.pendingMapgenRot >= 0) {
                be.pendingMapgenMirror = null;
                be.pendingMapgenRot = -1;
                be.setChanged();
            }
            return;
        }
        final int curFacing = facingOf(state);
        final String curDim = sl.dimension().location().toString();
        final boolean dimChanged = !be.originDim.isEmpty() && !be.originDim.equals(curDim);
        final boolean moved = be.originPos == null || !be.originPos.equals(pos) || dimChanged;
        final boolean rotated = curFacing != be.savedFacing;

        final boolean hasPendingMapgen = be.pendingMapgenMirror != null || be.pendingMapgenRot >= 0;
        if (moved || rotated || hasPendingMapgen) {
            be.materializeCopy(sl, pos, curFacing, moved);
            return;
        }
        if (be.originDim.isEmpty()) {
            be.originDim = curDim;
            be.setChanged();
        }

        if (++be.tickCounter >= SYNC_INTERVAL_TICKS) {
            be.tickCounter = 0;
            be.refreshTemplatesFromLive(sl, pos);
        }
    }

    /**
     * Triggered when this block entity appears at a new position or dimension (WorldEdit paste,
     * {@code /clone}, Structure Block, or procedural map generation) or was rotated in-place.
     */
    private void materializeCopy(final ServerLevel level, final BlockPos pos,
                                 final int curFacing, final boolean moved) {
        // W1: snapshot old origin/facing and pending mapgen transform, and commit the new anchor
        // state BEFORE spawning so a partial failure in one binding can never re-trigger
        // materialization (or double-apply mirror/rotation) on the next tick or reload.
        final BlockPos oldOrigin = this.originPos;
        final int oldFacing = this.savedFacing;
        final Mirror mirror = this.pendingMapgenMirror != null ? this.pendingMapgenMirror : Mirror.NONE;
        final int rotSteps = this.pendingMapgenRot >= 0 ? (this.pendingMapgenRot & 3) : ((curFacing - oldFacing) & 3);
        this.pendingMapgenMirror = null;
        this.pendingMapgenRot = -1;
        final String dim = level.dimension().location().toString();
        this.originPos = pos.immutable();
        this.savedFacing = curFacing;
        this.originDim = dim;
        setChanged();

        final float rotDeg = rotSteps * 90.0f;
        final double cx = pos.getX() + 0.5d;
        final double cy = pos.getY() + 0.5d;
        final double cz = pos.getZ() + 0.5d;

        // 0) Mapgen 13.1 metadata (M1, v0.1.44 audit): bounds boxes + connectors follow the same
        // copy/paste/rotate/mirror transform as the bindings.
        transformMetadata(oldOrigin, pos, cx, cy, cz, rotSteps, mirror);

        // 1) Loot spots (B1: LootSpotRenderer uses CCW Axis.YP.rotationDegrees(rot.x), so CW structure rotation subtracts rotDeg)
        for (final LootBinding b : this.lootBindings) {
            try {
                final double[] rOff = StructureTransform.transformOffset(b.relX, b.relY, b.relZ, rotSteps, mirror);
                b.relX = rOff[0];
                b.relZ = rOff[2];
                b.relYaw = StructureTransform.rotateLootYaw(StructureTransform.mirrorYaw(b.relYaw, mirror), rotSteps);

                final double wx = cx + b.relX;
                final double wy = cy + b.relY;
                final double wz = cz + b.relZ;

                if (!moved && b.boundUuid != null && level.getEntity(b.boundUuid) instanceof LootSpotEntity live) {
                    // S4: teleportTo updates xo/yo/zo & client tracking cleanly on in-place rotation
                    live.teleportTo(wx, wy, wz);
                    live.setRotation(b.relYaw, b.pitch, b.roll);
                    captureLootInto(b, live, pos);
                    continue;
                }

                // Copied/pasted into new position: spawn a fresh independent LootSpotEntity
                final LootSpotEntity created = ModEntities.LOOT_SPOT.get().create(level);
                if (created == null) {
                    continue;
                }
                final CompoundTag copyNbt = b.spotNbt.copy();
                copyNbt.remove("UUID");
                copyNbt.remove("Pos");
                copyNbt.remove("SpotId"); // generate fresh unique id
                stripShipPoseTags(copyNbt);
                created.load(copyNbt);
                created.setPos(wx, wy, wz);
                created.setRotation(b.relYaw, b.pitch, b.roll);
                level.addFreshEntity(created);
                if (!created.isSpotActive() && !created.isManualRespawn()) {
                    created.rollAndActivate(level);
                }
                b.boundUuid = created.getUUID();
                captureLootInto(b, created, pos);
            } catch (final Exception e) {
                PhysMod.LOGGER.warn("[StructureAnchor] Failed to materialize loot binding at {}: {}",
                        pos.toShortString(), e.toString());
            }
        }

        // 2) Custom Lights (Minecraft CW yaw: CW structure rotation adds rotDeg)
        final LightSavedData lightData = LightSavedData.get(level);
        for (final LightBinding b : this.lightBindings) {
            try {
                final double[] rOff = StructureTransform.transformOffset(b.relX, b.relY, b.relZ, rotSteps, mirror);
                b.relX = rOff[0];
                b.relZ = rOff[2];
                b.relYaw = StructureTransform.rotateLightYaw(StructureTransform.mirrorYaw(b.relYaw, mirror), rotSteps);

                final double wx = cx + b.relX;
                final double wy = cy + b.relY;
                final double wz = cz + b.relZ;

                final LightData template = LightData.fromTag(b.lightNbt);
                final List<LightKeyframe> rotatedKfs = rotateKeyframes(template, oldOrigin, pos, rotSteps, rotDeg, mirror);

                final String targetId;
                if (!moved && !b.boundLightId.isEmpty() && lightData.get(b.boundLightId) != null) {
                    targetId = b.boundLightId;
                } else {
                    targetId = allocateUniqueLightId(lightData, template.id());
                }
                if (targetId == null) {
                    continue;
                }
                final LightData materialized = template.toBuilder()
                        .id(targetId)
                        .dimension(dim)
                        .anchorType(LightAnchorType.STATIC)
                        .shipId(-1L)
                        .pos(wx, wy, wz)
                        .rotation(b.relYaw, b.pitch, b.roll)
                        .keyframes(rotatedKfs)
                        .build();
                if (lightData.upsert(materialized)) {
                    LightNetwork.sendToDimension(level, new S2CLightUpsertPacket(materialized));
                    b.boundLightId = materialized.id();
                    captureLightInto(b, materialized, pos);
                }
            } catch (final Exception e) {
                PhysMod.LOGGER.warn("[StructureAnchor] Failed to materialize light binding at {}: {}",
                        pos.toShortString(), e.toString());
            }
        }

        setChanged();
        PhysMod.LOGGER.debug("[StructureAnchor] Materialized at {} (rot={} deg): {} loot, {} lights, {} boxes, {} connectors",
                pos.toShortString(), (int) rotDeg, this.lootBindings.size(), this.lightBindings.size(),
                this.boundsBoxes.size(), this.connectors.size());
    }

    /**
     * M1 (v0.1.44 audit): transforms the mapgen metadata on copy/paste/rotate via
     * {@link StructureTransform} (previously unused for metadata).
     *
     * <ul>
     *   <li>{@code boundsBoxes} are <b>world-space</b> AABBs: rotate around the OLD anchor center
     *       (mirror first, then CW rotation), then rebase by the old→new origin delta. For an
     *       in-place rotation the delta is zero; for a moved copy the boxes land at the same
     *       relative position around the new anchor.</li>
     *   <li>{@code connectors} carry <b>anchor-relative</b> offsets: rotation only (no rebase),
     *       plus the matching {@link Direction} rotation.</li>
     * </ul>
     *
     * <p>No mirror is stored on the anchor ({@code StructureAnchorBlock#mirror} maps mirrors onto
     * FACING rotation), so {@link Mirror#NONE} is used. 90° steps keep boxes axis-aligned and
     * span-preserving, so {@link #isValidBoundsBox} invariants survive the transform.
     */
    private void transformMetadata(@Nullable final BlockPos oldOrigin, final BlockPos pos,
                                   final double cx, final double cy, final double cz,
                                   final int rotSteps, final Mirror mirror) {
        if (this.boundsBoxes.isEmpty() && this.connectors.isEmpty()) {
            return;
        }
        try {
            // Metadata-only anchors materialize once with oldOrigin == null (first tick after
            // placement/paste): the constructor already saved the pasted facing, so rotSteps is 0
            // and the transform degenerates to the identity — no stale-coordinate corruption.
            final Vec3 oldCenter = oldOrigin != null ? Vec3.atCenterOf(oldOrigin) : new Vec3(cx, cy, cz);
            final double shiftX = cx - oldCenter.x;
            final double shiftY = cy - oldCenter.y;
            final double shiftZ = cz - oldCenter.z;
            for (int i = 0; i < this.boundsBoxes.size(); i++) {
                final AABB rotated = StructureTransform.transformAABB(
                        this.boundsBoxes.get(i), oldCenter, rotSteps, mirror);
                this.boundsBoxes.set(i, rotated.move(shiftX, shiftY, shiftZ));
            }
            for (final Connector c : this.connectors) {
                final double[] t = StructureTransform.transformOffset(
                        c.relOffsetX, c.relOffsetY, c.relOffsetZ, rotSteps, mirror);
                c.relOffsetX = t[0];
                c.relOffsetY = t[1];
                c.relOffsetZ = t[2];
                c.direction = StructureTransform.transformDirection(
                        Direction.from3DDataValue(Mth.clamp(c.direction, 0, 5)), rotSteps, mirror).ordinal();
            }
        } catch (final Exception e) {
            PhysMod.LOGGER.warn("[StructureAnchor] Failed to transform anchor metadata at {}: {}",
                    pos.toShortString(), e.toString());
        }
    }

    /** Keeps stored NBT templates fresh if the mapmaker edited bound loot spots or lights in-world. */
    private void refreshTemplatesFromLive(final ServerLevel level, final BlockPos pos) {
        boolean changed = false;
        for (final LootBinding b : this.lootBindings) {
            if (b.boundUuid != null && level.getEntity(b.boundUuid) instanceof LootSpotEntity live && live.isAlive()) {
                captureLootInto(b, live, pos);
                changed = true;
            }
        }
        final LightSavedData lights = LightSavedData.get(level);
        for (final LightBinding b : this.lightBindings) {
            if (!b.boundLightId.isEmpty()) {
                final LightData live = lights.get(b.boundLightId);
                if (live != null && live.anchorType() == LightAnchorType.STATIC) {
                    captureLightInto(b, live, pos);
                    changed = true;
                }
            }
        }
        if (changed) {
            setChanged();
        }
    }

    /** Called on real block removal (break, {@code //set 0}, map regeneration): removes bound objects. */
    void onAnchorRemoved(final ServerLevel level) {
        // Only remove live objects owned by THIS exact anchor coordinate & dimension (never touch another copy!)
        final String curDim = level.dimension().location().toString();
        if (this.originPos == null || !this.originPos.equals(this.worldPosition)
                || (!this.originDim.isEmpty() && !this.originDim.equals(curDim))) {
            return;
        }
        for (final LootBinding b : this.lootBindings) {
            if (b.boundUuid != null) {
                final Entity e = level.getEntity(b.boundUuid);
                if (e instanceof LootSpotEntity spot && spot.isAlive()) {
                    spot.discard();
                }
            }
        }
        final LightSavedData lights = LightSavedData.get(level);
        for (final LightBinding b : this.lightBindings) {
            if (!b.boundLightId.isEmpty()) {
                final LightData removed = lights.remove(b.boundLightId);
                if (removed != null) {
                    LightNetwork.sendToDimension(level, new S2CLightRemovePacket(removed.id()));
                }
            }
        }
    }

    // ------------------------------------------------------------------
    // Static world-level bind / unbind helpers (for commands & editor GUI)
    // ------------------------------------------------------------------

    /** Outcome of a bind attempt: status + the bound anchor position (non-null iff {@link BindStatus#OK}). */
    public record BindResult(BindStatus status, @Nullable BlockPos anchorPos) {

        public static BindResult ok(final BlockPos pos) {
            return new BindResult(BindStatus.OK, pos);
        }

        public static BindResult fail(final BindStatus status) {
            return new BindResult(status, null);
        }

        public boolean ok() {
            return this.status == BindStatus.OK && this.anchorPos != null;
        }

        /** Translatable user-feedback key for the failure reason (generic fallback key for OK). */
        public String failureKey() {
            return switch (this.status) {
                case NO_CONTAINING_ZONE -> "command.frontmine.structure_anchor.bind_no_zone";
                case NOT_STATIC -> "command.frontmine.structure_anchor.bind_not_static";
                case FULL -> "command.frontmine.structure_anchor.bind_full";
                case OUT_OF_RADIUS -> "command.frontmine.structure_anchor.bind_radius";
                case OCCUPIED -> "command.frontmine.structure_anchor.bind_occupied";
                case OK -> "command.frontmine.structure_anchor.bind_failed";
            };
        }
    }

    public enum BindStatus {
        OK,
        /** Auto path: no existing anchor's bounds zone contains the point (no auto-create, no nearest fallback). */
        NO_CONTAINING_ZONE,
        /** Light is not {@link LightAnchorType#STATIC}. */
        NOT_STATIC,
        /** Anchor reached {@link StructureAnchorBlockEntity#MAX_ENTRIES_PER_KIND} for this kind and the object is not already bound. */
        FULL,
        /** Explicit position farther than {@link StructureAnchorBlockEntity#MAX_BIND_RADIUS} from the loot spot/light. */
        OUT_OF_RADIUS,
        /** Explicit position occupied by a solid/non-replaceable block (or chunk unloaded). */
        OCCUPIED
    }

    /**
     * Binds {@code spot} to a Structure Anchor.
     *
     * <p><b>Auto path ({@code requestedPos == null}, playtest fix):</b> binds to the EXISTING
     * anchor whose composite bounds zone CONTAINS the spot ({@link #findAnchorContaining}). The
     * anchor block itself may stand outside its own bounds (e.g. 1 block beyond the zone
     * boundary) — bounds are generation metadata, not a bind constraint. Nothing is auto-created
     * and no "nearest anchor" fallback happens: when no zone contains the spot the result is
     * {@link BindStatus#NO_CONTAINING_ZONE} so callers can give clear feedback.
     *
     * <p><b>Explicit path ({@code requestedPos != null}):</b> legacy behavior unchanged —
     * places/reuses an anchor at the requested position ({@link #ensureAnchorAt}) within
     * {@link #MAX_BIND_RADIUS}.
     */
    public static BindResult bindLootSpotAt(final ServerLevel level, final LootSpotEntity spot,
                                            @Nullable final BlockPos requestedPos) {
        if (requestedPos == null) {
            final StructureAnchorBlockEntity be = findAnchorContaining(level, spot.getX(), spot.getY(), spot.getZ());
            if (be == null) {
                return BindResult.fail(BindStatus.NO_CONTAINING_ZONE);
            }
            return be.bindLootSpot(level, spot)
                    ? BindResult.ok(be.getBlockPos())
                    : BindResult.fail(BindStatus.FULL);
        }
        final BlockPos pos = requestedPos.immutable();
        if (!isWithinBindRadius(spot.getX(), spot.getY(), spot.getZ(), pos)) {
            return BindResult.fail(BindStatus.OUT_OF_RADIUS);
        }
        final StructureAnchorBlockEntity be = ensureAnchorAt(level, pos);
        if (be == null) {
            return BindResult.fail(BindStatus.OCCUPIED);
        }
        return be.bindLootSpot(level, spot) ? BindResult.ok(pos) : BindResult.fail(BindStatus.FULL);
    }

    /** Unbinds {@code spot} from any {@link StructureAnchorBlockEntity} within {@link #MAX_BIND_RADIUS} blocks (removing empty anchors). */
    public static int unbindLootSpotNear(final ServerLevel level, final LootSpotEntity spot) {
        final BlockPos center = BlockPos.containing(spot.getX(), spot.getY(), spot.getZ());
        int count = 0;
        for (final StructureAnchorBlockEntity be : findAnchorsNear(level, center, (int) MAX_BIND_RADIUS)) {
            if (be.unbindLootSpot(spot.getUUID())) {
                count++;
                if (be.isEmpty()) {
                    level.removeBlock(be.getBlockPos(), false);
                }
            }
        }
        return count;
    }

    /**
     * Binds a {@link LightData} light to a Structure Anchor. Only {@link LightAnchorType#STATIC}
     * lights can bind ({@link BindStatus#NOT_STATIC} otherwise, with clear feedback).
     *
     * <p><b>Auto path ({@code requestedPos == null}, playtest fix):</b> binds to the EXISTING
     * anchor whose bounds zone CONTAINS the light ({@link #findAnchorContaining}) — never
     * {@code ensureAnchorAt(light pos)}, which refused solid/occupied blocks and silently created
     * wrong new anchors. No containing zone → {@link BindStatus#NO_CONTAINING_ZONE}.
     *
     * <p><b>Explicit path ({@code requestedPos != null}):</b> legacy behavior unchanged.
     */
    public static BindResult bindLightAt(final ServerLevel level, final LightData light,
                                       @Nullable final BlockPos requestedPos) {
        if (light.anchorType() != LightAnchorType.STATIC) {
            return BindResult.fail(BindStatus.NOT_STATIC);
        }
        if (requestedPos == null) {
            final StructureAnchorBlockEntity be = findAnchorContaining(level, light.x(), light.y(), light.z());
            if (be == null) {
                return BindResult.fail(BindStatus.NO_CONTAINING_ZONE);
            }
            return be.bindLight(level, light)
                    ? BindResult.ok(be.getBlockPos())
                    : BindResult.fail(BindStatus.FULL);
        }
        final BlockPos pos = requestedPos.immutable();
        if (!isWithinBindRadius(light.x(), light.y(), light.z(), pos)) {
            return BindResult.fail(BindStatus.OUT_OF_RADIUS);
        }
        final StructureAnchorBlockEntity be = ensureAnchorAt(level, pos);
        if (be == null) {
            return BindResult.fail(BindStatus.OCCUPIED);
        }
        return be.bindLight(level, light) ? BindResult.ok(pos) : BindResult.fail(BindStatus.FULL);
    }

    /** Unbinds a light ID from any {@link StructureAnchorBlockEntity} within {@link #MAX_BIND_RADIUS} blocks (removing empty anchors). */
    public static int unbindLightNear(final ServerLevel level, final LightData light) {
        final BlockPos center = BlockPos.containing(light.x(), light.y(), light.z());
        int count = 0;
        for (final StructureAnchorBlockEntity be : findAnchorsNear(level, center, (int) MAX_BIND_RADIUS)) {
            if (be.unbindLight(light.id())) {
                count++;
                if (be.isEmpty()) {
                    level.removeBlock(be.getBlockPos(), false);
                }
            }
        }
        return count;
    }

    private static boolean isWithinBindRadius(final double x, final double y, final double z, final BlockPos anchorPos) {
        final double dx = x - (anchorPos.getX() + 0.5d);
        final double dy = y - (anchorPos.getY() + 0.5d);
        final double dz = z - (anchorPos.getZ() + 0.5d);
        return Double.isFinite(dx) && Double.isFinite(dy) && Double.isFinite(dz)
                && dx * dx + dy * dy + dz * dz <= MAX_BIND_RADIUS * MAX_BIND_RADIUS;
    }

    /** W3: O(BEs in loaded chunks) lookup instead of brute-force 35,937-block scanning. */
    private static List<StructureAnchorBlockEntity> findAnchorsNear(
            final ServerLevel level, final BlockPos center, final int radius
    ) {
        final List<StructureAnchorBlockEntity> found = new ArrayList<>();
        final int minCx = (center.getX() - radius) >> 4;
        final int maxCx = (center.getX() + radius) >> 4;
        final int minCz = (center.getZ() - radius) >> 4;
        final int maxCz = (center.getZ() + radius) >> 4;
        final double maxDistSq = (double) radius * (double) radius;
        for (int cx = minCx; cx <= maxCx; cx++) {
            for (int cz = minCz; cz <= maxCz; cz++) {
                final LevelChunk chunk = level.getChunkSource().getChunkNow(cx, cz);
                if (chunk == null) {
                    continue;
                }
                for (final BlockEntity be : chunk.getBlockEntities().values()) {
                    if (be instanceof StructureAnchorBlockEntity anchor
                            && anchor.getBlockPos().distSqr(center) <= maxDistSq) {
                        found.add(anchor);
                    }
                }
            }
        }
        return found;
    }

    /**
     * Containment selection (playtest fix): returns the EXISTING anchor whose ANY composite
     * bounds box contains the world point {@code (x, y, z)}. The anchor block itself does NOT
     * need to lie inside its own bounds — bounds are the generation zone, not a bind constraint
     * (an anchor 1 block beyond its zone boundary still binds points inside the zone).
     *
     * <p>Candidates: anchors within {@link #MAX_BIND_RADIUS} of the point's block
     * ({@link #findAnchorsNear}). Containment uses vanilla
     * {@link AABB#contains(double, double, double)} (min-inclusive / max-exclusive). When several
     * anchors contain the point, the one with the SMALLEST containing-box volume wins; exact
     * volume ties break by lexicographically smallest anchor {@link BlockPos}, so the choice is
     * deterministic regardless of chunk iteration order.
     */
    @Nullable
    public static StructureAnchorBlockEntity findAnchorContaining(final ServerLevel level,
                                                                  final double x, final double y, final double z) {
        final BlockPos center = BlockPos.containing(x, y, z);
        StructureAnchorBlockEntity best = null;
        double bestVolume = Double.MAX_VALUE;
        for (final StructureAnchorBlockEntity be : findAnchorsNear(level, center, (int) MAX_BIND_RADIUS)) {
            double volume = Double.MAX_VALUE;
            for (final AABB box : be.getBoundsBoxes()) {
                if (box.contains(x, y, z)) {
                    volume = Math.min(volume, box.getXsize() * box.getYsize() * box.getZsize());
                }
            }
            if (volume == Double.MAX_VALUE) {
                continue; // no bounds box of this anchor contains the point
            }
            if (best == null || volume < bestVolume
                    || (volume == bestVolume && be.getBlockPos().compareTo(best.getBlockPos()) < 0)) {
                best = be;
                bestVolume = volume;
            }
        }
        return best;
    }

    @Nullable
    private static StructureAnchorBlockEntity ensureAnchorAt(final ServerLevel level, final BlockPos pos) {
        if (!level.isLoaded(pos)) {
            return null;
        }
        final BlockEntity existing = level.getBlockEntity(pos);
        if (existing instanceof StructureAnchorBlockEntity anchor) {
            return anchor;
        }
        final BlockState cur = level.getBlockState(pos);
        if (!cur.isAir() && !cur.canBeReplaced()) {
            return null;
        }
        level.setBlock(pos, com.physmod.registry.ModBlocks.STRUCTURE_ANCHOR.get().defaultBlockState(), 3);
        return level.getBlockEntity(pos) instanceof StructureAnchorBlockEntity anchor ? anchor : null;
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    private static void captureLootInto(final LootBinding b, final LootSpotEntity spot, final BlockPos anchorPos) {
        b.boundUuid = spot.getUUID();
        b.relX = spot.getX() - (anchorPos.getX() + 0.5d);
        b.relY = spot.getY() - (anchorPos.getY() + 0.5d);
        b.relZ = spot.getZ() - (anchorPos.getZ() + 0.5d);
        final Vector3f rot = spot.getRotation();
        b.relYaw = rot.x();
        b.pitch = rot.y();
        b.roll = rot.z();
        final CompoundTag snap = new CompoundTag();
        spot.saveWithoutId(snap);
        snap.remove("UUID");
        snap.remove("Pos");
        stripShipPoseTags(snap);
        b.spotNbt = snap;
    }

    private static void stripShipPoseTags(final CompoundTag tag) {
        tag.remove("LastShipWorldX");
        tag.remove("LastShipWorldY");
        tag.remove("LastShipWorldZ");
        tag.remove("LastShipWorldYaw");
        tag.remove("LastShipId");
    }

    private static double clampRel(final double v) {
        return Double.isFinite(v) ? Mth.clamp(v, -MAX_BIND_RADIUS, MAX_BIND_RADIUS) : 0.0d;
    }

    private static float finiteAngle(final float v) {
        return Float.isFinite(v) ? Mth.wrapDegrees(v) : 0.0f;
    }

    private static void captureLightInto(final LightBinding b, final LightData light, final BlockPos anchorPos) {
        b.boundLightId = light.id();
        b.relX = light.x() - (anchorPos.getX() + 0.5d);
        b.relY = light.y() - (anchorPos.getY() + 0.5d);
        b.relZ = light.z() - (anchorPos.getZ() + 0.5d);
        b.relYaw = light.yaw();
        b.pitch = light.pitch();
        b.roll = light.roll();
        b.lightNbt = light.toTag();
    }

    /** Clockwise 90-degree steps around +Y in Minecraft XZ coordinates. */
    private static double[] rotateXZ(final double x, final double z, final int stepsCw) {
        return switch (stepsCw & 3) {
            case 1 -> new double[]{-z, x};
            case 2 -> new double[]{-x, -z};
            case 3 -> new double[]{z, -x};
            default -> new double[]{x, z};
        };
    }

    private static List<LightKeyframe> rotateKeyframes(
            final LightData template, @Nullable final BlockPos oldOrigin, final BlockPos newOrigin,
            final int rotSteps, final float rotDeg, final Mirror mirror
    ) {
        if (template.keyframes().isEmpty()) {
            return List.of();
        }
        final double oldCx = oldOrigin != null ? oldOrigin.getX() + 0.5d : template.x();
        final double oldCy = oldOrigin != null ? oldOrigin.getY() + 0.5d : template.y();
        final double oldCz = oldOrigin != null ? oldOrigin.getZ() + 0.5d : template.z();
        final double newCx = newOrigin.getX() + 0.5d;
        final double newCy = newOrigin.getY() + 0.5d;
        final double newCz = newOrigin.getZ() + 0.5d;
        final List<LightKeyframe> out = new ArrayList<>(template.keyframes().size());
        for (final LightKeyframe k : template.keyframes()) {
            final double[] r = StructureTransform.transformOffset(k.x() - oldCx, k.y() - oldCy, k.z() - oldCz, rotSteps, mirror);
            final float mirroredYaw = StructureTransform.mirrorYaw(k.yaw(), mirror);
            out.add(new LightKeyframe(
                    k.durationTicks(), k.easing(),
                    newCx + r[0], newCy + r[1], newCz + r[2],
                    StructureTransform.rotateLightYaw(mirroredYaw, rotSteps), k.pitch(), k.roll(),
                    k.color(), k.radius(), k.distance(), k.intensity(),
                    k.atmosphere(), k.luminosity(),
                    k.stretchX(), k.stretchY(), k.stretchZ(), k.angle()
            ).sanitized());
        }
        return out;
    }

    @Nullable
    private static String allocateUniqueLightId(final LightSavedData data, final String baseId) {
        final String cleanBase = LightData.sanitizeId(baseId);
        if (data.get(cleanBase) == null) {
            return cleanBase;
        }
        for (int n = 1; n <= 9999; n++) {
            final String cand = LightData.sanitizeId(cleanBase + "_" + n);
            if (data.get(cand) == null) {
                return cand;
            }
        }
        return null;
    }

    // ------------------------------------------------------------------
    // Mapgen 13.1 anchor v2 metadata API (server thread; all edits sync)
    // ------------------------------------------------------------------

    public AnchorRole getRole() {
        return this.role;
    }

    /**
     * Sets the anchor role. H-1 (v0.1.49 audit): an explicit single-field edit WINS over the other
     * side — LANDMARK promotes the template type to LANDMARK, while any non-LANDMARK role demotes a
     * LANDMARK template type to ROOM. Previously {@link #normalizeRoles()} re-forced LANDMARK on both
     * sides, so {@code setRole(ROOT)} on a LANDMARK anchor silently no-op'd with false success.
     */
    public void setRole(final AnchorRole role) {
        this.role = role == null ? AnchorRole.ROOT : role;
        if (this.role == AnchorRole.LANDMARK) {
            this.templateRole = TemplateRole.LANDMARK;
        } else if (this.templateRole == TemplateRole.LANDMARK) {
            this.templateRole = TemplateRole.ROOM;
        }
        markChangedAndSync();
    }

    /** Generation template type (room/corridor/stair/shaft/gate/landmark); never null. */
    public TemplateRole getTemplateRole() {
        return this.templateRole;
    }

    /**
     * Sets the template type. H-1 (v0.1.49 audit): an explicit single-field edit WINS over the other
     * side — LANDMARK promotes the anchor role to LANDMARK, while any non-LANDMARK type demotes a
     * LANDMARK anchor role to ROOT. This lets {@code cycleRole} / {@code tplrole} leave LANDMARK
     * truthfully instead of {@link #normalizeRoles()} silently re-forcing it back.
     */
    public void setTemplateRole(final TemplateRole role) {
        this.templateRole = role == null || role == TemplateRole.UNKNOWN ? TemplateRole.ROOM : role;
        if (this.templateRole == TemplateRole.LANDMARK) {
            this.role = AnchorRole.LANDMARK;
        } else if (this.role == AnchorRole.LANDMARK) {
            this.role = AnchorRole.ROOT;
        }
        markChangedAndSync();
    }

    /**
     * Load/snapshot consistency ONLY (H-1, v0.1.49 audit): LANDMARK on either side forces LANDMARK on
     * both. NOT used by the single-field setters ({@link #setRole} / {@link #setTemplateRole}), where
     * the last explicit edit must win — only {@link #load} and {@link #applyEditorSnapshot} normalize.
     */
    private void normalizeRoles() {
        if (this.role == AnchorRole.LANDMARK) {
            this.templateRole = TemplateRole.LANDMARK;
        } else if (this.templateRole == TemplateRole.LANDMARK) {
            this.role = AnchorRole.LANDMARK;
        }
    }

    public String getLandmarkName() {
        return this.landmarkName;
    }

    public void setLandmarkName(final String name) {
        this.landmarkName = cleanName(name);
        markChangedAndSync();
    }

    /** Anchor-level capture zone group; "" means unset (capture derives it from connectors / config). */
    public String getZoneGroup() {
        return this.zoneGroup;
    }

    public void setZoneGroup(final String zone) {
        this.zoneGroup = cleanName(zone);
        markChangedAndSync();
    }

    /** Library template id of the last successful multi-box capture of this anchor; "" = never captured. */
    public String getCapturedTemplateId() {
        return this.capturedTemplateId;
    }

    /** Anchor FACING (2D data value) recorded at capture time; -1 when unknown (legacy). */
    public int getCapturedFacing() {
        return this.capturedFacing;
    }

    /**
     * Records the capture link (called by {@code MapgenCapture.captureAnchor} after a successful
     * library save). Server-owned: the editor snapshot never overwrites it.
     */
    public void setCapturedTemplate(final String templateId, final int facing) {
        this.capturedTemplateId = cleanName(templateId);
        this.capturedFacing = this.capturedTemplateId.isEmpty() ? -1 : (facing & 3);
        markChangedAndSync();
    }

    /** Current in-world horizontal FACING as a 2D data value (SOUTH=0, WEST=1, NORTH=2, EAST=3). */
    public int getCurrentFacing() {
        return facingOf(getBlockState());
    }

    public int getSavedFacing() {
        return this.savedFacing;
    }

    /** Unmodifiable view of the composite multi-box bounds (world-space AABBs). */
    public List<AABB> getBoundsBoxes() {
        return Collections.unmodifiableList(this.boundsBoxes);
    }

    /** Unmodifiable view of the connector records (mutable entries — copy before editing off-thread). */
    public List<Connector> getConnectors() {
        return Collections.unmodifiableList(this.connectors);
    }

    public boolean addBoundsBox(final AABB box) {
        if (!isValidBoundsBox(box) || this.boundsBoxes.size() >= MAX_BOUNDS_BOXES) {
            return false;
        }
        this.boundsBoxes.add(box);
        markChangedAndSync();
        return true;
    }

    public boolean removeBoundsBox(final int index) {
        if (index < 0 || index >= this.boundsBoxes.size()) {
            return false;
        }
        this.boundsBoxes.remove(index);
        markChangedAndSync();
        return true;
    }

    public void clearBoundsBoxes() {
        if (this.boundsBoxes.isEmpty()) {
            return;
        }
        this.boundsBoxes.clear();
        markChangedAndSync();
    }

    /**
     * CSG cut: subtracts {@code cut} from every intersecting bounds box (slab decomposition,
     * up to 6 remainder pieces per box). Returns {@code 1} when applied, {@code 0} when nothing
     * intersected (or the cut is null/non-finite/inverted — M4), {@code -1} when the resulting
     * box count would exceed {@link #MAX_BOUNDS_BOXES}.
     */
    public int cutBoundsBox(final AABB cut) {
        if (cut == null || !Double.isFinite(cut.minX) || !Double.isFinite(cut.minY) || !Double.isFinite(cut.minZ)
                || !Double.isFinite(cut.maxX) || !Double.isFinite(cut.maxY) || !Double.isFinite(cut.maxZ)) {
            return 0;
        }
        // M4 (v0.1.44 audit): reject inverted cut AABBs (min > max on any axis) BEFORE the
        // intersects/slab pass — an inverted cut would otherwise decompose into overlapping
        // remainder slabs. Failure status 0 ("nothing cut") matches the wand's cut_empty feedback.
        if (cut.minX > cut.maxX || cut.minY > cut.maxY || cut.minZ > cut.maxZ) {
            return 0;
        }
        final List<AABB> next = new ArrayList<>();
        boolean intersected = false;
        for (final AABB b : this.boundsBoxes) {
            if (!b.intersects(cut)) {
                next.add(b);
                continue;
            }
            intersected = true;
            final double ix0 = Math.max(b.minX, cut.minX);
            final double iy0 = Math.max(b.minY, cut.minY);
            final double iz0 = Math.max(b.minZ, cut.minZ);
            final double ix1 = Math.min(b.maxX, cut.maxX);
            final double iy1 = Math.min(b.maxY, cut.maxY);
            final double iz1 = Math.min(b.maxZ, cut.maxZ);
            // Bottom & top slabs (full XZ footprint)
            addPiece(next, b.minX, b.minY, b.minZ, b.maxX, iy0, b.maxZ);
            addPiece(next, b.minX, iy1, b.minZ, b.maxX, b.maxY, b.maxZ);
            // West & east slabs of the middle Y band
            addPiece(next, b.minX, iy0, b.minZ, ix0, iy1, b.maxZ);
            addPiece(next, ix1, iy0, b.minZ, b.maxX, iy1, b.maxZ);
            // North & south slabs of the remaining middle column
            addPiece(next, ix0, iy0, b.minZ, ix1, iy1, iz0);
            addPiece(next, ix0, iy0, iz1, ix1, iy1, b.maxZ);
        }
        if (!intersected) {
            return 0;
        }
        if (next.size() > MAX_BOUNDS_BOXES) {
            return -1;
        }
        this.boundsBoxes.clear();
        this.boundsBoxes.addAll(next);
        markChangedAndSync();
        return 1;
    }

    /** Replaces the whole bounds list (GUI save); invalid boxes are dropped, cap enforced. */
    public void setBoundsBoxes(final List<AABB> boxes) {
        this.boundsBoxes.clear();
        if (boxes != null) {
            for (final AABB box : boxes) {
                if (this.boundsBoxes.size() >= MAX_BOUNDS_BOXES) {
                    break;
                }
                if (isValidBoundsBox(box)) {
                    this.boundsBoxes.add(box);
                }
            }
        }
        markChangedAndSync();
    }

    public boolean addConnector(final Connector connector) {
        if (connector == null || this.connectors.size() >= MAX_CONNECTORS) {
            return false;
        }
        this.connectors.add(connector.sanitized());
        markChangedAndSync();
        return true;
    }

    public boolean removeConnector(final int index) {
        if (index < 0 || index >= this.connectors.size()) {
            return false;
        }
        this.connectors.remove(index);
        markChangedAndSync();
        return true;
    }

    public boolean updateConnector(final int index, final Connector connector) {
        if (connector == null || index < 0 || index >= this.connectors.size()) {
            return false;
        }
        this.connectors.set(index, connector.sanitized());
        markChangedAndSync();
        return true;
    }

    /** Replaces the whole connector list (GUI save); entries sanitized, cap enforced. */
    public void setConnectors(final List<Connector> list) {
        this.connectors.clear();
        if (list != null) {
            for (final Connector c : list) {
                if (this.connectors.size() >= MAX_CONNECTORS) {
                    break;
                }
                if (c != null) {
                    this.connectors.add(c.sanitized());
                }
            }
        }
        markChangedAndSync();
    }

    /** Single-shot validated application of a full editor snapshot (one dirty flag + one client sync). */
    public void applyEditorSnapshot(final AnchorRole newRole, final List<AABB> boxes,
                                    final List<Connector> list, final String name, final String zone,
                                    final TemplateRole tplRole) {
        this.role = newRole == null ? AnchorRole.ROOT : newRole;
        this.templateRole = tplRole == null || tplRole == TemplateRole.UNKNOWN ? TemplateRole.ROOM : tplRole;
        normalizeRoles();
        this.landmarkName = cleanName(name);
        this.zoneGroup = cleanName(zone);
        this.boundsBoxes.clear();
        if (boxes != null) {
            for (final AABB box : boxes) {
                if (this.boundsBoxes.size() >= MAX_BOUNDS_BOXES) {
                    break;
                }
                if (isValidBoundsBox(box)) {
                    this.boundsBoxes.add(box);
                }
            }
        }
        final List<String> previousTags = new ArrayList<>(this.connectors.size());
        for (final Connector old : this.connectors) {
            previousTags.add(old.tag == null ? "" : old.tag);
        }
        this.connectors.clear();
        if (list != null) {
            for (final Connector c : list) {
                if (this.connectors.size() >= MAX_CONNECTORS) {
                    break;
                }
                if (c != null) {
                    final int idx = this.connectors.size();
                    final Connector cleaned = c.sanitized();
                    // 13.9f: protocol 2 carries no socket tag — preserve the existing tag at this index.
                    if (cleaned.tag.isEmpty() && idx < previousTags.size() && !previousTags.get(idx).isEmpty()) {
                        cleaned.tag = previousTags.get(idx);
                    }
                    this.connectors.add(cleaned);
                }
            }
        }
        markChangedAndSync();
    }

    /** Dirty flag + block-update so tracking clients receive {@link #getUpdatePacket()} (visual data). */
    public void markChangedAndSync() {
        setChanged();
        if (this.level instanceof ServerLevel sl) {
            final BlockState state = getBlockState();
            sl.sendBlockUpdated(this.worldPosition, state, state, Block.UPDATE_ALL);
        }
    }

    private static void addPiece(final List<AABB> out, final double x0, final double y0, final double z0,
                                 final double x1, final double y1, final double z1) {
        if (x1 - x0 > 1.0e-7d && y1 - y0 > 1.0e-7d && z1 - z0 > 1.0e-7d) {
            out.add(new AABB(x0, y0, z0, x1, y1, z1));
        }
    }

    private static boolean isValidBoundsBox(final AABB box) {
        return box != null
                && Double.isFinite(box.minX) && Double.isFinite(box.minY) && Double.isFinite(box.minZ)
                && Double.isFinite(box.maxX) && Double.isFinite(box.maxY) && Double.isFinite(box.maxZ)
                && box.maxX > box.minX && box.maxY > box.minY && box.maxZ > box.minZ
                && box.getXsize() <= MAX_BOX_SPAN && box.getYsize() <= MAX_BOX_SPAN && box.getZsize() <= MAX_BOX_SPAN;
    }

    private static double clampConnectorOffset(final double v) {
        return Double.isFinite(v) ? Mth.clamp(v, -MAX_CONNECTOR_OFFSET, MAX_CONNECTOR_OFFSET) : 0.0d;
    }

    private static String cleanName(@Nullable final String s) {
        if (s == null) {
            return "";
        }
        final String trimmed = s.trim();
        return trimmed.length() <= MAX_NAME_LEN ? trimmed : trimmed.substring(0, MAX_NAME_LEN);
    }

    // ------------------------------------------------------------------
    // Client visual sync (role / bounds / connectors / landmark only —
    // loot & light NBT templates stay server-side)
    // ------------------------------------------------------------------

    @Override
    public CompoundTag getUpdateTag() {
        final CompoundTag tag = new CompoundTag();
        writeVisualData(tag);
        return tag;
    }

    @Nullable
    @Override
    public ClientboundBlockEntityDataPacket getUpdatePacket() {
        return ClientboundBlockEntityDataPacket.create(this);
    }

    private void writeVisualData(final CompoundTag tag) {
        tag.putByte("Role", (byte) this.role.id());
        tag.putString("TemplateRole", this.templateRole.serialName());
        tag.putInt("SavedFacing", this.savedFacing);
        if (!this.boundsBoxes.isEmpty()) {
            tag.put("BoundsBoxes", boundsBoxesToTag());
        }
        if (!this.connectors.isEmpty()) {
            tag.put("Connectors", connectorsToTag());
        }
        if (!this.landmarkName.isEmpty()) {
            tag.putString("LandmarkName", this.landmarkName);
        }
        if (!this.zoneGroup.isEmpty()) {
            tag.putString("ZoneGroup", this.zoneGroup);
        }
        if (!this.capturedTemplateId.isEmpty()) {
            tag.putString("CapturedTemplateId", this.capturedTemplateId);
            tag.putInt("CapturedFacing", this.capturedFacing);
        }
    }

    private ListTag boundsBoxesToTag() {
        final ListTag list = new ListTag();
        for (final AABB box : this.boundsBoxes) {
            final CompoundTag bt = new CompoundTag();
            bt.putDouble("MinX", box.minX);
            bt.putDouble("MinY", box.minY);
            bt.putDouble("MinZ", box.minZ);
            bt.putDouble("MaxX", box.maxX);
            bt.putDouble("MaxY", box.maxY);
            bt.putDouble("MaxZ", box.maxZ);
            list.add(bt);
        }
        return list;
    }

    private ListTag connectorsToTag() {
        final ListTag list = new ListTag();
        for (final Connector c : this.connectors) {
            list.add(c.toTag());
        }
        return list;
    }

    // ------------------------------------------------------------------
    // NBT Persistence
    // ------------------------------------------------------------------

    @Nullable
    private static Mirror parsePendingMirror(final CompoundTag tag) {
        if (!tag.contains(TAG_PENDING_MAPGEN_MIRROR, Tag.TAG_STRING)) {
            return null;
        }
        final String name = tag.getString(TAG_PENDING_MAPGEN_MIRROR);
        if (Mirror.LEFT_RIGHT.name().equals(name)) {
            return Mirror.LEFT_RIGHT;
        }
        if (Mirror.FRONT_BACK.name().equals(name)) {
            return Mirror.FRONT_BACK;
        }
        if (Mirror.NONE.name().equals(name)) {
            return Mirror.NONE;
        }
        return null;
    }

    @Override
    protected void saveAdditional(final CompoundTag tag) {
        super.saveAdditional(tag);
        writeVisualData(tag);
        if (this.originPos != null) {
            tag.putInt("OriginX", this.originPos.getX());
            tag.putInt("OriginY", this.originPos.getY());
            tag.putInt("OriginZ", this.originPos.getZ());
        }
        if (!this.originDim.isEmpty()) {
            tag.putString("OriginDim", this.originDim);
        }
        if (this.pendingMapgenRot >= 0) {
            tag.putInt(TAG_PENDING_MAPGEN_ROT, this.pendingMapgenRot & 3);
        }
        if (this.pendingMapgenMirror != null) {
            tag.putString(TAG_PENDING_MAPGEN_MIRROR, this.pendingMapgenMirror.name());
        }
        // L3 (v0.1.44 audit): SavedFacing is written exactly once — by writeVisualData() above.

        if (!this.lootBindings.isEmpty()) {
            final ListTag list = new ListTag();
            for (final LootBinding b : this.lootBindings) {
                final CompoundTag bt = new CompoundTag();
                bt.putDouble("RelX", b.relX);
                bt.putDouble("RelY", b.relY);
                bt.putDouble("RelZ", b.relZ);
                bt.putFloat("RelYaw", b.relYaw);
                bt.putFloat("Pitch", b.pitch);
                bt.putFloat("Roll", b.roll);
                bt.put("SpotNbt", b.spotNbt.copy());
                if (b.boundUuid != null) {
                    bt.putUUID("BoundUuid", b.boundUuid);
                }
                list.add(bt);
            }
            tag.put("LootBindings", list);
        }

        if (!this.lightBindings.isEmpty()) {
            final ListTag list = new ListTag();
            for (final LightBinding b : this.lightBindings) {
                final CompoundTag bt = new CompoundTag();
                bt.putDouble("RelX", b.relX);
                bt.putDouble("RelY", b.relY);
                bt.putDouble("RelZ", b.relZ);
                bt.putFloat("RelYaw", b.relYaw);
                bt.putFloat("Pitch", b.pitch);
                bt.putFloat("Roll", b.roll);
                bt.put("LightNbt", b.lightNbt.copy());
                if (!b.boundLightId.isEmpty()) {
                    bt.putString("BoundLightId", b.boundLightId);
                }
                list.add(bt);
            }
            tag.put("LightBindings", list);
        }
    }

    @Override
    public void load(final CompoundTag tag) {
        super.load(tag);
        if (tag.contains("OriginX") && tag.contains("OriginY") && tag.contains("OriginZ")) {
            this.originPos = new BlockPos(tag.getInt("OriginX"), tag.getInt("OriginY"), tag.getInt("OriginZ"));
        } else {
            this.originPos = null;
        }
        this.originDim = tag.contains("OriginDim", Tag.TAG_STRING) ? tag.getString("OriginDim") : "";
        this.savedFacing = tag.contains("SavedFacing") ? (tag.getInt("SavedFacing") & 3) : Direction.NORTH.get2DDataValue();
        this.pendingMapgenRot = tag.contains(TAG_PENDING_MAPGEN_ROT, Tag.TAG_INT)
                ? (tag.getInt(TAG_PENDING_MAPGEN_ROT) & 3) : -1;
        this.pendingMapgenMirror = parsePendingMirror(tag);

        // Mapgen 13.1 anchor v2 metadata — legacy-safe (missing keys → ROOT / empty / "")
        this.role = AnchorRole.byId(tag.contains("Role") ? tag.getByte("Role") : AnchorRole.ROOT.id());
        this.templateRole = tag.contains("TemplateRole", Tag.TAG_STRING)
                ? TemplateRole.byName(tag.getString("TemplateRole")) : TemplateRole.ROOM;
        if (this.templateRole == TemplateRole.UNKNOWN) {
            this.templateRole = TemplateRole.ROOM;
        }
        normalizeRoles();
        this.landmarkName = tag.contains("LandmarkName", Tag.TAG_STRING) ? cleanName(tag.getString("LandmarkName")) : "";
        this.zoneGroup = tag.contains("ZoneGroup", Tag.TAG_STRING) ? cleanName(tag.getString("ZoneGroup")) : "";
        this.capturedTemplateId = tag.contains("CapturedTemplateId", Tag.TAG_STRING)
                ? cleanName(tag.getString("CapturedTemplateId")) : "";
        this.capturedFacing = !this.capturedTemplateId.isEmpty() && tag.contains("CapturedFacing", Tag.TAG_INT)
                ? (tag.getInt("CapturedFacing") & 3) : -1;
        this.boundsBoxes.clear();
        if (tag.contains("BoundsBoxes", Tag.TAG_LIST)) {
            final ListTag list = tag.getList("BoundsBoxes", Tag.TAG_COMPOUND);
            final int cap = Math.min(list.size(), MAX_BOUNDS_BOXES);
            for (int i = 0; i < cap; i++) {
                final CompoundTag bt = list.getCompound(i);
                final AABB box = new AABB(
                        bt.getDouble("MinX"), bt.getDouble("MinY"), bt.getDouble("MinZ"),
                        bt.getDouble("MaxX"), bt.getDouble("MaxY"), bt.getDouble("MaxZ"));
                if (isValidBoundsBox(box)) {
                    this.boundsBoxes.add(box);
                }
            }
        }
        this.connectors.clear();
        if (tag.contains("Connectors", Tag.TAG_LIST)) {
            final ListTag list = tag.getList("Connectors", Tag.TAG_COMPOUND);
            final int cap = Math.min(list.size(), MAX_CONNECTORS);
            for (int i = 0; i < cap; i++) {
                this.connectors.add(Connector.fromTag(list.getCompound(i)));
            }
        }

        this.lootBindings.clear();
        if (tag.contains("LootBindings", Tag.TAG_LIST)) {
            final ListTag list = tag.getList("LootBindings", Tag.TAG_COMPOUND);
            final int cap = Math.min(list.size(), MAX_ENTRIES_PER_KIND);
            for (int i = 0; i < cap; i++) {
                final CompoundTag bt = list.getCompound(i);
                final LootBinding b = new LootBinding();
                b.relX = clampRel(bt.getDouble("RelX"));
                b.relY = clampRel(bt.getDouble("RelY"));
                b.relZ = clampRel(bt.getDouble("RelZ"));
                b.relYaw = finiteAngle(bt.getFloat("RelYaw"));
                b.pitch = finiteAngle(bt.getFloat("Pitch"));
                b.roll = finiteAngle(bt.getFloat("Roll"));
                b.spotNbt = bt.getCompound("SpotNbt").copy();
                b.boundUuid = bt.hasUUID("BoundUuid") ? bt.getUUID("BoundUuid") : null;
                this.lootBindings.add(b);
            }
        }

        this.lightBindings.clear();
        if (tag.contains("LightBindings", Tag.TAG_LIST)) {
            final ListTag list = tag.getList("LightBindings", Tag.TAG_COMPOUND);
            final int cap = Math.min(list.size(), MAX_ENTRIES_PER_KIND);
            for (int i = 0; i < cap; i++) {
                final CompoundTag bt = list.getCompound(i);
                final LightBinding b = new LightBinding();
                b.relX = clampRel(bt.getDouble("RelX"));
                b.relY = clampRel(bt.getDouble("RelY"));
                b.relZ = clampRel(bt.getDouble("RelZ"));
                b.relYaw = finiteAngle(bt.getFloat("RelYaw"));
                b.pitch = finiteAngle(bt.getFloat("Pitch"));
                b.roll = finiteAngle(bt.getFloat("Roll"));
                b.lightNbt = bt.getCompound("LightNbt").copy();
                b.boundLightId = bt.getString("BoundLightId");
                this.lightBindings.add(b);
            }
        }
    }
}
