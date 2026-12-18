package dev.alybit.multiplayermap.client;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import dev.alybit.multiplayermap.common.AuthToken;
import dev.alybit.multiplayermap.common.MapMath;
import dev.alybit.multiplayermap.common.Protocol;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.zip.GZIPOutputStream;

/**
 * Blocking HTTP client for the map server. All methods perform network I/O and must be
 * called from a background thread, never the client render thread.
 */
public final class MapApiClient {
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(5);
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(15);
    private static final int MAX_JSON_RESPONSE_BYTES = 4 * 1024 * 1024;
    /**
     * Closes a response stream when its end-to-end deadline expires. Request timeouts stop
     * applying once headers arrive, so a stalled body otherwise pins a worker thread forever.
     */
    private static final ScheduledExecutorService BODY_WATCHDOG = Executors.newSingleThreadScheduledExecutor(runnable -> {
        Thread thread = new Thread(runnable, "multiplayermap-http-watchdog");
        thread.setDaemon(true);
        return thread;
    });

    private final HttpClient http;
    private final URI baseUri;
    private final String password;
    private final Duration requestTimeout;
    private final Consumer<Boolean> reachabilityListener;
    private final Gson gson = new Gson();

    public record ServerInfo(int protocol, long staleAfterSeconds, int tileSize, int chunkPixelsPerSide,
                             int maxChunksPerUpload, String version, long serverTime) {
    }

    public record IngestResult(int accepted, long staleAfterSeconds, long serverTime, boolean bodyReadable) {
    }

    public record TileResult(int status, byte[] png, String etag) {
    }

    public record OverviewResult(int status, byte[] png, String etag, int width, int height,
                                 long minX, long minZ, long maxX, long maxZ) {
    }

    public record ServerChunk(int x, int z, long updatedAt, String hash) {
    }

    public record RegionFreshness(int rx, int rz, Map<Long, ServerChunk> chunks) {
    }

    public record FreshnessResult(long staleAfterSeconds, long serverTime, Map<Long, RegionFreshness> regions) {
    }

    public record MetaDimension(String dimension, int chunks, int regions, long lastUpdatedAt) {
    }

    public record MetaResult(String world, List<MetaDimension> dimensions) {
    }

    public record WorldSummary(String world, List<MetaDimension> dimensions) {
    }

    public record WorldsResult(long serverTime, int total, List<WorldSummary> worlds) {
    }

    private record WorldsPage(long serverTime, int total, int offset, List<WorldSummary> worlds, boolean legacy) {
    }

    public record UploadChunk(int x, int z, byte[] pixels) {
    }

    public static final class ApiException extends RuntimeException {
        private final int statusCode;

        public ApiException(String message, int statusCode) {
            super(message);
            this.statusCode = statusCode;
        }

        public int statusCode() {
            return statusCode;
        }
    }

    public MapApiClient(MapConfig config) {
        this(config, REQUEST_TIMEOUT, null);
    }

    /** Package-private constructor wiring server reachability updates into {@link MapClient}. */
    MapApiClient(MapConfig config, Consumer<Boolean> reachabilityListener) {
        this(config, REQUEST_TIMEOUT, reachabilityListener);
    }

    /** Package-private constructor allowing tests to use a short end-to-end timeout. */
    MapApiClient(MapConfig config, Duration requestTimeout) {
        this(config, requestTimeout, null);
    }

    MapApiClient(MapConfig config, Duration requestTimeout, Consumer<Boolean> reachabilityListener) {
        if (requestTimeout == null || requestTimeout.isNegative() || requestTimeout.isZero()) {
            throw new IllegalArgumentException("requestTimeout must be positive");
        }
        String normalized = config.normalizedServerUrl();
        if (normalized.isEmpty()) {
            throw new IllegalArgumentException("Map server URL is not set.");
        }
        URI uri;
        try {
            uri = new URI(normalized + "/");
        } catch (URISyntaxException e) {
            throw new IllegalArgumentException("Invalid map server URL.");
        }
        String scheme = uri.getScheme();
        if (scheme == null || (!scheme.equalsIgnoreCase("http") && !scheme.equalsIgnoreCase("https"))) {
            throw new IllegalArgumentException("Map server URL must start with http:// or https://");
        }
        if (uri.getHost() == null || uri.getHost().isBlank()) {
            throw new IllegalArgumentException("Map server URL must include a valid host.");
        }
        if (scheme.equalsIgnoreCase("http") && !isLoopbackHost(uri.getHost()) && !config.allowInsecureHttp) {
            throw new IllegalArgumentException(
                    "Map server URL must use https:// for non-localhost hosts (plain http:// would expose the shared password). "
                            + "For a trusted private network you can set allowInsecureHttp=true.");
        }
        if (uri.getUserInfo() != null) {
            throw new IllegalArgumentException("Map server URL must not contain a username or password.");
        }
        if (uri.getQuery() != null || uri.getFragment() != null) {
            throw new IllegalArgumentException("Map server URL must not contain a query or fragment.");
        }
        if (!AuthToken.isValidPassword(config.password)) {
            if (config.password == null || config.password.isEmpty()) {
                throw new IllegalArgumentException("Map server password is not set.");
            }
            throw new IllegalArgumentException("Map server password must be 1-" + AuthToken.MAX_PASSWORD_LENGTH
                    + " printable ASCII characters without spaces.");
        }
        this.baseUri = uri;
        this.password = config.password;
        this.requestTimeout = requestTimeout;
        this.reachabilityListener = reachabilityListener;
        Duration connectTimeout = requestTimeout.compareTo(CONNECT_TIMEOUT) < 0 ? requestTimeout : CONNECT_TIMEOUT;
        this.http = HttpClient.newBuilder()
                .connectTimeout(connectTimeout)
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
    }

    static boolean isLoopbackHost(String host) {
        if (host == null) {
            return false;
        }
        String normalized = host.toLowerCase(java.util.Locale.ROOT);
        if (normalized.startsWith("[") && normalized.endsWith("]")) {
            normalized = normalized.substring(1, normalized.length() - 1);
        }
        if (normalized.equals("localhost") || normalized.endsWith(".localhost") || normalized.equals("::1")) {
            return true;
        }
        if (!normalized.startsWith("127.")) {
            return false;
        }
        String[] parts = normalized.split("\\.", -1);
        if (parts.length != 4) {
            return false;
        }
        for (String part : parts) {
            if (part.isEmpty() || part.length() > 3) {
                return false;
            }
            for (int i = 0; i < part.length(); i++) {
                if (part.charAt(i) < '0' || part.charAt(i) > '9') {
                    return false;
                }
            }
            if (Integer.parseInt(part) > 255) {
                return false;
            }
        }
        return true;
    }

    /** Base URL with trailing slash, safe for display in status messages. */
    public String displayBaseUrl() {
        return baseUri.toString();
    }

    public ServerInfo info() {
        HttpResult result = send("GET", Protocol.PATH_INFO, null, null, false, null, MAX_JSON_RESPONSE_BYTES);
        try {
            JsonObject root = parseObject(result);
            return new ServerInfo(
                    requireInt(root, "protocol"),
                    requireLong(root, "staleAfterSeconds"),
                    requireInt(root, "tileSize"),
                    requireInt(root, "chunkPixelsPerSide"),
                    requireInt(root, "maxChunksPerUpload"),
                    requireString(root, "version"),
                    requireLong(root, "serverTime"));
        } catch (RuntimeException e) {
            throw invalidResponse(result, e);
        }
    }

    public FreshnessResult freshness(String world, String dimension, List<int[]> regions) {
        StringBuilder regionParam = new StringBuilder();
        for (int i = 0; i < regions.size(); i++) {
            if (i > 0) {
                regionParam.append(';');
            }
            regionParam.append(regions.get(i)[0]).append(',').append(regions.get(i)[1]);
        }
        String query = "world=" + encode(world) + "&dimension=" + encode(dimension)
                + "&regions=" + encode(regionParam.toString());
        HttpResult result = send("GET", Protocol.PATH_FRESHNESS, query, null, false, null, MAX_JSON_RESPONSE_BYTES);
        try {
            JsonObject root = parseObject(result);
            long staleAfterSeconds = requireLong(root, "staleAfterSeconds");
            long serverTime = requireLong(root, "serverTime");
            Map<Long, RegionFreshness> regionMap = new HashMap<>();
            for (JsonElement regionElement : requireArray(root, "regions")) {
                if (!regionElement.isJsonObject()) {
                    throw new JsonParseException("Region is not an object");
                }
                JsonObject regionObject = regionElement.getAsJsonObject();
                int rx = requireInt(regionObject, "rx");
                int rz = requireInt(regionObject, "rz");
                Map<Long, ServerChunk> chunks = new HashMap<>();
                for (JsonElement chunkElement : requireArray(regionObject, "chunks")) {
                    if (!chunkElement.isJsonObject()) {
                        throw new JsonParseException("Chunk metadata is not an object");
                    }
                    JsonObject chunkObject = chunkElement.getAsJsonObject();
                    int x = requireInt(chunkObject, "x");
                    int z = requireInt(chunkObject, "z");
                    long updatedAt = requireLong(chunkObject, "updatedAt");
                    String hash = requireString(chunkObject, "hash");
                    chunks.put(MapMath.chunkKey(x, z), new ServerChunk(x, z, updatedAt, hash));
                }
                regionMap.put(MapMath.regionKey(rx, rz), new RegionFreshness(rx, rz, chunks));
            }
            return new FreshnessResult(staleAfterSeconds, serverTime, regionMap);
        } catch (RuntimeException e) {
            throw invalidResponse(result, e);
        }
    }

    public IngestResult ingest(String world, String dimension, List<UploadChunk> chunks) {
        JsonObject root = new JsonObject();
        root.addProperty("protocol", Protocol.VERSION);
        root.addProperty("world", world);
        root.addProperty("dimension", dimension);
        JsonArray array = new JsonArray();
        for (UploadChunk chunk : chunks) {
            JsonObject node = new JsonObject();
            node.addProperty("x", chunk.x());
            node.addProperty("z", chunk.z());
            node.addProperty("pixels", Base64.getEncoder().encodeToString(chunk.pixels()));
            array.add(node);
        }
        root.add("chunks", array);
        byte[] body = gson.toJson(root).getBytes(StandardCharsets.UTF_8);
        HttpResult result = send("POST", Protocol.PATH_INGEST, null, body, true, null, MAX_JSON_RESPONSE_BYTES);
        if (result.bodyError() != null) {
            // The server commits an ingest before sending 200 headers, so a readable 2xx status
            // means the batch was delivered even if the optional response body was lost.
            return new IngestResult(chunks.size(), 0L, 0L, false);
        }
        try {
            JsonObject response = parseObject(result);
            return new IngestResult(
                    requireInt(response, "accepted"),
                    requireLong(response, "staleAfterSeconds"),
                    requireLong(response, "serverTime"),
                    true);
        } catch (RuntimeException e) {
            if (e instanceof ApiException) {
                throw e;
            }
            // Same as above: a 2xx response whose body cannot be parsed still means the upload
            // was committed; report it as delivered with unknown timing metadata.
            return new IngestResult(chunks.size(), 0L, 0L, false);
        }
    }

    public TileResult fetchTile(String world, String dimension, int rx, int rz, String ifNoneMatch) {
        String query = "world=" + encode(world) + "&dimension=" + encode(dimension)
                + "&rx=" + rx + "&rz=" + rz;
        HttpResult result = send("GET", Protocol.PATH_TILE, query, null, false, ifNoneMatch, Protocol.MAX_TILE_BYTES);
        if (result.status() == 304) {
            String etag = result.etag() != null ? result.etag() : ifNoneMatch;
            return new TileResult(304, null, etag);
        }
        if (result.bodyError() != null) {
            throw new ApiException(result.bodyError(), 0);
        }
        String contentType = result.contentType();
        if (contentType == null || !contentType.toLowerCase(java.util.Locale.ROOT).startsWith("image/png")) {
            throw new ApiException("Map server returned an unexpected tile format.", result.status());
        }
        if (result.body() == null || result.body().length == 0) {
            throw new ApiException("Map server returned an empty tile.", result.status());
        }
        return new TileResult(200, result.body(), result.etag());
    }

    /**
     * Fetches the downscaled overview image covering the explored bounds of a dimension.
     * The bounds and expected pixel dimensions come from response headers and are validated
     * cheaply here; callers still validate/decode the PNG before creating a GPU texture.
     */
    public OverviewResult fetchOverview(String world, String dimension, String ifNoneMatch) {
        String query = "world=" + encode(world) + "&dimension=" + encode(dimension);
        HttpResult result = send("GET", Protocol.PATH_OVERVIEW, query, null, false, ifNoneMatch,
                Protocol.MAX_TILE_BYTES);
        if (result.bodyError() != null) {
            throw new ApiException(result.bodyError(), 0);
        }
        int width = requireHeaderInt(result, "X-Map-Width", 1, 512);
        int height = requireHeaderInt(result, "X-Map-Height", 1, 512);
        long minX = requireHeaderLong(result, "X-Map-Min-X");
        long minZ = requireHeaderLong(result, "X-Map-Min-Z");
        long maxX = requireHeaderLong(result, "X-Map-Max-X");
        long maxZ = requireHeaderLong(result, "X-Map-Max-Z");
        long minAllowed = -Protocol.MAX_WORLD_BORDER_BLOCKS;
        long maxAllowed = Protocol.MAX_WORLD_BORDER_BLOCKS + Protocol.CHUNK_BLOCKS;
        if (minX >= maxX || minZ >= maxZ
                || minX < minAllowed || maxX > maxAllowed
                || minZ < minAllowed || maxZ > maxAllowed) {
            throw new ApiException("Invalid response from map server.", result.status());
        }
        String etag = result.etag() != null ? result.etag() : ifNoneMatch;
        if (result.status() == 304) {
            return new OverviewResult(304, null, etag, width, height, minX, minZ, maxX, maxZ);
        }
        String contentType = result.contentType();
        if (contentType == null || !contentType.toLowerCase(java.util.Locale.ROOT).startsWith("image/png")) {
            throw new ApiException("Map server returned an unexpected overview format.", result.status());
        }
        if (result.body() == null || result.body().length == 0) {
            throw new ApiException("Map server returned an empty overview.", result.status());
        }
        return new OverviewResult(200, result.body(), etag, width, height, minX, minZ, maxX, maxZ);
    }

    private static String requireHeader(HttpResult result, String name) {
        String value = result.headers().firstValue(name).orElse(null);
        if (value == null || value.isBlank()) {
            throw new ApiException("Invalid response from map server.", result.status());
        }
        return value.trim();
    }

    private static long requireHeaderLong(HttpResult result, String name) {
        String value = requireHeader(result, name);
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException e) {
            throw new ApiException("Invalid response from map server.", result.status());
        }
    }

    private static int requireHeaderInt(HttpResult result, String name, int min, int max) {
        long value = requireHeaderLong(result, name);
        if (value < min || value > max) {
            throw new ApiException("Invalid response from map server.", result.status());
        }
        return (int) value;
    }

    public MetaResult meta(String world) {
        String query = "world=" + encode(world);
        HttpResult result = send("GET", Protocol.PATH_META, query, null, false, null, MAX_JSON_RESPONSE_BYTES);
        try {
            JsonObject root = parseObject(result);
            return new MetaResult(requireString(root, "world"), parseDimensions(root));
        } catch (RuntimeException e) {
            throw invalidResponse(result, e);
        }
    }

    private static final int WORLDS_PAGE_SIZE = 64;
    private static final int MAX_WORLDS_PAGES = 4096;

    /**
     * Loads the complete bounded world catalog page by page (each response stays under the JSON
     * response cap). The server returns {@code total}/{@code offset} so an incomplete or
     * inconsistent paged response is rejected instead of silently hiding worlds.
     */
    public WorldsResult worlds() {
        List<WorldSummary> all = new ArrayList<>();
        long serverTime = 0;
        int total = 0;
        int offset = 0;
        for (int pageIndex = 0; pageIndex < MAX_WORLDS_PAGES; pageIndex++) {
            String query = "limit=" + WORLDS_PAGE_SIZE + "&offset=" + offset;
            HttpResult result = send("GET", Protocol.PATH_WORLDS, query, null, false, null, MAX_JSON_RESPONSE_BYTES);
            WorldsPage page = parseWorldsPage(result, offset);
            serverTime = page.serverTime();
            total = page.total();
            if (page.legacy()) {
                // Pre-pagination servers ignore limit/offset and return the complete catalog
                // without total/offset. Accept it as a single complete response.
                return new WorldsResult(serverTime, total, page.worlds());
            }
            all.addAll(page.worlds());
            if (all.size() >= total) {
                return new WorldsResult(serverTime, total, all);
            }
            if (page.worlds().isEmpty() || page.worlds().size() < WORLDS_PAGE_SIZE) {
                throw new ApiException("Map server returned an incomplete world list.", 0);
            }
            offset += page.worlds().size();
        }
        throw new ApiException("Map server returned too many world pages.", 0);
    }

    private WorldsPage parseWorldsPage(HttpResult result, int requestedOffset) {
        try {
            JsonObject root = parseObject(result);
            long serverTime = requireLong(root, "serverTime");
            boolean hasTotal = root.has("total");
            boolean hasOffset = root.has("offset");
            if (hasTotal != hasOffset) {
                throw new JsonParseException("Incomplete world page metadata");
            }
            if (!hasTotal) {
                // Older servers returned the full unpaginated world catalog (possibly larger
                // than one page) without total/offset fields.
                if (requestedOffset != 0) {
                    throw new JsonParseException("Unpaged world catalog after a paginated page");
                }
                List<WorldSummary> worlds = parseWorldSummaries(requireArray(root, "worlds"), -1);
                return new WorldsPage(serverTime, worlds.size(), 0, worlds, true);
            }
            int total = requireInt(root, "total");
            int offset = requireInt(root, "offset");
            if (total < 0 || offset != requestedOffset) {
                throw new JsonParseException("Inconsistent world page metadata");
            }
            List<WorldSummary> worlds = parseWorldSummaries(requireArray(root, "worlds"), WORLDS_PAGE_SIZE);
            return new WorldsPage(serverTime, total, offset, worlds, false);
        } catch (RuntimeException e) {
            throw invalidResponse(result, e);
        }
    }

    private static List<WorldSummary> parseWorldSummaries(JsonArray worldsArray, int maxEntries) {
        if (maxEntries >= 0 && worldsArray.size() > maxEntries) {
            throw new JsonParseException("World page exceeds the requested size");
        }
        List<WorldSummary> worlds = new ArrayList<>();
        for (JsonElement element : worldsArray) {
            if (!element.isJsonObject()) {
                throw new JsonParseException("World entry is not an object");
            }
            JsonObject object = element.getAsJsonObject();
            worlds.add(new WorldSummary(requireString(object, "world"), parseDimensions(object)));
        }
        return worlds;
    }

    private static List<MetaDimension> parseDimensions(JsonObject owner) {
        List<MetaDimension> dimensions = new ArrayList<>();
        for (JsonElement element : requireArray(owner, "dimensions")) {
            if (!element.isJsonObject()) {
                throw new JsonParseException("Dimension entry is not an object");
            }
            JsonObject object = element.getAsJsonObject();
            dimensions.add(new MetaDimension(
                    requireString(object, "dimension"),
                    requireInt(object, "chunks"),
                    requireInt(object, "regions"),
                    requireLong(object, "lastUpdatedAt")));
        }
        return dimensions;
    }

    private record HttpResult(int status, byte[] body, String etag, String contentType, String bodyError,
                              HttpHeaders headers) {
    }

    private HttpResult send(String method, String path, String query, byte[] body, boolean gzip,
                            String ifNoneMatch, int maxResponseBytes) {
        String relative = path.startsWith("/") ? path.substring(1) : path;
        String suffix = query == null || query.isEmpty() ? "" : "?" + query;
        URI uri;
        try {
            uri = baseUri.resolve(relative + suffix);
        } catch (IllegalArgumentException e) {
            throw new ApiException("Invalid map server URL.", 0);
        }
        long deadlineNanos = System.nanoTime() + requestTimeout.toNanos();
        HttpRequest.Builder builder = HttpRequest.newBuilder(uri)
                .timeout(requestTimeout)
                .header("Authorization", "Bearer " + password)
                .header("User-Agent", Protocol.USER_AGENT);
        if (ifNoneMatch != null && !ifNoneMatch.isBlank()) {
            builder.header("If-None-Match", ifNoneMatch);
        }
        if ("POST".equals(method)) {
            byte[] payload = body == null ? new byte[0] : body;
            if (gzip) {
                payload = gzip(payload);
                builder.header("Content-Encoding", "gzip");
            }
            builder.header("Content-Type", "application/json");
            builder.POST(HttpRequest.BodyPublishers.ofByteArray(payload));
        } else {
            builder.GET();
        }

        HttpResponse<InputStream> response;
        try {
            response = http.send(builder.build(), HttpResponse.BodyHandlers.ofInputStream());
        } catch (IOException e) {
            notifyReachability(false);
            throw new ApiException("Can't reach map server: " + concise(e.getMessage()), 0);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ApiException("Interrupted while contacting map server.", 0);
        }

        int status = response.statusCode();
        notifyReachability(status < 500);
        InputStream rawBody = response.body();
        if (status >= 300 && status != 304 && status < 400) {
            closeQuietly(rawBody);
            throw new ApiException("Map server returned an unexpected redirect (HTTP " + status
                    + "). Check the server URL.", status);
        }

        byte[] responseBody = null;
        boolean bodyFailed = false;
        boolean bodyTooLarge = false;
        boolean bodyTimedOut = false;
        ScheduledFuture<?> watchdog = null;
        long remainingNanos = deadlineNanos - System.nanoTime();
        if (remainingNanos <= 0) {
            bodyFailed = true;
            bodyTimedOut = true;
            closeQuietly(rawBody);
        } else {
            final InputStream watched = rawBody;
            watchdog = BODY_WATCHDOG.schedule(() -> closeQuietly(watched), remainingNanos, TimeUnit.NANOSECONDS);
        }
        if (!bodyFailed) {
            try (InputStream in = rawBody) {
                responseBody = readBounded(in, maxResponseBytes, deadlineNanos);
            } catch (ApiException e) {
                // Body exceeded maxResponseBytes.
                bodyFailed = true;
                bodyTooLarge = true;
            } catch (BodyDeadlineExceededException e) {
                bodyFailed = true;
                bodyTimedOut = true;
            } catch (IOException e) {
                bodyFailed = true;
                bodyTimedOut = System.nanoTime() >= deadlineNanos;
            } finally {
                if (watchdog != null) {
                    watchdog.cancel(false);
                }
            }
        }
        String etag = response.headers().firstValue("ETag").orElse(null);
        String contentType = response.headers().firstValue("Content-Type").orElse(null);
        if (bodyFailed) {
            if (status >= 400) {
                // Preserve the HTTP error (for example 429) even when its optional body cannot be read.
                throw new ApiException(describeError(status, null), status);
            }
            String bodyError = bodyTooLarge
                    ? "Map server response is too large."
                    : bodyTimedOut
                    ? "Map server response timed out."
                    : "Connection to map server failed while reading response.";
            // A 2xx status below 400 means the server accepted the request; callers decide
            // whether the missing body is fatal (strict reads) or non-fatal (ingest delivery).
            return new HttpResult(status, null, etag, contentType, bodyError, response.headers());
        }

        if (status >= 400) {
            throw new ApiException(describeError(status, responseBody), status);
        }
        return new HttpResult(status, responseBody, etag, contentType, null, response.headers());
    }

    private void notifyReachability(boolean reachable) {
        if (reachabilityListener == null) {
            return;
        }
        try {
            reachabilityListener.accept(reachable);
        } catch (RuntimeException ignored) {
            // Reachability reporting must never break a request.
        }
    }

    private static void closeQuietly(InputStream stream) {
        if (stream == null) {
            return;
        }
        try {
            stream.close();
        } catch (IOException ignored) {
            // Best-effort cancellation of a stalled read.
        }
    }

    private static byte[] readBounded(InputStream in, int maxBytes, long deadlineNanos) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(4096);
        byte[] buffer = new byte[8192];
        int total = 0;
        int read;
        while ((read = in.read(buffer)) != -1) {
            if (System.nanoTime() - deadlineNanos >= 0) {
                throw new BodyDeadlineExceededException();
            }
            total += read;
            if (total > maxBytes) {
                throw new ApiException("Map server response is too large.", 0);
            }
            out.write(buffer, 0, read);
        }
        return out.toByteArray();
    }

    private static final class BodyDeadlineExceededException extends IOException {
        BodyDeadlineExceededException() {
            super("Map server response timed out");
        }
    }

    private static String describeError(int status, byte[] body) {
        String detail = "";
        if (body != null && body.length > 0 && body.length <= 64 * 1024) {
            try {
                JsonElement parsed = JsonParser.parseString(new String(body, StandardCharsets.UTF_8));
                if (parsed.isJsonObject()) {
                    JsonElement error = parsed.getAsJsonObject().get("error");
                    if (error != null && error.isJsonPrimitive()) {
                        detail = error.getAsString().replaceAll("[\\p{Cntrl}]", " ").trim();
                        if (detail.length() > 160) {
                            detail = detail.substring(0, 160) + "...";
                        }
                    }
                }
            } catch (RuntimeException ignored) {
                // Non-JSON error body; rely on the status code.
            }
        }
        return switch (status) {
            case 400 -> "Map server rejected the request" + (detail.isEmpty() ? "." : ": " + detail);
            case 401 -> "Incorrect map server password (HTTP 401).";
            case 403 -> "Map server denied access (HTTP 403).";
            case 404 -> "Map server endpoint not found (HTTP 404). Check the server URL.";
            case 413 -> "Upload or request is too large for the map server (HTTP 413).";
            case 429 -> "Map server rate limit reached; try again shortly.";
            case 500, 502, 503, 504 -> "Map server error (HTTP " + status + ")"
                    + (detail.isEmpty() ? "." : ": " + detail);
            default -> "Map server error (HTTP " + status + ")" + (detail.isEmpty() ? "." : ": " + detail);
        };
    }

    private static byte[] gzip(byte[] input) {
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream(Math.max(64, input.length / 4));
            try (GZIPOutputStream gzip = new GZIPOutputStream(out)) {
                gzip.write(input);
            }
            return out.toByteArray();
        } catch (IOException e) {
            throw new IllegalStateException("In-memory gzip failed", e);
        }
    }

    private static String concise(String message) {
        if (message == null || message.isBlank()) {
            return "connection failed";
        }
        String cleaned = message.replaceAll("[\\p{Cntrl}]", " ").trim();
        return cleaned.length() > 120 ? cleaned.substring(0, 120) + "..." : cleaned;
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private static JsonObject parseObject(HttpResult result) {
        if (result.bodyError() != null) {
            throw new ApiException(result.bodyError(), 0);
        }
        if (result.body() == null) {
            throw new ApiException("Map server returned an empty response.", result.status());
        }
        JsonElement element = JsonParser.parseString(new String(result.body(), StandardCharsets.UTF_8));
        if (!element.isJsonObject()) {
            throw new JsonParseException("Response is not a JSON object");
        }
        JsonObject object = element.getAsJsonObject();
        JsonElement ok = object.get("ok");
        if (ok == null || !ok.isJsonPrimitive() || !ok.getAsBoolean()) {
            throw new JsonParseException("Response did not report success");
        }
        return object;
    }

    private static String requireString(JsonObject object, String name) {
        JsonElement value = object.get(name);
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString()) {
            throw new JsonParseException("Missing string field " + name);
        }
        return value.getAsString();
    }

    private static int requireInt(JsonObject object, String name) {
        JsonElement value = object.get(name);
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isNumber()) {
            throw new JsonParseException("Missing number field " + name);
        }
        try {
            return value.getAsInt();
        } catch (NumberFormatException e) {
            throw new JsonParseException("Invalid integer field " + name, e);
        }
    }

    private static long requireLong(JsonObject object, String name) {
        JsonElement value = object.get(name);
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isNumber()) {
            throw new JsonParseException("Missing number field " + name);
        }
        try {
            return value.getAsLong();
        } catch (NumberFormatException e) {
            throw new JsonParseException("Invalid number field " + name, e);
        }
    }

    private static JsonArray requireArray(JsonObject object, String name) {
        JsonElement value = object.get(name);
        if (value == null || !value.isJsonArray()) {
            throw new JsonParseException("Missing array field " + name);
        }
        return value.getAsJsonArray();
    }

    private static ApiException invalidResponse(HttpResult result, RuntimeException cause) {
        if (cause instanceof ApiException apiException) {
            return apiException;
        }
        String message = "Invalid response from map server.";
        if (cause instanceof JsonParseException && cause.getCause() == null && cause.getMessage() != null) {
            // Keep the generic message; parser internals are not helpful to players.
            message = "Invalid response from map server.";
        }
        return new ApiException(message, result.status());
    }
}
