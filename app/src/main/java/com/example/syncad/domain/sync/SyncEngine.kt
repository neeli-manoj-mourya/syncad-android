package com.example.syncad.domain.sync

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.abs

enum class SyncPhase {
    IDLE,
    LISTENING,
    MONITORING,
    ADJUSTING_SPEED,
    SEEKING,
    STABLE,
    STOPPED
}

data class SyncState(
    val phase: SyncPhase = SyncPhase.IDLE,
    val status: String = "Idle",
    val confidenceScore: Float = 0f,
    val currentMovieTimestampMs: Long = 0L,
    val currentAdPlaybackTimestampMs: Long = 0L,
    val driftMs: Long = 0L,
    val playbackSpeed: Float = 1f
)

class SyncEngine(
    private val playbackController: SyncPlaybackController,
    private val timeProviderMs: () -> Long = System::currentTimeMillis
) {
    private val _state = MutableStateFlow(SyncState())
    val state: StateFlow<SyncState> = _state.asStateFlow()

    private var lastCorrectionAtMs = 0L
    private var lastSeekAtMs = 0L

    fun start() {
        lastCorrectionAtMs = 0L
        lastSeekAtMs = 0L
        playbackController.resetPlaybackSpeed()
        _state.value = SyncState(
            phase = SyncPhase.LISTENING,
            status = "Listening for sync",
            currentAdPlaybackTimestampMs = playbackController.getCurrentPlaybackTimestampMs(),
            playbackSpeed = playbackController.getPlaybackSpeed()
        )
    }

    fun stop() {
        playbackController.resetPlaybackSpeed()
        _state.value = SyncState(
            phase = SyncPhase.STOPPED,
            status = "Stopped",
            currentMovieTimestampMs = _state.value.currentMovieTimestampMs,
            currentAdPlaybackTimestampMs = playbackController.getCurrentPlaybackTimestampMs(),
            playbackSpeed = playbackController.getPlaybackSpeed()
        )
    }

    fun onNoMatch(currentAdPlaybackTimestampMs: Long = playbackController.getCurrentPlaybackTimestampMs()) {
        val previous = _state.value
        if (previous.phase == SyncPhase.STOPPED || previous.phase == SyncPhase.IDLE) {
            return
        }

        _state.value = previous.copy(
            phase = SyncPhase.LISTENING,
            status = "Listening for match",
            currentAdPlaybackTimestampMs = currentAdPlaybackTimestampMs,
            playbackSpeed = playbackController.getPlaybackSpeed()
        )
    }

    fun onMatchedTimestamp(
        matchedMovieTimestampMs: Long,
        confidenceScore: Float
    ) {
        val now = timeProviderMs()
        val currentAdPlaybackTimestampMs = playbackController.getCurrentPlaybackTimestampMs()
        val driftMs = matchedMovieTimestampMs - currentAdPlaybackTimestampMs
        val absDriftMs = abs(driftMs)

        val baseState = SyncState(
            phase = SyncPhase.MONITORING,
            status = "Monitoring sync",
            confidenceScore = confidenceScore,
            currentMovieTimestampMs = matchedMovieTimestampMs,
            currentAdPlaybackTimestampMs = currentAdPlaybackTimestampMs,
            driftMs = driftMs,
            playbackSpeed = playbackController.getPlaybackSpeed()
        )

        if (confidenceScore < MIN_CONFIDENCE_FOR_CORRECTION) {
            playbackController.resetPlaybackSpeed()
            _state.value = baseState.copy(
                phase = SyncPhase.MONITORING,
                status = "Low-confidence match",
                playbackSpeed = playbackController.getPlaybackSpeed()
            )
            return
        }

        if (lastCorrectionAtMs > 0L && now - lastCorrectionAtMs < RECHECK_INTERVAL_MS) {
            _state.value = baseState.copy(status = "Holding sync window")
            return
        }

        when {
            absDriftMs > SEEK_THRESHOLD_MS && (lastSeekAtMs == 0L || now - lastSeekAtMs >= SEEK_COOLDOWN_MS) -> {
                playbackController.seekTo(matchedMovieTimestampMs)
                playbackController.resetPlaybackSpeed()
                lastCorrectionAtMs = now
                lastSeekAtMs = now
                _state.value = baseState.copy(
                    phase = SyncPhase.SEEKING,
                    status = "Large drift detected — seeking",
                    currentAdPlaybackTimestampMs = matchedMovieTimestampMs,
                    driftMs = 0L,
                    playbackSpeed = playbackController.getPlaybackSpeed()
                )
            }

            absDriftMs <= STABLE_DRIFT_MS -> {
                playbackController.resetPlaybackSpeed()
                lastCorrectionAtMs = now
                _state.value = baseState.copy(
                    phase = SyncPhase.STABLE,
                    status = "In sync",
                    playbackSpeed = playbackController.getPlaybackSpeed()
                )
            }

            else -> {
                val targetSpeed = calculatePlaybackSpeed(driftMs)
                playbackController.setPlaybackSpeed(targetSpeed)
                lastCorrectionAtMs = now
                _state.value = baseState.copy(
                    phase = SyncPhase.ADJUSTING_SPEED,
                    status = if (now - lastSeekAtMs < SEEK_COOLDOWN_MS && absDriftMs > SEEK_THRESHOLD_MS) {
                        "Seek cooling down — adjusting speed"
                    } else if (driftMs > 0L) {
                        "AD behind — speeding up"
                    } else {
                        "AD ahead — slowing down"
                    },
                    playbackSpeed = playbackController.getPlaybackSpeed()
                )
            }
        }
    }

    private fun calculatePlaybackSpeed(driftMs: Long): Float {
        val delta = (driftMs / SPEED_ADJUST_DIVISOR_MS)
            .coerceIn(-MAX_SPEED_OFFSET, MAX_SPEED_OFFSET)
        return (1f + delta).coerceIn(MIN_PLAYBACK_SPEED, MAX_PLAYBACK_SPEED)
    }

    companion object {
        const val RECHECK_INTERVAL_MS = 3_000L
        const val SEEK_THRESHOLD_MS = 1_000L
        const val SEEK_COOLDOWN_MS = 9_000L
        const val STABLE_DRIFT_MS = 150L
        const val MIN_CONFIDENCE_FOR_CORRECTION = 0.08f
        private const val SPEED_ADJUST_DIVISOR_MS = 4_000f
        private const val MAX_SPEED_OFFSET = 0.03f
        private const val MIN_PLAYBACK_SPEED = 0.97f
        private const val MAX_PLAYBACK_SPEED = 1.03f
    }
}

