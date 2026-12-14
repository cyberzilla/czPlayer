package com.czplayer.service

import android.app.PendingIntent
import android.content.Intent
import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.SimpleBasePlayer
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import com.czplayer.core.engine.MpvPlayerEngine
import com.czplayer.ui.player.PlayerActivity
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import javax.inject.Inject
import kotlin.math.abs

@OptIn(UnstableApi::class)
@AndroidEntryPoint
class PlayerService : MediaSessionService() {

    private data class SessionSnapshot(
        val isEnded: Boolean,
        val isBuffering: Boolean,
        val isLoaded: Boolean,
        val isPlaying: Boolean,
        val durationMs: Long,
        val playbackSpeed: Float
    )

    @Inject lateinit var engine: MpvPlayerEngine

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var mediaSession: MediaSession? = null
    private var sleepTimerJob: Job? = null
    private var backgroundPlayEnabled: Boolean = false
    private var currentTitle: String = "czPlayer"

    private lateinit var bridgePlayer: MpvMediaSessionPlayer

    override fun onCreate() {
        super.onCreate()
        engine.ensureInitialized()
        bridgePlayer = MpvMediaSessionPlayer(engine)

        val sessionActivityIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, PlayerActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        mediaSession = MediaSession.Builder(this, bridgePlayer)
            .setSessionActivity(sessionActivityIntent)
            .build()

        serviceScope.launch {
            var lastSnapshot: SessionSnapshot? = null
            var lastPosMs = 0L
            var lastPosWallMs = System.currentTimeMillis()

            engine.state.collectLatest { state ->
                val snapshot = SessionSnapshot(
                    isEnded = state.isEnded,
                    isBuffering = state.isBuffering,
                    isLoaded = state.isLoaded,
                    isPlaying = state.isPlaying,
                    durationMs = state.durationMs,
                    playbackSpeed = state.playbackSpeed
                )
                val now = System.currentTimeMillis()
                val elapsedWall = (now - lastPosWallMs).coerceAtLeast(0L)
                val expectedPosMs = if (state.isPlaying) {
                    lastPosMs + (elapsedWall * state.playbackSpeed).toLong()
                } else {
                    lastPosMs
                }
                val jumped = abs(state.positionMs - expectedPosMs) > 1_500L

                if (snapshot != lastSnapshot || jumped) {
                    lastSnapshot = snapshot
                    lastPosMs = state.positionMs
                    lastPosWallMs = now
                    bridgePlayer.notifyStateUpdated()
                }
            }
        }
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = mediaSession

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_SET_METADATA -> {
                currentTitle = intent.getStringExtra(EXTRA_TITLE) ?: "czPlayer"
                backgroundPlayEnabled = intent.getBooleanExtra(EXTRA_BACKGROUND_PLAY, backgroundPlayEnabled)
                engine.backgroundPlayEnabled = backgroundPlayEnabled
                engine.setDisplayTitle(currentTitle)
                bridgePlayer.updateMetadata(currentTitle)
            }
            ACTION_SET_SLEEP_TIMER -> {
                val minutes = intent.getIntExtra(EXTRA_SLEEP_MINUTES, 0)
                scheduleSleepTimer(minutes)
            }
        }
        return super.onStartCommand(intent, flags, startId)
    }

    fun scheduleSleepTimer(minutes: Int) {
        sleepTimerJob?.cancel()
        if (minutes <= 0) return
        sleepTimerJob = serviceScope.launch {
            delay(minutes * 60_000L)
            engine.pause()
        }
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        if (!backgroundPlayEnabled || !engine.state.value.isPlaying) {
            engine.pause()
            stopSelf()
        }
    }

    override fun onDestroy() {
        sleepTimerJob?.cancel()
        mediaSession?.release()
        mediaSession = null
        serviceScope.cancel()
        engine.stopAndRelease()
        super.onDestroy()
    }

    private inner class MpvMediaSessionPlayer(
        private val mpvEngine: MpvPlayerEngine
    ) : SimpleBasePlayer(Looper.getMainLooper()) {

        private var mediaTitle: String = "czPlayer"

        fun updateMetadata(title: String) {
            mediaTitle = title
            invalidateState()
        }

        fun notifyStateUpdated() {
            invalidateState()
        }

        override fun getState(): State {
            val s = mpvEngine.state.value
            val playbackState = when {
                s.isEnded -> Player.STATE_ENDED
                s.isBuffering -> Player.STATE_BUFFERING
                s.isLoaded -> Player.STATE_READY
                else -> Player.STATE_IDLE
            }
            val commands = Player.Commands.Builder()
                .addAll(
                    Player.COMMAND_PLAY_PAUSE,
                    Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM,
                    Player.COMMAND_SEEK_BACK,
                    Player.COMMAND_SEEK_FORWARD,
                    Player.COMMAND_SET_SPEED_AND_PITCH,
                    Player.COMMAND_GET_CURRENT_MEDIA_ITEM,
                    Player.COMMAND_GET_METADATA
                )
                .build()

            val item = MediaItemData.Builder("current_video")
                .setMediaItem(
                    MediaItem.Builder()
                        .setMediaId("current_video")
                        .setMediaMetadata(MediaMetadata.Builder().setTitle(mediaTitle).build())
                        .build()
                )
                .setDurationUs(if (s.durationMs > 0L) s.durationMs * 1000L else androidx.media3.common.C.TIME_UNSET)
                .setIsSeekable(true)
                .build()

            return State.Builder()
                .setAvailableCommands(commands)
                .setPlayWhenReady(s.isPlaying, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
                .setPlaybackState(playbackState)
                .setPlaylist(listOf(item))
                .setCurrentMediaItemIndex(0)
                .setContentPositionMs { mpvEngine.state.value.positionMs }
                .setPlaybackParameters(androidx.media3.common.PlaybackParameters(s.playbackSpeed))
                .build()
        }

        override fun handleSetPlayWhenReady(playWhenReady: Boolean): ListenableFuture<*> {
            if (playWhenReady) mpvEngine.play() else mpvEngine.pause()
            return Futures.immediateVoidFuture()
        }

        override fun handleSeek(
            mediaItemIndex: Int,
            positionMs: Long,
            seekCommand: Int
        ): ListenableFuture<*> {
            mpvEngine.seekTo(positionMs, isUserGesture = true)
            return Futures.immediateVoidFuture()
        }

        override fun handleSetPlaybackParameters(
            playbackParameters: androidx.media3.common.PlaybackParameters
        ): ListenableFuture<*> {
            mpvEngine.setPlaybackSpeed(playbackParameters.speed)
            return Futures.immediateVoidFuture()
        }
    }

    companion object {
        const val ACTION_SET_METADATA = "com.czplayer.action.SET_METADATA"
        const val ACTION_SET_SLEEP_TIMER = "com.czplayer.action.SET_SLEEP_TIMER"
        const val EXTRA_TITLE = "extra_title"
        const val EXTRA_BACKGROUND_PLAY = "extra_background_play"
        const val EXTRA_SLEEP_MINUTES = "extra_sleep_minutes"
    }
}
