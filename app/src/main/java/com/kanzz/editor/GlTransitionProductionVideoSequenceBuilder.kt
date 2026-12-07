package com.kanzz.editor

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence
import java.io.File

/**
 * Materializes the validated production assembly plan as the single main-video
 * sequence consumed by CUPCAKE's existing final Composition.
 *
 * Source clips are delegated to the caller so MainActivity can preserve its
 * established crop/rotation, transforms, speed, grading, and per-clip effects.
 * Transition assets are already rendered at final canvas dimensions and must
 * not be processed a second time. All items are video-only; production audio
 * is assembled separately by GlTransitionProductionAudioSequenceBuilder.
 */
@UnstableApi
object GlTransitionProductionVideoSequenceBuilder {

    sealed class ResolvedPart {
        data class Source(
            val part: GlTransitionProductionAssemblyPart.Source
        ) : ResolvedPart()

        data class Transition(
            val part: GlTransitionProductionAssemblyPart.Transition,
            val file: File
        ) : ResolvedPart()
    }

    /**
     * Pure resolution step, suitable for unit tests. Rejects missing, empty,
     * unreadable, or extra transition assets before creating Media3 objects.
     */
    internal fun resolveParts(
        plan: GlTransitionProductionAssemblyPlan,
        transitionAssets: Map<String, File>
    ): List<ResolvedPart>? {
        if (!plan.isContiguous) return null
        val requiredKeys = plan.parts
            .filterIsInstance<GlTransitionProductionAssemblyPart.Transition>()
            .map { it.assetKey }
        if (requiredKeys.toSet().size != requiredKeys.size) return null
        if (transitionAssets.keys != requiredKeys.toSet()) return null

        val resolved = mutableListOf<ResolvedPart>()
        for (part in plan.parts) {
            when (part) {
                is GlTransitionProductionAssemblyPart.Source -> {
                    resolved += ResolvedPart.Source(part)
                }
                is GlTransitionProductionAssemblyPart.Transition -> {
                    val file = transitionAssets[part.assetKey] ?: return null
                    if (!file.isFile || file.length() <= 0L || !file.canRead()) return null
                    resolved += ResolvedPart.Transition(part, file)
                }
            }
        }
        return resolved
    }

    /**
     * Builds a video-only sequence in exact timeline order. The source factory
     * must return an EditedMediaItem with audio removed and preserve the
     * supplied source segment's production edit properties.
     */
    fun build(
        plan: GlTransitionProductionAssemblyPlan,
        transitionAssets: Map<String, File>,
        trailingGapMs: Long = 0L,
        sourceItemFactory: (GlTransitionProductionAssemblyPart.Source) -> EditedMediaItem
    ): EditedMediaItemSequence? {
        if (trailingGapMs < 0L) return null
        val resolved = resolveParts(plan, transitionAssets) ?: return null
        val sequence = EditedMediaItemSequence.Builder(setOf(C.TRACK_TYPE_VIDEO))
        try {
            resolved.forEach { entry ->
                val item = when (entry) {
                    is ResolvedPart.Source -> sourceItemFactory(entry.part)
                    is ResolvedPart.Transition -> EditedMediaItem.Builder(
                        MediaItem.fromUri(Uri.fromFile(entry.file))
                    )
                        .setRemoveAudio(true)
                        .build()
                }
                sequence.addItem(item)
            }
            if (trailingGapMs > 0L) sequence.addGap(trailingGapMs * 1000L)
            return sequence.build()
        } catch (_: Exception) {
            return null
        }
    }
}
