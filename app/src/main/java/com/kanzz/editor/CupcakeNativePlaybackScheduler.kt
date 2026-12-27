package com.kanzz.editor

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.cupcake.scrubengine.FrameStepResult
import com.cupcake.scrubengine.VideoClipInfo
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.roundToLong

/**
 * Playback request cadence for the native video-only pilot.
 *
 * This class is deliberately not connected to MainActivity yet. It owns at most
 * one native request, advances from the PTS actually presented, and invalidates
 * callbacks from an earlier playback generation on pause/stop/clip handoff.
 */
internal class CupcakeNativePlaybackScheduler(
    private val resolveTarget: (Long) -> Target?,
    private val timelinePositionForSource: (clipId: String, sourcePositionMs: Long) -> Long?,
    private val requestFrame: (
        timelinePositionMs: Long,
        onClipInfo: (VideoClipInfo) -> Unit,
        onWorkerComplete: (FrameStepResult) -> Unit
    ) -> Boolean,
    private val cancelFrames: () -> Unit,
    private val dispatcher: Dispatcher = MainHandlerDispatcher(),
    private val onPosition: (Long, FrameStepResult) -> Unit = { _, _ -> },
    private val onStopped: (String, FrameStepResult?) -> Unit = { _, _ -> },
    private val audioClockPositionMs: (() -> Long?)? = null,
    private val onClockDiagnostic: (CupcakePlaybackClockSynchronizer.Sample) -> Unit = {}
) {
    private val clockSynchronizer = CupcakePlaybackClockSynchronizer()
    data class Target(
        val clipId: String,
        val sourceKey: String,
        val speed: Float
    )

    internal interface Dispatcher {
        fun nowNanos(): Long
        fun postDelayed(task: Runnable, delayMs: Long)
        fun remove(task: Runnable)
    }

    private class MainHandlerDispatcher : Dispatcher {
        private val handler = Handler(Looper.getMainLooper())
        override fun nowNanos(): Long = SystemClock.elapsedRealtimeNanos()
        override fun postDelayed(task: Runnable, delayMs: Long) {
            handler.postDelayed(task, delayMs)
        }
        override fun remove(task: Runnable) {
            handler.removeCallbacks(task)
        }
    }

    private var generation = 0L
    private var running = false
    private var inFlight = false
    private var timelinePositionMs = 0L
    private var playbackRate = 1f
    private var activeClipId = ""
    private var activeSourceKey = ""
    private var activeClipSpeed = 1f
    private var sourceFrameDeltaMs = 33.333
    private var nextDeadlineNs = 0L

    private val tick = Runnable { submitNextFrame() }

    @Synchronized
    fun start(positionMs: Long, rate: Float = 1f) {
        if (running || inFlight) {
            stopInternal("RESTART", cancelNative = true, notify = false)
        } else {
            generation++
            dispatcher.remove(tick)
        }
        clockSynchronizer.reset()
        running = true
        timelinePositionMs = positionMs.coerceAtLeast(0L)
        playbackRate = rate.takeIf { it.isFinite() && it > 0f } ?: 1f
        nextDeadlineNs = dispatcher.nowNanos()
        scheduleTick()
    }

    @Synchronized
    fun pause() {
        stopInternal("PAUSED", cancelNative = true, notify = true)
    }

    @Synchronized
    fun stop() {
        stopInternal("STOPPED", cancelNative = true, notify = true)
    }

    @Synchronized
    fun currentPositionMs(): Long = timelinePositionMs

    @Synchronized
    fun isRunning(): Boolean = running

    @Synchronized
    private fun scheduleTick() {
        if (!running || inFlight) return
        dispatcher.remove(tick)
        val delayNs = (nextDeadlineNs - dispatcher.nowNanos()).coerceAtLeast(0L)
        val delayMs = ceil(delayNs / 1_000_000.0).toLong()
        dispatcher.postDelayed(tick, delayMs)
    }

    private fun submitNextFrame() {
        val requestGeneration: Long
        val requestPosition: Long
        val target: Target
        synchronized(this) {
            if (!running || inFlight) return
            requestPosition = timelinePositionMs
            target = resolveTarget(requestPosition) ?: run {
                stopInternal("NO_TIMELINE_TARGET", cancelNative = true, notify = true)
                return
            }
            if (target.clipId != activeClipId || target.sourceKey != activeSourceKey) {
                activeClipId = target.clipId
                activeSourceKey = target.sourceKey
                activeClipSpeed = target.speed.takeIf { it.isFinite() && it > 0f } ?: 1f
                // Native #450 deliberately caps output cadence at 30fps.
                sourceFrameDeltaMs = 33.333
            } else {
                activeClipSpeed = target.speed.takeIf { it.isFinite() && it > 0f } ?: 1f
            }
            requestGeneration = generation
            inFlight = true
        }

        val accepted = requestFrame(
            requestPosition,
            { info ->
                synchronized(this) {
                    if (running && generation == requestGeneration &&
                        activeSourceKey == target.sourceKey &&
                        info.clipId == target.sourceKey && info.frameDeltaMs > 0L
                    ) {
                        sourceFrameDeltaMs = info.frameDeltaMs.toDouble()
                    }
                }
            },
            { result ->
                dispatcher.postDelayed(Runnable {
                    completeFrame(requestGeneration, requestPosition, target, result)
                }, 0L)
            }
        )

        if (!accepted) {
            synchronized(this) {
                if (generation == requestGeneration && running) {
                    inFlight = false
                    stopInternal("REQUEST_REJECTED", cancelNative = true, notify = true)
                }
            }
        }
    }

    private fun completeFrame(
        requestGeneration: Long,
        requestedPositionMs: Long,
        target: Target,
        result: FrameStepResult
    ) {
        synchronized(this) {
            if (!running || generation != requestGeneration) return
            inFlight = false
            if (!result.success) {
                stopInternal("NATIVE_FRAME_FAILED", cancelNative = true, notify = true, result = result)
                return
            }

            val actualTimelineMs = if (result.renderedPtsMs >= 0L) {
                timelinePositionForSource(target.clipId, result.renderedPtsMs)
                    ?: requestedPositionMs
            } else {
                requestedPositionMs
            }.coerceAtLeast(0L)

            val audioPosition = audioClockPositionMs?.invoke()
            if (audioClockPositionMs != null) {
                val sample = clockSynchronizer.evaluate(audioPosition, actualTimelineMs)
                runCatching { onClockDiagnostic(sample) }
                when (sample.action) {
                    CupcakePlaybackClockSynchronizer.Action.FALLBACK -> {
                        stopInternal(sample.reason, cancelNative = true, notify = true, result = result)
                        return
                    }
                    CupcakePlaybackClockSynchronizer.Action.REANCHOR -> {
                        // A new native serial makes the existing #450 path anchor
                        // to the audio master's current source position on next request.
                        cancelFrames()
                        timelinePositionMs = sample.audioPositionMs!!.coerceAtLeast(0L)
                        onPosition(timelinePositionMs, result)
                        nextDeadlineNs = dispatcher.nowNanos()
                        scheduleTick()
                        return
                    }
                    CupcakePlaybackClockSynchronizer.Action.CONTINUE -> Unit
                }
            }

            timelinePositionMs = actualTimelineMs
            onPosition(actualTimelineMs, result)

            val effectiveSourceFrameMs = max(33.333, sourceFrameDeltaMs)
            val timelineFrameMs = effectiveSourceFrameMs / activeClipSpeed.coerceAtLeast(0.25f)
            val wallFrameMs = timelineFrameMs / playbackRate
            val intervalNs = (wallFrameMs * 1_000_000.0).roundToLong().coerceAtLeast(1L)
            val now = dispatcher.nowNanos()
            nextDeadlineNs = max(nextDeadlineNs + intervalNs, now)
            timelinePositionMs = (actualTimelineMs + timelineFrameMs.roundToLong().coerceAtLeast(1L))
                .coerceAtLeast(actualTimelineMs)
            scheduleTick()
        }
    }

    @Synchronized
    private fun stopInternal(
        reason: String,
        cancelNative: Boolean,
        notify: Boolean,
        result: FrameStepResult? = null
    ) {
        generation++
        running = false
        inFlight = false
        dispatcher.remove(tick)
        if (cancelNative) cancelFrames()
        if (notify) onStopped(reason, result)
    }
}
