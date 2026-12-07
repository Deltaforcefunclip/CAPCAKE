package com.kanzz.editor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.File

class GlTransitionProductionVideoSequenceBuilderTest {

    @Test
    fun resolvesSourceAndTransitionPartsInTimelineOrder() {
        val source = sourcePart(0L, 600L)
        val transition = transitionPart(600L, 1000L, "fade-a-b")
        val plan = GlTransitionProductionAssemblyPlan(
            listOf(source, transition, sourcePart(1000L, 1600L)),
            1600L
        )
        val file = File.createTempFile("capcake-transition", ".mp4")
        try {
            file.writeBytes(byteArrayOf(1, 2, 3))
            val resolved = GlTransitionProductionVideoSequenceBuilder.resolveParts(
                plan,
                mapOf("fade-a-b" to file)
            )
            requireNotNull(resolved)
            assertEquals(3, resolved.size)
            assertEquals(
                listOf("Source", "Transition", "Source"),
                resolved.map { it::class.simpleName }
            )
        } finally {
            file.delete()
        }
    }

    @Test
    fun rejectsMissingOrExtraTransitionAssets() {
        val plan = GlTransitionProductionAssemblyPlan(
            listOf(sourcePart(0L, 600L), transitionPart(600L, 1000L, "fade-a-b")),
            1000L
        )
        assertNull(GlTransitionProductionVideoSequenceBuilder.resolveParts(plan, emptyMap()))
        assertNull(
            GlTransitionProductionVideoSequenceBuilder.resolveParts(
                plan,
                mapOf("fade-a-b" to File("missing.mp4"), "unused" to File("unused.mp4"))
            )
        )
    }

    @Test
    fun rejectsEmptyTransitionFile() {
        val plan = GlTransitionProductionAssemblyPlan(
            listOf(transitionPart(0L, 400L, "fade-a-b")),
            400L
        )
        val file = File.createTempFile("capcake-empty", ".mp4")
        try {
            assertNull(
                GlTransitionProductionVideoSequenceBuilder.resolveParts(
                    plan,
                    mapOf("fade-a-b" to file)
                )
            )
        } finally {
            file.delete()
        }
    }

    private fun sourcePart(start: Long, end: Long) =
        GlTransitionProductionAssemblyPart.Source(
            exportClip = clip("source-$start", start),
            outputStartMs = start,
            outputEndMs = end,
            mappedEffects = emptyList()
        )

    private fun transitionPart(start: Long, end: Long, key: String) =
        GlTransitionProductionAssemblyPart.Transition(
            assetKey = key,
            edit = edit(clip("out", 0L), clip("in", 1000L)),
            outputStartMs = start,
            outputEndMs = end,
            mappedEffects = emptyList()
        )

    // Keep fixtures aligned with the production planner's public model.
    private fun clip(id: String, start: Long): VideoClip = VideoClip(
        id = id,
        sourceUri = "file:///tmp/$id.mp4",
        sourceStartMs = 0L,
        durationMs = 1000L,
        timelineStartMs = start
    )

    private fun edit(outgoing: VideoClip, incoming: VideoClip): GlTransitionProductionEdit {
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
        return GlTransitionProductionEdit(outgoing.copy(), incoming.copy(), exportPlan, segments)
    }
}
