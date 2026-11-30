package com.kanzz.editor

/**
 * Shader modes currently implemented by [GlTransitionPreviewView].
 *
 * This registry is intentionally pure Kotlin so the preview's supported
 * transition names can be tested without creating an EGL context.
 */
object GlTransitionPreviewMode {
    const val CROSSFADE = 0
    const val DIRECTIONAL_WIPE = 1
    const val PIXELIZE = 2
    const val CROSS_ZOOM = 3
    const val OUTLINE_TEAR = 4
    const val PAPER_LAYERS = 5
    const val WHIP_PAN = 6
    const val COLOR_DISTANCE = 7
    const val DOORWAY = 8
    const val ZOOM_IN_OUT = 9
    const val SIMPLE_ZOOM = 10
    const val STRATIFY = 11

    fun fromName(name: String?): Int = when (name) {
        "DirectionalWipe" -> DIRECTIONAL_WIPE
        "Pixelize" -> PIXELIZE
        "CrossZoom" -> CROSS_ZOOM
        "OutlineTear" -> OUTLINE_TEAR
        "PaperLayers" -> PAPER_LAYERS
        "WhipPan" -> WHIP_PAN
        "ColorDistance" -> COLOR_DISTANCE
        "Doorway" -> DOORWAY
        "ZoomInOut" -> ZOOM_IN_OUT
        "SimpleZoom" -> SIMPLE_ZOOM
        "Stratify" -> STRATIFY
        else -> CROSSFADE
    }

    fun isNativePreviewSupported(name: String?): Boolean =
        name == "Fade" ||
            name == "DirectionalWipe" ||
            name == "Pixelize" ||
            name == "CrossZoom" ||
            name == "OutlineTear" || name == "PaperLayers" ||
            name == "WhipPan" || name == "ColorDistance" ||
            name == "Doorway" || name == "ZoomInOut" ||
            name == "SimpleZoom" || name == "Stratify"
}
