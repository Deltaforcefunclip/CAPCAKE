package com.kanzz.editor

import android.content.Context
import android.media.MediaExtractor
import android.net.Uri
import android.provider.OpenableColumns
import android.util.LruCache
import java.util.concurrent.Executors

/**
 * Bounded, source-identity keyed index of video sync samples (GOP starts).
 *
 * This stores timestamps only. It deliberately does not pretend to be a decoded
 * pixel cache; Media3 remains the sole owner of the Overlay video output surface.
 */
internal object OverlayGopIndexCache {
    private data class Entry(
        val sourceUri: String,
        val sourceIdentity: String,
        val syncSamplesUs: LongArray
    ) {
        val byteSize: Int get() = syncSamplesUs.size * Long.SIZE_BYTES
    }

    private const val MAX_BYTES = 512 * 1024
    private val lock = Any()
    private val worker = Executors.newSingleThreadExecutor()
    private val cache = object : LruCache<String, Entry>(MAX_BYTES) {
        override fun sizeOf(key: String, value: Entry): Int = value.byteSize.coerceAtLeast(1)
    }
    private val pending = HashMap<String, Long>()
    private val sourceEpoch = HashMap<String, Long>()
    private val currentIdentityBySource = HashMap<String, String>()
    private var retainedSources: Set<String> = emptySet()

    fun request(context: Context, sourceUri: String) {
        if (sourceUri.isBlank()) return
        val appContext = context.applicationContext
        worker.execute {
            val identity = sourceIdentity(appContext, sourceUri)
            val epoch = synchronized(lock) {
                val previousIdentity = currentIdentityBySource.put(sourceUri, identity)
                if (previousIdentity != null && previousIdentity != identity) {
                    // Same URI now resolves to a different file revision.
                    sourceEpoch[sourceUri] = (sourceEpoch[sourceUri] ?: 0L) + 1L
                    cache.snapshot().filterValues { it.sourceUri == sourceUri }.keys.forEach(cache::remove)
                }
                val currentEpoch = sourceEpoch[sourceUri] ?: 0L
                if (cache.get(identity) != null || sourceUri !in retainedSources ||
                    pending[identity] == currentEpoch
                ) {
                    return@execute
                }
                pending[identity] = currentEpoch
                currentEpoch
            }
            try {
                val samples = scanSyncSamples(appContext, sourceUri)
                if (samples.isNotEmpty()) {
                    synchronized(lock) {
                        // An invalidation/project removal during scanning must win over
                        // this older asynchronous result, even if the URI is re-added.
                        if ((sourceEpoch[sourceUri] ?: 0L) == epoch &&
                            currentIdentityBySource[sourceUri] == identity &&
                            sourceUri in retainedSources
                        ) {
                            cache.put(identity, Entry(sourceUri, identity, samples))
                        }
                    }
                }
            } catch (_: Throwable) {
                // Unsupported providers/codecs simply leave Media3's normal seek path intact.
            } finally {
                synchronized(lock) {
                    if (pending[identity] == epoch) pending.remove(identity)
                }
            }
        }
    }

    /** Nearest preceding sync sample in source time; never queries a provider on the UI thread. */
    fun precedingSyncSampleUs(context: Context, sourceUri: String, sourceTimeMs: Long): Long? {
        val samples = synchronized(lock) {
            val identity = currentIdentityBySource[sourceUri] ?: return null
            cache.get(identity)?.syncSamplesUs
        } ?: return null
        val targetUs = sourceTimeMs.coerceAtLeast(0L) * 1_000L
        val index = samples.binarySearch(targetUs).let { if (it >= 0) it else -it - 2 }
        return samples.getOrNull(index.coerceAtLeast(0))
    }

    /** Keep only indexes whose source is still referenced by the current project. */
    fun retainSources(sourceUris: Set<String>) {
        synchronized(lock) {
            val next = sourceUris.toSet()
            (retainedSources - next).forEach { removed ->
                sourceEpoch[removed] = (sourceEpoch[removed] ?: 0L) + 1L
                currentIdentityBySource.remove(removed)
            }
            retainedSources = next
            val stale = cache.snapshot().filterValues { it.sourceUri !in retainedSources }.keys
            stale.forEach { cache.remove(it) }
        }
    }

    /** Drop every revision for a source when it is replaced, trimmed out or removed. */
    fun invalidate(context: Context, sourceUri: String) {
        if (sourceUri.isBlank()) return
        synchronized(lock) {
            sourceEpoch[sourceUri] = (sourceEpoch[sourceUri] ?: 0L) + 1L
            currentIdentityBySource.remove(sourceUri)
            cache.snapshot().filterValues { it.sourceUri == sourceUri }.keys.forEach(cache::remove)
        }
    }

    private fun sourceIdentity(context: Context, source: String): String {
        var size = -1L
        var modified = -1L
        runCatching {
            context.contentResolver.query(Uri.parse(source), arrayOf(OpenableColumns.SIZE, android.provider.DocumentsContract.Document.COLUMN_LAST_MODIFIED), null, null, null)
                ?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val column = cursor.getColumnIndex(OpenableColumns.SIZE)
                        if (column >= 0 && !cursor.isNull(column)) size = cursor.getLong(column)
                        val modifiedColumn = cursor.getColumnIndex(android.provider.DocumentsContract.Document.COLUMN_LAST_MODIFIED)
                        if (modifiedColumn >= 0 && !cursor.isNull(modifiedColumn)) modified = cursor.getLong(modifiedColumn)
                    }
                }
        }
        // URI + size + duration-independent provider identity. A changed URI or size
        // cannot accidentally reuse an older index.
        return "$source|size=$size|modified=$modified"
    }

    private fun scanSyncSamples(context: Context, source: String): LongArray {
        val extractor = MediaExtractor()
        val samples = ArrayList<Long>()
        try {
            extractor.setDataSource(context, Uri.parse(source), null)
            val videoTrack = (0 until extractor.trackCount).firstOrNull { index ->
                extractor.getTrackFormat(index).getString(android.media.MediaFormat.KEY_MIME)
                    ?.startsWith("video/") == true
            } ?: return LongArray(0)
            extractor.selectTrack(videoTrack)
            while (true) {
                val timeUs = extractor.sampleTime
                if (timeUs < 0L) break
                if ((extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) {
                    samples.add(timeUs)
                    // Guard against pathological media with an unexpectedly huge index.
                    if (samples.size >= 100_000) break
                }
                if (!extractor.advance()) break
            }
        } finally {
            extractor.release()
        }
        return samples.toLongArray()
    }
}
