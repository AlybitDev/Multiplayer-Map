package dev.alybit.multiplayermap.client;

import dev.alybit.multiplayermap.common.MapMath;
import dev.alybit.multiplayermap.common.Protocol;
import dev.alybit.multiplayermap.common.ViewportMath;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.client.renderer.texture.TextureHandle;
import net.minecraft.resources.Identifier;

/**
 * Shared renderer for the HUD minimap and the minimap-layout preview. The minimap is
 * north-up and centred on the player; the arrow rotates with the player's yaw.
 */
public final class MinimapRenderer {
    private MinimapRenderer() {
    }

    private static final int PANEL_BACKGROUND = 0xE60B1016;
    private static final int BORDER_COLOR = 0xFF05080C;
    private static final int BORDER_HIGHLIGHT = 0x66FFFFFF;
    private static final int LABEL_BACKGROUND = 0xB80B1016;
    private static final int LABEL_TEXT = 0xFFE8EDF2;
    private static final int NORTH_TEXT = 0xFFFFD866;
    private static final int NOTICE_BACKGROUND = 0xCC3A2A14;
    private static final int NOTICE_BORDER = 0xFFB07A2A;
    private static final int NOTICE_TEXT = 0xFFFFDDA0;
    static final String CACHED_NOTICE = "cached - not up to date";

    record NoticeBounds(int x, int y, int width, int height, int textX, int textY) {
    }

    public static void render(GuiGraphicsExtractor graphics, MapClient mapClient, LocalPlayer player,
                              int x, int y, int size, double pixelsPerBlock, boolean drawCoords) {
        renderInternal(graphics, mapClient, player, x, y, size, minimapPixelsPerBlock(pixelsPerBlock), drawCoords);
    }

    /**
     * Renders with an already-scaled pixels-per-block value (layout preview). The configuration
     * clamp must have been applied before the preview frame scaling, and is not repeated here.
     */
    static void renderScaled(GuiGraphicsExtractor graphics, MapClient mapClient, LocalPlayer player,
                             int x, int y, int size, double pixelsPerBlock, boolean drawCoords) {
        renderInternal(graphics, mapClient, player, x, y, size, pixelsPerBlock, drawCoords);
    }

    /** Pixels per block for the layout preview: configured zoom clamped, then frame-scaled. */
    static double previewPixelsPerBlock(double configuredZoom, double frameScale) {
        return minimapPixelsPerBlock(configuredZoom) * frameScale;
    }

    private static void renderInternal(GuiGraphicsExtractor graphics, MapClient mapClient, LocalPlayer player,
                                       int x, int y, int size, double pixelsPerBlock, boolean drawCoords) {
        if (player == null) {
            return;
        }
        long now = System.currentTimeMillis();
        int right = x + size;
        int bottom = y + size;
        int centerX = x + size / 2;
        int centerY = y + size / 2;

        // Drop shadow, panel, then clipped tiles.
        graphics.fill(x - 1, y, right + 2, bottom + 2, 0x66000000);
        graphics.fill(x, y, right, bottom, PANEL_BACKGROUND);

        String world = mapClient.currentWorldKey();
        String dimension = mapClient.currentDimensionKey();
        boolean showingStale = false;
        if (mapClient.isConfigured() && !world.isEmpty() && !dimension.isEmpty()) {
            double blocksX = pixelsPerBlock;
            double halfBlocks = (size / 2.0) / blocksX;
            double playerX = player.getX();
            double playerZ = player.getZ();

            int minRx = ViewportMath.minRegionForBlock(playerX - halfBlocks);
            int maxRx = ViewportMath.maxRegionForBlock(playerX + halfBlocks);
            int minRz = ViewportMath.minRegionForBlock(playerZ - halfBlocks);
            int maxRz = ViewportMath.maxRegionForBlock(playerZ + halfBlocks);

            graphics.enableScissor(x, y, right, bottom);
            for (int rz = minRz; rz <= maxRz; rz++) {
                for (int rx = minRx; rx <= maxRx; rx++) {
                    double tileX0 = centerX + (MapMath.regionToBlock(rx) - playerX) * blocksX;
                    double tileY0 = centerY + (MapMath.regionToBlock(rz) - playerZ) * blocksX;
                    double tileX1 = tileX0 + Protocol.TILE_PIXELS * blocksX;
                    double tileY1 = tileY0 + Protocol.TILE_PIXELS * blocksX;
                    if (tileX1 <= x || tileY1 <= y || tileX0 >= right || tileY0 >= bottom) {
                        continue;
                    }
                    TileTextureManager.TileKey key =
                            new TileTextureManager.TileKey(world, dimension, rx, rz);
                    Identifier texture = mapClient.tiles().textureFor(key, now);
                    if (texture != null) {
                        showingStale |= mapClient.tiles().isStale(key);
                        TextureHandle handle = Minecraft.getInstance().getTextureManager().getTexture(texture);
                        graphics.blit(handle.textureView(), handle.sampler(),
                                (int) Math.round(tileX0), (int) Math.round(tileY0),
                                (int) Math.round(tileX1), (int) Math.round(tileY1),
                                0.0F, 1.0F, 0.0F, 1.0F);
                    }
                }
            }
            graphics.disableScissor();
        }

        // Border: dark one-pixel frame with a subtle inner highlight.
        graphics.fill(x - 1, y - 1, right + 1, y, BORDER_COLOR);
        graphics.fill(x - 1, bottom, right + 1, bottom + 1, BORDER_COLOR);
        graphics.fill(x - 1, y, x, bottom, BORDER_COLOR);
        graphics.fill(right, y, right + 1, bottom, BORDER_COLOR);
        graphics.fill(x, y, right, y + 1, BORDER_HIGHLIGHT);

        // North marker in a small dark pill at the top centre.
        Font font = Minecraft.getInstance().font;
        int northWidth = font.width("N");
        int northX = centerX - northWidth / 2;
        graphics.fill(centerX - 6, y + 3, centerX + 6, y + 13, LABEL_BACKGROUND);
        graphics.text(font, "N", northX, y + 4, NORTH_TEXT, false);

        MapRenderUtil.drawPlayerArrow(graphics, centerX, centerY, player.getYRot());

        if (drawCoords) {
            int screenWidth = graphics.guiWidth();
            int availableHeight = graphics.guiHeight();
            String coords = MapRenderUtil.fitText(font,
                    formatCoords(player.getBlockX(), player.getBlockY(), player.getBlockZ()),
                    Math.max(1, screenWidth - 8));
            int width = font.width(coords);
            int labelX = coordinateLabelX(centerX, width, screenWidth);
            boolean coordsBelowMinimap = bottom + 16 <= availableHeight;
            int labelY = coordsBelowMinimap ? bottom + 4 : y - 13;
            if (labelY < 0) {
                labelY = y + 4;
            }
            graphics.fill(labelX - 3, labelY - 2, labelX + width + 3, labelY + font.lineHeight + 1, LABEL_BACKGROUND);
            graphics.text(font, coords, labelX, labelY, LABEL_TEXT, false);
            if (mapClient.isMapServerOffline() || showingStale) {
                drawCachedNotice(graphics, font, centerX, screenWidth, availableHeight,
                        coordsBelowMinimap, labelY, y);
            }
        }
    }

    /** Shows that offline terrain comes from the local cache and may be stale. */
    private static void drawCachedNotice(GuiGraphicsExtractor graphics, Font font,
                                         int centerX, int screenWidth, int screenHeight,
                                         boolean coordsBelowMinimap, int coordsLabelY, int minimapY) {
        String text = MapRenderUtil.fitText(font, CACHED_NOTICE, Math.max(1, screenWidth - 8));
        int width = font.width(text);
        NoticeBounds bounds = cachedNoticeBounds(centerX, screenWidth, screenHeight, font.lineHeight,
                coordsBelowMinimap, coordsLabelY, minimapY, width);
        graphics.fill(bounds.x(), bounds.y(), bounds.x() + bounds.width(), bounds.y() + bounds.height(),
                NOTICE_BACKGROUND);
        graphics.outline(bounds.x(), bounds.y(), bounds.width(), bounds.height(), NOTICE_BORDER);
        graphics.text(font, text, bounds.textX(), bounds.textY(), NOTICE_TEXT, false);
    }

    /** Complete notice rectangle, clamped so both its outline and text stay on screen. */
    static NoticeBounds cachedNoticeBounds(int centerX, int screenWidth, int screenHeight,
                                           int lineHeight, boolean coordsBelowMinimap,
                                           int coordsLabelY, int minimapY, int textWidth) {
        int labelX = coordinateLabelX(centerX, textWidth, screenWidth);
        int gap = 4;
        int noticeY;
        if (coordsBelowMinimap) {
            noticeY = coordsLabelY + lineHeight + gap;
            if (noticeY + lineHeight + 2 > screenHeight) {
                noticeY = minimapY - lineHeight - gap - 2;
            }
        } else {
            noticeY = coordsLabelY - lineHeight - gap;
            if (noticeY < 0) {
                noticeY = coordsLabelY + lineHeight + gap;
            }
        }
        int minY = 2;
        int maxY = Math.max(minY, screenHeight - lineHeight - 2);
        noticeY = Math.max(minY, Math.min(maxY, noticeY));
        return new NoticeBounds(labelX - 3, noticeY - 2, textWidth + 6, lineHeight + 3,
                labelX, noticeY);
    }

    /** Coordinate label shown under the minimap. */
    static String formatCoords(int x, int y, int z) {
        return x + ", " + y + ", " + z;
    }

    /** Keeps a centred coordinate label fully inside the screen with a small side margin. */
    static int coordinateLabelX(int centerX, int labelWidth, int screenWidth) {
        int margin = 4;
        int maxX = Math.max(margin, screenWidth - margin - labelWidth);
        return Math.max(margin, Math.min(maxX, centerX - labelWidth / 2));
    }

    /**
     * Minimap scale in pixels per block. The supported range is
     * {@link MapConfig#MINIMAP_ZOOM_MIN}–{@link MapConfig#MINIMAP_ZOOM_MAX}.
     */
    static double minimapPixelsPerBlock(double configuredZoom) {
        if (Double.isNaN(configuredZoom)) {
            return 1.0;
        }
        return Math.max(MapConfig.MINIMAP_ZOOM_MIN,
                Math.min(MapConfig.MINIMAP_ZOOM_MAX, configuredZoom));
    }
}
