package com.kanzz.editor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class GlTransitionProductionExportPlannerTest {

    private fun clip(id: String, startMs: Long) = VideoClip(
        id = id,
        sourceUri = "file:///$id.mp4",
        sourceStartMs = 0L,
        durationMs = 1_000L,
        sourceDurationMs = 1_000L,
        timelineStartMs = startMs
    )

    private fun transition(left: String, right: String, name: String = "Fade") =
        VideoTransition(
            leftClipId = left,
            rightClipId = right,
            durationMs = 400L,
            glTransitionName = name
        )

    @Test
    fun noGlTransitionsProducesEmptySnapshot() {
        val clips = listOf(clip("a", 0L), clip("b", 1_000L))

        val result = GlTransitionProductionExportPlanner.plan(
            clips,
            listOf(VideoTransition(leftClipId = "a", rightClipId = "b"))
        )

        assertNotNull(result)
        assertEquals(0, result!!.size)
    }

    @Test
    fun snapshotsOneSupportedAdjacentFade() {
        val clips = listOf(clip("a", 0L), clip("b", 1_000L))

        val result = GlTransitionProductionExportPlanner.plan(
            clips,
            listOf(transition("a", "b"))
        )

        assertNotNull(result)
        assertEquals(1, result!!.size)
        assertEquals("a", result.single().outgoingClip.id)
        assertEquals("b", result.single().incomingClip.id)
        assertEquals(600L, result.single().exportPlan.timelineStartMs)
        assertEquals(1_000L, result.single().exportPlan.timelineEndMs)
        assertEquals(true, result.single().renderSegments.isContiguous)
    }

    @Test
    fun acceptsEveryImplementedProductionShaderAndRejectsUnknownShader() {
        val clips = listOf(clip("a", 0L), clip("b", 1_000L))
        listOf(
            "Fade", "DirectionalWipe", "Pixelize", "CrossZoom",
            "OutlineTear", "PaperLayers", "WhipPan", "ColorDistance",
            "Doorway", "ZoomInOut", "SimpleZoom", "Stratify"
        ).forEach { name ->
            val result = GlTransitionProductionExportPlanner.plan(
                clips, listOf(transition("a", "b", name))
            )
            assertNotNull("Expected $name to be supported", result)
            assertEquals(name, result!!.single().transitionName)
        }
        assertNull(
            GlTransitionProductionExportPlanner.plan(
                clips, listOf(transition("a", "b", "UnknownShader"))
            )
        )
    }

    @Test
    fun rejectsNonAdjacentReferences() {
        val clips = listOf(clip("a", 0L), clip("b", 1_000L), clip("c", 2_000L))
        assertNull(
            GlTransitionProductionExportPlanner.plan(clips, listOf(transition("a", "c")))
        )
    }

    @Test
    fun acceptsTwoAdjacentTransitionsSharingMiddleClipWhenSourceWindowsDoNotOverlap() {
        val clips = listOf(clip("a", 0L), clip("b", 1_000L), clip("c", 2_000L))

        val result = GlTransitionProductionExportPlanner.plan(
            clips,
            listOf(transition("a", "b"), transition("b", "c"))
        )

        assertNotNull(result)
        assertEquals(2, result!!.size)
    }

    @Test
    fun rejectsSharedMiddleClipWhenTransitionSourceWindowsOverlap() {
        val clips = listOf(clip("a", 0L), clip("b", 1_000L), clip("c", 2_000L))
        val longTransition = VideoTransition(
            leftClipId = "a", rightClipId = "b", durationMs = 700L,
            glTransitionName = "Fade"
        )
        val secondLongTransition = VideoTransition(
            leftClipId = "b", rightClipId = "c", durationMs = 400L,
            glTransitionName = "Fade"
        )
        assertNull(
            GlTransitionProductionExportPlanner.plan(clips, listOf(longTransition, secondLongTransition))
        )
    }

    @Test
    fun rejectsTransitionWhoseClipIsNotInProjectSnapshot() {
        val clips = listOf(clip("a", 0L), clip("b", 1_000L))

        assertNull(
            GlTransitionProductionExportPlanner.plan(
                clips,
                listOf(transition("missing", "b"))
            )
        )
    }
}
