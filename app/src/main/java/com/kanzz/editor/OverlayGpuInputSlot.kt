package com.kanzz.editor

import android.graphics.SurfaceTexture
import android.os.Handler
import android.os.Looper
import android.view.Surface

/**
 * One decoder input owned by the multi-input EGL render thread.
 *
 * The OES texture must already have been created and bound by the caller on
 * this same thread. SurfaceTexture updates, transform-matrix reads and release
 * are also restricted to the owner thread. The decoder-facing Surface may be
 * handed to Media3, but it must be detached from the player before [release].
 *
 * This class intentionally does not create an EGL context, draw, or alter the
 * production PlayerView path. It is the per-input resource primitive for the
 * isolated compositor rollout.
 */
internal class OverlayGpuInputSlot(
    val token: OverlayGpuInputRegistry.Token,
    private val ownerHandler: Handler,
    oesTextureId: Int,
    private val isCurrent: (OverlayGpuInputRegistry.Token) -> Boolean,
    private val onFrameAvailable: (OverlayGpuInputRegistry.Token) -> Unit
) {
    private val ownerLooper: Looper = ownerHandler.looper
    private var released = false
    private val transformMatrix = FloatArray(16)

    val surfaceTexture: SurfaceTexture
    val decoderSurface: Surface

    init {
        checkOwnerThread()
        require(oesTextureId > 0) { "A valid GL_TEXTURE_EXTERNAL_OES id is required" }

        // SurfaceTexture and Surface are created as one ownership unit.
        // If listener setup or Surface construction fails, release the
        // SurfaceTexture immediately instead of leaking a partially built slot.
        val createdTexture = SurfaceTexture(oesTextureId)
        try {
            createdTexture.setOnFrameAvailableListener(
                {
                    // A queued callback can arrive after a source replacement.
                    // Never let a stale generation schedule work for a reused slot.
                    if (!released && isCurrent(token)) {
                        onFrameAvailable(token)
                    }
                },
                ownerHandler
            )
            val createdSurface = Surface(createdTexture)
            surfaceTexture = createdTexture
            decoderSurface = createdSurface
        } catch (failure: Throwable) {
            runCatching { createdTexture.setOnFrameAvailableListener(null) }
            runCatching { createdTexture.release() }
            throw failure
        }
    }

    /** Must be called on the EGL owner thread after a current-frame callback. */
    fun updateTexImage(): FloatArray {
        checkOwnerThread()
        check(!released) { "Overlay GPU input slot is already released" }
        check(isCurrent(token)) { "Overlay GPU input slot token is stale" }
        surfaceTexture.updateTexImage()
        surfaceTexture.getTransformMatrix(transformMatrix)
        return transformMatrix.copyOf()
    }

    /**
     * Call only after the decoder has detached from [decoderSurface].
     * Releasing on the owner thread keeps SurfaceTexture teardown serialized
     * with updateTexImage() and all other GL input operations.
     */
    fun release() {
        checkOwnerThread()
        if (released) return
        released = true
        var firstFailure: Throwable? = null
        runCatching { surfaceTexture.setOnFrameAvailableListener(null) }
            .onFailure { firstFailure = it }
        runCatching { decoderSurface.release() }
            .onFailure { if (firstFailure == null) firstFailure = it }
        runCatching { surfaceTexture.release() }
            .onFailure { if (firstFailure == null) firstFailure = it }
        firstFailure?.let { throw it }
    }

    private fun checkOwnerThread() {
        check(Looper.myLooper() === ownerLooper) {
            "Overlay GPU input resources must be accessed on their EGL owner thread"
        }
    }
}
