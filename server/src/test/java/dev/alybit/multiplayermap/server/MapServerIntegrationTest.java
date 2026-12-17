package dev.alybit.multiplayermap.server;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.alybit.multiplayermap.common.ChunkPixels;
import dev.alybit.multiplayermap.common.Hashing;
import dev.alybit.multiplayermap.common.Protocol;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.CRC32;
import java.util.zip.GZIPOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MapServerIntegrationTest {
    private static final String PASSWORD = "integration-secret";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @TempDir
    Path tempDir;

    private MapServer server;
    private MutableClock clock;
    private HttpClient http;
    private String base;

    @BeforeEach
    void startServer() throws IOException {
        clock = new MutableClock(1_800_000_000_000L);
        ServerConfig config = new ServerConfig(
                "127.0.0.1", 0, tempDir.resolve("data"), Hashing.sha256(PASSWORD), true,
                60, 1000, false, 4096, 16, 8, 4);
        server = new MapServer(config, clock);
        server.start();
        base = "http://127.0.0.1:" + server.port();
        http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    }

    @AfterEach
    void stopServer() {
        if (server != null) {
            server.close();
        }
    }

    private HttpResponse<byte[]> get(String path, boolean auth) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(base + path)).timeout(Duration.ofSeconds(5)).GET();
        if (auth) {
            builder.header("Authorization", "Bearer " + PASSWORD);
        }
        return http.send(builder.build(), HttpResponse.BodyHandlers.ofByteArray());
    }

    private HttpResponse<byte[]> post(String path, String token, String contentType, String contentEncoding, byte[] body) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(base + path))
                .timeout(Duration.ofSeconds(5))
                .POST(HttpRequest.BodyPublishers.ofByteArray(body));
        if (token != null) {
            builder.header("Authorization", "Bearer " + token);
        }
        if (contentType != null) {
            builder.header("Content-Type", contentType);
        }
        if (contentEncoding != null) {
            builder.header("Content-Encoding", contentEncoding);
        }
        return http.send(builder.build(), HttpResponse.BodyHandlers.ofByteArray());
    }

    private JsonNode json(HttpResponse<byte[]> response) throws Exception {
        return MAPPER.readTree(response.body());
    }

    private static byte[] solidPixels(int argb) {
        int[] argbPixels = new int[Protocol.PIXELS_PER_CHUNK];
        java.util.Arrays.fill(argbPixels, argb);
        return ChunkPixels.fromArgb(argbPixels);
    }

    private String uploadBody(String world, String dimension, int x, int z, byte[] pixels) throws Exception {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("protocol", Protocol.VERSION);
        root.put("world", world);
        root.put("dimension", dimension);
        Map<String, Object> chunk = new LinkedHashMap<>();
        chunk.put("x", x);
        chunk.put("z", z);
        chunk.put("pixels", Base64.getEncoder().encodeToString(pixels));
        root.put("chunks", java.util.List.of(chunk));
        return MAPPER.writeValueAsString(root);
    }

    private static byte[] gzip(byte[] input) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (GZIPOutputStream gzip = new GZIPOutputStream(out)) {
            gzip.write(input);
        }
        return out.toByteArray();
    }

    private static String enc(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private HttpResponse<byte[]> upload(String body, boolean gzip) throws Exception {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        return post(Protocol.PATH_INGEST, PASSWORD, "application/json",
                gzip ? "gzip" : null, gzip ? gzip(bytes) : bytes);
    }

    private String tilePath(String world, String dim, int rx, int rz) {
        return Protocol.PATH_TILE + "?world=" + enc(world) + "&dimension=" + enc(dim) + "&rx=" + rx + "&rz=" + rz;
    }

    private String uploadBodyMany(String world, String dimension, List<int[]> coords, List<byte[]> pixelsList) throws Exception {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("protocol", Protocol.VERSION);
        root.put("world", world);
        root.put("dimension", dimension);
        List<Map<String, Object>> chunks = new ArrayList<>();
        for (int i = 0; i < coords.size(); i++) {
            Map<String, Object> chunk = new LinkedHashMap<>();
            chunk.put("x", coords.get(i)[0]);
            chunk.put("z", coords.get(i)[1]);
            chunk.put("pixels", Base64.getEncoder().encodeToString(pixelsList.get(i)));
            chunks.add(chunk);
        }
        root.put("chunks", chunks);
        return MAPPER.writeValueAsString(root);
    }

    /** Adds a gzip FEXTRA header field so the compressed body is large while the JSON is valid. */
    private static byte[] gzipWithExtraPadding(byte[] input, int extraLength) throws IOException {
        byte[] gzip = gzip(input);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] header = java.util.Arrays.copyOf(gzip, 10);
        header[3] |= 0x04; // FEXTRA flag
        out.write(header);
        out.write(extraLength & 0xff);
        out.write((extraLength >>> 8) & 0xff);
        out.write(new byte[extraLength]);
        out.write(gzip, 10, gzip.length - 10);
        return out.toByteArray();
    }

    private Path regionFile(String world, String dimension, int rx, int rz) {
        String worldDir = Base64.getUrlEncoder().withoutPadding().encodeToString(world.getBytes(StandardCharsets.UTF_8));
        String dimDir = Base64.getUrlEncoder().withoutPadding().encodeToString(dimension.getBytes(StandardCharsets.UTF_8));
        return tempDir.resolve("data").resolve("worlds").resolve(worldDir).resolve(dimDir)
                .resolve("r." + rx + "." + rz + ".mpmap");
    }

    private HttpResponse<byte[]> postStreaming(String path, String token, String contentType, String contentEncoding,
                                               byte[] body) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create(base + path))
                .timeout(Duration.ofSeconds(10))
                .header("Authorization", "Bearer " + token)
                .header("Content-Type", contentType)
                .header("Content-Encoding", contentEncoding)
                .POST(HttpRequest.BodyPublishers.ofInputStream(() -> new ByteArrayInputStream(body)))
                .build();
        return http.send(request, HttpResponse.BodyHandlers.ofByteArray());
    }

    @Test
    void healthAndViewerArePublicButInfoRequiresAuth() throws Exception {
        HttpResponse<byte[]> health = get(Protocol.PATH_HEALTH, false);
        assertEquals(200, health.statusCode());
        assertTrue(json(health).get("ok").asBoolean());
        assertEquals("multiplayer-map-server", json(health).get("service").asText());
        assertNotNull(health.headers().firstValue("X-Content-Type-Options").orElse(null));

        HttpResponse<byte[]> viewer = get("/", false);
        assertEquals(200, viewer.statusCode());
        assertTrue(viewer.headers().firstValue("Content-Type").orElse("").startsWith("text/html"));
        assertTrue(new String(viewer.body(), StandardCharsets.UTF_8).contains("Multiplayer Map"));

        HttpResponse<byte[]> unauthorized = get(Protocol.PATH_INFO, false);
        assertEquals(401, unauthorized.statusCode());
        assertEquals("Bearer realm=\"multiplayer-map\"", unauthorized.headers().firstValue("WWW-Authenticate").orElse(""));
        assertFalse(json(unauthorized).get("ok").asBoolean());
        assertEquals(401, get(Protocol.PATH_WORLDS, false).statusCode());

        HttpResponse<byte[]> wrong = get(Protocol.PATH_INFO + "?x=1", false);
        assertEquals(401, wrong.statusCode());

        HttpRequest wrongTokenRequest = HttpRequest.newBuilder(URI.create(base + Protocol.PATH_INFO))
                .header("Authorization", "Bearer wrong-token").GET().build();
        assertEquals(401, http.send(wrongTokenRequest, HttpResponse.BodyHandlers.ofByteArray()).statusCode());

        HttpRequest basicRequest = HttpRequest.newBuilder(URI.create(base + Protocol.PATH_INFO))
                .header("Authorization", "Basic " + Base64.getEncoder().encodeToString(("x:" + PASSWORD).getBytes(StandardCharsets.UTF_8)))
                .GET().build();
        assertEquals(401, http.send(basicRequest, HttpResponse.BodyHandlers.ofByteArray()).statusCode());

        HttpResponse<byte[]> info = get(Protocol.PATH_INFO, true);
        assertEquals(200, info.statusCode());
        JsonNode infoJson = json(info);
        assertEquals(1, infoJson.get("protocol").asInt());
        assertEquals(3600, infoJson.get("staleAfterSeconds").asLong());
        assertEquals(256, infoJson.get("tileSize").asInt());
        assertEquals(128, infoJson.get("maxChunksPerUpload").asInt());
        assertEquals(clock.millis(), infoJson.get("serverTime").asLong());
    }

    @Test
    void rejectsWrongMethodsAndUnknownRoutes() throws Exception {
        HttpResponse<byte[]> wrongMethod = post(Protocol.PATH_INFO, PASSWORD, null, null, new byte[0]);
        assertEquals(405, wrongMethod.statusCode());
        assertEquals("GET", wrongMethod.headers().firstValue("Allow").orElse(""));

        HttpResponse<byte[]> unknown = get("/api/v1/nope", false);
        assertEquals(404, unknown.statusCode());

        HttpResponse<byte[]> missing = get(Protocol.PATH_TILE, true);
        assertEquals(400, missing.statusCode());
    }

    @Test
    void ingestFreshnessTileAndMetaFlow() throws Exception {
        String world = "mc.example.org";
        String dim = "minecraft:overworld";
        byte[] red = solidPixels(0xffff0000);
        byte[] blue = solidPixels(0xff0000ff);

        HttpResponse<byte[]> first = upload(uploadBody(world, dim, 1, 2, red), true);
        assertEquals(200, first.statusCode(), new String(first.body(), StandardCharsets.UTF_8));
        JsonNode firstJson = json(first);
        assertEquals(1, firstJson.get("accepted").asInt());
        assertEquals(0, firstJson.get("rejected").asInt());
        assertEquals(3600, firstJson.get("staleAfterSeconds").asLong());

        clock.advanceMillis(5000);
        HttpResponse<byte[]> second = upload(uploadBody(world, dim, 1, 2, blue), false);
        assertEquals(200, second.statusCode());
        clock.advanceMillis(1000);

        String freshnessPath = Protocol.PATH_FRESHNESS + "?world=" + enc(world) + "&dimension=" + enc(dim) + "&regions=0,0";
        HttpResponse<byte[]> freshness = get(freshnessPath, true);
        assertEquals(200, freshness.statusCode());
        JsonNode fJson = json(freshness);
        JsonNode regions = fJson.get("regions");
        assertEquals(1, regions.size());
        assertEquals(1, regions.get(0).get("chunks").size());
        JsonNode chunkMeta = regions.get(0).get("chunks").get(0);
        assertEquals(1, chunkMeta.get("x").asInt());
        assertEquals(2, chunkMeta.get("z").asInt());
        assertEquals(clock.millis() - 1000, chunkMeta.get("updatedAt").asLong());
        assertEquals(Hashing.chunkHashHex(blue), chunkMeta.get("hash").asText());

        HttpResponse<byte[]> emptyFreshness = get(Protocol.PATH_FRESHNESS + "?world=" + enc(world) + "&dimension=" + enc(dim) + "&regions=5,5", true);
        assertEquals(200, emptyFreshness.statusCode());
        assertEquals(0, json(emptyFreshness).get("regions").get(0).get("chunks").size());

        HttpResponse<byte[]> tileResponse = get(tilePath(world, dim, 0, 0), true);
        assertEquals(200, tileResponse.statusCode());
        assertEquals("image/png", tileResponse.headers().firstValue("Content-Type").orElse(""));
        assertEquals("1", tileResponse.headers().firstValue("X-Map-Chunks").orElse(""));
        String etag = tileResponse.headers().firstValue("ETag").orElse("");
        assertTrue(etag.startsWith("\"") && etag.endsWith("\""));
        BufferedImage image = ImageIO.read(new ByteArrayInputStream(tileResponse.body()));
        assertEquals(Protocol.TILE_PIXELS, image.getWidth());
        assertEquals(0xff0000ff, image.getRGB(16, 32));
        assertEquals(0xff0000ff, image.getRGB(31, 47));
        assertEquals(0, image.getRGB(0, 0) >>> 24);

        HttpRequest conditional = HttpRequest.newBuilder(URI.create(base + tilePath(world, dim, 0, 0)))
                .header("Authorization", "Bearer " + PASSWORD)
                .header("If-None-Match", etag)
                .GET().build();
        HttpResponse<byte[]> notModified = http.send(conditional, HttpResponse.BodyHandlers.ofByteArray());
        assertEquals(304, notModified.statusCode());
        assertEquals(etag, notModified.headers().firstValue("ETag").orElse(""));

        // A new upload invalidates the cached tile; the ETag changes.
        HttpResponse<byte[]> third = upload(uploadBody(world, dim, 1, 2, red), false);
        assertEquals(200, third.statusCode());
        HttpResponse<byte[]> changedTile = get(tilePath(world, dim, 0, 0), true);
        assertEquals(200, changedTile.statusCode());
        String newEtag = changedTile.headers().firstValue("ETag").orElse("");
        assertNotEquals(etag, newEtag);
        BufferedImage changedImage = ImageIO.read(new ByteArrayInputStream(changedTile.body()));
        assertEquals(0xffff0000, changedImage.getRGB(16, 32));

        HttpResponse<byte[]> meta = get(Protocol.PATH_META + "?world=" + enc(world), true);
        assertEquals(200, meta.statusCode());
        JsonNode dims = json(meta).get("dimensions");
        assertEquals(1, dims.size());
        assertEquals(dim, dims.get(0).get("dimension").asText());
        assertEquals(1, dims.get(0).get("chunks").asInt());
        assertEquals(1, dims.get(0).get("regions").asInt());
        assertEquals(clock.millis(), dims.get(0).get("lastUpdatedAt").asLong());

        // A second dimension is listed separately.
        HttpResponse<byte[]> nether = upload(uploadBody(world, "minecraft:the_nether", 0, 0, red), false);
        assertEquals(200, nether.statusCode());
        JsonNode dimsAfter = json(get(Protocol.PATH_META + "?world=" + enc(world), true)).get("dimensions");
        assertEquals(2, dimsAfter.size());

        HttpResponse<byte[]> worldsResponse = get(Protocol.PATH_WORLDS, true);
        assertEquals(200, worldsResponse.statusCode());
        JsonNode worlds = json(worldsResponse).get("worlds");
        assertEquals(1, worlds.size());
        assertEquals(world, worlds.get(0).get("world").asText());
        assertEquals(2, worlds.get(0).get("dimensions").size());
        assertTrue(json(worldsResponse).get("serverTime").asLong() > 0);
    }

    @Test
    void worldsEndpointSupportsBoundedPagination() throws Exception {
        byte[] pixels = solidPixels(0xff112233);
        for (String world : new String[]{"world-a", "world-b", "world-c"}) {
            assertEquals(200, upload(uploadBody(world, "d:dim", 0, 0, pixels), false).statusCode());
        }

        HttpResponse<byte[]> middle = get(Protocol.PATH_WORLDS + "?limit=1&offset=1", true);
        assertEquals(200, middle.statusCode());
        JsonNode middleJson = json(middle);
        assertEquals(3, middleJson.get("total").asInt());
        assertEquals(1, middleJson.get("offset").asInt());
        assertEquals(1, middleJson.get("worlds").size());
        assertEquals("world-b", middleJson.get("worlds").get(0).get("world").asText());

        HttpResponse<byte[]> tail = get(Protocol.PATH_WORLDS + "?limit=2&offset=2", true);
        assertEquals(200, tail.statusCode());
        assertEquals(1, json(tail).get("worlds").size());
        assertEquals("world-c", json(tail).get("worlds").get(0).get("world").asText());

        assertEquals(400, get(Protocol.PATH_WORLDS + "?limit=0", true).statusCode());
        assertEquals(400, get(Protocol.PATH_WORLDS + "?limit=501", true).statusCode());
        assertEquals(400, get(Protocol.PATH_WORLDS + "?offset=-1", true).statusCode());
        assertEquals(400, get(Protocol.PATH_WORLDS + "?offset=x", true).statusCode());
        assertEquals(3, json(get(Protocol.PATH_WORLDS, true)).get("worlds").size());
    }

    @Test
    void ingestRejectsBadPayloadsWithoutStoringAnything() throws Exception {
        String world = "w";
        String dim = "d:dim";
        byte[] pixels = solidPixels(0xff00ff00);

        assertEquals(401, post(Protocol.PATH_INGEST, null, "application/json", null,
                uploadBody(world, dim, 0, 0, pixels).getBytes(StandardCharsets.UTF_8)).statusCode());
        assertEquals(401, post(Protocol.PATH_INGEST, "nope", "application/json", null,
                uploadBody(world, dim, 0, 0, pixels).getBytes(StandardCharsets.UTF_8)).statusCode());
        assertEquals(415, post(Protocol.PATH_INGEST, PASSWORD, "text/plain", null,
                uploadBody(world, dim, 0, 0, pixels).getBytes(StandardCharsets.UTF_8)).statusCode());
        assertEquals(415, post(Protocol.PATH_INGEST, PASSWORD, "application/json", "br",
                uploadBody(world, dim, 0, 0, pixels).getBytes(StandardCharsets.UTF_8)).statusCode());
        assertEquals(415, post(Protocol.PATH_INGEST, PASSWORD, "application/jsonp", null,
                uploadBody(world, dim, 0, 0, pixels).getBytes(StandardCharsets.UTF_8)).statusCode());
        assertEquals(415, post(Protocol.PATH_INGEST, PASSWORD, "application/json-invalid; charset=utf-8", null,
                uploadBody(world, dim, 0, 0, pixels).getBytes(StandardCharsets.UTF_8)).statusCode());
        assertEquals(415, post(Protocol.PATH_INGEST, PASSWORD, "application/json; profile=other", null,
                uploadBody(world, dim, 0, 0, pixels).getBytes(StandardCharsets.UTF_8)).statusCode());
        assertEquals(415, post(Protocol.PATH_INGEST, PASSWORD, "application/json; charset=utf-8; profile=other", null,
                uploadBody(world, dim, 0, 0, pixels).getBytes(StandardCharsets.UTF_8)).statusCode());
        assertEquals(415, post(Protocol.PATH_INGEST, PASSWORD, "application/json; charset=", null,
                uploadBody(world, dim, 0, 0, pixels).getBytes(StandardCharsets.UTF_8)).statusCode());
        assertEquals(415, post(Protocol.PATH_INGEST, PASSWORD, "application/json; charset=\"utf-8", null,
                uploadBody(world, dim, 0, 0, pixels).getBytes(StandardCharsets.UTF_8)).statusCode());
        assertEquals(415, post(Protocol.PATH_INGEST, PASSWORD, "application/json; charset=ut f8", null,
                uploadBody(world, dim, 0, 0, pixels).getBytes(StandardCharsets.UTF_8)).statusCode());
        assertEquals(415, post(Protocol.PATH_INGEST, PASSWORD, "application/json; charset=\"\"", null,
                uploadBody(world, dim, 0, 0, pixels).getBytes(StandardCharsets.UTF_8)).statusCode());
        // Quoted charset values with a closing quote remain valid.
        assertEquals(400, post(Protocol.PATH_INGEST, PASSWORD, "application/json; charset=\"utf-8\"", null,
                "{not json".getBytes(StandardCharsets.UTF_8)).statusCode());
        // Charset parameters are allowed after the exact media type.
        assertEquals(400, post(Protocol.PATH_INGEST, PASSWORD, "application/json; charset=utf-8", null,
                "{not json".getBytes(StandardCharsets.UTF_8)).statusCode());
        assertEquals(400, post(Protocol.PATH_INGEST, PASSWORD, "application/json", "gzip",
                "not-gzip".getBytes(StandardCharsets.UTF_8)).statusCode());
        assertEquals(400, upload("{not json", false).statusCode());
        assertEquals(400, upload("[]", false).statusCode());

        assertEquals(400, upload(uploadBody("../evil", dim, 0, 0, pixels), false).statusCode());
        assertEquals(400, upload(uploadBody("bad world", dim, 0, 0, pixels), false).statusCode());
        assertEquals(400, upload(uploadBody(world, "Not A Dimension", 0, 0, pixels), false).statusCode());
        assertEquals(400, upload(uploadBody(world, dim, 0, 0, new byte[10]), false).statusCode());

        String wrongProtocol = uploadBody(world, dim, 0, 0, pixels).replace("\"protocol\":1", "\"protocol\":2");
        assertEquals(400, upload(wrongProtocol, false).statusCode());

        String outOfBounds = uploadBody(world, dim, 0, 0, pixels).replace("\"x\":0", "\"x\":99999999");
        assertEquals(400, upload(outOfBounds, false).statusCode());

        String emptyChunks = "{\"protocol\":1,\"world\":\"w\",\"dimension\":\"d:dim\",\"chunks\":[]}";
        assertEquals(400, upload(emptyChunks, false).statusCode());

        String notBase64 = uploadBody(world, dim, 0, 0, pixels).replace(
                Base64.getEncoder().encodeToString(pixels), "!!!not-base64!!!");
        assertEquals(400, upload(notBase64, false).statusCode());

        String wrongCount = "{\"protocol\":1,\"world\":\"w\",\"dimension\":\"d:dim\",\"chunks\":[{\"x\":0,\"z\":0,\"pixels\":\""
                + Base64.getEncoder().encodeToString(pixels) + "\"},{\"x\":1,\"z\":0,\"pixels\":\"AA==\"}]}";
        assertEquals(400, upload(wrongCount, false).statusCode());

        // A rejected batch must not partially write.
        JsonNode meta = json(get(Protocol.PATH_META + "?world=" + enc(world), true));
        assertEquals(0, meta.get("dimensions").size());
        HttpResponse<byte[]> emptyTile = get(tilePath(world, dim, 0, 0), true);
        assertEquals(200, emptyTile.statusCode());
        assertTrue(emptyTile.headers().firstValue("X-Map-Chunks").orElse("").equals("0"));
    }

    @Test
    void oversizedBodiesAreRejectedBeforeAndAfterDecompression() throws Exception {
        byte[] pixels = solidPixels(0xffabcdef);
        String bigBody = uploadBody("w", "d:dim", 0, 0, pixels);
        // The plain upload fits in 4096 bytes, but a gzip bomb decompressing to >4096 must not.
        String padded = bigBody.replace("}", ",\"padding\":\"" + "x".repeat(5000) + "\"}");
        HttpResponse<byte[]> plainTooLarge = upload(padded, false);
        assertEquals(413, plainTooLarge.statusCode());

        HttpResponse<byte[]> gzipTooLarge = upload(padded, true);
        assertEquals(413, gzipTooLarge.statusCode());

        // Invalid content-length handling is delegated to the HTTP client; a valid gzip body still works.
        assertEquals(200, upload(bigBody, true).statusCode());
    }

    @Test
    void rawCompressedBodyIsBoundedWithoutContentLength() throws Exception {
        byte[] pixels = solidPixels(0xffabcdef);
        String smallBody = uploadBody("rawlimit", "d:dim", 0, 0, pixels);
        byte[] compressed = gzip(smallBody.getBytes(StandardCharsets.UTF_8));
        assertTrue(compressed.length < 4096);

        // Valid gzip + valid JSON that decompresses to < 4096 bytes, but whose raw FEXTRA header
        // pushes the compressed stream over the 4096-byte raw limit. Sent chunked (no Content-Length).
        byte[] padded = gzipWithExtraPadding(smallBody.getBytes(StandardCharsets.UTF_8), 5000);
        assertTrue(padded.length > 4096);
        HttpResponse<byte[]> rawTooLarge = postStreaming(Protocol.PATH_INGEST, PASSWORD, "application/json", "gzip", padded);
        assertEquals(413, rawTooLarge.statusCode());

        // A normal small chunked gzip upload still succeeds.
        HttpResponse<byte[]> accepted = postStreaming(Protocol.PATH_INGEST, PASSWORD, "application/json", "gzip", compressed);
        assertEquals(200, accepted.statusCode());
        assertEquals(1, json(accepted).get("accepted").asInt());

        // A valid gzip member followed by trailing garbage must not be accepted as complete.
        byte[] withTrailingGarbage = new byte[compressed.length + 7];
        System.arraycopy(compressed, 0, withTrailingGarbage, 0, compressed.length);
        System.arraycopy("garbage".getBytes(StandardCharsets.UTF_8), 0, withTrailingGarbage, compressed.length, 7);
        HttpResponse<byte[]> trailing = postStreaming(Protocol.PATH_INGEST, PASSWORD, "application/json", "gzip", withTrailingGarbage);
        assertEquals(400, trailing.statusCode());

        // An empty first gzip member followed by the valid upload member remains valid.
        byte[] emptyMember = gzip(new byte[0]);
        byte[] concatenated = new byte[emptyMember.length + compressed.length];
        System.arraycopy(emptyMember, 0, concatenated, 0, emptyMember.length);
        System.arraycopy(compressed, 0, concatenated, emptyMember.length, compressed.length);
        HttpResponse<byte[]> twoMembers = postStreaming(Protocol.PATH_INGEST, PASSWORD, "application/json", "gzip", concatenated);
        assertEquals(200, twoMembers.statusCode());
        assertEquals(1, json(twoMembers).get("accepted").asInt());
    }

    @Test
    void invalidTokenFormatsAreRejectedEvenWhenDigestMatches() throws Exception {
        String[] malformed = {"has space", "a".repeat(257)}; // tab/control chars are covered directly in AuthServiceTest
        for (int i = 0; i < malformed.length; i++) {
            String token = malformed[i];
            ServerConfig configWithMatchingDigest = new ServerConfig(
                    "127.0.0.1", 0, tempDir.resolve("token-format-" + i), Hashing.sha256(token), true,
                    60, 1000, false, 4096, 16, 8, 2);
            try (MapServer tokenServer = new MapServer(configWithMatchingDigest, clock)) {
                tokenServer.start();
                String tokenBase = "http://127.0.0.1:" + tokenServer.port();
                HttpResponse<byte[]> response = http.send(HttpRequest.newBuilder(URI.create(tokenBase + Protocol.PATH_INFO))
                        .header("Authorization", "Bearer " + token).GET().build(),
                        HttpResponse.BodyHandlers.ofByteArray());
                assertEquals(401, response.statusCode(), "token format should be rejected: " + token.length());
            }
        }
        // A matching printable token is accepted and proves the digest setup works for the control.
        String printable = "tilde~ok";
        ServerConfig printableConfig = new ServerConfig(
                "127.0.0.1", 0, tempDir.resolve("token-format-control"), Hashing.sha256(printable), true,
                60, 1000, false, 4096, 16, 8, 2);
        try (MapServer printableServer = new MapServer(printableConfig, clock)) {
            printableServer.start();
            String printableBase = "http://127.0.0.1:" + printableServer.port();
            HttpResponse<byte[]> ok = http.send(HttpRequest.newBuilder(URI.create(printableBase + Protocol.PATH_INFO))
                    .header("Authorization", "Bearer " + printable).GET().build(),
                    HttpResponse.BodyHandlers.ofByteArray());
            assertEquals(200, ok.statusCode());
        }
        // Even with the right character format, the wrong password is unauthorized.
        HttpRequest request = HttpRequest.newBuilder(URI.create(base + Protocol.PATH_INFO))
                .header("Authorization", "Bearer not-the-password").GET().build();
        assertEquals(401, http.send(request, HttpResponse.BodyHandlers.ofByteArray()).statusCode());
    }

    @Test
    void partialWriteFailureReturns500AndStillInvalidatesCommittedRegions() throws Exception {
        String world = "partial.example.org";
        String dim = "minecraft:overworld";
        byte[] red = solidPixels(0xffff0000);
        byte[] blue = solidPixels(0xff0000ff);

        // Initial batch spans regions (0,0) and (1,0); warm the tile cache and stats.
        HttpResponse<byte[]> initial = upload(uploadBodyMany(world, dim,
                List.of(new int[]{0, 0}, new int[]{16, 0}), List.of(red, red)), false);
        assertEquals(200, initial.statusCode());
        HttpResponse<byte[]> cachedTile = get(tilePath(world, dim, 0, 0), true);
        assertEquals(200, cachedTile.statusCode());
        assertEquals(0xffff0000, ImageIO.read(new ByteArrayInputStream(cachedTile.body())).getRGB(0, 0));

        // Make region (1,0) unwritable by replacing its file with a non-empty directory.
        Path blocked = regionFile(world, dim, 1, 0);
        Files.delete(blocked);
        Files.createDirectory(blocked);
        Files.writeString(blocked.resolve("blocker"), "x");

        HttpResponse<byte[]> failed = upload(uploadBodyMany(world, dim,
                List.of(new int[]{0, 0}, new int[]{16, 0}), List.of(blue, blue)), false);
        assertEquals(500, failed.statusCode());
        assertFalse(json(failed).get("ok").asBoolean());

        // Region (0,0) was committed before region (1,0) failed: its tile and stats must be fresh.
        HttpResponse<byte[]> updatedTile = get(tilePath(world, dim, 0, 0), true);
        assertEquals(200, updatedTile.statusCode());
        assertEquals(0xff0000ff, ImageIO.read(new ByteArrayInputStream(updatedTile.body())).getRGB(0, 0));
        JsonNode statsAfterFailure = json(get(Protocol.PATH_META + "?world=" + enc(world), true)).get("dimensions").get(0);
        assertEquals(1, statsAfterFailure.get("chunks").asInt());
        assertEquals(1, statsAfterFailure.get("regions").asInt());

        // Repair the blocked region, retry the same batch, and verify everything converges.
        Files.delete(blocked.resolve("blocker"));
        Files.delete(blocked);
        HttpResponse<byte[]> retried = upload(uploadBodyMany(world, dim,
                List.of(new int[]{0, 0}, new int[]{16, 0}), List.of(blue, blue)), false);
        assertEquals(200, retried.statusCode());
        JsonNode repaired = json(get(Protocol.PATH_META + "?world=" + enc(world), true)).get("dimensions").get(0);
        assertEquals(2, repaired.get("chunks").asInt());
        assertEquals(2, repaired.get("regions").asInt());
        HttpResponse<byte[]> regionOne = get(tilePath(world, dim, 1, 0), true);
        assertEquals(200, regionOne.statusCode());
        assertEquals(0xff0000ff, ImageIO.read(new ByteArrayInputStream(regionOne.body())).getRGB(0, 0));
    }

    @Test
    void overviewRendersExploredBoundsAndRevalidates() throws Exception {
        String world = "overview.example.org";
        String dim = "minecraft:overworld";
        assertEquals(401, get(Protocol.PATH_OVERVIEW + "?world=" + enc(world) + "&dimension=" + enc(dim), false).statusCode());
        assertEquals(404, get(Protocol.PATH_OVERVIEW + "?world=" + enc(world) + "&dimension=" + enc(dim), true).statusCode());
        assertEquals(400, get(Protocol.PATH_OVERVIEW + "?world=bad%20world&dimension=" + enc(dim), true).statusCode());

        byte[] red = solidPixels(0xffff0000);
        byte[] green = solidPixels(0xff00ff00);
        byte[] blue = solidPixels(0xff0000ff);
        assertEquals(200, upload(uploadBodyMany(world, dim,
                List.of(new int[]{0, 0}, new int[]{16, 0}), List.of(red, green)), false).statusCode());

        String overviewPath = Protocol.PATH_OVERVIEW + "?world=" + enc(world) + "&dimension=" + enc(dim);
        HttpResponse<byte[]> response = get(overviewPath, true);
        assertEquals(200, response.statusCode());
        assertEquals("image/png", response.headers().firstValue("Content-Type").orElse(""));
        assertEquals("512", response.headers().firstValue("X-Map-Width").orElse(""));
        assertEquals("0", response.headers().firstValue("X-Map-Min-X").orElse(""));
        assertEquals("272", response.headers().firstValue("X-Map-Max-X").orElse(""));
        assertEquals("0", response.headers().firstValue("X-Map-Min-Z").orElse(""));
        assertEquals("16", response.headers().firstValue("X-Map-Max-Z").orElse(""));
        String etag = response.headers().firstValue("ETag").orElse("");
        BufferedImage overview = ImageIO.read(new ByteArrayInputStream(response.body()));
        assertEquals(512, overview.getWidth());
        // Explored chunk bounds are x=0..16 inclusive (272 blocks) and z=0 (16 blocks): 512x30 px.
        int expectedHeight = (int) Math.round(16.0 * 512 / 272);
        assertEquals(Integer.toString(expectedHeight), response.headers().firstValue("X-Map-Height").orElse(""));
        assertEquals(expectedHeight, overview.getHeight());
        assertEquals(0xffff0000, overview.getRGB(5, 5));
        assertEquals(0xff00ff00, overview.getRGB(500, 5));
        assertEquals(0xff00ff00, overview.getRGB(500, expectedHeight - 1));

        HttpRequest conditional = HttpRequest.newBuilder(URI.create(base + overviewPath))
                .header("Authorization", "Bearer " + PASSWORD)
                .header("If-None-Match", etag)
                .GET().build();
        HttpResponse<byte[]> notModified = http.send(conditional, HttpResponse.BodyHandlers.ofByteArray());
        assertEquals(304, notModified.statusCode());
        assertEquals(etag, notModified.headers().firstValue("ETag").orElse(""));
        assertEquals("0", notModified.headers().firstValue("X-Map-Min-X").orElse(""));
        assertEquals("272", notModified.headers().firstValue("X-Map-Max-X").orElse(""));

        // Uploading a new colour invalidates the overview and changes the ETag.
        assertEquals(200, upload(uploadBody(world, dim, 16, 0, blue), false).statusCode());
        HttpResponse<byte[]> changed = get(overviewPath, true);
        assertEquals(200, changed.statusCode());
        assertNotEquals(etag, changed.headers().firstValue("ETag").orElse(""));
        BufferedImage changedImage = ImageIO.read(new ByteArrayInputStream(changed.body()));
        assertEquals(0xff0000ff, changedImage.getRGB(500, 10));
    }

    @Test
    void gzipHeaderChecksumIsValidatedWhenPresent() throws Exception {
        byte[] pixels = solidPixels(0xff112233);
        byte[] gz = gzip(uploadBody("fhcrc-good.example.org", "d:dim", 0, 0, pixels)
                .getBytes(StandardCharsets.UTF_8));
        byte[] header = java.util.Arrays.copyOf(gz, 10);
        header[3] |= 0x02; // set FHCRC flag
        CRC32 headerCrc = new CRC32();
        headerCrc.update(header, 0, 10);
        int crc16 = (int) (headerCrc.getValue() & 0xffff);
        byte[] withHeaderCrc = new byte[gz.length + 2];
        System.arraycopy(header, 0, withHeaderCrc, 0, 10);
        withHeaderCrc[10] = (byte) (crc16 & 0xff);
        withHeaderCrc[11] = (byte) ((crc16 >>> 8) & 0xff);
        System.arraycopy(gz, 10, withHeaderCrc, 12, gz.length - 10);
        assertEquals(200, postStreaming(Protocol.PATH_INGEST, PASSWORD, "application/json", "gzip", withHeaderCrc).statusCode());

        byte[] badGz = gzip(uploadBody("fhcrc-bad.example.org", "d:dim", 0, 0, pixels)
                .getBytes(StandardCharsets.UTF_8));
        byte[] badHeader = java.util.Arrays.copyOf(badGz, 10);
        badHeader[3] |= 0x02;
        CRC32 badCrc = new CRC32();
        badCrc.update(badHeader, 0, 10);
        int good = (int) (badCrc.getValue() & 0xffff);
        byte[] bad = new byte[badGz.length + 2];
        System.arraycopy(badHeader, 0, bad, 0, 10);
        bad[10] = (byte) ((good ^ 0xff) & 0xff);
        bad[11] = (byte) ((good >>> 8) & 0xff);
        System.arraycopy(badGz, 10, bad, 12, badGz.length - 10);
        assertEquals(400, postStreaming(Protocol.PATH_INGEST, PASSWORD, "application/json", "gzip", bad).statusCode());
        JsonNode meta = json(get(Protocol.PATH_META + "?world=" + enc("fhcrc-bad.example.org"), true));
        assertEquals(0, meta.get("dimensions").size(), "a corrupt gzip header must not store any chunks");
    }

    @Test
    void overviewEtagChangesWhenOnlyBoundsExpand() throws Exception {
        String world = "overview-bounds.example.org";
        String dim = "minecraft:overworld";
        byte[] transparent = new byte[Protocol.CHUNK_PIXEL_BYTES];
        assertEquals(200, upload(uploadBody(world, dim, 0, 0, transparent), false).statusCode());
        String overviewPath = Protocol.PATH_OVERVIEW + "?world=" + enc(world) + "&dimension=" + enc(dim);
        HttpResponse<byte[]> first = get(overviewPath, true);
        assertEquals(200, first.statusCode());
        String oldEtag = first.headers().firstValue("ETag").orElse("");
        assertEquals("0", first.headers().firstValue("X-Map-Min-X").orElse(""));
        assertEquals("16", first.headers().firstValue("X-Map-Max-X").orElse(""));
        assertEquals("0", first.headers().firstValue("X-Map-Min-Z").orElse(""));
        assertEquals("16", first.headers().firstValue("X-Map-Max-Z").orElse(""));

        // Adding a transparent chunk at (-16,-16) keeps the bounds square and the all-transparent
        // PNG identical (512x512), while the bounds headers change.
        assertEquals(200, upload(uploadBody(world, dim, -16, -16, transparent), false).statusCode());
        HttpRequest conditional = HttpRequest.newBuilder(URI.create(base + overviewPath))
                .header("Authorization", "Bearer " + PASSWORD)
                .header("If-None-Match", oldEtag)
                .GET().build();
        HttpResponse<byte[]> expanded = http.send(conditional, HttpResponse.BodyHandlers.ofByteArray());
        assertEquals(200, expanded.statusCode(), "a bounds-only change must invalidate the old ETag");
        assertNotEquals(oldEtag, expanded.headers().firstValue("ETag").orElse(""));
        assertEquals("-256", expanded.headers().firstValue("X-Map-Min-X").orElse(""));
        assertEquals("16", expanded.headers().firstValue("X-Map-Max-X").orElse(""));
        assertEquals("-256", expanded.headers().firstValue("X-Map-Min-Z").orElse(""));
        assertEquals("16", expanded.headers().firstValue("X-Map-Max-Z").orElse(""));
        assertTrue(java.util.Arrays.equals(first.body(), expanded.body()),
                "the all-transparent PNG bytes should be unchanged; only the bounds changed");
    }

    @Test
    void clearedChunkIsStoredButTileReportsNoVisibleChunks() throws Exception {
        String world = "cleared.example.org";
        String dim = "minecraft:overworld";
        byte[] transparent = new byte[Protocol.CHUNK_PIXEL_BYTES];
        assertEquals(200, upload(uploadBody(world, dim, 0, 0, transparent), false).statusCode());
        HttpResponse<byte[]> tile = get(tilePath(world, dim, 0, 0), true);
        assertEquals(200, tile.statusCode());
        assertEquals("0", tile.headers().firstValue("X-Map-Chunks").orElse(""));
        BufferedImage image = ImageIO.read(new ByteArrayInputStream(tile.body()));
        assertEquals(0, image.getRGB(0, 0) >>> 24);
        JsonNode meta = json(get(Protocol.PATH_META + "?world=" + enc(world), true));
        assertEquals(1, meta.get("dimensions").get(0).get("chunks").asInt());
        // Freshness metadata still lists the chunk so clients do not loop re-uploading it.
        JsonNode fresh = json(get(Protocol.PATH_FRESHNESS + "?world=" + enc(world) + "&dimension=" + enc(dim) + "&regions=0,0", true));
        assertEquals(1, fresh.get("regions").get(0).get("chunks").size());
    }

    @Test
    void freshnessValidationRejectsBadOrTooManyRegions() throws Exception {
        String basePath = Protocol.PATH_FRESHNESS + "?world=w&dimension=d:dim&regions=";
        assertEquals(400, get(basePath, true).statusCode());
        assertEquals(400, get(basePath + "0", true).statusCode());
        assertEquals(400, get(basePath + "0,0;0,0", true).statusCode());
        assertEquals(400, get(basePath + "x,0", true).statusCode());
        assertEquals(400, get(basePath + "0,0;0,1;0,2;0,3;0,4;0,5;0,6;0,7;0,8;0,9;0,10;0,11;0,12;0,13;0,14;0,15;0,16", true).statusCode());
        assertEquals(400, get(basePath + "9999999,0", true).statusCode());

        StringBuilder manyValid = new StringBuilder();
        for (int i = 0; i < Protocol.MAX_REGIONS_PER_FRESHNESS_REQUEST; i++) {
            if (i > 0) {
                manyValid.append(';');
            }
            manyValid.append(i).append(",0");
        }
        HttpResponse<byte[]> ok = get(basePath + manyValid, true);
        assertEquals(200, ok.statusCode());
        assertEquals(Protocol.MAX_REGIONS_PER_FRESHNESS_REQUEST, json(ok).get("regions").size());

        assertEquals(400, get(Protocol.PATH_FRESHNESS + "?world=w&world=x&dimension=d:dim&regions=0,0", true).statusCode());
    }

    @Test
    void rateLimitReturns429AndRecoversAfterWindow() throws Exception {
        ServerConfig limitedConfig = new ServerConfig(
                "127.0.0.1", 0, tempDir.resolve("limited"), Hashing.sha256(PASSWORD), true,
                60, 3, false, 4096, 16, 8, 2);
        try (MapServer limited = new MapServer(limitedConfig, clock)) {
            limited.start();
            String limitedBase = "http://127.0.0.1:" + limited.port();
            for (int i = 0; i < 3; i++) {
                HttpResponse<byte[]> ok = http.send(HttpRequest.newBuilder(URI.create(limitedBase + Protocol.PATH_INFO))
                        .header("Authorization", "Bearer " + PASSWORD).GET().build(), HttpResponse.BodyHandlers.ofByteArray());
                assertEquals(200, ok.statusCode());
            }
            HttpResponse<byte[]> blocked = http.send(HttpRequest.newBuilder(URI.create(limitedBase + Protocol.PATH_INFO))
                    .header("Authorization", "Bearer " + PASSWORD).GET().build(), HttpResponse.BodyHandlers.ofByteArray());
            assertEquals(429, blocked.statusCode());
            long retryAfter = Long.parseLong(blocked.headers().firstValue("Retry-After").orElse("0"));
            assertTrue(retryAfter >= 1 && retryAfter <= 60);

            // Health checks do not consume API quota.
            assertEquals(200, http.send(HttpRequest.newBuilder(URI.create(limitedBase + Protocol.PATH_HEALTH)).GET().build(),
                    HttpResponse.BodyHandlers.ofByteArray()).statusCode());

            clock.advanceMillis(60_001);
            HttpResponse<byte[]> recovered = http.send(HttpRequest.newBuilder(URI.create(limitedBase + Protocol.PATH_INFO))
                    .header("Authorization", "Bearer " + PASSWORD).GET().build(), HttpResponse.BodyHandlers.ofByteArray());
            assertEquals(200, recovered.statusCode());
        }
    }

    @Test
    void trustProxyControlsRateLimitKey() throws Exception {
        ServerConfig proxyConfig = new ServerConfig(
                "127.0.0.1", 0, tempDir.resolve("proxy"), Hashing.sha256(PASSWORD), true,
                60, 1, true, 4096, 16, 8, 2);
        try (MapServer proxy = new MapServer(proxyConfig, clock)) {
            proxy.start();
            String proxyBase = "http://127.0.0.1:" + proxy.port();
            for (String ip : new String[]{"203.0.113.7", "203.0.113.8"}) {
                HttpResponse<byte[]> response = http.send(HttpRequest.newBuilder(URI.create(proxyBase + Protocol.PATH_INFO))
                        .header("Authorization", "Bearer " + PASSWORD)
                        .header("X-Forwarded-For", ip + ", 10.0.0.1").GET().build(), HttpResponse.BodyHandlers.ofByteArray());
                assertEquals(200, response.statusCode());
            }
            HttpResponse<byte[]> secondFromSameIp = http.send(HttpRequest.newBuilder(URI.create(proxyBase + Protocol.PATH_INFO))
                    .header("Authorization", "Bearer " + PASSWORD)
                    .header("X-Forwarded-For", "203.0.113.7").GET().build(), HttpResponse.BodyHandlers.ofByteArray());
            assertEquals(429, secondFromSameIp.statusCode());
        }
    }
}
