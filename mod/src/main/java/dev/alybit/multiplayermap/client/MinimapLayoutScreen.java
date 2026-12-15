package dev.alybit.multiplayermap.client;

import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

/**
 * Drag-and-drop editor for the minimap's HUD position. The chosen top-left corner is saved
 * as normalised anchors so it stays in the same relative spot when the window resizes.
 */
public final class MinimapLayoutScreen extends Screen {
    private static final int MARGIN = 4;
    private static final int TOP_STRIP = 32;
    private static final int BOTTOM_STRIP = 32;

    private final MapClient mapClient;
    private final Screen parent;
    private double anchorX;
    private double anchorY;
    private int previewSize;
    private boolean dragging;
    private double dragOffsetX;
    private double dragOffsetY;

    public MinimapLayoutScreen(MapClient mapClient, Screen parent) {
        super(Component.literal("Move Minimap"));
        this.mapClient = mapClient;
        this.parent = parent;
        MapConfig config = mapClient.config();
        this.anchorX = Math.max(0.0, Math.min(1.0, config.minimapAnchorX));
        this.anchorY = Math.max(0.0, Math.min(1.0, config.minimapAnchorY));
    }

    @Override
    protected void init() {
        int maxHeight = Math.max(48, height - TOP_STRIP - BOTTOM_STRIP - 2 * MARGIN);
        int maxWidth = Math.max(48, width - 2 * MARGIN);
        previewSize = Math.max(48, Math.min(mapClient.config().minimapSize, Math.min(maxWidth, maxHeight)));

        int buttonWidth = Math.min(110, Math.max(60, (width - 24) / 3));
        int gap = 6;
        int totalWidth = buttonWidth * 3 + gap * 2;
        int startX = Math.max(4, (width - totalWidth) / 2);
        int y = height - 27;

        addRenderableWidget(Button.builder(Component.literal("Save"), button -> {
                    mapClient.updateMinimapLayout(anchorX, anchorY);
                    closeToParent();
                })
                .bounds(startX, y, buttonWidth, 20)
                .tooltip(Component.literal("Save this position and return to the map"))
                .build());
        addRenderableWidget(Button.builder(Component.literal("Reset"), button -> {
                    anchorX = 1.0;
                    anchorY = 0.0;
                })
                .bounds(startX + buttonWidth + gap, y, buttonWidth, 20)
                .tooltip(Component.literal("Reset to the top-right corner (not saved until you click Save)"))
                .build());
        addRenderableWidget(Button.builder(Component.literal("Cancel"), button -> closeToParent())
                .bounds(startX + (buttonWidth + gap) * 2, y, buttonWidth, 20)
                .build());
    }

    private int availableX() {
        return Math.max(0, width - previewSize - 2 * MARGIN);
    }

    private int availableY() {
        return Math.max(0, height - TOP_STRIP - BOTTOM_STRIP - previewSize - 2 * MARGIN);
    }

    private int previewX() {
        return MARGIN + (int) Math.round(anchorX * availableX());
    }

    private int previewY() {
        return TOP_STRIP + MARGIN + (int) Math.round(anchorY * availableY());
    }

    private boolean isOverPreview(double mouseX, double mouseY) {
        int x = previewX();
        int y = previewY();
        return mouseX >= x && mouseX < x + previewSize && mouseY >= y && mouseY < y + previewSize;
    }

    private void closeToParent() {
        minecraft.gui.setScreen(parent);
    }

    @Override
    public void onClose() {
        // Esc cancels without saving.
        closeToParent();
    }

    @Override
    public boolean mouseClicked(net.minecraft.client.input.MouseButtonEvent event, boolean doubleClick) {
        if (super.mouseClicked(event, doubleClick)) {
            return true;
        }
        if (event.isLeftMouse() && isOverPreview(event.x(), event.y())) {
            dragging = true;
            dragOffsetX = event.x() - previewX();
            dragOffsetY = event.y() - previewY();
            return true;
        }
        return false;
    }

    @Override
    public boolean mouseDragged(net.minecraft.client.input.MouseButtonEvent event, double dragX, double dragY) {
        if (dragging && event.isLeftMouse()) {
            int availX = availableX();
            int availY = availableY();
            double rawX = event.x() - dragOffsetX;
            double rawY = event.y() - dragOffsetY;
            int minX = MARGIN;
            int minY = TOP_STRIP + MARGIN;
            int clampedX = (int) Math.round(Math.max(minX, Math.min(minX + availX, rawX)));
            int clampedY = (int) Math.round(Math.max(minY, Math.min(minY + availY, rawY)));
            anchorX = availX > 0 ? (double) (clampedX - minX) / availX : 0.0;
            anchorY = availY > 0 ? (double) (clampedY - minY) / availY : 0.0;
            return true;
        }
        return super.mouseDragged(event, dragX, dragY);
    }

    @Override
    public boolean mouseReleased(net.minecraft.client.input.MouseButtonEvent event) {
        if (dragging) {
            dragging = false;
            return true;
        }
        return super.mouseReleased(event);
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor graphics) {
        Font font = minecraft.font;
        graphics.fill(0, 0, width, height, 0x99000000);

        // Bars and frame.
        graphics.fill(0, 0, width, TOP_STRIP, 0xE6121820);
        graphics.fill(0, TOP_STRIP - 1, width, TOP_STRIP, 0x33FFFFFF);
        graphics.fill(0, height - BOTTOM_STRIP, width, height, 0xE6121820);
        graphics.fill(0, height - BOTTOM_STRIP, width, height - BOTTOM_STRIP + 1, 0x33FFFFFF);
        graphics.outline(2, TOP_STRIP + 2, width - 4, height - TOP_STRIP - BOTTOM_STRIP - 4, 0x44FFFFFF);

        graphics.centeredText(font, Component.literal("Drag the minimap to reposition it on your HUD"),
                width / 2, 5, 0xFFFFFFFF);
        graphics.centeredText(font, Component.literal("The position adapts when the window or GUI scale changes"),
                width / 2, 17, 0xFFAAB4BE);

        int px = previewX();
        int py = previewY();
        if (minecraft.player != null) {
            MinimapRenderer.render(graphics, mapClient, minecraft.player, px, py, previewSize,
                    mapClient.config().minimapZoom, true);
        }
        if (dragging) {
            graphics.outline(px - 3, py - 3, previewSize + 6, previewSize + 6, 0xFFFFD866);
            graphics.outline(px - 2, py - 2, previewSize + 4, previewSize + 4, 0xFFFFD866);
        } else {
            graphics.outline(px - 2, py - 2, previewSize + 4, previewSize + 4, 0x66FFFFFF);
        }
        String hint = String.format(java.util.Locale.ROOT, "Position: %.0f%%, %.0f%%",
                anchorX * 100.0, anchorY * 100.0);
        int hintWidth = font.width(hint);
        graphics.fill((width - hintWidth) / 2 - 4, height - BOTTOM_STRIP - 14,
                (width + hintWidth) / 2 + 4, height - BOTTOM_STRIP - 2, 0xB80B1016);
        graphics.text(font, hint, (width - hintWidth) / 2, height - BOTTOM_STRIP - 11, 0xFFC8D2DC, false);

        super.extractRenderState(graphics);
    }
}
