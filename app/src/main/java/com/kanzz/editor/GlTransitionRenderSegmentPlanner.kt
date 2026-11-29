package com.kanzz.editor

/**
 * Source-aware render segment for a complete adjacent-clip GL Fade.
 * The transition consumes the outgoing tail and incoming head, so the final
 * timeline is shortened by the transition duration (standard overlap edit).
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

        if (exportPlan.outgoingSpeed != outgoing.speed ||
            exportPlan.incomingSpeed != incoming.speed ||
            exportPlan.outgoingSourceStartMs + exportPlan.outgoingSourceDurationMs !=
                outgoing.sourceEndMs ||
            exportPlan.incomingSourceStartMs != incoming.sourceStartMs ||
            exportPlan.outgoingSourceDurationMs !in 1L..outgoing.durationMs ||
            exportPlan.incomingSourceDurationMs !in 1L..incoming.durationMs
        ) return null

        val beforeSourceDuration = outgoing.durationMs -
            exportPlan.outgoingSourceDurationMs
        val afterSourceDuration = incoming.durationMs -
            exportPlan.incomingSourceDurationMs
        // Timeline positions are authoritative. Float speed conversion can differ
        // by 1 ms after truncation, so reject larger drift and keep segment edges
        // pinned to the exact project timeline boundaries.
        val expectedBeforeDuration = exportPlan.timelineStartMs - outgoing.timelineStartMs
        val expectedAfterDuration = incoming.timelineDurationMs - exportPlan.durationMs
        val calculatedBeforeDuration = (beforeSourceDuration / outgoing.speed).toLong()
        val calculatedAfterDuration = (afterSourceDuration / incoming.speed).toLong()
        if (expectedBeforeDuration < 0L || expectedAfterDuration < 0L ||
            kotlin.math.abs(calculatedBeforeDuration - expectedBeforeDuration) > 1L ||
            kotlin.math.abs(calculatedAfterDuration - expectedAfterDuration) > 1L
        ) return null
        val beforeDuration = expectedBeforeDuration
        val afterDuration = expectedAfterDuration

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
            timelineEndMs = exportPlan.timelineEndMs + afterDuration,
            incomingSourceStartMs = exportPlan.incomingSourceStartMs +
                exportPlan.incomingSourceDurationMs,
            incomingSourceDurationMs = afterSourceDuration,
            incomingSpeed = incoming.speed
        ) else null

        return GlTransitionRenderSegments(before, transition, after)
            .takeIf { it.isContiguous }
    }
}
