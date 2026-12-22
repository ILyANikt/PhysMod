package com.physmod.ambient.network;

import net.minecraft.network.FriendlyByteBuf;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.fml.DistExecutor;
import net.minecraftforge.network.NetworkEvent;

import java.util.function.Supplier;

/**
 * S2C: play an ambient track (WAV/MP3/FLAC/OGG — ALL formats) through the FrontMine client's
 * javax.sound engine ({@code ClientSoundEngine}). There is no vanilla sound path anymore: every
 * client runs the mod and decodes the original itself; the resource pack was removed.
 *
 * <p>The packet carries the OPTIONAL HTTP fallback URL of the ORIGINAL file (the
 * {@code /files/<token>/<id>.<ext>} endpoint, only set with an explicit publicHost/publicUrl) plus
 * the source size + SHA-1 so the client can validate its local {@code frontmine/audio/} copy. The
 * client checks that local folder first (AutoModpack mirror or manifest-sync MC transfer);
 * {@code fileUrl} is normally EMPTY — a present local file plays, and a MISSING file is requested
 * over the MC connection (round 6) with the engine's load retries picking it up. {@code volume} is
 * the base playlist volume; the
 * client applies distance / height / occlusion / MASTER volume continuously for positional mono
 * tracks (stereo tracks play uniform across the whole zone).
 *
 * <p>Handler touches client code only through {@link DistExecutor}, so this class is dedicated-server safe.
 */
public record S2CClientSoundPlayPacket(String trackId, String fileUrl, String format,
                                       double originX, double originY, double originZ,
                                       float volume, int fadeMode, boolean stereo, boolean resume,
                                       long sizeBytes, String sha1,
                                       boolean muteVanillaMusic, float seekSeconds, boolean fadeIn,
                                       boolean spatialFade, int fadeDistance) {

    /** Wire bound for the original-file URL (base + token + id + ext). */
    public static final int MAX_URL_LENGTH = 512;

    public static void encode(final S2CClientSoundPlayPacket p, final FriendlyByteBuf buf) {
        buf.writeUtf(p.trackId, 64);
        buf.writeUtf(p.fileUrl, MAX_URL_LENGTH);
        buf.writeUtf(p.format, 8);
        buf.writeDouble(p.originX);
        buf.writeDouble(p.originY);
        buf.writeDouble(p.originZ);
        buf.writeFloat(p.volume);
        buf.writeVarInt(p.fadeMode);
        buf.writeBoolean(p.stereo);
        buf.writeBoolean(p.resume);
        buf.writeVarLong(p.sizeBytes);
        buf.writeUtf(p.sha1, 40);
        buf.writeBoolean(p.muteVanillaMusic);
        buf.writeFloat(p.seekSeconds);
        buf.writeBoolean(p.fadeIn);
        buf.writeBoolean(p.spatialFade);
        buf.writeVarInt(p.fadeDistance);
    }

    public static S2CClientSoundPlayPacket decode(final FriendlyByteBuf buf) {
        final String trackId = buf.readUtf(64);
        final String fileUrl = buf.readUtf(MAX_URL_LENGTH);
        final String format = buf.readUtf(8);
        final double x = buf.readDouble();
        final double y = buf.readDouble();
        final double z = buf.readDouble();
        final float volume = buf.readFloat();
        final int fadeMode = buf.readVarInt();
        final boolean stereo = buf.readBoolean();
        final boolean resume = buf.readBoolean();
        final long size = buf.readVarLong();
        final String sha1 = buf.readUtf(40);
        final boolean muteVanillaMusic = buf.readBoolean();
        final float seekSeconds = buf.readFloat();
        final boolean fadeIn = buf.readBoolean();
        final boolean spatialFade = buf.readBoolean();
        final int fadeDistance = buf.readVarInt();
        return new S2CClientSoundPlayPacket(trackId, fileUrl, format, x, y, z, volume, fadeMode, stereo,
                resume, size, sha1, muteVanillaMusic, seekSeconds, fadeIn, spatialFade, fadeDistance);
    }

    public static void handle(final S2CClientSoundPlayPacket packet, final Supplier<NetworkEvent.Context> ctx) {
        final NetworkEvent.Context context = ctx.get();
        context.enqueueWork(() -> DistExecutor.unsafeRunWhenOn(Dist.CLIENT,
                () -> () -> com.physmod.ambient.client.ClientSoundEngine.play(packet)));
        context.setPacketHandled(true);
    }
}
