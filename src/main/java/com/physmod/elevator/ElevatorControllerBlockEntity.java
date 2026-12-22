package com.physmod.elevator;

import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.IntTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.game.ClientboundBlockEntityDataPacket;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.MenuProvider;
import net.minecraft.world.phys.AABB;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.TreeSet;
import java.util.UUID;

/**
 * Native elevator controller (B2, batch-2): the server-authoritative brain of one shaft. Stores the
 * shaft column footprint, the ordered floor Y list and the cabin state (UUID, rest Y, target floor,
 * moving flag) in its own NBT — it survives chunk unload/reload independently of the mapgen registry.
 *
 * <p>Server tick (via the block's {@code getTicker}, never on the client):
 * <ul>
 *   <li>ensures the cabin entity exists (re-adopts an orphan in the column, respawns at the persisted
 *       Y when lost — the controller ticking implies the column chunk is loaded);</li>
 *   <li>while moving, steps the cabin toward the target floor with {@link ElevatorLogic#stepY}
 *       (smooth, no overshoot) and carries players standing on the platform by the same delta
 *       (server-authoritative position sync via {@code hurtMarked}, fall distance reset).</li>
 * </ul>
 *
 * <p>Right-click opens the call GUI ({@link com.physmod.elevator.menu.ElevatorControllerMenu}) for ANY
 * player — riding is gameplay, not mapmaker editing. Floor requests arrive only through validated
 * paths (GUI packet / call button), never from client-ticked logic.
 */
public class ElevatorControllerBlockEntity extends BlockEntity implements MenuProvider {

    private ElevatorLogic.Column column;
    private final List<Integer> floors = new ArrayList<>();
    @Nullable
    private UUID cabinUuid;
    /** Authoritative cabin bottom Y (persisted; restored after reload even before the entity loads). */
    private double cabinY;
    private int targetFloor;
    private boolean moving;
    private boolean cabinCheckPending = true;

    public ElevatorControllerBlockEntity(final BlockPos pos, final BlockState state) {
        super(ElevatorRegistry.CONTROLLER_BE.get(), pos, state);
        this.column = new ElevatorLogic.Column(pos.getX(), pos.getZ(), 1, 1);
        this.cabinY = 0.0d;
    }

    // ------------------------------------------------------------------
    // Bind-time configuration (server, from ElevatorBinder)
    // ------------------------------------------------------------------

    /**
     * Applies a (re)bind: column footprint + floor list. Idempotent — an unchanged configuration keeps
     * the live cabin state (no reset of an in-flight ride); a changed floor list clamps the target and
     * the persisted cabin Y into the new travel range.
     */
    public void configure(final ElevatorLogic.Column newColumn, final List<Integer> newFloors) {
        final boolean changed = !this.column.equals(newColumn) || !this.floors.equals(newFloors);
        this.column = newColumn;
        this.floors.clear();
        this.floors.addAll(newFloors);
        this.targetFloor = ElevatorLogic.clampFloorIndex(this.floors, this.targetFloor);
        if (this.floors.isEmpty()) {
            this.moving = false;
            this.cabinUuid = null;
        } else {
            this.cabinY = clampCabinY(this.cabinY);
            if (this.targetFloor < 0) {
                this.targetFloor = 0;
            }
        }
        if (changed) {
            this.cabinCheckPending = true;
            setChanged();
        }
    }

    public List<Integer> getFloors() {
        return Collections.unmodifiableList(this.floors);
    }

    public ElevatorLogic.Column getColumn() {
        return this.column;
    }

    @Nullable
    public UUID getCabinUuid() {
        return this.cabinUuid;
    }

    public double getCabinY() {
        return this.cabinY;
    }

    public int getTargetFloor() {
        return this.targetFloor;
    }

    public boolean isMoving() {
        return this.moving;
    }

    /**
     * Requests travel to a floor index (validated server-side entry point for the GUI packet and call
     * buttons). Returns false when unbound/invalid. The cabin motion itself runs in the server tick.
     */
    public boolean requestFloor(final int index) {
        if (this.level == null || this.level.isClientSide() || this.floors.isEmpty()) {
            return false;
        }
        final int clamped = ElevatorLogic.clampFloorIndex(this.floors, index);
        if (clamped < 0) {
            return false;
        }
        this.targetFloor = clamped;
        this.moving = true;
        this.cabinCheckPending = true;
        setChanged();
        return true;
    }

    // ------------------------------------------------------------------
    // Server tick
    // ------------------------------------------------------------------

    public static void serverTick(final Level level, final BlockPos pos, final BlockState state,
                                  final ElevatorControllerBlockEntity be) {
        if (!(level instanceof ServerLevel sl)) {
            return;
        }
        if (be.cabinCheckPending || sl.getGameTime() % 20L == 0L) {
            be.ensureCabin(sl);
        }
        if (be.moving) {
            be.moveCabin(sl);
        }
    }

    private double minCabinY() {
        return ElevatorLogic.cabinYForFloor(this.floors.get(0));
    }

    private double maxCabinY() {
        return ElevatorLogic.cabinYForFloor(this.floors.get(this.floors.size() - 1));
    }

    private double clampCabinY(final double y) {
        if (this.floors.isEmpty()) {
            return Double.isFinite(y) ? y : 0.0d;
        }
        if (!Double.isFinite(y)) {
            return minCabinY();
        }
        return Math.max(minCabinY(), Math.min(maxCabinY(), y));
    }

    @Nullable
    private ElevatorCabinEntity findCabin(final ServerLevel level) {
        if (this.cabinUuid == null) {
            return null;
        }
        final Entity e = level.getEntity(this.cabinUuid);
        return e instanceof ElevatorCabinEntity cabin && cabin.isAlive() ? cabin : null;
    }

    /**
     * Ensures exactly one cabin exists for this controller: re-adopts an orphan cabin in the column
     * (e.g. after a reload race), discards duplicates, respawns at the persisted Y when lost. The
     * controller BE only ticks while its chunk is loaded, and the cabin stays in the same XZ column —
     * so a missing entity here genuinely means "lost", never "unloaded".
     */
    private void ensureCabin(final ServerLevel level) {
        this.cabinCheckPending = false;
        if (this.floors.isEmpty()) {
            final ElevatorCabinEntity stray = findCabin(level);
            if (stray != null) {
                stray.discard();
            }
            this.cabinUuid = null;
            return;
        }
        ElevatorCabinEntity cabin = findCabin(level);
        if (cabin == null) {
            final AABB scan = this.column.volume(minCabinY() - 1.0d, maxCabinY() + 2.0d);
            final List<ElevatorCabinEntity> found = level.getEntitiesOfClass(ElevatorCabinEntity.class, scan);
            for (final ElevatorCabinEntity other : found) {
                if (cabin == null) {
                    cabin = other; // adopt the first orphan
                } else {
                    other.discard(); // duplicate — the controller keeps exactly one
                }
            }
        }
        if (cabin == null) {
            final double y = clampCabinY(this.cabinY);
            cabin = new ElevatorCabinEntity(ElevatorRegistry.CABIN_ENTITY.get(), level);
            cabin.setColumnSize(this.column.sizeX(), this.column.sizeZ());
            cabin.setControllerPos(this.worldPosition);
            cabin.setPos(this.column.centerX(), y, this.column.centerZ());
            level.addFreshEntity(cabin);
            this.cabinUuid = cabin.getUUID();
            this.cabinY = y;
            setChanged();
            return;
        }
        if (!cabin.getUUID().equals(this.cabinUuid)) {
            this.cabinUuid = cabin.getUUID();
            setChanged();
        }
        cabin.setControllerPos(this.worldPosition);
        // Drift / range correction: keep the platform centered in the column and inside the travel range.
        final double targetY = clampCabinY(cabin.getY());
        final double dy = targetY - cabin.getY();
        final boolean offCenter = cabin.getX() != this.column.centerX() || cabin.getZ() != this.column.centerZ();
        if (dy != 0.0d || offCenter) {
            applyDelta(level, cabin, dy, offCenter);
            this.cabinY = cabin.getY();
            setChanged();
        }
    }

    private void moveCabin(final ServerLevel level) {
        if (this.floors.isEmpty()) {
            this.moving = false;
            return;
        }
        this.targetFloor = ElevatorLogic.clampFloorIndex(this.floors, this.targetFloor);
        ElevatorCabinEntity cabin = findCabin(level);
        if (cabin == null) {
            ensureCabin(level);
            cabin = findCabin(level);
            if (cabin == null) {
                return; // retried next tick
            }
        }
        final double targetY = ElevatorLogic.cabinYForFloor(this.floors.get(this.targetFloor));
        final double next = ElevatorLogic.stepY(cabin.getY(), targetY, ElevatorLogic.SPEED);
        final double dy = next - cabin.getY();
        if (dy != 0.0d) {
            applyDelta(level, cabin, dy, false);
            this.cabinY = next;
        }
        if (next == targetY) {
            this.moving = false;
            this.cabinY = targetY;
        }
        setChanged();
    }

    /**
     * Moves the cabin by {@code dy} (and re-centers X/Z when requested), carrying every player standing
     * on the platform by the same delta. Server-authoritative: {@code hurtMarked} forces the position
     * sync to each rider's client; fall distance is reset so arrival never hurts.
     */
    private void applyDelta(final ServerLevel level, final ElevatorCabinEntity cabin, final double dy,
                            final boolean recenter) {
        final List<Player> riders = standingPlayers(level, cabin);
        final double x = recenter ? this.column.centerX() : cabin.getX();
        final double z = recenter ? this.column.centerZ() : cabin.getZ();
        cabin.setPos(x, cabin.getY() + dy, z);
        if (dy != 0.0d) {
            for (final Player p : riders) {
                p.setPos(p.getX(), p.getY() + dy, p.getZ());
                p.hurtMarked = true;
                p.fallDistance = 0.0f;
            }
        }
    }

    /** Players whose feet rest on the platform top (within contact tolerance) and overlap it in XZ. */
    private static List<Player> standingPlayers(final ServerLevel level, final ElevatorCabinEntity cabin) {
        final AABB bb = cabin.getBoundingBox();
        final AABB search = bb.inflate(0.1d, 0.4d, 0.1d);
        final AABB contact = bb.inflate(0.1d, 0.05d, 0.1d);
        return level.getEntitiesOfClass(Player.class, search, p ->
                !p.isSpectator()
                        && p.getVehicle() == null
                        && Math.abs(p.getY() - bb.maxY) <= 0.25d
                        && p.getBoundingBox().intersects(contact));
    }

    // ------------------------------------------------------------------
    // NBT (legacy-absent-safe)
    // ------------------------------------------------------------------

    @Override
    protected void saveAdditional(final CompoundTag tag) {
        super.saveAdditional(tag);
        tag.putInt("ColMinX", this.column.minX());
        tag.putInt("ColMinZ", this.column.minZ());
        tag.putInt("ColSizeX", this.column.sizeX());
        tag.putInt("ColSizeZ", this.column.sizeZ());
        final ListTag fl = new ListTag();
        for (final int y : this.floors) {
            fl.add(IntTag.valueOf(y));
        }
        tag.put("Floors", fl);
        if (this.cabinUuid != null) {
            tag.putUUID("CabinUuid", this.cabinUuid);
        }
        tag.putDouble("CabinY", this.cabinY);
        tag.putInt("TargetFloor", this.targetFloor);
        tag.putBoolean("Moving", this.moving);
    }

    @Override
    public void load(final CompoundTag tag) {
        super.load(tag);
        this.column = new ElevatorLogic.Column(tag.getInt("ColMinX"), tag.getInt("ColMinZ"),
                tag.contains("ColSizeX") ? tag.getInt("ColSizeX") : 1,
                tag.contains("ColSizeZ") ? tag.getInt("ColSizeZ") : 1);
        this.floors.clear();
        if (tag.contains("Floors", Tag.TAG_LIST)) {
            final ListTag fl = tag.getList("Floors", Tag.TAG_INT);
            final TreeSet<Integer> sorted = new TreeSet<>();
            for (int i = 0; i < fl.size() && i < ElevatorBind.MAX_FLOORS; i++) {
                sorted.add(fl.getInt(i));
            }
            this.floors.addAll(sorted);
        }
        this.cabinUuid = tag.hasUUID("CabinUuid") ? tag.getUUID("CabinUuid") : null;
        final double y = tag.getDouble("CabinY");
        this.cabinY = Double.isFinite(y) ? y : 0.0d;
        this.targetFloor = ElevatorLogic.clampFloorIndex(this.floors, tag.getInt("TargetFloor"));
        this.moving = !this.floors.isEmpty() && tag.getBoolean("Moving");
        this.cabinCheckPending = true;
    }

    @Override
    public CompoundTag getUpdateTag() {
        return saveWithoutMetadata();
    }

    @Nullable
    @Override
    public ClientboundBlockEntityDataPacket getUpdatePacket() {
        return ClientboundBlockEntityDataPacket.create(this);
    }

    // ------------------------------------------------------------------
    // Menu (call GUI — any player)
    // ------------------------------------------------------------------

    @Override
    public Component getDisplayName() {
        return Component.translatable("block.frontmine.elevator_controller");
    }

    @Nullable
    @Override
    public AbstractContainerMenu createMenu(final int id, final Inventory inventory, final Player player) {
        return new com.physmod.elevator.menu.ElevatorControllerMenu(id, inventory, this);
    }
}