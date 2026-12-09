package com.kanzz.editor

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.media.MediaMetadataRetriever
import android.net.Uri
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

data class ActionCutTemplate(val id: String, val name: String, val bitmap: Bitmap)
data class ActionCutMatch(
    val clipId: String,
    val targetId: String,
    val targetName: String,
    val sourceTimeMs: Long,
    val score: Int
)

/**
 * Lightweight visual template scanner. Frames are sampled at a bounded rate and
 * compared in grayscale at reduced resolution so scanning never touches the editor
 * player, timeline renderer, or playback/scrubbing pipeline.
 */
object ActionCutTemplateScanner {
    private data class PreparedTemplate(
        val id: String,
        val name: String,
        val width: Int,
        val height: Int,
        val samples: FloatArray,
        val mean: Float,
        val deviation: Float
    )

    private data class Candidate(val score: Float, val x: Int, val y: Int)

    fun scanClip(
        context: Context,
        clip: VideoClip,
        templates: List<ActionCutTemplate>,
        sensitivity: Int,
        cancelled: AtomicBoolean,
        progress: (Int) -> Unit
    ): List<ActionCutMatch> {
        if (clip.isImage || templates.isEmpty()) return emptyList()
        val retriever = MediaMetadataRetriever()
        val found = mutableListOf<ActionCutMatch>()
        try {
            retriever.setDataSource(context, Uri.parse(clip.sourceUri))
            val prepared = templates.mapNotNull { prepare(it) }
            if (prepared.isEmpty()) return emptyList()

            val threshold = (68f + (100 - sensitivity.coerceIn(0, 100)) * 0.24f)
                .coerceIn(62f, 92f)
            val start = clip.sourceStartMs.coerceAtLeast(0L)
            val end = (clip.sourceStartMs + clip.durationMs).coerceAtLeast(start)
            val duration = (end - start).coerceAtLeast(1L)
            val interval = when {
                duration <= 20_000L -> 350L
                duration <= 90_000L -> 450L
                else -> 600L
            }
            val frameWidth = 320
            val frameHeight = 180
            val events = prepared.associate { it.id to mutableListOf<Pair<Long, Int>>() }

            var time = start
            var frameIndex = 0
            val totalFrames = ((duration + interval - 1L) / interval).coerceAtLeast(1L)
            while (time < end) {
                if (cancelled.get()) throw InterruptedException("ACTION CUT dibatalkan")
                val frame = if (android.os.Build.VERSION.SDK_INT >= 27) {
                    retriever.getScaledFrameAtTime(
                        time * 1000L,
                        MediaMetadataRetriever.OPTION_CLOSEST,
                        frameWidth,
                        frameHeight
                    )
                } else retriever.getFrameAtTime(time * 1000L, MediaMetadataRetriever.OPTION_CLOSEST)
                if (frame != null) {
                    val scaled = if (frame.width <= frameWidth && frame.height <= frameHeight) frame
                    else Bitmap.createScaledBitmap(frame, frameWidth, frameHeight, true).also {
                        if (it !== frame) frame.recycle()
                    }
                    try {
                        val gray = grayscale(scaled)
                        prepared.forEach { template ->
                            val best = findBest(gray, scaled.width, scaled.height, template)
                            if (best.score >= threshold) {
                                events.getValue(template.id).add(time to best.score.toInt().coerceIn(0, 100))
                            }
                        }
                    } finally {
                        scaled.recycle()
                    }
                }
                frameIndex++
                progress((frameIndex * 100L / totalFrames).toInt().coerceIn(0, 100))
                time += interval
            }

            prepared.forEach { template ->
                val samples = events.getValue(template.id)
                if (samples.isEmpty()) return@forEach
                // Consecutive frame hits are one event; keep the strongest timestamp.
                var groupStart = samples.first().first
                var bestTime = groupStart
                var bestScore = samples.first().second
                var lastTime = groupStart
                for (sample in samples.drop(1)) {
                    if (sample.first - lastTime > 1_400L) {
                        found.add(ActionCutMatch(clip.id, template.id, template.name, bestTime, bestScore))
                        groupStart = sample.first
                        bestTime = sample.first
                        bestScore = sample.second
                    } else if (sample.second > bestScore) {
                        bestTime = sample.first
                        bestScore = sample.second
                    }
                    lastTime = sample.first
                }
                found.add(ActionCutMatch(clip.id, template.id, template.name, bestTime, bestScore))
            }
        } finally {
            runCatching { retriever.release() }
        }
        return found.sortedBy { it.sourceTimeMs }
    }

    private fun prepare(source: ActionCutTemplate): PreparedTemplate? {
        if (source.bitmap.isRecycled || source.bitmap.width < 6 || source.bitmap.height < 6) return null
        val scale = min(1f, min(80f / source.bitmap.width, 72f / source.bitmap.height))
        val width = max(6, (source.bitmap.width * scale).toInt())
        val height = max(6, (source.bitmap.height * scale).toInt())
        val bitmap = if (source.bitmap.width == width && source.bitmap.height == height) source.bitmap
        else Bitmap.createScaledBitmap(source.bitmap, width, height, true)
        val pixels = grayscale(bitmap)
        if (bitmap !== source.bitmap) bitmap.recycle()
        // A regular sparse grid keeps matching fast while retaining enough shape detail.
        val columns = 12
        val rows = 10
        val values = FloatArray(columns * rows)
        var sum = 0f
        var index = 0
        for (row in 0 until rows) {
            val y = ((row + 0.5f) * height / rows).toInt().coerceIn(0, height - 1)
            for (column in 0 until columns) {
                val x = ((column + 0.5f) * width / columns).toInt().coerceIn(0, width - 1)
                val value = pixels[y * width + x].toFloat()
                values[index++] = value
                sum += value
            }
        }
        val mean = sum / values.size
        var variance = 0f
        for (value in values) variance += (value - mean) * (value - mean)
        val deviation = sqrt(variance / values.size)
        if (deviation < 4f) return null
        return PreparedTemplate(source.id, source.name, width, height, values, mean, deviation)
    }

    private fun grayscale(bitmap: Bitmap): IntArray {
        val pixels = IntArray(bitmap.width * bitmap.height)
        bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
        for (i in pixels.indices) {
            val c = pixels[i]
            pixels[i] = (Color.red(c) * 30 + Color.green(c) * 59 + Color.blue(c) * 11) / 100
        }
        return pixels
    }

    private fun findBest(
        frame: IntArray,
        frameWidth: Int,
        frameHeight: Int,
        template: PreparedTemplate
    ): Candidate {
        var best = Candidate(-1f, 0, 0)
        val scales = floatArrayOf(0.82f, 1f, 1.18f)
        for (scale in scales) {
            val width = (template.width * scale).toInt().coerceAtLeast(6)
            val height = (template.height * scale).toInt().coerceAtLeast(6)
            if (width >= frameWidth || height >= frameHeight) continue
            val step = 5
            var y = 0
            while (y + height < frameHeight) {
                var x = 0
                while (x + width < frameWidth) {
                    val score = correlation(frame, frameWidth, x, y, width, height, template)
                    if (score > best.score) best = Candidate(score, x, y)
                    x += step
                }
                y += step
            }
        }
        return best
    }

    private fun correlation(
        frame: IntArray,
        frameWidth: Int,
        left: Int,
        top: Int,
        width: Int,
        height: Int,
        template: PreparedTemplate
    ): Float {
        val values = template.samples
        val columns = 12
        val rows = 10
        var sum = 0f
        var sumSquares = 0f
        var cross = 0f
        var index = 0
        for (row in 0 until rows) {
            val y = top + ((row + 0.5f) * height / rows).toInt().coerceIn(0, height - 1)
            val base = y * frameWidth
            for (column in 0 until columns) {
                val x = left + ((column + 0.5f) * width / columns).toInt().coerceIn(0, width - 1)
                val value = frame[base + x].toFloat()
                sum += value
                sumSquares += value * value
                cross += value * values[index++]
            }
        }
        val count = values.size.toFloat()
        val variance = (sumSquares - sum * sum / count).coerceAtLeast(0f)
        if (variance < 1f) return -1f
        val covariance = cross - sum * template.mean
        val denominator = sqrt(variance * count) * template.deviation
        return if (denominator > 0f) (covariance / denominator).coerceIn(-1f, 1f) * 100f else -1f
    }
}
