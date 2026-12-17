package dev.alybit.multiplayermap.server;

import dev.alybit.multiplayermap.common.Hashing;
import dev.alybit.multiplayermap.common.MapMath;
import dev.alybit.multiplayermap.common.Protocol;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.awt.image.DataBufferInt;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Builds a small overview image of the whole explored bounding box for a dimension. The web
 * viewer uses it when the full map does not fit into the normal tile request budget (for
 * example when pressing Fit on a very large explored area). Cached with ETags and invalidated
 * when chunks are uploaded.
 */
final class OverviewService {
    static final int MAX_DIMENSION = 512;

    record Overview(byte[] png, String etag, int width, int height,
                    long minBlockX, long minBlockZ, long maxBlockX, long maxBlockZ) {
    }

    private record Key(String world, String dimension) {
    }

    private final RegionStore store;
    private final Map<Key, Overview> cache;
    private final Runnable afterBuildHook;
    private final Runnable beforeSnapshotHook;
    /** Per-dimension build revision bumped by invalidation; prevents caching stale builds. */
    private final Map<Key, Long> revisions = new HashMap<>();

    OverviewService(RegionStore store, int cacheSize) {
        this(store, cacheSize, () -> {
        });
    }

    OverviewService(RegionStore store, int cacheSize, Runnable afterBuildHook) {
        this(store, cacheSize, afterBuildHook, () -> {
        });
    }

    /** Package-private test seams for deterministic build/invalidation interleavings. */
    OverviewService(RegionStore store, int cacheSize, Runnable afterBuildHook, Runnable beforeSnapshotHook) {
        this.store = store;
        this.afterBuildHook = afterBuildHook == null ? () -> {
        } : afterBuildHook;
        this.beforeSnapshotHook = beforeSnapshotHook == null ? () -> {
        } : beforeSnapshotHook;
        this.cache = new LinkedHashMap<>(8, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<Key, Overview> eldest) {
                return size() > Math.max(1, cacheSize);
            }
        };
    }

    /** Returns {@code null} when the dimension has no stored chunks. */
    Overview getOverview(String world, String dimension) {
        Key key = new Key(world, dimension);
        long startRevision;
        synchronized (cache) {
            Overview cached = cache.get(key);
            if (cached != null) {
                return cached;
            }
            startRevision = revisions.getOrDefault(key, 0L);
        }
        Overview built = buildOverview(world, dimension);
        if (built == null) {
            return null;
        }
        afterBuildHook.run();
        synchronized (cache) {
            Overview existing = cache.get(key);
            if (existing != null) {
                return existing;
            }
            if (revisions.getOrDefault(key, 0L) == startRevision) {
                cache.put(key, built);
            }
        }
        return built;
    }

    void invalidate(String world, String dimension) {
        Key key = new Key(world, dimension);
        synchronized (cache) {
            cache.remove(key);
            revisions.merge(key, 1L, Long::sum);
        }
    }

    private Overview buildOverview(String world, String dimension) {
        if (!store.statsFor(world, dimension).hasChunks()) {
            return null;
        }
        beforeSnapshotHook.run();
        int widthPx;
        int heightPx;
        long minBlockX;
        long minBlockZ;
        long maxBlockX;
        long maxBlockZ;
        int[] pixels;

        // Hold the dimension lock while taking stats and reading regions so the raster bounds
        // and pixels come from one coherent snapshot even if an upload extends the map.
        synchronized (store.dimensionLock(world, dimension)) {
            RegionStore.DimStats stats = store.statsFor(world, dimension);
            if (!stats.hasChunks()) {
                return null;
            }
            minBlockX = (long) stats.minChunkX() * Protocol.CHUNK_BLOCKS;
            minBlockZ = (long) stats.minChunkZ() * Protocol.CHUNK_BLOCKS;
            maxBlockX = ((long) stats.maxChunkX() + 1L) * Protocol.CHUNK_BLOCKS;
            maxBlockZ = ((long) stats.maxChunkZ() + 1L) * Protocol.CHUNK_BLOCKS;
            long widthBlocks = Math.max(1L, maxBlockX - minBlockX);
            long heightBlocks = Math.max(1L, maxBlockZ - minBlockZ);

            if (widthBlocks >= heightBlocks) {
                widthPx = MAX_DIMENSION;
                heightPx = (int) Math.max(1L, Math.round((double) heightBlocks * widthPx / widthBlocks));
            } else {
                heightPx = MAX_DIMENSION;
                widthPx = (int) Math.max(1L, Math.round((double) widthBlocks * heightPx / heightBlocks));
            }
            pixels = new int[widthPx * heightPx];

            List<int[]> regions = store.listStoredRegions(world, dimension);
            for (int[] regionCoords : regions) {
                int rx = regionCoords[0];
                int rz = regionCoords[1];
                byte[] region = store.readRegionCopy(world, dimension, rx, rz);
                if (region == null) {
                    continue;
                }
                int baseChunkX = MapMath.regionToChunk(rx);
                int baseChunkZ = MapMath.regionToChunk(rz);
                for (int index = 0; index < RegionStore.CHUNKS_PER_REGION; index++) {
                    int entryOffset = RegionStore.REGION_HEADER_BYTES + index * RegionStore.ENTRY_BYTES;
                    if (region[entryOffset] == 0) {
                        continue;
                    }
                    int chunkX = baseChunkX + index % Protocol.CHUNKS_PER_TILE;
                    int chunkZ = baseChunkZ + index / Protocol.CHUNKS_PER_TILE;
                    if (chunkX < stats.minChunkX() || chunkX > stats.maxChunkX()
                            || chunkZ < stats.minChunkZ() || chunkZ > stats.maxChunkZ()) {
                        continue;
                    }
                    long chunkBaseX = (long) chunkX * Protocol.CHUNK_BLOCKS;
                    long chunkBaseZ = (long) chunkZ * Protocol.CHUNK_BLOCKS;
                    int pixelBase = entryOffset + RegionStore.ENTRY_HEADER_BYTES;
                    for (int py = 0; py < Protocol.CHUNK_BLOCKS; py++) {
                        long dz = chunkBaseZ + py - minBlockZ;
                        int yStart = (int) (dz * heightPx / heightBlocks);
                        int yEnd = (int) (((dz + 1) * heightPx + heightBlocks - 1) / heightBlocks);
                        int rowOffset = pixelBase + py * Protocol.CHUNK_BLOCKS * 4;
                        for (int px = 0; px < Protocol.CHUNK_BLOCKS; px++) {
                            int source = rowOffset + px * 4;
                            int a = region[source + 3] & 0xff;
                            if (a == 0) {
                                continue;
                            }
                            long dx = chunkBaseX + px - minBlockX;
                            // Cover every overview pixel whose nearest source block is this block, so
                            // upscaled overviews never have transparent sampling gaps.
                            int xStart = (int) (dx * widthPx / widthBlocks);
                            int xEnd = (int) (((dx + 1) * widthPx + widthBlocks - 1) / widthBlocks);
                            int r = region[source] & 0xff;
                            int g = region[source + 1] & 0xff;
                            int b = region[source + 2] & 0xff;
                            int argb = (a << 24) | (r << 16) | (g << 8) | b;
                            for (int oy = yStart; oy < yEnd; oy++) {
                                int row = oy * widthPx;
                                for (int ox = xStart; ox < xEnd; ox++) {
                                    pixels[row + ox] = argb;
                                }
                            }
                        }
                    }
                }
            }
        }

        BufferedImage image = new BufferedImage(widthPx, heightPx, BufferedImage.TYPE_INT_ARGB);
        int[] destination = ((DataBufferInt) image.getRaster().getDataBuffer()).getData();
        System.arraycopy(pixels, 0, destination, 0, pixels.length);
        byte[] png = encodePng(image);
        String boundsKey = minBlockX + "," + minBlockZ + "," + maxBlockX + "," + maxBlockZ;
        String etag = "\"" + Hashing.sha256Hex(boundsKey + "|" + Hashing.hex(Hashing.sha256(png))) + "\"";
        return new Overview(png, etag, widthPx, heightPx, minBlockX, minBlockZ, maxBlockX, maxBlockZ);
    }

    private static byte[] encodePng(BufferedImage image) {
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream(4096);
            if (!ImageIO.write(image, "png", out)) {
                throw new IllegalStateException("No PNG writer available");
            }
            return out.toByteArray();
        } catch (IOException e) {
            throw new UncheckedIOException("Could not encode map overview", e);
        }
    }
}
