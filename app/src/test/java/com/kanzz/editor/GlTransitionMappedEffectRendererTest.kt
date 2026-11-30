package com.kanzz.editor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class GlTransitionMappedEffectRendererTest {

    private fun mapped(
        name: String = "Black & White",
        ids: List<String> = listOf("out"),
        startMs: Long = 125L,
        endMs: Long = 900L,
        intensity: Float = 0.8f,
        opacity: Float = 0.5f
    ) = GlTransitionMappedEffect(
        sourceClipIds = ids,
        sourceEffect = EffectClip(
            effectName = name,
            startTimeMs = 0L,
            durationMs = 1_000L,
            intensity = intensity,
            opacity = opacity,
            glowSpread = 0.4f,
            warmth = 0.6f,
            softFocus = 0.7f
        ),
        localStartMs = startMs,
        localEndMs = endMs,
        outputStartMs = 2_000L + startMs,
        outputEndMs = 2_000L + endMs
    )

    @Test
    fun mapsBlackAndWhiteToGpuSpecWithLocalMicrosecondTimes() {
        val result = GlTransitionMappedEffectRenderer.specs(
            listOf(mapped()),
            listOf("out")
        )
        assertEquals(1, result.size)
        val spec = result.single()
        assertEquals(1f, spec.effectMode)
        assertEquals(0.4f, spec.intensity, 0.0001f)
        assertEquals(0.4f, spec.glowSpread, 0.0001f)
        assertEquals(0.6f, spec.warmth, 0.0001f)
        assertEquals(0.7f, spec.softFocus, 0.0001f)
        assertEquals(125_000L, spec.startTimeUs)
        assertEquals(900_000L, spec.endTimeUs)
        assertEquals(listOf("out"), spec.sourceClipIds)
    }

    @Test
    fun mapsSoftLightAndClampsVisualParameters() {
        val effect = mapped(
            name = "Cahaya Lembut",
            intensity = 2f,
            opacity = 1f
        ).copy(
            sourceEffect = mapped(name = "Cahaya Lembut").sourceEffect.copy(
                intensity = 2f,
                opacity = 1f,
                glowSpread = -1f,
                warmth = 2f,
                softFocus = 3f
            )
        )
        val spec = GlTransitionMappedEffectRenderer.specs(
            listOf(effect),
            listOf("out")
        ).single()
        assertEquals(2f, spec.effectMode)
        assertEquals(1f, spec.intensity)
        assertEquals(0f, spec.glowSpread)
        assertEquals(1f, spec.warmth)
        assertEquals(1f, spec.softFocus)
    }

    @Test
    fun filtersEffectsByExactSegmentIdentity() {
        val source = mapped(ids = listOf("out"))
        val transition = mapped(ids = listOf("out", "in"))
        assertEquals(
            1,
            GlTransitionMappedEffectRenderer.specs(
                listOf(source, transition),
                listOf("out")
            ).size
        )
        assertEquals(
            1,
            GlTransitionMappedEffectRenderer.specs(
                listOf(source, transition),
                listOf("out", "in")
            ).size
        )
    }

    @Test
    fun ignoresUnsupportedAndZeroIntensityEffects() {
        val result = GlTransitionMappedEffectRenderer.specs(
            listOf(
                mapped(name = "Unknown"),
                mapped(intensity = 0f)
            ),
            listOf("out")
        )
        assertTrue(result.isEmpty())
    }

    @Test
    fun acceptsEffectEndingExactlyAtSegmentBoundary() {
        val effect = mapped(startMs = 700L, endMs = 1_000L)
        val result = GlTransitionMappedEffectRenderer.specs(
            listOf(effect),
            listOf("out"),
            segmentDurationMs = 1_000L
        )
        assertEquals(1, result.size)
        assertEquals(700_000L, result.single().startTimeUs)
        assertEquals(1_000_000L, result.single().endTimeUs)
    }

    @Test
    fun rejectsEffectThatExtendsPastSegmentBoundary() {
        val effect = mapped(startMs = 700L, endMs = 1_001L)
        val result = GlTransitionMappedEffectRenderer.specs(
            listOf(effect),
            listOf("out"),
            segmentDurationMs = 1_000L
        )
        assertTrue(result.isEmpty())
    }

    @Test
    fun rejectsMappedEffectWithInconsistentOutputInterval() {
        val effect = mapped().copy(outputEndMs = 2_001L)
        val result = GlTransitionMappedEffectRenderer.specs(
            listOf(effect),
            listOf("out")
        )
        assertTrue(result.isEmpty())
    }

    @Test
    fun rejectsEffectTimestampThatWouldOverflowMicroseconds() {
        val effect = mapped(
            startMs = Long.MAX_VALUE / 1_000L,
            endMs = Long.MAX_VALUE / 1_000L + 1L
        )
        val result = GlTransitionMappedEffectRenderer.specs(
            listOf(effect),
            listOf("out")
        )
        assertTrue(result.isEmpty())
    }

}
