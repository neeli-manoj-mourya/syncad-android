package com.example.syncad.data.fingerprint

import kotlin.math.sqrt

/**
 * Extracts spectral peaks and generates combinatorial fingerprint hashes.
 *
 * Algorithm — "constellation map" (Shazam-like)
 * ───────────────────────────────────────────────
 *  1. Silence gate    — frames below [SILENCE_RMS_THRESHOLD] are skipped.
 *  2. Peak extraction — the strongest FFT bin in each of 6 log-spaced frequency
 *                       bands is selected as a "constellation point".
 *  3. Hash generation — for every anchor peak, pair it with every peak in a
 *                       look-ahead target zone (DT_MIN .. DT_MAX frames ahead)
 *                       and encode the triplet (anchorBin, partnerBin, Δt) as
 *                       a compact 24-bit integer.
 *
 * Noise / echo / distortion tolerance
 * ─────────────────────────────────────
 *  • Cinema crowd noise: dominant spectral peaks survive even at modest SNR.
 *  • Room echo: reverb shifts energy but the original peaks remain strong.
 *  • Speaker distortion: harmonic structure ≠ amplitude — hashes only encode
 *    frequency and time, never magnitude, so level changes don't matter.
 *  • Microphone placement: spectral ratios are preserved across distances.
 *
 * Frequency bands at 16 kHz / FFT_SIZE = 1024  (1 bin ≈ 15.6 Hz)
 * ────────────────────────────────────────────
 *  Band  0:  bins   2– 10  (  31– 156 Hz) — sub-bass   (skip DC bin 0)
 *  Band  1:  bins  10– 20  ( 156– 312 Hz) — bass
 *  Band  2:  bins  20– 50  ( 312– 781 Hz) — low-mid
 *  Band  3:  bins  50–120  ( 781–1875 Hz) — mid (speech fundamental)
 *  Band  4:  bins 120–250  (1875–3906 Hz) — upper-mid (speech harmonics)
 *  Band  5:  bins 250–513  (3906–8000 Hz) — treble / brilliance
 *
 * Hash bit layout:  [ anchorBin : 9 ] [ partnerBin : 9 ] [ Δt : 6 ]  = 24 bits in Int
 */
internal object FingerprintGenerator {

    // ── Frequency band boundaries (bin indices) ─────────────────────────
    private val BAND_BOUNDARIES = intArrayOf(
        2, 10, 20, 50, 120, 250,
        SpectrogramBuilder.FFT_SIZE / 2 + 1   // = 513 — inclusive upper edge of band 5
    )
    private val NUM_BANDS = BAND_BOUNDARIES.size - 1   // = 6

    // ── Look-ahead target zone ───────────────────────────────────────────
    // At 32 ms/frame: zone = [32 ms … 160 ms] ahead of anchor.
    private const val DT_MIN = 1
    private const val DT_MAX = 5

    // ── Hash encoding ────────────────────────────────────────────────────
    private const val BIN_BITS = 9                        // 2^9 = 512 bins
    private const val DT_BITS  = 6                        // 2^6 = 64 Δt values
    private const val BIN_MASK = (1 shl BIN_BITS) - 1    // 0x1FF
    private const val DT_MASK  = (1 shl DT_BITS)  - 1    // 0x03F

    // ── Silence gate ─────────────────────────────────────────────────────
    private const val SILENCE_RMS_THRESHOLD = 0.005f

    // -------------------------------------------------------------------
    // Public API
    // -------------------------------------------------------------------

    /**
     * Generate all combinatorial hashes for [frames].
     */
    fun generate(frames: List<SpectrogramBuilder.SpectralFrame>): List<FingerprintHash> {
        if (frames.isEmpty()) return emptyList()

        val maxFrameIdx = frames.last().frameIndex
        val peaksByFrame: Array<List<FreqPeak>?> = arrayOfNulls(maxFrameIdx + 1)

        // Extract peaks for every non-silent frame
        for (frame in frames) {
            if (frame.magnitudes.rms() >= SILENCE_RMS_THRESHOLD) {
                peaksByFrame[frame.frameIndex] = extractPeaks(frame)
            }
        }

        // Generate combinatorial hashes
        val estCapacity = frames.size * NUM_BANDS * DT_MAX * NUM_BANDS
        val hashes = ArrayList<FingerprintHash>(estCapacity)

        for (frame in frames) {
            val anchors = peaksByFrame[frame.frameIndex] ?: continue
            for (anchor in anchors) {
                for (dt in DT_MIN..DT_MAX) {
                    val partnerIdx = frame.frameIndex + dt
                    if (partnerIdx > maxFrameIdx) break
                    val partners = peaksByFrame[partnerIdx] ?: continue
                    for (partner in partners) {
                        val hash =
                            ((anchor.binIndex and BIN_MASK) shl (BIN_BITS + DT_BITS)) or
                            ((partner.binIndex and BIN_MASK) shl DT_BITS) or
                            (dt and DT_MASK)
                        hashes.add(FingerprintHash(hash = hash, anchorTimeMs = anchor.timeMs))
                    }
                }
            }
        }

        return hashes
    }

    /**
     * Convenience: build spectrogram frames then generate hashes.
     *
     * @param pcm16     Mono PCM-16 samples.
     * @param sampleRate Sample rate in Hz.
     * @param offsetMs  Absolute time of the first sample (ms) — used to produce
     *                  correct [FingerprintHash.anchorTimeMs] values when indexing
     *                  multi-chunk streams.
     */
    fun generateFromPcm(
        pcm16: ShortArray,
        sampleRate: Int,
        offsetMs: Long = 0L
    ): List<FingerprintHash> {
        val frames = SpectrogramBuilder.buildFrames(pcm16, sampleRate, offsetMs)
        return generate(frames)
    }

    // -------------------------------------------------------------------
    // Private helpers
    // -------------------------------------------------------------------

    /** Select the dominant (highest-magnitude) bin in each frequency band. */
    private fun extractPeaks(frame: SpectrogramBuilder.SpectralFrame): List<FreqPeak> {
        val peaks = ArrayList<FreqPeak>(NUM_BANDS)
        for (b in 0 until NUM_BANDS) {
            val lo = BAND_BOUNDARIES[b]
            val hi = BAND_BOUNDARIES[b + 1]
            var maxMag = 0f
            var maxBin = lo
            for (bin in lo until hi) {
                if (frame.magnitudes[bin] > maxMag) {
                    maxMag = frame.magnitudes[bin]
                    maxBin = bin
                }
            }
            peaks.add(FreqPeak(maxBin, frame.timeMs, maxMag))
        }
        return peaks
    }

    private data class FreqPeak(val binIndex: Int, val timeMs: Long, val magnitude: Float)

    private fun FloatArray.rms(): Float {
        var sum = 0.0
        for (v in this) sum += v.toDouble() * v
        return sqrt(sum / size).toFloat()
    }
}

