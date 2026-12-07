package com.kanzz.editor

/**
 * Pure geometry snapshot for a source clip rendered inside a GL transition.
 *
 * The matrix and crop bounds intentionally mirror the production export
 * transform order: fit-to-frame, image transform, then optional canvas crop.
 * Keeping this calculation free of Android graphics classes makes it testable
 * before the transition renderer is connected to production export.
 */
data class GlTransitionClipGeometrySpec(
    val frameAspect: Float,
    val outputAspect: Float,
    val scale: Float,
    val rotationDegrees: Float,
    val translateX: Float,
    val translateY: Float,
    /** Row-major 3x3 texture transform matrix. */
    val matrixValues: FloatArray,
    val cropLeft: Float,
    val cropRight: Float,
    val cropBottom: Float,
    val cropTop: Float,
    val appliesCanvasCrop: Boolean
)

object GlTransitionClipGeometry {

    fun build(
        clip: VideoClip,
        frameWidth: Int,
        frameHeight: Int,
        outputAspect: Float,
        previewScale: Float = 1f,
        previewRotation: Float = 0f,
        previewTranslateX: Float = 0f,
        previewTranslateY: Float = 0f,
        previewCoordinateWidth: Int = frameWidth,
        previewCoordinateHeight: Int = frameHeight,
        includePreviewTransform: Boolean? = null
    ): GlTransitionClipGeometrySpec? {
        if (frameWidth <= 0 || frameHeight <= 0 ||
            previewCoordinateWidth <= 0 || previewCoordinateHeight <= 0 ||
            !outputAspect.isFinite() || outputAspect <= 0f ||
            !previewScale.isFinite() || !previewRotation.isFinite() ||
            !previewTranslateX.isFinite() || !previewTranslateY.isFinite() ||
            !clip.transformScale.isFinite() || clip.transformScale <= 0f ||
            !clip.rotationDegrees.isFinite() ||
            !clip.transformX.isFinite() || !clip.transformY.isFinite()
        ) return null

        val frameW = frameWidth.toFloat()
        val frameH = frameHeight.toFloat()
        val frameAspect = frameW / frameH
        val hasCanvasRatio = kotlin.math.abs(outputAspect - frameAspect) > 0.0001f
        // Preview transforms are stored in preview pixels, while this matrix
        // is applied after each source has been normalized to export dimensions.
        // Keep translation in normalized preview coordinates and use export
        // aspect for rotation so 4:3/16:9 exports do not inherit PlayerView geometry.
        val usePreviewTransform = includePreviewTransform ?: hasCanvasRatio
        val scale = (if (usePreviewTransform) previewScale * clip.transformScale
            else clip.transformScale).coerceIn(0.35f, 5f)
        val rotation = (if (usePreviewTransform) previewRotation else 0f) + clip.rotationDegrees
        val radians = Math.toRadians(rotation.toDouble())
        val cosA = kotlin.math.cos(radians).toFloat()
        val sinA = kotlin.math.sin(radians).toFloat()
        val previewW = previewCoordinateWidth.toFloat()
        val previewH = previewCoordinateHeight.toFloat()
        val tx = 2f * (previewTranslateX + clip.transformX) / previewW
        val ty = -2f * (previewTranslateY + clip.transformY) / previewH
        val matrix = floatArrayOf(
            scale * cosA,
            scale * sinA / frameAspect,
            tx,
            -scale * sinA * frameAspect,
            scale * cosA,
            ty,
            0f, 0f, 1f
        )

        val halfX: Float
        val halfY: Float
        if (outputAspect < frameAspect) {
            halfX = (outputAspect / frameAspect).coerceIn(0.001f, 1f)
            halfY = 1f
        } else {
            halfX = 1f
            halfY = (frameAspect / outputAspect).coerceIn(0.001f, 1f)
        }
        if (matrix.any { !it.isFinite() }) return null

        return GlTransitionClipGeometrySpec(
            frameAspect = frameAspect,
            outputAspect = outputAspect,
            scale = scale,
            rotationDegrees = rotation,
            translateX = tx,
            translateY = ty,
            matrixValues = matrix,
            cropLeft = -halfX,
            cropRight = halfX,
            cropBottom = -halfY,
            cropTop = halfY,
            appliesCanvasCrop = hasCanvasRatio
        )
    }
}
