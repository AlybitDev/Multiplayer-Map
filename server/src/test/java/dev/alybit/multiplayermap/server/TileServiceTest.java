package dev.alybit.multiplayermap.server;

import dev.alybit.multiplayermap.common.Protocol;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TileServiceTest {
    @TempDir
    Path tempDir;

    private static byte[] solidPixels(int argb) {
        byte[] pixels = new byte[Protocol.CHUNK_PIXEL_BYTES];
        for (int i = 0; i < Protocol.PIXELS_PER_CHUNK; i++) {
            pixels[i * 4] = (byte) (argb >>> 16);
            pixels[i * 4 + 1] = (byte) (argb >>> 8);
            pixels[i * 4 + 2] = (byte) argb;
            pixels[i * 4 + 3] = (byte) (argb >>> 24);
        }
        return pixels;
    }

    @Test
    void missingRegionProducesTransparentTile() throws Exception {
        RegionStore store = new RegionStore(tempDir, 8);
        TileService tiles = new TileService(store, 8);
        TileService.Tile tile = tiles.getTile("w", "d:dim", 0, 0);
        assertEquals(0, tile.chunkCount());
        assertTrue(tile.etag().startsWith("\"") && tile.etag().endsWith("\""));
        BufferedImage image = ImageIO.read(new ByteArrayInputStream(tile.png()));
        assertEquals(Protocol.TILE_PIXELS, image.getWidth());
        assertEquals(Protocol.TILE_PIXELS, image.getHeight());
        assertEquals(0, image.getRGB(0, 0) >>> 24);
        assertEquals(0, image.getRGB(255, 255) >>> 24);
    }

    @Test
    void placesChunksAtCorrectTilePixelsIncludingNegativeRegions() throws Exception {
        RegionStore store = new RegionStore(tempDir, 8);
        TileService tiles = new TileService(store, 8);
        int red = 0xffff0000;
        int green = 0xff00ff00;
        store.applyUpdates("w", "d:dim", List.of(
                new RegionStore.ChunkUpdate(1, 2, solidPixels(red)),
                new RegionStore.ChunkUpdate(0, 0, solidPixels(green))), 1L);

        BufferedImage positive = ImageIO.read(new ByteArrayInputStream(tiles.getTile("w", "d:dim", 0, 0).png()));
        // Chunk (1,2) begins at block x=16, z=32.
        assertEquals(red, positive.getRGB(16, 32));
        assertEquals(red, positive.getRGB(31, 47));
        assertEquals(green, positive.getRGB(0, 0));
        assertEquals(green, positive.getRGB(15, 15));
        assertEquals(0, positive.getRGB(32, 32) >>> 24);

        // Chunk (-1,-1) is the south-east-most chunk of region (-1,-1).
        store.applyUpdates("w", "d:dim", List.of(new RegionStore.ChunkUpdate(-1, -1, solidPixels(red))), 2L);
        BufferedImage negative = ImageIO.read(new ByteArrayInputStream(tiles.getTile("w", "d:dim", -1, -1).png()));
        assertEquals(red, negative.getRGB(255, 255));
        assertEquals(red, negative.getRGB(240, 240));
        assertEquals(0, negative.getRGB(239, 239) >>> 24);
        assertEquals(0, negative.getRGB(0, 0) >>> 24);
    }

    @Test
    void cacheIsInvalidatedAfterChunkUpdateAndEtagChanges() throws Exception {
        RegionStore store = new RegionStore(tempDir, 8);
        TileService tiles = new TileService(store, 8);
        byte[] first = solidPixels(0xff102030);
        byte[] second = solidPixels(0xff405060);

        store.applyUpdates("w", "d:dim", List.of(new RegionStore.ChunkUpdate(0, 0, first)), 1L);
        TileService.Tile before = tiles.getTile("w", "d:dim", 0, 0);
        assertEquals(1, before.chunkCount());
        TileService.Tile cached = tiles.getTile("w", "d:dim", 0, 0);
        assertEquals(before.etag(), cached.etag());

        store.applyUpdates("w", "d:dim", List.of(new RegionStore.ChunkUpdate(1, 0, second)), 2L);
        tiles.invalidate("w", "d:dim", List.of(new RegionStore.RegionKey(0, 0)));
        TileService.Tile afterAdd = tiles.getTile("w", "d:dim", 0, 0);
        assertEquals(2, afterAdd.chunkCount());
        assertNotEquals(before.etag(), afterAdd.etag());

        store.applyUpdates("w", "d:dim", List.of(new RegionStore.ChunkUpdate(0, 0, second)), 3L);
        tiles.invalidate("w", "d:dim", List.of(new RegionStore.RegionKey(0, 0)));
        TileService.Tile afterReplace = tiles.getTile("w", "d:dim", 0, 0);
        assertNotEquals(afterAdd.etag(), afterReplace.etag());
        BufferedImage image = ImageIO.read(new ByteArrayInputStream(afterReplace.png()));
        assertEquals(0xff405060, image.getRGB(0, 0));

        TileService.Tile other = tiles.getTile("w", "other:dim", 0, 0);
        assertEquals(0, other.chunkCount());
    }

    @Test
    void etagMatchingHandlesListsAndWeakTags() {
        String etag = "\"abc\"";
        assertTrue(TileService.etagMatches("\"abc\"", etag));
        assertTrue(TileService.etagMatches("W/\"abc\"", etag));
        assertTrue(TileService.etagMatches("\"other\", \"abc\"", etag));
        assertTrue(TileService.etagMatches("*", etag));
        assertFalse(TileService.etagMatches("\"other\"", etag));
        assertFalse(TileService.etagMatches(null, etag));
        assertFalse(TileService.etagMatches("\"abc\"", null));
    }

    @Test
    void transparentStoredChunksDoNotCountAsVisibleTerrain() throws Exception {
        RegionStore store = new RegionStore(tempDir, 8);
        TileService tiles = new TileService(store, 8);
        store.applyUpdates("w", "d:dim", List.of(new RegionStore.ChunkUpdate(0, 0, new byte[Protocol.CHUNK_PIXEL_BYTES])), 1L);
        TileService.Tile blank = tiles.getTile("w", "d:dim", 0, 0);
        assertEquals(0, blank.chunkCount());
        BufferedImage image = ImageIO.read(new ByteArrayInputStream(blank.png()));
        assertEquals(0, image.getRGB(0, 0) >>> 24);

        // A stored transparent chunk is still visible through freshness metadata and stats.
        assertEquals(1, store.listPresentChunks("w", "d:dim", 0, 0).size());
        assertEquals(1, store.statsFor("w", "d:dim").chunks());

        store.applyUpdates("w", "d:dim", List.of(new RegionStore.ChunkUpdate(0, 0, solidPixels(0xff336699))), 2L);
        tiles.invalidate("w", "d:dim", List.of(new RegionStore.RegionKey(0, 0)));
        assertEquals(1, tiles.getTile("w", "d:dim", 0, 0).chunkCount());
    }

    @Test
    void unrelatedInvalidationDoesNotRestartTheBuild() throws Exception {
        RegionStore store = new RegionStore(tempDir.resolve("unrelated-data"), 8);
        store.applyUpdates("w", "d:dim",
                List.of(new RegionStore.ChunkUpdate(0, 0, solidPixels(0xff112233))), 1L);
        AtomicInteger builds = new AtomicInteger();
        TileService[] holder = new TileService[1];
        holder[0] = new TileService(store, 8, () -> {
            if (builds.incrementAndGet() == 1) {
                holder[0].invalidate("w", "d:dim", List.of(new RegionStore.RegionKey(5, 5)));
            }
        });

        TileService.Tile tile = holder[0].getTile("w", "d:dim", 0, 0);
        assertEquals(1, builds.get());
        TileService.Tile cached = holder[0].getTile("w", "d:dim", 0, 0);
        assertEquals(tile.etag(), cached.etag());
        assertEquals(1, builds.get(), "an unrelated region invalidation must not rebuild or restart this tile");
    }

    @Test
    void overlappingInvalidationPreventsCachingAPreUploadBuild() throws Exception {
        RegionStore store = new RegionStore(tempDir.resolve("race-data"), 8);
        byte[] oldPixels = solidPixels(0xff111111);
        byte[] newPixels = solidPixels(0xff222222);
        store.applyUpdates("w", "d:dim", List.of(new RegionStore.ChunkUpdate(0, 0, oldPixels)), 1L);

        AtomicBoolean overlapOnce = new AtomicBoolean(true);
        TileService[] holder = new TileService[1];
        holder[0] = new TileService(store, 8, () -> {
            if (overlapOnce.compareAndSet(true, false)) {
                // Simulates an upload committing and invalidating while the first build is in flight.
                store.applyUpdates("w", "d:dim", List.of(new RegionStore.ChunkUpdate(0, 0, newPixels)), 2L);
                holder[0].invalidate("w", "d:dim", List.of(new RegionStore.RegionKey(0, 0)));
            }
        });

        TileService.Tile tile = holder[0].getTile("w", "d:dim", 0, 0);
        BufferedImage image = ImageIO.read(new ByteArrayInputStream(tile.png()));
        assertEquals(0xff222222, image.getRGB(0, 0), "the stale pre-upload tile must not be returned");
        assertEquals(1, tile.chunkCount());

        TileService.Tile cached = holder[0].getTile("w", "d:dim", 0, 0);
        assertEquals(tile.etag(), cached.etag());
        BufferedImage cachedImage = ImageIO.read(new ByteArrayInputStream(cached.png()));
        assertEquals(0xff222222, cachedImage.getRGB(0, 0));
        assertFalse(overlapOnce.get());
    }
}
