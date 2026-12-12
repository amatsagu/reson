package com.amatsagu.reson.data

import android.util.Log
import com.amatsagu.reson.YtDlpManager
import com.amatsagu.reson.model.Channel
import com.amatsagu.reson.model.Video
import org.w3c.dom.Element
import org.w3c.dom.Node
import org.xml.sax.InputSource
import java.io.ByteArrayOutputStream
import java.io.StringReader
import java.net.HttpURLConnection
import java.net.URL
import java.time.OffsetDateTime
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.random.Random

sealed interface RssFetchResult {
    data class Success(
        val videos: List<Video>,
        val etag: String,
        val lastModified: String,
        val source: String,
    ) : RssFetchResult

    data class NotModified(
        val etag: String,
        val lastModified: String,
        val source: String,
    ) : RssFetchResult

    data class RateLimited(val retryAfterMs: Long) : RssFetchResult

    data class FallbackToYtDlp(val reason: String, val markChannelAsYtDlp: Boolean = false) : RssFetchResult
}

class ChannelRssClient {
    private val consecutiveRateLimits = AtomicInteger(0)
    private val cooldownUntilEpochMs = AtomicLong(0L)

    fun isCircuitOpen(nowMs: Long = System.currentTimeMillis()): Boolean {
        return nowMs < cooldownUntilEpochMs.get()
    }

    fun resetCooldown() {
        consecutiveRateLimits.set(0)
        cooldownUntilEpochMs.set(0L)
    }

    fun fetchLatestVideos(
        channel: Channel,
        forceRetryRss: Boolean = false,
    ): RssFetchResult {
        if (!channel.id.startsWith("UC")) {
            return RssFetchResult.FallbackToYtDlp("Channel ID is not a UC* ID")
        }
        if (isCircuitOpen()) {
            val remaining = (cooldownUntilEpochMs.get() - System.currentTimeMillis()).coerceAtLeast(1_000L)
            return RssFetchResult.RateLimited(remaining)
        }
        if (!forceRetryRss && channel.rssSource == SOURCE_YTDLP) {
            return RssFetchResult.FallbackToYtDlp("Channel configured for yt-dlp fallback")
        }

        // Prefer UULF (long-form uploads playlist) to skip Shorts at the source; fall back to UC feed on 404.
        if (channel.rssSource != SOURCE_UC) {
            val uulfEtag = if (channel.rssSource == SOURCE_UULF) channel.rssEtag else ""
            val uulfLastMod = if (channel.rssSource == SOURCE_UULF) channel.rssLastModified else ""
            val uulfResult = executeFeedRequest(
                url = buildLongFormFeedUrl(channel.id),
                source = SOURCE_UULF,
                channelId = channel.id,
                channelTitle = channel.title,
                etag = uulfEtag,
                lastModified = uulfLastMod,
            )
            when (uulfResult) {
                is InternalHttpResult.Success -> return RssFetchResult.Success(
                    videos = uulfResult.videos,
                    etag = uulfResult.etag,
                    lastModified = uulfResult.lastModified,
                    source = SOURCE_UULF,
                )
                is InternalHttpResult.NotModified -> return RssFetchResult.NotModified(
                    etag = uulfResult.etag,
                    lastModified = uulfResult.lastModified,
                    source = SOURCE_UULF,
                )
                is InternalHttpResult.RateLimited -> return RssFetchResult.RateLimited(uulfResult.retryAfterMs)
                is InternalHttpResult.NotFound -> {
                    Log.d(TAG, "UULF feed unavailable for ${channel.title} (${channel.id}), falling back to UC RSS")
                }
                is InternalHttpResult.TransientError -> {
                    return RssFetchResult.FallbackToYtDlp(uulfResult.reason)
                }
            }
        }

        val ucEtag = if (channel.rssSource == SOURCE_UC) channel.rssEtag else ""
        val ucLastMod = if (channel.rssSource == SOURCE_UC) channel.rssLastModified else ""
        return when (
            val ucResult = executeFeedRequest(
                url = buildChannelFeedUrl(channel.id),
                source = SOURCE_UC,
                channelId = channel.id,
                channelTitle = channel.title,
                etag = ucEtag,
                lastModified = ucLastMod,
            )
        ) {
            is InternalHttpResult.Success -> RssFetchResult.Success(
                videos = ucResult.videos,
                etag = ucResult.etag,
                lastModified = ucResult.lastModified,
                source = SOURCE_UC,
            )
            is InternalHttpResult.NotModified -> RssFetchResult.NotModified(
                etag = ucResult.etag,
                lastModified = ucResult.lastModified,
                source = SOURCE_UC,
            )
            is InternalHttpResult.RateLimited -> RssFetchResult.RateLimited(ucResult.retryAfterMs)
            is InternalHttpResult.NotFound -> RssFetchResult.FallbackToYtDlp(
                reason = "Both UULF and UC RSS feeds returned 404",
                markChannelAsYtDlp = true,
            )
            is InternalHttpResult.TransientError -> RssFetchResult.FallbackToYtDlp(ucResult.reason)
        }
    }

    private sealed interface InternalHttpResult {
        data class Success(val videos: List<Video>, val etag: String, val lastModified: String) : InternalHttpResult
        data class NotModified(val etag: String, val lastModified: String) : InternalHttpResult
        data class RateLimited(val retryAfterMs: Long) : InternalHttpResult
        data object NotFound : InternalHttpResult
        data class TransientError(val reason: String) : InternalHttpResult
    }

    private fun executeFeedRequest(
        url: String,
        source: String,
        channelId: String,
        channelTitle: String,
        etag: String,
        lastModified: String,
    ): InternalHttpResult {
        var connection: HttpURLConnection? = null
        return try {
            connection = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                instanceFollowRedirects = true
                setRequestProperty("Accept", "application/atom+xml, application/xml, text/xml;q=0.9, */*;q=0.8")
                setRequestProperty("User-Agent", USER_AGENT)
                if (etag.isNotBlank()) {
                    setRequestProperty("If-None-Match", etag)
                }
                if (lastModified.isNotBlank()) {
                    setRequestProperty("If-Modified-Since", lastModified)
                }
            }

            val code = connection.responseCode
            val responseEtag = connection.getHeaderField("ETag")?.trim().orEmpty().ifBlank { etag }
            val responseLastMod = connection.getHeaderField("Last-Modified")?.trim().orEmpty().ifBlank { lastModified }

            when (code) {
                HttpURLConnection.HTTP_OK -> {
                    consecutiveRateLimits.set(0)
                    val xml = readBodyBounded(connection)
                    val videos = parseAtomFeed(xml, channelId, channelTitle)
                    InternalHttpResult.Success(videos, responseEtag, responseLastMod)
                }
                HttpURLConnection.HTTP_NOT_MODIFIED -> {
                    consecutiveRateLimits.set(0)
                    InternalHttpResult.NotModified(responseEtag, responseLastMod)
                }
                HTTP_TOO_MANY_REQUESTS, HttpURLConnection.HTTP_UNAVAILABLE -> {
                    val retryAfterMs = parseRetryAfterMs(connection.getHeaderField("Retry-After"))
                        ?: computeBackoffMs(consecutiveRateLimits.incrementAndGet())
                    cooldownUntilEpochMs.set(System.currentTimeMillis() + retryAfterMs)
                    Log.w(TAG, "RSS HTTP $code on $source for $channelId; cooldown ${retryAfterMs / 1000}s")
                    InternalHttpResult.RateLimited(retryAfterMs)
                }
                HttpURLConnection.HTTP_NOT_FOUND -> InternalHttpResult.NotFound
                else -> InternalHttpResult.TransientError("HTTP $code from $source RSS")
            }
        } catch (e: Exception) {
            Log.d(TAG, "RSS fetch failed for $channelId ($source): ${e.message}")
            InternalHttpResult.TransientError(e.message ?: "RSS network error")
        } finally {
            connection?.disconnect()
        }
    }

    private fun readBodyBounded(connection: HttpURLConnection): String {
        val output = ByteArrayOutputStream()
        connection.inputStream.use { input ->
            val buffer = ByteArray(8 * 1024)
            var total = 0
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                total += read
                if (total > MAX_FEED_BYTES) {
                    throw IllegalStateException("RSS feed exceeded $MAX_FEED_BYTES bytes")
                }
                output.write(buffer, 0, read)
            }
        }
        return output.toString(Charsets.UTF_8.name())
    }

    private fun parseRetryAfterMs(header: String?): Long? {
        val seconds = header?.trim()?.toLongOrNull() ?: return null
        return (seconds.coerceIn(10L, 600L)) * 1000L
    }

    private fun computeBackoffMs(attempt: Int): Long {
        val shift = (attempt - 1).coerceIn(0, 3)
        val baseMs = (30_000L * (1 shl shift)).coerceAtMost(300_000L)
        return baseMs + Random.nextLong(1_000L, 4_000L)
    }

    companion object {
        private const val TAG = "Reson:RSS"
        private const val CONNECT_TIMEOUT_MS = 6_000
        private const val READ_TIMEOUT_MS = 8_000
        private const val MAX_FEED_BYTES = 512 * 1024
        private const val HTTP_TOO_MANY_REQUESTS = 429
        private const val USER_AGENT =
            "Mozilla/5.0 (Linux; Android 16; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

        const val SOURCE_UULF = "UULF"
        const val SOURCE_UC = "UC"
        const val SOURCE_YTDLP = "YTDLP"

        fun buildLongFormFeedUrl(channelId: String): String {
            val playlistSuffix = channelId.removePrefix("UC")
            return "https://www.youtube.com/feeds/videos.xml?playlist_id=UULF$playlistSuffix"
        }

        fun buildChannelFeedUrl(channelId: String): String {
            return "https://www.youtube.com/feeds/videos.xml?channel_id=$channelId"
        }

        fun computeAdaptiveSyncTtlMs(
            latestReleaseTimestampSec: Long,
            nowMs: Long,
            rssFailCount: Int = 0,
        ): Long {
            val baseTtlMs = if (latestReleaseTimestampSec <= 0L) {
                12 * 60 * 60 * 1000L
            } else {
                val ageMs = (nowMs - latestReleaseTimestampSec * 1000L).coerceAtLeast(0L)
                when {
                    ageMs <= 3L * 24 * 60 * 60 * 1000L -> 15 * 60 * 1000L
                    ageMs <= 14L * 24 * 60 * 60 * 1000L -> 60 * 60 * 1000L
                    ageMs <= 60L * 24 * 60 * 60 * 1000L -> 4 * 60 * 60 * 1000L
                    else -> 12 * 60 * 60 * 1000L
                }
            }
            return if (rssFailCount >= 2) {
                baseTtlMs.coerceAtLeast(2 * 60 * 60 * 1000L)
            } else {
                baseTtlMs
            }
        }

        internal fun parseAtomFeed(
            xml: String,
            fallbackChannelId: String = "",
            fallbackChannelTitle: String = "",
        ): List<Video> {
            if (xml.isBlank()) return emptyList()

            val factory = DocumentBuilderFactory.newInstance().apply {
                isNamespaceAware = true
                try {
                    setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
                } catch (_: Exception) {
                }
                try {
                    setFeature("http://xml.org/sax/features/external-general-entities", false)
                    setFeature("http://xml.org/sax/features/external-parameter-entities", false)
                } catch (_: Exception) {
                }
                isExpandEntityReferences = false
            }

            val document = factory.newDocumentBuilder().parse(InputSource(StringReader(xml)))
            val entries = document.getElementsByTagNameNS("*", "entry")
            val results = mutableListOf<Video>()

            for (i in 0 until entries.length) {
                val entry = entries.item(i) as? Element ?: continue
                val video = parseEntry(entry, fallbackChannelId, fallbackChannelTitle) ?: continue
                results.add(video)
            }
            return results
        }

        private fun parseEntry(
            entry: Element,
            fallbackChannelId: String,
            fallbackChannelTitle: String,
        ): Video? {
            val rawId = childTextByLocalName(entry, "videoId")
                .ifBlank { childTextByLocalName(entry, "id").substringAfter("yt:video:", "") }
                .trim()
            if (rawId.isBlank()) return null

            val title = childTextByLocalName(entry, "title").trim()
            if (YtDlpManager.isLockedVideoTitle(title) || YtDlpManager.isShortVideoTitle(title)) {
                return null
            }

            val alternateUrl = findAlternateLink(entry).ifBlank {
                "https://www.youtube.com/watch?v=$rawId"
            }
            if (alternateUrl.contains("/shorts/")) {
                return null
            }

            val authorName = findAuthorName(entry).ifBlank { fallbackChannelTitle }
            val entryChannelId = childTextByLocalName(entry, "channelId").ifBlank { fallbackChannelId }
            val publishedRaw = childTextByLocalName(entry, "published").trim()
            val releaseTimestampSec = parseIsoTimestampSec(publishedRaw)
            val thumbnailUrl = findThumbnailUrl(entry).ifBlank {
                "https://i.ytimg.com/vi/$rawId/hqdefault.jpg"
            }

            return Video(
                id = rawId,
                title = title,
                channelTitle = authorName,
                durationText = "",
                durationSeconds = 0,
                releaseDateText = YtDlpManager.formatRelativeDate(releaseTimestampSec),
                releaseTimestamp = releaseTimestampSec,
                thumbnailUrl = thumbnailUrl,
                webpageUrl = alternateUrl,
                channelId = entryChannelId,
            )
        }

        private fun childTextByLocalName(parent: Element, localName: String): String {
            val children = parent.childNodes
            for (i in 0 until children.length) {
                val node = children.item(i)
                if (node.nodeType == Node.ELEMENT_NODE && matchesLocalName(node, localName)) {
                    return node.textContent.orEmpty()
                }
            }
            return ""
        }

        private fun findAlternateLink(entry: Element): String {
            val children = entry.childNodes
            for (i in 0 until children.length) {
                val node = children.item(i)
                if (node.nodeType == Node.ELEMENT_NODE && matchesLocalName(node, "link")) {
                    val el = node as Element
                    val rel = el.getAttribute("rel")
                    val href = el.getAttribute("href").trim()
                    if (href.isNotBlank() && (rel.isBlank() || rel == "alternate")) {
                        return href
                    }
                }
            }
            return ""
        }

        private fun findAuthorName(entry: Element): String {
            val children = entry.childNodes
            for (i in 0 until children.length) {
                val node = children.item(i)
                if (node.nodeType == Node.ELEMENT_NODE && matchesLocalName(node, "author")) {
                    return childTextByLocalName(node as Element, "name").trim()
                }
            }
            return ""
        }

        private fun findThumbnailUrl(entry: Element): String {
            val children = entry.childNodes
            for (i in 0 until children.length) {
                val node = children.item(i)
                if (node.nodeType == Node.ELEMENT_NODE && matchesLocalName(node, "group")) {
                    val groupChildren = node.childNodes
                    for (j in 0 until groupChildren.length) {
                        val groupNode = groupChildren.item(j)
                        if (groupNode.nodeType == Node.ELEMENT_NODE && matchesLocalName(groupNode, "thumbnail")) {
                            val url = (groupNode as Element).getAttribute("url").trim()
                            if (url.isNotBlank()) return url
                        }
                    }
                }
            }
            return ""
        }

        private fun matchesLocalName(node: Node, expected: String): Boolean {
            return node.localName == expected || node.nodeName == expected || node.nodeName.endsWith(":$expected")
        }

        private fun parseIsoTimestampSec(raw: String): Long {
            if (raw.isBlank()) return 0L
            return try {
                OffsetDateTime.parse(raw).toEpochSecond()
            } catch (_: Exception) {
                0L
            }
        }
    }
}
