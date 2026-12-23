package com.metube.player.ui.screens

import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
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
import com.metube.player.data.local.VideoPlaylist
import com.metube.player.data.model.VideoItem
import com.metube.player.data.network.YouTubeVideoExtractor
import com.metube.player.player.VideoPlayerManager
import com.metube.player.ui.components.ChannelAvatarBadge
import com.metube.player.ui.theme.YtPrimaryRed
import kotlinx.coroutines.launch

@Composable
fun LibraryScreen(
    modifier: Modifier = Modifier,
    reselectTick: Int = 0,
    onOpenSearch: () -> Unit = {},
    onOpenSettings: () -> Unit = {},
    onOpenHistory: () -> Unit = {},
    onOpenPlaylist: (String) -> Unit = {},
    onOpenDownloads: () -> Unit = {},
    onOpenWatchLater: () -> Unit = {},
    onOpenChannel: (String) -> Unit = {}
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val history by LibraryStore.history.collectAsState()
    val playlists by LibraryStore.playlists.collectAsState()
    val watchLater by LibraryStore.watchLater.collectAsState()
    val likedVideos by LibraryStore.likedVideos.collectAsState()
    val downloads by DownloadManager.downloadedVideos.collectAsState()
    val activeDownloads by DownloadManager.activeDownloads.collectAsState()

    var showNewPlaylistDialog by remember { mutableStateOf(false) }
    var newPlaylistName by remember { mutableStateOf("") }
    var showImportPlaylistDialog by remember { mutableStateOf(false) }
    var importPlaylistUrl by remember { mutableStateOf("") }
    var isImporting by remember { mutableStateOf(false) }

    val listState = androidx.compose.foundation.lazy.rememberLazyListState()
    LaunchedEffect(reselectTick) {
        if (reselectTick > 0) listState.animateScrollToItem(0)
    }
    LazyColumn(
        state = listState,
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
        contentPadding = PaddingValues(bottom = 120.dp)
    ) {
        // Top Bar
        item(key = "you_topbar") {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .statusBarsPadding()
                    .padding(start = 16.dp, end = 6.dp, top = 8.dp, bottom = 6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Spacer(modifier = Modifier.weight(1f))
                IconButton(onClick = onOpenSearch) {
                    Icon(Icons.Default.Search, contentDescription = "Search", tint = MaterialTheme.colorScheme.onBackground)
                }
                IconButton(onClick = onOpenSettings) {
                    Icon(Icons.Default.Settings, contentDescription = "Settings", tint = MaterialTheme.colorScheme.onBackground)
                }
            }
        }

        // User Profile Header (Guest Mode)
        item(key = "you_header") {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                ChannelAvatarBadge(channelName = "M", sizeDp = 56)
                Spacer(modifier = Modifier.width(14.dp))
                Column {
                    Text(
                        text = "MeTube user",
                        color = MaterialTheme.colorScheme.onBackground,
                        fontSize = 21.sp,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = "Guest mode · Local encrypted library",
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        fontSize = 12.5.sp
                    )
                }
            }
        }

        // History Shelf
        item(key = "you_history_hdr") {
            ShelfHeaderRow(
                title = "History",
                actionLabel = "View all",
                onAction = onOpenHistory
            )
        }
        item(key = "you_history_shelf") {
            if (history.isEmpty()) {
                Text(
                    text = "Videos you watch will appear here",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    fontSize = 13.sp,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)
                )
            } else {
                LazyRow(
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    items(history.take(12), key = { "yh_${it.id}" }) { v ->
                        ShelfVideoCard(
                            video = v,
                            onClick = { VideoPlayerManager.playVideo(context, v) }
                        )
                    }
                }
            }
        }

        // Playlists Shelf + New + Import
        item(key = "you_playlists_hdr") {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 16.dp, end = 8.dp, top = 16.dp, bottom = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "Playlists",
                    color = MaterialTheme.colorScheme.onBackground,
                    fontSize = 18.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.weight(1f)
                )
                TextButton(onClick = { showImportPlaylistDialog = true }) {
                    Text("Import URL", color = if (MaterialTheme.colorScheme.background.luminance() < 0.5f) Color(0xFF3EA6FF) else Color(0xFF065FD4), fontSize = 13.sp)
                }
                TextButton(onClick = { showNewPlaylistDialog = true }) {
                    Text("+ New", color = YtPrimaryRed, fontSize = 13.sp, fontWeight = FontWeight.Bold)
                }
            }
        }
        item(key = "you_playlists_shelf") {
            LazyRow(
                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                item(key = "pl_watch_later") {
                    ShelfPlaylistCard(
                        title = "Watch later",
                        count = watchLater.size,
                        thumbUrl = watchLater.firstOrNull()?.thumbnailUrl.orEmpty(),
                        onClick = onOpenWatchLater
                    )
                }
                item(key = "pl_liked") {
                    ShelfPlaylistCard(
                        title = "Liked videos",
                        count = likedVideos.size,
                        thumbUrl = likedVideos.firstOrNull()?.thumbnailUrl.orEmpty(),
                        onClick = { onOpenPlaylist("liked") }
                    )
                }
                items(playlists, key = { it.id }) { pl ->
                    ShelfPlaylistCard(
                        title = pl.name,
                        count = pl.videos.size,
                        thumbUrl = pl.videos.firstOrNull()?.thumbnailUrl.orEmpty(),
                        onClick = { onOpenPlaylist(pl.id) }
                    )
                }
            }
        }

        // Quick Library Rows
        item(key = "you_rows") {
            Spacer(modifier = Modifier.height(12.dp))
            HorizontalDivider(color = MaterialTheme.colorScheme.outline)
            YouActionRow(
                icon = Icons.Default.Download,
                title = "Downloads",
                count = if (activeDownloads.isNotEmpty()) "${downloads.size} videos · ${activeDownloads.size} downloading" else "${downloads.size} videos",
                onClick = onOpenDownloads
            )
            YouActionRow(
                icon = Icons.Default.WatchLater,
                title = "Watch later",
                count = "${watchLater.size} videos",
                onClick = onOpenWatchLater
            )
            YouActionRow(
                icon = Icons.Default.ThumbUp,
                title = "Liked videos",
                count = "${likedVideos.size} videos",
                onClick = { onOpenPlaylist("liked") }
            )
            HorizontalDivider(color = MaterialTheme.colorScheme.outline)
            YouActionRow(
                icon = Icons.Default.Settings,
                title = "Settings",
                count = "Theme, Playback, Backup & About",
                onClick = onOpenSettings
            )
        }
    }

    if (showNewPlaylistDialog) {
        AlertDialog(
            onDismissRequest = { showNewPlaylistDialog = false },
            containerColor = MaterialTheme.colorScheme.surface,
            title = { Text("New Playlist") },
            text = {
                OutlinedTextField(
                    value = newPlaylistName,
                    onValueChange = { newPlaylistName = it },
                    placeholder = { Text("Playlist name") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    val created = LibraryStore.createPlaylist(newPlaylistName)
                    if (created != null) {
                        newPlaylistName = ""
                        showNewPlaylistDialog = false
                    }
                }) { Text("Create", color = YtPrimaryRed) }
            },
            dismissButton = {
                TextButton(onClick = { showNewPlaylistDialog = false }) { Text("Cancel") }
            }
        )
    }

    if (showImportPlaylistDialog) {
        AlertDialog(
            onDismissRequest = { if (!isImporting) showImportPlaylistDialog = false },
            containerColor = MaterialTheme.colorScheme.surface,
            title = { Text("Import YouTube Playlist") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "Paste a public YouTube playlist URL or list=ID (read-only import).",
                        fontSize = 12.5.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    OutlinedTextField(
                        value = importPlaylistUrl,
                        onValueChange = { importPlaylistUrl = it },
                        placeholder = { Text("https://www.youtube.com/playlist?list=PL...") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    if (isImporting) {
                        LinearProgressIndicator(color = YtPrimaryRed, modifier = Modifier.fillMaxWidth())
                    }
                }
            },
            confirmButton = {
                TextButton(
                    enabled = !isImporting && importPlaylistUrl.isNotBlank(),
                    onClick = {
                        isImporting = true
                        scope.launch {
                            val (plTitle, plVideos) = YouTubeVideoExtractor.fetchPlaylistDetails(importPlaylistUrl)
                            isImporting = false
                            if (plVideos.isNotEmpty()) {
                                LibraryStore.importExternalPlaylist(plTitle, plVideos)
                                importPlaylistUrl = ""
                                showImportPlaylistDialog = false
                                Toast.makeText(context, "Imported \"$plTitle\" (${plVideos.size} videos)", Toast.LENGTH_SHORT).show()
                            } else {
                                Toast.makeText(context, "Could not load videos from that playlist", Toast.LENGTH_SHORT).show()
                            }
                        }
                    }
                ) { Text("Import", color = YtPrimaryRed) }
            },
            dismissButton = {
                TextButton(enabled = !isImporting, onClick = { showImportPlaylistDialog = false }) { Text("Cancel") }
            }
        )
    }
}

@Composable
private fun ShelfHeaderRow(title: String, actionLabel: String, onAction: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 16.dp, end = 8.dp, top = 12.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = title,
            color = MaterialTheme.colorScheme.onBackground,
            fontSize = 18.sp,
            fontWeight = FontWeight.Bold,
            modifier = Modifier.weight(1f)
        )
        OutlinedButton(
            onClick = onAction,
            shape = RoundedCornerShape(18.dp),
            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
            modifier = Modifier.height(30.dp)
        ) {
            Text(actionLabel, fontSize = 12.sp, color = MaterialTheme.colorScheme.onBackground)
        }
    }
}

@Composable
private fun ShelfVideoCard(video: VideoItem, onClick: () -> Unit) {
    Column(
        modifier = Modifier
            .width(148.dp)
            .clickable(onClick = onClick)
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(84.dp)
                .clip(RoundedCornerShape(8.dp))
                .background(MaterialTheme.colorScheme.surfaceVariant)
        ) {
            AsyncImage(
                model = video.thumbnailUrl,
                contentDescription = video.title,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize()
            )
            if (video.durationText.isNotBlank()) {
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(4.dp)
                        .clip(RoundedCornerShape(4.dp))
                        .background(Color.Black.copy(alpha = 0.8f))
                        .padding(horizontal = 5.dp, vertical = 1.dp)
                ) {
                    Text(video.durationText, color = Color.White, fontSize = 10.sp)
                }
            }
        }
        Spacer(modifier = Modifier.height(5.dp))
        Text(
            text = video.title,
            color = MaterialTheme.colorScheme.onBackground,
            fontSize = 12.5.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            lineHeight = 16.sp
        )
        Text(
            text = video.channelName,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            fontSize = 11.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
private fun ShelfPlaylistCard(
    title: String,
    count: Int,
    thumbUrl: String,
    onClick: () -> Unit
) {
    Column(
        modifier = Modifier
            .width(148.dp)
            .clickable(onClick = onClick)
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(84.dp)
                .clip(RoundedCornerShape(8.dp))
                .background(MaterialTheme.colorScheme.surfaceVariant),
            contentAlignment = Alignment.Center
        ) {
            if (thumbUrl.isNotBlank()) {
                AsyncImage(
                    model = thumbUrl,
                    contentDescription = title,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize()
                )
            } else {
                Icon(
                    imageVector = Icons.Default.PlaylistPlay,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(32.dp)
                )
            }
            Box(
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(4.dp)
                    .clip(RoundedCornerShape(4.dp))
                    .background(Color.Black.copy(alpha = 0.8f))
                    .padding(horizontal = 6.dp, vertical = 2.dp)
            ) {
                Text("$count", color = Color.White, fontSize = 10.5.sp, fontWeight = FontWeight.SemiBold)
            }
        }
        Spacer(modifier = Modifier.height(5.dp))
        Text(
            text = title,
            color = MaterialTheme.colorScheme.onBackground,
            fontSize = 13.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
private fun YouActionRow(
    icon: ImageVector,
    title: String,
    count: String,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.onBackground, modifier = Modifier.size(22.dp))
        Spacer(modifier = Modifier.width(16.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(title, color = MaterialTheme.colorScheme.onBackground, fontSize = 15.sp, fontWeight = FontWeight.Medium)
            Text(count, color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp)
        }
        Icon(Icons.Default.KeyboardArrowRight, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
