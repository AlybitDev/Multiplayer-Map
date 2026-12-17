package dev.alybit.multiplayermap.client;

import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElement;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;

/**
 * Draws the movable minimap on the in-game HUD. Position is stored as normalised anchors
 * so it adapts to window and GUI-scale changes.
 */
public final class MinimapHud implements HudElement {
    private static final int MARGIN = 4;

    private final MapClient mapClient;

    public MinimapHud(MapClient mapClient) {
        this.mapClient = mapClient;
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor graphics) {
        Minecraft minecraft = Minecraft.getInstance();
        if (minecraft.player == null || minecraft.level == null) {
            return;
        }
        if (minecraft.gui.hud.isHidden() || minecraft.gui.screen() != null) {
            return;
        }
        MapConfig config = mapClient.config();
        if (!config.minimapEnabled) {
            return;
        }
        int size = Math.max(32, Math.min(config.minimapSize, Math.min(graphics.guiWidth(), graphics.guiHeight()) - 2 * MARGIN));
        int screenWidth = graphics.guiWidth();
        int screenHeight = graphics.guiHeight();
        int availableX = Math.max(0, screenWidth - size - 2 * MARGIN);
        int availableY = Math.max(0, screenHeight - size - 2 * MARGIN);
        int x = MARGIN + (int) Math.round(config.minimapAnchorX * availableX);
        int y = MARGIN + (int) Math.round(config.minimapAnchorY * availableY);

        MinimapRenderer.render(graphics, mapClient, minecraft.player, x, y, size, config.minimapZoom, true);
    }
}
