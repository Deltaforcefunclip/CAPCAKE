package com.kanzz.editor

/**
 * Resolves a floating clip's requested timeline position against clips in its
 * destination lane. Prefer the side indicated by the edge the user dropped on,
 * then use the opposite side, and finally the nearest available gap.
 */
internal object TimelineDropPlacement {
    fun resolve(
        requestedStartMs: Long,
        durationMs: Long,
        occupiedIntervals: List<Pair<Long, Long>>
    ): Long {
        val duration = durationMs.coerceAtLeast(1L)
        val intervals = occupiedIntervals
            .filter { it.second > it.first }
            .sortedBy { it.first }

        fun fits(start: Long): Boolean {
            if (start < 0L) return false
            val end = start + duration
            return intervals.none { (otherStart, otherEnd) ->
                start < otherEnd && end > otherStart
            }
        }

        if (fits(requestedStartMs)) return requestedStartMs

        val requestedEnd = requestedStartMs + duration
        val overlapped = intervals.filter { (otherStart, otherEnd) ->
            requestedStartMs < otherEnd && requestedEnd > otherStart
        }.minByOrNull { (otherStart, otherEnd) ->
            kotlin.math.abs((requestedStartMs + duration / 2L) - (otherStart + (otherEnd - otherStart) / 2L))
        }

        if (overlapped != null) {
            val (otherStart, otherEnd) = overlapped
            val preferAfter = requestedStartMs >= otherStart
            val first = if (preferAfter) otherEnd else otherStart - duration
            val second = if (preferAfter) otherStart - duration else otherEnd
            if (fits(first)) return first
            if (fits(second)) return second
        }

        // If both immediate sides are occupied, select the nearest free gap.
        val candidates = mutableListOf(0L)
        intervals.forEach { (start, end) ->
            candidates += (start - duration).coerceAtLeast(0L)
            candidates += end
        }
        return candidates.filter(::fits).minByOrNull { kotlin.math.abs(it - requestedStartMs) }
            ?: requestedStartMs.coerceAtLeast(0L)
    }
}
