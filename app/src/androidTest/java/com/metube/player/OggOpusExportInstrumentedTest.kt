package com.metube.player

import android.media.MediaMetadataRetriever
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.metube.player.studio.AudioStudioProcessor
import com.metube.player.studio.ContainerType
import com.metube.player.studio.StudioSecurity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import kotlin.math.PI
import kotlin.math.sin

/**
 * Instrumented test verifying that a 6-minute (360s) AAC -> OGG/Opus export via
 * AudioStudioProcessor.streamToOggOpus is NOT truncated and produces a valid ~6:00 OGG file.
 */
@RunWith(AndroidJUnit4::class)
class OggOpusExportInstrumentedTest {

    @Test
    fun sixMinuteAacToOggOpusExportIsNotTruncated() {
        assumeTrue("Device lacks Opus encoder", AudioStudioProcessor.hasOpusEncoder())

        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val cache = ctx.cacheDir
        val m4aFile = File(cache, "test_6min_src.m4a")
        val oggFile = File(cache, "test_6min_out.ogg")

        try {
            val sr = 16000
            val seconds = 360
            val samples = ShortArray(sr * seconds) { i ->
                (sin(2.0 * PI * 440.0 * i / sr) * 6000.0).toInt().toShort()
            }
            AudioStudioProcessor.encodeToM4a(AudioStudioProcessor.PcmBuffer(samples, sr, 1), m4aFile)
            assertTrue(m4aFile.exists() && m4aFile.length() > 10_000L)

            val ok = AudioStudioProcessor.streamToOggOpus(m4aFile, oggFile)
            assertTrue("streamToOggOpus failed", ok)
            assertEquals(ContainerType.OGG, StudioSecurity.sniffContainer(oggFile))

            val mmr = MediaMetadataRetriever()
            try {
                mmr.setDataSource(oggFile.absolutePath)
                val durMs = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
                assertTrue("Expected ~360000ms, got $durMs", durMs >= 355_000L)
            } finally {
                mmr.release()
            }
        } finally {
            m4aFile.delete()
            oggFile.delete()
        }
    }
}
