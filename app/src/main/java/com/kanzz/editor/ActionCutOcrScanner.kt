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
        intervalMs: Int, cancelled: AtomicBoolean, candidateTimes: List<Long>,
        progress: (Int) -> Unit): List<ActionCutOcrEvent> {
        if (clip.isImage || candidateTimes.isEmpty()) return emptyList()
        val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
        val retriever = MediaMetadataRetriever()
        val pointHits = mutableListOf<Long>()
        val nameHits = mutableListOf<Long>()
        val start = clip.sourceStartMs.coerceAtLeast(0L)
        val end = (clip.sourceStartMs + clip.durationMs).coerceAtLeast(start)
        val interval = intervalMs.coerceIn(250, 2000).toLong()
        // OCR hanya memeriksa sekitar kandidat tengkorak. Tidak lagi membaca seluruh
        // video kedua kalinya, sehingga durasi proses jauh lebih singkat.
        val window = interval.coerceIn(250L, 600L)
        val scanTimes = candidateTimes.flatMap { hit ->
            listOf(hit - window, hit, hit + window)
        }.filter { it >= start && it < end }.distinct().sorted()
        if (scanTimes.isEmpty()) return emptyList()
        val total = scanTimes.size.toLong()
        try {
            retriever.setDataSource(context, Uri.parse(clip.sourceUri))
            var index = 0L
            scanTimes.forEach { time ->
                if (cancelled.get()) throw InterruptedException("ACTION CUT OCR dibatalkan")
                val frame = if (android.os.Build.VERSION.SDK_INT >= 27)
                    retriever.getScaledFrameAtTime(time * 1000L, MediaMetadataRetriever.OPTION_CLOSEST, 1280, 720)
                else retriever.getFrameAtTime(time * 1000L, MediaMetadataRetriever.OPTION_CLOSEST)
                if (frame != null) try {
                    val result = Tasks.await(recognizer.process(InputImage.fromBitmap(frame, 0)), 12, TimeUnit.SECONDS)
                    val pointText = regionText(result, frame, settings.pointsLeft, settings.pointsTop, settings.pointsRight, settings.pointsBottom)
                    val nameText = regionText(result, frame, settings.nameLeft, settings.nameTop, settings.nameRight, settings.nameBottom)
                    if (settings.playerName.isNotBlank() && nameText.contains(settings.playerName.trim(), true)) nameHits.add(time)
                    // Nilai point tidak dibatasi dan tidak harus naik. Satu angka OCR
                    // yang terbaca di area HUD cukup menjadi bukti tambahan dekat tengkorak.
                    val hasAnyNumber = Regex("\\d{1,6}").containsMatchIn(
                        pointText.replace(",", "").replace(".", "")
                    )
                    if (hasAnyNumber) pointHits.add(time)
                } finally { frame.recycle() }
                index++; progress(((index * 100L) / total).toInt().coerceIn(0, 100))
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