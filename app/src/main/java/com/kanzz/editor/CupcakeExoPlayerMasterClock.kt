package com.kanzz.editor

/**
 * Read-only ExoPlayer master clock expressed in the edited timeline domain.
 * The timeline mapper remains owned by MainActivity; this class never seeks
 * or changes playback parameters.
 */
internal class CupcakeExoPlayerMasterClock(
    private val isPlaying: () -> Boolean,
    private val isReady: () -> Boolean,
    private val timelinePositionMs: () -> Long
) {
    fun positionMs(): Long? {
        if (!runCatching { isPlaying() }.getOrDefault(false)) return null
        if (!runCatching { isReady() }.getOrDefault(false)) return null
        return runCatching { timelinePositionMs() }
            .getOrNull()
            ?.takeIf { it >= 0L }
    }
}
