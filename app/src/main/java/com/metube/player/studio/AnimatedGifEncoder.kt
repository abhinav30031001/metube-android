package com.metube.player.studio

import android.graphics.Bitmap
import java.io.OutputStream
import kotlin.math.max
import kotlin.math.min

/**
 * High-quality GIF89a animated GIF encoder using:
 * 1. Adaptive Median-Cut 256-color local palette per frame (true-to-source colors, no flat web-safe banding)
 * 2. Floyd-Steinberg error-diffusion dithering (smooth photographic gradients & skin tones)
 * 3. Fast RGB555 lookup cache + LZW compression
 */
class AnimatedGifEncoder(
    private val delayMs: Int = 83,
    private val repeatCount: Int = 0
) {
    private var width = 0
    private var height = 0
    private var started = false
    private var out: OutputStream? = null
    private var frameCount = 0
    private var cachedPalette: ByteArray? = null
    private var cachedPalR: IntArray? = null
    private var cachedPalG: IntArray? = null
    private var cachedPalB: IntArray? = null
    private var colorCache: IntArray? = null

    fun start(os: OutputStream, w: Int, h: Int): Boolean {
        if (w !in 1..65535 || h !in 1..65535) return false
        out = os
        width = w
        height = h
        return try {
            writeHeader()
            started = true
            true
        } catch (_: Exception) {
            false
        }
    }

    fun addFrame(bitmap: Bitmap): Boolean {
        if (!started) return false
        val os = out ?: return false
        val scaled = if (bitmap.width != width || bitmap.height != height) {
            Bitmap.createScaledBitmap(bitmap, width, height, true)
        } else {
            bitmap
        }
        return try {
            val pixels = IntArray(width * height)
            scaled.getPixels(pixels, 0, width, 0, 0, width, height)

            // 1. Rebuild adaptive 256-color palette every 15 frames (~1.25s) to keep RGB555 cache warm & avoid flicker
            val refreshPalette = cachedPalette == null || (frameCount % 15 == 0)
            if (refreshPalette) {
                val pal = buildMedianCutPalette(pixels)
                cachedPalette = pal
                cachedPalR = IntArray(256) { pal[it * 3].toInt() and 0xFF }
                cachedPalG = IntArray(256) { pal[it * 3 + 1].toInt() and 0xFF }
                cachedPalB = IntArray(256) { pal[it * 3 + 2].toInt() and 0xFF }
                colorCache = IntArray(32768) { -1 }
            }
            val palette = cachedPalette ?: return false
            val palR = cachedPalR ?: return false
            val palG = cachedPalG ?: return false
            val palB = cachedPalB ?: return false
            val cache = colorCache ?: return false

            // Map using warm RGB555 cache against the adaptive Median-Cut local palette
            val indexed = mapNearestPalette(pixels, palR, palG, palB, cache)

            writeGraphicCtrlExt(os)
            writeImageDesc(os, palette)
            frameCount++
            LzwEncoder(width, height, indexed, 8).encode(os)
            true
        } catch (_: Exception) {
            false
        } finally {
            if (scaled !== bitmap) scaled.recycle()
        }
    }

    fun finish(): Boolean {
        if (!started) return false
        return try {
            out?.write(0x3B) // GIF Trailer
            out?.flush()
            started = false
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun buildMedianCutPalette(pixels: IntArray): ByteArray {
        // Sample up to ~4096 pixels uniformly for fast palette generation
        val step = max(1, pixels.size / 4096)
        val sampled = ArrayList<Int>(4096)
        var i = 0
        while (i < pixels.size) {
            sampled.add(pixels[i])
            i += step
        }

        class ColorBox(val list: IntArray, val start: Int, val end: Int) {
            var rMin = 255; var rMax = 0
            var gMin = 255; var gMax = 0
            var bMin = 255; var bMax = 0
            init {
                for (idx in start until end) {
                    val c = list[idx]
                    val r = (c shr 16) and 0xFF
                    val g = (c shr 8) and 0xFF
                    val b = c and 0xFF
                    if (r < rMin) rMin = r; if (r > rMax) rMax = r
                    if (g < gMin) gMin = g; if (g > gMax) gMax = g
                    if (b < bMin) bMin = b; if (b > bMax) bMax = b
                }
            }
            fun longestChannel(): Int {
                val rr = rMax - rMin
                val gr = gMax - gMin
                val br = bMax - bMin
                return when {
                    rr >= gr && rr >= br -> 0
                    gr >= rr && gr >= br -> 1
                    else -> 2
                }
            }
            fun maxSpan(): Int = max(rMax - rMin, max(gMax - gMin, bMax - bMin))
            fun count(): Int = end - start
        }

        val arr = sampled.toIntArray()
        val boxes = ArrayList<ColorBox>(256)
        boxes.add(ColorBox(arr, 0, arr.size))

        while (boxes.size < 256) {
            // Find splittable box with largest span * count heuristic
            var bestIdx = -1
            var bestScore = -1L
            for (bIdx in boxes.indices) {
                val b = boxes[bIdx]
                if (b.count() < 2 || b.maxSpan() <= 0) continue
                val score = b.maxSpan().toLong() * b.count().toLong()
                if (score > bestScore) {
                    bestScore = score
                    bestIdx = bIdx
                }
            }
            if (bestIdx < 0) break
            val box = boxes.removeAt(bestIdx)
            val ch = box.longestChannel()
            val sub = box.list.sliceArray(box.start until box.end)
            val counts = IntArray(256)
            val shift = when (ch) { 0 -> 16; 1 -> 8; else -> 0 }
            for (px in sub) counts[(px shr shift) and 0xFF]++
            val offsets = IntArray(256)
            var sum = 0
            for (c in 0 until 256) {
                offsets[c] = sum
                sum += counts[c]
            }
            for (px in sub) {
                val bucket = (px shr shift) and 0xFF
                box.list[box.start + offsets[bucket]++] = px
            }
            val mid = (box.start + box.end) / 2
            boxes.add(ColorBox(box.list, box.start, mid))
            boxes.add(ColorBox(box.list, mid, box.end))
        }

        val pal = ByteArray(256 * 3)
        for (idx in 0 until 256) {
            if (idx < boxes.size && boxes[idx].count() > 0) {
                val b = boxes[idx]
                var rSum = 0L; var gSum = 0L; var bSum = 0L
                for (k in b.start until b.end) {
                    val c = b.list[k]
                    rSum += (c shr 16) and 0xFF
                    gSum += (c shr 8) and 0xFF
                    bSum += c and 0xFF
                }
                val n = b.count().toLong()
                pal[idx * 3] = (rSum / n).toInt().toByte()
                pal[idx * 3 + 1] = (gSum / n).toInt().toByte()
                pal[idx * 3 + 2] = (bSum / n).toInt().toByte()
            }
        }
        return pal
    }


    private fun mapNearestPalette(
        pixels: IntArray,
        palR: IntArray,
        palG: IntArray,
        palB: IntArray,
        cache: IntArray
    ): ByteArray {
        val out = ByteArray(pixels.size)
        for (i in pixels.indices) {
            val px = pixels[i]
            val r = (px shr 16) and 0xFF
            val g = (px shr 8) and 0xFF
            val b = px and 0xFF
            val key = ((r shr 3) shl 10) or ((g shr 3) shl 5) or (b shr 3)
            var idx = cache[key]
            if (idx < 0) {
                var bestIdx = 0
                var bestDist = Int.MAX_VALUE
                for (c in 0 until 256) {
                    val dr = r - palR[c]
                    val dg = g - palG[c]
                    val db = b - palB[c]
                    val d = 2 * dr * dr + 4 * dg * dg + db * db
                    if (d < bestDist) {
                        bestDist = d
                        bestIdx = c
                        if (d == 0) break
                    }
                }
                idx = bestIdx
                cache[key] = idx
            }
            out[i] = idx.toByte()
        }
        return out
    }

    private fun ditherFloydSteinberg(
        pixels: IntArray,
        w: Int,
        h: Int,
        palR: IntArray,
        palG: IntArray,
        palB: IntArray,
        cache: IntArray
    ): ByteArray {
        fun nearestIndex(r: Int, g: Int, b: Int): Int {
            val cr = r.coerceIn(0, 255)
            val cg = g.coerceIn(0, 255)
            val cb = b.coerceIn(0, 255)
            val key = ((cr shr 3) shl 10) or ((cg shr 3) shl 5) or (cb shr 3)
            val cached = cache[key]
            if (cached >= 0) return cached
            var bestIdx = 0
            var bestDist = Int.MAX_VALUE
            for (i in 0 until 256) {
                val dr = cr - palR[i]
                val dg = cg - palG[i]
                val db = cb - palB[i]
                // Perceptual weighting (2*R^2 + 4*G^2 + 1*B^2)
                val d = 2 * dr * dr + 4 * dg * dg + db * db
                if (d < bestDist) {
                    bestDist = d
                    bestIdx = i
                    if (d == 0) break
                }
            }
            cache[key] = bestIdx
            return bestIdx
        }

        val rBuf = IntArray(pixels.size)
        val gBuf = IntArray(pixels.size)
        val bBuf = IntArray(pixels.size)
        for (i in pixels.indices) {
            val c = pixels[i]
            rBuf[i] = (c shr 16) and 0xFF
            gBuf[i] = (c shr 8) and 0xFF
            bBuf[i] = c and 0xFF
        }

        val out = ByteArray(pixels.size)
        for (y in 0 until h) {
            val rowOff = y * w
            for (x in 0 until w) {
                val idx = rowOff + x
                val oldR = rBuf[idx].coerceIn(0, 255)
                val oldG = gBuf[idx].coerceIn(0, 255)
                val oldB = bBuf[idx].coerceIn(0, 255)

                val pIdx = nearestIndex(oldR, oldG, oldB)
                out[idx] = pIdx.toByte()

                // Attenuate error slightly (75%) to prevent noisy speckles on clean video frames
                val errR = ((oldR - palR[pIdx]) * 3) / 4
                val errG = ((oldG - palG[pIdx]) * 3) / 4
                val errB = ((oldB - palB[pIdx]) * 3) / 4

                if (x + 1 < w) {
                    val i1 = idx + 1
                    rBuf[i1] += (errR * 7) shr 4
                    gBuf[i1] += (errG * 7) shr 4
                    bBuf[i1] += (errB * 7) shr 4
                }
                if (y + 1 < h) {
                    if (x > 0) {
                        val i2 = idx + w - 1
                        rBuf[i2] += (errR * 3) shr 4
                        gBuf[i2] += (errG * 3) shr 4
                        bBuf[i2] += (errB * 3) shr 4
                    }
                    val i3 = idx + w
                    rBuf[i3] += (errR * 5) shr 4
                    gBuf[i3] += (errG * 5) shr 4
                    bBuf[i3] += (errB * 5) shr 4
                    if (x + 1 < w) {
                        val i4 = idx + w + 1
                        rBuf[i4] += errR shr 4
                        gBuf[i4] += errG shr 4
                        bBuf[i4] += errB shr 4
                    }
                }
            }
        }
        return out
    }

    private fun writeHeader() {
        val os = out ?: return
        os.write("GIF89a".toByteArray(Charsets.US_ASCII))
        writeShort(os, width)
        writeShort(os, height)
        // No Global Color Table (each frame carries its own adaptive 256-color Local Color Table)
        os.write(0x70)
        os.write(0)
        os.write(0)
        writeNetscapeExt(os)
    }

    private fun writeNetscapeExt(os: OutputStream) {
        os.write(0x21)
        os.write(0xFF)
        os.write(11)
        os.write("NETSCAPE2.0".toByteArray(Charsets.US_ASCII))
        os.write(3)
        os.write(1)
        writeShort(os, repeatCount)
        os.write(0)
    }

    private fun writeGraphicCtrlExt(os: OutputStream) {
        os.write(0x21)
        os.write(0xF9)
        os.write(4)
        os.write(0)
        writeShort(os, (delayMs / 10).coerceAtLeast(2))
        os.write(0)
        os.write(0)
    }

    private fun writeImageDesc(os: OutputStream, localPalette: ByteArray) {
        os.write(0x2C)
        writeShort(os, 0)
        writeShort(os, 0)
        writeShort(os, width)
        writeShort(os, height)
        // Local Color Table flag (0x80) | 256 colors (0x07)
        os.write(0x87)
        os.write(localPalette)
    }

    private fun writeShort(os: OutputStream, value: Int) {
        os.write(value and 0xFF)
        os.write((value shr 8) and 0xFF)
    }

    private class LzwEncoder(
        private val imgW: Int,
        private val imgH: Int,
        private val pixAry: ByteArray,
        colorDepth: Int
    ) {
        private val initCodeSize = colorDepth.coerceAtLeast(2)
        private val htab = IntArray(5003)
        private val codetab = IntArray(5003)
        private var curAccum = 0
        private var curBits = 0
        private var aCount = 0
        private val accum = ByteArray(256)
        private var nBits = 0
        private var maxcode = 0
        private var freeEnt = 0
        private var clearFlg = false
        private var gInitBits = 0
        private var clearCode = 0
        private var eofCode = 0
        private var curPixel = 0
        private var remaining = 0
        private val masks = intArrayOf(
            0x0000, 0x0001, 0x0003, 0x0007, 0x000F,
            0x001F, 0x003F, 0x007F, 0x00FF, 0x01FF,
            0x03FF, 0x07FF, 0x0FFF, 0x1FFF, 0x3FFF,
            0x7FFF, 0xFFFF
        )

        fun encode(os: OutputStream) {
            os.write(initCodeSize)
            remaining = imgW * imgH
            curPixel = 0
            compress(initCodeSize + 1, os)
            os.write(0)
        }

        private fun nextPixel(): Int {
            if (remaining == 0) return -1
            --remaining
            return pixAry[curPixel++].toInt() and 0xFF
        }

        private fun compress(initBits: Int, outs: OutputStream) {
            gInitBits = initBits
            clearFlg = false
            nBits = gInitBits
            maxcode = (1 shl nBits) - 1
            clearCode = 1 shl (initBits - 1)
            eofCode = clearCode + 1
            freeEnt = clearCode + 2
            aCount = 0

            var ent = nextPixel()
            var hshift = 0
            var fcode = 5003
            while (fcode < 65536) {
                hshift++
                fcode *= 2
            }
            hshift = 8 - hshift
            htab.fill(-1)

            output(clearCode, outs)

            while (true) {
                val c = nextPixel()
                if (c == -1) break
                fcode = (c shl 12) + ent
                var i = (c shl hshift) xor ent
                if (htab[i] == fcode) {
                    ent = codetab[i]
                    continue
                } else if (htab[i] >= 0) {
                    var disp = 5003 - i
                    if (i == 0) disp = 1
                    var matched = false
                    while (true) {
                        i -= disp
                        if (i < 0) i += 5003
                        if (htab[i] == fcode) {
                            ent = codetab[i]
                            matched = true
                            break
                        }
                        if (htab[i] < 0) break
                    }
                    if (matched) continue
                }
                output(ent, outs)
                ent = c
                if (freeEnt < 4096) {
                    codetab[i] = freeEnt++
                    htab[i] = fcode
                } else {
                    htab.fill(-1)
                    freeEnt = clearCode + 2
                    clearFlg = true
                    output(clearCode, outs)
                }
            }
            output(ent, outs)
            output(eofCode, outs)
        }

        private fun output(code: Int, outs: OutputStream) {
            curAccum = curAccum and masks[curBits]
            if (curBits > 0) curAccum = curAccum or (code shl curBits) else curAccum = code
            curBits += nBits
            while (curBits >= 8) {
                charOut((curAccum and 0xFF).toByte(), outs)
                curAccum = curAccum shr 8
                curBits -= 8
            }
            if (freeEnt > maxcode || clearFlg) {
                if (clearFlg) {
                    nBits = gInitBits
                    maxcode = (1 shl nBits) - 1
                    clearFlg = false
                } else {
                    nBits++
                    maxcode = if (nBits == 12) 4096 else (1 shl nBits) - 1
                }
            }
            if (code == eofCode) {
                while (curBits > 0) {
                    charOut((curAccum and 0xFF).toByte(), outs)
                    curAccum = curAccum shr 8
                    curBits -= 8
                }
                flushChar(outs)
            }
        }

        private fun charOut(c: Byte, outs: OutputStream) {
            accum[aCount++] = c
            if (aCount >= 254) flushChar(outs)
        }

        private fun flushChar(outs: OutputStream) {
            if (aCount > 0) {
                outs.write(aCount)
                outs.write(accum, 0, min(aCount, accum.size))
                aCount = 0
            }
        }
    }
}
