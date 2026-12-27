package com.ollie.tvstream

import android.util.Log
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.BufferedOutputStream
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Locale
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Localhost (127.0.0.1) multi-connection HTTP Range streaming proxy.
 *
 * Pulls 2 MB chunks across 4 parallel HTTP Range connections from seekable CDNs
 * (Cloudflare R2, workers.dev, etc.) and feeds them sequentially to ExoPlayer
 * with a small bounded sliding window (~8–12 MB RAM) so even 19–21 GB 4K MKV
 * files beat single-connection throttling without pre-downloading.
 */
class ParallelStreamProxy(
    private val client: OkHttpClient,
    private val parallelism: Int = DEFAULT_PARALLELISM,
    private val chunkSizeBytes: Int = DEFAULT_CHUNK_SIZE
) {

    data class StreamEntry(
        val id: String,
        val url: String,
        val referer: String,
        val userAgent: String,
        val totalBytes: Long,
        val mimeType: String
    )

    private var serverSocket: ServerSocket? = null
    private var acceptExecutor: ExecutorService? = null
    private var clientExecutor: ExecutorService? = null
    private var chunkExecutor: ExecutorService? = null
    private val running = AtomicBoolean(false)
    private val idGen = AtomicInteger(1)
    private val entries = ConcurrentHashMap<String, StreamEntry>()
    private val upstreamBytes = AtomicLong(0L)
    val activeChunkCount = AtomicInteger(0)

    var port: Int = 0
        private set

    fun start() {
        if (!running.compareAndSet(false, true)) return
        try {
            val ss = ServerSocket(0, 12, InetAddress.getByName("127.0.0.1"))
            ss.reuseAddress = true
            serverSocket = ss
            port = ss.localPort
            acceptExecutor = Executors.newSingleThreadExecutor { r ->
                Thread(r, "tattu-proxy-accept").apply { isDaemon = true }
            }
            clientExecutor = Executors.newCachedThreadPool { r ->
                Thread(r, "tattu-proxy-client").apply { isDaemon = true }
            }
            chunkExecutor = Executors.newFixedThreadPool((parallelism * 2).coerceAtLeast(4)) { r ->
                Thread(r, "tattu-proxy-chunk").apply { isDaemon = true }
            }
            acceptExecutor?.execute { acceptLoop(ss) }
            Log.d(TAG, "ParallelStreamProxy listening on 127.0.0.1:$port (${parallelism}x)")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start ParallelStreamProxy: ${e.message}")
            running.set(false)
        }
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        entries.clear()
        runCatching { serverSocket?.close() }
        serverSocket = null
        acceptExecutor?.shutdownNow()
        clientExecutor?.shutdownNow()
        chunkExecutor?.shutdownNow()
        acceptExecutor = null
        clientExecutor = null
        chunkExecutor = null
        activeChunkCount.set(0)
        Log.d(TAG, "ParallelStreamProxy stopped")
    }

    fun register(
        url: String,
        referer: String,
        userAgent: String,
        totalBytes: Long,
        mimeType: String?
    ): String? {
        if (!running.get() || port <= 0 || totalBytes <= chunkSizeBytes) return null
        val id = idGen.getAndIncrement().toString()
        val safeMime = mimeType?.takeIf { it.isNotBlank() } ?: "video/x-matroska"
        entries[id] = StreamEntry(id, url, referer, userAgent, totalBytes, safeMime)
        return "http://127.0.0.1:$port/s/$id"
    }

    fun drainUpstreamBytes(): Long = upstreamBytes.getAndSet(0L)

    private fun acceptLoop(ss: ServerSocket) {
        while (running.get() && !ss.isClosed) {
            try {
                val sock = ss.accept()
                sock.tcpNoDelay = true
                sock.sendBufferSize = 512 * 1024
                clientExecutor?.execute { handleClient(sock) }
            } catch (_: IOException) {
                break
            }
        }
    }

    private fun handleClient(socket: Socket) {
        val activeCalls = ConcurrentHashMap.newKeySet<Call>()
        val canceled = AtomicBoolean(false)
        try {
            socket.use { sock ->
                val reader = BufferedReader(InputStreamReader(sock.getInputStream(), Charsets.UTF_8))
                val requestLine = reader.readLine() ?: return
                val parts = requestLine.split(' ')
                if (parts.size < 2) return
                val method = parts[0].uppercase(Locale.US)
                val path = parts[1].substringBefore('?')

                var rangeHeader: String? = null
                while (true) {
                    val line = reader.readLine() ?: break
                    if (line.isEmpty()) break
                    if (line.startsWith("Range:", ignoreCase = true)) {
                        rangeHeader = line.substringAfter(':').trim()
                    }
                }

                val id = path.removePrefix("/s/").trim()
                val entry = entries[id]
                val out = BufferedOutputStream(sock.getOutputStream(), 256 * 1024)
                if (entry == null) {
                    out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                    out.flush()
                    return
                }

                val total = entry.totalBytes
                val (start, end, isPartial) = parseRange(rangeHeader, total)
                val contentLength = (end - start + 1L).coerceAtLeast(0L)

                val statusLine = if (isPartial) "HTTP/1.1 206 Partial Content" else "HTTP/1.1 200 OK"
                val headers = buildString {
                    append("$statusLine\r\n")
                    append("Content-Type: ${entry.mimeType}\r\n")
                    append("Accept-Ranges: bytes\r\n")
                    append("Content-Length: $contentLength\r\n")
                    if (isPartial) {
                        append("Content-Range: bytes $start-$end/$total\r\n")
                    }
                    append("Connection: close\r\n\r\n")
                }
                out.write(headers.toByteArray(Charsets.UTF_8))
                out.flush()

                if (method == "HEAD" || contentLength <= 0L) return

                // Small header/tail index reads (MKV Cues, MP4 moov) go straight through 1 fast request.
                if (contentLength <= SMALL_DIRECT_THRESHOLD) {
                    streamSingleRange(entry, start, end, out, activeCalls, canceled)
                    out.flush()
                    return
                }

                // Parallel sliding-window chunk streamer (4 concurrent HTTP Range connections).
                val executor = chunkExecutor ?: run {
                    streamSingleRange(entry, start, end, out, activeCalls, canceled)
                    out.flush()
                    return
                }

                val window = ArrayBlockingQueue<Future<ByteArray?>>(parallelism + 1)
                var nextStart = start
                val lastByte = end

                fun submitNext(): Boolean {
                    if (nextStart > lastByte || canceled.get() || !running.get()) return false
                    val cStart = nextStart
                    val cEnd = minOf(cStart + chunkSizeBytes - 1L, lastByte)
                    nextStart = cEnd + 1L
                    val future = executor.submit<ByteArray?> {
                        if (canceled.get() || !running.get()) return@submit null
                        activeChunkCount.incrementAndGet()
                        try {
                            fetchChunkWithRetry(entry, cStart, cEnd, activeCalls, canceled)
                        } finally {
                            activeChunkCount.decrementAndGet()
                        }
                    }
                    window.put(future)
                    return true
                }

                // Prime the parallel pipeline immediately.
                repeat(parallelism) {
                    if (!submitNext()) return@repeat
                }

                try {
                    while (window.isNotEmpty() && !canceled.get() && running.get()) {
                        val future = window.poll() ?: break
                        // Refill pipeline as soon as a slot opens so all 4 connections stay saturated.
                        submitNext()
                        val data = future.get(35, TimeUnit.SECONDS)
                        if (data == null || data.isEmpty()) {
                            canceled.set(true)
                            break
                        }
                        out.write(data)
                        out.flush()
                    }
                } finally {
                    canceled.set(true)
                    while (window.isNotEmpty()) {
                        window.poll()?.cancel(true)
                    }
                }
            }
        } catch (_: Exception) {
            // Normal when ExoPlayer seeks or closes the stream.
        } finally {
            canceled.set(true)
            activeCalls.forEach { runCatching { it.cancel() } }
            activeCalls.clear()
        }
    }

    private fun streamSingleRange(
        entry: StreamEntry,
        start: Long,
        end: Long,
        out: BufferedOutputStream,
        activeCalls: MutableSet<Call>,
        canceled: AtomicBoolean
    ) {
        val req = Request.Builder()
            .url(entry.url)
            .header("User-Agent", entry.userAgent)
            .apply { if (entry.referer.isNotBlank()) header("Referer", entry.referer) }
            .header("Accept-Encoding", "identity")
            .header("Range", "bytes=$start-$end")
            .build()
        val call = client.newCall(req)
        activeCalls.add(call)
        try {
            call.execute().use { resp ->
                if (resp.code != 206 && resp.code != 200) {
                    throw IOException("Upstream HTTP ${resp.code}")
                }
                val buf = ByteArray(64 * 1024)
                val input = resp.body?.byteStream() ?: return
                while (!canceled.get() && running.get()) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    upstreamBytes.addAndGet(n.toLong())
                    out.write(buf, 0, n)
                }
            }
        } finally {
            activeCalls.remove(call)
        }
    }

    private fun fetchChunkWithRetry(
        entry: StreamEntry,
        start: Long,
        end: Long,
        activeCalls: MutableSet<Call>,
        canceled: AtomicBoolean
    ): ByteArray? {
        val expectedLen = (end - start + 1L).toInt()
        for (attempt in 0..2) {
            if (canceled.get() || !running.get()) return null
            val req = Request.Builder()
                .url(entry.url)
                .header("User-Agent", entry.userAgent)
                .apply { if (entry.referer.isNotBlank()) header("Referer", entry.referer) }
                .header("Accept-Encoding", "identity")
                .header("Range", "bytes=$start-$end")
                .build()
            val call = client.newCall(req)
            activeCalls.add(call)
            try {
                call.execute().use { resp ->
                    if (resp.code != 206 && resp.code != 200) {
                        Log.w(TAG, "chunk HTTP ${resp.code} bytes=$start-$end attempt=$attempt")
                        if (attempt == 2) return null
                        if (resp.code == 429 || resp.code == 503) {
                            val retryAfterSec = resp.header("Retry-After")?.toLongOrNull()?.coerceIn(1L, 3L)
                            val sleepMs = if (retryAfterSec != null) retryAfterSec * 1000L else (800L * (attempt + 1))
                            Thread.sleep(sleepMs)
                        }
                        return@use
                    }
                    val bos = ByteArrayOutputStream(expectedLen.coerceAtLeast(1024))
                    val buf = ByteArray(64 * 1024)
                    val input = resp.body?.byteStream() ?: return null
                    while (!canceled.get() && running.get()) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        upstreamBytes.addAndGet(n.toLong())
                        bos.write(buf, 0, n)
                    }
                    if (canceled.get()) return null
                    val result = bos.toByteArray()
                    // Verify chunk length (ignore short read if server closed early unless final EOF).
                    if (result.size >= expectedLen || resp.code == 200) {
                        return if (result.size > expectedLen && resp.code == 200) {
                            result.copyOfRange(0, expectedLen)
                        } else {
                            result
                        }
                    }
                    Log.w(TAG, "short chunk ${result.size}/$expectedLen attempt=$attempt")
                }
            } catch (e: Exception) {
                if (canceled.get() || !running.get()) return null
                Log.d(TAG, "chunk retry $attempt bytes=$start-$end: ${e.message}")
                if (attempt == 2) return null
            } finally {
                activeCalls.remove(call)
            }
        }
        return null
    }

    private fun parseRange(header: String?, totalBytes: Long): Triple<Long, Long, Boolean> {
        if (header.isNullOrBlank() || !header.startsWith("bytes=", ignoreCase = true)) {
            return Triple(0L, (totalBytes - 1L).coerceAtLeast(0L), false)
        }
        val spec = header.substringAfter('=').substringBefore(',').trim()
        val dash = spec.indexOf('-')
        if (dash < 0) return Triple(0L, (totalBytes - 1L).coerceAtLeast(0L), false)
        val startStr = spec.substring(0, dash).trim()
        val endStr = spec.substring(dash + 1).trim()
        return if (startStr.isEmpty()) {
            val suffix = endStr.toLongOrNull()?.coerceAtLeast(1L) ?: 0L
            val s = (totalBytes - suffix).coerceAtLeast(0L)
            Triple(s, (totalBytes - 1L).coerceAtLeast(0L), true)
        } else {
            val s = startStr.toLongOrNull()?.coerceIn(0L, (totalBytes - 1L).coerceAtLeast(0L)) ?: 0L
            val e = endStr.toLongOrNull()?.coerceIn(s, (totalBytes - 1L).coerceAtLeast(0L))
                ?: (totalBytes - 1L).coerceAtLeast(0L)
            Triple(s, e, true)
        }
    }

    companion object {
        private const val TAG = "TVStreamer"
        const val DEFAULT_PARALLELISM = 2
        const val DEFAULT_CHUNK_SIZE = 4 * 1024 * 1024 // 4 MB chunks x 2 conns avoids R2 HTTP 429
        private const val SMALL_DIRECT_THRESHOLD = 2 * 1024 * 1024L
    }
}
