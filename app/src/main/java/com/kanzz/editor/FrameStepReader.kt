package com.kanzz.editor

import android.graphics.Bitmap
import android.media.Image
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

/**
 * Persistent sequential decoder for frame stepping.
 *
 * The frame-step proxy is all-intra, so the extractor/decoder can advance
 * through adjacent frames without reopening MediaMetadataRetriever or seeking
 * the decoder for every button repeat. A backward jump repositions the
 * extractor and flushes the codec. All work stays off the UI thread.
 */
class FrameStepReader(
    private val maxEdge: Int = 960,
    cacheBytes: Int = 64 * 1024 * 1024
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

    // These decoder objects are accessed only by the single worker thread.
    private var activeFile: String? = null
    private var extractor: MediaExtractor? = null
    private var decoder: MediaCodec? = null
    private var videoTrack = -1
    private var inputEos = false
    private var lastOutputPtsUs = -1L
    private var decoderPositioned = false
    private var decoderOutputEos = false
    private var sourceWidth = 0
    private var sourceHeight = 0
    private val bufferInfo = MediaCodec.BufferInfo()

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
        val key = "${proxyFile.absolutePath}#${timeUs / frameDurationUs}"
        val cached = cache.get(key)
        if (cached != null && !cached.isRecycled) {
            main.post {
                if (!isClosed() && requestGeneration == generation.get()) callback(cached)
            }
            return
        }
        synchronized(lock) {
            if (closed) return
            // Coalesce rapid repeats: the worker always takes the newest target.
            pending = Request(key, proxyFile.absolutePath, timeUs, frameDurationUs,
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
                val bitmap = decodeSequential(request)
                if (request.generation == generation.get()) {
                    main.post {
                        if (!isClosed() && request.generation == generation.get()) {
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

    private fun decodeSequential(request: Request): Bitmap? {
        cache.get(request.key)?.let { if (!it.isRecycled) return it }
        if (isClosed()) return null
        return try {
            if (activeFile != request.file || decoder == null || extractor == null) {
                openDecoder(request.file)
            }
            if (extractor == null || decoder == null) return fallbackFrame(request)

            // Forward stepping continues the same decode session. Only reverse
            // seeks or large discontinuities flush and reposition the decoder.
            // Sebagian codec OEM berhenti mengirim output setelah EOS meskipun
            // sesi reader masih dipakai. Buka ulang sesi sebelum melayani target
            // berikutnya agar decoder tidak tertinggal dalam keadaan EOS.
            if (decoderOutputEos && request.timeUs > lastOutputPtsUs) {
                openDecoder(request.file)
            }
            val activeExtractor = extractor ?: return fallbackFrame(request)
            val activeCodec = decoder ?: return fallbackFrame(request)

            if (!decoderPositioned || lastOutputPtsUs >= 0L &&
                (request.timeUs + request.frameDurationUs < lastOutputPtsUs ||
                    request.timeUs - lastOutputPtsUs > 2_000_000L)
            ) {
                // Position the first request directly; otherwise the decoder
                // would needlessly decode the proxy from its beginning.
                activeExtractor.seekTo(request.timeUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                activeCodec.flush()
                inputEos = false
                decoderOutputEos = false
                lastOutputPtsUs = -1L
                decoderPositioned = true
            }

            var best: Bitmap? = null
            var bestPts = -1L
            val deadline = android.os.SystemClock.elapsedRealtime() + 1800L
            var reachedTarget = false
            while (!reachedTarget && android.os.SystemClock.elapsedRealtime() < deadline && !isClosed()) {
                if (!inputEos) {
                    val inputIndex = activeCodec.dequeueInputBuffer(5_000L)
                    if (inputIndex >= 0) {
                        val input = activeCodec.getInputBuffer(inputIndex)
                        if (input == null) {
                            activeCodec.queueInputBuffer(inputIndex, 0, 0, 0L, 0)
                        } else {
                            input.clear()
                            val sampleSize = activeExtractor.readSampleData(input, 0)
                            if (sampleSize < 0) {
                                activeCodec.queueInputBuffer(
                                    inputIndex, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM
                                )
                                inputEos = true
                            } else {
                                activeCodec.queueInputBuffer(
                                    inputIndex, 0, sampleSize, activeExtractor.sampleTime,
                                    if (activeExtractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0)
                                        MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                                )
                                activeExtractor.advance()
                            }
                        }
                    }
                }

                val outputIndex = activeCodec.dequeueOutputBuffer(bufferInfo, 5_000L)
                when {
                    outputIndex >= 0 -> {
                        val pts = bufferInfo.presentationTimeUs
                        if (bufferInfo.size > 0) {
                            val image = runCatching { activeCodec.getOutputImage(outputIndex) }.getOrNull()
                            if (image != null) {
                                val frame = imageToBitmap(image)
                                image.close()
                                if (frame != null) {
                                    best?.recycle()
                                    best = frame
                                    bestPts = pts
                                }
                            }
                        }
                        val eos = bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                        activeCodec.releaseOutputBuffer(outputIndex, false)
                        if (eos) decoderOutputEos = true
                        lastOutputPtsUs = pts
                        if (best != null && pts >= request.timeUs) reachedTarget = true
                        if (eos) reachedTarget = true
                    }
                    outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val fmt = activeCodec.outputFormat
                        sourceWidth = fmt.getInteger(MediaFormat.KEY_WIDTH, sourceWidth)
                        sourceHeight = fmt.getInteger(MediaFormat.KEY_HEIGHT, sourceHeight)
                    }
                }
                if (inputEos && outputIndex == MediaCodec.INFO_TRY_AGAIN_LATER) {
                    // EOS bisa datang sebagai TRY_AGAIN_LATER pada beberapa codec.
                    // Tandai sesi selesai supaya request berikutnya tidak menunggu
                    // decoder yang sudah tidak memiliki input/output lagi.
                    decoderOutputEos = true
                    reachedTarget = true
                }
            }

            // Jangan menyimpan frame lama sebagai hasil target baru saat proxy
            // mencapai EOF atau decoder gagal mengejar timestamp yang diminta.
            val bestIsTarget = best != null &&
                bestPts >= request.timeUs - request.frameDurationUs
            val result = if (bestIsTarget) best else {
                best?.recycle()
                fallbackFrame(request)
            }
            if (result != null && !isClosed()) {
                cache.put(request.key, result)
            }
            result
        } catch (_: Throwable) {
            // A codec can be reset by OEM drivers after a malformed seek. Reopen
            // on the next request and use retriever only as a compatibility fallback.
            releaseDecoder()
            fallbackFrame(request)
        }
    }

    private fun openDecoder(path: String) {
        releaseDecoder()
        val ex = MediaExtractor()
        ex.setDataSource(path)
        var track = -1
        var format: MediaFormat? = null
        for (i in 0 until ex.trackCount) {
            val candidate = ex.getTrackFormat(i)
            val mime = candidate.getString(MediaFormat.KEY_MIME) ?: continue
            if (mime.startsWith("video/")) {
                track = i
                format = candidate
                break
            }
        }
        val videoFormat = format ?: run { ex.release(); throw IllegalStateException("No video track") }
        ex.selectTrack(track)
        val mime = videoFormat.getString(MediaFormat.KEY_MIME)
            ?: run { ex.release(); throw IllegalStateException("Missing video MIME") }
        val codec = MediaCodec.createDecoderByType(mime)
        codec.configure(videoFormat, null, null, 0)
        codec.start()
        extractor = ex
        decoder = codec
        videoTrack = track
        activeFile = path
        inputEos = false
        decoderOutputEos = false
        lastOutputPtsUs = -1L
        decoderPositioned = false
        sourceWidth = videoFormat.getInteger(MediaFormat.KEY_WIDTH, maxEdge)
        sourceHeight = videoFormat.getInteger(MediaFormat.KEY_HEIGHT, maxEdge)
    }

    private fun imageToBitmap(image: Image): Bitmap? {
        if (image.format != android.graphics.ImageFormat.YUV_420_888) return null
        val width = image.width
        val height = image.height
        val planes = image.planes
        if (planes.size < 3) return null
        val yPlane = planes[0]
        val uPlane = planes[1]
        val vPlane = planes[2]
        val yBuffer = yPlane.buffer
        val uBuffer = uPlane.buffer
        val vBuffer = vPlane.buffer
        val yBase = yBuffer.position()
        val uBase = uBuffer.position()
        val vBase = vBuffer.position()
        val yRow = yPlane.rowStride
        val uRow = uPlane.rowStride
        val vRow = vPlane.rowStride
        val yPixel = yPlane.pixelStride
        val uPixel = uPlane.pixelStride
        val vPixel = vPlane.pixelStride
        val pixels = IntArray(width * height)
        var out = 0
        for (row in 0 until height) {
            val yRowOffset = yBase + row * yRow
            val uvRowU = uBase + (row shr 1) * uRow
            val uvRowV = vBase + (row shr 1) * vRow
            for (col in 0 until width) {
                val yy = (yBuffer.get(yRowOffset + col * yPixel).toInt() and 0xff) - 16
                val uu = (uBuffer.get(uvRowU + (col shr 1) * uPixel).toInt() and 0xff) - 128
                val vv = (vBuffer.get(uvRowV + (col shr 1) * vPixel).toInt() and 0xff) - 128
                val y = (yy.coerceAtLeast(0) * 298)
                val r = ((y + 409 * vv + 128) shr 8).coerceIn(0, 255)
                val g = ((y - 100 * uu - 208 * vv + 128) shr 8).coerceIn(0, 255)
                val b = ((y + 516 * uu + 128) shr 8).coerceIn(0, 255)
                pixels[out++] = (0xff shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
        var bitmap = Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888)
        val scale = minOf(1f, maxEdge.toFloat() / maxOf(width, height))
        if (scale < 1f) {
            val scaled = Bitmap.createScaledBitmap(
                bitmap, (width * scale).toInt().coerceAtLeast(1),
                (height * scale).toInt().coerceAtLeast(1), true
            )
            if (scaled !== bitmap) bitmap.recycle()
            bitmap = scaled
        }
        return bitmap
    }

    private fun fallbackFrame(request: Request): Bitmap? {
        return runCatching {
            MediaMetadataRetriever().useRetriever { retriever ->
                retriever.setDataSource(request.file)
                retriever.getScaledFrameAtTime(
                    request.timeUs,
                    MediaMetadataRetriever.OPTION_CLOSEST,
                    sourceWidth.coerceAtLeast(1).let {
                        val scale = minOf(1f, maxEdge.toFloat() / maxOf(it, sourceHeight.coerceAtLeast(1)))
                        (it * scale).toInt().coerceAtLeast(1)
                    },
                    sourceHeight.coerceAtLeast(1).let {
                        val scale = minOf(1f, maxEdge.toFloat() / maxOf(sourceWidth.coerceAtLeast(1), it))
                        (it * scale).toInt().coerceAtLeast(1)
                    }
                )
            }
        }.getOrNull()
    }

    private inline fun <T> MediaMetadataRetriever.useRetriever(block: (MediaMetadataRetriever) -> T): T {
        try { return block(this) } finally { runCatching { release() } }
    }

    fun cancelPending() {
        generation.incrementAndGet()
        synchronized(lock) { pending = null }
    }

    private fun isClosed(): Boolean = synchronized(lock) { closed }

    private fun releaseDecoder() {
        runCatching { decoder?.stop() }
        runCatching { decoder?.release() }
        runCatching { extractor?.release() }
        decoder = null
        extractor = null
        activeFile = null
        videoTrack = -1
        inputEos = false
        decoderOutputEos = false
        lastOutputPtsUs = -1L
        decoderPositioned = false
    }

    override fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true
            pending = null
        }
        generation.incrementAndGet()
        worker.shutdownNow()
        releaseDecoder()
        cache.evictAll()
    }
}
