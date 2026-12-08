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

    fun transcribe(
        context: Context,
        uri: Uri,
        onProgress: (stage: String, percent: Int) -> Unit
    ): List<Word> {
        check(isModelReady(context)) { "Model Whisper belum tersedia. Unduh atau impor cadangan model terlebih dahulu." }
        onProgress("AUTO CAPTION", 0)
        val samples = AutoCaptionAudioInput.read16kMono(context, uri)
        require(samples.isNotEmpty()) { "Audio kosong atau tidak dapat dibaca." }
        onProgress("AUTO CAPTION", 8)
        val dir = modelDir(context)
        val recognizer = OfflineRecognizer(
            config = OfflineRecognizerConfig(
                modelConfig = OfflineModelConfig(
                    whisper = OfflineWhisperModelConfig(
                        encoder = File(dir, "encoder.int8.onnx").absolutePath,
                        decoder = File(dir, "decoder.int8.onnx").absolutePath,
                        language = "id",
                        task = "transcribe",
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
            onProgress("AUTO CAPTION", 15)
            recognizer.decode(stream)
            onProgress("AUTO CAPTION", 92)
            val result = recognizer.getResult(stream)
            val durationSec = samples.size / 16_000f
            val words = groupWords(result.tokens, result.timestamps, result.durations, durationSec)
            onProgress("AUTO CAPTION", 100)

            // Tahap kedua terpisah dan terlihat di progress: pemindaian energi
            // audio untuk memeriksa serta mengoreksi onset kata setelah jeda.
            val alignedWords = refineStartsAfterSilence(samples, words) { percent ->
                onProgress("ENERGI AUDIO SCANNING", percent)
            }
            onProgress("ENERGI AUDIO SCANNING", 100)
            return alignedWords
        } finally {
            recognizer.release()
        }
    }

    /**
     * Memindai energi audio 10 ms per frame, lalu mencocokkan awal kata dengan
     * onset suara nyata. Progress 0-55% adalah pemindaian energi; 55-100%
     * adalah pemeriksaan timestamp kata.
     */
    /**
     * Membagi audio menjadi wilayah suara dan jeda berdasarkan energi RMS 10 ms.
     * Setiap jeda disimpan dengan awal, akhir, dan durasi aslinya. Timestamp kata
     * hanya dikoreksi jika Whisper menempatkannya di dalam jeda sebelum onset suara.
     * Koreksi dilakukan per kata, bukan menggeser satu kelompok kata sekaligus.
     */
    private fun refineStartsAfterSilence(
        samples: FloatArray,
        words: List<Word>,
        onProgress: (Int) -> Unit
    ): List<Word> {
        if (samples.isEmpty() || words.isEmpty()) {
            onProgress(100)
            return words
        }

        val sampleRate = 16_000
        val frameSamples = 160 // 10 ms
        val frameCount = (samples.size + frameSamples - 1) / frameSamples
        val rms = FloatArray(frameCount)
        val reportEvery = maxOf(1, frameCount / 40)
        for (frame in 0 until frameCount) {
            val from = frame * frameSamples
            val to = minOf(samples.size, from + frameSamples)
            var energy = 0.0
            for (i in from until to) {
                val value = samples[i].toDouble()
                energy += value * value
            }
            rms[frame] = kotlin.math.sqrt(energy / (to - from).coerceAtLeast(1)).toFloat()
            if (frame % reportEvery == 0 || frame == frameCount - 1) {
                onProgress(((frame + 1) * 55 / frameCount).coerceIn(1, 55))
            }
        }

        // Ambang adaptif: memperhitungkan noise floor dan puncak energi rekaman.
        val levels = rms.sorted()
        val noiseFloor = levels[(levels.size * 20 / 100).coerceIn(0, levels.lastIndex)]
        val upperLevel = levels[(levels.size * 90 / 100).coerceIn(0, levels.lastIndex)]
        val threshold = maxOf(0.003f, minOf(0.06f, noiseFloor + (upperLevel - noiseFloor).coerceAtLeast(0f) * 0.18f))

        // Tandai frame suara dengan hysteresis sederhana untuk mengurangi putus-sambung.
        val active = BooleanArray(frameCount) { rms[it] >= threshold }
        val rawSpeech = mutableListOf<Pair<Int, Int>>()
        var frame = 0
        while (frame < frameCount) {
            if (!active[frame]) {
                frame++
                continue
            }
            val regionStart = frame
            while (frame < frameCount && active[frame]) frame++
            rawSpeech.add(regionStart to frame)
        }

        // Gabungkan celah sangat pendek (maksimal 80 ms) yang biasanya berasal dari
        // konsonan atau fluktuasi energi, bukan jeda bicara yang nyata.
        val speechRegions = mutableListOf<Pair<Int, Int>>()
        rawSpeech.forEach { region ->
            val previous = speechRegions.lastOrNull()
            if (previous != null && (region.first - previous.second) * 10 <= 80) {
                speechRegions[speechRegions.lastIndex] = previous.first to region.second
            } else {
                speechRegions.add(region)
            }
        }

        // Catat setiap jeda yang terdeteksi secara terpisah beserta durasi aslinya.
        data class SilenceRegion(val startMs: Long, val endMs: Long) {
            val durationMs: Long get() = (endMs - startMs).coerceAtLeast(0L)
        }
        val silenceRegions = mutableListOf<SilenceRegion>()
        var cursorFrame = 0
        speechRegions.forEach { region ->
            if (region.first > cursorFrame) {
                silenceRegions.add(SilenceRegion(cursorFrame * 10L, region.first * 10L))
            }
            cursorFrame = maxOf(cursorFrame, region.second)
        }
        if (cursorFrame < frameCount) {
            silenceRegions.add(SilenceRegion(cursorFrame * 10L, frameCount * 10L))
        }

        val aligned = words.toMutableList()
        val usedSpeechOnsets = mutableSetOf<Int>()
        val wordReportEvery = maxOf(1, words.size / 40)
        words.forEachIndexed { index, original ->
            val containingPause = silenceRegions.firstOrNull {
                original.startMs >= it.startMs && original.startMs < it.endMs &&
                    it.durationMs >= 30L
            }
            if (containingPause != null) {
                val onset = speechRegions.firstOrNull { region ->
                    region.first !in usedSpeechOnsets &&
                        region.first * 10L >= containingPause.endMs &&
                        region.first * 10L - original.startMs <= 2_500L
                }
                if (onset != null) {
                    val onsetFrame = onset.first
                    val correctedStart = onsetFrame * 10L
                    val delta = correctedStart - original.startMs
                    if (delta > 0L) {
                        val audioEnd = samples.size * 1000L / sampleRate
                        val nextStart = words.getOrNull(index + 1)?.startMs
                        val shiftedEnd = (original.endMs + delta).coerceAtMost(audioEnd)
                        val safeEnd = if (nextStart != null && nextStart > correctedStart)
                            minOf(shiftedEnd, nextStart) else shiftedEnd
                        aligned[index] = original.copy(
                            startMs = correctedStart,
                            endMs = safeEnd.coerceAtLeast(correctedStart + 40L).coerceAtMost(audioEnd)
                        )
                        usedSpeechOnsets.add(onsetFrame)
                    }
                }
            }
            if (index % wordReportEvery == 0 || index == words.lastIndex) {
                onProgress((55 + ((index + 1) * 45 / words.size)).coerceIn(56, 100))
            }
        }

        // Pastikan hasil tetap berurutan dan tidak melewati batas audio.
        val audioEnd = samples.size * 1000L / sampleRate
        val ordered = aligned.mapIndexed { index, word ->
            val nextStart = aligned.getOrNull(index + 1)?.startMs
            val safeStart = word.startMs.coerceIn(0L, audioEnd)
            val safeEnd = minOf(word.endMs.coerceAtLeast(safeStart + 40L), audioEnd)
            if (nextStart != null && nextStart > safeStart && safeEnd > nextStart) {
                word.copy(startMs = safeStart, endMs = nextStart)
            } else {
                word.copy(startMs = safeStart, endMs = safeEnd.coerceAtLeast(minOf(audioEnd, safeStart + 40L)))
            }
        }
        onProgress(100)
        return ordered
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
