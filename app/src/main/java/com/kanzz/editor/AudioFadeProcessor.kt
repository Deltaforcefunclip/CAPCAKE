package com.kanzz.editor

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToInt

/** Linear audio envelope shared by preview and export. Fade values are timeline milliseconds. */
object AudioFadeEnvelope {
    fun gain(positionMs: Long, durationMs: Long, fadeInMs: Long, fadeOutMs: Long): Float {
        val duration = durationMs.coerceAtLeast(0L)
        if (duration == 0L) return 1f
        val position = positionMs.coerceIn(0L, duration)
        val fadeIn = fadeInMs.coerceIn(0L, duration)
        val fadeOut = fadeOutMs.coerceIn(0L, duration)
        val fadeInGain = if (fadeIn > 0L) (position.toFloat() / fadeIn).coerceIn(0f, 1f) else 1f
        val remaining = duration - position
        val fadeOutGain = if (fadeOut > 0L) (remaining.toFloat() / fadeOut).coerceIn(0f, 1f) else 1f
        return minOf(fadeInGain, fadeOutGain)
    }
}

/** Applies a sample-accurate linear fade to one exported audio clip. */
@androidx.media3.common.util.UnstableApi
class AudioFadeProcessor(
    private val durationMs: Long,
    private val fadeInMs: Long,
    private val fadeOutMs: Long,
    private val speed: Float
) : BaseAudioProcessor() {
    private var processedFrames = 0L

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat =
        inputAudioFormat

    override fun onFlush() {
        processedFrames = 0L
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        if (!inputBuffer.hasRemaining()) return
        val format = inputAudioFormat
        val channels = format.channelCount.coerceAtLeast(1)
        val sampleRate = format.sampleRate.coerceAtLeast(1)
        val output = replaceOutputBuffer(inputBuffer.remaining()).order(ByteOrder.nativeOrder())
        val frameBytes = when (format.encoding) {
            C.ENCODING_PCM_16BIT -> 2
            C.ENCODING_PCM_FLOAT -> 4
            else -> {
                output.put(inputBuffer)
                output.flip()
                return
            }
        }
        val safeSpeed = speed.coerceIn(0.25f, 4f)
        val outputDurationMs = (durationMs / safeSpeed).toLong().coerceAtLeast(1L)
        val outputFadeInMs = (fadeInMs / safeSpeed).toLong()
        val outputFadeOutMs = (fadeOutMs / safeSpeed).toLong()
        while (inputBuffer.remaining() >= frameBytes * channels) {
            val framePositionMs = processedFrames * 1000L / sampleRate
            val gain = AudioFadeEnvelope.gain(
                framePositionMs, outputDurationMs, outputFadeInMs, outputFadeOutMs
            )
            repeat(channels) {
                if (frameBytes == 2) {
                    val sample = inputBuffer.short.toInt()
                    output.putShort((sample * gain).roundToInt().coerceIn(-32768, 32767).toShort())
                } else {
                    output.putFloat((inputBuffer.float * gain).coerceIn(-1f, 1f))
                }
            }
            processedFrames++
        }
        output.flip()
    }
}
