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
 * Decoder frame-step terisolasi.
 *
 * Request baru menggantikan antrean yang belum dikerjakan, tetapi tidak membatalkan
 * decode yang sedang berlangsung. MediaMetadataRetriever bersifat blocking; membatalkan
 * generation setiap 67ms membuat hasil decode terus dibuang dan preview baru muncul
 * setelah tombol dilepas. Hasil decode yang selesai selama sesi sama tetap ditampilkan,
 * lalu worker mengejar request terbaru.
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
        val generation: Long,
        val sequence: Long,
        val callback: (Bitmap?) -> Unit
    )

    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    // Generation berubah hanya saat sesi dibatalkan/ditutup, bukan setiap frame.
    private val generation = AtomicLong(0L)
    private val sequence = AtomicLong(0L)
    @Volatile private var lastDeliveredSequence = 0L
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
        val requestGeneration = generation.get()
        if (!proxyFile.isFile || proxyFile.length() < 1024L) {
            main.post { if (!isClosed() && requestGeneration == generation.get()) callback(null) }
            return
        }
        val safeFps = fps.coerceIn(1.0, 240.0)
        val frameDurationUs = (1_000_000.0 / safeFps).toLong().coerceAtLeast(1L)
        val timeUs = timeMs.coerceAtLeast(0L) * 1_000L
        val requestSequence = sequence.incrementAndGet()
        val cacheKey = "${proxyFile.absolutePath}#${timeUs / frameDurationUs}"
        val cached = cache.get(cacheKey)
        if (cached != null && !cached.isRecycled) {
            main.post {
                if (!isClosed() && requestGeneration == generation.get() &&
                    requestSequence >= lastDeliveredSequence
                ) {
                    lastDeliveredSequence = requestSequence
                    callback(cached)
                }
            }
            return
        }
        synchronized(lock) {
            if (closed) return
            pending = Request(
                cacheKey, proxyFile.absolutePath, timeUs, frameDurationUs,
                requestGeneration, requestSequence, callback
            )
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
                if (bitmap != null && request.generation == generation.get() && !isClosed()) {
                    main.post {
                        if (!isClosed() && request.generation == generation.get() &&
                            request.sequence >= lastDeliveredSequence
                        ) {
                            lastDeliveredSequence = request.sequence
                            request.callback(bitmap)
                        }
                    }
                }
                // Tidak melakukan read-ahead selama hold; request terbaru harus segera diproses.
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
        sequence.incrementAndGet()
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
        sequence.incrementAndGet()
        worker.shutdownNow()
        runCatching { retriever?.release() }
        retriever = null
        activeFile = null
        cache.evictAll()
    }
}
