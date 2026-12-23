package com.metube.player

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.metube.player.data.local.DownloadManager
import com.metube.player.data.local.KeyProvider
import com.metube.player.data.local.LibraryStore
import com.metube.player.data.local.LocalCrypto
import com.metube.player.data.model.VideoItem
import com.metube.player.data.network.AudioFormatPicker
import com.metube.player.data.network.PolicyScope
import com.metube.player.data.network.UrlPolicy
import com.metube.player.data.network.VideoFormatPicker
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec

class MeTubeSecurityAndFormatTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val testKey: SecretKey = SecretKeySpec(ByteArray(32) { 0x42 }, "AES")

    @Before
    fun setUp() {
        LocalCrypto.keyProvider = object : KeyProvider {
            override fun key(): SecretKey = testKey
        }
    }

    @After
    fun tearDown() {
        LocalCrypto.keyProvider = com.metube.player.data.local.AndroidKeystoreKeyProvider
    }

    @Test
    fun testUrlPolicyBlocksHttpAndPrivateIps() {
        assertTrue(UrlPolicy.isAllowed("https://rr1---sn-abcd.googlevideo.com/videoplayback", PolicyScope.STREAM))
        assertFalse(UrlPolicy.isAllowed("http://rr1---sn-abcd.googlevideo.com/videoplayback", PolicyScope.STREAM))
        assertFalse(UrlPolicy.isAllowed("https://127.0.0.1/video", PolicyScope.ALL))
        assertFalse(UrlPolicy.isAllowed("https://localhost/api", PolicyScope.ALL))
        assertFalse(UrlPolicy.isAllowed("https://evil.com/googlevideo.com", PolicyScope.STREAM))
    }

    @Test
    fun testLocalCryptoAeadAndTamperRejection() {
        val ct = LocalCrypto.encrypt("""{"ok":true}""", "metube_library")
        assertEquals("""{"ok":true}""", LocalCrypto.decryptOrMigrate(ct, "metube_library"))
        assertNull(LocalCrypto.decryptOrMigrate(ct, "wrong_aad"))
    }

    @Test
    fun testMediaHeaderValidationAndBlacklist() {
        val mp4 = tempFolder.newFile("vid.mp4").apply {
            writeBytes(byteArrayOf(0x00, 0x00, 0x00, 0x18, 0x66, 0x74, 0x79, 0x70, 0x6D, 0x70, 0x34, 0x32))
        }
        assertTrue(DownloadManager.isValidMediaHeader(mp4))

        val elf = tempFolder.newFile("bad.bin").apply {
            writeBytes(byteArrayOf(0x7F, 0x45, 0x4C, 0x46) + ByteArray(16))
        }
        assertFalse(DownloadManager.isValidMediaHeader(elf))

        val apk = tempFolder.newFile("bad.apk").apply {
            writeBytes(byteArrayOf(0x50, 0x4B, 0x03, 0x04) + ByteArray(16))
        }
        assertFalse(DownloadManager.isValidMediaHeader(apk))
    }

    @Test
    fun testVideoFormatPickerPrefersHardwareCodecsAndResolution() {
        val arr = JsonArray().apply {
            add(JsonObject().apply {
                addProperty("mimeType", "video/mp4; codecs=\"avc1.640028\"")
                addProperty("url", "https://rr1.googlevideo.com/v1080")
                addProperty("height", 1080)
                addProperty("fps", 60)
                addProperty("averageBitrate", 4_500_000)
            })
            add(JsonObject().apply {
                addProperty("mimeType", "video/webm; codecs=\"vp9\"")
                addProperty("url", "https://rr1.googlevideo.com/v2160")
                addProperty("height", 2160)
                addProperty("fps", 60)
                addProperty("averageBitrate", 14_000_000)
            })
        }
        val list = VideoFormatPicker.extractQualityOptions(arr)
        assertEquals(2, list.size)
        assertEquals(2160, list[0].height)
        assertEquals(1080, VideoFormatPicker.pickForTargetHeight(list, 1080)?.height)
    }

    @Test
    fun testAudioFormatPickerRejectsDrc() {
        val arr = JsonArray().apply {
            add(JsonObject().apply {
                addProperty("mimeType", "audio/webm; codecs=\"opus\"")
                addProperty("url", "https://rr1.googlevideo.com/drc")
                addProperty("averageBitrate", 160_000)
                addProperty("isDrc", true)
            })
            add(JsonObject().apply {
                addProperty("mimeType", "audio/webm; codecs=\"opus\"")
                addProperty("url", "https://rr1.googlevideo.com/studio")
                addProperty("averageBitrate", 135_000)
                addProperty("isDrc", false)
            })
        }
        val best = AudioFormatPicker.pick(arr)
        assertNotNull(best)
        assertEquals("https://rr1.googlevideo.com/studio", best!!.get("url").asString)
    }

    @Test
    fun testLibraryBackupSha256AndSanitization() {
        val v = VideoItem(id = "dQw4w9WgXcQ", title = "Test\u202E Video", channelName = "Channel")
        LibraryStore.toggleWatchLater(v)
        val json = LibraryStore.exportBackupJson()
        assertTrue(json.contains("checksumSha256"))
        val res = LibraryStore.importBackupJson(json)
        assertNotNull(res)
        assertFalse(LibraryStore.watchLater.value.first().title.contains("\u202E"))
    }

    @Test
    fun testAudioFormatPickerExtractsAndSelectsPreferredTrack() {
        AudioFormatPicker.preferredTrackId = null
        val arr = JsonArray().apply {
            add(JsonObject().apply {
                addProperty("mimeType", "audio/mp4; codecs=\"mp4a.40.2\"")
                addProperty("url", "https://rr1.googlevideo.com/orig")
                addProperty("averageBitrate", 128000)
                add("audioTrack", JsonObject().apply {
                    addProperty("id", "en.4")
                    addProperty("displayName", "English original")
                    addProperty("audioIsDefault", true)
                })
            })
            add(JsonObject().apply {
                addProperty("mimeType", "audio/mp4; codecs=\"mp4a.40.2\"")
                addProperty("url", "https://rr1.googlevideo.com/hindi")
                addProperty("averageBitrate", 128000)
                add("audioTrack", JsonObject().apply {
                    addProperty("id", "hi.3")
                    addProperty("displayName", "Hindi")
                    addProperty("audioIsDefault", false)
                })
            })
        }
        val tracks = AudioFormatPicker.extractAudioTracks(arr)
        assertEquals(2, tracks.size)
        assertEquals("en.4", tracks[0].id)
        assertEquals("https://rr1.googlevideo.com/orig", AudioFormatPicker.pick(arr)?.get("url")?.asString)

        AudioFormatPicker.preferredTrackId = "hi.3"
        assertEquals("https://rr1.googlevideo.com/hindi", AudioFormatPicker.pick(arr)?.get("url")?.asString)
        AudioFormatPicker.preferredTrackId = null
    }
}