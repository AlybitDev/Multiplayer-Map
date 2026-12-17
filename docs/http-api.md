# HTTP API and storage format

Base path: `/api/v1` (except `/healthz` and the web viewer at `/`). Protocol version: **1**.

All responses are JSON unless noted, with `Content-Type: application/json; charset=utf-8`, `Cache-Control: no-store` (tiles use `no-cache` + `ETag`), and `X-Content-Type-Options: nosniff`. Errors use:

```json
{ "ok": false, "error": "human-readable message" }
```

Timestamps are server-clock epoch milliseconds. Client-supplied timestamps are never used.

## Authentication and limits

- Every `/api/v1/*` endpoint requires `Authorization: Bearer <password>`. Missing/invalid tokens return `401` with `WWW-Authenticate: Bearer realm="multiplayer-map"`. Passwords are 1–256 printable ASCII characters (`0x21`–`0x7E`, no whitespace).
- API requests are rate limited per client address (default 600/minute). Over the limit returns `429` with `Retry-After` seconds and `{ "ok": false, "error": "Too many requests" }`. `GET /healthz`, `/` and `/favicon.ico` are not rate limited.
- If `trustProxy` is enabled on the server, the first value of `X-Forwarded-For` is used as the client address; otherwise the TCP peer address is used.
- Default request body cap: 1,048,576 bytes (configurable `maxBodyBytes`), enforced on `Content-Length`, on raw bytes read from the network **before** gzip decompression (including chunked bodies without `Content-Length`), and on decoded bytes **after** decompression. Larger bodies return `413`.
- Maximum 128 chunks per ingest request; maximum 16 regions per freshness request.

Identifiers:

- `world`: `[A-Za-z0-9][A-Za-z0-9_.-]{0,63}`, must not contain `..`. The mod derives a hashed ID from the Minecraft server address or from the player profile UUID plus singleplayer save folder (or uses `worldIdOverride`).
- `dimension`: namespaced ID matching `[a-z0-9_.-]+:[a-z0-9_./-]+`, up to 128 chars, no `..`, not ending in `/`. Example: `minecraft:overworld`.
- Chunk coordinates: `[-1875000, 1875000]` (multiples of 16 blocks within ±30,000,000 blocks). Region/tile coordinates: `[-117188, 117187]`.
- Chunk coordinates are `floor(block / 16)`; region coordinates are `floor(chunk / 16)`. The map is north-up: +X is east/right, +Z is south/down.

## `GET /healthz`

Public liveness check, not rate limited.

```json
{ "ok": true, "service": "multiplayer-map-server", "version": "0.1.1" }
```

## `GET /api/v1/info`

Returns server capabilities and the current stale-after setting. Useful for connection tests.

```json
{
  "ok": true,
  "protocol": 1,
  "staleAfterSeconds": 21600,
  "tileSize": 256,
  "chunkPixelsPerSide": 16,
  "maxChunksPerUpload": 128,
  "version": "0.1.1",
  "serverTime": 1797340817866
}
```

## `GET /api/v1/worlds`

Lists worlds and dimensions that have stored chunks. Used by the web viewer and the mod's world picker. Optional `limit` (1–500) and `offset` (non-negative) query parameters page the catalog; `total` and `offset` in the response describe the complete catalog so clients can fetch every page without exceeding their response-size limit. Without `limit`, the full list is returned.

Older server builds ignored `limit`/`offset` and returned the complete unpaginated catalog without `total`/`offset` fields. The mod accepts such a response (only on the first page) as a complete catalog so a newer mod can still connect to an older server; both pagination fields must be present or both absent.

```json
{
  "ok": true,
  "serverTime": 1797340817866,
  "total": 1,
  "offset": 0,
  "worlds": [
    {
      "world": "mc.example.org",
      "dimensions": [
        {
          "dimension": "minecraft:overworld",
          "chunks": 4096,
          "regions": 16,
          "lastUpdatedAt": 1797337098102,
          "centerX": 512,
          "centerZ": 512,
          "minX": 0,
          "minZ": 0,
          "maxX": 1024,
          "maxZ": 1024
        }
      ]
    }
  ]
}
```

`minX`/`minZ`/`maxX`/`maxZ` are block bounds of the explored bounding box; `centerX`/`centerZ` are its block centre. Dimensions without chunks are omitted.

## `GET /api/v1/meta?world=<world>`

Lists dimensions with stored chunks for one world. Same dimension object shape as above (`dimension`, `chunks`, `regions`, `lastUpdatedAt`, `centerX`, `centerZ`, `minX`, `minZ`, `maxX`, `maxZ`).

```json
{
  "ok": true,
  "world": "mc.example.org",
  "dimensions": [
    { "dimension": "minecraft:overworld", "chunks": 348, "regions": 4, "lastUpdatedAt": 1797340906442,
      "centerX": 8, "centerZ": 0, "minX": -144, "minZ": -160, "maxX": 160, "maxZ": 160 }
  ]
}
```

## `POST /api/v1/ingest`

Stores or refreshes chunks. Requires `Content-Type: application/json` (charset allowed) and accepts optional `Content-Encoding: gzip`. Other content types/encodings return `415`; invalid gzip or JSON returns `400`.

Request body:

```json
{
  "protocol": 1,
  "world": "mc.example.org",
  "dimension": "minecraft:overworld",
  "chunks": [
    { "x": 1, "z": 2, "pixels": "<base64 of 1024 RGBA bytes>" }
  ]
}
```

- `chunks` must contain 1–128 entries. `x`/`z` must be 32-bit integers within bounds.
- `pixels`: standard Base64 decoding to exactly **1024 bytes**: 16×16 pixels, row-major (north→south, west→east), 4 bytes per pixel in R, G, B, A order. Alpha 0 marks missing data.
- The whole batch is validated before anything is stored; any invalid chunk rejects the request with `400` and **no** chunks from that request are written.
- The server computes the content hash (first 8 bytes of SHA-256 over the 1024 pixel bytes), timestamps all chunks with its own clock, and replaces existing chunks (last accepted upload wins).
- A transparent chunk (all alpha bytes 0) is stored normally so cleared terrain stops being shown; its hash and timestamp still appear in freshness metadata, preventing upload loops. `Content-Type` must be `application/json` with an optional `charset=...` parameter; other media types (`application/jsonp`) and unsupported parameters (`profile=...`) return `415`.
- Storage failures (for example a full disk) after some regions in a batch have already been committed return `500`. Those already-written regions stay committed, their cached tiles/overview are invalidated, and cached stats are dropped so the next metadata read rescans disk. Retrying the same batch is accepted, but every accepted upload wins with a fresh server timestamp: if another client updated an already-committed region before the retry, the retry overwrites that newer update with the batch's original pixels (last-write-wins). Validation failures never write anything.
- Region files are replaced with an atomic rename. If the data filesystem does not support atomic replacement, the upload fails with `500`; there is no non-atomic fallback.
- Server response:

```json
{ "ok": true, "accepted": 1, "rejected": 0, "staleAfterSeconds": 21600, "serverTime": 1797340845202 }
```

Example with gzip:

```bash
jq -n --arg px "$(head -c 1024 /dev/zero | base64 -w0)" \
  '{protocol:1, world:"mc.example.org", dimension:"minecraft:overworld",
    chunks:[{x:0,z:0,pixels:$px}]}' | gzip -c > /tmp/upload.json.gz

curl --fail-with-body -X POST "https://map.example.com/api/v1/ingest" \
  -H "Authorization: Bearer $MPMAP_PASSWORD" \
  -H "Content-Type: application/json" \
  -H "Content-Encoding: gzip" \
  --data-binary @/tmp/upload.json.gz
```

## `GET /api/v1/freshness?world=<world>&dimension=<dimension>&regions=<rx,rz;rx,rz...>`

Returns stored chunk metadata (no pixels) for 1–16 distinct regions. Duplicate, malformed or out-of-bounds regions return `400`.

```json
{
  "ok": true,
  "staleAfterSeconds": 21600,
  "serverTime": 1797340817866,
  "regions": [
    {
      "rx": 0, "rz": 0,
      "chunks": [
        { "x": 1, "z": 2, "updatedAt": 1797340845202, "hash": "0123456789abcdef" }
      ]
    }
  ]
}
```

Chunks that are not present are simply omitted; an empty `chunks` array means the region has no stored chunks. `hash` is 16 lowercase hex characters. A chunk is **stale** when `serverTime - updatedAt >= staleAfterSeconds * 1000` (the client compares against its own effective refresh interval, which may be shorter).

## `GET /api/v1/tile?world=<world>&dimension=<dimension>&rx=<rx>&rz=<rz>`

Returns a 256×256 RGBA PNG tile for one region (16×16 chunks = 256×256 blocks, 1 pixel per block). Missing chunks are transparent. Response headers:

- `Content-Type: image/png`
- `ETag: "<sha256-of-png>"`
- `Cache-Control: no-cache`
- `X-Map-Chunks: <number of stored chunks in this region that contain at least one visible (alpha != 0) pixel>`

`X-Map-Chunks: 0` means the tile has no visible terrain (unexplored or explicitly cleared chunks), letting clients distinguish blank tiles from explored map data.

Send `If-None-Match: "<etag>"` to revalidate; an unchanged tile returns `304 Not Modified` with an empty body and the same `ETag`. Tiles are cached in memory and invalidated when any chunk in the region is uploaded; a tile build that overlaps an invalidation is never cached, so a stale pre-upload image cannot be served after an ingest response.

```bash
curl --fail-with-body -H "Authorization: Bearer $MPMAP_PASSWORD" \
  "https://map.example.com/api/v1/tile?world=mc.example.org&dimension=minecraft:overworld&rx=0&rz=0" \
  -o tile.png
```

## `GET /api/v1/overview?world=<world>&dimension=<dimension>`

Returns a downscaled RGBA PNG overview of the whole explored bounding box for a dimension (maximum axis 512 px, aspect ratio preserved). Used by the web viewer when zoomed far out or when Fit needs more detail tiles than the normal request budget allows. Returns `404` when the dimension has no stored chunks.

Headers on `200`:

- `Content-Type: image/png`
- `ETag: "<sha256-of-png>"`
- `Cache-Control: no-cache`
- `X-Map-Width`, `X-Map-Height`: overview pixel dimensions
- `X-Map-Min-X`, `X-Map-Min-Z`, `X-Map-Max-X`, `X-Map-Max-Z`: block bounds used to position the image

The `ETag` hash covers both the PNG bytes and these block bounds, so a `304` confirms image content and placement. The bounds headers are returned on both `200` and `304`; the viewer draws using the bounds returned with the overview image. Overviews are cached in memory, built from a coherent dimension snapshot, and invalidated when any chunk in the dimension is uploaded (including partial multi-region failures).

## Web viewer

`GET /` (or `/index.html`) serves the bundled single-page viewer with a restrictive CSP (`default-src 'self'`, same-origin connect, inline styles/script only, `frame-ancestors 'none'`). The page calls the same authenticated API endpoints (`info`, `worlds`, `tile`, `overview`) from the browser with an `Authorization: Bearer` header and stores the password only in tab-scoped `sessionStorage` unless the user opts out. The password input has no `name` attribute, so a native form submission cannot place the credential in a URL; requests have end-to-end deadlines including body reads, sign-out aborts them, and stale responses from older sessions/selections are ignored. When the current zoom is below the per-tile budget, the viewer draws the `/overview` image using the bounds returned with that image; zooming in switches to ordinary tiles. Fit can zoom out below the normal minimum scale for very large explored extents when showing the overview. The viewer refuses to send the bearer password over plain HTTP from a non-loopback origin; serve it over HTTPS (localhost works over HTTP). Requests honor `Retry-After` delays on HTTP 429, including for overview images, and manual Refresh keeps rate-limit deadlines while clearing transient backoff.

## Storage layout

```
<dataDir>/
  worlds/
    <base64url(world)>/
      <base64url(dimension)>/
        r.<rx>.<rz>.mpmap
```

World and dimension directory names are unpadded Base64URL encodings of UTF-8, so raw client strings never become path components. Each region file is fixed-size (266,500 bytes), big-endian:

| Part | Size | Notes |
| --- | --- | --- |
| Magic | 4 bytes | `MPM1` (`0x4D504D31`) |
| 256 entries | 256 × 1041 bytes | Row-major (z outer, x inner); entry index = `(chunkZ mod 16) * 16 + (chunkX mod 16)` |
| Entry header | 17 bytes | `present` (1: 0/1), `updatedAt` (8: signed epoch ms), `hash` (8: first 8 bytes of SHA-256 of pixels) |
| Entry pixels | 1024 bytes | RGBA 16×16, north→south / west→east |

Updates rewrite the affected region file by writing a temp file in the same directory, forcing it to disk, and atomically renaming it over the old file. Region files are loaded lazily into a bounded LRU cache; renders/freshness reads synchronize with updates per region.

## Versioning

Breaking wire changes require incrementing `Protocol.VERSION` in `common/.../Protocol.java` and updating the server, mod, web viewer, tests and this document together. `/api/v1/info` reports the protocol; the mod's **Test Connection** rejects mismatched protocols.
