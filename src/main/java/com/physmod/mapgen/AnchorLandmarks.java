package com.physmod.mapgen;

import com.physmod.mapgen.data.MapgenSavedData;
import com.physmod.mapgen.data.TemplateLibrary;
import com.physmod.mapgen.model.LandmarkRecord;
import com.physmod.mapgen.model.MapTemplate;
import com.physmod.mapgen.model.PlacedNode;
import com.physmod.structure.AnchorRole;
import com.physmod.structure.StructureAnchorBlockEntity;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.Mirror;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.phys.AABB;
import org.jetbrains.annotations.Nullable;

/**
 * Shared server-side "register an existing in-world structure as an ACTIVE LANDMARK" pipeline
 * (landmark {@code addanchor} command + anchor editor Register button). The anchor must carry a
 * captured template link ({@link StructureAnchorBlockEntity#getCapturedTemplateId()}, set by
 * {@link MapgenCapture#captureAnchor}) and have role {@link AnchorRole#LANDMARK}.
 *
 * <p>Registration into the ACTIVE map of {@link MapgenSavedData}:
 * <ul>
 *   <li>a {@link LandmarkRecord} at the anchor (root) position — the planner places landmark
 *       templates first at {@code pos - transform(rootOffset)}, so the record reproduces the
 *       in-world build exactly;</li>
 *   <li>rotation = the FACING delta since capture ({@code currentFacing - capturedFacing}),
 *       mirror {@link Mirror#NONE} (anchors store no mirror);</li>
 *   <li>a protective landmark {@link PlacedNode} (idempotent) so {@code regen} skips re-placing the
 *       already-existing build ({@code landmarkAlreadyPlaced}) and {@code clear}/{@code regen}
 *       protect its hull from neighboring clears.</li>
 * </ul>
 *
 * <p>Server-thread only; callers validate permissions/range/loaded chunks for packet paths.
 */
public final class AnchorLandmarks {

    /** Registration outcome: success flag + user feedback (translatable) + the record on success. */
    public record Result(boolean ok, Component message, @Nullable LandmarkRecord record) {

        static Result ok(final Component message, final LandmarkRecord record) {
            return new Result(true, message, record);
        }

        static Result fail(final Component message) {
            return new Result(false, message, null);
        }
    }

    private AnchorLandmarks() {
    }

    /**
     * Registers the anchor's captured template as a landmark of the active map.
     *
     * @param nameArg explicit landmark name, or null/blank to default to the anchor's landmark name,
     *                else the captured template id
     */
    public static Result register(final ServerLevel level, final StructureAnchorBlockEntity anchor,
                                  @Nullable final String nameArg) {
        if (anchor.getRole() != AnchorRole.LANDMARK) {
            return Result.fail(Component.translatable("command.frontmine.mapgen.landmark.not_landmark"));
        }
        final String templateId = anchor.getCapturedTemplateId();
        if (templateId.isEmpty()) {
            return Result.fail(Component.translatable("command.frontmine.mapgen.landmark.not_captured"));
        }
        final TemplateLibrary lib = TemplateLibrary.get(level.getServer());
        final MapTemplate tpl = lib.loadTemplate(templateId);
        if (tpl == null) {
            return Result.fail(Component.translatable("command.frontmine.mapgen.template.not_found", templateId));
        }
        String name = nameArg == null ? "" : nameArg.trim();
        if (name.isEmpty()) {
            name = anchor.getLandmarkName().trim();
        }
        if (name.isEmpty()) {
            name = templateId;
        }
        if (name.length() > StructureAnchorBlockEntity.MAX_NAME_LEN) {
            return Result.fail(Component.translatable("command.frontmine.mapgen.landmark.bad_name", name));
        }

        // Rotation since capture: the template is the capture-time snapshot; the in-world build may
        // have been rotated (in-place or via paste) since. Anchors store no mirror → Mirror.NONE.
        final int capturedFacing = anchor.getCapturedFacing();
        final int rotSteps = capturedFacing < 0 ? 0 : (anchor.getCurrentFacing() - capturedFacing) & 3;
        final Rotation rotation = Rotation.values()[rotSteps];
        final Mirror mirror = Mirror.NONE;
        final BlockPos anchorPos = anchor.getBlockPos();
        final String zone = tpl.zoneGroup();

        final MapgenSavedData data = MapgenSavedData.get(level);
        final LandmarkRecord rec = new LandmarkRecord(name, templateId, anchorPos, rotation, mirror, zone, anchorPos);
        // L-5 (v0.1.49 audit): remember any prior record under this name so a registry-full rollback
        // restores it instead of deleting a pre-existing landmark.
        LandmarkRecord prior = null;
        for (final LandmarkRecord existing : data.landmarks()) {
            if (existing.name().equals(rec.name())) {
                prior = existing;
                break;
            }
        }
        if (!data.addLandmark(rec)) {
            return Result.fail(Component.translatable("command.frontmine.mapgen.landmark_cap"));
        }

        // Protective placed-node record (idempotent): pos is the placement ORIGIN (min corner),
        // matching TemplatePlacer's registry convention, so regen's landmarkAlreadyPlaced matches.
        final BlockPos origin = anchorPos.subtract(
                MapgenTransform.transformBlockPos(tpl.rootOffset(), rotation, mirror));
        boolean alreadyRegistered = false;
        for (final PlacedNode node : data.placedNodes()) {
            if (node.landmark && node.templateId.equals(templateId) && node.pos.equals(origin)) {
                alreadyRegistered = true;
                break;
            }
        }
        if (!alreadyRegistered) {
            final PlacedNode node = new PlacedNode(0, templateId, origin, rotation, mirror, zone, tpl.role(), true);
            for (final AABB box : tpl.transformedBounds(rotation, mirror)) {
                node.bounds.add(box.move(origin));
            }
            for (int i = 0; i < tpl.connectors().size(); i++) {
                node.connectorUsed.add(Boolean.FALSE);
            }
            // L-5 (v0.1.49 audit): a full placed-node registry must FAIL the registration and roll back
            // the landmark record — otherwise the landmark would exist without its protective node, so
            // regen would double-place the build and clear would not protect its hull.
            if (!data.addPlacedNode(node)) {
                if (prior != null) {
                    data.addLandmark(prior);
                } else {
                    data.removeLandmark(rec.name());
                }
                return Result.fail(Component.translatable("command.frontmine.mapgen.landmark.registry_full",
                        MapgenSavedData.MAX_PLACED_NODES));
            }
        }

        // Align the anchor's landmark name with the registration so the planner's in-world anchor
        // discovery resolves the SAME record (name-keyed) instead of a Rotation.NONE duplicate.
        if (anchor.getLandmarkName().isEmpty()) {
            anchor.setLandmarkName(name);
        }
        return Result.ok(Component.translatable("command.frontmine.mapgen.landmark.added_anchor",
                name, anchorPos.getX(), anchorPos.getY(), anchorPos.getZ(),
                templateId, rotSteps * 90, data.activeMapId()), rec);
    }

    /** The active-map landmark record registered for this anchor's captured template, or null. */
    @Nullable
    public static LandmarkRecord findRegistration(final MapgenSavedData data, final BlockPos anchorPos,
                                                  final String templateId) {
        if (templateId == null || templateId.isEmpty()) {
            return null;
        }
        for (final LandmarkRecord rec : data.landmarks()) {
            if (rec.templateId().equals(templateId) && rec.pos().equals(anchorPos)) {
                return rec;
            }
        }
        return null;
    }
}