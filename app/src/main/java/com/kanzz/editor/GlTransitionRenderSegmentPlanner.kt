package com.kanzz.editor

/**
 * Timeline segmentation for rendering a complete adjacent-clip Fade as three
 * independently renderable parts. This is a planning layer only; it does not
 * invoke Transformer or alter production export.
 */
data class GlTransitionRenderSegment(
    val mode: GlTransitionFrameMode,
    val timelineStartMs: Long,
    val timelineEndMs: Long,
    val outgoingSourceStartMs: Long? = null,
    val incomingSourceStartMs: Long? = null
) {
    val durationMs: Long get() = timelineEndMs - timelineStartMs
}

data class GlTransitionRenderSegments(
    val before: GlTransitionRenderSegment?,
    val transition: GlTransitionRenderSegment,
    val after: GlTransitionRenderSegment?
) {
    val totalDurationMs: Long
        get() = (before?.durationMs ?: 0L) + transition.durationMs +
            (after?.durationMs ?: 0L)

    val isContiguous: Boolean
        get() = (before == null || before.timelineEndMs == transition.timelineStartMs) &&
            (after == null || transition.timelineEndMs == after.timelineStartMs) &&
            (before?.timelineStartMs ?: transition.timelineStartMs) >= 0L
}

object GlTransitionRenderSegmentPlanner {
    fun plan(
        outgoing: VideoClip,
        incoming: VideoClip,
        exportPlan: GlTransitionExportPlan
    ): GlTransitionRenderSegments? {
        if (incoming.timelineStartMs != outgoing.timelineEndMs ||
            exportPlan.timelineStartMs < outgoing.timelineStartMs ||
            exportPlan.timelineEndMs != outgoing.timelineEndMs ||
            exportPlan.durationMs <= 0L ||
            exportPlan.timelineEndMs - exportPlan.timelineStartMs != exportPlan.durationMs
        ) return null

        val beforeDuration = exportPlan.timelineStartMs - outgoing.timelineStartMs
        val afterDuration = incoming.timelineEndMs - exportPlan.timelineEndMs
        if (beforeDuration < 0L || afterDuration < 0L) return null

        val before = if (beforeDuration > 0L) GlTransitionRenderSegment(
            mode = GlTransitionFrameMode.OUTGOING_ONLY,
            timelineStartMs = outgoing.timelineStartMs,
            timelineEndMs = exportPlan.timelineStartMs,
            outgoingSourceStartMs = outgoing.sourceStartMs
        ) else null

        val transition = GlTransitionRenderSegment(
            mode = GlTransitionFrameMode.PACKED_TRANSITION,
            timelineStartMs = exportPlan.timelineStartMs,
            timelineEndMs = exportPlan.timelineEndMs,
            outgoingSourceStartMs = exportPlan.outgoingSourceStartMs,
            incomingSourceStartMs = exportPlan.incomingSourceStartMs
        )

        val after = if (afterDuration > 0L) GlTransitionRenderSegment(
            mode = GlTransitionFrameMode.INCOMING_ONLY,
            timelineStartMs = exportPlan.timelineEndMs,
            timelineEndMs = incoming.timelineEndMs,
            incomingSourceStartMs = exportPlan.incomingSourceStartMs +
                exportPlan.incomingSourceDurationMs
        ) else null

        return GlTransitionRenderSegments(before, transition, after)
            .takeIf { it.isContiguous }
    }
}
