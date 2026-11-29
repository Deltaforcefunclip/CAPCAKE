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
    }

    @Test
    fun unknownOrNotYetPortedShadersUseSafeCrossfadeFallback() {
        assertEquals(GlTransitionPreviewMode.CROSSFADE, GlTransitionPreviewMode.fromName("Cube"))
        assertEquals(GlTransitionPreviewMode.CROSSFADE, GlTransitionPreviewMode.fromName("GlitchDisplace"))
        assertEquals(GlTransitionPreviewMode.CROSSFADE, GlTransitionPreviewMode.fromName(null))
        assertFalse(GlTransitionPreviewMode.isNativePreviewSupported("Cube"))
        assertFalse(GlTransitionPreviewMode.isNativePreviewSupported("GlitchDisplace"))
    }

    @Test
    fun nativeSupportListMatchesCurrentRendererCapabilities() {
        assertTrue(GlTransitionPreviewMode.isNativePreviewSupported("Fade"))
        assertTrue(GlTransitionPreviewMode.isNativePreviewSupported("DirectionalWipe"))
        assertTrue(GlTransitionPreviewMode.isNativePreviewSupported("Pixelize"))
        assertTrue(GlTransitionPreviewMode.isNativePreviewSupported("CrossZoom"))
    }
}
