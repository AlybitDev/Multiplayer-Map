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
- Default request body cap: 1,048,576 bytes (configurable `maxBodyBytes`), enforced on `Content-Length` and while reading, including **after** gzip decompression. Larger bodies return `413`.
- Maximum 128 chunks per ingest request; maximum 16 regions per freshness request.

Identifiers:

- `world`: `[A-Za-z0-9][A-Za-z0-9_.-]{0,63}`, must not contain `..`. The mod derives it from the Minecraft server address (or uses `worldIdOverride`).
- `dimension`: namespaced ID matching `[a-z0-9_.-]+:[a-z0-9_./-]+`, up to 128 chars, no `..`, not ending in `/`. Example: `minecraft:overworld`.
- Chunk coordinates: `[-1875000, 1875000]` (multiples of 16 blocks within ±30,000,000 blocks). Region/tile coordinates: `[-117188, 117187]`.
- Chunk coordinates are `floor(block / 16)`; region coordinates are `floor(chunk / 16)`. The map is north-up: +X is east/right, +Z is south/down.

## `GET /healthz`

Public liveness check, not rate limited.

```json
{ "ok": true, "service": "multiplayer-map-server", "version": "0.1.0" }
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
  "version": "0.1.0",
  "serverTime": 1797340817866
}
```

## `GET /api/v1/worlds`

Lists all worlds and dimensions that have stored chunks. Used by the web viewer.

```json
{
  "ok": true,
  "serverTime": 1797340817866,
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
- `X-Map-Chunks: <number of stored chunks in this region>`

Send `If-None-Match: "<etag>"` to revalidate; an unchanged tile returns `304 Not Modified` with an empty body and the same `ETag`. Tiles are cached in memory and invalidated when any chunk in the region is uploaded.

```bash
curl --fail-with-body -H "Authorization: Bearer $MPMAP_PASSWORD" \
  "https://map.example.com/api/v1/tile?world=mc.example.org&dimension=minecraft:overworld&rx=0&rz=0" \
  -o tile.png
```

## Web viewer

`GET /` (or `/index.html`) serves the bundled single-page viewer with a restrictive CSP (`default-src 'self'`, same-origin connect, inline styles/script only, `frame-ancestors 'none'`). The page calls the same authenticated API endpoints (`info`, `worlds`, `tile`) from the browser with an `Authorization: Bearer` header and stores the password only in tab-scoped `sessionStorage` unless the user opts out.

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
