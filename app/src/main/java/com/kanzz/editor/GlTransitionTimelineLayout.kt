package com.kanzz.editor

/**
 * Timeline-aligned sequence layout for the isolated GL Fade compositor POC.
 *
 * Each source sequence has the same leading gap, active transition window and
 * trailing gap. This is a planning contract only; production export does not
 * consume it yet. Keeping the layout pure lets us verify alignment before
 * introducing Media3 gap frames (which are 1x1) into a compositor.
 */
data class GlTransitionSequenceTrack(
    val leadingGapMs: Long,
    val sourceStartMs: Long,
    val sourceDurationMs: Long,
    val activeTimelineDurationMs: Long,
    val trailingGapMs: Long
) {
    val totalTimelineDurationMs: Long
        get() = leadingGapMs + activeTimelineDurationMs + trailingGapMs
}

data class GlTransitionTimelineLayout(
    val projectDurationMs: Long,
    val transitionStartMs: Long,
    val transitionEndMs: Long,
    val outgoing: GlTransitionSequenceTrack,
    val incoming: GlTransitionSequenceTrack
) {
    val isTimeAligned: Boolean
        get() = outgoing.leadingGapMs == incoming.leadingGapMs &&
            outgoing.activeTimelineDurationMs == incoming.activeTimelineDurationMs &&
            outgoing.trailingGapMs == incoming.trailingGapMs &&
            outgoing.totalTimelineDurationMs == projectDurationMs &&
            incoming.totalTimelineDurationMs == projectDurationMs
}

object GlTransitionTimelineLayoutPlanner {

    /**
     * Produces two parallel tracks covering the full project duration.
     * Both clips are active only inside the transition window; gaps before
     * and after it are intentional and must be filtered by the compositor.
     */
    fun plan(
        exportPlan: GlTransitionExportPlan,
        projectDurationMs: Long
    ): GlTransitionTimelineLayout? {
        if (projectDurationMs <= 0L ||
            exportPlan.timelineStartMs < 0L ||
            exportPlan.durationMs <= 0L ||
            exportPlan.timelineEndMs <= exportPlan.timelineStartMs ||
            exportPlan.timelineEndMs - exportPlan.timelineStartMs != exportPlan.durationMs ||
            exportPlan.timelineEndMs > projectDurationMs
        ) return null

        val leadingGapMs = exportPlan.timelineStartMs
        val trailingGapMs = projectDurationMs - exportPlan.timelineEndMs
        val durationMs = exportPlan.durationMs

        val outgoing = GlTransitionSequenceTrack(
            leadingGapMs = leadingGapMs,
            sourceStartMs = exportPlan.outgoingSourceStartMs,
            sourceDurationMs = exportPlan.outgoingSourceDurationMs,
            activeTimelineDurationMs = durationMs,
            trailingGapMs = trailingGapMs
        )
        val incoming = GlTransitionSequenceTrack(
            leadingGapMs = leadingGapMs,
            sourceStartMs = exportPlan.incomingSourceStartMs,
            sourceDurationMs = exportPlan.incomingSourceDurationMs,
            activeTimelineDurationMs = durationMs,
            trailingGapMs = trailingGapMs
        )

        return GlTransitionTimelineLayout(
            projectDurationMs = projectDurationMs,
            transitionStartMs = exportPlan.timelineStartMs,
            transitionEndMs = exportPlan.timelineEndMs,
            outgoing = outgoing,
            incoming = incoming
        ).takeIf { it.isTimeAligned }
    }
}
