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
    private data class Landmark(val hash: Int, val frame: Int)
    private data class Peak(val bin: Int, val strength: Float)
    private data class ReferenceFingerprint(val landmarks: List<Landmark>, val durationMs: Long)
    private val landmarkReferenceCache = java.util.concurrent.ConcurrentHashMap<String, ReferenceFingerprint>()

    private const val LANDMARK_FFT = 1024
    private const val LANDMARK_HOP = 256
    private const val LANDMARK_PEAKS = 5

    /**
     * Shazam-style spectral landmark matching. Prominent spectral peaks are paired
     * across nearby frames; hash-offset voting tolerates unrelated game audio,
     * gain changes and partial masking far better than waveform correlation.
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
            ) { p -> checkCancelled(cancelled); onProgress(1 + p * 14 / 100) }
        } else {
            AutoCaptionAudioInput.read16kMono(
                context, Uri.parse(sourceUri)
            ) { p -> checkCancelled(cancelled); onProgress(1 + p * 14 / 100) }
        }
        checkCancelled(cancelled)
        onProgress(15)
        if (source.size < LANDMARK_FFT) { onProgress(100); return emptyList() }

        val sourceMarks = createLandmarks(source, cancelled) { p ->
            onProgress(15 + p * 20 / 100)
        }
        checkCancelled(cancelled)
        if (sourceMarks.isEmpty()) { onProgress(100); return emptyList() }

        // Inverted index dibangun sekali untuk seluruh referensi pada rentang video ini.
        val sourceIndex = HashMap<Int, MutableList<Int>>(sourceMarks.size * 2)
        sourceMarks.forEachIndexed { i, mark ->
            if ((i and 4095) == 0) checkCancelled(cancelled)
            sourceIndex.getOrPut(mark.hash) { ArrayList(2) }.add(mark.frame)
        }

        val output = mutableListOf<Match>()
        references.forEachIndexed { index, reference ->
            checkCancelled(cancelled)
            val base = 35 + index * 64 / references.size
            val span = 64 / references.size
            val key = reference.file.absolutePath + ":" + reference.file.length() +
                ":" + reference.file.lastModified()
            val fingerprint = landmarkReferenceCache[key] ?: run {
                val pcm = AutoCaptionAudioInput.read16kMono(
                    context, Uri.fromFile(reference.file)
                ) { p ->
                    checkCancelled(cancelled)
                    onProgress(base + p * 8 / 100)
                }
                val marks = createLandmarks(pcm, cancelled) { p ->
                    onProgress(base + 8 + p * 12 / 100)
                }
                ReferenceFingerprint(marks, pcm.size.toLong() * 1000L / RATE)
                    .also { landmarkReferenceCache[key] = it }
            }
            val refMarks = fingerprint.landmarks

            if (refMarks.size >= 8 && fingerprint.durationMs >= 180L) {
                // Voting pada offset timeline. Bin dua frame (~32 ms) menyerap
                // pergeseran kecil akibat kompresi, resampling dan pencampuran suara.
                val votes = HashMap<Int, Int>(refMarks.size * 2)
                val offsetSums = HashMap<Int, Long>()
                refMarks.forEachIndexed { markIndex, mark ->
                    if ((markIndex and 255) == 0) checkCancelled(cancelled)
                    val hits = sourceIndex[mark.hash] ?: return@forEachIndexed
                    hits.forEach { sourceFrame ->
                        val delta = sourceFrame - mark.frame
                        if (delta >= -2) {
                            val bin = kotlin.math.floor(delta / 2.0 + 0.5).toInt()
                            votes[bin] = (votes[bin] ?: 0) + 1
                            offsetSums[bin] = (offsetSums[bin] ?: 0L) + delta
                        }
                    }
                }

                val threshold = maxOf(
                    4,
                    (refMarks.size * 0.0035f).toInt() -
                        sensitivity.coerceIn(0, 100) / 35
                )
                val candidateBins = votes.keys.sortedByDescending { votes[it] ?: 0 }
                val acceptedOffsets = mutableListOf<Int>()
                val found = mutableListOf<Match>()
                for (bin in candidateBins) {
                    checkCancelled(cancelled)
                    val center = bin * 2
                    // Satu peristiwa menghasilkan beberapa bin tetangga; ambil satu
                    // puncak per cluster, tetapi jangan menekan kemunculan berikutnya.
                    if (acceptedOffsets.any { kotlin.math.abs(it - center) < 10 }) continue
                    var clusterVotes = 0
                    var weightedDelta = 0L
                    var weightedCount = 0
                    for (nearBin in bin - 2..bin + 2) {
                        val count = votes[nearBin] ?: 0
                        if (count > 0) {
                            clusterVotes += count
                            weightedDelta += offsetSums[nearBin] ?: 0L
                            weightedCount += count
                        }
                    }
                    if (clusterVotes < threshold) continue
                    val startFrame = (weightedDelta / weightedCount.coerceAtLeast(1))
                        .toInt().coerceAtLeast(0)
                    val startMs = rangeStartMs +
                        startFrame.toLong() * LANDMARK_HOP * 1000L / RATE
                    val endMs = startMs + fingerprint.durationMs
                    if (endMs <= startMs) continue

                    // Confidence mengukur dukungan fingerprint yang independen.
                    val confidence = (clusterVotes.toFloat() /
                        maxOf(threshold * 3, refMarks.size / 18)).coerceIn(0.5f, 1f)
                    found.add(Match(startMs, endMs, reference.name, confidence))
                    acceptedOffsets.add(center)
                }
                output.addAll(found.sortedBy { it.startMs })
            }
            onProgress(35 + (index + 1) * 64 / references.size)
        }
        onProgress(100)
        return output.sortedBy { it.startMs }
    }

    private fun createLandmarks(
        samples: FloatArray,
        cancelled: java.util.concurrent.atomic.AtomicBoolean,
        onProgress: (Int) -> Unit
    ): List<Landmark> {
        if (samples.size < LANDMARK_FFT) return emptyList()
        val window = FloatArray(LANDMARK_FFT) { i ->
            (0.5 - 0.5 * kotlin.math.cos(2.0 * Math.PI * i / (LANDMARK_FFT - 1))).toFloat()
        }
        val real = DoubleArray(LANDMARK_FFT)
        val imag = DoubleArray(LANDMARK_FFT)
        val frameCount = 1 + (samples.size - LANDMARK_FFT) / LANDMARK_HOP
        val frames = Array(frameCount) { emptyList<Peak>() }
        for (frame in 0 until frameCount) {
            if ((frame and 15) == 0) checkCancelled(cancelled)
            val offset = frame * LANDMARK_HOP
            java.util.Arrays.fill(real, 0.0)
            java.util.Arrays.fill(imag, 0.0)
            var rms = 0.0
            for (i in 0 until LANDMARK_FFT) {
                val value = samples[offset + i].toDouble()
                rms += value * value
                real[i] = value * window[i]
            }
            if (rms / LANDMARK_FFT > 1e-8) {
                fft(real, imag)
                val magnitudes = DoubleArray(LANDMARK_FFT / 2)
                for (bin in 2 until magnitudes.size - 1) {
                    magnitudes[bin] = kotlin.math.ln(1.0 +
                        real[bin] * real[bin] + imag[bin] * imag[bin])
                }
                val peaks = ArrayList<Peak>(LANDMARK_PEAKS)
                val ranked = (3 until magnitudes.size - 2)
                    .filter { bin ->
                        magnitudes[bin] > magnitudes[bin - 1] &&
                            magnitudes[bin] >= magnitudes[bin + 1]
                    }.sortedByDescending { magnitudes[it] }
                for (bin in ranked) {
                    if (peaks.none { kotlin.math.abs(it.bin - bin) < 3 }) {
                        peaks.add(Peak(bin, magnitudes[bin].toFloat()))
                        if (peaks.size == LANDMARK_PEAKS) break
                    }
                }
                frames[frame] = peaks
            }
            if (frame % maxOf(1, frameCount / 100) == 0) {
                onProgress(frame * 100 / frameCount)
            }
        }

        val result = ArrayList<Landmark>(frameCount * 24)
        for (anchorFrame in frames.indices) {
            if ((anchorFrame and 31) == 0) checkCancelled(cancelled)
            val anchors = frames[anchorFrame]
            if (anchors.isEmpty()) continue
            val maxTarget = minOf(frames.lastIndex, anchorFrame + 8)
            for (targetFrame in anchorFrame + 1..maxTarget) {
                val targets = frames[targetFrame]
                if (targets.isEmpty()) continue
                val delta = targetFrame - anchorFrame
                for (anchor in anchors.take(4)) {
                    for (target in targets.take(4)) {
                        // Gabungkan bin frekuensi berdekatan agar fingerprint tetap
                        // cocok saat suara referensi bercampur dengan audio game atau
                        // mengalami pergeseran kecil akibat encoder/resampling.
                        // Pada FFT 1024, dua bin mencakup sekitar 31 Hz.
                        val anchorBand = anchor.bin / 2
                        val targetBand = target.bin / 2
                        val hash = (anchorBand * 73856093) xor
                            (targetBand * 19349663) xor (delta * 83492791)
                        result.add(Landmark(hash, anchorFrame))
                    }
                }
            }
        }
        onProgress(100)
        return result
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
