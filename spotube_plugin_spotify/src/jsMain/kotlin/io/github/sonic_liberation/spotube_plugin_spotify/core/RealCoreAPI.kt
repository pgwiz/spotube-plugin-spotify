/*
 * Copyright (C) 2026 Sonic Liberation
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU Affero General Public License for more details.
 *
 * You should have received a copy of the GNU Affero General Public License
 * along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */



package io.github.sonic_liberation.spotube_plugin_spotify.core

import org.spotube.plugin_interfaces.extras.spotor.JsonContentSerializer
import org.spotube.plugin_interfaces.extras.spotor.SpotrClient
import org.spotube.plugin_interfaces.host_apis.Cookie
import org.spotube.plugin_interfaces.host_apis.HttpClientAPI
import org.spotube.plugin_interfaces.host_apis.PersistedStorageAPI
import org.spotube.plugin_interfaces.host_apis.WebViewAPI
import org.spotube.plugin_interfaces.plugin_apis.core.CoreAPI
import org.spotube.plugin_interfaces.plugin_apis.core.PluginUpdateInfo
import io.github.sonic_liberation.spotify_gql_client.gql.CachedResponse
import io.github.sonic_liberation.spotify_gql_client.gql.CredentialsFromCookieResult
import io.github.sonic_liberation.spotify_gql_client.gql.PersistentResponseCache
import io.github.sonic_liberation.spotify_gql_client.gql.SpotifyGQLBaseClient
import io.github.sonic_liberation.spotube_plugin_spotify.services.TOTP
import io.github.sonic_liberation.spotube_plugin_spotify.services.TOTPAlgorithm
import io.github.sonic_liberation.spotube_plugin_spotify.services.TOTPEncoding
import io.github.sonic_liberation.spotube_plugin_spotify.services.TOTPOptions
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import net.swiftzer.semver.SemVer
import kotlin.js.Date
import kotlin.random.Random
import kotlin.time.Clock


private val json = Json { ignoreUnknownKeys = true }

class RealCoreAPI(
    httpClient: HttpClientAPI,
    private val totp: TOTP,
    private val storage: PersistedStorageAPI,
    private val webView: WebViewAPI
) : CoreAPI {
    private val scope = CoroutineScope(Dispatchers.Main)
    private var refreshJob: Job? = null

    // Single-flight guard: restore, the scheduled refresh, a 401 from the
    // GQL client and login can all want a fresh token at the same moment;
    // without this they each ran the full nuance -> server-time -> token
    // chain concurrently.
    private val refreshMutex = Mutex()

    // The TOTP "nuance" secret and the server clock offset change rarely,
    // yet both were re-fetched sequentially on every token refresh.
    private var cachedNuance: NuanceInfo? = null
    private var cachedNuanceAtMs: Long = 0
    private var serverTimeOffsetSec: Long? = null
    private var serverTimeOffsetAtMs: Long = 0

    private var loginCompleting = false

    private var cachedUpdateInfo: PluginUpdateInfo? = null
    private var cachedUpdateCheckedAtMs: Long = 0
    private var updateCheckDone = false
    private var client = SpotrClient(httpClient) {
        serializer = JsonContentSerializer(json)
    }

    override suspend fun checkPluginUpdates(currentVersion: SemVer): PluginUpdateInfo? {
        val now = Clock.System.now().toEpochMilliseconds()
        if (updateCheckDone && now - cachedUpdateCheckedAtMs < UPDATE_CHECK_TTL_MILLIS) {
            return cachedUpdateInfo
        }
        // A slow or failing GitHub request must not stall or break startup:
        // bound it, swallow failures, and cache the outcome for hours.
        val result = runCatching {
            withRequestTimeout {
                val response = client.get {
                    url("https://api.github.com/repos/$GITHUB_REPO/releases/latest")
                    headers {
                        append("Accept", "application/vnd.github+json")
                        append("User-Agent", "spotube-plugin-spotify")
                    }
                }
                if (response.statusCode != 200) {
                    console.log("[RealCoreAPI.checkPluginUpdates] GitHub responded with ${response.statusCode}")
                    return@withRequestTimeout null
                }

                val release = response.body<GitHubRelease>()
                val latestVersion = runCatching { SemVer.parse(release.tagName.removePrefix("v")) }
                    .getOrNull() ?: return@withRequestTimeout null

                if (latestVersion <= currentVersion) return@withRequestTimeout null

                val asset = release.assets.firstOrNull { it.name.endsWith(".smplug") }
                    ?: return@withRequestTimeout null

                PluginUpdateInfo(
                    latestVersion = latestVersion.toString(),
                    directDownloadUrl = asset.browserDownloadUrl,
                    releaseNotes = release.body ?: release.htmlUrl
                )
            }
        }.getOrNull()
        cachedUpdateInfo = result
        cachedUpdateCheckedAtMs = now
        updateCheckDone = true
        return result
    }

    override fun supportMarkdownText(currentVersion: SemVer): String {
        return """
            ### Spotify Plugin for Spotube
            
            Spotify metadata provider plugin for Spotube.
            
            #### Manual Installation / Download URLs:
            - **Latest Release**: `https://github.com/pgwiz/spotube-plugin-spotify/releases/latest/download/plugin.smplug`
            - **v1.0.0 (Backported)**: `https://github.com/pgwiz/spotube-plugin-spotify/releases/download/1.0.0/plugin.smplug`
            - **v1.0.0 (Production Zipline)**: `https://github.com/pgwiz/spotube-plugin-spotify/releases/download/1.0.0/plugin-production.smplug`
            - **Legacy Plugin Reference**: `https://github.com/sonic-liberation/spotube-plugin-spotify/releases/download/0.2.2/plugin.smplug`
              *(Format: `https://github.com/${'$'}LEGACY_REPO/releases/download/${'$'}LEGACY_TAG/plugin.smplug` where `${'$'}LEGACY_REPO=sonic-liberation/spotube-plugin-spotify` and `${'$'}LEGACY_TAG=0.2.2`)*
            
            To install manually, paste the URL above into **Settings > Plugins > Install a Plugin > Download from URL**.
        """.trimIndent()
    }

    override val requiresAuthentication = true

    private val loggedInStateFlow = MutableStateFlow(false)
    override val loggedInFlow = loggedInStateFlow.asStateFlow()

    init {
        // Wire the GQL client's hooks synchronously so the very first
        // metadata call (which may race session restore) can already use
        // the persistent home/library cache and 401-triggered refresh.
        SpotifyGQLBaseClient.persistentCache = StorageResponseCache(storage)
        SpotifyGQLBaseClient.onUnauthorized = { refreshSession(force = true) }
        scope.launch { restoreSession() }
    }

    /**
     * Restore the remembered session. The stored credentials are trusted
     * immediately: [loggedInStateFlow] flips to true as soon as they are
     * decoded, before any network call. Previously an expired/near-expiry
     * token blocked that flip on the whole nuance -> server-time -> token
     * chain (twice on failure, with no timeouts), which is the login
     * flash/hang on startup. Refresh now happens in the background, and
     * any request that races it with the old token is retried after a
     * 401-triggered refresh (see SpotifyGQLBaseClient.onUnauthorized).
     */
    private suspend fun restoreSession() {
        val credentialsRaw = runCatching { storage.getString("credentials") }.getOrNull()
            ?: return
        val credentials = runCatching {
            json.decodeFromString<CredentialsFromCookieResult>(credentialsRaw)
        }.getOrNull()
        if (credentials == null ||
            credentials.accessToken.isBlank() ||
            credentials.cookies.none { it.name == "sp_dc" && it.value.isNotBlank() }
        ) {
            // Corrupt/legacy stored value: drop it instead of throwing
            // inside the init coroutine and leaving the plugin half-dead.
            console.log("[RealCoreAPI.restoreSession] Stored session invalid, clearing it")
            runCatching { storage.remove("credentials") }
            runCatching { SpotifyGQLBaseClient.clearResponseCache() }
            return
        }

        SpotifyGQLBaseClient.credentials = credentials
        loggedInStateFlow.value = true

        val now = Clock.System.now().toEpochMilliseconds()
        if (credentials.expiration - now <= REFRESH_MARGIN_MILLIS) {
            scope.launch {
                refreshSession()
                scheduleForRefresh()
            }
        } else {
            scheduleForRefresh()
        }
    }

    private suspend fun storeSession(
        credentials: CredentialsFromCookieResult
    ) {
        // Account switch: cached home/library/profile belong to the previous
        // account and must not be served to the new one. Compared in memory
        // only; cookie values are never logged or persisted elsewhere.
        val previousSpDc = SpotifyGQLBaseClient.credentials
            ?.cookies?.firstOrNull { it.name == "sp_dc" }?.value
        val newSpDc = credentials.cookies.firstOrNull { it.name == "sp_dc" }?.value
        if (previousSpDc != null && newSpDc != null && previousSpDc != newSpDc) {
            SpotifyGQLBaseClient.clearResponseCache()
        }
        storage.putString("credentials", json.encodeToString(credentials))
        SpotifyGQLBaseClient.credentials = credentials
    }

    /**
     * Single-flight token refresh. Returns true when a usable token is in
     * place afterwards (including "another caller already refreshed it").
     */
    private suspend fun refreshSession(force: Boolean = false): Boolean =
        refreshMutex.withLock { refreshSessionLocked(force) }

    // Kept as a separate function on purpose: inlining this body into the
    // withLock lambda made Kotlin/JS emit a generator containing a labelled
    // break (the return@withLock early returns) plus an inner try/catch
    // around a yield, all inside withLock's try/finally. QuickJS (Zipline's
    // compiler, both 1.27 and 1.28) crashes on that shape with
    // "unconsistent stack size: 2 4", failing
    // compileDevelopmentExecutableKotlinJsZipline. Do not re-inline.
    private suspend fun refreshSessionLocked(force: Boolean): Boolean {
        val credentials = SpotifyGQLBaseClient.credentials ?: return false
        val now = Clock.System.now().toEpochMilliseconds()
        if (!force && credentials.expiration - now > REFRESH_MARGIN_MILLIS) {
            return true
        }
        return try {
            storeSession(credentialsFromCookie(credentials.cookies))
            true
        } catch (e: Throwable) {
            console.log("[RealCoreAPI.refreshSession] Failed to refresh session: ${e.message}")
            false
        }
    }

    private fun scheduleForRefresh() {
        // One loop, cancelled and restarted on login/logout/restore, instead
        // of a self-recursing chain that could pile up overlapping copies.
        refreshJob?.cancel()
        refreshJob = scope.launch {
            var failureBackoffMs = MIN_REFRESH_DELAY_MILLIS
            while (true) {
                val expiration = SpotifyGQLBaseClient.credentials?.expiration
                if (expiration == null) {
                    console.log("[RealCoreAPI.scheduleForRefresh] Cannot schedule refresh: missing credentials")
                    return@launch
                }

                // Some token responses can come back with a lifetime shorter
                // than REFRESH_MARGIN_MILLIS; always enforce a sane minimum
                // delay so we never re-request faster than that floor.
                val remainingMillis = expiration - Clock.System.now().toEpochMilliseconds()
                val delayMillis =
                    (remainingMillis - REFRESH_MARGIN_MILLIS).coerceAtLeast(MIN_REFRESH_DELAY_MILLIS)
                delay(timeMillis = delayMillis)

                if (refreshSession()) {
                    failureBackoffMs = MIN_REFRESH_DELAY_MILLIS
                } else {
                    // Bounded exponential backoff instead of retrying the
                    // full token chain every 30s forever on failure.
                    delay(timeMillis = failureBackoffMs)
                    failureBackoffMs = (failureBackoffMs * 2)
                        .coerceAtMost(MAX_REFRESH_BACKOFF_MILLIS)
                }
            }
        }
    }

    /**
     * Durable home/library/profile responses in plugin storage, so a cold
     * start can render from cache (stale-while-revalidate) instead of
     * waiting on the network. Keys are opaque hashes from the GQL client;
     * no credentials are stored here. Bodies are size-capped and every
     * entry is dropped on logout, account switch and any mutation.
     */
    private class StorageResponseCache(
        private val storage: PersistedStorageAPI,
    ) : PersistentResponseCache {
        private val mutex = Mutex()

        override suspend fun read(key: String): CachedResponse? = mutex.withLock {
            val raw = runCatching { storage.getString(PREFIX + key) }.getOrNull()
                ?: return@withLock null
            runCatching { json.decodeFromString<CachedResponse>(raw) }.getOrNull()
        }

        override suspend fun write(key: String, entry: CachedResponse) {
            if (entry.body.length > MAX_PERSISTED_BODY_CHARS) return
            mutex.withLock {
                runCatching {
                    storage.putString(PREFIX + key, json.encodeToString(entry))
                    val index = readIndexLocked()
                    if (key !in index) {
                        storage.putString(INDEX_KEY, (index + key).joinToString("\n"))
                    }
                }
            }
        }

        override suspend fun clear() {
            mutex.withLock {
                runCatching {
                    readIndexLocked().forEach { storage.remove(PREFIX + it) }
                    storage.remove(INDEX_KEY)
                }
            }
        }

        private suspend fun readIndexLocked(): List<String> {
            val raw = runCatching { storage.getString(INDEX_KEY) }.getOrNull()
                ?: return emptyList()
            return raw.split("\n").filter { it.isNotBlank() }
        }

        companion object {
            private const val PREFIX = "resp_cache:"
            private const val INDEX_KEY = "resp_cache_index"
            private const val MAX_PERSISTED_BODY_CHARS = 384_000
        }
    }

    private suspend fun <T> withRequestTimeout(block: suspend () -> T): T =
        withTimeoutOrNull(REQUEST_TIMEOUT_MILLIS) { block() }
            ?: throw Exception("Request timed out after ${REQUEST_TIMEOUT_MILLIS}ms")

    private suspend fun serverTimeSeconds(forceRefresh: Boolean = false): Long {
        val nowMs = Clock.System.now().toEpochMilliseconds()
        val cachedOffset = serverTimeOffsetSec
        if (!forceRefresh && cachedOffset != null &&
            nowMs - serverTimeOffsetAtMs < SERVER_TIME_TTL_MILLIS
        ) {
            return nowMs / 1000 + cachedOffset
        }
        val response = withRequestTimeout {
            client.get {
                url("https://open.spotify.com/api/server-time")
            }
        }
        val serverSec = response.body<ServerTimeResponse>().serverTime
        serverTimeOffsetSec = serverSec - nowMs / 1000
        serverTimeOffsetAtMs = nowMs
        return serverSec
    }

    private suspend fun generateTimedOnTimePassword(
        secret: String,
        serverTimestampSeconds: Long,
    ): String {
        val res = this.totp.generate(
            key = secret, options = TOTPOptions(
                digits = 6,
                algorithm = TOTPAlgorithm.SHA1,
                encoding = TOTPEncoding.BASE32,
                period = 30,
                timestamp = serverTimestampSeconds
            )
        )
        return res.otp
    }

    private suspend fun getLatestNuance(cached: Boolean = true): NuanceInfo {
        val nowMs = Clock.System.now().toEpochMilliseconds()
        val hit = cachedNuance
        if (cached && hit != null && nowMs - cachedNuanceAtMs < NUANCE_TTL_MILLIS) {
            return hit
        }
        val timestamp = nowMs
        val nuance = withRequestTimeout {
            client.get {
                url("https://gist.githubusercontent.com/raw/22ed9c6ba463899e933427f7de1f0eef/nuances.json")
                if (!cached) {
                    parameter("t", timestamp.toString())
                }
            }.body<List<NuanceInfo>>()
        }.maxByOrNull { it.v } ?: throw Exception("No nuances found")
        cachedNuance = nuance
        cachedNuanceAtMs = nowMs
        return nuance
    }

    private fun randomBytesFromMath(length: Int): String {
        val bytes = mutableListOf<String>()

        for (i in 0 until length) {
            bytes.add(Random.nextInt(256).toString())
        }

        return bytes.joinToString("")
    }


    private suspend fun getToken(
        mode: String = "transport",
        totp: String, spDc: String, totpVer: Int
    ): GetTokenResponse {
        val accessTokenUrl =
            "https://open.spotify.com/api/token?reason=$mode&productType=web-player&totp=$totp&totpServer=$totp&totpVer=$totpVer"

        val userAgent =
            "${Date.now()}${Random.nextInt(100) * 1000}${randomBytesFromMath(16)}".split("")
                .joinToString("")

        // Never log the token URL (contains the TOTP) or the sp_dc cookie:
        // both are live credentials. This previously printed them.
        return withRequestTimeout {
            client.get {
                url(accessTokenUrl)
                headers {
                    append("User-Agent", userAgent)
                    append("Cookie", spDc)
                }
            }.let { it ->
                if (it.statusCode != 200) {
                    throw Exception("Failed to get token: ${it.statusCode}")
                }
                val body = it.body<SpotifyTokenResponse>()

                GetTokenResponse(
                    body = body, headers = it.headers.map { (key, value) ->
                        key to value.joinToString(";")
                    }.toMap()
                )
            }
        }
    }

    private suspend fun credentialsFromCookie(cookies: List<Cookie>): CredentialsFromCookieResult {
        val spDc = cookies.firstOrNull { it.name == "sp_dc" }?.value
            ?: throw Exception("sp_dc cookie not found")

        suspend fun attempt(cachedNuance: Boolean): GetTokenResponse {
            // Nuance and server time are independent: fetch them in
            // parallel (and usually both are served from the TTL caches
            // above, leaving only the token request itself).
            val (nuance, serverSec) = coroutineScope {
                val nuanceDeferred = async { getLatestNuance(cached = cachedNuance) }
                val serverDeferred = async { serverTimeSeconds(forceRefresh = !cachedNuance) }
                nuanceDeferred.await() to serverDeferred.await()
            }
            val totp = generateTimedOnTimePassword(nuance.s, serverSec)
            return getToken(
                totp = totp,
                spDc = "sp_dc=$spDc;",
                mode = "transport",
                totpVer = nuance.v,
            )
        }

        val token = runCatching { attempt(cachedNuance = true) }
            .getOrElse {
                // Bust the nuance/server-time caches once, in case the
                // secret rotated or the clock offset drifted.
                attempt(cachedNuance = false)
            }

        return CredentialsFromCookieResult(
            cookies = cookies,
            accessToken = token.body.accessToken,
            expiration = token.body.accessTokenExpirationTimestampMs
        )
    }



    companion object {
        private const val GITHUB_REPO = "pgwiz/spotube-plugin-spotify"

        private val exp = Regex(
            """^https://accounts\.spotify\.com/[^/]+/status($|\?.*)$"""
        )

        // Refresh the access token a bit before it actually expires, so in-flight/queued
        // requests don't race against expiration and fail with 401.
        private const val REFRESH_MARGIN_MILLIS = 60_000L

        // Floor for the refresh delay. Guards against tight refresh loops when a token's
        // actual lifetime is shorter than REFRESH_MARGIN_MILLIS, or on repeated failures.
        private const val MIN_REFRESH_DELAY_MILLIS = 30_000L

        private const val MAX_REFRESH_BACKOFF_MILLIS = 300_000L

        // Per-request cap for nuance / server-time / token / update-check
        // calls, which previously had no timeout at all.
        private const val REQUEST_TIMEOUT_MILLIS = 8_000L

        private const val NUANCE_TTL_MILLIS = 21_600_000L // 6h
        private const val SERVER_TIME_TTL_MILLIS = 3_600_000L // 1h
        private const val UPDATE_CHECK_TTL_MILLIS = 21_600_000L // 6h
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    override suspend fun login() {
        loginCompleting = false
        webView.webviewCreatedFlow()
            .take(1)
            .flatMapLatest {
                webView.urlChangeFlow()
            }.onEach { url ->
                val safeUrl =
                    if (url.endsWith("/") && url.length > 1) url.substring(
                        0,
                        url.length - 1
                    ) else url

                val hasMatch = exp.matches(safeUrl)

                if (hasMatch && !loginCompleting) {
                    // The status URL can be reported more than once; only
                    // the first match may exchange cookies for a token.
                    loginCompleting = true
                    try {
                        val cookies = webView.getCookies("https://spotify.com")
                        storeSession(credentialsFromCookie(cookies))
                        webView.exitWebView()
                        loggedInStateFlow.value = true
                        scheduleForRefresh()
                    } catch (e: Throwable) {
                        loginCompleting = false
                        console.log("[RealCoreAPI.login] Failed to establish session: ${e.message}")
                    }
                }
            }.launchIn(scope)

        webView.navigateTo("https://accounts.spotify.com/")
    }

    override suspend fun logout() {
        refreshJob?.cancel()
        loginCompleting = false
        loggedInStateFlow.value = false
        SpotifyGQLBaseClient.credentials = null
        // Cached home/library/profile are account data: drop in-memory and
        // persisted copies so the next account never sees them.
        SpotifyGQLBaseClient.clearResponseCache()
        storage.remove("credentials")
    }
}
