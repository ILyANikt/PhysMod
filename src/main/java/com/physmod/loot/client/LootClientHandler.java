package com.physmod.loot.client;

import com.physmod.PhysMod;
import com.physmod.config.PhysModServerConfig;
import com.physmod.loot.entity.LootSpotEntity;
import com.physmod.loot.network.C2SFocusLootSpotPacket;
import com.physmod.loot.network.C2SPickupLootSpotPacket;
import com.physmod.loot.network.C2SRequestLootSpotEditPacket;
import com.physmod.loot.network.LootNetwork;
import com.physmod.registry.ModItems;
import com.physmod.util.EditorPermissions;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.client.event.ClientPlayerNetworkEvent;
import net.minecraftforge.client.event.InputEvent;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;
import org.jetbrains.annotations.Nullable;

/**
 * Client-side gaze targeting, charge progression, right-click pickup trigger, and Phase 6.2
 * creative editor wand ({@link ModItems#LOOT_SPOT_EDITOR}) interaction for {@link LootSpotEntity}.
 *
 * <p>Iterates {@link ClientLevel#entitiesForRendering()} rather than a world-space AABB query so
 * loot spots living in a Valkyrien Skies 2 shipyard are found seamlessly alongside main-world
 * spots, with world-space positions computed via {@link ClientLootShipHelper}.
 */
@Mod.EventBusSubscriber(modid = PhysMod.MOD_ID, value = Dist.CLIENT, bus = Mod.EventBusSubscriber.Bus.FORGE)
public final class LootClientHandler {

    private static final double LOS_SURFACE_TOLERANCE_SQR = 0.15 * 0.15;
    private static final double EDITOR_RANGE = 8.0;
    private static final float EDITOR_MIN_HIT_RADIUS = 0.35f;

    private static int focusedEntityId = -1;
    private static int editorHoveredEntityId = -1;
    private static int chargeTicks = 0;
    private static int prevChargeTicks = 0;
    private static int pickupCooldownTicks = 0;

    private LootClientHandler() {
    }

    public static int getFocusedEntityId() {
        return focusedEntityId;
    }

    public static int getEditorHoveredEntityId() {
        return editorHoveredEntityId;
    }

    public static boolean isHoldingEditor(@Nullable final LocalPlayer player) {
        if (!EditorPermissions.canUseEditor(player)) {
            return false;
        }
        return player.getMainHandItem().is(ModItems.LOOT_SPOT_EDITOR.get())
                || player.getOffhandItem().is(ModItems.LOOT_SPOT_EDITOR.get());
    }

    /**
     * Smoothly interpolated charge progress in {@code [0, 1]} for rendering the radial fill arc.
     */
    public static float getChargeProgress(final int entityId, final int requiredTicks, final float partialTick) {
        if (entityId != focusedEntityId) {
            return 0.0f;
        }
        if (requiredTicks <= 0) {
            return 1.0f;
        }
        final float interp = Mth.lerp(partialTick, prevChargeTicks, chargeTicks);
        return Mth.clamp(interp / (float) requiredTicks, 0.0f, 1.0f);
    }

    private static void resetLocalState() {
        focusedEntityId = -1;
        editorHoveredEntityId = -1;
        chargeTicks = 0;
        prevChargeTicks = 0;
        pickupCooldownTicks = 0;
    }

    private static void clearFocusAndNotify() {
        if (focusedEntityId != -1) {
            focusedEntityId = -1;
            chargeTicks = 0;
            prevChargeTicks = 0;
            LootNetwork.sendToServer(new C2SFocusLootSpotPacket(-1));
        }
    }

    @SubscribeEvent
    public static void onClientLogout(final ClientPlayerNetworkEvent.LoggingOut event) {
        resetLocalState();
        LootClipboard.clear();
    }

    @SubscribeEvent
    public static void onClientTick(final TickEvent.ClientTickEvent event) {
        if (event.phase != TickEvent.Phase.END) {
            return;
        }
        final Minecraft mc = Minecraft.getInstance();
        final LocalPlayer player = mc.player;
        final ClientLevel level = mc.level;
        if (player == null || level == null) {
            resetLocalState();
            return;
        }
        if (mc.isPaused()) {
            return;
        }
        if (pickupCooldownTicks > 0) {
            pickupCooldownTicks--;
        }
        if (!player.isAlive() || player.isSpectator() || mc.screen != null) {
            editorHoveredEntityId = -1;
            clearFocusAndNotify();
            return;
        }

        // Phase 6.2: when holding the Loot Spot Editor wand, raycast both active & inactive spots
        // within 8 blocks and suppress normal pickup gaze charging.
        if (isHoldingEditor(player)) {
            clearFocusAndNotify();
            final LootSpotEntity target = findEditorTarget(level, player);
            editorHoveredEntityId = target != null ? target.getId() : -1;
            return;
        }
        editorHoveredEntityId = -1;

        final double pickupRange = PhysModServerConfig.getLootPickupRange();
        final LootSpotEntity bestSpot = findTargetSpot(level, player, pickupRange, false);

        final int newFocusedId = bestSpot != null ? bestSpot.getId() : -1;
        if (newFocusedId != focusedEntityId) {
            focusedEntityId = newFocusedId;
            prevChargeTicks = 0;
            chargeTicks = 0;
            LootNetwork.sendToServer(new C2SFocusLootSpotPacket(focusedEntityId));
        } else if (bestSpot != null) {
            prevChargeTicks = chargeTicks;
            final int required = bestSpot.getEffectiveChargeTicks();
            if (required <= 0) {
                chargeTicks = 1;
            } else if (chargeTicks < required) {
                chargeTicks++;
            }
        }
    }

    /**
     * Finds the nearest aimed {@link LootSpotEntity} (active or inactive) within
     * {@value #EDITOR_RANGE} blocks for the creative editor wand (VS2-aware).
     */
    @Nullable
    public static LootSpotEntity findEditorTarget(final ClientLevel level, final LocalPlayer player) {
        return findTargetSpot(level, player, EDITOR_RANGE, true);
    }

    @Nullable
    private static LootSpotEntity findTargetSpot(
            final ClientLevel level,
            final LocalPlayer player,
            final double maxRange,
            final boolean includeInactive
    ) {
        final Vec3 eye = player.getEyePosition(1.0f);
        final Vec3 look = player.getViewVector(1.0f).normalize();

        LootSpotEntity bestSpot = null;
        double bestT = Double.POSITIVE_INFINITY;

        for (final Entity entity : level.entitiesForRendering()) {
            if (!(entity instanceof LootSpotEntity spot) || !spot.isAlive()) {
                continue;
            }
            if (!includeInactive && !spot.isSpotActive()) {
                continue;
            }
            final Vec3 center = ClientLootShipHelper.getRenderWorldCenterPos(level, spot, 1.0f);
            final Vec3 toCenter = center.subtract(eye);
            final double distSqr = toCenter.lengthSqr();
            if (distSqr > maxRange * maxRange) {
                continue;
            }
            final float radius = includeInactive
                    ? Math.max(spot.getEffectiveRingRadius(), EDITOR_MIN_HIT_RADIUS)
                    : spot.getEffectiveRingRadius();
            final double t = toCenter.dot(look);
            if (t < 0.0 || t > maxRange + radius || t >= bestT) {
                continue;
            }
            // Ray-sphere distance squared from closest point along ray to spot center
            final double perpDistSqr = distSqr - t * t;
            if (perpDistSqr > (double) radius * (double) radius) {
                continue;
            }
            // Line-of-sight check (0.15 block surface tolerance)
            final BlockHitResult clip = level.clip(new ClipContext(
                    eye,
                    center,
                    ClipContext.Block.COLLIDER,
                    ClipContext.Fluid.NONE,
                    player
            ));
            if (clip.getType() == HitResult.Type.BLOCK
                    && clip.getLocation().distanceToSqr(center) > LOS_SURFACE_TOLERANCE_SQR) {
                continue;
            }
            bestT = t;
            bestSpot = spot;
        }
        return bestSpot;
    }

    @SubscribeEvent
    public static void onInteractionKey(final InputEvent.InteractionKeyMappingTriggered event) {
        if (!event.isUseItem()) {
            return;
        }
        final Minecraft mc = Minecraft.getInstance();
        if (mc.level == null || mc.player == null || mc.screen != null) {
            return;
        }

        // Phase 6.2: Loot Spot Editor wand interactions (Creative-only: RMB spot -> editor/gizmo, RMB block -> picker)
        if (EditorPermissions.canUseEditor(mc.player) && isHoldingEditor(mc.player)) {
            final LootSpotEntity editorTarget = findEditorTarget(mc.level, mc.player);
            if (editorTarget != null) {
                event.setCanceled(true);
                event.setSwingHand(true);
                LootNetwork.sendToServer(new C2SRequestLootSpotEditPacket(
                        editorTarget.getId(), mc.player.isShiftKeyDown()));
                return;
            }
            if (mc.hitResult instanceof BlockHitResult bhr && bhr.getType() == HitResult.Type.BLOCK) {
                event.setCanceled(true);
                event.setSwingHand(true);
                mc.setScreen(new LootSpotPickerScreen(bhr.getBlockPos(), bhr.getDirection(), bhr.getLocation()));
                return;
            }
            return;
        }

        // Standard gameplay pickup interaction
        if (focusedEntityId == -1 || pickupCooldownTicks > 0) {
            return;
        }
        if (!(mc.level.getEntity(focusedEntityId) instanceof LootSpotEntity spot)
                || !spot.isAlive()
                || !spot.isSpotActive()) {
            return;
        }
        final int required = spot.getEffectiveChargeTicks();
        final float progress = getChargeProgress(focusedEntityId, required, 1.0f);
        if (progress < 1.0f) {
            return;
        }

        event.setCanceled(true);
        event.setSwingHand(true);
        LootNetwork.sendToServer(new C2SPickupLootSpotPacket(focusedEntityId));

        // Reset local focus & apply short debounce so instant-respawn spots cleanly re-charge
        // and inventory-full retries work without double-sending on the same click.
        focusedEntityId = -1;
        chargeTicks = 0;
        prevChargeTicks = 0;
        pickupCooldownTicks = 4;
    }
}
