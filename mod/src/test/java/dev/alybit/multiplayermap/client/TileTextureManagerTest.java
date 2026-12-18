package dev.alybit.multiplayermap.client;

import net.minecraft.resources.Identifier;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TileTextureManagerTest {
    @TempDir
    Path tempDir;

    private static byte[] validPng;

    @BeforeAll
    static void createTilePng() throws Exception {
        BufferedImage image = new BufferedImage(256, 256, BufferedImage.TYPE_INT_ARGB);
        image.setRGB(0, 0, 0xff336699);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(image, "png", out);
        validPng = out.toByteArray();
    }

    /** Runs work only when the test says so, keeping requests observably in flight. */
    private static final class ManualExecutor implements Executor {
        private final Deque<Runnable> tasks = new ArrayDeque<>();

        @Override
        public void execute(Runnable command) {
            tasks.add(command);
        }

        int pending() {
            return tasks.size();
        }

        void runNext() {
            tasks.removeFirst().run();
        }

        Runnable takeNext() {
            return tasks.removeFirst();
        }

        void runAll() {
            while (!tasks.isEmpty()) {
                tasks.removeFirst().run();
            }
        }
    }

    private static final class FakeFactory implements TileTextureManager.TileFactory {
        private int created;
        private final List<Identifier> released = new ArrayList<>();

        @Override
        public Identifier create(byte[] png) {
            created++;
            return Identifier.fromNamespaceAndPath("multiplayermap", "test/" + created);
        }

        @Override
        public void release(Identifier identifier) {
            released.add(identifier);
        }
    }

    private MapClient testClient() {
        MapConfig config = new MapConfig();
        config.password = "test-pass!";
        // The injected fetcher is the only transport; no request reaches the configured URL.
        return new MapClient(config, tempDir.resolve("multiplayermap.json"));
    }

    @Test
    void tileAdmissionIsBoundedAndDefersWhileEverySlotIsInFlight() {
        MapClient client = testClient();
        ManualExecutor work = new ManualExecutor();
        FakeFactory factory = new FakeFactory();
        AtomicLong clock = new AtomicLong(1_000_000L);
        TileTextureManager tiles = new TileTextureManager(client, work, Runnable::run, clock::get,
                (key, etag) -> new MapApiClient.TileResult(200, validPng, "\"etag\""), factory);

        for (int i = 0; i < 400; i++) {
            tiles.textureFor(new TileTextureManager.TileKey("w", "d:dim", i, 0), 1_000_000L + i);
            assertEquals(Math.min(i + 1, 320), tiles.cachedEntryCount(), "cache must never exceed 320 entries");
        }
        // All 320 admitted entries are still fetching; later keys are deferred, not enqueued.
        assertEquals(320, work.pending(), "excess lookups must not queue work for entries that cannot be retained");

        // Re-requesting a retained key refreshes it in place rather than evicting extra entries.
        tiles.textureFor(new TileTextureManager.TileKey("w", "d:dim", 319, 0), 1_005_000L);
        assertEquals(320, tiles.cachedEntryCount());
        assertEquals(320, work.pending());
    }

    @Test
    void currentFrameTilesAreNotEvictedButOlderOnesCanMakeRoom() {
        MapClient client = testClient();
        ManualExecutor work = new ManualExecutor();
        FakeFactory factory = new FakeFactory();
        AtomicLong clock = new AtomicLong(1_000_000L);
        TileTextureManager tiles = new TileTextureManager(client, work, Runnable::run, clock::get,
                (key, etag) -> new MapApiClient.TileResult(200, validPng, "\"etag\""), factory);

        for (int i = 0; i < 320; i++) {
            tiles.textureFor(new TileTextureManager.TileKey("w", "d:dim", i, 0), 1_000_000L);
        }
        work.runAll();
        assertEquals(320, tiles.cachedEntryCount());

        // Touch every retained tile in this frame, then request one more: no victim from this frame.
        for (int i = 0; i < 320; i++) {
            tiles.textureFor(new TileTextureManager.TileKey("w", "d:dim", i, 0), 1_000_001L);
        }
        assertEquals(0, work.pending(), "touching tiles within the revalidation window must not refetch them");
        TileTextureManager.TileKey extra = new TileTextureManager.TileKey("w", "d:dim", 320, 0);
        assertNull(tiles.textureFor(extra, 1_000_001L));
        assertEquals(320, tiles.cachedEntryCount());
        assertTrue(factory.released.isEmpty(), "same-frame lookup must not evict a visible texture");
        assertEquals(0, work.pending(), "same-frame lookup must not queue a fetch for a deferred key");

        // On the next frame the older tiles are protected no longer, so one can be evicted.
        assertNull(tiles.textureFor(extra, 1_000_002L));
        assertEquals(320, tiles.cachedEntryCount());
        assertEquals(1, factory.released.size());
        assertEquals(1, work.pending());
    }

    @Test
    void staleCompletionForAnEvictedEntryDoesNotCommitATexture() {
        MapClient client = testClient();
        ManualExecutor work = new ManualExecutor();
        FakeFactory factory = new FakeFactory();
        AtomicLong clock = new AtomicLong(1_000_000L);
        TileTextureManager tiles = new TileTextureManager(client, work, Runnable::run, clock::get,
                (key, etag) -> new MapApiClient.TileResult(200, validPng, "\"etag\""), factory);

        tiles.textureFor(new TileTextureManager.TileKey("w", "d:dim", 0, 0), 1_000_000L);
        assertEquals(1, work.pending());
        tiles.clear(); // evicts the entry while its request is still in flight

        work.runAll();
        assertEquals(0, factory.created, "a completion for a removed entry must not be committed");
        assertTrue(factory.released.isEmpty());
    }

    @Test
    void refreshTriggersRevalidationAnd304PreservesTheTexture() {
        MapClient client = testClient();
        ManualExecutor work = new ManualExecutor();
        FakeFactory factory = new FakeFactory();
        AtomicLong clock = new AtomicLong(1_000_000L);
        AtomicInteger calls = new AtomicInteger();
        List<String> sentEtags = new ArrayList<>();
        TileTextureManager tiles = new TileTextureManager(client, work, Runnable::run, clock::get,
                (key, etag) -> {
                    sentEtags.add(etag);
                    if (calls.getAndIncrement() == 0) {
                        return new MapApiClient.TileResult(200, validPng, "\"etag-1\"");
                    }
                    return new MapApiClient.TileResult(304, null, "\"etag-2\"");
                }, factory);

        TileTextureManager.TileKey key = new TileTextureManager.TileKey("w", "d:dim", 2, 3);
        assertEquals(null, tiles.textureFor(key, 1_000_000L));
        work.runAll();
        Identifier original = tiles.textureFor(key, 1_000_000L);
        assertNotNull(original);
        assertEquals(1, factory.created);
        assertEquals(1, calls.get());

        // Refresh resets the revalidation deadline and sends the stored ETag.
        tiles.markAllForRefresh();
        assertSame(original, tiles.textureFor(key, 1_000_100L));
        assertEquals(1, work.pending());
        clock.set(1_000_500L); // the 304 completes at this time and refreshes lastVerified
        work.runAll();
        assertEquals(2, calls.get());
        assertEquals(Arrays.asList(null, "\"etag-1\""), sentEtags);

        // A 304 keeps the existing texture and suppresses another revalidation for 15 seconds.
        assertSame(original, tiles.textureFor(key, 1_010_000L));
        assertEquals(0, work.pending(), "no revalidation before the 15-second deadline");
        assertEquals(2, calls.get());
        // At the deadline exactly one request is queued and sends the ETag from the 304 response.
        assertSame(original, tiles.textureFor(key, 1_015_500L));
        assertEquals(1, work.pending());
        work.runAll();
        assertEquals(3, calls.get());
        assertEquals("\"etag-2\"", sentEtags.get(2));
        assertSame(original, tiles.textureFor(key, 1_015_500L));
        assertEquals(1, factory.created);
        assertTrue(factory.released.isEmpty());
    }

    @Test
    void productionTextureIdentifiersAreUniqueAcrossTileAndOverviewCaches() {
        Identifier first = TileTextureManager.nextTextureId();
        Identifier second = TileTextureManager.nextTextureId();
        assertNotEquals(first, second, "tile and overview factories must never allocate the same slot");
        assertEquals("multiplayermap", first.getNamespace());
        assertTrue(first.getPath().startsWith("tile/"));
    }

    @Test
    void invalidatedTileStaysVisibleUntilReplacementLoads() {
        MapClient client = testClient();
        ManualExecutor work = new ManualExecutor();
        FakeFactory factory = new FakeFactory();
        AtomicLong clock = new AtomicLong(1_000_000L);
        AtomicInteger calls = new AtomicInteger();
        List<String> sentEtags = new ArrayList<>();
        TileTextureManager tiles = new TileTextureManager(client, work, Runnable::run, clock::get,
                (key, etag) -> {
                    sentEtags.add(etag);
                    int call = calls.getAndIncrement();
                    return new MapApiClient.TileResult(200, validPng, "\"etag-" + (call + 1) + "\"");
                }, factory);

        TileTextureManager.TileKey key = new TileTextureManager.TileKey("w", "d:dim", 2, 3);
        assertNull(tiles.textureFor(key, 1_000_000L));
        work.runAll();
        Identifier original = tiles.textureFor(key, 1_000_000L);
        assertNotNull(original);
        assertEquals(1, factory.created);

        // A region upload acknowledgment marks the tile stale; the old texture remains visible
        // while the new copy is fetched instead of blanking the minimap.
        tiles.invalidateRegions("w", "d:dim", List.of(new int[]{2, 3}));
        assertSame(original, tiles.textureFor(key, 1_000_010L));
        assertEquals(1, work.pending());
        assertEquals(0, factory.released.size(), "old texture is kept until the replacement arrives");

        work.runAll();
        Identifier replacement = tiles.textureFor(key, 1_000_020L);
        assertNotNull(replacement);
        assertNotSame(original, replacement);
        assertEquals(2, factory.created);
        assertEquals(1, factory.released.size());
        assertEquals(original, factory.released.get(0));
        assertEquals(2, calls.get());
        assertEquals(Arrays.asList(null, "\"etag-1\""), sentEtags);
    }

    @Test
    void invalidatingWhileTileFetchIsInFlightRefreshesOnceMore() {
        MapClient client = testClient();
        ManualExecutor work = new ManualExecutor();
        FakeFactory factory = new FakeFactory();
        AtomicLong clock = new AtomicLong(1_000_000L);
        AtomicInteger calls = new AtomicInteger();
        List<String> sentEtags = new ArrayList<>();
        TileTextureManager tiles = new TileTextureManager(client, work, Runnable::run, clock::get,
                (key, etag) -> {
                    sentEtags.add(etag);
                    int call = calls.getAndIncrement();
                    return new MapApiClient.TileResult(200, validPng, "\"etag-" + (call + 1) + "\"");
                }, factory);

        TileTextureManager.TileKey key = new TileTextureManager.TileKey("w", "d:dim", 4, 5);
        assertNull(tiles.textureFor(key, 1_000_000L));
        assertTrue(work.pending() == 1);
        tiles.invalidateRegions("w", "d:dim", List.of(new int[]{4, 5}));

        work.runAll();
        Identifier first = tiles.textureFor(key, 1_000_010L);
        assertNotNull(first);
        assertEquals(1, factory.created);
        assertEquals(1, work.pending(), "the in-flight result may predate the upload, so fetch once more");
        assertSame(first, tiles.textureFor(key, 1_000_010L));

        work.runAll();
        Identifier refreshed = tiles.textureFor(key, 1_000_020L);
        assertEquals(0, work.pending(), "the follow-up refresh must not queue a third fetch");
        assertNotSame(first, refreshed);
        assertEquals(2, calls.get());
        assertEquals(2, factory.created);
        assertEquals(1, factory.released.size());
        assertEquals(Arrays.asList(null, "\"etag-1\""), sentEtags);
    }

    @Test
    void invalidatingUnknownRegionDoesNotCreateCacheEntries() {
        MapClient client = testClient();
        ManualExecutor work = new ManualExecutor();
        FakeFactory factory = new FakeFactory();
        TileTextureManager tiles = new TileTextureManager(client, work, Runnable::run, () -> 1_000_000L,
                (key, etag) -> new MapApiClient.TileResult(200, validPng, "\"etag\""), factory);

        tiles.invalidateRegions("w", "d:dim", List.of(new int[]{9, 9}));
        assertEquals(0, tiles.cachedEntryCount());
        assertEquals(0, work.pending());
    }

    @Test
    void malformedReplacementKeepsTheKnownGoodTexture() {
        MapClient client = testClient();
        ManualExecutor work = new ManualExecutor();
        FakeFactory factory = new FakeFactory();
        AtomicLong clock = new AtomicLong(1_000_000L);
        AtomicInteger calls = new AtomicInteger();
        byte[] truncated = Arrays.copyOf(validPng, validPng.length / 2);
        TileTextureManager tiles = new TileTextureManager(client, work, Runnable::run, clock::get,
                (key, etag) -> new MapApiClient.TileResult(200,
                        calls.getAndIncrement() == 0 ? validPng : truncated, "\"etag\""), factory);

        TileTextureManager.TileKey key = new TileTextureManager.TileKey("w", "d:dim", 4, 5);
        tiles.textureFor(key, 1_000_000L);
        work.runAll();
        Identifier original = tiles.textureFor(key, 1_000_000L);
        assertNotNull(original);

        tiles.markAllForRefresh();
        assertSame(original, tiles.textureFor(key, 1_000_100L));
        work.runAll();

        assertSame(original, tiles.textureFor(key, 1_000_200L), "malformed bytes must not replace the old texture");
        assertTrue(tiles.isStale(key), "a rejected replacement leaves the old texture marked stale");
        assertEquals(1, factory.created);
        assertTrue(factory.released.isEmpty());
        assertTrue(client.lastError().contains("tile"), client.lastError());
    }

    @Test
    void cachedTileLoadsFromDiskWithoutServerAndStaysVisibleWhenRevalidationFails() {
        MapClient client = testClient();
        MapDiskCache cache = new MapDiskCache(tempDir.resolve("cache"));
        AtomicLong clock = new AtomicLong(1_000_000L);
        TileTextureManager.TileKey key = new TileTextureManager.TileKey("w", "d:dim", 1, 2);

        ManualExecutor work = new ManualExecutor();
        FakeFactory factory = new FakeFactory();
        TileTextureManager online = new TileTextureManager(client, work, Runnable::run, clock::get,
                (tileKey, etag) -> new MapApiClient.TileResult(200, validPng, "\"etag-1\""),
                factory, cache);
        assertNull(online.textureFor(key, 1_000_000L));
        work.runAll();
        assertNotNull(online.textureFor(key, 1_000_000L));
        assertEquals(1, factory.created);

        ManualExecutor offlineWork = new ManualExecutor();
        FakeFactory offlineFactory = new FakeFactory();
        List<String> sentEtags = new ArrayList<>();
        AtomicInteger offlineCalls = new AtomicInteger();
        TileTextureManager offline = new TileTextureManager(client, offlineWork, Runnable::run, clock::get,
                (tileKey, etag) -> {
                    sentEtags.add(etag);
                    offlineCalls.incrementAndGet();
                    throw new MapApiClient.ApiException("Can't reach map server: offline", 0);
                }, offlineFactory, cache);

        assertNull(offline.textureFor(key, 1_000_010L), "first use schedules the disk read");
        offlineWork.runAll();
        assertTrue(offline.isStale(key), "disk-cached tiles are marked stale until the server verifies them");
        Identifier cached = offline.textureFor(key, 1_000_010L);
        assertNotNull(cached, "cached terrain must display without contacting the server");
        assertEquals(1, offlineFactory.created);
        assertEquals(1, offlineWork.pending(), "the cached tile is revalidated in the background");
        offlineWork.runAll();

        assertEquals(1, offlineCalls.get());
        assertEquals(List.of("\"etag-1\""), sentEtags);
        assertSame(cached, offline.textureFor(key, 1_000_020L), "failed revalidation keeps cached terrain");
        assertTrue(offline.isStale(key), "failed revalidation must keep the cached-stale warning active");
        assertTrue(offlineFactory.released.isEmpty());
        assertTrue(client.lastError().contains("reach map server"), client.lastError());
        assertNotNull(cache.loadTile(client.cacheScope(), key));
    }

    @Test
    void cachedTileRevalidatesWithStoredEtagAnd304KeepsTexture() {
        MapClient client = testClient();
        MapDiskCache cache = new MapDiskCache(tempDir.resolve("cache"));
        TileTextureManager.TileKey key = new TileTextureManager.TileKey("w", "d:dim", 3, 4);
        String scope = client.cacheScope();
        cache.storeTile(scope, key, validPng, "\"disk-etag\"");

        ManualExecutor work = new ManualExecutor();
        FakeFactory factory = new FakeFactory();
        AtomicLong clock = new AtomicLong(1_000_000L);
        AtomicInteger calls = new AtomicInteger();
        List<String> sentEtags = new ArrayList<>();
        TileTextureManager tiles = new TileTextureManager(client, work, Runnable::run, clock::get,
                (tileKey, etag) -> {
                    sentEtags.add(etag);
                    calls.incrementAndGet();
                    return new MapApiClient.TileResult(304, null, "\"disk-etag\"");
                }, factory, cache);

        assertNull(tiles.textureFor(key, 1_000_000L));
        work.runAll();
        assertTrue(tiles.isStale(key));
        Identifier cached = tiles.textureFor(key, 1_000_000L);
        assertNotNull(cached);
        assertEquals(1, factory.created);
        assertEquals(1, work.pending());
        work.runAll();

        assertEquals(1, calls.get());
        assertEquals(List.of("\"disk-etag\""), sentEtags);
        assertFalse(tiles.isStale(key), "a 304 response verifies the cached tile");
        assertSame(cached, tiles.textureFor(key, 1_000_000L));
        assertEquals(0, work.pending(), "304 refreshes the revalidation deadline");
        assertTrue(factory.released.isEmpty());
        assertEquals(1, factory.created);
    }

    @Test
    void corruptCachedTileIsRemovedAndRefetched() throws IOException {
        MapClient client = testClient();
        Path cacheRoot = tempDir.resolve("cache");
        MapDiskCache cache = new MapDiskCache(cacheRoot);
        TileTextureManager.TileKey key = new TileTextureManager.TileKey("w", "d:dim", 0, 0);
        String scope = client.cacheScope();
        cache.storeTile(scope, key, validPng, "\"old\"");
        Path cachedFile;
        try (Stream<Path> walk = Files.walk(cacheRoot)) {
            cachedFile = walk.filter(Files::isRegularFile).findFirst().orElseThrow();
        }
        Files.write(cachedFile, new byte[]{1, 2, 3});

        ManualExecutor work = new ManualExecutor();
        FakeFactory factory = new FakeFactory();
        AtomicInteger calls = new AtomicInteger();
        TileTextureManager tiles = new TileTextureManager(client, work, Runnable::run, () -> 1_000_000L,
                (tileKey, etag) -> {
                    calls.incrementAndGet();
                    return new MapApiClient.TileResult(200, validPng, "\"fresh\"");
                }, factory, cache);

        assertNull(tiles.textureFor(key, 1_000_000L));
        work.runAll();
        assertNotNull(tiles.textureFor(key, 1_000_000L));
        assertEquals(1, calls.get(), "invalid cache entry must be replaced from the server");
        assertEquals(1, factory.created);
        assertEquals("\"fresh\"", cache.loadTile(scope, key).etag());
    }

    @Test
    void obsoleteResponseDoesNotOverwriteNewerCachedTileAfterConfigChange() {
        MapClient client = testClient();
        MapDiskCache cache = new MapDiskCache(tempDir.resolve("cache"));
        ManualExecutor work = new ManualExecutor();
        FakeFactory factory = new FakeFactory();
        AtomicInteger calls = new AtomicInteger();
        TileTextureManager tiles = new TileTextureManager(client, work, Runnable::run, () -> 1_000_000L,
                (tileKey, etag) -> new MapApiClient.TileResult(200, validPng,
                        "\"call-" + calls.incrementAndGet() + "\""), factory, cache);
        TileTextureManager.TileKey key = new TileTextureManager.TileKey("w", "d:dim", 0, 0);

        assertNull(tiles.textureFor(key, 1_000_000L));
        work.runNext(); // disk miss schedules the old HTTP request
        Runnable obsoleteRequest = work.takeNext();
        assertEquals(0, work.pending());

        MapConfig updated = client.config().copy();
        updated.minimapZoom = 2.0;
        client.updateConfig(updated); // same URL/credential, new generation
        tiles.clear(); // mirror MapClient.updateConfig clearing the attached manager's memory cache
        assertNull(tiles.textureFor(key, 1_000_000L));
        work.runAll(); // new generation disk load and HTTP fetch complete and write the cache

        obsoleteRequest.run(); // release the obsolete old-generation response afterwards
        MapDiskCache.CachedTile cached = cache.loadTile(client.cacheScope(), key);
        assertNotNull(cached);
        assertEquals("\"call-1\"", cached.etag(), "obsolete response must not overwrite the newer cache entry");
    }

    @Test
    void diskWriteFailureDoesNotPreventLiveTileDisplay() throws IOException {
        MapClient client = testClient();
        Path blocked = tempDir.resolve("blocked-cache");
        Files.writeString(blocked, "not a directory");
        MapDiskCache cache = new MapDiskCache(blocked);
        ManualExecutor work = new ManualExecutor();
        FakeFactory factory = new FakeFactory();
        TileTextureManager tiles = new TileTextureManager(client, work, Runnable::run, () -> 1_000_000L,
                (tileKey, etag) -> new MapApiClient.TileResult(200, validPng, "\"etag\""), factory, cache);

        TileTextureManager.TileKey key = new TileTextureManager.TileKey("w", "d:dim", 5, 6);
        assertNull(tiles.textureFor(key, 1_000_000L));
        work.runAll();
        assertNotNull(tiles.textureFor(key, 1_000_000L));
        assertEquals(1, factory.created);
    }
}
