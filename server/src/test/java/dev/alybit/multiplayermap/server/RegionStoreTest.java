package dev.alybit.multiplayermap.server;

import dev.alybit.multiplayermap.common.Hashing;
import dev.alybit.multiplayermap.common.Protocol;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RegionStoreTest {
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
    void storesUpdatesAndPersistsAcrossInstances() {
        Path data = tempDir.resolve("data");
        RegionStore store = new RegionStore(data, 4);
        byte[] pixels = solidPixels(0xff336699);
        Set<RegionStore.RegionKey> changed = store.applyUpdates("mc.example.org", "minecraft:overworld",
                List.of(new RegionStore.ChunkUpdate(3, -5, pixels)), 1_000L);
        assertEquals(Set.of(new RegionStore.RegionKey(0, -1)), changed);
        assertTrue(store.regionFileExists("mc.example.org", "minecraft:overworld", 0, -1));

        List<RegionStore.ChunkMeta> meta = store.listPresentChunks("mc.example.org", "minecraft:overworld", 0, -1);
        assertEquals(1, meta.size());
        assertEquals(3, meta.get(0).x());
        assertEquals(-5, meta.get(0).z());
        assertEquals(1_000L, meta.get(0).updatedAt());
        assertEquals(Hashing.chunkHashHex(pixels), meta.get(0).hash());

        RegionStore.DimStats stats = store.statsFor("mc.example.org", "minecraft:overworld");
        assertEquals(1, stats.chunks());
        assertEquals(1, stats.regions());
        assertEquals(1_000L, stats.lastUpdatedAt());

        RegionStore reloaded = new RegionStore(data, 4);
        byte[] region = reloaded.readRegionCopy("mc.example.org", "minecraft:overworld", 0, -1);
        assertNotNull(region);
        assertEquals(RegionStore.REGION_FILE_BYTES, region.length);
        assertEquals(1, reloaded.listPresentChunks("mc.example.org", "minecraft:overworld", 0, -1).size());
        assertEquals(1, reloaded.statsFor("mc.example.org", "minecraft:overworld").chunks());
    }

    @Test
    void overwritingAChunkUpdatesTimestampAndHashWithoutDoubleCounting() {
        RegionStore store = new RegionStore(tempDir, 8);
        byte[] first = solidPixels(0xff112233);
        byte[] second = solidPixels(0xff445566);
        store.applyUpdates("w", "d:dim", List.of(new RegionStore.ChunkUpdate(0, 0, first)), 100L);
        store.applyUpdates("w", "d:dim", List.of(new RegionStore.ChunkUpdate(0, 0, second)), 250L);
        RegionStore.DimStats stats = store.statsFor("w", "d:dim");
        assertEquals(1, stats.chunks());
        assertEquals(1, stats.regions());
        assertEquals(250L, stats.lastUpdatedAt());
        RegionStore.ChunkMeta meta = store.listPresentChunks("w", "d:dim", 0, 0).get(0);
        assertEquals(250L, meta.updatedAt());
        assertEquals(Hashing.chunkHashHex(second), meta.hash());

        // Updating a different chunk in the same region keeps the region count at one.
        store.applyUpdates("w", "d:dim", List.of(new RegionStore.ChunkUpdate(1, 0, first)), 300L);
        stats = store.statsFor("w", "d:dim");
        assertEquals(2, stats.chunks());
        assertEquals(1, stats.regions());
        assertEquals(300L, stats.lastUpdatedAt());
    }

    @Test
    void missingDimensionStatsReturnEmptyWithoutBlockingLaterData() {
        RegionStore store = new RegionStore(tempDir.resolve("missing-dimension-data"), 8);
        int initialLocks = store.dimensionLockCountForTest();
        int initialStats = store.statsCacheCountForTest();
        for (int i = 0; i < 5; i++) {
            assertEquals(RegionStore.DimStats.EMPTY, store.statsFor("w", "d:missing-" + i));
        }
        assertEquals(initialLocks, store.dimensionLockCountForTest(),
                "missing dimensions must not leave lock registry entries");
        assertEquals(initialStats, store.statsCacheCountForTest(),
                "missing dimensions must not leave stats cache entries");

        store.applyUpdates("w", "d:missing", List.of(new RegionStore.ChunkUpdate(0, 0, solidPixels(0xff00ff00))), 5L);
        RegionStore.DimStats stats = store.statsFor("w", "d:missing");
        assertEquals(1, stats.chunks());
        assertEquals(1, stats.regions());
        assertEquals(5L, stats.lastUpdatedAt());
    }

    @Test
    void missingRegionHasNoChunksAndNoRegionCopy() {
        RegionStore store = new RegionStore(tempDir, 8);
        assertTrue(store.listPresentChunks("w", "d:dim", 5, 5).isEmpty());
        assertNull(store.readRegionCopy("w", "d:dim", 5, 5));
        assertFalse(store.regionFileExists("w", "d:dim", 5, 5));
        assertEquals(RegionStore.DimStats.EMPTY, store.statsFor("w", "d:dim"));
    }

    @Test
    void negativeCoordinatesAcrossRegionBoundaries() {
        RegionStore store = new RegionStore(tempDir, 8);
        store.applyUpdates("w", "d:dim", List.of(
                new RegionStore.ChunkUpdate(-1, -1, solidPixels(0xffaa0000)),
                new RegionStore.ChunkUpdate(-16, -16, solidPixels(0xff00aa00)),
                new RegionStore.ChunkUpdate(-17, 0, solidPixels(0xff0000aa))), 10L);

        // Chunks -1 and -16 both belong to region (-1,-1); chunk -17 starts region (-2,0).
        assertEquals(Set.of(
                new RegionStore.RegionKey(-1, -1),
                new RegionStore.RegionKey(-2, 0)),
                Set.copyOf(regionsWithChunks(store)));
        RegionStore.DimStats bounds = store.statsFor("w", "d:dim");
        assertEquals(3, bounds.chunks());
        assertEquals(2, bounds.regions());
        assertEquals(-17, bounds.minChunkX());
        assertEquals(-1, bounds.maxChunkX());
        assertEquals(-16, bounds.minChunkZ());
        assertEquals(0, bounds.maxChunkZ());
        // Centre of chunks [-17..-1] x [-16..0] is block range [-272,0) x [-256,0).
        assertEquals(-136L, bounds.centerBlockX());
        assertEquals(-120L, bounds.centerBlockZ());
        assertEquals(2, store.listPresentChunks("w", "d:dim", -1, -1).size());
        RegionStore.ChunkMeta meta = store.listPresentChunks("w", "d:dim", -2, 0).get(0);
        assertEquals(-17, meta.x());
        assertEquals(0, meta.z());
    }

    private static List<RegionStore.RegionKey> regionsWithChunks(RegionStore store) {
        return List.of(
                new RegionStore.RegionKey(-1, -1),
                new RegionStore.RegionKey(-2, 0),
                new RegionStore.RegionKey(0, 0)).stream()
                .filter(region -> !store.listPresentChunks("w", "d:dim", region.rx(), region.rz()).isEmpty())
                .toList();
    }

    @Test
    void rejectsInvalidInputBeforeWriting() {
        RegionStore store = new RegionStore(tempDir, 8);
        byte[] pixels = solidPixels(0xff000000);
        assertThrows(IllegalArgumentException.class, () -> store.applyUpdates("../evil", "d:dim",
                List.of(new RegionStore.ChunkUpdate(0, 0, pixels)), 1L));
        assertThrows(IllegalArgumentException.class, () -> store.applyUpdates("w", "bad dim",
                List.of(new RegionStore.ChunkUpdate(0, 0, pixels)), 1L));
        assertThrows(IllegalArgumentException.class, () -> store.applyUpdates("w", "d:dim",
                List.of(new RegionStore.ChunkUpdate(Protocol.MAX_CHUNK_COORD + 1, 0, pixels)), 1L));
        assertThrows(IllegalArgumentException.class, () -> store.applyUpdates("w", "d:dim",
                List.of(new RegionStore.ChunkUpdate(0, 0, new byte[3])), 1L));
        assertThrows(IllegalArgumentException.class, () -> store.applyUpdates("w", "d:dim", List.of(), 1L));
        assertTrue(store.listDimensions("w").isEmpty());
        assertFalse(Files.exists(tempDir.resolve("worlds")));
        assertThrows(IllegalArgumentException.class, () -> store.listPresentChunks("w", "d:dim", Protocol.MAX_REGION_COORD + 1, 0));
    }

    @Test
    void batchIsGroupedAndStoredAtomicallyPerRegion() {
        RegionStore store = new RegionStore(tempDir, 1);
        byte[] red = solidPixels(0xffff0000);
        byte[] blue = solidPixels(0xff0000ff);
        Set<RegionStore.RegionKey> changed = store.applyUpdates("w", "d:dim", List.of(
                new RegionStore.ChunkUpdate(0, 0, red),
                new RegionStore.ChunkUpdate(15, 15, blue),
                new RegionStore.ChunkUpdate(16, 0, red)), 42L);
        assertEquals(Set.of(new RegionStore.RegionKey(0, 0), new RegionStore.RegionKey(1, 0)), changed);
        assertEquals(3, store.listPresentChunks("w", "d:dim", 0, 0).size() + store.listPresentChunks("w", "d:dim", 1, 0).size());
        // Cache has size 1, so reading both regions again forces disk reloads and still works.
        assertNotNull(store.readRegionCopy("w", "d:dim", 0, 0));
        assertNotNull(store.readRegionCopy("w", "d:dim", 1, 0));
        assertNotNull(store.readRegionCopy("w", "d:dim", 0, 0));
        assertTrue(store.listDimensions("w").contains("d:dim"));
    }

    @Test
    void chunkUpdateDefensivelyCopiesPixels() {
        byte[] original = solidPixels(0xff010203);
        RegionStore.ChunkUpdate update = new RegionStore.ChunkUpdate(0, 0, original);
        original[0] = 0x7f;
        assertArrayEquals(solidPixels(0xff010203), update.pixels());
        byte[] returned = update.pixels();
        returned[0] = 0x11;
        assertArrayEquals(solidPixels(0xff010203), update.pixels());
        assertTrue(Arrays.equals(solidPixels(0xff010203), update.pixels()));
    }

    private Path regionPath(Path dataDir, String world, String dimension, int rx, int rz) {
        String worldDir = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(world.getBytes(StandardCharsets.UTF_8));
        String dimDir = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(dimension.getBytes(StandardCharsets.UTF_8));
        return dataDir.resolve("worlds").resolve(worldDir).resolve(dimDir).resolve("r." + rx + "." + rz + ".mpmap");
    }

    @Test
    void corruptRegionFilesAreRejected() throws IOException {
        Path data = tempDir.resolve("corrupt-data");
        RegionStore writer = new RegionStore(data, 4);
        writer.applyUpdates("w", "d:dim", List.of(new RegionStore.ChunkUpdate(0, 0, solidPixels(0xff112233))), 1L);
        Path regionFile = regionPath(data, "w", "d:dim", 0, 0);
        assertTrue(Files.isRegularFile(regionFile));

        // Wrong size.
        Files.write(regionFile, new byte[100]);
        RegionStore wrongSize = new RegionStore(data, 4);
        UncheckedIOException sizeError = assertThrows(UncheckedIOException.class,
                () -> wrongSize.listPresentChunks("w", "d:dim", 0, 0));
        assertTrue(sizeError.getCause().getMessage().contains("unexpected size"));
        assertThrows(UncheckedIOException.class, () -> wrongSize.readRegionCopy("w", "d:dim", 0, 0));

        // Correct size, wrong magic.
        byte[] wrongMagic = new byte[RegionStore.REGION_FILE_BYTES];
        wrongMagic[0] = 'X';
        Files.write(regionFile, wrongMagic);
        RegionStore badMagic = new RegionStore(data, 4);
        UncheckedIOException magicError = assertThrows(UncheckedIOException.class,
                () -> badMagic.listPresentChunks("w", "d:dim", 0, 0));
        assertTrue(magicError.getCause().getMessage().contains("unsupported format"));
        assertThrows(UncheckedIOException.class, () -> badMagic.statsFor("w", "d:dim"));

        // Writing over a corrupt region reports a partial-write exception with no committed regions.
        RegionStore.PartialWriteException writeError = assertThrows(RegionStore.PartialWriteException.class,
                () -> badMagic.applyUpdates("w", "d:dim",
                        List.of(new RegionStore.ChunkUpdate(1, 1, solidPixels(0xff000000))), 9L));
        assertTrue(writeError.writtenRegions().isEmpty());
    }

    @Test
    void validChunkFollowedByInvalidChunkWritesNothing() {
        Path data = tempDir.resolve("invalid-data");
        RegionStore store = new RegionStore(data, 4);
        byte[] valid = solidPixels(0xff00ff00);
        assertThrows(IllegalArgumentException.class, () -> store.applyUpdates("w", "d:dim", List.of(
                new RegionStore.ChunkUpdate(0, 0, valid),
                new RegionStore.ChunkUpdate(1, 0, new byte[Protocol.CHUNK_PIXEL_BYTES - 1])), 1L));
        assertThrows(IllegalArgumentException.class, () -> store.applyUpdates("w", "d:dim", List.of(
                new RegionStore.ChunkUpdate(0, 0, valid),
                new RegionStore.ChunkUpdate(Protocol.MAX_CHUNK_COORD + 1, 0, valid)), 1L));
        assertTrue(store.listPresentChunks("w", "d:dim", 0, 0).isEmpty());
        assertTrue(store.listDimensions("w").isEmpty());
        assertEquals(RegionStore.DimStats.EMPTY, store.statsFor("w", "d:dim"));
        assertFalse(Files.exists(data.resolve("worlds")));
    }

    @Test
    void concurrentUpdatesToDifferentChunksInOneRegionAreNotLost() throws Exception {
        RegionStore store = new RegionStore(tempDir.resolve("concurrent"), 8);
        int threadCount = 8;
        int chunksPerThread = 2;
        ExecutorService executor = Executors.newFixedThreadPool(threadCount);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<?>> futures = new ArrayList<>();
        Map<Long, String> expectedHashes = new HashMap<>();
        try {
            for (int thread = 0; thread < threadCount; thread++) {
                int baseIndex = thread * chunksPerThread;
                for (int offset = 0; offset < chunksPerThread; offset++) {
                    int index = baseIndex + offset;
                    int cx = index % 16;
                    int cz = index / 16;
                    byte[] pixels = solidPixels(0xff000000 | (index * 17 << 16) | (index * 31 << 8) | index);
                    expectedHashes.put(((long) cx << 32) | (cz & 0xffffffffL), Hashing.chunkHashHex(pixels));
                }
                final int threadIndex = thread;
                futures.add(executor.submit(() -> {
                    start.await();
                    for (int offset = 0; offset < chunksPerThread; offset++) {
                        int index = threadIndex * chunksPerThread + offset;
                        int cx = index % 16;
                        int cz = index / 16;
                        byte[] pixels = solidPixels(0xff000000 | (index * 17 << 16) | (index * 31 << 8) | index);
                        store.applyUpdates("w", "d:dim", List.of(new RegionStore.ChunkUpdate(cx, cz, pixels)), 100L + index);
                    }
                    return null;
                }));
            }
            start.countDown();
            for (Future<?> future : futures) {
                future.get(15, TimeUnit.SECONDS);
            }
        } finally {
            executor.shutdownNow();
        }
        List<RegionStore.ChunkMeta> stored = store.listPresentChunks("w", "d:dim", 0, 0);
        assertEquals(threadCount * chunksPerThread, stored.size());
        for (RegionStore.ChunkMeta meta : stored) {
            long key = ((long) meta.x() << 32) | (meta.z() & 0xffffffffL);
            assertEquals(expectedHashes.get(key), meta.hash(), "chunk " + meta.x() + "," + meta.z());
        }
        assertEquals(threadCount * chunksPerThread, store.statsFor("w", "d:dim").chunks());
    }

    @Test
    void failedLaterRegionKeepsConsistentStatsAndRetryRepairs() throws IOException {
        Path data = tempDir.resolve("partial-data");
        RegionStore store = new RegionStore(data, 8);
        byte[] red = solidPixels(0xffff0000);
        byte[] blue = solidPixels(0xff0000ff);
        store.applyUpdates("w", "d:dim", List.of(
                new RegionStore.ChunkUpdate(0, 0, red),
                new RegionStore.ChunkUpdate(16, 0, red)), 10L);
        RegionStore.DimStats before = store.statsFor("w", "d:dim");
        assertEquals(2, before.chunks());
        assertEquals(2, before.regions());

        // Make region (1,0) unwritable by replacing its file with a non-empty directory.
        Path blockedRegion = regionPath(data, "w", "d:dim", 1, 0);
        Files.delete(blockedRegion);
        Files.createDirectory(blockedRegion);
        Files.writeString(blockedRegion.resolve("blocker"), "x");

        List<RegionStore.ChunkUpdate> retryBatch = List.of(
                new RegionStore.ChunkUpdate(0, 0, blue),
                new RegionStore.ChunkUpdate(16, 0, blue));
        RegionStore.PartialWriteException failure = assertThrows(RegionStore.PartialWriteException.class,
                () -> store.applyUpdates("w", "d:dim", retryBatch, 20L));
        assertEquals(Set.of(new RegionStore.RegionKey(0, 0)), failure.writtenRegions());

        // Region (0,0) was committed; stats are rescanned from disk and do not count the blocked region.
        List<RegionStore.ChunkMeta> updatedRegion = store.listPresentChunks("w", "d:dim", 0, 0);
        assertEquals(1, updatedRegion.size());
        assertEquals(Hashing.chunkHashHex(blue), updatedRegion.get(0).hash());
        RegionStore.DimStats afterFailure = store.statsFor("w", "d:dim");
        assertEquals(1, afterFailure.chunks());
        assertEquals(1, afterFailure.regions());
        assertEquals(20L, afterFailure.lastUpdatedAt());

        // Repair the blocked region and retry the batch: stats and data are now complete.
        Files.delete(blockedRegion.resolve("blocker"));
        Files.delete(blockedRegion);
        Set<RegionStore.RegionKey> changed = store.applyUpdates("w", "d:dim", retryBatch, 30L);
        assertEquals(Set.of(new RegionStore.RegionKey(0, 0), new RegionStore.RegionKey(1, 0)), changed);
        RegionStore.DimStats repaired = store.statsFor("w", "d:dim");
        assertEquals(2, repaired.chunks());
        assertEquals(2, repaired.regions());
        assertEquals(30L, repaired.lastUpdatedAt());
        assertEquals(Hashing.chunkHashHex(blue), store.listPresentChunks("w", "d:dim", 1, 0).get(0).hash());
    }
}
