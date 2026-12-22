package com.physmod.loot.client;

import com.physmod.loot.data.LootSpotMode;
import com.physmod.loot.entity.LootSpotEntity;
import com.physmod.loot.network.C2SCreateLootSpotPacket;
import com.physmod.loot.network.LootNetwork;
import com.physmod.util.EditorPermissions;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.resources.sounds.SimpleSoundInstance;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.chat.Component;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;

import java.util.function.Consumer;

/**
 * Compact dark-themed inventory picker screen showing the player's 36 inventory slots (9×4 grid).
 *
 * <p>Operates in two modes:
 * <ul>
 *   <li><b>Create mode</b> (from right-clicking a block with {@code LOOT_SPOT_EDITOR}): provides a
 *       {@code Loot Spot / Showcase} toggle and {@code Min:Sec} respawn timer; clicking any
 *       non-empty slot clones the stack and sends {@link C2SCreateLootSpotPacket}.</li>
 *   <li><b>Callback mode</b> (from {@link LootSpotEditorScreen}): clicking any non-empty slot
 *       invokes the {@link Consumer} with {@code stack.copy()} and returns to the parent screen.</li>
 * </ul>
 */
public class LootSpotPickerScreen extends Screen {

    private static final int COLS = 9;
    private static final int ROWS = 4;
    private static final int SLOT_SIZE = 18;
    private static final int HOTBAR_GAP = 4;
    private static final int PANEL_W = 216;

    // Create-mode context (non-null iff callback == null)
    @Nullable
    private final BlockPos hitPos;
    @Nullable
    private final Direction hitFace;
    @Nullable
    private final Vec3 hitLocation;

    // Callback-mode context
    @Nullable
    private final Screen returnScreen;
    @Nullable
    private final Consumer<ItemStack> pickCallback;

    private LootSpotMode mode = LootSpotMode.LOOT_SPOT;
    private String minText = "5";
    private String secText = "0";

    @Nullable
    private Button modeButton;
    @Nullable
    private EditBox minBox;
    @Nullable
    private EditBox secBox;

    private int panelLeft;
    private int panelTop;
    private int panelH;
    private int gridLeft;
    private int gridTop;

    /** Create-spot constructor (world block right-click with editor wand). */
    public LootSpotPickerScreen(final BlockPos hitPos, final Direction hitFace, final Vec3 hitLocation) {
        super(Component.translatable("gui.frontmine.loot.picker.title_create"));
        this.hitPos = hitPos.immutable();
        this.hitFace = hitFace;
        this.hitLocation = hitLocation;
        this.returnScreen = null;
        this.pickCallback = null;
    }

    /** Callback constructor (picking an item for pool or showcase inside {@link LootSpotEditorScreen}). */
    public LootSpotPickerScreen(@Nullable final Screen returnScreen,
                                final Component title,
                                final Consumer<ItemStack> pickCallback) {
        super(title);
        this.hitPos = null;
        this.hitFace = null;
        this.hitLocation = null;
        this.returnScreen = returnScreen;
        this.pickCallback = pickCallback;
    }

    private boolean isCreateMode() {
        return this.pickCallback == null;
    }

    @Override
    public boolean isPauseScreen() {
        return false;
    }

    @Override
    protected void init() {
        if (this.minecraft != null && !EditorPermissions.canUseEditor(this.minecraft.player)) {
            this.minecraft.setScreen(null);
            return;
        }
        this.panelH = isCreateMode() ? 174 : 148;
        this.panelLeft = (this.width - PANEL_W) / 2;
        this.panelTop = (this.height - this.panelH) / 2;
        this.gridLeft = this.panelLeft + (PANEL_W - COLS * SLOT_SIZE) / 2;

        if (isCreateMode()) {
            final int ctrlY = this.panelTop + 22;
            this.modeButton = Button.builder(modeLabel(), b -> toggleMode())
                    .bounds(this.panelLeft + 10, ctrlY, 102, 18).build();
            this.addRenderableWidget(this.modeButton);

            this.minBox = new EditBox(this.font, this.panelLeft + 132, ctrlY + 1, 32, 16,
                    Component.translatable("gui.frontmine.loot.min"));
            this.minBox.setMaxLength(4);
            this.minBox.setFilter(s -> s.matches("[0-9]*"));
            this.minBox.setValue(this.minText);
            this.minBox.setResponder(s -> this.minText = s);
            this.addRenderableWidget(this.minBox);

            this.secBox = new EditBox(this.font, this.panelLeft + 174, ctrlY + 1, 26, 16,
                    Component.translatable("gui.frontmine.loot.sec"));
            this.secBox.setMaxLength(2);
            this.secBox.setFilter(s -> s.matches("[0-9]*"));
            this.secBox.setValue(this.secText);
            this.secBox.setResponder(s -> this.secText = s);
            this.addRenderableWidget(this.secBox);

            this.gridTop = this.panelTop + 58;
        } else {
            this.modeButton = null;
            this.minBox = null;
            this.secBox = null;
            this.gridTop = this.panelTop + 34;
        }

        final int cancelW = 80;
        this.addRenderableWidget(Button.builder(Component.translatable("gui.frontmine.loot.cancel"),
                        b -> onClose())
                .bounds(this.panelLeft + (PANEL_W - cancelW) / 2, this.panelTop + this.panelH - 26, cancelW, 20)
                .build());
    }

    private void toggleMode() {
        this.mode = (this.mode == LootSpotMode.LOOT_SPOT) ? LootSpotMode.SHOWCASE : LootSpotMode.LOOT_SPOT;
        if (this.modeButton != null) {
            this.modeButton.setMessage(modeLabel());
        }
        // Convenience default: 0:00 for Showcase (one-shot) if still at default 5:00, and 5:00 back for Loot Spot
        if (this.minBox != null && this.secBox != null) {
            if (this.mode == LootSpotMode.SHOWCASE && "5".equals(this.minText) && "0".equals(this.secText)) {
                this.minBox.setValue("0");
                this.secBox.setValue("0");
            } else if (this.mode == LootSpotMode.LOOT_SPOT && "0".equals(this.minText) && "0".equals(this.secText)) {
                this.minBox.setValue("5");
                this.secBox.setValue("0");
            }
        }
    }

    private Component modeLabel() {
        return this.mode == LootSpotMode.SHOWCASE
                ? Component.translatable("gui.frontmine.loot.mode.showcase")
                : Component.translatable("gui.frontmine.loot.mode.loot_spot");
    }

    @Override
    public void tick() {
        super.tick();
        if (this.minecraft != null && !EditorPermissions.canUseEditor(this.minecraft.player)) {
            this.minecraft.setScreen(null);
            return;
        }
        if (this.minBox != null) {
            this.minBox.tick();
        }
        if (this.secBox != null) {
            this.secBox.tick();
        }
    }

    @Override
    public void onClose() {
        if (this.minecraft != null) {
            if (!EditorPermissions.canUseEditor(this.minecraft.player)) {
                this.minecraft.setScreen(null);
            } else {
                this.minecraft.setScreen(this.returnScreen);
            }
        }
    }

    @Override
    public boolean mouseClicked(final double mouseX, final double mouseY, final int button) {
        if (this.minecraft != null && !EditorPermissions.canUseEditor(this.minecraft.player)) {
            this.minecraft.setScreen(null);
            return false;
        }
        if (super.mouseClicked(mouseX, mouseY, button)) {
            return true;
        }
        if (button != 0) {
            return false;
        }
        final int invIndex = slotIndexAt(mouseX, mouseY);
        if (invIndex < 0) {
            return false;
        }
        final Minecraft mc = Minecraft.getInstance();
        if (!EditorPermissions.canUseEditor(mc.player)) {
            mc.setScreen(null);
            return false;
        }
        final ItemStack stack = mc.player.getInventory().items.get(invIndex);
        if (stack.isEmpty()) {
            return false;
        }
        mc.getSoundManager().play(SimpleSoundInstance.forUI(SoundEvents.UI_BUTTON_CLICK, 1.0F));
        final ItemStack cloned = stack.copy();
        if (this.pickCallback != null) {
            this.pickCallback.accept(cloned);
            mc.setScreen(this.returnScreen);
        } else if (this.hitPos != null && this.hitFace != null && this.hitLocation != null) {
            final int min = Mth.clamp(parseIntOr(this.minText, 0), 0, 1440);
            final int sec = Mth.clamp(parseIntOr(this.secText, 0), 0, 59);
            final int respawnTicks = Mth.clamp((min * 60 + sec) * 20, 0, LootSpotEntity.MAX_RESPAWN_TICKS);
            LootNetwork.sendToServer(new C2SCreateLootSpotPacket(
                    this.hitPos,
                    this.hitFace,
                    this.hitLocation.x,
                    this.hitLocation.y,
                    this.hitLocation.z,
                    cloned,
                    this.mode.ordinal(),
                    respawnTicks
            ));
            mc.setScreen(null);
        }
        return true;
    }

    @Override
    public void render(final GuiGraphics graphics, final int mouseX, final int mouseY, final float partialTick) {
        this.renderBackground(graphics);

        final int l = this.panelLeft;
        final int t = this.panelTop;
        final int r = l + PANEL_W;
        final int b = t + this.panelH;

        // Dark theme panel + gray border
        graphics.fill(l, t, r, b, 0xF0202020);
        graphics.fill(l, t, r, t + 1, 0xFF6A6A6A);
        graphics.fill(l, b - 1, r, b, 0xFF6A6A6A);
        graphics.fill(l, t, l + 1, b, 0xFF6A6A6A);
        graphics.fill(r - 1, t, r, b, 0xFF6A6A6A);

        super.render(graphics, mouseX, mouseY, partialTick);

        graphics.drawCenteredString(this.font, this.title, l + PANEL_W / 2, t + 8, 0xFFFFFFFF);

        if (isCreateMode()) {
            graphics.drawString(this.font, "m", l + 123, t + 27, 0xFFB0B0B0, false);
            graphics.drawString(this.font, ":", l + 167, t + 27, 0xFFB0B0B0, false);
            graphics.drawString(this.font, "s", l + 202, t + 27, 0xFFB0B0B0, false);
            graphics.drawCenteredString(this.font,
                    Component.translatable("gui.frontmine.loot.picker.hint_create"),
                    l + PANEL_W / 2, t + 45, 0xFFA0A0A0);
        } else {
            graphics.drawCenteredString(this.font,
                    Component.translatable("gui.frontmine.loot.picker.hint_pick"),
                    l + PANEL_W / 2, t + 21, 0xFFA0A0A0);
        }

        // Render 9x4 player inventory grid
        final Minecraft mc = Minecraft.getInstance();
        if (mc.player == null) {
            return;
        }
        final Inventory inv = mc.player.getInventory();
        ItemStack hoveredStack = ItemStack.EMPTY;

        for (int row = 0; row < ROWS; row++) {
            final int sy = slotY(row);
            for (int col = 0; col < COLS; col++) {
                final int sx = this.gridLeft + col * SLOT_SIZE;
                final int invIdx = (row < 3) ? (9 + row * COLS + col) : col;
                final ItemStack stack = inv.items.get(invIdx);
                final boolean hover = mouseX >= sx && mouseX < sx + SLOT_SIZE
                        && mouseY >= sy && mouseY < sy + SLOT_SIZE;

                graphics.fill(sx, sy, sx + SLOT_SIZE - 1, sy + SLOT_SIZE - 1,
                        hover ? 0xFF505050 : 0xFF323232);
                graphics.fill(sx, sy, sx + SLOT_SIZE - 1, sy + 1, 0xFF555555);
                graphics.fill(sx, sy, sx + 1, sy + SLOT_SIZE - 1, 0xFF555555);

                if (!stack.isEmpty()) {
                    graphics.renderItem(stack, sx + 1, sy + 1);
                    graphics.renderItemDecorations(this.font, stack, sx + 1, sy + 1);
                    if (hover) {
                        hoveredStack = stack;
                    }
                }
                if (hover) {
                    graphics.fill(sx + 1, sy + 1, sx + SLOT_SIZE - 2, sy + SLOT_SIZE - 2, 0x44FFFFFF);
                }
            }
        }

        if (!hoveredStack.isEmpty()) {
            graphics.renderTooltip(this.font, hoveredStack, mouseX, mouseY);
        }
    }

    private int slotY(final int row) {
        return this.gridTop + row * SLOT_SIZE + (row == 3 ? HOTBAR_GAP : 0);
    }

    private int slotIndexAt(final double mouseX, final double mouseY) {
        for (int row = 0; row < ROWS; row++) {
            final int sy = slotY(row);
            if (mouseY < sy || mouseY >= sy + SLOT_SIZE) {
                continue;
            }
            for (int col = 0; col < COLS; col++) {
                final int sx = this.gridLeft + col * SLOT_SIZE;
                if (mouseX >= sx && mouseX < sx + SLOT_SIZE) {
                    return (row < 3) ? (9 + row * COLS + col) : col;
                }
            }
        }
        return -1;
    }

    private static int parseIntOr(final String text, final int fallback) {
        if (text == null || text.isBlank()) {
            return fallback;
        }
        try {
            return Integer.parseInt(text.trim());
        } catch (final NumberFormatException e) {
            return fallback;
        }
    }
}
