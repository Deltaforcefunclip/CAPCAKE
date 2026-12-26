package com.kanzz.editor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CupcakeTimelineMapperTest {

    @Test
    fun mapsTrimmedClipAtDoubleSpeed() {
        val clip = VideoClip(
            sourceUri = "content://media/video/1",
            sourceStartMs = 1_000L,
            durationMs = 6_000L,
            sourceDurationMs = 10_000L,
            timelineStartMs = 5_000L,
            speed = 2f
        )

        val result = CupcakeTimelineMapper.resolve(listOf(clip), 5_750L)

        assertEquals(clip.id, result?.clip?.id)
        assertEquals(2_500L, result?.sourcePositionMs)
    }

    @Test
    fun mapsHalfSpeedWithoutChangingSourceInPoint() {
        val clip = VideoClip(
            sourceUri = "content://media/video/2",
            sourceStartMs = 3_000L,
            durationMs = 2_000L,
            sourceDurationMs = 8_000L,
            timelineStartMs = 0L,
            speed = 0.5f
        )

        val result = CupcakeTimelineMapper.resolve(listOf(clip), 1_000L)

        assertEquals(3_500L, result?.sourcePositionMs)
    }

    @Test
    fun returnsNullForEmptyTimelineArea() {
        val first = VideoClip(
            sourceUri = "content://media/video/3",
            sourceStartMs = 0L,
            durationMs = 1_000L,
            timelineStartMs = 0L
        )
        val second = VideoClip(
            sourceUri = "content://media/video/4",
            sourceStartMs = 0L,
            durationMs = 1_000L,
            timelineStartMs = 2_000L
        )

        assertNull(CupcakeTimelineMapper.resolve(listOf(first, second), 1_500L))
    }

    @Test
    fun exactBoundaryBelongsToNextClip() {
        val first = VideoClip(
            sourceUri = "content://media/video/5",
            sourceStartMs = 0L,
            durationMs = 1_000L,
            timelineStartMs = 0L
        )
        val second = VideoClip(
            sourceUri = "content://media/video/6",
            sourceStartMs = 700L,
            durationMs = 1_000L,
            timelineStartMs = 1_000L
        )

        val result = CupcakeTimelineMapper.resolve(listOf(first, second), 1_000L)

        assertEquals(second.id, result?.clip?.id)
        assertEquals(700L, result?.sourcePositionMs)
    }

    @Test
    fun splitSegmentsFromSameFileKeepTheirOwnSourceOffsets() {
        val firstSegment = VideoClip(
            id = "segment-a",
            sourceUri = "content://media/video/7",
            sourceStartMs = 0L,
            durationMs = 500L,
            timelineStartMs = 0L
        )
        val secondSegment = VideoClip(
            id = "segment-b",
            sourceUri = "content://media/video/7",
            sourceStartMs = 500L,
            durationMs = 500L,
            timelineStartMs = 500L
        )

        val result = CupcakeTimelineMapper.resolve(listOf(firstSegment, secondSegment), 600L)

        assertEquals("segment-b", result?.clip?.id)
        assertEquals(600L, result?.sourcePositionMs)
    }
}
