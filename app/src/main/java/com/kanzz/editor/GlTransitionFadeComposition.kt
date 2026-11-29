package com.kanzz.editor

import androidx.media3.common.C
import android.net.Uri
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
        incomingSpeed: Float = 1f
    ): Composition {
        require(outputWidth >= 2 && outputHeight >= 2 &&
            outputWidth <= Int.MAX_VALUE / 2
        ) {
            "Transition output dimensions are outside the supported range"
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
        fun normalizeToTransitionFrame() = Effects(
            emptyList(),
            listOf(
                Presentation.createForWidthAndHeight(
                    outputWidth,
                    outputHeight,
                    Presentation.LAYOUT_SCALE_TO_FIT
                )
            )
        )

        val outgoingItem = EditedMediaItem.Builder(outgoing)
            .setRemoveAudio(true)
            .setSpeed(speedProvider(outgoingSpeed))
            .setEffects(normalizeToTransitionFrame())
            .build()
        val incomingItem = EditedMediaItem.Builder(incoming)
            .setRemoveAudio(true)
            .setSpeed(speedProvider(incomingSpeed))
            .setEffects(normalizeToTransitionFrame())
            .build()

        val outgoingSequence = EditedMediaItemSequence.Builder(
            setOf(C.TRACK_TYPE_VIDEO)
        ).addItem(outgoingItem).build()
        val incomingSequence = EditedMediaItemSequence.Builder(
            setOf(C.TRACK_TYPE_VIDEO)
        ).addItem(incomingItem).build()

        return Composition.Builder(listOf(outgoingSequence, incomingSequence))
            .setVideoCompositorSettings(
                GlTransitionPackedFrameCompositorSettings(outputWidth, outputHeight)
            )
            .setEffects(
                Effects(
                    emptyList(),
                    listOf(GlTransitionFadeEffect(0L, transitionDurationUs))
                )
            )
            .build()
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
        requestedDurationMs: Long
    ): Composition {
        require(incoming.timelineStartMs == outgoing.timelineEndMs) {
            "GL transition clips must be adjacent on the main track"
        }
        require(requestedDurationMs > 0L) {
            "Requested GL transition duration must be positive"
        }
        require(outgoing.sourceUri.isNotBlank() && incoming.sourceUri.isNotBlank()) {
            "Both transition clips must have a valid source URI"
        }
        require(
            outgoing.durationMs > 0L && incoming.durationMs > 0L &&
                outgoing.sourceStartMs >= 0L && incoming.sourceStartMs >= 0L &&
                outgoing.sourceDurationMs > 0L && incoming.sourceDurationMs > 0L &&
                outgoing.sourceStartMs <= outgoing.sourceDurationMs - outgoing.durationMs &&
                incoming.sourceStartMs <= incoming.sourceDurationMs - incoming.durationMs
        ) {
            "Transition clips must have valid source ranges within their media duration"
        }
        require(outgoing.speed.isFinite() && incoming.speed.isFinite()) {
            "Transition clip speeds must be finite"
        }
        val durationMs = requestedDurationMs
            .coerceAtMost(outgoing.timelineDurationMs)
            .coerceAtMost(incoming.timelineDurationMs)

        val outgoingSpeed = outgoing.speed.coerceIn(0.25f, 4f)
        val incomingSpeed = incoming.speed.coerceIn(0.25f, 4f)
        val outgoingSourceDurationMs = (durationMs * outgoingSpeed)
            .toLong().coerceIn(1L, outgoing.durationMs)
        val incomingSourceDurationMs = (durationMs * incomingSpeed)
            .toLong().coerceIn(1L, incoming.durationMs)

        val outgoingSourceStartMs = (
            outgoing.sourceStartMs + outgoing.durationMs - outgoingSourceDurationMs
        ).coerceAtLeast(outgoing.sourceStartMs)
        val incomingSourceStartMs = incoming.sourceStartMs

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
            outgoing = clippedItem(outgoing, outgoingSourceStartMs, outgoingSourceDurationMs),
            incoming = clippedItem(incoming, incomingSourceStartMs, incomingSourceDurationMs),
            outputWidth = outputWidth,
            outputHeight = outputHeight,
            transitionDurationUs = durationMs * 1_000L,
            outgoingSpeed = outgoingSpeed,
            incomingSpeed = incomingSpeed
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
