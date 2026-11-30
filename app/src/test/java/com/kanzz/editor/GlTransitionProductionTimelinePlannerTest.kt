package com.kanzz.editor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GlTransitionProductionTimelinePlannerTest {

    private fun clip(id: String, startMs: Long, durationMs: Long = 1_000L) = VideoClip(
        id = id,
        sourceUri = "file:///$id.mp4",
        sourceStartMs = 0L,
        durationMs = durationMs,
        sourceDurationMs = durationMs,
        timelineStartMs = startMs
    )

    private fun glTransition(
        outgoing: VideoClip,
        incoming: VideoClip,
        name: String = "Fade",
        durationMs: Long = 400L
    ): GlTransitionProductionEdit {
        val transition = VideoTransition(
            leftClipId = outgoing.id,
            rightClipId = incoming.id,
            durationMs = durationMs,
            glTransitionName = name
        )
        val plan = requireNotNull(GlTransitionExportPlanner.plan(outgoing, incoming, transition))
        val segments = requireNotNull(
            GlTransitionRenderSegmentPlanner.plan(outgoing, incoming, plan)
        )
        return GlTransitionProductionEdit(
            outgoing.copy(), incoming.copy(), plan, segments, transitionName = name
        )
    }

    private fun fade(outgoing: VideoClip, incoming: VideoClip) =
        glTransition(outgoing, incoming)

    @Test
    fun expandsFadeIntoBeforeTransitionAfterAndFollowingClip() {
        val a = clip("a", 0L)
        val b = clip("b", 1_000L)
        val c = clip("c", 2_000L, 500L)

        val result = GlTransitionProductionTimelinePlanner.plan(
            listOf(a, b, c),
            listOf(fade(a, b))
        )

        assertNotNull(result)
        result!!
        assertTrue(result.isContiguous)
        assertEquals(2_100L, result.durationMs)
        assertEquals(4, result.parts.size)
        assertEquals(600L, result.parts[0].durationMs)
        assertTrue(result.parts[1] is GlTransitionProductionTimelinePart.RenderedTransition)
        assertEquals(400L, result.parts[1].durationMs)
        assertEquals(600L, result.parts[2].durationMs)
        assertEquals(500L, result.parts[3].durationMs)
        assertEquals(1_600L, result.parts[3].outputStartMs)
    }



    @Test
    fun supportsTwoConsecutiveGlTransitionsSharingMiddleClip() {
        val a = clip("a", 0L)
        val b = clip("b", 1_000L)
        val c = clip("c", 2_000L)
        val first = glTransition(a, b, "Fade")
        val second = glTransition(b, c, "CrossZoom")

        val result = GlTransitionProductionTimelinePlanner.plan(
            listOf(a, b, c),
            listOf(first, second)
        )

        assertNotNull(result)
        result!!
        assertTrue(result.isContiguous)
        assertEquals(2_200L, result.durationMs)
        assertEquals(5, result.parts.size)
        assertTrue(result.parts[0] is GlTransitionProductionTimelinePart.Source)
        assertEquals(600L, result.parts[0].durationMs)
        assertEquals("Fade",
            (result.parts[1] as GlTransitionProductionTimelinePart.RenderedTransition)
                .edit.transitionName)
        assertEquals(400L, result.parts[1].durationMs)
        assertTrue(result.parts[2] is GlTransitionProductionTimelinePart.Source)
        assertEquals(200L, result.parts[2].durationMs)
        assertEquals(400L, result.parts[3].durationMs)
        assertEquals("CrossZoom",
            (result.parts[3] as GlTransitionProductionTimelinePart.RenderedTransition)
                .edit.transitionName)
        assertEquals(600L, result.parts[4].durationMs)

        val audio = GlTransitionProductionAudioPlanner.plan(result)
        assertNotNull(audio)
        assertEquals(5, audio!!.size)
        assertEquals(listOf("a", "a", "b", "b", "c"), audio.map { it.clip.id })
        assertEquals(2_200L, audio.last().outputEndMs)
    }

    @Test
    fun supportsAllImplementedShaderNamesInChainedTimeline() {
        val names = listOf("Fade", "DirectionalWipe", "Pixelize", "CrossZoom")
        names.forEach { name ->
            val a = clip("a-$name", 0L)
            val b = clip("b-$name", 1_000L)
            val edit = glTransition(a, b, name)
            val result = GlTransitionProductionTimelinePlanner.plan(listOf(a, b), listOf(edit))
            assertNotNull("Expected $name timeline", result)
            val transitionPart = result!!.parts
                .filterIsInstance<GlTransitionProductionTimelinePart.RenderedTransition>()
                .single()
            assertEquals(name, transitionPart.edit.transitionName)
        }
    }

    @Test
    fun rejectsChainedTransitionsThatConsumeMiddleClipMoreThanOnce() {
        val a = clip("a", 0L)
        val b = clip("b", 1_000L)
        val c = clip("c", 2_000L)
        val first = glTransition(a, b, durationMs = 700L)
        val second = glTransition(b, c, durationMs = 400L)

        assertNull(
            GlTransitionProductionTimelinePlanner.plan(listOf(a, b, c), listOf(first, second))
        )
    }

    @Test
    fun mapsOneEffectContinuouslyAcrossBeforeTransitionAndIncomingRemainder() {
        val outgoing = clip("out", 0L)
        val incoming = clip("in", 1_000L)
        val effect = EffectClip(
            effectName = "Black & White",
            startTimeMs = 500L,
            durationMs = 600L,
            opacity = 0.7f,
            intensity = 0.8f
        )

        val result = GlTransitionProductionTimelinePlanner.plan(
            listOf(outgoing, incoming),
            listOf(fade(outgoing, incoming)),
            listOf(effect)
        )

        assertNotNull(result)
        val mapped = result!!.mappedEffects
        assertEquals(3, mapped.size)

        // Outgoing pre-roll: project 500..600 -> output 500..600.
        assertEquals(listOf("out"), mapped[0].sourceClipIds)
        assertEquals(500L, mapped[0].outputStartMs)
        assertEquals(600L, mapped[0].outputEndMs)

        // Rendered transition: project 600..1,000 -> output 600..1,000.
        assertEquals(listOf("out", "in"), mapped[1].sourceClipIds)
        assertEquals(0L, mapped[1].localStartMs)
        assertEquals(400L, mapped[1].localEndMs)
        assertEquals(600L, mapped[1].outputStartMs)
        assertEquals(1_000L, mapped[1].outputEndMs)

        // Incoming remainder starts at the incoming clip cut (1,000 ms),
        // not at source-offset-derived project time (1,400 ms).
        assertEquals(listOf("in"), mapped[2].sourceClipIds)
        assertEquals(0L, mapped[2].localStartMs)
        assertEquals(100L, mapped[2].localEndMs)
        assertEquals(1_000L, mapped[2].outputStartMs)
        assertEquals(1_100L, mapped[2].outputEndMs)
        assertEquals(effect.intensity, mapped[2].sourceEffect.intensity)
    }

    @Test
    fun supportsFadeAtBeginningWithoutOutgoingPreroll() {
        val a = clip("a", 0L, 400L)
        val b = clip("b", 400L, 1_000L)

        val result = GlTransitionProductionTimelinePlanner.plan(
            listOf(a, b),
            listOf(fade(a, b))
        )

        assertNotNull(result)
        assertEquals(1_000L, result!!.durationMs)
        assertEquals(2, result.parts.size)
        assertTrue(result.parts.first() is GlTransitionProductionTimelinePart.RenderedTransition)
    }


    @Test
    fun sourceSegmentFactoryPreservesClipEditsAndUsesExactSourceWindow() {
        val original = clip("styled", 0L, 1_000L).copy(
            sourceStartMs = 200L,
            sourceDurationMs = 2_000L,
            volume = 0.65f,
            speed = 1f,
            rotationDegrees = 17f,
            transformScale = 1.4f,
            transformX = 12f,
            transformY = -8f,
            colorGrading = ColorGrading(exposure = 0.25f),
            zoomInDurationMs = 150L,
            zoomOutDurationMs = 100L
        )
        val part = GlTransitionProductionTimelinePart.Source(
            clip = original,
            sourceStartMs = 500L,
            sourceDurationMs = 400L,
            speed = 1f,
            outputStartMs = 700L,
            outputEndMs = 1_100L
        )

        val exportClip = GlTransitionSourceClipFactory.toExportClip(part)

        assertNotNull(exportClip)
        exportClip!!
        assertEquals(500L, exportClip.sourceStartMs)
        assertEquals(400L, exportClip.durationMs)
        assertEquals(700L, exportClip.timelineStartMs)
        assertEquals(2_000L, exportClip.sourceDurationMs)
        assertEquals(original.volume, exportClip.volume)
        assertEquals(original.speed, exportClip.speed)
        assertEquals(original.rotationDegrees, exportClip.rotationDegrees)
        assertEquals(original.transformScale, exportClip.transformScale)
        assertEquals(original.transformX, exportClip.transformX)
        assertEquals(original.transformY, exportClip.transformY)
        assertEquals(original.colorGrading, exportClip.colorGrading)
        assertEquals(0L, exportClip.zoomInDurationMs)
        assertEquals(0L, exportClip.zoomOutDurationMs)
    }


    @Test
    fun sourceSegmentFactoryKeepsZoomOnlyWhenOriginalEdgeRemains() {
        val original = clip("zoom", 0L, 1_000L).copy(
            zoomInDurationMs = 200L,
            zoomOutDurationMs = 300L
        )
        val outgoingRemainder = GlTransitionProductionTimelinePart.Source(
            clip = original,
            sourceStartMs = 0L,
            sourceDurationMs = 600L,
            speed = 1f,
            outputStartMs = 0L,
            outputEndMs = 600L
        )
        val incomingRemainder = GlTransitionProductionTimelinePart.Source(
            clip = original,
            sourceStartMs = 400L,
            sourceDurationMs = 600L,
            speed = 1f,
            outputStartMs = 600L,
            outputEndMs = 1_200L
        )

        val outgoing = requireNotNull(GlTransitionSourceClipFactory.toExportClip(outgoingRemainder))
        val incoming = requireNotNull(GlTransitionSourceClipFactory.toExportClip(incomingRemainder))

        assertEquals(200L, outgoing.zoomInDurationMs)
        assertEquals(0L, outgoing.zoomOutDurationMs)
        assertEquals(0L, incoming.zoomInDurationMs)
        assertEquals(300L, incoming.zoomOutDurationMs)
    }

    @Test
    fun sourceSegmentFactoryRejectsOutOfBoundsSourceWindow() {
        val original = clip("bounded", 0L, 1_000L)
        val part = GlTransitionProductionTimelinePart.Source(
            clip = original,
            sourceStartMs = 900L,
            sourceDurationMs = 200L,
            speed = 1f,
            outputStartMs = 0L,
            outputEndMs = 200L
        )

        assertNull(GlTransitionSourceClipFactory.toExportClip(part))
    }

    @Test
    fun rejectsEditThatDoesNotMatchAdjacentClipSnapshot() {
        val a = clip("a", 0L)
        val b = clip("b", 1_000L)
        val c = clip("c", 1_000L)

        assertNull(
            GlTransitionProductionTimelinePlanner.plan(
                listOf(a, c),
                listOf(fade(a, b))
            )
        )
    }

    @Test
    fun rejectsDuplicateOrMissingTransitionParticipants() {
        val a = clip("a", 0L)
        val b = clip("b", 1_000L)
        val edit = fade(a, b)

        assertNull(GlTransitionProductionTimelinePlanner.plan(listOf(a, b), listOf(edit, edit)))
        assertNull(GlTransitionProductionTimelinePlanner.plan(listOf(a), listOf(edit)))
    }

    @Test
    fun rejectsTransitionWhenClipSnapshotChangedAfterPlanning() {
        val a = clip("a", 0L)
        val b = clip("b", 1_000L)
        val edit = fade(a, b)
        val changedIncoming = b.copy(durationMs = 900L, sourceDurationMs = 900L)

        assertNull(
            GlTransitionProductionTimelinePlanner.plan(
                listOf(a, changedIncoming),
                listOf(edit)
            )
        )
    }

    @Test
    fun keepsPlainTimelineUnchangedWhenNoGlEditsExist() {
        val a = clip("a", 0L, 800L)
        val b = clip("b", 800L, 1_200L)

        val result = GlTransitionProductionTimelinePlanner.plan(listOf(a, b), emptyList())

        assertNotNull(result)
        assertEquals(2_000L, result!!.durationMs)
        assertEquals(2, result.parts.size)
        assertTrue(result.parts.all { it is GlTransitionProductionTimelinePart.Source })
    }

    @Test
    fun rejectsMalformedOutgoingSourceSegment() {
        val a = clip("a", 0L)
        val b = clip("b", 1_000L)
        val edit = fade(a, b)
        val before = requireNotNull(edit.renderSegments.before)
        val malformed = edit.copy(
            renderSegments = edit.renderSegments.copy(
                before = before.copy(outgoingSourceStartMs = 1L)
            )
        )

        assertNull(GlTransitionProductionTimelinePlanner.plan(listOf(a, b), listOf(malformed)))
    }

    @Test
    fun rejectsMalformedIncomingRemainderSegment() {
        val a = clip("a", 0L)
        val b = clip("b", 1_000L)
        val edit = fade(a, b)
        val after = requireNotNull(edit.renderSegments.after)
        val malformed = edit.copy(
            renderSegments = edit.renderSegments.copy(
                after = after.copy(
                    incomingSourceDurationMs = after.incomingSourceDurationMs!! - 1L
                )
            )
        )

        assertNull(GlTransitionProductionTimelinePlanner.plan(listOf(a, b), listOf(malformed)))
    }

    @Test
    fun rejectsTransitionSegmentThatDoesNotMatchExportPlan() {
        val a = clip("a", 0L)
        val b = clip("b", 1_000L)
        val edit = fade(a, b)
        val malformed = edit.copy(
            renderSegments = edit.renderSegments.copy(
                transition = edit.renderSegments.transition.copy(
                    outgoingSourceStartMs = edit.exportPlan.outgoingSourceStartMs + 1L
                )
            )
        )

        assertNull(GlTransitionProductionTimelinePlanner.plan(listOf(a, b), listOf(malformed)))
    }

}
