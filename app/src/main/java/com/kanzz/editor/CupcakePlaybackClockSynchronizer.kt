package com.kanzz.editor

/**
 * Compares the native video presentation position with ExoPlayer's timeline
 * position. ExoPlayer remains the master clock; this class never changes audio.
 */
internal class CupcakePlaybackClockSynchronizer(
    private val softDriftMs: Long = 50L,
    private val hardDriftMs: Long = 120L,
    private val immediateFallbackMs: Long = 250L,
    private val hardSamplesBeforeFallback: Int = 2
) {
    enum class Action { CONTINUE, REANCHOR, FALLBACK }

    data class Sample(
        val audioPositionMs: Long?,
        val nativePositionMs: Long,
        val driftMs: Long?,
        val action: Action,
        val consecutiveHardDrifts: Int,
        val reason: String
    )

    private var consecutiveHardDrifts = 0

    fun reset() {
        consecutiveHardDrifts = 0
    }

    fun evaluate(audioPositionMs: Long?, nativePositionMs: Long): Sample {
        if (audioPositionMs == null || audioPositionMs < 0L) {
            consecutiveHardDrifts = 0
            return Sample(
                audioPositionMs, nativePositionMs, null, Action.FALLBACK,
                0, "AUDIO_CLOCK_UNAVAILABLE"
            )
        }

        val drift = audioPositionMs - nativePositionMs
        val magnitude = kotlin.math.abs(drift)
        if (magnitude <= softDriftMs) {
            consecutiveHardDrifts = 0
            return Sample(
                audioPositionMs, nativePositionMs, drift, Action.CONTINUE,
                0, "IN_SYNC"
            )
        }

        if (magnitude >= hardDriftMs) {
            consecutiveHardDrifts++
            if (magnitude >= immediateFallbackMs ||
                consecutiveHardDrifts >= hardSamplesBeforeFallback
            ) {
                return Sample(
                    audioPositionMs, nativePositionMs, drift, Action.FALLBACK,
                    consecutiveHardDrifts, "AUDIO_VIDEO_DRIFT_LIMIT"
                )
            }
        } else {
            consecutiveHardDrifts = 0
        }

        return Sample(
            audioPositionMs, nativePositionMs, drift, Action.REANCHOR,
            consecutiveHardDrifts,
            if (drift > 0L) "VIDEO_BEHIND_AUDIO" else "VIDEO_AHEAD_AUDIO"
        )
    }
}
