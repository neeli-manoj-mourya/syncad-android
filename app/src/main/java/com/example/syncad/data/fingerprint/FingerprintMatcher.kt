package com.example.syncad.data.fingerprint

/**
 * Matches live [FingerprintHash] objects against a pre-built [FingerprintRepository]
 * using a time-offset alignment histogram — identical in principle to Shazam's core.
 *
 * Theory
 * ──────
 * If a live audio chunk starting at movie time T produces live hash H at
 * local timestamp t_live, and the reference index maps H to reference
 * timestamp t_ref, then:
 *
 *   offset = t_ref − t_live  ≈  T  (the "alignment offset")
 *
 * All genuine hash matches from the same playback position will cluster at
 * the same offset T.  Spurious matches scatter randomly.
 * Binning offsets into a histogram and finding the mode gives T.
 *
 * Noise tolerance
 * ───────────────
 *  • Only a fraction of live hashes need to match (typical ≥ 10 %).
 *  • [BIN_WIDTH_MS] absorbs Bluetooth latency, clock drift, and small
 *    quantisation errors from the 32 ms frame hop.
 *  • [MIN_ALIGNED_HASHES] (≥ 5) prevents false positives from crowd noise
 *    that happens to share a few common spectral peaks.
 *
 * Return semantics
 * ────────────────
 *  confidence = peakCount / totalHits  (0.0 – 1.0)
 *  ≥ 0.05  →  weak / possibly valid in noisy cinemas
 *  ≥ 0.15  →  confident match
 *  ≥ 0.30  →  very confident
 */
internal class FingerprintMatcher {

    /**
     * @param liveHashes  Hashes generated from ~2 s of live microphone audio.
     * @param repository  Pre-built reference index.
     * @return            Best alignment candidate, or null if no credible match found.
     */
    fun match(
        liveHashes: List<FingerprintHash>,
        repository: FingerprintRepository
    ): FingerprintMatchCandidate? {
        if (!repository.isReady || liveHashes.isEmpty()) return null

        // offset histogram: quantised bucket → hit count
        val histogram = HashMap<Long, Int>(512)
        var totalHits = 0

        for (live in liveHashes) {
            repository.forEachTimestamp(live.hash) { refTimeMs ->
                val rawOffset = refTimeMs - live.anchorTimeMs
                val bucket = quantise(rawOffset)
                histogram[bucket] = (histogram[bucket] ?: 0) + 1
                totalHits++
            }
        }

        if (histogram.isEmpty()) return null

        val (bestBucket, peakCount) = histogram.maxByOrNull { it.value } ?: return null
        if (peakCount < MIN_ALIGNED_HASHES) return null

        val confidence = if (totalHits > 0) peakCount.toFloat() / totalHits else 0f

        return FingerprintMatchCandidate(
            matchedTimestampMs = bestBucket.coerceAtLeast(0L),
            confidence = confidence,
            alignedHashes = peakCount,
            totalLookupHits = totalHits
        )
    }

    private fun quantise(offsetMs: Long): Long =
        (offsetMs / BIN_WIDTH_MS) * BIN_WIDTH_MS

    companion object {
        /** Offsets within ±25 ms are treated as the same alignment. */
        private const val BIN_WIDTH_MS = 50L

        /** Minimum peak count to accept a match (guards against noise false-positives). */
        private const val MIN_ALIGNED_HASHES = 5
    }
}

