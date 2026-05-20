package com.example.syncad.data.fingerprint

/**
 * A single combinatorial fingerprint hash.
 *
 * Bit layout (24 bits packed into Int):
 *   bits 23-15 — anchorBin   (9 bits, range 0-511)
 *   bits 14-6  — partnerBin  (9 bits, range 0-511)
 *   bits  5-0  — deltaFrames (6 bits, range 1-63)
 */
data class FingerprintHash(
    val hash: Int,
    /** Timestamp of the anchor peak in the audio source (ms). */
    val anchorTimeMs: Long
)

/** Internal match result from [FingerprintMatcher]. */
internal data class FingerprintMatchCandidate(
    val matchedTimestampMs: Long,
    val confidence: Float,
    val alignedHashes: Int,
    val totalLookupHits: Int
)

