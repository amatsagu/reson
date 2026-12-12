package com.amatsagu.reson.data

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

class DownloadCancelToken {
    private val cancelled = AtomicBoolean(false)
    private val activeConnections = Collections.synchronizedSet(mutableSetOf<HttpURLConnection>())

    val isCancelled: Boolean
        get() = cancelled.get()

    fun register(connection: HttpURLConnection) {
        activeConnections.add(connection)
        if (cancelled.get()) {
            disconnectAsync(listOf(connection))
        }
    }

    fun unregister(connection: HttpURLConnection) {
        activeConnections.remove(connection)
    }

    fun cancel() {
        if (cancelled.compareAndSet(false, true)) {
            val snapshot = synchronized(activeConnections) { activeConnections.toList() }
            if (snapshot.isNotEmpty()) {
                disconnectAsync(snapshot)
            }
        }
    }

    private fun disconnectAsync(connections: List<HttpURLConnection>) {
        Thread {
            for (conn in connections) {
                runCatching { conn.disconnect() }
            }
        }.apply {
            isDaemon = true
            name = "reson-dl-cancel"
            start()
        }
    }
}

class HttpStatusException(val code: Int, message: String) : IOException(message)

object DirectStreamDownloader {
    const val DEFAULT_CHUNK_SIZE_BYTES = 2L * 1024L * 1024L
    const val DEFAULT_PARALLEL_CHUNKS = 3
    private const val CONNECT_TIMEOUT_MS = 15_000
    private const val READ_TIMEOUT_MS = 30_000
    private const val MAX_REDIRECTS = 5
    private const val MAX_CHUNK_RETRIES = 2
    private const val BUFFER_SIZE = 64 * 1024
    private const val PROGRESS_INTERVAL_MS = 100L
    private const val USER_AGENT =
        "Mozilla/5.0 (Linux; Android 14; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"

    private val CONTENT_RANGE_TOTAL_REGEX = Regex("""bytes\s+\d+-\d+/(\d+)""", RegexOption.IGNORE_CASE)

    fun parseContentRangeTotal(contentRange: String?): Long? {
        if (contentRange.isNullOrBlank()) return null
        return CONTENT_RANGE_TOTAL_REGEX.find(contentRange)?.groupValues?.getOrNull(1)?.toLongOrNull()
            ?.takeIf { it > 0L }
    }

    fun detectAudioExtension(contentType: String?, url: String): String {
        val ct = contentType?.lowercase().orEmpty()
        val u = url.lowercase()
        return when {
            ct.contains("webm") || u.contains("mime=audio%2fwebm") || u.contains("mime=audio/webm") -> "webm"
            ct.contains("mp4") || ct.contains("m4a") || u.contains("mime=audio%2fmp4") || u.contains("mime=audio/mp4") -> "m4a"
            ct.contains("opus") -> "opus"
            ct.contains("ogg") -> "ogg"
            ct.contains("mp3") || ct.contains("mpeg") -> "mp3"
            else -> "webm"
        }
    }

    suspend fun download(
        streamUrl: String,
        destFile: File,
        cancelToken: DownloadCancelToken = DownloadCancelToken(),
        chunkSizeBytes: Long = DEFAULT_CHUNK_SIZE_BYTES,
        parallelChunks: Int = DEFAULT_PARALLEL_CHUNKS,
        onProgress: (Float) -> Unit = {},
    ): String = withContext(Dispatchers.IO) {
        val urlHasPinnedRange = streamUrl.contains("range=", ignoreCase = true)
        val probeRange = if (!urlHasPinnedRange && chunkSizeBytes > 0L) {
            0L to (chunkSizeBytes - 1L)
        } else {
            null
        }

        val (probeConn, finalUrl) = openWithRedirects(streamUrl, probeRange, cancelToken)
        val bytesWritten = AtomicLong(0L)
        val lastProgressMs = AtomicLong(0L)

        try {
            val code = probeConn.responseCode
            if (code == HttpURLConnection.HTTP_PARTIAL) {
                val totalBytes = parseContentRangeTotal(probeConn.getHeaderField("Content-Range"))
                val detectedExt = detectAudioExtension(probeConn.contentType, finalUrl)
                if (totalBytes != null && totalBytes > 0L) {
                    val firstChunkWritten = writeFirstChunk(
                        connection = probeConn,
                        destFile = destFile,
                        totalBytes = totalBytes,
                        bytesWritten = bytesWritten,
                        lastProgressMs = lastProgressMs,
                        cancelToken = cancelToken,
                        onProgress = onProgress,
                    )
                    if (firstChunkWritten < totalBytes) {
                        downloadRemainingRanges(
                            url = finalUrl,
                            destFile = destFile,
                            startOffset = firstChunkWritten,
                            totalBytes = totalBytes,
                            chunkSizeBytes = chunkSizeBytes,
                            parallelChunks = parallelChunks,
                            bytesWritten = bytesWritten,
                            lastProgressMs = lastProgressMs,
                            cancelToken = cancelToken,
                            onProgress = onProgress,
                        )
                    }
                    if (destFile.length() != totalBytes) {
                        throw IOException("Incomplete download: expected $totalBytes bytes, got ${destFile.length()}")
                    }
                    return@withContext detectedExt
                }
            }

            if (code in 200..299) {
                val detectedExt = detectAudioExtension(probeConn.contentType, finalUrl)
                val totalBytes = probeConn.contentLengthLong
                streamSequential(
                    connection = probeConn,
                    destFile = destFile,
                    totalBytes = totalBytes,
                    bytesWritten = bytesWritten,
                    lastProgressMs = lastProgressMs,
                    cancelToken = cancelToken,
                    onProgress = onProgress,
                )
                if (destFile.length() <= 0L) {
                    throw IOException("Stream returned empty payload")
                }
                return@withContext detectedExt
            }

            runCatching { probeConn.errorStream?.close() }
            throw HttpStatusException(code, "HTTP $code from stream server")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            if (cancelToken.isCancelled) {
                throw CancellationException("Download cancelled", e)
            }
            throw e
        } finally {
            cancelToken.unregister(probeConn)
            runCatching { probeConn.disconnect() }
        }
    }

    private suspend fun writeFirstChunk(
        connection: HttpURLConnection,
        destFile: File,
        totalBytes: Long,
        bytesWritten: AtomicLong,
        lastProgressMs: AtomicLong,
        cancelToken: DownloadCancelToken,
        onProgress: (Float) -> Unit,
    ): Long {
        var written = 0L
        RandomAccessFile(destFile, "rw").use { raf ->
            raf.setLength(totalBytes)
            raf.seek(0L)
            connection.inputStream.use { input ->
                val buffer = ByteArray(BUFFER_SIZE)
                while (true) {
                    checkCancelled(cancelToken)
                    val read = input.read(buffer)
                    if (read == -1) break
                    raf.write(buffer, 0, read)
                    written += read
                    val totalNow = bytesWritten.addAndGet(read.toLong())
                    emitProgress(totalNow, totalBytes, lastProgressMs, onProgress)
                }
            }
        }
        return written
    }

    private suspend fun downloadRemainingRanges(
        url: String,
        destFile: File,
        startOffset: Long,
        totalBytes: Long,
        chunkSizeBytes: Long,
        parallelChunks: Int,
        bytesWritten: AtomicLong,
        lastProgressMs: AtomicLong,
        cancelToken: DownloadCancelToken,
        onProgress: (Float) -> Unit,
    ) = coroutineScope {
        val ranges = buildList {
            var pos = startOffset
            while (pos < totalBytes) {
                val end = minOf(pos + chunkSizeBytes - 1L, totalBytes - 1L)
                add(pos to end)
                pos = end + 1L
            }
        }
        if (ranges.isEmpty()) return@coroutineScope

        val workerCount = parallelChunks.coerceIn(1, ranges.size)
        val channel = Channel<Pair<Long, Long>>(capacity = ranges.size)
        for (range in ranges) {
            channel.trySend(range)
        }
        channel.close()

        val workers = List(workerCount) {
            async(Dispatchers.IO) {
                for ((start, endInclusive) in channel) {
                    downloadChunkWithRetry(
                        url = url,
                        destFile = destFile,
                        start = start,
                        endInclusive = endInclusive,
                        totalBytes = totalBytes,
                        bytesWritten = bytesWritten,
                        lastProgressMs = lastProgressMs,
                        cancelToken = cancelToken,
                        onProgress = onProgress,
                    )
                }
            }
        }
        workers.awaitAll()
    }

    private suspend fun downloadChunkWithRetry(
        url: String,
        destFile: File,
        start: Long,
        endInclusive: Long,
        totalBytes: Long,
        bytesWritten: AtomicLong,
        lastProgressMs: AtomicLong,
        cancelToken: DownloadCancelToken,
        onProgress: (Float) -> Unit,
    ) {
        var pos = start
        var attempt = 0
        while (pos <= endInclusive) {
            checkCancelled(cancelToken)
            val attemptStart = pos
            var attemptBytes = 0L
            try {
                val (conn, _) = openWithRedirects(url, pos to endInclusive, cancelToken)
                try {
                    val code = conn.responseCode
                    if (code != HttpURLConnection.HTTP_PARTIAL && code != HttpURLConnection.HTTP_OK) {
                        runCatching { conn.errorStream?.close() }
                        throw HttpStatusException(code, "HTTP $code for range $pos-$endInclusive")
                    }
                    if (code == HttpURLConnection.HTTP_OK && pos > 0L) {
                        throw IOException("Server ignored Range header for chunk $pos-$endInclusive")
                    }
                    RandomAccessFile(destFile, "rw").use { raf ->
                        raf.seek(pos)
                        conn.inputStream.use { input ->
                            val buffer = ByteArray(BUFFER_SIZE)
                            val expectedRemaining = (endInclusive - pos) + 1L
                            while (attemptBytes < expectedRemaining) {
                                checkCancelled(cancelToken)
                                val toRead = minOf(buffer.size.toLong(), expectedRemaining - attemptBytes).toInt()
                                val read = input.read(buffer, 0, toRead)
                                if (read == -1) break
                                raf.write(buffer, 0, read)
                                attemptBytes += read
                                val totalNow = bytesWritten.addAndGet(read.toLong())
                                emitProgress(totalNow, totalBytes, lastProgressMs, onProgress)
                            }
                        }
                    }
                    pos += attemptBytes
                    if (attemptBytes == 0L && pos <= endInclusive) {
                        throw IOException("Unexpected EOF at byte $pos of $endInclusive")
                    }
                } finally {
                    cancelToken.unregister(conn)
                    runCatching { conn.disconnect() }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: HttpStatusException) {
                if (e.code in listOf(403, 404, 410) || cancelToken.isCancelled) throw e
                // Roll back bytes counted during a failed attempt so progress stays accurate.
                if (attemptBytes > 0L) bytesWritten.addAndGet(-attemptBytes)
                pos = attemptStart
                if (attempt >= MAX_CHUNK_RETRIES) throw e
                attempt++
                delay(300L * attempt)
            } catch (e: Throwable) {
                if (cancelToken.isCancelled) {
                    throw CancellationException("Download cancelled", e)
                }
                if (attemptBytes > 0L) bytesWritten.addAndGet(-attemptBytes)
                pos = attemptStart
                if (attempt >= MAX_CHUNK_RETRIES) throw e
                attempt++
                delay(300L * attempt)
            }
        }
    }

    private suspend fun streamSequential(
        connection: HttpURLConnection,
        destFile: File,
        totalBytes: Long,
        bytesWritten: AtomicLong,
        lastProgressMs: AtomicLong,
        cancelToken: DownloadCancelToken,
        onProgress: (Float) -> Unit,
    ) {
        connection.inputStream.use { input ->
            destFile.outputStream().use { output ->
                val buffer = ByteArray(BUFFER_SIZE)
                while (true) {
                    checkCancelled(cancelToken)
                    val read = input.read(buffer)
                    if (read == -1) break
                    output.write(buffer, 0, read)
                    val totalNow = bytesWritten.addAndGet(read.toLong())
                    emitProgress(totalNow, totalBytes, lastProgressMs, onProgress)
                }
                output.flush()
            }
        }
    }

    private suspend fun openWithRedirects(
        initialUrl: String,
        range: Pair<Long, Long>?,
        cancelToken: DownloadCancelToken,
    ): Pair<HttpURLConnection, String> {
        var currentUrl = initialUrl
        var redirects = 0
        while (redirects <= MAX_REDIRECTS) {
            checkCancelled(cancelToken)
            val conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                setRequestProperty("User-Agent", USER_AGENT)
                setRequestProperty("Accept-Encoding", "identity")
                if (range != null) {
                    setRequestProperty("Range", "bytes=${range.first}-${range.second}")
                }
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
            }
            cancelToken.register(conn)

            val code = try {
                conn.responseCode
            } catch (e: Throwable) {
                cancelToken.unregister(conn)
                runCatching { conn.disconnect() }
                if (cancelToken.isCancelled) {
                    throw CancellationException("Download cancelled", e)
                }
                throw e
            }

            if (code == HttpURLConnection.HTTP_MOVED_PERM ||
                code == HttpURLConnection.HTTP_MOVED_TEMP ||
                code == HttpURLConnection.HTTP_SEE_OTHER ||
                code == 307 || code == 308
            ) {
                val loc = conn.getHeaderField("Location")
                cancelToken.unregister(conn)
                runCatching { conn.disconnect() }
                if (!loc.isNullOrBlank() && redirects < MAX_REDIRECTS) {
                    currentUrl = URL(URL(currentUrl), loc).toString()
                    redirects++
                    continue
                }
                throw HttpStatusException(code, "Redirect loop or missing Location header")
            }

            return conn to currentUrl
        }
        throw IOException("Too many redirects")
    }

    private suspend fun checkCancelled(cancelToken: DownloadCancelToken) {
        if (cancelToken.isCancelled) {
            throw CancellationException("Download cancelled")
        }
        currentCoroutineContext().ensureActive()
    }

    private fun emitProgress(
        bytesSoFar: Long,
        totalBytes: Long,
        lastProgressMs: AtomicLong,
        onProgress: (Float) -> Unit,
    ) {
        if (totalBytes <= 0L) return
        val now = System.currentTimeMillis()
        val prev = lastProgressMs.get()
        if ((now - prev) >= PROGRESS_INTERVAL_MS && lastProgressMs.compareAndSet(prev, now)) {
            onProgress((bytesSoFar.toFloat() / totalBytes.toFloat()).coerceIn(0f, 0.99f))
        }
    }
}
