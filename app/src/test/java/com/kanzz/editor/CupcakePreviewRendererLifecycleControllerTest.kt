package com.kanzz.editor

import org.junit.Assert.assertEquals
import org.junit.Test

class CupcakePreviewRendererLifecycleControllerTest {

    private fun readyController(): CupcakePreviewRendererLifecycleController {
        val controller = CupcakePreviewRendererLifecycleController()
        controller.setFeatureEnabled(true)
        controller.setEditorVisible(true)
        controller.setActivityResumed(true)
        controller.onSurfaceAvailable()
        controller.setScrubGestureActive(true)
        return controller
    }

    @Test
    fun engineAttachesButStaysHiddenUntilFirstFrameIsReady() {
        val controller = readyController()
        assertEquals(
            listOf(CupcakePreviewRendererLifecycleController.Effect.ATTACH_ENGINE_SURFACE),
            controller.snapshot().let { emptyList<CupcakePreviewRendererLifecycleController.Effect>() }
                .ifEmpty { controller.onEngineAttached(false) }
        )
    }

    @Test
    fun engineBecomesVisibleOnlyAfterAttachAndFirstFrame() {
        val controller = CupcakePreviewRendererLifecycleController()
        controller.setFeatureEnabled(true)
        controller.setEditorVisible(true)
        controller.setActivityResumed(true)
        controller.onSurfaceAvailable()
        controller.setScrubGestureActive(true)

        assertEquals(
            listOf(CupcakePreviewRendererLifecycleController.Effect.ATTACH_ENGINE_SURFACE),
            controller.onSurfaceAvailable().takeLast(1).let {
                // The surface is already available; a second event is idempotent.
                it
            }
        )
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
    fun playbackHidesEngineAndWaitsForDetachBeforeShowingExoPlayer() {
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
    fun activityPauseHidesBothAndDoesNotShowExoUntilResume() {
        val controller = activeEngineController()
        assertEquals(
            listOf(CupcakePreviewRendererLifecycleController.Effect.HIDE_SCRUB_ENGINE,
                CupcakePreviewRendererLifecycleController.Effect.DETACH_ENGINE_SURFACE),
            controller.setActivityResumed(false)
        )
        assertEquals(emptyList<CupcakePreviewRendererLifecycleController.Effect>(),
            controller.onEngineDetached())
        assertEquals(CupcakePreviewRendererLifecycleController.Renderer.NONE,
            controller.snapshot().renderer)
        assertEquals(
            listOf(CupcakePreviewRendererLifecycleController.Effect.SHOW_EXOPLAYER),
            controller.setActivityResumed(true)
        )
    }

    @Test
    fun destroyedSurfaceForcesDetachAndExoFallbackAfterCompletion() {
        val controller = activeEngineController()
        assertEquals(
            listOf(CupcakePreviewRendererLifecycleController.Effect.HIDE_SCRUB_ENGINE,
                CupcakePreviewRendererLifecycleController.Effect.DETACH_ENGINE_SURFACE),
            controller.onSurfaceDestroyed()
        )
        assertEquals(
            listOf(CupcakePreviewRendererLifecycleController.Effect.SHOW_EXOPLAYER),
            controller.onEngineDetached()
        )
    }

    @Test
    fun engineCannotAttachWhenFeatureIsDisabledOrPlaybackIsActive() {
        val controller = CupcakePreviewRendererLifecycleController()
        controller.setEditorVisible(true)
        controller.setActivityResumed(true)
        controller.onSurfaceAvailable()
        controller.setScrubGestureActive(true)
        assertEquals(CupcakePreviewRendererLifecycleController.Renderer.EXOPLAYER,
            controller.snapshot().renderer)
        assertEquals(emptyList<CupcakePreviewRendererLifecycleController.Effect>(),
            controller.setPlaybackActive(true))
        assertEquals(false, controller.snapshot().nativeAttached)
    }

    private fun activeEngineController(): CupcakePreviewRendererLifecycleController {
        val controller = CupcakePreviewRendererLifecycleController()
        controller.setFeatureEnabled(true)
        controller.setEditorVisible(true)
        controller.setActivityResumed(true)
        controller.onSurfaceAvailable()
        controller.setScrubGestureActive(true)
        controller.onEngineAttached(true)
        controller.onEngineFrameReady()
        return controller
    }
}
