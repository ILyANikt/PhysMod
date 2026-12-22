package com.physmod.elevator.network;

import com.physmod.config.PhysModServerConfig;
import com.physmod.elevator.ElevatorControllerBlockEntity;
import io.netty.handler.codec.DecoderException;
import net.minecraft.core.BlockPos;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.phys.Vec3;
import net.minecraftforge.network.NetworkEvent;

import java.util.function.Supplier;

/**
 * C2S: call the elevator cabin to a floor from the controller GUI (B4, batch-2). Fully validated on
 * the server: sender identity, per-action cooldown, native-elevators config gate, loaded chunk,
 * interaction protection, range (≤ 8 blocks from the controller — the GUI may stay open while
 * walking away, but calls require presence), controller BE type and floor-index bounds. The client
 * never moves the cabin — it only requests a floor index.
 */
public record C2SElevatorCallPacket(BlockPos controllerPos, int floorIndex) {

    private static final int MAX_COORD = 30_000_000;
    private static final double MAX_CALL_DISTANCE_SQR = 64.0d; // 8 blocks
    private static final long ACTION_COOLDOWN_TICKS = 5L;

    public static void encode(final C2SElevatorCallPacket msg, final FriendlyByteBuf buf) {
        buf.writeBlockPos(msg.controllerPos);
        buf.writeVarInt(msg.floorIndex);
    }

    public static C2SElevatorCallPacket decode(final FriendlyByteBuf buf) {
        final BlockPos pos = buf.readBlockPos();
        if (Math.abs(pos.getX()) > MAX_COORD || Math.abs(pos.getY()) > MAX_COORD || Math.abs(pos.getZ()) > MAX_COORD) {
            throw new DecoderException("Elevator call position out of range: " + pos);
        }
        final int index = buf.readVarInt();
        if (index < 0 || index > 4096) {
            throw new DecoderException("Elevator floor index out of range: " + index);
        }
        return new C2SElevatorCallPacket(pos, index);
    }

    public static void handle(final C2SElevatorCallPacket msg, final Supplier<NetworkEvent.Context> ctx) {
        final NetworkEvent.Context context = ctx.get();
        context.enqueueWork(() -> {
            final ServerPlayer sender = context.getSender();
            if (sender == null) {
                return;
            }
            if (!ElevatorNetwork.tryUse(sender, "gui_call", ACTION_COOLDOWN_TICKS)) {
                sender.displayClientMessage(Component.translatable("message.frontmine.elevator.cooldown"), true);
                return;
            }
            if (!PhysModServerConfig.isMapgenNativeElevators()) {
                sender.displayClientMessage(Component.translatable("command.frontmine.mapgen.elevator.disabled"), false);
                return;
            }
            final ServerLevel level = sender.serverLevel();
            if (!level.isLoaded(msg.controllerPos) || !level.mayInteract(sender, msg.controllerPos)) {
                return;
            }
            if (sender.distanceToSqr(Vec3.atCenterOf(msg.controllerPos)) > MAX_CALL_DISTANCE_SQR) {
                return;
            }
            if (!(level.getBlockEntity(msg.controllerPos) instanceof ElevatorControllerBlockEntity be)) {
                sender.displayClientMessage(Component.translatable("message.frontmine.elevator.no_controller"), true);
                return;
            }
            final var floors = be.getFloors();
            if (msg.floorIndex >= floors.size()) {
                return; // stale GUI after a re-bind — ignore
            }
            if (be.requestFloor(msg.floorIndex)) {
                sender.displayClientMessage(Component.translatable("message.frontmine.elevator.called",
                        floors.get(msg.floorIndex)), true);
            }
        });
        context.setPacketHandled(true);
    }
}