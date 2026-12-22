package com.physmod.ambient.network;

import com.physmod.ambient.content.SoundPlayerBlockEntity;
import com.physmod.ambient.play.AmbientGates;
import com.physmod.ambient.play.PlaylistMode;
import net.minecraft.core.BlockPos;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Mth;
import net.minecraftforge.network.NetworkEvent;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;

/**
 * C2S: full Sound Player config snapshot from the GUI (playlist mode, volume, fade mode, time/weather
 * gates, ordered track ids). The server re-validates the sender and clamps every value before applying
 * it to the block entity (the original had no validation).
 */
public record C2SUpdateConfigPacket(BlockPos pos, int mode, int volume, int fadeMode,
                                    int timeGate, int weatherGate, boolean muteVanillaMusic,
                                    boolean serverSync, boolean fadeInOnEnter,
                                    boolean spatialFade, int fadeDistance,
                                    String anchorTarget, boolean affectAnchorSelf,
                                    int delayMinTicks, int delayMaxTicks, boolean delayRandom,
                                    boolean hasPointSource, double pointX, double pointY, double pointZ,
                                    List<String> tracks) {

    private static final int MAX_ID_LENGTH = SoundPlayerBlockEntity.MAX_TRACK_ID_LENGTH;
    private static final int MAX_ANCHOR_LENGTH = SoundPlayerBlockEntity.MAX_ANCHOR_TARGET_LENGTH;

    public static void encode(final C2SUpdateConfigPacket packet, final FriendlyByteBuf buf) {
        buf.writeBlockPos(packet.pos);
        buf.writeVarInt(packet.mode);
        buf.writeVarInt(packet.volume);
        buf.writeVarInt(packet.fadeMode);
        buf.writeVarInt(packet.timeGate);
        buf.writeVarInt(packet.weatherGate);
        buf.writeBoolean(packet.muteVanillaMusic);
        buf.writeBoolean(packet.serverSync);
        buf.writeBoolean(packet.fadeInOnEnter);
        buf.writeBoolean(packet.spatialFade);
        buf.writeVarInt(packet.fadeDistance);
        buf.writeUtf(SoundPlayerBlockEntity.sanitizeAnchorTarget(packet.anchorTarget), MAX_ANCHOR_LENGTH);
        buf.writeBoolean(packet.affectAnchorSelf);
        buf.writeVarInt(packet.delayMinTicks);
        buf.writeVarInt(packet.delayMaxTicks);
        buf.writeBoolean(packet.delayRandom);
        buf.writeBoolean(packet.hasPointSource);
        buf.writeDouble(packet.pointX);
        buf.writeDouble(packet.pointY);
        buf.writeDouble(packet.pointZ);
        // Keep encode/decode symmetric on the raw bound (the validated cap is smaller anyway).
        final int count = Math.min(packet.tracks.size(), SoundPlayerBlockEntity.MAX_RAW_TRACKS);
        buf.writeVarInt(count);
        for (int i = 0; i < count; i++) {
            buf.writeUtf(packet.tracks.get(i), MAX_ID_LENGTH);
        }
    }

    public static C2SUpdateConfigPacket decode(final FriendlyByteBuf buf) {
        final BlockPos pos = buf.readBlockPos();
        final int mode = buf.readVarInt();
        final int volume = buf.readVarInt();
        final int fadeMode = buf.readVarInt();
        final int timeGate = buf.readVarInt();
        final int weatherGate = buf.readVarInt();
        final boolean muteVanillaMusic = buf.readBoolean();
        final boolean serverSync = buf.readBoolean();
        final boolean fadeInOnEnter = buf.readBoolean();
        final boolean spatialFade = buf.readBoolean();
        final int fadeDistance = buf.readVarInt();
        final String anchorTarget = buf.readUtf(MAX_ANCHOR_LENGTH);
        final boolean affectAnchorSelf = buf.readBoolean();
        final int delayMinTicks = buf.readVarInt();
        final int delayMaxTicks = buf.readVarInt();
        final boolean delayRandom = buf.readBoolean();
        final boolean hasPointSource = buf.readBoolean();
        final double pointX = buf.readDouble();
        final double pointY = buf.readDouble();
        final double pointZ = buf.readDouble();
        final int size = buf.readVarInt();
        if (size < 0 || size > SoundPlayerBlockEntity.MAX_RAW_TRACKS) {
            throw new IllegalArgumentException("Invalid SoundPlayer track count: " + size);
        }
        final List<String> tracks = new ArrayList<>(size);
        for (int i = 0; i < size; i++) {
            tracks.add(buf.readUtf(MAX_ID_LENGTH));
        }
        return new C2SUpdateConfigPacket(pos, mode, volume, fadeMode, timeGate, weatherGate,
                muteVanillaMusic, serverSync, fadeInOnEnter, spatialFade, fadeDistance,
                anchorTarget, affectAnchorSelf, delayMinTicks, delayMaxTicks, delayRandom,
                hasPointSource, pointX, pointY, pointZ, tracks);
    }

    public static void handle(final C2SUpdateConfigPacket packet, final Supplier<NetworkEvent.Context> contextSupplier) {
        final NetworkEvent.Context context = contextSupplier.get();
        context.enqueueWork(() -> {
            final ServerPlayer sender = context.getSender();
            if (sender == null) {
                return;
            }
            final SoundPlayerBlockEntity be = AmbientNetwork.validateEditable(sender, packet.pos);
            if (be == null || !AmbientNetwork.tryEdit(sender)) {
                return;
            }
            final PlaylistMode mode = PlaylistMode.byId(packet.mode);
            final int volume = Mth.clamp(packet.volume, 0, SoundPlayerBlockEntity.MAX_VOLUME_PERCENT);
            final int fadeMode = packet.fadeMode == SoundPlayerBlockEntity.FADE_UNIFORM
                    ? SoundPlayerBlockEntity.FADE_UNIFORM : SoundPlayerBlockEntity.FADE_BY_DISTANCE;
            final int timeGate = AmbientGates.clampTime(packet.timeGate);
            final int weatherGate = AmbientGates.clampWeather(packet.weatherGate);
            final int fadeDistance = Mth.clamp(packet.fadeDistance,
                    SoundPlayerBlockEntity.MIN_FADE_DISTANCE, SoundPlayerBlockEntity.MAX_FADE_DISTANCE);
            final String anchorTarget = SoundPlayerBlockEntity.sanitizeAnchorTarget(packet.anchorTarget);
            // Queue delay: clamp to [0, MAX_TRACK_DELAY_TICKS] and normalize max >= min (server authority).
            final int delayMin = Mth.clamp(packet.delayMinTicks, 0, SoundPlayerBlockEntity.MAX_TRACK_DELAY_TICKS);
            final int delayMax = Math.max(delayMin,
                    Mth.clamp(packet.delayMaxTicks, 0, SoundPlayerBlockEntity.MAX_TRACK_DELAY_TICKS));
            // Point source: reject NaN/Inf coordinates (server authority); applyConfig re-validates.
            final boolean hasPoint = packet.hasPointSource
                    && Double.isFinite(packet.pointX) && Double.isFinite(packet.pointY) && Double.isFinite(packet.pointZ);
            final double pointX = Double.isFinite(packet.pointX) ? packet.pointX : 0.0;
            final double pointY = Double.isFinite(packet.pointY) ? packet.pointY : 0.0;
            final double pointZ = Double.isFinite(packet.pointZ) ? packet.pointZ : 0.0;
            // W4: the SAME shared validator is applied on NBT load (SoundPlayerBlockEntity.load).
            be.applyConfig(mode, volume, fadeMode, timeGate, weatherGate,
                    packet.muteVanillaMusic, packet.serverSync, packet.fadeInOnEnter,
                    packet.spatialFade, fadeDistance, anchorTarget, packet.affectAnchorSelf,
                    delayMin, delayMax, packet.delayRandom,
                    hasPoint, pointX, pointY, pointZ,
                    SoundPlayerBlockEntity.sanitizeTracks(packet.tracks));
        });
        context.setPacketHandled(true);
    }
}