package com.kanzz.editor

import android.content.ContentValues
import android.net.Uri
import android.media.MediaMetadataRetriever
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
    private fun startFullTimelineRender(preserveAudio: Boolean) {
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
            val first = GlTransitionFadeComposition.buildForAdjacentClips(outgoing, incoming, size.first, size.second, plan.durationMs)
            val second = GlTransitionThreeSegmentComposition.build(outgoing, incoming, plan, segments, Uri.fromFile(transitionFile), size.first, size.second, preserveAudio)
            fun launchStage(comp: androidx.media3.transformer.Composition, file: File, label: String, next: () -> Unit) {
                val listener = object : Transformer.Listener {
                    override fun onCompleted(composition: androidx.media3.transformer.Composition, exportResult: ExportResult) { transformer = null; next() }
                    override fun onError(composition: androidx.media3.transformer.Composition, exportResult: ExportResult, exportException: ExportException) { transformer = null; transitionFile.delete(); finalFile.delete(); status.text = label + " gagal: " + exportException.message }
                }
                transformer = Transformer.Builder(this).addListener(listener).build()
                transformer?.start(comp, file.absolutePath)
            }
            status.text = "Tahap 1/2: render transisi GL…"
            launchStage(first, transitionFile, "Render transisi") {
                status.text = "Tahap 2/2: susun timeline utuh…"
                launchStage(second, finalFile, "Susun timeline") {
                    try {
                        val outputName = if (preserveAudio) "CUPCAKE_GL_Timeline_Audio_Test.mp4" else "CUPCAKE_GL_Timeline_Full_Test.mp4"
                        val saved = publishToMovies(finalFile, outputName)
                        transitionFile.delete()
                        status.text = (if (preserveAudio) "UJI TIMELINE + AUDIO BERHASIL" else "UJI TIMELINE BERHASIL") + "\nTersimpan: " + saved + "\nDurasi target: " + segments.totalDurationMs + " ms."
                    } catch (e: Exception) { status.text = "Gagal menyimpan: " + e.message }
                }
            }
        } catch (e: Exception) { transformer = null; status.text = "Gagal memulai: " + e.message }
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
