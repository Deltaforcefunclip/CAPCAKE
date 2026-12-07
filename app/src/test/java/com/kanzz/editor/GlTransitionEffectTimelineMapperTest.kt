package com.kanzz.editor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class GlTransitionEffectTimelineMapperTest {
    private fun clip(speed: Float = 1f) = VideoClip(
        id = "clip-a",
        sourceUri = "file:///source.mp4",
        sourceStartMs = 1_000L,
        durationMs = 10_000L,
        sourceDurationMs = 10_000L,
        timelineStartMs = 5_000L,
        speed = speed
    )

    @Test
    fun mapsEffectIntersectionForOutgoingRemainder() {
        val original = clip()
        val part = GlTransitionProductionTimelinePart.Source(
            clip = original,
            sourceStartMs = 1_000L,
            sourceDurationMs = 6_000L,
            speed = 1f,
            outputStartMs = 0L,
            outputEndMs = 6_000L
        )
        val result = GlTransitionEffectTimelineMapper.map(
            part,
            listOf(EffectClip(effectName = "Black & White", startTimeMs = 4_000L, durationMs = 3_000L))
        )
        assertNotNull(result)
        assertEquals(1, result!!.size)
        assertEquals("clip-a", result[0].sourceClipIds.single())
        assertEquals(0L, result[0].localStartMs)
        assertEquals(2_000L, result[0].localEndMs)
        assertEquals(0L, result[0].outputStartMs)
        assertEquals(2_000L, result[0].outputEndMs)
    }

    @Test
    fun mapsEffectIntersectionForIncomingRemainderAtHalfSpeed() {
        val original = clip(speed = 0.5f)
        val part = GlTransitionProductionTimelinePart.Source(
            clip = original,
            sourceStartMs = 5_000L,
            sourceDurationMs = 6_000L,
            speed = 0.5f,
            outputStartMs = 8_000L,
            outputEndMs = 20_000L
        )
        val result = GlTransitionEffectTimelineMapper.map(
            part,
            listOf(EffectClip(effectName = "Cahaya Lembut", startTimeMs = 13_000L, durationMs = 8_000L))
        )
        assertNotNull(result)
        assertEquals(1, result!!.size)
        assertEquals(0L, result[0].localStartMs)
        assertEquals(8_000L, result[0].localEndMs)
        assertEquals(8_000L, result[0].outputStartMs)
        assertEquals(16_000L, result[0].outputEndMs)
    }

    @Test
    fun ignoresEffectsOutsideRetainedSourceWindow() {
        val part = GlTransitionProductionTimelinePart.Source(
            clip = clip(),
            sourceStartMs = 4_000L,
            sourceDurationMs = 2_000L,
            speed = 1f,
            outputStartMs = 6_000L,
            outputEndMs = 8_000L
        )
        val result = GlTransitionEffectTimelineMapper.map(
            part,
            listOf(EffectClip(effectName = "Black & White", startTimeMs = 5_000L, durationMs = 1_000L))
        )
        assertNotNull(result)
        assertEquals(0, result!!.size)
    }

    @Test
    fun rejectsInvalidSourceWindow() {
        val part = GlTransitionProductionTimelinePart.Source(
            clip = clip(),
            sourceStartMs = 9_000L,
            sourceDurationMs = 3_000L,
            speed = 1f,
            outputStartMs = 0L,
            outputEndMs = 3_000L
        )
        assertNull(GlTransitionEffectTimelineMapper.map(part, emptyList()))
    }

    @Test
    fun mapsEffectForDoubleSpeedUsingPostSpeedTimelineClock() {
        val original = clip(speed = 2f)
        val part = GlTransitionProductionTimelinePart.Source(
            clip = original,
            sourceStartMs = 1_000L,
            sourceDurationMs = 6_000L,
            speed = 2f,
            outputStartMs = 2_000L,
            outputEndMs = 5_000L
        )
        val result = GlTransitionEffectTimelineMapper.map(
            part,
            listOf(
                EffectClip(
                    effectName = "Black & White",
                    startTimeMs = 5_500L,
                    durationMs = 1_000L
                )
            )
        )

        assertNotNull(result)
        assertEquals(1, result!!.size)
        // Speed is applied before EditedMediaItem video effects in Media3.
        // The GL shader therefore receives the post-speed segment clock:
        // 500..1500 ms, not the 1000..3000 ms source-media clock.
        assertEquals(500L, result[0].localStartMs)
        assertEquals(1_500L, result[0].localEndMs)
        assertEquals(2_500L, result[0].outputStartMs)
        assertEquals(3_500L, result[0].outputEndMs)
    }

    @Test
    fun mapsPartialEffectOnHalfSpeedRetainedSegmentUsingTimelineClock() {
        val original = clip(speed = 0.5f)
        val part = GlTransitionProductionTimelinePart.Source(
            clip = original,
            sourceStartMs = 5_000L,
            sourceDurationMs = 6_000L,
            speed = 0.5f,
            outputStartMs = 8_000L,
            outputEndMs = 20_000L
        )
        val result = GlTransitionEffectTimelineMapper.map(
            part,
            listOf(
                EffectClip(
                    effectName = "Cahaya Lembut",
                    startTimeMs = 14_000L,
                    durationMs = 2_000L
                )
            )
        )

        assertNotNull(result)
        assertEquals(1, result!!.size)
        // The retained segment starts at project time 13,000 ms. At 0.5x,
        // the 14,000..16,000 ms effect interval maps to 1,000..3,000 ms
        // on the post-speed segment clock.
        assertEquals(1_000L, result[0].localStartMs)
        assertEquals(3_000L, result[0].localEndMs)
        assertEquals(9_000L, result[0].outputStartMs)
        assertEquals(11_000L, result[0].outputEndMs)
    }

}
