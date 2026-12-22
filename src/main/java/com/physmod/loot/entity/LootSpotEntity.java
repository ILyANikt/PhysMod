package com.physmod.loot.entity;

import com.physmod.config.PhysModServerConfig;
import com.physmod.loot.LootShipHelper;
import com.physmod.loot.data.LootPoolEntry;
import com.physmod.loot.data.LootSpotMode;
import com.physmod.physics.compat.VsCompatProvider;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.FloatTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.network.syncher.EntityDataAccessor;
import net.minecraft.network.syncher.EntityDataSerializers;
import net.minecraft.network.syncher.SynchedEntityData;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.util.Mth;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.storage.loot.LootParams;
import net.minecraft.world.level.storage.loot.LootTable;
import net.minecraft.world.level.storage.loot.parameters.LootContextParamSets;
import net.minecraft.world.level.storage.loot.parameters.LootContextParams;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.minecraftforge.network.NetworkHooks;
import org.jetbrains.annotations.Nullable;
import org.joml.Vector3f;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * Persistent 3D world loot spot entity ({@code frontmine:loot_spot}).
 *
 * <p>Uses ONLY built-in Minecraft 1.20.1 {@link EntityDataSerializers} for visual state synced to
 * clients (display item, 3-axis rotation, scale, active flag, optional per-spot ring/charge
 * overrides, mode). Server-only loot configuration (pool entries with full NBT, datapack
 * {@link LootTable} id, empty weight, respawn timer, absolute {@code readyAtGameTime}, showcase
 * template, and {@code spotId}) is NEVER synced to clients (anti-peek) and lives solely in server
 * memory and entity NBT.
 *
 * <p>Works on Valkyrien Skies 2 ships via {@code data/frontmine/vs_entities/loot_spot.json}
 * ({@code valkyrienskies:shipyard} handler).
 */
public class LootSpotEntity extends Entity {

    /** Vertical offset (blocks) from entity base to visual 3D item & ring center. */
    public static final double CENTER_Y_OFFSET = 0.2;
    public static final int MAX_POOL_ENTRIES = 64;
    /** 24 hours in ticks (24 * 60 * 60 * 20). */
    public static final int MAX_RESPAWN_TICKS = 1_728_000;
    public static final int DEFAULT_LOOT_RESPAWN_TICKS = 5 * 60 * 20;
    public static final float MIN_SCALE = 0.1f;
    public static final float MAX_SCALE = 16.0f;

    // Built-in 1.20.1 EntityDataSerializers ONLY (no custom serializers).
    private static final EntityDataAccessor<ItemStack> DATA_DISPLAY_ITEM =
            SynchedEntityData.defineId(LootSpotEntity.class, EntityDataSerializers.ITEM_STACK);
    private static final EntityDataAccessor<Vector3f> DATA_ROTATION =
            SynchedEntityData.defineId(LootSpotEntity.class, EntityDataSerializers.VECTOR3);
    private static final EntityDataAccessor<Float> DATA_SCALE =
            SynchedEntityData.defineId(LootSpotEntity.class, EntityDataSerializers.FLOAT);
    private static final EntityDataAccessor<Boolean> DATA_ACTIVE =
            SynchedEntityData.defineId(LootSpotEntity.class, EntityDataSerializers.BOOLEAN);
    private static final EntityDataAccessor<Integer> DATA_RING_COLOR =
            SynchedEntityData.defineId(LootSpotEntity.class, EntityDataSerializers.INT);
    private static final EntityDataAccessor<Integer> DATA_CHARGE_TICKS =
            SynchedEntityData.defineId(LootSpotEntity.class, EntityDataSerializers.INT);
    private static final EntityDataAccessor<Float> DATA_RING_RADIUS =
            SynchedEntityData.defineId(LootSpotEntity.class, EntityDataSerializers.FLOAT);
    private static final EntityDataAccessor<Integer> DATA_MODE =
            SynchedEntityData.defineId(LootSpotEntity.class, EntityDataSerializers.INT);
    private static final EntityDataAccessor<Boolean> DATA_SHOW_RING =
            SynchedEntityData.defineId(LootSpotEntity.class, EntityDataSerializers.BOOLEAN);

    // Server-ONLY fields (NOT synced via SynchedEntityData — anti-peek; persisted in NBT).
    private String spotId = "";
    private final List<LootPoolEntry> pool = new ArrayList<>();
    @Nullable
    private ResourceLocation lootTableId;
    private int emptyWeight = 0;
    private int respawnTicks = DEFAULT_LOOT_RESPAWN_TICKS;
    private boolean infinite = false;
    private boolean manualRespawn = false;
    private long readyAtGameTime = 0L;
    private ItemStack showcaseItem = ItemStack.EMPTY;
    /** Last known world-space pose while residing on a VS2 ship, so deleting the ship keeps the spot in-world. */
    @Nullable
    private Vec3 lastShipWorldPos;
    private float lastShipWorldYaw;
    private long lastShipId = -1L;
    private int shipCheckTicker;

    public LootSpotEntity(final EntityType<?> entityType, final Level level) {
        super(entityType, level);
        this.noPhysics = true;
        this.setNoGravity(true);
        this.setInvulnerable(true);
        this.spotId = generateDefaultSpotId();
    }

    @Override
    protected void defineSynchedData() {
        this.entityData.define(DATA_DISPLAY_ITEM, ItemStack.EMPTY);
        this.entityData.define(DATA_ROTATION, new Vector3f(0.0f, 0.0f, 0.0f));
        this.entityData.define(DATA_SCALE, 1.0f);
        this.entityData.define(DATA_ACTIVE, false);
        this.entityData.define(DATA_RING_COLOR, -1);
        this.entityData.define(DATA_CHARGE_TICKS, -1);
        this.entityData.define(DATA_RING_RADIUS, -1.0f);
        this.entityData.define(DATA_MODE, LootSpotMode.LOOT_SPOT.ordinal());
        this.entityData.define(DATA_SHOW_RING, true);
    }

    // ------------------------------------------------------------------
    // Entity physics / interaction / culling behavior
    // ------------------------------------------------------------------

    @Override
    public boolean isInvulnerable() {
        return true;
    }

    @Override
    public boolean isInvulnerableTo(final DamageSource source) {
        return true;
    }

    @Override
    public boolean hurt(final DamageSource source, final float amount) {
        return false;
    }

    /** CRITICAL: never intercept normal clicks on chests/blocks behind or next to the spot. */
    @Override
    public boolean isPickable() {
        return false;
    }

    @Override
    public boolean isAttackable() {
        return false;
    }

    @Override
    public boolean isPushable() {
        return false;
    }

    @Override
    public boolean canBeCollidedWith() {
        return false;
    }

    @Override
    public boolean isPushedByFluid() {
        return false;
    }

    @Override
    public boolean shouldBeSaved() {
        return true;
    }

    @Override
    public boolean shouldRenderAtSqrDistance(final double distanceSqr) {
        final double view = Math.max(64.0, PhysModServerConfig.getLootRingVisibleRange() * 2.0) * getViewScale();
        return distanceSqr < view * view;
    }

    @Override
    public AABB getBoundingBoxForCulling() {
        final double inflate = Math.max(1.0, (double) getScale() + getEffectiveRingRadius());
        return this.getBoundingBox().inflate(inflate);
    }

    @Override
    public Packet<ClientGamePacketListener> getAddEntityPacket() {
        return NetworkHooks.getEntitySpawningPacket(this);
    }

    // ------------------------------------------------------------------
    // Tick & Respawn
    // ------------------------------------------------------------------

    @Override
    public void tick() {
        // Lightweight marker tick (like vanilla Display entities): avoid per-tick fluid/portal scans.
        this.xo = this.getX();
        this.yo = this.getY();
        this.zo = this.getZ();
        this.xRotO = this.getXRot();
        this.yRotO = this.getYRot();
        this.firstTick = false;

        if (!this.level().isClientSide() && this.level() instanceof ServerLevel serverLevel) {
            if (!this.isSpotActive() && !this.manualRespawn && this.readyAtGameTime > 0L
                    && serverLevel.getGameTime() >= this.readyAtGameTime) {
                final double minRadius = PhysModServerConfig.getLootMinPlayerRespawnRadius();
                if (!this.infinite && minRadius > 0.0 && hasNearbyPlayer(serverLevel, minRadius)) {
                    this.readyAtGameTime = serverLevel.getGameTime() + 20L;
                } else {
                    this.rollAndActivate(serverLevel);
                }
            }
            // Track world pose when on a VS2 ship; if that ship is deleted, keep the spot at its last world pos
            if (++this.shipCheckTicker >= 20) {
                this.shipCheckTicker = 0;
                if (com.physmod.physics.VsBridge.isInShipyard(serverLevel, this.blockPosition())) {
                    final var shipOpt = LootShipHelper.getShipForEntity(serverLevel, this);
                    if (shipOpt.isPresent()) {
                        final Vec3 wp = LootShipHelper.getWorldPos(serverLevel, this);
                        if (Double.isFinite(wp.x) && Double.isFinite(wp.y) && Double.isFinite(wp.z)) {
                            this.lastShipId = shipOpt.get().getId();
                            this.lastShipWorldPos = wp;
                            final org.joml.Quaterniondc q = shipOpt.get().getTransform().getShipToWorldRotation();
                            final org.joml.Vector3d fwd = new org.joml.Vector3d(0.0, 0.0, 1.0);
                            q.transform(fwd);
                            // B1: LootSpotRenderer uses CCW Axis.YP.rotationDegrees(rot.x) -> atan2(+fwd.x, fwd.z)
                            final float shipYawCcw = (float) Math.toDegrees(Math.atan2(fwd.x, fwd.z));
                            this.lastShipWorldYaw = Mth.wrapDegrees(getRotation().x() + shipYawCcw);
                        }
                    } else if (this.lastShipWorldPos != null && this.lastShipId >= 0L
                            && !VsCompatProvider.get().shipExistsById(serverLevel, this.lastShipId)) {
                        // B5 + W8: Ship was permanently deleted (never on live-ship nudge / chunk unload)
                        final Vec3 target = this.lastShipWorldPos;
                        final float targetYaw = this.lastShipWorldYaw;
                        this.lastShipWorldPos = null;
                        this.lastShipId = -1L;
                        if (Double.isFinite(target.x) && Double.isFinite(target.y) && Double.isFinite(target.z)
                                && serverLevel.isInWorldBounds(BlockPos.containing(target))) {
                            final Vector3f rot = getRotation();
                            this.teleportTo(target.x, target.y, target.z);
                            this.setRotation(targetYaw, rot.y(), rot.z());
                        }
                    }
                } else {
                    this.lastShipWorldPos = null;
                    this.lastShipId = -1L;
                }
            }
        }
    }

    private boolean hasNearbyPlayer(final ServerLevel serverLevel, final double radius) {
        final Vec3 spotWorld = LootShipHelper.getWorldCenterPos(serverLevel, this);
        final double rSqr = radius * radius;
        for (final ServerPlayer player : serverLevel.players()) {
            if (player.isAlive() && !player.isSpectator()
                    && player.position().distanceToSqr(spotWorld) < rSqr) {
                return true;
            }
        }
        return false;
    }

    /**
     * Rolls the next display item according to the current {@link LootSpotMode} and activates the
     * spot. If {@code emptyWeight} wins (or the loot table yields nothing), schedules the next
     * respawn cycle instead of activating.
     *
     * @return {@code true} if an item was spawned and the spot is now active
     */
    public boolean rollAndActivate(final ServerLevel serverLevel) {
        if (this.getMode() == LootSpotMode.SHOWCASE) {
            if (this.showcaseItem.isEmpty()) {
                this.setSpotActive(false);
                this.setDisplayItem(ItemStack.EMPTY);
                this.readyAtGameTime = 0L;
                return false;
            }
            this.setDisplayItem(this.showcaseItem.copy());
            this.setSpotActive(true);
            this.readyAtGameTime = 0L;
            return true;
        }

        // LOOT_SPOT mode: combine pool entries, optional datapack LootTable, and emptyWeight.
        long poolWeightSum = 0L;
        for (final LootPoolEntry entry : this.pool) {
            if (!entry.stack().isEmpty()) {
                poolWeightSum += Math.max(1, entry.weight());
            }
        }

        final long tableWeight;
        if (this.lootTableId != null) {
            if (poolWeightSum <= 0L) {
                tableWeight = 100L;
            } else {
                tableWeight = Math.max(1L, poolWeightSum / Math.max(1, this.pool.size()));
            }
        } else {
            tableWeight = 0L;
        }

        final long effectiveEmptyWeight = (this.infinite && (poolWeightSum + tableWeight) > 0L)
                ? 0L
                : Math.max(0L, this.emptyWeight);

        final long totalWeight = effectiveEmptyWeight + poolWeightSum + tableWeight;
        if (totalWeight <= 0L) {
            this.setSpotActive(false);
            this.setDisplayItem(ItemStack.EMPTY);
            this.readyAtGameTime = 0L;
            return false;
        }

        // Safe random roll within totalWeight (clamped to int range).
        final int bound = totalWeight > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) totalWeight;
        long roll = serverLevel.random.nextInt(bound);

        if (roll < effectiveEmptyWeight) {
            scheduleEmptyRetry(serverLevel);
            return false;
        }
        roll -= effectiveEmptyWeight;

        ItemStack chosen = ItemStack.EMPTY;
        if (roll < poolWeightSum) {
            chosen = pickFromPool(roll);
        } else if (this.lootTableId != null) {
            chosen = rollFromLootTable(serverLevel, this.lootTableId);
            if (chosen.isEmpty() && this.infinite && poolWeightSum > 0L) {
                final int poolBound = poolWeightSum > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) poolWeightSum;
                chosen = pickFromPool(serverLevel.random.nextInt(poolBound));
            }
        }

        if (chosen.isEmpty()) {
            scheduleEmptyRetry(serverLevel);
            return false;
        }

        this.setDisplayItem(chosen);
        this.setSpotActive(true);
        this.readyAtGameTime = 0L;
        return true;
    }

    private ItemStack pickFromPool(long roll) {
        for (final LootPoolEntry entry : this.pool) {
            if (entry.stack().isEmpty()) {
                continue;
            }
            final int w = Math.max(1, entry.weight());
            if (roll < w) {
                return entry.stack().copy();
            }
            roll -= w;
        }
        return ItemStack.EMPTY;
    }

    private void scheduleEmptyRetry(final ServerLevel serverLevel) {
        this.setSpotActive(false);
        this.setDisplayItem(ItemStack.EMPTY);
        if (this.manualRespawn) {
            this.readyAtGameTime = 0L;
        } else {
            this.readyAtGameTime = serverLevel.getGameTime() + (this.infinite ? 20L : Math.max(20L, this.respawnTicks));
        }
    }

    private ItemStack rollFromLootTable(final ServerLevel serverLevel, final ResourceLocation tableId) {
        final LootTable table = serverLevel.getServer().getLootData().getLootTable(tableId);
        if (table == LootTable.EMPTY) {
            return ItemStack.EMPTY;
        }
        final LootParams params = new LootParams.Builder(serverLevel)
                .withParameter(LootContextParams.ORIGIN, LootShipHelper.getWorldCenterPos(serverLevel, this))
                .create(LootContextParamSets.CHEST);
        final ObjectArrayList<ItemStack> items = table.getRandomItems(params);
        final List<ItemStack> nonEmpty = new ArrayList<>();
        for (final ItemStack stack : items) {
            if (!stack.isEmpty()) {
                nonEmpty.add(stack);
            }
        }
        if (nonEmpty.isEmpty()) {
            return ItemStack.EMPTY;
        }
        return nonEmpty.get(serverLevel.random.nextInt(nonEmpty.size())).copy();
    }

    /**
     * Attempts to award this spot's current display item to {@code player}. Atomic full-stack
     * capacity check prevents partial-fit duplication when a stack count > 1 cannot fit completely.
     */
    public boolean tryPickup(final ServerPlayer player) {
        if (this.level().isClientSide() || !(this.level() instanceof ServerLevel serverLevel)) {
            return false;
        }
        if (!this.isAlive() || !this.isSpotActive()) {
            return false;
        }
        final ItemStack display = this.getDisplayItem();
        if (display.isEmpty()) {
            return false;
        }
        final ItemStack copy = display.copy();
        if (!canFitAll(player.getInventory(), copy) || !player.getInventory().add(copy)) {
            player.displayClientMessage(Component.translatable("message.frontmine.loot.inventory_full"), true);
            return false;
        }

        player.inventoryMenu.broadcastChanges();
        serverLevel.playSound(
                null,
                player.getX(), player.getY(), player.getZ(),
                SoundEvents.ITEM_PICKUP,
                SoundSource.PLAYERS,
                0.2f,
                ((serverLevel.random.nextFloat() - serverLevel.random.nextFloat()) * 0.7f + 1.0f) * 2.0f
        );

        final LootSpotMode mode = this.getMode();
        if (this.infinite) {
            if (mode == LootSpotMode.SHOWCASE) {
                final ItemStack nextDisplay = this.showcaseItem.isEmpty() ? display.copy() : this.showcaseItem.copy();
                this.setDisplayItem(nextDisplay);
                this.setSpotActive(true);
                this.readyAtGameTime = 0L;
            } else {
                this.rollAndActivate(serverLevel);
            }
        } else if (this.manualRespawn) {
            this.setSpotActive(false);
            this.setDisplayItem(ItemStack.EMPTY);
            this.readyAtGameTime = 0L;
        } else if (mode == LootSpotMode.SHOWCASE && this.respawnTicks == 0) {
            this.discard();
        } else if (mode == LootSpotMode.LOOT_SPOT && this.respawnTicks == 0) {
            this.rollAndActivate(serverLevel);
        } else {
            this.setSpotActive(false);
            this.setDisplayItem(ItemStack.EMPTY);
            this.readyAtGameTime = serverLevel.getGameTime() + this.respawnTicks;
        }
        return true;
    }

    private static boolean canFitAll(final Inventory inv, final ItemStack stack) {
        if (stack.isEmpty()) {
            return false;
        }
        int remaining = stack.getCount();
        final int maxStack = Math.min(stack.getMaxStackSize(), inv.getMaxStackSize());
        if (maxStack <= 0) {
            return false;
        }
        final boolean stackable = stack.isStackable();
        for (int i = 0; i < inv.items.size(); i++) {
            final ItemStack slot = inv.items.get(i);
            if (slot.isEmpty()) {
                remaining -= maxStack;
            } else if (stackable && slot.isStackable()
                    && ItemStack.isSameItemSameTags(slot, stack) && slot.getCount() < maxStack) {
                remaining -= (maxStack - slot.getCount());
            }
            if (remaining <= 0) {
                return true;
            }
        }
        return false;
    }

    // ------------------------------------------------------------------
    // Synced accessors
    // ------------------------------------------------------------------

    public ItemStack getDisplayItem() {
        return this.entityData.get(DATA_DISPLAY_ITEM);
    }

    public void setDisplayItem(final ItemStack stack) {
        this.entityData.set(DATA_DISPLAY_ITEM, stack == null ? ItemStack.EMPTY : stack.copy());
    }

    /** Returns {@code (yaw, pitch, roll)} in degrees. */
    public Vector3f getRotation() {
        return this.entityData.get(DATA_ROTATION);
    }

    /** Sets {@code (yaw, pitch, roll)} in degrees; always allocates a fresh Vector3f so SynchedEntityData marks dirty. */
    public void setRotation(final float yaw, final float pitch, final float roll) {
        final float y = Float.isFinite(yaw) ? yaw : 0.0f;
        final float p = Float.isFinite(pitch) ? pitch : 0.0f;
        final float r = Float.isFinite(roll) ? roll : 0.0f;
        this.entityData.set(DATA_ROTATION, new Vector3f(y, p, r));
    }

    public float getScale() {
        return this.entityData.get(DATA_SCALE);
    }

    public void setScale(final float scale) {
        final float clamped = Float.isFinite(scale) ? Mth.clamp(scale, MIN_SCALE, MAX_SCALE) : 1.0f;
        this.entityData.set(DATA_SCALE, clamped);
    }

    public boolean isSpotActive() {
        return this.entityData.get(DATA_ACTIVE);
    }

    public void setSpotActive(final boolean active) {
        this.entityData.set(DATA_ACTIVE, active);
    }

    /** Raw per-spot color override ({@code -1} = use SERVER config default). */
    public int getRingColorOverride() {
        return this.entityData.get(DATA_RING_COLOR);
    }

    public void setRingColorOverride(final int rgbOrNegOne) {
        this.entityData.set(DATA_RING_COLOR, rgbOrNegOne < 0 ? -1 : (rgbOrNegOne & 0xFFFFFF));
    }

    public int getEffectiveRingColor() {
        final int override = this.getRingColorOverride();
        return override >= 0 ? (override & 0xFFFFFF) : PhysModServerConfig.getLootRingColor();
    }

    /** Raw per-spot charge ticks override ({@code < 0} = use SERVER config default). */
    public int getChargeTicksOverride() {
        return this.entityData.get(DATA_CHARGE_TICKS);
    }

    public void setChargeTicksOverride(final int ticksOrNegOne) {
        this.entityData.set(DATA_CHARGE_TICKS, ticksOrNegOne < 0 ? -1 : Mth.clamp(ticksOrNegOne, 0, 200));
    }

    public int getEffectiveChargeTicks() {
        final int override = this.getChargeTicksOverride();
        return override >= 0 ? override : PhysModServerConfig.getLootChargeTicks();
    }

    /** Raw per-spot ring radius override ({@code <= 0} = use SERVER config default). */
    public float getRingRadiusOverride() {
        return this.entityData.get(DATA_RING_RADIUS);
    }

    public void setRingRadiusOverride(final float radiusOrNonPositive) {
        if (!Float.isFinite(radiusOrNonPositive) || radiusOrNonPositive <= 0.0f) {
            this.entityData.set(DATA_RING_RADIUS, -1.0f);
        } else {
            this.entityData.set(DATA_RING_RADIUS, Mth.clamp(radiusOrNonPositive, 0.1f, 0.8f));
        }
    }

    public float getEffectiveRingRadius() {
        final float override = this.getRingRadiusOverride();
        return override > 0.0f ? override : (float) PhysModServerConfig.getLootRingHitRadius();
    }

    public LootSpotMode getMode() {
        return LootSpotMode.byOrdinal(this.entityData.get(DATA_MODE));
    }

    public void setMode(final LootSpotMode mode) {
        this.entityData.set(DATA_MODE, (mode == null ? LootSpotMode.LOOT_SPOT : mode).ordinal());
    }

    public boolean isShowRing() {
        return this.entityData.get(DATA_SHOW_RING);
    }

    public void setShowRing(final boolean showRing) {
        this.entityData.set(DATA_SHOW_RING, showRing);
    }

    // ------------------------------------------------------------------
    // Server-only accessors
    // ------------------------------------------------------------------

    public String getSpotId() {
        if (this.spotId == null || this.spotId.isBlank()) {
            this.spotId = generateDefaultSpotId();
        }
        return this.spotId;
    }

    public void setSpotId(final String id) {
        this.spotId = (id == null || id.isBlank()) ? generateDefaultSpotId() : id.trim();
    }

    public List<LootPoolEntry> getPool() {
        return Collections.unmodifiableList(this.pool);
    }

    public boolean addPoolEntry(final ItemStack stack, final int weight) {
        if (stack == null || stack.isEmpty() || this.pool.size() >= MAX_POOL_ENTRIES) {
            return false;
        }
        this.pool.add(new LootPoolEntry(stack.copy(), Math.max(1, weight)));
        return true;
    }

    public void clearPool() {
        this.pool.clear();
    }

    public void replacePool(final List<LootPoolEntry> entries) {
        this.pool.clear();
        if (entries == null) {
            return;
        }
        final int limit = Math.min(entries.size(), MAX_POOL_ENTRIES);
        for (int i = 0; i < limit; i++) {
            final LootPoolEntry e = entries.get(i);
            if (e != null && !e.stack().isEmpty()) {
                this.pool.add(new LootPoolEntry(e.stack().copy(), Math.max(1, e.weight())));
            }
        }
    }

    @Nullable
    public ResourceLocation getLootTableId() {
        return this.lootTableId;
    }

    public void setLootTableId(@Nullable final ResourceLocation lootTableId) {
        this.lootTableId = lootTableId;
    }

    public int getEmptyWeight() {
        return this.emptyWeight;
    }

    public void setEmptyWeight(final int emptyWeight) {
        this.emptyWeight = Math.max(0, emptyWeight);
    }

    public int getRespawnTicks() {
        return this.respawnTicks;
    }

    public void setRespawnTicks(final int ticks) {
        this.respawnTicks = Mth.clamp(ticks, 0, MAX_RESPAWN_TICKS);
    }

    public boolean isInfinite() {
        return this.infinite;
    }

    public void setInfinite(final boolean infinite) {
        this.infinite = infinite;
        if (infinite) {
            this.manualRespawn = false;
        }
    }

    public boolean isManualRespawn() {
        return this.manualRespawn;
    }

    public void setManualRespawn(final boolean manualRespawn) {
        this.manualRespawn = manualRespawn;
        if (manualRespawn) {
            this.infinite = false;
            this.readyAtGameTime = 0L;
        }
    }

    public long getReadyAtGameTime() {
        return this.readyAtGameTime;
    }

    public void setReadyAtGameTime(final long readyAtGameTime) {
        this.readyAtGameTime = Math.max(0L, readyAtGameTime);
    }

    public long getRemainingRespawnTicks(final long currentGameTime) {
        if (this.isSpotActive() || this.readyAtGameTime <= 0L) {
            return 0L;
        }
        return Math.max(0L, this.readyAtGameTime - currentGameTime);
    }

    public ItemStack getShowcaseItem() {
        return this.showcaseItem;
    }

    public void setShowcaseItem(final ItemStack stack) {
        this.showcaseItem = stack == null ? ItemStack.EMPTY : stack.copy();
    }

    private String generateDefaultSpotId() {
        final String hex = Long.toHexString(this.uuid.getLeastSignificantBits());
        final String suffix = hex.length() >= 4 ? hex.substring(hex.length() - 4) : String.format(Locale.ROOT, "%04x", this.uuid.hashCode() & 0xFFFF);
        return "spot_" + suffix.toLowerCase(Locale.ROOT);
    }

    // ------------------------------------------------------------------
    // NBT Persistence (full NBT preservation, survives server restarts)
    // ------------------------------------------------------------------

    @Override
    protected void addAdditionalSaveData(final CompoundTag tag) {
        tag.putString("SpotId", this.getSpotId());
        tag.putString("Mode", this.getMode().serializedName());

        final ItemStack display = this.getDisplayItem();
        if (!display.isEmpty()) {
            tag.put("DisplayItem", display.save(new CompoundTag()));
        }
        if (!this.showcaseItem.isEmpty()) {
            tag.put("ShowcaseItem", this.showcaseItem.save(new CompoundTag()));
        }

        // W1 (6.1 audit): store 3-axis display rotation under "ItemRotation" so it never collides
        // with vanilla Entity's root 2-float "Rotation" tag ([yRot, xRot]).
        final Vector3f rot = this.getRotation();
        final ListTag rotList = new ListTag();
        rotList.add(FloatTag.valueOf(rot.x));
        rotList.add(FloatTag.valueOf(rot.y));
        rotList.add(FloatTag.valueOf(rot.z));
        tag.put("ItemRotation", rotList);

        tag.putFloat("Scale", this.getScale());
        tag.putBoolean("Active", this.isSpotActive());
        tag.putInt("RingColor", this.getRingColorOverride());
        tag.putInt("ChargeTicks", this.getChargeTicksOverride());
        tag.putFloat("RingRadius", this.getRingRadiusOverride());
        tag.putBoolean("ShowRing", this.isShowRing());

        final ListTag poolList = new ListTag();
        final int limit = Math.min(this.pool.size(), MAX_POOL_ENTRIES);
        for (int i = 0; i < limit; i++) {
            poolList.add(this.pool.get(i).toTag());
        }
        tag.put("Pool", poolList);

        if (this.lootTableId != null) {
            tag.putString("LootTable", this.lootTableId.toString());
        }
        tag.putInt("EmptyWeight", this.emptyWeight);
        tag.putInt("RespawnTicks", this.respawnTicks);
        tag.putBoolean("Infinite", this.infinite);
        tag.putBoolean("ManualRespawn", this.manualRespawn);
        tag.putLong("ReadyAtGameTime", this.readyAtGameTime);
        if (this.lastShipWorldPos != null) {
            tag.putDouble("LastShipWorldX", this.lastShipWorldPos.x);
            tag.putDouble("LastShipWorldY", this.lastShipWorldPos.y);
            tag.putDouble("LastShipWorldZ", this.lastShipWorldPos.z);
            tag.putFloat("LastShipWorldYaw", this.lastShipWorldYaw);
            if (this.lastShipId >= 0L) {
                tag.putLong("LastShipId", this.lastShipId);
            }
        }
    }

    @Override
    protected void readAdditionalSaveData(final CompoundTag tag) {
        if (tag.contains("SpotId", Tag.TAG_STRING) && !tag.getString("SpotId").isBlank()) {
            this.spotId = tag.getString("SpotId").trim();
        } else {
            this.spotId = generateDefaultSpotId();
        }

        if (tag.contains("Mode", Tag.TAG_STRING)) {
            this.setMode(LootSpotMode.fromName(tag.getString("Mode")));
        } else if (tag.contains("Mode", Tag.TAG_INT)) {
            this.setMode(LootSpotMode.byOrdinal(tag.getInt("Mode")));
        } else {
            this.setMode(LootSpotMode.LOOT_SPOT);
        }

        if (tag.contains("DisplayItem", Tag.TAG_COMPOUND)) {
            this.setDisplayItem(ItemStack.of(tag.getCompound("DisplayItem")));
        } else {
            this.setDisplayItem(ItemStack.EMPTY);
        }

        if (tag.contains("ShowcaseItem", Tag.TAG_COMPOUND)) {
            this.showcaseItem = ItemStack.of(tag.getCompound("ShowcaseItem"));
        } else {
            this.showcaseItem = ItemStack.EMPTY;
        }

        if (tag.contains("ItemRotation", Tag.TAG_LIST)) {
            final ListTag rotList = tag.getList("ItemRotation", Tag.TAG_FLOAT);
            if (rotList.size() >= 3) {
                this.setRotation(rotList.getFloat(0), rotList.getFloat(1), rotList.getFloat(2));
            } else {
                this.setRotation(0.0f, 0.0f, 0.0f);
            }
        } else if (tag.contains("Rotation", Tag.TAG_LIST)) {
            // Legacy 0.1.10 fallback: only honor 3-float lists (vanilla Entity uses 2 floats).
            final ListTag rotList = tag.getList("Rotation", Tag.TAG_FLOAT);
            if (rotList.size() >= 3) {
                this.setRotation(rotList.getFloat(0), rotList.getFloat(1), rotList.getFloat(2));
            } else {
                this.setRotation(0.0f, 0.0f, 0.0f);
            }
        } else {
            this.setRotation(0.0f, 0.0f, 0.0f);
        }

        if (tag.contains("Scale", Tag.TAG_FLOAT)) {
            this.setScale(tag.getFloat("Scale"));
        } else {
            this.setScale(1.0f);
        }

        this.setSpotActive(tag.getBoolean("Active"));
        this.setRingColorOverride(tag.contains("RingColor", Tag.TAG_INT) ? tag.getInt("RingColor") : -1);
        this.setChargeTicksOverride(tag.contains("ChargeTicks", Tag.TAG_INT) ? tag.getInt("ChargeTicks") : -1);
        this.setRingRadiusOverride(tag.contains("RingRadius", Tag.TAG_FLOAT) ? tag.getFloat("RingRadius") : -1.0f);
        if (tag.contains("ShowRing")) {
            this.setShowRing(tag.getBoolean("ShowRing"));
        } else {
            this.setShowRing(true);
        }

        this.pool.clear();
        if (tag.contains("Pool", Tag.TAG_LIST)) {
            final ListTag poolList = tag.getList("Pool", Tag.TAG_COMPOUND);
            final int count = Math.min(poolList.size(), MAX_POOL_ENTRIES);
            for (int i = 0; i < count; i++) {
                final LootPoolEntry entry = LootPoolEntry.fromTag(poolList.getCompound(i));
                if (entry != null) {
                    this.pool.add(entry);
                }
            }
        }

        if (tag.contains("LootTable", Tag.TAG_STRING)) {
            this.lootTableId = ResourceLocation.tryParse(tag.getString("LootTable"));
        } else {
            this.lootTableId = null;
        }

        this.emptyWeight = Math.max(0, tag.getInt("EmptyWeight"));
        this.respawnTicks = tag.contains("RespawnTicks", Tag.TAG_INT)
                ? Mth.clamp(tag.getInt("RespawnTicks"), 0, MAX_RESPAWN_TICKS)
                : DEFAULT_LOOT_RESPAWN_TICKS;
        this.infinite = tag.getBoolean("Infinite");
        this.manualRespawn = !this.infinite && tag.getBoolean("ManualRespawn");
        this.readyAtGameTime = this.manualRespawn ? 0L : Math.max(0L, tag.getLong("ReadyAtGameTime"));
        if (tag.contains("LastShipWorldX") && tag.contains("LastShipWorldY") && tag.contains("LastShipWorldZ")) {
            final double lx = tag.getDouble("LastShipWorldX");
            final double ly = tag.getDouble("LastShipWorldY");
            final double lz = tag.getDouble("LastShipWorldZ");
            if (Double.isFinite(lx) && Double.isFinite(ly) && Double.isFinite(lz)) {
                this.lastShipWorldPos = new Vec3(lx, ly, lz);
                final float lyaw = tag.getFloat("LastShipWorldYaw");
                this.lastShipWorldYaw = Float.isFinite(lyaw) ? lyaw : 0.0f;
                this.lastShipId = tag.contains("LastShipId", Tag.TAG_LONG) ? tag.getLong("LastShipId") : -1L;
            } else {
                this.lastShipWorldPos = null;
                this.lastShipId = -1L;
            }
        } else {
            this.lastShipWorldPos = null;
            this.lastShipId = -1L;
        }
    }
}
