package com.metube.player.ui.screens

import android.widget.Toast
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.layout.ContentScale
import coil.compose.AsyncImage
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.metube.player.data.local.DownloadManager
import com.metube.player.data.local.LibraryStore
import com.metube.player.player.VideoPlayerManager
import com.metube.player.ui.components.CompactVideoCard
import com.metube.player.ui.theme.YtPrimaryRed

@Composable
fun PlaylistScreen(
    playlistId: String,
    onBack: () -> Unit,
    onOpenChannel: (String) -> Unit = {},
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val playlists by LibraryStore.playlists.collectAsState()
    val watchLater by LibraryStore.watchLater.collectAsState()
    val likedVideos by LibraryStore.likedVideos.collectAsState()
    val downloads by DownloadManager.downloadedVideos.collectAsState()
    val activeDownloads by DownloadManager.activeDownloads.collectAsState()
    val pausedDownloads by DownloadManager.pausedDownloads.collectAsState()
    val downloadProgress by DownloadManager.downloadProgress.collectAsState()

    val customPlaylist = playlists.find { it.id == playlistId }
    val isEditable = customPlaylist != null

    val title = when (playlistId) {
        "watch_later" -> "Watch later"
        "liked" -> "Liked videos"
        "downloads" -> "Downloads"
        else -> customPlaylist?.name ?: "Playlist"
    }

    val rawVideos = when (playlistId) {
        "watch_later" -> watchLater
        "liked" -> likedVideos
        "downloads" -> downloads
        else -> customPlaylist?.videos.orEmpty()
    }
    var showSearchBar by remember { mutableStateOf(false) }
    var searchQuery by remember { mutableStateOf("") }
    val videos = remember(rawVideos, searchQuery) {
        val q = searchQuery.trim()
        if (q.isBlank()) rawVideos
        else rawVideos.filter {
            it.title.contains(q, ignoreCase = true) || it.channelName.contains(q, ignoreCase = true)
        }
    }
    var showRenameDialog by remember { mutableStateOf(false) }
    var renameText by remember(title) { mutableStateOf(title) }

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
                text = title,
                color = MaterialTheme.colorScheme.onBackground,
                fontSize = 19.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            IconButton(onClick = {
                showSearchBar = !showSearchBar
                if (!showSearchBar) searchQuery = ""
            }) {
                Icon(Icons.Default.Search, contentDescription = "Search $title", tint = MaterialTheme.colorScheme.onBackground)
            }
            if (isEditable) {
                IconButton(onClick = { showRenameDialog = true }) {
                    Icon(Icons.Default.Edit, contentDescription = "Rename playlist", tint = MaterialTheme.colorScheme.onBackground)
                }
                IconButton(onClick = {
                    LibraryStore.deletePlaylist(playlistId)
                    Toast.makeText(context, "Playlist deleted", Toast.LENGTH_SHORT).show()
                    onBack()
                }) {
                    Icon(Icons.Default.Delete, contentDescription = "Delete playlist", tint = YtPrimaryRed)
                }
            }
        }

        if (showSearchBar) {
            OutlinedTextField(
                value = searchQuery,
                onValueChange = { searchQuery = it },
                singleLine = true,
                placeholder = { Text("Search in $title...") },
                trailingIcon = {
                    if (searchQuery.isNotEmpty()) {
                        IconButton(onClick = { searchQuery = "" }) {
                            Icon(Icons.Default.Close, contentDescription = "Clear")
                        }
                    }
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 4.dp)
            )
        }

        if (videos.isNotEmpty()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Button(
                    onClick = {
                        val first = videos.firstOrNull() ?: return@Button
                        VideoPlayerManager.playVideo(context, first)
                        videos.drop(1).forEach { VideoPlayerManager.addToQueue(it) }
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.onBackground),
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(Icons.Default.PlayArrow, contentDescription = null, tint = MaterialTheme.colorScheme.background)
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Play all", color = MaterialTheme.colorScheme.background, fontWeight = FontWeight.Bold)
                }
                OutlinedButton(
                    onClick = {
                        val shuffled = videos.shuffled()
                        val first = shuffled.firstOrNull() ?: return@OutlinedButton
                        VideoPlayerManager.playVideo(context, first)
                        shuffled.drop(1).forEach { VideoPlayerManager.addToQueue(it) }
                    },
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(Icons.Default.Shuffle, contentDescription = null)
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Shuffle", fontWeight = FontWeight.Bold)
                }
                if (playlistId != "downloads") {
                    IconButton(
                        onClick = {
                            val activeIds = activeDownloads.map { it.id }.toSet()
                            val toDownload = videos.filterNot { DownloadManager.isVideoDownloaded(it.id) || it.id in activeIds }
                            if (toDownload.isEmpty()) {
                                Toast.makeText(context, "All videos already downloaded or downloading", Toast.LENGTH_SHORT).show()
                            } else {
                                val batch = toDownload.take(15)
                                var failedShown = false
                                Toast.makeText(
                                    context,
                                    if (toDownload.size > 15) "Queued first 15 of ${toDownload.size} videos" else "Queued ${batch.size} videos for download",
                                    Toast.LENGTH_SHORT
                                ).show()
                                scope.launch {
                                    for (v in batch) {
                                        DownloadManager.downloadVideo(context, v) { ok, err ->
                                            if (!ok && !failedShown && err != null && err != "Download cancelled" && err != "Download paused") {
                                                failedShown = true
                                                Toast.makeText(context, err, Toast.LENGTH_SHORT).show()
                                            }
                                        }
                                        delay(450L)
                                    }
                                }
                            }
                        }
                    ) {
                        Icon(Icons.Default.Download, contentDescription = "Download all", tint = MaterialTheme.colorScheme.onBackground)
                    }
                }
            }
        }

        val showActive = playlistId == "downloads" && (activeDownloads.isNotEmpty() || pausedDownloads.isNotEmpty())
        if (playlistId == "downloads" && videos.isNotEmpty()) {
            val totalBytes = remember(videos) { videos.sumOf { DownloadManager.getFileSizeBytes(it) } }
            val totalMb = totalBytes / (1024.0 * 1024.0)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 6.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(MaterialTheme.colorScheme.surfaceVariant)
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = String.format("Storage used: %.1f MB • %d offline", totalMb, videos.size),
                    color = MaterialTheme.colorScheme.onBackground,
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.Medium
                )
            }
        }
        if (videos.isEmpty() && !showActive) {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text("No videos in $title yet", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 14.sp)
            }
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(bottom = 120.dp)
            ) {
                if (showActive) {
                    items(activeDownloads, key = { "active_${it.id}" }) { act ->
                        val prog = (downloadProgress[act.id] ?: 0.02f).coerceIn(0f, 1f)
                        val thumbUrl = act.thumbnailUrl.ifBlank {
                            if (act.id.matches(Regex("""^[A-Za-z0-9_-]{11}$"""))) "https://i.ytimg.com/vi/${act.id}/hq720.jpg" else ""
                        }
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 8.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Box(
                                    modifier = Modifier
                                        .width(140.dp)
                                        .aspectRatio(16f / 9f)
                                        .clip(RoundedCornerShape(8.dp))
                                        .background(MaterialTheme.colorScheme.surfaceVariant)
                                ) {
                                    if (thumbUrl.isNotBlank()) {
                                        AsyncImage(
                                            model = thumbUrl,
                                            contentDescription = act.title,
                                            contentScale = ContentScale.Crop,
                                            filterQuality = FilterQuality.High,
                                            modifier = Modifier.fillMaxSize()
                                        )
                                    }
                                    Box(
                                        modifier = Modifier
                                            .fillMaxSize()
                                            .background(Color.Black.copy(alpha = 0.18f))
                                    )
                                    if (act.durationText.isNotBlank()) {
                                        Text(
                                            text = act.durationText,
                                            color = Color.White,
                                            fontSize = 10.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            modifier = Modifier
                                                .align(Alignment.BottomEnd)
                                                .padding(4.dp)
                                                .background(Color.Black.copy(alpha = 0.78f), RoundedCornerShape(4.dp))
                                                .padding(horizontal = 4.dp, vertical = 1.dp)
                                        )
                                    }
                                    LinearProgressIndicator(
                                        progress = { prog },
                                        color = YtPrimaryRed,
                                        trackColor = Color.Black.copy(alpha = 0.35f),
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .height(3.dp)
                                            .align(Alignment.BottomCenter)
                                    )
                                }
                                Spacer(modifier = Modifier.width(12.dp))
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = act.title,
                                        color = MaterialTheme.colorScheme.onBackground,
                                        fontSize = 14.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                        lineHeight = 18.sp
                                    )
                                    if (act.channelName.isNotBlank()) {
                                        Spacer(modifier = Modifier.height(2.dp))
                                        Text(
                                            text = act.channelName,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            fontSize = 12.sp,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                    Spacer(modifier = Modifier.height(3.dp))
                                    Text(
                                        text = "Downloading… ${(prog * 100).toInt()}%",
                                        color = YtPrimaryRed,
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.Medium
                                    )
                                }
                                IconButton(onClick = { DownloadManager.pauseDownload(act.id) }) {
                                    Icon(Icons.Default.Pause, contentDescription = "Pause download", tint = MaterialTheme.colorScheme.onBackground)
                                }
                                IconButton(onClick = { DownloadManager.cancelDownload(act.id) }) {
                                    Icon(Icons.Default.Close, contentDescription = "Cancel download", tint = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            }
                        }
                    }
                }
                if (playlistId == "downloads" && pausedDownloads.isNotEmpty()) {
                    items(pausedDownloads, key = { "paused_${it.id}" }) { pItem ->
                        val prog = (downloadProgress[pItem.id] ?: 0f).coerceIn(0f, 1f)
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(pItem.title, color = MaterialTheme.colorScheme.onBackground, fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text("Paused • ${(prog * 100).toInt()}%", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp)
                            }
                            IconButton(onClick = { DownloadManager.resumeDownload(context, pItem.id) }) {
                                Icon(Icons.Default.PlayArrow, contentDescription = "Resume download", tint = YtPrimaryRed)
                            }
                            IconButton(onClick = { DownloadManager.cancelDownload(pItem.id) }) {
                                Icon(Icons.Default.Close, contentDescription = "Cancel download", tint = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                }
                itemsIndexed(videos, key = { idx, v -> "pv_${idx}_${v.id}" }) { idx, video ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        val sizeMbText = if (playlistId == "downloads") {
                            val b = DownloadManager.getFileSizeBytes(video)
                            if (b > 0L) String.format("%.1f MB", b / (1024.0 * 1024.0)) else null
                        } else null
                        Column(modifier = Modifier.weight(1f)) {
                            CompactVideoCard(
                                video = video,
                                onClick = { VideoPlayerManager.playVideo(context, video) },
                                onChannelClick = { onOpenChannel(video.channelId.ifBlank { video.channelName }) }
                            )
                            if (sizeMbText != null) {
                                Text(
                                    text = "$sizeMbText • ${video.qualityLabel}",
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    fontSize = 11.sp,
                                    modifier = Modifier.padding(start = 14.dp, bottom = 4.dp)
                                )
                            }
                        }
                        if (isEditable) {
                            Column {
                                if (idx > 0) {
                                    IconButton(
                                        onClick = { LibraryStore.movePlaylistVideo(playlistId, idx, idx - 1) },
                                        modifier = Modifier.size(28.dp)
                                    ) {
                                        Icon(Icons.Default.KeyboardArrowUp, contentDescription = "Move up", modifier = Modifier.size(18.dp))
                                    }
                                }
                                if (idx < videos.lastIndex) {
                                    IconButton(
                                        onClick = { LibraryStore.movePlaylistVideo(playlistId, idx, idx + 1) },
                                        modifier = Modifier.size(28.dp)
                                    ) {
                                        Icon(Icons.Default.KeyboardArrowDown, contentDescription = "Move down", modifier = Modifier.size(18.dp))
                                    }
                                }
                            }
                            IconButton(
                                onClick = { LibraryStore.removeFromPlaylist(playlistId, video.id) },
                                modifier = Modifier.size(32.dp)
                            ) {
                                Icon(Icons.Default.Close, contentDescription = "Remove", tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(18.dp))
                            }
                        }
                    }
                }
            }
        }
    }

    if (showRenameDialog) {
        AlertDialog(
            onDismissRequest = { showRenameDialog = false },
            containerColor = MaterialTheme.colorScheme.surface,
            title = { Text("Rename playlist") },
            text = {
                OutlinedTextField(
                    value = renameText,
                    onValueChange = { renameText = it },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    LibraryStore.renamePlaylist(playlistId, renameText)
                    showRenameDialog = false
                }) {
                    Text("Save", color = YtPrimaryRed)
                }
            },
            dismissButton = {
                TextButton(onClick = { showRenameDialog = false }) { Text("Cancel") }
            }
        )
    }
}
