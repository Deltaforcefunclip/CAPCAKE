package com.kanzz.editor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class GlTransitionRenderSegmentPlannerTest {
    private val outgoing = VideoClip(
        id = "out", sourceUri = "file:///out.mp4", sourceStartMs = 100L,
        durationMs = 1_000L, sourceDurationMs = 1_500L, timelineStartMs = 0L
    )
    private val incoming = VideoClip(
        id = "in", sourceUri = "file:///in.mp4", sourceStartMs = 200L,
        durationMs = 1_200L, sourceDurationMs = 1_500L, timelineStartMs = 1_000L
    )
    private val exportPlan = GlTransitionExportPlan(
        transitionName = "Fade", durationMs = 300L,
        timelineStartMs = 700L, timelineEndMs = 1_000L,
        outgoingSourceStartMs = 800L, outgoingSourceDurationMs = 300L,
        incomingSourceStartMs = 200L, incomingSourceDurationMs = 300L,
        outgoingSpeed = 1f, incomingSpeed = 1f
    )

    @Test fun createsContiguousBeforeTransitionAndAfterSegments() {
        val result = GlTransitionRenderSegmentPlanner.plan(outgoing, incoming, exportPlan)
        assertNotNull(result)
        result!!
        assertEquals(700L, result.before!!.durationMs)
        assertEquals(100L, result.before.outgoingSourceStartMs)
        assertEquals(700L, result.before.outgoingSourceDurationMs)
        assertEquals(GlTransitionFrameMode.PACKED_TRANSITION, result.transition.mode)
        assertEquals(300L, result.transition.durationMs)
        assertEquals(300L, result.transition.incomingSourceDurationMs)
        assertEquals(500L, result.after!!.incomingSourceStartMs)
        assertEquals(900L, result.after.durationMs)
        assertEquals(900L, result.after.incomingSourceDurationMs)
        assertEquals(1_900L, result.totalDurationMs)
        assertEquals(true, result.isContiguous)
    }

    @Test fun omitsEmptyLeadingOrTrailingSegments() {
        val shortOutgoing = outgoing.copy(durationMs = 300L)
        val adjacentIncoming = incoming.copy(timelineStartMs = 300L)
        val atStartPlan = exportPlan.copy(
            durationMs = 300L, timelineStartMs = 0L, timelineEndMs = 300L,
            outgoingSourceStartMs = 100L, outgoingSourceDurationMs = 300L
        )
        val atStart = GlTransitionRenderSegmentPlanner.plan(
            shortOutgoing, adjacentIncoming, atStartPlan
        )
        assertNotNull(atStart)
        assertNull(atStart!!.before)
        assertNotNull(atStart.after)
    }

    @Test fun rejectsTransitionNotEndingAtClipCut() {
        assertNull(
            GlTransitionRenderSegmentPlanner.plan(
                outgoing, incoming, exportPlan.copy(timelineEndMs = 999L)
            )
        )
    }

    @Test fun preservesSourceRangesAtNonUnitPlaybackSpeeds() {
        val slowOutgoing = outgoing.copy(speed = 0.5f)
        val fastIncoming = incoming.copy(speed = 2f, timelineStartMs = 2_000L)
        val plan = exportPlan.copy(
            durationMs = 300L,
            timelineStartMs = 1_700L,
            timelineEndMs = 2_000L,
            outgoingSourceStartMs = 950L,
            outgoingSourceDurationMs = 150L,
            incomingSourceStartMs = 200L,
            incomingSourceDurationMs = 600L,
            outgoingSpeed = 0.5f,
            incomingSpeed = 2f
        )
        val result = GlTransitionRenderSegmentPlanner.plan(
            slowOutgoing, fastIncoming, plan
        )
        assertNotNull(result)
        result!!
        assertEquals(1_700L, result.before!!.durationMs)
        assertEquals(850L, result.before.outgoingSourceDurationMs)
        assertEquals(300L, result.transition.durationMs)
        assertEquals(600L, result.transition.incomingSourceDurationMs)
        assertEquals(300L, result.after!!.durationMs)
        assertEquals(600L, result.after.incomingSourceDurationMs)
    }
}
