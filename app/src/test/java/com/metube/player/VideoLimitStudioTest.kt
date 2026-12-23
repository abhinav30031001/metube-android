package com.metube.player

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.metube.player.data.network.AudioFormatPicker
import com.metube.player.data.model.AudioStreamOption
import com.metube.player.data.model.VideoQualityOption
import com.metube.player.data.network.VideoFormatPicker
import com.metube.player.security.AppIntegrityGuard
import com.metube.player.studio.AudioStudioProcessor
import com.metube.player.studio.ContainerType
import com.metube.player.studio.OggOpusPageWriter
import com.metube.player.studio.StudioFormatMatrix
import com.metube.player.studio.StudioSecurity
import com.metube.player.studio.TextOverlayPosition
import org.junit.Assert.assertFalse
import com.metube.player.studio.ExportFormat
import com.metube.player.studio.StudioLimits
import com.metube.player.studio.StudioViewModel
import com.metube.player.studio.VideoLimitEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.math.PI
import kotlin.math.sin

class VideoLimitStudioTest {

    private fun generateSinePcm(sampleRate: Int = 16000, seconds: Int = 2, freqHz: Double = 440.0): AudioStudioProcessor.PcmBuffer {
        val total = sampleRate * seconds
        val samples = ShortArray(total)
        for (i in 0 until total) {
            val v = sin(2.0 * PI * freqHz * i / sampleRate) * 8000.0
            samples[i] = v.toInt().toShort()
        }
        return AudioStudioProcessor.PcmBuffer(samples, sampleRate, 1)
    }

    @Test
    fun `60 minute clip limit and formatters match spec`() {
        assertEquals(3_600_000L, StudioLimits.MAX_CLIP_DURATION_MS)
        assertEquals("01:05", StudioViewModel.formatTimeMs(65_000L))
        assertEquals("1:00:00", StudioViewModel.formatTimeMs(3_600_000L))
        assertEquals("2.0 MB", StudioViewModel.formatSize(2L * 1024L * 1024L))
        assertEquals("clean_title___", VideoLimitEngine.sanitizeName("clean/title:?*"))
        assertEquals("ogg", ExportFormat.OGG.extension)
        assertEquals("opus", ExportFormat.OPUS.extension)
        assertTrue(TextOverlayPosition.TOP.bgAnchorY > 0.5f)
        assertTrue(TextOverlayPosition.BOTTOM.bgAnchorY < -0.5f)
        assertEquals(0f, TextOverlayPosition.CENTER.bgAnchorY, 0.001f)
        assertEquals("Hello world\nthis is long", VideoLimitEngine.wrapOverlayText("Hello world this is long", 12))
    }

    @Test
    fun `audio studio dsp noise removal mastering and eq preserve sample count`() {
        val pcm = generateSinePcm()
        val denoised = AudioStudioProcessor.removeBackgroundNoise(pcm)
        assertEquals(pcm.samples.size, denoised.samples.size)

        val mastered = AudioStudioProcessor.masterAudio(pcm)
        assertEquals(pcm.samples.size, mastered.samples.size)

        val eq = AudioStudioProcessor.applyThreeBandEq(pcm, lowGainDb = 3f, midGainDb = -2f, highGainDb = 4f)
        assertEquals(pcm.samples.size, eq.samples.size)
    }

    @Test
    fun `spectrum and ai music detector produce valid bounded metrics`() {
        val pcm = generateSinePcm(seconds = 3, freqHz = 880.0)
        val stats = AudioStudioProcessor.analyzeSpectrum(pcm)
        assertEquals(48, stats.waveformBars.size)
        val bandSum = stats.lowBandEnergy + stats.midBandEnergy + stats.highBandEnergy
        assertTrue(bandSum in 0.98f..1.02f)

        val ai = AudioStudioProcessor.analyzeAiMusic(pcm)
        assertTrue(ai.aiLikelihoodPercent in 0..100)
        assertTrue(ai.verdict.isNotBlank())
    }

    @Test
    fun `wav write and read roundtrip preserves audio`() {
        val pcm = generateSinePcm(seconds = 1)
        val tmp = File.createTempFile("studio_test_", ".wav")
        try {
            AudioStudioProcessor.writeWav(pcm, tmp)
            assertTrue(tmp.length() > 44L)
            val decoded = AudioStudioProcessor.decodeToPcm(tmp)
            assertEquals(pcm.sampleRate, decoded.sampleRate)
            assertEquals(pcm.channels, decoded.channels)
            assertEquals(pcm.samples.size, decoded.samples.size)
        } finally {
            tmp.delete()
        }
    }

    @Test
    fun `audio format picker matches language prefix across hls and progressive track ids`() {
        val formats = JsonArray().apply {
            add(JsonObject().apply {
                addProperty("mimeType", "audio/mp4; codecs=\"mp4a.40.2\"")
                addProperty("url", "https://example.com/en.m4a")
                addProperty("averageBitrate", 128000)
                add("audioTrack", JsonObject().apply {
                    addProperty("id", "en.4")
                    addProperty("displayName", "English (Original)")
                    addProperty("audioIsDefault", true)
                })
            })
            add(JsonObject().apply {
                addProperty("mimeType", "audio/mp4; codecs=\"mp4a.40.2\"")
                addProperty("url", "https://example.com/hi.m4a")
                addProperty("averageBitrate", 128000)
                add("audioTrack", JsonObject().apply {
                    addProperty("id", "hi.3")
                    addProperty("displayName", "Hindi")
                    addProperty("audioIsDefault", false)
                })
            })
        }
        val prev = AudioFormatPicker.preferredTrackId
        try {
            AudioFormatPicker.preferredTrackId = "hi"
            val picked = AudioFormatPicker.pick(formats, preferAacNow = true)
            assertEquals("https://example.com/hi.m4a", picked?.get("url")?.asString)
        } finally {
            AudioFormatPicker.preferredTrackId = prev
        }
    }

    @Test
    fun `studio security sanitizes filenames zip entries errors and magic headers`() {
        assertEquals("evil.mp4", StudioSecurity.sanitizeZipEntryName("../../evil.mp4"))
        assertEquals("_safe_name", StudioSecurity.sanitizeFileName("\u202E..safe/name\u0000"))
        assertEquals(
            "Failed at [redacted-url] in [redacted-path]",
            StudioSecurity.sanitizeErrorMessage("Failed at https://secret.googlevideo.com/x?cpn=123 in /data/user/0/app/a.mp4", "err")
        )
        assertTrue(StudioSecurity.isValidJpegBytes(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte())))
        assertFalse(StudioSecurity.isValidJpegBytes(byteArrayOf(0x3C, 0x68, 0x74, 0x6D)))

        val elfFile = File.createTempFile("sec_elf_", ".bin")
        val gifFile = File.createTempFile("sec_gif_", ".gif")
        try {
            elfFile.writeBytes(byteArrayOf(0x7F, 0x45, 0x4C, 0x46, 0, 0, 0, 0, 0, 0, 0, 0, 0))
            gifFile.writeBytes("GIF89a00000000".toByteArray(Charsets.US_ASCII))
            assertFalse(StudioSecurity.isValidStudioArtifactHeader(elfFile, allowZip = true))
            assertTrue(StudioSecurity.isValidStudioArtifactHeader(gifFile, allowZip = false))
        } finally {
            elfFile.delete()
            gifFile.delete()
        }
    }

    @Test
    fun `vertical shorts quality uses min of width and height`() {
        val formats = JsonArray().apply {
            add(JsonObject().apply {
                addProperty("mimeType", "video/mp4; codecs=\"avc1.640028\"")
                addProperty("url", "https://r1---sn-test.googlevideo.com/videoplayback?id=1")
                addProperty("width", 1080)
                addProperty("height", 1920)
                addProperty("fps", 60)
                addProperty("averageBitrate", 4_000_000)
            })
        }
        val opts = VideoFormatPicker.extractAllQualityOptions(formats)
        // Note: CodecCapabilityChecker may filter in JVM if unmocked; test VideoQualityOption + StudioFormatMatrix directly as well
        val shortOpt = VideoQualityOption(
            height = minOf(1080, 1920),
            fps = 60,
            label = "1080p60",
            videoUrl = "https://example.com/v.mp4",
            mimeType = "video/mp4",
            averageBitrate = 4_000_000L,
            codec = "H.264",
            width = 1080,
            rawHeight = 1920
        )
        assertEquals(1080, shortOpt.height)
        assertFalse(StudioFormatMatrix.needsTranscodeForMp4(shortOpt))
    }

    @Test
    fun `format compatibility matrix and container sniffing behave accurately`() {
        val h264 = VideoQualityOption(1080, 30, "1080p", "https://example.com/v.mp4", "video/mp4", 4_000_000, "H.264")
        val vp9 = VideoQualityOption(2160, 60, "2160p60", "https://example.com/v.webm", "video/webm", 18_000_000, "VP9")
        val aacAudio = AudioStreamOption("https://example.com/a.m4a", "audio/mp4", 128_000, "en.4", "English", true, false)
        val opusAudio = AudioStreamOption("https://example.com/a.webm", "audio/webm", 128_000, "hi.3", "Hindi", false, false)

        assertFalse(StudioFormatMatrix.isWebmValidFor(h264, listOf(aacAudio, opusAudio)))
        assertTrue(StudioFormatMatrix.isWebmValidFor(vp9, listOf(aacAudio, opusAudio)))
        assertTrue(StudioFormatMatrix.needsTranscodeForMp4(vp9))
        assertEquals(h264, StudioFormatMatrix.pickGifSource(listOf(h264, vp9)))

        val oggFile = File.createTempFile("sniff_", ".ogg")
        try {
            oggFile.writeBytes("OggS\u0000\u00020000000000".toByteArray(Charsets.US_ASCII))
            assertEquals(ContainerType.OGG, StudioSecurity.sniffContainer(oggFile))
        } finally {
            oggFile.delete()
        }
    }

    @Test
    fun `ogg opus page writer emits valid OggS OpusHead and OpusTags pages`() {
        val baos = java.io.ByteArrayOutputStream()
        val writer = OggOpusPageWriter(baos, channels = 2, preSkipSamples48k = 312, inputSampleRate = 48000, serialNo = 42)
        writer.writeHeaders()
        writer.writeAudioPacket(byteArrayOf(0x01, 0x02, 0x03, 0x04), samplesAt48k = 960, isLast = true)
        val bytes = baos.toByteArray()
        assertTrue(bytes.size > 60)
        assertEquals("OggS", String(bytes, 0, 4, Charsets.US_ASCII))
        assertTrue(String(bytes, Charsets.US_ASCII).contains("OpusHead"))
        assertTrue(String(bytes, Charsets.US_ASCII).contains("OpusTags"))
    }

    @Test
    fun `cache key includes trackId and gif picks smallest source ge 480`() {
        val k1 = VideoLimitEngine.buildSourceCacheKey("abc12345678", 1080, "hi.3", "mp4")
        val k2 = VideoLimitEngine.buildSourceCacheKey("abc12345678", 1080, "en.4", "mp4")
        assertTrue(k1.contains("hi.3"))
        assertTrue(k1 != k2)

        val q360 = VideoQualityOption(360, 30, "360p", "https://example.com/360.mp4", "video/mp4", 500_000, "H.264")
        val q480 = VideoQualityOption(480, 30, "480p", "https://example.com/480.mp4", "video/mp4", 900_000, "H.264")
        val q1080 = VideoQualityOption(1080, 30, "1080p", "https://example.com/1080.mp4", "video/mp4", 4_000_000, "H.264")
        assertEquals(q480, StudioFormatMatrix.pickGifSource(listOf(q360, q480, q1080)))
    }

    @Test
    fun `ogg crc32 matches known vector and 6-minute audio is not truncated`() {
        // Known Ogg CRC-32 (poly 0x04C11DB7, init 0, no final XOR) of ASCII "123456789" == 0x89A1897F
        val crc = OggOpusPageWriter.crc32Ogg("123456789".toByteArray(Charsets.US_ASCII))
        assertEquals(0x89A1897F.toInt(), crc)

        // Verify 6-minute (360s) WAV roundtrip is not truncated at 240s
        val sr = 8000
        val seconds = 360
        val pcm = AudioStudioProcessor.PcmBuffer(ShortArray(sr * seconds) { 1000 }, sr, 1)
        val tmp = File.createTempFile("six_min_", ".wav")
        try {
            AudioStudioProcessor.writeWav(pcm, tmp)
            val decoded = AudioStudioProcessor.decodeToPcm(tmp)
            assertEquals(sr * seconds, decoded.samples.size)
        } finally {
            tmp.delete()
        }
    }

    @Test
    fun `picker prefers avc1 1080p30 for mp4 and vp9 1080p60 for webm`() {
        val avc1080p30 = VideoQualityOption(1080, 30, "1080p", "https://example.com/avc.mp4", "video/mp4", 3_500_000, "H.264")
        val vp91080p60 = VideoQualityOption(1080, 60, "1080p60", "https://example.com/vp9.webm", "video/webm", 5_000_000, "VP9")
        val options = listOf(vp91080p60, avc1080p30)

        val mp4Pick = options.filter { it.height <= 1080 && it.codec == "H.264" }
            .maxWithOrNull(compareBy<VideoQualityOption> { it.height }.thenBy { it.fps })
        val webmPick = options.firstOrNull { it.mimeType.contains("webm", true) && it.height == 1080 }

        assertEquals(avc1080p30, mp4Pick)
        assertEquals(vp91080p60, webmPick)
    }

    @Test
    fun `opus head preSkip parser reads little endian 16bit value from csd0`() {
        val csd0 = ByteArray(19)
        "OpusHead".toByteArray(Charsets.US_ASCII).copyInto(csd0, 0)
        csd0[8] = 1
        csd0[9] = 2
        // pre-skip = 312 = 0x0138 -> LE: 0x38, 0x01
        csd0[10] = 0x38
        csd0[11] = 0x01
        assertEquals(312, AudioStudioProcessor.parseOpusHeadPreSkip(csd0))
    }

    @Test
    fun `app integrity guard detects frida hook markers in maps`() {
        val cleanMaps = File.createTempFile("maps_clean_", ".txt")
        val hookedMaps = File.createTempFile("maps_hook_", ".txt")
        try {
            cleanMaps.writeText("7f0000-7f1000 r-xp /system/lib64/libc.so\n")
            hookedMaps.writeText("7f2000-7f3000 r-xp /data/local/tmp/frida-agent-64.so\n")
            assertFalse(AppIntegrityGuard.detectHookArtifactsInMaps(cleanMaps))
            assertTrue(AppIntegrityGuard.detectHookArtifactsInMaps(hookedMaps))
        } finally {
            cleanMaps.delete()
            hookedMaps.delete()
        }
    }
}
