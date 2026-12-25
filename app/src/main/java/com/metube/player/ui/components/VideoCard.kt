package com.metube.player.ui.components

import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import android.content.Intent
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import com.metube.player.data.local.DownloadManager
import com.metube.player.data.local.LibraryStore
import com.metube.player.data.model.VideoItem
import com.metube.player.player.VideoPlayerManager
import com.metube.player.ui.theme.YtPrimaryRed
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlin.math.absoluteValue

private val avatarPalette = listOf(
    Color(0xFFD32F2F),
    Color(0xFF1976D2),
    Color(0xFF388E3C),
    Color(0xFF7B1FA2),
    Color(0xFFE64A19),
    Color(0xFF00796B),
    Color(0xFF5D4037),
    Color(0xFF455A64)
)

@Composable
fun ChannelAvatarBadge(
    channelName: String,
    modifier: Modifier = Modifier,
    avatarUrl: String = "",
    sizeDp: Int = 36,
    onClick: (() -> Unit)? = null
) {
    val initial = channelName.trim().firstOrNull()?.uppercaseChar()?.toString() ?: "Y"
    val bgColor = avatarPalette[(channelName.hashCode().absoluteValue) % avatarPalette.size]
    Box(
        modifier = modifier
            .size(sizeDp.dp)
            .clip(CircleShape)
            .background(bgColor)
            .let { if (onClick != null) it.clickable(onClick = onClick) else it },
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = initial,
            color = Color.White,
            fontSize = (sizeDp * 0.42f).sp,
            fontWeight = FontWeight.Bold
        )
        if (avatarUrl.isNotBlank()) {
            val avatarCtx = androidx.compose.ui.platform.LocalContext.current
            val avatarReq = androidx.compose.runtime.remember(avatarUrl) {
                coil.request.ImageRequest.Builder(avatarCtx)
                    .data(avatarUrl)
                    .size(160, 160)
                    .build()
            }
            AsyncImage(
                model = avatarReq,
                contentDescription = channelName,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize()
            )
        }
    }
}

@Composable
fun VideoCard(
    video: VideoItem,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    onChannelClick: (() -> Unit)? = null,
    onNotInterested: (() -> Unit)? = null,
    onDontRecommendChannel: (() -> Unit)? = null
) {
    val context = LocalContext.current
    val downloadedItem by remember(video.id) {
        DownloadManager.downloadedVideos.map { list -> list.firstOrNull { it.id == video.id } }.distinctUntilChanged()
    }.collectAsState(initial = null)
    val progressFraction by remember(video.id) {
        LibraryStore.watchProgress.map { map ->
            map[video.id]?.let { wp ->
                if (wp.durationMs > 0L) (wp.positionMs.toFloat() / wp.durationMs.toFloat()).coerceIn(0f, 1f) else null
            }
        }.distinctUntilChanged()
    }.collectAsState(initial = null)
    val dlProgress by remember(video.id) {
        DownloadManager.downloadProgress.map { it[video.id] }.distinctUntilChanged()
    }.collectAsState(initial = null)

    val isDownloaded = downloadedItem != null

    var showOptionsSheet by remember { mutableStateOf(false) }


    var showPlaylistPicker by remember { mutableStateOf(false) }

    val safExportLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("video/*")
    ) { uri ->
        val dl = downloadedItem
        if (uri != null && dl != null) {
            Toast.makeText(context, "Exporting safely...", Toast.LENGTH_SHORT).show()
            DownloadManager.exportVideoToUri(context, dl, uri) { ok, err ->
                Toast.makeText(
                    context,
                    if (ok) "Exported safely to device storage!" else "Export blocked: ${err ?: "error"}",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(bottom = 16.dp)
    ) {
        // Full-bleed 16:9 Thumbnail (no rounded corners on phones)
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(16f / 9f)
                .background(MaterialTheme.colorScheme.surfaceVariant)
        ) {
            var thumbUrl by remember(video.id, video.thumbnailUrl) {
                mutableStateOf(
                    if (video.id.matches(Regex("""^[A-Za-z0-9_-]{11}$""")) &&
                        (video.thumbnailUrl.isBlank() ||
                            video.thumbnailUrl.contains("default.jpg") ||
                            video.thumbnailUrl.contains("hqdefault") ||
                            video.thumbnailUrl.contains("mqdefault"))
                    ) {
                        "https://i.ytimg.com/vi/${video.id}/hq720.jpg"
                    } else {
                        video.thumbnailUrl
                    }
                )
            }
            val feedThumbCtx = androidx.compose.ui.platform.LocalContext.current
            val feedThumbReq = androidx.compose.runtime.remember(thumbUrl) {
                coil.request.ImageRequest.Builder(feedThumbCtx)
                    .data(thumbUrl)
                    .size(720, 405)
                    .allowRgb565(true)
                    .build()
            }
            AsyncImage(
                model = feedThumbReq,
                contentDescription = video.title,
                contentScale = ContentScale.Crop,
                filterQuality = FilterQuality.High,
                onError = {
                    if (thumbUrl != video.thumbnailUrl && video.thumbnailUrl.isNotBlank()) {
                        thumbUrl = video.thumbnailUrl
                    }
                },
                modifier = Modifier.fillMaxSize()
            )
            ThumbnailOverlayBadges(
                video = video,
                dlProgress = dlProgress,
                watchedFraction = progressFraction
            )
        }

        // Metadata Row with YouTube-style 36dp circular Channel Avatar
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 12.dp, end = 4.dp, top = 12.dp),
            verticalAlignment = Alignment.Top
        ) {
            ChannelAvatarBadge(
                channelName = video.channelName,
                avatarUrl = video.channelThumbnailUrl,
                sizeDp = 36,
                onClick = onChannelClick
            )
            Spacer(modifier = Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = video.title,
                    color = MaterialTheme.colorScheme.onBackground,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    lineHeight = 20.sp
                )
                Spacer(modifier = Modifier.height(3.dp))
                val metaParts = listOfNotNull(
                    video.channelName.takeIf { it.isNotBlank() },
                    video.viewCountText.takeIf { it.isNotBlank() },
                    video.publishedText.takeIf { it.isNotBlank() },
                    if (isDownloaded) "Offline · ${downloadedItem?.qualityLabel ?: "Saved"}" else null
                )
                Text(
                    text = metaParts.joinToString(" · "),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    fontSize = 12.5.sp,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
            IconButton(onClick = { showOptionsSheet = true }) {
                Icon(
                    imageVector = Icons.Default.MoreVert,
                    contentDescription = "More options",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(20.dp)
                )
            }
        }
    }

    if (showOptionsSheet) {
        VideoOptionsBottomSheet(
            video = video,
            downloadedItem = downloadedItem,
            dlProgress = dlProgress,
            onDismiss = { showOptionsSheet = false },
            onSaveToPlaylist = {
                showOptionsSheet = false
                showPlaylistPicker = true
            },
            onExportOffline = {
                showOptionsSheet = false
                downloadedItem?.let { safExportLauncher.launch(DownloadManager.sanitizeExportFileName(it)) }
            },
            onNotInterested = onNotInterested,
            onDontRecommendChannel = onDontRecommendChannel
        )
    }

    if (showPlaylistPicker) {
        SimplePlaylistPickerDialog(
            video = video,
            onDismiss = { showPlaylistPicker = false }
        )
    }
}

@Composable
fun CompactVideoCard(
    video: VideoItem,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    onChannelClick: (() -> Unit)? = null,
    onNotInterested: (() -> Unit)? = null,
    onDontRecommendChannel: (() -> Unit)? = null
) {
    val context = LocalContext.current
    val downloadedItem by remember(video.id) {
        DownloadManager.downloadedVideos.map { list -> list.firstOrNull { it.id == video.id } }.distinctUntilChanged()
    }.collectAsState(initial = null)
    val progressFraction by remember(video.id) {
        LibraryStore.watchProgress.map { map ->
            map[video.id]?.let { wp ->
                if (wp.durationMs > 0L) (wp.positionMs.toFloat() / wp.durationMs.toFloat()).coerceIn(0f, 1f) else null
            }
        }.distinctUntilChanged()
    }.collectAsState(initial = null)
    val dlProgress by remember(video.id) {
        DownloadManager.downloadProgress.map { it[video.id] }.distinctUntilChanged()
    }.collectAsState(initial = null)

    var showOptionsSheet by remember { mutableStateOf(false) }
    var showPlaylistPicker by remember { mutableStateOf(false) }

    val safExportLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("video/*")
    ) { uri ->
        val dl = downloadedItem
        if (uri != null && dl != null) {
            DownloadManager.exportVideoToUri(context, dl, uri) { ok, err ->
                Toast.makeText(
                    context,
                    if (ok) "Exported safely to device storage!" else "Export blocked: ${err ?: "error"}",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    Row(
        modifier = modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 6.dp),
        verticalAlignment = Alignment.Top
    ) {
        Box(
            modifier = Modifier
                .width(168.dp)
                .height(94.dp)
                .clip(RoundedCornerShape(8.dp))
                .background(MaterialTheme.colorScheme.surfaceVariant)
        ) {
            val compactThumbCtx = androidx.compose.ui.platform.LocalContext.current
            val compactThumbReq = androidx.compose.runtime.remember(video.thumbnailUrl) {
                coil.request.ImageRequest.Builder(compactThumbCtx)
                    .data(video.thumbnailUrl)
                    .size(504, 282)
                    .allowRgb565(true)
                    .build()
            }
            AsyncImage(
                model = compactThumbReq,
                contentDescription = video.title,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize()
            )
            ThumbnailOverlayBadges(
                video = video,
                dlProgress = dlProgress,
                watchedFraction = progressFraction
            )
        }
        Spacer(modifier = Modifier.width(10.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = video.title,
                color = MaterialTheme.colorScheme.onBackground,
                fontSize = 14.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                lineHeight = 18.sp
            )
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = video.channelName,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                fontSize = 12.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = if (onChannelClick != null) Modifier.clickable(onClick = onChannelClick) else Modifier
            )
            val stats = listOfNotNull(
                video.viewCountText.takeIf { it.isNotBlank() },
                video.publishedText.takeIf { it.isNotBlank() }
            ).joinToString(" · ")
            if (stats.isNotBlank()) {
                Text(
                    text = stats,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    fontSize = 12.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
        IconButton(
            onClick = { showOptionsSheet = true },
            modifier = Modifier.size(44.dp)
        ) {
            Icon(
                imageVector = Icons.Default.MoreVert,
                contentDescription = "More options",
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(18.dp)
            )
        }
    }

    if (showOptionsSheet) {
        VideoOptionsBottomSheet(
            video = video,
            downloadedItem = downloadedItem,
            dlProgress = dlProgress,
            onDismiss = { showOptionsSheet = false },
            onSaveToPlaylist = {
                showOptionsSheet = false
                showPlaylistPicker = true
            },
            onExportOffline = {
                showOptionsSheet = false
                downloadedItem?.let { safExportLauncher.launch(DownloadManager.sanitizeExportFileName(it)) }
            },
            onNotInterested = onNotInterested,
            onDontRecommendChannel = onDontRecommendChannel
        )
    }

    if (showPlaylistPicker) {
        SimplePlaylistPickerDialog(
            video = video,
            onDismiss = { showPlaylistPicker = false }
        )
    }
}

@Composable
fun ShortShelfCard(
    video: VideoItem,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Box(
        modifier = modifier
            .width(146.dp)
            .height(246.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .clickable(onClick = onClick)
    ) {
        val shortThumbCtx = androidx.compose.ui.platform.LocalContext.current
        val shortThumbReq = androidx.compose.runtime.remember(video.thumbnailUrl) {
            coil.request.ImageRequest.Builder(shortThumbCtx)
                .data(video.thumbnailUrl)
                .size(420, 738)
                .allowRgb565(true)
                .build()
        }
        AsyncImage(
            model = shortThumbReq,
            contentDescription = video.title,
            contentScale = ContentScale.Crop,
            modifier = Modifier.fillMaxSize()
        )
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .align(Alignment.BottomCenter)
                .background(Color.Black.copy(alpha = 0.52f))
                .padding(horizontal = 8.dp, vertical = 8.dp)
        ) {
            Column {
                Text(
                    text = video.title,
                    color = Color.White,
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    lineHeight = 16.sp
                )
                if (video.viewCountText.isNotBlank()) {
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = video.viewCountText,
                        color = Color.White.copy(alpha = 0.85f),
                        fontSize = 11.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
    }
}

@Composable
private fun BoxScope.ThumbnailOverlayBadges(
    video: VideoItem,
    dlProgress: Float?,
    watchedFraction: Float?
) {
    val badgeText = when {
        video.isLive -> "LIVE"
        video.isUpcoming -> "UPCOMING"
        else -> video.durationText
    }
    if (badgeText.isNotBlank()) {
        Box(
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .padding(8.dp)
                .clip(RoundedCornerShape(4.dp))
                .background(
                    when {
                        video.isLive -> YtPrimaryRed
                        video.isUpcoming -> Color(0xFF1F6FEB)
                        else -> Color.Black.copy(alpha = 0.82f)
                    }
                )
                .padding(horizontal = 6.dp, vertical = 2.dp)
        ) {
            Text(
                text = badgeText,
                color = Color.White,
                fontSize = 11.sp,
                fontWeight = FontWeight.SemiBold
            )
        }
    }

    if (dlProgress != null) {
        LinearProgressIndicator(
            progress = { dlProgress },
            color = YtPrimaryRed,
            trackColor = Color.Black.copy(alpha = 0.35f),
            modifier = Modifier
                .fillMaxWidth()
                .height(3.dp)
                .align(Alignment.BottomCenter)
        )
    } else if (watchedFraction != null && watchedFraction > 0.02f) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(3.dp)
                .align(Alignment.BottomCenter)
                .background(Color.White.copy(alpha = 0.28f))
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth(watchedFraction)
                    .fillMaxHeight()
                    .background(YtPrimaryRed)
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun VideoOptionsBottomSheet(
    video: VideoItem,
    downloadedItem: VideoItem?,
    dlProgress: Float?,
    onDismiss: () -> Unit,
    onSaveToPlaylist: () -> Unit,
    onExportOffline: () -> Unit,
    onNotInterested: (() -> Unit)? = null,
    onDontRecommendChannel: (() -> Unit)? = null
) {
    val context = LocalContext.current
    val watchLater by LibraryStore.watchLater.collectAsState()
    val isWatchLater = watchLater.any { it.id == video.id }
    var showDownloadQualityPicker by remember { mutableStateOf(false) }

    if (!showDownloadQualityPicker) {
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = MaterialTheme.colorScheme.surface,
        contentColor = MaterialTheme.colorScheme.onSurface
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(bottom = 20.dp)
        ) {
            SheetOptionRow(
                icon = Icons.Default.PlaylistPlay,
                label = "Play next in queue",
                onClick = {
                    onDismiss()
                    VideoPlayerManager.playNextInQueue(video)
                    Toast.makeText(context, "Playing next", Toast.LENGTH_SHORT).show()
                }
            )
            SheetOptionRow(
                icon = Icons.Default.QueueMusic,
                label = "Add to queue",
                onClick = {
                    onDismiss()
                    VideoPlayerManager.addToQueue(video)
                    Toast.makeText(context, "Added to queue", Toast.LENGTH_SHORT).show()
                }
            )
            SheetOptionRow(
                icon = if (isWatchLater) Icons.Default.BookmarkRemove else Icons.Default.WatchLater,
                label = if (isWatchLater) "Remove from Watch Later" else "Save to Watch Later",
                onClick = {
                    onDismiss()
                    val added = LibraryStore.toggleWatchLater(video)
                    Toast.makeText(
                        context,
                        if (added) "Saved to Watch Later" else "Removed from Watch Later",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            )
            SheetOptionRow(
                icon = Icons.Default.PlaylistAdd,
                label = "Save to playlist",
                onClick = onSaveToPlaylist
            )
            when {
                dlProgress != null -> {
                    SheetOptionRow(
                        icon = Icons.Default.Close,
                        label = "Cancel download (${(dlProgress * 100).toInt()}%)",
                        tint = YtPrimaryRed,
                        onClick = {
                            onDismiss()
                            DownloadManager.cancelDownload(video.id)
                        }
                    )
                }
                downloadedItem == null -> {
                    SheetOptionRow(
                        icon = Icons.Default.Download,
                        label = "Download",
                        onClick = {
                            showDownloadQualityPicker = true
                        }
                    )
                }
                else -> {
                    SheetOptionRow(
                        icon = Icons.Default.SaveAlt,
                        label = "Export to device (SAF)",
                        onClick = onExportOffline
                    )
                    SheetOptionRow(
                        icon = Icons.Default.Delete,
                        label = "Delete offline copy",
                        tint = YtPrimaryRed,
                        onClick = {
                            onDismiss()
                            DownloadManager.deleteDownload(context, video.id)
                        }
                    )
                }
            }
            SheetOptionRow(
                icon = Icons.Default.Share,
                label = "Share",
                onClick = {
                    onDismiss()
                    val shareIntent = Intent(Intent.ACTION_SEND).apply {
                        type = "text/plain"
                        putExtra(Intent.EXTRA_SUBJECT, video.title)
                        putExtra(Intent.EXTRA_TEXT, "${video.title}\nhttps://www.youtube.com/watch?v=${video.id}")
                    }
                    context.startActivity(Intent.createChooser(shareIntent, "Share video"))
                }
            )
            SheetOptionRow(
                icon = Icons.Default.NotInterested,
                label = "Not interested",
                onClick = {
                    onDismiss()
                    if (onNotInterested != null) {
                        onNotInterested()
                    } else {
                        LibraryStore.markNotInterested(video.id)
                    }
                    Toast.makeText(context, "Video hidden from feed", Toast.LENGTH_SHORT).show()
                }
            )
            SheetOptionRow(
                icon = Icons.Default.DoNotDisturbOn,
                label = "Don't recommend channel",
                onClick = {
                    onDismiss()
                    if (onDontRecommendChannel != null) {
                        onDontRecommendChannel()
                    } else {
                        LibraryStore.blockChannel(video.channelId.ifBlank { video.channelName })
                    }
                    Toast.makeText(context, "Won't recommend ${video.channelName}", Toast.LENGTH_SHORT).show()
                }
            )
        }
    }
    }

    if (showDownloadQualityPicker) {
        val qualityOptions = listOf(
            Triple("2160p (4K) + Best Audio", 2160, false),
            Triple("1440p (2K) + Best Audio", 1440, false),
            Triple("1080p HD + Best Audio (Default)", 1080, false),
            Triple("720p HD + Best Audio", 720, false),
            Triple("480p SD + Best Audio", 480, false),
            Triple("Audio only (Best M4A / Opus ~128–160 kbps)", 1080, true)
        )
        AlertDialog(
            onDismissRequest = {
                showDownloadQualityPicker = false
                onDismiss()
            },
            title = { Text("Download quality", fontWeight = FontWeight.SemiBold) },
            text = {
                Column(modifier = Modifier.fillMaxWidth()) {
                    Text(
                        text = "Video downloads automatically include the highest available audio track (M4A/Opus). Saved audio bitrate is shown on the offline card.",
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(bottom = 8.dp)
                    )
                    qualityOptions.forEach { (label, height, audioOnly) ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    showDownloadQualityPicker = false
                                    onDismiss()
                                    Toast.makeText(context, "Starting $label download...", Toast.LENGTH_SHORT).show()
                                    DownloadManager.downloadVideo(
                                        context = context,
                                        video = video,
                                        maxHeight = height,
                                        audioOnly = audioOnly
                                    ) { ok, err ->
                                        Toast.makeText(
                                            context,
                                            if (ok) "Saved offline" else "Download failed: ${err ?: "error"}",
                                            Toast.LENGTH_SHORT
                                        ).show()
                                    }
                                }
                                .padding(vertical = 12.dp, horizontal = 4.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                imageVector = if (audioOnly) Icons.Default.MusicNote else Icons.Default.Download,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(20.dp)
                            )
                            Spacer(modifier = Modifier.width(12.dp))
                            Text(label, fontSize = 15.sp, color = MaterialTheme.colorScheme.onSurface)
                        }
                    }
                }
            },
            confirmButton = {},
            dismissButton = {
                TextButton(onClick = {
                    showDownloadQualityPicker = false
                    onDismiss()
                }) {
                    Text("Cancel")
                }
            }
        )
    }
}

@Composable
private fun SheetOptionRow(
    icon: ImageVector,
    label: String,
    tint: Color = MaterialTheme.colorScheme.onSurface,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 20.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = tint,
            modifier = Modifier.size(22.dp)
        )
        Spacer(modifier = Modifier.width(18.dp))
        Text(
            text = label,
            color = tint,
            fontSize = 15.sp,
            fontWeight = FontWeight.Normal
        )
    }
}

@Composable
private fun SimplePlaylistPickerDialog(
    video: VideoItem,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val playlists by LibraryStore.playlists.collectAsState()
    var newName by remember { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = MaterialTheme.colorScheme.surface,
        title = { Text("Save to playlist", color = MaterialTheme.colorScheme.onSurface) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                playlists.forEach { pl ->
                    val already = pl.videos.any { it.id == video.id }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(8.dp))
                            .clickable {
                                if (!already) {
                                    LibraryStore.addToPlaylist(pl.id, video)
                                    Toast.makeText(context, "Added to ${pl.name}", Toast.LENGTH_SHORT).show()
                                }
                                onDismiss()
                            }
                            .padding(vertical = 8.dp, horizontal = 6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = if (already) Icons.Default.CheckBox else Icons.Default.PlaylistAdd,
                            contentDescription = null,
                            tint = if (already) YtPrimaryRed else MaterialTheme.colorScheme.onSurface
                        )
                        Spacer(modifier = Modifier.width(10.dp))
                        Text(
                            text = "${pl.name} (${pl.videos.size})",
                            color = MaterialTheme.colorScheme.onSurface,
                            fontSize = 14.sp
                        )
                    }
                }
                OutlinedTextField(
                    value = newName,
                    onValueChange = { newName = it },
                    placeholder = { Text("New playlist name") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    val createdId = LibraryStore.createPlaylist(newName)
                    if (createdId != null) {
                        LibraryStore.addToPlaylist(createdId, video)
                        Toast.makeText(context, "Saved to $newName", Toast.LENGTH_SHORT).show()
                    }
                    onDismiss()
                }
            ) {
                Text("Create & Save", color = YtPrimaryRed)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel", color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    )
}
