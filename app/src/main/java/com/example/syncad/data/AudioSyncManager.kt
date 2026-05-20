package com.example.syncad.data

import androidx.annotation.VisibleForTesting
import com.example.syncad.domain.sync.AudioFingerprintEngine
import com.example.syncad.domain.sync.SyncEngine
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlin.math.abs

// ---------------------------------------------------------------------------
// AudioSyncManager
//
// Consumes AudioChunk objects emitted by AudioCaptureManager and runs the
// fingerprint-matching pipeline to determine the current movie timestamp.
//
// This class no longer owns an AudioRecord — capture is fully delegated to
// AudioCaptureManager, which handles audio focus, device fallback, and all
// theatre-environment optimisations.
// ---------------------------------------------------------------------------

class AudioSyncManager(
    private val captureManager: AudioCaptureManager,
    private val fingerprintEngine: AudioFingerprintEngine? = null,
    private val syncEngine: SyncEngine,
    @VisibleForTesting internal val dispatcher: CoroutineDispatcher = Dispatchers.Default
) {
    private val syncScope = CoroutineScope(SupervisorJob() + dispatcher)

    private val _status = MutableStateFlow("Idle")
    val status: StateFlow<String> = _status.asStateFlow()

    private var syncJob: Job? = null

    /**
     * Start listening for audio chunks and running the fingerprint pipeline.
     *
     */
    fun startSync() {
        if (syncJob?.isActive == true) return

        captureManager.startCapture()
        syncEngine.start()

        syncJob = syncScope.launch {
            _status.value = "Sync started — waiting for audio chunks…"

            captureManager.audioChunks.collect { chunk ->
                processChunk(chunk)
            }
        }
    }

    /** Stop the fingerprint pipeline and audio capture. */
    fun stopSync() {
        syncJob?.cancel()
        syncJob = null
        captureManager.stopCapture()
        syncEngine.stop()
        _status.value = "Stopped"
    }

    fun release() {
        stopSync()
        syncScope.cancel()
    }

    // ---- Chunk processing -------------------------------------------------

    private suspend fun processChunk(
        chunk: AudioChunk
    ) {
        val captureState = captureManager.captureState.value
        if (captureState == CaptureState.PERMISSION_DENIED) {
            _status.value = "Sync unavailable: microphone permission denied"
            return
        }
        if (captureState == CaptureState.ERROR) {
            _status.value = "Sync unavailable: audio capture error"
            return
        }

        // ── Optional fingerprint match ──────────────────────────────────────
        val match = fingerprintEngine?.matchPcmFrame(
            pcm16 = chunk.pcm16,
            sampleRateHz = chunk.sampleRateHz
        )

        if (match != null) {
            syncEngine.onMatchedTimestamp(
                matchedMovieTimestampMs = match.matchedTimestampMs,
                confidenceScore = match.confidence
            )
            _status.value = syncEngine.state.value.status
            return
        }

        // ── Fallback: report amplitude and current playback timestamp ───────
        var amplitudeSum = 0L
        val samples = chunk.pcm16
        for (sample in samples) {
            amplitudeSum += abs(sample.toInt())
        }
        val avgAmplitude = if (samples.isNotEmpty()) {
            (amplitudeSum / samples.size).toInt()
        } else {
            0
        }

        syncEngine.onNoMatch()
        val currentTimestamp = syncEngine.state.value.currentAdPlaybackTimestampMs.toTimestamp()
        _status.value = "Listening  amp=$avgAmplitude  pos=$currentTimestamp"
    }
}

// ---- Extension ------------------------------------------------------------

private fun Long.toTimestamp(): String {
    val s = (this / 1000).coerceAtLeast(0)
    return "%02d:%02d".format(s / 60, s % 60)
}
