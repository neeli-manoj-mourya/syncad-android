package com.example.syncad.data.fingerprint

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Builds a magnitude spectrogram from mono PCM audio.
 *
 * Settings
 * ─────────
 *  • FFT_SIZE  = 1024 samples  → ~64 ms window at 16 kHz; frequency resolution ≈ 15.6 Hz/bin
 *  • HOP_SIZE  =  512 samples  → ~32 ms frame step (50 % overlap)
 *  • Output    = magnitude spectrum for bins 0..512 (513 values, DC to Nyquist)
 *
 * Windowing — Hann window (TarsosDSP-equivalent formula)
 * ────────────────────────────────────────────────────────
 * w[i] = 0.5 × (1 − cos(2π·i / (N−1)))
 *
 * Applied to each frame before the FFT to reduce spectral leakage and
 * sharpen peak detection in cinema noise environments.
 * This is identical to TarsosDSP's HannWindow.apply() implementation.
 *
 * TarsosDSP note
 * ──────────────
 * This class mirrors the algorithm from the TarsosDSP library
 * (https://github.com/JorenSix/TarsosDSP, be.tarsos.dsp.util.fft).
 * TarsosDSP is not included as a binary dependency because it has no
 * stable Maven/JitPack release artifact; the Hann window and Cooley-Tukey
 * FFT are re-implemented here for the same correctness guarantee.
 *
 * FFT
 * ───
 * A self-contained iterative Cooley-Tukey DIT (decimation-in-time) algorithm
 * computes the forward DFT:  X[k] = Σ x[n]·e^(−j2π·nk/N).
 */
internal object SpectrogramBuilder {

    const val FFT_SIZE = 1024
    const val HOP_SIZE = 512

    /**
     * Pre-computed Hann window coefficients (identical to TarsosDSP HannWindow):
     *   w[i] = 0.5 × (1 − cos(2π·i / (N−1)))
     */
    private val hannCoefficients = FloatArray(FFT_SIZE) { i ->
        (0.5 * (1.0 - cos(2.0 * PI * i / (FFT_SIZE - 1)))).toFloat()
    }

    data class SpectralFrame(
        val timeMs: Long,
        val frameIndex: Int,
        /** Magnitude values for bins 0..FFT_SIZE/2. Size = FFT_SIZE/2 + 1 = 513 */
        val magnitudes: FloatArray
    )

    // -------------------------------------------------------------------
    // Public API
    // -------------------------------------------------------------------

    /**
     * Segment [pcm16] into overlapping frames and return their magnitude spectra.
     *
     * @param pcm16      Mono PCM-16 samples.
     * @param sampleRate Sample rate of [pcm16] in Hz.
     * @param offsetMs   Wall-clock time of the first sample (for absolute timestamps).
     */
    fun buildFrames(
        pcm16: ShortArray,
        sampleRate: Int,
        offsetMs: Long = 0L
    ): List<SpectralFrame> {
        val floats = FloatArray(pcm16.size) { pcm16[it] / 32768f }
        val frames = ArrayList<SpectralFrame>(floats.size / HOP_SIZE + 1)
        var frameStart = 0
        var frameIndex = 0

        while (frameStart + FFT_SIZE <= floats.size) {
            val re = FloatArray(FFT_SIZE) { i -> floats[frameStart + i] * hannCoefficients[i] }
            val im = FloatArray(FFT_SIZE)

            fft(re, im)

            val numBins = FFT_SIZE / 2 + 1
            val mags = FloatArray(numBins) { k -> sqrt(re[k] * re[k] + im[k] * im[k]) }

            val timeMs = offsetMs + frameStart.toLong() * 1000L / sampleRate
            frames.add(SpectralFrame(timeMs, frameIndex, mags))

            frameStart += HOP_SIZE
            frameIndex++
        }

        return frames
    }


    // -------------------------------------------------------------------
    // Cooley-Tukey iterative DIT FFT
    // -------------------------------------------------------------------

    /**
     * In-place forward FFT.  Both arrays must be length = power of 2.
     * After return: re[k] + j·im[k] = Σ_{n=0}^{N-1} x[n]·e^(−j2π·nk/N)
     */
    internal fun fft(re: FloatArray, im: FloatArray) {
        val n = re.size

        // ── Bit-reversal permutation ──────────────────────────────────
        var j = 0
        for (i in 1 until n) {
            var bit = n ushr 1
            while (j and bit != 0) {
                j = j xor bit
                bit = bit ushr 1
            }
            j = j xor bit
            if (i < j) {
                var t = re[i]; re[i] = re[j]; re[j] = t
                t = im[i]; im[i] = im[j]; im[j] = t
            }
        }

        // ── Butterfly stages ──────────────────────────────────────────
        var len = 2
        while (len <= n) {
            val halfLen = len ushr 1
            val angle = -2.0 * PI / len
            val wBaseRe = cos(angle).toFloat()
            val wBaseIm = sin(angle).toFloat()
            var k = 0
            while (k < n) {
                var curRe = 1f
                var curIm = 0f
                for (p in 0 until halfLen) {
                    val uRe = re[k + p]
                    val uIm = im[k + p]
                    val tRe = curRe * re[k + p + halfLen] - curIm * im[k + p + halfLen]
                    val tIm = curRe * im[k + p + halfLen] + curIm * re[k + p + halfLen]
                    re[k + p] = uRe + tRe
                    im[k + p] = uIm + tIm
                    re[k + p + halfLen] = uRe - tRe
                    im[k + p + halfLen] = uIm - tIm
                    // Advance twiddle factor:  cur *= wBase
                    val nextRe = curRe * wBaseRe - curIm * wBaseIm
                    curIm = curRe * wBaseIm + curIm * wBaseRe
                    curRe = nextRe
                }
                k += len
            }
            len = len shl 1
        }
    }
}

