package com.kanzz.editor

/**
 * One source-backed audio interval for the final main-track audio sequence.
 * Transition audio deliberately follows the outgoing clip until the transition
 * ends; incoming audio begins at that exact boundary (no implicit crossfade).
 */
data class GlTransitionProductionAudioPart(
    val clip: VideoClip,
    val sourceStartMs: Long,
    val sourceDurationMs: Long,
    val speed: Float,
    val volume: Float,
    val outputStartMs: Long,
    val outputEndMs: Long
) {
    val durationMs: Long get() = outputEndMs - outputStartMs
}

/**
 * Builds a continuous audio plan independently of the video intermediate assets.
 * Source audio is retained through the visual transition using the outgoing
 * source, then switches to the incoming source at transition end.
 */
object GlTransitionProductionAudioPlanner {

    fun plan(timeline: GlTransitionProductionTimeline): List<GlTransitionProductionAudioPart>? {
        if (!timeline.isContiguous) return null
        val result = mutableListOf<GlTransitionProductionAudioPart>()

        timeline.parts.forEach { part ->
            val clip: VideoClip
            val sourceStart: Long
            val sourceDuration: Long
            val speed: Float
            when (part) {
                is GlTransitionProductionTimelinePart.Source -> {
                    clip = part.clip
                    sourceStart = part.sourceStartMs
                    sourceDuration = part.sourceDurationMs
                    speed = part.speed
                }
                is GlTransitionProductionTimelinePart.RenderedTransition -> {
                    val plan = part.edit.exportPlan
                    clip = part.edit.outgoingClip
                    sourceStart = plan.outgoingSourceStartMs
                    sourceDuration = plan.outgoingSourceDurationMs
                    speed = plan.outgoingSpeed
                    if (part.durationMs != plan.durationMs) return null
                }
            }

            if (sourceStart < clip.sourceStartMs ||
                sourceDuration <= 0L ||
                sourceStart > Long.MAX_VALUE - sourceDuration ||
                sourceStart + sourceDuration > clip.sourceEndMs ||
                !speed.isFinite() || speed !in 0.25f..4f ||
                speed != clip.speed ||
                !clip.volume.isFinite()
            ) return null

            val expectedDuration = (sourceDuration / speed).toLong().coerceAtLeast(1L)
            if (kotlin.math.abs(expectedDuration - part.durationMs) > 1L) return null

            result += GlTransitionProductionAudioPart(
                clip = clip.copy(),
                sourceStartMs = sourceStart,
                sourceDurationMs = sourceDuration,
                speed = speed,
                volume = clip.volume.coerceIn(0f, 2f),
                outputStartMs = part.outputStartMs,
                outputEndMs = part.outputEndMs
            )
        }

        if (result.isEmpty() ||
            result.first().outputStartMs != 0L ||
            result.last().outputEndMs != timeline.durationMs ||
            result.zipWithNext().any { (left, right) ->
                left.outputEndMs != right.outputStartMs
            } ||
            result.any { it.durationMs <= 0L }
        ) return null

        return result
    }
}
