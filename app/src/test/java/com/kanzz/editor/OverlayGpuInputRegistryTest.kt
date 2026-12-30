package com.kanzz.editor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OverlayGpuInputRegistryTest {
    @Test
    fun capacityIsBoundedAndReplacementReusesClipSlot() {
        val registry = OverlayGpuInputRegistry(maxInputs = 2)
        val first = registry.reserve("a", "source-a", 0, 0L)
        val second = registry.reserve("b", "source-b", 1, 1L)

        assertNotNull(first)
        assertNotNull(second)
        assertNull(registry.reserve("c", "source-c", 2, 2L))

        val replacement = registry.reserve("a", "source-a2", 0, 0L)
        assertNotNull(replacement)
        assertEquals(2, registry.size())
        assertFalse(registry.isCurrent(first!!))
        assertTrue(registry.isCurrent(replacement!!))
    }

    @Test
    fun staleTokenCannotUpdateOrRetireReplacement() {
        val registry = OverlayGpuInputRegistry()
        val oldToken = registry.reserve("clip", "old-source", 0, 0L)!!
        val newToken = registry.reserve("clip", "new-source", 0, 0L)!!

        assertFalse(registry.updateOrder(oldToken, 9, 9L))
        assertFalse(registry.setVisible(oldToken, false))
        assertFalse(registry.retire(oldToken))
        assertTrue(registry.isCurrent(newToken))
        assertEquals(1, registry.size())
    }

    @Test
    fun snapshotUsesTrackThenStableOrderAndFiltersHiddenLayers() {
        val registry = OverlayGpuInputRegistry()
        val later = registry.reserve("later", "s1", 2, 0L)!!
        val tieB = registry.reserve("tie-b", "s2", 1, 20L)!!
        val tieA = registry.reserve("tie-a", "s3", 1, 10L)!!
        val hidden = registry.reserve("hidden", "s4", 0, 0L)!!

        assertTrue(registry.setVisible(hidden, false))
        assertEquals(
            listOf("tie-a", "tie-b", "later"),
            registry.orderedSnapshot().map { it.token.clipId }
        )
        assertEquals(4, registry.orderedSnapshot(visibleOnly = false).size)
        assertTrue(registry.isCurrent(later))
        assertTrue(registry.isCurrent(tieB))
        assertTrue(registry.isCurrent(tieA))
    }

    @Test
    fun clearInvalidatesAllOutstandingTokens() {
        val registry = OverlayGpuInputRegistry()
        val token = registry.reserve("clip", "source", 0, 0L)!!

        assertEquals(listOf(token), registry.clear())
        assertFalse(registry.isCurrent(token))
        assertEquals(0, registry.size())
    }
}
