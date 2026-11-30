package com.kanzz.editor

import org.junit.Assert.*
import org.junit.Test

class GlTransitionClipGeometryTest {

    private fun clip(
        scale: Float = 1f,
        rotation: Float = 0f,
        x: Float = 0f,
        y: Float = 0f
    ) = VideoClip(
        sourceUri = "file:///test.mp4",
        sourceStartMs = 0L,
        durationMs = 2_000L,
        transformScale = scale,
        rotationDegrees = rotation,
        transformX = x,
        transformY = y
    )

    @Test
    fun mapsClipRotationScaleAndTranslationIntoProductionMatrix() {
        val spec = GlTransitionClipGeometry.build(
            clip = clip(scale = 1.5f, rotation = 90f, x = 120f, y = -60f),
            frameWidth = 1_000,
            frameHeight = 500,
            outputAspect = 2f
        )!!

        assertEquals(1.5f, spec.scale, 0.0001f)
        assertEquals(90f, spec.rotationDegrees, 0.0001f)
        assertEquals(0.24f, spec.translateX, 0.0001f)
        assertEquals(0.24f, spec.translateY, 0.0001f)
        // The production matrix compensates for non-square frame aspect.
        assertEquals(0f, spec.matrixValues[0], 0.0001f)
        assertEquals(0.75f, spec.matrixValues[1], 0.0001f)
        assertEquals(-3f, spec.matrixValues[3], 0.0001f)
        assertFalse(spec.appliesCanvasCrop)
    }

    @Test
    fun includesProjectCanvasTransformAndComputesPortraitCrop() {
        val spec = GlTransitionClipGeometry.build(
            clip = clip(scale = 1.2f, rotation = 10f, x = 20f, y = 30f),
            frameWidth = 1_000,
            frameHeight = 500,
            outputAspect = 1f,
            previewScale = 1.5f,
            previewRotation = 5f,
            previewTranslateX = 30f,
            previewTranslateY = 20f
        )!!

        assertEquals(1.8f, spec.scale, 0.0001f)
        assertEquals(15f, spec.rotationDegrees, 0.0001f)
        assertEquals(-0.5f, spec.cropLeft, 0.0001f)
        assertEquals(0.5f, spec.cropRight, 0.0001f)
        assertEquals(-1f, spec.cropBottom, 0.0001f)
        assertEquals(1f, spec.cropTop, 0.0001f)
        assertTrue(spec.appliesCanvasCrop)
    }

    @Test
    fun rejectsInvalidGeometryInputs() {
        assertNull(
            GlTransitionClipGeometry.build(
                clip = clip(),
                frameWidth = 0,
                frameHeight = 500,
                outputAspect = 1f
            )
        )
        assertNull(
            GlTransitionClipGeometry.build(
                clip = clip(scale = Float.NaN),
                frameWidth = 1_000,
                frameHeight = 500,
                outputAspect = 1f
            )
        )
    }
}
