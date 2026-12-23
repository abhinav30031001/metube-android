package com.metube.player.ui.screens

import android.widget.Toast
import kotlinx.coroutines.launch
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.imageLoader
import com.metube.player.data.local.ExtractorPrefs
import com.metube.player.data.local.ImportMode
import com.metube.player.data.local.LibraryStore
import com.metube.player.data.local.SubscriptionImporter
import com.metube.player.data.network.AppUpdater
import com.metube.player.data.network.YouTubeVideoExtractor
import com.metube.player.player.VideoPlayerManager
import com.metube.player.ui.components.DeveloperOptionsDialog
import com.metube.player.ui.theme.ThemeMode
import com.metube.player.ui.theme.YtPrimaryRed
import java.io.ByteArrayOutputStream
import java.io.FileOutputStream
import java.util.Locale

@Composable
fun SettingsScreen(
    onBack: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val themeModeKey by ExtractorPrefs.themeModeFlow.collectAsState()
    var autoplay by remember { mutableStateOf(ExtractorPrefs.getDefaultAutoplay()) }
    var speed by remember { mutableStateOf(ExtractorPrefs.getDefaultSpeed()) }
    var wifiQuality by remember { mutableStateOf(ExtractorPrefs.getWifiQuality()) }
    var mobileQuality by remember { mutableStateOf(ExtractorPrefs.getMobileQuality()) }
    var captionsOn by remember { mutableStateOf(ExtractorPrefs.isCaptionsDefaultEnabled()) }
    var captionLang by remember { mutableStateOf(ExtractorPrefs.getDefaultCaptionLang()) }
    var bgPlay by remember { mutableStateOf(ExtractorPrefs.isBackgroundPlayDefault()) }
    var skipSilence by remember { mutableStateOf(ExtractorPrefs.isSkipSilenceEnabled()) }
    var dataSaver by remember { mutableStateOf(ExtractorPrefs.isDataSaverEnabled()) }
    var extremeDataSaver by remember { mutableStateOf(ExtractorPrefs.isExtremeDataSaverEnabled()) }
    var subCheckHours by remember { mutableStateOf(ExtractorPrefs.getSubCheckIntervalHours()) }
    var incognito by remember { mutableStateOf(ExtractorPrefs.isIncognitoEnabled()) }
    var wifiOnlyDownloads by remember { mutableStateOf(ExtractorPrefs.isWifiOnlyDownloads()) }
    var dynamicColor by remember { mutableStateOf(ExtractorPrefs.isDynamicColorEnabled()) }
    var captionSizeSp by remember { mutableStateOf(ExtractorPrefs.getCaptionSizeSp()) }
    var captionBgAlpha by remember { mutableStateOf(ExtractorPrefs.getCaptionBgAlpha()) }
    var showCapSizeDialog by remember { mutableStateOf(false) }
    var showCapBgDialog by remember { mutableStateOf(false) }
    var showSubCheckDialog by remember { mutableStateOf(false) }
    var sbCategories by remember { mutableStateOf(ExtractorPrefs.getSponsorBlockCategories()) }
    var rydOn by remember { mutableStateOf(ExtractorPrefs.isRydDefaultEnabled()) }

    var showThemeDialog by remember { mutableStateOf(false) }
    var showSpeedDialog by remember { mutableStateOf(false) }
    var showWifiQDialog by remember { mutableStateOf(false) }
    var showMobileQDialog by remember { mutableStateOf(false) }
    var showSbDialog by remember { mutableStateOf(false) }
    var showDevOptions by remember { mutableStateOf(false) }
    var aboutTapCount by remember { mutableStateOf(0) }
    var pendingImportJson by remember { mutableStateOf<String?>(null) }
    var importPassphrase by remember { mutableStateOf("") }
    var showExportPassDialog by remember { mutableStateOf(false) }
    var exportPassphrase by remember { mutableStateOf("") }
    var pendingExportPassphrase by remember { mutableStateOf("") }
    val screenPrivacy by ExtractorPrefs.screenPrivacyFlow.collectAsState()

    val exportLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        if (uri != null) {
            val auth = uri.authority?.lowercase(Locale.US) ?: ""
            if (uri.scheme != "content" || (!auth.endsWith(".documents") && !auth.contains("externalstorage"))) {
                Toast.makeText(context, "Blocked: untrusted export provider", Toast.LENGTH_SHORT).show()
                return@rememberLauncherForActivityResult
            }
            try {
                context.contentResolver.openFileDescriptor(uri, "w")?.use { pfd ->
                    FileOutputStream(pfd.fileDescriptor).use { out ->
                        val payload = if (pendingExportPassphrase.isNotBlank()) {
                            LibraryStore.exportEncryptedBackup(pendingExportPassphrase)
                        } else {
                            LibraryStore.exportBackupJson()
                        }
                        pendingExportPassphrase = ""
                        out.write(payload.toByteArray(Charsets.UTF_8))
                    }
                }
                Toast.makeText(context, "Backup exported!", Toast.LENGTH_SHORT).show()
            } catch (e: Exception) {
                Toast.makeText(context, "Export failed: ${e.message}", Toast.LENGTH_SHORT).show()
            }
        }
    }

    val importLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            try {
                val input = context.contentResolver.openInputStream(uri) ?: return@rememberLauncherForActivityResult
                val buf = ByteArrayOutputStream()
                val chunk = ByteArray(8192)
                var total = 0
                input.use { stream ->
                    while (true) {
                        val n = stream.read(chunk)
                        if (n <= 0) break
                        total += n
                        if (total > 15 * 1024 * 1024) {
                            Toast.makeText(context, "Backup file too large", Toast.LENGTH_SHORT).show()
                            return@rememberLauncherForActivityResult
                        }
                        buf.write(chunk, 0, n)
                    }
                }
                pendingImportJson = buf.toString(Charsets.UTF_8.name())
            } catch (e: Exception) {
                Toast.makeText(context, "Import failed: ${e.message}", Toast.LENGTH_SHORT).show()
            }
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .statusBarsPadding()
                .padding(horizontal = 4.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = onBack) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back", tint = MaterialTheme.colorScheme.onBackground)
            }
            Text(
                text = "Settings",
                color = MaterialTheme.colorScheme.onBackground,
                fontSize = 19.sp,
                fontWeight = FontWeight.Bold
            )
        }

        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(bottom = 120.dp)
        ) {
            item { SettingsSectionHeader("Appearance") }
            item {
                SettingsRow(
                    title = "Theme",
                    subtitle = ThemeMode.fromKey(themeModeKey).name.lowercase().replaceFirstChar { it.uppercase() },
                    onClick = { showThemeDialog = true }
                )
            }

            item { SettingsSectionHeader("Playback") }
            item {
                SettingsToggleRow("Autoplay next video", autoplay) {
                    autoplay = it
                    ExtractorPrefs.setDefaultAutoplay(it)
                    VideoPlayerManager.setAutoplayEnabled(it)
                }
            }
            item {
                SettingsRow("Default playback speed", "${speed}x") { showSpeedDialog = true }
            }
            item {
                SettingsRow("Video quality on Wi-Fi", wifiQuality) { showWifiQDialog = true }
            }
            item {
                SettingsRow("Video quality on mobile data", mobileQuality) { showMobileQDialog = true }
            }
            item {
                SettingsToggleRow("Background play", bgPlay) {
                    bgPlay = it
                    ExtractorPrefs.setBackgroundPlayDefault(it)
                    VideoPlayerManager.setBackgroundPlay(it)
                }
                SettingsToggleRow("Skip silence", skipSilence) {
                    skipSilence = it
                    VideoPlayerManager.setSkipSilence(it)
                }
                SettingsToggleRow("Data saver (cap mobile data to 480p)", dataSaver) {
                    dataSaver = it
                    VideoPlayerManager.setDataSaverEnabled(it)
                    if (!it && extremeDataSaver) {
                        extremeDataSaver = false
                        VideoPlayerManager.setExtremeDataSaverEnabled(false)
                    }
                }
                SettingsToggleRow("Extreme data saver (240p, no preloads)", extremeDataSaver) {
                    extremeDataSaver = it
                    VideoPlayerManager.setExtremeDataSaverEnabled(it)
                    if (it) dataSaver = true
                }
                SettingsToggleRow("Wi-Fi only downloads", wifiOnlyDownloads) {
                    wifiOnlyDownloads = it
                    ExtractorPrefs.setWifiOnlyDownloads(it)
                }
                SettingsToggleRow("Incognito mode (pause history & recommendations)", incognito) {
                    incognito = it
                    ExtractorPrefs.setIncognitoEnabled(it)
                }
                val subLabel = when (subCheckHours) {
                    0 -> "Off"
                    24 -> "Daily"
                    else -> "Every ${subCheckHours}h"
                }
                SettingsRow("Subscription background checks", subLabel) { showSubCheckDialog = true }
            }

            item { SettingsSectionHeader("Captions & Enhancements") }
            item {
                SettingsToggleRow("Captions on by default", captionsOn) {
                    captionsOn = it
                    ExtractorPrefs.setCaptionsDefaultEnabled(it)
                }
            }
            item {
                SettingsRow("Preferred caption language", captionLang) {
                    val next = when (captionLang) {
                        "en" -> "hi"
                        "hi" -> "es"
                        else -> "en"
                    }
                    captionLang = next
                    ExtractorPrefs.setDefaultCaptionLang(next)
                }
            }
            item {
            }
            item {
            }

            item { SettingsSectionHeader("Data & Backup") }
            item {
                val integrity = remember(context) { com.metube.player.security.AppIntegrityGuard.assess(context) }
                SettingsRow(
                    "Security & integrity",
                    "${integrity.summaryLabel} · Cert ${integrity.signingCertSha256}"
                ) {
                    Toast.makeText(context, integrity.summaryLabel, Toast.LENGTH_SHORT).show()
                }
                SettingsToggleRow("Screen privacy (block screenshots)", screenPrivacy) {
                    ExtractorPrefs.setScreenPrivacyEnabled(it)
                }
                val clearCacheScope = rememberCoroutineScope()
                SettingsRow("Clear cache & reset guest session", "Rotate visitor ID and clear feed, API, and image caches") {
                    YouTubeVideoExtractor.clearCaches()
                    runCatching {
                        val loader = coil.Coil.imageLoader(context)
                        loader.memoryCache?.clear()
                        clearCacheScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                            runCatching { loader.diskCache?.clear() }
                        }
                    }
                    Toast.makeText(context, "Caches cleared", Toast.LENGTH_SHORT).show()
                }
            }
            item {
                var showClearHistoryConfirm by remember { mutableStateOf(false) }
                var showClearSearchConfirm by remember { mutableStateOf(false) }
                SettingsRow("Clear watch history", "Remove all watch history items") {
                    showClearHistoryConfirm = true
                }
                SettingsRow("Clear search history", "Remove all saved search queries") {
                    showClearSearchConfirm = true
                }
                if (showClearHistoryConfirm) {
                    AlertDialog(
                        onDismissRequest = { showClearHistoryConfirm = false },
                        containerColor = MaterialTheme.colorScheme.surface,
                        title = { Text("Clear watch history?") },
                        text = { Text("This removes all local watch history items from this device.") },
                        confirmButton = {
                            TextButton(onClick = {
                                showClearHistoryConfirm = false
                                LibraryStore.clearHistory()
                                Toast.makeText(context, "Watch history cleared", Toast.LENGTH_SHORT).show()
                            }) { Text("Clear", color = YtPrimaryRed) }
                        },
                        dismissButton = {
                            TextButton(onClick = { showClearHistoryConfirm = false }) { Text("Cancel") }
                        }
                    )
                }
                if (showClearSearchConfirm) {
                    AlertDialog(
                        onDismissRequest = { showClearSearchConfirm = false },
                        containerColor = MaterialTheme.colorScheme.surface,
                        title = { Text("Clear search history?") },
                        text = { Text("This removes all saved search queries from this device.") },
                        confirmButton = {
                            TextButton(onClick = {
                                showClearSearchConfirm = false
                                LibraryStore.clearSearchHistory()
                                Toast.makeText(context, "Search history cleared", Toast.LENGTH_SHORT).show()
                            }) { Text("Clear", color = YtPrimaryRed) }
                        },
                        dismissButton = {
                            TextButton(onClick = { showClearSearchConfirm = false }) { Text("Cancel") }
                        }
                    )
                }
            }
            item {
                SettingsRow("Export backup (JSON)", "Save Watch Later, Subscriptions, History & Playlists") {
                    exportLauncher.launch("metube_backup.json")
                }
            }
            item {
                SettingsRow("Restore backup (JSON)", "Import a previously exported MeTube backup") {
                    importLauncher.launch(arrayOf("application/json", "*/*"))
                }
            }

            item { SettingsSectionHeader("About") }
            item {
                val updateScope = rememberCoroutineScope()
                val currentAppVersion = remember { AppUpdater.getCurrentVersionName(context) }
                var checkingUpdate by remember { mutableStateOf(false) }
                var updateStatus by remember { mutableStateOf<String?>(null) }
                var availableUpdate by remember { mutableStateOf<AppUpdater.UpdateInfo?>(null) }
                var downloadingUpdate by remember { mutableStateOf(false) }
                var downloadPct by remember { mutableIntStateOf(0) }
                var updateErr by remember { mutableStateOf<String?>(null) }

                SettingsRow(
                    title = "Check for updates",
                    subtitle = updateStatus ?: "Current version: v$currentAppVersion"
                ) {
                    if (checkingUpdate || downloadingUpdate) return@SettingsRow
                    checkingUpdate = true
                    updateStatus = "Checking GitHub Releases…"
                    updateErr = null
                    updateScope.launch {
                        when (val res = AppUpdater.checkForUpdate(context)) {
                            is AppUpdater.CheckResult.Available -> {
                                availableUpdate = res.info
                                updateStatus = "Update v${res.info.versionName} available"
                            }
                            is AppUpdater.CheckResult.UpToDate -> {
                                updateStatus = "You're up to date (v${res.currentVersion})"
                                Toast.makeText(context, "MeTube is up to date", Toast.LENGTH_SHORT).show()
                            }
                            is AppUpdater.CheckResult.Error -> {
                                updateStatus = res.message
                            }
                        }
                        checkingUpdate = false
                    }
                }

                availableUpdate?.let { info ->
                    AlertDialog(
                        onDismissRequest = { if (!downloadingUpdate) { availableUpdate = null; updateErr = null } },
                        containerColor = MaterialTheme.colorScheme.surface,
                        title = { Text("Update available (v${info.versionName})", fontWeight = FontWeight.Bold) },
                        text = {
                            Column(
                                modifier = Modifier.verticalScroll(rememberScrollState()),
                                verticalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                val sizeText = if (info.apkSizeBytes > 0L) {
                                    val mb = info.apkSizeBytes / (1024.0 * 1024.0)
                                    String.format(Locale.US, "%.1f MB", mb)
                                } else {
                                    "Verified APK"
                                }
                                Text(
                                    text = "Installed: v$currentAppVersion  •  New: ${info.tagName} ($sizeText)",
                                    fontSize = 12.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                if (info.releaseNotes.isNotBlank()) {
                                    Text(
                                        text = info.releaseNotes,
                                        fontSize = 12.sp,
                                        color = MaterialTheme.colorScheme.onSurface,
                                        lineHeight = 17.sp
                                    )
                                }
                                if (downloadingUpdate) {
                                    Spacer(modifier = Modifier.height(4.dp))
                                    LinearProgressIndicator(
                                        progress = { (downloadPct / 100f).coerceIn(0f, 1f) },
                                        modifier = Modifier.fillMaxWidth(),
                                        color = YtPrimaryRed,
                                        trackColor = MaterialTheme.colorScheme.surfaceVariant
                                    )
                                    Text(
                                        text = if (downloadPct < 100) "Downloading & verifying… $downloadPct%" else "Verified! Opening installer…",
                                        fontSize = 11.sp,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                updateErr?.let { err ->
                                    Text(err, color = YtPrimaryRed, fontSize = 12.sp)
                                }
                            }
                        },
                        confirmButton = {
                            TextButton(
                                enabled = !downloadingUpdate,
                                onClick = {
                                    updateErr = null
                                    downloadingUpdate = true
                                    downloadPct = 0
                                    updateScope.launch {
                                        val res = AppUpdater.downloadAndVerify(context, info) { pct ->
                                            downloadPct = pct
                                        }
                                        downloadingUpdate = false
                                        res.onSuccess { apkFile ->
                                            when (val install = AppUpdater.launchInstall(context, apkFile)) {
                                                is AppUpdater.InstallResult.Launched -> availableUpdate = null
                                                is AppUpdater.InstallResult.PermissionSettingsOpened -> {
                                                    Toast.makeText(
                                                        context,
                                                        "Allow installs from this app, then tap Update Now again.",
                                                        Toast.LENGTH_LONG
                                                    ).show()
                                                }
                                                is AppUpdater.InstallResult.Error -> updateErr = install.message
                                            }
                                        }.onFailure { err ->
                                            updateErr = err.message ?: "Update failed"
                                        }
                                    }
                                }
                            ) {
                                Text(
                                    text = if (downloadingUpdate) "Downloading…" else "Update Now",
                                    color = YtPrimaryRed,
                                    fontWeight = FontWeight.Bold
                                )
                            }
                        },
                        dismissButton = {
                            if (!downloadingUpdate) {
                                TextButton(onClick = { availableUpdate = null; updateErr = null }) { Text("Later") }
                            }
                        }
                    )
                }
            }
            item {
                SettingsRow(
                    title = "MeTube",
                    subtitle = "Guest-mode YouTube client · Tap 7 times for Developer Options"
                ) {
                    if (ExtractorPrefs.isDevOptionsUnlocked()) {
                        showDevOptions = true
                    } else {
                        aboutTapCount++
                        val left = 7 - aboutTapCount
                        if (left <= 0) {
                            ExtractorPrefs.setDevOptionsUnlocked(true)
                            aboutTapCount = 0
                            showDevOptions = true
                        } else if (left <= 4) {
                            Toast.makeText(context, "$left steps away from Developer Options", Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            }
        }
    }

    if (showThemeDialog) {
        ChoiceDialog(
            title = "Theme",
            options = ThemeMode.entries.map { it.key to it.name.lowercase().replaceFirstChar { c -> c.uppercase() } },
            selectedKey = themeModeKey,
            onDismiss = { showThemeDialog = false },
            onSelect = { key ->
                ExtractorPrefs.setThemeMode(key)
                showThemeDialog = false
            }
        )
    }

    if (showSpeedDialog) {
        val speeds = listOf("0.5", "0.75", "1.0", "1.25", "1.5", "2.0", "2.5", "3.0")
        ChoiceDialog(
            title = "Default playback speed",
            options = speeds.map { it to "${it}x" },
            selectedKey = speed.toString(),
            onDismiss = { showSpeedDialog = false },
            onSelect = { key ->
                val v = key.toFloatOrNull() ?: 1.0f
                speed = v
                ExtractorPrefs.setDefaultSpeed(v)
                VideoPlayerManager.setPlaybackSpeed(v)
                showSpeedDialog = false
            }
        )
    }

    if (showCapSizeDialog) {
        ChoiceDialog(
            title = "Caption size",
            options = listOf("14" to "Small (14 sp)", "16" to "Normal (16 sp)", "20" to "Large (20 sp)"),
            selectedKey = captionSizeSp.toInt().toString(),
            onSelect = { key ->
                val sp = key.toFloatOrNull() ?: 16f
                captionSizeSp = sp
                ExtractorPrefs.setCaptionSizeSp(sp)
                showCapSizeDialog = false
            },
            onDismiss = { showCapSizeDialog = false }
        )
    }

    if (showCapBgDialog) {
        ChoiceDialog(
            title = "Caption background",
            options = listOf("0.0" to "Transparent", "0.55" to "Semi-dark", "0.85" to "Dark"),
            selectedKey = if (captionBgAlpha <= 0.05f) "0.0" else if (captionBgAlpha <= 0.65f) "0.55" else "0.85",
            onSelect = { key ->
                val a = key.toFloatOrNull() ?: 0.72f
                captionBgAlpha = a
                ExtractorPrefs.setCaptionBgAlpha(a)
                showCapBgDialog = false
            },
            onDismiss = { showCapBgDialog = false }
        )
    }

    if (showSubCheckDialog) {
        val opts = listOf("0" to "Off", "6" to "Every 6 hours", "12" to "Every 12 hours", "24" to "Daily (battery friendly)")
        ChoiceDialog(
            title = "Subscription background checks",
            options = opts,
            selectedKey = subCheckHours.toString(),
            onSelect = { key ->
                val hrs = key.toIntOrNull() ?: 0
                subCheckHours = hrs
                ExtractorPrefs.setSubCheckIntervalHours(hrs)
                com.metube.player.data.local.SubscriptionCheckJobService.scheduleOrCancel(context, hrs)
                showSubCheckDialog = false
            },
            onDismiss = { showSubCheckDialog = false }
        )
    }

    if (showWifiQDialog) {
        val qs = listOf("Auto", "2160p", "1440p", "1080p", "720p", "480p")
        ChoiceDialog(
            title = "Wi-Fi video quality",
            options = qs.map { it to it },
            selectedKey = wifiQuality,
            onDismiss = { showWifiQDialog = false },
            onSelect = {
                wifiQuality = it
                ExtractorPrefs.setWifiQuality(it)
                showWifiQDialog = false
            }
        )
    }

    if (showMobileQDialog) {
        val qs = listOf("Auto", "1080p", "720p", "480p", "360p")
        ChoiceDialog(
            title = "Mobile data video quality",
            options = qs.map { it to it },
            selectedKey = mobileQuality,
            onDismiss = { showMobileQDialog = false },
            onSelect = {
                mobileQuality = it
                ExtractorPrefs.setMobileQuality(it)
                showMobileQDialog = false
            }
        )
    }

    if (showSbDialog) {
        val allCats = listOf("sponsor", "selfpromo", "intro", "outro")
        AlertDialog(
            onDismissRequest = { showSbDialog = false },
            containerColor = MaterialTheme.colorScheme.surface,
            title = { Text("SponsorBlock categories") },
            text = {
                Column {
                    allCats.forEach { cat ->
                        val checked = sbCategories.contains(cat)
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    val next = if (checked) sbCategories - cat else sbCategories + cat
                                    sbCategories = next
                                    ExtractorPrefs.setSponsorBlockCategories(next)
                                }
                                .padding(vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Checkbox(checked = checked, onCheckedChange = null)
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(cat.replaceFirstChar { it.uppercase() })
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showSbDialog = false }) { Text("Done", color = YtPrimaryRed) }
            }
        )
    }

    if (showExportPassDialog) {
        AlertDialog(
            onDismissRequest = { showExportPassDialog = false },
            containerColor = MaterialTheme.colorScheme.surface,
            title = { Text("Export Backup") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Enter an optional passphrase to encrypt your backup (AES-256), or leave blank for standard JSON.", fontSize = 13.sp)
                    OutlinedTextField(
                        value = exportPassphrase,
                        onValueChange = { exportPassphrase = it },
                        singleLine = true,
                        label = { Text("Passphrase (optional)") }
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    pendingExportPassphrase = exportPassphrase
                    exportPassphrase = ""
                    showExportPassDialog = false
                    exportLauncher.launch("metube-backup.json")
                }) { Text("Export", color = YtPrimaryRed) }
            },
            dismissButton = {
                TextButton(onClick = { showExportPassDialog = false }) { Text("Cancel") }
            }
        )
    }

    pendingImportJson?.let { raw ->
        val isEncrypted = remember(raw) { LibraryStore.isEncryptedBackup(raw) }
        AlertDialog(
            onDismissRequest = {
                pendingImportJson = null
                importPassphrase = ""
            },
            containerColor = MaterialTheme.colorScheme.surface,
            title = { Text(if (isEncrypted) "Restore Encrypted Backup" else "Restore Backup") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Merge with your existing library or replace it?")
                    if (isEncrypted) {
                        OutlinedTextField(
                            value = importPassphrase,
                            onValueChange = { importPassphrase = it },
                            singleLine = true,
                            label = { Text("Backup passphrase") }
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val res = if (isEncrypted) LibraryStore.importEncryptedBackup(raw, importPassphrase, ImportMode.MERGE)
                    else LibraryStore.importBackupJson(raw, ImportMode.MERGE)
                    pendingImportJson = null
                    importPassphrase = ""
                    Toast.makeText(
                        context,
                        if (res != null) "Merged ${res.watchLaterCount} Watch Later & ${res.subscriptionsCount} channels"
                        else if (isEncrypted) "Wrong passphrase or corrupted backup" else "Invalid backup",
                        Toast.LENGTH_LONG
                    ).show()
                }) { Text("Merge", color = YtPrimaryRed) }
            },
            dismissButton = {
                TextButton(onClick = {
                    val res = if (isEncrypted) LibraryStore.importEncryptedBackup(raw, importPassphrase, ImportMode.REPLACE)
                    else LibraryStore.importBackupJson(raw, ImportMode.REPLACE)
                    pendingImportJson = null
                    importPassphrase = ""
                    Toast.makeText(
                        context,
                        if (res != null) "Restored ${res.watchLaterCount} Watch Later & ${res.subscriptionsCount} channels"
                        else if (isEncrypted) "Wrong passphrase or corrupted backup" else "Invalid backup",
                        Toast.LENGTH_LONG
                    ).show()
                }) { Text("Replace") }
            }
        )
    }

    if (showDevOptions) {
        DeveloperOptionsDialog(onDismiss = { showDevOptions = false })
    }
}

@Composable
private fun SettingsSectionHeader(title: String) {
    Text(
        text = title,
        color = YtPrimaryRed,
        fontSize = 12.5.sp,
        fontWeight = FontWeight.Bold,
        modifier = Modifier.padding(start = 16.dp, top = 16.dp, bottom = 6.dp)
    )
}

@Composable
private fun SettingsRow(title: String, subtitle: String, onClick: () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 12.dp)
    ) {
        Text(title, color = MaterialTheme.colorScheme.onBackground, fontSize = 15.sp, fontWeight = FontWeight.Medium)
        Spacer(modifier = Modifier.height(2.dp))
        Text(subtitle, color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.5.sp)
    }
}

@Composable
private fun SettingsToggleRow(title: String, checked: Boolean, onCheckedChange: (Boolean) -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onCheckedChange(!checked) }
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = title,
            color = MaterialTheme.colorScheme.onBackground,
            fontSize = 15.sp,
            fontWeight = FontWeight.Medium,
            modifier = Modifier.weight(1f)
        )
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            colors = SwitchDefaults.colors(checkedTrackColor = YtPrimaryRed)
        )
    }
}

@Composable
private fun ChoiceDialog(
    title: String,
    options: List<Pair<String, String>>,
    selectedKey: String,
    onDismiss: () -> Unit,
    onSelect: (String) -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = MaterialTheme.colorScheme.surface,
        title = { Text(title) },
        text = {
            Column {
                options.forEach { (k, label) ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onSelect(k) }
                            .padding(vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        RadioButton(selected = k == selectedKey, onClick = { onSelect(k) })
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(label)
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("Close") }
        }
    )
}
