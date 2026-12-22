package com.physmod.compat.create;

import com.physmod.content.rope.RopeWinchBlock;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraftforge.fml.ModContainer;
import net.minecraftforge.fml.ModList;
import org.apache.maven.artifact.versioning.ArtifactVersion;
import org.apache.maven.artifact.versioning.DefaultArtifactVersion;

/**
 * Class-loading firewall for the OPTIONAL Create integration (bug 4). This class imports NO Create
 * types, so it loads safely whether or not Create is installed. The Create-importing classes
 * ({@link CreateRopeWinchBlock}, {@link CreateRopeWinchBlockEntity}) are referenced only inside
 * method bodies that are invoked exclusively when {@link #isLoaded()} is true; HotSpot resolves
 * those constant-pool entries lazily at first execution, so they are never loaded without Create.
 *
 * <p>{@link #isLoaded()} requires the {@code create} mod in the supported version range
 * {@code [0.5.1, 0.6)} (S3, bug-4 audit: Maven artifact ordering — the letter builds {@code 0.5.1.f}
 * etc. sort AFTER plain {@code 0.5.1} and below {@code 0.6}, verified against maven-artifact 3.8.5)
 * AND the 0.5.1 API surface (probed via the 0.5.1-only class
 * {@code com.simibubi.create.content.kinetics.BlockStressValues}). Create 6.x moved that class, so
 * the guard disables itself there and the winch keeps its manual + redstone drive instead of
 * crashing on a missing class. The version gate additionally rejects out-of-range builds that keep
 * the probed class but change semantics (mirrors the mods.toml {@code versionRange}).
 */
public final class CreateCompat {
    /** Supported Create range [0.5.1, 0.6) — inclusive lower, exclusive upper (mods.toml parity). */
    private static final ArtifactVersion MIN_CREATE = new DefaultArtifactVersion("0.5.1");
    private static final ArtifactVersion MAX_CREATE_EXCLUSIVE = new DefaultArtifactVersion("0.6");

    private static final boolean PRESENT = detect();

    private CreateCompat() {
    }

    private static boolean detect() {
        final ModList modList = ModList.get();
        if (modList == null || !modList.isLoaded("create")) {
            return false;
        }
        // S3 (bug-4 audit): version gate in addition to the class probe below.
        final ModContainer create = modList.getModContainerById("create").orElse(null);
        if (create == null) {
            return false;
        }
        final ArtifactVersion version = create.getModInfo().getVersion();
        if (version.compareTo(MIN_CREATE) < 0 || version.compareTo(MAX_CREATE_EXCLUSIVE) >= 0) {
            return false;
        }
        try {
            // 0.5.1-only API marker (initialize=false: do not run Create static init from here).
            Class.forName("com.simibubi.create.content.kinetics.BlockStressValues", false,
                    CreateCompat.class.getClassLoader());
            return true;
        } catch (final Throwable t) {
            return false;
        }
    }

    /** True when Create 0.5.1 is present and the kinetic winch compat may be used. */
    public static boolean isLoaded() {
        return PRESENT;
    }

    /** The kinetic winch block (implements Create {@code IRotate}). Call only when {@link #isLoaded()}. */
    public static RopeWinchBlock newWinchBlock() {
        return new CreateRopeWinchBlock();
    }

    /** The kinetic winch BE (extends Create {@code KineticBlockEntity}). Call only when {@link #isLoaded()}. */
    public static BlockEntity newWinchBE(final BlockPos pos, final BlockState state) {
        return new CreateRopeWinchBlockEntity(pos, state);
    }

    /** Registers the winch stress impact against Create's provider registry. Call only when loaded. */
    public static void registerStressValues() {
        CreateRopeWinchBlockEntity.registerStressValues();
    }
}