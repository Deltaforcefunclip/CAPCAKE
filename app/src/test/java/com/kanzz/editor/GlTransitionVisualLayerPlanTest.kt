package com.kanzz.editor

import org.junit.Assert.assertEquals
import org.junit.Test

class GlTransitionVisualLayerPlanTest {
    @Test
    fun textAboveOverlay_keepsTextAsFirstCompositorInput() {
        val plan = GlTransitionVisualLayerPlan.create(
            hasText = true,
            overlayCount = 2,
            textAboveOverlay = true
        )
        assertEquals(
            listOf(
                GlTransitionVisualLayerPlan.Layer.TEXT,
                GlTransitionVisualLayerPlan.Layer.OVERLAY,
                GlTransitionVisualLayerPlan.Layer.OVERLAY
            ),
            plan.videoInputs
        )
        assertEquals(3, plan.backgroundInputIndex)
    }

    @Test
    fun textBelowOverlay_keepsOverlayInputsAheadOfText() {
        val plan = GlTransitionVisualLayerPlan.create(
            hasText = true,
            overlayCount = 2,
            textAboveOverlay = false
        )
        assertEquals(
            listOf(
                GlTransitionVisualLayerPlan.Layer.OVERLAY,
                GlTransitionVisualLayerPlan.Layer.OVERLAY,
                GlTransitionVisualLayerPlan.Layer.TEXT
            ),
            plan.compositorLayers
        )
        assertEquals(3, plan.backgroundInputIndex)
    }

    @Test
    fun noVisualLayers_keepsMainVideoAsOnlyInput() {
        val plan = GlTransitionVisualLayerPlan.create(false, 0, false)
        assertEquals(emptyList<GlTransitionVisualLayerPlan.Layer>(), plan.videoInputs)
        assertEquals(0, plan.backgroundInputIndex)
    }

    @Test(expected = IllegalArgumentException::class)
    fun negativeOverlayCount_isRejected() {
        GlTransitionVisualLayerPlan.create(false, -1, false)
    }
}
