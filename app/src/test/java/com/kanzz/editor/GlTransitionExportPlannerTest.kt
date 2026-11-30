package com.kanzz.editor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertNotNull
import org.junit.Test

class GlTransitionExportPlannerTest {

    private fun clip(
        id: String,
        start: Long,
        duration: Long = 1_000L,
        sourceStart: Long = 0L,
        sourceDuration: Long = sourceStart + duration,
        speed: Float = 1f
    ) = VideoClip(
        id = id,
        sourceUri = "file:///$id.mp4",
        sourceStartMs = sourceStart,
        durationMs = duration,
        sourceDurationMs = sourceDuration,
        timelineStartMs = start,
        speed = speed
    )

    private fun transition(
        name: String = "Fade",
        duration: Long = 400L
    ) = VideoTransition(
        leftClipId = "out",
        rightClipId = "in",
        durationMs = duration,
        glTransitionName = name
    )

    @Test
    fun plansFadeUsingOutgoingTailAndIncomingHead() {
        val outgoing = clip("out", 0L, sourceStart = 200L, sourceDuration = 1_200L)
        val incoming = clip("in", 1_000L, sourceStart = 100L, sourceDuration = 1_100L)

        val plan = GlTransitionExportPlanner.plan(outgoing, incoming, transition())

        assertNotNull(plan)
        assertEquals(400L, plan!!.durationMs)
        assertEquals(600L, plan.timelineStartMs)
        assertEquals(1_000L, plan.timelineEndMs)
        assertEquals(800L, plan.outgoingSourceStartMs)
        assertEquals(400L, plan.outgoingSourceDurationMs)
        assertEquals(100L, plan.incomingSourceStartMs)
        assertEquals(400L, plan.incomingSourceDurationMs)
    }

    @Test
    fun clampsDurationAndMapsDifferentPlaybackSpeeds() {
        val outgoing = clip("out", 0L, duration = 300L, sourceStart = 100L,
            sourceDuration = 400L, speed = 2f)
        val incoming = clip("in", 150L, duration = 800L, sourceStart = 50L,
            sourceDuration = 900L, speed = 0.5f)

        val plan = GlTransitionExportPlanner.plan(outgoing, incoming, transition(duration = 900L))

        assertNotNull(plan)
        assertEquals(150L, plan!!.durationMs)
        assertEquals(0L, plan.timelineStartMs)
        assertEquals(150L, plan.timelineEndMs)
        assertEquals(100L, plan.outgoingSourceStartMs)
        assertEquals(300L, plan.outgoingSourceDurationMs)
        assertEquals(50L, plan.incomingSourceStartMs)
        assertEquals(75L, plan.incomingSourceDurationMs)
        assertEquals(2f, plan.outgoingSpeed)
        assertEquals(0.5f, plan.incomingSpeed)
    }

    @Test
    fun acceptsEveryProductionShaderAndRejectsUnknownNames() {
        val outgoing = clip("out", 0L)
        val incoming = clip("in", 1_000L)

        listOf("Fade", "DirectionalWipe", "Pixelize", "CrossZoom").forEach { name ->
            val plan = GlTransitionExportPlanner.plan(outgoing, incoming, transition(name))
            assertNotNull("Expected $name", plan)
            assertEquals(name, plan!!.transitionName)
        }
        assertNull(GlTransitionExportPlanner.plan(outgoing, incoming, transition("Cube")))
        assertNull(GlTransitionExportPlanner.plan(
            outgoing, incoming.copy(timelineStartMs = 1_001L), transition()
        ))
    }

    @Test
    fun rejectsInvalidSourceBoundsAndPlaybackSpeed() {
        val outgoing = clip("out", 0L, sourceStart = 900L, sourceDuration = 1_000L)
        val incoming = clip("in", 1_000L)
        assertNull(GlTransitionExportPlanner.plan(outgoing, incoming, transition()))

        val invalidSpeed = clip("out", 0L, speed = Float.NaN)
        assertNull(GlTransitionExportPlanner.plan(invalidSpeed, incoming, transition()))
    }
}
