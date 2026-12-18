package dev.alybit.multiplayermap.client;

import net.minecraft.resources.Identifier;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class OverviewTextureManagerTest {
    @TempDir
    Path tempDir;

    private static byte[] validPng;

    @BeforeAll
    static void createOverviewPng() throws Exception {
        BufferedImage image = new BufferedImage(32, 16, BufferedImage.TYPE_INT_ARGB);
        image.setRGB(0, 0, 0xff336699);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(image, "png", out);
        validPng = out.toByteArray();
    }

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
            return Identifier.fromNamespaceAndPath("multiplayermap", "overview-test/" + created);
        }

        @Override
        public void release(Identifier identifier) {
            released.add(identifier);
        }
    }

    private MapClient testClient() {
        MapConfig config = new MapConfig();
        config.password = "test-pass!";
        return new MapClient(config, tempDir.resolve("multiplayermap.json"));
    }

    private static MapApiClient.OverviewResult loaded(String etag, long maxX, long maxZ) {
        return new MapApiClient.OverviewResult(200, validPng, etag, 32, 16, 0, 0, maxX, maxZ);
    }

    private static MapApiClient.OverviewResult notModified(String etag) {
        return new MapApiClient.OverviewResult(304, null, etag, 32, 16, 0, 0, 512, 256);
    }

    @Test
    void loadsOverviewAndRevalidatesWithEtag() {
        MapClient client = testClient();
        ManualExecutor work = new ManualExecutor();
        FakeFactory factory = new FakeFactory();
        AtomicLong clock = new AtomicLong(1_000_000L);
        AtomicInteger calls = new AtomicInteger();
        List<String> sentEtags = new ArrayList<>();
        OverviewTextureManager overviews = new OverviewTextureManager(client, work, Runnable::run, clock::get,
                (key, etag) -> {
                    sentEtags.add(etag);
                    return calls.getAndIncrement() == 0 ? loaded("\"etag-1\"", 512, 256)
                            : notModified("\"etag-2\"");
                }, factory);

        assertNull(overviews.textureFor("w", "d:dim", 1_000_000L));
        assertEquals(1, work.pending());
        work.runAll();
        OverviewTextureManager.OverviewTexture first = overviews.textureFor("w", "d:dim", 1_000_000L);
        assertNotNull(first);
        assertEquals(1, factory.created);
        assertEquals(1, overviews.cachedEntryCount());
        assertEquals(512, first.maxX());
        assertEquals(256, first.maxZ());
        assertSame(first.textureId(), overviews.textureFor("w", "d:dim", 1_001_000L).textureId());
        assertEquals(0, work.pending(), "no revalidation before the 15-second deadline");

        clock.set(1_015_000L);
        OverviewTextureManager.OverviewTexture revalidating = overviews.textureFor("w", "d:dim", 1_015_000L);
        assertSame(first.textureId(), revalidating.textureId());
        assertEquals(1, work.pending());
        clock.set(1_015_500L);
        work.runAll();
        assertSame(first.textureId(), overviews.textureFor("w", "d:dim", 1_015_500L).textureId());
        assertEquals(2, calls.get());
        assertEquals(Arrays.asList(null, "\"etag-1\""), sentEtags);

        // The 304 advanced lastVerified, so nothing queues before the next 15-second deadline.
        assertSame(first.textureId(), overviews.textureFor("w", "d:dim", 1_030_499L).textureId());
        assertEquals(0, work.pending(), "no fetch before the next revalidation deadline");
        OverviewTextureManager.OverviewTexture third = overviews.textureFor("w", "d:dim", 1_030_500L);
        assertSame(first.textureId(), third.textureId());
        assertEquals(1, work.pending(), "exactly one fetch at the next revalidation deadline");
        clock.set(1_030_500L);
        work.runAll();
        assertEquals(3, calls.get());
        assertEquals(Arrays.asList(null, "\"etag-1\"", "\"etag-2\""), sentEtags);
        assertSame(first.textureId(), overviews.textureFor("w", "d:dim", 1_030_500L).textureId());
        assertEquals(1, factory.created, "304 revalidation must not create a texture");
        assertEquals(0, factory.released.size(), "304 revalidation must not release a texture");
    }

    @Test
    void invalidatedOverviewStaysVisibleUntilReplacementLoads() {
        MapClient client = testClient();
        ManualExecutor work = new ManualExecutor();
        FakeFactory factory = new FakeFactory();
        AtomicLong clock = new AtomicLong(1_000_000L);
        AtomicInteger calls = new AtomicInteger();
        OverviewTextureManager overviews = new OverviewTextureManager(client, work, Runnable::run, clock::get,
                (key, etag) -> {
                    int call = calls.getAndIncrement();
                    return call == 0 ? loaded("\"etag-1\"", 512, 256)
                            : new MapApiClient.OverviewResult(200, validPng, "\"etag-2\"", 32, 16,
                                    0, 0, 1024, 512);
                }, factory);

        assertNull(overviews.textureFor("w", "d:dim", 1_000_000L));
        work.runAll();
        OverviewTextureManager.OverviewTexture original = overviews.textureFor("w", "d:dim", 1_000_000L);
        assertNotNull(original);

        overviews.invalidate("w", "d:dim");
        OverviewTextureManager.OverviewTexture stale = overviews.textureFor("w", "d:dim", 1_000_010L);
        assertSame(original.textureId(), stale.textureId());
        assertEquals(512, stale.maxX(), "old bounds remain visible while refreshing");
        assertEquals(1, work.pending());
        assertEquals(0, factory.released.size(), "old texture is kept until the replacement arrives");

        clock.set(1_000_020L);
        work.runAll();
        OverviewTextureManager.OverviewTexture updated = overviews.textureFor("w", "d:dim", 1_000_020L);
        assertNotNull(updated);
        assertNotSame(original.textureId(), updated.textureId());
        assertEquals(1024, updated.maxX());
        assertEquals(512, updated.maxZ());
        assertEquals(2, factory.created);
        assertEquals(1, factory.released.size());
        assertEquals(original.textureId(), factory.released.get(0));
        assertEquals(0, work.pending());
    }

    @Test
    void invalidatingWhileFetchInFlightSchedulesOneFollowUp() {
        MapClient client = testClient();
        ManualExecutor work = new ManualExecutor();
        FakeFactory factory = new FakeFactory();
        AtomicLong clock = new AtomicLong(1_000_000L);
        AtomicInteger calls = new AtomicInteger();
        OverviewTextureManager overviews = new OverviewTextureManager(client, work, Runnable::run, clock::get,
                (key, etag) -> loaded("\"etag-" + (calls.incrementAndGet()) + "\"", 512, 256),
                factory);

        assertNull(overviews.textureFor("w", "d:dim", 1_000_000L));
        assertEquals(1, work.pending());
        overviews.invalidate("w", "d:dim");
        clock.set(1_000_010L);
        work.runAll();

        OverviewTextureManager.OverviewTexture first = overviews.textureFor("w", "d:dim", 1_000_010L);
        assertNotNull(first);
        assertEquals(1, factory.created);
        assertEquals(1, work.pending(), "invalidation during flight requests one follow-up refresh");
        assertSame(first.textureId(), overviews.textureFor("w", "d:dim", 1_000_010L).textureId());

        work.runAll();
        OverviewTextureManager.OverviewTexture refreshed = overviews.textureFor("w", "d:dim", 1_000_020L);
        assertNotSame(first.textureId(), refreshed.textureId());
        assertEquals(0, work.pending(), "the follow-up refresh must not queue a third fetch");
        assertEquals(2, calls.get());
        assertEquals(2, factory.created);
        assertEquals(1, factory.released.size());
    }

    @Test
    void missingOverviewIsQuietAndRetriesLater() {
        MapClient client = testClient();
        ManualExecutor work = new ManualExecutor();
        FakeFactory factory = new FakeFactory();
        AtomicLong clock = new AtomicLong(1_000_000L);
        OverviewTextureManager overviews = new OverviewTextureManager(client, work, Runnable::run, clock::get,
                (key, etag) -> {
                    throw new MapApiClient.ApiException("No map data for this world and dimension", 404);
                }, factory);

        assertNull(overviews.textureFor("w", "d:dim", 1_000_000L));
        work.runAll();
        assertNull(overviews.textureFor("w", "d:dim", 1_001_000L));
        assertEquals(0, work.pending());
        assertEquals("", client.lastError(), "a missing overview must not show an error banner");
        assertEquals(0, factory.created);

        overviews.textureFor("w", "d:dim", 1_015_001L);
        assertEquals(1, work.pending(), "missing overviews are retried after the quiet delay");
    }

    @Test
    void malformedReplacementKeepsKnownGoodOverview() {
        MapClient client = testClient();
        ManualExecutor work = new ManualExecutor();
        FakeFactory factory = new FakeFactory();
        AtomicLong clock = new AtomicLong(1_000_000L);
        AtomicInteger calls = new AtomicInteger();
        byte[] truncated = Arrays.copyOf(validPng, validPng.length / 2);
        OverviewTextureManager overviews = new OverviewTextureManager(client, work, Runnable::run, clock::get,
                (key, etag) -> calls.getAndIncrement() == 0 ? loaded("\"etag-1\"", 512, 256)
                        : new MapApiClient.OverviewResult(200, truncated, "\"etag-2\"", 32, 16,
                                0, 0, 1024, 512), factory);

        assertNull(overviews.textureFor("w", "d:dim", 1_000_000L));
        work.runAll();
        OverviewTextureManager.OverviewTexture original = overviews.textureFor("w", "d:dim", 1_000_000L);
        assertNotNull(original);

        overviews.invalidate("w", "d:dim");
        assertSame(original.textureId(), overviews.textureFor("w", "d:dim", 1_000_010L).textureId());
        clock.set(1_000_020L);
        work.runAll();
        assertSame(original.textureId(), overviews.textureFor("w", "d:dim", 1_000_020L).textureId(),
                "malformed replacement bytes must not replace the cached overview");
        assertEquals(1, factory.created);
        assertTrue(factory.released.isEmpty());
        assertTrue(client.lastError().contains("overview image"), client.lastError());
    }

    @Test
    void cachedOverviewLoadsFromDiskWithoutServerAndSurvivesFailedRevalidation() {
        MapClient client = testClient();
        MapDiskCache cache = new MapDiskCache(tempDir.resolve("cache"));
        OverviewTextureManager.OverviewKey key = new OverviewTextureManager.OverviewKey("w", "d:dim");
        String scope = client.cacheScope();
        cache.storeOverview(scope, key, validPng, "\"ov-etag\"", 32, 16, 0, 0, 512, 256);

        ManualExecutor work = new ManualExecutor();
        FakeFactory factory = new FakeFactory();
        AtomicLong clock = new AtomicLong(1_000_000L);
        AtomicInteger calls = new AtomicInteger();
        List<String> sentEtags = new ArrayList<>();
        OverviewTextureManager overviews = new OverviewTextureManager(client, work, Runnable::run, clock::get,
                (overviewKey, etag) -> {
                    sentEtags.add(etag);
                    calls.incrementAndGet();
                    throw new MapApiClient.ApiException("Can't reach map server: offline", 0);
                }, factory, cache);

        assertNull(overviews.textureFor("w", "d:dim", 1_000_000L));
        work.runAll();
        assertTrue(overviews.isStale("w", "d:dim"));
        OverviewTextureManager.OverviewTexture cached = overviews.textureFor("w", "d:dim", 1_000_000L);
        assertNotNull(cached, "cached overview must display without contacting the server");
        assertEquals(512, cached.maxX());
        assertEquals(256, cached.maxZ());
        assertEquals(1, factory.created);
        assertEquals(1, work.pending(), "the cached overview is revalidated in the background");
        work.runAll();

        assertEquals(1, calls.get());
        assertEquals(List.of("\"ov-etag\""), sentEtags);
        OverviewTextureManager.OverviewTexture still = overviews.textureFor("w", "d:dim", 1_001_000L);
        assertSame(cached.textureId(), still.textureId());
        assertTrue(overviews.isStale("w", "d:dim"), "failed revalidation keeps the cached overview marked stale");
        assertEquals(512, still.maxX());
        assertTrue(factory.released.isEmpty());
        assertTrue(client.lastError().contains("reach map server"), client.lastError());
    }

    @Test
    void fetchedOverviewIsPersistedToDiskCache() {
        MapClient client = testClient();
        MapDiskCache cache = new MapDiskCache(tempDir.resolve("cache"));
        ManualExecutor work = new ManualExecutor();
        FakeFactory factory = new FakeFactory();
        OverviewTextureManager overviews = new OverviewTextureManager(client, work, Runnable::run,
                () -> 1_000_000L, (key, etag) -> loaded("\"etag-1\"", 512, 256), factory, cache);

        assertNull(overviews.textureFor("w", "d:dim", 1_000_000L));
        work.runAll();
        assertNotNull(overviews.textureFor("w", "d:dim", 1_000_000L));
        assertFalse(overviews.isStale("w", "d:dim"));
        MapDiskCache.CachedOverview cached = cache.loadOverview(
                client.cacheScope(),
                new OverviewTextureManager.OverviewKey("w", "d:dim"));
        assertNotNull(cached);
        assertArrayEquals(validPng, cached.png());
        assertEquals("\"etag-1\"", cached.etag());
        assertEquals(32, cached.width());
        assertEquals(16, cached.height());
        assertEquals(512, cached.maxX());
        assertEquals(256, cached.maxZ());
    }

    @Test
    void invalidCachedOverviewIsDiscardedAndRefetched() {
        MapClient client = testClient();
        MapDiskCache cache = new MapDiskCache(tempDir.resolve("cache"));
        OverviewTextureManager.OverviewKey key = new OverviewTextureManager.OverviewKey("w", "d:dim");
        String scope = client.cacheScope();
        cache.storeOverview(scope, key, new byte[]{1, 2, 3}, "\"bad\"", 32, 16, 0, 0, 512, 256);

        ManualExecutor work = new ManualExecutor();
        FakeFactory factory = new FakeFactory();
        AtomicInteger calls = new AtomicInteger();
        OverviewTextureManager overviews = new OverviewTextureManager(client, work, Runnable::run,
                () -> 1_000_000L, (overviewKey, etag) -> {
                    calls.incrementAndGet();
                    return loaded("\"fresh\"", 512, 256);
                }, factory, cache);

        assertNull(overviews.textureFor("w", "d:dim", 1_000_000L));
        work.runAll();
        assertNotNull(overviews.textureFor("w", "d:dim", 1_000_000L));
        assertEquals(1, calls.get());
        assertEquals(1, factory.created);
        assertEquals("\"fresh\"", cache.loadOverview(scope, key).etag());
    }

    @Test
    void cachedOverviewStaysMarkedStaleAfterMissingOverview404() {
        MapClient client = testClient();
        MapDiskCache cache = new MapDiskCache(tempDir.resolve("cache"));
        OverviewTextureManager.OverviewKey key = new OverviewTextureManager.OverviewKey("w", "d:dim");
        cache.storeOverview(client.cacheScope(), key, validPng, "\"ov-etag\"", 32, 16, 0, 0, 512, 256);

        ManualExecutor work = new ManualExecutor();
        FakeFactory factory = new FakeFactory();
        OverviewTextureManager overviews = new OverviewTextureManager(client, work, Runnable::run,
                () -> 1_000_000L, (overviewKey, etag) -> {
                    throw new MapApiClient.ApiException("No map data for this world and dimension", 404);
                }, factory, cache);

        assertNull(overviews.textureFor("w", "d:dim", 1_000_000L));
        work.runAll();
        OverviewTextureManager.OverviewTexture cached = overviews.textureFor("w", "d:dim", 1_000_000L);
        assertNotNull(cached);
        assertTrue(overviews.isStale("w", "d:dim"));
        work.runAll();

        OverviewTextureManager.OverviewTexture still = overviews.textureFor("w", "d:dim", 1_001_000L);
        assertSame(cached.textureId(), still.textureId(), "a 404 is quiet but does not establish freshness");
        assertTrue(overviews.isStale("w", "d:dim"), "stale warning must remain when revalidation returns 404");
        assertEquals("", client.lastError());
        assertTrue(factory.released.isEmpty());
    }

    @Test
    void obsoleteOverviewResponseDoesNotOverwriteNewerCacheAfterConfigChange() {
        MapClient client = testClient();
        MapDiskCache cache = new MapDiskCache(tempDir.resolve("cache"));
        ManualExecutor work = new ManualExecutor();
        FakeFactory factory = new FakeFactory();
        AtomicInteger calls = new AtomicInteger();
        OverviewTextureManager overviews = new OverviewTextureManager(client, work, Runnable::run,
                () -> 1_000_000L, (key, etag) -> new MapApiClient.OverviewResult(200, validPng,
                        "\"call-" + calls.incrementAndGet() + "\"", 32, 16, 0, 0, 512, 256),
                factory, cache);

        assertNull(overviews.textureFor("w", "d:dim", 1_000_000L));
        work.runNext(); // disk miss schedules the old HTTP request
        Runnable obsoleteRequest = work.takeNext();
        assertEquals(0, work.pending());

        MapConfig updated = client.config().copy();
        updated.minimapZoom = 2.0;
        client.updateConfig(updated);
        overviews.clear(); // mirror MapClient.updateConfig clearing the attached manager's cache
        assertNull(overviews.textureFor("w", "d:dim", 1_000_000L));
        work.runAll();

        obsoleteRequest.run(); // release the obsolete old-generation response afterwards
        MapDiskCache.CachedOverview cached = cache.loadOverview(client.cacheScope(),
                new OverviewTextureManager.OverviewKey("w", "d:dim"));
        assertNotNull(cached);
        assertEquals("\"call-1\"", cached.etag(), "obsolete response must not overwrite the newer cache entry");
    }

    @Test
    void pngValidationRejectsWrongDimensionsAndBadData() {
        assertThrows(MapApiClient.ApiException.class,
                () -> OverviewTextureManager.validateOverviewPng(validPng, 512, 16));
        assertThrows(MapApiClient.ApiException.class,
                () -> OverviewTextureManager.validateOverviewPng(Arrays.copyOf(validPng, validPng.length / 2), 32, 16));
        assertThrows(MapApiClient.ApiException.class,
                () -> OverviewTextureManager.validateOverviewPng(null, 32, 16));
    }
}
