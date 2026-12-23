package com.metube.player.ui.screens

import android.content.Intent
import android.net.Uri
import android.view.ViewGroup
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign
import coil.compose.AsyncImage
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.FileProvider
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.PlayerView
import com.metube.player.data.local.DownloadManager
import com.metube.player.studio.*
import com.metube.player.ui.theme.YtPrimaryRed
import kotlinx.coroutines.delay
import java.io.File
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

@OptIn(UnstableApi::class)
@Composable
fun StudioScreen(
    studioViewModel: StudioViewModel = viewModel()
) {
    val state by studioViewModel.state.collectAsState()
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val downloadedVideos by DownloadManager.downloadedVideos.collectAsState()

    val pendingSeed by StudioNavigationSeed.pendingVideo.collectAsState()
    LaunchedEffect(pendingSeed) {
        pendingSeed?.let { v ->
            StudioNavigationSeed.consume()
            studioViewModel.loadFromPlayerSeed(v)
        }
    }

    var pendingSaveItem by remember { mutableStateOf<StudioExportItem?>(null) }
    var showGuideDialog by remember { mutableStateOf(false) }
    val saveDocLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/octet-stream")
    ) { uri: Uri? ->
        val item = pendingSaveItem
        pendingSaveItem = null
        if (uri != null && item != null) {
            studioViewModel.saveExportToUri(item, uri)
        }
    }

    val csvPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) studioViewModel.importCsvUri(uri)
    }

    val localMediaPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) studioViewModel.importLocalToolFileUri(uri)
    }

    if (showGuideDialog) {
        AlertDialog(
            onDismissRequest = { showGuideDialog = false },
            title = { Text("VideoLimit Studio Guide", fontWeight = FontWeight.Bold) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("• Trim & Clip: Cut up to 60 min (or tap Full Video) in 4K MP4, WebM, M4A, OGG, Opus, WAV, or GIF + HD Thumbnail.", fontSize = 12.5.sp)
                    Text("• 9:16 Short: Turn any clip into a vertical Short with Crop/Fit layout & text overlay.", fontSize = 12.5.sp)
                    Text("• Bulk & ZIP: Load playlists (up to 5,000 videos) or CSV links and export as a ZIP.", fontSize = 12.5.sp)
                    Text("• Creator Tools: Compress, Convert, Remove BG Noise (keeps video), Master Audio, Spectral EQ, Medley Maker & AI Music Check.", fontSize = 12.5.sp)
                }
            },
            confirmButton = {
                TextButton(onClick = { showGuideDialog = false }) { Text("Got it") }
            }
        )
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .statusBarsPadding()
    ) {
        // Header
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .size(34.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(YtPrimaryRed),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Default.ContentCut,
                    contentDescription = null,
                    tint = Color.White,
                    modifier = Modifier.size(18.dp)
                )
            }
            Spacer(modifier = Modifier.width(10.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "VideoLimit Studio",
                    fontSize = 18.sp,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onBackground
                )
                Text(
                    text = "Pro Unlocked · 4K, 60m Clips, 9:16 Shorts & Tools",
                    fontSize = 11.5.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            IconButton(onClick = { showGuideDialog = true }) {
                Icon(
                    imageVector = Icons.Default.HelpOutline,
                    contentDescription = "Studio Guide",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        // Mode Tabs
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 14.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            StudioMode.entries.forEach { mode ->
                val selected = state.activeMode == mode
                val label = if (mode == StudioMode.EXPORTS && state.exports.isNotEmpty()) {
                    "${mode.label} (${state.exports.size})"
                } else mode.label
                FilterChip(
                    selected = selected,
                    onClick = { studioViewModel.setMode(mode) },
                    label = { Text(label, fontSize = 12.5.sp, fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal) },
                    colors = FilterChipDefaults.filterChipColors(
                        selectedContainerColor = YtPrimaryRed,
                        selectedLabelColor = Color.White
                    )
                )
            }
        }

        // Busy Progress Banner
        if (state.isBusy) {
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 4.dp),
                shape = RoundedCornerShape(12.dp),
                color = MaterialTheme.colorScheme.surfaceVariant
            ) {
                Column(modifier = Modifier.padding(12.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp, color = YtPrimaryRed)
                        Spacer(modifier = Modifier.width(10.dp))
                        Text(
                            text = state.busyLabel,
                            fontSize = 12.5.sp,
                            fontWeight = FontWeight.Medium,
                            color = MaterialTheme.colorScheme.onBackground,
                            modifier = Modifier.weight(1f)
                        )
                        Text(
                            text = "${(state.busyProgress * 100).roundToInt()}%",
                            fontSize = 12.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        TextButton(
                            onClick = { studioViewModel.cancelActiveTask() },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                            modifier = Modifier.height(28.dp)
                        ) {
                            Text("Stop", color = YtPrimaryRed, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                        }
                    }
                    Spacer(modifier = Modifier.height(6.dp))
                    LinearProgressIndicator(
                        progress = { (if (state.busyProgress.isNaN()) 0f else state.busyProgress).coerceIn(0f, 1f) },
                        modifier = Modifier.fillMaxWidth().height(4.dp).clip(CircleShape),
                        color = YtPrimaryRed
                    )
                }
            }
        }

        // Status / Error Banners
        state.errorMessage?.let { err ->
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 4.dp)
                    .clickable { studioViewModel.clearMessages() },
                shape = RoundedCornerShape(10.dp),
                color = Color(0xFF4A1818)
            ) {
                Row(modifier = Modifier.padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Default.ErrorOutline, contentDescription = null, tint = Color(0xFFFF8A80), modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(err, color = Color.White, fontSize = 12.sp, modifier = Modifier.weight(1f))
                }
            }
        }
        state.statusMessage?.let { msg ->
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 4.dp)
                    .clickable { studioViewModel.clearMessages() },
                shape = RoundedCornerShape(10.dp),
                color = Color(0xFF173B23)
            ) {
                Row(modifier = Modifier.padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Default.CheckCircle, contentDescription = null, tint = Color(0xFF81C784), modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(msg, color = Color.White, fontSize = 12.sp, modifier = Modifier.weight(1f))
                }
            }
        }

        // Content
        Box(modifier = Modifier.weight(1f)) {
            when (state.activeMode) {
                StudioMode.TRIM_CLIP -> TrimClipTab(
                    state = state,
                    vm = studioViewModel,
                    onPaste = {
                        clipboard.getText()?.text?.let { studioViewModel.updateUrlInput(it) }
                    }
                )
                StudioMode.SHORTS_9_16 -> ShortsConverterTab(state = state, vm = studioViewModel)
                StudioMode.BULK_PLAYLIST -> BulkDownloaderTab(
                    state = state,
                    vm = studioViewModel,
                    onPickCsv = { csvPickerLauncher.launch(arrayOf("text/*", "text/csv", "text/comma-separated-values", "application/csv", "application/octet-stream")) }
                )
                StudioMode.CREATOR_TOOLS -> CreatorToolsTab(
                    state = state,
                    vm = studioViewModel,
                    downloadedVideos = downloadedVideos,
                    onPickLocalFile = { localMediaPickerLauncher.launch(arrayOf("video/*", "audio/*")) }
                )
                StudioMode.EXPORTS -> ExportsTab(
                    exports = state.exports,
                    vaultItems = state.vaultItems,
                    isVaultUnlocked = state.isVaultUnlocked,
                    onToggleVaultLock = { studioViewModel.setVaultUnlocked(it) },
                    onMoveToVault = { studioViewModel.moveExportToVault(it) },
                    onRestoreFromVault = { studioViewModel.restoreFromVault(it) },
                    onDeleteFromVault = { studioViewModel.deleteFromVault(it) },
                    onShare = { studioViewModel.shareExport(it) },
                    onSaveToDevice = { item ->
                        pendingSaveItem = item
                        saveDocLauncher.launch("${VideoLimitEngine.sanitizeName(item.title)}.${item.extension}")
                    },
                    onOpenTool = { item ->
                        studioViewModel.selectToolFile(item.filePath, item.title)
                        studioViewModel.setMode(StudioMode.CREATOR_TOOLS)
                    },
                    onDelete = { studioViewModel.deleteExport(it) }
                )
            }
        }
    }
}

@OptIn(UnstableApi::class)
@Composable
private fun TrimClipTab(
    state: StudioUiState,
    vm: StudioViewModel,
    onPaste: () -> Unit
) {
    val player = remember { vm.getOrCreatePreviewPlayer() }
    DisposableEffect(player) {
        val listener = object : Player.Listener {
            override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                vm.onPreviewPlayerError()
            }
        }
        player.addListener(listener)
        onDispose {
            player.removeListener(listener)
            runCatching { player.pause() }
        }
    }
    var isPlaying by remember { mutableStateOf(false) }
    var currentPosMs by remember { mutableStateOf(0L) }
    var lastSeekFreezeUntilMs by remember { mutableStateOf(0L) }

    val latestStartMs by rememberUpdatedState(state.startMs)
    val latestEndMs by rememberUpdatedState(state.endMs)
    LaunchedEffect(player, state.previewStreamUrl) {
        var lastLoopSeekAtMs = 0L
        while (true) {
            isPlaying = player.isPlaying
            currentPosMs = player.currentPosition.coerceAtLeast(0L)
            if (player.duration > 1000L) {
                vm.syncDurationFromPlayer(player.duration)
            }
            val nowMs = System.currentTimeMillis()
            if (isPlaying && nowMs >= lastSeekFreezeUntilMs && currentPosMs >= latestEndMs && nowMs - lastLoopSeekAtMs > 500L) {
                lastLoopSeekAtMs = nowMs
                lastSeekFreezeUntilMs = nowMs + 500L
                player.seekTo(latestStartMs)
            }
            delay(150L)
        }
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            OutlinedTextField(
                value = state.urlInput,
                onValueChange = { vm.updateUrlInput(it) },
                label = { Text("YouTube Video, Shorts or Live URL") },
                placeholder = { Text("https://youtu.be/...") },
                singleLine = true,
                trailingIcon = {
                    Row {
                        IconButton(onClick = onPaste) {
                            Icon(Icons.Default.ContentPaste, contentDescription = "Paste")
                        }
                        Button(
                            onClick = { vm.loadVideoFromUrl() },
                            enabled = !state.isBusy,
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                            modifier = Modifier.padding(end = 6.dp)
                        ) {
                            Text("Load", fontSize = 12.5.sp)
                        }
                    }
                },
                modifier = Modifier.fillMaxWidth()
            )
        }

        if (state.loadedVideo != null) {
            item {
                Card(
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.7f)),
                    shape = RoundedCornerShape(14.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
                ) {
                    Column(modifier = Modifier.padding(12.dp)) {
                        Text(
                            text = state.loadedVideo.title,
                            fontWeight = FontWeight.SemiBold,
                            fontSize = 14.sp,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            color = MaterialTheme.colorScheme.onBackground
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .aspectRatio(16f / 9f)
                                .clip(RoundedCornerShape(10.dp))
                                .background(Color.Black)
                        ) {
                            AndroidView(
                                factory = { ctx ->
                                    PlayerView(ctx).apply {
                                        useController = false
                                        this.player = player
                                        layoutParams = ViewGroup.LayoutParams(
                                            ViewGroup.LayoutParams.MATCH_PARENT,
                                            ViewGroup.LayoutParams.MATCH_PARENT
                                        )
                                    }
                                },
                                update = { pv ->
                                    if (pv.player !== player) pv.player = player
                                },
                                modifier = Modifier.fillMaxSize()
                            )
                            IconButton(
                                onClick = {
                                    if (player.playbackState == Player.STATE_IDLE) return@IconButton
                                    if (player.isPlaying) player.pause() else {
                                        if (player.currentPosition < state.startMs || player.currentPosition >= state.endMs) {
                                            lastSeekFreezeUntilMs = System.currentTimeMillis() + 500L
                                            player.seekTo(state.startMs)
                                        }
                                        player.play()
                                    }
                                },
                                modifier = Modifier
                                    .align(Alignment.Center)
                                    .size(46.dp)
                                    .clip(CircleShape)
                                    .background(Color.Black.copy(alpha = 0.6f))
                            ) {
                                Icon(
                                    imageVector = if (isPlaying) Icons.Default.Pause else Icons.Default.PlayArrow,
                                    contentDescription = "Preview",
                                    tint = Color.White
                                )
                            }
                            Surface(
                                modifier = Modifier
                                    .align(Alignment.BottomStart)
                                    .padding(8.dp),
                                shape = RoundedCornerShape(6.dp),
                                color = Color.Black.copy(alpha = 0.65f)
                            ) {
                                Text(
                                    text = "${StudioViewModel.formatTimeMs(currentPosMs)} / ${StudioViewModel.formatTimeMs(state.durationMs)}",
                                    color = Color.White,
                                    fontSize = 11.sp,
                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                )
                            }
                        }

                        Spacer(modifier = Modifier.height(10.dp))

                        // Timeline Zoom + Range Slider
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                text = "Clip: ${StudioViewModel.formatTimeMs(state.startMs)} → ${StudioViewModel.formatTimeMs(state.endMs)} (${StudioViewModel.formatTimeMs(state.endMs - state.startMs)})",
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onBackground
                            )
                            OutlinedButton(
                                onClick = { vm.downloadThumbnail() },
                                enabled = !state.isBusy,
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                            ) {
                                Icon(Icons.Default.Image, contentDescription = null, modifier = Modifier.size(15.dp))
                                Spacer(modifier = Modifier.width(4.dp))
                                Text("Thumbnail", fontSize = 11.5.sp)
                            }
                        }

                        Spacer(modifier = Modifier.height(4.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Text("Zoom:", fontSize = 11.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            listOf(1f, 2f, 5f, 10f).forEach { z ->
                                FilterChip(
                                    selected = state.zoomFactor == z,
                                    onClick = { vm.setZoomFactor(z) },
                                    label = { Text("${z.toInt()}x", fontSize = 11.sp) }
                                )
                            }
                            AssistChip(
                                onClick = { vm.selectFullVideoRange() },
                                label = { Text("Full Video", fontSize = 11.sp) }
                            )
                        }

                        val totalDur = state.durationMs.coerceAtLeast(1000L)
                        val windowSpan = max((totalDur / state.zoomFactor).toLong().coerceAtLeast(5000L), (state.endMs - state.startMs) + 2000L).coerceAtMost(totalDur)
                        val center = (state.startMs + state.endMs) / 2L
                        val winStart = (center - windowSpan / 2L).coerceIn(0L, max(0L, totalDur - windowSpan))
                        val winEnd = min(totalDur, winStart + windowSpan).coerceAtLeast(winStart + 1000L)

                        val sNorm = ((state.startMs - winStart).toFloat() / (winEnd - winStart).toFloat()).coerceIn(0f, 1f)
                        val eNorm = ((state.endMs - winStart).toFloat() / (winEnd - winStart).toFloat()).coerceIn(sNorm, 1f)

                        RangeSlider(
                            value = sNorm..eNorm,
                            onValueChange = { range ->
                                val ns = winStart + (range.start * (winEnd - winStart)).toLong()
                                val ne = winStart + (range.endInclusive * (winEnd - winStart)).toLong()
                                vm.updateTrimRange(ns, ne, immediate = false)
                            },
                            onValueChangeFinished = { vm.seekPreviewToStart() },
                            colors = SliderDefaults.colors(
                                thumbColor = YtPrimaryRed,
                                activeTrackColor = YtPrimaryRed,
                                inactiveTrackColor = MaterialTheme.colorScheme.outlineVariant
                            )
                        )

                        // Fine-tune +/- 1s buttons
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                                Text("Start:", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                OutlinedButton(
                                    onClick = { vm.updateTrimRange(state.startMs - 1000L, state.endMs, immediate = true) },
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                                    modifier = Modifier.height(28.dp)
                                ) { Text("-1s", fontSize = 11.sp) }
                                OutlinedButton(
                                    onClick = { vm.updateTrimRange(state.startMs + 1000L, state.endMs, immediate = true) },
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                                    modifier = Modifier.height(28.dp)
                                ) { Text("+1s", fontSize = 11.sp) }
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                                Text("End:", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                OutlinedButton(
                                    onClick = { vm.updateTrimRange(state.startMs, state.endMs - 1000L, immediate = true) },
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                                    modifier = Modifier.height(28.dp)
                                ) { Text("-1s", fontSize = 11.sp) }
                                OutlinedButton(
                                    onClick = { vm.updateTrimRange(state.startMs, state.endMs + 1000L, immediate = true) },
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                                    modifier = Modifier.height(28.dp)
                                ) { Text("+1s", fontSize = 11.sp) }
                            }
                        }
                    }
                }
            }

            // Format & Quality & Export Button
            item {
                Card(
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.7f)),
                    shape = RoundedCornerShape(14.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
                ) {
                    Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (state.availableAudioTracks.size > 1) {
                            Text("Audio Track", fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                            Row(
                                modifier = Modifier.horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                state.availableAudioTracks.forEach { track ->
                                    FilterChip(
                                        selected = state.selectedAudioTrackId == track.id,
                                        onClick = { vm.selectAudioTrack(track.id) },
                                        label = { Text(track.displayName, fontSize = 12.sp) }
                                    )
                                }
                            }
                        }

                        Text("Export Format", fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                        Row(
                            modifier = Modifier.horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            state.availableFormats.forEach { fmt ->
                                FilterChip(
                                    selected = state.exportFormat == fmt,
                                    onClick = { vm.setExportFormat(fmt) },
                                    label = { Text(fmt.label, fontSize = 12.sp) }
                                )
                            }
                        }

                        if (state.exportFormat == ExportFormat.MP4) {
                            Text("Cut Mode", fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                CutMode.entries.forEach { mode ->
                                    FilterChip(
                                        selected = state.cutMode == mode,
                                        onClick = { vm.setCutMode(mode) },
                                        label = { Text(mode.label, fontSize = 12.sp) }
                                    )
                                }
                            }
                        }

                        if (!state.exportFormat.isAudioOnly) {
                            Text("Available Quality", fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                            Row(
                                modifier = Modifier.horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                if (state.availableVideoOptions.isNotEmpty()) {
                                    state.availableVideoOptions.forEach { opt ->
                                        val isSel = state.selectedVideoOption?.let {
                                            it.height == opt.height && it.fps == opt.fps && it.codec == opt.codec
                                        } == true
                                        FilterChip(
                                            selected = isSel,
                                            onClick = { vm.selectVideoOption(opt) },
                                            label = { Text("${opt.label} · ${opt.codec}", fontSize = 12.sp) }
                                        )
                                    }
                                } else {
                                    state.availableQualities.forEach { q ->
                                        FilterChip(
                                            selected = state.exportQuality == q,
                                            onClick = { vm.setExportQuality(q) },
                                            label = { Text(q.label, fontSize = 12.sp) }
                                        )
                                    }
                                }
                            }
                            if (state.exportFormat == ExportFormat.MP4 && state.needsTranscodeForMp4) {
                                val warn1440 = (state.selectedVideoOption?.height ?: 0) >= 1440
                                Text(
                                    text = if (warn1440) {
                                        "Exact Cut on ${state.selectedVideoOption?.codec ?: "VP9"} 2K/4K needs a full transcode (~1–3× realtime). Switch to Fast (Keyframe) or WebM for instant copy."
                                    } else {
                                        "Slower: ${state.selectedVideoOption?.codec ?: "VP9"} will transcode to H.264 MP4."
                                    },
                                    fontSize = 11.5.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }

                        if (state.exportFormat == ExportFormat.GIF) {
                            Text(
                                text = "Tip: GIF exports up to 20 seconds from your Start point for smooth, compact sharing.",
                                fontSize = 11.5.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }

                        Button(
                            onClick = { vm.exportTrimmedClip() },
                            enabled = !state.isBusy,
                            colors = ButtonDefaults.buttonColors(containerColor = YtPrimaryRed),
                            modifier = Modifier.fillMaxWidth().height(46.dp)
                        ) {
                            Icon(Icons.Default.Download, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.width(8.dp))
                            Text("Export ${state.exportFormat.label} Clip", fontWeight = FontWeight.Bold)
                        }
                    }
                }
            }
        } else {
            item {
                EmptyStudioHintCard(
                    icon = Icons.Default.ContentCut,
                    title = "Trim & Cut Any YouTube Video",
                    subtitle = "Paste a YouTube link above, or tap \"Clip\" on any video you're watching in MeTube. Trim up to 60 minutes, export MP4, WebM, M4A, WAV, GIF, or grab HD Thumbnails."
                )
            }
        }
    }
}

@OptIn(UnstableApi::class)
@Composable
private fun ShortsConverterTab(state: StudioUiState, vm: StudioViewModel) {
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Card(
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.7f)),
                shape = RoundedCornerShape(14.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
            ) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("Create 9:16 Vertical Short", fontWeight = FontWeight.Bold, fontSize = 15.sp)
                    if (state.loadedVideo != null) {
                        Text(
                            text = "Source: ${state.loadedVideo.title}\nClip range: ${StudioViewModel.formatTimeMs(state.startMs)} → ${StudioViewModel.formatTimeMs(state.endMs)}",
                            fontSize = 12.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    } else {
                        Text(
                            text = "Load a video in Trim & Clip first to select your clip range.",
                            fontSize = 12.sp,
                            color = Color(0xFFFF8A80)
                        )
                    }

                    // Live 9:16 WYSIWYG Preview
                    if (state.loadedVideo != null) {
                        Box(
                            modifier = Modifier.fillMaxWidth(),
                            contentAlignment = Alignment.Center
                        ) {
                            Box(
                                modifier = Modifier
                                    .width(176.dp)
                                    .aspectRatio(9f / 16f)
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(Color.Black)
                                    .border(1.dp, MaterialTheme.colorScheme.outline, RoundedCornerShape(12.dp))
                            ) {
                                AsyncImage(
                                    model = state.loadedVideo.thumbnailUrl,
                                    contentDescription = "9:16 Preview",
                                    contentScale = if (state.shortsLayout == ShortsLayoutMode.CROP_FILL) {
                                        ContentScale.Crop
                                    } else {
                                        ContentScale.Fit
                                    },
                                    modifier = Modifier.fillMaxSize()
                                )
                                val cleanPreviewText = StudioSecurity.sanitizeOverlayText(state.shortsText)
                                if (cleanPreviewText.isNotEmpty()) {
                                    val align = when (state.shortsTextPosition) {
                                        TextOverlayPosition.TOP -> Alignment.TopCenter
                                        TextOverlayPosition.CENTER -> Alignment.Center
                                        TextOverlayPosition.BOTTOM -> Alignment.BottomCenter
                                    }
                                    val topPad = if (state.shortsTextPosition == TextOverlayPosition.TOP) 30.dp else 0.dp
                                    val botPad = if (state.shortsTextPosition == TextOverlayPosition.BOTTOM) 48.dp else 0.dp
                                    Box(
                                        modifier = Modifier
                                            .align(align)
                                            .padding(start = 12.dp, end = 12.dp, top = topPad, bottom = botPad)
                                            .then(
                                                if (state.shortsTextStyle == TextOverlayStyle.DARK_PILL) {
                                                    Modifier
                                                        .clip(RoundedCornerShape(8.dp))
                                                        .background(Color(0xA60F0F0F))
                                                        .padding(horizontal = 8.dp, vertical = 4.dp)
                                                } else Modifier
                                            )
                                    ) {
                                        Text(
                                            text = cleanPreviewText,
                                            color = Color.White,
                                            fontSize = state.shortsTextSize.previewSp.sp,
                                            fontWeight = FontWeight.Bold,
                                            textAlign = TextAlign.Center,
                                            style = if (state.shortsTextStyle == TextOverlayStyle.SHADOW) {
                                                TextStyle(
                                                    shadow = Shadow(
                                                        color = Color.Black.copy(alpha = 0.9f),
                                                        offset = Offset(0f, 2f),
                                                        blurRadius = 6f
                                                    )
                                                )
                                            } else TextStyle.Default
                                        )
                                    }
                                }
                            }
                        }
                    }

                    Text("Layout", fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        ShortsLayoutMode.entries.forEach { mode ->
                            FilterChip(
                                selected = state.shortsLayout == mode,
                                onClick = { vm.setShortsLayout(mode) },
                                label = { Text(mode.label, fontSize = 12.sp) }
                            )
                        }
                    }

                    OutlinedTextField(
                        value = state.shortsText,
                        onValueChange = { vm.setShortsText(it) },
                        label = { Text("Text Overlay (optional)") },
                        placeholder = { Text("e.g. Wait for the end!") },
                        maxLines = 3,
                        modifier = Modifier.fillMaxWidth()
                    )

                    if (state.shortsText.isNotBlank()) {
                        Text("Position", fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            TextOverlayPosition.entries.forEach { pos ->
                                FilterChip(
                                    selected = state.shortsTextPosition == pos,
                                    onClick = { vm.setShortsTextPosition(pos) },
                                    label = { Text(pos.label, fontSize = 12.sp) }
                                )
                            }
                        }

                        Text("Text Size & Style", fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                        Row(
                            modifier = Modifier.horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            TextOverlaySize.entries.forEach { sz ->
                                FilterChip(
                                    selected = state.shortsTextSize == sz,
                                    onClick = { vm.setShortsTextSize(sz) },
                                    label = { Text(sz.label, fontSize = 12.sp) }
                                )
                            }
                            TextOverlayStyle.entries.forEach { st ->
                                FilterChip(
                                    selected = state.shortsTextStyle == st,
                                    onClick = { vm.setShortsTextStyle(st) },
                                    label = { Text(st.label, fontSize = 12.sp) }
                                )
                            }
                        }
                    }

                    Button(
                        onClick = { vm.createVerticalShort() },
                        enabled = !state.isBusy && state.loadedVideo != null,
                        colors = ButtonDefaults.buttonColors(containerColor = YtPrimaryRed),
                        modifier = Modifier.fillMaxWidth().height(46.dp)
                    ) {
                        Icon(Icons.Default.StayCurrentPortrait, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("Create 9:16 Short (MP4)", fontWeight = FontWeight.Bold)
                    }
                }
            }
        }
    }
}

@OptIn(UnstableApi::class)
@Composable
private fun BulkDownloaderTab(
    state: StudioUiState,
    vm: StudioViewModel,
    onPickCsv: () -> Unit
) {
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        item {
            Card(
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.7f)),
                shape = RoundedCornerShape(14.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
            ) {
                Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Bulk Playlist & CSV Downloader", fontWeight = FontWeight.Bold, fontSize = 15.sp)
                    OutlinedTextField(
                        value = state.bulkInput,
                        onValueChange = { vm.updateBulkInput(it) },
                        label = { Text("Playlist URL or multiple YouTube links") },
                        placeholder = { Text("Paste playlist link or 1 URL per line…") },
                        minLines = 3,
                        maxLines = 5,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(
                            onClick = onPickCsv,
                            enabled = !state.isBusy && !state.isBulkRunning,
                            modifier = Modifier.weight(1f)
                        ) {
                            Icon(Icons.Default.UploadFile, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text("Import CSV", fontSize = 12.sp)
                        }
                        Button(
                            onClick = { vm.loadBulkQueue() },
                            enabled = !state.isBusy && !state.isBulkRunning,
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("Load Videos", fontSize = 12.sp)
                        }
                    }

                    Row(
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        listOf(ExportFormat.MP4, ExportFormat.WEBM, ExportFormat.M4A, ExportFormat.OGG, ExportFormat.OPUS).forEach { fmt ->
                            FilterChip(
                                selected = state.bulkFormat == fmt,
                                onClick = { vm.setBulkFormat(fmt) },
                                label = { Text(fmt.label, fontSize = 12.sp) }
                            )
                        }
                    }
                    if (!state.bulkFormat.isAudioOnly) {
                        Row(
                            modifier = Modifier.horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            listOf(ExportQuality.Q_1080P, ExportQuality.Q_720P, ExportQuality.Q_480P, ExportQuality.Q_360P).forEach { q ->
                                FilterChip(
                                    selected = state.bulkQuality == q,
                                    onClick = { vm.setBulkQuality(q) },
                                    label = { Text(q.label, fontSize = 12.sp) }
                                )
                            }
                        }
                    }
                }
            }
        }

        if (state.bulkQueue.isNotEmpty()) {
            item {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    TextButton(onClick = { vm.selectAllBulk(true) }) { Text("Select All") }
                    TextButton(onClick = { vm.selectAllBulk(false) }) { Text("Clear") }
                    Spacer(modifier = Modifier.weight(1f))
                    if (state.isBulkRunning) {
                        OutlinedButton(onClick = { vm.cancelActiveTask() }) {
                            Text("Stop", color = YtPrimaryRed, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                        }
                    } else {
                        Button(
                            onClick = { vm.startBulkDownload() },
                            colors = ButtonDefaults.buttonColors(containerColor = YtPrimaryRed)
                        ) {
                            Text("Download Selected", fontSize = 12.sp)
                        }
                    }
                    OutlinedButton(
                        onClick = { vm.packageCompletedZip() },
                        enabled = !state.isBusy && state.bulkQueue.any { it.status == BulkItemStatus.DONE }
                    ) {
                        Icon(Icons.Default.FolderZip, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("ZIP", fontSize = 12.sp)
                    }
                }
            }

            items(state.bulkQueue, key = { it.video.id }) { item ->
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier
                            .clickable(enabled = !state.isBulkRunning) { vm.toggleBulkSelection(item.video.id) }
                            .padding(10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Checkbox(
                            checked = item.selected,
                            onCheckedChange = { if (!state.isBulkRunning) vm.toggleBulkSelection(item.video.id) }
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = item.video.title,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Medium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            val statusText = when (item.status) {
                                BulkItemStatus.PENDING -> "Ready"
                                BulkItemStatus.DOWNLOADING -> "Downloading ${(item.progress * 100).roundToInt()}%"
                                BulkItemStatus.DONE -> "Completed"
                                BulkItemStatus.FAILED -> item.error ?: "Failed"
                            }
                            Text(statusText, fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            if (item.status == BulkItemStatus.DOWNLOADING) {
                                LinearProgressIndicator(
                                    progress = { (if (item.progress.isNaN()) 0f else item.progress).coerceIn(0f, 1f) },
                                    modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                                    color = YtPrimaryRed
                                )
                            }
                        }
                        when (item.status) {
                            BulkItemStatus.DONE -> Icon(Icons.Default.CheckCircle, contentDescription = null, tint = Color(0xFF81C784))
                            BulkItemStatus.FAILED -> Icon(Icons.Default.Error, contentDescription = null, tint = Color(0xFFFF8A80))
                            else -> Unit
                        }
                    }
                }
            }
        }
    }
}

@OptIn(UnstableApi::class)
@Composable
private fun CreatorToolsTab(
    state: StudioUiState,
    vm: StudioViewModel,
    downloadedVideos: List<com.metube.player.data.model.VideoItem>,
    onPickLocalFile: () -> Unit
) {
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // Source selector
        item {
            Card(
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.7f)),
                shape = RoundedCornerShape(14.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
            ) {
                Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Active Media File", fontSize = 11.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Text(state.selectedToolFileName, fontWeight = FontWeight.Bold, fontSize = 13.5.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        OutlinedButton(onClick = onPickLocalFile) {
                            Icon(Icons.Default.FolderOpen, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text("Pick File", fontSize = 12.sp)
                        }
                    }
                    val quickSources = buildList {
                        state.exports.filter { it.extension in setOf("mp4", "webm", "m4a", "wav") }.take(4).forEach {
                            add(it.title to it.filePath)
                        }
                        downloadedVideos.take(4).forEach { v ->
                            v.localFilePath?.let { p -> add(v.title to p) }
                        }
                    }
                    if (quickSources.isNotEmpty()) {
                        Row(
                            modifier = Modifier.horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            quickSources.forEach { (label, path) ->
                                FilterChip(
                                    selected = state.selectedToolFilePath == path,
                                    onClick = { vm.selectToolFile(path, label) },
                                    label = { Text(label.take(22), fontSize = 11.sp) }
                                )
                            }
                        }
                    }
                }
            }
        }

        // 1. Compress Video
        item {
            ToolSectionCard(title = "Compress Video File", icon = Icons.Default.Compress) {
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    CompressPreset.entries.forEach { preset ->
                        FilterChip(
                            selected = state.compressPreset == preset,
                            onClick = { vm.setCompressPreset(preset) },
                            label = { Text(preset.label, fontSize = 12.sp) }
                        )
                    }
                }
                Button(
                    onClick = { vm.runCompressVideo() },
                    enabled = !state.isBusy && state.selectedToolFilePath != null
                ) { Text("Compress Now") }
            }
        }

        // 2. Convert Format
        item {
            ToolSectionCard(title = "Convert Video / Audio File", icon = Icons.Default.Transform) {
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    ExportFormat.entries.forEach { fmt ->
                        FilterChip(
                            selected = state.convertFormat == fmt,
                            onClick = { vm.setConvertFormat(fmt) },
                            label = { Text(fmt.label, fontSize = 12.sp) }
                        )
                    }
                }
                Button(
                    onClick = { vm.runConvertFormat() },
                    enabled = !state.isBusy && state.selectedToolFilePath != null
                ) { Text("Convert to ${state.convertFormat.label}") }
            }
        }

        // 3. Remove BG Noise & Master Audio
        item {
            ToolSectionCard(title = "Audio Cleanup & Mastering", icon = Icons.Default.GraphicEq) {
                Text(
                    text = "Clean background hum/hiss (85Hz filter + noise gate) or master your track (-14 dBFS loudness + 3-band EQ + limiter).",
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = { vm.runRemoveBgNoise() },
                        enabled = !state.isBusy && state.selectedToolFilePath != null,
                        modifier = Modifier.weight(1f)
                    ) { Text("Remove BG Noise", fontSize = 12.sp) }
                    Button(
                        onClick = { vm.runMasterAudio() },
                        enabled = !state.isBusy && state.selectedToolFilePath != null,
                        colors = ButtonDefaults.buttonColors(containerColor = YtPrimaryRed),
                        modifier = Modifier.weight(1f)
                    ) { Text("Master Audio", fontSize = 12.sp) }
                }
            }
        }

        // 4. Spectral Editor
        item {
            ToolSectionCard(title = "Spectral Editor & 3-Band EQ", icon = Icons.Default.Equalizer) {
                state.spectrumStats?.let { stats ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(52.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .background(Color.Black.copy(alpha = 0.25f))
                            .padding(horizontal = 6.dp, vertical = 4.dp),
                        horizontalArrangement = Arrangement.spacedBy(2.dp),
                        verticalAlignment = Alignment.Bottom
                    ) {
                        stats.waveformBars.forEach { bar ->
                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .fillMaxHeight(bar.coerceIn(0.08f, 1f))
                                    .background(YtPrimaryRed.copy(alpha = 0.85f), RoundedCornerShape(2.dp))
                            )
                        }
                    }
                    Text(
                        text = "Low ${(stats.lowBandEnergy * 100).roundToInt()}% · Mid ${(stats.midBandEnergy * 100).roundToInt()}% · High ${(stats.highBandEnergy * 100).roundToInt()}% · RMS ${"%.1f".format(stats.rmsDb)} dB",
                        fontSize = 11.5.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                EqSliderRow("Low (Bass)", state.eqLowDb) { vm.updateEq(it, state.eqMidDb, state.eqHighDb) }
                EqSliderRow("Mid (Vocals)", state.eqMidDb) { vm.updateEq(state.eqLowDb, it, state.eqHighDb) }
                EqSliderRow("High (Air)", state.eqHighDb) { vm.updateEq(state.eqLowDb, state.eqMidDb, it) }

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        onClick = { vm.runSpectrumAnalysis() },
                        enabled = !state.isBusy && state.selectedToolFilePath != null,
                        modifier = Modifier.weight(1f)
                    ) { Text("Analyze Spectrum", fontSize = 12.sp) }
                    Button(
                        onClick = { vm.runSpectralEqExport() },
                        enabled = !state.isBusy && state.selectedToolFilePath != null,
                        modifier = Modifier.weight(1f)
                    ) { Text("Export EQ", fontSize = 12.sp) }
                }
            }
        }

        // 5. Medley Maker
        item {
            ToolSectionCard(title = "Medley Maker (Stitch Clips)", icon = Icons.Default.QueueMusic) {
                val available = buildList {
                    state.exports.filter { it.extension in setOf("mp4", "m4a") }.forEach { add(it.title to it.filePath) }
                    downloadedVideos.forEach { v -> v.localFilePath?.let { p -> add(v.title to p) } }
                }
                if (available.size < 2) {
                    Text(
                        text = "Export or download at least 2 MP4/M4A clips to stitch a Medley.",
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                } else {
                    available.take(10).forEach { (title, path) ->
                        val checked = path in state.medleyPaths
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { vm.toggleMedleyPath(path) },
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Checkbox(checked = checked, onCheckedChange = { vm.toggleMedleyPath(path) })
                            Text(title, fontSize = 12.5.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = state.medleyAudioOnly, onCheckedChange = { vm.setMedleyAudioOnly(it) })
                        Text("Audio-only medley (M4A)", fontSize = 12.5.sp)
                    }
                    Button(
                        onClick = { vm.runMedleyMaker() },
                        enabled = !state.isBusy && state.medleyPaths.size >= 2
                    ) { Text("Create Medley (${state.medleyPaths.size} selected)") }
                }
            }
        }

        // 6. AI Music Detector (YouTube URL or Active File)
        item {
            ToolSectionCard(title = "Detect AI Music (YouTube / File)", icon = Icons.Default.AutoAwesome) {
                OutlinedTextField(
                    value = state.aiYoutubeUrl,
                    onValueChange = { vm.updateAiYoutubeUrl(it) },
                    label = { Text("Paste YouTube URL to check") },
                    placeholder = { Text("https://youtu.be/...") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                state.aiAnalysis?.let { res ->
                    Text(
                        text = "${res.aiLikelihoodPercent}% · ${res.verdict}",
                        fontWeight = FontWeight.Bold,
                        fontSize = 14.sp,
                        color = YtPrimaryRed
                    )
                    Text(res.summary, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = { vm.runAiMusicOnYoutubeUrl() },
                        enabled = !state.isBusy && state.aiYoutubeUrl.isNotBlank(),
                        colors = ButtonDefaults.buttonColors(containerColor = YtPrimaryRed),
                        modifier = Modifier.weight(1f)
                    ) { Text("Check YouTube", fontSize = 12.sp) }
                    OutlinedButton(
                        onClick = { vm.runAiMusicDetector() },
                        enabled = !state.isBusy && state.selectedToolFilePath != null,
                        modifier = Modifier.weight(1f)
                    ) { Text("Check Active File", fontSize = 12.sp) }
                }
            }
        }
    }
}

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
@Composable
private fun ExportsTab(
    exports: List<StudioExportItem>,
    vaultItems: List<StudioExportItem>,
    isVaultUnlocked: Boolean,
    onToggleVaultLock: (Boolean) -> Unit,
    onMoveToVault: (StudioExportItem) -> Unit,
    onRestoreFromVault: (StudioExportItem) -> Unit,
    onDeleteFromVault: (StudioExportItem) -> Unit,
    onShare: (StudioExportItem) -> Unit,
    onSaveToDevice: (StudioExportItem) -> Unit,
    onOpenTool: (StudioExportItem) -> Unit,
    onDelete: (StudioExportItem) -> Unit
) {
    val context = LocalContext.current
    var playingVaultItem by remember { mutableStateOf<StudioExportItem?>(null) }
    LaunchedEffect(isVaultUnlocked) {
        if (!isVaultUnlocked) playingVaultItem = null
    }
    val unlockLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) { res ->
        if (res.resultCode == android.app.Activity.RESULT_OK) {
            onToggleVaultLock(true)
        }
    }
    if (exports.isEmpty() && vaultItems.isEmpty()) {
        Box(modifier = Modifier.fillMaxSize().padding(16.dp)) {
            EmptyStudioHintCard(
                icon = Icons.Default.FolderSpecial,
                title = "No Studio Exports Yet",
                subtitle = "Your trimmed clips, 9:16 Shorts, GIFs, Thumbnails, Bulk ZIPs, and Mastered audio will appear here."
            )
        }
        return
    }
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        if (vaultItems.isNotEmpty()) {
            item(key = "vault_header") {
                Card(
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.7f)),
                    shape = RoundedCornerShape(12.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
                ) {
                    Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Default.Lock, contentDescription = null, tint = YtPrimaryRed, modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = "Encrypted Vault (${vaultItems.size})",
                                fontWeight = FontWeight.Bold,
                                fontSize = 14.sp,
                                modifier = Modifier.weight(1f)
                            )
                            OutlinedButton(
                                onClick = {
                                    if (isVaultUnlocked) {
                                        onToggleVaultLock(false)
                                    } else {
                                        val km = context.getSystemService(android.content.Context.KEYGUARD_SERVICE) as? android.app.KeyguardManager
                                        @Suppress("DEPRECATION")
                                        val authIntent = if (km?.isDeviceSecure == true) {
                                            km.createConfirmDeviceCredentialIntent("Unlock Encrypted Vault", "Authenticate to access encrypted clips")
                                        } else null
                                        if (authIntent != null) unlockLauncher.launch(authIntent) else onToggleVaultLock(true)
                                    }
                                },
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                            ) {
                                Text(if (isVaultUnlocked) "Lock" else "Unlock", fontSize = 11.5.sp)
                            }
                        }
                        if (isVaultUnlocked) {
                            vaultItems.forEach { vItem ->
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = "${vItem.title} (${StudioViewModel.formatSize(vItem.sizeBytes)})",
                                        fontSize = 12.sp,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f)
                                    )
                                    if (vItem.extension.lowercase() in setOf("mp4", "webm", "m4a", "ogg", "wav")) {
                                        TextButton(onClick = { playingVaultItem = vItem }) { Text("Play", fontSize = 11.5.sp) }
                                    }
                                    TextButton(onClick = { onRestoreFromVault(vItem) }) { Text("Restore", fontSize = 11.5.sp) }
                                    IconButton(onClick = { onDeleteFromVault(vItem) }, modifier = Modifier.size(30.dp)) {
                                        Icon(Icons.Default.DeleteOutline, contentDescription = "Delete Vault Item", modifier = Modifier.size(16.dp))
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        items(exports, key = { it.id }) { item ->
            Card(
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.7f)),
                shape = RoundedCornerShape(12.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
            ) {
                Column(modifier = Modifier.padding(12.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Surface(
                            shape = RoundedCornerShape(6.dp),
                            color = YtPrimaryRed.copy(alpha = 0.18f)
                        ) {
                            Text(
                                text = item.extension.uppercase(),
                                color = YtPrimaryRed,
                                fontWeight = FontWeight.Bold,
                                fontSize = 11.sp,
                                modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp)
                            )
                        }
                        Spacer(modifier = Modifier.width(8.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(item.title, fontWeight = FontWeight.SemiBold, fontSize = 13.5.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            val durPart = if (item.durationMs > 0) " · ${StudioViewModel.formatTimeMs(item.durationMs)}" else ""
                            Text("${StudioViewModel.formatSize(item.sizeBytes)}$durPart", fontSize = 11.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                    Spacer(modifier = Modifier.height(8.dp))
                    Row(
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        OutlinedButton(
                            onClick = {
                                val f = File(item.filePath)
                                val safeMime = when (item.extension.lowercase()) {
                                    "mp4" -> "video/mp4"
                                    "webm" -> "video/webm"
                                    "m4a" -> "audio/mp4"
                                    "ogg" -> "audio/ogg"
                                    "wav" -> "audio/wav"
                                    "gif" -> "image/gif"
                                    "jpg", "jpeg" -> "image/jpeg"
                                    "zip" -> "application/zip"
                                    "csv" -> "text/csv"
                                    else -> null
                                }
                                val headerValid = item.extension.lowercase() == "csv" ||
                                    StudioSecurity.isValidStudioArtifactHeader(f, allowZip = true)
                                if (safeMime != null && headerValid && f.exists() && StudioSecurity.isPathInStudioSandbox(context, f)) {
                                    val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", f)
                                    val intent = Intent(Intent.ACTION_VIEW).apply {
                                        setDataAndType(uri, safeMime)
                                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                    }
                                    runCatching { context.startActivity(Intent.createChooser(intent, "Open with")) }
                                        .onFailure {
                                            android.widget.Toast.makeText(context, "No app found to open .${item.extension}", android.widget.Toast.LENGTH_SHORT).show()
                                        }
                                }
                            },
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                        ) { Text("Open", fontSize = 11.5.sp) }

                        OutlinedButton(
                            onClick = { onShare(item) },
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                        ) { Text("Share", fontSize = 11.5.sp) }

                        OutlinedButton(
                            onClick = { onSaveToDevice(item) },
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                        ) { Text("Save", fontSize = 11.5.sp) }

                        if (item.extension in setOf("mp4", "webm", "m4a", "wav")) {
                            OutlinedButton(
                                onClick = { onOpenTool(item) },
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                            ) { Text("Tools", fontSize = 11.5.sp) }
                        }

                        OutlinedButton(
                            onClick = { onMoveToVault(item) },
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                        ) { Text("Vault", fontSize = 11.5.sp) }

                        IconButton(onClick = { onDelete(item) }, modifier = Modifier.size(34.dp)) {
                            Icon(Icons.Default.DeleteOutline, contentDescription = "Delete", tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(18.dp))
                        }
                    }
                }
            }
        }
    }

    playingVaultItem?.let { vItem ->
        androidx.compose.ui.window.Dialog(
            onDismissRequest = { playingVaultItem = null },
            properties = androidx.compose.ui.window.DialogProperties(
                securePolicy = androidx.compose.ui.window.SecureFlagPolicy.SecureOn
            )
        ) {
            Surface(
                shape = RoundedCornerShape(14.dp),
                color = MaterialTheme.colorScheme.surface,
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Encrypted Vault Preview (In-Memory)", fontWeight = FontWeight.Bold, fontSize = 13.5.sp)
                    Text(vItem.title, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    var vaultPlayer by remember(vItem.id) { mutableStateOf<androidx.media3.exoplayer.ExoPlayer?>(null) }
                    DisposableEffect(vItem.id) {
                        val player = androidx.media3.exoplayer.ExoPlayer.Builder(context).build().apply {
                            val dsFactory = com.metube.player.studio.VaultDataSource.Factory(context, vItem)
                            val mediaSource = androidx.media3.exoplayer.source.ProgressiveMediaSource.Factory(dsFactory)
                                .createMediaSource(androidx.media3.common.MediaItem.fromUri(android.net.Uri.fromFile(File(vItem.filePath))))
                            setMediaSource(mediaSource)
                            prepare()
                            playWhenReady = true
                        }
                        vaultPlayer = player
                        onDispose {
                            vaultPlayer = null
                            runCatching { player.release() }
                        }
                    }
                    androidx.compose.ui.viewinterop.AndroidView(
                        factory = { ctx ->
                            androidx.media3.ui.PlayerView(ctx).apply {
                                useController = true
                            }
                        },
                        update = { pv -> pv.player = vaultPlayer },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(220.dp)
                            .clip(RoundedCornerShape(10.dp))
                    )
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                        TextButton(onClick = { playingVaultItem = null }) { Text("Close") }
                    }
                }
            }
        }
    }
}

@Composable
private fun ToolSectionCard(
    title: String,
    icon: ImageVector,
    content: @Composable ColumnScope.() -> Unit
) {
    Card(
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.7f)),
        shape = RoundedCornerShape(14.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
    ) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(icon, contentDescription = null, tint = YtPrimaryRed, modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.width(8.dp))
                Text(title, fontWeight = FontWeight.Bold, fontSize = 14.sp)
            }
            content()
        }
    }
}

@Composable
private fun EqSliderRow(label: String, db: Float, onChange: (Float) -> Unit) {
    Column {
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(label, fontSize = 12.sp)
            Text("${if (db >= 0) "+" else ""}${"%.1f".format(db)} dB", fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
        }
        Slider(
            value = db,
            onValueChange = onChange,
            valueRange = -12f..12f,
            colors = SliderDefaults.colors(thumbColor = YtPrimaryRed, activeTrackColor = YtPrimaryRed)
        )
    }
}

@Composable
private fun EmptyStudioHintCard(icon: ImageVector, title: String, subtitle: String) {
    Card(
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.7f)),
        shape = RoundedCornerShape(14.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(20.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Icon(icon, contentDescription = null, tint = YtPrimaryRed, modifier = Modifier.size(36.dp))
            Spacer(modifier = Modifier.height(10.dp))
            Text(title, fontWeight = FontWeight.Bold, fontSize = 15.sp)
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = subtitle,
                fontSize = 12.5.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}
