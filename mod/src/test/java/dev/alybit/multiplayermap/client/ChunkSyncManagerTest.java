package dev.alybit.multiplayermap.client;

import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.alybit.multiplayermap.common.Protocol;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Deque;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.GZIPInputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ChunkSyncManagerTest {
    private static final long T = 1_000_000L;

    @TempDir
    Path tempDir;

    private HttpServer stub;
    private final ManualExecutor work = new ManualExecutor();
    private final AtomicLong clock = new AtomicLong(T);
    private final AtomicInteger ingestHits = new AtomicInteger();
    private final AtomicInteger ingestStatus = new AtomicInteger(200);
    private final AtomicBoolean ingestMalformed = new AtomicBoolean(false);
    private final AtomicReference<String> freshnessBody = new AtomicReference<>();
    private MapClient client;
    private ChunkSyncManager sync;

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

    @BeforeEach
    void setUp() throws IOException {
        stub = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        stub.createContext("/api/v1/freshness", exchange -> respond(exchange, 200, freshnessBody.get()));
        stub.createContext("/api/v1/ingest", exchange -> {
            ingestHits.incrementAndGet();
            int chunks;
            try (InputStream in = new GZIPInputStream(exchange.getRequestBody())) {
                String body = new String(in.readAllBytes(), StandardCharsets.UTF_8);
                chunks = JsonParser.parseString(body).getAsJsonObject()
                        .getAsJsonArray("chunks").size();
            }
            if (ingestStatus.get() == 413) {
                respond(exchange, 413, "{\"ok\":false,\"error\":\"Request body too large\"}");
            } else if (ingestMalformed.get()) {
                respond(exchange, 200, "{not valid json");
            } else {
                respond(exchange, 200, "{\"ok\":true,\"accepted\":" + chunks
                        + ",\"rejected\":0,\"staleAfterSeconds\":1800,\"serverTime\":5000}");
            }
        });
        stub.start();

        MapConfig config = new MapConfig();
        config.serverUrl = "http://127.0.0.1:" + stub.getAddress().getPort();
        config.password = "test-pass!";
        client = new MapClient(config, tempDir.resolve("multiplayermap.json"));
        sync = new ChunkSyncManager(client, clock::get, Runnable::run, work,
                (level, cx, cz) -> null);
        sync.onWorldChanged("w", "d:dim");
        setFreshness("");
    }

    @AfterEach
    void tearDown() {
        stub.stop(0);
    }

    private static void respond(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
        exchange.close();
    }

    private void setFreshness(String chunksJson) {
        freshnessBody.set("{\"ok\":true,\"staleAfterSeconds\":1800,\"serverTime\":5000,\"regions\":"
                + "[{\"rx\":0,\"rz\":0,\"chunks\":[" + chunksJson + "]}]}");
    }

    private static ChunkSnapshot snapshot(int cx, int cz, String hash) {
        byte[] pixels = new byte[Protocol.CHUNK_PIXEL_BYTES];
        Arrays.fill(pixels, (byte) 0x7f);
        return new ChunkSnapshot(cx, cz, pixels, hash);
    }

    private void trackAndCapture(int cx, int cz, ChunkSnapshot snapshot, long now) {
        sync.trackChunk(cx, cz);
        sync.captureDue(now, (x, z) -> (x == cx && z == cz) ? snapshot : null);
    }

    private void refreshFreshness(long now) {
        clock.set(now);
        sync.pumpFreshness(client.api(), now);
        work.runAll();
    }

    @Test
    void http413ShrinksTheUploadBatch() {
        assertEquals(32, ChunkSyncManager.nextUploadBatchLimit(64, 64, 413));
        assertEquals(16, ChunkSyncManager.nextUploadBatchLimit(32, 32, 413));
        assertEquals(10, ChunkSyncManager.nextUploadBatchLimit(32, 20, 413));
        assertEquals(1, ChunkSyncManager.nextUploadBatchLimit(1, 1, 413));
        assertEquals(1, ChunkSyncManager.nextUploadBatchLimit(2, 1, 413));
    }

    @Test
    void successfulUploadsRestoreTheBatchGraduallyWithACap() {
        assertEquals(4, ChunkSyncManager.nextUploadBatchLimit(2, 2, 200));
        assertEquals(64, ChunkSyncManager.nextUploadBatchLimit(64, 32, 200));
        assertEquals(64, ChunkSyncManager.nextUploadBatchLimit(40, 40, 200));
        assertEquals(64, ChunkSyncManager.nextUploadBatchLimit(64, 64, 200));
    }

    @Test
    void captureHonorsTheRetryTimeForNullSnapshots() {
        sync.trackChunk(0, 0);
        AtomicInteger calls = new AtomicInteger();
        ChunkSnapshot snap = snapshot(0, 0, "aaaaaaaaaaaaaaaa");

        sync.captureDue(0L, (cx, cz) -> {
            calls.incrementAndGet();
            return null;
        });
        assertEquals(1, calls.get());

        sync.captureDue(1_000L, (cx, cz) -> {
            calls.incrementAndGet();
            return snap;
        });
        assertEquals(1, calls.get(), "a null first capture must wait before retrying");

        sync.captureDue(5_000L, (cx, cz) -> {
            calls.incrementAndGet();
            return snap;
        });
        assertEquals(2, calls.get());
    }

    @Test
    void staleFreshnessResponseDoesNotOverwriteUploadAcknowledgment() {
        ChunkSnapshot a = snapshot(0, 0, "aaaaaaaaaaaaaaaa");
        trackAndCapture(0, 0, a, T);
        refreshFreshness(T);
        sync.decideAndEnqueue(T);
        assertEquals(1, sync.uploadQueueSizeForTest());
        sync.pumpUpload(client.api(), T);
        assertEquals(1, work.pending());

        // A second chunk in the same region needs freshness while the upload is in flight.
        ChunkSnapshot b = snapshot(1, 0, "bbbbbbbbbbbbbbbb");
        sync.trackChunk(1, 0);
        sync.captureDue(T + 1, (cx, cz) -> b);
        long staleAt = T + 21_000L;
        clock.set(staleAt);
        sync.pumpFreshness(client.api(), staleAt);
        assertEquals(2, work.pending(), "upload worker then freshness worker");

        // The upload acknowledgment applies first (revision 1); the older freshness response
        // (which still reports the region as empty) must be discarded.
        work.runAll();
        assertEquals(1, ingestHits.get());
        MapApiClient.ServerChunk acknowledged = sync.regionChunkForTest(0, 0, 0, 0);
        assertNotNull(acknowledged);
        assertEquals(a.hash(), acknowledged.hash());
    }

    @Test
    void pausedUploadSkipsIngestAndRequeuesTheBatch() {
        ChunkSnapshot a = snapshot(0, 0, "aaaaaaaaaaaaaaaa");
        trackAndCapture(0, 0, a, T);
        refreshFreshness(T);
        sync.decideAndEnqueue(T);
        sync.pumpUpload(client.api(), T);
        assertEquals(1, work.pending());

        client.config().uploadEnabled = false;
        work.runAll();

        assertEquals(0, ingestHits.get(), "a queued upload must not start after uploads are paused");
        assertTrue(sync.isChunkQueuedForTest(0, 0));
        assertEquals(1, sync.uploadQueueSizeForTest());
    }

    @Test
    void configGenerationChangeSkipsQueuedIngestWithoutRequeueing() {
        ChunkSnapshot a = snapshot(0, 0, "aaaaaaaaaaaaaaaa");
        trackAndCapture(0, 0, a, T);
        refreshFreshness(T);
        sync.decideAndEnqueue(T);
        sync.pumpUpload(client.api(), T);
        assertEquals(1, work.pending());

        MapConfig next = client.config().copy();
        client.updateConfig(next);
        work.runAll();

        assertEquals(0, ingestHits.get());
        assertEquals(0, sync.uploadQueueSizeForTest());
    }

    @Test
    void unreadableIngestBodyPreservesClockAndStaleAfter() {
        ChunkSnapshot a = snapshot(0, 0, "aaaaaaaaaaaaaaaa");
        trackAndCapture(0, 0, a, T);
        refreshFreshness(T);
        assertEquals(1800, client.serverStaleAfterSeconds());
        long expectedOffset = 5000L - T;
        assertEquals(expectedOffset, client.serverClockOffsetMs());

        sync.decideAndEnqueue(T);
        ingestMalformed.set(true);
        sync.pumpUpload(client.api(), T);
        long completion = T + 1_000L;
        clock.set(completion);
        work.runAll();

        assertEquals(1, ingestHits.get());
        assertEquals(1800, client.serverStaleAfterSeconds(), "fallback zeros must not reset stale-after");
        assertEquals(expectedOffset, client.serverClockOffsetMs(), "fallback zeros must not reset clock offset");
        MapApiClient.ServerChunk acknowledged = sync.regionChunkForTest(0, 0, 0, 0);
        assertNotNull(acknowledged);
        assertEquals(a.hash(), acknowledged.hash());
        assertEquals(completion + expectedOffset, acknowledged.updatedAt());

        sync.decideAndEnqueue(completion);
        assertEquals(0, sync.uploadQueueSizeForTest(),
                "an acknowledged unchanged chunk must not be requeued before its next check");
    }

    @Test
    void http413SchedulesRetryAndRequeuesWithSmallerBatch() {
        ChunkSnapshot a = snapshot(0, 0, "aaaaaaaaaaaaaaaa");
        ChunkSnapshot b = snapshot(1, 0, "bbbbbbbbbbbbbbbb");
        sync.trackChunk(0, 0);
        sync.trackChunk(1, 0);
        sync.captureDue(T, (cx, cz) -> cx == 0 ? a : b);
        refreshFreshness(T);
        sync.decideAndEnqueue(T);
        assertEquals(2, sync.uploadQueueSizeForTest());

        ingestStatus.set(413);
        sync.pumpUpload(client.api(), T);
        work.runAll();
        assertEquals(1, ingestHits.get());
        assertEquals(1, sync.uploadBatchLimitForTest());
        assertEquals(0, sync.uploadQueueSizeForTest());

        // The batch is not eligible before the retry delay, but is requeued once it expires.
        sync.decideAndEnqueue(T + 2_999L);
        assertEquals(0, sync.uploadQueueSizeForTest());
        sync.decideAndEnqueue(T + 3_000L);
        assertEquals(2, sync.uploadQueueSizeForTest());

        ingestStatus.set(200);
        clock.set(T + 3_000L);
        sync.pumpUpload(client.api(), T + 3_000L);
        assertEquals(1, work.pending(), "only the reduced batch size is sent");
        work.runAll();
        assertEquals(2, ingestHits.get());
        assertEquals(2, sync.uploadBatchLimitForTest());
        assertEquals(1, sync.uploadQueueSizeForTest(), "the second chunk remains queued");
        assertNotNull(sync.regionChunkForTest(0, 0, 0, 0));
    }
}
