package com.kanzz.editor

import com.cupcake.scrubengine.FrameStepResult
import com.cupcake.scrubengine.VideoClipInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CupcakeNativePlaybackSchedulerTest {

    private class FakeDispatcher : CupcakeNativePlaybackScheduler.Dispatcher {
        private data class Entry(val atNs: Long, val task: Runnable)
        private val tasks = mutableListOf<Entry>()
        private var now = 0L

        override fun nowNanos(): Long = now
        override fun postDelayed(task: Runnable, delayMs: Long) {
            remove(task)
            tasks += Entry(now + delayMs.coerceAtLeast(0L) * 1_000_000L, task)
        }
        override fun remove(task: Runnable) {
            tasks.removeAll { it.task === task }
        }
        fun runCurrent() {
            var next = tasks.filter { it.atNs <= now }.minByOrNull { it.atNs } ?: return
            while (true) {
                tasks.remove(next)
                next.task.run()
                next = tasks.filter { it.atNs <= now }.minByOrNull { it.atNs } ?: break
            }
        }
        fun advanceBy(ms: Long) {
            now += ms * 1_000_000L
            runCurrent()
        }
    }

    private class Harness(
        private val dispatcher: FakeDispatcher = FakeDispatcher(),
        private val frameDeltaMs: Long = 40L,
        private val speed: Float = 1f,
        private val boundaryMs: Long = Long.MAX_VALUE,
        private val audioClock: (() -> Long?)? = null
    ) {
        data class Request(
            val positionMs: Long,
            val onInfo: (VideoClipInfo) -> Unit,
            val onComplete: (FrameStepResult) -> Unit
        )

        val requests = mutableListOf<Request>()
        var cancelCount = 0
        val positions = mutableListOf<Long>()
        val stopped = mutableListOf<String>()

        val scheduler = CupcakeNativePlaybackScheduler(
            resolveTarget = { position ->
                if (position >= boundaryMs && boundaryMs == Long.MAX_VALUE) null
                else CupcakeNativePlaybackScheduler.Target(
                    clipId = if (position < boundaryMs) "clip-a" else "clip-b",
                    sourceKey = if (position < boundaryMs) "source-a" else "source-b",
                    speed = speed
                )
            },
            timelinePositionForSource = { clipId, sourceMs ->
                when (clipId) {
                    "clip-a" -> sourceMs
                    "clip-b" -> boundaryMs + (sourceMs - boundaryMs)
                    else -> null
                }
            },
            requestFrame = { position, onInfo, onComplete ->
                requests += Request(position, onInfo, onComplete)
                true
            },
            cancelFrames = { cancelCount++ },
            dispatcher = dispatcher,
            onPosition = { position, _ -> positions += position },
            onStopped = { reason, _ -> stopped += reason },
            audioClockPositionMs = audioClock
        )

        fun start(position: Long = 0L) = scheduler.start(position)
        fun tick() = dispatcher.runCurrent()
        fun advance(ms: Long) = dispatcher.advanceBy(ms)

        fun complete(index: Int, ptsMs: Long) {
            val request = requests[index]
            request.onInfo(
                VideoClipInfo(
                    clipId = if (index == 0) "source-a" else "source-b",
                    durationMs = 10_000L,
                    width = 1920,
                    height = 1080,
                    rotationDeg = 0,
                    fps = 25f,
                    frameDeltaMs = frameDeltaMs
                )
            )
            request.onComplete(
                FrameStepResult(
                    clipId = "source",
                    direction = 3,
                    success = true,
                    renderedPtsMs = ptsMs,
                    decodeMs = 2f,
                    usedFlush = false,
                    isEos = false,
                    framesSkipped = 0
                )
            )
            tick()
        }
    }

    @Test
    fun doesNotOverlapNativeFrameRequests() {
        val h = Harness()
        h.start()
        h.tick()
        h.tick()
        assertEquals(1, h.requests.size)
        h.complete(0, 0L)
        assertEquals(1, h.requests.size)
        h.advance(39L)
        assertEquals(1, h.requests.size)
        h.advance(1L)
        assertEquals(2, h.requests.size)
    }

    @Test
    fun cadenceUsesNativeThirtyFpsFloorAndClipSpeed() {
        val h = Harness(speed = 2f)
        h.start()
        h.tick()
        h.complete(0, 0L)
        h.advance(19L)
        assertEquals(1, h.requests.size)
        h.advance(1L)
        assertEquals(2, h.requests.size)
        assertEquals(20L, h.requests[1].positionMs)
    }

    @Test
    fun cancellationInvalidatesLateWorkerCallback() {
        val h = Harness()
        h.start()
        h.tick()
        val stale = h.requests[0].onComplete
        h.scheduler.pause()
        stale(
            FrameStepResult(
                clipId = "source",
                direction = 3,
                success = true,
                renderedPtsMs = 0L,
                decodeMs = 1f,
                usedFlush = false,
                isEos = false,
                framesSkipped = 0
            )
        )
        h.tick()
        assertFalse(h.scheduler.isRunning())
        assertEquals(1, h.cancelCount)
        assertEquals(1, h.requests.size)
    }

    @Test
    fun clipBoundaryResolvesNextClipWithoutReusingOldClipIdentity() {
        val h = Harness(boundaryMs = 1_000L)
        h.start(980L)
        h.tick()
        h.complete(0, 980L)
        h.advance(40L)
        assertEquals(2, h.requests.size)
        assertEquals(1_020L, h.requests.last().positionMs)
    }


    @Test
    fun audioMasterReanchorsNativeSessionWhenDriftIsModerate() {
        var audioPosition = 80L
        val h = Harness(audioClock = { audioPosition })
        h.start()
        h.tick()
        h.complete(0, 0L)
        assertEquals(80L, h.scheduler.currentPositionMs())
        assertEquals(1, h.cancelCount)
        h.tick()
        assertEquals(2, h.requests.size)
        assertEquals(80L, h.requests[1].positionMs)
    }

    @Test
    fun repeatedHardDriftFallsBackToExoPlayer() {
        var audioPosition = 200L
        val h = Harness(audioClock = { audioPosition })
        h.start()
        h.tick()
        h.complete(0, 0L)
        assertTrue(h.scheduler.isRunning())
        h.tick()
        audioPosition = 210L
        h.complete(1, 0L)
        assertFalse(h.scheduler.isRunning())
        assertTrue(h.stopped.contains("AUDIO_VIDEO_DRIFT_LIMIT"))
    }

    @Test
    fun failedNativeFrameStopsScheduler() {
        val h = Harness()
        h.start()
        h.tick()
        h.requests[0].onComplete(
            FrameStepResult(
                clipId = "source",
                direction = 3,
                success = false,
                renderedPtsMs = -1L,
                decodeMs = 10f,
                usedFlush = false,
                isEos = false,
                framesSkipped = 0
            )
        )
        h.tick()
        assertFalse(h.scheduler.isRunning())
        assertTrue(h.stopped.contains("NATIVE_FRAME_FAILED"))
    }
}
