package com.metube.player.studio

import android.content.Context
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSourceException
import androidx.media3.datasource.DataSpec
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import com.metube.player.data.local.LocalCrypto
import com.metube.player.data.local.SafeAtomicFile
import com.metube.player.security.AppIntegrityGuard
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile

/**
 * Encrypted Private Vault for VideoLimit Studio exports:
 * - Encrypts media files at rest in 64 KB AES-256-GCM chunks via Android Keystore (LocalCrypto)
 * - Binds chunk index AND final-chunk count into AAD to prevent reordering or truncation
 * - Quarantines undecryptable vault_index.json instead of overwriting with empty state
 * - Atomic mutateIndex under vaultLock; writes .vlt and updates index before wiping source
 */
object StudioVaultManager {

    private const val VAULT_DIR = "vault"
    private const val VAULT_INDEX = "vault_index.json"
    private const val VAULT_AAD = "metube_studio_vault_v1"
    private const val CHUNK_SIZE = 64 * 1024
    private val gson = Gson()
    private val vaultLock = Any()
    private val _isUnlocked = kotlinx.coroutines.flow.MutableStateFlow(false)
    val isUnlocked = _isUnlocked.asStateFlow()

    fun unlock() { _isUnlocked.value = true }
    fun lock() { _isUnlocked.value = false }

    fun getVaultDir(context: Context): File =
        File(VideoLimitEngine.getStudioDir(context), VAULT_DIR).apply { if (!exists()) mkdirs() }

    private fun readIndexStrict(context: Context): List<StudioExportItem> {
        val idx = File(getVaultDir(context), VAULT_INDEX)
        if (!idx.exists()) return emptyList()
        val raw = runCatching { SafeAtomicFile.readBytes(idx) }.getOrElse {
            throw IllegalStateException("Unable to read vault index", it)
        }
        return when (val res = LocalCrypto.decryptStrictResult(raw, VAULT_AAD)) {
            is LocalCrypto.DecryptResult.Missing -> emptyList()
            is LocalCrypto.DecryptResult.Unavailable -> {
                throw com.metube.player.data.local.CryptoUnavailableException("Android Keystore temporarily unavailable")
            }
            is LocalCrypto.DecryptResult.Failed -> {
                // Quarantine undecryptable index rather than silently wiping it
                runCatching {
                    idx.renameTo(File(idx.parentFile, "${VAULT_INDEX}.corrupt.${System.currentTimeMillis()}"))
                }
                throw IllegalStateException("Vault index decryption failed; quarantined corrupt index")
            }
            is LocalCrypto.DecryptResult.Ok -> {
                val type = object : TypeToken<List<StudioExportItem>>() {}.type
                val list: List<StudioExportItem> = runCatching {
                    gson.fromJson<List<StudioExportItem>>(res.text, type)
                }.getOrNull() ?: throw IllegalStateException("Vault index JSON is corrupt")
                list.filter { File(it.filePath).exists() }.sortedByDescending { it.createdAtMs }
            }
        }
    }

    fun loadVaultItems(context: Context): List<StudioExportItem> = synchronized(vaultLock) {
        runCatching { readIndexStrict(context) }.getOrDefault(emptyList())
    }

    private fun mutateIndex(
        context: Context,
        transform: (List<StudioExportItem>) -> List<StudioExportItem>
    ): List<StudioExportItem> = synchronized(vaultLock) {
        val current = readIndexStrict(context)
        val updated = transform(current)
        val idx = File(getVaultDir(context), VAULT_INDEX)
        val enc = LocalCrypto.encrypt(gson.toJson(updated), VAULT_AAD)
        val ok = SafeAtomicFile.writeBytes(idx, enc)
        check(ok) { "Failed to persist vault index" }
        updated
    }

    private fun readFullyChunk(fis: FileInputStream, buf: ByteArray): Int {
        var total = 0
        while (total < buf.size) {
            val n = fis.read(buf, total, buf.size - total)
            if (n < 0) break
            total += n
        }
        return total
    }

    internal fun chunkAad(itemId: String, chunkIdx: Int, isLast: Boolean, totalChunks: Int): String =
        if (isLast) "$VAULT_AAD:$itemId:$chunkIdx:last:$totalChunks"
        else "$VAULT_AAD:$itemId:$chunkIdx"

    suspend fun moveExportToVault(context: Context, item: StudioExportItem): StudioExportItem =
        withContext(Dispatchers.IO) {
            val src = File(item.filePath)
            require(src.exists() && StudioSecurity.isPathInStudioSandbox(context, src)) {
                "Source file outside Studio sandbox"
            }
            val safeId = StudioSecurity.sanitizeFileName(item.id, fallback = "vlt_${System.currentTimeMillis()}", maxLen = 64)
            val vaultFile = File(getVaultDir(context), "$safeId.vlt")
            require(StudioSecurity.isPathInStudioSandbox(context, vaultFile)) { "Invalid vault path" }

            val buf = ByteArray(CHUNK_SIZE)
            try {
                // Pre-compute chunk count from exact source length so last-chunk AAD binds totalChunks
                val totalLen = src.length()
                val totalChunks = if (totalLen == 0L) 0 else ((totalLen + CHUNK_SIZE - 1L) / CHUNK_SIZE).toInt()
                FileInputStream(src).use { fis ->
                    DataOutputStream(FileOutputStream(vaultFile)).use { dos ->
                        var chunkIdx = 0
                        while (true) {
                            val n = readFullyChunk(fis, buf)
                            if (n <= 0) break
                            val isLast = (chunkIdx == totalChunks - 1)
                            val plain = if (n == buf.size) buf else buf.copyOf(n)
                            val encChunk = LocalCrypto.encryptBytes(
                                plain,
                                chunkAad(item.id, chunkIdx, isLast, totalChunks)
                            )
                            dos.writeInt(encChunk.size)
                            dos.write(encChunk)
                            chunkIdx++
                        }
                        dos.writeInt(0) // EOF marker
                        dos.flush()
                    }
                }
                check(vaultFile.exists() && vaultFile.length() >= 4L) { "Vault output verification failed" }
                if (totalChunks > 0) {
                    DataInputStream(FileInputStream(vaultFile)).use { verifyDis ->
                        val firstLen = verifyDis.readInt()
                        require(firstLen in 1..(CHUNK_SIZE + 4096)) { "Vault read-back header invalid" }
                        val firstEnc = ByteArray(firstLen)
                        verifyDis.readFully(firstEnc)
                        val firstPlain = LocalCrypto.decryptBytes(
                            firstEnc,
                            chunkAad(item.id, 0, totalChunks == 1, totalChunks)
                        )
                        check(firstPlain != null) { "Vault read-back decryption verification failed" }
                    }
                }
                val vaultItem = item.copy(filePath = vaultFile.absolutePath, sizeBytes = vaultFile.length())
                // Write and verify index BEFORE wiping & deleting source
                val updated = mutateIndex(context) { cur -> listOf(vaultItem) + cur.filterNot { it.id == vaultItem.id } }
                check(updated.any { it.id == vaultItem.id }) { "Vault index verification failed" }
                // Index committed; source wipe/delete failure must not roll back committed vaultFile
                runCatching {
                    secureWipe(src)
                    VideoLimitEngine.deleteExport(context, item)
                }
                vaultItem
            } catch (e: Exception) {
                secureWipe(vaultFile)
                vaultFile.delete()
                throw e
            }
        }

    suspend fun restoreFromVault(context: Context, vaultItem: StudioExportItem): StudioExportItem =
        withContext(Dispatchers.IO) {
            if (!isUnlocked.value) throw IOException("Vault is locked")
        val integrity = AppIntegrityGuard.assess(context)
            require(!integrity.isTamperedInRelease) {
                "Vault locked: runtime integrity check failed"
            }
            val vFile = File(vaultItem.filePath)
            require(vFile.exists() && StudioSecurity.isPathInStudioSandbox(context, vFile)) {
                "Vault file missing or invalid"
            }
            val safeName = StudioSecurity.sanitizeFileName(vaultItem.title, "restored")
            val safeExt = StudioSecurity.sanitizeFileName(vaultItem.extension, "bin", maxLen = 10)
            val outFile = File(
                VideoLimitEngine.getExportsDir(context),
                "${safeName}_${System.currentTimeMillis()}.$safeExt"
            )
            require(StudioSecurity.isPathInStudioSandbox(context, outFile)) { "Invalid restore path" }
            try {
                // Pass 1: count chunks and verify EOF marker
                val encLens = mutableListOf<Int>()
                var sawEof = false
                DataInputStream(FileInputStream(vFile)).use { dis ->
                    while (true) {
                        val len = try { dis.readInt() } catch (_: EOFException) { break }
                        if (len == 0) {
                            sawEof = true
                            break
                        }
                        require(len in 1..(CHUNK_SIZE + 4096)) { "Corrupt vault chunk" }
                        encLens.add(len)
                        var skipped = 0
                        while (skipped < len) {
                            val s = dis.skipBytes(len - skipped)
                            if (s <= 0) throw IOException("Truncated vault stream")
                            skipped += s
                        }
                    }
                }
                require(sawEof) { "Truncated vault file" }
                val totalChunks = encLens.size

                // Pass 2: decrypt with final-chunk AAD binding
                DataInputStream(FileInputStream(vFile)).use { dis ->
                    FileOutputStream(outFile).use { fos ->
                        for (chunkIdx in 0 until totalChunks) {
                            val len = dis.readInt()
                            val enc = ByteArray(len)
                            dis.readFully(enc)
                            val isLast = (chunkIdx == totalChunks - 1)
                            val plain = LocalCrypto.decryptBytes(
                                enc,
                                chunkAad(vaultItem.id, chunkIdx, isLast, totalChunks)
                            )
                            if (plain == null) throw IllegalStateException("Vault decryption failed")
                            fos.write(plain)
                        }
                        fos.flush()
                    }
                }
                val restored = vaultItem.copy(filePath = outFile.absolutePath, sizeBytes = outFile.length())
                synchronized(vaultLock) {
                    VideoLimitEngine.saveExports(context, listOf(restored) + VideoLimitEngine.loadExports(context).filterNot { it.id == restored.id })
                }
                mutateIndex(context) { cur -> cur.filterNot { it.id == vaultItem.id } }
                secureWipe(vFile)
                vFile.delete()
                restored
            } catch (e: Exception) {
                outFile.delete()
                throw e
            }
        }

    fun deleteVaultItem(context: Context, item: StudioExportItem): List<StudioExportItem> {
        var indexUpdated = false
        val updated = runCatching {
            val list = mutateIndex(context) { cur -> cur.filterNot { it.id == item.id } }
            indexUpdated = true
            list
        }.getOrElse { loadVaultItems(context) }
        if (indexUpdated) {
            runCatching {
                val f = File(item.filePath)
                if (StudioSecurity.isPathInStudioSandbox(context, f)) {
                    secureWipe(f)
                    f.delete()
                }
            }
        }
        return updated
    }

    private fun secureWipe(file: File, maxWipeBytes: Long = 1024L * 1024L) {
        runCatching {
            if (!file.exists() || !file.isFile) return
            val toWipe = file.length().coerceAtMost(maxWipeBytes)
            if (toWipe <= 0L) return
            RandomAccessFile(file, "rw").use { raf ->
                val zeros = ByteArray(16 * 1024)
                var remaining = toWipe
                raf.seek(0L)
                while (remaining > 0L) {
                    val chunk = remaining.coerceAtMost(zeros.size.toLong()).toInt()
                    raf.write(zeros, 0, chunk)
                    remaining -= chunk
                }
                raf.fd.sync()
            }
        }
    }
}

/**
 * Media3 BaseDataSource that stream-decrypts *.vlt 64 KB AES-256-GCM chunks
 * strictly in RAM — zero plaintext ever written to flash storage.
 */
@UnstableApi
class VaultDataSource(
    private val context: Context,
    private val vaultItem: StudioExportItem
) : BaseDataSource(/* isNetwork = */ false) {

    class Factory(
        private val context: Context,
        private val vaultItem: StudioExportItem
    ) : DataSource.Factory {
        override fun createDataSource(): DataSource =
            VaultDataSource(context.applicationContext, vaultItem)
    }

    private data class ChunkMeta(val fileOffset: Long, val encLen: Int)

    private var raf: RandomAccessFile? = null
    private var chunks: List<ChunkMeta> = emptyList()
    private var totalPlainBytes: Long = 0L
    private var readPos: Long = 0L
    private var bytesRemaining: Long = 0L
    private var opened = false
    private val chunkCache = LinkedHashMap<Int, ByteArray>(6, 0.75f, true)

    override fun open(dataSpec: DataSpec): Long {
        transferInitializing(dataSpec)
        if (!StudioVaultManager.isUnlocked.value) {
            throw IOException("Vault is locked")
        }
        val integrity = AppIntegrityGuard.assess(context)
        if (integrity.isTamperedInRelease) {
            throw IOException("Vault locked: runtime integrity check failed")
        }
        val file = File(vaultItem.filePath)
        if (!file.exists() || !StudioSecurity.isPathInStudioSandbox(context, file)) {
            throw IOException("Vault file missing or outside sandbox")
        }
        val r = RandomAccessFile(file, "r")
        raf = r
        try {
            val meta = mutableListOf<ChunkMeta>()
            var sawEof = false
            while (true) {
                val len = try { r.readInt() } catch (_: EOFException) { break }
                if (len == 0) {
                    sawEof = true
                    break
                }
                if (len < 0 || len > 64 * 1024 + 4096) {
                    throw IOException("Corrupt vault chunk")
                }
                val off = r.filePointer
                meta.add(ChunkMeta(off, len))
                r.seek(off + len)
            }
            if (!sawEof) {
                throw IOException("Truncated vault file")
            }
            chunks = meta
            totalPlainBytes = if (meta.isEmpty()) {
                0L
            } else {
                val lastIdx = meta.lastIndex
                val lastPlain = decryptChunk(lastIdx)
                lastIdx.toLong() * (64L * 1024L) + lastPlain.size.toLong()
            }
            if (dataSpec.position > totalPlainBytes) {
                throw DataSourceException(PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE)
            }
            readPos = dataSpec.position
            val avail = totalPlainBytes - readPos
            bytesRemaining = if (dataSpec.length != C.LENGTH_UNSET.toLong()) {
                minOf(dataSpec.length, avail)
            } else {
                avail
            }
            opened = true
            transferStarted(dataSpec)
            return bytesRemaining
        } catch (t: Throwable) {
            runCatching { r.close() }
            raf = null
            chunkCache.values.forEach { it.fill(0) }
            chunkCache.clear()
            throw t
        }
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (bytesRemaining <= 0L || readPos >= totalPlainBytes) return C.RESULT_END_OF_INPUT
        val chunkSize = 64 * 1024
        val chunkIdx = (readPos / chunkSize).toInt()
        val inChunkOffset = (readPos % chunkSize).toInt()
        val plain = decryptChunk(chunkIdx)
        val avail = (plain.size - inChunkOffset).coerceAtLeast(0)
        if (avail == 0) return C.RESULT_END_OF_INPUT
        val toCopy = minOf(length.toLong(), minOf(avail.toLong(), bytesRemaining)).toInt()
        System.arraycopy(plain, inChunkOffset, buffer, offset, toCopy)
        readPos += toCopy
        bytesRemaining -= toCopy
        bytesTransferred(toCopy)
        return toCopy
    }

    private fun decryptChunk(chunkIdx: Int): ByteArray {
        chunkCache[chunkIdx]?.let { return it }
        val r = raf ?: throw IOException("Vault stream closed")
        val meta = chunks.getOrNull(chunkIdx) ?: throw IOException("Missing vault chunk $chunkIdx")
        val enc = ByteArray(meta.encLen)
        r.seek(meta.fileOffset)
        r.readFully(enc)
        val isLast = (chunkIdx == chunks.lastIndex)
        val plain = LocalCrypto.decryptBytes(
            enc,
            StudioVaultManager.chunkAad(vaultItem.id, chunkIdx, isLast, chunks.size)
        ) ?: throw IOException("Vault chunk decryption failed")
        if (chunkCache.size >= 4) {
            val eldest = chunkCache.entries.firstOrNull()
            if (eldest != null) {
                eldest.value.fill(0)
                chunkCache.remove(eldest.key)
            }
        }
        chunkCache[chunkIdx] = plain
        return plain
    }

    override fun getUri(): android.net.Uri = android.net.Uri.fromFile(File(vaultItem.filePath))

    override fun close() {
        chunkCache.values.forEach { it.fill(0) }
        chunkCache.clear()
        runCatching { raf?.close() }
        raf = null
        if (opened) {
            opened = false
            transferEnded()
        }
    }
}
