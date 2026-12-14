# Session Operational Changelog
_Append-only. Newest first. Never edit past entries._

## [2026-12-14] — Zipline QuickJS crash fixed, verified, merged
- Bisect: main compiles Zipline OK; PR code failed on both Zipline 1.27 and 1.28 with `QuickJsException: unconsistent stack size: 2 4`. Per-file/per-function QuickJS compile isolated `refreshSession` in RealCoreAPI: Kotlin/JS generator with labelled break (return@withLock) + inner try/catch around yield inside withLock try/finally crashes QuickJS compiler.
- Fix: extract `refreshSessionLocked()`; `refreshSession` is now only `refreshMutex.withLock { refreshSessionLocked(force) }`. Do not re-inline (comment in code).
- Verified: compileDevelopment+ProductionExecutableKotlinJsZipline BUILD SUCCESSFUL; packageDevelopment+ProductionPlugin BUILD SUCCESSFUL; :spotify_gql_client:jvmTest 49/53 (4 BrowseClient IntegrationTests fail TLS live-network, identical on main — pre-existing). jsTest could not run: Gradle Node download TLS cert failure via proxy. Device/APK test remains Andrés's.

## [2026-12-12] — Branch `muse/plugin-fast-track-session`
- **Event**: Fast track get/play, playback-hang and remembered-login fixes (PR only, not merged; static verification only — no Java on the VM, Gradle/tests NOT run).
- **Root causes**: no request timeout anywhere; 429 `Retry-After` honoured inline up to 60s on the track path; zero response caching/in-flight dedupe; embed fallback was a bare no-timeout request after GQL exhausted retries; session restore blocked `loggedInFlow` on the sequential nuance→server-time→token chain (×2 on failure) when the stored token was expired; no 401-triggered refresh; token URL + `sp_dc` cookie were printed to console.
- **Fixes**: per-attempt timeouts + bounded backoff retry (idempotent reads only, long Retry-After fails fast), TTL raw-body cache with in-flight dedupe and stale-while-revalidate (home/library/profile also persisted in plugin storage, size-capped, cleared on logout/account-switch/mutation), single-flight token refresh with cached nuance (6h) + server-clock offset (1h) fetched in parallel, optimistic session restore (logged-in immediately from stored credentials, refresh in background), 401→refresh→retry-once hook, secret logging removed, playlist create/update independent calls parallelised.
- **New files**: `gql/GqlResponseCache.kt`, `commonTest/.../ResponseCacheTest.kt`.

## [2026-10-27 21:30:00 UTC] — Branch `main`
- **Event**: Keyless Spotify Embed Fallback & Resilience
- **Operational Scope**: Implemented keyless Spotify embed fallback parsing `https://open.spotify.com/embed/track/{id}` (`<script id="__NEXT_DATA__">`) to extract metadata and audio preview MP3s (`p.scdn.co`) when GQL `getTrack` returns null or fails with 401/429.

### AST & Code Modifications
- `spotify_gql_client/src/commonMain/kotlin/io/github/sonic_liberation/spotify_gql_client/gql/tracks/TracksModels.kt`:
  - Added `SpotifyEmbedTrack`, `SpotifyEmbedArtist`, and `SpotifyEmbedImage` data models.
- `spotify_gql_client/src/commonMain/kotlin/io/github/sonic_liberation/spotify_gql_client/gql/tracks/TracksClient.kt`:
  - Implemented `getTrackEmbed(id)` and portable string-indexing parser `parseTrackFromEmbedHtml(html, defaultId)`.
  - Added `runCatching` resilience around `getTrack(uri)`.
- `spotube_plugin_spotify/src/commonMain/kotlin/io/github/sonic_liberation/spotube_plugin_spotify/core/RealMetadataTrackAPI.kt`:
  - Updated `getTrack(id)` to fall back to `spotifyGQLClient.tracks.getTrackEmbed(id)` when GQL track response is null.
  - Implemented `SpotifyEmbedTrack.toMetadataTrack()` mapper with direct audio preview URL fallback in `externalUri`.
- `spotify_gql_client/src/commonTest/kotlin/io/github/sonic_liberation/spotify_gql_client/TracksClientTest.kt`:
  - Added unit test verifying `__NEXT_DATA__` embed HTML parsing.

### Command Results
- `./gradlew :spotify_gql_client:jvmTest`: Passed.
- `./gradlew :spotube_plugin_spotify:jvmTest`: Passed.
- `./gradlew packageProductionPlugin packageDevelopmentPlugin`: BUILD SUCCESSFUL.

---
## [2026-10-27 11:19:17 UTC] — Branch `main` (HEAD: `c18c85f`)
- **Event**: Automated Context Compaction
- **Operational Scope**: Synchronized repository ground-truth into `dev_md_guides/`

### AST & Code Modifications
- *No AST code modifications detected in active diff.*

---
## [2026-10-27 11:16:08 UTC] — Branch `main` (HEAD: `c33e7f5`)
- **Event**: Automated Context Compaction
- **Operational Scope**: Synchronized repository ground-truth into `dev_md_guides/`

### AST & Code Modifications
- *No AST code modifications detected in active diff.*

---
## [2026-10-27 11:07:56 UTC] — Branch `main` (HEAD: `8bd6444`)
- **Event**: Automated Context Compaction
- **Operational Scope**: Synchronized repository ground-truth into `dev_md_guides/`

### AST & Code Modifications
- *No AST code modifications detected in active diff.*

---
## [2026-10-27 11:06:44 UTC] — Branch `main` (HEAD: `8bd6444`)
- **Event**: Automated Context Compaction
- **Operational Scope**: Synchronized repository ground-truth into `dev_md_guides/`

### AST & Code Modifications
- *No AST code modifications detected in active diff.*

---
## [2026-10-27 09:43:00 UTC] — Branch `main` (HEAD: `79be863`)
- **Event**: Plugin Release 1.0.0 & Release Workflow Modernization
- **Operational Scope**: Created GitHub Release `1.0.0` on `pgwiz/spotube-plugin-spotify` with dual assets (`plugin.smplug` and `plugin-production.smplug`), enhanced GitHub Actions release workflow with tag triggers and idempotent upload, added cross-platform Python fallback to `scripts/backport-legacy-plugin.sh`, updated README and `RealCoreAPI.kt` with manual install URLs and legacy reference, and documented manual install flow in Spotube.

### AST & Code Modifications
- `spotube-plugin-spotify/.github/workflows/release.yml`:
  - Added `push: tags: ['v*', '[0-9]+.[0-9]+.[0-9]+*', 'continuous']` triggers.
  - Set concurrency to `publish-${{ github.event.inputs.channel || github.ref }}`.
  - Updated checkout and java setup actions to `@v4`.
  - Added upload of `plugin-production.smplug` alongside `plugin.smplug`.
  - Made release step idempotent using `gh release view` and `gh release upload --clobber`.
- `spotube-plugin-spotify/scripts/backport-legacy-plugin.sh`:
  - Added Python 3 fallback when `jq` or `zip` utilities are absent.
  - Enabled clean cross-platform execution on Windows and Linux.
- `spotube-plugin-spotify/spotube_plugin_spotify/src/jsMain/kotlin/io/github/sonic_liberation/spotube_plugin_spotify/core/RealCoreAPI.kt`:
  - Updated `supportMarkdownText` to return copyable manual download URLs and legacy reference.
- `spotube-plugin-spotify/README.MD`:
  - Added comprehensive "Installation > Manual Install via URL (in Spotube)" guide with copyable URLs for latest, v1.0.0, and legacy release `0.2.2`.
- `spotube/composeApp/src/commonMain/kotlin/org/spotube/spotube/modules/plugin/PluginScreen.kt`:
  - Added `"pgwiz"` and `"sonic-liberation"` to `VERIFIED_PLUGIN_OWNERS`.
- `spotube/README.md`:
  - Added "Plugins" section documenting manual installation via URL.

### Command Results
- `./gradlew :spotube_plugin_spotify:packageProductionPlugin`: BUILD SUCCESSFUL.
- `bash scripts/backport-legacy-plugin.sh ...`: Generated `plugin.smplug` (927,660 bytes) and `plugin-production.smplug` (905,457 bytes).
- `gh release create 1.0.0 ... --repo pgwiz/spotube-plugin-spotify`: Published release with both assets.
- `git push origin main` / `git push origin master`: Both repos synchronized to GitHub.

---

