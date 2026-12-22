package com.physmod.config;

import com.physmod.PhysMod;
import net.minecraftforge.common.ForgeConfigSpec;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.event.config.ModConfigEvent;

/**
 * COMMON-type config: technical / infrastructure settings ONLY (W1, round-2 audit).
 *
 * <p>Forge semantics (1.20.1): COMMON is loaded on BOTH sides but <b>NOT synced</b> — each side
 * reads its own global {@code config/frontmine-common.toml}. Everything here is machine-level
 * infrastructure of the ambient manifest-sync delivery subsystem (HTTP port, public URL, library
 * path, size budget, watcher); consumers read these at server start, so changes effectively apply
 * on the next start.
 *
 * <p>There is NO resource pack and NO transcoding anymore: the server library is
 * {@code frontmine/audio/} (server working dir), clients keep the same folder in their game dir,
 * and delivery is an S2C manifest + chunked file transfer OVER THE MC CONNECTION (primary channel,
 * round 6 — works through NAT/Docker). HTTP originals fetch (only with an explicit
 * publicHost/publicUrl) and the AutoModpack mirror are FALLBACK channels.
 *
 * <p>ALL gameplay tuning (physics caps, punch, handle, rope, push, ambientPlay) lives in
 * {@link PhysModServerConfig} ({@code ModConfig.Type.SERVER}, per-world
 * {@code <world>/serverconfig/frontmine-server.toml}): it is synced server&rarr;client, watched by
 * Forge for runtime edits ({@code ModConfigEvent.Reloading} → bake, no restart) and re-synced to
 * connected clients on change. Stale keys left in an old {@code frontmine-common.toml}
 * ([physics]/[punch]/[handle]/[rope]/[push]/[ambientPlay], and the removed ambient pack/transcode
 * keys: requiredPack, maxPackSizeMiB, ffmpegPath, transcodeEnabled, transcodeEngine, transcodeMono,
 * vorbisQuality) are no longer part of this spec: Forge does NOT silently ignore them — on the next
 * load/reload {@code correct()} REMOVEs the unknown keys (logging "Correcting") and rewrites the
 * file; see the deploy instructions in docs/PHASE_STATE.md.
 */
@Mod.EventBusSubscriber(modid = PhysMod.MOD_ID, bus = Mod.EventBusSubscriber.Bus.MOD)
public final class PhysModCommonConfig {
    public static final ForgeConfigSpec SPEC;

    public static final ForgeConfigSpec.BooleanValue AMBIENT_ENABLED;
    public static final ForgeConfigSpec.IntValue AMBIENT_HTTP_PORT;
    public static final ForgeConfigSpec.ConfigValue<String> AMBIENT_PUBLIC_HOST;
    public static final ForgeConfigSpec.ConfigValue<String> AMBIENT_PUBLIC_URL;
    public static final ForgeConfigSpec.ConfigValue<String> AMBIENT_SOUND_DIR;
    public static final ForgeConfigSpec.IntValue AMBIENT_MAX_RAW_SIZE_MIB;
    public static final ForgeConfigSpec.IntValue AMBIENT_DEBOUNCE_TICKS;
    public static final ForgeConfigSpec.BooleanValue AMBIENT_WATCH_ENABLED;
    public static final ForgeConfigSpec.BooleanValue AMBIENT_AUTOMODPACK_MIRROR;

    private static volatile boolean ambientEnabled = true;
    private static volatile int ambientHttpPort = 25580;
    private static volatile String ambientPublicHost = "";
    private static volatile String ambientPublicUrl = "";
    private static volatile String ambientSoundDir = "frontmine/audio";
    private static volatile int ambientMaxRawSizeMiB = 2048;
    private static volatile int ambientDebounceTicks = 40;
    private static volatile boolean ambientWatchEnabled = true;
    private static volatile boolean ambientAutoModpackMirror = true;

    static {
        final ForgeConfigSpec.Builder builder = new ForgeConfigSpec.Builder();

        builder.push("ambient");
        AMBIENT_ENABLED = builder
                .comment("Enable the Custom Ambient manifest-sync delivery subsystem (frontmine/audio/ library scan, S2C manifest on join and on library change, chunked audio file transfer over the MC connection — the primary channel — plus the optional HTTP fallback server). Infrastructure toggle; applied on server start.")
                .define("enabled", true);

        AMBIENT_HTTP_PORT = builder
                .comment("TCP port of the embedded read-only HTTP FALLBACK server serving the ORIGINAL audio files (/files/<token>/<id>.<ext>). The primary delivery channel is the MC connection itself (no extra port needed — works through NAT/Docker); this HTTP server is only advertised to clients when publicHost/publicUrl below is explicitly set. 0 lets the OS pick a free port. Applied on server start; changing it requires a restart.")
                .defineInRange("httpPort", 25580, 0, 65535);

        AMBIENT_PUBLIC_HOST = builder
                .comment("Public host (IP or DNS name) for the OPTIONAL HTTP fallback download URL, used when publicUrl is empty. Empty (default) = NO HTTP URL is advertised to clients at all — audio files are delivered over the existing MC connection (primary channel, works through NAT/Docker/any forwarded MC port). Set this ONLY if you also want the HTTP fallback reachable from the internet: use the server's public IP/DNS and forward httpPort. Round 6: LAN/internal-IP auto-detection was REMOVED — inside Docker it produced unreachable internal URLs (e.g. http://172.18.0.25:25580) and every remote client timed out on all tracks.")
                .define("publicHost", "");

        AMBIENT_PUBLIC_URL = builder
                .comment("Full base URL override for the OPTIONAL HTTP fallback downloads (scheme + host + optional port, no trailing slash), e.g. behind a reverse proxy. When set, publicHost/httpPort are ignored for URL building. Empty (default) = no HTTP URL advertised; delivery rides the MC connection. Applied on server start.")
                .define("publicUrl", "");

        AMBIENT_SOUND_DIR = builder
                .comment("Sound library directory holding *.ogg / *.wav / *.mp3 / *.flac originals. Canonical value: frontmine/audio/ in the SERVER working directory; clients keep the same frontmine/audio/ folder in their game dir (MC-channel manifest sync + AutoModpack mirror deliver into it). Legacy values (config/frontmine/ambient/sounds, config/physmod/ambient/sounds, physmod/ambient/sounds) are automatically NORMALIZED to frontmine/audio — Forge never rewrites a VALID existing toml value (invalid/unknown keys ARE corrected/removed and the file rewritten) — and their files are migrated once when the canonical folder is still empty. No resource pack, no transcoding — the FrontMine client decodes every format itself. Relative paths resolve against the game directory. Read live on every scan.")
                .define("soundDir", "frontmine/audio");

        AMBIENT_MAX_RAW_SIZE_MIB = builder
                .comment("Maximum cumulative size of the audio source files (OGG/WAV/MP3/FLAC originals) in the library, in MiB, enforced during the scan. There is no pack limit — nothing is zipped; this only bounds the library the server hashes and serves.")
                .defineInRange("maxRawSizeMiB", 2048, 1, 16384);

        AMBIENT_DEBOUNCE_TICKS = builder
                .comment("Debounce window (server ticks) coalescing programmatic library-change rescan requests into one rescan + manifest broadcast. Admin scan/reload commands run immediately.")
                .defineInRange("debounceTicks", 40, 0, 1200);

        AMBIENT_WATCH_ENABLED = builder
                .comment("Watch the sound library directory for file changes (create/modify/delete of *.ogg/*.wav/*.mp3/*.flac and *.json sidecars) and automatically rescan + broadcast the updated manifest, debounced by debounceTicks. Drop a new sound file and every online player receives the update. Applied on server start; when false, use /fm sound scan.")
                .define("watchEnabled", true);

        AMBIENT_AUTOMODPACK_MIRROR = builder
                .comment("When AutoModpack is installed on the server, mirror the sound library into "
                        + "automodpack/host-modpack/main/frontmine/audio/ (NON-config: outside AutoModpack's default "
                        + "allowEditsInFiles config/** globs, so updates re-sync on every generate instead of being "
                        + "one-time) and run /automodpack generate on library changes, so clients receive the music "
                        + "files through the MC port into their own frontmine/audio/ folder at launch/join. This is an "
                        + "ADDITIONAL/fallback channel: the primary mid-session delivery is the manifest sync's chunked "
                        + "file transfer over the MC connection (works without AutoModpack); HTTP is a fallback only "
                        + "when publicHost/publicUrl is set. No effect when AutoModpack is absent. IMPORTANT AutoModpack "
                        + "setup: make sure automodpack-server.json syncedFiles covers \"frontmine/audio/**\" and that "
                        + "allowEditsInFiles does NOT cover it (files under allowEditsInFiles are downloaded only ONCE "
                        + "and updates are ignored). See docs/ambient/HYBRID_DESIGN.md.")
                .define("autoModpackMirror", true);
        builder.pop();

        SPEC = builder.build();
    }

    private PhysModCommonConfig() {
    }

    public static boolean isAmbientEnabled() {
        return ambientEnabled;
    }

    public static int getAmbientHttpPort() {
        return ambientHttpPort;
    }

    public static String getAmbientPublicHost() {
        return ambientPublicHost;
    }

    public static String getAmbientPublicUrl() {
        return ambientPublicUrl;
    }

    public static String getAmbientSoundDir() {
        return ambientSoundDir;
    }

    public static int getAmbientMaxRawSizeMiB() {
        return ambientMaxRawSizeMiB;
    }

    public static int getAmbientDebounceTicks() {
        return ambientDebounceTicks;
    }

    public static boolean isAmbientWatchEnabled() {
        return ambientWatchEnabled;
    }

    /** Mirror the library into AutoModpack's host-modpack when AutoModpack is present. */
    public static boolean isAmbientAutoModpackMirror() {
        return ambientAutoModpackMirror;
    }

    @SubscribeEvent
    public static void onConfigLoad(final ModConfigEvent.Loading event) {
        if (event.getConfig().getSpec() == SPEC) {
            bake();
        }
    }

    @SubscribeEvent
    public static void onConfigReload(final ModConfigEvent.Reloading event) {
        if (event.getConfig().getSpec() == SPEC) {
            bake();
        }
    }

    private static void bake() {
        ambientEnabled = AMBIENT_ENABLED.get();
        ambientHttpPort = AMBIENT_HTTP_PORT.get();
        ambientPublicHost = AMBIENT_PUBLIC_HOST.get();
        ambientPublicUrl = AMBIENT_PUBLIC_URL.get();
        ambientSoundDir = AMBIENT_SOUND_DIR.get();
        ambientMaxRawSizeMiB = AMBIENT_MAX_RAW_SIZE_MIB.get();
        ambientDebounceTicks = AMBIENT_DEBOUNCE_TICKS.get();
        ambientWatchEnabled = AMBIENT_WATCH_ENABLED.get();
        ambientAutoModpackMirror = AMBIENT_AUTOMODPACK_MIRROR.get();
    }
}
