package com.example.syncad.domain.sync

interface SyncPlaybackController {
    fun getCurrentPlaybackTimestampMs(): Long
    fun getPlaybackSpeed(): Float
    fun seekTo(positionMs: Long)
    fun setPlaybackSpeed(speed: Float)

    fun resetPlaybackSpeed() {
        setPlaybackSpeed(1f)
    }
}

