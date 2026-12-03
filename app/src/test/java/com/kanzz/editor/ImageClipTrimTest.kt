package com.kanzz.editor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ImageClipTrimTest {

    @Test
    fun imageRightTrimCanExtendFarBeyondOriginalFiveSeconds() {
        val manager = VideoClipManager()
        val image = VideoClip(
            sourceUri = "content://test/image.jpg",
            sourceStartMs = 0L,
            durationMs = 5_000L,
            sourceDurationMs = 5_000L,
            isImage = true
        )
        manager.clips.add(image)
        manager.recalculateTimeline()

        assertTrue(manager.trimClipEdges(image.id, 0L, 600_000L))
        assertEquals(605_000L, image.durationMs)
        assertEquals(605_000L, manager.durationMs)
    }

    @Test
    fun videoRightTrimStillCannotExceedSourceDuration() {
        val manager = VideoClipManager()
        val video = VideoClip(
            sourceUri = "content://test/video.mp4",
            sourceStartMs = 0L,
            durationMs = 5_000L,
            sourceDurationMs = 5_000L
        )
        manager.clips.add(video)
        manager.recalculateTimeline()

        assertTrue(!manager.trimClipEdges(video.id, 0L, 600_000L))
        assertEquals(5_000L, video.durationMs)
    }
}

// CI validation follows the complete image timeline fix set.
