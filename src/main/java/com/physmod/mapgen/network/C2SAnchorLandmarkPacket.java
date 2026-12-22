package com.physmod.mapgen.network;

import com.physmod.mapgen.AnchorLandmarks;
import com.physmod.mapgen.data.MapgenSavedData;
import com.physmod.mapgen.model.LandmarkRecord;
import com.physmod.structure.StructureAnchorBlockEntity;
import com.physmod.util.EditorPermissions;
import net.minecraft.core.BlockPos;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraftforge.network.NetworkEvent;

import java.util.function.Supplier;

/**
 * C2S: "Register as landmark" from the Structure Anchor editor GUI. Registers the anchor's captured
 * template as an active landmark of the ACTIVE map via the SAME shared pipeline as
 * {@code /fm mapgen landmark addanchor} ({@link AnchorLandmarks#register}).
 *
 * <p>Validated server-side exactly like the anchor capture: Creative mode, action cooldown, editor
 * range ({@code MAX_BIND_RADIUS}), loaded chunk, {@code Level.mayInteract} (spawn protection),
 * anchor existence; role/capture-link/template/name checks live in the shared pipeline. The server
 * answers with chat feedback AND an {@link S2CAnchorLandmarkStatusPacket} so the open editor's
 * button/status refreshes even on rejection.
 */
public record C2SAnchorLandmarkPacket(BlockPos pos, String name) {

    private static final long REGISTER_COOLDOWN_TICKS = 20L;

    public static void encode(final C2SAnchorLandmarkPacket msg, final FriendlyByteBuf buf) {
        buf.writeBlockPos(msg.pos);
        buf.writeUtf(msg.name == null ? "" : msg.name, StructureAnchorBlockEntity.MAX_NAME_LEN);
    }

    public static C2SAnchorLandmarkPacket decode(final FriendlyByteBuf buf) {
        final BlockPos pos = buf.readBlockPos();
        final String name = buf.readUtf(StructureAnchorBlockEntity.MAX_NAME_LEN);
        return new C2SAnchorLandmarkPacket(pos, name);
    }

    public static void handle(final C2SAnchorLandmarkPacket msg, final Supplier<NetworkEvent.Context> ctx) {
        final NetworkEvent.Context context = ctx.get();
        context.enqueueWork(() -> {
            final ServerPlayer sender = context.getSender();
            if (!EditorPermissions.canUseEditor(sender) || !MapgenNetwork.tryUse(sender, "landmark", REGISTER_COOLDOWN_TICKS)) {
                return;
            }
            final ServerLevel level = sender.serverLevel();
            final BlockPos pos = msg.pos;
            // Editor range: the GUI is opened by RMB on the anchor, so registrations must stay nearby.
            final double dx = (pos.getX() + 0.5d) - sender.getX();
            final double dy = (pos.getY() + 0.5d) - sender.getY();
            final double dz = (pos.getZ() + 0.5d) - sender.getZ();
            final double maxDist = StructureAnchorBlockEntity.MAX_BIND_RADIUS;
            if (dx * dx + dy * dy + dz * dz > maxDist * maxDist) {
                return;
            }
            // Never force-load distant chunks from a client packet.
            if (!level.isLoaded(pos)) {
                return;
            }
            // Respect spawn protection / block-interaction protection (OP bypass included).
            if (!level.mayInteract(sender, pos)) {
                return;
            }
            if (!(level.getBlockEntity(pos) instanceof StructureAnchorBlockEntity be)) {
                sender.displayClientMessage(net.minecraft.network.chat.Component.translatable(
                        "command.frontmine.mapgen.captureanchor.no_anchor", pos.getX(), pos.getY(), pos.getZ()), false);
                return;
            }
            final AnchorLandmarks.Result result = AnchorLandmarks.register(level, be, msg.name);
            sender.displayClientMessage(result.message(), false);
            // Refresh the open editor's registration status (fresh lookup — also correct on failure).
            final MapgenSavedData data = MapgenSavedData.get(level);
            final LandmarkRecord rec = AnchorLandmarks.findRegistration(data, pos, be.getCapturedTemplateId());
            MapgenNetwork.sendToPlayer(sender, new S2CAnchorLandmarkStatusPacket(
                    pos, rec != null, rec != null ? rec.name() : ""));
        });
        context.setPacketHandled(true);
    }
}