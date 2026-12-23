package com.metube.player.player

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import com.metube.player.data.network.DiagnosticLogger
import com.metube.player.data.network.PolicyScope
import com.metube.player.data.network.UrlPolicy
import com.metube.player.data.network.YoutubeRequests
import okhttp3.OkHttpClient
import okhttp3.Response
import java.io.EOFException
import java.io.IOException
import java.io.InputStream

class YtHttpException(val code: Int) : IOException("HTTP $code")

/**
 * Resilient chunked-Range DataSource for YouTube streams:
 *  - Splits requests into bounded 4 MB chunks via [ChunkedRangePlanner].
 *  - Automatically resumes dropped connections from the last received byte.
 *  - Handles HTTP 200 responses to ranged requests by skipping leading bytes.
 *  - Resets bytesRemaining cleanly on HTTP 416.
 */
@UnstableApi
class YoutubeDataSource(
    private val client: OkHttpClient,
    private val userAgent: String? = null,
    private val sourceTag: String = "media",
    private val onBytesProgress: ((Long) -> Unit)? = null
) : BaseDataSource(true) {

    companion object {
        private const val MAX_CHUNK_RETRIES = 2
        private const val MAX_TOTAL_RETRIES = 6
    }

    class Factory(
        private val client: OkHttpClient,
        private val userAgent: String? = null,
        private val sourceTag: String = "media",
        private val onBytesProgress: ((Long) -> Unit)? = null
    ) : DataSource.Factory {
        override fun createDataSource(): DataSource =
            YoutubeDataSource(client, userAgent, sourceTag, onBytesProgress)
    }

    private var response: Response? = null
    private var stream: InputStream? = null
    private var currentUri: Uri? = null
    private var currentSpec: DataSpec? = null
    private var currentPos: Long = 0L
    private var requestedEndExclusive: Long = C.LENGTH_UNSET.toLong()
    private var chunkBytesRemaining: Long = 0L
    private var bytesRemaining: Long = C.LENGTH_UNSET.toLong()
    private var opened = false
    private var chunkRetryCount = 0
    private var totalRetryCount = 0

    @Throws(IOException::class)
    override fun open(dataSpec: DataSpec): Long {
        currentUri = dataSpec.uri
        currentSpec = dataSpec
        UrlPolicy.verifyOrThrow(dataSpec.uri.toString(), PolicyScope.STREAM)
        transferInitializing(dataSpec)

        currentPos = dataSpec.position.coerceAtLeast(0L)
        requestedEndExclusive = if (dataSpec.length != C.LENGTH_UNSET.toLong() && dataSpec.length >= 0L) {
            currentPos + dataSpec.length
        } else {
            C.LENGTH_UNSET.toLong()
        }
        bytesRemaining = dataSpec.length
        chunkRetryCount = 0
        totalRetryCount = 0

        val openedFirst = openChunk()
        opened = true
        transferStarted(dataSpec)
        return if (!openedFirst) 0L else bytesRemaining
    }

    @Throws(IOException::class)
    private fun openChunk(): Boolean {
        closeCurrentStreamOnly()
        val uriStr = currentUri?.toString() ?: throw IOException("Missing stream URI")
        val (chunkStart, chunkLen) = ChunkedRangePlanner.nextChunkRange(currentPos, requestedEndExclusive)
        if (chunkLen == 0L) {
            chunkBytesRemaining = 0L
            bytesRemaining = 0L
            return false
        }

        val request = YoutubeRequests.build(
            url = uriStr,
            position = chunkStart,
            length = chunkLen,
            userAgent = userAgent
        )
        val resp = client.newCall(request).execute()
        response = resp

        if (resp.code == 416) {
            resp.close()
            response = null
            if (currentPos > 0L && bytesRemaining == C.LENGTH_UNSET.toLong()) {
                throw androidx.media3.datasource.DataSourceException(
                    androidx.media3.common.PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE
                )
            }
            chunkBytesRemaining = 0L
            bytesRemaining = 0L
            return false
        }
        if (!resp.isSuccessful) {
            val code = resp.code
            resp.close()
            response = null
            DiagnosticLogger.log("media", "HTTP_$code", "$sourceTag HTTP $code at byte $chunkStart")
            throw YtHttpException(code)
        }

        val body = resp.body ?: throw IOException("Empty response body")
        val input = body.byteStream()
        stream = input

        val skip = ChunkedRangePlanner.bytesToSkipFor200(resp.code, chunkStart)
        if (skip > 32L * 1024L * 1024L) {
            throw IOException("Server ignored Range header for high offset ($skip bytes)")
        }
        if (skip > 0L) {
            skipFully(input, skip)
        }

        val bodyLen = body.contentLength()
        if (bytesRemaining == C.LENGTH_UNSET.toLong()) {
            val cr = resp.header("Content-Range")
            val total = cr?.substringAfterLast('/')?.trim()?.toLongOrNull()
            if (total != null && total > currentPos) {
                bytesRemaining = total - currentPos
            } else if (resp.code == 200 && bodyLen > skip) {
                bytesRemaining = bodyLen - skip
            }
        }
        chunkBytesRemaining = when {
            resp.code == 206 && bodyLen >= 0L -> bodyLen
            resp.code == 200 && bodyLen >= 0L -> (bodyLen - skip).coerceAtLeast(0L)
            else -> chunkLen
        }
        return true
    }

    @Throws(IOException::class)
    private fun skipFully(input: InputStream, bytesToSkip: Long) {
        var remaining = bytesToSkip
        val discard = ByteArray(8192)
        while (remaining > 0L) {
            val n = input.read(discard, 0, minOf(discard.size.toLong(), remaining).toInt())
            if (n == -1) throw EOFException("Unexpected EOF while skipping $bytesToSkip bytes")
            remaining -= n
        }
    }

    @Throws(IOException::class)
    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (bytesRemaining == 0L) return C.RESULT_END_OF_INPUT

        while (true) {
            if (chunkBytesRemaining == 0L) {
                if (requestedEndExclusive != C.LENGTH_UNSET.toLong() && currentPos >= requestedEndExclusive) {
                    bytesRemaining = 0L
                    return C.RESULT_END_OF_INPUT
                }
                chunkRetryCount = 0
                if (!openChunk()) {
                    return C.RESULT_END_OF_INPUT
                }
            }

            var effectiveMax = if (chunkBytesRemaining > 0L) {
                minOf(length.toLong(), chunkBytesRemaining)
            } else {
                length.toLong()
            }
            if (bytesRemaining > 0L) {
                effectiveMax = minOf(effectiveMax, bytesRemaining)
            }
            val maxRead = effectiveMax.toInt().coerceAtLeast(0)

            try {
                val read = stream?.read(buffer, offset, maxRead) ?: -1
                if (read == -1) {
                    if (chunkRetryCount < MAX_CHUNK_RETRIES && totalRetryCount < MAX_TOTAL_RETRIES && chunkBytesRemaining > 0L) {
                        chunkRetryCount++
                        totalRetryCount++
                        DiagnosticLogger.log("media", "CHUNK_RETRY", "$sourceTag EOF at byte $currentPos, retry $chunkRetryCount/$totalRetryCount")
                        if (!openChunk()) return C.RESULT_END_OF_INPUT
                        continue
                    }
                    if (chunkBytesRemaining > 0L && bytesRemaining != C.LENGTH_UNSET.toLong()) {
                        throw EOFException("Stream ended early at byte $currentPos")
                    }
                    return C.RESULT_END_OF_INPUT
                }

                currentPos += read
                if (chunkBytesRemaining > 0L) {
                    chunkBytesRemaining = (chunkBytesRemaining - read).coerceAtLeast(0L)
                }
                if (bytesRemaining != C.LENGTH_UNSET.toLong()) {
                    bytesRemaining = (bytesRemaining - read).coerceAtLeast(0L)
                }
                bytesTransferred(read)
                onBytesProgress?.invoke(read.toLong())
                return read
            } catch (e: YtHttpException) {
                throw e
            } catch (e: IOException) {
                if (chunkRetryCount < MAX_CHUNK_RETRIES && totalRetryCount < MAX_TOTAL_RETRIES) {
                    chunkRetryCount++
                    totalRetryCount++
                    DiagnosticLogger.log("media", "CHUNK_RESUME", "$sourceTag dropped (${e.javaClass.simpleName}) at $currentPos, retry $chunkRetryCount/$totalRetryCount")
                    if (!openChunk()) return C.RESULT_END_OF_INPUT
                    continue
                }
                throw e
            }
        }
    }

    override fun getUri(): Uri? = currentUri

    private fun closeCurrentStreamOnly() {
        try { stream?.close() } catch (_: Exception) {}
        try { response?.close() } catch (_: Exception) {}
        stream = null
        response = null
    }

    override fun close() {
        currentUri = null
        currentSpec = null
        closeCurrentStreamOnly()
        if (opened) {
            opened = false
            transferEnded()
        }
    }
}
