package com.physmod.elevator.client;

import com.physmod.elevator.ElevatorLogic;
import com.physmod.elevator.menu.ElevatorControllerMenu;
import com.physmod.elevator.network.C2SElevatorCallPacket;
import com.physmod.elevator.network.ElevatorNetwork;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.network.chat.Component;
import net.minecraft.world.entity.player.Inventory;

import java.util.List;

/**
 * Elevator call GUI (B4, batch-2, CLIENT-only): a scrollable floor list with one call button per
 * floor plus a live cabin status line. Buttons only SEND a validated floor request — all motion is
 * server-authoritative. Dark-panel styling mirrors the other FrontMine config screens.
 */
public class ElevatorControllerScreen extends AbstractContainerScreen<ElevatorControllerMenu> {

    private static final int VISIBLE_ROWS = 6;
    private static final int ROW_HEIGHT = 18;
    private static final int LIST_TOP = 24;

    private int scrollRow;
    private int lastTarget = -1;
    private boolean lastMoving;

    public ElevatorControllerScreen(final ElevatorControllerMenu menu, final Inventory inventory,
                                    final Component title) {
        super(menu, inventory, title);
        this.imageWidth = 176;
        this.imageHeight = 166;
    }

    @Override
    protected void init() {
        super.init();
        rebuildButtons();
    }

    private void rebuildButtons() {
        clearWidgets();
        final List<Integer> floors = this.menu.getFloors();
        final int maxScroll = Math.max(0, floors.size() - VISIBLE_ROWS);
        this.scrollRow = Math.max(0, Math.min(this.scrollRow, maxScroll));
        for (int row = 0; row < VISIBLE_ROWS; row++) {
            final int index = this.scrollRow + row;
            if (index >= floors.size()) {
                break;
            }
            final boolean isTarget = this.menu.isMoving() && index == this.menu.getTargetFloor();
            final Component label = Component.translatable("gui.frontmine.elevator.floor",
                    index + 1, floors.get(index));
            final Button button = Button.builder(isTarget ? Component.literal("→ ").append(label) : label,
                            btn -> ElevatorNetwork.sendToServer(new C2SElevatorCallPacket(this.menu.getPos(), index)))
                    .bounds(this.leftPos + 8, this.topPos + LIST_TOP + row * ROW_HEIGHT, this.imageWidth - 16, 16)
                    .build();
            button.setTooltip(net.minecraft.client.gui.components.Tooltip.create(
                    Component.translatable("gui.frontmine.elevator.call.tooltip")));
            addRenderableWidget(button);
        }
        this.lastTarget = this.menu.getTargetFloor();
        this.lastMoving = this.menu.isMoving();
    }

    @Override
    protected void containerTick() {
        super.containerTick();
        // Rebuild only when the live target/state changed (keeps button hover stable otherwise).
        if (this.menu.getTargetFloor() != this.lastTarget || this.menu.isMoving() != this.lastMoving) {
            rebuildButtons();
        }
    }

    @Override
    public boolean mouseScrolled(final double mouseX, final double mouseY, final double delta) {
        final int maxScroll = Math.max(0, this.menu.getFloors().size() - VISIBLE_ROWS);
        if (maxScroll > 0) {
            final int next = Math.max(0, Math.min(maxScroll, this.scrollRow - (int) Math.signum(delta)));
            if (next != this.scrollRow) {
                this.scrollRow = next;
                rebuildButtons();
            }
        }
        return super.mouseScrolled(mouseX, mouseY, delta);
    }

    @Override
    protected void renderBg(final GuiGraphics graphics, final float partialTick, final int mouseX, final int mouseY) {
        final int x = this.leftPos;
        final int y = this.topPos;
        graphics.fill(x, y, x + this.imageWidth, y + this.imageHeight, 0xF0202020);
        graphics.fill(x, y, x + this.imageWidth, y + 1, 0xFF6A6A6A);
        graphics.fill(x, y + this.imageHeight - 1, x + this.imageWidth, y + this.imageHeight, 0xFF6A6A6A);
        graphics.fill(x, y, x + 1, y + this.imageHeight, 0xFF6A6A6A);
        graphics.fill(x + this.imageWidth - 1, y, x + this.imageWidth, y + this.imageHeight, 0xFF6A6A6A);
        final int listBottom = y + LIST_TOP + VISIBLE_ROWS * ROW_HEIGHT;
        graphics.fill(x + 8, y + LIST_TOP - 2, x + this.imageWidth - 8, listBottom, 0xFF181818);
        graphics.fill(x + 8, listBottom, x + this.imageWidth - 8, listBottom + 1, 0xFF3A3A3A);
    }

    @Override
    protected void renderLabels(final GuiGraphics graphics, final int mouseX, final int mouseY) {
        graphics.drawString(this.font, this.title, 8, 6, 0xFFFFFF, false);
        final List<Integer> floors = this.menu.getFloors();
        final Component status;
        if (floors.isEmpty()) {
            status = Component.translatable("gui.frontmine.elevator.no_floors");
        } else if (this.menu.isMoving()) {
            final int target = Math.max(0, Math.min(this.menu.getTargetFloor(), floors.size() - 1));
            status = Component.translatable("gui.frontmine.elevator.status_moving", floors.get(target));
        } else {
            status = Component.translatable("gui.frontmine.elevator.status_idle",
                    String.format(java.util.Locale.ROOT, "%.1f", this.menu.getCabinY() + ElevatorLogic.CABIN_HEIGHT));
        }
        graphics.drawString(this.font, status, 8, this.imageHeight - 14, 0xA0A0A0, false);
        if (floors.size() > VISIBLE_ROWS) {
            final Component scroll = Component.literal((this.scrollRow + 1) + "-"
                    + Math.min(floors.size(), this.scrollRow + VISIBLE_ROWS) + "/" + floors.size());
            graphics.drawString(this.font, scroll, this.imageWidth - 8 - this.font.width(scroll), 6, 0x808080, false);
        }
    }

    @Override
    public void render(final GuiGraphics graphics, final int mouseX, final int mouseY, final float partialTick) {
        renderBackground(graphics);
        super.render(graphics, mouseX, mouseY, partialTick);
        renderTooltip(graphics, mouseX, mouseY);
    }
}