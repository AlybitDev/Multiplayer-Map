package dev.alybit.multiplayermap.client;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.alybit.multiplayermap.common.MapMath;
import dev.alybit.multiplayermap.common.Protocol;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.GZIPInputStream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MapApiClientTest {
    private HttpServer stub;
    private HttpServer redirectTarget;
    private String base;
    private String redirectTargetUrl;
    private final AtomicInteger redirectTargetHits = new AtomicInteger();
    private final AtomicInteger pagedWorldRequests = new AtomicInteger();
    private final AtomicInteger legacyWorldRequests = new AtomicInteger();
    private CountDownLatch stalledBodyRelease = new CountDownLatch(1);
    private CountDownLatch slowHeadersSent = new CountDownLatch(1);
    private final AtomicReference<String> lastAuth = new AtomicReference<>();
    private final AtomicReference<String> lastIngestBody = new AtomicReference<>();
    private final AtomicReference<String> lastIngestEncoding = new AtomicReference<>();
    private final AtomicReference<String> lastRawQuery = new AtomicReference<>();
    private final AtomicReference<String> lastIfNoneMatch = new AtomicReference<>();
    private String overviewInvalidKind = "";

    @BeforeEach
    void startStub() throws IOException {
        redirectTarget = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        redirectTarget.createContext("/", exchange -> {
            redirectTargetHits.incrementAndGet();
            respond(exchange, 200, "application/json", "{\"ok\":true}");
        });
        redirectTarget.start();
        redirectTargetUrl = "http://127.0.0.1:" + redirectTarget.getAddress().getPort() + "/steal";

        stub = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        stub.createContext("/", this::handle);
        stub.start();
        base = "http://127.0.0.1:" + stub.getAddress().getPort();
    }

    @AfterEach
    void stopStub() {
        stalledBodyRelease.countDown();
        stub.stop(0);
        redirectTarget.stop(0);
    }

    private MapConfig config(String url) {
        MapConfig config = new MapConfig();
        config.serverUrl = url;
        config.password = "test-pass!";
        return config;
    }

    private void handle(HttpExchange exchange) throws IOException {
        String path = exchange.getRequestURI().getPath();
        lastAuth.set(exchange.getRequestHeaders().getFirst("Authorization"));
        lastRawQuery.set(exchange.getRequestURI().getRawQuery());
        String mode = "ok";
        if (path.startsWith("/base/")) {
            path = path.substring("/base".length());
        } else if (path.startsWith("/err401/")) {
            mode = "err401";
            path = path.substring("/err401".length());
        } else if (path.startsWith("/err503/")) {
            mode = "err503";
            path = path.substring("/err503".length());
        } else if (path.startsWith("/redirect/")) {
            mode = "redirect";
            path = path.substring("/redirect".length());
        } else if (path.startsWith("/badjson/")) {
            mode = "badjson";
            path = path.substring("/badjson".length());
        } else if (path.startsWith("/big-exact/")) {
            mode = "big-exact";
            path = path.substring("/big-exact".length());
        } else if (path.startsWith("/big-over/")) {
            mode = "big-over";
            path = path.substring("/big-over".length());
        } else if (path.startsWith("/slowbody/")) {
            mode = "slowbody";
            path = path.substring("/slowbody".length());
        } else if (path.startsWith("/err429stall/")) {
            mode = "err429stall";
            path = path.substring("/err429stall".length());
        } else if (path.startsWith("/stallingest/")) {
            mode = "stallingest";
            path = path.substring("/stallingest".length());
        } else if (path.startsWith("/paged/")) {
            mode = "paged";
            path = path.substring("/paged".length());
        } else if (path.startsWith("/badworldsworld/")) {
            mode = "badworldsworld";
            path = path.substring("/badworldsworld".length());
        } else if (path.startsWith("/badworldsdim/")) {
            mode = "badworldsdim";
            path = path.substring("/badworldsdim".length());
        } else if (path.startsWith("/badworldsfield/")) {
            mode = "badworldsfield";
            path = path.substring("/badworldsfield".length());
        } else if (path.startsWith("/badworldspartial/")) {
            mode = "badworldspartial";
            path = path.substring("/badworldspartial".length());
        } else if (path.startsWith("/badworldsoffsetonly/")) {
            mode = "badworldsoffsetonly";
            path = path.substring("/badworldsoffsetonly".length());
        } else if (path.startsWith("/legacyworlds/")) {
            mode = "legacyworlds";
            path = path.substring("/legacyworlds".length());
        } else if (path.startsWith("/oversizedpage/")) {
            mode = "oversizedpage";
            path = path.substring("/oversizedpage".length());
        } else if (path.startsWith("/fullpage/")) {
            mode = "fullpage";
            path = path.substring("/fullpage".length());
        } else if (path.startsWith("/overviewok/")) {
            mode = "overviewok";
            path = path.substring("/overviewok".length());
        } else if (path.startsWith("/overview304/")) {
            mode = "overview304";
            path = path.substring("/overview304".length());
        } else if (path.startsWith("/overviewbadheaders/")) {
            mode = "overviewbadheaders";
            path = path.substring("/overviewbadheaders".length());
        } else if (path.startsWith("/overviewbadbounds/")) {
            mode = "overviewbadbounds";
            path = path.substring("/overviewbadbounds".length());
        } else if (path.startsWith("/overviewbadtype/")) {
            mode = "overviewbadtype";
            path = path.substring("/overviewbadtype".length());
        } else if (path.startsWith("/overviewextreme/")) {
            mode = "overviewextreme";
            path = path.substring("/overviewextreme".length());
        } else if (path.startsWith("/overviewinvalid/")) {
            mode = "overviewinvalid";
            String rest = path.substring("/overviewinvalid/".length());
            int slash = rest.indexOf('/');
            overviewInvalidKind = slash >= 0 ? rest.substring(0, slash) : rest;
            path = slash >= 0 ? rest.substring(slash) : "/";
        }
        switch (mode) {
            case "err401" -> {
                respond(exchange, 401, "application/json", "{\"ok\":false,\"error\":\"Unauthorized\"}");
                return;
            }
            case "err503" -> {
                respond(exchange, 503, "application/json", "{\"ok\":false,\"error\":\"Unavailable\"}");
                return;
            }
            case "redirect" -> {
                // A real second loopback server: the client must refuse the redirect and never hit it.
                exchange.getResponseHeaders().set("Location", redirectTargetUrl);
                exchange.sendResponseHeaders(302, -1);
                exchange.close();
                return;
            }
            case "badjson" -> {
                respond(exchange, 200, "application/json", "{not valid json");
                return;
            }
            case "paged" -> {
                if (!path.equals("/api/v1/worlds")) {
                    respond(exchange, 404, "application/json", "{\"ok\":false}");
                    return;
                }
                pagedWorldRequests.incrementAndGet();
                int offset = 0;
                int limit = 64;
                String query = exchange.getRequestURI().getRawQuery();
                if (query != null) {
                    for (String part : query.split("&")) {
                        String[] pair = part.split("=", 2);
                        if (pair.length == 2 && pair[0].equals("offset")) {
                            offset = Integer.parseInt(pair[1]);
                        } else if (pair.length == 2 && pair[0].equals("limit")) {
                            limit = Integer.parseInt(pair[1]);
                        }
                    }
                }
                int total = 130;
                int from = Math.min(offset, total);
                int to = Math.min(total, from + limit);
                StringBuilder json = new StringBuilder("{\"ok\":true,\"serverTime\":8888,\"total\":")
                        .append(total).append(",\"offset\":").append(from).append(",\"worlds\":[");
                for (int i = from; i < to; i++) {
                    if (i > from) {
                        json.append(',');
                    }
                    json.append("{\"world\":\"world-").append(i).append("\",\"dimensions\":[]}");
                }
                json.append("]}");
                respond(exchange, 200, "application/json", json.toString());
                return;
            }
            case "badworldsworld" -> {
                respond(exchange, 200, "application/json",
                        "{\"ok\":true,\"serverTime\":1,\"total\":1,\"offset\":0,\"worlds\":[\"not-object\"]}");
                return;
            }
            case "badworldsdim" -> {
                respond(exchange, 200, "application/json",
                        "{\"ok\":true,\"serverTime\":1,\"total\":1,\"offset\":0,\"worlds\":[{\"world\":\"w\",\"dimensions\":[\"bad\"]}]}");
                return;
            }
            case "badworldsfield" -> {
                respond(exchange, 200, "application/json",
                        "{\"ok\":true,\"serverTime\":1,\"total\":1,\"offset\":0,\"worlds\":["
                                + "{\"world\":\"w\",\"dimensions\":[{\"dimension\":\"minecraft:overworld\",\"regions\":1,\"lastUpdatedAt\":1}]}]}");
                return;
            }
            case "badworldspartial" -> {
                respond(exchange, 200, "application/json",
                        "{\"ok\":true,\"serverTime\":1,\"total\":1,\"worlds\":[]}");
                return;
            }
            case "badworldsoffsetonly" -> {
                respond(exchange, 200, "application/json",
                        "{\"ok\":true,\"serverTime\":1,\"offset\":0,\"worlds\":[]}");
                return;
            }
            case "oversizedpage", "fullpage" -> {
                if (!path.equals("/api/v1/worlds")) {
                    respond(exchange, 404, "application/json", "{\"ok\":false}");
                    return;
                }
                int count = mode.equals("oversizedpage") ? 65 : 64;
                StringBuilder json = new StringBuilder("{\"ok\":true,\"serverTime\":4242,\"total\":")
                        .append(count).append(",\"offset\":0,\"worlds\":[");
                for (int i = 0; i < count; i++) {
                    if (i > 0) {
                        json.append(',');
                    }
                    json.append("{\"world\":\"page-").append(i).append("\",\"dimensions\":[]}");
                }
                json.append("]}");
                respond(exchange, 200, "application/json", json.toString());
                return;
            }
            case "legacyworlds" -> {
                if (!path.equals("/api/v1/worlds")) {
                    respond(exchange, 404, "application/json", "{\"ok\":false}");
                    return;
                }
                legacyWorldRequests.incrementAndGet();
                StringBuilder json = new StringBuilder("{\"ok\":true,\"serverTime\":9999,\"worlds\":[");
                for (int i = 0; i < 70; i++) {
                    if (i > 0) {
                        json.append(',');
                    }
                    json.append("{\"world\":\"legacy-").append(i).append("\",\"dimensions\":");
                    if (i == 0) {
                        json.append("[{\"dimension\":\"minecraft:overworld\",\"chunks\":5,"
                                + "\"regions\":1,\"lastUpdatedAt\":1234}]");
                    } else {
                        json.append("[]");
                    }
                    json.append('}');
                }
                json.append("]}");
                respond(exchange, 200, "application/json", json.toString());
                return;
            }
            case "overviewok", "overview304", "overviewbadheaders", "overviewbadbounds", "overviewbadtype",
                 "overviewextreme" -> {
                if (!path.equals("/api/v1/overview")) {
                    respond(exchange, 404, "application/json", "{\"ok\":false}");
                    return;
                }
                lastIfNoneMatch.set(exchange.getRequestHeaders().getFirst("If-None-Match"));
                exchange.getResponseHeaders().set("ETag", "\"ov-1\"");
                exchange.getResponseHeaders().set("X-Map-Width", "512");
                exchange.getResponseHeaders().set("X-Map-Height", "91");
                exchange.getResponseHeaders().set("X-Map-Min-X",
                        mode.equals("overviewextreme") ? "-30000000" : "-1120");
                exchange.getResponseHeaders().set("X-Map-Min-Z",
                        mode.equals("overviewextreme") ? "-30000000" : "-1280");
                exchange.getResponseHeaders().set("X-Map-Max-X",
                        mode.equals("overviewextreme") ? "30000016" : "10272");
                exchange.getResponseHeaders().set("X-Map-Max-Z",
                        mode.equals("overviewextreme") ? "30000016" : "752");
                if (mode.equals("overviewbadheaders")) {
                    exchange.getResponseHeaders().set("X-Map-Width", "not-a-number");
                }
                if (mode.equals("overviewbadbounds")) {
                    exchange.getResponseHeaders().set("X-Map-Max-X", "-5000");
                }
                if (mode.equals("overview304")) {
                    exchange.sendResponseHeaders(304, -1);
                    exchange.close();
                    return;
                }
                boolean badType = mode.equals("overviewbadtype");
                exchange.getResponseHeaders().set("Content-Type", badType ? "text/plain" : "image/png");
                byte[] bytes = "overview-bytes".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
                exchange.close();
                return;
            }
            case "overviewinvalid" -> {
                if (!path.equals("/api/v1/overview")) {
                    respond(exchange, 404, "application/json", "{\"ok\":false}");
                    return;
                }
                exchange.getResponseHeaders().set("X-Map-Width", "512");
                exchange.getResponseHeaders().set("X-Map-Height", "91");
                exchange.getResponseHeaders().set("X-Map-Min-X", "-1120");
                exchange.getResponseHeaders().set("X-Map-Min-Z", "-1280");
                exchange.getResponseHeaders().set("X-Map-Max-X", "10272");
                exchange.getResponseHeaders().set("X-Map-Max-Z", "752");
                switch (overviewInvalidKind) {
                    case "width0" -> exchange.getResponseHeaders().set("X-Map-Width", "0");
                    case "width513" -> exchange.getResponseHeaders().set("X-Map-Width", "513");
                    case "height0" -> exchange.getResponseHeaders().set("X-Map-Height", "0");
                    case "height513" -> exchange.getResponseHeaders().set("X-Map-Height", "513");
                    case "xmin" -> exchange.getResponseHeaders().set("X-Map-Min-X", "-30000001");
                    case "xmax" -> exchange.getResponseHeaders().set("X-Map-Max-X", "30000017");
                    case "zmin" -> exchange.getResponseHeaders().set("X-Map-Min-Z", "-30000001");
                    case "zmax" -> exchange.getResponseHeaders().set("X-Map-Max-Z", "30000017");
                    default -> throw new IllegalStateException("Unknown overview invalid kind: " + overviewInvalidKind);
                }
                byte[] bytes = "overview-bytes".getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "image/png");
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
                exchange.close();
                return;
            }
            case "big-exact", "big-over" -> {
                if (!path.equals("/api/v1/tile")) {
                    respond(exchange, 404, "application/json", "{\"ok\":false}");
                    return;
                }
                int size = mode.equals("big-exact") ? Protocol.MAX_TILE_BYTES : Protocol.MAX_TILE_BYTES + 1;
                exchange.getResponseHeaders().set("Content-Type", "image/png");
                exchange.getResponseHeaders().set("ETag", "\"big\"");
                // 0 = chunked response: deliberately no Content-Length so the streaming guard is tested.
                exchange.sendResponseHeaders(200, 0);
                try (OutputStream out = exchange.getResponseBody()) {
                    byte[] chunk = new byte[8192];
                    int remaining = size;
                    while (remaining > 0) {
                        int count = Math.min(remaining, chunk.length);
                        out.write(chunk, 0, count);
                        remaining -= count;
                    }
                }
                exchange.close();
                return;
            }
            case "slowbody", "err429stall", "stallingest" -> {
                int status = switch (mode) {
                    case "err429stall" -> 429;
                    default -> 200;
                };
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.getResponseHeaders().set("Retry-After", "60");
                exchange.sendResponseHeaders(status, 100);
                OutputStream out = exchange.getResponseBody();
                out.write('{');
                out.flush();
                slowHeadersSent.countDown();
                try {
                    stalledBodyRelease.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                try {
                    out.flush();
                    out.close();
                } catch (IOException ignored) {
                    // Client closed the stalled stream, as intended.
                }
                exchange.close();
                return;
            }
            default -> {
                // Fall through to the normal endpoint switch below.
            }
        }
        switch (path) {
            case "/api/v1/info" -> {
                if (lastAuth.get() == null || !lastAuth.get().equals("Bearer test-pass!")) {
                    respond(exchange, 401, "application/json", "{\"ok\":false,\"error\":\"Unauthorized\"}");
                } else {
                    respond(exchange, 200, "application/json",
                            "{\"ok\":true,\"protocol\":1,\"staleAfterSeconds\":3600,\"tileSize\":256,"
                                    + "\"chunkPixelsPerSide\":16,\"maxChunksPerUpload\":128,\"version\":\"0.1.0\",\"serverTime\":123456}");
                }
            }
            case "/api/v1/freshness" -> respond(exchange, 200, "application/json",
                    "{\"ok\":true,\"staleAfterSeconds\":1800,\"serverTime\":5000,\"regions\":[{\"rx\":-1,\"rz\":2,"
                            + "\"chunks\":[{\"x\":-1,\"z\":33,\"updatedAt\":4000,\"hash\":\"0123456789abcdef\"}]}]}");
            case "/api/v1/ingest" -> {
                lastIngestEncoding.set(exchange.getRequestHeaders().getFirst("Content-Encoding"));
                byte[] decoded;
                try (InputStream in = new GZIPInputStream(exchange.getRequestBody())) {
                    decoded = in.readAllBytes();
                }
                lastIngestBody.set(new String(decoded, StandardCharsets.UTF_8));
                respond(exchange, 200, "application/json",
                        "{\"ok\":true,\"accepted\":1,\"rejected\":0,\"staleAfterSeconds\":1800,\"serverTime\":6000}");
            }
            case "/api/v1/tile" -> {
                lastIfNoneMatch.set(exchange.getRequestHeaders().getFirst("If-None-Match"));
                if ("\"etag-1\"".equals(lastIfNoneMatch.get())) {
                    exchange.getResponseHeaders().set("ETag", "\"etag-1\"");
                    exchange.sendResponseHeaders(304, -1);
                    exchange.close();
                } else {
                    exchange.getResponseHeaders().set("ETag", "\"etag-1\"");
                    respond(exchange, 200, "image/png", "not-really-a-png-but-client-parser-accepts-it");
                }
            }
            case "/api/v1/meta" -> respond(exchange, 200, "application/json",
                    "{\"ok\":true,\"world\":\"w\",\"dimensions\":[{\"dimension\":\"minecraft:overworld\","
                            + "\"chunks\":12,\"regions\":2,\"lastUpdatedAt\":4321}]}");
            case "/api/v1/worlds" -> respond(exchange, 200, "application/json",
                    "{\"ok\":true,\"serverTime\":7777,\"total\":2,\"offset\":0,\"worlds\":["
                            + "{\"world\":\"play.example.org-0123456789abcdef\",\"dimensions\":["
                            + "{\"dimension\":\"minecraft:overworld\",\"chunks\":12,\"regions\":2,\"lastUpdatedAt\":4321},"
                            + "{\"dimension\":\"minecraft:the_nether\",\"chunks\":3,\"regions\":1,\"lastUpdatedAt\":5000}]},"
                            + "{\"world\":\"singleplayer-world-abcdef0123456789\",\"dimensions\":[]}]}");
            default -> respond(exchange, 404, "application/json", "{\"ok\":false,\"error\":\"Not found\"}");
        }
    }

    private static void respond(HttpExchange exchange, int status, String contentType, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", contentType);
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    @Test
    void parsesInfoAndBasePathAndSendsAuth() {
        MapConfig config = config(base + "/base");
        MapApiClient client = new MapApiClient(config);
        MapApiClient.ServerInfo info = client.info();
        assertEquals(1, info.protocol());
        assertEquals(3600, info.staleAfterSeconds());
        assertEquals(256, info.tileSize());
        assertEquals(16, info.chunkPixelsPerSide());
        assertEquals(128, info.maxChunksPerUpload());
        assertEquals("0.1.0", info.version());
        assertEquals(123456, info.serverTime());
        assertEquals("Bearer test-pass!", lastAuth.get());
        assertEquals(base + "/base/", client.displayBaseUrl());
    }

    @Test
    void parsesFreshnessAndEncodesQuery() {
        MapApiClient client = new MapApiClient(config(base));
        MapApiClient.FreshnessResult result = client.freshness("mc.example.org", "minecraft:overworld",
                List.of(new int[]{-1, 2}));
        assertEquals(1800, result.staleAfterSeconds());
        assertEquals(5000, result.serverTime());
        assertTrue(lastRawQuery.get().contains("regions=-1%2C2"));
        assertTrue(lastRawQuery.get().contains("dimension=minecraft%3Aoverworld"));
        MapApiClient.RegionFreshness region = result.regions().get(MapMath.regionKey(-1, 2));
        assertNotNull(region);
        MapApiClient.ServerChunk chunk = region.chunks().get(MapMath.chunkKey(-1, 33));
        assertNotNull(chunk);
        assertEquals(4000, chunk.updatedAt());
        assertEquals("0123456789abcdef", chunk.hash());
    }

    @Test
    void ingestGzipsJsonAndParsesResult() throws Exception {
        MapApiClient client = new MapApiClient(config(base));
        byte[] pixels = new byte[Protocol.CHUNK_PIXEL_BYTES];
        java.util.Arrays.fill(pixels, (byte) 0x5a);
        MapApiClient.IngestResult result = client.ingest("w", "d:dim", List.of(new MapApiClient.UploadChunk(4, -7, pixels)));
        assertEquals(1, result.accepted());
        assertEquals(1800, result.staleAfterSeconds());
        assertEquals(6000, result.serverTime());
        assertEquals("gzip", lastIngestEncoding.get());
        assertEquals("Bearer test-pass!", lastAuth.get());
        JsonObject sent = JsonParser.parseString(lastIngestBody.get()).getAsJsonObject();
        assertEquals(1, sent.get("protocol").getAsInt());
        assertEquals("w", sent.get("world").getAsString());
        assertEquals("d:dim", sent.get("dimension").getAsString());
        JsonObject chunk = sent.getAsJsonArray("chunks").get(0).getAsJsonObject();
        assertEquals(4, chunk.get("x").getAsInt());
        assertEquals(-7, chunk.get("z").getAsInt());
        assertArrayEquals(pixels, Base64.getDecoder().decode(chunk.get("pixels").getAsString()));
    }

    @Test
    void tileHandles200And304AndSendsEtag() {
        MapApiClient client = new MapApiClient(config(base));
        MapApiClient.TileResult first = client.fetchTile("w", "d:dim", -3, 4, null);
        assertEquals(200, first.status());
        assertEquals("\"etag-1\"", first.etag());
        assertEquals("not-really-a-png-but-client-parser-accepts-it", new String(first.png(), StandardCharsets.UTF_8));
        assertEquals(null, lastIfNoneMatch.get());
        assertTrue(lastRawQuery.get().contains("rx=-3"));
        assertTrue(lastRawQuery.get().contains("rz=4"));

        MapApiClient.TileResult second = client.fetchTile("w", "d:dim", -3, 4, "\"etag-1\"");
        assertEquals(304, second.status());
        assertEquals(null, second.png());
        assertEquals("\"etag-1\"", second.etag());
    }

    @Test
    void overviewParsesHeadersEtagsAndConditionalResponses() {
        MapApiClient client = new MapApiClient(config(base + "/overviewok"));
        MapApiClient.OverviewResult first = client.fetchOverview("mc.example.org", "minecraft:overworld", null);
        assertEquals(200, first.status());
        assertEquals(512, first.width());
        assertEquals(91, first.height());
        assertEquals(-1120, first.minX());
        assertEquals(-1280, first.minZ());
        assertEquals(10272, first.maxX());
        assertEquals(752, first.maxZ());
        assertEquals("\"ov-1\"", first.etag());
        assertEquals("overview-bytes", new String(first.png(), StandardCharsets.UTF_8));
        assertEquals("Bearer test-pass!", lastAuth.get());
        assertTrue(lastRawQuery.get().contains("world=mc.example.org"));
        assertTrue(lastRawQuery.get().contains("dimension=minecraft%3Aoverworld"));
        assertNull(lastIfNoneMatch.get());

        MapApiClient cached = new MapApiClient(config(base + "/overview304"));
        MapApiClient.OverviewResult notModified = cached.fetchOverview("w", "d:dim", "\"ov-1\"");
        assertEquals(304, notModified.status());
        assertNull(notModified.png());
        assertEquals("\"ov-1\"", notModified.etag());
        assertEquals(512, notModified.width());
        assertEquals(91, notModified.height());
        assertEquals("\"ov-1\"", lastIfNoneMatch.get());

        MapApiClient extreme = new MapApiClient(config(base + "/overviewextreme"));
        MapApiClient.OverviewResult edge = extreme.fetchOverview("w", "d:dim", null);
        assertEquals(-30_000_000L, edge.minX());
        assertEquals(30_000_016L, edge.maxX());
        assertEquals(30_000_016L, edge.maxZ());
    }

    @Test
    void overviewRejectsMalformedHeadersBoundsAndContentType() {
        for (String prefix : new String[]{"/overviewbadheaders", "/overviewbadbounds", "/overviewbadtype"}) {
            MapApiClient client = new MapApiClient(config(base + prefix));
            MapApiClient.ApiException error = assertThrows(MapApiClient.ApiException.class,
                    () -> client.fetchOverview("w", "d:dim", null));
            assertTrue(error.getMessage().contains("overview") || error.getMessage().contains("Invalid response"),
                    error.getMessage());
        }
    }

    @Test
    void overviewRejectsOutOfRangeDimensionsAndBounds() {
        for (String variant : new String[]{"width0", "width513", "height0", "height513",
                "xmin", "xmax", "zmin", "zmax"}) {
            MapApiClient client = new MapApiClient(config(base + "/overviewinvalid/" + variant));
            MapApiClient.ApiException error = assertThrows(MapApiClient.ApiException.class,
                    () -> client.fetchOverview("w", "d:dim", null), variant);
            assertTrue(error.getMessage().contains("Invalid response"), variant + ": " + error.getMessage());
        }
    }

    @Test
    void metaParsesDimensions() {
        MapApiClient client = new MapApiClient(config(base));
        MapApiClient.MetaResult result = client.meta("w");
        assertEquals("w", result.world());
        assertEquals(1, result.dimensions().size());
        MapApiClient.MetaDimension dim = result.dimensions().get(0);
        assertEquals("minecraft:overworld", dim.dimension());
        assertEquals(12, dim.chunks());
        assertEquals(2, dim.regions());
        assertEquals(4321, dim.lastUpdatedAt());
    }

    @Test
    void worldsParsesEveryWorldAndItsDimensions() {
        MapApiClient client = new MapApiClient(config(base));
        MapApiClient.WorldsResult result = client.worlds();
        assertEquals(7777, result.serverTime());
        assertEquals(2, result.total());
        assertEquals(2, result.worlds().size());
        MapApiClient.WorldSummary first = result.worlds().get(0);
        assertEquals("play.example.org-0123456789abcdef", first.world());
        assertEquals(2, first.dimensions().size());
        assertEquals("minecraft:overworld", first.dimensions().get(0).dimension());
        assertEquals(12, first.dimensions().get(0).chunks());
        assertEquals("minecraft:the_nether", first.dimensions().get(1).dimension());
        assertEquals(5000, first.dimensions().get(1).lastUpdatedAt());
        MapApiClient.WorldSummary second = result.worlds().get(1);
        assertEquals("singleplayer-world-abcdef0123456789", second.world());
        assertTrue(second.dimensions().isEmpty());
    }

    @Test
    void worldsPagesThroughTheCompleteBoundedCatalog() {
        MapApiClient client = new MapApiClient(config(base + "/paged"));
        MapApiClient.WorldsResult result = client.worlds();
        assertEquals(8888, result.serverTime());
        assertEquals(130, result.total());
        assertEquals(130, result.worlds().size());
        assertEquals("world-0", result.worlds().get(0).world());
        assertEquals("world-129", result.worlds().get(129).world());
        assertEquals(3, pagedWorldRequests.get(), "130 worlds at 64 per page need three requests");
    }

    @Test
    void worldsAcceptsLegacyUnpaginatedCatalog() {
        MapApiClient client = new MapApiClient(config(base + "/legacyworlds"));
        MapApiClient.WorldsResult result = client.worlds();
        assertEquals(9999, result.serverTime());
        assertEquals(70, result.total());
        assertEquals(70, result.worlds().size());
        MapApiClient.WorldSummary first = result.worlds().get(0);
        assertEquals("legacy-0", first.world());
        assertEquals(1, first.dimensions().size());
        assertEquals("minecraft:overworld", first.dimensions().get(0).dimension());
        assertEquals(1, legacyWorldRequests.get(),
                "a response without total/offset is the complete catalog and must not be paged again");
        assertEquals("legacy-69", result.worlds().get(69).world());
    }

    @Test
    void worldsRejectsOversizedPaginatedPageButAcceptsAFullPage() {
        MapApiClient valid = new MapApiClient(config(base + "/fullpage"));
        MapApiClient.WorldsResult result = valid.worlds();
        assertEquals(4242, result.serverTime());
        assertEquals(64, result.total());
        assertEquals(64, result.worlds().size());
        assertEquals("page-63", result.worlds().get(63).world());

        MapApiClient oversized = new MapApiClient(config(base + "/oversizedpage"));
        MapApiClient.ApiException error = assertThrows(MapApiClient.ApiException.class, oversized::worlds);
        assertTrue(error.getMessage().contains("Invalid response"), error.getMessage());
    }

    @Test
    void worldsRejectsMalformedEntriesAndPreservesHttpStatus() {
        for (String prefix : new String[]{"/badworldsworld", "/badworldsdim", "/badworldsfield",
                "/badworldspartial", "/badworldsoffsetonly"}) {
            MapApiClient malformed = new MapApiClient(config(base + prefix));
            MapApiClient.ApiException error = assertThrows(MapApiClient.ApiException.class, malformed::worlds);
            assertTrue(error.getMessage().contains("Invalid response"), error.getMessage());
        }
        MapApiClient unauthorized = new MapApiClient(config(base + "/err401"));
        MapApiClient.ApiException statusError = assertThrows(MapApiClient.ApiException.class, unauthorized::worlds);
        assertEquals(401, statusError.statusCode());
    }

    @Test
    void errorResponsesBecomeReadableApiExceptions() {
        MapApiClient client = new MapApiClient(config(base + "/err401"));
        MapApiClient.ApiException unauthorized = assertThrows(MapApiClient.ApiException.class, client::info);
        assertEquals(401, unauthorized.statusCode());
        assertTrue(unauthorized.getMessage().contains("password"));

        MapApiClient missing = new MapApiClient(config(base + "/missing"));
        MapApiClient.ApiException notFound = assertThrows(MapApiClient.ApiException.class, missing::info);
        assertEquals(404, notFound.statusCode());
        assertTrue(notFound.getMessage().contains("Check the server URL"));
    }

    @Test
    void redirectsAreNotFollowedToProtectTheToken() {
        MapApiClient client = new MapApiClient(config(base + "/redirect"));
        MapApiClient.ApiException error = assertThrows(MapApiClient.ApiException.class, client::info);
        assertEquals(302, error.statusCode());
        assertTrue(error.getMessage().contains("redirect"));
        assertEquals(0, redirectTargetHits.get(), "the redirect target must never receive a request");
    }

    @Test
    void invalidJsonAndMalformedResponsesAreRejected() {
        MapApiClient badJson = new MapApiClient(config(base + "/badjson"));
        MapApiClient.ApiException error = assertThrows(MapApiClient.ApiException.class, badJson::info);
        assertTrue(error.getMessage().contains("Invalid response"));
    }

    @Test
    void reachabilityListenerReportsOnlineAndOfflineContacts() throws Exception {
        List<Boolean> states = new ArrayList<>();
        MapApiClient online = new MapApiClient(config(base), Duration.ofSeconds(2), states::add);
        online.info();
        assertEquals(List.of(true), states, "any HTTP response below 500 means the server is up");

        MapApiClient unavailable = new MapApiClient(config(base + "/err503"), Duration.ofSeconds(2), states::add);
        assertThrows(MapApiClient.ApiException.class, unavailable::info);
        assertEquals(List.of(true, false), states, "5xx responses count as offline");

        int closedPort;
        try (ServerSocket socket = new ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1"))) {
            closedPort = socket.getLocalPort();
        }
        MapApiClient offline = new MapApiClient(config("http://127.0.0.1:" + closedPort),
                Duration.ofSeconds(2), states::add);
        assertThrows(MapApiClient.ApiException.class, offline::info);
        assertEquals(List.of(true, false, false), states, "connection failures count as offline");

        MapApiClient unauthorized = new MapApiClient(config(base + "/err401"), Duration.ofSeconds(2), states::add);
        assertThrows(MapApiClient.ApiException.class, unauthorized::info);
        assertEquals(List.of(true, false, false, true), states, "auth errors still mean the server is reachable");
    }

    @Test
    void unreachableServerGivesFriendlyError() throws Exception {
        // Reserve an ephemeral loopback port and close it so the connection is refused deterministically.
        int closedPort;
        try (ServerSocket socket = new ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1"))) {
            closedPort = socket.getLocalPort();
        }
        MapConfig config = config("http://127.0.0.1:" + closedPort);
        MapApiClient client = new MapApiClient(config);
        MapApiClient.ApiException error = assertThrows(MapApiClient.ApiException.class, client::info);
        assertEquals(0, error.statusCode());
        assertTrue(error.getMessage().startsWith("Can't reach map server"));
    }

    @Test
    void responseSizeLimitAcceptsExactBoundaryAndRejectsOneByteOver() {
        MapApiClient exact = new MapApiClient(config(base + "/big-exact"));
        MapApiClient.TileResult accepted = exact.fetchTile("w", "d:dim", 0, 0, null);
        assertEquals(Protocol.MAX_TILE_BYTES, accepted.png().length);

        MapApiClient over = new MapApiClient(config(base + "/big-over"));
        MapApiClient.ApiException error = assertThrows(MapApiClient.ApiException.class,
                () -> over.fetchTile("w", "d:dim", 0, 0, null));
        assertEquals(0, error.statusCode());
        assertTrue(error.getMessage().contains("too large"));
    }

    @Test
    void stalledResponseBodyHitsTheEndToEndDeadline() throws Exception {
        MapApiClient client = new MapApiClient(config(base + "/slowbody"), Duration.ofSeconds(1));
        long started = System.nanoTime();
        MapApiClient.ApiException error = assertThrows(MapApiClient.ApiException.class, client::info);
        long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
        assertTrue(error.getMessage().contains("timed out"), error.getMessage());
        assertTrue(elapsedMillis >= 800 && elapsedMillis < 5000, "elapsed " + elapsedMillis + " ms");
        assertTrue(slowHeadersSent.await(1, TimeUnit.SECONDS), "stub must have sent headers before the deadline");
        stalledBodyRelease.countDown();
    }

    @Test
    void stalledErrorBodyPreservesHttpStatus() throws Exception {
        MapApiClient client = new MapApiClient(config(base + "/err429stall"), Duration.ofSeconds(1));
        MapApiClient.ApiException error = assertThrows(MapApiClient.ApiException.class, client::info);
        assertEquals(429, error.statusCode());
        assertTrue(error.getMessage().contains("rate limit"), error.getMessage());
        assertTrue(slowHeadersSent.await(1, TimeUnit.SECONDS), "stub must have sent headers before the deadline");
        stalledBodyRelease.countDown();
    }

    @Test
    void stalledIngestBodyStillCountsAsDelivered() throws Exception {
        MapApiClient client = new MapApiClient(config(base + "/stallingest"), Duration.ofSeconds(1));
        byte[] pixels = new byte[Protocol.CHUNK_PIXEL_BYTES];
        MapApiClient.IngestResult result = client.ingest("w", "d:dim",
                List.of(new MapApiClient.UploadChunk(1, 2, pixels)));
        assertEquals(1, result.accepted());
        assertFalse(result.bodyReadable());
        assertEquals(0L, result.staleAfterSeconds());
        assertEquals(0L, result.serverTime());
        assertTrue(slowHeadersSent.await(1, TimeUnit.SECONDS));
        stalledBodyRelease.countDown();
    }

    @Test
    void malformedIngestBodyStillCountsAsDelivered() {
        MapApiClient client = new MapApiClient(config(base + "/badjson"));
        byte[] pixels = new byte[Protocol.CHUNK_PIXEL_BYTES];
        MapApiClient.IngestResult result = client.ingest("w", "d:dim",
                List.of(new MapApiClient.UploadChunk(1, 2, pixels)));
        assertEquals(1, result.accepted());
        assertFalse(result.bodyReadable());
    }

    @Test
    void validatesUrlAndPasswordBeforeAnyRequest() {
        MapConfig emptyUrl = config("");
        assertEquals("Map server URL is not set.", assertThrows(IllegalArgumentException.class, () -> new MapApiClient(emptyUrl)).getMessage());

        MapConfig ftp = config("ftp://example.com");
        assertTrue(assertThrows(IllegalArgumentException.class, () -> new MapApiClient(ftp)).getMessage().contains("http:// or https://"));

        MapConfig userInfo = config("https://user:pass@example.com");
        assertTrue(assertThrows(IllegalArgumentException.class, () -> new MapApiClient(userInfo)).getMessage().contains("username or password"));

        MapConfig query = config("https://example.com/?x=1");
        assertTrue(assertThrows(IllegalArgumentException.class, () -> new MapApiClient(query)).getMessage().contains("query"));

        MapConfig badHost = config("http://bad host:8787");
        assertThrows(IllegalArgumentException.class, () -> new MapApiClient(badHost));

        MapConfig noPassword = config("http://localhost:8787");
        noPassword.password = "";
        assertEquals("Map server password is not set.", assertThrows(IllegalArgumentException.class, () -> new MapApiClient(noPassword)).getMessage());

        MapConfig badPassword = config("http://localhost:8787");
        badPassword.password = "has spaces";
        assertTrue(assertThrows(IllegalArgumentException.class, () -> new MapApiClient(badPassword)).getMessage().contains("printable ASCII"));

        MapConfig insecureRemote = config("http://map.example.com:8787");
        IllegalArgumentException insecureError = assertThrows(IllegalArgumentException.class,
                () -> new MapApiClient(insecureRemote));
        assertTrue(insecureError.getMessage().contains("https://"));
        insecureRemote.allowInsecureHttp = true;
        assertEquals("http://map.example.com:8787/", new MapApiClient(insecureRemote).displayBaseUrl());

        // Plain HTTP remains allowed for loopback hosts.
        assertEquals("http://localhost:8787/", new MapApiClient(config("http://localhost:8787")).displayBaseUrl());
        assertEquals("http://127.0.0.1:8787/", new MapApiClient(config("http://127.0.0.1:8787")).displayBaseUrl());
        assertEquals("http://[::1]:8787/", new MapApiClient(config("http://[::1]:8787")).displayBaseUrl());

        MapApiClient valid = new MapApiClient(config("https://example.com:8443/map/"));
        assertEquals("https://example.com:8443/map/", valid.displayBaseUrl());
        assertFalse(valid.displayBaseUrl().contains("test-pass"));
        assertFalse(valid.toString().contains("test-pass"));
    }
}
