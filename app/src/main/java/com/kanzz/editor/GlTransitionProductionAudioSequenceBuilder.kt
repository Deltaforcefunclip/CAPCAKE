package com.kanzz.editor

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.ChannelMixingAudioProcessor
import androidx.media3.common.audio.ChannelMixingMatrix
import androidx.media3.common.util.UnstableApi
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.Effects
import androidx.media3.common.audio.SpeedProvider
import kotlin.math.abs

/**
 * Converts the validated GL production audio plan into one continuous,
 * audio-only Media3 sequence. The caller must omit this sequence when project
 * audio is muted and must remove embedded audio from every GL video sequence.
 */
@UnstableApi
object GlTransitionProductionAudioSequenceBuilder {

    /**
     * Pure plan validation kept separate from Android/Media3 object creation so
     * local JVM tests can cover all rejection rules without Android framework stubs.
     */
    internal fun isValidPlan(
        parts: List<GlTransitionProductionAudioPart>
    ): Boolean {
        if (parts.isEmpty() || parts.first().outputStartMs != 0L) return false
        if (parts.zipWithNext().any { (left, right) ->
                left.outputEndMs != right.outputStartMs
            }
        ) return false

        return parts.all { part ->
            part.sourceStartMs >= 0L &&
                part.sourceDurationMs > 0L &&
                part.sourceStartMs <= Long.MAX_VALUE - part.sourceDurationMs &&
                part.speed.isFinite() &&
                part.speed in 0.25f..4f &&
                part.volume.isFinite() &&
                part.outputStartMs >= 0L &&
                part.outputEndMs > part.outputStartMs
        }
    }

    fun build(
        parts: List<GlTransitionProductionAudioPart>,
        trailingGapMs: Long = 0L,
        masterVolume: Float = 1f
    ): EditedMediaItemSequence? {
        if (trailingGapMs < 0L) return null
        if (!isValidPlan(parts)) return null

        val sequence = EditedMediaItemSequence.Builder(setOf(C.TRACK_TYPE_AUDIO))
        parts.forEach { part ->
            val sourceEndMs = part.sourceStartMs + part.sourceDurationMs
            val mediaItem = MediaItem.Builder()
                .setUri(Uri.parse(part.clip.sourceUri))
                .setClippingConfiguration(
                    MediaItem.ClippingConfiguration.Builder()
                        .setStartPositionMs(part.sourceStartMs)
                        .setEndPositionMs(sourceEndMs)
                        .build()
                )
                .build()

            val audioProcessors = buildList<AudioProcessor> {
                val effectiveVolume = (part.volume * masterVolume.coerceIn(0f, 2f))
                    .coerceIn(0f, 4f)
                if (abs(effectiveVolume - 1f) > 0.001f) {
                    val mixer = ChannelMixingAudioProcessor()
                    for (channelCount in 1..6) {
                        mixer.putChannelMixingMatrix(
                            ChannelMixingMatrix.createForConstantPower(
                                channelCount,
                                channelCount
                            ).scaleBy(effectiveVolume)
                        )
                    }
                    add(mixer)
                }
            }

            val editedItem = EditedMediaItem.Builder(mediaItem)
                .setRemoveVideo(true)
                .setSpeed(object : SpeedProvider {
                    override fun getSpeed(timeUs: Long): Float = part.speed

                    override fun getNextSpeedChangeTimeUs(timeUs: Long): Long =
                        C.TIME_UNSET
                })
                .setEffects(Effects(audioProcessors, emptyList()))
                .build()
            sequence.addItem(editedItem)
        }
        if (trailingGapMs > 0L) sequence.addGap(trailingGapMs * 1000L)
        return sequence.build()
    }
}
