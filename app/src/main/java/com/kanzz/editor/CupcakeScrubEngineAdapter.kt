package com.kanzz.editor

import android.content.Context
import android.net.Uri
import android.util.Log
import android.view.Surface
import android.view.SurfaceHolder
import com.cupcake.scrubengine.CupcakeScrubEngine
import com.cupcake.scrubengine.FrameStepResult
import com.cupcake.scrubengine.NativeScrubEngine
import com.cupcake.scrubengine.ScrubFrameResult
import com.cupcake.scrubengine.ScrubMode
import com.cupcake.scrubengine.VideoClipInfo

/**
 * Jembatan antara waktu timeline CAPCAKE dan waktu sumber media.
 * Adapter meneruskan request scrub ke implementasi engine C++/JNI dan
 * mengembalikan hasil setelah native renderer menyelesaikan presentasi frame.
 * Surface tetap dimiliki host; bukan Surface milik PlayerView/ExoPlayer.
 */
class CupcakeScrubEngineAdapter(
    context: Context,
    private val clipManager: VideoClipManager,
    private val engine: CupcakeScrubEngine = NativeScrubEngine()
) {
    data class SourceTarget(
        val clipId: String,
        val sourceKey: String,
        val uri: Uri,
        val sourcePositionMs: Long,
        val timelinePositionMs: Long,
        val speed: Float
    )

    private val appContext = context.applicationContext
    @Volatile private var released = false

    /**
     * Mengubah posisi timeline menjadi waktu sumber.
     * Posisi di luar klip/di area kosong menghasilkan null.
     */
    fun resolveTimelinePosition(timelinePositionMs: Long): SourceTarget? {
        if (released || timelinePositionMs < 0L) return null

        val mapped = CupcakeTimelineMapper.resolve(
            clipManager.clips.toList(),
            timelinePositionMs
        ) ?: return null
        val clip = mapped.clip
        val uri = runCatching { Uri.parse(clip.sourceUri) }.getOrNull() ?: return null
        if (uri.scheme.isNullOrBlank()) return null

        return SourceTarget(
            clipId = clip.id,
            sourceKey = clip.sourceUri,
            uri = uri,
            sourcePositionMs = mapped.sourcePositionMs,
            timelinePositionMs = timelinePositionMs,
            speed = clip.speed.takeIf { it.isFinite() && it > 0f }?.coerceIn(0.25f, 4f) ?: 1f
        )
    }

    fun timelinePositionForSource(referenceTimelineMs: Long, sourcePositionMs: Long): Long? {
        val clips = clipManager.clips.toList()
        val current = CupcakeTimelineMapper.resolve(clips, referenceTimelineMs)?.clip ?: return null

        // A reverse frame-step can decode one source frame before the current
        // split's sourceStartMs. Mapping that PTS through the current segment
        // clamps it to offset 0, so the timeline remains on the cut. The next
        // reverse tap then anchors to the same frame and appears stuck.
        // Resolve the neighboring split that actually owns the returned PTS.
        val sourceClip = when {
            sourcePositionMs < current.sourceStartMs -> clips
                .asSequence()
                .filter { it.sourceUri == current.sourceUri }
                .filter { it.timelineStartMs < current.timelineStartMs }
                .filter { sourcePositionMs >= it.sourceStartMs && sourcePositionMs <= it.sourceEndMs }
                .maxByOrNull { it.sourceEndMs }
            sourcePositionMs > current.sourceEndMs -> clips
                .asSequence()
                .filter { it.sourceUri == current.sourceUri }
                .filter { it.timelineStartMs > current.timelineStartMs }
                .filter { sourcePositionMs >= it.sourceStartMs && sourcePositionMs <= it.sourceEndMs }
                .minByOrNull { it.sourceStartMs }
            else -> current
        } ?: current

        val speed = sourceClip.speed
            .takeIf { it.isFinite() && it > 0f }
            ?.coerceIn(0.25f, 4f) ?: 1f
        val sourceOffsetMs = (sourcePositionMs - sourceClip.sourceStartMs)
            .coerceIn(0L, sourceClip.durationMs.coerceAtLeast(0L))
        return sourceClip.timelineStartMs +
            (sourceOffsetMs.toDouble() / speed.toDouble()).toLong()
    }

    /** Map native source PTS back to the exact split segment that issued the request. */
    fun timelinePositionForSource(clipId: String, sourcePositionMs: Long): Long? {
        val clip = clipManager.find(clipId) ?: return null
        val speed = clip.speed.takeIf { it.isFinite() && it > 0f }?.coerceIn(0.25f, 4f) ?: 1f
        val sourceOffsetMs = (sourcePositionMs - clip.sourceStartMs)
            .coerceIn(0L, clip.durationMs.coerceAtLeast(0L))
        return clip.timelineStartMs + (sourceOffsetMs.toDouble() / speed.toDouble()).toLong()
    }

    fun attachSurface(surface: Surface, onAttached: ((Boolean) -> Unit)? = null) {
        if (released || !surface.isValid) {
            onAttached?.invoke(false)
            return
        }
        engine.attachSurface(surface, onAttached)
    }

    fun detachSurface(onDetached: (() -> Unit)? = null) {
        if (released) {
            onDetached?.invoke()
            return
        }
        engine.detachSurface(onDetached)
    }

    fun detachSurfaceBlocking(timeoutMs: Long = 1200L) {
        if (!released) engine.detachSurfaceBlocking(timeoutMs)
    }

    fun scrub(
        timelinePositionMs: Long,
        mode: ScrubMode,
        direction: Int = 0,
        forceFlush: Boolean = false,
        onClipInfo: ((VideoClipInfo) -> Unit)? = null,
        onFrameRendered: ((ScrubFrameResult) -> Unit)? = null
    ): Boolean {
        if (released) return false
        val target = resolveTimelinePosition(timelinePositionMs) ?: return false
        engine.scrubClip(
            context = appContext,
            clipSegmentId = target.clipId,
            sourceKey = target.sourceKey,
            uri = target.uri,
            sourceOffsetMs = target.sourcePositionMs,
            timelinePosMs = target.timelinePositionMs,
            mode = mode,
            forceFlush = forceFlush,
            direction = direction.coerceIn(-1, 1),
            onClipInfo = onClipInfo,
            onFrameRendered = onFrameRendered
        )
        return true
    }

    fun stepFrame(
        timelinePositionMs: Long,
        direction: Int,
        onClipInfo: ((VideoClipInfo) -> Unit)? = null,
        onWorkerComplete: ((FrameStepResult) -> Unit)? = null,
        onResult: (FrameStepResult) -> Unit
    ): Boolean {
        if (released) return false
        val target = resolveTimelinePosition(timelinePositionMs) ?: return false
        engine.stepFrameInClip(
            context = appContext,
            sourceKey = target.sourceKey,
            uri = target.uri,
            direction = if (direction < 0) -1 else 1,
            fallbackSourceMs = target.sourcePositionMs,
            onClipInfo = onClipInfo,
            onWorkerComplete = onWorkerComplete,
            onResult = onResult
        )
        return true
    }

    /**
     * Present one frame from the native playback queue.
     * The caller owns cadence and must keep calls serialized.
     */
    fun playFrame(
        timelinePositionMs: Long,
        onClipInfo: ((VideoClipInfo) -> Unit)? = null,
        onWorkerComplete: ((FrameStepResult) -> Unit)? = null,
        onResult: (FrameStepResult) -> Unit
    ): Boolean {
        if (released) return false
        val target = resolveTimelinePosition(timelinePositionMs) ?: return false
        engine.playFrameInClip(
            context = appContext,
            sourceKey = target.sourceKey,
            uri = target.uri,
            fallbackSourceMs = target.sourcePositionMs,
            onClipInfo = onClipInfo,
            onWorkerComplete = onWorkerComplete,
            onResult = onResult
        )
        return true
    }

    /** Invalidate queued/in-flight native playback work before a handoff. */
    fun cancelPlayback() {
        if (!released) engine.cancelInFlightFrame()
    }

    fun closeClip() {
        if (!released) engine.closeClip()
    }

    /**
     * Surface tetap dimiliki SurfaceHolder, bukan adapter.
     * Panggil setelah Surface tidak lagi digunakan oleh renderer engine.
     */
    fun release() {
        if (released) return
        released = true
        engine.detachSurfaceBlocking(1200L)
        engine.release()
    }
}

/**
 * Lifecycle bridge untuk SurfaceView khusus engine.
 * Jangan gunakan pada Surface milik PlayerView/ExoPlayer.
 */
class CupcakeScrubEngineSurfaceCallback(
    private val adapter: CupcakeScrubEngineAdapter
) : SurfaceHolder.Callback {
    override fun surfaceCreated(holder: SurfaceHolder) {
        adapter.attachSurface(holder.surface) { attached ->
            if (attached) Log.i(TAG, "ENGINE_SURFACE_ATTACHED")
            else Log.e(TAG, "ENGINE_SURFACE_ATTACH_FAILED")
        }
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        // Resize tidak membuka ulang decoder; ukuran output mengikuti EGL Surface.
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        adapter.detachSurfaceBlocking()
        Log.i(TAG, "ENGINE_SURFACE_DETACHED")
    }

    private companion object {
        const val TAG = "CupcakeScrubAdapter"
    }
}
