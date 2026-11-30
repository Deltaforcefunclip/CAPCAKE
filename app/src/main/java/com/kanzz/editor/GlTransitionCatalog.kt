package com.kanzz.editor

import android.content.Context

/**
 * Curated starter catalog from gl-transitions.
 *
 * Shader files retain their upstream author and license headers. The catalog is
 * deliberately data-only: preview/export rendering is added by the compositor
 * integration, not by the single-input Media3 GlEffect pipeline.
 */
data class GlTransitionDefinition(
    val name: String,
    val description: String,
    val author: String,
    val license: String,
    val tags: List<String>,
    val shaderAsset: String,
    val defaultDurationMs: Long = 500L,
    val parameterDefaults: Map<String, String> = emptyMap()
)

object GlTransitionCatalog {
    const val SOURCE_URL = "https://gl-transitions.com"
    const val SPEC_VERSION = 1

    val all: List<GlTransitionDefinition> = listOf(
        GlTransitionDefinition(
            name = "Fade",
            description = "Linear crossfade between two clips.",
            author = "gre",
            license = "MIT",
            tags = listOf("fade", "blend"),
            shaderAsset = "transitions/Fade.glsl"
        ),
        GlTransitionDefinition(
            name = "CrossZoom",
            description = "Crossfade through a strong zoom blur.",
            author = "rectalogic",
            license = "MIT",
            tags = listOf("zoom", "blur", "blend"),
            shaderAsset = "transitions/CrossZoom.glsl",
            parameterDefaults = mapOf("strength" to "0.4")
        ),
        GlTransitionDefinition(
            name = "DirectionalWipe",
            description = "Straight wipe in any direction with a soft edge.",
            author = "gre",
            license = "MIT",
            tags = listOf("wipe", "directional"),
            shaderAsset = "transitions/DirectionalWipe.glsl",
            parameterDefaults = mapOf("direction" to "1.0,-1.0", "smoothness" to "0.5")
        ),
        GlTransitionDefinition(
            name = "Cube",
            description = "Two clips rotate as opposite faces of a 3D cube.",
            author = "gre",
            license = "MIT",
            tags = listOf("3d", "cube", "rotate", "reflection"),
            shaderAsset = "transitions/Cube.glsl",
            parameterDefaults = mapOf(
                "persp" to "0.7", "unzoom" to "0.3",
                "reflection" to "0.4", "floating" to "3.0", "shading" to "0.5"
            )
        ),
        GlTransitionDefinition(
            name = "GlitchDisplace",
            description = "Displaced image blocks glitch into the incoming clip.",
            author = "Matt DesLauriers",
            license = "MIT",
            tags = listOf("glitch", "displace"),
            shaderAsset = "transitions/GlitchDisplace.glsl"
        ),
        GlTransitionDefinition(
            name = "Pixelize",
            description = "Both clips pixelate, crossfade, then sharpen again.",
            author = "gre",
            license = "MIT",
            tags = listOf("pixelate", "blend"),
            shaderAsset = "transitions/Pixelize.glsl",
            parameterDefaults = mapOf("squaresMin" to "20,20", "steps" to "50")
        )

        GlTransitionDefinition(
            name = "OutlineTear",
            description = "Tears the outgoing image along a ragged horizontal edge.",
            author = "gre", license = "MIT", tags = listOf("tear", "paper", "split"),
            shaderAsset = "transitions/OutlineTear.glsl"
        ),
        GlTransitionDefinition(
            name = "PaperLayers",
            description = "Rebuilds the incoming image from stacked paper layers.",
            author = "gre", license = "MIT", tags = listOf("paper", "layers", "shadow"),
            shaderAsset = "transitions/PaperLayers.glsl"
        ),
        GlTransitionDefinition(
            name = "WhipPan",
            description = "A fast directional camera pan with motion blur.",
            author = "gre", license = "MIT", tags = listOf("slide", "motion-blur"),
            shaderAsset = "transitions/WhipPan.glsl"
        ),
        GlTransitionDefinition(
            name = "ColorDistance",
            description = "Pixels switch in order of the distance between source colors.",
            author = "P-Seebauer", license = "MIT", tags = listOf("blend", "color"),
            shaderAsset = "transitions/ColorDistance.glsl"
        ),
        GlTransitionDefinition(
            name = "Doorway",
            description = "The outgoing image opens like double doors to reveal the incoming image.",
            author = "gre", license = "MIT", tags = listOf("doors", "3d", "reflection"),
            shaderAsset = "transitions/Doorway.glsl"
        ),
        GlTransitionDefinition(
            name = "ZoomInOut",
            description = "Both images zoom toward and away from the center.",
            author = "OllyOllyOlly", license = "MIT", tags = listOf("zoom", "blur"),
            shaderAsset = "transitions/ZoomInOut.glsl"
        ),
        GlTransitionDefinition(
            name = "SimpleZoom",
            description = "Zooms into the outgoing image before fading to the incoming image.",
            author = "0gust1", license = "MIT", tags = listOf("zoom", "fade"),
            shaderAsset = "transitions/SimpleZoom.glsl",
            parameterDefaults = mapOf("zoom_quickness" to "0.8")
        ),
        GlTransitionDefinition(
            name = "Stratify",
            description = "Separates the outgoing image into light and dark layers.",
            author = "gre", license = "MIT", tags = listOf("content", "luma", "layers"),
            shaderAsset = "transitions/Stratify.glsl",
            parameterDefaults = mapOf("shadow" to "0.5", "softness" to "0.04")
        ),
    )

    fun find(name: String): GlTransitionDefinition? =
        all.firstOrNull { it.name == name }

    fun loadShader(context: Context, name: String): String? {
        val definition = find(name) ?: return null
        return runCatching {
            context.assets.open(definition.shaderAsset).bufferedReader().use { it.readText() }
        }.getOrNull()
    }
}
