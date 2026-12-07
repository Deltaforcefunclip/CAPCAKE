package com.kanzz.editor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GlTransitionProductionAssemblyPlannerTest {

    private fun clip(id: String, startMs: Long) = VideoClip(
        id = id,
        sourceUri = "file:///$id.mp4",
        sourceStartMs = 0L,
        durationMs = 1_000L,
        sourceDurationMs = 1_000L,
        timelineStartMs = startMs
    )

    private fun edit(outgoing: VideoClip, incoming: VideoClip): GlTransitionProductionEdit {
        val transition = VideoTransition(
            leftClipId = outgoing.id,
            rightClipId = incoming.id,
            durationMs = 400L,
            glTransitionName = "Fade"
        )
        val plan = requireNotNull(GlTransitionExportPlanner.plan(outgoing, incoming, transition))
        val segments = requireNotNull(GlTransitionRenderSegmentPlanner.plan(outgoing, incoming, plan))
        return GlTransitionProductionEdit(outgoing.copy(), incoming.copy(), plan, segments)
    }

    private fun planned(): Pair<GlTransitionProductionTimeline, List<GlTransitionProductionRenderRequest>> {
        val outgoing = clip("out", 0L)
        val incoming = clip("in", 1_000L)
        val timeline = requireNotNull(
            GlTransitionProductionTimelinePlanner.plan(
                listOf(outgoing, incoming), listOf(edit(outgoing, incoming))
            )
        )
        val requests = requireNotNull(
            GlTransitionProductionRenderRequestPlanner.plan(timeline, 720, 1280, emptyMap())
        )
        return timeline to requests
    }

    @Test
    fun createsOrderedSourceAndRenderedTransitionParts() {
        val (timeline, requests) = planned()
        val result = GlTransitionProductionAssemblyPlanner.plan(
            timeline, requests, requests.map { it.assetKey }.toSet()
        )

        assertNotNull(result)
        result!!
        assertTrue(result.isContiguous)
        assertEquals(timeline.durationMs, result.durationMs)
        assertEquals(3, result.parts.size)
        assertTrue(result.parts[0] is GlTransitionProductionAssemblyPart.Source)
        assertTrue(result.parts[1] is GlTransitionProductionAssemblyPart.Transition)
        assertTrue(result.parts[2] is GlTransitionProductionAssemblyPart.Source)
        val transition = result.parts[1] as GlTransitionProductionAssemblyPart.Transition
        assertEquals(requests.single().assetKey, transition.assetKey)
        assertEquals(400L, transition.durationMs)
    }

    @Test
    fun refusesAssemblyUntilEveryIntermediateAssetIsComplete() {
        val (timeline, requests) = planned()
        assertNull(GlTransitionProductionAssemblyPlanner.plan(timeline, requests, emptySet()))
    }

    @Test
    fun refusesRequestWithMismatchedOutputInterval() {
        val (timeline, requests) = planned()
        val invalid = requests.map { it.copy(outputEndMs = it.outputEndMs + 1L) }
        assertNull(
            GlTransitionProductionAssemblyPlanner.plan(
                timeline, invalid, invalid.map { it.assetKey }.toSet()
            )
        )
    }

    @Test
    fun supportsPlainTimelineWithoutTransitionAssets() {
        val timeline = requireNotNull(
            GlTransitionProductionTimelinePlanner.plan(listOf(clip("plain", 0L)), emptyList())
        )
        val result = GlTransitionProductionAssemblyPlanner.plan(timeline, emptyList(), emptySet())
        assertNotNull(result)
        assertEquals(1, result!!.parts.size)
        assertTrue(result.parts.single() is GlTransitionProductionAssemblyPart.Source)
    }
}
