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

    fun start() {
        val shouldStart = synchronized(this) {
            if (started || finished) false else {
                started = true
                true
            }
        }
        if (!shouldStart) return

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

    fun cancel() {
        val transformer: Transformer?
        val files: List<File>
        synchronized(this) {
            if (finished) return
            finished = true
            transformer = activeTransformer
            activeTransformer = null
            files = completedFiles.values.toList()
            completedFiles.clear()
        }
        transformer?.cancel()
        files.forEach { it.delete() }
    }

    private fun renderNext() {
        val request: GlTransitionProductionRenderRequest?
        val currentIndex: Int
        val completedResult: Map<String, File>?
        synchronized(this) {
            if (finished) return
            if (requestIndex >= requests.size) {
                finished = true
                request = null
                currentIndex = requestIndex
                completedResult = completedFiles.toMap()
            } else {
                currentIndex = requestIndex
                request = requests[currentIndex]
                completedResult = null
            }
        }

        if (completedResult != null) {
            onProgress(requests.size, requests.size)
            onCompleted(completedResult)
            return
        }
        val currentRequest = request ?: return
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
                var progress: Int? = null
                var missingOutput = false
                synchronized(this@GlTransitionProductionPreRenderer) {
                    if (finished) {
                        output.delete()
                        return
                    }
                    activeTransformer = null
                    if (!output.isFile || output.length() <= 0L) {
                        missingOutput = true
                    } else {
                        completedFiles[currentRequest.assetKey] = output
                        requestIndex++
                        progress = requestIndex
                    }
                }
                if (missingOutput) {
                    fail("Render GL Transition selesai tanpa file video yang valid.", null)
                    return
                }
                progress?.let { onProgress(it, requests.size) }
                renderNext()
            }

            override fun onError(
                composition: Composition,
                exportResult: ExportResult,
                exportException: ExportException
            ) {
                val shouldFail = synchronized(this@GlTransitionProductionPreRenderer) {
                    if (finished) {
                        false
                    } else {
                        activeTransformer = null
                        output.delete()
                        true
                    }
                }
                if (shouldFail) {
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
            val shouldRun = synchronized(this) {
                if (finished) {
                    false
                } else {
                    activeTransformer = transformer
                    true
                }
            }
            if (!shouldRun) return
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
        incomingGeometry = request.incomingGeometry,
        transitionName = request.edit.transitionName
    )

    private fun fail(message: String, error: Throwable?) {
        val transformer: Transformer?
        val files: List<File>
        val shouldNotify: Boolean
        synchronized(this) {
            shouldNotify = !finished
            if (!shouldNotify) return
            finished = true
            transformer = activeTransformer
            activeTransformer = null
            files = completedFiles.values.toList()
            completedFiles.clear()
        }
        transformer?.cancel()
        files.forEach { it.delete() }
        onFailed(message, error)
    }
}
