package com.kanzz.editor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GlTransitionProductionAudioPlannerTest {

    private fun clip(id: String, startMs: Long, speed: Float = 1f, volume: Float = 1f) =
        VideoClip(
            id = id,
            sourceUri = "file:///$id.mp4",
            sourceStartMs = 0L,
            durationMs = 1_000L,
            sourceDurationMs = 1_000L,
            timelineStartMs = startMs,
            speed = speed,
            volume = volume
        )

    private fun timeline(
        outgoing: VideoClip = clip("out", 0L, volume = 0.6f),
        incoming: VideoClip = clip("in", 1_000L, speed = 1f, volume = 0.8f)
    ): GlTransitionProductionTimeline {
        val transition = VideoTransition(
            leftClipId = outgoing.id,
            rightClipId = incoming.id,
            durationMs = 400L,
            glTransitionName = "Fade"
        )
        val exportPlan = requireNotNull(
            GlTransitionExportPlanner.plan(outgoing, incoming, transition)
        )
        val segments = requireNotNull(
            GlTransitionRenderSegmentPlanner.plan(outgoing, incoming, exportPlan)
        )
        val edit = GlTransitionProductionEdit(
            outgoing.copy(), incoming.copy(), exportPlan, segments
        )
        return requireNotNull(
            GlTransitionProductionTimelinePlanner.plan(
                listOf(outgoing, incoming), listOf(edit)
            )
        )
    }

    @Test
    fun keepsOutgoingAudioThroughTransitionThenStartsIncomingAtBoundary() {
        val plan = requireNotNull(GlTransitionProductionAudioPlanner.plan(timeline()))

        assertEquals(3, plan.size)
        assertEquals(listOf(0L, 600L, 1_000L), plan.map { it.outputStartMs })
        assertEquals(listOf(600L, 1_000L, 1_600L), plan.map { it.outputEndMs })

        // Outgoing clip's tail supplies the transition interval.
        assertEquals("out", plan[1].clip.id)
        assertEquals(600L, plan[1].sourceStartMs)
        assertEquals(400L, plan[1].sourceDurationMs)
        assertEquals(0.6f, plan[1].volume)

        // Incoming source begins after the transition-consumed head.
        assertEquals("in", plan[2].clip.id)
        assertEquals(400L, plan[2].sourceStartMs)
        assertEquals(600L, plan[2].sourceDurationMs)
        assertEquals(0.8f, plan[2].volume)
        assertEquals(1_600L, plan.last().outputEndMs)
    }

    @Test
    fun mapsAudioDurationUsingEachClipsPlaybackSpeed() {
        val outgoing = clip("out", 0L, speed = 2f)
        val incoming = clip("in", 500L, speed = 0.5f)
        val plan = GlTransitionProductionAudioPlanner.plan(timeline(outgoing, incoming))

        assertNotNull(plan)
        assertTrue(plan!!.all { it.durationMs > 0L })
        assertEquals(2f, plan.first().speed)
        assertEquals(0.5f, plan.last().speed)
        assertEquals(2_100L, plan.last().outputEndMs)
    }

    @Test
    fun plansPlainClipAudioAndClampsVolumeToSupportedRange() {
        val source = clip("plain", 0L, volume = 3f)
        val projectTimeline = requireNotNull(
            GlTransitionProductionTimelinePlanner.plan(listOf(source), emptyList())
        )

        val plan = requireNotNull(GlTransitionProductionAudioPlanner.plan(projectTimeline))
        assertEquals(1, plan.size)
        assertEquals("plain", plan.single().clip.id)
        assertEquals(0L, plan.single().outputStartMs)
        assertEquals(1_000L, plan.single().outputEndMs)
        assertEquals(1_000L, plan.single().sourceDurationMs)
        assertEquals(2f, plan.single().volume)
    }

    @Test
    fun rejectsNonContiguousTimeline() {
        val valid = timeline()
        val broken = valid.copy(parts = valid.parts.mapIndexed { index, part ->
            if (index == 1) when (part) {
                is GlTransitionProductionTimelinePart.RenderedTransition ->
                    part.copy(outputStartMs = part.outputStartMs + 1L)
                else -> part
            } else part
        })
        assertNull(GlTransitionProductionAudioPlanner.plan(broken))
    }
}
