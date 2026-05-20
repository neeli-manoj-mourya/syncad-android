package com.example.syncad.data

import com.example.syncad.data.fingerprint.AudioDecoder
import com.example.syncad.data.fingerprint.FingerprintGenerator
import com.example.syncad.data.fingerprint.FingerprintMatcher
import com.example.syncad.data.fingerprint.FingerprintRepository
import com.example.syncad.domain.sync.AudioFingerprintEngine
import com.example.syncad.domain.sync.FingerprintMatchResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * Top-level audio fingerprint manager.
 *
 * Responsibilities
 * ─────────────────
 *  1. [buildIndexFromFile]   — decodes a local audio file with [AudioDecoder],
 *                              generates Shazam-like hashes with [FingerprintGenerator],
 *                              and persists them in [FingerprintRepository].
 *  2. [matchPcmFrame]        — implements [AudioFingerprintEngine]; generates live
 *                              hashes from a PCM chunk and matches them against the
 *                              index using [FingerprintMatcher] to return the best
 *                              movie timestamp estimate.
 *
 * Architecture
 * ─────────────
 *  AudioFingerprintManager         (orchestrator — this class)
 *    ├─ AudioDecoder               data/fingerprint/AudioDecoder.kt
 *    │     MediaExtractor + MediaCodec → mono PCM-16 + downsample
 *    ├─ FingerprintGenerator       data/fingerprint/FingerprintGenerator.kt
 *    │     SpectrogramBuilder (Hann window + FFT) → peaks → hashes
 *    ├─ FingerprintRepository      data/fingerprint/FingerprintRepository.kt
 *    │     Sorted LongArray index (8 bytes/entry, O(log n) lookup)
 *    └─ FingerprintMatcher         data/fingerprint/FingerprintMatcher.kt
 *          Time-offset histogram alignment → confidence score
 *
 * Noise tolerance
 * ────────────────
 *  The algorithm is designed for noisy theatre environments:
 *   • Only frequency-domain peaks are hashed — amplitude is never encoded.
 *   • Hash pairs span short time windows — local temporal structure survives echo.
 *   • Histogram alignment tolerates ±25 ms jitter (Bluetooth, crowd noise).
 *   • MIN_ALIGNED_HASHES guard prevents false-positive matches from silence/noise.
 */
class AudioFingerprintManager : AudioFingerprintEngine {

    // ── Internal components ─────────────────────────────────────────────
    private val repository = FingerprintRepository()
    private val matcher    = FingerprintMatcher()

    // ── Index build state ───────────────────────────────────────────────
    enum class IndexState { UNINITIALIZED, BUILDING, READY, ERROR }

    private val _indexState = MutableStateFlow(IndexState.UNINITIALIZED)
    val indexState: StateFlow<IndexState> = _indexState.asStateFlow()

    // Lightweight cache for repeated match calls with identical chunks.
    private var lastChunkSignature = 0
    private var lastChunkSampleRate = 0
    private var lastChunkMatch: FingerprintMatchResult? = null

    val isReady: Boolean get() = repository.isReady

    /** Number of fingerprint hashes stored in the current index. */
    val indexedHashCount: Int get() = repository.entryCount

    // -------------------------------------------------------------------
    // Index construction
    // -------------------------------------------------------------------

    /**
     * Build the reference fingerprint index from a local audio file.
     *
     * The file is decoded in streaming 30-second chunks so heap usage is
     * proportional to the chunk size, not the full file length.
     *
     * Call this once after downloading the original movie audio asset.
     * Safe to call again to rebuild the index from a different file.
     *
     * @param absolutePath  Absolute local path to the audio file (MP3, AAC, …).
     */
    suspend fun buildIndexFromFile(absolutePath: String) =
        withContext(Dispatchers.Default) {
            _indexState.value = IndexState.BUILDING
            repository.clear()

            val sourceFile = File(absolutePath)
            val cacheKey = buildCacheKey(sourceFile)
            val cachedIndex = INDEX_CACHE[cacheKey]
            if (cachedIndex != null) {
                repository.restoreSortedIndex(cachedIndex)
                _indexState.value = IndexState.READY
                return@withContext
            }

            runCatching {
                AudioDecoder.decodeAndStream(
                    absolutePath = absolutePath,
                    targetSampleRate = TARGET_SAMPLE_RATE
                ) { pcm16, chunkOffsetMs ->
                    val hashes = FingerprintGenerator.generateFromPcm(
                        pcm16       = pcm16,
                        sampleRate  = TARGET_SAMPLE_RATE,
                        offsetMs    = chunkOffsetMs
                    )
                    repository.add(hashes)
                }
                repository.finalizeAndSort()
                INDEX_CACHE[cacheKey] = repository.snapshotSortedIndex()
                _indexState.value = IndexState.READY
            }.onFailure {
                _indexState.value = IndexState.ERROR
            }
        }

    /**
     * Build the index directly from a pre-decoded PCM array.
     * Useful for testing or when the caller already has the decoded audio.
     *
     * @param pcm16      Mono PCM-16 samples.
     * @param sampleRate Sample rate of [pcm16] in Hz.
     * @param offsetMs   Absolute time of the first sample (ms).
     */
    suspend fun buildIndexFromPcm(
        pcm16: ShortArray,
        sampleRate: Int = TARGET_SAMPLE_RATE,
        offsetMs: Long = 0L
    ) = withContext(Dispatchers.Default) {
        _indexState.value = IndexState.BUILDING
        repository.clear()
        val hashes = FingerprintGenerator.generateFromPcm(pcm16, sampleRate, offsetMs)
        repository.add(hashes)
        repository.finalizeAndSort()
        _indexState.value = IndexState.READY
    }

    // -------------------------------------------------------------------
    // AudioFingerprintEngine implementation
    // -------------------------------------------------------------------

    /**
     * Match a live 2-second PCM chunk against the reference index.
     *
     * Returns null when:
     *  • The index has not been built yet.
     *  • The chunk is silent or too short to generate meaningful hashes.
     *  • No credible alignment is found (confidence below threshold).
     *
     * Expected latency: < 50 ms on a mid-range device for a 2-second chunk.
     *
     * @param pcm16      Raw PCM-16 mono samples from the microphone.
     * @param sampleRateHz  Sample rate in Hz — should match [TARGET_SAMPLE_RATE].
     */
    override suspend fun matchPcmFrame(
        pcm16: ShortArray,
        sampleRateHz: Int
    ): FingerprintMatchResult? = withContext(Dispatchers.Default) {
        if (!repository.isReady) return@withContext null

        val signature = chunkSignature(pcm16)
        if (signature == lastChunkSignature && sampleRateHz == lastChunkSampleRate) {
            return@withContext lastChunkMatch
        }

        val liveHashes = FingerprintGenerator.generateFromPcm(
            pcm16      = pcm16,
            sampleRate = sampleRateHz,
            offsetMs   = 0L
        )
        if (liveHashes.isEmpty()) {
            lastChunkSignature = signature
            lastChunkSampleRate = sampleRateHz
            lastChunkMatch = null
            return@withContext null
        }

        val candidate = matcher.match(liveHashes, repository)
        if (candidate == null) {
            lastChunkSignature = signature
            lastChunkSampleRate = sampleRateHz
            lastChunkMatch = null
            return@withContext null
        }

        val match = FingerprintMatchResult(
            confidence         = candidate.confidence,
            matchedTimestampMs = candidate.matchedTimestampMs
        )

        lastChunkSignature = signature
        lastChunkSampleRate = sampleRateHz
        lastChunkMatch = match
        match
    }

    private fun buildCacheKey(sourceFile: File): String {
        return buildString {
            append(sourceFile.absolutePath)
            append('|')
            append(sourceFile.length())
            append('|')
            append(sourceFile.lastModified())
        }
    }

    private fun chunkSignature(pcm16: ShortArray): Int {
        if (pcm16.isEmpty()) return 0
        val size = pcm16.size
        val quarter = pcm16[size / 4].toInt()
        val middle = pcm16[size / 2].toInt()
        val threeQuarter = pcm16[(size * 3) / 4].toInt()
        val last = pcm16[size - 1].toInt()
        var signature = 17
        signature = signature * 31 + size
        signature = signature * 31 + quarter
        signature = signature * 31 + middle
        signature = signature * 31 + threeQuarter
        signature = signature * 31 + last
        return signature
    }

    companion object {
        /** 16 kHz is sufficient for speech/music fingerprinting and keeps FFT bins small. */
        const val TARGET_SAMPLE_RATE = 16_000

        // In-memory process cache for long-movie index reuse.
        private val INDEX_CACHE = ConcurrentHashMap<String, LongArray>()
    }
}

