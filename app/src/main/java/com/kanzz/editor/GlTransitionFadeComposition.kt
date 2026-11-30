package com.kanzz.editor

import androidx.media3.common.C
import android.net.Uri
import android.graphics.Matrix
import androidx.media3.effect.Crop
import androidx.media3.effect.MatrixTransformation
import androidx.media3.common.MediaItem
import androidx.media3.common.audio.SpeedProvider
import androidx.media3.common.OverlaySettings
import androidx.media3.common.VideoCompositorSettings
import androidx.media3.common.util.Size
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.Presentation
import androidx.media3.effect.StaticOverlaySettings
import androidx.media3.transformer.Composition
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.Effects
import androidx.media3.transformer.VideoFrameAggregationParameters
import android.util.Rational

/**
 * Isolated Media3 proof-of-concept for a two-source GL transition.
 *
 * This deliberately does not modify CUPCAKE's production export path. The caller
 * must pass two MediaItems already clipped to the exact transition interval.
 * Both streams therefore start at composition time zero and have the same
 * intended duration. Audio is removed from both inputs.
 *
 * The compositor packs outgoing on the left and incoming on the right. The
 * composition-level GlEffect then samples both halves and produces one frame.
 */
@UnstableApi
object GlTransitionFadeComposition {

    fun build(
        outgoing: MediaItem,
        incoming: MediaItem,
        outputWidth: Int,
        outputHeight: Int,
        transitionDurationUs: Long,
        outgoingSpeed: Float = 1f,
        incomingSpeed: Float = 1f,
        targetFps: Int? = null,
        mappedEffects: List<GlTransitionMappedEffect> = emptyList(),
        outgoingClipId: String = "",
        incomingClipId: String = "",
        outgoingGeometry: GlTransitionClipGeometrySpec? = null,
        incomingGeometry: GlTransitionClipGeometrySpec? = null,
        transitionName: String = "Fade"
    ): Composition {
        require(outputWidth >= 2 && outputHeight >= 2 &&
            outputWidth <= Int.MAX_VALUE / 2
        ) {
            "Transition output dimensions are outside the supported range"
        }
        require(targetFps == null || targetFps in 1..120) {
            "Target FPS must be between 1 and 120"
        }
        require(transitionDurationUs > 0L) {
            "Transition duration must be positive"
        }
        require(outgoingSpeed.isFinite() && incomingSpeed.isFinite()) {
            "Transition clip speeds must be finite"
        }

        fun speedProvider(speed: Float) = object : SpeedProvider {
            private val safeSpeed = speed.coerceIn(0.25f, 4f)
            override fun getSpeed(timeUs: Long): Float = safeSpeed
            override fun getNextSpeedChangeTimeUs(timeUs: Long): Long = C.TIME_UNSET
        }

        // Normalize both sources before packing so different source dimensions
        // and aspect ratios cannot produce uneven or incorrectly positioned halves.
        fun normalizeToTransitionFrame(geometry: GlTransitionClipGeometrySpec?) = Effects(
            emptyList(),
            buildList {
                add(
                    Presentation.createForWidthAndHeight(
                        outputWidth,
                        outputHeight,
                        Presentation.LAYOUT_SCALE_TO_FIT
                    )
                )
                if (geometry != null) {
                    require(geometry.matrixValues.size == 9 &&
                        geometry.matrixValues.all { it.isFinite() } &&
                        geometry.frameAspect > 0f && geometry.outputAspect > 0f
                    ) { "Invalid GL transition clip geometry" }
                    val matrix = Matrix().apply {
                        setValues(geometry.matrixValues)
                    }
                    add(MatrixTransformation { Matrix(matrix) })
                    if (geometry.appliesCanvasCrop) {
                        require(geometry.cropLeft < geometry.cropRight &&
                            geometry.cropBottom < geometry.cropTop
                        ) { "Invalid GL transition canvas crop" }
                        add(
                            Crop(
                                geometry.cropLeft,
                                geometry.cropRight,
                                geometry.cropBottom,
                                geometry.cropTop
                            )
                        )
                    }
                }
            }
        )

        val outgoingItem = EditedMediaItem.Builder(outgoing)
            .setRemoveAudio(true)
            .setSpeed(speedProvider(outgoingSpeed))
            .setEffects(normalizeToTransitionFrame(outgoingGeometry))
            .build()
        val incomingItem = EditedMediaItem.Builder(incoming)
            .setRemoveAudio(true)
            .setSpeed(speedProvider(incomingSpeed))
            .setEffects(normalizeToTransitionFrame(incomingGeometry))
            .build()

        val outgoingSequence = EditedMediaItemSequence.Builder(
            setOf(C.TRACK_TYPE_VIDEO)
        ).addItem(outgoingItem).build()
        val incomingSequence = EditedMediaItemSequence.Builder(
            setOf(C.TRACK_TYPE_VIDEO)
        ).addItem(incomingItem).build()

        val compositionBuilder = Composition.Builder(listOf(outgoingSequence, incomingSequence))
            .setVideoCompositorSettings(
                GlTransitionPackedFrameCompositorSettings(outputWidth, outputHeight)
            )
            .setEffects(
                Effects(
                    emptyList(),
                    listOf(GlTransitionFadeEffect(0L, transitionDurationUs, transitionName)) +
                        GlTransitionMappedEffectRenderer.build(
                            mappedEffects,
                            listOf(outgoingClipId, incomingClipId),
                            transitionDurationUs / 1_000L
                        )
                )
            )
        if (targetFps != null) {
            compositionBuilder.setVideoFrameAggregationParameters(
                VideoFrameAggregationParameters.Builder()
                    .setFrameRate(Rational(targetFps, 1))
                    .build()
            )
        }
        return compositionBuilder.build()
    }

    /**
     * Creates a transition-only composition from two adjacent main-track clips.
     * The outgoing tail and incoming head are clipped from their original sources;
     * clip speed is preserved and audio remains in the normal export audio path.
     */
    fun buildForAdjacentClips(
        outgoing: VideoClip,
        incoming: VideoClip,
        outputWidth: Int,
        outputHeight: Int,
        requestedDurationMs: Long,
        targetFps: Int? = null,
        mappedEffects: List<GlTransitionMappedEffect> = emptyList(),
        outgoingGeometry: GlTransitionClipGeometrySpec? = null,
        incomingGeometry: GlTransitionClipGeometrySpec? = null,
        transitionName: String = "Fade"
    ): Composition {
        val transition = VideoTransition(
            leftClipId = outgoing.id,
            rightClipId = incoming.id,
            durationMs = requestedDurationMs,
            glTransitionName = transitionName
        )
        val plan = requireNotNull(
            GlTransitionExportPlanner.plan(outgoing, incoming, transition)
        ) {
            "GL transition requires adjacent clips with valid source ranges and playback speeds"
        }

        fun clippedItem(clip: VideoClip, startMs: Long, durationMs: Long): MediaItem =
            MediaItem.Builder()
                .setUri(Uri.parse(clip.sourceUri))
                .setClippingConfiguration(
                    MediaItem.ClippingConfiguration.Builder()
                        .setStartPositionMs(startMs)
                        .setEndPositionMs(startMs + durationMs)
                        .build()
                )
                .build()

        return build(
            outgoing = clippedItem(
                outgoing, plan.outgoingSourceStartMs, plan.outgoingSourceDurationMs
            ),
            incoming = clippedItem(
                incoming, plan.incomingSourceStartMs, plan.incomingSourceDurationMs
            ),
            outputWidth = outputWidth,
            outputHeight = outputHeight,
            transitionDurationUs = plan.durationMs * 1_000L,
            outgoingSpeed = plan.outgoingSpeed,
            incomingSpeed = plan.incomingSpeed,
            targetFps = targetFps,
            mappedEffects = mappedEffects,
            outgoingClipId = outgoing.id,
            incomingClipId = incoming.id,
            outgoingGeometry = outgoingGeometry,
            incomingGeometry = incomingGeometry,
            transitionName = transitionName
        )
    }
}

/**
 * Packs two same-sized compositor inputs side-by-side into a 2:1 frame.
 *
 * Input 0 = outgoing (left); input 1 = incoming (right). This class is scoped
 * to the isolated two-input proof-of-concept above.
 */
@UnstableApi
private class GlTransitionPackedFrameCompositorSettings(
    private val frameWidth: Int,
    private val frameHeight: Int
) : VideoCompositorSettings {

    override fun getOutputSize(inputSizes: List<Size>): Size {
        require(inputSizes.size == 2) {
            "A GL Fade transition requires exactly two video inputs"
        }
        require(inputSizes.all { it.width == frameWidth && it.height == frameHeight }) {
            "GL Fade inputs must be normalized to ${frameWidth}x${frameHeight}"
        }
        return Size(frameWidth * 2, frameHeight)
    }

    override fun getOverlaySettings(
        inputId: Int,
        presentationTimeUs: Long
    ): OverlaySettings {
        val anchorX = when (inputId) {
            0 -> -0.5f
            1 -> 0.5f
            else -> return StaticOverlaySettings.Builder()
                .setAlphaScale(0f)
                .build()
        }

        return StaticOverlaySettings.Builder()
            .setAlphaScale(1f)
            // Each normalized input already has frameWidth x frameHeight,
            // while the packed compositor output is 2 * frameWidth x frameHeight.
            // A 1:1 overlay scale therefore occupies exactly one half of the
            // packed canvas. Scaling X by 0.5 here would squeeze the video again.
            .setScale(1f, 1f)
            .setBackgroundFrameAnchor(anchorX, 0f)
            .setOverlayFrameAnchor(0f, 0f)
            .build()
    }
}
