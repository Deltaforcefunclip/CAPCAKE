package com.kanzz.editor

import android.net.Uri
import androidx.media3.common.C
import android.util.Rational
import androidx.media3.common.MediaItem
import androidx.media3.common.audio.SpeedProvider
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.Presentation
import androidx.media3.transformer.Composition
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.Effects
import androidx.media3.transformer.VideoFrameAggregationParameters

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
        outputHeight: Int,
        preserveAudio: Boolean = false,
        targetFps: Int? = null,
        mappedEffects: List<GlTransitionMappedEffect> = emptyList(),
        outgoingGeometry: GlTransitionClipGeometrySpec? = null,
        incomingGeometry: GlTransitionClipGeometrySpec? = null
    ): Composition {
        require(targetFps == null || targetFps in 1..120) { "Target FPS must be between 1 and 120" }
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
            speed: Float,
            sourceClipId: String,
            segmentDurationMs: Long,
            geometry: GlTransitionClipGeometrySpec?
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
                .setEffects(
                    normalizeEffects(
                        outputWidth,
                        outputHeight,
                        GlTransitionMappedEffectRenderer.build(
                            mappedEffects,
                            listOf(sourceClipId),
                            segmentDurationMs
                        ),
                        geometry
                    )
                )
                .build()
        }

        val sequence = EditedMediaItemSequence.Builder(setOf(C.TRACK_TYPE_VIDEO))
        segments.before?.let { segment ->
            sequence.addItem(
                sourceItem(
                    Uri.parse(outgoing.sourceUri),
                    requireNotNull(segment.outgoingSourceStartMs),
                    requireNotNull(segment.outgoingSourceDurationMs),
                    requireNotNull(segment.outgoingSpeed),
                    outgoing.id,
                    segment.durationMs,
                    outgoingGeometry
                )
            )
        }

        // The transition asset is rendered by GlTransitionFadeComposition,
        // which already applies the transition-local mapped effects. Do not
        // apply them a second time during final three-part assembly.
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
                    requireNotNull(segment.incomingSpeed),
                    incoming.id,
                    segment.durationMs,
                    incomingGeometry
                )
            )
        }

        val videoSequence = sequence.build()
        fun buildComposition(sequences: List<EditedMediaItemSequence>): Composition {
            val builder = Composition.Builder(sequences)
            if (targetFps != null) {
                builder.setVideoFrameAggregationParameters(
                    VideoFrameAggregationParameters.Builder()
                        .setFrameRate(Rational(targetFps, 1))
                        .build()
                )
            }
            return builder.build()
        }

        if (!preserveAudio) {
            return buildComposition(listOf(videoSequence))
        }

        // Keep source audio continuous across the overlap without changing its
        // timeline length: outgoing audio runs through the transition window,
        // then incoming audio starts at the exact transition end. This first
        // diagnostic intentionally avoids an audio crossfade so sync can be
        // measured independently from gain automation.
        val audioSequence = EditedMediaItemSequence.Builder(setOf(C.TRACK_TYPE_AUDIO))

        fun audioItem(uri: Uri, sourceStartMs: Long, sourceDurationMs: Long, speed: Float): EditedMediaItem {
            require(sourceStartMs >= 0L && sourceDurationMs > 0L) {
                "Invalid source range for GL transition audio"
            }
            val item = MediaItem.Builder()
                .setUri(uri)
                .setClippingConfiguration(
                    MediaItem.ClippingConfiguration.Builder()
                        .setStartPositionMs(sourceStartMs)
                        .setEndPositionMs(sourceStartMs + sourceDurationMs)
                        .build()
                )
                .build()
            return EditedMediaItem.Builder(item)
                .setRemoveVideo(true)
                .setSpeed(speedProvider(speed))
                .build()
        }

        segments.before?.let { segment ->
            audioSequence.addItem(
                audioItem(
                    Uri.parse(outgoing.sourceUri),
                    requireNotNull(segment.outgoingSourceStartMs),
                    requireNotNull(segment.outgoingSourceDurationMs),
                    requireNotNull(segment.outgoingSpeed)
                )
            )
        }
        audioSequence.addItem(
            audioItem(
                Uri.parse(outgoing.sourceUri),
                requireNotNull(segments.transition.outgoingSourceStartMs),
                requireNotNull(segments.transition.outgoingSourceDurationMs),
                requireNotNull(segments.transition.outgoingSpeed)
            )
        )
        segments.after?.let { segment ->
            audioSequence.addItem(
                audioItem(
                    Uri.parse(incoming.sourceUri),
                    requireNotNull(segment.incomingSourceStartMs),
                    requireNotNull(segment.incomingSourceDurationMs),
                    requireNotNull(segment.incomingSpeed)
                )
            )
        }

        return buildComposition(listOf(videoSequence, audioSequence.build()))
    }

    private fun normalizeEffects(
        width: Int,
        height: Int,
        segmentEffects: List<androidx.media3.effect.GlEffect> = emptyList(),
        geometry: GlTransitionClipGeometrySpec? = null
    ) = Effects(
        emptyList(),
        buildList {
            add(
                Presentation.createForWidthAndHeight(
                    width,
                    height,
                    Presentation.LAYOUT_SCALE_TO_FIT
                )
            )
            if (geometry != null) {
                require(
                    geometry.matrixValues.size == 9 &&
                        geometry.matrixValues.all { it.isFinite() } &&
                        geometry.frameAspect.isFinite() && geometry.frameAspect > 0f &&
                        geometry.outputAspect.isFinite() && geometry.outputAspect > 0f
                ) { "Invalid GL transition source geometry" }
                val matrix = android.graphics.Matrix().apply {
                    setValues(geometry.matrixValues)
                }
                add(androidx.media3.effect.MatrixTransformation { android.graphics.Matrix(matrix) })
                if (geometry.appliesCanvasCrop) {
                    require(
                        geometry.cropLeft.isFinite() && geometry.cropRight.isFinite() &&
                            geometry.cropBottom.isFinite() && geometry.cropTop.isFinite() &&
                            geometry.cropLeft < geometry.cropRight &&
                            geometry.cropBottom < geometry.cropTop
                    ) { "Invalid GL transition source crop" }
                    add(
                        androidx.media3.effect.Crop(
                            geometry.cropLeft,
                            geometry.cropRight,
                            geometry.cropBottom,
                            geometry.cropTop
                        )
                    )
                }
            }
            addAll(segmentEffects)
        }
    )
}
