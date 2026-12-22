package com.physmod.flare;

import com.physmod.registry.ModEntities;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.Tag;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.network.syncher.EntityDataAccessor;
import net.minecraft.network.syncher.EntityDataSerializers;
import net.minecraft.network.syncher.SynchedEntityData;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.tags.DamageTypeTags;
import net.minecraft.util.Mth;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.MoverType;
import net.minecraft.world.entity.projectile.ProjectileUtil;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.EntityHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraftforge.network.NetworkHooks;
import org.jetbrains.annotations.Nullable;

import java.util.List;
import java.util.UUID;

/**
 * Physical signal flare projectile entity ({@code frontmine:flare_projectile}).
 *
 * <p>Implements a 2-phase trajectory plus improvised thermal weapon impact:
 * <ol>
 *   <li><b>Phase 1 — Ballistic Launch</b> ({@code !isParachuteDeployed()}):
 *       climbs rapidly ({@code gravity = 0.042}, {@code drag = 0.992}). Direct hits on entities deal
 *       {@code 6.0F} thermal damage + 6s fire and shatter immediately; direct fast impacts on blocks
 *       shatter with thermal splash ({@code 4.0F} + 4s fire within {@code 1.5} blocks) and burn out
 *       immediately with zero lingering ground light.</li>
 *   <li><b>Phase 2 — Parachute Descent</b> (at apogee with {@code vy <= 0.12 && flightAge >= 12}
 *       and open sky / high altitude clearance):
 *       automatically deploys a mini-parachute ({@link #DATA_PARACHUTE}), slowing descent to a very
 *       gentle {@code vy = -0.032} blocks/tick (~0.64 m/s) for ~45–60 seconds of smooth sky
 *       illumination. Touching down gently clamps remaining lifetime to at most 60 ticks (3s) of
 *       dying ember fizzle.</li>
 * </ol>
 *
 * <p>Dedicated-server safe (zero client-only imports).
 */
public class FlareProjectileEntity extends Entity {

    public static final int DEFAULT_BURN_TICKS = 1100;
    public static final int FADE_OUT_TICKS = 80;
    public static final int PARACHUTE_MIN_AGE = 12;
    public static final int GROUNDED_EMBER_TICKS = 60;

    public static final double GRAVITY = 0.042d;
    public static final double BALLISTIC_DRAG = 0.992d;
    public static final double WATER_DRAG = 0.88d;
    public static final double BOUNCE_DAMPING = 0.38d;
    public static final double GROUND_FRICTION = 0.66d;
    public static final double SETTLE_SPEED_SQ = 0.0022d;
    public static final double PARACHUTE_TRIGGER_VY = 0.12d;
    public static final double PARACHUTE_DESCENT_VY = -0.032d;
    public static final double FAST_IMPACT_SPEED = 0.35d;
    public static final double HIGH_ALTITUDE_CLEARANCE = 10.0d;

    public static final float DIRECT_HIT_DAMAGE = 6.0f;
    public static final int DIRECT_HIT_FIRE_SECONDS = 6;
    public static final double SPLASH_RADIUS = 1.5d;
    public static final float SPLASH_DAMAGE = 4.0f;
    public static final int SPLASH_FIRE_SECONDS = 4;

    public static final double MAX_LIGHT_RANGE = 256.0d;
    public static final double MAX_VIEW_RANGE = 320.0d;

    private static final EntityDataAccessor<Integer> DATA_COLOR_INDEX =
            SynchedEntityData.defineId(FlareProjectileEntity.class, EntityDataSerializers.INT);
    private static final EntityDataAccessor<Integer> DATA_REMAINING_TICKS =
            SynchedEntityData.defineId(FlareProjectileEntity.class, EntityDataSerializers.INT);
    private static final EntityDataAccessor<Integer> DATA_MAX_TICKS =
            SynchedEntityData.defineId(FlareProjectileEntity.class, EntityDataSerializers.INT);
    private static final EntityDataAccessor<Boolean> DATA_PARACHUTE =
            SynchedEntityData.defineId(FlareProjectileEntity.class, EntityDataSerializers.BOOLEAN);
    private static final EntityDataAccessor<Boolean> DATA_GROUNDED =
            SynchedEntityData.defineId(FlareProjectileEntity.class, EntityDataSerializers.BOOLEAN);

    private int serverRemainingTicks = DEFAULT_BURN_TICKS;
    private int clientRemainingTicks = DEFAULT_BURN_TICKS;
    private int flightAge = 0;
    private boolean indoorImpact = false;
    private boolean hasDeployedParachute = false;
    private int bounceSoundCooldown = 0;
    private float restYaw = 0.0f;
    @Nullable
    private UUID ownerUuid = null;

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
     * fast launch builds up over network latency, so the client kept snapping back to stale server
     * positions and only reconciled at the landing spot after the fact (delayed pop-in).
     */
    private static final double CLIENT_LERP_CORRECTION_DIST_SQ = 3.0d * 3.0d;

    // Pure-scalar visual orientation state (safe on both sides, read by ClientFlareRenderer)
    public float swayAngle;
    public float prevSwayAngle;
    public float spinAngle;
    public float prevSpinAngle;

    public FlareProjectileEntity(final EntityType<? extends FlareProjectileEntity> entityType, final Level level) {
        super(entityType, level);
        this.blocksBuilding = false;
    }

    public FlareProjectileEntity(
            final Level level,
            final double x,
            final double y,
            final double z,
            final FlareColor color,
            final int burnTicks
    ) {
        this(ModEntities.FLARE_PROJECTILE.get(), level);
        this.setPos(x, y, z);
        this.xo = x;
        this.yo = y;
        this.zo = z;
        this.setFlareColor(color);
        this.setBurnTicks(burnTicks, burnTicks);
        this.entityData.set(DATA_PARACHUTE, false);
        this.entityData.set(DATA_GROUNDED, false);
        this.restYaw = level.random.nextFloat() * 360.0f;
        this.spinAngle = this.restYaw;
        this.prevSpinAngle = this.restYaw;
    }

    public void setOwner(@Nullable final Entity owner) {
        this.ownerUuid = owner == null ? null : owner.getUUID();
    }

    @Nullable
    public UUID getOwnerUuid() {
        return this.ownerUuid;
    }

    public void setBurnTicks(final int remainingTicks, final int maxTicks) {
        final int clampedMax = Mth.clamp(maxTicks, 40, 24000);
        final int clampedRem = Mth.clamp(remainingTicks, 1, clampedMax);
        this.serverRemainingTicks = clampedRem;
        this.clientRemainingTicks = clampedRem;
        this.entityData.set(DATA_MAX_TICKS, clampedMax);
        this.entityData.set(DATA_REMAINING_TICKS, clampedRem);
    }

    /** Launches this flare along the shooter's look vector with crisp ballistic speed. */
    public void shootFromShooter(
            final Entity shooter,
            final float pitchDeg,
            final float yawDeg,
            final float speed,
            final float inaccuracy
    ) {
        final float sinYaw = Mth.sin(yawDeg * Mth.DEG_TO_RAD);
        final float cosYaw = Mth.cos(yawDeg * Mth.DEG_TO_RAD);
        final float cosPitch = Mth.cos(pitchDeg * Mth.DEG_TO_RAD);
        final float sinPitch = Mth.sin(pitchDeg * Mth.DEG_TO_RAD);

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

        final Vec3 shooterVel = shooter.getDeltaMovement();
        final double vx = dx * speed + shooterVel.x * 0.25d;
        final double vy = dy * speed + (shooter.onGround() ? 0.0d : shooterVel.y * 0.20d);
        final double vz = dz * speed + shooterVel.z * 0.25d;

        this.setDeltaMovement(vx, vy, vz);
        this.setYRot(yawDeg);
        this.yRotO = yawDeg;
        this.setXRot(pitchDeg);
        this.xRotO = pitchDeg;
        this.restYaw = Mth.wrapDegrees(yawDeg);
    }

    @Override
    protected void defineSynchedData() {
        this.entityData.define(DATA_COLOR_INDEX, FlareColor.RED.index());
        this.entityData.define(DATA_REMAINING_TICKS, DEFAULT_BURN_TICKS);
        this.entityData.define(DATA_MAX_TICKS, DEFAULT_BURN_TICKS);
        this.entityData.define(DATA_PARACHUTE, false);
        this.entityData.define(DATA_GROUNDED, false);
    }

    @Override
    public void onSyncedDataUpdated(final EntityDataAccessor<?> key) {
        super.onSyncedDataUpdated(key);
        if (DATA_REMAINING_TICKS.equals(key)) {
            this.clientRemainingTicks = Math.max(0, this.entityData.get(DATA_REMAINING_TICKS));
        }
    }

    // ------------------------------------------------------------------
    // Entity interaction, culling & persistence flags
    // ------------------------------------------------------------------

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
    public boolean fireImmune() {
        return true;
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
    public AABB getBoundingBoxForCulling() {
        // Inflate upward so the deployed 3D mini-parachute canopy never pops out near frustum edges
        return this.isParachuteDeployed()
                ? super.getBoundingBoxForCulling().inflate(0.85d, 1.65d, 0.85d)
                : super.getBoundingBoxForCulling().inflate(0.35d);
    }

    @Override
    public boolean shouldRenderAtSqrDistance(final double distSq) {
        return distSq < MAX_VIEW_RANGE * MAX_VIEW_RANGE;
    }

    @Override
    public Packet<ClientGamePacketListener> getAddEntityPacket() {
        return NetworkHooks.getEntitySpawningPacket(this);
    }

    @Override
    public void lerpTo(
            final double x,
            final double y,
            final double z,
            final float yRot,
            final float xRot,
            final int steps,
            final boolean teleport
    ) {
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
    // Tick: lifetime burn-down, 2-phase ballistic/parachute physics
    // ------------------------------------------------------------------

    @Override
    public void tick() {
        this.xo = this.getX();
        this.yo = this.getY();
        this.zo = this.getZ();
        this.prevSwayAngle = this.swayAngle;
        this.prevSpinAngle = this.spinAngle;

        super.tick();
        this.flightAge++;

        if (this.bounceSoundCooldown > 0) {
            this.bounceSoundCooldown--;
        }

        // Server-authoritative lifetime burn-down
        if (!this.level().isClientSide) {
            this.serverRemainingTicks--;
            if (this.serverRemainingTicks <= 0) {
                this.discard();
                return;
            }
            if ((this.serverRemainingTicks <= FADE_OUT_TICKS && (this.serverRemainingTicks % 4 == 0))
                    || (this.serverRemainingTicks % 20 == 0)) {
                this.entityData.set(DATA_REMAINING_TICKS, this.serverRemainingTicks);
            }
            // Subtle chemical hiss every ~26 ticks while burning brightly
            if (this.serverRemainingTicks > 20 && (this.flightAge % 26 == 0)) {
                this.level().playSound(
                        null,
                        this.getX(),
                        this.getY(),
                        this.getZ(),
                        SoundEvents.FIRE_AMBIENT,
                        SoundSource.AMBIENT,
                        0.22f,
                        1.45f + this.random.nextFloat() * 0.25f
                );
            }
        } else if (this.clientRemainingTicks > 0) {
            this.clientRemainingTicks--;
        }

        // Client-side prediction is authoritative: the client always simulates locally every tick so
        // the body is rendered continuously in flight and lands on time, even when tracking packets
        // are sparse. A pending server lerp target is consumed over its interpolation window and
        // applied ONLY as a hard snap on genuine desync (> 3 blocks); routine delayed packets are
        // ignored so they can never pull the prediction backward or hold it at the spawn point. (The
        // old never-decremented lerpSteps + >1.5-block snap rubber-banded the client to stale server
        // positions, so the flare visually popped in at the landing spot only after the server caught
        // up.)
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

        // Physics state machine runs every tick on both sides (client prediction replaces lerp)
        if (this.isGrounded()) {
            // Wake back up if the supporting block below is removed
            if (!this.level().isClientSide
                    && this.flightAge % 5 == 0
                    && this.level().noCollision(this, this.getBoundingBox().move(0.0d, -0.05d, 0.0d))) {
                this.entityData.set(DATA_GROUNDED, false);
                this.setDeltaMovement(0.0d, -0.02d, 0.0d);
                this.hasImpulse = true; // sync the wake kick so client prediction matches exactly
            }
        } else if (this.isParachuteDeployed()) {
            tickParachutePhysics();
        } else {
            tickBallisticPhysics();
        }

        // Client visual pendulum sway & spin
        if (this.level().isClientSide) {
            if (this.isParachuteDeployed() && !this.isGrounded()) {
                final float phase = (this.getId() & 255) * 0.37f;
                this.swayAngle = Mth.sin(this.flightAge * 0.09f + phase) * 14.0f;
                this.spinAngle = Mth.wrapDegrees(this.spinAngle + 1.15f);
            } else if (!this.isGrounded()) {
                this.swayAngle = 0.0f;
                final float speed = (float) this.getDeltaMovement().length();
                this.spinAngle = Mth.wrapDegrees(this.spinAngle + Mth.clamp(speed * 24.0f, 5.0f, 30.0f));
            } else {
                this.swayAngle = 0.0f;
            }
        }
    }

    private void tickBallisticPhysics() {
        Vec3 vel = this.getDeltaMovement();
        final boolean inWater = this.isInWater();

        // Check automatic apogee parachute deployment (server-authoritative)
        if (!this.level().isClientSide
                && !this.indoorImpact
                && !this.hasDeployedParachute
                && !inWater
                && !this.onGround()
                && this.flightAge >= PARACHUTE_MIN_AGE
                && vel.y <= PARACHUTE_TRIGGER_VY
                && hasOpenSkyForParachute()) {
            this.hasDeployedParachute = true;
            this.entityData.set(DATA_PARACHUTE, true);
            this.setDeltaMovement(vel.x * 0.35d, Math.max(vel.y, PARACHUTE_DESCENT_VY), vel.z * 0.35d);
            this.hasImpulse = true;
            this.level().playSound(
                    null,
                    this.getX(),
                    this.getY(),
                    this.getZ(),
                    SoundEvents.WOOL_PLACE,
                    SoundSource.NEUTRAL,
                    0.65f,
                    1.25f
            );
            return;
        }

        if (!this.isNoGravity()) {
            vel = vel.add(0.0d, -(inWater ? GRAVITY * 0.32d : GRAVITY), 0.0d);
        }

        final Vec3 startPos = this.position();
        final Vec3 endPos = startPos.add(vel);
        BlockHitResult blockClip = null;

        // Improvised thermal weapon: check direct entity hit along (pos -> pos + vel) during ballistic flight
        if (!this.level().isClientSide && !this.hasDeployedParachute) {
            blockClip = this.level().clip(new ClipContext(
                    startPos,
                    endPos,
                    ClipContext.Block.COLLIDER,
                    ClipContext.Fluid.NONE,
                    this
            ));
            final Vec3 entitySearchEnd = blockClip.getType() != HitResult.Type.MISS
                    ? blockClip.getLocation()
                    : endPos;
            final AABB searchBox = this.getBoundingBox().expandTowards(vel).inflate(0.35d);
            final EntityHitResult entityHit = ProjectileUtil.getEntityHitResult(
                    this.level(),
                    this,
                    startPos,
                    entitySearchEnd,
                    searchBox,
                    this::canHitEntity
            );
            if (entityHit != null) {
                onDirectEntityHit(entityHit.getEntity(), entityHit.getLocation());
                return;
            }
        }

        final double preX = this.getX();
        final double preY = this.getY();
        final double preZ = this.getZ();
        final double reqVx = vel.x;
        final double reqVy = vel.y;
        final double reqVz = vel.z;
        final double preImpactSpeed = Math.sqrt(reqVx * reqVx + reqVy * reqVy + reqVz * reqVz);

        this.move(MoverType.SELF, vel);

        final double actualDx = this.getX() - preX;
        final double actualDy = this.getY() - preY;
        final double actualDz = this.getZ() - preZ;

        final boolean hitX = Math.abs(actualDx - reqVx) > 1.0e-4d;
        final boolean hitY = Math.abs(actualDy - reqVy) > 1.0e-4d;
        final boolean hitZ = Math.abs(actualDz - reqVz) > 1.0e-4d;
        final boolean hitBlock = hitX || hitY || hitZ || this.horizontalCollision || this.verticalCollision;

        // Fast/direct ballistic impact on solid block, wall, ceiling, or ground -> shatter & burn out immediately!
        if (hitBlock && (!this.hasDeployedParachute || preImpactSpeed > FAST_IMPACT_SPEED)) {
            if (!this.level().isClientSide) {
                final Vec3 impactPos = (blockClip != null && blockClip.getType() != HitResult.Type.MISS)
                        ? blockClip.getLocation()
                        : this.position();
                onFastBlockImpact(impactPos);
            } else {
                this.setDeltaMovement(Vec3.ZERO);
            }
            return;
        }

        double nextVx = reqVx;
        double nextVy = reqVy;
        double nextVz = reqVz;
        boolean bounced = false;
        double impactSpeed = 0.0d;

        // X wall bounce (slow post-parachute dying ember fallback)
        if (hitX && Math.abs(reqVx) > 0.02d) {
            nextVx = -reqVx * BOUNCE_DAMPING;
            nextVz *= 0.82d;
            bounced = true;
            impactSpeed = Math.max(impactSpeed, Math.abs(reqVx));
        }

        // Z wall bounce
        if (hitZ && Math.abs(reqVz) > 0.02d) {
            nextVz = -reqVz * BOUNCE_DAMPING;
            nextVx *= 0.82d;
            bounced = true;
            impactSpeed = Math.max(impactSpeed, Math.abs(reqVz));
        }

        // Floor / ceiling bounce
        if (hitY) {
            this.indoorImpact = true;
            if (reqVy < 0.0d) {
                impactSpeed = Math.max(impactSpeed, Math.abs(reqVy));
                if (Math.abs(reqVy) > 0.12d) {
                    nextVy = -reqVy * BOUNCE_DAMPING;
                    nextVx *= 0.70d;
                    nextVz *= 0.70d;
                    bounced = true;
                } else {
                    nextVy = 0.0d;
                    nextVx *= GROUND_FRICTION;
                    nextVz *= GROUND_FRICTION;
                }
            } else if (reqVy > 0.0d) {
                nextVy = -reqVy * BOUNCE_DAMPING;
                nextVx *= 0.74d;
                nextVz *= 0.74d;
                bounced = true;
                impactSpeed = Math.max(impactSpeed, Math.abs(reqVy));
            }
        }

        // Apply drag
        final double drag = inWater ? WATER_DRAG : BALLISTIC_DRAG;
        nextVx *= drag;
        nextVy *= drag;
        nextVz *= drag;

        // Metallic canister clink on gentle bounce
        if (bounced && !this.level().isClientSide && impactSpeed > 0.14d && this.bounceSoundCooldown == 0) {
            this.bounceSoundCooldown = 4;
            final float vol = (float) Mth.clamp(impactSpeed * 0.42d, 0.14d, 0.45d);
            final float pitch = 1.25f + this.random.nextFloat() * 0.30f;
            this.level().playSound(null, this.getX(), this.getY(), this.getZ(),
                    SoundEvents.LANTERN_HIT, SoundSource.NEUTRAL, vol, pitch);
        }

        // Cleanly settle on ground (dying ember)
        final double horizSpeedSq = nextVx * nextVx + nextVz * nextVz;
        if (this.onGround() && !bounced && horizSpeedSq < SETTLE_SPEED_SQ && Math.abs(nextVy) < 0.05d) {
            settleOnGround(reqVx, reqVz);
            return;
        }

        this.setDeltaMovement(nextVx, nextVy, nextVz);
    }

    private boolean canHitEntity(final Entity candidate) {
        if (candidate == this || candidate instanceof FlareProjectileEntity) {
            return false;
        }
        if (!candidate.isAlive() || candidate.isSpectator() || !candidate.isPickable()) {
            return false;
        }
        if (this.flightAge <= 5 && this.ownerUuid != null) {
            if (this.ownerUuid.equals(candidate.getUUID())
                    || this.ownerUuid.equals(candidate.getRootVehicle().getUUID())) {
                return false;
            }
        }
        return true;
    }

    private net.minecraft.world.damagesource.DamageSource createThermalDamageSource() {
        if (this.ownerUuid != null && this.level() instanceof ServerLevel serverLevel) {
            final Entity owner = serverLevel.getEntity(this.ownerUuid);
            if (owner != null) {
                return this.damageSources().thrown(this, owner);
            }
        }
        return this.damageSources().onFire();
    }

    private void onDirectEntityHit(final Entity target, final Vec3 hitPos) {
        final boolean hurt = target.hurt(createThermalDamageSource(), DIRECT_HIT_DAMAGE);
        if (hurt && !target.fireImmune()) {
            target.setSecondsOnFire(DIRECT_HIT_FIRE_SECONDS);
        }

        final double hx = hitPos.x;
        final double hy = hitPos.y;
        final double hz = hitPos.z;
        emitThermalImpactParticles(hx, hy, hz, 18, 8, 10);

        this.level().playSound(
                null, hx, hy, hz,
                SoundEvents.FIRECHARGE_USE, SoundSource.PLAYERS,
                0.95f, 0.95f + this.random.nextFloat() * 0.20f
        );
        this.level().playSound(
                null, hx, hy, hz,
                SoundEvents.GENERIC_BURN, SoundSource.PLAYERS,
                0.85f, 1.05f + this.random.nextFloat() * 0.25f
        );
        this.discard();
    }

    private void onFastBlockImpact(final Vec3 impactPos) {
        final double ix = impactPos.x;
        final double iy = impactPos.y;
        final double iz = impactPos.z;

        emitThermalImpactParticles(ix, iy, iz, 22, 10, 14);
        this.level().playSound(
                null, ix, iy, iz,
                SoundEvents.FIRECHARGE_USE, SoundSource.PLAYERS,
                1.0f, 0.90f + this.random.nextFloat() * 0.20f
        );
        this.level().playSound(
                null, ix, iy, iz,
                SoundEvents.GENERIC_BURN, SoundSource.PLAYERS,
                0.65f, 1.00f + this.random.nextFloat() * 0.20f
        );

        // Thermal splash damage + ignition to living entities within 1.5 blocks
        final AABB splashBox = new AABB(
                ix - SPLASH_RADIUS, iy - SPLASH_RADIUS, iz - SPLASH_RADIUS,
                ix + SPLASH_RADIUS, iy + SPLASH_RADIUS, iz + SPLASH_RADIUS
        );
        final double radiusSq = SPLASH_RADIUS * SPLASH_RADIUS;
        final net.minecraft.world.damagesource.DamageSource splashSource = createThermalDamageSource();
        final List<LivingEntity> victims = this.level().getEntitiesOfClass(
                LivingEntity.class,
                splashBox,
                e -> e.isAlive() && !e.isSpectator()
        );
        for (final LivingEntity victim : victims) {
            final AABB box = victim.getBoundingBox();
            final double cx = Mth.clamp(ix, box.minX, box.maxX);
            final double cy = Mth.clamp(iy, box.minY, box.maxY);
            final double cz = Mth.clamp(iz, box.minZ, box.maxZ);
            final double dx = cx - ix;
            final double dy = cy - iy;
            final double dz = cz - iz;
            if (dx * dx + dy * dy + dz * dz <= radiusSq) {
                final boolean hurt = victim.hurt(splashSource, SPLASH_DAMAGE);
                if (hurt && !victim.fireImmune()) {
                    victim.setSecondsOnFire(SPLASH_FIRE_SECONDS);
                }
            }
        }

        this.discard();
    }

    private void emitThermalImpactParticles(
            final double x, final double y, final double z,
            final int flameCount, final int lavaCount, final int smokeCount
    ) {
        if (this.level() instanceof ServerLevel serverLevel) {
            serverLevel.sendParticles(ParticleTypes.FLAME, x, y, z, flameCount, 0.28d, 0.28d, 0.28d, 0.09d);
            serverLevel.sendParticles(ParticleTypes.LAVA, x, y, z, lavaCount, 0.20d, 0.20d, 0.20d, 0.04d);
            serverLevel.sendParticles(ParticleTypes.LARGE_SMOKE, x, y, z, smokeCount, 0.25d, 0.25d, 0.25d, 0.035d);
        }
    }

    private void tickParachutePhysics() {
        final Vec3 vel = this.getDeltaMovement();
        final double phase = (this.getId() & 1023) * 1.6180339d;
        // Organic wind sway while descending very slowly at -0.032 blocks/tick (~0.64 m/s)
        final double windX = Math.sin(this.flightAge * 0.09d + phase) * 0.012d;
        final double windZ = Math.cos(this.flightAge * 0.067d + phase * 1.37d) * 0.010d;

        double nextVx = vel.x * 0.88d + windX * 0.30d;
        double nextVy = Mth.lerp(0.24d, vel.y, PARACHUTE_DESCENT_VY);
        double nextVz = vel.z * 0.88d + windZ * 0.30d;
        final double speed = Math.sqrt(nextVx * nextVx + nextVy * nextVy + nextVz * nextVz);

        final double preX = this.getX();
        final double preY = this.getY();
        final double preZ = this.getZ();

        this.move(MoverType.SELF, new Vec3(nextVx, nextVy, nextVz));

        final double actualDx = this.getX() - preX;
        final double actualDy = this.getY() - preY;
        final double actualDz = this.getZ() - preZ;

        if (Math.abs(actualDx - nextVx) > 1.0e-4d) {
            nextVx = -nextVx * BOUNCE_DAMPING;
        }
        if (Math.abs(actualDz - nextVz) > 1.0e-4d) {
            nextVz = -nextVz * BOUNCE_DAMPING;
        }

        // Touchdown on ground or water collapses the parachute cleanly into a short dying ember (<= 60 ticks)
        final boolean touchedFloor = this.onGround() || (nextVy < 0.0d && Math.abs(actualDy - nextVy) > 1.0e-4d);
        if (touchedFloor || this.isInWater()) {
            if (touchedFloor && speed > FAST_IMPACT_SPEED) {
                if (!this.level().isClientSide) {
                    onFastBlockImpact(this.position());
                } else {
                    this.setDeltaMovement(Vec3.ZERO);
                }
                return;
            }
            settleOnGround(nextVx, nextVz);
            return;
        }

        this.setDeltaMovement(nextVx, nextVy, nextVz);
    }

    private void settleOnGround(final double lastVx, final double lastVz) {
        this.setDeltaMovement(Vec3.ZERO);
        if (Math.abs(lastVx) > 1.0e-4d || Math.abs(lastVz) > 1.0e-4d) {
            this.restYaw = Mth.wrapDegrees((float) (Mth.atan2(lastVx, lastVz) * Mth.RAD_TO_DEG));
        }
        if (!this.level().isClientSide) {
            this.entityData.set(DATA_PARACHUTE, false);
            this.entityData.set(DATA_GROUNDED, true);
            if (this.serverRemainingTicks > GROUNDED_EMBER_TICKS) {
                this.serverRemainingTicks = GROUNDED_EMBER_TICKS;
                this.entityData.set(DATA_REMAINING_TICKS, this.serverRemainingTicks);
            }
            this.hasImpulse = true;
        } else if (this.clientRemainingTicks > GROUNDED_EMBER_TICKS) {
            this.clientRemainingTicks = GROUNDED_EMBER_TICKS;
        }
    }

    /**
     * Returns {@code true} when open sky is unobstructed above (with drop clearance below), OR when
     * the flare is at high altitude with substantial vertical clearance ({@value #HIGH_ALTITUDE_CLEARANCE}+
     * blocks of empty air beneath).
     */
    private boolean hasOpenSkyForParachute() {
        if (this.level().canSeeSky(this.blockPosition())
                && this.level().noCollision(this, this.getBoundingBox().move(0.0d, -1.5d, 0.0d))) {
            return true;
        }
        final Vec3 pos = this.position();
        final BlockHitResult below = this.level().clip(new ClipContext(
                pos,
                pos.add(0.0d, -HIGH_ALTITUDE_CLEARANCE, 0.0d),
                ClipContext.Block.COLLIDER,
                ClipContext.Fluid.NONE,
                this
        ));
        return below.getType() == HitResult.Type.MISS;
    }

    // ------------------------------------------------------------------
    // Synced state accessors, burn-out fade & organic chemical flicker
    // ------------------------------------------------------------------

    public int getColorIndex() {
        return this.entityData.get(DATA_COLOR_INDEX);
    }

    public FlareColor getFlareColor() {
        return FlareColor.byIndex(this.getColorIndex());
    }

    public void setFlareColor(@Nullable final FlareColor color) {
        final FlareColor safe = color == null ? FlareColor.RED : color;
        this.entityData.set(DATA_COLOR_INDEX, safe.index());
    }

    public int getRemainingTicks() {
        return this.level().isClientSide ? this.clientRemainingTicks : this.serverRemainingTicks;
    }

    public int getMaxTicks() {
        return Math.max(1, this.entityData.get(DATA_MAX_TICKS));
    }

    public boolean isParachuteDeployed() {
        return this.entityData.get(DATA_PARACHUTE);
    }

    public boolean isGrounded() {
        return this.entityData.get(DATA_GROUNDED);
    }

    public float getRestYaw() {
        return this.restYaw;
    }

    public int getFlightAge() {
        return this.flightAge;
    }

    /**
     * Normalized brightness factor in {@code [0, 1]}: full brightness during main burn,
     * smoothly fading down to {@code 0} over the final {@value #FADE_OUT_TICKS} ticks.
     */
    public float getFadeFactor(final float partialTick) {
        final float rem = Math.max(0.0f, (float) getRemainingTicks() - partialTick);
        if (rem <= 0.0f) {
            return 0.0f;
        }
        final int fadeWindow = Math.min(FADE_OUT_TICKS, getMaxTicks());
        if (fadeWindow <= 0 || rem >= (float) fadeWindow) {
            return 1.0f;
        }
        final float t = Mth.clamp(rem / (float) fadeWindow, 0.0f, 1.0f);
        float smooth = t * t * (3.0f - 2.0f * t);
        // Subtle chemical sputter in final 20 ticks
        if (rem < 20.0f) {
            final float sputter = 0.84f + 0.16f * Mth.sin((rem + (float) (this.getId() & 31)) * 1.45f);
            smooth *= sputter;
        }
        return Mth.clamp(smooth, 0.0f, 1.0f);
    }

    /**
     * Organic chemical magnesium-burn flicker in {@code [0.88, 1.12]} ({@code ±12%}).
     */
    public float getChemicalFlicker(final float partialTick) {
        final float t = (float) this.flightAge + partialTick;
        final float phase = (this.getId() & 63) * 0.43f;
        final float wave1 = Mth.sin(t * 0.78f + phase);
        final float wave2 = Mth.sin(t * 1.97f + phase * 1.7f);
        final float wave3 = Mth.cos(t * 3.41f + phase * 0.6f);
        return 1.0f + 0.065f * wave1 + 0.035f * wave2 + 0.020f * wave3;
    }

    // ------------------------------------------------------------------
    // NBT Persistence across chunk reloads & server restarts
    // ------------------------------------------------------------------

    @Override
    protected void readAdditionalSaveData(final CompoundTag tag) {
        if (tag.contains("Color", Tag.TAG_STRING)) {
            this.setFlareColor(FlareColor.byNameOrDefault(tag.getString("Color"), FlareColor.RED));
        } else if (tag.contains("ColorIndex", Tag.TAG_INT)) {
            this.setFlareColor(FlareColor.byIndex(tag.getInt("ColorIndex")));
        }

        final int maxTicks = tag.contains("MaxTicks", Tag.TAG_INT)
                ? tag.getInt("MaxTicks")
                : DEFAULT_BURN_TICKS;
        final int remTicks = tag.contains("RemainingTicks", Tag.TAG_INT)
                ? tag.getInt("RemainingTicks")
                : maxTicks;
        if (remTicks <= 0) {
            this.discard();
            return;
        }
        this.setBurnTicks(remTicks, maxTicks);

        final boolean parachute = tag.getBoolean("Parachute");
        final boolean grounded = tag.getBoolean("Grounded");
        this.entityData.set(DATA_PARACHUTE, parachute);
        this.entityData.set(DATA_GROUNDED, grounded);
        this.indoorImpact = tag.getBoolean("IndoorImpact");
        this.hasDeployedParachute = tag.getBoolean("HasDeployedParachute") || parachute || grounded;
        this.flightAge = Math.max(0, tag.getInt("FlightAge"));
        if (tag.contains("RestYaw", Tag.TAG_FLOAT)) {
            this.restYaw = tag.getFloat("RestYaw");
        }
        if (tag.hasUUID("Owner")) {
            this.ownerUuid = tag.getUUID("Owner");
        }
    }

    @Override
    protected void addAdditionalSaveData(final CompoundTag tag) {
        final FlareColor color = this.getFlareColor();
        tag.putString("Color", color.serializedName());
        tag.putInt("ColorIndex", color.index());
        tag.putInt("RemainingTicks", this.serverRemainingTicks);
        tag.putInt("MaxTicks", this.getMaxTicks());
        tag.putBoolean("Parachute", this.isParachuteDeployed());
        tag.putBoolean("Grounded", this.isGrounded());
        tag.putBoolean("IndoorImpact", this.indoorImpact);
        tag.putBoolean("HasDeployedParachute", this.hasDeployedParachute);
        tag.putInt("FlightAge", this.flightAge);
        tag.putFloat("RestYaw", this.restYaw);
        if (this.ownerUuid != null) {
            tag.putUUID("Owner", this.ownerUuid);
        }
    }
}
