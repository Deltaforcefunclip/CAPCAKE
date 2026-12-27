package com.kanzz.editor

import kotlin.math.roundToLong

/**
 * Pure timeline-to-source mapping. Kept independent from Android/MediaCodec so
 * trim, split, speed, and clip-boundary behavior can be unit-tested on the JVM.
 */
internal object CupcakeTimelineMapper {
    data class Mapping(
        val clip: VideoClip,
        val sourcePositionMs: Long
    )

    fun resolve(clips: List<VideoClip>, timelinePositionMs: Long): Mapping? {
        if (timelinePositionMs < 0L) return null

        val clip = clips.firstOrNull {
            timelinePositionMs >= it.timelineStartMs &&
                timelinePositionMs < it.timelineEndMs
        } ?: return null

        val speed = clip.speed
            .takeIf { it.isFinite() && it > 0f }
            ?.coerceIn(0.25f, 4f) ?: 1f
        val timelineOffsetMs =
            (timelinePositionMs - clip.timelineStartMs).coerceAtLeast(0L)
        val sourceOffsetMs = (timelineOffsetMs.toDouble() * speed.toDouble())
            .roundToLong()
            .coerceIn(0L, clip.durationMs.coerceAtLeast(0L))
        val sourceStartMs = clip.sourceStartMs.coerceAtLeast(0L)
        val sourceEndMs = clip.sourceEndMs.coerceAtLeast(sourceStartMs)
        val sourcePositionMs = (sourceStartMs + sourceOffsetMs)
            .coerceIn(sourceStartMs, sourceEndMs)

        return Mapping(clip, sourcePositionMs)
    }
}
