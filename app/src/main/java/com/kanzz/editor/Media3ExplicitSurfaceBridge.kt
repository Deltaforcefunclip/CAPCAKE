package com.kanzz.editor

import android.util.Size
import android.view.Surface
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.video.MediaCodecVideoRenderer

/**
 * Isolated adapter for testing an explicit decoder output Surface with Media3.
 *
 * This adapter is intentionally not wired into MainActivity or production
 * Overlay sessions. Callers must keep the existing PlayerView path active as
 * their fallback and must detach before releasing the supplied Surface.
 *
 * All methods must run on ExoPlayer.applicationLooper. The Media3 video
 * effects chain must have been configured before attach(), and the renderer
 * must be the default MediaCodecVideoRenderer.
 */
@UnstableApi
internal class Media3ExplicitSurfaceBridge(
    private val player: ExoPlayer
) {
    private var attachedSurface: Surface? = null
    private var attachedRenderer: Renderer? = null
    private var generation: Long = 0L

    val isAttached: Boolean
        get() = attachedSurface != null

    /**
     * Routes the existing player to [surface] and supplies the output size
     * required by Media3 when video effects are enabled with a direct Surface.
     *
     * This does not create a decoder/player and does not alter video effects.
     */
    fun attach(
        surface: Surface,
        outputWidth: Int,
        outputHeight: Int,
        effectsConfigured: Boolean
    ): Long {
        checkApplicationThread()
        check(effectsConfigured) {
            "Configure the Media3 video effects pipeline before explicit Surface output"
        }
        require(surface.isValid) { "Explicit video output Surface is invalid" }
        require(outputWidth > 0 && outputHeight > 0) {
            "Explicit video output dimensions must be positive"
        }
        check(player.isCommandAvailable(Player.COMMAND_SET_VIDEO_SURFACE)) {
            "Player does not expose COMMAND_SET_VIDEO_SURFACE"
        }
        check(attachedSurface == null) {
            "Detach the current explicit Surface before attaching another"
        }

        val renderer = findDefaultVideoRenderer()
        val nextGeneration = ++generation

        // The output resolution message is sent after the effect pipeline has
        // already been configured by the caller, as required by Media3.
        // Record ownership immediately after ExoPlayer accepts the Surface.
        // If the resolution message fails, callers must still be able to detach
        // safely instead of assuming the Surface was never attached.
        player.setVideoSurface(surface)
        attachedSurface = surface
        attachedRenderer = renderer
        try {
            val resolutionDelivered = player.createMessage(renderer)
                .setType(Renderer.MSG_SET_VIDEO_OUTPUT_RESOLUTION)
                .setPayload(Size(outputWidth, outputHeight))
                .send()
                .blockUntilDelivered(DETACH_CONFIRM_TIMEOUT_MS)
            check(resolutionDelivered) {
                "Media3 renderer did not confirm the explicit output resolution"
            }
        } catch (failure: Throwable) {
            // Keep the attached state: the output change may already have
            // reached the playback thread, so releasing the Surface is unsafe.
            throw failure
        }
        return nextGeneration
    }

    /**
     * Clears the player's reference and waits for the video renderer to process
     * a final null-output message before the caller releases the Surface.
     *
     * The Surface itself is owned by the caller and is never released here.
     */
    fun detach(): Boolean {
        checkApplicationThread()
        val renderer = attachedRenderer ?: return false

        // Clear ExoPlayer's tracked output first, then enqueue a renderer barrier.
        player.setVideoSurface(null)
        val outputCleared = try {
            player.createMessage(renderer)
                .setType(Renderer.MSG_SET_VIDEO_OUTPUT)
                .setPayload(null)
                .send()
                .blockUntilDelivered(DETACH_CONFIRM_TIMEOUT_MS)
        } catch (_: java.util.concurrent.TimeoutException) {
            false
        } catch (interrupted: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }

        // A canceled renderer message is not proof that the decoder has
        // stopped referencing the Surface. Keep ownership recorded so callers
        // cannot mistake an unconfirmed detach for a safe-to-release state.
        if (!outputCleared) return false

        attachedSurface = null
        attachedRenderer = null
        generation++
        return true
    }

    /** Invalidates this adapter after its player has been released. */
    fun invalidateAfterPlayerRelease() {
        checkApplicationThread()
        check(attachedSurface == null) {
            "Detach the explicit Surface before invalidating the player bridge"
        }
        attachedRenderer = null
        generation++
    }

    private fun findDefaultVideoRenderer(): Renderer {
        for (index in 0 until player.rendererCount) {
            if (player.getRendererType(index) == androidx.media3.common.C.TRACK_TYPE_VIDEO) {
                val renderer = player.getRenderer(index)
                check(renderer is MediaCodecVideoRenderer) {
                    "Explicit Surface effects require the default MediaCodecVideoRenderer"
                }
                return renderer
            }
        }
        error("No video renderer is available on this player")
    }

    private fun checkApplicationThread() {
        check(android.os.Looper.myLooper() === player.applicationLooper) {
            "Media3 explicit Surface operations must run on ExoPlayer.applicationLooper"
        }
    }

    private companion object {
        const val DETACH_CONFIRM_TIMEOUT_MS = 2_000L
    }
}
