package com.kanzz.editor

import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

/**
 * Isolated frame-step decoder. It reads the generated short-GOP scrub proxy,
 * never the main ExoPlayer or the dedicated scrub ExoPlayer.
 * Requests are latest-wins; a bounded LRU and directional read-ahead keep
 * adjacent frames ready while the user holds a frame-step button.
 */
class FrameStepReader(
    private val maxEdge: Int = 960,
    cacheBytes: Int = 32 * 1024 * 1024
) : AutoCloseable {
    private data class Request(
        val key: String,
        val file: String,
        val timeUs: Long,
        val frameDurationUs: Long,
        val direction: Int,
        val generation: Long,
        val callback: (Bitmap?) -> Unit
    )

    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private val generation = AtomicLong(0L)
    private val cache = object : LruCache<String, Bitmap>(cacheBytes) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }
    private val lock = Any()
    private var pending: Request? = null
    private var running = false
    private var closed = false
    private var activeFile: String? = null
    private var retriever: MediaMetadataRetriever? = null

    fun request(
        proxyFile: File,
        timeMs: Long,
        fps: Double,
        direction: Int,
        callback: (Bitmap?) -> Unit
    ) {
        if (!proxyFile.isFile || proxyFile.length() < 1024L) {
            main.post { if (!isClosed()) callback(null) }
            return
        }
        val safeFps = fps.coerceIn(1.0, 240.0)
        val frameDurationUs = (1_000_000.0 / safeFps).toLong().coerceAtLeast(1L)
        val timeUs = timeMs.coerceAtLeast(0L) * 1_000L
        val requestGeneration = generation.incrementAndGet()
        val cacheKey = "${proxyFile.absolutePath}#${timeUs / frameDurationUs}"
        val cached = cache.get(cacheKey)
        if (cached != null && !cached.isRecycled) {
            main.post { if (!isClosed() && requestGeneration == generation.get()) callback(cached) }
            return
        }
        synchronized(lock) {
            if (closed) return
            pending = Request(cacheKey, proxyFile.absolutePath, timeUs, frameDurationUs,
                if (direction < 0) -1 else 1, requestGeneration, callback)
            if (!running) {
                running = true
                worker.execute { drain() }
            }
        }
    }

    private fun drain() {
        try {
            while (true) {
                val request = synchronized(lock) {
                    val next = pending
                    pending = null
                    next
                } ?: break
                val bitmap = decode(request)
                if (request.generation == generation.get()) {
                    main.post {
                        if (!isClosed() && request.generation == generation.get()) {
                            request.callback(bitmap)
                        }
                    }
                    // Prefetch a short directional window. The 100ms proxy GOP
                    // keeps each random access bounded without touching scrubbing.
                    for (step in 1..3) {
                        if (request.generation != generation.get() || isClosed()) break
                        val aheadUs = request.timeUs +
                            request.direction * request.frameDurationUs * step
                        if (aheadUs < 0L) continue
                        val aheadKey = "${request.file}#${aheadUs / request.frameDurationUs}"
                        if (cache.get(aheadKey) == null) {
                            decode(request.copy(key = aheadKey, timeUs = aheadUs, callback = {}))
                        }
                    }
                }
            }
        } finally {
            val restart = synchronized(lock) {
                running = false
                if (!closed && pending != null) {
                    running = true
                    true
                } else false
            }
            if (restart) worker.execute { drain() }
        }
    }

    private fun decode(request: Request): Bitmap? {
        cache.get(request.key)?.let { if (!it.isRecycled) return it }
        if (request.generation != generation.get() || isClosed()) return null
        return try {
            if (activeFile != request.file) {
                runCatching { retriever?.release() }
                retriever = MediaMetadataRetriever().apply { setDataSource(request.file) }
                activeFile = request.file
            }
            val r = retriever ?: return null
            val width = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)
                ?.toIntOrNull()?.coerceAtLeast(1) ?: maxEdge
            val height = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
                ?.toIntOrNull()?.coerceAtLeast(1) ?: maxEdge
            val scale = minOf(1f, maxEdge.toFloat() / maxOf(width, height))
            val frame = r.getScaledFrameAtTime(
                request.timeUs,
                MediaMetadataRetriever.OPTION_CLOSEST,
                (width * scale).toInt().coerceAtLeast(1),
                (height * scale).toInt().coerceAtLeast(1)
            ) ?: return null
            if (request.generation != generation.get() || isClosed()) {
                frame.recycle()
                return null
            }
            cache.put(request.key, frame)
            frame
        } catch (_: Throwable) {
            null
        }
    }

    fun cancelPending() {
        generation.incrementAndGet()
        synchronized(lock) { pending = null }
    }

    private fun isClosed(): Boolean = synchronized(lock) { closed }

    override fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true
            pending = null
        }
        generation.incrementAndGet()
        worker.shutdownNow()
        runCatching { retriever?.release() }
        retriever = null
        activeFile = null
        cache.evictAll()
    }
}
