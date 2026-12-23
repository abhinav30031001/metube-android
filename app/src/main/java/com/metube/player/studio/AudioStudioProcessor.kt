package com.metube.player.studio

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tanh

/**
 * On-device PCM DSP & MediaCodec processor for VideoLimit Creator Tools:
 * - Remove Background Noise (85Hz high-pass + adaptive RMS gate)
 * - Master Audio / Song (3-band EQ + loudness normalization + soft limiter)
 * - Spectral Editor (3-band energy analysis + custom Low/Mid/High EQ export)
 * - AI Music Detector (on-device spectral flatness, rhythm & harmonic stability heuristics)
 * - WAV & M4A (AAC) export
 */
object AudioStudioProcessor {

    data class PcmBuffer(
        val samples: ShortArray,
        val sampleRate: Int,
        val channels: Int,
        val truncatedByMemory: Boolean = false
    )

    fun hasOpusEncoder(): Boolean {
        return runCatching {
            val list = android.media.MediaCodecList(android.media.MediaCodecList.REGULAR_CODECS)
            list.codecInfos.any { info ->
                info.isEncoder && info.supportedTypes.any { it.equals(MediaFormat.MIMETYPE_AUDIO_OPUS, ignoreCase = true) }
            }
        }.getOrDefault(false)
    }


    enum class DspMode { NOISE_REMOVAL, MASTER, SPECTRAL_EQ }

    fun parseOpusHeadPreSkip(csd0: ByteArray): Int {
        if (csd0.size < 12) return 312
        if (String(csd0, 0, 8, Charsets.US_ASCII) != "OpusHead") return 312
        val lo = csd0[10].toInt() and 0xFF
        val hi = csd0[11].toInt() and 0xFF
        return lo or (hi shl 8)
    }

    /**
     * Block-streaming DSP pipeline (O(1) RAM for 60+ minute files; zero truncation).
     * Carries IIR/gate filter states across decoded PCM buffers. For MASTER mode, performs
     * a 2-pass streaming measurement + gain/limiter pass so loudness normalization is exact.
     */
    fun streamDspToM4a(
        inputFile: File,
        outFile: File,
        mode: DspMode,
        lowGainDb: Float = 0f,
        midGainDb: Float = 0f,
        highGainDb: Float = 0f,
        bitrateBps: Int = 192_000
    ) {
        val measuredMakeupGain = if (mode == DspMode.MASTER) {
            measureStreamRmsGain(inputFile, lowGainDb = 2.0f, midGainDb = 2.2f, highGainDb = 1.5f)
        } else 1.0

        val extractor = MediaExtractor()
        var decoder: MediaCodec? = null
        var encoder: MediaCodec? = null
        var muxer: MediaMuxer? = null
        var muxerStarted = false

        try {
            extractor.setDataSource(inputFile.absolutePath)
            val aIdx = (0 until extractor.trackCount).firstOrNull {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            } ?: throw IllegalArgumentException("No audio track found in file")
            extractor.selectTrack(aIdx)
            val inFmt = extractor.getTrackFormat(aIdx)
            val inMime = inFmt.getString(MediaFormat.KEY_MIME) ?: throw IllegalArgumentException("Missing audio MIME")
            var sr = if (inFmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) inFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE) else 44100
            var ch = (if (inFmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) inFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT) else 2).coerceIn(1, 2)

            decoder = MediaCodec.createDecoderByType(inMime).apply {
                configure(inFmt, null, null, 0)
                start()
            }
            val encFmt = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sr, ch).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_BIT_RATE, bitrateBps)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
            }
            encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC).apply {
                configure(encFmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                start()
            }
            muxer = MediaMuxer(outFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)

            // Stateful filter memory carried across chunks
            val lpLow = DoubleArray(ch)
            val lpHigh = DoubleArray(ch)
            val hpPrevIn = DoubleArray(ch)
            val hpPrevOut = DoubleArray(ch)
            var envGain = 1.0

            val decInfo = MediaCodec.BufferInfo()
            val encInfo = MediaCodec.BufferInfo()
            var decInEos = false
            var decOutEos = false
            var encInEos = false
            var encOutEos = false
            var trackIdx = -1
            var encPtsCursorUs = 0L

            while (!encOutEos) {
                if (Thread.currentThread().isInterrupted) {
                    outFile.delete()
                    return
                }
                if (!decInEos) {
                    val inIdx = decoder.dequeueInputBuffer(5_000)
                    if (inIdx >= 0) {
                        val buf = decoder.getInputBuffer(inIdx) ?: continue
                        val sz = extractor.readSampleData(buf, 0)
                        if (sz < 0) {
                            decoder.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            decInEos = true
                        } else {
                            decoder.queueInputBuffer(inIdx, 0, sz, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }
                if (!decOutEos) {
                    val outIdx = decoder.dequeueOutputBuffer(decInfo, 5_000)
                    if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        val outFmt = decoder.outputFormat
                        if (outFmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) sr = outFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        if (outFmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) ch = outFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceIn(1, 2)
                    } else if (outIdx >= 0) {
                        val outBuf = decoder.getOutputBuffer(outIdx)
                        val isEos = (decInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                        if (outBuf != null && decInfo.size > 0) {
                            outBuf.position(decInfo.offset)
                            outBuf.limit(decInfo.offset + decInfo.size)
                            val chunk = ShortArray(decInfo.size / 2)
                            outBuf.order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(chunk)

                            envGain = processChunkInPlace(
                                samples = chunk,
                                sr = sr,
                                ch = ch,
                                mode = mode,
                                lowDb = if (mode == DspMode.MASTER) 2.0f else lowGainDb,
                                midDb = if (mode == DspMode.MASTER) 2.2f else midGainDb,
                                highDb = if (mode == DspMode.MASTER) 1.5f else highGainDb,
                                makeupGain = measuredMakeupGain,
                                lpLow = lpLow,
                                lpHigh = lpHigh,
                                hpPrevIn = hpPrevIn,
                                hpPrevOut = hpPrevOut,
                                envGainIn = envGain
                            )

                            var off = 0
                            while (off < chunk.size && !encInEos) {
                                val eIn = encoder.dequeueInputBuffer(10_000)
                                if (eIn >= 0) {
                                    val eBuf = encoder.getInputBuffer(eIn) ?: continue
                                    eBuf.clear()
                                    val n = min(eBuf.remaining() / 2, chunk.size - off)
                                    eBuf.order(ByteOrder.LITTLE_ENDIAN)
                                    for (i in 0 until n) eBuf.putShort(chunk[off + i])
                                    encoder.queueInputBuffer(eIn, 0, n * 2, encPtsCursorUs, 0)
                                    encPtsCursorUs += (n.toLong() / ch) * 1_000_000L / sr
                                    off += n
                                }
                            }
                        }
                        decoder.releaseOutputBuffer(outIdx, false)
                        if (isEos) {
                            decOutEos = true
                            val eIn = encoder.dequeueInputBuffer(10_000)
                            if (eIn >= 0) {
                                encoder.queueInputBuffer(eIn, 0, 0, encPtsCursorUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                encInEos = true
                            }
                        }
                    }
                }
                val eOut = encoder.dequeueOutputBuffer(encInfo, 5_000)
                if (eOut == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    trackIdx = muxer.addTrack(encoder.outputFormat)
                    muxer.start()
                    muxerStarted = true
                } else if (eOut >= 0) {
                    val eBuf = encoder.getOutputBuffer(eOut)
                    if (eBuf != null && encInfo.size > 0 && (encInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 && muxerStarted) {
                        eBuf.position(encInfo.offset)
                        eBuf.limit(encInfo.offset + encInfo.size)
                        muxer.writeSampleData(trackIdx, eBuf, encInfo)
                    }
                    encoder.releaseOutputBuffer(eOut, false)
                    if ((encInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) encOutEos = true
                }
            }
        } catch (e: Exception) {
            outFile.delete()
            throw e
        } finally {
            runCatching { decoder?.stop() }
            runCatching { decoder?.release() }
            runCatching { encoder?.stop() }
            runCatching { encoder?.release() }
            if (muxerStarted) runCatching { muxer?.stop() }
            runCatching { muxer?.release() }
            runCatching { extractor.release() }
        }
    }

    private fun measureStreamRmsGain(inputFile: File, lowGainDb: Float, midGainDb: Float, highGainDb: Float): Double {
        val extractor = MediaExtractor()
        var decoder: MediaCodec? = null
        var sumSq = 0.0
        var count = 0L
        try {
            extractor.setDataSource(inputFile.absolutePath)
            val aIdx = (0 until extractor.trackCount).firstOrNull {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            } ?: return 1.0
            extractor.selectTrack(aIdx)
            val fmt = extractor.getTrackFormat(aIdx)
            val mime = fmt.getString(MediaFormat.KEY_MIME) ?: return 1.0
            var sr = if (fmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE) else 44100
            var ch = (if (fmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT) else 2).coerceIn(1, 2)
            decoder = MediaCodec.createDecoderByType(mime).apply { configure(fmt, null, null, 0); start() }
            val lpLow = DoubleArray(ch); val lpHigh = DoubleArray(ch)
            val hpIn = DoubleArray(ch); val hpOut = DoubleArray(ch)
            val info = MediaCodec.BufferInfo()
            var inEos = false; var outEos = false
            while (!outEos) {
                if (!inEos) {
                    val idx = decoder.dequeueInputBuffer(5_000)
                    if (idx >= 0) {
                        val dBuf = decoder.getInputBuffer(idx) ?: continue; val sz = extractor.readSampleData(dBuf, 0)
                        if (sz < 0) { decoder.queueInputBuffer(idx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM); inEos = true }
                        else { decoder.queueInputBuffer(idx, 0, sz, extractor.sampleTime, 0); extractor.advance() }
                    }
                }
                val oIdx = decoder.dequeueOutputBuffer(info, 5_000)
                if (oIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    val of = decoder.outputFormat
                    if (of.containsKey(MediaFormat.KEY_SAMPLE_RATE)) sr = of.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                    if (of.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) ch = of.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceIn(1, 2)
                } else if (oIdx >= 0) {
                    val ob = decoder.getOutputBuffer(oIdx)
                    if (ob != null && info.size > 0) {
                        ob.position(info.offset); ob.limit(info.offset + info.size)
                        val chunk = ShortArray(info.size / 2)
                        ob.order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(chunk)
                        processChunkInPlace(chunk, sr, ch, DspMode.SPECTRAL_EQ, lowGainDb, midGainDb, highGainDb, 1.0, lpLow, lpHigh, hpIn, hpOut, 1.0)
                        for (s in chunk) { val v = s / 32768.0; sumSq += v * v; count++ }
                    }
                    decoder.releaseOutputBuffer(oIdx, false)
                    if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) outEos = true
                }
            }
        } catch (_: Exception) {
            return 1.0
        } finally {
            runCatching { decoder?.stop() }; runCatching { decoder?.release() }; runCatching { extractor.release() }
        }
        if (count == 0L) return 1.0
        val rms = sqrt(sumSq / count).coerceAtLeast(1e-5)
        val targetRms = 10.0.pow(-14.0 / 20.0)
        return (targetRms / rms).coerceIn(0.5, 4.0)
    }

    private fun processChunkInPlace(
        samples: ShortArray,
        sr: Int,
        ch: Int,
        mode: DspMode,
        lowDb: Float,
        midDb: Float,
        highDb: Float,
        makeupGain: Double,
        lpLow: DoubleArray,
        lpHigh: DoubleArray,
        hpPrevIn: DoubleArray,
        hpPrevOut: DoubleArray,
        envGainIn: Double
    ): Double {
        var envGain = envGainIn
        val dt = 1.0 / sr.toDouble()
        when (mode) {
            DspMode.NOISE_REMOVAL -> {
                val rc = 1.0 / (2.0 * PI * 85.0)
                val alpha = rc / (rc + dt)
                val threshold = 0.014
                for (i in samples.indices) {
                    val c = i % ch
                    val x = samples[i] / 32768.0
                    val y = alpha * (hpPrevOut[c] + x - hpPrevIn[c])
                    hpPrevIn[c] = x; hpPrevOut[c] = y
                    val targetG = if (abs(y) < threshold) 0.16 else 1.0
                    envGain = envGain * 0.995 + targetG * 0.005
                    samples[i] = (y * envGain * 32767.0).roundToInt().coerceIn(-32767, 32767).toShort()
                }
            }
            DspMode.MASTER, DspMode.SPECTRAL_EQ -> {
                val lowG = 10.0.pow(lowDb / 20.0)
                val midG = 10.0.pow(midDb / 20.0)
                val highG = 10.0.pow(highDb / 20.0)
                val aLow = dt / (1.0 / (2.0 * PI * 250.0) + dt)
                val aHigh = dt / (1.0 / (2.0 * PI * 4000.0) + dt)
                for (i in samples.indices) {
                    val c = i % ch
                    val x = samples[i] / 32768.0
                    lpLow[c] += aLow * (x - lpLow[c])
                    lpHigh[c] += aHigh * (x - lpHigh[c])
                    val low = lpLow[c]
                    val high = x - lpHigh[c]
                    val mid = lpHigh[c] - low
                    val eq = (low * lowG + mid * midG + high * highG) * makeupGain
                    val limited = if (mode == DspMode.MASTER) tanh(eq * 1.15) / tanh(1.15) else tanh(eq)
                    samples[i] = (limited * 32767.0).roundToInt().coerceIn(-32767, 32767).toShort()
                }
            }
        }
        return envGain
    }

    fun decodeToPcm(inputFile: File, maxSeconds: Int = 3600): PcmBuffer {
        if (inputFile.extension.equals("wav", ignoreCase = true)) {
            return readWav(inputFile, maxSeconds)
        }
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        var sampleRate = 44100
        var channels = 2
        val pcmOut = ByteArrayOutputStream(256 * 1024)
        var sawOutputEos = false
        try {
            extractor.setDataSource(inputFile.absolutePath)
            var audioTrackIdx = -1
            var format: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val f = extractor.getTrackFormat(i)
                val mime = f.getString(MediaFormat.KEY_MIME) ?: ""
                if (mime.startsWith("audio/")) {
                    audioTrackIdx = i
                    format = f
                    break
                }
            }
            require(audioTrackIdx >= 0 && format != null) { "No audio track found in file" }
            extractor.selectTrack(audioTrackIdx)

            val mime = format.getString(MediaFormat.KEY_MIME) ?: throw IllegalStateException("Audio track missing MIME type")
            sampleRate = (if (format.containsKey(MediaFormat.KEY_SAMPLE_RATE)) format.getInteger(MediaFormat.KEY_SAMPLE_RATE) else 44100).coerceIn(8000, 192000)
            channels = (if (format.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) format.getInteger(MediaFormat.KEY_CHANNEL_COUNT) else 2).coerceIn(1, 8)

            codec = MediaCodec.createDecoderByType(mime)
            codec.configure(format, null, null, 0)
            codec.start()

            val heapSafeCap = (Runtime.getRuntime().maxMemory() / 6L).coerceIn(16L * 1024L * 1024L, 64L * 1024L * 1024L)
            val maxBytes = min(maxSeconds.toLong() * sampleRate * channels * 2L, heapSafeCap)
            val info = MediaCodec.BufferInfo()
            var sawInputEos = false
            val deadlineMs = System.currentTimeMillis() + 90_000L

            while (!sawOutputEos && pcmOut.size() < maxBytes && System.currentTimeMillis() < deadlineMs) {
                if (!sawInputEos) {
                    val inIdx = codec.dequeueInputBuffer(10_000)
                    if (inIdx >= 0) {
                        val inBuf = codec.getInputBuffer(inIdx) ?: continue
                        val sampleSize = extractor.readSampleData(inBuf, 0)
                        if (sampleSize < 0) {
                            codec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            sawInputEos = true
                        } else {
                            codec.queueInputBuffer(inIdx, 0, sampleSize, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }
                val outIdx = codec.dequeueOutputBuffer(info, 10_000)
                if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    val outFmt = codec.outputFormat
                    if (outFmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                        sampleRate = outFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                    }
                    if (outFmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                        channels = outFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                    }
                } else if (outIdx >= 0) {
                    val outBuf = codec.getOutputBuffer(outIdx)
                    if (outBuf != null && info.size > 0) {
                        outBuf.position(info.offset)
                        outBuf.limit(info.offset + info.size)
                        val chunk = ByteArray(info.size)
                        outBuf.get(chunk)
                        pcmOut.write(chunk)
                    }
                    codec.releaseOutputBuffer(outIdx, false)
                    if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        sawOutputEos = true
                    }
                }
            }
            check(sawOutputEos) { "AAC encoding timed out" }
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching { extractor.release() }
        }

        val bytes = pcmOut.toByteArray()
        val shortCount = bytes.size / 2
        val shorts = ShortArray(shortCount)
        ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(shorts)
        return PcmBuffer(shorts, sampleRate, channels.coerceIn(1, 2), truncatedByMemory = !sawOutputEos)
    }

    private fun readWav(file: File, maxSeconds: Int): PcmBuffer {
        val heapSafeCap = (Runtime.getRuntime().maxMemory() / 6L).coerceIn(16L * 1024L * 1024L, 64L * 1024L * 1024L)
        require(file.length() in 45L..heapSafeCap) { "WAV file exceeds safe memory limit (${heapSafeCap / (1024 * 1024)} MB)" }
        val bytes = file.readBytes()
        require(bytes.size > 44 && String(bytes, 0, 4, Charsets.US_ASCII) == "RIFF") { "Invalid WAV file" }
        val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        var channels = 2
        var sampleRate = 44100
        var dataOffset = -1
        var dataSize = 0
        var pos = 12
        while (pos >= 12 && pos + 8 <= bytes.size) {
            val id = String(bytes, pos, 4, Charsets.US_ASCII)
            val sz = bb.getInt(pos + 4)
            require(sz >= 0) { "Corrupt WAV chunk size" }
            val bodyStart = pos + 8
            if (id == "fmt " && bodyStart + 16 <= bytes.size) {
                channels = bb.getShort(bodyStart + 2).toInt().coerceIn(1, 2)
                sampleRate = bb.getInt(bodyStart + 4).coerceIn(8000, 192000)
            } else if (id == "data") {
                dataOffset = bodyStart
                dataSize = min(sz, bytes.size - bodyStart)
                break
            }
            val next = runCatching { java.lang.Math.addExact(bodyStart, java.lang.Math.addExact(sz, sz and 1)) }.getOrNull() ?: break
            if (next <= pos) break
            pos = next
        }
        require(dataOffset >= 0 && dataSize >= 2) { "WAV has no audio data chunk" }
        val maxSamplesLong = minOf(
            (dataSize / 2).toLong(),
            maxSeconds.coerceAtLeast(1).toLong() * sampleRate.toLong() * channels.toLong()
        )
        val maxSamples = maxSamplesLong.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
        val shorts = ShortArray(maxSamples)
        bb.position(dataOffset)
        bb.asShortBuffer().get(shorts, 0, maxSamples)
        return PcmBuffer(shorts, sampleRate, channels)
    }


    /**
     * Streams decoded PCM from any audio/M4A file directly into a WAV file on disk
     * using O(1) RAM (no giant ByteArray/ShortArray in memory), then patches the 44-byte RIFF header.
     */
    fun streamToWav(inputFile: File, outFile: File) {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            extractor.setDataSource(inputFile.absolutePath)
            var audioTrackIdx = -1
            var format: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val f = extractor.getTrackFormat(i)
                val mime = f.getString(MediaFormat.KEY_MIME) ?: ""
                if (mime.startsWith("audio/")) {
                    audioTrackIdx = i
                    format = f
                    break
                }
            }
            require(audioTrackIdx >= 0 && format != null) { "No audio track found in file" }
            extractor.selectTrack(audioTrackIdx)

            val mime = format.getString(MediaFormat.KEY_MIME) ?: throw IllegalStateException("Audio track missing MIME type")
            var sampleRate = if (format.containsKey(MediaFormat.KEY_SAMPLE_RATE)) format.getInteger(MediaFormat.KEY_SAMPLE_RATE) else 44100
            var channels = if (format.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) format.getInteger(MediaFormat.KEY_CHANNEL_COUNT) else 2

            codec = MediaCodec.createDecoderByType(mime).apply {
                configure(format, null, null, 0)
                start()
            }

            var totalDataBytes = 0L
            FileOutputStream(outFile).use { fos ->
                fos.write(ByteArray(44)) // placeholder header
                val info = MediaCodec.BufferInfo()
                var sawInEos = false
                var sawOutEos = false
                val deadlineMs = System.currentTimeMillis() + 120_000L
                while (!sawOutEos && System.currentTimeMillis() < deadlineMs) {
                    if (!sawInEos) {
                        val inIdx = codec.dequeueInputBuffer(10_000)
                        if (inIdx >= 0) {
                            val inBuf = codec.getInputBuffer(inIdx) ?: continue
                            val sz = extractor.readSampleData(inBuf, 0)
                            if (sz < 0) {
                                codec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                sawInEos = true
                            } else {
                                codec.queueInputBuffer(inIdx, 0, sz, extractor.sampleTime, 0)
                                extractor.advance()
                            }
                        }
                    }
                    val outIdx = codec.dequeueOutputBuffer(info, 10_000)
                    if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        val outFmt = codec.outputFormat
                        if (outFmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) sampleRate = outFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        if (outFmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) channels = outFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                    } else if (outIdx >= 0) {
                        val outBuf = codec.getOutputBuffer(outIdx)
                        if (outBuf != null && info.size > 0) {
                            outBuf.position(info.offset)
                            outBuf.limit(info.offset + info.size)
                            val chunk = ByteArray(info.size)
                            outBuf.get(chunk)
                            val writeBytes = if (channels > 2) downmixPcm16ToStereo(chunk, channels) else chunk
                            if (totalDataBytes + writeBytes.size <= 0xFFFFFF00L) {
                                fos.write(writeBytes)
                                totalDataBytes += writeBytes.size
                            }
                        }
                        codec.releaseOutputBuffer(outIdx, false)
                        if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) sawOutEos = true
                    }
                }
                check(sawOutEos) { "Audio decode timed out" }
            }
            require(totalDataBytes > 0L) { "Decoded audio track is empty" }
            val ch = channels.coerceIn(1, 2)
            val byteRate = sampleRate * ch * 2
            val hdr = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
                put("RIFF".toByteArray(Charsets.US_ASCII))
                putInt((totalDataBytes + 36L).toInt())
                put("WAVE".toByteArray(Charsets.US_ASCII))
                put("fmt ".toByteArray(Charsets.US_ASCII))
                putInt(16)
                putShort(1)
                putShort(ch.toShort())
                putInt(sampleRate)
                putInt(byteRate)
                putShort((ch * 2).toShort())
                putShort(16)
                put("data".toByteArray(Charsets.US_ASCII))
                putInt(totalDataBytes.toInt())
            }
            java.io.RandomAccessFile(outFile, "rw").use { raf ->
                raf.seek(0L)
                raf.write(hdr.array())
            }
        } catch (e: Exception) {
            outFile.delete()
            throw e
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching { extractor.release() }
        }
    }


    private fun downmixPcm16ToStereo(pcmBytes: ByteArray, channels: Int): ByteArray {
        val frameBytes = channels * 2
        val frames = pcmBytes.size / frameBytes
        val out = ByteArray(frames * 4)
        val inBb = ByteBuffer.wrap(pcmBytes).order(ByteOrder.LITTLE_ENDIAN)
        val outBb = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)
        for (f in 0 until frames) {
            val base = f * channels
            val l = inBb.getShort(base * 2)
            val r = inBb.getShort((base + 1) * 2)
            outBb.putShort(l)
            outBb.putShort(r)
        }
        return out
    }

    /**
     * Direct lossless packet remux of an Opus audio track (e.g. WebM/MKA) into an Ogg/Opus
     * container using OggOpusPageWriter (works on API 26+, zero AAC transcode).
     */
    fun remuxOpusTrackToOgg(
        sourceFile: File,
        outFile: File,
        startMs: Long = 0L,
        endMs: Long = Long.MAX_VALUE
    ): Boolean {
        val ext = MediaExtractor()
        return try {
            ext.setDataSource(sourceFile.absolutePath)
            val aIdx = (0 until ext.trackCount).firstOrNull {
                val m = ext.getTrackFormat(it).getString(MediaFormat.KEY_MIME) ?: ""
                m.equals(MediaFormat.MIMETYPE_AUDIO_OPUS, ignoreCase = true) || m.contains("opus", ignoreCase = true)
            } ?: return false
            ext.selectTrack(aIdx)
            val fmt = ext.getTrackFormat(aIdx)
            val ch = if (fmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT) else 2
            val sr = if (fmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE) else 48000
            val csd0 = if (fmt.containsKey("csd-0")) fmt.getByteBuffer("csd-0") else null
            val sourcePreSkip = if (csd0 != null) {
                val arr = ByteArray(csd0.remaining())
                csd0.duplicate().get(arr)
                parseOpusHeadPreSkip(arr)
            } else 312

            val startUs = startMs.coerceAtLeast(0L) * 1000L
            val endUs = if (endMs < Long.MAX_VALUE) endMs * 1000L else Long.MAX_VALUE
            val prerollStartUs = if (startUs > 0L) (startUs - 80_000L).coerceAtLeast(0L) else 0L
            if (prerollStartUs > 0L) ext.seekTo(prerollStartUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)

            // Advance until >= prerollStartUs so we know exact first kept packet PTS for pre-skip
            while (ext.sampleTime in 0L until prerollStartUs) {
                if (!ext.advance()) break
            }
            val firstKeptPtsUs = ext.sampleTime.coerceAtLeast(0L)
            val subPacketOffset48k = if (startUs > firstKeptPtsUs) (((startUs - firstKeptPtsUs) * 48L) / 1000L).toInt() else 0
            val effectivePreSkip = (sourcePreSkip + subPacketOffset48k).coerceIn(0, 65535)

            val buf = ByteBuffer.allocate(256 * 1024)
            var wroteAny = false
            FileOutputStream(outFile).use { fos ->
                val writer = OggOpusPageWriter(fos, channels = ch, preSkipSamples48k = effectivePreSkip, inputSampleRate = sr)
                writer.writeHeaders()
                var prevPtsUs = -1L
                while (true) {
                    if (Thread.currentThread().isInterrupted) {
                        outFile.delete()
                        return false
                    }
                    val sz = ext.readSampleData(buf, 0)
                    val pts = ext.sampleTime
                    if (sz < 0 || pts > endUs) break
                    val pkt = ByteArray(sz)
                    buf.position(0)
                    buf.get(pkt, 0, sz)
                    val deltaUs = if (prevPtsUs >= 0L && pts > prevPtsUs) (pts - prevPtsUs) else 20_000L
                    val samples48k = ((deltaUs * 48L) / 1000L).toInt().coerceIn(120, 5760)
                    prevPtsUs = pts
                    val hasNext = ext.advance()
                    val nextPts = if (hasNext) ext.sampleTime else Long.MAX_VALUE
                    val isLast = !hasNext || nextPts > endUs
                    writer.writeAudioPacket(pkt, samplesAt48k = samples48k, isLast = isLast)
                    wroteAny = true
                    if (isLast) break
                }
            }
            if (!wroteAny) outFile.delete()
            wroteAny
        } catch (_: Throwable) {
            outFile.delete()
            false
        } finally {
            runCatching { ext.release() }
        }
    }

    /**
     * Single-hop AAC/MP4 -> PCM -> Ogg/Opus encoder using OggOpusPageWriter (works on API 26+)
     * when the source is not already Opus.
     */

    /**
     * Streams decoded PCM from any audio/video file directly into an Ogg/Opus file
     * using O(1) RAM (< 256 KB buffer, works for full 60-minute clips on API 26+).
     */
    fun streamToOggOpus(inputFile: File, outFile: File, bitrateBps: Int = 128_000): Boolean {
        require(hasOpusEncoder()) { "Opus encoding is not supported on this device — use M4A Audio instead" }
        val extractor = MediaExtractor()
        var decoder: MediaCodec? = null
        var encoder: MediaCodec? = null
        return try {
            extractor.setDataSource(inputFile.absolutePath)
            val aIdx = (0 until extractor.trackCount).firstOrNull {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            } ?: return false
            extractor.selectTrack(aIdx)
            val inFmt = extractor.getTrackFormat(aIdx)
            val inMime = inFmt.getString(MediaFormat.KEY_MIME) ?: return false
            var inSr = if (inFmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) inFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE) else 44100
            var inCh = (if (inFmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) inFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT) else 2).coerceIn(1, 2)

            decoder = MediaCodec.createDecoderByType(inMime).apply {
                configure(inFmt, null, null, 0)
                start()
            }

            val dstSr = 48000
            val encFmt = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_OPUS, dstSr, inCh).apply {
                setInteger(MediaFormat.KEY_BIT_RATE, bitrateBps)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
            }
            encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_OPUS).apply {
                configure(encFmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                start()
            }

            val decInfo = MediaCodec.BufferInfo()
            val encInfo = MediaCodec.BufferInfo()
            var decInEos = false
            var decOutEos = false
            var encInEos = false
            var encOutEos = false
            var encCursorUs = 0L

            FileOutputStream(outFile).use { fos ->
                val writer = OggOpusPageWriter(fos, channels = inCh, preSkipSamples48k = 3840, inputSampleRate = dstSr)
                writer.writeHeaders()

                while (!encOutEos) {
                    if (Thread.currentThread().isInterrupted) {
                        outFile.delete()
                        return false
                    }
                    if (!decInEos) {
                        val inIdx = decoder.dequeueInputBuffer(5_000)
                        if (inIdx >= 0) {
                            val buf = decoder.getInputBuffer(inIdx) ?: continue
                            val sz = extractor.readSampleData(buf, 0)
                            if (sz < 0) {
                                decoder.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                decInEos = true
                            } else {
                                decoder.queueInputBuffer(inIdx, 0, sz, extractor.sampleTime, 0)
                                extractor.advance()
                            }
                        }
                    }

                    if (!decOutEos) {
                        val outIdx = decoder.dequeueOutputBuffer(decInfo, 5_000)
                        if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                            val outFmt = decoder.outputFormat
                            if (outFmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) inSr = outFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                            if (outFmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) inCh = outFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceIn(1, 2)
                        } else if (outIdx >= 0) {
                            val outBuf = decoder.getOutputBuffer(outIdx)
                            val isEos = (decInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                            if (outBuf != null && decInfo.size > 0) {
                                outBuf.position(decInfo.offset)
                                outBuf.limit(decInfo.offset + decInfo.size)
                                val rawShorts = ShortArray(decInfo.size / 2)
                                outBuf.order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(rawShorts)
                                val resampled = if (inSr == dstSr) rawShorts else resampleLinear(rawShorts, inSr, dstSr, inCh)
                                var off = 0
                                while (off < resampled.size && !encInEos) {
                                    val eInIdx = encoder.dequeueInputBuffer(10_000)
                                    if (eInIdx >= 0) {
                                        val eBuf = encoder.getInputBuffer(eInIdx) ?: continue
                                        eBuf.clear()
                                        val n = min(eBuf.remaining() / 2, resampled.size - off)
                                        eBuf.order(ByteOrder.LITTLE_ENDIAN)
                                        for (i in 0 until n) eBuf.putShort(resampled[off + i])
                                        encoder.queueInputBuffer(eInIdx, 0, n * 2, encCursorUs, 0)
                                        encCursorUs += (n.toLong() / inCh) * 1_000_000L / dstSr
                                        off += n
                                    }
                                }
                            }
                            decoder.releaseOutputBuffer(outIdx, false)
                            if (isEos) {
                                decOutEos = true
                                if (!encInEos) {
                                    val eInIdx = encoder.dequeueInputBuffer(10_000)
                                    if (eInIdx >= 0) {
                                        encoder.queueInputBuffer(eInIdx, 0, 0, encCursorUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                        encInEos = true
                                    }
                                }
                            }
                        }
                    }

                    val eOutIdx = encoder.dequeueOutputBuffer(encInfo, 5_000)
                    if (eOutIdx >= 0) {
                        val eOutBuf = encoder.getOutputBuffer(eOutIdx)
                        val isEos = (encInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                        if (eOutBuf != null && encInfo.size > 0 && (encInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                            val pkt = ByteArray(encInfo.size)
                            eOutBuf.position(encInfo.offset)
                            eOutBuf.get(pkt, 0, encInfo.size)
                            writer.writeAudioPacket(pkt, samplesAt48k = 960, isLast = isEos)
                        } else if (isEos) {
                            // Guarantee final Ogg EOS page (headerType 0x04) even when codec emits 0-byte EOS
                            writer.writeAudioPacket(ByteArray(0), samplesAt48k = 0, isLast = true)
                        }
                        encoder.releaseOutputBuffer(eOutIdx, false)
                        if (isEos) encOutEos = true
                    }
                }
            }
            outFile.exists() && outFile.length() > 64L
        } catch (_: Throwable) {
            outFile.delete()
            false
        } finally {
            runCatching { decoder?.stop() }
            runCatching { decoder?.release() }
            runCatching { encoder?.stop() }
            runCatching { encoder?.release() }
            runCatching { extractor.release() }
        }
    }

    fun encodePcmToOggWithWriter(pcm: PcmBuffer, outFile: File, bitrateBps: Int = 128_000): Boolean {
        if (pcm.samples.isEmpty()) return false
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
            if (encodeToOggOpus(pcm, outFile, bitrateBps)) return true
        }
        // Fallback for API 26-28: encode Opus frames via MediaCodec and wrap with OggOpusPageWriter
        var codec: MediaCodec? = null
        return try {
            val sr = 48000
            val ch = pcm.channels.coerceIn(1, 2)
            val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_OPUS, sr, ch).apply {
                setInteger(MediaFormat.KEY_BIT_RATE, bitrateBps)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
            }
            codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_OPUS).apply {
                configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                start()
            }
            val srcSamples = if (pcm.sampleRate == sr) pcm.samples else resampleLinear(pcm.samples, pcm.sampleRate, sr, ch)
            val info = MediaCodec.BufferInfo()
            val frameSamples = 960 * ch
            var cursor = 0
            var sawInEos = false
            var sawOutEos = false
            FileOutputStream(outFile).use { fos ->
                val writer = OggOpusPageWriter(fos, channels = ch, inputSampleRate = sr)
                writer.writeHeaders()
                while (!sawOutEos) {
                    if (!sawInEos) {
                        val inIdx = codec.dequeueInputBuffer(10_000)
                        if (inIdx >= 0) {
                            val inBuf = codec.getInputBuffer(inIdx) ?: continue
                            inBuf.clear()
                            if (cursor >= srcSamples.size) {
                                codec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                sawInEos = true
                            } else {
                                val count = min(frameSamples, min(inBuf.remaining() / 2, srcSamples.size - cursor))
                                inBuf.order(ByteOrder.LITTLE_ENDIAN)
                                for (i in 0 until count) inBuf.putShort(srcSamples[cursor + i])
                                val ptsUs = (cursor.toLong() / ch) * 1_000_000L / sr
                                codec.queueInputBuffer(inIdx, 0, count * 2, ptsUs, 0)
                                cursor += count
                            }
                        }
                    }
                    val outIdx = codec.dequeueOutputBuffer(info, 10_000)
                    if (outIdx >= 0) {
                        val outBuf = codec.getOutputBuffer(outIdx)
                        val isEos = (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                        if (outBuf != null && info.size > 0 && (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                            val pkt = ByteArray(info.size)
                            outBuf.position(info.offset)
                            outBuf.get(pkt, 0, info.size)
                            writer.writeAudioPacket(pkt, samplesAt48k = 960, isLast = isEos)
                        }
                        codec.releaseOutputBuffer(outIdx, false)
                        if (isEos) sawOutEos = true
                    }
                }
            }
            outFile.exists() && outFile.length() > 64L
        } catch (_: Throwable) {
            outFile.delete()
            false
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
        }
    }

    fun writeWav(pcm: PcmBuffer, outFile: File) {
        val dataSize = pcm.samples.size * 2
        val totalDataLen = dataSize + 36
        val byteRate = pcm.sampleRate * pcm.channels * 2
        FileOutputStream(outFile).use { fos ->
            val hdr = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
            hdr.put("RIFF".toByteArray(Charsets.US_ASCII))
            hdr.putInt(totalDataLen)
            hdr.put("WAVE".toByteArray(Charsets.US_ASCII))
            hdr.put("fmt ".toByteArray(Charsets.US_ASCII))
            hdr.putInt(16)
            hdr.putShort(1) // PCM
            hdr.putShort(pcm.channels.toShort())
            hdr.putInt(pcm.sampleRate)
            hdr.putInt(byteRate)
            hdr.putShort((pcm.channels * 2).toShort())
            hdr.putShort(16)
            hdr.put("data".toByteArray(Charsets.US_ASCII))
            hdr.putInt(dataSize)
            fos.write(hdr.array())

            val buf = ByteBuffer.allocate(8192).order(ByteOrder.LITTLE_ENDIAN)
            var idx = 0
            while (idx < pcm.samples.size) {
                buf.clear()
                val n = min(4096, pcm.samples.size - idx)
                for (i in 0 until n) buf.putShort(pcm.samples[idx + i])
                fos.write(buf.array(), 0, n * 2)
                idx += n
            }
        }
    }


    fun encodeToOggOpus(pcm: PcmBuffer, outFile: File, bitrateBps: Int = 128_000): Boolean {
        if (pcm.samples.isEmpty() || android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.Q) return false
        return try {
            val sr = 48000 // Opus standard rate
            val ch = pcm.channels.coerceIn(1, 2)
            val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_OPUS, sr, ch).apply {
                setInteger(MediaFormat.KEY_BIT_RATE, bitrateBps)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
            }
            var codec: MediaCodec? = null
            var muxer: MediaMuxer? = null
            var trackIdx = -1
            var muxerStarted = false
            val info = MediaCodec.BufferInfo()
            // Resample linearly if input sampleRate != 48000
            val srcSamples = if (pcm.sampleRate == sr) pcm.samples else resampleLinear(pcm.samples, pcm.sampleRate, sr, ch)
            val totalSamples = srcSamples.size
            var cursor = 0
            var sawInEos = false
            var sawOutEos = false
            val frameSamples = 960 * ch // 20ms @ 48kHz
            val deadlineMs = System.currentTimeMillis() + 120_000L

            try {
                codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_OPUS).apply {
                    configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                    start()
                }
                muxer = MediaMuxer(outFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_OGG)
                while (!sawOutEos && System.currentTimeMillis() < deadlineMs) {
                    if (!sawInEos) {
                        val inIdx = codec.dequeueInputBuffer(10_000)
                        if (inIdx >= 0) {
                            val inBuf = codec.getInputBuffer(inIdx) ?: continue
                            inBuf.clear()
                            if (cursor >= totalSamples) {
                                codec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                sawInEos = true
                            } else {
                                val count = min(frameSamples, min(inBuf.remaining() / 2, totalSamples - cursor))
                                inBuf.order(ByteOrder.LITTLE_ENDIAN)
                                for (i in 0 until count) inBuf.putShort(srcSamples[cursor + i])
                                val ptsUs = (cursor.toLong() / ch) * 1_000_000L / sr
                                codec.queueInputBuffer(inIdx, 0, count * 2, ptsUs, 0)
                                cursor += count
                            }
                        }
                    }
                    val outIdx = codec.dequeueOutputBuffer(info, 10_000)
                    if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        trackIdx = muxer.addTrack(codec.outputFormat)
                        muxer.start()
                        muxerStarted = true
                    } else if (outIdx >= 0) {
                        val outBuf = codec.getOutputBuffer(outIdx)
                        if (outBuf != null && info.size > 0 && (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 && muxerStarted) {
                            outBuf.position(info.offset)
                            outBuf.limit(info.offset + info.size)
                            muxer.writeSampleData(trackIdx, outBuf, info)
                        }
                        codec.releaseOutputBuffer(outIdx, false)
                        if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) sawOutEos = true
                    }
                }
                sawOutEos
            } finally {
                runCatching { codec?.stop() }
                runCatching { codec?.release() }
                if (muxerStarted) runCatching { muxer?.stop() }
                runCatching { muxer?.release() }
            }
        } catch (_: Throwable) {
            outFile.delete()
            false
        }
    }

    private fun resampleLinear(input: ShortArray, srcRate: Int, dstRate: Int, channels: Int): ShortArray {
        val srcFrames = input.size / channels
        val dstFrames = ((srcFrames.toLong() * dstRate) / srcRate).toInt().coerceAtLeast(1)
        val out = ShortArray(dstFrames * channels)
        for (f in 0 until dstFrames) {
            val srcPos = f.toDouble() * srcRate / dstRate
            val idx0 = srcPos.toInt().coerceIn(0, srcFrames - 1)
            val idx1 = (idx0 + 1).coerceIn(0, srcFrames - 1)
            val frac = srcPos - idx0
            for (c in 0 until channels) {
                val s0 = input[idx0 * channels + c].toDouble()
                val s1 = input[idx1 * channels + c].toDouble()
                out[f * channels + c] = (s0 + (s1 - s0) * frac).roundToInt().coerceIn(-32767, 32767).toShort()
            }
        }
        return out
    }

    fun encodeToM4a(pcm: PcmBuffer, outFile: File, bitrateBps: Int = 192_000) {
        require(pcm.samples.isNotEmpty()) { "Audio track is empty" }
        val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, pcm.sampleRate, pcm.channels).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, bitrateBps)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
        }
        var codec: MediaCodec? = null
        var muxer: MediaMuxer? = null
        var trackIdx = -1
        var muxerStarted = false
        val info = MediaCodec.BufferInfo()
        val totalSamples = pcm.samples.size
        var sampleCursor = 0
        var sawInputEos = false
        var sawOutputEos = false
        val samplesPerFrame = 1024 * pcm.channels

        try {
            codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC).apply {
                configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                start()
            }
            muxer = MediaMuxer(outFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            val m4aDeadlineMs = System.currentTimeMillis() + 120_000L
            while (!sawOutputEos && System.currentTimeMillis() < m4aDeadlineMs) {
                if (!sawInputEos) {
                    val inIdx = codec.dequeueInputBuffer(10_000)
                    if (inIdx >= 0) {
                        val inBuf = codec.getInputBuffer(inIdx) ?: continue
                        inBuf.clear()
                        if (sampleCursor >= totalSamples) {
                            codec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            sawInputEos = true
                        } else {
                            val maxSamplesThisChunk = min(samplesPerFrame, min(inBuf.remaining() / 2, totalSamples - sampleCursor))
                            inBuf.order(ByteOrder.LITTLE_ENDIAN)
                            for (i in 0 until maxSamplesThisChunk) {
                                inBuf.putShort(pcm.samples[sampleCursor + i])
                            }
                            val ptsUs = (sampleCursor.toLong() / pcm.channels) * 1_000_000L / pcm.sampleRate
                            codec.queueInputBuffer(inIdx, 0, maxSamplesThisChunk * 2, ptsUs, 0)
                            sampleCursor += maxSamplesThisChunk
                        }
                    }
                }
                val outIdx = codec.dequeueOutputBuffer(info, 10_000)
                if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    trackIdx = muxer.addTrack(codec.outputFormat)
                    muxer.start()
                    muxerStarted = true
                } else if (outIdx >= 0) {
                    val outBuf = codec.getOutputBuffer(outIdx)
                    if (outBuf != null && info.size > 0 && (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 && muxerStarted) {
                        outBuf.position(info.offset)
                        outBuf.limit(info.offset + info.size)
                        muxer.writeSampleData(trackIdx, outBuf, info)
                    }
                    codec.releaseOutputBuffer(outIdx, false)
                    if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        sawOutputEos = true
                    }
                }
            }
        } catch (e: Exception) {
            outFile.delete()
            throw e
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            if (muxerStarted) runCatching { muxer?.stop() }
            runCatching { muxer?.release() }
        }
    }

    /**
     * Removes low-frequency rumble (< 85Hz) and suppresses background hiss/hum using an
     * adaptive RMS noise gate with smooth attack/release.
     */
    fun removeBackgroundNoise(pcm: PcmBuffer): PcmBuffer {
        val ch = pcm.channels
        val sr = pcm.sampleRate.toDouble()
        val n = pcm.samples.size
        val out = ShortArray(n)

        // 1. First-order high-pass filter @ 85 Hz per channel
        val rc = 1.0 / (2.0 * PI * 85.0)
        val dt = 1.0 / sr
        val alpha = rc / (rc + dt)
        val prevIn = DoubleArray(ch)
        val prevOut = DoubleArray(ch)
        val hp = DoubleArray(n)
        for (i in 0 until n) {
            val c = i % ch
            val x = pcm.samples[i].toDouble() / 32768.0
            val y = alpha * (prevOut[c] + x - prevIn[c])
            prevIn[c] = x
            prevOut[c] = y
            hp[i] = y
        }

        // 2. Estimate noise floor from 25th percentile of 20ms frame RMS values
        val frameSamples = ((sr * 0.020).toInt() * ch).coerceAtLeast(ch * 16)
        val frameRmsList = mutableListOf<Double>()
        var pos = 0
        while (pos < n) {
            val end = min(n, pos + frameSamples)
            var sumSq = 0.0
            for (i in pos until end) sumSq += hp[i] * hp[i]
            val rms = sqrt(sumSq / (end - pos).coerceAtLeast(1))
            frameRmsList.add(rms)
            pos = end
        }
        val sortedRms = frameRmsList.sorted()
        val noiseFloor = if (sortedRms.isNotEmpty()) sortedRms[(sortedRms.size * 0.25).toInt().coerceIn(0, sortedRms.lastIndex)] else 0.01
        val threshold = (noiseFloor * 1.8).coerceIn(0.004, 0.08)

        // 3. Smooth gain envelope
        var envGain = 1.0
        pos = 0
        while (pos < n) {
            val end = min(n, pos + frameSamples)
            var sumSq = 0.0
            for (i in pos until end) sumSq += hp[i] * hp[i]
            val rms = sqrt(sumSq / (end - pos).coerceAtLeast(1))
            val targetGain = if (rms < threshold) 0.14 else 1.0
            for (i in pos until end) {
                envGain = envGain * 0.96 + targetGain * 0.04
                val v = (hp[i] * envGain * 32767.0).roundToInt().coerceIn(-32767, 32767)
                out[i] = v.toShort()
            }
            pos = end
        }
        return PcmBuffer(out, pcm.sampleRate, pcm.channels)
    }

    /**
     * Masters audio with a subtle 3-band EQ (warmth + clarity + air), RMS normalization
     * toward -14 dBFS, and a soft-knee tanh limiter.
     */
    fun masterAudio(pcm: PcmBuffer): PcmBuffer {
        val eq = applyThreeBandEq(pcm, lowGainDb = 2.0f, midGainDb = 2.2f, highGainDb = 1.5f)
        val n = eq.samples.size
        var sumSq = 0.0
        for (s in eq.samples) {
            val v = s.toDouble() / 32768.0
            sumSq += v * v
        }
        val rms = sqrt(sumSq / max(1, n)).coerceAtLeast(1e-5)
        val targetRms = 10.0.pow(-14.0 / 20.0) // -14 dBFS
        val makeupGain = (targetRms / rms).coerceIn(0.5, 4.0)

        val out = ShortArray(n)
        for (i in 0 until n) {
            val driven = (eq.samples[i].toDouble() / 32768.0) * makeupGain
            val limited = tanh(driven * 1.15) / tanh(1.15)
            out[i] = (limited * 32767.0).roundToInt().coerceIn(-32767, 32767).toShort()
        }
        return PcmBuffer(out, eq.sampleRate, eq.channels)
    }

    /**
     * Applies 3-band crossover EQ (Low < 250Hz, Mid 250Hz..4kHz, High > 4kHz) in pure Kotlin.
     */
    fun applyThreeBandEq(
        pcm: PcmBuffer,
        lowGainDb: Float,
        midGainDb: Float,
        highGainDb: Float
    ): PcmBuffer {
        val ch = pcm.channels
        val sr = pcm.sampleRate.toDouble()
        val lowGain = 10.0.pow(lowGainDb / 20.0)
        val midGain = 10.0.pow(midGainDb / 20.0)
        val highGain = 10.0.pow(highGainDb / 20.0)

        val dt = 1.0 / sr
        val rcLow = 1.0 / (2.0 * PI * 250.0)
        val aLow = dt / (rcLow + dt)
        val rcHigh = 1.0 / (2.0 * PI * 4000.0)
        val aHigh = dt / (rcHigh + dt)

        val lpLow = DoubleArray(ch)
        val lpHigh = DoubleArray(ch)
        val out = ShortArray(pcm.samples.size)

        for (i in pcm.samples.indices) {
            val c = i % ch
            val x = pcm.samples[i].toDouble() / 32768.0
            lpLow[c] += aLow * (x - lpLow[c])
            lpHigh[c] += aHigh * (x - lpHigh[c])

            val low = lpLow[c]
            val high = x - lpHigh[c]
            val mid = lpHigh[c] - low
            val mixed = tanh((low * lowGain + mid * midGain + high * highGain))
            out[i] = (mixed * 32767.0).roundToInt().coerceIn(-32767, 32767).toShort()
        }
        return PcmBuffer(out, pcm.sampleRate, pcm.channels)
    }

    fun analyzeSpectrum(pcm: PcmBuffer): SpectrumStats {
        val ch = pcm.channels
        val sr = pcm.sampleRate.toDouble()
        val dt = 1.0 / sr
        val aLow = dt / (1.0 / (2.0 * PI * 250.0) + dt)
        val aHigh = dt / (1.0 / (2.0 * PI * 4000.0) + dt)

        var lpLow = 0.0
        var lpHigh = 0.0
        var lowSum = 0.0
        var midSum = 0.0
        var highSum = 0.0
        var peak = 1e-6
        var totalSq = 0.0

        val step = max(1, ch)
        var count = 0
        var i = 0
        while (i < pcm.samples.size) {
            val x = pcm.samples[i].toDouble() / 32768.0
            lpLow += aLow * (x - lpLow)
            lpHigh += aHigh * (x - lpHigh)
            val low = lpLow
            val high = x - lpHigh
            val mid = lpHigh - low
            lowSum += low * low
            midSum += mid * mid
            highSum += high * high
            peak = max(peak, abs(x))
            totalSq += x * x
            count++
            i += step
        }

        val totalBand = (lowSum + midSum + highSum).coerceAtLeast(1e-9)
        val rms = sqrt(totalSq / max(1, count)).coerceAtLeast(1e-6)
        val peakDb = (20.0 * log10(peak)).toFloat().coerceIn(-60f, 0f)
        val rmsDb = (20.0 * log10(rms)).toFloat().coerceIn(-60f, 0f)

        val bars = MutableList(48) { 0f }
        val chunk = max(1, pcm.samples.size / 48)
        for (b in 0 until 48) {
            val start = b * chunk
            val end = min(pcm.samples.size, start + chunk)
            var bPeak = 0f
            for (k in start until end step max(1, (end - start) / 64)) {
                bPeak = max(bPeak, abs(pcm.samples[k].toFloat()) / 32768f)
            }
            bars[b] = bPeak.coerceIn(0.04f, 1f)
        }

        return SpectrumStats(
            lowBandEnergy = (lowSum / totalBand).toFloat().coerceIn(0f, 1f),
            midBandEnergy = (midSum / totalBand).toFloat().coerceIn(0f, 1f),
            highBandEnergy = (highSum / totalBand).toFloat().coerceIn(0f, 1f),
            peakDb = peakDb,
            rmsDb = rmsDb,
            waveformBars = bars
        )
    }

    /**
     * On-device heuristic AI music analyzer using spectral flatness, dynamic crest factor,
     * and quantized onset regularity.
     */
    fun analyzeAiMusic(pcm: PcmBuffer): AiMusicAnalysisResult {
        val spectrum = analyzeSpectrum(pcm)
        val frameSize = (pcm.sampleRate * 0.05 * pcm.channels).toInt().coerceAtLeast(512)
        val energies = mutableListOf<Double>()
        var zcrSum = 0.0
        var zcrFrames = 0
        var pos = 0
        while (pos + frameSize < pcm.samples.size) {
            var sumSq = 0.0
            var zc = 0
            for (i in pos until pos + frameSize - pcm.channels step pcm.channels) {
                val a = pcm.samples[i].toDouble()
                val b = pcm.samples[i + pcm.channels].toDouble()
                sumSq += (a / 32768.0).pow(2)
                if ((a >= 0 && b < 0) || (a < 0 && b >= 0)) zc++
            }
            energies.add(sqrt(sumSq / (frameSize / pcm.channels)))
            zcrSum += zc.toDouble() / (frameSize / pcm.channels)
            zcrFrames++
            pos += frameSize
        }

        val meanE = energies.average().takeIf { !it.isNaN() } ?: 0.1
        val stdE = sqrt(energies.map { (it - meanE).pow(2) }.average().takeIf { !it.isNaN() } ?: 0.0)
        val rhythmRegularity = (1.0 - (stdE / (meanE + 1e-6)).coerceIn(0.0, 1.0)).toFloat()

        // Band balance flatness (AI tracks often exhibit unusually uniform mid/high energy ratios)
        val bands = listOf(spectrum.lowBandEnergy, spectrum.midBandEnergy, spectrum.highBandEnergy)
            .map { it.toDouble().coerceAtLeast(1e-4) }
        val geoMean = (bands[0] * bands[1] * bands[2]).pow(1.0 / 3.0)
        val ariMean = bands.average()
        val spectralFlatness = (geoMean / ariMean).toFloat().coerceIn(0f, 1f)

        val dynamicRangeDb = (spectrum.peakDb - spectrum.rmsDb).coerceIn(0f, 30f)
        val harmonicStability = (1.0 - (zcrSum / max(1, zcrFrames)).coerceIn(0.0, 0.5) * 1.4).toFloat().coerceIn(0f, 1f)

        // Weighted heuristic score (0..100)
        val rawScore = (spectralFlatness * 40f) +
            (rhythmRegularity * 35f) +
            ((1f - (dynamicRangeDb / 22f).coerceIn(0f, 1f)) * 25f)
        val pct = rawScore.roundToInt().coerceIn(5, 95)

        val verdict = when {
            pct >= 68 -> "High Synthetic / AI-Like Uniformity"
            pct >= 42 -> "Mixed / Heavily Produced Audio"
            else -> "Likely Organic / Live Dynamics"
        }
        val summary = "On-device signal check: ${pct}% synthetic-uniformity index " +
            "(dynamic range ${"%.1f".format(dynamicRangeDb)} dB, spectral balance ${(spectralFlatness * 100).roundToInt()}%). " +
            "Note: this is an offline acoustic heuristic, not a watermark verifier."

        return AiMusicAnalysisResult(
            aiLikelihoodPercent = pct,
            verdict = verdict,
            spectralFlatness = spectralFlatness,
            rhythmRegularity = rhythmRegularity,
            dynamicRangeDb = dynamicRangeDb,
            harmonicStability = harmonicStability,
            summary = summary
        )
    }
}
