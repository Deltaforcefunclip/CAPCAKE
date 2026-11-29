package com.kanzz.editor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertNotNull
import org.junit.Test

class GlTransitionPreviewResolverTest {

    private fun clip(
        id: String,
        start: Long,
        sourceStart: Long = 0L,
        duration: Long = 1_000L,
        speed: Float = 1f
    ) = VideoClip(
        id = id,
        sourceUri = "file:///$id.mp4",
        sourceStartMs = sourceStart,
        durationMs = duration,
        sourceDurationMs = sourceStart + duration,
        timelineStartMs = start,
        speed = speed
    )

    @Test
    fun resolvesOnlyInsideTransitionWindow() {
        val outgoing = clip("out", 0L)
        val incoming = clip("in", 1_000L)
        val transition = VideoTransition(
            leftClipId = "out",
            rightClipId = "in",
            durationMs = 400L,
            glTransitionName = "Fade"
        )

        assertNull(GlTransitionPreviewClock.frameAt(outgoing, incoming, transition, 599L))
        assertNotNull(GlTransitionPreviewClock.frameAt(outgoing, incoming, transition, 600L))
        assertNotNull(GlTransitionPreviewClock.frameAt(outgoing, incoming, transition, 999L))
        assertNull(GlTransitionPreviewClock.frameAt(outgoing, incoming, transition, 1_000L))
    }

    @Test
    fun mapsTimelineProgressToBothSourceClocks() {
        val outgoing = clip("out", 0L, sourceStart = 200L, duration = 1_000L)
        val incoming = clip("in", 1_000L, sourceStart = 50L, duration = 1_000L)
        val transition = VideoTransition(
            leftClipId = "out",
            rightClipId = "in",
            durationMs = 400L,
            glTransitionName = "Fade"
        )

        val frame = GlTransitionPreviewClock.frameAt(
            outgoing, incoming, transition, 700L
        )

        assertNotNull(frame)
        assertEquals(0.25f, frame!!.progress, 0.0001f)
        assertEquals(700L, frame.presentationTimeMs)
        assertEquals(900L, frame.outgoingSourceTimeMs)
        assertEquals(150L, frame.incomingSourceTimeMs)
    }

    @Test
    fun resolverRejectsStaleOrNonAdjacentTransitionLinks() {
        val first = clip("first", 0L)
        val second = clip("second", 1_000L)
        val third = clip("third", 2_000L)
        val stale = VideoTransition(
            leftClipId = "first",
            rightClipId = "third",
            durationMs = 300L,
            glTransitionName = "Fade"
        )

        assertNull(
            GlTransitionPreviewResolver.resolveAt(
                listOf(first, second, third), listOf(stale), 800L
            )
        )
    }

    @Test
    fun resolverReturnsMatchingAdjacentGlTransition() {
        val first = clip("first", 0L)
        val second = clip("second", 1_000L)
        val transition = VideoTransition(
            leftClipId = "first",
            rightClipId = "second",
            durationMs = 300L,
            glTransitionName = "CrossZoom"
        )

        val frame = GlTransitionPreviewResolver.resolveAt(
            listOf(first, second), listOf(transition), 800L
        )

        assertNotNull(frame)
        assertEquals("CrossZoom", frame!!.transitionName)
        assertEquals("first", frame.outgoingClipId)
        assertEquals("second", frame.incomingClipId)
    }

    @Test
    fun clipsWithPlaybackSpeedRemainBoundedToSourceRanges() {
        val outgoing = clip("out", 0L, sourceStart = 100L, duration = 1_000L, speed = 2f)
        val incoming = clip("in", 500L, sourceStart = 300L, duration = 1_000L, speed = 0.5f)
        val transition = VideoTransition(
            leftClipId = "out",
            rightClipId = "in",
            durationMs = 200L,
            glTransitionName = "Fade"
        )

        val frame = GlTransitionPreviewClock.frameAt(
            outgoing, incoming, transition, 400L
        )

        assertNotNull(frame)
        assertEquals(0.5f, frame!!.progress, 0.0001f)
        assertEquals(900L, frame.outgoingSourceTimeMs)
        assertEquals(350L, frame.incomingSourceTimeMs)
        assert(frame.outgoingSourceTimeMs in outgoing.sourceStartMs..outgoing.sourceEndMs)
        assert(frame.incomingSourceTimeMs in incoming.sourceStartMs..incoming.sourceEndMs)
    }

    @Test
    fun transitionDurationIsClampedToBothClipTimelineDurations() {
        val outgoing = clip("out", 0L, duration = 300L, speed = 1f)
        val incoming = clip("in", 300L, duration = 1_000L, speed = 1f)
        val transition = VideoTransition(
            leftClipId = "out",
            rightClipId = "in",
            durationMs = 900L,
            glTransitionName = "Fade"
        )

        // The outgoing clip is only 300 ms long, so the transition occupies
        // [0, 300) and cannot leak into the incoming clip's normal playback.
        assertNotNull(GlTransitionPreviewClock.frameAt(outgoing, incoming, transition, 0L))
        assertNotNull(GlTransitionPreviewClock.frameAt(outgoing, incoming, transition, 299L))
        assertNull(GlTransitionPreviewClock.frameAt(outgoing, incoming, transition, 300L))
    }

    @Test
    fun transitionProgressStartsAtZeroAndApproachesOneWithoutCrossingCut() {
        val outgoing = clip("out", 0L)
        val incoming = clip("in", 1_000L)
        val transition = VideoTransition(
            leftClipId = "out",
            rightClipId = "in",
            durationMs = 250L,
            glTransitionName = "Fade"
        )

        val first = GlTransitionPreviewClock.frameAt(
            outgoing, incoming, transition, 750L
        )
        val last = GlTransitionPreviewClock.frameAt(
            outgoing, incoming, transition, 999L
        )

        assertNotNull(first)
        assertNotNull(last)
        assertEquals(0f, first!!.progress, 0.0001f)
        assertEquals(0.996f, last!!.progress, 0.0001f)
        assertEquals(750L, first.presentationTimeMs)
        assertEquals(999L, last.presentationTimeMs)
    }

    @Test
    fun transitionSourceTimestampsRespectNonUnitSpeedAtBothEnds() {
        val outgoing = clip("out", 0L, sourceStart = 100L, duration = 1_000L, speed = 2f)
        val incoming = clip("in", 500L, sourceStart = 300L, duration = 1_000L, speed = 0.5f)
        val transition = VideoTransition(
            leftClipId = "out",
            rightClipId = "in",
            durationMs = 200L,
            glTransitionName = "Fade"
        )

        val first = GlTransitionPreviewClock.frameAt(
            outgoing, incoming, transition, 300L
        )
        val last = GlTransitionPreviewClock.frameAt(
            outgoing, incoming, transition, 499L
        )

        assertNotNull(first)
        assertNotNull(last)
        assertEquals(700L, first!!.outgoingSourceTimeMs)
        assertEquals(300L, first.incomingSourceTimeMs)
        assertEquals(1_098L, last!!.outgoingSourceTimeMs)
        assertEquals(399L, last.incomingSourceTimeMs)
    }

}
