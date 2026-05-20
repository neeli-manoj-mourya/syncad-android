package com.example.syncad.domain.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SyncEngineTest {
    @Test
    fun `large drift seeks playback to matched timestamp`() {
        val playback = FakePlaybackController(currentTimestampMs = 1_000L)
        var now = 10_000L
        val engine = SyncEngine(playback) { now }

        engine.start()
        now += SyncEngine.RECHECK_INTERVAL_MS
        engine.onMatchedTimestamp(matchedMovieTimestampMs = 2_600L, confidenceScore = 0.9f)

        assertEquals(2_600L, playback.lastSeekToMs)
        assertEquals(1f, playback.speedValue, 0.0001f)
        assertEquals(SyncPhase.SEEKING, engine.state.value.phase)
        assertEquals(2_600L, engine.state.value.currentMovieTimestampMs)
    }

    @Test
    fun `small drift adjusts playback speed smoothly`() {
        val playback = FakePlaybackController(currentTimestampMs = 5_000L)
        var now = 20_000L
        val engine = SyncEngine(playback) { now }

        engine.start()
        now += SyncEngine.RECHECK_INTERVAL_MS
        engine.onMatchedTimestamp(matchedMovieTimestampMs = 5_600L, confidenceScore = 0.9f)

        assertEquals(-1L, playback.lastSeekToMs)
        assertTrue(playback.speedValue > 1f)
        assertEquals(SyncPhase.ADJUSTING_SPEED, engine.state.value.phase)
    }

    @Test
    fun `sync remains stable when drift is within tolerance`() {
        val playback = FakePlaybackController(currentTimestampMs = 8_000L, speedValue = 1.02f)
        var now = 30_000L
        val engine = SyncEngine(playback) { now }

        engine.start()
        now += SyncEngine.RECHECK_INTERVAL_MS
        engine.onMatchedTimestamp(matchedMovieTimestampMs = 8_100L, confidenceScore = 0.95f)

        assertEquals(1f, playback.speedValue, 0.0001f)
        assertEquals(SyncPhase.STABLE, engine.state.value.phase)
        assertEquals("In sync", engine.state.value.status)
    }

    @Test
    fun `engine respects recheck interval to avoid constant jumping`() {
        val playback = FakePlaybackController(currentTimestampMs = 1_000L)
        var now = 40_000L
        val engine = SyncEngine(playback) { now }

        engine.start()
        now += SyncEngine.RECHECK_INTERVAL_MS
        engine.onMatchedTimestamp(matchedMovieTimestampMs = 2_400L, confidenceScore = 0.9f)
        playback.currentTimestampMs = 1_200L
        playback.lastSeekToMs = -1L

        now += 1_000L
        engine.onMatchedTimestamp(matchedMovieTimestampMs = 2_800L, confidenceScore = 0.9f)

        assertEquals(-1L, playback.lastSeekToMs)
        assertEquals(SyncPhase.MONITORING, engine.state.value.phase)
        assertEquals("Holding sync window", engine.state.value.status)
    }
}

private class FakePlaybackController(
    var currentTimestampMs: Long,
    var speedValue: Float = 1f
) : SyncPlaybackController {
    var lastSeekToMs: Long = -1L

    override fun getCurrentPlaybackTimestampMs(): Long = currentTimestampMs

    override fun getPlaybackSpeed(): Float = speedValue

    override fun seekTo(positionMs: Long) {
        lastSeekToMs = positionMs
        currentTimestampMs = positionMs
    }

    override fun setPlaybackSpeed(speed: Float) {
        speedValue = speed
    }
}

