package com.kanzz.editor

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.audio.SpeedProvider
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.Presentation
import androidx.media3.transformer.Composition
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.Effects

/**
 * Video-only assembly experiment for a complete GL Fade edit.
 *
 * The transition interval is rendered separately to [transitionUri]. This
 * composition then concatenates: outgoing pre-roll, rendered transition,
 * incoming remainder. It deliberately does not alter CUPCAKE production export,
 * audio tracks, overlays, text, or global FPS aggregation.
 *
 * The caller must render the transition asset at exactly the planned duration
 * and output dimensions before calling [build].
 */
@UnstableApi
object GlTransitionThreeSegmentComposition {

    fun build(
        outgoing: VideoClip,
        incoming: VideoClip,
        exportPlan: GlTransitionExportPlan,
        segments: GlTransitionRenderSegments,
        transitionUri: Uri,
        outputWidth: Int,
        outputHeight: Int
    ): Composition {
        require(outputWidth >= 2 && outputHeight >= 2) {
            "Output dimensions must be at least 2x2"
        }
        require(segments.isContiguous) {
            "GL transition segments must be contiguous"
        }
        require(segments.transition.durationMs == exportPlan.durationMs) {
            "Transition segment duration does not match export plan"
        }
        require(exportPlan.outgoingSpeed == outgoing.speed &&
            exportPlan.incomingSpeed == incoming.speed
        ) { "Clip speeds changed after transition planning" }

        fun speedProvider(speed: Float) = object : SpeedProvider {
            private val safeSpeed = speed.coerceIn(0.25f, 4f)
            override fun getSpeed(timeUs: Long): Float = safeSpeed
            override fun getNextSpeedChangeTimeUs(timeUs: Long): Long = C.TIME_UNSET
        }

        fun sourceItem(
            uri: Uri,
            sourceStartMs: Long,
            sourceDurationMs: Long,
            speed: Float
        ): EditedMediaItem {
            require(sourceStartMs >= 0L && sourceDurationMs > 0L) {
                "Invalid source range for GL transition segment"
            }
            val mediaItem = MediaItem.Builder()
                .setUri(uri)
                .setClippingConfiguration(
                    MediaItem.ClippingConfiguration.Builder()
                        .setStartPositionMs(sourceStartMs)
                        .setEndPositionMs(sourceStartMs + sourceDurationMs)
                        .build()
                )
                .build()
            return EditedMediaItem.Builder(mediaItem)
                .setRemoveAudio(true)
                .setSpeed(speedProvider(speed))
                .setEffects(normalizeEffects(outputWidth, outputHeight))
                .build()
        }

        val sequence = EditedMediaItemSequence.Builder(setOf(C.TRACK_TYPE_VIDEO))
        segments.before?.let { segment ->
            sequence.addItem(
                sourceItem(
                    Uri.parse(outgoing.sourceUri),
                    requireNotNull(segment.outgoingSourceStartMs),
                    requireNotNull(segment.outgoingSourceDurationMs),
                    requireNotNull(segment.outgoingSpeed)
                )
            )
        }

        val transitionItem = EditedMediaItem.Builder(MediaItem.fromUri(transitionUri))
            .setRemoveAudio(true)
            .setEffects(normalizeEffects(outputWidth, outputHeight))
            .build()
        sequence.addItem(transitionItem)

        segments.after?.let { segment ->
            sequence.addItem(
                sourceItem(
                    Uri.parse(incoming.sourceUri),
                    requireNotNull(segment.incomingSourceStartMs),
                    requireNotNull(segment.incomingSourceDurationMs),
                    requireNotNull(segment.incomingSpeed)
                )
            )
        }

        return Composition.Builder(listOf(sequence.build())).build()
    }

    private fun normalizeEffects(width: Int, height: Int) = Effects(
        emptyList(),
        listOf(
            Presentation.createForWidthAndHeight(
                width,
                height,
                Presentation.LAYOUT_SCALE_TO_FIT
            )
        )
    )
}
