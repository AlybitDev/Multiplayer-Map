package dev.alybit.multiplayermap.common;

/**
 * Wire-format constants shared by the Fabric mod and the map server.
 *
 * <p>Coordinates on the wire are always chunk coordinates or region coordinates
 * unless a name says otherwise. One region (also one map tile) is 16x16 chunks,
 * or 256x256 blocks, at one pixel per block.</p>
 */
public final class Protocol {
    private Protocol() {
    }

    /** Version sent in request bodies and checked by both sides. */
    public static final int VERSION = 1;

    public static final int CHUNK_BLOCKS = 16;
    public static final int CHUNKS_PER_TILE = 16;
    public static final int TILE_PIXELS = CHUNK_BLOCKS * CHUNKS_PER_TILE;
    public static final int PIXELS_PER_CHUNK = CHUNK_BLOCKS * CHUNK_BLOCKS;
    /** RGBA, four bytes per pixel. */
    public static final int CHUNK_PIXEL_BYTES = PIXELS_PER_CHUNK * 4;
    public static final int HASH_BYTES = 8;
    public static final int HASH_HEX_LENGTH = HASH_BYTES * 2;

    public static final int MAX_CHUNKS_PER_UPLOAD = 128;
    public static final int MAX_REGIONS_PER_FRESHNESS_REQUEST = 16;
    /** Hard cap on a decoded (or decompressed) request body. */
    public static final int MAX_BODY_BYTES = 1024 * 1024;
    /** Raw PNG tiles are well below this; used for downloaded tile responses. */
    public static final int MAX_TILE_BYTES = 2 * 1024 * 1024;

    /** Minecraft's vanilla world border is +/- 29,999,984 blocks. */
    public static final int MAX_WORLD_BORDER_BLOCKS = 30_000_000;
    public static final int MIN_CHUNK_COORD = Math.floorDiv(-MAX_WORLD_BORDER_BLOCKS, CHUNK_BLOCKS);
    public static final int MAX_CHUNK_COORD = Math.floorDiv(MAX_WORLD_BORDER_BLOCKS, CHUNK_BLOCKS);
    public static final int MIN_REGION_COORD = Math.floorDiv(MIN_CHUNK_COORD, CHUNKS_PER_TILE);
    public static final int MAX_REGION_COORD = Math.floorDiv(MAX_CHUNK_COORD, CHUNKS_PER_TILE);

    public static final String API_PREFIX = "/api/v1";
    public static final String PATH_HEALTH = "/healthz";
    public static final String PATH_INFO = API_PREFIX + "/info";
    public static final String PATH_INGEST = API_PREFIX + "/ingest";
    public static final String PATH_FRESHNESS = API_PREFIX + "/freshness";
    public static final String PATH_TILE = API_PREFIX + "/tile";
    public static final String PATH_META = API_PREFIX + "/meta";
    public static final String PATH_WORLDS = API_PREFIX + "/worlds";
    public static final String PATH_OVERVIEW = API_PREFIX + "/overview";
    public static final String PATH_VIEWER = "/";

    public static final String USER_AGENT = "MultiplayerMap/1.0";
}
