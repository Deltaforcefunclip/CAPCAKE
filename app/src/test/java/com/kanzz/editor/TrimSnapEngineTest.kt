package com.kanzz.editor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TrimSnapEngineTest {
    @Test fun snapsToPlayhead() {
        val result = TrimSnapEngine.snap(1_004L, 1_000L, emptyList(), 1f, 10f)
        assertEquals(1_000L, result.timeMs)
        assertEquals(1_000L, result.targetTimeMs)
    }

    @Test fun snapsToMainVideoStartOrEndBoundary() {
        val result = TrimSnapEngine.snap(2_006L, 9_000L, listOf(2_000L, 4_000L), 1f, 10f)
        assertEquals(2_000L, result.timeMs)
        assertEquals(2_000L, result.targetTimeMs)
    }

    @Test fun choosesNearestTarget() {
        val result = TrimSnapEngine.snap(3_990L, 1_000L, listOf(3_950L, 4_000L), 1f, 15f)
        assertEquals(4_000L, result.timeMs)
    }

    @Test fun doesNotSnapOutsidePixelTolerance() {
        val result = TrimSnapEngine.snap(1_020L, 1_000L, emptyList(), 1f, 10f)
        assertEquals(1_020L, result.timeMs)
        assertNull(result.targetTimeMs)
    }

    @Test fun invalidZoomDoesNotSnap() {
        val result = TrimSnapEngine.snap(1_004L, 1_000L, emptyList(), 0f, 10f)
        assertEquals(1_004L, result.timeMs)
        assertNull(result.targetTimeMs)
    }
}
