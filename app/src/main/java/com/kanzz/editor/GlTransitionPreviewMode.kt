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

    fun fromName(name: String?): Int = when (name) {
        "DirectionalWipe" -> DIRECTIONAL_WIPE
        "Pixelize" -> PIXELIZE
        "CrossZoom" -> CROSS_ZOOM
        else -> CROSSFADE
    }

    fun isNativePreviewSupported(name: String?): Boolean =
        name == "Fade" ||
            name == "DirectionalWipe" ||
            name == "Pixelize" ||
            name == "CrossZoom"
}
