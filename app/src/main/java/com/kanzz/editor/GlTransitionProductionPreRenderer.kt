package com.kanzz.editor

import android.content.Context
import androidx.media3.common.util.UnstableApi
import androidx.media3.transformer.Composition
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.Transformer
import java.io.File

/**
 * Renders transition-only intermediate MP4s required by production assembly.
 * Renders are serialized so only one GL transition pipeline is active at once.
 * Audio and final FPS aggregation remain in the final production composition.
 */
@UnstableApi
class GlTransitionProductionPreRenderer(
    context: Context,
    private val cacheDirectory: File,
    private val requests: List<GlTransitionProductionRenderRequest>,
    private val onProgress: (completed: Int, total: Int) -> Unit = { _, _ -> },
    private val onCompleted: (Map<String, File>) -> Unit,
    private val onFailed: (String, Throwable?) -> Unit
) {
    private val appContext = context.applicationContext
    private val completedFiles = linkedMapOf<String, File>()
    private var requestIndex = 0
    private var activeTransformer: Transformer? = null
    private var started = false
    private var finished = false

    @Synchronized
    fun start() {
        if (started || finished) return
        started = true
        if (requests.map { it.assetKey }.toSet().size != requests.size ||
            requests.any {
                it.assetKey.isBlank() || it.outputWidth < 2 ||
                    it.outputHeight < 2 || it.durationMs <= 0L
            }
        ) {
            fail("Daftar render transisi tidak valid.", null)
            return
        }
        if (!cacheDirectory.exists() && !cacheDirectory.mkdirs()) {
            fail("Tidak dapat membuat folder sementara untuk GL Transition.", null)
            return
        }
        renderNext()
    }

    @Synchronized
    fun cancel() {
        if (finished) return
        finished = true
        activeTransformer?.cancel()
        activeTransformer = null
        completedFiles.values.forEach { it.delete() }
        completedFiles.clear()
    }

    private fun renderNext() {
        // Never invoke client callbacks while holding this object's monitor.
        // A callback may update UI, cancel the queue, or start final assembly.
        val request: GlTransitionProductionRenderRequest?
        val completedResult: Map<String, File>?
        synchronized(this) {
            if (finished) return
            if (requestIndex >= requests.size) {
                finished = true
                request = null
                completedResult = completedFiles.toMap()
            } else {
                request = requests[requestIndex]
                completedResult = null
            }
        }

        if (completedResult != null) {
            onProgress(requests.size, requests.size)
            onCompleted(completedResult)
            return
        }
        val currentRequest = request ?: return
        val currentIndex = synchronized(this) { requestIndex }
        val output = File(
            cacheDirectory,
            "capcake_transition_${currentIndex}_${currentRequest.assetKey.hashCode().toUInt().toString(16)}.mp4"
        )
        if (output.exists() && !output.delete()) {
            fail("Tidak dapat mengganti file sementara transisi.", null)
            return
        }

        val composition = try {
            buildComposition(currentRequest)
        } catch (error: Exception) {
            fail("Gagal menyiapkan render GL Transition.", error)
            return
        }

        val listener = object : Transformer.Listener {
            override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                val progress: Int
                synchronized(this@GlTransitionProductionPreRenderer) {
                    if (finished) {
                        output.delete()
                        return
                    }
                    activeTransformer = null
                    if (!output.isFile || output.length() <= 0L) {
                        fail("Render GL Transition selesai tanpa file video yang valid.", null)
                        return
                    }
                    completedFiles[currentRequest.assetKey] = output
                    requestIndex++
                    progress = requestIndex
                }
                onProgress(progress, requests.size)
                renderNext()
            }

            override fun onError(
                composition: Composition,
                exportResult: ExportResult,
                exportException: ExportException
            ) {
                synchronized(this@GlTransitionProductionPreRenderer) {
                    if (finished) return
                    activeTransformer = null
                    output.delete()
                    fail(
                        "Render GL Transition gagal pada ${currentRequest.assetKey}: " +
                            (exportException.cause?.message ?: exportException.message.orEmpty()),
                        exportException
                    )
                }
            }
        }

        try {
            val transformer = Transformer.Builder(appContext)
                .setVideoMimeType("video/avc")
                .addListener(listener)
                .build()
            synchronized(this) {
                if (finished) return
                activeTransformer = transformer
            }
            transformer.start(composition, output.absolutePath)
        } catch (error: Exception) {
            output.delete()
            fail("Tidak dapat memulai render GL Transition.", error)
        }
    }

    private fun buildComposition(
        request: GlTransitionProductionRenderRequest
    ): Composition = GlTransitionFadeComposition.buildForAdjacentClips(
        outgoing = request.edit.outgoingClip,
        incoming = request.edit.incomingClip,
        outputWidth = request.outputWidth,
        outputHeight = request.outputHeight,
        requestedDurationMs = request.durationMs,
        targetFps = null,
        mappedEffects = request.mappedEffects,
        outgoingGeometry = request.outgoingGeometry,
        incomingGeometry = request.incomingGeometry
    )

    @Synchronized
    private fun fail(message: String, error: Throwable?) {
        if (finished) return
        finished = true
        activeTransformer?.cancel()
        activeTransformer = null
        completedFiles.values.forEach { it.delete() }
        completedFiles.clear()
        onFailed(message, error)
    }
}
