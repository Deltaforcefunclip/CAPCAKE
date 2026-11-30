package com.kanzz.editor

import androidx.media3.common.util.UnstableApi

/**
 * Converts the timeline mapper's segment-local effect intervals into the
 * existing GPU effect implementation. Times are local to the rendered segment.
 */
@UnstableApi
object GlTransitionMappedEffectRenderer {

    fun build(
        mappedEffects: List<GlTransitionMappedEffect>,
        sourceClipIds: List<String>
    ): List<DreamyGlEffect> {
        return mappedEffects.asSequence()
            .filter { it.sourceClipIds == sourceClipIds }
            .mapNotNull { mapped ->
                val mode = when (mapped.sourceEffect.effectName) {
                    "Black & White" -> 1f
                    "Cahaya Lembut" -> 2f
                    else -> return@mapNotNull null
                }
                val intensity = (
                    mapped.sourceEffect.intensity * mapped.sourceEffect.opacity
                ).coerceIn(0f, 1f)
                if (intensity <= 0.001f ||
                    mapped.localStartMs < 0L ||
                    mapped.localEndMs <= mapped.localStartMs ||
                    mapped.localEndMs > Long.MAX_VALUE / 1_000L
                ) return@mapNotNull null

                DreamyGlEffect(
                    intensity = intensity,
                    glowSpread = mapped.sourceEffect.glowSpread,
                    warmth = mapped.sourceEffect.warmth,
                    startTimeUs = mapped.localStartMs * 1_000L,
                    endTimeUs = mapped.localEndMs * 1_000L,
                    effectMode = mode,
                    softFocus = mapped.sourceEffect.softFocus
                )
            }
            .toList()
    }
}
