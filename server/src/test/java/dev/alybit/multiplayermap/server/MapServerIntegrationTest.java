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
import java.nio.file.Path;
import java.time.Duration;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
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
