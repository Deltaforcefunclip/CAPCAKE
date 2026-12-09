package com.kanzz.editor

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import android.util.Log
import java.io.File
import java.util.ArrayDeque
import java.util.concurrent.Executors
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Persistent high-resolution frame cache used only while the main timeline is scrubbed.
 * Independent from TimelineView's 80x48 tile thumbnails.
 */
class ScrubPreviewCache(context: Context) {

    private data class Request(
        val projectId: String,
        val clipId: String,
        val sourceUri: String,
        val timeMs: Long,
        val key: String,
        val generation: Long
    )

    private val appContext = context.applicationContext
    private val rootDirectory = File(appContext.filesDir, "scrub_preview_cache")
    private val mainHandler = Handler(Looper.getMainLooper())
    private val executor = Executors.newSingleThreadExecutor()
    private val lock = Any()
    private val queue = ArrayDeque<Request>()
    private val queuedKeys = mutableSetOf<String>()
    private val callbacks = mutableMapOf<String, MutableList<(Bitmap?) -> Unit>>()
    private val clipGenerations = mutableMapOf<String, Long>()
    private val deletedProjects = mutableSetOf<String>()
    private var workerRunning = false
    @Volatile private var closed = false
    private var writesSinceTrim = 0

    private val memoryCache = object : LruCache<String, Bitmap>(18 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }

    /** Sampling 250ms (4 fps); disk lookup and extraction always run off the UI thread. */
    fun request(
        projectId: String,
        clipId: String,
        sourceUri: String,
        sourceTimeMs: Long,
        callback: (Bitmap?) -> Unit
    ) {
        if (closed || projectId.isBlank() || clipId.isBlank()) {
            callback(null)
            return
        }

        val bucketMs = (((sourceTimeMs.coerceAtLeast(0L) + SAMPLE_INTERVAL_MS / 2L) /
            SAMPLE_INTERVAL_MS) * SAMPLE_INTERVAL_MS)
        val key = "${safe(projectId)}/${safe(clipId)}/$bucketMs"
        val cached = memoryCache.get(key)
        if (cached != null && !cached.isRecycled) {
            var startPrefetchWorker = false
            synchronized(lock) {
                if (!closed && projectId !in deletedProjects) {
                    enqueueAdjacentPrefetchLocked(projectId, clipId, sourceUri, bucketMs)
                    if (!workerRunning && queue.isNotEmpty()) {
                        workerRunning = true
                        startPrefetchWorker = true
                    }
                }
            }
            if (startPrefetchWorker) {
                runCatching { executor.execute { drainQueue() } }
                    .onFailure { synchronized(lock) { workerRunning = false } }
            }
            Log.d("CAPCAKE_RENDER", "SCRUB_CACHE_HIT source=RAM clip=${clipId.take(8)} time=${bucketMs}ms")
            callback(cached)
            return
        }

        var startWorker = false
        var rejectedCallbacks: List<(Bitmap?) -> Unit> = emptyList()
        synchronized(lock) {
            if (closed || projectId in deletedProjects) {
                rejectedCallbacks = listOf(callback)
            } else {
                val existing = callbacks[key]
                if (existing != null) {
                    existing.add(callback)
                } else if (key in queuedKeys) {
                    callbacks.getOrPut(key) { mutableListOf() }.add(callback)
                } else {
                    callbacks[key] = mutableListOf(callback)
                    val clipGeneration = clipGenerations["$projectId/$clipId"] ?: 0L
                    queue.addFirst(Request(projectId, clipId, sourceUri, bucketMs, key, clipGeneration))
                    queuedKeys.add(key)

                    enqueueAdjacentPrefetchLocked(projectId, clipId, sourceUri, bucketMs, clipGeneration)

                    // Batasi antrean agar gerakan jari terbaru tetap diprioritaskan.
                    while (queue.size > MAX_PENDING_REQUESTS) {
                        val dropped = queue.removeLast()
                        queuedKeys.remove(dropped.key)
                        rejectedCallbacks += callbacks.remove(dropped.key).orEmpty()
                    }
                    if (!workerRunning) {
                        workerRunning = true
                        startWorker = true
                    }
                }
            }
        }
        rejectedCallbacks.forEach { cb -> mainHandler.post { cb(null) } }
        if (startWorker) {
            try {
                executor.execute { drainQueue() }
            } catch (_: Exception) {
                synchronized(lock) { workerRunning = false }
            }
        }
    }

    /**
     * Queue one frame on either side of the current bucket. Also called on RAM
     * hits so a warm current frame can still prepare the next scrub targets.
     * Existing callbacks entries include in-flight work and prevent duplicates.
     * Caller must hold lock.
     */
    private fun enqueueAdjacentPrefetchLocked(
        projectId: String,
        clipId: String,
        sourceUri: String,
        bucketMs: Long,
        generation: Long = clipGenerations["$projectId/$clipId"] ?: 0L
    ) {
        listOf(bucketMs - SAMPLE_INTERVAL_MS, bucketMs + SAMPLE_INTERVAL_MS)
            .filter { it >= 0L }
            .forEach { nearbyMs ->
                val nearbyKey = "${safe(projectId)}/${safe(clipId)}/$nearbyMs"
                if (nearbyKey !in queuedKeys && nearbyKey !in callbacks &&
                    memoryCache.get(nearbyKey) == null &&
                    !frameFile(projectId, clipId, nearbyMs).isFile
                ) {
                    queue.addLast(
                        Request(projectId, clipId, sourceUri, nearbyMs, nearbyKey, generation)
                    )
                    queuedKeys.add(nearbyKey)
                    callbacks[nearbyKey] = mutableListOf()
                }
            }
        while (queue.size > MAX_PENDING_REQUESTS) {
            val dropped = queue.removeLast()
            queuedKeys.remove(dropped.key)
            callbacks.remove(dropped.key)
        }
    }

    private fun drainQueue() {
        val retrievers = mutableMapOf<String, MediaMetadataRetriever>()
        try {
            while (!closed) {
                val request = synchronized(lock) {
                    if (queue.isEmpty()) null else queue.removeFirst().also { queuedKeys.remove(it.key) }
                } ?: break

                val bitmap = runCatching {
                    loadOrExtract(request, retrievers)
                }.getOrNull()
                val listeners = synchronized(lock) { callbacks.remove(request.key).orEmpty() }
                if (listeners.isNotEmpty()) {
                    mainHandler.post {
                        listeners.forEach { callback ->
                            if (!closed) callback(bitmap)
                        }
                    }
                }
            }
        } finally {
            retrievers.values.forEach { retriever ->
                runCatching { retriever.release() }
            }
            var restartWorker = false
            synchronized(lock) {
                workerRunning = false
                if (!closed && queue.isNotEmpty()) {
                    workerRunning = true
                    restartWorker = true
                }
            }
            if (restartWorker) {
                runCatching { executor.execute { drainQueue() } }
            }
        }
    }

    private fun loadOrExtract(
        request: Request,
        retrievers: MutableMap<String, MediaMetadataRetriever>
    ): Bitmap? {
        if (isDeleted(request)) return null
        val file = frameFile(request.projectId, request.clipId, request.timeMs)
        if (file.isFile && file.length() > 0L) {
            val diskBitmap = runCatching { BitmapFactory.decodeFile(file.absolutePath) }.getOrNull()
            if (diskBitmap != null) {
                val accepted = synchronized(lock) {
                    if (isDeletedLocked(request)) {
                        false
                    } else {
                        file.setLastModified(System.currentTimeMillis())
                        memoryCache.put(request.key, diskBitmap)
                        true
                    }
                }
                if (!accepted) {
                    if (!diskBitmap.isRecycled) diskBitmap.recycle()
                    return null
                }
                Log.d("CAPCAKE_RENDER", "SCRUB_CACHE_HIT source=DISK clip=${request.clipId.take(8)} time=${request.timeMs}ms")
                return diskBitmap
            }
        }

        return try {
            val retriever = retrievers.getOrPut(request.sourceUri) {
                MediaMetadataRetriever().apply {
                    setDataSource(appContext, Uri.parse(request.sourceUri))
                }
            }
            val sourceWidth = retriever.extractMetadata(
                MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH
            )?.toIntOrNull()?.coerceAtLeast(1) ?: 854
            val sourceHeight = retriever.extractMetadata(
                MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT
            )?.toIntOrNull()?.coerceAtLeast(1) ?: 480
            val rotation = retriever.extractMetadata(
                MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION
            )?.toIntOrNull() ?: 0
            val width = if (rotation == 90 || rotation == 270) sourceHeight else sourceWidth
            val height = if (rotation == 90 || rotation == 270) sourceWidth else sourceHeight
            val scale = min(1f, min(MAX_FRAME_EDGE.toFloat() / width, MAX_FRAME_EDGE.toFloat() / height))
            val targetWidth = (width * scale).roundToInt().coerceAtLeast(1)
            val targetHeight = (height * scale).roundToInt().coerceAtLeast(1)
            val extracted = retriever.getScaledFrameAtTime(
                request.timeMs * 1_000L,
                MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                targetWidth,
                targetHeight
            ) ?: return null

            var shouldTrimDisk = false
            synchronized(lock) {
                if (isDeletedLocked(request)) {
                    if (!extracted.isRecycled) extracted.recycle()
                    return null
                }
                runCatching {
                    file.parentFile?.mkdirs()
                    file.outputStream().use { output ->
                        extracted.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, output)
                    }
                    writesSinceTrim++
                    if (writesSinceTrim >= TRIM_EVERY_WRITES) {
                        writesSinceTrim = 0
                        shouldTrimDisk = true
                    }
                }
                memoryCache.put(request.key, extracted)
            }
            if (shouldTrimDisk) trimProjectDiskCache(request.projectId)
            Log.d("CAPCAKE_RENDER", "SCRUB_CACHE_EXTRACT clip=${request.clipId.take(8)} time=${request.timeMs}ms size=${extracted.width}x${extracted.height}")
            extracted
        } catch (error: Exception) {
            Log.w("CAPCAKE_RENDER", "SCRUB_CACHE_EXTRACT_FAILED clip=${request.clipId.take(8)} time=${request.timeMs}ms", error)
            null
        }
    }

    private fun isDeleted(request: Request): Boolean = synchronized(lock) {
        isDeletedLocked(request)
    }

    private fun isDeletedLocked(request: Request): Boolean =
        closed || request.projectId in deletedProjects ||
            request.generation != (clipGenerations["${request.projectId}/${request.clipId}"] ?: 0L)

    private fun frameFile(projectId: String, clipId: String, timeMs: Long): File =
        File(File(File(rootDirectory, safe(projectId)), safe(clipId)), "$timeMs.jpg")

    private fun trimProjectDiskCache(projectId: String) {
        val projectDirectory = File(rootDirectory, safe(projectId))
        val files = projectDirectory.walkTopDown()
            .filter { it.isFile && it.extension.equals("jpg", ignoreCase = true) }
            .toList()
        if (files.size <= MAX_DISK_FRAMES_PER_PROJECT) return
        files.sortedBy { it.lastModified() }
            .take(files.size - MAX_DISK_FRAMES_PER_PROJECT)
            .forEach { runCatching { it.delete() } }
    }

    fun deleteClipCache(projectId: String, clipId: String) {
        if (projectId.isBlank() || clipId.isBlank()) return
        val key = "$projectId/$clipId"
        val droppedCallbacks = mutableListOf<(Bitmap?) -> Unit>()
        synchronized(lock) {
            clipGenerations[key] = (clipGenerations[key] ?: 0L) + 1L
            val iterator = queue.iterator()
            while (iterator.hasNext()) {
                val request = iterator.next()
                if (request.projectId == projectId && request.clipId == clipId) {
                    iterator.remove()
                    queuedKeys.remove(request.key)
                    droppedCallbacks += callbacks.remove(request.key).orEmpty()
                }
            }
        }
        droppedCallbacks.forEach { callback -> mainHandler.post { callback(null) } }
        File(File(rootDirectory, safe(projectId)), safe(clipId)).deleteRecursively()
        memoryCache.snapshot().keys
            .filter { it.startsWith("${safe(projectId)}/${safe(clipId)}/") }
            .forEach { memoryCache.remove(it) }
    }

    fun deleteProjectCache(projectId: String) {
        if (projectId.isBlank()) return
        val droppedCallbacks = mutableListOf<(Bitmap?) -> Unit>()
        synchronized(lock) {
            deletedProjects.add(projectId)
            val iterator = queue.iterator()
            while (iterator.hasNext()) {
                val request = iterator.next()
                if (request.projectId == projectId) {
                    iterator.remove()
                    queuedKeys.remove(request.key)
                    droppedCallbacks += callbacks.remove(request.key).orEmpty()
                }
            }
        }
        droppedCallbacks.forEach { callback -> mainHandler.post { callback(null) } }
        File(rootDirectory, safe(projectId)).deleteRecursively()
        memoryCache.snapshot().keys
            .filter { it.startsWith("${safe(projectId)}/") }
            .forEach { memoryCache.remove(it) }
    }

    fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true
            queue.clear()
            callbacks.clear()
        }
        executor.shutdownNow()
        memoryCache.evictAll()
    }

    private fun safe(value: String): String =
        value.replace(Regex("[^A-Za-z0-9_-]"), "_")

    private companion object {
        const val SAMPLE_INTERVAL_MS = 250L
        const val MAX_FRAME_EDGE = 480
        const val JPEG_QUALITY = 84
        const val MAX_PENDING_REQUESTS = 12
        const val MAX_DISK_FRAMES_PER_PROJECT = 900
        const val TRIM_EVERY_WRITES = 24
    }
}
