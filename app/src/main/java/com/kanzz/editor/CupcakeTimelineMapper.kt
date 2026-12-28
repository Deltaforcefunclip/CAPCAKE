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
        val clip = current.clip
        val speed = clip.speed
            .takeIf { it.isFinite() && it > 0f }
            ?.coerceIn(0.25f, 4f) ?: 1f
        // One frame-step may cross a cut even when the playhead is a frame
        // inside the adjacent clip. Use a small source-frame tolerance so the
        // decoder opens the correct source before it can expose trimmed-away
        // frames from the previous/next file.
        val boundaryToleranceTimelineMs = (34.0 / speed.toDouble()).toLong().coerceAtLeast(1L)
        if (direction < 0 &&
            timelinePositionMs - clip.timelineStartMs <= boundaryToleranceTimelineMs
        ) {
            val previous = clips.asSequence()
                .filter { !it.isImage && it.timelineEndMs <= clip.timelineStartMs }
                .maxByOrNull { it.timelineEndMs }
            if (previous != null) return Mapping(previous, previous.sourceEndMs)
        }
        if (direction > 0 &&
            clip.timelineEndMs - timelinePositionMs <= boundaryToleranceTimelineMs
        ) {
            val next = clips.asSequence()
                .filter { !it.isImage && it.timelineStartMs >= clip.timelineEndMs }
                .minByOrNull { it.timelineStartMs }
            if (next != null) return Mapping(next, next.sourceStartMs)
        }
        return current
    }

    /** Map a decoded step PTS to the timeline clip that owns it, including a
     * reverse crossing into an adjacent clip backed by a different URI. */
    fun timelinePositionForStep(
        clips: List<VideoClip>,
        referenceTimelineMs: Long,
        sourcePositionMs: Long,
        direction: Int
    ): Long? {
        // Resolve the same segment used to open the native decoder. Do not
        // infer ownership from the currently visible clip: at a cross-source
        // cut the returned PTS belongs to the adjacent source, not this one.
        val owner = resolveStepTarget(clips, referenceTimelineMs, direction)?.clip
            ?: return null
        val speed = owner.speed.takeIf { it.isFinite() && it > 0f }?.coerceIn(0.25f, 4f) ?: 1f
        val offset = (sourcePositionMs - owner.sourceStartMs)
            .coerceIn(0L, owner.durationMs.coerceAtLeast(0L))
        return owner.timelineStartMs + (offset.toDouble() / speed.toDouble()).toLong()
    }
}
