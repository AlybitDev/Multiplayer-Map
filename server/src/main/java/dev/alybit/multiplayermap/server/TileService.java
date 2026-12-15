package dev.alybit.multiplayermap.server;

import dev.alybit.multiplayermap.common.Hashing;
import dev.alybit.multiplayermap.common.Protocol;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.awt.image.DataBufferInt;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Composes region PNG tiles from stored chunk pixels and caches the result. A tile is
 * 256x256 RGBA pixels; missing chunks stay transparent.
 */
public final class TileService {
    public record Tile(byte[] png, String etag, int chunkCount) {
    }

    private record TileKey(String world, String dimension, int rx, int rz) {
    }

    private final RegionStore store;
    private final int tilePixels;
    private final int maxEntries;
    private final Map<TileKey, Tile> cache;

    public TileService(RegionStore store, int cacheSize) {
        if (cacheSize < 1) {
            throw new IllegalArgumentException("cacheSize must be at least 1");
        }
        this.store = store;
        this.tilePixels = Protocol.TILE_PIXELS;
        this.maxEntries = cacheSize;
        this.cache = new LinkedHashMap<>(16, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<TileKey, Tile> eldest) {
                return size() > maxEntries;
            }
        };
    }

    public Tile getTile(String world, String dimension, int rx, int rz) {
        TileKey key = new TileKey(world, dimension, rx, rz);
        synchronized (cache) {
            Tile cached = cache.get(key);
            if (cached != null) {
                return cached;
            }
        }
        Tile built = buildTile(world, dimension, rx, rz);
        synchronized (cache) {
            Tile existing = cache.get(key);
            if (existing != null) {
                return existing;
            }
            cache.put(key, built);
        }
        return built;
    }

    /** Drops cached tiles after chunks in those regions changed. */
    public void invalidate(String world, String dimension, Collection<RegionStore.RegionKey> regions) {
        synchronized (cache) {
            for (RegionStore.RegionKey region : regions) {
                cache.remove(new TileKey(world, dimension, region.rx(), region.rz()));
            }
        }
    }

    public void clearCache() {
        synchronized (cache) {
            cache.clear();
        }
    }

    private Tile buildTile(String world, String dimension, int rx, int rz) {
        byte[] region = store.readRegionCopy(world, dimension, rx, rz);
        BufferedImage image = new BufferedImage(tilePixels, tilePixels, BufferedImage.TYPE_INT_ARGB);
        int[] pixels = ((DataBufferInt) image.getRaster().getDataBuffer()).getData();
        int chunkCount = 0;

        if (region != null) {
            for (int index = 0; index < RegionStore.CHUNKS_PER_REGION; index++) {
                int entryOffset = RegionStore.REGION_HEADER_BYTES + index * RegionStore.ENTRY_BYTES;
                if (region[entryOffset] == 0) {
                    continue;
                }
                chunkCount++;
                int localChunkX = index % Protocol.CHUNKS_PER_TILE;
                int localChunkZ = index / Protocol.CHUNKS_PER_TILE;
                int pixelBase = entryOffset + RegionStore.ENTRY_HEADER_BYTES;
                for (int py = 0; py < Protocol.CHUNK_BLOCKS; py++) {
                    int tileRow = (localChunkZ * Protocol.CHUNK_BLOCKS + py) * tilePixels
                            + localChunkX * Protocol.CHUNK_BLOCKS;
                    int chunkRow = pixelBase + py * Protocol.CHUNK_BLOCKS * 4;
                    for (int px = 0; px < Protocol.CHUNK_BLOCKS; px++) {
                        int source = chunkRow + px * 4;
                        int r = region[source] & 0xff;
                        int g = region[source + 1] & 0xff;
                        int b = region[source + 2] & 0xff;
                        int a = region[source + 3] & 0xff;
                        pixels[tileRow + px] = (a << 24) | (r << 16) | (g << 8) | b;
                    }
                }
            }
        }

        byte[] png = encodePng(image);
        return new Tile(png, "\"" + Hashing.hex(Hashing.sha256(png)) + "\"", chunkCount);
    }

    private static byte[] encodePng(BufferedImage image) {
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream(4096);
            if (!ImageIO.write(image, "png", out)) {
                throw new IllegalStateException("No PNG writer available");
            }
            return out.toByteArray();
        } catch (IOException e) {
            throw new UncheckedIOException("Could not encode map tile", e);
        }
    }

    /** Returns true when an If-None-Match header matches the supplied strong ETag. */
    public static boolean etagMatches(String ifNoneMatchHeader, String etag) {
        if (ifNoneMatchHeader == null || etag == null) {
            return false;
        }
        String trimmed = ifNoneMatchHeader.trim();
        if (trimmed.equals("*")) {
            return true;
        }
        for (String candidate : trimmed.split(",")) {
            String value = candidate.trim();
            if (value.startsWith("W/")) {
                value = value.substring(2).trim();
            }
            if (value.equals(etag)) {
                return true;
            }
        }
        return false;
    }
}
