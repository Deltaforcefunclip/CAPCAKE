package com.kanzz.editor

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.view.MotionEvent
import android.view.View
import android.os.Handler
import android.os.Looper
import kotlin.math.abs

data class EffectClip(
    val id: String = java.util.UUID.randomUUID().toString(),
    var effectName: String,
    var startTimeMs: Long,
    var durationMs: Long = 5000L,
    var colorGrading: ColorGrading? = null,
    var trackIndex: Int = 0,
    var opacity: Float = 1f,
    var intensity: Float = 0.45f,
    var glowSpread: Float = 0.35f,
    var warmth: Float = 0.5f,
    var softFocus: Float = 0.35f
) {
    val endTimeMs: Long get() = startTimeMs + durationMs
}

class EffectClipManager {
    val clips = mutableListOf<EffectClip>()

    fun add(clip: EffectClip) {
        val end = clip.endTimeMs
        var lane = 0
        while (clips.any { it.trackIndex == lane && clip.startTimeMs < it.endTimeMs && end > it.startTimeMs }) lane++
        clip.trackIndex = lane
        clips.add(clip)
        sort()
    }

    fun find(id: String?) = clips.firstOrNull { it.id == id }
    fun canMoveToLane(clip: EffectClip, lane: Int): Boolean =
        clips.none { other -> other.id != clip.id && other.trackIndex == lane &&
            clip.startTimeMs < other.endTimeMs && clip.endTimeMs > other.startTimeMs }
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
    fun remove(id: String?) { clips.removeAll { it.id == id }; compactLanes() }

    fun compactLanes() {
        val order = clips.map { it.trackIndex }.distinct().sorted()
        val remap = order.mapIndexed { index, old -> old to index }.toMap()
        clips.forEach { it.trackIndex = remap[it.trackIndex] ?: 0 }
        sort()
    }

    fun split(id: String?, positionMs: Long): EffectClip? {
        val clip = find(id) ?: return null
        if (positionMs <= clip.startTimeMs || positionMs >= clip.endTimeMs) return null
        val second = clip.copy(
            id = java.util.UUID.randomUUID().toString(),
            startTimeMs = positionMs,
            durationMs = clip.endTimeMs - positionMs
        )
        clip.durationMs = positionMs - clip.startTimeMs
        add(second)
        return second
    }

    private fun sort() {
        clips.sortWith(compareBy<EffectClip> { it.trackIndex }.thenBy { it.startTimeMs })
    }
}

/** Timeline track for effect clips. It shares the editor's single timeline controller. */
class EffectTrackView(
    context: Context,
    private val controller: SharedTimelineController,
    private val laneIndex: Int,
    private val allClips: () -> List<EffectClip>,
    private val onSelected: (EffectClip?) -> Unit,
    private val onEditStarted: () -> Unit,
    private val onChanged: () -> Unit,
    private val onTimelineScrolled: (Long) -> Unit,
    private val onClipDrag: (EffectClip, Float) -> Unit,
    private val onClipDropped: (EffectClip, Float) -> Unit,
    private val onClipTapped: (EffectClip) -> Unit = {},
    private val mainVideoSnapTargets: () -> List<Long> = { emptyList() }
) : View(context) {
    private val density = resources.displayMetrics.density
    private val handler = Handler(Looper.getMainLooper())
    private val clips get() = allClips().filter { it.trackIndex == laneIndex }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val border = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE; style = Paint.Style.STROKE; strokeWidth = 2f * density
    }
    private val label = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE; textSize = 10f * density; isFakeBoldText = true
    }
    private val handle = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
    private val snapGuidePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFFFD54F.toInt(); strokeWidth = 1.5f * density }
    private var snapGuideTimeMs: Long? = null
    private var selectedId: String? = null
    private var touched: EffectClip? = null
    private var downX = 0f
    private var lastX = 0f
    private var originStart = 0L
    private var originDuration = 0L
    private var trimOriginOffsetPx = 0f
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
            }
        }
        invalidate()
    })
    private var dragOriginOffsetPx = 0f
    private var mode = 0 // 1 move, 2 trim start, 3 trim end
    private var moved = false
    private var editStarted = false
    private var downY = 0f
    private var dragOriginX = 0f
    private var dragOriginTimeMs = 0L
    private var longPressTriggered = false
    private var verticalFloatingActive = false
    private var floatingClip: TimelineFloatingClip? = null
    private val longPressRunnable = Runnable {
        if (touched != null && mode == 1) {
            longPressTriggered = true
            controller.beginLayerClipDrag()
            dragOriginX = downX
            dragOriginTimeMs = touched!!.startTimeMs
            dragOriginOffsetPx = controller.offsetPx
            clipDragController.begin(touched!!.startTimeMs, downX, controller.offsetPx)
            parent?.requestDisallowInterceptTouchEvent(true)
        }
    }

    fun select(id: String?) { selectedId = id; invalidate() }

    private fun snapTime(clip: EffectClip, proposedStartMs: Long): SnapResult {
        val state = TimelineState(
            clips = clips.map { item ->
                EditorClip(
                    id = item.id, mediaUri = "", trackIndex = laneIndex,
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

    private fun hasCollision(clip: EffectClip, proposedStartMs: Long): Boolean {
        val proposedEndMs = proposedStartMs + clip.durationMs
        return clips.any { other ->
            other.id != clip.id &&
                proposedStartMs < other.endTimeMs &&
                proposedEndMs > other.startTimeMs
        }
    }

    private fun hit(x: Float): EffectClip? = clips.lastOrNull {
        x >= controller.timeToX(it.startTimeMs) && x <= controller.timeToX(it.endTimeMs)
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
            // Custom Filter memakai warna teal agar berbeda dari Effect ungu.
            fill.color = if (clip.colorGrading != null || clip.effectName == "Sesuaikan") 0xFFD6A62A.toInt() else 0xFF8E63D9.toInt()
            canvas.drawRoundRect(rect, 4f * density, 4f * density, fill)
            if (clip.id == selectedId) {
                canvas.drawRoundRect(rect, 4f * density, 4f * density, border)
                val hw = 9f * density
                canvas.drawRoundRect(RectF(rect.left + 2f * density, rect.top + 4f * density, rect.left + hw, rect.bottom - 4f * density), 2f * density, 2f * density, handle)
                canvas.drawRoundRect(RectF(rect.right - hw, rect.top + 4f * density, rect.right - 2f * density, rect.bottom - 4f * density), 2f * density, 2f * density, handle)
            }
            canvas.save()
            canvas.clipRect(rect)
            canvas.drawText(clip.effectName, rect.left + 8f * density, rect.centerY() + 3.5f * density, label)
            canvas.restore()
        }
        if (!verticalFloatingActive) snapGuideTimeMs?.let { time -> val x = controller.timeToX(time); if (x in 0f..width.toFloat()) canvas.drawLine(x, 0f, x, height.toFloat(), snapGuidePaint) }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                handler.removeCallbacks(longPressRunnable)
                downX = event.x
                downY = event.rawY
                longPressTriggered = false
                lastX = event.x
                moved = false
                editStarted = false
                touched = hit(event.x)
                selectedId = touched?.id
                mode = 0
                touched?.let { clip ->
                    originStart = clip.startTimeMs
                    originDuration = clip.durationMs
                    trimOriginOffsetPx = controller.offsetPx
                    val left = controller.timeToX(clip.startTimeMs)
                    val right = controller.timeToX(clip.endTimeMs)
                    val edge = 22f * density
                    mode = when {
                        event.x - left <= edge -> 2
                        right - event.x <= edge -> 3
                        else -> 1
                    }
                    if (mode == 1) handler.postDelayed(longPressRunnable, 500L)
                }
                onSelected(touched)
                invalidate()
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                // Samakan gesture dengan TextTrackView: clip effect tidak boleh
                // bergeser hanya karena jari sedikit bergerak saat mengetuk.
                // Pemindahan clip hanya dimulai setelah long-press 500 ms.
                if (!longPressTriggered && mode != 2 && mode != 3) {
                    if (mode == 1 && abs(event.x - downX) > 8f * density) {
                        handler.removeCallbacks(longPressRunnable)
                    }
                    if (touched == null && abs(event.x - downX) > 8f * density) {
                        val dx = event.x - lastX
                        controller.offsetPx -= dx
                        controller.clampOffset()
                        val position = controller.xToTime(width / 2f)
                        controller.positionMs = position
                        onTimelineScrolled(position)
                        moved = true
                        invalidate()
                    }
                    lastX = event.x
                    return true
                }
                val clip = touched
                if (longPressTriggered && clip != null && controller.pixelsPerMs > 0f) {
                    dragAutoScroller.update(event.x, event.y, event.downTime)
                    val horizontalEdgeZone = event.x <= 44f * density || event.x >= width - 44f * density
                    if (horizontalEdgeZone && verticalFloatingActive) {
                        floatingClip?.remove()
                        floatingClip = null
                        verticalFloatingActive = false
                    }
                    val verticalDelta = event.rawY - downY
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
                            if (clip.colorGrading != null || clip.effectName == "Sesuaikan") 0xFFD6A62A.toInt() else 0xFF8E63D9.toInt(),
                            if (clip.colorGrading != null || clip.effectName == "Sesuaikan") "Custom Filter" else clip.effectName
                        )
                    }
                    val rawStart = clipDragController.proposedStartMs(event.x, controller.offsetPx, controller.pixelsPerMs)
                    val snap = snapTime(clip, rawStart)
                    val snappedStart = snap.timeMs.coerceAtLeast(0L)
                    val finalStart = if (snap.snapped && (verticalFloatingActive || !hasCollision(clip, snappedStart))) {
                        snappedStart
                    } else rawStart
                    if (verticalFloatingActive || !hasCollision(clip, finalStart)) {
                        clip.startTimeMs = finalStart
                        snapGuideTimeMs = if (finalStart == snappedStart && snap.snapped) snap.targetTimeMs else null
                        if (verticalFloatingActive) onClipDrag(clip, event.rawY)
                    } else {
                        snapGuideTimeMs = null
                    }
                    if (verticalFloatingActive) floatingClip?.updateAtTimelineX(this, controller.timeToX(clip.startTimeMs), event.rawY)
                    invalidate()
                    return true
                }
                if (clip != null && controller.pixelsPerMs > 0f) {
                    if (abs(event.x - downX) < 4f * density && mode != 2 && mode != 3) {
                        lastX = event.x
                        return true
                    }
                    if (!editStarted) { onEditStarted(); editStarted = true }
                    if (mode == 2 || mode == 3) trimAutoScroller.update(event.x, event.y, event.downTime)
                    val delta = ((event.x - downX + controller.offsetPx - trimOriginOffsetPx) / controller.pixelsPerMs).toLong()
                    when (mode) {
                        2 -> {
                            val end = originStart + originDuration
                            val previousBoundary = clips.asSequence()
                                .filter { it.id != clip.id && it.endTimeMs <= originStart }
                                .maxOfOrNull { it.endTimeMs } ?: 0L
                            val minStart = previousBoundary.coerceAtMost(end - 100L)
                            val rawStart = (originStart + delta).coerceIn(minStart, end - 250L)
                            val snap = TrimSnapEngine.snap(rawStart, controller.positionMs, mainVideoSnapTargets(), controller.pixelsPerMs, 10f * density)
                            val start = snap.timeMs.coerceIn(minStart, end - 250L)
                            snapGuideTimeMs = snap.targetTimeMs
                            clip.startTimeMs = start
                            clip.durationMs = end - start
                        }
                        3 -> {
                            val originalEnd = originStart + originDuration
                            val nextBoundary = clips.asSequence()
                                .filter { it.id != clip.id && it.startTimeMs >= originalEnd }
                                .minOfOrNull { it.startTimeMs } ?: Long.MAX_VALUE
                            val maxEnd = nextBoundary.coerceAtLeast(originStart + 100L)
                            val rawEnd = (originalEnd + delta).coerceIn(originStart + 250L, maxEnd)
                            val snap = TrimSnapEngine.snap(rawEnd, controller.positionMs, mainVideoSnapTargets(), controller.pixelsPerMs, 10f * density)
                            val end = snap.timeMs.coerceIn(originStart + 250L, maxEnd)
                            snapGuideTimeMs = snap.targetTimeMs
                            clip.durationMs = end - originStart
                        }
                        else -> clip.startTimeMs = (originStart + delta).coerceAtLeast(0L)
                    }
                    moved = true
                    invalidate()
                } else if (clip == null) {
                    val dx = event.x - lastX
                    if (abs(event.x - downX) > 5f * density) {
                        controller.offsetPx -= dx
                        controller.clampOffset()
                        val position = controller.xToTime(width / 2f)
                        controller.positionMs = position
                        onTimelineScrolled(position)
                        moved = true
                        invalidate()
                    }
                }
                lastX = event.x
                return true
            }
            MotionEvent.ACTION_UP -> {
                val preserveDragViewport = longPressTriggered
                trimAutoScroller.stop(preserveScrollPosition = preserveDragViewport)
                dragAutoScroller.stop(preserveScrollPosition = preserveDragViewport)
                handler.removeCallbacks(longPressRunnable)
                if (longPressTriggered) {
                    floatingClip?.remove(); floatingClip = null
                    touched?.let { onClipDropped(it, event.rawY) }
                    controller.endLayerClipDrag()
                }
                if (!longPressTriggered && touched != null && (mode == 2 || mode == 3)) {
                    // Sama seperti TextTrackView: setelah trim, playhead mengikuti
                    // batas clip yang baru dan viewport memusatkan batas tersebut.
                    touched?.let { clip ->
                        val target = if (mode == 2) clip.startTimeMs else clip.endTimeMs
                        controller.positionMs = target
                        controller.centerPlayhead()
                        onTimelineScrolled(target)
                    }
                    onChanged()
                } else if (moved && editStarted) {
                    onChanged()
                }
                val tappedClip = touched
                val isCleanTap = tappedClip != null && !longPressTriggered &&
                    !editStarted && abs(event.x - downX) <= 8f * density
                if (isCleanTap) tappedClip?.let { onClipTapped(it) }
                parent?.requestDisallowInterceptTouchEvent(false)
                if (longPressTriggered) controller.endLayerClipDrag()
                touched = null
                clipDragController.reset()
                verticalFloatingActive = false
                floatingClip?.remove(); floatingClip = null
                mode = 0
                snapGuideTimeMs = null
                invalidate()
                performClick()
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                val preserveDragViewport = longPressTriggered
                trimAutoScroller.stop(preserveScrollPosition = preserveDragViewport)
                dragAutoScroller.stop(preserveScrollPosition = preserveDragViewport)
                handler.removeCallbacks(longPressRunnable)
                parent?.requestDisallowInterceptTouchEvent(false)
                if (longPressTriggered) controller.endLayerClipDrag()
                touched = null
                clipDragController.reset()
                verticalFloatingActive = false
                floatingClip?.remove(); floatingClip = null
                mode = 0
                snapGuideTimeMs = null
                invalidate()
                return true
            }
        }
        return true
    }

    override fun performClick(): Boolean { super.performClick(); return true }
}
