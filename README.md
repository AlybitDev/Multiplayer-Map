# Multiplayer Map

[![CI](https://github.com/AlybitDev/Multiplayer-Map/actions/workflows/ci.yml/badge.svg)](https://github.com/AlybitDev/Multiplayer-Map/actions/workflows/ci.yml)
[![License: MIT](https://img.shields.io/badge/license-MIT-blue.svg)](LICENSE)
[![Minecraft 26.4](https://img.shields.io/badge/Minecraft-26.4-green.svg)](https://www.minecraft.net/)
[![Fabric](https://img.shields.io/badge/loader-Fabric-dbb69b.svg)](https://fabricmc.net/)

A **shared world map for Minecraft multiplayer**. It works like a collaborative world map mod: everyone running the mod contributes the terrain they explore, and a small central map server merges it all into one huge, persistent map that everyone can browse — including on anarchy servers or other servers where you cannot install a server-side map plugin.

- **Fullscreen map** opens with **M** (rebindable in vanilla Controls), with pan, zoom, dimension switching and a player marker.
- **Movable minimap** on the HUD (drag it anywhere; position adapts to window size). The layout editor opens with **N** or from the map screen, and both keys are rebindable.
- **Server URL + password** are configured in-game (Settings button in the map screen, with a connection test) or in `config/multiplayermap.json`.
- **Shared map server** stores chunks forever, stitches 256×256 PNG tiles, and serves them to the mod and to a built-in browser viewer.
- **Stale region refresh**: old regions are automatically re-uploaded when players visit or stay in them, so the shared map stays up to date.
- **Client-side Fabric mod** for Minecraft **26.4** — no server plugin needs to be installed on the Minecraft server.

| In-game shared map | Movable HUD minimap | Built-in web viewer |
| --- | --- | --- |
| ![Fullscreen shared map in Minecraft](docs/screenshots/ingame-map.jpg) | ![HUD minimap](docs/screenshots/hud-minimap.jpg) | ![Web viewer](docs/screenshots/web-viewer.jpg) |

## Features

- **Collaborative exploration** — each player's client captures loaded chunks around them (top visible block → map colour, with subtle relief shading) and uploads 16×16 pixel snapshots. The server merges chunks per world, dimension and chunk coordinate; the newest accepted observation wins.
- **Fullscreen map (`M`)** — opens on your current world and current dimension. Drag or use WASD/arrow keys to pan, scroll or `+`/`-` to zoom from **0.0025× to 8×**, a Center button, a **World** picker for other worlds on the same map server, a dimension button, and a player arrow that clamps to the edge when you pan away. At far zoom the map automatically switches to a server-rendered overview image of the whole explored area so huge maps stay responsive; zoom back in for detailed region tiles. Tiles reload automatically when players upload new data.
- **Movable minimap (`N`)** — north-up, centred on the player, with a rotating player marker and an `X, Y, Z` coordinate label. Open the layout editor and drag the minimap where you want it; the saved position is normalised so it survives window resizing and GUI scale changes. Toggle it on/off and adjust its zoom (0.25×–4×) and size (64–512 px) with sliders in Settings.
- **Server and password settings** — edit URL, password, refresh interval, upload toggle, minimap toggle and minimap zoom/size sliders in the Settings screen. "Test Connection" checks the URL/password/protocol without saving. Password input is masked; the config file is written with owner-only permissions where supported.
- **Shared server storage** — chunks are stored in compact fixed-size region files (16×16 chunks per file) under `data/worlds/...`, with atomic writes and corruption detection. Restarting the server keeps the map.
- **Incremental sync** — uploads are gzipped batches. Before uploading, clients ask for lightweight per-chunk metadata (timestamp + content hash) and only upload chunks that are new, changed, or stale.
- **Automatic stale refresh** — the server has a stale-after limit (default 6 hours); the client refresh interval (default 6 hours) can shorten it. The effective age is `min(client refresh, server stale-after)`. Loaded chunks are re-checked when they become stale and re-uploaded even if you stand still; chunks you walk back into are refreshed after a quick freshness query. Terrain edits are picked up by periodic re-scans (default every 5 minutes).
- **Multi-world and dimensions** — the map world ID is derived with a hash of the full identity so distinct servers and singleplayer saves never merge into one map: multiplayer servers use the server address, and singleplayer worlds combine your player profile UUID with the save folder name. Overworld, Nether, End and custom dimensions are separate map layers; the map opens on your current dimension, the dimension button cycles through dimensions known for the selected world, and the **World** button lets you pick any world stored on the map server without leaving Minecraft. You can override the world key with `worldIdOverride` if needed.
- **Built-in web viewer** — served by the map server at `/`. Sign in with the same password, pick a world/dimension, pan/zoom, fit to the full explored area, and watch new tiles appear. When zoomed far out, or when Fit needs more tiles than the normal request budget, the viewer draws a cached overview image of the explored regions instead of flooding the server with tile requests. No external assets, scripts or trackers.
- **Offline cached map** — tiles and overviews you have viewed are saved locally under `config/multiplayermap-cache/` (scoped to the map server URL and credential, bounded in size, corrupt entries removed). If the map server is unreachable, the minimap and fullscreen map keep showing cached terrain after a restart and say clearly that it is cached and not up to date (minimap notice and fullscreen banner). Cached copies revalidate automatically when the server returns; uploads and browsing other worlds resume then too. An explicit HTTP 401 clears that credential's cached map data so a rejected password cannot keep displaying previously cached terrain.
- **Hardened server** — bearer-token auth compared in constant time, request body limits before and after gzip decompression, strict validation, Base64URL directory names (no path traversal), no client-supplied timestamps, no secrets logged. See [SECURITY.md](SECURITY.md).

## Quick start

Requirements: **Minecraft 26.4** (Java Edition), **Fabric Loader 0.20.1+**, **Fabric API 0.169.x+26.4** and **Java 25**. For the server: Java 25, or Docker.

### 1. Run the map server

**Option A — Docker Compose (recommended):**

```bash
cp .env.example .env
# Edit .env and set a long random MPMAP_PASSWORD (printable ASCII, no spaces).
# Keep the value single-quoted in .env so Compose does not interpolate '$' characters.
docker compose up -d --build
```

After startup, verify that the container accepted the intended password (for example by signing in to the viewer with it) before exposing the service through your HTTPS proxy. A password containing `$` must be single-quoted in `.env` (unquoted and double-quoted values are interpolated by Compose); alternatively configure `passwordSha256` with the runnable jar/config file.

The map server is published on `127.0.0.1:8787` (override with `MPMAP_HOST_PORT`), stores data in the `map-data` Docker volume, and serves the web viewer at <http://localhost:8787/>. The published port is loopback-only by default; put a TLS-terminating reverse proxy in front (see below) instead of exposing the plaintext backend directly.

**Option B — runnable jar or Gradle:**

```bash
./gradlew :server:fatJar
# server/build/libs/multiplayer-map-server-0.1.4-all.jar
MPMAP_PASSWORD='a-long-random-password' java -jar server/build/libs/multiplayer-map-server-0.1.4-all.jar \
  --data-dir ./data
```

Or use a config file with a hashed password (so the plaintext is never on disk):

```bash
printf '%s' 'a-long-random-password' | sha256sum
cp server/config.example.json server/config.json
# Edit server/config.json and replace passwordSha256 with the 64-char digest printed above.
# The example ships with a deliberately invalid placeholder, so the server refuses to start until you set it.
java -jar server/build/libs/multiplayer-map-server-0.1.4-all.jar --config server/config.json
```

> **Put the server behind HTTPS before exposing it to the internet.** The server itself speaks HTTP; use a reverse proxy such as Caddy:
>
> ```caddyfile
> map.example.com {
>     reverse_proxy 127.0.0.1:8787
> }
> ```
>
> When running behind a proxy, make sure the map server is not reachable directly (firewall / bind address; Compose binds to loopback by default). The mod refuses to send the password over plain HTTP to non-localhost hosts unless you explicitly opt in with `allowInsecureHttp`; the web viewer has no such opt-in and always requires HTTPS for non-localhost origins.

Check that it is alive: `curl http://localhost:8787/healthz`.

### 2. Install the mod

Build it (or download the jar from a release / CI artifact):

```bash
./gradlew :mod:build
# mod/build/libs/multiplayer-map-mod-0.1.4.jar
```

Put `multiplayer-map-mod-0.1.4.jar` in your Minecraft `mods/` folder together with **Fabric API** for Minecraft 26.4. No other mods are needed, and nothing needs to be installed on the Minecraft server.

### 3. Configure the client

1. Launch Minecraft, join any server (or a singleplayer world), and press **M** to open the shared map.
2. Click **Settings** and enter your map server URL (for example `https://map.example.com` or `http://localhost:8787`) and the shared password. Non-localhost URLs must use `https://` unless you enable **Insecure HTTP** (`allowInsecureHttp`) for a trusted private network. Click **Test Connection**, then **Save**.
   You can also edit `config/multiplayermap.json` directly (the Settings screen writes the same file).
3. Explore. Loaded chunks near you are uploaded in the background, and the map/minimap fill in. The same happens for every player using the same map server and password.
4. Press **N** (or use **Minimap** in the map screen) to drag the HUD minimap to a new position.

You can leave **Uploads: OFF** to browse the shared map read-only without contributing chunks.

### 4. Open the web viewer

Open the map server URL in a browser (e.g. `http://localhost:8787/`), enter the same password, and pick a world and dimension. The viewer fits the explored area automatically; use **Fit**, **Refresh**, **Disconnect**, mouse drag/wheel and WASD/arrows/`+`/`-`/`0`.

## Controls

| Context | Input | Action |
| --- | --- | --- |
| In-game | `M` (default) | Open the shared world map; `Esc` closes it. Rebind in **Options → Controls → Key Binds → Multiplayer Map**. |
| In-game | `N` (default) | Open the minimap layout editor; **Save** or `Esc`/Cancel returns. Rebind in the same category. |
| Fullscreen map | Left-drag | Pan the map |
| Fullscreen map | `W` `A` `S` `D` / arrow keys | Pan the map |
| Fullscreen map | Mouse wheel, `+`/`=`, `-` | Zoom (0.0025×–8×; far out uses the overview image) |
| Fullscreen map | Top buttons | **Settings**, **Minimap** layout, **Center** on player (returns to your current world/dimension), **World** picker, dimension switcher, **Refresh** tiles/worlds/metadata |
| Fullscreen map | `Esc` | Close the map |
| Minimap layout | Drag preview | Move the minimap; **Save** persists, **Reset** jumps to top-right, **Cancel**/`Esc` discards |
| Settings | `Tab` / click / drag | Move between fields and drag the minimap zoom/size sliders; **Save** validates and applies, **Cancel**/`Esc` discards |
| Web viewer | Drag / wheel / WASD / arrows / `+` `-` `0` | Pan / zoom / fit explored area |

![Minimap layout editor (`N`)](docs/screenshots/minimap-layout.jpg)

## Configuration

### Client — `config/multiplayermap.json`

Created automatically on first launch. Edited in-game via **Settings** or with a text editor while Minecraft is closed.

| Field | Default | Description |
| --- | --- | --- |
| `serverUrl` | `http://localhost:8787` | Map server base URL. Non-localhost hosts must use `https://`; plain `http://` is accepted only for `localhost`/loopback unless `allowInsecureHttp` is enabled. |
| `password` | `""` | Shared map server password (1–256 printable ASCII chars, no spaces). Stored locally; file is saved owner-readable where supported. |
| `allowInsecureHttp` | `false` | Mod-only opt-in for sending the bearer password over plain HTTP to non-loopback hosts (for example a trusted private LAN). Not recommended; the web viewer has no such opt-in. |
| `worldIdOverride` | `""` | Optional map world key. Empty derives a hashed ID: `play.example.org_25565-<hash>` for multiplayer servers, or `<save folder>-<hash of profile UUID + save folder>` for singleplayer saves. |
| `uploadEnabled` | `true` | When false, the map is read-only: no chunks are uploaded or refreshed. |
| `minimapEnabled` | `true` | Show the HUD minimap. |
| `minimapZoom` | `1.0` | Minimap pixels per block, clamped to `0.25`–`4.0`. |
| `minimapAnchorX`, `minimapAnchorY` | `1.0`, `0.0` | Normalised top-left minimap position (`0` = left/top, `1` = right/bottom). Set by dragging in the layout editor. |
| `minimapSize` | `128` | Minimap edge length in GUI pixels (clamped 64–512). |
| `refreshIntervalMinutes` | `360` | Maximum age before loaded/visited chunks are uploaded again (1–10080). The effective value is the minimum of this and the server's stale-after. |
| `rescanIntervalSeconds` | `300` | How often loaded chunks are re-scanned for terrain changes (30–86400). |

### Server — `config.json`, environment, CLI

Precedence: CLI flags (`--config`, `--host`, `--port`, `--data-dir`) > environment variables > JSON config > defaults. Use `--help` for the full list. A password is mandatory.

| JSON field | Env variable | Default | Description |
| --- | --- | --- | --- |
| `host` | `MPMAP_HOST` | `0.0.0.0` | Bind address. Use `127.0.0.1` behind a local reverse proxy. |
| `port` | `MPMAP_PORT` | `8787` | Listen port. |
| `dataDir` | `MPMAP_DATA_DIR` | `./data` | Map storage directory. |
| `password` | `MPMAP_PASSWORD` | — | Plaintext password (hashed in memory). Prefer env or hash in files. |
| `passwordSha256` | `MPMAP_PASSWORD_SHA256` | — | 64-char hex SHA-256 of the password. Exactly one of password/hash must be configured. |
| `staleAfterMinutes` | `MPMAP_STALE_AFTER_MINUTES` | `360` | Age after which a chunk is considered stale; clients re-upload such chunks when they can. |
| `maxBodyBytes` | — | `1048576` | Maximum decoded request body (also enforced on gzip output; 1 KiB–16 MiB). |
| `tileCacheSize` | `MPMAP_TILE_CACHE_SIZE` | `128` | In-memory rendered PNG tile cache entries. |
| `regionCacheSize` | `MPMAP_REGION_CACHE_SIZE` | `64` | In-memory region file cache entries (each is ~260 KiB). |
| `threads` | `MPMAP_THREADS` | `8` | HTTP worker threads (1–64). |

Generate a password digest with `printf '%s' 'your-password' | sha256sum`. Passwords are restricted to printable ASCII without whitespace so they can travel safely in a bearer header across the mod, server, curl and browser.

See [`server/config.example.json`](server/config.example.json) and [`.env.example`](.env.example).

## How the shared map works

```mermaid
flowchart LR
    subgraph Player A
        A1[Loaded chunks] --> A2[Capture 16x16 map pixels]
        A3[ChunkSyncManager] --> A1
        A2 --> A3
    end
    subgraph Player B
        B1[Loaded chunks] --> B2[Capture 16x16 map pixels] --> B3[ChunkSyncManager]
    end
    A3 -- "GET /freshness" --> S[Map server]
    B3 -- "GET /freshness" --> S
    A3 -- "POST /ingest (gzip, Bearer)" --> S
    B3 -- "POST /ingest (gzip, Bearer)" --> S
    S --> ST[(Region files per world/dimension)]
    S -- "GET /tile PNG + ETag" --> A3
    S -- "GET /tile PNG + ETag" --> B3
    S -- "HTTP API + overview" --> W[Web viewer at /]
```

1. **Capture.** Roughly once per second the mod scans loaded chunks up to 12 chunks (192 blocks) around the player. Each chunk becomes a 16×16 pixel snapshot (RGBA, north-up) of the top visible block, plus a 64-bit content hash. No chunks are force-generated or loaded by the mod.
2. **Freshness check.** For the regions containing observed chunks, the client requests `GET /api/v1/freshness`, which returns only metadata for stored chunks (server timestamp + hash) — never pixels. Results are cached briefly and updated as needed.
3. **Upload decision.** A chunk is uploaded when it is missing on the server, its hash differs from the local snapshot, or its server timestamp is older than the effective refresh interval. If the server already has someone else's copy that this client also previously uploaded, the client yields instead of fighting (it waits for staleness or a local terrain change). If the local snapshot predates a newer server copy, the client re-captures before overwriting. A chunk with no visible columns is uploaded as a transparent snapshot so terrain that was removed is cleared on the shared map. If an upload is rejected as too large (HTTP 413), the client halves its batch size for the next attempt. If uploads are paused or the world/session changes, queued batches are never sent.
4. **Merge and store.** The server validates the batch, timestamps it with the server clock, atomically rewrites the affected region files, invalidates affected cached tiles, and updates stats/bounds.
5. **Serve.** Tiles are composed on demand into 256×256 PNGs (1 pixel per block, 16×16 chunks per region, transparent where nothing has been uploaded or where a chunk was cleared), cached in memory and served with strong `ETag`s. Clients revalidate visible tiles about every 15 seconds (`If-None-Match` → `304` when unchanged) and immediately invalidate affected tiles after their own uploads. The tile response's `X-Map-Chunks` header counts chunks with visible pixels, so a blank tile can be told apart from explored terrain. The server also renders a cached, ETag-validated overview PNG of the explored bounding box for the mod's far-zoom mode and the web viewer's far-zoom / Fit mode; overview responses include the block bounds used (and the ETag covers those bounds), and each client draws with those returned bounds. The web viewer refreshes visible tiles/overview every 30 seconds and world stats every minute, honors `Retry-After` for 429 responses from a reverse proxy, and aborts outstanding requests on sign-out while clearing the stored tab token.

### Stale region refresh

The requirement "if you walk in a region it needs to be sent again if it is some time old" is handled in two ways:

- **While chunks stay loaded:** after a chunk is synced, its next check is scheduled for `serverTimestamp + effectiveRefresh + 1s`. When it comes due, the client refreshes region metadata, and if the server copy is stale (or missing/changed) it uploads the chunk again — even without movement. Chunks are also re-scanned every `rescanIntervalSeconds` so block changes are detected.
- **When you leave and come back:** chunks are dropped from local tracking after they leave the scan radius, but their pixels remain on the server. On return the client captures them again, checks freshness, and uploads them if the server copy is stale or differs. A newly installed client or a fresh local world with no cache also refreshes old server data.
- **Server refresh budget changes:** if the server reports a new stale-after value (for example after config change or reconnect), tracked chunks are re-evaluated against the new effective refresh interval.

### Map pixels and storage format

- Tile / region: 256×256 blocks = 16×16 chunks, 1 pixel per block, row-major north→south, west→east.
- Chunk payload: 1024 bytes RGBA (16×16 pixels, R,G,B,A), Base64-encoded in JSON. Alpha 0 means no data.
- Colours come from Minecraft's map palette for the top non-air block with a map colour, with a small north/west height-based shading factor. In ceiling dimensions (such as the Nether) the capture skips the solid bedrock/netherrack roof above the first open air gap and maps the top visible block below it (cave floor, lava or structures) instead of the flat roof; this also follows the dimension's actual height range rather than a fixed Y offset.
- **Client offline cache:** `config/multiplayermap-cache/servers/<sha256(server-url + credential)>/{tiles,overviews}/` stores validated tile and overview PNGs with their ETags using atomic writes. The cache is scoped per map server URL and credential (only a digest is stored, never the password) so changing servers or passwords never mixes or exposes cached maps, and an HTTP 401 clears the current scope. It is periodically pruned to a 4096-file / 256 MiB budget (oldest files first), and safe to delete at any time. Corrupt entries are removed and refetched when the server is reachable.
- On disk, each region is one fixed-size binary file (~260 KiB): header `MPM1`, then 256 entries of `present(1) + updatedAt(8) + hash(8) + pixels(1024)`, big-endian. World and dimension directory names are Base64URL-encoded UTF-8 so unvalidated strings never touch the filesystem. Writes go to a temp file, are forced to disk, and atomically renamed. The data directory must support atomic file replacement (for example ext4, xfs, btrfs, APFS or NTFS); uploads fail with 500 rather than silently using a non-atomic fallback if the filesystem does not support it.
- Full protocol details and `curl` examples: [`docs/http-api.md`](docs/http-api.md).

## Security

Read [SECURITY.md](SECURITY.md) for the full security model. Key points:

- The password is a shared bearer secret: anyone with it can read and upload map chunks for any world on that server. Use a long random password, rotate it if leaked, and run separate server instances with distinct passwords when different groups need isolation (world IDs are client-chosen labels, not an access boundary).
- **Use HTTPS on the internet** (TLS-terminating reverse proxy). The mod refuses to send the password over plain HTTP to non-localhost hosts unless its `allowInsecureHttp` opt-in is explicitly enabled; the web viewer has no opt-in and always requires HTTPS for non-localhost origins. The mod refuses redirects and never puts the token in URLs; the web viewer sends it only in the `Authorization` header to the same origin.
- The mod saves the password locally in `config/multiplayermap.json` (owner-only file permissions where supported). Never commit or share that file. `.gitignore` excludes local configs, run directories, data and `.env`.
- The server stores only a password digest, validates all input, bounds request bodies before and after gzip decompression, and serves the viewer with a restrictive CSP.
- There are no accounts, per-world permissions or encryption at rest. See SECURITY.md for what is out of scope.

## Building from source

Requirements: JDK 25. The Gradle wrapper downloads Gradle 9.9 and dependencies.

```bash
./gradlew build          # compile everything + run all tests + build mod and server jars
./gradlew test           # tests only (common, server, mod)
./gradlew :server:fatJar # server/build/libs/multiplayer-map-server-0.1.4-all.jar
./gradlew :mod:runClient # Minecraft 26.4 dev client with the mod
```

Outputs:

- `mod/build/libs/multiplayer-map-mod-0.1.4.jar` — mod jar (includes the shared `common` classes, no extra library mod needed)
- `server/build/libs/multiplayer-map-server-0.1.4-all.jar` — runnable server with dependencies and bundled web viewer
- `server/build/install/multiplayer-map-server/` — application distribution via `./gradlew :server:installDist`

Docker image build: `docker build -t multiplayer-map-server:local .` (the Docker build excludes the Fabric module, so it only compiles `common` and `server`).

### Project layout

```
common/                 Shared wire constants, coordinate math, validation, hashing, pixel helpers (no Minecraft/Jackson deps)
server/                 HTTP map server: auth, region store, tile + overview renderer, bundled web viewer
  src/main/resources/web/index.html
mod/                    Client-side Fabric mod for Minecraft 26.4 (Mojang mappings, Java 25)
  src/main/java/.../client/
    MapClient, MapApiClient, ChunkCapture, ChunkSyncManager, TileTextureManager
    MapScreen, MapConfigScreen, MinimapLayoutScreen, MinimapRenderer, MinimapHud
docs/                   HTTP API documentation and screenshots
.github/                CI and release workflows, PR/issue templates, CODEOWNERS
.coderabbit.yaml        CodeRabbit review configuration
scripts/                Dev-only asset generator for the icon and player marker
```

### Tests

- `common`: coordinate math for negative coordinates, world-border bounds, validation, RGBA↔ARGB conversion, hashing, viewport math.
- `server`: config precedence/validation and constructor bounds, region persistence/reloads/corruption detection, overwrite/bounds accounting, concurrent same-region updates, partial multi-region failure + retry consistency, cache invalidation + overlapping-build races for tiles and overviews, coherent overview bounds snapshots, transparent/cleared chunks, PNG tile composition and ETags, overview rendering and bounds headers, strict complete-body gzip validation, HTTP integration tests against an ephemeral `MapServer` (auth/token format with matching digests, methods, raw/decompressed body limits, Content-Type parameters, stale/bounds metadata, freshness validation, 304s, partial-write error handling, overview conditional requests, error responses).
- `mod`: config sanitization/round-trip/corrupt-file recovery/backup failures/save-failure propagation, hashed world ID derivation, API client parsing/auth/gzip/304/redirect/2xx-body-error handling against loopback stubs, HTTPS enforcement with loopback exception and opt-in, response size boundary, stalled body deadline and 429 preservation, tile PNG header + full decode validation, minimap zoom/preview coverage, minimap coordinate formatting, minimap zoom/size slider mapping, ceiling-dimension column sampling for Nether cave floors/roof fallback, offline disk cache round-trip/atomic writes/corrupt cleanup/pruning/credential scoping/scope removal, cached tile/overview display and revalidation after restart, stale-vs-verified validation state, generation-guarded reachability and obsolete-response writes, auth-denial cleanup, offline notices and fullscreen notice bounds, fullscreen map overview threshold and zoom formatting, overview cache validation/revalidation/flicker-free invalidation, deterministic upload/freshness scheduling and guard tests, 413 batch shrink/retry, texture cache admission/current-frame protection and stale-completion tests.

## Contributing and CodeRabbit

All changes go through pull requests — `main` is protected, CI must pass, and review threads must be resolved. See [CONTRIBUTING.md](CONTRIBUTING.md) and the PR template.

[CodeRabbit](https://coderabbit.ai/) is configured in [`.coderabbit.yaml`](.coderabbit.yaml). It automatically reviews PRs targeting `main` with security-focused, path-specific instructions for the server, protocol/common code, Fabric client, web viewer, tests, workflows and Gradle files. To enable it on this repository, install the CodeRabbit GitHub App for `AlybitDev/Multiplayer-Map`; the config file is ready. Incremental reviews run on new pushes, and you can ask `@coderabbitai review` for a fresh pass. Note that CodeRabbit app installation and repository permissions are managed in CodeRabbit/GitHub settings, not by files in the repo.

## Releases

Pushing a tag like `v0.1.4` triggers [`.github/workflows/release.yml`](.github/workflows/release.yml), which builds the project, attaches the mod jar, runnable server jar and `SHA256SUMS.txt` to a GitHub Release.

## License

[MIT](LICENSE) © 2026 AlybitDev. Not an official Minecraft product; not approved by or associated with Mojang or Microsoft.
