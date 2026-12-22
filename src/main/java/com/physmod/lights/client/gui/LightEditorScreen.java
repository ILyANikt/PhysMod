package com.physmod.lights.client.gui;

import com.mojang.blaze3d.platform.InputConstants;
import com.physmod.client.gizmo.ClientGizmoHook;
import com.physmod.client.gizmo.GizmoMovementFreeze;
import com.physmod.client.gizmo.WorldGizmo;
import com.physmod.config.PhysModClientConfig;
import com.physmod.lights.client.ClientFlashlightLights;
import com.physmod.lights.client.ClientLightManager;
import com.physmod.lights.client.ClientLightSetup;
import com.physmod.lights.client.LightQuality;
import com.physmod.lights.item.FlashlightItem;
import com.physmod.lights.model.LightAnchorType;
import com.physmod.lights.model.LightAnimation;
import com.physmod.lights.model.LightColors;
import com.physmod.lights.model.LightData;
import com.physmod.lights.model.LightKeyframe;
import com.physmod.lights.model.LightPasteParser;
import com.physmod.lights.model.LightShape;
import com.physmod.lights.network.C2SLightEditPacket;
import com.physmod.lights.network.C2STeleportToLightPacket;
import com.physmod.lights.network.C2SUpdateFlashlightNbtPacket;
import com.physmod.lights.network.LightNetwork;
import com.physmod.physics.VsBridge;
import com.physmod.util.EditorPermissions;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.AbstractSliderButton;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.components.ObjectSelectionList;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.narration.NarrationElementOutput;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.util.Mth;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;
import org.joml.Matrix4dc;
import org.joml.Vector3d;
import org.joml.Vector3f;
import org.valkyrienskies.core.api.ships.ClientShip;
import org.valkyrienskies.core.api.ships.Ship;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.function.DoubleConsumer;

/**
 * Docked Custom Lights editor rebuilt to match the original CustomLights 1.0.5+ layout:
 * <ul>
 *   <li>Left (or right) docked, resizable, collapsible panel with <b>Light</b> / <b>Saved</b> tabs.</li>
 *   <li>Live 3D world on the remaining screen: in-world origin frames &amp; direction markers
 *       ({@link com.physmod.lights.client.LightWorldOverlayRenderer}), click-to-select ID badges,
 *       and the full interpolated {@link WorldGizmo} (RGB arrows, white free-move square, yaw/pitch
 *       rings, orange Aim knob, yellow Radius diamond, cyan Stretch squares, purple Pivot).</li>
 *   <li>HSV/RGB color wheel + brightness bar ({@link ColorWheelWidget}), sliders with reset buttons,
 *       anchor type switcher, ID rename, teleport-to-light, enable/disable toggle.</li>
 *   <li>Top-right <b>History</b> panel with per-entry Restore + Undo/Redo ({@code Ctrl+Z}/{@code Ctrl+Y}).</li>
 *   <li>Bottom paste/command bar: live {@code /fm light paste {...}} preview, Copy command, Paste,
 *       Copy/Paste props, Save, New, Close.</li>
 *   <li>WASD + Space/Shift flight and RMB free-look while the panel is open (walking stays possible).</li>
 * </ul>
 * Strictly Creative-mode only ({@link EditorPermissions#canUseEditor}).
 */
public class LightEditorScreen extends Screen implements WorldGizmo.Target {

    public static final int TAB_LIGHT = 0;
    public static final int TAB_SAVED = 1;

    private static final int MIN_PANEL_W = 176;
    private static final int MAX_PANEL_W = 320;
    private static final int FOOTER_H = 26;
    private static final int HEADER_H = 34;

    private static final String[] SWATCHES = {"white", "warm", "red", "orange", "gold", "lime", "cyan", "blue", "purple", "magenta", "pink", "party"};
    /** Remembers the most recently selected/created light so reopening the editor focuses it instead of light #0. */
    private static String lastSelectedId = "";

    private enum DropdownKind {
        NONE,
        SHAPE,
        ANIM
    }

    private DropdownKind openDropdown = DropdownKind.NONE;
    private int dropdownX;
    private int dropdownY;
    private int dropdownW;
    private int dropdownScroll;
    private static final int DROPDOWN_ROW_H = 14;
    private static final int DROPDOWN_MAX_ROWS = 11;

    public static void clearLastSelected() {
        lastSelectedId = "";
    }

    private String selectedId;
    private int activeTab = TAB_LIGHT;
    @Nullable
    private LightData draft;
    @Nullable
    private LightData beforeSnapshot;
    private boolean canEdit;
    private boolean confirmDelete;
    private boolean dirty;
    private boolean stretchEnabled;
    private boolean historyOpen;
    private boolean panelCollapsed;
    private boolean panelRight;
    private int panelWidth = 216;
    private boolean resizingPanel;
    private int scrollOffset;
    private int contentHeight;
    private String searchText = "";
    private boolean suppressSearch;
    private boolean suppressColorBox;

    private final WorldGizmo gizmo = new WorldGizmo(this);
    private boolean rmbLook;
    private double lastRmbX;
    private double lastRmbY;

    private final List<EditBox> activeEditBoxes = new ArrayList<>();
    private final List<NumericSlider> activeSliders = new ArrayList<>();
    private final List<SectionLabel> sectionLabels = new ArrayList<>();
    private final List<LabelPick> labelPicks = new ArrayList<>();
    @Nullable
    private NumericSlider draggingSlider;
    @Nullable
    private ColorWheelWidget colorWheel;
    @Nullable
    private EditBox colorHexBox;
    @Nullable
    private EditBox color2Box;
    @Nullable
    private Button slot1Btn;
    @Nullable
    private Button slot2Btn;
    @Nullable
    private Button clearC2Btn;
    /** Active color slot edited by the HSV wheel & swatches: false = color, true = color2. */
    private boolean editingColor2;
    @Nullable
    private EditBox commandBox;
    @Nullable
    private EditBox idBox;
    @Nullable
    private LightList lightList;
    @Nullable
    private Button deleteBtn;
    @Nullable
    private Button saveBtn;

    private record SectionLabel(int y, String text) {
    }

    private record LabelPick(String id, float x, float y, int w) {
    }

    private boolean buildingPanel;
    private String pendingDeleteId = "";
    /** Index of keyframe currently being edited (pauses keyframe playback on this light), or -1 when playing. */
    private int editingKeyframeIdx = -1;
    /** Manual pause toggle for keyframe playback while editing light properties freely. */
    private boolean keyframeManualPause;
    /** Rollback snapshot captured automatically before editing a light that has active keyframes. */
    @Nullable
    private LightData keyframeEditRollback;
    /** Deferred rebuild flag so we show the Apply/Revert bar right after releasing a slider/wheel drag. */
    private boolean pendingKeyframeUiRefresh;
    /** Non-null when editing a held {@link FlashlightItem}'s NBT instead of world lights. */
    @Nullable
    private final InteractionHand editingFlashlightHand;
    private final ItemStack editingFlashlightStack;

    public LightEditorScreen(final String focusLightId) {
        super(Component.translatable("gui.frontmine.light.editor.title"));
        this.editingFlashlightHand = null;
        this.editingFlashlightStack = ItemStack.EMPTY;
        this.selectedId = focusLightId == null ? "" : focusLightId;
        this.gizmo.setMode(WorldGizmo.Mode.ALL);
    }

    private LightEditorScreen(final InteractionHand hand, final ItemStack stack) {
        super(Component.translatable("gui.frontmine.light.editor.flashlight_title"));
        this.editingFlashlightHand = hand;
        this.editingFlashlightStack = stack.copy();
        this.selectedId = "flashlight";
        this.draft = FlashlightItem.readLightData(stack);
        this.beforeSnapshot = this.draft;
        this.gizmo.setMode(WorldGizmo.Mode.ALL);
    }

    /** Client-only entry point invoked from {@link FlashlightItem} via {@code DistExecutor}. */
    public static void openForHeldFlashlight(final InteractionHand hand, final ItemStack stack) {
        final Minecraft mc = Minecraft.getInstance();
        if (mc.player == null || mc.level == null) {
            return;
        }
        if (!EditorPermissions.canUseEditor(mc.player)) {
            return;
        }
        if (stack == null || stack.isEmpty() || !(stack.getItem() instanceof FlashlightItem)) {
            return;
        }
        mc.setScreen(new LightEditorScreen(hand, stack));
    }

    private boolean isFlashlightMode() {
        return this.editingFlashlightHand != null;
    }

    public String getSelectedId() {
        return this.selectedId;
    }

    @Override
    public boolean isPauseScreen() {
        return false;
    }

    private int panelX() {
        return this.panelRight ? this.width - this.panelWidth : 0;
    }

    private int worldLeft() {
        return this.panelCollapsed ? 0 : (this.panelRight ? 0 : this.panelWidth);
    }

    private int worldRight() {
        return this.panelCollapsed ? this.width : (this.panelRight ? this.width - this.panelWidth : this.width);
    }

    @Override
    protected void init() {
        super.init();
        this.canEdit = this.minecraft != null && EditorPermissions.canUseEditor(this.minecraft.player);
        if (!this.canEdit) {
            if (this.minecraft != null) {
                this.minecraft.setScreen(null);
            }
            return;
        }
        this.confirmDelete = false;
        this.openDropdown = DropdownKind.NONE;
        this.draggingSlider = null;
        this.activeEditBoxes.clear();
        this.activeSliders.clear();
        this.sectionLabels.clear();
        this.colorWheel = null;
        this.colorHexBox = null;
        this.color2Box = null;
        this.slot1Btn = null;
        this.slot2Btn = null;
        this.clearC2Btn = null;
        this.commandBox = null;
        this.idBox = null;
        this.lightList = null;

        if (isFlashlightMode()) {
            if (this.draft == null) {
                this.draft = FlashlightItem.readLightData(this.editingFlashlightStack);
            }
            this.selectedId = "flashlight";
            if (this.beforeSnapshot == null) {
                this.beforeSnapshot = this.draft;
            }
            ClientFlashlightLights.setEditorPreview(this.editingFlashlightHand, this.draft);
        } else if (this.draft == null || !this.draft.id().equals(this.selectedId)) {
            LightData live = this.selectedId.isEmpty() ? null : ClientLightManager.getLight(this.selectedId);
            if (live == null && !lastSelectedId.isEmpty()) {
                live = ClientLightManager.getLight(lastSelectedId);
            }
            if (live != null) {
                this.draft = live;
            } else {
                final List<LightData> all = ClientLightManager.allLights();
                // Default to the MOST RECENT (last) existing light rather than the very first light ever placed
                this.draft = all.isEmpty() ? null : all.get(all.size() - 1);
            }
            this.selectedId = this.draft != null ? this.draft.id() : "";
            if (!this.selectedId.isEmpty()) {
                lastSelectedId = this.selectedId;
            }
            this.beforeSnapshot = this.draft;
            this.gizmo.resetInterpolation();
        }

        if (!this.panelCollapsed) {
            buildPanel();
        }
        buildFooter();
        buildHistoryButton();
        if (this.historyOpen && !isFlashlightMode()) {
            buildHistoryEntries();
        }
        updateCommandPreview();
    }

    @Override
    protected <T extends net.minecraft.client.gui.components.events.GuiEventListener & net.minecraft.client.gui.components.Renderable & net.minecraft.client.gui.narration.NarratableEntry> T addRenderableWidget(final T widget) {
        if (this.buildingPanel && widget instanceof net.minecraft.client.gui.components.AbstractWidget aw) {
            final int y = aw.getY();
            final int h = aw.getHeight();
            // S13: skip fully AND partially out-of-viewport widgets (no scissor overlap on header/footer).
            if (y < HEADER_H - 2 || y + h > this.height - FOOTER_H + 2) {
                return widget;
            }
        }
        return super.addRenderableWidget(widget);
    }

    // ------------------------------------------------------------------
    // Panel construction
    // ------------------------------------------------------------------

    private void buildPanel() {
        final int px = panelX();
        final int pw = this.panelWidth;
        final int innerX = px + 6;
        final int innerW = pw - 12;

        // Header: title + collapse + side swap
        final Button collapse = Button.builder(Component.literal(this.panelRight ? "◀" : "▶"), b -> {
            this.panelCollapsed = true;
            rebuildWidgets();
        }).bounds(px + pw - 20, 4, 16, 14).build();
        this.addRenderableWidget(collapse);
        final Button swap = Button.builder(Component.literal("⇄"), b -> {
            this.panelRight = !this.panelRight;
            rebuildWidgets();
        }).bounds(px + pw - 38, 4, 16, 14).build();
        this.addRenderableWidget(swap);

        // Tabs (header/tabs live above HEADER_H and must NOT be filtered by buildingPanel viewport check)
        final int tabW = (innerW - 4) / 2;
        addTab(TAB_LIGHT, "gui.frontmine.light.editor.tab.light", innerX, 20, tabW);
        addTab(TAB_SAVED, "gui.frontmine.light.editor.tab.saved", innerX + tabW + 4, 20, tabW);

        this.buildingPanel = true;
        try {
            buildPanelContent(innerX, innerW);
        } finally {
            this.buildingPanel = false;
        }
    }

    private void buildPanelContent(final int innerX, final int innerW) {
        final int contentTop = HEADER_H;
        final int contentBottom = this.height - FOOTER_H - 4;
        int cy = contentTop - this.scrollOffset;
        this.contentHeight = 0;

        if (this.activeTab == TAB_SAVED) {
            buildSavedTab(innerX, cy, innerW, contentTop, contentBottom);
            this.contentHeight = contentBottom - contentTop + this.scrollOffset;
            return;
        }

        if (this.draft == null) {
            final Button createFirst = Button.builder(Component.translatable("gui.frontmine.light.editor.new"),
                    b -> createNewLight()).bounds(innerX, cy + 36, innerW, 18).build();
            createFirst.active = this.canEdit;
            this.addRenderableWidget(createFirst);
            this.contentHeight = 72;
            return;
        }
        final LightData d = this.draft;

        if (isFlashlightMode()) {
            // ── Held Flashlight controls (no anchor / ID / TP / Gizmo mutations) ──
            cy = section(cy, this.editingFlashlightHand == InteractionHand.OFF_HAND
                    ? "gui.frontmine.light.editor.sec.flashlight_offhand"
                    : "gui.frontmine.light.editor.sec.flashlight_mainhand");
            final Button enabledBtn = Button.builder(
                    Component.translatable(d.enabled() ? "gui.frontmine.light.editor.enabled.on" : "gui.frontmine.light.editor.enabled.off"),
                    b -> toggleEnabled()).bounds(innerX, cy, innerW, 15).build();
            this.addRenderableWidget(enabledBtn);
            cy += 18;
            final Button fpBtn = Button.builder(Component.translatable(
                    d.visibleFirstPerson() ? "gui.frontmine.light.editor.fp.on" : "gui.frontmine.light.editor.fp.off"), b -> {
                this.draft = this.draft.toBuilder().visibleFirstPerson(!this.draft.visibleFirstPerson()).build();
                preview();
                rebuildWidgets();
            }).bounds(innerX, cy, innerW, 15).build();
            this.addRenderableWidget(fpBtn);
            cy += 18;
            cy = sliderRow(innerX, cy, innerW, "gui.frontmine.light.editor.camdelay", 0.0, 20.0, d.cameraDelay(), 1.2, v -> {
                this.draft = this.draft.toBuilder().cameraDelay((float) v).build();
                preview();
            });
            cy = sliderRow(innerX, cy, innerW, "gui.frontmine.light.editor.offx", -4.0, 4.0, d.offsetX(), 0.0, v -> {
                this.draft = this.draft.toBuilder().offset(v, this.draft.offsetY(), this.draft.offsetZ()).build();
                preview();
            });
            cy = sliderRow(innerX, cy, innerW, "gui.frontmine.light.editor.offy", -4.0, 4.0, d.offsetY(), 0.0, v -> {
                this.draft = this.draft.toBuilder().offset(this.draft.offsetX(), v, this.draft.offsetZ()).build();
                preview();
            });
            cy = sliderRow(innerX, cy, innerW, "gui.frontmine.light.editor.offz", -4.0, 4.0, d.offsetZ(), 0.0, v -> {
                this.draft = this.draft.toBuilder().offset(this.draft.offsetX(), this.draft.offsetY(), v).build();
                preview();
            });
        } else {
            // ── Type & ID ──
            cy = section(cy, "gui.frontmine.light.editor.sec.type");
            final int quarter = (innerW - 6) / 4;
            addAnchorBtn(innerX, cy, quarter, LightAnchorType.STATIC, "Static");
            addAnchorBtn(innerX + quarter + 2, cy, quarter, LightAnchorType.FOLLOW, "Follow");
            addAnchorBtn(innerX + (quarter + 2) * 2, cy, quarter, LightAnchorType.FLASHLIGHT, "Flash");
            addAnchorBtn(innerX + (quarter + 2) * 3, cy, quarter, LightAnchorType.VS_SHIP, "Ship");
            cy += 18;

            this.idBox = addTextField(innerX, cy, innerW - 76, d.id(), 64, s -> {
            });
            this.idBox.setHint(Component.literal("ID / name"));
            final Button renameBtn = Button.builder(Component.translatable("gui.frontmine.light.editor.rename"), b -> renameDraft())
                    .bounds(innerX + innerW - 74, cy, 40, 15).build();
            renameBtn.active = this.canEdit;
            this.addRenderableWidget(renameBtn);
            final Button tpBtn = Button.builder(Component.translatable("gui.frontmine.light.editor.tp"), b -> {
                if (this.draft != null) {
                    LightNetwork.sendToServer(new C2STeleportToLightPacket(this.draft.id()));
                }
            }).bounds(innerX + innerW - 32, cy, 32, 15).build();
            this.addRenderableWidget(tpBtn);
            cy += 18;

            final Button enabledBtn = Button.builder(
                    Component.translatable(d.enabled() ? "gui.frontmine.light.editor.enabled.on" : "gui.frontmine.light.editor.enabled.off"),
                    b -> toggleEnabled()).bounds(innerX, cy, innerW / 2 - 2, 15).build();
            this.addRenderableWidget(enabledBtn);
            final Button gizmoModeBtn = Button.builder(Component.translatable("gui.frontmine.light.editor.gizmo_mode", this.gizmo.getMode().name()), b -> {
                final WorldGizmo.Mode[] modes = WorldGizmo.Mode.values();
                this.gizmo.setMode(modes[(this.gizmo.getMode().ordinal() + 1) % modes.length]);
                rebuildWidgets();
            }).bounds(innerX + innerW / 2 + 2, cy, innerW / 2 - 2, 15).build();
            this.addRenderableWidget(gizmoModeBtn);
            cy += 19;

            // Follow / flashlight target row
            if (d.anchorType() == LightAnchorType.FOLLOW || d.anchorType() == LightAnchorType.FLASHLIGHT) {
                final EditBox targetBox = addTextField(innerX, cy, innerW - 60, d.target(), 128, s -> {
                    if (this.draft != null) {
                        this.draft = this.draft.toBuilder().target(s).build();
                        preview();
                    }
                });
                targetBox.setHint(Component.literal("player / uuid / tag:x / @self"));
                final Button meBtn = Button.builder(Component.literal("Me"), b -> {
                    if (this.draft != null && this.minecraft != null && this.minecraft.player != null) {
                        this.draft = this.draft.toBuilder().target(this.minecraft.player.getGameProfile().getName()).build();
                        preview();
                        rebuildWidgets();
                    }
                }).bounds(innerX + innerW - 58, cy, 26, 15).build();
                this.addRenderableWidget(meBtn);
                final Button aimedBtn = Button.builder(Component.literal("Aim"), b -> {
                    final String uuid = aimedEntityUuid();
                    if (this.draft != null && uuid != null) {
                        this.draft = this.draft.toBuilder().target(uuid).build();
                        preview();
                        rebuildWidgets();
                    }
                }).bounds(innerX + innerW - 30, cy, 30, 15).build();
                this.addRenderableWidget(aimedBtn);
                cy += 18;
                final String status = this.minecraft != null && this.minecraft.level != null
                        ? ClientLightManager.describeTargetStatus(this.minecraft.level, d.target(), d.anchorType() == LightAnchorType.FLASHLIGHT)
                        : "";
                this.sectionLabels.add(new SectionLabel(cy, status));
                cy += 12;
                if (d.anchorType() == LightAnchorType.FLASHLIGHT) {
                    cy = sliderRow(innerX, cy, innerW, "gui.frontmine.light.editor.camdelay", 0.0, 20.0, d.cameraDelay(), 2.0, v -> {
                        this.draft = this.draft.toBuilder().cameraDelay((float) v).build();
                        preview();
                    });
                }
                cy = sliderRow(innerX, cy, innerW, "gui.frontmine.light.editor.offx", -16.0, 16.0, d.offsetX(), 0.0, v -> {
                    this.draft = this.draft.toBuilder().offset(v, this.draft.offsetY(), this.draft.offsetZ()).build();
                    preview();
                });
                cy = sliderRow(innerX, cy, innerW, "gui.frontmine.light.editor.offy", -16.0, 16.0, d.offsetY(), 0.0, v -> {
                    this.draft = this.draft.toBuilder().offset(this.draft.offsetX(), v, this.draft.offsetZ()).build();
                    preview();
                });
                cy = sliderRow(innerX, cy, innerW, "gui.frontmine.light.editor.offz", -16.0, 16.0, d.offsetZ(), 0.0, v -> {
                    this.draft = this.draft.toBuilder().offset(this.draft.offsetX(), this.draft.offsetY(), v).build();
                    preview();
                });
                final Button fpBtn = Button.builder(Component.translatable(
                        d.visibleFirstPerson() ? "gui.frontmine.light.editor.fp.on" : "gui.frontmine.light.editor.fp.off"), b -> {
                    this.draft = this.draft.toBuilder().visibleFirstPerson(!this.draft.visibleFirstPerson()).build();
                    preview();
                    rebuildWidgets();
                }).bounds(innerX, cy, innerW, 15).build();
                this.addRenderableWidget(fpBtn);
                cy += 19;
                final Button playerToggleBtn = Button.builder(Component.translatable(
                        d.playerToggleable()
                                ? "gui.frontmine.light.editor.player_toggle.on"
                                : "gui.frontmine.light.editor.player_toggle.off"), b -> {
                    this.draft = this.draft.toBuilder().playerToggleable(!this.draft.playerToggleable()).build();
                    preview();
                    rebuildWidgets();
                }).bounds(innerX, cy, innerW, 15).build();
                playerToggleBtn.setTooltip(Tooltip.create(Component.translatable("gui.frontmine.light.editor.player_toggle.tooltip")));
                this.addRenderableWidget(playerToggleBtn);
                cy += 19;
            }

            // ── Position ──
            if (d.anchorType() == LightAnchorType.STATIC || d.anchorType() == LightAnchorType.VS_SHIP) {
                cy = section(cy, "gui.frontmine.light.editor.sec.position");
                cy = posRow(innerX, cy, innerW, "X", d.x(), v -> setPos(v, this.draft.y(), this.draft.z()));
                cy = posRow(innerX, cy, innerW, "Y", d.y(), v -> setPos(this.draft.x(), v, this.draft.z()));
                cy = posRow(innerX, cy, innerW, "Z", d.z(), v -> setPos(this.draft.x(), this.draft.y(), v));
                final int third = (innerW - 4) / 3;
                final Button atPlayer = Button.builder(Component.translatable("gui.frontmine.light.editor.at_player"), b -> placeAtPlayer(false))
                        .bounds(innerX, cy, third, 15).build();
                final Button atView = Button.builder(Component.translatable("gui.frontmine.light.editor.at_view"), b -> placeAtPlayer(true))
                        .bounds(innerX + third + 2, cy, third, 15).build();
                final Button aimHere = Button.builder(Component.translatable("gui.frontmine.light.editor.aim_here"), b -> aimAtView())
                        .bounds(innerX + (third + 2) * 2, cy, third, 15).build();
                this.addRenderableWidget(atPlayer);
                this.addRenderableWidget(atView);
                this.addRenderableWidget(aimHere);
                cy += 19;
            }
        }

        // ── Shape & direction ──
        cy = section(cy, "gui.frontmine.light.editor.sec.shape");
        final int shapeRowY = cy;
        final Button prevShape = Button.builder(Component.literal("<"), b -> cycleShape(-1)).bounds(innerX, cy, 16, 15).build();
        final Component shapeTitle = Component.literal("▼ " + d.shape().serializedName())
                .withStyle(d.shape().isAnimated() ? ChatFormatting.YELLOW : ChatFormatting.WHITE);
        final Button shapeLbl = Button.builder(shapeTitle, b -> toggleDropdown(DropdownKind.SHAPE, innerX + 18, shapeRowY + 16, innerW - 36))
                .bounds(innerX + 18, cy, innerW - 52, 15).build();
        final Button nextShape = Button.builder(Component.literal(">"), b -> cycleShape(1)).bounds(innerX + innerW - 34, cy, 16, 15).build();
        final Button presetBtn = Button.builder(Component.literal("⟲"), b -> {
            if (isFlashlightMode() && this.draft.shape() == LightShape.FLASHLIGHT) {
                this.draft = FlashlightItem.defaultLightData(this.draft.infrared());
            } else {
                final LightData.Builder pb = this.draft.toBuilder().applyShapePreset(this.draft.shape());
                if (isFlashlightMode()) {
                    pb.seeThrough(false);
                }
                this.draft = pb.build();
            }
            preview();
            rebuildWidgets();
        }).bounds(innerX + innerW - 16, cy, 16, 15).build();
        this.addRenderableWidget(prevShape);
        this.addRenderableWidget(shapeLbl);
        this.addRenderableWidget(nextShape);
        this.addRenderableWidget(presetBtn);
        cy += 18;
        if (d.shape().usesAngle()) {
            cy = sliderRow(innerX, cy, innerW, "gui.frontmine.light.editor.angle", 1.0, 170.0,
                    d.angle() > 0 ? d.angle() : d.shape().defaultAngle(), d.shape().defaultAngle(), v -> {
                        this.draft = this.draft.toBuilder().angle((float) v).build();
                        preview();
                    });
        }
        if (d.shape().usesDirection()) {
            cy = sliderRow(innerX, cy, innerW, "gui.frontmine.light.editor.yaw", -180.0, 180.0, d.yaw(), 0.0, v -> {
                this.draft = this.draft.toBuilder().yaw((float) v).build();
                preview();
            });
            cy = sliderRow(innerX, cy, innerW, "gui.frontmine.light.editor.pitch", -180.0, 180.0, d.pitch(), 0.0, v -> {
                this.draft = this.draft.toBuilder().pitch((float) v).build();
                preview();
            });
            cy = sliderRow(innerX, cy, innerW, "gui.frontmine.light.editor.roll", -180.0, 180.0, d.roll(), 0.0, v -> {
                this.draft = this.draft.toBuilder().roll((float) v).build();
                preview();
            });
        }

        // ── Stretch ──
        cy = section(cy, "gui.frontmine.light.editor.sec.stretch");
        final Button stretchToggle = Button.builder(Component.translatable(
                this.stretchEnabled ? "gui.frontmine.light.editor.stretch.on" : "gui.frontmine.light.editor.stretch.off"), b -> {
            this.stretchEnabled = !this.stretchEnabled;
            rebuildWidgets();
        }).bounds(innerX, cy, innerW, 15).build();
        this.addRenderableWidget(stretchToggle);
        cy += 18;
        if (this.stretchEnabled) {
            cy = sliderRow(innerX, cy, innerW, "gui.frontmine.light.editor.sx", -64.0, 64.0, d.stretchX(), 1.0, true, v -> {
                this.draft = this.draft.toBuilder().stretch((float) v, this.draft.stretchY(), this.draft.stretchZ()).build();
                preview();
            });
            cy = sliderRow(innerX, cy, innerW, "gui.frontmine.light.editor.sy", -64.0, 64.0, d.stretchY(), 1.0, true, v -> {
                this.draft = this.draft.toBuilder().stretch(this.draft.stretchX(), (float) v, this.draft.stretchZ()).build();
                preview();
            });
            cy = sliderRow(innerX, cy, innerW, "gui.frontmine.light.editor.sz", -64.0, 64.0, d.stretchZ(), 1.0, true, v -> {
                this.draft = this.draft.toBuilder().stretch(this.draft.stretchX(), this.draft.stretchY(), (float) v).build();
                preview();
            });
            cy = sliderRow(innerX, cy, innerW, "gui.frontmine.light.editor.px", -64.0, 64.0, d.pivotX(), 0.0, true, v -> {
                this.draft = this.draft.toBuilder().pivot((float) v, this.draft.pivotY(), this.draft.pivotZ()).build();
                preview();
            });
            cy = sliderRow(innerX, cy, innerW, "gui.frontmine.light.editor.py", -64.0, 64.0, d.pivotY(), 0.0, true, v -> {
                this.draft = this.draft.toBuilder().pivot(this.draft.pivotX(), (float) v, this.draft.pivotZ()).build();
                preview();
            });
            cy = sliderRow(innerX, cy, innerW, "gui.frontmine.light.editor.pz", -64.0, 64.0, d.pivotZ(), 0.0, true, v -> {
                this.draft = this.draft.toBuilder().pivot(this.draft.pivotX(), this.draft.pivotY(), (float) v).build();
                preview();
            });
        }

        // ── Light parameters ──
        cy = section(cy, "gui.frontmine.light.editor.sec.light");
        cy = sliderRow(innerX, cy, innerW, "gui.frontmine.light.editor.radius", 0.05, 128.0, d.radius(), d.shape().defaultRadius(), true, v -> {
            this.draft = this.draft.toBuilder().radius((float) v).build();
            preview();
        });
        cy = sliderRow(innerX, cy, innerW, "gui.frontmine.light.editor.blur", 0.0, 64.0, d.distance(), d.shape().defaultDistance(), true, v -> {
            this.draft = this.draft.toBuilder().distance((float) v).build();
            preview();
        });
        cy = sliderRow(innerX, cy, innerW, "gui.frontmine.light.editor.intensity", -10.0, 20.0, d.intensity(), d.shape().defaultIntensity(), false, v -> {
            this.draft = this.draft.toBuilder().intensity((float) v).build();
            preview();
        });
        cy = sliderRow(innerX, cy, innerW, "gui.frontmine.light.editor.atmosphere", 0.0, 10.0, d.atmosphere(), d.shape().defaultAtmosphere(), v -> {
            this.draft = this.draft.toBuilder().atmosphere((float) v).build();
            preview();
        });
        cy = sliderRow(innerX, cy, innerW, "gui.frontmine.light.editor.luminosity", 0.0, 10.0, d.luminosity(), 0.0, v -> {
            this.draft = this.draft.toBuilder().luminosity((float) v).build();
            preview();
        });
        if (!isFlashlightMode()) {
            cy = sliderRow(innerX, cy, innerW, "gui.frontmine.light.editor.fadein", 0.0, 100.0, d.fadeIn(), 6.0, v -> {
                this.draft = this.draft.toBuilder().fadeIn((int) Math.round(v)).build();
                preview();
            });
            cy = sliderRow(innerX, cy, innerW, "gui.frontmine.light.editor.fadeout", 0.0, 100.0, d.fadeOut(), 6.0, v -> {
                this.draft = this.draft.toBuilder().fadeOut((int) Math.round(v)).build();
                preview();
            });
        }
        final int half = (innerW - 4) / 2;
        final Button shadowBtn = Button.builder(Component.translatable(
                d.seeThrough() ? "gui.frontmine.light.editor.shadows.off" : "gui.frontmine.light.editor.shadows.on"), b -> {
            this.draft = this.draft.toBuilder().seeThrough(!this.draft.seeThrough()).build();
            preview();
            rebuildWidgets();
        }).bounds(innerX, cy, half, 15).build();
        final Button gridBtn = Button.builder(Component.translatable(
                d.vanillaGrid() ? "gui.frontmine.light.editor.grid.on" : "gui.frontmine.light.editor.grid.off"), b -> {
            this.draft = this.draft.toBuilder().vanillaGrid(!this.draft.vanillaGrid()).build();
            preview();
            rebuildWidgets();
        }).bounds(innerX + half + 4, cy, half, 15).build();
        this.addRenderableWidget(shadowBtn);
        this.addRenderableWidget(gridBtn);
        cy += 19;
        if (!isFlashlightMode()) {
            final Button chunkUnloadBtn = Button.builder(Component.translatable(
                    d.unloadWithChunk() ? "gui.frontmine.light.editor.chunk_unload.on" : "gui.frontmine.light.editor.chunk_unload.off"), b -> {
                this.draft = this.draft.toBuilder().unloadWithChunk(!this.draft.unloadWithChunk()).build();
                preview();
                rebuildWidgets();
            }).bounds(innerX, cy, half, 15).build();
            chunkUnloadBtn.active = this.canEdit;
            chunkUnloadBtn.setTooltip(Tooltip.create(Component.translatable("gui.frontmine.light.editor.chunk_unload.tooltip")));
            final Button ignoreFogBtn = Button.builder(Component.translatable(
                    d.ignoreFog() ? "gui.frontmine.light.editor.ignore_fog.on" : "gui.frontmine.light.editor.ignore_fog.off"), b -> {
                this.draft = this.draft.toBuilder().ignoreFog(!this.draft.ignoreFog()).build();
                preview();
                rebuildWidgets();
            }).bounds(innerX + half + 4, cy, half, 15).build();
            ignoreFogBtn.active = this.canEdit;
            ignoreFogBtn.setTooltip(Tooltip.create(Component.translatable("gui.frontmine.light.editor.ignore_fog.tooltip")));
            this.addRenderableWidget(chunkUnloadBtn);
            this.addRenderableWidget(ignoreFogBtn);
            cy += 19;
            final Button irBtn = Button.builder(Component.translatable(
                    d.infrared() ? "gui.frontmine.light.editor.infrared.on" : "gui.frontmine.light.editor.infrared.off")
                    .withStyle(d.infrared() ? ChatFormatting.GREEN : ChatFormatting.WHITE), b -> {
                this.draft = this.draft.toBuilder().infrared(!this.draft.infrared()).build();
                preview();
                rebuildWidgets();
            }).bounds(innerX, cy, innerW, 15).build();
            irBtn.active = this.canEdit;
            irBtn.setTooltip(Tooltip.create(Component.translatable("gui.frontmine.light.editor.infrared.tooltip")));
            this.addRenderableWidget(irBtn);
            cy += 19;
        } else {
            final Button ignoreFogBtn = Button.builder(Component.translatable(
                    d.ignoreFog() ? "gui.frontmine.light.editor.ignore_fog.on" : "gui.frontmine.light.editor.ignore_fog.off"), b -> {
                this.draft = this.draft.toBuilder().ignoreFog(!this.draft.ignoreFog()).build();
                preview();
                rebuildWidgets();
            }).bounds(innerX, cy, half, 15).build();
            ignoreFogBtn.active = this.canEdit;
            ignoreFogBtn.setTooltip(Tooltip.create(Component.translatable("gui.frontmine.light.editor.ignore_fog.tooltip")));
            final Button irBtn = Button.builder(Component.translatable(
                    d.infrared() ? "gui.frontmine.light.editor.infrared.on" : "gui.frontmine.light.editor.infrared.off")
                    .withStyle(d.infrared() ? ChatFormatting.GREEN : ChatFormatting.WHITE), b -> {
                this.draft = this.draft.toBuilder().infrared(!this.draft.infrared()).build();
                preview();
                rebuildWidgets();
            }).bounds(innerX + half + 4, cy, half, 15).build();
            irBtn.active = this.canEdit;
            irBtn.setTooltip(Tooltip.create(Component.translatable("gui.frontmine.light.editor.infrared.tooltip")));
            this.addRenderableWidget(ignoreFogBtn);
            this.addRenderableWidget(irBtn);
            cy += 19;
        }

        // ── Color (HSV wheel + Color 1 / Color 2 slot selector) ──
        cy = section(cy, "gui.frontmine.light.editor.sec.color");
        final int wheelH = 74;
        final String activeColStr = this.editingColor2
                ? (d.color2().isEmpty() ? d.color() : d.color2())
                : d.color();
        final int initialRgb = parseHexOrNamed(activeColStr);
        this.colorWheel = new ColorWheelWidget(innerX, cy, innerW - 60, wheelH, initialRgb, hex -> {
            if (this.draft != null && this.canEdit) {
                if (this.editingColor2) {
                    this.draft = this.draft.toBuilder().color2(hex).build();
                    if (this.color2Box != null) {
                        this.suppressColorBox = true;
                        this.color2Box.setValue(hex);
                        this.suppressColorBox = false;
                    }
                    refreshColorSlotControls();
                } else {
                    this.draft = this.draft.toBuilder().color(hex).build();
                    if (this.colorHexBox != null) {
                        this.suppressColorBox = true;
                        this.colorHexBox.setValue(hex);
                        this.suppressColorBox = false;
                    }
                }
                preview();
                updateCommandPreview();
            }
        });
        this.colorWheel.active = this.canEdit;
        this.addRenderableWidget(this.colorWheel);
        final int colRightX = innerX + innerW - 56;
        final Component c1Lbl = Component.translatable("gui.frontmine.light.editor.color1")
                .withStyle(!this.editingColor2 ? ChatFormatting.YELLOW : ChatFormatting.GRAY);
        final Component c2Lbl = Component.translatable("gui.frontmine.light.editor.color2")
                .withStyle(this.editingColor2 ? ChatFormatting.YELLOW : ChatFormatting.GRAY);
        this.slot1Btn = Button.builder(c1Lbl, b -> {
            if (this.editingColor2) {
                this.editingColor2 = false;
                rebuildWidgets();
            }
        }).bounds(colRightX, cy, 27, 13).build();
        this.slot2Btn = Button.builder(c2Lbl, b -> {
            if (!this.editingColor2) {
                this.editingColor2 = true;
                rebuildWidgets();
            }
        }).bounds(colRightX + 29, cy, 27, 13).build();
        this.addRenderableWidget(this.slot1Btn);
        this.addRenderableWidget(this.slot2Btn);

        this.colorHexBox = addTextField(colRightX, cy + 16, 56, d.color(), 32, s -> {
            if (this.suppressColorBox || this.draft == null) {
                return;
            }
            if (LightColors.isValidColor(s)) {
                this.draft = this.draft.toBuilder().color(s).build();
                preview();
                if (!this.editingColor2 && this.colorWheel != null) {
                    this.colorWheel.setFromRgb(parseHexOrNamed(s));
                }
                updateCommandPreview();
            }
        });
        this.colorHexBox.setHint(Component.literal("#RRGGBB"));
        this.color2Box = addTextField(colRightX, cy + 34, 42, d.color2(), 32, s -> {
            if (this.suppressColorBox || this.draft == null) {
                return;
            }
            if (s.isBlank() || LightColors.isValidColor(s)) {
                this.draft = this.draft.toBuilder().color2(s).build();
                preview();
                if (this.editingColor2 && !s.isBlank() && this.colorWheel != null) {
                    this.colorWheel.setFromRgb(parseHexOrNamed(s));
                }
                refreshColorSlotControls();
                updateCommandPreview();
            }
        });
        this.color2Box.setHint(Component.literal("Color 2"));
        this.clearC2Btn = Button.builder(Component.literal("×"), b -> {
            if (this.draft != null && this.canEdit) {
                this.draft = this.draft.toBuilder().color2("").build();
                preview();
                rebuildWidgets();
            }
        }).bounds(colRightX + 43, cy + 34, 13, 15).build();
        this.clearC2Btn.active = this.canEdit && !d.color2().isEmpty();
        this.clearC2Btn.setTooltip(Tooltip.create(Component.translatable("gui.frontmine.light.editor.color2_clear")));
        this.addRenderableWidget(this.clearC2Btn);

        cy += wheelH + 4;
        final int swCount = SWATCHES.length;
        final int swW = (innerW - (swCount - 1) * 2) / swCount;
        final String selectedForSwatches = this.editingColor2 ? d.color2() : d.color();
        for (int i = 0; i < swCount; i++) {
            final String col = SWATCHES[i];
            final boolean selectedSwatch = col.equalsIgnoreCase(selectedForSwatches);
            final ColorSwatchWidget sw = new ColorSwatchWidget(
                    innerX + i * (swW + 2), cy, swW, 12,
                    col, parseHexOrNamed(col), selectedSwatch,
                    () -> {
                        if (this.draft != null && this.canEdit) {
                            this.draft = this.editingColor2
                                    ? this.draft.toBuilder().color2(col).build()
                                    : this.draft.toBuilder().color(col).build();
                            preview();
                            rebuildWidgets();
                        }
                    });
            sw.active = this.canEdit;
            this.addRenderableWidget(sw);
        }
        cy += 16;

        // ── Animation (presets) ──
        cy = section(cy, "gui.frontmine.light.editor.sec.anim");
        final int animRowY = cy;
        final LightAnimation cur = LightAnimation.byName(d.animPreset());
        final Button prevP = Button.builder(Component.literal("<"), b -> cycleAnim(-1)).bounds(innerX, cy, 16, 15).build();
        final Button pLbl = Button.builder(Component.literal("▼ " + cur.serializedName()),
                        b -> toggleDropdown(DropdownKind.ANIM, innerX + 18, animRowY + 16, innerW - 36))
                .bounds(innerX + 18, cy, innerW - 36, 15).build();
        final Button nextP = Button.builder(Component.literal(">"), b -> cycleAnim(1)).bounds(innerX + innerW - 16, cy, 16, 15).build();
        this.addRenderableWidget(prevP);
        this.addRenderableWidget(pLbl);
        this.addRenderableWidget(nextP);
        cy += 18;
        if (cur != LightAnimation.NONE) {
            cy = sliderRow(innerX, cy, innerW, "gui.frontmine.light.editor.animspeed", 0.05, 10.0, d.animSpeed(), 1.0, v -> {
                this.draft = this.draft.toBuilder().animSpeed((float) v).build();
                preview();
            });
            cy = sliderRow(innerX, cy, innerW, "gui.frontmine.light.editor.animamount", 0.0, 2.0, d.animAmount(), 0.7, v -> {
                this.draft = this.draft.toBuilder().animAmount((float) v).build();
                preview();
            });
        }

        if (!isFlashlightMode()) {
            // ── Keyframe Animation (анимации по ключевым состояниям) ──
            final List<LightKeyframe> kfs = d.keyframes();
            this.sectionLabels.add(new SectionLabel(cy,
                    Component.translatable("gui.frontmine.light.editor.sec.keyframes", kfs.size()).getString()));
            cy += 12;
            final int kfThird = (innerW - 4) / 3;
            final Button addKfBtn = Button.builder(Component.translatable("gui.frontmine.light.editor.kf.add"), b -> addKeyframeFromDraft())
                    .bounds(innerX, cy, kfThird, 15).build();
            addKfBtn.active = this.canEdit && kfs.size() < LightKeyframe.MAX_KEYFRAMES;
            final Button modeKfBtn = Button.builder(Component.translatable(
                    d.keyframeLoop() ? "gui.frontmine.light.editor.kf.loop" : "gui.frontmine.light.editor.kf.pingpong"), b -> toggleKeyframeLoop())
                    .bounds(innerX + kfThird + 2, cy, kfThird, 15).build();
            modeKfBtn.active = this.canEdit;
            final boolean isPaused = this.editingKeyframeIdx >= 0 || this.keyframeManualPause || this.keyframeEditRollback != null;
            final Button pauseKfBtn = Button.builder(Component.translatable(
                    isPaused ? "gui.frontmine.light.editor.kf.play" : "gui.frontmine.light.editor.kf.pause"), b -> toggleKeyframePause())
                    .bounds(innerX + (kfThird + 2) * 2, cy, innerW - (kfThird + 2) * 2, 15).build();
            pauseKfBtn.active = !kfs.isEmpty();
            this.addRenderableWidget(addKfBtn);
            this.addRenderableWidget(modeKfBtn);
            this.addRenderableWidget(pauseKfBtn);
            cy += 18;

            if (this.editingKeyframeIdx >= 0 && this.editingKeyframeIdx < kfs.size()) {
                final int editHalf = (innerW - 2) / 2;
                final Button updKfBtn = Button.builder(
                        Component.translatable("gui.frontmine.light.editor.kf.update", this.editingKeyframeIdx + 1),
                        b -> overwriteEditingKeyframe())
                        .bounds(innerX, cy, editHalf, 15).build();
                updKfBtn.active = this.canEdit;
                final Button playKfBtn = Button.builder(
                        Component.translatable("gui.frontmine.light.editor.kf.play"),
                        b -> stopEditingKeyframe())
                        .bounds(innerX + editHalf + 2, cy, editHalf, 15).build();
                this.addRenderableWidget(updKfBtn);
                this.addRenderableWidget(playKfBtn);
                cy += 18;
            } else if (this.keyframeEditRollback != null && !kfs.isEmpty()) {
                // Unblocked live editing while keyframes exist: apply changes to all states or revert cleanly
                final int actW = (innerW - 4) / 3;
                final Button applyAllBtn = Button.builder(
                        Component.translatable("gui.frontmine.light.editor.kf.apply_all"),
                        b -> applyPendingEditToAllKeyframes())
                        .bounds(innerX, cy, actW, 15).build();
                applyAllBtn.active = this.canEdit;
                final Button asNewBtn = Button.builder(
                        Component.translatable("gui.frontmine.light.editor.kf.add"),
                        b -> addKeyframeFromDraft())
                        .bounds(innerX + actW + 2, cy, actW, 15).build();
                asNewBtn.active = this.canEdit && kfs.size() < LightKeyframe.MAX_KEYFRAMES;
                final Button revertBtn = Button.builder(
                        Component.translatable("gui.frontmine.light.editor.kf.revert").withStyle(ChatFormatting.GOLD),
                        b -> revertKeyframeEdit())
                        .bounds(innerX + (actW + 2) * 2, cy, innerW - (actW + 2) * 2, 15).build();
                this.addRenderableWidget(applyAllBtn);
                this.addRenderableWidget(asNewBtn);
                this.addRenderableWidget(revertBtn);
                cy += 18;
            }

            for (int i = 0; i < kfs.size(); i++) {
                final int idx = i;
                final LightKeyframe kf = kfs.get(i);
                final boolean isEditing = this.editingKeyframeIdx == idx;
                final int swSize = 12;
                final ColorSwatchWidget kfDot = new ColorSwatchWidget(
                        innerX, cy + 1, swSize, 12,
                        "#" + (idx + 1) + " " + kf.color(), parseHexOrNamed(kf.color()), isEditing,
                        () -> beginEditingKeyframe(idx));
                final int btnRemW = 14;
                final int btnDurW = 14;
                final int btnEaseW = 30;
                final int selectW = Math.max(36, innerW - swSize - 2 - btnEaseW - 2 - btnDurW * 2 - 4 - btnRemW - 2);
                final Component selLbl = Component.literal("#" + (idx + 1) + " " + kf.durationTicks() + "t")
                        .withStyle(isEditing ? ChatFormatting.YELLOW : ChatFormatting.WHITE);
                final Button selBtn = Button.builder(selLbl, b -> beginEditingKeyframe(idx))
                        .bounds(innerX + swSize + 2, cy, selectW, 14).build();
                int rx = innerX + swSize + 2 + selectW + 2;
                final Button easeBtn = Button.builder(Component.literal(shortEasing(kf.easing())), b -> cycleKeyframeEasing(idx))
                        .bounds(rx, cy, btnEaseW, 14).build();
                easeBtn.setTooltip(Tooltip.create(Component.literal("Easing: " + kf.easing())));
                easeBtn.active = this.canEdit;
                rx += btnEaseW + 2;
                final Button minusBtn = Button.builder(Component.literal("-"), b -> adjustKeyframeDuration(idx, -1))
                        .bounds(rx, cy, btnDurW, 14).build();
                minusBtn.active = this.canEdit;
                rx += btnDurW + 1;
                final Button plusBtn = Button.builder(Component.literal("+"), b -> adjustKeyframeDuration(idx, 1))
                        .bounds(rx, cy, btnDurW, 14).build();
                plusBtn.active = this.canEdit;
                rx += btnDurW + 2;
                final Button delKfBtn = Button.builder(Component.literal("×").withStyle(ChatFormatting.RED), b -> removeKeyframe(idx))
                        .bounds(rx, cy, btnRemW, 14).build();
                delKfBtn.active = this.canEdit;

                this.addRenderableWidget(kfDot);
                this.addRenderableWidget(selBtn);
                this.addRenderableWidget(easeBtn);
                this.addRenderableWidget(minusBtn);
                this.addRenderableWidget(plusBtn);
                this.addRenderableWidget(delKfBtn);
                cy += 16;
            }
            if (kfs.size() >= 2) {
                final Button clearKfBtn = Button.builder(Component.translatable("gui.frontmine.light.editor.kf.clear"), b -> clearKeyframes())
                        .bounds(innerX, cy, innerW, 14).build();
                clearKfBtn.active = this.canEdit;
                this.addRenderableWidget(clearKfBtn);
                cy += 17;
            }

            // ── Group ──
            cy = section(cy, "gui.frontmine.light.editor.sec.group");
            final EditBox groupBox = addTextField(innerX, cy, innerW, d.group(), 64, s -> {
                if (this.draft != null) {
                    this.draft = this.draft.toBuilder().group(s).build();
                    preview();
                }
            });
            groupBox.setHint(Component.literal("group name"));
            cy += 19;
        }

        this.contentHeight = cy + this.scrollOffset - contentTop + 8;
    }

    private void buildSavedTab(final int innerX, final int cy, final int innerW, final int contentTop, final int contentBottom) {
        if (isFlashlightMode()) {
            final int listTop = cy + 2;
            final int listBottom = Math.max(listTop + 30, contentBottom - 8);
            this.lightList = new LightList(this.minecraft, innerW, listBottom - listTop, listTop, listBottom, 20);
            this.lightList.setLeftPos(innerX);
            this.addRenderableWidget(this.lightList);
            rebuildLightList();
            return;
        }
        final EditBox search = new EditBox(this.font, innerX, cy, innerW, 15, Component.empty());
        search.setHint(Component.translatable("gui.frontmine.server_config.search"));
        search.setMaxLength(64);
        search.setResponder(s -> {
            if (this.suppressSearch) {
                return;
            }
            this.searchText = s == null ? "" : s;
            rebuildLightList();
        });
        this.suppressSearch = true;
        search.setValue(this.searchText);
        this.suppressSearch = false;
        this.addRenderableWidget(search);
        this.activeEditBoxes.add(search);

        final int listTop = cy + 19;
        final int listBottom = Math.max(listTop + 30, contentBottom - 40);
        this.lightList = new LightList(this.minecraft, innerW, listBottom - listTop, listTop, listBottom, 20);
        this.lightList.setLeftPos(innerX);
        this.addRenderableWidget(this.lightList);
        rebuildLightList();

        final int third = (innerW - 4) / 3;
        final Button newBtn = Button.builder(Component.translatable("gui.frontmine.light.editor.new"), b -> createNewLight())
                .bounds(innerX, listBottom + 4, third, 16).build();
        final Button allOn = Button.builder(Component.translatable("gui.frontmine.light.editor.all_on"), b -> setAllEnabled(true))
                .bounds(innerX + third + 2, listBottom + 4, third, 16).build();
        final Button allOff = Button.builder(Component.translatable("gui.frontmine.light.editor.all_off"), b -> setAllEnabled(false))
                .bounds(innerX + (third + 2) * 2, listBottom + 4, third, 16).build();
        this.addRenderableWidget(newBtn);
        this.addRenderableWidget(allOn);
        this.addRenderableWidget(allOff);
    }

    private void buildFooter() {
        final int fy = this.height - FOOTER_H + 4;
        final int fx = 4;
        final int avail = this.width - 8;
        final boolean flashlightMode = isFlashlightMode();
        final int buttonsW = flashlightMode ? 248 : 296;
        final int cmdW = Math.max(60, avail - buttonsW);
        this.commandBox = new EditBox(this.font, fx, fy, cmdW, 16, Component.empty());
        this.commandBox.setMaxLength(2048);
        this.commandBox.setEditable(false);
        this.addRenderableWidget(this.commandBox);
        this.activeEditBoxes.add(this.commandBox);
        int bx = fx + cmdW + 4;
        if (!flashlightMode) {
            final Button newBtn = Button.builder(Component.translatable("gui.frontmine.light.editor.new"), b -> createNewLight())
                    .bounds(bx, fy, 46, 16).build();
            newBtn.active = this.canEdit;
            this.addRenderableWidget(newBtn);
            bx += 48;
        }
        final Button copyCmd = Button.builder(Component.translatable("gui.frontmine.light.editor.copy_cmd"), b -> {
            if (this.draft != null && this.minecraft != null) {
                this.minecraft.keyboardHandler.setClipboard(LightPasteParser.toCommand(this.draft));
            }
        }).bounds(bx, fy, 52, 16).build();
        bx += 54;
        final Button pasteCmd = Button.builder(Component.translatable("gui.frontmine.loot.paste"), b -> pasteFromClipboard())
                .bounds(bx, fy, 40, 16).build();
        bx += 42;
        final Button copyProps = Button.builder(Component.translatable("gui.frontmine.light.editor.copy_props"), b -> {
            if (this.draft != null) {
                LightClipboard.copy(this.draft);
            }
        }).bounds(bx, fy, 46, 16).build();
        bx += 48;
        final Button pasteProps = Button.builder(Component.translatable("gui.frontmine.light.editor.paste_props"), b -> {
            final LightClipboard.Entry clip = LightClipboard.get();
            if (this.draft != null && clip != null) {
                this.draft = clip.applyTo(this.draft.toBuilder()).build();
                preview();
                rebuildWidgets();
            }
        }).bounds(bx, fy, 46, 16).build();
        bx += 48;
        this.saveBtn = Button.builder(Component.translatable("gui.frontmine.loot.save_apply"), b -> commitSave(LightHistoryManager.ActionType.MODIFY))
                .bounds(bx, fy, 44, 16).build();
        this.addRenderableWidget(copyCmd);
        this.addRenderableWidget(pasteCmd);
        this.addRenderableWidget(copyProps);
        this.addRenderableWidget(pasteProps);
        this.addRenderableWidget(this.saveBtn);
    }

    private void buildHistoryButton() {
        if (isFlashlightMode()) {
            final int qx = this.panelRight ? 4 : this.width - 34;
            final Button settings = Button.builder(qualityLabel(), b -> {
                final LightQuality next = LightQuality.fromIndex((PhysModClientConfig.getLightsQualityIndex() + 1) % 4);
                PhysModClientConfig.setLightsQualityIndex(next.index);
                rebuildWidgets();
            }).bounds(qx, 4, 30, 16).build();
            this.addRenderableWidget(settings);
            return;
        }
        final int n = LightHistoryManager.entries().size();
        final int hx = this.panelRight ? 4 : this.width - 150;
        final Button hist = Button.builder(Component.translatable("gui.frontmine.light.editor.history", n), b -> {
            this.historyOpen = !this.historyOpen;
            rebuildWidgets();
        }).bounds(hx, 4, 70, 16).build();
        final Button undo = Button.builder(Component.literal("↶"), b -> {
            final String id = LightHistoryManager.undo();
            if (id != null) {
                stopEditingKeyframeSilent();
                this.selectedId = id;
                this.draft = null;
                rebuildWidgets();
            }
        }).bounds(hx + 72, 4, 20, 16).build();
        undo.active = LightHistoryManager.canUndo();
        final Button redo = Button.builder(Component.literal("↷"), b -> {
            final String id = LightHistoryManager.redo();
            if (id != null) {
                stopEditingKeyframeSilent();
                this.selectedId = id;
                this.draft = null;
                rebuildWidgets();
            }
        }).bounds(hx + 94, 4, 20, 16).build();
        redo.active = LightHistoryManager.canRedo();
        final Button settings = Button.builder(qualityLabel(), b -> {
            final LightQuality next = LightQuality.fromIndex((PhysModClientConfig.getLightsQualityIndex() + 1) % 4);
            PhysModClientConfig.setLightsQualityIndex(next.index);
            rebuildWidgets();
        }).bounds(hx + 116, 4, 30, 16).build();
        this.addRenderableWidget(hist);
        this.addRenderableWidget(undo);
        this.addRenderableWidget(redo);
        this.addRenderableWidget(settings);
    }

    private void buildHistoryEntries() {
        final int hx = this.panelRight ? 4 : this.width - 210;
        int hy = 24;
        final List<LightHistoryManager.HistoryEntry> entries = LightHistoryManager.entries();
        final int shown = Math.min(entries.size(), 8);
        for (int i = 0; i < shown; i++) {
            final LightHistoryManager.HistoryEntry e = entries.get(i);
            final Button row = Button.builder(Component.literal(e.summary()), b -> {
                if (e.restorableSnapshot() != null) {
                    stopEditingKeyframeSilent();
                    this.selectedId = e.restorableSnapshot().id();
                    this.draft = null;
                    rebuildWidgets();
                }
            }).bounds(hx, hy, 150, 14).build();
            final Button restore = Button.builder(Component.translatable("gui.frontmine.light.editor.restore"), b -> {
                final String id = LightHistoryManager.restoreEntry(e);
                if (id != null) {
                    stopEditingKeyframeSilent();
                    this.selectedId = id;
                    this.draft = null;
                    rebuildWidgets();
                }
            }).bounds(hx + 152, hy, 54, 14).build();
            restore.active = e.restorableSnapshot() != null;
            this.addRenderableWidget(row);
            this.addRenderableWidget(restore);
            hy += 16;
        }
        if (entries.isEmpty()) {
            this.sectionLabels.add(new SectionLabel(hy + 4, Component.translatable("gui.frontmine.light.editor.history_empty").getString()));
        }
    }

    // ------------------------------------------------------------------
    // Widget helpers
    // ------------------------------------------------------------------

    private int section(final int cy, final String key) {
        this.sectionLabels.add(new SectionLabel(cy, Component.translatable(key).getString()));
        return cy + 12;
    }

    private void addTab(final int tab, final String key, final int x, final int y, final int w) {
        final Component base = Component.translatable(key);
        final Component label = this.activeTab == tab ? base.copy().withStyle(ChatFormatting.YELLOW, ChatFormatting.UNDERLINE) : base;
        final Button btn = Button.builder(label, b -> {
            this.activeTab = tab;
            this.scrollOffset = 0;
            rebuildWidgets();
        }).bounds(x, y, w, 14).build();
        this.addRenderableWidget(btn);
    }

    private void addAnchorBtn(final int x, final int y, final int w, final LightAnchorType type, final String label) {
        final boolean active = this.draft != null && this.draft.anchorType() == type;
        final Component msg = active ? Component.literal(label).withStyle(ChatFormatting.YELLOW, ChatFormatting.UNDERLINE) : Component.literal(label);
        final Button b = Button.builder(msg, btn -> switchAnchor(type)).bounds(x, y, w, 15).build();
        b.active = this.canEdit;
        this.addRenderableWidget(b);
    }

    private EditBox addTextField(final int x, final int y, final int w, final String value, final int maxLen,
                                 final java.util.function.Consumer<String> onChange) {
        final EditBox box = new EditBox(this.font, x, y, w, 15, Component.empty());
        box.setMaxLength(maxLen);
        box.setValue(value == null ? "" : value);
        box.setEditable(this.canEdit);
        box.setResponder(s -> {
            if (this.canEdit) {
                onChange.accept(s == null ? "" : s);
            }
        });
        this.addRenderableWidget(box);
        this.activeEditBoxes.add(box);
        return box;
    }

    private int sliderRow(final int x, final int y, final int w, final String labelKey,
                          final double min, final double max, final double cur, final double def,
                          final DoubleConsumer onValue) {
        return sliderRow(x, y, w, labelKey, min, max, cur, def, false, onValue);
    }

    private int sliderRow(final int x, final int y, final int w, final String labelKey,
                          final double min, final double max, final double cur, final double def,
                          final boolean nonlinear,
                          final DoubleConsumer onValue) {
        final int resetW = 14;
        final int boxW = 40;
        final int sliderW = w - boxW - resetW - 6;
        final boolean[] suppress = {false};
        final EditBox box = new EditBox(this.font, x + sliderW + 2, y, boxW, 14, Component.empty());
        box.setMaxLength(12);
        box.setEditable(this.canEdit);
        box.setValue(fmt(cur));
        final NumericSlider slider = new NumericSlider(x, y, sliderW, 14,
                Component.translatable(labelKey).getString(), min, max, cur, nonlinear, v -> {
            onValue.accept(v);
            suppress[0] = true;
            box.setValue(fmt(v));
            suppress[0] = false;
            updateCommandPreview();
        });
        slider.active = this.canEdit;
        box.setResponder(s -> {
            if (suppress[0] || !this.canEdit) {
                return;
            }
            try {
                final double parsed = Double.parseDouble(s.trim());
                if (Double.isFinite(parsed)) {
                    final double clamped = Mth.clamp(parsed, min, max);
                    onValue.accept(clamped);
                    slider.setDisplayValue(clamped);
                    updateCommandPreview();
                }
            } catch (final NumberFormatException ignored) {
            }
        });
        final Button reset = Button.builder(Component.literal("⟲"), b -> {
            onValue.accept(def);
            slider.setDisplayValue(def);
            suppress[0] = true;
            box.setValue(fmt(def));
            suppress[0] = false;
            updateCommandPreview();
        }).bounds(x + sliderW + boxW + 4, y, resetW, 14).build();
        reset.active = this.canEdit;
        this.addRenderableWidget(slider);
        this.addRenderableWidget(box);
        this.addRenderableWidget(reset);
        this.activeSliders.add(slider);
        this.activeEditBoxes.add(box);
        return y + 16;
    }

    private int posRow(final int x, final int y, final int w, final String axis, final double cur, final DoubleConsumer onSet) {
        final EditBox box = new EditBox(this.font, x + 14, y, w - 14, 14, Component.empty());
        box.setMaxLength(16);
        box.setEditable(this.canEdit);
        box.setValue(fmt(cur));
        box.setResponder(s -> {
            if (!this.canEdit) {
                return;
            }
            try {
                final double v = Double.parseDouble(s.trim());
                if (Double.isFinite(v)) {
                    onSet.accept(v);
                    updateCommandPreview();
                }
            } catch (final NumberFormatException ignored) {
            }
        });
        this.addRenderableWidget(box);
        this.activeEditBoxes.add(box);
        this.sectionLabels.add(new SectionLabel(y + 3, axis));
        return y + 16;
    }

    // ------------------------------------------------------------------
    // Actions
    // ------------------------------------------------------------------

    private void preview() {
        if (this.draft != null) {
            this.dirty = true;
            if (isFlashlightMode()) {
                ClientFlashlightLights.setEditorPreview(this.editingFlashlightHand, this.draft);
                return;
            }
            // Unblock editing lights with active keyframes: capture a rollback snapshot and pause
            // keyframe playback so edits are immediately visible live, with Apply-all / +Add / Revert.
            if (this.editingKeyframeIdx < 0 && !this.draft.keyframes().isEmpty()) {
                if (this.keyframeEditRollback == null) {
                    final LightData live = ClientLightManager.getLight(this.draft.id());
                    this.keyframeEditRollback = live != null ? live : (this.beforeSnapshot != null ? this.beforeSnapshot : this.draft);
                    this.pendingKeyframeUiRefresh = true;
                }
                ClientLightManager.setPausedKeyframeLight(this.draft.id());
            }
            ClientLightManager.onUpsert(this.draft);
        }
    }

    private void commitSave(final LightHistoryManager.ActionType type) {
        if (this.draft == null || !this.canEdit) {
            return;
        }
        if (isFlashlightMode()) {
            final LightData clean = this.draft.toBuilder()
                    .id("flashlight")
                    .anchorType(LightAnchorType.FLASHLIGHT)
                    .build();
            this.draft = clean;
            this.dirty = false;
            this.beforeSnapshot = clean;
            ClientFlashlightLights.setEditorPreview(this.editingFlashlightHand, clean);
            LightNetwork.sendToServer(new C2SUpdateFlashlightNbtPacket(
                    this.editingFlashlightHand == InteractionHand.OFF_HAND, clean));
            rebuildLightList();
            updateCommandPreview();
            return;
        }
        // W2: if actively editing a keyframe, sync gizmo / slider / color changes into that keyframe too
        if (this.editingKeyframeIdx >= 0 && this.editingKeyframeIdx < this.draft.keyframes().size()) {
            final List<LightKeyframe> kfs = new ArrayList<>(this.draft.keyframes());
            final LightKeyframe prev = kfs.get(this.editingKeyframeIdx);
            kfs.set(this.editingKeyframeIdx, LightKeyframe.fromLight(this.draft, prev.durationTicks(), prev.easing()));
            this.draft = this.draft.toBuilder().keyframes(kfs).build();
        }
        final LightData clean = this.draft.sanitized();
        final LightData before = this.beforeSnapshot;
        this.draft = clean;
        this.dirty = false;
        LightNetwork.sendToServer(new C2SLightEditPacket(C2SLightEditPacket.ACTION_UPSERT, clean, clean.id()));
        ClientLightManager.onUpsert(clean);
        LightHistoryManager.record(type, clean.id(), before, clean);
        this.beforeSnapshot = clean;
        this.selectedId = clean.id();
        lastSelectedId = clean.id();
        rebuildLightList();
        updateCommandPreview();
    }

    private void renameDraft() {
        if (this.draft == null || this.idBox == null || !this.canEdit) {
            return;
        }
        final String newId = LightData.sanitizeId(this.idBox.getValue());
        final String oldId = this.draft.id();
        if (newId.equals(oldId)) {
            return;
        }
        final LightData before = this.draft;
        LightNetwork.sendToServer(new C2SLightEditPacket(C2SLightEditPacket.ACTION_RENAME, null, oldId, newId));
        final LightData renamed = this.draft.withId(newId);
        ClientLightManager.onRemove(oldId);
        ClientLightManager.onUpsert(renamed);
        LightHistoryManager.record(LightHistoryManager.ActionType.RENAME, oldId, newId, before, renamed);
        this.draft = renamed;
        this.beforeSnapshot = renamed;
        this.selectedId = newId;
        lastSelectedId = newId;
        if (this.keyframeEditRollback != null) {
            this.keyframeEditRollback = this.keyframeEditRollback.withId(newId);
        }
        if (this.editingKeyframeIdx >= 0 || this.keyframeManualPause || this.keyframeEditRollback != null) {
            ClientLightManager.setPausedKeyframeLight(newId);
        }
        rebuildWidgets();
    }

    private void toggleEnabled() {
        if (this.draft == null || !this.canEdit) {
            return;
        }
        final boolean next = !this.draft.enabled();
        if (isFlashlightMode()) {
            this.draft = this.draft.withEnabled(next);
            preview();
            rebuildWidgets();
            return;
        }
        final LightData before = this.draft;
        LightNetwork.sendToServer(new C2SLightEditPacket(C2SLightEditPacket.ACTION_SET_ENABLED, null, this.draft.id(), Boolean.toString(next)));
        this.draft = this.draft.withEnabled(next);
        ClientLightManager.onUpsert(this.draft);
        LightHistoryManager.record(LightHistoryManager.ActionType.TOGGLE, this.draft.id(), before, this.draft);
        this.beforeSnapshot = this.draft;
        rebuildWidgets();
    }

    private void setAllEnabled(final boolean enabled) {
        if (!this.canEdit) {
            return;
        }
        // W2: one bulk packet (server applies atomically under a single cooldown slot).
        LightNetwork.sendToServer(new C2SLightEditPacket(C2SLightEditPacket.ACTION_SET_ALL_ENABLED, null, "", Boolean.toString(enabled)));
        for (final LightData l : ClientLightManager.allLights()) {
            if (l.enabled() != enabled) {
                ClientLightManager.onUpsert(l.withEnabled(enabled));
            }
        }
        rebuildWidgets();
    }

    private void switchAnchor(final LightAnchorType type) {
        if (this.draft == null || !this.canEdit || this.draft.anchorType() == type) {
            return;
        }
        final Minecraft mc = Minecraft.getInstance();
        final ClientLevel level = mc.level;
        final LightData.Builder b = this.draft.toBuilder();
        final LightAnchorType old = this.draft.anchorType();
        if (level != null && mc.player != null) {
            final Vec3 world = ClientLightManager.resolveWorldPos(level, this.draft, mc.getFrameTime());
            if (type == LightAnchorType.VS_SHIP) {
                final Ship ship = VsBridge.getShipAt(level, BlockPos.containing(world)).orElse(null);
                if (ship instanceof ClientShip cs) {
                    final Vector3d local = new Vector3d();
                    cs.getRenderTransform().getWorldToShip().transformPosition(world.x, world.y, world.z, local);
                    b.anchorType(type).shipId(cs.getId()).pos(local.x, local.y, local.z).offset(0.0, 0.0, 0.0);
                } else {
                    return; // no ship under the light
                }
            } else if (type == LightAnchorType.STATIC) {
                if (old == LightAnchorType.VS_SHIP) {
                    // W6: transform base pose, orientation, and keyframes via live client ship transform;
                    // refuse detach when the client ship is unloaded rather than baking 20M shipyard coords.
                    final ClientShip cs = this.draft.shipId() >= 0L
                            ? ClientLightManager.findClientShip(level, this.draft.shipId(), this.draft.x(), this.draft.y(), this.draft.z())
                            : null;
                    if (cs == null) {
                        return;
                    }
                    final Matrix4dc s2w = cs.getRenderTransform().getShipToWorld();
                    final org.joml.Quaterniondc rot = cs.getRenderTransform().getShipToWorldRotation();
                    final Vector3d wPos = s2w.transformPosition(this.draft.x(), this.draft.y(), this.draft.z(), new Vector3d());
                    if (!wPos.isFinite()) {
                        return;
                    }
                    final float[] yp = LightNetwork.rotateLightYawPitch(this.draft.yaw(), this.draft.pitch(), rot);
                    final List<LightKeyframe> worldKfs = LightNetwork.transformKeyframesToWorld(this.draft.keyframes(), s2w, rot);
                    b.anchorType(type).shipId(-1L)
                            .pos(wPos.x, wPos.y, wPos.z)
                            .offset(0.0, 0.0, 0.0)
                            .yaw(yp[0]).pitch(yp[1])
                            .keyframes(worldKfs);
                } else {
                    // Always bake the light's CURRENT live world position & aim when detaching to STATIC
                    // (never snap back to the old creation coordinates!)
                    b.anchorType(type).shipId(-1L).pos(world.x, world.y, world.z).offset(0.0, 0.0, 0.0);
                    if (old == LightAnchorType.FLASHLIGHT) {
                        final Vec3 dir = ClientLightManager.resolveWorldDirection(level, this.draft, mc.getFrameTime());
                        if (dir.lengthSqr() > 1.0e-6) {
                            final Vec3 dn = dir.normalize();
                            b.yaw((float) Math.toDegrees(Math.atan2(-dn.x, dn.z)))
                                    .pitch((float) Math.toDegrees(Math.asin(Mth.clamp(-dn.y, -1.0, 1.0))));
                        }
                    }
                }
            } else if (old == LightAnchorType.VS_SHIP) {
                final ClientShip cs = this.draft.shipId() >= 0L
                        ? ClientLightManager.findClientShip(level, this.draft.shipId(), this.draft.x(), this.draft.y(), this.draft.z())
                        : null;
                if (cs == null) {
                    return;
                }
                final Matrix4dc s2w = cs.getRenderTransform().getShipToWorld();
                final org.joml.Quaterniondc rot = cs.getRenderTransform().getShipToWorldRotation();
                final List<LightKeyframe> worldKfs = LightNetwork.transformKeyframesToWorld(this.draft.keyframes(), s2w, rot);
                b.anchorType(type).shipId(-1L).pos(world.x, world.y, world.z).keyframes(worldKfs);
            } else {
                b.anchorType(type);
            }
            if (type == LightAnchorType.FOLLOW || type == LightAnchorType.FLASHLIGHT) {
                if (this.draft.target().isEmpty()) {
                    b.target(mc.player.getGameProfile().getName());
                }
                if (type == LightAnchorType.FLASHLIGHT) {
                    // Reset static yaw/pitch/offset so flashlight aims straight along the player's gaze
                    b.rotation(0.0f, 0.0f, 0.0f).offset(0.0, 0.0, 0.0);
                    if (this.draft.shape() != LightShape.FLASHLIGHT) {
                        b.shape(LightShape.FLASHLIGHT);
                    }
                }
            }
        } else {
            if (old == LightAnchorType.VS_SHIP) {
                return;
            }
            b.anchorType(type);
        }
        this.draft = b.build();
        preview();
        rebuildWidgets();
    }

    private void setPos(final double x, final double y, final double z) {
        if (this.draft == null) {
            return;
        }
        this.draft = this.draft.toBuilder().pos(x, y, z).build();
        preview();
    }

    private void placeAtPlayer(final boolean atView) {
        final Minecraft mc = Minecraft.getInstance();
        if (this.draft == null || mc.player == null || mc.level == null) {
            return;
        }
        final Vec3 pos = atView
                ? mc.player.getEyePosition(1.0f).add(mc.player.getViewVector(1.0f).scale(3.0))
                : mc.player.position().add(0.0, 1.0, 0.0);
        applyWorldPlacement(pos);
    }

    private void applyWorldPlacement(final Vec3 world) {
        final Minecraft mc = Minecraft.getInstance();
        if (this.draft == null || mc.level == null) {
            return;
        }
        if (this.draft.anchorType() == LightAnchorType.VS_SHIP && this.draft.shipId() >= 0L) {
            final ClientShip cs = ClientLightManager.findClientShip(mc.level, this.draft.shipId(), this.draft.x(), this.draft.y(), this.draft.z());
            if (cs != null) {
                final Vector3d local = new Vector3d();
                cs.getRenderTransform().getWorldToShip().transformPosition(world.x, world.y, world.z, local);
                this.draft = this.draft.toBuilder().pos(local.x, local.y, local.z).build();
                preview();
                rebuildWidgets();
                return;
            }
        }
        this.draft = this.draft.toBuilder().pos(world.x, world.y, world.z).build();
        preview();
        rebuildWidgets();
    }

    private void aimAtView() {
        final Minecraft mc = Minecraft.getInstance();
        if (this.draft == null || mc.player == null) {
            return;
        }
        this.draft = this.draft.toBuilder().yaw(mc.player.getYRot()).pitch(mc.player.getXRot()).build();
        preview();
        rebuildWidgets();
    }

    @Nullable
    private String aimedEntityUuid() {
        final Minecraft mc = Minecraft.getInstance();
        if (mc.player == null || mc.level == null) {
            return null;
        }
        final HitResult hit = mc.player.pick(24.0, 0.0f, false);
        if (hit instanceof net.minecraft.world.phys.EntityHitResult ehr && ehr.getEntity() != null) {
            return ehr.getEntity().getUUID().toString();
        }
        return null;
    }

    private int dropdownVisibleRows(final int count) {
        final int fit = (this.height - FOOTER_H - HEADER_H - 8) / DROPDOWN_ROW_H;
        return Math.min(count, Math.max(3, Math.min(DROPDOWN_MAX_ROWS, fit)));
    }

    private boolean isMouseOverDropdown(final double mouseX, final double mouseY) {
        if (this.openDropdown == DropdownKind.NONE || this.draft == null || this.panelCollapsed || this.activeTab != TAB_LIGHT) {
            return false;
        }
        final int count = this.openDropdown == DropdownKind.SHAPE
                ? LightShape.values().length : LightAnimation.values().length;
        final int visibleRows = dropdownVisibleRows(count);
        final int boxH = visibleRows * DROPDOWN_ROW_H + 4;
        return mouseX >= this.dropdownX && mouseX <= this.dropdownX + this.dropdownW
                && mouseY >= this.dropdownY && mouseY <= this.dropdownY + boxH;
    }

    private void toggleDropdown(final DropdownKind kind, final int x, final int y, final int w) {
        if (this.openDropdown == kind) {
            this.openDropdown = DropdownKind.NONE;
            return;
        }
        this.openDropdown = kind;
        this.dropdownW = Math.max(112, w);
        this.dropdownX = Mth.clamp(x, 4, Math.max(4, this.width - this.dropdownW - 4));
        final int itemCount = kind == DropdownKind.SHAPE ? LightShape.values().length : LightAnimation.values().length;
        final int visibleRows = dropdownVisibleRows(itemCount);
        final int boxH = visibleRows * DROPDOWN_ROW_H + 4;
        int dy = y;
        if (dy + boxH > this.height - FOOTER_H - 4) {
            dy = Math.max(HEADER_H, this.height - FOOTER_H - 4 - boxH);
        }
        this.dropdownY = dy;
        // Auto-scroll to show the currently selected item
        int curIdx = 0;
        if (this.draft != null) {
            curIdx = kind == DropdownKind.SHAPE
                    ? this.draft.shape().ordinal()
                    : LightAnimation.byName(this.draft.animPreset()).ordinal();
        }
        final int maxScroll = Math.max(0, itemCount - visibleRows);
        this.dropdownScroll = Mth.clamp(curIdx - visibleRows / 2, 0, maxScroll);
    }

    private void renderDropdown(final GuiGraphics g, final int mouseX, final int mouseY) {
        if (this.openDropdown == DropdownKind.NONE || this.draft == null || this.panelCollapsed || this.activeTab != TAB_LIGHT) {
            return;
        }
        final boolean isShape = this.openDropdown == DropdownKind.SHAPE;
        final LightShape[] shapes = isShape ? LightShape.values() : null;
        final LightAnimation[] anims = isShape ? null : LightAnimation.values();
        final int count = isShape ? shapes.length : anims.length;
        final int visibleRows = dropdownVisibleRows(count);
        final int boxH = visibleRows * DROPDOWN_ROW_H + 4;
        final int x0 = this.dropdownX;
        final int y0 = this.dropdownY;
        final int x1 = x0 + this.dropdownW;
        final int y1 = y0 + boxH;

        // Solid dark backdrop + border (rendered on top of everything)
        g.pose().pushPose();
        g.pose().translate(0.0f, 0.0f, 300.0f);
        g.fill(x0 - 1, y0 - 1, x1 + 1, y1 + 1, 0xFF5A6572);
        g.fill(x0, y0, x1, y1, 0xF512161C);

        final int curIdx = isShape
                ? this.draft.shape().ordinal()
                : LightAnimation.byName(this.draft.animPreset()).ordinal();
        final int maxScroll = Math.max(0, count - visibleRows);
        this.dropdownScroll = Mth.clamp(this.dropdownScroll, 0, maxScroll);

        for (int i = 0; i < visibleRows; i++) {
            final int idx = this.dropdownScroll + i;
            if (idx >= count) {
                break;
            }
            final int ry = y0 + 2 + i * DROPDOWN_ROW_H;
            final boolean hovered = mouseX >= x0 + 1 && mouseX < x1 - 5 && mouseY >= ry && mouseY < ry + DROPDOWN_ROW_H;
            final boolean selected = idx == curIdx;
            if (selected) {
                g.fill(x0 + 1, ry, x1 - 5, ry + DROPDOWN_ROW_H, 0xCC2A4D70);
            } else if (hovered) {
                g.fill(x0 + 1, ry, x1 - 5, ry + DROPDOWN_ROW_H, 0x8836404C);
            }
            final String name = isShape ? shapes[idx].serializedName() : anims[idx].serializedName();
            final boolean special = isShape ? shapes[idx].isAnimated() : anims[idx].usesSecondaryColor();
            final int color = selected ? 0xFFFFFF55 : (special ? 0xFFFFD866 : 0xFFE2E8F0);
            g.drawString(this.font, name, x0 + 5, ry + 3, color, false);
        }

        // Compact scrollbar indicator when list scrolls
        if (maxScroll > 0) {
            final int trackH = visibleRows * DROPDOWN_ROW_H;
            final int thumbH = Math.max(12, trackH * visibleRows / count);
            final int thumbY = y0 + 2 + (trackH - thumbH) * this.dropdownScroll / maxScroll;
            g.fill(x1 - 4, y0 + 2, x1 - 1, y0 + 2 + trackH, 0xFF1D222A);
            g.fill(x1 - 4, thumbY, x1 - 1, thumbY + thumbH, 0xFF6B7B8C);
        }
        g.pose().popPose();
    }

    private boolean handleDropdownClick(final double mouseX, final double mouseY, final int button) {
        if (this.openDropdown == DropdownKind.NONE || this.draft == null || this.panelCollapsed || this.activeTab != TAB_LIGHT) {
            this.openDropdown = DropdownKind.NONE;
            return false;
        }
        final boolean isShape = this.openDropdown == DropdownKind.SHAPE;
        final int count = isShape ? LightShape.values().length : LightAnimation.values().length;
        final int visibleRows = dropdownVisibleRows(count);
        final int boxH = visibleRows * DROPDOWN_ROW_H + 4;
        final boolean inside = mouseX >= this.dropdownX && mouseX <= this.dropdownX + this.dropdownW
                && mouseY >= this.dropdownY && mouseY <= this.dropdownY + boxH;
        if (!inside) {
            // B6: consume the dismiss click so it neither re-opens the toggle button nor clicks through
            this.openDropdown = DropdownKind.NONE;
            return true;
        }
        if (button == 0 && mouseY >= this.dropdownY + 2) {
            final int row = (int) ((mouseY - (this.dropdownY + 2)) / DROPDOWN_ROW_H);
            final int idx = this.dropdownScroll + row;
            if (row >= 0 && row < visibleRows && idx >= 0 && idx < count) {
                if (isShape) {
                    final LightShape pickedShape = LightShape.values()[idx];
                    final LightData.Builder sb = this.draft.toBuilder().applyShapePreset(pickedShape);
                    if (isFlashlightMode()) {
                        sb.seeThrough(this.draft.seeThrough());
                    }
                    this.draft = sb.build();
                } else {
                    final LightAnimation picked = LightAnimation.values()[idx];
                    this.draft = this.draft.toBuilder()
                            .animPreset(picked == LightAnimation.NONE ? "" : picked.serializedName())
                            .build();
                }
                this.openDropdown = DropdownKind.NONE;
                preview();
                rebuildWidgets();
            }
        }
        return true;
    }

    private void cycleShape(final int dir) {
        if (this.draft == null) {
            return;
        }
        final LightShape[] shapes = LightShape.values();
        final int idx = (this.draft.shape().ordinal() + dir + shapes.length) % shapes.length;
        final LightData.Builder sb = this.draft.toBuilder().applyShapePreset(shapes[idx]);
        if (isFlashlightMode()) {
            sb.seeThrough(this.draft.seeThrough());
        }
        this.draft = sb.build();
        preview();
        rebuildWidgets();
    }

    private void cycleAnim(final int dir) {
        if (this.draft == null) {
            return;
        }
        final LightAnimation[] presets = LightAnimation.values();
        final LightAnimation cur = LightAnimation.byName(this.draft.animPreset());
        final int idx = (cur.ordinal() + dir + presets.length) % presets.length;
        final String name = presets[idx] == LightAnimation.NONE ? "" : presets[idx].serializedName();
        this.draft = this.draft.toBuilder().animPreset(name).build();
        preview();
        rebuildWidgets();
    }

    private void createNewLight() {
        final Minecraft mc = Minecraft.getInstance();
        final LocalPlayer player = mc.player;
        final ClientLevel level = mc.level;
        if (!this.canEdit || player == null || level == null) {
            return;
        }
        String id = null;
        for (int n = 1; n <= 9999; n++) {
            final String cand = "light_" + n;
            if (ClientLightManager.getLight(cand) == null) {
                id = cand;
                break;
            }
        }
        if (id == null) {
            return; // S14: never silently overwrite an existing light when the id space is exhausted
        }
        final LightData.Builder b = LightData.builder(id, level.dimension().location().toString())
                .applyShapePreset(LightShape.SPHERE)
                .yaw(player.getYRot())
                .pitch(player.getXRot());
        final HitResult hit = player.pick(12.0, 0.0f, false);
        Vec3 world = player.getEyePosition(1.0f).add(player.getViewVector(1.0f).scale(3.0));
        BlockPos blockPos = null;
        if (hit instanceof BlockHitResult bhr && hit.getType() == HitResult.Type.BLOCK) {
            blockPos = bhr.getBlockPos();
            world = bhr.getLocation().add(bhr.getDirection().getStepX() * 0.15,
                    bhr.getDirection().getStepY() * 0.15, bhr.getDirection().getStepZ() * 0.15);
        }
        if (blockPos != null) {
            final Optional<Ship> shipOpt = VsBridge.getShipAt(level, blockPos);
            if (shipOpt.isPresent() && shipOpt.get() instanceof ClientShip cs) {
                final Vector3d local = new Vector3d();
                cs.getRenderTransform().getWorldToShip().transformPosition(world.x, world.y, world.z, local);
                b.anchorType(LightAnchorType.VS_SHIP).shipId(cs.getId()).pos(local.x, local.y, local.z);
            } else {
                b.pos(world.x, world.y, world.z);
            }
        } else {
            b.pos(world.x, world.y, world.z);
        }
        final LightData created = b.build();
        stopEditingKeyframeSilent();
        LightNetwork.sendToServer(new C2SLightEditPacket(C2SLightEditPacket.ACTION_UPSERT, created, created.id()));
        ClientLightManager.onUpsert(created);
        LightHistoryManager.record(LightHistoryManager.ActionType.CREATE, created.id(), null, created);
        this.draft = created;
        this.beforeSnapshot = created;
        this.selectedId = created.id();
        lastSelectedId = created.id();
        this.activeTab = TAB_LIGHT;
        this.gizmo.resetInterpolation();
        rebuildWidgets();
    }

    private void pasteFromClipboard() {
        final Minecraft mc = Minecraft.getInstance();
        if (!this.canEdit || mc.level == null) {
            return;
        }
        final String text = mc.keyboardHandler.getClipboard();
        if (text == null || text.isBlank()) {
            return;
        }
        final String capped = text.length() > 32000 ? text.substring(0, 32000) : text;
        final List<LightData> parsed = LightPasteParser.parse(capped, mc.level.dimension().location().toString());
        if (parsed.isEmpty()) {
            return;
        }
        if (isFlashlightMode()) {
            final LightData src = parsed.get(0);
            final LightData base = this.draft != null ? this.draft : FlashlightItem.defaultLightData();
            this.draft = LightClipboard.Entry.from(src).applyTo(base.toBuilder())
                    .id("flashlight")
                    .anchorType(LightAnchorType.FLASHLIGHT)
                    .rotation(src.yaw(), src.pitch(), src.roll())
                    .pivot(src.pivotX(), src.pivotY(), src.pivotZ())
                    .offset(src.offsetX(), src.offsetY(), src.offsetZ())
                    .cameraDelay(src.cameraDelay())
                    .visibleFirstPerson(src.visibleFirstPerson())
                    .enabled(src.enabled())
                    .build();
            this.activeTab = TAB_LIGHT;
            preview();
            rebuildWidgets();
            return;
        }
        // W2: single bulk packet; server parses & upserts atomically.
        LightNetwork.sendToServer(new C2SLightEditPacket(C2SLightEditPacket.ACTION_PASTE, null, "", capped));
        LightData last = null;
        for (final LightData l : parsed) {
            final LightData before = ClientLightManager.getLight(l.id());
            ClientLightManager.onUpsert(l);
            LightHistoryManager.record(LightHistoryManager.ActionType.PASTE, l.id(), before, l);
            last = l;
        }
        if (last != null) {
            stopEditingKeyframeSilent();
            this.draft = last;
            this.beforeSnapshot = last;
            this.selectedId = last.id();
            lastSelectedId = last.id();
            this.activeTab = TAB_LIGHT;
            rebuildWidgets();
        }
    }

    private void onDeleteClicked() {
        if (this.draft == null || !this.canEdit) {
            return;
        }
        performDelete(this.draft);
    }

    private void performDelete(final LightData target) {
        final String delId = target.id();
        LightNetwork.sendToServer(new C2SLightEditPacket(C2SLightEditPacket.ACTION_REMOVE, null, delId));
        ClientLightManager.onRemove(delId);
        LightHistoryManager.record(LightHistoryManager.ActionType.DELETE, delId, target, null);
        if (delId.equalsIgnoreCase(lastSelectedId)) {
            lastSelectedId = "";
        }
        if (this.draft != null && this.draft.id().equals(delId)) {
            stopEditingKeyframeSilent();
            this.draft = null;
            this.beforeSnapshot = null;
            this.selectedId = "";
        }
        this.confirmDelete = false;
        this.pendingDeleteId = "";
        rebuildWidgets();
    }

    private void selectLight(final LightData data) {
        stopEditingKeyframeSilent();
        final LightData live = ClientLightManager.getLight(data.id());
        this.draft = live != null ? live : data;
        this.beforeSnapshot = this.draft;
        this.selectedId = this.draft.id();
        lastSelectedId = this.selectedId;
        this.openDropdown = DropdownKind.NONE;
        this.confirmDelete = false;
        this.dirty = false;
        this.activeTab = TAB_LIGHT;
        this.gizmo.resetInterpolation();
        rebuildWidgets();
    }

    // ------------------------------------------------------------------
    // Keyframe timeline actions
    // ------------------------------------------------------------------

    private void addKeyframeFromDraft() {
        if (this.draft == null || !this.canEdit) {
            return;
        }
        final List<LightKeyframe> next = new ArrayList<>(this.draft.keyframes());
        if (next.size() >= LightKeyframe.MAX_KEYFRAMES) {
            return;
        }
        next.add(LightKeyframe.fromLight(this.draft, LightKeyframe.DEFAULT_DURATION_TICKS, "smooth"));
        this.draft = this.draft.toBuilder().keyframes(next).build();
        // Keep the user in edit mode on the newly added keyframe if it's the first one, else play immediately
        if (next.size() == 1) {
            this.editingKeyframeIdx = 0;
            ClientLightManager.setPausedKeyframeLight(this.draft.id());
        } else {
            stopEditingKeyframeSilent();
        }
        preview();
        commitSave(LightHistoryManager.ActionType.MODIFY);
        rebuildWidgets();
    }

    private void beginEditingKeyframe(final int idx) {
        if (this.draft == null) {
            return;
        }
        final List<LightKeyframe> kfs = this.draft.keyframes();
        if (idx < 0 || idx >= kfs.size()) {
            return;
        }
        if (this.editingKeyframeIdx == idx) {
            stopEditingKeyframe();
            return;
        }
        this.keyframeEditRollback = null;
        this.keyframeManualPause = false;
        this.pendingKeyframeUiRefresh = false;
        this.editingKeyframeIdx = idx;
        ClientLightManager.setPausedKeyframeLight(this.draft.id());
        this.draft = this.draft.toBuilder().applyKeyframe(kfs.get(idx)).build();
        preview();
        this.gizmo.resetInterpolation();
        rebuildWidgets();
    }

    private void overwriteEditingKeyframe() {
        if (this.draft == null || !this.canEdit) {
            return;
        }
        final List<LightKeyframe> kfs = new ArrayList<>(this.draft.keyframes());
        if (this.editingKeyframeIdx < 0 || this.editingKeyframeIdx >= kfs.size()) {
            return;
        }
        final LightKeyframe prev = kfs.get(this.editingKeyframeIdx);
        kfs.set(this.editingKeyframeIdx, LightKeyframe.fromLight(this.draft, prev.durationTicks(), prev.easing()));
        this.draft = this.draft.toBuilder().keyframes(kfs).build();
        preview();
        commitSave(LightHistoryManager.ActionType.MODIFY);
        rebuildWidgets();
    }

    private void stopEditingKeyframe() {
        stopEditingKeyframeSilent();
        rebuildWidgets();
    }

    private void stopEditingKeyframeSilent() {
        this.editingKeyframeIdx = -1;
        this.keyframeManualPause = false;
        this.keyframeEditRollback = null;
        this.pendingKeyframeUiRefresh = false;
        ClientLightManager.setPausedKeyframeLight(null);
    }

    private void toggleKeyframePause() {
        if (this.draft == null || this.draft.keyframes().isEmpty()) {
            return;
        }
        if (this.keyframeEditRollback != null) {
            revertKeyframeEdit();
            return;
        }
        if (this.editingKeyframeIdx >= 0 || this.keyframeManualPause) {
            this.editingKeyframeIdx = -1;
            this.keyframeManualPause = false;
            this.pendingKeyframeUiRefresh = false;
            ClientLightManager.setPausedKeyframeLight(null);
        } else {
            this.keyframeManualPause = true;
            ClientLightManager.setPausedKeyframeLight(this.draft.id());
        }
        rebuildWidgets();
    }

    /**
     * Propagates every property changed since {@link #keyframeEditRollback} across all keyframes
     * (position/rotation as delta offsets, visual properties as updated values), commits to server
     * with full undo history, and resumes playback.
     */
    private void applyPendingEditToAllKeyframes() {
        if (this.draft == null || !this.canEdit || this.keyframeEditRollback == null) {
            return;
        }
        final LightData base = this.keyframeEditRollback;
        final LightData cur = this.draft;
        final List<LightKeyframe> src = cur.keyframes();
        if (src.isEmpty()) {
            stopEditingKeyframe();
            return;
        }
        final double dx = cur.x() - base.x();
        final double dy = cur.y() - base.y();
        final double dz = cur.z() - base.z();
        final float dYaw = cur.yaw() - base.yaw();
        final float dPitch = cur.pitch() - base.pitch();
        final float dRoll = cur.roll() - base.roll();
        final boolean chColor = !cur.color().equals(base.color());
        final boolean chRad = Math.abs(cur.radius() - base.radius()) > 1e-4f;
        final boolean chDist = Math.abs(cur.distance() - base.distance()) > 1e-4f;
        final boolean chInt = Math.abs(cur.intensity() - base.intensity()) > 1e-4f;
        final boolean chAtmo = Math.abs(cur.atmosphere() - base.atmosphere()) > 1e-4f;
        final boolean chLum = Math.abs(cur.luminosity() - base.luminosity()) > 1e-4f;
        final boolean chSx = Math.abs(cur.stretchX() - base.stretchX()) > 1e-4f;
        final boolean chSy = Math.abs(cur.stretchY() - base.stretchY()) > 1e-4f;
        final boolean chSz = Math.abs(cur.stretchZ() - base.stretchZ()) > 1e-4f;
        final boolean chAng = Math.abs(cur.angle() - base.angle()) > 1e-4f;

        final List<LightKeyframe> updated = new ArrayList<>(src.size());
        for (final LightKeyframe k : src) {
            updated.add(new LightKeyframe(
                    k.durationTicks(),
                    k.easing(),
                    k.x() + dx, k.y() + dy, k.z() + dz,
                    Mth.wrapDegrees(k.yaw() + dYaw),
                    Mth.clamp(k.pitch() + dPitch, -180.0f, 180.0f),
                    Mth.wrapDegrees(k.roll() + dRoll),
                    chColor ? cur.color() : k.color(),
                    chRad ? cur.radius() : k.radius(),
                    chDist ? cur.distance() : k.distance(),
                    chInt ? cur.intensity() : k.intensity(),
                    chAtmo ? cur.atmosphere() : k.atmosphere(),
                    chLum ? cur.luminosity() : k.luminosity(),
                    chSx ? cur.stretchX() : k.stretchX(),
                    chSy ? cur.stretchY() : k.stretchY(),
                    chSz ? cur.stretchZ() : k.stretchZ(),
                    chAng ? cur.angle() : k.angle()
            ).sanitized());
        }
        this.beforeSnapshot = base;
        this.draft = cur.toBuilder().keyframes(updated).build();
        stopEditingKeyframeSilent();
        commitSave(LightHistoryManager.ActionType.MODIFY);
        rebuildWidgets();
    }

    /** Reverts unapplied free edits made while keyframes existed and resumes playback immediately. */
    private void revertKeyframeEdit() {
        if (this.keyframeEditRollback == null) {
            return;
        }
        final LightData restored = this.keyframeEditRollback;
        stopEditingKeyframeSilent();
        this.draft = restored;
        this.beforeSnapshot = restored;
        this.dirty = false;
        ClientLightManager.onUpsert(restored);
        if (this.canEdit) {
            // W2: keep server synchronized if an intermediate save happened during free-edit
            LightNetwork.sendToServer(new C2SLightEditPacket(C2SLightEditPacket.ACTION_UPSERT, restored, restored.id()));
        }
        this.gizmo.resetInterpolation();
        rebuildWidgets();
    }

    private void refreshColorSlotControls() {
        if (this.slot1Btn != null) {
            this.slot1Btn.setMessage(Component.translatable("gui.frontmine.light.editor.color1")
                    .withStyle(!this.editingColor2 ? ChatFormatting.YELLOW : ChatFormatting.GRAY));
        }
        if (this.slot2Btn != null) {
            this.slot2Btn.setMessage(Component.translatable("gui.frontmine.light.editor.color2")
                    .withStyle(this.editingColor2 ? ChatFormatting.YELLOW : ChatFormatting.GRAY));
        }
        if (this.clearC2Btn != null) {
            this.clearC2Btn.active = this.canEdit && this.draft != null && !this.draft.color2().isEmpty();
        }
    }

    private void toggleKeyframeLoop() {
        if (this.draft == null || !this.canEdit) {
            return;
        }
        this.draft = this.draft.toBuilder().keyframeLoop(!this.draft.keyframeLoop()).build();
        preview();
        commitSave(LightHistoryManager.ActionType.MODIFY);
        rebuildWidgets();
    }

    private void cycleKeyframeEasing(final int idx) {
        if (this.draft == null || !this.canEdit) {
            return;
        }
        final List<LightKeyframe> kfs = new ArrayList<>(this.draft.keyframes());
        if (idx < 0 || idx >= kfs.size()) {
            return;
        }
        final LightKeyframe cur = kfs.get(idx);
        kfs.set(idx, cur.withEasing(LightKeyframe.nextEasing(cur.easing())));
        this.draft = this.draft.toBuilder().keyframes(kfs).build();
        preview();
        commitSave(LightHistoryManager.ActionType.MODIFY);
        rebuildWidgets();
    }

    private void adjustKeyframeDuration(final int idx, final int dir) {
        if (this.draft == null || !this.canEdit) {
            return;
        }
        final List<LightKeyframe> kfs = new ArrayList<>(this.draft.keyframes());
        if (idx < 0 || idx >= kfs.size()) {
            return;
        }
        final int step = Screen.hasShiftDown() ? 1 : (Screen.hasControlDown() ? 20 : 10);
        final LightKeyframe cur = kfs.get(idx);
        kfs.set(idx, cur.withDuration(Mth.clamp(cur.durationTicks() + dir * step, 1, 2400)));
        this.draft = this.draft.toBuilder().keyframes(kfs).build();
        preview();
        commitSave(LightHistoryManager.ActionType.MODIFY);
        rebuildWidgets();
    }

    private void removeKeyframe(final int idx) {
        if (this.draft == null || !this.canEdit) {
            return;
        }
        final List<LightKeyframe> kfs = new ArrayList<>(this.draft.keyframes());
        if (idx < 0 || idx >= kfs.size()) {
            return;
        }
        kfs.remove(idx);
        if (this.editingKeyframeIdx == idx || kfs.isEmpty()) {
            stopEditingKeyframeSilent();
        } else if (this.editingKeyframeIdx > idx) {
            this.editingKeyframeIdx--;
        }
        this.draft = this.draft.toBuilder().keyframes(kfs).build();
        preview();
        commitSave(LightHistoryManager.ActionType.MODIFY);
        rebuildWidgets();
    }

    private void clearKeyframes() {
        if (this.draft == null || !this.canEdit) {
            return;
        }
        stopEditingKeyframeSilent();
        this.draft = this.draft.toBuilder().keyframes(List.of()).build();
        preview();
        commitSave(LightHistoryManager.ActionType.MODIFY);
        rebuildWidgets();
    }

    private static String shortEasing(final String easing) {
        if (easing == null) {
            return "sm";
        }
        return switch (easing) {
            case "linear" -> "lin";
            case "ease_in" -> "in";
            case "ease_out" -> "out";
            case "bounce" -> "bnc";
            case "step" -> "stp";
            default -> "sm";
        };
    }

    /** Used by {@link GizmoMovementFreeze} to feed native interpolated movement input while editor is open. */
    public boolean allowsPlayerMovement() {
        return !(this.getFocused() instanceof EditBox) && !this.gizmo.isDragging() && !this.resizingPanel;
    }

    private void rebuildLightList() {
        if (this.lightList == null) {
            return;
        }
        this.lightList.clearRows();
        if (isFlashlightMode()) {
            if (this.draft != null) {
                this.lightList.addRow(new LightRow(this.draft));
            }
            return;
        }
        final String q = this.searchText.toLowerCase(Locale.ROOT);
        for (final LightData l : ClientLightManager.allLights()) {
            if (!q.isBlank() && !l.id().toLowerCase(Locale.ROOT).contains(q)
                    && !l.group().toLowerCase(Locale.ROOT).contains(q)
                    && !l.shape().serializedName().contains(q)) {
                continue;
            }
            this.lightList.addRow(new LightRow(l));
        }
    }

    private void updateCommandPreview() {
        if (this.commandBox != null && this.draft != null) {
            this.commandBox.setValue(LightPasteParser.toCommand(this.draft));
        }
    }

    private Component qualityLabel() {
        final LightQuality q = LightQuality.fromIndex(PhysModClientConfig.getLightsQualityIndex());
        return Component.literal(q.name().substring(0, 1) + ":" + (PhysModClientConfig.isLightsEnabled() ? "ON" : "OFF"));
    }

    private static int parseHexOrNamed(final String color) {
        final float[] rgb = LightColors.parseRgb(color, 0.0);
        if (rgb != null && rgb.length >= 3) {
            final int r = Mth.clamp(Math.round(rgb[0] * 255.0f), 0, 255);
            final int g = Mth.clamp(Math.round(rgb[1] * 255.0f), 0, 255);
            final int b = Mth.clamp(Math.round(rgb[2] * 255.0f), 0, 255);
            return (r << 16) | (g << 8) | b;
        }
        return 0xFFFFFF;
    }

    // ------------------------------------------------------------------
    // Tick / input / render
    // ------------------------------------------------------------------

    @Override
    public void tick() {
        super.tick();
        for (final EditBox box : this.activeEditBoxes) {
            box.tick();
        }
        if (this.minecraft != null && !EditorPermissions.canUseEditor(this.minecraft.player)) {
            ClientFlashlightLights.clearEditorPreview();
            this.minecraft.setScreen(null);
            return;
        }
        if (isFlashlightMode() && this.minecraft != null) {
            final LocalPlayer p = this.minecraft.player;
            if (p == null || !(p.getItemInHand(this.editingFlashlightHand).getItem() instanceof FlashlightItem)) {
                ClientFlashlightLights.clearEditorPreview();
                this.minecraft.setScreen(null);
            }
        }
    }

    @Override
    public boolean mouseClicked(final double mouseX, final double mouseY, final int button) {
        if (this.openDropdown != DropdownKind.NONE && handleDropdownClick(mouseX, mouseY, button)) {
            return true;
        }
        // Panel resize grip
        if (!this.panelCollapsed && button == 0) {
            final int gripX = this.panelRight ? panelX() : panelX() + this.panelWidth;
            if (Math.abs(mouseX - gripX) <= 3 && mouseY > HEADER_H && mouseY < this.height - FOOTER_H) {
                this.resizingPanel = true;
                return true;
            }
        }
        if (super.mouseClicked(mouseX, mouseY, button)) {
            if (this.getFocused() == this.color2Box && !this.editingColor2) {
                this.editingColor2 = true;
                if (this.colorWheel != null && this.draft != null && !this.draft.color2().isEmpty()) {
                    this.colorWheel.setFromRgb(parseHexOrNamed(this.draft.color2()));
                }
                refreshColorSlotControls();
            } else if (this.getFocused() == this.colorHexBox && this.editingColor2) {
                this.editingColor2 = false;
                if (this.colorWheel != null && this.draft != null) {
                    this.colorWheel.setFromRgb(parseHexOrNamed(this.draft.color()));
                }
                refreshColorSlotControls();
            }
            return true;
        }
        if (this.panelCollapsed && button == 0 && mouseY < 20) {
            final boolean nearEdge = this.panelRight ? mouseX > this.width - 96 : mouseX < 96;
            if (nearEdge) {
                this.panelCollapsed = false;
                rebuildWidgets();
                return true;
            }
        }
        final boolean overPanel = !this.panelCollapsed
                && mouseX >= panelX() && mouseX <= panelX() + this.panelWidth
                && mouseY < this.height - FOOTER_H;
        if (overPanel) {
            return false;
        }
        if (button == 1) {
            this.rmbLook = true;
            this.lastRmbX = mouseX;
            this.lastRmbY = mouseY;
            return true;
        }
        if (button == 0 && !isFlashlightMode() && this.draft != null && this.activeTab == TAB_LIGHT) {
            if (this.gizmo.mouseClicked(mouseX, mouseY, button)) {
                this.beforeSnapshot = this.draft;
                this.setDragging(true);
                return true;
            }
            // Click a projected ID badge to select another light
            for (final LabelPick pick : this.labelPicks) {
                if (mouseX >= pick.x() && mouseX <= pick.x() + pick.w() && mouseY >= pick.y() - 2 && mouseY <= pick.y() + 10) {
                    final LightData l = ClientLightManager.getLight(pick.id());
                    if (l != null) {
                        selectLight(l);
                    }
                    return true;
                }
            }
        }
        return false;
    }

    @Override
    public boolean mouseDragged(final double mouseX, final double mouseY, final int button,
                                final double dragX, final double dragY) {
        if (this.resizingPanel && button == 0) {
            final int newW = this.panelRight ? (int) (this.width - mouseX) : (int) mouseX;
            this.panelWidth = Mth.clamp(newW, MIN_PANEL_W, MAX_PANEL_W);
            rebuildWidgets();
            return true;
        }
        if (button == 1 && this.rmbLook && this.minecraft != null && this.minecraft.player != null) {
            final double dx = mouseX - this.lastRmbX;
            final double dy = mouseY - this.lastRmbY;
            this.lastRmbX = mouseX;
            this.lastRmbY = mouseY;
            this.minecraft.player.turn(dx * 2.5, dy * 2.5);
            return true;
        }
        if (button == 0 && this.colorWheel != null && this.colorWheel.isDraggingColor()) {
            return this.colorWheel.mouseDragged(mouseX, mouseY, button, dragX, dragY);
        }
        if (button == 0 && this.draggingSlider != null) {
            this.draggingSlider.mouseDragged(mouseX, mouseY, button, dragX, dragY);
            return true;
        }
        if (this.gizmo.isDragging() && this.gizmo.mouseDragged(mouseX, mouseY, button, dragX, dragY)) {
            return true;
        }
        return super.mouseDragged(mouseX, mouseY, button, dragX, dragY);
    }

    @Override
    public boolean mouseReleased(final double mouseX, final double mouseY, final int button) {
        if (this.resizingPanel && button == 0) {
            this.resizingPanel = false;
            return true;
        }
        if (button == 1 && this.rmbLook) {
            this.rmbLook = false;
            return true;
        }
        if (button == 0 && this.colorWheel != null && this.colorWheel.isDraggingColor()) {
            this.colorWheel.mouseReleased(mouseX, mouseY, button);
            flushPendingKeyframeUiRefresh();
            return true;
        }
        if (button == 0 && this.draggingSlider != null) {
            final NumericSlider s = this.draggingSlider;
            this.draggingSlider = null;
            s.onRelease(mouseX, mouseY);
            this.setDragging(false);
            flushPendingKeyframeUiRefresh();
            return true;
        }
        if (this.gizmo.mouseReleased(mouseX, mouseY, button)) {
            this.setDragging(false);
            flushPendingKeyframeUiRefresh();
            return true;
        }
        final boolean handled = super.mouseReleased(mouseX, mouseY, button);
        flushPendingKeyframeUiRefresh();
        return handled;
    }

    private void flushPendingKeyframeUiRefresh() {
        if (this.pendingKeyframeUiRefresh) {
            this.pendingKeyframeUiRefresh = false;
            rebuildWidgets();
        }
    }

    @Override
    public boolean mouseScrolled(final double mouseX, final double mouseY, final double delta) {
        if (this.openDropdown != DropdownKind.NONE) {
            if (this.draft == null || this.panelCollapsed || this.activeTab != TAB_LIGHT) {
                this.openDropdown = DropdownKind.NONE;
            } else {
                final int count = this.openDropdown == DropdownKind.SHAPE
                        ? LightShape.values().length : LightAnimation.values().length;
                final int visibleRows = dropdownVisibleRows(count);
                final int boxH = visibleRows * DROPDOWN_ROW_H + 4;
                if (mouseX >= this.dropdownX && mouseX <= this.dropdownX + this.dropdownW
                        && mouseY >= this.dropdownY && mouseY <= this.dropdownY + boxH) {
                    final int maxScroll = Math.max(0, count - visibleRows);
                    this.dropdownScroll = Mth.clamp(this.dropdownScroll - (int) Math.signum(delta) * 2, 0, maxScroll);
                    return true;
                }
                this.openDropdown = DropdownKind.NONE;
            }
        }
        final boolean overPanel = !this.panelCollapsed
                && mouseX >= panelX() && mouseX <= panelX() + this.panelWidth;
        if (overPanel && this.activeTab == TAB_LIGHT) {
            final int maxScroll = Math.max(0, this.contentHeight - (this.height - FOOTER_H - HEADER_H));
            this.scrollOffset = Mth.clamp(this.scrollOffset - (int) (delta * 14), 0, maxScroll);
            rebuildWidgets();
            return true;
        }
        return super.mouseScrolled(mouseX, mouseY, delta);
    }

    @Override
    public boolean keyPressed(final int keyCode, final int scanCode, final int modifiers) {
        if (keyCode == InputConstants.KEY_ESCAPE && this.openDropdown != DropdownKind.NONE) {
            this.openDropdown = DropdownKind.NONE;
            return true;
        }
        final boolean ctrl = (modifiers & 2) != 0;
        final boolean shift = (modifiers & 1) != 0;
        if (ctrl && keyCode == InputConstants.KEY_S) {
            commitSave(LightHistoryManager.ActionType.MODIFY);
            return true;
        }
        if (!isFlashlightMode() && ctrl && keyCode == InputConstants.KEY_Z && !shift) {
            final String id = LightHistoryManager.undo();
            if (id != null) {
                stopEditingKeyframeSilent();
                this.selectedId = id;
                this.draft = null;
                rebuildWidgets();
            }
            return true;
        }
        if (!isFlashlightMode() && ((ctrl && keyCode == InputConstants.KEY_Y) || (ctrl && shift && keyCode == InputConstants.KEY_Z))) {
            final String id = LightHistoryManager.redo();
            if (id != null) {
                stopEditingKeyframeSilent();
                this.selectedId = id;
                this.draft = null;
                rebuildWidgets();
            }
            return true;
        }
        if (ClientLightSetup.KEY_LIGHT_EDITOR.matches(keyCode, scanCode) && !(this.getFocused() instanceof EditBox)) {
            onClose();
            return true;
        }
        return super.keyPressed(keyCode, scanCode, modifiers);
    }

    @Override
    public void onClose() {
        if (isFlashlightMode()) {
            ClientFlashlightLights.clearEditorPreview();
            GizmoMovementFreeze.release();
            super.onClose();
            return;
        }
        // B2: if user closed with unapplied free-edit over keyframes, cleanly restore the rollback
        // snapshot instead of committing half-edited base fields; otherwise commit BEFORE clearing
        // editingKeyframeIdx so single-keyframe edits are saved into keyframes[editingKeyframeIdx].
        if (this.keyframeEditRollback != null) {
            final LightData restored = this.keyframeEditRollback;
            this.draft = restored;
            this.dirty = false;
            ClientLightManager.onUpsert(restored);
        } else if (this.dirty && this.canEdit) {
            commitSave(LightHistoryManager.ActionType.MODIFY);
        }
        stopEditingKeyframeSilent();
        GizmoMovementFreeze.release();
        super.onClose();
    }

    @Override
    public void removed() {
        if (isFlashlightMode()) {
            ClientFlashlightLights.clearEditorPreview();
        }
        stopEditingKeyframeSilent();
        GizmoMovementFreeze.release();
        super.removed();
    }

    @Override
    public void render(final GuiGraphics graphics, final int mouseX, final int mouseY, final float partialTick) {
        this.labelPicks.clear();
        // Live world gizmo + ID badges (world area only; skipped in held-flashlight mode)
        if (!isFlashlightMode() && this.draft != null && this.activeTab == TAB_LIGHT && this.minecraft != null && this.minecraft.level != null) {
            final ClientLevel level = this.minecraft.level;
            for (final LightData l : ClientLightManager.allLights()) {
                final Vec3 pos = ClientLightManager.resolveWorldPos(level, l, partialTick);
                final Vector3f pr = ClientGizmoHook.project(pos, this.width, this.height);
                if (pr == null || pr.x < worldLeft() || pr.x > worldRight()) {
                    continue;
                }
                final boolean sel = l.id().equals(this.selectedId);
                final String label = (l.enabled() ? "" : "⏸ ") + l.id();
                final int lw = this.font.width(label) + 6;
                final int lx = Math.round(pr.x) - lw / 2;
                final int ly = Math.round(pr.y) - 22;
                graphics.fill(lx, ly, lx + lw, ly + 11, sel ? 0xCC3A3410 : 0x99101418);
                graphics.drawString(this.font, label, lx + 3, ly + 2, sel ? 0xFFFFE08A : 0xFFCFD6DD, false);
                this.labelPicks.add(new LabelPick(l.id(), lx, ly, lw));
            }
            this.gizmo.render(graphics, this.width, this.height, mouseX, mouseY);
        }

        // Docked panel
        if (!this.panelCollapsed) {
            final int px = panelX();
            graphics.fill(px, 0, px + this.panelWidth, this.height - FOOTER_H, 0xE6161A20);
            final int edge = this.panelRight ? px : px + this.panelWidth - 1;
            graphics.fill(edge, 0, edge + 1, this.height - FOOTER_H, 0xFF3A4148);
            graphics.drawString(this.font, this.title, px + 6, 7, 0xFFFFFFFF, false);
            // Section headers
            for (final SectionLabel sl : this.sectionLabels) {
                if (sl.y() >= HEADER_H - 10 && sl.y() < this.height - FOOTER_H - 8 && !sl.text().isEmpty()) {
                    graphics.drawString(this.font, sl.text(), px + 6, sl.y(), 0xFF8FA3B8, false);
                }
            }
        } else {
            graphics.drawString(this.font, Component.translatable("gui.frontmine.light.editor.expand"),
                    this.panelRight ? this.width - 90 : 6, 8, 0xFF9AA7B4, false);
        }

        // Footer bar
        graphics.fill(0, this.height - FOOTER_H, this.width, this.height, 0xE6101418);
        graphics.fill(0, this.height - FOOTER_H, this.width, this.height - FOOTER_H + 1, 0xFF3A4148);

        final boolean overDropdown = this.openDropdown != DropdownKind.NONE && isMouseOverDropdown(mouseX, mouseY);
        super.render(graphics, overDropdown ? -1 : mouseX, overDropdown ? -1 : mouseY, partialTick);

        if (this.draft == null && this.activeTab == TAB_LIGHT && !this.panelCollapsed) {
            graphics.drawWordWrap(this.font, Component.translatable("gui.frontmine.light.editor.empty"),
                    panelX() + 8, HEADER_H + 10, this.panelWidth - 16, 0xFFA0A0A0);
        }
        renderDropdown(graphics, mouseX, mouseY);
    }

    private static String fmt(final double v) {
        return String.format(Locale.ROOT, "%.2f", v);
    }

    // ------------------------------------------------------------------
    // WorldGizmo.Target
    // ------------------------------------------------------------------

    @Override
    public Vec3 getWorldPos() {
        final Minecraft mc = Minecraft.getInstance();
        if (this.draft != null && mc.level != null) {
            return ClientLightManager.resolveWorldPos(mc.level, this.draft, mc.getFrameTime());
        }
        return Vec3.ZERO;
    }

    @Override
    public float getYaw() {
        return this.draft != null ? this.draft.yaw() : 0.0f;
    }

    @Override
    public float getPitch() {
        return this.draft != null ? this.draft.pitch() : 0.0f;
    }

    @Override
    public float getRoll() {
        return this.draft != null ? this.draft.roll() : 0.0f;
    }

    @Override
    public float getScale() {
        return this.draft != null ? this.draft.radius() : 1.0f;
    }

    @Override
    public String getScaleLabel() {
        return String.format(Locale.ROOT, "R %.2f", getScale());
    }

    @Override
    @Nullable
    public Vec3 getAimDirection() {
        final Minecraft mc = Minecraft.getInstance();
        if (this.draft == null || mc.level == null || !this.draft.shape().usesDirection()) {
            return null;
        }
        return ClientLightManager.resolveWorldDirection(mc.level, this.draft, mc.getFrameTime());
    }

    @Override
    public void applyAimDirection(final Vec3 worldDir) {
        if (this.draft == null || worldDir.lengthSqr() < 1.0e-6) {
            return;
        }
        final Vec3 d = worldDir.normalize();
        this.draft = this.draft.toBuilder()
                .yaw((float) Math.toDegrees(Math.atan2(-d.x, d.z)))
                .pitch((float) Math.toDegrees(Math.asin(Mth.clamp(-d.y, -1.0, 1.0))))
                .build();
        preview();
    }

    @Override
    public boolean showStretchHandles() {
        return this.stretchEnabled;
    }

    @Override
    public Vec3 getStretch() {
        return this.draft != null ? new Vec3(this.draft.stretchX(), this.draft.stretchY(), this.draft.stretchZ()) : new Vec3(1, 1, 1);
    }

    @Override
    public Vec3 getPivotOffset() {
        return this.draft != null ? new Vec3(this.draft.pivotX(), this.draft.pivotY(), this.draft.pivotZ()) : Vec3.ZERO;
    }

    @Override
    public void applyStretchDelta(final int axis, final float delta) {
        if (this.draft == null) {
            return;
        }
        final float sx = axis == 0 ? this.draft.stretchX() + delta : this.draft.stretchX();
        final float sy = axis == 1 ? this.draft.stretchY() + delta : this.draft.stretchY();
        final float sz = axis == 2 ? this.draft.stretchZ() + delta : this.draft.stretchZ();
        this.draft = this.draft.toBuilder().stretch(sx, sy, sz).build();
        preview();
    }

    @Override
    public void applyPivotDelta(final Vec3 worldDelta) {
        if (this.draft == null) {
            return;
        }
        this.draft = this.draft.toBuilder().pivot(
                this.draft.pivotX() + (float) worldDelta.x,
                this.draft.pivotY() + (float) worldDelta.y,
                this.draft.pivotZ() + (float) worldDelta.z).build();
        preview();
    }

    @Override
    public boolean showRollRing() {
        return this.gizmo.getMode() == WorldGizmo.Mode.ROTATE;
    }

    @Override
    public void applyMoveDelta(final Vec3 worldDelta) {
        if (this.draft == null || worldDelta == null) {
            return;
        }
        final Minecraft mc = Minecraft.getInstance();
        if (this.draft.anchorType() == LightAnchorType.FOLLOW || this.draft.anchorType() == LightAnchorType.FLASHLIGHT) {
            this.draft = this.draft.toBuilder().offset(
                    this.draft.offsetX() + worldDelta.x,
                    this.draft.offsetY() + worldDelta.y,
                    this.draft.offsetZ() + worldDelta.z).build();
            preview();
            return;
        }
        Vec3 delta = worldDelta;
        if (this.draft.anchorType() == LightAnchorType.VS_SHIP && this.draft.shipId() >= 0L && mc.level != null) {
            final ClientShip cs = ClientLightManager.findClientShip(mc.level, this.draft.shipId(), this.draft.x(), this.draft.y(), this.draft.z());
            if (cs == null) {
                return;
            }
            final Matrix4dc w2s = cs.getRenderTransform().getWorldToShip();
            final Vector3d local = new Vector3d();
            w2s.transformDirection(worldDelta.x, worldDelta.y, worldDelta.z, local);
            if (!local.isFinite()) {
                return;
            }
            delta = new Vec3(local.x, local.y, local.z);
        }
        final LightData.Builder b = this.draft.toBuilder().pos(
                this.draft.x() + delta.x, this.draft.y() + delta.y, this.draft.z() + delta.z);
        // When moving a keyframed light as a whole (not editing a single keyframe), translate the entire keyframe path
        // live without pausing playback (and keep rollback base aligned if a separate visual edit is pending).
        if (this.editingKeyframeIdx < 0 && !this.draft.keyframes().isEmpty()) {
            final List<LightKeyframe> shifted = new ArrayList<>(this.draft.keyframes().size());
            for (final LightKeyframe k : this.draft.keyframes()) {
                shifted.add(new LightKeyframe(
                        k.durationTicks(), k.easing(),
                        k.x() + delta.x, k.y() + delta.y, k.z() + delta.z,
                        k.yaw(), k.pitch(), k.roll(), k.color(),
                        k.radius(), k.distance(), k.intensity(), k.atmosphere(), k.luminosity(),
                        k.stretchX(), k.stretchY(), k.stretchZ(), k.angle()
                ).sanitized());
            }
            b.keyframes(shifted);
            this.draft = b.build();
            if (this.keyframeEditRollback != null) {
                final List<LightKeyframe> rbShifted = new ArrayList<>(this.keyframeEditRollback.keyframes().size());
                for (final LightKeyframe k : this.keyframeEditRollback.keyframes()) {
                    rbShifted.add(new LightKeyframe(
                            k.durationTicks(), k.easing(),
                            k.x() + delta.x, k.y() + delta.y, k.z() + delta.z,
                            k.yaw(), k.pitch(), k.roll(), k.color(),
                            k.radius(), k.distance(), k.intensity(), k.atmosphere(), k.luminosity(),
                            k.stretchX(), k.stretchY(), k.stretchZ(), k.angle()
                    ).sanitized());
                }
                this.keyframeEditRollback = this.keyframeEditRollback.toBuilder()
                        .pos(this.keyframeEditRollback.x() + delta.x,
                                this.keyframeEditRollback.y() + delta.y,
                                this.keyframeEditRollback.z() + delta.z)
                        .keyframes(rbShifted)
                        .build();
            }
            this.dirty = true;
            ClientLightManager.onUpsert(this.draft);
            return;
        }
        this.draft = b.build();
        preview();
    }

    @Override
    public void applyRotateDelta(final float dYaw, final float dPitch, final float dRoll) {
        if (this.draft == null) {
            return;
        }
        this.draft = this.draft.toBuilder().rotation(
                Mth.wrapDegrees(this.draft.yaw() + dYaw),
                Mth.clamp(this.draft.pitch() + dPitch, -180.0f, 180.0f),
                Mth.wrapDegrees(this.draft.roll() + dRoll)).build();
        preview();
    }

    @Override
    public void applyScaleDelta(final float dScale) {
        if (this.draft == null) {
            return;
        }
        final float scaleSpeed = Math.max(1.0f, this.draft.radius() * 0.35f);
        this.draft = this.draft.toBuilder().radius(Mth.clamp(this.draft.radius() + dScale * scaleSpeed, 0.05f, 128.0f)).build();
        preview();
    }

    @Override
    public void onDragCommit() {
        // W2: if a free visual edit over active keyframes is pending (Apply All / +Add / Revert),
        // keep it preview-local until the user explicitly chooses how to commit it.
        if (this.keyframeEditRollback != null) {
            return;
        }
        commitSave(LightHistoryManager.ActionType.GIZMO);
    }

    // ------------------------------------------------------------------
    // Inner widgets
    // ------------------------------------------------------------------

    private final class NumericSlider extends AbstractSliderButton {
        private final String label;
        private final double min;
        private final double max;
        private final boolean nonlinear;
        private final DoubleConsumer onValue;

        NumericSlider(final int x, final int y, final int w, final int h, final String label,
                      final double min, final double max, final double initial,
                      final boolean nonlinear, final DoubleConsumer onValue) {
            super(x, y, w, h, Component.empty(), toSliderPos(initial, min, max, nonlinear));
            this.label = label;
            this.min = min;
            this.max = max;
            this.nonlinear = nonlinear;
            this.onValue = onValue;
            updateMessage();
        }

        private static double toSliderPos(final double v, final double min, final double max, final boolean nonlinear) {
            final double clamped = Mth.clamp(v, min, max);
            if (!nonlinear) {
                return (clamped - min) / Math.max(1e-6, max - min);
            }
            if (min < 0.0 && max > 0.0 && Math.abs(min + max) < 1e-6) {
                final double norm = clamped / max; // -1..1
                final double signed = Math.signum(norm) * Math.sqrt(Math.abs(norm));
                return 0.5 + 0.5 * signed;
            }
            final double lin = (clamped - min) / Math.max(1e-6, max - min);
            return Math.sqrt(Mth.clamp(lin, 0.0, 1.0));
        }

        private double fromSliderPos(final double pos) {
            final double p = Mth.clamp(pos, 0.0, 1.0);
            if (!this.nonlinear) {
                return this.min + p * (this.max - this.min);
            }
            if (this.min < 0.0 && this.max > 0.0 && Math.abs(this.min + this.max) < 1e-6) {
                final double u = (p - 0.5) * 2.0; // -1..1
                return Math.signum(u) * u * u * this.max;
            }
            return this.min + (p * p) * (this.max - this.min);
        }

        void setDisplayValue(final double v) {
            this.value = toSliderPos(v, this.min, this.max, this.nonlinear);
            updateMessage();
        }

        @Override
        public void onClick(final double mouseX, final double mouseY) {
            LightEditorScreen.this.draggingSlider = this;
            super.onClick(mouseX, mouseY);
        }

        @Override
        protected void updateMessage() {
            final double v = fromSliderPos(this.value);
            setMessage(Component.literal(this.label + ": " + fmt(v)));
        }

        @Override
        protected void applyValue() {
            final double v = fromSliderPos(this.value);
            this.onValue.accept(v);
        }
    }

    private final class LightList extends ObjectSelectionList<LightRow> {
        LightList(final Minecraft mc, final int w, final int h, final int top, final int bottom, final int itemH) {
            super(mc, w, h, top, bottom, itemH);
            setRenderBackground(false);
            setRenderTopAndBottom(false);
        }

        void clearRows() {
            clearEntries();
        }

        void addRow(final LightRow row) {
            addEntry(row);
        }

        @Override
        public int getRowWidth() {
            return this.width - 8;
        }

        @Override
        protected int getScrollbarPosition() {
            return this.x1 - 5;
        }
    }

    private final class LightRow extends ObjectSelectionList.Entry<LightRow> {
        private final LightData data;
        private int rowLeft;
        private int rowTop;
        private int rowWidth;

        LightRow(final LightData data) {
            this.data = data;
        }

        @Override
        public void render(final GuiGraphics graphics, final int index, final int top, final int left,
                           final int width, final int height, final int mouseX, final int mouseY,
                           final boolean hovered, final float partialTick) {
            this.rowLeft = left;
            this.rowTop = top;
            this.rowWidth = width;
            if (LightEditorScreen.this.isFlashlightMode()) {
                graphics.fill(left, top, left + width, top + height, 0x5533AAFF);
                final String handLbl = LightEditorScreen.this.editingFlashlightHand == InteractionHand.OFF_HAND
                        ? "[Off] " : "[Main] ";
                final String text = handLbl + this.data.shape().serializedName() + " " + this.data.color();
                final int btnW = 24;
                final String trimmed = LightEditorScreen.this.font.plainSubstrByWidth(text, width - 2 * btnW - 10);
                graphics.drawString(LightEditorScreen.this.font, trimmed, left + 3, top + 6, 0xFFFFFF55, false);
                int bx = left + width - 2 * btnW - 4;
                drawRowBtn(graphics, bx, top + 3, btnW, this.data.enabled() ? "OFF" : "ON",
                        this.data.enabled() ? 0xFFFFAA55 : 0xFF55FF55);
                bx += btnW + 2;
                drawRowBtn(graphics, bx, top + 3, btnW, "Ed", 0xFFCC88FF);
                return;
            }
            final boolean selected = this.data.id().equals(LightEditorScreen.this.selectedId);
            if (selected) {
                graphics.fill(left, top, left + width, top + height, 0x5533AAFF);
            } else if (hovered) {
                graphics.fill(left, top, left + width, top + height, 0x22FFFFFF);
            }
            final String prefix = this.data.anchorType() == LightAnchorType.VS_SHIP ? "[S] " : "";
            final String state = this.data.enabled() ? "" : " (off)";
            final String text = prefix + this.data.id() + state;
            final int btnW = 20;
            final String trimmed = LightEditorScreen.this.font.plainSubstrByWidth(text, width - 4 * btnW - 10);
            graphics.drawString(LightEditorScreen.this.font, trimmed, left + 3, top + 6,
                    selected ? 0xFFFFFF55 : (this.data.enabled() ? 0xFFE0E0E0 : 0xFF808080), false);
            int bx = left + width - 4 * btnW - 4;
            drawRowBtn(graphics, bx, top + 3, btnW, "TP", 0xFF55FFFF);
            bx += btnW + 1;
            drawRowBtn(graphics, bx, top + 3, btnW, this.data.enabled() ? "OFF" : "ON", this.data.enabled() ? 0xFFFFAA55 : 0xFF55FF55);
            bx += btnW + 1;
            drawRowBtn(graphics, bx, top + 3, btnW, "Ed", 0xFFCC88FF);
            bx += btnW + 1;
            drawRowBtn(graphics, bx, top + 3, btnW, "Del", 0xFFFF5555);
        }

        private void drawRowBtn(final GuiGraphics g, final int x, final int y, final int w, final String t, final int color) {
            g.fill(x, y, x + w, y + 14, 0x66202428);
            g.drawCenteredString(LightEditorScreen.this.font, t, x + w / 2, y + 3, color);
        }

        @Override
        public boolean mouseClicked(final double mouseX, final double mouseY, final int button) {
            if (button != 0) {
                return false;
            }
            final int width = this.rowWidth;
            final int left = this.rowLeft;
            final int top = this.rowTop;
            if (LightEditorScreen.this.isFlashlightMode()) {
                final int btnW = 24;
                final int bx = left + width - 2 * btnW - 4;
                if (mouseY >= top + 3 && mouseY <= top + 17 && mouseX >= bx && mouseX <= bx + btnW) {
                    toggleEnabled();
                    return true;
                }
                LightEditorScreen.this.activeTab = TAB_LIGHT;
                rebuildWidgets();
                return true;
            }
            final int btnW = 20;
            int bx = left + width - 4 * btnW - 4;
            if (mouseY >= top + 3 && mouseY <= top + 17) {
                if (mouseX >= bx && mouseX <= bx + btnW) {
                    LightNetwork.sendToServer(new C2STeleportToLightPacket(this.data.id()));
                    return true;
                }
                bx += btnW + 1;
                if (mouseX >= bx && mouseX <= bx + btnW) {
                    final boolean next = !this.data.enabled();
                    LightNetwork.sendToServer(new C2SLightEditPacket(C2SLightEditPacket.ACTION_SET_ENABLED, null, this.data.id(), Boolean.toString(next)));
                    ClientLightManager.onUpsert(this.data.withEnabled(next));
                    rebuildLightList();
                    return true;
                }
                bx += btnW + 1;
                if (mouseX >= bx && mouseX <= bx + btnW) {
                    selectLight(this.data);
                    return true;
                }
                bx += btnW + 1;
                if (mouseX >= bx && mouseX <= bx + btnW) {
                    if (this.data.id().equals(LightEditorScreen.this.pendingDeleteId)) {
                        performDelete(this.data);
                    } else {
                        selectLight(this.data);
                        LightEditorScreen.this.pendingDeleteId = this.data.id();
                    }
                    return true;
                }
            }
            selectLight(this.data);
            return true;
        }

        @Override
        public Component getNarration() {
            return Component.literal(this.data.id());
        }
    }

    /**
     * Custom colored preset swatch button rendered AFTER the panel background (never obscured by
     * vanilla gray Button sprites), with live rainbow gradient for {@code "party"} and hover tooltip.
     */
    private static final class ColorSwatchWidget extends AbstractWidget {
        private final String colorName;
        private final int rgb;
        private final boolean selected;
        private final Runnable onPress;

        ColorSwatchWidget(final int x, final int y, final int w, final int h,
                          final String colorName, final int rgb, final boolean selected,
                          final Runnable onPress) {
            super(x, y, w, h, Component.literal(colorName));
            this.colorName = colorName;
            this.rgb = rgb;
            this.selected = selected;
            this.onPress = onPress;
            setTooltip(Tooltip.create(Component.literal(colorName)));
        }

        @Override
        protected void renderWidget(final GuiGraphics g, final int mouseX, final int mouseY, final float partialTick) {
            final int x0 = this.getX();
            final int y0 = this.getY();
            final int x1 = x0 + this.width;
            final int y1 = y0 + this.height;
            final int border = this.selected ? 0xFFFFFF55 : (this.isHoveredOrFocused() ? 0xFFFFFFFF : 0xFF141820);
            g.fill(x0, y0, x1, y1, border);
            if ("party".equalsIgnoreCase(this.colorName)) {
                final int iw = Math.max(1, this.width - 2);
                final int[] bands = {0xFFFF3344, 0xFFFFDD33, 0xFF33EE66, 0xFF3399FF, 0xFFCC44FF};
                for (int i = 0; i < bands.length; i++) {
                    final int bx0 = x0 + 1 + (i * iw) / bands.length;
                    final int bx1 = x0 + 1 + ((i + 1) * iw) / bands.length;
                    if (bx1 > bx0) {
                        g.fill(bx0, y0 + 1, bx1, y1 - 1, bands[i]);
                    }
                }
            } else {
                g.fill(x0 + 1, y0 + 1, x1 - 1, y1 - 1, 0xFF000000 | (this.rgb & 0xFFFFFF));
            }
        }

        @Override
        public void onClick(final double mouseX, final double mouseY) {
            if (this.active && this.onPress != null) {
                this.onPress.run();
            }
        }

        @Override
        protected void updateWidgetNarration(final NarrationElementOutput narration) {
        }
    }
}
