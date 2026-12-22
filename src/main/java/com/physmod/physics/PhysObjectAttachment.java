package com.physmod.physics;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.physmod.config.PhysModServerConfig;
import org.jetbrains.annotations.NotNull;
import org.valkyrienskies.core.api.ships.LoadedServerShip;
import org.valkyrienskies.core.api.ships.PhysShip;
import org.valkyrienskies.core.api.ships.ShipPhysicsListener;
import org.valkyrienskies.core.api.world.PhysLevel;
import org.valkyrienskies.mod.api.ValkyrienSkies;
import org.valkyrienskies.mod.api.VsApi;

/**
 * VS 2.4 ship attachment for FrontMine-controlled physical objects: a registered, persistent,
 * Jackson-serializable {@link ShipPhysicsListener} feeding the version-neutral {@link PhysObjectCore}.
 *
 * <p><b>VS 2.4-only class.</b> It implements {@code ShipPhysicsListener} and references {@code PhysLevel},
 * neither of which exists on VS 2.3. It must therefore only be loaded through the 2.4 compat path
 * ({@code com.physmod.physics.compat.VsCompat24}); common code must never reference it directly.
 * On VS 2.3 the same {@link PhysObjectCore} state is persisted via {@code ServerShip.saveAttachment}
 * and ticked through a {@code ShipForcesInducer} dynamic proxy (see {@code VsCompat23}).
 *
 * <p>Registration happens in {@code FMLCommonSetupEvent#enqueueWork} with a stable key; the class is
 * {@code final} with a no-arg constructor as required by the 2.4 attachment registry.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public final class PhysObjectAttachment extends PhysObjectCore implements ShipPhysicsListener {
    // Round 4 final rebrand: key renamed physmod:phys_object -> frontmine:phys_object. Only the
    // damping values are serialized (forces/springs are transient), so VS 2.4 ships saved under the
    // OLD key simply re-acquire config-default damping on the next getOrCreate — no mechanic change.
    // VS 2.3 keys attachments by CLASS (ServerShip.saveAttachment), unaffected by this rename.
    private static final String ATTACHMENT_KEY = "frontmine:phys_object";

    public PhysObjectAttachment() {
        super();
    }

    public static void register() {
        VsApi api = ValkyrienSkies.api();
        api.registerAttachment(
                api.newAttachmentRegistrationBuilder(PhysObjectAttachment.class)
                        .key(ATTACHMENT_KEY)
                        .build()
        );
    }

    public static PhysObjectAttachment getOrCreate(final LoadedServerShip ship) {
        PhysObjectAttachment existing = ship.getAttachment(PhysObjectAttachment.class);
        if (existing != null) {
            return existing;
        }
        PhysObjectAttachment created = new PhysObjectAttachment();
        created.setLinearDamping(PhysModServerConfig.getDefaultLinearDamping());
        created.setAngularDamping(PhysModServerConfig.getDefaultAngularDamping());
        ship.setAttachment(created);
        return created;
    }

    @Override
    public void physTick(@NotNull final PhysShip physShip, @NotNull final PhysLevel physLevel) {
        // 2.4 PhysShip exposes physics-stage velocity/mass/inertia directly (thread-safe, current tick).
        tick(
                physShip,
                physShip.getVelocity(),
                physShip.getAngularVelocity(),
                physShip.getMass(),
                physShip.getMomentOfInertia()
        );
    }
}