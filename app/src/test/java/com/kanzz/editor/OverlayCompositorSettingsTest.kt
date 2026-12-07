package com.kanzz.editor

import androidx.media3.common.util.Size
import org.junit.Assert.assertEquals
import org.junit.Test

class OverlayCompositorSettingsTest {
    @Test
    fun outputSize_usesConfiguredExportCanvasInsteadOfLastInputSize() {
        val settings = CapcakeVideoCompositorSettings(
            outputWidth = 1440,
            outputHeight = 1080,
            layers = emptyList()
        )

        // The main sequence can report a different post-effect size. The
        // compositor must still use the canvas shared by overlay Presentation
        // and overlay geometry calculations.
        assertEquals(
            Size(1440, 1080),
            settings.getOutputSize(listOf(Size(1080, 1920), Size(1920, 1080)))
        )
    }

    @Test
    fun outputSize_usesConfiguredPortraitCanvas() {
        val settings = CapcakeVideoCompositorSettings(
            outputWidth = 1080,
            outputHeight = 1920,
            layers = emptyList()
        )

        assertEquals(
            Size(1080, 1920),
            settings.getOutputSize(listOf(Size(1920, 1080)))
        )
    }
}
