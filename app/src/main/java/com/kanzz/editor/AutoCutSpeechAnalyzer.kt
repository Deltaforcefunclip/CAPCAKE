package com.kanzz.editor

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import org.tensorflow.lite.Interpreter
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Offline-after-first-download human-speech detector based on the YAMNet AudioSet classifier.
 * Singing/music labels are deliberately excluded from the speech class set.
 */
internal object AutoCutSpeechAnalyzer {
    data class Segment(val startMs: Long, val endMs: Long)

    private const val SAMPLE_RATE = 16_000
    private const val WINDOW_SAMPLES = 15_600
    private const val HOP_SAMPLES = 1_600
    private const val MODEL_SHA256 = "4d8b4a53282dc83ef04e3e7dbc4fbc98082e34e44ed798e16c3a0cdd4c584faf"
    private const val MODEL_URL =
        "https://huggingface.co/litert-community/MediaPipe-AudioClassifier-YAMNet/resolve/main/yamnet.tflite?download=true"
    private const val LABELS_URL =
        "https://huggingface.co/litert-community/MediaPipe-AudioClassifier-YAMNet/resolve/main/yamnet_label_list.txt?download=true"

    fun analyze(
        context: Context,
        uriString: String,
        sensitivity: Int,
        cancelled: AtomicBoolean,
        onProgress: (Int) -> Unit
    ): List<Segment> {
        checkCancelled(cancelled)
        val (modelFile, labelsFile) = ensureModel(context, cancelled) { onProgress(it.coerceIn(0, 12)) }
        checkCancelled(cancelled)
        val labels = labelsFile.readLines(Charsets.UTF_8)
        val speechIndices = labels.mapIndexedNotNull { index, raw ->
            val label = raw.trim().lowercase()
            if ((label.contains("speech") || label.contains("conversation") ||
                    label.contains("narration") || label.contains("monologue") ||
                    label.contains("whispering") || label.contains("talking")) &&
                !label.contains("synthesizer") && !label.contains("singing")
            ) index else null
        }.toIntArray()
        val singingIndices = labels.mapIndexedNotNull { index, raw ->
            if (raw.trim().lowercase().contains("singing")) index else null
        }.toIntArray()
        require(speechIndices.isNotEmpty()) { "Label model suara manusia tidak ditemukan." }

        val interpreter = Interpreter(modelFile, Interpreter.Options().setNumThreads(2))
        try {
            return decodeAndClassify(
                context, Uri.parse(uriString), interpreter, speechIndices, singingIndices,
                sensitivity.coerceIn(0, 100), cancelled
            ) { percent -> onProgress(12 + (percent * 0.88f).toInt()) }
        } finally {
            interpreter.close()
        }
    }

    private fun ensureModel(
        context: Context,
        cancelled: AtomicBoolean,
        onProgress: (Int) -> Unit
    ): Pair<File, File> {
        val directory = File(context.filesDir, "autocut_model").apply { mkdirs() }
        val model = File(directory, "yamnet.tflite")
        val labels = File(directory, "yamnet_label_list.txt")
        if (!model.exists() || sha256(model) != MODEL_SHA256) {
            download(MODEL_URL, File(directory, "yamnet.tflite.part"), cancelled) { onProgress((it * 0.10f).toInt()) }
            val temp = File(directory, "yamnet.tflite.part")
            require(sha256(temp) == MODEL_SHA256) { "Verifikasi model suara gagal. Coba lagi dengan koneksi internet." }
            if (model.exists()) model.delete()
            check(temp.renameTo(model)) { "Tidak dapat menyimpan model deteksi suara." }
        }
        if (!labels.exists() || labels.length() < 1000L) {
            download(LABELS_URL, File(directory, "yamnet_label_list.txt.part"), cancelled) { onProgress(10 + (it * 0.02f).toInt()) }
            val temp = File(directory, "yamnet_label_list.txt.part")
            require(temp.length() > 1000L) { "Daftar label model tidak valid." }
            if (labels.exists()) labels.delete()
            check(temp.renameTo(labels)) { "Tidak dapat menyimpan label model." }
        }
        onProgress(12)
        return model to labels
    }

    private fun download(
        address: String,
        destination: File,
        cancelled: AtomicBoolean,
        onProgress: (Int) -> Unit
    ) {
        destination.parentFile?.mkdirs()
        val connection = (URL(address).openConnection() as HttpURLConnection).apply {
            connectTimeout = 20_000
            readTimeout = 30_000
            instanceFollowRedirects = true
            requestMethod = "GET"
        }
        try {
            connection.connect()
            require(connection.responseCode in 200..299) { "Unduhan model gagal (HTTP ${connection.responseCode})." }
            val total = connection.contentLengthLong
            connection.inputStream.use { input ->
                destination.outputStream().buffered().use { output ->
                    val buffer = ByteArray(32 * 1024)
                    var received = 0L
                    while (true) {
                        checkCancelled(cancelled)
                        val count = input.read(buffer)
                        if (count < 0) break
                        output.write(buffer, 0, count)
                        received += count
                        if (total > 0L) onProgress((received * 100L / total).toInt().coerceIn(0, 100))
                    }
                }
            }
        } catch (error: Exception) {
            destination.delete()
            throw error
        } finally {
            connection.disconnect()
        }
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun decodeAndClassify(
        context: Context,
        uri: Uri,
        interpreter: Interpreter,
        speechIndices: IntArray,
        singingIndices: IntArray,
        sensitivity: Int,
        cancelled: AtomicBoolean,
        onProgress: (Int) -> Unit
    ): List<Segment> {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            extractor.setDataSource(context, uri, null)
            var audioTrack = -1
            var audioFormat: MediaFormat? = null
            for (index in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(index)
                val mime = format.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("audio/")) {
                    audioTrack = index
                    audioFormat = format
                    break
                }
            }
            if (audioTrack < 0 || audioFormat == null) return emptyList()
            val mime = audioFormat.getString(MediaFormat.KEY_MIME)!!
            val sourceRate = audioFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE).coerceAtLeast(8_000)
            val sourceChannels = audioFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceIn(1, 8)
            // Sebagian decoder tidak menyertakan KEY_DURATION pada format audio.
            // Ambil durasi media sebagai fallback agar progress tidak berhenti di 12%.
            val formatDurationUs = if (audioFormat.containsKey(MediaFormat.KEY_DURATION))
                audioFormat.getLong(MediaFormat.KEY_DURATION).coerceAtLeast(0L)
            else 0L
            val metadataDurationMs = if (formatDurationUs <= 0L) {
                val retriever = MediaMetadataRetriever()
                try {
                    retriever.setDataSource(context, uri)
                    retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                        ?.toLongOrNull()?.coerceAtLeast(0L) ?: 0L
                } catch (_: Exception) {
                    0L
                } finally {
                    runCatching { retriever.release() }
                }
            } else 0L
            val durationUs = if (formatDurationUs > 0L) formatDurationUs else metadataDurationMs * 1000L
            extractor.selectTrack(audioTrack)
            codec = MediaCodec.createDecoderByType(mime)
            codec.configure(audioFormat, null, null, 0)
            codec.start()

            val window = FloatArray(WINDOW_SAMPLES)
            val output = Array(1) { FloatArray(521) }
            val intervals = mutableListOf<Segment>()
            val threshold = (0.12f + (100 - sensitivity) * 0.0025f).coerceIn(0.12f, 0.37f)
            var filled = 0
            var windowStartSample = 0L
            var resamplePhase = 0
            var inputEnded = false
            var outputEnded = false
            var lastProgress = -1
            val bufferInfo = MediaCodec.BufferInfo()

            fun classifyWindow() {
                interpreter.run(window, output)
                var score = 0f
                var singingScore = 0f
                for (index in speechIndices) {
                    if (index in output[0].indices) score = max(score, output[0][index])
                }
                for (index in singingIndices) {
                    if (index in output[0].indices) singingScore = max(singingScore, output[0][index])
                }
                // Bila model lebih yakin sedang mendengar nyanyian daripada percakapan,
                // jangan mempertahankan bagian tersebut sebagai dialog.
                // YAMNet classifies a broad 975 ms context. A speech score alone can
                // therefore remain positive while the 100 ms center is actually silent.
                // Gate each center hop by its own short-term RMS to avoid retaining those gaps.
                val centerOffset = (WINDOW_SAMPLES - HOP_SAMPLES) / 2
                var energySum = 0.0
                for (i in centerOffset until centerOffset + HOP_SAMPLES) {
                    val sample = window[i].toDouble()
                    energySum += sample * sample
                }
                val centerRms = sqrt(energySum / HOP_SAMPLES).toFloat()
                if (score >= threshold && score >= singingScore * 1.10f && centerRms >= 0.004f) {
                    val startSample = windowStartSample + centerOffset
                    val start = startSample * 1000L / SAMPLE_RATE
                    val end = (startSample + HOP_SAMPLES) * 1000L / SAMPLE_RATE
                    intervals.add(Segment(start, end))
                }
                windowStartSample += HOP_SAMPLES
                System.arraycopy(window, HOP_SAMPLES, window, 0, WINDOW_SAMPLES - HOP_SAMPLES)
                filled = WINDOW_SAMPLES - HOP_SAMPLES
            }

            fun appendMonoSample(sample: Float) {
                resamplePhase += SAMPLE_RATE
                if (resamplePhase >= sourceRate) {
                    resamplePhase -= sourceRate
                    window[filled++] = sample.coerceIn(-1f, 1f)
                    if (filled == WINDOW_SAMPLES) classifyWindow()
                }
            }

            while (!outputEnded) {
                checkCancelled(cancelled)
                if (!inputEnded) {
                    val inputIndex = codec.dequeueInputBuffer(10_000)
                    if (inputIndex >= 0) {
                        val inputBuffer = codec.getInputBuffer(inputIndex)!!
                        inputBuffer.clear()
                        val size = extractor.readSampleData(inputBuffer, 0)
                        if (size < 0) {
                            codec.queueInputBuffer(inputIndex, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputEnded = true
                        } else {
                            codec.queueInputBuffer(inputIndex, 0, size, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }

                when (val outputIndex = codec.dequeueOutputBuffer(bufferInfo, 10_000)) {
                    MediaCodec.INFO_TRY_AGAIN_LATER -> Unit
                    MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> Unit
                    else -> if (outputIndex >= 0) {
                        if (bufferInfo.size > 0) {
                            val buffer = codec.getOutputBuffer(outputIndex)
                            if (buffer != null) {
                                buffer.position(bufferInfo.offset)
                                buffer.limit(bufferInfo.offset + bufferInfo.size)
                                buffer.order(ByteOrder.LITTLE_ENDIAN)
                                val pcmEncoding = runCatching {
                                    codec.outputFormat.getInteger(MediaFormat.KEY_PCM_ENCODING)
                                }.getOrDefault(AudioFormat.ENCODING_PCM_16BIT)
                                val bytesPerSample = if (pcmEncoding == AudioFormat.ENCODING_PCM_FLOAT) 4 else 2
                                val frameBytes = bytesPerSample * sourceChannels
                                while (buffer.remaining() >= frameBytes) {
                                    var mono = 0f
                                    repeat(sourceChannels) {
                                        mono += if (pcmEncoding == AudioFormat.ENCODING_PCM_FLOAT) {
                                            buffer.getFloat()
                                        } else {
                                            buffer.getShort() / 32768f
                                        }
                                    }
                                    appendMonoSample(mono / sourceChannels)
                                }
                            }
                        }
                        val ptsMs = bufferInfo.presentationTimeUs.coerceAtLeast(0L) / 1000L
                        if (durationUs > 0L) {
                            // Gunakan timestamp output; bila decoder mengembalikan PTS nol,
                            // gunakan posisi extractor sebagai sumber progress cadangan.
                            val progressTimeMs = if (ptsMs > 0L) ptsMs
                                else (extractor.sampleTime.coerceAtLeast(0L) / 1000L)
                            val progress = (progressTimeMs * 100L /
                                (durationUs / 1000L).coerceAtLeast(1L)).toInt().coerceIn(0, 99)
                            if (progress > lastProgress) {
                                lastProgress = progress
                                onProgress(progress)
                            }
                        }
                        if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) outputEnded = true
                        codec.releaseOutputBuffer(outputIndex, false)
                    }
                }
            }

            if (filled > HOP_SAMPLES) {
                for (i in filled until WINDOW_SAMPLES) window[i] = 0f
                classifyWindow()
            }
            onProgress(100)
            return mergeIntervals(intervals)
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching { extractor.release() }
        }
    }

    private fun mergeIntervals(input: List<Segment>): List<Segment> {
        if (input.isEmpty()) return emptyList()
        val sorted = input.sortedBy { it.startMs }
        val merged = mutableListOf<Segment>()
        var current = sorted.first()
        for (next in sorted.drop(1)) {
            if (next.startMs <= current.endMs + 120L) {
                current = Segment(current.startMs, max(current.endMs, next.endMs))
            } else {
                merged.add(current)
                current = next
            }
        }
        merged.add(current)
        return merged
    }

    private fun checkCancelled(cancelled: AtomicBoolean) {
        if (cancelled.get() || Thread.currentThread().isInterrupted) {
            throw InterruptedException("Auto Cut dibatalkan.")
        }
    }
}
