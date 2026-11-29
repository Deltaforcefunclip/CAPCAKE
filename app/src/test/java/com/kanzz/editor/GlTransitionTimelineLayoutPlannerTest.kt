package com.kanzz.editor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GlTransitionTimelineLayoutPlannerTest {

    private fun plan(
        startMs: Long = 600L,
        durationMs: Long = 400L,
        endMs: Long = startMs + durationMs
    ) = GlTransitionExportPlan(
        transitionName = "Fade",
        durationMs = durationMs,
        timelineStartMs = startMs,
        timelineEndMs = endMs,
        outgoingSourceStartMs = 800L,
        outgoingSourceDurationMs = durationMs,
        incomingSourceStartMs = 100L,
        incomingSourceDurationMs = durationMs,
        outgoingSpeed = 1f,
        incomingSpeed = 1f
    )

    @Test
    fun createsTwoIdenticallyAlignedTracksWithLeadingAndTrailingGaps() {
        val layout = GlTransitionTimelineLayoutPlanner.plan(plan(), 1_500L)

        assertNotNull(layout)
        layout!!
        assertTrue(layout.isTimeAligned)
        assertEquals(600L, layout.outgoing.leadingGapMs)
        assertEquals(800L, layout.outgoing.sourceStartMs)
        assertEquals(400L, layout.outgoing.activeTimelineDurationMs)
        assertEquals(100L, layout.outgoing.trailingGapMs)
        assertEquals(100L, layout.incoming.sourceStartMs)
        assertEquals(1_500L, layout.outgoing.totalTimelineDurationMs)
        assertEquals(1_500L, layout.incoming.totalTimelineDurationMs)
    }

    @Test
    fun supportsTransitionAtProjectStartAndProjectEnd() {
        val atStart = GlTransitionTimelineLayoutPlanner.plan(
            plan(startMs = 0L, durationMs = 300L), 900L
        )
        val atEnd = GlTransitionTimelineLayoutPlanner.plan(
            plan(startMs = 600L, durationMs = 300L), 900L
        )

        assertNotNull(atStart)
        assertEquals(0L, atStart!!.outgoing.leadingGapMs)
        assertEquals(600L, atStart.outgoing.trailingGapMs)
        assertNotNull(atEnd)
        assertEquals(600L, atEnd!!.outgoing.leadingGapMs)
        assertEquals(0L, atEnd.outgoing.trailingGapMs)
    }

    @Test
    fun rejectsInvalidOrOutOfProjectWindows() {
        assertNull(GlTransitionTimelineLayoutPlanner.plan(plan(startMs = -1L), 1_500L))
        assertNull(GlTransitionTimelineLayoutPlanner.plan(plan(), 999L))
        assertNull(GlTransitionTimelineLayoutPlanner.plan(plan(durationMs = 0L), 1_500L))
    }
}
