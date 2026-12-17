package dev.alybit.multiplayermap.client;

import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

import java.util.Locale;

/**
 * Drag-and-drop editor for the minimap's HUD position.
 *
 * <p>The editor draws a scaled-down replica of the whole HUD screen. Anchors are computed with
 * exactly the same geometry as {@link MinimapHud}, so a dragged position renders in the
 * corresponding spot on the real HUD after Save and adapts consistently when the window or GUI
 * scale changes. Only the anchor values are stored; the configured minimap size is unchanged.</p>
 */
public final class MinimapLayoutScreen extends Screen {
    private static final int MARGIN = 4;
    private static final int TOP_STRIP = 32;
    private static final int BOTTOM_STRIP = 32;

    private final MapClient mapClient;
    private final Screen parent;
    private double anchorX;
    private double anchorY;
    private boolean dragging;
    private double dragOffsetPreviewX;
    private double dragOffsetPreviewY;
    private String saveError = "";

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
        int buttonWidth = Math.min(110, Math.max(60, (width - 24) / 3));
        int gap = 6;
        int totalWidth = buttonWidth * 3 + gap * 2;
        int startX = Math.max(4, (width - totalWidth) / 2);
        int y = height - 27;

        addRenderableWidget(Button.builder(Component.literal("Save"), button -> save())
                .bounds(startX, y, buttonWidth, 20)
                .tooltip(Component.literal("Save this position and return to the map"))
                .build());
        addRenderableWidget(Button.builder(Component.literal("Reset"), button -> {
                    anchorX = 1.0;
                    anchorY = 0.0;
                    saveError = "";
                })
                .bounds(startX + buttonWidth + gap, y, buttonWidth, 20)
                .tooltip(Component.literal("Reset to the top-right corner (not saved until you click Save)"))
                .build());
        addRenderableWidget(Button.builder(Component.literal("Cancel"), button -> closeToParent())
                .bounds(startX + (buttonWidth + gap) * 2, y, buttonWidth, 20)
                .build());
    }

    private void save() {
        try {
            mapClient.updateMinimapLayout(anchorX, anchorY);
        } catch (RuntimeException e) {
            saveError = e.getMessage() == null ? "Could not save minimap position." : e.getMessage();
            return;
        }
        closeToParent();
    }

    private void closeToParent() {
        minecraft.gui.setScreen(parent);
    }

    @Override
    public void onClose() {
        // Esc cancels without saving.
        closeToParent();
    }

    // ------------------------------------------------------------------ HUD-equivalent geometry

    /** Same clamped pixel size the HUD uses for the configured minimap size. */
    private int hudMinimapSize() {
        int configured = mapClient.config().minimapSize;
        return Math.max(32, Math.min(configured, Math.min(width, height) - 2 * MARGIN));
    }

    private int hudUsableX() {
        return Math.max(0, width - hudMinimapSize() - 2 * MARGIN);
    }

    private int hudUsableY() {
        return Math.max(0, height - hudMinimapSize() - 2 * MARGIN);
    }

    /** Scale factor of the whole-screen HUD replica fitted between the header/footer strips. */
    private double frameScale() {
        double availableWidth = Math.max(1, width - 2 * MARGIN);
        double availableHeight = Math.max(1, height - TOP_STRIP - BOTTOM_STRIP - 2 * MARGIN);
        return Math.max(0.001, Math.min(availableWidth / Math.max(1, width), availableHeight / Math.max(1, height)));
    }

    private double frameX() {
        double scale = frameScale();
        return (width - width * scale) / 2.0;
    }

    private double frameY() {
        double scale = frameScale();
        double availableHeight = Math.max(1, height - TOP_STRIP - BOTTOM_STRIP - 2 * MARGIN);
        return TOP_STRIP + MARGIN + (availableHeight - height * scale) / 2.0;
    }

    /** Top-left preview position in editor GUI coordinates, mirroring MinimapHud's placement. */
    private int[] previewRect() {
        double scale = frameScale();
        int hudSize = hudMinimapSize();
        int previewSize = Math.max(8, (int) Math.round(hudSize * scale));
        double hudX = MARGIN + anchorX * hudUsableX();
        double hudY = MARGIN + anchorY * hudUsableY();
        int x = (int) Math.round(frameX() + hudX * scale);
        int y = (int) Math.round(frameY() + hudY * scale);
        return new int[]{x, y, previewSize};
    }

    private boolean isOverPreview(double mouseX, double mouseY) {
        int[] preview = previewRect();
        return mouseX >= preview[0] && mouseX < preview[0] + preview[2]
                && mouseY >= preview[1] && mouseY < preview[1] + preview[2];
    }

    @Override
    public boolean mouseClicked(net.minecraft.client.input.MouseButtonEvent event, boolean doubleClick) {
        if (super.mouseClicked(event, doubleClick)) {
            return true;
        }
        if (event.isLeftMouse() && isOverPreview(event.x(), event.y())) {
            int[] preview = previewRect();
            dragging = true;
            dragOffsetPreviewX = event.x() - preview[0];
            dragOffsetPreviewY = event.y() - preview[1];
            return true;
        }
        return false;
    }

    @Override
    public boolean mouseDragged(net.minecraft.client.input.MouseButtonEvent event, double dragX, double dragY) {
        if (dragging && event.isLeftMouse()) {
            double scale = frameScale();
            // Convert the pointer into HUD coordinates, subtract the grab offset (also unscaled),
            // then clamp exactly like the HUD would clamp the minimap position.
            double pointerHudX = (event.x() - frameX()) / scale;
            double pointerHudY = (event.y() - frameY()) / scale;
            double targetHudX = pointerHudX - dragOffsetPreviewX / scale;
            double targetHudY = pointerHudY - dragOffsetPreviewY / scale;
            int usableX = hudUsableX();
            int usableY = hudUsableY();
            int clampedHudX = (int) Math.round(Math.max(MARGIN, Math.min(MARGIN + usableX, targetHudX)));
            int clampedHudY = (int) Math.round(Math.max(MARGIN, Math.min(MARGIN + usableY, targetHudY)));
            anchorX = usableX > 0 ? (double) (clampedHudX - MARGIN) / usableX : 0.0;
            anchorY = usableY > 0 ? (double) (clampedHudY - MARGIN) / usableY : 0.0;
            saveError = "";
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

        graphics.fill(0, 0, width, TOP_STRIP, 0xE6121820);
        graphics.fill(0, TOP_STRIP - 1, width, TOP_STRIP, 0x33FFFFFF);
        graphics.fill(0, height - BOTTOM_STRIP, width, height, 0xE6121820);
        graphics.fill(0, height - BOTTOM_STRIP, width, height - BOTTOM_STRIP + 1, 0x33FFFFFF);

        // Whole-HUD replica frame.
        double scale = frameScale();
        int frameLeft = (int) Math.round(frameX());
        int frameTop = (int) Math.round(frameY());
        int frameWidth = Math.max(1, (int) Math.round(width * scale));
        int frameHeight = Math.max(1, (int) Math.round(height * scale));
        graphics.fill(frameLeft, frameTop, frameLeft + frameWidth, frameTop + frameHeight, 0x55000000);
        graphics.outline(frameLeft, frameTop, frameWidth, frameHeight, 0x66FFFFFF);

        graphics.centeredText(font, Component.literal("Drag the minimap to reposition it on your HUD"),
                width / 2, 5, 0xFFFFFFFF);
        if (saveError.isEmpty()) {
            String position = String.format(Locale.ROOT,
                    "Position: %.0f%%, %.0f%%  ·  preview of the full HUD screen", anchorX * 100.0, anchorY * 100.0);
            graphics.centeredText(font, MapRenderUtil.fitText(font, position, width - 12),
                    width / 2, 17, 0xFFAAB4BE);
        } else {
            graphics.centeredText(font, MapRenderUtil.fitText(font, "Save failed: " + saveError, width - 12),
                    width / 2, 17, 0xFFFF9C9C);
        }

        int[] preview = previewRect();
        int px = preview[0];
        int py = preview[1];
        int previewSize = preview[2];
        if (minecraft.player != null) {
            // Scale the pixels-per-block factor by the same frame scale so the preview shows the
            // same terrain coverage as the HUD minimap at this size.
            MinimapRenderer.renderScaled(graphics, mapClient, minecraft.player, px, py, previewSize,
                    MinimapRenderer.previewPixelsPerBlock(mapClient.config().minimapZoom, scale), false);
        }
        if (dragging) {
            graphics.outline(px - 3, py - 3, previewSize + 6, previewSize + 6, 0xFFFFD866);
            graphics.outline(px - 2, py - 2, previewSize + 4, previewSize + 4, 0xFFFFD866);
        } else {
            graphics.outline(px - 2, py - 2, previewSize + 4, previewSize + 4, 0x66FFFFFF);
        }

        super.extractRenderState(graphics);
    }
}
