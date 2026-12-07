package com.kanzz.editor

/**
 * Immutable work item for the first stage of production GL export.
 *
 * A request describes exactly one transition-only render. The caller supplies
 * the already-resolved per-clip geometry and writes the resulting intermediate
 * MP4 to [assetKey]. Final timeline assembly consumes the same output interval.
 */
data class GlTransitionProductionRenderRequest(
    val assetKey: String,
    val edit: GlTransitionProductionEdit,
    val outputStartMs: Long,
    val outputEndMs: Long,
    val outputWidth: Int,
    val outputHeight: Int,
    val outgoingGeometry: GlTransitionClipGeometrySpec?,
    val incomingGeometry: GlTransitionClipGeometrySpec?,
    val mappedEffects: List<GlTransitionMappedEffect>
) {
    val durationMs: Long get() = outputEndMs - outputStartMs
}

/**
 * Derives transition-render jobs from the validated production timeline.
 *
 * This remains a pure planner: it does not allocate files, start Transformer,
 * or mutate the project. Keeping stage-one requests deterministic makes it
 * possible to validate the whole export before suspending preview or starting
 * any encoder work.
 */
object GlTransitionProductionRenderRequestPlanner {

    fun plan(
        timeline: GlTransitionProductionTimeline,
        outputWidth: Int,
        outputHeight: Int,
        geometryByClipId: Map<String, GlTransitionClipGeometrySpec>
    ): List<GlTransitionProductionRenderRequest>? {
        if (!timeline.isContiguous || outputWidth < 2 || outputHeight < 2) return null

        val transitionParts = timeline.parts.filterIsInstance<
            GlTransitionProductionTimelinePart.RenderedTransition
        >()
        val requests = mutableListOf<GlTransitionProductionRenderRequest>()

        transitionParts.forEachIndexed { index, part ->
            val edit = part.edit
            val outgoingGeometry = geometryByClipId[edit.outgoingClip.id]
            val incomingGeometry = geometryByClipId[edit.incomingClip.id]

            if (geometryByClipId.containsKey(edit.outgoingClip.id) && outgoingGeometry == null) {
                return null
            }
            if (geometryByClipId.containsKey(edit.incomingClip.id) && incomingGeometry == null) {
                return null
            }
            if (part.durationMs != edit.exportPlan.durationMs ||
                part.durationMs != edit.renderSegments.transition.durationMs ||
                part.outputEndMs <= part.outputStartMs
            ) return null

            val effects = timeline.mappedEffects.filter { mapped ->
                mapped.sourceClipIds == listOf(edit.outgoingClip.id, edit.incomingClip.id) &&
                    mapped.outputStartMs >= part.outputStartMs &&
                    mapped.outputEndMs <= part.outputEndMs
            }
            requests += GlTransitionProductionRenderRequest(
                assetKey = "gl_transition_${index}_${edit.outgoingClip.id}_${edit.incomingClip.id}",
                edit = edit,
                outputStartMs = part.outputStartMs,
                outputEndMs = part.outputEndMs,
                outputWidth = outputWidth,
                outputHeight = outputHeight,
                outgoingGeometry = outgoingGeometry,
                incomingGeometry = incomingGeometry,
                mappedEffects = effects
            )
        }

        // Every planned GL edit must correspond to exactly one render job.
        if (requests.size != transitionParts.size) return null
        return requests
    }
}
