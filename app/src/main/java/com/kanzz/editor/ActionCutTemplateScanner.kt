package com.kanzz.editor

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import org.opencv.android.OpenCVLoader
import org.opencv.core.Core
import org.opencv.core.Mat
import org.opencv.imgproc.Imgproc
import org.opencv.android.Utils
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max
import kotlin.math.min

data class ActionCutTemplate(
    val id: String,
    val name: String,
    val bitmap: Bitmap,
    val roiLeft: Float = 0f,
    val roiTop: Float = 0f,
    val roiRight: Float = 1f,
    val roiBottom: Float = 1f,
    val calibrationSourceTimeMs: Long? = null
)
data class ActionCutMatch(
    val clipId: String,
    val targetId: String,
    val targetName: String,
    val sourceTimeMs: Long,
    val score: Int,
    val centerX: Float = 0.5f,
    val centerY: Float = 0.5f,
    val widthRatio: Float = 0f,
    val heightRatio: Float = 0f
) {
    val positionLabel: String get() {
        val horizontal = when {
            centerX < 0.34f -> "kiri"
            centerX > 0.67f -> "kanan"
            else -> "tengah"
        }
        val vertical = when {
            centerY < 0.34f -> "atas"
            centerY > 0.67f -> "bawah"
            else -> "tengah"
        }
        return if (vertical == "tengah") horizontal.replaceFirstChar { it.uppercase() }
        else "$vertical-$horizontal"
    }
}

/**
 * ACTION CUT visual engine:
 * - ORB keypoint/descriptor matching handles moderate scale, position and appearance changes.
 * - Multi-scale normalized template matching catches small HUD graphics with few ORB features.
 * All decoding and OpenCV work runs on the caller's background executor; the editor player
 * and timeline rendering pipeline are never used to obtain scan frames.
 */
object ActionCutTemplateScanner {
    private data class PreparedTemplate(
        val id: String,
        val name: String,
        val gray: Mat,
        val source: ActionCutTemplate
    ) {
        fun release() = gray.release()
    }

    private data class Candidate(
        val score: Float,
        val x: Int = 0,
        val y: Int = 0,
        val width: Int = 0,
        val height: Int = 0
    )
    private data class HitSample(
        val timeMs: Long,
        val score: Int,
        val centerX: Float,
        val centerY: Float,
        val widthRatio: Float,
        val heightRatio: Float
    )

    @Volatile private var openCvReady = false

    private fun ensureOpenCv() {
        if (openCvReady) return
        synchronized(this) {
            if (openCvReady) return
            check(OpenCVLoader.initLocal()) {
                "OpenCV gagal dimuat. Mesin ACTION CUT tidak dapat dijalankan."
            }
            openCvReady = true
        }
    }

    fun scanClip(
        context: Context,
        clip: VideoClip,
        templates: List<ActionCutTemplate>,
        sensitivity: Int,
        samplingIntervalMs: Int,
        cancelled: AtomicBoolean,
        progress: (Int) -> Unit
    ): List<ActionCutMatch> {
        if (clip.isImage || templates.isEmpty()) return emptyList()
        ensureOpenCv()

        val retriever = MediaMetadataRetriever()
        val found = mutableListOf<ActionCutMatch>()
        val prepared = mutableListOf<PreparedTemplate>()
        try {
            retriever.setDataSource(context, Uri.parse(clip.sourceUri))
            templates.forEach { source ->
                if (cancelled.get()) throw InterruptedException("ACTION CUT dibatalkan")
                prepare(source)?.let(prepared::add)
            }
            if (prepared.isEmpty()) return emptyList()

            // Nilai lebih tinggi berarti lebih peka dan lebih mudah menerima kecocokan.
            val level = sensitivity.coerceIn(0, 100)
            val threshold = (85f - level * 0.20f).coerceIn(65f, 85f)
            val start = clip.sourceStartMs.coerceAtLeast(0L)
            val end = (clip.sourceStartMs + clip.durationMs).coerceAtLeast(start)
            val duration = (end - start).coerceAtLeast(1L)
            val interval = samplingIntervalMs.coerceIn(150, 1500).toLong()
            // Decode pada resolusi sumber (bukan 480x270) agar detail HUD kecil tidak hilang.
            // Resolusi asli juga menjadi dasar koordinat posisi hasil deteksi.
            val metadataWidth = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)
                ?.toIntOrNull()?.coerceAtLeast(1) ?: 1920
            val metadataHeight = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
                ?.toIntOrNull()?.coerceAtLeast(1) ?: 1080

            // Referensi dari preview wajib lolos uji pada frame sumber asalnya.
            // Jika tidak, hentikan scan dan tampilkan penyebabnya daripada menghasilkan nol deteksi.
            prepared.forEach { template ->
                val calibrationTime = template.source.calibrationSourceTimeMs
                if (calibrationTime != null && calibrationTime >= start && calibrationTime < end) {
                    if (cancelled.get()) throw InterruptedException("ACTION CUT dibatalkan")
                    val calibrationFrame = if (android.os.Build.VERSION.SDK_INT >= 27) {
                        retriever.getScaledFrameAtTime(
                            calibrationTime * 1000L,
                            MediaMetadataRetriever.OPTION_CLOSEST,
                            metadataWidth,
                            metadataHeight
                        )
                    } else {
                        retriever.getFrameAtTime(calibrationTime * 1000L, MediaMetadataRetriever.OPTION_CLOSEST)
                    } ?: throw IllegalStateException(
                        "Kalibrasi ${template.name}: frame asal referensi tidak dapat dibaca."
                    )
                    try {
                        val gray = bitmapToGray(calibrationFrame)
                        try {
                            val left = (template.source.roiLeft.coerceIn(0f, 1f) * gray.cols())
                                .toInt().coerceIn(0, gray.cols() - 1)
                            val top = (template.source.roiTop.coerceIn(0f, 1f) * gray.rows())
                                .toInt().coerceIn(0, gray.rows() - 1)
                            val right = (template.source.roiRight.coerceIn(0f, 1f) * gray.cols())
                                .toInt().coerceIn(left + 1, gray.cols())
                            val bottom = (template.source.roiBottom.coerceIn(0f, 1f) * gray.rows())
                                .toInt().coerceIn(top + 1, gray.rows())
                            val roi = gray.submat(org.opencv.core.Rect(left, top, right - left, bottom - top))
                            try {
                                val calibration = findBest(roi, template)
                                if (calibration.width <= 0 || calibration.height <= 0 || calibration.score < 42f) {
                                    throw IllegalStateException(
                                        "Kalibrasi ${template.name} gagal pada frame referensi " +
                                            "(${calibration.score.toInt().coerceAtLeast(0)}%). " +
                                            "Ambil ulang referensi dari preview dan pastikan kotak crop tepat."
                                    )
                                }
                            } finally {
                                roi.release()
                            }
                        } finally {
                            gray.release()
                        }
                    } finally {
                        calibrationFrame.recycle()
                    }
                }
            }
            val events = prepared.associate { it.id to mutableListOf<HitSample>() }

            var time = start
            var frameIndex = 0
            val totalFrames = ((duration + interval - 1L) / interval).coerceAtLeast(1L)
            while (time < end) {
                if (cancelled.get()) throw InterruptedException("ACTION CUT dibatalkan")
                val frame = if (android.os.Build.VERSION.SDK_INT >= 27) {
                    retriever.getScaledFrameAtTime(
                        time * 1000L,
                        MediaMetadataRetriever.OPTION_CLOSEST,
                        metadataWidth,
                        metadataHeight
                    )
                } else {
                    retriever.getFrameAtTime(time * 1000L, MediaMetadataRetriever.OPTION_CLOSEST)
                }

                if (frame != null) {
                    try {
                        val frameGray = bitmapToGray(frame)
                        try {
                            prepared.forEach { template ->
                                if (cancelled.get()) throw InterruptedException("ACTION CUT dibatalkan")
                                // Setiap target memiliki ROI sendiri. Koordinat ternormalisasi
                                // membuat area tetap tepat pada resolusi video yang berbeda.
                                val left = (template.source.roiLeft.coerceIn(0f, 1f) * frameGray.cols())
                                    .toInt().coerceIn(0, frameGray.cols() - 1)
                                val top = (template.source.roiTop.coerceIn(0f, 1f) * frameGray.rows())
                                    .toInt().coerceIn(0, frameGray.rows() - 1)
                                val right = (template.source.roiRight.coerceIn(0f, 1f) * frameGray.cols())
                                    .toInt().coerceIn(left + 1, frameGray.cols())
                                val bottom = (template.source.roiBottom.coerceIn(0f, 1f) * frameGray.rows())
                                    .toInt().coerceIn(top + 1, frameGray.rows())
                                val roiGray = frameGray.submat(
                                    org.opencv.core.Rect(left, top, right - left, bottom - top)
                                )
                                val best = findBest(roiGray, template)
                                if (best.score >= threshold && best.width > 0 && best.height > 0) {
                                    val boxCenterX = (left + best.x + best.width / 2f) / frameGray.cols()
                                    val boxCenterY = (top + best.y + best.height / 2f) / frameGray.rows()
                                    events.getValue(template.id).add(
                                        HitSample(
                                            time,
                                            best.score.toInt().coerceIn(0, 100),
                                            boxCenterX.coerceIn(0f, 1f),
                                            boxCenterY.coerceIn(0f, 1f),
                                            (best.width.toFloat() / frameGray.cols()).coerceIn(0f, 1f),
                                            (best.height.toFloat() / frameGray.rows()).coerceIn(0f, 1f)
                                        )
                                    )
                                }
                                roiGray.release()
                            }
                        } finally {
                            frameGray.release()
                        }
                    } finally {
                        frame.recycle()
                    }
                }

                frameIndex++
                progress((frameIndex * 100L / totalFrames).toInt().coerceIn(0, 100))
                time += interval
                if (frameIndex % 4 == 0) Thread.sleep(6L)
            }

            prepared.forEach { template ->
                val samples = events.getValue(template.id)
                if (samples.isEmpty()) return@forEach
                // Hits close together represent one appearance; retain the strongest frame.
                var best = samples.first()
                var lastTime = best.timeMs
                fun addBest(hit: HitSample) {
                    found.add(
                        ActionCutMatch(
                            clip.id, template.id, template.name, hit.timeMs, hit.score,
                            hit.centerX, hit.centerY, hit.widthRatio, hit.heightRatio
                        )
                    )
                }
                for (sample in samples.drop(1)) {
                    if (sample.timeMs - lastTime > maxOf(900L, interval + 350L)) {
                        addBest(best)
                        best = sample
                    } else if (sample.score > best.score) {
                        best = sample
                    }
                    lastTime = sample.timeMs
                }
                addBest(best)
            }
        } finally {
            prepared.forEach { runCatching { it.release() } }
            runCatching { retriever.release() }
        }
        return found.sortedBy { it.sourceTimeMs }
    }

    private fun prepare(source: ActionCutTemplate): PreparedTemplate? {
        if (source.bitmap.isRecycled || source.bitmap.width < 6 || source.bitmap.height < 6) return null
        val rgba = Mat()
        val gray = Mat()
        try {
            Utils.bitmapToMat(source.bitmap, rgba)
            Imgproc.cvtColor(rgba, gray, Imgproc.COLOR_RGBA2GRAY)
            return PreparedTemplate(source.id, source.name, gray.clone(), source)
        } finally {
            rgba.release()
            gray.release()
        }
    }

    private fun bitmapToGray(bitmap: Bitmap): Mat {
        val rgba = Mat()
        val gray = Mat()
        Utils.bitmapToMat(bitmap, rgba)
        Imgproc.cvtColor(rgba, gray, Imgproc.COLOR_RGBA2GRAY)
        rgba.release()
        return gray
    }

    private fun findBest(
        frameGray: Mat,
        template: PreparedTemplate,
    ): Candidate {
        // Penting: jangan lagi membandingkan skor ORB dengan skor korelasi template.
        // Skor ORB sebelumnya bisa menjadi kandidat tertinggi tanpa bounding box,
        // lalu kandidat valid dari template matching ikut terbuang pada pemeriksaan ukuran.
        // Untuk ACTION CUT, hanya kandidat yang memiliki kotak hasil pencocokan nyata
        // yang boleh menentukan hasil deteksi.
        var best = Candidate(-1f)
        if (template.gray.empty() || frameGray.empty()) return best

        val scales = floatArrayOf(0.35f, 0.48f, 0.62f, 0.78f, 0.95f, 1.15f, 1.4f, 1.7f, 2.0f)
        scales.forEach { scale ->
            val width = (template.gray.cols() * scale).toInt().coerceAtLeast(6)
            val height = (template.gray.rows() * scale).toInt().coerceAtLeast(6)
            if (width > frameGray.cols() || height > frameGray.rows()) return@forEach
            val resized = Mat()
            val result = Mat()
            try {
                Imgproc.resize(
                    template.gray, resized,
                    org.opencv.core.Size(width.toDouble(), height.toDouble()),
                    0.0, 0.0,
                    if (scale < 1f) Imgproc.INTER_AREA else Imgproc.INTER_CUBIC
                )
                Imgproc.matchTemplate(frameGray, resized, result, Imgproc.TM_CCOEFF_NORMED)
                var extrema = Core.minMaxLoc(result)
                var score = (extrema.maxVal * 100.0).toFloat().coerceIn(-100f, 100f)

                // Simbol HUD yang warnanya relatif rata kadang tidak cocok dengan CCOEFF.
                // CCORR dipakai sebagai fallback pada skala yang sama.
                if (score < 0f || score.isNaN()) {
                    Imgproc.matchTemplate(frameGray, resized, result, Imgproc.TM_CCORR_NORMED)
                    extrema = Core.minMaxLoc(result)
                    score = (extrema.maxVal * 100.0).toFloat().coerceIn(-100f, 100f)
                }
                if (score > best.score) {
                    best = Candidate(
                        score,
                        extrema.maxLoc.x.toInt(),
                        extrema.maxLoc.y.toInt(),
                        width,
                        height
                    )
                }
            } finally {
                resized.release()
                result.release()
            }
        }
        return best
    }
}
