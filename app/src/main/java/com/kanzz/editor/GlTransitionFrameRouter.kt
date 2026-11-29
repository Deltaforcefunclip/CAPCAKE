package com.kanzz.editor

/**
 * Frame routing contract for a complete two-clip GL transition timeline.
 *
 * The renderer must emit the outgoing clip normally before the transition,
 * packed outgoing+incoming frames during the transition, and the incoming
 * clip normally afterwards. This pure model prevents the transition-only
 * compositor from accidentally producing transparent/black frames in gaps.
 */
enum class GlTransitionFrameMode {
    OUTGOING_ONLY,
    PACKED_TRANSITION,
    INCOMING_ONLY,
    OUTSIDE_PROJECT
}

data class GlTransitionFrameRoute(
    val mode: GlTransitionFrameMode,
    /** Timeline-relative timestamp for the outgoing source, or null when unused. */
    val outgoingTimelineTimeMs: Long?,
    /** Timeline-relative timestamp for the incoming source, or null when unused. */
    val incomingTimelineTimeMs: Long?
)

object GlTransitionFrameRouter {
    fun route(
        timelineTimeMs: Long,
        outgoingStartMs: Long,
        outgoingEndMs: Long,
        incomingStartMs: Long,
        incomingEndMs: Long,
        transitionStartMs: Long,
        transitionEndMs: Long
    ): GlTransitionFrameRoute? {
        if (outgoingStartMs < 0L || incomingStartMs < 0L ||
            outgoingEndMs <= outgoingStartMs || incomingEndMs <= incomingStartMs ||
            incomingStartMs != outgoingEndMs ||
            transitionStartMs < outgoingStartMs ||
            transitionEndMs > outgoingEndMs ||
            transitionEndMs <= transitionStartMs
        ) return null

        if (timelineTimeMs < outgoingStartMs || timelineTimeMs >= incomingEndMs) {
            return GlTransitionFrameRoute(
                GlTransitionFrameMode.OUTSIDE_PROJECT, null, null
            )
        }
        return when {
            timelineTimeMs < transitionStartMs -> GlTransitionFrameRoute(
                GlTransitionFrameMode.OUTGOING_ONLY, timelineTimeMs, null
            )
            timelineTimeMs < transitionEndMs -> GlTransitionFrameRoute(
                GlTransitionFrameMode.PACKED_TRANSITION, timelineTimeMs, timelineTimeMs
            )
            else -> GlTransitionFrameRoute(
                GlTransitionFrameMode.INCOMING_ONLY, null, timelineTimeMs
            )
        }
    }
}
