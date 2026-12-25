package com.physmod.structure.client;

import com.physmod.config.PhysModServerConfig;
import com.physmod.mapgen.gen.ConnectorMatcher;
import com.physmod.mapgen.model.MapTemplate;
import com.physmod.mapgen.model.TemplateRole;
import com.physmod.mapgen.network.C2SAnchorCapturePacket;
import com.physmod.mapgen.network.C2SAnchorLandmarkPacket;
import com.physmod.mapgen.network.C2SMapgenLibraryPacket;
import com.physmod.mapgen.network.C2SMapgenZonePacket;
import com.physmod.mapgen.network.MapgenNetwork;
import com.physmod.structure.AnchorRole;
import com.physmod.structure.StructureAnchorBlock;
import com.physmod.structure.StructureAnchorBlockEntity;
import com.physmod.structure.StructureAnchorBlockEntity.Connector;
import com.physmod.structure.network.C2SAnchorEditPacket;
import com.physmod.structure.network.StructureNetwork;
import com.physmod.util.EditorPermissions;
import com.mojang.blaze3d.platform.InputConstants;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.components.ObjectSelectionList;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.chat.Component;
import net.minecraft.util.Mth;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Detailed Structure Anchor editor (mapgen 13.1, Creative-only): anchor role cycle (ROOT/LANDMARK),
 * separate TEMPLATE TYPE cycle (room/corridor/stairwell/shaft/gate/landmark — the growable kind used
 * by capture and the planner), landmark name, multi-box bounds list (wand-driven add/cut, per-box
 * remove + clear), connector list editor (add/remove, direction cycle, type/zone free-text EditBoxes
 * WITH cycle buttons over known types/zones, joint cycle, relative offset), and a mirror/rotation
 * preview line. Save &amp; Apply sends a validated {@link C2SAnchorEditPacket}; Done closes without
 * saving. Widget style follows the Custom Lights editor conventions.
 *
 * <p>Playtest pass: the whole GUI sits on a solid dark panel with per-section boxes (text never
 * floats over the live world; {@code isPauseScreen=false} keeps the world preview running), and
 * the selected connector can be placed visually in 3D via the Gizmo button / {@code G} key
 * ({@link AnchorConnectorGizmoScreen}, shared {@code WorldGizmo} Move mode).
 *
 * <p>Mapgen automation: the Capture section carries the anchor zone group EditBox (unset shows the
 * effective fallback: first connector zone, else config {@code defaultZone}) plus the Capture row,
 * which saves the draft and captures a library template from the anchor's OWN multi-box bounds
 * (void-masked hull, see {@code MapgenCapture#captureAnchor}); the Library button opens
 * {@link MapgenLibraryScreen} via the S2C opener pattern. A2 (batch-2): a zone-authoring row
 * registers this anchor's bounds hull as a coordinate zone volume of the active map (or removes the
 * zone's last box) via the Creative-gated, server-validated {@link C2SMapgenZonePacket}.
 */
public class AnchorEditorScreen extends Screen {

    private final BlockPos pos;
    private AnchorRole draftRole;
    private TemplateRole draftTemplateRole;
    private final List<AABB> draftBoxes;
    private final List<Connector> draftConnectors;
    private String draftName;
    /** Anchor zone group draft; "" = unset (capture derives it from connectors / config). */
    private String draftZone;
    /** True once the user edited the zone box — keeps an explicit clear ("") distinct from the fallback display. */
    private boolean zoneTouched;
    /** Guards programmatic zone-box refreshes so the fallback display never overwrites the draft. */
    private boolean refreshingZoneBox;
    private String draftCaptureId = "";
    /** Server-owned capture link, refreshed from the client BE (never part of the editable draft). */
    private String capturedTemplateId = "";
    private boolean landmarkRegistered;
    private String registeredLandmarkName;
    private String activeMapId;
    private final int savedFacing;
    /** L1 (v0.1.44 audit): cached in-world facing, refreshed in init()/tick() — never per-frame. */
    private int cachedFacing;
    private boolean canEdit;
    private int selectedConnector = -1;
    private boolean refreshingDetail;

    private int panelLeft;
    private int panelTop;
    private int panelW;
    private int panelH;
    private int boundsLabelY;
    private int hintY;
    private int connLabelY;
    private int infoY;
    // Solid section boxes behind the bounds / connector / detail areas (playtest readability fix).
    private int boundsSectionTop;
    private int boundsSectionBottom;
    private int connSectionTop;
    private int connSectionBottom;
    private int detailSectionTop;
    private int detailSectionBottom;
    private int captureSectionTop;
    private int captureSectionBottom;
    private int zoneLabelY;

    @Nullable
    private Button roleBtn;
    @Nullable
    private Button tplRoleBtn;
    @Nullable
    private EditBox nameBox;
    @Nullable
    private Button clearBoundsBtn;
    @Nullable
    private BoundsList boundsList;
    @Nullable
    private Button addConnBtn;
    @Nullable
    private ConnectorList connList;
    @Nullable
    private Button dirBtn;
    @Nullable
    private Button jointBtn;
    @Nullable
    private EditBox offXBox;
    @Nullable
    private EditBox offYBox;
    @Nullable
    private EditBox offZBox;
    @Nullable
    private EditBox typeBox;
    @Nullable
    private Button typeCycleBtn;
    @Nullable
    private EditBox zoneBox;
    @Nullable
    private Button zoneCycleBtn;
    @Nullable
    private EditBox targetBox;
    private EditBox tagBox;
    @Nullable
    private Button gizmoBtn;
    @Nullable
    private EditBox anchorZoneBox;
    @Nullable
    private Button landmarkBtn;
    @Nullable
    private EditBox captureIdBox;
    @Nullable
    private Button captureBtn;
    @Nullable
    private Button libraryBtn;
    /** A2 (batch-2): coordinate-zone authoring row (zone name + add/remove box of the active map). */
    @Nullable
    private EditBox zoneAuthorBox;
    @Nullable
    private Button addZoneBoxBtn;
    @Nullable
    private Button removeZoneBoxBtn;
    private String draftZoneAuthor = "";

    public AnchorEditorScreen(final BlockPos pos, final AnchorRole role, final List<AABB> boundsBoxes,
                              final List<Connector> connectors, final String landmarkName,
                              final String zoneGroup, final TemplateRole templateRole,
                              final boolean landmarkRegistered,
                              final String registeredLandmarkName, final String activeMapId, final int savedFacing) {
        super(Component.translatable("gui.frontmine.anchor.title"));
        this.pos = pos.immutable();
        this.draftRole = role == null ? AnchorRole.ROOT : role;
        this.draftTemplateRole = templateRole == null || templateRole == TemplateRole.UNKNOWN
                ? TemplateRole.ROOM : templateRole;
        // Role invariant (same as the BE): LANDMARK on either side forces LANDMARK on both.
        if (this.draftRole == AnchorRole.LANDMARK) {
            this.draftTemplateRole = TemplateRole.LANDMARK;
        } else if (this.draftTemplateRole == TemplateRole.LANDMARK) {
            this.draftRole = AnchorRole.LANDMARK;
        }
        this.draftBoxes = new ArrayList<>();
        for (final AABB box : boundsBoxes) {
            if (this.draftBoxes.size() >= StructureAnchorBlockEntity.MAX_BOUNDS_BOXES) {
                break;
            }
            this.draftBoxes.add(box);
        }
        this.draftConnectors = new ArrayList<>();
        for (final Connector c : connectors) {
            if (this.draftConnectors.size() >= StructureAnchorBlockEntity.MAX_CONNECTORS) {
                break;
            }
            this.draftConnectors.add(c.copy());
        }
        this.draftName = landmarkName == null ? "" : landmarkName;
        this.draftZone = zoneGroup == null ? "" : zoneGroup;
        this.landmarkRegistered = landmarkRegistered;
        this.registeredLandmarkName = registeredLandmarkName == null ? "" : registeredLandmarkName;
        this.activeMapId = activeMapId == null ? "" : activeMapId;
        this.savedFacing = savedFacing & 3;
        this.cachedFacing = this.savedFacing;
    }

    @Override
    protected void init() {
        super.init();
        this.canEdit = EditorPermissions.canUseEditor(this.minecraft != null ? this.minecraft.player : null);
        refreshCachedFacing();
        refreshCapturedTemplate();
        this.panelW = Math.min(430, this.width - 20);
        this.panelH = Math.min(340, this.height - 20);
        this.panelLeft = (this.width - this.panelW) / 2;
        this.panelTop = (this.height - this.panelH) / 2;
        final int left = this.panelLeft;
        final int top = this.panelTop;
        // Shrink the two lists on short screens so the capture rows (zone + id + zone-authoring) +
        // footer always fit (A2: third capture row adds 18px).
        final int overflow = Math.max(0, 368 - this.panelH);
        final int boundsH = Math.max(28, 54 - overflow / 2);
        final int connH = Math.max(32, 60 - overflow / 2);

        int y = top + 32;
        // Two DISTINCT cycle selectors: anchor role (ROOT/LANDMARK) vs template type (growable kind).
        final int roleW = 118;
        final int tplW = Math.min(150, Math.max(96, this.panelW - 264));
        this.roleBtn = Button.builder(roleLabel(), b -> cycleRole())
                .bounds(left + 8, y, roleW, 18).build();
        this.roleBtn.active = this.canEdit;
        this.roleBtn.setTooltip(Tooltip.create(Component.translatable("gui.frontmine.anchor.role.tooltip")));
        this.addRenderableWidget(this.roleBtn);
        this.tplRoleBtn = Button.builder(tplRoleLabel(), b -> cycleTemplateRole())
                .bounds(left + 12 + roleW, y, tplW, 18).build();
        this.tplRoleBtn.active = this.canEdit;
        this.tplRoleBtn.setTooltip(Tooltip.create(Component.translatable("gui.frontmine.anchor.tplrole.tooltip")));
        this.addRenderableWidget(this.tplRoleBtn);
        final int nameX = 16 + roleW + tplW;
        this.nameBox = makeEditBox(left + nameX, y + 1, Math.max(40, this.panelW - nameX - 8), this.draftName,
                StructureAnchorBlockEntity.MAX_NAME_LEN, "gui.frontmine.anchor.landmark_hint", s -> this.draftName = s);
        this.addRenderableWidget(this.nameBox);

        y += 24;
        this.boundsLabelY = y;
        this.boundsSectionTop = y - 6;
        this.clearBoundsBtn = Button.builder(Component.translatable("gui.frontmine.anchor.bounds.clear"), b -> {
            this.draftBoxes.clear();
            rebuildBoundsList();
        }).bounds(left + this.panelW - 58, y - 3, 50, 14).build();
        this.addRenderableWidget(this.clearBoundsBtn);
        y += 10;
        this.boundsList = new BoundsList(this.minecraft, this.panelW - 16, boundsH, y, y + boundsH, 14);
        this.boundsList.setLeftPos(left + 8);
        this.addRenderableWidget(this.boundsList);
        rebuildBoundsList();
        y += boundsH + 3;
        this.hintY = y;
        this.boundsSectionBottom = y + 9;
        y += 12;

        this.connLabelY = y;
        this.connSectionTop = y - 3;
        this.addConnBtn = Button.builder(Component.translatable("gui.frontmine.anchor.connector.add"), b -> addConnector())
                .bounds(left + this.panelW - 58, y - 3, 50, 14).build();
        this.addRenderableWidget(this.addConnBtn);
        y += 10;
        this.connList = new ConnectorList(this.minecraft, this.panelW - 16, connH, y, y + connH, 16);
        this.connList.setLeftPos(left + 8);
        this.addRenderableWidget(this.connList);
        rebuildConnectorList();
        y += connH + 6;
        this.connSectionBottom = y - 3;
        this.detailSectionTop = y - 2;

        // Selected-connector detail: direction / joint cycles + offset XYZ + type / zone / target.
        this.dirBtn = Button.builder(dirLabel(null), b -> cycleDirection())
                .bounds(left + 8, y, 70, 16).build();
        this.addRenderableWidget(this.dirBtn);
        this.jointBtn = Button.builder(jointLabel(StructureAnchorBlockEntity.JOINT_ROLLABLE), b -> cycleJoint())
                .bounds(left + 82, y, 86, 16).build();
        this.addRenderableWidget(this.jointBtn);
        this.offXBox = makeEditBox(left + 174, y, 36, "", 12, null, s -> applyOffset(0, s));
        this.offXBox.setTooltip(Tooltip.create(Component.literal("Offset X")));
        this.offYBox = makeEditBox(left + 212, y, 36, "", 12, null, s -> applyOffset(1, s));
        this.offYBox.setTooltip(Tooltip.create(Component.literal("Offset Y")));
        this.offZBox = makeEditBox(left + 250, y, 36, "", 12, null, s -> applyOffset(2, s));
        this.offZBox.setTooltip(Tooltip.create(Component.literal("Offset Z")));
        this.addRenderableWidget(this.offXBox);
        this.addRenderableWidget(this.offYBox);
        this.addRenderableWidget(this.offZBox);
        // 3D connector placement gizmo (playtest): right-aligned in the detail row, also via G key.
        this.gizmoBtn = Button.builder(Component.translatable("gui.frontmine.anchor.connector.gizmo"), b -> openConnectorGizmo())
                .bounds(left + this.panelW - 68, y, 60, 16).build();
        this.gizmoBtn.setTooltip(Tooltip.create(Component.translatable("gui.frontmine.anchor.connector.gizmo.tooltip")));
        this.addRenderableWidget(this.gizmoBtn);
        y += 20;
        // Connector type / zone: free-text EditBoxes PLUS cycle buttons over the known values
        // (types from ConnectorMatcher, zones from config/anchor/connectors) — no more "?" rows.
        this.typeBox = makeEditBox(left + 8, y, 86, "", StructureAnchorBlockEntity.MAX_NAME_LEN,
                "gui.frontmine.anchor.connector.type_hint", s -> {
                    final Connector c = selected();
                    if (c != null) {
                        c.connectorType = s;
                        rebuildConnectorList();
                    }
                });
        this.typeBox.setTooltip(Tooltip.create(Component.translatable("gui.frontmine.anchor.connector.type_tooltip")));
        this.typeCycleBtn = Button.builder(Component.literal("»"), b -> cycleConnectorType())
                .bounds(left + 96, y, 18, 16).build();
        this.typeCycleBtn.setTooltip(Tooltip.create(Component.translatable("gui.frontmine.anchor.connector.type_cycle.tooltip")));
        this.addRenderableWidget(this.typeCycleBtn);
        this.zoneBox = makeEditBox(left + 118, y, 70, "", StructureAnchorBlockEntity.MAX_NAME_LEN,
                "gui.frontmine.anchor.connector.zone_hint", s -> {
                    final Connector c = selected();
                    if (c != null) {
                        c.zoneGroup = s;
                        refreshAnchorZoneBox(); // the unset-zone fallback display may have changed
                        rebuildConnectorList();
                    }
                });
        this.zoneCycleBtn = Button.builder(Component.literal("»"), b -> cycleConnectorZone())
                .bounds(left + 190, y, 18, 16).build();
        this.zoneCycleBtn.setTooltip(Tooltip.create(Component.translatable("gui.frontmine.anchor.connector.zone_cycle.tooltip")));
        this.addRenderableWidget(this.zoneCycleBtn);
        final int targetW = Math.max(40, (this.panelW - 224) / 2);
        final int tagW = Math.max(40, this.panelW - 224 - targetW);
        this.targetBox = makeEditBox(left + 212, y, targetW, "", StructureAnchorBlockEntity.MAX_NAME_LEN,
                "gui.frontmine.anchor.connector.target_hint", s -> {
                    final Connector c = selected();
                    if (c != null) {
                        c.targetRef = s.isBlank() ? null : s;
                        rebuildConnectorList();
                    }
                });
        this.tagBox = makeEditBox(left + 216 + targetW, y, tagW, "", Connector.MAX_SOCKET_TAG_LEN,
                "gui.frontmine.anchor.connector.tag_hint", s -> {
                    final Connector c = selected();
                    if (c != null) {
                        c.tag = com.physmod.mapgen.model.TemplateConnector.cleanTag(s);
                        rebuildConnectorList();
                    }
                });
        this.tagBox.setTooltip(Tooltip.create(Component.translatable("gui.frontmine.anchor.connector.tag_tooltip")));
        this.addRenderableWidget(this.typeBox);
        this.addRenderableWidget(this.zoneBox);
        this.addRenderableWidget(this.targetBox);
        this.addRenderableWidget(this.tagBox);
        y += 20;
        this.infoY = y;
        this.detailSectionBottom = y + 12;

        // Capture section (playtest): zone group row + template id / Capture (save draft +
        // multi-box capture) / Library row + zone-authoring row (A2, batch-2).
        final int cy = this.detailSectionBottom + 4;
        // L-3: on very short panels the lists are already at their minimum heights and the capture
        // rows would collide with the footer — hide them there (capture stays available via
        // /fm mapgen captureanchor, the zone via /fm anchor <pos> zone, the library via
        // /fm mapgen library, zone authoring via /fm mapgen zone ...). Section box stays empty
        // (top == bottom == 0 → drawSectionBox no-ops).
        if (cy + 55 + 2 <= top + this.panelH - 28) {
            this.captureSectionTop = cy - 3;
            this.captureSectionBottom = cy + 55;
            // Anchor zone group: shows the effective zone when unset (first connector zone, else
            // config defaultZone); editing persists it with the draft, clearing restores auto.
            this.zoneLabelY = cy;
            this.anchorZoneBox = makeEditBox(left + 44, cy, this.panelW - 52 - 104, zoneDisplayValue(),
                    StructureAnchorBlockEntity.MAX_NAME_LEN, "gui.frontmine.anchor.zone_hint", s -> {
                        if (!this.refreshingZoneBox) {
                            this.draftZone = s;
                            this.zoneTouched = true;
                        }
                    });
            this.anchorZoneBox.setTooltip(Tooltip.create(Component.translatable("gui.frontmine.anchor.zone.tooltip")));
            this.addRenderableWidget(this.anchorZoneBox);
            // Register-as-landmark (role LANDMARK + captured template): same pipeline as
            // /fm mapgen landmark addanchor; label/tooltip reflect the live registration status.
            this.landmarkBtn = Button.builder(Component.translatable("gui.frontmine.anchor.landmark.register"),
                    b -> registerLandmark()).bounds(left + this.panelW - 96, cy, 96, 16).build();
            this.addRenderableWidget(this.landmarkBtn);
            updateLandmarkButton();
            final int iy = cy + 18;
            final int idW = Math.max(80, this.panelW - 280);
            this.captureIdBox = makeEditBox(left + 8, iy, idW, this.draftCaptureId, MapTemplate.MAX_ID_LEN,
                    "gui.frontmine.anchor.capture.id_hint", s -> this.draftCaptureId = s);
            this.addRenderableWidget(this.captureIdBox);
            this.captureBtn = Button.builder(Component.translatable("gui.frontmine.anchor.capture"), b -> captureTemplate())
                    .bounds(left + 16 + idW, iy, 96, 16).build();
            this.captureBtn.setTooltip(Tooltip.create(Component.translatable("gui.frontmine.anchor.capture.tooltip")));
            this.captureBtn.active = this.canEdit;
            this.addRenderableWidget(this.captureBtn);
            this.libraryBtn = Button.builder(Component.translatable("gui.frontmine.anchor.library"), b -> openLibrary())
                    .bounds(left + this.panelW - 78, iy, 70, 16).build();
            this.libraryBtn.setTooltip(Tooltip.create(Component.translatable("gui.frontmine.anchor.library.tooltip")));
            this.libraryBtn.active = this.canEdit;
            this.addRenderableWidget(this.libraryBtn);
            // A2 (batch-2): zone-authoring row — name a coordinate zone and register this anchor's
            // bounds hull as one of its region boxes (active map); "−" drops the zone's last box.
            // Server validates Creative/caps/loaded chunks/border/mayInteract (C2SMapgenZonePacket).
            final int zy = cy + 36;
            final int zoneW = Math.max(80, this.panelW - 190);
            this.zoneAuthorBox = makeEditBox(left + 8, zy, zoneW,
                    this.draftZoneAuthor.isEmpty() ? zoneDisplayValue() : this.draftZoneAuthor,
                    MapTemplate.MAX_ID_LEN, "gui.frontmine.anchor.zone.author.hint", s -> this.draftZoneAuthor = s);
            this.zoneAuthorBox.setTooltip(Tooltip.create(Component.translatable("gui.frontmine.anchor.zone.author.add.tooltip")));
            this.addRenderableWidget(this.zoneAuthorBox);
            this.addZoneBoxBtn = Button.builder(Component.translatable("gui.frontmine.anchor.zone.author.add"),
                    b -> sendZoneAddBox()).bounds(left + 16 + zoneW, zy, 80, 16).build();
            this.addZoneBoxBtn.setTooltip(Tooltip.create(Component.translatable("gui.frontmine.anchor.zone.author.add.tooltip")));
            this.addZoneBoxBtn.active = this.canEdit;
            this.addRenderableWidget(this.addZoneBoxBtn);
            this.removeZoneBoxBtn = Button.builder(Component.translatable("gui.frontmine.anchor.zone.author.remove"),
                    b -> sendZoneRemoveLastBox()).bounds(left + this.panelW - 78, zy, 70, 16).build();
            this.removeZoneBoxBtn.setTooltip(Tooltip.create(Component.translatable("gui.frontmine.anchor.zone.author.remove.tooltip")));
            this.removeZoneBoxBtn.active = this.canEdit;
            this.addRenderableWidget(this.removeZoneBoxBtn);
        }

        final Button saveBtn = Button.builder(Component.translatable("gui.frontmine.anchor.save"), b -> saveAndApply())
                .bounds(left + 8, top + this.panelH - 28, 120, 20).build();
        saveBtn.active = this.canEdit;
        this.addRenderableWidget(saveBtn);
        final Button doneBtn = Button.builder(Component.translatable("gui.frontmine.anchor.done"), b -> onClose())
                .bounds(left + this.panelW - 88, top + this.panelH - 28, 80, 20).build();
        this.addRenderableWidget(doneBtn);

        refreshDetail();
    }

    // ------------------------------------------------------------------
    // Draft mutations
    // ------------------------------------------------------------------

    private void cycleRole() {
        this.draftRole = this.draftRole == AnchorRole.ROOT ? AnchorRole.LANDMARK : AnchorRole.ROOT;
        // Keep the role invariant: LANDMARK anchor ⇔ LANDMARK template type.
        if (this.draftRole == AnchorRole.LANDMARK) {
            this.draftTemplateRole = TemplateRole.LANDMARK;
        } else if (this.draftTemplateRole == TemplateRole.LANDMARK) {
            this.draftTemplateRole = TemplateRole.ROOM;
        }
        if (this.roleBtn != null) {
            this.roleBtn.setMessage(roleLabel());
        }
        updateTplRoleButton();
        updateLandmarkButton();
    }

    private Component roleLabel() {
        final Component full = Component.translatable("gui.frontmine.anchor.role",
                Component.translatable(this.draftRole.translationKey()));
        return Component.literal(this.font == null ? full.getString() : this.font.plainSubstrByWidth(full.getString(), 110));
    }

    /** Cycles the TEMPLATE TYPE (room → corridor → stairwell → shaft → gate → landmark) and syncs the anchor role. */
    private void cycleTemplateRole() {
        this.draftTemplateRole = this.draftTemplateRole.nextInCycle();
        this.draftRole = this.draftTemplateRole == TemplateRole.LANDMARK ? AnchorRole.LANDMARK : AnchorRole.ROOT;
        if (this.roleBtn != null) {
            this.roleBtn.setMessage(roleLabel());
        }
        updateTplRoleButton();
        updateLandmarkButton();
    }

    private Component tplRoleLabel() {
        final Component full = Component.translatable("gui.frontmine.anchor.tplrole",
                Component.translatable(this.draftTemplateRole.translationKey()));
        final int w = Math.min(150, Math.max(96, this.panelW - 264)) - 8;
        return Component.literal(this.font == null ? full.getString() : this.font.plainSubstrByWidth(full.getString(), w));
    }

    private void updateTplRoleButton() {
        if (this.tplRoleBtn != null) {
            this.tplRoleBtn.setMessage(tplRoleLabel());
            this.tplRoleBtn.active = this.canEdit;
        }
    }

    private void addConnector() {
        if (this.draftConnectors.size() >= StructureAnchorBlockEntity.MAX_CONNECTORS) {
            return;
        }
        final Connector c = new Connector(); // type defaults to room_door (never "?")
        // Outward horizontal normal: the anchor's current in-world FACING.
        c.direction = Direction.from2DDataValue(this.cachedFacing).ordinal();
        c.zoneGroup = zoneDisplayValue(); // visible zone default (anchor zone / connector / config)
        this.draftConnectors.add(c);
        this.selectedConnector = this.draftConnectors.size() - 1;
        rebuildConnectorList();
        refreshDetail();
    }

    /** Cycles the selected connector's type over the known {@link ConnectorMatcher} types (custom → first). */
    private void cycleConnectorType() {
        final Connector c = selected();
        if (c == null) {
            return;
        }
        final List<String> types = ConnectorMatcher.KNOWN_TYPES;
        final String cur = c.connectorType == null ? "" : c.connectorType.trim().toLowerCase(Locale.ROOT);
        final int idx = types.indexOf(cur);
        c.connectorType = types.get((idx + 1) % types.size());
        refreshDetail();
        rebuildConnectorList();
    }

    /** Cycles the selected connector's zone over the known zones (config default / anchor / connectors). */
    private void cycleConnectorZone() {
        final Connector c = selected();
        if (c == null) {
            return;
        }
        final List<String> zones = knownZones();
        if (zones.isEmpty()) {
            return;
        }
        final String cur = c.zoneGroup == null ? "" : c.zoneGroup.trim();
        final int idx = zones.indexOf(cur);
        c.zoneGroup = zones.get((idx + 1) % zones.size());
        refreshDetail();
        rebuildConnectorList();
        refreshAnchorZoneBox();
    }

    /** Known zone values for the cycle selector: config default + anchor draft zone + connector zones. */
    private List<String> knownZones() {
        final List<String> zones = new ArrayList<>();
        final String def = PhysModServerConfig.getMapgenDefaultZone();
        if (def != null && !def.isBlank()) {
            zones.add(def.trim());
        }
        final String anchorZone = this.draftZone.trim();
        if (!anchorZone.isEmpty() && !zones.contains(anchorZone)) {
            zones.add(anchorZone);
        }
        for (final Connector c : this.draftConnectors) {
            if (c.zoneGroup != null && !c.zoneGroup.isBlank() && !zones.contains(c.zoneGroup.trim())) {
                zones.add(c.zoneGroup.trim());
            }
        }
        return zones;
    }

    private void removeConnector(final int index) {
        if (index < 0 || index >= this.draftConnectors.size()) {
            return;
        }
        this.draftConnectors.remove(index);
        if (this.selectedConnector == index) {
            this.selectedConnector = -1;
        } else if (this.selectedConnector > index) {
            this.selectedConnector--;
        }
        rebuildConnectorList();
        refreshDetail();
    }

    private void cycleDirection() {
        final Connector c = selected();
        if (c == null) {
            return;
        }
        c.direction = (Mth.clamp(c.direction, 0, 5) + 1) % 6;
        refreshDetail();
        rebuildConnectorList();
    }

    private void cycleJoint() {
        final Connector c = selected();
        if (c == null) {
            return;
        }
        c.joint = c.joint == StructureAnchorBlockEntity.JOINT_ALIGNED
                ? StructureAnchorBlockEntity.JOINT_ROLLABLE : StructureAnchorBlockEntity.JOINT_ALIGNED;
        refreshDetail();
        rebuildConnectorList();
    }

    private void applyOffset(final int axis, final String text) {
        if (this.refreshingDetail) {
            return;
        }
        final Connector c = selected();
        if (c == null) {
            return;
        }
        final double v;
        try {
            v = Double.parseDouble(text.trim());
        } catch (final NumberFormatException e) {
            return;
        }
        if (!Double.isFinite(v)) {
            return;
        }
        switch (axis) {
            case 0 -> c.relOffsetX = v;
            case 1 -> c.relOffsetY = v;
            default -> c.relOffsetZ = v;
        }
    }

    @Nullable
    private Connector selected() {
        return this.selectedConnector >= 0 && this.selectedConnector < this.draftConnectors.size()
                ? this.draftConnectors.get(this.selectedConnector) : null;
    }

    private void saveAndApply() {
        StructureNetwork.sendToServer(new C2SAnchorEditPacket(
                this.pos, this.draftRole.id(), this.draftBoxes, this.draftConnectors, this.draftName, this.draftZone,
                this.draftTemplateRole.serialName()));
        onClose();
    }

    /**
     * Capture template (playtest automation): saves the draft through the SAME validated edit path,
     * then asks the server to capture a library template from this anchor's own multi-box bounds
     * (hull of the union + structure_void mask outside), connectors, role/zone/landmark name — no
     * manual pos1/pos2. Both packets travel one connection and are enqueueWork'd in receive order,
     * so the capture always sees the saved draft. The editor stays open for further tweaks.
     */
    private void captureTemplate() {
        if (this.minecraft == null || !this.canEdit) {
            return;
        }
        final String id = MapTemplate.sanitizeId(this.draftCaptureId);
        if (id.isEmpty()) {
            if (this.minecraft.player != null) {
                this.minecraft.player.displayClientMessage(Component.translatable("command.frontmine.mapgen.bad_id"), true);
            }
            return;
        }
        StructureNetwork.sendToServer(new C2SAnchorEditPacket(
                this.pos, this.draftRole.id(), this.draftBoxes, this.draftConnectors, this.draftName, this.draftZone,
                this.draftTemplateRole.serialName()));
        MapgenNetwork.sendToServer(new C2SAnchorCapturePacket(this.pos, id, ""));
    }

    /** Opens the template library GUI (server answers with the S2C opener snapshot). */
    private void openLibrary() {
        if (!this.canEdit) {
            return;
        }
        MapgenNetwork.sendToServer(new C2SMapgenLibraryPacket(C2SMapgenLibraryPacket.ACTION_REFRESH, "", 0, 0));
    }

    /**
     * A2 (batch-2): register this anchor's bounds hull as a coordinate zone box of the active map.
     * The draft bounds are world-space AABBs (same convention as the capture pipeline); the server
     * re-validates caps, loaded chunks, world border and interaction protection before persisting.
     */
    private void sendZoneAddBox() {
        if (this.minecraft == null || !this.canEdit) {
            return;
        }
        if (this.draftBoxes.isEmpty()) {
            if (this.minecraft.player != null) {
                this.minecraft.player.displayClientMessage(
                        Component.translatable("gui.frontmine.anchor.zone.author.noboxes"), true);
            }
            return;
        }
        double minX = Double.POSITIVE_INFINITY, minY = Double.POSITIVE_INFINITY, minZ = Double.POSITIVE_INFINITY;
        double maxX = Double.NEGATIVE_INFINITY, maxY = Double.NEGATIVE_INFINITY, maxZ = Double.NEGATIVE_INFINITY;
        for (final AABB b : this.draftBoxes) {
            minX = Math.min(minX, b.minX);
            minY = Math.min(minY, b.minY);
            minZ = Math.min(minZ, b.minZ);
            maxX = Math.max(maxX, b.maxX);
            maxY = Math.max(maxY, b.maxY);
            maxZ = Math.max(maxZ, b.maxZ);
        }
        MapgenNetwork.sendToServer(new C2SMapgenZonePacket(C2SMapgenZonePacket.ACTION_ADD_BOX,
                this.activeMapId, zoneAuthorName(),
                (int) Math.floor(minX), (int) Math.floor(minY), (int) Math.floor(minZ),
                (int) Math.ceil(maxX) - 1, (int) Math.ceil(maxY) - 1, (int) Math.ceil(maxZ) - 1,
                "", -1, -1, -1));
    }

    /** A2 (batch-2): remove the named zone's LAST box (active map); server answers with chat feedback. */
    private void sendZoneRemoveLastBox() {
        if (!this.canEdit) {
            return;
        }
        MapgenNetwork.sendToServer(new C2SMapgenZonePacket(C2SMapgenZonePacket.ACTION_REMOVE_LAST_BOX,
                this.activeMapId, zoneAuthorName(), 0, 0, 0, 0, 0, 0, "", -1, -1, -1));
    }

    /** Zone name for authoring: the typed draft, else the visible anchor-zone fallback. */
    private String zoneAuthorName() {
        final String typed = this.draftZoneAuthor == null ? "" : this.draftZoneAuthor.trim();
        return typed.isEmpty() ? zoneDisplayValue() : typed;
    }

    /**
     * Register-as-landmark: saves the draft first (L-7, v0.1.49 audit), then the server runs the SAME
     * validated pipeline as {@code /fm mapgen landmark addanchor} (role/capture-link/template checks,
     * active map) and answers with chat feedback + a live status packet for this screen.
     */
    private void registerLandmark() {
        if (!this.canEdit || this.draftRole != AnchorRole.LANDMARK || this.capturedTemplateId.isEmpty()) {
            return;
        }
        // L-7 (v0.1.49 audit): save the draft FIRST (same validated edit path as captureTemplate) so a
        // just-cycled LANDMARK role / edited name is on the server before registration runs. Both
        // packets travel one connection and are enqueueWork'd in receive order, so the shared
        // AnchorLandmarks.register pipeline always sees the saved draft (role LANDMARK) — previously
        // Register on an unsaved just-cycled role silently failed with not_landmark.
        StructureNetwork.sendToServer(new C2SAnchorEditPacket(
                this.pos, this.draftRole.id(), this.draftBoxes, this.draftConnectors, this.draftName, this.draftZone,
                this.draftTemplateRole.serialName()));
        MapgenNetwork.sendToServer(new C2SAnchorLandmarkPacket(this.pos, ""));
    }

    /** Live registration status from the server (S2C status packet / open snapshot). */
    public void setLandmarkStatus(final boolean registered, final String landmarkName) {
        this.landmarkRegistered = registered;
        this.registeredLandmarkName = landmarkName == null ? "" : landmarkName;
        updateLandmarkButton();
    }

    private void updateLandmarkButton() {
        if (this.landmarkBtn == null) {
            return;
        }
        final boolean eligible = this.draftRole == AnchorRole.LANDMARK && !this.capturedTemplateId.isEmpty();
        this.landmarkBtn.active = this.canEdit && eligible;
        this.landmarkBtn.setMessage(Component.translatable(this.landmarkRegistered
                ? "gui.frontmine.anchor.landmark.registered" : "gui.frontmine.anchor.landmark.register"));
        final Component tip;
        if (this.draftRole != AnchorRole.LANDMARK) {
            tip = Component.translatable("gui.frontmine.anchor.landmark.need_role");
        } else if (this.capturedTemplateId.isEmpty()) {
            tip = Component.translatable("gui.frontmine.anchor.landmark.need_capture");
        } else if (this.landmarkRegistered) {
            tip = Component.translatable("gui.frontmine.anchor.landmark.registered.tooltip",
                    this.registeredLandmarkName.isEmpty() ? "-" : this.registeredLandmarkName, this.capturedTemplateId);
        } else {
            tip = Component.translatable("gui.frontmine.anchor.landmark.register.tooltip", this.capturedTemplateId);
        }
        this.landmarkBtn.setTooltip(Tooltip.create(tip));
    }

    /** Opens the 3D Move gizmo for the selected connector (Gizmo button / G key). */
    private void openConnectorGizmo() {
        if (this.minecraft == null || !this.canEdit || selected() == null) {
            return;
        }
        this.minecraft.setScreen(new AnchorConnectorGizmoScreen(this, this.selectedConnector));
    }

    @Override
    public boolean keyPressed(final int keyCode, final int scanCode, final int modifiers) {
        // G opens the connector gizmo — never while typing in an EditBox (letter g must type).
        if (keyCode == InputConstants.KEY_G && !(this.getFocused() instanceof EditBox)
                && this.canEdit && selected() != null) {
            openConnectorGizmo();
            return true;
        }
        return super.keyPressed(keyCode, scanCode, modifiers);
    }

    // ------------------------------------------------------------------
    // Snapshot accessors (connector gizmo round-trip + in-world renderer)
    // ------------------------------------------------------------------

    /** Anchor block position (public: used by the in-world x-ray renderer). */
    public BlockPos anchorPos() {
        return this.pos;
    }

    /** Currently selected connector index, or -1 (public: used by the in-world x-ray renderer). */
    public int selectedConnectorIndex() {
        return this.selectedConnector;
    }

    AnchorRole draftRole() {
        return this.draftRole;
    }

    TemplateRole draftTemplateRole() {
        return this.draftTemplateRole;
    }

    List<AABB> draftBoxes() {
        return this.draftBoxes;
    }

    List<Connector> draftConnectors() {
        return this.draftConnectors;
    }

    String draftName() {
        return this.draftName;
    }

    String draftZone() {
        return this.draftZone;
    }

    /** L-6 (v0.1.49 audit): capture-id draft, carried through the connector gizmo round-trip. */
    String draftCaptureId() {
        return this.draftCaptureId;
    }

    boolean zoneTouched() {
        return this.zoneTouched;
    }

    boolean landmarkRegistered() {
        return this.landmarkRegistered;
    }

    String registeredLandmarkName() {
        return this.registeredLandmarkName;
    }

    String activeMapId() {
        return this.activeMapId;
    }

    /** Restores the zone draft after a gizmo round-trip (before {@code init()} builds the widgets). */
    void carryZoneDraft(final String zone, final boolean touched) {
        this.draftZone = zone == null ? "" : zone;
        this.zoneTouched = touched;
    }

    /**
     * L-6 (v0.1.49 audit): restores the capture-id draft after a gizmo round-trip so a typed template
     * id survives opening/closing the connector gizmo (before {@code init()} builds the capture box).
     */
    void carryCaptureDraft(final String captureId) {
        this.draftCaptureId = captureId == null ? "" : captureId;
    }

    int savedFacing() {
        return this.savedFacing;
    }

    /**
     * Zone shown in the anchor zone box: the draft when set (or explicitly cleared by the user),
     * else the effective capture fallback — first non-empty connector zone, else the synced
     * SERVER-config {@code defaultZone}. Display-only: an untouched box never pins the fallback.
     */
    private String zoneDisplayValue() {
        if (this.zoneTouched || !this.draftZone.isEmpty()) {
            return this.draftZone;
        }
        for (final Connector c : this.draftConnectors) {
            if (c.zoneGroup != null && !c.zoneGroup.isBlank()) {
                return c.zoneGroup.trim();
            }
        }
        return PhysModServerConfig.getMapgenDefaultZone();
    }

    /** Programmatic refresh of the anchor zone box (never marks the draft touched). */
    private void refreshAnchorZoneBox() {
        if (this.anchorZoneBox == null) {
            return;
        }
        this.refreshingZoneBox = true;
        try {
            this.anchorZoneBox.setValue(zoneDisplayValue());
        } finally {
            this.refreshingZoneBox = false;
        }
        this.anchorZoneBox.setEditable(this.canEdit);
    }

    void selectConnector(final int index) {
        this.selectedConnector = index;
    }

    // ------------------------------------------------------------------
    // Widget helpers
    // ------------------------------------------------------------------

    private EditBox makeEditBox(final int x, final int y, final int w, final String value, final int maxLen,
                                @Nullable final String hintKey, final java.util.function.Consumer<String> onChange) {
        final EditBox box = new EditBox(this.font, x, y, w, 16, Component.empty());
        box.setMaxLength(maxLen);
        box.setValue(value == null ? "" : value);
        box.setEditable(this.canEdit);
        if (hintKey != null) {
            box.setHint(Component.translatable(hintKey));
        }
        box.setResponder(s -> {
            if (this.canEdit) {
                onChange.accept(s == null ? "" : s);
            }
        });
        return box;
    }

    private void rebuildBoundsList() {
        if (this.boundsList == null) {
            return;
        }
        this.boundsList.rebuild(this.draftBoxes);
        if (this.clearBoundsBtn != null) {
            this.clearBoundsBtn.active = this.canEdit && !this.draftBoxes.isEmpty();
        }
    }

    private void rebuildConnectorList() {
        if (this.connList == null) {
            return;
        }
        this.connList.rebuild(this.draftConnectors);
        if (this.addConnBtn != null) {
            this.addConnBtn.active = this.canEdit && this.draftConnectors.size() < StructureAnchorBlockEntity.MAX_CONNECTORS;
        }
    }

    private void refreshDetail() {
        final Connector c = selected();
        this.refreshingDetail = true;
        try {
            if (this.dirBtn != null) {
                this.dirBtn.setMessage(dirLabel(c));
                this.dirBtn.active = this.canEdit && c != null;
            }
            if (this.jointBtn != null) {
                this.jointBtn.setMessage(jointLabel(c != null ? c.joint : StructureAnchorBlockEntity.JOINT_ROLLABLE));
                this.jointBtn.active = this.canEdit && c != null;
            }
            if (this.gizmoBtn != null) {
                this.gizmoBtn.active = this.canEdit && c != null;
            }
            if (this.typeCycleBtn != null) {
                this.typeCycleBtn.active = this.canEdit && c != null;
            }
            if (this.zoneCycleBtn != null) {
                this.zoneCycleBtn.active = this.canEdit && c != null;
            }
            setBox(this.offXBox, c == null ? "" : fmt(c.relOffsetX));
            setBox(this.offYBox, c == null ? "" : fmt(c.relOffsetY));
            setBox(this.offZBox, c == null ? "" : fmt(c.relOffsetZ));
            setBox(this.typeBox, c == null ? "" : c.connectorType);
            setBox(this.zoneBox, c == null ? "" : c.zoneGroup);
            setBox(this.targetBox, c == null || c.targetRef == null ? "" : c.targetRef);
            setBox(this.tagBox, c == null || c.tag == null ? "" : c.tag);
            refreshAnchorZoneBox();
        } finally {
            this.refreshingDetail = false;
        }
    }

    private void setBox(@Nullable final EditBox box, final String value) {
        if (box != null) {
            box.setValue(value);
            box.setEditable(this.canEdit && selected() != null);
        }
    }

    private static Component dirLabel(@Nullable final Connector c) {
        final Direction dir = Direction.from3DDataValue(c == null ? Direction.NORTH.ordinal() : Mth.clamp(c.direction, 0, 5));
        return Component.translatable("gui.frontmine.anchor.connector.dir", dir.getName().toUpperCase(Locale.ROOT));
    }

    private static Component jointLabel(final int joint) {
        return Component.translatable("gui.frontmine.anchor.connector.joint",
                Component.translatable(joint == StructureAnchorBlockEntity.JOINT_ALIGNED
                        ? "gui.frontmine.anchor.joint.aligned" : "gui.frontmine.anchor.joint.rollable"));
    }

    private static String fmt(final double v) {
        return String.format(Locale.ROOT, "%.2f", v);
    }

    private static String fmt1(final double v) {
        return String.format(Locale.ROOT, "%.1f", v);
    }

    private static String connectorSummary(final int index, final Connector c) {
        final Direction dir = Direction.from3DDataValue(Mth.clamp(c.direction, 0, 5));
        final String joint = c.joint == StructureAnchorBlockEntity.JOINT_ALIGNED ? "A" : "R";
        final String target = c.targetRef == null || c.targetRef.isEmpty() ? "-" : c.targetRef;
        // M-2 (v0.1.49 audit): an empty type sanitizes to the room_door default and an empty zone is
        // auto-derived — show those truthfully instead of a bare "?" placeholder.
        final String type = c.connectorType.isEmpty() ? Connector.DEFAULT_TYPE : c.connectorType;
        final String zone = c.zoneGroup.isEmpty() ? "-" : c.zoneGroup;
        final String tagPart = c.tag == null || c.tag.isEmpty() ? "" : " #" + c.tag;
        return "#" + index + " " + dir.getName().toUpperCase(Locale.ROOT)
                + " " + type + " [" + zone + "]" + tagPart + " " + joint + " → " + target;
    }

    // ------------------------------------------------------------------
    // Rendering
    // ------------------------------------------------------------------

    @Override
    public void renderBackground(final GuiGraphics graphics) {
        super.renderBackground(graphics);
        final int l = this.panelLeft;
        final int t = this.panelTop;
        final int r = l + this.panelW;
        final int b = t + this.panelH;
        // Playtest fix: SOLID panel behind all controls — text must never float over the live
        // world. 0xF0 (~94% opaque) over the vanilla world gradient; 2px-rounded corners.
        graphics.fill(l + 2, t, r - 2, b, 0xF0101418);
        graphics.fill(l, t + 2, r, b - 2, 0xF0101418);
        graphics.fill(l + 1, t + 1, l + 2, t + 2, 0xF0101418);
        graphics.fill(r - 2, t + 1, r - 1, t + 2, 0xF0101418);
        graphics.fill(l + 1, b - 2, l + 2, b - 1, 0xF0101418);
        graphics.fill(r - 2, b - 2, r - 1, b - 1, 0xF0101418);
        // Header strip + solid section boxes (bounds / connectors / selected-connector detail).
        graphics.fill(l + 2, t, r - 2, t + 28, 0xFF1B2430);
        graphics.fill(l + 2, t + 28, r - 2, t + 29, 0xFF3A4A5A);
        drawSectionBox(graphics, l + 4, this.boundsSectionTop, r - 4, this.boundsSectionBottom);
        drawSectionBox(graphics, l + 4, this.connSectionTop, r - 4, this.connSectionBottom);
        drawSectionBox(graphics, l + 4, this.detailSectionTop, r - 4, this.detailSectionBottom);
        drawSectionBox(graphics, l + 4, this.captureSectionTop, r - 4, this.captureSectionBottom);
        // Outer border
        graphics.fill(l - 1, t - 1, r + 1, t, 0xFF3A4A5A);
        graphics.fill(l - 1, b, r + 1, b + 1, 0xFF3A4A5A);
        graphics.fill(l - 1, t, l, b, 0xFF3A4A5A);
        graphics.fill(r, t, r + 1, b, 0xFF3A4A5A);
    }

    private static void drawSectionBox(final GuiGraphics g, final int x0, final int y0, final int x1, final int y1) {
        if (y1 <= y0 || x1 <= x0) {
            return;
        }
        g.fill(x0, y0, x1, y1, 0xFF151B23);
        g.fill(x0, y0, x1, y0 + 1, 0xFF2A3644);
        g.fill(x0, y1 - 1, x1, y1, 0xFF2A3644);
        g.fill(x0, y0, x0 + 1, y1, 0xFF2A3644);
        g.fill(x1 - 1, y0, x1, y1, 0xFF2A3644);
    }

    @Override
    public void render(final GuiGraphics graphics, final int mouseX, final int mouseY, final float partialTick) {
        // 1.20.1 Screen.render does NOT call renderBackground automatically — the panel override
        // was dead code (playtest: text floated over the live world). Invoke it explicitly first.
        this.renderBackground(graphics);
        super.render(graphics, mouseX, mouseY, partialTick);
        final int left = this.panelLeft;
        final int top = this.panelTop;
        graphics.drawString(this.font, this.getTitle(), left + 8, top + 8, 0xFFFFFF, false);
        graphics.drawString(this.font, Component.translatable("gui.frontmine.anchor.pos",
                this.pos.getX(), this.pos.getY(), this.pos.getZ()), left + 8, top + 19, 0xA0A0A0, false);
        final Component mapLabel = Component.translatable("gui.frontmine.anchor.map",
                this.activeMapId.isEmpty() ? "default" : this.activeMapId);
        graphics.drawString(this.font, mapLabel,
                left + this.panelW - 8 - this.font.width(mapLabel), top + 19, 0x90B0FF, false);
        graphics.drawString(this.font, Component.translatable("gui.frontmine.anchor.bounds", this.draftBoxes.size()),
                left + 8, this.boundsLabelY, 0xFFD080, false);
        final Component hint = Component.translatable("gui.frontmine.anchor.bounds.hint");
        graphics.drawString(this.font, this.font.plainSubstrByWidth(hint.getString(), this.panelW - 16),
                left + 8, this.hintY, 0x808080, false);
        graphics.drawString(this.font, Component.translatable("gui.frontmine.anchor.connectors", this.draftConnectors.size()),
                left + 8, this.connLabelY, 0xFFD080, false);
        graphics.drawString(this.font, Component.translatable("gui.frontmine.anchor.transform", currentRotationDeg()),
                left + 8, this.infoY, 0x90B0FF, false);
        if (this.anchorZoneBox != null) {
            graphics.drawString(this.font, Component.translatable("gui.frontmine.anchor.zone"),
                    left + 8, this.zoneLabelY + 4, 0xFFD080, false);
        }
    }

    /** Rotation preview: current in-world FACING vs the bind-time saved facing (0/90/180/270 CW). */
    private int currentRotationDeg() {
        return ((this.cachedFacing - this.savedFacing) & 3) * 90;
    }

    @Override
    public void tick() {
        super.tick();
        refreshCachedFacing();
        refreshCapturedTemplate();
    }

    /**
     * Server-owned capture link: read from the client BE once per client tick (same pattern as
     * {@link #refreshCachedFacing()}) so the Register button enables right after a GUI capture
     * without reopening the editor. Client lookups never force-load chunks.
     */
    private void refreshCapturedTemplate() {
        if (this.minecraft == null || this.minecraft.level == null) {
            return;
        }
        if (this.minecraft.level.getBlockEntity(this.pos) instanceof StructureAnchorBlockEntity be) {
            final String id = be.getCapturedTemplateId();
            if (!id.equals(this.capturedTemplateId)) {
                this.capturedTemplateId = id;
                updateLandmarkButton();
            }
        }
    }

    /**
     * L1 (v0.1.44 audit): reads the anchor's FACING once per client tick instead of a
     * {@code getBlockEntity} lookup on every rendered frame. Client {@code getBlockState} never
     * force-loads chunks; an unloaded/missing anchor falls back to the bind-time saved facing.
     */
    private void refreshCachedFacing() {
        if (this.minecraft != null && this.minecraft.level != null) {
            final BlockState state = this.minecraft.level.getBlockState(this.pos);
            if (state.hasProperty(StructureAnchorBlock.FACING)) {
                this.cachedFacing = state.getValue(StructureAnchorBlock.FACING).get2DDataValue();
                return;
            }
        }
        this.cachedFacing = this.savedFacing;
    }

    @Override
    public boolean isPauseScreen() {
        return false;
    }

    // ------------------------------------------------------------------
    // Bounds list (read-only boxes + remove; add/cut is wand-driven)
    // ------------------------------------------------------------------

    private final class BoundsList extends ObjectSelectionList<BoundsRow> {
        BoundsList(final Minecraft mc, final int w, final int h, final int top, final int bottom, final int itemH) {
            super(mc, w, h, top, bottom, itemH);
            setRenderBackground(false);
            setRenderTopAndBottom(false);
        }

        @Override
        public int getRowWidth() {
            return this.width - 8;
        }

        @Override
        protected int getScrollbarPosition() {
            return this.x1 - 5;
        }

        // clearEntries/addEntry are protected in AbstractSelectionList; expose a rebuild inside the subclass.
        void rebuild(final java.util.List<net.minecraft.world.phys.AABB> boxes) {
            clearEntries();
            for (int i = 0; i < boxes.size(); i++) {
                addEntry(new BoundsRow(i, boxes.get(i)));
            }
        }
    }

    private final class BoundsRow extends ObjectSelectionList.Entry<BoundsRow> {
        private final int index;
        private final AABB box;
        private int rowLeft;
        private int rowTop;
        private int rowWidth;

        BoundsRow(final int index, final AABB box) {
            this.index = index;
            this.box = box;
        }

        @Override
        public void render(final GuiGraphics graphics, final int index, final int top, final int left,
                           final int width, final int height, final int mouseX, final int mouseY,
                           final boolean hovered, final float partialTick) {
            this.rowLeft = left;
            this.rowTop = top;
            this.rowWidth = width;
            if (hovered) {
                graphics.fill(left, top, left + width, top + height, 0x22FFFFFF);
            }
            final String text = "#" + this.index + " (" + fmt1(this.box.minX) + ", " + fmt1(this.box.minY) + ", "
                    + fmt1(this.box.minZ) + ") → (" + fmt1(this.box.maxX) + ", " + fmt1(this.box.maxY) + ", "
                    + fmt1(this.box.maxZ) + ")";
            final String trimmed = AnchorEditorScreen.this.font.plainSubstrByWidth(text, width - 24);
            graphics.drawString(AnchorEditorScreen.this.font, trimmed, left + 3, top + 3, 0xFFE0E0E0, false);
            if (AnchorEditorScreen.this.canEdit) {
                drawRowBtn(graphics, left + width - 17, top + 1, 14, "X", 0xFFFF5555);
            }
        }

        @Override
        public boolean mouseClicked(final double mouseX, final double mouseY, final int button) {
            if (button != 0 || !AnchorEditorScreen.this.canEdit) {
                return false;
            }
            final int bx = this.rowLeft + this.rowWidth - 17;
            if (mouseX >= bx && mouseX <= bx + 14 && mouseY >= this.rowTop + 1 && mouseY <= this.rowTop + 13) {
                AnchorEditorScreen.this.draftBoxes.remove(this.index);
                rebuildBoundsList();
                return true;
            }
            return true;
        }

        @Override
        public Component getNarration() {
            return Component.literal("Bounds box " + this.index);
        }
    }

    // ------------------------------------------------------------------
    // Connector list (select + remove; details edited in the panel below)
    // ------------------------------------------------------------------

    private final class ConnectorList extends ObjectSelectionList<ConnectorRow> {
        ConnectorList(final Minecraft mc, final int w, final int h, final int top, final int bottom, final int itemH) {
            super(mc, w, h, top, bottom, itemH);
            setRenderBackground(false);
            setRenderTopAndBottom(false);
        }

        @Override
        public int getRowWidth() {
            return this.width - 8;
        }

        @Override
        protected int getScrollbarPosition() {
            return this.x1 - 5;
        }

        // clearEntries/addEntry are protected in AbstractSelectionList; expose a rebuild inside the subclass.
        void rebuild(final java.util.List<Connector> connectors) {
            clearEntries();
            for (int i = 0; i < connectors.size(); i++) {
                addEntry(new ConnectorRow(i, connectors.get(i)));
            }
        }
    }

    private final class ConnectorRow extends ObjectSelectionList.Entry<ConnectorRow> {
        private final int index;
        private final Connector connector;
        private int rowLeft;
        private int rowTop;
        private int rowWidth;

        ConnectorRow(final int index, final Connector connector) {
            this.index = index;
            this.connector = connector;
        }

        @Override
        public void render(final GuiGraphics graphics, final int index, final int top, final int left,
                           final int width, final int height, final int mouseX, final int mouseY,
                           final boolean hovered, final float partialTick) {
            this.rowLeft = left;
            this.rowTop = top;
            this.rowWidth = width;
            final boolean selected = this.index == AnchorEditorScreen.this.selectedConnector;
            if (selected) {
                graphics.fill(left, top, left + width, top + height, 0x5533AAFF);
            } else if (hovered) {
                graphics.fill(left, top, left + width, top + height, 0x22FFFFFF);
            }
            final String text = connectorSummary(this.index, this.connector);
            final String trimmed = AnchorEditorScreen.this.font.plainSubstrByWidth(text, width - 24);
            graphics.drawString(AnchorEditorScreen.this.font, trimmed, left + 3, top + 4,
                    selected ? 0xFFFFFF55 : 0xFFE0E0E0, false);
            if (AnchorEditorScreen.this.canEdit) {
                drawRowBtn(graphics, left + width - 17, top + 2, 14, "X", 0xFFFF5555);
            }
        }

        @Override
        public boolean mouseClicked(final double mouseX, final double mouseY, final int button) {
            if (button != 0) {
                return false;
            }
            final int bx = this.rowLeft + this.rowWidth - 17;
            if (AnchorEditorScreen.this.canEdit
                    && mouseX >= bx && mouseX <= bx + 14 && mouseY >= this.rowTop + 2 && mouseY <= this.rowTop + 14) {
                removeConnector(this.index);
                return true;
            }
            AnchorEditorScreen.this.selectedConnector = this.index;
            rebuildConnectorList();
            refreshDetail();
            return true;
        }

        @Override
        public Component getNarration() {
            return Component.literal(connectorSummary(this.index, this.connector));
        }
    }

    private void drawRowBtn(final GuiGraphics g, final int x, final int y, final int w, final String text, final int color) {
        g.fill(x, y, x + w, y + 12, 0x66202428);
        g.drawCenteredString(this.font, text, x + w / 2, y + 2, color);
    }
}
