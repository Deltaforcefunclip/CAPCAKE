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
    private const val FRAME = 160 // 10 ms envelope frames

    /**
     * Compares normalized short-time RMS envelopes. This is deliberately independent
     * from speech VAD: it can match non-speech game sounds and ignores absolute volume.
     */
    fun findMatches(
        context: Context,
        sourceUri: String,
        references: List<AudioEffectReferenceLibrary.Asset>,
        sensitivity: Int,
        cancelled: java.util.concurrent.atomic.AtomicBoolean,
        onProgress: (Int) -> Unit
    ): List<Match> {
        require(references.isNotEmpty()) { "Pilih minimal satu audio referensi." }
        onProgress(2)
        val source = AutoCaptionAudioInput.read16kMono(context, Uri.parse(sourceUri))
        checkCancelled(cancelled)
        onProgress(22)
        val sourceEnvelope = envelope(source)
        onProgress(28)
        val output = mutableListOf<Match>()
        references.forEachIndexed { index, reference ->
            checkCancelled(cancelled)
            onProgress(28 + (index * 72 / references.size))
            val refSamples = AutoCaptionAudioInput.read16kMono(context, Uri.fromFile(reference.file))
            checkCancelled(cancelled)
            val pattern = envelope(refSamples)
            if (pattern.size >= 8 && sourceEnvelope.size >= pattern.size) {
                val normalized = normalize(pattern)
                val patternNorm = sqrt(normalized.sumOf { it.toDouble() * it })
                if (patternNorm > 1e-6) {
                    val stride = maxOf(2, pattern.size / 90)
                    val threshold = (0.94f - sensitivity.coerceIn(0, 100) * 0.0034f)
                        .coerceIn(0.60f, 0.94f)
                    val found = mutableListOf<Match>()
                    var position = 0
                    val maxPosition = (sourceEnvelope.size - pattern.size).coerceAtLeast(0)
                    var lastReported = -1
                    while (position + pattern.size <= sourceEnvelope.size) {
                        checkCancelled(cancelled)
                        val scanPercent = if (maxPosition == 0) 100 else (position * 100 / maxPosition)
                        if (scanPercent / 5 != lastReported) {
                            lastReported = scanPercent / 5
                            onProgress(28 + (((index + scanPercent / 100f) / references.size) * 72f).toInt())
                        }
                        var dot = 0.0
                        var energy = 0.0
                        for (i in normalized.indices) {
                            val value = sourceEnvelope[position + i].toDouble()
                            dot += normalized[i] * value
                            energy += value * value
                        }
                        val score = if (energy <= 1e-12) 0f else
                            (dot / (patternNorm * sqrt(energy))).toFloat().coerceIn(-1f, 1f)
                        if (score >= threshold) {
                            found.add(Match(
                                (position * FRAME).toLong(),
                                ((position + pattern.size) * FRAME).toLong(),
                                reference.name, score
                            ))
                            position += maxOf(1, pattern.size / 2)
                        } else position += stride
                    }
                    output.addAll(found)
                }
            }
            onProgress(28 + ((index + 1) * 72f / references.size).toInt())
        }
        return output.sortedBy { it.startMs }
    }

    private fun envelope(samples: FloatArray): FloatArray {
        val count = samples.size / FRAME
        return FloatArray(count) { frame ->
            var sum = 0.0
            val start = frame * FRAME
            for (i in start until start + FRAME) {
                val value = samples[i].toDouble()
                sum += value * value
            }
            sqrt(sum / FRAME).toFloat()
        }
    }

    private fun normalize(input: FloatArray): DoubleArray {
        val mean = input.average()
        val centered = DoubleArray(input.size) { input[it] - mean }
        val scale = sqrt(centered.sumOf { it * it } / centered.size).coerceAtLeast(1e-8)
        return DoubleArray(input.size) { centered[it] / scale }
    }

    private fun checkCancelled(cancelled: java.util.concurrent.atomic.AtomicBoolean) {
        if (cancelled.get() || Thread.currentThread().isInterrupted) {
            throw InterruptedException("Pemindaian audio effect dibatalkan.")
        }
    }
}
