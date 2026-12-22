package com.physmod.elevator.menu;

import com.physmod.elevator.ElevatorControllerBlockEntity;
import com.physmod.elevator.ElevatorRegistry;
import net.minecraft.core.BlockPos;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.ContainerData;
import net.minecraft.world.inventory.ContainerLevelAccess;
import net.minecraft.world.inventory.SimpleContainerData;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Elevator call GUI menu (B4, batch-2): no item slots — a floor list plus live cabin status. The
 * ordered floor Y list is sent once in the {@code openScreen} buffer; the live state (cabin Y ×100,
 * target floor index, moving flag) syncs through {@link ContainerData}. Floor calls are committed
 * only through the validated {@code C2SElevatorCallPacket} — the server BE stays authoritative.
 *
 * <p>Server construction reads the live BE; client construction reads the network snapshot.
 */
public class ElevatorControllerMenu extends AbstractContainerMenu {

    public static final int DATA_COUNT = 4;
    public static final int IDX_CABIN_Y = 0;
    public static final int IDX_TARGET = 1;
    public static final int IDX_MOVING = 2;
    public static final int IDX_FLOOR_COUNT = 3;
    /** Hard bound on the floor list read from the network (matches the bind cap). */
    public static final int MAX_NETWORK_FLOORS = 64;

    private final ContainerLevelAccess access;
    private final BlockPos pos;
    private final ContainerData data;
    private final List<Integer> floors;
    @Nullable
    private final ElevatorControllerBlockEntity blockEntity;

    /** Server-side: bound to the live block entity. */
    public ElevatorControllerMenu(final int id, final Inventory inventory, final ElevatorControllerBlockEntity be) {
        super(ElevatorRegistry.CONTROLLER_MENU.get(), id);
        this.pos = be.getBlockPos();
        this.blockEntity = be;
        this.access = ContainerLevelAccess.create(be.getLevel(), this.pos);
        this.floors = new ArrayList<>(be.getFloors());
        this.data = new ContainerData() {
            @Override
            public int get(final int index) {
                return switch (index) {
                    case IDX_CABIN_Y -> (int) Math.round(be.getCabinY() * 100.0d);
                    case IDX_TARGET -> be.getTargetFloor();
                    case IDX_MOVING -> be.isMoving() ? 1 : 0;
                    case IDX_FLOOR_COUNT -> be.getFloors().size();
                    default -> 0;
                };
            }

            @Override
            public void set(final int index, final int value) {
                // Server BE is authoritative; calls arrive via validated C2S packets only.
            }

            @Override
            public int getCount() {
                return DATA_COUNT;
            }
        };
        addDataSlots(this.data);
    }

    /** Client-side: reconstructed from the openScreen snapshot. */
    public ElevatorControllerMenu(final int id, final Inventory inventory, final FriendlyByteBuf buf) {
        super(ElevatorRegistry.CONTROLLER_MENU.get(), id);
        this.pos = buf.readBlockPos();
        this.blockEntity = null;
        this.access = ContainerLevelAccess.NULL;
        final int count = buf.readVarInt();
        this.floors = new ArrayList<>();
        for (int i = 0; i < count && i < MAX_NETWORK_FLOORS; i++) {
            this.floors.add(buf.readVarInt());
        }
        final int cabinY = buf.readInt();
        final int target = buf.readVarInt();
        final boolean moving = buf.readBoolean();
        final SimpleContainerData clientData = new SimpleContainerData(DATA_COUNT);
        clientData.set(IDX_CABIN_Y, cabinY);
        clientData.set(IDX_TARGET, target);
        clientData.set(IDX_MOVING, moving ? 1 : 0);
        clientData.set(IDX_FLOOR_COUNT, this.floors.size());
        this.data = clientData;
        addDataSlots(this.data);
    }

    public BlockPos getPos() {
        return this.pos;
    }

    public List<Integer> getFloors() {
        return Collections.unmodifiableList(this.floors);
    }

    /** Live cabin bottom Y (blocks). */
    public double getCabinY() {
        return this.data.get(IDX_CABIN_Y) / 100.0d;
    }

    public int getTargetFloor() {
        return this.data.get(IDX_TARGET);
    }

    public boolean isMoving() {
        return this.data.get(IDX_MOVING) != 0;
    }

    public boolean isClientSide() {
        return this.blockEntity == null;
    }

    @Override
    public boolean stillValid(final Player player) {
        return this.access.evaluate((level, p) ->
                level.getBlockEntity(p) instanceof ElevatorControllerBlockEntity
                        && player.distanceToSqr(Vec3.atCenterOf(p)) <= 64.0, true);
    }

    @Override
    public ItemStack quickMoveStack(final Player player, final int index) {
        return ItemStack.EMPTY; // no slots
    }
}