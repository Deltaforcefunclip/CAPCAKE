package com.kanzz.editor

import android.content.Context
import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Persistent user-owned sound references and lightweight envelope matching.
 * Assets live outside project folders and therefore survive project deletion.
 */
internal object AudioEffectReferenceLibrary {
    data class Asset(val id: String, val name: String, val file: File)

    private fun directory(context: Context) =
        File(context.filesDir, "audio_effect_assets").apply { mkdirs() }

    fun list(context: Context): List<Asset> {
        val dir = directory(context)
        val metadata = File(dir, "assets.json")
        val rows = runCatching { JSONArray(metadata.readText()) }.getOrNull() ?: JSONArray()
        val result = mutableListOf<Asset>()
        for (i in 0 until rows.length()) {
            val row = rows.optJSONObject(i) ?: continue
            val file = File(dir, row.optString("file"))
            if (file.isFile && file.length() > 0L) {
                result.add(Asset(row.optString("id"), row.optString("name"), file))
            }
        }
        return result
    }

    fun addFromUri(context: Context, uri: Uri, displayName: String): Asset {
        val dir = directory(context)
        val id = UUID.randomUUID().toString()
        val extension = displayName.substringAfterLast('.', "m4a")
            .lowercase().filter { it.isLetterOrDigit() }.take(8).ifBlank { "m4a" }
        val file = File(dir, "$id.$extension")
        context.contentResolver.openInputStream(uri)?.use { input ->
            file.outputStream().buffered().use { output -> input.copyTo(output) }
        } ?: error("File audio tidak dapat dibuka.")
        require(file.length() > 0L) { "File audio kosong." }
        val name = displayName.substringBeforeLast('.', displayName).ifBlank { "AUDIO EFFECT" }
        val assets = list(context).toMutableList()
        assets.add(Asset(id, name, file))
        save(context, assets)
        return assets.last()
    }

    fun rename(context: Context, id: String, name: String) {
        val assets = list(context).map { if (it.id == id) it.copy(name = name.trim()) else it }
        save(context, assets)
    }

    @Synchronized
    fun delete(context: Context, id: String) {
        val dir = directory(context)
        val metadata = File(dir, "assets.json")
        val rows = runCatching { JSONArray(metadata.readText()) }.getOrNull() ?: JSONArray()
        val retained = JSONArray()
        for (i in 0 until rows.length()) {
            val row = rows.optJSONObject(i) ?: continue
            if (row.optString("id") == id) {
                val fileName = row.optString("file")
                if (fileName.isNotBlank()) {
                    // Hapus file fisik terlebih dahulu; metadata tetap dibersihkan
                    // meskipun file sudah hilang atau gagal dihapus.
                    File(dir, fileName).delete()
                }
            } else {
                retained.put(row)
            }
        }
        val temp = File(dir, "assets.json.tmp")
        temp.writeText(retained.toString())
        if (!temp.renameTo(metadata)) {
            metadata.writeText(retained.toString())
            temp.delete()
        }
    }

    private fun save(context: Context, assets: List<Asset>) {
        val rows = JSONArray()
        assets.forEach { asset ->
            rows.put(JSONObject().put("id", asset.id).put("name", asset.name)
                .put("file", asset.file.name))
        }
        File(directory(context), "assets.json").writeText(rows.toString())
    }
}

internal object AudioEffectReferenceMatcher {
    data class Match(val startMs: Long, val endMs: Long, val assetName: String, val confidence: Float)

    private const val RATE = 16_000
    private const val FFT_SIZE = 512
    private const val WINDOW_SIZE = 400
    private const val HOP_SIZE = 320
    private const val MEL_BANDS = 32

    private data class Features(val vectors: Array<FloatArray>, val rms: FloatArray)
    private data class MelFilter(val firstBin: Int, val weights: DoubleArray)
    private data class SegmentData(
        val mean: Float, val norm: Double, val indices: IntArray,
        val coarse: FloatArray, val coarseMean: Float, val coarseNorm: Double
    )
    private val referenceFeatureCache = java.util.concurrent.ConcurrentHashMap<String, Features>()

    /**
     * Frequency-time fingerprint matching. Normalized log-Mel bands distinguish sounds
     * with similar loudness envelopes but different spectral signatures.
     */
    private val waveformReferenceCache = java.util.concurrent.ConcurrentHashMap<String, FloatArray>()

    /**
     * Exact-source matching: normalized waveform cross-correlation.
     * Coarse search samples the waveform sparsely, then refines promising
     * candidates at full 16 kHz resolution. Local normalization tolerates
     * gain changes between the reference export and gameplay decode.
     */
    fun findMatches(
        context: Context,
        sourceUri: String,
        references: List<AudioEffectReferenceLibrary.Asset>,
        sensitivity: Int,
        cancelled: java.util.concurrent.atomic.AtomicBoolean,
        rangeStartMs: Long = 0L,
        rangeEndMs: Long? = null,
        onProgress: (Int) -> Unit
    ): List<Match> {
        require(references.isNotEmpty()) { "Pilih minimal satu audio referensi." }
        onProgress(1)
        val source = if (rangeEndMs != null) {
            AutoCaptionAudioInput.read16kMonoRange(
                context, Uri.parse(sourceUri), rangeStartMs, rangeEndMs
            ) { p ->
                checkCancelled(cancelled)
                onProgress(1 + p * 14 / 100)
            }
        } else {
            AutoCaptionAudioInput.read16kMono(context, Uri.parse(sourceUri)) { p ->
                checkCancelled(cancelled)
                onProgress(1 + p * 14 / 100)
            }
        }
        checkCancelled(cancelled)
        onProgress(15)

        val output = mutableListOf<Match>()
        references.forEachIndexed { index, reference ->
            checkCancelled(cancelled)
            val base = 15 + index * 84 / references.size
            val span = 84 / references.size
            val key = reference.file.absolutePath + ":" + reference.file.length() + ":" + reference.file.lastModified()
            val pattern = waveformReferenceCache[key] ?: run {
                val decoded = AutoCaptionAudioInput.read16kMono(
                    context, Uri.fromFile(reference.file)
                ) { p ->
                    checkCancelled(cancelled)
                    onProgress(base + p * 8 / 100)
                }
                waveformReferenceCache[key] = decoded
                decoded
            }

            if (pattern.size >= RATE / 5 && source.size >= pattern.size) {
                // Kill yang sama dapat bercampur dengan suara gameplay berbeda.
                // Cocokkan beberapa segmen dan toleransi satu segmen yang tertutup.
                val segmentCount = if (pattern.size >= RATE * 3 / 5) 4 else 3
                val segmentLength = pattern.size / segmentCount
                val segments = (0 until segmentCount).map { segment ->
                    val offset = segment * segmentLength
                    val length = if (segment == segmentCount - 1) {
                        pattern.size - offset
                    } else segmentLength
                    val values = FloatArray(length) { pattern[offset + it] }
                    val mean = values.average().toFloat()
                    var energy = 0.0
                    for (v in values) {
                        val d = v - mean
                        energy += d * d
                    }
                    val norm = kotlin.math.sqrt(energy).coerceAtLeast(1e-9)
                    val indices = IntArray((length + 7) / 8) { it * 8 }
                    val coarse = FloatArray(indices.size) { values[indices[it]] }
                    val coarseMean = coarse.average().toFloat()
                    var coarseEnergy = 0.0
                    for (v in coarse) {
                        val d = v - coarseMean
                        coarseEnergy += d * d
                    }
                    Triple(
                        offset,
                        values,
                        SegmentData(
                            mean, norm, indices, coarse, coarseMean,
                            kotlin.math.sqrt(coarseEnergy).coerceAtLeast(1e-9)
                        )
                    )
                }

                val searchStep = 80 // 5 ms coarse scan
                val lastPosition = source.size - pattern.size

                fun scoreAt(at: Int, coarse: Boolean): Float {
                    val scores = FloatArray(segments.size)
                    for (segmentIndex in segments.indices) {
                        val (offset, values, data) = segments[segmentIndex]
                        if (coarse) {
                            var dot = 0.0
                            var sourceSum = 0.0
                            var sourceSquare = 0.0
                            for (i in data.indices.indices) {
                                val v = source[at + offset + data.indices[i]].toDouble()
                                dot += v * data.coarse[i]
                                sourceSum += v
                                sourceSquare += v * v
                            }
                            val count = data.indices.size.toDouble()
                            val variance = (sourceSquare - sourceSum * sourceSum / count).coerceAtLeast(1e-12)
                            val covariance = dot - sourceSum * data.coarseMean
                            scores[segmentIndex] = (covariance /
                                (data.coarseNorm * kotlin.math.sqrt(variance))).toFloat()
                        } else {
                            var dot = 0.0
                            var sourceSum = 0.0
                            var sourceSquare = 0.0
                            for (i in values.indices) {
                                val v = source[at + offset + i].toDouble()
                                dot += v * values[i]
                                sourceSum += v
                                sourceSquare += v * v
                            }
                            val count = values.size.toDouble()
                            val variance = (sourceSquare - sourceSum * sourceSum / count).coerceAtLeast(1e-12)
                            val covariance = dot - sourceSum * data.mean
                            scores[segmentIndex] = (covariance /
                                (data.norm * kotlin.math.sqrt(variance))).toFloat()
                        }
                    }
                    scores.sort()
                    // Ambil mayoritas segmen terbaik; satu segmen boleh terkontaminasi.
                    val accepted = maxOf(2, scores.size - 1)
                    var total = 0f
                    for (i in scores.size - accepted until scores.size) total += scores[i]
                    return total / accepted
                }

                val threshold = (0.88f - sensitivity.coerceIn(0, 100) * 0.0012f)
                    .coerceIn(0.72f, 0.88f)
                val coarseThreshold = maxOf(0.56f, threshold - 0.14f)
                var position = 0
                var lastProgress = -1
                val found = mutableListOf<Match>()
                while (position <= lastPosition) {
                    if ((position and 4095) == 0) checkCancelled(cancelled)
                    val pct = if (lastPosition == 0) 100 else position * 100 / lastPosition
                    if (pct / 2 != lastProgress) {
                        lastProgress = pct / 2
                        onProgress(base + span * 8 / 100 + pct * span * 92 / 100 / 100)
                    }
                    if (scoreAt(position, true) >= coarseThreshold) {
                        var bestAt = position
                        var bestScore = -1f
                        var candidate = maxOf(0, position - searchStep)
                        val to = minOf(lastPosition, position + searchStep)
                        while (candidate <= to) {
                            if ((candidate and 4095) == 0) checkCancelled(cancelled)
                            val refined = scoreAt(candidate, false)
                            if (refined > bestScore) {
                                bestScore = refined
                                bestAt = candidate
                            }
                            candidate += 8 // 0.5 ms refinement
                        }
                        if (bestScore >= threshold) {
                            val startMs = rangeStartMs + bestAt * 1000L / RATE
                            val endMs = startMs + pattern.size * 1000L / RATE
                            found.add(Match(startMs, endMs, reference.name, bestScore))
                            position = bestAt + maxOf(searchStep, pattern.size / 3)
                        } else {
                            position += searchStep
                        }
                    } else {
                        position += searchStep
                    }
                }
                output.addAll(found)
            }
            onProgress(15 + (index + 1) * 84 / references.size)
        }
        onProgress(100)
        return output.sortedBy { it.startMs }
    }

    private fun extractFeatures(
        samples: FloatArray,
        cancelled: java.util.concurrent.atomic.AtomicBoolean,
        onProgress: (Int) -> Unit
    ): Features {
        if (samples.size < WINDOW_SIZE) return Features(emptyArray(), FloatArray(0))
        val window = FloatArray(WINDOW_SIZE) { i ->
            (0.5 - 0.5 * kotlin.math.cos(2.0 * Math.PI * i / (WINDOW_SIZE - 1))).toFloat()
        }
        // Filter bank disimpan sebagai rentang bin aktif. Bin di luar segitiga Mel
        // tidak dihitung lagi pada setiap frame (penghematan besar untuk rekaman panjang).
        val filters = buildMelFilters()
        val count = 1 + (samples.size - WINDOW_SIZE) / HOP_SIZE
        val vectors = Array(count) { FloatArray(MEL_BANDS) }
        val rms = FloatArray(count)
        val real = DoubleArray(FFT_SIZE)
        val imag = DoubleArray(FFT_SIZE)

        for (frame in 0 until count) {
            if ((frame and 15) == 0) checkCancelled(cancelled)
            val offset = frame * HOP_SIZE
            var energy = 0.0
            java.util.Arrays.fill(real, 0.0)
            java.util.Arrays.fill(imag, 0.0)
            for (i in 0 until WINDOW_SIZE) {
                val value = samples[offset + i].toDouble()
                energy += value * value
                real[i] = value * window[i]
            }
            rms[frame] = kotlin.math.sqrt(energy / WINDOW_SIZE).toFloat()
            fft(real, imag)
            val vector = vectors[frame]
            var mean = 0.0
            for (band in 0 until MEL_BANDS) {
                val filter = filters[band]
                var sum = 0.0
                for (index in filter.weights.indices) {
                    val bin = filter.firstBin + index
                    val magnitudePower = real[bin] * real[bin] + imag[bin] * imag[bin]
                    sum += magnitudePower * filter.weights[index]
                }
                vector[band] = kotlin.math.ln(1.0 + sum * 1000.0).toFloat()
                mean += vector[band]
            }
            mean /= MEL_BANDS
            var normSquared = 0.0
            for (band in 0 until MEL_BANDS) {
                vector[band] = (vector[band] - mean.toFloat())
                normSquared += vector[band] * vector[band]
            }
            val norm = kotlin.math.sqrt(normSquared).coerceAtLeast(1e-8)
            for (band in 0 until MEL_BANDS) vector[band] = (vector[band] / norm).toFloat()
            // Laporkan kemajuan tiap ~1%, bukan hanya 5% sekali. Pengguna bisa
            // melihat ekstraksi tetap bergerak pada rekaman gameplay yang panjang.
            if (frame % maxOf(1, count / 100) == 0) onProgress(frame * 100 / count)
        }
        onProgress(100)
        return Features(vectors, rms)
    }

    private fun buildMelFilters(): Array<MelFilter> {
        fun hzToMel(hz: Double) = 2595.0 * kotlin.math.ln(1.0 + hz / 700.0) / kotlin.math.ln(10.0)
        fun melToHz(mel: Double) = 700.0 * (Math.pow(10.0, mel / 2595.0) - 1.0)
        val low = hzToMel(80.0)
        val high = hzToMel(RATE / 2.0)
        val points = DoubleArray(MEL_BANDS + 2) {
            melToHz(low + (high - low) * it / (MEL_BANDS + 1))
        }
        return Array(MEL_BANDS) { band ->
            val first = (points[band] * FFT_SIZE / RATE).toInt().coerceIn(0, FFT_SIZE / 2)
            val last = kotlin.math.ceil(points[band + 2] * FFT_SIZE / RATE)
                .toInt().coerceIn(first + 1, FFT_SIZE / 2 + 1)
            val weights = DoubleArray(last - first) { index ->
                val hz = (first + index) * RATE.toDouble() / FFT_SIZE
                when {
                    hz < points[band] || hz > points[band + 2] -> 0.0
                    hz <= points[band + 1] -> (hz - points[band]) /
                        (points[band + 1] - points[band]).coerceAtLeast(1e-9)
                    else -> (points[band + 2] - hz) /
                        (points[band + 2] - points[band + 1]).coerceAtLeast(1e-9)
                }.coerceAtLeast(0.0)
            }
            MelFilter(first, weights)
        }
    }

    private fun fft(real: DoubleArray, imag: DoubleArray) {
        val n = real.size
        var j = 0
        for (i in 1 until n) {
            var bit = n shr 1
            while ((j and bit) != 0) { j = j xor bit; bit = bit shr 1 }
            j = j xor bit
            if (i < j) {
                val r = real[i]; real[i] = real[j]; real[j] = r
                val im = imag[i]; imag[i] = imag[j]; imag[j] = im
            }
        }
        var length = 2
        while (length <= n) {
            val angle = -2.0 * Math.PI / length
            val wrStep = kotlin.math.cos(angle)
            val wiStep = kotlin.math.sin(angle)
            var start = 0
            while (start < n) {
                var wr = 1.0
                var wi = 0.0
                for (k in 0 until length / 2) {
                    val even = start + k
                    val odd = even + length / 2
                    val oddR = real[odd] * wr - imag[odd] * wi
                    val oddI = real[odd] * wi + imag[odd] * wr
                    real[odd] = real[even] - oddR
                    imag[odd] = imag[even] - oddI
                    real[even] += oddR
                    imag[even] += oddI
                    val nextWr = wr * wrStep - wi * wiStep
                    wi = wr * wiStep + wi * wrStep
                    wr = nextWr
                }
                start += length
            }
            length = length shl 1
        }
    }

    private fun checkCancelled(cancelled: java.util.concurrent.atomic.AtomicBoolean) {
        if (cancelled.get() || Thread.currentThread().isInterrupted) {
            throw InterruptedException("Pemindaian audio effect dibatalkan.")
        }
    }
}
