package com.example.syncad.data

import android.content.Context
import android.net.Uri
import android.os.Looper
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.MediaSession
import com.example.syncad.domain.sync.SyncPlaybackController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.io.File

// ---------------------------------------------------------------------------
// Playback state model
// ---------------------------------------------------------------------------

enum class AdPlaybackState { IDLE, LOADING, PLAYING, PAUSED, STOPPED, ERROR }

data class AdPlaybackStatus(
    val state: AdPlaybackState = AdPlaybackState.IDLE,
    val currentPositionMs: Long = 0L,
    val durationMs: Long = 0L,
    val playbackSpeed: Float = 1f,
    val errorMessage: String? = null
)

// ---------------------------------------------------------------------------
// AudioPlaybackManager
//
// Manages playback of a local AD audio file using ExoPlayer.
// Responsibilities:
//   • Audio focus (delegated to ExoPlayer via AudioAttributes + handleAudioFocus)
//   • MediaSession for system-level playback visibility / lock-screen controls
//   • Fast seekTo() for exact timestamp jumps required by AD sync
//   • Low-latency LoadControl configured for local MP3 (small buffers)
//   • Pause / resume / stop lifecycle
//   • Exposes real-time playback status as a StateFlow
// ---------------------------------------------------------------------------

@UnstableApi
class AudioPlaybackManager(private val context: Context) : SyncPlaybackController {

    // ---- Coroutine scope (Main.immediate for UI-safe state updates) --------

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var positionPollingJob: Job? = null

    // ---- ExoPlayer --------------------------------------------------------

    @UnstableApi
    private val exoPlayer: ExoPlayer = buildExoPlayer(context)

    // ---- MediaSession -----------------------------------------------------

    @UnstableApi
    private val mediaSession: MediaSession = MediaSession.Builder(context, exoPlayer)
        .setId("cinesync-ad-session")
        .build()

    // ---- Public state flow ------------------------------------------------

    private val _status = MutableStateFlow(AdPlaybackStatus())
    val status: StateFlow<AdPlaybackStatus> = _status.asStateFlow()

    /** Convenience shortcut used by sync timestamp providers */
    val currentPositionMs: StateFlow<Long> = _status
        .map { it.currentPositionMs }
        .stateIn(scope, SharingStarted.Eagerly, 0L)

    // ---- Player event listener --------------------------------------------

    private val playerListener = object : Player.Listener {
        override fun onPlaybackStateChanged(playbackState: Int) {
            updateStatus()
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            updateStatus()
            if (isPlaying) startPositionPolling() else stopPositionPolling()
        }

        override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
            _status.value = AdPlaybackStatus(
                state = AdPlaybackState.ERROR,
                currentPositionMs = exoPlayer.currentPosition.coerceAtLeast(0L),
                errorMessage = error.message
            )
            stopPositionPolling()
        }
    }

    init {
        exoPlayer.addListener(playerListener)
    }

    // ---- Public API -------------------------------------------------------

    /**
     * Load and immediately play a local audio file from its absolute path.
     * Any previously loaded item is replaced.
     */
    fun playFile(absolutePath: String) {
        val uri = Uri.fromFile(File(absolutePath))
        playUri(uri)
    }

    /** Load a local audio file and pause at the current prepared position. */
    fun prepareFile(absolutePath: String) {
        val uri = Uri.fromFile(File(absolutePath))
        prepareUri(uri)
    }

    /**
     * Load and immediately play from any URI (file or content).
     */
    fun playUri(uri: Uri) {
        loadUri(uri, playWhenReady = true)
    }

    /** Load any URI without auto-starting playback. */
    fun prepareUri(uri: Uri) {
        loadUri(uri, playWhenReady = false)
    }

    /** Pause playback. Position is retained. */
    fun pause() {
        if (exoPlayer.isPlaying) {
            exoPlayer.pause()
        }
    }

    /** Resume playback from the current position. */
    fun resume() {
        if (!exoPlayer.isPlaying && exoPlayer.playbackState != Player.STATE_IDLE) {
            exoPlayer.play()
        }
    }

    /** Stop playback and reset position to 0. */
    fun stop() {
        resetPlaybackSpeed()
        exoPlayer.stop()
        exoPlayer.seekTo(0L)
        stopPositionPolling()
        _status.value = AdPlaybackStatus(state = AdPlaybackState.STOPPED)
    }

    /**
     * Seek to [positionMs] immediately.
     * Works from any state — including PAUSED — for frame-accurate AD sync.
     */
    override fun seekTo(positionMs: Long) {
        ensureMainThread {
            exoPlayer.seekTo(positionMs.coerceAtLeast(0L))
        }
        // Emit an immediate position update so observers see the jump right away
        _status.value = _status.value.copy(
            currentPositionMs = positionMs.coerceAtLeast(0L)
        )
    }

    override fun getCurrentPlaybackTimestampMs(): Long =
        ensureMainThread { exoPlayer.currentPosition.coerceAtLeast(0L) }

    override fun getPlaybackSpeed(): Float =
        ensureMainThread { exoPlayer.playbackParameters.speed }

    override fun setPlaybackSpeed(speed: Float) {
        val clampedSpeed = speed.coerceIn(0.8f, 1.2f)
        ensureMainThread {
            exoPlayer.playbackParameters = PlaybackParameters(clampedSpeed)
        }
        _status.value = _status.value.copy(playbackSpeed = clampedSpeed)
    }

    override fun resetPlaybackSpeed() {
        setPlaybackSpeed(1f)
    }

    /**
     * Release all resources. Must be called when the owning scope is cleared.
     */
    fun release() {
        stopPositionPolling()
        exoPlayer.removeListener(playerListener)
        mediaSession.release()
        exoPlayer.release()
    }

    // ---- Internal helpers -------------------------------------------------

    /**
     * Ensures the given block runs on the main thread.
     * If already on main thread, executes immediately.
     * If on a background thread, blocks and switches to main thread.
     * This is necessary because ExoPlayer must be accessed only from the main thread.
     */
    private fun <T> ensureMainThread(block: () -> T): T {
        return if (Looper.myLooper() == Looper.getMainLooper()) {
            // Already on main thread
            block()
        } else {
            // We're on a background thread, need to switch to main
            runBlocking(Dispatchers.Main.immediate) {
                block()
            }
        }
    }

    private fun updateStatus() {
        val state = when {
            exoPlayer.playerError != null -> AdPlaybackState.ERROR
            exoPlayer.playbackState == Player.STATE_IDLE -> AdPlaybackState.IDLE
            exoPlayer.playbackState == Player.STATE_BUFFERING -> AdPlaybackState.LOADING
            exoPlayer.isPlaying -> AdPlaybackState.PLAYING
            exoPlayer.playbackState == Player.STATE_ENDED -> AdPlaybackState.STOPPED
            else -> AdPlaybackState.PAUSED
        }
        _status.value = AdPlaybackStatus(
            state = state,
            currentPositionMs = exoPlayer.currentPosition.coerceAtLeast(0L),
            durationMs = exoPlayer.duration.coerceAtLeast(0L),
            playbackSpeed = exoPlayer.playbackParameters.speed
        )
    }

    private fun loadUri(uri: Uri, playWhenReady: Boolean) {
        exoPlayer.stop()
        exoPlayer.clearMediaItems()
        resetPlaybackSpeed()
        exoPlayer.setMediaItem(MediaItem.fromUri(uri))
        exoPlayer.prepare()
        exoPlayer.playWhenReady = playWhenReady
        _status.value = _status.value.copy(state = AdPlaybackState.LOADING)
    }

    private fun startPositionPolling() {
        stopPositionPolling()
        positionPollingJob = scope.launch {
            while (isActive) {
                val position = exoPlayer.currentPosition.coerceAtLeast(0L)
                val duration = exoPlayer.duration.coerceAtLeast(0L)
                if (_status.value.currentPositionMs != position) {
                    _status.value = _status.value.copy(
                        currentPositionMs = position,
                        durationMs = duration,
                        playbackSpeed = exoPlayer.playbackParameters.speed
                    )
                }
                delay(POLL_INTERVAL_MS)
            }
        }
    }

    private fun stopPositionPolling() {
        positionPollingJob?.cancel()
        positionPollingJob = null
    }

    // ---- Builder helpers --------------------------------------------------

    companion object {
        private const val POLL_INTERVAL_MS = 100L   // 100 ms for tight sync UI updates

        /**
         * Low-latency [DefaultLoadControl] tuned for local AD audio:
         * - Minimal buffer targets reduce seek-to-play latency
         * - Back-buffer is small since we seek frequently rather than re-buffer
         */
        @UnstableApi
        private fun buildLoadControl(): DefaultLoadControl =
            DefaultLoadControl.Builder()
                .setBufferDurationsMs(
                    /* minBufferMs = */     500,
                    /* maxBufferMs = */   2_000,
                    /* bufferForPlaybackMs = */ 250,
                    /* bufferForPlaybackAfterRebufferMs = */ 500
                )
                .setPrioritizeTimeOverSizeThresholds(true)
                .setBackBuffer(/* backBufferDurationMs = */ 0, /* retainBackBufferFromKeyframe = */ false)
                .build()

        /**
         * ExoPlayer with:
         * - AudioAttributes.USAGE_MEDIA / CONTENT_TYPE_MUSIC (triggers audio focus handling)
         * - handleAudioFocus = true  → ExoPlayer manages AudioFocus automatically
         * - handleAudioBecomingNoisy = true → pauses on headphone unplug
         * - Low-latency LoadControl
         */
        @UnstableApi
        private fun buildExoPlayer(context: Context): ExoPlayer {
            val audioAttributes = AudioAttributes.Builder()
                .setUsage(C.USAGE_MEDIA)
                .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                .build()

            return ExoPlayer.Builder(context)
                .setLoadControl(buildLoadControl())
                .setAudioAttributes(audioAttributes, /* handleAudioFocus = */ true)
                .setHandleAudioBecomingNoisy(true)
                .build()
        }
    }
}
