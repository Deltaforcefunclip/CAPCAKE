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

    fun delete(context: Context, id: String) {
        val assets = list(context)
        assets.firstOrNull { it.id == id }?.file?.delete()
        save(context, assets.filterNot { it.id == id })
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
    private val referenceFeatureCache = java.util.concurrent.ConcurrentHashMap<String, Features>()

    /**
     * Frequency-time fingerprint matching. Normalized log-Mel bands distinguish sounds
     * with similar loudness envelopes but different spectral signatures.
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
        val samples = if (rangeEndMs != null) {
            AutoCaptionAudioInput.read16kMonoRange(
                context, Uri.parse(sourceUri), rangeStartMs, rangeEndMs
            ) { p ->
            checkCancelled(cancelled)
                onProgress(1 + p * 15 / 100)
            }
        } else {
            AutoCaptionAudioInput.read16kMono(context, Uri.parse(sourceUri)) { p ->
                checkCancelled(cancelled)
                onProgress(1 + p * 15 / 100)
            }
        }
        checkCancelled(cancelled)
        onProgress(16)
        val source = extractFeatures(samples, cancelled) { onProgress(16 + it * 24 / 100) }
        checkCancelled(cancelled)
        onProgress(40)

        val output = mutableListOf<Match>()
        references.forEachIndexed { index, reference ->
            checkCancelled(cancelled)
            val base = 40 + index * 58 / references.size
            val referenceSpan = 58 / references.size
            onProgress(base)
            val cacheKey = reference.file.absolutePath + ":" + reference.file.length() + ":" + reference.file.lastModified()
            val pattern = referenceFeatureCache[cacheKey] ?: run {
                val refSamples = AutoCaptionAudioInput.read16kMono(context, Uri.fromFile(reference.file)) { p ->
                    checkCancelled(cancelled)
                    onProgress(base + p * 6 / 100 / references.size)
                }
                checkCancelled(cancelled)
                extractFeatures(refSamples, cancelled) {
                    onProgress(base + 6 / references.size + it * 4 / 100 / references.size)
                }.also { referenceFeatureCache[cacheKey] = it }
            }
            if (pattern.vectors.size >= 8 && source.vectors.size >= pattern.vectors.size) {
                val maxRms = pattern.rms.maxOrNull() ?: 0f
                val active = pattern.rms.indices.filter {
                    pattern.rms[it] >= maxOf(0.00035f, maxRms * 0.075f)
                }
                if (active.size >= 6) {
                    val threshold = (0.91f - sensitivity.coerceIn(0, 100) * 0.0022f)
                        .coerceIn(0.67f, 0.91f)
                    val lastPosition = source.vectors.size - pattern.vectors.size
                    val found = mutableListOf<Match>()
                    fun scoreAt(candidate: Int): Float {
                        var dot = 0.0
                        var compared = 0
                        for (frame in active) {
                            val sourceIndex = candidate + frame
                            if (source.rms[sourceIndex] < 0.00025f) continue
                            val a = pattern.vectors[frame]
                            val b = source.vectors[sourceIndex]
                            for (band in 0 until MEL_BANDS) dot += a[band] * b[band]
                            compared++
                        }
                        return if (compared < active.size * 0.55f) -1f
                            else (dot / (compared * MEL_BANDS)).toFloat()
                    }
                    // Tahap kasar melompati 3 dari 4 posisi. Kandidat yang lolos
                    // diperiksa ulang pada posisi tetangga agar presisi waktu tetap terjaga.
                    var position = 0
                    var lastProgress = -1
                    while (position <= lastPosition) {
                        if ((position and 15) == 0) checkCancelled(cancelled)
                        val pct = if (lastPosition == 0) 100 else position * 100 / lastPosition
                        if (pct / 2 != lastProgress) {
                            lastProgress = pct / 2
                            onProgress(base + referenceSpan * 10 / 100 + pct * referenceSpan * 90 / 100 / 100)
                        }
                        val coarseScore = scoreAt(position)
                        if (coarseScore >= threshold) {
                            var bestPosition = position
                            var bestScore = coarseScore
                            val from = maxOf(0, position - 3)
                            val to = minOf(lastPosition, position + 3)
                            for (candidate in from..to) {
                                if ((candidate and 15) == 0) checkCancelled(cancelled)
                                val score = scoreAt(candidate)
                                if (score > bestScore) {
                                    bestScore = score
                                    bestPosition = candidate
                                }
                            }
                            if (bestScore >= threshold) {
                                val start = rangeStartMs + bestPosition * HOP_SIZE * 1000L / RATE
                                val end = rangeStartMs +
                                    (bestPosition + pattern.vectors.size) * HOP_SIZE * 1000L / RATE
                                found.add(Match(start, end, reference.name, bestScore))
                                position = bestPosition + maxOf(2, pattern.vectors.size / 2)
                            } else position += 4
                        } else position += 4
                    }
                    output.addAll(found)
                }
            }
            onProgress(40 + (index + 1) * 58 / references.size)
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
