package dev.alybit.multiplayermap.client;

import dev.alybit.multiplayermap.common.Protocol;
import dev.alybit.multiplayermap.common.Validation;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.server.IntegratedServer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/**
 * Client-side coordinator: owns configuration, networking, tile textures and chunk sync.
 * Lifecycle methods ({@link #tick}, {@link #updateConfig}) run on the client thread.
 */
public final class MapClient {
    private static final Logger LOGGER = LoggerFactory.getLogger("multiplayermap");
    private static final AtomicInteger THREAD_COUNTER = new AtomicInteger();

    private final Path configPath;
    private final MapDiskCache diskCache;
    private final ExecutorService executor;
    private final TileTextureManager tiles;
    private final OverviewTextureManager overviews;
    private final ChunkSyncManager sync;
    private final AtomicLong generation = new AtomicLong();

    private volatile MapConfig config;
    private volatile MapApiClient api;
    private volatile String configError = "";
    private volatile String lastError = "";
    /** Errors from loading the dimension list; kept apart so a later success can clear them. */
    private volatile String dimensionError = "";
    /** Errors from loading the server-wide world catalog; separate from selected-world metadata. */
    private volatile String worldsError = "";
    private volatile long lastErrorAt;
    private volatile ServerInfoHolder serverInfo;
    private volatile long serverStaleAfterSeconds;
    private volatile long serverClockOffsetMs;
    /** True after a connection failure or 5xx response until the server answers again. */
    private volatile boolean serverOffline;
    /** True after the server explicitly rejects the configured credential (HTTP 401). */
    private volatile boolean authDenied;

    private ClientLevel lastLevel;
    private String currentWorldKey = "";
    private String currentDimensionKey = "";

    private record ServerInfoHolder(MapApiClient.ServerInfo info, long fetchedAtMillis) {
    }

    public MapClient(MapConfig initialConfig, Path configPath) {
        this.configPath = configPath;
        MapConfig sanitized = initialConfig.copy();
        sanitized.sanitize();
        this.config = sanitized;
        this.diskCache = configPath == null
                ? null : new MapDiskCache(configPath.toAbsolutePath().resolveSibling("multiplayermap-cache"));
        this.executor = Executors.newFixedThreadPool(4, runnable -> {
            Thread thread = new Thread(runnable, "multiplayermap-net-" + THREAD_COUNTER.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        });
        this.tiles = new TileTextureManager(this);
        this.overviews = new OverviewTextureManager(this);
        this.sync = new ChunkSyncManager(this);
        rebuildApi();
    }

    // ------------------------------------------------------------------ accessors

    public MapConfig config() {
        return config;
    }

    public MapApiClient api() {
        return api;
    }

    public ExecutorService executor() {
        return executor;
    }

    public long generation() {
        return generation.get();
    }

    public TileTextureManager tiles() {
        return tiles;
    }

    public OverviewTextureManager overviews() {
        return overviews;
    }

    public ChunkSyncManager sync() {
        return sync;
    }

    public String currentWorldKey() {
        return currentWorldKey;
    }

    public String currentDimensionKey() {
        return currentDimensionKey;
    }

    public long serverStaleAfterSeconds() {
        return serverStaleAfterSeconds;
    }

    public long serverClockOffsetMs() {
        return serverClockOffsetMs;
    }

    public MapApiClient.ServerInfo serverInfo() {
        ServerInfoHolder holder = serverInfo;
        return holder == null ? null : holder.info();
    }

    public long serverInfoAgeMillis(long nowMillis) {
        ServerInfoHolder holder = serverInfo;
        return holder == null ? Long.MAX_VALUE : nowMillis - holder.fetchedAtMillis();
    }

    public boolean isConfigured() {
        return api != null;
    }

    /** True while the configured map server is unreachable or returning a server error. */
    public boolean isMapServerOffline() {
        return api != null && serverOffline;
    }

    boolean isAuthDenied() {
        return authDenied;
    }

    /** Cache namespace bound to the current server URL and credential. */
    String cacheScope() {
        MapConfig cfg = config;
        return MapDiskCache.serverScope(cfg.normalizedServerUrl(), cfg.password);
    }

    private void handleServerStatus(long boundGeneration, int statusCode) {
        Minecraft minecraft = Minecraft.getInstance();
        if (minecraft != null) {
            minecraft.execute(() -> applyServerStatus(boundGeneration, statusCode));
        } else {
            applyServerStatus(boundGeneration, statusCode);
        }
    }

    /** Applies a reachability update only when it belongs to the active configuration. */
    void applyServerStatus(long boundGeneration, int statusCode) {
        if (generation.get() != boundGeneration) {
            return;
        }
        if (statusCode == 0 || statusCode >= 500) {
            serverOffline = true;
            return;
        }
        serverOffline = false;
        if (statusCode == 401) {
            if (!authDenied) {
                authDenied = true;
                clearAuthDeniedCache();
            }
            reportError("Incorrect map server password (HTTP 401).");
        } else if ((statusCode >= 200 && statusCode < 300) || statusCode == 304) {
            authDenied = false;
        }
    }

    /** A rejected credential must not keep showing terrain it previously cached. */
    private void clearAuthDeniedCache() {
        MapDiskCache cache = diskCache;
        String scope = cacheScope();
        if (cache != null) {
            executor.execute(() -> cache.removeScope(scope));
        }
        tiles.clear();
        overviews.clear();
    }

    MapDiskCache diskCache() {
        return diskCache;
    }

    public boolean isUploadEnabled() {
        return api != null && config.uploadEnabled;
    }

    public String configError() {
        return configError;
    }

    public String lastError() {
        if (api == null) {
            return configError;
        }
        if (!lastError.isEmpty()) {
            return lastError;
        }
        if (!dimensionError.isEmpty()) {
            return dimensionError;
        }
        return worldsError;
    }

    public long lastErrorAt() {
        return lastErrorAt;
    }

    public void reportError(String message) {
        if (message == null || message.isBlank()) {
            return;
        }
        lastError = message;
        lastErrorAt = System.currentTimeMillis();
    }

    void reportDimensionError(String message) {
        dimensionError = message == null ? "Could not load map dimensions." : message;
    }

    void clearDimensionError() {
        dimensionError = "";
    }

    void reportWorldsError(String message) {
        worldsError = message == null ? "Could not load map worlds." : message;
    }

    void clearWorldsError() {
        worldsError = "";
    }

    public void clearError() {
        lastError = "";
        lastErrorAt = 0L;
    }

    public void setServerStaleAfterSeconds(long seconds) {
        if (seconds > 0) {
            serverStaleAfterSeconds = seconds;
            ServerInfoHolder holder = serverInfo;
            if (holder != null && holder.info().staleAfterSeconds() != seconds) {
                MapApiClient.ServerInfo old = holder.info();
                serverInfo = new ServerInfoHolder(new MapApiClient.ServerInfo(
                        old.protocol(), seconds, old.tileSize(), old.chunkPixelsPerSide(),
                        old.maxChunksPerUpload(), old.version(), old.serverTime()), holder.fetchedAtMillis());
            }
        }
    }

    public void setServerClockOffset(long offsetMillis) {
        serverClockOffsetMs = offsetMillis;
    }

    public void setServerInfo(MapApiClient.ServerInfo info, long nowMillis) {
        serverInfo = new ServerInfoHolder(info, nowMillis);
        serverStaleAfterSeconds = info.staleAfterSeconds();
    }

    public long effectiveRefreshMillis() {
        long configured = Math.max(1, config.refreshIntervalMinutes) * 60_000L;
        long staleAfter = serverStaleAfterSeconds;
        if (staleAfter > 0) {
            configured = Math.min(configured, staleAfter * 1000L);
        }
        return Math.max(1_000L, configured);
    }

    // ------------------------------------------------------------------ lifecycle

    /** Called from the end-of-client-tick event (client thread). */
    public void tick(Minecraft minecraft) {
        ClientLevel level = minecraft.level;
        if (level == null) {
            if (lastLevel != null || !currentWorldKey.isEmpty()) {
                lastLevel = null;
                currentWorldKey = "";
                currentDimensionKey = "";
                sync.onWorldChanged("", "");
            }
            return;
        }
        String world = resolveWorldKey(minecraft);
        String dimension = level.dimension().identifier().toString();
        if (level != lastLevel || !world.equals(currentWorldKey) || !dimension.equals(currentDimensionKey)) {
            lastLevel = level;
            boolean worldChanged = !world.equals(currentWorldKey);
            currentWorldKey = world;
            currentDimensionKey = dimension;
            if (worldChanged) {
                clearDimensionError();
            }
            sync.onWorldChanged(world, dimension);
        }
        sync.tick(minecraft);
    }

    /** Applies, persists and activates a new configuration (client thread). */
    public void updateConfig(MapConfig newConfig) {
        MapConfig sanitized = newConfig.copy();
        sanitized.sanitize();
        sanitized.save(configPath);
        config = sanitized;
        generation.incrementAndGet();
        serverInfo = null;
        serverStaleAfterSeconds = 0L;
        serverClockOffsetMs = 0L;
        clearError();
        clearDimensionError();
        clearWorldsError();
        rebuildApi();
        tiles.clear();
        overviews.clear();
        sync.onWorldChanged(currentWorldKey, currentDimensionKey);
    }

    /** Moves the minimap without tearing down connections or cached map tiles. */
    public void updateMinimapLayout(double anchorX, double anchorY) {
        MapConfig updated = config.copy();
        updated.minimapAnchorX = anchorX;
        updated.minimapAnchorY = anchorY;
        updated.sanitize();
        updated.save(configPath);
        config = updated;
    }

    private void rebuildApi() {
        MapConfig cfg = config;
        serverOffline = false;
        authDenied = false;
        if (!cfg.hasCredentials()) {
            api = null;
            configError = "Map server is not configured. Open Settings to enter the URL and password.";
            return;
        }
        long boundGeneration = generation.get();
        try {
            api = new MapApiClient(cfg, statusCode -> handleServerStatus(boundGeneration, statusCode));
            configError = "";
        } catch (IllegalArgumentException e) {
            api = null;
            configError = e.getMessage();
        }
    }

    /** Derives the map world ID from the connected Minecraft server or singleplayer world. */
    public String resolveWorldKey(Minecraft minecraft) {
        String override = config.worldIdOverride;
        if (override != null && !override.isEmpty() && Validation.isValidWorldId(override)) {
            return override;
        }
        ServerData server = minecraft.getCurrentServer();
        if (server != null && server.ip != null && !server.ip.isBlank()) {
            String address = server.ip.trim().toLowerCase(java.util.Locale.ROOT);
            return MapConfig.derivedWorldId(address, "server|" + address, "minecraft-server");
        }
        IntegratedServer singleplayer = minecraft.getSingleplayerServer();
        if (singleplayer != null) {
            String levelName = singleplayer.getWorldData().getLevelName();
            // Use the active level-storage save directory (not getServerDirectory(), which is the
            // game directory in Minecraft 26.4), so distinct saves in one installation differ.
            Path saveDir = singleplayer.getWorldPath(net.minecraft.world.level.storage.LevelResource.ROOT);
            String folder = saveDir != null && saveDir.getFileName() != null
                    ? saveDir.getFileName().toString()
                    : levelName;
            java.util.UUID profileId = minecraft.getUser() == null ? null : minecraft.getUser().getProfileId();
            return MapConfig.singleplayerWorldId(profileId, folder);
        }
        return currentWorldKey.isEmpty() ? "minecraft-server" : currentWorldKey;
    }

    /** Asynchronously loads dimensions known to the map server for the current world. */
    public void requestDimensions(Consumer<List<MapApiClient.MetaDimension>> callback) {
        requestDimensions(currentWorldKey, callback);
    }

    /** Asynchronously loads dimensions known to the map server for a specific world. */
    public void requestDimensions(String world, Consumer<List<MapApiClient.MetaDimension>> callback) {
        MapApiClient client = api;
        long gen = generation.get();
        if (client == null || world == null || world.isEmpty()) {
            callback.accept(List.of());
            return;
        }
        Minecraft minecraft = Minecraft.getInstance();
        executor.execute(() -> {
            List<MapApiClient.MetaDimension> dimensions;
            try {
                dimensions = client.meta(world).dimensions();
            } catch (RuntimeException e) {
                dimensions = List.of();
                String message = e.getMessage() == null ? "Could not load map dimensions." : e.getMessage();
                minecraft.execute(() -> {
                    if (generation.get() == gen) {
                        reportDimensionError(message);
                    }
                });
                return;
            }
            List<MapApiClient.MetaDimension> result = dimensions;
            minecraft.execute(() -> {
                if (generation.get() == gen) {
                    // A successful metadata refresh clears only the metadata error, not an
                    // unrelated upload or tile error banner.
                    clearDimensionError();
                    callback.accept(result);
                }
            });
        });
    }

    /** Asynchronously loads every world known to the map server (for the world picker). */
    public void requestWorlds(Consumer<List<MapApiClient.WorldSummary>> callback) {
        requestWorlds(callback, null);
    }

    /**
     * Asynchronously loads every world known to the map server. Success invokes
     * {@code onSuccess}; failure invokes {@code onFailure} with a displayable message (if
     * non-null). Only the worlds error is cleared on success, never a dimensions error.
     */
    public void requestWorlds(Consumer<List<MapApiClient.WorldSummary>> onSuccess, Consumer<String> onFailure) {
        MapApiClient client = api;
        long gen = generation.get();
        if (client == null) {
            onSuccess.accept(List.of());
            return;
        }
        Minecraft minecraft = Minecraft.getInstance();
        executor.execute(() -> {
            List<MapApiClient.WorldSummary> worlds;
            try {
                worlds = client.worlds().worlds();
            } catch (RuntimeException e) {
                String message = e.getMessage() == null ? "Could not load map worlds." : e.getMessage();
                minecraft.execute(() -> {
                    if (generation.get() == gen) {
                        reportWorldsError(message);
                        if (onFailure != null) {
                            onFailure.accept(message);
                        }
                    }
                });
                return;
            }
            List<MapApiClient.WorldSummary> result = worlds;
            minecraft.execute(() -> {
                if (generation.get() == gen) {
                    clearWorldsError();
                    onSuccess.accept(result);
                }
            });
        });
    }

    /** Tests a candidate configuration without saving it. Callback runs on the client thread. */
    public void testConnection(MapConfig candidate, BiConsumer<Boolean, String> callback) {
        MapConfig copy = candidate.copy();
        copy.sanitize();
        Minecraft minecraft = Minecraft.getInstance();
        executor.execute(() -> {
            try {
                MapApiClient client = new MapApiClient(copy);
                MapApiClient.ServerInfo info = client.info();
                if (info.protocol() != Protocol.VERSION) {
                    throw new MapApiClient.ApiException("Map server uses protocol " + info.protocol()
                            + " but this mod needs protocol " + Protocol.VERSION + ".", 0);
                }
                String message = "Connected to map server v" + info.version()
                        + " · stale after " + humanDuration(info.staleAfterSeconds());
                minecraft.execute(() -> callback.accept(true, message));
            } catch (RuntimeException e) {
                String message = e.getMessage() == null ? "Connection failed." : e.getMessage();
                if (!(e instanceof MapApiClient.ApiException) && !(e instanceof IllegalArgumentException)) {
                    LOGGER.debug("Connection test failed", e);
                }
                minecraft.execute(() -> callback.accept(false, message));
            }
        });
    }

    public static String humanDuration(long seconds) {
        if (seconds <= 0) {
            return "0 min";
        }
        if (seconds % 3600 == 0) {
            long hours = seconds / 3600;
            return hours + (hours == 1 ? " hour" : " hours");
        }
        if (seconds % 60 == 0) {
            return (seconds / 60) + " min";
        }
        return seconds + " s";
    }
}
