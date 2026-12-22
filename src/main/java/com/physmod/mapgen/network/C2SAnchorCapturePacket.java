package com.physmod.mapgen.network;

import com.physmod.config.PhysModServerConfig;
import com.physmod.mapgen.MapgenCapture;
import com.physmod.mapgen.model.MapTemplate;
import com.physmod.structure.StructureAnchorBlockEntity;
import com.physmod.util.EditorPermissions;
import net.minecraft.core.BlockPos;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraftforge.network.NetworkEvent;

import java.util.function.Supplier;

/**
 * C2S: "Capture template" from the Structure Anchor editor GUI. Captures a library template using
 * the anchor's OWN multi-box bounds (hull of the union + {@code structure_void} mask outside),
 * connectors, root offset, role and landmark name — no manual pos1/pos2. Same pipeline as
 * {@code /fm mapgen captureanchor} ({@link MapgenCapture#captureAnchor}).
 *
 * <p>Validated server-side exactly like the anchor edit save: Creative mode, action cooldown,
 * editor range ({@code MAX_BIND_RADIUS}), loaded chunk, {@code Level.mayInteract} (spawn protection),
 * anchor existence, sanitized id, mapgen-enabled gate. The editor sends its draft save
 * ({@code C2SAnchorEditPacket}) immediately before this packet; same-connection FIFO processing
 * guarantees the capture sees the saved draft state.
 */
public record C2SAnchorCapturePacket(BlockPos pos, String id, String zone) {

    private static final long CAPTURE_COOLDOWN_TICKS = 20L;

    public static void encode(final C2SAnchorCapturePacket msg, final FriendlyByteBuf buf) {
        buf.writeBlockPos(msg.pos);
        buf.writeUtf(msg.id == null ? "" : msg.id, MapTemplate.MAX_ID_LEN);
        buf.writeUtf(msg.zone == null ? "" : msg.zone, StructureAnchorBlockEntity.MAX_NAME_LEN);
    }

    public static C2SAnchorCapturePacket decode(final FriendlyByteBuf buf) {
        final BlockPos pos = buf.readBlockPos();
        final String id = buf.readUtf(MapTemplate.MAX_ID_LEN);
        final String zone = buf.readUtf(StructureAnchorBlockEntity.MAX_NAME_LEN);
        return new C2SAnchorCapturePacket(pos, id, zone);
    }

    public static void handle(final C2SAnchorCapturePacket msg, final Supplier<NetworkEvent.Context> ctx) {
        final NetworkEvent.Context context = ctx.get();
        context.enqueueWork(() -> {
            final ServerPlayer sender = context.getSender();
            if (!EditorPermissions.canUseEditor(sender) || !MapgenNetwork.tryUse(sender, CAPTURE_COOLDOWN_TICKS)) {
                return;
            }
            final ServerLevel level = sender.serverLevel();
            final BlockPos pos = msg.pos;
            // Editor range: the GUI is opened by RMB on the anchor, so captures must stay nearby.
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
                sender.displayClientMessage(Component.translatable("command.frontmine.mapgen.captureanchor.no_anchor",
                        pos.getX(), pos.getY(), pos.getZ()), false);
                return;
            }
            if (!PhysModServerConfig.isMapgenEnabled()) {
                sender.displayClientMessage(Component.translatable("command.frontmine.mapgen.disabled"), false);
                return;
            }
            final String id = MapTemplate.sanitizeId(msg.id);
            if (id.isEmpty()) {
                sender.displayClientMessage(Component.translatable("command.frontmine.mapgen.bad_id"), false);
                return;
            }
            final String zone = msg.zone == null || msg.zone.isBlank() ? null : msg.zone.trim();
            final MapgenCapture.Result result = MapgenCapture.captureAnchor(level, be, id, zone, null);
            if (!result.ok()) {
                sender.displayClientMessage(result.error(), false);
                return;
            }
            final MapTemplate tpl = result.template();
            sender.displayClientMessage(Component.translatable("command.frontmine.mapgen.captureanchor.captured",
                    id, tpl.blockCount(), result.voidMasked(), tpl.connectors().size(), tpl.boundsBoxes().size(),
                    tpl.entities().size(), tpl.subsystems().size()), false);
            for (final Component warning : MapgenCapture.connectorWarnings(be)) {
                sender.displayClientMessage(warning, false);
            }
        });
        context.setPacketHandled(true);
    }
}