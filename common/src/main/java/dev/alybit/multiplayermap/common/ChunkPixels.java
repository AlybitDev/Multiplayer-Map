package dev.alybit.multiplayermap.common;

/**
 * Pixel conversion helpers. Wire format is 16x16 pixels in row-major order (north to south,
 * west to east), four bytes per pixel in R, G, B, A order. In-game colours use ARGB ints.
 */
public final class ChunkPixels {
    private ChunkPixels() {
    }

    public static byte[] fromArgb(int[] argbPixels) {
        if (argbPixels == null || argbPixels.length != Protocol.PIXELS_PER_CHUNK) {
            throw new IllegalArgumentException("Expected " + Protocol.PIXELS_PER_CHUNK + " ARGB pixels");
        }
        byte[] rgba = new byte[Protocol.CHUNK_PIXEL_BYTES];
        for (int i = 0; i < argbPixels.length; i++) {
            int argb = argbPixels[i];
            int offset = i * 4;
            rgba[offset] = (byte) (argb >>> 16);
            rgba[offset + 1] = (byte) (argb >>> 8);
            rgba[offset + 2] = (byte) argb;
            rgba[offset + 3] = (byte) (argb >>> 24);
        }
        return rgba;
    }

    public static int[] toArgb(byte[] rgbaPixels) {
        Validation.requireValidPixels(rgbaPixels);
        int[] argb = new int[Protocol.PIXELS_PER_CHUNK];
        for (int i = 0; i < argb.length; i++) {
            int offset = i * 4;
            int r = rgbaPixels[offset] & 0xff;
            int g = rgbaPixels[offset + 1] & 0xff;
            int b = rgbaPixels[offset + 2] & 0xff;
            int a = rgbaPixels[offset + 3] & 0xff;
            argb[i] = (a << 24) | (r << 16) | (g << 8) | b;
        }
        return argb;
    }

    public static byte[] blankRgba() {
        return new byte[Protocol.CHUNK_PIXEL_BYTES];
    }
}
