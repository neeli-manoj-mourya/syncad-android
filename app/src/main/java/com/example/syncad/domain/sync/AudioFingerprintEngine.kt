package com.example.syncad.domain.sync

data class FingerprintMatchResult(
    val confidence: Float,
    val matchedTimestampMs: Long
)

interface AudioFingerprintEngine {
    suspend fun matchPcmFrame(
        pcm16: ShortArray,
        sampleRateHz: Int
    ): FingerprintMatchResult?
}

