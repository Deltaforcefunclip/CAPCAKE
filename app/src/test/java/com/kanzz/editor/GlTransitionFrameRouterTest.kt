package com.kanzz.editor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class GlTransitionFrameRouterTest {
    private fun route(time: Long) = GlTransitionFrameRouter.route(
        timelineTimeMs = time,
        outgoingStartMs = 0L,
        outgoingEndMs = 1_000L,
        incomingStartMs = 1_000L,
        incomingEndMs = 2_000L,
        transitionStartMs = 700L,
        transitionEndMs = 1_000L
    )!!

    @Test fun routesNormalOutgoingBeforeTransition() {
        val result = route(699L)
        assertEquals(GlTransitionFrameMode.OUTGOING_ONLY, result.mode)
        assertEquals(699L, result.outgoingTimelineTimeMs)
        assertEquals(null, result.incomingTimelineTimeMs)
    }

    @Test fun routesBothSourcesOnlyInsideTransition() {
        val result = route(700L)
        assertEquals(GlTransitionFrameMode.PACKED_TRANSITION, result.mode)
        assertEquals(700L, result.outgoingTimelineTimeMs)
        assertEquals(700L, result.incomingTimelineTimeMs)
    }

    @Test fun routesNormalIncomingAfterTransition() {
        val result = route(1_000L)
        assertEquals(GlTransitionFrameMode.INCOMING_ONLY, result.mode)
        assertEquals(null, result.outgoingTimelineTimeMs)
        assertEquals(1_000L, result.incomingTimelineTimeMs)
    }

    @Test fun rejectsNonAdjacentOrInvalidTransitionWindows() {
        assertNull(GlTransitionFrameRouter.route(
            500L, 0L, 1_000L, 1_001L, 2_000L, 700L, 1_000L
        ))
        assertNull(GlTransitionFrameRouter.route(
            500L, 0L, 1_000L, 1_000L, 2_000L, 1_100L, 1_200L
        ))
    }
}
