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

package io.github.sonic_liberation.spotify_gql_client.gql

import org.spotube.plugin_interfaces.host_apis.HttpClientAPI
import org.spotube.plugin_interfaces.host_apis.HttpMethod
import org.spotube.plugin_interfaces.host_apis.HttpResponse
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.random.Random
import kotlin.time.Clock
import io.github.sonic_liberation.spotify_gql_client.services.UserAgents
import kotlinx.serialization.KSerializer
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.buildClassSerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.modules.SerializersModule
import kotlinx.serialization.modules.polymorphic
import kotlinx.serialization.modules.subclass

abstract class SpotifyGQLBaseClient(protected val client: HttpClientAPI) {
    companion object {
        const val SPOTIFY_GQL_ENDPOINT = "https://api-partner.spotify.com/pathfinder/v2/query"
        const val SPOTIFY_REST_ENDPOINT = "https://spclient.wg.spotify.com"
        var credentials: CredentialsFromCookieResult? = null

        const val DEFAULT_TIMEOUT_MS = 10_000L
        const val DEFAULT_MAX_RETRIES = 2
        private const val BASE_BACKOFF_MS = 300L
        private const val MAX_RETRY_WAIT_MS = 4_000L
        private const val MAX_RETRY_AFTER_SEC = 5L
        private val RETRYABLE_STATUSES = setOf(502, 503, 504)
        private const val FNV_OFFSET_BASIS = -3750763034362895579L
        private const val FNV_PRIME = 1099511628211L

        /**
         * Invoked (single-flight) when a request comes back 401, so the host
         * layer can refresh the access token from the stored cookies. Return
         * true if a fresh token is now in [credentials] and the request
         * should be retried once. Without this hook an expired token failed
         * every request until the scheduled refresh happened to fire.
         */
        var onUnauthorized: (suspend () -> Boolean)? = null

        /** Durable backing for home/library/profile responses, if wired. */
        var persistentCache: PersistentResponseCache? = null

        // Shared across every sub-client: they all wrap the same host
        // HttpClientAPI instance, and cache keys include that instance's
        // identity, so independent clients (e.g. test mocks) never share
        // entries while production sub-clients dedupe against each other.
        private val responseCache = GqlResponseCache()
        private val cacheMutex = Mutex()
        private val inFlight = mutableMapOf<String, Pair<String, Deferred<HttpResponse>>>()
        private val unauthorizedMutex = Mutex()
        private val cacheScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

        /** Operation tags whose cached reads a mutation can make wrong. */
        private val VOLATILE_TAGS = setOf(
            "home", "homeSection", "libraryV3", "fetchLibraryTracks",
            "areEntitiesInLibrary", "isCurated", "fetchPlaylist",
            "profileAttributes",
        )

        /** Drop every cached response (account switch / logout). */
        suspend fun clearResponseCache() {
            cacheMutex.withLock {
                responseCache.clear()
                inFlight.clear()
            }
            runCatching { persistentCache?.clear() }
        }

        private suspend fun invalidateVolatile() {
            cacheMutex.withLock {
                responseCache.invalidateTags(VOLATILE_TAGS)
                val doomed = inFlight.entries
                    .filter { it.value.first in VOLATILE_TAGS }
                    .map { it.key }
                doomed.forEach { inFlight.remove(it) }
            }
            // Everything persisted is volatile (home/library/profile), so a
            // mutation invalidates the durable copies too.
            runCatching { persistentCache?.clear() }
        }

        private fun nowMs(): Long = Clock.System.now().toEpochMilliseconds()
        fun getDefaultHeaders() = mapOf(
            "Content-Type" to "application/json",
            "Accept" to "application/json",
            "Authorization" to "Bearer ${credentials?.accessToken ?: ""}",
            "Cookie" to credentials?.cookies?.joinToString("; ") { "${it.name}=${it.value}" }
                .orEmpty(),
            "User-Agent" to UserAgents.random()
        )

        val json = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
            classDiscriminator = "__typename"
            serializersModule = SerializersModule {
                polymorphic(ResponseWrapper::class) {
                    subclass(AlbumResponseWrapper::class)
                    subclass(ArtistResponseWrapper::class)
                    subclass(PlaylistResponseWrapper::class)
                    subclass(TrackResponseWrapper::class)
                    subclass(UserResponseWrapper::class)
                    subclass(GenreResponseWrapper::class)
                    subclass(LibraryPseudoPlaylistResponseWrapper::class)
                    subclass(BrowseSectionContainerWrapper::class)
                    subclass(BrowseXlinkResponseWrapper::class)
                    subclass(UnknownTypeResponseWrapper::class)
                }
                polymorphic(ContentItem::class) {
                    subclass(Album::class)
                    subclass(Artist::class)
                    subclass(Playlist::class)
                    subclass(Track::class)
                    subclass(User::class)
                    subclass(Genre::class)
                    subclass(PseudoPlaylist::class)
                    subclass(NotFound::class)
                    subclass(GenericError::class)
                    subclass(UnknownTypeContent::class)
                    subclass(HomeResponsePayload::class)
                    subclass(HomeSectionCollection::class)
                    subclass(HomeSection::class)
                    subclass(LibraryPage::class)
                    subclass(UserLibraryTrackPage::class)
                    subclass(UserLibraryTrackResponse::class)
                    subclass(AlbumOrPrereleasePage::class)
                    subclass(PlaylistItemsPage::class)
                    subclass(ConcertV2::class)
                    subclass(ImageV2::class)
                    subclass(MusicVideosPage::class)
                    subclass(TrackAudioAssociationPage::class)
                    subclass(VisualIdentityImage::class)
                    subclass(AddItemsToPlaylistPayload::class)
                    subclass(RemoveItemsFromPlaylistPayload::class)
                    subclass(RootlistItemMutationResult::class)
                }
                polymorphic(HomeSectionDataUnion::class) {
                    subclass(HomeGenericSectionData::class)
                    subclass(HomeRecentlyPlayedSectionData::class)
                    subclass(HomeFeedBaselineSectionData::class)
                    subclass(HomeShortsSectionData::class)
                    subclass(HomeRecsItemData::class)
                    subclass(HomeUnsupportedSectionData::class)
                    defaultDeserializer { HomeUnsupportedSectionData.serializer() }
                }
                polymorphic(BrowseSectionDataUnion::class) {
                    subclass(BrowseGenericSectionData::class)
                    subclass(BrowseGridSectionData::class)
                    subclass(BrowseRelatedSectionData::class)
                    subclass(BrowseShortsSectionData::class)
                    subclass(BrowseUnsupportedSectionData::class)
                    defaultDeserializer { BrowseUnsupportedSectionData.serializer() }
                }
            }
        }
    }

    object HomeSectionDataUnionSerializer : KSerializer<HomeSectionDataUnion> {
        override val descriptor: SerialDescriptor = buildClassSerialDescriptor("HomeSectionDataUnion")

        override fun deserialize(decoder: Decoder): HomeSectionDataUnion {
            val jsonDecoder = decoder as? JsonDecoder
                ?: throw IllegalStateException("HomeSectionDataUnion can only be deserialized from JSON")
            val element = jsonDecoder.decodeJsonElement()
            val typename = (element as? JsonObject)?.get("__typename")?.jsonPrimitive?.content
            return try {
                when (typename) {
                    "HomeGenericSectionData" -> json.decodeFromJsonElement(HomeGenericSectionData.serializer(), element)
                    "HomeRecentlyPlayedSectionData" -> json.decodeFromJsonElement(HomeRecentlyPlayedSectionData.serializer(), element)
                    "HomeFeedBaselineSectionData" -> json.decodeFromJsonElement(HomeFeedBaselineSectionData.serializer(), element)
                    "HomeShortsSectionData" -> json.decodeFromJsonElement(HomeShortsSectionData.serializer(), element)
                    "HomeRecsItemData" -> json.decodeFromJsonElement(HomeRecsItemData.serializer(), element)
                    "HomeUnsupportedSectionData" -> json.decodeFromJsonElement(HomeUnsupportedSectionData.serializer(), element)
                    else -> {
                        println("Unknown HomeSectionDataUnion type: $typename, treating as HomeUnsupportedSectionData")
                        HomeUnsupportedSectionData(__typename = typename ?: "HomeUnsupportedSectionData")
                    }
                }
            } catch (e: Exception) {
                println("Failed to deserialize HomeSectionDataUnion type: $typename, error: ${e.message}")
                HomeUnsupportedSectionData(__typename = typename ?: "HomeUnsupportedSectionData")
            }
        }

        override fun serialize(encoder: Encoder, value: HomeSectionDataUnion) {
            when (value) {
                is HomeGenericSectionData -> encoder.encodeSerializableValue(HomeGenericSectionData.serializer(), value)
                is HomeRecentlyPlayedSectionData -> encoder.encodeSerializableValue(HomeRecentlyPlayedSectionData.serializer(), value)
                is HomeFeedBaselineSectionData -> encoder.encodeSerializableValue(HomeFeedBaselineSectionData.serializer(), value)
                is HomeShortsSectionData -> encoder.encodeSerializableValue(HomeShortsSectionData.serializer(), value)
                is HomeRecsItemData -> encoder.encodeSerializableValue(HomeRecsItemData.serializer(), value)
                is HomeUnsupportedSectionData -> encoder.encodeSerializableValue(HomeUnsupportedSectionData.serializer(), value)
            }
        }
    }

    object ResponseWrapperSerializer : KSerializer<ResponseWrapper> {
        override val descriptor: SerialDescriptor = buildClassSerialDescriptor("ResponseWrapper")

        override fun deserialize(decoder: Decoder): ResponseWrapper {
            val jsonDecoder = decoder as? JsonDecoder
                ?: throw IllegalStateException("ResponseWrapper can only be deserialized from JSON")
            val element = jsonDecoder.decodeJsonElement()
            val typename = (element as? JsonObject)?.get("__typename")?.jsonPrimitive?.content
            return try {
                when (typename) {
                    "AlbumResponseWrapper" -> json.decodeFromJsonElement(AlbumResponseWrapper.serializer(), element)
                    "ArtistResponseWrapper" -> json.decodeFromJsonElement(ArtistResponseWrapper.serializer(), element)
                    "PlaylistResponseWrapper" -> json.decodeFromJsonElement(PlaylistResponseWrapper.serializer(), element)
                    "TrackResponseWrapper" -> json.decodeFromJsonElement(TrackResponseWrapper.serializer(), element)
                    "UserResponseWrapper" -> json.decodeFromJsonElement(UserResponseWrapper.serializer(), element)
                    "GenreResponseWrapper" -> json.decodeFromJsonElement(GenreResponseWrapper.serializer(), element)
                    "LibraryPseudoPlaylistResponseWrapper" -> json.decodeFromJsonElement(LibraryPseudoPlaylistResponseWrapper.serializer(), element)
                    "BrowseSectionContainerWrapper" -> json.decodeFromJsonElement(BrowseSectionContainerWrapper.serializer(), element)
                    "BrowseXlinkResponseWrapper" -> json.decodeFromJsonElement(BrowseXlinkResponseWrapper.serializer(), element)
                    else -> {
                        println("Unknown ResponseWrapper type: $typename, treating as UnknownTypeResponseWrapper")
                        UnknownTypeResponseWrapper(__typename = typename ?: "UnknownType")
                    }
                }
            } catch (e: Exception) {
                println("Failed to deserialize ResponseWrapper type: $typename, error: ${e.message}")
                UnknownTypeResponseWrapper(__typename = typename ?: "UnknownType")
            }
        }

        override fun serialize(encoder: Encoder, value: ResponseWrapper) {
            when (value) {
                is AlbumResponseWrapper -> encoder.encodeSerializableValue(AlbumResponseWrapper.serializer(), value)
                is ArtistResponseWrapper -> encoder.encodeSerializableValue(ArtistResponseWrapper.serializer(), value)
                is PlaylistResponseWrapper -> encoder.encodeSerializableValue(PlaylistResponseWrapper.serializer(), value)
                is TrackResponseWrapper -> encoder.encodeSerializableValue(TrackResponseWrapper.serializer(), value)
                is UserResponseWrapper -> encoder.encodeSerializableValue(UserResponseWrapper.serializer(), value)
                is GenreResponseWrapper -> encoder.encodeSerializableValue(GenreResponseWrapper.serializer(), value)
                is LibraryPseudoPlaylistResponseWrapper -> encoder.encodeSerializableValue(LibraryPseudoPlaylistResponseWrapper.serializer(), value)
                is BrowseSectionContainerWrapper -> encoder.encodeSerializableValue(BrowseSectionContainerWrapper.serializer(), value)
                is BrowseXlinkResponseWrapper -> encoder.encodeSerializableValue(BrowseXlinkResponseWrapper.serializer(), value)
                is UnknownTypeResponseWrapper -> encoder.encodeSerializableValue(UnknownTypeResponseWrapper.serializer(), value)
            }
        }
    }

    protected fun restUrl(path: String) = "$SPOTIFY_REST_ENDPOINT$path"

    protected fun mergeHeaders(requestHeaders: Map<String, String>? = null): Map<String, String> =
        getDefaultHeaders() + (requestHeaders ?: emptyMap())

    /**
     * Execute one request with a per-attempt timeout, bounded retry with
     * backoff, optional TTL caching and stale-while-revalidate.
     *
     * Previously there was no timeout at all (a stalled host request hung
     * playback indefinitely), retries only covered 429/503, and a
     * `Retry-After` of up to 60s was honoured inline — all on the track
     * get/play path. Now: each attempt is capped at [timeoutMs], network
     * errors and 502/503/504 are retried for idempotent reads, a long
     * `Retry-After` fails fast instead of blocking the caller, and a 401
     * triggers one single-flight token refresh via [onUnauthorized].
     *
     * Caching only applies when [cacheTtlMs] > 0, which callers set for
     * read-only queries; mutations never pass a TTL and instead invalidate
     * volatile cached reads on success. With [staleMs] > 0 an entry older
     * than the TTL but younger than TTL + [staleMs] is returned immediately
     * while a background refresh replaces it (home/library revisit is then
     * instant), and an even older entry is still served if the refresh
     * fails outright (offline revisit beats an error screen).
     */
    suspend fun executeRequest(
        method: HttpMethod,
        url: String,
        requestHeaders: Map<String, String>? = null,
        body: String? = null,
        cacheTtlMs: Long = 0,
        staleMs: Long = 0,
        persistCache: Boolean = false,
        idempotent: Boolean = method == HttpMethod.Get,
        timeoutMs: Long = DEFAULT_TIMEOUT_MS,
        maxRetries: Int = DEFAULT_MAX_RETRIES,
        includeAuthHeaders: Boolean = true,
    ): HttpResponse {
        if (cacheTtlMs <= 0) {
            val res = executeWithRetry(
                method, url, requestHeaders, body,
                idempotent = idempotent, timeoutMs = timeoutMs,
                maxRetries = maxRetries, includeAuthHeaders = includeAuthHeaders,
            )
            if (!idempotent) invalidateVolatile()
            return res
        }

        val tag = operationTag(url, body)
        // The durable key must survive restarts, so it cannot include the
        // client identity; the in-memory key does, to isolate clients.
        val durableKey = cacheKey(method, url, body)
        val key = "${client.hashCode()}|$durableKey"

        var entry = cacheMutex.withLock { responseCache.get(key) }
        if (entry == null && persistCache) {
            entry = runCatching { persistentCache?.read(durableKey) }.getOrNull()
            if (entry != null) {
                val restored = entry
                cacheMutex.withLock { responseCache.put(key, restored) }
            }
        }

        if (entry != null) {
            val ageMs = nowMs() - entry.storedAtMs
            if (ageMs in 0..cacheTtlMs) return entry.toHttpResponse()
            if (ageMs in 0..(cacheTtlMs + staleMs)) {
                refreshInBackground(
                    key, durableKey, tag, method, url, requestHeaders, body,
                    persistCache, timeoutMs, maxRetries, includeAuthHeaders,
                )
                return entry.toHttpResponse()
            }
        }

        return try {
            loadDeduped(key, tag) {
                val res = executeWithRetry(
                    method, url, requestHeaders, body,
                    idempotent = true, timeoutMs = timeoutMs,
                    maxRetries = maxRetries, includeAuthHeaders = includeAuthHeaders,
                )
                val resBody = res.body
                if (!resBody.isNullOrBlank()) {
                    val fresh = CachedResponse(resBody, nowMs(), tag)
                    cacheMutex.withLock { responseCache.put(key, fresh) }
                    if (persistCache) {
                        runCatching { persistentCache?.write(durableKey, fresh) }
                    }
                }
                res
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Serve the last known copy rather than failing the screen/track.
            entry?.toHttpResponse() ?: throw e
        }
    }

    private fun CachedResponse.toHttpResponse(): HttpResponse =
        HttpResponse(statusCode = 200, headers = emptyMap(), body = body)

    private fun refreshInBackground(
        key: String,
        durableKey: String,
        tag: String,
        method: HttpMethod,
        url: String,
        requestHeaders: Map<String, String>?,
        body: String?,
        persistCache: Boolean,
        timeoutMs: Long,
        maxRetries: Int,
        includeAuthHeaders: Boolean,
    ) {
        cacheScope.launch {
            runCatching {
                loadDeduped(key, tag) {
                    val res = executeWithRetry(
                        method, url, requestHeaders, body,
                        idempotent = true, timeoutMs = timeoutMs,
                        maxRetries = maxRetries, includeAuthHeaders = includeAuthHeaders,
                    )
                    val resBody = res.body
                    if (!resBody.isNullOrBlank()) {
                        val fresh = CachedResponse(resBody, nowMs(), tag)
                        cacheMutex.withLock { responseCache.put(key, fresh) }
                        if (persistCache) {
                            runCatching { persistentCache?.write(durableKey, fresh) }
                        }
                    }
                    res
                }
            }
        }
    }

    /**
     * Share one in-flight load between concurrent callers for the same key
     * (e.g. host asking for a track, its album and saved-state at once, or
     * home + genres on startup). The load runs in [cacheScope] so one
     * caller being cancelled does not kill it for the others.
     */
    private suspend fun loadDeduped(
        key: String,
        tag: String,
        loader: suspend () -> HttpResponse,
    ): HttpResponse {
        val deferred = cacheMutex.withLock {
            inFlight[key]?.second ?: cacheScope.async { loader() }
                .also { inFlight[key] = tag to it }
        }
        try {
            return deferred.await()
        } finally {
            cacheMutex.withLock {
                if (inFlight[key]?.second === deferred) inFlight.remove(key)
            }
        }
    }

    suspend fun executeWithRetry(
        method: HttpMethod,
        url: String,
        requestHeaders: Map<String, String>?,
        body: String?,
        maxRetries: Int = DEFAULT_MAX_RETRIES,
        idempotent: Boolean = method == HttpMethod.Get,
        timeoutMs: Long = DEFAULT_TIMEOUT_MS,
        includeAuthHeaders: Boolean = true,
    ): HttpResponse {
        var attempt = 0
        var refreshedAfter401 = false
        while (true) {
            val tokenAtStart = credentials?.accessToken
            var failure: Exception? = null
            val res = try {
                withTimeoutOrNull(timeoutMs) {
                    client.request(
                        method, url,
                        if (includeAuthHeaders) mergeHeaders(requestHeaders)
                        else requestHeaders ?: emptyMap(),
                        body,
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failure = e
                null
            }

            if (res == null) {
                // Timeout (withTimeoutOrNull) or a transport error. Only
                // idempotent reads are retried: replaying a mutation whose
                // outcome is unknown could duplicate it.
                if (idempotent && attempt < maxRetries) {
                    delay(backoffMs(attempt))
                    attempt++
                    continue
                }
                throw failure
                    ?: Exception("Spotify request timed out after ${timeoutMs}ms")
            }

            if (res.statusCode == 401 && !refreshedAfter401 && onUnauthorized != null) {
                refreshedAfter401 = true
                val refreshed = unauthorizedMutex.withLock {
                    val current = credentials?.accessToken
                    if (current != null && current != tokenAtStart) {
                        true // Another caller already refreshed while we waited.
                    } else {
                        runCatching { onUnauthorized?.invoke() == true }
                            .getOrDefault(false)
                    }
                }
                if (refreshed) continue
            }

            val retryableStatus = res.statusCode == 429 ||
                (idempotent && res.statusCode in RETRYABLE_STATUSES)
            if (retryableStatus && attempt < maxRetries) {
                val retryAfterSec = res.headers.entries
                    .firstOrNull { it.key.equals("Retry-After", ignoreCase = true) }
                    ?.value?.toLongOrNull()
                if (retryAfterSec != null && retryAfterSec > MAX_RETRY_AFTER_SEC) {
                    // Honouring a long Retry-After inline is what made track
                    // loads hang; fail fast so callers can fall back.
                    throw SpotifyHttpException(res.statusCode)
                }
                val waitMs = retryAfterSec?.times(1000L) ?: backoffMs(attempt)
                delay(waitMs.coerceAtMost(MAX_RETRY_WAIT_MS))
                attempt++
                continue
            }

            if (res.statusCode >= 400) {
                throw SpotifyHttpException(res.statusCode)
            }
            return res
        }
    }

    private fun backoffMs(attempt: Int): Long =
        (BASE_BACKOFF_MS shl attempt.coerceAtMost(4)) + Random.nextLong(0, 200)

    /** GraphQL operation name if present, else a coarse route tag. */
    private fun operationTag(url: String, body: String?): String {
        if (body != null) {
            val marker = "\"operationName\":\""
            val start = body.indexOf(marker)
            if (start >= 0) {
                val from = start + marker.length
                val end = body.indexOf('"', from)
                if (end > from) return body.substring(from, end)
            }
        }
        return url.substringBefore('?').substringAfterLast('/')
    }

    /**
     * Opaque cache key. The body can contain session-derived variables
     * (home's sp_t), so the body itself is never used as a key that could
     * be persisted or logged; a 64-bit FNV-1a hash plus length stands in.
     */
    private fun cacheKey(method: HttpMethod, url: String, body: String?): String {
        var hash = FNV_OFFSET_BASIS
        fun mix(text: String) {
            for (ch in text) {
                hash = hash xor ch.code.toLong()
                hash *= FNV_PRIME
            }
        }
        mix(method.name)
        mix(url)
        mix(body.orEmpty())
        return "${hash.toString(16)}:${body?.length ?: 0}"
    }

    protected suspend inline fun <reified T> get(
        url: String,
        requestHeaders: Map<String, String>? = null,
        cacheTtlMs: Long = 0,
        staleMs: Long = 0,
        timeoutMs: Long = DEFAULT_TIMEOUT_MS,
        maxRetries: Int = DEFAULT_MAX_RETRIES,
    ): T? {
        val res = executeRequest(
            HttpMethod.Get, url, requestHeaders, null,
            cacheTtlMs = cacheTtlMs, staleMs = staleMs,
            timeoutMs = timeoutMs, maxRetries = maxRetries,
        )

        if (res.body == null || res.body!!.isBlank()) {
            return null
        }

        return json.decodeFromString<T>(res.body!!)
    }

    protected suspend inline fun <reified T, reified B> post(
        url: String,
        body: B,
        requestHeaders: Map<String, String>? = null,
        cacheTtlMs: Long = 0,
        staleMs: Long = 0,
        persistCache: Boolean = false,
        timeoutMs: Long = DEFAULT_TIMEOUT_MS,
        maxRetries: Int = DEFAULT_MAX_RETRIES,
        // A cached POST is a read-only GraphQL query by construction in
        // this client; uncached POSTs are mutations and are not replayed.
        idempotent: Boolean = cacheTtlMs > 0,
    ): T? {
        val bodyJson = json.encodeToString(body)

        val res = executeRequest(
            HttpMethod.Post, url, requestHeaders, bodyJson,
            cacheTtlMs = cacheTtlMs, staleMs = staleMs,
            persistCache = persistCache, idempotent = idempotent,
            timeoutMs = timeoutMs, maxRetries = maxRetries,
        )

        if (res.body == null || res.body!!.isBlank()) {
            return null
        }

        return json.decodeFromString<T>(res.body!!)
    }

    protected suspend inline fun <reified T, reified B> put(
        url: String,
        body: B,
        requestHeaders: Map<String, String>? = null,
    ): T? {
        val bodyJson = json.encodeToString(body)

        val res = executeRequest(
            HttpMethod.Put, url, requestHeaders, bodyJson, idempotent = false,
        )

        if (res.body == null || res.body!!.isBlank()) {
            return null
        }

        return json.decodeFromString<T>(res.body!!)
    }

    protected suspend inline fun <reified T, reified B> delete(
        url: String,
        requestHeaders: Map<String, String>? = null,
        body: B,
    ): T? {
        val bodyJson = json.encodeToString(body)
        val res = executeRequest(
            HttpMethod.Delete, url, requestHeaders, bodyJson, idempotent = false,
        )

        if (res.body == null || res.body!!.isBlank()) {
            return null
        }

        return json.decodeFromString<T>(res.body!!)
    }

}
