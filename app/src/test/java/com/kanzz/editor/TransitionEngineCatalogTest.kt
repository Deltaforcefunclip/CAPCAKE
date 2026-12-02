package com.kanzz.editor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TransitionEngineCatalogTest {

    @Test
    fun builtInZoomInFadeIsRegisteredAsTheOriginalPreset() {
        val preset = TransitionEngineCatalog.find(
            TransitionEngineCatalog.BUILT_IN_ZOOM_IN_FADE
        )

        assertNotNull(preset)
        assertEquals("Zoom In + Fade", preset?.title)
        assertEquals(TransitionBackend.BUILT_IN_CLIP_EFFECT, preset?.backend)
        assertEquals(VideoTransition.Type.PULL_IN, preset?.builtInType)
    }

    @Test
    fun everyGlPresetHasBothPreviewAndExportSupport() {
        val registeredNames = TransitionEngineCatalog.presets
            .filter { it.backend == TransitionBackend.GL_TWO_SOURCE }
            .mapNotNull { it.glTransitionName }
            .toSet()

        assertEquals(TransitionEngineCatalog.supportedGlPresetNames, registeredNames)
        assertEquals(registeredNames, GlTransitionExportPlanner.SUPPORTED_GL_TRANSITIONS)
        registeredNames.forEach { name ->
            assertTrue(GlTransitionPreviewMode.isNativePreviewSupported(name))
            assertNotNull(GlTransitionCatalog.find(name))
        }
    }

    @Test
    fun unsupportedCatalogEntriesAreNotSelectableYet() {
        assertNull(TransitionEngineCatalog.find("gl.Cube"))
        assertNull(TransitionEngineCatalog.find("gl.GlitchDisplace"))
        assertTrue(TransitionEngineCatalog.presets.size == 13)
    }
}
