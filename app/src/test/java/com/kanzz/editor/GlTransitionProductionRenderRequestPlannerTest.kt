package com.kanzz.editor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class GlTransitionProductionRenderRequestPlannerTest {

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
        val plan = requireNotNull(
            GlTransitionExportPlanner.plan(outgoing, incoming, transition)
        )
        val segments = requireNotNull(
            GlTransitionRenderSegmentPlanner.plan(outgoing, incoming, plan)
        )
        return GlTransitionProductionEdit(
            outgoing.copy(), incoming.copy(), plan, segments
        )
    }

    @Test
    fun createsOneOrderedRenderRequestForEachTransitionPart() {
        val a = clip("a", 0L)
        val b = clip("b", 1_000L)
        val c = clip("c", 2_000L)
        val first = edit(a, b)
        val second = edit(c, clip("d", 3_000L))
        val clips = listOf(a, b, c, second.incomingClip)
        val timeline = requireNotNull(
            GlTransitionProductionTimelinePlanner.plan(clips, listOf(first, second))
        )

        val requests = GlTransitionProductionRenderRequestPlanner.plan(
            timeline, 1080, 1920, emptyMap()
        )

        assertNotNull(requests)
        requests!!
        assertEquals(2, requests.size)
        assertEquals(1080, requests[0].outputWidth)
        assertEquals(1920, requests[0].outputHeight)
        assertEquals(400L, requests[0].durationMs)
        assertEquals(600L, requests[0].outputStartMs)
        assertEquals(1_000L, requests[0].outputEndMs)
        assertEquals(first.outgoingClip.id, requests[0].edit.outgoingClip.id)
        assertEquals(second.outgoingClip.id, requests[1].edit.outgoingClip.id)
        assertTrue(requests[0].assetKey != requests[1].assetKey)
    }

    @Test
    fun carriesResolvedPerClipGeometryIntoRenderRequest() {
        val outgoing = clip("out", 0L)
        val incoming = clip("in", 1_000L)
        val timeline = requireNotNull(
            GlTransitionProductionTimelinePlanner.plan(
                listOf(outgoing, incoming), listOf(edit(outgoing, incoming))
            )
        )
        val outgoingGeometry = requireNotNull(
            GlTransitionClipGeometry.build(outgoing, 720, 1280, 9f / 16f)
        )
        val incomingGeometry = requireNotNull(
            GlTransitionClipGeometry.build(incoming, 720, 1280, 9f / 16f)
        )

        val requests = GlTransitionProductionRenderRequestPlanner.plan(
            timeline,
            720,
            1280,
            mapOf(outgoing.id to outgoingGeometry, incoming.id to incomingGeometry)
        )

        assertNotNull(requests)
        val request = requests!!.single()
        assertSame(outgoingGeometry, request.outgoingGeometry)
        assertSame(incomingGeometry, request.incomingGeometry)
    }

    @Test
    fun rejectsInvalidOutputDimensions() {
        val outgoing = clip("out", 0L)
        val incoming = clip("in", 1_000L)
        val timeline = requireNotNull(
            GlTransitionProductionTimelinePlanner.plan(
                listOf(outgoing, incoming), listOf(edit(outgoing, incoming))
            )
        )

        assertNull(
            GlTransitionProductionRenderRequestPlanner.plan(
                timeline, 1, 1080, emptyMap()
            )
        )
    }

    @Test
    fun keepsPlainTimelineAsAnEmptyRenderQueue() {
        val timeline = requireNotNull(
            GlTransitionProductionTimelinePlanner.plan(
                listOf(clip("plain", 0L)), emptyList()
            )
        )

        val requests = GlTransitionProductionRenderRequestPlanner.plan(
            timeline, 1080, 1920, emptyMap()
        )

        assertNotNull(requests)
        assertTrue(requests!!.isEmpty())
    }
}
