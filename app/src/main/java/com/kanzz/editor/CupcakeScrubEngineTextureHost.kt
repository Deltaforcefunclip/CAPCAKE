package com.kanzz.editor

import android.content.Context
import android.graphics.SurfaceTexture
import android.util.AttributeSet
import android.util.Log
import android.view.Surface
import android.view.TextureView

/**
 * Surface host for the native scrub-preview lifecycle bridge.
 *
 * This view owns Surface/SurfaceTexture objects, but never attaches or detaches
 * them to the native engine directly. Only the lifecycle bridge may do that in
 * response to controller effects. A destroyed SurfaceTexture is retained until
 * the bridge confirms that native detach for its generation has completed.
 */
class CupcakeScrubEngineTextureHost(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : TextureView(context, attrs, defStyleAttr), TextureView.SurfaceTextureListener {

    interface Listener {
        fun onEngineSurfaceAvailable(surface: Surface, generation: Long)
        fun onEngineSurfaceDestroyed(generation: Long)
    }

    private data class SurfaceLease(
        val surface: Surface,
        val surfaceTexture: SurfaceTexture,
        val generation: Long,
        var retired: Boolean = false
    )

    var lifecycleListener: Listener? = null

    private val leases = mutableMapOf<Long, SurfaceLease>()
    private var currentLease: SurfaceLease? = null
    private var nextGeneration = 0L

    init {
        surfaceTextureListener = this
        // Keep the TextureView attached/visible so Android can provision a Surface,
        // while remaining fully transparent until a native frame is approved.
        isOpaque = false
        alpha = 0f
        visibility = VISIBLE
    }

    override fun onSurfaceTextureAvailable(
        surfaceTexture: SurfaceTexture,
        width: Int,
        height: Int
    ) {
        val lease = SurfaceLease(
            surface = Surface(surfaceTexture),
            surfaceTexture = surfaceTexture,
            generation = ++nextGeneration
        )
        currentLease = lease
        leases[lease.generation] = lease

        Log.i(TAG, "ENGINE_TEXTURE_SURFACE_AVAILABLE generation=${lease.generation} width=$width height=$height")
        // Deliberately passive: no adapter/JNI attach is performed here.
        lifecycleListener?.onEngineSurfaceAvailable(lease.surface, lease.generation)
    }

    override fun onSurfaceTextureSizeChanged(
        surface: SurfaceTexture,
        width: Int,
        height: Int
    ) {
        // The lifecycle bridge may add a resize effect later if native EGL needs it.
    }

    override fun onSurfaceTextureDestroyed(surfaceTexture: SurfaceTexture): Boolean {
        val lease = currentLease
        currentLease = null

        if (lease == null || lease.surfaceTexture !== surfaceTexture) {
            Log.w(TAG, "ENGINE_TEXTURE_SURFACE_DESTROYED_WITHOUT_LEASE")
            // No lease is held by this host, so let TextureView release it.
            return true
        }

        lease.retired = true
        Log.i(TAG, "ENGINE_TEXTURE_SURFACE_RETIRED generation=${lease.generation}")
        val listener = lifecycleListener
        if (listener == null) {
            // No bridge can have attached this lease to native; release our
            // Surface wrapper and let TextureView release its SurfaceTexture.
            leases.remove(lease.generation)
            lease.surface.release()
            Log.i(TAG, "ENGINE_TEXTURE_SURFACE_RELEASED_WITHOUT_BRIDGE generation=${lease.generation}")
            return true
        }

        listener.onEngineSurfaceDestroyed(lease.generation)

        // The host retains both objects. The lifecycle bridge must call
        // releaseAfterNativeDetach(generation) only after native detach has
        // completed, or immediately if the controller confirms it was never attached.
        return false
    }

    override fun onSurfaceTextureUpdated(surface: SurfaceTexture) = Unit

    /**
     * Release a retired lease after native detach has completed for its generation.
     * Returns false for an unknown, active, or already released generation.
     */
    fun releaseAfterNativeDetach(generation: Long): Boolean {
        val lease = leases[generation] ?: return false
        if (!lease.retired) return false

        leases.remove(generation)
        try {
            lease.surface.release()
        } finally {
            lease.surfaceTexture.release()
        }
        Log.i(TAG, "ENGINE_TEXTURE_SURFACE_RELEASED generation=$generation")
        return true
    }

    private companion object {
        const val TAG = "CupcakeScrubTextureHost"
    }
}
