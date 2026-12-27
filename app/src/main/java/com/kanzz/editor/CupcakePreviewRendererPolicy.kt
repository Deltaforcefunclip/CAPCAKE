package com.kanzz.editor

/**
 * Pure decision gate for the future preview renderer hand-off.
 *
 * The policy deliberately does not touch PlayerView or native surfaces. The
 * caller must finish native detach before making ExoPlayer visible again.
 */
internal object CupcakePreviewRendererPolicy {
    enum class Renderer { EXOPLAYER, SCRUB_ENGINE }

    enum class Action {
        KEEP_CURRENT,
        SHOW_SCRUB_ENGINE,
        DETACH_ENGINE_BEFORE_SHOWING_EXOPLAYER
    }

    data class Conditions(
        val featureEnabled: Boolean,
        val playbackActive: Boolean,
        val scrubGestureActive: Boolean,
        val engineSurfaceAttached: Boolean,
        val engineFrameReady: Boolean
    )

    fun decide(current: Renderer, conditions: Conditions): Action {
        val engineMayPresent =
            conditions.featureEnabled &&
            !conditions.playbackActive &&
            conditions.scrubGestureActive &&
            conditions.engineSurfaceAttached &&
            conditions.engineFrameReady

        return when {
            current == Renderer.EXOPLAYER && engineMayPresent ->
                Action.SHOW_SCRUB_ENGINE

            current == Renderer.SCRUB_ENGINE && !engineMayPresent ->
                Action.DETACH_ENGINE_BEFORE_SHOWING_EXOPLAYER

            else -> Action.KEEP_CURRENT
        }
    }
}
