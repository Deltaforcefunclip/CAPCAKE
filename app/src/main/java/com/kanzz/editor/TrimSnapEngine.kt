package com.kanzz.editor

/** Snap target for the endpoint currently being trimmed (never moves the clip body). */
internal data class TrimSnapResult(val timeMs: Long, val targetTimeMs: Long?)

internal object TrimSnapEngine {
    fun snap(
        proposedTimeMs: Long,
        playheadMs: Long,
        mainVideoBoundariesMs: List<Long>,
        pixelsPerMs: Float,
        tolerancePx: Float
    ): TrimSnapResult {
        if (!pixelsPerMs.isFinite() || pixelsPerMs <= 0f || tolerancePx < 0f) {
            return TrimSnapResult(proposedTimeMs, null)
        }
        val targets = (mainVideoBoundariesMs + playheadMs)
            .asSequence()
            .filter { it >= 0L }
            .distinct()
        val nearest = targets.minByOrNull { kotlin.math.abs(it.toDouble() - proposedTimeMs.toDouble()) }
            ?: return TrimSnapResult(proposedTimeMs, null)
        val distancePx = kotlin.math.abs(nearest.toDouble() - proposedTimeMs.toDouble()) * pixelsPerMs.toDouble()
        return if (distancePx <= tolerancePx.toDouble()) TrimSnapResult(nearest, nearest)
        else TrimSnapResult(proposedTimeMs, null)
    }
}
