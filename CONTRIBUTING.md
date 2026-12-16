# Contributing

Thanks for helping improve Multiplayer Map. This repository uses pull requests for every change so `main` stays releasable and reviewable.

## Workflow

1. **Open an issue first** for larger features or protocol changes so the approach can be discussed.
2. **Branch from `main`** using a short descriptive name, for example `feat/waypoints` or `fix/tile-cache-eviction`.
3. **Make focused commits** and keep unrelated refactors out of the same pull request.
4. **Run the checks locally:**
   ```bash
   ./gradlew build
   ```
   This compiles all modules, runs the common/server/mod unit and integration tests, and builds the mod and server jars.
5. **Open a pull request against `main`** using the PR template. Keep it out of draft once it is ready for review.
6. **Wait for CI and CodeRabbit.** CI must be green. Address CodeRabbit feedback with code or a clear reply; if you disagree, explain why in the thread and resolve it.
7. **Squash or rebase merge** once checks pass and review conversations are resolved. Never force-push `main`.

`main` is protected: changes land through pull requests, required checks must pass, and review threads must be resolved.

## Local development

Requirements: JDK 25 and an internet connection for the first Gradle run. The Gradle wrapper downloads Gradle 9.9 and Fabric Loom dependencies automatically.

```bash
./gradlew test                 # all tests
./gradlew :server:fatJar       # runnable server jar
./gradlew :mod:runClient       # Minecraft 26.4 dev client with the mod loaded
```

- Client config for dev runs: `mod/run/config/multiplayermap.json` (ignored by git).
- Server dev config: either pass `MPMAP_PASSWORD` in the environment, or copy `server/config.example.json` to `server/config.json`, replace the placeholder `passwordSha256` with the digest of a password you choose (`printf '%s' 'your-password' | sha256sum`), and start the server with `--config server/config.json`. The example placeholder is intentionally invalid so the server refuses to start until it is set. `server/config.json` is ignored by git.
- The server web viewer lives in `server/src/main/resources/web/index.html`; it is bundled into the server jar.
- You can try the viewer without launching Minecraft by uploading chunks through the HTTP API (see `docs/http-api.md`). Pointing the mod at a test server requires a running Minecraft client, a loaded world and a player, so it is not a Minecraft-free viewer test.

## What reviewers (and CodeRabbit) look for

- **Security:** validation, auth, rate limiting, bounded bodies, no secret leakage, no path traversal, safe DOM handling in the viewer.
- **Threading:** Minecraft APIs and textures only on the client thread; network work on executors; stale responses rejected by generation/session checks; resources released.
- **Protocol compatibility:** `common/` stays dependency-free; wire changes bump `Protocol.VERSION` and update the server, mod, viewer and API docs together.
- **Tests:** new behavior and error paths have automated coverage; tests are deterministic (no real network, no sleeps).
- **Docs:** user-visible config, commands or behavior changes are reflected in `README.md` and docs.

## Secrets and local files

Never commit:

- `config.json`, `server/config.json`, `.env`, `mod/run/`, `run/`, `data/` or log files
- Real map-server passwords, bearer tokens, private server addresses or player data
- Build outputs or IDE files

The `.gitignore` covers these paths, but check `git status` before committing. Use `.env.example` and `server/config.example.json` as templates only.

## Reporting security issues

Do **not** open a public issue for vulnerabilities. Follow [SECURITY.md](SECURITY.md) and use GitHub's private vulnerability reporting.

## Code style

- Java 25, 4-space indentation, UTF-8, keep lines readable.
- Follow the existing package structure and naming.
- Keep comments focused on *why* (security invariants, threading, protocol details), not restating obvious code.
- Prefer small, testable pure functions in `common/` for coordinate, validation and viewport logic.
