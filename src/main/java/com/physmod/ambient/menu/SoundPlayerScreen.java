package com.physmod.ambient.menu;

import com.physmod.ambient.client.ClientAmbientCache;
import com.physmod.ambient.content.SoundPlayerBlockEntity;
import com.physmod.ambient.network.AmbientNetwork;
import com.physmod.ambient.network.C2SSkipTrackPacket;
import com.physmod.ambient.network.C2SUpdateConfigPacket;
import com.physmod.ambient.network.C2SWandAreaPacket;
import com.physmod.ambient.network.S2CLibrarySyncPacket.TrackInfo;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.AbstractSliderButton;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.components.ObjectSelectionList;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.network.chat.Component;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.phys.AABB;
import org.jetbrains.annotations.Nullable;
import org.lwjgl.glfw.GLFW;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Sound Player configuration screen (physical client). Left: the library track catalog with
 * per-track selection toggles. Right: volume slider (0..300%), playlist mode, fade mode,
 * server/local sync, vanilla MC music mute, time/weather gates, skip and clear-zones actions.
 *
 * <p>Every edit is committed through a validated C2S packet ({@code UpdateConfig} / {@code SkipTrack}
 * / {@code WandArea}); the server block entity remains authoritative. Rapid edits are coalesced on
 * the client ({@value #CLIENT_PUSH_COOLDOWN_TICKS} ticks) and flushed in {@link #containerTick()} or
 * {@link #onClose()} so quick track clicks + volume drags are never dropped by the server cooldown.
 */
public class SoundPlayerScreen extends AbstractContainerScreen<SoundPlayerMenu> {

    private static final int RIGHT_X = 186;
    private static final int CTRL_H = 16;
    private static final int LIST_TOP = 24;
    private static final int LIST_WIDTH = 170;
    /** Queue delay slider edge unit: seconds (internal config is ticks; 600 s == MAX_TRACK_DELAY_TICKS). */
    private static final int MAX_DELAY_SECONDS = SoundPlayerBlockEntity.MAX_TRACK_DELAY_TICKS / 20;
    private static final int MAX_VOL = SoundPlayerBlockEntity.MAX_VOLUME_PERCENT;
    private static final int MIN_FADE_DIST = SoundPlayerBlockEntity.MIN_FADE_DISTANCE;
    private static final int MAX_FADE_DIST = SoundPlayerBlockEntity.MAX_FADE_DISTANCE;
    /** Minimum ticks between consecutive C2S config pushes (1-tick jitter margin over server EDIT_COOLDOWN_TICKS = 2). */
    private static final int CLIENT_PUSH_COOLDOWN_TICKS = 3;
    /**
     * Grace window (ticks) after an optimistic push before reconciliation snaps the widgets back to
     * the server values — avoids label flicker while the accepted edit's ContainerData / BE update
     * is still in flight (W3). Rejected edits are reverted once it elapses.
     */
    private static final int RECONCILE_GRACE_TICKS = 10;

    private TrackList trackList;
    private VolumeSlider volumeSlider;
    private Button modeButton;
    private Button fadeButton;
    private Button fadeInButton;
    private Button spatialFadeButton;
    private FadeDistanceSlider fadeDistanceSlider;
    private Button syncButton;
    private Button muteMcButton;
    private Button timeButton;
    private Button weatherButton;
    private EditBox anchorTargetBox;
    private Button affectSelfButton;
    private Button pointButton;
    private EditBox pointBox;
    private DelaySlider delayMinSlider;
    private DelaySlider delayMaxSlider;
    private Button delayRandomButton;

    private int curMode;
    private int curFade;
    private int curTime;
    private int curWeather;
    private boolean curMuteVanilla;
    private boolean curServerSync;
    private boolean curFadeIn;
    private boolean curSpatialFade;
    private String curAnchorTarget = "";
    private boolean curAffectAnchorSelf = true;
    /** Queue delay state in TICKS (synced from the menu's ContainerData; sliders convert to/from seconds). */
    private int curDelayMin;
    private int curDelayMax;
    private boolean curDelayRandom;
    private boolean anchorInitialized;
    private boolean syncingAnchorBox;
    /** Point-source state (doubles — read from the synced client BE, NOT the int-only ContainerData). */
    private boolean curHasPoint;
    private double curPointX;
    private double curPointY;
    private double curPointZ;
    private boolean syncingPointBox;
    /** M3 (v0.1.41 audit): height-derived layout metrics shared with renderBg/renderLabels. */
    private int layoutListBottom;
    private int layoutQueueY;
    private int pendingVolume;
    private int pendingFadeDistance;
    private int lastLibraryVersion = -1;
    private int reconcileGrace;
    private int screenTicks;
    private int lastPushTick = -CLIENT_PUSH_COOLDOWN_TICKS;
    private boolean dirtyPush;
    /**
     * S1 (round 3 audit): O(1) selection lookup for row rendering. The menu's selected-track list
     * is only mutated by this screen (toggle / reconcile), so the set is refreshed at exactly those
     * points plus list rebuild — replaces a per-row per-frame {@code List.contains} (O(n²)/frame).
     */
    private final Set<String> selectedCache = new HashSet<>();

    public SoundPlayerScreen(final SoundPlayerMenu menu, final Inventory inventory, final Component title) {
        super(menu, inventory, title);
        this.imageWidth = 340;
        this.imageHeight = 300;
    }

    @Override
    protected void init() {
        // S1 (audit): if the window is resized while a coalesced push is pending, flush it BEFORE
        // refreshing fields from this.menu (otherwise resize would overwrite pending edits with
        // stale ContainerData and then send the old snapshot).
        if (this.dirtyPush) {
            sendConfigNow();
        }
        // Responsive envelope: grow up to 340x300 but never exceed the window (minus an 8px margin).
        // MUST be set before super.init() so leftPos/topPos are computed from the final size.
        this.imageWidth = Math.min(340, this.width - 8);
        this.imageHeight = Math.min(300, this.height - 8);
        super.init();
        this.curMode = this.menu.getMode();
        this.curFade = this.menu.getFadeMode();
        this.curTime = this.menu.getTimeGate();
        this.curWeather = this.menu.getWeatherGate();
        this.curMuteVanilla = this.menu.isMuteVanillaMusic();
        this.curServerSync = this.menu.isServerSync();
        this.curFadeIn = this.menu.isFadeInOnEnter();
        this.curSpatialFade = this.menu.isSpatialFade();
        this.curDelayMin = Mth.clamp(this.menu.getDelayMinTicks(), 0, SoundPlayerBlockEntity.MAX_TRACK_DELAY_TICKS);
        this.curDelayMax = Mth.clamp(this.menu.getDelayMaxTicks(), 0, SoundPlayerBlockEntity.MAX_TRACK_DELAY_TICKS);
        this.curDelayRandom = this.menu.isDelayRandom();
        this.pendingVolume = Math.max(0, Math.min(MAX_VOL, this.menu.getVolume()));
        this.pendingFadeDistance = Mth.clamp(this.menu.getFadeDistance(), MIN_FADE_DIST, MAX_FADE_DIST);
        if (!this.anchorInitialized || this.reconcileGrace == 0) {
            if (this.minecraft != null && this.minecraft.level != null
                    && this.minecraft.level.getBlockEntity(this.menu.getPos()) instanceof SoundPlayerBlockEntity be) {
                this.curAnchorTarget = be.getAnchorTarget();
                this.curAffectAnchorSelf = be.isAffectAnchorSelf();
                this.curHasPoint = be.hasPointSource();
                this.curPointX = be.getPointX();
                this.curPointY = be.getPointY();
                this.curPointZ = be.getPointZ();
            }
            this.anchorInitialized = true;
        }

        final int w = this.imageWidth;
        final int h = this.imageHeight;
        final int x = this.leftPos + RIGHT_X;
        final int y = this.topPos;
        final int rightW = Math.max(60, w - 194);
        final int sideW = Math.max(50, w - 260);
        // M3 (v0.1.41 audit): derive EVERY row from imageHeight so the 12-row right column can never
        // overlap the bottom rows at small window sizes. The (h-48)/14 term additionally reserves room
        // for the third bottom row (point source); control height shrinks with the row step.
        // L-1 (v0.1.43 audit): floor 12 (was 13) so the point row stays inside the panel at the
        // smallest auto-GUI-scale logical height (~232).
        final int rowStep = Mth.clamp(Math.min((h - 78) / 12, (h - 60) / 14), 12, 17);
        final int ctrlH = Math.min(CTRL_H, rowStep);
        final int colBottom = 24 + 12 * rowStep;
        // M-1 (v0.1.42 audit): reserve a header-sized gap so the "Queue" label (queueY-12) lands
        // BELOW the last right-column button instead of painting on top of it.
        final int queueY = colBottom + 14;
        final int anchorY = queueY + rowStep + 2;
        final int pointY = anchorY + rowStep + 2;
        final int listBottom = queueY - 2;
        this.layoutListBottom = listBottom;
        this.layoutQueueY = queueY;

        // Right column: 12 rows at y=24, step rowStep.
        this.volumeSlider = new VolumeSlider(x, y + 24, rightW, ctrlH, this.pendingVolume / (double) MAX_VOL);
        this.addRenderableWidget(this.volumeSlider);

        this.modeButton = Button.builder(modeLabel(this.curMode), b -> cycleMode())
                .bounds(x, y + 24 + rowStep, rightW, ctrlH).build();
        this.fadeButton = Button.builder(fadeLabel(this.curFade), b -> cycleFade())
                .bounds(x, y + 24 + 2 * rowStep, rightW, ctrlH).build();
        this.fadeInButton = Button.builder(fadeInLabel(this.curFadeIn), b -> toggleFadeIn())
                .bounds(x, y + 24 + 3 * rowStep, rightW, ctrlH).build();
        this.spatialFadeButton = Button.builder(spatialFadeLabel(this.curSpatialFade), b -> toggleSpatialFade())
                .bounds(x, y + 24 + 4 * rowStep, rightW, ctrlH).build();
        this.fadeDistanceSlider = new FadeDistanceSlider(x, y + 24 + 5 * rowStep, rightW, ctrlH,
                distanceToSlider(this.pendingFadeDistance));
        updateFadeDistanceSliderActive();
        this.syncButton = Button.builder(syncLabel(this.curServerSync), b -> toggleSync())
                .bounds(x, y + 24 + 6 * rowStep, rightW, ctrlH).build();
        this.muteMcButton = Button.builder(muteMcLabel(this.curMuteVanilla), b -> toggleMuteMc())
                .bounds(x, y + 24 + 7 * rowStep, rightW, ctrlH).build();
        this.timeButton = Button.builder(timeLabel(this.curTime), b -> cycleTime())
                .bounds(x, y + 24 + 8 * rowStep, rightW, ctrlH).build();
        this.weatherButton = Button.builder(weatherLabel(this.curWeather), b -> cycleWeather())
                .bounds(x, y + 24 + 9 * rowStep, rightW, ctrlH).build();
        final Button skipButton = Button.builder(Component.translatable("gui.frontmine.sound_player.skip"),
                b -> AmbientNetwork.sendToServer(new C2SSkipTrackPacket(this.menu.getPos())))
                .bounds(x, y + 24 + 10 * rowStep, rightW, ctrlH).build();
        final Button clearButton = Button.builder(Component.translatable("gui.frontmine.sound_player.clear_zones"),
                b -> AmbientNetwork.sendToServer(new C2SWandAreaPacket(this.menu.getPos(), new AABB(0, 0, 0, 0, 0, 0), true)))
                .bounds(x, y + 24 + 11 * rowStep, rightW, ctrlH).build();

        // Queue row: min-delay slider (0..600s), random toggle, max-delay slider (enabled only when random on).
        this.delayMinSlider = new DelaySlider(this.leftPos + 8, y + queueY, 150, ctrlH, true,
                this.curDelayMin / 20.0 / MAX_DELAY_SECONDS);
        this.delayRandomButton = Button.builder(delayRandomLabel(this.curDelayRandom), b -> toggleDelayRandom())
                .bounds(this.leftPos + 166, y + queueY, 80, ctrlH).build();
        this.delayMaxSlider = new DelaySlider(this.leftPos + 252, y + queueY, sideW, ctrlH, false,
                this.curDelayMax / 20.0 / MAX_DELAY_SECONDS);
        updateMaxDelayActive();

        // Anchor row.
        this.anchorTargetBox = new EditBox(this.font, this.leftPos + 8, y + anchorY,
                Math.min(236, Math.max(60, w - 16)), ctrlH,
                Component.translatable("gui.frontmine.ambient.anchor_target.hint"));
        this.anchorTargetBox.setMaxLength(SoundPlayerBlockEntity.MAX_ANCHOR_TARGET_LENGTH);
        this.anchorTargetBox.setHint(Component.translatable("gui.frontmine.ambient.anchor_target.hint"));
        this.anchorTargetBox.setValue(this.curAnchorTarget);
        this.anchorTargetBox.setResponder(this::onAnchorTargetChanged);

        this.affectSelfButton = Button.builder(affectSelfLabel(this.curAffectAnchorSelf), b -> toggleAffectSelf())
                .bounds(this.leftPos + 252, y + anchorY, sideW, ctrlH)
                .tooltip(Tooltip.create(Component.translatable("gui.frontmine.ambient.affect_self.tooltip")))
                .build();

        // Point-source row: "x y z" box + ON/OFF toggle. Doubles live in the client BE (not ContainerData).
        this.pointBox = new EditBox(this.font, this.leftPos + 8, y + pointY,
                Math.min(236, Math.max(60, w - 16)), ctrlH,
                Component.translatable("gui.frontmine.sound_player.point.hint"));
        this.pointBox.setMaxLength(64);
        this.pointBox.setHint(Component.translatable("gui.frontmine.sound_player.point.hint"));
        this.pointBox.setValue(formatPoint(this.curPointX, this.curPointY, this.curPointZ));
        this.pointBox.setResponder(this::onPointChanged);

        this.pointButton = Button.builder(pointLabel(this.curHasPoint), b -> togglePoint())
                .bounds(this.leftPos + 252, y + pointY, sideW, ctrlH)
                .tooltip(Tooltip.create(Component.translatable("gui.frontmine.sound_player.point.tooltip")))
                .build();

        this.addRenderableWidget(this.modeButton);
        this.addRenderableWidget(this.fadeButton);
        this.addRenderableWidget(this.fadeInButton);
        this.addRenderableWidget(this.spatialFadeButton);
        this.addRenderableWidget(this.fadeDistanceSlider);
        this.addRenderableWidget(this.syncButton);
        this.addRenderableWidget(this.muteMcButton);
        this.addRenderableWidget(this.timeButton);
        this.addRenderableWidget(this.weatherButton);
        this.addRenderableWidget(skipButton);
        this.addRenderableWidget(clearButton);
        this.addRenderableWidget(this.delayMinSlider);
        this.addRenderableWidget(this.delayRandomButton);
        this.addRenderableWidget(this.delayMaxSlider);
        this.addRenderableWidget(this.anchorTargetBox);
        this.addRenderableWidget(this.affectSelfButton);
        this.addRenderableWidget(this.pointBox);
        this.addRenderableWidget(this.pointButton);

        this.trackList = new TrackList(this.minecraft, LIST_WIDTH, listBottom - LIST_TOP,
                this.topPos + LIST_TOP, this.topPos + listBottom, 18);
        this.trackList.setLeftPos(this.leftPos + 8);
        this.addRenderableWidget(this.trackList);
        rebuildTrackList();
        this.lastLibraryVersion = ClientAmbientCache.getVersion();
    }

    /**
     * B6 (round 3): vanilla 1.20.1 {@link AbstractContainerScreen#mouseDragged} handles ONLY slot
     * dragging (verified bytecode: it never delegates to {@code Screen.mouseDragged}'s focused-widget
     * path), so the volume slider received clicks but no drags. Delegate button-0 drags to the
     * focused widget first ({@code AbstractSliderButton.onDrag -> setValueFromMouse}); fall back to
     * the container's slot logic otherwise.
     */
    @Override
    public boolean mouseDragged(final double mouseX, final double mouseY, final int button,
                                final double dragX, final double dragY) {
        if (button == 0 && this.isDragging() && this.getFocused() != null
                && this.getFocused().mouseDragged(mouseX, mouseY, button, dragX, dragY)) {
            return true;
        }
        return super.mouseDragged(mouseX, mouseY, button, dragX, dragY);
    }

    /**
     * Round 10 fix: vanilla {@code ContainerEventHandler.mouseReleased} only dispatches to
     * {@code getChildAt(mouseX, mouseY)}, so releasing button 0 even 1px outside the slider never
     * called {@code VolumeSlider.onRelease}, leaving {@code editing=true} forever and never sending
     * the updated volume to the server. Always complete an active slider drag regardless of cursor pos.
     */
    @Override
    public boolean mouseReleased(final double mouseX, final double mouseY, final int button) {
        if (button == 0) {
            if (this.volumeSlider != null && this.volumeSlider.isEditing()) {
                this.volumeSlider.onRelease(mouseX, mouseY);
                this.setDragging(false);
                return true;
            }
            if (this.fadeDistanceSlider != null && this.fadeDistanceSlider.isEditing()) {
                this.fadeDistanceSlider.onRelease(mouseX, mouseY);
                this.setDragging(false);
                return true;
            }
            if (this.delayMinSlider != null && this.delayMinSlider.isEditing()) {
                this.delayMinSlider.onRelease(mouseX, mouseY);
                this.setDragging(false);
                return true;
            }
            if (this.delayMaxSlider != null && this.delayMaxSlider.isEditing()) {
                this.delayMaxSlider.onRelease(mouseX, mouseY);
                this.setDragging(false);
                return true;
            }
        }
        return super.mouseReleased(mouseX, mouseY, button);
    }

    @Override
    public boolean mouseClicked(final double mouseX, final double mouseY, final int button) {
        if (this.anchorTargetBox != null && this.anchorTargetBox.isFocused()
                && !this.anchorTargetBox.isMouseOver(mouseX, mouseY)) {
            this.anchorTargetBox.setFocused(false);
        }
        if (this.pointBox != null && this.pointBox.isFocused()
                && !this.pointBox.isMouseOver(mouseX, mouseY)) {
            this.pointBox.setFocused(false);
        }
        return super.mouseClicked(mouseX, mouseY, button);
    }

    @Override
    public boolean keyPressed(final int keyCode, final int scanCode, final int modifiers) {
        if (this.anchorTargetBox != null && this.anchorTargetBox.isFocused()) {
            if (keyCode == GLFW.GLFW_KEY_ESCAPE) {
                return super.keyPressed(keyCode, scanCode, modifiers);
            }
            if (keyCode == GLFW.GLFW_KEY_ENTER || keyCode == GLFW.GLFW_KEY_KP_ENTER) {
                this.anchorTargetBox.setFocused(false);
                if (this.dirtyPush) {
                    sendConfigNow();
                }
                return true;
            }
            if (this.anchorTargetBox.keyPressed(keyCode, scanCode, modifiers)
                    || this.anchorTargetBox.canConsumeInput()) {
                return true;
            }
        }
        if (this.pointBox != null && this.pointBox.isFocused()) {
            if (keyCode == GLFW.GLFW_KEY_ESCAPE) {
                return super.keyPressed(keyCode, scanCode, modifiers);
            }
            if (keyCode == GLFW.GLFW_KEY_ENTER || keyCode == GLFW.GLFW_KEY_KP_ENTER) {
                this.pointBox.setFocused(false);
                if (this.dirtyPush) {
                    sendConfigNow();
                }
                return true;
            }
            if (this.pointBox.keyPressed(keyCode, scanCode, modifiers)
                    || this.pointBox.canConsumeInput()) {
                return true;
            }
        }
        return super.keyPressed(keyCode, scanCode, modifiers);
    }

    @Override
    public void onClose() {
        boolean flush = this.dirtyPush;
        if (this.volumeSlider != null && this.volumeSlider.isEditing()) {
            this.volumeSlider.finishEditing();
            flush = true;
        }
        if (this.fadeDistanceSlider != null && this.fadeDistanceSlider.isEditing()) {
            this.fadeDistanceSlider.finishEditing();
            flush = true;
        }
        if (this.delayMinSlider != null && this.delayMinSlider.isEditing()) {
            this.delayMinSlider.finishEditing();
            flush = true;
        }
        if (this.delayMaxSlider != null && this.delayMaxSlider.isEditing()) {
            this.delayMaxSlider.finishEditing();
            flush = true;
        }
        if (this.anchorTargetBox != null) {
            final String sanitized = SoundPlayerBlockEntity.sanitizeAnchorTarget(this.anchorTargetBox.getValue());
            if (!sanitized.equals(this.curAnchorTarget)) {
                this.curAnchorTarget = sanitized;
                flush = true;
            }
        }
        if (this.pointBox != null) {
            final double[] p = parsePoint(this.pointBox.getValue());
            if (p != null) {
                if (p[0] != this.curPointX || p[1] != this.curPointY || p[2] != this.curPointZ) {
                    this.curPointX = p[0];
                    this.curPointY = p[1];
                    this.curPointZ = p[2];
                    flush = true;
                }
            } else {
                // Invalid text: revert the display to the last valid point — never push garbage.
                this.syncingPointBox = true;
                try {
                    this.pointBox.setValue(formatPoint(this.curPointX, this.curPointY, this.curPointZ));
                } finally {
                    this.syncingPointBox = false;
                }
            }
        }
        if (flush) {
            sendConfigNow();
        }
        super.onClose();
    }

    private boolean isAnySliderEditing() {
        return (this.volumeSlider != null && this.volumeSlider.isEditing())
                || (this.fadeDistanceSlider != null && this.fadeDistanceSlider.isEditing())
                || (this.delayMinSlider != null && this.delayMinSlider.isEditing())
                || (this.delayMaxSlider != null && this.delayMaxSlider.isEditing());
    }

    private void updateFadeDistanceSliderActive() {
        if (this.fadeDistanceSlider != null) {
            this.fadeDistanceSlider.active = this.curSpatialFade || !this.curAnchorTarget.isEmpty();
        }
    }

    /** The max-delay slider only matters when the gap is randomized; otherwise the fixed min is used. */
    private void updateMaxDelayActive() {
        if (this.delayMaxSlider != null) {
            this.delayMaxSlider.active = this.curDelayRandom;
        }
    }

    @Override
    protected void containerTick() {
        this.screenTicks++;
        if (this.anchorTargetBox != null) {
            this.anchorTargetBox.tick();
        }
        if (this.pointBox != null) {
            this.pointBox.tick();
        }
        if (ClientAmbientCache.getVersion() != this.lastLibraryVersion) {
            this.lastLibraryVersion = ClientAmbientCache.getVersion();
            rebuildTrackList();
        }
        if (this.dirtyPush && this.screenTicks - this.lastPushTick >= CLIENT_PUSH_COOLDOWN_TICKS) {
            sendConfigNow();
        }
        if (this.dirtyPush || isAnySliderEditing()) {
            return;
        }
        if (this.reconcileGrace > 0) {
            this.reconcileGrace--;
            return;
        }
        reconcileWithServer();
    }

    /**
     * Server-authoritative reconciliation (audit W3): the cached fields are only an optimistic
     * prediction of the C2S edit. Cooldown-rejected edits never reach the BE, so the menu's
     * {@code ContainerData} (synced from the server BE) is the truth — snap labels and the slider
     * back to it whenever they diverge, instead of leaving stale optimistic state on screen.
     */
    private void reconcileWithServer() {
        final int mode = this.menu.getMode();
        if (mode != this.curMode) {
            this.curMode = mode;
            this.modeButton.setMessage(modeLabel(mode));
        }
        final int fade = this.menu.getFadeMode();
        if (fade != this.curFade) {
            this.curFade = fade;
            this.fadeButton.setMessage(fadeLabel(fade));
        }
        final boolean fadeIn = this.menu.isFadeInOnEnter();
        if (fadeIn != this.curFadeIn) {
            this.curFadeIn = fadeIn;
            this.fadeInButton.setMessage(fadeInLabel(fadeIn));
        }
        final boolean spatialFade = this.menu.isSpatialFade();
        if (spatialFade != this.curSpatialFade) {
            this.curSpatialFade = spatialFade;
            this.spatialFadeButton.setMessage(spatialFadeLabel(spatialFade));
            updateFadeDistanceSliderActive();
        }
        final int fadeDist = Mth.clamp(this.menu.getFadeDistance(), MIN_FADE_DIST, MAX_FADE_DIST);
        if (fadeDist != this.pendingFadeDistance && !this.fadeDistanceSlider.isEditing()) {
            this.pendingFadeDistance = fadeDist;
            this.fadeDistanceSlider.setFromServer(fadeDist);
        }
        final boolean serverSync = this.menu.isServerSync();
        if (serverSync != this.curServerSync) {
            this.curServerSync = serverSync;
            this.syncButton.setMessage(syncLabel(serverSync));
        }
        final boolean muteVanilla = this.menu.isMuteVanillaMusic();
        if (muteVanilla != this.curMuteVanilla) {
            this.curMuteVanilla = muteVanilla;
            this.muteMcButton.setMessage(muteMcLabel(muteVanilla));
        }
        final int time = this.menu.getTimeGate();
        if (time != this.curTime) {
            this.curTime = time;
            this.timeButton.setMessage(timeLabel(time));
        }
        final int weather = this.menu.getWeatherGate();
        if (weather != this.curWeather) {
            this.curWeather = weather;
            this.weatherButton.setMessage(weatherLabel(weather));
        }
        final int volume = this.menu.getVolume();
        if (volume != this.pendingVolume && !this.volumeSlider.isEditing()) {
            this.pendingVolume = volume;
            this.volumeSlider.setFromServer(volume);
        }
        final int delayMin = Mth.clamp(this.menu.getDelayMinTicks(), 0, SoundPlayerBlockEntity.MAX_TRACK_DELAY_TICKS);
        if (delayMin != this.curDelayMin && !this.delayMinSlider.isEditing()) {
            this.curDelayMin = delayMin;
            this.delayMinSlider.setFromServer(delayMin);
        }
        final int delayMax = Mth.clamp(this.menu.getDelayMaxTicks(), 0, SoundPlayerBlockEntity.MAX_TRACK_DELAY_TICKS);
        if (delayMax != this.curDelayMax && !this.delayMaxSlider.isEditing()) {
            this.curDelayMax = delayMax;
            this.delayMaxSlider.setFromServer(delayMax);
        }
        final boolean delayRandom = this.menu.isDelayRandom();
        if (delayRandom != this.curDelayRandom) {
            this.curDelayRandom = delayRandom;
            this.delayRandomButton.setMessage(delayRandomLabel(delayRandom));
            updateMaxDelayActive();
        }
        // Track selection + anchor config have no ContainerData; the client BE (re-synced via
        // getUpdateTag on every accepted edit) is authoritative. Revert optimistic edits the server dropped.
        if (this.minecraft != null && this.minecraft.level != null
                && this.minecraft.level.getBlockEntity(this.menu.getPos()) instanceof SoundPlayerBlockEntity be) {
            final List<String> serverTracks = be.getTracks();
            final List<String> selected = this.menu.getSelectedTracks();
            if (!selected.equals(serverTracks)) {
                selected.clear();
                selected.addAll(serverTracks);
                refreshSelectedCache();
                // Rows render the selection live (B9) — no button refresh needed.
            }
            final boolean serverAffectSelf = be.isAffectAnchorSelf();
            if (serverAffectSelf != this.curAffectAnchorSelf) {
                this.curAffectAnchorSelf = serverAffectSelf;
                this.affectSelfButton.setMessage(affectSelfLabel(serverAffectSelf));
            }
            if (this.anchorTargetBox != null && !this.anchorTargetBox.isFocused()) {
                final String serverAnchor = be.getAnchorTarget();
                if (!serverAnchor.equals(this.curAnchorTarget)
                        || !serverAnchor.equals(this.anchorTargetBox.getValue())) {
                    this.curAnchorTarget = serverAnchor;
                    this.syncingAnchorBox = true;
                    try {
                        this.anchorTargetBox.setValue(serverAnchor);
                    } finally {
                        this.syncingAnchorBox = false;
                    }
                    updateFadeDistanceSliderActive();
                }
            }
            // Point source: doubles come from the client BE (like anchorTarget), never ContainerData.
            final boolean serverHasPoint = be.hasPointSource();
            if (serverHasPoint != this.curHasPoint) {
                this.curHasPoint = serverHasPoint;
                this.pointButton.setMessage(pointLabel(serverHasPoint));
            }
            if (this.pointBox != null && !this.pointBox.isFocused()) {
                final double sx = be.getPointX();
                final double sy = be.getPointY();
                final double sz = be.getPointZ();
                if (sx != this.curPointX || sy != this.curPointY || sz != this.curPointZ
                        || !formatPoint(sx, sy, sz).equals(this.pointBox.getValue())) {
                    this.curPointX = sx;
                    this.curPointY = sy;
                    this.curPointZ = sz;
                    this.syncingPointBox = true;
                    try {
                        this.pointBox.setValue(formatPoint(sx, sy, sz));
                    } finally {
                        this.syncingPointBox = false;
                    }
                }
            }
        }
    }

    private void rebuildTrackList() {
        this.trackList.rebuild(ClientAmbientCache.getLibrary());
        refreshSelectedCache();
    }

    /** S1: mirror the menu's selected tracks into the render-time lookup set. */
    private void refreshSelectedCache() {
        this.selectedCache.clear();
        this.selectedCache.addAll(this.menu.getSelectedTracks());
    }

    // ------------------------------------------------------------------
    // Config commits (debounced / coalesced)
    // ------------------------------------------------------------------

    private void pushConfig() {
        if (this.screenTicks - this.lastPushTick < CLIENT_PUSH_COOLDOWN_TICKS) {
            this.dirtyPush = true;
            this.reconcileGrace = RECONCILE_GRACE_TICKS;
            return;
        }
        sendConfigNow();
    }

    private void sendConfigNow() {
        this.dirtyPush = false;
        this.lastPushTick = this.screenTicks;
        this.reconcileGrace = RECONCILE_GRACE_TICKS;
        AmbientNetwork.sendToServer(new C2SUpdateConfigPacket(this.menu.getPos(),
                this.curMode, this.pendingVolume, this.curFade, this.curTime, this.curWeather,
                this.curMuteVanilla, this.curServerSync, this.curFadeIn,
                this.curSpatialFade, this.pendingFadeDistance,
                this.curAnchorTarget, this.curAffectAnchorSelf,
                this.curDelayMin, this.curDelayMax, this.curDelayRandom,
                this.curHasPoint, this.curPointX, this.curPointY, this.curPointZ,
                new ArrayList<>(this.menu.getSelectedTracks())));
    }

    private void onAnchorTargetChanged(final String raw) {
        if (this.syncingAnchorBox) {
            return;
        }
        final String sanitized = SoundPlayerBlockEntity.sanitizeAnchorTarget(raw);
        if (!sanitized.equals(this.curAnchorTarget)) {
            this.curAnchorTarget = sanitized;
            updateFadeDistanceSliderActive();
            pushConfig();
        }
    }

    private void toggleAffectSelf() {
        this.curAffectAnchorSelf = !this.curAffectAnchorSelf;
        this.affectSelfButton.setMessage(affectSelfLabel(this.curAffectAnchorSelf));
        pushConfig();
    }

    private void togglePoint() {
        this.curHasPoint = !this.curHasPoint;
        this.pointButton.setMessage(pointLabel(this.curHasPoint));
        pushConfig();
    }

    /** Point box responder: commit only fully-parseable finite triples; partial typing never pushes. */
    private void onPointChanged(final String raw) {
        if (this.syncingPointBox) {
            return;
        }
        final double[] p = parsePoint(raw);
        if (p != null && (p[0] != this.curPointX || p[1] != this.curPointY || p[2] != this.curPointZ)) {
            this.curPointX = p[0];
            this.curPointY = p[1];
            this.curPointZ = p[2];
            pushConfig();
        }
    }

    /** Parses "x y z" (whitespace/comma separated) into 3 finite doubles, or null when incomplete/invalid. */
    @Nullable
    private static double[] parsePoint(final String raw) {
        if (raw == null) {
            return null;
        }
        final String trimmed = raw.trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        final String[] parts = trimmed.split("[\\s,]+");
        if (parts.length != 3) {
            return null;
        }
        final double[] out = new double[3];
        for (int i = 0; i < 3; i++) {
            try {
                out[i] = Double.parseDouble(parts[i]);
            } catch (final NumberFormatException e) {
                return null;
            }
            if (!Double.isFinite(out[i])) {
                return null;
            }
        }
        return out;
    }

    private static String formatPoint(final double x, final double y, final double z) {
        return formatCoord(x) + " " + formatCoord(y) + " " + formatCoord(z);
    }

    /** 3-decimal display with trailing zeros stripped (wand hit precision is ~1/16 block). */
    private static String formatCoord(final double v) {
        String s = String.format(Locale.ROOT, "%.3f", v);
        if (s.indexOf('.') >= 0) {
            s = s.replaceAll("0+$", "").replaceAll("\\.$", "");
        }
        return s;
    }

    private void toggleDelayRandom() {
        this.curDelayRandom = !this.curDelayRandom;
        this.delayRandomButton.setMessage(delayRandomLabel(this.curDelayRandom));
        updateMaxDelayActive();
        pushConfig();
    }

    private void cycleMode() {
        this.curMode = (this.curMode + 1) % 3;
        this.modeButton.setMessage(modeLabel(this.curMode));
        pushConfig();
    }

    private void cycleFade() {
        this.curFade = this.curFade == 0 ? 1 : 0;
        this.fadeButton.setMessage(fadeLabel(this.curFade));
        pushConfig();
    }

    private void toggleFadeIn() {
        this.curFadeIn = !this.curFadeIn;
        this.fadeInButton.setMessage(fadeInLabel(this.curFadeIn));
        pushConfig();
    }

    private void toggleSpatialFade() {
        this.curSpatialFade = !this.curSpatialFade;
        this.spatialFadeButton.setMessage(spatialFadeLabel(this.curSpatialFade));
        updateFadeDistanceSliderActive();
        pushConfig();
    }

    private void toggleSync() {
        this.curServerSync = !this.curServerSync;
        this.syncButton.setMessage(syncLabel(this.curServerSync));
        pushConfig();
    }

    private void toggleMuteMc() {
        this.curMuteVanilla = !this.curMuteVanilla;
        this.muteMcButton.setMessage(muteMcLabel(this.curMuteVanilla));
        pushConfig();
    }

    private void cycleTime() {
        this.curTime = (this.curTime + 1) % 3;
        this.timeButton.setMessage(timeLabel(this.curTime));
        pushConfig();
    }

    private void cycleWeather() {
        this.curWeather = (this.curWeather + 1) % 4;
        this.weatherButton.setMessage(weatherLabel(this.curWeather));
        pushConfig();
    }

    private void toggleTrack(final String id) {
        final List<String> selected = this.menu.getSelectedTracks();
        if (!selected.remove(id)) {
            selected.add(id);
        }
        refreshSelectedCache();
        pushConfig();
    }

    // ------------------------------------------------------------------
    // Labels
    // ------------------------------------------------------------------

    private static Component modeLabel(final int mode) {
        final String key = switch (mode) {
            case 1 -> "shuffle";
            case 2 -> "once";
            default -> "loop";
        };
        return Component.translatable("gui.frontmine.sound_player.mode." + key);
    }

    private static Component fadeLabel(final int fade) {
        return Component.translatable(fade == 0
                ? "gui.frontmine.sound_player.fade.uniform" : "gui.frontmine.sound_player.fade.distance");
    }

    private static Component fadeInLabel(final boolean fadeIn) {
        return Component.translatable(fadeIn
                ? "gui.frontmine.sound_player.fade_in.on" : "gui.frontmine.sound_player.fade_in.off");
    }

    private static Component spatialFadeLabel(final boolean spatialFade) {
        return Component.translatable(spatialFade
                ? "gui.frontmine.sound_player.spatial_fade.on" : "gui.frontmine.sound_player.spatial_fade.off");
    }

    private static Component affectSelfLabel(final boolean affectSelf) {
        return Component.translatable(affectSelf
                ? "gui.frontmine.ambient.affect_self.on" : "gui.frontmine.ambient.affect_self.off");
    }

    private static Component pointLabel(final boolean hasPoint) {
        return Component.translatable(hasPoint
                ? "gui.frontmine.sound_player.point.on" : "gui.frontmine.sound_player.point.off");
    }

    private static Component delayRandomLabel(final boolean random) {
        return Component.translatable(random
                ? "gui.frontmine.sound_player.delay_random.on" : "gui.frontmine.sound_player.delay_random.off");
    }

    private static Component syncLabel(final boolean serverSync) {
        return Component.translatable(serverSync
                ? "gui.frontmine.sound_player.sync.server" : "gui.frontmine.sound_player.sync.local");
    }

    private static Component muteMcLabel(final boolean muteVanilla) {
        return Component.translatable(muteVanilla
                ? "gui.frontmine.sound_player.mute_mc.off" : "gui.frontmine.sound_player.mute_mc.on");
    }

    private static Component timeLabel(final int time) {
        final String key = switch (time) {
            case 1 -> "day";
            case 2 -> "night";
            default -> "any";
        };
        return Component.translatable("gui.frontmine.sound_player.time." + key);
    }

    private static Component weatherLabel(final int weather) {
        final String key = switch (weather) {
            case 1 -> "clear";
            case 2 -> "rain";
            case 3 -> "thunder";
            default -> "any";
        };
        return Component.translatable("gui.frontmine.sound_player.weather." + key);
    }

    // ------------------------------------------------------------------
    // Rendering
    // ------------------------------------------------------------------

    @Override
    protected void renderBg(final GuiGraphics graphics, final float partialTick, final int mouseX, final int mouseY) {
        final int x = this.leftPos;
        final int y = this.topPos;
        graphics.fill(x, y, x + this.imageWidth, y + this.imageHeight, 0xF0202020);
        graphics.fill(x, y, x + this.imageWidth, y + 1, 0xFF6A6A6A);
        graphics.fill(x, y + this.imageHeight - 1, x + this.imageWidth, y + this.imageHeight, 0xFF6A6A6A);
        graphics.fill(x, y, x + 1, y + this.imageHeight, 0xFF6A6A6A);
        graphics.fill(x + this.imageWidth - 1, y, x + this.imageWidth, y + this.imageHeight, 0xFF6A6A6A);
        final int listBottom = this.layoutListBottom;
        graphics.fill(x + 8, y + LIST_TOP, x + 8 + LIST_WIDTH, y + listBottom, 0xFF181818);
        graphics.fill(x + 8, y + listBottom, x + this.imageWidth - 8, y + listBottom + 1, 0xFF3A3A3A);
    }

    @Override
    protected void renderLabels(final GuiGraphics graphics, final int mouseX, final int mouseY) {
        graphics.drawString(this.font, this.title, 8, 6, 0xFFFFFF, false);
        graphics.drawString(this.font, Component.translatable("gui.frontmine.sound_player.tracks"), 8, 14, 0xA0A0A0, false);
        graphics.drawString(this.font, Component.translatable("gui.frontmine.sound_player.settings"), RIGHT_X, 14, 0xA0A0A0, false);
        graphics.drawString(this.font, Component.translatable("gui.frontmine.sound_player.queue"),
                RIGHT_X, this.layoutQueueY - 12, 0xA0A0A0, false);
    }

    @Override
    public void render(final GuiGraphics graphics, final int mouseX, final int mouseY, final float partialTick) {
        this.renderBackground(graphics);
        super.render(graphics, mouseX, mouseY, partialTick);
        this.renderTooltip(graphics, mouseX, mouseY);
    }

    // ------------------------------------------------------------------
    // Volume slider (0% .. 300%)
    // ------------------------------------------------------------------

    private final class VolumeSlider extends AbstractSliderButton {
        /** True between press and release: reconciliation must not fight an active drag (W3). */
        private boolean editing;

        VolumeSlider(final int x, final int y, final int width, final int height, final double value) {
            super(x, y, width, height, Component.empty(), value);
            updateMessage();
        }

        boolean isEditing() {
            return this.editing;
        }

        void finishEditing() {
            this.editing = false;
        }

        /** Server reconciliation (W3): 1.20.1 AbstractSliderButton has no public setValue. */
        void setFromServer(final int percent) {
            this.value = Math.max(0, Math.min(MAX_VOL, percent)) / (double) MAX_VOL;
            updateMessage();
        }

        @Override
        public void onClick(final double mouseX, final double mouseY) {
            this.editing = true;
            super.onClick(mouseX, mouseY);
        }

        @Override
        protected void updateMessage() {
            setMessage(Component.translatable("gui.frontmine.sound_player.volume",
                    (int) Math.round(this.value * MAX_VOL)));
        }

        @Override
        protected void applyValue() {
            SoundPlayerScreen.this.pendingVolume = (int) Math.round(this.value * MAX_VOL);
            if (!this.editing) {
                pushConfig();
            }
        }

        @Override
        public void onRelease(final double mouseX, final double mouseY) {
            if (this.editing) {
                this.editing = false;
                pushConfig();
            }
        }
    }

    // ------------------------------------------------------------------
    // Spatial fade distance slider (1 .. 256 blocks)
    // ------------------------------------------------------------------

    private static double distanceToSlider(final int blocks) {
        final int clamped = Mth.clamp(blocks, MIN_FADE_DIST, MAX_FADE_DIST);
        return (clamped - MIN_FADE_DIST) / (double) (MAX_FADE_DIST - MIN_FADE_DIST);
    }

    private static int sliderToDistance(final double value) {
        return Mth.clamp(MIN_FADE_DIST + (int) Math.round(value * (MAX_FADE_DIST - MIN_FADE_DIST)),
                MIN_FADE_DIST, MAX_FADE_DIST);
    }

    private final class FadeDistanceSlider extends AbstractSliderButton {
        private boolean editing;

        FadeDistanceSlider(final int x, final int y, final int width, final int height, final double value) {
            super(x, y, width, height, Component.empty(), value);
            updateMessage();
        }

        boolean isEditing() {
            return this.editing;
        }

        void finishEditing() {
            this.editing = false;
        }

        void setFromServer(final int blocks) {
            this.value = distanceToSlider(blocks);
            updateMessage();
        }

        @Override
        public void onClick(final double mouseX, final double mouseY) {
            this.editing = true;
            super.onClick(mouseX, mouseY);
        }

        @Override
        protected void updateMessage() {
            setMessage(Component.translatable("gui.frontmine.sound_player.fade_distance",
                    sliderToDistance(this.value)));
        }

        @Override
        protected void applyValue() {
            SoundPlayerScreen.this.pendingFadeDistance = sliderToDistance(this.value);
            if (!this.editing) {
                pushConfig();
            }
        }

        @Override
        public void onRelease(final double mouseX, final double mouseY) {
            if (this.editing) {
                this.editing = false;
                pushConfig();
            }
        }
    }

    // ------------------------------------------------------------------
    // Queue delay sliders (0 .. 600 seconds; internal config is ticks)
    // ------------------------------------------------------------------

    /**
     * One slider for either the min ({@code min == true}) or max inter-track delay. Values are shown in
     * seconds and stored as ticks ({@code seconds * 20}). Dragging the min above the max bumps the max up
     * (mirrors the server's {@code max >= min} normalization) so the optimistic snapshot stays consistent.
     */
    private final class DelaySlider extends AbstractSliderButton {
        private final boolean min;
        private boolean editing;

        DelaySlider(final int x, final int y, final int width, final int height,
                    final boolean min, final double value) {
            super(x, y, width, height, Component.empty(), Mth.clamp(value, 0.0, 1.0));
            this.min = min;
            updateMessage();
        }

        boolean isEditing() {
            return this.editing;
        }

        void finishEditing() {
            this.editing = false;
        }

        void setFromServer(final int ticks) {
            final int seconds = Mth.clamp(ticks / 20, 0, MAX_DELAY_SECONDS);
            this.value = seconds / (double) MAX_DELAY_SECONDS;
            updateMessage();
        }

        @Override
        public void onClick(final double mouseX, final double mouseY) {
            this.editing = true;
            super.onClick(mouseX, mouseY);
        }

        @Override
        protected void updateMessage() {
            final int seconds = (int) Math.round(this.value * MAX_DELAY_SECONDS);
            setMessage(Component.translatable(this.min
                    ? "gui.frontmine.sound_player.delay" : "gui.frontmine.sound_player.delay_max", seconds));
        }

        @Override
        protected void applyValue() {
            final int ticks = (int) Math.round(this.value * MAX_DELAY_SECONDS) * 20;
            if (this.min) {
                SoundPlayerScreen.this.curDelayMin = ticks;
                if (ticks > SoundPlayerScreen.this.curDelayMax) {
                    SoundPlayerScreen.this.curDelayMax = ticks;
                    if (SoundPlayerScreen.this.delayMaxSlider != null) {
                        SoundPlayerScreen.this.delayMaxSlider.setFromServer(ticks);
                    }
                }
            } else {
                final int minTicks = SoundPlayerScreen.this.curDelayMin;
                SoundPlayerScreen.this.curDelayMax = Math.max(ticks, minTicks);
                if (ticks < minTicks) {
                    // M1 (v0.1.41 audit): the state was normalized to min — snap the widget value and
                    // label too, so the display never keeps showing a rejected raw drag position.
                    this.value = Mth.clamp(minTicks / 20, 0, MAX_DELAY_SECONDS) / (double) MAX_DELAY_SECONDS;
                    updateMessage();
                }
            }
            if (!this.editing) {
                pushConfig();
            }
        }

        @Override
        public void onRelease(final double mouseX, final double mouseY) {
            if (this.editing) {
                this.editing = false;
                pushConfig();
            }
        }
    }

    // ------------------------------------------------------------------
    // Track list
    // ------------------------------------------------------------------

    /** Shared list element type so interactive rows and placeholders can coexist. */
    private abstract class BaseEntry extends ObjectSelectionList.Entry<BaseEntry> {
    }

    private final class TrackList extends ObjectSelectionList<BaseEntry> {
        TrackList(final Minecraft minecraft, final int width, final int height, final int top, final int bottom, final int itemHeight) {
            super(minecraft, width, height, top, bottom, itemHeight);
            setRenderBackground(false);
            setRenderTopAndBottom(false);
        }

        void rebuild(final List<TrackInfo> library) {
            clearEntries();
            if (library.isEmpty()) {
                addEntry(new MessageEntry(Component.translatable("gui.frontmine.sound_player.no_tracks")));
            } else {
                for (final TrackInfo track : library) {
                    addEntry(new TrackEntry(track));
                }
            }
        }

        @Override
        public int getRowWidth() {
            return this.width - 8;
        }

        @Override
        protected int getScrollbarPosition() {
            return this.x1 - 6;
        }
    }

    private final class TrackEntry extends BaseEntry {
        private final String id;

        TrackEntry(final TrackInfo track) {
            this.id = track.id();
        }

        /**
         * B9 (round 3): original SoundScrollBar-style row — selected tracks render GREEN
         * (0xFF55FF55 text on a light fill) instead of a vanilla Button with a "[x]" prefix.
         * Selection is read from {@link SoundPlayerScreen#selectedCache} every frame (S1: O(1) lookup, refreshed on
         * toggle/reconcile/rebuild), so optimistic toggles and server reconciliation need no
         * explicit button refresh.
         */
        @Override
        public void render(final GuiGraphics graphics, final int index, final int top, final int left,
                           final int width, final int height, final int mouseX, final int mouseY,
                           final boolean hovered, final float partialTick) {
            final boolean selected = SoundPlayerScreen.this.selectedCache.contains(this.id);
            final int fill = selected ? 0x44FFFFFF : (hovered ? 0x33FFFFFF : 0x22000000);
            graphics.fill(left, top, left + width - 4, top + height - 2, fill);
            graphics.drawString(SoundPlayerScreen.this.font, this.id, left + 4, top + 4,
                    selected ? 0xFF55FF55 : 0xFFFFFFFF, false);
        }

        @Override
        public boolean mouseClicked(final double mouseX, final double mouseY, final int button) {
            if (button == 0) {
                toggleTrack(this.id);
                return true;
            }
            return false;
        }

        @Override
        public Component getNarration() {
            return Component.literal(this.id);
        }
    }

    /** Non-interactive placeholder row (e.g. empty library). */
    private final class MessageEntry extends BaseEntry {
        private final Component message;

        MessageEntry(final Component message) {
            this.message = message;
        }

        @Override
        public void render(final GuiGraphics graphics, final int index, final int top, final int left,
                           final int width, final int height, final int mouseX, final int mouseY,
                           final boolean hovered, final float partialTick) {
            graphics.drawString(Minecraft.getInstance().font, this.message, left + 4, top + 4, 0x808080, false);
        }

        @Override
        public Component getNarration() {
            return this.message;
        }
    }
}
