package com.physmod.config;

import net.minecraftforge.common.ForgeConfigSpec;

public final class PhysModClientConfig {
    public static final ForgeConfigSpec SPEC;

    public static final ForgeConfigSpec.BooleanValue DEBUG_PHYSICS_OVERLAY;
    public static final ForgeConfigSpec.BooleanValue CLIENT_SOUND_ENABLED;
    public static final ForgeConfigSpec.BooleanValue LIGHTS_ENABLED;
    public static final ForgeConfigSpec.IntValue LIGHTS_QUALITY;
    public static final ForgeConfigSpec.BooleanValue LIGHTS_RETAIN_DISTANT;

    static {
        ForgeConfigSpec.Builder builder = new ForgeConfigSpec.Builder();

        builder.push("rendering");
        DEBUG_PHYSICS_OVERLAY = builder
                .comment("Render debug vectors and center-of-mass markers for nearby physical objects.")
                .define("debugPhysicsOverlay", false);
        builder.pop();

        builder.push("lights");
        LIGHTS_ENABLED = builder
                .comment("Enable the FrontMine deferred screen-space custom lighting renderer.")
                .define("lightsEnabled", true);
        LIGHTS_QUALITY = builder
                .comment("Custom lighting quality preset: 0 = LOW, 1 = MEDIUM, 2 = HIGH (default), 3 = ULTRA.")
                .defineInRange("lightsQuality", 2, 0, 3);
        LIGHTS_RETAIN_DISTANT = builder
                .comment("Allow distant custom lights (unloadWithChunk=false) to stay rendered across unloaded chunks on this client (requires server lights.retainDistantLights=true).")
                .define("lightsRetainDistant", true);
        builder.pop();

        builder.push("ambient");
        CLIENT_SOUND_ENABLED = builder
                .comment("Enable the FrontMine client javax.sound engine that plays WAV/MP3/FLAC/OGG originals "
                        + "(all formats decoded client-side — there is no resource pack) with exact resume, "
                        + "occlusion, fade and software pan. Files come from the local frontmine/audio/ folder "
                        + "(manifest sync / AutoModpack mirror), HTTP fallback. Loudness = MASTER slider x Sound "
                        + "Player volume (RECORDS/AMBIENT sliders are NOT used). When disabled, the client tells "
                        + "the server on login and ambient tracks stay silent (there is no vanilla fallback).")
                .define("clientSoundEnabled", true);
        builder.pop();

        SPEC = builder.build();
    }

    /** Whether the client javax.sound engine is enabled (local CLIENT config; read on the client). */
    public static boolean isClientSoundEnabled() {
        return CLIENT_SOUND_ENABLED.get();
    }

    /** Whether FrontMine custom deferred lights are enabled on this client. */
    public static boolean isLightsEnabled() {
        return SPEC.isLoaded() ? LIGHTS_ENABLED.get() : true;
    }

    public static void setLightsEnabled(final boolean enabled) {
        if (SPEC.isLoaded()) {
            LIGHTS_ENABLED.set(enabled);
            LIGHTS_ENABLED.save();
        }
    }

    /** Quality preset index (0 = LOW, 1 = MEDIUM, 2 = HIGH, 3 = ULTRA). */
    public static int getLightsQualityIndex() {
        return SPEC.isLoaded() ? LIGHTS_QUALITY.get() : 2;
    }

    public static void setLightsQualityIndex(final int index) {
        if (SPEC.isLoaded()) {
            LIGHTS_QUALITY.set(Math.max(0, Math.min(3, index)));
            LIGHTS_QUALITY.save();
        }
    }

    /** Whether this client opts in to rendering distant custom lights (unloadWithChunk=false) beyond unloaded chunks. */
    public static boolean isLightsRetainDistant() {
        return SPEC.isLoaded() ? LIGHTS_RETAIN_DISTANT.get() : true;
    }

    public static void setLightsRetainDistant(final boolean retain) {
        if (SPEC.isLoaded()) {
            LIGHTS_RETAIN_DISTANT.set(retain);
            LIGHTS_RETAIN_DISTANT.save();
        }
    }

    private PhysModClientConfig() {
    }
}
