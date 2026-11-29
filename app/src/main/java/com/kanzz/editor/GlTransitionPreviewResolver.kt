package com.kanzz.editor

/**
 * Resolves the GL transition that should be displayed at a timeline position.
 *
 * This is intentionally separate from MainActivity and all Android player
 * objects. It gives the preview renderer one validated frame request and
 * returns null for normal playback, gaps, legacy transitions, or stale links.
 */
object GlTransitionPreviewResolver {

    fun resolveAt(
        clips: List<VideoClip>,
        transitions: List<VideoTransition>,
        timelinePositionMs: Long
    ): GlTransitionPreviewFrame? {
        if (timelinePositionMs < 0L || clips.size < 2 || transitions.isEmpty()) {
            return null
        }

        // Main-track order is authoritative. Never infer adjacency from IDs
        // alone because edits can leave stale transition records temporarily.
        for (index in 0 until clips.lastIndex) {
            val outgoing = clips[index]
            val incoming = clips[index + 1]
            if (outgoing.timelineEndMs != incoming.timelineStartMs) continue

            val transition = transitions.firstOrNull {
                it.leftClipId == outgoing.id &&
                    it.rightClipId == incoming.id &&
                    it.glTransitionName.isNotBlank()
            } ?: continue

            val frame = GlTransitionPreviewClock.frameAt(
                outgoing = outgoing,
                incoming = incoming,
                transition = transition,
                timelinePositionMs = timelinePositionMs
            ) ?: continue

            return frame
        }
        return null
    }

    fun resolveAt(
        manager: VideoClipManager,
        timelinePositionMs: Long
    ): GlTransitionPreviewFrame? = resolveAt(
        clips = manager.clips,
        transitions = manager.transitions,
        timelinePositionMs = timelinePositionMs
    )
}
