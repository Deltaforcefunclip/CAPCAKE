package com.kanzz.editor

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import com.google.android.gms.tasks.Tasks
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

data class ActionCutOcrSettings(
    val playerName: String = "",
    val minimumPoints: Int = 200,
    val streakGapMs: Long = 3500L,
    val pointsLeft: Float = 0f, val pointsTop: Float = 0f,
    val pointsRight: Float = 1f, val pointsBottom: Float = 1f,
    val nameLeft: Float = 0f, val nameTop: Float = 0f,
    val nameRight: Float = 1f, val nameBottom: Float = 1f
)

data class ActionCutOcrEvent(val startMs: Long, val endMs: Long, val evidence: String, val confidence: Int)

object ActionCutOcrScanner {
    fun scanClip(context: Context, clip: VideoClip, settings: ActionCutOcrSettings,
        intervalMs: Int, cancelled: AtomicBoolean, progress: (Int) -> Unit): List<ActionCutOcrEvent> {
        if (clip.isImage) return emptyList()
        val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
        val retriever = MediaMetadataRetriever()
        val pointHits = mutableListOf<Long>()
        val nameHits = mutableListOf<Long>()
        var previousPoints: Int? = null
        var lastPointReadAt = Long.MIN_VALUE
        val start = clip.sourceStartMs.coerceAtLeast(0L)
        val end = (clip.sourceStartMs + clip.durationMs).coerceAtLeast(start)
        val interval = intervalMs.coerceIn(250, 2000).toLong()
        val total = ((end - start + interval - 1L) / interval).coerceAtLeast(1L)
        try {
            retriever.setDataSource(context, Uri.parse(clip.sourceUri))
            var time = start
            var index = 0L
            while (time < end) {
                if (cancelled.get()) throw InterruptedException("ACTION CUT OCR dibatalkan")
                val frame = if (android.os.Build.VERSION.SDK_INT >= 27)
                    retriever.getScaledFrameAtTime(time * 1000L, MediaMetadataRetriever.OPTION_CLOSEST, 1280, 720)
                else retriever.getFrameAtTime(time * 1000L, MediaMetadataRetriever.OPTION_CLOSEST)
                if (frame != null) try {
                    val result = Tasks.await(recognizer.process(InputImage.fromBitmap(frame, 0)), 12, TimeUnit.SECONDS)
                    val pointText = regionText(result, frame, settings.pointsLeft, settings.pointsTop, settings.pointsRight, settings.pointsBottom)
                    val nameText = regionText(result, frame, settings.nameLeft, settings.nameTop, settings.nameRight, settings.nameBottom)
                    if (settings.playerName.isNotBlank() && nameText.contains(settings.playerName.trim(), true)) nameHits.add(time)
                    val values = Regex("\\d{2,6}").findAll(pointText.replace(",", "").replace(".", ""))
                        .mapNotNull { it.value.toIntOrNull() }
                    val points = values.maxOrNull()
                    if (points != null) {
                        if (lastPointReadAt != Long.MIN_VALUE && time - lastPointReadAt > settings.streakGapMs) previousPoints = null
                        if (points >= settings.minimumPoints &&
                            (previousPoints == null || points > previousPoints!!)) pointHits.add(time)
                        // A falling counter indicates a HUD reset before the next streak.
                        previousPoints = points
                        lastPointReadAt = time
                    }
                } finally { frame.recycle() }
                index++; progress(((index * 100L) / total).toInt().coerceIn(0, 100)); time += interval
            }
        } finally { runCatching { retriever.release() }; runCatching { recognizer.close() } }

        fun group(times: List<Long>, type: String, confidence: Int): List<ActionCutOcrEvent> {
            if (times.isEmpty()) return emptyList()
            val out = mutableListOf<ActionCutOcrEvent>()
            var first = times.first(); var last = first
            times.drop(1).forEach { t ->
                if (t - last > settings.streakGapMs) {
                    out.add(ActionCutOcrEvent(first, (last + interval).coerceAtMost(end), type, confidence)); first = t
                }
                last = t
            }
            out.add(ActionCutOcrEvent(first, (last + interval).coerceAtMost(end), type, confidence))
            return out
        }
        return (group(pointHits, "POINT", 92) + group(nameHits, "PLAYER_NAME", 88)).sortedBy { it.startMs }
    }

    private fun regionText(text: com.google.mlkit.vision.text.Text, bitmap: Bitmap,
        left: Float, top: Float, right: Float, bottom: Float): String {
        val l = left.coerceIn(0f, 1f) * bitmap.width
        val t = top.coerceIn(0f, 1f) * bitmap.height
        val r = right.coerceIn(0f, 1f) * bitmap.width
        val b = bottom.coerceIn(0f, 1f) * bitmap.height
        return text.textBlocks.filter { block ->
            val box = block.boundingBox ?: return@filter false
            box.exactCenterX() in l..r && box.exactCenterY() in t..b
        }.joinToString(" ") { it.text }
    }
}