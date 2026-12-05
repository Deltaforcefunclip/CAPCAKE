package com.kanzz.editor

/**
 * Canonical registry for every transition selectable by the editor.
 *
 * The registry is the single source of truth for preset identity and backend
 * support. Rendering remains delegated to the existing preview/export adapters
 * until both adapters can be switched together without changing export timing.
 */
enum class TransitionBackend {
    NONE,
    BUILT_IN_CLIP_EFFECT,
    GL_TWO_SOURCE
}

data class TransitionPreset(
    val id: String,
    val title: String,
    val backend: TransitionBackend,
    val builtInType: VideoTransition.Type? = null,
    val glTransitionName: String? = null,
    val defaultDurationMs: Long = 500L
)

object TransitionEngineCatalog {
    const val BUILT_IN_ZOOM_IN_FADE = "builtin.zoom_in_fade"

    /** GL presets supported by both the current native preview and export path. */
    val supportedGlPresetNames: Set<String> = linkedSetOf(
        "Fade",
        "DirectionalWipe",
        "Pixelize",
        "CrossZoom",
        "OutlineTear",
        "PaperLayers",
        "WhipPan",
        "ColorDistance",
        "Doorway",
        "ZoomInOut",
        "SimpleZoom",
        "Stratify"
    )

    val presets: List<TransitionPreset> by lazy {
        buildList {
            add(
                TransitionPreset(
                    id = "none",
                    title = "Tanpa transisi",
                    backend = TransitionBackend.NONE,
                    defaultDurationMs = 500L
                )
            )
            add(
                TransitionPreset(
                    id = BUILT_IN_ZOOM_IN_FADE,
                    title = "Zoom In + Fade",
                    backend = TransitionBackend.BUILT_IN_CLIP_EFFECT,
                    builtInType = VideoTransition.Type.PULL_IN
                )
            )
            GlTransitionCatalog.all
                .filter { it.name in supportedGlPresetNames }
                .forEach { definition ->
                    add(
                        TransitionPreset(
                            id = "gl.${definition.name}",
                            title = definition.name,
                            backend = TransitionBackend.GL_TWO_SOURCE,
                            glTransitionName = definition.name,
                            defaultDurationMs = definition.defaultDurationMs
                        )
                    )
                }
        }
    }

    fun find(id: String?): TransitionPreset? =
        presets.firstOrNull { it.id == id }

    fun isSupportedGlPreset(name: String?): Boolean =
        !name.isNullOrBlank() && name in supportedGlPresetNames
}
