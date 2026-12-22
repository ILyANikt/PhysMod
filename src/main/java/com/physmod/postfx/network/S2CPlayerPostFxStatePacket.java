package com.physmod.postfx.network;

import com.physmod.postfx.model.PlayerEffectLayer;
import com.physmod.postfx.model.PostFxBlendMode;
import com.physmod.postfx.model.PostFxPreset;
import com.physmod.postfx.model.PostFxRenderLayer;
import com.physmod.postfx.model.VisualFieldConfig;
import com.physmod.postfx.model.WorldAtmosphereConfig;
import com.physmod.postfx.model.ZoneEffectLayer;
import net.minecraft.core.BlockPos;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.fml.DistExecutor;
import net.minecraftforge.network.NetworkEvent;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;

/**
 * S2C: per-player authoritative PostFX state sent strictly to the affected {@link net.minecraft.server.level.ServerPlayer}.
 *
 * <p>Carries:
 * <ul>
 *   <li>{@code serverGameTime}: server tick timestamp so client envelopes align seamlessly.</li>
 *   <li>{@code zones}: only Visual Fields currently containing this player AND passing {@code ZoneFilter.allows(player)}.</li>
 *   <li>{@code playerLayers}: only targeted command layers active on THIS player.</li>
 *   <li>{@code activeAtmosphere}: highest-priority active {@link WorldAtmosphereConfig} (targeted command
 *       override &gt; highest-priority active Visual Field zone) plus its fade-in/fade-out durations.</li>
 * </ul>
 */
public record S2CPlayerPostFxStatePacket(
        long serverGameTime,
        List<ActiveZoneSnapshot> zones,
        List<PlayerEffectLayer> playerLayers,
        @Nullable WorldAtmosphereConfig activeAtmosphere,
        int atmoFadeInTicks,
        int atmoFadeOutTicks
) {
    public static final int MAX_ACTIVE_ZONES = 32;

    public record ActiveZoneSnapshot(
            BlockPos anchorPos,
            int layerIndex,
            int priority,
            float strength,
            float edgeWeight,
            int fadeInTicks,
            int fadeOutTicks,
            @Nullable PostFxBlendMode overrideBlend,
            @Nullable PostFxRenderLayer overrideLayer,
            PostFxPreset resolvedPreset
    ) {
        public void toBuf(final FriendlyByteBuf buf) {
            buf.writeBlockPos(this.anchorPos);
            buf.writeVarInt(Math.max(0, Math.min(ZoneEffectLayer.MAX_LAYERS - 1, this.layerIndex)));
            buf.writeVarInt(this.priority);
            buf.writeFloat(clamp01(this.strength));
            buf.writeFloat(clamp01(this.edgeWeight));
            buf.writeVarInt(Math.max(0, Math.min(VisualFieldConfig.MAX_FADE_TICKS, this.fadeInTicks)));
            buf.writeVarInt(Math.max(0, Math.min(VisualFieldConfig.MAX_FADE_TICKS, this.fadeOutTicks)));
            buf.writeBoolean(this.overrideBlend != null);
            if (this.overrideBlend != null) {
                buf.writeVarInt(this.overrideBlend.id());
            }
            buf.writeBoolean(this.overrideLayer != null);
            if (this.overrideLayer != null) {
                buf.writeVarInt(this.overrideLayer.id());
            }
            this.resolvedPreset.toBuf(buf);
        }

        public static ActiveZoneSnapshot fromBuf(final FriendlyByteBuf buf) {
            final BlockPos pos = buf.readBlockPos().immutable();
            final int layerIndex = Math.max(0, Math.min(ZoneEffectLayer.MAX_LAYERS - 1, buf.readVarInt()));
            final int priority = Math.max(VisualFieldConfig.MIN_PRIORITY,
                    Math.min(VisualFieldConfig.MAX_PRIORITY, buf.readVarInt()));
            final float strength = clamp01(buf.readFloat());
            final float edgeWeight = clamp01(buf.readFloat());
            final int fadeIn = Math.max(0, Math.min(VisualFieldConfig.MAX_FADE_TICKS, buf.readVarInt()));
            final int fadeOut = Math.max(0, Math.min(VisualFieldConfig.MAX_FADE_TICKS, buf.readVarInt()));
            final PostFxBlendMode ovBlend = buf.readBoolean() ? PostFxBlendMode.fromId(buf.readVarInt()) : null;
            final PostFxRenderLayer ovLayer = buf.readBoolean() ? PostFxRenderLayer.fromId(buf.readVarInt()) : null;
            final PostFxPreset preset = PostFxPreset.fromBuf(buf);
            return new ActiveZoneSnapshot(pos, layerIndex, priority, strength, edgeWeight, fadeIn, fadeOut, ovBlend, ovLayer, preset);
        }

        private static float clamp01(final float v) {
            return Float.isFinite(v) ? Math.max(0.0f, Math.min(1.0f, v)) : 0.0f;
        }
    }

    public static void encode(final S2CPlayerPostFxStatePacket msg, final FriendlyByteBuf buf) {
        buf.writeVarLong(Math.max(0L, msg.serverGameTime));
        final int zCount = Math.min(msg.zones.size(), MAX_ACTIVE_ZONES);
        buf.writeVarInt(zCount);
        for (int i = 0; i < zCount; i++) {
            msg.zones.get(i).toBuf(buf);
        }
        final int lCount = Math.min(msg.playerLayers.size(), PlayerEffectLayer.MAX_LAYERS_PER_PLAYER);
        buf.writeVarInt(lCount);
        for (int i = 0; i < lCount; i++) {
            msg.playerLayers.get(i).toBuf(buf);
        }
        // Non-null inactive configs are explicit "suppress default astro" overrides and must sync too.
        final boolean hasAtmo = msg.activeAtmosphere != null;
        buf.writeBoolean(hasAtmo);
        if (hasAtmo) {
            msg.activeAtmosphere.toBuf(buf);
        }
        buf.writeVarInt(Math.max(0, Math.min(VisualFieldConfig.MAX_FADE_TICKS, msg.atmoFadeInTicks)));
        buf.writeVarInt(Math.max(0, Math.min(VisualFieldConfig.MAX_FADE_TICKS, msg.atmoFadeOutTicks)));
    }

    public static S2CPlayerPostFxStatePacket decode(final FriendlyByteBuf buf) {
        final long gameTime = Math.max(0L, buf.readVarLong());
        final int zCount = buf.readVarInt();
        if (zCount < 0 || zCount > MAX_ACTIVE_ZONES) {
            throw new IllegalArgumentException("Invalid active zone count: " + zCount);
        }
        final List<ActiveZoneSnapshot> zones = new ArrayList<>(zCount);
        for (int i = 0; i < zCount; i++) {
            zones.add(ActiveZoneSnapshot.fromBuf(buf));
        }
        final int lCount = buf.readVarInt();
        if (lCount < 0 || lCount > PlayerEffectLayer.MAX_LAYERS_PER_PLAYER) {
            throw new IllegalArgumentException("Invalid player effect layer count: " + lCount);
        }
        final List<PlayerEffectLayer> layers = new ArrayList<>(lCount);
        for (int i = 0; i < lCount; i++) {
            layers.add(PlayerEffectLayer.fromBuf(buf));
        }
        final WorldAtmosphereConfig activeAtmo = buf.readBoolean()
                ? WorldAtmosphereConfig.fromBuf(buf)
                : null;
        final int atmoFadeIn = Math.max(0, Math.min(VisualFieldConfig.MAX_FADE_TICKS, buf.readVarInt()));
        final int atmoFadeOut = Math.max(0, Math.min(VisualFieldConfig.MAX_FADE_TICKS, buf.readVarInt()));
        return new S2CPlayerPostFxStatePacket(gameTime, zones, layers, activeAtmo, atmoFadeIn, atmoFadeOut);
    }

    public static void handle(final S2CPlayerPostFxStatePacket msg, final Supplier<NetworkEvent.Context> ctx) {
        final NetworkEvent.Context context = ctx.get();
        if (!context.getDirection().getReceptionSide().isClient()) {
            context.setPacketHandled(true);
            return;
        }
        context.enqueueWork(() -> DistExecutor.unsafeRunWhenOn(Dist.CLIENT,
                () -> () -> com.physmod.postfx.client.ClientPostFxManager.onPlayerState(msg)));
        context.setPacketHandled(true);
    }
}
