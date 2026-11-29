package com.kanzz.editor

/**
 * Source-aware render segment for a complete adjacent-clip GL Fade.
 * Timeline duration and source duration are deliberately separate because
 * clips may use non-unit playback speed.
 */
data class GlTransitionRenderSegment(
    val mode: GlTransitionFrameMode,
    val timelineStartMs: Long,
    val timelineEndMs: Long,
    val outgoingSourceStartMs: Long? = null,
    val outgoingSourceDurationMs: Long? = null,
    val outgoingSpeed: Float? = null,
    val incomingSourceStartMs: Long? = null,
    val incomingSourceDurationMs: Long? = null,
    val incomingSpeed: Float? = null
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
            exportPlan.timelineEndMs - exportPlan.timelineStartMs != exportPlan.durationMs ||
            !outgoing.speed.isFinite() || !incoming.speed.isFinite() ||
            outgoing.speed !in 0.25f..4f || incoming.speed !in 0.25f..4f
        ) return null

        val beforeDuration = exportPlan.timelineStartMs - outgoing.timelineStartMs
        val afterDuration = incoming.timelineEndMs - exportPlan.timelineEndMs
        if (beforeDuration < 0L || afterDuration < 0L) return null

        val beforeSourceDuration = (beforeDuration * outgoing.speed).toLong()
        val afterSourceDuration = (afterDuration * incoming.speed).toLong()
        val expectedOutgoingTransitionStart =
            outgoing.sourceStartMs + outgoing.durationMs - exportPlan.outgoingSourceDurationMs
        val expectedIncomingAfterStart =
            exportPlan.incomingSourceStartMs + exportPlan.incomingSourceDurationMs

        if (exportPlan.outgoingSourceStartMs != expectedOutgoingTransitionStart ||
            exportPlan.outgoingSourceDurationMs <= 0L ||
            exportPlan.incomingSourceStartMs != incoming.sourceStartMs ||
            exportPlan.incomingSourceDurationMs <= 0L ||
            outgoing.sourceStartMs + beforeSourceDuration != exportPlan.outgoingSourceStartMs ||
            expectedIncomingAfterStart + afterSourceDuration >
                incoming.sourceStartMs + incoming.durationMs
        ) return null

        val before = if (beforeDuration > 0L) GlTransitionRenderSegment(
            mode = GlTransitionFrameMode.OUTGOING_ONLY,
            timelineStartMs = outgoing.timelineStartMs,
            timelineEndMs = exportPlan.timelineStartMs,
            outgoingSourceStartMs = outgoing.sourceStartMs,
            outgoingSourceDurationMs = beforeSourceDuration,
            outgoingSpeed = outgoing.speed
        ) else null

        val transition = GlTransitionRenderSegment(
            mode = GlTransitionFrameMode.PACKED_TRANSITION,
            timelineStartMs = exportPlan.timelineStartMs,
            timelineEndMs = exportPlan.timelineEndMs,
            outgoingSourceStartMs = exportPlan.outgoingSourceStartMs,
            outgoingSourceDurationMs = exportPlan.outgoingSourceDurationMs,
            outgoingSpeed = exportPlan.outgoingSpeed,
            incomingSourceStartMs = exportPlan.incomingSourceStartMs,
            incomingSourceDurationMs = exportPlan.incomingSourceDurationMs,
            incomingSpeed = exportPlan.incomingSpeed
        )

        val after = if (afterDuration > 0L) GlTransitionRenderSegment(
            mode = GlTransitionFrameMode.INCOMING_ONLY,
            timelineStartMs = exportPlan.timelineEndMs,
            timelineEndMs = incoming.timelineEndMs,
            incomingSourceStartMs = expectedIncomingAfterStart,
            incomingSourceDurationMs = afterSourceDuration,
            incomingSpeed = incoming.speed
        ) else null

        return GlTransitionRenderSegments(before, transition, after)
            .takeIf { it.isContiguous }
    }
}
