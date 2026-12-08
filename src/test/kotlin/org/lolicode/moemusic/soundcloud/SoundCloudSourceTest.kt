package org.lolicode.moemusic.soundcloud

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.lolicode.moemusic.api.IdentifierResolutionResult
import org.lolicode.moemusic.api.SourceRateLimitException
import org.lolicode.moemusic.api.model.TrackInfo
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull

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
}
