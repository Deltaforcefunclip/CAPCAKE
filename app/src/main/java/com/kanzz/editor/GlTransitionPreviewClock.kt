package com.kanzz.editor

/**
 * Immutable timing snapshot consumed by the two-source GL preview renderer.
 *
 * A transition is rendered over the final [durationMs] of the outgoing clip.
 * The incoming clip is pre-rolled from its source head during that interval.
 * This class is deliberately free of Android/Media3 dependencies so timeline
 * math can be validated independently from rendering and export.
 */
data class GlTransitionPreviewFrame(
    val transitionName: String,
    val progress: Float,
    val presentationTimeMs: Long,
    val outgoingClipId: String,
    val incomingClipId: String,
    val outgoingSourceTimeMs: Long,
    val incomingSourceTimeMs: Long
)

object GlTransitionPreviewClock {

    /**
     * Returns a frame only while [timelinePositionMs] is inside the transition.
     * The caller owns player lifecycle, surfaces, and GL rendering.
     */
    fun frameAt(
        outgoing: VideoClip,
        incoming: VideoClip,
        transition: VideoTransition,
        timelinePositionMs: Long
    ): GlTransitionPreviewFrame? {
        if (transition.glTransitionName.isBlank()) return null
        if (transition.leftClipId != outgoing.id ||
            transition.rightClipId != incoming.id
        ) return null
        if (incoming.timelineStartMs != outgoing.timelineEndMs) return null
        if (outgoing.durationMs <= 0L || incoming.durationMs <= 0L) return null
        if (outgoing.speed.isNaN() || outgoing.speed.isInfinite() ||
            incoming.speed.isNaN() || incoming.speed.isInfinite()
        ) return null

        val durationMs = transition.durationMs
            .coerceAtLeast(1L)
            .coerceAtMost(outgoing.timelineDurationMs)
            .coerceAtMost(incoming.timelineDurationMs)
        val transitionEndMs = outgoing.timelineEndMs
        val transitionStartMs = transitionEndMs - durationMs
        if (timelinePositionMs < transitionStartMs ||
            timelinePositionMs >= transitionEndMs
        ) return null

        val elapsedMs = timelinePositionMs - transitionStartMs
        val outgoingSpeed = outgoing.speed.coerceIn(0.25f, 4f)
        val incomingSpeed = incoming.speed.coerceIn(0.25f, 4f)

        val outgoingConsumedMs = (durationMs * outgoingSpeed).toLong()
            .coerceIn(1L, outgoing.durationMs)
        val incomingConsumedMs = (elapsedMs * incomingSpeed).toLong()
            .coerceIn(0L, incoming.durationMs)

        val outgoingSourceStartMs = outgoing.sourceStartMs +
            outgoing.durationMs - outgoingConsumedMs
        val outgoingSourceTimeMs = (outgoingSourceStartMs +
            (elapsedMs * outgoingSpeed).toLong())
            .coerceIn(outgoing.sourceStartMs, outgoing.sourceEndMs)

        val incomingSourceTimeMs = (incoming.sourceStartMs + incomingConsumedMs)
            .coerceIn(incoming.sourceStartMs, incoming.sourceEndMs)

        return GlTransitionPreviewFrame(
            transitionName = transition.glTransitionName,
            progress = (elapsedMs.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f),
            presentationTimeMs = timelinePositionMs,
            outgoingClipId = outgoing.id,
            incomingClipId = incoming.id,
            outgoingSourceTimeMs = outgoingSourceTimeMs,
            incomingSourceTimeMs = incomingSourceTimeMs
        )
    }
}
