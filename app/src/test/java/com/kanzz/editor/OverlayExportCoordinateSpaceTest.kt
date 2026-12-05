package com.kanzz.editor

import org.junit.Assert.assertEquals
import org.junit.Test

class OverlayExportCoordinateSpaceTest {
    @Test
    fun landscapeCanvas_usesLongEdgeAsSquarePreviewReference() {
        assertEquals(
            OverlayExportCoordinateSpace.ReferenceFrame(1440, 1440),
            OverlayExportCoordinateSpace.referenceFrameSize(1440, 1080)
        )
    }

    @Test
    fun squareCanvas_usesItsOwnDimensionsAsReference() {
        assertEquals(
            OverlayExportCoordinateSpace.ReferenceFrame(1080, 1080),
            OverlayExportCoordinateSpace.referenceFrameSize(1080, 1080)
        )
    }

    @Test
    fun portraitCanvas_usesLongEdgeAsSquarePreviewReference() {
        assertEquals(
            OverlayExportCoordinateSpace.ReferenceFrame(1440, 1440),
            OverlayExportCoordinateSpace.referenceFrameSize(1080, 1440)
        )
    }

    @Test
    fun invalidCanvasDimensions_areClampedToValidMinimum() {
        assertEquals(
            OverlayExportCoordinateSpace.ReferenceFrame(2, 2),
            OverlayExportCoordinateSpace.referenceFrameSize(0, -1)
        )
    }
}
