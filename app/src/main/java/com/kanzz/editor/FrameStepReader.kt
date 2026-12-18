package com.kanzz.editor

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

/**
 * Frame-step decoder terisolasi yang membaca URI video sumber asli.
 *
 * Tidak membuat proxy/transcode dan tidak menurunkan resolusi frame.
 * Satu worker menjaga urutan operasi MediaMetadataRetriever; antrean pending
 * memakai latest-request-wins agar gerakan tahan tombol tidak menumpuk.
 */
class FrameStepReader(
    context: Context,
    cacheBytes: Int = 96 * 1024 * 1024
) : AutoCloseable {
    private data class Request(
        val key: String,
        val sourceUri: String,
        val timeUs: Long,
        val generation: Long,
        val sequence: Long,
        val callback: (Bitmap?) -> Unit
    )

    private val appContext = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private val generation = AtomicLong(0L)
    private val sequence = AtomicLong(0L)
    @Volatile private var lastDeliveredSequence = 0L
    private val cache = object : LruCache<String, Bitmap>(cacheBytes) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }
    private val lock = Any()
    private val decoderLock = Any()
    private var pending: Request? = null
    private var running = false
    private var closed = false
    private var activeSource: String? = null
    private var retriever: MediaMetadataRetriever? = null

    fun request(
        sourceUri: String,
        timeMs: Long,
        callback: (Bitmap?) -> Unit
    ) {
        val requestGeneration = generation.get()
        val safeTimeUs = timeMs.coerceAtLeast(0L) * 1_000L
        val requestSequence = sequence.incrementAndGet()
        val cacheKey = "$sourceUri#$safeTimeUs"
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
                cacheKey, sourceUri, safeTimeUs, requestGeneration,
                requestSequence, callback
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
                if (request.generation == generation.get() && !isClosed()) {
                    // Kirim null juga agar pemanggil dapat menghentikan pump secara eksplisit
                    // ketika decoder gagal; playhead tidak boleh maju tanpa frame valid.
                    main.post {
                        if (!isClosed() && request.generation == generation.get() &&
                            request.sequence >= lastDeliveredSequence
                        ) {
                            lastDeliveredSequence = request.sequence
                            request.callback(bitmap)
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
        return synchronized(decoderLock) {
            if (request.generation != generation.get() || isClosed()) return@synchronized null
            try {
                if (activeSource != request.sourceUri || retriever == null) {
                    runCatching { retriever?.release() }
                    retriever = MediaMetadataRetriever().apply {
                        setDataSource(appContext, Uri.parse(request.sourceUri))
                    }
                    activeSource = request.sourceUri
                }
                val frame = retriever?.getFrameAtTime(
                    request.timeUs,
                    MediaMetadataRetriever.OPTION_CLOSEST
                ) ?: return@synchronized null
                if (request.generation != generation.get() || isClosed()) {
                    frame.recycle()
                    return@synchronized null
                }
                cache.put(request.key, frame)
                frame
            } catch (_: Throwable) {
                runCatching { retriever?.release() }
                retriever = null
                activeSource = null
                null
            }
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
        synchronized(decoderLock) {
            runCatching { retriever?.release() }
            retriever = null
            activeSource = null
        }
        cache.evictAll()
    }
}
