package com.kanzz.editor

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import java.nio.ByteOrder
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Estimates clip loudness from decoded PCM RMS and constrains gain by peak headroom.
 * This is a practical RMS loudness match, not a standards-certified LUFS meter.
 */
object AudioLoudnessAnalyzer {
    data class Settings(
        val targetRms: Double = 0.14,
        val peakCeiling: Double = 0.89,
        val maxGain: Double = 3.0
    ) {
        fun safe() = copy(
            targetRms = targetRms.coerceIn(0.05, 0.30),
            peakCeiling = peakCeiling.coerceIn(0.70, 0.98),
            maxGain = maxGain.coerceIn(1.0, 5.0)
        )
    }

    fun analyze(context: Context, clip: AudioClip, settings: Settings = Settings()): Float? {
        val config = settings.safe()
        var extractor: MediaExtractor? = null
        var decoder: MediaCodec? = null
        return try {
            extractor = MediaExtractor()
            extractor.setDataSource(context, Uri.parse(clip.filePath), null)
            var track = -1
            var inputFormat: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(i)
                val mime = format.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("audio/")) {
                    track = i
                    inputFormat = format
                    break
                }
            }
            if (track < 0 || inputFormat == null) return null
            extractor.selectTrack(track)

            val startUs = clip.sourceStartMs.coerceAtLeast(0L) * 1000L
            val endUs = startUs + (clip.durationMs.coerceAtLeast(1L) *
                clip.speed.coerceIn(0.25f, 4f) * 1000L).toLong()
            if (startUs > 0L) extractor.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)

            val mime = inputFormat.getString(MediaFormat.KEY_MIME) ?: return null
            decoder = MediaCodec.createDecoderByType(mime)
            decoder.configure(inputFormat, null, null, 0)
            decoder.start()

            var inputDone = false
            var outputDone = false
            var floatPcm = false
            var sampleRate = inputFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE).coerceAtLeast(1)
            var channels = inputFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceAtLeast(1)
            var squareSum = 0.0
            var sampleCount = 0L
            var peak = 0.0
            val info = MediaCodec.BufferInfo()
            var guard = 0
            while (!outputDone && guard++ < 200_000) {
                if (!inputDone) {
                    val inputIndex = decoder.dequeueInputBuffer(10_000)
                    if (inputIndex >= 0) {
                        val input = decoder.getInputBuffer(inputIndex)
                        if (input == null) {
                            decoder.queueInputBuffer(inputIndex, 0, 0, 0L, 0)
                        } else {
                            input.clear()
                            val size = extractor.readSampleData(input, 0)
                            if (size < 0 || extractor.sampleTime >= endUs) {
                                decoder.queueInputBuffer(inputIndex, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                inputDone = true
                            } else {
                                decoder.queueInputBuffer(inputIndex, 0, size, extractor.sampleTime.coerceAtLeast(0L), 0)
                                extractor.advance()
                            }
                        }
                    }
                }
                val outputIndex = decoder.dequeueOutputBuffer(info, 10_000)
                when {
                    outputIndex >= 0 -> {
                        if (info.size > 0) {
                            val output = decoder.getOutputBuffer(outputIndex)
                            if (output != null) {
                                val data = output.duplicate().order(ByteOrder.LITTLE_ENDIAN)
                                val begin = info.offset.coerceAtLeast(0)
                                val finish = (info.offset + info.size).coerceAtMost(data.limit())
                                val bytesPerSample = if (floatPcm) 4 else 2
                                val bytesPerFrame = bytesPerSample * channels
                                val frames = (finish - begin).coerceAtLeast(0) / bytesPerFrame
                                for (frame in 0 until frames) {
                                    val timestamp = info.presentationTimeUs +
                                        frame.toLong() * 1_000_000L / sampleRate
                                    if (timestamp < startUs || timestamp >= endUs) continue
                                    for (channel in 0 until channels) {
                                        val offset = begin + frame * bytesPerFrame + channel * bytesPerSample
                                        val value = if (floatPcm) data.getFloat(offset).toDouble()
                                            else data.getShort(offset).toDouble() / 32768.0
                                        val safe = value.coerceIn(-1.0, 1.0)
                                        squareSum += safe * safe
                                        peak = maxOf(peak, kotlin.math.abs(safe))
                                        sampleCount++
                                    }
                                }
                            }
                        }
                        decoder.releaseOutputBuffer(outputIndex, false)
                        if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) outputDone = true
                    }
                    outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val format = decoder.outputFormat
                        floatPcm = try {
                            format.getInteger(MediaFormat.KEY_PCM_ENCODING) == AudioFormat.ENCODING_PCM_FLOAT
                        } catch (_: Exception) { false }
                        sampleRate = try { format.getInteger(MediaFormat.KEY_SAMPLE_RATE).coerceAtLeast(1) } catch (_: Exception) { sampleRate }
                        channels = try { format.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceAtLeast(1) } catch (_: Exception) { channels }
                    }
                }
            }
            if (sampleCount == 0L || peak <= 0.00001) return null
            val rms = sqrt(squareSum / sampleCount)
            val desired = config.targetRms / rms
            val peakLimited = config.peakCeiling / peak
            min(config.maxGain, min(desired, peakLimited)).coerceIn(0.25, config.maxGain).toFloat()
        } catch (_: Exception) {
            null
        } finally {
            try { decoder?.stop() } catch (_: Exception) {}
            try { decoder?.release() } catch (_: Exception) {}
            try { extractor?.release() } catch (_: Exception) {}
        }
    }
}
