package com.physmod.ambient.client;

import com.physmod.ambient.network.S2CLibrarySyncPacket.TrackInfo;
import net.minecraft.core.BlockPos;
import org.jetbrains.annotations.Nullable;

import java.util.List;

/**
 * Client-side ambient cache (physical client only in practice; the class itself holds no client-only
 * types so it is safe to reference from common S2C handlers via {@code DistExecutor}).
 *
 * <p>Holds the library catalog delivered by {@code S2CLibrarySyncPacket} for the Sound Player GUI,
 * plus a version counter so an open screen can rebuild its track list when the catalog changes, and
 * the last stopped position recorded by {@code S2CStopPacket} (a hook for the deferred companion 5.3).
 *
 * <p>All access happens on the client main thread (packets are handled via {@code enqueueWork}).
 */
public final class ClientAmbientCache {

    private static List<TrackInfo> library = List.of();
    private static int version = 0;
    @Nullable
    private static BlockPos lastStopped = null;

    private ClientAmbientCache() {
    }

    public static void setLibrary(final List<TrackInfo> tracks) {
        library = List.copyOf(tracks);
        version++;
    }

    /**
     * Clears all cached state (audit S7): the catalog and the last-stopped hook are per-server
     * state and must not survive a disconnect into the next server / singleplayer world. Called
     * from {@code ClientPlayerNetworkEvent.LoggingOut} (Dist.CLIENT); the version bump makes any
     * still-open screen rebuild its (now empty) track list.
     */
    public static void clear() {
        library = List.of();
        lastStopped = null;
        version++;
    }

    public static List<TrackInfo> getLibrary() {
        return library;
    }

    public static int getVersion() {
        return version;
    }

    public static void noteStopped(final BlockPos pos) {
        lastStopped = pos;
    }

    @Nullable
    public static BlockPos getLastStopped() {
        return lastStopped;
    }
}