package dev.alybit.multiplayermap.client;

import dev.alybit.multiplayermap.common.Protocol;
import net.minecraft.resources.Identifier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.Executor;
import java.util.function.LongSupplier;

/**
 * Downloads and caches the server-rendered overview image for a world/dimension. The fullscreen
 * map uses it when zoomed far enough out that requesting every visible region tile would exceed
 * the normal request budget. All state is owned by the client thread; HTTP work runs on the
 * shared background executor and results are posted back.
 */
public final class OverviewTextureManager {
    private static final Logger LOGGER = LoggerFactory.getLogger("multiplayermap");
    private static final int MAX_ENTRIES = 8;
    private static final int MAX_DIMENSION = 512;
    private static final long REVALIDATE_MILLIS = 15_000L;
    private static final long ERROR_RETRY_BASE_MILLIS = 3_000L;
    private static final long ERROR_RETRY_MAX_MILLIS = 60_000L;
    private static final long MISSING_RETRY_MILLIS = 15_000L;
    private static final byte[] PNG_SIGNATURE = {
            (byte) 0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a
    };

    public record OverviewKey(String world, String dimension) {
    }

    public record OverviewTexture(Identifier textureId, long minX, long minZ, long maxX, long maxZ) {
    }

    /** Downloads an overview; injectable so state transitions can be tested without a server. */
    interface OverviewFetcher {
        MapApiClient.OverviewResult fetch(OverviewKey key, String etag);
    }

    private enum State {
        PENDING,
        LOADED,
        ERROR
    }

    private static final class Entry {
        final OverviewKey key;
        State state = State.PENDING;
        Identifier textureId;
        String etag;
        long minX;
        long minZ;
        long maxX;
        long maxZ;
        boolean inFlight;
        boolean loadingFromDisk;
        boolean diskChecked;
        boolean refreshRequested;
        boolean verified;
        String serverScope = "";
        long lastUsed;
        long lastVerified;
        long nextAttemptAt;
        int failures;

        Entry(OverviewKey key) {
            this.key = key;
        }
    }

    private final MapClient client;
    private final LinkedHashMap<OverviewKey, Entry> entries = new LinkedHashMap<>();
    private final Executor workExecutor;
    private final Executor callbackExecutor;
    private final LongSupplier clock;
    private final OverviewFetcher fetcher;
    private final TileTextureManager.TileFactory textures;
    private final MapDiskCache diskCache;

    public OverviewTextureManager(MapClient client) {
        this(client, client.executor(), task -> net.minecraft.client.Minecraft.getInstance().execute(task),
                System::currentTimeMillis, null, TileTextureManager.minecraftTextureFactory(),
                client.diskCache());
    }

    OverviewTextureManager(MapClient client, Executor workExecutor, Executor callbackExecutor,
                           LongSupplier clock, OverviewFetcher fetcher,
                           TileTextureManager.TileFactory textures) {
        this(client, workExecutor, callbackExecutor, clock, fetcher, textures, null);
    }

    OverviewTextureManager(MapClient client, Executor workExecutor, Executor callbackExecutor,
                           LongSupplier clock, OverviewFetcher fetcher,
                           TileTextureManager.TileFactory textures, MapDiskCache diskCache) {
        this.client = client;
        this.workExecutor = workExecutor;
        this.callbackExecutor = callbackExecutor;
        this.clock = clock;
        this.fetcher = fetcher;
        this.textures = textures;
        this.diskCache = diskCache;
    }

    /**
     * Returns the cached overview texture for a world/dimension, scheduling a download or
     * revalidation when needed. Must be called on the client thread.
     *
     * @return overview texture and bounds, or {@code null} while unavailable/loading
     */
    public OverviewTexture textureFor(String world, String dimension, long nowMillis) {
        if (world == null || world.isEmpty() || dimension == null || dimension.isEmpty()) {
            return null;
        }
        OverviewKey key = new OverviewKey(world, dimension);
        Entry entry = entries.get(key);
        if (entry == null) {
            if (!ensureAdmissionSlot(nowMillis)) {
                return null;
            }
            entry = new Entry(key);
            entry.serverScope = client.cacheScope();
            entry.lastUsed = nowMillis;
            entries.put(key, entry);
        }
        entry.lastUsed = nowMillis;

        if (entry.state == State.LOADED) {
            if (!entry.inFlight && nowMillis >= entry.nextAttemptAt
                    && nowMillis - entry.lastVerified >= REVALIDATE_MILLIS) {
                startFetch(entry, entry.etag, nowMillis);
            }
            return new OverviewTexture(entry.textureId, entry.minX, entry.minZ, entry.maxX, entry.maxZ);
        }

        if (diskCache != null && !entry.diskChecked && !entry.loadingFromDisk) {
            entry.diskChecked = true;
            startDiskLoad(entry);
            return null;
        }

        if (!entry.inFlight && !entry.loadingFromDisk && nowMillis >= entry.nextAttemptAt) {
            startFetch(entry, null, nowMillis);
        }
        return null;
    }

    /** True when the overview is showing a cached copy whose freshness has not been verified. */
    boolean isStale(String world, String dimension) {
        Entry entry = entries.get(new OverviewKey(world, dimension));
        return entry != null && entry.state == State.LOADED && !entry.verified;
    }

    /** Forces loaded overviews to be revalidated on their next use (Refresh button). */
    public void markAllForRefresh() {
        for (Entry entry : entries.values()) {
            entry.lastVerified = 0L;
            entry.nextAttemptAt = 0L;
            if (entry.inFlight) {
                entry.refreshRequested = true;
            }
        }
    }

    /**
     * Marks an overview stale after chunks were uploaded. The existing overview stays visible
     * while a replacement downloads, so switching to far zoom does not blank the map.
     * Client thread only.
     */
    public void invalidate(String world, String dimension) {
        Entry entry = entries.get(new OverviewKey(world, dimension));
        if (entry == null) {
            return;
        }
        entry.lastVerified = 0L;
        entry.nextAttemptAt = 0L;
        if (entry.inFlight) {
            entry.refreshRequested = true;
        }
    }

    /** Releases every overview texture. Called on the client thread when config/server changes. */
    public void clear() {
        for (Entry entry : entries.values()) {
            release(entry);
        }
        entries.clear();
    }

    private void release(Entry entry) {
        if (entry.textureId != null) {
            textures.release(entry.textureId);
            entry.textureId = null;
        }
    }

    private void startDiskLoad(Entry entry) {
        MapDiskCache cache = diskCache;
        if (cache == null) {
            return;
        }
        long generation = client.generation();
        entry.loadingFromDisk = true;
        OverviewKey key = entry.key;
        String scope = entry.serverScope;
        workExecutor.execute(() -> {
            MapDiskCache.CachedOverview cached = null;
            try {
                cached = cache.loadOverview(scope, key);
                if (cached != null) {
                    validateOverviewResult(new MapApiClient.OverviewResult(
                            200, cached.png(), cached.etag(), cached.width(), cached.height(),
                            cached.minX(), cached.minZ(), cached.maxX(), cached.maxZ()));
                }
            } catch (RuntimeException e) {
                cached = null;
                LOGGER.debug("Ignoring invalid cached overview for {}: {}", key, e.getMessage());
            }
            MapDiskCache.CachedOverview result = cached;
            callbackExecutor.execute(() -> applyDiskResult(key, entry, generation, result));
        });
    }

    private void applyDiskResult(OverviewKey key, Entry entry, long generation,
                                 MapDiskCache.CachedOverview cached) {
        if (client.generation() != generation || entries.get(key) != entry) {
            return;
        }
        entry.loadingFromDisk = false;
        long now = clock.getAsLong();
        if (cached == null) {
            if (!entry.inFlight && now >= entry.nextAttemptAt) {
                startFetch(entry, null, now);
            }
            return;
        }
        Identifier identifier;
        try {
            identifier = textures.create(cached.png());
        } catch (RuntimeException e) {
            LOGGER.warn("Could not create cached overview texture for {}", key, e);
            if (!entry.inFlight && now >= entry.nextAttemptAt) {
                startFetch(entry, null, now);
            }
            return;
        }
        entry.textureId = identifier;
        entry.etag = cached.etag();
        entry.minX = cached.minX();
        entry.minZ = cached.minZ();
        entry.maxX = cached.maxX();
        entry.maxZ = cached.maxZ();
        entry.state = State.LOADED;
        entry.verified = false;
        entry.lastVerified = 0L;
        entry.nextAttemptAt = 0L;
        entry.failures = 0;
        entry.refreshRequested = false;
    }

    private void startFetch(Entry entry, String etag, long nowMillis) {
        MapApiClient api = client.api();
        if (fetcher == null && api == null) {
            return;
        }
        long generation = client.generation();
        entry.inFlight = true;
        OverviewKey key = entry.key;
        String scope = entry.serverScope;
        MapDiskCache cache = diskCache;
        OverviewFetcher fetch = fetcher != null
                ? fetcher
                : (overviewKey, overviewEtag) -> api.fetchOverview(
                        overviewKey.world(), overviewKey.dimension(), overviewEtag);
        workExecutor.execute(() -> {
            try {
                MapApiClient.OverviewResult result = fetch.fetch(key, etag);
                validateOverviewResult(result);
                if (cache != null && result.status() == 200 && client.generation() == generation) {
                    cache.storeOverview(scope, key, result.png(), result.etag(),
                            result.width(), result.height(),
                            result.minX(), result.minZ(), result.maxX(), result.maxZ());
                }
                callbackExecutor.execute(() -> applyResult(key, entry, generation, result));
            } catch (RuntimeException e) {
                String message = e instanceof MapApiClient.ApiException
                        ? e.getMessage() : "Map overview download failed.";
                if (!(e instanceof MapApiClient.ApiException)) {
                    LOGGER.debug("Overview request failed for {}", key, e);
                }
                callbackExecutor.execute(() -> applyFailure(key, entry, generation, message, e));
            } catch (Throwable t) {
                LOGGER.error("Unexpected overview download error for {}", key, t);
                callbackExecutor.execute(() -> applyFailure(
                        key, entry, generation, "Map overview download failed.", t));
            }
        });
    }

    private void applyResult(OverviewKey key, Entry entry, long generation,
                             MapApiClient.OverviewResult result) {
        if (client.generation() != generation || entries.get(key) != entry) {
            return;
        }
        long now = clock.getAsLong();
        entry.inFlight = false;
        if (result.status() == 304) {
            if (entry.state == State.LOADED) {
                if (result.etag() != null) {
                    entry.etag = result.etag();
                }
                entry.verified = true;
                entry.lastVerified = entry.refreshRequested ? 0L : now;
                entry.nextAttemptAt = 0L;
                entry.failures = 0;
                client.clearError();
            } else {
                entry.etag = null;
                entry.nextAttemptAt = 0L;
            }
            entry.refreshRequested = false;
            return;
        }

        Identifier identifier;
        try {
            identifier = textures.create(result.png());
        } catch (RuntimeException e) {
            LOGGER.warn("Could not create overview texture for {}", key, e);
            entry.refreshRequested = false;
            entry.failures++;
            entry.nextAttemptAt = now + retryDelay(entry.failures);
            if (entry.state != State.LOADED) {
                entry.state = State.ERROR;
            }
            entry.verified = false;
            client.reportError("Could not load map overview image from server.");
            return;
        }

        Identifier old = entry.textureId;
        entry.textureId = identifier;
        entry.etag = result.etag();
        entry.minX = result.minX();
        entry.minZ = result.minZ();
        entry.maxX = result.maxX();
        entry.maxZ = result.maxZ();
        entry.state = State.LOADED;
        entry.verified = true;
        entry.lastVerified = entry.refreshRequested ? 0L : now;
        entry.nextAttemptAt = 0L;
        entry.failures = 0;
        entry.refreshRequested = false;
        if (old != null) {
            textures.release(old);
        }
        client.clearError();
        evictIfNeeded();
    }

    private void applyFailure(OverviewKey key, Entry entry, long generation, String message, Throwable cause) {
        if (client.generation() != generation || entries.get(key) != entry) {
            return;
        }
        long now = clock.getAsLong();
        entry.inFlight = false;
        entry.refreshRequested = false;
        entry.failures++;
        int status = cause instanceof MapApiClient.ApiException apiException ? apiException.statusCode() : 0;
        if (status == 404) {
            // A dimension with no explored chunks has no overview (and older servers may not
            // expose the endpoint). Treat that as an empty state, not a user-facing error.
            entry.nextAttemptAt = now + MISSING_RETRY_MILLIS;
            if (entry.state != State.LOADED) {
                entry.state = State.ERROR;
            }
            entry.verified = false;
            evictIfNeeded();
            return;
        }
        entry.nextAttemptAt = now + (status == 401 || status == 429
                ? 15_000L : retryDelay(entry.failures));
        if (entry.state != State.LOADED) {
            entry.state = State.ERROR;
        }
        entry.verified = false;
        evictIfNeeded();
        client.reportError(message);
    }

    private static long retryDelay(int failures) {
        int shift = Math.min(Math.max(failures - 1, 0), 5);
        return Math.min(ERROR_RETRY_MAX_MILLIS, ERROR_RETRY_BASE_MILLIS << shift);
    }

    private boolean ensureAdmissionSlot(long nowMillis) {
        if (entries.size() < MAX_ENTRIES) {
            return true;
        }
        evictUntil(MAX_ENTRIES - 1, nowMillis);
        return entries.size() < MAX_ENTRIES;
    }

    private void evictIfNeeded() {
        evictUntil(MAX_ENTRIES, Long.MAX_VALUE);
    }

    private void evictUntil(int targetSize, long protectedFrom) {
        while (entries.size() > targetSize) {
            Entry victim = null;
            for (Entry candidate : entries.values()) {
                if (candidate.inFlight) {
                    continue;
                }
                if (candidate.lastUsed >= protectedFrom) {
                    continue;
                }
                if (victim == null || candidate.lastUsed < victim.lastUsed) {
                    victim = candidate;
                }
            }
            if (victim == null) {
                return;
            }
            entries.remove(victim.key);
            release(victim);
        }
    }

    /** Package-private test accessor: number of entries currently retained by the cache. */
    int cachedEntryCount() {
        return entries.size();
    }

    private static void validateOverviewResult(MapApiClient.OverviewResult result) {
        if (result.status() != 200 && result.status() != 304) {
            throw new MapApiClient.ApiException("Invalid response from map server.", result.status());
        }
        if (result.width() < 1 || result.height() < 1
                || result.width() > MAX_DIMENSION || result.height() > MAX_DIMENSION) {
            throw new MapApiClient.ApiException("Map server returned an overview with unexpected dimensions.", 200);
        }
        long minAllowed = -Protocol.MAX_WORLD_BORDER_BLOCKS;
        long maxAllowed = Protocol.MAX_WORLD_BORDER_BLOCKS + Protocol.CHUNK_BLOCKS;
        if (result.minX() >= result.maxX() || result.minZ() >= result.maxZ()
                || result.minX() < minAllowed || result.maxX() > maxAllowed
                || result.minZ() < minAllowed || result.maxZ() > maxAllowed) {
            throw new MapApiClient.ApiException("Invalid response from map server.", 200);
        }
        if (result.status() == 200) {
            validateOverviewPng(result.png(), result.width(), result.height());
        }
    }

    /** Checks the PNG signature/IHDR dimensions and fully decodes the overview before use. */
    static void validateOverviewPng(byte[] png, int expectedWidth, int expectedHeight) {
        if (png == null || png.length < 33) {
            throw new MapApiClient.ApiException("Map server returned an invalid overview image.", 200);
        }
        for (int i = 0; i < PNG_SIGNATURE.length; i++) {
            if (png[i] != PNG_SIGNATURE[i]) {
                throw new MapApiClient.ApiException("Map server returned an invalid overview image.", 200);
            }
        }
        if (png[12] != 'I' || png[13] != 'H' || png[14] != 'D' || png[15] != 'R') {
            throw new MapApiClient.ApiException("Map server returned an invalid overview image.", 200);
        }
        int width = readIntBigEndian(png, 16);
        int height = readIntBigEndian(png, 20);
        if (width != expectedWidth || height != expectedHeight) {
            throw new MapApiClient.ApiException("Map server returned an overview with unexpected dimensions.", 200);
        }
        BufferedImage image;
        try (InputStream in = new ByteArrayInputStream(png)) {
            image = ImageIO.read(in);
        } catch (IOException | RuntimeException e) {
            throw new MapApiClient.ApiException("Map server returned an invalid overview image.", 200);
        }
        if (image == null || image.getWidth() != width || image.getHeight() != height) {
            throw new MapApiClient.ApiException("Map server returned an invalid overview image.", 200);
        }
    }

    private static int readIntBigEndian(byte[] data, int offset) {
        return ((data[offset] & 0xff) << 24)
                | ((data[offset + 1] & 0xff) << 16)
                | ((data[offset + 2] & 0xff) << 8)
                | (data[offset + 3] & 0xff);
    }
}
