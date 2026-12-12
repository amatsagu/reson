package com.amatsagu.reson

import com.amatsagu.reson.data.ChannelRssClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ChannelRssClientTest {

    @Test
    fun buildFeedUrls_producesExpectedEndpoints() {
        assertEquals(
            "https://www.youtube.com/feeds/videos.xml?playlist_id=UULF1234567890",
            ChannelRssClient.buildLongFormFeedUrl("UC1234567890"),
        )
        assertEquals(
            "https://www.youtube.com/feeds/videos.xml?channel_id=UC1234567890",
            ChannelRssClient.buildChannelFeedUrl("UC1234567890"),
        )
    }

    @Test
    fun parseAtomFeed_parsesNormalEntriesAndFiltersShortsAndLocked() {
        val sampleXml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <feed xmlns:yt="http://www.youtube.com/xml/schemas/2015"
                  xmlns:media="http://search.yahoo.com/mrss/"
                  xmlns="http://www.w3.org/2005/Atom">
              <entry>
                <id>yt:video:abc123</id>
                <yt:videoId>abc123</yt:videoId>
                <yt:channelId>UCtest</yt:channelId>
                <title>Deep Dive Podcast Episode</title>
                <link rel="alternate" href="https://www.youtube.com/watch?v=abc123"/>
                <author><name>Test Creator</name></author>
                <published>2026-12-01T12:00:00+00:00</published>
                <media:group>
                  <media:thumbnail url="https://i.ytimg.com/vi/abc123/hqdefault.jpg" width="480" height="360"/>
                </media:group>
              </entry>
              <entry>
                <id>yt:video:short1</id>
                <yt:videoId>short1</yt:videoId>
                <yt:channelId>UCtest</yt:channelId>
                <title>Quick Clip</title>
                <link rel="alternate" href="https://www.youtube.com/shorts/short1"/>
                <author><name>Test Creator</name></author>
                <published>2026-12-02T12:00:00+00:00</published>
              </entry>
              <entry>
                <id>yt:video:short2</id>
                <yt:videoId>short2</yt:videoId>
                <yt:channelId>UCtest</yt:channelId>
                <title>Quick tip #shorts</title>
                <link rel="alternate" href="https://www.youtube.com/watch?v=short2"/>
                <author><name>Test Creator</name></author>
                <published>2026-12-02T13:00:00+00:00</published>
              </entry>
              <entry>
                <id>yt:video:locked1</id>
                <yt:videoId>locked1</yt:videoId>
                <yt:channelId>UCtest</yt:channelId>
                <title>[Members only] Bonus Q&amp;A</title>
                <link rel="alternate" href="https://www.youtube.com/watch?v=locked1"/>
                <author><name>Test Creator</name></author>
                <published>2026-12-02T14:00:00+00:00</published>
              </entry>
            </feed>
        """.trimIndent()

        val videos = ChannelRssClient.parseAtomFeed(sampleXml, "UCfallback", "Fallback")
        assertEquals(1, videos.size)
        val v = videos.first()
        assertEquals("abc123", v.id)
        assertEquals("UCtest", v.channelId)
        assertEquals("Test Creator", v.channelTitle)
        assertEquals("Deep Dive Podcast Episode", v.title)
        assertEquals("https://www.youtube.com/watch?v=abc123", v.webpageUrl)
        assertEquals("https://i.ytimg.com/vi/abc123/hqdefault.jpg", v.thumbnailUrl)
        assertTrue(v.releaseTimestamp > 0L)
        assertEquals(0, v.durationSeconds)
    }

    @Test
    fun computeAdaptiveSyncTtlMs_scalesWithUploadFrequencyAndFailures() {
        val nowMs = 1_765_000_000_000L
        val nowSec = nowMs / 1000L
        val hourMs = 60 * 60 * 1000L
        val daySec = 24 * 60 * 60L

        assertEquals(15 * 60 * 1000L, ChannelRssClient.computeAdaptiveSyncTtlMs(nowSec - daySec, nowMs))
        assertEquals(1 * hourMs, ChannelRssClient.computeAdaptiveSyncTtlMs(nowSec - 7 * daySec, nowMs))
        assertEquals(4 * hourMs, ChannelRssClient.computeAdaptiveSyncTtlMs(nowSec - 30 * daySec, nowMs))
        assertEquals(12 * hourMs, ChannelRssClient.computeAdaptiveSyncTtlMs(nowSec - 120 * daySec, nowMs))
        assertEquals(12 * hourMs, ChannelRssClient.computeAdaptiveSyncTtlMs(0L, nowMs))

        // Failing RSS channels falling back to yt-dlp enforce at least a 2h cooldown
        assertEquals(2 * hourMs, ChannelRssClient.computeAdaptiveSyncTtlMs(nowSec - daySec, nowMs, rssFailCount = 2))
    }
}
