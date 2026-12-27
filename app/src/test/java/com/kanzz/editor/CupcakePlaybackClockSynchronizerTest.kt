package com.kanzz.editor

import org.junit.Assert.assertEquals
import org.junit.Test

class CupcakePlaybackClockSynchronizerTest {
    @Test
    fun smallDriftContinuesWithoutTouchingPlaybackPosition() {
        val sync = CupcakePlaybackClockSynchronizer()
        val sample = sync.evaluate(1_040L, 1_000L)
        assertEquals(CupcakePlaybackClockSynchronizer.Action.CONTINUE, sample.action)
        assertEquals(40L, sample.driftMs)
    }

    @Test
    fun moderateDriftRequestsReanchor() {
        val sync = CupcakePlaybackClockSynchronizer()
        val sample = sync.evaluate(1_080L, 1_000L)
        assertEquals(CupcakePlaybackClockSynchronizer.Action.REANCHOR, sample.action)
        assertEquals("VIDEO_BEHIND_AUDIO", sample.reason)
    }

    @Test
    fun twoConsecutiveHardDriftsTriggerFallback() {
        val sync = CupcakePlaybackClockSynchronizer()
        assertEquals(
            CupcakePlaybackClockSynchronizer.Action.REANCHOR,
            sync.evaluate(1_150L, 1_000L).action
        )
        assertEquals(
            CupcakePlaybackClockSynchronizer.Action.FALLBACK,
            sync.evaluate(1_160L, 1_000L).action
        )
    }

    @Test
    fun extremeDriftTriggersImmediateFallback() {
        val sample = CupcakePlaybackClockSynchronizer().evaluate(1_300L, 1_000L)
        assertEquals(CupcakePlaybackClockSynchronizer.Action.FALLBACK, sample.action)
    }

    @Test
    fun unavailableAudioClockTriggersFallback() {
        val sample = CupcakePlaybackClockSynchronizer().evaluate(null, 1_000L)
        assertEquals(CupcakePlaybackClockSynchronizer.Action.FALLBACK, sample.action)
        assertEquals("AUDIO_CLOCK_UNAVAILABLE", sample.reason)
    }

    @Test
    fun goodSampleResetsHardDriftCounter() {
        val sync = CupcakePlaybackClockSynchronizer()
        sync.evaluate(1_150L, 1_000L)
        sync.evaluate(1_040L, 1_000L)
        assertEquals(
            CupcakePlaybackClockSynchronizer.Action.REANCHOR,
            sync.evaluate(1_150L, 1_000L).action
        )
    }
}
