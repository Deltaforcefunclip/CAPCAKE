package com.kanzz.editor

import android.os.Handler
import android.os.Looper
import com.cupcake.scrubengine.ScrubMode
import com.cupcake.scrubengine.ScrubFrameResult

/**
 * Single owner for native preview requests.
 *
 * Requests are serialized at the app boundary and only the newest pending
 * timeline target is retained. A timeout never exposes ExoPlayer immediately:
 * the lifecycle bridge first waits for native Surface detach to complete.
 */
internal class CupcakeScrubRequestCoordinator(
    private val adapter: CupcakeScrubEngineAdapter,
    private val bridge: CupcakePreviewRendererLifecycleBridge,
    private val onExoPlayerFallback: (Long) -> Unit,
    private val handler: Handler = Handler(Looper.getMainLooper()),
    private val requestTimeoutMs: Long = 1800L
) {
    private data class Request(
        val token: Long,
        val positionMs: Long,
        val mode: ScrubMode,
        val direction: Int,
        val clipId: String,
        val sourceKey: String
    )

    private var generation = 0L
    private var nextToken = 0L
    private var active: Request? = null
    private var pending: Request? = null
    private var accepting = false
    private var fallbackStarted = false
    private var sessionClipId: String? = null
    private var sessionSourceKey: String? = null
    private var fallbackPositionMs = 0L

    private val timeout = Runnable {
        val request = active ?: return@Runnable
        fallback(request.positionMs, "native_request_timeout")
    }

    fun begin() {
        if (fallbackStarted) return
        generation++
        sessionClipId = null
        sessionSourceKey = null
        accepting = true
        bridge.setScrubGestureActive(true)
    }

    fun close() {
        accepting = false
        fallbackStarted = true
        generation++
        active = null
        pending = null
        handler.removeCallbacks(timeout)
    }

    fun request(positionMs: Long, mode: ScrubMode = ScrubMode.NORMAL_DRAG, direction: Int = 0) {
        if (fallbackStarted) {
            fallbackPositionMs = positionMs.coerceAtLeast(0L)
            return
        }
        if (!accepting) {
            onExoPlayerFallback(positionMs.coerceAtLeast(0L))
            return
        }
        val target = adapter.resolveTimelinePosition(positionMs)
        if (target == null) {
            fallback(positionMs, "unmapped_timeline_target")
            return
        }
        if (sessionClipId == null) {
            sessionClipId = target.clipId
            sessionSourceKey = target.sourceKey
        } else if (sessionClipId != target.clipId || sessionSourceKey != target.sourceKey) {
            fallback(positionMs, "clip_or_uri_changed")
            return
        }
        pending = Request(
            token = ++nextToken,
            positionMs = positionMs,
            mode = mode,
            direction = direction.coerceIn(-1, 1),
            clipId = target.clipId,
            sourceKey = target.sourceKey
        )
        pump()
    }

    /** End the native preview session and seek ExoPlayer only after native detach. */
    fun finish(positionMs: Long) {
        fallback(positionMs, "gesture_finished")
    }

    fun cancel(positionMs: Long) {
        fallback(positionMs, "gesture_cancelled")
    }

    private fun pump() {
        if (!accepting || fallbackStarted || active != null) return
        val request = pending ?: return
        pending = null
        active = request
        val requestGeneration = generation
        val surfaceGeneration = bridge.currentSurfaceGeneration()
        handler.removeCallbacks(timeout)
        handler.postDelayed(timeout, requestTimeoutMs)

        val accepted = adapter.scrub(
            timelinePositionMs = request.positionMs,
            mode = request.mode,
            direction = request.direction,
            onFrameRendered = { result ->
                onNativeResult(requestGeneration, surfaceGeneration, request, result)
            }
        )
        if (!accepted && active?.token == request.token) {
            fallback(request.positionMs, "native_request_rejected")
        }
    }

    private fun onNativeResult(
        requestGeneration: Long,
        surfaceGeneration: Long,
        request: Request,
        result: ScrubFrameResult
    ) {
        if (requestGeneration != generation || active?.token != request.token) return
        handler.removeCallbacks(timeout)
        active = null
        if (!result.success) {
            fallback(request.positionMs, "native_frame_failed")
            return
        }

        // Do not expose an intermediate frame when a newer pointer target is queued.
        // Keep ExoPlayer visible until the latest coalesced request succeeds.
        if (pending == null) {
            bridge.onFrameRendered(surfaceGeneration, true)
        }
        pump()
    }

    private fun fallback(positionMs: Long, reason: String) {
        fallbackPositionMs = positionMs.coerceAtLeast(0L)
        if (fallbackStarted) return
        fallbackStarted = true
        accepting = false
        generation++
        pending = null
        active = null
        handler.removeCallbacks(timeout)
        android.util.Log.w(
            "CAPCAKE_SCRUB_COORDINATOR",
            "FALLBACK reason=$reason positionMs=$positionMs"
        )
        bridge.fallbackToExoPlayer {
            onExoPlayerFallback(fallbackPositionMs)
            fallbackStarted = false
        }
    }
}
