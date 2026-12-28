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

    /**
     * Frame-step at an exact clip boundary belongs to the adjacent clip in the
     * requested direction. In particular, reverse-step must open the previous
     * source instead of asking the current decoder for a PTS before its in-point.
     */
    fun resolveStepTarget(
        clips: List<VideoClip>,
        timelinePositionMs: Long,
        direction: Int
    ): Mapping? {
        val current = resolve(clips, timelinePositionMs) ?: return null
        if (direction >= 0 || timelinePositionMs != current.clip.timelineStartMs) return current
        val previous = clips.asSequence()
            .filter { !it.isImage && it.timelineEndMs <= current.clip.timelineStartMs }
            .maxByOrNull { it.timelineEndMs } ?: return current
        return Mapping(previous, previous.sourceEndMs)
    }

    /** Map a decoded step PTS to the timeline clip that owns it, including a
     * reverse crossing into an adjacent clip backed by a different URI. */
    fun timelinePositionForStep(
        clips: List<VideoClip>,
        referenceTimelineMs: Long,
        sourcePositionMs: Long,
        direction: Int
    ): Long? {
        val current = resolve(clips, referenceTimelineMs)?.clip ?: return null
        var owner = current
        if (sourcePositionMs < current.sourceStartMs || sourcePositionMs > current.sourceEndMs) {
            val adjacent = when {
                direction < 0 && sourcePositionMs < current.sourceStartMs ->
                    clips.asSequence()
                        .filter { !it.isImage && it.timelineEndMs <= current.timelineStartMs }
                        .maxByOrNull { it.timelineEndMs }
                direction > 0 && sourcePositionMs > current.sourceEndMs ->
                    clips.asSequence()
                        .filter { !it.isImage && it.timelineStartMs >= current.timelineEndMs }
                        .minByOrNull { it.timelineStartMs }
                else -> null
            }
            if (adjacent != null) owner = adjacent
            else {
                owner = clips.asSequence()
                    .filter { it.sourceUri == current.sourceUri }
                    .filter { if (direction < 0) it.timelineStartMs < current.timelineStartMs else it.timelineStartMs > current.timelineStartMs }
                    .filter { sourcePositionMs >= it.sourceStartMs && sourcePositionMs <= it.sourceEndMs }
                    .firstOrNull() ?: current
            }
        }
        val speed = owner.speed.takeIf { it.isFinite() && it > 0f }?.coerceIn(0.25f, 4f) ?: 1f
        val offset = (sourcePositionMs - owner.sourceStartMs)
            .coerceIn(0L, owner.durationMs.coerceAtLeast(0L))
        return owner.timelineStartMs + (offset.toDouble() / speed.toDouble()).toLong()
    }
}
