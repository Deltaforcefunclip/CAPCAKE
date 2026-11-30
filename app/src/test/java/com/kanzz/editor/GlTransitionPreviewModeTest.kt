package com.kanzz.editor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GlTransitionPreviewModeTest {

    @Test
    fun mapsImplementedShadersToTheirRendererModes() {
        assertEquals(GlTransitionPreviewMode.CROSSFADE, GlTransitionPreviewMode.fromName("Fade"))
        assertEquals(GlTransitionPreviewMode.DIRECTIONAL_WIPE, GlTransitionPreviewMode.fromName("DirectionalWipe"))
        assertEquals(GlTransitionPreviewMode.PIXELIZE, GlTransitionPreviewMode.fromName("Pixelize"))
        assertEquals(GlTransitionPreviewMode.CROSS_ZOOM, GlTransitionPreviewMode.fromName("CrossZoom"))
        assertEquals(GlTransitionPreviewMode.OUTLINE_TEAR, GlTransitionPreviewMode.fromName("OutlineTear"))
        assertEquals(GlTransitionPreviewMode.PAPER_LAYERS, GlTransitionPreviewMode.fromName("PaperLayers"))
        assertEquals(GlTransitionPreviewMode.WHIP_PAN, GlTransitionPreviewMode.fromName("WhipPan"))
        assertEquals(GlTransitionPreviewMode.COLOR_DISTANCE, GlTransitionPreviewMode.fromName("ColorDistance"))
        assertEquals(GlTransitionPreviewMode.DOORWAY, GlTransitionPreviewMode.fromName("Doorway"))
        assertEquals(GlTransitionPreviewMode.ZOOM_IN_OUT, GlTransitionPreviewMode.fromName("ZoomInOut"))
        assertEquals(GlTransitionPreviewMode.SIMPLE_ZOOM, GlTransitionPreviewMode.fromName("SimpleZoom"))
        assertEquals(GlTransitionPreviewMode.STRATIFY, GlTransitionPreviewMode.fromName("Stratify"))
    }

    @Test
    fun unknownOrNotYetPortedShadersUseSafeCrossfadeFallback() {
        assertEquals(GlTransitionPreviewMode.CROSSFADE, GlTransitionPreviewMode.fromName("Cube"))
        assertEquals(GlTransitionPreviewMode.CROSSFADE, GlTransitionPreviewMode.fromName("GlitchDisplace"))
        assertEquals(GlTransitionPreviewMode.CROSSFADE, GlTransitionPreviewMode.fromName(null))
        assertFalse(GlTransitionPreviewMode.isNativePreviewSupported("Cube"))
        assertFalse(GlTransitionPreviewMode.isNativePreviewSupported("GlitchDisplace"))
        listOf("OutlineTear", "PaperLayers", "WhipPan", "ColorDistance", "Doorway", "ZoomInOut", "SimpleZoom", "Stratify").forEach {
            assertTrue("$it should have native preview", GlTransitionPreviewMode.isNativePreviewSupported(it))
        }
    }

    @Test
    fun nativeSupportListMatchesCurrentRendererCapabilities() {
        assertTrue(GlTransitionPreviewMode.isNativePreviewSupported("Fade"))
        assertTrue(GlTransitionPreviewMode.isNativePreviewSupported("DirectionalWipe"))
        assertTrue(GlTransitionPreviewMode.isNativePreviewSupported("Pixelize"))
        assertTrue(GlTransitionPreviewMode.isNativePreviewSupported("CrossZoom"))
    }
    @Test
    fun requestedTransitionsExistInTheCatalogWithShaderAssets() {
        val requested = listOf(
            "OutlineTear", "PaperLayers", "WhipPan", "ColorDistance",
            "Doorway", "ZoomInOut", "SimpleZoom", "Stratify"
        )
        requested.forEach { name ->
            val definition = GlTransitionCatalog.find(name)
            assertTrue("$name must exist in the GL catalog", definition != null)
            assertTrue("$name must retain its upstream shader asset", definition!!.shaderAsset.endsWith("$name.glsl"))
            assertEquals("MIT", definition.license)
        }
    }

}
