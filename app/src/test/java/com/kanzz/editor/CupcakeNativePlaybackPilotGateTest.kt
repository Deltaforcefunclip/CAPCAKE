package com.kanzz.editor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CupcakeNativePlaybackPilotGateTest {
    private class FakeHost : CupcakeNativePlaybackPilotGate.Host {
        val events = mutableListOf<String>()
        var scheduledGeneration = -1L
        var scheduledTimeout: CupcakeNativePlaybackPilotGate.Timeout? = null

        override fun requestNativeSurface() { events += "request_surface" }
        override fun startNativeScheduler() { events += "start_scheduler" }
        override fun stopNativeScheduler() { events += "stop_scheduler" }
        override fun revealNativeRenderer() { events += "reveal_native" }
        override fun restoreToExoPlayer(reason: String) { events += "restore:$reason" }
        override fun scheduleTimeout(
            generation: Long,
            timeout: CupcakeNativePlaybackPilotGate.Timeout,
            delayMs: Long
        ) {
            scheduledGeneration = generation
            scheduledTimeout = timeout
            events += "timeout:$timeout:$delayMs"
        }
        override fun cancelTimeout(
            generation: Long,
            timeout: CupcakeNativePlaybackPilotGate.Timeout
        ) {
            events += "cancel:$timeout"
        }
    }

    @Test
    fun waitsForSurfaceAndFirstFrameBeforeRevealingNativeRenderer() {
        val host = FakeHost()
        val gate = CupcakeNativePlaybackPilotGate(host)
        gate.start()
        val generation = gate.generation

        assertEquals(CupcakeNativePlaybackPilotGate.State.WAITING_SURFACE, gate.state)
        assertFalse(host.events.contains("start_scheduler"))
        gate.onSurfaceAttached(generation, true)

        assertEquals(CupcakeNativePlaybackPilotGate.State.WAITING_FIRST_FRAME, gate.state)
        assertTrue(host.events.contains("start_scheduler"))
        assertFalse(host.events.contains("reveal_native"))

        assertTrue(gate.onFramePresented(generation))
        assertEquals(CupcakeNativePlaybackPilotGate.State.ACTIVE, gate.state)
        assertEquals(1, host.events.count { it == "reveal_native" })
        assertTrue(gate.onFramePresented(generation))
        assertEquals(1, host.events.count { it == "reveal_native" })
    }

    @Test
    fun attachFailureRestoresExoPlayerWithoutStartingScheduler() {
        val host = FakeHost()
        val gate = CupcakeNativePlaybackPilotGate(host)
        gate.start()
        gate.onSurfaceAttached(gate.generation, false)

        assertEquals(CupcakeNativePlaybackPilotGate.State.IDLE, gate.state)
        assertFalse(host.events.contains("start_scheduler"))
        assertTrue(host.events.contains("restore:SURFACE_ATTACH_FAILED"))
    }

    @Test
    fun surfaceTimeoutFailsClosedAndIgnoresStaleCallback() {
        val host = FakeHost()
        val gate = CupcakeNativePlaybackPilotGate(host)
        gate.start()
        val staleGeneration = gate.generation
        gate.onTimeout(staleGeneration, CupcakeNativePlaybackPilotGate.Timeout.SURFACE)

        assertEquals(CupcakeNativePlaybackPilotGate.State.IDLE, gate.state)
        assertTrue(host.events.contains("restore:SURFACE_ATTACH_TIMEOUT"))
        gate.onSurfaceAttached(staleGeneration, true)
        assertFalse(host.events.contains("start_scheduler"))
    }

    @Test
    fun firstFrameTimeoutStopsSchedulerAndRestoresExoPlayer() {
        val host = FakeHost()
        val gate = CupcakeNativePlaybackPilotGate(host)
        gate.start()
        val generation = gate.generation
        gate.onSurfaceAttached(generation, true)
        gate.onTimeout(generation, CupcakeNativePlaybackPilotGate.Timeout.FIRST_FRAME)

        assertEquals(CupcakeNativePlaybackPilotGate.State.IDLE, gate.state)
        assertTrue(host.events.contains("stop_scheduler"))
        assertTrue(host.events.contains("restore:FIRST_FRAME_TIMEOUT"))
        assertFalse(host.events.contains("reveal_native"))
    }

    @Test
    fun schedulerFailureAndLifecycleLossReturnOwnershipToExoPlayer() {
        val host = FakeHost()
        val gate = CupcakeNativePlaybackPilotGate(host)
        gate.start()
        val generation = gate.generation
        gate.onSurfaceAttached(generation, true)
        gate.onFramePresented(generation)
        gate.onSchedulerStopped(generation, "AUDIO_CLOCK_UNAVAILABLE")

        assertEquals(CupcakeNativePlaybackPilotGate.State.IDLE, gate.state)
        assertTrue(host.events.contains("restore:AUDIO_CLOCK_UNAVAILABLE"))

        gate.start()
        gate.onLifecycleLost("ACTIVITY_PAUSED")
        assertEquals(CupcakeNativePlaybackPilotGate.State.IDLE, gate.state)
        assertTrue(host.events.contains("restore:ACTIVITY_PAUSED"))
    }

    @Test
    fun callbacksFromPreviousSessionCannotActivateCurrentPilot() {
        val host = FakeHost()
        val gate = CupcakeNativePlaybackPilotGate(host)
        gate.start()
        val oldGeneration = gate.generation
        gate.onLifecycleLost("STOP")
        gate.start()
        val currentGeneration = gate.generation

        gate.onSurfaceAttached(oldGeneration, true)
        assertEquals(CupcakeNativePlaybackPilotGate.State.WAITING_SURFACE, gate.state)
        assertFalse(gate.onFramePresented(oldGeneration))
        gate.onSurfaceAttached(currentGeneration, true)
        assertTrue(gate.onFramePresented(currentGeneration))
    }
}
