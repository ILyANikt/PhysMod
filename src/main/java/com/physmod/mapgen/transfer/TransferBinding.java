package com.physmod.mapgen.transfer;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.Tag;

import java.util.List;

/**
 * Per-kind transfer binding metadata stored inside {@code MapTemplate.transferTag()} (13.5 PART L1).
 *
 * <p>Each hook's capture sub-tag (keyed by {@link SubsystemTransferHook#id()}) may carry an
 * {@code Enabled} boolean — the mapmaker's per-kind transfer toggle edited in the binding GUI /
 * persisted with the template. Absent = enabled (legacy templates and fresh captures transfer
 * everything). Hooks consult {@link #isEnabled(CompoundTag, String)} on their own sub-tag before
 * materializing; the GUI/command surface uses {@link #count(CompoundTag, String)} to display the
 * captured subsystem counts per kind without loading any hook.
 *
 * <p>Pure NBT helpers — no level/hook access, headless-testable. The reserved key {@code Enabled}
 * never collides with hook payload keys (all payload lists use distinct capitalized names).
 */
public final class TransferBinding {

    /** Reserved per-kind toggle key inside a hook's capture sub-tag. */
    public static final String KEY_ENABLED = "Enabled";

    /** L1 FrontMine module kinds + L2/L3 compat kinds, in GUI/command display order (hook ids). */
    public static final String KIND_LOOT = "loot";
    public static final String KIND_LIGHTS = "lights";
    public static final String KIND_FOG = "fog";
    public static final String KIND_ZONES = "zones";
    public static final String KIND_DECORMOD = "decormod";
    public static final String KIND_CMDBLOCK = "cmdblock";
    /** Create contraption transfer lane ({@code CreateTransferHook.ID}, 13.5 L2). */
    public static final String KIND_CREATE = "create";
    /** Valkyrien Skies 2 ship transfer lane ({@code VsTransferHook.ID}, 13.5 L3). */
    public static final String KIND_VS2 = "vs2";

    private static final List<String> KINDS = List.of(
            KIND_LOOT, KIND_LIGHTS, KIND_FOG, KIND_ZONES, KIND_DECORMOD, KIND_CMDBLOCK,
            KIND_CREATE, KIND_VS2);

    private TransferBinding() {
    }

    /** The module kinds in display order (6 L1 FrontMine kinds + create/vs2 compat lanes). */
    public static List<String> kinds() {
        return KINDS;
    }

    /** True when {@code kind} is a known module kind (L1 or compat). */
    public static boolean isKind(final String kind) {
        return KINDS.contains(kind);
    }

    /**
     * Whether {@code kind} transfer is enabled in {@code transferTag}. Absent sub-tag or absent
     * {@code Enabled} flag = enabled (default). Never mutates the tag.
     */
    public static boolean isEnabled(final CompoundTag transferTag, final String kind) {
        if (transferTag == null || !transferTag.contains(kind, Tag.TAG_COMPOUND)) {
            return true;
        }
        return subTagEnabled(transferTag.getCompound(kind));
    }

    /**
     * Whether a hook's OWN capture sub-tag (as handed to {@code onPlace}) is enabled. Absent
     * {@code Enabled} flag = enabled (legacy snapshots). Never mutates the tag.
     */
    public static boolean subTagEnabled(final CompoundTag subTag) {
        return subTag == null || !subTag.contains(KEY_ENABLED, Tag.TAG_BYTE) || subTag.getBoolean(KEY_ENABLED);
    }

    /**
     * Persists the per-kind toggle into {@code transferTag} (creates the hook sub-tag when absent —
     * disabling a kind with no captured entries is a harmless no-op marker). Returns the tag.
     */
    public static CompoundTag setEnabled(final CompoundTag transferTag, final String kind, final boolean enabled) {
        final CompoundTag tag = transferTag == null ? new CompoundTag() : transferTag;
        // CompoundTag.getCompound returns a DETACHED empty tag when the key is absent — it must be
        // put back or the toggle on a kind with no captured entries (e.g. create/vs2 without the mod)
        // would be silently lost. Present sub-tags are mutated in place (payload lists preserved).
        final CompoundTag sub = tag.contains(kind, Tag.TAG_COMPOUND) ? tag.getCompound(kind) : new CompoundTag();
        sub.putBoolean(KEY_ENABLED, enabled);
        tag.put(kind, sub);
        return tag;
    }

    /**
     * Captured entry count of {@code kind} inside {@code transferTag} (sum of the hook's payload
     * lists). Reads NBT only — works for absent mods (e.g. decormod props captured on another
     * machine) and headless. Unknown kinds count 0.
     */
    public static int count(final CompoundTag transferTag, final String kind) {
        if (transferTag == null || kind == null || !transferTag.contains(kind, Tag.TAG_COMPOUND)) {
            return 0;
        }
        final CompoundTag sub = transferTag.getCompound(kind);
        return switch (kind) {
            case KIND_LOOT -> listSize(sub, "Spots");
            case KIND_LIGHTS -> listSize(sub, "Lights");
            case KIND_FOG -> listSize(sub, "Emitters");
            case KIND_ZONES -> listSize(sub, "Fields") + listSize(sub, "Players");
            case KIND_DECORMOD -> listSize(sub, "Props");
            case KIND_CMDBLOCK -> listSize(sub, "Commands");
            // Compat lanes: payload list keys written by CreateTransferHook.onCapture ("Contraptions")
            // and VsShipOps.capture ("Ships"). Absent sub-tag/list -> 0 (mod-absent / headless safe).
            case KIND_CREATE -> listSize(sub, "Contraptions");
            case KIND_VS2 -> listSize(sub, "Ships");
            default -> 0;
        };
    }

    /** Total captured entries across all kinds (L1 + compat). */
    public static int totalCount(final CompoundTag transferTag) {
        int sum = 0;
        for (final String kind : KINDS) {
            sum += count(transferTag, kind);
        }
        return sum;
    }

    /** True when any kind captured at least one entry. */
    public static boolean hasAny(final CompoundTag transferTag) {
        return totalCount(transferTag) > 0;
    }

    private static int listSize(final CompoundTag sub, final String key) {
        return sub.contains(key, Tag.TAG_LIST) ? sub.getList(key, Tag.TAG_COMPOUND).size() : 0;
    }
}
