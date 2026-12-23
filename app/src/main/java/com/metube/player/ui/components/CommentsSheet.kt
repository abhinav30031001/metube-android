package com.metube.player.ui.components

import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.ClickableText
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.metube.player.data.model.ChannelItem
import com.metube.player.data.model.CommentItem
import com.metube.player.ui.theme.YtPrimaryRed
import com.metube.player.ui.viewmodel.CommentsViewModel
import com.metube.player.ui.viewmodel.ReplyThreadState
import com.metube.player.ui.viewmodel.UiState

@Composable
fun CommentsSheet(
    videoId: String,
    commentsToken: String?,
    commentCountText: String,
    onDismiss: () -> Unit,
    onSeekMs: (Long) -> Unit,
    onOpenChannel: (ChannelItem) -> Unit,
    modifier: Modifier = Modifier,
    commentsViewModel: CommentsViewModel = viewModel()
) {
    val context = LocalContext.current
    val uiState by commentsViewModel.uiState.collectAsState()
    val sortOptions by commentsViewModel.sortOptions.collectAsState()
    val selectedSort by commentsViewModel.selectedSort.collectAsState()
    val nextToken by commentsViewModel.nextToken.collectAsState()
    val isLoadingMore by commentsViewModel.isLoadingMore.collectAsState()
    val loadMoreError by commentsViewModel.loadMoreError.collectAsState()
    val repliesMap by commentsViewModel.repliesMap.collectAsState()
    val likedIds by commentsViewModel.likedIds.collectAsState()
    val dislikedIds by commentsViewModel.dislikedIds.collectAsState()

    var showSortMenu by remember { mutableStateOf(false) }
    val listState = remember(videoId, selectedSort) { LazyListState() }

    LaunchedEffect(videoId, commentsToken) {
        commentsViewModel.loadForVideo(videoId, commentsToken)
    }

    val comments = (uiState as? UiState.Content)?.data.orEmpty()
    val lastVisible by remember {
        derivedStateOf { listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: -1 }
    }
    LaunchedEffect(lastVisible, comments.size, nextToken, isLoadingMore) {
        if (nextToken != null && !isLoadingMore && comments.isNotEmpty() && lastVisible >= comments.size - 3) {
            commentsViewModel.loadMore()
        }
    }

    Surface(
        modifier = modifier.fillMaxSize(),
        shape = RoundedCornerShape(topStart = 16.dp, topEnd = 16.dp),
        color = MaterialTheme.colorScheme.surface,
        tonalElevation = 2.dp
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            // Drag handle
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 8.dp, bottom = 4.dp),
                contentAlignment = Alignment.Center
            ) {
                Box(
                    modifier = Modifier
                        .width(36.dp)
                        .height(4.dp)
                        .clip(RoundedCornerShape(2.dp))
                        .background(MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f))
                )
            }

            // Header: Comments · count, Sort dropdown, Close button
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 16.dp, end = 6.dp, bottom = 6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = if (commentCountText.isNotBlank()) "Comments · $commentCountText" else "Comments",
                    color = MaterialTheme.colorScheme.onSurface,
                    fontSize = 17.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.weight(1f)
                )
                if (sortOptions.isNotEmpty()) {
                    Box {
                        TextButton(onClick = { showSortMenu = true }) {
                            Icon(
                                imageVector = Icons.Default.Sort,
                                contentDescription = "Sort comments",
                                tint = MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(modifier = Modifier.width(4.dp))
                            Text(
                                text = selectedSort,
                                color = MaterialTheme.colorScheme.onSurface,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Medium
                            )
                        }
                        DropdownMenu(
                            expanded = showSortMenu,
                            onDismissRequest = { showSortMenu = false },
                            modifier = Modifier.background(MaterialTheme.colorScheme.surface)
                        ) {
                            sortOptions.forEach { opt ->
                                DropdownMenuItem(
                                    text = {
                                        Text(
                                            text = opt.label,
                                            color = MaterialTheme.colorScheme.onSurface,
                                            fontWeight = if (opt.label == selectedSort) FontWeight.Bold else FontWeight.Normal
                                        )
                                    },
                                    onClick = {
                                        showSortMenu = false
                                        commentsViewModel.selectSort(opt)
                                    }
                                )
                            }
                        }
                    }
                }
                IconButton(onClick = onDismiss) {
                    Icon(
                        imageVector = Icons.Default.Close,
                        contentDescription = "Close comments",
                        tint = MaterialTheme.colorScheme.onSurface
                    )
                }
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outline)

            // Comments list
            Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                when (val st = uiState) {
                    is UiState.Loading -> {
                        LazyColumn(modifier = Modifier.fillMaxSize()) {
                            items(6) { ShimmerCommentRow() }
                        }
                    }
                    is UiState.Empty -> {
                        Box(
                            modifier = Modifier.fillMaxSize().padding(24.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = st.message,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                fontSize = 14.sp
                            )
                        }
                    }
                    is UiState.Error -> {
                        Column(
                            modifier = Modifier.fillMaxSize().padding(24.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.Center
                        ) {
                            Text(
                                text = st.message,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                fontSize = 14.sp
                            )
                            Spacer(modifier = Modifier.height(10.dp))
                            Button(
                                onClick = { commentsViewModel.retry() },
                                colors = ButtonDefaults.buttonColors(containerColor = YtPrimaryRed)
                            ) {
                                Text("Retry", color = Color.White, fontWeight = FontWeight.Bold)
                            }
                        }
                    }
                    is UiState.Content -> {
                        LazyColumn(
                            state = listState,
                            modifier = Modifier.fillMaxSize(),
                            contentPadding = PaddingValues(vertical = 8.dp)
                        ) {
                            itemsIndexed(st.data, key = { idx, c -> "cm_${idx}_${c.id}" }) { _, comment ->
                                CommentThreadItem(
                                    comment = comment,
                                    isLiked = likedIds.contains(comment.id),
                                    isDisliked = dislikedIds.contains(comment.id),
                                    replyState = repliesMap[comment.id],
                                    onToggleLike = { commentsViewModel.toggleCommentLike(comment.id) },
                                    onToggleDislike = { commentsViewModel.toggleCommentDislike(comment.id) },
                                    onToggleReplies = { commentsViewModel.toggleReplies(comment) },
                                    onLoadMoreReplies = { commentsViewModel.loadMoreReplies(comment.id) },
                                    onSeekMs = onSeekMs,
                                    onOpenChannel = onOpenChannel,
                                    onReplyComposeBlocked = {
                                        Toast.makeText(
                                            context,
                                            "Commenting needs a Google account, which MeTube doesn't support.",
                                            Toast.LENGTH_LONG
                                        ).show()
                                    }
                                )
                            }
                            if (nextToken != null && (isLoadingMore || loadMoreError != null)) {
                                item(key = "comments_footer") {
                                    Box(
                                        modifier = Modifier.fillMaxWidth().padding(14.dp),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        if (isLoadingMore) {
                                            CircularProgressIndicator(
                                                color = YtPrimaryRed,
                                                strokeWidth = 2.5.dp,
                                                modifier = Modifier.size(22.dp)
                                            )
                                        } else {
                                            TextButton(onClick = { commentsViewModel.loadMore() }) {
                                                Text(loadMoreError ?: "Retry", color = YtPrimaryRed)
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // Read-only "Add a comment..." bar for visual parity
            HorizontalDivider(color = MaterialTheme.colorScheme.outline)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable {
                        Toast.makeText(
                            context,
                            "Commenting needs a Google account, which MeTube doesn't support.",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                ChannelAvatarBadge(channelName = "G", sizeDp = 28)
                Spacer(modifier = Modifier.width(10.dp))
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(18.dp))
                        .background(MaterialTheme.colorScheme.surfaceVariant)
                        .padding(horizontal = 14.dp, vertical = 8.dp)
                ) {
                    Text(
                        text = "Add a comment…",
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        fontSize = 13.sp
                    )
                }
            }
        }
    }
}

@Composable
private fun CommentThreadItem(
    comment: CommentItem,
    isLiked: Boolean,
    isDisliked: Boolean,
    replyState: ReplyThreadState?,
    onToggleLike: () -> Unit,
    onToggleDislike: () -> Unit,
    onToggleReplies: () -> Unit,
    onLoadMoreReplies: () -> Unit,
    onSeekMs: (Long) -> Unit,
    onOpenChannel: (ChannelItem) -> Unit,
    onReplyComposeBlocked: () -> Unit,
    isReply: Boolean = false
) {
    var expanded by remember(comment.id) { mutableStateOf(false) }
    var hasOverflow by remember(comment.id) { mutableStateOf(false) }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(
                start = if (isReply) 52.dp else 14.dp,
                end = 14.dp,
                top = 8.dp,
                bottom = 8.dp
            )
    ) {
        if (comment.isPinned) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.padding(start = 48.dp, bottom = 4.dp)
            ) {
                Icon(
                    imageVector = Icons.Default.PushPin,
                    contentDescription = "Pinned",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(12.dp)
                )
                Spacer(modifier = Modifier.width(4.dp))
                Text(
                    text = "Pinned by creator",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Medium
                )
            }
        }

        Row(verticalAlignment = Alignment.Top) {
            ChannelAvatarBadge(
                channelName = comment.author,
                avatarUrl = comment.authorThumbnailUrl,
                sizeDp = if (isReply) 28 else 36,
                onClick = {
                    onOpenChannel(
                        ChannelItem(
                            id = comment.authorChannelId.ifBlank { comment.author },
                            name = comment.author,
                            thumbnailUrl = comment.authorThumbnailUrl
                        )
                    )
                }
            )
            Spacer(modifier = Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (comment.isCreator) {
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(10.dp))
                                .background(MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.25f))
                                .padding(horizontal = 7.dp, vertical = 1.dp)
                        ) {
                            Text(
                                text = comment.author,
                                color = MaterialTheme.colorScheme.onSurface,
                                fontSize = 11.5.sp,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    } else {
                        Text(
                            text = comment.author,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.clickable {
                                onOpenChannel(
                                    ChannelItem(
                                        id = comment.authorChannelId.ifBlank { comment.author },
                                        name = comment.author,
                                        thumbnailUrl = comment.authorThumbnailUrl
                                    )
                                )
                            }
                        )
                    }
                    if (comment.memberBadge.isNotBlank()) {
                        Spacer(modifier = Modifier.width(4.dp))
                        Icon(
                            imageVector = Icons.Default.Stars,
                            contentDescription = comment.memberBadge,
                            tint = Color(0xFF2BA640),
                            modifier = Modifier.size(13.dp)
                        )
                    }
                    if (comment.publishedText.isNotBlank()) {
                        Text(
                            text = " · ${comment.publishedText}",
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            fontSize = 11.5.sp,
                            maxLines = 1
                        )
                    }
                }

                Spacer(modifier = Modifier.height(4.dp))
                CommentRichText(
                    text = comment.text,
                    maxLines = if (expanded) Int.MAX_VALUE else 4,
                    onHasOverflow = { if (!expanded) hasOverflow = it },
                    onSeekMs = onSeekMs,
                    onMentionClick = { handle ->
                        onOpenChannel(ChannelItem(id = handle, name = handle, handle = handle))
                    }
                )
                if (hasOverflow) {
                    Text(
                        text = if (expanded) "Show less" else "Read more",
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier
                            .padding(top = 3.dp)
                            .clickable { expanded = !expanded }
                    )
                }

                // Action row: 👍 count, 👎, Reply, ❤ hearted
                Spacer(modifier = Modifier.height(6.dp))
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(14.dp)
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.clickable(onClick = onToggleLike)
                    ) {
                        Icon(
                            imageVector = Icons.Default.ThumbUp,
                            contentDescription = "Like comment",
                            tint = if (isLiked) YtPrimaryRed else MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(15.dp)
                        )
                        if (comment.likeCountText.isNotBlank() || isLiked) {
                            Spacer(modifier = Modifier.width(4.dp))
                            Text(
                                text = comment.likeCountText.ifBlank { "1" },
                                color = if (isLiked) YtPrimaryRed else MaterialTheme.colorScheme.onSurfaceVariant,
                                fontSize = 11.5.sp
                            )
                        }
                    }
                    Icon(
                        imageVector = Icons.Default.ThumbDown,
                        contentDescription = "Dislike comment",
                        tint = if (isDisliked) YtPrimaryRed else MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier
                            .size(15.dp)
                            .clickable(onClick = onToggleDislike)
                    )
                    Icon(
                        imageVector = Icons.Default.Comment,
                        contentDescription = "Reply",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier
                            .size(15.dp)
                            .clickable(onClick = onReplyComposeBlocked)
                    )
                    if (comment.isHearted) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier
                                .clip(CircleShape)
                                .background(YtPrimaryRed.copy(alpha = 0.14f))
                                .padding(horizontal = 6.dp, vertical = 2.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.Favorite,
                                contentDescription = "Hearted by creator",
                                tint = YtPrimaryRed,
                                modifier = Modifier.size(12.dp)
                            )
                        }
                    }
                }

                // Replies toggle
                if (!isReply && (comment.replyToken != null || comment.replyCountText.isNotBlank())) {
                    val replyLabel = when {
                        replyState?.expanded == true -> "Hide replies"
                        comment.replyCountText.isNotBlank() -> "${comment.replyCountText} replies"
                        else -> "View replies"
                    }
                    Text(
                        text = replyLabel,
                        color = if (MaterialTheme.colorScheme.background.luminance() < 0.5f) Color(0xFF3EA6FF) else Color(0xFF065FD4),
                        fontSize = 12.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier
                            .padding(top = 8.dp)
                            .clickable(enabled = comment.replyToken != null, onClick = onToggleReplies)
                    )
                }
            }
        }

        // Expanded inline replies
        if (!isReply && replyState?.expanded == true) {
            replyState.replies.forEach { r ->
                CommentThreadItem(
                    comment = r,
                    isLiked = false,
                    isDisliked = false,
                    replyState = null,
                    onToggleLike = {},
                    onToggleDislike = {},
                    onToggleReplies = {},
                    onLoadMoreReplies = {},
                    onSeekMs = onSeekMs,
                    onOpenChannel = onOpenChannel,
                    onReplyComposeBlocked = onReplyComposeBlocked,
                    isReply = true
                )
            }
            if (replyState.isLoading) {
                Box(
                    modifier = Modifier.padding(start = 52.dp, top = 6.dp, bottom = 6.dp)
                ) {
                    CircularProgressIndicator(
                        color = YtPrimaryRed,
                        strokeWidth = 2.dp,
                        modifier = Modifier.size(18.dp)
                    )
                }
            } else if (replyState.nextToken != null) {
                Text(
                    text = "Show more replies",
                    color = if (MaterialTheme.colorScheme.background.luminance() < 0.5f) Color(0xFF3EA6FF) else Color(0xFF065FD4),
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier
                        .padding(start = 52.dp, top = 4.dp, bottom = 6.dp)
                        .clickable(onClick = onLoadMoreReplies)
                )
            }
        }
    }
}

@Suppress("DEPRECATION")
@Composable
private fun CommentRichText(
    text: String,
    maxLines: Int,
    onHasOverflow: (Boolean) -> Unit,
    onSeekMs: (Long) -> Unit,
    onMentionClick: (String) -> Unit
) {
    val tokenRegex = remember {
        Regex("(@[A-Za-z0-9_.-]+|\\b(?:\\d{1,2}:)?\\d{1,2}:\\d{2}\\b)")
    }
    val linkColor = if (MaterialTheme.colorScheme.background.luminance() < 0.5f) Color(0xFF3EA6FF) else Color(0xFF065FD4)
    val baseColor = MaterialTheme.colorScheme.onSurface
    val annotated = remember(text) {
        buildAnnotatedString {
            var last = 0
            for (m in tokenRegex.findAll(text)) {
                if (m.range.first > last) append(text.substring(last, m.range.first))
                val tok = m.value
                if (tok.startsWith("@")) {
                    pushStringAnnotation("MENTION", tok)
                    withStyle(SpanStyle(color = linkColor, fontWeight = FontWeight.Medium)) { append(tok) }
                    pop()
                } else {
                    val parts = tok.split(":").mapNotNull { it.toIntOrNull() }
                    val sec = when (parts.size) {
                        2 -> parts[0] * 60L + parts[1]
                        3 -> parts[0] * 3600L + parts[1] * 60L + parts[2]
                        else -> -1L
                    }
                    if (sec >= 0L) {
                        pushStringAnnotation("SEEK_MS", (sec * 1000L).toString())
                        withStyle(SpanStyle(color = linkColor, fontWeight = FontWeight.SemiBold)) { append(tok) }
                        pop()
                    } else {
                        append(tok)
                    }
                }
                last = m.range.last + 1
            }
            if (last < text.length) append(text.substring(last))
        }
    }

    ClickableText(
        text = annotated,
        style = TextStyle(color = baseColor, fontSize = 13.5.sp, lineHeight = 19.sp),
        maxLines = maxLines,
        overflow = TextOverflow.Ellipsis,
        onTextLayout = { layoutResult ->
            onHasOverflow(layoutResult.hasVisualOverflow)
        },
        onClick = { offset ->
            annotated.getStringAnnotations("SEEK_MS", offset, offset).firstOrNull()?.item?.toLongOrNull()?.let {
                onSeekMs(it)
                return@ClickableText
            }
            annotated.getStringAnnotations("MENTION", offset, offset).firstOrNull()?.item?.let {
                onMentionClick(it)
            }
        }
    )
}
