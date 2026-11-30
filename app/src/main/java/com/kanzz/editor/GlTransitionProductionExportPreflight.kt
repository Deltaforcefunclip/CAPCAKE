package com.kanzz.editor

/**
 * Immutable preflight snapshot for the two-stage GL production export.
 * It validates the same timeline once and shares that exact snapshot between
 * transition rendering, final video assembly, and main-track audio assembly.
 */
data class GlTransitionProductionExportPlan(
    val timeline: GlTransitionProductionTimeline,
    val renderRequests: List<GlTransitionProductionRenderRequest>,
    val audioParts: List<GlTransitionProductionAudioPart>
) {
    val requiresTransitionRendering: Boolean get() = renderRequests.isNotEmpty()
}

/**
 * Coordinates pure planners only. No files, Media3 objects, preview state, or
 * project data are mutated here, so callers can fail before starting export.
 */
object GlTransitionProductionExportPreflight {
    fun plan(
        clips: List<VideoClip>,
        edits: List<GlTransitionProductionEdit>,
        effects: List<EffectClip>,
        outputWidth: Int,
        outputHeight: Int,
        geometryByClipId: Map<String, GlTransitionClipGeometrySpec>
    ): GlTransitionProductionExportPlan? {
        val timeline = GlTransitionProductionTimelinePlanner.plan(clips, edits, effects)
            ?: return null
        val requests = GlTransitionProductionRenderRequestPlanner.plan(
            timeline, outputWidth, outputHeight, geometryByClipId
        ) ?: return null
        val audio = GlTransitionProductionAudioPlanner.plan(timeline) ?: return null

        if (requests.size != timeline.parts.count {
                it is GlTransitionProductionTimelinePart.RenderedTransition
            }
        ) return null
        if (audio.firstOrNull()?.outputStartMs != 0L ||
            audio.lastOrNull()?.outputEndMs != timeline.durationMs
        ) return null

        return GlTransitionProductionExportPlan(
            timeline = timeline,
            renderRequests = requests,
            audioParts = audio
        )
    }
}
