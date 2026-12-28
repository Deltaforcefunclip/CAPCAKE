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
    @Test
    fun reverseStepJustInsideNewClipUsesPreviousTrimmedSegment() {
        val previous = VideoClip(
            id = "trimmed-previous",
            sourceUri = "content://media/video/a",
            sourceStartMs = 2_000L,
            durationMs = 1_000L,
            sourceDurationMs = 20_000L,
            timelineStartMs = 0L
        )
        val current = VideoClip(
            id = "new-source",
            sourceUri = "content://media/video/b",
            sourceStartMs = 0L,
            durationMs = 2_000L,
            timelineStartMs = 1_000L
        )

        val target = CupcakeTimelineMapper.resolveStepTarget(
            listOf(previous, current), 1_017L, -1
        )
        val mapped = CupcakeTimelineMapper.timelinePositionForStep(
            listOf(previous, current), 1_017L, 2_983L, -1
        )

        assertEquals("trimmed-previous", target?.clip?.id)
        assertEquals(3_000L, target?.sourcePositionMs)
        assertEquals(983L, mapped)
    }

    @Test
    fun forwardStepAtTrimmedEndUsesNextDifferentSourceSegment() {
        val previous = VideoClip(
            id = "trimmed-previous",
            sourceUri = "content://media/video/a",
            sourceStartMs = 2_000L,
            durationMs = 1_000L,
            sourceDurationMs = 20_000L,
            timelineStartMs = 0L
        )
        val next = VideoClip(
            id = "next-source",
            sourceUri = "content://media/video/b",
            sourceStartMs = 5_000L,
            durationMs = 2_000L,
            timelineStartMs = 1_000L
        )

        val target = CupcakeTimelineMapper.resolveStepTarget(
            listOf(previous, next), 983L, 1
        )
        val mapped = CupcakeTimelineMapper.timelinePositionForStep(
            listOf(previous, next), 983L, 5_017L, 1
        )

        assertEquals("next-source", target?.clip?.id)
        assertEquals(5_000L, target?.sourcePositionMs)
        assertEquals(1_017L, mapped)
    }

    @Test
    fun reverseStepAtCutSelectsPreviousClipEvenWhenSourceUriDiffers() {
        val previous = VideoClip(
            id = "previous",
            sourceUri = "content://media/video/a",
            sourceStartMs = 2_000L,
            durationMs = 1_000L,
            timelineStartMs = 0L
        )
        val current = VideoClip(
            id = "current",
            sourceUri = "content://media/video/b",
            sourceStartMs = 5_000L,
            durationMs = 2_000L,
            timelineStartMs = 1_000L
        )

        val target = CupcakeTimelineMapper.resolveStepTarget(
            listOf(previous, current), 1_000L, -1
        )

        assertEquals("previous", target?.clip?.id)
        assertEquals(3_000L, target?.sourcePositionMs)
    }

    @Test
    fun reverseStepResultMapsBackIntoPreviousDifferentSourceClip() {
        val previous = VideoClip(
            id = "previous",
            sourceUri = "content://media/video/a",
            sourceStartMs = 2_000L,
            durationMs = 1_000L,
            timelineStartMs = 0L
        )
        val current = VideoClip(
            id = "current",
            sourceUri = "content://media/video/b",
            sourceStartMs = 5_000L,
            durationMs = 2_000L,
            timelineStartMs = 1_000L
        )

        val mapped = CupcakeTimelineMapper.timelinePositionForStep(
            listOf(previous, current), 1_000L, 2_983L, -1
        )

        assertEquals(983L, mapped)
    }

}


class CupcakePreviewRendererPolicyTest {

    private fun readyConditions() = CupcakePreviewRendererPolicy.Conditions(
        featureEnabled = true,
        playbackActive = false,
        scrubGestureActive = true,
        engineSurfaceAttached = true,
        engineFrameReady = true
    )

    @Test
    fun switchesToEngineOnlyWhenPausedScrubbingAndFrameReady() {
        val action = CupcakePreviewRendererPolicy.decide(
            CupcakePreviewRendererPolicy.Renderer.EXOPLAYER,
            readyConditions()
        )
        assertEquals(CupcakePreviewRendererPolicy.Action.SHOW_SCRUB_ENGINE, action)
    }

    @Test
    fun playbackAlwaysKeepsExoPlayerAsRenderer() {
        val conditions = readyConditions().copy(playbackActive = true)
        val action = CupcakePreviewRendererPolicy.decide(
            CupcakePreviewRendererPolicy.Renderer.EXOPLAYER,
            conditions
        )
        assertEquals(CupcakePreviewRendererPolicy.Action.KEEP_CURRENT, action)
    }

    @Test
    fun engineIsNotShownBeforeFirstFrameIsReady() {
        val conditions = readyConditions().copy(engineFrameReady = false)
        val action = CupcakePreviewRendererPolicy.decide(
            CupcakePreviewRendererPolicy.Renderer.EXOPLAYER,
            conditions
        )
        assertEquals(CupcakePreviewRendererPolicy.Action.KEEP_CURRENT, action)
    }

    @Test
    fun engineMustDetachBeforeExoPlayerIsShownAgain() {
        val conditions = readyConditions().copy(scrubGestureActive = false)
        val action = CupcakePreviewRendererPolicy.decide(
            CupcakePreviewRendererPolicy.Renderer.SCRUB_ENGINE,
            conditions
        )
        assertEquals(
            CupcakePreviewRendererPolicy.Action.DETACH_ENGINE_BEFORE_SHOWING_EXOPLAYER,
            action
        )
    }

    @Test
    fun disabledFeatureCannotActivateEngine() {
        val conditions = readyConditions().copy(featureEnabled = false)
        val action = CupcakePreviewRendererPolicy.decide(
            CupcakePreviewRendererPolicy.Renderer.EXOPLAYER,
            conditions
        )
        assertEquals(CupcakePreviewRendererPolicy.Action.KEEP_CURRENT, action)
    }
    @Test
    fun missingResolvedTargetMustNotBeTreatedAsNativeEligible() {
        val conditions = readyConditions().copy(scrubGestureActive = false)
        assertEquals(
            CupcakePreviewRendererPolicy.Action.KEEP_CURRENT,
            CupcakePreviewRendererPolicy.decide(
                CupcakePreviewRendererPolicy.Renderer.EXOPLAYER,
                conditions
            )
        )
    }

}
