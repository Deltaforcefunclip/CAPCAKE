package com.kanzz.editor

/**
 * Pure lifecycle state machine for native scrub-preview renderer handoff.
 *
 * Surface generations prevent a delayed attach/frame callback for a destroyed
 * TextureView surface from being mistaken for the replacement surface.
 * This class emits effects only; it never touches Android Views or JNI.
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
        val attachFailed: Boolean,
        val surfaceGeneration: Long,
        val attachGeneration: Long,
        val nativeSurfaceGeneration: Long
    )

    private var featureEnabled = false
    private var editorVisible = false
    private var activityResumed = false
    private var playbackActive = false
    // Separate opt-in: scrub preview can be enabled while native playback remains disabled.
    private var playbackPilotEnabled = false
    private var scrubGestureActive = false
    private var surfaceAvailable = false
    private var surfaceGeneration = 0L
    private var attachGeneration = -1L
    private var nativeSurfaceGeneration = -1L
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
        attachFailed = attachFailed,
        surfaceGeneration = surfaceGeneration,
        attachGeneration = attachGeneration,
        nativeSurfaceGeneration = nativeSurfaceGeneration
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

    fun setPlaybackPilotEnabled(enabled: Boolean) = change {
        playbackPilotEnabled = enabled
    }

    fun setScrubGestureActive(active: Boolean) = change {
        if (active && !scrubGestureActive) attachFailed = false
        scrubGestureActive = active
    }

    fun onSurfaceAvailable() = change {
        if (!surfaceAvailable) surfaceGeneration++
        surfaceAvailable = true
        frameReady = false
        attachFailed = false
    }

    fun onSurfaceDestroyed() = change {
        if (surfaceAvailable) surfaceGeneration++
        surfaceAvailable = false
        frameReady = false
    }

    /**
     * Complete the attach effect using the generation captured when the effect
     * was emitted (snapshot().attachGeneration). Always report native success,
     * even if that surface was destroyed while attach was in flight.
     */
    fun onEngineAttached(
        success: Boolean,
        generation: Long = attachGeneration
    ) = change {
        if (!attachPending || generation != attachGeneration) return@change
        attachPending = false
        nativeAttached = success
        nativeSurfaceGeneration = if (success) generation else -1L
        frameReady = false
        attachFailed = !success && generation == surfaceGeneration
    }

    /** Ignore a late frame callback unless it belongs to the currently attached Surface. */
    fun onEngineFrameReady(
        generation: Long = nativeSurfaceGeneration
    ) = change {
        if (nativeAttached && generation == nativeSurfaceGeneration &&
            generation == surfaceGeneration && surfaceAvailable
        ) {
            frameReady = true
        }
    }

    /** Report completion of DETACH_ENGINE_SURFACE. */
    fun onEngineDetached() = change {
        detachPending = false
        nativeAttached = false
        nativeSurfaceGeneration = -1L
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
                surfaceAvailable &&
                ((playbackActive && playbackPilotEnabled) ||
                    (!playbackActive && scrubGestureActive))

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

        // An attach can finish after its TextureView surface was destroyed and
        // replaced. Detach that old native target before attaching the new one.
        val attachedToStaleSurface =
            nativeAttached && nativeSurfaceGeneration != surfaceGeneration

        if (attachedToStaleSurface) {
            if (renderer == Renderer.SCRUB_ENGINE) {
                renderer = Renderer.NONE
                effects += Effect.HIDE_SCRUB_ENGINE
            }
            if (!detachPending) {
                detachPending = true
                effects += Effect.DETACH_ENGINE_SURFACE
            }
            return effects
        }

        if (!canUseEngine) {
            if (nativeAttached && !detachPending) {
                if (renderer == Renderer.SCRUB_ENGINE) {
                    renderer = Renderer.NONE
                    effects += Effect.HIDE_SCRUB_ENGINE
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
            // Keep ExoPlayer visible until the native engine has actually
            // rendered a valid frame. Attaching a Surface alone is not a handoff.
            attachPending = true
            attachGeneration = surfaceGeneration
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
