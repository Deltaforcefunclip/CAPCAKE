package com.kanzz.editor

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.Crop
import androidx.media3.effect.ScaleAndRotateTransformation
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.Transformer
import java.io.File
import java.io.FileInputStream

/**
 * Creates a standalone, trimmed video for the manual Picsart workflow.
 * Chroma key is deliberately never included in this render.
 */
@UnstableApi
internal object PicsartOverlayClipRenderer {

    fun render(
        context: Context,
        clip: OverlayVideoClip,
        onCompleted: (Uri) -> Unit,
        onError: (String) -> Unit
    ) {
        if (clip.isImage) {
            onError("GS hanya mendukung klip video, bukan gambar.")
            return
        }
        if (clip.durationMs <= 0L) {
            onError("Durasi klip overlay tidak valid.")
            return
        }

        val sourceUri = runCatching { Uri.parse(clip.sourceUri) }.getOrNull()
        if (sourceUri == null || sourceUri == Uri.EMPTY) {
            onError("Sumber video klip ini tidak valid.")
            return
        }

        val startMs = clip.sourceStartMs.coerceAtLeast(0L)
        val endMs = startMs + clip.durationMs.coerceAtLeast(1L)
        val mediaItem = MediaItem.Builder()
            .setUri(sourceUri)
            .setClippingConfiguration(
                MediaItem.ClippingConfiguration.Builder()
                    .setStartPositionMs(startMs)
                    .setEndPositionMs(endMs)
                    .build()
            )
            .build()

        val videoEffects = mutableListOf<androidx.media3.common.Effect>()
        val cropLeft = -1f + 2f * clip.cropLeft.coerceIn(0f, 0.97f)
        val cropRight = 1f - 2f * clip.cropRight.coerceIn(0f, 0.97f)
        val cropBottom = -1f + 2f * clip.cropBottom.coerceIn(0f, 0.97f)
        val cropTop = 1f - 2f * clip.cropTop.coerceIn(0f, 0.97f)
        if (cropLeft < cropRight && cropBottom < cropTop &&
            (clip.cropLeft > 0f || clip.cropTop > 0f || clip.cropRight > 0f || clip.cropBottom > 0f)
        ) {
            videoEffects.add(Crop(cropLeft, cropRight, cropBottom, cropTop))
        }
        if (kotlin.math.abs(clip.transformScale - 1f) > 0.001f ||
            kotlin.math.abs(clip.rotationDegrees % 360f) > 0.001f
        ) {
            videoEffects.add(
                ScaleAndRotateTransformation.Builder()
                    .setScale(clip.transformScale.coerceIn(0.2f, 4f), clip.transformScale.coerceIn(0.2f, 4f))
                    .setRotationDegrees(clip.rotationDegrees)
                    .build()
            )
        }

        val editedItem = EditedMediaItem.Builder(mediaItem)
            .setEffects(Effects(emptyList(), videoEffects))
            .build()
        val output = File(context.cacheDir, "picsart-overlay-${clip.id}-${System.currentTimeMillis()}.mp4")
        val appContext = context.applicationContext

        val listener = object : Transformer.Listener {
            override fun onCompleted(composition: androidx.media3.transformer.Composition, exportResult: ExportResult) {
                runCatching {
                    val values = ContentValues().apply {
                        put(MediaStore.Video.Media.DISPLAY_NAME, "CAPCAKE-GS-${System.currentTimeMillis()}.mp4")
                        put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                        if (Build.VERSION.SDK_INT >= 29) {
                            put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/CAPCAKE/Picsart")
                            put(MediaStore.Video.Media.IS_PENDING, 1)
                        }
                    }
                    val destination = appContext.contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
                        ?: error("Tidak dapat membuat file video sementara.")
                    appContext.contentResolver.openOutputStream(destination, "w").use { stream ->
                        requireNotNull(stream) { "Tidak dapat membuka penyimpanan video." }
                        FileInputStream(output).use { input -> input.copyTo(stream) }
                    }
                    if (Build.VERSION.SDK_INT >= 29) {
                        val ready = ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }
                        appContext.contentResolver.update(destination, ready, null, null)
                    }
                    output.delete()
                    onCompleted(destination)
                }.onFailure {
                    output.delete()
                    onError(it.message ?: "Gagal menyimpan hasil render klip.")
                }
            }

            override fun onError(
                composition: androidx.media3.transformer.Composition,
                exportResult: ExportResult,
                exportException: ExportException
            ) {
                output.delete()
                onError(exportException.message ?: "Render klip untuk Picsart gagal.")
            }
        }

        runCatching {
            Transformer.Builder(appContext)
                .addListener(listener)
                .build()
                .start(editedItem, output.absolutePath)
        }.onFailure {
            output.delete()
            onError(it.message ?: "Tidak dapat memulai render klip.")
        }
    }
}
