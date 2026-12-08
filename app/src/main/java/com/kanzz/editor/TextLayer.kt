package com.kanzz.editor

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.os.Handler
import android.os.Looper
import android.view.MotionEvent
import android.view.View
import android.view.VelocityTracker
import android.animation.ValueAnimator
import android.view.animation.DecelerateInterpolator
import android.animation.AnimatorListenerAdapter
import android.widget.Toast
import kotlin.math.abs

data class TextClip(
    val id: String = java.util.UUID.randomUUID().toString(),
    var text: String,
    var startTimeMs: Long,
    var durationMs: Long = 2000L,
    var fontName: String = "Default",
    var trackIndex: Int = 0,
    var positionX: Float = 0f,
    var positionY: Float = 0f,
    var scale: Float = 1f,
    var rotation: Float = 0f,
    var color: Int = Color.WHITE,
    var opacity: Float = 1f,
    var bold: Boolean = true,
    var zoomInDurationMs: Long = 0L,
    var zoomOutDurationMs: Long = 0L,
    var zoomInMode: Int = 0,
    var zoomOutMode: Int = 0,
    var autoCaptionSegment: Boolean = false,
    var autoCaptionSourceUri: String? = null,
    var autoCaptionSourceStartMs: Long = -1L,
    var autoCaptionSourceEndMs: Long = -1L
) {
    val endTimeMs: Long get() = startTimeMs + durationMs
}

class TextClipManager {
    val clips = mutableListOf<TextClip>()

    // Pilih layer pertama yang kosong pada rentang waktu clip baru.
    // Clip yang berakhir sebelum playhead tidak menghalangi clip baru.
    fun firstAvailableLane(startTimeMs: Long, durationMs: Long): Int {
        val endTimeMs = startTimeMs + durationMs
        var lane = 0
        while (clips.any { existing ->
                existing.trackIndex == lane &&
                    startTimeMs < existing.endTimeMs &&
                    endTimeMs > existing.startTimeMs
            }) lane++
        return lane
    }

    fun add(clip: TextClip) {
        clip.trackIndex = firstAvailableLane(clip.startTimeMs, clip.durationMs)
        clips.add(clip)
        sort()
    }

    fun find(id: String?) = clips.firstOrNull { it.id == id }
    fun remove(id: String?) { clips.removeAll { it.id == id } }

    fun canMoveToLane(clip: TextClip, lane: Int): Boolean =
        clips.none { other ->
            other.id != clip.id && other.trackIndex == lane &&
                clip.startTimeMs < other.endTimeMs && clip.endTimeMs > other.startTimeMs
        }

    fun moveClipToLane(id: String, lane: Int): Boolean {
        val clip = find(id) ?: return false
        if (lane < 0 || !canMoveToLane(clip, lane)) return false
        clip.trackIndex = lane
        sort()
        return true
    }

    fun moveClipToNewBottomLane(id: String): Boolean {
        val clip = find(id) ?: return false
        clip.trackIndex = (clips.maxOfOrNull { it.trackIndex } ?: -1) + 1
        compactLanes()
        return true
    }

    // Rapikan nomor layer setelah clip dipindahkan; layer kosong dihapus.
    fun compactLanes() {
        val laneOrder = clips.map { it.trackIndex }.distinct().sorted()
        val remap = laneOrder.mapIndexed { index, oldLane -> oldLane to index }.toMap()
        clips.forEach { clip -> clip.trackIndex = remap[clip.trackIndex] ?: 0 }
        sort()
    }

    private fun sort() {
        clips.sortWith(compareBy<TextClip> { it.trackIndex }.thenBy { it.startTimeMs })
    }
}

class TextTrackView(
    context: Context,
    private val controller: SharedTimelineController,
    private val laneIndex: Int,
    private val allClips: () -> List<TextClip>,
    private val onSelected: (TextClip?) -> Unit,
    private val onChanged: () -> Unit,
    private val onTimelineScrolled: (Long) -> Unit,
    private val onClipDropped: (TextClip, Float) -> Unit,
    private val onClipDrag: (TextClip, Float) -> Unit,
    private val onClipTapped: (TextClip) -> Unit = {},
    private val mainVideoSnapTargets: () -> List<Long> = { emptyList() }
) : View(context) {
    private val clips: List<TextClip> get() = allClips().filter { it.trackIndex == laneIndex }
    private val density = resources.displayMetrics.density
    private val handler = Handler(Looper.getMainLooper())
    private val clipPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFE5674E.toInt() }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF101010.toInt(); textSize = 10f * density; isFakeBoldText = true
    }
    private val handlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
    private val outlinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFFFFF.toInt(); style = Paint.Style.STROKE; strokeWidth = 2f * density
    }
    private val snapGuidePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFD54F.toInt(); strokeWidth = 1.5f * density
    }

    private var selectedId: String? = null
    private var touched: TextClip? = null
    private var mode = 0 // 1 move, 2 trim start, 3 trim end
    private var downX = 0f
    private var downY = 0f
    private var lastTouchX = 0f
    private var dragOriginX = 0f
    private var dragOriginTimeMs = 0L
    private var originStart = 0L
    private var originDuration = 0L
    private var trimOriginOffsetPx = 0f
    private var lastTrimNotifyAt = 0L
    private val trimAutoScroller = TimelineEdgeAutoScroller(this, controller, onScrolled = { _ -> invalidate() })
    private val clipDragController = ClipDragController()
    private val dragAutoScroller = TimelineEdgeAutoScroller(this, controller, replayTouchMoves = false, onScrolled = { fingerX ->
        val clip = touched
        if (longPressTriggered && clip != null && controller.pixelsPerMs > 0f && !verticalFloatingActive) {
            val rawStart = clipDragController.proposedStartMs(fingerX, controller.offsetPx, controller.pixelsPerMs)
            val snap = snapTime(clip, rawStart)
            val candidate = if (snap.snapped && !hasCollision(clip, snap.timeMs)) snap.timeMs else rawStart
            if (!hasCollision(clip, candidate)) {
                clip.startTimeMs = candidate
                snapGuideTimeMs = if (snap.snapped && candidate == snap.timeMs) snap.targetTimeMs else null
                onChanged()
            }
        }
        invalidate()
    })
    private var dragOriginOffsetPx = 0f
    private var longPressTriggered = false
    private var verticalFloatingActive = false
    private var floatingClip: TimelineFloatingClip? = null
    private var isScrollingTimeline = false
    private var snapGuideTimeMs: Long? = null
    private var panVelocityTracker: VelocityTracker? = null
    private var panFlingAnimator: ValueAnimator? = null

    private fun applyTimelinePan(deltaX: Float) {
        if (deltaX == 0f) return
        controller.offsetPx -= deltaX
        controller.clampOffset()
        val position = controller.xToTime(width / 2f)
        controller.positionMs = position
        onTimelineScrolled(position)
        invalidate()
    }

    private fun startTimelineFling(velocityX: Float) {
        val velocity = velocityX.coerceIn(-5000f, 5000f)
        if (abs(velocity) < 350f) return
        val duration = (abs(velocity) * 0.16f).toInt().coerceIn(220, 850)
        val distance = velocity * duration / 2000f
        var previous = 0f
        panFlingAnimator?.cancel()
        panFlingAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            this.duration = duration.toLong()
            interpolator = DecelerateInterpolator(1.8f)
            addUpdateListener {
                val fraction = it.animatedValue as Float
                applyTimelinePan(distance * (fraction - previous))
                previous = fraction
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: android.animation.Animator) {
                    if (panFlingAnimator === this@apply) panFlingAnimator = null
                }
            })
            start()
        }
    }

    private val longPressRunnable = Runnable {
        touched?.let { clip ->
            longPressTriggered = true
            controller.beginLayerClipDrag()
            dragOriginX = downX
            dragOriginTimeMs = clip.startTimeMs
            dragOriginOffsetPx = controller.offsetPx
            clipDragController.begin(clip.startTimeMs, downX, controller.offsetPx)
            parent?.requestDisallowInterceptTouchEvent(true)
            invalidate()
        }
    }

    fun select(id: String?) { selectedId = id; invalidate() }

    private fun hit(x: Float): TextClip? = clips.lastOrNull {
        x >= controller.timeToX(it.startTimeMs) && x <= controller.timeToX(it.endTimeMs)
    }

    private fun hasCollision(clip: TextClip, proposedStartMs: Long): Boolean {
        val end = proposedStartMs + clip.durationMs
        return clips.any { other ->
            other.id != clip.id && proposedStartMs < other.endTimeMs && end > other.startTimeMs
        }
    }

    private fun snapTime(clip: TextClip, proposedStartMs: Long): SnapResult {
        val state = TimelineState(
            clips = clips.map { item ->
                EditorClip(
                    id = item.id, mediaUri = "", trackIndex = 0,
                    startTime = item.startTimeMs, duration = item.durationMs,
                    sourceDuration = item.durationMs
                )
            },
            playheadMs = controller.positionMs
        )
        return TimelineSnapEngine.snap(
            proposedTimeMs = proposedStartMs,
            movingClipId = clip.id,
            state = state,
            pixelsPerMs = controller.pixelsPerMs,
            tolerancePx = 10f * density,
            extraMarkers = mainVideoSnapTargets().map { TimelineMarker(it, "MAIN_VIDEO") }
        )
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        canvas.drawColor(0xFF202020.toInt())
        clips.forEach { clip ->
            val left = controller.timeToX(clip.startTimeMs)
            val right = controller.timeToX(clip.endTimeMs)
            if (right < 0f || left > width) return@forEach
            val rect = RectF(left, 3f * density, right.coerceAtLeast(left + 8f), height - 3f * density)
            if (verticalFloatingActive && touched?.id == clip.id) return@forEach
            canvas.drawRoundRect(rect, 4f * density, 4f * density, clipPaint)
            if (clip.id == selectedId) {
                canvas.drawRoundRect(rect, 4f * density, 4f * density, outlinePaint)
                val handleW = 11f * density
                val handleTop = rect.top + 4f * density
                val handleBottom = rect.bottom - 4f * density
                canvas.drawRoundRect(RectF(rect.left + 2f * density, handleTop, rect.left + handleW, handleBottom), 2f * density, 2f * density, handlePaint)
                canvas.drawRoundRect(RectF(rect.right - handleW, handleTop, rect.right - 2f * density, handleBottom), 2f * density, 2f * density, handlePaint)
            }
            canvas.save()
            canvas.clipRect(rect)
            canvas.drawText(clip.text.replace('\n', ' '), rect.left + 8f * density, rect.centerY() + 3.5f * density, textPaint)
            canvas.restore()
        }
        if (!verticalFloatingActive) snapGuideTimeMs?.let { time ->
            val x = controller.timeToX(time)
            if (x in 0f..width.toFloat()) canvas.drawLine(x, 0f, x, height.toFloat(), snapGuidePaint)
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                panFlingAnimator?.cancel()
                panFlingAnimator = null
                panVelocityTracker?.recycle()
                panVelocityTracker = VelocityTracker.obtain().also { it.addMovement(event) }
                downX = event.x
                downY = event.y
                lastTouchX = event.x
                touched = hit(event.x)
                longPressTriggered = false
                isScrollingTimeline = false
                snapGuideTimeMs = null
                touched?.let { clip ->
                    selectedId = clip.id
                    originStart = clip.startTimeMs
                    originDuration = clip.durationMs
                    trimOriginOffsetPx = controller.offsetPx
                    val left = controller.timeToX(clip.startTimeMs)
                    val right = controller.timeToX(clip.endTimeMs)
                    val edge = 26f * density
                    mode = when {
                        event.x - left <= edge -> 2
                        right - event.x <= edge -> 3
                        else -> 1
                    }
                    if (mode == 1) handler.postDelayed(longPressRunnable, 500L)
                } ?: run {
                    selectedId = null
                    mode = 0
                }
                onSelected(touched)
                invalidate()
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                panVelocityTracker?.addMovement(event)
                if (!longPressTriggered && mode != 2 && mode != 3) {
                    val dx = event.x - downX
                    if (abs(dx) > 8f * density) handler.removeCallbacks(longPressRunnable)
                    if (touched == null && abs(dx) > 8f * density) {
                        isScrollingTimeline = true
                        parent?.requestDisallowInterceptTouchEvent(true)
                    }
                    if (isScrollingTimeline) {
                        val delta = event.x - lastTouchX
                        applyTimelinePan(delta)
                        lastTouchX = event.x
                    }
                    return true
                }

                val clip = touched ?: return true
                if (controller.pixelsPerMs <= 0f) return true
                if (longPressTriggered && mode == 1) dragAutoScroller.update(event.x, event.y, event.downTime)
                if (mode == 2 || mode == 3) {
                    trimAutoScroller.update(event.x, event.y, event.downTime)
                    val deltaMs = ((event.x - downX + controller.offsetPx - trimOriginOffsetPx) / controller.pixelsPerMs).toLong()
                    if (mode == 2) {
                        val fixedEnd = originStart + originDuration
                        // Batasi trim kiri pada clip sebelumnya di lane yang sama.
                        // Batas dihitung dari posisi awal gesture, bukan dari frame
                        // sebelumnya, sehingga animasi In/Out tidak memutus gerakan.
                        val previousBoundary = clips.asSequence()
                            .filter { other -> other.id != clip.id && other.endTimeMs <= originStart }
                            .maxOfOrNull { it.endTimeMs } ?: 0L
                        val rawStart = (originStart + deltaMs)
                            .coerceIn(previousBoundary, (fixedEnd - 250L).coerceAtLeast(previousBoundary))
                        val snap = TrimSnapEngine.snap(rawStart, controller.positionMs, mainVideoSnapTargets(), controller.pixelsPerMs, 10f * density)
                        val proposedStart = snap.timeMs.coerceIn(previousBoundary, (fixedEnd - 250L).coerceAtLeast(previousBoundary))
                        snapGuideTimeMs = snap.targetTimeMs
                        clip.startTimeMs = proposedStart
                        clip.durationMs = (fixedEnd - proposedStart).coerceAtLeast(250L)
                    } else {
                        val originalEnd = originStart + originDuration
                        // Trim kanan berhenti tepat pada awal clip berikutnya,
                        // bukan menolak seluruh update saat batas disentuh.
                        val nextBoundary = clips.asSequence()
                            .filter { other -> other.id != clip.id && other.startTimeMs >= originalEnd }
                            .minOfOrNull { it.startTimeMs } ?: Long.MAX_VALUE
                        val rawEnd = (originStart + originDuration + deltaMs)
                            .coerceAtLeast(originStart + 250L)
                            .coerceAtMost(nextBoundary)
                        val snap = TrimSnapEngine.snap(rawEnd, controller.positionMs, mainVideoSnapTargets(), controller.pixelsPerMs, 10f * density)
                        val proposedEnd = snap.timeMs.coerceIn(originStart + 250L, nextBoundary)
                        snapGuideTimeMs = snap.targetTimeMs
                        clip.durationMs = (proposedEnd - originStart).coerceAtLeast(250L)
                    }
                    // Durasi animasi tidak boleh melampaui durasi clip setelah trim.
                    // Nilai animasi tetap dipertahankan selama masih muat.
                    clip.zoomInDurationMs = clip.zoomInDurationMs.coerceAtMost(clip.durationMs)
                    clip.zoomOutDurationMs = clip.zoomOutDurationMs.coerceAtMost(clip.durationMs)
                    val now = android.os.SystemClock.uptimeMillis()
                    if (now - lastTrimNotifyAt >= 100L) {
                        lastTrimNotifyAt = now
                        onChanged()
                    }
                    invalidate()
                    return true
                }
                val location = IntArray(2)
                getLocationOnScreen(location)
                val horizontalEdgeZone = event.x <= 44f * density || event.x >= width - 44f * density
                if (horizontalEdgeZone && verticalFloatingActive) {
                    floatingClip?.remove()
                    floatingClip = null
                    verticalFloatingActive = false
                }
                val verticalDelta = event.rawY - (downY + location[1])
                val horizontalDelta = event.x - downX
                if (!horizontalEdgeZone && !verticalFloatingActive && abs(verticalDelta) >= 14f * density &&
                    abs(verticalDelta) > abs(horizontalDelta) * 0.65f
                ) {
                    verticalFloatingActive = true
                    floatingClip = TimelineFloatingClip(
                        this,
                        (clip.durationMs * controller.pixelsPerMs).coerceAtLeast(24f * density),
                        (height - 6f * density).coerceAtLeast(18f * density),
                        (downX - controller.timeToX(clip.startTimeMs)).coerceAtLeast(0f),
                        0xFFE5674E.toInt(), clip.text
                    )
                }
                val rawStart = clipDragController.proposedStartMs(event.x, controller.offsetPx, controller.pixelsPerMs)
                val snap = snapTime(clip, rawStart)
                val snappedStart = snap.timeMs.coerceAtLeast(0L)
                val useSnap = snap.snapped && (verticalFloatingActive || !hasCollision(clip, snappedStart))
                val proposed = if (useSnap) snappedStart else rawStart
                if (verticalFloatingActive || !hasCollision(clip, proposed)) {
                    clip.startTimeMs = proposed
                    snapGuideTimeMs = if (useSnap) snap.targetTimeMs else null
                    onChanged()
                    if (verticalFloatingActive) onClipDrag(clip, event.rawY)
                } else {
                    snapGuideTimeMs = null
                }
                if (verticalFloatingActive) floatingClip?.updateAtTimelineX(this, controller.timeToX(clip.startTimeMs), event.rawY)
                invalidate()
                return true
            }

            MotionEvent.ACTION_UP -> {
                val preserveDragViewport = longPressTriggered
                trimAutoScroller.stop(preserveScrollPosition = preserveDragViewport)
                dragAutoScroller.stop(preserveScrollPosition = preserveDragViewport)
                panVelocityTracker?.addMovement(event)
                handler.removeCallbacks(longPressRunnable)
                if (isScrollingTimeline) {
                    panVelocityTracker?.computeCurrentVelocity(1000)
                    startTimelineFling(panVelocityTracker?.xVelocity ?: 0f)
                }
                panVelocityTracker?.recycle()
                panVelocityTracker = null
                parent?.requestDisallowInterceptTouchEvent(false)
                if (longPressTriggered) {
                    floatingClip?.remove(); floatingClip = null
                    touched?.let { onClipDropped(it, event.rawY) }
                    controller.endLayerClipDrag()
                } else if (!isScrollingTimeline && touched != null) {
                    // Setelah trim, playhead mengikuti tepi clip yang baru diubah.
                    if (mode == 2 || mode == 3) {
                        val target = if (mode == 2) touched!!.startTimeMs else touched!!.endTimeMs
                        controller.positionMs = target
                        controller.centerPlayhead()
                        onTimelineScrolled(target)
                        onChanged()
                    }
                }
                val tappedClip = touched
                val isCleanTap = tappedClip != null && !isScrollingTimeline &&
                    !longPressTriggered && abs(event.x - downX) <= 8f * density
                if (isCleanTap) tappedClip?.let { onClipTapped(it) }
                isScrollingTimeline = false
                if (longPressTriggered) controller.endLayerClipDrag()
                longPressTriggered = false
                clipDragController.reset()
                verticalFloatingActive = false
                floatingClip?.remove(); floatingClip = null
                touched = null
                snapGuideTimeMs = null
                invalidate()
                performClick()
                return true
            }

            MotionEvent.ACTION_CANCEL -> {
                val preserveDragViewport = longPressTriggered
                trimAutoScroller.stop(preserveScrollPosition = preserveDragViewport)
                dragAutoScroller.stop(preserveScrollPosition = preserveDragViewport)
                panFlingAnimator?.cancel()
                panFlingAnimator = null
                panVelocityTracker?.recycle()
                panVelocityTracker = null
                handler.removeCallbacks(longPressRunnable)
                isScrollingTimeline = false
                if (longPressTriggered) controller.endLayerClipDrag()
                longPressTriggered = false
                clipDragController.reset()
                verticalFloatingActive = false
                floatingClip?.remove(); floatingClip = null
                parent?.requestDisallowInterceptTouchEvent(false)
                touched = null
                snapGuideTimeMs = null
                invalidate()
                return true
            }
        }
        return true
    }

    override fun performClick(): Boolean { super.performClick(); return true }
}
