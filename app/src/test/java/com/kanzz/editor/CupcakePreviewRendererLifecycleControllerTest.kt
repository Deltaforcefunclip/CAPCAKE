package com.kanzz.editor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class CupcakePreviewRendererLifecycleControllerTest {

    @Test
    fun engineAttachesButStaysHiddenUntilFirstFrameIsReady() {
        val controller = readyForScrub()
        assertEquals(true, controller.snapshot().attachPending)
        assertEquals(CupcakePreviewRendererLifecycleController.Renderer.EXOPLAYER,
            controller.snapshot().renderer)

        assertEquals(emptyList<CupcakePreviewRendererLifecycleController.Effect>(),
            controller.onEngineAttached(true))
        assertEquals(CupcakePreviewRendererLifecycleController.Renderer.EXOPLAYER,
            controller.snapshot().renderer)
        assertEquals(
            listOf(
                CupcakePreviewRendererLifecycleController.Effect.HIDE_EXOPLAYER,
                CupcakePreviewRendererLifecycleController.Effect.SHOW_SCRUB_ENGINE
            ),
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
    fun failedNativeAttachFallsBackToExoWithoutRetryLoop() {
        val controller = readyForScrub()
        assertEquals(
            emptyList<CupcakePreviewRendererLifecycleController.Effect>(),
            controller.onEngineAttached(false)
        )
        assertEquals(CupcakePreviewRendererLifecycleController.Renderer.EXOPLAYER,
            controller.snapshot().renderer)
        assertFalse(controller.snapshot().attachPending)
        assertFalse(controller.snapshot().nativeAttached)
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
    fun canceledScrubWaitsForInFlightAttachThenDetachesBeforeExoFallback() {
        val controller = readyForScrub()
        assertEquals(emptyList<CupcakePreviewRendererLifecycleController.Effect>(),
            controller.setScrubGestureActive(false))
        assertEquals(true, controller.snapshot().attachPending)

        assertEquals(
            listOf(CupcakePreviewRendererLifecycleController.Effect.DETACH_ENGINE_SURFACE),
            controller.onEngineAttached(true)
        )
        assertEquals(
            emptyList<CupcakePreviewRendererLifecycleController.Effect>(),
            controller.onEngineDetached()
        )
    }

    @Test
    fun surfaceRecreatedWhileAttachIsPendingDetachesOldSurfaceBeforeNewAttach() {
        val controller = readyForScrub()
        val oldGeneration = controller.snapshot().attachGeneration

        assertEquals(emptyList<CupcakePreviewRendererLifecycleController.Effect>(),
            controller.onSurfaceDestroyed())
        assertEquals(emptyList<CupcakePreviewRendererLifecycleController.Effect>(),
            controller.onSurfaceAvailable())

        assertEquals(
            listOf(CupcakePreviewRendererLifecycleController.Effect.DETACH_ENGINE_SURFACE),
            controller.onEngineAttached(true, oldGeneration)
        )
        assertEquals(true, controller.snapshot().detachPending)

        assertEquals(
            listOf(CupcakePreviewRendererLifecycleController.Effect.ATTACH_ENGINE_SURFACE),
            controller.onEngineDetached()
        )
        assertEquals(controller.snapshot().surfaceGeneration,
            controller.snapshot().attachGeneration)
    }

    @Test
    fun editorCloseWhileDetachIsPendingSettlesNativeOwnershipWithoutShowingRenderer() {
        val controller = activeEngineController()

        assertEquals(
            listOf(
                CupcakePreviewRendererLifecycleController.Effect.HIDE_SCRUB_ENGINE,
                CupcakePreviewRendererLifecycleController.Effect.DETACH_ENGINE_SURFACE
            ),
            controller.setEditorVisible(false)
        )
        assertEquals(true, controller.snapshot().detachPending)

        assertEquals(
            emptyList<CupcakePreviewRendererLifecycleController.Effect>(),
            controller.onEngineDetached()
        )
        assertFalse(controller.snapshot().detachPending)
        assertFalse(controller.snapshot().nativeAttached)
        assertEquals(CupcakePreviewRendererLifecycleController.Renderer.NONE,
            controller.snapshot().renderer)
    }

    @Test
    fun lateFrameFromDestroyedSurfaceCannotActivateRenderer() {
        val controller = activeEngineController()
        val oldGeneration = controller.snapshot().nativeSurfaceGeneration

        assertEquals(
            listOf(
                CupcakePreviewRendererLifecycleController.Effect.HIDE_SCRUB_ENGINE,
                CupcakePreviewRendererLifecycleController.Effect.DETACH_ENGINE_SURFACE
            ),
            controller.onSurfaceDestroyed()
        )
        assertEquals(emptyList<CupcakePreviewRendererLifecycleController.Effect>(),
            controller.onEngineFrameReady(oldGeneration))
        assertEquals(CupcakePreviewRendererLifecycleController.Renderer.NONE,
            controller.snapshot().renderer)
    }


    @Test
    fun staleAttachFailureImmediatelySchedulesAttachForReplacementSurface() {
        val controller = readyForScrub()
        val oldGeneration = controller.snapshot().attachGeneration

        controller.onSurfaceDestroyed()
        controller.onSurfaceAvailable()
        val newGeneration = controller.snapshot().surfaceGeneration

        assertEquals(
            listOf(CupcakePreviewRendererLifecycleController.Effect.ATTACH_ENGINE_SURFACE),
            controller.onEngineAttached(false, oldGeneration)
        )
        assertEquals(true, controller.snapshot().attachPending)
        assertEquals(newGeneration, controller.snapshot().attachGeneration)
        assertFalse(controller.snapshot().nativeAttached)
    }

    @Test
    fun duplicateLateAttachCallbackCannotCompleteReplacementAttach() {
        val controller = readyForScrub()
        val oldGeneration = controller.snapshot().attachGeneration

        controller.onSurfaceDestroyed()
        controller.onSurfaceAvailable()
        controller.onEngineAttached(true, oldGeneration)
        assertEquals(
            listOf(CupcakePreviewRendererLifecycleController.Effect.ATTACH_ENGINE_SURFACE),
            controller.onEngineDetached()
        )
        val newGeneration = controller.snapshot().attachGeneration

        assertEquals(emptyList<CupcakePreviewRendererLifecycleController.Effect>(),
            controller.onEngineAttached(false, oldGeneration))
        assertEquals(true, controller.snapshot().attachPending)
        assertEquals(newGeneration, controller.snapshot().attachGeneration)

        assertEquals(emptyList<CupcakePreviewRendererLifecycleController.Effect>(),
            controller.onEngineAttached(true, newGeneration))
        assertEquals(
            listOf(
                CupcakePreviewRendererLifecycleController.Effect.HIDE_EXOPLAYER,
                CupcakePreviewRendererLifecycleController.Effect.SHOW_SCRUB_ENGINE
            ),
            controller.onEngineFrameReady(newGeneration)
        )
    }

    @Test
    fun playbackPilotDisabledKeepsExistingPlaybackHandoffUnchanged() {
        val controller = activeEngineController()
        assertEquals(
            listOf(
                CupcakePreviewRendererLifecycleController.Effect.HIDE_SCRUB_ENGINE,
                CupcakePreviewRendererLifecycleController.Effect.DETACH_ENGINE_SURFACE
            ),
            controller.setPlaybackActive(true)
        )
        assertEquals(
            listOf(CupcakePreviewRendererLifecycleController.Effect.SHOW_EXOPLAYER),
            controller.onEngineDetached()
        )
    }

    @Test
    fun playbackPilotCanKeepNativeSurfaceUntilFirstPlaybackFrame() {
        val controller = CupcakePreviewRendererLifecycleController()
        controller.setFeatureEnabled(true)
        controller.setEditorVisible(true)
        controller.setActivityResumed(true)
        controller.onSurfaceAvailable()
        controller.setPlaybackPilotEnabled(true)

        assertEquals(
            listOf(CupcakePreviewRendererLifecycleController.Effect.ATTACH_ENGINE_SURFACE),
            controller.setPlaybackActive(true)
        )
        assertEquals(CupcakePreviewRendererLifecycleController.Renderer.EXOPLAYER,
            controller.snapshot().renderer)
        assertEquals(emptyList<CupcakePreviewRendererLifecycleController.Effect>(),
            controller.onEngineAttached(true))
        assertEquals(
            listOf(
                CupcakePreviewRendererLifecycleController.Effect.HIDE_EXOPLAYER,
                CupcakePreviewRendererLifecycleController.Effect.SHOW_SCRUB_ENGINE
            ),
            controller.onEngineFrameReady()
        )

        assertEquals(
            listOf(
                CupcakePreviewRendererLifecycleController.Effect.HIDE_SCRUB_ENGINE,
                CupcakePreviewRendererLifecycleController.Effect.DETACH_ENGINE_SURFACE
            ),
            controller.setActivityResumed(false)
        )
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
