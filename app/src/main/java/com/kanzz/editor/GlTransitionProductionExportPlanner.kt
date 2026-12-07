package com.kanzz.editor

/**
 * Immutable production-export snapshot for every selected GL transition.
 *
 * This planner deliberately performs no Media3 work and never mutates the
 * project. The production renderer can consume the validated edit list in a
 * later stage without recalculating clip timing while the export is running.
 */
data class GlTransitionProductionEdit(
    val outgoingClip: VideoClip,
    val incomingClip: VideoClip,
    val exportPlan: GlTransitionExportPlan,
    val renderSegments: GlTransitionRenderSegments,
    val transitionName: String = "Fade"
)

object GlTransitionProductionExportPlanner {

    /**
     * Returns an empty list when no GL transitions are selected.
     * Returns null when any selected GL transition is unsupported, invalid,
     * non-adjacent, or overlaps another selected transition window.
     */
    fun plan(
        clips: List<VideoClip>,
        transitions: List<VideoTransition>
    ): List<GlTransitionProductionEdit>? {
        val selected = transitions.filter { it.glTransitionName.isNotBlank() }
        if (selected.isEmpty()) return emptyList()

        val clipIndices = clips.mapIndexed { index, clip -> clip.id to index }.toMap()
        val edits = mutableListOf<GlTransitionProductionEdit>()

        selected.forEach { transition ->
            val leftIndex = clipIndices[transition.leftClipId] ?: return null
            val rightIndex = clipIndices[transition.rightClipId] ?: return null
            if (rightIndex != leftIndex + 1) return null

            val outgoing = clips[leftIndex]
            val incoming = clips[rightIndex]
            val exportPlan = GlTransitionExportPlanner.plan(
                outgoing, incoming, transition
            ) ?: return null
            val segments = GlTransitionRenderSegmentPlanner.plan(
                outgoing, incoming, exportPlan
            ) ?: return null

            edits += GlTransitionProductionEdit(
                outgoingClip = outgoing.copy(),
                incomingClip = incoming.copy(),
                exportPlan = exportPlan,
                renderSegments = segments,
                transitionName = transition.glTransitionName
            )
        }

        val ordered = edits.sortedBy { it.exportPlan.timelineStartMs }
        for (index in 1 until ordered.size) {
            val previous = ordered[index - 1]
            val current = ordered[index]
            if (current.exportPlan.timelineStartMs < previous.exportPlan.timelineEndMs) {
                return null
            }
            // Consecutive transitions may share their middle clip, provided
            // the incoming head and outgoing tail consume disjoint source ranges.
            if (previous.incomingClip.id == current.outgoingClip.id) {
                val middle = previous.incomingClip
                val consumedHeadMs = previous.exportPlan.incomingSourceDurationMs
                val consumedTailMs = current.exportPlan.outgoingSourceDurationMs
                if (consumedHeadMs <= 0L || consumedTailMs <= 0L ||
                    consumedHeadMs + consumedTailMs > middle.durationMs
                ) return null
            } else if (previous.incomingClip.id == current.incomingClip.id ||
                previous.outgoingClip.id == current.outgoingClip.id ||
                previous.outgoingClip.id == current.incomingClip.id
            ) {
                return null
            }
        }
        return ordered
    }
}
