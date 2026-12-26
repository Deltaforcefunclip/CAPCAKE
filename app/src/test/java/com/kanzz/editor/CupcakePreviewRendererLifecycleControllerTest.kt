package com.kanzz.editor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class CupcakePreviewRendererLifecycleControllerTest {

    @Test
    fun engineAttachesButStaysHiddenUntilFirstFrameIsReady() {
        val controller = readyForScrub()
        assertEquals(true, controller.snapshot().attachPending)
        assertEquals(CupcakePreviewRendererLifecycleController.Renderer.NONE,
            controller.snapshot().renderer)

        assertEquals(emptyList<CupcakePreviewRendererLifecycleController.Effect>(),
            controller.onEngineAttached(true))
        assertEquals(CupcakePreviewRendererLifecycleController.Renderer.NONE,
            controller.snapshot().renderer)
        assertEquals(
            listOf(CupcakePreviewRendererLifecycleController.Effect.SHOW_SCRUB_ENGINE),
            controller.onEngineFrameReady()
        )
    }

    @Test
    fun playbackDetachesEngineBeforeShowingExoPlayer() {
        val controller = activeEngineController()
        assertEquals(
            listOf(
                CupcakePreviewRendererLifecycleController.Effect.HIDE_SCRUB_ENGINE,
                CupcakePreviewRendererLifecycleController.Effect.DETACH_ENGINE_SURFACE
            ),
            controller.setPlaybackActive(true)
        )
        assertEquals(CupcakePreviewRendererLifecycleController.Renderer.NONE,
            controller.snapshot().renderer)
        assertEquals(
            listOf(CupcakePreviewRendererLifecycleController.Effect.SHOW_EXOPLAYER),
            controller.onEngineDetached()
        )
    }

    @Test
    fun activityPauseDetachesEngineAndResumeFallsBackToExoPlayer() {
        val controller = activeEngineController()
        assertEquals(
            listOf(
                CupcakePreviewRendererLifecycleController.Effect.HIDE_SCRUB_ENGINE,
                CupcakePreviewRendererLifecycleController.Effect.DETACH_ENGINE_SURFACE
            ),
            controller.setActivityResumed(false)
        )
        assertEquals(emptyList<CupcakePreviewRendererLifecycleController.Effect>(),
            controller.onEngineDetached())
        assertEquals(
            listOf(CupcakePreviewRendererLifecycleController.Effect.SHOW_EXOPLAYER),
            controller.setActivityResumed(true)
        )
    }

    @Test
    fun destroyedSurfaceDetachesEngineBeforeExoFallback() {
        val controller = activeEngineController()
        assertEquals(
            listOf(
                CupcakePreviewRendererLifecycleController.Effect.HIDE_SCRUB_ENGINE,
                CupcakePreviewRendererLifecycleController.Effect.DETACH_ENGINE_SURFACE
            ),
            controller.onSurfaceDestroyed()
        )
        assertEquals(
            listOf(CupcakePreviewRendererLifecycleController.Effect.SHOW_EXOPLAYER),
            controller.onEngineDetached()
        )
        assertFalse(controller.snapshot().surfaceAvailable)
    }

    @Test
    fun disabledFeatureNeverAttachesEngine() {
        val controller = CupcakePreviewRendererLifecycleController()
        controller.setEditorVisible(true)
        controller.setActivityResumed(true)
        controller.onSurfaceAvailable()
        assertEquals(CupcakePreviewRendererLifecycleController.Renderer.EXOPLAYER,
            controller.snapshot().renderer)
        assertFalse(controller.snapshot().nativeAttached)
        assertFalse(controller.snapshot().attachPending)
    }

    @Test
    fun leavingScrubWithoutEngineAttachedKeepsExoPlayerVisible() {
        val controller = readyForScrub()
        assertEquals(emptyList<CupcakePreviewRendererLifecycleController.Effect>(),
            controller.setScrubGestureActive(false))
        assertEquals(CupcakePreviewRendererLifecycleController.Renderer.EXOPLAYER,
            controller.snapshot().renderer)
    }

    private fun readyForScrub(): CupcakePreviewRendererLifecycleController {
        val controller = CupcakePreviewRendererLifecycleController()
        controller.setFeatureEnabled(true)
        controller.setEditorVisible(true)
        controller.setActivityResumed(true)
        controller.onSurfaceAvailable()
        controller.setScrubGestureActive(true)
        return controller
    }

    private fun activeEngineController(): CupcakePreviewRendererLifecycleController {
        val controller = readyForScrub()
        controller.onEngineAttached(true)
        controller.onEngineFrameReady()
        return controller
    }
}
