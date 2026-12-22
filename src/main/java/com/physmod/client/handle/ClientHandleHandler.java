package com.physmod.client.handle;

import com.physmod.PhysMod;
import com.physmod.config.PhysModServerConfig;
import com.physmod.content.handle.HandleBlock;
import com.physmod.content.handle.HandleBlockEntity;
import com.physmod.network.C2SHandleScrollPacket;
import com.physmod.network.C2SHandleStartPacket;
import com.physmod.network.C2SHandleStopPacket;
import com.physmod.network.ModNetwork;
import com.physmod.network.S2CHandleHoldersPacket;
import com.physmod.physics.VsBridge;
import com.physmod.physics.handle.HandleHoldController;
import com.mojang.blaze3d.platform.InputConstants;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.util.Mth;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.client.event.InputEvent;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.event.entity.player.PlayerInteractEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;
import org.jetbrains.annotations.Nullable;
import org.lwjgl.glfw.GLFW;

import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;

/**
 * Client-side HANDLE interaction (Phase 2, bug 7 redesign). Physical-client only ({@link Dist#CLIENT});
 * never referenced from common code except through {@code DistExecutor} in the S2C packet handler.
 *
 * <ul>
 *   <li><b>Grab</b>: empty-hand right click on a handle — in the shipyard OR on static world blocks
 *       (static handles pull the player too, see below). Mode is chosen at grab time from
 *       {@code player.isShiftKeyDown()} (shift = mode 2), but a handle on STATIC blocks is always
 *       mode 1: there is no structure to move, so shift pulls the player as well. The client starts
 *       optimistically and sends {@link C2SHandleStartPacket}; the server validates and reconciles via
 *       {@link S2CHandleHoldersPacket} (a rejection clears the local state). Mode 1 initial
 *       {@code desiredRange} = actual grab distance clamped to [1, min(maxRange, reach)] (original).</li>
 *   <li><b>Mode 1 (no shift, or any static handle)</b>: the player is pulled CLIENT-side every client
 *       tick (original velocity-steering): {@code setDeltaMovement(old*0.25 + clamp(goalEye - eye, 2.0)*0.2)}
 *       (round 3: error gain 0.3 → 0.2 — the pull-up is deliberately slower/longer than the original)
 *       with {@code goalEye = grabWorld + look*(-(desiredRange*0.4) - max(-look.y, 0))}; fall distance is
 *       reset. Works identically for ship handles and static handles (grab center of a static handle is
 *       its world position) — looking up at a handle above pulls the player up to it (climb/pull-up).
 *       No server force is applied to any ship in this mode.</li>
 *   <li><b>Mode 2 (shift, ship handles only)</b>: the structure is pulled by the server's continuous PD
 *       force; the client does not move the player.</li>
 *   <li><b>Range</b>: mouse scroll (±0.25/notch) and W/S (±0.5/press) adjust {@code desiredRange},
 *       clamped per mode (mode 1: [1, min(maxRange, reach)], mode 2: [holdFloor, holdMax]).
 *       Scroll events are cancelled so the hotbar does not switch while holding — but only while no
 *       Screen is open (S7: an open GUI keeps its own scroll). Mode 1 steering likewise pauses while
 *       a Screen is open.</li>
 *   <li><b>Release (H6 hold-RMB)</b>: the hold is active ONLY while the use key ({@code options.keyUse},
 *       remappable) is physically held down — releasing RMB stops it in BOTH modes, checked every client
 *       tick (original Sable {@code onUse GLFW_RELEASE -> release}). Also released by: the attack key
 *       ({@code options.keyAttack}, matched through {@link KeyMapping} — never hardcoded buttons, lesson
 *       from Aeronautics issue #265), death, elytra, item switch, running out of the drop gate, or a
 *       server-side expiry. While a Screen is open the use-key check is skipped (vanilla
 *       {@code KeyMapping.releaseAll()} clears key states on GUI open; the hold persists through GUIs,
 *       S7) and resumes on close — a then-physically-unheld use key releases (raw GLFW state fallback
 *       after GUI close, S1 round-2).</li>
 *   <li><b>Keepalive</b>: a scroll packet every {@value #KEEPALIVE_INTERVAL} ticks refreshes the
 *       server TTL ({@link HandleHoldController#HOLD_TTL_TICKS} ticks).</li>
 * </ul>
 *
 * <p><b>Bug 7 swing-animation fix (5 tricks from the original):</b>
 * (а) the swing is FROZEN every client tick ({@code swingTime=0; swinging=true; swingingArm=MAIN_HAND})
 * instead of looping — the old {@code swinging=true}-only code let vanilla cycle swingTime 0→8 forever
 * (the reported endless punch animation);
 * (б) a one-shot {@code swing()} at grab plus releasing the attack key ({@code setDown(false)} +
 * draining clicks — 1.20.1 has no {@code KeyMapping.release()});
 * (в) attack input is intercepted via {@link InputEvent.InteractionKeyMappingTriggered} while holding
 * (cancelled → no punch / no block breaking; the click releases the hold instead);
 * (г) a {@value #USE_COOLDOWN_TICKS}-tick countdown after release blocks immediate re-grab;
 * (д) remote holders get the same frozen static pose (no looping swing in third person).
 *
 * <p><b>S3 (release reset):</b> the freeze leaves {@code swinging=true}; on every release path
 * ({@code sendStop}, or a server S2C-inactive entry for the local player or a remote holder) the pose
 * is cleared ({@code swinging=false; swingTime=0}) so vanilla does not play out a residual 8-tick
 * "ghost punch" after the hold ended. The reported "grab pose persists until I punch again" bug was
 * the H6 toggle hold: nothing released on RMB-up, so {@link #freezeSwing} re-applied the pose every
 * tick forever; the hold-RMB release gate fixes it at the root (release → {@code sendStop} →
 * unfreeze the very same tick).
 *
 * <p><b>Round-3 hardening:</b> {@link #unfreezeSwing} additionally zeroes the rendered animation
 * floats ({@code attackAnim=0; oAttackAnim=0}) so the arm is idle on the next frame WITHOUT waiting
 * for vanilla's {@code updateSwingTime()} recomputation (which only runs via
 * {@code Player.serverAiStep}/{@code RemotePlayer.aiStep} and left the frozen frame visible when
 * delayed/skipped — the round-3 "arm stays raised until I punch" report). Also, an S2C-inactive entry
 * for a DIFFERENT handle position (the old hold's stop-ack while switching grabs) no longer clears the
 * fresh optimistic hold — see {@link #onHoldersPacket}.
 */
@Mod.EventBusSubscriber(modid = PhysMod.MOD_ID, value = Dist.CLIENT, bus = Mod.EventBusSubscriber.Bus.FORGE)
public final class ClientHandleHandler {
    private static final double SCROLL_STEP = 0.25;
    private static final double KEY_STEP = 0.5;
    private static final int KEEPALIVE_INTERVAL = 5;
    /** (г) Re-use protection: ticks after a release during which a new grab is ignored (original ~4). */
    private static final int USE_COOLDOWN_TICKS = 4;
    /** Mode 1 steering: max length of the eye-position error vector (original clamp 2.0). */
    private static final double STEER_DIFF_CLAMP = 2.0;
    /** Mode 1 steering: old-velocity retention / error gain (original 0.25 / 0.3; round 3: gain 0.3 → 0.2 for a slower, longer pull-up). */
    private static final double STEER_OLD_FACTOR = 0.25;
    private static final double STEER_ERROR_FACTOR = 0.2;
    /** Mode 1 effective offset per desiredRange block (original 0.4 → 0.4–2.0 blocks). */
    private static final double STEER_RANGE_FACTOR = 0.4;

    @Nullable
    private static LocalHold localHold;
    private static final Map<Integer, RemoteHold> REMOTE_HOLDS = new HashMap<>();
    @Nullable
    private static ClientLevel lastLevel;
    private static int keepaliveTicker;
    private static int useCooldownTicks;

    private ClientHandleHandler() {
    }

    private static final class LocalHold {
        final BlockPos pos;
        final boolean mode2;
        double desiredRange;

        LocalHold(final BlockPos pos, final boolean mode2, final double desiredRange) {
            this.pos = pos;
            this.mode2 = mode2;
            this.desiredRange = desiredRange;
        }
    }

    private record RemoteHold(BlockPos pos, boolean mode2) {
    }

    // ---------------------------------------------------------------------------------------------
    // Grab (right click, empty hand)
    // ---------------------------------------------------------------------------------------------

    @SubscribeEvent
    public static void onRightClickBlock(final PlayerInteractEvent.RightClickBlock event) {
        if (!event.getLevel().isClientSide() || event.getHand() != InteractionHand.MAIN_HAND) {
            return;
        }
        if (!(event.getEntity() instanceof LocalPlayer player)) {
            return;
        }
        if (useCooldownTicks > 0) {
            return; // (г) re-use protection right after a release
        }
        if (player.isSpectator() || !player.getMainHandItem().isEmpty()) {
            return;
        }
        final BlockPos pos = event.getPos();
        final BlockState state = event.getLevel().getBlockState(pos);
        if (!(state.getBlock() instanceof HandleBlock)) {
            return;
        }
        // Static-world handles are grabbable too: they pull the PLAYER (mode 1 semantics) — there is
        // no structure to move, so shift on a static handle also pulls the player (normalized here
        // and authoritatively in HandleHoldController.startHold).
        final boolean mode2 = player.isShiftKeyDown() && VsBridge.isInShipyard(event.getLevel(), pos);
        if (localHold != null) {
            if (localHold.pos.equals(pos)) {
                event.setCanceled(true); // already holding this handle
                return;
            }
            sendStop(); // grabbing a different handle switches
        }

        final Vec3 grabCenter = HandleBlockEntity.getGrabCenter(event.getLevel(), pos, state);
        final double distance = player.getEyePosition().distanceTo(grabCenter);
        final double reach = player.getBlockReach();
        // Original: mode 1 desiredRange = grab distance clamped to [1, min(maxRange, reach)];
        // mode 2 scroll distance clamped to [holdFloor, holdMax].
        final double desiredRange = mode2
                ? Mth.clamp(distance, PhysModServerConfig.getHandleHoldFloor(), PhysModServerConfig.getHandleHoldMax())
                : Mth.clamp(distance, 1.0, Math.max(1.0, Math.min(PhysModServerConfig.getHandleMaxRange(), reach)));

        localHold = new LocalHold(pos.immutable(), mode2, desiredRange);
        keepaliveTicker = 0;
        ModNetwork.sendToServer(new C2SHandleStartPacket(pos, mode2, desiredRange));
        // (б) One-shot grab swing + release the attack key so a held LMB cannot punch while holding.
        // 1.20.1 KeyMapping has no instance release(): setDown(false) + drain clicks is the equivalent.
        player.swing(InteractionHand.MAIN_HAND);
        final KeyMapping keyAttack = Minecraft.getInstance().options.keyAttack;
        keyAttack.setDown(false);
        while (keyAttack.consumeClick()) {
            // drain pending attack clicks
        }
        // Cancel so vanilla offhand use / placement cannot interfere with the grab.
        event.setCanceled(true);
    }

    // ---------------------------------------------------------------------------------------------
    // (в) Attack-input intercept: while holding, attack clicks release the hold instead of punching
    // ---------------------------------------------------------------------------------------------

    @SubscribeEvent
    public static void onInteractionKey(final InputEvent.InteractionKeyMappingTriggered event) {
        if (localHold == null || !event.isAttack()) {
            return; // use input stays untouched here: RMB-UP releases via the clientTick keyUse gate (H6)
        }
        event.setCanceled(true); // consume: no swing, no punch, no block breaking while holding
        sendStop();
    }

    // ---------------------------------------------------------------------------------------------
    // Client tick: release conditions, mode 1 steering, W/S range, keepalive, swing freeze
    // ---------------------------------------------------------------------------------------------

    @SubscribeEvent
    public static void onClientTick(final TickEvent.ClientTickEvent event) {
        if (event.phase != TickEvent.Phase.END) {
            return;
        }
        final Minecraft minecraft = Minecraft.getInstance();
        if (minecraft.level != lastLevel) {
            lastLevel = minecraft.level;
            // World/dimension change: release through sendStop (stop packet + unfreeze) instead of
            // dropping the state silently; the server tick also releases authoritatively on a
            // dimension change. No player (disconnect) -> nothing to send/unfreeze.
            if (localHold != null && minecraft.player != null) {
                sendStop();
            } else {
                localHold = null;
            }
            REMOTE_HOLDS.clear();
        }
        if (useCooldownTicks > 0) {
            useCooldownTicks--;
        }
        if (minecraft.player == null || minecraft.level == null) {
            localHold = null; // server logout/TTL releases authoritatively; no connection to notify
            if (minecraft.player != null) {
                unfreezeSwing(minecraft.player); // never leave a frozen grab pose behind
            }
            REMOTE_HOLDS.clear();
            return;
        }

        if (localHold != null) {
            tickLocalHold(minecraft, minecraft.player);
        }

        // Remote holders: frozen static grab pose (д); prune entities that left tracking.
        final Iterator<Map.Entry<Integer, RemoteHold>> iterator = REMOTE_HOLDS.entrySet().iterator();
        while (iterator.hasNext()) {
            final Map.Entry<Integer, RemoteHold> entry = iterator.next();
            if (minecraft.level.getEntity(entry.getKey()) instanceof LivingEntity living) {
                freezeSwing(living);
            } else {
                iterator.remove();
            }
        }
    }

    private static void tickLocalHold(final Minecraft minecraft, final LocalPlayer player) {
        if (!player.isAlive() || player.isSpectator() || player.isFallFlying()
                || !player.getMainHandItem().isEmpty()) {
            sendStop();
            return;
        }
        // H6 (hold-RMB): the hold lives ONLY while the use key is physically held down — releasing
        // RMB ends it in BOTH modes (original Sable onUse GLFW_RELEASE -> release), which also stops
        // the frozen grab pose the same tick (the old toggle hold kept re-freezing it forever).
        // Checked every client tick through the remappable KeyMapping (issue #265: no hardcoded
        // buttons). Skipped while a Screen is open: vanilla KeyMapping.releaseAll() clears key states
        // on GUI open and the hold persists through GUIs (S7). S1 (round-2): after closing a GUI the
        // KeyMapping stays cleared until the key is pressed again, so a still-physically-held use key
        // is detected through the raw GLFW state (isUseKeyHeld) — the hold survives GUI close.
        if (minecraft.screen == null && !isUseKeyHeld(minecraft)) {
            sendStop();
            return;
        }
        if (minecraft.options.keyAttack.isDown()) {
            sendStop(); // release via the remappable attack KeyMapping (issue #265 lesson)
            return;
        }
        final BlockState state = minecraft.level.getBlockState(localHold.pos);
        if (!(state.getBlock() instanceof HandleBlock)) {
            sendStop(); // handle broken / ship disassembled
            return;
        }
        final Vec3 grabWorld = HandleBlockEntity.getGrabCenter(minecraft.level, localHold.pos, state);
        // Same drop gate as the server (S1): dist(goal, grab) <= (reach + dropDistanceSlack)^2, with the
        // mode 2 camera hold goal as reference (mode 1: the eye). Gate values live in the SERVER config
        // (W1 round-2: Forge syncs SERVER server->client at login and FrontMine re-syncs on runtime file
        // edits), so the client and server gates match even on a dedicated server. COMMON is NOT synced.
        final Vec3 reference = localHold.mode2
                ? player.getEyePosition().add(player.getLookAngle().scale(
                        Math.max(PhysModServerConfig.getHandleHoldFloor(), localHold.desiredRange)))
                : player.getEyePosition();
        final double validRange = player.getBlockReach() + PhysModServerConfig.getHandleDropDistanceSlack();
        if (reference.distanceToSqr(grabWorld) > validRange * validRange) {
            sendStop(); // original drop gate: too far from the grab point
            return;
        }

        while (minecraft.options.keyUp.consumeClick()) {
            adjustRange(-KEY_STEP); // W: pull closer
        }
        while (minecraft.options.keyDown.consumeClick()) {
            adjustRange(KEY_STEP); // S: push farther
        }
        if (++keepaliveTicker >= KEEPALIVE_INTERVAL) {
            keepaliveTicker = 0;
            ModNetwork.sendToServer(new C2SHandleScrollPacket(localHold.pos, localHold.desiredRange));
        }

        // S7 (optional): pause mode 1 player steering while a Screen is open (release checks, keepalive,
        // range keys and the frozen pose above still run, so the hold persists and reconciles normally).
        if (!localHold.mode2 && minecraft.screen == null) {
            steerMode1(player, grabWorld);
        }
        // (а) Freeze the swing pose every tick — NEVER call swing() in a loop (the old bug: vanilla
        // advanced swingTime 0→8 and restarted, producing the endless punch animation).
        freezeSwing(player);
    }

    /**
     * S1 (round-2): true while the use key is physically held. Vanilla {@code KeyMapping.releaseAll()}
     * (GUI open) clears {@code keyUse.isDown} and it stays false after closing the GUI until the key
     * is pressed again — a still-held RMB would release the hold on GUI close. Fall back to the raw
     * GLFW state: mouse buttons via {@code glfwGetMouseButton}, keyboard keys via
     * {@link InputConstants#isKeyDown} (which only queries {@code glfwGetKey} — verified against
     * 1.20.1 bytecode, hence the mouse branch). Still remappable through {@code options.keyUse.getKey()}
     * (issue #265: no hardcoded buttons).
     */
    private static boolean isUseKeyHeld(final Minecraft minecraft) {
        if (minecraft.options.keyUse.isDown()) {
            return true;
        }
        final InputConstants.Key key = minecraft.options.keyUse.getKey();
        final long window = minecraft.getWindow().getWindow();
        return key.getType() == InputConstants.Type.MOUSE
                ? GLFW.glfwGetMouseButton(window, key.getValue()) == GLFW.GLFW_PRESS
                : InputConstants.isKeyDown(window, key.getValue());
    }

    /**
     * Mode 1 (original client velocity-steering): pull the player's eye toward
     * {@code grabWorld + look * (-(desiredRange*0.4) - max(-look.y, 0))}. Looking up shortens the
     * offset term and climbs; the ship itself receives no server force in this mode.
     */
    private static void steerMode1(final LocalPlayer player, final Vec3 grabWorld) {
        final Vec3 look = player.getLookAngle();
        final double offset = localHold.desiredRange * STEER_RANGE_FACTOR;
        final Vec3 goalEye = grabWorld.add(look.scale(-offset - Math.max(-look.y, 0.0)));
        Vec3 diff = goalEye.subtract(player.getEyePosition());
        final double length = diff.length();
        if (!Double.isFinite(length)) {
            return;
        }
        if (length > STEER_DIFF_CLAMP) {
            diff = diff.scale(STEER_DIFF_CLAMP / length);
        }
        player.setDeltaMovement(player.getDeltaMovement().scale(STEER_OLD_FACTOR).add(diff.scale(STEER_ERROR_FACTOR)));
        player.resetFallDistance();
    }

    /**
     * (а/д) Frozen grab pose: swingTime pinned to 0 with swinging=true renders a static arm instead
     * of a looping punch. Client-only visual state; applied to the local player and remote holders.
     */
    private static void freezeSwing(final LivingEntity entity) {
        entity.swingTime = 0;
        entity.swinging = true;
        entity.swingingArm = InteractionHand.MAIN_HAND;
    }

    /**
     * S3 + round-3 hardening: undo the frozen grab pose on release and FORCE the arm to idle
     * immediately. {@link #freezeSwing} leaves {@code swinging=true}; if that is not cleared, vanilla
     * advances {@code swingTime} and plays a residual "ghost punch" after the hold ended.
     *
     * <p>Round-3 root cause (verified against 1.20.1 bytecode): clearing {@code swinging}/{@code swingTime}
     * alone only schedules the reset — the RENDERED pose is {@code getAttackAnim(partialTick)} =
     * lerp({@code oAttackAnim}, {@code attackAnim}), and those floats are recomputed from
     * {@code swingTime} by {@code LivingEntity.updateSwingTime()}, which runs ONLY through
     * {@code Player.serverAiStep()} (local player: {@code LocalPlayer.isEffectiveAi()=true}) or
     * {@code RemotePlayer.aiStep()}. Until that next recomputation the renderer keeps showing the
     * frozen frame, and any path where the recomputation is delayed/skipped (tick paused, immobile
     * gate, entity not ticking) left the grab pose stuck until a new swing (the reported "arm stays
     * raised until I punch" bug). Resetting BOTH anim floats here makes the arm idle on the very next
     * rendered frame without waiting for vanilla and without needing a new punch; the subsequent
     * {@code updateSwingTime()} then keeps it at 0 ({@code swinging=false} → {@code swingTime=0} →
     * {@code attackAnim=0}).
     */
    private static void unfreezeSwing(final LivingEntity entity) {
        entity.swinging = false;
        entity.swingTime = 0;
        entity.attackAnim = 0.0F;
        entity.oAttackAnim = 0.0F;
    }

    // ---------------------------------------------------------------------------------------------
    // Scroll: range adjustment, hotbar switching suppressed while holding
    // ---------------------------------------------------------------------------------------------

    @SubscribeEvent
    public static void onMouseScroll(final InputEvent.MouseScrollingEvent event) {
        if (localHold == null) {
            return;
        }
        // S7: while a Screen is open the scroll belongs to the GUI (list scrolling etc.) — do not
        // hijack/cancel it. Only adjust the hold range during normal gameplay (no screen).
        if (Minecraft.getInstance().screen != null) {
            return;
        }
        final double delta = event.getScrollDelta();
        if (delta == 0.0) {
            return;
        }
        // Round 3: sign INVERTED per user report (the old mapping felt backwards). Scroll UP now
        // INCREASES desiredRange (hold farther / push away), scroll DOWN decreases it (pull closer).
        // Applies to both modes; W/S keys keep their original mapping (W closer, S farther).
        adjustRange(delta > 0.0 ? SCROLL_STEP : -SCROLL_STEP);
        event.setCanceled(true);
    }

    private static void adjustRange(final double step) {
        if (localHold == null) {
            return;
        }
        final LocalPlayer player = Minecraft.getInstance().player;
        if (player == null) {
            return;
        }
        localHold.desiredRange = HandleHoldController.clampDesiredRange(
                localHold.mode2, localHold.desiredRange + step, player.getBlockReach());
        ModNetwork.sendToServer(new C2SHandleScrollPacket(localHold.pos, localHold.desiredRange));
    }

    private static void sendStop() {
        if (localHold == null) {
            return;
        }
        ModNetwork.sendToServer(new C2SHandleStopPacket());
        localHold = null;
        useCooldownTicks = USE_COOLDOWN_TICKS; // (г) block immediate re-grab after release
        // S3: clear the frozen swing so vanilla does not play out a residual 8-tick ghost punch.
        final LocalPlayer player = Minecraft.getInstance().player;
        if (player != null) {
            unfreezeSwing(player);
        }
    }

    // ---------------------------------------------------------------------------------------------
    // S2C reconciliation (called on the client main thread via DistExecutor)
    // ---------------------------------------------------------------------------------------------

    public static void onHoldersPacket(final S2CHandleHoldersPacket packet) {
        final Minecraft minecraft = Minecraft.getInstance();
        if (minecraft.player == null) {
            return;
        }
        for (final S2CHandleHoldersPacket.Entry entry : packet.entries()) {
            if (entry.entityId() == minecraft.player.getId()) {
                if (entry.active()) {
                    if (localHold == null || !localHold.pos.equals(entry.pos())) {
                        // S2 (round-2): a stale in-flight S2C-active can arrive right after a local
                        // release (useCooldownTicks > 0) — do not resurrect the hold for a tick. The
                        // server confirms the stop with an inactive entry (or the TTL expires), and a
                        // fresh grab is blocked during the cooldown anyway.
                        if (useCooldownTicks > 0) {
                            continue;
                        }
                        localHold = new LocalHold(entry.pos(), entry.mode2(), entry.desiredRange());
                        keepaliveTicker = 0;
                    } else if (localHold.mode2 != entry.mode2()) {
                        // Server normalized the mode (e.g. shift-grab on a STATIC handle -> mode 1):
                        // adopt it, otherwise client steering / server spring would disagree.
                        localHold = new LocalHold(entry.pos(), entry.mode2(), entry.desiredRange());
                    } else {
                        localHold.desiredRange = entry.desiredRange(); // server-clamped value
                    }
                } else if (localHold == null || localHold.pos.equals(entry.pos())) {
                    localHold = null; // server rejected / expired / released the hold
                    useCooldownTicks = USE_COOLDOWN_TICKS;
                    unfreezeSwing(minecraft.player); // S3: no residual ghost swing after a server-side release
                }
                // Round 3: an inactive entry for a DIFFERENT position is the stop-ack of the OLD
                // handle while switching grabs — the client already created the new optimistic hold
                // (onRightClickBlock sends stop(old) before start(new)). Nulling it here orphaned the
                // new hold: its S2C-active was then skipped by the useCooldownTicks guard above, so
                // the server kept pulling (mode 2) with no client pose/steering until the TTL expired.
                // A mismatched inactive entry must not touch the new hold, its cooldown or its pose.
            } else if (entry.active()) {
                REMOTE_HOLDS.put(entry.entityId(), new RemoteHold(entry.pos(), entry.mode2()));
            } else {
                REMOTE_HOLDS.remove(entry.entityId());
                // S3: a remote holder that stopped holding returns to idle (no ghost swing in third person).
                if (minecraft.level != null
                        && minecraft.level.getEntity(entry.entityId()) instanceof LivingEntity living) {
                    unfreezeSwing(living);
                }
            }
        }
    }
}