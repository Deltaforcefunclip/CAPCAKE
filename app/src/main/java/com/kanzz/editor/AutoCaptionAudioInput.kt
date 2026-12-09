package com.kanzz.editor

import android.content.Context
import android.content.ContentResolver
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.sin

/**
 * Membaca WAV PCM 16-bit atau mendekode audio dari container umum (MP4/M4A/MP3,
 * dan format lain yang didukung decoder Android), lalu menghasilkan mono 16 kHz.
 */
internal object AutoCaptionAudioInput {
    fun read16kMono(context: Context, uri: Uri, onProgress: ((Int) -> Unit)? = null): FloatArray {
        val resolver = context.contentResolver
        val prefix = resolver.openInputStream(uri)?.use { input ->
            ByteArray(12).also { buffer ->
                var offset = 0
                while (offset < buffer.size) {
                    val count = input.read(buffer, offset, buffer.size - offset)
                    if (count <= 0) break
                    offset += count
                }
            }
        } ?: error("Tidak bisa membuka file")
        return if (prefix.size >= 12 && String(prefix, 0, 4) == "RIFF" &&
            String(prefix, 8, 4) == "WAVE") {
            decodeWav(resolver, uri, onProgress)
        } else {
            decodeMedia(context, uri, onProgress = onProgress)
        }
    }

    private fun decodeWav(resolver: ContentResolver, uri: Uri, onProgress: ((Int) -> Unit)? = null): FloatArray {
        val bytes = resolver.openInputStream(uri)?.use { it.readBytes() } ?: error("Tidak bisa membuka WAV")
        require(bytes.size >= 44) { "Header WAV tidak lengkap" }
        val b = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        var offset = 12
        var format = 0
        var channels = 0
        var rate = 0
        var bits = 0
        var dataOffset = -1
        var dataSize = 0
        while (offset + 8 <= bytes.size) {
            val size = b.getInt(offset + 4).coerceAtLeast(0)
            val start = offset + 8
            if (start + size > bytes.size) break
            when (String(bytes, offset, 4)) {
                "fmt " -> if (size >= 16) {
                    format = b.getShort(start).toInt() and 0xffff
                    channels = b.getShort(start + 2).toInt() and 0xffff
                    rate = b.getInt(start + 4)
                    bits = b.getShort(start + 14).toInt() and 0xffff
                }
                "data" -> { dataOffset = start; dataSize = size; break }
            }
            offset = start + size + (size and 1)
        }
        require(format == 1 && bits == 16 && channels in 1..8 && rate > 0 && dataOffset >= 0) {
            "WAV harus PCM 16-bit (mono/stereo/multichannel)."
        }
        val frameCount = dataSize / (channels * 2)
        val mono = FloatArray(frameCount)
        for (frame in 0 until frameCount) {
            if ((frame and 0x3fff) == 0) {
                checkDecodeInterrupted()
                if (frameCount > 0) onProgress?.invoke(frame * 100 / frameCount)
            }
            var sum = 0f
            for (channel in 0 until channels) {
                sum += b.getShort(dataOffset + (frame * channels + channel) * 2) / 32768f
            }
            mono[frame] = sum / channels
        }
        onProgress?.invoke(100)
        return resample(mono, rate, 16000)
    }

    fun read16kMonoRange(
        context: Context, uri: Uri, startMs: Long, endMs: Long,
        onProgress: ((Int) -> Unit)? = null
    ): FloatArray {
        require(startMs >= 0L && endMs > startMs) { "Rentang audio tidak valid." }
        val resolver = context.contentResolver
        val prefix = resolver.openInputStream(uri)?.use { stream ->
            ByteArray(12).also { buffer ->
                var offset = 0
                while (offset < buffer.size) {
                    val count = stream.read(buffer, offset, buffer.size - offset)
                    if (count <= 0) break
                    offset += count
                }
            }
        } ?: error("Tidak bisa membuka file")
        if (prefix.size >= 12 && String(prefix, 0, 4) == "RIFF" &&
            String(prefix, 8, 4) == "WAVE") {
            // WAV tetap memakai parser yang sudah teruji; hasilnya dipotong tepat
            // pada rentang sumber yang dipakai klip.
            val all = decodeWav(resolver, uri, onProgress)
            val from = (startMs * 16L).coerceIn(0L, all.size.toLong()).toInt()
            val to = (endMs * 16L).coerceIn(from.toLong(), all.size.toLong()).toInt()
            require(to > from) { "Rentang WAV tidak memiliki sampel audio." }
            return all.copyOfRange(from, to)
        }
        return decodeMedia(context, uri, startMs, endMs, onProgress)
    }

    private fun decodeMedia(
        context: Context, uri: Uri, rangeStartMs: Long? = null, rangeEndMs: Long? = null,
        onProgress: ((Int) -> Unit)? = null
    ): FloatArray {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            extractor.setDataSource(context, uri, null)
            var track = -1
            var format: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val candidate = extractor.getTrackFormat(i)
                val mime = candidate.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("audio/")) { track = i; format = candidate; break }
            }
            require(track >= 0 && format != null) { "File tidak memiliki track audio yang didukung." }
            extractor.selectTrack(track)
            val rangeStartUs = rangeStartMs?.times(1000L)
            val rangeEndUs = rangeEndMs?.times(1000L)
            if (rangeStartUs != null) {
                extractor.seekTo(rangeStartUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            }
            val mime = format.getString(MediaFormat.KEY_MIME)!!
            codec = MediaCodec.createDecoderByType(mime)
            codec.configure(format, null, null, 0)
            codec.start()

            val pcm = ByteArrayOutputStream()
            val info = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false
            var sampleRate = if (format.containsKey(MediaFormat.KEY_SAMPLE_RATE)) format.getInteger(MediaFormat.KEY_SAMPLE_RATE) else 0
            var channels = if (format.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) format.getInteger(MediaFormat.KEY_CHANNEL_COUNT) else 0
            var pcmEncoding = 2
            var firstOutputPtsUs: Long? = null
            var lastOutputPtsUs = Long.MIN_VALUE
            var idleLoops = 0
            val durationUs = if (format.containsKey(MediaFormat.KEY_DURATION))
                format.getLong(MediaFormat.KEY_DURATION).coerceAtLeast(1L) else 0L
            var lastReportedProgress = -1

            while (!outputDone) {
                checkDecodeInterrupted()
                if (!inputDone) {
                    val inputIndex = codec.dequeueInputBuffer(if (onProgress != null) 500 else 10000)
                    if (inputIndex >= 0) {
                        val inputBuffer = codec.getInputBuffer(inputIndex)!!
                        val sampleTimeUs = extractor.sampleTime
                        val size = if (rangeEndUs != null && sampleTimeUs >= rangeEndUs) -1
                            else extractor.readSampleData(inputBuffer, 0)
                        if (size < 0) {
                            codec.queueInputBuffer(inputIndex, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            codec.queueInputBuffer(inputIndex, 0, size, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }

                when (val outputIndex = codec.dequeueOutputBuffer(info, if (onProgress != null) 500 else 10000)) {
                    MediaCodec.INFO_TRY_AGAIN_LATER -> {
                        idleLoops++
                        if (inputDone && idleLoops > 100) error("Decoder audio berhenti sebelum selesai.")
                    }
                    MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val out = codec.outputFormat
                        if (out.containsKey(MediaFormat.KEY_SAMPLE_RATE)) sampleRate = out.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        if (out.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) channels = out.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                        if (out.containsKey(MediaFormat.KEY_PCM_ENCODING)) pcmEncoding = out.getInteger(MediaFormat.KEY_PCM_ENCODING)
                    }
                    else -> if (outputIndex >= 0) {
                        idleLoops = 0
                        if (info.size > 0) {
                            val buffer = codec.getOutputBuffer(outputIndex)!!
                            buffer.position(info.offset)
                            buffer.limit(info.offset + info.size)
                            val chunk = ByteArray(info.size)
                            buffer.get(chunk)

                            // Tempatkan setiap blok PCM berdasarkan presentation timestamp.
                            // Sebelumnya blok hanya ditempel berurutan, sehingga celah PTS
                            // dari decoder (mis. priming/packet gap) hilang dan seluruh kata
                            // setelahnya dapat bergeser dari posisi audio aslinya.
                            val bytesPerSample = when (pcmEncoding) {
                                4 -> 4 // PCM float
                                3 -> 1 // PCM 8-bit
                                else -> 2 // PCM 16-bit
                            }
                            val frameSize = channels * bytesPerSample
                            if (frameSize > 0) {
                                val alignedSize = chunk.size - (chunk.size % frameSize)
                                val chunkFrames = alignedSize / frameSize
                                if (chunkFrames > 0) {
                                    val pts = info.presentationTimeUs
                                    if (onProgress != null && durationUs > 0L) {
                                        val progress = ((pts.coerceAtLeast(0L) * 100L) / durationUs).toInt().coerceIn(0, 99)
                                        if (progress != lastReportedProgress) {
                                            lastReportedProgress = progress
                                            onProgress(progress)
                                        }
                                    }
                                    val basePts = firstOutputPtsUs
                                    val canUsePts = basePts == null || pts > lastOutputPtsUs
                                    if (basePts == null) firstOutputPtsUs = pts

                                    val currentFrames = pcm.size() / frameSize
                                    val targetFrame = if (rangeStartUs != null) {
                                        ((pts - rangeStartUs) * sampleRate.toLong()) / 1_000_000L
                                    } else if (canUsePts) {
                                        (((pts - (firstOutputPtsUs ?: pts)).coerceAtLeast(0L) *
                                            sampleRate.toLong()) / 1_000_000L)
                                    } else currentFrames.toLong()

                                    val framesNow = pcm.size() / frameSize
                                    // Buang sampel sebelum batas awal rentang dan overlap PTS,
                                    // lalu tulis hanya bagian yang masih berada di dalam rentang.
                                    val chunkOffset = maxOf(
                                        (framesNow.toLong() - targetFrame).coerceAtLeast(0L),
                                        (-targetFrame).coerceAtLeast(0L)
                                    ).coerceAtMost(chunkFrames.toLong()).toInt()
                                    val writeStartFrame = targetFrame + chunkOffset
                                    if (writeStartFrame > framesNow) {
                                        val gapFrames = (writeStartFrame - framesNow)
                                            .coerceAtMost(sampleRate.toLong() * 30L).toInt()
                                        if (gapFrames > 0) pcm.write(ByteArray(gapFrames * frameSize))
                                    }
                                    val startByte = chunkOffset * frameSize
                                    var writeBytes = (alignedSize - startByte).coerceAtLeast(0)
                                    if (rangeEndUs != null) {
                                        val maxFrames = ((rangeEndUs - rangeStartUs!!) *
                                            sampleRate.toLong() / 1_000_000L).coerceAtLeast(0L)
                                        val remainingFrames = (maxFrames - writeStartFrame).coerceAtLeast(0L).toInt()
                                        writeBytes = minOf(writeBytes, remainingFrames * frameSize)
                                    }
                                    if (writeBytes > 0) pcm.write(chunk, startByte, writeBytes)
                                    if (canUsePts) lastOutputPtsUs = pts
                                }
                            }
                        }
                        outputDone = (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                        codec.releaseOutputBuffer(outputIndex, false)
                    }
                }
            }
            require(sampleRate > 0 && channels in 1..8 && pcm.size() > 0) {
                "Decoder tidak menghasilkan PCM audio yang valid."
            }
            onProgress?.invoke(100)
            return pcmToMono16k(pcm.toByteArray(), channels, sampleRate, pcmEncoding)
        } finally {
            try { codec?.stop() } catch (_: Exception) {}
            try { codec?.release() } catch (_: Exception) {}
            extractor.release()
        }
    }

    private fun pcmToMono16k(bytes: ByteArray, channels: Int, rate: Int, encoding: Int): FloatArray {
        val bytesPerSample = when (encoding) {
            4 -> 4 // AudioFormat.ENCODING_PCM_FLOAT
            3 -> 1 // AudioFormat.ENCODING_PCM_8BIT
            else -> 2 // PCM 16-bit
        }
        val frameSize = channels * bytesPerSample
        val frames = bytes.size / frameSize
        require(frames > 0) { "Data PCM kosong." }
        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val mono = FloatArray(frames)
        for (frame in 0 until frames) {
            if ((frame and 0x3fff) == 0) checkDecodeInterrupted()
            var sum = 0f
            for (channel in 0 until channels) {
                val position = frame * frameSize + channel * bytesPerSample
                val value = when (encoding) {
                    4 -> buffer.getFloat(position).coerceIn(-1f, 1f)
                    3 -> ((bytes[position].toInt() and 0xff) - 128) / 128f
                    else -> buffer.getShort(position).toInt() / 32768f
                }
                sum += value
            }
            mono[frame] = sum / channels
        }
        return resample(mono, rate, 16000)
    }

    private fun checkDecodeInterrupted() {
        if (Thread.currentThread().isInterrupted) throw InterruptedException("Dekode audio dibatalkan.")
    }

    private fun resample(input: FloatArray, sourceRate: Int, targetRate: Int): FloatArray {
        require(input.isNotEmpty()) { "Audio kosong." }
        require(sourceRate > 0) { "Sample rate audio tidak valid." }
        if (sourceRate == targetRate) return input

        // Windowed-sinc low-pass resampling prevents high-frequency audio from
        // folding into the speech band when common 44.1/48 kHz audio is reduced
        // to Whisper's 16 kHz input rate.
        val outputSize = (input.size.toLong() * targetRate / sourceRate).coerceAtLeast(1).toInt()
        val cutoff = minOf(1.0, targetRate.toDouble() / sourceRate) * 0.94
        val radius = 12
        return FloatArray(outputSize) { index ->
            if ((index and 0x3fff) == 0) checkDecodeInterrupted()
            val sourcePosition = index.toDouble() * sourceRate / targetRate
            val center = floor(sourcePosition).toInt()
            var weighted = 0.0
            var weightSum = 0.0
            for (tap in (center - radius + 1)..(center + radius)) {
                val distance = sourcePosition - tap
                val normalizedDistance = distance / radius
                if (kotlin.math.abs(normalizedDistance) >= 1.0) continue
                val window = 0.5 * (1.0 + cos(PI * normalizedDistance))
                val scaledDistance = cutoff * distance
                val sinc = if (kotlin.math.abs(scaledDistance) < 1e-9) {
                    1.0
                } else {
                    sin(PI * scaledDistance) / (PI * scaledDistance)
                }
                val weight = cutoff * sinc * window
                val sample = input[tap.coerceIn(0, input.lastIndex)].toDouble()
                weighted += sample * weight
                weightSum += weight
            }
            if (kotlin.math.abs(weightSum) < 1e-9) 0f else (weighted / weightSum).toFloat()
        }
    }
}
