package com.kanzz.editor

/**
 * Square coordinate frame matching CAPCAKE's square preview canvas.
 *
 * The longest export-canvas edge defines the pixel density. Keeping this
 * reference independent from the selected output aspect prevents FIT from
 * changing the visible overlay scale between landscape, square and portrait.
 */
internal object OverlayExportCoordinateSpace {
    data class ReferenceFrame(val width: Int, val height: Int)

    fun referenceFrameSize(canvasWidth: Int, canvasHeight: Int): ReferenceFrame {
        val side = maxOf(canvasWidth, canvasHeight).coerceAtLeast(2)
        return ReferenceFrame(side, side)
    }
}
