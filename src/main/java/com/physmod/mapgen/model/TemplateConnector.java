package com.physmod.mapgen.model;

import net.minecraft.core.Direction;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.Tag;
import net.minecraft.util.Mth;
import org.jetbrains.annotations.Nullable;

/**
 * Immutable typed socket captured from a {@link com.physmod.structure.StructureAnchorBlockEntity.Connector}
 * (mapgen 13.2). Offsets are <b>relative to the template root anchor center</b> (the anchor block center
 * at {@link MapTemplate#rootOffset()}), in template-local space; the planner transforms them into world
 * space with {@link com.physmod.mapgen.MapgenTransform}.
 *
 * <p>NBT keys mirror the anchor connector schema ({@code RelX/RelY/RelZ/Direction/Type/Zone/Joint/Target})
 * so captured metadata round-trips losslessly.
 *
 * @param relX      offset X from root anchor center (blocks)
 * @param relY      offset Y from root anchor center (blocks)
 * @param relZ      offset Z from root anchor center (blocks)
 * @param direction outward facing of the socket
 * @param type      connector type id (see {@link com.physmod.mapgen.gen.ConnectorMatcher})
 * @param zone      zone group id (cross-zone joins only via {@code airlock_transition})
 * @param joint     {@link #JOINT_ROLLABLE} or {@link #JOINT_ALIGNED} (aligned locks the attached rotation)
 * @param targetRef optional target structure / landmark reference at join time
 */
public record TemplateConnector(
        double relX, double relY, double relZ,
        Direction direction, String type, String zone,
        int joint, @Nullable String targetRef,
        String tag
) {
    public static final int JOINT_ROLLABLE = 0;
    public static final int JOINT_ALIGNED = 1;
    public static final int MAX_NAME_LEN = 64;
    /** Maximum length of the optional socket tag (mapgen 13.9). */
    public static final int MAX_SOCKET_TAG_LEN = 32;
    public static final double MAX_OFFSET = 1024.0d;
    /** Empty connector types never match in {@code ConnectorMatcher} — default to the basic door type. */
    public static final String DEFAULT_TYPE = "room_door";

    /** Legacy 8-argument constructor delegating to an empty socket tag. */
    public TemplateConnector(final double relX, final double relY, final double relZ,
                             final Direction direction, final String type, final String zone,
                             final int joint, @Nullable final String targetRef) {
        this(relX, relY, relZ, direction, type, zone, joint, targetRef, "");
    }

    public TemplateConnector {
        relX = clampOffset(relX);
        relY = clampOffset(relY);
        relZ = clampOffset(relZ);
        direction = direction == null ? Direction.NORTH : direction;
        type = clean(type);
        if (type.isEmpty()) {
            type = DEFAULT_TYPE;
        }
        zone = clean(zone);
        joint = joint == JOINT_ALIGNED ? JOINT_ALIGNED : JOINT_ROLLABLE;
        targetRef = targetRef == null || targetRef.isBlank() ? null : clean(targetRef);
        tag = cleanTag(tag);
    }

    public boolean isAligned() {
        return this.joint == JOINT_ALIGNED;
    }

    public CompoundTag toTag() {
        final CompoundTag t = new CompoundTag();
        t.putDouble("RelX", this.relX);
        t.putDouble("RelY", this.relY);
        t.putDouble("RelZ", this.relZ);
        t.putInt("Direction", this.direction.get3DDataValue());
        t.putString("Type", this.type);
        t.putString("Zone", this.zone);
        t.putInt("Joint", this.joint);
        if (this.targetRef != null) {
            t.putString("Target", this.targetRef);
        }
        if (!this.tag.isEmpty()) {
            t.putString("Tag", this.tag);
        }
        return t;
    }

    public static TemplateConnector fromTag(final CompoundTag t) {
        final int dir = Mth.clamp(t.getInt("Direction"), 0, 5);
        return new TemplateConnector(
                t.getDouble("RelX"), t.getDouble("RelY"), t.getDouble("RelZ"),
                Direction.from3DDataValue(dir),
                t.getString("Type"), t.getString("Zone"),
                t.getInt("Joint"),
                t.contains("Target", Tag.TAG_STRING) ? t.getString("Target") : null,
                t.contains("Tag", Tag.TAG_STRING) ? t.getString("Tag") : "");
    }

    /** Builds a connector from the mutable anchor record, rebasing its offset onto a new root center. */
    public static TemplateConnector fromAnchor(final com.physmod.structure.StructureAnchorBlockEntity.Connector c,
                                               final double shiftX, final double shiftY, final double shiftZ) {
        return new TemplateConnector(
                c.relOffsetX + shiftX, c.relOffsetY + shiftY, c.relOffsetZ + shiftZ,
                Direction.from3DDataValue(Mth.clamp(c.direction, 0, 5)),
                c.connectorType, c.zoneGroup, c.joint, c.targetRef, c.tag);
    }

    /** Normalizes a socket tag: trim, lowercase, keep {@code [a-z0-9_.-]}, truncate to {@link #MAX_SOCKET_TAG_LEN}. */
    public static String cleanTag(@Nullable final String s) {
        if (s == null) {
            return "";
        }
        final String lower = s.trim().toLowerCase(java.util.Locale.ROOT);
        if (lower.isEmpty()) {
            return "";
        }
        final StringBuilder sb = new StringBuilder(Math.min(lower.length(), MAX_SOCKET_TAG_LEN));
        for (int i = 0; i < lower.length() && sb.length() < MAX_SOCKET_TAG_LEN; i++) {
            final char ch = lower.charAt(i);
            if ((ch >= 'a' && ch <= 'z') || (ch >= '0' && ch <= '9')
                    || ch == '_' || ch == '.' || ch == '-') {
                sb.append(ch);
            }
        }
        return sb.toString();
    }

    private static double clampOffset(final double v) {
        return Double.isFinite(v) ? Mth.clamp(v, -MAX_OFFSET, MAX_OFFSET) : 0.0d;
    }

    private static String clean(final String s) {
        if (s == null) {
            return "";
        }
        final String trimmed = s.trim();
        return trimmed.length() <= MAX_NAME_LEN ? trimmed : trimmed.substring(0, MAX_NAME_LEN);
    }
}
