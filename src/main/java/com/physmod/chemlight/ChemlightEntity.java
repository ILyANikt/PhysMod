package com.physmod.chemlight;

import com.physmod.config.PhysModServerConfig;
import com.physmod.registry.ModEntities;
import com.physmod.registry.ModItems;
import net.minecraft.core.particles.DustParticleOptions;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.Tag;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.network.syncher.EntityDataAccessor;
import net.minecraft.network.syncher.EntityDataSerializers;
import net.minecraft.network.syncher.SynchedEntityData;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.tags.DamageTypeTags;
import net.minecraft.util.Mth;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.MoverType;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.Vec3;
import net.minecraftforge.network.NetworkHooks;
import net.minecraftforge.registries.RegistryObject;
import org.joml.Vector3f;

/**
 * Thrown physical chemical glowstick entity ({@code frontmine:chemlight}).
 *
 * <p>Simulates gravity ({@value #GRAVITY}), soft elastic wall/floor bounces ({@value #BOUNCE_DAMPING}),
 * clean settling with realistic resting yaw/roll, finite burn lifetime with smooth final-100-tick
 * fade-out, subtle colored particles, and full NBT persistence across chunk unloads and restarts.
 * Dedicated-server safe (zero client-only imports).
 */
public class ChemlightEntity extends Entity {

    public static final double GRAVITY = 0.04d;
    public static final double BOUNCE_DAMPING = 0.42d;
    public static final double AIR_DRAG = 0.985d;
    public static final double WATER_DRAG = 0.86d;
    public static final double GROUND_FRICTION = 0.68d;
    public static final double SETTLE_SPEED_SQ = 0.0012d;
    public static final int FADE_OUT_TICKS = 100;
    public static final int SPENT_DESPAWN_TICKS = 60;
    public static final double MAX_LIGHT_RANGE = 96.0d;

    private static final EntityDataAccessor<Integer> DATA_COLOR_INDEX =
            SynchedEntityData.defineId(ChemlightEntity.class, EntityDataSerializers.INT);
    private static final EntityDataAccessor<Integer> DATA_REMAINING_TICKS =
            SynchedEntityData.defineId(ChemlightEntity.class, EntityDataSerializers.INT);
    private static final EntityDataAccessor<Integer> DATA_MAX_TICKS =
            SynchedEntityData.defineId(ChemlightEntity.class, EntityDataSerializers.INT);
    private static final EntityDataAccessor<Boolean> DATA_RESTING =
            SynchedEntityData.defineId(ChemlightEntity.class, EntityDataSerializers.BOOLEAN);
    private static final EntityDataAccessor<Float> DATA_REST_YAW =
            SynchedEntityData.defineId(ChemlightEntity.class, EntityDataSerializers.FLOAT);
    private static final EntityDataAccessor<Float> DATA_REST_ROLL =
            SynchedEntityData.defineId(ChemlightEntity.class, EntityDataSerializers.FLOAT);
    private static final EntityDataAccessor<Boolean> DATA_SPENT =
            SynchedEntityData.defineId(ChemlightEntity.class, EntityDataSerializers.BOOLEAN);
    private static final EntityDataAccessor<Boolean> DATA_INFRARED =
            SynchedEntityData.defineId(ChemlightEntity.class, EntityDataSerializers.BOOLEAN);

    /** Authoritative server-side remaining burn ticks (synced periodically to minimize packet traffic). */
    private int serverRemainingTicks = 2400;
    /** Client-side smoothly decremented remaining ticks kept synchronized with {@link #DATA_REMAINING_TICKS}. */
    private int clientRemainingTicks = 2400;
    /** Server-side lifetime counter for thrown spent sticks (discards at {@value #SPENT_DESPAWN_TICKS}). */
    private int spentAgeTicks = 0;
    private int bounceSoundCooldown = 0;

    // Pending server correction target (consumed over its interpolation window; client prediction
    // hard-snaps to it only on genuine desync, never for routine delayed packets)
    private int lerpSteps;
    private double lerpX;
    private double lerpY;
    private double lerpZ;

    /**
     * Squared drift threshold beyond which client prediction hard-snaps to the pending server
     * position. Deliberately well above the normal network-delay lead so routine (delayed) server
     * packets never yank the predicted projectile backward — only a genuine desync (a bounce or
     * teleport the client missed) snaps. The old 1.5-block threshold was smaller than the lead a
     * fast throw builds up over network latency, so the client kept snapping back to stale server
     * positions and only reconciled at the landing spot after the fact (delayed pop-in).
     */
    private static final double CLIENT_LERP_CORRECTION_DIST_SQ = 3.0d * 3.0d;

    // Visual tumble state (pure float scalars, safe on both sides, read by ChemlightEntityRenderer)
    public float spinAngle;
    public float prevSpinAngle;
    public float tumblePitch;
    public float prevTumblePitch;

    public ChemlightEntity(final EntityType<? extends ChemlightEntity> entityType, final Level level) {
        super(entityType, level);
        this.blocksBuilding = false;
        final int defaultDuration = Math.max(100, PhysModServerConfig.getChemlightBurnDurationTicks());
        this.serverRemainingTicks = defaultDuration;
        this.clientRemainingTicks = defaultDuration;
    }

    public ChemlightEntity(final Level level, final double x, final double y, final double z,
                           final ChemlightVariant variant, final int burnDurationTicks) {
        this(level, x, y, z, variant, burnDurationTicks, burnDurationTicks);
    }

    public ChemlightEntity(final Level level, final double x, final double y, final double z,
                           final ChemlightVariant variant, final int remainingTicks, final int maxTicks) {
        this(ModEntities.CHEMLIGHT.get(), level);
        this.setPos(x, y, z);
        this.xo = x;
        this.yo = y;
        this.zo = z;
        this.setVariant(variant);
        this.setBurnTicks(remainingTicks, maxTicks);
        this.entityData.set(DATA_RESTING, false);
        final float initialYaw = level.random.nextFloat() * 360.0f;
        final float initialRoll = (level.random.nextFloat() - 0.5f) * 16.0f;
        this.entityData.set(DATA_REST_YAW, initialYaw);
        this.entityData.set(DATA_REST_ROLL, initialRoll);
        this.spinAngle = initialYaw;
        this.prevSpinAngle = initialYaw;
        this.tumblePitch = level.random.nextFloat() * 360.0f;
        this.prevTumblePitch = this.tumblePitch;
    }

    /**
     * Restores remaining and maximum burn lifetime separately so re-throwing a partially-burned
     * chemlight preserves its original {@code maxTicks} and fade-out proportion. Passing
     * {@code remainingTicks <= 0} initializes this entity as a thrown spent stick (zero light,
     * zero particles, bounces cleanly and discards after {@value #SPENT_DESPAWN_TICKS} ticks).
     */
    public void setBurnTicks(final int remainingTicks, final int maxTicks) {
        final int clampedMax = Mth.clamp(maxTicks, 20, 24000);
        if (remainingTicks <= 0) {
            this.serverRemainingTicks = 0;
            this.clientRemainingTicks = 0;
            this.spentAgeTicks = 0;
            this.entityData.set(DATA_MAX_TICKS, clampedMax);
            this.entityData.set(DATA_REMAINING_TICKS, 0);
            this.entityData.set(DATA_SPENT, true);
        } else {
            final int clampedRemaining = Mth.clamp(remainingTicks, 1, clampedMax);
            this.serverRemainingTicks = clampedRemaining;
            this.clientRemainingTicks = clampedRemaining;
            this.spentAgeTicks = 0;
            this.entityData.set(DATA_MAX_TICKS, clampedMax);
            this.entityData.set(DATA_REMAINING_TICKS, clampedRemaining);
            this.entityData.set(DATA_SPENT, false);
        }
    }

    @Override
    protected void defineSynchedData() {
        final int defaultDuration = Math.max(100, PhysModServerConfig.getChemlightBurnDurationTicks());
        this.entityData.define(DATA_COLOR_INDEX, ChemlightVariant.LIME.index());
        this.entityData.define(DATA_REMAINING_TICKS, defaultDuration);
        this.entityData.define(DATA_MAX_TICKS, defaultDuration);
        this.entityData.define(DATA_RESTING, false);
        this.entityData.define(DATA_REST_YAW, 0.0f);
        this.entityData.define(DATA_REST_ROLL, 0.0f);
        this.entityData.define(DATA_SPENT, false);
        this.entityData.define(DATA_INFRARED, false);
    }

    @Override
    public void onSyncedDataUpdated(final EntityDataAccessor<?> key) {
        super.onSyncedDataUpdated(key);
        if (DATA_REMAINING_TICKS.equals(key)) {
            this.clientRemainingTicks = Math.max(0, this.entityData.get(DATA_REMAINING_TICKS));
        } else if (DATA_SPENT.equals(key) && this.entityData.get(DATA_SPENT)) {
            this.clientRemainingTicks = 0;
        }
    }

    /**
     * Launches this chemlight from {@code thrower} using grenade-style pitch/yaw velocity plus a
     * subtle fraction of the thrower's momentum.
     */
    public void shootFromThrower(final Entity thrower, final float pitchDeg, final float yawDeg,
                                 final float pitchOffsetDeg, final float speed, final float inaccuracy) {
        final float sinYaw = Mth.sin(yawDeg * Mth.DEG_TO_RAD);
        final float cosYaw = Mth.cos(yawDeg * Mth.DEG_TO_RAD);
        final float cosPitch = Mth.cos(pitchDeg * Mth.DEG_TO_RAD);
        final float sinPitch = Mth.sin((pitchDeg + pitchOffsetDeg) * Mth.DEG_TO_RAD);

        double dx = -sinYaw * cosPitch;
        double dy = -sinPitch;
        double dz = cosYaw * cosPitch;
        final double len = Math.sqrt(dx * dx + dy * dy + dz * dz);
        if (len > 1.0e-6d) {
            dx /= len;
            dy /= len;
            dz /= len;
        }
        final double spread = inaccuracy * 0.0075d;
        dx += this.random.triangle(0.0d, spread);
        dy += this.random.triangle(0.0d, spread);
        dz += this.random.triangle(0.0d, spread);

        final Vec3 throwerVel = thrower.getDeltaMovement();
        final double vx = dx * speed + throwerVel.x * 0.45d;
        final double vy = dy * speed + (thrower.onGround() ? 0.0d : throwerVel.y * 0.25d);
        final double vz = dz * speed + throwerVel.z * 0.45d;

        this.setDeltaMovement(vx, vy, vz);
        this.setYRot(yawDeg);
        this.yRotO = yawDeg;
        this.setXRot(pitchDeg);
        this.xRotO = pitchDeg;
        this.entityData.set(DATA_REST_YAW, Mth.wrapDegrees(yawDeg + (this.random.nextFloat() - 0.5f) * 60.0f));
    }

    // ------------------------------------------------------------------
    // Entity interaction, persistence & culling flags
    // ------------------------------------------------------------------

    @Override
    public boolean isPickable() {
        return !this.isSpent();
    }

    @Override
    public float getPickRadius() {
        return 0.15f;
    }

    @Override
    public InteractionResult interact(final Player player, final InteractionHand hand) {
        if (!this.isAlive() || this.isRemoved() || player.isSpectator() || this.isSpent()) {
            return InteractionResult.PASS;
        }
        if (!this.level().isClientSide()) {
            final ItemStack stack = this.createPickedUpStack();
            if (!stack.isEmpty() && !player.getInventory().add(stack)) {
                player.drop(stack, false);
            }
            this.level().playSound(
                    null,
                    this.getX(),
                    this.getY(),
                    this.getZ(),
                    SoundEvents.ITEM_PICKUP,
                    SoundSource.PLAYERS,
                    0.45f,
                    1.15f
            );
            this.discard();
        }
        return InteractionResult.sidedSuccess(this.level().isClientSide());
    }

    /**
     * Builds the {@link ItemStack} returned when a player right-clicks a lit chemlight to pick it up,
     * returning an ACTIVATED stack preserving exact {@code RemainingTicks} and {@code MaxTicks} in NBT.
     * Returns {@link ItemStack#EMPTY} if this chemlight is spent.
     */
    public ItemStack createPickedUpStack() {
        if (this.isSpent()) {
            return ItemStack.EMPTY;
        }
        final RegistryObject<Item> itemReg = this.isInfrared()
                ? ModItems.IR_CHEMLIGHT
                : ModItems.DYED_CHEMLIGHTS.get(this.getVariant().dyeColor());
        if (itemReg == null) {
            return ItemStack.EMPTY;
        }
        final ItemStack stack = new ItemStack(itemReg.get());
        final int maxTicks = Mth.clamp(this.getMaxTicks(), 20, 24000);
        final int remainingTicks = Mth.clamp(this.getRemainingTicks(), 1, maxTicks);
        ChemlightItem.activateStack(stack, remainingTicks, maxTicks);
        return stack;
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
    public boolean isInvulnerableTo(final DamageSource source) {
        return !source.is(DamageTypeTags.BYPASSES_INVULNERABILITY);
    }

    @Override
    public boolean hurt(final DamageSource source, final float amount) {
        if (source.is(DamageTypeTags.BYPASSES_INVULNERABILITY)) {
            this.discard();
            return true;
        }
        return false;
    }

    @Override
    public boolean shouldBeSaved() {
        return true;
    }

    @Override
    public boolean shouldRenderAtSqrDistance(final double distanceSqr) {
        final double view = MAX_LIGHT_RANGE * getViewScale();
        return distanceSqr < view * view;
    }

    @Override
    public Packet<ClientGamePacketListener> getAddEntityPacket() {
        return NetworkHooks.getEntitySpawningPacket(this);
    }

    @Override
    public void lerpTo(final double x, final double y, final double z,
                       final float yRot, final float xRot, final int steps, final boolean teleport) {
        this.lerpX = x;
        this.lerpY = y;
        this.lerpZ = z;
        if (teleport) {
            // Hard teleport (e.g. /tp): snap immediately instead of waiting for a >1.5-block drift.
            this.setPos(x, y, z);
            this.lerpSteps = 0;
        } else {
            this.lerpSteps = Math.max(1, steps);
        }
    }

    // ------------------------------------------------------------------
    // Tick: physics, bounce, settle, lifetime burn-down & particles
    // ------------------------------------------------------------------

    @Override
    public void tick() {
        this.xo = this.getX();
        this.yo = this.getY();
        this.zo = this.getZ();
        this.prevSpinAngle = this.spinAngle;
        this.prevTumblePitch = this.tumblePitch;

        super.tick();

        if (this.bounceSoundCooldown > 0) {
            this.bounceSoundCooldown--;
        }

        // Server-authoritative lifetime burn-down / spent disposal countdown
        if (!this.level().isClientSide) {
            if (this.entityData.get(DATA_SPENT)) {
                this.spentAgeTicks++;
                if (this.spentAgeTicks >= SPENT_DESPAWN_TICKS) {
                    this.discard();
                    return;
                }
            } else {
                this.serverRemainingTicks--;
                if (this.serverRemainingTicks <= 0) {
                    this.discard();
                    return;
                }
                // Sync remaining ticks at 1 Hz during steady burn, and 5 Hz in the final 100-tick fade-out
                if ((this.serverRemainingTicks <= FADE_OUT_TICKS && (this.serverRemainingTicks % 4 == 0))
                        || (this.serverRemainingTicks % 20 == 0)) {
                    this.entityData.set(DATA_REMAINING_TICKS, this.serverRemainingTicks);
                }
            }
        } else {
            if (this.isSpent()) {
                this.clientRemainingTicks = 0;
            } else if (this.clientRemainingTicks > 0) {
                this.clientRemainingTicks--;
            }
        }

        // Client-side prediction is authoritative: the physics below integrates every tick from the
        // synced launch state, so the stick is rendered continuously in flight and lands on time.
        // A pending server lerp target is consumed over its interpolation window and applied ONLY as
        // a hard snap on genuine desync (> 3 blocks); routine delayed packets are ignored so they can
        // never pull the prediction backward or hold it at the spawn point. (The old never-decremented
        // lerpSteps + >1.5-block snap rubber-banded the client to stale server positions, so the stick
        // visually popped in at the landing spot only after the server caught up.)
        if (this.level().isClientSide && this.lerpSteps > 0) {
            --this.lerpSteps;
            final double cx = this.lerpX - this.getX();
            final double cy = this.lerpY - this.getY();
            final double cz = this.lerpZ - this.getZ();
            if (cx * cx + cy * cy + cz * cz > CLIENT_LERP_CORRECTION_DIST_SQ) {
                this.setPos(this.lerpX, this.lerpY, this.lerpZ);
                this.lerpSteps = 0;
            }
        }

        // Physics & bounce simulation (client prediction: runs every tick on both sides)
        if (this.isResting()) {
            // Wake back up if the supporting block below was removed
            if (!this.level().isClientSide
                    && this.tickCount % 5 == 0
                    && this.level().noCollision(this, this.getBoundingBox().move(0.0d, -0.05d, 0.0d))) {
                this.entityData.set(DATA_RESTING, false);
                this.setDeltaMovement(0.0d, -0.02d, 0.0d);
                this.hasImpulse = true; // sync the wake kick so client prediction matches exactly
            }
        } else {
            tickPhysics();
        }

        // Client-side tumble & subtle glow dust particles
        if (this.level().isClientSide) {
            if (!this.isResting()) {
                final Vec3 vel = this.getDeltaMovement();
                final float speed = (float) vel.length();
                final float spinStep = Mth.clamp(speed * 34.0f, 6.0f, 36.0f);
                this.spinAngle = Mth.wrapDegrees(this.spinAngle + spinStep);
                this.tumblePitch = Mth.wrapDegrees(this.tumblePitch + spinStep * 1.35f);
            }
            spawnGlowParticles();
        }
    }

    private void tickPhysics() {
        Vec3 vel = this.getDeltaMovement();
        final boolean inWater = this.isInWater();

        if (!this.isNoGravity()) {
            vel = vel.add(0.0d, -(inWater ? GRAVITY * 0.35d : GRAVITY), 0.0d);
        }

        final double preX = this.getX();
        final double preY = this.getY();
        final double preZ = this.getZ();
        final double reqVx = vel.x;
        final double reqVy = vel.y;
        final double reqVz = vel.z;

        this.move(MoverType.SELF, vel);

        final double actualDx = this.getX() - preX;
        final double actualDy = this.getY() - preY;
        final double actualDz = this.getZ() - preZ;

        double nextVx = reqVx;
        double nextVy = reqVy;
        double nextVz = reqVz;
        boolean bounced = false;
        double impactSpeed = 0.0d;

        // X wall bounce
        if (Math.abs(actualDx - reqVx) > 1.0e-4d && Math.abs(reqVx) > 0.02d) {
            nextVx = -reqVx * BOUNCE_DAMPING;
            nextVz *= 0.85d;
            bounced = true;
            impactSpeed = Math.max(impactSpeed, Math.abs(reqVx));
        }

        // Z wall bounce
        if (Math.abs(actualDz - reqVz) > 1.0e-4d && Math.abs(reqVz) > 0.02d) {
            nextVz = -reqVz * BOUNCE_DAMPING;
            nextVx *= 0.85d;
            bounced = true;
            impactSpeed = Math.max(impactSpeed, Math.abs(reqVz));
        }

        // Floor / ceiling bounce
        if (Math.abs(actualDy - reqVy) > 1.0e-4d) {
            if (reqVy < 0.0d) {
                impactSpeed = Math.max(impactSpeed, Math.abs(reqVy));
                if (Math.abs(reqVy) > 0.09d) {
                    nextVy = -reqVy * BOUNCE_DAMPING;
                    nextVx *= 0.72d;
                    nextVz *= 0.72d;
                    bounced = true;
                } else {
                    nextVy = 0.0d;
                    nextVx *= GROUND_FRICTION;
                    nextVz *= GROUND_FRICTION;
                }
            } else if (reqVy > 0.0d) {
                nextVy = -reqVy * BOUNCE_DAMPING;
                bounced = true;
                impactSpeed = Math.max(impactSpeed, Math.abs(reqVy));
            }
        }

        // Apply air/water drag
        final double drag = inWater ? WATER_DRAG : AIR_DRAG;
        nextVx *= drag;
        nextVy *= drag;
        nextVz *= drag;

        // Play soft plastic bounce clink on server
        if (bounced && !this.level().isClientSide && impactSpeed > 0.14d && this.bounceSoundCooldown == 0) {
            this.bounceSoundCooldown = 3;
            final float volume = (float) Mth.clamp(impactSpeed * 0.45d, 0.12d, 0.38d);
            final float pitch = 1.55f + this.random.nextFloat() * 0.35f;
            this.level().playSound(null, this.getX(), this.getY(), this.getZ(),
                    SoundEvents.CANDLE_PLACE, SoundSource.NEUTRAL, volume, pitch);
        }

        // Cleanly settle on ground when nearly stationary
        final double horizSpeedSq = nextVx * nextVx + nextVz * nextVz;
        if (this.onGround() && !bounced && horizSpeedSq < SETTLE_SPEED_SQ && Math.abs(nextVy) < 0.04d) {
            this.setDeltaMovement(Vec3.ZERO);
            if (!this.level().isClientSide) {
                // Capture final resting yaw/roll from travel direction or current spin
                final float restYaw = (Math.abs(reqVx) > 1.0e-4d || Math.abs(reqVz) > 1.0e-4d)
                        ? (float) (Mth.atan2(reqVx, reqVz) * Mth.RAD_TO_DEG) + (this.random.nextFloat() - 0.5f) * 35.0f
                        : this.getRestYaw();
                final float restRoll = (this.random.nextFloat() - 0.5f) * 14.0f;
                this.entityData.set(DATA_REST_YAW, Mth.wrapDegrees(restYaw));
                this.entityData.set(DATA_REST_ROLL, restRoll);
                this.entityData.set(DATA_RESTING, true);
                this.hasImpulse = true;
            }
            return;
        }

        this.setDeltaMovement(nextVx, nextVy, nextVz);
    }

    private void spawnGlowParticles() {
        if (this.isSpent() || this.isInfrared()) {
            return;
        }
        final float fade = getFadeFactor(0.0f);
        if (fade <= 0.12f) {
            return;
        }
        final int interval = this.isResting() ? 9 : 3;
        if ((this.tickCount + this.getId()) % interval != 0) {
            return;
        }
        final ChemlightVariant variant = this.getVariant();
        final float scale = this.isResting() ? 0.42f * (0.5f + 0.5f * fade) : 0.48f;
        final DustParticleOptions dust = new DustParticleOptions(
                new Vector3f(variant.red(), variant.green(), variant.blue()),
                scale
        );
        final double ox = (this.random.nextDouble() - 0.5d) * 0.14d;
        final double oy = 0.05d + this.random.nextDouble() * 0.08d;
        final double oz = (this.random.nextDouble() - 0.5d) * 0.14d;
        this.level().addParticle(dust,
                this.getX() + ox, this.getY() + oy, this.getZ() + oz,
                0.0d, 0.008d, 0.0d);
    }

    // ------------------------------------------------------------------
    // Synced state accessors & fade curve
    // ------------------------------------------------------------------

    public int getColorIndex() {
        return this.entityData.get(DATA_COLOR_INDEX);
    }

    public ChemlightVariant getVariant() {
        return ChemlightVariant.byIndex(this.getColorIndex());
    }

    public void setVariant(final ChemlightVariant variant) {
        final ChemlightVariant safe = variant == null ? ChemlightVariant.LIME : variant;
        this.entityData.set(DATA_COLOR_INDEX, safe.index());
    }

    public int getRemainingTicks() {
        if (this.entityData.get(DATA_SPENT)) {
            return 0;
        }
        return this.level().isClientSide ? this.clientRemainingTicks : this.serverRemainingTicks;
    }

    public int getMaxTicks() {
        return Math.max(1, this.entityData.get(DATA_MAX_TICKS));
    }

    /** Returns {@code true} if this entity is a thrown spent stick (zero light, zero particles, unpickable). */
    public boolean isSpent() {
        return this.entityData.get(DATA_SPENT) || this.getRemainingTicks() <= 0;
    }

    /** Returns {@code true} if this entity is an Infrared (IR) chemlight visible only through NVG / IR optics. */
    public boolean isInfrared() {
        return this.entityData.get(DATA_INFRARED);
    }

    public void setInfrared(final boolean infrared) {
        this.entityData.set(DATA_INFRARED, infrared);
    }

    public boolean isResting() {
        return this.entityData.get(DATA_RESTING);
    }

    public float getRestYaw() {
        return this.entityData.get(DATA_REST_YAW);
    }

    public float getRestRoll() {
        return this.entityData.get(DATA_REST_ROLL);
    }

    /**
     * Smooth normalized light brightness in {@code [0, 1]}: full brightness throughout normal burn,
     * then smoothly eases down to 0 over the final {@value #FADE_OUT_TICKS} ticks. Always {@code 0}
     * when {@link #isSpent()}.
     */
    public float getFadeFactor(final float partialTick) {
        if (this.isSpent()) {
            return 0.0f;
        }
        final float rem = Math.max(0.0f, (float) getRemainingTicks() - partialTick);
        if (rem <= 0.0f) {
            return 0.0f;
        }
        final int fadeWindow = Math.min(FADE_OUT_TICKS, getMaxTicks());
        if (fadeWindow <= 0 || rem >= (float) fadeWindow) {
            return 1.0f;
        }
        final float t = Mth.clamp(rem / (float) fadeWindow, 0.0f, 1.0f);
        // Smoothstep curve for natural chemical reaction decay
        float smooth = t * t * (3.0f - 2.0f * t);
        // Subtle chemical sputter in the final 25 ticks
        if (rem < 25.0f) {
            final float flicker = 0.88f + 0.12f * Mth.sin((rem + (float) (this.getId() & 31)) * 1.35f);
            smooth *= flicker;
        }
        return Mth.clamp(smooth, 0.0f, 1.0f);
    }

    // ------------------------------------------------------------------
    // NBT Persistence (survives chunk unload & server restart)
    // ------------------------------------------------------------------

    @Override
    protected void addAdditionalSaveData(final CompoundTag tag) {
        tag.putInt("ColorIndex", this.getColorIndex());
        tag.putInt("RemainingTicks", Math.max(0, this.serverRemainingTicks));
        tag.putInt("MaxTicks", this.getMaxTicks());
        tag.putBoolean("Spent", this.entityData.get(DATA_SPENT));
        tag.putInt("SpentAgeTicks", Math.max(0, this.spentAgeTicks));
        tag.putBoolean("Resting", this.isResting());
        tag.putFloat("RestYaw", this.getRestYaw());
        tag.putFloat("RestRoll", this.getRestRoll());
        tag.putBoolean("Infrared", this.isInfrared());
    }

    @Override
    protected void readAdditionalSaveData(final CompoundTag tag) {
        final int colorIdx = tag.contains("ColorIndex", Tag.TAG_INT)
                ? Mth.clamp(tag.getInt("ColorIndex"), 0, 15)
                : ChemlightVariant.LIME.index();
        this.entityData.set(DATA_COLOR_INDEX, colorIdx);
        this.entityData.set(DATA_INFRARED, tag.getBoolean("Infrared"));

        final int defaultDuration = Math.max(100, PhysModServerConfig.getChemlightBurnDurationTicks());
        final int maxTicks = tag.contains("MaxTicks", Tag.TAG_INT)
                ? Mth.clamp(tag.getInt("MaxTicks"), 1, 24000)
                : defaultDuration;
        final int remaining = tag.contains("RemainingTicks", Tag.TAG_INT)
                ? Mth.clamp(tag.getInt("RemainingTicks"), 0, maxTicks)
                : maxTicks;
        final boolean spent = tag.getBoolean("Spent") || remaining <= 0;

        this.spentAgeTicks = tag.contains("SpentAgeTicks", Tag.TAG_INT)
                ? Mth.clamp(tag.getInt("SpentAgeTicks"), 0, SPENT_DESPAWN_TICKS)
                : 0;
        this.serverRemainingTicks = spent ? 0 : remaining;
        this.clientRemainingTicks = spent ? 0 : remaining;
        this.entityData.set(DATA_MAX_TICKS, maxTicks);
        this.entityData.set(DATA_REMAINING_TICKS, this.serverRemainingTicks);
        this.entityData.set(DATA_SPENT, spent);

        final boolean resting = tag.getBoolean("Resting");
        this.entityData.set(DATA_RESTING, resting);

        final float restYaw = tag.contains("RestYaw", Tag.TAG_FLOAT) ? tag.getFloat("RestYaw") : 0.0f;
        final float restRoll = tag.contains("RestRoll", Tag.TAG_FLOAT) ? tag.getFloat("RestRoll") : 0.0f;
        this.entityData.set(DATA_REST_YAW, Float.isFinite(restYaw) ? Mth.wrapDegrees(restYaw) : 0.0f);
        this.entityData.set(DATA_REST_ROLL, Float.isFinite(restRoll) ? Mth.clamp(restRoll, -45.0f, 45.0f) : 0.0f);
    }
}
