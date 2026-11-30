package com.kanzz.editor

/**
 * A validated item for the final main-video sequence after transition
 * intermediates have been rendered. This model deliberately contains no
 * Media3 objects so the complete sequence can be checked before encoding.
 */
sealed class GlTransitionProductionAssemblyPart {
    abstract val outputStartMs: Long
    abstract val outputEndMs: Long
    val durationMs: Long get() = outputEndMs - outputStartMs
    abstract val mappedEffects: List<GlTransitionMappedEffect>

    data class Source(
        val exportClip: VideoClip,
        override val outputStartMs: Long,
        override val outputEndMs: Long,
        override val mappedEffects: List<GlTransitionMappedEffect>
    ) : GlTransitionProductionAssemblyPart()

    data class Transition(
        val assetKey: String,
        val edit: GlTransitionProductionEdit,
        override val outputStartMs: Long,
        override val outputEndMs: Long,
        override val mappedEffects: List<GlTransitionMappedEffect>
    ) : GlTransitionProductionAssemblyPart()
}

data class GlTransitionProductionAssemblyPlan(
    val parts: List<GlTransitionProductionAssemblyPart>,
    val durationMs: Long
) {
    val isContiguous: Boolean
        get() = parts.isNotEmpty() &&
            parts.first().outputStartMs == 0L &&
            parts.last().outputEndMs == durationMs &&
            parts.zipWithNext().all { (left, right) ->
                left.outputEndMs == right.outputStartMs
            } &&
            parts.all { it.durationMs > 0L }
}

/**
 * Validates that every transition render request has a completed intermediate
 * asset and expands the timeline into the exact ordered final video sequence.
 * No project state or export files are mutated here.
 */
object GlTransitionProductionAssemblyPlanner {

    fun plan(
        timeline: GlTransitionProductionTimeline,
        requests: List<GlTransitionProductionRenderRequest>,
        completedAssetKeys: Set<String>
    ): GlTransitionProductionAssemblyPlan? {
        if (!timeline.isContiguous) return null

        val transitionParts = timeline.parts.filterIsInstance<
            GlTransitionProductionTimelinePart.RenderedTransition
        >()
        if (requests.size != transitionParts.size) return null

        val requestByAsset = requests.associateBy { it.assetKey }
        if (requestByAsset.size != requests.size ||
            requests.any {
                it.assetKey.isBlank() ||
                    it.outputWidth < 2 || it.outputHeight < 2 ||
                    it.durationMs <= 0L ||
                    it.assetKey !in completedAssetKeys
            }
        ) return null

        val requestByTransition = requests.associateBy {
            it.edit.outgoingClip.id to it.edit.incomingClip.id
        }
        if (requestByTransition.size != requests.size) return null

        val assembly = mutableListOf<GlTransitionProductionAssemblyPart>()
        timeline.parts.forEach { part ->
            when (part) {
                is GlTransitionProductionTimelinePart.Source -> {
                    val exportClip = GlTransitionSourceClipFactory.toExportClip(part)
                        ?: return null
                    val mapped = timeline.mappedEffects.filter { effect ->
                        effect.sourceClipIds == listOf(part.clip.id) &&
                            effect.outputStartMs >= part.outputStartMs &&
                            effect.outputEndMs <= part.outputEndMs
                    }
                    assembly += GlTransitionProductionAssemblyPart.Source(
                        exportClip = exportClip,
                        outputStartMs = part.outputStartMs,
                        outputEndMs = part.outputEndMs,
                        mappedEffects = mapped
                    )
                }

                is GlTransitionProductionTimelinePart.RenderedTransition -> {
                    val key = part.edit.outgoingClip.id to part.edit.incomingClip.id
                    val request = requestByTransition[key] ?: return null
                    val expectedEffects = timeline.mappedEffects.filter { effect ->
                        effect.sourceClipIds == listOf(
                            part.edit.outgoingClip.id,
                            part.edit.incomingClip.id
                        ) &&
                            effect.outputStartMs >= part.outputStartMs &&
                            effect.outputEndMs <= part.outputEndMs
                    }
                    if (request.edit != part.edit ||
                        request.outputStartMs != part.outputStartMs ||
                        request.outputEndMs != part.outputEndMs ||
                        request.durationMs != part.durationMs ||
                        request.mappedEffects != expectedEffects ||
                        request.assetKey !in completedAssetKeys
                    ) return null
                    assembly += GlTransitionProductionAssemblyPart.Transition(
                        assetKey = request.assetKey,
                        edit = part.edit,
                        outputStartMs = part.outputStartMs,
                        outputEndMs = part.outputEndMs,
                        mappedEffects = request.mappedEffects
                    )
                }
            }
        }

        val result = GlTransitionProductionAssemblyPlan(assembly, timeline.durationMs)
        return result.takeIf { it.isContiguous }
    }
}
