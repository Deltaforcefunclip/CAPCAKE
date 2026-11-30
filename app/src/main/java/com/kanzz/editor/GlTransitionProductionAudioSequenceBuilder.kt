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
 *
 * This builder intentionally does not add gaps: the planner guarantees that
 * every source-backed audio part exactly adjoins the next one.
 */
@UnstableApi
object GlTransitionProductionAudioSequenceBuilder {

    fun build(
        parts: List<GlTransitionProductionAudioPart>
    ): EditedMediaItemSequence? {
        if (parts.isEmpty()) return null
        if (parts.first().outputStartMs != 0L ||
            parts.zipWithNext().any { (left, right) ->
                left.outputEndMs != right.outputStartMs
            } ||
            parts.any {
                it.sourceStartMs < 0L ||
                    it.sourceDurationMs <= 0L ||
                    it.sourceStartMs > Long.MAX_VALUE - it.sourceDurationMs ||
                    it.speed !in 0.25f..4f ||
                    !it.speed.isFinite() ||
                    !it.volume.isFinite() ||
                    it.outputEndMs <= it.outputStartMs
            }
        ) return null

        return try {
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
                    if (abs(part.volume - 1f) > 0.001f) {
                        val mixer = ChannelMixingAudioProcessor()
                        for (channelCount in 1..6) {
                            mixer.putChannelMixingMatrix(
                                ChannelMixingMatrix.createForConstantPower(
                                    channelCount,
                                    channelCount
                                ).scaleBy(part.volume.coerceIn(0f, 2f))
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
            sequence.build()
        } catch (_: Exception) {
            null
        }
    }
}
