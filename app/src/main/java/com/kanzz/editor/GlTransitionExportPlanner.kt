package com.kanzz.editor

/**
 * Pure export-side transition planning. This is intentionally separate from
 * Transformer composition assembly so clip math can be validated before the
 * GL renderer is allowed into the production export graph.
 */
data class GlTransitionExportPlan(
    val transitionName: String,
    val durationMs: Long,
    /** Absolute project-timeline window; transition ends exactly at the outgoing clip cut. */
    val timelineStartMs: Long,
    val timelineEndMs: Long,
    val outgoingSourceStartMs: Long,
    val outgoingSourceDurationMs: Long,
    val incomingSourceStartMs: Long,
    val incomingSourceDurationMs: Long,
    val outgoingSpeed: Float,
    val incomingSpeed: Float
)

object GlTransitionExportPlanner {

    /** Keep this list aligned with production shader assets and preview modes. */
    val SUPPORTED_GL_TRANSITIONS = setOf(
        "Fade", "DirectionalWipe", "Pixelize", "CrossZoom",
        "OutlineTear", "PaperLayers", "WhipPan", "ColorDistance",
        "Doorway", "ZoomInOut", "SimpleZoom", "Stratify"
    )

    /** Plans a supported two-source GL transition for an adjacent clip pair. */
    fun plan(
        outgoing: VideoClip,
        incoming: VideoClip,
        transition: VideoTransition
    ): GlTransitionExportPlan? {
        if (transition.glTransitionName !in SUPPORTED_GL_TRANSITIONS) return null
        if (transition.leftClipId != outgoing.id ||
            transition.rightClipId != incoming.id
        ) return null
        if (incoming.timelineStartMs != outgoing.timelineEndMs) return null
        if (transition.durationMs <= 0L ||
            outgoing.durationMs <= 0L || incoming.durationMs <= 0L
        ) return null
        if (!outgoing.speed.isFinite() || !incoming.speed.isFinite()) return null
        if (outgoing.speed !in 0.25f..4f || incoming.speed !in 0.25f..4f) return null
        if (outgoing.sourceStartMs < 0L || incoming.sourceStartMs < 0L ||
            outgoing.sourceDurationMs <= 0L || incoming.sourceDurationMs <= 0L ||
            outgoing.sourceEndMs > outgoing.sourceDurationMs ||
            incoming.sourceEndMs > incoming.sourceDurationMs
        ) return null

        val durationMs = transition.durationMs
            .coerceAtMost(outgoing.timelineDurationMs)
            .coerceAtMost(incoming.timelineDurationMs)
        if (durationMs <= 0L) return null

        val outgoingSourceDurationMs = (durationMs * outgoing.speed)
            .toLong().coerceIn(1L, outgoing.durationMs)
        val incomingSourceDurationMs = (durationMs * incoming.speed)
            .toLong().coerceIn(1L, incoming.durationMs)
        val outgoingSourceStartMs = outgoing.sourceEndMs - outgoingSourceDurationMs

        return GlTransitionExportPlan(
            transitionName = transition.glTransitionName,
            durationMs = durationMs,
            timelineStartMs = outgoing.timelineEndMs - durationMs,
            timelineEndMs = outgoing.timelineEndMs,
            outgoingSourceStartMs = outgoingSourceStartMs,
            outgoingSourceDurationMs = outgoingSourceDurationMs,
            incomingSourceStartMs = incoming.sourceStartMs,
            incomingSourceDurationMs = incomingSourceDurationMs,
            outgoingSpeed = outgoing.speed,
            incomingSpeed = incoming.speed
        )
    }
}
