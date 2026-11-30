package com.kanzz.editor

import android.content.ContentValues
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.net.Uri
import android.media.MediaMetadataRetriever
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.metrics.LogSessionId
import android.util.Rational
import androidx.media3.common.Format
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.DefaultGlFrameProcessor
import androidx.media3.transformer.Codec
import androidx.media3.transformer.DefaultEncoderFactory
import androidx.media3.transformer.VideoFrameAggregationParameters
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.media3.common.MediaItem
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.Transformer
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.Composition
import androidx.media3.transformer.Effects
import androidx.media3.common.C
import java.io.File

/**
 * Debug-only on-device proof harness for the isolated two-input GL Fade.
 * It is intentionally excluded from release source sets and production export.
 */
class GlTransitionDiagnosticActivity : AppCompatActivity() {
    private var outgoingUri: Uri? = null
    private var incomingUri: Uri? = null
    private var transformer: Transformer? = null
    private lateinit var status: TextView

    private val outgoingPicker = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            outgoingUri = uri
            persistReadPermission(uri)
            updateStatus()
        }
    }

    private val incomingPicker = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            incomingUri = uri
            persistReadPermission(uri)
            updateStatus()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        title = "CUPCAKE GL Fade Test"
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 24, 24, 24)
        }
        status = TextView(this).apply { textSize = 15f }
        root.addView(status, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ))
        root.addView(actionButton("Pilih video keluar") { outgoingPicker.launch(arrayOf("video/*")) })
        root.addView(actionButton("Pilih video masuk") { incomingPicker.launch(arrayOf("video/*")) })
        root.addView(actionButton("Render GL Fade (rasio video keluar)") { startRender() })
        root.addView(actionButton("Uji timeline utuh: sebelum + transisi + sesudah") { startFullTimelineRender(false) })
        root.addView(actionButton("Uji timeline utuh + audio asli") { startFullTimelineRender(true) })
        root.addView(actionButton("Uji transisi + overlay + teks") { startTimelineWithVisualLayers() })
        root.addView(actionButton("Uji FPS ekspor 60 FPS") { startFullTimelineRender(true, 60) })
        root.addView(actionButton("Batalkan render") {
            transformer?.cancel()
            transformer = null
            status.text = "Render dibatalkan."
        })
        setContentView(root)
        updateStatus()
    }

    private fun actionButton(label: String, action: () -> Unit) =
        Button(this).apply {
            text = label
            setOnClickListener { action() }
        }

    private fun persistReadPermission(uri: Uri) {
        try {
            contentResolver.takePersistableUriPermission(
                uri, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION
            )
        } catch (_: Exception) {
            // Some document providers grant a temporary read permission only.
        }
    }

    private fun updateStatus() {
        status.text = "Video keluar: ${if (outgoingUri == null) "belum dipilih" else "siap"}\n" +
            "Video masuk: ${if (incomingUri == null) "belum dipilih" else "siap"}\n" +
            "Pilih dua video, lalu jalankan render. Gunakan video minimal 1 detik."
    }

    private fun startRender() {
        val from = outgoingUri
        val to = incomingUri
        if (from == null || to == null) {
            status.text = "Pilih kedua video terlebih dahulu."
            return
        }
        if (transformer != null) {
            status.text = "Render sedang berjalan."
            return
        }

        val temp = File(cacheDir, "cupcake_gl_fade_test.mp4")
        temp.delete()
        try {
            val (outputWidth, outputHeight) = resolveOutputSize(from)
            val composition = GlTransitionFadeComposition.build(
                outgoing = MediaItem.fromUri(from).buildUpon()
                    .setClippingConfiguration(
                        MediaItem.ClippingConfiguration.Builder()
                            .setStartPositionMs(0).setEndPositionMs(1_000).build()
                    ).build(),
                incoming = MediaItem.fromUri(to).buildUpon()
                    .setClippingConfiguration(
                        MediaItem.ClippingConfiguration.Builder()
                            .setStartPositionMs(0).setEndPositionMs(1_000).build()
                    ).build(),
                outputWidth = outputWidth,
                outputHeight = outputHeight,
                transitionDurationUs = 1_000_000L
            )
            val listener = object : Transformer.Listener {
                override fun onCompleted(composition: androidx.media3.transformer.Composition,
                                          exportResult: ExportResult) {
                    transformer = null
                    try {
                        val saved = publishToMovies(temp)
                        status.text = "RENDER BERHASIL\nVideo tersimpan: $saved\n" +
                            "Periksa apakah video berubah dari klip keluar ke klip masuk."
                    } catch (e: Exception) {
                        status.text = "Render selesai, tetapi penyimpanan ke Galeri gagal: ${e.message}\n" +
                            "File sementara: ${temp.absolutePath}"
                    }
                }

                override fun onError(composition: androidx.media3.transformer.Composition,
                                     exportResult: ExportResult,
                                     exportException: ExportException) {
                    transformer = null
                    status.text = "RENDER GAGAL\n${exportException.message}\n" +
                        exportException.cause?.toString().orEmpty()
                    temp.delete()
                }
            }
            transformer = Transformer.Builder(this).addListener(listener).build()
            status.text = "Render GL Fade ${outputWidth} × ${outputHeight} sedang berjalan…"
            transformer?.start(composition, temp.absolutePath)
        } catch (e: Exception) {
            transformer = null
            status.text = "Gagal memulai render: ${e.message}"
            temp.delete()
        }
    }


    /**
     * Uses the outgoing clip's display aspect ratio for the diagnostic canvas.
     * This avoids forcing 3:4, 4:3, or landscape sources into a 9:16 output.
     * The longest output edge is capped at 1280 and both dimensions are even.
     */
    private fun startFullTimelineRender(preserveAudio: Boolean, targetFps: Int? = null) {
        val from = outgoingUri
        val to = incomingUri
        if (from == null || to == null) { status.text = "Pilih kedua video terlebih dahulu."; return }
        if (transformer != null) { status.text = "Render sedang berjalan."; return }
        val transitionFile = File(cacheDir, "cupcake_gl_timeline_transition.mp4")
        val finalFile = File(cacheDir, if (preserveAudio) "cupcake_gl_timeline_audio_full.mp4" else "cupcake_gl_timeline_full.mp4")
        transitionFile.delete(); finalFile.delete()
        try {
            val fromDuration = readDurationMs(from)
            val toDuration = readDurationMs(to)
            val clipDuration = minOf(fromDuration, toDuration, 3000L)
            if (clipDuration < 1100L) { status.text = "Kedua video minimal 1,1 detik."; return }
            val outgoing = VideoClip(sourceUri = from.toString(), sourceStartMs = 0L, durationMs = clipDuration, sourceDurationMs = fromDuration)
            val incoming = VideoClip(sourceUri = to.toString(), sourceStartMs = 0L, durationMs = clipDuration, sourceDurationMs = toDuration, timelineStartMs = outgoing.timelineEndMs)
            val transition = VideoTransition(leftClipId = outgoing.id, rightClipId = incoming.id, durationMs = 1000L, glTransitionName = "Fade")
            val plan = requireNotNull(GlTransitionExportPlanner.plan(outgoing, incoming, transition))
            val segments = requireNotNull(GlTransitionRenderSegmentPlanner.plan(outgoing, incoming, plan))
            val size = resolveOutputSize(from)
            val outputAspect = size.first.toFloat() / size.second.toFloat()
            val outgoingGeometry = resolveClipGeometry(outgoing, from, outputAspect)
            val incomingGeometry = resolveClipGeometry(incoming, to, outputAspect)
                ?: error("Tidak dapat membaca geometri video masuk")
            if (outgoingGeometry == null) error("Tidak dapat membaca geometri video keluar")
            // Keep the intermediate GL transition at its native/default cadence. Applying target-FPS
            // aggregation here can trigger Media3 frame-processing errors before final assembly.
            val first = GlTransitionFadeComposition.buildForAdjacentClips(
                outgoing, incoming, size.first, size.second, plan.durationMs,
                outgoingGeometry = outgoingGeometry,
                incomingGeometry = incomingGeometry
            )
            val second = GlTransitionThreeSegmentComposition.build(
                outgoing, incoming, plan, segments, Uri.fromFile(transitionFile),
                size.first, size.second, preserveAudio, targetFps,
                outgoingGeometry = outgoingGeometry,
                incomingGeometry = incomingGeometry
            )
            fun launchStage(comp: androidx.media3.transformer.Composition, file: File, label: String, applyTargetFps: Boolean, next: () -> Unit) {
                val listener = object : Transformer.Listener {
                    override fun onCompleted(composition: androidx.media3.transformer.Composition, exportResult: ExportResult) { transformer = null; next() }
                    override fun onError(composition: androidx.media3.transformer.Composition, exportResult: ExportResult, exportException: ExportException) { transformer = null; transitionFile.delete(); finalFile.delete(); status.text = label + " gagal: " + exportException.message + "\nPenyebab: " + (exportException.cause?.toString() ?: "tidak tersedia") }
                }
                transformer = if (applyTargetFps && targetFps != null) buildFpsDiagnosticTransformer(targetFps, listener) else Transformer.Builder(this).addListener(listener).build()
                transformer?.start(comp, file.absolutePath)
            }
            status.text = "Tahap 1/2: render transisi GL…"
            launchStage(first, transitionFile, "Render transisi", false) {
                status.text = "Tahap 2/2: susun timeline utuh…"
                launchStage(second, finalFile, "Susun timeline", true) {
                    try {
                        val outputName = if (targetFps != null) "CUPCAKE_GL_Timeline_60FPS_Test.mp4" else if (preserveAudio) "CUPCAKE_GL_Timeline_Audio_Test.mp4" else "CUPCAKE_GL_Timeline_Full_Test.mp4"
                        val measuredFps = if (targetFps != null) measureVideoFrameRate(finalFile) else null
                        val saved = publishToMovies(finalFile, outputName)
                        transitionFile.delete()
                        status.text = (if (targetFps != null) "UJI FPS SELESAI" else if (preserveAudio) "UJI TIMELINE + AUDIO BERHASIL" else "UJI TIMELINE BERHASIL") + "\nTersimpan: " + saved + "\nDurasi target: " + segments.totalDurationMs + " ms." + if (targetFps != null) "\nFPS target: $targetFps\nFPS terukur: ${measuredFps?.let { String.format(java.util.Locale.US, "%.2f", it) } ?: "tidak terbaca"}" else ""
                    } catch (e: Exception) { status.text = "Gagal menyimpan: " + e.message }
                }
            }
        } catch (e: Exception) { transformer = null; status.text = "Gagal memulai: " + e.message }
    }

    @OptIn(UnstableApi::class)
    private fun buildFpsDiagnosticTransformer(
        targetFps: Int,
        listener: Transformer.Listener
    ): Transformer {
        require(targetFps in 1..120)
        val defaultFactory = DefaultEncoderFactory.Builder(this)
            .setEnableFallback(true)
            .build()
        val encoderFactory = object : Codec.EncoderFactory {
            override fun createForAudioEncoding(format: Format, logSessionId: LogSessionId?): Codec =
                defaultFactory.createForAudioEncoding(format, logSessionId)

            override fun createForVideoEncoding(format: Format, logSessionId: LogSessionId?): Codec {
                val requested = format.buildUpon().setFrameRate(targetFps.toFloat()).build()
                return defaultFactory.createForVideoEncoding(requested, logSessionId)
            }

            override fun audioNeedsEncoding(): Boolean = defaultFactory.audioNeedsEncoding()
            override fun videoNeedsEncoding(): Boolean = defaultFactory.videoNeedsEncoding()
        }
        return Transformer.Builder(this)
            .setEncoderFactory(encoderFactory)
            .setVideoMimeType("video/avc")
            .setFrameProcessorFactory(DefaultGlFrameProcessor.Factory.Builder(this).build())
            .addListener(listener)
            .build()
    }

    private fun measureVideoFrameRate(file: File): Double? {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(file.absolutePath)
            val track = (0 until extractor.trackCount).firstOrNull { index ->
                extractor.getTrackFormat(index).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true
            } ?: return null
            extractor.selectTrack(track)
            var count = 0L
            var firstUs = -1L
            var lastUs = -1L
            while (true) {
                val timeUs = extractor.sampleTime
                if (timeUs < 0L) break
                if (firstUs < 0L) firstUs = timeUs
                lastUs = timeUs
                count++
                if (!extractor.advance()) break
            }
            if (count < 2L || lastUs <= firstUs) return null
            return (count - 1L).toDouble() * 1_000_000.0 / (lastUs - firstUs).toDouble()
        } catch (_: Exception) {
            return null
        } finally {
            extractor.release()
        }
    }

    /**
     * End-to-end diagnostic: render the proven three-part GL timeline first,
     * then composite a transparent PNG (graphic + text) above that video.
     * This is deliberately debug-only and does not touch production export.
     */
    private fun startTimelineWithVisualLayers() {
        val from = outgoingUri
        val to = incomingUri
        if (from == null || to == null) { status.text = "Pilih kedua video terlebih dahulu."; return }
        if (transformer != null) { status.text = "Render sedang berjalan."; return }
        val transitionFile = File(cacheDir, "cupcake_gl_layers_transition.mp4")
        val timelineFile = File(cacheDir, "cupcake_gl_layers_timeline.mp4")
        val overlayFile = File(cacheDir, "cupcake_gl_layers_overlay.png")
        val finalFile = File(cacheDir, "cupcake_gl_layers_final.mp4")
        listOf(transitionFile, timelineFile, overlayFile, finalFile).forEach { it.delete() }
        try {
            val fromDuration = readDurationMs(from)
            val toDuration = readDurationMs(to)
            val clipDuration = minOf(fromDuration, toDuration, 3000L)
            if (clipDuration < 1100L) { status.text = "Kedua video minimal 1,1 detik."; return }
            val outgoing = VideoClip(sourceUri = from.toString(), sourceStartMs = 0L, durationMs = clipDuration, sourceDurationMs = fromDuration)
            val incoming = VideoClip(sourceUri = to.toString(), sourceStartMs = 0L, durationMs = clipDuration, sourceDurationMs = toDuration, timelineStartMs = outgoing.timelineEndMs)
            val transition = VideoTransition(leftClipId = outgoing.id, rightClipId = incoming.id, durationMs = 1000L, glTransitionName = "Fade")
            val plan = requireNotNull(GlTransitionExportPlanner.plan(outgoing, incoming, transition))
            val segments = requireNotNull(GlTransitionRenderSegmentPlanner.plan(outgoing, incoming, plan))
            val size = resolveOutputSize(from)
            val first = GlTransitionFadeComposition.buildForAdjacentClips(outgoing, incoming, size.first, size.second, plan.durationMs)
            val second = GlTransitionThreeSegmentComposition.build(outgoing, incoming, plan, segments, Uri.fromFile(transitionFile), size.first, size.second, false)

            fun render(comp: Composition, file: File, label: String, done: () -> Unit) {
                val listener = object : Transformer.Listener {
                    override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                        transformer = null
                        done()
                    }
                    override fun onError(composition: Composition, exportResult: ExportResult, exportException: ExportException) {
                        transformer = null
                        listOf(transitionFile, timelineFile, overlayFile, finalFile).forEach { it.delete() }
                        status.text = "$label gagal: ${exportException.message}"
                    }
                }
                transformer = Transformer.Builder(this).addListener(listener).build()
                transformer?.start(comp, file.absolutePath)
            }

            status.text = "Tahap 1/3: render transisi GL…"
            render(first, transitionFile, "Render transisi") {
                status.text = "Tahap 2/3: susun timeline…"
                render(second, timelineFile, "Susun timeline") {
                    try {
                        val bitmap = Bitmap.createBitmap(size.first, size.second, Bitmap.Config.ARGB_8888)
                        val canvas = Canvas(bitmap)
                        val badge = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                            color = Color.argb(220, 20, 150, 80)
                        }
                        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                            color = Color.WHITE
                            textSize = (size.second * 0.055f).coerceIn(24f, 64f)
                            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                            setShadowLayer(4f, 2f, 2f, Color.BLACK)
                        }
                        val left = size.first * 0.06f
                        val top = size.second * 0.08f
                        val right = size.first * 0.94f
                        val bottom = top + size.second * 0.17f
                        canvas.drawRoundRect(left, top, right, bottom, 24f, 24f, badge)
                        canvas.drawText("CUPCAKE GL OVERLAY", left + 24f, top + size.second * 0.065f, textPaint)
                        canvas.drawText("TEKS DI ATAS TRANSISI", left + 24f, top + size.second * 0.125f, textPaint)
                        java.io.FileOutputStream(overlayFile).use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
                        bitmap.recycle()

                        val durationMs = segments.totalDurationMs.coerceAtLeast(1L)
                        val image = MediaItem.Builder().setUri(Uri.fromFile(overlayFile)).setImageDurationMs(durationMs).build()
                        val overlayEdited = EditedMediaItem.Builder(image).setFrameRate(30).setRemoveAudio(true).build()
                        val overlaySequence = EditedMediaItemSequence.Builder(setOf(C.TRACK_TYPE_VIDEO)).addItem(overlayEdited).build()
                        val backgroundItem = EditedMediaItem.Builder(MediaItem.fromUri(Uri.fromFile(timelineFile))).setRemoveAudio(true).build()
                        val backgroundSequence = EditedMediaItemSequence.Builder(setOf(C.TRACK_TYPE_VIDEO)).addItem(backgroundItem).build()
                        val layer = OverlayCompositorLayer(
                            scaleX = 1f, scaleY = 1f, rotationDegrees = 0f,
                            backgroundAnchorX = 0f, backgroundAnchorY = 0f,
                            activeStartTimeUs = 0L, activeEndTimeUs = durationMs * 1000L,
                            opacity = 1f
                        )
                        val composed = Composition.Builder(listOf(overlaySequence, backgroundSequence))
                            .setVideoCompositorSettings(CapcakeVideoCompositorSettings(size.first, size.second, listOf(layer)))
                            .build()
                        status.text = "Tahap 3/3: gabungkan overlay + teks di atas video…"
                        render(composed, finalFile, "Gabungkan overlay/teks") {
                            try {
                                val saved = publishToMovies(finalFile, "CUPCAKE_GL_Transition_Overlay_Text_Test.mp4")
                                listOf(transitionFile, timelineFile, overlayFile, finalFile).forEach { it.delete() }
                                status.text = "UJI TRANSISI + OVERLAY + TEKS BERHASIL\nTersimpan: $saved\nPeriksa apakah badge dan teks tetap terlihat di atas kedua klip."
                            } catch (e: Exception) {
                                status.text = "Render selesai, gagal menyimpan: ${e.message}"
                            }
                        }
                    } catch (e: Exception) {
                        status.text = "Gagal menyiapkan layer visual: ${e.message}"
                    }
                }
            }
        } catch (e: Exception) {
            transformer = null
            status.text = "Gagal memulai pengujian layer visual: ${e.message}"
        }
    }

    private fun readDurationMs(uri: Uri): Long {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(this, uri)
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
        } finally { retriever.release() }
    }

    private fun resolveOutputSize(uri: Uri): Pair<Int, Int> {
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(this, uri)
            val rawWidth = retriever.extractMetadata(
                MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH
            )?.toIntOrNull() ?: 720
            val rawHeight = retriever.extractMetadata(
                MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT
            )?.toIntOrNull() ?: 960
            val rotation = retriever.extractMetadata(
                MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION
            )?.toIntOrNull() ?: 0

            val displayWidth = if (rotation % 180 != 0) rawHeight else rawWidth
            val displayHeight = if (rotation % 180 != 0) rawWidth else rawHeight
            val safeWidth = displayWidth.coerceAtLeast(2)
            val safeHeight = displayHeight.coerceAtLeast(2)
            val scale = 1280f / maxOf(safeWidth, safeHeight)
            val width = evenDimension(safeWidth * scale)
            val height = evenDimension(safeHeight * scale)
            return width to height
        } finally {
            retriever.release()
        }
    }

    private fun resolveClipGeometry(
        clip: VideoClip,
        uri: Uri,
        outputAspect: Float
    ): GlTransitionClipGeometrySpec? {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(this, uri)
            val rawWidth = retriever.extractMetadata(
                MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH
            )?.toIntOrNull() ?: return null
            val rawHeight = retriever.extractMetadata(
                MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT
            )?.toIntOrNull() ?: return null
            val rotation = retriever.extractMetadata(
                MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION
            )?.toIntOrNull() ?: 0
            val frameWidth = if (rotation % 180 != 0) rawHeight else rawWidth
            val frameHeight = if (rotation % 180 != 0) rawWidth else rawHeight
            GlTransitionClipGeometry.build(
                clip = clip,
                frameWidth = frameWidth,
                frameHeight = frameHeight,
                outputAspect = outputAspect
            )
        } catch (_: Exception) {
            null
        } finally {
            retriever.release()
        }
    }

    private fun evenDimension(value: Float): Int =
        (value.toInt().coerceAtLeast(2) / 2) * 2

    private fun publishToMovies(source: File, displayName: String = "CUPCAKE_GL_Fade_Test.mp4"): Uri {
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, displayName)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH,
                Environment.DIRECTORY_MOVIES + "/CUPCAKE GL Test")
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }
        val uri = contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
            ?: error("MediaStore tidak dapat membuat file video")
        try {
            contentResolver.openOutputStream(uri)?.use { output ->
                source.inputStream().use { input -> input.copyTo(output) }
            } ?: error("Tidak dapat membuka output video")
            values.clear()
            values.put(MediaStore.Video.Media.IS_PENDING, 0)
            contentResolver.update(uri, values, null, null)
            return uri
        } catch (e: Exception) {
            contentResolver.delete(uri, null, null)
            throw e
        }
    }

    override fun onDestroy() {
        transformer?.cancel()
        transformer = null
        super.onDestroy()
    }
}
