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
        override val outputEndMs: Long
    ) : GlTransitionProductionTimelinePart()

    data class RenderedTransition(
        val edit: GlTransitionProductionEdit,
        override val outputStartMs: Long,
        override val outputEndMs: Long
    ) : GlTransitionProductionTimelinePart()
}

data class GlTransitionProductionTimeline(
    val parts: List<GlTransitionProductionTimelinePart>,
    val durationMs: Long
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
        edits: List<GlTransitionProductionEdit>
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
                parts += GlTransitionProductionTimelinePart.Source(
                    clip = clip.copy(),
                    sourceStartMs = clip.sourceStartMs,
                    sourceDurationMs = clip.durationMs,
                    speed = clip.speed,
                    outputStartMs = outputCursorMs,
                    outputEndMs = outputCursorMs + duration
                )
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
            if (!segments.isContiguous) return null
            segments.before?.let { before ->
                val duration = before.durationMs
                parts += GlTransitionProductionTimelinePart.Source(
                    clip = edit.outgoingClip.copy(),
                    sourceStartMs = requireNotNull(before.outgoingSourceStartMs),
                    sourceDurationMs = requireNotNull(before.outgoingSourceDurationMs),
                    speed = requireNotNull(before.outgoingSpeed),
                    outputStartMs = outputCursorMs,
                    outputEndMs = outputCursorMs + duration
                )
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
                parts += GlTransitionProductionTimelinePart.Source(
                    clip = edit.incomingClip.copy(),
                    sourceStartMs = requireNotNull(after.incomingSourceStartMs),
                    sourceDurationMs = requireNotNull(after.incomingSourceDurationMs),
                    speed = requireNotNull(after.incomingSpeed),
                    outputStartMs = outputCursorMs,
                    outputEndMs = outputCursorMs + duration
                )
                outputCursorMs += duration
            }
            index += 2
        }

        val result = GlTransitionProductionTimeline(parts, outputCursorMs)
        return result.takeIf { it.isContiguous }
    }
}
