package com.example.syncad.presentation

enum class SyncIndicatorState {
    PREPARING,
    LISTENING,
    SYNCED,
    PAUSED,
    ERROR
}

data class MainUiState(
    val isMicPermissionGranted: Boolean = false,
    val isDownloadingAssets: Boolean = false,
    val isSyncing: Boolean = false,
    val isAwaitingSyncResult: Boolean = false,
    val hasSyncSuccess: Boolean = false,
    val hasSyncFailure: Boolean = false,
    val isAssetReady: Boolean = false,
    val isIndexBuilding: Boolean = false,
    val isIndexReady: Boolean = false,
    val syncStatus: String = "Idle",
    val syncConfidenceScore: String = "0.00",
    val currentMovieTimestamp: String = "00:00",
    val currentMovieTimestampMs: Long = 0L,
    val totalDurationMs: Long = 0L,
    val totalDurationText: String = "00:00",
    val currentSubtitleText: String = "",
    val syncDriftMs: String = "0",
    val playbackSpeedText: String = "1.00x",
    val isPlaying: Boolean = false,
    val isPlaybackLoading: Boolean = false,
    val canPlay: Boolean = true,
    val canSync: Boolean = false,
    val canSeek: Boolean = false,
    val syncIndicatorState: SyncIndicatorState = SyncIndicatorState.PREPARING,
    val syncIndicatorText: String = "Preparing",
    val infoMessage: String = "Storage permission is not required for app-specific downloads."
)
