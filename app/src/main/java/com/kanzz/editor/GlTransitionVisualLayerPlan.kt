package com.kanzz.editor

/**
 * Pure ordering contract for Media3's multi-input video compositor.
 *
 * Input 0 is topmost. Visual sequences are supplied in exactly this order,
 * while the transition-rendered/main video must remain the final background
 * input. Audio-only sequences are deliberately excluded.
 */
object GlTransitionVisualLayerPlan {
    enum class Layer { TEXT, OVERLAY }

    data class Plan(
        val videoInputs: List<Layer>,
        val backgroundInputIndex: Int
    ) {
        val compositorLayers: List<Layer> get() = videoInputs
    }

    fun create(
        hasText: Boolean,
        overlayCount: Int,
        textAboveOverlay: Boolean
    ): Plan {
        require(overlayCount >= 0) { "Overlay count cannot be negative" }
        val layers = buildList {
            if (hasText && textAboveOverlay) add(Layer.TEXT)
            repeat(overlayCount) { add(Layer.OVERLAY) }
            if (hasText && !textAboveOverlay) add(Layer.TEXT)
        }
        return Plan(
            videoInputs = layers,
            backgroundInputIndex = layers.size
        )
    }
}
