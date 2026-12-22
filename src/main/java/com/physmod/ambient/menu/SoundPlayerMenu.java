package com.physmod.ambient.menu;

import com.physmod.ambient.content.SoundPlayerBlockEntity;
import com.physmod.ambient.play.PlaylistMode;
import net.minecraft.core.BlockPos;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.ContainerData;
import net.minecraft.world.inventory.ContainerLevelAccess;
import net.minecraft.world.inventory.SimpleContainerData;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;

/**
 * Configuration menu for a Sound Player. Carries no item slots — it is a pure config editor.
 *
 * <p>Integer config (mode, volume, fade mode, time gate, weather gate) syncs through
 * {@link ContainerData} (floats are scaled to ints elsewhere). The ordered track-id list is sent in
 * the {@code openScreen} extra buffer at open time and edited optimistically on the client; every
 * change is committed through a validated {@code C2SUpdateConfigPacket} (the server BE stays the
 * source of truth).
 *
 * <p>Server construction reads the live BE; client construction reads the network snapshot.
 */
public class SoundPlayerMenu extends AbstractContainerMenu {

    public static final int DATA_COUNT = 13;
    public static final int IDX_MODE = 0;
    public static final int IDX_VOLUME = 1;
    public static final int IDX_FADE = 2;
    public static final int IDX_TIME = 3;
    public static final int IDX_WEATHER = 4;
    public static final int IDX_MUTE_VANILLA = 5;
    public static final int IDX_SERVER_SYNC = 6;
    public static final int IDX_FADE_IN = 7;
    public static final int IDX_SPATIAL_FADE = 8;
    public static final int IDX_FADE_DIST = 9;
    public static final int IDX_DELAY_MIN = 10;
    public static final int IDX_DELAY_MAX = 11;
    public static final int IDX_DELAY_RANDOM = 12;

    private final ContainerLevelAccess access;
    private final BlockPos pos;
    private final ContainerData data;
    private final List<String> selectedTracks;
    @Nullable
    private final SoundPlayerBlockEntity blockEntity;

    /** Server-side: bound to the live block entity. */
    public SoundPlayerMenu(final int id, final Inventory inventory, final SoundPlayerBlockEntity be) {
        super(com.physmod.registry.ModMenuTypes.SOUND_PLAYER.get(), id);
        this.pos = be.getBlockPos();
        this.blockEntity = be;
        this.access = ContainerLevelAccess.create(be.getLevel(), this.pos);
        this.selectedTracks = new ArrayList<>(be.getTracks());
        this.data = new ContainerData() {
            @Override
            public int get(final int index) {
                return switch (index) {
                    case IDX_MODE -> be.getMode().id();
                    case IDX_VOLUME -> be.getVolumePercent();
                    case IDX_FADE -> be.getFadeMode();
                    case IDX_TIME -> be.getTimeGate();
                    case IDX_WEATHER -> be.getWeatherGate();
                    case IDX_MUTE_VANILLA -> be.isMuteVanillaMusic() ? 1 : 0;
                    case IDX_SERVER_SYNC -> be.isServerSync() ? 1 : 0;
                    case IDX_FADE_IN -> be.isFadeInOnEnter() ? 1 : 0;
                    case IDX_SPATIAL_FADE -> be.isSpatialFade() ? 1 : 0;
                    case IDX_FADE_DIST -> be.getFadeDistance();
                    case IDX_DELAY_MIN -> be.getDelayMinTicks();
                    case IDX_DELAY_MAX -> be.getDelayMaxTicks();
                    case IDX_DELAY_RANDOM -> be.isDelayRandom() ? 1 : 0;
                    default -> 0;
                };
            }

            @Override
            public void set(final int index, final int value) {
                // Server BE is authoritative; config edits arrive via validated C2S packets only.
            }

            @Override
            public int getCount() {
                return DATA_COUNT;
            }
        };
        addDataSlots(this.data);
    }

    /** Client-side: reconstructed from the openScreen snapshot. */
    public SoundPlayerMenu(final int id, final Inventory inventory, final FriendlyByteBuf buf) {
        super(com.physmod.registry.ModMenuTypes.SOUND_PLAYER.get(), id);
        this.pos = buf.readBlockPos();
        this.blockEntity = null;
        this.access = ContainerLevelAccess.NULL;
        final int mode = buf.readVarInt();
        final int volume = buf.readVarInt();
        final int fade = buf.readVarInt();
        final int time = buf.readVarInt();
        final int weather = buf.readVarInt();
        final boolean muteVanilla = buf.readBoolean();
        final boolean serverSync = buf.readBoolean();
        final boolean fadeInOnEnter = buf.readBoolean();
        final boolean spatialFade = buf.readBoolean();
        final int fadeDistance = buf.readVarInt();
        final int delayMin = buf.readVarInt();
        final int delayMax = buf.readVarInt();
        final boolean delayRandom = buf.readBoolean();
        final int trackCount = buf.readVarInt();
        this.selectedTracks = new ArrayList<>();
        for (int i = 0; i < trackCount && i < 4096; i++) {
            this.selectedTracks.add(buf.readUtf(64));
        }
        final SimpleContainerData clientData = new SimpleContainerData(DATA_COUNT);
        clientData.set(IDX_MODE, mode);
        clientData.set(IDX_VOLUME, volume);
        clientData.set(IDX_FADE, fade);
        clientData.set(IDX_TIME, time);
        clientData.set(IDX_WEATHER, weather);
        clientData.set(IDX_MUTE_VANILLA, muteVanilla ? 1 : 0);
        clientData.set(IDX_SERVER_SYNC, serverSync ? 1 : 0);
        clientData.set(IDX_FADE_IN, fadeInOnEnter ? 1 : 0);
        clientData.set(IDX_SPATIAL_FADE, spatialFade ? 1 : 0);
        clientData.set(IDX_FADE_DIST, fadeDistance);
        clientData.set(IDX_DELAY_MIN, delayMin);
        clientData.set(IDX_DELAY_MAX, delayMax);
        clientData.set(IDX_DELAY_RANDOM, delayRandom ? 1 : 0);
        this.data = clientData;
        addDataSlots(this.data);
    }

    public BlockPos getPos() {
        return this.pos;
    }

    public int getMode() {
        return this.data.get(IDX_MODE);
    }

    public int getVolume() {
        return this.data.get(IDX_VOLUME);
    }

    public int getFadeMode() {
        return this.data.get(IDX_FADE);
    }

    public int getTimeGate() {
        return this.data.get(IDX_TIME);
    }

    public int getWeatherGate() {
        return this.data.get(IDX_WEATHER);
    }

    public boolean isMuteVanillaMusic() {
        return this.data.get(IDX_MUTE_VANILLA) != 0;
    }

    public boolean isServerSync() {
        return this.data.get(IDX_SERVER_SYNC) != 0;
    }

    public boolean isFadeInOnEnter() {
        return this.data.get(IDX_FADE_IN) != 0;
    }

    public boolean isSpatialFade() {
        return this.data.get(IDX_SPATIAL_FADE) != 0;
    }

    public int getFadeDistance() {
        return this.data.get(IDX_FADE_DIST);
    }

    public int getDelayMinTicks() {
        return this.data.get(IDX_DELAY_MIN);
    }

    public int getDelayMaxTicks() {
        return this.data.get(IDX_DELAY_MAX);
    }

    public boolean isDelayRandom() {
        return this.data.get(IDX_DELAY_RANDOM) != 0;
    }

    public PlaylistMode getPlaylistMode() {
        return PlaylistMode.byId(getMode());
    }

    public List<String> getSelectedTracks() {
        return this.selectedTracks;
    }

    public boolean isClientSide() {
        return this.blockEntity == null;
    }

    @Override
    public boolean stillValid(final Player player) {
        return this.access.evaluate((level, p) ->
                level.getBlockEntity(p) instanceof SoundPlayerBlockEntity
                        && player.distanceToSqr(Vec3.atCenterOf(p)) <= 64.0, true);
    }

    @Override
    public ItemStack quickMoveStack(final Player player, final int index) {
        return ItemStack.EMPTY; // no slots
    }
}