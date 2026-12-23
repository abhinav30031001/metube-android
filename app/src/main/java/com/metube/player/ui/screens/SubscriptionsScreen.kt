package com.metube.player.ui.screens

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.metube.player.data.local.LibraryStore
import com.metube.player.data.model.ChannelItem
import com.metube.player.player.VideoPlayerManager
import com.metube.player.ui.components.ChannelAvatarBadge
import com.metube.player.ui.components.MeTubeLogo
import com.metube.player.ui.components.ShimmerVideoCard
import com.metube.player.ui.components.VideoCard
import com.metube.player.ui.theme.YtPrimaryRed
import com.metube.player.ui.viewmodel.SubscriptionFeedFilter
import com.metube.player.ui.viewmodel.SubscriptionsViewModel
import com.metube.player.ui.viewmodel.UiState

@OptIn(ExperimentalFoundationApi::class, ExperimentalMaterial3Api::class)
@Composable
fun SubscriptionsScreen(
    reselectTick: Int = 0,
    onOpenSearch: () -> Unit = {},
    onOpenSettings: () -> Unit = {},
    onOpenChannel: (String) -> Unit = {},
    modifier: Modifier = Modifier,
    subscriptionsViewModel: SubscriptionsViewModel = viewModel()
) {
    val context = LocalContext.current
    val subscriptions by subscriptionsViewModel.subscriptions.collectAsState()
    val selectedFilter by subscriptionsViewModel.selectedFilter.collectAsState()
    val selectedGroupId by subscriptionsViewModel.selectedGroupId.collectAsState()
    val groups by LibraryStore.subscriptionGroups.collectAsState()
    var showNewGroupDialog by remember { mutableStateOf(false) }
    var newGroupName by remember { mutableStateOf("") }
    val uiState by subscriptionsViewModel.uiState.collectAsState()
    val channelsWithNew by subscriptionsViewModel.channelsWithNew.collectAsState()

    val listState = rememberSaveable(saver = LazyListState.Saver) { LazyListState() }
    var showAllChannelsSheet by remember { mutableStateOf(false) }
    var menuChannel by remember { mutableStateOf<ChannelItem?>(null) }

    LaunchedEffect(subscriptions.size) {
        subscriptionsViewModel.loadFeed(forceRefresh = false)
    }

    LaunchedEffect(reselectTick) {
        if (reselectTick > 0) {
            if (listState.firstVisibleItemIndex > 0) {
                listState.animateScrollToItem(0)
            } else {
                subscriptionsViewModel.loadFeed(forceRefresh = true)
            }
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
    ) {
        // Top Header
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .statusBarsPadding()
                .padding(start = 16.dp, end = 6.dp, top = 2.dp, bottom = 2.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            MeTubeLogo(title = "Subscriptions", modifier = Modifier.weight(1f))
            IconButton(onClick = { subscriptionsViewModel.loadFeed(forceRefresh = true) }) {
                Icon(Icons.Default.Refresh, contentDescription = "Refresh", tint = MaterialTheme.colorScheme.onBackground)
            }
            IconButton(onClick = onOpenSearch) {
                Icon(Icons.Default.Search, contentDescription = "Search", tint = MaterialTheme.colorScheme.onBackground)
            }

        }

        // Subscribed Channels Avatar Strip + "All" button
        if (subscriptions.isNotEmpty()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                LazyRow(
                    modifier = Modifier.weight(1f),
                    contentPadding = PaddingValues(horizontal = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    itemsIndexed(subscriptions, key = { idx, ch -> "${idx}_${ch.id.ifBlank { ch.name }}" }) { _, ch ->
                        val hasNew = channelsWithNew.contains(ch.id.ifBlank { ch.name })
                        Column(
                            modifier = Modifier
                                .width(60.dp)
                                .combinedClickable(
                                    onClick = { onOpenChannel(ch.id.ifBlank { ch.name }) },
                                    onLongClick = { menuChannel = ch }
                                ),
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                            Box {
                                ChannelAvatarBadge(
                                    channelName = ch.name,
                                    avatarUrl = ch.thumbnailUrl,
                                    sizeDp = 42
                                )
                                if (hasNew) {
                                    Box(
                                        modifier = Modifier
                                            .size(10.dp)
                                            .align(Alignment.BottomEnd)
                                            .clip(CircleShape)
                                            .background(Color(0xFF3EA6FF))
                                    )
                                }
                            }
                            Spacer(modifier = Modifier.height(4.dp))
                            Text(
                                text = ch.name,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                fontSize = 11.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
                TextButton(onClick = { showAllChannelsSheet = true }) {
                    Text("All", color = Color(0xFF3EA6FF), fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                }
            }

            // Filter chips: All, Today, Videos, Shorts, Live
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 12.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                SubscriptionFeedFilter.entries.forEach { f ->
                    val selected = f == selectedFilter
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .background(
                                if (selected) MaterialTheme.colorScheme.onBackground
                                else MaterialTheme.colorScheme.surfaceVariant
                            )
                            .clickable { subscriptionsViewModel.selectFilter(f) }
                            .padding(horizontal = 12.dp, vertical = 6.dp)
                    ) {
                        Text(
                            text = f.label,
                            color = if (selected) MaterialTheme.colorScheme.background else MaterialTheme.colorScheme.onBackground,
                            fontSize = 13.sp,
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium
                        )
                    }
                }
                groups.forEach { g ->
                    val gSelected = g.id == selectedGroupId
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .background(
                                if (gSelected) YtPrimaryRed
                                else MaterialTheme.colorScheme.surfaceVariant
                            )
                            .combinedClickable(
                                onClick = { subscriptionsViewModel.selectGroup(g.id) },
                                onLongClick = {
                                    if (selectedGroupId == g.id) subscriptionsViewModel.selectGroup(null)
                                    LibraryStore.deleteSubscriptionGroup(g.id)
                                }
                            )
                            .padding(horizontal = 12.dp, vertical = 6.dp)
                    ) {
                        Text(
                            text = g.name,
                            color = if (gSelected) Color.White else MaterialTheme.colorScheme.onBackground,
                            fontSize = 13.sp,
                            fontWeight = if (gSelected) FontWeight.SemiBold else FontWeight.Medium
                        )
                    }
                }
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .background(MaterialTheme.colorScheme.surfaceVariant)
                        .clickable { showNewGroupDialog = true }
                        .padding(horizontal = 10.dp, vertical = 6.dp)
                ) {
                    Text(
                        text = "+ Group",
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        fontSize = 12.5.sp,
                        fontWeight = FontWeight.Medium
                    )
                }
            }
        }

        when (val st = uiState) {
            is UiState.Loading -> {
                LazyColumn(modifier = Modifier.fillMaxSize()) {
                    items(4) { ShimmerVideoCard() }
                }
            }
            is UiState.Empty -> {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text(
                        text = st.message,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        fontSize = 14.sp,
                        modifier = Modifier.padding(24.dp)
                    )
                }
            }
            is UiState.Error -> {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.padding(24.dp)) {
                        Text(st.message, color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 14.sp)
                        Spacer(modifier = Modifier.height(10.dp))
                        Button(
                            onClick = { subscriptionsViewModel.loadFeed(forceRefresh = true) },
                            colors = ButtonDefaults.buttonColors(containerColor = YtPrimaryRed)
                        ) {
                            Text("Retry", color = Color.White, fontWeight = FontWeight.Bold)
                        }
                    }
                }
            }
            is UiState.Content -> {
                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(bottom = 120.dp)
                ) {
                    itemsIndexed(st.data, key = { idx, v -> "${idx}_${v.id}" }) { _, video ->
                        VideoCard(
                            video = video,
                            onClick = { VideoPlayerManager.playVideo(context, video) },
                            onChannelClick = { onOpenChannel(video.channelId.ifBlank { video.channelName }) }
                        )
                    }
                }
            }
        }
    }

    if (showAllChannelsSheet) {
        ModalBottomSheet(
            onDismissRequest = { showAllChannelsSheet = false },
            containerColor = MaterialTheme.colorScheme.surface,
            contentColor = MaterialTheme.colorScheme.onSurface
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp)
                    .padding(bottom = 24.dp)
            ) {
                Text("All subscriptions (${subscriptions.size})", fontSize = 17.sp, fontWeight = FontWeight.Bold)
                Spacer(modifier = Modifier.height(10.dp))
                LazyColumn(modifier = Modifier.heightIn(max = 420.dp)) {
                    itemsIndexed(subscriptions, key = { idx, ch -> "${idx}_${ch.id.ifBlank { ch.name }}" }) { _, ch ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    showAllChannelsSheet = false
                                    onOpenChannel(ch.id.ifBlank { ch.name })
                                }
                                .padding(vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            ChannelAvatarBadge(channelName = ch.name, avatarUrl = ch.thumbnailUrl, sizeDp = 40)
                            Spacer(modifier = Modifier.width(12.dp))
                            Text(
                                text = ch.name,
                                fontSize = 15.sp,
                                fontWeight = FontWeight.Medium,
                                modifier = Modifier.weight(1f)
                            )
                            TextButton(onClick = { LibraryStore.toggleSubscription(ch) }) {
                                Text("Unsubscribe", color = YtPrimaryRed, fontSize = 12.sp)
                            }
                        }
                    }
                }
            }
        }
    }

    menuChannel?.let { ch ->
        ModalBottomSheet(
            onDismissRequest = { menuChannel = null },
            containerColor = MaterialTheme.colorScheme.surface,
            contentColor = MaterialTheme.colorScheme.onSurface
        ) {
            Column(modifier = Modifier.fillMaxWidth().padding(bottom = 20.dp)) {
                Text(
                    text = ch.name,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.padding(horizontal = 20.dp, vertical = 10.dp)
                )
                ListItem(
                    headlineContent = { Text("Open channel") },
                    leadingContent = { Icon(Icons.Default.AccountCircle, contentDescription = null) },
                    modifier = Modifier.clickable {
                        menuChannel = null
                        onOpenChannel(ch.id.ifBlank { ch.name })
                    }
                )
                if (groups.isNotEmpty()) {
                    val chKey = ch.id.ifBlank { ch.name }.lowercase()
                    groups.forEach { g ->
                        val inGroup = g.channelKeys.any { it.equals(chKey, ignoreCase = true) || it.equals(ch.name, ignoreCase = true) }
                        ListItem(
                            headlineContent = { Text(if (inGroup) "Remove from ${g.name}" else "Add to ${g.name}") },
                            leadingContent = {
                                Icon(
                                    if (inGroup) Icons.Default.CheckBox else Icons.Default.CheckBoxOutlineBlank,
                                    contentDescription = null,
                                    tint = if (inGroup) YtPrimaryRed else MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            },
                            modifier = Modifier.clickable {
                                LibraryStore.toggleChannelInGroup(g.id, chKey)
                            }
                        )
                    }
                }
                ListItem(
                    headlineContent = { Text("Unsubscribe", color = YtPrimaryRed) },
                    leadingContent = { Icon(Icons.Default.NotificationsOff, contentDescription = null, tint = YtPrimaryRed) },
                    modifier = Modifier.clickable {
                        menuChannel = null
                        LibraryStore.toggleSubscription(ch)
                    }
                )
            }
        }
    
    if (showNewGroupDialog) {
        AlertDialog(
            onDismissRequest = { showNewGroupDialog = false },
            containerColor = MaterialTheme.colorScheme.surface,
            title = { Text("New Subscription Group", fontWeight = FontWeight.Bold) },
            text = {
                OutlinedTextField(
                    value = newGroupName,
                    onValueChange = { newGroupName = it },
                    singleLine = true,
                    label = { Text("Group name (e.g. Tech, Music)") }
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    val clean = newGroupName.trim()
                    if (clean.isNotEmpty()) {
                        LibraryStore.createSubscriptionGroup(clean)
                    }
                    newGroupName = ""
                    showNewGroupDialog = false
                }) { Text("Create", color = YtPrimaryRed) }
            },
            dismissButton = {
                TextButton(onClick = { showNewGroupDialog = false }) { Text("Cancel") }
            }
        )
    }

}
}
