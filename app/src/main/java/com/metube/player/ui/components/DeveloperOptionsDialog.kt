package com.metube.player.ui.components

import android.content.Intent
import android.os.Build
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.metube.player.MeTubeApplication
import com.metube.player.data.local.ExtractorPrefs
import com.metube.player.data.network.*
import com.metube.player.player.VideoPlayerManager
import com.metube.player.ui.theme.*
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun DeveloperOptionsDialog(onDismiss: () -> Unit) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val scope = rememberCoroutineScope()

    var refreshTick by remember { mutableStateOf(0) }
    var testVideoId by remember { mutableStateOf("dQw4w9WgXcQ") }
    var isProbing by remember { mutableStateOf(false) }
    var probeReports by remember { mutableStateOf<List<ClientProbeReport>>(emptyList()) }

    val liveHudEnabled by VideoPlayerManager.liveHudEnabled.collectAsState()
    var forceFresh by remember { mutableStateOf(ExtractorPrefs.isForceFreshResolve()) }
    var dashEnabled by remember { mutableStateOf(ExtractorPrefs.isDashAdaptiveEnabled()) }

    var visionOsVer by remember { mutableStateOf(ExtractorPrefs.getVisionOsVersion()) }
    var iosVer by remember { mutableStateOf(ExtractorPrefs.getIosVersion()) }
    var webVer by remember { mutableStateOf(ExtractorPrefs.getWebVersion()) }

    var logTagFilter by remember { mutableStateOf("all") }

    val healthCards = remember(refreshTick) {
        listOf(
            ClientHealthRegistry.get(
                ClientHealthRegistry.CLIENT_VISIONOS_PROG,
                "VISIONOS Progressive",
                ExtractorPrefs.getVisionOsVersion()
            ),
            ClientHealthRegistry.get(
                ClientHealthRegistry.CLIENT_VISIONOS_HLS,
                "VISIONOS HLS",
                ExtractorPrefs.getVisionOsVersion()
            ),
            ClientHealthRegistry.get(
                ClientHealthRegistry.CLIENT_IOS_HLS,
                "IOS HLS",
                ExtractorPrefs.getIosVersion()
            ),
            ClientHealthRegistry.get(
                ClientHealthRegistry.CLIENT_WEB_SEARCH,
                "WEB (Search / Home / Comments)",
                ExtractorPrefs.getWebVersion()
            )
        )
    }

    val logs = remember(refreshTick, logTagFilter) {
        DiagnosticLogger.getRecentEntries(logTagFilter)
    }

    fun buildSanitizedReport(): String {
        val pkgInfo = try {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "1.6"
        } catch (_: Exception) { "1.6" }
        val sb = StringBuilder()
        sb.appendLine("=== MeTube Diagnostics Report ===")
        sb.appendLine("App Version: $pkgInfo")
        sb.appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL}")
        sb.appendLine("Android: ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
        sb.appendLine("Client Versions: VISIONOS=${ExtractorPrefs.getVisionOsVersion()}, IOS=${ExtractorPrefs.getIosVersion()}, WEB=${ExtractorPrefs.getWebVersion()}")
        sb.appendLine("ForceFresh=${ExtractorPrefs.isForceFreshResolve()}, LiveHUD=${VideoPlayerManager.liveHudEnabled.value}")
        MeTubeApplication.readLastCrash(context)?.let { crash ->
            sb.appendLine("\n--- Last Crash ---")
            sb.appendLine(crash.take(3000))
        }
        sb.appendLine("\n--- Client Health ---")
        healthCards.forEach { c ->
            val breaker = if (c.clientId == ClientHealthRegistry.CLIENT_WEB_SEARCH) "-" else {
                val st = TierCircuitBreaker.getState(c.clientId)
                val fails = TierCircuitBreaker.getConsecutiveFailures(c.clientId)
                "$st ($fails fails)"
            }
            sb.appendLine("${c.displayName}: ver=${c.configuredVersion}, res=${c.lastResult}, playability=${c.playabilityStatus}, http=${c.httpStatus ?: "-"}, lat=${c.latencyMs}ms, V=${c.videoFormatCount}, A=${c.audioFormatCount}, HLS=${c.hasHlsManifest}, breaker=$breaker")
        }
        sb.appendLine("\n--- Last 100 Logs ---")
        DiagnosticLogger.getRecentEntries().take(100).forEach { e ->
            sb.appendLine("[${e.formattedTime}][${e.tag}][${e.tierId}][${e.status}] ${e.probeResult}")
        }
        return DiagnosticSanitizer.sanitize(sb.toString())
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = true)
    ) {
        Surface(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding()
                .padding(12.dp),
            shape = RoundedCornerShape(16.dp),
            color = YtBackground
        ) {
            Column(modifier = Modifier.fillMaxSize().padding(14.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text("Developer Options", color = YtTextPrimary, fontSize = 18.sp, fontWeight = FontWeight.Bold)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextButton(onClick = { refreshTick++ }) {
                            Text("Refresh", color = YtPrimaryRed, fontSize = 12.sp)
                        }
                        IconButton(onClick = onDismiss) {
                            Icon(Icons.Default.Close, contentDescription = "Close", tint = YtTextPrimary)
                        }
                    }
                }

                Column(
                    modifier = Modifier
                        .weight(1f)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    // 1. Live Playback HUD & Export Diagnostics
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(YtSurface)
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Live Playback HUD", color = YtTextPrimary, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                            Text("Show tier, resolution, bitrate & dropped frames over video", color = YtTextSecondary, fontSize = 11.sp)
                        }
                        Switch(
                            checked = liveHudEnabled,
                            onCheckedChange = { VideoPlayerManager.setLiveHudEnabled(it) },
                            colors = SwitchDefaults.colors(checkedThumbColor = Color.White, checkedTrackColor = YtPrimaryRed)
                        )
                    }

                    Button(
                        onClick = {
                            val report = buildSanitizedReport()
                            val intent = Intent(Intent.ACTION_SEND).apply {
                                type = "text/plain"
                                putExtra(Intent.EXTRA_SUBJECT, "MeTube Diagnostics Report")
                                putExtra(Intent.EXTRA_TEXT, report)
                            }
                            context.startActivity(Intent.createChooser(intent, "Export Diagnostics"))
                        },
                        colors = ButtonDefaults.buttonColors(containerColor = YtPrimaryRed),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("Export Diagnostics Report", color = Color.White, fontWeight = FontWeight.Bold)
                    }

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(YtSurface)
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Adaptive DASH (Synthetic MPD)", color = YtTextPrimary, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                            Text("Enable ABR DashMediaSource with automatic progressive fallback", color = YtTextSecondary, fontSize = 11.sp)
                        }
                        Switch(
                            checked = dashEnabled,
                            onCheckedChange = {
                                dashEnabled = it
                                ExtractorPrefs.setDashAdaptiveEnabled(it)
                            },
                            colors = SwitchDefaults.colors(checkedThumbColor = Color.White, checkedTrackColor = YtPrimaryRed)
                        )
                    }

                    // 2. Client Health Dashboard
                    SectionHeader("Client Health Dashboard")
                    healthCards.forEach { card ->
                        val breakerState = if (card.clientId == ClientHealthRegistry.CLIENT_WEB_SEARCH) null else TierCircuitBreaker.getState(card.clientId)
                        val failCount = if (card.clientId == ClientHealthRegistry.CLIENT_WEB_SEARCH) 0 else TierCircuitBreaker.getConsecutiveFailures(card.clientId)
                        val badgeColor = when {
                            breakerState == CircuitState.OPEN || card.lastResult == "FAIL" -> Color(0xFFE53935)
                            breakerState == CircuitState.HALF_OPEN || card.lastResult == "IDLE" -> Color(0xFFFFB300)
                            else -> Color(0xFF43A047)
                        }
                        val lastOkStr = if (card.lastSuccessMs > 0L) {
                            SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date(card.lastSuccessMs))
                        } else "-"

                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .background(YtSurface)
                                .padding(10.dp),
                            verticalArrangement = Arrangement.spacedBy(3.dp)
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Box(modifier = Modifier.size(10.dp).clip(CircleShape).background(badgeColor))
                                Spacer(modifier = Modifier.width(8.dp))
                                Text(card.displayName, color = YtTextPrimary, fontSize = 13.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                                Text("v${card.configuredVersion} · ${card.lastResult}", color = YtTextSecondary, fontSize = 11.sp)
                            }
                            Text(
                                "playability=${card.playabilityStatus} | HTTP=${card.httpStatus ?: "-"} | ${card.latencyMs}ms | lastOK=$lastOkStr",
                                color = YtTextSecondary,
                                fontSize = 11.sp
                            )
                            Text(
                                "formats: V=${card.videoFormatCount}, A=${card.audioFormatCount}, HLS=${card.hasHlsManifest} | breaker=${breakerState ?: "N/A"} ($failCount fails)",
                                color = YtTextSecondary,
                                fontSize = 11.sp
                            )
                            if (card.lastError.isNotBlank()) {
                                Text("lastErr: ${DiagnosticSanitizer.sanitize(card.lastError)}", color = Color(0xFFFF8A80), fontSize = 11.sp)
                            }
                        }
                    }

                    OutlinedButton(
                        onClick = {
                            TierCircuitBreaker.resetAll()
                            ClientHealthRegistry.clearAll()
                            refreshTick++
                            Toast.makeText(context, "Breakers & health reset", Toast.LENGTH_SHORT).show()
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("Reset Circuit Breakers", color = YtTextPrimary, fontSize = 12.sp)
                    }

                    // 3. Test All Clients (2 MB Ranged Probe)
                    SectionHeader("Test All Clients (2 MB Probe)")
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = testVideoId,
                            onValueChange = { testVideoId = it.trim() },
                            label = { Text("Video ID", fontSize = 11.sp) },
                            singleLine = true,
                            modifier = Modifier.weight(1f),
                            colors = OutlinedTextFieldDefaults.colors(
                                focusedTextColor = YtTextPrimary,
                                unfocusedTextColor = YtTextPrimary,
                                focusedBorderColor = YtPrimaryRed,
                                unfocusedBorderColor = YtTextSecondary
                            )
                        )
                        Button(
                            enabled = !isProbing && testVideoId.isNotBlank(),
                            onClick = {
                                isProbing = true
                                scope.launch {
                                    probeReports = VideoStreamResolver.probeAllClients(testVideoId)
                                    isProbing = false
                                    refreshTick++
                                }
                            },
                            colors = ButtonDefaults.buttonColors(containerColor = YtPrimaryRed)
                        ) {
                            Text(if (isProbing) "Testing..." else "Test All", color = Color.White, fontSize = 12.sp)
                        }
                    }
                    probeReports.forEach { r ->
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(8.dp))
                                .background(YtSurfaceVariant)
                                .padding(8.dp)
                        ) {
                            Text("${r.displayName} · ${r.playabilityStatus} (HTTP ${r.httpStatus ?: "-"}, ${r.latencyMs}ms)", color = YtTextPrimary, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                            Text("V=${r.videoFormats} A=${r.audioFormats} HLS=${r.hasHls} | ${r.stoppedAtNote}", color = YtTextSecondary, fontSize = 11.sp)
                        }
                    }

                    // 4. Editable Client Versions
                    SectionHeader("Client Versions")
                    OutlinedTextField(
                        value = visionOsVer,
                        onValueChange = { visionOsVer = it },
                        label = { Text("VISIONOS Version", fontSize = 11.sp) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                        colors = OutlinedTextFieldDefaults.colors(focusedTextColor = YtTextPrimary, unfocusedTextColor = YtTextPrimary)
                    )
                    OutlinedTextField(
                        value = iosVer,
                        onValueChange = { iosVer = it },
                        label = { Text("IOS Version", fontSize = 11.sp) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                        colors = OutlinedTextFieldDefaults.colors(focusedTextColor = YtTextPrimary, unfocusedTextColor = YtTextPrimary)
                    )
                    OutlinedTextField(
                        value = webVer,
                        onValueChange = { webVer = it },
                        label = { Text("WEB Version (Search/Home)", fontSize = 11.sp) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                        colors = OutlinedTextFieldDefaults.colors(focusedTextColor = YtTextPrimary, unfocusedTextColor = YtTextPrimary)
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            onClick = {
                                ExtractorPrefs.setVisionOsVersion(visionOsVer)
                                ExtractorPrefs.setIosVersion(iosVer)
                                ExtractorPrefs.setWebVersion(webVer)
                                refreshTick++
                                Toast.makeText(context, "Versions saved", Toast.LENGTH_SHORT).show()
                            },
                            colors = ButtonDefaults.buttonColors(containerColor = YtPrimaryRed),
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("Save Versions", color = Color.White, fontSize = 12.sp)
                        }
                        OutlinedButton(
                            onClick = {
                                ExtractorPrefs.resetVersionDefaults()
                                visionOsVer = ExtractorPrefs.getVisionOsVersion()
                                iosVer = ExtractorPrefs.getIosVersion()
                                webVer = ExtractorPrefs.getWebVersion()
                                refreshTick++
                                Toast.makeText(context, "Reset to defaults", Toast.LENGTH_SHORT).show()
                            },
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("Reset Defaults", color = YtTextPrimary, fontSize = 12.sp)
                        }
                    }

                    // 5. Identity Tools
                    SectionHeader("Identity Tools")
                    val vTok = ExtractorPrefs.getVisitorData()
                    val iTok = ExtractorPrefs.getIosVisitorData()
                    Text(
                        "VISIONOS visitorData: ${if (vTok.isNullOrBlank()) "None" else "Set (${vTok.length} chars)"}",
                        color = YtTextSecondary,
                        fontSize = 12.sp
                    )
                    Text(
                        "IOS visitorData: ${if (iTok.isNullOrBlank()) "None" else "Set (${iTok.length} chars)"}",
                        color = YtTextSecondary,
                        fontSize = 12.sp
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(
                            onClick = {
                                ExtractorPrefs.clearVisitorData()
                                refreshTick++
                            },
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("Clear VISIONOS ID", color = YtTextPrimary, fontSize = 11.sp)
                        }
                        OutlinedButton(
                            onClick = {
                                ExtractorPrefs.clearIosVisitorData()
                                refreshTick++
                            },
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("Clear IOS ID", color = YtTextPrimary, fontSize = 11.sp)
                        }
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("Force fresh resolve on every play", color = YtTextPrimary, fontSize = 13.sp, modifier = Modifier.weight(1f))
                        Switch(
                            checked = forceFresh,
                            onCheckedChange = {
                                forceFresh = it
                                ExtractorPrefs.setForceFreshResolve(it)
                            },
                            colors = SwitchDefaults.colors(checkedThumbColor = Color.White, checkedTrackColor = YtPrimaryRed)
                        )
                    }

                    // 6. Log Viewer (500-entry sanitized ring buffer)
                    SectionHeader("Log Viewer (${logs.size} / ${DiagnosticLogger.MAX_ENTRIES})")
                    Row(
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        listOf("all", "network", "media", "player").forEach { tag ->
                            val selected = tag == logTagFilter
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(if (selected) YtPrimaryRed else YtSurfaceVariant)
                                    .clickable { logTagFilter = tag }
                                    .padding(horizontal = 10.dp, vertical = 5.dp)
                            ) {
                                Text(tag.uppercase(), color = Color.White, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                            }
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(
                            onClick = {
                                val text = logs.joinToString("\n") { "[${it.formattedTime}][${it.tag}][${it.status}] ${it.probeResult}" }
                                val sanitized = DiagnosticSanitizer.sanitize(text)
                                val cm = context.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
                                if (cm != null) {
                                    val clip = android.content.ClipData.newPlainText("MeTube Logs", sanitized)
                                    if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
                                        clip.description.extras = android.os.PersistableBundle().apply {
                                            putBoolean(android.content.ClipDescription.EXTRA_IS_SENSITIVE, true)
                                        }
                                    }
                                    cm.setPrimaryClip(clip)
                                } else {
                                    clipboard.setText(AnnotatedString(sanitized))
                                }
                                Toast.makeText(context, "Copied sanitized logs", Toast.LENGTH_SHORT).show()
                            },
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("Copy Logs", color = YtTextPrimary, fontSize = 12.sp)
                        }
                        OutlinedButton(
                            onClick = {
                                val text = logs.joinToString("\n") { "[${it.formattedTime}][${it.tag}][${it.status}] ${it.probeResult}" }
                                val sendIntent = Intent(Intent.ACTION_SEND).apply {
                                    type = "text/plain"
                                    putExtra(Intent.EXTRA_TEXT, DiagnosticSanitizer.sanitize(text))
                                }
                                context.startActivity(Intent.createChooser(sendIntent, "Share Logs"))
                            },
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("Share Logs", color = YtTextPrimary, fontSize = 12.sp)
                        }
                    }
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(8.dp))
                            .background(Color(0xFF0E0E0E))
                            .padding(8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        if (logs.isEmpty()) {
                            Text("No logs yet", color = YtTextSecondary, fontSize = 11.sp, fontFamily = FontFamily.Monospace)
                        } else {
                            logs.take(120).forEach { e ->
                                Text(
                                    text = "[${e.formattedTime}][${e.tag}][${e.status}] ${e.probeResult}",
                                    color = YtTextSecondary,
                                    fontSize = 10.sp,
                                    fontFamily = FontFamily.Monospace
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SectionHeader(title: String) {
    Text(
        text = title,
        color = YtPrimaryRed,
        fontSize = 14.sp,
        fontWeight = FontWeight.Bold,
        modifier = Modifier.padding(top = 4.dp)
    )
}
