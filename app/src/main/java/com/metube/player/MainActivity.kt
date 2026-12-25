package com.metube.player

import android.Manifest
import android.app.PendingIntent
import android.app.PictureInPictureParams
import android.app.PictureInPictureUiState
import android.app.RemoteAction
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.view.WindowManager
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.slideOutVertically
import androidx.compose.material.icons.filled.CloudOff
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Bundle
import android.util.Rational
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.core.view.WindowCompat
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.ui.platform.LocalView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.SystemUpdate
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.zIndex
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Subscriptions
import androidx.compose.material.icons.filled.VideoLibrary
import androidx.compose.material.icons.filled.Whatshot
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.metube.player.data.local.ExtractorPrefs
import com.metube.player.data.model.ChannelItem
import com.metube.player.data.model.VideoItem
import com.metube.player.data.network.AppUpdater
import com.metube.player.data.network.YouTubeVideoExtractor
import com.metube.player.player.VideoPlayerManager
import com.metube.player.ui.components.MeTubeBottomBar
import com.metube.player.ui.components.VideoPlayerOverlay
import com.metube.player.ui.navigation.MeTubeRoutes
import com.metube.player.ui.navigation.MeTubeTab
import com.metube.player.ui.screens.ChannelScreen
import com.metube.player.ui.screens.HistoryScreen
import com.metube.player.ui.screens.PlaylistScreen
import com.metube.player.studio.StudioNavigationSeed
import com.metube.player.ui.screens.SettingsScreen
import com.metube.player.ui.screens.StudioScreen
import com.metube.player.ui.screens.ShortsScreen
import com.metube.player.ui.viewmodel.ShortsNavigationSeed
import com.metube.player.ui.screens.SubscriptionsScreen
import com.metube.player.ui.screens.HomeScreen
import com.metube.player.ui.screens.LibraryScreen
import com.metube.player.ui.screens.SearchScreen
import com.metube.player.ui.theme.*
import kotlinx.coroutines.launch


class MainActivity : ComponentActivity() {

    private var isInPip by mutableStateOf(false)

    private val notifLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { _ -> }

    private val pipToggleReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == ACTION_PIP_TOGGLE_PLAY) {
                VideoPlayerManager.togglePlayPause()
            }
        }
    }

    companion object {
        private const val ACTION_PIP_TOGGLE_PLAY = "com.metube.player.ACTION_PIP_TOGGLE_PLAY"
    }

    private fun buildPipParams(): PictureInPictureParams {
        val (aw, ah) = VideoPlayerManager.videoAspect.value
        val ratio = if (aw > 0 && ah > 0) aw.toFloat() / ah.toFloat() else 0f
        // Android only accepts aspect ratios between ~0.42 and 2.39
        val pipRatio = if (ratio in 0.43f..2.38f) Rational(aw, ah) else Rational(16, 9)
        val builder = PictureInPictureParams.Builder()
            .setAspectRatio(pipRatio)
        val isExpandedNow = VideoPlayerManager.isPlayerExpanded.value
        if (isExpandedNow) {
            VideoPlayerManager.pipVideoBoundsRect?.let { rect ->
                if (!rect.isEmpty) builder.setSourceRectHint(rect)
            }
        }
        val isPlayingNow = VideoPlayerManager.isPlaying.value
        val toggleIntent = PendingIntent.getBroadcast(
            this,
            101,
            Intent(ACTION_PIP_TOGGLE_PLAY).setPackage(packageName),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val iconRes = if (isPlayingNow) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play
        val label = if (isPlayingNow) "Pause" else "Play"
        builder.setActions(listOf(RemoteAction(Icon.createWithResource(this, iconRes), label, label, toggleIntent)))
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val shouldAuto = isExpandedNow && isPlayingNow
            builder.setAutoEnterEnabled(shouldAuto)
            // For video playback, seamless resize enables smooth pinch-to-resize scaling;
            // false is only intended for non-video/text crossfade transitions.
            builder.setSeamlessResizeEnabled(true)
        }
        return builder.build()
    }

    private fun syncPipParams() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            try { setPictureInPictureParams(buildPipParams()) } catch (_: Exception) {}
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        title = getString(R.string.app_name)

        VideoPlayerManager.getOrCreatePlayer(this)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                try { notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS) } catch (_: Throwable) {}
            }
        }

        val filter = IntentFilter(ACTION_PIP_TOGGLE_PLAY)
        ContextCompat.registerReceiver(this, pipToggleReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        lifecycleScope.launch {
            VideoPlayerManager.isPlaying.collect { syncPipParams() }
        }
        lifecycleScope.launch {
            VideoPlayerManager.isPlayerExpanded.collect { syncPipParams() }
        }
        lifecycleScope.launch {
            VideoPlayerManager.videoAspect.collect { syncPipParams() }
        }
        lifecycleScope.launch {
            ExtractorPrefs.screenPrivacyFlow.collect { secure ->
                if (secure) {
                    window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
                } else {
                    window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
                }
            }
        }

        handleDeepLink(intent)
        if (VideoPlayerManager.currentVideo.value == null) {
            VideoPlayerManager.restoreLastSessionIfIdle(applicationContext)
        }

        setContent {
            val themeModeKey by ExtractorPrefs.themeModeFlow.collectAsState()
            val themeMode = remember(themeModeKey) { ThemeMode.fromKey(themeModeKey) }
            val useDark = when (themeMode) {
                ThemeMode.SYSTEM -> isSystemInDarkTheme()
                ThemeMode.LIGHT -> false
                ThemeMode.DARK -> true
            }
            val view = LocalView.current
            if (!view.isInEditMode) {
                SideEffect {
                    val controller = WindowCompat.getInsetsController(window, view)
                    controller.isAppearanceLightStatusBars = !useDark
                    controller.isAppearanceLightNavigationBars = !useDark
                }
            }
            MeTubeTheme(themeMode = themeMode, dynamicColor = ExtractorPrefs.dynamicColorFlow.collectAsState().value) {
                MeTubeApp(isInPipMode = isInPip)
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleDeepLink(intent)
    }

    private fun parseStartTimeMs(url: String): Long {
        val raw = Regex("[?&](?:t|time_continue)=([^&]+)").find(url)?.groupValues?.getOrNull(1) ?: return 0L
        raw.toLongOrNull()?.let { return it.coerceIn(0L, 86_400L) * 1000L }
        var totalSec = 0L
        Regex("(\\d+)([hms])").findAll(raw.lowercase()).forEach { m ->
            val v = (m.groupValues[1].toLongOrNull() ?: 0L).coerceIn(0L, 86_400L)
            val add = when (m.groupValues[2]) {
                "h" -> v.coerceAtMost(24L) * 3600L
                "m" -> v.coerceAtMost(1440L) * 60L
                "s" -> v
                else -> 0L
            }
            totalSec = (totalSec + add).coerceAtMost(86_400L)
        }
        return totalSec * 1000L
    }

    private fun handleDeepLink(intent: Intent?) {
        if (intent?.action != Intent.ACTION_VIEW) return
        val url = intent.dataString ?: return
        if (url.length > 512) return
        val parsed = runCatching { Uri.parse(url) }.getOrNull() ?: return
        val scheme = parsed.scheme?.lowercase() ?: return
        val host = parsed.host?.lowercase() ?: return
        val allowedHosts = setOf("www.youtube.com", "m.youtube.com", "youtube.com", "youtu.be")
        if (scheme != "https" || host !in allowedHosts) return
        val vid = YouTubeVideoExtractor.extractVideoIdFromUrl(url) ?: return
        if (!vid.matches(Regex("^[A-Za-z0-9_-]{11}$"))) return
        val startMs = parseStartTimeMs(url)
        intent.data = null
        VideoPlayerManager.playVideo(
            this,
            VideoItem(
                id = vid,
                title = "YouTube Video ($vid)",
                channelName = "Shared Link",
                thumbnailUrl = "https://i.ytimg.com/vi/$vid/hqdefault.jpg"
            ),
            startPosMs = startMs
        )
    }

    override fun onStart() {
        super.onStart()
        VideoPlayerManager.onAppForegrounded()
    }

    override fun onResume() {
        super.onResume()
        if (!isInPip) VideoPlayerManager.setPipTransitioning(false)
    }

    override fun onStop() {
        super.onStop()
        // Screen locked (including while in PiP) or app backgrounded: keep audio alive if background play is enabled.
        VideoPlayerManager.onAppBackgrounded()
        com.metube.player.studio.StudioVaultManager.lock()
    }

    override fun onDestroy() {
        try { unregisterReceiver(pipToggleReceiver) } catch (_: Exception) {}
        super.onDestroy()
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (Build.VERSION.SDK_INT in Build.VERSION_CODES.O until Build.VERSION_CODES.S &&
            VideoPlayerManager.currentVideo.value != null &&
            VideoPlayerManager.isPlayerExpanded.value &&
            VideoPlayerManager.isPlaying.value
        ) {
            try { enterPictureInPictureMode(buildPipParams()) } catch (_: Exception) {}
        }
    }

    override fun onPictureInPictureUiStateChanged(pipState: PictureInPictureUiState) {
        super.onPictureInPictureUiStateChanged(pipState)
        // isTransitioningToPip() was added in API 35; invoke safely so compileSdk 34 stays clean.
        if (Build.VERSION.SDK_INT >= 35) {
            val transitioning = runCatching {
                pipState.javaClass.getMethod("isTransitioningToPip").invoke(pipState) as? Boolean
            }.getOrNull() ?: false
            VideoPlayerManager.setPipTransitioning(transitioning)
        }
    }

    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        isInPip = isInPictureInPictureMode
        VideoPlayerManager.setPipTransitioning(false)
    }
}

@Composable
fun MeTubeApp(isInPipMode: Boolean) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val isOnline by rememberNetworkOnlineState(context)
    val navController = rememberNavController()
    val backStackEntry by navController.currentBackStackEntryAsState()
    val currentRoute = backStackEntry?.destination?.route ?: MeTubeRoutes.HOME
    var homeReselectTick by remember { mutableStateOf(0) }
    var subsReselectTick by remember { mutableStateOf(0) }
    var shortsReselectTick by remember { mutableStateOf(0) }
    var studioReselectTick by remember { mutableStateOf(0) }
    var youReselectTick by remember { mutableStateOf(0) }
    val currentVideo by VideoPlayerManager.currentVideo.collectAsState()
    val isExpanded by VideoPlayerManager.isPlayerExpanded.collectAsState()
    val openChannel: (String) -> Unit = { channelIdOrHandle ->
        VideoPlayerManager.setFullscreen(false)
        VideoPlayerManager.setPlayerExpanded(false)
        navController.navigate(MeTubeRoutes.channel(channelIdOrHandle.ifBlank { "YouTube" })) { launchSingleTop = true }
    }
    val openShorts: (List<VideoItem>, Int) -> Unit = { list, idx ->
        VideoPlayerManager.setFullscreen(false)
        VideoPlayerManager.setPlayerExpanded(false)
        ShortsNavigationSeed.set(list, idx)
        navController.navigate(MeTubeRoutes.SHORTS) {
            popUpTo(navController.graph.findStartDestination().id) { saveState = true }
            launchSingleTop = true
            restoreState = true
        }
    }
    val openStudioWithVideo: (VideoItem) -> Unit = { video ->
        if (VideoPlayerManager.isPlaying.value) VideoPlayerManager.togglePlayPause()
        VideoPlayerManager.setFullscreen(false)
        VideoPlayerManager.setPlayerExpanded(false)
        StudioNavigationSeed.setPendingVideo(video)
        navController.navigate(MeTubeRoutes.STUDIO) {
            popUpTo(navController.graph.findStartDestination().id) { saveState = true }
            launchSingleTop = true
            restoreState = true
        }
    }

    BackHandler(enabled = !isInPipMode && !isExpanded && currentRoute != MeTubeRoutes.HOME) {
        navController.popBackStack()
    }

    val updateScope = rememberCoroutineScope()
    var pendingUpdate by remember { mutableStateOf<AppUpdater.UpdateInfo?>(null) }
    var isDownloadingUpdate by remember { mutableStateOf(false) }
    var updateDownloadPct by remember { mutableIntStateOf(0) }
    var updateError by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(Unit) {
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            AppUpdater.cleanupOldUpdates(context)
        }
        val result = AppUpdater.checkForUpdate(context)
        if (result is AppUpdater.CheckResult.Available) {
            pendingUpdate = result.info
        }
    }

    var lastBackPressMs by remember { mutableStateOf(0L) }
    BackHandler(enabled = !isInPipMode && !isExpanded && currentRoute == MeTubeRoutes.HOME) {
        val now = System.currentTimeMillis()
        if (now - lastBackPressMs < 2000L) {
            (context as? android.app.Activity)?.finish()
        } else {
            lastBackPressMs = now
            android.widget.Toast.makeText(context, "Press back again to exit", android.widget.Toast.LENGTH_SHORT).show()
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            AnimatedVisibility(visible = !isOnline) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(MaterialTheme.colorScheme.surfaceVariant)
                        .statusBarsPadding()
                        .padding(horizontal = 14.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = Icons.Default.CloudOff,
                        contentDescription = "Offline",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = "No connection",
                        color = MaterialTheme.colorScheme.onBackground,
                        fontSize = 12.5.sp,
                        modifier = Modifier.weight(1f)
                    )
                    TextButton(
                        onClick = { navController.navigate(MeTubeRoutes.DOWNLOADS) { launchSingleTop = true } },
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp)
                    ) {
                        Text("Downloads", color = YtPrimaryRed, fontSize = 12.5.sp)
                    }
                }
            }
            Box(
                modifier = Modifier
                    .weight(1f)
                    .let { if (!isOnline) it.consumeWindowInsets(WindowInsets.statusBars) else it }
            ) {
                val tabRoutes = remember {
                    setOf(MeTubeRoutes.HOME, MeTubeRoutes.SHORTS, MeTubeRoutes.STUDIO, MeTubeRoutes.SUBSCRIPTIONS, MeTubeRoutes.YOU)
                }
                val reduceMotion = remember(context) {
                    runCatching {
                        android.provider.Settings.Global.getFloat(
                            context.contentResolver,
                            android.provider.Settings.Global.ANIMATOR_DURATION_SCALE,
                            1f
                        ) == 0f
                    }.getOrDefault(false)
                }
                NavHost(
                    navController = navController,
                    startDestination = MeTubeRoutes.HOME,
                    enterTransition = {
                        val target = targetState.destination.route
                        if (reduceMotion || target in tabRoutes) fadeIn(tween(150, easing = FastOutSlowInEasing))
                        else slideInHorizontally(tween(260, easing = FastOutSlowInEasing)) { it / 4 } + fadeIn(tween(220, easing = FastOutSlowInEasing))
                    },
                    exitTransition = {
                        val target = targetState.destination.route
                        if (reduceMotion || target in tabRoutes) fadeOut(tween(130, easing = FastOutSlowInEasing))
                        else slideOutHorizontally(tween(260, easing = FastOutSlowInEasing)) { -it / 8 } + fadeOut(tween(180, easing = FastOutSlowInEasing))
                    },
                    popEnterTransition = {
                        val initial = initialState.destination.route
                        if (reduceMotion || initial in tabRoutes) fadeIn(tween(150, easing = FastOutSlowInEasing))
                        else slideInHorizontally(tween(260, easing = FastOutSlowInEasing)) { -it / 8 } + fadeIn(tween(220, easing = FastOutSlowInEasing))
                    },
                    popExitTransition = {
                        val initial = initialState.destination.route
                        if (reduceMotion || initial in tabRoutes) fadeOut(tween(130, easing = FastOutSlowInEasing))
                        else slideOutHorizontally(tween(260, easing = FastOutSlowInEasing)) { it / 4 } + fadeOut(tween(180, easing = FastOutSlowInEasing))
                    }
                ) {
                    composable(MeTubeRoutes.HOME) {
                        HomeScreen(
                            forcedCategory = null,
                            reselectTick = homeReselectTick,
                            onOpenSearch = { navController.navigate(MeTubeRoutes.SEARCH) { launchSingleTop = true } },
                            onOpenSettings = { navController.navigate(MeTubeRoutes.SETTINGS) { launchSingleTop = true } },
                            onOpenChannel = openChannel,
                            onOpenShorts = openShorts,
                            onOpenDownloads = { navController.navigate(MeTubeRoutes.DOWNLOADS) { launchSingleTop = true } }
                        )
                    }
                    composable(MeTubeRoutes.SUBSCRIPTIONS) {
                        SubscriptionsScreen(
                            reselectTick = subsReselectTick,
                            onOpenSearch = { navController.navigate(MeTubeRoutes.SEARCH) { launchSingleTop = true } },
                            onOpenSettings = { navController.navigate(MeTubeRoutes.SETTINGS) { launchSingleTop = true } },
                            onOpenChannel = openChannel
                        )
                    }
                    composable(MeTubeRoutes.YOU) {
                        LibraryScreen(
                            reselectTick = youReselectTick,
                            onOpenSearch = { navController.navigate(MeTubeRoutes.SEARCH) { launchSingleTop = true } },
                            onOpenSettings = { navController.navigate(MeTubeRoutes.SETTINGS) { launchSingleTop = true } },
                            onOpenHistory = { navController.navigate(MeTubeRoutes.HISTORY) { launchSingleTop = true } },
                            onOpenPlaylist = { pid -> navController.navigate(MeTubeRoutes.playlist(pid)) { launchSingleTop = true } },
                            onOpenDownloads = { navController.navigate(MeTubeRoutes.DOWNLOADS) { launchSingleTop = true } },
                            onOpenWatchLater = { navController.navigate(MeTubeRoutes.WATCH_LATER) { launchSingleTop = true } },
                            onOpenChannel = openChannel
                        )
                    }
                    composable(MeTubeRoutes.SEARCH) {
                        SearchScreen(onBack = { navController.popBackStack() }, onOpenChannel = openChannel, onOpenShorts = openShorts)
                    }
                    composable(MeTubeRoutes.SHORTS) {
                        ShortsScreen(reselectTick = shortsReselectTick, onOpenChannel = openChannel)
                    }
                    composable(MeTubeRoutes.STUDIO) {
                        StudioScreen()
                    }
                    composable(
                        route = MeTubeRoutes.CHANNEL,
                        arguments = listOf(navArgument("channelId") { type = NavType.StringType })
                    ) { entry ->
                        val cid = android.net.Uri.decode(entry.arguments?.getString("channelId").orEmpty())
                        ChannelScreen(
                            channelId = cid,
                            onBack = { navController.popBackStack() },
                            onOpenSearch = { navController.navigate(MeTubeRoutes.SEARCH) { launchSingleTop = true } },
                            onOpenShorts = openShorts
                        )
                    }
                    composable(
                        route = MeTubeRoutes.PLAYLIST,
                        arguments = listOf(navArgument("playlistId") { type = NavType.StringType })
                    ) { entry ->
                        val pid = android.net.Uri.decode(entry.arguments?.getString("playlistId").orEmpty())
                        PlaylistScreen(
                            playlistId = pid,
                            onBack = { navController.popBackStack() },
                            onOpenChannel = openChannel
                        )
                    }
                    composable(MeTubeRoutes.SETTINGS) {
                        SettingsScreen(onBack = { navController.popBackStack() })
                    }
                    composable(MeTubeRoutes.HISTORY) {
                        HistoryScreen(
                            onBack = { navController.popBackStack() },
                            onOpenChannel = openChannel
                        )
                    }
                    composable(MeTubeRoutes.DOWNLOADS) {
                        PlaylistScreen(
                            playlistId = "downloads",
                            onBack = { navController.popBackStack() },
                            onOpenChannel = openChannel
                        )
                    }
                    composable(MeTubeRoutes.WATCH_LATER) {
                        PlaylistScreen(
                            playlistId = "watch_later",
                            onBack = { navController.popBackStack() },
                            onOpenChannel = openChannel
                        )
                    }
                }
            }

            MeTubeBottomBar(
                currentRoute = currentRoute,
                isOnShorts = currentRoute == MeTubeRoutes.SHORTS,
                onTabClick = { tab ->
                    if (currentRoute == tab.route) {
                        when (tab) {
                            MeTubeTab.HOME -> homeReselectTick++
                            MeTubeTab.SUBSCRIPTIONS -> subsReselectTick++
                            MeTubeTab.SHORTS -> shortsReselectTick++
                            MeTubeTab.STUDIO -> studioReselectTick++
                            MeTubeTab.YOU -> youReselectTick++
                        }
                    } else {
                        navController.navigate(tab.route) {
                            popUpTo(navController.graph.findStartDestination().id) {
                                saveState = true
                            }
                            launchSingleTop = true
                            restoreState = true
                        }
                    }
                }
            )
        }

        var showMiniSurface by remember { mutableStateOf(!isExpanded) }
        var miniInstantEnter by remember { mutableStateOf(false) }
        LaunchedEffect(isExpanded) {
            if (isExpanded) {
                showMiniSurface = false
                miniInstantEnter = false
            } else {
                val instant = VideoPlayerManager.skipPlayerExitAnim
                miniInstantEnter = instant
                if (!instant) kotlinx.coroutines.delay(120L)
                showMiniSurface = true
                VideoPlayerManager.skipPlayerExitAnim = false
            }
        }
        if (!isInPipMode) AnimatedVisibility(
            visible = currentVideo != null && !isExpanded && showMiniSurface,
            enter = if (miniInstantEnter) {
                fadeIn(tween(90, easing = FastOutSlowInEasing))
            } else {
                fadeIn(tween(140, easing = FastOutSlowInEasing)) +
                    scaleIn(
                        initialScale = 0.92f,
                        animationSpec = spring(dampingRatio = 0.85f, stiffness = 420f)
                    )
            },
            exit = fadeOut(tween(100)),
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .navigationBarsPadding()
                .padding(end = 12.dp, bottom = 64.dp)
        ) {
            VideoPlayerOverlay(isInPipMode = false, forceMini = true, onNavigateToChannel = openChannel)
        }

        if (!isInPipMode) AnimatedVisibility(
            visible = currentVideo != null && isExpanded,
            enter = scaleIn(
                initialScale = 0.42f,
                transformOrigin = androidx.compose.ui.graphics.TransformOrigin(0.86f, 0.90f),
                animationSpec = spring(dampingRatio = 0.86f, stiffness = 360f)
            ) + fadeIn(animationSpec = tween(150, easing = FastOutSlowInEasing)),
            exit = if (VideoPlayerManager.skipPlayerExitAnim) {
                ExitTransition.None
            } else {
                scaleOut(
                    targetScale = 0.42f,
                    transformOrigin = androidx.compose.ui.graphics.TransformOrigin(0.86f, 0.90f),
                    animationSpec = tween(220, easing = FastOutSlowInEasing)
                ) + fadeOut(animationSpec = tween(180, easing = FastOutSlowInEasing))
            }
        ) {
            VideoPlayerOverlay(isInPipMode = false, forceMini = false, onNavigateToChannel = openChannel, onOpenStudioWithVideo = openStudioWithVideo)
        }

        // System PiP window: drawn on top of the (still composed) app so entering/leaving PiP
        // does not tear down and rebuild the whole navigation tree.
        if (isInPipMode) {
            Box(modifier = Modifier.fillMaxSize().background(androidx.compose.ui.graphics.Color.Black)) {
                VideoPlayerOverlay(isInPipMode = true)
            }
        }
        if (!isInPipMode) {
            pendingUpdate?.let { info ->
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = MaterialTheme.colorScheme.surface,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    shadowElevation = 8.dp,
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .statusBarsPadding()
                        .padding(horizontal = 12.dp, vertical = 8.dp)
                        .fillMaxWidth()
                        .zIndex(10f)
                ) {
                    Column(modifier = Modifier.fillMaxWidth()) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(start = 12.dp, end = 6.dp, top = 8.dp, bottom = 8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                imageVector = Icons.Default.SystemUpdate,
                                contentDescription = null,
                                tint = YtPrimaryRed,
                                modifier = Modifier.size(20.dp)
                            )
                            Spacer(modifier = Modifier.width(10.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = if (isDownloadingUpdate) {
                                        if (updateDownloadPct < 100) "Downloading ${info.tagName}… $updateDownloadPct%"
                                        else "Verified! Opening installer…"
                                    } else {
                                        "Update ${info.tagName} available"
                                    },
                                    color = MaterialTheme.colorScheme.onSurface,
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1
                                )
                                Text(
                                    text = updateError ?: if (isDownloadingUpdate) {
                                        "Checking release key signature"
                                    } else {
                                        "Tap to install · notes in Settings"
                                    },
                                    color = if (updateError != null) YtPrimaryRed else MaterialTheme.colorScheme.onSurfaceVariant,
                                    fontSize = 11.sp,
                                    maxLines = 1
                                )
                            }
                            Spacer(modifier = Modifier.width(6.dp))
                            if (!isDownloadingUpdate) {
                                Button(
                                    onClick = {
                                        isDownloadingUpdate = true
                                        updateError = null
                                        updateDownloadPct = 0
                                        updateScope.launch {
                                            val res = AppUpdater.downloadAndVerify(context, info) { pct ->
                                                updateDownloadPct = pct
                                            }
                                            isDownloadingUpdate = false
                                            res.onSuccess { apkFile ->
                                                when (val install = AppUpdater.launchInstall(context, apkFile)) {
                                                    is AppUpdater.InstallResult.Launched -> pendingUpdate = null
                                                    is AppUpdater.InstallResult.PermissionSettingsOpened -> {
                                                        android.widget.Toast.makeText(
                                                            context,
                                                            "Allow installs from this app, then tap Update again.",
                                                            android.widget.Toast.LENGTH_LONG
                                                        ).show()
                                                    }
                                                    is AppUpdater.InstallResult.Error -> updateError = install.message
                                                }
                                            }.onFailure { err ->
                                                updateError = err.message ?: "Update failed"
                                            }
                                        }
                                    },
                                    shape = RoundedCornerShape(16.dp),
                                    colors = ButtonDefaults.buttonColors(containerColor = YtPrimaryRed),
                                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 0.dp),
                                    modifier = Modifier.height(30.dp)
                                ) {
                                    Text(
                                        text = "Update",
                                        color = androidx.compose.ui.graphics.Color.White,
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.Bold
                                    )
                                }
                                IconButton(
                                    onClick = {
                                        pendingUpdate = null
                                        updateError = null
                                    },
                                    modifier = Modifier.size(30.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.Close,
                                        contentDescription = "Dismiss update",
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.size(16.dp)
                                    )
                                }
                            }
                        }
                        if (isDownloadingUpdate) {
                            LinearProgressIndicator(
                                progress = { (updateDownloadPct / 100f).coerceIn(0f, 1f) },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(2.dp),
                                color = YtPrimaryRed,
                                trackColor = MaterialTheme.colorScheme.surfaceVariant
                            )
                        }
                    }
                }
            }
        }
    }
}


@Composable
private fun rememberNetworkOnlineState(context: Context): State<Boolean> {
    val state = remember { mutableStateOf(true) }
    DisposableEffect(context) {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        if (cm == null) {
            onDispose {}
        } else {
            val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
            val check = {
                val net = cm.activeNetwork
                val caps = if (net != null) cm.getNetworkCapabilities(net) else null
                caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true &&
                    caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            }
            state.value = check()
            val cb = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    mainHandler.post { state.value = check() }
                }
                override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
                    val online = networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                        networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                    mainHandler.post { state.value = online }
                }
                override fun onLost(network: Network) {
                    mainHandler.post { state.value = false }
                }
            }
            val registered = runCatching { cm.registerDefaultNetworkCallback(cb) }.isSuccess
            onDispose {
                if (registered) runCatching { cm.unregisterNetworkCallback(cb) }
                mainHandler.removeCallbacksAndMessages(null)
            }
        }
    }
    return state
}
