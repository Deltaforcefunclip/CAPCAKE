package com.kanzz.editor

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import java.nio.ByteBuffer
import java.util.LinkedHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Persistent hardware-decoder reader for frame-step.
 *
 * The extractor/codec are kept alive while stepping forward. Only the first
 * request (or a source change/cache miss while stepping backwards) seeks to a
 * sync sample. Subsequent forward requests consume the next decoder output.
 * The most recent frames are retained for reverse stepping.
 *
 * Output is copied from the decoder's YUV Image into a Bitmap because the
 * existing CUPCAKE frame-step preview is an ImageView. No per-frame seek or
 * codec flush is performed on the normal forward path.
 */
class FrameStepReader(
    context: Context,
    cacheBytes: Int = 160 * 1024 * 1024,
    diagnostic: ((String) -> Unit)? = null
) : AutoCloseable {
    private data class Request(
        val sourceUri: String,
        val timeUs: Long,
        val generation: Long,
        val sequence: Long,
        val direction: Int,
        val expectedFrameIntervalUs: Long,
        val callback: (Bitmap?, Long) -> Unit
    )

    private data class RawFrame(
        val y: ByteArray, val u: ByteArray, val v: ByteArray,
        val width: Int, val height: Int,
        val cropLeft: Int, val cropTop: Int, val cropRight: Int, val cropBottom: Int,
        val yRowStride: Int, val uRowStride: Int, val vRowStride: Int,
        val yPixelStride: Int, val uPixelStride: Int, val vPixelStride: Int
    ) {
        val byteCount: Long get() = y.size.toLong() + u.size.toLong() + v.size.toLong()
    }
    private data class CachedFrame(val ptsUs: Long, val raw: RawFrame)
    private data class DecodedFrame(val ptsUs: Long, val bitmap: Bitmap)

    private val appContext = context.applicationContext
    private val diagnosticSink = diagnostic
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private val generation = AtomicLong(0L)
    private val sequence = AtomicLong(0L)
    @Volatile private var lastDeliveredSequence = 0L

    private fun trace(message: String, warning: Boolean = false) {
        if (warning) Log.w(TAG, message) else Log.d(TAG, message)
        runCatching { diagnosticSink?.invoke(message) }
    }

    private val maxCacheBytes = cacheBytes.coerceAtLeast(8 * 1024 * 1024)
    // Raw YUV 4:2:0 uses about 1.5 bytes/pixel versus 4 bytes/pixel ARGB.
    // Retain a longer reverse runway within the existing bounded memory budget.
    private val frameCache = LinkedHashMap<Long, RawFrame>(96, 0.75f, false)
    private var cachedBytes = 0L
    private val maxCachedFrames = 96

    private val lock = Any()
    private var pending: Request? = null
    private var running = false
    private var closed = false

    // Accessed only from the single decoder worker.
    private var activeSource: String? = null
    @Volatile private var forceReopenOnNextRequest = false
    @Volatile private var needsResync = true
    private var extractor: MediaExtractor? = null
    private var codec: MediaCodec? = null
    private var inputEos = false
    private var outputEos = false
    private var lastDecodedPtsUs = -1L
    // Direction is based on consecutive user targets, never decoder/prefetch progress.
    private var lastRequestedTargetUs = -1L
    private var lastRequestWasReverse = false
    private var frameDurationUs = 33_333L
    private var activeMime: String? = null

    // Reusable RGB conversion buffer. Cached YUV frames are converted only on display.
    private var pixelScratch = IntArray(0)

    // Reverse GOP preparation is performed only while no user request is waiting.
    @Volatile private var reverseBackfillActive = false
    private var reverseBackfillAnchorUs = -1L
    private var lastReverseBackfillCachedPtsUs = -1L
    // While a user request is waiting on reverse backfill, keep its matching
    // decoded PTS pinned so newest-first eviction cannot immediately discard it.
    private var protectedReverseTargetUs = -1L
    private var protectedReverseIntervalUs = -1L

    fun request(
        sourceUri: String,
        timeMs: Long,
        direction: Int = 1,
        expectedFrameIntervalUs: Long = -1L,
        callback: (Bitmap?, Long) -> Unit
    ) {
        val requestGeneration = generation.get()
        val requestSequence = sequence.incrementAndGet()
        val request = Request(
            sourceUri = sourceUri,
            timeUs = timeMs.coerceAtLeast(0L) * 1_000L,
            generation = requestGeneration,
            sequence = requestSequence,
            direction = if (direction < 0) -1 else 1,
            expectedFrameIntervalUs = expectedFrameIntervalUs,
            callback = callback
        )
        synchronized(lock) {
            if (closed) return
            pending = request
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
                }
                if (request == null) {
                    if (reverseBackfillActive && performReverseBackfillStep()) continue
                    break
                }

                val decodeStartedAt = SystemClock.elapsedRealtime()
                val decoded = if (request.generation == generation.get() && !isClosed()) {
                    decodeTarget(request)
                } else null
                if (request.direction < 0) {
                    trace("FRAME_STEP_REVERSE_REQUEST_DONE targetUs=${request.timeUs} actualPtsUs=${decoded?.ptsUs ?: -1L} elapsedMs=${SystemClock.elapsedRealtime() - decodeStartedAt} backfillActive=$reverseBackfillActive")
                }

                if (request.generation == generation.get() && !isClosed()) {
                    main.post {
                        if (!isClosed() && request.generation == generation.get() &&
                            request.sequence >= lastDeliveredSequence
                        ) {
                            lastDeliveredSequence = request.sequence
                            request.callback(decoded?.bitmap, decoded?.ptsUs ?: -1L)
                        }
                    }
                }
                // Do not synchronously convert speculative frames here.
                // The next user target is queued by the UI immediately after presentation;
                // doing CPU YUV->ARGB work ahead of it blocks that target on this single worker.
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

    /**
     * A newly arriving reverse request must not discard a backfill that is
     * already decoding the GOP immediately before the cache window. The old
     * behavior aborted that work on the first cache miss, flushed the codec,
     * and rebuilt the same GOP repeatedly when the user held Reverse.
     *
     * Finish only the in-progress backfill, with a hard bound, until the
     * requested real PTS is present. User requests still own the worker and
     * stale generations are never allowed to continue decoding.
     */
    private fun completeReverseBackfillForTarget(request: Request): DecodedFrame? {
        if (!reverseBackfillActive || request.direction >= 0) return null
        val startedAt = SystemClock.elapsedRealtime()
        val timeoutMs = REVERSE_GOP_DECODE_TIMEOUT_MS
        val expectedIntervalUs = request.expectedFrameIntervalUs
            .takeIf { it > 0L } ?: frameDurationUs
        val toleranceUs = max((expectedIntervalUs * 3L) / 4L + 2_000L,
            (frameDurationUs * 3L) / 2L + 2_000L)
        protectedReverseTargetUs = request.timeUs
        protectedReverseIntervalUs = expectedIntervalUs
        trace("FRAME_STEP_REVERSE_BACKFILL_WAIT_START targetUs=${request.timeUs} timeoutMs=$timeoutMs anchorUs=$reverseBackfillAnchorUs lastCachedPtsUs=$lastReverseBackfillCachedPtsUs")
        fun findRequestedFrame(): DecodedFrame? {
            val candidateExists = synchronized(frameCache) {
                frameCache.keys.any { pts ->
                    pts <= request.timeUs + REVERSE_PTS_ROUNDING_TOLERANCE_US &&
                        abs(pts - request.timeUs) <= toleranceUs
                }
            }
            return if (candidateExists) findCachedFrame(request.timeUs, reverse = true) else null
        }
        try {
            // Check the cache before and after every backfill step. In particular,
            // the step that reaches the anchor also marks backfill inactive; the old
            // loop exited immediately and skipped the final cache lookup. That sent
            // an already-decoded target through a costly GOP rewind (multi-second stall).
            while (request.generation == generation.get() &&
                !isClosed() &&
                SystemClock.elapsedRealtime() - startedAt < timeoutMs
            ) {
                findRequestedFrame()?.let { frame ->
                    trace("FRAME_STEP_REVERSE_BACKFILL_HANDOFF targetUs=${request.timeUs} actualPtsUs=${frame.ptsUs} elapsedMs=${SystemClock.elapsedRealtime() - startedAt}", warning = true)
                    return frame
                }
                if (!reverseBackfillActive) break
                if (!performReverseBackfillStep()) {
                    // performReverseBackfillStep may finish the GOP and clear the
                    // active flag while also caching the last eligible output.
                    break
                }
            }
            // Mandatory final lookup after backfill becomes inactive/EOS or reaches
            // its anchor. Never rebuild the GOP until this cache lookup has failed.
            findRequestedFrame()?.let { frame ->
                trace("FRAME_STEP_REVERSE_BACKFILL_HANDOFF_AFTER_COMPLETE targetUs=${request.timeUs} actualPtsUs=${frame.ptsUs} elapsedMs=${SystemClock.elapsedRealtime() - startedAt}", warning = true)
                return frame
            }
            trace("FRAME_STEP_REVERSE_BACKFILL_HANDOFF_MISS targetUs=${request.timeUs} active=$reverseBackfillActive elapsedMs=${SystemClock.elapsedRealtime() - startedAt}", warning = true)
            return null
        } finally {
            protectedReverseTargetUs = -1L
            protectedReverseIntervalUs = -1L
        }
    }

    private fun decodeTarget(request: Request): DecodedFrame? {
        val sameSource = activeSource == request.sourceUri
        // Explicit hold direction also classifies the first request of a reverse session.
        val reverseRequest = request.direction < 0
        if (!reverseRequest) reverseBackfillActive = false
        lastRequestWasReverse = reverseRequest
        lastRequestedTargetUs = request.timeUs
        var reverseCacheWarmup = false
        var decoderOpenedForRequest = false

        if (forceReopenOnNextRequest || !sameSource || codec == null || extractor == null) {
            Log.d(TAG, "Reopening decoder: reset=$forceReopenOnNextRequest sourceChanged=${!sameSource}")
            if (!openDecoder(request.sourceUri, request.timeUs)) return null
            decoderOpenedForRequest = true
            forceReopenOnNextRequest = false
            needsResync = false
        } else if (needsResync) {
            if (reverseRequest) {
                // Reverse path performs its own single seek+flush below when it
                // rewinds to the preceding sync sample. Resyncing here as well
                // would flush the codec twice before the first reverse decode.
                // That double-flush was causing the initial reverse request to
                // time out without delivering a frame.
                Log.d(TAG, "FRAME_STEP_REVERSE_RESYNC_DEFERRED targetUs=${request.timeUs}")
            } else if (!resyncDecoder(request.timeUs)) {
                Log.w(TAG, "Resync failed; rebuilding decoder at targetUs=${request.timeUs}")
                if (!openDecoder(request.sourceUri, request.timeUs, preserveCache = false)) return null
                decoderOpenedForRequest = true
            }
            needsResync = false
        }

        if (reverseRequest) {
            // Keep the next user-visible reverse target pinned while background
            // GOP backfill is running. Pinning only after a cache miss is too late:
            // newest-first eviction may already have discarded the next frame.
            if (reverseBackfillActive) protectedReverseTargetUs = request.timeUs

            // Reverse uses only frames at/before the requested PTS. On a miss,
            // rebuild from the preceding sync sample and retain the decoded GOP
            // so subsequent reverse steps can be served from memory.
            findCachedFrame(request.timeUs, reverse = true)?.let {
                val intervalUs = request.expectedFrameIntervalUs
                    .takeIf { it > 0L } ?: frameDurationUs
                if (reverseBackfillActive) {
                    protectedReverseTargetUs = (it.ptsUs - intervalUs).coerceAtLeast(0L)
                    protectedReverseIntervalUs = intervalUs
                }
                maybeStartReverseBackfill(request.timeUs, intervalUs)
                return it
            }
            // If a cooperative backfill is already running, let it finish
            // the preceding GOP for this request instead of flushing/rebuilding
            // the same GOP on every second or third reverse step.
            if (reverseBackfillActive) {
                completeReverseBackfillForTarget(request)?.let { return it }
            }
            // Record whether the miss interrupted GOP backfill. This distinguishes
            // a cache-window edge from a decoder/GOP reconstruction timeout.
            val missRange = synchronized(frameCache) {
                "${frameCache.keys.minOrNull() ?: -1L}..${frameCache.keys.maxOrNull() ?: -1L}"
            }
            trace("FRAME_STEP_REVERSE_CACHE_MISS_HANDOFF targetUs=${request.timeUs} range=$missRange backfillActive=$reverseBackfillActive backfillAnchorUs=$reverseBackfillAnchorUs lastBackfillPtsUs=$lastReverseBackfillCachedPtsUs", warning = true)
            // A cache miss takes ownership of the decoder; abandon any idle
            // backfill state before seeking to the newly requested GOP.
            if (reverseBackfillActive) {
                trace("FRAME_STEP_REVERSE_BACKFILL_ABORT reason=reverse-cache-miss targetUs=${request.timeUs} anchorUs=$reverseBackfillAnchorUs lastCachedPtsUs=$lastReverseBackfillCachedPtsUs", warning = true)
            }
            reverseBackfillActive = false
            // A reverse miss means the requested PTS is older than the cached
            // window. Keeping newer cached frames while appending an older GOP
            // causes FIFO eviction to discard the very frames reverse needs.
            // Drop only frames newer than the target, then rebuild the window
            // around this earlier position.
            trimCacheAfter(request.timeUs)
            if (!decoderOpenedForRequest && !rewindDecoderPreservingCache(request.timeUs)) {
                // Fallback only if the existing codec cannot be repositioned.
                if (!openDecoder(request.sourceUri, request.timeUs, preserveCache = true)) return null
            }
            reverseCacheWarmup = true
        } else if (request.timeUs <= lastDecodedPtsUs) {
            // The forward prefetcher may already have advanced the decoder past
            // the next target. Reuse the matching future cache frame if present;
            // otherwise reposition instead of misclassifying this as reverse.
            findCachedFrame(request.timeUs, reverse = false)?.let { return it }
            if (!openDecoder(request.sourceUri, request.timeUs)) return null
        }

        val decoded = decodeForwardUntil(
            request.timeUs,
            request.generation,
            reverseCacheWarmup,
            if (reverseCacheWarmup) request.timeUs else null
        )
        // Cold reverse preparation has filled the GOP through the playhead.
        // Immediately extend its older runway while the user is idle.
        if (reverseRequest && reverseCacheWarmup && decoded != null) {
            val intervalUs = request.expectedFrameIntervalUs
                .takeIf { it > 0L } ?: frameDurationUs
            maybeStartReverseBackfill(request.timeUs, intervalUs)
            trace("FRAME_STEP_REVERSE_PREWARM_READY targetUs=${request.timeUs} cacheCount=${frameCache.size}")
        }
        return decoded
    }

    /**
     * Sinkronisasi satu kali setelah ExoPlayer playback/seek/scrub berubah.
     * Extractor diarahkan ke sync sample, codec di-flush, dan GOP cache lama dibuang.
     * Setelah ini jalur maju kembali sequential tanpa seek/flush.
     */
    private fun resyncDecoder(targetUs: Long): Boolean {
        val activeExtractor = extractor ?: return false
        val activeCodec = codec ?: return false
        return try {
            activeExtractor.seekTo(targetUs.coerceAtLeast(0L), MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            activeCodec.flush()
            inputEos = false
            outputEos = false
            lastDecodedPtsUs = -1L
            synchronized(frameCache) {
                frameCache.clear()
                cachedBytes = 0L
            }
            Log.d(TAG, "FRAME_STEP_RESYNC_DONE targetUs=$targetUs codecFlush=true cacheCleared=true")
            true
        } catch (error: Throwable) {
            Log.w(TAG, "FRAME_STEP_RESYNC_FAILED targetUs=$targetUs", error)
            false
        }
    }

    /**
     * Reposition the existing decoder to the preceding sync sample without
     * destroying/recreating the hardware codec. This avoids codec startup cost
     * on every reverse cache boundary.
     */
    private fun rewindDecoderPreservingCache(targetUs: Long): Boolean {
        val activeExtractor = extractor ?: return false
        val activeCodec = codec ?: return false
        return try {
            activeExtractor.seekTo(targetUs.coerceAtLeast(0L), MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            activeCodec.flush()
            inputEos = false
            outputEos = false
            lastDecodedPtsUs = -1L
            Log.d(TAG, "FRAME_STEP_REWIND_REUSE_CODEC targetUs=$targetUs codecRecreated=false cacheCount=${frameCache.size}")
            true
        } catch (error: Throwable) {
            Log.w(TAG, "FRAME_STEP_REWIND_REUSE_FAILED targetUs=$targetUs", error)
            false
        }
    }

    private fun trimCacheAfter(targetUs: Long) {
        synchronized(frameCache) {
            val iterator = frameCache.entries.iterator()
            var removed = 0
            while (iterator.hasNext()) {
                val entry = iterator.next()
                if (entry.key > targetUs) {
                    cachedBytes -= entry.value.byteCount
                    iterator.remove()
                    removed++
                }
            }
            Log.d(TAG, "FRAME_STEP_CACHE_TRIM_AFTER targetUs=$targetUs removed=$removed count=${frameCache.size} bytes=$cachedBytes range=${frameCache.keys.minOrNull() ?: -1L}..${frameCache.keys.maxOrNull() ?: -1L}")
        }
    }

    private fun findCachedFrame(targetUs: Long, reverse: Boolean): DecodedFrame? {
        if (frameCache.isEmpty()) {
            Log.d(TAG, "FRAME_STEP_CACHE_MISS direction=${if (reverse) "REV" else "FWD"} targetUs=$targetUs count=0 range=empty")
            return null
        }
        var best: RawFrame? = null
        var bestPtsUs = -1L
        var bestDistance = Long.MAX_VALUE
        // Reverse rejects genuinely newer frames, but allow a tiny timestamp-rounding
        // margin: millisecond targets such as 5133ms can represent a real 60fps
        // frame at 5133.333ms. Rejecting that 0.333ms difference selected the
        // previous frame and produced alternating 33/50ms reverse PTS gaps.
        for ((pts, raw) in frameCache) {
            if (reverse && pts > targetUs + REVERSE_PTS_ROUNDING_TOLERANCE_US) continue
            if (!reverse && pts < targetUs) continue
            val distance = abs(pts - targetUs)
            if (distance < bestDistance) {
                bestDistance = distance
                bestPtsUs = pts
                best = raw
            }
        }
        // Reverse cache is sampled at approximately 30fps. Keep cache hits
        // close to the requested target: accepting a frame 50ms behind a
        // 33ms reverse step silently skips source time and defeats the 0.50x
        // presentation cadence. If no frame is within roughly 1.5 source
        // frames, treat it as a miss and rebuild the GOP window instead.
        val tolerance = max((frameDurationUs * 3L) / 2L + 2_000L, 2_000L)
        val hit = bestDistance <= tolerance
        val rangeStart = frameCache.keys.minOrNull() ?: -1L
        val rangeEnd = frameCache.keys.maxOrNull() ?: -1L
        Log.d(TAG, "FRAME_STEP_CACHE_" + (if (hit) "HIT" else "MISS") +
            " direction=" + (if (reverse) "REV" else "FWD") +
            " targetUs=" + targetUs + " nearestUs=" + bestPtsUs +
            " deltaUs=" + bestDistance + " count=" + frameCache.size +
            " range=" + rangeStart + ".." + rangeEnd)
        if (!hit) return null
        val selected = best ?: return null
        val bitmap = rawToBitmap(selected)
        return bitmap?.let { DecodedFrame(bestPtsUs, it) }
    }

    private fun openDecoder(source: String, targetUs: Long, preserveCache: Boolean = false): Boolean {
        releaseDecoder()
        return try {
            val newExtractor = MediaExtractor()
            newExtractor.setDataSource(appContext, Uri.parse(source), null)
            var selectedTrack = -1
            var selectedFormat: MediaFormat? = null
            for (index in 0 until newExtractor.trackCount) {
                val format = newExtractor.getTrackFormat(index)
                val mime = format.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("video/")) {
                    selectedTrack = index
                    selectedFormat = format
                    break
                }
            }
            if (selectedTrack < 0 || selectedFormat == null) {
                newExtractor.release()
                return false
            }

            // Request CPU-readable flexible YUV output. Without this hint some
            // vendor decoders choose an opaque output layout for which getOutputImage()
            // may return null even though dequeueOutputBuffer succeeds.
            val format = MediaFormat(selectedFormat)
            val mime = format.getString(MediaFormat.KEY_MIME) ?: run {
                newExtractor.release()
                return false
            }
            val fps = if (format.containsKey(MediaFormat.KEY_FRAME_RATE)) {
                format.getInteger(MediaFormat.KEY_FRAME_RATE).coerceIn(1, 240)
            } else 30
            frameDurationUs = (1_000_000L / fps).coerceAtLeast(1L)

            newExtractor.selectTrack(selectedTrack)
            // This is only done when initializing/reinitializing a decoder.
            newExtractor.seekTo(targetUs.coerceAtLeast(0L), MediaExtractor.SEEK_TO_PREVIOUS_SYNC)

            var newCodec: MediaCodec? = null
            try {
                format.setInteger(
                    MediaFormat.KEY_COLOR_FORMAT,
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible
                )
                newCodec = MediaCodec.createDecoderByType(mime)
                // Ask the hardware decoder to stay in a high-throughput mode.
                // Some vendor codecs reject these hints, so retry without them.
                runCatching {
                    format.setInteger(MediaFormat.KEY_OPERATING_RATE, 120)
                    format.setInteger(MediaFormat.KEY_PRIORITY, 0)
                }
                try {
                    // Output Surface sengaja null: FrameStepReader mengambil Image/Bitmap
                    // lewat getOutputImage(), sedangkan SurfaceView/TextureView tetap
                    // dimiliki ExoPlayer. Kedua decoder tidak berbagi Surface.
                    newCodec.configure(format, null, null, 0)
                } catch (_: Throwable) {
                    // Retry once without performance hints for vendor codecs
                    // that reject KEY_OPERATING_RATE or KEY_PRIORITY.
                    runCatching { format.removeKey(MediaFormat.KEY_OPERATING_RATE) }
                    runCatching { format.removeKey(MediaFormat.KEY_PRIORITY) }
                    runCatching { newCodec.release() }
                    newCodec = MediaCodec.createDecoderByType(mime)
                    newCodec.configure(format, null, null, 0)
                }
                newCodec.start()
            } catch (error: Throwable) {
                runCatching { newCodec?.stop() }
                runCatching { newCodec?.release() }
                newExtractor.release()
                Log.w(TAG, "Hardware frame-step decoder init failed for $mime", error)
                return false
            }

            extractor = newExtractor
            codec = newCodec
            activeSource = source
            activeMime = mime
            inputEos = false
            outputEos = false
            lastDecodedPtsUs = -1L
            if (!preserveCache) {
                synchronized(frameCache) {
                    frameCache.clear()
                    cachedBytes = 0L
                }
            }
            Log.d(TAG, "FRAME_STEP_DECODER_OPEN targetUs=" + targetUs + " preserveCache=" + preserveCache + " cache=" + frameCache.size)
            true
        } catch (error: Throwable) {
            Log.w(TAG, "Frame-step source open failed", error)
            releaseDecoder()
            false
        }
    }

    private fun decodeForwardUntil(targetUs: Long, requestGeneration: Long, cacheAllFrames: Boolean = false, reverseCacheAnchorUs: Long? = null): DecodedFrame? {
        val activeCodec = codec ?: return null
        val activeExtractor = extractor ?: return null
        val info = MediaCodec.BufferInfo()
        var iterations = 0
        val startedAt = SystemClock.elapsedRealtime()
        var lastOutputPtsUs = -1L
        var closestFrame: DecodedFrame? = null
        var closestDistanceUs = Long.MAX_VALUE
        var firstOutputImageLogged = false
        // Measure reverse refill cadence from actual output PTS, not nominal FPS metadata.
        var lastReverseCachedPtsUs = -1L
        var observedSourceIntervalUs = frameDurationUs
        // Cold start/resync decodes forward from the previous sync sample.
        // Allow the initial GOP to decode; keep the warm sequential path bounded.
        val coldStart = lastDecodedPtsUs < 0L
        // Reverse cache misses must decode forward from a preceding sync sample.
        // A 2.5s cold-start budget was too short on long GOPs at 1080p: the
        // dedicated reverse decoder timed out before reaching its first target.
        // Give reverse GOP reconstruction a bounded but realistic window.
        val reverseRefill = reverseCacheAnchorUs != null
        val decodeTimeoutMs = when {
            coldStart && reverseRefill -> REVERSE_GOP_DECODE_TIMEOUT_MS
            coldStart -> INITIAL_DECODE_TIMEOUT_MS
            else -> MAX_DECODE_TIMEOUT_MS
        }
        val maxIterations = when {
            coldStart && reverseRefill -> REVERSE_GOP_DECODE_ITERATIONS
            coldStart -> INITIAL_DECODE_ITERATIONS
            else -> MAX_DECODE_ITERATIONS
        }

        while (!outputEos && iterations++ < maxIterations &&
            SystemClock.elapsedRealtime() - startedAt < decodeTimeoutMs
        ) {
            if (requestGeneration != generation.get() || isClosed()) return null

            if (!inputEos) {
                val inputIndex = activeCodec.dequeueInputBuffer(CODEC_DEQUEUE_TIMEOUT_US)
                if (inputIndex >= 0) {
                    val inputBuffer = activeCodec.getInputBuffer(inputIndex)
                    if (inputBuffer == null) {
                        activeCodec.queueInputBuffer(inputIndex, 0, 0, 0L, 0)
                    } else {
                        val sampleSize = activeExtractor.readSampleData(inputBuffer, 0)
                        if (sampleSize < 0) {
                            activeCodec.queueInputBuffer(
                                inputIndex, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM
                            )
                            inputEos = true
                        } else {
                            val pts = activeExtractor.sampleTime
                            activeCodec.queueInputBuffer(
                                inputIndex, 0, sampleSize, pts, activeExtractor.sampleFlags
                            )
                            activeExtractor.advance()
                        }
                    }
                }
            }

            val outputIndex = activeCodec.dequeueOutputBuffer(info, CODEC_DEQUEUE_TIMEOUT_US)
            when {
                outputIndex >= 0 -> {
                    val isEos = (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                    var rawFrame: RawFrame? = null
                    val ptsUs = info.presentationTimeUs
                    if (lastOutputPtsUs >= 0L && ptsUs > lastOutputPtsUs) {
                        observedSourceIntervalUs = (ptsUs - lastOutputPtsUs).coerceIn(1_000L, 1_000_000L)
                    }
                    // MediaCodec may need to decode an entire GOP after seekTo().
                    // Converting every intermediate 1080p YUV frame to ARGB is
                    // expensive and can exhaust the cold-start window. Only materialize
                    // frames close enough to be a valid target/nearest-frame candidate.
                    val candidateDistance = abs(ptsUs - targetUs)
                    // During reverse cache refill, retain only the half-rate cadence
                    // requested by Frame Step (about 30fps for a 60fps source).
                    // This nearly doubles the useful reverse window without lowering
                    // preview resolution or allocating Bitmaps for unused 60fps frames.
                    val reverseCadenceFrame = if (reverseCacheAnchorUs != null) {
                        val cadenceUs = 33_333L
                        val due = lastReverseCachedPtsUs < 0L ||
                            ptsUs - lastReverseCachedPtsUs >=
                            (cadenceUs - observedSourceIntervalUs / 2L).coerceAtLeast(1L)
                        if (due) lastReverseCachedPtsUs = ptsUs
                        due
                    } else false
                    // During reverse GOP refill, cadence sampling is only for the
                    // rolling cache. Never let that sampling skip the one frame closest
                    // to the requested target: otherwise the first output at/after the
                    // target can terminate the decode with closestFrame still null.
                    val reverseTargetCandidate = reverseCacheAnchorUs != null &&
                        ptsUs <= targetUs + REVERSE_PTS_ROUNDING_TOLERANCE_US &&
                        candidateDistance <= NEAREST_FRAME_TOLERANCE_US
                    val shouldConvert = info.size > 0 && (
                        (cacheAllFrames && (reverseCadenceFrame || reverseTargetCandidate)) ||
                        (!cacheAllFrames && (candidateDistance <= NEAREST_FRAME_TOLERANCE_US ||
                            ptsUs >= targetUs - (frameDurationUs / 2L)))
                    )
                    if (shouldConvert) {
                        val conversionStartedAt = SystemClock.elapsedRealtime()
                        val image = runCatching { activeCodec.getOutputImage(outputIndex) }.getOrNull()
                        if (image != null) {
                            if (!firstOutputImageLogged) {
                                firstOutputImageLogged = true
                                Log.d(TAG, "FRAME_STEP_IMAGE_INFO ptsUs=${info.presentationTimeUs} imageFormat=${image.format} width=${image.width} height=${image.height} planes=${image.planes.size} crop=${image.cropRect} strides=${image.planes.joinToString { "${it.rowStride}/${it.pixelStride}" }}")
                            }
                            rawFrame = try {
                                imageToRaw(image)
                            } catch (error: Throwable) {
                                Log.w(TAG, "FRAME_STEP_IMAGE_CONVERSION_EXCEPTION ptsUs=${info.presentationTimeUs} imageFormat=${image.format}", error)
                                null
                            } finally {
                                image.close()
                            }
                        } else {
                            val outputFormat = runCatching { activeCodec.outputFormat }.getOrNull()
                            val colorFormat = outputFormat?.let {
                                if (it.containsKey(MediaFormat.KEY_COLOR_FORMAT))
                                    it.getInteger(MediaFormat.KEY_COLOR_FORMAT) else -1
                            } ?: -1
                            Log.w(TAG, "FRAME_STEP_OUTPUT_IMAGE_NULL ptsUs=${info.presentationTimeUs} size=${info.size} colorFormat=$colorFormat format=$outputFormat")
                        }
                        if (image != null && rawFrame == null) {
                            Log.w(TAG, "FRAME_STEP_IMAGE_REJECTED ptsUs=${info.presentationTimeUs} imageFormat=${image.format} width=${image.width} height=${image.height} planes=${image.planes.size}")
                        }
                        Log.d(TAG, "FRAME_STEP_RAW_COPY_COST ptsUs=$ptsUs durationMs=${SystemClock.elapsedRealtime() - conversionStartedAt} bytes=${rawFrame?.byteCount ?: 0L}")
                    }
                    activeCodec.releaseOutputBuffer(outputIndex, false)
                    lastOutputPtsUs = ptsUs
                    // Track decoder progress even when intermediate images are skipped.
                    lastDecodedPtsUs = ptsUs

                    if (rawFrame != null) {
                        putCachedFrame(ptsUs, rawFrame)
                        // Keep only the nearest eligible frame as a Bitmap; intermediate
                        // reverse refill frames remain compact YUV cache entries.
                        val eligibleForTarget = reverseCacheAnchorUs == null ||
                            ptsUs <= targetUs + REVERSE_PTS_ROUNDING_TOLERANCE_US
                        if (eligibleForTarget && candidateDistance < closestDistanceUs) {
                            val selectedBitmap = rawToBitmap(rawFrame)
                            if (selectedBitmap != null) {
                                closestDistanceUs = candidateDistance
                                closestFrame = DecodedFrame(ptsUs, selectedBitmap)
                            }
                        }
                        if (ptsUs >= targetUs - (frameDurationUs / 2L)) return closestFrame
                    }
                    if (isEos) {
                        outputEos = true
                        break
                    }
                }
                outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    val outputFormat = runCatching { activeCodec.outputFormat }.getOrNull()
                    val colorFormat = outputFormat?.let {
                        if (it.containsKey(MediaFormat.KEY_COLOR_FORMAT))
                            it.getInteger(MediaFormat.KEY_COLOR_FORMAT) else -1
                    } ?: -1
                    Log.d(TAG, "FRAME_STEP_OUTPUT_FORMAT format=$outputFormat colorFormat=$colorFormat")
                }
                outputIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                    if (inputEos) {
                        // Allow the codec another iteration to emit its EOS buffer.
                    }
                }
            }
        }
        if (!outputEos && requestGeneration == generation.get() && !isClosed()) {
            Log.w(TAG, "FRAME_STEP_DECODE_TIMEOUT targetUs=$targetUs lastOutputPtsUs=$lastOutputPtsUs inputEos=$inputEos outputEos=$outputEos iterations=$iterations elapsedMs=${SystemClock.elapsedRealtime() - startedAt}")
        }
        // A VFR stream may not contain the requested millisecond. Return the closest
        // real decoded PTS rather than reporting a miss for a nonexistent timestamp.
        if (closestFrame != null && closestDistanceUs <= NEAREST_FRAME_TOLERANCE_US) {
            Log.d(TAG, "FRAME_STEP_NEAREST_PTS targetUs=$targetUs actualPtsUs=${closestFrame!!.ptsUs} deltaUs=$closestDistanceUs")
            return closestFrame
        }
        return null
    }

    private fun maybeStartReverseBackfill(targetUs: Long, expectedIntervalUs: Long) {
        if (reverseBackfillActive || codec == null || extractor == null) return
        val oldestPts = synchronized(frameCache) { frameCache.keys.minOrNull() ?: -1L }
        if (oldestPts <= 0L || targetUs < oldestPts) return
        val runwayUs = targetUs - oldestPts
        if (runwayUs > REVERSE_BACKFILL_TRIGGER_US) return
        trace("FRAME_STEP_REVERSE_BACKFILL_CONSIDER targetUs=$targetUs oldestUs=$oldestPts runwayUs=$runwayUs triggerUs=$REVERSE_BACKFILL_TRIGGER_US")
        try {
            val activeExtractor = extractor ?: return
            val activeCodec = codec ?: return
            val seekTargetUs = (oldestPts - 1L).coerceAtLeast(0L)
            activeExtractor.seekTo(seekTargetUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            activeCodec.flush()
            inputEos = false
            outputEos = false
            lastDecodedPtsUs = -1L
            reverseBackfillAnchorUs = oldestPts
            lastReverseBackfillCachedPtsUs = -1L
            // The frame just returned is already displayed; protect the next
            // reverse target before background decoding starts evicting newer PTS.
            protectedReverseTargetUs = (targetUs - expectedIntervalUs).coerceAtLeast(0L)
            protectedReverseIntervalUs = expectedIntervalUs
            reverseBackfillActive = true
            trace("FRAME_STEP_REVERSE_BACKFILL_START targetUs=" + targetUs + " oldestUs=" + oldestPts + " runwayUs=" + runwayUs)
        } catch (error: Throwable) {
            reverseBackfillActive = false
            Log.w(TAG, "FRAME_STEP_REVERSE_BACKFILL_START_FAILED", error)
        }
    }

    // One output buffer maximum per call. The drain loop checks pending user
    // requests between calls, giving presentation requests priority.
    private fun performReverseBackfillStep(): Boolean {
        if (!reverseBackfillActive) return false
        val activeCodec = codec ?: run { reverseBackfillActive = false; return false }
        val activeExtractor = extractor ?: run { reverseBackfillActive = false; return false }
        try {
            if (!inputEos) {
                val inputIndex = activeCodec.dequeueInputBuffer(0L)
                if (inputIndex >= 0) {
                    val input = activeCodec.getInputBuffer(inputIndex)
                    if (input == null) {
                        activeCodec.queueInputBuffer(inputIndex, 0, 0, 0L, 0)
                    } else {
                        val size = activeExtractor.readSampleData(input, 0)
                        if (size < 0) {
                            activeCodec.queueInputBuffer(inputIndex, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputEos = true
                        } else {
                            activeCodec.queueInputBuffer(inputIndex, 0, size, activeExtractor.sampleTime, activeExtractor.sampleFlags)
                            activeExtractor.advance()
                        }
                    }
                }
            }
            val info = MediaCodec.BufferInfo()
            val outputIndex = activeCodec.dequeueOutputBuffer(info, 0L)
            when {
                outputIndex >= 0 -> {
                    val ptsUs = info.presentationTimeUs
                    val isEos = (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                    if (ptsUs >= reverseBackfillAnchorUs) {
                        activeCodec.releaseOutputBuffer(outputIndex, false)
                        reverseBackfillActive = false
                        trace("FRAME_STEP_REVERSE_BACKFILL_READY anchorUs=" + reverseBackfillAnchorUs + " reachedPtsUs=" + ptsUs)
                        return false
                    }
                    val cadenceDue = lastReverseBackfillCachedPtsUs < 0L ||
                        ptsUs - lastReverseBackfillCachedPtsUs >= 33_333L
                    if (info.size > 0 && cadenceDue) {
                        val image = runCatching { activeCodec.getOutputImage(outputIndex) }.getOrNull()
                        val raw = if (image != null) try { imageToRaw(image) } finally { image.close() } else null
                        if (raw != null) {
                            putCachedFrame(ptsUs, raw)
                            lastReverseBackfillCachedPtsUs = ptsUs
                            Log.d(TAG, "FRAME_STEP_REVERSE_BACKFILL_FRAME ptsUs=" + ptsUs)
                        }
                    }
                    activeCodec.releaseOutputBuffer(outputIndex, false)
                    lastDecodedPtsUs = ptsUs
                    if (isEos) {
                        outputEos = true
                        reverseBackfillActive = false
                        Log.d(TAG, "FRAME_STEP_REVERSE_BACKFILL_EOS")
                        return false
                    }
                }
                outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    Log.d(TAG, "FRAME_STEP_REVERSE_BACKFILL_FORMAT_CHANGED")
                }
                outputIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> SystemClock.sleep(1L)
            }
            return reverseBackfillActive
        } catch (error: Throwable) {
            reverseBackfillActive = false
            Log.w(TAG, "FRAME_STEP_REVERSE_BACKFILL_FAILED", error)
            return false
        }
    }

    /** Decode one output ahead; it is cached for the next half-speed presentation. */
    private fun prefetchOneOutput(requestGeneration: Long) {
        val activeCodec = codec ?: return
        val activeExtractor = extractor ?: return
        val started = SystemClock.elapsedRealtime()
        val info = MediaCodec.BufferInfo()
        var iterations = 0
        var preparedFrames = 0
        val framesToPrepare = (33_333L / frameDurationUs.coerceAtLeast(1L)).toInt().coerceAtLeast(1)
        while (preparedFrames < framesToPrepare && iterations++ < PREFETCH_MAX_ITERATIONS &&
            SystemClock.elapsedRealtime() - started < PREFETCH_TIMEOUT_MS &&
            requestGeneration == generation.get() && !isClosed() && !outputEos
        ) {
            if (!inputEos) {
                val inputIndex = activeCodec.dequeueInputBuffer(CODEC_DEQUEUE_TIMEOUT_US)
                if (inputIndex >= 0) {
                    val input = activeCodec.getInputBuffer(inputIndex)
                    if (input == null) {
                        activeCodec.queueInputBuffer(inputIndex, 0, 0, 0L, 0)
                    } else {
                        val size = activeExtractor.readSampleData(input, 0)
                        if (size < 0) {
                            activeCodec.queueInputBuffer(inputIndex, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputEos = true
                        } else {
                            activeCodec.queueInputBuffer(inputIndex, 0, size, activeExtractor.sampleTime, activeExtractor.sampleFlags)
                            activeExtractor.advance()
                        }
                    }
                }
            }
            val output = activeCodec.dequeueOutputBuffer(info, CODEC_DEQUEUE_TIMEOUT_US)
            if (output >= 0) {
                val pts = info.presentationTimeUs
                val image = if (info.size > 0) runCatching { activeCodec.getOutputImage(output) }.getOrNull() else null
                val rawFrame = if (image != null) try { imageToRaw(image) } finally { image.close() } else null
                activeCodec.releaseOutputBuffer(output, false)
                if (rawFrame != null) {
                    lastDecodedPtsUs = pts
                    putCachedFrame(pts, rawFrame)
                    preparedFrames++
                    Log.d(TAG, "FRAME_STEP_PREFETCH_BUFFERED ptsUs=$pts prepared=$preparedFrames/$framesToPrepare")
                }
                if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) outputEos = true
            }
            if (output == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) continue
        }
    }

    private fun putCachedFrame(ptsUs: Long, raw: RawFrame) {
        synchronized(frameCache) {
            val previous = frameCache.put(ptsUs, raw)
            if (previous != null) cachedBytes -= previous.byteCount
            cachedBytes += raw.byteCount
            while (frameCache.size > maxCachedFrames || cachedBytes > maxCacheBytes) {
                if (reverseBackfillActive) {
                    val protectedPts = protectedReverseTargetUs.takeIf { it >= 0L }
                    val protectedEntryPts = protectedPts?.let { target ->
                        frameCache.keys
                            .asSequence()
                            .filter { pts ->
                                pts <= target + REVERSE_PTS_ROUNDING_TOLERANCE_US &&
                                    abs(pts - target) <= max(
                                        (protectedReverseIntervalUs.takeIf { it > 0L } ?: frameDurationUs) * 3L / 4L + 2_000L,
                                        frameDurationUs * 3L / 2L + 2_000L
                                    )
                            }
                            .minByOrNull { abs(it - target) }
                    }
                    // Evict the newest unprotected frame. If the target is the
                    // only cached frame, fall back to it rather than exceed the
                    // hard cache budget indefinitely.
                    val newestUnprotectedPts = frameCache.keys
                        .asSequence()
                        .filter { it != protectedEntryPts }
                        .maxOrNull()
                    val evictPts = newestUnprotectedPts ?: frameCache.keys.maxOrNull() ?: break
                    val removed = frameCache.remove(evictPts) ?: break
                    cachedBytes -= removed.byteCount
                    if (evictPts == protectedEntryPts) {
                        trace("FRAME_STEP_REVERSE_TARGET_PIN_EVICTED targetUs=$protectedPts ptsUs=$evictPts reason=cache-budget", warning = true)
                    }
                } else {
                    val iterator = frameCache.entries.iterator()
                    if (!iterator.hasNext()) break
                    val oldest = iterator.next()
                    cachedBytes -= oldest.value.byteCount
                    iterator.remove()
                }
            }
        }
    }

    /**
     * Copy decoder output into compact immutable YUV planes. Intermediate GOP
     * frames no longer pay the CPU cost of full YUV-to-ARGB conversion.
     */
    private fun imageToRaw(image: android.media.Image): RawFrame? {
        if (image.format != android.graphics.ImageFormat.YUV_420_888) {
            Log.w(TAG, "FRAME_STEP_UNSUPPORTED_IMAGE_FORMAT format=${image.format} width=${image.width} height=${image.height}")
            return null
        }
        val planes = image.planes
        if (image.width <= 0 || image.height <= 0 || planes.size < 3) return null
        val yBuffer = planes[0].buffer.duplicate()
        val uBuffer = planes[1].buffer.duplicate()
        val vBuffer = planes[2].buffer.duplicate()
        if (!yBuffer.hasRemaining() || !uBuffer.hasRemaining() || !vBuffer.hasRemaining()) return null
        val y = ByteArray(yBuffer.remaining()).also { yBuffer.get(it) }
        val u = ByteArray(uBuffer.remaining()).also { uBuffer.get(it) }
        val v = ByteArray(vBuffer.remaining()).also { vBuffer.get(it) }
        val crop = image.cropRect
        if (crop.width() <= 0 || crop.height() <= 0) return null
        return RawFrame(
            y, u, v, image.width, image.height,
            crop.left, crop.top, crop.right, crop.bottom,
            planes[0].rowStride, planes[1].rowStride, planes[2].rowStride,
            planes[0].pixelStride, planes[1].pixelStride, planes[2].pixelStride
        )
    }

    /** Convert only the selected cached frame to ARGB for the existing ImageView. */
    private fun rawToBitmap(frame: RawFrame): Bitmap? {
        val outWidth = frame.cropRight - frame.cropLeft
        val outHeight = frame.cropBottom - frame.cropTop
        if (outWidth <= 0 || outHeight <= 0) return null
        val pixelCount = outWidth * outHeight
        if (pixelScratch.size < pixelCount) pixelScratch = IntArray(pixelCount)
        var out = 0
        for (row in frame.cropTop until frame.cropBottom) {
            val yBase = row * frame.yRowStride
            val chromaRow = row shr 1
            val uBase = chromaRow * frame.uRowStride
            val vBase = chromaRow * frame.vRowStride
            var chromaIndex = -1
            var lastU = 0
            var lastV = 0
            for (x in 0 until outWidth) {
                val sourceX = frame.cropLeft + x
                val yIndex = yBase + sourceX * frame.yPixelStride
                val chromaCol = sourceX shr 1
                val uIndex = uBase + chromaCol * frame.uPixelStride
                val vIndex = vBase + chromaCol * frame.vPixelStride
                if (yIndex !in frame.y.indices || uIndex !in frame.u.indices || vIndex !in frame.v.indices) return null
                if (chromaCol != chromaIndex) {
                    chromaIndex = chromaCol
                    lastU = (frame.u[uIndex].toInt() and 0xff) - 128
                    lastV = (frame.v[vIndex].toInt() and 0xff) - 128
                }
                val y = frame.y[yIndex].toInt() and 0xff
                val yy = 298 * max(0, y - 16)
                val red = ((yy + 409 * lastV + 128) shr 8).coerceIn(0, 255)
                val green = ((yy - 100 * lastU - 208 * lastV + 128) shr 8).coerceIn(0, 255)
                val blue = ((yy + 516 * lastU + 128) shr 8).coerceIn(0, 255)
                pixelScratch[out++] = (0xff shl 24) or (red shl 16) or (green shl 8) or blue
            }
        }
        return Bitmap.createBitmap(pixelScratch, 0, outWidth, outWidth, outHeight, Bitmap.Config.ARGB_8888)
    }

    /** Batalkan pekerjaan sesi lama dan paksa decoder dibangun ulang pada request berikutnya. */
    /** Dipanggil dari listener ExoPlayer setiap kali playback/posisi berubah. */
    fun markNeedsResync(reason: String) {
        needsResync = true
        Log.d(TAG, "FRAME_STEP_RESYNC_REQUIRED reason=$reason")
    }

    fun resetForNewSession() {
        generation.incrementAndGet()
        sequence.incrementAndGet()
        synchronized(lock) { pending = null }
        needsResync = true
        reverseBackfillActive = false
        forceReopenOnNextRequest = false
        lastRequestedTargetUs = -1L
        lastRequestWasReverse = false
        Log.d(TAG, "Frame-step session reset; next request performs one resync")
    }

    fun cancelPending() {
        generation.incrementAndGet()
        sequence.incrementAndGet()
        reverseBackfillActive = false
        synchronized(lock) { pending = null }
    }

    private fun isClosed(): Boolean = synchronized(lock) { closed }

    private fun releaseDecoder() {
        runCatching { codec?.stop() }
        runCatching { codec?.release() }
        runCatching { extractor?.release() }
        codec = null
        extractor = null
        activeSource = null
        activeMime = null
        inputEos = false
        outputEos = false
        lastDecodedPtsUs = -1L
        reverseBackfillActive = false
        reverseBackfillAnchorUs = -1L
        lastReverseBackfillCachedPtsUs = -1L
    }

    override fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true
            pending = null
        }
        generation.incrementAndGet()
        sequence.incrementAndGet()
        reverseBackfillActive = false
        worker.shutdownNow()
        releaseDecoder()
        synchronized(frameCache) {
            frameCache.clear()
            cachedBytes = 0L
        }
    }

    companion object {
        private const val TAG = "CupcakeFrameStep"
        private const val CODEC_DEQUEUE_TIMEOUT_US = 10_000L
        private const val INITIAL_DECODE_ITERATIONS = 600
        private const val INITIAL_DECODE_TIMEOUT_MS = 2_500L
        private const val REVERSE_GOP_DECODE_TIMEOUT_MS = 8_000L
        private const val REVERSE_GOP_DECODE_ITERATIONS = 2_400
        private const val MAX_DECODE_ITERATIONS = 100
        private const val MAX_DECODE_TIMEOUT_MS = 350L
        private const val NEAREST_FRAME_TOLERANCE_US = 100_000L
        // Allow sub-frame PTS differences caused by converting 60fps timestamps
        // to integer milliseconds for timeline targets (e.g. 5133.333ms -> 5133ms).
        private const val REVERSE_PTS_ROUNDING_TOLERANCE_US = 2_000L
        private const val PREFETCH_TIMEOUT_MS = 100L
        private const val PREFETCH_MAX_ITERATIONS = 32
        private const val REVERSE_BACKFILL_TRIGGER_US = 1_500_000L
    }
}
