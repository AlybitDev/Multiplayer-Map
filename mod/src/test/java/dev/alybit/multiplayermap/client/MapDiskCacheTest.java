package dev.alybit.multiplayermap.client;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MapDiskCacheTest {
    @TempDir
    Path tempDir;

    private static final String SERVER_A = MapDiskCache.serverScope("https://a.example", "pw-a");
    private static final String SERVER_B = MapDiskCache.serverScope("https://b.example", "pw-b");

    private static TileTextureManager.TileKey tile(int rx, int rz) {
        return new TileTextureManager.TileKey("w", "d:dim", rx, rz);
    }

    private static OverviewTextureManager.OverviewKey overview() {
        return new OverviewTextureManager.OverviewKey("w", "d:dim");
    }

    private static List<Path> cachedFiles(Path root) throws IOException {
        try (Stream<Path> walk = Files.walk(root)) {
            return walk.filter(Files::isRegularFile).toList();
        }
    }

    @Test
    void cacheScopeChangesWithServerUrlAndCredential() {
        String scope = MapDiskCache.serverScope("https://a.example", "password-one");
        assertEquals(64, scope.length());
        assertEquals(scope, MapDiskCache.serverScope("https://a.example", "password-one"));
        assertFalse(scope.equals(MapDiskCache.serverScope("https://a.example", "password-two")),
                "a replaced password must not read the previous cache");
        assertFalse(scope.equals(MapDiskCache.serverScope("https://b.example", "password-one")),
                "a different server must not read the previous cache");
    }

    @Test
    void removeScopeDeletesOnlyThatServersCache() {
        MapDiskCache cache = new MapDiskCache(tempDir.resolve("cache"));
        cache.storeTile(SERVER_A, tile(0, 0), new byte[]{1}, "\"a\"");
        cache.storeOverview(SERVER_A, overview(), new byte[]{2}, "\"a\"", 16, 16, 0, 0, 16, 16);
        cache.storeTile(SERVER_B, tile(0, 0), new byte[]{3}, "\"b\"");
        cache.removeScope(SERVER_A);
        assertNull(cache.loadTile(SERVER_A, tile(0, 0)));
        assertNull(cache.loadOverview(SERVER_A, overview()));
        assertNotNull(cache.loadTile(SERVER_B, tile(0, 0)), "other server scopes must remain cached");
        cache.removeScope("not-a-scope");
        assertNotNull(cache.loadTile(SERVER_B, tile(0, 0)));
    }

    @Test
    void tileRoundTripIsScopedByServerAndKey() {
        MapDiskCache cache = new MapDiskCache(tempDir.resolve("cache"));
        byte[] png = {1, 2, 3, 4};
        assertNull(cache.loadTile(SERVER_A, tile(1, 2)));

        cache.storeTile(SERVER_A, tile(1, 2), png, "\"etag-1\"");
        MapDiskCache.CachedTile loaded = cache.loadTile(SERVER_A, tile(1, 2));
        assertNotNull(loaded);
        assertArrayEquals(png, loaded.png());
        assertEquals("\"etag-1\"", loaded.etag());
        assertNull(cache.loadTile(SERVER_A, tile(2, 1)), "coordinates are part of the key");
        assertNull(cache.loadTile(SERVER_B, tile(1, 2)), "servers must not share cached maps");

        byte[] replacement = {5, 6};
        cache.storeTile(SERVER_A, tile(1, 2), replacement, null);
        loaded = cache.loadTile(SERVER_A, tile(1, 2));
        assertNotNull(loaded);
        assertArrayEquals(replacement, loaded.png());
        assertNull(loaded.etag());
    }

    @Test
    void overviewRoundTripPreservesMetadataAndBounds() {
        MapDiskCache cache = new MapDiskCache(tempDir.resolve("cache"));
        byte[] png = {9, 8, 7};
        cache.storeOverview(SERVER_A, overview(), png, "\"ov-etag\"", 32, 16, -100, -200, 300, 400);
        MapDiskCache.CachedOverview loaded = cache.loadOverview(SERVER_A, overview());
        assertNotNull(loaded);
        assertArrayEquals(png, loaded.png());
        assertEquals("\"ov-etag\"", loaded.etag());
        assertEquals(32, loaded.width());
        assertEquals(16, loaded.height());
        assertEquals(-100, loaded.minX());
        assertEquals(-200, loaded.minZ());
        assertEquals(300, loaded.maxX());
        assertEquals(400, loaded.maxZ());
        assertNull(cache.loadOverview(SERVER_B, overview()));
    }

    @Test
    void corruptCacheFilesAreRemovedAndTreatedAsMisses() throws IOException {
        MapDiskCache cache = new MapDiskCache(tempDir.resolve("cache"));
        cache.storeTile(SERVER_A, tile(0, 0), new byte[]{1, 2, 3}, "\"etag\"");
        Path tileFile = cachedFiles(tempDir.resolve("cache")).get(0);
        Files.write(tileFile, new byte[]{0, 1, 2});
        assertNull(cache.loadTile(SERVER_A, tile(0, 0)));
        assertFalse(Files.exists(tileFile), "corrupt cache files should be removed");

        cache.storeOverview(SERVER_A, overview(), new byte[]{1, 2, 3}, null, 16, 16, 0, 0, 16, 16);
        Path overviewFile = cachedFiles(tempDir.resolve("cache")).get(0);
        byte[] truncated = Files.readAllBytes(overviewFile);
        Files.write(overviewFile, java.util.Arrays.copyOf(truncated, 10));
        assertNull(cache.loadOverview(SERVER_A, overview()));
        assertFalse(Files.exists(overviewFile));
    }

    @Test
    void invalidKeysAreIgnoredAndWriteNoFiles() {
        MapDiskCache cache = new MapDiskCache(tempDir.resolve("cache"));
        cache.storeTile("not-a-scope", tile(0, 0), new byte[]{1}, null);
        cache.storeTile(SERVER_A, new TileTextureManager.TileKey("../evil", "d:dim", 0, 0), new byte[]{1}, null);
        cache.storeTile(SERVER_A, new TileTextureManager.TileKey("w", "../evil", 0, 0), new byte[]{1}, null);
        cache.storeOverview(SERVER_A, new OverviewTextureManager.OverviewKey("", "d:dim"),
                new byte[]{1}, null, 16, 16, 0, 0, 16, 16);
        cache.storeOverview(SERVER_A, overview(), new byte[0], null, 16, 16, 0, 0, 16, 16);
        assertFalse(Files.exists(tempDir.resolve("cache")));
    }

    @Test
    void cacheWritesAreAtomicAndLeaveNoTempFiles() throws IOException {
        MapDiskCache cache = new MapDiskCache(tempDir.resolve("cache"));
        cache.storeTile(SERVER_A, tile(0, 0), new byte[]{1, 2, 3}, "\"etag\"");
        List<Path> files = cachedFiles(tempDir.resolve("cache"));
        assertEquals(1, files.size());
        assertFalse(files.get(0).getFileName().toString().endsWith(".part"));
        assertTrue(files.get(0).getFileName().toString().endsWith(".tile"));
    }

    @Test
    void pruningRemovesOldestFilesWhenCountOrByteLimitsAreExceeded() throws IOException {
        Path countRoot = tempDir.resolve("count-cache");
        MapDiskCache countCache = new MapDiskCache(countRoot, 2, Long.MAX_VALUE, 1);
        byte[] png = {1, 2, 3};
        countCache.storeTile(SERVER_A, tile(0, 0), png, null);
        setOldestTime(countRoot, "0_0.tile", 1_000L);
        countCache.storeTile(SERVER_A, tile(1, 0), png, null);
        setOldestTime(countRoot, "1_0.tile", 2_000L);
        countCache.storeTile(SERVER_A, tile(2, 0), png, null);
        assertNull(countCache.loadTile(SERVER_A, tile(0, 0)));
        assertNotNull(countCache.loadTile(SERVER_A, tile(1, 0)));
        assertNotNull(countCache.loadTile(SERVER_A, tile(2, 0)));
        assertEquals(2, cachedFiles(countRoot).size());

        Path byteRoot = tempDir.resolve("byte-cache");
        byte[] large = new byte[1_000];
        MapDiskCache byteCache = new MapDiskCache(byteRoot, 100, 1_500, 1);
        byteCache.storeTile(SERVER_A, tile(0, 0), large, null);
        setOldestTime(byteRoot, "0_0.tile", 1_000L);
        byteCache.storeTile(SERVER_A, tile(1, 0), large, null);
        assertNull(byteCache.loadTile(SERVER_A, tile(0, 0)));
        assertNotNull(byteCache.loadTile(SERVER_A, tile(1, 0)));
        assertEquals(1, cachedFiles(byteRoot).size());
    }

    private static void setOldestTime(Path root, String suffix, long millis) throws IOException {
        try (Stream<Path> walk = Files.walk(root)) {
            Path path = walk.filter(Files::isRegularFile)
                    .filter(candidate -> candidate.getFileName().toString().endsWith(suffix))
                    .findFirst()
                    .orElseThrow();
            Files.setLastModifiedTime(path, FileTime.fromMillis(millis));
        }
    }
}
