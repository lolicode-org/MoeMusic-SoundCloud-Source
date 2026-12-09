package org.lolicode.moemusic.soundcloud

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.lolicode.moemusic.api.IdentifierResolutionResult
import org.lolicode.moemusic.api.LocalizedText
import org.lolicode.moemusic.api.SourceRateLimitException
import org.lolicode.moemusic.api.TrackUnavailableException
import org.lolicode.moemusic.api.UserResult
import org.lolicode.moemusic.api.model.SearchQuery
import org.lolicode.moemusic.api.model.TrackInfo
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SoundCloudSourceTest {
    @Test
    fun trackUrlParserCanonicalizesOwnedUrls() {
        assertEquals(
            "https://soundcloud.com/artist/track-name",
            parseSoundCloudTrackUrl("https://www.soundcloud.com/artist/track-name?si=abc"),
        )
        assertNull(parseSoundCloudTrackUrl("https://soundcloud.com/artist/likes"))
        assertNull(parseSoundCloudTrackUrl("https://example.com/artist/track-name"))
        assertNull(parseSoundCloudTrackUrl("https://soundcloud.com.evil.test/artist/track-name"))
        assertNull(parseSoundCloudTrackUrl("https://user@soundcloud.com/artist/track-name"))
        assertNull(parseSoundCloudTrackUrl("https://soundcloud.com/artist/" + "x".repeat(2048)))
    }

    @Test
    fun trackParserKeepsNumericIdentityAndOnlyAcceptsProgressiveMp3() {
        val parsed = parseSoundCloudTrack(
            Json.parseToJsonElement(
                """{"kind":"track","id":123,"title":"Track","duration":120000,"user":{"username":"Artist"},"media":{"transcodings":[{"url":"https://api-v2.soundcloud.com/media/123","format":{"protocol":"progressive","mime_type":"audio/mpeg"}},{"url":"https://api-v2.soundcloud.com/media/456","format":{"protocol":"hls","mime_type":"audio/mp4"}}]}}""",
            ).jsonObject,
        )

        assertEquals("123", parsed?.id)
        assertEquals("Artist", parsed?.artist)
        assertEquals("https://api-v2.soundcloud.com/media/123", parsed?.progressiveLookupUrl)
    }

    @Test
    fun trackParserRejectsFragmentedLookupUrls() {
        val parsed = parseSoundCloudTrack(
            Json.parseToJsonElement(
                """{"kind":"track","id":123,"title":"Track","media":{"transcodings":[{"url":"https://api-v2.soundcloud.com/media/123#fragment","format":{"protocol":"progressive","mime_type":"audio/mpeg"}}]}}""",
            ).jsonObject,
        )

        assertNull(parsed?.progressiveLookupUrl)
    }

    @Test
    fun trackParserRejectsSnippedAndOversizedMetadata() {
        val snipped = parseSoundCloudTrack(
            Json.parseToJsonElement(
                """{"kind":"track","id":123,"title":"Track","policy":"SNIP","media":{"transcodings":[{"url":"https://api-v2.soundcloud.com/media/123/preview/stream/progressive","snipped":true,"format":{"protocol":"progressive","mime_type":"audio/mpeg"}}]}}""",
            ).jsonObject,
        )
        val oversized = parseSoundCloudTrack(
            Json.parseToJsonElement("""{"id":123,"title":"${"x".repeat(513)}"}""").jsonObject,
        )

        assertEquals(true, snipped?.blocked)
        assertNull(snipped?.progressiveLookupUrl)
        assertNull(oversized)
        assertEquals(false, hasSafeJsonNesting("[".repeat(65) + "]".repeat(65)))
        assertEquals(true, hasSafeJsonNesting("{\"value\":\"[[[\"}"))
    }

    @Test
    fun disablesDeferredMetadataRefreshAndCachesMetadataBetweenSubmitAndResolve(): Unit = runBlocking {
        val trackFetchCalls = AtomicInteger(0)
        val lookupCalls = AtomicInteger(0)
        val now = AtomicLong(1_700_000_000_000L)
        val source = SoundCloudSource(
            initialConfig = SoundCloudConfig(enabled = true, clientId = "testclientid123"),
            textFetcher = { url ->
                when {
                    url.contains("/resolve?") -> {
                        trackFetchCalls.incrementAndGet()
                        """{"kind":"track","id":123,"title":"Track","duration":120000,"user":{"username":"Artist"},"media":{"transcodings":[{"url":"https://api-v2.soundcloud.com/media/123","format":{"protocol":"progressive","mime_type":"audio/mpeg"}}]}}"""
                    }
                    url.contains("/tracks/123") -> {
                        trackFetchCalls.incrementAndGet()
                        """{"kind":"track","id":123,"title":"Track","duration":120000,"user":{"username":"Artist"},"media":{"transcodings":[{"url":"https://api-v2.soundcloud.com/media/123","format":{"protocol":"progressive","mime_type":"audio/mpeg"}}]}}"""
                    }
                    url.contains("/media/123") -> {
                        lookupCalls.incrementAndGet()
                        """{"url":"https://cf-media.sndcdn.com/stream.mp3"}"""
                    }
                    else -> null
                }
            },
            clockMs = { now.get() },
        )

        assertFalse(source.supportsDeferredMetadataRefresh)
        assertFalse(source.supportsAutoplay)
        val resolved = assertIs<IdentifierResolutionResult.Resolved>(
            source.resolveIdentifier("https://soundcloud.com/artist/track-name", null)
        )
        assertEquals(1, trackFetchCalls.get())

        val playback = source.resolve(resolved.track, null)
        assertEquals(1, trackFetchCalls.get(), "resolve() must reuse cached track metadata without calling /tracks/123")
        assertEquals(1, lookupCalls.get())
        assertEquals("https://cf-media.sndcdn.com/stream.mp3", playback.playback.url)
    }

    @Test
    fun rateLimitPropagatesOnResolve(): Unit = runBlocking {
        val source = SoundCloudSource(
            initialConfig = SoundCloudConfig(enabled = true, clientId = "testclientid123"),
            textFetcher = { throw SourceRateLimitException() },
            clockMs = { 1_700_000_000_000L },
        )
        val track = TrackInfo("123", "Track", emptyList(), 60_000L) {
            sourceId = SoundCloudPlugin.SOURCE_ID
        }
        assertFailsWith<SourceRateLimitException> { source.resolve(track, null) }
        Unit
    }

    @Test
    fun evictsStaleCachedTrackAndRetriesOnProgressiveLookupNotFound(): Unit = runBlocking {
        val trackFetchCalls = AtomicInteger(0)
        val now = AtomicLong(1_700_000_000_000L)
        val source = SoundCloudSource(
            initialConfig = SoundCloudConfig(enabled = true, clientId = "testclientid123"),
            textFetcher = { url ->
                when {
                    url.contains("/resolve?") -> {
                        trackFetchCalls.incrementAndGet()
                        """{"kind":"track","id":123,"title":"Track","duration":120000,"user":{"username":"Artist"},"media":{"transcodings":[{"url":"https://api-v2.soundcloud.com/media/stale","format":{"protocol":"progressive","mime_type":"audio/mpeg"}}]}}"""
                    }
                    url.contains("/tracks/123") -> {
                        trackFetchCalls.incrementAndGet()
                        """{"kind":"track","id":123,"title":"Track","duration":120000,"user":{"username":"Artist"},"media":{"transcodings":[{"url":"https://api-v2.soundcloud.com/media/fresh","format":{"protocol":"progressive","mime_type":"audio/mpeg"}}]}}"""
                    }
                    url.contains("/media/stale") -> null
                    url.contains("/media/fresh") -> """{"url":"https://cf-media.sndcdn.com/fresh.mp3"}"""
                    else -> null
                }
            },
            clockMs = { now.get() },
        )

        val resolved = assertIs<IdentifierResolutionResult.Resolved>(
            source.resolveIdentifier("https://soundcloud.com/artist/track-name", null)
        )
        assertEquals(1, trackFetchCalls.get())

        val playback = source.resolve(resolved.track, null)
        assertEquals(2, trackFetchCalls.get(), "404 on cached lookup URL must evict cache and refetch track metadata once")
        assertEquals("https://cf-media.sndcdn.com/fresh.mp3", playback.playback.url)
    }

    @Test
    fun disabledSourcePassesForeignUrlsAndBlocksOwnedIdentifiers(): Unit = runBlocking {
        val source = SoundCloudSource(
            initialConfig = SoundCloudConfig(enabled = false, clientId = "testclientid123"),
            textFetcher = { error("disabled source must not fetch") },
            clockMs = { 1_700_000_000_000L },
        )

        assertEquals(IdentifierResolutionResult.Pass, source.resolveIdentifier("https://example.com/artist/track", null))
        assertEquals(
            IdentifierResolutionResult.Blocked(LocalizedText.key("error.soundcloud.disabled")),
            source.resolveIdentifier("soundcloud:123", null),
        )
        assertEquals(
            IdentifierResolutionResult.Blocked(LocalizedText.key("error.soundcloud.disabled")),
            source.resolveIdentifier("https://soundcloud.com/artist/track-name", null),
        )
        assertEquals(
            IdentifierResolutionResult.Blocked(LocalizedText.key("error.soundcloud.disabled")),
            source.resolveIdentifier("https://soundcloud.com/artist/likes", null),
        )
    }

    @Test
    fun notFoundMapsToTrackNotFoundAcrossResolveAndResolveIdentifier(): Unit = runBlocking {
        val source = SoundCloudSource(
            initialConfig = SoundCloudConfig(enabled = true, clientId = "testclientid123"),
            textFetcher = { null },
            clockMs = { 1_700_000_000_000L },
        )

        val byUrl = assertIs<IdentifierResolutionResult.Blocked>(
            source.resolveIdentifier("https://soundcloud.com/artist/missing", null)
        )
        assertEquals(LocalizedText.key("error.soundcloud.track_not_found"), byUrl.message)

        val byId = assertIs<IdentifierResolutionResult.Blocked>(
            source.resolveIdentifier("soundcloud:999", null)
        )
        assertEquals(LocalizedText.key("error.soundcloud.track_not_found"), byId.message)

        val track = TrackInfo("999", "Missing", emptyList(), 60_000L) { sourceId = SoundCloudPlugin.SOURCE_ID }
        val ex = assertFailsWith<TrackUnavailableException> { source.resolve(track, null) }
        assertEquals(LocalizedText.key("error.soundcloud.track_not_found"), ex.userMessage)
    }

    @Test
    fun evictsAndRetriesOnHttp403AndNullMediaUrlLookup(): Unit = runBlocking {
        val trackFetches = AtomicInteger(0)
        val source = SoundCloudSource(
            initialConfig = SoundCloudConfig(enabled = true, clientId = "testclientid123"),
            textFetcher = { url ->
                when {
                    url.contains("/resolve?") -> {
                        trackFetches.incrementAndGet()
                        """{"kind":"track","id":123,"title":"Track","duration":120000,"user":{"username":"Artist"},"media":{"transcodings":[{"url":"https://api-v2.soundcloud.com/media/forbidden","format":{"protocol":"progressive","mime_type":"audio/mpeg"}}]}}"""
                    }
                    url.contains("/tracks/123") -> {
                        val n = trackFetches.incrementAndGet()
                        if (n == 2) {
                            """{"kind":"track","id":123,"title":"Track","duration":120000,"user":{"username":"Artist"},"media":{"transcodings":[{"url":"https://api-v2.soundcloud.com/media/empty","format":{"protocol":"progressive","mime_type":"audio/mpeg"}}]}}"""
                        } else {
                            """{"kind":"track","id":123,"title":"Track","duration":120000,"user":{"username":"Artist"},"media":{"transcodings":[{"url":"https://api-v2.soundcloud.com/media/ok","format":{"protocol":"progressive","mime_type":"audio/mpeg"}}]}}"""
                        }
                    }
                    url.contains("/media/forbidden") -> throw FetchFailure("HTTP 403", statusCode = 403)
                    url.contains("/media/empty") -> """{}"""
                    url.contains("/media/ok") -> """{"url":"https://cf-media.sndcdn.com/ok.mp3"}"""
                    else -> null
                }
            },
            clockMs = { 1_700_000_000_000L },
        )

        val resolved = assertIs<IdentifierResolutionResult.Resolved>(
            source.resolveIdentifier("https://soundcloud.com/artist/track-name", null)
        )
        // First resolve hits 403 on cached lookup -> retries -> gets empty media url -> evicts and throws.
        assertFailsWith<TrackUnavailableException> { source.resolve(resolved.track, null) }
        assertEquals(2, trackFetches.get())

        // Because retry failure also evicted the cache, next resolve fetches fresh metadata and succeeds.
        val recovered = source.resolve(resolved.track, null)
        assertEquals(3, trackFetches.get())
        assertEquals("https://cf-media.sndcdn.com/ok.mp3", recovered.playback.url)
    }

    @Test
    fun searchOnlyCachesPlayableTracksAndUpdateConfigGuardsStaleWrites(): Unit = runBlocking {
        val trackFetchCalls = AtomicInteger(0)
        val source = SoundCloudSource(
            initialConfig = SoundCloudConfig(enabled = true, clientId = "testclientid123"),
            textFetcher = { url ->
                when {
                    url.contains("/search/tracks") -> """{"total_results":2,"collection":[
                        {"kind":"track","id":10,"title":"Playable","duration":120000,"user":{"username":"A"},"media":{"transcodings":[{"url":"https://api-v2.soundcloud.com/media/10","format":{"protocol":"progressive","mime_type":"audio/mpeg"}}]}},
                        {"kind":"track","id":11,"title":"Blocked","duration":120000,"policy":"BLOCK","user":{"username":"B"},"media":{"transcodings":[]}}
                    ]}"""
                    url.contains("/tracks/10") -> {
                        trackFetchCalls.incrementAndGet()
                        """{"kind":"track","id":10,"title":"Playable","duration":120000,"user":{"username":"A"},"media":{"transcodings":[{"url":"https://api-v2.soundcloud.com/media/10","format":{"protocol":"progressive","mime_type":"audio/mpeg"}}]}}"""
                    }
                    url.contains("/tracks/11") -> {
                        trackFetchCalls.incrementAndGet()
                        """{"kind":"track","id":11,"title":"Blocked","duration":120000,"policy":"BLOCK","user":{"username":"B"},"media":{"transcodings":[]}}"""
                    }
                    else -> null
                }
            },
            clockMs = { 1_700_000_000_000L },
        )

        assertIs<UserResult.Success<*>>(source.search(SearchQuery("test"), null))
        assertIs<UserResult.Success<*>>(source.getTrackInfo("10", null))
        assertEquals(0, trackFetchCalls.get(), "playable search result should be cached")
        assertIs<UserResult.Success<*>>(source.getTrackInfo("11", null))
        assertEquals(1, trackFetchCalls.get(), "blocked search result must not be cached")

        // Verify configGeneration prevents stale pre-update fetches from writing back into cache.
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val staleFetches = AtomicInteger(0)
        val guardedSource = SoundCloudSource(
            initialConfig = SoundCloudConfig(enabled = true, clientId = "testclientid123"),
            textFetcher = {
                val n = staleFetches.incrementAndGet()
                if (n == 1) {
                    started.countDown()
                    release.await(5, TimeUnit.SECONDS)
                }
                """{"kind":"track","id":55,"title":"Track","duration":120000,"user":{"username":"A"},"media":{"transcodings":[{"url":"https://api-v2.soundcloud.com/media/55","format":{"protocol":"progressive","mime_type":"audio/mpeg"}}]}}"""
            },
            clockMs = { 1_700_000_000_000L },
        )

        val inFlight = async(Dispatchers.Default) { guardedSource.getTrackInfo("55", null) }
        assertTrue(started.await(5, TimeUnit.SECONDS))
        guardedSource.updateConfig(SoundCloudConfig(enabled = true, clientId = "testclientid123"))
        release.countDown()
        inFlight.await()

        assertIs<UserResult.Success<*>>(guardedSource.getTrackInfo("55", null))
        assertEquals(2, staleFetches.get(), "stale in-flight fetch must not populate cache after updateConfig")
    }

    @Test
    fun forwardsTrackAuthorizationAndCoalescesConcurrentClientIdDiscovery(): Unit = runBlocking {
        val homepageCalls = AtomicInteger(0)
        val capturedLookupUrls = mutableListOf<String>()
        val discoveryStarted = CountDownLatch(1)
        val allowDiscoveryFinish = CountDownLatch(1)
        val source = SoundCloudSource(
            initialConfig = SoundCloudConfig(enabled = true, clientId = ""),
            textFetcher = { url ->
                when {
                    url == "https://soundcloud.com" -> {
                        homepageCalls.incrementAndGet()
                        discoveryStarted.countDown()
                        allowDiscoveryFinish.await(5, TimeUnit.SECONDS)
                        """<script src="https://a-v2.sndcdn.com/assets/app.js"></script>"""
                    }
                    url == "https://a-v2.sndcdn.com/assets/app.js" -> """client_id:"discovered_client_id_123456""""
                    url.contains("/tracks/77") -> """{"kind":"track","id":77,"title":"Auth Track","duration":120000,"track_authorization":"jwt-auth-token-99","user":{"username":"A"},"media":{"transcodings":[{"url":"https://api-v2.soundcloud.com/media/77","format":{"protocol":"progressive","mime_type":"audio/mpeg"}}]}}"""
                    url.contains("/media/77") -> {
                        synchronized(capturedLookupUrls) { capturedLookupUrls += url }
                        """{"url":"https://cf-media.sndcdn.com/77.mp3"}"""
                    }
                    else -> null
                }
            },
            clockMs = { 1_700_000_000_000L },
        )

        val job1 = async(Dispatchers.Default) { source.getTrackInfo("77", null) }
        assertTrue(discoveryStarted.await(5, TimeUnit.SECONDS))
        val job2 = async(Dispatchers.Default) { source.getTrackInfo("77", null) }
        Thread.sleep(50)
        allowDiscoveryFinish.countDown()
        val res1 = assertIs<UserResult.Success<TrackInfo?>>(job1.await())
        assertIs<UserResult.Success<TrackInfo?>>(job2.await())
        assertEquals(1, homepageCalls.get(), "concurrent callers must share a single client_id discovery")

        val playback = source.resolve(requireNotNull(res1.value), null)
        assertEquals("https://cf-media.sndcdn.com/77.mp3", playback.playback.url)
        val lookupUrl = capturedLookupUrls.single()
        assertTrue(lookupUrl.contains("client_id=discovered_client_id_123456"))
        assertTrue(lookupUrl.contains("track_authorization=jwt-auth-token-99"))
    }
}
