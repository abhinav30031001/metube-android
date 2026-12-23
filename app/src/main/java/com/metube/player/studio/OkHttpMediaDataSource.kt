package com.metube.player.studio

import android.media.MediaDataSource
import com.metube.player.data.network.PolicyScope
import com.metube.player.data.network.SecureHttp
import com.metube.player.data.network.readBytesCapped
import com.metube.player.data.network.UrlPolicy
import com.metube.player.data.network.YoutubeRequests
import okhttp3.Call
import okhttp3.OkHttpClient
import java.io.IOException
import java.util.Collections
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.min

/**
 * Cancellation-aware, SecureHttp-backed MediaDataSource with 2 MB chunked Range reads,
 * a bounded 6-block LRU cache (12 MB max), retry with backoff, and 403 URL refresh.
 */
class OkHttpMediaDataSource(
    initialUrl: String,
    private val userAgent: String,
    private val onRefreshUrl: (() -> String?)? = null
) : MediaDataSource() {

    companion object {
        private const val CHUNK_SIZE = 2 * 1024 * 1024 // 2 MB
        private const val MAX_CACHED_BLOCKS = 6
        private val client: OkHttpClient = SecureHttp.newBuilder(PolicyScope.STREAM)
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(25, TimeUnit.SECONDS)
            .build()
    }

    @Volatile
    private var currentUrl: String = initialUrl

    @Volatile
    private var totalLength: Long = -1L

    private val closed = AtomicBoolean(false)
    private val activeCall = AtomicReference<Call?>(null)

    private val blockCache: MutableMap<Long, ByteArray> = Collections.synchronizedMap(
        object : LinkedHashMap<Long, ByteArray>(MAX_CACHED_BLOCKS + 1, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, ByteArray>?): Boolean =
                size > MAX_CACHED_BLOCKS
        }
    )

    override fun getSize(): Long {
        if (closed.get()) return -1L
        if (totalLength >= 0L) return totalLength
        // Trigger first chunk probe to learn Content-Range total size
        readBlock(0L)
        return totalLength
    }

    override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
        if (closed.get() || position < 0L || size <= 0) return -1
        if (totalLength in 0L..position) return -1

        var bytesRead = 0
        var curPos = position
        var curOff = offset
        var remaining = size

        while (remaining > 0 && !closed.get()) {
            if (totalLength in 0L..curPos) break
            val blockIdx = curPos / CHUNK_SIZE
            val blockStart = blockIdx * CHUNK_SIZE
            val block = readBlock(blockStart) ?: return if (bytesRead > 0) bytesRead else -1
            val inBlockOff = (curPos - blockStart).toInt()
            if (inBlockOff >= block.size) break
            val toCopy = min(remaining, block.size - inBlockOff)
            System.arraycopy(block, inBlockOff, buffer, curOff, toCopy)
            bytesRead += toCopy
            curPos += toCopy
            curOff += toCopy
            remaining -= toCopy
            if (block.size < CHUNK_SIZE) break // EOF reached
        }
        return if (bytesRead == 0 && totalLength in 0L..position) -1 else bytesRead
    }

    private fun readBlock(blockStart: Long): ByteArray? {
        blockCache[blockStart]?.let { return it }
        var attempts = 0
        var refreshed = false
        while (attempts < 3 && !closed.get()) {
            attempts++
            try {
                UrlPolicy.verifyOrThrow(currentUrl, PolicyScope.STREAM)
                val req = YoutubeRequests.build(
                    url = currentUrl,
                    position = blockStart,
                    length = CHUNK_SIZE.toLong(),
                    userAgent = userAgent
                )
                val call = client.newCall(req)
                activeCall.set(call)
                if (closed.get()) {
                    runCatching { call.cancel() }
                    return null
                }
                call.execute().use { resp ->
                    if (resp.code == 403 && !refreshed && onRefreshUrl != null) {
                        refreshed = true
                        val nextUrl = onRefreshUrl.invoke()
                        if (!nextUrl.isNullOrBlank()) {
                            currentUrl = nextUrl
                            if (attempts >= 3) attempts = 2 // grant one retry with fresh URL
                            return@use
                        }
                    }
                    if (resp.code == 416) {
                        if (totalLength < 0L) totalLength = blockStart
                        return ByteArray(0)
                    }
                    if (!resp.isSuccessful) throw IOException("HTTP ${resp.code}")

                    resp.header("Content-Range")?.let { cr ->
                        val slash = cr.lastIndexOf('/')
                        if (slash >= 0) {
                            cr.substring(slash + 1).trim().toLongOrNull()?.let { totalLength = it }
                        }
                    } ?: run {
                        if (resp.code == 200) {
                            val cl = resp.body?.contentLength() ?: -1L
                            if (cl > 0L) totalLength = cl
                        }
                    }

                    val bytes: ByteArray = if (resp.code == 200) {
                        if (blockStart > 32L * 1024L * 1024L) {
                            throw IOException("Server ignored Range header for high offset")
                        }
                        val bodyStream = resp.body?.byteStream() ?: throw IOException("Empty response body")
                        var rem = blockStart
                        val discard = ByteArray(8192)
                        while (rem > 0L) {
                            val skipped = bodyStream.read(discard, 0, minOf(discard.size.toLong(), rem).toInt())
                            if (skipped == -1) return ByteArray(0)
                            rem -= skipped
                        }
                        val out = java.io.ByteArrayOutputStream()
                        val buf = ByteArray(8192)
                        var total = 0
                        while (total < CHUNK_SIZE) {
                            val r = bodyStream.read(buf, 0, minOf(buf.size, CHUNK_SIZE - total))
                            if (r == -1) break
                            out.write(buf, 0, r)
                            total += r
                        }
                        out.toByteArray()
                    } else {
                        resp.readBytesCapped(CHUNK_SIZE.toLong() + 4096L)
                    }
                    if (bytes.isNotEmpty()) {
                        blockCache[blockStart] = bytes
                    }
                    return bytes
                }
            } catch (e: IOException) {
                if (closed.get()) return null
                if (attempts >= 3) throw e
                runCatching { Thread.sleep(250L * attempts) }
            } finally {
                activeCall.set(null)
            }
        }
        throw IOException("Failed to fetch media block after retries")
    }

    override fun close() {
        if (closed.compareAndSet(false, true)) {
            runCatching { activeCall.getAndSet(null)?.cancel() }
            blockCache.clear()
        }
    }
}
