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

package io.github.sonic_liberation.spotify_gql_client

import io.github.sonic_liberation.spotify_gql_client.gql.CachedResponse
import io.github.sonic_liberation.spotify_gql_client.gql.GqlResponseCache
import io.github.sonic_liberation.spotify_gql_client.gql.tracks.TracksClient
import io.github.sonic_liberation.spotify_gql_client.loader.ResourceLoader
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import org.spotube.plugin_interfaces.host_apis.HttpClientAPI
import org.spotube.plugin_interfaces.host_apis.HttpMethod
import org.spotube.plugin_interfaces.host_apis.HttpResponse
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class ResponseCacheTest {
    private class CountingHttpClient(
        private val handler: (Int) -> HttpResponse,
    ) : HttpClientAPI {
        var calls = 0
            private set

        override suspend fun request(
            method: HttpMethod,
            url: String,
            requestHeaders: Map<String, String>?,
            body: String?,
        ): HttpResponse {
            calls++
            return handler(calls)
        }
    }

    @Test
    fun `cache evicts oldest and invalidates by tag`() {
        val cache = GqlResponseCache(maxEntries = 2)
        cache.put("a", CachedResponse("1", 0, "home"))
        cache.put("b", CachedResponse("2", 0, "getTrack"))
        cache.put("c", CachedResponse("3", 0, "home"))

        assertNull(cache.get("a"))
        assertNotNull(cache.get("b"))
        assertNotNull(cache.get("c"))

        cache.invalidateTags(setOf("home"))
        assertNotNull(cache.get("b"))
        assertNull(cache.get("c"))
    }

    @Test
    fun `getTrack second call is served from cache`() = runTest {
        val body = ResourceLoader().readText("getTrack_200.json")
        val client = CountingHttpClient {
            HttpResponse(statusCode = 200, headers = emptyMap(), body = body)
        }
        val tracks = TracksClient(client)

        assertNotNull(tracks.getTrack("spotify:track:0Ji9UonfwC90rbZ4IaQhOb"))
        assertNotNull(tracks.getTrack("spotify:track:0Ji9UonfwC90rbZ4IaQhOb"))
        assertEquals(1, client.calls)
    }

    @Test
    fun `getTrack retries a transient 503`() = runTest {
        val body = ResourceLoader().readText("getTrack_200.json")
        val client = CountingHttpClient { call ->
            if (call == 1) {
                HttpResponse(statusCode = 503, headers = emptyMap(), body = "")
            } else {
                HttpResponse(statusCode = 200, headers = emptyMap(), body = body)
            }
        }
        val tracks = TracksClient(client)

        assertNotNull(tracks.getTrack("spotify:track:0Ji9UonfwC90rbZ4IaQhOb"))
        assertEquals(2, client.calls)
    }

    @Test
    fun `getTrack fails fast on a long Retry-After instead of hanging`() = runTest {
        val client = CountingHttpClient {
            HttpResponse(
                statusCode = 429,
                headers = mapOf("Retry-After" to "60"),
                body = "",
            )
        }
        val tracks = TracksClient(client)

        assertNull(tracks.getTrack("spotify:track:0Ji9UonfwC90rbZ4IaQhOb"))
        assertEquals(1, client.calls)
    }

    private class ScriptedHttpClient(
        private val handler: suspend (Int) -> HttpResponse,
    ) : HttpClientAPI {
        var calls = 0
            private set

        override suspend fun request(
            method: HttpMethod,
            url: String,
            requestHeaders: Map<String, String>?,
            body: String?,
        ): HttpResponse {
            calls++
            return handler(calls)
        }
    }

    @Test
    fun `slow connection - request slower than timeout does not hang forever`() = runTest {
        val body = ResourceLoader().readText("getTrack_200.json")
        val client = ScriptedHttpClient { call ->
            // First attempt crawls (slow network); retry answers normally.
            if (call == 1) delay(60_000)
            HttpResponse(statusCode = 200, headers = emptyMap(), body = body)
        }
        val tracks = TracksClient(client)

        // Virtual time: the per-attempt timeout must cut the slow attempt and
        // the bounded retry must still deliver the track.
        assertNotNull(tracks.getTrack("spotify:track:0Ji9UonfwC90rbZ4IaQhOb"))
    }

    @Test
    fun `gone and back - network drop then return recovers and cache survives`() = runTest {
        val body = ResourceLoader().readText("getTrack_200.json")
        var online = true
        val client = ScriptedHttpClient {
            if (!online) throw RuntimeException("network unreachable")
            HttpResponse(statusCode = 200, headers = emptyMap(), body = body)
        }
        val tracks = TracksClient(client)

        // Online: fills the cache.
        assertNotNull(tracks.getTrack("spotify:track:0Ji9UonfwC90rbZ4IaQhOb"))
        val callsWhenOnline = client.calls

        // Gone: cached track still served without touching the network.
        online = false
        assertNotNull(tracks.getTrack("spotify:track:0Ji9UonfwC90rbZ4IaQhOb"))
        assertEquals(callsWhenOnline, client.calls)

        // Back: a fresh track resolves again after the drop.
        online = true
        assertNotNull(tracks.getTrack("spotify:track:0Ji9UonfwC90rbZ4IaQhOb"))
    }
}
