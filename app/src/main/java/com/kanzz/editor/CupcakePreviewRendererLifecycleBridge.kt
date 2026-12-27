package com.kanzz.editor

import android.os.Handler
import android.os.Looper
import android.view.Surface

/**
 * Executes lifecycle-controller effects and owns the generation mapping between
 * TextureHost leases and controller Surface generations.
 *
 * MainActivity enables this bridge for native scrub preview. ExoPlayer remains
 * visible until the native engine reports a successfully presented frame;
 * playback, lifecycle changes and fallback return ownership after native detach.
 */
internal class CupcakePreviewRendererLifecycleBridge(
    private val host: CupcakeScrubEngineTextureHost,
    private val adapter: CupcakeScrubEngineAdapter,
    private val controller: CupcakePreviewRendererLifecycleController =
        CupcakePreviewRendererLifecycleController(),
    private val visibility: RendererVisibility,
    private val mainHandler: Handler = Handler(Looper.getMainLooper()),
    private val onDiagnostic: (String) -> Unit = {},
    private val onPlaybackSurfaceAttached: (Long, Boolean) -> Unit = { _, _ -> },
    private val onPlaybackSurfaceLost: (Long) -> Unit = {}
) : CupcakeScrubEngineTextureHost.Listener {

    interface RendererVisibility {
        fun showExoPlayer()
        fun hideExoPlayer()
        fun showScrubEngine()
        fun hideScrubEngine()
    }

    private data class SurfaceLease(
        val hostGeneration: Long,
        val controllerGeneration: Long,
        val surface: Surface,
        var retired: Boolean = false
    )

    private val leasesByControllerGeneration = mutableMapOf<Long, SurfaceLease>()
    private val controllerGenerationByHostGeneration = mutableMapOf<Long, Long>()
    private var activeControllerGeneration = -1L
    private var closed = false
    private var closeCallback: (() -> Unit)? = null
    private var closeCallbackDelivered = false
    private val fallbackCallbacks = mutableListOf<() -> Unit>()

    private fun diagnostic(message: String) {
        runCatching { onDiagnostic(message) }
    }

    init {
        host.lifecycleListener = this
    }

    fun setFeatureEnabled(enabled: Boolean) = dispatch {
        execute(controller.setFeatureEnabled(enabled))
    }

    fun setEditorVisible(visible: Boolean) = dispatch {
        execute(controller.setEditorVisible(visible))
    }

    fun setActivityResumed(resumed: Boolean) = dispatch {
        execute(controller.setActivityResumed(resumed))
    }

    fun setPlaybackActive(active: Boolean) = dispatch {
        execute(controller.setPlaybackActive(active))
    }

    fun setPlaybackPilotEnabled(enabled: Boolean) = dispatch {
        diagnostic("PLAYBACK_PILOT_ENABLED enabled=$enabled")
        execute(controller.setPlaybackPilotEnabled(enabled))
    }

    fun setScrubGestureActive(active: Boolean) = dispatch {
        execute(controller.setScrubGestureActive(active))
    }

    /**
     * Stop native preview and invoke callbacks only after its Surface is detached.
     * This is the only safe point for MainActivity to issue the fallback ExoPlayer seek.
     */
    fun fallbackToExoPlayer(onDetached: () -> Unit) = dispatch {
        fallbackCallbacks += onDetached
        execute(controller.setScrubGestureActive(false))
        completeFallbackIfIdle()
    }

    private fun completeFallbackIfIdle() {
        val state = controller.snapshot()
        if (state.attachPending || state.detachPending || state.nativeAttached) return
        if (fallbackCallbacks.isEmpty()) return
        val callbacks = fallbackCallbacks.toList()
        fallbackCallbacks.clear()
        callbacks.forEach { it.invoke() }
    }

    /** Generation expected by onFrameRendered for the currently active Surface. */
    fun currentSurfaceGeneration(): Long = controller.snapshot().surfaceGeneration

    /**
     * Called by the scrub request owner after adapter.scrub reports a successful
     * frame. Stale or failed frames cannot switch the visible renderer.
     */
    fun onFrameRendered(generation: Long, success: Boolean) = dispatch {
        diagnostic("FRAME_CALLBACK generation=$generation success=$success")
        if (success) execute(controller.onEngineFrameReady(generation))
    }

    override fun onEngineSurfaceAvailable(surface: Surface, generation: Long) = dispatch {
        diagnostic("SURFACE_AVAILABLE hostGeneration=$generation valid=${surface.isValid} closed=$closed")
        if (closed) {
            surface.release()
            return@dispatch
        }

        val effects = controller.onSurfaceAvailable()
        val controllerGeneration = controller.snapshot().surfaceGeneration
        activeControllerGeneration = controllerGeneration
        val lease = SurfaceLease(generation, controllerGeneration, surface)
        leasesByControllerGeneration[controllerGeneration] = lease
        controllerGenerationByHostGeneration[generation] = controllerGeneration
        execute(effects)
    }

    override fun onEngineSurfaceDestroyed(generation: Long) = dispatch {
        val controllerGeneration = controllerGenerationByHostGeneration[generation]
            ?: return@dispatch
        val lease = leasesByControllerGeneration[controllerGeneration]
            ?: return@dispatch
        lease.retired = true
        runCatching { onPlaybackSurfaceLost(controllerGeneration) }
        if (activeControllerGeneration == controllerGeneration) {
            activeControllerGeneration = -1L
        }

        val effects = controller.onSurfaceDestroyed()
        execute(effects)

        // If this generation was neither attached nor in flight, native has
        // no reference to it and its retained TextureView lease can be released.
        val state = controller.snapshot()
        val isAttachInFlight = state.attachPending &&
            state.attachGeneration == controllerGeneration
        val isNativeAttached = state.nativeAttached &&
            state.nativeSurfaceGeneration == controllerGeneration
        if (!isAttachInFlight && !isNativeAttached) {
            releaseLease(controllerGeneration)
        }
    }

    private fun execute(effects: List<CupcakePreviewRendererLifecycleController.Effect>) {
        check(Looper.myLooper() == Looper.getMainLooper()) {
            "Renderer lifecycle effects must execute on the main thread"
        }
        effects.forEach { effect ->
            when (effect) {
                CupcakePreviewRendererLifecycleController.Effect.SHOW_EXOPLAYER ->
                    visibility.showExoPlayer()

                CupcakePreviewRendererLifecycleController.Effect.HIDE_EXOPLAYER ->
                    visibility.hideExoPlayer()

                CupcakePreviewRendererLifecycleController.Effect.SHOW_SCRUB_ENGINE ->
                    visibility.showScrubEngine()

                CupcakePreviewRendererLifecycleController.Effect.HIDE_SCRUB_ENGINE ->
                    visibility.hideScrubEngine()

                CupcakePreviewRendererLifecycleController.Effect.ATTACH_ENGINE_SURFACE ->
                    attachCurrentGeneration()

                CupcakePreviewRendererLifecycleController.Effect.DETACH_ENGINE_SURFACE ->
                    detachNativeGeneration()
            }
        }
    }

    private fun attachCurrentGeneration() {
        val generation = controller.snapshot().attachGeneration
        diagnostic("ATTACH_REQUEST controllerGeneration=$generation")
        val lease = leasesByControllerGeneration[generation]
        if (lease == null || lease.retired || !lease.surface.isValid) {
            execute(controller.onEngineAttached(false, generation))
            releaseLeaseIfRetired(generation)
            completeFallbackIfIdle()
            return
        }

        adapter.attachSurface(lease.surface) { success ->
            diagnostic("ATTACH_RESULT controllerGeneration=$generation success=$success")
            dispatch {
                if (closed) {
                    // Resolve the controller's pending attach first; otherwise
                    // close completion could wait forever on attachPending.
                    execute(controller.onEngineAttached(success, generation))
                    if (success) {
                        // Let the controller/bridge own the single detach request.
                        // Calling adapter.detachSurface directly here would race with
                        // DETACH_ENGINE_SURFACE emitted by setPlaybackActive(true)
                        // (or by onEngineAttached for a stale Surface generation).
                        execute(controller.setPlaybackActive(true))
                    } else {
                        releaseLeaseIfRetired(generation)
                        finishCloseIfIdle()
                    }
                    return@dispatch
                }

                val effects = controller.onEngineAttached(success, generation)
                if (!success) releaseLeaseIfRetired(generation)
                execute(effects)
                runCatching { onPlaybackSurfaceAttached(generation, success) }
                completeFallbackIfIdle()
            }
        }
    }

    private fun detachNativeGeneration() {
        val generation = controller.snapshot().nativeSurfaceGeneration
        diagnostic("DETACH_REQUEST controllerGeneration=$generation")
        adapter.detachSurface {
            diagnostic("DETACH_RESULT controllerGeneration=$generation")
            dispatch {
                // Always settle the controller's pending detach, including when
                // close() was requested while native detach was already in flight.
                // Otherwise finishCloseIfIdle() would see detachPending forever
                // and the owner could never safely release the adapter.
                val effects = controller.onEngineDetached()
                releaseLeaseIfRetired(generation)
                if (closed) {
                    finishCloseIfIdle()
                    return@dispatch
                }
                execute(effects)
                completeFallbackIfIdle()
            }
        }
    }

    private fun releaseLeaseIfRetired(controllerGeneration: Long) {
        val lease = leasesByControllerGeneration[controllerGeneration] ?: return
        if (lease.retired) releaseLease(controllerGeneration)
    }

    private fun releaseLease(controllerGeneration: Long) {
        val lease = leasesByControllerGeneration.remove(controllerGeneration) ?: return
        controllerGenerationByHostGeneration.remove(lease.hostGeneration)
        host.releaseAfterNativeDetach(lease.hostGeneration)
    }

    private inline fun dispatch(crossinline action: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            action()
        } else {
            mainHandler.post { action() }
        }
    }

    /**
     * Detach the listener and complete only after every in-flight native attach
     * or detach has settled. The owner may release the adapter in onClosed.
     */
    fun close(onClosed: (() -> Unit)? = null) = dispatch {
        if (closeCallback == null && !closeCallbackDelivered) closeCallback = onClosed
        if (!closed) {
            fallbackCallbacks.clear()
            // Keep receiving TextureView destruction callbacks until every native
            // attach/detach has settled. Clearing this listener here would make the
            // host release a retired SurfaceTexture while native may still use it.
            closed = true
        }
        val state = controller.snapshot()
        when {
            state.nativeAttached && !state.detachPending -> {
                // Route through the controller so ExoPlayer is not shown before detach.
                execute(controller.setPlaybackActive(true))
            }
            state.attachPending || state.detachPending -> Unit
            else -> {
                leasesByControllerGeneration.values.filter { it.retired }.toList()
                    .forEach { releaseLease(it.controllerGeneration) }
            }
        }
        completeFallbackIfIdle()
        finishCloseIfIdle()
    }

    private fun finishCloseIfIdle() {
        if (!closed || closeCallbackDelivered) return
        val state = controller.snapshot()
        if (state.attachPending || state.detachPending || state.nativeAttached) return
        leasesByControllerGeneration.values.filter { it.retired }.toList()
            .forEach { releaseLease(it.controllerGeneration) }
        // No native operation can still reference a host lease at this point.
        // It is now safe to stop receiving lifecycle callbacks from TextureView.
        host.lifecycleListener = null
        closeCallbackDelivered = true
        closeCallback?.invoke()
        closeCallback = null
    }

}
