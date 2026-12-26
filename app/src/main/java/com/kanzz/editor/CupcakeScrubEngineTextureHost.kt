package com.kanzz.editor

import android.content.Context
import android.graphics.SurfaceTexture
import android.util.AttributeSet
import android.util.Log
import android.view.Surface
import android.view.TextureView

/**
 * Dedicated, opt-in preview surface for Cupcake Scrub Engine.
 *
 * This view is intentionally not wired into MainActivity yet. It must never
 * share PlayerView's Surface. TextureView's SurfaceTexture is retained after
 * destruction until the engine worker confirms native detach, preventing the
 * native renderer from observing a released SurfaceTexture.
 */
class CupcakeScrubEngineTextureHost @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
    private val adapter: CupcakeScrubEngineAdapter
) : TextureView(context, attrs, defStyleAttr), TextureView.SurfaceTextureListener {

    @Volatile
    private var engineSurface: Surface? = null

    init {
        surfaceTextureListener = this
        isOpaque = true
        visibility = GONE
    }

    override fun onSurfaceTextureAvailable(
        surfaceTexture: SurfaceTexture,
        width: Int,
        height: Int
    ) {
        val surface = Surface(surfaceTexture)
        engineSurface = surface
        adapter.attachSurface(surface) { attached ->
            if (engineSurface !== surface) return@attachSurface
            if (attached) {
                Log.i(TAG, "ENGINE_TEXTURE_SURFACE_ATTACHED width=$width height=$height")
            } else {
                Log.e(TAG, "ENGINE_TEXTURE_SURFACE_ATTACH_FAILED")
                engineSurface = null
                surface.release()
            }
        }
    }

    override fun onSurfaceTextureSizeChanged(
        surface: SurfaceTexture,
        width: Int,
        height: Int
    ) {
        // The native EGL output follows the SurfaceTexture dimensions.
    }

    override fun onSurfaceTextureDestroyed(surfaceTexture: SurfaceTexture): Boolean {
        val ownedSurface = engineSurface
        engineSurface = null

        // Return false: ownership of SurfaceTexture stays with this host until
        // the serialized native detach has completed on the engine worker.
        adapter.detachSurface {
            try {
                ownedSurface?.release()
            } finally {
                surfaceTexture.release()
                Log.i(TAG, "ENGINE_TEXTURE_SURFACE_DETACHED")
            }
        }
        return false
    }

    override fun onSurfaceTextureUpdated(surface: SurfaceTexture) = Unit

    private companion object {
        const val TAG = "CupcakeScrubTextureHost"
    }
}
