package com.kanzz.editor

/**
 * Fail-closed state machine for the native video-only playback pilot.
 *
 * This class deliberately does not own Android views, Surface objects, ExoPlayer,
 * or JNI. The host must make restoreToExoPlayer detach the native Surface before
 * exposing ExoPlayer. A generation token rejects delayed attach/frame/timeout
 * callbacks from an earlier playback session.
 */
internal class CupcakeNativePlaybackPilotGate(
    private val host: Host,
    private val surfaceTimeoutMs: Long = 1_500L,
    private val firstFrameTimeoutMs: Long = 1_800L
) {
    enum class State { IDLE, WAITING_SURFACE, WAITING_FIRST_FRAME, ACTIVE }
    enum class Timeout { SURFACE, FIRST_FRAME }

    interface Host {
        /** Enable the playback Surface gate; ExoPlayer must remain visible. */
        fun requestNativeSurface()
        /** Start the native scheduler only after the Surface attach succeeds. */
        fun startNativeScheduler()
        fun stopNativeScheduler()
        /** Called only after the first successful native presentation callback. */
        fun revealNativeRenderer()
        /** Disable the playback gate and show ExoPlayer only after native detach. */
        fun restoreToExoPlayer(reason: String)
        fun scheduleTimeout(generation: Long, timeout: Timeout, delayMs: Long)
        fun cancelTimeout(generation: Long, timeout: Timeout)
    }

    var state: State = State.IDLE
        private set
    var generation: Long = 0L
        private set

    fun start() {
        if (state != State.IDLE) fail("PILOT_RESTART")
        generation++
        state = State.WAITING_SURFACE
        host.requestNativeSurface()
        host.scheduleTimeout(generation, Timeout.SURFACE, surfaceTimeoutMs)
    }

    fun onSurfaceAttached(callbackGeneration: Long, success: Boolean) {
        if (callbackGeneration != generation || state != State.WAITING_SURFACE) return
        host.cancelTimeout(generation, Timeout.SURFACE)
        if (!success) {
            fail("SURFACE_ATTACH_FAILED")
            return
        }
        state = State.WAITING_FIRST_FRAME
        host.startNativeScheduler()
        host.scheduleTimeout(generation, Timeout.FIRST_FRAME, firstFrameTimeoutMs)
    }

    /** Returns true only for the first valid frame of the current pilot session. */
    fun onFramePresented(callbackGeneration: Long): Boolean {
        if (callbackGeneration != generation) return false
        if (state == State.WAITING_FIRST_FRAME) {
            host.cancelTimeout(generation, Timeout.FIRST_FRAME)
            state = State.ACTIVE
            host.revealNativeRenderer()
            return true
        }
        return state == State.ACTIVE
    }

    fun onSchedulerStopped(callbackGeneration: Long, reason: String) {
        if (callbackGeneration != generation || state == State.IDLE) return
        fail(reason.ifBlank { "NATIVE_SCHEDULER_STOPPED" })
    }

    fun onLifecycleLost(reason: String) {
        if (state != State.IDLE) fail(reason)
    }

    fun onTimeout(callbackGeneration: Long, timeout: Timeout) {
        if (callbackGeneration != generation) return
        when {
            timeout == Timeout.SURFACE && state == State.WAITING_SURFACE ->
                fail("SURFACE_ATTACH_TIMEOUT")
            timeout == Timeout.FIRST_FRAME && state == State.WAITING_FIRST_FRAME ->
                fail("FIRST_FRAME_TIMEOUT")
        }
    }

    fun stop(reason: String = "PILOT_STOPPED") {
        if (state != State.IDLE) fail(reason)
        else generation++
    }

    private fun fail(reason: String) {
        val oldGeneration = generation
        val oldState = state
        generation++
        state = State.IDLE
        if (oldState == State.WAITING_SURFACE) {
            host.cancelTimeout(oldGeneration, Timeout.SURFACE)
        }
        if (oldState == State.WAITING_FIRST_FRAME) {
            host.cancelTimeout(oldGeneration, Timeout.FIRST_FRAME)
        }
        // Stop is intentionally idempotent; even an attach timeout may race a
        // scheduler start callback on the main queue.
        host.stopNativeScheduler()
        host.restoreToExoPlayer(reason)
    }
}
