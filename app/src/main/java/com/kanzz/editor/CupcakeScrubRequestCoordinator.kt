package com.kanzz.editor

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import com.cupcake.scrubengine.ScrubMode
import com.cupcake.scrubengine.ScrubFrameResult
import com.cupcake.scrubengine.FrameStepResult

/**
 * Single owner for native preview requests.
 *
 * Requests are serialized at the app boundary and only the newest pending
 * timeline target is retained. Gesture end is a quiet-period signal, not a
 * cancellation: an in-flight native request is allowed to finish before the
 * final ExoPlayer handoff. A timeout/failure still detaches native first.
 */
internal class CupcakeScrubRequestCoordinator(
    private val adapter: CupcakeScrubEngineAdapter,
    private val bridge: CupcakePreviewRendererLifecycleBridge,
    private val onExoPlayerFallback: (Long) -> Unit,
    private val handler: Handler = Handler(Looper.getMainLooper()),
    private val requestTimeoutMs: Long = 1800L,
    private val postFrameHandoffDelayMs: Long = 180L,
    private val onDiagnostic: (String) -> Unit = {},
    private val onNativeSessionSettled: (Long) -> Unit = {}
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
    private var finishRequested = false
    private var nativeFrameReady = false
    private var fallbackStarted = false
    // Exact landing may race the final FAST_SWIPE decoder cancellation.
    // Retry the same landing before exposing ExoPlayer, keeping the native
    // Surface visible and avoiding a one-frame blink at gesture end.
    private var settleRetryCount = 0
    private var sessionClipId: String? = null
    private var sessionSourceKey: String? = null
    // Keep the same per-tick velocity classification as standalone #450.
    private var lastGestureMode: ScrubMode? = null
    private val fastSwipeDispatch = Runnable { dispatchLatestFastSwipe() }
    private var fallbackPositionMs = 0L
    // Timeline position corresponding to the frame that is actually visible.
    // A close-enough frame can become the landing without a second decoder seek.
    private var lastPresentedTimelineMs: Long? = null
    private var visualFirstLandingPositionMs: Long? = null
    private val visualLandingToleranceMs = 1500L
    private var pendingStepDirection = 0
    private var pendingStepCallback: ((FrameStepResult) -> Unit)? = null
    private var pendingStepFailureCallback: (() -> Unit)? = null

    private fun diagnostic(message: String) {
        Log.i(TAG, message)
        runCatching { onDiagnostic(message) }
    }

    private val finishHandoff = Runnable {
        if (finishRequested && nativeFrameReady && active == null && pending == null) {
            // Gesture selesai bukan alasan untuk menyerahkan preview ke ExoPlayer.
            // Native Surface tetap menampilkan frame terakhir sampai playback dimulai
            // atau sesi scrub berikutnya mengambil alih.
            finishRequested = false
            accepting = false
            handler.removeCallbacks(timeout)
            visualFirstLandingPositionMs = null
            diagnostic("NATIVE_SESSION_SETTLED generation=$generation positionMs=$fallbackPositionMs renderer=SCRUB_ENGINE")
            runCatching { onNativeSessionSettled(fallbackPositionMs) }
        }
    }

    private val timeout = Runnable {
        val request = active ?: return@Runnable
        if (request.mode == ScrubMode.FAST_SWIPE) {
            // Intermediate fling samples are opportunistic. A slow or superseded
            // sample must never block the predicted landing frame or detach the
            // native renderer. Clearing active lets the next sample/landing pump.
            active = null
            diagnostic("FAST_SWIPE_SAMPLE_TIMEOUT token=${request.token}; keep_native_session=true")
            pump()
        } else {
            fallback(fallbackPositionMs, "native_request_timeout")
        }
    }

    fun begin() {
        if (fallbackStarted) return
        handler.removeCallbacks(finishHandoff)
        generation++
        sessionClipId = null
        sessionSourceKey = null
        lastGestureMode = null
        settleRetryCount = 0
        lastPresentedTimelineMs = null
        visualFirstLandingPositionMs = null
        accepting = true
        finishRequested = false
        nativeFrameReady = false
        diagnostic("BEGIN generation=$generation")
        bridge.setScrubGestureActive(true)
    }

    fun close() {
        accepting = false
        finishRequested = false
        fallbackStarted = true
        generation++
        active = null
        pending = null
        handler.removeCallbacks(timeout)
        handler.removeCallbacks(finishHandoff)
        handler.removeCallbacks(fastSwipeDispatch)
        Log.i(TAG, "CLOSE generation=$generation")
    }

    fun request(positionMs: Long, mode: ScrubMode = ScrubMode.NORMAL_DRAG, direction: Int = 0) {
        fallbackPositionMs = positionMs.coerceAtLeast(0L)
        if (fallbackStarted) return
        if (finishRequested) {
            // Pointer movement resumed during the quiet-period handoff window.
            // Reopen the same session instead of seeking ExoPlayer beside native.
            finishRequested = false
            accepting = true
            handler.removeCallbacks(finishHandoff)
            Log.i(TAG, "GESTURE_RESUMED generation=$generation positionMs=$fallbackPositionMs")
        }
        if (!accepting) {
            onExoPlayerFallback(fallbackPositionMs)
            return
        }
        val target = adapter.resolveTimelinePosition(positionMs)
        if (target == null) {
            // Overlay/audio tails and the empty area after the final video clip
            // can extend the project timeline beyond the native video track.
            // Keep the last native frame visible; this is not a decoder failure.
            if (nativeFrameReady || active != null || pending != null || sessionSourceKey != null) {
                diagnostic(
                    "UNMAPPED_TIMELINE_GAP_IGNORED positionMs=$positionMs " +
                        "nativeFrameReady=$nativeFrameReady active=${active?.token} " +
                        "pending=${pending?.token}; keep_native_session=true"
                )
                return
            }
            fallback(positionMs, "unmapped_timeline_target")
            return
        }
        if (sessionSourceKey == null) {
            sessionClipId = target.clipId
            sessionSourceKey = target.sourceKey
        } else if (sessionSourceKey != target.sourceKey) {
            // A scrub gesture may cross a cut into a different media source.
            // NativeScrubEngine serializes the request and switches the decoder
            // on its worker; ending the whole gesture here would hand off to
            // ExoPlayer and make later drag targets appear stuck.
            diagnostic("CROSS_SOURCE_CONTINUITY from=" + sessionSourceKey?.takeLast(24) + " to=" + target.sourceKey.takeLast(24))
            sessionSourceKey = target.sourceKey
            sessionClipId = target.clipId
        } else if (sessionClipId != target.clipId) {
            diagnostic("SAME_SOURCE_SEGMENT_CONTINUITY from=" + sessionClipId + " to=" + target.clipId + " source=" + target.sourceKey.takeLast(24))
            sessionClipId = target.clipId
        }
        // Mode follows the actual OverScroller velocity on every animation tick,
        // matching standalone #450. Do not add a separate momentum-mode latch.
        val effectiveMode = mode
        if (lastGestureMode != effectiveMode) {
            diagnostic(
                "SCRUB_MODE_TRANSITION from=${lastGestureMode ?: "NONE"} " +
                    "to=$effectiveMode positionMs=$positionMs"
            )
            lastGestureMode = effectiveMode
        }
        if (mode == ScrubMode.SETTLE_EXACT && active == null && pending == null) {
            val visibleLanding = lastPresentedTimelineMs
            val landingGap = visibleLanding?.let { kotlin.math.abs(positionMs - it) }
            if (visibleLanding != null && landingGap != null && landingGap <= visualLandingToleranceMs) {
                // The visible frame is already close enough to the fling landing.
                // Keep it, and move the logical timeline landing to the same PTS;
                // this avoids a second seek and prevents preview/playhead divergence.
                visualFirstLandingPositionMs = visibleLanding
                fallbackPositionMs = visibleLanding
                accepting = false
                finishRequested = true
                diagnostic("VISUAL_FIRST_LANDING_ACCEPTED requestedMs=$positionMs visibleMs=$visibleLanding gapMs=$landingGap toleranceMs=$visualLandingToleranceMs; exact_seek_skipped=true")
                scheduleFinishHandoff()
                return
            }
            if (visibleLanding != null && landingGap != null) {
                diagnostic("VISUAL_FIRST_LANDING_REJECTED requestedMs=$positionMs visibleMs=$visibleLanding gapMs=$landingGap toleranceMs=$visualLandingToleranceMs; exact_seek_required=true")
            }
        }
        val request = Request(
            token = ++nextToken,
            positionMs = positionMs,
            mode = effectiveMode,
            direction = direction.coerceIn(-1, 1),
            clipId = target.clipId,
            sourceKey = target.sourceKey
        )
        if (request.mode == ScrubMode.SETTLE_EXACT) {
            val sameActiveLanding = active?.let {
                it.mode == ScrubMode.SETTLE_EXACT && it.positionMs == request.positionMs
            } == true
            val samePendingLanding = pending?.let {
                it.mode == ScrubMode.SETTLE_EXACT && it.positionMs == request.positionMs
            } == true
            if (samePendingLanding || (sameActiveLanding && pending == null)) {
                diagnostic(
                    "SETTLE_EXACT_DUPLICATE_IGNORED positionMs=${request.positionMs} " +
                        "active=${active?.token} pending=${pending?.token}"
                )
                return
            }
        }
        diagnostic("REQUEST token=${request.token} generation=$generation timelineMs=$positionMs sourceMs=${target.sourcePositionMs} clip=${target.clipId}")
        val inFlight = active
        if (request.mode == ScrubMode.SETTLE_EXACT) {
            pending = null
            active = request
            handler.removeCallbacks(fastSwipeDispatch)
            handler.removeCallbacks(timeout)
            if (inFlight != null) {
                diagnostic("LATEST_WINS_SUPERSEDE oldToken=${inFlight.token} oldMode=${inFlight.mode} newToken=${request.token} newMode=${request.mode}")
            }
            submit(request)
            return
        }
        pending = request
        if (request.mode != ScrubMode.FAST_SWIPE) {
            // A queued fast-dispatch timer must not delay the normal deceleration tail.
            handler.removeCallbacks(fastSwipeDispatch)
        }
        if (request.mode == ScrubMode.FAST_SWIPE) {
            // Kirim setiap tick OverScroller seperti standalone #450.
            // NativeScrubEngine menyimpan satu pending terbaru dan membiarkan
            // decode aktif selesai; jangan tambahkan throttle kedua di coordinator.
            scheduleFastSwipeDispatch()
            return
        }
        pump()
    }

    /**
     * Native frame-step. If this is the first native interaction, first present
     * the current position so the Surface is attached and valid, then step.
     */
    /**
     * Gunakan nativeStepFrame (#450) secara langsung. Tidak perlu decode base
     * frame tambahan; posisi awal diselaraskan dari source position ExoPlayer.
     */
    fun stepFrame(
        positionMs: Long,
        direction: Int,
        onResult: (FrameStepResult) -> Unit,
        onFailure: (() -> Unit)? = null
    ) {
        if (fallbackStarted) {
            onFailure?.invoke()
            return
        }
        fallbackPositionMs = positionMs.coerceAtLeast(0L)
        pendingStepDirection = if (direction < 0) -1 else 1
        pendingStepCallback = onResult
        pendingStepFailureCallback = onFailure
        if (!accepting) begin()
        diagnostic("STEP_DIRECT_NATIVE positionMs=$fallbackPositionMs direction=$pendingStepDirection")
        performNativeStep()
    }

    /** Playback mengambil alih Surface native; step berikutnya wajib membuat base frame baru. */
    fun onPlaybackStarted() {
        generation++
        active = null
        pending = null
        accepting = false
        finishRequested = false
        nativeFrameReady = false
        fallbackStarted = false
        sessionClipId = null
        sessionSourceKey = null
        pendingStepDirection = 0
        pendingStepCallback = null
        pendingStepFailureCallback?.invoke()
        pendingStepFailureCallback = null
        handler.removeCallbacks(timeout)
        handler.removeCallbacks(finishHandoff)
        handler.removeCallbacks(fastSwipeDispatch)
        diagnostic("PLAYBACK_STARTED_RESET generation=$generation")
    }

    private fun performNativeStep() {
        val direction = pendingStepDirection
        if (direction == 0) return
        pendingStepDirection = 0
        val requestGeneration = generation
        val surfaceGeneration = bridge.currentSurfaceGeneration()
        diagnostic("NATIVE_STEP_SUBMIT generation=$requestGeneration direction=$direction positionMs=$fallbackPositionMs surfaceGeneration=$surfaceGeneration")
        val accepted = adapter.stepFrame(
            timelinePositionMs = fallbackPositionMs,
            direction = direction,
            onResult = { result ->
                if (requestGeneration != generation || fallbackStarted) {
                    diagnostic("NATIVE_STEP_STALE direction=$direction generation=$requestGeneration current=$generation")
                    return@stepFrame
                }
                diagnostic("NATIVE_STEP_RESULT success=${result.success} direction=$direction ptsMs=${result.renderedPtsMs} decodeMs=${result.decodeMs} cacheHit=${result.cacheHit} cached=${result.cachedCount}")
                if (!result.success) {
                    pendingStepCallback = null
                    fallback(fallbackPositionMs, "native_frame_step_failed")
                    return@stepFrame
                }
                nativeFrameReady = true
                accepting = false
                finishRequested = false
                bridge.onFrameRendered(surfaceGeneration, true)
                pendingStepCallback?.invoke(result)
                pendingStepCallback = null
                pendingStepFailureCallback = null
                diagnostic("NATIVE_STEP_FRAME_READY direction=$direction surfaceGeneration=$surfaceGeneration")
            }
        )
        diagnostic("NATIVE_STEP_ACCEPTED accepted=$accepted direction=$direction")
        if (!accepted) {
            pendingStepCallback = null
            fallback(fallbackPositionMs, "native_frame_step_rejected")
        }
    }
    /**
     * Called after the timeline has been quiet for its debounce interval.
     * Do not invalidate an in-flight request: wait for the newest native frame,
     * then keep that frame visible. ExoPlayer is only reactivated when playback
     * starts or native preview genuinely fails.
     */
    fun finish(positionMs: Long) {
        fallbackPositionMs = (visualFirstLandingPositionMs ?: positionMs).coerceAtLeast(0L)
        if (fallbackStarted) return
        finishRequested = true
        accepting = false
        diagnostic("FINISH_WAIT generation=$generation positionMs=$fallbackPositionMs active=${active?.token} pending=${pending?.token} frameReady=$nativeFrameReady")
        if (active != null || pending != null) {
            pump()
        } else if (nativeFrameReady) {
            scheduleFinishHandoff()
        } else {
            fallback(fallbackPositionMs, "gesture_finished_without_native_frame")
        }
    }

    fun cancel(positionMs: Long) {
        fallback(positionMs, "gesture_cancelled")
    }

    private fun pump() {
        if ((!accepting && !finishRequested) || fallbackStarted) return
        val request = pending ?: return
        if (request.mode == ScrubMode.FAST_SWIPE) {
            scheduleFastSwipeDispatch()
            return
        }
        if (active != null) return
        pending = null
        active = request
        submit(request)
    }

    private fun scheduleFastSwipeDispatch() {
        if ((!accepting && !finishRequested) || fallbackStarted) return
        // Coalesce hanya dalam satu main-loop turn. Batas throughput sesungguhnya
        // berada di worker native, bukan timer 50-70ms pada coordinator.
        handler.removeCallbacks(fastSwipeDispatch)
        handler.post(fastSwipeDispatch)
    }

    private fun dispatchLatestFastSwipe() {
        if ((!accepting && !finishRequested) || fallbackStarted) return
        val request = pending ?: return
        if (request.mode != ScrubMode.FAST_SWIPE) {
            pump()
            return
        }
        // Match standalone #450 worker semantics: never invalidate an in-flight
        // FAST_SWIPE decode. Keep only the newest pending target and dispatch it
        // after the current decode callback completes.
        if (active != null) {
            diagnostic("FAST_SWIPE_WAIT_INFLIGHT active=${active?.token} pending=${request.token}")
            return
        }
        pending = null
        active = request
        handler.removeCallbacks(timeout)
        submit(request)
    }

    private fun submit(request: Request) {
        val requestGeneration = generation
        val surfaceGeneration = bridge.currentSurfaceGeneration()
        handler.removeCallbacks(timeout)
        handler.postDelayed(timeout, requestTimeoutMs)

        diagnostic("NATIVE_SUBMIT token=${request.token} generation=$requestGeneration mode=${request.mode} surfaceGeneration=$surfaceGeneration")
        val accepted = adapter.scrub(
            timelinePositionMs = request.positionMs,
            mode = request.mode,
            direction = request.direction,
            onFrameRendered = { result ->
                onNativeResult(requestGeneration, surfaceGeneration, request, result)
            }
        )
        diagnostic("NATIVE_SUBMIT_RESULT token=${request.token} accepted=$accepted")
        if (!accepted && active?.token == request.token) {
            active = null
            if (request.mode == ScrubMode.FAST_SWIPE) {
                handler.removeCallbacks(timeout)
                diagnostic("FAST_SWIPE_SAMPLE_REJECTED token=${request.token}; keep_native_session=true")
                pump()
            } else {
                fallback(request.positionMs, "native_request_rejected")
            }
        }
    }

    private fun onNativeResult(
        requestGeneration: Long,
        surfaceGeneration: Long,
        request: Request,
        result: ScrubFrameResult
    ) {
        if (requestGeneration != generation) {
            Log.w(TAG, "STALE_RESULT token=${request.token} requestGeneration=${requestGeneration} currentGeneration=${generation}")
            return
        }
        if (active?.token != request.token) {
            // Standalone #450 presents an in-flight FAST_SWIPE frame even when
            // a newer target arrived during decode. Native now does the same;
            // expose that valid frame without allowing an older source to win.
            if (request.mode == ScrubMode.FAST_SWIPE &&
                result.success && request.sourceKey == sessionSourceKey) {
                nativeFrameReady = true
                bridge.onFrameRendered(surfaceGeneration, true)
                diagnostic("FAST_SWIPE_INFLIGHT_FRAME_PRESENTED token=${request.token} ptsMs=${result.renderedPtsMs} active=${active?.token}")
            } else {
                Log.w(TAG, "STALE_RESULT token=${request.token} active=${active?.token} currentGeneration=${generation}")
            }
            return
        }
        handler.removeCallbacks(timeout)
        active = null
        diagnostic("NATIVE_FRAME_RESULT token=${request.token} mode=${request.mode} success=${result.success} targetMs=${result.targetMs} renderedPtsMs=${result.renderedPtsMs} decodeMs=${result.decodeMs} surfaceGeneration=$surfaceGeneration pending=${pending?.token}")
        if (!result.success) {
            // A newer pointer target increments the native serial and may abort
            // this decode intentionally. That is not a renderer failure.
            if (pending != null) {
                Log.d(TAG, "SUPERSEDED_RESULT token=${request.token} nextToken=${pending?.token}; continue with newest target")
                pump()
            } else if (request.mode == ScrubMode.FAST_SWIPE) {
                // A fling preview is a disposable waypoint, not the final
                // destination. Keep the last valid native frame and wait for
                // the next waypoint or SETTLE_EXACT landing request.
                diagnostic("FAST_SWIPE_SAMPLE_DROPPED token=${request.token} targetMs=${request.positionMs}; waiting_for_landing=true")
            } else if (request.mode == ScrubMode.SETTLE_EXACT && settleRetryCount < 2) {
                // The last fast-swipe decode can be cancelled just as the exact
                // landing takes ownership. A short retry lets the serialized
                // native worker finish that cancellation before decoding landing.
                settleRetryCount++
                val retry = settleRetryCount
                val landing = fallbackPositionMs
                diagnostic("SETTLE_EXACT_RETRY attempt=$retry positionMs=$landing afterToken=${request.token}")
                handler.postDelayed({
                    if (requestGeneration == generation && !fallbackStarted) {
                        accepting = true
                        finishRequested = false
                        request(landing, ScrubMode.SETTLE_EXACT, 0)
                        finish(landing)
                    }
                }, 36L)
            } else {
                fallback(fallbackPositionMs, "native_frame_failed")
            }
            return
        }

        if (result.success && result.renderedPtsMs >= 0L) {
            adapter.timelinePositionForSource(request.clipId, result.renderedPtsMs)?.let { visibleTimelineMs ->
                lastPresentedTimelineMs = visibleTimelineMs
                diagnostic("VISIBLE_FRAME_TIMELINE_SYNC token=${request.token} frameTimelineMs=$visibleTimelineMs sourcePtsMs=${result.renderedPtsMs}")
            }
        }
        if (request.mode == ScrubMode.SETTLE_EXACT) settleRetryCount = 0

        // Fast-swipe samples are intentionally sparse representative previews.
        // Show a successful waypoint while the next FAST_SWIPE request is queued;
        // otherwise the renderer stays hidden until SETTLE_EXACT and the flick
        // looks like a frozen playhead followed by one final frame.
        // Never show an older waypoint once the exact landing request is pending.
        // A successful fast preview remains useful even when the next tail target
        // was classified NORMAL_DRAG by the UI velocity estimator. Only suppress
        // it when an exact landing request is already waiting.
        val hasNewerFastSample = request.mode == ScrubMode.FAST_SWIPE &&
            pending?.mode != ScrubMode.SETTLE_EXACT
        if (pending == null || hasNewerFastSample) {
            nativeFrameReady = true
            bridge.onFrameRendered(surfaceGeneration, true)
            if (hasNewerFastSample) {
                diagnostic("FAST_SWIPE_PREVIEW_PRESENTED token=${request.token} next=${pending?.token} ptsMs=${result.renderedPtsMs}")
            } else {
                diagnostic("NATIVE_FRAME_READY token=${request.token} surfaceGeneration=$surfaceGeneration")
            }
            if (pending == null) {
                if (pendingStepDirection != 0) {
                    performNativeStep()
                    return
                }
                if (finishRequested) scheduleFinishHandoff()
            }
        }
        pump()
    }

    private fun scheduleFinishHandoff() {
        handler.removeCallbacks(finishHandoff)
        handler.postDelayed(finishHandoff, postFrameHandoffDelayMs)
    }

    private fun fallback(positionMs: Long, reason: String) {
        fallbackPositionMs = positionMs.coerceAtLeast(0L)
        if (fallbackStarted) return
        fallbackStarted = true
        accepting = false
        finishRequested = false
        generation++
        pending = null
        active = null
        pendingStepDirection = 0
        pendingStepCallback = null
        pendingStepFailureCallback?.invoke()
        pendingStepFailureCallback = null
        handler.removeCallbacks(timeout)
        handler.removeCallbacks(finishHandoff)
        diagnostic("FALLBACK reason=$reason positionMs=$fallbackPositionMs generation=$generation")
        bridge.fallbackToExoPlayer {
            onExoPlayerFallback(fallbackPositionMs)
            fallbackStarted = false
            nativeFrameReady = false
            diagnostic("EXOPLAYER_HANDOFF_COMPLETE positionMs=$fallbackPositionMs")
        }
    }

    private companion object {
        const val TAG = "CAPCAKE_SCRUB_COORDINATOR"
    }
}
