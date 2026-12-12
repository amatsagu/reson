package com.amatsagu.reson

import com.amatsagu.reson.data.DirectStreamDownloader
import com.amatsagu.reson.data.DownloadCancelToken
import com.amatsagu.reson.data.HttpStatusException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class DirectStreamDownloaderTest {

    private class MiniHttpServer(
        private val handler: (rangeHeader: String?) -> HttpReply,
    ) : AutoCloseable {
        private val running = AtomicBoolean(true)
        private val serverSocket = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        private val executor = Executors.newCachedThreadPool()

        val port: Int get() = serverSocket.localPort

        init {
            executor.execute {
                while (running.get()) {
                    val socket = try {
                        serverSocket.accept()
                    } catch (_: Throwable) {
                        break
                    }
                    executor.execute { handle(socket) }
                }
            }
        }

        private fun handle(socket: Socket) {
            socket.use { s ->
                val reader = BufferedReader(InputStreamReader(s.getInputStream()))
                val requestLine = reader.readLine() ?: return
                var rangeHeader: String? = null
                while (true) {
                    val line = reader.readLine() ?: break
                    if (line.isEmpty()) break
                    if (line.startsWith("Range:", ignoreCase = true)) {
                        rangeHeader = line.substringAfter(":").trim()
                    }
                }
                if (requestLine.isEmpty()) return
                val reply = handler(rangeHeader)
                val out = s.getOutputStream()
                val header = buildString {
                    append("HTTP/1.1 ${reply.status} ${reply.reason}\r\n")
                    append("Content-Length: ${reply.body.size}\r\n")
                    append("Connection: close\r\n")
                    reply.headers.forEach { (k, v) -> append("$k: $v\r\n") }
                    append("\r\n")
                }
                out.write(header.toByteArray(Charsets.ISO_8859_1))
                if (reply.body.isNotEmpty()) out.write(reply.body)
                out.flush()
            }
        }

        override fun close() {
            running.set(false)
            runCatching { serverSocket.close() }
            executor.shutdownNow()
        }
    }

    private data class HttpReply(
        val status: Int,
        val reason: String,
        val headers: Map<String, String> = emptyMap(),
        val body: ByteArray = ByteArray(0),
    )

    @Test
    fun parseContentRangeTotal_validAndInvalid() {
        assertEquals(123456L, DirectStreamDownloader.parseContentRangeTotal("bytes 0-1023/123456"))
        assertEquals(99L, DirectStreamDownloader.parseContentRangeTotal("BYTES 10-98/99"))
        assertEquals(null, DirectStreamDownloader.parseContentRangeTotal("bytes 0-99/*"))
        assertEquals(null, DirectStreamDownloader.parseContentRangeTotal("bytes 0-99/0"))
        assertEquals(null, DirectStreamDownloader.parseContentRangeTotal(null))
        assertEquals(null, DirectStreamDownloader.parseContentRangeTotal("invalid"))
    }

    @Test
    fun download_parallelRanges_reassemblesByteForByte() = runBlocking {
        val payload = ByteArray(150_000) { i -> (i * 31 + 7).toByte() }
        val rangeRequests = AtomicInteger(0)

        MiniHttpServer { rangeHeader ->
            if (rangeHeader != null && rangeHeader.startsWith("bytes=")) {
                rangeRequests.incrementAndGet()
                val parts = rangeHeader.removePrefix("bytes=").split("-")
                val start = parts[0].toInt()
                val end = parts[1].toInt().coerceAtMost(payload.size - 1)
                val slice = payload.copyOfRange(start, end + 1)
                HttpReply(
                    status = 206,
                    reason = "Partial Content",
                    headers = mapOf(
                        "Content-Type" to "audio/mp4",
                        "Content-Range" to "bytes $start-$end/${payload.size}",
                    ),
                    body = slice,
                )
            } else {
                HttpReply(200, "OK", mapOf("Content-Type" to "audio/mp4"), payload)
            }
        }.use { server ->
            val tempFile = File.createTempFile("reson-range-", ".download")
            try {
                val ext = DirectStreamDownloader.download(
                    streamUrl = "http://127.0.0.1:${server.port}/audio",
                    destFile = tempFile,
                    chunkSizeBytes = 32_768L,
                    parallelChunks = 3,
                )
                assertEquals("m4a", ext)
                assertTrue("Expected multiple Range requests, got ${rangeRequests.get()}", rangeRequests.get() >= 4)
                assertArrayEquals(payload, tempFile.readBytes())
            } finally {
                tempFile.delete()
            }
        }
    }

    @Test
    fun download_serverIgnoresRange_fallsBackToSequential200() = runBlocking {
        val payload = ByteArray(80_000) { i -> (i * 13 + 3).toByte() }

        MiniHttpServer {
            HttpReply(200, "OK", mapOf("Content-Type" to "audio/webm"), payload)
        }.use { server ->
            val tempFile = File.createTempFile("reson-seq-", ".download")
            try {
                val ext = DirectStreamDownloader.download(
                    streamUrl = "http://127.0.0.1:${server.port}/audio",
                    destFile = tempFile,
                    chunkSizeBytes = 16_384L,
                    parallelChunks = 3,
                )
                assertEquals("webm", ext)
                assertArrayEquals(payload, tempFile.readBytes())
            } finally {
                tempFile.delete()
            }
        }
    }

    @Test
    fun download_transientChunkFailure_retriesAndSucceeds() = runBlocking {
        val payload = ByteArray(100_000) { i -> (i % 251).toByte() }
        val failOnce = AtomicInteger(0)

        MiniHttpServer { rangeHeader ->
            val parts = rangeHeader!!.removePrefix("bytes=").split("-")
            val start = parts[0].toInt()
            val end = parts[1].toInt().coerceAtMost(payload.size - 1)
            if (start > 0 && failOnce.incrementAndGet() == 1) {
                HttpReply(503, "Service Unavailable")
            } else {
                val slice = payload.copyOfRange(start, end + 1)
                HttpReply(
                    status = 206,
                    reason = "Partial Content",
                    headers = mapOf(
                        "Content-Type" to "audio/mp4",
                        "Content-Range" to "bytes $start-$end/${payload.size}",
                    ),
                    body = slice,
                )
            }
        }.use { server ->
            val tempFile = File.createTempFile("reson-retry-", ".download")
            try {
                val ext = DirectStreamDownloader.download(
                    streamUrl = "http://127.0.0.1:${server.port}/audio",
                    destFile = tempFile,
                    chunkSizeBytes = 32_768L,
                    parallelChunks = 2,
                )
                assertEquals("m4a", ext)
                assertArrayEquals(payload, tempFile.readBytes())
            } finally {
                tempFile.delete()
            }
        }
    }

    @Test
    fun download_serverCapsRangeChunkSize_stillCompletesAllBytes() = runBlocking {
        val payload = ByteArray(90_000) { i -> (i * 17 + 5).toByte() }

        MiniHttpServer { rangeHeader ->
            val parts = rangeHeader!!.removePrefix("bytes=").split("-")
            val start = parts[0].toInt()
            val requestedEnd = parts[1].toInt().coerceAtMost(payload.size - 1)
            val cappedEnd = minOf(requestedEnd, start + 10_000 - 1)
            val slice = payload.copyOfRange(start, cappedEnd + 1)
            HttpReply(
                status = 206,
                reason = "Partial Content",
                headers = mapOf(
                    "Content-Type" to "audio/mp4",
                    "Content-Range" to "bytes $start-$cappedEnd/${payload.size}",
                ),
                body = slice,
            )
        }.use { server ->
            val tempFile = File.createTempFile("reson-cap-", ".download")
            try {
                val ext = DirectStreamDownloader.download(
                    streamUrl = "http://127.0.0.1:${server.port}/audio",
                    destFile = tempFile,
                    chunkSizeBytes = 32_768L,
                    parallelChunks = 3,
                )
                assertEquals("m4a", ext)
                assertArrayEquals(payload, tempFile.readBytes())
            } finally {
                tempFile.delete()
            }
        }
    }

    @Test
    fun download_http403_throwsHttpStatusException() = runBlocking {
        MiniHttpServer {
            HttpReply(403, "Forbidden")
        }.use { server ->
            val tempFile = File.createTempFile("reson-403-", ".download")
            try {
                DirectStreamDownloader.download(
                    streamUrl = "http://127.0.0.1:${server.port}/forbidden",
                    destFile = tempFile,
                )
                fail("Expected HttpStatusException(403)")
            } catch (e: HttpStatusException) {
                assertEquals(403, e.code)
            } finally {
                tempFile.delete()
            }
        }
    }

    @Test
    fun download_cancelToken_throwsCancellationException() = runBlocking {
        val token = DownloadCancelToken()
        token.cancel()
        val tempFile = File.createTempFile("reson-cancel-", ".download")
        try {
            DirectStreamDownloader.download(
                streamUrl = "http://127.0.0.1:1/never",
                destFile = tempFile,
                cancelToken = token,
            )
            fail("Expected CancellationException")
        } catch (_: CancellationException) {
            // Expected
        } finally {
            tempFile.delete()
        }
    }
}
