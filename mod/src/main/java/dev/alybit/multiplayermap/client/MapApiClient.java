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
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.GZIPOutputStream;

/**
 * Blocking HTTP client for the map server. All methods perform network I/O and must be
 * called from a background thread, never the client render thread.
 */
public final class MapApiClient {
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(5);
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(15);
    private static final int MAX_JSON_RESPONSE_BYTES = 4 * 1024 * 1024;

    private final HttpClient http;
    private final URI baseUri;
    private final String password;
    private final Gson gson = new Gson();

    public record ServerInfo(int protocol, long staleAfterSeconds, int tileSize, int chunkPixelsPerSide,
                             int maxChunksPerUpload, String version, long serverTime) {
    }

    public record IngestResult(int accepted, long staleAfterSeconds, long serverTime) {
    }

    public record TileResult(int status, byte[] png, String etag) {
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
        this.http = HttpClient.newBuilder()
                .connectTimeout(CONNECT_TIMEOUT)
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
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
        try {
            JsonObject response = parseObject(result);
            return new IngestResult(
                    requireInt(response, "accepted"),
                    requireLong(response, "staleAfterSeconds"),
                    requireLong(response, "serverTime"));
        } catch (RuntimeException e) {
            throw invalidResponse(result, e);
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
        String contentType = result.contentType();
        if (contentType == null || !contentType.toLowerCase(java.util.Locale.ROOT).startsWith("image/png")) {
            throw new ApiException("Map server returned an unexpected tile format.", result.status());
        }
        if (result.body() == null || result.body().length == 0) {
            throw new ApiException("Map server returned an empty tile.", result.status());
        }
        return new TileResult(200, result.body(), result.etag());
    }

    public MetaResult meta(String world) {
        String query = "world=" + encode(world);
        HttpResult result = send("GET", Protocol.PATH_META, query, null, false, null, MAX_JSON_RESPONSE_BYTES);
        try {
            JsonObject root = parseObject(result);
            List<MetaDimension> dimensions = new ArrayList<>();
            for (JsonElement element : requireArray(root, "dimensions")) {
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
            return new MetaResult(requireString(root, "world"), dimensions);
        } catch (RuntimeException e) {
            throw invalidResponse(result, e);
        }
    }

    private record HttpResult(int status, byte[] body, String etag, String contentType) {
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
        HttpRequest.Builder builder = HttpRequest.newBuilder(uri)
                .timeout(REQUEST_TIMEOUT)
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
            throw new ApiException("Can't reach map server: " + concise(e.getMessage()), 0);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ApiException("Interrupted while contacting map server.", 0);
        }

        byte[] responseBody;
        try (InputStream in = response.body()) {
            responseBody = readBounded(in, maxResponseBytes);
        } catch (IOException e) {
            throw new ApiException("Connection to map server failed while reading response.", 0);
        }

        int status = response.statusCode();
        if (status >= 400) {
            throw new ApiException(describeError(status, responseBody), status);
        }
        if (status >= 300 && status != 304) {
            throw new ApiException("Map server returned an unexpected redirect (HTTP " + status
                    + "). Check the server URL.", status);
        }
        return new HttpResult(
                status,
                responseBody,
                response.headers().firstValue("ETag").orElse(null),
                response.headers().firstValue("Content-Type").orElse(null));
    }

    private static byte[] readBounded(InputStream in, int maxBytes) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(4096);
        byte[] buffer = new byte[8192];
        int total = 0;
        int read;
        while ((read = in.read(buffer)) != -1) {
            total += read;
            if (total > maxBytes) {
                throw new ApiException("Map server response is too large.", 0);
            }
            out.write(buffer, 0, read);
        }
        return out.toByteArray();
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
