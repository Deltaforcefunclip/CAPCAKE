package com.kanzz.editor

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import org.opencv.android.OpenCVLoader
import org.opencv.android.Utils
import org.opencv.core.Core
import org.opencv.core.Mat
import org.opencv.core.Rect
import org.opencv.core.Scalar
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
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
    val heightRatio: Float = 0f,
    val eventEndMs: Long? = null
) {
    val positionLabel: String
        get() {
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
 * - Normalizes scan dimensions for portrait/landscape rotation.
 * - Adds a small safety margin around custom ROI bounds.
 * - Runs a coarse scan, groups events, then refines timestamps at 60ms steps.
 */
object ActionCutTemplateScanner {
    private data class ScaledTemplate(
        val gray: Mat,
        val edge: Mat,
        val edgeMask: Mat,
        val colorMask: Mat,
        val width: Int,
        val height: Int
    ) {
        fun release() {
            gray.release()
            edge.release()
            edgeMask.release()
            colorMask.release()
        }
    }

    private data class PreparedTemplate(
        val id: String,
        val name: String,
        val gray: Mat,
        val edge: Mat,
        val edgeMask: Mat,
        val colorMask: Mat,
        val source: ActionCutTemplate,
        val isSmallTarget: Boolean,
        val variants: List<ScaledTemplate>
    ) {
        fun release() {
            gray.release()
            edge.release()
            edgeMask.release()
            colorMask.release()
            variants.forEach { it.release() }
        }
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

    @Volatile
    private var openCvReady = false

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

    // Layout HUD kill untuk rekaman gameplay 1:1 yang sudah diuji.
    // ROI ini berada di sekitar ikon tengkorak; angka point di bawahnya tidak
    // pernah menjadi pemicu deteksi.
    // Dua kotak terpisah dan tidak saling tumpang tindih untuk HUD 1:1.
    // Kotak tengkorak hanya mencakup area ikon; angka point berada di kotaknya sendiri.
    const val SKULL_ROI_LEFT = 0.42f
    const val SKULL_ROI_TOP = 0.58f
    const val SKULL_ROI_RIGHT = 0.58f
    const val SKULL_ROI_BOTTOM = 0.66f

    const val POINT_ROI_LEFT = 0.42f
    const val POINT_ROI_TOP = 0.67f
    const val POINT_ROI_RIGHT = 0.58f
    const val POINT_ROI_BOTTOM = 0.78f

    // Semua referensi yang diproses scanner ini adalah ikon tengkorak.
    // Penentuan ROI tidak boleh bergantung pada nama file/label buatan pengguna.
    private fun isSkullReference(source: ActionCutTemplate): Boolean = true

    private fun isSmallHudTarget(source: ActionCutTemplate): Boolean {
        if (isSkullReference(source)) return true
        val w = (source.roiRight - source.roiLeft).coerceIn(0f, 1f)
        val h = (source.roiBottom - source.roiTop).coerceIn(0f, 1f)
        val roiArea = w * h
        val isFullFrame = source.roiLeft <= 0.01f && source.roiTop <= 0.01f &&
            source.roiRight >= 0.99f && source.roiBottom >= 0.99f
        return if (isFullFrame) {
            source.bitmap.width <= 96 && source.bitmap.height <= 96
        } else {
            roiArea < 0.04f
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

            val level = sensitivity.coerceIn(0, 100)
            // Template ikon tengkorak yang sudah diisolasi jauh lebih spesifik.
            // Ambang tinggi mencegah teks/angka HUD dianggap sebagai tengkorak.
            val threshold = (92f - level * 0.27f).coerceIn(65f, 92f)
            val start = clip.sourceStartMs.coerceAtLeast(0L)
            val end = (clip.sourceStartMs + clip.durationMs).coerceAtLeast(start)
            val duration = (end - start).coerceAtLeast(1L)
            val interval = samplingIntervalMs.coerceIn(150, 1500).toLong()

            val hasSmallTarget = prepared.any { it.isSmallTarget }
            val (scanWidth, scanHeight) = normalizedFrameDimensions(retriever, hasSmallTarget)

            // Pastikan referensi yang diambil dari preview memang cocok dengan frame sumber.
            prepared.forEach { template ->
                val calibrationTime = template.source.calibrationSourceTimeMs
                if (calibrationTime != null && calibrationTime >= start && calibrationTime < end) {
                    if (cancelled.get()) throw InterruptedException("ACTION CUT dibatalkan")
                    val calibrationFrame = decodeFrameAt(
                        retriever, calibrationTime, scanWidth, scanHeight
                    ) ?: throw IllegalStateException(
                        "Kalibrasi ${template.name}: frame asal referensi tidak dapat dibaca."
                    )
                    try {
                        val gray = bitmapToGray(calibrationFrame)
                        val colorMask = bitmapToColorMask(calibrationFrame)
                        try {
                            val (roi, _) = extractPaddedRoi(gray, template)
                            val (roiColor, _) = extractPaddedRoi(colorMask, template)
                            try {
                                val calibration = findBest(roi, roiColor, template)
                                if (calibration.width <= 0 || calibration.height <= 0 ||
                                    calibration.score < 42f
                                ) {
                                    throw IllegalStateException(
                                        "Kalibrasi ${template.name} gagal pada frame referensi " +
                                            "(${calibration.score.toInt().coerceAtLeast(0)}%). " +
                                            "Ambil ulang referensi dari preview dan pastikan kotak crop tepat."
                                    )
                                }
                            } finally {
                                roi.release()
                                roiColor.release()
                            }
                        } finally {
                            gray.release()
                            colorMask.release()
                        }
                    } finally {
                        calibrationFrame.recycle()
                    }
                }
            }

            val events = prepared.associate { it.id to mutableListOf<HitSample>() }

            // Tahap 1: pemindaian kasar memakai interval yang dipilih pengguna.
            var time = start
            var frameIndex = 0
            val totalFrames = ((duration + interval - 1L) / interval).coerceAtLeast(1L)
            while (time < end) {
                if (cancelled.get()) throw InterruptedException("ACTION CUT dibatalkan")
                val frame = decodeFrameAt(retriever, time, scanWidth, scanHeight)

                if (frame != null) {
                    try {
                        // Decoder mengambil frame sumber, tetapi seluruh pemrosesan
                        // OpenCV hanya melihat crop HUD 24% x 24%, bukan frame penuh.
                        // Satu konversi ROI per frame, dipakai ulang oleh seluruh template.
                        val (roiGray, roiColor, offset) = createSkullRoi(frame)
                        try {
                            if (Core.countNonZero(roiColor) >= 4) {
                                prepared.forEach { template ->
                                    if (cancelled.get()) throw InterruptedException("ACTION CUT dibatalkan")
                                    // Angka point tidak pernah masuk ROI ini dan tidak bisa memicu cut.
                                    // Filter komponen dipakai sebagai pemeriksaan tambahan, bukan gerbang mutlak.
                                    // Ikon HUD dapat terpecah menjadi beberapa komponen saat animasi/fade.
                                    // Template matching tetap memeriksa bentuk, tepi, warna, dan skala.
                                    val plausibleComponent = hasPlausibleSkullComponent(roiColor, template)
                                    val best = findBest(roiGray, roiColor, template)
                                    if (!plausibleComponent && best.score < threshold + 8f) return@forEach
                                    if (best.score >= threshold && best.width > 0 && best.height > 0) {
                                        events.getValue(template.id).add(
                                            HitSample(
                                                timeMs = time,
                                                score = best.score.toInt().coerceIn(0, 100),
                                                centerX = ((offset.first + best.x + best.width / 2f) / frame.width).coerceIn(0f, 1f),
                                                centerY = ((offset.second + best.y + best.height / 2f) / frame.height).coerceIn(0f, 1f),
                                                widthRatio = (best.width.toFloat() / frame.width).coerceIn(0f, 1f),
                                                heightRatio = (best.height.toFloat() / frame.height).coerceIn(0f, 1f)
                                            )
                                        )
                                    }
                                }
                            }
                        } finally {
                            roiGray.release()
                            roiColor.release()
                        }
                    } finally {
                        frame.recycle()
                    }
                }

                frameIndex++
                progress(((frameIndex * 85L) / totalFrames).toInt().coerceIn(0, 85))
                time += interval
                if (frameIndex % 4 == 0) Thread.sleep(4L)
            }

            // Tahap 2: kelompokkan kemunculan, lalu cari timestamp paling tepat.
            val clustersByTemplate = prepared.mapNotNull { template ->
                val samples = events.getValue(template.id)
                if (samples.size < 2) return@mapNotNull null

                // Satu frame saja tidak cukup untuk memicu cut. Ikon harus muncul
                // konsisten pada minimal dua sampel dan tetap berada di area yang sama.
                val groups = mutableListOf<MutableList<HitSample>>()
                samples.sortedBy { it.timeMs }.forEach { sample ->
                    val group = groups.lastOrNull()
                    if (group == null || sample.timeMs - group.last().timeMs >
                        maxOf(1100L, interval + 350L)) {
                        groups.add(mutableListOf(sample))
                    } else {
                        group.add(sample)
                    }
                }
                val confirmed = groups.filter { group ->
                    if (group.size < 2) return@filter false
                    val spatiallyConsistent = group.indices.any { i ->
                        (i + 1 until group.size).any { j ->
                            val a = group[i]
                            val b = group[j]
                            abs(a.centerX - b.centerX) <= 0.10f &&
                                abs(a.centerY - b.centerY) <= 0.10f
                        }
                    }
                    spatiallyConsistent
                }.map { group -> group.maxByOrNull { it.score }!! }
                if (confirmed.isEmpty()) null else template to confirmed
            }

            val totalClusters = clustersByTemplate.sumOf { it.second.size }.coerceAtLeast(1)
            var refinedCount = 0
            clustersByTemplate.forEach { (template, clusters) ->
                clusters.forEach { coarseHit ->
                    if (cancelled.get()) throw InterruptedException("ACTION CUT dibatalkan")
                    val refinedHit = refineHitTimestamp(
                        retriever = retriever,
                        coarseHit = coarseHit,
                        template = template,
                        clipStartMs = start,
                        clipEndMs = end,
                        searchRadiusMs = interval,
                        scanWidth = scanWidth,
                        scanHeight = scanHeight,
                        cancelled = cancelled
                    )
                    found.add(
                        ActionCutMatch(
                            clipId = clip.id,
                            targetId = template.id,
                            targetName = template.name,
                            sourceTimeMs = refinedHit.timeMs,
                            score = refinedHit.score,
                            centerX = refinedHit.centerX,
                            centerY = refinedHit.centerY,
                            widthRatio = refinedHit.widthRatio,
                            heightRatio = refinedHit.heightRatio
                        )
                    )
                    refinedCount++
                    progress(85 + ((refinedCount * 15L) / totalClusters).toInt().coerceIn(0, 15))
                }
            }
            progress(100)
        } finally {
            prepared.forEach { runCatching { it.release() } }
            runCatching { retriever.release() }
        }
        return found.sortedBy { it.sourceTimeMs }
    }

    private fun decodeFrameAt(
        retriever: MediaMetadataRetriever,
        timeMs: Long,
        targetWidth: Int,
        targetHeight: Int
    ): Bitmap? {
        return if (android.os.Build.VERSION.SDK_INT >= 27) {
            retriever.getScaledFrameAtTime(
                timeMs * 1000L,
                MediaMetadataRetriever.OPTION_CLOSEST,
                targetWidth,
                targetHeight
            )
        } else {
            retriever.getFrameAtTime(timeMs * 1000L, MediaMetadataRetriever.OPTION_CLOSEST)
        }
    }

    private fun normalizedFrameDimensions(
        retriever: MediaMetadataRetriever,
        hasSmallTarget: Boolean
    ): Pair<Int, Int> {
        var width = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)
            ?.toIntOrNull()?.coerceAtLeast(1) ?: 1280
        var height = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
            ?.toIntOrNull()?.coerceAtLeast(1) ?: 720
        val rotation = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)
            ?.toIntOrNull() ?: 0
        if (rotation == 90 || rotation == 270) {
            val swap = width
            width = height
            height = swap
        }
        val maxSide = max(width, height)
        val limit = if (hasSmallTarget) 1920 else 960
        if (maxSide > limit) {
            val scale = limit.toFloat() / maxSide.toFloat()
            width = (width * scale).toInt().coerceAtLeast(64)
            height = (height * scale).toInt().coerceAtLeast(64)
        }
        return width to height
    }

    private fun extractPaddedRoi(
        frameGray: Mat,
        template: PreparedTemplate
    ): Pair<Mat, Pair<Int, Int>> {
        val source = template.source
        val cols = frameGray.cols()
        val rows = frameGray.rows()
        // Untuk target KILL, jangan gunakan ROI yang dipilih pengguna atau seluruh
        // frame. Cari hanya di posisi HUD tengkorak yang terukur dari video 1:1.
        val fixedSkullArea = isSkullReference(source)
        val roiLeft = if (fixedSkullArea) SKULL_ROI_LEFT else source.roiLeft
        val roiTop = if (fixedSkullArea) SKULL_ROI_TOP else source.roiTop
        val roiRight = if (fixedSkullArea) SKULL_ROI_RIGHT else source.roiRight
        val roiBottom = if (fixedSkullArea) SKULL_ROI_BOTTOM else source.roiBottom
        val isFullFrame = !fixedSkullArea &&
            source.roiLeft <= 0.01f && source.roiTop <= 0.01f &&
            source.roiRight >= 0.99f && source.roiBottom >= 0.99f
        val marginRatio = if (template.isSmallTarget) 0.02f else 0.08f
        val padX = if (isFullFrame) 0f else marginRatio
        val padY = if (isFullFrame) 0f else marginRatio

        val left = ((roiLeft - padX).coerceIn(0f, 1f) * cols)
            .toInt().coerceIn(0, cols - 1)
        val top = ((roiTop - padY).coerceIn(0f, 1f) * rows)
            .toInt().coerceIn(0, rows - 1)
        val right = ((roiRight + padX).coerceIn(0f, 1f) * cols)
            .toInt().coerceIn(left + 1, cols)
        val bottom = ((roiBottom + padY).coerceIn(0f, 1f) * rows)
            .toInt().coerceIn(top + 1, rows)

        val roi = frameGray.submat(Rect(left, top, right - left, bottom - top))
        return roi to (left to top)
    }

    private fun refineHitTimestamp(
        retriever: MediaMetadataRetriever,
        coarseHit: HitSample,
        template: PreparedTemplate,
        clipStartMs: Long,
        clipEndMs: Long,
        searchRadiusMs: Long,
        scanWidth: Int,
        scanHeight: Int,
        cancelled: AtomicBoolean
    ): HitSample {
        var bestRefined = coarseHit
        // Refinement cukup dua sisi coarse hit; jangan decode belasan frame per kandidat.
        val stepMs = max(150L, searchRadiusMs / 2L)
        val refineStart = max(clipStartMs, coarseHit.timeMs - searchRadiusMs)
        val refineEnd = min(clipEndMs - 1L, coarseHit.timeMs + searchRadiusMs)

        var time = refineStart
        while (time <= refineEnd) {
            if (cancelled.get()) throw InterruptedException("ACTION CUT dibatalkan")
            if (abs(time - coarseHit.timeMs) >= 40L) {
                val frame = decodeFrameAt(retriever, time, scanWidth, scanHeight)
                if (frame != null) {
                    try {
                        val (roiGray, roiColor, offset) = createSkullRoi(frame)
                        try {
                            // Refinement juga hanya berjalan jika ada warna objek
                            // di kotak tengkorak; angka point tidak masuk area ini.
                            if (Core.countNonZero(roiColor) >= 4) {
                            val plausibleComponent = hasPlausibleSkullComponent(roiColor, template)
                            val candidate = findBest(roiGray, roiColor, template)
                            if (!plausibleComponent && candidate.score < 73f) {
                                time += stepMs
                                continue
                            }
                            if (candidate.score > bestRefined.score &&
                                candidate.width > 0 && candidate.height > 0
                            ) {
                                bestRefined = HitSample(
                                    timeMs = time,
                                    score = candidate.score.toInt().coerceIn(0, 100),
                                    centerX = ((offset.first + candidate.x + candidate.width / 2f) / frame.width).coerceIn(0f, 1f),
                                    centerY = ((offset.second + candidate.y + candidate.height / 2f) / frame.height).coerceIn(0f, 1f),
                                    widthRatio = (candidate.width.toFloat() / frame.width).coerceIn(0f, 1f),
                                    heightRatio = (candidate.height.toFloat() / frame.height).coerceIn(0f, 1f)
                                )
                            }
                            }
                        } finally {
                            roiGray.release()
                            roiColor.release()
                        }
                    } finally {
                        frame.recycle()
                    }
                }
            }
            time += stepMs
        }
        return bestRefined
    }

    private fun prepare(source: ActionCutTemplate): PreparedTemplate? {
        if (source.bitmap.isRecycled || source.bitmap.width < 6 || source.bitmap.height < 6) {
            return null
        }
        val rgba = Mat()
        val gray = Mat()
        try {
            Utils.bitmapToMat(source.bitmap, rgba)
            Imgproc.cvtColor(rgba, gray, Imgproc.COLOR_RGBA2GRAY)
            val smallHud = isSmallHudTarget(source)
            val fullColorMask = bitmapToColorMask(source.bitmap)
            val isSkullReference = isSkullReference(source)
            val iconBounds = if (smallHud || isSkullReference) findBrightSkullBounds(fullColorMask) else null
            if (isSkullReference && iconBounds == null) {
                fullColorMask.release()
                throw IllegalArgumentException(
                    "Referensi ${source.name} tidak memuat ikon tengkorak putih/kuning yang bisa dipisahkan. " +
                        "Ambil frame saat ikon tengkorak terlihat; angka point boleh ikut di dalam kotak."
                )
            }
            // Referensi sering ikut memuat angka point yang berubah setiap frame.
            // Isolasi komponen tengkorak dari mask putih/kuning, bukan dari angka.
            val preparedGray = if (iconBounds != null) gray.submat(iconBounds).clone() else gray.clone()
            val colorMask = if (iconBounds != null) fullColorMask.submat(iconBounds).clone()
                else fullColorMask.clone()
            fullColorMask.release()
            val edge = Mat()
            val edgeMask = Mat()
            Imgproc.Canny(preparedGray, edge, 45.0, 130.0)
            Imgproc.dilate(edge, edgeMask, Imgproc.getStructuringElement(
                Imgproc.MORPH_RECT, Size(3.0, 3.0)
            ))
            val scales = if (smallHud) floatArrayOf(0.65f, 0.85f, 1.0f, 1.25f, 1.55f)
                else floatArrayOf(0.35f, 0.48f, 0.62f, 0.78f, 0.95f, 1.15f, 1.4f, 1.7f, 2.0f)
            val variants = scales.toList().map { scale ->
                val width = (preparedGray.cols() * scale).toInt().coerceAtLeast(if (smallHud) 4 else 6)
                val height = (preparedGray.rows() * scale).toInt().coerceAtLeast(if (smallHud) 4 else 6)
                val targetSize = Size(width.toDouble(), height.toDouble())
                val variantGray = Mat()
                val variantEdge = Mat()
                val variantEdgeMask = Mat()
                val variantColor = Mat()
                try {
                    Imgproc.resize(preparedGray, variantGray, targetSize, 0.0, 0.0,
                        if (scale < 1f) Imgproc.INTER_AREA else Imgproc.INTER_CUBIC)
                    Imgproc.resize(edge, variantEdge, targetSize, 0.0, 0.0, Imgproc.INTER_NEAREST)
                    Imgproc.resize(edgeMask, variantEdgeMask, targetSize, 0.0, 0.0, Imgproc.INTER_NEAREST)
                    Imgproc.resize(colorMask, variantColor, targetSize, 0.0, 0.0,
                        if (scale < 1f) Imgproc.INTER_AREA else Imgproc.INTER_NEAREST)
                    ScaledTemplate(variantGray, variantEdge, variantEdgeMask, variantColor, width, height)
                } catch (t: Throwable) {
                    variantGray.release(); variantEdge.release()
                    variantEdgeMask.release(); variantColor.release()
                    throw t
                }
            }
            return PreparedTemplate(
                source.id, source.name, preparedGray, edge, edgeMask, colorMask,
                source, smallHud, variants
            )
        } finally {
            rgba.release()
            gray.release()
        }
    }

    /**
     * Mencari komponen ikon tengkorak pada crop referensi. Pada HUD game ikon
     * berbentuk terang, relatif membulat, dan berada di atas angka point.
     * Komponen angka/teks di bawahnya sengaja tidak ikut menjadi template.
     */
    private fun findBrightSkullBounds(colorMask: Mat): Rect? {
        if (colorMask.empty() || colorMask.cols() < 12 || colorMask.rows() < 12) return null
        val binary = colorMask.clone()
        val labels = Mat()
        val stats = Mat()
        val centroids = Mat()
        try {
            // Color mask sudah mencakup ikon putih dan kuning #DEA959.
            val count = Imgproc.connectedComponentsWithStats(
                binary, labels, stats, centroids, 8, org.opencv.core.CvType.CV_32S
            )
            var best: Rect? = null
            var bestScore = 0.0
            for (i in 1 until count) {
                val x = stats.get(i, Imgproc.CC_STAT_LEFT)[0].toInt()
                val y = stats.get(i, Imgproc.CC_STAT_TOP)[0].toInt()
                val w = stats.get(i, Imgproc.CC_STAT_WIDTH)[0].toInt()
                val h = stats.get(i, Imgproc.CC_STAT_HEIGHT)[0].toInt()
                val area = stats.get(i, Imgproc.CC_STAT_AREA)[0]
                if (w < 7 || h < 7 || area < 35.0) continue
                val aspect = w.toFloat() / h.toFloat()
                val fill = area / (w.toDouble() * h.toDouble())
                val centerY = (y + h / 2f) / colorMask.rows().toFloat()
                if (aspect !in 0.48f..1.35f || fill < 0.18 || centerY > 0.88f) continue
                val boxAreaRatio = (w.toDouble() * h) / (colorMask.cols().toDouble() * colorMask.rows())
                if (boxAreaRatio > 0.78) continue
                val shapePenalty = 1.0 - (abs(aspect - 0.84f).toDouble() * 0.35)
                val score = area * shapePenalty * (1.0 - centerY.toDouble() * 0.12)
                if (score > bestScore) {
                    bestScore = score
                    best = Rect(x, y, w, h)
                }
            }
            val bounds = best ?: return null
            // Jika hampir seluruh gambar adalah ikon, pertahankan crop penuh.
            val ratio = (bounds.width.toDouble() * bounds.height) /
                (colorMask.cols().toDouble() * colorMask.rows())
            if (ratio > 0.62) return Rect(0, 0, colorMask.cols(), colorMask.rows())
            val padX = max(1, bounds.width / 14)
            val padY = max(1, bounds.height / 14)
            val left = (bounds.x - padX).coerceAtLeast(0)
            val top = (bounds.y - padY).coerceAtLeast(0)
            val right = (bounds.x + bounds.width + padX).coerceAtMost(colorMask.cols())
            val bottom = (bounds.y + bounds.height + padY).coerceAtMost(colorMask.rows())
            return Rect(left, top, right - left, bottom - top)
        } finally {
            binary.release()
            labels.release()
            stats.release()
            centroids.release()
        }
    }

    // Mask warna toleran untuk HUD kill: putih dan kuning sekitar #DEA959.
    // HSV diberi rentang lebar agar kompresi video tidak menggagalkan deteksi.
    private fun bitmapToColorMask(bitmap: Bitmap): Mat {
        val rgba = Mat()
        val rgb = Mat()
        val hsv = Mat()
        val white = Mat()
        val yellow = Mat()
        val combined = Mat()
        try {
            Utils.bitmapToMat(bitmap, rgba)
            Imgproc.cvtColor(rgba, rgb, Imgproc.COLOR_RGBA2RGB)
            Imgproc.cvtColor(rgb, hsv, Imgproc.COLOR_RGB2HSV)
            // Ambang sedikit lebih toleran terhadap kompresi/fade animasi HUD.
            // Warna tetap dibatasi saturasi sehingga latar gelap/abu tidak lolos.
            Core.inRange(hsv, Scalar(0.0, 0.0, 125.0), Scalar(180.0, 115.0, 255.0), white)
            Core.inRange(hsv, Scalar(10.0, 30.0, 55.0), Scalar(43.0, 255.0, 255.0), yellow)
            Core.bitwise_or(white, yellow, combined)
            return combined.clone()
        } finally {
            rgba.release(); rgb.release(); hsv.release()
            white.release(); yellow.release(); combined.release()
        }
    }

    private fun createSkullRoi(frame: Bitmap): Triple<Mat, Mat, Pair<Int, Int>> {
        // Crop khusus ikon tengkorak. Kotak angka point dimulai pada y=0.67,
        // terpisah dari kotak tengkorak yang berakhir pada y=0.66.
        val left = (frame.width * SKULL_ROI_LEFT).toInt().coerceIn(0, frame.width - 1)
        val top = (frame.height * SKULL_ROI_TOP).toInt().coerceIn(0, frame.height - 1)
        val right = (frame.width * SKULL_ROI_RIGHT).toInt().coerceIn(left + 1, frame.width)
        val bottom = (frame.height * SKULL_ROI_BOTTOM).toInt().coerceIn(top + 1, frame.height)
        val crop = Bitmap.createBitmap(frame, left, top, right - left, bottom - top)
        return try {
            Triple(bitmapToGray(crop), bitmapToColorMask(crop), left to top)
        } finally {
            crop.recycle()
        }
    }

    private fun bitmapToGray(bitmap: Bitmap): Mat {
        val rgba = Mat()
        val gray = Mat()
        try {
            Utils.bitmapToMat(bitmap, rgba)
            Imgproc.cvtColor(rgba, gray, Imgproc.COLOR_RGBA2GRAY)
            return gray
        } finally {
            rgba.release()
        }
    }

    /**
     * Filter kandidat LANGSUNG pada frame gameplay, bukan hanya pada gambar referensi.
     * Komponen terang yang terlalu kecil/besar, terlalu pipih/memanjang, atau memiliki
     * proporsi berbeda dari ikon referensi tidak diteruskan ke template matching.
     * Morphological close menyatukan bagian ikon yang terputus akibat kompresi video.
     */
    private fun hasPlausibleSkullComponent(
        colorMask: Mat,
        template: PreparedTemplate
    ): Boolean {
        if (colorMask.empty() || template.gray.empty()) return false

        val closed = Mat()
        val labels = Mat()
        val stats = Mat()
        val centroids = Mat()
        val kernel = Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(3.0, 3.0))
        try {
            Imgproc.morphologyEx(colorMask, closed, Imgproc.MORPH_CLOSE, kernel)
            val count = Imgproc.connectedComponentsWithStats(
                closed, labels, stats, centroids, 8, org.opencv.core.CvType.CV_32S
            )
            val refW = template.gray.cols().toFloat().coerceAtLeast(1f)
            val refH = template.gray.rows().toFloat().coerceAtLeast(1f)
            val refAspect = refW / refH
            val refArea = refW * refH

            for (i in 1 until count) {
                val x = stats.get(i, Imgproc.CC_STAT_LEFT)[0].toInt()
                val y = stats.get(i, Imgproc.CC_STAT_TOP)[0].toInt()
                val w = stats.get(i, Imgproc.CC_STAT_WIDTH)[0].toInt()
                val h = stats.get(i, Imgproc.CC_STAT_HEIGHT)[0].toInt()
                val area = stats.get(i, Imgproc.CC_STAT_AREA)[0].toFloat()
                if (w < 5 || h < 5 || area < 12f) continue

                val aspect = w.toFloat() / h.toFloat()
                val aspectRatio = aspect / refAspect.coerceAtLeast(0.1f)
                // Skala aktual objek harus masuk rentang realistis relatif template.
                val scaleW = w / refW
                val scaleH = h / refH
                if (scaleW !in 0.42f..1.85f || scaleH !in 0.42f..1.85f) continue
                if (aspectRatio !in 0.52f..1.92f) continue

                val fill = area / (w.toFloat() * h.toFloat()).coerceAtLeast(1f)
                if (fill !in 0.10f..0.96f) continue

                // Batas posisi tambahan: kandidat harus berada di dalam kotak HUD
                // ikon, bukan sekadar satu garis/fragmen di tepi crop.
                val centerX = (x + w / 2f) / colorMask.cols().toFloat()
                val centerY = (y + h / 2f) / colorMask.rows().toFloat()
                if (centerX !in 0.08f..0.92f || centerY !in 0.08f..0.92f) continue

                val areaRatio = area / refArea.coerceAtLeast(1f)
                if (areaRatio !in 0.12f..3.4f) continue
                return true
            }
            return false
        } finally {
            closed.release()
            labels.release()
            stats.release()
            centroids.release()
            kernel.release()
        }
    }

    private fun findBest(
        frameGray: Mat,
        frameColorMask: Mat,
        template: PreparedTemplate
    ): Candidate {
        var best = Candidate(-1f)
        if (frameGray.empty() || template.variants.isEmpty()) return best

        val frameEdges = Mat()
        Imgproc.Canny(frameGray, frameEdges, 45.0, 130.0)
        try {
            // Semua ukuran template sudah disiapkan sekali sebelum pemindaian.
            // Tidak ada resize template berulang pada setiap frame.
            template.variants.forEach { variant ->
                if (variant.width > frameGray.cols() || variant.height > frameGray.rows()) return@forEach
                val grayResult = Mat()
                val edgeResult = Mat()
                val normalizedGray = Mat()
                val combinedResult = Mat()
                val colorResult = Mat()
                try {
                    Imgproc.matchTemplate(frameGray, variant.gray, grayResult, Imgproc.TM_CCOEFF_NORMED)
                    var grayExtrema = Core.minMaxLoc(grayResult)
                    var grayUsesCorrelation = false
                    if (grayExtrema.maxVal < 0.0 || grayExtrema.maxVal.isNaN()) {
                        Imgproc.matchTemplate(frameGray, variant.gray, grayResult, Imgproc.TM_CCORR_NORMED)
                        grayExtrema = Core.minMaxLoc(grayResult)
                        grayUsesCorrelation = true
                    }

                    val hasEdges = !variant.edge.empty() && Core.countNonZero(variant.edge) >= 4
                    if (hasEdges) {
                        // TM_CCORR_NORMED mendukung mask OpenCV; CCOEFF_NORMED tidak.
                        Imgproc.matchTemplate(frameEdges, variant.edge, edgeResult,
                            Imgproc.TM_CCORR_NORMED, variant.edgeMask)
                        if (grayUsesCorrelation) {
                            grayResult.copyTo(normalizedGray)
                        } else {
                            Core.add(grayResult, Scalar(1.0), normalizedGray)
                            Core.multiply(normalizedGray, Scalar(0.5), normalizedGray)
                        }

                        if (!variant.colorMask.empty() && Core.countNonZero(variant.colorMask) >= 4) {
                            Imgproc.matchTemplate(frameColorMask, variant.colorMask, colorResult,
                                Imgproc.TM_CCORR_NORMED)
                            Core.addWeighted(normalizedGray, 0.45, edgeResult, 0.35, 0.0, combinedResult)
                            Core.addWeighted(combinedResult, 1.0, colorResult, 0.20, 0.0, combinedResult)
                        } else {
                            Core.addWeighted(normalizedGray, 0.55, edgeResult, 0.45, 0.0, combinedResult)
                        }
                        val extrema = Core.minMaxLoc(combinedResult)
                        val score = (extrema.maxVal * 100.0).toFloat().coerceIn(0f, 100f)
                        if (score > best.score) {
                            best = Candidate(score, extrema.maxLoc.x.toInt(), extrema.maxLoc.y.toInt(),
                                variant.width, variant.height)
                        }
                    } else {
                        val score = (grayExtrema.maxVal * 100.0).toFloat().coerceIn(0f, 100f)
                        if (score > best.score) {
                            best = Candidate(score, grayExtrema.maxLoc.x.toInt(), grayExtrema.maxLoc.y.toInt(),
                                variant.width, variant.height)
                        }
                    }
                } finally {
                    grayResult.release()
                    edgeResult.release()
                    normalizedGray.release()
                    combinedResult.release()
                    colorResult.release()
                }
            }
        } finally {
            frameEdges.release()
        }
        return best
    }
}
