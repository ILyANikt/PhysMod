package com.physmod.postfx.play;

import com.physmod.postfx.model.PostFxPreset;
import com.physmod.postfx.model.WorldAtmosphereConfig;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.Tag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.saveddata.SavedData;
import org.jetbrains.annotations.Nullable;

/**
 * Per-dimension persistent global world atmosphere ({@code frontmine_global_atmosphere.dat}).
 *
 * <p>Applies automatically to every player in the dimension whenever they are not overridden by a
 * targeted per-player {@code /fm env ...} override or a more specific {@code VisualField} /
 * {@code PostFxAura} atmosphere zone. Dedicated-server safe (zero client imports).</p>
 */
public final class GlobalAtmosphereSavedData extends SavedData {

    public static final String DATA_NAME = "frontmine_global_atmosphere";

    private WorldAtmosphereConfig globalConfig = WorldAtmosphereConfig.NONE;
    private String presetId = "";
    /**
     * True once an admin explicitly set a global atmosphere (even an astro-disabled one). An
     * explicit inactive config is a deliberate "suppress the client default-on astro sky" marker;
     * {@code clear} removes it and restores the default.
     */
    private boolean explicit = false;

    public static GlobalAtmosphereSavedData get(final ServerLevel level) {
        return level.getDataStorage().computeIfAbsent(
                GlobalAtmosphereSavedData::load, GlobalAtmosphereSavedData::new, DATA_NAME);
    }

    public static WorldAtmosphereConfig getConfig(final ServerLevel level) {
        return get(level).globalConfig;
    }

    public static String getPresetId(final ServerLevel level) {
        return get(level).presetId;
    }

    public static void setConfig(final ServerLevel level, @Nullable final WorldAtmosphereConfig cfg) {
        setConfig(level, cfg, "");
    }

    public static void setConfig(
            final ServerLevel level,
            @Nullable final WorldAtmosphereConfig cfg,
            @Nullable final String presetId
    ) {
        final GlobalAtmosphereSavedData data = get(level);
        final WorldAtmosphereConfig clean = (cfg != null ? cfg.sanitized() : WorldAtmosphereConfig.NONE);
        data.globalConfig = clean;
        data.presetId = clean.isActive() && presetId != null && !presetId.isBlank()
                ? PostFxPreset.sanitizeId(presetId) : "";
        data.explicit = true;
        data.setDirty();
        PostFxServerEngine.invalidateAll();
    }

    /**
     * Clears the dimension's global atmosphere. Returns {@code true} if an active or explicit
     * atmosphere was cleared.
     *
     * <p>Also serves as the "reset to built-in defaults" operation ({@code /fm env astro reset
     * global} / {@code all} and the VisualField GUI global-reset button): config becomes
     * {@link WorldAtmosphereConfig#NONE}, the explicit suppression flag is removed and the data
     * is marked dirty — the next save omits {@code GlobalConfig} entirely, so ALL persisted
     * legacy values (including an old micro-dot {@code AstroSunScale}) are gone and the client
     * default-on astro sky at fresh builder defaults applies again (no migration needed).</p>
     */
    public static boolean clear(final ServerLevel level) {
        final GlobalAtmosphereSavedData data = get(level);
        final boolean wasActive = data.globalConfig.isActive() || data.explicit;
        if (wasActive || !data.presetId.isEmpty()) {
            data.globalConfig = WorldAtmosphereConfig.NONE;
            data.presetId = "";
            data.explicit = false;
            data.setDirty();
            PostFxServerEngine.invalidateAll();
        }
        return wasActive;
    }

    public WorldAtmosphereConfig config() {
        return this.globalConfig;
    }

    public String presetId() {
        return this.presetId;
    }

    public boolean isActive() {
        return this.globalConfig.isActive();
    }

    /** True if a global atmosphere was explicitly set (including an astro-disabled suppression marker). */
    public boolean isExplicit() {
        return this.explicit;
    }

    // ------------------------------------------------------------------
    // NBT
    // ------------------------------------------------------------------

    public static GlobalAtmosphereSavedData load(final CompoundTag tag) {
        final GlobalAtmosphereSavedData data = new GlobalAtmosphereSavedData();
        if (tag.contains("GlobalConfig", Tag.TAG_COMPOUND)) {
            final WorldAtmosphereConfig loaded = WorldAtmosphereConfig.fromTag(tag.getCompound("GlobalConfig"));
            data.globalConfig = loaded;
            data.explicit = tag.getBoolean("Explicit") || loaded.isActive();
        }
        if (data.globalConfig.isActive() && tag.contains("PresetId", Tag.TAG_STRING)) {
            data.presetId = PostFxPreset.sanitizeId(tag.getString("PresetId"));
        }
        return data;
    }

    @Override
    public CompoundTag save(final CompoundTag tag) {
        if (this.globalConfig.isActive() || this.explicit) {
            tag.put("GlobalConfig", this.globalConfig.toTag());
            tag.putBoolean("Explicit", this.explicit);
            if (!this.presetId.isEmpty()) {
                tag.putString("PresetId", this.presetId);
            }
        }
        return tag;
    }
}
