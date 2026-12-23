package com.metube.player.studio

import android.content.Context
import android.net.Uri
import com.metube.player.data.local.DownloadManager
import java.io.File
import java.util.Locale

/**
 * Step-by-step security layer for VideoLimit Studio:
 * - Input / filename / caption / ZipEntry sanitization (Bidi, control-char & Zip-Slip defense)
 * - Magic-byte container verification (media, GIF, JPEG, ZIP; rejects executables & HTML/XML)
 * - Canonical sandbox path containment
 * - 6-layer SAF destination verification
 * - Bounded CSV/TXT import & pre-flight storage checks
 * - Error message redaction (no raw URLs, tokens, or internal paths)
 */
object StudioSecurity {

    const val MIN_FREE_STORAGE_BYTES: Long = 128L * 1024L * 1024L
    const val MAX_CSV_IMPORT_BYTES: Int = 512 * 1024
    const val MAX_THUMBNAIL_BYTES: Int = 10 * 1024 * 1024
    const val MAX_EXPORT_BYTES: Long = 2L * 1024L * 1024L * 1024L

    private val BIDI_AND_CTRL = Regex("[\\u202A-\\u202E\\u2066-\\u2069\\u0000-\\u001F\\u007F]")
    private val BIDI_AND_CTRL_KEEP_NEWLINES = Regex("[\\u202A-\\u202E\\u2066-\\u2069\\u0000-\\u0008\\u000B\\u000C\\u000E-\\u001F\\u007F]")
    private val ILLEGAL_FS_CHARS = Regex("[\\\\/:*?\"<>|]")
    private val URL_TOKEN_REGEX = Regex("https?://\\S+")
    private val PATH_REGEX = Regex("(?:content://\\S+|/(?:data|storage|sdcard|mnt|working_dir)/\\S+)")

    fun sanitizeFileName(raw: String, fallback: String = "clip", maxLen: Int = 48): String {
        val noCtrl = BIDI_AND_CTRL.replace(raw, "").trim()
        val noIllegal = ILLEGAL_FS_CHARS.replace(noCtrl, "_")
            .replace("..", "_")
            .trim('.', ' ')
        return noIllegal.ifBlank { fallback }.take(maxLen)
    }

    fun sanitizeOverlayText(raw: String, maxLen: Int = 160): String {
        val cleaned = BIDI_AND_CTRL.replace(raw.replace('\r', ' '), "")
            .trim()
        return cleaned.take(maxLen)
    }

    fun sanitizeZipEntryName(rawName: String, fallback: String = "item"): String {
        val base = rawName.substringAfterLast('/').substringAfterLast('\\')
        val clean = sanitizeFileName(base, fallback = fallback, maxLen = 80)
        return if (clean.isBlank() || clean == "." || clean == "..") fallback else clean
    }

    fun sanitizeErrorMessage(raw: String?, fallback: String): String {
        if (raw.isNullOrBlank()) return fallback
        var msg = BIDI_AND_CTRL.replace(raw, " ")
        msg = URL_TOKEN_REGEX.replace(msg, "[redacted-url]")
        msg = PATH_REGEX.replace(msg, "[redacted-path]")
        return msg.trim().take(180).ifBlank { fallback }
    }

    fun isPathInStudioOrDownloads(context: Context, target: File): Boolean {
        return try {
            val targetCanon = target.canonicalPath
            val studioBase = VideoLimitEngine.getStudioDir(context).canonicalPath + File.separator
            val dlBase = DownloadManager.getStorageDir(context).canonicalPath + File.separator
            targetCanon.startsWith(studioBase) || targetCanon.startsWith(dlBase)
        } catch (_: Exception) {
            false
        }
    }

    fun isPathInStudioSandbox(context: Context, target: File): Boolean {
        return try {
            val targetCanon = target.canonicalPath
            val studioBase = VideoLimitEngine.getStudioDir(context).canonicalPath + File.separator
            targetCanon.startsWith(studioBase)
        } catch (_: Exception) {
            false
        }
    }

    fun hasEnoughStorage(dir: File, minBytes: Long = MIN_FREE_STORAGE_BYTES): Boolean {
        return runCatching { dir.usableSpace >= minBytes }.getOrDefault(false)
    }


    fun sniffContainer(file: File): ContainerType {
        if (!file.exists() || file.length() < 12L) return ContainerType.UNKNOWN
        return try {
            file.inputStream().use { ins ->
                val h = ByteArray(16)
                val n = ins.read(h)
                if (n < 12) return ContainerType.UNKNOWN
                when {
                    String(h, 4, 4, Charsets.US_ASCII) == "ftyp" -> ContainerType.MP4
                    (h[0].toInt() and 0xFF) == 0x1A && (h[1].toInt() and 0xFF) == 0x45 &&
                        (h[2].toInt() and 0xFF) == 0xDF && (h[3].toInt() and 0xFF) == 0xA3 -> ContainerType.WEBM
                    h[0] == 0x4F.toByte() && h[1] == 0x67.toByte() &&
                        h[2] == 0x67.toByte() && h[3] == 0x53.toByte() -> ContainerType.OGG
                    String(h, 0, 4, Charsets.US_ASCII) == "RIFF" &&
                        String(h, 8, 4, Charsets.US_ASCII) == "WAVE" -> ContainerType.WAV
                    String(h, 0, 6, Charsets.US_ASCII).let { it == "GIF87a" || it == "GIF89a" } -> ContainerType.GIF
                    else -> ContainerType.UNKNOWN
                }
            }
        } catch (_: Exception) {
            ContainerType.UNKNOWN
        }
    }

    fun isValidJpegBytes(bytes: ByteArray): Boolean {
        if (bytes.size < 4) return false
        return (bytes[0].toInt() and 0xFF) == 0xFF &&
            (bytes[1].toInt() and 0xFF) == 0xD8 &&
            (bytes[2].toInt() and 0xFF) == 0xFF
    }

    fun isValidStudioArtifactHeader(file: File, allowZip: Boolean = false): Boolean {
        if (!file.exists() || file.length() < 12L) return false
        return try {
            file.inputStream().use { stream ->
                val h = ByteArray(64)
                val read = stream.read(h)
                if (read < 12) return false

                // Reject executables, scripts, HTML/XML
                if (h[0] == 0x7F.toByte() && h[1] == 0x45.toByte() && h[2] == 0x4C.toByte() && h[3] == 0x46.toByte()) return false
                if (h[0] == 0x4D.toByte() && h[1] == 0x5A.toByte()) return false // MZ
                if (h[0] == 0x23.toByte() && h[1] == 0x21.toByte()) return false // #!
                val prefix4 = String(h, 0, 4, Charsets.US_ASCII).lowercase(Locale.US)
                if (prefix4 == "<?xm" || prefix4 == "<!do" || prefix4.startsWith("<ht")) return false

                // PK ZIP (allowed only when allowZip = true; otherwise blocks APK/JAR disguises)
                val isPkZip = h[0] == 0x50.toByte() && h[1] == 0x4B.toByte() &&
                    h[2] == 0x03.toByte() && h[3] == 0x04.toByte()
                if (isPkZip) return allowZip

                // MP4 / M4A (ftyp)
                if (String(h, 4, 4, Charsets.US_ASCII) == "ftyp") return true
                // WebM / Matroska (EBML)
                if ((h[0].toInt() and 0xFF) == 0x1A && (h[1].toInt() and 0xFF) == 0x45 &&
                    (h[2].toInt() and 0xFF) == 0xDF && (h[3].toInt() and 0xFF) == 0xA3) return true
                // OGG / Opus (OggS)
                if (h[0] == 0x4F.toByte() && h[1] == 0x67.toByte() &&
                    h[2] == 0x67.toByte() && h[3] == 0x53.toByte()) return true
                // WAV (RIFF....WAVE)
                if (String(h, 0, 4, Charsets.US_ASCII) == "RIFF" &&
                    String(h, 8, 4, Charsets.US_ASCII) == "WAVE") return true
                // GIF (GIF87a / GIF89a)
                val gifHdr = String(h, 0, 6, Charsets.US_ASCII)
                if (gifHdr == "GIF87a" || gifHdr == "GIF89a") return true
                // JPEG (FF D8 FF)
                if (isValidJpegBytes(h)) return true
                // MP3 (ID3 or MPEG frame sync)
                if (String(h, 0, 3, Charsets.US_ASCII) == "ID3") return true
                if ((h[0].toInt() and 0xFF) == 0xFF && (h[1].toInt() and 0xE0) == 0xE0) return true

                false
            }
        } catch (_: Exception) {
            false
        }
    }

    fun isTrustedSafDestination(uri: Uri): Boolean {
        if (uri.scheme != "content") return false
        val authority = uri.authority?.lowercase(Locale.US) ?: return false
        val allowed = setOf(
            "com.android.externalstorage.documents",
            "com.android.providers.downloads.documents",
            "com.android.providers.media.documents",
            "com.google.android.apps.docs.storage"
        )
        return authority in allowed
    }

    fun readBoundedTextFromUri(context: Context, uri: Uri, maxBytes: Int = MAX_CSV_IMPORT_BYTES): String {
        require(uri.scheme == "content") { "Only content:// URIs are supported" }
        context.contentResolver.openInputStream(uri)?.use { input ->
            val buf = ByteArray(8192)
            val out = java.io.ByteArrayOutputStream()
            var total = 0
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                total += n
                if (total > maxBytes) {
                    throw IllegalArgumentException("File exceeds ${maxBytes / 1024} KB bulk import limit")
                }
                out.write(buf, 0, n)
            }
            return BIDI_AND_CTRL_KEEP_NEWLINES.replace(out.toString(Charsets.UTF_8.name()), "")
        } ?: throw IllegalStateException("Could not read selected file")
    }
}
