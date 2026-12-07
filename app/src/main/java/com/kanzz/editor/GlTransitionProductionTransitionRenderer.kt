package com.kanzz.editor

import android.content.Context
import androidx.media3.common.util.UnstableApi
import androidx.media3.transformer.Composition
import androidx.media3.transformer.Transformer
import java.io.File

/**
 * Executes one real first-stage GL transition render.
 *
 * The intermediate file is intentionally rendered without target-FPS
 * aggregation. The final CUPCAKE composition remains responsible for the
 * single global frame-rate conversion across main video and overlays.
 */
@UnstableApi
object GlTransitionProductionTransitionRenderer {

    fun buildComposition(
        request: GlTransitionProductionRenderRequest
    ): Composition {
        require(request.durationMs > 0L) {
            "GL transition duration must be positive"
        }
        return GlTransitionFadeComposition.buildForAdjacentClips(
            outgoing = request.edit.outgoingClip,
            incoming = request.edit.incomingClip,
            outputWidth = request.outputWidth,
            outputHeight = request.outputHeight,
            requestedDurationMs = request.durationMs,
            targetFps = null,
            mappedEffects = request.mappedEffects,
            outgoingGeometry = request.outgoingGeometry,
            incomingGeometry = request.incomingGeometry,
            transitionName = request.edit.transitionName
        )
    }

    /**
     * Starts rendering an intermediate transition MP4 and returns the
     * Transformer so the caller can observe progress or cancel the operation.
     * The caller owns the output file and must delete it on failure/cancel.
     */
    fun start(
        context: Context,
        request: GlTransitionProductionRenderRequest,
        outputFile: File,
        listener: Transformer.Listener
    ): Transformer {
        require(outputFile.parentFile?.exists() == true) {
            "Transition output directory does not exist"
        }
        if (outputFile.exists() && !outputFile.delete()) {
            throw IllegalStateException("Cannot replace transition intermediate file")
        }

        val transformer = Transformer.Builder(context.applicationContext)
            .addListener(listener)
            .build()
        transformer.start(buildComposition(request), outputFile.absolutePath)
        return transformer
    }
}
