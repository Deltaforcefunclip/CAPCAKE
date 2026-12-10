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
    private const val LANDMARK_FFT = 1024
    private const val LANDMARK_HOP = 256
    private const val LANDMARK_PEAKS = 5
    private const val MIN_LANDMARK_HZ = 900.0
    private const val MAX_LANDMARK_HZ = 7_000.0
    private val MIN_LANDMARK_BIN =
        kotlin.math.ceil(MIN_LANDMARK_HZ * LANDMARK_FFT / RATE).toInt().coerceAtLeast(3)
    private val MAX_LANDMARK_BIN =
        (MAX_LANDMARK_HZ * LANDMARK_FFT / RATE).toInt().coerceAtMost(LANDMARK_FFT / 2 - 2)

    private data class Landmark(val hash: Int, val frame: Int)
    private data class Peak(val bin: Int, val strength: Float)
    private data class TrimmedReference(
        val samples: FloatArray,
        val leadingTrimMs: Long,
        val originalDurationMs: Long
    )
    private data class ReferenceFingerprint(
        val landmarks: List<Landmark>,
        val leadingTrimMs: Long,
        val originalDurationMs: Long
    )
    private data class OffsetVote(val referenceMarkIndex: Int, val delta: Int)

    private val landmarkReferenceCache =
        java.util.concurrent.ConcurrentHashMap<String, ReferenceFingerprint>()

    /**
     * Shazam-style spectral landmark matching. Search is limited to the source
     * ranges actually used by the main timeline clips.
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
        if (source.size < LANDMARK_FFT) {
            onProgress(100)
            return emptyList()
        }

        val sourceMarks = createLandmarks(source, cancelled) { p ->
            onProgress(15 + p * 20 / 100)
        }
        checkCancelled(cancelled)
        if (sourceMarks.isEmpty()) {
            onProgress(100)
            return emptyList()
        }

        // Indeks terbalik dibuat sekali; semua referensi memakai hasil scan sumber yang sama.
        val sourceIndex = HashMap<Int, MutableList<Int>>(sourceMarks.size * 2)
        sourceMarks.forEachIndexed { i, mark ->
            if ((i and 4095) == 0) checkCancelled(cancelled)
            sourceIndex.getOrPut(mark.hash) { ArrayList(2) }.add(mark.frame)
        }

        val output = mutableListOf<Match>()
        val clampedSensitivity = sensitivity.coerceIn(0, 100)
        references.forEachIndexed { index, reference ->
            checkCancelled(cancelled)
            val base = 35 + index * 64 / references.size
            val key = reference.file.absolutePath + ":" + reference.file.length() +
                ":" + reference.file.lastModified()

            val fingerprint = landmarkReferenceCache[key] ?: run {
                val rawPcm = AutoCaptionAudioInput.read16kMono(
                    context, Uri.fromFile(reference.file)
                ) { p ->
                    checkCancelled(cancelled)
                    onProgress(base + p * 8 / 100)
                }
                val trimmed = trimSilence(rawPcm, cancelled)
                val marks = createLandmarks(trimmed.samples, cancelled) { p ->
                    onProgress(base + 8 + p * 12 / 100)
                }
                ReferenceFingerprint(
                    landmarks = marks,
                    leadingTrimMs = trimmed.leadingTrimMs,
                    originalDurationMs = trimmed.originalDurationMs
                ).also { landmarkReferenceCache[key] = it }
            }

            val refMarks = fingerprint.landmarks
            if (refMarks.size >= 8 && fingerprint.originalDurationMs >= 150L) {
                // Set per-cluster menghitung landmark referensi unik, bukan semua tabrakan
                // hash/frame. Ini mengurangi confidence palsu dari suara gameplay berulang.
                val votes = HashMap<Int, MutableList<OffsetVote>>(refMarks.size * 2)
                refMarks.forEachIndexed { markIndex, mark ->
                    if ((markIndex and 255) == 0) checkCancelled(cancelled)
                    val hits = sourceIndex[mark.hash] ?: return@forEachIndexed
                    val seenBinsForMark = HashSet<Int>()
                    hits.forEach { sourceFrame ->
                        val delta = sourceFrame - mark.frame
                        if (delta >= 0) {
                            val bin = kotlin.math.floor(delta / 2.0 + 0.5).toInt()
                            if (seenBinsForMark.add(bin)) {
                                votes.getOrPut(bin) { ArrayList() }
                                    .add(OffsetVote(markIndex, delta))
                            }
                        }
                    }
                }

                // Kandidat harus memiliki landmark yang benar-benar berkumpul pada
                // satu offset. Ambang lebih kuat mencegah tabrakan hash acak dianggap cocok.
                val ratio = 0.025f - (clampedSensitivity / 100f) * 0.015f
                val threshold = maxOf(10, kotlin.math.ceil(refMarks.size * ratio).toInt())
                val candidateBins = votes.keys.sortedByDescending { votes[it]?.size ?: 0 }
                val acceptedOffsets = mutableListOf<Int>()
                val found = mutableListOf<Match>()
                val referenceSpan = (refMarks.maxOfOrNull { it.frame } ?: 0) -
                    (refMarks.minOfOrNull { it.frame } ?: 0)
                val duplicateDistance = maxOf(
                    10,
                    (fingerprint.originalDurationMs * RATE /
                        (LANDMARK_HOP * 1000L) * 0.45f).toInt()
                )

                for (bin in candidateBins) {
                    checkCancelled(cancelled)
                    val centerFrame = bin * 2
                    if (acceptedOffsets.any { abs(it - centerFrame) < duplicateDistance }) continue

                    val uniqueVotes = HashMap<Int, MutableList<Int>>()
                    for (nearBin in (bin - 2)..(bin + 2)) {
                        if (nearBin < 0) continue
                        votes[nearBin]?.forEach { vote ->
                            uniqueVotes.getOrPut(vote.referenceMarkIndex) { ArrayList(2) }
                                .add(vote.delta)
                        }
                    }
                    if (uniqueVotes.size < threshold) continue

                    // Ambil median offset tiap landmark, lalu median global. Jangan
                    // merata-ratakan tabrakan hash dari waktu berbeda karena bisa
                    // menggeser semua deteksi ke satu lokasi yang salah.
                    val perMarkOffsets = uniqueVotes.values.map { offsets ->
                        val sorted = offsets.sorted()
                        sorted[sorted.size / 2]
                    }.sorted()
                    val medianDelta = perMarkOffsets[perMarkOffsets.size / 2]
                    val inlierIndices = uniqueVotes.entries.filter { (_, offsets) ->
                        val sorted = offsets.sorted()
                        abs(sorted[sorted.size / 2] - medianDelta) <= 2
                    }.map { it.key }
                    val matchedLandmarks = inlierIndices.size
                    if (matchedLandmarks < threshold) continue

                    // Landmark yang cocok harus tersebar pada bagian referensi,
                    // bukan hanya menumpuk di satu bunyi pendek yang kebetulan mirip.
                    val matchedFrames = inlierIndices.map { refMarks[it].frame }
                    val matchedSpan = (matchedFrames.maxOrNull() ?: 0) -
                        (matchedFrames.minOrNull() ?: 0)
                    if (referenceSpan > 0 && matchedSpan < (referenceSpan * 0.25f).toInt()) continue

                    val startFrame = medianDelta.coerceAtLeast(0)

                    // Landmark ditemukan pada audio setelah silence awal referensi dibuang.
                    // Kembalikan offset tersebut agar posisi dan durasi memakai referensi asli.
                    val matchedTrimmedStartMs =
                        startFrame.toLong() * LANDMARK_HOP * 1000L / RATE
                    val originalStartMs = (rangeStartMs + matchedTrimmedStartMs -
                        fingerprint.leadingTrimMs).coerceAtLeast(rangeStartMs)
                    val endMs = originalStartMs + fingerprint.originalDurationMs
                    if (endMs <= originalStartMs) continue

                    val coverage = matchedLandmarks.toFloat() / refMarks.size.coerceAtLeast(1)
                    val confidence = (coverage / maxOf(ratio * 2.5f, 0.04f))
                        .coerceIn(0f, 1f)
                    found.add(Match(originalStartMs, endMs, reference.name, confidence))
                    acceptedOffsets.add(startFrame)
                }
                output.addAll(found.sortedBy { it.startMs })
            }
            onProgress(35 + (index + 1) * 64 / references.size)
        }
        onProgress(100)
        return output.sortedBy { it.startMs }
    }

    /**
     * Deteksi silence memakai RMS blok 10 ms, bukan amplitudo satu sampel.
     * Offset awal dan durasi asli disimpan agar pemotongan tidak menggeser hasil.
     */
    private fun trimSilence(
        samples: FloatArray,
        cancelled: java.util.concurrent.atomic.AtomicBoolean
    ): TrimmedReference {
        val originalDurationMs = samples.size.toLong() * 1000L / RATE
        if (samples.isEmpty()) return TrimmedReference(samples, 0L, 0L)

        val frameSize = RATE / 100 // 10 ms
        val frameCount = (samples.size + frameSize - 1) / frameSize
        val rmsByFrame = FloatArray(frameCount)
        var peakRms = 0f

        for (frame in 0 until frameCount) {
            if ((frame and 255) == 0) checkCancelled(cancelled)
            val from = frame * frameSize
            val to = minOf(samples.size, from + frameSize)
            var energy = 0.0
            for (i in from until to) {
                val value = samples[i].toDouble()
                energy += value * value
            }
            val rms = kotlin.math.sqrt(energy / (to - from).coerceAtLeast(1)).toFloat()
            rmsByFrame[frame] = rms
            if (rms > peakRms) peakRms = rms
        }

        // Absolute floor handles ordinary normalized files; relative floor adapts
        // to quieter references without treating the noise floor as the sound.
        val activeThreshold = maxOf(0.004f, peakRms * 0.06f)
        var firstActive = -1
        var lastActive = -1
        for (frame in rmsByFrame.indices) {
            if (rmsByFrame[frame] >= activeThreshold) {
                if (firstActive < 0) firstActive = frame
                lastActive = frame
            }
        }
        // Jika file memang sangat pelan atau tidak memiliki batas hening yang jelas,
        // jangan memangkasnya secara spekulatif.
        if (firstActive < 0 || lastActive < firstActive) {
            return TrimmedReference(samples, 0L, originalDurationMs)
        }

        val padFrames = 5 // pertahankan 50 ms di kedua sisi transien.
        val firstFrame = (firstActive - padFrames).coerceAtLeast(0)
        val lastFrame = (lastActive + padFrames).coerceAtMost(frameCount - 1)
        val startSample = (firstFrame * frameSize).coerceIn(0, samples.size)
        val endSampleExclusive = minOf(samples.size, (lastFrame + 1) * frameSize)
        if (endSampleExclusive - startSample < LANDMARK_FFT) {
            return TrimmedReference(samples, 0L, originalDurationMs)
        }

        return TrimmedReference(
            samples = samples.copyOfRange(startSample, endSampleExclusive),
            leadingTrimMs = startSample.toLong() * 1000L / RATE,
            originalDurationMs = originalDurationMs
        )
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
                for (bin in (MIN_LANDMARK_BIN - 1)..(MAX_LANDMARK_BIN + 1)) {
                    magnitudes[bin] = kotlin.math.ln(
                        1.0 + real[bin] * real[bin] + imag[bin] * imag[bin]
                    )
                }
                val ranked = (MIN_LANDMARK_BIN..MAX_LANDMARK_BIN)
                    .filter { bin ->
                        magnitudes[bin] > magnitudes[bin - 1] &&
                            magnitudes[bin] >= magnitudes[bin + 1]
                    }
                    .sortedByDescending { magnitudes[it] }

                val peaks = ArrayList<Peak>(LANDMARK_PEAKS)
                for (bin in ranked) {
                    if (peaks.none { abs(it.bin - bin) < 3 }) {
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
            for (targetFrame in (anchorFrame + 1)..maxTarget) {
                val targets = frames[targetFrame]
                if (targets.isEmpty()) continue
                val delta = targetFrame - anchorFrame
                for (anchor in anchors.take(4)) {
                    for (target in targets.take(4)) {
                        // Kuantisasi dua bin memberi toleransi kecil pada encoder.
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

    private fun fft(real: DoubleArray, imag: DoubleArray) {
        val n = real.size
        var j = 0
        for (i in 1 until n) {
            var bit = n shr 1
            while ((j and bit) != 0) {
                j = j xor bit
                bit = bit shr 1
            }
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
