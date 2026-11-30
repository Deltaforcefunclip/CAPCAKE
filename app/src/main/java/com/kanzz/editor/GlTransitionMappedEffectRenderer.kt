package com.kanzz.editor

import androidx.media3.common.util.UnstableApi

/**
 * Pure, testable GPU parameters for one mapped effect slice.
 * Timestamps are local to the segment that will be rendered.
 */
data class GlTransitionEffectRenderSpec(
    val sourceClipIds: List<String>,
    val effectMode: Float,
    val intensity: Float,
    val glowSpread: Float,
    val warmth: Float,
    val softFocus: Float,
    val startTimeUs: Long,
    val endTimeUs: Long
)

object GlTransitionMappedEffectRenderer {

    fun specs(
        mappedEffects: List<GlTransitionMappedEffect>,
        sourceClipIds: List<String>,
        segmentDurationMs: Long? = null
    ): List<GlTransitionEffectRenderSpec> {
        return mappedEffects.asSequence()
            .filter { it.sourceClipIds == sourceClipIds }
            .mapNotNull { mapped ->
                val mode = when (mapped.sourceEffect.effectName) {
                    "Black & White" -> 1f
                    "Cahaya Lembut" -> 2f
                    else -> return@mapNotNull null
                }
                if (mapped.localStartMs < 0L ||
                    mapped.localEndMs <= mapped.localStartMs ||
                    mapped.localEndMs > Long.MAX_VALUE / 1_000L ||
                    (segmentDurationMs != null &&
                        (segmentDurationMs <= 0L || mapped.localEndMs > segmentDurationMs)) ||
                    mapped.outputStartMs < mapped.localStartMs ||
                    mapped.outputEndMs <= mapped.outputStartMs ||
                    mapped.outputEndMs - mapped.outputStartMs !=
                        mapped.localEndMs - mapped.localStartMs ||
                    mapped.outputStartMs - mapped.localStartMs < 0L
                ) return@mapNotNull null
                val sourceEffect = mapped.sourceEffect
                if (!sourceEffect.intensity.isFinite() ||
                    !sourceEffect.opacity.isFinite() ||
                    !sourceEffect.glowSpread.isFinite() ||
                    !sourceEffect.warmth.isFinite() ||
                    !sourceEffect.softFocus.isFinite()
                ) return@mapNotNull null
                val intensity = (
                    sourceEffect.intensity * sourceEffect.opacity
                ).coerceIn(0f, 1f)
                if (!intensity.isFinite() || intensity <= 0.001f) return@mapNotNull null

                GlTransitionEffectRenderSpec(
                    sourceClipIds = mapped.sourceClipIds.toList(),
                    effectMode = mode,
                    intensity = intensity,
                    glowSpread = sourceEffect.glowSpread.coerceIn(0f, 1f),
                    warmth = sourceEffect.warmth.coerceIn(0f, 1f),
                    softFocus = sourceEffect.softFocus.coerceIn(0f, 1f),
                    startTimeUs = mapped.localStartMs * 1_000L,
                    endTimeUs = mapped.localEndMs * 1_000L
                )
            }
            .toList()
    }

    @UnstableApi
    fun build(
        mappedEffects: List<GlTransitionMappedEffect>,
        sourceClipIds: List<String>,
        segmentDurationMs: Long? = null
    ): List<DreamyGlEffect> = specs(mappedEffects, sourceClipIds, segmentDurationMs).map { spec ->
        DreamyGlEffect(
            intensity = spec.intensity,
            glowSpread = spec.glowSpread,
            warmth = spec.warmth,
            startTimeUs = spec.startTimeUs,
            endTimeUs = spec.endTimeUs,
            effectMode = spec.effectMode,
            softFocus = spec.softFocus
        )
    }
}
