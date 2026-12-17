package com.kanzz.editor

import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.media3.common.MediaItem
import androidx.media3.effect.Presentation
import androidx.media3.transformer.Composition
import androidx.media3.transformer.DefaultEncoderFactory
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import androidx.media3.transformer.VideoEncoderSettings
import java.io.File
import java.security.MessageDigest
import java.util.ArrayDeque

/**
 * On-demand proxy dedicated to frame stepping.
 *
 * Unlike the normal scrub proxy, this keeps the source frame cadence.
 * A short 0.1-second GOP keeps random frame reads responsive without forcing
 * every frame to be an I-frame, which made the first proxy transcode too costly.
 * Audio is stripped. Each 5-second source chunk is cached independently.
 */
class FrameStepProxyManager(context: Context) : AutoCloseable {
    private data class Job(
        val clip: VideoClip,
        val fps: Double,
        val target: File,
        val callbacks: MutableList<(File?) -> Unit> = mutableListOf()
    )

    private val appContext = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val directory = File(
        appContext.getExternalFilesDir("frame_step_proxy") ?: File(appContext.cacheDir, "frame_step_proxy"),
        "intra_source_fps"
    ).apply { mkdirs() }
    private val queue = ArrayDeque<Job>()
    private val waiting = HashMap<String, Job>()
    private var active: Job? = null
    private var transformer: Transformer? = null
    private var closed = false

    fun ensureProxy(clip: VideoClip, sourceFps: Double, callback: (File?) -> Unit) {
        val fps = sourceFps.coerceIn(1.0, 240.0)
        val target = proxyFile(clip, fps)
        if (target.isFile && target.length() > 1024L) {
            main.post { if (!closed) callback(target) }
            return
        }
        val key = target.absolutePath
        synchronized(this) {
            if (closed) return
            val existing = waiting[key]
            if (existing != null) {
                existing.callbacks.add(callback)
                return
            }
            val job = Job(clip, fps, target).also { it.callbacks.add(callback) }
            waiting[key] = job
            queue.addLast(job)
            startNextLocked()
        }
    }

    private fun proxyFile(clip: VideoClip, fps: Double): File {
        val identity = "${clip.sourceUri}|${clip.sourceStartMs}|${clip.durationMs}|${"%.3f".format(java.util.Locale.US, fps)}|540|gop=0.1"
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(identity.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        return File(directory, "$digest.mp4")
    }

    @Synchronized
    private fun startNextLocked() {
        if (closed || active != null || queue.isEmpty()) return
        val job = queue.removeFirst()
        active = job
        val temp = File(directory, "${job.target.nameWithoutExtension}.tmp.mp4")
        temp.delete()
        try {
            val source = MediaItem.Builder()
                .setUri(Uri.parse(job.clip.sourceUri))
                .setClippingConfiguration(
                    MediaItem.ClippingConfiguration.Builder()
                        .setStartPositionMs(job.clip.sourceStartMs.coerceAtLeast(0L))
                        .setEndPositionMs((job.clip.sourceStartMs + job.clip.durationMs)
                            .coerceAtLeast(job.clip.sourceStartMs + 1L))
                        .build()
                )
                .build()
            val edited = EditedMediaItem.Builder(source)
                .setRemoveAudio(true)
                .setEffects(
                    androidx.media3.transformer.Effects(
                        emptyList(),
                        listOf(Presentation.createForShortSide(540))
                    )
                )
                .build()
            val composition = Composition.Builder(
                listOf(EditedMediaItemSequence.Builder(listOf(edited)).build())
            ).build()
            val encoderSettings = VideoEncoderSettings.Builder()
                .setBitrate(2_000_000)
                .setiFrameIntervalSeconds(0.1f)
                .build()
            val encoderFactory = DefaultEncoderFactory.Builder(appContext)
                .setRequestedVideoEncoderSettings(encoderSettings)
                .build()
            val listener = object : Transformer.Listener {
                override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                    val valid = runCatching {
                        job.target.delete()
                        if (!temp.renameTo(job.target)) temp.copyTo(job.target, overwrite = true).also { temp.delete() }
                        job.target.isFile && job.target.length() > 1024L
                    }.getOrDefault(false)
                    finish(job, if (valid) job.target else null)
                }

                override fun onError(
                    composition: Composition,
                    exportResult: ExportResult,
                    exportException: ExportException
                ) {
                    temp.delete()
                    finish(job, null)
                }
            }
            transformer = Transformer.Builder(appContext)
                .setEncoderFactory(encoderFactory)
                .addListener(listener)
                .build()
            transformer?.start(composition, temp.absolutePath)
        } catch (_: Throwable) {
            temp.delete()
            finish(job, null)
        }
    }

    private fun finish(job: Job, result: File?) {
        val callbacks: List<(File?) -> Unit>
        synchronized(this) {
            if (active !== job) return
            callbacks = job.callbacks.toList()
            waiting.remove(job.target.absolutePath)
            active = null
            transformer = null
            startNextLocked()
        }
        main.post {
            if (!closed) callbacks.forEach { runCatching { it(result) } }
        }
    }

    override fun close() {
        synchronized(this) {
            if (closed) return
            closed = true
            runCatching { transformer?.cancel() }
            transformer = null
            active?.target?.let { waiting.remove(it.absolutePath) }
            active = null
            queue.clear()
            waiting.clear()
        }
    }
}
