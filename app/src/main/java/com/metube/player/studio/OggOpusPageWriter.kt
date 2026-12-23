package com.metube.player.studio

import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.min

/**
 * Pure-Kotlin RFC 7845 Ogg/Opus page writer (works on API 26+ including below API 29).
 * Enables direct, lossless remuxing of Opus packets into .ogg / .opus without any AAC re-encode.
 */
class OggOpusPageWriter(
    private val out: OutputStream,
    private val channels: Int = 2,
    private val preSkipSamples48k: Int = 312,
    private val inputSampleRate: Int = 48000,
    private val serialNo: Int = nextSerialNo()
) {
    private var pageSeq = 0
    private var granulePos = 0L

    companion object {
        private val SERIAL_COUNTER = java.util.concurrent.atomic.AtomicInteger((System.currentTimeMillis() and 0x7FFFFFFFL).toInt())
        private fun nextSerialNo(): Int = SERIAL_COUNTER.incrementAndGet() and 0x7FFFFFFF

        private val CRC_TABLE = IntArray(256) { i ->
            var r = i shl 24
            for (j in 0 until 8) {
                r = if ((r and 0x80000000.toInt()) != 0) (r shl 1) xor 0x04C11DB7 else (r shl 1)
            }
            r
        }

        fun crc32Ogg(data: ByteArray, offset: Int = 0, length: Int = data.size - offset): Int {
            var crc = 0
            for (i in offset until offset + length) {
                val idx = ((crc ushr 24) xor (data[i].toInt() and 0xFF)) and 0xFF
                crc = (crc shl 8) xor CRC_TABLE[idx]
            }
            return crc
        }
    }

    fun writeHeaders(vendor: String = "MeTube-VideoLimit") {
        // 1. OpusHead (BOS page)
        val head = ByteBuffer.allocate(19).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("OpusHead".toByteArray(Charsets.US_ASCII))
            put(1.toByte()) // version
            put(channels.coerceIn(1, 2).toByte())
            putShort(preSkipSamples48k.coerceIn(0, 65535).toShort())
            putInt(inputSampleRate)
            putShort(0.toShort()) // output gain
            put(0.toByte()) // mapping family 0
        }.array()
        writePage(headerType = 0x02, granule = 0L, packets = listOf(head))

        // 2. OpusTags
        val vendorBytes = vendor.toByteArray(Charsets.UTF_8)
        val tags = ByteBuffer.allocate(16 + vendorBytes.size).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("OpusTags".toByteArray(Charsets.US_ASCII))
            putInt(vendorBytes.size)
            put(vendorBytes)
            putInt(0) // user comment list length
        }.array()
        writePage(headerType = 0x00, granule = 0L, packets = listOf(tags))
    }

    /**
     * Writes an Opus audio packet with its 48kHz sample count (typically 960 samples for 20ms).
     */
    fun writeAudioPacket(packet: ByteArray, samplesAt48k: Int = 960, isLast: Boolean = false) {
        granulePos += samplesAt48k.coerceAtLeast(1)
        val flag = if (isLast) 0x04 else 0x00
        writePage(headerType = flag, granule = granulePos, packets = listOf(packet))
    }

    private fun writePage(headerType: Int, granule: Long, packets: List<ByteArray>) {
        val segTable = ByteArrayOutputStream()
        val body = ByteArrayOutputStream()
        for (pkt in packets) {
            body.write(pkt)
            var rem = pkt.size
            while (rem >= 255) {
                segTable.write(255)
                rem -= 255
            }
            segTable.write(rem)
        }
        val allSegs = segTable.toByteArray()
        val allBody = body.toByteArray()
        if (allSegs.size <= 255) {
            writeSinglePage(headerType, granule, allSegs, allBody)
            return
        }
        // Split oversized lacing table across continuation pages (<= 255 segments each)
        var segOff = 0
        var bodyOff = 0
        var first = true
        while (segOff < allSegs.size) {
            val count = minOf(255, allSegs.size - segOff)
            val subSegs = allSegs.copyOfRange(segOff, segOff + count)
            val subBodyLen = subSegs.sumOf { it.toInt() and 0xFF }
            val subBody = allBody.copyOfRange(bodyOff, minOf(allBody.size, bodyOff + subBodyLen))
            val isLastSub = (segOff + count >= allSegs.size)
            val subType = when {
                first -> headerType and 0xFB // clear EOS on non-final split if needed
                else -> 0x01 // continuation flag only (never repeat BOS 0x02)
            }.let { if (isLastSub) (it or (headerType and 0x04)) else (it and 0xFB) }
            writeSinglePage(subType, if (isLastSub) granule else -1L, subSegs, subBody)
            segOff += count
            bodyOff += subBodyLen
            first = false
        }
    }

    private fun writeSinglePage(headerType: Int, granule: Long, segBytes: ByteArray, bodyBytes: ByteArray) {
        val pageSize = 27 + segBytes.size + bodyBytes.size
        val page = ByteArray(pageSize)
        val bb = ByteBuffer.wrap(page).order(ByteOrder.LITTLE_ENDIAN)
        bb.put("OggS".toByteArray(Charsets.US_ASCII))
        bb.put(0.toByte()) // stream structure version
        bb.put(headerType.toByte())
        bb.putLong(granule)
        bb.putInt(serialNo)
        bb.putInt(pageSeq++)
        bb.putInt(0) // CRC placeholder at offset 22
        bb.put(segBytes.size.toByte())
        bb.put(segBytes)
        bb.put(bodyBytes)

        val crc = crc32Ogg(page)
        ByteBuffer.wrap(page, 22, 4).order(ByteOrder.LITTLE_ENDIAN).putInt(crc)
        out.write(page)
    }
}
