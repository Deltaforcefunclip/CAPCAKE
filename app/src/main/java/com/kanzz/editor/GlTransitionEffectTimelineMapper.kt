package com.kanzz.editor

/**
 * Effect interval projected from the original project timeline onto one
 * segment of a GL-spliced export sequence (source-backed or rendered).
 *
 * localStartMs/localEndMs are relative to this segment's first frame;
 * outputStartMs/outputEndMs are absolute positions in the final sequence.
 */
data class GlTransitionMappedEffect(
    val sourceClipIds: List<String>,
    val sourceEffect: EffectClip,
    val localStartMs: Long,
    val localEndMs: Long,
    val outputStartMs: Long,
    val outputEndMs: Long
)

object GlTransitionEffectTimelineMapper {
    fun map(
        part: GlTransitionProductionTimelinePart.Source,
        effects: List<EffectClip>
    ): List<GlTransitionMappedEffect>? {
        val clip = part.clip
        val speed = part.speed
        if (!speed.isFinite() || speed !in 0.25f..4f ||
            part.sourceStartMs < clip.sourceStartMs ||
            part.sourceDurationMs <= 0L ||
            part.sourceStartMs > Long.MAX_VALUE - part.sourceDurationMs ||
            part.sourceStartMs + part.sourceDurationMs > clip.sourceEndMs ||
            part.outputEndMs <= part.outputStartMs
        ) return null

        // Convert the retained source window to the original project's clock.
        // Clip timeline duration is source duration / speed, matching VideoClip.
        val originalStart = part.projectTimelineStartMs
        val timelineDuration = (part.sourceDurationMs / speed).toLong()
        if (originalStart < 0L || timelineDuration <= 0L ||
            originalStart > Long.MAX_VALUE - timelineDuration
        ) return null
        val originalEnd = originalStart + timelineDuration
        if (originalEnd <= originalStart) return null

        val mapped = mutableListOf<GlTransitionMappedEffect>()
        effects.forEach { effect ->
            if (effect.durationMs <= 0L || effect.startTimeMs < 0L ||
                effect.startTimeMs > Long.MAX_VALUE - effect.durationMs
            ) return@forEach
            val overlapStart = maxOf(effect.startTimeMs, originalStart)
            val overlapEnd = minOf(effect.endTimeMs, originalEnd)
            if (overlapEnd <= overlapStart) return@forEach

            // EffectClip timestamps already use the project timeline clock.
            // The source-to-timeline conversion above accounts for clip speed;
            // dividing this intersection by speed again would stretch effects.
            val localStart = (overlapStart - originalStart).coerceIn(0L, part.durationMs)
            val localEnd = (overlapEnd - originalStart).coerceIn(0L, part.durationMs)
            if (localEnd <= localStart) return@forEach
            mapped += GlTransitionMappedEffect(
                sourceClipIds = listOf(clip.id),
                sourceEffect = effect.copy(),
                localStartMs = localStart,
                localEndMs = localEnd,
                outputStartMs = part.outputStartMs + localStart,
                outputEndMs = part.outputStartMs + localEnd
            )
        }
        return mapped
    }

    /**
     * Maps an effect over the rendered transition interval. The interval is
     * expressed in the original project clock, while outputStartMs is relative
     * to the assembled GL sequence (which has already consumed the overlap).
     */
    fun mapTransition(
        part: GlTransitionProductionTimelinePart.RenderedTransition,
        effects: List<EffectClip>
    ): List<GlTransitionMappedEffect>? {
        val edit = part.edit
        val transition = edit.renderSegments.transition
        val projectStart = edit.exportPlan.timelineStartMs
        val projectEnd = edit.exportPlan.timelineEndMs
        if (part.outputEndMs <= part.outputStartMs ||
            transition.durationMs <= 0L ||
            projectEnd <= projectStart ||
            projectEnd - projectStart != transition.durationMs ||
            part.durationMs != transition.durationMs
        ) return null

        val mapped = mutableListOf<GlTransitionMappedEffect>()
        effects.forEach { effect ->
            if (effect.durationMs <= 0L || effect.startTimeMs < 0L ||
                effect.startTimeMs > Long.MAX_VALUE - effect.durationMs
            ) return@forEach
            val overlapStart = maxOf(effect.startTimeMs, projectStart)
            val overlapEnd = minOf(effect.endTimeMs, projectEnd)
            if (overlapEnd <= overlapStart) return@forEach
            val localStart = overlapStart - projectStart
            val localEnd = overlapEnd - projectStart
            mapped += GlTransitionMappedEffect(
                sourceClipIds = listOf(edit.outgoingClip.id, edit.incomingClip.id),
                sourceEffect = effect.copy(),
                localStartMs = localStart,
                localEndMs = localEnd,
                outputStartMs = part.outputStartMs + localStart,
                outputEndMs = part.outputStartMs + localEnd
            )
        }
        return mapped
    }

}
