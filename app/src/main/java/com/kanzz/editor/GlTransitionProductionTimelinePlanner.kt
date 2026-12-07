package com.kanzz.editor

/**
 * A source-backed part of the final main-video sequence. GL transition parts
 * point to a pre-rendered intermediate asset; source parts retain clip timing
 * and playback speed from the immutable export snapshot.
 */
sealed class GlTransitionProductionTimelinePart {
    abstract val outputStartMs: Long
    abstract val outputEndMs: Long
    val durationMs: Long get() = outputEndMs - outputStartMs

    data class Source(
        val clip: VideoClip,
        val sourceStartMs: Long,
        val sourceDurationMs: Long,
        val speed: Float,
        override val outputStartMs: Long,
        override val outputEndMs: Long,
        val projectTimelineStartMs: Long = clip.timelineStartMs +
            ((sourceStartMs - clip.sourceStartMs) / speed).toLong()
    ) : GlTransitionProductionTimelinePart()

    data class RenderedTransition(
        val edit: GlTransitionProductionEdit,
        override val outputStartMs: Long,
        override val outputEndMs: Long
    ) : GlTransitionProductionTimelinePart()
}

data class GlTransitionProductionTimeline(
    val parts: List<GlTransitionProductionTimelinePart>,
    val durationMs: Long,
    val mappedEffects: List<GlTransitionMappedEffect> = emptyList()
) {
    val isContiguous: Boolean
        get() = parts.isNotEmpty() &&
            parts.first().outputStartMs == 0L &&
            parts.last().outputEndMs == durationMs &&
            parts.zipWithNext().all { (a, b) -> a.outputEndMs == b.outputStartMs } &&
            parts.all { it.durationMs > 0L }
}

/**
 * Expands any chain of adjacent GL transitions into a continuous sequence.
 *
 * A middle clip may contribute its incoming head to the preceding transition,
 * retain its untouched centre as a source segment, and contribute its outgoing
 * tail to the following transition. The two consumed source ranges must never
 * overlap. This avoids duplicating or dropping frames in chained transitions.
 */
object GlTransitionProductionTimelinePlanner {
    fun plan(
        clips: List<VideoClip>,
        edits: List<GlTransitionProductionEdit>,
        effects: List<EffectClip> = emptyList()
    ): GlTransitionProductionTimeline? {
        if (clips.isEmpty()) return null
        val clipById = clips.associateBy { it.id }
        if (clipById.size != clips.size) return null

        val editsByOutgoingId = edits.associateBy { it.outgoingClip.id }
        val editsByIncomingId = edits.associateBy { it.incomingClip.id }
        if (editsByOutgoingId.size != edits.size || editsByIncomingId.size != edits.size) {
            return null
        }

        // Every transition must reference exactly one adjacent pair in the
        // current project snapshot and use a shader supported by production.
        edits.forEach { edit ->
            val outgoingIndex = clips.indexOfFirst { it.id == edit.outgoingClip.id }
            if (outgoingIndex < 0 || outgoingIndex + 1 >= clips.size) return null
            val outgoing = clips[outgoingIndex]
            val incoming = clips[outgoingIndex + 1]
            if (incoming.id != edit.incomingClip.id ||
                outgoing != edit.outgoingClip || incoming != edit.incomingClip ||
                edit.transitionName !in GlTransitionExportPlanner.SUPPORTED_GL_TRANSITIONS ||
                edit.exportPlan.transitionName != edit.transitionName ||
                edit.exportPlan.durationMs <= 0L ||
                edit.exportPlan.timelineEndMs != outgoing.timelineEndMs ||
                edit.exportPlan.timelineStartMs != outgoing.timelineEndMs -
                    edit.exportPlan.durationMs ||
                edit.exportPlan.outgoingSourceStartMs +
                    edit.exportPlan.outgoingSourceDurationMs != outgoing.sourceEndMs ||
                edit.exportPlan.incomingSourceStartMs != incoming.sourceStartMs ||
                edit.exportPlan.outgoingSpeed != outgoing.speed ||
                edit.exportPlan.incomingSpeed != incoming.speed ||
                edit.renderSegments.transition.durationMs != edit.exportPlan.durationMs ||
                edit.renderSegments.transition.mode != GlTransitionFrameMode.PACKED_TRANSITION ||
                edit.renderSegments.transition.timelineStartMs != edit.exportPlan.timelineStartMs ||
                edit.renderSegments.transition.timelineEndMs != edit.exportPlan.timelineEndMs ||
                edit.renderSegments.transition.outgoingSourceStartMs !=
                    edit.exportPlan.outgoingSourceStartMs ||
                edit.renderSegments.transition.outgoingSourceDurationMs !=
                    edit.exportPlan.outgoingSourceDurationMs ||
                edit.renderSegments.transition.outgoingSpeed != edit.exportPlan.outgoingSpeed ||
                edit.renderSegments.transition.incomingSourceStartMs !=
                    edit.exportPlan.incomingSourceStartMs ||
                edit.renderSegments.transition.incomingSourceDurationMs !=
                    edit.exportPlan.incomingSourceDurationMs ||
                edit.renderSegments.transition.incomingSpeed != edit.exportPlan.incomingSpeed ||
                !edit.renderSegments.isContiguous
            ) return null

            // Validate the pair-local before/after source windows too. The global
            // chained timeline below does not emit these pair-local remainders,
            // but the transition renderer still relies on their metadata being sane.
            val expectedBeforeDuration =
                edit.exportPlan.timelineStartMs - outgoing.timelineStartMs
            val expectedAfterDuration =
                incoming.timelineDurationMs - edit.exportPlan.durationMs
            val before = edit.renderSegments.before
            val after = edit.renderSegments.after
            if (expectedBeforeDuration < 0L || expectedAfterDuration < 0L ||
                (expectedBeforeDuration == 0L) != (before == null) ||
                (expectedAfterDuration == 0L) != (after == null)
            ) return null
            if (before != null && (
                    before.mode != GlTransitionFrameMode.OUTGOING_ONLY ||
                    before.timelineStartMs != outgoing.timelineStartMs ||
                    before.timelineEndMs != edit.exportPlan.timelineStartMs ||
                    before.outgoingSourceStartMs != outgoing.sourceStartMs ||
                    before.outgoingSourceDurationMs !=
                        outgoing.durationMs - edit.exportPlan.outgoingSourceDurationMs ||
                    before.outgoingSpeed != outgoing.speed ||
                    before.incomingSourceStartMs != null ||
                    before.incomingSourceDurationMs != null ||
                    before.incomingSpeed != null
                )
            ) return null
            if (after != null && (
                    after.mode != GlTransitionFrameMode.INCOMING_ONLY ||
                    after.timelineStartMs != edit.exportPlan.timelineEndMs ||
                    after.timelineEndMs != edit.exportPlan.timelineEndMs + expectedAfterDuration ||
                    after.incomingSourceStartMs != edit.exportPlan.incomingSourceStartMs +
                        edit.exportPlan.incomingSourceDurationMs ||
                    after.incomingSourceDurationMs !=
                        incoming.durationMs - edit.exportPlan.incomingSourceDurationMs ||
                    after.incomingSpeed != incoming.speed ||
                    after.outgoingSourceStartMs != null ||
                    after.outgoingSourceDurationMs != null ||
                    after.outgoingSpeed != null
                )
            ) return null
        }

        // A clip can only be the incoming side of one transition and the
        // outgoing side of one transition. That is the supported chain shape.
        edits.forEach { edit ->
            val outgoingIndex = clips.indexOfFirst { it.id == edit.outgoingClip.id }
            if (outgoingIndex > 0 && editsByIncomingId.containsKey(edit.outgoingClip.id)) {
                val previous = editsByIncomingId[edit.outgoingClip.id] ?: return null
                if (previous.incomingClip.id != edit.outgoingClip.id ||
                    previous.outgoingClip.id != clips[outgoingIndex - 1].id
                ) return null
            }
        }

        val parts = mutableListOf<GlTransitionProductionTimelinePart>()
        var outputCursorMs = 0L

        clips.forEachIndexed { index, clip ->
            val incomingEdit = editsByIncomingId[clip.id]
            val outgoingEdit = editsByOutgoingId[clip.id]

            if (incomingEdit != null &&
                (index == 0 || clips[index - 1].id != incomingEdit.outgoingClip.id)
            ) return null
            if (outgoingEdit != null &&
                (index + 1 >= clips.size || clips[index + 1].id != outgoingEdit.incomingClip.id)
            ) return null

            val consumedHeadMs = incomingEdit?.exportPlan?.incomingSourceDurationMs ?: 0L
            val consumedTailMs = outgoingEdit?.exportPlan?.outgoingSourceDurationMs ?: 0L
            val consumedHeadTimelineMs = incomingEdit?.exportPlan?.durationMs ?: 0L
            val consumedTailTimelineMs = outgoingEdit?.exportPlan?.durationMs ?: 0L

            if (consumedHeadMs < 0L || consumedTailMs < 0L ||
                consumedHeadMs + consumedTailMs > clip.durationMs ||
                consumedHeadTimelineMs + consumedTailTimelineMs > clip.timelineDurationMs
            ) return null

            val coreSourceStartMs = clip.sourceStartMs + consumedHeadMs
            val coreSourceDurationMs = clip.durationMs - consumedHeadMs - consumedTailMs
            val coreTimelineDurationMs =
                clip.timelineDurationMs - consumedHeadTimelineMs - consumedTailTimelineMs

            if (coreSourceDurationMs < 0L || coreTimelineDurationMs < 0L) return null
            if ((coreSourceDurationMs == 0L) != (coreTimelineDurationMs == 0L)) return null

            if (coreSourceDurationMs > 0L) {
                val expectedCoreDurationMs =
                    (coreSourceDurationMs / clip.speed).toLong().coerceAtLeast(1L)
                if (kotlin.math.abs(expectedCoreDurationMs - coreTimelineDurationMs) > 1L) {
                    return null
                }
                val sourcePart = GlTransitionProductionTimelinePart.Source(
                    clip = clip.copy(),
                    sourceStartMs = coreSourceStartMs,
                    sourceDurationMs = coreSourceDurationMs,
                    speed = clip.speed,
                    outputStartMs = outputCursorMs,
                    outputEndMs = outputCursorMs + coreTimelineDurationMs,
                    // Preserve the established incoming-tail clock for a clip
                    // with only a preceding transition. For a middle clip in a
                    // chain, anchor its retained centre after the consumed head so
                    // effects remain continuous up to the following transition.
                    projectTimelineStartMs = if (outgoingEdit != null) {
                        clip.timelineStartMs + consumedHeadTimelineMs
                    } else {
                        clip.timelineStartMs
                    }
                )
                if (GlTransitionSourceClipFactory.toExportClip(sourcePart) == null) return null
                parts += sourcePart
                outputCursorMs += coreTimelineDurationMs
            }

            outgoingEdit?.let { edit ->
                val transitionDurationMs = edit.exportPlan.durationMs
                if (transitionDurationMs <= 0L ||
                    edit.exportPlan.incomingSourceDurationMs > edit.incomingClip.durationMs
                ) return null
                parts += GlTransitionProductionTimelinePart.RenderedTransition(
                    edit = edit,
                    outputStartMs = outputCursorMs,
                    outputEndMs = outputCursorMs + transitionDurationMs
                )
                outputCursorMs += transitionDurationMs
            }
        }

        val mappedEffects = mutableListOf<GlTransitionMappedEffect>()
        parts.forEach { part ->
            val mapped = when (part) {
                is GlTransitionProductionTimelinePart.Source ->
                    GlTransitionEffectTimelineMapper.map(part, effects)
                is GlTransitionProductionTimelinePart.RenderedTransition ->
                    GlTransitionEffectTimelineMapper.mapTransition(part, effects)
            } ?: return null
            mappedEffects += mapped
        }

        val result = GlTransitionProductionTimeline(
            parts = parts,
            durationMs = outputCursorMs,
            mappedEffects = mappedEffects
        )
        return result.takeIf { it.isContiguous }
    }
}
