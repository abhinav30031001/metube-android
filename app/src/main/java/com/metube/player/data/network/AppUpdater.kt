package com.metube.player.data.network

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * In-app updater backed by GitHub Releases.
 *
 * Update [REPO] to your MeTube GitHub repository ("owner/repo") once created.
 * Before the repo exists (HTTP 404), [checkForUpdate] returns [CheckResult.UpToDate].
 *
 * Security invariants:
 * - Strict HTTPS host allowlist via [PolicyScope.UPDATE] and [SecureHttp].
 * - Release metadata response capped at 256 KB; APK download capped at 150 MB.
 * - Verifies archive package name AND signing certificate SHA-256 fingerprint against
 *   [EXPECTED_CERT_SHA256] before handing the APK to the Android package installer.
 */
object AppUpdater {

    const val REPO = "abhinav30031001/metube-android"
    const val RELEASES_API_URL =
        "https://api.github.com/repos/$REPO/releases/latest"

    /** Permanent release keystore SHA-256 fingerprint (uppercase hex, no colons). */
    const val EXPECTED_CERT_SHA256 =
        "B2A60C4DD265A2463A86345E5DE00FACEB61CAEB8E609DC53E66F7FD2435F36A"

    private const val MAX_JSON_BYTES = 256L * 1024L
    private const val MAX_APK_BYTES = 150L * 1024L * 1024L
    private const val UPDATES_DIR_NAME = "updates"
    private const val APK_FILE_NAME = "update.apk"
    private const val PART_FILE_NAME = "update.apk.part"

    data class UpdateInfo(
        val versionName: String,
        val tagName: String,
        val releaseNotes: String,
        val apkUrl: String,
        val apkSizeBytes: Long
    )

    sealed class CheckResult {
        data class Available(val info: UpdateInfo) : CheckResult()
        data class UpToDate(val currentVersion: String) : CheckResult()
        data class Error(val message: String) : CheckResult()
    }

    sealed class InstallResult {
        data object Launched : InstallResult()
        data object PermissionSettingsOpened : InstallResult()
        data class Error(val message: String) : InstallResult()
    }

    private val apiClient by lazy {
        SecureHttp.newBuilder(PolicyScope.UPDATE)
            .connectTimeout(15L, TimeUnit.SECONDS)
            .readTimeout(20L, TimeUnit.SECONDS)
            .callTimeout(25L, TimeUnit.SECONDS)
            .build()
    }

    private val downloadClient by lazy {
        SecureHttp.newBuilder(PolicyScope.UPDATE)
            .connectTimeout(20L, TimeUnit.SECONDS)
            .readTimeout(60L, TimeUnit.SECONDS)
            .callTimeout(300L, TimeUnit.SECONDS)
            .build()
    }

    fun getCurrentVersionName(context: Context): String {
        return try {
            val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.packageManager.getPackageInfo(
                    context.packageName,
                    PackageManager.PackageInfoFlags.of(0)
                )
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.getPackageInfo(context.packageName, 0)
            }
            info.versionName?.trim().orEmpty().ifEmpty { "0.0" }
        } catch (_: Exception) {
            "0.0"
        }
    }

    /** Deletes any cached update APK or partial download files. */
    fun cleanupOldUpdates(context: Context) {
        try {
            val dir = File(context.cacheDir, UPDATES_DIR_NAME)
            if (dir.exists()) {
                dir.listFiles()?.forEach { file ->
                    if (file.isFile && (file.name.endsWith(".apk") || file.name.endsWith(".part"))) {
                        file.delete()
                    }
                }
            }
        } catch (_: Exception) {
            // Non-fatal cleanup
        }
    }

    /** Compares dotted numeric versions (e.g. "v1.10" > "1.9", "2.0" > "1.9"). */
    fun isNewerVersion(remoteVersion: String, currentVersion: String): Boolean {
        val remoteParts = parseVersionParts(remoteVersion)
        val currentParts = parseVersionParts(currentVersion)
        if (remoteParts.isEmpty()) return false
        val maxLen = maxOf(remoteParts.size, currentParts.size)
        for (i in 0 until maxLen) {
            val r = remoteParts.getOrElse(i) { 0 }
            val c = currentParts.getOrElse(i) { 0 }
            if (r != c) return r > c
        }
        return false
    }

    private fun parseVersionParts(raw: String): List<Int> {
        val cleaned = raw.trim().removePrefix("v").removePrefix("V")
        if (cleaned.isEmpty()) return emptyList()
        return cleaned.split('.').mapNotNull { seg ->
            val numeric = seg.substringBefore('-').substringBefore('+').trim()
            numeric.toIntOrNull()
        }
    }

    suspend fun checkForUpdate(context: Context): CheckResult = withContext(Dispatchers.IO) {
        val currentVersion = getCurrentVersionName(context)
        try {
            val verifiedUrl = UrlPolicy.verifyOrThrow(RELEASES_API_URL, PolicyScope.UPDATE)
            val request = Request.Builder()
                .url(verifiedUrl)
                .header("Accept", "application/vnd.github+json")
                .header("X-GitHub-Api-Version", "2022-11-28")
                .header("User-Agent", "metube-android-updater")
                .build()

            apiClient.newCall(request).execute().use { response ->
                if (response.code == 404) {
                    return@withContext CheckResult.UpToDate(currentVersion)
                }
                if (!response.isSuccessful) {
                    return@withContext CheckResult.Error("GitHub returned HTTP ${response.code}")
                }
                val body = response.readCapped(MAX_JSON_BYTES)
                val json = JSONObject(body)
                if (json.optBoolean("draft", false) || json.optBoolean("prerelease", false)) {
                    return@withContext CheckResult.UpToDate(currentVersion)
                }
                val tagName = json.optString("tag_name", "").trim()
                val remoteVersion = tagName.removePrefix("v").removePrefix("V").trim()
                if (remoteVersion.isEmpty() || !isNewerVersion(remoteVersion, currentVersion)) {
                    return@withContext CheckResult.UpToDate(currentVersion)
                }

                val assets = json.optJSONArray("assets")
                    ?: return@withContext CheckResult.Error("Release has no APK attached yet")

                var apkUrl: String? = null
                var apkSize = 0L
                for (i in 0 until assets.length()) {
                    val asset = assets.optJSONObject(i) ?: continue
                    val name = asset.optString("name", "")
                    if (!name.endsWith(".apk", ignoreCase = true)) continue
                    val candidateUrl = asset.optString("browser_download_url", "").trim()
                    if (UrlPolicy.isAllowed(candidateUrl, PolicyScope.UPDATE)) {
                        apkUrl = candidateUrl
                        apkSize = asset.optLong("size", 0L)
                        break
                    }
                }

                if (apkUrl.isNullOrBlank()) {
                    return@withContext CheckResult.Error("No valid APK asset found in latest release")
                }
                if (apkSize > MAX_APK_BYTES) {
                    return@withContext CheckResult.Error("APK exceeds maximum allowed size")
                }

                val notes = json.optString("body", "").trim()
                CheckResult.Available(
                    UpdateInfo(
                        versionName = remoteVersion,
                        tagName = tagName,
                        releaseNotes = notes,
                        apkUrl = apkUrl,
                        apkSizeBytes = apkSize
                    )
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            CheckResult.Error(e.message ?: "Network error while checking for updates")
        } catch (e: Exception) {
            CheckResult.Error("Could not read update info: ${e.javaClass.simpleName}")
        }
    }

    suspend fun downloadAndVerify(
        context: Context,
        info: UpdateInfo,
        onProgress: (Int) -> Unit
    ): Result<File> = withContext(Dispatchers.IO) {
        val updatesDir = File(context.cacheDir, UPDATES_DIR_NAME)
        if (!updatesDir.exists() && !updatesDir.mkdirs()) {
            return@withContext Result.failure(IOException("Unable to create update cache directory"))
        }
        val partFile = File(updatesDir, PART_FILE_NAME)
        val finalFile = File(updatesDir, APK_FILE_NAME)

        try {
            if (partFile.exists()) partFile.delete()
            if (finalFile.exists()) finalFile.delete()

            val verifiedUrl = UrlPolicy.verifyOrThrow(info.apkUrl, PolicyScope.UPDATE)
            val request = Request.Builder()
                .url(verifiedUrl)
                .header("User-Agent", "metube-android-updater")
                .build()

            downloadClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    return@withContext Result.failure(IOException("Download failed (HTTP ${response.code})"))
                }
                val body = response.body
                    ?: return@withContext Result.failure(IOException("Empty APK response"))
                val contentLength = body.contentLength()
                if (contentLength > MAX_APK_BYTES) {
                    return@withContext Result.failure(IOException("APK exceeds maximum allowed size"))
                }
                val totalExpected = if (contentLength > 0L) contentLength else info.apkSizeBytes

                var totalRead = 0L
                var lastPct = -1
                body.byteStream().use { input ->
                    FileOutputStream(partFile).use { output ->
                        val buffer = ByteArray(16 * 1024)
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val read = input.read(buffer)
                            if (read == -1) break
                            totalRead += read
                            if (totalRead > MAX_APK_BYTES) {
                                throw IOException("Downloaded APK exceeded maximum allowed size")
                            }
                            output.write(buffer, 0, read)
                            if (totalExpected > 0L) {
                                val pct = ((totalRead * 100L) / totalExpected).toInt().coerceIn(0, 99)
                                if (pct != lastPct) {
                                    lastPct = pct
                                    withContext(Dispatchers.Main) { onProgress(pct) }
                                }
                            }
                        }
                        output.fd.sync()
                    }
                }
            }

            if (finalFile.exists()) finalFile.delete()
            if (!partFile.renameTo(finalFile)) {
                partFile.copyTo(finalFile, overwrite = true)
                partFile.delete()
            }

            val verifyError = verifyApk(context, finalFile)
            if (verifyError != null) {
                finalFile.delete()
                return@withContext Result.failure(SecurityException(verifyError))
            }

            withContext(Dispatchers.Main) { onProgress(100) }
            Result.success(finalFile)
        } catch (e: CancellationException) {
            partFile.delete()
            finalFile.delete()
            throw e
        } catch (e: Exception) {
            partFile.delete()
            finalFile.delete()
            Result.failure(e)
        }
    }

    private fun verifyApk(context: Context, apkFile: File): String? {
        if (!apkFile.exists() || apkFile.length() == 0L) {
            return "Downloaded APK is missing or empty"
        }
        val pm = context.packageManager
        val pkgInfo = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getPackageArchiveInfo(
                    apkFile.absolutePath,
                    PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong())
                )
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                @Suppress("DEPRECATION")
                pm.getPackageArchiveInfo(
                    apkFile.absolutePath,
                    PackageManager.GET_SIGNING_CERTIFICATES
                )
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageArchiveInfo(
                    apkFile.absolutePath,
                    PackageManager.GET_SIGNATURES
                )
            }
        } catch (e: Exception) {
            return "Failed to inspect APK: ${e.javaClass.simpleName}"
        } ?: return "Downloaded file is not a valid Android APK"

        if (pkgInfo.packageName != context.packageName) {
            return "APK package mismatch (${pkgInfo.packageName})"
        }

        val certBytesList: List<ByteArray> = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val signingInfo = pkgInfo.signingInfo
                ?: return "APK has no signing information"
            val signers = if (signingInfo.hasMultipleSigners()) {
                signingInfo.apkContentsSigners
            } else {
                signingInfo.signingCertificateHistory
            }
            signers?.map { it.toByteArray() }.orEmpty()
        } else {
            @Suppress("DEPRECATION")
            pkgInfo.signatures?.map { it.toByteArray() }.orEmpty()
        }

        if (certBytesList.isEmpty()) {
            return "APK has no signing certificates"
        }

        val expectedNormalized = EXPECTED_CERT_SHA256.replace(":", "").uppercase(Locale.US)
        val sha256 = MessageDigest.getInstance("SHA-256")
        val matches = certBytesList.any { certBytes ->
            val digest = sha256.digest(certBytes)
            val hex = digest.joinToString("") { "%02X".format(it) }
            hex == expectedNormalized
        }

        return if (matches) null else "APK signing certificate does not match trusted release key"
    }

    fun launchInstall(context: Context, apkFile: File): InstallResult {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
                !context.packageManager.canRequestPackageInstalls()
            ) {
                val settingsIntent = Intent(
                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:${context.packageName}")
                ).apply {
                    if (context !is Activity) {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                }
                context.startActivity(settingsIntent)
                return InstallResult.PermissionSettingsOpened
            }

            val contentUri = FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                apkFile
            )
            val installIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(contentUri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                if (context !is Activity) {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            }
            context.startActivity(installIntent)
            InstallResult.Launched
        } catch (e: Exception) {
            InstallResult.Error(e.message ?: "Unable to launch package installer")
        }
    }
}
