package com.metube.player.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Shuffle
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.metube.player.data.local.LibraryStore
import com.metube.player.data.model.ChannelItem
import com.metube.player.data.model.VideoItem
import com.metube.player.data.network.YouTubeVideoExtractor
import com.metube.player.player.VideoPlayerManager
import com.metube.player.ui.theme.*

@Composable
fun ChannelSheetDialog(
    channel: ChannelItem,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val subscriptions by LibraryStore.subscriptions.collectAsState()
    val isSub = subscriptions.any { it.id == channel.id || it.name.equals(channel.name, true) }
    var videos by remember(channel.id) { mutableStateOf<List<VideoItem>>(emptyList()) }
    var isLoading by remember(channel.id) { mutableStateOf(true) }
    var reloadTick by remember(channel.id) { mutableStateOf(0) }

    LaunchedEffect(channel.id, channel.name, reloadTick) {
        isLoading = true
        videos = YouTubeVideoExtractor.fetchChannelVideos(channel)
        isLoading = false
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.background)
                .statusBarsPadding()
                .navigationBarsPadding()
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 10.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(onClick = onDismiss) {
                    Icon(Icons.Default.Close, contentDescription = "Close", tint = MaterialTheme.colorScheme.onBackground)
                }
                ChannelAvatarBadge(channelName = channel.name, sizeDp = 40)
                Spacer(modifier = Modifier.width(10.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(channel.name, color = MaterialTheme.colorScheme.onBackground, fontSize = 17.sp, fontWeight = FontWeight.Bold, maxLines = 1)
                    Text("${videos.size} videos", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp)
                }
                if (videos.isNotEmpty()) {
                    IconButton(onClick = {
                        onDismiss()
                        VideoPlayerManager.playPlaylist(context, videos, shuffle = false)
                    }) {
                        Icon(Icons.Default.PlayArrow, contentDescription = "Play all", tint = YtPrimaryRed)
                    }
                    IconButton(onClick = {
                        onDismiss()
                        VideoPlayerManager.playPlaylist(context, videos, shuffle = true)
                    }) {
                        Icon(Icons.Default.Shuffle, contentDescription = "Shuffle", tint = MaterialTheme.colorScheme.onBackground)
                    }
                }
                Button(
                    onClick = { LibraryStore.toggleSubscription(channel) },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (isSub) MaterialTheme.colorScheme.surfaceVariant else MaterialTheme.colorScheme.onBackground,
                        contentColor = if (isSub) MaterialTheme.colorScheme.onBackground else MaterialTheme.colorScheme.background
                    ),
                    shape = RoundedCornerShape(18.dp),
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp)
                ) {
                    Text(if (isSub) "Subscribed" else "Subscribe", fontSize = 12.sp, fontWeight = FontWeight.Bold)
                }
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.surfaceVariant)

            if (isLoading) {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(color = YtPrimaryRed)
                }
            } else if (videos.isEmpty()) {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text("No videos found for ${channel.name}", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 14.sp)
                        Spacer(modifier = Modifier.height(8.dp))
                        TextButton(onClick = { reloadTick++ }) {
                            Icon(Icons.Default.Refresh, contentDescription = null, tint = YtPrimaryRed, modifier = Modifier.size(16.dp))
                            Spacer(modifier = Modifier.width(4.dp))
                            Text("Retry", color = YtPrimaryRed, fontWeight = FontWeight.Bold)
                        }
                    }
                }
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(vertical = 8.dp)
                ) {
                    items(videos.distinctBy { it.id }, key = { it.id }) { v ->
                        VideoCard(
                            video = v,
                            onClick = {
                                onDismiss()
                                VideoPlayerManager.playVideo(context, v)
                            }
                        )
                    }
                }
            }
        }
    }
}
