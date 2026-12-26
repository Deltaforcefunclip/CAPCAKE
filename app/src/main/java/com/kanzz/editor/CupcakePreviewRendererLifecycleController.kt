package com.kanzz.editor

/**
 * Pure lifecycle state machine for the future preview renderer hand-off.
 *
 * It emits effects only; it never touches Android Views, PlayerView, Surface,
 * or the native engine. A future MainActivity bridge must execute each effect
 * and report completion through the matching callback.
 */
internal class CupcakePreviewRendererLifecycleController {

    enum class Renderer { NONE, EXOPLAYER, SCRUB_ENGINE }

    enum class Effect {
        SHOW_EXOPLAYER,
        HIDE_EXOPLAYER,
        SHOW_SCRUB_ENGINE,
        HIDE_SCRUB_ENGINE,
        ATTACH_ENGINE_SURFACE,
        DETACH_ENGINE_SURFACE
    }

    data class Snapshot(
        val renderer: Renderer,
        val editorVisible: Boolean,
        val activityResumed: Boolean,
        val surfaceAvailable: Boolean,
        val nativeAttached: Boolean,
        val attachPending: Boolean,
        val detachPending: Boolean,
        val frameReady: Boolean,
        val attachFailed: Boolean
    )

    private var featureEnabled = false
    private var editorVisible = false
    private var activityResumed = false
    private var playbackActive = false
    private var scrubGestureActive = false
    private var surfaceAvailable = false
    private var nativeAttached = false
    private var attachPending = false
    private var detachPending = false
    private var frameReady = false
    private var attachFailed = false
    private var renderer = Renderer.NONE

    fun snapshot() = Snapshot(
        renderer = renderer,
        editorVisible = editorVisible,
        activityResumed = activityResumed,
        surfaceAvailable = surfaceAvailable,
        nativeAttached = nativeAttached,
        attachPending = attachPending,
        detachPending = detachPending,
        frameReady = frameReady,
        attachFailed = attachFailed
    )

    fun setFeatureEnabled(enabled: Boolean) = change {
        featureEnabled = enabled
    }

    fun setEditorVisible(visible: Boolean) = change {
        editorVisible = visible
        if (!visible) scrubGestureActive = false
    }

    fun setActivityResumed(resumed: Boolean) = change {
        activityResumed = resumed
        if (!resumed) scrubGestureActive = false
    }

    fun setPlaybackActive(active: Boolean) = change {
        playbackActive = active
        if (active) scrubGestureActive = false
    }

    fun setScrubGestureActive(active: Boolean) = change {
        if (active && !scrubGestureActive) attachFailed = false
        scrubGestureActive = active
    }

    fun onSurfaceAvailable() = change {
        surfaceAvailable = true
        frameReady = false
        attachFailed = false
    }

    fun onSurfaceDestroyed() = change {
        surfaceAvailable = false
        frameReady = false
    }

    /** Report completion of ATTACH_ENGINE_SURFACE. */
    fun onEngineAttached(success: Boolean) = change {
        attachPending = false
        nativeAttached = success
        frameReady = false
        attachFailed = !success
    }

    /** Call only after the engine confirms that a new preview frame is ready. */
    fun onEngineFrameReady() = change {
        if (nativeAttached) frameReady = true
    }

    /** Report completion of DETACH_ENGINE_SURFACE. */
    fun onEngineDetached() = change {
        detachPending = false
        nativeAttached = false
        frameReady = false
    }

    private inline fun change(update: () -> Unit): List<Effect> {
        update()
        return reconcile()
    }

    private fun reconcile(): List<Effect> {
        val canUseEngine =
            featureEnabled &&
            editorVisible &&
            activityResumed &&
            !playbackActive &&
            scrubGestureActive &&
            surfaceAvailable

        val effects = mutableListOf<Effect>()

        if (!editorVisible || !activityResumed) {
            if (renderer == Renderer.SCRUB_ENGINE) {
                renderer = Renderer.NONE
                effects += Effect.HIDE_SCRUB_ENGINE
            }
            if (renderer == Renderer.EXOPLAYER) {
                renderer = Renderer.NONE
                effects += Effect.HIDE_EXOPLAYER
            }
        }

        if (!canUseEngine) {
            if (nativeAttached && !detachPending) {
                if (renderer == Renderer.SCRUB_ENGINE) {
                    renderer = Renderer.NONE
                    effects += Effect.HIDE_SCRUB_ENGINE
                }
                if (renderer == Renderer.EXOPLAYER) {
                    renderer = Renderer.NONE
                    effects += Effect.HIDE_EXOPLAYER
                }
                detachPending = true
                effects += Effect.DETACH_ENGINE_SURFACE
            }
            if (detachPending || nativeAttached || attachPending) return effects
            if (editorVisible && activityResumed && renderer != Renderer.EXOPLAYER) {
                renderer = Renderer.EXOPLAYER
                effects += Effect.SHOW_EXOPLAYER
            }
            return effects
        }

        if (detachPending || attachPending) return effects

        if (attachFailed) {
            if (renderer != Renderer.EXOPLAYER) {
                renderer = Renderer.EXOPLAYER
                effects += Effect.SHOW_EXOPLAYER
            }
            return effects
        }

        if (!nativeAttached) {
            if (renderer == Renderer.EXOPLAYER) {
                renderer = Renderer.NONE
                effects += Effect.HIDE_EXOPLAYER
            }
            attachPending = true
            effects += Effect.ATTACH_ENGINE_SURFACE
            return effects
        }

        if (frameReady && renderer != Renderer.SCRUB_ENGINE) {
            if (renderer == Renderer.EXOPLAYER) {
                effects += Effect.HIDE_EXOPLAYER
            }
            renderer = Renderer.SCRUB_ENGINE
            effects += Effect.SHOW_SCRUB_ENGINE
        }
        return effects
    }
}
