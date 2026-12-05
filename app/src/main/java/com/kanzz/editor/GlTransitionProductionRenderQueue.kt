package com.kanzz.editor

import android.content.Context
import androidx.media3.common.util.UnstableApi
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.Transformer
import java.io.File

/**
 * Runs all GL transition intermediate renders sequentially.
 *
 * Sequential rendering deliberately limits concurrent GL contexts and encoder
 * instances on mobile devices. The completion callback is invoked only after
 * every requested transition has produced a non-empty MP4.
 */
@UnstableApi
class GlTransitionProductionRenderQueue(
    context: Context,
    private val requests: List<GlTransitionProductionRenderRequest>,
    private val outputDirectory: File,
    private val onProgress: (completed: Int, total: Int) -> Unit,
    private val onCompleted: (Map<String, File>) -> Unit,
    private val onFailed: (Throwable) -> Unit
) {
    private val appContext = context.applicationContext
    private val assets = linkedMapOf<String, File>()
    // Track only files created by this queue instance. Never delete another
    // export queue's intermediates from the shared cache directory.
    private val ownedOutputs = linkedSetOf<File>()
    private var activeTransformer: Transformer? = null
    private var nextIndex = 0
    private var cancelled = false
    private var finished = false

    @Synchronized
    fun start() {
        if (finished || activeTransformer != null || nextIndex != 0) return
        if (!outputDirectory.exists() && !outputDirectory.mkdirs()) {
            fail(IllegalStateException("Cannot create GL transition output directory"))
            return
        }
        if (!outputDirectory.isDirectory || !outputDirectory.canWrite()) {
            fail(IllegalStateException("GL transition output directory is not writable"))
            return
        }
        if (requests.map { it.assetKey }.toSet().size != requests.size ||
            requests.any { it.assetKey.isBlank() || it.durationMs <= 0L }
        ) {
            fail(IllegalArgumentException("Invalid GL transition render request list"))
            return
        }
        if (requests.isEmpty()) {
            finished = true
            onCompleted(emptyMap())
            return
        }
        renderNext()
    }

    @Synchronized
    fun cancel() {
        if (finished || cancelled) return
        cancelled = true
        activeTransformer?.cancel()
        activeTransformer = null
        cleanupOwnedOutputs()
        finished = true
    }

    @Synchronized
    private fun renderNext() {
        if (cancelled || finished) return
        if (nextIndex >= requests.size) {
            finished = true
            onCompleted(assets.toMap())
            return
        }

        val request = requests[nextIndex]
        val safeKey = request.assetKey.replace(Regex("[^A-Za-z0-9_.-]"), "_")
        val output = File(outputDirectory, "$safeKey.mp4")
        ownedOutputs += output
        // A deterministic key may be reused after a prior interrupted attempt.
        if (output.exists() && !output.delete()) {
            fail(IllegalStateException("Cannot replace stale GL transition asset: $safeKey"))
            return
        }
        val listener = object : Transformer.Listener {
            override fun onCompleted(
                composition: androidx.media3.transformer.Composition,
                exportResult: ExportResult
            ) {
                synchronized(this@GlTransitionProductionRenderQueue) {
                    activeTransformer = null
                    if (cancelled || finished) {
                        output.delete()
                        return
                    }
                    if (!output.isFile || output.length() <= 0L || !output.canRead()) {
                        fail(IllegalStateException("GL transition render produced an empty file: $safeKey"))
                        return
                    }
                    assets[request.assetKey] = output
                    nextIndex++
                    onProgress(nextIndex, requests.size)
                    renderNext()
                }
            }

            override fun onError(
                composition: androidx.media3.transformer.Composition,
                exportResult: ExportResult,
                exportException: androidx.media3.transformer.ExportException
            ) {
                synchronized(this@GlTransitionProductionRenderQueue) {
                    activeTransformer = null
                    output.delete()
                    if (!cancelled && !finished) {
                        val detail = exportException.cause?.message
                            ?: exportException.message
                            ?: "unknown Media3 frame-processing failure"
                        fail(
                            IllegalStateException(
                                "GL transition '${request.edit.transitionName}' render failed: $detail",
                                exportException
                            )
                        )
                    }
                }
            }
        }

        try {
            activeTransformer = GlTransitionProductionTransitionRenderer.start(
                appContext,
                request,
                output,
                listener
            )
        } catch (error: Throwable) {
            output.delete()
            fail(error)
        }
    }

    @Synchronized
    private fun fail(error: Throwable) {
        if (finished || cancelled) return
        finished = true
        activeTransformer?.cancel()
        activeTransformer = null
        cleanupOwnedOutputs()
        onFailed(error)
    }

    private fun cleanupOwnedOutputs() {
        ownedOutputs.forEach { file ->
            if (file.exists()) file.delete()
        }
        ownedOutputs.clear()
        assets.clear()
    }
}
