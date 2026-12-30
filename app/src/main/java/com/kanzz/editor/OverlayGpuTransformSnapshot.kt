package com.kanzz.editor

import android.graphics.Rect
import androidx.media3.ui.PlayerView
import kotlin.math.abs

/**
 * Read-only bridge from the production PlayerView transform to the GPU preview.
 *
 * IMPORTANT:
 * - Does not recalculate or modify CUPCAKE transform/export geometry.
 * - Samples the already-resolved PlayerView properties after
 *   applyOverlayPreviewTransform() and applyOverlayPreviewCropClip().
 * - A snapshot is rejected when PlayerView has a non-uniform scale that the
 *   current GPU shader cannot represent exactly.
 *
 * This is an audit/integration boundary only. Production continues rendering
 * through PlayerView until the multi-layer compositor has passed device tests.
 */
internal data class OverlayGpuTransformSnapshot(
    val sourceWidth: Int,
    val sourceHeight: Int,
    val canvasWidth: Int,
    val canvasHeight: Int,
    val fittedViewWidth: Int,
    val fittedViewHeight: Int,
    val opacity: Float,
    val scale: Float,
    val rotationDegrees: Float,
    val translationXPx: Float,
    val translationYPx: Float,
    val cropLeft: Float,
    val cropTop: Float,
    val cropRight: Float,
    val cropBottom: Float,
    val representableByCurrentGpuShader: Boolean
) {
    /**
     * Pushes the exact resolved values into the existing experimental GPU view.
     * Call only on the UI thread; OverlayGpuPreviewView marshals GL work itself.
     */
    fun applyTo(target: OverlayGpuPreviewView) {
        check(representableByCurrentGpuShader) {
            "Non-uniform PlayerView scale cannot be represented by current Overlay GPU shader"
        }
        target.setSourceSize(sourceWidth, sourceHeight)
        target.setLayerTransform(
            opacity = opacity,
            scale = scale,
            rotationDegrees = rotationDegrees,
            translationXPx = translationXPx,
            translationYPx = translationYPx,
            cropLeft = cropLeft,
            cropTop = cropTop,
            cropRight = cropRight,
            cropBottom = cropBottom
        )
    }

    companion object {
        /**
         * Captures the production PlayerView after its normal layout/transform
         * code has run. No production transform formula is duplicated here.
         */
        fun capture(
            view: PlayerView,
            sourceWidth: Int,
            sourceHeight: Int,
            canvasWidth: Int,
            canvasHeight: Int
        ): OverlayGpuTransformSnapshot? {
            if (sourceWidth <= 0 || sourceHeight <= 0 ||
                canvasWidth <= 0 || canvasHeight <= 0 ||
                view.width <= 0 || view.height <= 0
            ) return null

            val scaleX = view.scaleX
            val scaleY = view.scaleY
            val uniformScale = abs(scaleX - scaleY) <= SCALE_EPSILON
            val bounds: Rect? = view.clipBounds

            val left = bounds?.left?.toFloat()?.div(view.width)?.coerceIn(0f, 1f) ?: 0f
            val top = bounds?.top?.toFloat()?.div(view.height)?.coerceIn(0f, 1f) ?: 0f
            val right = bounds?.let {
                (1f - it.right.toFloat() / view.width).coerceIn(0f, 1f)
            } ?: 0f
            val bottom = bounds?.let {
                (1f - it.bottom.toFloat() / view.height).coerceIn(0f, 1f)
            } ?: 0f

            return OverlayGpuTransformSnapshot(
                sourceWidth = sourceWidth,
                sourceHeight = sourceHeight,
                canvasWidth = canvasWidth,
                canvasHeight = canvasHeight,
                fittedViewWidth = view.width,
                fittedViewHeight = view.height,
                opacity = view.alpha.coerceIn(0f, 1f),
                scale = ((scaleX + scaleY) * 0.5f).coerceAtLeast(0.0001f),
                rotationDegrees = view.rotation,
                translationXPx = view.translationX,
                translationYPx = view.translationY,
                cropLeft = left,
                cropTop = top,
                cropRight = right,
                cropBottom = bottom,
                representableByCurrentGpuShader = uniformScale &&
                    scaleX.isFinite() && scaleY.isFinite() &&
                    view.rotation.isFinite() &&
                    view.translationX.isFinite() && view.translationY.isFinite()
            )
        }

        private const val SCALE_EPSILON = 0.0005f
    }
}
