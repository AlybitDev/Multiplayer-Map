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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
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

        for (int i = 0; i < 200; i++) {
            tiles.textureFor(new TileTextureManager.TileKey("w", "d:dim", i, 0), 1_000_000L + i);
            assertEquals(Math.min(i + 1, 160), tiles.cachedEntryCount(), "cache must never exceed 160 entries");
        }
        // All 160 admitted entries are still fetching; later keys are deferred, not enqueued.
        assertEquals(160, work.pending(), "excess lookups must not queue work for entries that cannot be retained");

        // Re-requesting a retained key refreshes it in place rather than evicting extra entries.
        tiles.textureFor(new TileTextureManager.TileKey("w", "d:dim", 199, 0), 1_005_000L);
        assertEquals(160, tiles.cachedEntryCount());
        assertEquals(160, work.pending());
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
        work.runAll();
        assertEquals(2, calls.get());
        assertEquals(Arrays.asList(null, "\"etag-1\""), sentEtags);

        // A 304 keeps the existing texture and suppresses another revalidation for 15 seconds.
        assertSame(original, tiles.textureFor(key, 1_002_000L));
        assertEquals(2, calls.get());
        assertEquals(1, factory.created);
        assertTrue(factory.released.isEmpty());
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
        assertEquals(1, factory.created);
        assertTrue(factory.released.isEmpty());
        assertTrue(client.lastError().contains("tile"), client.lastError());
    }
}
