package com.kanzz.editor

import org.junit.Assert.assertEquals
import org.junit.Test

class CupcakeExoPlayerMasterClockTest {
    @Test
    fun returnsMappedTimelinePositionOnlyWhilePlayingAndReady() {
        var playing = true
        var ready = true
        var position = 12_345L
        val clock = CupcakeExoPlayerMasterClock({ playing }, { ready }, { position })
        assertEquals(12_345L, clock.positionMs())
        ready = false
        assertEquals(null, clock.positionMs())
        ready = true
        playing = false
        assertEquals(null, clock.positionMs())
        playing = true
        position = -1L
        assertEquals(null, clock.positionMs())
    }

    @Test
    fun safelyReturnsUnavailableWhenPlayerStateReadFails() {
        val clock = CupcakeExoPlayerMasterClock(
            isPlaying = { error("player released") },
            isReady = { true },
            timelinePositionMs = { 0L }
        )
        assertEquals(null, clock.positionMs())
    }
}
