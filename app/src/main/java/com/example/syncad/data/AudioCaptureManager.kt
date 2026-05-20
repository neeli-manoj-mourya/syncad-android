package com.example.syncad.data

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

// ---------------------------------------------------------------------------
// Audio chunk — emitted every CHUNK_DURATION_MS milliseconds
// ---------------------------------------------------------------------------

data class AudioChunk(
    /** Raw PCM-16 samples captured at [sampleRateHz] */
    val pcm16: ShortArray,
    val sampleRateHz: Int,
    /** Wall-clock capture time for synchronisation reference */
    val capturedAtMs: Long
) {
    // ShortArray is not compared structurally by default — override for correctness.
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is AudioChunk) return false
        return sampleRateHz == other.sampleRateHz &&
            capturedAtMs == other.capturedAtMs &&
            pcm16.contentEquals(other.pcm16)
    }

    override fun hashCode(): Int {
        var result = pcm16.contentHashCode()
        result = 31 * result + sampleRateHz
        result = 31 * result + capturedAtMs.hashCode()
        return result
    }
}

// ---------------------------------------------------------------------------
// Capture state
// ---------------------------------------------------------------------------

enum class CaptureState { IDLE, STARTING, CAPTURING, PERMISSION_DENIED, ERROR, STOPPED }

// ---------------------------------------------------------------------------
// AudioCaptureManager
//
// Continuously records microphone audio at 16 kHz / mono / PCM-16 using the
// Android AudioRecord API.
//
// Theatre environment notes
// ──────────────────────────
// Cinema playback reaches the microphone after room reflections, limiting the
// clean audio range.  To preserve the full acoustic signature needed for audio
// fingerprinting:
//
//   • AudioSource.UNPROCESSED (API 24+) — raw ADC output without any OS EQ,
//     NR, or compression.  Falls back to VOICE_RECOGNITION which at least
//     disables AGC and most noise-reduction passes.
//   • AutomaticGainControl DISABLED — AGC normalises amplitude, destroying the
//     relative level relationships that fingerprint algorithms rely on.
//   • NoiseSuppressor DISABLED — suppressor removes low-frequency content that
//     overlaps with the film audio we are trying to identify.
//   • AcousticEchoCanceler NOT applied — there is no speaker-to-mic echo path
//     in a cinema context.
//
// Performance notes
// ──────────────────
//   • Hardware read buffer = 4 × minBufferSize to stay ahead of the OS.
//   • Internal read slice = minBufferSize to burn CPU as infrequently as needed.
//   • 2-second chunks (32 000 samples) are accumulated without copying on every
//     read; a single copyOf() happens only when a chunk is complete.
//   • SharedFlow with DROP_OLDEST policy guarantees the consumer always sees
//     the freshest audio if it falls behind.
// ---------------------------------------------------------------------------

class AudioCaptureManager {

    // ---- Coroutine scope --------------------------------------------------

    private val captureScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var captureJob: Job? = null

    // ---- Public state flows -----------------------------------------------

    private val _captureState = MutableStateFlow(CaptureState.IDLE)
    val captureState: StateFlow<CaptureState> = _captureState.asStateFlow()

    /**
     * Hot SharedFlow of [AudioChunk] objects.
     * Capacity of 4 chunks (~8 s of audio) absorbs brief consumer slowdowns.
     * Oldest chunks are dropped when the buffer is full so the consumer always
     * sees fresh audio — critical for real-time sync.
     */
    private val _audioChunks = MutableSharedFlow<AudioChunk>(
        replay = 0,
        extraBufferCapacity = 4,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    val audioChunks: SharedFlow<AudioChunk> = _audioChunks.asSharedFlow()

    // ---- Public API -------------------------------------------------------

    /**
     * Start continuous capture.
     * [onChunk] is an optional callback alternative to collecting [audioChunks].
     * Both the flow and the callback are fired for every completed chunk.
     * Safe to call repeatedly — a second call while already capturing is a no-op.
     */
    fun startCapture(onChunk: (AudioChunk) -> Unit = {}) {
        if (captureJob?.isActive == true) return

        captureJob = captureScope.launch {
            _captureState.value = CaptureState.STARTING

            val minBufferSize = AudioRecord.getMinBufferSize(
                SAMPLE_RATE,
                CHANNEL_CONFIG,
                ENCODING
            )
            if (minBufferSize <= AudioRecord.ERROR) {
                _captureState.value = CaptureState.ERROR
                return@launch
            }

            // Hardware buffer: large enough to absorb scheduling jitter
            val hwBufferSize = maxOf(
                minBufferSize * 4,
                SAMPLES_PER_CHUNK * BYTES_PER_SAMPLE * 2
            )

            val audioRecord = createAudioRecord(hwBufferSize)
                ?: run {
                    _captureState.value = CaptureState.ERROR
                    return@launch
                }

            applyTheatreOptimizations(audioRecord.audioSessionId)

            try {
                audioRecord.startRecording()

                if (audioRecord.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                    _captureState.value = CaptureState.ERROR
                    audioRecord.release()
                    return@launch
                }

                _captureState.value = CaptureState.CAPTURING

                // Small read slice — keeps latency low; not tied to chunk size
                val readSlice = ShortArray(minBufferSize / BYTES_PER_SAMPLE)
                // Accumulation buffer — filled until exactly SAMPLES_PER_CHUNK samples
                val chunkAccumulator = ShortArray(SAMPLES_PER_CHUNK)
                var accumulatorOffset = 0

                while (isActive) {
                    val samplesRead = audioRecord.read(readSlice, 0, readSlice.size)

                    when {
                        samplesRead > 0 -> {
                            var inputCursor = 0
                            while (inputCursor < samplesRead) {
                                val space = SAMPLES_PER_CHUNK - accumulatorOffset
                                val toCopy = minOf(samplesRead - inputCursor, space)

                                System.arraycopy(
                                    readSlice, inputCursor,
                                    chunkAccumulator, accumulatorOffset,
                                    toCopy
                                )
                                accumulatorOffset += toCopy
                                inputCursor += toCopy

                                if (accumulatorOffset >= SAMPLES_PER_CHUNK) {
                                    val chunk = AudioChunk(
                                        pcm16 = chunkAccumulator.copyOf(),
                                        sampleRateHz = SAMPLE_RATE,
                                        capturedAtMs = System.currentTimeMillis()
                                    )
                                    _audioChunks.tryEmit(chunk)
                                    onChunk(chunk)
                                    accumulatorOffset = 0
                                }
                            }
                        }

                        samplesRead == AudioRecord.ERROR_INVALID_OPERATION -> {
                            _captureState.value = CaptureState.ERROR
                            break
                        }

                        samplesRead == AudioRecord.ERROR_BAD_VALUE -> {
                            _captureState.value = CaptureState.ERROR
                            break
                        }
                        // ERROR (-1) or 0 — transient; keep going
                    }
                }

            } catch (_: SecurityException) {
                _captureState.value = CaptureState.PERMISSION_DENIED
            } catch (_: Exception) {
                _captureState.value = CaptureState.ERROR
            } finally {
                runCatching { audioRecord.stop() }
                audioRecord.release()
                if (_captureState.value == CaptureState.CAPTURING) {
                    _captureState.value = CaptureState.STOPPED
                }
            }
        }
    }

    /** Stop capture and reset state. */
    fun stopCapture() {
        captureJob?.cancel()
        captureJob = null
        _captureState.value = CaptureState.STOPPED
    }

    /** Release all resources.  Call from ViewModel.onCleared(). */
    fun release() {
        stopCapture()
        captureScope.cancel()
    }

    // ---- Private helpers --------------------------------------------------

    /**
     * Try to create an [AudioRecord] with [MediaRecorder.AudioSource.UNPROCESSED]
     * (raw ADC output, ideal for fingerprinting).  Falls back to
     * [MediaRecorder.AudioSource.VOICE_RECOGNITION] if UNPROCESSED is not
     * available on the device.  Returns null if neither succeeds.
     *
     * Permission is verified at the [startCapture] call site; any
     * [SecurityException] propagates up and is caught there.
     */
    @SuppressLint("MissingPermission")
    private fun createAudioRecord(hwBufferSize: Int): AudioRecord? {
        val sources = intArrayOf(
            MediaRecorder.AudioSource.UNPROCESSED,      // API 24+ raw ADC
            MediaRecorder.AudioSource.VOICE_RECOGNITION // Disables AGC + most NR
        )
        for (source in sources) {
            try {
                val record = AudioRecord(source, SAMPLE_RATE, CHANNEL_CONFIG, ENCODING, hwBufferSize)
                if (record.state == AudioRecord.STATE_INITIALIZED) {
                    return record
                }
                record.release()
            } catch (_: Exception) {
                // try next source
            }
        }
        return null
    }

    /**
     * Disable audio effects that distort the raw acoustic signal.
     *
     * AGC is disabled because it normalises amplitude across time, destroying
     * the level envelope that fingerprint algorithms need.
     * NoiseSuppressor is disabled because removing low-frequency content degrades
     * fingerprint accuracy in the cinema frequency range (100 Hz – 8 kHz).
     */
    private fun applyTheatreOptimizations(audioSessionId: Int) {
        if (AutomaticGainControl.isAvailable()) {
            runCatching {
                AutomaticGainControl.create(audioSessionId)?.apply {
                    enabled = false
                    release()
                }
            }
        }
        if (NoiseSuppressor.isAvailable()) {
            runCatching {
                NoiseSuppressor.create(audioSessionId)?.apply {
                    enabled = false
                    release()
                }
            }
        }
        // AcousticEchoCanceler is intentionally NOT applied — there is no echo
        // path in a cinema environment and attaching it can cause undefined
        // behaviour on some devices.
    }

    // ---- Constants --------------------------------------------------------

    companion object {
        /** Target sample rate; 16 kHz is sufficient for speech/music fingerprinting. */
        const val SAMPLE_RATE = 16_000

        /** Duration of each emitted chunk in milliseconds. */
        const val CHUNK_DURATION_MS = 2_000

        private const val CHANNEL_CONFIG = AudioFormat.CHANNEL_IN_MONO
        private const val ENCODING = AudioFormat.ENCODING_PCM_16BIT
        private const val BYTES_PER_SAMPLE = 2   // PCM-16 = 2 bytes / sample

        /** Number of samples in one 2-second chunk: 16 000 × 2 = 32 000. */
        val SAMPLES_PER_CHUNK: Int = SAMPLE_RATE * (CHUNK_DURATION_MS / 1000)
    }
}

