package com.kanzz.editor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GlTransitionProductionExportPreflightTest {
    private fun clip(id: String, start: Long) = VideoClip(
        id = id,
        sourceUri = "file:///$id.mp4",
        sourceStartMs = 0L,
        durationMs = 1_000L,
        sourceDurationMs = 1_000L,
        timelineStartMs = start
    )

    private fun edit(out: VideoClip, incoming: VideoClip): GlTransitionProductionEdit {
        val transition = VideoTransition(
            leftClipId = out.id,
            rightClipId = incoming.id,
            durationMs = 400L,
            glTransitionName = "Fade"
        )
        val exportPlan = requireNotNull(GlTransitionExportPlanner.plan(out, incoming, transition))
        val segments = requireNotNull(
            GlTransitionRenderSegmentPlanner.plan(out, incoming, exportPlan)
        )
        return GlTransitionProductionEdit(out.copy(), incoming.copy(), exportPlan, segments)
    }

    @Test
    fun createsOneConsistentSnapshotForAllExportStages() {
        val out = clip("out", 0L)
        val incoming = clip("in", 1_000L)
        val plan = GlTransitionProductionExportPreflight.plan(
            clips = listOf(out, incoming),
            edits = listOf(edit(out, incoming)),
            effects = emptyList(),
            outputWidth = 1080,
            outputHeight = 1920,
            geometryByClipId = emptyMap()
        )

        assertNotNull(plan)
        plan!!
        assertTrue(plan.requiresTransitionRendering)
        assertEquals(1, plan.renderRequests.size)
        assertEquals(3, plan.audioParts.size)
        assertEquals(plan.timeline.durationMs, plan.audioParts.last().outputEndMs)
        assertEquals(1_600L, plan.timeline.durationMs)
    }

    @Test
    fun plainTimelineDoesNotRequireTransitionRendering() {
        val plan = GlTransitionProductionExportPreflight.plan(
            clips = listOf(clip("plain", 0L)),
            edits = emptyList(),
            effects = emptyList(),
            outputWidth = 720,
            outputHeight = 1280,
            geometryByClipId = emptyMap()
        )

        assertNotNull(plan)
        assertFalse(plan!!.requiresTransitionRendering)
        assertTrue(plan.renderRequests.isEmpty())
        assertEquals(1, plan.audioParts.size)
    }

    @Test
    fun rejectsInvalidOutputBeforeAnyExportStageStarts() {
        val out = clip("out", 0L)
        val incoming = clip("in", 1_000L)
        assertNull(
            GlTransitionProductionExportPreflight.plan(
                listOf(out, incoming),
                listOf(edit(out, incoming)),
                emptyList(),
                1,
                1920,
                emptyMap()
            )
        )
    }
}
