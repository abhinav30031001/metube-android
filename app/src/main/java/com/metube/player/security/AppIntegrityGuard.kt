package com.metube.player.security

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import android.os.Debug
import java.io.File
import java.security.MessageDigest

data class IntegrityReport(
    val isDebuggable: Boolean,
    val isDebuggerAttached: Boolean,
    val hasHookArtifacts: Boolean,
    val signingCertSha256: String,
    val isCertMismatch: Boolean = false,
    val tlsEnforced: Boolean = true
) {
    val isTamperedInRelease: Boolean
        get() = !isDebuggable && (isDebuggerAttached || hasHookArtifacts || isCertMismatch)

    val summaryLabel: String
        get() = when {
            isTamperedInRelease -> "Warning: Debugger or hook framework detected"
            isDebuggable -> "Debug build · System-CA TLS · Keystore AES-GCM"
            else -> "Verified Release · System-CA TLS · Keystore AES-GCM"
        }
}

/**
 * Runtime integrity & anti-tamper verifier:
 * - Signing certificate SHA-256 fingerprint
 * - Debugger attachment check
 * - /proc/self/maps scan for Frida / Xposed / LSPosed / Substrate / Magisk hooks
 */
object AppIntegrityGuard {

    private val HOOK_MARKERS = listOf("frida", "xposed", "lsposed", "substrate", "edxposed", "riru")
    // Optional: set your release keystore SHA-256 prefix (e.g. "AA:BB:CC:...") to enforce anti-repackaging.
    @Volatile var expectedReleaseCertSha256: String? = null

    @Volatile
    private var cachedCertSha256: String? = null

    fun assess(context: Context): IntegrityReport {
        val appCtx = context.applicationContext
        val isDebuggable = runCatching {
            (appCtx.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
        }.getOrDefault(false)

        val debuggerAttached = runCatching {
            Debug.isDebuggerConnected() || Debug.waitingForDebugger()
        }.getOrDefault(false)

        val hooked = detectHookArtifactsInMaps()
        val certHash = cachedCertSha256 ?: readSigningCertSha256(appCtx).also {
            if (it != "unavailable") cachedCertSha256 = it
        }

        val expected = expectedReleaseCertSha256?.trim()?.uppercase()?.removeSuffix("…")
        val certMismatch = !isDebuggable && !expected.isNullOrBlank() && (
            if (expected.length >= 95) certHash.uppercase() != expected
            else !certHash.uppercase().startsWith(expected)
        )
        val displayHash = if (certHash.length > 23) certHash.take(23) + "…" else certHash
        return IntegrityReport(
            isDebuggable = isDebuggable,
            isDebuggerAttached = debuggerAttached,
            hasHookArtifacts = hooked,
            signingCertSha256 = displayHash,
            isCertMismatch = certMismatch
        )
    }

    internal fun detectHookArtifactsInMaps(mapsFile: File = File("/proc/self/maps")): Boolean {
        return runCatching {
            if (!mapsFile.exists() || !mapsFile.canRead()) return false
            mapsFile.bufferedReader().useLines { lines ->
                lines.any { line ->
                    val lower = line.lowercase()
                    HOOK_MARKERS.any { marker -> lower.contains(marker) }
                }
            }
        }.getOrDefault(false)
    }

    @Suppress("DEPRECATION")
    private fun readSigningCertSha256(context: Context): String {
        return runCatching {
            val pm = context.packageManager
            val pkg = context.packageName
            val sigBytes: ByteArray? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val info = pm.getPackageInfo(pkg, PackageManager.GET_SIGNING_CERTIFICATES)
                val signingInfo = info.signingInfo
                val signers = if (signingInfo?.hasMultipleSigners() == true) {
                    signingInfo.apkContentsSigners
                } else {
                    signingInfo?.signingCertificateHistory
                }
                signers?.firstOrNull()?.toByteArray()
            } else {
                val info = pm.getPackageInfo(pkg, PackageManager.GET_SIGNATURES)
                info.signatures?.firstOrNull()?.toByteArray()
            }
            if (sigBytes == null) return "unavailable"
            val digest = MessageDigest.getInstance("SHA-256").digest(sigBytes)
            digest.joinToString(":") { "%02X".format(it) }
        }.getOrDefault("unavailable")
    }
}
