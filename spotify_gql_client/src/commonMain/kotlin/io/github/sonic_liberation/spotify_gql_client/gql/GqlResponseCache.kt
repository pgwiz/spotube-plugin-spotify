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

import kotlinx.serialization.Serializable

/**
 * A raw (still-encoded) response body plus when it was stored.
 *
 * Bodies are cached instead of decoded models so one cache can serve every
 * response type, and so a stale entry can be re-decoded by whichever caller
 * asks for it. [tag] is the GraphQL operation name (or a coarse route tag for
 * REST calls) and is what mutation invalidation matches on.
 */
@Serializable
data class CachedResponse(
    val body: String,
    val storedAtMs: Long,
    val tag: String,
)

/**
 * Optional durable backing for a small set of volatile-but-valuable responses
 * (home feed, library, profile). Implemented by the plugin host layer over
 * its persisted storage; the GQL client itself has no storage access.
 *
 * Implementations must never store credentials here: keys are opaque hashes
 * of method + URL + request body and values are response bodies only.
 */
interface PersistentResponseCache {
    suspend fun read(key: String): CachedResponse?
    suspend fun write(key: String, entry: CachedResponse)
    suspend fun clear()
}

/**
 * Bounded in-memory TTL cache. Not thread-safe on its own: callers guard it
 * with a mutex (see [SpotifyGQLBaseClient]).
 *
 * Freshness / stale-while-revalidate policy lives in the caller; this class
 * only stores entries and evicts oldest-first once [maxEntries] is exceeded.
 * A plain [LinkedHashMap] is used because access-order maps are not part of
 * the Kotlin common standard library.
 */
class GqlResponseCache(private val maxEntries: Int = DEFAULT_MAX_ENTRIES) {
    private val entries = LinkedHashMap<String, CachedResponse>()

    val size: Int get() = entries.size

    fun get(key: String): CachedResponse? = entries[key]

    fun put(key: String, entry: CachedResponse) {
        // Re-insert so a refreshed entry counts as newest for eviction.
        entries.remove(key)
        entries[key] = entry
        while (entries.size > maxEntries) {
            val oldest = entries.keys.firstOrNull() ?: break
            entries.remove(oldest)
        }
    }

    fun invalidateTags(tags: Set<String>) {
        if (tags.isEmpty()) return
        val doomed = entries.entries.filter { it.value.tag in tags }.map { it.key }
        doomed.forEach { entries.remove(it) }
    }

    fun clear() {
        entries.clear()
    }

    companion object {
        const val DEFAULT_MAX_ENTRIES = 128
    }
}

/** HTTP failure carrying only the status code. Response bodies are never
 *  embedded in exceptions: they can be huge and may echo request data. */
class SpotifyHttpException(val statusCode: Int) :
    Exception("Spotify request failed with status code $statusCode")
