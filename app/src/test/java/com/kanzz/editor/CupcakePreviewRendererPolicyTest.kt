package com.kanzz.editor

import org.junit.Assert.assertEquals
import org.junit.Test

class CupcakePreviewRendererPolicyTest {

    @Test
    fun nativeRendererRequiresFeaturePlaybackScrubSurfaceAndFirstFrame() {
        val eligible = CupcakePreviewRendererPolicy.Conditions(
            featureEnabled = true,
            playbackActive = false,
            scrubGestureActive = true,
            engineSurfaceAttached = true,
            engineFrameReady = true
        )
        assertEquals(
            CupcakePreviewRendererPolicy.Action.SHOW_SCRUB_ENGINE,
            CupcakePreviewRendererPolicy.decide(
                CupcakePreviewRendererPolicy.Renderer.EXOPLAYER,
                eligible
            )
        )
    }

    @Test
    fun disabledFeatureAlwaysKeepsExoPlayerAsRenderer() {
        val conditions = CupcakePreviewRendererPolicy.Conditions(
            featureEnabled = false,
            playbackActive = false,
            scrubGestureActive = true,
            engineSurfaceAttached = true,
            engineFrameReady = true
        )
        assertEquals(
            CupcakePreviewRendererPolicy.Action.KEEP_CURRENT,
            CupcakePreviewRendererPolicy.decide(
                CupcakePreviewRendererPolicy.Renderer.EXOPLAYER,
                conditions
            )
        )
    }

    @Test
    fun playbackStartRequiresNativeDetachBeforeExoFallback() {
        val conditions = CupcakePreviewRendererPolicy.Conditions(
            featureEnabled = true,
            playbackActive = true,
            scrubGestureActive = false,
            engineSurfaceAttached = true,
            engineFrameReady = true
        )
        assertEquals(
            CupcakePreviewRendererPolicy.Action.DETACH_ENGINE_BEFORE_SHOWING_EXOPLAYER,
            CupcakePreviewRendererPolicy.decide(
                CupcakePreviewRendererPolicy.Renderer.SCRUB_ENGINE,
                conditions
            )
        )
    }

    @Test
    fun missingResolvedTargetMustNotBeTreatedAsNativeEligible() {
        // A null timeline mapping is represented by the caller withholding
        // scrubGestureActive; empty timeline gaps therefore stay on ExoPlayer.
        val conditions = CupcakePreviewRendererPolicy.Conditions(
            featureEnabled = true,
            playbackActive = false,
            scrubGestureActive = false,
            engineSurfaceAttached = true,
            engineFrameReady = true
        )
        assertEquals(
            CupcakePreviewRendererPolicy.Action.KEEP_CURRENT,
            CupcakePreviewRendererPolicy.decide(
                CupcakePreviewRendererPolicy.Renderer.EXOPLAYER,
                conditions
            )
        )
    }
}
