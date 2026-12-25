package com.metube.player.player

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.CommandButton
import androidx.media3.session.DefaultMediaNotificationProvider
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionResult
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.metube.player.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch

@UnstableApi
class VideoPlaybackService : MediaSessionService() {
    private var mediaSession: MediaSession? = null
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private companion object {
        const val CHANNEL_ID = "metube_playback_channel"
        const val NOTIFICATION_ID = 1001
        const val CMD_SEEK_BACK = "com.metube.player.CMD_SEEK_BACK"
        const val CMD_SEEK_FWD = "com.metube.player.CMD_SEEK_FWD"
        const val CMD_CYCLE_SPEED = "com.metube.player.CMD_CYCLE_SPEED"
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Video Playback",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Active video playback and lockscreen controls"
                setShowBadge(false)
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            }
            nm.createNotificationChannel(channel)
            // Remove stale Media3 default channel created by earlier builds
            nm.deleteNotificationChannel("default_channel_id")
        }
    }

    private fun buildCustomButtons(): List<CommandButton> = listOf(
        CommandButton.Builder()
            .setDisplayName("-10s")
            .setIconResId(android.R.drawable.ic_media_rew)
            .setSessionCommand(SessionCommand(CMD_SEEK_BACK, Bundle.EMPTY))
            .build(),
        CommandButton.Builder()
            .setDisplayName("+10s")
            .setIconResId(android.R.drawable.ic_media_ff)
            .setSessionCommand(SessionCommand(CMD_SEEK_FWD, Bundle.EMPTY))
            .build(),
        CommandButton.Builder()
            .setDisplayName("${VideoPlayerManager.playbackSpeed.value}x")
            .setIconResId(android.R.drawable.ic_menu_recent_history)
            .setSessionCommand(SessionCommand(CMD_CYCLE_SPEED, Bundle.EMPTY))
            .build()
    )

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        // Register custom notification provider BEFORE creating/adding the session so Media3
        // binds metube_playback_channel (id 1001) instead of caching default_channel_id.
        setMediaNotificationProvider(
            DefaultMediaNotificationProvider.Builder(this)
                .setChannelId(CHANNEL_ID)
                .setNotificationId(NOTIFICATION_ID)
                .build()
        )

        val rawPlayer = VideoPlayerManager.getOrCreatePlayer(this)

        // Wrap ExoPlayer so lock-screen, notification, and Bluetooth/headphone buttons
        // route Next/Previous/Seek/Play cleanly through VideoPlayerManager.
        val sessionPlayer = object : ForwardingPlayer(rawPlayer) {
            override fun getAvailableCommands(): Player.Commands {
                val builder = super.getAvailableCommands().buildUpon()
                    .add(Player.COMMAND_SEEK_TO_PREVIOUS)
                    .add(Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM)
                    .add(Player.COMMAND_SEEK_BACK)
                    .add(Player.COMMAND_SEEK_FORWARD)
                if (VideoPlayerManager.upNext.value.isNotEmpty()) {
                    builder.add(Player.COMMAND_SEEK_TO_NEXT)
                        .add(Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM)
                } else {
                    builder.remove(Player.COMMAND_SEEK_TO_NEXT)
                        .remove(Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM)
                }
                return builder.build()
            }

            override fun isCommandAvailable(command: Int): Boolean {
                return when (command) {
                    Player.COMMAND_SEEK_TO_PREVIOUS,
                    Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM,
                    Player.COMMAND_SEEK_BACK,
                    Player.COMMAND_SEEK_FORWARD -> true
                    Player.COMMAND_SEEK_TO_NEXT,
                    Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM -> VideoPlayerManager.upNext.value.isNotEmpty()
                    else -> super.isCommandAvailable(command)
                }
            }

            override fun play() {
                if (rawPlayer.mediaItemCount == 0 && VideoPlayerManager.currentVideo.value != null) {
                    VideoPlayerManager.togglePlayPause()
                } else {
                    super.play()
                }
            }

            override fun seekToPrevious() {
                VideoPlayerManager.playPrevious()
            }

            override fun seekToPreviousMediaItem() {
                VideoPlayerManager.playPrevious()
            }

            override fun seekToNext() {
                VideoPlayerManager.playNextUpNext()
            }

            override fun seekToNextMediaItem() {
                VideoPlayerManager.playNextUpNext()
            }

            override fun seekBack() {
                VideoPlayerManager.seekBy(-10_000L)
            }

            override fun seekForward() {
                VideoPlayerManager.seekBy(10_000L)
            }
        }

        val openAppIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val sessionActivity = PendingIntent.getActivity(
            this,
            0,
            openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        mediaSession = MediaSession.Builder(this, sessionPlayer)
            .setCallback(
                object : MediaSession.Callback {
                    override fun onConnect(
                        session: MediaSession,
                        controller: MediaSession.ControllerInfo
                    ): MediaSession.ConnectionResult {
                        if (!PackageValidator(this@VideoPlaybackService).isTrusted(controller)) {
                            return MediaSession.ConnectionResult.reject()
                        }
                        val base = super.onConnect(session, controller)
                        val sessionCommands = base.availableSessionCommands.buildUpon()
                            .add(SessionCommand(CMD_SEEK_BACK, Bundle.EMPTY))
                            .add(SessionCommand(CMD_SEEK_FWD, Bundle.EMPTY))
                            .add(SessionCommand(CMD_CYCLE_SPEED, Bundle.EMPTY))
                            .build()
                        return MediaSession.ConnectionResult.AcceptedResultBuilder(session)
                            .setAvailableSessionCommands(sessionCommands)
                            .setAvailablePlayerCommands(base.availablePlayerCommands)
                            .build()
                    }

                    override fun onCustomCommand(
                        session: MediaSession,
                        controller: MediaSession.ControllerInfo,
                        customCommand: SessionCommand,
                        args: Bundle
                    ): ListenableFuture<SessionResult> {
                        when (customCommand.customAction) {
                            CMD_SEEK_BACK -> VideoPlayerManager.seekBy(-10_000L)
                            CMD_SEEK_FWD -> VideoPlayerManager.seekBy(10_000L)
                            CMD_CYCLE_SPEED -> {
                                VideoPlayerManager.cyclePlaybackSpeed()
                                session.setCustomLayout(buildCustomButtons())
                            }
                            else -> return super.onCustomCommand(session, controller, customCommand, args)
                        }
                        return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
                    }
                }
            )
            .setSessionActivity(sessionActivity)
            .setCustomLayout(buildCustomButtons())
            .build()

        // Keep lockscreen/notification speed button synced when speed changes in app UI
        serviceScope.launch {
            VideoPlayerManager.playbackSpeed.drop(1).collect {
                mediaSession?.setCustomLayout(buildCustomButtons())
            }
        }
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = mediaSession

    override fun onTaskRemoved(rootIntent: Intent?) {
        val isPlayingNow = mediaSession?.player?.isPlaying == true
        if (!VideoPlayerManager.backgroundPlayEnabled.value || !isPlayingNow) {
            VideoPlayerManager.stopPlayback()
            stopSelf()
        }
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        serviceScope.cancel()
        mediaSession?.release()
        mediaSession = null
        super.onDestroy()
    }
}
