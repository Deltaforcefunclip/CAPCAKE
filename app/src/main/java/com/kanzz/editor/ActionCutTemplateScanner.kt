package com.kanzz.editor

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import org.opencv.android.OpenCVLoader
import org.opencv.core.Core
import org.opencv.core.Mat
import org.opencv.core.MatOfDMatch
import org.opencv.core.MatOfKeyPoint
import org.opencv.features2d.BFMatcher
import org.opencv.features2d.ORB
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
    val roiBottom: Float = 1f
)
data class ActionCutMatch(
    val clipId: String,
    val targetId: String,
    val targetName: String,
    val sourceTimeMs: Long,
    val score: Int
)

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
        val descriptors: Mat,
        val roiLeft: Float,
        val roiTop: Float,
        val roiRight: Float,
        val roiBottom: Float
    ) {
        fun release() {
            gray.release()
            descriptors.release()
        }
    }

    private data class Candidate(val score: Float)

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
        val orb = ORB.create(900)
        val matcher = BFMatcher.create(Core.NORM_HAMMING, false)
        val found = mutableListOf<ActionCutMatch>()
        val prepared = mutableListOf<PreparedTemplate>()
        try {
            retriever.setDataSource(context, Uri.parse(clip.sourceUri))
            templates.forEach { source ->
                if (cancelled.get()) throw InterruptedException("ACTION CUT dibatalkan")
                prepare(source, orb)?.let(prepared::add)
            }
            if (prepared.isEmpty()) return emptyList()

            // Nilai lebih tinggi berarti lebih peka dan lebih mudah menerima kecocokan.
            val level = sensitivity.coerceIn(0, 100)
            val threshold = (92f - level * 0.22f).coerceIn(70f, 92f)
            val minOrbMatches = (9f - level * 0.05f).toInt().coerceIn(4, 9)
            val start = clip.sourceStartMs.coerceAtLeast(0L)
            val end = (clip.sourceStartMs + clip.durationMs).coerceAtLeast(start)
            val duration = (end - start).coerceAtLeast(1L)
            val interval = samplingIntervalMs.coerceIn(150, 1500).toLong()
            val frameWidth = 480
            val frameHeight = 270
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
                } else {
                    retriever.getFrameAtTime(time * 1000L, MediaMetadataRetriever.OPTION_CLOSEST)
                }

                if (frame != null) {
                    val scaled = if (frame.width <= frameWidth && frame.height <= frameHeight) frame
                    else Bitmap.createScaledBitmap(frame, frameWidth, frameHeight, true).also {
                        if (it !== frame) frame.recycle()
                    }
                    try {
                        val frameGray = bitmapToGray(scaled)
                        try {
                            prepared.forEach { template ->
                                if (cancelled.get()) throw InterruptedException("ACTION CUT dibatalkan")
                                // Setiap target memiliki ROI sendiri. Koordinat ternormalisasi
                                // membuat area tetap tepat pada resolusi video yang berbeda.
                                val left = (template.roiLeft.coerceIn(0f, 1f) * frameGray.cols())
                                    .toInt().coerceIn(0, frameGray.cols() - 1)
                                val top = (template.roiTop.coerceIn(0f, 1f) * frameGray.rows())
                                    .toInt().coerceIn(0, frameGray.rows() - 1)
                                val right = (template.roiRight.coerceIn(0f, 1f) * frameGray.cols())
                                    .toInt().coerceIn(left + 1, frameGray.cols())
                                val bottom = (template.roiBottom.coerceIn(0f, 1f) * frameGray.rows())
                                    .toInt().coerceIn(top + 1, frameGray.rows())
                                val roiGray = frameGray.submat(
                                    org.opencv.core.Rect(left, top, right - left, bottom - top)
                                )
                                val frameKeypoints = MatOfKeyPoint()
                                val frameDescriptors = Mat()
                                try {
                                    orb.detect(roiGray, frameKeypoints)
                                    orb.compute(roiGray, frameKeypoints, frameDescriptors)
                                    val best = findBest(
                                        roiGray, frameDescriptors, template, matcher,
                                        minOrbMatches
                                    )
                                    if (best.score >= threshold) {
                                        events.getValue(template.id).add(
                                            time to best.score.toInt().coerceIn(0, 100)
                                        )
                                    }
                                } finally {
                                    roiGray.release()
                                    frameKeypoints.release()
                                    frameDescriptors.release()
                                }
                            }
                        } finally {
                            frameGray.release()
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
                // Hits close together represent one appearance; retain the strongest frame.
                var bestTime = samples.first().first
                var bestScore = samples.first().second
                var lastTime = bestTime
                for (sample in samples.drop(1)) {
                    if (sample.first - lastTime > maxOf(900L, interval + 350L)) {
                        found.add(ActionCutMatch(clip.id, template.id, template.name, bestTime, bestScore))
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
            prepared.forEach { runCatching { it.release() } }
            runCatching { matcher.clear() }
            runCatching { orb.clear() }
            runCatching { retriever.release() }
        }
        return found.sortedBy { it.sourceTimeMs }
    }

    private fun prepare(source: ActionCutTemplate, orb: ORB): PreparedTemplate? {
        if (source.bitmap.isRecycled || source.bitmap.width < 6 || source.bitmap.height < 6) return null
        val rgba = Mat()
        val gray = Mat()
        val keypoints = MatOfKeyPoint()
        val descriptors = Mat()
        try {
            Utils.bitmapToMat(source.bitmap, rgba)
            Imgproc.cvtColor(rgba, gray, Imgproc.COLOR_RGBA2GRAY)
            // Keep template dimensions manageable while preserving enough visual detail.
            val longest = max(gray.cols(), gray.rows())
            if (longest > 240) {
                val resized = Mat()
                val scale = 240.0 / longest.toDouble()
                Imgproc.resize(gray, resized, org.opencv.core.Size(), scale, scale, Imgproc.INTER_AREA)
                gray.release()
                resized.copyTo(gray)
                resized.release()
            }
            orb.detect(gray, keypoints)
            orb.compute(gray, keypoints, descriptors)
            return PreparedTemplate(source.id, source.name, gray.clone(), descriptors.clone(), source.roiLeft, source.roiTop, source.roiRight, source.roiBottom)
        } finally {
            rgba.release()
            gray.release()
            keypoints.release()
            descriptors.release()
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
        frameDescriptors: Mat,
        template: PreparedTemplate,
        matcher: BFMatcher,
        minOrbMatches: Int
    ): Candidate {
        var best = Candidate(-1f)

        // ORB feature matching: ratio test rejects ambiguous descriptor pairs.
        if (!template.descriptors.empty() && !frameDescriptors.empty() &&
            template.descriptors.rows() >= 4 && frameDescriptors.rows() >= 4
        ) {
            val neighbors = ArrayList<MatOfDMatch>()
            try {
                matcher.knnMatch(template.descriptors, frameDescriptors, neighbors, 2)
                var goodCount = 0
                var distanceSum = 0.0
                neighbors.forEach { pair ->
                    val matches = pair.toArray()
                    if (matches.size >= 2 && matches[0].distance < matches[1].distance * 0.78f) {
                        goodCount++
                        distanceSum += matches[0].distance.toDouble()
                    }
                }
                if (goodCount >= minOrbMatches) {
                    val averageDistance = distanceSum / goodCount.coerceAtLeast(1)
                    val countScore = (goodCount * 100f / (minOrbMatches * 1.8f)).coerceAtMost(100f)
                    val qualityScore = (100.0 - averageDistance * 1.35).toFloat().coerceIn(0f, 100f)
                    val orbScore = countScore * 0.62f + qualityScore * 0.38f
                    if (orbScore > best.score) best = Candidate(orbScore)
                }
            } finally {
                neighbors.forEach { it.release() }
            }
        }

        // Multi-scale fallback: catches clean HUD symbols that have too few keypoints for ORB.
        if (!template.gray.empty()) {
            val scales = floatArrayOf(0.35f, 0.48f, 0.62f, 0.78f, 0.95f, 1.15f, 1.4f, 1.7f, 2.0f)
            scales.forEach { scale ->
                val width = (template.gray.cols() * scale).toInt().coerceAtLeast(6)
                val height = (template.gray.rows() * scale).toInt().coerceAtLeast(6)
                if (width >= frameGray.cols() || height >= frameGray.rows()) return@forEach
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
                    val extrema = Core.minMaxLoc(result)
                    val score = (extrema.maxVal * 100.0).toFloat().coerceIn(-100f, 100f)
                    if (score > best.score) best = Candidate(score)
                } finally {
                    resized.release()
                    result.release()
                }
            }
        }
        return best
    }
}
