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
 * Expands the project main track into the exact sequence that production export
 * must assemble after each GL transition has been rendered to an intermediate
 * file. This is a pure planner: it does not create Media3 objects or files.
 */
object GlTransitionProductionTimelinePlanner {
    fun plan(
        clips: List<VideoClip>,
        edits: List<GlTransitionProductionEdit>,
        effects: List<EffectClip> = emptyList()
    ): GlTransitionProductionTimeline? {
        if (clips.isEmpty()) return null
        val editsByOutgoingId = edits.associateBy { it.outgoingClip.id }
        if (editsByOutgoingId.size != edits.size) return null
        val editByIncomingId = edits.associateBy { it.incomingClip.id }
        if (editByIncomingId.size != edits.size) return null

        val knownIds = clips.map { it.id }.toSet()
        if (edits.any { it.outgoingClip.id !in knownIds || it.incomingClip.id !in knownIds }) {
            return null
        }

        val parts = mutableListOf<GlTransitionProductionTimelinePart>()
        var outputCursorMs = 0L
        var index = 0
        while (index < clips.size) {
            val clip = clips[index]
            // Incoming clip is consumed by the preceding GL splice and therefore
            // must not be emitted a second time as a standalone source item.
            if (editByIncomingId.containsKey(clip.id)) {
                return null
            }
            val edit = editsByOutgoingId[clip.id]
            if (edit == null) {
                val duration = clip.timelineDurationMs
                if (duration <= 0L || clip.durationMs <= 0L ||
                    !clip.speed.isFinite() || clip.speed !in 0.25f..4f
                ) return null
                val sourcePart = GlTransitionProductionTimelinePart.Source(
                    clip = clip.copy(),
                    sourceStartMs = clip.sourceStartMs,
                    sourceDurationMs = clip.durationMs,
                    speed = clip.speed,
                    outputStartMs = outputCursorMs,
                    outputEndMs = outputCursorMs + duration
                )
                if (GlTransitionSourceClipFactory.toExportClip(sourcePart) == null) return null
                parts += sourcePart
                outputCursorMs += duration
                index++
                continue
            }

            if (index + 1 >= clips.size || clips[index + 1].id != edit.incomingClip.id) {
                return null
            }
            // The production snapshot must still describe the exact clip states
            // used to calculate source ranges. Matching IDs alone is insufficient:
            // duration, speed, trim, transforms, or effects may have changed since
            // the transition was planned.
            if (clip != edit.outgoingClip || clips[index + 1] != edit.incomingClip) {
                return null
            }
            val segments = edit.renderSegments
            val expectedTransitionStart = edit.exportPlan.timelineStartMs
            val expectedTransitionEnd = edit.exportPlan.timelineEndMs
            if (!segments.isContiguous ||
                segments.transition.mode != GlTransitionFrameMode.PACKED_TRANSITION ||
                segments.transition.timelineStartMs != expectedTransitionStart ||
                segments.transition.timelineEndMs != expectedTransitionEnd ||
                segments.transition.outgoingSourceStartMs != edit.exportPlan.outgoingSourceStartMs ||
                segments.transition.outgoingSourceDurationMs != edit.exportPlan.outgoingSourceDurationMs ||
                segments.transition.outgoingSpeed != edit.exportPlan.outgoingSpeed ||
                segments.transition.incomingSourceStartMs != edit.exportPlan.incomingSourceStartMs ||
                segments.transition.incomingSourceDurationMs != edit.exportPlan.incomingSourceDurationMs ||
                segments.transition.incomingSpeed != edit.exportPlan.incomingSpeed
            ) return null

            // Validate every source-backed segment against the immutable clip
            // snapshot. A malformed/stale segment must never silently skip or
            // duplicate source frames in the production timeline.
            val expectedBeforeDuration = expectedTransitionStart - edit.outgoingClip.timelineStartMs
            val expectedAfterDuration = edit.incomingClip.timelineDurationMs -
                segments.transition.durationMs
            val before = segments.before
            if (expectedBeforeDuration < 0L ||
                (expectedBeforeDuration == 0L) != (before == null)
            ) return null
            if (before != null && (
                    before.mode != GlTransitionFrameMode.OUTGOING_ONLY ||
                    before.timelineStartMs != edit.outgoingClip.timelineStartMs ||
                    before.timelineEndMs != expectedTransitionStart ||
                    before.outgoingSourceStartMs != edit.outgoingClip.sourceStartMs ||
                    before.outgoingSourceDurationMs !=
                        edit.outgoingClip.durationMs - edit.exportPlan.outgoingSourceDurationMs ||
                    before.outgoingSpeed != edit.outgoingClip.speed ||
                    before.incomingSourceStartMs != null ||
                    before.incomingSourceDurationMs != null ||
                    before.incomingSpeed != null
                )
            ) return null
            val after = segments.after
            if (expectedAfterDuration < 0L ||
                (expectedAfterDuration == 0L) != (after == null)
            ) return null
            if (after != null && (
                    after.mode != GlTransitionFrameMode.INCOMING_ONLY ||
                    after.timelineStartMs != expectedTransitionEnd ||
                    after.timelineEndMs != expectedTransitionEnd + expectedAfterDuration ||
                    after.incomingSourceStartMs != edit.exportPlan.incomingSourceStartMs +
                        edit.exportPlan.incomingSourceDurationMs ||
                    after.incomingSourceDurationMs !=
                        edit.incomingClip.durationMs - edit.exportPlan.incomingSourceDurationMs ||
                    after.incomingSpeed != edit.incomingClip.speed ||
                    after.outgoingSourceStartMs != null ||
                    after.outgoingSourceDurationMs != null ||
                    after.outgoingSpeed != null
                )
            ) return null
            segments.before?.let { before ->
                val duration = before.durationMs
                val sourcePart = GlTransitionProductionTimelinePart.Source(
                    clip = edit.outgoingClip.copy(),
                    sourceStartMs = requireNotNull(before.outgoingSourceStartMs),
                    sourceDurationMs = requireNotNull(before.outgoingSourceDurationMs),
                    speed = requireNotNull(before.outgoingSpeed),
                    outputStartMs = outputCursorMs,
                    outputEndMs = outputCursorMs + duration
                )
                if (GlTransitionSourceClipFactory.toExportClip(sourcePart) == null) return null
                parts += sourcePart
                outputCursorMs += duration
            }
            val transitionDuration = segments.transition.durationMs
            parts += GlTransitionProductionTimelinePart.RenderedTransition(
                edit = edit,
                outputStartMs = outputCursorMs,
                outputEndMs = outputCursorMs + transitionDuration
            )
            outputCursorMs += transitionDuration
            segments.after?.let { after ->
                val duration = after.durationMs
                val sourcePart = GlTransitionProductionTimelinePart.Source(
                    clip = edit.incomingClip.copy(),
                    sourceStartMs = requireNotNull(after.incomingSourceStartMs),
                    sourceDurationMs = requireNotNull(after.incomingSourceDurationMs),
                    speed = requireNotNull(after.incomingSpeed),
                    outputStartMs = outputCursorMs,
                    outputEndMs = outputCursorMs + duration,
                    // The incoming head is consumed by the transition. The
                    // retained tail begins at the original incoming clip cut.
                    projectTimelineStartMs = segments.transition.timelineEndMs
                )
                if (GlTransitionSourceClipFactory.toExportClip(sourcePart) == null) return null
                parts += sourcePart
                outputCursorMs += duration
            }
            index += 2
        }

        // Map effects independently onto each assembled segment. This creates
        // contiguous effect slices across before/transition/after when an effect
        // crosses the splice, while preserving the original effect settings.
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
