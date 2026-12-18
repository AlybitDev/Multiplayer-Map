package dev.alybit.multiplayermap.client;

import dev.alybit.multiplayermap.common.Protocol;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.texture.Base64TextureProvider2d;
import net.minecraft.client.renderer.texture.TextureManager;
import net.minecraft.resources.Identifier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Base64;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.LongSupplier;

/**
 * Downloads map tiles and turns them into GPU textures. All state is owned by the client
 * thread; HTTP work runs on the shared background executor and results are posted back.
 */
public final class TileTextureManager {
    private static final Logger LOGGER = LoggerFactory.getLogger("multiplayermap");
    /** Large enough for a fullscreen map at minimum zoom on typical displays. */
    private static final int MAX_ENTRIES = 320;
    private static final long REVALIDATE_MILLIS = 15_000L;
    private static final long ERROR_RETRY_BASE_MILLIS = 3_000L;
    private static final long ERROR_RETRY_MAX_MILLIS = 60_000L;
    private static final byte[] PNG_SIGNATURE = {
            (byte) 0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a
    };

    public record TileKey(String world, String dimension, int rx, int rz) {
    }

    /** Downloads a tile; injectable so state transitions can be tested without a server. */
    interface TileFetcher {
        MapApiClient.TileResult fetch(TileKey key, String etag);
    }

    /** Creates and releases GPU textures; injectable so tests avoid the game client. */
    interface TileFactory {
        Identifier create(byte[] png);

        void release(Identifier identifier);
    }

    /** Shared across tile and overview factories so registrations can never collide. */
    private static final AtomicInteger NEXT_TEXTURE_ID = new AtomicInteger();

    static Identifier nextTextureId() {
        return Identifier.fromNamespaceAndPath(MultiplayerMapClient.MOD_ID,
                "tile/" + NEXT_TEXTURE_ID.incrementAndGet());
    }

    private static final class MinecraftTileFactory implements TileFactory {
        @Override
        public Identifier create(byte[] png) {
            TextureManager textureManager = Minecraft.getInstance().getTextureManager();
            Identifier identifier = nextTextureId();
            try {
                String base64 = Base64.getEncoder().encodeToString(png);
                textureManager.registerProvider(identifier, new Base64TextureProvider2d(base64));
                // Force immediate upload on the client thread so bad PNGs fail here, not during rendering.
                textureManager.getTexture(identifier);
                return identifier;
            } catch (RuntimeException e) {
                textureManager.release(identifier);
                throw e;
            }
        }

        @Override
        public void release(Identifier identifier) {
            Minecraft.getInstance().getTextureManager().release(identifier);
        }
    }

    private enum State {
        PENDING,
        LOADED,
        ERROR
    }

    private static final class Entry {
        final TileKey key;
        State state = State.PENDING;
        Identifier textureId;
        String etag;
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

        Entry(TileKey key) {
            this.key = key;
        }
    }

    private final MapClient client;
    private final LinkedHashMap<TileKey, Entry> entries = new LinkedHashMap<>();
    private final Executor workExecutor;
    private final Executor callbackExecutor;
    private final LongSupplier clock;
    private final TileFetcher fetcher;
    private final TileFactory textures;
    private final MapDiskCache diskCache;

    public TileTextureManager(MapClient client) {
        this(client, client.executor(), task -> Minecraft.getInstance().execute(task),
                System::currentTimeMillis, null, minecraftTextureFactory(), client.diskCache());
    }

    /** Shared GPU texture creation/release used by tile and overview texture caches. */
    static TileFactory minecraftTextureFactory() {
        return new MinecraftTileFactory();
    }

    TileTextureManager(MapClient client, Executor workExecutor, Executor callbackExecutor,
                       LongSupplier clock, TileFetcher fetcher, TileFactory textures) {
        this(client, workExecutor, callbackExecutor, clock, fetcher, textures, null);
    }

    TileTextureManager(MapClient client, Executor workExecutor, Executor callbackExecutor,
                       LongSupplier clock, TileFetcher fetcher, TileFactory textures,
                       MapDiskCache diskCache) {
        this.client = client;
        this.workExecutor = workExecutor;
        this.callbackExecutor = callbackExecutor;
        this.clock = clock;
        this.fetcher = fetcher;
        this.textures = textures;
        this.diskCache = diskCache;
    }

    /**
     * Returns the texture for a tile, scheduling a download/revalidation when needed.
     * Must be called on the client thread.
     *
     * @return texture identifier, or {@code null} while the first copy is still loading
     */
    public Identifier textureFor(TileKey key, long nowMillis) {
        Entry entry = entries.get(key);
        if (entry == null) {
            // Admit only when the cache has room (or an older settled entry can be evicted). If
            // every slot is busy with an in-flight request, defer this key to a later frame instead
            // of creating an entry that eviction could immediately drop or bypassing the limit.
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
            return entry.textureId;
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

    /** True when the tile is showing a cached copy whose freshness has not been verified. */
    boolean isStale(TileKey key) {
        Entry entry = entries.get(key);
        return entry != null && entry.state == State.LOADED && !entry.verified;
    }

    /** Forces loaded tiles to be revalidated on their next use (Refresh button). */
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
     * Marks tiles for regions that just received new chunk data as stale. Existing textures
     * stay visible (and are returned by {@link #textureFor}) while a fresh copy is fetched;
     * the replacement swaps in atomically when the response arrives. This avoids blanking the
     * minimap/visible region every time newly explored chunks are uploaded.
     * Client thread only.
     */
    public void invalidateRegions(String world, String dimension, Collection<int[]> regions) {
        for (int[] region : regions) {
            TileKey key = new TileKey(world, dimension, region[0], region[1]);
            Entry entry = entries.get(key);
            if (entry == null) {
                continue;
            }
            entry.lastVerified = 0L;
            entry.nextAttemptAt = 0L;
            if (entry.inFlight) {
                // The in-flight response may predate the upload acknowledgment: fetch once more
                // after it lands, keeping whatever texture is visible in the meantime.
                entry.refreshRequested = true;
            }
        }
    }

    /** Releases every texture. Called on the client thread when config or server changes. */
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
        TileKey key = entry.key;
        String scope = entry.serverScope;
        workExecutor.execute(() -> {
            MapDiskCache.CachedTile cached = null;
            try {
                cached = cache.loadTile(scope, key);
                if (cached != null) {
                    validateTilePng(cached.png());
                    validateTileImage(cached.png());
                }
            } catch (RuntimeException e) {
                cached = null;
                LOGGER.debug("Ignoring invalid cached tile for {}: {}", key, e.getMessage());
            }
            MapDiskCache.CachedTile result = cached;
            callbackExecutor.execute(() -> applyDiskResult(key, entry, generation, result));
        });
    }

    private void applyDiskResult(TileKey key, Entry entry, long generation,
                                 MapDiskCache.CachedTile cached) {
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
            LOGGER.warn("Could not create cached tile texture for {}", key, e);
            if (!entry.inFlight && now >= entry.nextAttemptAt) {
                startFetch(entry, null, now);
            }
            return;
        }
        entry.textureId = identifier;
        entry.etag = cached.etag();
        entry.state = State.LOADED;
        entry.verified = false;
        // Cached tiles stay visible offline but are unverified until the server answers.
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
        TileKey key = entry.key;
        String scope = entry.serverScope;
        MapDiskCache cache = diskCache;
        TileFetcher fetch = fetcher != null
                ? fetcher
                : (tileKey, tileEtag) -> api.fetchTile(tileKey.world(), tileKey.dimension(),
                        tileKey.rx(), tileKey.rz(), tileEtag);
        workExecutor.execute(() -> {
            try {
                MapApiClient.TileResult result = fetch.fetch(key, etag);
                if (result.status() == 200) {
                    validateTilePng(result.png());
                    // Decode fully on the worker thread before this tile can replace a known-good
                    // texture: TextureManager.getTexture() falls back to a missing texture instead
                    // of throwing, so a header-only check is not enough.
                    validateTileImage(result.png());
                    if (cache != null && client.generation() == generation) {
                        cache.storeTile(scope, key, result.png(), result.etag());
                    }
                }
                callbackExecutor.execute(() -> applyResult(key, entry, generation, result));
            } catch (RuntimeException e) {
                String message = e instanceof MapApiClient.ApiException
                        ? e.getMessage() : "Map tile download failed.";
                if (!(e instanceof MapApiClient.ApiException)) {
                    LOGGER.debug("Tile request failed for {}", key, e);
                }
                callbackExecutor.execute(() -> applyFailure(key, entry, generation, message, e));
            } catch (Throwable t) {
                LOGGER.error("Unexpected tile download error for {}", key, t);
                callbackExecutor.execute(() -> applyFailure(key, entry, generation, "Map tile download failed.", t));
            }
        });
    }

    private void applyResult(TileKey key, Entry entry, long generation, MapApiClient.TileResult result) {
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
            LOGGER.warn("Could not create tile texture for {}", key, e);
            entry.failures++;
            entry.nextAttemptAt = now + retryDelay(entry.failures);
            if (entry.state != State.LOADED) {
                entry.state = State.ERROR;
            }
            entry.verified = false;
            client.reportError("Could not load map tile image from server.");
            return;
        }

        Identifier old = entry.textureId;
        entry.textureId = identifier;
        entry.etag = result.etag();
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

    private void applyFailure(TileKey key, Entry entry, long generation, String message, Throwable cause) {
        if (client.generation() != generation || entries.get(key) != entry) {
            return;
        }
        long now = clock.getAsLong();
        entry.inFlight = false;
        entry.refreshRequested = false;
        entry.failures++;
        int status = cause instanceof MapApiClient.ApiException apiException ? apiException.statusCode() : 0;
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
        // Never evict entries already touched in this frame: MapScreen/MinimapRenderer may still
        // blit their textures later in the same pass. Excess keys wait for a later frame instead
        // of thrashing the cache.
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

    /** Checks the PNG signature and IHDR dimensions before handing bytes to NativeImage. */
    static void validateTilePng(byte[] png) {
        if (png == null || png.length < 33) {
            throw new MapApiClient.ApiException("Map server returned an invalid tile image.", 200);
        }
        for (int i = 0; i < PNG_SIGNATURE.length; i++) {
            if (png[i] != PNG_SIGNATURE[i]) {
                throw new MapApiClient.ApiException("Map server returned an invalid tile image.", 200);
            }
        }
        if (png[12] != 'I' || png[13] != 'H' || png[14] != 'D' || png[15] != 'R') {
            throw new MapApiClient.ApiException("Map server returned an invalid tile image.", 200);
        }
        int width = readIntBigEndian(png, 16);
        int height = readIntBigEndian(png, 20);
        if (width != Protocol.TILE_PIXELS || height != Protocol.TILE_PIXELS) {
            throw new MapApiClient.ApiException("Map server returned a tile with unexpected dimensions.", 200);
        }
    }

    /** Fully decodes the PNG so malformed data is rejected before a tile texture is replaced. */
    static void validateTileImage(byte[] png) {
        BufferedImage image;
        try (InputStream in = new ByteArrayInputStream(png)) {
            image = ImageIO.read(in);
        } catch (IOException | RuntimeException e) {
            throw new MapApiClient.ApiException("Map server returned an invalid tile image.", 200);
        }
        if (image == null || image.getWidth() != Protocol.TILE_PIXELS || image.getHeight() != Protocol.TILE_PIXELS) {
            throw new MapApiClient.ApiException("Map server returned an invalid tile image.", 200);
        }
    }

    private static int readIntBigEndian(byte[] data, int offset) {
        return ((data[offset] & 0xff) << 24)
                | ((data[offset + 1] & 0xff) << 16)
                | ((data[offset + 2] & 0xff) << 8)
                | (data[offset + 3] & 0xff);
    }

}
