package com.kanzz.editor

import android.content.Context
import android.net.Uri
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineWhisperModelConfig
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import kotlin.math.min

/**
 * Whisper-small multilingual engine. Model stays outside the APK in app-private storage.
 * The model ZIP format is intentionally compatible with AUTO-CAPTION-TEST backups.
 */
internal object AutoCaptionEngine {
    data class Word(val text: String, val startMs: Long, val endMs: Long)

    private val modelFiles = listOf("encoder.int8.onnx", "decoder.int8.onnx", "tokens.txt")
    private const val BASE_URL =
        "https://huggingface.co/parismitaglobalsolutions/indicconformer-sherpa-onnx/resolve/main/whisper-multilingual-swift"

    private fun modelDir(context: Context) =
        File(context.filesDir, "models/whisper-multilingual-swift").apply { mkdirs() }

    fun isModelReady(context: Context): Boolean =
        modelFiles.all { File(modelDir(context), it).let { file -> file.isFile && file.length() > 0L } }

    fun downloadModel(context: Context, onProgress: (Int) -> Unit) {
        val dir = modelDir(context)
        modelFiles.forEachIndexed { index, name ->
            val target = File(dir, name)
            if (target.isFile && target.length() > 0L) return@forEachIndexed
            val temp = File(dir, "$name.part")
            val connection = (URL("$BASE_URL/$name").openConnection() as HttpURLConnection).apply {
                connectTimeout = 20_000
                readTimeout = 60_000
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", "CUPCAKE-AUTO-CAPTION")
            }
            try {
                connection.connect()
                check(connection.responseCode in 200..299) {
                    "Unduhan model gagal (HTTP ${connection.responseCode}, $name)"
                }
                val total = connection.contentLengthLong
                connection.inputStream.use { input ->
                    temp.outputStream().buffered().use { output ->
                        val buffer = ByteArray(256 * 1024)
                        var received = 0L
                        while (true) {
                            val count = input.read(buffer)
                            if (count < 0) break
                            output.write(buffer, 0, count)
                            received += count
                            if (total > 0L) {
                                val percent = ((index + received.toDouble() / total) / modelFiles.size * 100).toInt()
                                onProgress(percent.coerceIn(0, 100))
                            }
                        }
                    }
                }
                check(temp.length() > 0L) { "File model kosong: $name" }
                if (target.exists()) target.delete()
                check(temp.renameTo(target)) { "Gagal menyimpan file model: $name" }
            } catch (error: Exception) {
                temp.delete()
                throw error
            } finally {
                connection.disconnect()
            }
        }
        onProgress(100)
    }

    fun importBackup(context: Context, uri: Uri) {
        val dir = modelDir(context)
        val staging = File(dir, "import_staging").apply { deleteRecursively(); mkdirs() }
        try {
            context.contentResolver.openInputStream(uri).use { input ->
                requireNotNull(input) { "File ZIP tidak dapat dibuka." }
                ZipInputStream(input).use { zip ->
                    while (true) {
                        val entry = zip.nextEntry ?: break
                        if (!entry.isDirectory && entry.name in modelFiles) {
                            File(staging, entry.name).outputStream().use { output -> zip.copyTo(output) }
                        }
                        zip.closeEntry()
                    }
                }
            }
            modelFiles.forEach { name ->
                val staged = File(staging, name)
                check(staged.isFile && staged.length() > 0L) { "Cadangan model tidak lengkap: $name" }
            }
            modelFiles.forEach { name ->
                val staged = File(staging, name)
                val target = File(dir, name)
                val temp = File(dir, "$name.import")
                staged.copyTo(temp, overwrite = true)
                if (target.exists()) target.delete()
                check(temp.renameTo(target)) { "Gagal memasang file model: $name" }
            }
        } finally {
            staging.deleteRecursively()
        }
    }

    fun exportBackup(context: Context, uri: Uri) {
        check(isModelReady(context)) { "Model belum lengkap." }
        val output = context.contentResolver.openOutputStream(uri)
            ?: error("Lokasi penyimpanan tidak dapat dibuka.")
        ZipOutputStream(output).use { zip ->
            zip.setLevel(1)
            modelFiles.forEach { name ->
                val file = File(modelDir(context), name)
                zip.putNextEntry(ZipEntry(name))
                file.inputStream().use { it.copyTo(zip) }
                zip.closeEntry()
            }
        }
    }

    fun transcribe(context: Context, uri: Uri, onProgress: (Int) -> Unit): List<Word> {
        check(isModelReady(context)) { "Model Whisper belum tersedia. Unduh atau impor cadangan model terlebih dahulu." }
        onProgress(5)
        val samples = AutoCaptionAudioInput.read16kMono(context, uri)
        require(samples.isNotEmpty()) { "Audio kosong atau tidak dapat dibaca." }
        onProgress(20)
        val dir = modelDir(context)
        val recognizer = OfflineRecognizer(
            config = OfflineRecognizerConfig(
                modelConfig = OfflineModelConfig(
                    whisper = OfflineWhisperModelConfig(
                        encoder = File(dir, "encoder.int8.onnx").absolutePath,
                        decoder = File(dir, "decoder.int8.onnx").absolutePath,
                        language = "id",
                        task = "transcribe",
                        // 300 tail frames are recommended for multilingual Whisper exports.
                        // Keep token timestamps enabled for the existing per-word timeline.
                        tailPaddings = 300,
                        enableTokenTimestamps = true
                    ),
                    tokens = File(dir, "tokens.txt").absolutePath,
                    numThreads = 4,
                    provider = "cpu",
                    modelType = "whisper"
                )
            )
        )
        try {
            val stream = recognizer.createStream()
            stream.acceptWaveform(samples, 16_000)
            onProgress(35)
            recognizer.decode(stream)
            onProgress(90)
            val result = recognizer.getResult(stream)
            val durationSec = samples.size / 16_000f
            val words = groupWords(result.tokens, result.timestamps, result.durations, durationSec)
            // Whisper timestamps can occasionally point to the beginning of a silence
            // instead of the audible word onset. Refine only timestamps that are
            // demonstrably inside a sustained low-energy region. This shared engine
            // correction applies equally to caption versions 1, 2, and 3.
            val alignedWords = refineStartsAfterSilence(samples, words)
            onProgress(100)
            return alignedWords
        } finally {
            recognizer.release()
        }
    }

    /**
     * Koreksi timestamp setelah jeda dengan menjadikan onset audio sebagai acuan.
     *
     * Whisper kadang menaruh beberapa kata berturut-turut di dalam jeda yang sama.
     * Karena itu pencarian onset tidak boleh berhenti pada timestamp kata berikutnya.
     * Jika onset ditemukan setelah beberapa timestamp yang masih berada di area hening,
     * seluruh kata yang timestamp-nya mendahului onset digeser dengan offset yang sama.
     * Jarak relatif antarkata tetap dipertahankan.
     */
    private fun refineStartsAfterSilence(
        samples: FloatArray,
        words: List<Word>
    ): List<Word> {
        if (samples.isEmpty() || words.isEmpty()) return words

        val sampleRate = 16_000
        val frameSamples = 160 // 10 ms
        val frameCount = (samples.size + frameSamples - 1) / frameSamples
        val rms = FloatArray(frameCount) { frame ->
            val from = frame * frameSamples
            val to = minOf(samples.size, from + frameSamples)
            var energy = 0.0
            for (i in from until to) {
                val value = samples[i].toDouble()
                energy += value * value
            }
            kotlin.math.sqrt(energy / (to - from).coerceAtLeast(1)).toFloat()
        }

        val aligned = words.toMutableList()
        var index = 0
        while (index < aligned.size) {
            val word = aligned[index]
            val startFrame = (word.startMs / 10L).toInt().coerceIn(0, rms.lastIndex)

            // Analisis sampai 2,5 detik ke depan. Jangan membatasi pencarian pada
            // timestamp kata berikutnya karena timestamp berikutnya bisa sama-sama
            // salah dan masih berada di dalam jeda yang sama.
            val searchEnd = minOf(rms.lastIndex, startFrame + 250)
            if (searchEnd - startFrame < 5) {
                index++
                continue
            }

            val localLevels = (startFrame..searchEnd).map { rms[it] }.sorted()
            val localPeak = localLevels[
                (localLevels.size * 90 / 100).coerceIn(0, localLevels.lastIndex)
            ]
            val localThreshold = maxOf(0.003f, minOf(0.06f, localPeak * 0.12f))

            // Koreksi hanya jika titik awal prediksi memang berada dalam hening.
            // Tiga dari empat frame harus berada di bawah ambang.
            val probeEnd = minOf(rms.size, startFrame + 4)
            val beginsInSilence = probeEnd - startFrame == 4 &&
                (startFrame until probeEnd).count { rms[it] < localThreshold } >= 3 &&
                localPeak >= localThreshold * 2.5f
            if (!beginsInSilence) {
                index++
                continue
            }

            // Cari onset nyata: tiga frame aktif berurutan (30 ms), agar satu
            // letupan/noise singkat tidak dianggap sebagai awal ucapan.
            var detectedFrame = -1
            var frame = startFrame + 1
            while (frame + 2 <= searchEnd) {
                if (rms[frame] >= localThreshold &&
                    rms[frame + 1] >= localThreshold &&
                    rms[frame + 2] >= localThreshold
                ) {
                    detectedFrame = frame
                    break
                }
                frame++
            }

            if (detectedFrame < 0) {
                index++
                continue
            }

            val detectedStartMs = detectedFrame * 10L
            val deltaMs = detectedStartMs - word.startMs
            if (deltaMs <= 0L) {
                index++
                continue
            }

            // Semua kata yang timestamp-nya masih mendahului onset berada pada
            // bagian jeda yang sama. Geser bersama-sama agar urutan dan jarak
            // relatif antarkata tidak rusak.
            var shiftedUntil = index
            while (shiftedUntil < aligned.size &&
                aligned[shiftedUntil].startMs < detectedStartMs
            ) {
                val current = aligned[shiftedUntil]
                val newStart = current.startMs + deltaMs
                val newEnd = maxOf(current.endMs + deltaMs, newStart + 40L)
                    .coerceAtMost(samples.size * 1000L / sampleRate)
                aligned[shiftedUntil] = current.copy(
                    startMs = newStart,
                    endMs = maxOf(newStart + 40L, newEnd)
                )
                shiftedUntil++
            }
            index = maxOf(index + 1, shiftedUntil)
        }

        return aligned
    }

    private fun groupWords(
        tokens: Array<String>,
        timestamps: FloatArray,
        durations: FloatArray,
        audioDurationSec: Float
    ): List<Word> {
        data class Part(var text: String, val start: Float, var measuredEnd: Float)
        val grouped = mutableListOf<Part>()

        tokens.forEachIndexed { index, raw ->
            val normalized = raw.replace("▁", " ").replace("Ġ", " ").replace("Ċ", " ")
            val startsWord = normalized.firstOrNull()?.isWhitespace() == true
            val piece = normalized.trim()
            if (piece.isEmpty()) return@forEachIndexed

            val start = (timestamps.getOrNull(index) ?: 0f).coerceIn(0f, audioDurationSec)
            val duration = durations.getOrNull(index) ?: 0f
            val end = (start + duration).coerceIn(start, audioDurationSec)
            val punctuationOnly = piece.all { !it.isLetterOrDigit() }
            if (punctuationOnly) {
                if (piece.all { it == '-' || it == '–' || it == '—' }) return@forEachIndexed
                if (grouped.isNotEmpty()) grouped.last().text += piece
                return@forEachIndexed
            }
            val clean = piece.trimEnd('-', '–', '—')
            if (clean.isEmpty()) return@forEachIndexed
            if (grouped.isEmpty() || startsWord) grouped.add(Part(clean, start, end))
            else {
                grouped.last().text += clean
                grouped.last().measuredEnd = maxOf(grouped.last().measuredEnd, end)
            }
        }

        return grouped.mapIndexedNotNull { index, word ->
            val start = word.start.coerceIn(0f, audioDurationSec)
            val nextStart = grouped.getOrNull(index + 1)?.start
            // Jangan otomatis memperpanjang akhir kata sampai awal kata berikutnya.
            // Itu menghapus informasi jeda: timestamp akhir kata sebelumnya akan
            // selalu menempel pada start kata berikutnya, sehingga pemisah jeda
            // panjang di pembentukan kelompok caption tidak pernah terdeteksi.
            val naturalEnd = when {
                nextStart != null && word.measuredEnd > start + 0.02f ->
                    min(word.measuredEnd, nextStart)
                nextStart != null -> nextStart
                word.measuredEnd > start -> word.measuredEnd
                else -> start + 0.30f
            }
            val end = min(naturalEnd, min(start + 0.85f, audioDurationSec))
                .coerceAtLeast(min(audioDurationSec, start + 0.04f))
            if (word.text.isBlank() || end <= start) null
            else Word(word.text, (start * 1000f).toLong(), (end * 1000f).toLong())
        }
    }
}
