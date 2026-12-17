package dev.alybit.multiplayermap.client;

import dev.alybit.multiplayermap.common.MapMath;
import dev.alybit.multiplayermap.common.Protocol;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.function.LongSupplier;

/**
 * Discovers loaded chunks around the player, captures their map pixels, compares them
 * with the server's stored metadata and uploads only what is new, changed or stale.
 *
 * <p>All bookkeeping runs on the client thread. Network calls run on the shared executor
 * and report back to the client thread, guarded by a session number so responses from an
 * old world or old server configuration are ignored.</p>
 */
public final class ChunkSyncManager {
    private static final Logger LOGGER = LoggerFactory.getLogger("multiplayermap");

    private static final int SCAN_RADIUS_CHUNKS = 12;
    private static final int KEEP_MARGIN_CHUNKS = 4;
    private static final int DISCOVERY_INTERVAL_TICKS = 20;
    private static final int PUMP_INTERVAL_TICKS = 5;
    private static final int MAX_CAPTURES_PER_TICK = 8;
    private static final int MAX_UPLOAD_BATCH = 64;
    private static final long FRESHNESS_TTL_MILLIS = 20_000L;
    private static final long UPLOAD_INTERVAL_MILLIS = 1_000L;
    private static final long BASE_BACKOFF_MILLIS = 3_000L;
    private static final long MAX_BACKOFF_MILLIS = 60_000L;
    private static final long RECAPTURE_BEFORE_UPLOAD_MARGIN_MILLIS = 3_000L;
    private static final long INFO_REFRESH_MILLIS = 5 * 60_000L;
    private static final long UNLOADED_RETRY_MILLIS = 5_000L;

    private record RegionKey(int rx, int rz) {
        static RegionKey ofChunk(int chunkX, int chunkZ) {
            return new RegionKey(MapMath.chunkToRegion(chunkX), MapMath.chunkToRegion(chunkZ));
        }
    }

    private record ServerChunk(long updatedAt, String hash) {
    }

    private static final class RegionState {
        long fetchedAtMillis = -1L;
        /** Incremented whenever an upload acknowledgment writes metadata into this region. */
        long writeRevision;
        final Map<Long, ServerChunk> chunks = new HashMap<>();
    }

    private static final class TrackedChunk {
        final int cx;
        final int cz;
        final RegionKey region;
        ChunkSnapshot snapshot;
        long capturedAtMillis;
        long nextCaptureAtMillis;
        long nextCheckAtMillis;
        long retryNotBeforeMillis;
        int uploadAttempts;
        boolean queued;
        boolean uploading;
        String lastAcknowledgedHash;

        TrackedChunk(int cx, int cz) {
            this.cx = cx;
            this.cz = cz;
            this.region = RegionKey.ofChunk(cx, cz);
        }
    }

    private record UploadEntry(long key, TrackedChunk chunk, String hash, byte[] pixels) {
    }

    interface ChunkCaptureSource {
        ChunkSnapshot capture(int chunkX, int chunkZ);
    }

    interface ChunkCaptureFn {
        ChunkSnapshot capture(ClientLevel level, int chunkX, int chunkZ);
    }

    private final MapClient client;
    private final LongSupplier clock;
    private final Executor callbackExecutor;
    private final Executor workExecutor;
    private final ChunkCaptureFn captureFn;
    private final Map<Long, TrackedChunk> tracked = new LinkedHashMap<>();
    private final Map<RegionKey, RegionState> regions = new HashMap<>();
    private final LinkedHashSet<Long> uploadQueue = new LinkedHashSet<>();

    private String world = "";
    private String dimension = "";
    /** Volatile so queued worker tasks can refuse to start after a session/config change. */
    private volatile long session;
    private int tickCounter;
    private int uploadBatchLimit = MAX_UPLOAD_BATCH;
    private int uploadFailures;
    private int freshnessFailures;
    private boolean uploadInFlight;
    private boolean freshnessInFlight;
    private boolean infoInFlight;
    private long uploadBackoffUntil;
    private long freshnessBackoffUntil;
    private long nextUploadAt;
    private long nextInfoAt;
    private long lastInfoFetchAtMillis;

    public ChunkSyncManager(MapClient client) {
        this(client, System::currentTimeMillis, task -> Minecraft.getInstance().execute(task),
                client.executor(), ChunkCapture::capture);
    }

    ChunkSyncManager(MapClient client, LongSupplier clock, Executor callbackExecutor,
                     Executor workExecutor, ChunkCaptureFn captureFn) {
        this.client = client;
        this.clock = clock;
        this.callbackExecutor = callbackExecutor;
        this.workExecutor = workExecutor;
        this.captureFn = captureFn;
    }

    /** Called on world join, dimension change, disconnect and config reload. */
    public void onWorldChanged(String newWorld, String newDimension) {
        this.world = newWorld == null ? "" : newWorld;
        this.dimension = newDimension == null ? "" : newDimension;
        resetSession();
    }

    private void resetSession() {
        session++;
        tracked.clear();
        regions.clear();
        uploadQueue.clear();
        uploadInFlight = false;
        freshnessInFlight = false;
        infoInFlight = false;
        uploadBackoffUntil = 0L;
        freshnessBackoffUntil = 0L;
        nextUploadAt = 0L;
        nextInfoAt = 0L;
        lastInfoFetchAtMillis = 0L;
        uploadFailures = 0;
        freshnessFailures = 0;
        uploadBatchLimit = MAX_UPLOAD_BATCH;
        tickCounter = 0;
    }

    /** Called from {@link MapClient#tick(Minecraft)} on the client thread. */
    public void tick(Minecraft minecraft) {
        if (world.isEmpty() || dimension.isEmpty() || minecraft.level == null || minecraft.player == null) {
            return;
        }
        MapApiClient api = client.api();
        if (api == null || !client.config().uploadEnabled) {
            if (!tracked.isEmpty() || !regions.isEmpty() || !uploadQueue.isEmpty()
                    || uploadInFlight || freshnessInFlight || infoInFlight) {
                resetSession();
            }
            return;
        }

        long now = clock.getAsLong();
        maybeRequestInfo(api, now);

        tickCounter++;
        if (tickCounter % DISCOVERY_INTERVAL_TICKS == 0) {
            discover(minecraft, now);
        }
        captureDue(minecraft, now);
        if (tickCounter % PUMP_INTERVAL_TICKS == 0) {
            decideAndEnqueue(now);
            pumpFreshness(api, now);
            pumpUpload(api, now);
        }
    }

    private void maybeRequestInfo(MapApiClient api, long now) {
        MapApiClient.ServerInfo info = client.serverInfo();
        boolean needsInfo = info == null || now - lastInfoFetchAtMillis >= INFO_REFRESH_MILLIS;
        if (!needsInfo || infoInFlight || now < nextInfoAt) {
            return;
        }
        infoInFlight = true;
        long expectedSession = session;
        long expectedGeneration = client.generation();
        workExecutor.execute(() -> {
            try {
                MapApiClient.ServerInfo fetched = api.info();
                callbackExecutor.execute(() -> {
                    if (!isCurrent(expectedSession, expectedGeneration)) {
                        return;
                    }
                    infoInFlight = false;
                    long nowMillis = clock.getAsLong();
                    if (fetched.protocol() != Protocol.VERSION) {
                        nextInfoAt = nowMillis + 60_000L;
                        client.reportError("Map server uses protocol " + fetched.protocol()
                                + " but this mod needs protocol " + Protocol.VERSION + ".");
                        return;
                    }
                    long previousStaleAfter = client.serverStaleAfterSeconds();
                    client.setServerInfo(fetched, nowMillis);
                    client.setServerClockOffset(fetched.serverTime() - nowMillis);
                    lastInfoFetchAtMillis = nowMillis;
                    if (previousStaleAfter != fetched.staleAfterSeconds()) {
                        resetCheckSchedules();
                    }
                    client.clearError();
                });
            } catch (RuntimeException e) {
                callbackExecutor.execute(() -> {
                    if (!isCurrent(expectedSession, expectedGeneration)) {
                        return;
                    }
                    infoInFlight = false;
                    long nowMillis = clock.getAsLong();
                    nextInfoAt = nowMillis + (isAuthOrRateLimit(e) ? 15_000L : 5_000L);
                    client.reportError(errorMessage(e, "Could not contact map server."));
                });
            }
        });
    }

    private void discover(Minecraft minecraft, long now) {
        ClientLevel level = minecraft.level;
        if (level == null || minecraft.player == null) {
            return;
        }
        int playerChunkX = MapMath.blockToChunk(minecraft.player.getBlockX());
        int playerChunkZ = MapMath.blockToChunk(minecraft.player.getBlockZ());

        for (int dz = -SCAN_RADIUS_CHUNKS; dz <= SCAN_RADIUS_CHUNKS; dz++) {
            for (int dx = -SCAN_RADIUS_CHUNKS; dx <= SCAN_RADIUS_CHUNKS; dx++) {
                int cx = playerChunkX + dx;
                int cz = playerChunkZ + dz;
                if (!MapMath.isValidChunk(cx, cz)) {
                    continue;
                }
                long key = MapMath.chunkKey(cx, cz);
                if (tracked.containsKey(key)) {
                    continue;
                }
                LevelChunk chunk = level.getChunkSource().getChunk(cx, cz, ChunkStatus.FULL, false);
                if (chunk == null || chunk.isEmpty()) {
                    continue;
                }
                trackChunk(cx, cz);
            }
        }

        int removeRadius = SCAN_RADIUS_CHUNKS + KEEP_MARGIN_CHUNKS;
        Set<RegionKey> activeRegions = new HashSet<>();
        Iterator<Map.Entry<Long, TrackedChunk>> iterator = tracked.entrySet().iterator();
        while (iterator.hasNext()) {
            Map.Entry<Long, TrackedChunk> entry = iterator.next();
            TrackedChunk tc = entry.getValue();
            boolean farAway = Math.abs(tc.cx - playerChunkX) > removeRadius
                    || Math.abs(tc.cz - playerChunkZ) > removeRadius;
            if (farAway && !tc.uploading && !tc.queued) {
                iterator.remove();
                continue;
            }
            activeRegions.add(tc.region);
        }
        regions.keySet().retainAll(activeRegions);
        // Drop queue entries whose tracked chunk disappeared for any reason.
        uploadQueue.removeIf(key -> !tracked.containsKey(key));
    }

    /** Package-private entry point for deterministic scheduling tests. */
    void trackChunk(int cx, int cz) {
        tracked.putIfAbsent(MapMath.chunkKey(cx, cz), new TrackedChunk(cx, cz));
    }

    private void captureDue(Minecraft minecraft, long now) {
        ClientLevel level = minecraft.level;
        if (level == null) {
            return;
        }
        captureDue(now, (cx, cz) -> captureFn.capture(level, cx, cz));
    }

    void captureDue(long now, ChunkCaptureSource source) {
        int budget = MAX_CAPTURES_PER_TICK;
        for (TrackedChunk tc : tracked.values()) {
            if (budget <= 0) {
                break;
            }
            if (tc.uploading) {
                continue;
            }
            // Failed first captures (snapshot == null) push nextCaptureAt forward too, so honor it
            // for every tracked chunk rather than hot-looping unavailable chunks every tick.
            if (now < tc.nextCaptureAtMillis) {
                continue;
            }
            budget--;
            ChunkSnapshot snapshot;
            try {
                snapshot = source.capture(tc.cx, tc.cz);
            } catch (RuntimeException e) {
                LOGGER.warn("Failed to capture chunk {},{}", tc.cx, tc.cz, e);
                tc.nextCaptureAtMillis = now + UNLOADED_RETRY_MILLIS;
                continue;
            }
            if (snapshot == null) {
                tc.nextCaptureAtMillis = now + UNLOADED_RETRY_MILLIS;
                continue;
            }
            boolean changed = tc.snapshot == null || !tc.snapshot.hash().equals(snapshot.hash());
            tc.snapshot = snapshot;
            tc.capturedAtMillis = now;
            long rescanMillis = Math.max(30, client.config().rescanIntervalSeconds) * 1000L;
            tc.nextCaptureAtMillis = now + rescanMillis;
            if (changed) {
                tc.nextCheckAtMillis = 0L;
                if (!tc.queued) {
                    tc.retryNotBeforeMillis = 0L;
                    tc.uploadAttempts = 0;
                }
            }
        }
    }

    void decideAndEnqueue(long now) {
        long refreshMillis = client.effectiveRefreshMillis();
        long serverNow = now + client.serverClockOffsetMs();
        for (Map.Entry<Long, TrackedChunk> entry : tracked.entrySet()) {
            long key = entry.getKey();
            TrackedChunk tc = entry.getValue();
            if (tc.snapshot == null || tc.uploading || tc.queued) {
                continue;
            }
            if (now < tc.nextCheckAtMillis || now < tc.retryNotBeforeMillis) {
                continue;
            }
            RegionState state = regions.get(tc.region);
            if (state == null || state.fetchedAtMillis < 0 || now - state.fetchedAtMillis > FRESHNESS_TTL_MILLIS) {
                continue; // freshness pump refreshes the region first
            }
            ServerChunk serverChunk = state.chunks.get(key);
            String localHash = tc.snapshot.hash();

            if (serverChunk == null) {
                enqueueUpload(key, tc);
                continue;
            }
            boolean stale = serverNow >= serverChunk.updatedAt() + refreshMillis;
            boolean hashesMatch = serverChunk.hash().equals(localHash);

            if (hashesMatch) {
                tc.lastAcknowledgedHash = localHash;
                if (stale) {
                    enqueueUpload(key, tc);
                } else {
                    scheduleNextCheck(tc, now, serverChunk, refreshMillis, serverNow);
                }
                continue;
            }
            if (stale) {
                enqueueUpload(key, tc);
                continue;
            }
            if (localHash.equals(tc.lastAcknowledgedHash)) {
                // We already published this exact snapshot and someone else has since uploaded
                // a different one. Do not fight them; wait for staleness or a local change.
                scheduleNextCheck(tc, now, serverChunk, refreshMillis, serverNow);
                continue;
            }
            long serverUpdatedLocal = serverChunk.updatedAt() - client.serverClockOffsetMs();
            if (tc.capturedAtMillis + RECAPTURE_BEFORE_UPLOAD_MARGIN_MILLIS < serverUpdatedLocal) {
                // Our snapshot predates the server's copy; re-read the world before overwriting it.
                tc.nextCaptureAtMillis = 0L;
                tc.nextCheckAtMillis = now + 500L;
                continue;
            }
            enqueueUpload(key, tc);
        }
    }

    private void scheduleNextCheck(TrackedChunk tc, long now, ServerChunk serverChunk,
                                   long refreshMillis, long serverNow) {
        long dueServer = serverChunk.updatedAt() + refreshMillis + 1000L;
        tc.nextCheckAtMillis = now + Math.max(5_000L, dueServer - serverNow);
    }

    private void enqueueUpload(long key, TrackedChunk tc) {
        uploadQueue.add(key);
        tc.queued = true;
    }

    void pumpFreshness(MapApiClient api, long now) {
        if (freshnessInFlight || now < freshnessBackoffUntil) {
            return;
        }
        LinkedHashSet<RegionKey> needed = new LinkedHashSet<>();
        for (TrackedChunk tc : tracked.values()) {
            if (tc.snapshot == null || tc.uploading || tc.queued) {
                continue;
            }
            if (now < tc.nextCheckAtMillis || now < tc.retryNotBeforeMillis) {
                continue;
            }
            RegionState state = regions.get(tc.region);
            if (state == null || state.fetchedAtMillis < 0 || now - state.fetchedAtMillis > FRESHNESS_TTL_MILLIS) {
                needed.add(tc.region);
            }
        }
        if (needed.isEmpty()) {
            return;
        }
        List<RegionKey> requested = new ArrayList<>();
        for (RegionKey region : needed) {
            requested.add(region);
            if (requested.size() >= Protocol.MAX_REGIONS_PER_FRESHNESS_REQUEST) {
                break;
            }
        }
        List<int[]> payload = new ArrayList<>(requested.size());
        List<RegionState> expectedStates = new ArrayList<>(requested.size());
        List<Long> expectedRevisions = new ArrayList<>(requested.size());
        for (RegionKey region : requested) {
            payload.add(new int[]{region.rx(), region.rz()});
            RegionState state = regions.computeIfAbsent(region, ignored -> new RegionState());
            expectedStates.add(state);
            expectedRevisions.add(state.writeRevision);
        }

        freshnessInFlight = true;
        long expectedSession = session;
        long expectedGeneration = client.generation();
        String requestWorld = world;
        String requestDimension = dimension;
        workExecutor.execute(() -> {
            try {
                MapApiClient.FreshnessResult result = api.freshness(requestWorld, requestDimension, payload);
                callbackExecutor.execute(() -> {
                    if (!isCurrent(expectedSession, expectedGeneration)) {
                        return;
                    }
                    freshnessInFlight = false;
                    long nowMillis = clock.getAsLong();
                    long previousStaleAfter = client.serverStaleAfterSeconds();
                    client.setServerStaleAfterSeconds(result.staleAfterSeconds());
                    client.setServerClockOffset(result.serverTime() - nowMillis);
                    if (previousStaleAfter != result.staleAfterSeconds()) {
                        resetCheckSchedules();
                    }
                    for (int i = 0; i < requested.size(); i++) {
                        RegionKey region = requested.get(i);
                        RegionState current = regions.get(region);
                        if (current != expectedStates.get(i)
                                || current.writeRevision != expectedRevisions.get(i).longValue()) {
                            // An upload acknowledgment changed this region while freshness was in
                            // flight. Keep the newer acknowledged metadata; fetchedAt stays stale
                            // so the next pump refetches instead of overwriting it with older data.
                            continue;
                        }
                        current.fetchedAtMillis = nowMillis;
                        current.chunks.clear();
                        MapApiClient.RegionFreshness fresh = result.regions().get(MapMath.regionKey(region.rx(), region.rz()));
                        if (fresh != null) {
                            for (MapApiClient.ServerChunk sc : fresh.chunks().values()) {
                                current.chunks.put(MapMath.chunkKey(sc.x(), sc.z()),
                                        new ServerChunk(sc.updatedAt(), sc.hash()));
                            }
                        }
                    }
                    freshnessFailures = 0;
                    freshnessBackoffUntil = 0L;
                    client.clearError();
                });
            } catch (RuntimeException e) {
                callbackExecutor.execute(() -> {
                    if (!isCurrent(expectedSession, expectedGeneration)) {
                        return;
                    }
                    freshnessInFlight = false;
                    long nowMillis = clock.getAsLong();
                    freshnessFailures++;
                    freshnessBackoffUntil = nowMillis + backoffMillis(freshnessFailures, statusOf(e));
                    client.reportError(errorMessage(e, "Could not refresh map metadata."));
                });
            }
        });
    }

    void pumpUpload(MapApiClient api, long now) {
        if (uploadInFlight || now < uploadBackoffUntil || now < nextUploadAt || uploadQueue.isEmpty()) {
            return;
        }
        int maxBatch = Math.min(MAX_UPLOAD_BATCH, Math.max(1, uploadBatchLimit));
        MapApiClient.ServerInfo info = client.serverInfo();
        if (info != null) {
            maxBatch = Math.min(maxBatch, Math.max(1, info.maxChunksPerUpload()));
        }

        List<UploadEntry> batch = new ArrayList<>();
        Iterator<Long> iterator = uploadQueue.iterator();
        while (iterator.hasNext() && batch.size() < maxBatch) {
            long key = iterator.next();
            iterator.remove();
            TrackedChunk tc = tracked.get(key);
            if (tc == null || tc.uploading || tc.snapshot == null) {
                if (tc != null) {
                    tc.queued = false;
                }
                continue;
            }
            tc.queued = false;
            tc.uploading = true;
            batch.add(new UploadEntry(key, tc, tc.snapshot.hash(), tc.snapshot.pixels()));
        }
        if (batch.isEmpty()) {
            return;
        }

        List<MapApiClient.UploadChunk> chunks = new ArrayList<>(batch.size());
        for (UploadEntry entry : batch) {
            chunks.add(new MapApiClient.UploadChunk(entry.chunk().cx, entry.chunk().cz, entry.pixels()));
        }
        uploadInFlight = true;
        nextUploadAt = now + UPLOAD_INTERVAL_MILLIS;
        long expectedSession = session;
        long expectedGeneration = client.generation();
        String requestWorld = world;
        String requestDimension = dimension;
        final List<UploadEntry> sentBatch = List.copyOf(batch);

        workExecutor.execute(() -> {
            if (!uploadAllowed(expectedSession, expectedGeneration)) {
                // Uploads were paused or the world/config session changed after this batch was
                // queued: never start the HTTP request, release the batch on the client thread.
                callbackExecutor.execute(() -> releaseSkippedUpload(sentBatch, expectedSession, expectedGeneration));
                return;
            }
            try {
                MapApiClient.IngestResult result = api.ingest(requestWorld, requestDimension, chunks);
                callbackExecutor.execute(() -> {
                    if (!isCurrent(expectedSession, expectedGeneration)) {
                        return;
                    }
                    uploadInFlight = false;
                    long nowMillis = clock.getAsLong();
                    if (result.accepted() != sentBatch.size()) {
                        handleUploadFailure(sentBatch, "Map server accepted only " + result.accepted()
                                + " of " + sentBatch.size() + " chunks.", 400, nowMillis);
                        return;
                    }
                    long acknowledgedServerTime = result.bodyReadable()
                            ? result.serverTime()
                            : nowMillis + client.serverClockOffsetMs();
                    if (result.bodyReadable()) {
                        long previousStaleAfter = client.serverStaleAfterSeconds();
                        client.setServerStaleAfterSeconds(result.staleAfterSeconds());
                        client.setServerClockOffset(result.serverTime() - nowMillis);
                        if (previousStaleAfter != result.staleAfterSeconds()) {
                            // Re-evaluate other chunks against the new refresh budget; chunks in this
                            // batch are still marked uploading and get their own schedule below.
                            resetCheckSchedules();
                        }
                    }
                    long refreshMillis = client.effectiveRefreshMillis();
                    long nextCheck = nowMillis + Math.max(5_000L, refreshMillis + 1000L);
                    Set<Long> regionKeys = new LinkedHashSet<>();
                    for (UploadEntry entry : sentBatch) {
                        TrackedChunk tc = entry.chunk();
                        tc.uploading = false;
                        TrackedChunk current = tracked.get(entry.key());
                        if (current == tc) {
                            tc.uploadAttempts = 0;
                            tc.retryNotBeforeMillis = 0L;
                            tc.lastAcknowledgedHash = entry.hash();
                            tc.nextCheckAtMillis = nextCheck;
                            RegionState state = regions.get(tc.region);
                            if (state != null) {
                                state.chunks.put(entry.key(), new ServerChunk(acknowledgedServerTime, entry.hash()));
                                state.writeRevision++;
                            }
                        }
                        regionKeys.add(MapMath.regionKey(tc.region.rx(), tc.region.rz()));
                    }
                    List<int[]> invalidated = new ArrayList<>(regionKeys.size());
                    for (long regionKey : regionKeys) {
                        invalidated.add(new int[]{(int) (regionKey >> 32), (int) regionKey});
                    }
                    client.tiles().invalidateRegions(requestWorld, requestDimension, invalidated);
                    client.overviews().invalidate(requestWorld, requestDimension);
                    uploadBatchLimit = nextUploadBatchLimit(uploadBatchLimit, sentBatch.size(), 200);
                    uploadFailures = 0;
                    uploadBackoffUntil = 0L;
                    client.clearError();
                });
            } catch (RuntimeException e) {
                callbackExecutor.execute(() -> {
                    if (!isCurrent(expectedSession, expectedGeneration)) {
                        return;
                    }
                    uploadInFlight = false;
                    long nowMillis = clock.getAsLong();
                    handleUploadFailure(sentBatch, errorMessage(e, "Chunk upload failed."), statusOf(e), nowMillis);
                });
            }
        });
    }

    private void handleUploadFailure(List<UploadEntry> batch, String message, int status, long nowMillis) {
        uploadFailures++;
        if (status == 413) {
            if (batch.size() <= 1) {
                uploadBatchLimit = 1;
                message = "Map server rejected a single chunk as too large (HTTP 413).";
            } else {
                uploadBatchLimit = nextUploadBatchLimit(uploadBatchLimit, batch.size(), 413);
                message = message + " Retrying with batches of at most " + uploadBatchLimit + " chunks.";
            }
        }
        long delay = backoffMillis(uploadFailures, status);
        uploadBackoffUntil = nowMillis + delay;
        for (UploadEntry entry : batch) {
            TrackedChunk tc = entry.chunk();
            tc.uploading = false;
            TrackedChunk current = tracked.get(entry.key());
            if (current == tc) {
                tc.queued = false;
                tc.uploadAttempts++;
                tc.retryNotBeforeMillis = nowMillis + delay;
                tc.nextCheckAtMillis = tc.retryNotBeforeMillis;
            }
        }
        client.reportError(message);
    }

    private boolean uploadAllowed(long expectedSession, long expectedGeneration) {
        return session == expectedSession
                && client.generation() == expectedGeneration
                && client.api() != null
                && client.config().uploadEnabled;
    }

    private void releaseSkippedUpload(List<UploadEntry> batch, long expectedSession, long expectedGeneration) {
        if (!isCurrent(expectedSession, expectedGeneration)) {
            // The session reset already cleared these flags and the queue.
            return;
        }
        uploadInFlight = false;
        for (UploadEntry entry : batch) {
            TrackedChunk tc = entry.chunk();
            tc.uploading = false;
            TrackedChunk current = tracked.get(entry.key());
            if (current == tc && !tc.queued) {
                tc.queued = true;
                uploadQueue.add(entry.key());
            }
        }
        nextUploadAt = clock.getAsLong() + UPLOAD_INTERVAL_MILLIS;
    }

    /**
     * Batch size policy: halve the batch when the server rejects it as too large (413) and
     * recover gradually after successful uploads. Exposed for unit testing.
     */
    static int nextUploadBatchLimit(int currentLimit, int failedBatchSize, int status) {
        int current = Math.max(1, Math.min(MAX_UPLOAD_BATCH, currentLimit));
        if (status == 413) {
            if (failedBatchSize <= 1) {
                return 1;
            }
            return Math.max(1, Math.min(current, failedBatchSize / 2));
        }
        return Math.min(MAX_UPLOAD_BATCH, current * 2);
    }

    private void resetCheckSchedules() {
        for (TrackedChunk tc : tracked.values()) {
            if (tc.snapshot != null && !tc.uploading) {
                tc.nextCheckAtMillis = 0L;
                tc.retryNotBeforeMillis = 0L;
            }
        }
    }

    private boolean isCurrent(long expectedSession, long expectedGeneration) {
        return session == expectedSession && client.generation() == expectedGeneration;
    }

    // ------------------------------------------------------------------ package-private test accessors

    MapApiClient.ServerChunk regionChunkForTest(int rx, int rz, int cx, int cz) {
        RegionState state = regions.get(new RegionKey(rx, rz));
        ServerChunk chunk = state == null ? null : state.chunks.get(MapMath.chunkKey(cx, cz));
        return chunk == null ? null : new MapApiClient.ServerChunk(cx, cz, chunk.updatedAt(), chunk.hash());
    }

    int uploadQueueSizeForTest() {
        return uploadQueue.size();
    }

    boolean isChunkQueuedForTest(int cx, int cz) {
        return uploadQueue.contains(MapMath.chunkKey(cx, cz));
    }

    int uploadBatchLimitForTest() {
        return uploadBatchLimit;
    }

    private static long backoffMillis(int failures, int status) {
        if (status == 401 || status == 429) {
            return 15_000L;
        }
        int shift = Math.min(Math.max(failures - 1, 0), 5);
        return Math.min(MAX_BACKOFF_MILLIS, BASE_BACKOFF_MILLIS << shift);
    }

    private static boolean isAuthOrRateLimit(Throwable error) {
        int status = statusOf(error);
        return status == 401 || status == 429;
    }

    private static int statusOf(Throwable error) {
        return error instanceof MapApiClient.ApiException apiException ? apiException.statusCode() : 0;
    }

    private static String errorMessage(Throwable error, String fallback) {
        String message = error.getMessage();
        return message == null || message.isBlank() ? fallback : message;
    }
}
