package dev.alybit.multiplayermap.common;

/**
 * Coordinate conversions. The map is north-up: negative Z is toward the top of a tile.
 */
public final class MapMath {
    private MapMath() {
    }

    public static int blockToChunk(int blockCoord) {
        return Math.floorDiv(blockCoord, Protocol.CHUNK_BLOCKS);
    }

    public static int blockToRegion(int blockCoord) {
        return Math.floorDiv(blockCoord, Protocol.TILE_PIXELS);
    }

    public static int chunkToRegion(int chunkCoord) {
        return Math.floorDiv(chunkCoord, Protocol.CHUNKS_PER_TILE);
    }

    public static int regionToChunk(int regionCoord) {
        return regionCoord * Protocol.CHUNKS_PER_TILE;
    }

    public static int regionToBlock(int regionCoord) {
        return regionCoord * Protocol.TILE_PIXELS;
    }

    /** 0..15, including for negative chunk coordinates. */
    public static int chunkIndexInRegion(int chunkCoord) {
        return Math.floorMod(chunkCoord, Protocol.CHUNKS_PER_TILE);
    }

    /** 0..255, including for negative block coordinates. */
    public static int blockIndexInRegion(int blockCoord) {
        return Math.floorMod(blockCoord, Protocol.TILE_PIXELS);
    }

    /** Pixel offset inside a 16x16 chunk, 0..15, including negative coordinates. */
    public static int blockIndexInChunk(int blockCoord) {
        return Math.floorMod(blockCoord, Protocol.CHUNK_BLOCKS);
    }

    public static boolean isValidChunk(int chunkX, int chunkZ) {
        return chunkX >= Protocol.MIN_CHUNK_COORD && chunkX <= Protocol.MAX_CHUNK_COORD
                && chunkZ >= Protocol.MIN_CHUNK_COORD && chunkZ <= Protocol.MAX_CHUNK_COORD;
    }

    public static boolean isValidRegion(int regionX, int regionZ) {
        return regionX >= Protocol.MIN_REGION_COORD && regionX <= Protocol.MAX_REGION_COORD
                && regionZ >= Protocol.MIN_REGION_COORD && regionZ <= Protocol.MAX_REGION_COORD;
    }

    /** Stable key for a chunk, used in in-memory maps. */
    public static long chunkKey(int chunkX, int chunkZ) {
        return ((long) chunkX << 32) | (chunkZ & 0xffffffffL);
    }

    public static long regionKey(int regionX, int regionZ) {
        return ((long) regionX << 32) | (regionZ & 0xffffffffL);
    }
}
