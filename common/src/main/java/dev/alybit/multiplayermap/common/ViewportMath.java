package dev.alybit.multiplayermap.common;

/**
 * Pure screen/world transforms for the fullscreen map. Shared by the Fabric screen and
 * unit tests; the web viewer mirrors the same formulas.
 */
public final class ViewportMath {
    private ViewportMath() {
    }

    public static final double MIN_ZOOM = 0.25;
    public static final double MAX_ZOOM = 8.0;

    public static double clampZoom(double zoom) {
        if (Double.isNaN(zoom)) {
            return 1.0;
        }
        return Math.max(MIN_ZOOM, Math.min(MAX_ZOOM, zoom));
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
