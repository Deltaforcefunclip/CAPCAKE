package com.kanzz.editor

/**
 * Converts a validated timeline source segment into a standalone clip snapshot
 * for Media3 export. All visual/audio edit properties are inherited from the
 * original clip; only the source window and output timeline position change.
 */
object GlTransitionSourceClipFactory {

    fun toExportClip(
        part: GlTransitionProductionTimelinePart.Source
    ): VideoClip? {
        val original = part.clip
        if (part.sourceStartMs < original.sourceStartMs ||
            part.sourceDurationMs <= 0L ||
            part.sourceStartMs > Long.MAX_VALUE - part.sourceDurationMs ||
            part.sourceStartMs + part.sourceDurationMs > original.sourceEndMs ||
            !part.speed.isFinite() ||
            part.speed !in 0.25f..4f ||
            part.speed != original.speed ||
            part.outputStartMs < 0L ||
            part.outputEndMs <= part.outputStartMs
        ) return null

        val expectedTimelineDuration =
            (part.sourceDurationMs / part.speed).toLong().coerceAtLeast(1L)
        val outputDuration = part.outputEndMs - part.outputStartMs
        if (kotlin.math.abs(expectedTimelineDuration - outputDuration) > 1L) return null

        val keepsOriginalStart = part.sourceStartMs == original.sourceStartMs
        val keepsOriginalEnd =
            part.sourceStartMs + part.sourceDurationMs == original.sourceEndMs

        return original.copy(
            sourceStartMs = part.sourceStartMs,
            durationMs = part.sourceDurationMs,
            timelineStartMs = part.outputStartMs,
            // A transition consumes the adjacent clip edge. Do not replay a
            // zoom animation whose source frames were consumed by that transition.
            zoomInDurationMs = if (keepsOriginalStart) {
                original.zoomInDurationMs.coerceAtMost(expectedTimelineDuration)
            } else 0L,
            zoomOutDurationMs = if (keepsOriginalEnd) {
                original.zoomOutDurationMs.coerceAtMost(expectedTimelineDuration)
            } else 0L
        )
    }
}
