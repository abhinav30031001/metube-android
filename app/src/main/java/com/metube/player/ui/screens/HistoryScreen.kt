package com.metube.player.ui.screens

import android.widget.Toast

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.metube.player.data.local.ExtractorPrefs
import com.metube.player.data.local.LibraryStore
import com.metube.player.data.model.VideoItem
import com.metube.player.player.VideoPlayerManager
import com.metube.player.ui.components.CompactVideoCard
import com.metube.player.ui.theme.YtPrimaryRed
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

@kotlin.OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HistoryScreen(
    onBack: () -> Unit,
    onOpenChannel: (String) -> Unit = {},
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val history by LibraryStore.history.collectAsState()
    val historyTs by LibraryStore.historyTimestamps.collectAsState()

    var searchQuery by remember { mutableStateOf("") }
    var showSearchBar by remember { mutableStateOf(false) }
    var historyPaused by remember { mutableStateOf(ExtractorPrefs.isPauseHistoryEnabled()) }
    var showClearConfirm by remember { mutableStateOf(false) }

    val filtered = remember(history, searchQuery) {
        val q = searchQuery.trim()
        if (q.isBlank()) history
        else history.filter {
            it.title.contains(q, ignoreCase = true) || it.channelName.contains(q, ignoreCase = true)
        }
    }

    val grouped = remember(filtered, historyTs) {
        groupHistoryByDate(filtered, historyTs)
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
                text = "History",
                color = MaterialTheme.colorScheme.onBackground,
                fontSize = 19.sp,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.weight(1f)
            )
            IconButton(onClick = { showSearchBar = !showSearchBar }) {
                Icon(Icons.Default.Search, contentDescription = "Search history", tint = MaterialTheme.colorScheme.onBackground)
            }
            IconButton(
                onClick = {
                    val next = !historyPaused
                    historyPaused = next
                    ExtractorPrefs.setPauseHistoryEnabled(next)
                }
            ) {
                Icon(
                    imageVector = if (historyPaused) Icons.Default.PlayCircle else Icons.Default.PauseCircle,
                    contentDescription = if (historyPaused) "Resume watch history" else "Pause watch history",
                    tint = if (historyPaused) YtPrimaryRed else MaterialTheme.colorScheme.onBackground
                )
            }
            if (history.isNotEmpty()) {
                IconButton(onClick = { showClearConfirm = true }) {
                    Icon(Icons.Default.DeleteSweep, contentDescription = "Clear all history", tint = YtPrimaryRed)
                }
            }
        }

        if (showClearConfirm) {
            AlertDialog(
                onDismissRequest = { showClearConfirm = false },
                title = { Text("Clear watch history?") },
                text = { Text("This clears your watch history and resets local recommendations.") },
                confirmButton = {
                    TextButton(
                        onClick = {
                            showClearConfirm = false
                            LibraryStore.clearHistory()
                        }
                    ) { Text("Clear", color = YtPrimaryRed) }
                },
                dismissButton = {
                    TextButton(onClick = { showClearConfirm = false }) { Text("Cancel") }
                }
            )
        }

        if (historyPaused) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 4.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(MaterialTheme.colorScheme.surfaceVariant)
                    .padding(horizontal = 12.dp, vertical = 8.dp)
            ) {
                Text(
                    text = "Watch history is paused",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    fontSize = 12.5.sp
                )
            }
        }

        if (showSearchBar) {
            OutlinedTextField(
                value = searchQuery,
                onValueChange = { searchQuery = it },
                placeholder = { Text("Search watch history") },
                singleLine = true,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 6.dp)
            )
        }

        if (grouped.isEmpty()) {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text(
                    text = if (history.isEmpty()) "No watch history yet" else "No matching videos in history",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    fontSize = 14.sp
                )
            }
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(bottom = 120.dp)
            ) {
                grouped.forEach { (groupTitle, itemsInGroup) ->
                    item(key = "hdr_$groupTitle") {
                        Text(
                            text = groupTitle,
                            color = MaterialTheme.colorScheme.onBackground,
                            fontSize = 15.sp,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp)
                        )
                    }
                    items(itemsInGroup, key = { "${groupTitle}_${it.id}" }) { video ->
                        val dismissState = rememberSwipeToDismissBoxState(
                            confirmValueChange = { valDismiss ->
                                if (valDismiss == SwipeToDismissBoxValue.EndToStart) {
                                    LibraryStore.removeFromHistory(video.id)
                                    true
                                } else false
                            }
                        )
                        SwipeToDismissBox(
                            state = dismissState,
                            enableDismissFromStartToEnd = false,
                            backgroundContent = {
                                Box(
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .background(YtPrimaryRed)
                                        .padding(horizontal = 20.dp),
                                    contentAlignment = Alignment.CenterEnd
                                ) {
                                    Icon(Icons.Default.Delete, contentDescription = "Remove", tint = Color.White)
                                }
                            }
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .background(MaterialTheme.colorScheme.background),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Box(modifier = Modifier.weight(1f)) {
                                    CompactVideoCard(
                                        video = video,
                                        onClick = { VideoPlayerManager.playVideo(context, video) },
                                        onChannelClick = { onOpenChannel(video.channelId.ifBlank { video.channelName }) }
                                    )
                                }
                                IconButton(
                                    onClick = {
                                        LibraryStore.markNotInterested(video.id)
                                        LibraryStore.removeFromHistory(video.id)
                                        Toast.makeText(context, "Removed from history & recommendations", Toast.LENGTH_SHORT).show()
                                    }
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.NotInterested,
                                        contentDescription = "Remove from recommendations",
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.size(18.dp)
                                    )
                                }
                                IconButton(
                                    onClick = { LibraryStore.removeFromHistory(video.id) },
                                    modifier = Modifier.padding(end = 4.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.Close,
                                        contentDescription = "Remove from history",
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.size(18.dp)
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

fun groupHistoryByDate(
    videos: List<VideoItem>,
    timestamps: Map<String, Long>,
    today: LocalDate = LocalDate.now(),
    zone: ZoneId = ZoneId.systemDefault()
): List<Pair<String, List<VideoItem>>> {
    if (videos.isEmpty()) return emptyList()
    val yesterday = today.minusDays(1)
    val weekAgo = today.minusDays(7)
    val buckets = linkedMapOf<String, MutableList<VideoItem>>(
        "Today" to mutableListOf(),
        "Yesterday" to mutableListOf(),
        "This week" to mutableListOf(),
        "Earlier" to mutableListOf()
    )
    for (v in videos) {
        val ts = timestamps[v.id]
        val label = if (ts == null || ts <= 0L) {
            "Earlier"
        } else {
            val d = Instant.ofEpochMilli(ts).atZone(zone).toLocalDate()
            when {
                !d.isBefore(today) -> "Today"
                d == yesterday -> "Yesterday"
                !d.isBefore(weekAgo) -> "This week"
                else -> "Earlier"
            }
        }
        buckets[label]?.add(v)
    }
    return buckets.entries.filter { it.value.isNotEmpty() }.map { it.key to it.value }
}
