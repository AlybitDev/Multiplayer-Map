package dev.alybit.multiplayermap.common;

/**
 * Pure screen/world transforms for the fullscreen map. Shared by the Fabric screen and
 * unit tests; the web viewer mirrors the same formulas.
 */
public final class ViewportMath {
    private ViewportMath() {
    }

    public static final double MIN_ZOOM = 0.0025;
    public static final double MAX_ZOOM = 8.0;
    /** Above this many region tiles per screen axis the mod switches to the server overview. */
    public static final int MAX_TILES_PER_AXIS = 12;

    public static double clampZoom(double zoom) {
        if (Double.isNaN(zoom)) {
            return 1.0;
        }
        return Math.max(MIN_ZOOM, Math.min(MAX_ZOOM, zoom));
    }

    /**
     * True when the viewport spans too many region tiles at this zoom. Callers then use the
     * server-rendered overview image instead of requesting individual tiles far outside the
     * normal request budget.
     */
    public static boolean shouldUseOverview(double pixelsPerBlock, double viewportWidth, double viewportHeight) {
        double largestAxis = Math.max(viewportWidth, viewportHeight);
        double minTileZoom = Math.max(MIN_ZOOM, largestAxis / (Protocol.TILE_PIXELS * (double) MAX_TILES_PER_AXIS));
        return pixelsPerBlock < minTileZoom;
    }

    /** World block X at a screen X, given the block at screen centre and pixels per block. */
    public static double screenToBlockX(double screenX, double centerScreenX, double centerBlockX, double pixelsPerBlock) {
        return centerBlockX + (screenX - centerScreenX) / pixelsPerBlock;
    }

    /** World block Z at a screen Y; the map is north-up, so Y increases with Z. */
    public static double screenToBlockZ(double screenY, double centerScreenY, double centerBlockZ, double pixelsPerBlock) {
        return centerBlockZ + (screenY - centerScreenY) / pixelsPerBlock;
    }

    public static double blockToScreenX(double blockX, double centerScreenX, double centerBlockX, double pixelsPerBlock) {
        return centerScreenX + (blockX - centerBlockX) * pixelsPerBlock;
    }

    public static double blockToScreenZ(double blockZ, double centerScreenY, double centerBlockZ, double pixelsPerBlock) {
        return centerScreenY + (blockZ - centerBlockZ) * pixelsPerBlock;
    }

    public static int minRegionForBlock(double blockCoord) {
        return MapMath.blockToRegion((int) Math.floor(blockCoord));
    }

    public static int maxRegionForBlock(double blockCoord) {
        // A world coordinate of 255.9 still lies inside block 255 (region 0); only the
        // next full block (256.0) crosses into region 1.
        return MapMath.blockToRegion((int) Math.floor(blockCoord));
    }
}
