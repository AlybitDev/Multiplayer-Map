package dev.alybit.multiplayermap.server;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import dev.alybit.multiplayermap.common.MapMath;
import dev.alybit.multiplayermap.common.Protocol;
import dev.alybit.multiplayermap.common.Validation;

import java.io.ByteArrayOutputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.zip.CRC32;
import java.util.zip.DataFormatException;
import java.util.zip.Inflater;

/**
 * HTTP API for the shared map. All /api/v1 endpoints except /healthz require a bearer
 * token and are rate limited per client address.
 */
final class MapHttpHandler implements HttpHandler {
    private static final Logger LOGGER = Logger.getLogger("multiplayermap");
    private static final String JSON_CONTENT_TYPE = "application/json; charset=utf-8";

    private final ServerConfig config;
    private final RegionStore store;
    private final TileService tiles;
    private final OverviewService overviews;
    private final AuthService auth;
    private final RateLimiter rateLimiter;
    private final Clock clock;
    private final ObjectMapper mapper = new ObjectMapper();
    private final byte[] viewerHtml;
    private final String version;

    MapHttpHandler(ServerConfig config, RegionStore store, TileService tiles, OverviewService overviews,
                   AuthService auth, RateLimiter rateLimiter, Clock clock, String version) {
        this.config = config;
        this.store = store;
        this.tiles = tiles;
        this.overviews = overviews;
        this.auth = auth;
        this.rateLimiter = rateLimiter;
        this.clock = clock;
        this.version = version;
        this.viewerHtml = loadViewer();
    }

    @Override
    public void handle(HttpExchange exchange) {
        try {
            route(exchange);
        } catch (HttpException e) {
            sendError(exchange, e.status, e.getMessage(), e.headers);
        } catch (Exception e) {
            if (isUncheckedStorage(e)) {
                LOGGER.log(Level.SEVERE, "Storage failure while handling " + exchange.getRequestURI().getPath(), e);
                sendError(exchange, 500, "Storage failure", Map.of());
            } else {
                LOGGER.log(Level.SEVERE, "Unhandled error while handling " + exchange.getRequestURI().getPath(), e);
                sendError(exchange, 500, "Internal server error", Map.of());
            }
        } finally {
            exchange.close();
        }
    }

    private static boolean isUncheckedStorage(Exception e) {
        return e instanceof java.io.UncheckedIOException;
    }

    private void route(HttpExchange exchange) throws IOException {
        String path = exchange.getRequestURI().getPath();
        String method = exchange.getRequestMethod();

        switch (path) {
            case "/", "/index.html" -> {
                requireMethod(exchange, "GET");
                sendBytes(exchange, 200, "text/html; charset=utf-8", viewerHtml,
                        Map.of("Cache-Control", "no-cache",
                                "Content-Security-Policy",
                                "default-src 'self'; img-src 'self' data: blob:; style-src 'self' 'unsafe-inline'; "
                                        + "script-src 'self' 'unsafe-inline'; connect-src 'self'; frame-ancestors 'none'",
                                "Referrer-Policy", "no-referrer"));
            }
            case "/favicon.ico" -> {
                requireMethod(exchange, "GET");
                exchange.getResponseHeaders().set("Cache-Control", "public, max-age=86400");
                exchange.sendResponseHeaders(204, -1);
            }
            case Protocol.PATH_HEALTH -> {
                requireMethod(exchange, "GET");
                ObjectNode body = mapper.createObjectNode();
                body.put("ok", true);
                body.put("service", "multiplayer-map-server");
                body.put("version", version);
                sendJson(exchange, 200, body, Map.of());
            }
            case Protocol.PATH_INFO -> {
                requireApiAccess(exchange, "GET");
                handleInfo(exchange);
            }
            case Protocol.PATH_INGEST -> {
                requireApiAccess(exchange, "POST");
                handleIngest(exchange);
            }
            case Protocol.PATH_FRESHNESS -> {
                requireApiAccess(exchange, "GET");
                handleFreshness(exchange);
            }
            case Protocol.PATH_TILE -> {
                requireApiAccess(exchange, "GET");
                handleTile(exchange);
            }
            case Protocol.PATH_META -> {
                requireApiAccess(exchange, "GET");
                handleMeta(exchange);
            }
            case Protocol.PATH_WORLDS -> {
                requireApiAccess(exchange, "GET");
                handleWorlds(exchange);
            }
            case Protocol.PATH_OVERVIEW -> {
                requireApiAccess(exchange, "GET");
                handleOverview(exchange);
            }
            default -> throw new HttpException(404, "Not found", Map.of());
        }
    }

    private void requireMethod(HttpExchange exchange, String expected) {
        if (!expected.equals(exchange.getRequestMethod())) {
            throw new HttpException(405, "Method not allowed", Map.of("Allow", expected));
        }
    }

    /** Rate limit, then authenticate. Both happen before any request body is read. */
    private void requireApiAccess(HttpExchange exchange, String expectedMethod) {
        String clientIp = clientIp(exchange);
        RateLimiter.Decision decision = rateLimiter.check(clientIp, clock.millis());
        if (!decision.allowed()) {
            throw new HttpException(429, "Too many requests", Map.of(
                    "Retry-After", Long.toString(decision.retryAfterSeconds())));
        }
        requireMethod(exchange, expectedMethod);
        if (!auth.isAuthorized(exchange.getRequestHeaders().getFirst("Authorization"))) {
            throw new HttpException(401, "Unauthorized", Map.of("WWW-Authenticate", "Bearer realm=\"multiplayer-map\""));
        }
    }

    private String clientIp(HttpExchange exchange) {
        if (config.trustProxy()) {
            String forwarded = exchange.getRequestHeaders().getFirst("X-Forwarded-For");
            if (forwarded != null) {
                int comma = forwarded.indexOf(',');
                String first = (comma >= 0 ? forwarded.substring(0, comma) : forwarded).trim();
                if (!first.isEmpty() && first.length() <= 64) {
                    return first;
                }
            }
        }
        return exchange.getRemoteAddress().getAddress().getHostAddress();
    }

    private void handleInfo(HttpExchange exchange) throws IOException {
        ObjectNode body = mapper.createObjectNode();
        body.put("ok", true);
        body.put("protocol", Protocol.VERSION);
        body.put("staleAfterSeconds", config.staleAfterSeconds());
        body.put("tileSize", Protocol.TILE_PIXELS);
        body.put("chunkPixelsPerSide", Protocol.CHUNK_BLOCKS);
        body.put("maxChunksPerUpload", Protocol.MAX_CHUNKS_PER_UPLOAD);
        body.put("version", version);
        body.put("serverTime", clock.millis());
        sendJson(exchange, 200, body, Map.of());
    }

    private void handleIngest(HttpExchange exchange) throws IOException {
        requireJsonContentType(exchange);
        byte[] body = readBoundedBody(exchange);
        JsonNode root;
        try {
            root = mapper.readTree(body);
        } catch (JsonProcessingException e) {
            throw new HttpException(400, "Invalid JSON body", Map.of());
        }
        if (root == null || !root.isObject()) {
            throw new HttpException(400, "JSON body must be an object", Map.of());
        }

        int protocol = requireInt(root, "protocol", "protocol");
        if (protocol != Protocol.VERSION) {
            throw new HttpException(400, "Unsupported protocol version (server speaks " + Protocol.VERSION + ")", Map.of());
        }
        String world = requireText(root, "world");
        if (!Validation.isValidWorldId(world)) {
            throw new HttpException(400, "Invalid world id", Map.of());
        }
        String dimension = requireText(root, "dimension");
        if (!Validation.isValidDimensionId(dimension)) {
            throw new HttpException(400, "Invalid dimension id", Map.of());
        }
        JsonNode chunksNode = root.get("chunks");
        if (chunksNode == null || !chunksNode.isArray()) {
            throw new HttpException(400, "'chunks' must be an array", Map.of());
        }
        if (chunksNode.isEmpty() || chunksNode.size() > Protocol.MAX_CHUNKS_PER_UPLOAD) {
            throw new HttpException(400, "'chunks' must contain between 1 and " + Protocol.MAX_CHUNKS_PER_UPLOAD + " entries", Map.of());
        }

        List<RegionStore.ChunkUpdate> updates = new ArrayList<>(chunksNode.size());
        Base64.Decoder base64 = Base64.getDecoder();
        for (int i = 0; i < chunksNode.size(); i++) {
            JsonNode chunk = chunksNode.get(i);
            if (chunk == null || !chunk.isObject()) {
                throw new HttpException(400, "chunks[" + i + "] must be an object", Map.of());
            }
            int x = requireInt(chunk, "x", "chunks[" + i + "].x");
            int z = requireInt(chunk, "z", "chunks[" + i + "].z");
            if (!MapMath.isValidChunk(x, z)) {
                throw new HttpException(400, "chunks[" + i + "] is outside the world border", Map.of());
            }
            JsonNode pixelsNode = chunk.get("pixels");
            if (pixelsNode == null || !pixelsNode.isTextual()) {
                throw new HttpException(400, "chunks[" + i + "].pixels must be a base64 string", Map.of());
            }
            byte[] pixels;
            try {
                pixels = base64.decode(pixelsNode.asText());
            } catch (IllegalArgumentException e) {
                throw new HttpException(400, "chunks[" + i + "].pixels is not valid base64", Map.of());
            }
            if (pixels.length != Protocol.CHUNK_PIXEL_BYTES) {
                throw new HttpException(400, "chunks[" + i + "].pixels must decode to " + Protocol.CHUNK_PIXEL_BYTES + " bytes", Map.of());
            }
            updates.add(new RegionStore.ChunkUpdate(x, z, pixels));
        }

        long now = clock.millis();
        Set<RegionStore.RegionKey> changed;
        try {
            changed = store.applyUpdates(world, dimension, updates, now);
        } catch (RegionStore.PartialWriteException e) {
            // Earlier regions in this batch may already be committed; still invalidate their tiles.
            tiles.invalidate(world, dimension, e.writtenRegions());
            overviews.invalidate(world, dimension);
            throw e;
        }
        tiles.invalidate(world, dimension, changed);
        overviews.invalidate(world, dimension);

        ObjectNode response = mapper.createObjectNode();
        response.put("ok", true);
        response.put("accepted", updates.size());
        response.put("rejected", 0);
        response.put("staleAfterSeconds", config.staleAfterSeconds());
        response.put("serverTime", now);
        sendJson(exchange, 200, response, Map.of());
    }

    private void handleFreshness(HttpExchange exchange) throws IOException {
        Map<String, String> query = parseQuery(exchange.getRequestURI().getRawQuery());
        String world = requireQuery(query, "world");
        if (!Validation.isValidWorldId(world)) {
            throw new HttpException(400, "Invalid world id", Map.of());
        }
        String dimension = requireQuery(query, "dimension");
        if (!Validation.isValidDimensionId(dimension)) {
            throw new HttpException(400, "Invalid dimension id", Map.of());
        }
        String regionsParam = requireQuery(query, "regions");
        String[] parts = regionsParam.split(";", -1);
        if (parts.length == 0 || parts.length > Protocol.MAX_REGIONS_PER_FRESHNESS_REQUEST) {
            throw new HttpException(400, "regions must list 1 to " + Protocol.MAX_REGIONS_PER_FRESHNESS_REQUEST + " regions", Map.of());
        }
        List<int[]> regions = new ArrayList<>(parts.length);
        Set<Long> seen = new HashSet<>();
        for (String part : parts) {
            String[] pair = part.split(",", -1);
            if (pair.length != 2) {
                throw new HttpException(400, "Each region must be rx,rz", Map.of());
            }
            int rx = parseInt(pair[0], "region x");
            int rz = parseInt(pair[1], "region z");
            if (!MapMath.isValidRegion(rx, rz)) {
                throw new HttpException(400, "Region outside world bounds", Map.of());
            }
            if (!seen.add(MapMath.regionKey(rx, rz))) {
                throw new HttpException(400, "Duplicate region in request", Map.of());
            }
            regions.add(new int[]{rx, rz});
        }

        ObjectNode response = mapper.createObjectNode();
        response.put("ok", true);
        response.put("staleAfterSeconds", config.staleAfterSeconds());
        response.put("serverTime", clock.millis());
        ArrayNode regionsArray = response.putArray("regions");
        for (int[] region : regions) {
            ObjectNode regionNode = regionsArray.addObject();
            regionNode.put("rx", region[0]);
            regionNode.put("rz", region[1]);
            ArrayNode chunksArray = regionNode.putArray("chunks");
            for (RegionStore.ChunkMeta meta : store.listPresentChunks(world, dimension, region[0], region[1])) {
                ObjectNode chunkNode = chunksArray.addObject();
                chunkNode.put("x", meta.x());
                chunkNode.put("z", meta.z());
                chunkNode.put("updatedAt", meta.updatedAt());
                chunkNode.put("hash", meta.hash());
            }
        }
        sendJson(exchange, 200, response, Map.of());
    }

    private void handleTile(HttpExchange exchange) throws IOException {
        Map<String, String> query = parseQuery(exchange.getRequestURI().getRawQuery());
        String world = requireQuery(query, "world");
        if (!Validation.isValidWorldId(world)) {
            throw new HttpException(400, "Invalid world id", Map.of());
        }
        String dimension = requireQuery(query, "dimension");
        if (!Validation.isValidDimensionId(dimension)) {
            throw new HttpException(400, "Invalid dimension id", Map.of());
        }
        int rx = parseInt(requireQuery(query, "rx"), "rx");
        int rz = parseInt(requireQuery(query, "rz"), "rz");
        if (!MapMath.isValidRegion(rx, rz)) {
            throw new HttpException(400, "Region outside world bounds", Map.of());
        }

        TileService.Tile tile = tiles.getTile(world, dimension, rx, rz);
        String ifNoneMatch = exchange.getRequestHeaders().getFirst("If-None-Match");
        if (TileService.etagMatches(ifNoneMatch, tile.etag())) {
            exchange.getResponseHeaders().set("ETag", tile.etag());
            exchange.getResponseHeaders().set("Cache-Control", "no-cache");
            exchange.sendResponseHeaders(304, -1);
            return;
        }
        sendBytes(exchange, 200, "image/png", tile.png(), Map.of(
                "ETag", tile.etag(),
                "Cache-Control", "no-cache",
                "X-Map-Chunks", Integer.toString(tile.chunkCount())));
    }

    private void handleOverview(HttpExchange exchange) throws IOException {
        Map<String, String> query = parseQuery(exchange.getRequestURI().getRawQuery());
        String world = requireQuery(query, "world");
        if (!Validation.isValidWorldId(world)) {
            throw new HttpException(400, "Invalid world id", Map.of());
        }
        String dimension = requireQuery(query, "dimension");
        if (!Validation.isValidDimensionId(dimension)) {
            throw new HttpException(400, "Invalid dimension id", Map.of());
        }
        OverviewService.Overview overview = overviews.getOverview(world, dimension);
        if (overview == null) {
            throw new HttpException(404, "No map data for this world and dimension", Map.of());
        }
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("ETag", overview.etag());
        headers.put("Cache-Control", "no-cache");
        headers.put("X-Map-Width", Integer.toString(overview.width()));
        headers.put("X-Map-Height", Integer.toString(overview.height()));
        headers.put("X-Map-Min-X", Long.toString(overview.minBlockX()));
        headers.put("X-Map-Min-Z", Long.toString(overview.minBlockZ()));
        headers.put("X-Map-Max-X", Long.toString(overview.maxBlockX()));
        headers.put("X-Map-Max-Z", Long.toString(overview.maxBlockZ()));
        if (TileService.etagMatches(exchange.getRequestHeaders().getFirst("If-None-Match"), overview.etag())) {
            for (Map.Entry<String, String> header : headers.entrySet()) {
                exchange.getResponseHeaders().set(header.getKey(), header.getValue());
            }
            exchange.sendResponseHeaders(304, -1);
            return;
        }
        sendBytes(exchange, 200, "image/png", overview.png(), headers);
    }

    private static final int MAX_WORLDS_PAGE_SIZE = 500;

    private void handleWorlds(HttpExchange exchange) throws IOException {
        Map<String, String> query = parseQuery(exchange.getRequestURI().getRawQuery());
        int offset = optionalQueryInt(query, "offset", 0, Integer.MAX_VALUE);
        int limit = optionalQueryInt(query, "limit", Integer.MAX_VALUE, MAX_WORLDS_PAGE_SIZE);
        if (query.containsKey("limit") && limit < 1) {
            throw new HttpException(400, "limit must be between 1 and " + MAX_WORLDS_PAGE_SIZE, Map.of());
        }
        List<String> allWorlds = store.listWorlds();
        int from = Math.min(offset, allWorlds.size());
        int to = (int) Math.min(allWorlds.size(), (long) from + (long) limit);

        ObjectNode response = mapper.createObjectNode();
        response.put("ok", true);
        response.put("serverTime", clock.millis());
        response.put("total", allWorlds.size());
        response.put("offset", from);
        ArrayNode worldsArray = response.putArray("worlds");
        for (String world : allWorlds.subList(from, to)) {
            ObjectNode worldNode = worldsArray.addObject();
            worldNode.put("world", world);
            ArrayNode dimensionsArray = worldNode.putArray("dimensions");
            for (String dimension : store.listDimensions(world)) {
                RegionStore.DimStats stats = store.statsFor(world, dimension);
                if (stats.chunks() == 0) {
                    continue;
                }
                ObjectNode dimNode = dimensionsArray.addObject();
                dimNode.put("dimension", dimension);
                dimNode.put("chunks", stats.chunks());
                dimNode.put("regions", stats.regions());
                dimNode.put("lastUpdatedAt", stats.lastUpdatedAt());
                putBounds(dimNode, stats);
            }
        }
        sendJson(exchange, 200, response, Map.of());
    }

    private static int optionalQueryInt(Map<String, String> query, String name, int defaultValue, int maxValue) {
        String raw = query.get(name);
        if (raw == null) {
            return defaultValue;
        }
        int value = parseInt(raw, name);
        if (value < 0 || value > maxValue) {
            throw new HttpException(400, name + " is outside the allowed range", Map.of());
        }
        return value;
    }

    private static void putBounds(ObjectNode dimNode, RegionStore.DimStats stats) {
        long minBlockX = (long) stats.minChunkX() * Protocol.CHUNK_BLOCKS;
        long minBlockZ = (long) stats.minChunkZ() * Protocol.CHUNK_BLOCKS;
        long maxBlockX = ((long) stats.maxChunkX() + 1L) * Protocol.CHUNK_BLOCKS;
        long maxBlockZ = ((long) stats.maxChunkZ() + 1L) * Protocol.CHUNK_BLOCKS;
        dimNode.put("centerX", stats.centerBlockX());
        dimNode.put("centerZ", stats.centerBlockZ());
        dimNode.put("minX", minBlockX);
        dimNode.put("minZ", minBlockZ);
        dimNode.put("maxX", maxBlockX);
        dimNode.put("maxZ", maxBlockZ);
    }

    private void handleMeta(HttpExchange exchange) throws IOException {
        Map<String, String> query = parseQuery(exchange.getRequestURI().getRawQuery());
        String world = requireQuery(query, "world");
        if (!Validation.isValidWorldId(world)) {
            throw new HttpException(400, "Invalid world id", Map.of());
        }
        ObjectNode response = mapper.createObjectNode();
        response.put("ok", true);
        response.put("world", world);
        ArrayNode dimensions = response.putArray("dimensions");
        for (String dimension : store.listDimensions(world)) {
            RegionStore.DimStats stats = store.statsFor(world, dimension);
            if (stats.chunks() == 0) {
                continue;
            }
            ObjectNode dimNode = dimensions.addObject();
            dimNode.put("dimension", dimension);
            dimNode.put("chunks", stats.chunks());
            dimNode.put("regions", stats.regions());
            dimNode.put("lastUpdatedAt", stats.lastUpdatedAt());
            putBounds(dimNode, stats);
        }
        sendJson(exchange, 200, response, Map.of());
    }

    private static void requireJsonContentType(HttpExchange exchange) {
        String contentType = exchange.getRequestHeaders().getFirst("Content-Type");
        if (contentType == null) {
            throw new HttpException(415, "Content-Type must be application/json", Map.of());
        }
        String[] parts = contentType.split(";", -1);
        if (!parts[0].trim().equalsIgnoreCase("application/json")) {
            throw new HttpException(415, "Content-Type must be application/json", Map.of());
        }
        String charset = null;
        for (int i = 1; i < parts.length; i++) {
            String parameter = parts[i].trim();
            int eq = parameter.indexOf('=');
            if (eq <= 0) {
                throw new HttpException(415, "Content-Type must be application/json with an optional charset parameter", Map.of());
            }
            String name = parameter.substring(0, eq).trim();
            String value = parameter.substring(eq + 1).trim();
            if (!name.equalsIgnoreCase("charset") || !isValidCharsetParameter(value) || charset != null) {
                throw new HttpException(415, "Content-Type must be application/json with an optional charset parameter", Map.of());
            }
            charset = value;
        }
    }

    /** Validates an RFC token or quoted-string value for a charset parameter. */
    private static boolean isValidCharsetParameter(String value) {
        if (value.isEmpty()) {
            return false;
        }
        if (value.charAt(0) == '"') {
            if (value.length() < 3 || value.charAt(value.length() - 1) != '"') {
                return false;
            }
            for (int i = 1; i < value.length() - 1; i++) {
                char c = value.charAt(i);
                if (c == '\\') {
                    if (i + 1 >= value.length() - 1) {
                        return false;
                    }
                    i++;
                    continue;
                }
                if (c == '"' || c < 0x20 || c == 0x7f) {
                    return false;
                }
            }
            return true;
        }
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            boolean alphanumeric = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9');
            boolean tokenPunctuation = "!#$%&'*+-.^_`|~".indexOf(c) >= 0;
            if (!alphanumeric && !tokenPunctuation) {
                return false;
            }
        }
        return true;
    }

    private byte[] readBoundedBody(HttpExchange exchange) throws IOException {
        long contentLength = parseContentLength(exchange);
        int limit = config.maxBodyBytes();
        if (contentLength > limit) {
            throw new HttpException(413, "Request body too large", Map.of());
        }
        String encoding = exchange.getRequestHeaders().getFirst("Content-Encoding");
        boolean gzip = encoding != null && !encoding.isBlank() && !encoding.equalsIgnoreCase("identity");
        if (gzip && !encoding.trim().equalsIgnoreCase("gzip")) {
            throw new HttpException(415, "Unsupported Content-Encoding", Map.of());
        }

        // Read the complete HTTP body through the raw limiter first. Compressed bodies without a
        // Content-Length (chunked uploads) must not be able to stream unlimited gzip headers or
        // empty members into a worker thread, and a decoder must not accept a valid member while
        // leaving unchecked bytes behind it.
        byte[] rawBytes;
        try (InputStream raw = new LimitedRawBodyStream(exchange.getRequestBody(), limit)) {
            rawBytes = raw.readAllBytes();
        } catch (RawBodyLimitExceededException e) {
            throw new HttpException(413, "Request body too large", Map.of());
        }
        if (!gzip) {
            return rawBytes;
        }
        return gunzipStrict(rawBytes, limit);
    }

    /**
     * Decompresses every concatenated gzip member and rejects trailing garbage, truncation,
     * checksum mismatches and decoded bodies over {@code limit}. The raw input has already been
     * bounded by {@link LimitedRawBodyStream}.
     */
    private static byte[] gunzipStrict(byte[] raw, int limit) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(8192);
        int pos = 0;
        int members = 0;
        byte[] buffer = new byte[8192];
        while (pos < raw.length) {
            members++;
            int headerStart = pos;
            if (raw.length - pos < 10) {
                throw invalidGzip();
            }
            int id1 = raw[pos] & 0xff;
            int id2 = raw[pos + 1] & 0xff;
            int method = raw[pos + 2] & 0xff;
            int flags = raw[pos + 3] & 0xff;
            if (id1 != 0x1f || id2 != 0x8b || method != 8 || (flags & 0xe0) != 0) {
                throw invalidGzip();
            }
            pos += 10;
            if ((flags & 0x04) != 0) { // FEXTRA
                if (raw.length - pos < 2) {
                    throw invalidGzip();
                }
                int extraLength = (raw[pos] & 0xff) | ((raw[pos + 1] & 0xff) << 8);
                pos += 2;
                if (raw.length - pos < extraLength) {
                    throw invalidGzip();
                }
                pos += extraLength;
            }
            if ((flags & 0x08) != 0) { // FNAME
                pos = skipZeroTerminated(raw, pos);
            }
            if ((flags & 0x10) != 0) { // FCOMMENT
                pos = skipZeroTerminated(raw, pos);
            }
            if ((flags & 0x02) != 0) { // FHCRC
                if (raw.length - pos < 2) {
                    throw invalidGzip();
                }
                CRC32 headerCrc = new CRC32();
                headerCrc.update(raw, headerStart, pos - headerStart);
                int expectedHeaderCrc = (raw[pos] & 0xff) | ((raw[pos + 1] & 0xff) << 8);
                if (((int) (headerCrc.getValue() & 0xffff)) != expectedHeaderCrc) {
                    throw invalidGzip();
                }
                pos += 2;
            }

            Inflater inflater = new Inflater(true);
            CRC32 crc = new CRC32();
            long memberSize = 0;
            try {
                inflater.setInput(raw, pos, raw.length - pos);
                while (!inflater.finished()) {
                    int produced;
                    try {
                        produced = inflater.inflate(buffer);
                    } catch (DataFormatException e) {
                        throw invalidGzip();
                    }
                    if (produced > 0) {
                        memberSize += produced;
                        if (memberSize > limit || out.size() + (long) produced > limit) {
                            throw new HttpException(413, "Request body too large", Map.of());
                        }
                        out.write(buffer, 0, produced);
                        crc.update(buffer, 0, produced);
                    } else if (!inflater.finished()) {
                        throw invalidGzip();
                    }
                }
                pos += (raw.length - pos) - inflater.getRemaining();
            } finally {
                inflater.end();
            }
            if (raw.length - pos < 8) {
                throw invalidGzip();
            }
            long expectedCrc = readUnsignedIntLittleEndian(raw, pos);
            long expectedSize = readUnsignedIntLittleEndian(raw, pos + 4);
            pos += 8;
            if (crc.getValue() != expectedCrc || (memberSize & 0xffffffffL) != expectedSize) {
                throw invalidGzip();
            }
        }
        if (members == 0) {
            throw invalidGzip();
        }
        return out.toByteArray();
    }

    private static int skipZeroTerminated(byte[] data, int start) {
        for (int i = start; i < data.length; i++) {
            if (data[i] == 0) {
                return i + 1;
            }
        }
        throw invalidGzip();
    }

    private static long readUnsignedIntLittleEndian(byte[] data, int offset) {
        return (data[offset] & 0xffL)
                | ((data[offset + 1] & 0xffL) << 8)
                | ((data[offset + 2] & 0xffL) << 16)
                | ((data[offset + 3] & 0xffL) << 24);
    }

    private static HttpException invalidGzip() {
        return new HttpException(400, "Invalid gzip body", Map.of());
    }

    /** Signals that the raw (possibly compressed) request stream exceeded the configured limit. */
    private static final class RawBodyLimitExceededException extends RuntimeException {
        RawBodyLimitExceededException() {
            super(null, null, false, false);
        }
    }

    /** Bounds bytes read from the network before they reach a gzip decoder or JSON parser. */
    private static final class LimitedRawBodyStream extends FilterInputStream {
        private final int limit;
        private int count;

        LimitedRawBodyStream(InputStream in, int limit) {
            super(in);
            this.limit = limit;
        }

        @Override
        public int read() throws IOException {
            int value = super.read();
            if (value >= 0) {
                add(1);
            }
            return value;
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws IOException {
            int read = super.read(buffer, offset, length);
            if (read > 0) {
                add(read);
            }
            return read;
        }

        private void add(int amount) {
            count += amount;
            if (count > limit) {
                throw new RawBodyLimitExceededException();
            }
        }
    }

    private static long parseContentLength(HttpExchange exchange) {
        String header = exchange.getRequestHeaders().getFirst("Content-Length");
        if (header == null) {
            return -1;
        }
        try {
            long value = Long.parseLong(header.trim());
            return value < 0 ? -1 : value;
        } catch (NumberFormatException e) {
            throw new HttpException(400, "Invalid Content-Length", Map.of());
        }
    }

    private static String requireText(JsonNode node, String field) {
        JsonNode value = node.get(field);
        if (value == null || !value.isTextual()) {
            throw new HttpException(400, "'" + field + "' must be a string", Map.of());
        }
        return value.asText();
    }

    private static int requireInt(JsonNode node, String field, String displayName) {
        JsonNode value = node.get(field);
        if (value == null || !value.isIntegralNumber() || !value.canConvertToInt()) {
            throw new HttpException(400, "'" + displayName + "' must be a 32-bit integer", Map.of());
        }
        return value.asInt();
    }

    private static int parseInt(String value, String name) {
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException e) {
            throw new HttpException(400, "Invalid integer for " + name, Map.of());
        }
    }

    private static Map<String, String> parseQuery(String rawQuery) {
        if (rawQuery == null || rawQuery.isEmpty()) {
            return Map.of();
        }
        Map<String, String> result = new LinkedHashMap<>();
        for (String pair : rawQuery.split("&", -1)) {
            if (pair.isEmpty()) {
                continue;
            }
            int eq = pair.indexOf('=');
            String key = eq >= 0 ? pair.substring(0, eq) : pair;
            String value = eq >= 0 ? pair.substring(eq + 1) : "";
            String decodedKey;
            String decodedValue;
            try {
                decodedKey = URLDecoder.decode(key, StandardCharsets.UTF_8);
                decodedValue = URLDecoder.decode(value, StandardCharsets.UTF_8);
            } catch (IllegalArgumentException e) {
                throw new HttpException(400, "Invalid URL encoding", Map.of());
            }
            if (result.put(decodedKey, decodedValue) != null) {
                throw new HttpException(400, "Duplicate query parameter: " + decodedKey, Map.of());
            }
        }
        return result;
    }

    private static String requireQuery(Map<String, String> query, String key) {
        String value = query.get(key);
        if (value == null || value.isEmpty()) {
            throw new HttpException(400, "Missing query parameter: " + key, Map.of());
        }
        return value;
    }

    private void sendJson(HttpExchange exchange, int status, JsonNode body, Map<String, String> extraHeaders) throws IOException {
        byte[] bytes;
        try {
            bytes = mapper.writeValueAsBytes(body);
        } catch (JsonProcessingException e) {
            throw new IOException("Could not serialize JSON response", e);
        }
        sendBytes(exchange, status, JSON_CONTENT_TYPE, bytes, extraHeaders);
    }

    private void sendError(HttpExchange exchange, int status, String message, Map<String, String> extraHeaders) {
        try {
            ObjectNode body = mapper.createObjectNode();
            body.put("ok", false);
            body.put("error", message);
            Map<String, String> headers = new HashMap<>(extraHeaders);
            sendJson(exchange, status, body, headers);
        } catch (IOException e) {
            LOGGER.log(Level.FINE, "Could not send error response", e);
        }
    }

    private void sendBytes(HttpExchange exchange, int status, String contentType, byte[] body,
                           Map<String, String> extraHeaders) throws IOException {
        Headers headers = exchange.getResponseHeaders();
        headers.set("Content-Type", contentType);
        headers.set("X-Content-Type-Options", "nosniff");
        if (!extraHeaders.containsKey("Cache-Control")) {
            headers.set("Cache-Control", "no-store");
        }
        extraHeaders.forEach(headers::set);
        if ("HEAD".equals(exchange.getRequestMethod())) {
            exchange.sendResponseHeaders(status, -1);
            return;
        }
        exchange.sendResponseHeaders(status, body.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(body);
        }
    }

    private static byte[] loadViewer() {
        try (InputStream in = MapHttpHandler.class.getResourceAsStream("/web/index.html")) {
            if (in == null) {
                return "<!doctype html><title>Multiplayer Map</title><h1>Viewer not bundled</h1>".getBytes(StandardCharsets.UTF_8);
            }
            return in.readAllBytes();
        } catch (IOException e) {
            throw new IllegalStateException("Could not load bundled web viewer", e);
        }
    }

    private static final class HttpException extends RuntimeException {
        private final int status;
        private final Map<String, String> headers;

        HttpException(int status, String message, Map<String, String> headers) {
            super(message, null, false, false);
            this.status = status;
            this.headers = headers;
        }
    }
}
