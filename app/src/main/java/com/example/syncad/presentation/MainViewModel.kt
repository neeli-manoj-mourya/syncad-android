package com.example.syncad.presentation

import android.content.Context
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.syncad.data.AdPlaybackState
import com.example.syncad.data.AssetDownloadProgress
import com.example.syncad.data.AudioCaptureManager
import com.example.syncad.data.AudioFingerprintManager
import com.example.syncad.data.AudioPlaybackManager
import com.example.syncad.data.AudioSyncManager
import com.example.syncad.data.GitHubDownloadManager
import com.example.syncad.data.SrtSubtitleParser
import com.example.syncad.data.SubtitleTrack
import com.example.syncad.domain.sync.SyncEngine
import com.example.syncad.domain.sync.SyncPhase
import com.example.syncad.domain.sync.SyncState
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

class MainViewModel(
    private val playbackManager: AudioPlaybackManager,
    private val syncManager: AudioSyncManager,
    private val syncEngine: SyncEngine,
    private val captureManager: AudioCaptureManager,
    private val fingerprintManager: AudioFingerprintManager,
    private val downloadManager: GitHubDownloadManager
) : ViewModel() {

    private val fallbackStreamUri =
        Uri.parse("https://storage.googleapis.com/exoplayer-test-media-0/BigBuckBunny_320x180.mp4")

    private val subtitleParser = SrtSubtitleParser()

    private var downloadedAdAudioPath: String? = null
    private var subtitleTrack: SubtitleTrack? = null
    private var shouldResumeSyncOnForeground = false
    private var shouldResumeSyncAfterInterruption = false
    private var appInBackground = false
    private var playbackPrepared = false
    private var syncAttemptTimeoutJob: Job? = null

    private val _uiState = MutableStateFlow(MainUiState())
    val uiState: StateFlow<MainUiState> = _uiState.asStateFlow()

    init {
        viewModelScope.launch {
            syncEngine.state.collectLatest { state ->
                val playbackStatus = playbackManager.status.value
                val syncMatched = _uiState.value.isAwaitingSyncResult && hasResolvedSyncMatch(state)

                if (syncMatched) {
                    syncAttemptTimeoutJob?.cancel()
                    syncAttemptTimeoutJob = null
                    syncManager.stopSync()
                    playbackManager.resume()
                    _uiState.update {
                        it.copy(
                            isSyncing = false,
                            isAwaitingSyncResult = false,
                            hasSyncSuccess = true,
                            hasSyncFailure = false,
                            infoMessage = "Synced Successfully"
                        )
                    }
                }

                val resolvedMovieTimestampMs = resolveMovieTimestampMs(
                    playbackPositionMs = playbackStatus.currentPositionMs,
                    syncState = state
                )
                val totalDurationMs = resolveTimelineDurationMs(
                    playbackDurationMs = playbackStatus.durationMs,
                    subtitleTrack = subtitleTrack
                )
                val currentUiState = _uiState.value
                val (syncIndicatorState, syncIndicatorText) = resolveSyncIndicator(
                    uiState = currentUiState,
                    syncState = state,
                    playbackState = playbackStatus.state
                )
                _uiState.update {
                    it.copy(
                        syncStatus = state.status,
                        syncConfidenceScore = state.confidenceScore.toUiConfidence(),
                        syncDriftMs = state.driftMs.toString(),
                        playbackSpeedText = state.playbackSpeed.toUiSpeed(),
                        currentMovieTimestamp = resolvedMovieTimestampMs.toTimestamp(),
                        currentMovieTimestampMs = resolvedMovieTimestampMs,
                        totalDurationMs = totalDurationMs,
                        totalDurationText = totalDurationMs.toTimestamp(),
                        canPlay = true,
                        canSync = canSync(currentUiState),
                        canSeek = totalDurationMs > 0L,
                        syncIndicatorState = syncIndicatorState,
                        syncIndicatorText = syncIndicatorText,
                        currentSubtitleText = subtitleTrack
                            ?.subtitleAt(resolvedMovieTimestampMs)
                            ?.text
                            .orEmpty()
                    )
                }
            }
        }

        viewModelScope.launch {
            playbackManager.status.collectLatest { status ->
                val resolvedMovieTimestampMs = resolveMovieTimestampMs(
                    playbackPositionMs = status.currentPositionMs,
                    syncState = syncEngine.state.value
                )
                val totalDurationMs = resolveTimelineDurationMs(
                    playbackDurationMs = status.durationMs,
                    subtitleTrack = subtitleTrack
                )

                val hasSyncPrerequisites = _uiState.value.isMicPermissionGranted &&
                    _uiState.value.isIndexReady &&
                    subtitleTrack != null

                val currentUiState = _uiState.value
                val (syncIndicatorState, syncIndicatorText) = resolveSyncIndicator(
                    uiState = currentUiState,
                    syncState = syncEngine.state.value,
                    playbackState = status.state
                )

                // If playback is interrupted (focus loss/call/headphones) while syncing,
                // stop capture and wait to auto-resume once playback becomes active again.
                if (!appInBackground &&
                    _uiState.value.isSyncing &&
                    !_uiState.value.isAwaitingSyncResult &&
                    status.state == AdPlaybackState.PAUSED
                ) {
                    syncManager.stopSync()
                    shouldResumeSyncAfterInterruption = hasSyncPrerequisites
                }

                // Resume capture loop automatically once playback returns.
                if (!appInBackground &&
                    shouldResumeSyncAfterInterruption &&
                    status.state == AdPlaybackState.PLAYING &&
                    hasSyncPrerequisites
                ) {
                    syncManager.startSync()
                    shouldResumeSyncAfterInterruption = false
                }

                _uiState.update { state ->
                    state.copy(
                        currentMovieTimestamp = resolvedMovieTimestampMs.toTimestamp(),
                        currentMovieTimestampMs = resolvedMovieTimestampMs,
                        totalDurationMs = totalDurationMs,
                        totalDurationText = totalDurationMs.toTimestamp(),
                        currentSubtitleText = subtitleTrack
                            ?.subtitleAt(resolvedMovieTimestampMs)
                            ?.text
                            .orEmpty(),
                        isPlaying = status.state == AdPlaybackState.PLAYING,
                        isPlaybackLoading = status.state == AdPlaybackState.LOADING,
                        canPlay = true,
                        canSync = canSync(state),
                        canSeek = totalDurationMs > 0L,
                        playbackSpeedText = status.playbackSpeed.toUiSpeed(),
                        syncIndicatorState = syncIndicatorState,
                        syncIndicatorText = syncIndicatorText,
                        infoMessage = when (status.state) {
                            AdPlaybackState.ERROR   -> "Playback error: ${status.errorMessage}"
                            AdPlaybackState.STOPPED -> "Stopped"
                            AdPlaybackState.LOADING -> "Buffering…"
                            AdPlaybackState.PAUSED  -> when {
                                appInBackground -> "App backgrounded — sync paused"
                                shouldResumeSyncAfterInterruption -> "Audio interruption — waiting to resume"
                                state.isSyncing -> "Playback paused or interrupted"
                                else -> state.infoMessage
                            }
                            else                    -> state.infoMessage
                        }
                    )
                }
            }
        }

        viewModelScope.launch {
            fingerprintManager.indexState.collectLatest { state ->
                _uiState.update {
                    it.copy(
                        isIndexBuilding = state == AudioFingerprintManager.IndexState.BUILDING,
                        isIndexReady    = state == AudioFingerprintManager.IndexState.READY,
                        canPlay = true,
                        canSync = it.isMicPermissionGranted && it.isAssetReady &&
                            state == AudioFingerprintManager.IndexState.READY,
                        syncIndicatorState = when (state) {
                            AudioFingerprintManager.IndexState.BUILDING -> SyncIndicatorState.PREPARING
                            AudioFingerprintManager.IndexState.READY -> if (it.isMicPermissionGranted && it.isAssetReady) {
                                SyncIndicatorState.PAUSED
                            } else {
                                it.syncIndicatorState
                            }

                            AudioFingerprintManager.IndexState.ERROR -> SyncIndicatorState.ERROR
                            else -> it.syncIndicatorState
                        },
                        syncIndicatorText = when (state) {
                            AudioFingerprintManager.IndexState.BUILDING -> "Preparing"
                            AudioFingerprintManager.IndexState.READY -> if (it.isMicPermissionGranted && it.isAssetReady) {
                                "Ready"
                            } else {
                                it.syncIndicatorText
                            }

                            AudioFingerprintManager.IndexState.ERROR -> "Sync error"
                            else -> it.syncIndicatorText
                        },
                        infoMessage     = when (state) {
                            AudioFingerprintManager.IndexState.BUILDING -> "Building fingerprint index…"
                            AudioFingerprintManager.IndexState.READY    ->
                                "Index ready (${fingerprintManager.indexedHashCount} hashes)"
                            AudioFingerprintManager.IndexState.ERROR    -> "Fingerprint index build failed"
                            else -> it.infoMessage
                        }
                    )
                }
            }
        }
    }

    fun onMicrophonePermissionResult(granted: Boolean) {
        _uiState.update { state ->
            val msg = if (granted) "Microphone permission granted" else "Microphone permission denied"
            state.copy(
                isMicPermissionGranted = granted,
                canPlay = true,
                canSync = granted && state.isAssetReady && state.isIndexReady,
                syncIndicatorState = if (granted) state.syncIndicatorState else SyncIndicatorState.ERROR,
                syncIndicatorText = if (granted) state.syncIndicatorText else "Mic denied",
                infoMessage = msg
            )
        }
    }

    fun downloadAssets() {
        if (_uiState.value.isDownloadingAssets) return

        viewModelScope.launch {
            _uiState.update {
                it.copy(
                    isDownloadingAssets = true,
                    syncIndicatorState = SyncIndicatorState.PREPARING,
                    syncIndicatorText = "Downloading",
                    infoMessage = "Downloading assets from GitHub…"
                )
            }

            downloadManager.downloadAssets { progress ->
                _uiState.update {
                    it.copy(
                        syncIndicatorState = SyncIndicatorState.PREPARING,
                        syncIndicatorText = "Downloading",
                        infoMessage = progress.toInfoMessage()
                    )
                }
            }
                .onSuccess { assets ->
                    val parsedTrack = runCatching {
                        subtitleParser.parseTrack(java.io.File(assets.subtitleFilePath))
                    }.getOrNull()

                    if (parsedTrack == null) {
                        _uiState.update {
                            it.copy(
                                isDownloadingAssets = false,
                                isAssetReady = false,
                                canPlay = true,
                                canSync = false,
                                syncIndicatorState = SyncIndicatorState.ERROR,
                                syncIndicatorText = "Subtitle error",
                                infoMessage = "Assets downloaded, but subtitle parsing failed"
                            )
                        }
                        return@onSuccess
                    }

                    subtitleTrack = parsedTrack
                    downloadedAdAudioPath = assets.audioDescriptionAudioPath
                    _uiState.update {
                        it.copy(
                            isDownloadingAssets = false,
                            isAssetReady        = true,
                            canPlay             = true,
                            canSync             = it.isMicPermissionGranted && it.isIndexReady,
                            syncIndicatorState  = SyncIndicatorState.PREPARING,
                            syncIndicatorText   = "Preparing sync",
                            infoMessage         = "Assets downloaded — building fingerprint index…"
                        )
                    }
                    // Build the fingerprint index from the original movie audio
                    // so AudioSyncManager can match live mic audio to the movie timeline.
                    buildFingerprintIndex(assets.originalMovieAudioPath)
                }
                .onFailure { throwable ->
                    _uiState.update {
                        it.copy(
                            isDownloadingAssets = false,
                            isAssetReady        = false,
                            canPlay             = true,
                            canSync             = false,
                            syncIndicatorState  = SyncIndicatorState.ERROR,
                            syncIndicatorText   = "Download failed",
                            infoMessage         = "Download failed: ${throwable.message ?: "unknown"}"
                        )
                    }
                }
        }
    }

    private fun buildFingerprintIndex(originalAudioPath: String) {
        viewModelScope.launch {
            fingerprintManager.buildIndexFromFile(originalAudioPath)
        }
    }

    fun startSync() {
        onSyncPressed()
    }

    fun onSyncPressed() {
        if (!_uiState.value.isMicPermissionGranted) {
            _uiState.update {
                it.copy(
                    hasSyncFailure = true,
                    hasSyncSuccess = false,
                    infoMessage = "Grant microphone permission first"
                )
            }
            return
        }
        if (!_uiState.value.isAssetReady || !_uiState.value.isIndexReady || subtitleTrack == null) {
            _uiState.update {
                it.copy(
                    hasSyncFailure = true,
                    hasSyncSuccess = false,
                    infoMessage = "Download assets and wait for indexing before syncing"
                )
            }
            return
        }

        preparePlaybackIfNeeded()
        playbackManager.pause()

        shouldResumeSyncOnForeground = false
        shouldResumeSyncAfterInterruption = false
        syncAttemptTimeoutJob?.cancel()
        syncManager.startSync()
        syncAttemptTimeoutJob = viewModelScope.launch {
            delay(SYNC_TIMEOUT_MS)
            if (_uiState.value.isAwaitingSyncResult) {
                syncManager.stopSync()
                _uiState.update {
                    it.copy(
                        isSyncing = false,
                        isAwaitingSyncResult = false,
                        hasSyncSuccess = false,
                        hasSyncFailure = true,
                        infoMessage = "Unable to sync. Try again."
                    )
                }
            }
        }

        _uiState.update {
            it.copy(
                isSyncing = true,
                isAwaitingSyncResult = true,
                hasSyncSuccess = false,
                hasSyncFailure = false,
                infoMessage = "Listening for movie audio..."
            )
        }
    }

    fun onPlayPausePressed() {
        syncAttemptTimeoutJob?.cancel()
        syncAttemptTimeoutJob = null
        if (_uiState.value.isSyncing || _uiState.value.isAwaitingSyncResult) {
            syncManager.stopSync()
        }

        when (playbackManager.status.value.state) {
            AdPlaybackState.PLAYING -> playbackManager.pause()
            AdPlaybackState.PAUSED -> playbackManager.resume()
            AdPlaybackState.LOADING -> Unit
            else -> startPlaybackNormally()
        }

        _uiState.update {
            it.copy(
                isSyncing = false,
                isAwaitingSyncResult = false,
                hasSyncSuccess = false,
                hasSyncFailure = false
            )
        }
    }

    fun stop() {
        shouldResumeSyncOnForeground = false
        shouldResumeSyncAfterInterruption = false
        syncAttemptTimeoutJob?.cancel()
        syncAttemptTimeoutJob = null
        syncManager.stopSync()
        playbackManager.stop()
        playbackPrepared = false
        _uiState.update {
            it.copy(
                isSyncing = false,
                isAwaitingSyncResult = false,
                hasSyncSuccess = false,
                hasSyncFailure = false,
                isPlaying = false,
                isPlaybackLoading = false,
                currentMovieTimestamp = "00:00",
                currentMovieTimestampMs = 0L,
                currentSubtitleText = "",
                syncDriftMs = "0",
                playbackSpeedText = "1.00x",
                syncIndicatorState = if (it.canSync) SyncIndicatorState.PAUSED else SyncIndicatorState.PREPARING,
                syncIndicatorText = if (it.canSync) "Ready" else "Preparing",
                infoMessage = "Stopped"
            )
        }
    }

    fun onAppBackgrounded() {
        appInBackground = true
        val shouldPauseSession = _uiState.value.isSyncing ||
            playbackManager.status.value.state == AdPlaybackState.PLAYING ||
            playbackManager.status.value.state == AdPlaybackState.LOADING

        if (!shouldPauseSession) return

        shouldResumeSyncOnForeground = true
        shouldResumeSyncAfterInterruption = false
        syncAttemptTimeoutJob?.cancel()
        syncAttemptTimeoutJob = null
        syncManager.stopSync()
        playbackManager.pause()
        _uiState.update {
            it.copy(
                isSyncing = false,
                isAwaitingSyncResult = false,
                isPlaying = false,
                syncIndicatorState = SyncIndicatorState.PAUSED,
                syncIndicatorText = "Paused",
                infoMessage = "App backgrounded — sync paused"
            )
        }
    }

    fun onAppForegrounded() {
        appInBackground = false
        if (!shouldResumeSyncOnForeground) return
        if (!_uiState.value.canPlay) return

        playbackManager.resume()
        shouldResumeSyncOnForeground = false
        shouldResumeSyncAfterInterruption = false
        _uiState.update {
            it.copy(
                isPlaying = true,
                infoMessage = "Playback resumed"
            )
        }
    }

    fun seekTo(positionMs: Long) = playbackManager.seekTo(positionMs)

    fun togglePause() {
        onPlayPausePressed()
    }

    private fun canSync(state: MainUiState): Boolean =
        state.isMicPermissionGranted && state.isAssetReady && state.isIndexReady && subtitleTrack != null

    private fun preparePlaybackIfNeeded() {
        if (playbackPrepared) return

        val adPath = downloadedAdAudioPath
        if (adPath != null) {
            playbackManager.prepareFile(adPath)
        } else {
            playbackManager.prepareUri(fallbackStreamUri)
        }
        playbackPrepared = true
    }

    private fun startPlaybackNormally() {
        syncAttemptTimeoutJob?.cancel()
        syncAttemptTimeoutJob = null

        val adPath = downloadedAdAudioPath
        if (adPath != null) {
            playbackManager.playFile(adPath)
        } else {
            playbackManager.playUri(fallbackStreamUri)
        }
        playbackPrepared = true
    }

    override fun onCleared() {
        playbackManager.release()
        syncManager.release()
        captureManager.release()
        super.onCleared()
    }

    companion object {
        private const val SYNC_TIMEOUT_MS = 12_000L

        fun factory(context: Context): ViewModelProvider.Factory =
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T {
                    val playbackManager    = AudioPlaybackManager(context)
                    val captureManager     = AudioCaptureManager()
                    val fingerprintManager = AudioFingerprintManager()
                    val syncEngine         = SyncEngine(playbackManager)
                    return MainViewModel(
                        playbackManager    = playbackManager,
                        syncEngine         = syncEngine,
                        captureManager     = captureManager,
                        syncManager        = AudioSyncManager(captureManager, fingerprintManager, syncEngine),
                        fingerprintManager = fingerprintManager,
                        downloadManager    = GitHubDownloadManager(context)
                    ) as T
                }
            }
    }
}

private fun hasResolvedSyncMatch(state: SyncState): Boolean =
    state.currentMovieTimestampMs > 0L && state.phase in setOf(
        SyncPhase.MONITORING,
        SyncPhase.SEEKING,
        SyncPhase.STABLE,
        SyncPhase.ADJUSTING_SPEED
    )

private fun Long.toTimestamp(): String {
    val totalSeconds = (this / 1000).coerceAtLeast(0)
    val hours = totalSeconds / 3600
    val minutes = (totalSeconds % 3600) / 60
    val seconds = totalSeconds % 60
    return if (hours > 0) {
        "%d:%02d:%02d".format(hours, minutes, seconds)
    } else {
        "%02d:%02d".format(minutes, seconds)
    }
}

private fun AssetDownloadProgress.toInfoMessage(): String {
    val pct = if (fileProgressPercent >= 0) "$fileProgressPercent%" else "…"
    return "[$fileIndex/$totalFiles] $fileName $message ($pct)"
}

private fun Float.toUiConfidence(): String = "%.2f".format(this)

private fun Float.toUiSpeed(): String = "%.2fx".format(this)

private fun resolveMovieTimestampMs(
    playbackPositionMs: Long,
    syncState: SyncState
): Long {
    if (syncState.currentMovieTimestampMs <= 0L) {
        return playbackPositionMs.coerceAtLeast(0L)
    }

    val deltaFromMatchedPlayback = playbackPositionMs - syncState.currentAdPlaybackTimestampMs
    return (syncState.currentMovieTimestampMs + deltaFromMatchedPlayback).coerceAtLeast(0L)
}

private fun resolveTimelineDurationMs(
    playbackDurationMs: Long,
    subtitleTrack: SubtitleTrack?
): Long {
    val subtitleDurationMs = subtitleTrack
        ?.entries
        ?.lastOrNull()
        ?.endMs
        ?: 0L

    return maxOf(playbackDurationMs.coerceAtLeast(0L), subtitleDurationMs.coerceAtLeast(0L))
}

private fun resolveSyncIndicator(
    uiState: MainUiState,
    syncState: SyncState,
    playbackState: AdPlaybackState
): Pair<SyncIndicatorState, String> {
    return when {
        uiState.isAwaitingSyncResult || uiState.isSyncing ->
            SyncIndicatorState.LISTENING to "Listening for movie audio..."
        uiState.hasSyncSuccess -> SyncIndicatorState.SYNCED to "Synced Successfully"
        uiState.hasSyncFailure -> SyncIndicatorState.ERROR to "Unable to sync. Try again."
        !uiState.isMicPermissionGranted -> SyncIndicatorState.ERROR to "Mic needed"
        uiState.isDownloadingAssets -> SyncIndicatorState.PREPARING to "Downloading"
        uiState.isIndexBuilding -> SyncIndicatorState.PREPARING to "Preparing"
        playbackState == AdPlaybackState.ERROR -> SyncIndicatorState.ERROR to "Playback error"
        playbackState == AdPlaybackState.PAUSED && uiState.canPlay -> SyncIndicatorState.PAUSED to "Paused"
        syncState.phase == SyncPhase.STABLE -> SyncIndicatorState.SYNCED to "Synced"
        syncState.phase == SyncPhase.SEEKING -> SyncIndicatorState.LISTENING to "Seeking"
        syncState.phase == SyncPhase.ADJUSTING_SPEED -> SyncIndicatorState.LISTENING to "Adjusting"
        syncState.phase == SyncPhase.MONITORING -> SyncIndicatorState.LISTENING to "Syncing"
        syncState.phase == SyncPhase.LISTENING && uiState.canSync -> SyncIndicatorState.LISTENING to "Listening"
        uiState.canSync -> SyncIndicatorState.PAUSED to "Ready"
        else -> SyncIndicatorState.PREPARING to "Preparing"
    }
}

