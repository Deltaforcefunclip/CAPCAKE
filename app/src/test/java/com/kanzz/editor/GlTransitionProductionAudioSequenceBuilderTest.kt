package com.kanzz.editor

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GlTransitionProductionAudioSequenceBuilderTest {

    private fun parts(): List<GlTransitionProductionAudioPart> {
        val clip = VideoClip(
            id = "audio",
            sourceUri = "file:///audio.mp4",
            sourceStartMs = 0L,
            durationMs = 1_000L,
            sourceDurationMs = 1_000L,
            timelineStartMs = 0L
        )
        return listOf(
            GlTransitionProductionAudioPart(
                clip = clip,
                sourceStartMs = 0L,
                sourceDurationMs = 500L,
                speed = 1f,
                volume = 1f,
                outputStartMs = 0L,
                outputEndMs = 500L
            ),
            GlTransitionProductionAudioPart(
                clip = clip,
                sourceStartMs = 500L,
                sourceDurationMs = 500L,
                speed = 1f,
                volume = 0.5f,
                outputStartMs = 500L,
                outputEndMs = 1_000L
            )
        )
    }

    @Test
    fun acceptsContiguousAudioPlan() {
        assertTrue(GlTransitionProductionAudioSequenceBuilder.isValidPlan(parts()))
    }

    @Test
    fun rejectsEmptyOrDiscontinuousAudioPlan() {
        assertFalse(GlTransitionProductionAudioSequenceBuilder.isValidPlan(emptyList()))
        val broken = parts().mapIndexed { index, part ->
            if (index == 1) part.copy(outputStartMs = 501L) else part
        }
        assertFalse(GlTransitionProductionAudioSequenceBuilder.isValidPlan(broken))
    }

    @Test
    fun rejectsInvalidSourceRangeAndSpeed() {
        val invalidRange = parts().mapIndexed { index, part ->
            if (index == 0) part.copy(sourceStartMs = Long.MAX_VALUE - 2L) else part
        }
        assertFalse(GlTransitionProductionAudioSequenceBuilder.isValidPlan(invalidRange))

        val invalidSpeed = parts().mapIndexed { index, part ->
            if (index == 0) part.copy(speed = Float.NaN) else part
        }
        assertFalse(GlTransitionProductionAudioSequenceBuilder.isValidPlan(invalidSpeed))
    }
}
