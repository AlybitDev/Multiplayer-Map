# Security Policy

## Supported versions

Security fixes are applied to `main` and the latest released version. The project is pre-1.0; please run the latest release before reporting an issue.

## Reporting a vulnerability

Please report vulnerabilities **privately** using GitHub's [Report a vulnerability](https://github.com/AlybitDev/Multiplayer-Map/security/advisories/new) form. Do not open a public issue, discussion or pull request for an unfixed vulnerability.

Include the affected component (mod, server, web viewer, protocol), steps to reproduce, impact, and any suggested fix. We aim to acknowledge reports within a few days.

## Security model and deployment notes

Multiplayer Map is a client-side Minecraft mod plus a small self-hosted HTTP server. Keep the following in mind when running it:

- **The map server password is a shared bearer secret.** Anyone with the password can read the shared map and upload/replace chunk pixels for any world ID. Treat it like a shared Wi-Fi password and rotate it if it leaks.
- **Use HTTPS on the internet.** The server speaks plain HTTP and is designed to sit behind a TLS-terminating reverse proxy (Caddy, Traefik, nginx). The Docker Compose deployment publishes the backend on `127.0.0.1` only by default. Without TLS, the password and map traffic are readable and modifiable in transit. The mod requires `https://` for non-loopback hosts unless `allowInsecureHttp` is explicitly enabled for a trusted network, the web viewer refuses to send credentials from a non-loopback plain-HTTP page, and the mod does not follow redirects so tokens are not forwarded to another host.
- **Password storage:** the server never keeps the plaintext password; it stores only a SHA-256 digest and compares token hashes in constant time. The client stores the password locally in `config/multiplayermap.json` (saved owner-readable where the OS supports POSIX permissions); never share that file. The web viewer keeps the password in tab-scoped `sessionStorage` unless "Keep me signed in in this tab" is unchecked.
- **Password format:** 1–256 printable ASCII characters without spaces (`0x21`–`0x7E`). Use a long random value (for example 24+ characters from a password manager). Configure it via `MPMAP_PASSWORD`, `MPMAP_PASSWORD_SHA256` or `passwordSha256` in `config.json` rather than committing a plaintext `config.json`. In Docker Compose `.env` files, single-quote the password (and keep it literal) so Compose does not expand or strip `$` characters before the server reads it; verify the intended credential works before exposing the instance.
- **Reverse proxies:** `trustProxy` / `MPMAP_TRUST_PROXY` is off by default. Enable it only if a reverse proxy overwrites `X-Forwarded-For` for every request; otherwise clients could spoof their address to evade per-IP rate limiting.
- **Uploaded map pixels are untrusted input.** The server validates world/dimension IDs, coordinate bounds, protocol version, Content-Type (exact `application/json`, optional `charset` only), Base64 length, payload size (on `Content-Length`, on the complete raw body before gzip decompression, and after decompression), gzip framing/checksums with no trailing garbage, token format, and rejects invalid batches atomically before writing anything. Client-supplied timestamps are ignored. Map storage uses Base64URL directory names so raw input never becomes a filesystem path. Region replacement requires atomic file rename; uploads fail rather than falling back to a non-atomic move. Storage I/O failures partway through a multi-region batch return 500, invalidate caches for already-written regions and force stats to rescan disk.
- **Viewer isolation:** the bundled web viewer is same-origin, uses DOM text APIs instead of HTML injection, never puts the password in a URL, blocks bearer requests from non-loopback plain-HTTP pages, and is served with a restrictive Content Security Policy. Requests have end-to-end deadlines (including body reads), stale responses from old sessions are ignored, 429 `Retry-After` delays are honored, overview drawing uses the bounds returned with the image, and signing out aborts in-flight requests and clears tab storage and decoded bitmaps. There are no external scripts, fonts or analytics.
- **Rate limiting and resource caps:** API requests are rate limited per client address (default 600 requests/minute). Request bodies, chunk batches, freshness batches, uploaded PNG dimensions and response sizes are bounded. Sizes and limits are configurable only on the server.
- **Not provided:** per-player accounts, per-world permissions, encryption at rest, audit logging, or protection against a malicious user who legitimately holds the password. If you need those, run separate map server instances with distinct passwords for different groups (world IDs are client-chosen labels, not an access boundary) or put an authenticating proxy in front.

## Scope

In scope: authentication bypass, token leakage in logs/URLs/redirects, path traversal or arbitrary file write/read in the server, denial of service that bypasses configured limits, XSS in the web viewer, remote crashes or unintended data exposure in the mod, and protocol parsing bugs.

Out of scope: griefing or incorrect map content from someone who has the shared password, missing TLS on a server deliberately exposed directly to the internet without a proxy, vulnerabilities in Minecraft/Fabric/Java/the host OS, and social engineering.
