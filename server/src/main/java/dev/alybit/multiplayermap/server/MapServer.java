package dev.alybit.multiplayermap.server;

import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.time.Clock;
import java.util.Properties;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Owns the HTTP listener and services. Binding happens in the constructor so callers can
 * discover the actual port when configured with port 0.
 */
public final class MapServer implements AutoCloseable {
    private final ServerConfig config;
    private final HttpServer httpServer;
    private final ExecutorService executor;
    private final RegionStore store;
    private final TileService tileService;
    private final OverviewService overviewService;
    private final String version;

    public MapServer(ServerConfig config) throws IOException {
        this(config, Clock.systemUTC());
    }

    public MapServer(ServerConfig config, Clock clock) throws IOException {
        this.config = config;
        Files.createDirectories(config.dataDir());
        this.version = loadVersion();
        this.store = new RegionStore(config.dataDir(), config.regionCacheSize());
        this.tileService = new TileService(store, config.tileCacheSize());
        this.overviewService = new OverviewService(store, 16);
        AuthService auth = new AuthService(config.tokenHash());
        RateLimiter rateLimiter = new RateLimiter(config.rateLimitPerMinute());

        this.httpServer = HttpServer.create(new InetSocketAddress(config.host(), config.port()), 128);
        this.httpServer.createContext("/", new MapHttpHandler(
                config, store, tileService, overviewService, auth, rateLimiter, clock, version));
        AtomicInteger threadIndex = new AtomicInteger();
        this.executor = Executors.newFixedThreadPool(config.threads(), runnable -> {
            Thread thread = new Thread(runnable, "map-http-" + threadIndex.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        });
        this.httpServer.setExecutor(executor);
    }

    public void start() {
        httpServer.start();
    }

    public int port() {
        return httpServer.getAddress().getPort();
    }

    public String version() {
        return version;
    }

    public ServerConfig config() {
        return config;
    }

    public RegionStore store() {
        return store;
    }

    public TileService tileService() {
        return tileService;
    }

    @Override
    public void close() {
        httpServer.stop(1);
        executor.shutdownNow();
    }

    private static String loadVersion() {
        try (InputStream in = MapServer.class.getResourceAsStream("/multiplayer-map-server.properties")) {
            if (in == null) {
                return "dev";
            }
            Properties properties = new Properties();
            properties.load(in);
            return properties.getProperty("version", "dev");
        } catch (IOException e) {
            return "dev";
        }
    }
}
