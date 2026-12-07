package com.kanzz.editor

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.OverlaySettings
import androidx.media3.common.VideoCompositorSettings
import androidx.media3.common.audio.SpeedProvider
import androidx.media3.common.util.Size
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.Presentation
import androidx.media3.effect.StaticOverlaySettings
import androidx.media3.transformer.Composition
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.Effects

/**
 * Timeline-aligned two-sequence Fade experiment.
 *
 * Unlike the transition-only POC, both sequences span the complete project
 * duration. Their leading/trailing gaps align the active source windows to the
 * absolute project timeline. Gap placeholders are hidden by compositor alpha.
 *
 * This remains an isolated experiment: it is NOT used by MainActivity export.
 */
@UnstableApi
object GlTransitionTimelineFadeComposition {

    fun build(
        outgoing: VideoClip,
        incoming: VideoClip,
        transition: VideoTransition,
        projectDurationMs: Long,
        outputWidth: Int,
        outputHeight: Int
    ): Composition {
        require(outputWidth >= 2 && outputHeight >= 2 &&
            outputWidth <= Int.MAX_VALUE / 2
        ) { "Invalid transition output dimensions" }

        val plan = requireNotNull(
            GlTransitionExportPlanner.plan(outgoing, incoming, transition)
        ) { "Only valid adjacent Fade transitions are supported by this experiment" }

        val layout = requireNotNull(
            GlTransitionTimelineLayoutPlanner.plan(plan, projectDurationMs)
        ) { "Transition window is outside the project timeline" }

        fun speedProvider(speed: Float) = object : SpeedProvider {
            override fun getSpeed(timeUs: Long): Float = speed
            override fun getNextSpeedChangeTimeUs(timeUs: Long): Long = C.TIME_UNSET
        }

        fun sequence(
            clip: VideoClip,
            sourceStartMs: Long,
            sourceDurationMs: Long,
            speed: Float,
            leadingGapMs: Long,
            trailingGapMs: Long
        ): EditedMediaItemSequence {
            val mediaItem = MediaItem.Builder()
                .setUri(Uri.parse(clip.sourceUri))
                .setClippingConfiguration(
                    MediaItem.ClippingConfiguration.Builder()
                        .setStartPositionMs(sourceStartMs)
                        .setEndPositionMs(sourceStartMs + sourceDurationMs)
                        .build()
                )
                .build()

            val normalized = EditedMediaItem.Builder(mediaItem)
                .setRemoveAudio(true)
                .setSpeed(speedProvider(speed))
                .setEffects(
                    Effects(
                        emptyList(),
                        listOf(
                            Presentation.createForWidthAndHeight(
                                outputWidth,
                                outputHeight,
                                Presentation.LAYOUT_SCALE_TO_FIT
                            )
                        )
                    )
                )
                .build()

            val builder = EditedMediaItemSequence.Builder(setOf(C.TRACK_TYPE_VIDEO))
            if (leadingGapMs > 0L) builder.addGap(leadingGapMs * 1_000L)
            builder.addItem(normalized)
            if (trailingGapMs > 0L) builder.addGap(trailingGapMs * 1_000L)
            return builder.build()
        }

        val outgoingSequence = sequence(
            outgoing,
            layout.outgoing.sourceStartMs,
            layout.outgoing.sourceDurationMs,
            plan.outgoingSpeed,
            layout.outgoing.leadingGapMs,
            layout.outgoing.trailingGapMs
        )
        val incomingSequence = sequence(
            incoming,
            layout.incoming.sourceStartMs,
            layout.incoming.sourceDurationMs,
            plan.incomingSpeed,
            layout.incoming.leadingGapMs,
            layout.incoming.trailingGapMs
        )

        return Composition.Builder(listOf(outgoingSequence, incomingSequence))
            .setVideoCompositorSettings(
                TimelinePackedFrameCompositorSettings(
                    outputWidth,
                    outputHeight,
                    layout.transitionStartMs * 1_000L,
                    layout.transitionEndMs * 1_000L
                )
            )
            .setEffects(
                Effects(
                    emptyList(),
                    listOf(
                        GlTransitionFadeEffect(
                            layout.transitionStartMs * 1_000L,
                            plan.durationMs * 1_000L
                        )
                    )
                )
            )
            .build()
    }
}

/**
 * Packs the two active inputs side-by-side only during the transition window.
 * Media3 gap frames are 1x1 placeholders; they are made transparent so they
 * cannot obscure the other source. Input order is fixed: outgoing=0, incoming=1.
 */
@UnstableApi
private class TimelinePackedFrameCompositorSettings(
    private val frameWidth: Int,
    private val frameHeight: Int,
    private val transitionStartUs: Long,
    private val transitionEndUs: Long
) : VideoCompositorSettings {

    override fun getOutputSize(inputSizes: List<Size>): Size {
        require(inputSizes.size == 2) {
            "Timeline Fade requires exactly two aligned video sequences"
        }
        require(inputSizes.all {
            (it.width == 1 && it.height == 1) ||
                (it.width == frameWidth && it.height == frameHeight)
        }) {
            "Unexpected sequence size for timeline Fade: $inputSizes"
        }
        return Size(frameWidth * 2, frameHeight)
    }

    override fun getOverlaySettings(
        inputId: Int,
        presentationTimeUs: Long
    ): OverlaySettings {
        if (inputId !in 0..1 ||
            presentationTimeUs < transitionStartUs ||
            presentationTimeUs >= transitionEndUs
        ) {
            return StaticOverlaySettings.Builder().setAlphaScale(0f).build()
        }

        val anchorX = if (inputId == 0) -0.5f else 0.5f
        return StaticOverlaySettings.Builder()
            .setAlphaScale(1f)
            .setScale(1f, 1f)
            .setBackgroundFrameAnchor(anchorX, 0f)
            .setOverlayFrameAnchor(0f, 0f)
            .build()
    }
}
